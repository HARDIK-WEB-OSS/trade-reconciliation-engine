package com.reconengine.datagen;

import com.reconengine.model.BreakType;
import com.reconengine.model.Trade;

import java.util.List;
import java.util.Map;

/**
 * The output of a single {@link TradeGenerator} run: the two source CSV's
 * worth of trades, plus the ground-truth map of which tradeIds were given a
 * deliberately injected break (and of what type). Detection accuracy is
 * measured against {@link #groundTruthBreaks()}.
 */
public record GeneratedDataSet(
        List<Trade> executedTrades,
        List<Trade> settledTrades,
        Map<String, List<BreakType>> groundTruthBreaks
) {
    /** Total number of distinct trades that carry at least one injected break. */
    public int injectedBreakTradeCount() {
        return groundTruthBreaks.size();
    }
}
