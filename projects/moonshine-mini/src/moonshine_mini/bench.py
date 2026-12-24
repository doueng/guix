"""Moonshine and eko over the same clips: WER, latency, disk and memory.

Every engine runs as its own process, in the form `ENGINE transcribe FILE...`,
and is read through what that prints: transcripts on stdout, one line of timings
per clip on stderr. So both are timed by the same rule (samples in, text out,
model already loaded) and neither pays for the other's memory.
"""

import json
import os
import re
import subprocess
import sys
import tempfile
from dataclasses import dataclass
from pathlib import Path

from . import models, score

EKO_MODEL = ".local/share/eko/parakeet-unified-en-0.6b-Q8_0.gguf"


@dataclass
class Clip:
    path: Path
    text: str | None = None


@dataclass
class Row:
    name: str
    clips: int
    wer: float | None
    p50: float
    p95: float
    disk: int
    rss_kib: int


class BenchError(Exception):
    """No clips, or an engine that failed."""


def clips(directory, everything=False):
    """The clips of an eko-voice directory, or every WAV of a plain one.

    A manifest with held-out clips gives only those: a model tuned on the
    others would look better than it is.
    """
    directory = Path(directory)
    manifest = directory / "manifest.jsonl"
    if manifest.exists():
        rows = [json.loads(line) for line in manifest.read_text().splitlines() if line.strip()]
        held_out = [r for r in rows if r.get("split") == "test"]
        rows = rows if everything or not held_out else held_out
        found = [Clip(directory / r["audio_filepath"], r.get("text")) for r in rows]
    else:
        found = [Clip(p) for p in sorted([*directory.glob("*.wav"), *directory.glob("wav/*.wav")])]
    if not found:
        raise BenchError(f"{directory}: no manifest.jsonl and no .wav files")
    if missing := [c.path for c in found if not c.path.exists()]:
        raise BenchError(f"{missing[0]} is in the manifest but not on disk")
    return found


def timings(stderr, paths):
    """Each path's total in ms, from its `PATH: ... total Nms` line, in order."""
    found = []
    for path in paths:
        line = re.search(rf"^{re.escape(str(path))}: .*\btotal (\d+)ms", stderr, re.MULTILINE)
        if not line:
            raise BenchError(f"no timing for {path}:\n{stderr[-800:]}")
        found.append(int(line[1]))
    return found


def measure(name, command, found, disk, env=None):
    """One engine over all clips."""
    paths = [str(c.path) for c in found]
    with tempfile.TemporaryFile("w+") as out, tempfile.TemporaryFile("w+") as err:
        child = subprocess.Popen([*command, *paths], stdout=out, stderr=err, env=env)
        _, status, usage = os.wait4(child.pid, 0)
        child.returncode = os.waitstatus_to_exitcode(status)
        out.seek(0)
        err.seek(0)
        texts, log = out.read().splitlines(), err.read()
    if child.returncode or len(texts) != len(found):
        raise BenchError(f"{name} failed (exit {child.returncode}):\n{log[-800:]}")
    ms = timings(log, paths)
    if name == "eko":
        name += " (Neural Engine)" if ", ane)" in log else " (CPU)"
    scored = [(c.text, t) for c, t in zip(found, texts, strict=True) if c.text]
    return Row(
        name,
        len(found),
        score.wer(scored),
        score.percentile(ms, 50),
        score.percentile(ms, 95),
        disk,
        usage.ru_maxrss,
    )


def table(rows):
    header = ["engine", "clips", "WER", "p50", "p95", "disk", "peak RSS"]
    cells = [
        [
            r.name,
            str(r.clips),
            "-" if r.wer is None else f"{r.wer:.1f}%",
            f"{r.p50} ms",
            f"{r.p95} ms",
            f"{r.disk / 1e6:.0f} MB",
            f"{r.rss_kib / 1024:.0f} MiB",
        ]
        for r in rows
    ]
    widths = [max(map(len, column)) for column in zip(header, *cells, strict=True)]
    lines = [
        "  ".join(c.ljust(w) if i == 0 else c.rjust(w) for i, (c, w) in enumerate(zip(row, widths)))
        for row in (header, ["-" * w for w in widths], *cells)
    ]
    return "\n".join(lines)


def run(directory, names, with_eko=False, everything=False):
    found = clips(directory, everything)
    rows = []
    # All looked up first: a missing model should not surface after minutes of work.
    for name, path in [(name, models.directory(name)) for name in names]:
        command = [sys.executable, "-m", "moonshine_mini", "transcribe", "--model-dir", str(path)]
        rows.append(measure(name, command, found, models.disk_bytes(path)))
    if with_eko:
        model = Path(os.environ.get("EKO_MODEL") or Path.home() / EKO_MODEL)
        rows.append(measure("eko", ["eko", "transcribe"], found, model.stat().st_size))
    return rows
