package me.bounser.nascraft.market.town;

import org.bukkit.configuration.ConfigurationSection;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;

/**
 * The parsed {@code town-markets:} section of ports.yml plus the pure tier/cap/restock/scarcity math. Immutable;
 * a reload builds a new one. Nothing here touches Bukkit, so it is unit-tested directly.
 */
public final class TownMarketSettings {

    /** What a town at market tier 0 gets. */
    public enum TierZero {
        /** No market: it is removed, open bazaar orders are closed into claims (escrow back to the owners). */
        REMOVE,
        /** The market stays listed but closed: no trading, no restock, orders stay open. */
        FREEZE
    }

    public record Tier(int level, int stockCap, double restockMultiplier, int restockAmount,
                       int restockMinMinutes, int restockMaxMinutes, double startingFill) {
        /** Units restocked per good with base amount {@code base} (before the production bonus). */
        public int restockFor(int base) {
            return restockAmount > 0 ? restockAmount : (int) Math.max(0, Math.round(base * restockMultiplier));
        }

        public int capFor(double goodCapMultiplier) {
            return (int) Math.max(1, Math.round(stockCap * Math.max(0, goodCapMultiplier)));
        }

        public int startingStockFor(double goodCapMultiplier) {
            return (int) Math.round(capFor(goodCapMultiplier) * Math.max(0, Math.min(1, startingFill)));
        }
    }

    /** One Nodes production key mapped onto a Nascraft good. */
    public record Production(String nodesKey, String good, double restockPerUnit, int maxBonus, double priceDiscount) {
        /** Extra restock units for a town producing {@code produced} per income period. */
        public int bonus(double produced) {
            if (!(produced > 0) || restockPerUnit <= 0) return 0;
            long units = (long) Math.floor(produced * restockPerUnit);
            if (maxBonus > 0) units = Math.min(units, maxBonus);
            return (int) Math.min(Integer.MAX_VALUE, Math.max(0, units));
        }

        public double discountFor(double produced) { return produced > 0 ? clampDiscount(priceDiscount) : 0; }
    }

    public record Scarcity(double weight, double pivot, double maxFill) { }

    private final boolean enabled;
    private final String displayName;
    private final int pollSeconds;
    private final long chunkCacheMillis;
    private final Set<String> goods;
    private final NavigableMap<Integer, Tier> tiers;
    private final Map<String, Production> production;
    private final Scarcity scarcity;
    private final TierZero tierZero;
    private final boolean priceModel;
    private final boolean recordHistory;
    private final int defaultRestockAmount;

    private TownMarketSettings(boolean enabled, String displayName, int pollSeconds, long chunkCacheMillis, Set<String> goods,
                               NavigableMap<Integer, Tier> tiers, Map<String, Production> production, Scarcity scarcity,
                               TierZero tierZero, boolean priceModel, boolean recordHistory, int defaultRestockAmount) {
        this.enabled = enabled;
        this.displayName = displayName;
        this.pollSeconds = pollSeconds;
        this.chunkCacheMillis = chunkCacheMillis;
        this.goods = goods;
        this.tiers = tiers;
        this.production = production;
        this.scarcity = scarcity;
        this.tierZero = tierZero;
        this.priceModel = priceModel;
        this.recordHistory = recordHistory;
        this.defaultRestockAmount = defaultRestockAmount;
    }

    public static TownMarketSettings disabled() { return parse(null); }

    /** Parses {@code town-markets} (may be null: everything off, built-in tier ladder). */
    public static TownMarketSettings parse(ConfigurationSection section) {
        boolean enabled = section != null && section.getBoolean("enabled", false);
        String displayName = section == null ? "<gold>[TOWN] Market</gold>" : section.getString("display-name", "<gold>[TOWN] Market</gold>");
        int poll = section == null ? 60 : Math.max(10, section.getInt("poll-seconds", 60));
        long cache = section == null ? 1000 : Math.max(0, section.getLong("location-cache-millis", 1000));

        Set<String> goods = new LinkedHashSet<>();
        ConfigurationSection goodsSection = section == null ? null : section.getConfigurationSection("goods");
        if (goodsSection != null) goods.addAll(goodsSection.getKeys(false));

        NavigableMap<Integer, Tier> tiers = new TreeMap<>();
        ConfigurationSection tierSection = section == null ? null : section.getConfigurationSection("tiers");
        if (tierSection != null) {
            for (String key : tierSection.getKeys(false)) {
                int level;
                try { level = Integer.parseInt(key.trim()); } catch (NumberFormatException ex) { continue; }
                if (level < 1) continue;
                ConfigurationSection t = tierSection.getConfigurationSection(key);
                if (t == null) continue;
                int min = Math.max(1, t.getInt("restock.min-minutes", t.getInt("restock-minutes", 60)));
                int max = Math.max(min, t.getInt("restock.max-minutes", min));
                tiers.put(level, new Tier(level,
                        Math.max(1, t.getInt("stock-cap", 256)),
                        Math.max(0, t.getDouble("restock.multiplier", 1)),
                        t.getInt("restock.amount", 0),
                        min, max,
                        t.getDouble("starting-fill", 0.5)));
            }
        }
        if (tiers.isEmpty()) tiers.putAll(defaultTiers());

        // A LIST of {key, good, ...}: Nodes keys may contain ':' and '.' (CrusalisCore ids), and '.' is the
        // Bukkit config path separator, so they can't be map keys.
        Map<String, Production> production = new LinkedHashMap<>();
        if (section != null) {
            for (Map<?, ?> entry : section.getMapList("production")) {
                Object key = entry.get("key");
                if (key == null || key.toString().isBlank()) continue;
                String nodesKey = key.toString().trim();
                Object good = entry.get("good");
                production.put(nodesKey, new Production(nodesKey,
                        good == null ? nodesKey.toLowerCase(Locale.ROOT) : good.toString().trim(),
                        Math.max(0, number(entry.get("restock-per-unit"), 1)),
                        (int) Math.max(0, number(entry.get("max-bonus"), 0)),
                        clampDiscount(number(entry.get("price-discount"), 0))));
            }
        }

        Scarcity scarcity = new Scarcity(
                section == null ? 0.6 : Math.max(0, section.getDouble("scarcity.weight", 0.6)),
                section == null ? 0.5 : section.getDouble("scarcity.pivot", 0.5),
                section == null ? 2.0 : Math.max(0, section.getDouble("scarcity.max-fill", 2.0)));

        TierZero tierZero;
        try {
            tierZero = TierZero.valueOf((section == null ? "remove" : section.getString("tier-0-behaviour", "remove"))
                    .trim().toUpperCase(Locale.ROOT).replace('-', '_'));
        } catch (IllegalArgumentException ex) { tierZero = TierZero.REMOVE; }

        boolean priceModel = section != null && section.getBoolean("performance.price-model", false);
        boolean history = section != null && section.getBoolean("performance.record-history", false);
        int restock = section == null ? 64 : Math.max(0, section.getInt("restock.amount", 64));

        return new TownMarketSettings(enabled, displayName, poll, cache, Collections.unmodifiableSet(goods),
                Collections.unmodifiableNavigableMap(tiers), Collections.unmodifiableMap(production), scarcity,
                tierZero, priceModel, history, restock);
    }

    static NavigableMap<Integer, Tier> defaultTiers() {
        NavigableMap<Integer, Tier> tiers = new TreeMap<>();
        tiers.put(1, new Tier(1, 256, 0.5, 0, 60, 90, 0.5));
        tiers.put(2, new Tier(2, 512, 0.75, 0, 50, 80, 0.5));
        tiers.put(3, new Tier(3, 1024, 1.0, 0, 45, 70, 0.5));
        tiers.put(4, new Tier(4, 2048, 1.5, 0, 35, 60, 0.5));
        tiers.put(5, new Tier(5, 4096, 2.0, 0, 30, 45, 0.5));
        return tiers;
    }

    private static double number(Object value, double fallback) {
        if (value instanceof Number n) return n.doubleValue();
        if (value != null) try { return Double.parseDouble(value.toString().trim()); } catch (NumberFormatException ignored) { }
        return fallback;
    }

    static double clampDiscount(double discount) { return Math.max(0, Math.min(0.9, discount)); }

    public boolean isEnabled() { return enabled; }
    public String getDisplayNameFormat() { return displayName; }
    public int getPollSeconds() { return pollSeconds; }
    public long getChunkCacheMillis() { return chunkCacheMillis; }
    public Set<String> getGoods() { return goods; }
    public Map<String, Production> getProduction() { return production; }
    public Scarcity getScarcity() { return scarcity; }
    public TierZero getTierZero() { return tierZero; }
    /** Run the market model (noise, trends, news) on town goods; off by default (100s of markets). */
    public boolean isPriceModel() { return priceModel; }
    /** Write price history (day/month/all rows) for town goods; off by default. */
    public boolean isRecordHistory() { return recordHistory; }
    public int getDefaultRestockAmount() { return defaultRestockAmount; }

    /** The tier settings for a Nodes market tier: the highest configured tier at or below it; null for tier < 1. */
    public Tier tier(int marketTier) {
        if (marketTier < 1) return null;
        Map.Entry<Integer, Tier> entry = tiers.floorEntry(marketTier);
        return entry != null ? entry.getValue() : tiers.firstEntry().getValue();
    }

    public NavigableMap<Integer, Tier> getTiers() { return tiers; }

    // ---- pure math ----

    /**
     * Stock after one restock. Restock never pushes stock past the cap and never removes stock: a market already
     * at or above its cap (players sold into it) keeps what it has.
     */
    public static int restocked(int stock, int cap, int amount) {
        if (amount <= 0 || stock >= cap) return stock;
        return (int) Math.min(cap, (long) stock + amount);
    }

    /** Most units a sale may push the stock to; Integer.MAX_VALUE when unlimited. */
    public static int sellCeiling(int cap, double maxFill) {
        if (maxFill <= 0 || cap <= 0) return Integer.MAX_VALUE;
        return (int) Math.min(Integer.MAX_VALUE, Math.round(cap * maxFill));
    }

    /** Production bonus for {@code good} from a town's production map. */
    public int productionBonus(String good, Map<String, Double> produced) {
        int bonus = 0;
        for (Production p : production.values())
            if (p.good().equals(good)) bonus += p.bonus(produced.getOrDefault(p.nodesKey(), 0.0));
        return bonus;
    }

    /** Price discount for {@code good} (largest matching production entry), 0..0.9. */
    public double productionDiscount(String good, Map<String, Double> produced) {
        double discount = 0;
        for (Production p : production.values())
            if (p.good().equals(good)) discount = Math.max(discount, p.discountFor(produced.getOrDefault(p.nodesKey(), 0.0)));
        return discount;
    }
}
