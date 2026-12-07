package com.reconengine.reconciliation;

import com.reconengine.classification.BreakClassifier;
import com.reconengine.model.Break;
import com.reconengine.model.BreakType;
import com.reconengine.model.Trade;

import java.sql.*;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Reconciliation using an H2 in-memory database reached over plain JDBC.
 * Both trade lists are loaded into tables, then SQL JOIN + CASE WHEN
 * expressions do the same comparisons that {@link ReconciliationEngineCollections}
 * does in Java.
 *
 * A fresh, uniquely-named in-memory database is created per instance so
 * concurrent test runs never collide, and everything is dropped when the
 * connection closes (DB_CLOSE_DELAY=0, the default).
 */
public final class ReconciliationEngineSQL implements AutoCloseable {

    private final BreakClassifier classifier = new BreakClassifier();
    private final Connection connection;

    public ReconciliationEngineSQL() {
        try {
            String dbName = "reconengine_" + UUID.randomUUID().toString().replace("-", "");
            this.connection = DriverManager.getConnection("jdbc:h2:mem:" + dbName + ";DB_CLOSE_DELAY=-1");
            createSchema();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to initialize H2 in-memory database", e);
        }
    }

    private void createSchema() throws SQLException {
        String ddl = """
                CREATE TABLE executed_trades (
                    trade_id VARCHAR(20) PRIMARY KEY,
                    client_id VARCHAR(50),
                    security_id VARCHAR(20),
                    side VARCHAR(4),
                    quantity BIGINT,
                    price DECIMAL(18,2),
                    trade_date DATE,
                    settlement_date DATE,
                    settlement_status VARCHAR(10)
                );
                CREATE TABLE settled_trades (
                    trade_id VARCHAR(20) PRIMARY KEY,
                    client_id VARCHAR(50),
                    security_id VARCHAR(20),
                    side VARCHAR(4),
                    quantity BIGINT,
                    price DECIMAL(18,2),
                    trade_date DATE,
                    settlement_date DATE,
                    settlement_status VARCHAR(10)
                );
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
            loadTrades("executed_trades", executedTrades);
            loadTrades("settled_trades", settledTrades);

            List<Break> breaks = new ArrayList<>();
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
                " (trade_id, client_id, security_id, side, quantity, price, trade_date, settlement_date, settlement_status) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            for (Trade t : trades) {
                ps.setString(1, t.tradeId());
                ps.setString(2, t.clientId());
                ps.setString(3, t.securityId());
                ps.setString(4, t.side().name());
                ps.setLong(5, t.quantity());
                ps.setBigDecimal(6, t.price());
                ps.setDate(7, Date.valueOf(t.tradeDate()));
                ps.setDate(8, Date.valueOf(t.settlementDate()));
                ps.setString(9, t.settlementStatus().name());
                ps.addBatch();
            }
            ps.executeBatch();
        }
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
                        ? "Trade present in executed blotter but absent from settlement file"
                        : "Trade present in settlement file with no matching executed record";
                breaks.add(classifier.toBreak(tradeId, breakType, details));
            }
        }
        return breaks;
    }

    /**
     * INNER JOIN on trade_id for trades present on both sides, with CASE WHEN
     * flags for each field-level comparison. One row in, up to four Break
     * objects out (a trade can simultaneously have a price AND quantity
     * mismatch, for example).
     */
    private List<Break> findFieldMismatches() throws SQLException {
        String sql = """
                SELECT
                    e.trade_id,
                    e.price AS exec_price, s.price AS settled_price,
                    e.quantity AS exec_qty, s.quantity AS settled_qty,
                    e.settlement_date AS exec_sdate, s.settlement_date AS settled_sdate,
                    e.side AS exec_side, s.side AS settled_side,
                    CASE WHEN e.price <> s.price THEN 1 ELSE 0 END AS price_mismatch,
                    CASE WHEN e.quantity <> s.quantity THEN 1 ELSE 0 END AS qty_mismatch,
                    CASE WHEN e.settlement_date <> s.settlement_date THEN 1 ELSE 0 END AS date_mismatch,
                    CASE WHEN e.side <> s.side THEN 1 ELSE 0 END AS side_mismatch
                FROM executed_trades e
                INNER JOIN settled_trades s ON e.trade_id = s.trade_id
                WHERE e.price <> s.price
                   OR e.quantity <> s.quantity
                   OR e.settlement_date <> s.settlement_date
                   OR e.side <> s.side
                """;

        List<Break> breaks = new ArrayList<>();
        try (Statement st = connection.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                String tradeId = rs.getString("trade_id");

                if (rs.getInt("price_mismatch") == 1) {
                    breaks.add(classifier.toBreak(tradeId, BreakType.PRICE_MISMATCH,
                            "Executed price=%s vs settled price=%s".formatted(
                                    rs.getBigDecimal("exec_price"), rs.getBigDecimal("settled_price"))));
                }
                if (rs.getInt("qty_mismatch") == 1) {
                    breaks.add(classifier.toBreak(tradeId, BreakType.QUANTITY_MISMATCH,
                            "Executed qty=%d vs settled qty=%d".formatted(
                                    rs.getLong("exec_qty"), rs.getLong("settled_qty"))));
                }
                if (rs.getInt("date_mismatch") == 1) {
                    breaks.add(classifier.toBreak(tradeId, BreakType.SETTLEMENT_DATE_MISMATCH,
                            "Executed settlementDate=%s vs settled settlementDate=%s".formatted(
                                    rs.getDate("exec_sdate").toLocalDate(), rs.getDate("settled_sdate").toLocalDate())));
                }
                if (rs.getInt("side_mismatch") == 1) {
                    breaks.add(classifier.toBreak(tradeId, BreakType.SIDE_MISMATCH,
                            "Executed side=%s vs settled side=%s".formatted(
                                    rs.getString("exec_side"), rs.getString("settled_side"))));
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
