package com.reconengine;

import com.reconengine.alerting.AlertLogger;
import com.reconengine.config.EngineConfig;
import com.reconengine.datagen.GeneratedDataSet;
import com.reconengine.datagen.TradeGenerator;
import com.reconengine.evaluation.HeldOutEvaluation;
import com.reconengine.io.TradeCsvReader;
import com.reconengine.model.Break;
import com.reconengine.model.BreakType;
import com.reconengine.model.Trade;
import com.reconengine.reconciliation.MatchingTolerance;
import com.reconengine.reconciliation.ReconciliationEngineSQL;
import com.reconengine.reconciliation.ReconciliationPipeline;
import com.reconengine.report.SummaryReportGenerator;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.*;
import java.util.stream.Stream;

public final class App {

    static final int EXIT_OK = 0;
    static final int EXIT_BAD_INPUT = 1;
    static final int EXIT_ENGINES_DISAGREE = 3;

    static final String USAGE =
            "Usage: java -jar trade-reconciliation-engine.jar [config.yaml] [--executed FILE --settled FILE]";

    record Options(String configPath, Path executedFile, Path settledFile) {
        boolean realFiles() {
            return executedFile != null;
        }
    }

    public static void main(String[] args) {
        try {
            System.exit(run(args));
        } catch (IllegalArgumentException e) {
            System.err.println("ERROR: " + e.getMessage());
            System.exit(EXIT_BAD_INPUT);
        }
    }

    static Options parse(String[] args) {
        String config = "config.yaml";
        Path executed = null;
        Path settled = null;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--executed" -> executed = Path.of(value(args, ++i, "--executed"));
                case "--settled" -> settled = Path.of(value(args, ++i, "--settled"));
                case "-h", "--help" -> throw new IllegalArgumentException(USAGE);
                default -> {
                    if (args[i].startsWith("--")) {
                        throw new IllegalArgumentException("Unknown option " + args[i] + "\n" + USAGE);
                    }
                    config = args[i];
                }
            }
        }
        if ((executed == null) != (settled == null)) {
            throw new IllegalArgumentException("--executed and --settled must be given together\n" + USAGE);
        }
        return new Options(config, executed, settled);
    }

    private static String value(String[] args, int i, String flag) {
        if (i >= args.length) {
            throw new IllegalArgumentException(flag + " needs a file path\n" + USAGE);
        }
        return args[i];
    }

    static int run(String[] args) {
        Options opts = parse(args);
        EngineConfig config = EngineConfig.load(opts.configPath());
        prepareOutputDir(config);

        System.out.println("Trade Reconciliation & Break Detection Engine");
        System.out.println("================================================");

        TradeCsvReader reader = new TradeCsvReader();
        Path executedFile;
        Path settledFile;
        Map<String, List<BreakType>> groundTruth = null;

        if (opts.realFiles()) {
            executedFile = opts.executedFile();
            settledFile = opts.settledFile();
        } else {
            TradeGenerator generator = new TradeGenerator(config);
            GeneratedDataSet dataSet = generator.generate();
            String dataDir = "data";
            generator.writeToCsv(dataSet, dataDir);
            executedFile = Path.of(dataDir, "trades_executed.csv");
            settledFile = Path.of(dataDir, "trades_settled.csv");
            groundTruth = dataSet.groundTruthBreaks();
            System.out.printf("Generated %d executed trades, %d settled trades (%d with an injected break)%n",
                    dataSet.executedTrades().size(), dataSet.settledTrades().size(),
                    dataSet.injectedBreakTradeCount());
        }

        List<Trade> executed = reader.read(executedFile);
        List<Trade> settled = reader.read(settledFile);
        System.out.printf("Reconciled from %s (%d rows) and %s (%d rows)%n",
                executedFile, executed.size(), settledFile, settled.size());

        MatchingTolerance tolerance = config.matchingTolerance();
        LocalDate asOf = LocalDate.now();
        ReconciliationPipeline pipeline = new ReconciliationPipeline(tolerance, config.slaSettlementConventionDays());
        ReconciliationPipeline.Output result = pipeline.run(executed, settled, asOf);
        List<Break> collectionsBreaks = result.primaryBreaks();

        List<Break> sqlBreaks;
        try (ReconciliationEngineSQL sqlEngine = new ReconciliationEngineSQL(tolerance)) {
            sqlBreaks = sqlEngine.reconcile(executed, settled);
        }

        boolean enginesAgree = new HashSet<>(collectionsBreaks).equals(new HashSet<>(sqlBreaks));
        System.out.println("Matching tolerance: " + tolerance);
        System.out.println("Collections engine detected " + collectionsBreaks.size() + " structural/field breaks");
        System.out.println("SQL engine detected          " + sqlBreaks.size() + " structural/field breaks");
        System.out.println("Both engines agree: " + enginesAgree);
        if (!enginesAgree) {
            System.err.println("ERROR: reconciliation engines produced different results; exit code "
                    + EXIT_ENGINES_DISAGREE);
        }

        System.out.println("Aggregate matcher resolved   " + result.matchGroups().size() + " split/partial groups");
        System.out.println("SLA aging checker detected   " + result.agingBreaches().size() + " T+1 aging breaches");
        List<Break> allBreaks = result.breaks();

        HeldOutEvaluation.Report heldOut = HeldOutEvaluation.run(config, HeldOutEvaluation.DEFAULT_PER_TYPE, asOf);

        String alertLogPath = Path.of(config.outputDirectory(), config.alertLogFile()).toString();
        int criticalAlertCount = new AlertLogger(alertLogPath).raiseAlertsForCriticalBreaks(allBreaks);
        System.out.println("Escalated " + criticalAlertCount + " CRITICAL breaks to alert_log.txt");

        SummaryReportGenerator reportGenerator = new SummaryReportGenerator();
        String breakReportPath = Path.of(config.outputDirectory(), config.breakReportFile()).toString();
        reportGenerator.writeBreakReportCsv(allBreaks, breakReportPath);

        String summaryText = reportGenerator.buildSummaryText(
                executed.size(),
                allBreaks,
                groundTruth,
                result.agingBreaches().size(),
                result.matchGroups().size(),
                heldOut.format(),
                breakReportPath);
        reportGenerator.writeSummary(summaryText, Path.of(config.outputDirectory(), config.summaryFile()).toString());

        System.out.println();
        System.out.println(summaryText);
        System.out.println("Full report written to: " + breakReportPath);
        return enginesAgree ? EXIT_OK : EXIT_ENGINES_DISAGREE;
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
