package com.reconengine.io;

import com.opencsv.CSVReader;
import com.opencsv.exceptions.CsvValidationException;
import com.reconengine.model.SettlementStatus;
import com.reconengine.model.Side;
import com.reconengine.model.Trade;

import java.io.IOException;
import java.io.Reader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

public final class TradeCsvReader {

    public static final List<String> HEADER = List.of(
            "tradeId", "clientId", "securityId", "side", "quantity", "price",
            "tradeDate", "settlementDate", "settlementStatus");

    public List<Trade> read(Path path) {
        if (!Files.isRegularFile(path)) {
            throw new IllegalArgumentException("Trade file not found: " + path.toAbsolutePath());
        }
        try (Reader in = Files.newBufferedReader(path, StandardCharsets.UTF_8);
             CSVReader csv = new CSVReader(in)) {
            String[] header = csv.readNext();
            if (header == null) {
                throw new IllegalArgumentException(path + " is empty; expected header " + HEADER);
            }
            List<String> actual = Arrays.stream(header).map(h -> h.replace("﻿", "").trim()).toList();
            if (!actual.equals(HEADER)) {
                throw new IllegalArgumentException(path + " header " + actual + " does not match " + HEADER);
            }
            List<Trade> trades = new ArrayList<>();
            String[] row;
            int line = 1;
            while ((row = csv.readNext()) != null) {
                line++;
                if (row.length == 1 && row[0].isBlank()) {
                    continue;
                }
                trades.add(parse(row, path, line));
            }
            return trades;
        } catch (IOException | CsvValidationException e) {
            throw new IllegalArgumentException("Failed to read " + path + ": " + e.getMessage(), e);
        }
    }

    private Trade parse(String[] r, Path path, int line) {
        if (r.length != HEADER.size()) {
            throw new IllegalArgumentException("%s:%d has %d columns, expected %d"
                    .formatted(path, line, r.length, HEADER.size()));
        }
        try {
            return new Trade(
                    r[0].trim(),
                    r[1].trim(),
                    r[2].trim(),
                    Side.valueOf(r[3].trim().toUpperCase(Locale.ROOT)),
                    Long.parseLong(r[4].trim()),
                    new BigDecimal(r[5].trim()),
                    LocalDate.parse(r[6].trim()),
                    LocalDate.parse(r[7].trim()),
                    SettlementStatus.valueOf(r[8].trim().toUpperCase(Locale.ROOT)));
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("%s:%d invalid row: %s".formatted(path, line, e.getMessage()), e);
        }
    }
}
