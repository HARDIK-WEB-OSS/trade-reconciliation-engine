package com.reconengine.bench;

import com.reconengine.TestConfigs;
import com.reconengine.config.EngineConfig;
import com.reconengine.datagen.GeneratedDataSet;
import com.reconengine.datagen.TradeGenerator;
import com.reconengine.model.Break;
import com.reconengine.reconciliation.ReconciliationEngineCollections;
import com.reconengine.reconciliation.ReconciliationEngineSQL;
import com.reconengine.reconciliation.ReconciliationPipeline;
import org.openjdk.jmh.annotations.*;

import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.TimeUnit;

@State(Scope.Benchmark)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Warmup(iterations = 2, time = 5)
@Measurement(iterations = 3, time = 10)
@Fork(value = 1, jvmArgs = {"-Xms3g", "-Xmx3g"})
public class ReconciliationBenchmark {
    static final int TRADES = 1_000_000;

    private GeneratedDataSet data;
    private EngineConfig config;
    private ReconciliationEngineCollections collections;
    private ReconciliationEngineSQL sql;
    private ReconciliationPipeline pipeline;
    private LocalDate asOf;

    @Setup(Level.Trial)
    public void setUp() {
        config = TestConfigs.standard(42, TRADES);
        data = new TradeGenerator(config).generate();
        collections = new ReconciliationEngineCollections(config.matchingTolerance());
        sql = new ReconciliationEngineSQL(config.matchingTolerance());
        pipeline = new ReconciliationPipeline(config.matchingTolerance(), config.slaSettlementConventionDays());
        asOf = LocalDate.now();
        System.out.printf("%n[setup] executed rows=%d settled rows=%d injected breaks=%d%n",
                data.executedTrades().size(), data.settledTrades().size(), data.injectedBreakTradeCount());
    }

    @TearDown(Level.Trial)
    public void tearDown() {
        sql.close();
    }

    @Benchmark
    @OperationsPerInvocation(TRADES)
    public List<Break> collectionsEngine() {
        return collections.reconcile(data.executedTrades(), data.settledTrades());
    }

    @Benchmark
    @OperationsPerInvocation(TRADES)
    public List<Break> sqlEngine() {
        return sql.reconcile(data.executedTrades(), data.settledTrades());
    }

    @Benchmark
    @OperationsPerInvocation(TRADES)
    public ReconciliationPipeline.Output fullPipeline() {
        return pipeline.run(data.executedTrades(), data.settledTrades(), asOf);
    }
}
