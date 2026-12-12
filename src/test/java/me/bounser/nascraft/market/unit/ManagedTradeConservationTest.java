package me.bounser.nascraft.market.unit;

import me.bounser.nascraft.config.Config;
import me.bounser.nascraft.managers.currencies.Currency;
import me.bounser.nascraft.market.GoodSettings;
import me.bounser.nascraft.market.Port;
import me.bounser.nascraft.market.Portfolio;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

/**
 * Managed trades must conserve money: no round trip and no way of splitting a trade may pay a player more than
 * the market took. Each trade runs the same steps as Item.buyManaged / Item.sellManaged: quote with
 * getProjectedCost, then changeStock, move the physical stock, then impact.
 */
public class ManagedTradeConservationTest {

    private static final double[] DEPTHS = {0, 8, 32, 128, 1024};
    private static final float[][] TAXES = {{0, 0}, {0.04f, 0.06f}, {0.01f, 0}, {0, 0.01f}};
    private static final float[] ELASTICITIES = {0, 1, 5};
    private static final int[] AMOUNTS = {1, 7, 64, 500, 1300, 2304, 10_000, 100_000};
    private static final double[] FACTORS = {0, 0.5, -0.85};
    private static final double[] PRICES = {0.37, 10, 250};

    private MockedStatic<Config> configStatic;
    private Item item;

    // The one market alive at a time: its physical stock and settings, read by the stubs below.
    private int physical;
    private double topLimit;
    private Price current;
    private boolean townMarket;

    @Before public void setUp() {
        Config config = mock(Config.class);
        when(config.getNoiseMultiplier()).thenReturn(1f);
        when(config.getElasticityMultiplier()).thenReturn(1f);
        when(config.getMarketMaxSwing()).thenReturn(0.9);
        when(config.getSharesEnabled()).thenReturn(true);
        when(config.getSharesFee()).thenReturn(0.015);
        configStatic = mockStatic(Config.class);
        configStatic.when(Config::getInstance).thenReturn(config);
        Currency currency = mock(Currency.class);
        when(currency.getDecimalPrecission()).thenReturn(2);
        when(currency.getTopLimit()).thenAnswer(inv -> topLimit);
        when(currency.getLowLimit()).thenReturn(0.01);
        item = mock(Item.class);
        when(item.getCurrency()).thenReturn(currency);
        when(item.getPhysicalStock()).thenAnswer(inv -> physical);
        when(item.isParent()).thenReturn(true);
        when(item.getPrice()).thenAnswer(inv -> current);
        Port port = mock(Port.class);
        when(port.isTownMarket()).thenAnswer(inv -> townMarket);
        when(item.getPort()).thenReturn(port);
    }

    @After public void tearDown() { configStatic.close(); }

    /** One managed good's parameters. */
    private record Case(double price, float elasticity, float taxBuy, float taxSell, double depth, double factor,
                        boolean local, double topLimit) {
        @Override public String toString() {
            return "price=" + price + " elasticity=" + elasticity + " tax=" + taxBuy + "/" + taxSell + " depth=" + depth
                    + " factor=" + factor + " local=" + local + " top=" + topLimit;
        }
    }

    /** A fresh good in the case's starting state. Only one market is traded at a time: they share the stubs. */
    private final class Market {
        final Price price;

        Market(Case c) {
            topLimit = c.topLimit();
            physical = c.local() ? 512 : 200_000;
            GoodSettings settings = new GoodSettings((float) c.price(), c.elasticity(), 0, 0, 0, c.taxBuy(), c.taxSell(),
                    -1, -1, false, 1000, 64, false).market(0, 0.02, c.depth());
            price = new Price(item, settings);
            if (c.local()) price.setLocalModel(0.6, 0.5, 2, 1024, 0.1);
            price.setMarketStateAndStock(c.factor(), 0, 0, 0, 0);
            current = price;
            townMarket = c.local();
        }

        /** Portfolio.buy: quote, then impact(units). Shares move only the factor. */
        double buyShares(int units) {
            double cost = Portfolio.quote(item, units, true);
            price.impact(units);
            return cost;
        }

        /** Portfolio.sell: quote, then impact(-units). */
        double sellShares(int units) {
            double pay = Portfolio.quote(item, units, false);
            price.impact(-units);
            return pay;
        }

        boolean at(double factor, float stock) { return Math.abs(price.getFactor() - factor) < 1e-9 && price.getStock() == stock; }

        /** Item.sellManaged: quote, changeStock, addStock(floor(units)), impact(-units). */
        double sell(int units) {
            double pay = price.getProjectedCost(units, price.getSellTaxMultiplier());
            price.changeStock(units);
            physical += units;
            price.impact(-units);
            return pay;
        }

        /** Item.buyManaged: quote, changeStock, addStock(-ceil(units)), impact(units). */
        double buy(int units) {
            double cost = price.getProjectedCost(-units, price.getBuyTaxMultiplier());
            price.changeStock(-units);
            physical -= units;
            price.impact(units);
            return cost;
        }
    }

    private static List<Case> cases() {
        List<Case> cases = new ArrayList<>();
        for (double price : PRICES) for (float e : ELASTICITIES) for (float[] tax : TAXES) for (double depth : DEPTHS)
            for (double factor : FACTORS)
                for (boolean local : new boolean[]{false, true})
                    for (double top : new double[]{1e9, price * 1.5})
                        cases.add(new Case(price, e, tax[0], tax[1], depth, factor, local, top));
        return cases;
    }

    @Test public void roundTripsNeverCreateMoney() {
        List<String> failures = new ArrayList<>();
        for (Case c : cases()) {
            for (int amount : AMOUNTS) {
                Market m = new Market(c);
                long sellThenBuy = cents(m.sell(amount)) - cents(m.buy(amount));
                if (sellThenBuy > 0) failures.add("sell-then-buy " + amount + " gains " + sellThenBuy + " cents | " + c);
                m = new Market(c);
                long buyThenSell = -cents(m.buy(amount)) + cents(m.sell(amount));
                if (buyThenSell > 0) failures.add("buy-then-sell " + amount + " gains " + buyThenSell + " cents | " + c);
            }
        }
        assertTrue(failures.size() + " money-creating round trips, e.g.\n" + String.join("\n", failures.subList(0, Math.min(10, failures.size()))),
                failures.isEmpty());
    }

    @Test public void repeatedRoundTripsNeverCreateMoney() {
        List<String> failures = new ArrayList<>();
        for (Case c : cases()) {
            for (int amount : new int[]{64, 2304, 100_000}) {
                Market m = new Market(c);
                long money = 0;
                for (int cycle = 0; cycle < 20; cycle++) money += cents(m.sell(amount)) - cents(m.buy(amount));
                if (money > 0) failures.add("20 sell/buy cycles of " + amount + " gain " + money + " cents | " + c);
            }
        }
        assertTrue(failures.size() + " money-creating cycles, e.g.\n" + String.join("\n", failures.subList(0, Math.min(10, failures.size()))),
                failures.isEmpty());
    }

    /**
     * Goods and shares move the same market, so a loop mixing them must not pay either: each loop below holds the
     * same goods and shares at the end as at the start. Checked wherever Portfolio.tradable lets shares trade, and
     * only when the loop put the market back where it started (a clamp engaging leaves it elsewhere).
     */
    @Test public void loopsOfGoodsAndSharesNeverCreateMoney() {
        List<String> failures = new ArrayList<>();
        int checked = 0;
        for (Case c : cases()) {
            new Market(c);
            if (!Portfolio.tradable(item)) continue;
            for (int goods : new int[]{1, 64, 200, 1000, 10_000})
                for (int shares : new int[]{1, 64, 500, 2000}) {
                    long[] loops = new long[4];
                    boolean[] closed = new boolean[4];
                    Market m = new Market(c);
                    double factor = m.price.getFactor();
                    loops[0] = cents(m.sell(goods)) - cents(m.buyShares(shares)) - cents(m.buy(goods)) + cents(m.sellShares(shares));
                    closed[0] = m.at(factor, 0);
                    m = new Market(c);
                    loops[1] = -cents(m.buyShares(shares)) + cents(m.sell(goods)) + cents(m.sellShares(shares)) - cents(m.buy(goods));
                    closed[1] = m.at(factor, 0);
                    m = new Market(c);
                    loops[2] = -cents(m.buyShares(shares)) - cents(m.buy(goods)) + cents(m.sellShares(shares)) + cents(m.sell(goods));
                    closed[2] = m.at(factor, 0);
                    m = new Market(c);
                    loops[3] = -cents(m.buy(goods)) - cents(m.buyShares(shares)) + cents(m.sell(goods)) + cents(m.sellShares(shares));
                    closed[3] = m.at(factor, 0);
                    for (int i = 0; i < loops.length; i++) {
                        if (!closed[i]) continue;
                        checked++;
                        if (loops[i] > 0) failures.add("loop " + i + " with " + goods + " goods and " + shares + " shares gains " + loops[i] + " cents | " + c);
                    }
                }
        }
        assertTrue("too few closed loops checked: " + checked, checked > 10_000);
        assertTrue(failures.size() + " money-creating goods/share loops, e.g.\n" + String.join("\n", failures.subList(0, Math.min(10, failures.size()))),
                failures.isEmpty());
    }

    @Test public void splittingATradeNeverPaysMore() {
        List<String> failures = new ArrayList<>();
        int[][] splits = {{1, 1}, {1, 2, 3, 4}, {3, 1}, {1, 1, 1, 1, 1, 1, 1, 1, 1, 1}};
        for (Case c : cases()) {
            for (int amount : AMOUNTS) {
                long singleSell = cents(new Market(c).sell(amount));
                long singleBuy = cents(new Market(c).buy(amount));
                // An unlimited top price with elasticity makes a 100k buy cost ~10^13: past double's cent precision.
                if (singleBuy > TEN_BILLION_CENTS) continue;
                for (int[] weights : splits) {
                    int[] parts = parts(amount, weights);
                    long soldInParts = 0, boughtInParts = 0;
                    Market sells = new Market(c);
                    for (int part : parts) if (part > 0) soldInParts += cents(sells.sell(part));
                    Market buys = new Market(c);
                    for (int part : parts) if (part > 0) boughtInParts += cents(buys.buy(part));
                    if (soldInParts > singleSell) failures.add("selling " + amount + " in " + parts.length + " parts pays " + (soldInParts - singleSell) + " cents more | " + c);
                    if (boughtInParts < singleBuy) failures.add("buying " + amount + " in " + parts.length + " parts costs " + (singleBuy - boughtInParts) + " cents less | " + c);
                }
            }
        }
        assertTrue(failures.size() + " splits pay more than the whole trade, e.g.\n" + String.join("\n", failures.subList(0, Math.min(10, failures.size()))),
                failures.isEmpty());
    }

    /** Money is settled in cents (the test currency's precision): compare exact cents, not float sums. */
    private static long cents(double money) { return Math.round(money * 100); }

    private static final long TEN_BILLION_CENTS = 1_000_000_000_000L;

    /** {@code amount} divided in proportion to {@code weights}, the remainder going to the last part. */
    private static int[] parts(int amount, int[] weights) {
        int total = 0;
        for (int w : weights) total += w;
        int[] parts = new int[weights.length];
        int used = 0;
        for (int i = 0; i < weights.length - 1; i++) { parts[i] = amount * weights[i] / total; used += parts[i]; }
        parts[weights.length - 1] = amount - used;
        return parts;
    }

    @Test public void townScarcityIntegratesInClosedForm() {
        // Selling 512 into an empty town market of cap 512, scarcity only: the integral of e^(0.6(0.5 - t/512)).
        PriceCurve curve = new PriceCurve(1, 0, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY, 0.001, 1e9, 0.9, 512, 0.6, 0.5, 2, 0);
        double expected = 512 * Math.exp(0.3) * (1 - Math.exp(-0.6)) / 0.6;
        assertEquals(expected, curve.integral(0, 1, 0, 0, 0, 1, 512), 1e-9);
        assertEquals("a buy back over the same stock costs the same", expected, curve.integral(0, -1, 0, 0, 512, -1, 512), 1e-9);
        // Past max-fill the scarcity term is flat.
        assertEquals(512 * curve.price(0, 0, 2048), curve.integral(0, 1, 0, 0, 1024, 1, 512), 1e-9);
    }

    /** A stack-sized trade at the default depth stays within a quarter of a percent of the flat price. */
    @Test public void smallTradesPriceAlmostFlat() {
        Case c = new Case(10, 0, 0.04f, 0.06f, 128, 0, false, 1e9);
        double flatBuy = 10 * 64 * 1.04, flatSell = 10 * 64 * 0.94;
        double buy = new Market(c).buy(64);
        double sell = new Market(c).sell(64);
        System.out.printf("64 units at 10.00, depth 128, tax 4%%/6%%: buy %.2f (flat %.2f, %+.3f%%), sell %.2f (flat %.2f, %+.3f%%)%n",
                buy, flatBuy, 100 * (buy / flatBuy - 1), sell, flatSell, 100 * (sell / flatSell - 1));
        assertEquals(flatBuy, buy, flatBuy * 0.0026 + 0.01);
        assertEquals(flatSell, sell, flatSell * 0.0026 + 0.01);
    }
}
