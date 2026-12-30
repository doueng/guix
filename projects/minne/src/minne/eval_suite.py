"""Two-part measurement suite for MINNE Stage 1:
  Part A: Unboosted 25-query retrieval ablation (FTS5 BM25 vs Dense CPU ONNX vs Hybrid RRF)
          measuring P@5, MRR, Passage Evidence Cov@5, stale/archived-doc precision,
          warm & cold query p50/p99 latency, and peak RSS (VmHWM).
  Part B: varv rollover / orientation replay harness anchored to docs/continuation-vs-compaction.html
          plus 14-day post-landing telemetry summary.
"""

from __future__ import annotations

import datetime
import hashlib
import html as html_mod
import json
import os
import pathlib
import re
import resource
import statistics
import subprocess
import sys
import time
from typing import Any

from minne.embedder import OnnxBgeEmbedder, detect_model
from minne.store import (
    build_index,
    db_path_for,
    default_telemetry_log,
    index_status,
    load_telemetry_events,
    search_index,
    summarize_telemetry,
    vecidx_path_for,
)
from minne.vecidx import MmapVecIndex, evict_file_cache

BASELINE_ROLLOVER_MEDIAN_CALLS = 5
BASELINE_ROLLOVER_MEDIAN_SECONDS = 14.0
BASELINE_ROLLOVER_MEDIAN_TOKENS = 12400
BASELINE_ROLLOVER_P90_CALLS = 7
BASELINE_ROLLOVER_P90_TOKENS = 21700
BASELINE_ROLLOVER_COUNT = 74

# Realistic orientation & scar-avoidance scenarios drawn from docs/continuation-vs-compaction.html
# and real post-mortems in docs/archive/ to measure pull-tool retrieval against manual grep/read loops.
ROLLOVER_SCENARIOS = [
    {
        "id": "R01",
        "kind": "rollover_policy",
        "query": "varv continuation rollover orientation calls tokens handoff notice",
        "expected_doc": "docs/continuation-vs-compaction.html",
        "manual_calls_est": 5,
        "manual_tokens_est": 12400,
    },
    {
        "id": "R02",
        "kind": "scar_lookup",
        "query": "segel netem seven IPC bugs fixed commit",
        "expected_doc": "docs/archive/segel-netem.html",
        "manual_calls_est": 4,
        "manual_tokens_est": 7800,
    },
    {
      "id": "R03",
      "kind": "scar_lookup",
      "query": "M1 16GB RAM shortage zram swap pressure perf audit",
      "expected_doc": "docs/archive/perf-audit-2026-12-13.html",
      "manual_calls_est": 4,
      "manual_tokens_est": 8200,
    },
    {
      "id": "R04",
      "kind": "scar_lookup",
      "query": "popup flicker segel frame boundary commit contract",
      "expected_doc": "docs/archive/flicker-architecture.html",
      "manual_calls_est": 4,
      "manual_tokens_est": 6900,
    },
    {
      "id": "R05",
      "kind": "scar_lookup",
      "query": "varv memory leak heap bloat rss postmortem",
      "expected_doc": "docs/archive/varv-memory.html",
      "manual_calls_est": 5,
      "manual_tokens_est": 9400,
    },
    {
      "id": "R06",
      "kind": "scar_lookup",
      "query": "ane-d resident memory cap watts governor fp16 matmul templates",
      "expected_doc": "docs/ane-coprocessor-design.html",
      "manual_calls_est": 5,
      "manual_tokens_est": 10500,
    },
    {
      "id": "R07",
      "kind": "operational_orient",
      "query": "monorepo-check tier 1 fast bazel guix-builder CI",
      "expected_doc": "docs/ci-cd-design.html",
      "manual_calls_est": 4,
      "manual_tokens_est": 7600,
    },
    {
      "id": "R08",
      "kind": "operational_orient",
      "query": "test-display nested segel off-screen E2E testing",
      "expected_doc": "docs/test-display.html",
      "manual_calls_est": 3,
      "manual_tokens_est": 5400,
    },
    {
      "id": "R09",
      "kind": "scar_lookup",
      "query": "duplicate Home Shepherd daemons multiple logins per user",
      "expected_doc": "docs/archive/shepherd-multi-login.html",
      "manual_calls_est": 4,
      "manual_tokens_est": 7100,
    },
    {
      "id": "R10",
      "kind": "scar_lookup",
      "query": "bindgen CONFIG_SCHEDSTATS Rust kernel struct layout mismatch",
      "expected_doc": "docs/archive/bindgen-schedstats.html",
      "manual_calls_est": 4,
      "manual_tokens_est": 6800,
    },
    {
      "id": "R11",
      "kind": "operational_orient",
      "query": "what needs reloading after editing Shepherd Guix home Chrome extension",
      "expected_doc": "docs/reloading.html",
      "manual_calls_est": 3,
      "manual_tokens_est": 5100,
    },
    {
      "id": "R12",
      "kind": "scar_lookup",
      "query": "Wayland clipboard Cmd+C copy paste did nothing",
      "expected_doc": "docs/archive/clipboard.html",
      "manual_calls_est": 4,
      "manual_tokens_est": 6500,
    },
]


def read_vmhwm_mib() -> float:
    status_path = pathlib.Path("/proc/self/status")
    if status_path.is_file():
        for line in status_path.read_text(encoding="utf-8", errors="replace").splitlines():
            if line.startswith("VmHWM:"):
                m = re.search(r"(\d+)\s+kB", line)
                if m:
                    return round(int(m.group(1)) / 1024.0, 2)
    ru = resource.getrusage(resource.RUSAGE_SELF)
    return round(ru.ru_maxrss / 1024.0, 2)


def default_benchmark_path() -> pathlib.Path:
    return pathlib.Path(__file__).resolve().parents[2] / "eval" / "benchmark_queries.json"


def load_benchmark_queries(path: pathlib.Path | None = None) -> dict[str, Any]:
    p = path if path is not None else default_benchmark_path()
    data = json.loads(p.read_text(encoding="utf-8"))
    if data.get("boosts_used", 0) != 0:
        raise ValueError("benchmark must strictly enforce boosts_used == 0")
    if len(data.get("queries", [])) < 20:
        raise ValueError("benchmark must contain at least 20 unseen queries")
    return data


def _percentile(sorted_vals: list[float], pct: float) -> float:
    if not sorted_vals:
        return 0.0
    idx = min(len(sorted_vals) - 1, int((len(sorted_vals) * pct) / 100.0))
    return round(sorted_vals[idx], 3)


def _score_arm(
    state_dir: pathlib.Path,
    queries: list[dict[str, Any]],
    *,
    mode: str,
    model_dir: pathlib.Path | None,
    embedder: OnnxBgeEmbedder | None,
    vec_index: MmapVecIndex | None,
    warm_repeats: int = 3,
    cold_sample_count: int = 5,
) -> dict[str, Any]:
    p5_scores: list[float] = []
    mrr_scores: list[float] = []
    ev_cov_scores: list[float] = []
    current_non_archived_p5: list[float] = []
    current_rank1_clean: list[float] = []
    archived_target_p5: list[float] = []
    archived_labeled_ok: list[float] = []
    per_query: list[dict[str, Any]] = []
    warm_latencies_ms: list[float] = []
    cold_latencies_ms: list[float] = []
    vec_path = vecidx_path_for(state_dir)

    # Cold sample runs with POSIX_FADV_DONTNEED before opening db/mmap.
    db_path = db_path_for(state_dir)
    for q in queries[: min(cold_sample_count, len(queries))]:
        if mode in ("fts5", "hybrid") and db_path.is_file():
            evict_file_cache(db_path)
        if mode in ("dense", "hybrid") and vec_path.is_file():
            evict_file_cache(vec_path)
        res = search_index(
            state_dir,
            q["query"],
            model_dir=model_dir,
            mode=mode,
            limit=5,
            budget_tokens=1500,
            include_archived=True,
            verify=False,
            embedder=embedder,
            vec_index=None,
            evict_cold=(mode in ("dense", "hybrid")),
        )
        cold_latencies_ms.append(float(res["latency_ms"]))

    for q in queries:
        res = search_index(
            state_dir,
            q["query"],
            model_dir=model_dir,
            mode=mode,
            limit=5,
            budget_tokens=1500,
            include_archived=True,
            verify=False,
            embedder=embedder,
            vec_index=vec_index,
        )
        hits = res["hits"]
        expected = set(q["expected_docs"])
        p5 = sum(1 for h in hits if h["rel_path"] in expected) / 5.0
        rr = 0.0
        for rank, h in enumerate(hits, start=1):
            if h["rel_path"] in expected:
                rr = 1.0 / rank
                break

        # Passage Evidence Cov@5 checks primary-source raw passages only.
        combined_passages = " ".join(
            f"{h['title']} {h['section']} {h['clean_text']}" for h in hits
        ).lower()
        ev_terms = [t.lower() for t in q.get("evidence_terms", [])]
        ev_cov = (
            sum(1 for t in ev_terms if t in combined_passages) / len(ev_terms)
            if ev_terms
            else 1.0
        )

        expect_arch = q.get("expect_archived")
        if expect_arch is False and hits:
            non_arch = sum(1 for h in hits if not h["is_archived"]) / len(hits)
            current_non_archived_p5.append(non_arch)
            current_rank1_clean.append(1.0 if not hits[0]["is_archived"] else 0.0)
        elif expect_arch is True and hits:
            arch_hit = sum(1 for h in hits if h["is_archived"] and h["rel_path"] in expected) / len(hits)
            archived_target_p5.append(arch_hit)
            labeled = 1.0 if any(h["is_archived"] and h["rel_path"] in expected for h in hits) else 0.0
            archived_labeled_ok.append(labeled)

        p5_scores.append(p5)
        mrr_scores.append(rr)
        ev_cov_scores.append(ev_cov)
        per_query.append(
            {
                "id": q["id"],
                "category": q["category"],
                "expect_archived": expect_arch,
                "p_at_5": round(p5, 3),
                "rr": round(rr, 3),
                "ev_cov_at_5": round(ev_cov, 3),
                "top_docs": [h["rel_path"] for h in hits[:3]],
                "top_archived": [h["is_archived"] for h in hits[:3]],
                "tokens_used": res["tokens_used"],
            }
        )

    for _ in range(warm_repeats):
        for q in queries:
            res = search_index(
                state_dir,
                q["query"],
                model_dir=model_dir,
                mode=mode,
                limit=5,
                budget_tokens=1500,
                include_archived=True,
                verify=False,
                embedder=embedder,
                vec_index=vec_index,
            )
            warm_latencies_ms.append(float(res["latency_ms"]))

    warm_latencies_ms.sort()
    cold_latencies_ms.sort()
    return {
        "mode": mode,
        "queries": len(queries),
        "mean_p_at_5": round(statistics.fmean(p5_scores), 4),
        "mean_mrr": round(statistics.fmean(mrr_scores), 4),
        "mean_ev_cov_at_5": round(statistics.fmean(ev_cov_scores), 4),
        "current_non_archived_p_at_5": round(statistics.fmean(current_non_archived_p5), 4)
        if current_non_archived_p5
        else 0.0,
        "current_rank1_non_archived": round(statistics.fmean(current_rank1_clean), 4)
        if current_rank1_clean
        else 0.0,
        "archived_target_p_at_5": round(statistics.fmean(archived_target_p5), 4)
        if archived_target_p5
        else 0.0,
        "archived_recall_at_5": round(statistics.fmean(archived_labeled_ok), 4)
        if archived_labeled_ok
        else 0.0,
        "warm_latency_p50_ms": _percentile(warm_latencies_ms, 50),
        "warm_latency_p99_ms": _percentile(warm_latencies_ms, 99),
        "cold_latency_p50_ms": _percentile(cold_latencies_ms, 50),
        "cold_latency_p99_ms": _percentile(cold_latencies_ms, 99),
        "cold_latency_note": "evicts db/vecidx page cache via POSIX_FADV_DONTNEED with ORT session resident",
        "warm_samples": len(warm_latencies_ms),
        "cold_samples": len(cold_latencies_ms),
        "per_query": per_query,
    }


def _measure_cli_cold_start_ms(
    state_dir: pathlib.Path,
    query: str,
    *,
    mode: str,
    model_dir: pathlib.Path | None,
) -> float | None:
    """Measure one real subprocess invocation including Python + ONNX Runtime + model load."""
    bin_path = pathlib.Path(__file__).resolve().parents[2] / "bin" / "minne"
    if not bin_path.is_file():
        return None
    cmd = [
        str(bin_path),
        "search",
        "--state-dir",
        str(state_dir),
        "--mode",
        mode,
        "--limit",
        "5",
        "--no-verify",
        "--no-telemetry",
    ]
    if model_dir is not None:
        cmd.extend(["--model-dir", str(model_dir)])
    cmd.extend(["--", query])
    env = dict(os.environ)
    env.setdefault("MINNE_PYTHON", sys.executable)
    t0 = time.perf_counter()
    proc = subprocess.run(cmd, env=env, capture_output=True, text=True, timeout=60, check=False)
    if proc.returncode != 0:
        return None
    return round((time.perf_counter() - t0) * 1000.0, 2)


def run_part_a(
    state_dir: pathlib.Path,
    *,
    model_dir: pathlib.Path | None = None,
    benchmark_path: pathlib.Path | None = None,
) -> dict[str, Any]:
    bench = load_benchmark_queries(benchmark_path)
    queries = bench["queries"]
    model_st = detect_model(model_dir)
    vec_exists = vecidx_path_for(state_dir).is_file()

    arms: dict[str, Any] = {}
    arms["fts5"] = _score_arm(
        state_dir, queries, mode="fts5", model_dir=model_dir, embedder=None, vec_index=None
    )

    dense_note = None
    if model_st.ready and vec_exists:
        embedder = OnnxBgeEmbedder(model_dir)
        with MmapVecIndex(vecidx_path_for(state_dir)) as vi:
            arms["dense"] = _score_arm(
                state_dir, queries, mode="dense", model_dir=model_dir, embedder=embedder, vec_index=vi
            )
            arms["hybrid"] = _score_arm(
                state_dir, queries, mode="hybrid", model_dir=model_dir, embedder=embedder, vec_index=vi
            )
    else:
        dense_note = (
            f"Dense/Hybrid skipped: {model_st.reason}. "
            "Run `minne fetch-model && minne index` to benchmark CPU ONNX bge-small-en-v1.5."
        )

    cli_cold_start_ms: dict[str, float] = {}
    sample_q = queries[0]["query"]
    for arm_name in arms:
        ms = _measure_cli_cold_start_ms(state_dir, sample_q, mode=arm_name, model_dir=model_dir)
        if ms is not None:
            cli_cold_start_ms[arm_name] = ms

    return {
        "benchmark_version": bench["benchmark_version"],
        "boosts_used": 0,
        "query_count": len(queries),
        "model": model_st.to_dict(),
        "dense_evaluated": "dense" in arms,
        "dense_note": dense_note,
        "arms": arms,
        "cli_cold_start_ms": cli_cold_start_ms,
        "peak_rss_vmhwm_mib": read_vmhwm_mib(),
    }


def _default_conversations_dir() -> pathlib.Path:
    env_dir = os.environ.get("VARV_CONVERSATIONS_DIR")
    if env_dir:
        return pathlib.Path(env_dir).expanduser()
    xdg = os.environ.get("XDG_DATA_HOME", str(pathlib.Path.home() / ".local/share"))
    return pathlib.Path(xdg) / "bbh" / "conversations"


_EDIT_MARKER_RE = re.compile(r"\((?:edit!|write!)(?=[\s)])")
_MEMORY_SEARCH_MARKER_RE = re.compile(r"\(memory-search(?=[\s)])")
_MEMORY_SEARCH_LITERAL_RE = re.compile(r'\(memory-search\s+"((?:[^"\\]|\\.)*)"')
_ORIENT_READ_RE = re.compile(r"\((?:read-lines|outline|grep|ls|history|memory-search)(?=[\s)])")


def _extract_tool_call_code(tc: Any) -> tuple[str, str]:
    """Return (tool_name, decoded_code_or_args) from an OpenAI/varv tool_calls entry."""
    if not isinstance(tc, dict):
        return "", str(tc)
    fn = tc.get("function") if isinstance(tc.get("function"), dict) else tc
    name = str(fn.get("name") or "")
    raw_args = fn.get("arguments")
    if isinstance(raw_args, str):
        try:
            parsed = json.loads(raw_args)
            if isinstance(parsed, dict) and isinstance(parsed.get("code"), str):
                return name, parsed["code"]
            return name, raw_args
        except json.JSONDecodeError:
            return name, raw_args
    if isinstance(raw_args, dict):
        if isinstance(raw_args.get("code"), str):
            return name, raw_args["code"]
        return name, json.dumps(raw_args, ensure_ascii=False)
    return name, ""


def _extract_query_sha12s(code: str) -> set[str]:
    hashes: set[str] = set()
    for m in _MEMORY_SEARCH_LITERAL_RE.finditer(code):
        raw_q = m.group(1)
        try:
            q = json.loads(f'"{raw_q}"').strip()
        except json.JSONDecodeError:
            q = raw_q.strip()
        if q:
            hashes.add(hashlib.sha256(q.encode("utf-8")).hexdigest()[:12])
    return hashes


def _analyze_transcript_file(msg_path: pathlib.Path) -> dict[str, Any]:
    """Count orientation calls before first edit and detect pre-edit vs post-edit memory-search usage."""
    orient_before_edit = 0
    memory_calls_before_edit = 0
    memory_calls_after_edit = 0
    pre_edit_query_sha12s: set[str] = set()
    post_edit_query_sha12s: set[str] = set()
    saw_edit = False

    def process_call(name: str, code: str, *, is_tool_call: bool) -> None:
        nonlocal orient_before_edit, memory_calls_before_edit, memory_calls_after_edit, saw_edit
        is_edit_tool = name in ("edit_file", "write_file")
        edit_m = _EDIT_MARKER_RE.search(code)
        edit_pos = 0 if is_edit_tool else (edit_m.start() if edit_m else None)

        if not saw_edit:
            if edit_pos is not None:
                prefix = code[:edit_pos]
                suffix = code[edit_pos:]
                pre_mem = len(_MEMORY_SEARCH_MARKER_RE.findall(prefix))
                post_mem = len(_MEMORY_SEARCH_MARKER_RE.findall(suffix))
                memory_calls_before_edit += pre_mem
                memory_calls_after_edit += post_mem
                pre_edit_query_sha12s.update(_extract_query_sha12s(prefix))
                post_edit_query_sha12s.update(_extract_query_sha12s(suffix))
                saw_edit = True
                return
            mem_cnt = len(_MEMORY_SEARCH_MARKER_RE.findall(code))
            if mem_cnt:
                memory_calls_before_edit += mem_cnt
                pre_edit_query_sha12s.update(_extract_query_sha12s(code))
            if is_tool_call or _ORIENT_READ_RE.search(code):
                orient_before_edit += 1
        else:
            mem_cnt = len(_MEMORY_SEARCH_MARKER_RE.findall(code))
            if mem_cnt:
                memory_calls_after_edit += mem_cnt
                post_edit_query_sha12s.update(_extract_query_sha12s(code))

    for line in msg_path.read_text(encoding="utf-8", errors="replace").splitlines():
        line = line.strip()
        if not line:
            continue
        try:
            obj = json.loads(line)
        except json.JSONDecodeError:
            continue
        if obj.get("role") != "assistant":
            continue
        tcs = obj.get("tool_calls")
        if isinstance(tcs, list) and tcs:
            for tc in tcs:
                name, code = _extract_tool_call_code(tc)
                process_call(name, code, is_tool_call=True)
        elif isinstance(obj.get("content"), str) and obj["content"].strip():
            # Fallback only for legacy/synthetic transcripts without structured tool_calls.
            process_call("", obj["content"], is_tool_call=False)

    return {
        "orientation_calls_before_first_edit": orient_before_edit,
        "memory_calls_before_first_edit": memory_calls_before_edit,
        "memory_calls_after_first_edit": memory_calls_after_edit,
        "pre_edit_query_sha12s": sorted(pre_edit_query_sha12s),
        "post_edit_query_sha12s": sorted(post_edit_query_sha12s),
        "saw_edit": saw_edit,
    }


def analyze_varv_telemetry(
    telemetry_log: pathlib.Path,
    *,
    conversations_dir: pathlib.Path | None = None,
    window_days: int = 14,
    now_utc: datetime.datetime | None = None,
) -> dict[str, Any]:
    """Compute real 14-day post-landing metrics by joining telemetry events to varv transcripts."""
    summary = summarize_telemetry(telemetry_log, window_days=window_days, now_utc=now_utc)
    events, _total = load_telemetry_events(telemetry_log, window_days=window_days, now_utc=now_utc)
    varv_events = [e for e in events if e.get("caller") == "varv"]

    by_session: dict[str, list[dict[str, Any]]] = {}
    for ev in varv_events:
        sid = str(ev.get("session_id") or "").strip()
        if sid:
            by_session.setdefault(sid, []).append(ev)

    conv_dir = conversations_dir if conversations_dir is not None else _default_conversations_dir()
    orient_with_minne: list[int] = []
    scar_sessions = 0
    scar_avoided_before_edit = 0
    joined_sessions = 0
    joined_sessions_with_edit = 0

    for sid, sevents in by_session.items():
        scar_evs = [
            e for e in sevents
            if bool(e.get("scar_hit")) and int(e.get("verified_ok", 0)) > 0
        ]
        msg_path = conv_dir / sid / "messages.jsonl"
        if msg_path.is_file():
            joined_sessions += 1
            tr = _analyze_transcript_file(msg_path)
            if tr["saw_edit"]:
                joined_sessions_with_edit += 1
            orient_with_minne.append(tr["orientation_calls_before_first_edit"])
            if scar_evs:
                scar_sessions += 1
                pre_hashes = set(tr["pre_edit_query_sha12s"])
                post_hashes = set(tr["post_edit_query_sha12s"])
                if pre_hashes or post_hashes:
                    avoided = any(str(e.get("query_sha12") or "") in pre_hashes for e in scar_evs)
                else:
                    avoided = tr["memory_calls_before_first_edit"] > 0
                if avoided:
                    scar_avoided_before_edit += 1
        elif scar_evs:
            scar_sessions += 1

    median_orient = (
        round(float(statistics.median(orient_with_minne)), 2) if orient_with_minne else None
    )
    orient_delta_vs_baseline = (
        round(BASELINE_ROLLOVER_MEDIAN_CALLS - median_orient, 2)
        if median_orient is not None
        else None
    )
    scar_avoidance_rate = (
        round(scar_avoided_before_edit / scar_sessions, 4) if scar_sessions > 0 else None
    )

    return {
        "window_days": window_days,
        "telemetry_path": str(telemetry_log),
        "conversations_dir": str(conv_dir),
        "events_in_window": summary["events"],
        "events_total": summary["events_total"],
        "varv_calls": summary["varv_calls"],
        "unique_sessions": len(by_session),
        "joined_transcript_sessions": joined_sessions,
        "joined_sessions_with_edit": joined_sessions_with_edit,
        "worker_memory_search_calls_per_session": summary["calls_per_session"],
        "hit_rate": summary.get("varv_hit_rate", 0.0),
        "scar_hit_share": summary.get("scar_hit_share", 0.0),
        "median_orientation_calls_before_first_edit": median_orient,
        "orientation_call_reduction_vs_baseline_5": orient_delta_vs_baseline,
        "scar_sessions": scar_sessions,
        "scar_avoidance_rate": scar_avoidance_rate,
    }


def run_part_b(
    state_dir: pathlib.Path,
    *,
    model_dir: pathlib.Path | None = None,
    telemetry_log: pathlib.Path | None = None,
    conversations_dir: pathlib.Path | None = None,
    window_days: int = 14,
) -> dict[str, Any]:
    model_st = detect_model(model_dir)
    vec_exists = vecidx_path_for(state_dir).is_file()
    embedder = OnnxBgeEmbedder(model_dir) if (model_st.ready and vec_exists) else None
    vi = MmapVecIndex(vecidx_path_for(state_dir)) if (embedder is not None and vec_exists) else None
    mode = "hybrid" if embedder is not None else "fts5"

    results: list[dict[str, Any]] = []
    try:
        for sc in ROLLOVER_SCENARIOS:
            res = search_index(
                state_dir,
                sc["query"],
                model_dir=model_dir,
                mode=mode,
                limit=5,
                budget_tokens=1500,
                include_archived=True,
                verify=True,
                embedder=embedder,
                vec_index=vi,
            )
            hits = res["hits"]
            hit_rank = next(
                (i for i, h in enumerate(hits, start=1) if h["rel_path"] == sc["expected_doc"]),
                None,
            )
            all_verified = all(h["span_verified"] == "OK" for h in hits)
            results.append(
                {
                    "id": sc["id"],
                    "kind": sc["kind"],
                    "query": sc["query"],
                    "expected_doc": sc["expected_doc"],
                    "hit_rank": hit_rank,
                    "hit_at_5": hit_rank is not None,
                    "hit_at_1": hit_rank == 1,
                    "tokens_emitted": res["tokens_used"],
                    "latency_ms": res["latency_ms"],
                    "spans_verified_ok": all_verified,
                    "assumed_manual_calls_est": sc["manual_calls_est"],
                    "assumed_manual_tokens_est": sc["manual_tokens_est"],
                    "pull_calls": 1,
                }
            )
    finally:
        if vi is not None:
            vi.close()

    hit_rate_5 = sum(1 for r in results if r["hit_at_5"]) / max(1, len(results))
    hit_rate_1 = sum(1 for r in results if r["hit_at_1"]) / max(1, len(results))
    scar_rows = [r for r in results if r["kind"] == "scar_lookup"]
    scar_hit_rate = sum(1 for r in scar_rows if r["hit_at_5"]) / max(1, len(scar_rows))
    mean_pull_tokens = statistics.fmean(r["tokens_emitted"] for r in results)
    mean_manual_calls = statistics.fmean(r["assumed_manual_calls_est"] for r in results)
    mean_manual_tokens = statistics.fmean(r["assumed_manual_tokens_est"] for r in results)
    mean_lat_ms = statistics.fmean(r["latency_ms"] for r in results)

    tlog = telemetry_log if telemetry_log is not None else default_telemetry_log(state_dir)
    tel_14d = analyze_varv_telemetry(
        tlog, conversations_dir=conversations_dir, window_days=window_days
    )
    return {
        "mode_used": mode,
        "empirical_baseline": {
            "source": "docs/continuation-vs-compaction.html",
            "rollovers_measured": BASELINE_ROLLOVER_COUNT,
            "median_orientation_calls": BASELINE_ROLLOVER_MEDIAN_CALLS,
            "median_orientation_seconds": BASELINE_ROLLOVER_MEDIAN_SECONDS,
            "median_orientation_tokens": BASELINE_ROLLOVER_MEDIAN_TOKENS,
            "p90_orientation_calls": BASELINE_ROLLOVER_P90_CALLS,
            "p90_orientation_tokens": BASELINE_ROLLOVER_P90_TOKENS,
        },
        "replay_summary": {
            "scenarios": len(results),
            "hit_at_5_rate": round(hit_rate_5, 4),
            "hit_at_1_rate": round(hit_rate_1, 4),
            "scar_hit_at_5_rate": round(scar_hit_rate, 4),
            "mean_pull_tokens": round(mean_pull_tokens, 1),
            "max_pull_tokens": max(r["tokens_emitted"] for r in results),
            "mean_pull_latency_ms": round(mean_lat_ms, 2),
            "assumed_manual_calls_mean": round(mean_manual_calls, 2),
            "assumed_manual_tokens_mean": round(mean_manual_tokens, 1),
            "assumption_based_call_reduction_x": round(mean_manual_calls / 1.0, 2),
            "assumption_based_token_reduction_x": round(mean_manual_tokens / max(1.0, mean_pull_tokens), 2),
            "methodology_note": (
                "Per-scenario manual call/token numbers are hand-estimated assumptions; "
                "empirical baseline is 74 real rollovers from docs/continuation-vs-compaction.html."
            ),
        },
        "scenarios": results,
        "telemetry": summarize_telemetry(tlog, window_days=window_days),
        "telemetry_14d_analysis": tel_14d,
    }


def render_eval_html(report: dict[str, Any]) -> str:
    esc = html_mod.escape
    idx = report.get("index", {})
    part_a = report.get("part_a")
    part_b = report.get("part_b")

    part_a_rows = ""
    if part_a:
        cli_cold = part_a.get("cli_cold_start_ms", {})
        for arm_name, a in part_a.get("arms", {}).items():
            cold_cli_s = f"{cli_cold[arm_name]:.0f} ms" if arm_name in cli_cold else "n/a"
            part_a_rows += (
                f"<tr><td><code>{esc(arm_name)}</code></td>"
                f"<td><code>{a['mean_p_at_5']:.3f}</code></td>"
                f"<td><code>{a['mean_mrr']:.3f}</code></td>"
                f"<td><code>{a['mean_ev_cov_at_5']:.3f}</code></td>"
                f"<td><code>{a['current_non_archived_p_at_5']:.3f}</code> / <code>{a['archived_recall_at_5']:.3f}</code></td>"
                f"<td><code>{a['warm_latency_p50_ms']:.2f}</code> / <code>{a['warm_latency_p99_ms']:.2f}</code> ms</td>"
                f"<td><code>{a['cold_latency_p50_ms']:.2f}</code> / <code>{a['cold_latency_p99_ms']:.2f}</code> ms (CLI: <code>{esc(cold_cli_s)}</code>)</td></tr>\n"
            )

    part_b_rows = ""
    if part_b:
        for sc in part_b.get("scenarios", []):
            rank_s = str(sc["hit_rank"]) if sc["hit_rank"] is not None else "miss"
            part_b_rows += (
                f"<tr><td><code>{esc(sc['id'])}</code></td>"
                f"<td>{esc(sc['kind'])}</td>"
                f"<td><code>{esc(sc['expected_doc'])}</code></td>"
                f"<td><code>{esc(rank_s)}</code></td>"
                f"<td><code>{sc['tokens_emitted']}</code> / 1500</td>"
                f"<td><code>{sc['latency_ms']:.2f} ms</code></td>"
                f"<td><code>{'OK' if sc['spans_verified_ok'] else 'DRIFT'}</code></td></tr>\n"
            )

    index_html = ""
    if idx:
        index_html = (
            f"<ul>"
            f"<li><strong>Mode:</strong> <code>{esc(str(idx.get('mode')))}</code> "
            f"(model variant: <code>{esc(str(idx.get('model_variant') or 'none'))}</code>)</li>"
            f"<li><strong>Corpus:</strong> <code>{idx.get('documents', 0)}</code> docs, "
            f"<code>{idx.get('spans', 0)}</code> Xanadu spans, "
            f"<code>{idx.get('total_tokens_est', 0):,}</code> est. tokens</li>"
            f"<li><strong>Artifacts:</strong> <code>minne.db</code> = <code>{idx.get('db_bytes', 0)/1024:.1f} KiB</code>, "
            f"<code>minne.vecidx</code> = <code>{idx.get('vecidx_bytes', 0)/1024:.1f} KiB</code> (16 KB-aligned MINNEVC2)</li>"
            f"<li><strong>Build time:</strong> FTS5 <code>{idx.get('fts_build_ms', 0):.1f} ms</code>, "
            f"CPU ONNX dense <code>{idx.get('dense_build_ms', 0):.1f} ms</code> "
            f"(<code>{idx.get('dense_chunks_per_sec', 0):.1f} chunks/s</code>)</li>"
            f"</ul>"
        )

    part_b_summary = ""
    if part_b:
        bs = part_b["replay_summary"]
        eb = part_b["empirical_baseline"]
        t14 = part_b.get("telemetry_14d_analysis", {})
        part_b_summary = (
            f"<p><strong>Baseline (<code>{esc(eb['source'])}</code>, {eb['rollovers_measured']} real rollovers):</strong> "
            f"median <code>{eb['median_orientation_calls']}</code> orientation calls, "
            f"<code>{eb['median_orientation_seconds']:.0f} s</code>, "
            f"<code>{eb['median_orientation_tokens']:,}</code> tokens "
            f"(p90: <code>{eb['p90_orientation_calls']}</code> calls, <code>{eb['p90_orientation_tokens']:,}</code> tokens).</p>"
            f"<p><strong>MINNE Pull Replay (<code>{bs['scenarios']}</code> scenarios, mode=<code>{esc(part_b['mode_used'])}</code>):</strong> "
            f"Hit@5 = <code>{bs['hit_at_5_rate']:.3f}</code>, Hit@1 = <code>{bs['hit_at_1_rate']:.3f}</code>, "
            f"Scar Hit@5 = <code>{bs['scar_hit_at_5_rate']:.3f}</code>, "
            f"mean pull output = <code>{bs['mean_pull_tokens']:.0f}</code> tokens (max <code>{bs['max_pull_tokens']}</code> &le; 1500), "
            f"mean latency = <code>{bs['mean_pull_latency_ms']:.2f} ms</code>.</p>"
            f"<p><strong>{t14.get('window_days', 14)}-Day Telemetry Join:</strong> "
            f"varv calls = <code>{t14.get('varv_calls', 0)}</code> across <code>{t14.get('unique_sessions', 0)}</code> sessions "
            f"(<code>{t14.get('joined_transcript_sessions', 0)}</code> transcripts joined), "
            f"calls/session = <code>{t14.get('worker_memory_search_calls_per_session', 0.0)}</code>, "
            f"strong hit rate = <code>{t14.get('hit_rate', 0.0)}</code>, "
            f"median pre-edit orient calls = <code>{esc(str(t14.get('median_orientation_calls_before_first_edit')))}</code>, "
            f"scar avoidance rate = <code>{esc(str(t14.get('scar_avoidance_rate')))}</code>.</p>"
        )

    rss_line = (
        f"<p><strong>Peak Process RSS (<code>VmHWM</code>):</strong> "
        f"<code>{part_a['peak_rss_vmhwm_mib']:.2f} MiB</code> &middot; "
        f"<strong>Boosts used:</strong> <code>{part_a['boosts_used']}</code> (strictly unboosted).</p>"
        if part_a
        else ""
    )
    dense_note_html = (
        f"<p><em>Note:</em> {esc(part_a['dense_note'])}</p>"
        if part_a and part_a.get("dense_note")
        else ""
    )

    return f"""<!doctype html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<meta name="description" content="07-MINNE Stage 1 retrieval ablation, latency/RSS, and varv rollover replay verification report.">
<title>07-MINNE Stage 1 — Verification &amp; Measurement Report</title>
<style>
:root{{--ink:#33302e;--soft:#66605c;--rule:#ccc1b7;--faint:#e6d9ce;--link:#0d7680;--paper:#fff1e5;--codebg:#f7e6d5;
 --serif:'Source Serif 4',Georgia,serif;--mono:'JetBrains Mono',Consolas,monospace}}
*{{box-sizing:border-box}}
body{{margin:0 auto;max-width:980px;padding:1.5rem 1.25rem 4rem;background:var(--paper);color:var(--ink);font-family:var(--serif);line-height:1.55}}
h1{{font-weight:400;font-size:2rem;margin:.5rem 0 1rem}}
h2{{font-weight:500;font-size:1.35rem;margin:2rem 0 .6rem;border-bottom:1px solid var(--faint);padding-bottom:.25rem}}
code{{font-family:var(--mono);font-size:.85em;background:var(--codebg);padding:.08em .3em;border-radius:3px}}
table{{width:100%;border-collapse:collapse;font-size:.9rem;margin:1rem 0}}
th{{text-align:left;border-bottom:1px solid var(--ink);padding:.35rem .6rem .35rem 0}}
td{{border-bottom:1px solid var(--faint);padding:.35rem .6rem .35rem 0;vertical-align:top}}
</style></head><body><article>
<h1>07-MINNE Stage 1 — Verification &amp; Measurement Report</h1>
<h2>Index &amp; Storage</h2>
{index_html}
<h2>Part A — Unboosted 25-Query Retrieval Ablation</h2>
{rss_line}
{dense_note_html}
<table>
<thead><tr><th>Arm</th><th>P@5</th><th>MRR</th><th>EvCov@5</th><th>Non-Arch P@5 / Arch Rec@5</th><th>Warm p50 / p99</th><th>Cold-Cache (Warm ORT) p50 / p99 &amp; Cold CLI</th></tr></thead>
<tbody>
{part_a_rows}
</tbody></table>
<h2>Part B — varv Rollover &amp; Orientation Pull Replay</h2>
{part_b_summary}
<table>
<thead><tr><th>ID</th><th>Kind</th><th>Expected Doc</th><th>Rank</th><th>Tokens</th><th>Latency</th><th>Xanadu Spans</th></tr></thead>
<tbody>
{part_b_rows}
</tbody></table>
</article></body></html>
"""


def run_eval(
    repo_root: pathlib.Path,
    state_dir: pathlib.Path,
    *,
    model_dir: pathlib.Path | None = None,
    part: str = "all",
    rebuild: bool = False,
    benchmark_path: pathlib.Path | None = None,
    telemetry_log: pathlib.Path | None = None,
    conversations_dir: pathlib.Path | None = None,
    window_days: int = 14,
    out_json: pathlib.Path | None = None,
    out_html: pathlib.Path | None = None,
) -> dict[str, Any]:
    state_dir = state_dir.expanduser().resolve()
    idx_info: dict[str, Any] | None = None
    if rebuild or not db_path_for(state_dir).is_file():
        idx_info = build_index(repo_root, state_dir, model_dir=model_dir, enable_dense=True)

    report: dict[str, Any] = {"part": part, "state_dir": str(state_dir)}
    if idx_info is not None:
        report["index"] = idx_info
    else:
        st = index_status(state_dir, model_dir=model_dir, telemetry_log=telemetry_log)
        report["index"] = {
            "mode": st.get("meta", {}).get("mode", "unknown"),
            "model_variant": st.get("meta", {}).get("model_variant") or st.get("model", {}).get("variant"),
            "documents": st.get("documents", 0),
            "spans": st.get("spans", 0),
            "db_bytes": st.get("db_bytes", 0),
            "vecidx_bytes": st.get("vecidx_bytes", 0),
        }
    if part in ("all", "a"):
        report["part_a"] = run_part_a(
            state_dir, model_dir=model_dir, benchmark_path=benchmark_path
        )
    if part in ("all", "b"):
        report["part_b"] = run_part_b(
            state_dir,
            model_dir=model_dir,
            telemetry_log=telemetry_log,
            conversations_dir=conversations_dir,
            window_days=window_days,
        )

    if out_json is not None:
        out_json.parent.mkdir(parents=True, exist_ok=True)
        out_json.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    if out_html is not None:
        out_html.parent.mkdir(parents=True, exist_ok=True)
        out_html.write_text(render_eval_html(report), encoding="utf-8")
    return report
