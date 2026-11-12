package me.bounser.nascraft.market.town;

import me.bounser.nascraft.market.unit.Price;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.Test;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.*;

public class TownMarketSettingsTest {

    private YamlConfiguration resource(String name) {
        return YamlConfiguration.loadConfiguration(new InputStreamReader(
                getClass().getClassLoader().getResourceAsStream(name), StandardCharsets.UTF_8));
    }

    private TownMarketSettings shipped() { return TownMarketSettings.parse(resource("ports.yml").getConfigurationSection("town-markets")); }

    @Test public void shippedConfigIsOffAndConsistent() {
        TownMarketSettings settings = shipped();
        YamlConfiguration items = resource("items.yml");
        assertFalse("Town markets must be opt-in", settings.isEnabled());
        assertFalse(settings.isPriceModel());
        assertFalse(settings.isRecordHistory());
        assertEquals(TownMarketSettings.TierZero.REMOVE, settings.getTierZero());
        assertTrue(settings.getGoods().size() >= 15);
        for (String good : settings.getGoods())
            assertTrue("Town good missing from items.yml: " + good, items.contains("items." + good + ".initial-price"));
        for (TownMarketSettings.Production p : settings.getProduction().values())
            assertTrue("Production maps to a good town markets don't list: " + p.good(), settings.getGoods().contains(p.good()));
        assertEquals(Set.of(1, 2, 3, 4, 5), settings.getTiers().keySet());
        // Higher tier => more stock and faster, bigger restocks.
        TownMarketSettings.Tier prev = null;
        for (TownMarketSettings.Tier tier : settings.getTiers().values()) {
            if (prev != null) {
                assertTrue(tier.stockCap() > prev.stockCap());
                assertTrue(tier.restockFor(64) > prev.restockFor(64));
                assertTrue(tier.restockMaxMinutes() <= prev.restockMaxMinutes());
            }
            assertTrue(tier.restockMinMinutes() <= tier.restockMaxMinutes());
            prev = tier;
        }
    }

    @Test public void absentSectionIsDisabledWithDefaultLadder() {
        TownMarketSettings settings = TownMarketSettings.parse(null);
        assertFalse(settings.isEnabled());
        assertEquals(5, settings.getTiers().size());
        assertNull(settings.tier(0));
        assertEquals(1, settings.tier(1).level());
    }

    @Test public void tierLookupUsesHighestConfiguredAtOrBelow() {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("t.tiers.1.stock-cap", 100);
        yaml.set("t.tiers.3.stock-cap", 300);
        TownMarketSettings settings = TownMarketSettings.parse(yaml.getConfigurationSection("t"));
        assertNull(settings.tier(0));
        assertEquals(100, settings.tier(1).stockCap());
        assertEquals(100, settings.tier(2).stockCap());
        assertEquals(300, settings.tier(3).stockCap());
        assertEquals(300, settings.tier(9).stockCap());
    }

    @Test public void tierMath() {
        TownMarketSettings.Tier tier = new TownMarketSettings.Tier(2, 512, 0.75, 0, 50, 80, 0.5);
        assertEquals(48, tier.restockFor(64));
        assertEquals(512, tier.capFor(1));
        assertEquals(1024, tier.capFor(2));
        assertEquals(256, tier.capFor(0.5));
        assertEquals(256, tier.startingStockFor(1));
        TownMarketSettings.Tier explicit = new TownMarketSettings.Tier(2, 512, 0.75, 100, 50, 80, 0.5);
        assertEquals("explicit amount wins over the multiplier", 100, explicit.restockFor(64));
    }

    @Test public void restockNeverExceedsCapAndNeverRemovesStock() {
        assertEquals(148, TownMarketSettings.restocked(100, 512, 48));
        assertEquals(512, TownMarketSettings.restocked(500, 512, 48));
        assertEquals("already at cap", 512, TownMarketSettings.restocked(512, 512, 48));
        assertEquals("oversold by players: kept, not trimmed", 900, TownMarketSettings.restocked(900, 512, 48));
        assertEquals(100, TownMarketSettings.restocked(100, 512, 0));
        assertEquals("huge amounts clamp to the cap", 512, TownMarketSettings.restocked(0, 512, Integer.MAX_VALUE));
    }

    @Test public void sellCeiling() {
        assertEquals(1024, TownMarketSettings.sellCeiling(512, 2.0));
        assertEquals(Integer.MAX_VALUE, TownMarketSettings.sellCeiling(512, 0));
    }

    @Test public void productionBonusAndDiscountAcceptColonAndDotKeys() {
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(new java.io.StringReader("""
                t:
                  production:
                    - { key: WHEAT, good: wheat, restock-per-unit: 2, max-bonus: 50, price-discount: 0.15 }
                    - { key: 'nodes:ancient.fossil', good: fossil, restock-per-unit: 0.5, price-discount: 2 }
                """));
        TownMarketSettings settings = TownMarketSettings.parse(yaml.getConfigurationSection("t"));
        assertEquals(2, settings.getProduction().size());
        Map<String, Double> produced = Map.of("WHEAT", 10.4, "nodes:ancient.fossil", 7.0);
        assertEquals(20, settings.productionBonus("wheat", produced));
        assertEquals(50, settings.productionBonus("wheat", Map.of("WHEAT", 1000.0)));
        assertEquals(3, settings.productionBonus("fossil", produced));
        assertEquals(0, settings.productionBonus("wheat", Map.of()));
        assertEquals(0.15, settings.productionDiscount("wheat", produced), 1e-9);
        assertEquals(0.0, settings.productionDiscount("wheat", Map.of("WHEAT", 0.0)), 1e-9);
        assertEquals("discount clamped", 0.9, settings.productionDiscount("fossil", produced), 1e-9);
    }

    @Test public void scarcityRaisesPriceWhenEmptyAndLowersItWhenFull() {
        double empty = Price.scarcityMultiplier(0, 512, 0.6, 0.5, 2);
        double half = Price.scarcityMultiplier(256, 512, 0.6, 0.5, 2);
        double full = Price.scarcityMultiplier(512, 512, 0.6, 0.5, 2);
        double over = Price.scarcityMultiplier(1024, 512, 0.6, 0.5, 2);
        double beyond = Price.scarcityMultiplier(5000, 512, 0.6, 0.5, 2);
        assertEquals(1.0, half, 1e-9);
        assertTrue(empty > half && half > full && full > over);
        assertEquals(Math.exp(0.3), empty, 1e-9);
        assertEquals("fill clamped at max-fill", over, beyond, 1e-9);
        assertEquals("weight 0 = off", 1.0, Price.scarcityMultiplier(0, 512, 0, 0.5, 2), 0);
        assertEquals("no cap = off", 1.0, Price.scarcityMultiplier(0, 0, 0.6, 0.5, 2), 0);
    }

    @Test public void tradeAverageMatchesClosedForm() {
        // Selling 512 into an empty market of cap 512: mean of e^(0.6(0.5 - f)) for f in [0,1].
        double expected = Math.exp(0.3) * (1 - Math.exp(-0.6)) / 0.6;
        assertEquals(expected, Price.averageScarcity(0, 512, 512, 0.6, 0.5, 2), 1e-4);
        assertEquals("direction does not matter", expected, Price.averageScarcity(512, 0, 512, 0.6, 0.5, 2), 1e-4);
        assertEquals(Price.scarcityMultiplier(100, 512, 0.6, 0.5, 2), Price.averageScarcity(100, 100, 512, 0.6, 0.5, 2), 0);
        // A big sale averages a worse price than the first unit.
        assertTrue(Price.averageScarcity(512, 1024, 512, 0.6, 0.5, 2) < Price.scarcityMultiplier(512, 512, 0.6, 0.5, 2));
    }
}
