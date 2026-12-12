package me.bounser.nascraft.market.unit;

/**
 * A managed good's price as a function of its market state, and the exact money a trade moves through it.
 * <p>
 * price(stock, factor, physical) = clamp(initial * e^(-ke * clamp(stock, stockMin, stockMax)) * e^clamp(factor, +-maxSwing)
 * * local(physical), low, top), where local is the town-market scarcity term (1 elsewhere). Price.changeStock and
 * Price.impact clamp the stored stock and factor the same way, so a trade leaves the state its price assumed. A trade of {@code units} moves the three state
 * variables linearly in t from 0 to units, so between breakpoints (a clamp engaging) the price is a single
 * exponential in t and integrates in closed form.
 * <p>
 * Pricing a trade as this integral is what keeps trading conservative: a trade and its reverse walk the same path
 * at the same prices, so a round trip returns at most what it cost; and a trade split in parts walks the same
 * path as the whole, so splitting changes nothing but rounding.
 */
record PriceCurve(double initial, double ke, double stockMin, double stockMax, double low, double top, double maxSwing,
                  int cap, double weight, double pivot, double maxFill, double discount) {

    private boolean scarcity() { return cap > 0 && weight > 0; }

    private double topFill() { return maxFill > 0 ? maxFill : 2; }

    private double unclamped(double stock, double factor, double physical) {
        double local = Price.scarcityMultiplier(physical, cap, weight, pivot, maxFill) * (1 - discount);
        return initial * Math.exp(-ke * Math.max(stockMin, Math.min(stockMax, stock))) * Math.exp(Math.max(-maxSwing, Math.min(maxSwing, factor))) * local;
    }

    double price(double stock, double factor, double physical) {
        return Math.max(low, Math.min(top, unclamped(stock, factor, physical)));
    }

    /** The integral of the price over t in [0, units], the state moving by (dStock, dFactor, dPhysical) per unit. */
    double integral(double stock, double dStock, double factor, double dFactor, double physical, double dPhysical, double units) {
        if (units <= 0) return 0;
        double[] cuts = new double[8];
        int n = 0;
        cuts[n++] = 0;
        cuts[n++] = units;
        if (dStock != 0) {
            cuts[n++] = (stockMin - stock) / dStock;
            cuts[n++] = (stockMax - stock) / dStock;
        }
        if (dFactor != 0) {
            cuts[n++] = (maxSwing - factor) / dFactor;
            cuts[n++] = (-maxSwing - factor) / dFactor;
        }
        if (scarcity() && dPhysical != 0) {
            cuts[n++] = -physical / dPhysical;
            cuts[n++] = (topFill() * cap - physical) / dPhysical;
        }
        java.util.Arrays.sort(cuts, 0, n);

        double total = 0;
        for (int i = 0; i + 1 < n; i++) {
            double a = Math.max(0, cuts[i]), b = Math.min(units, cuts[i + 1]);
            if (!(b > a)) continue; // also skips a NaN cut
            double mid = (a + b) / 2;
            // Inside the segment no clamp starts or stops engaging, so the rate is constant.
            double rate = 0;
            double stockAtMid = stock + dStock * mid;
            if (stockAtMid > stockMin && stockAtMid < stockMax) rate -= ke * dStock;
            if (Math.abs(factor + dFactor * mid) < maxSwing) rate += dFactor;
            if (scarcity()) {
                double fill = (physical + dPhysical * mid) / cap;
                if (fill > 0 && fill < topFill()) rate -= weight * dPhysical / cap;
            }
            double start = unclamped(stock + dStock * a, factor + dFactor * a, physical + dPhysical * a);
            total += clampedExponential(start, rate, b - a);
        }
        return total;
    }

    /** The integral of clamp(start * e^(rate * u), low, top) over u in [0, length]. */
    private double clampedExponential(double start, double rate, double length) {
        if (rate == 0) return Math.max(low, Math.min(top, start)) * length;
        double[] cuts = {0, length, Math.log(low / start) / rate, Math.log(top / start) / rate};
        java.util.Arrays.sort(cuts);
        double total = 0;
        for (int i = 0; i + 1 < cuts.length; i++) {
            double a = Math.max(0, cuts[i]), b = Math.min(length, cuts[i + 1]);
            if (!(b > a)) continue; // also skips a NaN cut
            double mid = start * Math.exp(rate * (a + b) / 2);
            if (mid <= low) total += low * (b - a);
            else if (mid >= top) total += top * (b - a);
            else total += start * Math.exp(rate * a) * Math.expm1(rate * (b - a)) / rate;
        }
        return total;
    }
}
