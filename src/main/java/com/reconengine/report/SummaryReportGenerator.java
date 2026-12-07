package com.reconengine.report;

import com.opencsv.CSVWriter;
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

    /**
     * @param totalExecutedTrades  count of trades in trades_executed.csv
     * @param breaks               all detected breaks (reconciliation engine + SLA checker)
     * @param groundTruthTradeIds  tradeIds the data generator deliberately gave a break
     * @param slaBreachCount       count of AGING_BREACH breaks specifically
     * @param outputLocation       human-readable path to point the reader at
     */
    public String buildSummaryText(int totalExecutedTrades,
                                    List<Break> breaks,
                                    Set<String> groundTruthTradeIds,
                                    int slaBreachCount,
                                    String outputLocation) {
        Map<BreakType, Long> countsByType = breaks.stream()
                .collect(Collectors.groupingBy(Break::breakType, Collectors.counting()));
        Map<Severity, Long> countsBySeverity = breaks.stream()
                .collect(Collectors.groupingBy(Break::severity, Collectors.counting()));

        Set<String> detectedTradeIds = breaks.stream().map(Break::tradeId).collect(Collectors.toSet());

        Set<String> truePositives = new TreeSet<>(groundTruthTradeIds);
        truePositives.retainAll(detectedTradeIds);

        Set<String> falseNegatives = new TreeSet<>(groundTruthTradeIds);
        falseNegatives.removeAll(detectedTradeIds);

        Set<String> falsePositives = new TreeSet<>(detectedTradeIds);
        falsePositives.removeAll(groundTruthTradeIds);

        double detectionRate = groundTruthTradeIds.isEmpty()
                ? 100.0
                : (100.0 * truePositives.size() / groundTruthTradeIds.size());

        StringBuilder sb = new StringBuilder();
        sb.append("==========================================================\n");
        sb.append(" TRADE RECONCILIATION & BREAK DETECTION — RUN SUMMARY\n");
        sb.append(" Generated: ").append(LocalDateTime.now().format(TS_FMT)).append('\n');
        sb.append("==========================================================\n\n");

        sb.append("Trades generated (executed side): ").append(totalExecutedTrades).append('\n');
        sb.append("Trades with an injected ground-truth break: ").append(groundTruthTradeIds.size()).append('\n');
        sb.append("Total breaks detected (all types): ").append(breaks.size()).append('\n');
        sb.append("Distinct trades with at least one detected break: ").append(detectedTradeIds.size()).append("\n\n");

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

        sb.append("\n--- Detection accuracy vs. ground truth ---\n");
        sb.append("  True positives  (correctly flagged): ").append(truePositives.size()).append('\n');
        sb.append("  False negatives (missed breaks):     ").append(falseNegatives.size()).append('\n');
        sb.append("  False positives (flagged, no break):  ").append(falsePositives.size()).append('\n');
        sb.append(String.format("  Detection rate: %.1f%%%n", detectionRate));
        if (!falseNegatives.isEmpty()) {
            sb.append("  Missed trade IDs: ").append(String.join(", ", falseNegatives)).append('\n');
        }

        sb.append("\n--- SLA / Aging ---\n");
        sb.append("  T+1 aging breaches (still PENDING past SLA window): ").append(slaBreachCount).append('\n');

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
