package me.bounser.nascraft.database;

import me.bounser.nascraft.database.commands.ItemProperties;
import org.junit.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/** Town markets load all their rows in one batched query (chunked IN lists), including lastprice. */
public class TownRowsSqliteTest {
    @Test public void batchedReadReturnsOnlyRequestedMarkets() throws Exception {
        try (Connection db = DriverManager.getConnection("jdbc:sqlite::memory:"); Statement sql = db.createStatement()) {
            sql.execute("CREATE TABLE port_items (port_id TEXT, identifier TEXT, lastprice DOUBLE, lowest DOUBLE, highest DOUBLE, price_stock DOUBLE, stock INTEGER, taxes DOUBLE, factor DOUBLE DEFAULT 0, trend DOUBLE DEFAULT 0, trend_ticks INTEGER DEFAULT 0, shock DOUBLE DEFAULT 0, PRIMARY KEY(port_id, identifier))");
            List<String> ids = new ArrayList<>();
            for (int i = 0; i < 450; i++) {
                ids.add("town-" + i);
                sql.execute("INSERT INTO port_items(port_id, identifier, lastprice, lowest, highest, price_stock, stock, taxes) VALUES('town-" + i + "', 'wheat', 2.5, 1, 3, 0, " + i + ", 0)");
            }
            sql.execute("INSERT INTO port_items(port_id, identifier, lastprice, lowest, highest, price_stock, stock, taxes) VALUES('global', 'wheat', 9, 1, 3, 0, 5, 0)");
            Map<String, ItemProperties.State> rows = ItemProperties.retrieveForPorts(db, ids);
            assertEquals(450, rows.size());
            ItemProperties.State row = rows.get(ItemProperties.key("town-321", "wheat"));
            assertEquals(321, row.stock());
            assertEquals(2.5f, row.lastPrice(), 0);
            assertNull(rows.get(ItemProperties.key("global", "wheat")));
            assertTrue(ItemProperties.retrieveForPorts(db, List.of()).isEmpty());
        }
    }
}
