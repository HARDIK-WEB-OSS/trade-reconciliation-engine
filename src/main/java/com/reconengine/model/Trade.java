package com.reconengine.model;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * Immutable representation of a single trade record, as it appears either in
 * the front-office execution blotter (trades_executed.csv) or the
 * back-office settlement file (trades_settled.csv).
 *
 * Using a record keeps this a plain, comparable data carrier (value
 * semantics, generated equals/hashCode/toString) which is exactly what a
 * reconciliation engine needs when diffing two collections of the same
 * shape.
 */
public record Trade(
        String tradeId,
        String clientId,
        String securityId,
        Side side,
        long quantity,
        BigDecimal price,
        LocalDate tradeDate,
        LocalDate settlementDate,
        SettlementStatus settlementStatus
) {
    /**
     * Compact constructor - basic invariant checks so bad data fails fast
     * at load time rather than silently corrupting reconciliation results.
     */
    public Trade {
        if (tradeId == null || tradeId.isBlank()) {
            throw new IllegalArgumentException("tradeId must not be blank");
        }
        if (quantity <= 0) {
            throw new IllegalArgumentException("quantity must be positive for trade " + tradeId);
        }
        if (price == null || price.signum() <= 0) {
            throw new IllegalArgumentException("price must be positive for trade " + tradeId);
        }
    }
}
