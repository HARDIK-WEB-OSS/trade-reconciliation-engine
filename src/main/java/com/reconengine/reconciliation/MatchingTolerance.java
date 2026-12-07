package com.reconengine.reconciliation;

import java.math.BigDecimal;

public record MatchingTolerance(BigDecimal priceAbs, BigDecimal priceBps, long quantityAbs) {
    private static final BigDecimal TEN_THOUSAND = BigDecimal.valueOf(10_000);

    public static final MatchingTolerance EXACT = new MatchingTolerance(BigDecimal.ZERO, BigDecimal.ZERO, 0);

    public MatchingTolerance {
        if (priceAbs == null || priceAbs.signum() < 0) {
            throw new IllegalArgumentException("priceAbs must be >= 0");
        }
        if (priceBps == null || priceBps.signum() < 0) {
            throw new IllegalArgumentException("priceBps must be >= 0");
        }
        if (quantityAbs < 0) {
            throw new IllegalArgumentException("quantityAbs must be >= 0");
        }
    }

    public static MatchingTolerance of(String priceAbs, String priceBps, long quantityAbs) {
        return new MatchingTolerance(new BigDecimal(priceAbs), new BigDecimal(priceBps), quantityAbs);
    }

    public boolean pricesMatch(BigDecimal a, BigDecimal b) {
        BigDecimal diffScaled = a.subtract(b).abs().multiply(TEN_THOUSAND);
        BigDecimal absLegScaled = priceAbs.multiply(TEN_THOUSAND);
        BigDecimal relLegScaled = a.abs().max(b.abs()).multiply(priceBps);
        return diffScaled.compareTo(absLegScaled.max(relLegScaled)) <= 0;
    }

    public boolean quantitiesMatch(long a, long b) {
        return Math.abs(a - b) <= quantityAbs;
    }
}
