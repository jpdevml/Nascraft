package me.bounser.nascraft.market.town;

import me.bounser.nascraft.Nascraft;
import me.bounser.nascraft.config.Config;
import me.bounser.nascraft.database.DatabaseExecutor;
import me.bounser.nascraft.database.DatabaseManager;
import me.bounser.nascraft.database.commands.ItemProperties;
import me.bounser.nascraft.integration.NodesHook;
import me.bounser.nascraft.managers.TasksManager;
import me.bounser.nascraft.market.MarketManager;
import me.bounser.nascraft.market.OrderBook;
import me.bounser.nascraft.market.TownMarket;
import me.bounser.nascraft.market.unit.Item;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.scheduler.BukkitTask;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Keeps one market per Nodes town in step with Nodes (main thread, every {@code town-markets.poll-seconds}):
 * towns that reach market tier 1+ get a market, tier changes retune caps/restock, deleted towns and tier 0 lose it.
 * Incremental: the port map is copied-on-write and only the affected market's restock chain is (re)scheduled;
 * never a full reload. New markets load their rows in ONE batched query off the main thread.
 *
 * <p>Shared MariaDB: the market set derives from Nodes towns, which every shard loads identically, so shards
 * converge within one poll. A shard that does not (yet) know a market just does not run its restock election;
 * rows are inserted (INSERT IGNORE) before a market opens, so whichever shard creates it first seeds its stock.
 */
public final class TownMarketSync {

    private static final TownMarketSync INSTANCE = new TownMarketSync();
    public static TownMarketSync get() { return INSTANCE; }

    private BukkitTask task;
    private int taskPeriod;
    private final Set<UUID> loading = new HashSet<>();

    private TownMarketSync() { }

    /** Starts (or restarts with the configured period) the poll. Main thread. */
    public void start() {
        int period = Config.getInstance().getTownMarketSettings().getPollSeconds();
        if (task != null && !task.isCancelled() && period == taskPeriod) return;
        if (task != null) task.cancel();
        taskPeriod = period;
        // First poll a few seconds in: every plugin (Nodes) has enabled and loaded its towns by then.
        task = Bukkit.getScheduler().runTaskTimer(Nascraft.getInstance(), this::poll, 100L, period * 20L);
    }

    /** Runs a poll on the next tick (after a reload dropped the town markets). */
    public void pollSoon() {
        start();
        Bukkit.getScheduler().runTask(Nascraft.getInstance(), this::poll);
    }

    // ---- location lookup (hot path) ----

    private record ChunkKey(UUID world, int x, int z) { }
    private record Cached(UUID town, long expires) { }
    private final Map<ChunkKey, Cached> chunkCache = new HashMap<>();
    private static final UUID NONE = new UUID(0, 0);

    /**
     * The UUID of the town whose own land holds {@code location}, or null. One Nodes call per chunk per
     * {@code location-cache-millis}. Off the main thread it only answers from the cache (never calls Nodes).
     */
    public UUID townAt(Location location) {
        if (location == null) return null;
        World world = location.getWorld();
        if (world == null) return null;
        ChunkKey key = new ChunkKey(world.getUID(), location.getBlockX() >> 4, location.getBlockZ() >> 4);
        boolean main = Bukkit.isPrimaryThread();
        long now = System.currentTimeMillis();
        Cached cached;
        if (!main) {
            synchronized (chunkCache) { cached = chunkCache.get(key); }
            return cached == null || cached.town == NONE ? null : cached.town;
        }
        synchronized (chunkCache) { cached = chunkCache.get(key); }
        if (cached != null && cached.expires >= now) return cached.town == NONE ? null : cached.town;
        NodesHook hook = NodesHook.get();
        UUID town = null;
        if (hook.available()) {
            try { town = hook.townUuid(hook.townAt(location)); }
            catch (RuntimeException ex) { town = null; }
        }
        long ttl = Config.getInstance().getTownMarketSettings().getChunkCacheMillis();
        synchronized (chunkCache) {
            if (chunkCache.size() > 8192) chunkCache.clear();
            chunkCache.put(key, new Cached(town == null ? NONE : town, now + ttl));
        }
        return town;
    }

    // ---- poll ----

    private record TownInfo(UUID uuid, String name, Location spawn, int tier, Map<String, Double> production) { }

    /** One sync pass. Main thread. */
    public void poll() {
        MarketManager markets = MarketManager.getInstanceIfPresent();
        if (markets == null || !Nascraft.getInstance().isEnabled()) return;
        TownMarketSettings settings = Config.getInstance().getTownMarketSettings();

        if (!settings.isEnabled()) {
            // Switched off: unregister (orders stay open and cancellable; nothing is closed on a config toggle).
            for (TownMarket market : new ArrayList<>(markets.getTownMarkets())) unregister(market, false);
            return;
        }

        NodesHook hook = NodesHook.get();
        if (!hook.available()) return; // keep what we have; Nodes may come back

        Map<UUID, TownInfo> towns = new HashMap<>();
        try {
            for (Object town : hook.towns()) {
                UUID uuid = hook.townUuid(town);
                if (uuid == null) continue;
                int tier = hook.marketTier(town);
                towns.put(uuid, new TownInfo(uuid, hook.townName(town), hook.townSpawn(town), tier,
                        tier >= 1 ? hook.production(town) : Map.of()));
            }
        } catch (RuntimeException ex) {
            Nascraft.getInstance().getLogger().warning("Town market sync: reading Nodes towns failed: " + ex);
            return;
        }

        // Existing markets: update, freeze, or remove.
        for (TownMarket market : new ArrayList<>(markets.getTownMarkets())) {
            TownInfo info = towns.get(market.getTownUuid());
            if (info == null) { unregister(market, true); continue; }
            market.update(info.name(), info.spawn());
            if (info.tier() < 1) {
                if (settings.getTierZero() == TownMarketSettings.TierZero.FREEZE) {
                    if (market.isTradingOpen()) {
                        market.setOpen(false);
                        TasksManager.getInstance().cancelRestock(market.getId());
                    }
                } else unregister(market, true);
                continue;
            }
            boolean reschedule = market.applyTier(info.tier(), info.production());
            if (!market.isTradingOpen()) { market.setOpen(true); reschedule = true; }
            if (reschedule) TasksManager.getInstance().scheduleRestock(market);
        }

        // New markets: tier 1+ towns without one (and not already loading).
        List<TownInfo> fresh = new ArrayList<>();
        for (TownInfo info : towns.values())
            if (info.tier() >= 1 && markets.getTownMarket(info.uuid()) == null && !loading.contains(info.uuid())) fresh.add(info);
        if (!fresh.isEmpty()) load(fresh, settings, markets.getEpoch());
    }

    private void unregister(TownMarket market, boolean closeOrders) {
        MarketManager.getInstance().removeTownMarket(market);
        market.setOpen(false);
        TasksManager.getInstance().cancelRestock(market.getId());
        if (DatabaseManager.get().getDatabase() instanceof me.bounser.nascraft.database.sqlite.SQLite sqlite
                && !(sqlite instanceof me.bounser.nascraft.database.mysql.MariaDB)) {
            // The SQLite snapshot save only walks registered markets: write this one's final state now.
            for (Item item : market.getParentItems()) if (!item.isPlayerOnly()) sqlite.saveItem(item);
        }
        Nascraft.getInstance().getLogger().info("Town market closed: " + market.getPlainDisplayName() + " (" + market.getId() + ")");
        if (!closeOrders) return;
        String id = market.getId();
        Bukkit.getScheduler().runTaskAsynchronously(Nascraft.getInstance(), () -> {
            int closed = OrderBook.get().closeMarket(id);
            if (closed > 0) Nascraft.getInstance().getLogger().info("Closed " + closed + " open orders of " + id + " into claims (escrow returned via /market claim).");
        });
    }

    /** Async: read the towns' rows in one query. Main: build. Async (shared DB): insert missing rows, re-read. Main: publish. */
    private void load(List<TownInfo> fresh, TownMarketSettings settings, int epoch) {
        for (TownInfo info : fresh) loading.add(info.uuid());
        List<String> ids = new ArrayList<>();
        for (TownInfo info : fresh) ids.add(TownMarket.idFor(info.uuid()));
        boolean shared = DatabaseManager.get().getDatabase() instanceof me.bounser.nascraft.database.mysql.MariaDB;

        async(() -> {
            Map<String, ItemProperties.State> rows;
            try (Connection db = DatabaseExecutor.getInstance().getConnection()) {
                rows = ItemProperties.retrieveForPorts(db, ids);
            } catch (Exception ex) {
                fail(fresh, "reading rows failed: " + ex);
                return;
            }
            sync(() -> {
                if (stale(epoch, settings)) { done(fresh); return; }
                List<TownMarket> built = new ArrayList<>();
                List<Item> missing = new ArrayList<>();
                for (TownInfo info : fresh) {
                    try {
                        TownMarket market = new TownMarket(info.uuid(), info.name(), info.spawn(), info.tier(), info.production(), settings);
                        market.setupGoods(rows);
                        missing.addAll(market.takeMissingRows());
                        built.add(market);
                    } catch (RuntimeException ex) {
                        Nascraft.getInstance().getLogger().warning("Town market for " + info.name() + " failed to build: " + ex);
                    }
                }
                if (!shared || missing.isEmpty()) { publish(built, fresh, epoch, settings); return; }
                // Shared DB: a market's rows must exist before anyone trades or restocks it (a missing row halts
                // trading). INSERT IGNORE: if another shard seeded them first, its stock wins; re-read and apply.
                async(() -> {
                    Map<String, ItemProperties.State> seeded;
                    try (Connection db = DatabaseExecutor.getInstance().getConnection()) {
                        ItemProperties.insertMissing(db, missing, true);
                        List<String> touched = new ArrayList<>();
                        for (Item item : missing) if (!touched.contains(item.getPort().getId())) touched.add(item.getPort().getId());
                        seeded = ItemProperties.retrieveForPorts(db, touched);
                    } catch (Exception ex) {
                        fail(fresh, "seeding rows failed: " + ex);
                        return;
                    }
                    sync(() -> {
                        for (Item item : missing) {
                            ItemProperties.State row = seeded.get(ItemProperties.key(item.getPort().getId(), item.getIdentifier()));
                            if (row != null) ItemProperties.apply(item, row);
                        }
                        publish(built, fresh, epoch, settings);
                    });
                });
            });
        });
    }

    private void publish(List<TownMarket> built, List<TownInfo> fresh, int epoch, TownMarketSettings settings) {
        try {
            if (stale(epoch, settings)) return;
            MarketManager markets = MarketManager.getInstance();
            List<TownMarket> add = new ArrayList<>();
            for (TownMarket market : built) if (markets.getTownMarket(market.getTownUuid()) == null) add.add(market);
            markets.addTownMarkets(add);
            for (TownMarket market : add) TasksManager.getInstance().scheduleRestock(market);
            if (!add.isEmpty()) Nascraft.getInstance().getLogger().info("Opened " + add.size() + " town market(s); " + markets.getTownMarkets().size() + " total.");
        } finally { done(fresh); }
    }

    /** A reload (new epoch / new settings) happened while loading: drop this batch, the next poll redoes it. */
    private static boolean stale(int epoch, TownMarketSettings settings) {
        MarketManager markets = MarketManager.getInstanceIfPresent();
        return markets == null || markets.getEpoch() != epoch || Config.getInstance().getTownMarketSettings() != settings;
    }

    private void done(List<TownInfo> fresh) { for (TownInfo info : fresh) loading.remove(info.uuid()); }

    private void fail(List<TownInfo> fresh, String why) {
        sync(() -> {
            Nascraft.getInstance().getLogger().warning("Town markets not opened (retry next poll): " + why);
            done(fresh);
        });
    }

    private static void async(Runnable task) {
        if (Nascraft.getInstance().isEnabled()) Bukkit.getScheduler().runTaskAsynchronously(Nascraft.getInstance(), task);
    }

    private static void sync(Runnable task) {
        if (Nascraft.getInstance().isEnabled()) Bukkit.getScheduler().runTask(Nascraft.getInstance(), task);
    }
}
