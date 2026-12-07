package com.reconengine;

import com.reconengine.config.EngineConfig;
import com.reconengine.datagen.HeldOutBreakType;
import com.reconengine.evaluation.HeldOutEvaluation;
import com.reconengine.model.BreakType;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class HeldOutEvaluationTest {
    private static final int PER_TYPE = 20;
    private static HeldOutEvaluation.Report report;

    @BeforeAll
    static void runOnce() {
        EngineConfig cfg = TestConfigs.standard(42, 600);
        report = HeldOutEvaluation.run(cfg, PER_TYPE, LocalDate.now());
        System.out.println(report.format());
    }

    private static HeldOutEvaluation.TypeResult r(HeldOutBreakType t) {
        return report.result(t).orElseThrow();
    }

    @Test
    void everyTypeIsInjected() {
        for (HeldOutBreakType t : HeldOutBreakType.values()) {
            assertEquals(PER_TYPE, r(t).injected(), t.name());
        }
    }

    @Test
    void cleanHeldOutTradesAreNotFlagged() {
        assertEquals(0, report.falsePositiveTrades());
    }

    @Test
    void decimalShiftIsCaughtAsPriceMismatch() {
        assertEquals(PER_TYPE, r(HeldOutBreakType.PRICE_DECIMAL_SHIFT).detected());
        assertEquals(PER_TYPE, r(HeldOutBreakType.PRICE_DECIMAL_SHIFT).flaggedAs().get(BreakType.PRICE_MISMATCH));
    }

    @Test
    void keyCorruptionIsCaughtButOnlyAsMissingPlusUnmatched() {
        HeldOutEvaluation.TypeResult res = r(HeldOutBreakType.TRADE_ID_CORRUPTION);
        assertEquals(PER_TYPE, res.detected());
        assertEquals(PER_TYPE, res.flaggedAs().get(BreakType.MISSING_TRADE));
        assertEquals(PER_TYPE, res.flaggedAs().get(BreakType.UNMATCHED_TRADE));
    }

    @Test
    void knownBlindSpotsAreStillMissed() {
        for (HeldOutBreakType t : new HeldOutBreakType[]{
                HeldOutBreakType.SECURITY_MISMATCH,
                HeldOutBreakType.ACCOUNT_MISMATCH,
                HeldOutBreakType.TRADE_DATE_MISMATCH,
                HeldOutBreakType.SETTLEMENT_FAILED}) {
            assertEquals(0, r(t).detected(),
                    t + " is now detected: update the README held-out table and rotate this type out");
        }
    }

    @Test
    void settledBeforeTradeDateIsCaughtOnlyAsADateMismatch() {
        HeldOutEvaluation.TypeResult res = r(HeldOutBreakType.SETTLED_BEFORE_TRADE_DATE);
        assertEquals(PER_TYPE, res.detected());
        assertEquals(Map.of(BreakType.SETTLEMENT_DATE_MISMATCH, PER_TYPE), res.flaggedAs());
    }

    @Test
    void sqlEngineAgreesWithCollectionsOnHeldOutSet() {
        assertEquals("agrees", report.sqlEngineOutcome());
    }
}
