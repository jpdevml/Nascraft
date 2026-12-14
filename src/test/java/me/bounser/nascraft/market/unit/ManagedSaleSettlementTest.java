package me.bounser.nascraft.market.unit;

import me.bounser.nascraft.Nascraft;
import me.bounser.nascraft.database.DatabaseManager;
import me.bounser.nascraft.database.mysql.MariaDB;
import me.bounser.nascraft.managers.InventoryManager;
import me.bounser.nascraft.managers.MoneyManager;
import me.bounser.nascraft.managers.currencies.Currency;
import me.bounser.nascraft.market.CoreGoods;
import me.bounser.nascraft.market.MarketManager;
import me.bounser.nascraft.market.Port;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.plugin.PluginManager;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Item.sell on a shared database: a sale worth nothing is refused before any item is taken, and a refused payout
 * stops the market only when it can't be shown that nothing was paid (the balance didn't move: items back, trade fails).
 */
public class ManagedSaleSettlementTest {

    private final List<MockedStatic<?>> statics = new ArrayList<>();
    private final UUID uuid = UUID.randomUUID();
    private Item item;
    private Price price;
    private MoneyManager money;
    private MarketManager markets;
    private ItemStack operation;
    private MockedStatic<CoreGoods> goods;
    private MockedStatic<InventoryManager> inventory;

    @Before public void setUp() throws Exception {
        Player player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(uuid);
        when(player.getInventory()).thenReturn(mock(PlayerInventory.class));
        OfflinePlayer offline = mock(OfflinePlayer.class);
        MockedStatic<Bukkit> bukkit = stub(Bukkit.class);
        bukkit.when(() -> Bukkit.getPlayer(uuid)).thenReturn(player);
        bukkit.when(() -> Bukkit.getOfflinePlayer(uuid)).thenReturn(offline);
        bukkit.when(Bukkit::getPluginManager).thenReturn(mock(PluginManager.class));

        MariaDB maria = mock(MariaDB.class);
        when(maria.trade(any(), any())).thenAnswer(inv -> ((MariaDB.TradeAction) inv.getArgument(1)).run(null));
        DatabaseManager manager = mock(DatabaseManager.class);
        when(manager.getDatabase()).thenReturn(maria);
        stub(DatabaseManager.class).when(DatabaseManager::get).thenReturn(manager);

        markets = mock(MarketManager.class);
        when(markets.getActive()).thenReturn(true);
        stub(MarketManager.class).when(MarketManager::getInstance).thenReturn(markets);
        money = mock(MoneyManager.class);
        stub(MoneyManager.class).when(MoneyManager::getInstance).thenReturn(money);
        Nascraft plugin = mock(Nascraft.class);
        when(plugin.getLogger()).thenReturn(java.util.logging.Logger.getAnonymousLogger());
        stub(Nascraft.class).when(Nascraft::getInstance).thenReturn(plugin);
        goods = stub(CoreGoods.class);
        goods.when(() -> CoreGoods.containsAtLeast(any(), any(), anyInt())).thenReturn(true);
        goods.when(() -> CoreGoods.remove(any(), any(), anyInt())).thenReturn(0);
        inventory = stub(InventoryManager.class);

        Port port = mock(Port.class);
        when(port.getId()).thenReturn("global");
        when(port.isTradingOpen()).thenReturn(true);
        when(port.sellCeiling(any())).thenReturn(Integer.MAX_VALUE);
        price = mock(Price.class);
        when(price.canStockChange(anyFloat(), anyBoolean())).thenReturn(true);
        when(price.getSellTaxMultiplier()).thenReturn(1f);
        ItemStack stack = mock(ItemStack.class);
        operation = mock(ItemStack.class);
        when(stack.clone()).thenReturn(operation);

        // The real Item, without its Bukkit-bound constructor.
        item = mock(Item.class, withSettings().defaultAnswer(CALLS_REAL_METHODS));
        set("itemStack", stack); set("identifier", "iron"); set("port", port); set("price", price);
        set("currency", mock(Currency.class)); set("multiplier", 1f); set("childs", new ArrayList<Item>());
    }

    private void set(String field, Object value) throws Exception {
        Field f = Item.class.getDeclaredField(field);
        f.setAccessible(true);
        f.set(item, value);
    }

    private <T> MockedStatic<T> stub(Class<T> type) {
        MockedStatic<T> mocked = mockStatic(type);
        statics.add(mocked);
        return mocked;
    }

    @After public void tearDown() { for (MockedStatic<?> s : statics) s.close(); }

    @Test public void zeroWorthSaleTakesNothing() throws Exception {
        when(price.getProjectedCost(anyFloat(), anyFloat())).thenReturn(0.0);
        assertEquals(-1, item.sell(3, uuid, false), 0);
        verify(money, never()).deposit(any(), any(), anyDouble());
        verify(markets, never()).stop();
        verifyNoItemsTaken();
    }

    @Test public void refusedPayoutWithUnchangedBalanceReturnsTheItems() throws Exception {
        when(price.getProjectedCost(anyFloat(), anyFloat())).thenReturn(4.5);
        when(money.deposit(any(), any(), anyDouble())).thenReturn(false);
        when(money.balanceOrNaN(any())).thenReturn(100.0, 100.0);
        assertEquals(-1, item.sell(3, uuid, false), 0);
        verify(markets, never()).stop();
        verifyItemsReturned(1);
        verify(price, never()).impact(anyDouble());
    }

    @Test public void refusedPayoutWithMovedBalanceStopsTrading() throws Exception {
        when(price.getProjectedCost(anyFloat(), anyFloat())).thenReturn(4.5);
        when(money.deposit(any(), any(), anyDouble())).thenReturn(false);
        when(money.balanceOrNaN(any())).thenReturn(100.0, 104.5);
        assertEquals(-2, item.sell(3, uuid, false), 0);
        verify(markets).stop();
        verifyItemsReturned(0);
    }

    @Test public void refusedPayoutWithUnreadableBalanceStopsTrading() throws Exception {
        when(price.getProjectedCost(anyFloat(), anyFloat())).thenReturn(4.5);
        when(money.deposit(any(), any(), anyDouble())).thenReturn(false);
        when(money.balanceOrNaN(any())).thenReturn(Double.NaN);
        assertEquals(-2, item.sell(3, uuid, false), 0);
        verify(markets).stop();
        verifyItemsReturned(0);
    }

    @Test public void paidSaleSettles() throws Exception {
        when(price.getProjectedCost(anyFloat(), anyFloat())).thenReturn(4.5);
        when(money.deposit(any(), any(), anyDouble())).thenReturn(true);
        assertEquals(4.5, item.sell(3, uuid, false), 0);
        verify(markets, never()).stop();
        verifyItemsReturned(0);
    }

    private void verifyNoItemsTaken() { goods.verify(() -> CoreGoods.remove(any(), any(), anyInt()), never()); }

    private void verifyItemsReturned(int times) {
        inventory.verify(() -> InventoryManager.addItemsToInventory(any(), eq(operation), eq(3)), times(times));
    }
}
