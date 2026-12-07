package com.reconengine.evaluation;

import com.reconengine.config.EngineConfig;
import com.reconengine.datagen.HeldOutBreakGenerator;
import com.reconengine.datagen.HeldOutBreakGenerator.HeldOutDataSet;
import com.reconengine.datagen.HeldOutBreakType;
import com.reconengine.model.Break;
import com.reconengine.model.BreakType;
import com.reconengine.reconciliation.ReconciliationEngineSQL;
import com.reconengine.reconciliation.ReconciliationPipeline;

import java.time.LocalDate;
import java.util.*;

public final class HeldOutEvaluation {
    public static final int DEFAULT_PER_TYPE = 20;

    public record TypeResult(HeldOutBreakType type, int injected, int detected, Map<BreakType, Integer> flaggedAs) {
        public double recall() {
            return injected == 0 ? 1.0 : (double) detected / injected;
        }
    }

    public record Report(List<TypeResult> results, int falsePositiveTrades, String sqlEngineOutcome,
                         String universe) {
        public int totalInjected() {
            return results.stream().mapToInt(TypeResult::injected).sum();
        }

        public int totalDetected() {
            return results.stream().mapToInt(TypeResult::detected).sum();
        }

        public Optional<TypeResult> result(HeldOutBreakType type) {
            return results.stream().filter(r -> r.type() == type).findFirst();
        }

        public String format() {
            StringBuilder sb = new StringBuilder();
            sb.append("--- Held-out break types (matcher NOT designed for these) ---\n");
            sb.append("  Universe: ").append(universe).append('\n');
            sb.append(String.format("  %-26s %8s %8s  %s%n", "type", "injected", "flagged", "flagged as"));
            for (TypeResult r : results) {
                String as = r.flaggedAs().isEmpty() ? "-" : r.flaggedAs().toString();
                sb.append(String.format("  %-26s %8d %8d  %s%n", r.type(), r.injected(), r.detected(), as));
            }
            sb.append(String.format("  Held-out trade-level recall: %d/%d = %.1f%%%n",
                    totalDetected(), totalInjected(), 100.0 * totalDetected() / Math.max(1, totalInjected())));
            sb.append("  False-positive trades on held-out set: ").append(falsePositiveTrades).append('\n');
            sb.append("  SQL engine on held-out set: ").append(sqlEngineOutcome).append('\n');
            return sb.toString();
        }
    }

    private HeldOutEvaluation() {
    }

    public static Report run(EngineConfig config, int perType, LocalDate asOf) {
        HeldOutDataSet ds = new HeldOutBreakGenerator(config, perType).generate();

        ReconciliationPipeline pipeline = new ReconciliationPipeline(
                config.matchingTolerance(), config.slaSettlementConventionDays());
        ReconciliationPipeline.Output out = pipeline.run(ds.executedTrades(), ds.settledTrades(), asOf);

        Map<String, List<BreakType>> flaggedByOriginalId = new HashMap<>();
        for (Break b : out.breaks()) {
            String id = ds.aliasOf().getOrDefault(b.tradeId(), b.tradeId());
            flaggedByOriginalId.computeIfAbsent(id, k -> new ArrayList<>()).add(b.breakType());
        }

        List<TypeResult> results = new ArrayList<>();
        for (HeldOutBreakType type : HeldOutBreakType.values()) {
            int injected = 0;
            int detected = 0;
            Map<BreakType, Integer> as = new TreeMap<>();
            for (var e : ds.truth().entrySet()) {
                if (e.getValue() != type) {
                    continue;
                }
                injected++;
                List<BreakType> flagged = flaggedByOriginalId.get(e.getKey());
                if (flagged != null) {
                    detected++;
                    flagged.forEach(bt -> as.merge(bt, 1, Integer::sum));
                }
            }
            results.add(new TypeResult(type, injected, detected, as));
        }

        int falsePositives = (int) flaggedByOriginalId.keySet().stream()
                .filter(id -> !ds.truth().containsKey(id))
                .count();

        return new Report(results, falsePositives, sqlOutcome(config, ds, out), ds.universe());
    }

    private static String sqlOutcome(EngineConfig config, HeldOutDataSet ds, ReconciliationPipeline.Output out) {
        try (ReconciliationEngineSQL sql = new ReconciliationEngineSQL(config.matchingTolerance())) {
            List<Break> sqlBreaks = sql.reconcile(ds.executedTrades(), ds.settledTrades());
            return new HashSet<>(sqlBreaks).equals(new HashSet<>(out.primaryBreaks())) ? "agrees" : "DISAGREES";
        } catch (RuntimeException e) {
            Throwable root = e;
            while (root.getCause() != null) {
                root = root.getCause();
            }
            String msg = String.valueOf(root.getMessage());
            int cut = msg.indexOf("; SQL statement");
            if (cut < 0) {
                cut = msg.indexOf('\n');
            }
            return "FAILED: " + root.getClass().getSimpleName() + ": " + (cut > 0 ? msg.substring(0, cut) : msg);
        }
    }
}
