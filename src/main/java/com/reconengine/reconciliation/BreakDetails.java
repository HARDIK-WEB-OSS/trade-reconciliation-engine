package com.reconengine.reconciliation;

import java.math.BigDecimal;
import java.time.LocalDate;

final class BreakDetails {
    static final String MISSING = "Trade present in executed blotter but absent from settlement file";
    static final String UNMATCHED = "Trade present in settlement file with no matching executed record";

    private BreakDetails() {
    }

    static String price(BigDecimal p) {
        BigDecimal stripped = p.stripTrailingZeros();
        return (stripped.scale() < 2 ? stripped.setScale(2) : stripped).toPlainString();
    }

    static String priceMismatch(BigDecimal executed, BigDecimal settled) {
        return "Executed price=%s vs settled price=%s".formatted(price(executed), price(settled));
    }

    static String quantityMismatch(long executed, long settled) {
        return "Executed qty=%d vs settled qty=%d".formatted(executed, settled);
    }

    static String settlementDateMismatch(LocalDate executed, LocalDate settled) {
        return "Executed settlementDate=%s vs settled settlementDate=%s".formatted(executed, settled);
    }

    static String duplicate(boolean executedSide, long count) {
        return "Trade appears %d times in %s".formatted(count,
                executedSide ? "executed blotter" : "settlement file");
    }

    static String sideMismatch(Object executed, Object settled) {
        return "Executed side=%s vs settled side=%s".formatted(executed, settled);
    }
}
