"""Command-line interface for MINNE Stage 1."""

from __future__ import annotations

import argparse
import json
import os
import pathlib
import sys
from typing import Sequence

from minne.embedder import default_model_dir, fetch_bge_model
from minne.eval_suite import run_eval
from minne.store import (
    build_index,
    default_state_dir,
    default_telemetry_log,
    index_status,
    search_index,
    verify_all_spans,
)


def _discover_repo_root() -> pathlib.Path:
    cwd = pathlib.Path.cwd().resolve()
    for cand in (cwd, *cwd.parents):
        if (cand / "docs").is_dir() and ((cand / ".jj").exists() or (cand / "MODULE.bazel").is_file()):
            return cand
    here = pathlib.Path(__file__).resolve()
    for cand in here.parents:
        if (cand / "docs").is_dir() and ((cand / ".jj").exists() or (cand / "MODULE.bazel").is_file()):
            return cand
    return cwd


def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(
        prog="minne",
        description="Local-first Xanadu-anchored FTS5 + CPU ONNX mmap memory index.",
    )
    sub = p.add_subparsers(dest="command", required=True)

    p_idx = sub.add_parser("index", help="Index docs/, docs/archive/, and projects/second-brain/.")
    p_idx.add_argument("--root", type=pathlib.Path, default=None, help="Repository root directory.")
    p_idx.add_argument("--state-dir", type=pathlib.Path, default=None, help="Index state directory.")
    p_idx.add_argument("--model-dir", type=pathlib.Path, default=None, help="Cached ONNX model directory.")
    p_idx.add_argument("--no-dense", action="store_true", help="Build FTS5-only index without ONNX vectors.")
    p_idx.add_argument("--batch-size", type=int, default=16, help="ONNX passage batch size.")
    p_idx.add_argument("--json", action="store_true", dest="as_json", help="Emit JSON output.")

    p_search = sub.add_parser("search", help="Read-only bounded-budget search over the index.")
    p_search.add_argument("query", nargs="+", help="Search query text.")
    p_search.add_argument("--state-dir", type=pathlib.Path, default=None, help="Index state directory.")
    p_search.add_argument("--model-dir", type=pathlib.Path, default=None, help="Cached ONNX model directory.")
    p_search.add_argument(
        "--mode", choices=("auto", "fts5", "dense", "hybrid"), default="auto", help="Retrieval mode."
    )
    p_search.add_argument("--limit", type=int, default=5, help="Maximum hits to return.")
    p_search.add_argument("--budget", type=int, default=1500, help="Maximum output token budget.")
    arch_grp = p_search.add_mutually_exclusive_group()
    arch_grp.add_argument("--include-archived", action="store_true", default=True, help="Include archived docs.")
    arch_grp.add_argument("--no-archived", action="store_false", dest="include_archived", help="Exclude archived docs.")
    p_search.add_argument("--status", default=None, help="Filter by doc_status (e.g. evergreen, living, archived).")
    ver_grp = p_search.add_mutually_exclusive_group()
    ver_grp.add_argument("--verify", action="store_true", default=True, help="Verify returned spans live on disk.")
    ver_grp.add_argument("--no-verify", action="store_false", dest="verify", help="Skip live disk span checks.")
    p_search.add_argument("--caller", default="cli", help="Caller tag for telemetry (cli or varv).")
    p_search.add_argument("--session", default=None, help="Conversation/session ID for telemetry joins.")
    p_search.add_argument("--wf-run", default=None, help="Workflow run ID for telemetry joins.")
    p_search.add_argument("--telemetry-log", type=pathlib.Path, default=None, help="Optional JSONL telemetry log path.")
    p_search.add_argument("--no-telemetry", action="store_true", help="Disable telemetry logging for this call.")
    p_search.add_argument("--json", action="store_true", dest="as_json", help="Emit JSON output.")

    p_ver = sub.add_parser("verify-spans", help="Verify all indexed Xanadu byte spans against live files.")
    p_ver.add_argument("--state-dir", type=pathlib.Path, default=None, help="Index state directory.")
    p_ver.add_argument("--root", type=pathlib.Path, default=None, help="Override repository root for span lookup.")
    p_ver.add_argument("--json", action="store_true", dest="as_json", help="Emit JSON output.")

    p_stat = sub.add_parser("status", help="Show index, vecidx, ONNX model, and telemetry status.")
    p_stat.add_argument("--state-dir", type=pathlib.Path, default=None, help="Index state directory.")
    p_stat.add_argument("--model-dir", type=pathlib.Path, default=None, help="Cached ONNX model directory.")
    p_stat.add_argument("--telemetry-log", type=pathlib.Path, default=None, help="Telemetry JSONL path.")
    p_stat.add_argument("--json", action="store_true", dest="as_json", help="Emit JSON output.")

    p_fetch = sub.add_parser("fetch-model", help="Download and cache bge-small-en-v1.5 ONNX weights + vocab.txt.")
    p_fetch.add_argument("--model-dir", type=pathlib.Path, default=None, help="Destination model directory.")
    p_fetch.add_argument("--variant", choices=("fp32", "int8"), default="int8", help="ONNX precision variant.")
    p_fetch.add_argument("--json", action="store_true", dest="as_json", help="Emit JSON output.")

    p_eval = sub.add_parser("eval", help="Run Part A unboosted retrieval ablation and Part B rollover replay.")
    p_eval.add_argument("--root", type=pathlib.Path, default=None, help="Repository root directory.")
    p_eval.add_argument("--state-dir", type=pathlib.Path, default=None, help="Index state directory.")
    p_eval.add_argument("--model-dir", type=pathlib.Path, default=None, help="Cached ONNX model directory.")
    p_eval.add_argument("--part", choices=("all", "a", "b"), default="all", help="Evaluation part to run.")
    p_eval.add_argument("--rebuild", action="store_true", help="Force fresh index rebuild before eval.")
    p_eval.add_argument("--benchmark", type=pathlib.Path, default=None, help="Custom benchmark JSON path.")
    p_eval.add_argument("--telemetry-log", type=pathlib.Path, default=None, help="Telemetry JSONL path.")
    p_eval.add_argument("--conversations-dir", type=pathlib.Path, default=None, help="varv conversations root for 14-day telemetry joins.")
    p_eval.add_argument("--window-days", type=int, default=14, help="Trailing telemetry window in days.")
    p_eval.add_argument("--out-json", type=pathlib.Path, default=None, help="Write JSON report to path.")
    p_eval.add_argument("--out-html", type=pathlib.Path, default=None, help="Write self-contained HTML report to path.")
    p_eval.add_argument("--json", action="store_true", dest="as_json", help="Emit JSON output.")

    return p


def main(argv: Sequence[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(list(argv) if argv is not None else None)
    state_dir = args.state_dir if getattr(args, "state_dir", None) is not None else default_state_dir()
    model_dir = args.model_dir if getattr(args, "model_dir", None) is not None else default_model_dir()

    if args.command == "index":
        root = args.root if args.root is not None else _discover_repo_root()
        info = build_index(
            root,
            state_dir,
            model_dir=model_dir,
            enable_dense=not args.no_dense,
            batch_size=args.batch_size,
        )
        if args.as_json:
            print(json.dumps(info, indent=2))
        else:
            print(
                f"Indexed {info['documents']} docs ({info['spans']} spans, {info['total_tokens_est']} est tokens) "
                f"in {info['total_build_ms']:.1f} ms [{info['mode']}]"
            )
            print(f"DB: {info['db_path']} ({info['db_bytes'] / 1024:.1f} KiB)")
            if info["dense_built"]:
                print(
                    f"VecIdx: {info['vecidx_path']} ({info['vecidx_bytes'] / 1024:.1f} KiB, "
                    f"{info['dense_chunks_per_sec']:.1f} chunks/s, variant={info['model_variant']})"
                )
            else:
                print(f"Dense skipped: {info['dense_reason']}")
        return 0

    if args.command == "search":
        query_text = " ".join(args.query).strip()
        if not query_text:
            print("minne search: query must be non-empty", file=sys.stderr)
            return 2
        tlog = None if args.no_telemetry else (
            args.telemetry_log if args.telemetry_log is not None else default_telemetry_log(state_dir)
        )
        session_id = args.session or os.environ.get("MINNE_SESSION") or (
            pathlib.Path(os.environ["VARV_PORT_FILE"]).parent.name
            if os.environ.get("VARV_PORT_FILE")
            else None
        )
        wf_run = args.wf_run or os.environ.get("WF_RUN")
        try:
            res = search_index(
                state_dir,
                query_text,
                model_dir=model_dir,
                mode=args.mode,
                limit=max(1, args.limit),
                budget_tokens=max(32, args.budget),
                include_archived=args.include_archived,
                status_filter=args.status,
                verify=args.verify,
                caller=args.caller,
                session_id=session_id,
                wf_run=wf_run,
                telemetry_log=tlog,
            )
        except FileNotFoundError as exc:
            print(f"{exc}. Run: minne index", file=sys.stderr)
            return 3
        if args.as_json:
            print(json.dumps(res, indent=2))
        else:
            print(res["formatted"])
        return 0

    if args.command == "verify-spans":
        try:
            res = verify_all_spans(state_dir, repo_root=args.root)
        except FileNotFoundError as exc:
            print(f"{exc}. Run: minne index", file=sys.stderr)
            return 3
        if args.as_json:
            print(json.dumps(res, indent=2))
        else:
            c = res["counts"]
            print(
                f"verify-spans: total={res['total_spans']} OK={c.get('OK', 0)} "
                f"shifted={c.get('DRIFT_OFFSET_SHIFTED_REANCHORED', 0)} "
                f"mutated={c.get('DRIFT_CONTENT_MUTATED', 0)} "
                f"oob={c.get('DRIFT_TRUNCATED_OOB', 0)} "
                f"missing={c.get('MISSING_FILE', 0)} ({res['elapsed_ms']:.1f} ms)"
            )
            for fail in res["failures"][:10]:
                print(f"  DRIFT span={fail['span_id']} {fail['rel_path']} ({fail['status']})")
        return 0 if res["all_ok"] else 1

    if args.command == "status":
        st = index_status(state_dir, model_dir=model_dir, telemetry_log=args.telemetry_log)
        if args.as_json:
            print(json.dumps(st, indent=2))
        else:
            print(f"state_dir: {st['state_dir']}")
            print(f"db: {'present' if st['db_exists'] else 'missing'} ({st['db_bytes'] / 1024:.1f} KiB)")
            print(f"vecidx: {'present' if st['vecidx_exists'] else 'missing'} ({st['vecidx_bytes'] / 1024:.1f} KiB)")
            if st["db_exists"]:
                print(
                    f"docs={st['documents']} (archived={st['archived_documents']}) "
                    f"spans={st['spans']} mode={st.get('meta', {}).get('mode', 'unknown')}"
                )
            print(
                f"onnx: ready={st['model']['ready']} ort={st['model']['ort_version']} "
                f"variant={st['model']['variant']} ({st['model']['reason']})"
            )
            tel = st["telemetry"]
            print(f"telemetry: events={tel.get('events', 0)} varv_calls={tel.get('varv_calls', 0)}")
        return 0

    if args.command == "fetch-model":
        res = fetch_bge_model(model_dir=model_dir, variant=args.variant)
        if args.as_json:
            print(json.dumps(res, indent=2))
        else:
            print(f"Cached {res['model_id']} ({res['variant']}) in {res['model_dir']}")
            for fn, finfo in res["files"].items():
                print(f"  {fn}: {finfo['bytes'] / (1024 * 1024):.2f} MiB sha256={finfo['sha256'][:16]}")
        return 0

    if args.command == "eval":
        root = args.root if args.root is not None else _discover_repo_root()
        res = run_eval(
            root,
            state_dir,
            model_dir=model_dir,
            part=args.part,
            rebuild=args.rebuild,
            benchmark_path=args.benchmark,
            telemetry_log=args.telemetry_log,
            conversations_dir=args.conversations_dir,
            window_days=args.window_days,
            out_json=args.out_json,
            out_html=args.out_html,
        )
        if args.as_json:
            print(json.dumps(res, indent=2))
        else:
            if "part_a" in res:
                pa = res["part_a"]
                print(f"Part A ({pa['query_count']} unseen queries, boosts={pa['boosts_used']}, VmHWM={pa['peak_rss_vmhwm_mib']} MiB):")
                for name, a in pa["arms"].items():
                    print(
                        f"  {name:6s} | P@5={a['mean_p_at_5']:.3f} MRR={a['mean_mrr']:.3f} "
                        f"EvCov@5={a['mean_ev_cov_at_5']:.3f} "
                        f"NonArchP@5={a['current_non_archived_p_at_5']:.3f} ArchRec@5={a['archived_recall_at_5']:.3f} "
                        f"warm={a['warm_latency_p50_ms']:.2f}/{a['warm_latency_p99_ms']:.2f}ms "
                        f"cold={a['cold_latency_p50_ms']:.2f}/{a['cold_latency_p99_ms']:.2f}ms"
                    )
                if pa.get("dense_note"):
                    print(f"  note: {pa['dense_note']}")
            if "part_b" in res:
                pb = res["part_b"]
                rs = pb["replay_summary"]
                print(
                    f"Part B ({rs['scenarios']} scenarios, mode={pb['mode_used']}): "
                    f"Hit@5={rs['hit_at_5_rate']:.3f} Hit@1={rs['hit_at_1_rate']:.3f} "
                    f"ScarHit@5={rs['scar_hit_at_5_rate']:.3f} "
                    f"mean_tok={rs['mean_pull_tokens']:.0f} max_tok={rs['max_pull_tokens']} "
                    f"mean_lat={rs['mean_pull_latency_ms']:.2f}ms"
                )
        return 0

    return 2


if __name__ == "__main__":
    raise SystemExit(main())
