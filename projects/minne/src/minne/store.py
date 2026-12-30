"""SQLite WAL + FTS5 storage, read-only hybrid RRF retrieval, budget packing, and telemetry."""

from __future__ import annotations

import datetime
import hashlib
import json
import os
import pathlib
import re
import sqlite3
import time
from typing import Any

from minne.embedder import EMBED_DIM, MODEL_ID, OnnxBgeEmbedder, detect_model
from minne.parser import (
    ParsedDocument,
    est_tokens,
    load_second_brain_db_documents,
    parse_repo_documents,
    verify_span_bytes,
)
from minne.vecidx import FLAG_NEURAL_ONNX, MmapVecIndex, quantize_l2_int8, write_vecidx

SCHEMA_VERSION = "minne_stage1_v1"
RRF_K = 60
DENSE_STRONG_HIT_THRESHOLD = 0.45
ALNUM_RE = re.compile(r"[a-zA-Z0-9]")

STOPWORDS = frozenset(
    "a an and are as at be by for from has have in into is it its of on or that "
    "the their them there these they this to was were will with you your we our "
    "not but can all if so than then when where which who what how why up out off "
    "over under about after before between during through more most some any each "
    "no nor only own same such too very just also did does do had been being would "
    "could should may might must shall".split()
)

SCHEMA_SQL = """
PRAGMA journal_mode=WAL;
PRAGMA synchronous=NORMAL;
PRAGMA foreign_keys=ON;

CREATE TABLE meta (
    key TEXT PRIMARY KEY,
    value TEXT NOT NULL
);

CREATE TABLE documents (
    doc_id TEXT PRIMARY KEY,
    rel_path TEXT NOT NULL UNIQUE,
    abs_path TEXT NOT NULL,
    source TEXT NOT NULL,
    title TEXT NOT NULL,
    doc_kind TEXT NOT NULL,
    doc_status TEXT NOT NULL,
    is_archived INTEGER NOT NULL CHECK (is_archived IN (0, 1)),
    status_note TEXT NOT NULL DEFAULT '',
    doc_date TEXT NOT NULL,
    date_source TEXT NOT NULL,
    provenance_tier TEXT NOT NULL CHECK (provenance_tier IN ('measured', 'human_authored', 'second_brain', 'untrusted_web')),
    doc_sha256 TEXT NOT NULL,
    byte_len INTEGER NOT NULL CHECK (byte_len >= 0),
    indexed_at TEXT NOT NULL
);

CREATE TABLE spans (
    span_id INTEGER PRIMARY KEY AUTOINCREMENT,
    doc_id TEXT NOT NULL REFERENCES documents(doc_id),
    section TEXT NOT NULL,
    byte_start INTEGER NOT NULL,
    byte_end INTEGER NOT NULL,
    line_start INTEGER NOT NULL,
    line_end INTEGER NOT NULL,
    span_sha256 TEXT NOT NULL,
    clean_text TEXT NOT NULL,
    token_est INTEGER NOT NULL,
    CHECK (byte_start >= 0 AND byte_start <= byte_end),
    CHECK (line_start >= 1 AND line_start <= line_end)
);

CREATE VIRTUAL TABLE spans_fts USING fts5(
    clean_text, section, doc_title,
    tokenize='porter unicode61 remove_diacritics 2'
);

CREATE INDEX idx_spans_doc ON spans(doc_id);
CREATE INDEX idx_docs_status ON documents(doc_status, is_archived, provenance_tier);
"""


def default_state_dir() -> pathlib.Path:
    env_dir = os.environ.get("MINNE_STATE_DIR")
    if env_dir:
        return pathlib.Path(env_dir).expanduser()
    xdg = os.environ.get("XDG_DATA_HOME", str(pathlib.Path.home() / ".local/share"))
    return pathlib.Path(xdg) / "minne"


def db_path_for(state_dir: pathlib.Path) -> pathlib.Path:
    return state_dir / "minne.db"


def vecidx_path_for(state_dir: pathlib.Path) -> pathlib.Path:
    return state_dir / "minne.vecidx"


def default_telemetry_log(state_dir: pathlib.Path) -> pathlib.Path:
    env_log = os.environ.get("MINNE_TELEMETRY_LOG")
    if env_log:
        return pathlib.Path(env_log).expanduser()
    return state_dir / "telemetry.jsonl"


def _utc_now_iso() -> str:
    return datetime.datetime.now(tz=datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def open_readonly_db(db_path: pathlib.Path) -> sqlite3.Connection:
    if not db_path.is_file():
        raise FileNotFoundError(f"minne index not found at {db_path}")
    try:
        conn = sqlite3.connect(f"file:{db_path}?mode=ro", uri=True)
        conn.row_factory = sqlite3.Row
        conn.execute("SELECT 1 FROM meta LIMIT 1").fetchone()
        return conn
    except sqlite3.OperationalError:
        conn = sqlite3.connect(f"file:{db_path}?mode=ro&immutable=1", uri=True)
        conn.row_factory = sqlite3.Row
        return conn


def build_fts_query(raw_query: str) -> str:
    """Turn arbitrary user prose into a safe FTS5 OR query without syntax errors."""
    tokens = re.findall(r"[a-z0-9]+", raw_query.lower())
    terms: list[str] = []
    seen: set[str] = set()
    for t in tokens:
        if len(t) <= 1 or t in STOPWORDS:
            continue
        if t not in seen:
            seen.add(t)
            terms.append(f'"{t}"')
    if not terms:
        for t in tokens:
            if t not in seen:
                seen.add(t)
                terms.append(f'"{t}"')
    return " OR ".join(terms[:24])


def build_index(
    repo_root: pathlib.Path,
    state_dir: pathlib.Path,
    *,
    model_dir: pathlib.Path | None = None,
    enable_dense: bool = True,
    batch_size: int = 16,
) -> dict[str, Any]:
    t0 = time.perf_counter()
    repo_root = repo_root.resolve()
    state_dir = state_dir.expanduser().resolve()
    state_dir.mkdir(parents=True, exist_ok=True)

    docs: list[ParsedDocument] = parse_repo_documents(repo_root)
    sb_docs = load_second_brain_db_documents(repo_root)
    docs.extend(sb_docs)

    db_path = db_path_for(state_dir)
    vec_path = vecidx_path_for(state_dir)
    tmp_db = state_dir / f".minne.db.tmp.{os.getpid()}"
    if tmp_db.exists():
        tmp_db.unlink()

    now_iso = _utc_now_iso()
    span_ids: list[int] = []
    span_texts: list[str] = []
    total_bytes = 0
    total_tokens = 0

    conn = sqlite3.connect(str(tmp_db))
    try:
        conn.executescript(SCHEMA_SQL)
        for doc in docs:
            total_bytes += doc.byte_len
            conn.execute(
                """INSERT INTO documents(
                       doc_id, rel_path, abs_path, source, title, doc_kind, doc_status,
                       is_archived, status_note, doc_date, date_source, provenance_tier,
                       doc_sha256, byte_len, indexed_at)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                (
                    doc.doc_id,
                    doc.rel_path,
                    doc.abs_path,
                    doc.source,
                    doc.title,
                    doc.doc_kind,
                    doc.doc_status,
                    1 if doc.is_archived else 0,
                    doc.status_note,
                    doc.doc_date,
                    doc.date_source,
                    doc.provenance_tier,
                    doc.doc_sha256,
                    doc.byte_len,
                    now_iso,
                ),
            )
            for sp in doc.spans:
                cur = conn.execute(
                    """INSERT INTO spans(
                           doc_id, section, byte_start, byte_end, line_start, line_end,
                           span_sha256, clean_text, token_est)
                       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                    (
                        doc.doc_id,
                        sp.section,
                        sp.byte_start,
                        sp.byte_end,
                        sp.line_start,
                        sp.line_end,
                        sp.span_sha256,
                        sp.clean_text,
                        sp.token_est,
                    ),
                )
                sid = int(cur.lastrowid)
                conn.execute(
                    "INSERT INTO spans_fts(rowid, clean_text, section, doc_title) VALUES (?, ?, ?, ?)",
                    (sid, sp.clean_text, sp.section, doc.title),
                )
                span_ids.append(sid)
                span_texts.append(f"{doc.title}. {sp.section}. {sp.clean_text}")
                total_tokens += sp.token_est

        t_fts_ms = (time.perf_counter() - t0) * 1000.0

        dense_built = False
        dense_reason = "disabled via --no-dense"
        dense_ms = 0.0
        chunks_per_sec = 0.0
        model_status = detect_model(model_dir)
        model_variant = model_status.variant or ""
        tmp_vec = state_dir / f".minne.vecidx.tmp.{os.getpid()}"
        if tmp_vec.exists():
            tmp_vec.unlink()

        if enable_dense:
            if model_status.ready:
                t1 = time.perf_counter()
                try:
                    embedder = OnnxBgeEmbedder(model_dir)
                    vecs = embedder.encode_passages(span_texts, batch_size=batch_size)
                    q_vecs: list[bytes] = []
                    scales: list[float] = []
                    for row in vecs:
                        qb, sc = quantize_l2_int8(row)
                        q_vecs.append(qb)
                        scales.append(sc)
                    write_vecidx(
                        tmp_vec,
                        span_ids,
                        q_vecs,
                        scales,
                        dim=EMBED_DIM,
                        flags=FLAG_NEURAL_ONNX,
                        model_fp=embedder.fingerprint,
                    )
                    dense_ms = (time.perf_counter() - t1) * 1000.0
                    chunks_per_sec = (len(span_ids) / (dense_ms / 1000.0)) if dense_ms > 0 else 0.0
                    dense_built = True
                    dense_reason = "ok"
                except Exception as exc:
                    tmp_vec.unlink(missing_ok=True)
                    dense_reason = f"onnx embedder error ({type(exc).__name__}): {exc}"
            else:
                dense_reason = model_status.reason

        meta_rows = {
            "schema_version": SCHEMA_VERSION,
            "repo_root": str(repo_root),
            "indexed_at": now_iso,
            "mode": "hybrid_onnx" if dense_built else "fts5_only",
            "model_id": MODEL_ID if dense_built else "",
            "model_variant": model_variant if dense_built else "",
            "dense_reason": dense_reason,
            "doc_count": str(len(docs)),
            "span_count": str(len(span_ids)),
        }
        conn.executemany("INSERT OR REPLACE INTO meta(key, value) VALUES (?, ?)", list(meta_rows.items()))
        conn.commit()
        conn.execute("PRAGMA wal_checkpoint(TRUNCATE)")
    finally:
        conn.close()

    for suffix in ("-wal", "-shm"):
        stale = pathlib.Path(str(db_path) + suffix)
        if stale.exists():
            stale.unlink(missing_ok=True)
    # Swap SQLite DB first, then vecidx; search validates span count match so mismatched slabs never pair.
    os.replace(tmp_db, db_path)
    if dense_built and tmp_vec.is_file():
        os.replace(tmp_vec, vec_path)
    elif vec_path.exists():
        vec_path.unlink(missing_ok=True)
    for suffix in ("-wal", "-shm"):
        tmp_side = pathlib.Path(str(tmp_db) + suffix)
        if tmp_side.exists():
            tmp_side.unlink(missing_ok=True)

    return {
        "schema_version": SCHEMA_VERSION,
        "repo_root": str(repo_root),
        "state_dir": str(state_dir),
        "db_path": str(db_path),
        "db_bytes": db_path.stat().st_size,
        "vecidx_path": str(vec_path) if dense_built else None,
        "vecidx_bytes": vec_path.stat().st_size if dense_built and vec_path.exists() else 0,
        "documents": len(docs),
        "second_brain_db_documents": len(sb_docs),
        "spans": len(span_ids),
        "total_bytes": total_bytes,
        "total_tokens_est": total_tokens,
        "mode": "hybrid_onnx" if dense_built else "fts5_only",
        "dense_built": dense_built,
        "dense_reason": dense_reason,
        "model_variant": model_variant if dense_built else None,
        "fts_build_ms": round(t_fts_ms, 2),
        "dense_build_ms": round(dense_ms, 2),
        "dense_chunks_per_sec": round(chunks_per_sec, 2),
        "total_build_ms": round((time.perf_counter() - t0) * 1000.0, 2),
    }


def _filter_where_clause(
    *,
    include_archived: bool,
    status_filter: str | None,
    include_untrusted: bool = False,
) -> tuple[str, list[Any]]:
    clauses: list[str] = []
    params: list[Any] = []
    if not include_untrusted:
        clauses.append("d.provenance_tier != 'untrusted_web'")
    if not include_archived:
        clauses.append("d.is_archived = 0")
    if status_filter:
        clauses.append("lower(d.doc_status) = ?")
        params.append(status_filter.strip().lower())
    return (" AND ".join(clauses) if clauses else "1=1"), params


def _fts5_rank(
    conn: sqlite3.Connection,
    query: str,
    *,
    top_k: int,
    include_archived: bool,
    status_filter: str | None,
) -> list[tuple[int, float]]:
    fts_expr = build_fts_query(query)
    if not fts_expr:
        return []
    where_sql, params = _filter_where_clause(
        include_archived=include_archived, status_filter=status_filter
    )
    sql = f"""
        SELECT s.span_id, bm25(spans_fts, 1.0, 1.5, 1.2) AS bm25_score
        FROM spans_fts
        JOIN spans s ON s.span_id = spans_fts.rowid
        JOIN documents d ON d.doc_id = s.doc_id
        WHERE spans_fts MATCH ? AND {where_sql}
        ORDER BY bm25_score ASC
        LIMIT ?
    """
    rows = conn.execute(sql, [fts_expr, *params, top_k]).fetchall()
    # Negate SQLite's negative BM25 score so higher means more relevant.
    return [(int(r["span_id"]), float(-r["bm25_score"])) for r in rows]


def _allowed_span_ids(
    conn: sqlite3.Connection,
    *,
    include_archived: bool,
    status_filter: str | None,
) -> set[int]:
    where_sql, params = _filter_where_clause(
        include_archived=include_archived, status_filter=status_filter
    )
    rows = conn.execute(
        f"""SELECT s.span_id
            FROM spans s
            JOIN documents d ON d.doc_id = s.doc_id
            WHERE {where_sql}""",
        params,
    ).fetchall()
    return {int(r["span_id"]) for r in rows}


def rrf_fuse(
    ranked_lists: list[list[tuple[int, float]]],
    *,
    k: int = RRF_K,
) -> list[tuple[int, float]]:
    """Unboosted Reciprocal Rank Fusion over one or more ranked (span_id, score) lists."""
    scores: dict[int, float] = {}
    for lst in ranked_lists:
        for rank, (sid, _score) in enumerate(lst, start=1):
            scores[sid] = scores.get(sid, 0.0) + 1.0 / (k + rank)
    return sorted(scores.items(), key=lambda x: (-x[1], x[0]))


def _hydrate_hits(
    conn: sqlite3.Connection,
    ranked: list[tuple[int, float]],
    *,
    limit: int,
    verify: bool,
) -> list[dict[str, Any]]:
    chosen = ranked[: max(0, limit)]
    if not chosen:
        return []
    placeholders = ",".join("?" for _ in chosen)
    rows = conn.execute(
        f"""SELECT s.span_id, s.section, s.byte_start, s.byte_end, s.line_start, s.line_end,
                   s.span_sha256, s.clean_text, s.token_est,
                   d.doc_id, d.rel_path, d.abs_path, d.source, d.title, d.doc_kind,
                   d.doc_status, d.is_archived, d.status_note, d.doc_date, d.date_source,
                   d.provenance_tier
            FROM spans s
            JOIN documents d ON d.doc_id = s.doc_id
            WHERE s.span_id IN ({placeholders})""",
        [sid for sid, _ in chosen],
    ).fetchall()
    by_id = {int(r["span_id"]): dict(r) for r in rows}
    file_cache: dict[str, bytes | None] = {}
    hits: list[dict[str, Any]] = []
    for sid, score in chosen:
        row = by_id.get(sid)
        if row is None:
            continue
        span_state = "unverified"
        if verify:
            if row["source"] == "second-brain-db":
                span_state = "db_snapshot"
            else:
                ap = row["abs_path"]
                if ap not in file_cache:
                    p = pathlib.Path(ap)
                    file_cache[ap] = p.read_bytes() if p.is_file() else None
                raw = file_cache[ap]
                if raw is None:
                    span_state = "MISSING_FILE"
                else:
                    vr = verify_span_bytes(
                        raw,
                        int(row["byte_start"]),
                        int(row["byte_end"]),
                        row["span_sha256"],
                        clean_text=row["clean_text"],
                    )
                    span_state = vr["status"]
        hits.append(
            {
                "span_id": sid,
                "score": round(float(score), 6),
                "doc_id": row["doc_id"],
                "rel_path": row["rel_path"],
                "abs_path": row["abs_path"],
                "source": row["source"],
                "title": row["title"],
                "section": row["section"],
                "doc_kind": row["doc_kind"],
                "doc_status": row["doc_status"],
                "is_archived": bool(row["is_archived"]),
                "status_note": row["status_note"],
                "doc_date": row["doc_date"],
                "date_source": row["date_source"],
                "provenance_tier": row["provenance_tier"],
                "line_start": int(row["line_start"]),
                "line_end": int(row["line_end"]),
                "byte_start": int(row["byte_start"]),
                "byte_end": int(row["byte_end"]),
                "span_sha256": row["span_sha256"],
                "span_verified": span_state,
                "clean_text": row["clean_text"],
                "token_est": int(row["token_est"]),
            }
        )
    return hits


def format_search_results(
    result: dict[str, Any],
    *,
    budget_tokens: int = 1500,
) -> tuple[str, int]:
    """Format search hits within a strict token ceiling (<= budget_tokens)."""
    budget = max(32, int(budget_tokens))
    max_chars = budget * 4
    hits = result.get("hits", [])
    mode_used = result.get("mode_used", "fts5")
    fallback_note = result.get("fallback_note")
    header = f"[minne {mode_used}] query={result['query']!r} hits={len(hits)} budget={budget}t"
    if fallback_note:
        header += f" ({fallback_note})"
    if not hits:
        out = f"{header}\nNo matching passages."
        if len(out) > max_chars:
            out = out[:max_chars]
        return out, est_tokens(out)

    lines = [header]
    used_chars = len(header)

    for idx, h in enumerate(hits, start=1):
        arch = " [ARCHIVED]" if h["is_archived"] else ""
        meta_line = (
            f"{idx}. {h['rel_path']} L{h['line_start']}-{h['line_end']} "
            f"bytes={h['byte_start']}..{h['byte_end']} "
            f"status={h['doc_status']}{arch} date={h['doc_date']}({h['date_source']}) "
            f"span={h['span_verified']}"
        )
        note_line = f"   note: {h['status_note']}" if h.get("status_note") else ""
        prefix_block = meta_line + (f"\n{note_line}" if note_line else "")
        remaining_for_hit = max_chars - used_chars - 2
        if remaining_for_hit < len(meta_line) + 24:
            if idx == 1:
                clipped = prefix_block[: max(0, max_chars - used_chars - 1)]
                if clipped:
                    lines.append(clipped)
            break

        # Cap each snippet fairly across remaining hits so early passages never starve later ones.
        remaining_hits = max(1, len(hits) - idx + 1)
        fair_budget = max(160, (remaining_for_hit - len(prefix_block) - 8) // remaining_hits)
        snippet_cap = min(max(0, remaining_for_hit - len(prefix_block) - 8), max(fair_budget, 260))
        raw_snip = h["clean_text"].strip()
        if len(raw_snip) > snippet_cap:
            snippet = raw_snip[: max(0, snippet_cap - 1)].rstrip() + "…"
        else:
            snippet = raw_snip
        block = f"{prefix_block}\n   {snippet}" if snippet else prefix_block
        if used_chars + 1 + len(block) > max_chars:
            avail = max_chars - used_chars - 1
            if avail <= 0:
                break
            block = block[: max(0, avail - 1)] + "…"
        lines.append(block)
        used_chars += 1 + len(block)
        if used_chars >= max_chars:
            break

    rendered = "\n".join(lines)
    if len(rendered) > max_chars:
        rendered = rendered[:max_chars]
    return rendered, est_tokens(rendered)


def append_telemetry(log_path: pathlib.Path, event: dict[str, Any]) -> None:
    try:
        log_path.parent.mkdir(parents=True, exist_ok=True)
        line = json.dumps(event, separators=(",", ":"), sort_keys=True) + "\n"
        with log_path.open("a", encoding="utf-8") as f:
            f.write(line)
    except OSError:
        # Telemetry must never break read-only search on restricted filesystems.
        pass


def search_index(
    state_dir: pathlib.Path,
    query: str,
    *,
    model_dir: pathlib.Path | None = None,
    mode: str = "auto",
    limit: int = 5,
    budget_tokens: int = 1500,
    include_archived: bool = True,
    status_filter: str | None = None,
    verify: bool = True,
    caller: str = "cli",
    session_id: str | None = None,
    wf_run: str | None = None,
    telemetry_log: pathlib.Path | None = None,
    embedder: OnnxBgeEmbedder | None = None,
    vec_index: MmapVecIndex | None = None,
    evict_cold: bool = False,
) -> dict[str, Any]:
    t0 = time.perf_counter()
    state_dir = state_dir.expanduser().resolve()
    db_path = db_path_for(state_dir)
    vec_path = vecidx_path_for(state_dir)

    if mode not in ("auto", "fts5", "dense", "hybrid"):
        raise ValueError(f"unsupported mode: {mode!r}")

    conn = open_readonly_db(db_path)
    own_vec: MmapVecIndex | None = None
    fts_ranked: list[tuple[int, float]] = []
    dense_ranked: list[tuple[int, float]] = []
    try:
        db_span_row = conn.execute("SELECT COUNT(*) FROM spans").fetchone()
        db_span_count = int(db_span_row[0]) if db_span_row else 0
        dense_possible = vec_path.is_file() and (
            embedder is not None or detect_model(model_dir).ready
        )
        fallback_note: str | None = None
        if mode == "auto":
            eff_mode = "hybrid" if dense_possible else "fts5"
            if not dense_possible:
                fallback_note = "fts5-only fallback"
        elif mode in ("dense", "hybrid") and not dense_possible:
            eff_mode = "fts5"
            fallback_note = f"{mode} unavailable, fell back to fts5"
        else:
            eff_mode = mode

        has_alnum = bool(ALNUM_RE.search(query))
        pool_k = max(limit * 6, 30)

        if has_alnum and eff_mode in ("fts5", "hybrid"):
            fts_ranked = _fts5_rank(
                conn,
                query,
                top_k=pool_k,
                include_archived=include_archived,
                status_filter=status_filter,
            )

        if has_alnum and eff_mode in ("dense", "hybrid"):
            try:
                emb = embedder if embedder is not None else OnnxBgeEmbedder(model_dir)
                q_vec = emb.encode_query(query)
                allowed = _allowed_span_ids(
                    conn, include_archived=include_archived, status_filter=status_filter
                )
                if vec_index is None:
                    own_vec = MmapVecIndex(vec_path, evict_cold=evict_cold)
                    vidx = own_vec
                else:
                    vidx = vec_index
                if vidx.layout.count != db_span_count:
                    raise ValueError(
                        f"vecidx span count {vidx.layout.count} != db span count {db_span_count}"
                    )
                dense_ranked = vidx.search_float(q_vec, top_k=pool_k, allowed_span_ids=allowed)
            except Exception as exc:
                fallback_note = f"onnx/vecidx error ({type(exc).__name__}), fell back to fts5"
                if eff_mode == "dense":
                    fts_ranked = _fts5_rank(
                        conn,
                        query,
                        top_k=pool_k,
                        include_archived=include_archived,
                        status_filter=status_filter,
                    )
                eff_mode = "fts5"

        if eff_mode == "fts5":
            final_ranked = fts_ranked
        elif eff_mode == "dense":
            final_ranked = dense_ranked
        else:
            final_ranked = rrf_fuse([fts_ranked, dense_ranked], k=RRF_K)

        hits = _hydrate_hits(conn, final_ranked, limit=limit, verify=verify)
    finally:
        if own_vec is not None:
            own_vec.close()
        conn.close()

    latency_ms = (time.perf_counter() - t0) * 1000.0
    fts_top = float(fts_ranked[0][1]) if fts_ranked else 0.0
    dense_top = float(dense_ranked[0][1]) if dense_ranked else 0.0
    top_score = float(hits[0]["score"]) if hits else 0.0
    if eff_mode == "fts5":
        strong_hit = bool(hits and fts_top > 0.0)
    elif eff_mode == "dense":
        strong_hit = bool(hits and dense_top >= DENSE_STRONG_HIT_THRESHOLD)
    else:
        strong_hit = bool(hits and (fts_top > 0.0 or dense_top >= DENSE_STRONG_HIT_THRESHOLD))
    scar_hit = bool(
        strong_hit
        and any(h["is_archived"] or h["doc_kind"] == "postmortem" for h in hits)
    )

    result = {
        "query": query,
        "mode_requested": mode,
        "mode_used": eff_mode,
        "fallback_note": fallback_note,
        "limit": limit,
        "budget_tokens": budget_tokens,
        "latency_ms": round(latency_ms, 3),
        "strong_hit": strong_hit,
        "scar_hit": scar_hit,
        "hits": hits,
    }
    rendered, tokens_used = format_search_results(result, budget_tokens=budget_tokens)
    result["formatted"] = rendered
    result["tokens_used"] = tokens_used

    if telemetry_log is not None:
        append_telemetry(
            telemetry_log,
            {
                "ts": _utc_now_iso(),
                "caller": caller,
                "session_id": session_id or "",
                "wf_run": wf_run or "",
                "query_sha12": hashlib.sha256(query.encode("utf-8")).hexdigest()[:12],
                "query_len": len(query),
                "mode_requested": mode,
                "mode_used": eff_mode,
                "hit_count": len(hits),
                "fts_hit_count": len(fts_ranked),
                "dense_top_score": round(dense_top, 4),
                "top_score": round(top_score, 6),
                "strong_hit": strong_hit,
                "scar_hit": scar_hit,
                "archived_hits": sum(1 for h in hits if h["is_archived"]),
                "top_doc": hits[0]["rel_path"] if hits else None,
                "verified_ok": sum(1 for h in hits if h["span_verified"] == "OK"),
                "verified_drifted": sum(
                    1 for h in hits if h["span_verified"].startswith("DRIFT_") or h["span_verified"] == "MISSING_FILE"
                ),
                "latency_ms": round(latency_ms, 3),
                "budget_tokens": budget_tokens,
                "tokens_used": tokens_used,
                "status": "ok" if strong_hit else "miss",
            },
        )
    return result


def verify_all_spans(state_dir: pathlib.Path, *, repo_root: pathlib.Path | None = None) -> dict[str, Any]:
    t0 = time.perf_counter()
    db_path = db_path_for(state_dir.expanduser().resolve())
    conn = open_readonly_db(db_path)
    try:
        rows = conn.execute(
            """SELECT s.span_id, s.byte_start, s.byte_end, s.span_sha256, s.clean_text,
                      d.rel_path, d.abs_path, d.source
               FROM spans s
               JOIN documents d ON d.doc_id = s.doc_id
               ORDER BY s.span_id ASC"""
        ).fetchall()
    finally:
        conn.close()

    file_cache: dict[str, bytes | None] = {}
    counts: dict[str, int] = {
        "OK": 0,
        "DRIFT_OFFSET_SHIFTED_REANCHORED": 0,
        "DRIFT_CONTENT_MUTATED": 0,
        "DRIFT_TRUNCATED_OOB": 0,
        "MISSING_FILE": 0,
        "DB_SNAPSHOT": 0,
    }
    failures: list[dict[str, Any]] = []
    for r in rows:
        if r["source"] == "second-brain-db":
            counts["DB_SNAPSHOT"] += 1
            continue
        target = (repo_root / r["rel_path"]) if repo_root is not None else pathlib.Path(r["abs_path"])
        key = str(target)
        if key not in file_cache:
            file_cache[key] = target.read_bytes() if target.is_file() else None
        raw = file_cache[key]
        if raw is None:
            counts["MISSING_FILE"] += 1
            failures.append({"span_id": r["span_id"], "rel_path": r["rel_path"], "status": "MISSING_FILE"})
            continue
        vr = verify_span_bytes(
            raw, int(r["byte_start"]), int(r["byte_end"]), r["span_sha256"], clean_text=r["clean_text"]
        )
        st = vr["status"]
        counts[st] = counts.get(st, 0) + 1
        if not vr["ok"]:
            failures.append({"span_id": r["span_id"], "rel_path": r["rel_path"], **vr})

    return {
        "total_spans": len(rows),
        "counts": counts,
        "all_ok": len(failures) == 0,
        "failures": failures[:50],
        "elapsed_ms": round((time.perf_counter() - t0) * 1000.0, 2),
    }


def _parse_iso_utc(raw: Any) -> datetime.datetime | None:
    if not isinstance(raw, str) or not raw:
        return None
    try:
        s = raw[:-1] + "+00:00" if raw.endswith("Z") else raw
        dt = datetime.datetime.fromisoformat(s)
        if dt.tzinfo is None:
            dt = dt.replace(tzinfo=datetime.timezone.utc)
        return dt.astimezone(datetime.timezone.utc)
    except ValueError:
        return None


def load_telemetry_events(
    log_path: pathlib.Path,
    *,
    window_days: int | None = 14,
    now_utc: datetime.datetime | None = None,
) -> tuple[list[dict[str, Any]], int]:
    """Return (events_in_window, total_events) parsed from a JSONL telemetry log."""
    if not log_path.is_file():
        return [], 0
    all_events: list[dict[str, Any]] = []
    for line in log_path.read_text(encoding="utf-8", errors="replace").splitlines():
        line = line.strip()
        if not line:
            continue
        try:
            ev = json.loads(line)
        except json.JSONDecodeError:
            continue
        if isinstance(ev, dict):
            all_events.append(ev)
    if window_days is None:
        return all_events, len(all_events)
    now = now_utc if now_utc is not None else datetime.datetime.now(tz=datetime.timezone.utc)
    cutoff = now - datetime.timedelta(days=max(1, int(window_days)))
    in_window = [
        ev for ev in all_events
        if (dt := _parse_iso_utc(ev.get("ts"))) is not None and cutoff <= dt <= now + datetime.timedelta(minutes=5)
    ]
    return in_window, len(all_events)


def summarize_telemetry(
    log_path: pathlib.Path,
    *,
    window_days: int | None = 14,
    now_utc: datetime.datetime | None = None,
) -> dict[str, Any]:
    if not log_path.is_file():
        return {
            "exists": False,
            "path": str(log_path),
            "window_days": window_days,
            "events_total": 0,
            "events": 0,
            "varv_calls": 0,
            "unique_sessions": 0,
            "calls_per_session": 0.0,
        }
    events, total_events = load_telemetry_events(log_path, window_days=window_days, now_utc=now_utc)
    if not events:
        return {
            "exists": True,
            "path": str(log_path),
            "window_days": window_days,
            "events_total": total_events,
            "events": 0,
            "varv_calls": 0,
            "unique_sessions": 0,
            "calls_per_session": 0.0,
        }
    lats = sorted(float(e.get("latency_ms", 0.0)) for e in events)
    strong_hits = [
        e for e in events
        if (bool(e["strong_hit"]) if "strong_hit" in e else (e.get("status") == "ok" and int(e.get("hit_count", 0)) > 0))
    ]
    nonempty_hits = [e for e in events if int(e.get("hit_count", 0)) > 0]
    varv_events = [e for e in events if e.get("caller") == "varv"]
    varv_sessions = {str(e.get("session_id")) for e in varv_events if e.get("session_id")}
    varv_strong = [
        e for e in varv_events
        if (bool(e["strong_hit"]) if "strong_hit" in e else (e.get("status") == "ok" and int(e.get("hit_count", 0)) > 0))
    ]
    scar_events = [
        e for e in events
        if (bool(e["scar_hit"]) if "scar_hit" in e else int(e.get("archived_hits", 0)) > 0)
    ]
    tokens = [int(e.get("tokens_used", 0)) for e in events]
    p50 = lats[len(lats) // 2]
    p99 = lats[min(len(lats) - 1, (len(lats) * 99) // 100)]
    return {
        "exists": True,
        "path": str(log_path),
        "window_days": window_days,
        "events_total": total_events,
        "events": len(events),
        "varv_calls": len(varv_events),
        "unique_sessions": len(varv_sessions),
        "calls_per_session": round(len(varv_events) / len(varv_sessions), 3) if varv_sessions else 0.0,
        "hit_rate": round(len(strong_hits) / len(events), 4),
        "varv_hit_rate": round(len(varv_strong) / len(varv_events), 4) if varv_events else 0.0,
        "raw_nonempty_rate": round(len(nonempty_hits) / len(events), 4),
        "scar_hit_share": round(len(scar_events) / len(events), 4),
        "mean_tokens_used": round(sum(tokens) / len(tokens), 1),
        "latency_p50_ms": round(p50, 2),
        "latency_p99_ms": round(p99, 2),
        "modes_used": sorted({str(e.get("mode_used", "")) for e in events}),
    }


def index_status(
    state_dir: pathlib.Path,
    *,
    model_dir: pathlib.Path | None = None,
    telemetry_log: pathlib.Path | None = None,
) -> dict[str, Any]:
    state_dir = state_dir.expanduser().resolve()
    db_path = db_path_for(state_dir)
    vec_path = vecidx_path_for(state_dir)
    model_st = detect_model(model_dir)
    tlog = telemetry_log if telemetry_log is not None else default_telemetry_log(state_dir)

    out: dict[str, Any] = {
        "state_dir": str(state_dir),
        "db_exists": db_path.is_file(),
        "db_path": str(db_path),
        "db_bytes": db_path.stat().st_size if db_path.is_file() else 0,
        "vecidx_exists": vec_path.is_file(),
        "vecidx_path": str(vec_path),
        "vecidx_bytes": vec_path.stat().st_size if vec_path.is_file() else 0,
        "model": model_st.to_dict(),
        "telemetry": summarize_telemetry(tlog),
    }
    if db_path.is_file():
        conn = open_readonly_db(db_path)
        try:
            meta = {r["key"]: r["value"] for r in conn.execute("SELECT key, value FROM meta").fetchall()}
            by_status = {
                r["doc_status"]: int(r["cnt"])
                for r in conn.execute("SELECT doc_status, COUNT(*) AS cnt FROM documents GROUP BY doc_status").fetchall()
            }
            by_source = {
                r["source"]: int(r["cnt"])
                for r in conn.execute("SELECT source, COUNT(*) AS cnt FROM documents GROUP BY source").fetchall()
            }
            archived_cnt = int(conn.execute("SELECT COUNT(*) FROM documents WHERE is_archived = 1").fetchone()[0])
            span_cnt = int(conn.execute("SELECT COUNT(*) FROM spans").fetchone()[0])
            doc_cnt = int(conn.execute("SELECT COUNT(*) FROM documents").fetchone()[0])
            out.update(
                {
                    "meta": meta,
                    "documents": doc_cnt,
                    "archived_documents": archived_cnt,
                    "spans": span_cnt,
                    "by_status": by_status,
                    "by_source": by_source,
                }
            )
        finally:
            conn.close()
    if vec_path.is_file():
        with MmapVecIndex(vec_path) as vi:
            out["vecidx_layout"] = {
                "dim": vi.layout.dim,
                "count": vi.layout.count,
                "layout": vi.layout.layout,
                "flags": vi.layout.flags,
                "page_aligned": (
                    vi.layout.vecs_off % 16384 == 0
                    and vi.layout.scales_off % 16384 == 0
                    and vi.layout.ids_off % 16384 == 0
                    and vi.layout.total_size % 16384 == 0
                ),
            }
    return out
