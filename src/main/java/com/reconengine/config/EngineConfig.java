package com.reconengine.config;

import com.reconengine.reconciliation.MatchingTolerance;
import org.yaml.snakeyaml.Yaml;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * Typed view over config.yaml. Keeps YAML parsing (SnakeYAML gives us back
 * raw Map<String,Object> trees) isolated from the rest of the codebase so
 * every other class can just call typed getters.
 */
public final class EngineConfig {

    private final int tradeCount;
    private final List<String> securities;
    private final List<String> clients;
    private final double breakInjectionRate;
    private final long randomSeed;
    private final double withinToleranceNoiseRate;
    private final double splitScenarioRate;

    private final MatchingTolerance matchingTolerance;

    private final long heldOutSeed;

    private final int slaSettlementConventionDays;

    private final String outputDirectory;
    private final String breakReportFile;
    private final String summaryFile;
    private final String alertLogFile;
    private final boolean clearOutputDirOnRun;

    private EngineConfig(Map<String, Object> raw) {
        if (raw == null) {
            throw new IllegalArgumentException("config is empty");
        }
        Map<String, Object> dataGen = section(raw, "dataGeneration", true);
        Map<String, Object> sla = section(raw, "sla", false);
        Map<String, Object> output = section(raw, "output", false);
        Map<String, Object> matching = section(raw, "matching", false);
        Map<String, Object> evaluation = section(raw, "evaluation", false);

        this.tradeCount = (int) number(dataGen, "dataGeneration.tradeCount", 500, 1, Integer.MAX_VALUE);
        this.securities = stringList(dataGen, "dataGeneration.securities");
        this.clients = stringList(dataGen, "dataGeneration.clients");
        this.breakInjectionRate = rate(dataGen, "dataGeneration.breakInjectionRate", 0.08);
        this.randomSeed = (long) number(dataGen, "dataGeneration.randomSeed", 42, Long.MIN_VALUE, Long.MAX_VALUE);
        this.withinToleranceNoiseRate = rate(dataGen, "dataGeneration.withinToleranceNoiseRate", 0.0);
        this.splitScenarioRate = rate(dataGen, "dataGeneration.splitScenarioRate", 0.0);

        this.matchingTolerance = new MatchingTolerance(
                decimal(matching, "matching.priceToleranceAbs"),
                decimal(matching, "matching.priceToleranceBps"),
                (long) number(matching, "matching.quantityTolerance", 0, 0, Long.MAX_VALUE));

        this.heldOutSeed = (long) number(evaluation, "evaluation.heldOutSeed", 7, Long.MIN_VALUE, Long.MAX_VALUE);

        this.slaSettlementConventionDays = (int) number(sla, "sla.settlementConventionDays", 1, 0, 30);

        this.outputDirectory = string(output, "output.directory", "output");
        this.breakReportFile = string(output, "output.breakReportFile", "break_report.csv");
        this.summaryFile = string(output, "output.summaryFile", "summary.txt");
        this.alertLogFile = string(output, "output.alertLogFile", "alert_log.txt");
        Object clear = output.getOrDefault("clearOutputDirOnRun", true);
        if (!(clear instanceof Boolean b)) {
            throw new IllegalArgumentException("output.clearOutputDirOnRun must be true or false, got " + clear);
        }
        this.clearOutputDirOnRun = b;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> section(Map<String, Object> raw, String name, boolean required) {
        Object v = raw.get(name);
        if (v == null) {
            if (required) {
                throw new IllegalArgumentException("config is missing required section '" + name + "'");
            }
            return Map.of();
        }
        if (!(v instanceof Map)) {
            throw new IllegalArgumentException("config section '" + name + "' must be a mapping");
        }
        return (Map<String, Object>) v;
    }

    private static String key(String path) {
        return path.substring(path.indexOf('.') + 1);
    }

    private static double number(Map<String, Object> m, String path, double dflt, double min, double max) {
        Object v = m.getOrDefault(key(path), dflt);
        if (!(v instanceof Number n)) {
            throw new IllegalArgumentException(path + " must be a number, got " + v);
        }
        double d = n.doubleValue();
        if (d < min || d > max) {
            throw new IllegalArgumentException(path + " must be in [" + min + ", " + max + "], got " + v);
        }
        return d;
    }

    private static double rate(Map<String, Object> m, String path, double dflt) {
        return number(m, path, dflt, 0.0, 1.0);
    }

    private static BigDecimal decimal(Map<String, Object> m, String path) {
        Object v = m.getOrDefault(key(path), "0");
        try {
            BigDecimal d = new BigDecimal(String.valueOf(v));
            if (d.signum() < 0) {
                throw new IllegalArgumentException(path + " must be >= 0, got " + v);
            }
            return d;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(path + " must be a decimal number, got " + v);
        }
    }

    private static String string(Map<String, Object> m, String path, String dflt) {
        Object v = m.getOrDefault(key(path), dflt);
        if (!(v instanceof String str) || str.isBlank()) {
            throw new IllegalArgumentException(path + " must be a non-empty string, got " + v);
        }
        return str;
    }

    private static List<String> stringList(Map<String, Object> m, String path) {
        Object v = m.get(key(path));
        if (!(v instanceof List<?> l) || l.isEmpty()) {
            throw new IllegalArgumentException(path + " must be a non-empty list");
        }
        return l.stream().map(String::valueOf).toList();
    }

    public static EngineConfig load(String path) {
        try (InputStream in = new FileInputStream(path)) {
            Map<String, Object> raw = new Yaml().load(in);
            return fromMap(raw);
        } catch (IOException e) {
            throw new IllegalArgumentException("Cannot read config file " + path + ": " + e.getMessage(), e);
        } catch (ClassCastException e) {
            throw new IllegalArgumentException("Config file " + path + " is not a YAML mapping", e);
        }
    }

    public static EngineConfig fromMap(Map<String, Object> raw) {
        return new EngineConfig(raw);
    }

    public int tradeCount() { return tradeCount; }
    public List<String> securities() { return securities; }
    public List<String> clients() { return clients; }
    public double breakInjectionRate() { return breakInjectionRate; }
    public long randomSeed() { return randomSeed; }
    public double withinToleranceNoiseRate() { return withinToleranceNoiseRate; }
    public double splitScenarioRate() { return splitScenarioRate; }

    public MatchingTolerance matchingTolerance() { return matchingTolerance; }

    public long heldOutSeed() { return heldOutSeed; }

    public int slaSettlementConventionDays() { return slaSettlementConventionDays; }

    public String outputDirectory() { return outputDirectory; }
    public String breakReportFile() { return breakReportFile; }
    public String summaryFile() { return summaryFile; }
    public String alertLogFile() { return alertLogFile; }
    public boolean clearOutputDirOnRun() { return clearOutputDirOnRun; }
}
