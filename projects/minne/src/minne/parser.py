"""Corpus discovery, freshness/status extraction, and Xanadu byte-span chunking."""

from __future__ import annotations

import bisect
import datetime
import fnmatch
import hashlib
import html as html_mod
import os
import pathlib
import re
import sqlite3
import subprocess
from dataclasses import dataclass
from typing import Any

PRIVATE_DIR_NAMES = frozenset({
    ".git", ".jj", ".env", ".venv", ".cache", "node_modules", "__pycache__", "local", "assets",
})

PRIVATE_GLOBS = (
    "local/*",
    "*/local/*",
    "*.key",
    "*.pem",
    "*.p12",
    "*.pfx",
    "*.kdbx",
    "*.age",
    "*secret*",
    "*password*",
    "*credential*",
    "*firmware*",
    "*backup*",
    ".env*",
    "*/.env*",
)

INDEXABLE_EXTS = frozenset({".html", ".htm", ".md", ".txt", ".edn"})

STATUS_LINE_RE = re.compile(
    r"(?i)\b(status|superseded(?:\s+by)?|fixed\s+in|retracted|archived)\s*[:—-]\s*([^\n]{8,180})"
)
ISO_DATE_RE = re.compile(r"\b(20\d{2}-\d{2}-\d{2})\b")


@dataclass(frozen=True)
class ParsedSpan:
    section: str
    byte_start: int
    byte_end: int
    line_start: int
    line_end: int
    span_sha256: str
    clean_text: str
    token_est: int


@dataclass(frozen=True)
class ParsedDocument:
    doc_id: str
    rel_path: str
    abs_path: str
    source: str
    title: str
    doc_kind: str
    doc_status: str
    is_archived: bool
    status_note: str
    doc_date: str
    date_source: str
    provenance_tier: str
    doc_sha256: str
    byte_len: int
    spans: list[ParsedSpan]


def est_tokens(text: str) -> int:
    return max(1, (len(text) + 3) // 4)


def load_minneignore(repo_root: pathlib.Path) -> list[str]:
    patterns = list(PRIVATE_GLOBS)
    ignore_file = repo_root / ".minneignore"
    if ignore_file.is_file():
        for line in ignore_file.read_text(encoding="utf-8", errors="replace").splitlines():
            pat = line.strip()
            if pat and not pat.startswith("#"):
                patterns.append(pat)
    return patterns


def is_ignored_relpath(rel_path: str, patterns: list[str]) -> bool:
    norm = rel_path.replace("\\", "/").lstrip("./")
    parts = norm.split("/")
    if any(p in PRIVATE_DIR_NAMES for p in parts[:-1]):
        return True
    name = parts[-1]
    if name in PRIVATE_DIR_NAMES:
        return True
    lower_norm = norm.lower()
    lower_name = name.lower()
    for pat in patterns:
        p = pat.lower()
        if fnmatch.fnmatch(lower_norm, p) or fnmatch.fnmatch(lower_name, p):
            return True
    return False


def strip_html_bytes(raw_slice: bytes) -> str:
    s = raw_slice.decode("utf-8", errors="replace")
    s = re.sub(r"<(script|style)[^>]*>.*?</\1>", " ", s, flags=re.S | re.I)
    s = re.sub(r"<[^>]+>", " ", s)
    s = html_mod.unescape(s)
    return re.sub(r"\s+", " ", s).strip()


def mask_script_style_bytes(raw: bytes) -> bytes:
    """Replace script/style regions with equal-length spaces so match spans stay exact file offsets."""
    buf = bytearray(raw)
    for m in re.finditer(rb"<(script|style)\b[^>]*>.*?</\1>", raw, flags=re.S | re.I):
        a, b = m.span()
        buf[a:b] = b" " * (b - a)
    return bytes(buf)


def build_line_starts(raw: bytes) -> list[int]:
    starts = [0]
    pos = 0
    while True:
        idx = raw.find(b"\n", pos)
        if idx < 0:
            break
        starts.append(idx + 1)
        pos = idx + 1
    return starts


def byte_range_to_lines(line_starts: list[int], byte_start: int, byte_end: int) -> tuple[int, int]:
    l_start = bisect.bisect_right(line_starts, max(0, byte_start))
    eff_end = max(byte_start, byte_end - 1) if byte_end > byte_start else byte_start
    l_end = bisect.bisect_right(line_starts, eff_end)
    return max(1, l_start), max(l_start, l_end)


def extract_html_meta(raw: bytes, rel_path: str) -> dict[str, str]:
    head = raw[:12000].decode("utf-8", errors="replace")
    title_m = re.search(r"<title[^>]*>(.*?)</title>", head, flags=re.S | re.I)
    title = html_mod.unescape(re.sub(r"\s+", " ", title_m.group(1)).strip()) if title_m else pathlib.Path(rel_path).stem

    meta: dict[str, str] = {"title": title}
    for m in re.finditer(
        r'<meta\s+[^>]*name=["\']([^"\']+)["\'][^>]*content=["\']([^"\']*)["\']',
        head,
        flags=re.I,
    ):
        meta[m.group(1).lower()] = html_mod.unescape(m.group(2)).strip()
    for m in re.finditer(
        r'<meta\s+[^>]*content=["\']([^"\']*)["\'][^>]*name=["\']([^"\']+)["\']',
        head,
        flags=re.I,
    ):
        meta.setdefault(m.group(2).lower(), html_mod.unescape(m.group(1)).strip())

    # Capture human-maintained status banners near the top of the body (such as segel-netem.html:39).
    body_preview = strip_html_bytes(raw[:16000])
    status_note = ""
    sm = STATUS_LINE_RE.search(body_preview)
    if sm:
        status_note = re.sub(r"\s+", " ", sm.group(0)).strip()[:180]
    meta["status_note"] = status_note
    return meta


def parse_html_spans(raw: bytes, default_title: str, max_chunk_tokens: int = 180) -> list[ParsedSpan]:
    masked = mask_script_style_bytes(raw)
    line_starts = build_line_starts(raw)
    block_re = re.compile(
        rb"<(h1|h2|h3|h4|p|li|blockquote|pre|tr)\b[^>]*>.*?</\1>",
        flags=re.S | re.I,
    )
    current_heading = default_title
    pending: list[tuple[int, int, str]] = []
    spans: list[ParsedSpan] = []

    def flush() -> None:
        nonlocal pending
        if not pending:
            return
        b_start = pending[0][0]
        b_end = pending[-1][1]
        clean = " ".join(p[2] for p in pending).strip()
        if len(clean) >= 20:
            l_start, l_end = byte_range_to_lines(line_starts, b_start, b_end)
            spans.append(
                ParsedSpan(
                    section=current_heading[:140],
                    byte_start=b_start,
                    byte_end=b_end,
                    line_start=l_start,
                    line_end=l_end,
                    span_sha256=hashlib.sha256(raw[b_start:b_end]).hexdigest(),
                    clean_text=clean,
                    token_est=est_tokens(clean),
                )
            )
        pending = []

    for m in block_re.finditer(masked):
        tag = m.group(1).lower()
        b_start, b_end = m.span()
        clean = strip_html_bytes(raw[b_start:b_end])
        if not clean:
            continue
        if tag in (b"h1", b"h2", b"h3", b"h4"):
            flush()
            current_heading = clean[:140]
            continue
        pending.append((b_start, b_end, clean))
        if sum(est_tokens(p[2]) for p in pending) >= max_chunk_tokens:
            flush()
    flush()

    if not spans and raw.strip():
        clean = strip_html_bytes(raw)
        if clean:
            l_start, l_end = byte_range_to_lines(line_starts, 0, len(raw))
            spans.append(
                ParsedSpan(
                    section=default_title[:140],
                    byte_start=0,
                    byte_end=len(raw),
                    line_start=l_start,
                    line_end=l_end,
                    span_sha256=hashlib.sha256(raw).hexdigest(),
                    clean_text=clean,
                    token_est=est_tokens(clean),
                )
            )
    return spans


def parse_text_spans(raw: bytes, default_title: str, max_chunk_tokens: int = 180) -> list[ParsedSpan]:
    line_starts = build_line_starts(raw)
    spans: list[ParsedSpan] = []
    current_heading = default_title
    pending: list[tuple[int, int, str]] = []

    def flush() -> None:
        nonlocal pending
        if not pending:
            return
        b_start = pending[0][0]
        b_end = pending[-1][1]
        clean = " ".join(p[2] for p in pending).strip()
        if len(clean) >= 16:
            l_start, l_end = byte_range_to_lines(line_starts, b_start, b_end)
            spans.append(
                ParsedSpan(
                    section=current_heading[:140],
                    byte_start=b_start,
                    byte_end=b_end,
                    line_start=l_start,
                    line_end=l_end,
                    span_sha256=hashlib.sha256(raw[b_start:b_end]).hexdigest(),
                    clean_text=clean,
                    token_est=est_tokens(clean),
                )
            )
        pending = []

    for m in re.finditer(rb"[^\n]+(?:\n|$)", raw):
        b_start, b_end = m.span()
        text = raw[b_start:b_end].decode("utf-8", errors="replace").strip()
        if not text:
            if pending and sum(est_tokens(p[2]) for p in pending) >= max_chunk_tokens // 2:
                flush()
            continue
        if text.startswith("#"):
            flush()
            current_heading = text.lstrip("#").strip()[:140] or default_title
            continue
        pending.append((b_start, b_end, re.sub(r"\s+", " ", text)))
        if sum(est_tokens(p[2]) for p in pending) >= max_chunk_tokens:
            flush()
    flush()
    return spans


def collect_jj_timestamps(repo_root: pathlib.Path, rel_paths: list[str]) -> dict[str, str]:
    """Fetch latest jj committer date (YYYY-MM-DD) per path via one bounded jj log scan."""
    if not rel_paths or not (repo_root / ".jj").exists():
        return {}
    remaining = set(rel_paths)
    found: dict[str, str] = {}
    try:
        # One revset walk avoids spawning N jj subprocesses over 100+ files.
        proc = subprocess.run(
            [
                "jj",
                "log",
                "--no-graph",
                "--ignore-working-copy",
                "-r",
                "::@",
                "-n",
                "800",
                "-T",
                r'committer.timestamp().format("%Y-%m-%d") ++ "\t" ++ diff.files().map(|f| f.path()).join("\t") ++ "\n"',
            ],
            cwd=str(repo_root),
            capture_output=True,
            text=True,
            timeout=15,
            check=False,
        )
        if proc.returncode == 0:
            for line in proc.stdout.splitlines():
                parts = line.split("\t")
                if len(parts) < 2:
                    continue
                date_str = parts[0].strip()
                if not ISO_DATE_RE.fullmatch(date_str):
                    continue
                for p in parts[1:]:
                    if p in remaining:
                        found[p] = date_str
                        remaining.remove(p)
                if not remaining:
                    break
    except (OSError, subprocess.TimeoutExpired):
        return found
    return found


def resolve_doc_date(
    rel_path: str,
    abs_path: pathlib.Path,
    jj_dates: dict[str, str],
    meta: dict[str, str],
) -> tuple[str, str]:
    if rel_path in jj_dates:
        return jj_dates[rel_path], "jj_commit"
    fn_match = ISO_DATE_RE.search(rel_path)
    if fn_match:
        return fn_match.group(1), "doc_filename"
    desc_match = ISO_DATE_RE.search(meta.get("description", ""))
    if desc_match:
        return desc_match.group(1), "doc_meta"
    mtime = abs_path.stat().st_mtime
    d = datetime.datetime.fromtimestamp(mtime, tz=datetime.timezone.utc).strftime("%Y-%m-%d")
    return d, "mtime"


def discover_repo_files(repo_root: pathlib.Path) -> list[tuple[str, pathlib.Path, str]]:
    """Return (source, abs_path, rel_path) across docs/, docs/archive/, and projects/second-brain/."""
    patterns = load_minneignore(repo_root)
    roots = [
        ("docs", repo_root / "docs"),
        ("second-brain", repo_root / "projects" / "second-brain"),
    ]
    seen: set[str] = set()
    files: list[tuple[str, pathlib.Path, str]] = []
    for source, base in roots:
        if not base.is_dir():
            continue
        for p in sorted(base.rglob("*")):
            if not p.is_file():
                continue
            if p.suffix.lower() not in INDEXABLE_EXTS:
                continue
            rel = p.relative_to(repo_root).as_posix()
            # docs/index.html is a generated directory listing with no primary prose.
            if rel == "docs/index.html":
                continue
            if is_ignored_relpath(rel, patterns):
                continue
            if rel in seen:
                continue
            seen.add(rel)
            src = "docs-archive" if rel.startswith("docs/archive/") else source
            files.append((src, p, rel))
    return files


def parse_repo_documents(repo_root: pathlib.Path) -> list[ParsedDocument]:
    discovered = discover_repo_files(repo_root)
    jj_dates = collect_jj_timestamps(repo_root, [rel for _, _, rel in discovered])
    docs: list[ParsedDocument] = []

    for source, abs_path, rel_path in discovered:
        raw = abs_path.read_bytes()
        doc_sha = hashlib.sha256(raw).hexdigest()
        is_archived = rel_path.startswith("docs/archive/")
        ext = abs_path.suffix.lower()

        if ext in (".html", ".htm"):
            meta = extract_html_meta(raw, rel_path)
            title = meta["title"]
            doc_kind = meta.get("doc-kind") or ("postmortem" if is_archived else "doc")
            raw_status = meta.get("doc-status", "").lower()
            doc_status = raw_status if raw_status else ("archived" if is_archived else "active")
            status_note = meta.get("status_note", "")
            spans = parse_html_spans(raw, title)
        else:
            meta = {}
            title = abs_path.stem
            doc_kind = "note" if source == "second-brain" else "text"
            doc_status = "archived" if is_archived else "active"
            status_note = ""
            spans = parse_text_spans(raw, title)

        if not spans:
            continue

        doc_date, date_source = resolve_doc_date(rel_path, abs_path, jj_dates, meta)
        doc_id = hashlib.sha256(rel_path.encode("utf-8")).hexdigest()[:16]
        tier = "measured" if doc_kind in ("postmortem", "audit", "explainer") else "human_authored"

        docs.append(
            ParsedDocument(
                doc_id=doc_id,
                rel_path=rel_path,
                abs_path=str(abs_path),
                source=source,
                title=title,
                doc_kind=doc_kind,
                doc_status=doc_status,
                is_archived=is_archived or doc_status in ("archived", "superseded", "retired"),
                status_note=status_note,
                doc_date=doc_date,
                date_source=date_source,
                provenance_tier=tier,
                doc_sha256=doc_sha,
                byte_len=len(raw),
                spans=spans,
            )
        )
    return docs


def load_second_brain_db_documents(repo_root: pathlib.Path) -> list[ParsedDocument]:
    """Read optional gitignored second-brain SQLite items when present; return [] when absent."""
    env_db = os.environ.get("BRAIN_DB")
    candidates = [
        pathlib.Path(env_db).expanduser() if env_db else None,
        repo_root / "projects" / "second-brain" / "data" / "brain.db",
    ]
    db_path = next((p for p in candidates if p is not None and p.is_file()), None)
    if db_path is None:
        return []

    docs: list[ParsedDocument] = []
    conn = sqlite3.connect(f"file:{db_path}?mode=ro", uri=True)
    conn.row_factory = sqlite3.Row
    try:
        rows = conn.execute(
            """SELECT id, url, title, kind, status, summary, description, body, added_at
               FROM items
               WHERE status != 'dismissed'"""
        ).fetchall()
        for row in rows:
            text_parts = [
                part.strip()
                for part in (row["summary"], row["description"], row["body"])
                if part and part.strip()
            ]
            if not text_parts:
                continue
            combined = "\n\n".join(text_parts)
            raw = combined.encode("utf-8")
            rel_path = f"second-brain/item/{row['id']}"
            added = row["added_at"]
            if isinstance(added, (int, float)) and added > 0:
                doc_date = datetime.datetime.fromtimestamp(added, tz=datetime.timezone.utc).strftime("%Y-%m-%d")
                date_source = "brain_db"
            else:
                doc_date = "1970-01-01"
                date_source = "unknown"
            # Mark web-fetched second-brain bodies untrusted_web unless human-summarized/curated.
            has_body_only = not (row["summary"] and row["summary"].strip())
            tier = "untrusted_web" if has_body_only else "second_brain"
            spans = parse_text_spans(raw, row["title"] or rel_path)
            if not spans:
                continue
            docs.append(
                ParsedDocument(
                    doc_id=f"sb-{row['id']}",
                    rel_path=rel_path,
                    abs_path=str(db_path),
                    source="second-brain-db",
                    title=row["title"] or row["url"] or rel_path,
                    doc_kind=row["kind"] or "bookmark",
                    doc_status=row["status"] or "saved",
                    is_archived=(row["status"] == "archived"),
                    status_note=row["url"] or "",
                    doc_date=doc_date,
                    date_source=date_source,
                    provenance_tier=tier,
                    doc_sha256=hashlib.sha256(raw).hexdigest(),
                    byte_len=len(raw),
                    spans=spans,
                )
            )
    except sqlite3.DatabaseError:
        return []
    finally:
        conn.close()
    return docs


def verify_span_bytes(
    raw: bytes,
    byte_start: int,
    byte_end: int,
    expected_sha256: str,
    *,
    clean_text: str | None = None,
) -> dict[str, Any]:
    """Verify exact byte span against live disk bytes and classify drift."""
    if byte_start < 0 or byte_end < byte_start or byte_end > len(raw):
        return {
            "status": "DRIFT_TRUNCATED_OOB",
            "ok": False,
            "byte_start": byte_start,
            "byte_end": byte_end,
            "file_len": len(raw),
        }
    live_slice = raw[byte_start:byte_end]
    live_sha = hashlib.sha256(live_slice).hexdigest()
    if live_sha == expected_sha256:
        return {"status": "OK", "ok": True, "byte_start": byte_start, "byte_end": byte_end}

    if clean_text and len(clean_text) >= 24:
        anchor = clean_text[:64].strip()
        if anchor:
            live_text = strip_html_bytes(raw)
            if anchor in live_text:
                return {
                    "status": "DRIFT_OFFSET_SHIFTED_REANCHORED",
                    "ok": False,
                    "byte_start": byte_start,
                    "byte_end": byte_end,
                    "live_sha256": live_sha,
                }
    return {
        "status": "DRIFT_CONTENT_MUTATED",
        "ok": False,
        "byte_start": byte_start,
        "byte_end": byte_end,
        "live_sha256": live_sha,
    }
