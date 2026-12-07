package com.reconengine;

import com.reconengine.config.EngineConfig;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class TestConfigs {
    private TestConfigs() {
    }

    public static EngineConfig standard(long seed, int tradeCount) {
        Map<String, Object> dataGen = new HashMap<>();
        dataGen.put("tradeCount", tradeCount);
        dataGen.put("securities", List.of("INFY", "TCS", "RELIANCE", "HDFCBANK", "ICICIBANK", "WIPRO"));
        dataGen.put("clients", List.of("CLIENT_ALPHA", "CLIENT_BETA", "CLIENT_GAMMA"));
        dataGen.put("breakInjectionRate", 0.09);
        dataGen.put("randomSeed", seed);
        dataGen.put("withinToleranceNoiseRate", 0.10);
        dataGen.put("splitScenarioRate", 0.04);

        Map<String, Object> raw = new HashMap<>();
        raw.put("dataGeneration", dataGen);
        raw.put("matching", Map.of("priceToleranceAbs", "0.01", "priceToleranceBps", "1", "quantityTolerance", 0));
        raw.put("evaluation", Map.of("heldOutSeed", 7));
        raw.put("sla", Map.of("settlementConventionDays", 1));
        raw.put("output", Map.of());
        return EngineConfig.fromMap(raw);
    }
}
