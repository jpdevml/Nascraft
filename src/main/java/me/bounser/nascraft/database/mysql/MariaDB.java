package me.bounser.nascraft.database.mysql;

import me.bounser.nascraft.database.DatabaseExecutor;
import me.bounser.nascraft.database.commands.ItemProperties;
import me.bounser.nascraft.database.sqlite.SQLite;
import me.bounser.nascraft.market.Port;
import me.bounser.nascraft.market.MarketManager;
import me.bounser.nascraft.market.unit.Item;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/** Shared MariaDB storage. SQLite's JDBC operations are reused, but never its schema or snapshot writes. */
public final class MariaDB extends SQLite {
    @Override public void connect() {
        createTables();
        connected = true;
    }

    @Override public void createTables() {
        try (Connection db = DatabaseExecutor.getInstance().getConnection()) {
            initializeSchema(db);
        } catch (SQLException ex) { throw new IllegalStateException("MariaDB schema initialization failed", ex); }
    }

    /** Exposed for integration tests against a real MariaDB instance. */
    public static void initializeSchema(Connection db) throws SQLException {
        try (Statement sql = db.createStatement()) {
            sql.execute("CREATE TABLE IF NOT EXISTS nascraft_schema (version INT NOT NULL PRIMARY KEY)");
            try (ResultSet rows = sql.executeQuery("SELECT version FROM nascraft_schema LIMIT 1")) {
                if (rows.next() && rows.getInt(1) != 1) throw new SQLException("Unsupported Nascraft schema version");
            }
            sql.execute("INSERT IGNORE INTO nascraft_schema(version) VALUES(1)");
            sql.execute("CREATE TABLE IF NOT EXISTS port_items (port_id VARCHAR(128) NOT NULL, identifier VARCHAR(128) NOT NULL, lastprice DOUBLE, lowest DOUBLE, highest DOUBLE, price_stock DOUBLE, stock INT, taxes DOUBLE, PRIMARY KEY(port_id,identifier))");
            for (String table : new String[]{"prices_day", "prices_month", "prices_history"})
                sql.execute("CREATE TABLE IF NOT EXISTS " + table + " (id BIGINT AUTO_INCREMENT PRIMARY KEY, port_id VARCHAR(128), day INT, date VARCHAR(64), identifier VARCHAR(128), price DOUBLE, volume INT, INDEX port_history(port_id,identifier,id), INDEX history_day(day))");
            sql.execute("CREATE TABLE IF NOT EXISTS trade_log (id BIGINT AUTO_INCREMENT PRIMARY KEY, port_id VARCHAR(128), uuid VARCHAR(36), day INT, date VARCHAR(64), identifier VARCHAR(128), amount INT, value VARCHAR(64), buy BOOLEAN, discord BOOLEAN, INDEX player_log(uuid,id), INDEX log_day(day))");
            sql.execute("CREATE TABLE IF NOT EXISTS bazaar_orders (id BIGINT AUTO_INCREMENT PRIMARY KEY, market_id VARCHAR(128) NOT NULL, identifier VARCHAR(128) NOT NULL, owner VARCHAR(36) NOT NULL, side VARCHAR(4) NOT NULL, price_cents BIGINT NOT NULL, remaining INT NOT NULL CHECK(remaining >= 0), item_data LONGTEXT NOT NULL, INDEX bazaar_match(market_id,identifier,side,price_cents,id), INDEX bazaar_owner(owner,remaining))");
            sql.execute("CREATE TABLE IF NOT EXISTS bazaar_claims (id BIGINT AUTO_INCREMENT PRIMARY KEY, owner VARCHAR(36) NOT NULL, kind VARCHAR(8) NOT NULL, amount BIGINT NOT NULL CHECK(amount > 0), item_data LONGTEXT, status VARCHAR(16) NOT NULL DEFAULT 'READY', INDEX bazaar_claim_owner(owner,status))");
            sql.execute("CREATE TABLE IF NOT EXISTS bazaar_fills (id BIGINT AUTO_INCREMENT PRIMARY KEY, order_id BIGINT NOT NULL, taker VARCHAR(36) NOT NULL, quantity INT NOT NULL, price_cents BIGINT NOT NULL)");
            sql.execute("CREATE TABLE IF NOT EXISTS discord_links (userid VARCHAR(20) PRIMARY KEY, uuid VARCHAR(36), nickname TEXT, INDEX link_uuid(uuid))");
            sql.execute("CREATE TABLE IF NOT EXISTS user_names (uuid VARCHAR(36) PRIMARY KEY, name TEXT)");
            sql.execute("CREATE TABLE IF NOT EXISTS market_schedule (task_id VARCHAR(160) PRIMARY KEY, next_run BIGINT NOT NULL)");
            sql.execute("CREATE TABLE IF NOT EXISTS market_mutex (market_id VARCHAR(128) NOT NULL, identifier VARCHAR(128) NOT NULL, PRIMARY KEY(market_id,identifier))");
            sql.execute("ALTER TABLE port_items ADD COLUMN IF NOT EXISTS factor DOUBLE DEFAULT 0, ADD COLUMN IF NOT EXISTS trend DOUBLE DEFAULT 0, ADD COLUMN IF NOT EXISTS trend_ticks INT DEFAULT 0, ADD COLUMN IF NOT EXISTS shock DOUBLE DEFAULT 0");
            sql.execute("CREATE TABLE IF NOT EXISTS portfolio (owner VARCHAR(36) NOT NULL, market_id VARCHAR(128) NOT NULL, identifier VARCHAR(128) NOT NULL, shares BIGINT NOT NULL, cost DOUBLE NOT NULL, PRIMARY KEY(owner,market_id,identifier))");
            sql.execute("CREATE TABLE IF NOT EXISTS market_news (id BIGINT AUTO_INCREMENT PRIMARY KEY, ts BIGINT NOT NULL, market_id VARCHAR(128), identifier VARCHAR(128), headline TEXT, move DOUBLE)");
            sql.execute("CREATE TABLE IF NOT EXISTS market_control (setting VARCHAR(64) PRIMARY KEY, value INT NOT NULL)");
            sql.execute("INSERT IGNORE INTO market_control(setting,value) VALUES('paused',0)");
        }
    }

    /** Propagates admin/settlement halts to every node. */
    public void setPaused(boolean paused) {
        try (Connection db = DatabaseExecutor.getInstance().getConnection();
             PreparedStatement sql = db.prepareStatement("UPDATE market_control SET value=? WHERE setting='paused'")) {
            sql.setInt(1, paused ? 1 : 0);
            if (sql.executeUpdate() != 1) throw new SQLException("Missing shared pause setting");
        } catch (SQLException ex) { throw new IllegalStateException("Cannot update shared trading status", ex); }
    }

    public boolean isPaused() {
        try (Connection db = DatabaseExecutor.getInstance().getConnection();
             Statement sql = db.createStatement();
             ResultSet row = sql.executeQuery("SELECT value FROM market_control WHERE setting='paused'")) {
            if (!row.next()) throw new SQLException("Missing shared pause setting");
            return row.getInt(1) != 0;
        } catch (SQLException ex) { throw new IllegalStateException("Cannot read shared trading status", ex); }
    }

    /** Never flush a local snapshot over updates performed on other servers. */
    @Override public void saveEverything() { }
    @Override public void saveItem(Item item) { }

    @Override public void retrieveItem(Item item) {
        if (item.isPlayerOnly()) return;
        try (Connection db = DatabaseExecutor.getInstance().getConnection()) {
            // First boot: exactly one server creates the initial stock row.
            try (PreparedStatement insert = db.prepareStatement("INSERT IGNORE INTO port_items(port_id,identifier,lastprice,lowest,highest,price_stock,stock,taxes) VALUES(?,?,?,?,?,?,?,?)")) {
                bindItem(insert, item); insert.executeUpdate();
            }
            ItemProperties.retrieveItem(db, item);
        } catch (SQLException ex) { throw new IllegalStateException("Could not load shared market state", ex); }
    }

    private static void bindItem(PreparedStatement sql, Item item) throws SQLException {
        sql.setString(1, item.getPort().getId()); sql.setString(2, item.getIdentifier());
        sql.setDouble(3, item.getPrice().getValue()); sql.setDouble(4, item.getPrice().getHistoricalLow());
        sql.setDouble(5, item.getPrice().getHistoricalHigh()); sql.setDouble(6, item.getPrice().getStock());
        sql.setInt(7, item.getStock()); sql.setDouble(8, item.getCollectedTaxes());
    }

    /**
     * What {@link #trade} returns when it could not lock the good in time (innodb_lock_wait_timeout, set short in
     * DatabaseExecutor) or get a connection: nothing ran and nothing moved, so the player can simply retry.
     */
    public static final double BUSY = -3;

    public static final String BUSY_MESSAGE = "The market is busy. Nothing was traded; try again in a moment.";

    /**
     * How long a transaction that already holds its locks, and may have moved money, waits for a table or global lock
     * taken after its own (a backup's FLUSH TABLES WITH READ LOCK does not wait for open transactions but blocks their
     * writes and COMMIT). Failing there would make a paid trade uncertain and stop trading everywhere, so it waits
     * longer than LOCK_WAIT_SECONDS, though less than the socket timeout so the server answers first.
     */
    public static final int SETTLE_WAIT_SECONDS = 8;

    /** Call once the transaction's locks are held, before its writes after money moves; {@link #endSettle} before the connection is returned. */
    public static void settle(Connection db) throws SQLException {
        try (Statement sql = db.createStatement()) { sql.execute("SET SESSION lock_wait_timeout=" + SETTLE_WAIT_SECONDS); }
    }

    /** Puts the pool's bound back. A failure means the connection is broken, and the pool drops broken connections. */
    public static void endSettle(Connection db) {
        try (Statement sql = db.createStatement()) { sql.execute("SET SESSION lock_wait_timeout=" + DatabaseExecutor.LOCK_WAIT_SECONDS); }
        catch (SQLException ignored) { }
    }

    /** A trade step inside {@link #tradeAll}'s transaction: returns a positive amount when it went through. */
    @FunctionalInterface
    public interface TradeAction { double run(Connection db) throws Exception; }

    /** {@link #tradeAll} with one step. */
    public double trade(Item item, TradeAction action) {
        return tradeAll(List.of(item), List.of(action))[0];
    }

    /**
     * Lock the authoritative goods, run each step on their latest state, and commit the resulting state in ONE
     * transaction. A step's own writes on {@code db} are kept only when it returns a positive amount.
     * <p>
     * Results, one per step: the step's own result; {@link #BUSY} for every step when the goods could not be locked
     * (nothing ran); and when the transaction fails after steps ran, -2 (outcome uncertain: money or items may have
     * moved, trading stops network-wide) for the failing step and every step that had gone through, -1 for the
     * steps that never ran.
     */
    public double[] tradeAll(List<Item> items, List<TradeAction> actions) {
        double[] results = new double[actions.size()];
        java.util.Arrays.fill(results, -1);
        List<Item> parents = new ArrayList<>();
        for (Item item : items) {
            Item parent = item.getParent() == null ? item : item.getParent();
            if (!parents.contains(parent)) parents.add(parent);
        }
        int step = -1;
        try (Connection db = DatabaseExecutor.getInstance().getConnection()) {
            db.setAutoCommit(false);
            try {
                lockItems(db, parents);
                settle(db);
                java.util.Set<Item> changed = new java.util.LinkedHashSet<>();
                for (step = 0; step < actions.size(); step++) {
                    java.sql.Savepoint before = db.setSavepoint();
                    results[step] = actions.get(step).run(db);
                    Item item = items.get(step);
                    if (results[step] > 0) changed.add(item.getParent() == null ? item : item.getParent());
                    else db.rollback(before);
                }
                step = actions.size();
                if (changed.isEmpty()) { db.rollback(); return results; }
                ItemProperties.saveItems(db, new ArrayList<>(changed));
                db.commit();
                for (Item parent : changed) parent.markSharedWrite();
                return results;
            } catch (Exception ex) {
                db.rollback();
                throw ex;
            } finally { endSettle(db); }
        } catch (Exception ex) {
            if (step < 0) {
                // Nothing ran: no money or items moved. A lock wait timing out is contention, not a fault.
                me.bounser.nascraft.Nascraft.getInstance().getLogger().warning("Market busy, trade refused: " + describe(parents) + ": " + ex);
                java.util.Arrays.fill(results, BUSY);
                return results;
            }
            for (int i = 0; i < results.length; i++)
                if (i == step || (i < step && results[i] > 0)) results[i] = -2;
            // A failed commit following a Vault/inventory transfer has an unknown outcome.
            MarketManager.getInstance().haltForError();
            me.bounser.nascraft.Nascraft.getInstance().getLogger().severe("Shared trade outcome uncertain for " + describe(parents) + "; trading stopped. Reconcile inventory, Vault and DB: " + ex);
            return results;
        }
    }

    private static String describe(List<Item> parents) {
        StringBuilder text = new StringBuilder();
        for (Item parent : parents) text.append(text.isEmpty() ? "" : ", ").append(parent.getPort().getId()).append('/').append(parent.getIdentifier());
        return text.toString();
    }

    /** Lock the goods' rows, one query per market so the database takes them in primary-key order, then re-read them. */
    private void lockItems(Connection db, List<Item> parents) throws SQLException {
        java.util.Map<String, List<Item>> byMarket = new java.util.TreeMap<>();
        for (Item parent : parents) byMarket.computeIfAbsent(parent.getPort().getId(), k -> new ArrayList<>()).add(parent);
        for (var market : byMarket.entrySet()) {
            String marks = String.join(",", java.util.Collections.nCopies(market.getValue().size(), "?"));
            try (PreparedStatement lock = db.prepareStatement("SELECT identifier FROM port_items WHERE port_id=? AND identifier IN (" + marks + ") ORDER BY port_id, identifier FOR UPDATE")) {
                lock.setString(1, market.getKey());
                for (int i = 0; i < market.getValue().size(); i++) lock.setString(i + 2, market.getValue().get(i).getIdentifier());
                int found = 0;
                try (ResultSet rows = lock.executeQuery()) { while (rows.next()) found++; }
                if (found != market.getValue().size()) throw new SQLException("Market item row missing");
            }
        }
        for (Item parent : parents) ItemProperties.retrieveItem(db, parent);
    }

    private static final int LOCK_WAIT_TIMEOUT = 1205, DEADLOCK = 1213;

    /** Single winner per scheduled tick throughout the network (database clock). */
    public boolean due(String task, long periodSeconds) {
        try (Connection db = DatabaseExecutor.getInstance().getConnection()) {
            db.setAutoCommit(false);
            try {
                try (PreparedStatement insert = db.prepareStatement("INSERT IGNORE INTO market_schedule(task_id,next_run) VALUES(?, UNIX_TIMESTAMP())")) {
                    insert.setString(1, task); insert.executeUpdate();
                }
                boolean run;
                try (PreparedStatement lock = db.prepareStatement("SELECT next_run, UNIX_TIMESTAMP() FROM market_schedule WHERE task_id=? FOR UPDATE")) {
                    lock.setString(1, task);
                    try (ResultSet row = lock.executeQuery()) { row.next(); run = row.getLong(1) <= row.getLong(2); }
                }
                if (run) try (PreparedStatement update = db.prepareStatement("UPDATE market_schedule SET next_run=UNIX_TIMESTAMP()+? WHERE task_id=?")) {
                    update.setLong(1, periodSeconds); update.setString(2, task); update.executeUpdate();
                }
                db.commit(); return run;
            } catch (SQLException ex) { db.rollback(); throw ex; }
        } catch (SQLException ex) {
            // Another shard holds this task's row past the lock wait: it is the one running the tick.
            if (ex.getErrorCode() == LOCK_WAIT_TIMEOUT || ex.getErrorCode() == DEADLOCK) return false;
            MarketManager.getInstance().haltForError();
            throw new IllegalStateException("Shared scheduler unavailable", ex);
        }
    }

    public void refresh(Item item) {
        try (Connection db = DatabaseExecutor.getInstance().getConnection()) {
            ItemProperties.retrieveItem(db, item);
        } catch (SQLException ex) {
            MarketManager.getInstance().haltForError();
            throw new IllegalStateException("Shared state refresh failed", ex);
        }
    }

    /** Every shared row in one query. Safe off the main thread: it only reads; apply the result on the main thread. */
    public java.util.Map<String, ItemProperties.State> readAll() {
        try (Connection db = DatabaseExecutor.getInstance().getConnection()) {
            return ItemProperties.retrieveAll(db, null, false);
        } catch (SQLException ex) { throw new IllegalStateException("Shared state refresh failed", ex); }
    }

    /**
     * One market-model tick for all of a market's managed goods in ONE transaction: lock the market's rows with one
     * query, tick each good on its latest state, write them back as one batch. Same result as {@link #marketTick}
     * per good, in a handful of round trips instead of four per good. Main thread (it mutates the goods).
     * Rows are locked in primary-key order, like {@link #restock}, so the two cannot deadlock.
     */
    public java.util.Map<Item, me.bounser.nascraft.market.unit.Price.News> marketTick(Port port, List<Item> goods) {
        java.util.Map<Item, me.bounser.nascraft.market.unit.Price.News> news = new java.util.LinkedHashMap<>();
        if (goods.isEmpty()) return news;
        boolean locked = false;
        try (Connection db = DatabaseExecutor.getInstance().getConnection()) {
            db.setAutoCommit(false);
            try {
                java.util.Map<String, ItemProperties.State> rows = ItemProperties.retrieveAll(db, port.getId(), true);
                settle(db);
                locked = true;
                for (Item item : goods) {
                    ItemProperties.State row = rows.get(ItemProperties.key(port.getId(), item.getIdentifier()));
                    if (row == null) throw new SQLException("Market item row missing: " + item.getIdentifier());
                    ItemProperties.apply(item, row);
                    var headline = item.getPrice().marketTick();
                    if (headline != null) news.put(item, headline);
                }
                ItemProperties.saveItems(db, goods);
                db.commit();
                for (Item item : goods) item.markSharedWrite();
                return news;
            } catch (Exception ex) { db.rollback(); throw ex; }
            finally { endSettle(db); }
        } catch (Exception ex) {
            if (!locked) {
                // Nothing changed yet: skip this tick (another shard or trade held the rows past the lock wait).
                me.bounser.nascraft.Nascraft.getInstance().getLogger().warning("Market tick skipped for " + port.getId() + ": " + ex);
                return java.util.Map.of();
            }
            MarketManager.getInstance().haltForError();
            me.bounser.nascraft.Nascraft.getInstance().getLogger().severe("Market tick failed for " + port.getId() + "; trading stopped: " + ex);
            return java.util.Map.of();
        }
    }

    public void noise(Item item) {
        trade(item, db -> {
            item.getPrice().applyNoise();
            return 1.0;
        });
    }

    /** One market-model tick on the authoritative row; the headline (if any) is returned to the caller. */
    public me.bounser.nascraft.market.unit.Price.News marketTick(Item item) {
        me.bounser.nascraft.market.unit.Price.News[] news = new me.bounser.nascraft.market.unit.Price.News[1];
        trade(item, db -> {
            news[0] = item.getPrice().marketTick();
            return 1.0;
        });
        return news[0];
    }

    /** All goods at a port restock as one transaction. A failed tick is never partially applied. */
    public void restock(Port port) {
        if (!port.isTradingOpen()) return;
        List<Item> goods = new ArrayList<>(port.getParentItems());
        goods.removeIf(Item::isPlayerOnly);
        goods.sort(java.util.Comparator.comparing(Item::getIdentifier));
        boolean locked = false;
        try (Connection db = DatabaseExecutor.getInstance().getConnection()) {
            db.setAutoCommit(false);
            try {
                // One locking read of the market's rows (primary-key order, like marketTick), one batched write.
                java.util.Map<String, ItemProperties.State> rows = ItemProperties.retrieveAll(db, port.getId(), true);
                settle(db);
                locked = true;
                List<Item> written = new ArrayList<>();
                for (Item item : goods) {
                    ItemProperties.State row = rows.get(ItemProperties.key(port.getId(), item.getIdentifier()));
                    if (row == null) {
                        // A town market's row is created before the market opens; a good added to the town template
                        // since then is skipped here (seeded on the next load) instead of halting the network.
                        if (port.isTownMarket()) continue;
                        throw new SQLException("Market item row missing: " + item.getIdentifier());
                    }
                    ItemProperties.apply(item, row);
                    port.restockGood(item);
                    written.add(item);
                }
                ItemProperties.saveItems(db, written);
                goods = written;
                db.commit();
                for (Item item : goods) item.markSharedWrite();
            } catch (Exception ex) { db.rollback(); throw ex; }
            finally { endSettle(db); }
        } catch (Exception ex) {
            if (!locked) {
                // Nothing changed yet: skip this restock (the rows stayed locked past the lock wait).
                me.bounser.nascraft.Nascraft.getInstance().getLogger().warning("Restock skipped for " + port.getId() + ": " + ex);
                return;
            }
            MarketManager.getInstance().haltForError();
            throw new IllegalStateException("Restock failed; trading stopped", ex);
        }
    }
}
