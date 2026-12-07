package com.reconengine.sla;

import com.reconengine.classification.BreakClassifier;
import com.reconengine.model.Break;
import com.reconengine.model.BreakType;
import com.reconengine.model.SettlementStatus;
import com.reconengine.model.Trade;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * Flags trades that are still sitting in PENDING status past their expected
 * settlement window. Indian equity cash-market trades settle T+1, so a
 * PENDING trade becomes an SLA breach once more than
 * {@code settlementConventionDays} *business* days have elapsed since its
 * settlement date.
 *
 * This is intentionally a distinct pass from the two reconciliation
 * engines: aging is a function of "today", not a comparison between two
 * static files, so it doesn't belong in the executed-vs-settled diff logic.
 */
public final class SlaAgingChecker {

    private final BreakClassifier classifier = new BreakClassifier();
    private final int settlementConventionDays;

    public SlaAgingChecker(int settlementConventionDays) {
        this.settlementConventionDays = settlementConventionDays;
    }

    /**
     * @param settledTrades the back-office view of trades (this is where PENDING lives)
     * @param asOf          the "today" to measure aging against - passed in explicitly
     *                      rather than calling LocalDate.now() internally, so this class
     *                      stays deterministic and unit-testable
     */
    public List<Break> findAgingBreaches(List<Trade> settledTrades, LocalDate asOf) {
        List<Break> breaches = new ArrayList<>();

        for (Trade trade : settledTrades) {
            if (trade.settlementStatus() != SettlementStatus.PENDING) {
                continue;
            }

            long businessDaysElapsed = businessDaysBetween(trade.settlementDate(), asOf);
            if (businessDaysElapsed > settlementConventionDays) {
                breaches.add(classifier.toBreak(trade.tradeId(), BreakType.AGING_BREACH,
                        "Trade still PENDING %d business day(s) after settlementDate=%s (T+%d SLA)"
                                .formatted(businessDaysElapsed, trade.settlementDate(), settlementConventionDays)));
            }
        }
        return breaches;
    }

    /**
     * Counts business days strictly between two dates (exclusive of start,
     * inclusive of end), skipping Saturdays and Sundays. Uses java.time
     * exclusively per the T+1 convention requirement.
     */
    private long businessDaysBetween(LocalDate start, LocalDate end) {
        if (!end.isAfter(start)) {
            return 0;
        }
        long count = 0;
        LocalDate cursor = start;
        while (cursor.isBefore(end)) {
            cursor = cursor.plusDays(1);
            if (cursor.getDayOfWeek() != DayOfWeek.SATURDAY && cursor.getDayOfWeek() != DayOfWeek.SUNDAY) {
                count++;
            }
        }
        return count;
    }
}
