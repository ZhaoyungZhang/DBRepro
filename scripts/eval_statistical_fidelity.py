#!/usr/bin/env python3
"""
Evaluate DBRepro statistical fidelity (Fig 8 & Fig 9):
  - Fig 8: NDV relative error (exact COUNT(DISTINCT)), Histogram relative error, MCV error
  - Fig 9: Range query relative cardinality error at 1%, 5%, 10%, 20%, 50% selectivities

Self-contained implementation matching the ASE '26 DBRepro statistical fidelity definitions.
"""

from __future__ import annotations

import argparse
import csv
import json
import os
import statistics
import subprocess
import sys
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from typing import Any

REPO_ROOT = Path(__file__).resolve().parent.parent
JAR_PATH = REPO_ROOT / "target" / "DBRepro-1.0.0.jar"
NUMERIC_TYPES = {"int4", "numeric", "date", "int8", "float4", "float8", "timestamp", "bpchar"}
RANGE_DATA_TYPES = (
    "integer", "bigint", "smallint", "numeric", "real", "double precision",
    "date", "timestamp", "timestamp without time zone",
)
SELECTIVITIES = [0.01, 0.05, 0.10, 0.20, 0.50]


def extract_stats(host: str, port: int, user: str, password: str, db: str, out_dir: Path, heap: str = "8g") -> dict[str, Any]:
    out_dir.mkdir(parents=True, exist_ok=True)
    stats_file = out_dir / "enhanced_column_statistics.json"
    cmd = [
        "java", f"-Xmx{heap}", "-jar", str(JAR_PATH),
        "extract", "-h", host, "-p", str(port), "-d", db,
        "-u", user, "-w", password, "-o", str(out_dir), "-r", "histogram",
    ]
    log_file = out_dir / f"extract_{db}.log"
    with open(log_file, "w", encoding="utf-8") as lf:
        proc = subprocess.run(cmd, cwd=REPO_ROOT, stdout=lf, stderr=subprocess.STDOUT, text=True)
    if proc.returncode != 0 or not stats_file.exists():
        raise RuntimeError(f"Stats extraction failed for {db} (rc={proc.returncode}), see {log_file}")
    return json.loads(stats_file.read_text(encoding="utf-8"))


def get_pk_fk_columns(conn) -> set[str]:
    """Return canonical lowercase 'public.<table>.<column>' for all PK and FK columns."""
    sql = """
    SELECT DISTINCT n.nspname || '.' || c.relname || '.' || a.attname
    FROM pg_constraint con
    JOIN pg_class c ON con.conrelid = c.oid
    JOIN pg_namespace n ON c.relnamespace = n.oid
    JOIN pg_attribute a ON a.attrelid = c.oid AND a.attnum = ANY(con.conkey)
    WHERE n.nspname = 'public'
      AND con.contype IN ('p', 'f')
      AND a.attnum > 0
      AND NOT a.attisdropped;
    """
    with conn.cursor() as cur:
        cur.execute(sql)
        return {row[0].lower() for row in cur.fetchall()}


def compute_fig8(
    orig_stats: dict,
    syn_stats: dict,
    db_params: dict[str, Any],
    pk_fk_cols: set[str],
    workers: int = 8,
) -> dict[str, Any]:
    import psycopg2

    # 1. NDV error (exact COUNT(DISTINCT)), parallelized across columns
    ndv_tasks = []
    for tbl, tinfo in sorted(orig_stats.items()):
        if tbl not in syn_stats:
            continue
        tbl_short = tbl.split(".")[-1]
        ocols = tinfo.get("columns", {})
        scols = syn_stats[tbl].get("columns", {})
        for col, cinfo in sorted(ocols.items()):
            if col not in scols:
                continue
            if cinfo.get("dataType") not in NUMERIC_TYPES:
                continue
            ndv_tasks.append((tbl_short, col, col.split(".")[-1], cinfo.get("dataType")))

    def _run_ndv(item):
        tbl_short, col, col_short, dtype = item
        co = psycopg2.connect(host=db_params["host"], port=db_params["port"], dbname=db_params["orig_db"],
                              user=db_params["user"], password=db_params["password"])
        cs = psycopg2.connect(host=db_params["host"], port=db_params["port"], dbname=db_params["syn_db"],
                              user=db_params["user"], password=db_params["password"])
        try:
            with co.cursor() as cuo, cs.cursor() as cus:
                cuo.execute(f"SELECT COUNT(DISTINCT {col_short}) FROM {tbl_short}")
                orig_d = int(cuo.fetchone()[0])
                cus.execute(f"SELECT COUNT(DISTINCT {col_short}) FROM {tbl_short}")
                syn_d = int(cus.fetchone()[0])
        finally:
            co.close()
            cs.close()
        if orig_d > 0 and syn_d >= 0:
            err = abs(syn_d - orig_d) / orig_d
            return {
                "column": col, "dataType": dtype,
                "is_pk_fk": col.lower() in pk_fk_cols,
                "orig_ndv": orig_d, "syn_ndv": syn_d, "rel_error_pct": round(err * 100, 4),
            }
        return None

    with ThreadPoolExecutor(max_workers=max(1, workers)) as ex:
        ndv_rows = [r for r in ex.map(_run_ndv, ndv_tasks) if r is not None]
    ndv_non_key = [r for r in ndv_rows if not r["is_pk_fk"]]
    ndv_mean_pct = statistics.mean(r["rel_error_pct"] for r in ndv_rows) if ndv_rows else 0.0
    ndv_non_key_pct = statistics.mean(r["rel_error_pct"] for r in ndv_non_key) if ndv_non_key else 0.0

    # 2. Histogram error
    hist_points = []
    hist_points_non_key = []
    hist_col_rows = []
    for tbl, tinfo in sorted(orig_stats.items()):
        if tbl not in syn_stats:
            continue
        ocols = tinfo.get("columns", {})
        scols = syn_stats[tbl].get("columns", {})
        for col, cinfo in sorted(ocols.items()):
            if col not in scols:
                continue
            if cinfo.get("dataType") not in NUMERIC_TYPES:
                continue
            oh = cinfo.get("histogramBounds") or []
            sh = scols[col].get("histogramBounds") or []
            if len(oh) < 3 or len(sh) < 3:
                continue
            is_pk_fk = col.lower() in pk_fk_cols
            min_len = min(len(oh), len(sh))
            col_errs = []
            for i in range(1, min_len - 1):
                try:
                    ov = float(oh[i])
                    sv = float(sh[i])
                    pv = float(oh[i - 1])
                    step = abs(ov - pv)
                    if step > 0:
                        e = min(abs(sv - ov) / step, 10.0)
                        col_errs.append(e)
                        hist_points.append(e)
                        if not is_pk_fk:
                            hist_points_non_key.append(e)
                except (ValueError, TypeError):
                    continue
            if col_errs:
                hist_col_rows.append({
                    "column": col, "dataType": cinfo.get("dataType"),
                    "is_pk_fk": is_pk_fk,
                    "points": len(col_errs),
                    "orig_range": f"{oh[0]}..{oh[-1]}",
                    "syn_range": f"{sh[0]}..{sh[-1]}",
                    "rel_error_pct": round(statistics.mean(col_errs) * 100, 4),
                })
    hist_non_key_cols = [r for r in hist_col_rows if not r["is_pk_fk"]]
    hist_mean_pct = statistics.mean(hist_points) * 100 if hist_points else 0.0
    hist_non_key_pct = statistics.mean(hist_points_non_key) * 100 if hist_points_non_key else 0.0

    # 3. MCV error (all MCV columns + non-PK/FK subset)
    mcv_rows = []
    for tbl, tinfo in sorted(orig_stats.items()):
        if tbl not in syn_stats:
            continue
        ocols = tinfo.get("columns", {})
        scols = syn_stats[tbl].get("columns", {})
        for col, cinfo in sorted(ocols.items()):
            if col not in scols:
                continue
            ov = cinfo.get("mostCommonValues") or []
            of = cinfo.get("mostCommonFrequencies") or []
            sv = scols[col].get("mostCommonValues") or []
            sf = scols[col].get("mostCommonFrequencies") or []
            if not ov or not sv:
                continue
            od = {ov[i]: of[i] for i in range(min(len(ov), len(of)))}
            sd = {sv[i]: sf[i] for i in range(min(len(sv), len(sf)))}
            if not od or not sd:
                continue
            common = set(od) & set(sd)
            err = sum(abs(od[k] - sd[k]) for k in common)
            err += sum(od[k] for k in set(od) - set(sd))
            err += sum(sd[k] for k in set(sd) - set(od))
            mcv_rows.append({
                "column": col, "is_pk_fk": col.lower() in pk_fk_cols,
                "orig_mcv": len(od), "syn_mcv": len(sd),
                "common": len(common), "rel_error_pct": round(err * 100, 4),
            })
    mcv_non_key = [r for r in mcv_rows if not r["is_pk_fk"]]
    mcv_mean_pct = statistics.mean(r["rel_error_pct"] for r in mcv_rows) if mcv_rows else 0.0
    mcv_non_key_pct = statistics.mean(r["rel_error_pct"] for r in mcv_non_key) if mcv_non_key else 0.0

    return {
        "ndv_re_pct": round(ndv_mean_pct, 2),
        "ndv_re_non_pk_fk_pct": round(ndv_non_key_pct, 2),
        "histogram_re_pct": round(hist_mean_pct, 2),
        "histogram_re_non_pk_fk_pct": round(hist_non_key_pct, 2),
        "mcv_re_pct": round(mcv_mean_pct, 2),
        "mcv_re_non_pk_fk_pct": round(mcv_non_key_pct, 2),
        "ndv_columns_compared": len(ndv_rows),
        "ndv_non_pk_fk_columns_compared": len(ndv_non_key),
        "histogram_columns_compared": len(hist_col_rows),
        "histogram_non_pk_fk_columns_compared": len(hist_non_key_cols),
        "mcv_columns_compared": len(mcv_rows),
        "mcv_non_pk_fk_columns_compared": len(mcv_non_key),
        "ndv_details": sorted(ndv_rows, key=lambda r: -r["rel_error_pct"]),
        "histogram_details": sorted(hist_col_rows, key=lambda r: -r["rel_error_pct"]),
        "mcv_details": sorted(mcv_rows, key=lambda r: -r["rel_error_pct"]),
    }


def _summarize_range_rows(rows: list[dict[str, Any]]) -> dict[str, Any]:
    summary = {}
    for sel in SELECTIVITIES:
        key = f"{int(sel*100)}%"
        vals = [r["rel_error_pct"] for r in rows if r["selectivity_pct"] == key]
        summary[key] = {
            "count": len(vals),
            "mean_pct": round(statistics.mean(vals), 2) if vals else 0.0,
            "std_pct": round(statistics.stdev(vals), 2) if len(vals) > 1 else 0.0,
            "min_pct": round(min(vals), 2) if vals else 0.0,
            "max_pct": round(max(vals), 2) if vals else 0.0,
        }
    return summary


def compute_fig9(db_params: dict[str, Any], pk_fk_cols: set[str], workers: int = 8) -> dict[str, Any]:
    import psycopg2

    conn_meta = psycopg2.connect(host=db_params["host"], port=db_params["port"], dbname=db_params["orig_db"],
                                 user=db_params["user"], password=db_params["password"])
    try:
        with conn_meta.cursor() as co:
            co.execute(
                """
                SELECT t.table_name, c.column_name, c.data_type
                FROM information_schema.tables t
                JOIN information_schema.columns c ON t.table_name = c.table_name AND t.table_schema = c.table_schema
                WHERE t.table_schema = 'public'
                  AND t.table_type = 'BASE TABLE'
                  AND c.data_type = ANY(%s)
                ORDER BY t.table_name, c.ordinal_position;
                """,
                (list(RANGE_DATA_TYPES),),
            )
            cols = co.fetchall()
    finally:
        conn_meta.close()

    def _run_range(item):
        tbl, col, dtype = item
        is_pk_fk = f"public.{tbl}.{col}".lower() in pk_fk_cols
        co = psycopg2.connect(host=db_params["host"], port=db_params["port"], dbname=db_params["orig_db"],
                              user=db_params["user"], password=db_params["password"])
        cs = psycopg2.connect(host=db_params["host"], port=db_params["port"], dbname=db_params["syn_db"],
                              user=db_params["user"], password=db_params["password"])
        rows = []
        try:
            with co.cursor() as cuo, cs.cursor() as cus:
                pct_exprs = ", ".join(
                    f"percentile_disc({s}) WITHIN GROUP (ORDER BY {col}) AS p{int(s*100):02d}"
                    for s in SELECTIVITIES
                )
                cuo.execute(f"SELECT {pct_exprs} FROM {tbl} WHERE {col} IS NOT NULL")
                pcts = cuo.fetchone()
                if not pcts:
                    return rows
                valid = [(sel, th) for sel, th in zip(SELECTIVITIES, pcts) if th is not None]
                if not valid:
                    return rows
                filter_exprs = ", ".join(f"COUNT(*) FILTER (WHERE {col} < %s)" for _ in valid)
                params = [th for _, th in valid]
                cuo.execute(f"SELECT {filter_exprs} FROM {tbl}", params)
                orig_counts = cuo.fetchone()
                cus.execute(f"SELECT {filter_exprs} FROM {tbl}", params)
                syn_counts = cus.fetchone()
                for (sel, threshold), oc, sc in zip(valid, orig_counts, syn_counts):
                    oc = int(oc)
                    sc = int(sc)
                    if oc == 0 or sc == 0:
                        continue
                    re_raw = abs(oc - sc) / oc
                    re_cap = min(re_raw, 1.0)
                    rows.append({
                        "table": tbl, "column": col, "data_type": dtype,
                        "is_pk_fk": is_pk_fk,
                        "selectivity_pct": f"{int(sel*100)}%",
                        "threshold": str(threshold),
                        "orig_count": oc, "syn_count": sc,
                        "rel_error_pct": round(re_cap * 100, 4),
                        "rel_error_raw_pct": round(re_raw * 100, 4),
                    })
        finally:
            co.close()
            cs.close()
        return rows

    all_rows = []
    with ThreadPoolExecutor(max_workers=max(1, workers)) as ex:
        for chunk in ex.map(_run_range, cols):
            all_rows.extend(chunk)

    non_key_rows = [r for r in all_rows if not r["is_pk_fk"]]
    all_excl100 = [r for r in all_rows if r["rel_error_raw_pct"] < 100.0]
    non_key_excl100 = [r for r in non_key_rows if r["rel_error_raw_pct"] < 100.0]
    return {
        "summary": _summarize_range_rows(all_rows),
        "summary_non_pk_fk": _summarize_range_rows(non_key_rows),
        "summary_exclude_100": _summarize_range_rows(all_excl100),
        "summary_non_pk_fk_exclude_100": _summarize_range_rows(non_key_excl100),
        "details": sorted(all_rows, key=lambda r: -r["rel_error_pct"]),
    }


def main() -> int:
    ap = argparse.ArgumentParser(description="Evaluate statistical fidelity (Fig 8 & Fig 9)")
    ap.add_argument("--orig-db", required=True)
    ap.add_argument("--syn-db", required=True)
    ap.add_argument("--out-dir", required=True)
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--port", type=int, default=5432)
    ap.add_argument("--user", default="postgres")
    ap.add_argument("--password", default=os.environ.get("PGPASSWORD", "postgres"))
    ap.add_argument("--orig-stats", help="Optional path to pre-extracted orig enhanced_column_statistics.json")
    ap.add_argument("--syn-stats", help="Optional path to pre-extracted syn enhanced_column_statistics.json")
    ap.add_argument("--heap", default="8g")
    args = ap.parse_args()

    import psycopg2

    out_dir = Path(args.out_dir).resolve()
    out_dir.mkdir(parents=True, exist_ok=True)

    if args.orig_stats and Path(args.orig_stats).exists():
        orig_stats = json.loads(Path(args.orig_stats).read_text(encoding="utf-8"))
    else:
        orig_stats = extract_stats(args.host, args.port, args.user, args.password, args.orig_db, out_dir / "orig_stats", args.heap)

    if args.syn_stats and Path(args.syn_stats).exists():
        syn_stats = json.loads(Path(args.syn_stats).read_text(encoding="utf-8"))
    else:
        syn_stats = extract_stats(args.host, args.port, args.user, args.password, args.syn_db, out_dir / "syn_stats", args.heap)

    conn_orig = psycopg2.connect(host=args.host, port=args.port, dbname=args.orig_db, user=args.user, password=args.password)
    try:
        pk_fk_cols = get_pk_fk_columns(conn_orig)
    finally:
        conn_orig.close()
    db_params = {
        "host": args.host, "port": args.port, "user": args.user, "password": args.password,
        "orig_db": args.orig_db, "syn_db": args.syn_db,
    }
    print(f"[INFO] Identified {len(pk_fk_cols)} PK/FK columns in {args.orig_db}: {sorted(pk_fk_cols)}", flush=True)
    print(f"[FIG 8] Computing NDV / Histogram / MCV errors (8 workers) for {args.orig_db} vs {args.syn_db}...", flush=True)
    fig8 = compute_fig8(orig_stats, syn_stats, db_params, pk_fk_cols, workers=8)
    print(f"[FIG 9] Computing Range Query errors (1%-50%, 8 workers) for {args.orig_db} vs {args.syn_db}...", flush=True)
    fig9 = compute_fig9(db_params, pk_fk_cols, workers=8)

    report = {"orig_db": args.orig_db, "syn_db": args.syn_db, "pk_fk_columns": sorted(pk_fk_cols), "fig8": fig8, "fig9": fig9}
    (out_dir / "statistical_summary.json").write_text(json.dumps(report, indent=2), encoding="utf-8")

    # Save flat CSVs for easy inspection
    with open(out_dir / "fig9_details.csv", "w", newline="", encoding="utf-8") as cf:
        w = csv.DictWriter(cf, fieldnames=["table", "column", "data_type", "is_pk_fk", "selectivity_pct", "threshold", "orig_count", "syn_count", "rel_error_pct", "rel_error_raw_pct"])
        w.writeheader()
        w.writerows(fig9["details"])

    print("\n=== STATISTICAL FIDELITY SUMMARY ===")
    print(f"DBs: {args.orig_db} vs {args.syn_db}")
    print(f"Fig 8 NDV RE (non-PK/FK):       {fig8['ndv_re_non_pk_fk_pct']:.2f}%  (cols={fig8['ndv_non_pk_fk_columns_compared']})  |  (all): {fig8['ndv_re_pct']:.2f}%  (cols={fig8['ndv_columns_compared']})")
    print(f"Fig 8 Histogram RE (non-PK/FK): {fig8['histogram_re_non_pk_fk_pct']:.2f}%  (cols={fig8['histogram_non_pk_fk_columns_compared']})  |  (all): {fig8['histogram_re_pct']:.2f}%  (cols={fig8['histogram_columns_compared']})")
    print(f"Fig 8 MCV RE (all):             {fig8['mcv_re_pct']:.2f}%  (cols={fig8['mcv_columns_compared']})  |  (non-PK/FK): {fig8['mcv_re_non_pk_fk_pct']:.2f}%  (cols={fig8['mcv_non_pk_fk_columns_compared']})")
    print("Top 5 NDV errors (non-PK/FK):", [(r["column"], r["rel_error_pct"]) for r in fig8["ndv_details"] if not r["is_pk_fk"]][:5])
    print("Top 5 Hist errors (non-PK/FK):", [(r["column"], r["rel_error_pct"]) for r in fig8["histogram_details"] if not r["is_pk_fk"]][:5])
    print("Top 5 MCV errors (all):", [(r["column"], r["rel_error_pct"]) for r in fig8["mcv_details"][:5]])
    print("Fig 9 Range Query RE (non-PK/FK):")
    for k, v in fig9["summary_non_pk_fk"].items():
        print(f"  {k:>4s}: mean={v['mean_pct']:5.2f}%  std={v['std_pct']:5.2f}%  n={v['count']}  max={v['max_pct']:6.2f}%")
    print("Fig 9 Range Query RE (all numeric/date):")
    for k, v in fig9["summary"].items():
        print(f"  {k:>4s}: mean={v['mean_pct']:5.2f}%  std={v['std_pct']:5.2f}%  n={v['count']}  max={v['max_pct']:6.2f}%")
    if "summary_non_pk_fk_exclude_100" in fig9:
        excl_nk = ", ".join(f"{k}:{v['mean_pct']:.2f}%" for k, v in fig9["summary_non_pk_fk_exclude_100"].items())
        excl_all = ", ".join(f"{k}:{v['mean_pct']:.2f}%" for k, v in fig9["summary_exclude_100"].items())
        print(f"Fig 9 Companion (exclude >=100%): non-PK/FK=[{excl_nk}] | all=[{excl_all}]")
    print(f"Saved to {out_dir / 'statistical_summary.json'}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
