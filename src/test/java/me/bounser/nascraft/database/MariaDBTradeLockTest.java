package me.bounser.nascraft.database;

import me.bounser.nascraft.database.mysql.MariaDB;
import me.bounser.nascraft.market.MarketManager;
import me.bounser.nascraft.market.Port;
import me.bounser.nascraft.market.unit.Item;
import me.bounser.nascraft.market.unit.Price;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;

import java.sql.*;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;
import static org.mockito.Mockito.*;

/**
 * Shared trades against a real MariaDB with the pool's connection settings: a lock held by another shard costs a
 * bounded wait and a refused trade (nothing ran, trading continues), and several trades settle in one transaction.
 * Needs NASCRAFT_TEST_MARIADB_HOST/PORT/NAME (plus USER and PASSWORD), as the pool builds its own URL.
 */
public class MariaDBTradeLockTest {

    private final List<MockedStatic<?>> statics = new ArrayList<>();
    private String url, user, password;
    private MarketManager markets;
    private final String market = "lock-" + UUID.randomUUID();
    private final MariaDB maria = new MariaDB();

    private Connection connect() throws SQLException { return DriverManager.getConnection(url, user, password); }

    @Before public void setUp() throws Exception {
        String host = System.getenv("NASCRAFT_TEST_MARIADB_HOST");
        assumeTrue("Set NASCRAFT_TEST_MARIADB_HOST/PORT/NAME to run against MariaDB", host != null && !host.isBlank());
        url = DatabaseExecutor.mariadbUrl(host, Integer.parseInt(System.getenv("NASCRAFT_TEST_MARIADB_PORT")),
                System.getenv("NASCRAFT_TEST_MARIADB_NAME"), false);
        user = System.getenv().getOrDefault("NASCRAFT_TEST_MARIADB_USER", "root");
        password = System.getenv().getOrDefault("NASCRAFT_TEST_MARIADB_PASSWORD", "");
        try (Connection db = connect(); Statement sql = db.createStatement()) {
            MariaDB.initializeSchema(db);
            for (String good : new String[]{"iron", "gold"})
                sql.execute("INSERT INTO port_items(port_id,identifier,lastprice,lowest,highest,price_stock,stock,taxes) VALUES('" + market + "','" + good + "',10,10,10,0,100,0)");
            sql.execute("INSERT INTO market_schedule(task_id,next_run) VALUES('" + market + "', 0)");
        }
        DatabaseExecutor executor = mock(DatabaseExecutor.class);
        when(executor.getConnection()).thenAnswer(inv -> connect());
        markets = mock(MarketManager.class);
        me.bounser.nascraft.Nascraft plugin = mock(me.bounser.nascraft.Nascraft.class);
        when(plugin.getLogger()).thenReturn(java.util.logging.Logger.getAnonymousLogger());
        stub(DatabaseExecutor.class).when(DatabaseExecutor::getInstance).thenReturn(executor);
        stub(MarketManager.class).when(MarketManager::getInstance).thenReturn(markets);
        stub(me.bounser.nascraft.Nascraft.class).when(me.bounser.nascraft.Nascraft::getInstance).thenReturn(plugin);
    }

    private <T> MockedStatic<T> stub(Class<T> type) {
        MockedStatic<T> mocked = mockStatic(type);
        statics.add(mocked);
        return mocked;
    }

    @After public void tearDown() throws Exception {
        for (MockedStatic<?> s : statics) s.close();
        if (url == null) return;
        try (Connection db = connect(); Statement sql = db.createStatement()) {
            sql.execute("DELETE FROM port_items WHERE port_id='" + market + "'");
            sql.execute("DELETE FROM portfolio WHERE market_id='" + market + "'");
            sql.execute("DELETE FROM market_schedule WHERE task_id='" + market + "'");
        }
    }

    private Item good(String identifier) {
        Port port = mock(Port.class);
        when(port.getId()).thenReturn(market);
        Item item = mock(Item.class);
        when(item.getPort()).thenReturn(port);
        when(item.getIdentifier()).thenReturn(identifier);
        when(item.getPrice()).thenReturn(mock(Price.class));
        return item;
    }

    /** A trade step whose effect is a portfolio row, so the test can see which steps committed. */
    private MariaDB.TradeAction step(String owner, double result) {
        return db -> {
            try (PreparedStatement sql = db.prepareStatement("INSERT INTO portfolio(owner,market_id,identifier,shares,cost) VALUES(?,?,'iron',1,0)")) {
                sql.setString(1, owner); sql.setString(2, market); sql.executeUpdate();
            }
            if (Double.isNaN(result)) throw new IllegalStateException("payout plugin failed");
            return result;
        };
    }

    private List<String> committedSteps() throws SQLException {
        List<String> owners = new ArrayList<>();
        try (Connection db = connect(); PreparedStatement sql = db.prepareStatement("SELECT owner FROM portfolio WHERE market_id=? ORDER BY owner")) {
            sql.setString(1, market);
            try (ResultSet rows = sql.executeQuery()) { while (rows.next()) owners.add(rows.getString(1)); }
        }
        return owners;
    }

    @Test public void poolConnectionsWaitOneSecondForALock() throws Exception {
        try (Connection db = connect(); Statement sql = db.createStatement(); ResultSet row = sql.executeQuery("SELECT @@SESSION.innodb_lock_wait_timeout")) {
            assertTrue(row.next());
            assertEquals(DatabaseExecutor.LOCK_WAIT_SECONDS, row.getInt(1));
        }
    }

    @Test public void lockedGoodRefusesTheTradeWithoutStoppingTrading() throws Exception {
        try (Connection otherShard = connect()) {
            otherShard.setAutoCommit(false);
            try (Statement sql = otherShard.createStatement()) {
                sql.executeQuery("SELECT stock FROM port_items WHERE port_id='" + market + "' AND identifier='gold' FOR UPDATE").close();
            }
            boolean[] ran = {false};
            long start = System.nanoTime();
            double result = maria.trade(good("gold"), db -> { ran[0] = true; return 1; });
            long waitedMs = (System.nanoTime() - start) / 1_000_000;
            otherShard.rollback();

            assertEquals(MariaDB.BUSY, result, 0);
            assertFalse("the trade step never ran", ran[0]);
            verify(markets, never()).stop();
            assertTrue("waited " + waitedMs + " ms", waitedMs >= 900 && waitedMs < 3000);
            System.out.println("Lock held by another connection: trade refused after " + waitedMs + " ms");
        }
        assertEquals("the good trades again once the lock is gone", 5, maria.trade(good("gold"), db -> 5), 0);
    }

    @Test public void poolConnectionsWaitOneSecondForATableOrMetadataLock() throws Exception {
        try (Connection db = connect(); Statement sql = db.createStatement(); ResultSet row = sql.executeQuery("SELECT @@SESSION.lock_wait_timeout")) {
            assertTrue(row.next());
            assertEquals(DatabaseExecutor.LOCK_WAIT_SECONDS, row.getInt(1));
        }
    }

    /** A table lock (LOCK TABLES, a backup's FLUSH TABLES WITH READ LOCK, DDL) costs the same bounded wait as a row lock. */
    @Test public void tableLockRefusesTheTradeWithinTheBound() throws Exception {
        try (Connection otherShard = connect(); Statement hold = otherShard.createStatement()) {
            hold.execute("LOCK TABLES port_items WRITE");
            // Without a bound the trade would wait for the whole hold: release after 6 s so a failing test ends.
            Thread release = new Thread(() -> { try { Thread.sleep(6000); otherShard.close(); } catch (Exception ignored) { } });
            release.setDaemon(true);
            release.start();
            boolean[] ran = {false};
            long start = System.nanoTime();
            double result = maria.trade(good("gold"), db -> { ran[0] = true; return 1; });
            long waitedMs = (System.nanoTime() - start) / 1_000_000;
            System.out.println("Table locked by another connection: trade returned " + result + " after " + waitedMs + " ms");
            assertEquals(MariaDB.BUSY, result, 0);
            assertFalse("the trade step never ran", ran[0]);
            verify(markets, never()).stop();
            assertTrue("waited " + waitedMs + " ms", waitedMs >= 900 && waitedMs < 3000);
            if (!otherShard.isClosed()) hold.execute("UNLOCK TABLES");
        }
        assertEquals("the good trades again once the lock is gone", 5, maria.trade(good("gold"), db -> 5), 0);
    }

    /**
     * A backup's FLUSH TABLES WITH READ LOCK can start while a trade holds its rows: it does not wait for open
     * transactions, then blocks their writes and COMMIT. Once a step has moved money, giving up after the 1 s bound
     * would turn a settled trade into an uncertain one and stop trading everywhere; the trade waits the lock out.
     */
    @Test public void globalReadLockAfterTheMoneyMovedIsWaitedOut() throws Exception {
        try (Connection backup = connect(); Statement hold = backup.createStatement()) {
            Thread release = new Thread(() -> { try { Thread.sleep(2500); hold.execute("UNLOCK TABLES"); } catch (Exception ignored) { } });
            release.setDaemon(true);
            long start = System.nanoTime();
            double result = maria.trade(good("gold"), db -> {
                // The rows are locked; the backup takes its global read lock now, then the step "pays" the player.
                hold.execute("FLUSH TABLES WITH READ LOCK");
                release.start();
                return 5;
            });
            long waitedMs = (System.nanoTime() - start) / 1_000_000;
            release.join();
            System.out.println("Global read lock taken mid-trade: trade returned " + result + " after " + waitedMs + " ms");
            assertEquals("the paid trade commits once the backup lets go", 5, result, 0);
            verify(markets, never()).stop();
        }
    }

    /** The same for a market tick: once its rows are locked, a backup's global read lock must not stop trading. */
    @Test public void globalReadLockDuringAMarketTickIsWaitedOut() throws Exception {
        Item iron = good("iron"), gold = good("gold");
        Port port = iron.getPort();
        when(gold.getPort()).thenReturn(port);
        try (Connection backup = connect(); Statement hold = backup.createStatement()) {
            Thread release = new Thread(() -> { try { Thread.sleep(2500); hold.execute("UNLOCK TABLES"); } catch (Exception ignored) { } });
            release.setDaemon(true);
            when(gold.getPrice().marketTick()).thenAnswer(inv -> { hold.execute("FLUSH TABLES WITH READ LOCK"); release.start(); return null; });
            maria.marketTick(port, List.of(gold, iron));
            release.join();
        }
        verify(markets, never()).stop();
    }

    /** And for a restock. */
    @Test public void globalReadLockDuringARestockIsWaitedOut() throws Exception {
        Item iron = good("iron"), gold = good("gold");
        Port port = iron.getPort();
        when(gold.getPort()).thenReturn(port);
        when(port.isTradingOpen()).thenReturn(true);
        when(port.getParentItems()).thenReturn(List.of(gold, iron));
        try (Connection backup = connect(); Statement hold = backup.createStatement()) {
            Thread release = new Thread(() -> { try { Thread.sleep(2500); hold.execute("UNLOCK TABLES"); } catch (Exception ignored) { } });
            release.setDaemon(true);
            doAnswer(inv -> { hold.execute("FLUSH TABLES WITH READ LOCK"); release.start(); return null; }).when(port).restockGood(gold);
            maria.restock(port);
            release.join();
        }
        verify(markets, never()).stop();
    }

    /** A statement that never answers (hung server or network) gives up after the socket timeout. */
    @Test public void hungStatementGivesUpAfterTheSocketTimeout() throws Exception {
        try (Connection db = connect(); Statement sql = db.createStatement()) {
            long start = System.nanoTime();
            try {
                sql.executeQuery("SELECT SLEEP(" + (DatabaseExecutor.SOCKET_TIMEOUT_MS / 1000 + 20) + ")").close();
                fail("the statement should have timed out");
            } catch (SQLException expected) {
                long waitedMs = (System.nanoTime() - start) / 1_000_000;
                System.out.println("Hung statement abandoned after " + waitedMs + " ms: " + expected.getMessage());
                assertTrue("waited " + waitedMs + " ms", waitedMs >= DatabaseExecutor.SOCKET_TIMEOUT_MS - 100 && waitedMs < DatabaseExecutor.SOCKET_TIMEOUT_MS + 3000);
            }
        }
    }

    @Test public void stepsSettleInOneTransaction() throws Exception {
        Item iron = good("iron"), gold = good("gold");
        double[] results = maria.tradeAll(List.of(iron, gold, iron), List.of(step("a", 5), step("b", -1), step("c", 7)));
        assertArrayEquals(new double[]{5, -1, 7}, results, 0);
        assertEquals("a refused step's writes are undone, the others commit", List.of("a", "c"), committedSteps());
        verify(markets, never()).stop();
    }

    @Test public void failingStepRollsBackAndStopsTrading() throws Exception {
        Item iron = good("iron"), gold = good("gold");
        double[] results = maria.tradeAll(List.of(iron, gold, iron), List.of(step("a", 5), step("b", Double.NaN), step("c", 7)));
        assertArrayEquals("paid and failing steps are uncertain, the rest never ran", new double[]{-2, -2, -1}, results, 0);
        assertEquals(List.of(), committedSteps());
        verify(markets).stop();
    }

    @Test public void heldScheduleRowMeansAnotherShardRunsTheTick() throws Exception {
        try (Connection otherShard = connect()) {
            otherShard.setAutoCommit(false);
            try (Statement sql = otherShard.createStatement()) {
                sql.executeQuery("SELECT next_run FROM market_schedule WHERE task_id='" + market + "' FOR UPDATE").close();
            }
            assertFalse(maria.due(market, 60));
            otherShard.rollback();
        }
        verify(markets, never()).stop();
        assertTrue("due once the other shard is done", maria.due(market, 60));
    }
}
