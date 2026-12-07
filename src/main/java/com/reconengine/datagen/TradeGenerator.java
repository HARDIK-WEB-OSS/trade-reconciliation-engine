package com.reconengine.datagen;

import com.opencsv.CSVWriter;
import com.reconengine.config.EngineConfig;
import com.reconengine.model.*;

import java.io.FileWriter;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.*;

/**
 * Generates synthetic front-office (executed) and back-office (settled)
 * trade files, deliberately injecting a configurable proportion of breaks
 * so downstream reconciliation logic has something real to detect.
 *
 * The ground truth of which trades got a break, and of what kind, is kept
 * alongside the generated data so {@link com.reconengine.report.SummaryReportGenerator}
 * can report a detection accuracy percentage.
 */
public final class TradeGenerator {

    private static final DateTimeFormatterHolder DATE_FMT = new DateTimeFormatterHolder();

    private final EngineConfig config;
    private final Random random;

    public TradeGenerator(EngineConfig config) {
        this.config = config;
        this.random = new Random(config.randomSeed());
    }

    /**
     * The seven break "flavors" this generator knows how to inject.
     * MISSING_TRADE and UNMATCHED_TRADE are structural (row-level);
     * the rest are field-level mutations applied to the settled copy of
     * an otherwise-matching trade.
     */
    private enum InjectableBreak {
        MISSING_TRADE,
        UNMATCHED_TRADE,
        PRICE_MISMATCH,
        QUANTITY_MISMATCH,
        SETTLEMENT_DATE_MISMATCH,
        AGING_BREACH,
        SIDE_MISMATCH
    }

    public GeneratedDataSet generate() {
        List<Trade> executed = new ArrayList<>();
        List<Trade> settled = new ArrayList<>();
        Map<String, List<BreakType>> groundTruth = new LinkedHashMap<>();

        List<String> securities = config.securities();
        List<String> clients = config.clients();
        int n = config.tradeCount();

        for (int i = 1; i <= n; i++) {
            String tradeId = "TRD" + String.format("%06d", i);
            String clientId = clients.get(random.nextInt(clients.size()));
            String securityId = securities.get(random.nextInt(securities.size()));
            Side side = random.nextBoolean() ? Side.BUY : Side.SELL;
            long quantity = 10L + random.nextInt(990); // 10..999 shares
            BigDecimal price = randomPrice();
            LocalDate tradeDate = randomRecentTradeDate();
            LocalDate settlementDate = addBusinessDays(tradeDate, config.slaSettlementConventionDays());
            // Base trades always settle cleanly. PENDING status (which can trip the
            // T+1 SLA check) is introduced ONLY by the deliberate AGING_BREACH
            // injection path below - never randomly here - so every aging breach
            // the SlaAgingChecker finds is one we actually recorded in ground truth.
            SettlementStatus status = SettlementStatus.SETTLED;

            Trade executedTrade = new Trade(tradeId, clientId, securityId, side, quantity, price,
                    tradeDate, settlementDate, status);
            executed.add(executedTrade);

            boolean injectBreak = random.nextDouble() < config.breakInjectionRate();
            if (!injectBreak) {
                // clean trade: settled record is an exact copy
                settled.add(executedTrade);
                continue;
            }

            InjectableBreak breakKind = InjectableBreak.values()[random.nextInt(InjectableBreak.values().length)];
            applyBreak(executedTrade, breakKind, settled, groundTruth);
        }

        // Extra unmatched trades: rows that exist only on the settled side,
        // with no corresponding executed record at all.
        int extraUnmatchedCount = Math.max(1, (int) Math.round(n * config.breakInjectionRate() * 0.15));
        for (int i = 0; i < extraUnmatchedCount; i++) {
            String tradeId = "TRDX" + String.format("%05d", i + 1);
            String clientId = clients.get(random.nextInt(clients.size()));
            String securityId = securities.get(random.nextInt(securities.size()));
            Side side = random.nextBoolean() ? Side.BUY : Side.SELL;
            long quantity = 10L + random.nextInt(990);
            BigDecimal price = randomPrice();
            LocalDate tradeDate = randomRecentTradeDate();
            LocalDate settlementDate = addBusinessDays(tradeDate, config.slaSettlementConventionDays());

            Trade extra = new Trade(tradeId, clientId, securityId, side, quantity, price,
                    tradeDate, settlementDate, SettlementStatus.SETTLED);
            settled.add(extra);
            groundTruth.put(tradeId, List.of(BreakType.UNMATCHED_TRADE));
        }

        return new GeneratedDataSet(executed, settled, groundTruth);
    }

    private void applyBreak(Trade executedTrade, InjectableBreak kind, List<Trade> settled,
                             Map<String, List<BreakType>> groundTruth) {
        String tradeId = executedTrade.tradeId();

        switch (kind) {
            case MISSING_TRADE -> {
                // deliberately do NOT add a settled counterpart
                groundTruth.put(tradeId, List.of(BreakType.MISSING_TRADE));
            }
            case UNMATCHED_TRADE -> {
                // this "kind" was picked for an existing executed trade, but
                // UNMATCHED_TRADE really means settled-only rows; re-route it
                // to a clean match here and let the dedicated extra-rows loop
                // (see generate()) cover UNMATCHED_TRADE cases instead.
                settled.add(executedTrade);
            }
            case PRICE_MISMATCH -> {
                BigDecimal skew = executedTrade.price()
                        .multiply(BigDecimal.valueOf(0.01 + random.nextDouble() * 0.05))
                        .setScale(2, RoundingMode.HALF_UP);
                BigDecimal mismatchedPrice = executedTrade.price().add(skew);
                settled.add(withPrice(executedTrade, mismatchedPrice));
                groundTruth.put(tradeId, List.of(BreakType.PRICE_MISMATCH));
            }
            case QUANTITY_MISMATCH -> {
                long delta = 1 + random.nextInt(20);
                long mismatchedQty = random.nextBoolean()
                        ? executedTrade.quantity() + delta
                        : Math.max(1, executedTrade.quantity() - delta);
                settled.add(withQuantity(executedTrade, mismatchedQty));
                groundTruth.put(tradeId, List.of(BreakType.QUANTITY_MISMATCH));
            }
            case SETTLEMENT_DATE_MISMATCH -> {
                LocalDate shifted = executedTrade.settlementDate().plusDays(1 + random.nextInt(3));
                settled.add(withSettlementDate(executedTrade, shifted));
                groundTruth.put(tradeId, List.of(BreakType.SETTLEMENT_DATE_MISMATCH));
            }
            case AGING_BREACH -> {
                // push settlement date well into the past while keeping status PENDING,
                // so (today - settlementDate) > T+1 business days -> SLA breach
                LocalDate agedSettlementDate = LocalDate.now().minusDays(5 + random.nextInt(10));
                Trade aged = new Trade(executedTrade.tradeId(), executedTrade.clientId(),
                        executedTrade.securityId(), executedTrade.side(), executedTrade.quantity(),
                        executedTrade.price(), executedTrade.tradeDate(), agedSettlementDate,
                        SettlementStatus.PENDING);
                settled.add(aged);
                groundTruth.put(tradeId, List.of(BreakType.AGING_BREACH));
            }
            case SIDE_MISMATCH -> {
                Side flipped = executedTrade.side() == Side.BUY ? Side.SELL : Side.BUY;
                settled.add(withSide(executedTrade, flipped));
                groundTruth.put(tradeId, List.of(BreakType.SIDE_MISMATCH));
            }
        }
    }

    // ---- immutable "with" helpers (Trade is a record, so we rebuild it) ----

    private Trade withPrice(Trade t, BigDecimal price) {
        return new Trade(t.tradeId(), t.clientId(), t.securityId(), t.side(), t.quantity(), price,
                t.tradeDate(), t.settlementDate(), t.settlementStatus());
    }

    private Trade withQuantity(Trade t, long quantity) {
        return new Trade(t.tradeId(), t.clientId(), t.securityId(), t.side(), quantity, t.price(),
                t.tradeDate(), t.settlementDate(), t.settlementStatus());
    }

    private Trade withSettlementDate(Trade t, LocalDate settlementDate) {
        return new Trade(t.tradeId(), t.clientId(), t.securityId(), t.side(), t.quantity(), t.price(),
                t.tradeDate(), settlementDate, t.settlementStatus());
    }

    private Trade withSide(Trade t, Side side) {
        return new Trade(t.tradeId(), t.clientId(), t.securityId(), side, t.quantity(), t.price(),
                t.tradeDate(), t.settlementDate(), t.settlementStatus());
    }

    // ---- random field helpers ----

    private BigDecimal randomPrice() {
        double price = 50 + random.nextDouble() * 2950; // 50.00 .. 3000.00
        return BigDecimal.valueOf(price).setScale(2, RoundingMode.HALF_UP);
    }

    private LocalDate randomRecentTradeDate() {
        // spread trades across the last 30 calendar days, skipping weekends
        LocalDate date = LocalDate.now().minusDays(random.nextInt(30));
        while (date.getDayOfWeek() == DayOfWeek.SATURDAY || date.getDayOfWeek() == DayOfWeek.SUNDAY) {
            date = date.minusDays(1);
        }
        return date;
    }

    private LocalDate addBusinessDays(LocalDate start, int businessDays) {
        LocalDate date = start;
        int added = 0;
        while (added < businessDays) {
            date = date.plusDays(1);
            if (date.getDayOfWeek() != DayOfWeek.SATURDAY && date.getDayOfWeek() != DayOfWeek.SUNDAY) {
                added++;
            }
        }
        return date;
    }

    // ---- CSV output ----

    /**
     * Writes trades_executed.csv, trades_settled.csv and ground_truth_breaks.csv
     * into the given directory (created if necessary).
     */
    public void writeToCsv(GeneratedDataSet dataSet, String directory) {
        try {
            Files.createDirectories(Path.of(directory));
            writeTrades(dataSet.executedTrades(), Path.of(directory, "trades_executed.csv").toString());
            writeTrades(dataSet.settledTrades(), Path.of(directory, "trades_settled.csv").toString());
            writeGroundTruth(dataSet.groundTruthBreaks(), Path.of(directory, "ground_truth_breaks.csv").toString());
        } catch (IOException e) {
            throw new RuntimeException("Failed to write generated trade CSVs to " + directory, e);
        }
    }

    private void writeTrades(List<Trade> trades, String path) throws IOException {
        try (CSVWriter writer = new CSVWriter(new FileWriter(path))) {
            writer.writeNext(new String[]{
                    "tradeId", "clientId", "securityId", "side", "quantity", "price",
                    "tradeDate", "settlementDate", "settlementStatus"
            });
            for (Trade t : trades) {
                writer.writeNext(new String[]{
                        t.tradeId(), t.clientId(), t.securityId(), t.side().name(),
                        String.valueOf(t.quantity()), t.price().toPlainString(),
                        t.tradeDate().toString(), t.settlementDate().toString(),
                        t.settlementStatus().name()
                });
            }
        }
    }

    private void writeGroundTruth(Map<String, List<BreakType>> groundTruth, String path) throws IOException {
        try (CSVWriter writer = new CSVWriter(new FileWriter(path))) {
            writer.writeNext(new String[]{"tradeId", "injectedBreakTypes"});
            for (var entry : groundTruth.entrySet()) {
                String types = String.join("|", entry.getValue().stream().map(Enum::name).toList());
                writer.writeNext(new String[]{entry.getKey(), types});
            }
        }
    }

    /** Tiny placeholder so date formatting stays centralized if needed later. */
    private static final class DateTimeFormatterHolder {
    }
}
