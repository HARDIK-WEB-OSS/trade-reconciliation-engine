package com.reconengine.classification;

import com.reconengine.model.Break;
import com.reconengine.model.BreakType;
import com.reconengine.model.Severity;

/**
 * Central place that decides how urgent a given break type is. Kept as its
 * own class (rather than inlined in the reconciliation engines) so both the
 * collections-based and SQL-based engines apply exactly the same severity
 * rules - this is what the identical-output JUnit test in
 * BreakDetectionTest relies on.
 *
 * Severity model (illustrative, see README "Known Limitations"):
 *   CRITICAL - the trade doesn't reconcile at all (missing / unmatched)
 *   HIGH     - economic terms disagree (price / quantity / side)
 *   MEDIUM   - operational/timing disagreement (settlement date / aging)
 */
public final class BreakClassifier {

    public Severity classify(BreakType breakType) {
        return switch (breakType) {
            case MISSING_TRADE, UNMATCHED_TRADE, DUPLICATE_TRADE -> Severity.CRITICAL;
            case PRICE_MISMATCH, QUANTITY_MISMATCH, SIDE_MISMATCH -> Severity.HIGH;
            case SETTLEMENT_DATE_MISMATCH, AGING_BREACH -> Severity.MEDIUM;
            case NONE -> throw new IllegalArgumentException("Cannot classify a NONE break type");
        };
    }

    public Break toBreak(String tradeId, BreakType breakType, String details) {
        return new Break(tradeId, breakType, classify(breakType), details);
    }
}
