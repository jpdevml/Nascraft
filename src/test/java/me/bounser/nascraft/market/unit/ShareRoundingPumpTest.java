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

import java.util.Random;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

/**
 * Share money rounds against the player, as goods money does: no closed cycle of share buys and sells (the player
 * ends holding what they started with) may end with more money than it started with, however the trades are split.
 * The pump this guards against: buy B shares in one trade and sell them back one at a time, each single-share sale
 * rounding up by up to half a cent (+27.00 per 100 cycles at price 0.0965, B=260, fee 1.5%).
 */
public class ShareRoundingPumpTest {

    private MockedStatic<Config> configStatic;
    private Item item;
    private Price current;
    private double fee = 0.015;

    @Before public void setUp() {
        Config config = mock(Config.class, withSettings().stubOnly());
        when(config.getNoiseMultiplier()).thenReturn(1f);
        when(config.getElasticityMultiplier()).thenReturn(1f);
        when(config.getMarketMaxSwing()).thenReturn(0.9);
        when(config.getSharesEnabled()).thenReturn(true);
        when(config.getSharesFee()).thenAnswer(i -> fee);
        configStatic = mockStatic(Config.class);
        configStatic.when(Config::getInstance).thenReturn(config);
        Currency currency = mock(Currency.class, withSettings().stubOnly());
        when(currency.getDecimalPrecission()).thenReturn(2);
        when(currency.getTopLimit()).thenReturn(9999999.0);
        when(currency.getLowLimit()).thenReturn(0.005);
        item = mock(Item.class, withSettings().stubOnly());
        when(item.getCurrency()).thenReturn(currency);
        when(item.getPhysicalStock()).thenReturn(200_000);
        when(item.isParent()).thenReturn(true);
        when(item.getPrice()).thenAnswer(inv -> current);
        Port port = mock(Port.class, withSettings().stubOnly());
        when(port.isTownMarket()).thenReturn(false);
        when(item.getPort()).thenReturn(port);
    }

    @After public void tearDown() { configStatic.close(); }

    private Price market(double initial, double depth, double factor) {
        GoodSettings s = new GoodSettings((float) initial, 0, 0, 0, 0, 1f, 1f, -1, -1, false, 1000, 64, false).market(0, 0.02, depth);
        Price p = new Price(item, s);
        p.setMarketStateAndStock(factor, 0, 0, 0, 0);
        current = p;
        return p;
    }

    private static long cents(double money) { return Math.round(money * 100); }

    /** Portfolio.buy: quote, then impact(units). */
    private long buy(long units) { long c = cents(Portfolio.quote(item, units, true)); current.impact(units); return c; }

    /** Portfolio.sell: quote, then impact(-units); a sale worth nothing is refused. */
    private long sell(long units) {
        long c = cents(Portfolio.quote(item, units, false));
        if (c <= 0) return -1;
        current.impact(-units);
        return c;
    }

    /** Buy B in one trade, sell them back one at a time; cents gained over {@code cycles} cycles. */
    private long bulkBuySingleSell(int batch, int cycles) {
        long cash = 0;
        for (int k = 0; k < cycles; k++) {
            cash -= buy(batch);
            for (int i = 0; i < batch; i++) {
                long got = sell(1);
                if (got < 0) { cash += sellRest(batch - i); break; }
                cash += got;
            }
        }
        return cash;
    }

    /** Whatever is left once single shares are worth nothing: sold in one trade (refusals keep it, at a loss). */
    private long sellRest(long left) { long got = sell(left); return Math.max(got, 0); }

    @Test public void reviewerPumpIsClosed() {
        StringBuilder made = new StringBuilder();
        market(0.0965, 128, 0);
        check(made, "fee 1.5%, price 0.0965, B=260, 100 cycles", bulkBuySingleSell(260, 100));
        market(0.2, 128, Math.log(0.0965 / 0.2)); // default bamboo after its factor fell to -0.73
        check(made, "fee 1.5%, bamboo at factor -0.73, B=260, 100 cycles", bulkBuySingleSell(260, 100));
        market(0.015, 128, 0);
        check(made, "fee 1.5%, price 0.015, B=2000, 1 cycle", bulkBuySingleSell(2000, 1));

        fee = 0;
        for (double initial : new double[]{0.5, 2, 10, 123.457}) {
            market(initial, 128, 0);
            long cash = 0;
            for (int cycle = 0; cycle < 50; cycle++) {
                cash -= buy(100);
                cash += greedySell(100);
            }
            check(made, "fee 0, price " + initial + ", 50 greedy cycles of 100", cash);
        }
        assertEquals("", made.toString());
    }

    private static void check(StringBuilder made, String scenario, long cents) {
        System.out.println(scenario + ": " + cents + " cents");
        if (cents > 0) made.append(scenario).append(" made ").append(cents).append(" cents; ");
    }

    /** Sells {@code left} shares in the chunk size (1..20) that rounds up the most each time. */
    private long greedySell(long left) {
        long cash = 0;
        while (left > 0) {
            long best = 1; double bestGain = Double.NEGATIVE_INFINITY;
            for (long m = 1; m <= Math.min(20, left); m++) {
                double exact = current.shareCost(m, false) * (1 - fee);
                double gain = (Portfolio.quote(item, m, false) - exact) / m;
                if (gain > bestGain) { bestGain = gain; best = m; }
            }
            long got = sell(best);
            if (got < 0) return cash + sellRest(left);
            cash += got;
            left -= best;
        }
        return cash;
    }

    /** Splits {@code total} into random chunks: all at once, one at a time, or random sizes. */
    private static long chunk(Random r, int mode, long left) {
        return switch (mode) {
            case 0 -> left;
            case 1 -> 1;
            default -> 1 + (long) (r.nextDouble() * r.nextDouble() * left);
        };
    }

    /**
     * Randomized search: random price (log-uniform 0.01..1000), fee 0 or 1.5%, depth, starting factor (up to the max
     * swing, so the clamps are hit too) and a batch of 1..2000 shares bought in some split and sold back in some
     * split, interleaved with partial re-buys. Every cycle ends holding nothing and must not have made money.
     * Set -Dnascraft.shareSearchFull=true for the full search.
     */
    @Test public void noClosedShareCycleMakesMoney() {
        Random r = new Random(20261214);
        double[] depths = {0, 1, 8, 32, 128, 1024};
        int cycles = 0, trades = 0, worthless = 0;
        long worst = Long.MIN_VALUE; String worstCase = "";
        // The full search (12,000 runs, about 4 million trades, plus the grid in 0.001 steps) takes a few minutes; the
        // default keeps the suite quick.
        boolean full = Boolean.getBoolean("nascraft.shareSearchFull");
        int runs = full ? 12_000 : 2_000;
        for (int run = 0; run < runs; run++) {
            fee = r.nextBoolean() ? 0 : 0.015;
            double initial = Math.round(Math.exp(Math.log(0.01) + r.nextDouble() * Math.log(1000 / 0.01)) * 10000) / 10000.0;
            if (initial < 0.01) initial = 0.01;
            double depth = depths[r.nextInt(depths.length)];
            double factor = r.nextInt(4) == 0 ? (r.nextBoolean() ? 0.9 : -0.9) : (r.nextDouble() * 1.8 - 0.9);
            int batch = 1 + (r.nextInt(3) == 0 ? r.nextInt(2000) : (int) Math.exp(r.nextDouble() * Math.log(2000)));
            int buyMode = r.nextInt(3), sellMode = r.nextInt(4);
            market(initial, depth, factor);

            long cash = 0, held = 0, toBuy = batch;
            boolean abandoned = false;
            while (toBuy > 0) { long n = Math.min(toBuy, chunk(r, buyMode, toBuy)); cash -= buy(n); held += n; toBuy -= n; trades++; }
            int rebuys = r.nextInt(3);
            while (held > 0) {
                if (sellMode == 3) { long got = greedySell(held); cash += got; held = 0; trades++; break; }
                long n = Math.min(held, chunk(r, sellMode, held));
                long got = sell(n);
                if (got < 0) {
                    got = sell(held); // single shares round to nothing: sell the rest at once
                    if (got < 0) { abandoned = true; worthless++; break; } // held shares are still worth >= 0: counts as a loss
                    cash += got; held = 0; trades++; break;
                }
                cash += got; held -= n; trades++;
                if (rebuys > 0 && held > 0 && r.nextInt(4) == 0) { rebuys--; long b = 1 + r.nextInt((int) Math.min(held, 2000 - held) + 1); if (held + b <= 2000) { cash -= buy(b); held += b; trades++; } }
            }
            cycles++;
            String desc = "fee=" + fee + " price=" + initial + " depth=" + depth + " factor=" + factor + " batch=" + batch
                    + " buyMode=" + buyMode + " sellMode=" + sellMode + (abandoned ? " (abandoned worthless)" : "");
            if (cash > worst) { worst = cash; worstCase = desc; }
            assertTrue("closed share cycle made " + cash + " cents: " + desc, cash <= 0);
        }

        // The reviewer's grid: prices 0.01..1.0 in 0.001 steps (0.007 by default) x B, bulk buy then single sells, both fees.
        int grid = 0;
        for (double f : new double[]{0, 0.015}) {
            fee = f;
            for (int i = 10; i <= 1000; i += full ? 1 : 7) {
                for (int b : new int[]{1, 10, 50, 100, 260, 500, 2000}) {
                    market(i / 1000.0, 128, 0);
                    long cash = bulkBuySingleSell(b, 1);
                    assertTrue("grid price " + i / 1000.0 + " B=" + b + " fee=" + f + " made " + cash, cash <= 0);
                    grid++;
                }
            }
        }
        System.out.println("share cycle search: " + cycles + " random cycles (" + trades + " trades, " + worthless
                + " left worthless), best " + worst + " cents (" + worstCase + "); grid " + grid + " bulk-buy/single-sell cycles, none profitable");
    }
}
