package com.reconengine.datagen;

import com.reconengine.config.EngineConfig;
import com.reconengine.model.SettlementStatus;
import com.reconengine.model.Side;
import com.reconengine.model.Trade;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.*;

public final class HeldOutBreakGenerator {
    public record HeldOutDataSet(List<Trade> executedTrades,
                                 List<Trade> settledTrades,
                                 Map<String, HeldOutBreakType> truth,
                                 Map<String, String> aliasOf,
                                 String universe) {
    }

    static final int MIN_BASE_TRADES = 600;
    static final List<String> FALLBACK_SECURITIES = List.of("SEC_A", "SEC_B", "SEC_C");
    static final List<String> FALLBACK_CLIENTS = List.of("CLIENT_A", "CLIENT_B", "CLIENT_C");

    private final Random random;
    private final int perType;
    private final int tradeCount;
    private final List<String> securities;
    private final List<String> clients;

    public HeldOutBreakGenerator(EngineConfig config, int perType) {
        this.random = new Random(config.heldOutSeed());
        this.perType = perType;
        this.tradeCount = Math.max(MIN_BASE_TRADES,
                Math.max(config.tradeCount(), perType * HeldOutBreakType.values().length));
        this.securities = config.securities().size() >= 2 ? config.securities() : FALLBACK_SECURITIES;
        this.clients = config.clients().size() >= 2 ? config.clients() : FALLBACK_CLIENTS;
    }

    public HeldOutDataSet generate() {
        int n = tradeCount;

        List<Trade> base = new ArrayList<>(n);
        for (int i = 1; i <= n; i++) {
            base.add(randomTrade("HLD" + String.format("%06d", i)));
        }

        List<Integer> idx = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            idx.add(i);
        }
        Collections.shuffle(idx, random);
        Map<Integer, HeldOutBreakType> assignment = new HashMap<>();
        int cursor = 0;
        for (HeldOutBreakType type : HeldOutBreakType.values()) {
            for (int k = 0; k < perType; k++) {
                assignment.put(idx.get(cursor++), type);
            }
        }

        Set<String> allIds = new HashSet<>();
        base.forEach(t -> allIds.add(t.tradeId()));

        List<Trade> executed = new ArrayList<>(base);
        List<Trade> settled = new ArrayList<>();
        Map<String, HeldOutBreakType> truth = new LinkedHashMap<>();
        Map<String, String> aliasOf = new LinkedHashMap<>();

        for (int i = 0; i < n; i++) {
            Trade t = base.get(i);
            HeldOutBreakType type = assignment.get(i);
            if (type == null) {
                settled.add(t);
                continue;
            }
            truth.put(t.tradeId(), type);
            switch (type) {
                case SECURITY_MISMATCH -> settled.add(copy(t, t.tradeId(), t.clientId(),
                        other(securities, t.securityId()), t.price(), t.tradeDate(), t.settlementStatus()));
                case ACCOUNT_MISMATCH -> settled.add(copy(t, t.tradeId(),
                        other(clients, t.clientId()), t.securityId(), t.price(), t.tradeDate(),
                        t.settlementStatus()));
                case TRADE_DATE_MISMATCH -> settled.add(copy(t, t.tradeId(), t.clientId(), t.securityId(),
                        t.price(), previousBusinessDay(t.tradeDate()), t.settlementStatus()));
                case SETTLEMENT_FAILED -> settled.add(copy(t, t.tradeId(), t.clientId(), t.securityId(),
                        t.price(), t.tradeDate(), SettlementStatus.FAILED));
                case SETTLED_BEFORE_TRADE_DATE -> settled.add(new Trade(t.tradeId(), t.clientId(),
                        t.securityId(), t.side(), t.quantity(), t.price(), t.tradeDate(),
                        previousBusinessDay(t.tradeDate()), t.settlementStatus()));
                case TRADE_ID_CORRUPTION -> {
                    String corrupted = transposeDigits(t.tradeId(), allIds);
                    allIds.add(corrupted);
                    aliasOf.put(corrupted, t.tradeId());
                    settled.add(copy(t, corrupted, t.clientId(), t.securityId(), t.price(), t.tradeDate(),
                            t.settlementStatus()));
                }
                case PRICE_DECIMAL_SHIFT -> settled.add(copy(t, t.tradeId(), t.clientId(), t.securityId(),
                        t.price().multiply(BigDecimal.TEN), t.tradeDate(), t.settlementStatus()));
            }
        }
        String universe = "%d base trades, securities=%s, clients=%s".formatted(n, securities, clients);
        return new HeldOutDataSet(executed, settled, truth, aliasOf, universe);
    }

    private Trade randomTrade(String id) {
        LocalDate tradeDate = LocalDate.now().minusDays(random.nextInt(30));
        while (isWeekend(tradeDate)) {
            tradeDate = tradeDate.minusDays(1);
        }
        LocalDate settlementDate = tradeDate.plusDays(1);
        while (isWeekend(settlementDate)) {
            settlementDate = settlementDate.plusDays(1);
        }
        return new Trade(id,
                clients.get(random.nextInt(clients.size())),
                securities.get(random.nextInt(securities.size())),
                random.nextBoolean() ? Side.BUY : Side.SELL,
                10L + random.nextInt(990),
                BigDecimal.valueOf(50 + random.nextDouble() * 2950).setScale(2, RoundingMode.HALF_UP),
                tradeDate, settlementDate, SettlementStatus.SETTLED);
    }

    private static Trade copy(Trade t, String id, String clientId, String securityId, BigDecimal price,
                              LocalDate tradeDate, SettlementStatus status) {
        return new Trade(id, clientId, securityId, t.side(), t.quantity(), price, tradeDate,
                t.settlementDate(), status);
    }

    private String other(List<String> values, String current) {
        if (values.size() < 2) {
            throw new IllegalArgumentException("need at least two values to swap " + current);
        }
        String pick;
        do {
            pick = values.get(random.nextInt(values.size()));
        } while (pick.equals(current));
        return pick;
    }

    private String transposeDigits(String id, Set<String> taken) {
        char[] c = id.toCharArray();
        int start = 3;
        List<Integer> positions = new ArrayList<>();
        for (int i = start; i < c.length - 1; i++) {
            if (c[i] != c[i + 1]) {
                positions.add(i);
            }
        }
        Collections.shuffle(positions, random);
        for (int p : positions) {
            char[] d = c.clone();
            char tmp = d[p];
            d[p] = d[p + 1];
            d[p + 1] = tmp;
            String candidate = new String(d);
            if (!taken.contains(candidate)) {
                return candidate;
            }
        }
        return id + "X";
    }

    private static LocalDate previousBusinessDay(LocalDate d) {
        LocalDate p = d.minusDays(1);
        while (isWeekend(p)) {
            p = p.minusDays(1);
        }
        return p;
    }

    private static boolean isWeekend(LocalDate d) {
        return d.getDayOfWeek() == DayOfWeek.SATURDAY || d.getDayOfWeek() == DayOfWeek.SUNDAY;
    }
}
