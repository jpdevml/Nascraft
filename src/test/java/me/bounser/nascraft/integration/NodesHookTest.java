package me.bounser.nascraft.integration;

import org.bukkit.Location;
import org.junit.After;
import org.junit.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.Assert.*;

public class NodesHookTest {

    @After public void reset() { NodesHook.reset(); }

    @Test public void noServerOrNoNodesMeansUnavailableNotACrash() {
        NodesHook hook = NodesHook.get();
        assertFalse(hook.available());
        assertNotNull(hook.unavailableReason());
        assertEquals(0, hook.marketTier(new Object()));
        assertNull(hook.townAt(null));
        assertTrue(hook.towns().isEmpty());
        assertTrue(hook.production(new Object()).isEmpty());
        assertFalse(hook.levelsEnabled());
    }

    @Test public void nullApiIsUnavailable() {
        assertFalse(NodesHook.fromApi(null).available());
    }

    /** A Nodes build from before town levels: no getTownMarketTier / getTownAt. */
    public static class OldApi {
        public LinkedHashMap<String, Town> getTowns() { return new LinkedHashMap<>(); }
    }

    @Test public void oldNodesBuildIsUnavailable() {
        NodesHook hook = NodesHook.fromApi(new OldApi());
        assertFalse(hook.available());
        assertTrue(hook.unavailableReason().contains("getTownMarketTier"));
    }

    public static class Town {
        private final UUID uuid; private final String name;
        Town(UUID uuid, String name) { this.uuid = uuid; this.name = name; }
        public UUID getUuid() { return uuid; }
        public String getName() { return name; }
        public Location getSpawnpoint() { return null; }
    }

    public static class NewApi {
        final Town town = new Town(UUID.randomUUID(), "Ironhold");
        public boolean levelsEnabled() { return true; }
        public int getTownLevel(Town t) { return 12; }
        public int getTownMarketTier(Town t) { return 3; }
        public Map<String, Double> getTownProduction(Town t) { return Map.of("WHEAT", 4.5, "nodes:fossil", 1.0); }
        public Town getTownAt(Location location) { return town; }
        public LinkedHashMap<String, Town> getTowns() { LinkedHashMap<String, Town> m = new LinkedHashMap<>(); m.put(town.name, town); return m; }
    }

    @Test public void reflectsTheTownLevelApi() {
        NewApi api = new NewApi();
        NodesHook hook = NodesHook.fromApi(api);
        assertTrue(hook.available());
        assertTrue(hook.levelsEnabled());
        Object town = hook.towns().iterator().next();
        assertEquals(api.town.uuid, hook.townUuid(town));
        assertEquals("Ironhold", hook.townName(town));
        assertNull(hook.townSpawn(town));
        assertEquals(12, hook.townLevel(town));
        assertEquals(3, hook.marketTier(town));
        assertEquals(4.5, hook.production(town).get("WHEAT"), 0);
        assertSame(api.town, hook.townAt(new Location(null, 0, 0, 0)));
        // No getTownFromUUID: falls back to scanning getTowns().
        assertSame(api.town, hook.townFromUuid(api.town.uuid));
    }
}
