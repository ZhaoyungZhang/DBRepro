#!/usr/bin/env python3
"""
End-to-end DBRepro synthesis pipeline runner.

Runs:
  1. extract  (-r histogram, O(1) catalog extraction)
  2. prepare  (using local SQL dir and --statistics from step 1)
  3. instantiate (hybrid SCC + IPF solving)
  4. generate (CP-SAT JCC solving + physical tuple generation)
  5. ddl + import + PK/FK/index parity + VACUUM ANALYZE
"""

from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import subprocess
import sys
import time
from pathlib import Path

PSQL_DEFAULT = shutil.which("psql") or "psql"
REPO_ROOT = Path(__file__).resolve().parent.parent
JAR_PATH = REPO_ROOT / "target" / "DBRepro-1.0.0.jar"


def run_cmd(cmd: list[str], log_path: Path | None = None, cwd: Path | None = None, env: dict | None = None) -> float:
    t0 = time.time()
    print(f"[RUN] {' '.join(cmd)}", flush=True)
    if log_path is not None:
        log_path.parent.mkdir(parents=True, exist_ok=True)
        with open(log_path, "w", encoding="utf-8") as lf:
            proc = subprocess.run(cmd, cwd=cwd or REPO_ROOT, stdout=lf, stderr=subprocess.STDOUT, text=True, env=env)
    else:
        proc = subprocess.run(cmd, cwd=cwd or REPO_ROOT, text=True, env=env)
    elapsed = time.time() - t0
    if proc.returncode != 0:
        tail = ""
        if log_path is not None and log_path.exists():
            lines = log_path.read_text(encoding="utf-8", errors="replace").splitlines()
            tail = "\n--- LOG TAIL ---\n" + "\n".join(lines[-40:])
        raise RuntimeError(f"Command failed (rc={proc.returncode}) after {elapsed:.1f}s: {' '.join(cmd)}{tail}")
    print(f"[OK]  Finished in {elapsed:.1f}s", flush=True)
    return elapsed


def psql_query(psql_bin: str, host: str, port: int, user: str, password: str, db: str, sql: str) -> str:
    env = os.environ.copy()
    env["PGPASSWORD"] = password
    cmd = [psql_bin, "-h", host, "-p", str(port), "-U", user, "-d", db, "-v", "ON_ERROR_STOP=1", "-P", "pager=off", "-At", "-c", sql]
    res = subprocess.run(cmd, env=env, capture_output=True, text=True)
    if res.returncode != 0:
        raise RuntimeError(f"psql failed on {db}: {res.stderr.strip()}")
    return res.stdout.strip()


def psql_exec_file(psql_bin: str, host: str, port: int, user: str, password: str, db: str, sql_path: Path, log_path: Path) -> float:
    env = os.environ.copy()
    env["PGPASSWORD"] = password
    cmd = [psql_bin, "-h", host, "-p", str(port), "-U", user, "-d", db, "-v", "ON_ERROR_STOP=1", "-P", "pager=off", "-f", str(sql_path)]
    return run_cmd(cmd, log_path=log_path, env=env)


def prepare_clean_sql_dir(src_dir: Path, dst_dir: Path) -> int:
    if dst_dir.exists():
        shutil.rmtree(dst_dir)
    dst_dir.mkdir(parents=True, exist_ok=True)
    count = 0
    for p in sorted(src_dir.iterdir()):
        if p.is_file() and p.suffix.lower() == ".sql":
            shutil.copy2(p, dst_dir / p.name)
            count += 1
    if count == 0:
        raise RuntimeError(f"No .sql files found in {src_dir}")
    return count


def get_orig_schema_column_types(psql_bin: str, host: str, port: int, user: str, password: str, db: str) -> dict[str, dict[str, str]]:
    """Fetch exact original column SQL types from source DB."""
    sql = """
    SELECT n.nspname || '.' || c.relname,
           a.attname,
           pg_catalog.format_type(a.atttypid, a.atttypmod) ||
           CASE WHEN a.attnotnull THEN ' NOT NULL' ELSE '' END
    FROM pg_catalog.pg_attribute a
    JOIN pg_catalog.pg_class c ON a.attrelid = c.oid
    JOIN pg_catalog.pg_namespace n ON c.relnamespace = n.oid
    WHERE n.nspname = 'public'
      AND c.relkind = 'r'
      AND a.attnum > 0
      AND NOT a.attisdropped
    ORDER BY 1, a.attnum;
    """
    out = psql_query(psql_bin, host, port, user, password, db, sql)
    result: dict[str, dict[str, str]] = {}
    for line in out.splitlines():
        if not line.strip():
            continue
        tbl, col, col_def = line.split("|", 2)
        result.setdefault(tbl.lower(), {})[col.lower()] = col_def
    return result


def get_orig_constraints_and_indexes(psql_bin: str, host: str, port: int, user: str, password: str, db: str) -> tuple[list[str], list[str], list[str]]:
    """Return (pk_stmts, fk_stmts, non_constraint_index_stmts) from original DB."""
    pk_sql = """
    SELECT 'ALTER TABLE ' || quote_ident(n.nspname) || '.' || quote_ident(c.relname)
           || ' ADD CONSTRAINT ' || quote_ident(con.conname) || ' ' || pg_get_constraintdef(con.oid) || ';'
    FROM pg_constraint con
    JOIN pg_class c ON con.conrelid = c.oid
    JOIN pg_namespace n ON c.relnamespace = n.oid
    WHERE n.nspname = 'public' AND con.contype = 'p'
    ORDER BY c.relname, con.conname;
    """
    fk_sql = """
    SELECT 'ALTER TABLE ' || quote_ident(n.nspname) || '.' || quote_ident(c.relname)
           || ' ADD CONSTRAINT ' || quote_ident(con.conname) || ' ' || pg_get_constraintdef(con.oid) || ';'
    FROM pg_constraint con
    JOIN pg_class c ON con.conrelid = c.oid
    JOIN pg_namespace n ON c.relnamespace = n.oid
    WHERE n.nspname = 'public' AND con.contype = 'f'
    ORDER BY c.relname, con.conname;
    """
    idx_sql = """
    SELECT i.indexdef || ';'
    FROM pg_indexes i
    WHERE i.schemaname = 'public'
      AND NOT EXISTS (
          SELECT 1 FROM pg_constraint con
          JOIN pg_class c ON con.conrelid = c.oid
          JOIN pg_namespace n ON c.relnamespace = n.oid
          WHERE n.nspname = 'public' AND c.relname = i.tablename AND con.conname = i.indexname
      )
    ORDER BY i.tablename, i.indexname;
    """
    pks = [l for l in psql_query(psql_bin, host, port, user, password, db, pk_sql).splitlines() if l.strip()]
    fks = [l for l in psql_query(psql_bin, host, port, user, password, db, fk_sql).splitlines() if l.strip()]
    idxs = [l for l in psql_query(psql_bin, host, port, user, password, db, idx_sql).splitlines() if l.strip()]
    return pks, fks, idxs


def get_orig_clustered_pks(psql_bin: str, host: str, port: int, user: str, password: str, db: str) -> list[tuple[str, str]]:
    """Return (table_name, pk_constraint_name) where original PK leading column correlation >= 0.9."""
    sql = """
    SELECT c.relname, con.conname
    FROM pg_constraint con
    JOIN pg_class c ON con.conrelid = c.oid
    JOIN pg_namespace n ON c.relnamespace = n.oid
    JOIN pg_attribute a ON a.attrelid = c.oid AND a.attnum = con.conkey[1]
    JOIN pg_stats s ON s.schemaname = n.nspname AND s.tablename = c.relname AND s.attname = a.attname
    WHERE n.nspname = 'public' AND con.contype = 'p' AND abs(s.correlation) >= 0.9
    ORDER BY c.relname;
    """
    rows = []
    for line in psql_query(psql_bin, host, port, user, password, db, sql).splitlines():
        if "|" in line:
            tbl, con = line.split("|", 1)
            rows.append((tbl.strip(), con.strip()))
    return rows


def compute_mirage_generate_column_order(schema_json_path: Path) -> dict[str, list[str]]:
    """
    Match DataGenerator's exact output column ordering:
      PKs (schema.json primaryKeys order)
      + TreeMap-sorted FKs (lexicographic full canonical names)
      + remaining non-key columns (canonicalColumnNames order, excluding PK/FK)
    """
    schema = json.loads(schema_json_path.read_text(encoding="utf-8"))
    orders: dict[str, list[str]] = {}
    for tbl, info in schema.items():
        canonical_cols = list(info.get("canonicalColumnNames") or [])
        pks = list(info.get("primaryKeys") or [])
        fk_map = info.get("foreignKeys") or {}
        fks_sorted = sorted(fk_map.keys())
        pk_set = set(pks)
        fk_set = set(fks_sorted)
        ordered = []
        seen = set()
        for c in pks:
            if c not in seen:
                ordered.append(c)
                seen.add(c)
        for c in fks_sorted:
            if c not in seen:
                ordered.append(c)
                seen.add(c)
        for c in canonical_cols:
            if c not in seen and c not in pk_set and c not in fk_set:
                ordered.append(c)
                seen.add(c)
        orders[tbl.lower()] = [c.split(".")[-1].lower() for c in ordered]
    return orders


def build_and_load_syn_db(
    psql_bin: str,
    host: str,
    port: int,
    user: str,
    password: str,
    orig_db: str,
    syn_db: str,
    work_dir: Path,
    data_dir: Path,
    ddl_dir: Path,
    logs_dir: Path,
    skip_fk_check: bool = False,
    skip_cluster: bool = False,
) -> None:
    ddl_dir.mkdir(parents=True, exist_ok=True)
    orig_col_types = get_orig_schema_column_types(psql_bin, host, port, user, password, orig_db)
    pks, fks, idxs = get_orig_constraints_and_indexes(psql_bin, host, port, user, password, orig_db)
    gen_col_orders = compute_mirage_generate_column_order(work_dir / "schema.json")

    # Recreate synthetic database
    psql_query(psql_bin, host, port, user, password, "postgres", f"DROP DATABASE IF EXISTS {syn_db};")
    psql_query(psql_bin, host, port, user, password, "postgres", f"CREATE DATABASE {syn_db};")

    # Create tables with exact original SQL types and exact DataGenerator column order
    create_sql_path = ddl_dir / "create_tables_exact.sql"
    create_stmts = []
    for tbl in sorted(gen_col_orders.keys()):
        if tbl not in orig_col_types:
            continue
        cols = gen_col_orders[tbl]
        col_defs = []
        for col in cols:
            if col not in orig_col_types[tbl]:
                raise RuntimeError(f"Column {tbl}.{col} missing from original DB {orig_db}")
            col_defs.append(f"    {col} {orig_col_types[tbl][col]}")
        # Ensure any original columns omitted in schema.json aren't silently lost
        missing = [c for c in orig_col_types[tbl] if c not in cols]
        if missing:
            raise RuntimeError(f"Table {tbl} missing columns in schema.json order: {missing}")
        create_stmts.append(f"CREATE TABLE {tbl} (\n" + ",\n".join(col_defs) + "\n);")
    create_sql_path.write_text("\n\n".join(create_stmts) + "\n", encoding="utf-8")
    psql_exec_file(psql_bin, host, port, user, password, syn_db, create_sql_path, logs_dir / "05_create_tables.log")

    # Load all generated data files per table
    import_sql_path = ddl_dir / "import_data_exact.sql"
    import_lines = []
    for tbl in sorted(gen_col_orders.keys()):
        files = sorted(data_dir.glob(f"{tbl}-*"))
        if not files:
            raise RuntimeError(f"No generated data files found for {tbl} in {data_dir}")
        for fp in files:
            # Verify column count on first non-empty line
            with open(fp, "r", encoding="utf-8") as f:
                first_line = f.readline().rstrip("\r\n")
            if first_line:
                n_fields = len(first_line.split("|"))
                expected = len(gen_col_orders[tbl])
                if n_fields != expected:
                    raise RuntimeError(
                        f"Column count mismatch for {tbl} in {fp.name}: got {n_fields}, expected {expected}. "
                        f"Order={gen_col_orders[tbl]}, sample={first_line[:200]}"
                    )
            import_lines.append(
                f"\\copy {tbl} ({', '.join(gen_col_orders[tbl])}) FROM '{fp}' WITH (FORMAT text, DELIMITER '|', NULL '\\N');"
            )
    import_sql_path.write_text("\n".join(import_lines) + "\n", encoding="utf-8")
    psql_exec_file(psql_bin, host, port, user, password, syn_db, import_sql_path, logs_dir / "06_import_data.log")

    # Apply PKs, FKs, and indexes matching original DB
    pk_sql_path = ddl_dir / "add_pks.sql"
    pk_sql_path.write_text("\n".join(pks) + "\n", encoding="utf-8")
    if pks:
        psql_exec_file(psql_bin, host, port, user, password, syn_db, pk_sql_path, logs_dir / "07_add_pks.log")

    if not skip_cluster:
        clustered_pks = get_orig_clustered_pks(psql_bin, host, port, user, password, orig_db)
        if clustered_pks:
            cluster_stmts = [f'CLUSTER public."{tbl}" USING "{con}";' for tbl, con in clustered_pks]
            cluster_sql_path = ddl_dir / "cluster_pks.sql"
            cluster_sql_path.write_text("\n".join(cluster_stmts) + "\n", encoding="utf-8")
            psql_exec_file(psql_bin, host, port, user, password, syn_db, cluster_sql_path, logs_dir / "07b_cluster_pks.log")
    else:
        print("[INFO] Skipping PK CLUSTER (--skip-cluster)", flush=True)

    fk_sql_path = ddl_dir / "add_fks.sql"
    fk_sql_path.write_text("\n".join(fks) + "\n", encoding="utf-8")
    if fks and not skip_fk_check:
        fk_log_lines = []
        for idx_fk, stmt in enumerate(fks, 1):
            try:
                psql_query(psql_bin, host, port, user, password, syn_db, stmt)
                fk_log_lines.append(f"[OK] {stmt}")
            except RuntimeError as e:
                print(f"[WARN] FK {idx_fk}/{len(fks)} validation failed (retrying NOT VALID): {stmt} -> {e}", flush=True)
                nv_stmt = re.sub(r";$", " NOT VALID;", stmt)
                psql_query(psql_bin, host, port, user, password, syn_db, nv_stmt)
                fk_log_lines.append(f"[NOT VALID] {nv_stmt} -- {e}")
        (logs_dir / "08_add_fks.log").write_text("\n".join(fk_log_lines) + "\n", encoding="utf-8")

    if idxs:
        idx_sql_path = ddl_dir / "add_indexes.sql"
        idx_sql_path.write_text("\n".join(idxs) + "\n", encoding="utf-8")
        psql_exec_file(psql_bin, host, port, user, password, syn_db, idx_sql_path, logs_dir / "09_add_indexes.log")

    # VACUUM ANALYZE synthetic DB
    t0 = time.time()
    psql_query(psql_bin, host, port, user, password, syn_db, "VACUUM ANALYZE;")
    print(f"[OK]  VACUUM ANALYZE on {syn_db} finished in {time.time() - t0:.1f}s", flush=True)


def main() -> int:
    ap = argparse.ArgumentParser(description="Run end-to-end DBRepro pipeline")
    ap.add_argument("--benchmark", required=True, choices=["tpch", "ssb"])
    ap.add_argument("--sf", required=True, type=int)
    ap.add_argument("--orig-db", required=True)
    ap.add_argument("--syn-db", required=True)
    ap.add_argument("--queries-dir", required=True)
    ap.add_argument("--work-dir", required=True)
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--port", type=int, default=5432)
    ap.add_argument("--user", default="postgres")
    ap.add_argument("--password", default=os.environ.get("PGPASSWORD", "postgres"))
    ap.add_argument("--psql", default=PSQL_DEFAULT)
    ap.add_argument("--heap", default="16g")
    ap.add_argument("--step-size", type=int, default=7000000)
    ap.add_argument("--cp-timeout-seconds", type=float, default=600.0)
    ap.add_argument("--from-stage", type=int, default=1, help="Resume from stage 1..5")
    ap.add_argument("--range-mode", default="histogram", choices=["histogram", "direct-query"])
    ap.add_argument("--skip-load", action="store_true")
    ap.add_argument("--skip-cluster", action="store_true")
    ap.add_argument("--skip-fk-check", action="store_true")
    args = ap.parse_args()

    work_dir = Path(args.work_dir).resolve()
    logs_dir = work_dir / "logs"
    data_dir = work_dir / "data"
    ddl_dir = work_dir / "ddl"
    clean_queries_dir = work_dir / "queries_clean"
    logs_dir.mkdir(parents=True, exist_ok=True)

    timings: dict[str, float] = {}
    stats_path = work_dir / "enhanced_column_statistics.json"
    cfg_path = work_dir / "prepare_config.json"

    if not JAR_PATH.exists():
        raise FileNotFoundError(f"JAR not found: {JAR_PATH}")

    # Stage 1: Extract statistics (O(1) histogram mode by default)
    if args.from_stage <= 1:
        if work_dir.exists() and args.from_stage == 1:
            # Clean stale artifacts except logs
            for name in ["enhanced_column_statistics.json", "schema.json", "column.csv", "column2IdList",
                         "distribution", "workload", "queries", "data", "ddl", "table_type_summary.json",
                         "partition_relations.json", "queries_clean"]:
                p = work_dir / name
                if p.is_dir():
                    shutil.rmtree(p)
                elif p.is_file():
                    p.unlink()
        timings["extract_s"] = run_cmd([
            "java", f"-Xmx{args.heap}", "-jar", str(JAR_PATH),
            "extract",
            "-h", args.host, "-p", str(args.port), "-d", args.orig_db,
            "-u", args.user, "-w", args.password,
            "-o", str(work_dir),
            "-r", args.range_mode,
        ], log_path=logs_dir / "01_extract.log")

    # Stage 2: Prepare (query plan analysis)
    if args.from_stage <= 2:
        n_sql = prepare_clean_sql_dir(Path(args.queries_dir), clean_queries_dir)
        print(f"[INFO] Prepared {n_sql} .sql files in {clean_queries_dir}", flush=True)
        cfg = {
            "databaseConnectorConfig": {
                "databaseIp": args.host,
                "databaseName": args.orig_db,
                "databasePort": str(args.port),
                "databasePwd": args.password,
                "databaseUser": args.user,
            },
            "queriesDirectory": str(clean_queries_dir),
            "resultDirectory": str(work_dir),
            "defaultSchemaName": "public",
            "statisticsPath": str(stats_path),
        }
        cfg_path.write_text(json.dumps(cfg, indent=2), encoding="utf-8")
        timings["prepare_s"] = run_cmd([
            "java", f"-Xmx{args.heap}",
            "-cp", f"{JAR_PATH}:{REPO_ROOT / 'lib' / '*'}",
            "ruc.db.DBReproApp", "prepare",
            "-c", str(cfg_path),
            "-t", "POSTGRESQL",
            "--statistics", str(stats_path),
        ], log_path=logs_dir / "02_prepare.log")

    # Stage 3: Instantiate (hybrid SCC + IPF solving)
    if args.from_stage <= 3:
        timings["instantiate_s"] = run_cmd([
            "java", f"-Xmx{args.heap}",
            "-cp", f"{JAR_PATH}:{REPO_ROOT / 'lib' / '*'}",
            "ruc.db.DBReproApp", "instantiate",
            "-c", str(work_dir),
            "--statistics", str(stats_path),
        ], log_path=logs_dir / "03_instantiate.log")

    # Stage 4: Generate (CP-SAT JCC solving + physical data generation)
    if args.from_stage <= 4:
        data_dir.mkdir(parents=True, exist_ok=True)
        timings["generate_s"] = run_cmd([
            "java", f"-Xmx{args.heap}",
            "-cp", f"{JAR_PATH}:{REPO_ROOT / 'lib' / '*'}",
            "ruc.db.DBReproApp", "generate",
            "-c", str(work_dir),
            "-o", str(data_dir),
            "-n", "1", "-i", "0",
            "-l", str(args.step_size),
            "--cp-timeout-seconds", str(args.cp_timeout_seconds),
            "--statistics", str(stats_path),
        ], log_path=logs_dir / "04_generate.log")

    # Stage 5: Generate reference DDL via DBRepro + load into PG with exact schema & indexes
    if args.from_stage <= 5 and not args.skip_load:
        t0 = time.time()
        run_cmd([
            "java", f"-Xmx{args.heap}",
            "-Dmirage.ddl.importData.layout=mirage_generate",
            "-jar", str(JAR_PATH),
            "ddl", "-i", str(work_dir), "-o", str(ddl_dir / "rsgen_ref"), "-c", str(cfg_path),
        ], log_path=logs_dir / "05_ddl_ref.log")
        build_and_load_syn_db(
            psql_bin=args.psql, host=args.host, port=args.port,
            user=args.user, password=args.password,
            orig_db=args.orig_db, syn_db=args.syn_db,
            work_dir=work_dir, data_dir=data_dir, ddl_dir=ddl_dir, logs_dir=logs_dir,
            skip_fk_check=args.skip_fk_check,
            skip_cluster=args.skip_cluster,
        )
        timings["load_s"] = time.time() - t0

    timings_path = work_dir / "timings.json"
    timings_path.write_text(json.dumps(timings, indent=2), encoding="utf-8")
    print(f"[DONE] Pipeline timings: {json.dumps(timings)}", flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
