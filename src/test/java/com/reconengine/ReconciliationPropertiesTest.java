package com.reconengine;

import com.reconengine.config.EngineConfig;
import com.reconengine.datagen.GeneratedDataSet;
import com.reconengine.datagen.TradeGenerator;
import com.reconengine.evaluation.DetectionScore;
import com.reconengine.model.*;
import com.reconengine.reconciliation.*;
import net.jqwik.api.*;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.constraints.LongRange;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class ReconciliationPropertiesTest {
    private static final LocalDate BASE_DATE = LocalDate.of(2026, 6, 1);

    enum Mutation { SAME, PRICE, QUANTITY, DATE, SIDE, DROP, MULTI, DUPLICATE }

    record Scenario(List<Trade> executed, List<Trade> settled) {
    }

    @Provide
    Arbitrary<BigDecimal> prices() {
        return Combinators.combine(
                Arbitraries.longs().between(1, 1_000_000_000L),
                Arbitraries.integers().between(0, 4)
        ).as((unscaled, scale) -> BigDecimal.valueOf(unscaled, scale))
                .filter(p -> p.compareTo(new BigDecimal("100000")) <= 0);
    }

    private Arbitrary<Trade> tradesWithId(String id) {
        return Combinators.combine(
                Arbitraries.of("C1", "C2", "C3"),
                Arbitraries.of("INFY", "TCS", "WIPRO"),
                Arbitraries.of(Side.class),
                Arbitraries.longs().between(1, 1_000_000),
                prices(),
                Arbitraries.integers().between(0, 20)
        ).as((client, sec, side, qty, px, dayOffset) -> {
            LocalDate td = BASE_DATE.plusDays(dayOffset);
            return new Trade(id, client, sec, side, qty, px, td, td.plusDays(1), SettlementStatus.SETTLED);
        });
    }

    @Provide
    Arbitrary<List<Trade>> tradeLists() {
        return Arbitraries.integers().between(0, 25).flatMap(n -> {
            List<Arbitrary<Trade>> parts = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                parts.add(tradesWithId("T" + i));
            }
            return Combinators.combine(parts).as(l -> l);
        });
    }

    @Provide
    Arbitrary<Scenario> scenarios() {
        return tradeLists().flatMap(executed -> {
            Arbitrary<List<Mutation>> muts = Arbitraries.of(Mutation.class).list().ofSize(executed.size());
            Arbitrary<List<Trade>> extras = Arbitraries.integers().between(0, 3).flatMap(k -> {
                List<Arbitrary<Trade>> parts = new ArrayList<>();
                for (int i = 0; i < k; i++) {
                    parts.add(tradesWithId("X" + i));
                }
                return Combinators.combine(parts).as(l -> l);
            });
            return Combinators.combine(muts, extras, prices()).as((ms, ex, altPrice) -> {
                List<Trade> settled = new ArrayList<>();
                for (int i = 0; i < executed.size(); i++) {
                    Trade t = executed.get(i);
                    switch (ms.get(i)) {
                        case SAME -> settled.add(t);
                        case PRICE -> settled.add(withPrice(t, altPrice));
                        case QUANTITY -> settled.add(withQty(t, t.quantity() + 1 + (i % 7)));
                        case DATE -> settled.add(withSettle(t, t.settlementDate().plusDays(1)));
                        case SIDE -> settled.add(withSide(t, t.side() == Side.BUY ? Side.SELL : Side.BUY));
                        case DROP -> { }
                        case DUPLICATE -> {
                            settled.add(t);
                            settled.add(withPrice(t, altPrice));
                        }
                        case MULTI -> settled.add(withSide(withQty(withPrice(t, altPrice), t.quantity() + 3),
                                t.side() == Side.BUY ? Side.SELL : Side.BUY));
                    }
                }
                settled.addAll(ex);
                return new Scenario(executed, settled);
            });
        });
    }

    @Provide
    Arbitrary<MatchingTolerance> tolerances() {
        return Combinators.combine(
                Arbitraries.of("0", "0.0001", "0.01", "0.05", "1"),
                Arbitraries.of("0", "0.5", "1", "10", "100"),
                Arbitraries.longs().between(0, 5)
        ).as(MatchingTolerance::of);
    }

    @Property(tries = 300)
    void collectionsAndSqlEnginesAlwaysAgree(@ForAll("scenarios") Scenario s,
                                             @ForAll("tolerances") MatchingTolerance tol) {
        List<Break> coll = new ReconciliationEngineCollections(tol).reconcile(s.executed(), s.settled());
        List<Break> sql;
        try (ReconciliationEngineSQL engine = new ReconciliationEngineSQL(tol)) {
            sql = engine.reconcile(s.executed(), s.settled());
        }
        assertEquals(new HashSet<>(coll), new HashSet<>(sql));
        assertEquals(coll.size(), sql.size(), "same multiset size (no duplicates on either side)");
    }

    @Property
    void reconcilingAFileAgainstItselfFindsNothing(@ForAll("tradeLists") List<Trade> trades,
                                                   @ForAll("tolerances") MatchingTolerance tol) {
        assertTrue(new ReconciliationEngineCollections(tol).reconcile(trades, trades).isEmpty());
    }

    @Property
    void swappingSidesSwapsMissingAndUnmatchedOnly(@ForAll("scenarios") Scenario s,
                                                   @ForAll("tolerances") MatchingTolerance tol) {
        ReconciliationEngineCollections engine = new ReconciliationEngineCollections(tol);
        Set<String> forward = keys(engine.reconcile(s.executed(), s.settled()));
        Set<String> backward = keys(engine.reconcile(s.settled(), s.executed())).stream()
                .map(k -> k.replace("MISSING_TRADE", "TMP").replace("UNMATCHED_TRADE", "MISSING_TRADE")
                        .replace("TMP", "UNMATCHED_TRADE"))
                .collect(Collectors.toSet());
        assertEquals(forward, backward);
    }

    @Property
    void widerToleranceNeverAddsBreaks(@ForAll("scenarios") Scenario s,
                                       @ForAll("tolerances") MatchingTolerance narrow,
                                       @ForAll @LongRange(min = 0, max = 5) long extraQty,
                                       @ForAll @IntRange(min = 0, max = 50) int extraBps) {
        MatchingTolerance wide = new MatchingTolerance(
                narrow.priceAbs().add(new BigDecimal("0.01")),
                narrow.priceBps().add(BigDecimal.valueOf(extraBps)),
                narrow.quantityAbs() + extraQty);
        Set<String> narrowBreaks = keys(new ReconciliationEngineCollections(narrow).reconcile(s.executed(), s.settled()));
        Set<String> wideBreaks = keys(new ReconciliationEngineCollections(wide).reconcile(s.executed(), s.settled()));
        assertTrue(narrowBreaks.containsAll(wideBreaks), "wide=" + wideBreaks + " narrow=" + narrowBreaks);
    }

    @Property
    void priceInsideToleranceNeverBreaksAndOutsideAlwaysBreaks(
            @ForAll("prices") BigDecimal price,
            @ForAll("tolerances") MatchingTolerance tol,
            @ForAll boolean up) {
        BigDecimal allowed = tol.priceAbs().max(
                price.multiply(tol.priceBps()).divide(BigDecimal.valueOf(10_000), 12, RoundingMode.DOWN));
        BigDecimal sign = up ? BigDecimal.ONE : BigDecimal.ONE.negate();

        BigDecimal inside = price.add(sign.multiply(allowed));
        Assume.that(inside.signum() > 0);
        assertTrue(tol.pricesMatch(price, inside), "inside: " + price + " vs " + inside);

        BigDecimal bigger = price.add(allowed).abs();
        BigDecimal outsideGap = tol.priceAbs()
                .max(bigger.multiply(tol.priceBps()).divide(BigDecimal.valueOf(10_000), 12, RoundingMode.UP))
                .multiply(new BigDecimal("2")).add(new BigDecimal("0.0001"));
        BigDecimal outside = price.add(sign.multiply(outsideGap));
        Assume.that(outside.signum() > 0);
        assertFalse(tol.pricesMatch(price, outside), "outside: " + price + " vs " + outside);
    }

    @Property
    void everyBreakNamesATradeFromTheInput(@ForAll("scenarios") Scenario s,
                                           @ForAll("tolerances") MatchingTolerance tol) {
        Set<String> ids = new HashSet<>();
        s.executed().forEach(t -> ids.add(t.tradeId()));
        s.settled().forEach(t -> ids.add(t.tradeId()));
        new ReconciliationEngineCollections(tol).reconcile(s.executed(), s.settled())
                .forEach(b -> assertTrue(ids.contains(b.tradeId()), b.toString()));
    }

    @Property(tries = 300)
    void splittingACleanTradeIntoFillsIsInvisibleAfterAggregation(
            @ForAll("tradeLists") List<Trade> trades,
            @ForAll @IntRange(min = 2, max = 5) int parts,
            @ForAll @IntRange(min = 0, max = 1000) int pick) {
        Assume.that(!trades.isEmpty());
        Trade target = trades.get(pick % trades.size());
        Assume.that(target.quantity() >= parts);

        List<Trade> executed = new ArrayList<>();
        for (Trade t : trades) {
            if (t != target) {
                executed.add(t);
                continue;
            }
            long remaining = t.quantity();
            for (int k = 0; k < parts; k++) {
                long q = k == parts - 1 ? remaining : Math.max(1, remaining / (parts - k) - k);
                remaining -= q;
                executed.add(new Trade(t.tradeId() + "-F" + k, t.clientId(), t.securityId(), t.side(), q,
                        t.price(), t.tradeDate(), t.settlementDate(), t.settlementStatus()));
            }
        }

        ReconciliationPipeline.Output out = new ReconciliationPipeline(MatchingTolerance.EXACT, 1)
                .run(executed, trades, BASE_DATE);
        assertTrue(out.breaks().isEmpty(), out.breaks().toString());
    }

    @Property(tries = 25)
    void generatorGroundTruthIsRecoveredExactlyForAnySeed(@ForAll @LongRange(min = 1, max = 1_000_000) long seed) {
        EngineConfig cfg = TestConfigs.standard(seed, 600);
        GeneratedDataSet ds = new TradeGenerator(cfg).generate();
        ReconciliationPipeline.Output out = new ReconciliationPipeline(cfg.matchingTolerance(),
                cfg.slaSettlementConventionDays()).run(ds.executedTrades(), ds.settledTrades(), LocalDate.now());

        DetectionScore score = DetectionScore.typeLevel(ds.groundTruthBreaks(), out.breaks());
        assertEquals(0, score.falseNegatives(), "seed " + seed + ": " + score.format());
        assertEquals(0, score.falsePositives(), "seed " + seed + ": " + score.format());
    }

    private static Set<String> keys(List<Break> breaks) {
        return breaks.stream().map(b -> b.tradeId() + "|" + b.breakType()).collect(Collectors.toSet());
    }

    private static Trade withPrice(Trade t, BigDecimal p) {
        return new Trade(t.tradeId(), t.clientId(), t.securityId(), t.side(), t.quantity(), p,
                t.tradeDate(), t.settlementDate(), t.settlementStatus());
    }

    private static Trade withQty(Trade t, long q) {
        return new Trade(t.tradeId(), t.clientId(), t.securityId(), t.side(), q, t.price(),
                t.tradeDate(), t.settlementDate(), t.settlementStatus());
    }

    private static Trade withSettle(Trade t, LocalDate d) {
        return new Trade(t.tradeId(), t.clientId(), t.securityId(), t.side(), t.quantity(), t.price(),
                t.tradeDate(), d, t.settlementStatus());
    }

    private static Trade withSide(Trade t, Side s) {
        return new Trade(t.tradeId(), t.clientId(), t.securityId(), s, t.quantity(), t.price(),
                t.tradeDate(), t.settlementDate(), t.settlementStatus());
    }
}
