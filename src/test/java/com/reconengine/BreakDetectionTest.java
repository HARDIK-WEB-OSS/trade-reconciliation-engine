package com.reconengine;

import com.reconengine.model.*;
import com.reconengine.reconciliation.ReconciliationEngineCollections;
import com.reconengine.reconciliation.ReconciliationEngineSQL;
import com.reconengine.sla.SlaAgingChecker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Hand-built (non-random) trade fixtures so each break type is exercised in
 * isolation, plus a cross-check that the collections-based and SQL-based
 * engines always agree.
 */
class BreakDetectionTest {

    private static final LocalDate TRADE_DATE = LocalDate.of(2026, 6, 1); // a Monday
    private static final LocalDate SETTLE_DATE = LocalDate.of(2026, 6, 2); // T+1

    private ReconciliationEngineCollections collectionsEngine;
    private ReconciliationEngineSQL sqlEngine;

    @BeforeEach
    void setUp() {
        collectionsEngine = new ReconciliationEngineCollections();
        sqlEngine = new ReconciliationEngineSQL();
    }

    @AfterEach
    void tearDown() {
        sqlEngine.close();
    }

    private Trade baseTrade(String id) {
        return new Trade(id, "CLIENT_ALPHA", "INFY", Side.BUY, 100, new BigDecimal("1500.00"),
                TRADE_DATE, SETTLE_DATE, SettlementStatus.SETTLED);
    }

    // ---------- individual break types ----------

    @Test
    void detectsMissingTrade() {
        Trade executed = baseTrade("TRD000001");
        List<Break> breaks = collectionsEngine.reconcile(List.of(executed), List.of());

        assertEquals(1, breaks.size());
        assertEquals(BreakType.MISSING_TRADE, breaks.get(0).breakType());
        assertEquals(Severity.CRITICAL, breaks.get(0).severity());
    }

    @Test
    void detectsUnmatchedTrade() {
        Trade settledOnly = baseTrade("TRD000002");
        List<Break> breaks = collectionsEngine.reconcile(List.of(), List.of(settledOnly));

        assertEquals(1, breaks.size());
        assertEquals(BreakType.UNMATCHED_TRADE, breaks.get(0).breakType());
        assertEquals(Severity.CRITICAL, breaks.get(0).severity());
    }

    @Test
    void detectsPriceMismatch() {
        Trade executed = baseTrade("TRD000003");
        Trade settled = new Trade(executed.tradeId(), executed.clientId(), executed.securityId(),
                executed.side(), executed.quantity(), new BigDecimal("1550.00"),
                executed.tradeDate(), executed.settlementDate(), executed.settlementStatus());

        List<Break> breaks = collectionsEngine.reconcile(List.of(executed), List.of(settled));

        assertEquals(1, breaks.size());
        assertEquals(BreakType.PRICE_MISMATCH, breaks.get(0).breakType());
        assertEquals(Severity.HIGH, breaks.get(0).severity());
    }

    @Test
    void detectsQuantityMismatch() {
        Trade executed = baseTrade("TRD000004");
        Trade settled = new Trade(executed.tradeId(), executed.clientId(), executed.securityId(),
                executed.side(), 95, executed.price(),
                executed.tradeDate(), executed.settlementDate(), executed.settlementStatus());

        List<Break> breaks = collectionsEngine.reconcile(List.of(executed), List.of(settled));

        assertEquals(1, breaks.size());
        assertEquals(BreakType.QUANTITY_MISMATCH, breaks.get(0).breakType());
        assertEquals(Severity.HIGH, breaks.get(0).severity());
    }

    @Test
    void detectsSettlementDateMismatch() {
        Trade executed = baseTrade("TRD000005");
        Trade settled = new Trade(executed.tradeId(), executed.clientId(), executed.securityId(),
                executed.side(), executed.quantity(), executed.price(),
                executed.tradeDate(), executed.settlementDate().plusDays(2), executed.settlementStatus());

        List<Break> breaks = collectionsEngine.reconcile(List.of(executed), List.of(settled));

        assertEquals(1, breaks.size());
        assertEquals(BreakType.SETTLEMENT_DATE_MISMATCH, breaks.get(0).breakType());
        assertEquals(Severity.MEDIUM, breaks.get(0).severity());
    }

    @Test
    void detectsSideMismatch() {
        Trade executed = baseTrade("TRD000006");
        Trade settled = new Trade(executed.tradeId(), executed.clientId(), executed.securityId(),
                Side.SELL, executed.quantity(), executed.price(),
                executed.tradeDate(), executed.settlementDate(), executed.settlementStatus());

        List<Break> breaks = collectionsEngine.reconcile(List.of(executed), List.of(settled));

        assertEquals(1, breaks.size());
        assertEquals(BreakType.SIDE_MISMATCH, breaks.get(0).breakType());
        assertEquals(Severity.HIGH, breaks.get(0).severity());
    }

    @Test
    void detectsAgingBreach() {
        Trade pendingAged = new Trade("TRD000007", "CLIENT_ALPHA", "INFY", Side.BUY, 100,
                new BigDecimal("1500.00"), TRADE_DATE, LocalDate.of(2026, 6, 2), SettlementStatus.PENDING);

        SlaAgingChecker checker = new SlaAgingChecker(1); // T+1
        List<Break> breaches = checker.findAgingBreaches(List.of(pendingAged), LocalDate.of(2026, 6, 10));

        assertEquals(1, breaches.size());
        assertEquals(BreakType.AGING_BREACH, breaches.get(0).breakType());
        assertEquals(Severity.MEDIUM, breaches.get(0).severity());
    }

    @Test
    void doesNotFlagPendingTradeStillWithinSlaWindow() {
        Trade pendingRecent = new Trade("TRD000008", "CLIENT_ALPHA", "INFY", Side.BUY, 100,
                new BigDecimal("1500.00"), TRADE_DATE, LocalDate.of(2026, 6, 2), SettlementStatus.PENDING);

        SlaAgingChecker checker = new SlaAgingChecker(1); // T+1
        // asOf = settlement date itself -> 0 business days elapsed, well within SLA
        List<Break> breaches = checker.findAgingBreaches(List.of(pendingRecent), LocalDate.of(2026, 6, 2));

        assertTrue(breaches.isEmpty());
    }

    // ---------- no false positives ----------

    @Test
    void cleanMatchedTradesProduceNoBreaks() {
        List<Trade> executed = List.of(baseTrade("TRD100001"), baseTrade("TRD100002"), baseTrade("TRD100003"));
        List<Trade> settled = List.of(baseTrade("TRD100001"), baseTrade("TRD100002"), baseTrade("TRD100003"));

        List<Break> collBreaks = collectionsEngine.reconcile(executed, settled);
        List<Break> sqlBreaks = sqlEngine.reconcile(executed, settled);

        assertTrue(collBreaks.isEmpty(), "collections engine should not flag clean matched trades");
        assertTrue(sqlBreaks.isEmpty(), "SQL engine should not flag clean matched trades");
    }

    // ---------- cross-engine agreement ----------

    @Test
    void collectionsAndSqlEnginesProduceIdenticalResults() {
        Trade clean = baseTrade("TRD200001");

        Trade missingExecuted = baseTrade("TRD200002"); // executed only

        Trade unmatchedSettled = baseTrade("TRD200003"); // settled only

        Trade priceExecuted = baseTrade("TRD200004");
        Trade priceSettled = new Trade(priceExecuted.tradeId(), priceExecuted.clientId(), priceExecuted.securityId(),
                priceExecuted.side(), priceExecuted.quantity(), new BigDecimal("1600.00"),
                priceExecuted.tradeDate(), priceExecuted.settlementDate(), priceExecuted.settlementStatus());

        Trade multiBreakExecuted = baseTrade("TRD200005");
        Trade multiBreakSettled = new Trade(multiBreakExecuted.tradeId(), multiBreakExecuted.clientId(),
                multiBreakExecuted.securityId(), multiBreakExecuted.side(), 500, new BigDecimal("999.99"),
                multiBreakExecuted.tradeDate(), multiBreakExecuted.settlementDate().plusDays(1),
                multiBreakExecuted.settlementStatus());

        List<Trade> executedTrades = List.of(clean, missingExecuted, priceExecuted, multiBreakExecuted);
        List<Trade> settledTrades = List.of(clean, unmatchedSettled, priceSettled, multiBreakSettled);

        List<Break> collBreaks = collectionsEngine.reconcile(executedTrades, settledTrades);
        List<Break> sqlBreaks = sqlEngine.reconcile(executedTrades, settledTrades);

        Set<Break> collSet = new HashSet<>(collBreaks);
        Set<Break> sqlSet = new HashSet<>(sqlBreaks);

        assertEquals(collSet, sqlSet, "collections-based and SQL-based engines must agree on the exact same breaks");
        assertEquals(collBreaks.size(), collSet.size(), "no duplicate breaks expected from collections engine");
        assertEquals(sqlBreaks.size(), sqlSet.size(), "no duplicate breaks expected from SQL engine");

        // multi-break trade should have contributed 3 breaks (qty, price, date) from each engine
        long multiBreakCount = collBreaks.stream().filter(b -> b.tradeId().equals("TRD200005")).count();
        assertEquals(3, multiBreakCount);
    }
}
