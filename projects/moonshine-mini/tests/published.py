"""Moonshine's own weights, where installed: near-perfect text on two clips of clean speech.

The bound is loose on purpose: a wrong cache, mask or tokenizer gives garbage, not a few errors.
"""

import sys
from pathlib import Path

from moonshine_mini import bench, models

SAMPLES = Path(__file__).parent / "samples"
WORST_WER = 15

names = [n for n in models.PUBLISHED if (models.root() / n).is_dir()]
for row in bench.run(SAMPLES, names):
    if row.wer > WORST_WER:
        sys.exit(f"FAIL {row.name}: {row.wer:.1f}% WER on clean speech")
    print(f"ok published {row.name}: {row.wer:.1f}% WER")
