#!/usr/bin/env python3
"""
Evaluate DBRepro reproduction fidelity (Table 1 & Fig 5):
  - Plan structural consistency (FULL_MATCH, JOIN_ORDER_MATCH, MISMATCH)
  - SCC relative cardinality error (Valid-Queries Mean & All-Queries Mean)
  - JCC relative cardinality error (Valid-Queries Mean & All-Queries Mean)
  - Latency proportion relative error (3-run mean, operators > 10% exclusive time in raw plan)

Self-contained implementation matching the ASE '26 DBRepro evaluation definitions.
"""

from __future__ import annotations

import argparse
import csv
import json
import os
import re
import shutil
import statistics
import subprocess
import sys
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

PSQL_DEFAULT = shutil.which("psql") or "psql"
SCAN_NODE_TYPES = {
    "Seq Scan", "Index Scan", "Index Only Scan", "Bitmap Heap Scan",
    "Bitmap Index Scan", "Tid Scan", "Subquery Scan", "Function Scan",
    "Values Scan", "CTE Scan", "WorkTable Scan", "Foreign Scan",
}
JOIN_NODE_TYPES = {"Hash Join", "Merge Join", "Nested Loop"}


def extract_plan_from_json(json_data: Any) -> Optional[Dict[str, Any]]:
    if isinstance(json_data, list) and len(json_data) > 0:
        first_item = json_data[0]
        if isinstance(first_item, dict) and "Plan" in first_item:
            return first_item["Plan"]
        return first_item
    if isinstance(json_data, dict):
        if "Plan" in json_data:
            return json_data["Plan"]
        return json_data
    return None


def get_execution_time(json_data: Any) -> float:
    if isinstance(json_data, list) and len(json_data) > 0:
        return json_data[0].get("Execution Time", 0.0)
    if isinstance(json_data, dict):
        return json_data.get("Execution Time", 0.0)
    return 0.0


def plan_full_match(plan1: Optional[Dict[str, Any]], plan2: Optional[Dict[str, Any]]) -> Tuple[bool, Optional[str]]:
    if plan1 is None and plan2 is None:
        return True, None
    if plan1 is None or plan2 is None:
        return False, "One plan is None"
    if not isinstance(plan1, dict) or not isinstance(plan2, dict):
        return (True, None) if plan1 == plan2 else (False, f"Different values: {plan1} vs {plan2}")

    node_type1 = plan1.get("Node Type")
    node_type2 = plan2.get("Node Type")
    if node_type1 != node_type2:
        return False, f"Node Type mismatch: {node_type1} vs {node_type2}"

    if node_type1 in SCAN_NODE_TYPES:
        r1, r2 = plan1.get("Relation Name"), plan2.get("Relation Name")
        if r1 != r2:
            return False, f"Relation Name mismatch: {r1} vs {r2}"

    if node_type1 in JOIN_NODE_TYPES:
        jt1, jt2 = plan1.get("Join Type"), plan2.get("Join Type")
        if jt1 != jt2:
            return False, f"Join Type mismatch: {jt1} vs {jt2}"

    if ("Filter" in plan1) != ("Filter" in plan2):
        return False, f"Filter presence mismatch: has_filter={'Filter' in plan1} vs {'Filter' in plan2}"

    if node_type1 in {"Index Scan", "Index Only Scan", "Bitmap Index Scan"}:
        i1, i2 = plan1.get("Index Name"), plan2.get("Index Name")
        if i1 != i2:
            return False, f"Index Name mismatch: {i1} vs {i2}"

    plans1, plans2 = plan1.get("Plans", []), plan2.get("Plans", [])
    if len(plans1) != len(plans2):
        return False, f"Different number of child plans: {len(plans1)} vs {len(plans2)}"
    for idx, (sub1, sub2) in enumerate(zip(plans1, plans2)):
        ok, reason = plan_full_match(sub1, sub2)
        if not ok:
            return False, f"Child plan [{idx}] mismatch: {reason}"
    return True, None


def extract_join_scan_tree(plan: Dict[str, Any]) -> Dict[str, Any]:
    node_type = plan.get("Node Type")
    if node_type in (SCAN_NODE_TYPES - {"Bitmap Index Scan"}):
        return {"Node Type": "SCAN", "Relation Name": plan.get("Relation Name"), "Plans": []}
    if node_type in JOIN_NODE_TYPES:
        return {"Node Type": "JOIN", "Plans": [extract_join_scan_tree(sub) for sub in plan.get("Plans", [])]}
    sub_plans = plan.get("Plans", [])
    if sub_plans:
        simplified = [extract_join_scan_tree(sub) for sub in sub_plans]
        if len(simplified) == 1:
            return simplified[0]
        return {"Node Type": node_type, "Plans": simplified}
    return {"Node Type": node_type, "Plans": []}


def join_order_match(tree1: Dict[str, Any], tree2: Dict[str, Any]) -> Tuple[bool, Optional[str]]:
    nt1, nt2 = tree1.get("Node Type"), tree2.get("Node Type")
    if nt1 == "SCAN" and nt2 == "SCAN":
        r1, r2 = tree1.get("Relation Name"), tree2.get("Relation Name")
        return (True, None) if r1 == r2 else (False, f"Relation Name mismatch: {r1} vs {r2}")
    if nt1 == "JOIN" and nt2 == "JOIN":
        pass
    elif (nt1 in {"SCAN", "JOIN"}) != (nt2 in {"SCAN", "JOIN"}):
        return False, f"Node Type mismatch: {nt1} vs {nt2}"
    elif nt1 != nt2:
        return False, f"Node Type mismatch: {nt1} vs {nt2}"
    subs1, subs2 = tree1.get("Plans", []), tree2.get("Plans", [])
    if len(subs1) != len(subs2):
        return False, f"Different number of children: {len(subs1)} vs {len(subs2)}"
    for idx, (s1, s2) in enumerate(zip(subs1, subs2)):
        ok, reason = join_order_match(s1, s2)
        if not ok:
            return False, f"Child [{idx}] mismatch: {reason}"
    return True, None


def compare_plan_pair(raw_file: str, syn_file: str) -> Tuple[str, Optional[str], float, float]:
    try:
        raw_data = json.loads(Path(raw_file).read_text(encoding="utf-8"))
        syn_data = json.loads(Path(syn_file).read_text(encoding="utf-8"))
        raw_plan, syn_plan = extract_plan_from_json(raw_data), extract_plan_from_json(syn_data)
        raw_time, syn_time = get_execution_time(raw_data), get_execution_time(syn_data)
        if raw_plan is None or syn_plan is None:
            return "MISMATCH", "Cannot extract plan", raw_time, syn_time
        ok, _ = plan_full_match(raw_plan, syn_plan)
        if ok:
            return "FULL_MATCH", None, raw_time, syn_time
        ok, reason = join_order_match(extract_join_scan_tree(raw_plan), extract_join_scan_tree(syn_plan))
        if ok:
            return "JOIN_ORDER_MATCH", None, raw_time, syn_time
        return "MISMATCH", reason, raw_time, syn_time
    except Exception as e:
        return "MISMATCH", str(e), 0.0, 0.0


def _calculate_cardinality(plan: Dict[str, Any]) -> float:
    return float(plan.get("Actual Rows", 0)) * float(plan.get("Actual Loops", 1))


def _collect_key_nodes(plan: Dict[str, Any]) -> List[Dict[str, Any]]:
    key_nodes: List[Dict[str, Any]] = []
    def dfs(node: Any) -> None:
        if not isinstance(node, dict):
            return
        nt = node.get("Node Type")
        if nt in {"Seq Scan", "Index Scan", "Index Only Scan", "Hash Join", "Merge Join", "Nested Loop"}:
            key_nodes.append(node)
        elif "Filter" in node:
            key_nodes.append(node)
        for sub in node.get("Plans", []):
            dfs(sub)
    dfs(plan)
    return key_nodes


def _match_key_nodes(raw_key_nodes: List[Dict], syn_key_nodes: List[Dict]) -> Dict[int, int]:
    mapping: Dict[int, int] = {}
    if len(raw_key_nodes) == len(syn_key_nodes):
        for i in range(len(raw_key_nodes)):
            mapping[i] = i
        return mapping
    raw_joins = [(i, n) for i, n in enumerate(raw_key_nodes) if n.get("Node Type") in JOIN_NODE_TYPES]
    syn_joins = [(i, n) for i, n in enumerate(syn_key_nodes) if n.get("Node Type") in JOIN_NODE_TYPES]
    scan_types = {"Seq Scan", "Index Scan", "Index Only Scan", "Bitmap Heap Scan"}
    raw_scans = [(i, n) for i, n in enumerate(raw_key_nodes) if n.get("Node Type") in scan_types]
    syn_scans = [(i, n) for i, n in enumerate(syn_key_nodes) if n.get("Node Type") in scan_types]
    raw_filters = [(i, n) for i, n in enumerate(raw_key_nodes) if n.get("Node Type") == "Filter"]
    syn_filters = [(i, n) for i, n in enumerate(syn_key_nodes) if n.get("Node Type") == "Filter"]
    for j, (ri, _) in enumerate(raw_joins):
        if j < len(syn_joins):
            mapping[ri] = syn_joins[j][0]
    for ri, rn in raw_scans:
        rt = rn.get("Relation Name")
        for si, sn in syn_scans:
            if si not in mapping.values() and sn.get("Relation Name") == rt:
                mapping[ri] = si
                break
    for j, (ri, _) in enumerate(raw_filters):
        if j < len(syn_filters):
            mapping[ri] = syn_filters[j][0]
    return mapping


def calc_cardinality_errors(raw_file: str, syn_file: str) -> Tuple[float, float]:
    try:
        raw_plan = extract_plan_from_json(json.loads(Path(raw_file).read_text(encoding="utf-8")))
        syn_plan = extract_plan_from_json(json.loads(Path(syn_file).read_text(encoding="utf-8")))
        if raw_plan is None or syn_plan is None:
            return -1.0, -1.0
        rk, sk = _collect_key_nodes(raw_plan), _collect_key_nodes(syn_plan)
        if not rk or not sk:
            return 0.0, 0.0
        mapping = _match_key_nodes(rk, sk)
        f_err = f_sum = j_err = j_sum = 0.0
        for ri, si in mapping.items():
            rn, sn = rk[ri], sk[si]
            rc, sc = _calculate_cardinality(rn), _calculate_cardinality(sn)
            if "Filter" in rn and rn.get("Node Type") != "Aggregate":
                f_err += abs(rc - sc)
                f_sum += rc
            if rn.get("Node Type") in JOIN_NODE_TYPES:
                j_err += abs(rc - sc)
                j_sum += rc
        return (f_err / f_sum * 100.0 if f_sum > 0 else 0.0), (j_err / j_sum * 100.0 if j_sum > 0 else 0.0)
    except Exception:
        return -1.0, -1.0


def _collect_all_nodes(plan: Dict[str, Any]) -> List[Dict[str, Any]]:
    nodes: List[Dict[str, Any]] = []
    def dfs(node: Any) -> None:
        if not isinstance(node, dict):
            return
        nodes.append(node)
        for sub in node.get("Plans", []):
            dfs(sub)
    dfs(plan)
    return nodes


def _match_nodes_fuzzy(raw_nodes: List[Dict], syn_nodes: List[Dict]) -> Dict[int, int]:
    mapping: Dict[int, int] = {}
    if len(raw_nodes) == len(syn_nodes):
        for i in range(len(raw_nodes)):
            mapping[i] = i
        return mapping
    struct_only = {"Sort", "Gather"}
    ri = si = 0
    while ri < len(raw_nodes) and si < len(syn_nodes):
        rt, st = raw_nodes[ri].get("Node Type"), syn_nodes[si].get("Node Type")
        if (rt in JOIN_NODE_TYPES and st in JOIN_NODE_TYPES) or (rt == st):
            mapping[ri] = si
            ri += 1
            si += 1
        elif st in struct_only and rt not in struct_only:
            si += 1
        elif rt in struct_only and st not in struct_only:
            ri += 1
        else:
            ri += 1
    return mapping


def _exclusive_time(node: Dict[str, Any]) -> float:
    return max(0.0, node.get("Actual Total Time", 0.0) - sum(c.get("Actual Total Time", 0.0) for c in node.get("Plans", [])))


def calc_latency_error(raw_file: str, syn_file: str) -> float:
    try:
        raw_data = json.loads(Path(raw_file).read_text(encoding="utf-8"))
        syn_data = json.loads(Path(syn_file).read_text(encoding="utf-8"))
        raw_plan, syn_plan = extract_plan_from_json(raw_data), extract_plan_from_json(syn_data)
        raw_total, syn_total = get_execution_time(raw_data), get_execution_time(syn_data)
        if raw_plan is None or syn_plan is None:
            return -1.0
        rn, sn = _collect_all_nodes(raw_plan), _collect_all_nodes(syn_plan)
        mapping = _match_nodes_fuzzy(rn, sn)
        if not mapping:
            return -1.0
        err_sum = 0.0
        cnt = 0
        for ri, si in mapping.items():
            rr = (_exclusive_time(rn[ri]) / raw_total * 100.0) if raw_total > 0 else 0.0
            sr = (_exclusive_time(sn[si]) / syn_total * 100.0) if syn_total > 0 else 0.0
            if rr > 10.0:
                err_sum += abs(rr - sr)
                cnt += 1
        return err_sum / cnt if cnt > 0 else 0.0
    except Exception:
        return -1.0


def run_explain_json(psql_bin: str, host: str, port: int, user: str, password: str, db: str, sql: str) -> dict[str, Any]:
    env = os.environ.copy()
    env["PGPASSWORD"] = password
    explain_sql = f"EXPLAIN (ANALYZE, VERBOSE, FORMAT JSON, COSTS FALSE, TIMING TRUE) {sql}"
    cmd = [psql_bin, "-h", host, "-p", str(port), "-U", user, "-d", db, "-P", "pager=off", "-t", "-A", "-c", explain_sql]
    res = subprocess.run(cmd, env=env, capture_output=True, text=True)
    if res.returncode != 0:
        raise RuntimeError(f"EXPLAIN failed on {db}: {res.stderr.strip()}")
    text = res.stdout.strip()
    data = json.loads(text)
    if isinstance(data, list) and data:
        return data[0]
    return data


def average_plan_timings(runs: list[dict[str, Any]]) -> dict[str, Any]:
    """Use run 0's structure/rows and replace timing fields with the mean across all runs."""
    if len(runs) == 1:
        return runs[0]
    base = json.loads(json.dumps(runs[0]))
    base["Execution Time"] = statistics.mean(r.get("Execution Time", 0.0) for r in runs)
    base["Planning Time"] = statistics.mean(r.get("Planning Time", 0.0) for r in runs)

    def merge_node(dst: dict[str, Any], sources: list[dict[str, Any]]) -> None:
        if all(isinstance(s.get("Actual Total Time"), (int, float)) for s in sources):
            dst["Actual Total Time"] = statistics.mean(s["Actual Total Time"] for s in sources)
        if all(isinstance(s.get("Actual Startup Time"), (int, float)) for s in sources):
            dst["Actual Startup Time"] = statistics.mean(s["Actual Startup Time"] for s in sources)
        dst_plans = dst.get("Plans") or []
        if dst_plans and all(len(s.get("Plans") or []) == len(dst_plans) for s in sources):
            for idx, child in enumerate(dst_plans):
                merge_node(child, [s["Plans"][idx] for s in sources])

    if "Plan" in base and all("Plan" in r for r in runs):
        merge_node(base["Plan"], [r["Plan"] for r in runs])
    return base


def extract_query_num(path: Path) -> int:
    m = re.match(r"^(\d+)", path.stem)
    return int(m.group(1)) if m else 999999


def find_instantiated_sql(inst_dir: Path, orig_stem: str) -> Path | None:
    candidates = [
        inst_dir / f"{orig_stem}_1.sql",
        inst_dir / f"{orig_stem}.sql",
    ]
    for c in candidates:
        if c.is_file():
            return c
    return None


def main() -> int:
    ap = argparse.ArgumentParser(description="Evaluate reproduction fidelity (Table 1 & Fig 5)")
    ap.add_argument("--orig-db", required=True)
    ap.add_argument("--syn-db", required=True)
    ap.add_argument("--orig-queries-dir", required=True)
    ap.add_argument("--inst-queries-dir", required=True)
    ap.add_argument("--out-dir", required=True)
    ap.add_argument("--host", default="127.0.0.1")
    ap.add_argument("--port", type=int, default=5432)
    ap.add_argument("--user", default="postgres")
    ap.add_argument("--password", default=os.environ.get("PGPASSWORD", "postgres"))
    ap.add_argument("--psql", default=PSQL_DEFAULT)
    ap.add_argument("--runs", type=int, default=3)
    ap.add_argument("--skip-explain", action="store_true", help="Reuse cached plans in out-dir")
    args = ap.parse_args()

    out_dir = Path(args.out_dir).resolve()
    raw_plans_dir = out_dir / "raw_plans"
    syn_plans_dir = out_dir / "syn_plans"
    raw_plans_dir.mkdir(parents=True, exist_ok=True)
    syn_plans_dir.mkdir(parents=True, exist_ok=True)

    orig_qdir = Path(args.orig_queries_dir)
    inst_qdir = Path(args.inst_queries_dir)
    sql_files = sorted([p for p in orig_qdir.iterdir() if p.is_file() and p.suffix.lower() == ".sql"], key=extract_query_num)

    # Use self-contained metric calculators matching the ASE '26 evaluation definitions
    per_query = []
    for sql_file in sql_files:
        stem = sql_file.stem
        inst_file = find_instantiated_sql(inst_qdir, stem)
        raw_plan_file = raw_plans_dir / f"{stem}_plan.json"
        syn_plan_file = syn_plans_dir / f"{stem}_plan.json"

        if inst_file is None:
            per_query.append({
                "query": f"Q{stem}", "status": "MISSING_SQL", "reason": "instantiated SQL not found",
                "scc_re": None, "jcc_re": None, "lat_re": None,
            })
            continue

        if not args.skip_explain:
            orig_sql = sql_file.read_text(encoding="utf-8").strip()
            syn_sql = inst_file.read_text(encoding="utf-8").strip()
            print(f"[Q{stem}] Running EXPLAIN ANALYZE ({args.runs} runs)...", flush=True)
            try:
                raw_runs = [run_explain_json(args.psql, args.host, args.port, args.user, args.password, args.orig_db, orig_sql) for _ in range(args.runs)]
                raw_avg = average_plan_timings(raw_runs)
                raw_plan_file.write_text(json.dumps([raw_avg], indent=2), encoding="utf-8")
            except Exception as e:
                per_query.append({"query": f"Q{stem}", "status": "RAW_ERROR", "reason": str(e), "scc_re": None, "jcc_re": None, "lat_re": None})
                continue
            try:
                syn_runs = [run_explain_json(args.psql, args.host, args.port, args.user, args.password, args.syn_db, syn_sql) for _ in range(args.runs)]
                syn_avg = average_plan_timings(syn_runs)
                syn_plan_file.write_text(json.dumps([syn_avg], indent=2), encoding="utf-8")
            except Exception as e:
                per_query.append({"query": f"Q{stem}", "status": "SYN_ERROR", "reason": str(e), "scc_re": None, "jcc_re": None, "lat_re": None})
                continue

        if not raw_plan_file.exists() or not syn_plan_file.exists():
            per_query.append({"query": f"Q{stem}", "status": "MISSING_PLAN", "reason": "plan json missing", "scc_re": None, "jcc_re": None, "lat_re": None})
            continue

        status, reason, raw_time, syn_time = compare_plan_pair(str(raw_plan_file), str(syn_plan_file))
        scc_re = jcc_re = lat_re = None
        if status in ("FULL_MATCH", "JOIN_ORDER_MATCH"):
            fe, je = calc_cardinality_errors(str(raw_plan_file), str(syn_plan_file))
            if fe >= 0:
                scc_re = min(float(fe), 100.0)
            if je >= 0:
                jcc_re = min(float(je), 100.0)
            le = calc_latency_error(str(raw_plan_file), str(syn_plan_file))
            if le >= 0:
                lat_re = min(float(le), 100.0)

        per_query.append({
            "query": f"Q{stem}",
            "status": status,
            "reason": reason or "",
            "raw_time_ms": round(raw_time, 3) if raw_time is not None else None,
            "syn_time_ms": round(syn_time, 3) if syn_time is not None else None,
            "scc_re": round(scc_re, 4) if scc_re is not None else None,
            "jcc_re": round(jcc_re, 4) if jcc_re is not None else None,
            "lat_re": round(lat_re, 4) if lat_re is not None else None,
        })
        print(f"  -> {status:16s} SCC={scc_re if scc_re is not None else 'N/A'}  JCC={jcc_re if jcc_re is not None else 'N/A'}  LAT={lat_re if lat_re is not None else 'N/A'}  {reason or ''}", flush=True)

    total = len(per_query)
    full_match = sum(1 for r in per_query if r["status"] == "FULL_MATCH")
    join_match = sum(1 for r in per_query if r["status"] == "JOIN_ORDER_MATCH")
    consistent = full_match + join_match
    inconsistent = total - consistent

    def mean_valid_all(field: str) -> tuple[float, float, int]:
        valid = [r[field] for r in per_query if r["status"] in ("FULL_MATCH", "JOIN_ORDER_MATCH") and r[field] is not None]
        allq = [r[field] if (r["status"] in ("FULL_MATCH", "JOIN_ORDER_MATCH") and r[field] is not None) else 100.0 for r in per_query]
        return (statistics.mean(valid) if valid else 100.0), (statistics.mean(allq) if allq else 100.0), len(valid)

    scc_valid, scc_all, scc_n = mean_valid_all("scc_re")
    jcc_valid, jcc_all, jcc_n = mean_valid_all("jcc_re")
    lat_valid, lat_all, lat_n = mean_valid_all("lat_re")

    summary = {
        "orig_db": args.orig_db,
        "syn_db": args.syn_db,
        "total_queries": total,
        "consistent": consistent,
        "full_match": full_match,
        "join_order_match": join_match,
        "inconsistent": inconsistent,
        "scc_re_valid_pct": round(scc_valid, 2),
        "scc_re_all_pct": round(scc_all, 2),
        "scc_valid_count": scc_n,
        "jcc_re_valid_pct": round(jcc_valid, 2),
        "jcc_re_all_pct": round(jcc_all, 2),
        "jcc_valid_count": jcc_n,
        "lat_re_valid_pct": round(lat_valid, 2),
        "lat_re_all_pct": round(lat_all, 2),
        "lat_valid_count": lat_n,
        "per_query": per_query,
    }

    (out_dir / "reproduction_summary.json").write_text(json.dumps(summary, indent=2), encoding="utf-8")
    with open(out_dir / "reproduction_per_query.csv", "w", newline="", encoding="utf-8") as cf:
        w = csv.DictWriter(cf, fieldnames=["query", "status", "raw_time_ms", "syn_time_ms", "scc_re", "jcc_re", "lat_re", "reason"])
        w.writeheader()
        w.writerows(per_query)

    print("\n=== REPRODUCTION FIDELITY SUMMARY ===")
    print(f"DBs: {args.orig_db} vs {args.syn_db}")
    print(f"Table 1: Consistent = {consistent} ({join_match}) / {total}  [FULL={full_match}, JOIN_ORDER={join_match}, INCONSISTENT={inconsistent}]")
    print(f"Fig 5 SCC RE:     Valid(n={scc_n}) = {scc_valid:.2f}%  |  All = {scc_all:.2f}%")
    print(f"Fig 5 JCC RE:     Valid(n={jcc_n}) = {jcc_valid:.2f}%  |  All = {jcc_all:.2f}%")
    print(f"Fig 5 Latency RE: Valid(n={lat_n}) = {lat_valid:.2f}%  |  All = {lat_all:.2f}%")
    print(f"Saved to {out_dir / 'reproduction_summary.json'}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
