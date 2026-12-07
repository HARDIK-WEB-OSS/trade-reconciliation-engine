package com.reconengine.datagen;

import com.opencsv.CSVWriter;
import com.reconengine.config.EngineConfig;
import com.reconengine.model.*;
import com.reconengine.reconciliation.MatchingTolerance;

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
    private final EngineConfig config;
    private final MatchingTolerance tolerance;
    private final Random random;

    public TradeGenerator(EngineConfig config) {
        this.config = config;
        this.tolerance = config.matchingTolerance();
        this.random = new Random(config.randomSeed());
    }

    private enum InjectableBreak {
        MISSING_TRADE,
        PRICE_MISMATCH,
        QUANTITY_MISMATCH,
        SETTLEMENT_DATE_MISMATCH,
        AGING_BREACH,
        SIDE_MISMATCH,
        DUPLICATE_TRADE
    }

    private enum SplitScenario {
        SPLIT_FILLS,
        SPLIT_ALLOCATIONS,
        SHORT_ALLOCATION
    }

    public GeneratedDataSet generate() {
        List<Trade> executed = new ArrayList<>();
        List<Trade> settled = new ArrayList<>();
        Map<String, List<BreakType>> groundTruth = new LinkedHashMap<>();

        int n = config.tradeCount();

        for (int i = 1; i <= n; i++) {
            Trade base = randomTrade("TRD" + String.format("%06d", i));

            boolean injectBreak = random.nextDouble() < config.breakInjectionRate();
            if (injectBreak) {
                InjectableBreak breakKind = InjectableBreak.values()[random.nextInt(InjectableBreak.values().length)];
                applyBreak(base, breakKind, executed, settled, groundTruth);
                continue;
            }

            if (random.nextDouble() < config.splitScenarioRate()) {
                SplitScenario scenario = SplitScenario.values()[random.nextInt(SplitScenario.values().length)];
                applySplit(base, scenario, executed, settled, groundTruth);
                continue;
            }

            executed.add(base);
            if (random.nextDouble() < config.withinToleranceNoiseRate()) {
                settled.add(withinToleranceCopy(base));
            } else {
                settled.add(base);
            }
        }

        // Extra unmatched trades: rows that exist only on the settled side,
        // with no corresponding executed record at all.
        int extraUnmatchedCount = Math.max(1, (int) Math.round(n * config.breakInjectionRate() * 0.15));
        for (int i = 0; i < extraUnmatchedCount; i++) {
            String tradeId = "TRDX" + String.format("%05d", i + 1);
            settled.add(randomTrade(tradeId));
            groundTruth.put(tradeId, List.of(BreakType.UNMATCHED_TRADE));
        }

        return new GeneratedDataSet(executed, settled, groundTruth);
    }

    private Trade randomTrade(String tradeId) {
        List<String> securities = config.securities();
        List<String> clients = config.clients();
        String clientId = clients.get(random.nextInt(clients.size()));
        String securityId = securities.get(random.nextInt(securities.size()));
        Side side = random.nextBoolean() ? Side.BUY : Side.SELL;
        long quantity = 10L + random.nextInt(990); // 10..999 shares
        BigDecimal price = randomPrice();
        LocalDate tradeDate = randomRecentTradeDate();
        LocalDate settlementDate = addBusinessDays(tradeDate, config.slaSettlementConventionDays());
        // Base trades always settle cleanly. PENDING status (which can trip the
        // T+1 SLA check) is introduced ONLY by the deliberate AGING_BREACH
        // the SlaAgingChecker finds is one we actually recorded in ground truth.
        return new Trade(tradeId, clientId, securityId, side, quantity, price,
                tradeDate, settlementDate, SettlementStatus.SETTLED);
    }

    private void applyBreak(Trade base, InjectableBreak kind, List<Trade> executed, List<Trade> settled,
                            Map<String, List<BreakType>> groundTruth) {
        String tradeId = base.tradeId();

        switch (kind) {
            case MISSING_TRADE -> {
                executed.add(base);
                // deliberately do NOT add a settled counterpart
                groundTruth.put(tradeId, List.of(BreakType.MISSING_TRADE));
            }
            case PRICE_MISMATCH -> {
                executed.add(base);
                BigDecimal skew = base.price()
                        .multiply(BigDecimal.valueOf(0.01 + random.nextDouble() * 0.05))
                        .setScale(2, RoundingMode.HALF_UP);
                BigDecimal mismatchedPrice = base.price().add(skew);
                while (tolerance.pricesMatch(base.price(), mismatchedPrice)) {
                    mismatchedPrice = mismatchedPrice.add(skew.max(new BigDecimal("0.01")));
                }
                settled.add(withPrice(base, mismatchedPrice));
                groundTruth.put(tradeId, List.of(BreakType.PRICE_MISMATCH));
            }
            case QUANTITY_MISMATCH -> {
                executed.add(base);
                long delta = tolerance.quantityAbs() + 1 + random.nextInt(20);
                long mismatchedQty = random.nextBoolean() || base.quantity() - delta < 1
                        ? base.quantity() + delta
                        : base.quantity() - delta;
                settled.add(withQuantity(base, mismatchedQty));
                groundTruth.put(tradeId, List.of(BreakType.QUANTITY_MISMATCH));
            }
            case SETTLEMENT_DATE_MISMATCH -> {
                executed.add(base);
                LocalDate shifted = base.settlementDate().plusDays(1 + random.nextInt(3));
                settled.add(withSettlementDate(base, shifted));
                groundTruth.put(tradeId, List.of(BreakType.SETTLEMENT_DATE_MISMATCH));
            }
            case AGING_BREACH -> {
                LocalDate agedSettlementDate = LocalDate.now().minusDays(5 + random.nextInt(10));
                LocalDate agedTradeDate = subtractBusinessDays(agedSettlementDate, config.slaSettlementConventionDays());
                Trade agedExecuted = new Trade(base.tradeId(), base.clientId(), base.securityId(), base.side(),
                        base.quantity(), base.price(), agedTradeDate, agedSettlementDate, SettlementStatus.SETTLED);
                executed.add(agedExecuted);
                settled.add(withStatus(agedExecuted, SettlementStatus.PENDING));
                groundTruth.put(tradeId, List.of(BreakType.AGING_BREACH));
            }
            case DUPLICATE_TRADE -> {
                executed.add(base);
                settled.add(base);
                settled.add(base);
                groundTruth.put(tradeId, List.of(BreakType.DUPLICATE_TRADE));
            }
            case SIDE_MISMATCH -> {
                executed.add(base);
                Side flipped = base.side() == Side.BUY ? Side.SELL : Side.BUY;
                settled.add(withSide(base, flipped));
                groundTruth.put(tradeId, List.of(BreakType.SIDE_MISMATCH));
            }
        }
    }

    private void applySplit(Trade base, SplitScenario scenario, List<Trade> executed, List<Trade> settled,
                            Map<String, List<BreakType>> groundTruth) {
        String parentId = base.tradeId();
        int parts = scenario == SplitScenario.SHORT_ALLOCATION ? 3 + random.nextInt(2) : 2 + random.nextInt(3);
        long[] qtys = partition(Math.max(base.quantity(), parts), parts);
        long total = Arrays.stream(qtys).sum();

        switch (scenario) {
            case SPLIT_FILLS -> {
                List<Trade> fills = new ArrayList<>();
                for (int k = 0; k < parts; k++) {
                    BigDecimal px = base.price()
                            .multiply(BigDecimal.valueOf(1 + (random.nextDouble() - 0.5) * 0.01))
                            .setScale(2, RoundingMode.HALF_UP);
                    fills.add(withIdQtyPrice(base, parentId + "-F" + (k + 1), qtys[k], px));
                }
                executed.addAll(fills);
                BigDecimal notional = BigDecimal.ZERO;
                for (Trade f : fills) {
                    notional = notional.add(f.price().multiply(BigDecimal.valueOf(f.quantity())));
                }
                BigDecimal vwap = notional.divide(BigDecimal.valueOf(total), 4, RoundingMode.HALF_UP);
                settled.add(withIdQtyPrice(base, parentId, total, vwap));
            }
            case SPLIT_ALLOCATIONS, SHORT_ALLOCATION -> {
                Trade parent = withIdQtyPrice(base, parentId, total, base.price());
                executed.add(parent);
                int dropped = scenario == SplitScenario.SHORT_ALLOCATION ? random.nextInt(parts) : -1;
                for (int k = 0; k < parts; k++) {
                    if (k != dropped) {
                        settled.add(withIdQtyPrice(base, parentId + "-A" + (k + 1), qtys[k], base.price()));
                    }
                }
                if (scenario == SplitScenario.SHORT_ALLOCATION) {
                    groundTruth.put(parentId, List.of(BreakType.QUANTITY_MISMATCH));
                }
            }
        }
    }

    private long[] partition(long total, int n) {
        long[] out = new long[n];
        long remaining = total;
        for (int k = 0; k < n - 1; k++) {
            long maxForThis = remaining - (n - 1 - k);
            long part = 1 + (long) (random.nextDouble() * Math.max(1, maxForThis * 0.6));
            part = Math.min(part, maxForThis);
            out[k] = part;
            remaining -= part;
        }
        out[n - 1] = remaining;
        return out;
    }

    private Trade withinToleranceCopy(Trade t) {
        BigDecimal absLeg = tolerance.priceAbs();
        BigDecimal relLeg = t.price().multiply(tolerance.priceBps()).divide(BigDecimal.valueOf(10_000), 8, RoundingMode.DOWN);
        BigDecimal allowed = absLeg.max(relLeg);
        BigDecimal nudge = allowed.multiply(BigDecimal.valueOf(random.nextDouble() * 0.9))
                .setScale(4, RoundingMode.DOWN);
        BigDecimal px = random.nextBoolean() ? t.price().add(nudge) : t.price().subtract(nudge);
        if (!tolerance.pricesMatch(t.price(), px)) {
            px = t.price();
        }
        long qty = t.quantity();
        if (tolerance.quantityAbs() > 0) {
            long q = qty + (random.nextBoolean() ? 1 : -1) * random.nextLong(tolerance.quantityAbs() + 1);
            qty = Math.max(1, q);
        }
        return new Trade(t.tradeId(), t.clientId(), t.securityId(), t.side(), qty, px,
                t.tradeDate(), t.settlementDate(), t.settlementStatus());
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

    private Trade withStatus(Trade t, SettlementStatus status) {
        return new Trade(t.tradeId(), t.clientId(), t.securityId(), t.side(), t.quantity(), t.price(),
                t.tradeDate(), t.settlementDate(), status);
    }

    private Trade withIdQtyPrice(Trade t, String tradeId, long quantity, BigDecimal price) {
        return new Trade(tradeId, t.clientId(), t.securityId(), t.side(), quantity, price,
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

    private LocalDate subtractBusinessDays(LocalDate start, int businessDays) {
        LocalDate date = start;
        int removed = 0;
        while (removed < businessDays) {
            date = date.minusDays(1);
            if (date.getDayOfWeek() != DayOfWeek.SATURDAY && date.getDayOfWeek() != DayOfWeek.SUNDAY) {
                removed++;
            }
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
}
