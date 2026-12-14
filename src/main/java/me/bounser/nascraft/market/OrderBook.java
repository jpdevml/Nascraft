package me.bounser.nascraft.market;

import me.bounser.nascraft.Nascraft;
import me.bounser.nascraft.database.DatabaseExecutor;
import me.bounser.nascraft.managers.InventoryManager;
import me.bounser.nascraft.managers.MoneyManager;
import me.bounser.nascraft.market.unit.Item;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.io.BukkitObjectInputStream;
import org.bukkit.util.io.BukkitObjectOutputStream;

import java.io.*;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.*;
import java.util.*;

/** Player-only markets: persistent escrowed limit orders and instant fills. Bukkit/Vault calls are main-thread only. */
public final class OrderBook {
    private static final OrderBook INSTANCE = new OrderBook();
    public static OrderBook get() { return INSTANCE; }
    private boolean busy;

    private static String encode(ItemStack stack) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (BukkitObjectOutputStream out = new BukkitObjectOutputStream(bytes)) { out.writeObject(stack); }
        return Base64.getEncoder().encodeToString(bytes.toByteArray());
    }

    private static ItemStack decode(String text) throws IOException, ClassNotFoundException {
        try (BukkitObjectInputStream in = new BukkitObjectInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(text)))) {
            return (ItemStack) in.readObject();
        }
    }

    // Escrow payloads only ever get compared against the configured stack: cache the (deterministic) decode,
    // which is far costlier than the string hash. Decoded stacks never leave this class.
    private static final Map<String, ItemStack> DECODED = Collections.synchronizedMap(new LinkedHashMap<>(256, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, ItemStack> eldest) { return size() > 512; }
    });

    private static boolean sameGood(String data, ItemStack configured) throws IOException, ClassNotFoundException {
        ItemStack decoded = DECODED.get(data);
        if (decoded == null) { decoded = decode(data); DECODED.put(data, decoded); }
        return CoreGoods.matches(decoded, configured);
    }

    /** Drop the exchange pages' cached reads this change made stale, so the actor sees it on the next refresh. */
    private static void changed(UUID player, String market, String good) {
        try { me.bounser.nascraft.web.ExchangePlaceholders.invalidate(player, market, good); }
        catch (RuntimeException | LinkageError ignored) { } // display cache only; never fail a committed trade
    }

    public static long cents(String value) {
        BigDecimal decimal = new BigDecimal(value).setScale(2, RoundingMode.UNNECESSARY);
        return decimal.movePointRight(2).longValueExact();
    }

    private static double money(long cents) { return cents / 100.0; }

    private static void valid(Item item, int amount) {
        if (!item.isPlayerOnly() || !item.isParent() || amount <= 0 || amount > 1000000)
            throw new IllegalArgumentException("Invalid player-backed good or quantity");
    }

    // Keep transfers within a range where double-based Vault providers retain cents.
    private static final long MAX_TRANSFER_CENTS = 9_000_000_000_000L;
    private static long product(long price, int amount) { return Math.multiplyExact(price, amount); }

    private boolean allowed(Player player, Item item) {
        Port market = item.getPort();
        return MarketManager.getInstance().getPort(market.getId()) == market && market.isTradingOpen()
                && (market.isInside(player.getLocation()) || player.hasPermission("nascraft.ports.bypass"));
    }

    public long available(Item item, boolean buy) {
        try (Connection db = DatabaseExecutor.getInstance().getConnection();
             PreparedStatement sql = db.prepareStatement("SELECT COALESCE(SUM(remaining),0) FROM bazaar_orders WHERE market_id=? AND identifier=? AND side=? AND remaining>0")) {
            sql.setString(1, item.getPort().getId()); sql.setString(2, item.getIdentifier());
            sql.setString(3, buy ? "SELL" : "BUY");
            try (ResultSet rows = sql.executeQuery()) { return rows.next() ? rows.getLong(1) : 0; }
        } catch (SQLException ex) { throw new IllegalStateException("Order book unavailable", ex); }
    }

    /** Quote an entire instant trade; returns 0 when liquidity is insufficient. */
    public double quote(Item item, int amount, boolean buy) {
        return quote(item, amount, buy, null);
    }

    /** A displayed quote must not count the viewer's own orders: fill() skips them. */
    public double quote(Item item, int amount, boolean buy, UUID taker) {
        valid(item, amount);
        try (Connection db = DatabaseExecutor.getInstance().getConnection()) {
            List<Order> orders = matches(db, item, buy, 0);
            long cost = 0; int left = amount;
            for (Order order : orders) {
                if (taker != null && order.owner.equals(taker.toString())) continue;
                int count = Math.min(left, order.remaining);
                cost = Math.addExact(cost, product(order.price, count));
                left -= count;
                if (left == 0) break;
            }
            return left == 0 && cost <= MAX_TRANSFER_CENTS ? money(cost) : 0;
        } catch (SQLException ex) { throw new IllegalStateException("Order book unavailable", ex); }
    }

    private record Order(long id, String owner, long price, int remaining, String data) { }

    /** Read-only views for the GUI. Never expose ownership through a menu slot alone. */
    public record OpenOrder(long id, String market, String identifier, boolean buy, int remaining, long priceCents) { }
    public record ClaimView(long id, String kind, long amount, String itemData, String status) { }
    public record BookView(long sellVolume, long buyVolume, long bestAskCents, long bestBidCents) { }

    /** Display only. A preview is never removed from the claim ledger or handed to a player. */
    public ItemStack claimPreview(ClaimView claimView) {
        if (!claimView.kind().equals("ITEM")) return new ItemStack(org.bukkit.Material.GOLD_INGOT);
        try {
            ItemStack preview = decode(claimView.itemData());
            preview.setAmount(1);
            return preview;
        } catch (IOException | ClassNotFoundException | IllegalArgumentException ex) {
            Nascraft.getInstance().getLogger().warning("Unreadable claim #" + claimView.id() + ": " + ex);
            return new ItemStack(org.bukkit.Material.BARRIER);
        }
    }

    public BookView book(Item item) { return snapshot(item).book(); }

    /** One standing order as the displays see it (no escrow payload). */
    public record Level(String owner, long priceCents, int remaining) { }

    /**
     * Both sides of a good's book from ONE query: the summary plus the levels in fill order (asks cheapest
     * first, bids highest first, oldest first on ties), so displays can quote any size for any viewer
     * without another round trip. Read-only; fill() always re-reads under the book lock.
     */
    public record Snapshot(boolean tradable, BookView book, List<Level> asks, List<Level> bids) {
        /** Same result as {@link OrderBook#quote(Item, int, boolean, UUID)} at the time of the snapshot. */
        public double quote(int amount, boolean buy, UUID taker) {
            if (!tradable || amount <= 0 || amount > 1000000) throw new IllegalArgumentException("Invalid player-backed good or quantity");
            String self = taker == null ? null : taker.toString();
            long cost = 0; int left = amount;
            for (Level order : buy ? asks : bids) {
                if (self != null && order.owner().equals(self)) continue;
                int count = Math.min(left, order.remaining());
                cost = Math.addExact(cost, product(order.priceCents(), count));
                left -= count;
                if (left == 0) break;
            }
            return left == 0 && cost <= MAX_TRANSFER_CENTS ? money(cost) : 0;
        }
    }

    public Snapshot snapshot(Item item) {
        long sell = 0, buy = 0, ask = 0, bid = 0;
        List<Level> asks = new ArrayList<>(), bids = new ArrayList<>();
        ItemStack configured = item.getItemStack();
        try (Connection db = DatabaseExecutor.getInstance().getConnection();
             PreparedStatement sql = db.prepareStatement("SELECT side, price_cents, remaining, item_data, id, owner FROM bazaar_orders WHERE market_id=? AND identifier=? AND remaining>0 ORDER BY id")) {
            sql.setString(1, item.getPort().getId()); sql.setString(2, item.getIdentifier());
            try (ResultSet rows = sql.executeQuery()) {
                while (rows.next()) {
                    try {
                        if (!sameGood(rows.getString(4), configured)) continue;
                    } catch (IOException | ClassNotFoundException | IllegalArgumentException ex) {
                        throw new SQLException("Invalid escrow item in order book", ex);
                    }
                    long price = rows.getLong(2);
                    Level level = new Level(rows.getString(6), price, rows.getInt(3));
                    if (rows.getString(1).equals("SELL")) {
                        sell += rows.getInt(3);
                        if (ask == 0 || price < ask) ask = price;
                        asks.add(level);
                    } else {
                        buy += rows.getInt(3);
                        if (price > bid) bid = price;
                        bids.add(level);
                    }
                }
            }
        } catch (SQLException ex) { throw new IllegalStateException("Order book unavailable", ex); }
        // Rows arrive in id order and List.sort is stable, so this is instantFillOrder(): price, then id.
        asks.sort(Comparator.comparingLong(Level::priceCents));
        bids.sort(Comparator.comparingLong(Level::priceCents).reversed());
        return new Snapshot(item.isPlayerOnly() && item.isParent(), new BookView(sell, buy, ask, bid), List.copyOf(asks), List.copyOf(bids));
    }

    /** pageSize includes one look-ahead row; each visible page holds pageSize - 1 entries. */
    public List<OpenOrder> openOrders(Player player, int page, int pageSize) {
        List<OpenOrder> result = new ArrayList<>();
        if (page < 0 || pageSize < 2 || pageSize > 100 || (long) page * pageSize > Integer.MAX_VALUE)
            throw new IllegalArgumentException("Invalid page");
        try (Connection db = DatabaseExecutor.getInstance().getConnection();
             PreparedStatement sql = db.prepareStatement("SELECT id, market_id, identifier, side, remaining, price_cents FROM bazaar_orders WHERE owner=? AND remaining>0 ORDER BY id DESC LIMIT ? OFFSET ?")) {
            sql.setString(1, player.getUniqueId().toString()); sql.setInt(2, pageSize); sql.setLong(3, (long) page * (pageSize - 1));
            try (ResultSet rows = sql.executeQuery()) {
                while (rows.next()) result.add(new OpenOrder(rows.getLong(1), rows.getString(2), rows.getString(3),
                        rows.getString(4).equals("BUY"), rows.getInt(5), rows.getLong(6)));
            }
        } catch (SQLException ex) { throw new IllegalStateException("Orders unavailable", ex); }
        return result;
    }

    public OpenOrder openOrder(Player player, long id) {
        try (Connection db = DatabaseExecutor.getInstance().getConnection();
             PreparedStatement sql = db.prepareStatement("SELECT market_id, identifier, side, remaining, price_cents FROM bazaar_orders WHERE id=? AND owner=? AND remaining>0")) {
            sql.setLong(1, id); sql.setString(2, player.getUniqueId().toString());
            try (ResultSet row = sql.executeQuery()) {
                return row.next() ? new OpenOrder(id, row.getString(1), row.getString(2), row.getString(3).equals("BUY"), row.getInt(4), row.getLong(5)) : null;
            }
        } catch (SQLException ex) { throw new IllegalStateException("Order unavailable", ex); }
    }

    /** pageSize includes one look-ahead row; each visible page holds pageSize - 1 entries. */
    public List<ClaimView> claims(Player player, int page, int pageSize) {
        List<ClaimView> result = new ArrayList<>();
        if (page < 0 || pageSize < 2 || pageSize > 100 || (long) page * pageSize > Integer.MAX_VALUE)
            throw new IllegalArgumentException("Invalid page");
        try (Connection db = DatabaseExecutor.getInstance().getConnection();
             PreparedStatement sql = db.prepareStatement("SELECT id, kind, amount, item_data, status FROM bazaar_claims WHERE owner=? AND status IN ('READY','DELIVERING') ORDER BY id LIMIT ? OFFSET ?")) {
            sql.setString(1, player.getUniqueId().toString()); sql.setInt(2, pageSize); sql.setLong(3, (long) page * (pageSize - 1));
            try (ResultSet rows = sql.executeQuery()) {
                while (rows.next()) result.add(new ClaimView(rows.getLong(1), rows.getString(2), rows.getLong(3),
                        rows.getString(4), rows.getString(5)));
            }
        } catch (SQLException ex) { throw new IllegalStateException("Claims unavailable", ex); }
        return result;
    }

    /** Number of open claims, capped like a {@code claims(player, 0, cap)} page, without reading the payloads. */
    public int claimCount(UUID owner, int cap) {
        try (Connection db = DatabaseExecutor.getInstance().getConnection();
             PreparedStatement sql = db.prepareStatement("SELECT COUNT(*) FROM (SELECT id FROM bazaar_claims WHERE owner=? AND status IN ('READY','DELIVERING') LIMIT ?) c")) {
            sql.setString(1, owner.toString()); sql.setInt(2, cap);
            try (ResultSet rows = sql.executeQuery()) { return rows.next() ? rows.getInt(1) : 0; }
        } catch (SQLException ex) { throw new IllegalStateException("Claims unavailable", ex); }
    }

    /**
     * Price-time priority for instant fills: purchases take the lowest asks,
     * while sales take the highest bids. The order id breaks price ties so the
     * oldest order at a price is filled first.
     */
    static String instantFillOrder(boolean buy) {
        return " ORDER BY price_cents " + (buy ? "ASC" : "DESC") + ", id ASC";
    }

    private List<Order> matches(Connection db, Item item, boolean buy, long limit) throws SQLException {
        return matches(db, item, buy, limit, false);
    }

    /** {@code lock}: row-lock the orders read (shared database), so no one closes or fills them until this commits. */
    private List<Order> matches(Connection db, Item item, boolean buy, long limit, boolean lock) throws SQLException {
        String side = buy ? "SELL" : "BUY";
        String compare = limit > 0 ? (buy ? " AND price_cents<=?" : " AND price_cents>=?") : "";
        String forUpdate = lock && me.bounser.nascraft.database.DatabaseManager.get().getDatabase()
                instanceof me.bounser.nascraft.database.mysql.MariaDB ? " FOR UPDATE" : "";
        try (PreparedStatement sql = db.prepareStatement("SELECT id, owner, price_cents, remaining, item_data FROM bazaar_orders WHERE market_id=? AND identifier=? AND side=? AND remaining>0" + compare + instantFillOrder(buy) + forUpdate)) {
            sql.setString(1, item.getPort().getId()); sql.setString(2, item.getIdentifier()); sql.setString(3, side);
            if (limit > 0) sql.setLong(4, limit);
            List<Order> result = new ArrayList<>();
            ItemStack configured = item.getItemStack();
            try (ResultSet rows = sql.executeQuery()) {
                while (rows.next()) {
                    String data = rows.getString(5);
                    try {
                        // Never settle old escrow against a reconfigured ItemStack.
                        if (!sameGood(data, configured)) continue;
                    } catch (IOException | ClassNotFoundException | IllegalArgumentException ex) {
                        throw new SQLException("Invalid escrow item for order " + rows.getLong(1), ex);
                    }
                    result.add(new Order(rows.getLong(1), rows.getString(2), rows.getLong(3), rows.getInt(4), data));
                }
            }
            return result;
        }
    }

    /** Never remove by material alone: remove only the exact configured stack and verify the result. */
    private boolean takeItems(Player player, Item item, int amount) {
        ItemStack stack = item.getItemStack(); stack.setAmount(1);
        if (!CoreGoods.containsAtLeast(player.getInventory(), stack, amount)) return false;
        int missing = CoreGoods.remove(player.getInventory(), stack, amount);
        if (missing == 0) return true;
        // A concurrent inventory plugin may have interfered; return what was actually removed.
        if (missing < amount) InventoryManager.addItemsToInventory(player, item.getItemStack(), amount - missing);
        return false;
    }

    private static void claim(Connection db, String owner, String kind, long amount, String itemData) throws SQLException {
        try (PreparedStatement sql = db.prepareStatement("INSERT INTO bazaar_claims(owner, kind, amount, item_data, status) VALUES(?,?,?,?, 'READY')")) {
            sql.setString(1, owner); sql.setString(2, kind); sql.setLong(3, amount); sql.setString(4, itemData); sql.executeUpdate();
        }
    }

    private static boolean shared() {
        return me.bounser.nascraft.database.DatabaseManager.get().getDatabase() instanceof me.bounser.nascraft.database.mysql.MariaDB;
    }

    /** Serialize matching across JVMs. The mutex lives in the same transaction as order mutations. */
    private void lockBook(Connection db, String market, String good) throws SQLException {
        if (!(me.bounser.nascraft.database.DatabaseManager.get().getDatabase()
                instanceof me.bounser.nascraft.database.mysql.MariaDB)) return;
        db.setAutoCommit(false);
        try (PreparedStatement insert = db.prepareStatement("INSERT IGNORE INTO market_mutex(market_id,identifier) VALUES(?,?)")) {
            insert.setString(1, market); insert.setString(2, good); insert.executeUpdate();
        }
        try (PreparedStatement lock = db.prepareStatement("SELECT identifier FROM market_mutex WHERE market_id=? AND identifier=? FOR UPDATE")) {
            lock.setString(1, market); lock.setString(2, good);
            try (ResultSet row = lock.executeQuery()) { if (!row.next()) throw new SQLException("Missing order-book mutex"); }
        }
    }

    /** Price in cents, positive. Orders that cross the current best quote must be filled instantly instead. */
    public synchronized long place(Player player, Item item, int amount, long price, boolean buy) {
        valid(item, amount);
        if (price <= 0 || price > 1000000000L || busy) return -1;
        if (!MarketManager.getInstance().getActive() || !allowed(player, item)) return -1;
        busy = true;
        boolean escrowed = false;
        boolean inserting = false;
        try (Connection db = DatabaseExecutor.getInstance().getConnection()) {
            lockBook(db, item.getPort().getId(), item.getIdentifier());
            List<Order> opposite = matches(db, item, buy, 0);
            if (!opposite.isEmpty() && (buy ? price >= opposite.get(0).price : price <= opposite.get(0).price)) return -1;
            long total = product(price, amount);
            if (total > MAX_TRANSFER_CENTS) return -1;
            if (buy) escrowed = MoneyManager.getInstance().withdraw(player, item.getCurrency(), money(total));
            else escrowed = takeItems(player, item, amount);
            if (!escrowed) return -1;
            if (shared()) me.bounser.nascraft.database.mysql.MariaDB.settle(db);
            try (PreparedStatement sql = db.prepareStatement("INSERT INTO bazaar_orders(market_id, identifier, owner, side, price_cents, remaining, item_data) VALUES(?,?,?,?,?,?,?)", Statement.RETURN_GENERATED_KEYS)) {
                sql.setString(1, item.getPort().getId()); sql.setString(2, item.getIdentifier());
                sql.setString(3, player.getUniqueId().toString()); sql.setString(4, buy ? "BUY" : "SELL");
                sql.setLong(5, price); sql.setInt(6, amount); sql.setString(7, encode(item.getItemStack()));
                inserting = true;
                sql.executeUpdate();
                // sqlite-jdbc 3.43 does not implement getGeneratedKeys().
                boolean maria = me.bounser.nascraft.database.DatabaseManager.get().getDatabase()
                        instanceof me.bounser.nascraft.database.mysql.MariaDB;
                try (Statement idQuery = db.createStatement();
                     ResultSet keys = idQuery.executeQuery(maria ? "SELECT LAST_INSERT_ID()" : "SELECT last_insert_rowid()")) {
                    if (keys.next()) {
                        long id = keys.getLong(1);
                        if (!db.getAutoCommit()) db.commit();
                        changed(player.getUniqueId(), item.getPort().getId(), item.getIdentifier());
                        return id;
                    }
                }
                // Insert may have succeeded; do not refund escrow on an uncertain outcome.
                throw new SQLException("Order inserted but ID lookup failed; reconcile escrow before refunding");
            } finally { if (shared()) me.bounser.nascraft.database.mysql.MariaDB.endSettle(db); }
        } catch (Exception ex) {
            Nascraft.getInstance().getLogger().severe("Escrow placement failed for " + player.getUniqueId() + ": " + ex);
            if (escrowed && !inserting) {
                if (buy && !MoneyManager.getInstance().deposit(player, item.getCurrency(), money(product(price, amount)))) return -2;
                if (!buy) InventoryManager.addItemsToInventory(player, item.getItemStack(), amount);
            } else if (escrowed) {
                Nascraft.getInstance().getLogger().severe("Order insert outcome uncertain; check database before returning escrow!");
                return -2;
            }
            return -1;
        } finally { busy = false; }
    }

    /**
     * All-or-nothing instant fill. Buys consume the cheapest sell orders and
     * sales consume the highest buy orders; credits to both parties are claims,
     * never free-floating inventory.
     */
    public synchronized double fill(Player player, Item item, int amount, boolean buy, boolean inventoryEscrowed) {
        valid(item, amount);
        if (busy || !MarketManager.getInstance().getActive() || !allowed(player, item)) return -1;
        busy = true;
        boolean paid = false;
        boolean mutationStarted = false;
        try (Connection db = DatabaseExecutor.getInstance().getConnection()) {
            lockBook(db, item.getPort().getId(), item.getIdentifier());
            // Locked before any money moves: closeMarket takes the book mutex only for the goods it saw first, so it
            // can close one of these orders; it must do so before this read, or wait until the fill commits.
            List<Order> orders = matches(db, item, buy, 0, true);
            List<Map.Entry<Order, Integer>> fills = new ArrayList<>();
            int left = amount; long total = 0;
            for (Order order : orders) {
                if (order.owner.equals(player.getUniqueId().toString())) continue; // no self-matching
                int count = Math.min(left, order.remaining);
                fills.add(Map.entry(order, count));
                total = Math.addExact(total, product(order.price, count));
                left -= count;
                if (left == 0) break;
            }
            if (left > 0 || total <= 0 || total > MAX_TRANSFER_CENTS) return -1;
            if (buy) paid = MoneyManager.getInstance().withdraw(player, item.getCurrency(), money(total));
            else paid = inventoryEscrowed || takeItems(player, item, amount);
            if (!paid) return -1;

            // If a DB operation fails, rollback order state. Never issue claims on a partial fill.
            db.setAutoCommit(false);
            try {
                if (shared()) me.bounser.nascraft.database.mysql.MariaDB.settle(db);
                mutationStarted = true;
                for (Map.Entry<Order, Integer> fill : fills) {
                    Order order = fill.getKey(); int count = fill.getValue();
                    try (PreparedStatement update = db.prepareStatement("UPDATE bazaar_orders SET remaining=remaining-? WHERE id=? AND remaining>=?")) {
                        update.setInt(1, count); update.setLong(2, order.id); update.setInt(3, count);
                        if (update.executeUpdate() != 1) throw new SQLException("Order changed while filling");
                    }
                    if (buy) {
                        claim(db, player.getUniqueId().toString(), "ITEM", count, order.data);
                        claim(db, order.owner, "MONEY", product(order.price, count), null);
                    } else {
                        claim(db, order.owner, "ITEM", count, order.data);
                        claim(db, player.getUniqueId().toString(), "MONEY", product(order.price, count), null);
                    }
                    try (PreparedStatement log = db.prepareStatement("INSERT INTO bazaar_fills(order_id, taker, quantity, price_cents) VALUES(?,?,?,?)")) {
                        log.setLong(1, order.id); log.setString(2, player.getUniqueId().toString()); log.setInt(3, count); log.setLong(4, order.price); log.executeUpdate();
                    }
                }
                db.commit();
                changed(player.getUniqueId(), item.getPort().getId(), item.getIdentifier());
                return money(total);
            } catch (Exception ex) {
                db.rollback();
                throw ex;
            } finally { if (shared()) me.bounser.nascraft.database.mysql.MariaDB.endSettle(db); }
        } catch (Exception ex) {
            Nascraft.getInstance().getLogger().severe("Bazaar fill failed for " + player.getUniqueId() + ": " + ex);
            if (paid && !mutationStarted && !buy && !inventoryEscrowed)
                InventoryManager.addItemsToInventory(player, item.getItemStack(), amount);
            if (paid && (mutationStarted || buy))
                Nascraft.getInstance().getLogger().severe("Check escrow and claims before refunding player " + player.getUniqueId());
            // -2 means the caller must NOT return externally escrowed items: the
            // commit outcome may be uncertain. Reconcile by fill/order/claim IDs.
            return paid && (mutationStarted || buy) ? -2 : -1;
        } finally { busy = false; }
    }

    public synchronized boolean cancel(Player player, long id) {
        if (busy) return false;
        busy = true;
        try (Connection db = DatabaseExecutor.getInstance().getConnection()) {
            db.setAutoCommit(false);
            // Lock the order row as well as the book: competing fill/cancel must serialize.
            String market, good;
            try (PreparedStatement sql = db.prepareStatement("SELECT market_id, identifier FROM bazaar_orders WHERE id=? AND owner=? AND remaining>0")) {
                sql.setLong(1, id); sql.setString(2, player.getUniqueId().toString());
                try (ResultSet row = sql.executeQuery()) {
                    if (!row.next()) return false;
                    market = row.getString(1); good = row.getString(2);
                    lockBook(db, market, good);
                }
            }
            String lockSuffix = me.bounser.nascraft.database.DatabaseManager.get().getDatabase()
                    instanceof me.bounser.nascraft.database.mysql.MariaDB ? " FOR UPDATE" : "";
            try (PreparedStatement sql = db.prepareStatement("SELECT side, price_cents, remaining, item_data FROM bazaar_orders WHERE id=? AND owner=? AND remaining>0" + lockSuffix)) {
                sql.setLong(1, id); sql.setString(2, player.getUniqueId().toString());
                try (ResultSet row = sql.executeQuery()) {
                    if (!row.next()) return false;
                    String side = row.getString(1); long total = product(row.getLong(2), row.getInt(3));
                    claim(db, player.getUniqueId().toString(), side.equals("BUY") ? "MONEY" : "ITEM", side.equals("BUY") ? total : row.getInt(3), row.getString(4));
                    try (PreparedStatement update = db.prepareStatement("UPDATE bazaar_orders SET remaining=0 WHERE id=? AND remaining>0")) {
                        update.setLong(1, id); if (update.executeUpdate() != 1) throw new SQLException("Order already closed");
                    }
                }
                db.commit();
                changed(player.getUniqueId(), market, good);
                return true;
            } catch (Exception ex) { db.rollback(); throw ex; }
        } catch (Exception ex) { Nascraft.getInstance().getLogger().warning("Cancel failed: " + ex); return false; }
        finally { busy = false; }
    }

    /**
     * Closes every open order of a market that no longer exists (a removed town market): each order's remaining
     * escrow becomes a claim for its owner (money for bids, the escrowed items for asks), exactly like a cancel,
     * in one transaction. Idempotent: on a shared database every shard may call it, only the first finds orders.
     * DB only (no Bukkit/Vault): safe off the main thread. Returns the number of orders closed, -1 on failure.
     * <p>
     * On a shared database the book mutex rows serialize this against fill/place/cancel, here as across shards, so
     * it does not take this object's monitor: holding it through the transaction would stall every main-thread
     * bazaar call until the commit. SQLite has no such row lock, so there the monitor still does the job.
     */
    public int closeMarket(String marketId) {
        boolean shared = me.bounser.nascraft.database.DatabaseManager.get().getDatabase()
                instanceof me.bounser.nascraft.database.mysql.MariaDB;
        if (shared) return closeOrders(marketId, true);
        synchronized (this) { return closeOrders(marketId, false); }
    }

    private int closeOrders(String marketId, boolean shared) {
        try (Connection db = DatabaseExecutor.getInstance().getConnection()) {
            db.setAutoCommit(false);
            try {
                List<String> goods = new ArrayList<>();
                try (PreparedStatement sql = db.prepareStatement("SELECT DISTINCT identifier FROM bazaar_orders WHERE market_id=? AND remaining>0 ORDER BY identifier")) {
                    sql.setString(1, marketId);
                    try (ResultSet rows = sql.executeQuery()) { while (rows.next()) goods.add(rows.getString(1)); }
                }
                // Same lock order as fill/cancel: the book mutex per good, then the order rows.
                for (String good : goods) lockBook(db, marketId, good);
                int closed = 0;
                try (PreparedStatement sql = db.prepareStatement("SELECT id, owner, side, price_cents, remaining, item_data FROM bazaar_orders WHERE market_id=? AND remaining>0 ORDER BY id" + (shared ? " FOR UPDATE" : ""))) {
                    sql.setString(1, marketId);
                    try (ResultSet row = sql.executeQuery()) {
                        while (row.next()) {
                            boolean bid = row.getString(3).equals("BUY");
                            int remaining = row.getInt(5);
                            claim(db, row.getString(2), bid ? "MONEY" : "ITEM", bid ? product(row.getLong(4), remaining) : remaining, row.getString(6));
                            try (PreparedStatement update = db.prepareStatement("UPDATE bazaar_orders SET remaining=0 WHERE id=? AND remaining>0")) {
                                update.setLong(1, row.getLong(1));
                                if (update.executeUpdate() != 1) throw new SQLException("Order already closed");
                            }
                            closed++;
                        }
                    }
                }
                db.commit();
                return closed;
            } catch (Exception ex) { db.rollback(); throw ex; }
            finally { db.setAutoCommit(true); }
        } catch (Exception ex) {
            Nascraft.getInstance().getLogger().severe("Closing the orders of removed market " + marketId + " failed (orders stay open and cancellable): " + ex);
            return -1;
        }
    }

    public List<String> orders(Player player) {
        List<String> list = new ArrayList<>();
        try (Connection db = DatabaseExecutor.getInstance().getConnection();
             PreparedStatement sql = db.prepareStatement("SELECT id, market_id, identifier, side, remaining, price_cents FROM bazaar_orders WHERE owner=? AND remaining>0 ORDER BY id")) {
            sql.setString(1, player.getUniqueId().toString());
            try (ResultSet rows = sql.executeQuery()) {
                while (rows.next()) list.add("#" + rows.getLong(1) + " " + rows.getString(2) + "/" + rows.getString(3) + " " + rows.getString(4) + " " + rows.getInt(5) + " @ " + money(rows.getLong(6)));
            }
        } catch (SQLException ex) { Nascraft.getInstance().getLogger().warning("Order lookup failed: " + ex); }
        return list;
    }

    /** Claim is marked before delivering it. Interrupted/uncertain external payouts require manual reconciliation. */
    public int collect(Player player) { return collect(player, -1); }

    /** Collect a single READY claim, or all READY claims when id is -1. Never retry DELIVERING. */
    public synchronized int collect(Player player, long idFilter) {
        if (busy) return 0;
        busy = true; int done = 0;
        try (Connection db = DatabaseExecutor.getInstance().getConnection();
             PreparedStatement sql = db.prepareStatement("SELECT id, kind, amount, item_data FROM bazaar_claims WHERE owner=? AND status='READY'" + (idFilter >= 0 ? " AND id=?" : "") + " ORDER BY id")) {
            sql.setString(1, player.getUniqueId().toString());
            if (idFilter >= 0) sql.setLong(2, idFilter);
            List<Object[]> claims = new ArrayList<>();
            try (ResultSet rows = sql.executeQuery()) {
                while (rows.next()) claims.add(new Object[]{rows.getLong(1), rows.getString(2), rows.getLong(3), rows.getString(4)});
            }
            for (Object[] row : claims) {
                long id = (Long) row[0], amount = (Long) row[2];
                ItemStack item = null;
                if (row[1].equals("ITEM")) {
                    item = decode((String) row[3]);
                    if (amount > Integer.MAX_VALUE || !InventoryManager.checkInventory(player, true, item, (int) amount)) continue;
                }
                try (PreparedStatement update = db.prepareStatement("UPDATE bazaar_claims SET status='DELIVERING' WHERE id=? AND status='READY'")) {
                    update.setLong(1, id); if (update.executeUpdate() != 1) continue;
                }
                boolean success;
                if (item != null) {
                    InventoryManager.addItemsToInventory(player, item, (int) amount); success = true;
                } else success = MoneyManager.getInstance().deposit(player, null, money(amount));
                if (success) {
                    try (PreparedStatement update = db.prepareStatement("UPDATE bazaar_claims SET status='DONE' WHERE id=? AND status='DELIVERING'")) {
                        update.setLong(1, id); update.executeUpdate();
                    }
                    done++;
                } else Nascraft.getInstance().getLogger().severe("Bazaar claim #" + id + " needs manual reconciliation (DELIVERING)");
            }
        } catch (Exception ex) { Nascraft.getInstance().getLogger().severe("Claim failed; inspect DELIVERING claims: " + ex); }
        finally { busy = false; }
        if (done > 0) changed(player.getUniqueId(), null, null);
        return done;
    }
}
