package me.bounser.nascraft.integration;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * Reflection-only bridge to Nodes (plugin name {@code nodes}). Nascraft never links against Nodes: it must run
 * without it and against Nodes builds that lack the town-level API, in which case town markets are simply off.
 *
 * <p>Resolution is lazy (load order: Nodes may enable after us) and retried at most every
 * {@link #RETRY_MILLIS} while it fails. Methods are looked up once and cached. Every call goes to Nodes'
 * in-memory state and must be made on the main thread; nothing here is thread-safe.
 */
public final class NodesHook {

    static final long RETRY_MILLIS = 30_000;

    private static NodesHook instance;

    /** The process-wide hook, resolving Nodes now if it has not been yet. */
    public static NodesHook get() {
        if (instance == null || (!instance.available() && instance.retryDue())) instance = resolveFromServer();
        return instance;
    }

    /** Never resolves; for read-only callers (async, display) that must not touch Bukkit. */
    public static NodesHook peek() { return instance; }

    /** Drop the cached hook (Nodes reloaded, tests). */
    public static void reset() { instance = null; }

    private final Object api;
    private final String unavailableReason;
    private final long resolvedAt = System.currentTimeMillis();

    // API methods (on the NodesAPI object).
    private final Method levelsEnabled, townLevel, marketTier, production, townAt, towns, townFromUuid;
    // Town getters (Kotlin properties).
    private Method townUuid, townName, townSpawn;
    private Class<?> townClass;

    private NodesHook(String reason) {
        this.api = null;
        this.unavailableReason = reason;
        levelsEnabled = townLevel = marketTier = production = townAt = towns = townFromUuid = null;
    }

    private NodesHook(Object api, Map<String, Method> methods) {
        this.api = api;
        this.unavailableReason = null;
        this.levelsEnabled = methods.get("levelsEnabled");
        this.townLevel = methods.get("getTownLevel");
        this.marketTier = methods.get("getTownMarketTier");
        this.production = methods.get("getTownProduction");
        this.townAt = methods.get("getTownAt");
        this.towns = methods.get("getTowns");
        this.townFromUuid = methods.get("getTownFromUUID");
    }

    private boolean retryDue() { return System.currentTimeMillis() - resolvedAt >= RETRY_MILLIS; }

    /** Required for town markets; a Nodes build missing any of them leaves town markets off. */
    static final String[] REQUIRED = {"getTownMarketTier", "getTownAt", "getTowns"};
    /** Used when present. */
    static final String[] OPTIONAL = {"levelsEnabled", "getTownLevel", "getTownProduction", "getTownFromUUID"};

    private static NodesHook resolveFromServer() {
        Plugin nodes;
        try { nodes = Bukkit.getPluginManager().getPlugin("nodes"); }
        catch (RuntimeException | LinkageError ex) { return new NodesHook("no server"); }
        if (nodes == null) return new NodesHook("Nodes is not installed");
        if (!nodes.isEnabled()) return new NodesHook("Nodes is not enabled");
        Object api;
        try {
            Class<?> provider = Class.forName("phonon.nodes.api.NodesAPIProvider", true, nodes.getClass().getClassLoader());
            Field field = provider.getField("INSTANCE");
            Object holder = field.get(null);
            Method getApi = provider.getMethod("getAPI");
            api = getApi.invoke(holder);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ex) {
            Throwable cause = ex instanceof java.lang.reflect.InvocationTargetException ite && ite.getCause() != null ? ite.getCause() : ex;
            return new NodesHook("Nodes API not ready: " + cause);
        }
        NodesHook hook = fromApi(api);
        if (!hook.available()) log("Town markets unavailable: " + hook.unavailableReason());
        return hook;
    }

    /** Builds the hook around a NodesAPI object (or any object with the same method names). */
    public static NodesHook fromApi(Object api) {
        if (api == null) return new NodesHook("Nodes API is null");
        Map<String, Method> found = new LinkedHashMap<>();
        for (String name : REQUIRED) {
            Method method = find(api.getClass(), name);
            if (method == null) return new NodesHook("this Nodes build has no " + name + "(); update Nodes (town-levels)");
            found.put(name, method);
        }
        for (String name : OPTIONAL) {
            Method method = find(api.getClass(), name);
            if (method != null) found.put(name, method);
        }
        return new NodesHook(api, found);
    }

    /** Unavailable hook, for tests and for "Nodes missing". */
    public static NodesHook absent(String reason) { return new NodesHook(reason); }

    private static Method find(Class<?> type, String name) {
        // Prefer the declaration on a public interface (NodesAPI): it can always be invoked.
        for (Class<?> face : allInterfaces(type)) {
            for (Method method : face.getMethods()) if (method.getName().equals(name)) return method;
        }
        for (Method method : type.getMethods()) {
            if (!method.getName().equals(name)) continue;
            try { method.setAccessible(true); } catch (RuntimeException ignored) { }
            return method;
        }
        return null;
    }

    private static List<Class<?>> allInterfaces(Class<?> type) {
        List<Class<?>> out = new ArrayList<>();
        for (Class<?> c = type; c != null; c = c.getSuperclass())
            for (Class<?> face : c.getInterfaces()) if (!out.contains(face)) out.add(face);
        return out;
    }

    private static void log(String message) {
        try { Logger logger = Bukkit.getLogger(); logger.info("[Nascraft] " + message); }
        catch (RuntimeException | LinkageError ignored) { }
    }

    public boolean available() { return api != null; }

    /** Why the hook is off, or null when it is on. */
    public String unavailableReason() { return unavailableReason; }

    private Object call(Method method, Object... args) {
        if (method == null || api == null) return null;
        try { return method.invoke(api, args); }
        catch (ReflectiveOperationException | RuntimeException ex) {
            throw new IllegalStateException("Nodes call " + method.getName() + " failed", ex instanceof java.lang.reflect.InvocationTargetException ite && ite.getCause() != null ? ite.getCause() : ex);
        }
    }

    public boolean levelsEnabled() {
        Object out = call(levelsEnabled);
        return out instanceof Boolean b && b;
    }

    public int townLevel(Object town) {
        Object out = town == null ? null : call(townLevel, town);
        return out instanceof Number n ? n.intValue() : 0;
    }

    /** 0 = no market, 1..5 (or whatever Nodes' perk ladder hands out). */
    public int marketTier(Object town) {
        Object out = town == null ? null : call(marketTier, town);
        return out instanceof Number n ? Math.max(0, n.intValue()) : 0;
    }

    /** Production per income period keyed by Nodes ItemKind key; empty when unsupported. */
    public Map<String, Double> production(Object town) {
        Object out = town == null ? null : call(production, town);
        if (!(out instanceof Map<?, ?> map)) return Collections.emptyMap();
        Map<String, Double> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : map.entrySet())
            if (e.getKey() != null && e.getValue() instanceof Number n) copy.put(e.getKey().toString(), n.doubleValue());
        return copy;
    }

    /** The town owning the land at {@code location}, or null (wilderness, occupied, not a Nodes world). */
    public Object townAt(Location location) {
        return location == null ? null : call(townAt, location);
    }

    /** All towns (live objects; read on the main thread). */
    public Collection<?> towns() {
        Object out = call(towns);
        if (out instanceof Map<?, ?> map) return new ArrayList<>(map.values());
        if (out instanceof Collection<?> collection) return new ArrayList<>(collection);
        return Collections.emptyList();
    }

    public Object townFromUuid(UUID uuid) {
        if (townFromUuid != null) return call(townFromUuid, uuid);
        for (Object town : towns()) if (uuid.equals(townUuid(town))) return town;
        return null;
    }

    private void bindTown(Object town) {
        if (townClass == town.getClass()) return;
        townClass = town.getClass();
        townUuid = getter(townClass, "getUuid");
        townName = getter(townClass, "getName");
        townSpawn = getter(townClass, "getSpawnpoint");
    }

    private static Method getter(Class<?> type, String name) {
        try {
            Method method = type.getMethod(name);
            try { method.setAccessible(true); } catch (RuntimeException ignored) { }
            return method;
        } catch (NoSuchMethodException ex) { return null; }
    }

    private Object read(Method getter, Object town) {
        if (getter == null) return null;
        try { return getter.invoke(town); }
        catch (ReflectiveOperationException | RuntimeException ex) { return null; }
    }

    public UUID townUuid(Object town) {
        if (town == null) return null;
        bindTown(town);
        Object out = read(townUuid, town);
        return out instanceof UUID uuid ? uuid : null;
    }

    public String townName(Object town) {
        if (town == null) return null;
        bindTown(town);
        Object out = read(townName, town);
        return out == null ? null : out.toString();
    }

    public Location townSpawn(Object town) {
        if (town == null) return null;
        bindTown(town);
        Object out = read(townSpawn, town);
        return out instanceof Location location ? location.clone() : null;
    }
}
