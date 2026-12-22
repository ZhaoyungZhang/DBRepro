#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$REPO_ROOT"

BENCHMARK="all"
SF="1"
HOST="127.0.0.1"
PORT="5432"
USER="postgres"
PASSWORD="${PGPASSWORD:-postgres}"
PSQL_BIN="$(command -v psql || echo psql)"
WORK_DIR="${REPO_ROOT}/experiments"
HEAP=""
STEP_SIZE="7000000"
RUNS="3"
SYM_MCV_STATS=0
SKIP_BUILD=0
ORIG_DB_OVERRIDE=""
SYN_DB_OVERRIDE=""

usage() {
  cat <<'EOF'
Usage: ./scripts/reproduce_paper.sh [options]

End-to-end runner for reproducing DBRepro ASE '26 evaluation results on PostgreSQL.
Assumes the original benchmark database(s) (<bench>_sf<sf>_orig) are already loaded
(see scripts/load_orig_benchmark.py).

Options:
  --benchmark ssb|tpch|all   Benchmark(s) to run (default: all)
  --sf 1|10|all              Scale factor(s) to run (default: 1)
  --host HOST                PostgreSQL host (default: 127.0.0.1)
  --port PORT                PostgreSQL port (default: 5432)
  --user USER                PostgreSQL user (default: postgres)
  --password PWD             PostgreSQL password (default: $PGPASSWORD or postgres)
  --psql PATH                Path to psql binary (default: psql on PATH)
  --work-dir DIR             Output directory for run artifacts (default: ./experiments)
  --heap SIZE                JVM heap override (default: 16g for SF=1, 32g for SF=10)
  --step-size N              Row batch size for generation (default: 7000000)
  --runs N                   EXPLAIN ANALYZE repetitions for SF=1 (default: 3)
  --sym-mcv-stats            Apply symmetric STATISTICS 1000 + ANALYZE on low-NDV pure-MCV
                             columns on both orig and syn DBs before SF=1 evaluation
  --orig-db NAME             Override original DB name (single benchmark & sf only)
  --syn-db NAME              Override synthetic DB name (single benchmark & sf only)
  --skip-build               Skip auto-building target/DBRepro-1.0.0.jar
  -h, --help                 Show this help message and exit
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --benchmark) BENCHMARK="$2"; shift 2 ;;
    --sf) SF="$2"; shift 2 ;;
    --host) HOST="$2"; shift 2 ;;
    --port) PORT="$2"; shift 2 ;;
    --user) USER="$2"; shift 2 ;;
    --password) PASSWORD="$2"; shift 2 ;;
    --psql) PSQL_BIN="$2"; shift 2 ;;
    --work-dir) WORK_DIR="$2"; shift 2 ;;
    --heap) HEAP="$2"; shift 2 ;;
    --step-size) STEP_SIZE="$2"; shift 2 ;;
    --runs) RUNS="$2"; shift 2 ;;
    --sym-mcv-stats) SYM_MCV_STATS=1; shift ;;
    --orig-db) ORIG_DB_OVERRIDE="$2"; shift 2 ;;
    --syn-db) SYN_DB_OVERRIDE="$2"; shift 2 ;;
    --skip-build) SKIP_BUILD=1; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "Unknown option: $1" >&2; usage; exit 1 ;;
  esac
done

case "$BENCHMARK" in
  ssb) BENCHMARKS=("ssb") ;;
  tpch) BENCHMARKS=("tpch") ;;
  all) BENCHMARKS=("ssb" "tpch") ;;
  *) echo "Invalid --benchmark: $BENCHMARK (expected ssb, tpch, or all)" >&2; exit 1 ;;
esac

case "$SF" in
  1) SFS=("1") ;;
  10) SFS=("10") ;;
  all) SFS=("1" "10") ;;
  *) echo "Invalid --sf: $SF (expected 1, 10, or all)" >&2; exit 1 ;;
esac

if [[ ( -n "$ORIG_DB_OVERRIDE" || -n "$SYN_DB_OVERRIDE" ) && ( ${#BENCHMARKS[@]} -ne 1 || ${#SFS[@]} -ne 1 ) ]]; then
  echo "Error: --orig-db / --syn-db can only be used with a single --benchmark and --sf." >&2
  exit 1
fi

for tool in java python3 "$PSQL_BIN"; do
  if ! command -v "$tool" >/dev/null 2>&1; then
    echo "Error: required tool not found: $tool" >&2
    exit 1
  fi
done

if [[ ! -f "${REPO_ROOT}/target/DBRepro-1.0.0.jar" && "$SKIP_BUILD" -eq 0 ]]; then
  echo "[BUILD] target/DBRepro-1.0.0.jar missing; running ./build_dbrepro_jar.sh"
  "${REPO_ROOT}/build_dbrepro_jar.sh"
elif [[ ! -f "${REPO_ROOT}/target/DBRepro-1.0.0.jar" ]]; then
  echo "Error: target/DBRepro-1.0.0.jar not found and --skip-build was set." >&2
  exit 1
fi

apply_sym_mcv_stats() {
  local db="$1"
  echo "[STAT] Applying symmetric pure-MCV STATISTICS 1000 + ANALYZE on ${db}"
  PGPASSWORD="$PASSWORD" "$PSQL_BIN" -h "$HOST" -p "$PORT" -U "$USER" -d "$db" \
    -v ON_ERROR_STOP=1 -P pager=off -c "
  DO \$\$
  DECLARE r record;
  BEGIN
    FOR r IN
      SELECT tablename, attname
      FROM pg_stats
      WHERE schemaname = 'public'
        AND most_common_vals IS NOT NULL
        AND histogram_bounds IS NULL
        AND n_distinct >= 1 AND n_distinct <= 100
      ORDER BY 1, 2
    LOOP
      EXECUTE format('ALTER TABLE public.%I ALTER COLUMN %I SET STATISTICS 1000', r.tablename, r.attname);
    END LOOP;
  END \$\$;
  ANALYZE;"
}

mkdir -p "$WORK_DIR"
export PGPASSWORD="$PASSWORD"

for sf in "${SFS[@]}"; do
  for bench in "${BENCHMARKS[@]}"; do
    orig_db="${ORIG_DB_OVERRIDE:-${bench}_sf${sf}_orig}"
    syn_db="${SYN_DB_OVERRIDE:-${bench}_sf${sf}_dbrepro}"
    queries_dir="${REPO_ROOT}/benchmarks/${bench}/queries"
    run_dir="${WORK_DIR}/${bench}_sf${sf}"
    heap_val="${HEAP:-$( [[ "$sf" -ge 10 ]] && echo "32g" || echo "16g" )}"

    echo "================================================================"
    echo "[RUN] ${bench} SF=${sf} (${orig_db} -> ${syn_db}, heap=${heap_val})"
    echo "================================================================"

    pipeline_args=(
      --benchmark "$bench" --sf "$sf"
      --orig-db "$orig_db" --syn-db "$syn_db"
      --queries-dir "$queries_dir"
      --work-dir "$run_dir"
      --host "$HOST" --port "$PORT" --user "$USER" --password "$PASSWORD"
      --psql "$PSQL_BIN"
      --from-stage 1 --heap "$heap_val" --step-size "$STEP_SIZE"
      --cp-timeout-seconds 600.0
    )
    if [[ "$sf" -ge 10 ]]; then
      pipeline_args+=(--skip-cluster --skip-fk-check)
    fi

    python3 "${REPO_ROOT}/scripts/run_dbrepro_pipeline.py" "${pipeline_args[@]}"

    if [[ "$sf" -eq 1 ]]; then
      if [[ "$SYM_MCV_STATS" -eq 1 ]]; then
        apply_sym_mcv_stats "$orig_db"
        apply_sym_mcv_stats "$syn_db"
      fi
      python3 "${REPO_ROOT}/scripts/eval_reproduction_fidelity.py" \
        --orig-db "$orig_db" --syn-db "$syn_db" \
        --orig-queries-dir "$queries_dir" \
        --inst-queries-dir "${run_dir}/queries" \
        --out-dir "${run_dir}/eval_repro" \
        --host "$HOST" --port "$PORT" --user "$USER" --password "$PASSWORD" \
        --psql "$PSQL_BIN" --runs "$RUNS"
    fi

    python3 "${REPO_ROOT}/scripts/eval_statistical_fidelity.py" \
      --orig-db "$orig_db" --syn-db "$syn_db" \
      --out-dir "${run_dir}/eval_stats" \
      --orig-stats "${run_dir}/enhanced_column_statistics.json" \
      --host "$HOST" --port "$PORT" --user "$USER" --password "$PASSWORD"
  done
done

echo "================================================================"
echo "[SUMMARY] Reproduction outputs under ${WORK_DIR}"
echo "================================================================"
python3 - "$WORK_DIR" <<'PY'
import json, sys
from pathlib import Path

work_dir = Path(sys.argv[1])
for run_dir in sorted(p for p in work_dir.iterdir() if p.is_dir()):
    repro = run_dir / "eval_repro" / "reproduction_summary.json"
    stats = run_dir / "eval_stats" / "statistical_summary.json"
    if not repro.exists() and not stats.exists():
        continue
    print(f"--- {run_dir.name} ---")
    if repro.exists():
        d = json.loads(repro.read_text(encoding="utf-8"))
        print(
            f"  Table 1: {d['consistent']} ({d['join_order_match']}) / {d['total_queries']} "
            f"[FULL={d['full_match']}, JOIN_ORDER={d['join_order_match']}, INCONSISTENT={d['inconsistent']}]"
        )
        print(
            f"  Fig 5 (Valid/All): SCC={d['scc_re_valid_pct']}%/{d['scc_re_all_pct']}%, "
            f"JCC={d['jcc_re_valid_pct']}%/{d['jcc_re_all_pct']}%, "
            f"LAT={d['lat_re_valid_pct']}%/{d['lat_re_all_pct']}%"
        )
    if stats.exists():
        d = json.loads(stats.read_text(encoding="utf-8"))
        f8 = d["fig8"]
        print(
            f"  Fig 8: NDV(non-PK/FK)={f8['ndv_re_non_pk_fk_pct']}% (all {f8['ndv_re_pct']}%), "
            f"Hist(non-PK/FK)={f8['histogram_re_non_pk_fk_pct']}% (all {f8['histogram_re_pct']}%), "
            f"MCV(all)={f8['mcv_re_pct']}% (non-PK/FK {f8['mcv_re_non_pk_fk_pct']}%)"
        )
        f9_npk = ", ".join(f"{k}:{v['mean_pct']}%" for k, v in d["fig9"]["summary_non_pk_fk"].items())
        f9_all = ", ".join(f"{k}:{v['mean_pct']}%" for k, v in d["fig9"]["summary"].items())
        print(f"  Fig 9 non-PK/FK: [{f9_npk}]")
        print(f"  Fig 9 all:       [{f9_all}]")
PY
