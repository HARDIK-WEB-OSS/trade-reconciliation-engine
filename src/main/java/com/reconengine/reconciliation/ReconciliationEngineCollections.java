package com.reconengine.reconciliation;

import com.reconengine.classification.BreakClassifier;
import com.reconengine.model.Break;
import com.reconengine.model.Trade;

import java.math.BigDecimal;
import java.util.*;
import java.util.stream.Collectors;

import static com.reconengine.model.BreakType.*;

/**
 * Reconciliation using plain Java collections: both trade lists are loaded
 * into {@code Map<String, Trade>} keyed by tradeId, then a manual outer
 * join walks every key present on either side, comparing field by field.
 *
 * This is the "read it and understand it in 30 seconds" implementation -
 * useful as a reference for {@link ReconciliationEngineSQL}, which must
 * produce byte-for-byte identical Break output (see BreakDetectionTest).
 */
public final class ReconciliationEngineCollections {

    private final BreakClassifier classifier = new BreakClassifier();

    public List<Break> reconcile(List<Trade> executedTrades, List<Trade> settledTrades) {
        Map<String, Trade> executedById = toMap(executedTrades);
        Map<String, Trade> settledById = toMap(settledTrades);

        // full outer join key set: every tradeId seen on either side
        Set<String> allTradeIds = new TreeSet<>();
        allTradeIds.addAll(executedById.keySet());
        allTradeIds.addAll(settledById.keySet());

        List<Break> breaks = new ArrayList<>();

        for (String tradeId : allTradeIds) {
            Trade executed = executedById.get(tradeId);
            Trade settled = settledById.get(tradeId);

            if (executed != null && settled == null) {
                breaks.add(classifier.toBreak(tradeId, MISSING_TRADE,
                        "Trade present in executed blotter but absent from settlement file"));
                continue;
            }
            if (executed == null && settled != null) {
                breaks.add(classifier.toBreak(tradeId, UNMATCHED_TRADE,
                        "Trade present in settlement file with no matching executed record"));
                continue;
            }

            // both present -> compare field by field
            breaks.addAll(compareFields(tradeId, executed, settled));
        }

        return breaks;
    }

    private List<Break> compareFields(String tradeId, Trade executed, Trade settled) {
        List<Break> breaks = new ArrayList<>();

        if (priceDiffers(executed.price(), settled.price())) {
            breaks.add(classifier.toBreak(tradeId, PRICE_MISMATCH,
                    "Executed price=%s vs settled price=%s".formatted(executed.price(), settled.price())));
        }
        if (executed.quantity() != settled.quantity()) {
            breaks.add(classifier.toBreak(tradeId, QUANTITY_MISMATCH,
                    "Executed qty=%d vs settled qty=%d".formatted(executed.quantity(), settled.quantity())));
        }
        if (!executed.settlementDate().equals(settled.settlementDate())) {
            breaks.add(classifier.toBreak(tradeId, SETTLEMENT_DATE_MISMATCH,
                    "Executed settlementDate=%s vs settled settlementDate=%s"
                            .formatted(executed.settlementDate(), settled.settlementDate())));
        }
        if (executed.side() != settled.side()) {
            breaks.add(classifier.toBreak(tradeId, SIDE_MISMATCH,
                    "Executed side=%s vs settled side=%s".formatted(executed.side(), settled.side())));
        }

        return breaks;
    }

    private boolean priceDiffers(BigDecimal a, BigDecimal b) {
        // compareTo (not equals!) so scale differences like 100.50 vs 100.5000 don't false-positive
        return a.compareTo(b) != 0;
    }

    private Map<String, Trade> toMap(List<Trade> trades) {
        return trades.stream().collect(Collectors.toMap(
                Trade::tradeId,
                t -> t,
                (a, b) -> a, // keep first on duplicate tradeId; real feeds shouldn't have dupes
                LinkedHashMap::new));
    }
}
