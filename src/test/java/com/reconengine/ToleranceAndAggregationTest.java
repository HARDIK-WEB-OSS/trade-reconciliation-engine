package com.reconengine;

import com.reconengine.model.*;
import com.reconengine.reconciliation.*;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ToleranceAndAggregationTest {
    private static final LocalDate TRADE_DATE = LocalDate.of(2026, 6, 1);
    private static final LocalDate SETTLE_DATE = LocalDate.of(2026, 6, 2);
    private static final MatchingTolerance TOL = MatchingTolerance.of("0.01", "1", 0);

    private static Trade trade(String id, long qty, String price) {
        return new Trade(id, "CLIENT_ALPHA", "INFY", Side.BUY, qty, new BigDecimal(price),
                TRADE_DATE, SETTLE_DATE, SettlementStatus.SETTLED);
    }

    private static List<Break> bothEngines(MatchingTolerance tol, List<Trade> exec, List<Trade> sett) {
        List<Break> coll = new ReconciliationEngineCollections(tol).reconcile(exec, sett);
        try (ReconciliationEngineSQL sql = new ReconciliationEngineSQL(tol)) {
            List<Break> sqlBreaks = sql.reconcile(exec, sett);
            assertEquals(new HashSet<>(coll), new HashSet<>(sqlBreaks), "engines must agree");
        }
        return coll;
    }

    @Test
    void absoluteLegAbsorbsSubPennyDifference() {
        List<Break> breaks = bothEngines(TOL, List.of(trade("T1", 100, "1500.00")),
                List.of(trade("T1", 100, "1500.0099")));
        assertTrue(breaks.isEmpty());
    }

    @Test
    void relativeLegWinsForHighPricedStock() {
        assertTrue(bothEngines(TOL, List.of(trade("T1", 100, "3000.00")),
                List.of(trade("T1", 100, "3000.25"))).isEmpty());
        List<Break> breaks = bothEngines(TOL, List.of(trade("T2", 100, "3000.00")),
                List.of(trade("T2", 100, "3000.31")));
        assertEquals(List.of(BreakType.PRICE_MISMATCH), breaks.stream().map(Break::breakType).toList());
    }

    @Test
    void toleranceBoundaryIsInclusiveInBothEngines() {
        assertTrue(bothEngines(TOL, List.of(trade("T1", 100, "50.00")),
                List.of(trade("T1", 100, "50.01"))).isEmpty());
        assertEquals(1, bothEngines(TOL, List.of(trade("T2", 100, "50.00")),
                List.of(trade("T2", 100, "50.0101"))).size());
    }

    @Test
    void quantityTolerance() {
        MatchingTolerance qtyTol = MatchingTolerance.of("0", "0", 2);
        assertTrue(bothEngines(qtyTol, List.of(trade("T1", 100, "10.00")),
                List.of(trade("T1", 102, "10.00"))).isEmpty());
        assertEquals(BreakType.QUANTITY_MISMATCH, bothEngines(qtyTol, List.of(trade("T2", 100, "10.00")),
                List.of(trade("T2", 103, "10.00"))).get(0).breakType());
    }

    @Test
    void exactToleranceStillFlagsAnyDifference() {
        assertEquals(1, bothEngines(MatchingTolerance.EXACT, List.of(trade("T1", 100, "1500.00")),
                List.of(trade("T1", 100, "1500.0001"))).size());
    }

    @Test
    void duplicateIdsAreABreakInBothEnginesNotACrash() {
        List<Trade> exec = List.of(trade("D1", 100, "10.00"), trade("D1", 100, "10.00"), trade("D2", 50, "20.00"));
        List<Trade> sett = List.of(trade("D1", 100, "10.00"), trade("D2", 50, "20.00"), trade("D2", 50, "99.00"),
                trade("D2", 50, "20.00"));
        List<Break> breaks = bothEngines(TOL, exec, sett);
        assertEquals(2, breaks.stream().filter(b -> b.breakType() == BreakType.DUPLICATE_TRADE).count());
        assertTrue(breaks.stream().anyMatch(b -> b.details().equals("Trade appears 3 times in settlement file")));
        assertEquals(Severity.CRITICAL, breaks.get(0).severity());
    }

    @Test
    void rejectsNegativeTolerance() {
        assertThrows(IllegalArgumentException.class, () -> MatchingTolerance.of("-0.01", "0", 0));
        assertThrows(IllegalArgumentException.class, () -> MatchingTolerance.of("0", "0", -1));
    }

    private static ReconciliationPipeline.Output pipeline(List<Trade> exec, List<Trade> sett) {
        return new ReconciliationPipeline(TOL, 1).run(exec, sett, SETTLE_DATE);
    }

    @Test
    void manyFillsMatchOneBlockAtVwap() {
        List<Trade> exec = List.of(trade("ORD1-F1", 300, "100.00"), trade("ORD1-F2", 700, "101.00"));
        List<Trade> sett = List.of(trade("ORD1", 1000, "100.70"));

        ReconciliationPipeline.Output out = pipeline(exec, sett);

        assertEquals(3, out.primaryBreaks().size(), "tradeId join alone sees 2 MISSING + 1 UNMATCHED");
        assertTrue(out.breaks().isEmpty(), "aggregate stage should resolve all of them: " + out.breaks());
        assertEquals(AggregateMatcher.Kind.MANY_TO_ONE, out.matchGroups().get(0).kind());
    }

    @Test
    void oneExecutionMatchesSeveralAllocations() {
        List<Trade> exec = List.of(trade("ORD2", 900, "250.00"));
        List<Trade> sett = List.of(trade("ORD2-A1", 400, "250.00"), trade("ORD2-A2", 300, "250.00"),
                trade("ORD2-A3", 200, "250.00"));

        ReconciliationPipeline.Output out = pipeline(exec, sett);

        assertTrue(out.breaks().isEmpty(), out.breaks().toString());
        assertEquals(AggregateMatcher.Kind.ONE_TO_MANY, out.matchGroups().get(0).kind());
        assertEquals(List.of("ORD2-A1", "ORD2-A2", "ORD2-A3"), out.matchGroups().get(0).settledIds());
    }

    @Test
    void partialFillMatchesSubsetAndLeavesRemainderAsBreak() {
        List<Trade> exec = List.of(trade("ORD3-F1", 300, "80.00"), trade("ORD3-F2", 300, "80.00"),
                trade("ORD3-F3", 400, "80.00"));
        List<Trade> sett = List.of(trade("ORD3", 600, "80.00"));

        ReconciliationPipeline.Output out = pipeline(exec, sett);

        assertEquals(1, out.breaks().size(), out.breaks().toString());
        assertEquals("ORD3-F3", out.breaks().get(0).tradeId());
        assertEquals(BreakType.MISSING_TRADE, out.breaks().get(0).breakType());
    }

    @Test
    void shortAllocationCollapsesToOneQuantityMismatch() {
        List<Trade> exec = List.of(trade("ORD4", 1000, "55.50"));
        List<Trade> sett = List.of(trade("ORD4-A1", 400, "55.50"), trade("ORD4-A3", 300, "55.50"));

        ReconciliationPipeline.Output out = pipeline(exec, sett);

        assertEquals(1, out.breaks().size(), out.breaks().toString());
        Break b = out.breaks().get(0);
        assertEquals("ORD4", b.tradeId());
        assertEquals(BreakType.QUANTITY_MISMATCH, b.breakType());
        assertTrue(b.details().contains("Partial settlement"));
    }

    @Test
    void splitAtWrongPriceIsNotSilentlyMatched() {
        List<Trade> exec = List.of(trade("ORD5-F1", 300, "100.00"), trade("ORD5-F2", 700, "100.00"));
        List<Trade> sett = List.of(trade("ORD5", 1000, "105.00"));

        ReconciliationPipeline.Output out = pipeline(exec, sett);

        assertEquals(3, out.breaks().size(), "quantities sum but VWAP is 5% off: keep all breaks");
        assertTrue(out.matchGroups().isEmpty());
    }

    @Test
    void neverMatchesOneToOneAcrossDifferentIds() {
        List<Trade> exec = List.of(trade("REF-A", 500, "10.00"));
        List<Trade> sett = List.of(trade("REF-B", 500, "10.00"));

        ReconciliationPipeline.Output out = pipeline(exec, sett);

        assertEquals(2, out.breaks().size());
    }

    @Test
    void differentBucketsAreNeverAggregated() {
        Trade otherSecurity = new Trade("ORD6-F2", "CLIENT_ALPHA", "TCS", Side.BUY, 700,
                new BigDecimal("100.00"), TRADE_DATE, SETTLE_DATE, SettlementStatus.SETTLED);
        List<Trade> exec = List.of(trade("ORD6-F1", 300, "100.00"), otherSecurity);
        List<Trade> sett = List.of(trade("ORD6", 1000, "100.00"));

        assertEquals(3, pipeline(exec, sett).breaks().size());
    }
}
