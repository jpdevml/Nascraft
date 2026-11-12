package me.bounser.nascraft.market;

import me.bounser.nascraft.config.Config;
import me.bounser.nascraft.database.commands.ItemProperties;
import me.bounser.nascraft.formatter.Formatter;
import me.bounser.nascraft.market.town.TownMarketSettings;
import me.bounser.nascraft.market.town.TownMarketSync;
import me.bounser.nascraft.market.unit.Item;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * A Nodes town's own market (Bannerlord style). Discovered from Nodes, never configured: id {@code town-<uuid>}
 * (stable across renames; it keys DB rows, file names and placeholders), live display name, the town's own land as
 * its area, the town spawn as its centre. The market tier (Nodes' MARKET perk) sets each good's stock cap, the
 * restock size and interval; the town's production adds a restock bonus and a price discount on what it makes.
 *
 * <p>Mutated on the main thread only (the town sync and trades). Fields read by async/JDA displays are volatile.
 */
public final class TownMarket extends Port {

    public static final String PREFIX = "town-";

    public static boolean isTownId(String id) { return id != null && id.startsWith(PREFIX); }

    public static String idFor(UUID town) { return PREFIX + town; }

    private final UUID townUuid;
    private volatile String townName;
    private volatile String displayName;
    private volatile String plainDisplayName;
    private volatile String worldName = "";
    private volatile double spawnX, spawnZ;

    private volatile TownMarketSettings settings;
    private volatile int tier;
    private volatile TownMarketSettings.Tier tierSettings;
    private volatile Map<String, Double> production = Collections.emptyMap();
    private volatile boolean open = true;

    private final Map<String, Double> capMultipliers = new HashMap<>();
    private Map<String, ItemProperties.State> preloaded = Collections.emptyMap();
    private final List<Item> missingRows = new ArrayList<>();

    public TownMarket(UUID townUuid, String townName, Location spawn, int tier, Map<String, Double> production,
                      TownMarketSettings settings) {
        super(idFor(townUuid), "<gold>Town Market</gold>", null, 0, 0, 0, 60, 60);
        this.townUuid = townUuid;
        this.settings = settings;
        update(townName, spawn);
        this.tier = Math.max(1, tier);
        this.tierSettings = settings.tier(this.tier);
        this.production = production == null ? Collections.emptyMap() : Map.copyOf(production);
    }

    /** Builds the goods from the town template; {@code rows} are this market's stored rows (one batched read). */
    public void setupGoods(Map<String, ItemProperties.State> rows) {
        preloaded = rows == null ? Collections.emptyMap() : rows;
        try {
            super.setupGoods();
            Config config = Config.getInstance();
            for (Item item : getParentItems()) {
                capMultipliers.put(item.getIdentifier(), config.getTownCapMultiplier(item.getIdentifier()));
                if (item.isPlayerOnly()) continue;
                ItemProperties.State row = preloaded.get(ItemProperties.key(getId(), item.getIdentifier()));
                // A new town market starts at the tier's starting fill, not items.yml's starting stock.
                item.setStock(tierSettings.startingStockFor(capMultiplier(item)), false);
                applyLocalModel(item);
                if (row != null) ItemProperties.apply(item, row);
                else missingRows.add(item);
            }
        } finally { preloaded = Collections.emptyMap(); }
    }

    @Override protected Collection<String> goodIdentifiers() { return settings.getGoods(); }

    @Override public double initialHourValue(Item item) {
        ItemProperties.State row = preloaded.get(ItemProperties.key(getId(), item.getIdentifier()));
        return row != null && row.lastPrice() > 0 ? row.lastPrice() : item.getPrice().getValue();
    }

    /** Goods with no stored row yet (the shared database needs them inserted before the market opens). */
    public List<Item> takeMissingRows() {
        List<Item> out = new ArrayList<>(missingRows);
        missingRows.clear();
        return out;
    }

    private double capMultiplier(Item item) { return capMultipliers.getOrDefault(item.getIdentifier(), 1.0); }

    private void applyLocalModel(Item item) {
        TownMarketSettings.Scarcity s = settings.getScarcity();
        item.getPrice().setLocalModel(s.weight(), s.pivot(), s.maxFill(), stockCap(item),
                settings.productionDiscount(item.getIdentifier(), production));
    }

    /** Refreshes name and spawn from Nodes (main thread). */
    public void update(String name, Location spawn) {
        if (name != null && !name.equals(townName)) {
            townName = name;
            displayName = settings.getDisplayNameFormat().replace("[TOWN]", MiniMessage.miniMessage().escapeTags(name));
            plainDisplayName = Formatter.extractPlainText(MiniMessage.miniMessage().deserialize(displayName));
        }
        if (spawn != null && spawn.getWorld() != null) {
            worldName = spawn.getWorld().getName();
            spawnX = spawn.getX();
            spawnZ = spawn.getZ();
        }
    }

    /**
     * New market tier / production. Returns true when the restock interval changed (the caller reschedules).
     * Caps and discounts are re-applied to every good; stock above a lowered cap is kept (only restock stops).
     */
    public boolean applyTier(int newTier, Map<String, Double> newProduction) {
        TownMarketSettings.Tier old = tierSettings;
        tier = Math.max(1, newTier);
        tierSettings = settings.tier(tier);
        Map<String, Double> copy = newProduction == null ? Collections.emptyMap() : Map.copyOf(newProduction);
        boolean changed = old != tierSettings || !copy.equals(production);
        production = copy;
        if (changed) for (Item item : getParentItems()) if (!item.isPlayerOnly()) applyLocalModel(item);
        return old.restockMinMinutes() != tierSettings.restockMinMinutes() || old.restockMaxMinutes() != tierSettings.restockMaxMinutes();
    }

    public void setOpen(boolean open) { this.open = open; }

    public UUID getTownUuid() { return townUuid; }
    public String getTownName() { return townName; }
    public int getTier() { return tier; }
    public TownMarketSettings.Tier getTierSettings() { return tierSettings; }
    public Map<String, Double> getProduction() { return production; }

    public int stockCap(Item item) { return tierSettings.capFor(capMultiplier(item.getParent() != null ? item.getParent() : item)); }

    @Override public boolean isTownMarket() { return true; }

    @Override public boolean isTradingOpen() { return open; }

    @Override public int sellCeiling(Item item) {
        return TownMarketSettings.sellCeiling(stockCap(item), settings.getScarcity().maxFill());
    }

    @Override public int restockAmount(Item item) {
        return tierSettings.restockFor(item.getRestockAmount()) + settings.productionBonus(item.getIdentifier(), production);
    }

    @Override public void restockGood(Item item) {
        int stock = item.getPhysicalStock();
        int next = TownMarketSettings.restocked(stock, stockCap(item), restockAmount(item));
        if (next != stock) item.addStock(next - stock);
    }

    @Override public String getDisplayName() { return displayName; }
    @Override public String getPlainDisplayName() { return plainDisplayName; }
    @Override public String getWorldName() { return worldName; }
    @Override public double getCenterX() { return spawnX; }
    @Override public double getCenterZ() { return spawnZ; }
    @Override public double getRadius() { return 0; }
    @Override public int getRestockMinMinutes() { return tierSettings.restockMinMinutes(); }
    @Override public int getRestockMaxMinutes() { return tierSettings.restockMaxMinutes(); }

    @Override public Location getCenter() {
        World world = worldName.isEmpty() ? null : Bukkit.getWorld(worldName);
        if (world == null) return null;
        return new Location(world, spawnX, world.getHighestBlockYAt((int) spawnX, (int) spawnZ) + 1, spawnZ);
    }

    /** Inside = on this town's own land (Nodes' getTownAt, cached per chunk). */
    @Override public boolean isInside(Location location) {
        return townUuid.equals(TownMarketSync.get().townAt(location));
    }
}
