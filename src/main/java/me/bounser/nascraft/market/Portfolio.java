package me.bounser.nascraft.market;

import me.bounser.nascraft.Nascraft;
import me.bounser.nascraft.config.Config;
import me.bounser.nascraft.database.DatabaseExecutor;
import me.bounser.nascraft.database.DatabaseManager;
import me.bounser.nascraft.database.mysql.MariaDB;
import me.bounser.nascraft.managers.MoneyManager;
import me.bounser.nascraft.market.unit.Item;
import me.bounser.nascraft.market.unit.Price;
import org.bukkit.entity.Player;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Shares: cash-settled positions in a market's managed goods. Buying walks the price up the impact curve
 * and selling walks it down, plus a fee each way, so a round trip always costs money; profit only comes
 * from the market moving. Positions live in the {@code portfolio} table, cached per player.
 */
public final class Portfolio {

    public record Position(String market, String identifier, long shares, double cost) {
        public String key() { return market + ":" + identifier; }
    }

    private static final Portfolio INSTANCE = new Portfolio();
    public static Portfolio get() { return INSTANCE; }

    private final Map<UUID, Map<String, Position>> cache = new ConcurrentHashMap<>();

    public Map<String, Position> positions(UUID owner) {
        return cache.computeIfAbsent(owner, this::load);
    }

    public void forget(UUID owner) { cache.remove(owner); }

    private Map<String, Position> load(UUID owner) {
        Map<String, Position> map = new ConcurrentHashMap<>();
        try (Connection db = DatabaseExecutor.getInstance().getConnection();
             PreparedStatement sql = db.prepareStatement("SELECT market_id, identifier, shares, cost FROM portfolio WHERE owner=? AND shares>0")) {
            sql.setString(1, owner.toString());
            try (ResultSet rows = sql.executeQuery()) {
                while (rows.next()) {
                    Position p = new Position(rows.getString(1), rows.getString(2), rows.getLong(3), rows.getDouble(4));
                    map.put(p.key(), p);
                }
            }
        } catch (SQLException ex) { Nascraft.getInstance().getLogger().warning("Portfolio load failed: " + ex); }
        return map;
    }

    /** The stored position, row-locked on a shared database until the trade's transaction ends. */
    private static Position read(Connection db, UUID owner, Item item) throws SQLException {
        String lock = DatabaseManager.get().getDatabase() instanceof MariaDB ? " FOR UPDATE" : "";
        try (PreparedStatement sql = db.prepareStatement("SELECT shares, cost FROM portfolio WHERE owner=? AND market_id=? AND identifier=?" + lock)) {
            sql.setString(1, owner.toString()); sql.setString(2, item.getPort().getId()); sql.setString(3, item.getIdentifier());
            try (ResultSet row = sql.executeQuery()) {
                return row.next() && row.getLong(1) > 0 ? new Position(item.getPort().getId(), item.getIdentifier(), row.getLong(1), row.getDouble(2)) : null;
            }
        }
    }

    private static void write(Connection db, UUID owner, Position p) throws SQLException {
        if (p.shares() <= 0) {
            try (PreparedStatement sql = db.prepareStatement("DELETE FROM portfolio WHERE owner=? AND market_id=? AND identifier=?")) {
                sql.setString(1, owner.toString()); sql.setString(2, p.market()); sql.setString(3, p.identifier());
                sql.executeUpdate();
            }
            return;
        }
        try (PreparedStatement sql = db.prepareStatement("REPLACE INTO portfolio(owner, market_id, identifier, shares, cost) VALUES(?,?,?,?,?)")) {
            sql.setString(1, owner.toString()); sql.setString(2, p.market()); sql.setString(3, p.identifier());
            sql.setLong(4, p.shares()); sql.setDouble(5, p.cost());
            sql.executeUpdate();
        }
    }

    public Position position(UUID owner, Item item) {
        return positions(owner).get(item.getPort().getId() + ":" + item.getIdentifier());
    }

    public long shares(UUID owner, Item item) {
        Position p = position(owner, item);
        return p == null ? 0 : p.shares();
    }

    /**
     * Shares trade only in goods without elasticity. A share moves the factor but not the stock, while a goods trade
     * moves both, so with a stock term in the price a loop of goods and share trades ends where it started with
     * more money than it began with.
     */
    public static boolean tradable(Item item) {
        return listed(item) && item.getPrice().getElasticity() == 0;
    }

    private static boolean listed(Item item) {
        // Not on town markets: they can disappear (town deleted / tier 0), which would strand the shares.
        return item != null && item.isParent() && !item.isPlayerOnly() && !item.isSellOnly() && !item.getPort().isTownMarket()
                && Config.getInstance().getSharesEnabled();
    }

    /**
     * What {@code units} shares cost right now (buy) or pay (sell), fee included. Rounded against the player as goods
     * are (Price.againstPlayer): to nearest, selling one share at a time after a bulk buy would round its way to a profit.
     */
    public static double quote(Item item, long units, boolean buy) {
        double fee = Config.getInstance().getSharesFee();
        double mid = item.getPrice().shareCost(units, buy);
        return Price.againstPlayer(buy ? mid * (1 + fee) : mid * (1 - fee), item.getCurrency().getDecimalPrecission(), buy);
    }

    /**
     * What selling {@code units} of the position pays. Shares left in a good that gained elasticity are refunded at
     * their cost: any market price could be pushed up by goods trades around the sale. The refund rounds down and
     * sell() takes exactly what it paid off the cost, so however the position is split the refunds never add up
     * to more than its cost.
     */
    private static double payout(Item item, Position p, long units) {
        return tradable(item) ? quote(item, units, false)
                : Price.againstPlayer(p.cost() * units / p.shares(), item.getCurrency().getDecimalPrecission(), false);
    }

    /** What the position pays if sold now. */
    public static double value(Item item, Position p) { return p == null || p.shares() <= 0 ? 0 : payout(item, p, p.shares()); }

    public static double round(double money) { return Math.round(money * 100.0) / 100.0; }

    /**
     * Returns a message for the player. The position is read and written in the same transaction as the price row,
     * before any money moves: a failed write moves no money, and another server never reads a position the money
     * has already moved past.
     */
    public String buy(Player player, Item item, long units) {
        if (!tradable(item)) return "Shares can't be traded in that good.";
        if (!MarketManager.getInstance().getActive()) return "The exchange is closed.";
        if (units <= 0) return "Choose how many shares.";
        UUID owner = player.getUniqueId();
        long max = Config.getInstance().getSharesMax();
        Position[] next = {null};
        String[] error = {null};
        double paid = run(owner, item, db -> {
            Position old = read(db, owner, item);
            long held = old == null ? 0 : old.shares();
            if (held + units > max) { error[0] = "You can hold at most " + max + " shares of " + item.getName() + "."; return -1; }
            double cost = quote(item, units, true);
            if (cost <= 0) { error[0] = "That good has no price right now."; return -1; }
            if (!MoneyManager.getInstance().hasEnoughMoney(player, cost)) { error[0] = "You need " + cost + " for that."; return -1; }
            next[0] = new Position(item.getPort().getId(), item.getIdentifier(), held + units, (old == null ? 0 : old.cost()) + cost);
            write(db, owner, next[0]);
            if (!MoneyManager.getInstance().withdraw(player, item.getCurrency(), cost)) { error[0] = "Payment failed."; return -1; }
            item.getPrice().impact(units);
            return cost;
        });
        if (error[0] != null) return error[0];
        if (paid == MariaDB.BUSY) return MariaDB.BUSY_MESSAGE;
        if (paid <= 0) return UNCERTAIN;
        positions(owner).put(next[0].key(), next[0]);
        return "Bought " + units + " shares of " + item.getName() + " for " + round(paid) + ".";
    }

    public String sell(Player player, Item item, long units) {
        if (!listed(item)) return "Shares can't be traded in that good.";
        if (!MarketManager.getInstance().getActive()) return "The exchange is closed.";
        UUID owner = player.getUniqueId();
        boolean refund = !tradable(item);
        Position[] before = {null}, next = {null};
        String[] error = {null};
        boolean[] payoutUncertain = {false};
        double got = run(owner, item, db -> {
            Position old = read(db, owner, item);
            if (units <= 0 || old == null) { error[0] = "You don't hold shares of " + item.getName() + "."; return -1; }
            long sold = Math.min(units, old.shares());
            double pay = payout(item, old, sold);
            if (pay <= 0) { error[0] = "Those shares are worth nothing right now."; return -1; }
            before[0] = old;
            double left = refund ? Math.max(0, old.cost() - pay) : old.cost() * (old.shares() - sold) / (double) old.shares();
            next[0] = new Position(old.market(), old.identifier(), old.shares() - sold, left);
            write(db, owner, next[0]);
            double balanceBefore = MoneyManager.getInstance().balanceOrNaN(player);
            if (!MoneyManager.getInstance().deposit(player, item.getCurrency(), pay)) {
                // The balance did not move: nothing was paid, so roll the sale back and fail this trade only.
                if (balanceBefore == MoneyManager.getInstance().balanceOrNaN(player)) { error[0] = "Payment failed; you still hold the shares."; return -1; }
                // Vault's failure response can't prove nothing was paid: keep the shares sold (commit) and quarantine,
                // as Item.sellManaged does, rather than hand back shares that may already be paid for.
                payoutUncertain[0] = true; return pay;
            }
            if (!refund) item.getPrice().impact(-sold);
            return pay;
        });
        if (error[0] != null) return error[0];
        if (got == MariaDB.BUSY) return MariaDB.BUSY_MESSAGE;
        if (got <= 0) return UNCERTAIN;
        if (payoutUncertain[0]) {
            forget(owner);
            Nascraft.getInstance().getLogger().severe("Share sale payout uncertain for " + owner + ": " + (before[0].shares() - next[0].shares())
                    + " shares of " + item.getIdentifier() + " at " + item.getPort().getId() + " for " + got + ". Reconcile before refunding.");
            if (DatabaseManager.get().getDatabase() instanceof MariaDB) MarketManager.getInstance().haltForError();
            return "Payout uncertain; contact an administrator before retrying.";
        }
        if (next[0].shares() <= 0) positions(owner).remove(next[0].key());
        else positions(owner).put(next[0].key(), next[0]);
        long sold = before[0].shares() - next[0].shares();
        double pl = got - (before[0].cost() - next[0].cost());
        return "Sold " + sold + " shares of " + item.getName() + " for " + round(got) + " (" + (pl >= 0 ? "+" : "") + round(pl) + ").";
    }

    private static final String UNCERTAIN = "Trade outcome uncertain. Trading stopped; contact an administrator before retrying.";

    /**
     * One transaction around the trade: on a shared database the good's row is locked and re-read first, so every
     * shard prices off the same state. Anything but a positive result rolls back. The cached positions are dropped
     * unless the trade committed, so they are re-read from the database.
     */
    private double run(UUID owner, Item item, MariaDB.TradeAction action) {
        double result;
        if (DatabaseManager.get().getDatabase() instanceof MariaDB maria) {
            result = maria.trade(item, action);
        } else {
            result = -2;
            try (Connection db = DatabaseExecutor.getInstance().getConnection()) {
                db.setAutoCommit(false);
                try {
                    result = action.run(db);
                    if (result > 0) db.commit(); else db.rollback();
                } catch (Exception ex) { db.rollback(); throw ex; }
            } catch (Exception ex) {
                result = -2;
                Nascraft.getInstance().getLogger().severe("Share trade outcome uncertain for " + owner + " on " + item.getIdentifier() + "; reconcile Vault and the portfolio table: " + ex);
            }
        }
        if (result <= 0) forget(owner);
        return result;
    }

    public List<Position> list(UUID owner) {
        List<Position> list = new ArrayList<>(positions(owner).values());
        list.sort((a, b) -> a.key().compareTo(b.key()));
        return list;
    }
}
