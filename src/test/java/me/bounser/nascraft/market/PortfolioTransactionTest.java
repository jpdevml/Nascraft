package me.bounser.nascraft.market;

import me.bounser.nascraft.config.Config;
import me.bounser.nascraft.database.Database;
import me.bounser.nascraft.database.DatabaseExecutor;
import me.bounser.nascraft.database.DatabaseManager;
import me.bounser.nascraft.database.mysql.MariaDB;
import me.bounser.nascraft.managers.MoneyManager;
import me.bounser.nascraft.market.unit.Item;
import me.bounser.nascraft.market.unit.Price;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.mockito.MockedStatic;

import java.io.File;
import java.sql.*;
import java.util.List;
import java.util.UUID;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Share trades keep the position and the money together: the position is written in the trade's transaction before
 * any money moves, so a failed write moves no money, a failed payment leaves the position as it was, and a stale
 * cached position (another server traded since) is never sold. Runs on SQLite always, and on MariaDB when
 * NASCRAFT_TEST_MARIADB_URL is set (as MariaDBIntegrationTest).
 */
@RunWith(Parameterized.class)
public class PortfolioTransactionTest {

    @Parameterized.Parameters(name = "{0}")
    public static List<Object[]> databases() { return List.of(new Object[]{"sqlite"}, new Object[]{"mariadb"}); }

    private final String kind;
    public PortfolioTransactionTest(String kind) { this.kind = kind; }

    private final List<MockedStatic<?>> statics = new java.util.ArrayList<>();
    private String url, user, password;
    private File sqliteFile;
    private MoneyManager money;
    private Player player;
    private Item item;
    private Price price;
    private MarketManager markets;
    private final String market = "test-" + UUID.randomUUID();

    private Connection connect() throws SQLException { return DriverManager.getConnection(url, user, password); }

    @Before public void setUp() throws Exception {
        Database database;
        if (kind.equals("mariadb")) {
            url = System.getenv("NASCRAFT_TEST_MARIADB_URL");
            assumeTrue("Set NASCRAFT_TEST_MARIADB_URL to run against MariaDB", url != null && !url.isBlank());
            user = System.getenv().getOrDefault("NASCRAFT_TEST_MARIADB_USER", "root");
            password = System.getenv().getOrDefault("NASCRAFT_TEST_MARIADB_PASSWORD", "");
            try (Connection db = connect()) { MariaDB.initializeSchema(db); }
            database = new MariaDB();
        } else {
            sqliteFile = File.createTempFile("portfolio", ".db");
            url = "jdbc:sqlite:" + sqliteFile;
            try (Connection db = connect(); Statement sql = db.createStatement()) {
                sql.execute("CREATE TABLE portfolio (owner TEXT NOT NULL, market_id TEXT NOT NULL, identifier TEXT NOT NULL, shares INTEGER NOT NULL, cost DOUBLE NOT NULL, PRIMARY KEY(owner, market_id, identifier))");
            }
            database = mock(Database.class);
        }
        try (Connection db = connect(); PreparedStatement sql = db.prepareStatement(
                kind.equals("mariadb") ? "INSERT INTO port_items(port_id,identifier,lastprice,lowest,highest,price_stock,stock,taxes) VALUES(?,?,10,10,10,0,100,0)"
                        : "SELECT ?, ?")) {
            sql.setString(1, market); sql.setString(2, "iron"); sql.execute();
        }

        DatabaseExecutor executor = mock(DatabaseExecutor.class);
        when(executor.getConnection()).thenAnswer(inv -> connect());
        DatabaseManager manager = mock(DatabaseManager.class);
        when(manager.getDatabase()).thenReturn(database);
        Config config = mock(Config.class);
        when(config.getSharesEnabled()).thenReturn(true);
        when(config.getSharesFee()).thenReturn(0.0);
        when(config.getSharesMax()).thenReturn(1000L);
        markets = mock(MarketManager.class);
        when(markets.getActive()).thenReturn(true);
        money = mock(MoneyManager.class);
        when(money.hasEnoughMoney(any(), anyDouble())).thenReturn(true);
        when(money.withdraw(any(), any(), anyDouble())).thenReturn(true);
        when(money.deposit(any(), any(), anyDouble())).thenReturn(true);

        stub(DatabaseExecutor.class).when(DatabaseExecutor::getInstance).thenReturn(executor);
        stub(DatabaseManager.class).when(DatabaseManager::get).thenReturn(manager);
        stub(Config.class).when(Config::getInstance).thenReturn(config);
        stub(MarketManager.class).when(MarketManager::getInstance).thenReturn(markets);
        stub(MoneyManager.class).when(MoneyManager::getInstance).thenReturn(money);
        me.bounser.nascraft.Nascraft plugin = mock(me.bounser.nascraft.Nascraft.class);
        when(plugin.getLogger()).thenReturn(java.util.logging.Logger.getAnonymousLogger());
        stub(me.bounser.nascraft.Nascraft.class).when(me.bounser.nascraft.Nascraft::getInstance).thenReturn(plugin);

        Port port = mock(Port.class);
        when(port.getId()).thenReturn(market);
        price = mock(Price.class);
        when(price.shareCost(anyLong(), anyBoolean())).thenAnswer(inv -> 10.0 * (long) inv.getArgument(0));
        item = mock(Item.class);
        when(item.isParent()).thenReturn(true);
        when(item.getPort()).thenReturn(port);
        when(item.getIdentifier()).thenReturn("iron");
        when(item.getName()).thenReturn("Iron");
        when(item.getPrice()).thenReturn(price);
        me.bounser.nascraft.managers.currencies.Currency currency = mock(me.bounser.nascraft.managers.currencies.Currency.class);
        when(currency.getDecimalPrecission()).thenReturn(2);
        when(item.getCurrency()).thenReturn(currency);
        player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        Portfolio.get().forget(player.getUniqueId());
    }

    private <T> MockedStatic<T> stub(Class<T> type) {
        MockedStatic<T> mocked = mockStatic(type);
        statics.add(mocked);
        return mocked;
    }

    @After public void tearDown() throws Exception {
        for (MockedStatic<?> s : statics) s.close();
        if (kind.equals("mariadb") && url != null) try (Connection db = connect(); Statement sql = db.createStatement()) {
            sql.execute("DROP TRIGGER IF EXISTS portfolio_fail_insert");
            sql.execute("DROP TRIGGER IF EXISTS portfolio_fail_delete");
            sql.execute("DELETE FROM portfolio WHERE market_id='" + market + "'");
            sql.execute("DELETE FROM port_items WHERE port_id='" + market + "'");
        }
        if (sqliteFile != null) sqliteFile.delete();
    }

    private long storedShares() throws SQLException {
        try (Connection db = connect(); PreparedStatement sql = db.prepareStatement("SELECT shares FROM portfolio WHERE owner=? AND market_id=? AND identifier='iron'")) {
            sql.setString(1, player.getUniqueId().toString()); sql.setString(2, market);
            try (ResultSet row = sql.executeQuery()) { return row.next() ? row.getLong(1) : 0; }
        }
    }

    private void failPortfolioWrites() throws SQLException {
        try (Connection db = connect(); Statement sql = db.createStatement()) {
            if (kind.equals("mariadb")) {
                sql.execute("CREATE TRIGGER portfolio_fail_insert BEFORE INSERT ON portfolio FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='write failed'");
                sql.execute("CREATE TRIGGER portfolio_fail_delete BEFORE DELETE ON portfolio FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='write failed'");
            } else {
                sql.execute("CREATE TRIGGER portfolio_fail_insert BEFORE INSERT ON portfolio BEGIN SELECT RAISE(ABORT, 'write failed'); END");
                sql.execute("CREATE TRIGGER portfolio_fail_delete BEFORE DELETE ON portfolio BEGIN SELECT RAISE(ABORT, 'write failed'); END");
            }
        }
    }

    @Test public void buyAndSellStoreThePositionWithTheMoney() throws Exception {
        assertEquals("Bought 5 shares of Iron for 50.0.", Portfolio.get().buy(player, item, 5));
        assertEquals(5, storedShares());
        verify(money).withdraw(any(OfflinePlayer.class), any(), eq(50.0));
        assertTrue(Portfolio.get().sell(player, item, 2).startsWith("Sold 2 shares of Iron for 20.0"));
        assertEquals(3, storedShares());
        verify(money).deposit(any(OfflinePlayer.class), any(), eq(20.0));
    }

    @Test public void failedPaymentLeavesNoPosition() throws Exception {
        when(money.withdraw(any(), any(), anyDouble())).thenReturn(false);
        assertEquals("Payment failed.", Portfolio.get().buy(player, item, 5));
        assertEquals(0, storedShares());
        assertEquals(0, Portfolio.get().shares(player.getUniqueId(), item));
    }

    /** Vault may have paid despite reporting failure: the shares stay sold and trading stops, as for goods. */
    @Test public void failedPayoutIsQuarantined() throws Exception {
        Portfolio.get().buy(player, item, 5);
        when(money.deposit(any(), any(), anyDouble())).thenReturn(false);
        when(money.balanceOrNaN(any())).thenReturn(100.0, 150.0); // the balance moved: maybe paid
        assertEquals("Payout uncertain; contact an administrator before retrying.", Portfolio.get().sell(player, item, 5));
        assertEquals(0, storedShares());
        assertEquals(0, Portfolio.get().shares(player.getUniqueId(), item));
        verify(price, never()).impact(-5);
        verify(markets, times(kind.equals("mariadb") ? 1 : 0)).stop();
    }

    /** A refused payout that provably paid nothing (balance unchanged) fails that sale only: shares kept, trading on. */
    @Test public void refusedPayoutWithUnchangedBalanceKeepsTheShares() throws Exception {
        Portfolio.get().buy(player, item, 5);
        when(money.deposit(any(), any(), anyDouble())).thenReturn(false);
        when(money.balanceOrNaN(any())).thenReturn(100.0, 100.0);
        assertEquals("Payment failed; you still hold the shares.", Portfolio.get().sell(player, item, 5));
        assertEquals(5, storedShares());
        assertEquals(5, Portfolio.get().shares(player.getUniqueId(), item));
        verify(markets, never()).stop();
    }

    /** An unreadable balance proves nothing: quarantined as before. */
    @Test public void refusedPayoutWithUnreadableBalanceIsQuarantined() throws Exception {
        Portfolio.get().buy(player, item, 5);
        when(money.deposit(any(), any(), anyDouble())).thenReturn(false);
        when(money.balanceOrNaN(any())).thenReturn(Double.NaN);
        assertEquals("Payout uncertain; contact an administrator before retrying.", Portfolio.get().sell(player, item, 5));
        assertEquals(0, storedShares());
        verify(markets, times(kind.equals("mariadb") ? 1 : 0)).stop();
    }

    @Test public void failedPositionWriteMovesNoMoney() throws Exception {
        Portfolio.get().buy(player, item, 5);
        failPortfolioWrites();
        assertFalse(Portfolio.get().sell(player, item, 5).startsWith("Sold"));
        assertFalse(Portfolio.get().buy(player, item, 1).startsWith("Bought"));
        verify(money, never()).deposit(any(), any(), anyDouble());
        verify(money, times(1)).withdraw(any(), any(), anyDouble()); // only the first buy
        assertEquals(5, storedShares());
    }

    @Test public void sharesInAGoodThatGainedElasticityAreRefundedAtCost() throws Exception {
        Portfolio.get().buy(player, item, 5);
        when(price.getElasticity()).thenReturn(1f);
        when(price.shareCost(anyLong(), anyBoolean())).thenAnswer(inv -> 30.0 * (long) inv.getArgument(0)); // pumped
        assertEquals("Shares can't be traded in that good.", Portfolio.get().buy(player, item, 1));
        assertTrue(Portfolio.get().sell(player, item, 2).startsWith("Sold 2 shares of Iron for 20.0"));
        verify(money).deposit(any(OfflinePlayer.class), any(), eq(20.0));
        verify(price, never()).impact(-2);
        assertEquals(3, storedShares());
    }

    /** However a refunded position is split, the refunds add up to at most its cost (and lose under a cent). */
    @Test public void refundSplitsNeverPayMoreThanTheCost() throws Exception {
        java.util.Random r = new java.util.Random(7);
        double[] paid = {0};
        when(money.deposit(any(), any(), anyDouble())).thenAnswer(inv -> { paid[0] += (double) inv.getArgument(2); return true; });
        for (int split = 0; split < 3; split++) {
            when(price.getElasticity()).thenReturn(0f);
            when(price.shareCost(anyLong(), anyBoolean())).thenAnswer(inv -> 0.0965 * (long) inv.getArgument(0));
            assertTrue(Portfolio.get().buy(player, item, 1000).startsWith("Bought 1000 shares"));
            double cost = 96.50;
            when(price.getElasticity()).thenReturn(1f); // refund at cost from now on
            paid[0] = 0;
            long left = 1000;
            while (left > 0) {
                long n = split == 0 ? 1 : split == 1 ? 1 + r.nextInt(7) : 1 + r.nextInt((int) left);
                n = Math.min(n, left);
                String result = Portfolio.get().sell(player, item, n);
                if (!result.startsWith("Sold")) { // a piece worth under a cent: sell the rest at once
                    assertTrue(result, Portfolio.get().sell(player, item, left).startsWith("Sold"));
                    break;
                }
                left -= n;
            }
            assertEquals(0, storedShares());
            long paidCents = Math.round(paid[0] * 100);
            assertTrue("split " + split + " refunded " + paid[0] + " for a cost of " + cost, paidCents <= 9650);
            assertTrue("split " + split + " refunded " + paid[0] + " for a cost of " + cost, paidCents >= 9649);
        }
    }

    @Test public void staleCachedPositionIsNeverSold() throws Exception {
        Portfolio.get().buy(player, item, 5);
        assertEquals(5, Portfolio.get().shares(player.getUniqueId(), item)); // this server's cache
        try (Connection db = connect(); PreparedStatement sql = db.prepareStatement("DELETE FROM portfolio WHERE owner=?")) {
            sql.setString(1, player.getUniqueId().toString()); sql.executeUpdate(); // sold on another server
        }
        assertEquals("You don't hold shares of Iron.", Portfolio.get().sell(player, item, 5));
        verify(money, never()).deposit(any(), any(), anyDouble());
    }
}
