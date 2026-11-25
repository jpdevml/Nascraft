package me.bounser.nascraft.market;

import me.bounser.nascraft.Nascraft;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;

import java.lang.reflect.Method;
import java.util.Map;
import java.util.Optional;

/**
 * Goods defined by a CrusalisCore item ({@code core-item: core:wolf_pelt} in items.yml). Core stamps every item it
 * mints with its registered id under {@code crusalis:registered_type}; such goods match on that id alone, so a stack
 * Core re-minted (new lore, version, fingerprint) still counts as the same good. Vanilla goods keep isSimilar.
 * Core is reached by reflection: Nascraft runs without it, and a core-item good is then skipped.
 */
public final class CoreGoods {

    private static final NamespacedKey TYPE_KEY = new NamespacedKey("crusalis", "registered_type");

    private static Method create;
    private static boolean looked;

    private CoreGoods() { }

    /** The Core item id stamped on {@code stack}, or null for anything Core didn't mint. */
    public static String id(ItemStack stack) {
        if (stack == null || stack.getType().isAir() || !stack.hasItemMeta()) return null;
        return stack.getPersistentDataContainer().get(TYPE_KEY, PersistentDataType.STRING);
    }

    /** Whether {@code candidate} is the good {@code good}: same Core id for Core goods, isSimilar otherwise. */
    public static boolean matches(ItemStack candidate, ItemStack good) {
        if (candidate == null || good == null) return false;
        String goodId = id(good);
        if (goodId != null) return goodId.equals(id(candidate));
        return candidate.isSimilar(good);
    }

    /** How many of {@code good} the inventory's storage slots hold. */
    public static int count(Inventory inventory, ItemStack good) {
        int count = 0;
        for (ItemStack stack : inventory.getStorageContents())
            if (matches(stack, good)) count += stack.getAmount();
        return count;
    }

    public static boolean containsAtLeast(Inventory inventory, ItemStack good, int amount) {
        if (id(good) == null) return inventory.containsAtLeast(good, amount);
        return count(inventory, good) >= amount;
    }

    /** Removes up to {@code amount} of {@code good}; returns how many could not be removed (0 = all taken). */
    public static int remove(Inventory inventory, ItemStack good, int amount) {
        if (amount <= 0) return 0;
        if (id(good) == null) {
            ItemStack operation = good.clone();
            operation.setAmount(amount);
            Map<Integer, ItemStack> leftover = inventory.removeItem(operation);
            return leftover.values().stream().mapToInt(ItemStack::getAmount).sum();
        }
        ItemStack[] contents = inventory.getStorageContents();
        int left = amount;
        for (int slot = 0; slot < contents.length && left > 0; slot++) {
            ItemStack stack = contents[slot];
            if (!matches(stack, good)) continue;
            int take = Math.min(left, stack.getAmount());
            left -= take;
            if (take == stack.getAmount()) inventory.setItem(slot, null);
            else { stack.setAmount(stack.getAmount() - take); inventory.setItem(slot, stack); }
        }
        return left;
    }

    /** A fresh stack of the Core item {@code id}, or empty when Core is absent or doesn't know the id. */
    @SuppressWarnings("unchecked")
    public static Optional<ItemStack> create(String id) {
        Method method = createMethod();
        if (method == null) return Optional.empty();
        try {
            return (Optional<ItemStack>) method.invoke(null, id);
        } catch (ReflectiveOperationException | RuntimeException e) {
            Nascraft.getInstance().getLogger().warning("CrusalisCore failed to mint " + id + ": " + e);
            return Optional.empty();
        }
    }

    private static synchronized Method createMethod() {
        if (looked) return create;
        looked = true;
        if (Bukkit.getPluginManager().getPlugin("CrusalisCore") == null) return null;
        try {
            ClassLoader loader = Bukkit.getPluginManager().getPlugin("CrusalisCore").getClass().getClassLoader();
            create = Class.forName("gg.crusalis.crusalisCore.api.item.ItemsApi", true, loader).getMethod("create", String.class);
        } catch (ReflectiveOperationException | LinkageError e) {
            Nascraft.getInstance().getLogger().warning("CrusalisCore is loaded but its ItemsApi isn't reachable: " + e);
        }
        return create;
    }
}
