package me.bounser.nascraft.market;

import me.bounser.nascraft.market.town.TownMarketSettings;
import me.bounser.nascraft.market.unit.Item;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.Test;
import org.mockito.Mockito;

import java.io.StringReader;
import java.util.Map;
import java.util.UUID;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

/** Tier/cap/restock behaviour of one town market, against a stubbed good. */
public class TownMarketTest {

    private static TownMarketSettings settings() {
        return TownMarketSettings.parse(YamlConfiguration.loadConfiguration(new StringReader("""
                t:
                  tiers:
                    1: { stock-cap: 256,  restock: { multiplier: 0.5, min-minutes: 60, max-minutes: 90 } }
                    3: { stock-cap: 1024, restock: { multiplier: 1.0, min-minutes: 45, max-minutes: 70 } }
                  production:
                    - { key: WHEAT, good: wheat, restock-per-unit: 2, max-bonus: 100 }
                  scarcity: { weight: 0.6, pivot: 0.5, max-fill: 2.0 }
                """)).getConfigurationSection("t"));
    }

    /** A good whose stock lives in a one-element array, so addStock is observable. */
    private static Item good(int[] stock) {
        Item item = Mockito.mock(Item.class);
        when(item.getIdentifier()).thenReturn("wheat");
        when(item.getRestockAmount()).thenReturn(64);
        when(item.getPhysicalStock()).thenAnswer(c -> stock[0]);
        doAnswer(c -> { stock[0] += (int) c.getArgument(0); return null; }).when(item).addStock(anyInt());
        return item;
    }

    @Test public void idIsUuidBasedAndRestockRespectsTierCap() {
        UUID town = UUID.randomUUID();
        TownMarket market = new TownMarket(town, "Ironhold", null, 1, Map.of(), settings());
        assertEquals("town-" + town, market.getId());
        assertTrue(TownMarket.isTownId(market.getId()));
        assertEquals("Ironhold Market", market.getPlainDisplayName());
        assertTrue(market.isTownMarket());
        assertEquals("", market.getWorldName());

        int[] stock = {200};
        Item wheat = good(stock);
        assertEquals(256, market.stockCap(wheat));
        assertEquals(32, market.restockAmount(wheat));           // 64 x 0.5
        market.restockGood(wheat);
        assertEquals(232, stock[0]);
        market.restockGood(wheat);
        assertEquals("capped", 256, stock[0]);
        stock[0] = 400;                                          // players sold past the cap
        market.restockGood(wheat);
        assertEquals("never trimmed", 400, stock[0]);
        assertEquals(512, market.sellCeiling(wheat));            // 2 x cap
        assertEquals(60, market.getRestockMinMinutes());
    }

    @Test public void higherTierAndProductionGiveMoreQuantity() {
        TownMarket market = new TownMarket(UUID.randomUUID(), "Ironhold", null, 1, Map.of(), settings());
        int[] stock = {0};
        Item wheat = good(stock);
        assertTrue("interval changed => reschedule", market.applyTier(3, Map.of("WHEAT", 10.0)));
        assertEquals(1024, market.stockCap(wheat));
        assertEquals(64 + 20, market.restockAmount(wheat));      // tier 3 x1.0 + 10 produced x 2
        assertFalse("same tier again: no reschedule", market.applyTier(3, Map.of("WHEAT", 10.0)));
        assertTrue(market.applyTier(2, Map.of()));               // tier 2 falls back to tier 1 settings
        assertEquals(256, market.stockCap(wheat));
        assertEquals(32, market.restockAmount(wheat));
    }

    @Test public void closedMarketDoesNotTrade() {
        TownMarket market = new TownMarket(UUID.randomUUID(), "Ironhold", null, 1, Map.of(), settings());
        assertTrue(market.isTradingOpen());
        market.setOpen(false);
        assertFalse(market.isTradingOpen());
    }
}
