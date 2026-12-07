package com.reconengine.alerting;

import com.reconengine.model.Break;
import com.reconengine.model.Severity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * Simulates escalation to an Ops desk: every CRITICAL-severity break is
 * logged, both to the console (via SLF4J) and appended to alert_log.txt.
 *
 * This is deliberately a stub - see README "Known Limitations". No real
 * email/Slack/PagerDuty integration is implemented; a production version
 * would swap writeAlertFile()'s body for a call to whatever messaging
 * system Ops actually watches.
 */
public final class AlertLogger {

    private static final Logger log = LoggerFactory.getLogger(AlertLogger.class);
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final String alertLogPath;

    public AlertLogger(String alertLogPath) {
        this.alertLogPath = alertLogPath;
    }

    /**
     * @return the number of CRITICAL alerts raised
     */
    public int raiseAlertsForCriticalBreaks(List<Break> breaks) {
        List<Break> criticalBreaks = breaks.stream()
                .filter(b -> b.severity() == Severity.CRITICAL)
                .toList();

        if (criticalBreaks.isEmpty()) {
            log.info("No CRITICAL breaks found - nothing to escalate to Ops desk.");
            return 0;
        }

        try {
            Files.createDirectories(Path.of(alertLogPath).toAbsolutePath().getParent());
        } catch (IOException e) {
            throw new RuntimeException("Failed to prepare alert log directory", e);
        }

        try (PrintWriter writer = new PrintWriter(Files.newBufferedWriter(Path.of(alertLogPath)))) {
            String runTimestamp = LocalDateTime.now().format(TS_FMT);
            writer.println("=== Trade Reconciliation Alert Log — run at " + runTimestamp + " ===");
            for (Break b : criticalBreaks) {
                String formatted = "[%s] CRITICAL ESCALATION -> Ops Desk | tradeId=%s | breakType=%s | %s"
                        .formatted(runTimestamp, b.tradeId(), b.breakType(), b.details());
                writer.println(formatted);
                log.warn(formatted);
            }
            writer.flush();
        } catch (IOException e) {
            throw new RuntimeException("Failed to write alert log to " + alertLogPath, e);
        }

        return criticalBreaks.size();
    }
}
