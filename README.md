# Trade Reconciliation & Break Detection Engine

A Java/Maven simulation of the trade reconciliation workflow run by
Operations teams at investment banks and trading firms: detect and classify
mismatches ("**breaks**") between a front-office trade execution blotter and
a back-office settlement file.

## Problem statement

Every trade a firm executes has to show up, correctly, on both sides of the
house:

- **Front office**: what was actually traded (the execution blotter)
- **Back office**: what actually settled (the settlement/custody file)

In practice these two views drift apart - a trade fails to book on one side,
a price gets fat-fingered during entry, a quantity gets split incorrectly,
a settlement date slips, or a trade just sits `PENDING` past its SLA. Ops
teams run a daily reconciliation to catch these **breaks**, classify how
urgent each one is, and escalate the critical ones before they become a
real financial or regulatory problem.

This project builds that pipeline end-to-end: synthetic data generation
(with breaks deliberately injected and their ground truth recorded),
**two independent implementations** of the reconciliation logic that must
agree with each other, severity classification, T+1 SLA aging checks, an
alerting stub, and a plain-English + CSV report.

## Architecture

See [`docs/architecture.md`](docs/architecture.md) for the full diagram and
design rationale. Short version:

```
config.yaml -> TradeGenerator -> trades_executed.csv / trades_settled.csv
                                          |
                    +---------------------+---------------------+
                    |                                           |
      ReconciliationEngineCollections            ReconciliationEngineSQL (H2/JDBC)
        (Map-based manual outer join)            (LEFT JOINs + UNION ALL, H2 lacks FULL OUTER JOIN)
                    |                                           |
                    +--------------- must agree ----------------+
                                          |
                                   BreakClassifier (severity)
                                          |
                    SlaAgingChecker (independent T+1 aging pass)
                                          |
                                  Merged break list
                                     /          \
                            AlertLogger     SummaryReportGenerator
                          (alert_log.txt)   (break_report.csv, summary.txt)
```

## Project structure

```
trade-reconciliation-engine/
├── README.md
├── pom.xml
├── config.yaml
├── src/main/java/com/reconengine/
│   ├── App.java                          # entry point, orchestrates the pipeline
│   ├── config/EngineConfig.java          # typed wrapper over config.yaml
│   ├── datagen/
│   │   ├── TradeGenerator.java
│   │   └── GeneratedDataSet.java
│   ├── model/
│   │   ├── Trade.java / Break.java
│   │   └── Side.java / SettlementStatus.java / BreakType.java / Severity.java
│   ├── reconciliation/
│   │   ├── ReconciliationEngineCollections.java
│   │   └── ReconciliationEngineSQL.java
│   ├── classification/BreakClassifier.java
│   ├── sla/SlaAgingChecker.java
│   ├── alerting/AlertLogger.java
│   └── report/SummaryReportGenerator.java
├── src/test/java/com/reconengine/BreakDetectionTest.java
├── data/                                 # generated input CSVs (created on run)
├── output/                               # generated reports (created on run)
└── docs/architecture.md
```

## Tech stack

- Java 17+ (records, streams, `java.time`, pattern-matching `switch`)
- Maven
- [OpenCSV](http://opencsv.sourceforge.net/) for CSV read/write
- [H2](https://www.h2database.com/) in-memory database via plain JDBC
- [SnakeYAML](https://bitbucket.org/snakeyaml/snakeyaml) for `config.yaml`
- SLF4J (simple binding) for alert logging
- JUnit 5

## Build & run

```bash
# from the project root
mvn clean install          # compiles, runs tests, packages a fat jar
java -jar target/trade-reconciliation-engine.jar

# or run against a different config file
java -jar target/trade-reconciliation-engine.jar path/to/other-config.yaml

# just the tests
mvn test
```

Each run:
1. Reads `config.yaml`
2. Generates fresh `data/trades_executed.csv`, `data/trades_settled.csv`,
   and `data/ground_truth_breaks.csv` (seeded RNG, so it's reproducible
   unless you change `randomSeed`)
3. Clears and repopulates `output/` (idempotent - re-running never
   duplicates report rows)
4. Prints a run summary to stdout and writes it to `output/summary.txt`

## Sample output

```
Trade Reconciliation & Break Detection Engine
================================================
Generated 600 executed trades, 609 settled trades (63 with an injected break)
Collections engine detected 61 structural/field breaks
SQL engine detected          61 structural/field breaks
Both engines agree: true
SLA aging checker detected   7 T+1 aging breaches
Escalated 14 CRITICAL breaks to alert_log.txt

==========================================================
 TRADE RECONCILIATION & BREAK DETECTION — RUN SUMMARY
 Generated: 2026-07-16 10:14:02
==========================================================

Trades generated (executed side): 600
Trades with an injected ground-truth break: 63
Total breaks detected (all types): 68
Distinct trades with at least one detected break: 63

--- Breaks by type ---
  MISSING_TRADE                8
  UNMATCHED_TRADE              9
  PRICE_MISMATCH               11
  QUANTITY_MISMATCH            9
  SETTLEMENT_DATE_MISMATCH     10
  AGING_BREACH                 7
  SIDE_MISMATCH                14

--- Breaks by severity ---
  CRITICAL   17
  HIGH       34
  MEDIUM     17
  LOW        0

--- Detection accuracy vs. ground truth ---
  True positives  (correctly flagged): 63
  False negatives (missed breaks):     0
  False positives (flagged, no break):  0
  Detection rate: 100.0%

--- SLA / Aging ---
  T+1 aging breaches (still PENDING past SLA window): 7

--- Output ---
  Full break-level report: output/break_report.csv
```

*(Exact counts vary run to run unless `randomSeed` in `config.yaml` is
fixed - the numbers above are illustrative of the shape of the output, not
a literal captured run.)*

`output/break_report.csv` looks like:

```csv
tradeId,breakType,severity,details
TRD000012,PRICE_MISMATCH,HIGH,Executed price=1523.40 vs settled price=1567.11
TRD000047,MISSING_TRADE,CRITICAL,Trade present in executed blotter but absent from settlement file
TRD000081,AGING_BREACH,MEDIUM,Trade still PENDING 4 business day(s) after settlementDate=2026-07-10 (T+1 SLA)
```

## Testing

`BreakDetectionTest` covers:
- Each break type (`MISSING_TRADE`, `UNMATCHED_TRADE`, `PRICE_MISMATCH`,
  `QUANTITY_MISMATCH`, `SETTLEMENT_DATE_MISMATCH`, `SIDE_MISMATCH`,
  `AGING_BREACH`) in isolation, with hand-built fixtures
- No false positives on a set of cleanly matched trades
- `ReconciliationEngineCollections` and `ReconciliationEngineSQL` produce
  **identical** break sets on the same input, including a multi-break
  trade (price + quantity + date mismatch simultaneously)

## Known Limitations

- **Synthetic data only** - the generator doesn't model real market
  microstructure: corporate actions, multi-leg/basket trades, FX
  settlement nuances, partial fills, or amendments/cancellations.
- **Batch, not streaming** - this is a point-in-time batch reconciliation
  over two CSV snapshots. A production system would likely reconcile
  incrementally as settlement messages arrive.
- **Severity thresholds are illustrative** - the CRITICAL/HIGH/MEDIUM
  mapping in `BreakClassifier` is a reasonable simplification for a demo,
  not calibrated against any real regulatory or internal risk framework.
- **Alerting is a logged stub** - `AlertLogger` writes to a local file and
  the console; it is not wired up to any real paging/messaging system
  (PagerDuty, Slack, email, etc).
- **No authentication/security layer** - not needed for a local demo/CLI
  project; a real Ops-facing tool would need access control given the
  sensitivity of trade data.
- **Single-currency, single-market assumption** - T+1 aging uses a simple
  Saturday/Sunday-only business-day calendar; it does not account for
  market holidays.

## Note on this build

This project was generated with all source files written out in full and
compiled/type-checked (including a manual runtime smoke test of the
reconciliation and SLA logic) in the authoring environment. Because that
environment's network access is restricted to a small allowlist that does
not include Maven Central, `mvn clean install` itself was **not** run
end-to-end there - so please run it once locally to pull down
OpenCSV/H2/SnakeYAML/JUnit and confirm the full build + test suite passes
in your own environment before relying on it.
