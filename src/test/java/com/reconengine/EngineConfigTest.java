package com.reconengine;

import com.reconengine.alerting.AlertLogger;
import com.reconengine.config.EngineConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class EngineConfigTest {

    private static String error(Map<String, Object> raw) {
        return assertThrows(IllegalArgumentException.class, () -> EngineConfig.fromMap(raw)).getMessage();
    }

    @Test
    void missingRequiredSectionNamesIt() {
        assertTrue(error(Map.of("sla", Map.of())).contains("dataGeneration"));
    }

    @Test
    void optionalSectionsDefault() {
        EngineConfig c = EngineConfig.fromMap(Map.of("dataGeneration",
                Map.of("securities", List.of("A"), "clients", List.of("X"))));
        assertEquals(1, c.slaSettlementConventionDays());
        assertEquals("output", c.outputDirectory());
    }

    @Test
    void outOfRangeValuesAreRejectedWithTheirPath() {
        String msg = error(Map.of("dataGeneration", Map.of("securities", List.of("A"), "clients", List.of("X"),
                "breakInjectionRate", 1.5)));
        assertTrue(msg.contains("dataGeneration.breakInjectionRate"), msg);
        assertTrue(error(Map.of("dataGeneration", Map.of("securities", List.of(), "clients", List.of("X"))))
                .contains("securities"));
        assertTrue(error(Map.of("dataGeneration", Map.of("securities", List.of("A"), "clients", List.of("X")),
                "matching", Map.of("priceToleranceAbs", "-1"))).contains("priceToleranceAbs"));
    }

    @Test
    void unreadableFileIsAnInputError(@TempDir Path dir) {
        assertThrows(IllegalArgumentException.class, () -> EngineConfig.load(dir.resolve("nope.yaml").toString()));
    }

    @Test
    void alertLogIsWrittenEvenWithNoCriticalBreaks(@TempDir Path dir) throws IOException {
        Path log = dir.resolve("alert_log.txt");
        assertEquals(0, new AlertLogger(log.toString()).raiseAlertsForCriticalBreaks(List.of()));
        assertTrue(Files.readString(log).contains("CRITICAL breaks escalated: 0"));
    }
}
