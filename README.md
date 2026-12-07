<div align="center">

# Trade Reconciliation & Break Detection Engine

**Front-office vs. back-office trade reconciliation with two cross-checked engines, tolerance and split-fill matching, T+1 SLA aging, and an honest held-out evaluation.**

[![Build](https://github.com/HARDIK-WEB-OSS/trade-reconciliation-engine/actions/workflows/build.yml/badge.svg)](https://github.com/HARDIK-WEB-OSS/trade-reconciliation-engine/actions/workflows/build.yml)
![Java](https://img.shields.io/badge/Java-17%2B-orange?logo=openjdk)
![Maven](https://img.shields.io/badge/build-Maven-C71A36?logo=apachemaven)
![H2](https://img.shields.io/badge/SQL-H2%20%2F%20JDBC-1f6feb)
![Tests](https://img.shields.io/badge/tests-50%2F50%20passing-success)
![Data](https://img.shields.io/badge/data-100%25%20synthetic-lightgrey)

[What it does](#what-it-does) · [Architecture](#architecture) · [Results](#results) · [Quick start](#quick-start) · [Testing](#testing) · [Benchmark](#benchmark) · [Limitations](#known-limitations)

</div>

---

## What it does

Every trade has to show up the same way on both sides of the firm:

| Side | Source | Question it answers |
|---|---|---|
| **Front office** | Execution blotter (`trades_executed.csv`) | What did we trade? |
| **Back office** | Settlement / custody file (`trades_settled.csv`) | What actually settled? |

When the two disagree, that's a **break**. This engine finds breaks, works out what kind they are, ranks them by severity, flags trades that are past their T+1 settlement deadline, and writes a report for Ops.

```mermaid
flowchart LR
    FO["📄 Front office<br/>executed trades"] --> R{{"Reconcile"}}
    BO["📄 Back office<br/>settled trades"] --> R
    R --> OK["✅ Matched"]
    R --> BRK["⚠️ Breaks<br/>typed + severity"]
    BRK --> REP["📊 break_report.csv<br/>summary.txt"]
    BRK --> ALR["🚨 alert_log.txt<br/>(CRITICAL only)"]
```

### Break taxonomy

| Break type | Meaning | Severity |
|---|---|---|
| `MISSING_TRADE` | Executed, but not in the settlement file | 🔴 CRITICAL |
| `UNMATCHED_TRADE` | Settled, but no matching execution | 🔴 CRITICAL |
| `DUPLICATE_TRADE` | Same `tradeId` appears more than once on one side | 🔴 CRITICAL |
| `PRICE_MISMATCH` | Price outside tolerance | 🟠 HIGH |
| `QUANTITY_MISMATCH` | Quantity outside tolerance, or a partial/short allocation | 🟠 HIGH |
| `SIDE_MISMATCH` | BUY on one side, SELL on the other | 🟠 HIGH |
| `SETTLEMENT_DATE_MISMATCH` | Settlement dates differ | 🟡 MEDIUM |
| `AGING_BREACH` | Still `PENDING` more than T+1 business days after settlement date | 🟡 MEDIUM |

Severity rules live in one place, `BreakClassifier`, so both engines apply exactly the same mapping.

---

## Architecture

```mermaid
flowchart TD
    CFG[/"config.yaml"/] --> GEN["TradeGenerator<br/><i>seeded, breaks injected,<br/>ground truth recorded</i>"]
    GEN --> CSV[("trades_executed.csv<br/>trades_settled.csv")]
    USER[/"--executed / --settled<br/>your own files"/] -.-> CSV
    CSV --> RDR["TradeCsvReader<br/><i>strict header, file:line errors</i>"]

    RDR --> E1["ReconciliationEngineCollections<br/><i>Map-based outer join</i>"]
    RDR --> E2["ReconciliationEngineSQL<br/><i>H2: LEFT JOIN + UNION ALL</i>"]
    TOL["MatchingTolerance"] -.-> E1
    TOL -.-> E2

    E1 <== "must agree<br/>(else exit 3)" ==> E2

    E1 --> CLS["BreakClassifier<br/><i>severity</i>"]
    CLS --> AGG["AggregateMatcher<br/><i>N:1 fills · 1:N allocations · partials</i>"]
    AGG --> SLA["SlaAgingChecker<br/><i>T+1 aging</i>"]
    SLA --> MRG{{"Merged break list"}}

    MRG --> ALR["AlertLogger<br/>alert_log.txt"]
    MRG --> RPT["SummaryReportGenerator<br/>break_report.csv · summary.txt"]
    HO["HeldOutBreakGenerator<br/>+ HeldOutEvaluation"] --> RPT

    classDef engine fill:#1f6feb,color:#fff,stroke:#0b3d91
    classDef io fill:#f6f8fa,stroke:#8c959f
    class E1,E2 engine
    class CFG,CSV,USER,ALR,RPT io
```

More detail and design reasoning: [`docs/architecture.md`](docs/architecture.md).

### Key design decisions

<table>
<tr><td width="30%"><b>Two engines, one answer (maker–checker)</b></td>
<td>The Java collections engine and the H2/SQL engine are written separately and have to produce identical breaks, the same "four-eyes" control used on real trade-control desks. A jqwik property checks this on random inputs and tolerances. If the engines disagree, the run exits with code <code>3</code>.</td></tr>
<tr><td><b>Tolerance matching</b></td>
<td>Prices match when <code>|a − b| ≤ max(abs, max(|a|,|b|) × bps / 10 000)</code>. Both engines use exact decimal arithmetic (the SQL side multiplies instead of dividing), so they agree right at the boundary. With no <code>matching</code> section in the config, matching is exact.</td></tr>
<tr><td><b>Split-fill aggregation</b></td>
<td><code>AggregateMatcher</code> handles the rows the <code>tradeId</code> join left over. It groups them by <i>(client, security, side, settlement date)</i> and accepts a set of ≥ 2 rows whose quantities add up to the target and whose VWAP is within tolerance. It never pairs two single rows with different ids, because that's a reference break and has to stay visible.</td></tr>
<tr><td><b>Duplicates</b></td>
<td>Both engines raise a CRITICAL <code>DUPLICATE_TRADE</code> independently: the SQL engine through <code>GROUP BY … HAVING COUNT(*) &gt; 1</code>. Only the first occurrence is reconciled.</td></tr>
<tr><td><b>Reconcile what's on disk</b></td>
<td>Generated data is written to CSV and then <i>read back</i>, so the same code path also works on real files.</td></tr>
</table>

```yaml
matching:
  priceToleranceAbs: 0.01   # price units
  priceToleranceBps: 1      # bps of the larger price; the wider leg wins
  quantityTolerance: 0      # shares
```

---

## Results

> **⚠️ All data is synthetic.** Every number comes from `TradeGenerator` / `HeldOutBreakGenerator`. Nothing is fitted (the matcher is rule-based), so there's no train/test split.
> Default dataset: 600 base trades, seed 42 → 617 executed / 638 settled rows, 63 injected breaks.

### At a glance

| Metric | Value | Dataset |
|---|---|---|
| In-distribution recall / precision (type-level) | **63/63 · 0 FP** | 600 base trades |
| Same, across 500 seeds | 34,540 TP · 0 FN · 0 FP | 500 × 600 |
| Same, at scale | recall **99.2%** · precision **98.2%** | 1,000,000 base trades |
| **Held-out break types** (not designed for) | **60/140 = 42.9%** recall · 0 FP | 7 types × 20, seed 7 |
| Held-out, 6 types unchanged since first measured | 40/120 = 33.3% (unchanged) | same |
| Engines agree (incl. held-out set) | ✅ | — |
| Tests | 50/50 (35 example · 8 property · 7 held-out) | — |

### How to read these numbers

- **The in-distribution 100% is circular.** The generator injects exactly the break types the matcher looks for, so the score shows the two are consistent with each other, not that the matcher works on real data. 95% Wilson lower bound for 63/63: 94.3%.
- **Type-level scoring matters.** Trade-level scoring once reported 100% while hiding 3 false positives (aged trades also raised an unrecorded date mismatch). Precision under type-level scoring was 94.1%. That bug is fixed.
- **The held-out jump from 28.6% to 42.9% isn't a real improvement.** Duplicate detection was built on purpose, so that type moved into the in-distribution set and a new held-out type replaced it. The like-for-like figure is **33.3%, before and after**.
- **The held-out set isn't independent either.** Its break types were written by the same authors. Only breaks labelled by a real Ops team would give an unbiased number.

### Held-out break types

```mermaid
pie showData title Held-out detection (140 injected breaks)
    "Detected" : 60
    "Missed" : 80
```

| Held-out type | Detected | Reported as |
|---|:-:|---|
| `SECURITY_MISMATCH` (wrong instrument) | ❌ 0/20 | — |
| `ACCOUNT_MISMATCH` (wrong client) | ❌ 0/20 | — |
| `TRADE_DATE_MISMATCH` | ❌ 0/20 | — |
| `SETTLEMENT_FAILED` (`FAILED`, not `PENDING`) | ❌ 0/20 | — |
| `SETTLED_BEFORE_TRADE_DATE` | ✅ 20/20 | `SETTLEMENT_DATE_MISMATCH` only; the impossible date isn't named |
| `TRADE_ID_CORRUPTION` (transposed digits) | ✅ 20/20 | `MISSING_TRADE` + `UNMATCHED_TRADE`, never linked |
| `PRICE_DECIMAL_SHIFT` (×10) | ✅ 20/20 | `PRICE_MISMATCH` |

> **Biggest gap:** a wrong security or wrong account, arguably the costliest breaks here, passes straight through, because neither field is ever compared. `HeldOutEvaluationTest` pins these results. When a gap is closed on purpose, that type moves into `TradeGenerator` and a new held-out type takes its place.

### Realised break rate

| | Configured | Realised |
|---|---|---|
| Original code | 9% | 6.7% (40/600) |
| Now | 9% | 9.2% (55/600) |

---

## Quick start

**Requirements:** Java 17+, Maven on `PATH` (there's no Maven wrapper).

```bash
mvn clean install                                   # compile, test, build fat jar
java -jar target/trade-reconciliation-engine.jar    # generate data + reconcile + report
```

| Task | Command |
|---|---|
| Use another config | `java -jar target/trade-reconciliation-engine.jar path/to/config.yaml` |
| Reconcile your own files (not scored) | `java -jar target/trade-reconciliation-engine.jar --executed executed.csv --settled settled.csv` |
| Tests only | `mvn test` |
| Benchmark, 1M trades (~5 min, ~3 GB heap) | `mvn -Pbench test-compile exec:exec` |
| Quicker benchmark | `mvn -Pbench test-compile exec:exec -Djmh.args="-wi 1 -i 2"` |

Windows PowerShell works the same with any Java 17+ (checked with Java 21.0.9):

```powershell
java -jar .\target\trade-reconciliation-engine.jar --executed .\executed.csv --settled .\settled.csv
```

### Input format

```
tradeId,clientId,securityId,side,quantity,price,tradeDate,settlementDate,settlementStatus
```

Dates are ISO-8601. `side` is `BUY`/`SELL` and `settlementStatus` is `SETTLED`/`PENDING`/`FAILED`; both are case-insensitive, and a UTF-8 BOM is accepted.

### Exit codes

| Code | Meaning |
|:-:|---|
| `0` | OK |
| `1` | Bad input or config (the message names the `file:line` or config key) |
| `3` | The collections and SQL engines disagreed |

### What a run does

```mermaid
flowchart LR
    S1["1 · Validate<br/>config.yaml"] --> S2["2 · Generate CSVs<br/>+ ground truth<br/><i>(skipped with --executed/--settled)</i>"]
    S2 --> S3["3 · Read CSVs<br/>back from disk"]
    S3 --> S4["4 · Reconcile,<br/>aggregate, age"]
    S4 --> S5["5 · Clear & write<br/>output/"]
    S5 --> S6["6 · Print summary<br/>+ held-out eval"]
```

Only `dataGeneration` is required in the config. Generated dates are relative to today. `alert_log.txt` is always written, even when there are no CRITICAL breaks.

### Sample output (`randomSeed: 42`)

```text
Generated 617 executed trades, 638 settled trades (63 with an injected break)
Both engines agree: true
Aggregate matcher resolved   22 split/partial groups

--- In-distribution accuracy vs. generator ground truth ---
  Trade-level: TP=63 FN=0 FP=0  recall=100.0% precision=100.0%
  Type-level:  TP=63 FN=0 FP=0  recall=100.0% precision=100.0%

--- Held-out break types (matcher NOT designed for these) ---
  Held-out trade-level recall: 60/140 = 42.9%
  False-positive trades on held-out set: 0
  SQL engine on held-out set: agrees
```

`output/break_report.csv`:

```csv
tradeId,breakType,severity,details
TRD000012,PRICE_MISMATCH,HIGH,Executed price=1523.40 vs settled price=1567.11
TRD000047,MISSING_TRADE,CRITICAL,Trade present in executed blotter but absent from settlement file
TRD000081,AGING_BREACH,MEDIUM,Trade still PENDING 4 business day(s) after settlementDate=2026-07-10 (T+1 SLA)
```

---

## Testing

**50 tests**: hand-built example tests, jqwik property tests, and held-out characterisation tests.

| Suite | # | Covers |
|---|:-:|---|
| `BreakDetectionTest` | 10 | Each break type on its own · no false positives on clean trades · engine parity, including a trade with several breaks |
| `ToleranceAndAggregationTest` | 14 | Duplicates in both engines · abs vs bps tolerance · inclusive boundary · N:1 fills at VWAP · 1:N allocations · partial fills · short allocations · no cross-id or cross-bucket matching |
| `ReconciliationPropertiesTest` | 8 | **jqwik:** engines agree on random inputs · a file reconciled against itself has no breaks · swapping the files only swaps MISSING/UNMATCHED · wider tolerance never adds breaks · tolerance boundary · every break names an input trade · split fills disappear after aggregation · ground truth recovered for any seed |
| `HeldOutEvaluationTest` | 7 | Pins the held-out results, including the known blind spots |
| `TradeCsvReaderTest` | 6 | Exact CSV round-trip · `file:line` errors · BOM and lowercase enums · CLI option validation |
| `EngineConfigTest` | 5 | Missing or out-of-range config keys named · optional sections default · alert log written with zero CRITICAL breaks |

---

## Benchmark

JMH, 1,000,000 synthetic base trades (1,024,381 executed / 1,055,575 settled rows, 115,819 injected breaks). Single fork, 3 × 5 s warmup, 5 × 10 s measured, `-Xmx3g`, OpenJDK 21, 12-core WSL2.

| Benchmark | Trades/s | ± (99.9%) |
|---|--:|--:|
| `collectionsEngine`: `tradeId` join + duplicate pass | 607,926 | 422,168 |
| `fullPipeline`: join + aggregate + SLA | **326,836** | 43,182 |
| `sqlEngine`: H2, including JDBC load | 47,337 | 2,828 |

- The SQL engine is about 13% slower than the previous version because rows now carry a sequence key plus a `tradeId` index so duplicates can be stored.
- The join-only numbers are noisy (about ±70%, most likely GC at 1M rows in a 3 GB heap).
- 🐢 → 🚀 The first-ever `fullPipeline` run measured **4,221 trades/s**: the subset search ran out of budget in dense buckets. A ±5% price-band prefilter plus a cap on subset size fixed it, and *raised* the number of matched groups at 100k trades (3,503 → 3,558), because the budget had been cutting off real matches.

---

## Project structure

```text
src/main/java/com/reconengine/
├── App.java                         # entry point, orchestrates the pipeline
├── config/          EngineConfig    # typed, validated wrapper over config.yaml
├── datagen/         TradeGenerator · HeldOutBreakGenerator · HeldOutBreakType · GeneratedDataSet
├── io/              TradeCsvReader
├── model/           Trade · Break · BreakType · Severity · Side · SettlementStatus
├── reconciliation/  ReconciliationEngineCollections · ReconciliationEngineSQL
│                    MatchingTolerance · AggregateMatcher · ReconciliationPipeline · BreakDetails
├── classification/  BreakClassifier
├── sla/             SlaAgingChecker
├── alerting/        AlertLogger
├── evaluation/      DetectionScore · HeldOutEvaluation
└── report/          SummaryReportGenerator

src/test/java/com/reconengine/       # 6 test suites + bench/ReconciliationBenchmark (JMH)
data/    generated input CSVs          output/  generated reports          docs/  architecture.md
```

## Tech stack

| Area | Choice |
|---|---|
| Language | Java 17+ (records, streams, `java.time`, pattern-matching `switch`) |
| Build | Maven, shaded fat jar |
| Data | [OpenCSV](http://opencsv.sourceforge.net/) · [H2](https://www.h2database.com/) in-memory via plain JDBC |
| Config | [SnakeYAML](https://bitbucket.org/snakeyaml/snakeyaml) |
| Logging | SLF4J (simple binding) |
| Testing | JUnit 5 · [jqwik](https://jqwik.net/) · [JMH](https://github.com/openjdk/jmh) |
| CI | GitHub Actions |

---

## Known limitations

| Area | Limitation |
|---|---|
| 🕳️ **Blind spots** | Security, account, trade date and settlement status are never compared. A settlement date before the trade date is reported only as a date mismatch. |
| 🔗 **Aggregation has no linking key** | Grouping is by (client, security, side, settlement date) plus quantity and VWAP. At 1M trades, 274 genuine MISSING/UNMATCHED breaks were matched away and 632 short allocations were grouped wrongly. Real feeds carry an order or block reference that would fix this. The ±5% fill-price band is an assumption. |
| 🧪 **No independent ground truth** | Both evaluation sets were written with the matcher in view. |
| 🎲 **Synthetic only** | No corporate actions, multi-leg or basket trades, FX settlement, or amendments and cancellations. |
| ⏱️ **Batch, not streaming** | Point-in-time comparison of two CSV snapshots. |
| 📏 **Illustrative severities** | Not calibrated against any regulatory or internal risk framework. |
| 📣 **Alerting is a stub** | Writes to a file and the console; nothing like PagerDuty, Slack or email is wired up. |
| 🔒 **No auth layer** | Local CLI only. |
| 📅 **Simple calendar** | T+1 aging skips weekends only, not market holidays. Single currency, single market. |

### Path to production

```mermaid
flowchart LR
    A["Today<br/>EOD CSV batch"] --> B["Streaming ingest<br/>Kafka"]
    B --> C["FIX drop-copy<br/>near real-time"]
    C --> D["Incremental matching<br/>inside the T+1 window"]
```

---

<details>
<summary><b>Build verification and the bugs found along the way (15)</b></summary>

<br/>

`mvn clean install` and `mvn test` pass (50/50) on OpenJDK 21 and Maven 3.8.7, starting from an empty local Maven repository. The only build warning is `system modules path not set in conjunction with -source 17`. It comes from Ubuntu's OpenJDK 21 package, which ships without `lib/ct.sym`, so `--release` isn't available there.

| # | Bug | How it was found / fixed |
|:-:|---|---|
| 1 | H2 has no `FULL OUTER JOIN` | Two `LEFT JOIN`s combined with `UNION ALL` |
| 2 | Generator marked clean trades `PENDING` at random | `PENDING` is now set only by the `AGING_BREACH` injection |
| 3 | Aged trades also shifted the settlement date → hidden FP | Found by switching to type-level scoring |
| 4 | SQL `DECIMAL(18,2)` rounded 4dp prices → missed breaks | jqwik parity property shrank it to one trade priced `0.001`; column is now `DECFLOAT` |
| 5 | `DB_CLOSE_DELAY=-1` kept every H2 database alive until JVM exit | Dropped on `close()`; `reconcile()` can be re-run |
| 6 | Partial-settlement rule used a bucket-wide VWAP | Any-seed property (seeds 2 and 15) |
| 7 | `AggregateMatcher` ran at ~4k trades/s at 1M | Price-band prefilter + subset-size cap |
| 8 | Pipeline wrote CSVs but never read them back | Now reconciles what's on disk; added `--executed/--settled` |
| 9 | Duplicate ids silently dropped (Java) / crashed (SQL) | Both raise `DUPLICATE_TRADE` |
| 10 | Engine disagreement exited with 0 | Now exits with 3 |
| 11 | Configured 9% break rate realised as 6.7% | Now 9.2% |
| 12 | Missing `sla` section caused a raw NPE; bad values passed silently | Config validated; errors name the key |
| 13 | Held-out evaluation crashed when `tradeCount < 140` | Uses its own minimum universe |
| 14 | `alert_log.txt` not written when there were no CRITICAL breaks | Always written |
| 15 | `commons-beanutils` 1.9.4 (CVE-2025-48734) via opencsv 5.9 | opencsv 5.12.0 / beanutils 1.11.0; plugins pinned |

**Not yet changed (outside project source):**
- The CI workflow uses `actions/checkout@v4` / `setup-java@v4` (node20). Current releases are `checkout@v7.0.1` / `setup-java@v6.3.0`.
- The `Dockerfile` copies `target/trade-reconciliation-engine.jar`, but `.dockerignore` excludes `target/`, so `docker build` currently fails. It also uses a floating tag. A multi-stage build with a pinned digest would fix both.
- There's no Maven wrapper (`mvnw`).

</details>

<details>
<summary><b>Development process</b></summary>

<br/>

This project was scaffolded with AI assistance (Claude) from a detailed technical spec. It was then built out in an iterative debug loop: running the real build, reading the actual stack traces and output numbers, and fixing what they showed, including the bugs listed above.

</details>
