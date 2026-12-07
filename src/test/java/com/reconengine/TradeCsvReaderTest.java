package com.reconengine;

import com.reconengine.datagen.GeneratedDataSet;
import com.reconengine.datagen.TradeGenerator;
import com.reconengine.io.TradeCsvReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class TradeCsvReaderTest {

    private final TradeCsvReader reader = new TradeCsvReader();

    @Test
    void generatorOutputRoundTripsThroughCsv(@TempDir Path dir) {
        TradeGenerator generator = new TradeGenerator(TestConfigs.standard(42, 600));
        GeneratedDataSet ds = generator.generate();
        generator.writeToCsv(ds, dir.toString());

        assertEquals(ds.executedTrades(), reader.read(dir.resolve("trades_executed.csv")));
        assertEquals(ds.settledTrades(), reader.read(dir.resolve("trades_settled.csv")));
    }

    @Test
    void rejectsMissingFile(@TempDir Path dir) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> reader.read(dir.resolve("nope.csv")));
        assertTrue(e.getMessage().contains("not found"));
    }

    @Test
    void rejectsWrongHeader(@TempDir Path dir) throws IOException {
        Path f = Files.writeString(dir.resolve("t.csv"), "id,qty\nT1,5\n");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> reader.read(f))
                .getMessage().contains("header"));
    }

    @Test
    void reportsFileAndLineForBadRow(@TempDir Path dir) throws IOException {
        Path f = Files.writeString(dir.resolve("t.csv"), String.join(",", TradeCsvReader.HEADER) + "\n"
                + "T1,C,INFY,BUY,100,1500.00,2026-06-01,2026-06-02,SETTLED\n"
                + "T2,C,INFY,HOLD,100,1500.00,2026-06-01,2026-06-02,SETTLED\n");
        String msg = assertThrows(IllegalArgumentException.class, () -> reader.read(f)).getMessage();
        assertTrue(msg.contains("t.csv:3"), msg);
    }

    @Test
    void acceptsBomAndLowercaseEnums(@TempDir Path dir) throws IOException {
        Path f = Files.writeString(dir.resolve("t.csv"), "﻿" + String.join(",", TradeCsvReader.HEADER) + "\n"
                + "T1,C,INFY,buy,100,1500.0001,2026-06-01,2026-06-02,pending\n");
        assertEquals(1, reader.read(f).size());
    }

    @Test
    void cliRequiresBothFiles() {
        assertThrows(IllegalArgumentException.class, () -> App.parse(new String[]{"--executed", "a.csv"}));
        assertThrows(IllegalArgumentException.class, () -> App.parse(new String[]{"--bogus"}));
        App.Options o = App.parse(new String[]{"cfg.yaml", "--executed", "a.csv", "--settled", "b.csv"});
        assertEquals("cfg.yaml", o.configPath());
        assertTrue(o.realFiles());
    }
}
