package com.reconengine.model;

/**
 * A single detected mismatch between the executed and settled versions of a
 * trade. One Trade can, in principle, produce multiple Break rows (e.g. a
 * trade could have both a price mismatch and a quantity mismatch) - the
 * reconciliation engines emit one Break per distinct field-level or
 * structural discrepancy.
 */
public record Break(
        String tradeId,
        BreakType breakType,
        Severity severity,
        String details
) {
    public Break {
        if (tradeId == null || tradeId.isBlank()) {
            throw new IllegalArgumentException("tradeId must not be blank");
        }
        if (breakType == null || breakType == BreakType.NONE) {
            throw new IllegalArgumentException("breakType must be a concrete break type");
        }
        if (severity == null) {
            throw new IllegalArgumentException("severity must not be null");
        }
    }

    /** CSV header row matching the field order used by {@link #toCsvRow()}. */
    public static String[] csvHeader() {
        return new String[]{"tradeId", "breakType", "severity", "details"};
    }

    public String[] toCsvRow() {
        return new String[]{tradeId, breakType.name(), severity.name(), details};
    }
}
