# Architecture

## Pipeline overview

The engine runs as a single-pass CLI pipeline. Each stage is a separate,
independently testable class; `App.java` only orchestrates.

```mermaid
flowchart TD
    A[config.yaml] --> B[EngineConfig]
    B --> C[TradeGenerator]
    C --> D1[data/trades_executed.csv]
    C --> D2[data/trades_settled.csv]
    C --> D3[data/ground_truth_breaks.csv]
    D1 --> E1[ReconciliationEngineCollections]
    D2 --> E1
    D1 --> E2[ReconciliationEngineSQL / H2]
    D2 --> E2
    E1 --> F[BreakClassifier]
    E2 -. cross-checked against .-> E1
    D2 --> G[SlaAgingChecker]
    F --> H[Merged Break list]
    G --> H
    H --> I[AlertLogger]
    H --> J[SummaryReportGenerator]
    I --> K1[output/alert_log.txt]
    J --> K2[output/break_report.csv]
    J --> K3[output/summary.txt]
```

## ASCII fallback

```
config.yaml
    |
    v
EngineConfig
    |
    v
TradeGenerator --------> data/trades_executed.csv
    |                    data/trades_settled.csv
    |                    data/ground_truth_breaks.csv
    |
    +--> ReconciliationEngineCollections --+
    |                                       |--> (cross-checked, must agree)
    +--> ReconciliationEngineSQL (H2/JDBC)--+
    |                                       |
    |                                       v
    |                              BreakClassifier (severity)
    |
    +--> SlaAgingChecker (T+1 aging, uses "today")
                    |
                    v
            Merged Break list
               /          \
              v            v
       AlertLogger    SummaryReportGenerator
   (alert_log.txt)   (break_report.csv, summary.txt)
```

## Why two reconciliation engines?

The task deliberately implements the same comparison logic twice:

1. **`ReconciliationEngineCollections`** - `Map<String, Trade>` keyed by
   `tradeId`, a manual outer join, and field-by-field `if` comparisons. This
   is the "obviously correct" reference implementation.
2. **`ReconciliationEngineSQL`** - loads both CSVs into an H2 in-memory
   database over plain JDBC and expresses the same join as SQL. Structural
   breaks use two `LEFT JOIN` queries combined with `UNION ALL` (H2 does not
   support `FULL OUTER JOIN`), and field-level mismatches use an `INNER JOIN`
   with `CASE WHEN` flags for price, quantity, settlement date, and side.

Real reconciliation systems at trading firms are frequently SQL-based
(batch jobs against a warehouse) but engineers still need to reason about
the same logic in application code (streaming/real-time checks, unit
tests, etc). Implementing both and asserting they agree
(`BreakDetectionTest.collectionsAndSqlEnginesProduceIdenticalResults`)
is a cheap way to catch a logic bug in either one - if they ever
disagree, at least one of them is wrong.

## Why is SLA aging a separate pass?

`SlaAgingChecker` is not part of the executed-vs-settled diff because aging
is a function of **time**, not of a difference between two files. A trade
can be a perfectly "matched" pair on both sides and still be a break if it's
sat in `PENDING` past its settlement window. Keeping this as an independent
pass over the settled-side trades (parameterized by an explicit "as of"
date, not `LocalDate.now()` baked in) keeps it deterministic and unit
testable without needing to mock the system clock.

## Data flow between generator and reconciliation

`TradeGenerator` and the reconciliation engines never share in-memory state
directly in production usage - the generator writes CSVs to `data/`, and a
real pipeline would re-read those CSVs before reconciling, exactly like a
front-office extract landing next to a back-office settlement extract in
practice. `App.java` currently passes the in-memory `List<Trade>` straight
through for simplicity/performance, but the CSVs are still written to disk
first so the intermediate artifacts are inspectable and the pipeline could
be split into two separate CLI invocations later without any redesign.

## Known Limitations

See the "Known Limitations" section in the top-level `README.md` - it's
kept there so it's the first thing a reviewer sees.
