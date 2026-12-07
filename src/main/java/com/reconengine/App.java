package com.reconengine;

import com.reconengine.alerting.AlertLogger;
import com.reconengine.classification.BreakClassifier;
import com.reconengine.config.EngineConfig;
import com.reconengine.datagen.GeneratedDataSet;
import com.reconengine.datagen.TradeGenerator;
import com.reconengine.model.Break;
import com.reconengine.model.BreakType;
import com.reconengine.reconciliation.ReconciliationEngineCollections;
import com.reconengine.reconciliation.ReconciliationEngineSQL;
import com.reconengine.report.SummaryReportGenerator;
import com.reconengine.sla.SlaAgingChecker;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.*;
import java.util.stream.Stream;

/**
 * CLI entry point. Orchestrates the full pipeline:
 *   1. load config.yaml
 *   2. generate synthetic trades_executed.csv / trades_settled.csv (+ ground truth)
 *   3. run both reconciliation engines (collections + SQL) and sanity-check they agree
 *   4. run the SLA aging checker
 *   5. classify + merge all breaks
 *   6. write break_report.csv, summary.txt, alert_log.txt
 *
 * Usage: java -jar trade-reconciliation-engine.jar [path/to/config.yaml]
 */
public final class App {

    public static void main(String[] args) {
        String configPath = args.length > 0 ? args[0] : "config.yaml";
        EngineConfig config = EngineConfig.load(configPath);

        prepareOutputDir(config);

        System.out.println("Trade Reconciliation & Break Detection Engine");
        System.out.println("================================================");

        // 1. Generate synthetic data
        TradeGenerator generator = new TradeGenerator(config);
        GeneratedDataSet dataSet = generator.generate();
        String dataDir = "data";
        generator.writeToCsv(dataSet, dataDir);
        System.out.printf("Generated %d executed trades, %d settled trades (%d with an injected break)%n",
                dataSet.executedTrades().size(), dataSet.settledTrades().size(), dataSet.injectedBreakTradeCount());

        // 2. Run both reconciliation engines
        ReconciliationEngineCollections collectionsEngine = new ReconciliationEngineCollections();
        List<Break> collectionsBreaks = collectionsEngine.reconcile(dataSet.executedTrades(), dataSet.settledTrades());

        List<Break> sqlBreaks;
        try (ReconciliationEngineSQL sqlEngine = new ReconciliationEngineSQL()) {
            sqlBreaks = sqlEngine.reconcile(dataSet.executedTrades(), dataSet.settledTrades());
        }

        boolean enginesAgree = new HashSet<>(collectionsBreaks).equals(new HashSet<>(sqlBreaks));
        System.out.println("Collections engine detected " + collectionsBreaks.size() + " structural/field breaks");
        System.out.println("SQL engine detected          " + sqlBreaks.size() + " structural/field breaks");
        System.out.println("Both engines agree: " + enginesAgree);
        if (!enginesAgree) {
            System.err.println("WARNING: reconciliation engines produced different results — see BreakDetectionTest");
        }

        // 3. SLA aging check (independent pass over the settled side)
        SlaAgingChecker slaChecker = new SlaAgingChecker(config.slaSettlementConventionDays());
        List<Break> agingBreaches = slaChecker.findAgingBreaches(dataSet.settledTrades(), LocalDate.now());
        System.out.println("SLA aging checker detected   " + agingBreaches.size() + " T+1 aging breaches");

        // 4. Merge (use the SQL engine's output as canonical; both are equivalent) + aging breaches
        List<Break> allBreaks = new ArrayList<>();
        allBreaks.addAll(collectionsBreaks);
        allBreaks.addAll(agingBreaches);
        allBreaks.sort(Comparator.comparing(Break::tradeId).thenComparing(Break::breakType));

        // 5. Alerting stub for CRITICAL breaks
        String alertLogPath = Path.of(config.outputDirectory(), config.alertLogFile()).toString();
        AlertLogger alertLogger = new AlertLogger(alertLogPath);
        int criticalAlertCount = alertLogger.raiseAlertsForCriticalBreaks(allBreaks);
        System.out.println("Escalated " + criticalAlertCount + " CRITICAL breaks to alert_log.txt");

        // 6. Reports
        SummaryReportGenerator reportGenerator = new SummaryReportGenerator();
        String breakReportPath = Path.of(config.outputDirectory(), config.breakReportFile()).toString();
        reportGenerator.writeBreakReportCsv(allBreaks, breakReportPath);

        String summaryText = reportGenerator.buildSummaryText(
                dataSet.executedTrades().size(),
                allBreaks,
                dataSet.groundTruthBreaks().keySet(),
                (int) agingBreaches.stream().filter(b -> b.breakType() == BreakType.AGING_BREACH).count(),
                breakReportPath);
        String summaryPath = Path.of(config.outputDirectory(), config.summaryFile()).toString();
        reportGenerator.writeSummary(summaryText, summaryPath);

        System.out.println();
        System.out.println(summaryText);
        System.out.println("Full report written to: " + breakReportPath);
    }

    private static void prepareOutputDir(EngineConfig config) {
        Path outDir = Path.of(config.outputDirectory());
        try {
            if (config.clearOutputDirOnRun() && Files.exists(outDir)) {
                try (Stream<Path> walk = Files.walk(outDir)) {
                    walk.sorted(Comparator.reverseOrder())
                            .filter(p -> !p.equals(outDir))
                            .forEach(p -> {
                                try {
                                    Files.deleteIfExists(p);
                                } catch (IOException e) {
                                    throw new RuntimeException(e);
                                }
                            });
                }
            }
            Files.createDirectories(outDir);
        } catch (IOException e) {
            throw new RuntimeException("Failed to prepare output directory " + outDir, e);
        }
    }
}
