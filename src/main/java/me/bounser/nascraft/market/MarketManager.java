package me.bounser.nascraft.market;

import de.tr7zw.changeme.nbtapi.NBT;
import me.bounser.nascraft.Nascraft;
import me.bounser.nascraft.database.DatabaseExecutor;
import me.bounser.nascraft.database.DatabaseManager;
import me.bounser.nascraft.inventorygui.MarketMenuManager;
import me.bounser.nascraft.managers.TasksManager;
import me.bounser.nascraft.config.Config;
import me.bounser.nascraft.market.unit.Item;
import org.bukkit.Location;

import java.util.*;

public class MarketManager {

    // Replaced wholesale on reload (never mutated in place) so async/JDA
    // readers always see either the old or the new set of ports.
    private volatile Map<String, Port> ports = new LinkedHashMap<>();
    private volatile Port globalMarket;
    // Configured (circle) ports only: getPortAt scans these, then asks Nodes once for the town.
    private volatile List<Port> configPorts = List.of();
    // Town markets by town UUID; also present in `ports` under their town-<uuid> id. Copy-on-write.
    private volatile Map<UUID, TownMarket> townMarkets = Map.of();
    // Bumped by setupPorts: an async town-market load that started before a reload is discarded.
    private volatile int epoch;

    private volatile boolean active = true;
    private volatile boolean localHalt; // do not resume an uncertain local settlement from a remote poll

    private int operationsLastHour = 0;

    private List<String> ignoredKeys = new ArrayList<>();

    private static MarketManager instance = null;

    public static MarketManager getInstance() { return instance == null ? new MarketManager() : instance; }

    /** Like getInstance but never constructs: for save/shutdown paths. */
    public static MarketManager getInstanceIfPresent() { return instance; }

    private MarketManager() {
        instance = this;

        if (!setupPorts()) {
            Nascraft.getInstance().getServer().getPluginManager().disablePlugin(Nascraft.getInstance());
            return;
        }

        ignoredKeys = Config.getInstance().getIgnoredKeys();

        active = !Config.getInstance().isMarketClosed();
        if (DatabaseManager.get().getDatabase() instanceof me.bounser.nascraft.database.mysql.MariaDB maria)
            active &= !maria.isPaused();

        TasksManager.getInstance();
    }

    public boolean setupPorts() {

        Config config = Config.getInstance();

        Map<String, Port> newPorts = new LinkedHashMap<>();

        for (String portId : config.getPortIds()) {

            if (portId.equalsIgnoreCase("global")) {
                Nascraft.getInstance().getLogger().warning("'global' is reserved for the global market. Skipping conflicting port.");
                continue;
            }
            if (TownMarket.isTownId(portId)) {
                Nascraft.getInstance().getLogger().warning("Port ids starting with '" + TownMarket.PREFIX + "' are reserved for town markets. Skipping '" + portId + "'.");
                continue;
            }
            Port port = config.buildPort(portId);

            if (port == null) {
                Nascraft.getInstance().getLogger().warning("Port '" + portId + "' is misconfigured and was skipped.");
                continue;
            }

            port.setupGoods();

            for (Item item : port.getAllItems())
                if (item.isParent()) DatabaseManager.get().getDatabase().retrieveItem(item);

            newPorts.put(portId, port);
        }

        if (newPorts.isEmpty() && config.getGlobalGoods().isEmpty()) {
            Nascraft.getInstance().getLogger().severe("No markets defined in ports.yml! Define a port or global-market goods.");
            return false;
        }

        Port newGlobal = new Port("global", config.getGlobalDisplayName(), null, 0, 0, 0,
                config.getGlobalRestockMin(), config.getGlobalRestockMax());
        newGlobal.setupGoods();
        for (Item item : newGlobal.getParentItems())
            if (!item.isPlayerOnly()) DatabaseManager.get().getDatabase().retrieveItem(item);

        // Town markets are dropped here and rediscovered by the town sync right after (reload / startup).
        epoch++;
        configPorts = List.copyOf(newPorts.values());
        townMarkets = Map.of();
        ports = newPorts;
        globalMarket = newGlobal;

        Nascraft.getInstance().getLogger().info("Loaded " + ports.size() + " ports.");
        return true;
    }

    public void reload() {

        // Queue a save (it snapshots the items at call time) and wait for it
        // to land before re-reading item state from the database.
        DatabaseManager.get().getDatabase().saveEverything();
        if (!DatabaseExecutor.getInstance().flush(15)) {
            stop();
            throw new IllegalStateException("Timed out waiting for database writes; reload aborted and trading stopped");
        }

        TasksManager.getInstance().cancelRestockTasks();
        MarketMenuManager.getInstance().closeAllMenus();

        if (!setupPorts()) {
            Nascraft.getInstance().getLogger().severe("Reload aborted: keeping the previous ports.");
            TasksManager.getInstance().scheduleRestockTasks();
            return;
        }

        ignoredKeys = Config.getInstance().getIgnoredKeys();

        TasksManager.getInstance().scheduleRestockTasks();
        me.bounser.nascraft.web.ExchangePages.write();
        me.bounser.nascraft.market.town.TownMarketSync.get().pollSoon();
    }

    public Collection<Port> getPorts() { return ports.values(); }

    public Set<String> getPortIds() { return ports.keySet(); }

    public Port getPort(String id) { return "global".equalsIgnoreCase(id) ? globalMarket : ports.get(id); }

    public Port getGlobalMarket() { return globalMarket; }

    public Port getMarketAt(Location location) {
        Port local = getPortAt(location);
        return local == null ? globalMarket : local;
    }

    public Port getPortAt(Location location) {
        for (Port port : configPorts)
            if (port.isInside(location)) return port;
        Map<UUID, TownMarket> towns = townMarkets;
        if (towns.isEmpty()) return null;
        // One (chunk-cached) Nodes lookup, not one per town market.
        UUID town = me.bounser.nascraft.market.town.TownMarketSync.get().townAt(location);
        return town == null ? null : towns.get(town);
    }

    // ---- town markets (main thread) ----

    public int getEpoch() { return epoch; }

    public Collection<TownMarket> getTownMarkets() { return townMarkets.values(); }

    public TownMarket getTownMarket(UUID town) { return townMarkets.get(town); }

    /** Publishes loaded town markets: copy-on-write, no reload. The caller schedules their restocks. */
    public void addTownMarkets(Collection<TownMarket> markets) {
        if (markets.isEmpty()) return;
        Map<String, Port> nextPorts = new LinkedHashMap<>(ports);
        Map<UUID, TownMarket> nextTowns = new HashMap<>(townMarkets);
        for (TownMarket market : markets) {
            nextPorts.put(market.getId(), market);
            nextTowns.put(market.getTownUuid(), market);
        }
        ports = nextPorts;
        townMarkets = Map.copyOf(nextTowns);
    }

    /** Unpublishes a town market (copy-on-write). Its DB rows are kept. */
    public void removeTownMarket(TownMarket market) {
        if (townMarkets.get(market.getTownUuid()) != market) return;
        Map<String, Port> nextPorts = new LinkedHashMap<>(ports);
        nextPorts.remove(market.getId(), market);
        Map<UUID, TownMarket> nextTowns = new HashMap<>(townMarkets);
        nextTowns.remove(market.getTownUuid());
        ports = nextPorts;
        townMarkets = Map.copyOf(nextTowns);
    }

    // synchronized: the shared scheduler can stop() from an async task while the status poll applies on the main thread.
    public synchronized void stopLocally() { localHalt = true; active = false; }

    /** Last shared pause flag seen by the status poll, so an error halt's auto-resume never overrides an admin pause. */
    private boolean sharedPaused;
    private static final long ERROR_HALT_TICKS = 20L * 60;
    /** Counts error halts, so only the newest one's timer resumes trading. */
    private final java.util.concurrent.atomic.AtomicInteger errorHalts = new java.util.concurrent.atomic.AtomicInteger();

    /**
     * A database error: stop trading on this shard only, then resume by itself a minute later. Errors used to call
     * {@link #stop()}, which set the network-wide pause and kept every shard's market closed until an admin ran
     * {@code /nascraft resume} (found paused on 2026-12-18 and 2026-12-20; James: "the market should be on 24/7").
     * The caller has already logged what went wrong. {@code /nascraft stop} is still the network-wide switch.
     */
    public void haltForError() {
        stopLocally();
        int halt = errorHalts.incrementAndGet();
        try {
            org.bukkit.Bukkit.getScheduler().runTaskLater(me.bounser.nascraft.Nascraft.getInstance(), () -> {
                if (errorHalts.get() != halt) return; // a later error restarted the minute
                synchronized (this) {
                    localHalt = false;
                    active = !sharedPaused && !Config.getInstance().isMarketClosed();
                }
                me.bounser.nascraft.Nascraft.getInstance().getLogger().info("Trading resumed on this server after a database error halt.");
            }, ERROR_HALT_TICKS);
        } catch (RuntimeException | LinkageError e) {
            // Disabling: nothing to resume.
        }
    }
    public void stop() {
        stopLocally();
        if (DatabaseManager.get().getDatabase() instanceof me.bounser.nascraft.database.mysql.MariaDB maria) {
            try { maria.setPaused(true); }
            catch (RuntimeException ex) { Nascraft.getInstance().getLogger().severe("Cannot signal network-wide trading pause: " + ex); }
        }
    }
    public void resume() {
        if (DatabaseManager.get().getDatabase() instanceof me.bounser.nascraft.database.mysql.MariaDB maria)
            maria.setPaused(false);
        synchronized (this) {
            localHalt = false;
            active = true;
        }
    }
    /** Only called by the shared-status poller; never writes the DB from a poll. */
    public synchronized void syncPaused(boolean paused) { sharedPaused = paused; active = !paused && !localHalt && !Config.getInstance().isMarketClosed(); }

    public boolean getActive() { return active; }

    public boolean isSimilarEnough(org.bukkit.inventory.ItemStack itemStack1, org.bukkit.inventory.ItemStack itemStack2) {

        if (itemStack1 == null || itemStack2 == null) return false;

        if (!itemStack1.getType().equals(itemStack2.getType())) return false;

        org.bukkit.inventory.ItemStack itemStackWithoutFlags1 = itemStack1.clone();
        org.bukkit.inventory.ItemStack itemStackWithoutFlags2 = itemStack2.clone();

        for (String ignoredKey : ignoredKeys) {
            NBT.modify(itemStackWithoutFlags1, nbt -> {
                nbt.removeKey(ignoredKey);
            });
            NBT.modify(itemStackWithoutFlags2, nbt -> {
                nbt.removeKey(ignoredKey);
            });
        }

        return itemStackWithoutFlags1.isSimilar(itemStackWithoutFlags2);
    }

    public int getOperationsLastHour() { return operationsLastHour; }

    public void addOperation() { operationsLastHour++; }

    public void setOperationsLastHour(int operations) { operationsLastHour = operations; }
}
