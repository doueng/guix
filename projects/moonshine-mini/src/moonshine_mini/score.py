"""Word error rate and percentiles.

`words` splits exactly as eko-voice's voice.bb does, so a WER printed here can
be compared with the one `bb voice.bb score` prints.
"""

import math
import re


def words(text):
    parts = re.split(r"[^a-z0-9'+.-]+", text.lower())
    return [w for w in (p.strip(".'-") for p in parts) if w]


def edits(ref, hyp):
    """Fewest insertions, deletions and substitutions from one word list to another."""
    row = list(range(len(hyp) + 1))
    for i, r in enumerate(ref, 1):
        diagonal, row[0] = row[0], i
        for j, h in enumerate(hyp, 1):
            diagonal, row[j] = row[j], min(row[j] + 1, row[j - 1] + 1, diagonal + (r != h))
    return row[-1]


def wer(pairs):
    """Corpus WER in percent over (reference, hypothesis) texts; None without reference words."""
    errors = total = 0
    for ref, hyp in pairs:
        r = words(ref)
        errors += edits(r, words(hyp))
        total += len(r)
    return 100 * errors / total if total else None


def percentile(values, p):
    """Nearest-rank percentile: always one of the measured values."""
    ordered = sorted(values)
    return ordered[max(0, math.ceil(p / 100 * len(ordered)) - 1)]
