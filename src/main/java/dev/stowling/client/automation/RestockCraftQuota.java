package dev.stowling.client.automation;

import dev.stowling.client.automation.RestockWork.Target;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.HashMap;
import java.util.Map;

/** Count only confirmed final products. Keep fractional boxes exact across stack sizes. */
final class RestockCraftQuota {
    private final int perItem, total;
    private final Map<String, Long> made = new HashMap<>();
    private BigInteger units = BigInteger.ONE, left;
    private boolean itemLimit;

    RestockCraftQuota(int perItem, int total) {
        this.perItem = perItem;
        this.total = total;
        reset();
    }

    void reset() {
        made.clear();
        itemLimit = false;
        left = units.multiply(BigInteger.valueOf(total));
    }

    private long remaining(Target t) {
        return (long) perItem * 27 * t.limit() - made.getOrDefault(t.item(), 0L);
    }

    int available(Target t) {
        long count = Math.min(Integer.MAX_VALUE, remaining(t));
        return left.multiply(BigInteger.valueOf(27L * t.limit())).divide(units)
                .min(BigInteger.valueOf(count)).intValueExact();
    }

    void produced(Target t, long count) {
        if (count == 0) return;
        var size = BigInteger.valueOf(27L * t.limit());
        var factor = size.divide(units.gcd(size));
        units = units.multiply(factor);
        left = left.multiply(factor).subtract(units.divide(size).multiply(BigInteger.valueOf(count)));
        made.merge(t.item(), count, Math::addExact);
        itemLimit |= remaining(t) <= 0;
        if (left.signum() < 0 || remaining(t) < 0) throw new IllegalStateException("实际产量超过合成上限");
    }

    boolean full() { return left.signum() == 0; }
    boolean reachedLimit() { return full() || itemLimit; }

    String progress() {
        var used = BigDecimal.valueOf(total).subtract(new BigDecimal(left).divide(new BigDecimal(units), 2, RoundingMode.UP));
        return "本轮合成 " + used.stripTrailingZeros().toPlainString() + " / " + total + " 盒";
    }
}
