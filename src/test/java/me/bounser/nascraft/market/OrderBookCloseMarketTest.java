package me.bounser.nascraft.market;

import me.bounser.nascraft.database.DatabaseExecutor;
import me.bounser.nascraft.database.DatabaseManager;
import me.bounser.nascraft.database.mysql.MariaDB;
import org.bukkit.entity.Player;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.sql.*;
import java.util.UUID;
import java.util.concurrent.*;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;
import static org.mockito.Mockito.*;

/**
 * Closing a removed market's orders runs off the main thread inside a database transaction. While it waits on a
 * book lock, the main-thread bazaar calls must not wait on it too. Needs NASCRAFT_TEST_MARIADB_URL.
 */
public class OrderBookCloseMarketTest {

    private String url, user, password;
    private final String market = "town-" + UUID.randomUUID();

    private Connection connect() throws SQLException { return DriverManager.getConnection(url, user, password); }

    @Before public void setUp() throws Exception {
        url = System.getenv("NASCRAFT_TEST_MARIADB_URL");
        assumeTrue("Set NASCRAFT_TEST_MARIADB_URL to run against MariaDB", url != null && !url.isBlank());
        user = System.getenv().getOrDefault("NASCRAFT_TEST_MARIADB_USER", "root");
        password = System.getenv().getOrDefault("NASCRAFT_TEST_MARIADB_PASSWORD", "");
        try (Connection db = connect()) {
            MariaDB.initializeSchema(db);
            try (PreparedStatement sql = db.prepareStatement("INSERT INTO bazaar_orders(market_id, identifier, owner, side, price_cents, remaining, item_data) VALUES(?, 'iron', ?, 'BUY', 100, 3, 'x')")) {
                sql.setString(1, market); sql.setString(2, UUID.randomUUID().toString()); sql.executeUpdate();
            }
            try (PreparedStatement sql = db.prepareStatement("INSERT INTO market_mutex(market_id, identifier) VALUES(?, 'iron')")) {
                sql.setString(1, market); sql.executeUpdate();
            }
        }
        DatabaseExecutor executor = mock(DatabaseExecutor.class);
        when(executor.getConnection()).thenAnswer(inv -> connect());
        DatabaseManager manager = mock(DatabaseManager.class);
        when(manager.getDatabase()).thenReturn(new MariaDB());
        // Static mocks are thread-local and closeMarket runs on another thread: install the singletons instead.
        setInstance(DatabaseExecutor.class, executor);
        setInstance(DatabaseManager.class, manager);
    }

    private static void setInstance(Class<?> type, Object value) throws ReflectiveOperationException {
        java.lang.reflect.Field field = type.getDeclaredField("instance");
        field.setAccessible(true);
        field.set(null, value);
    }

    @After public void tearDown() throws Exception {
        setInstance(DatabaseExecutor.class, null);
        setInstance(DatabaseManager.class, null);
        if (url == null) return;
        try (Connection db = connect(); Statement sql = db.createStatement()) {
            sql.execute("DELETE FROM bazaar_orders WHERE market_id='" + market + "'");
            sql.execute("DELETE FROM bazaar_claims WHERE amount=300 AND kind='MONEY' AND item_data='x'");
            sql.execute("DELETE FROM market_mutex WHERE market_id='" + market + "'");
        }
    }

    @Test public void closingAMarketDoesNotBlockOtherBazaarCalls() throws Exception {
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try (Connection holder = connect()) {
            // Another shard holds the book lock, so closeMarket waits inside its transaction.
            holder.setAutoCommit(false);
            try (PreparedStatement lock = holder.prepareStatement("SELECT identifier FROM market_mutex WHERE market_id=? AND identifier='iron' FOR UPDATE")) {
                lock.setString(1, market); lock.executeQuery().close();
            }
            Future<Integer> closing = threads.submit(() -> OrderBook.get().closeMarket(market));
            Thread.sleep(300);
            assertFalse("closeMarket should be waiting on the book lock", closing.isDone());

            Player player = mock(Player.class);
            when(player.getUniqueId()).thenReturn(UUID.randomUUID());
            Future<Boolean> cancel = threads.submit(() -> OrderBook.get().cancel(player, Long.MAX_VALUE));
            assertFalse("a main-thread call returns while closeMarket waits", cancel.get(2, TimeUnit.SECONDS));

            holder.commit();
            assertEquals(Integer.valueOf(1), closing.get(10, TimeUnit.SECONDS));
        } finally {
            threads.shutdownNow();
        }
    }
}
