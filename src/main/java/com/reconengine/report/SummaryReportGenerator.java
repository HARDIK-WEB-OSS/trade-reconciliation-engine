package com.reconengine.report;

import com.opencsv.CSVWriter;
import com.reconengine.evaluation.DetectionScore;
import com.reconengine.model.Break;
import com.reconengine.model.BreakType;
import com.reconengine.model.Severity;

import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Produces the two human-facing artifacts of a reconciliation run:
 *   - break_report.csv : one row per detected break, for Ops to work through
 *   - summary.txt       : plain-English run summary with detection accuracy
 *                         measured against the data generator's ground truth
 */
public final class SummaryReportGenerator {
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    public void writeBreakReportCsv(List<Break> breaks, String path) {
        try {
            Files.createDirectories(Path.of(path).toAbsolutePath().getParent());
            try (CSVWriter writer = new CSVWriter(new FileWriter(path))) {
                writer.writeNext(Break.csvHeader());
                for (Break b : breaks) {
                    writer.writeNext(b.toCsvRow());
                }
            }
        } catch (IOException e) {
            throw new RuntimeException("Failed to write break report to " + path, e);
        }
    }

    public String buildSummaryText(int totalExecutedTrades,
                                    List<Break> breaks,
                                    Map<String, List<BreakType>> groundTruth,
                                    int slaBreachCount,
                                    int aggregateGroupCount,
                                    String heldOutSection,
                                    String outputLocation) {
        Map<BreakType, Long> countsByType = breaks.stream()
                .collect(Collectors.groupingBy(Break::breakType, Collectors.counting()));
        Map<Severity, Long> countsBySeverity = breaks.stream()
                .collect(Collectors.groupingBy(Break::severity, Collectors.counting()));

        boolean scored = groundTruth != null;
        Set<String> groundTruthTradeIds = scored ? groundTruth.keySet() : Set.of();
        Set<String> detectedTradeIds = breaks.stream().map(Break::tradeId).collect(Collectors.toSet());

        Set<String> falseNegatives = new TreeSet<>(groundTruthTradeIds);
        falseNegatives.removeAll(detectedTradeIds);
        Set<String> falsePositives = new TreeSet<>(detectedTradeIds);
        falsePositives.removeAll(groundTruthTradeIds);

        DetectionScore tradeLevel = DetectionScore.tradeLevel(groundTruthTradeIds, breaks);
        DetectionScore typeLevel = DetectionScore.typeLevel(scored ? groundTruth : Map.of(), breaks);

        StringBuilder sb = new StringBuilder();
        sb.append("==========================================================\n");
        sb.append(" TRADE RECONCILIATION & BREAK DETECTION — RUN SUMMARY\n");
        sb.append(" Generated: ").append(LocalDateTime.now().format(TS_FMT)).append('\n');
        sb.append("==========================================================\n\n");

        sb.append("Rows on executed side: ").append(totalExecutedTrades).append('\n');
        sb.append("Trades with an injected ground-truth break: ")
                .append(scored ? String.valueOf(groundTruthTradeIds.size()) : "n/a (real input files)").append('\n');
        sb.append("Total breaks detected (all types): ").append(breaks.size()).append('\n');
        sb.append("Distinct trades with at least one detected break: ").append(detectedTradeIds.size()).append('\n');
        sb.append("N:1 / 1:N / partial groups resolved by aggregate matcher: ").append(aggregateGroupCount).append("\n\n");

        sb.append("--- Breaks by type ---\n");
        for (BreakType type : BreakType.values()) {
            if (type == BreakType.NONE) continue;
            long count = countsByType.getOrDefault(type, 0L);
            sb.append(String.format("  %-28s %d%n", type.name(), count));
        }

        sb.append("\n--- Breaks by severity ---\n");
        for (Severity sev : Severity.values()) {
            long count = countsBySeverity.getOrDefault(sev, 0L);
            sb.append(String.format("  %-10s %d%n", sev.name(), count));
        }

        if (scored) {
            sb.append("\n--- In-distribution accuracy vs. generator ground truth ---\n");
            sb.append("  (The generator injects exactly the break types the matcher checks,\n");
            sb.append("   so this measures self-consistency, not real-world detection.)\n");
            sb.append("  Trade-level (any break on the id): ").append(tradeLevel.format()).append('\n');
            sb.append("  Type-level  (id + correct type):   ").append(typeLevel.format()).append('\n');
            if (!falseNegatives.isEmpty()) {
                sb.append("  Missed trade IDs: ").append(String.join(", ", falseNegatives)).append('\n');
            }
            if (!falsePositives.isEmpty()) {
                sb.append("  False-positive trade IDs: ").append(String.join(", ", falsePositives)).append('\n');
            }
        } else {
            sb.append("\n--- Accuracy ---\n  Not scored: real input files carry no ground truth.\n");
        }

        sb.append("\n--- SLA / Aging ---\n");
        sb.append("  T+1 aging breaches (still PENDING past SLA window): ").append(slaBreachCount).append('\n');

        if (heldOutSection != null && !heldOutSection.isBlank()) {
            sb.append('\n').append(heldOutSection);
        }

        sb.append("\n--- Output ---\n");
        sb.append("  Full break-level report: ").append(outputLocation).append('\n');

        return sb.toString();
    }

    public void writeSummary(String summaryText, String path) {
        try {
            Files.createDirectories(Path.of(path).toAbsolutePath().getParent());
            try (PrintWriter writer = new PrintWriter(Files.newBufferedWriter(Path.of(path)))) {
                writer.print(summaryText);
            }
        } catch (IOException e) {
            throw new RuntimeException("Failed to write summary to " + path, e);
        }
    }
}
