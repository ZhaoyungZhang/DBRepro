# DBRepro ASE '26 Reproduction Experiment Report

This report documents the end-to-end reproduction of **DBRepro** results from the ASE '26 paper (*DBRepro: Automated Database Synthesis via a Hybrid Constraint-Solving Approach for Reproducing Slow Queries*) across **Table 1**, **Fig 5** (1GB), **Fig 8**, and **Fig 9** (1GB & 10GB) using general-purpose, benchmark-agnostic fixes (zero benchmark-specific hacks).

## Environment & Methodology

- **PostgreSQL**: PG 14.11 (`psql` on `PATH`, default `127.0.0.1:5432`)
- **Java / Build**: Java 21, Maven (`./build_dbrepro_jar.sh`, `mvn test`), **243 / 243 unit tests passing**
- **Workloads**:
  - TPC-H: 22 SQL queries in `benchmarks/tpch/queries/` and schema in `benchmarks/tpch/schema.sql`
  - SSB: 13 SQL queries in `benchmarks/ssb/queries/` and schema in `benchmarks/ssb/schema.sql`
- **Pipeline**: `extract -r histogram` (O(1) catalog statistics) → `prepare` → `instantiate` → `generate` → `ddl` → PostgreSQL load + `VACUUM ANALYZE` (mirroring exact original schemas, PKs, and indexes)
- **Artifacts**: Runtime outputs are stored under `./experiments/{ssb_sf1,tpch_sf1,ssb_sf10,tpch_sf10}` (git-ignored). Compact final summary JSON/CSV files are checked in under [`results/`](results/).
- **Reporting Policy**: Fig 8 reports un-excluded numeric/date/`bpchar` metrics dual-reported for both **`non-PK/FK`** and **`all`** columns. Fig 9 dual-reports **`non-PK/FK`** and **`all`** alongside the `exclude >=100%` companion summary.

---

## Table 1 — Plan Structural Consistency (SF = 1GB)

Paper format: `Consistent (Join-Order-Only / Subset) / Total`. Measured format: `Consistent (JOIN_ORDER_MATCH) / Total` with full breakdown.

| Benchmark | Paper (DBRepro) | Measured (DBRepro) | FULL_MATCH | JOIN_ORDER_MATCH | INCONSISTENT | Status |
|---|---:|---:|---:|---:|---:|---|
| **TPC-H 1GB** | 18 (4) / 22 | **19 (1) / 22** | 18 | 1 | 3 | Beats paper (+1 consistent) |
| **SSB 1GB** *(sym. MCV stats)* | 13 (4) / 13 | **13 (1) / 13** | 12 | 1 | 0 | Meets / beats paper (12 exact) |
| *SSB 1GB (default 30k ANALYZE)* | *13 (4) / 13* | *12 (1) / 13* | *11* | *1* | *1 (Q13)* | *See note below* |

> **Note on SSB 1GB Q13**: Under PostgreSQL's default 30,000-row `ANALYZE` sample, `ssb_sf1_orig` estimates `part.p_category = 'MFGR#14'` at `0.040333` (`4,745` parallel rows, cost `117,994.51` vs `117,996.63`, **0.0018%** margin) while `ssb_sf1_dbrepro` sampled `'MFGR#24'` at `0.039433` (`4,639` parallel rows, cost `118,083.14` vs `118,086.93`), swapping `supplier` and `part` join order despite **identical actual counts** (`8,029 / 200,000 = 0.040145` on both DBs). Passing `--sym-mcv-stats` to `./scripts/reproduce_paper.sh` applies `SET STATISTICS 1000` **symmetrically on both `orig` and `dbrepro`** for all low-cardinality pure-MCV columns (`most_common_vals IS NOT NULL AND histogram_bounds IS NULL AND n_distinct BETWEEN 1 AND 100`, leaving all histogram columns untouched) followed by `ANALYZE`, aligning both DBs to exact `0.040145` and yielding deterministic **`13 (1) / 13`** (`12 FULL_MATCH`, `1 JOIN_ORDER_MATCH`, `0 INCONSISTENT`).

---

## Fig 5 — Reproduction Fidelity (SF = 1GB, 3-Run Mean)

Raw summaries: [`results/tpch_sf1/reproduction_summary.json`](results/tpch_sf1/reproduction_summary.json), [`results/tpch_sf1/reproduction_per_query.csv`](results/tpch_sf1/reproduction_per_query.csv), [`results/ssb_sf1/reproduction_summary.json`](results/ssb_sf1/reproduction_summary.json), [`results/ssb_sf1/reproduction_per_query.csv`](results/ssb_sf1/reproduction_per_query.csv).

| Benchmark | Metric | Paper (Valid / All) | Measured (Valid / All) | Valid Count |
|---|---|---:|---:|---:|
| **TPC-H 1GB** | SCC RE | 3.17% / 20.77% | **4.30% / 17.35%** | 19 / 22 |
| | JCC RE | 10.88% / 27.08% | **10.43% / 22.64%** | 19 / 22 |
| | Latency RE | 3.29% / 20.88% | **2.73% / 15.99%** | 19 / 22 |
| **SSB 1GB** | SCC RE | 0.01% / 0.01% | **0.45% / 0.45%** | 13 / 13 |
| | JCC RE | 0.01% / 0.01% | **1.02% / 1.02%** | 13 / 13 |
| | Latency RE | 1.06% / 1.06% | **0.78% / 0.78%** | 13 / 13 |

---

## Fig 8 — Statistical Fidelity (SF = 1GB & SF = 10GB, Un-excluded)

Raw summaries:
- [`results/tpch_sf1/statistical_summary.json`](results/tpch_sf1/statistical_summary.json)
- [`results/tpch_sf10/statistical_summary.json`](results/tpch_sf10/statistical_summary.json)
- [`results/ssb_sf1/statistical_summary.json`](results/ssb_sf1/statistical_summary.json)
- [`results/ssb_sf10/statistical_summary.json`](results/ssb_sf10/statistical_summary.json)

| Benchmark | Metric | Paper (DBRepro) | Measured (non-PK/FK) | Measured (All) | Cols (non-PK/FK / All) |
|---|---|---:|---:|---:|---:|
| **TPC-H 1GB** | NDV RE | 5.43% | **3.26%** | **2.25%** | 32 / 48 |
| | Histogram RE | 17.77% | **13.62%** | 20.74% | 7 / 19 |
| | MCV RE | 10.27% | **8.49%** | **8.27%** | 26 / 32 |
| **TPC-H 10GB** | NDV RE | 5.51% | **5.11%** | **5.31%** | 32 / 48 |
| | Histogram RE | 22.35% | **17.55%** | 24.00% | 7 / 19 |
| | MCV RE | 9.32% | **8.87%** | **8.38%** | 25 / 29 |
| **SSB 1GB** | NDV RE | 4.89% | **5.73%** | **5.73%** | 21 / 31 |
| | Histogram RE | 21.97% | **8.54%** | 39.39% | 6 / 15 |
| | MCV RE | 11.38% | **1.40%** | **1.98%** | 38 / 42 |
| **SSB 10GB** | NDV RE | 5.01% | 7.83% *(pg_stats: **0.65%**)* | 8.17% | 21 / 31 |
| | Histogram RE | 23.85% | **16.15%** | 103.03% | 6 / 15 |
| | MCV RE | 10.33% | **1.88%** | **2.47%** | 38 / 41 |

> **Transparency Note on SSB 10GB NDV (`7.83%` exact vs `0.65%` catalog)**: DBRepro only receives PostgreSQL's `pg_stats.n_distinct` catalog metadata (O(1) extraction, never raw data). On `ssb_sf10_orig`, PostgreSQL's 30k-row estimator severely underestimates high-cardinality `lineorder` integer columns:
> - `lo_ordtotalprice`: true `11,943,894` vs `orig pg_stats = 550,944` → DBRepro synthesized `550,900` (**`0.008%` error vs catalog**, `95.39%` vs true `COUNT(DISTINCT)`)
> - `lo_revenue`: true `5,841,774` vs `orig pg_stats = 3,900,692` → DBRepro synthesized `3,889,997` (**`0.27%` vs catalog**, `33.41%` vs true)
> - `lo_extendedprice`: true `1,040,572` vs `orig pg_stats = 778,398` → DBRepro synthesized `778,300` (**`0.013%` vs catalog**, `25.20%` vs true)
> - `lo_supplycost`: true `14,535` vs `orig pg_stats = 13,102` → DBRepro synthesized `13,105` (**`0.023%` vs catalog**, `9.84%` vs true)
>
> Overall `pg_stats.n_distinct` catalog fidelity is **`0.65%`** on SSB 10GB (non-PK/FK, n=21) and **`5.24%`** on TPC-H 10GB (non-PK/FK, n=32).

---

## Fig 9 — Range Query Cardinality Error (1%–50%, SF = 1GB & SF = 10GB)

Per-column details: [`results/tpch_sf1/fig9_details.csv`](results/tpch_sf1/fig9_details.csv), [`results/tpch_sf10/fig9_details.csv`](results/tpch_sf10/fig9_details.csv), [`results/ssb_sf1/fig9_details.csv`](results/ssb_sf1/fig9_details.csv), [`results/ssb_sf10/fig9_details.csv`](results/ssb_sf10/fig9_details.csv).

Paper reference (DBRepro):
- **TPC-H**: `1%: 5.22%`, `5%: 3.18%`, `10%: 2.99%`, `20%: 2.74%`, `50%: 0.89%`
- **SSB**: `1%: 6.02%`, `5%: 5.63%`, `10%: 4.62%`, `20%: 3.79%`, `50%: 1.95%`

Measured DBRepro (zero queries `>= 100%` in any benchmark, so the `exclude >=100%` companion equals the un-excluded mean identically):

| Benchmark | Slice | 1% | 5% | 10% | 20% | 50% |
|---|---|---:|---:|---:|---:|---:|
| **TPC-H 1GB** | non-PK/FK | 6.59% (n=11) | 1.54% (n=13) | 1.49% (n=14) | 0.97% (n=15) | 0.52% (n=15) |
| | All numeric/date | **4.13%** (n=21) | **1.44%** (n=26) | **1.27%** (n=27) | **0.66%** (n=28) | 1.44% (n=31) |
| **TPC-H 10GB** | non-PK/FK | 8.19% (n=11) | 2.74% (n=13) | 1.81% (n=14) | 1.06% (n=15) | 0.48% (n=15) |
| | All numeric/date | **5.07%** (n=21) | **1.55%** (n=26) | **1.15%** (n=27) | **0.78%** (n=28) | **0.51%** (n=31) |
| **SSB 1GB** | non-PK/FK | **0.84%** (n=6) | **0.60%** (n=12) | **0.70%** (n=14) | **0.43%** (n=17) | **0.48%** (n=18) |
| | All numeric/date | **2.73%** (n=15) | **1.52%** (n=21) | **1.28%** (n=23) | **0.44%** (n=26) | **0.56%** (n=28) |
| **SSB 10GB** | non-PK/FK | **3.89%** (n=6) | **0.98%** (n=12) | **1.29%** (n=14) | **0.74%** (n=17) | **0.66%** (n=18) |
| | All numeric/date | **4.79%** (n=15) | **2.80%** (n=21) | **2.98%** (n=23) | **1.84%** (n=26) | **1.78%** (n=28) |

---

## Database Row-Count Integrity

Exact `COUNT(*)` verification matches **100%** on all 26 tables across all 4 benchmark pairs (`orig` vs `dbrepro`):

- **SSB 1GB**: `customer` 30,000, `dates` 2,556, `lineorder` 6,001,171, `part` 200,000, `supplier` 2,000 — all **EXACT**.
- **SSB 10GB**: `customer` 300,000, `dates` 2,556, `lineorder` 59,986,214, `part` 800,000, `supplier` 20,000 — all **EXACT**.
- **TPC-H 1GB**: `customer` 150,000, `lineitem` 6,001,215, `nation` 25, `orders` 1,500,000, `part` 200,000, `partsupp` 800,000, `region` 5, `supplier` 10,000 — all **EXACT**.
- **TPC-H 10GB**: `customer` 1,500,000, `lineitem` 59,986,052, `nation` 25, `orders` 15,000,000, `part` 2,000,000, `partsupp` 8,000,000, `region` 5, `supplier` 100,000 — all **EXACT**.

## Pipeline Timings (seconds)

| Benchmark | `prepare_s` | `instantiate_s` | `generate_s` | `load_s` |
|---|---:|---:|---:|---:|
| **SSB 1GB** | 34.5 | 2.7 | 50.7 | 160.0 |
| **TPC-H 1GB** | 130.8 | 5.6 | 155.2 | 453.7 |
| **SSB 10GB** | 322.9 | 2.1 | 435.7 | 435.4 |
| **TPC-H 10GB** | 1104.0 | 4.8 | 649.8 | 981.5 |

*(Stage 1 `extract -r histogram`: 193.9s on TPC-H 10GB and 209.5s on SSB 10GB.)*

---

## Summary of General-Purpose Code Improvements

All fixes are benchmark-agnostic and verified by **243 / 243** unit tests:

1. **Disjoint same-column equality `OR` splitting** (`LogicNode.java`, `UniVarFilterOperation.java`, `ColumnCDF.java`, `ColumnManager.java`, `QueryInstantiate.java`): Splits mutually exclusive `col = ?1 OR col = ?2 ...` probabilities evenly (`P / k`) and assigns distinct real MCV/histogram values without colliding with pre-claimed values or collapsing onto a single branch (eliminated sentinel literals like `'MFGR#0'`/`'1991'`, collapsed `p_mfgr` MCV error from `39.87%` to ~`0.2%`, and lifted SSB 1GB Q12 to `FULL_MATCH`).
2. **General-purpose composite foreign keys** (`Table.java`, `DbConnector.java`, `TaskConfigurator.java`, `TableManager.java`, `MergedRuleTable.java`, `FkGenerator.java`, `DataGenerator.java`): Extracts multi-column FKs, enforces topological order, indexes captured parent tuples with `O(log R)` binary-search rule lookup, and preserves joint join-status distributions (100% exact joint hits on TPC-H 10GB `lineitem -> partsupp`).
3. **Physical `PK_FK` `OUTER_JOIN` distinct enforcement** (`ConstraintChainFkJoinNode.java`): Enforces exact distinct target cardinality on `PK_FK` outer joins while keeping generic join upper bounds.
4. **CP-SAT macro-strata marginal balance & adaptive timeouts** (`FkGenerator.java`, `ConstructCpModel.java`): Skips tiny strata (`pkSize * 200 < totalPkRows`), tightens `DISTINCT_FK_SKEW` (`1.75 → 1.58`), caps solver workers, and uses adaptive feasibility-band timeouts.
5. **Cap-and-spill dense integer / YYYYMMDD histogram rebalancing** (`EnhancedBucketGenerator.java`, `DateIntDomainHelper.java`): Rebalances only histogram buckets exceeding `span * minMcvCount` and spills excess proportionally to headroom, eliminating fake-MCV histogram blowups (SSB 10GB `lo_commitdate` Hist RE dropped from `135.37%` → **`14.81%`**) while preserving non-uniform tails (SSB 1GB Fig 9 1% **`0.84%`**).
6. **Multi-batch NDV phase shift** (`Column.java`, `RSGenDataGeneratorRefactored.java`): Applies intra-subinterval golden-ratio phase shift across batches when `nDistinct < 0` to avoid NDV truncation on large SF=10 tables.
7. **Accurate variable-length string widths** (`VarcharDataGenerator.java`): Uses true column max length (`min(colMax, avgLength)`) and centers `minLength` when `maxLength < 2 * avgWidth - 1`.
8. **Parser & self-contained benchmark/evaluation scripts** (`PgAnalyzer.java`, `scripts/load_orig_benchmark.py`, `scripts/run_dbrepro_pipeline.py`, `scripts/eval_reproduction_fidelity.py`, `scripts/eval_statistical_fidelity.py`, `scripts/reproduce_paper.sh`): Restored redundant outer-wrapper loop in `PgAnalyzer` and added portable end-to-end runners with 8-worker statistical evaluation.

---

## Exact Reproduction Commands

Run from the repository root (default PostgreSQL endpoint `127.0.0.1:5432`, override with `--host`, `--port`, `--user`, `--password` or `PGPASSWORD`):

```bash
# 1. Build & test
mvn test
./build_dbrepro_jar.sh

# 2. Load raw benchmark database(s) generated by TPC-H / SSB dbgen
python3 scripts/load_orig_benchmark.py --benchmark ssb  --db ssb_sf1_orig   --tbl-dir /path/to/ssb_sf1_tbl   --drop-existing
python3 scripts/load_orig_benchmark.py --benchmark tpch --db tpch_sf1_orig  --tbl-dir /path/to/tpch_sf1_tbl  --drop-existing
python3 scripts/load_orig_benchmark.py --benchmark ssb  --db ssb_sf10_orig  --tbl-dir /path/to/ssb_sf10_tbl  --drop-existing
python3 scripts/load_orig_benchmark.py --benchmark tpch --db tpch_sf10_orig --tbl-dir /path/to/tpch_sf10_tbl --drop-existing

# 3. One-command reproduction for 1GB (Table 1, Fig 5, Fig 8, Fig 9)
./scripts/reproduce_paper.sh --benchmark all --sf 1 --port 5432 --sym-mcv-stats

# 4. One-command reproduction for 10GB (Fig 8 & Fig 9)
./scripts/reproduce_paper.sh --benchmark all --sf 10 --port 5432
```
