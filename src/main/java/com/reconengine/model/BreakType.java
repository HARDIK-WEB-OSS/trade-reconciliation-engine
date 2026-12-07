package com.reconengine.model;

/**
 * The category of mismatch found between the executed (front-office) and
 * settled (back-office) trade records.
 */
public enum BreakType {
    MISSING_TRADE,          // present in executed, absent from settled
    UNMATCHED_TRADE,        // present in settled, absent from executed
    PRICE_MISMATCH,
    QUANTITY_MISMATCH,
    SETTLEMENT_DATE_MISMATCH,
    AGING_BREACH,           // stuck PENDING past T+1
    SIDE_MISMATCH,          // opportunistic extra check: buy/sell flipped
    DUPLICATE_TRADE,
    NONE                    // sentinel used internally; never emitted in reports
}
