package com.reconengine.reconciliation;

import com.reconengine.classification.BreakClassifier;
import com.reconengine.model.Break;
import com.reconengine.model.BreakType;
import com.reconengine.model.Trade;

import java.math.BigDecimal;
import java.sql.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

public final class ReconciliationEngineSQL implements AutoCloseable {
    private static final BigDecimal TEN_THOUSAND = BigDecimal.valueOf(10_000);

    private final BreakClassifier classifier = new BreakClassifier();
    private final MatchingTolerance tolerance;
    private final Connection connection;

    public ReconciliationEngineSQL() {
        this(MatchingTolerance.EXACT);
    }

    public ReconciliationEngineSQL(MatchingTolerance tolerance) {
        this.tolerance = Objects.requireNonNull(tolerance);
        try {
            String dbName = "reconengine_" + UUID.randomUUID().toString().replace("-", "");
            this.connection = DriverManager.getConnection("jdbc:h2:mem:" + dbName);
            createSchema();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to initialize H2 in-memory database", e);
        }
    }

    private void createSchema() throws SQLException {
        String ddl = """
                CREATE TABLE executed_trades (
                    seq BIGINT PRIMARY KEY,
                    trade_id VARCHAR(64) NOT NULL,
                    client_id VARCHAR(50),
                    security_id VARCHAR(20),
                    side VARCHAR(4),
                    quantity BIGINT,
                    price DECFLOAT,
                    trade_date DATE,
                    settlement_date DATE,
                    settlement_status VARCHAR(10)
                );
                CREATE INDEX executed_trade_id ON executed_trades(trade_id);
                CREATE TABLE settled_trades (
                    seq BIGINT PRIMARY KEY,
                    trade_id VARCHAR(64) NOT NULL,
                    client_id VARCHAR(50),
                    security_id VARCHAR(20),
                    side VARCHAR(4),
                    quantity BIGINT,
                    price DECFLOAT,
                    trade_date DATE,
                    settlement_date DATE,
                    settlement_status VARCHAR(10)
                );
                CREATE INDEX settled_trade_id ON settled_trades(trade_id);
                """;
        try (Statement st = connection.createStatement()) {
            for (String stmt : ddl.split(";")) {
                if (!stmt.isBlank()) {
                    st.execute(stmt);
                }
            }
        }
    }

    public List<Break> reconcile(List<Trade> executedTrades, List<Trade> settledTrades) {
        try {
            try (Statement st = connection.createStatement()) {
                st.execute("TRUNCATE TABLE executed_trades");
                st.execute("TRUNCATE TABLE settled_trades");
            }
            loadTrades("executed_trades", executedTrades);
            loadTrades("settled_trades", settledTrades);

            List<Break> breaks = new ArrayList<>();
            breaks.addAll(findAndCollapseDuplicates("executed_trades", true));
            breaks.addAll(findAndCollapseDuplicates("settled_trades", false));
            breaks.addAll(findStructuralBreaks());
            breaks.addAll(findFieldMismatches());
            breaks.sort((a, b) -> a.tradeId().compareTo(b.tradeId()));
            return breaks;
        } catch (SQLException e) {
            throw new RuntimeException("SQL reconciliation failed", e);
        }
    }

    private void loadTrades(String table, List<Trade> trades) throws SQLException {
        String sql = "INSERT INTO " + table +
                " (seq, trade_id, client_id, security_id, side, quantity, price, trade_date, settlement_date, settlement_status) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            long seq = 0;
            for (Trade t : trades) {
                ps.setLong(1, seq++);
                ps.setString(2, t.tradeId());
                ps.setString(3, t.clientId());
                ps.setString(4, t.securityId());
                ps.setString(5, t.side().name());
                ps.setLong(6, t.quantity());
                ps.setBigDecimal(7, t.price());
                ps.setDate(8, Date.valueOf(t.tradeDate()));
                ps.setDate(9, Date.valueOf(t.settlementDate()));
                ps.setString(10, t.settlementStatus().name());
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private List<Break> findAndCollapseDuplicates(String table, boolean executedSide) throws SQLException {
        List<Break> breaks = new ArrayList<>();
        String find = "SELECT trade_id, COUNT(*) AS n FROM " + table
                + " GROUP BY trade_id HAVING COUNT(*) > 1 ORDER BY trade_id";
        try (Statement st = connection.createStatement(); ResultSet rs = st.executeQuery(find)) {
            while (rs.next()) {
                breaks.add(classifier.toBreak(rs.getString("trade_id"), BreakType.DUPLICATE_TRADE,
                        BreakDetails.duplicate(executedSide, rs.getLong("n"))));
            }
        }
        if (!breaks.isEmpty()) {
            String collapse = "DELETE FROM " + table + " t WHERE t.seq > "
                    + "(SELECT MIN(f.seq) FROM " + table + " f WHERE f.trade_id = t.trade_id)";
            try (Statement st = connection.createStatement()) {
                st.executeUpdate(collapse);
            }
        }
        return breaks;
    }

    /**
     * H2 does not support FULL OUTER JOIN, so it's emulated here with two
     * LEFT JOINs combined via UNION ALL: one finds executed-only rows
     * (MISSING_TRADE), the other finds settled-only rows (UNMATCHED_TRADE).
     * Together they cover exactly what a FULL OUTER JOIN would give us for
     * the non-matching rows - which is all we need here, since matched rows
     * are handled separately by findFieldMismatches().
     */
    private List<Break> findStructuralBreaks() throws SQLException {
        String sql = """
                SELECT e.trade_id AS trade_id, 'MISSING_TRADE' AS break_type
                FROM executed_trades e
                LEFT JOIN settled_trades s ON e.trade_id = s.trade_id
                WHERE s.trade_id IS NULL

                UNION ALL

                SELECT s.trade_id AS trade_id, 'UNMATCHED_TRADE' AS break_type
                FROM settled_trades s
                LEFT JOIN executed_trades e ON s.trade_id = e.trade_id
                WHERE e.trade_id IS NULL
                """;

        List<Break> breaks = new ArrayList<>();
        try (Statement st = connection.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                String tradeId = rs.getString("trade_id");
                String breakTypeStr = rs.getString("break_type");
                BreakType breakType = BreakType.valueOf(breakTypeStr);
                String details = breakType == BreakType.MISSING_TRADE
                        ? BreakDetails.MISSING
                        : BreakDetails.UNMATCHED;
                breaks.add(classifier.toBreak(tradeId, breakType, details));
            }
        }
        return breaks;
    }

    private List<Break> findFieldMismatches() throws SQLException {
        String sql = """
                SELECT * FROM (
                    SELECT
                        e.trade_id,
                        e.price AS exec_price, s.price AS settled_price,
                        e.quantity AS exec_qty, s.quantity AS settled_qty,
                        e.settlement_date AS exec_sdate, s.settlement_date AS settled_sdate,
                        e.side AS exec_side, s.side AS settled_side,
                        CASE WHEN ABS(e.price - s.price) * 10000
                                  > GREATEST(CAST(? AS DECIMAL(38,12)),
                                             GREATEST(ABS(e.price), ABS(s.price)) * CAST(? AS DECIMAL(38,12)))
                             THEN 1 ELSE 0 END AS price_mismatch,
                        CASE WHEN ABS(e.quantity - s.quantity) > ? THEN 1 ELSE 0 END AS qty_mismatch,
                        CASE WHEN e.settlement_date <> s.settlement_date THEN 1 ELSE 0 END AS date_mismatch,
                        CASE WHEN e.side <> s.side THEN 1 ELSE 0 END AS side_mismatch
                    FROM executed_trades e
                    INNER JOIN settled_trades s ON e.trade_id = s.trade_id
                ) t
                WHERE price_mismatch = 1 OR qty_mismatch = 1 OR date_mismatch = 1 OR side_mismatch = 1
                """;

        List<Break> breaks = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setBigDecimal(1, tolerance.priceAbs().multiply(TEN_THOUSAND));
            ps.setBigDecimal(2, tolerance.priceBps());
            ps.setLong(3, tolerance.quantityAbs());
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String tradeId = rs.getString("trade_id");

                    if (rs.getInt("price_mismatch") == 1) {
                        breaks.add(classifier.toBreak(tradeId, BreakType.PRICE_MISMATCH,
                                BreakDetails.priceMismatch(
                                        rs.getBigDecimal("exec_price"), rs.getBigDecimal("settled_price"))));
                    }
                    if (rs.getInt("qty_mismatch") == 1) {
                        breaks.add(classifier.toBreak(tradeId, BreakType.QUANTITY_MISMATCH,
                                BreakDetails.quantityMismatch(rs.getLong("exec_qty"), rs.getLong("settled_qty"))));
                    }
                    if (rs.getInt("date_mismatch") == 1) {
                        breaks.add(classifier.toBreak(tradeId, BreakType.SETTLEMENT_DATE_MISMATCH,
                                BreakDetails.settlementDateMismatch(
                                        rs.getDate("exec_sdate").toLocalDate(),
                                        rs.getDate("settled_sdate").toLocalDate())));
                    }
                    if (rs.getInt("side_mismatch") == 1) {
                        breaks.add(classifier.toBreak(tradeId, BreakType.SIDE_MISMATCH,
                                BreakDetails.sideMismatch(rs.getString("exec_side"), rs.getString("settled_side"))));
                    }
                }
            }
        }
        return breaks;
    }

    @Override
    public void close() {
        try {
            connection.close();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to close H2 connection", e);
        }
    }
}
