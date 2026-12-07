package com.reconengine.reconciliation;

import com.reconengine.classification.BreakClassifier;
import com.reconengine.model.Break;
import com.reconengine.model.BreakType;
import com.reconengine.model.Side;
import com.reconengine.model.Trade;

import java.math.BigDecimal;
import java.math.MathContext;
import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;

public final class AggregateMatcher {
    private static final int SEARCH_BUDGET = 20_000;

    private static final int MAX_PARTS = 8;

    private static final BigDecimal MAX_PRICE_DISPERSION = new BigDecimal("0.05");

    public enum Kind { MANY_TO_ONE, ONE_TO_MANY, PARTIAL }

    public record MatchGroup(Kind kind, List<String> executedIds, List<String> settledIds) {
    }

    public record Result(List<Break> breaks, List<MatchGroup> groups) {
    }

    private record Bucket(String clientId, String securityId, Side side, LocalDate settlementDate) {
        static Bucket of(Trade t) {
            return new Bucket(t.clientId(), t.securityId(), t.side(), t.settlementDate());
        }
    }

    private final MatchingTolerance tolerance;
    private final BreakClassifier classifier = new BreakClassifier();

    public AggregateMatcher(MatchingTolerance tolerance) {
        this.tolerance = Objects.requireNonNull(tolerance);
    }

    public Result resolve(List<Break> primaryBreaks, List<Trade> executed, List<Trade> settled) {
        Set<String> missingIds = idsOf(primaryBreaks, BreakType.MISSING_TRADE);
        Set<String> unmatchedIds = idsOf(primaryBreaks, BreakType.UNMATCHED_TRADE);

        Map<Bucket, List<Trade>> execByBucket = bucket(executed, missingIds);
        Map<Bucket, List<Trade>> settByBucket = bucket(settled, unmatchedIds);

        Set<String> consumed = new HashSet<>();
        List<Break> extraBreaks = new ArrayList<>();
        List<MatchGroup> groups = new ArrayList<>();

        List<Bucket> buckets = new ArrayList<>(execByBucket.keySet());
        buckets.retainAll(settByBucket.keySet());
        buckets.sort(Comparator.comparing(Bucket::toString));

        for (Bucket b : buckets) {
            List<Trade> execs = new ArrayList<>(execByBucket.get(b));
            List<Trade> setts = new ArrayList<>(settByBucket.get(b));

            matchOneAgainstMany(setts, execs, Kind.MANY_TO_ONE, groups, consumed);
            matchOneAgainstMany(execs, setts, Kind.ONE_TO_MANY, groups, consumed);
            collapsePartial(execs, setts, groups, extraBreaks, consumed);
        }

        List<Break> out = new ArrayList<>();
        for (Break br : primaryBreaks) {
            boolean structural = br.breakType() == BreakType.MISSING_TRADE
                    || br.breakType() == BreakType.UNMATCHED_TRADE;
            if (structural && consumed.contains(sideKey(br))) {
                continue;
            }
            out.add(br);
        }
        out.addAll(extraBreaks);
        out.sort(Comparator.comparing(Break::tradeId).thenComparing(Break::breakType));
        return new Result(out, groups);
    }

    private void matchOneAgainstMany(List<Trade> singles, List<Trade> pool, Kind kind,
                                     List<MatchGroup> groups, Set<String> consumed) {
        Iterator<Trade> it = singles.iterator();
        while (it.hasNext() && pool.size() >= 2) {
            Trade single = it.next();
            List<Trade> subset = findSubset(single, pool);
            if (subset == null) {
                continue;
            }
            it.remove();
            pool.removeAll(subset);
            List<String> subsetIds = subset.stream().map(Trade::tradeId).sorted().toList();
            if (kind == Kind.MANY_TO_ONE) {
                groups.add(new MatchGroup(kind, subsetIds, List.of(single.tradeId())));
                consumed.add(settledKey(single.tradeId()));
                subsetIds.forEach(id -> consumed.add(executedKey(id)));
            } else {
                groups.add(new MatchGroup(kind, List.of(single.tradeId()), subsetIds));
                consumed.add(executedKey(single.tradeId()));
                subsetIds.forEach(id -> consumed.add(settledKey(id)));
            }
        }
    }

    private void collapsePartial(List<Trade> execs, List<Trade> setts, List<MatchGroup> groups,
                                 List<Break> extraBreaks, Set<String> consumed) {
        collapsePartialFrom(execs, setts, true, groups, extraBreaks, consumed);
        collapsePartialFrom(setts, execs, false, groups, extraBreaks, consumed);
    }

    private void collapsePartialFrom(List<Trade> singles, List<Trade> others, boolean singleIsExecuted,
                                     List<MatchGroup> groups, List<Break> extraBreaks, Set<String> consumed) {
        Iterator<Trade> it = singles.iterator();
        while (it.hasNext()) {
            Trade single = it.next();
            List<Trade> parts = others.stream()
                    .filter(o -> tolerance.pricesMatch(single.price(), o.price()))
                    .toList();
            if (parts.size() < 2) {
                continue;
            }
            long partsQty = totalQty(parts);
            if (tolerance.quantitiesMatch(single.quantity(), partsQty)) {
                continue;
            }

            List<String> partIds = parts.stream().map(Trade::tradeId).sorted().toList();
            List<String> execIds = singleIsExecuted ? List.of(single.tradeId()) : partIds;
            List<String> settIds = singleIsExecuted ? partIds : List.of(single.tradeId());
            long execQty = singleIsExecuted ? single.quantity() : partsQty;
            long settQty = singleIsExecuted ? partsQty : single.quantity();
            String details = "Partial settlement: executed qty=%d %s vs settled qty=%d %s"
                    .formatted(execQty, execIds, settQty, settIds);

            extraBreaks.add(classifier.toBreak(single.tradeId(), BreakType.QUANTITY_MISMATCH, details));
            groups.add(new MatchGroup(Kind.PARTIAL, execIds, settIds));
            execIds.forEach(id -> consumed.add(executedKey(id)));
            settIds.forEach(id -> consumed.add(settledKey(id)));
            it.remove();
            others.removeAll(parts);
        }
    }

    private List<Trade> findSubset(Trade target, List<Trade> pool) {
        long lo = target.quantity() - tolerance.quantityAbs();
        long hi = target.quantity() + tolerance.quantityAbs();

        BigDecimal band = target.price().abs().multiply(MAX_PRICE_DISPERSION);
        BigDecimal pxLo = target.price().subtract(band);
        BigDecimal pxHi = target.price().add(band);

        List<Trade> candidates = pool.stream()
                .filter(t -> t.quantity() <= hi)
                .filter(t -> t.price().compareTo(pxLo) >= 0 && t.price().compareTo(pxHi) <= 0)
                .sorted(Comparator.comparingLong(Trade::quantity).reversed().thenComparing(Trade::tradeId))
                .collect(Collectors.toCollection(ArrayList::new));
        if (candidates.size() < 2) {
            return null;
        }
        long[] suffix = new long[candidates.size() + 1];
        for (int i = candidates.size() - 1; i >= 0; i--) {
            suffix[i] = suffix[i + 1] + candidates.get(i).quantity();
        }
        int[] budget = {SEARCH_BUDGET};
        Deque<Trade> chosen = new ArrayDeque<>();
        return dfs(candidates, suffix, 0, 0L, lo, hi, target.price(), chosen, budget);
    }

    private List<Trade> dfs(List<Trade> c, long[] suffix, int i, long sum, long lo, long hi,
                            BigDecimal targetPrice, Deque<Trade> chosen, int[] budget) {
        if (--budget[0] < 0) {
            return null;
        }
        if (chosen.size() >= 2 && sum >= lo && sum <= hi) {
            List<Trade> subset = new ArrayList<>(chosen);
            if (tolerance.pricesMatch(vwap(subset), targetPrice)) {
                return subset;
            }
        }
        if (i == c.size() || chosen.size() == MAX_PARTS || sum + suffix[i] < lo) {
            return null;
        }
        for (int j = i; j < c.size(); j++) {
            long q = c.get(j).quantity();
            if (sum + q > hi) {
                continue;
            }
            chosen.addLast(c.get(j));
            List<Trade> found = dfs(c, suffix, j + 1, sum + q, lo, hi, targetPrice, chosen, budget);
            chosen.removeLast();
            if (found != null) {
                return found;
            }
            if (budget[0] < 0) {
                return null;
            }
        }
        return null;
    }

    static BigDecimal vwap(List<Trade> trades) {
        BigDecimal notional = BigDecimal.ZERO;
        long qty = 0;
        for (Trade t : trades) {
            notional = notional.add(t.price().multiply(BigDecimal.valueOf(t.quantity())));
            qty += t.quantity();
        }
        return notional.divide(BigDecimal.valueOf(qty), MathContext.DECIMAL128);
    }

    private static long totalQty(List<Trade> trades) {
        return trades.stream().mapToLong(Trade::quantity).sum();
    }

    private static Set<String> idsOf(List<Break> breaks, BreakType type) {
        return breaks.stream().filter(b -> b.breakType() == type).map(Break::tradeId).collect(Collectors.toSet());
    }

    private static Map<Bucket, List<Trade>> bucket(List<Trade> trades, Set<String> ids) {
        Map<Bucket, List<Trade>> out = new HashMap<>();
        Set<String> seen = new HashSet<>();
        for (Trade t : trades) {
            if (ids.contains(t.tradeId()) && seen.add(t.tradeId())) {
                out.computeIfAbsent(Bucket.of(t), k -> new ArrayList<>()).add(t);
            }
        }
        out.values().forEach(l -> l.sort(Comparator.comparing(Trade::tradeId)));
        return out;
    }

    private static String executedKey(String id) {
        return "E:" + id;
    }

    private static String settledKey(String id) {
        return "S:" + id;
    }

    private static String sideKey(Break b) {
        return b.breakType() == BreakType.MISSING_TRADE ? executedKey(b.tradeId()) : settledKey(b.tradeId());
    }
}
