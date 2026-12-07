package com.reconengine.reconciliation;

import com.reconengine.classification.BreakClassifier;
import com.reconengine.model.Break;
import com.reconengine.model.Trade;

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
    private final MatchingTolerance tolerance;

    public ReconciliationEngineCollections() {
        this(MatchingTolerance.EXACT);
    }

    public ReconciliationEngineCollections(MatchingTolerance tolerance) {
        this.tolerance = Objects.requireNonNull(tolerance);
    }

    public List<Break> reconcile(List<Trade> executedTrades, List<Trade> settledTrades) {
        Map<String, Trade> executedById = toMap(executedTrades);
        Map<String, Trade> settledById = toMap(settledTrades);

        // full outer join key set: every tradeId seen on either side
        Set<String> allTradeIds = new TreeSet<>();
        allTradeIds.addAll(executedById.keySet());
        allTradeIds.addAll(settledById.keySet());

        List<Break> breaks = new ArrayList<>();
        breaks.addAll(duplicates(executedTrades, true));
        breaks.addAll(duplicates(settledTrades, false));

        for (String tradeId : allTradeIds) {
            Trade executed = executedById.get(tradeId);
            Trade settled = settledById.get(tradeId);

            if (executed != null && settled == null) {
                breaks.add(classifier.toBreak(tradeId, MISSING_TRADE, BreakDetails.MISSING));
                continue;
            }
            if (executed == null && settled != null) {
                breaks.add(classifier.toBreak(tradeId, UNMATCHED_TRADE, BreakDetails.UNMATCHED));
                continue;
            }

            // both present -> compare field by field
            breaks.addAll(compareFields(tradeId, executed, settled));
        }

        return breaks;
    }

    private List<Break> compareFields(String tradeId, Trade executed, Trade settled) {
        List<Break> breaks = new ArrayList<>();

        if (!tolerance.pricesMatch(executed.price(), settled.price())) {
            breaks.add(classifier.toBreak(tradeId, PRICE_MISMATCH,
                    BreakDetails.priceMismatch(executed.price(), settled.price())));
        }
        if (!tolerance.quantitiesMatch(executed.quantity(), settled.quantity())) {
            breaks.add(classifier.toBreak(tradeId, QUANTITY_MISMATCH,
                    BreakDetails.quantityMismatch(executed.quantity(), settled.quantity())));
        }
        if (!executed.settlementDate().equals(settled.settlementDate())) {
            breaks.add(classifier.toBreak(tradeId, SETTLEMENT_DATE_MISMATCH,
                    BreakDetails.settlementDateMismatch(executed.settlementDate(), settled.settlementDate())));
        }
        if (executed.side() != settled.side()) {
            breaks.add(classifier.toBreak(tradeId, SIDE_MISMATCH,
                    BreakDetails.sideMismatch(executed.side(), settled.side())));
        }

        return breaks;
    }

    private List<Break> duplicates(List<Trade> trades, boolean executedSide) {
        Map<String, Integer> counts = new HashMap<>(trades.size() * 2);
        for (Trade t : trades) {
            counts.merge(t.tradeId(), 1, Integer::sum);
        }
        List<Break> out = new ArrayList<>();
        counts.forEach((id, n) -> {
            if (n > 1) {
                out.add(classifier.toBreak(id, DUPLICATE_TRADE, BreakDetails.duplicate(executedSide, n)));
            }
        });
        out.sort(Comparator.comparing(Break::tradeId));
        return out;
    }

    private Map<String, Trade> toMap(List<Trade> trades) {
        return trades.stream().collect(Collectors.toMap(
                Trade::tradeId,
                t -> t,
                (a, b) -> a, // keep first on duplicate tradeId; real feeds shouldn't have dupes
                LinkedHashMap::new));
    }
}
