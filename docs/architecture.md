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
    T[MatchingTolerance] --> E1
    T --> E2
    D1 --> E1[ReconciliationEngineCollections]
    D2 --> E1
    D1 --> E2[ReconciliationEngineSQL / H2]
    D2 --> E2
    E1 --> F[BreakClassifier]
    E2 -. cross-checked against .-> E1
    F --> AG[AggregateMatcher: N:1 / 1:N / partial]
    D2 --> G[SlaAgingChecker]
    AG --> H[Merged Break list]
    G --> H
    HO[HeldOutBreakGenerator] --> HE[HeldOutEvaluation]
    HE --> J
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
    +--> ReconciliationEngineCollections --+   (both take MatchingTolerance)
    |                                       |--> (cross-checked, must agree)
    +--> ReconciliationEngineSQL (H2/JDBC)--+
    |                                       |
    |                                       v
    |                              BreakClassifier (severity)
    |                                       |
    |                                       v
    |                     AggregateMatcher (N:1 fills, 1:N allocations,
    |                                       partial settlements)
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

## Tolerance-based matching

`MatchingTolerance` holds three numbers: an absolute price tolerance, a
relative price tolerance in basis points, and an absolute quantity
tolerance. Two prices match when

```
|a - b| <= max(priceAbs, max(|a|, |b|) * priceBps / 10000)
```

The relative leg uses the larger price as its base so the rule is
symmetric (swapping files never changes a verdict). Both engines evaluate
the same inequality in exact decimal arithmetic. The SQL side multiplies
instead of dividing (`|a-b| * 10000 > GREATEST(abs*10000, base*bps)`), so the
two engines agree at the boundary. A property test checks that.

The H2 `price` column is `DECFLOAT`. It used to be `DECIMAL(18,2)`, which
silently rounded a 4dp settlement price such as `1500.0001` to `1500.00`, so
the SQL engine missed breaks the collections engine found. jqwik found it.

## Aggregate matching (partial fills, allocations)

The primary engines join on `tradeId`, which assumes one row per trade on
each side. `AggregateMatcher` runs on what that join leaves behind (the
`MISSING_TRADE` and `UNMATCHED_TRADE` rows). It buckets them by
(client, security, side, settlement date) and:

1. matches one settled row to >= 2 executed rows whose quantities sum to it
   and whose VWAP matches its price (fills -> block);
2. matches one executed row to >= 2 settled rows the same way (allocations);
3. collapses a row plus >= 2 same-priced rows on the other side that do *not*
   sum to it into one `QUANTITY_MISMATCH` (partial settlement).

It never accepts a one-row "subset". Two rows with the same economics but
different ids are a reference break, and they stay visible as one.

This stage has one implementation, so the collections/SQL parity check
covers only the `tradeId` join.

## Evaluation: in-distribution vs held-out

`TradeGenerator` injects exactly the break types the engines check for. Its
accuracy figure therefore measures whether the generator and matcher agree
with each other. It is circular and is labelled that way in `summary.txt`.

`HeldOutBreakGenerator` injects a different set (`HeldOutBreakType`):
wrong security, wrong account, wrong trade date, FAILED status, settlement
before trade date, corrupted trade ids, decimal-shift prices. (Duplicate
settlement rows started out held-out. Once duplicate detection was built on
purpose, they moved into `TradeGenerator` and were replaced.) It uses its own
seed. `HeldOutEvaluation` reports per-type recall and what each was flagged
as. Those numbers are reported, not tuned: if a gap is fixed on purpose, that
type moves into the in-distribution generator and a new held-out type
replaces it.

## Input and failure handling

`App` always reconciles CSV files read by `TradeCsvReader`: either the ones
the generator just wrote, or the user's own via `--executed` / `--settled`.
The reader requires the exact header and reports bad rows as `file:line`.
Duplicate `tradeId`s become a `DUPLICATE_TRADE` break in both engines, and the
first occurrence is reconciled. Exit codes: `0` ok, `1` bad input or config,
`3` the engines disagreed.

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
