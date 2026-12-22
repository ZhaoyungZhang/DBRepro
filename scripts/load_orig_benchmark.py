#!/usr/bin/env python3
"""
Load a raw TPC-H or SSB benchmark database into PostgreSQL from dbgen .tbl files
using benchmarks/<benchmark>/schema.sql (table DDL -> COPY -> PK/FK constraints -> VACUUM ANALYZE).

Uses only Python stdlib and psql. Streams .tbl files into COPY FROM STDIN while
stripping trailing '|' delimiters so no superuser COPY FROM PROGRAM or file mutation is needed.
"""

from __future__ import annotations

import argparse
import os
import shutil
import subprocess
import sys
import time
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
CONSTRAINTS_MARKER = "-- Constraints"

TABLE_LOAD_ORDER: dict[str, list[tuple[str, tuple[str, ...]]]] = {
    "ssb": [
        ("customer", ("customer.tbl",)),
        ("dates", ("dates.tbl", "date.tbl")),
        ("part", ("part.tbl",)),
        ("supplier", ("supplier.tbl",)),
        ("lineorder", ("lineorder.tbl",)),
    ],
    "tpch": [
        ("region", ("region.tbl",)),
        ("nation", ("nation.tbl",)),
        ("supplier", ("supplier.tbl",)),
        ("part", ("part.tbl",)),
        ("partsupp", ("partsupp.tbl",)),
        ("customer", ("customer.tbl",)),
        ("orders", ("orders.tbl",)),
        ("lineitem", ("lineitem.tbl",)),
    ],
}


def make_env(password: str) -> dict[str, str]:
    env = os.environ.copy()
    env["PGPASSWORD"] = password
    return env


def run_psql(
    psql_bin: str,
    host: str,
    port: int,
    user: str,
    password: str,
    db: str,
    sql: str | None = None,
    sql_input: str | None = None,
    capture: bool = False,
) -> subprocess.CompletedProcess[str]:
    cmd = [
        psql_bin,
        "-h", host,
        "-p", str(port),
        "-U", user,
        "-d", db,
        "-v", "ON_ERROR_STOP=1",
        "-P", "pager=off",
        "-At",
    ]
    if sql is not None:
        cmd.extend(["-c", sql])
    res = subprocess.run(
        cmd,
        env=make_env(password),
        input=sql_input,
        capture_output=capture,
        text=True,
    )
    if res.returncode != 0:
        err = res.stderr.strip() if capture and res.stderr else f"exit code {res.returncode}"
        raise RuntimeError(f"psql failed on {db}: {err}")
    return res


def resolve_tbl_file(tbl_dir: Path, candidates: tuple[str, ...]) -> Path:
    for name in candidates:
        path = tbl_dir / name
        if path.is_file():
            return path
    tried = ", ".join(str(tbl_dir / c) for c in candidates)
    raise FileNotFoundError(f"Missing .tbl file; tried: {tried}")


def copy_tbl_via_stdin(
    psql_bin: str,
    host: str,
    port: int,
    user: str,
    password: str,
    db: str,
    table: str,
    tbl_path: Path,
) -> float:
    t0 = time.time()
    cmd = [
        psql_bin,
        "-h", host,
        "-p", str(port),
        "-U", user,
        "-d", db,
        "-v", "ON_ERROR_STOP=1",
        "-P", "pager=off",
        "-c", f"COPY public.{table} FROM STDIN WITH (FORMAT text, DELIMITER '|');",
    ]
    print(f"[LOAD] {table} <- {tbl_path.name} ...", flush=True)
    proc = subprocess.Popen(cmd, env=make_env(password), stdin=subprocess.PIPE)
    assert proc.stdin is not None
    try:
        with open(tbl_path, "rb") as src:
            for line in src:
                stripped = line.rstrip(b"\r\n")
                if stripped.endswith(b"|"):
                    stripped = stripped[:-1]
                proc.stdin.write(stripped)
                proc.stdin.write(b"\n")
    finally:
        proc.stdin.close()
    rc = proc.wait()
    if rc != 0:
        raise RuntimeError(f"COPY failed for public.{table} from {tbl_path} (rc={rc})")
    elapsed = time.time() - t0
    print(f"[OK]   {table} loaded in {elapsed:.1f}s", flush=True)
    return elapsed


def main() -> int:
    ap = argparse.ArgumentParser(
        description="Load a raw TPC-H or SSB benchmark database into PostgreSQL from dbgen .tbl files."
    )
    ap.add_argument("--benchmark", required=True, choices=["tpch", "ssb"])
    ap.add_argument("--db", required=True, help="Target PostgreSQL database name (e.g., tpch_sf1_orig)")
    ap.add_argument("--tbl-dir", required=True, help="Directory containing dbgen .tbl files")
    ap.add_argument("--schema", help="Optional schema SQL path (defaults to benchmarks/<benchmark>/schema.sql)")
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--port", type=int, default=5432)
    ap.add_argument("--user", default="postgres")
    ap.add_argument("--password", default=os.environ.get("PGPASSWORD", "postgres"))
    ap.add_argument("--psql", default=shutil.which("psql") or "psql")
    ap.add_argument("--drop-existing", action="store_true", help="Drop target database if it already exists")
    args = ap.parse_args()

    tbl_dir = Path(args.tbl_dir).resolve()
    schema_path = Path(args.schema).resolve() if args.schema else (REPO_ROOT / "benchmarks" / args.benchmark / "schema.sql")
    if not schema_path.is_file():
        raise FileNotFoundError(f"Schema SQL not found: {schema_path}")

    schema_sql = schema_path.read_text(encoding="utf-8")
    if CONSTRAINTS_MARKER not in schema_sql:
        raise ValueError(f"Expected marker '{CONSTRAINTS_MARKER}' in {schema_path}")
    tables_sql, constraints_sql = schema_sql.split(CONSTRAINTS_MARKER, 1)

    table_files: list[tuple[str, Path]] = []
    for table, candidates in TABLE_LOAD_ORDER[args.benchmark]:
        table_files.append((table, resolve_tbl_file(tbl_dir, candidates)))

    if args.drop_existing:
        run_psql(args.psql, args.host, args.port, args.user, args.password, "postgres",
                 sql=f'DROP DATABASE IF EXISTS "{args.db}";')
    run_psql(args.psql, args.host, args.port, args.user, args.password, "postgres",
             sql=f'CREATE DATABASE "{args.db}";')

    print(f"[DDL]  Creating tables in {args.db} from {schema_path}", flush=True)
    run_psql(args.psql, args.host, args.port, args.user, args.password, args.db, sql_input=tables_sql)

    t0 = time.time()
    for table, tbl_path in table_files:
        copy_tbl_via_stdin(args.psql, args.host, args.port, args.user, args.password, args.db, table, tbl_path)

    print(f"[DDL]  Adding PK/FK constraints to {args.db}", flush=True)
    run_psql(args.psql, args.host, args.port, args.user, args.password, args.db, sql_input=constraints_sql)

    print(f"[STAT] Running VACUUM ANALYZE on {args.db}", flush=True)
    run_psql(args.psql, args.host, args.port, args.user, args.password, args.db, sql="VACUUM ANALYZE;")

    print(f"[DONE] Loaded {args.db} in {time.time() - t0:.1f}s. Row counts:", flush=True)
    for table, _ in table_files:
        res = run_psql(args.psql, args.host, args.port, args.user, args.password, args.db,
                       sql=f"SELECT count(*) FROM public.{table};", capture=True)
        print(f"  {table:12s} {int(res.stdout.strip()):>12,d}", flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
