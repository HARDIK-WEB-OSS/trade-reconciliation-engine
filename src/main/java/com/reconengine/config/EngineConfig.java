package com.reconengine.config;

import org.yaml.snakeyaml.Yaml;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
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

    private final int slaSettlementConventionDays;

    private final String outputDirectory;
    private final String breakReportFile;
    private final String summaryFile;
    private final String alertLogFile;
    private final boolean clearOutputDirOnRun;

    @SuppressWarnings("unchecked")
    private EngineConfig(Map<String, Object> raw) {
        Map<String, Object> dataGen = (Map<String, Object>) raw.get("dataGeneration");
        Map<String, Object> sla = (Map<String, Object>) raw.get("sla");
        Map<String, Object> output = (Map<String, Object>) raw.get("output");

        this.tradeCount = (Integer) dataGen.getOrDefault("tradeCount", 500);
        this.securities = (List<String>) dataGen.get("securities");
        this.clients = (List<String>) dataGen.get("clients");
        this.breakInjectionRate = ((Number) dataGen.getOrDefault("breakInjectionRate", 0.08)).doubleValue();
        this.randomSeed = ((Number) dataGen.getOrDefault("randomSeed", 42)).longValue();

        this.slaSettlementConventionDays = (Integer) sla.getOrDefault("settlementConventionDays", 1);

        this.outputDirectory = (String) output.getOrDefault("directory", "output");
        this.breakReportFile = (String) output.getOrDefault("breakReportFile", "break_report.csv");
        this.summaryFile = (String) output.getOrDefault("summaryFile", "summary.txt");
        this.alertLogFile = (String) output.getOrDefault("alertLogFile", "alert_log.txt");
        this.clearOutputDirOnRun = (Boolean) output.getOrDefault("clearOutputDirOnRun", true);
    }

    public static EngineConfig load(String path) {
        try (InputStream in = new FileInputStream(path)) {
            Yaml yaml = new Yaml();
            Map<String, Object> raw = yaml.load(in);
            return new EngineConfig(raw);
        } catch (IOException e) {
            throw new RuntimeException("Failed to load config file: " + path, e);
        }
    }

    public int tradeCount() { return tradeCount; }
    public List<String> securities() { return securities; }
    public List<String> clients() { return clients; }
    public double breakInjectionRate() { return breakInjectionRate; }
    public long randomSeed() { return randomSeed; }

    public int slaSettlementConventionDays() { return slaSettlementConventionDays; }

    public String outputDirectory() { return outputDirectory; }
    public String breakReportFile() { return breakReportFile; }
    public String summaryFile() { return summaryFile; }
    public String alertLogFile() { return alertLogFile; }
    public boolean clearOutputDirOnRun() { return clearOutputDirOnRun; }
}
