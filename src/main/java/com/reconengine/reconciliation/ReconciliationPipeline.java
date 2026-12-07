package com.reconengine.reconciliation;

import com.reconengine.model.Break;
import com.reconengine.model.Trade;
import com.reconengine.sla.SlaAgingChecker;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

public final class ReconciliationPipeline {
    public record Output(List<Break> primaryBreaks,
                         List<Break> breaks,
                         List<AggregateMatcher.MatchGroup> matchGroups,
                         List<Break> agingBreaches) {
    }

    private final ReconciliationEngineCollections engine;
    private final AggregateMatcher aggregateMatcher;
    private final SlaAgingChecker slaChecker;

    public ReconciliationPipeline(MatchingTolerance tolerance, int slaSettlementConventionDays) {
        this.engine = new ReconciliationEngineCollections(tolerance);
        this.aggregateMatcher = new AggregateMatcher(tolerance);
        this.slaChecker = new SlaAgingChecker(slaSettlementConventionDays);
    }

    public Output run(List<Trade> executed, List<Trade> settled, LocalDate asOf) {
        List<Break> primary = engine.reconcile(executed, settled);
        AggregateMatcher.Result aggregated = aggregateMatcher.resolve(primary, executed, settled);
        List<Break> aging = slaChecker.findAgingBreaches(settled, asOf);

        List<Break> all = new ArrayList<>(aggregated.breaks());
        all.addAll(aging);
        all.sort(Comparator.comparing(Break::tradeId).thenComparing(Break::breakType));
        return new Output(primary, all, aggregated.groups(), aging);
    }
}
