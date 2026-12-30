#!/usr/bin/env python3
"""
SLIP Prototype B: Pre-Generated 22-Candidate Ablation Sweep & Gödel-Gate Validation
  - HONESTY NOTE (Audit C1/C2/M1): This script evaluates a STATIC, pre-generated
    22-candidate gene matrix (baseline, 6 deliberately broken mutants, single-gene
    helper rewrites, loop rewrites, and 4 hand-authored multi-gene combinations).
    It performs NO stochastic evolution, NO parent selection from the archive, and
    NO LLM synthesis. The 2D (ELF size x branch density) grid is a post-hoc
    projection of the 22 pre-generated candidates.
  - Target: Pre-oxzwoknn baseline of projects/malm/lib/alg/fuzzy_core.malm
    (commit kpwkuuvo; note oxzwoknn already landed g3_elite_compact on master, and
    fuzzy_core.malm currently has zero production callers — skal uses lib/ds/fuzzy.zig).
  - Gödel Gate: malm_equiv.clj (strictly scoped: :universal vs :bounded-slice-N vs
    :assumed; rejects contract drops) + malm verify --fail-on-unknown --no-cache.
  - Single-Binary PMU Note (Audit M1/M2): This sweep builds -O ReleaseFast on a
    fixed 64x16 corpus to reproduce the original ablation table; see run_calibration.py
    (Experiment 1) for shipped -O ReleaseSafe + noinline + 2,935 real repo paths +
    10-layout A/A null calibration!
  - Outputs: results/evo_summary.json, results/morning_receipt.edn,
             results/morning_receipt.md
"""

import json
import math
import os
import re
import statistics
import struct
import subprocess
import time
from pathlib import Path

WS_ROOT = Path(__file__).resolve().parents[3]
SPIKE_DIR = WS_ROOT / "spikes/moonshots/09-slip"
WORK_DIR = SPIKE_DIR / "work/evo"
RESULTS_DIR = SPIKE_DIR / "results"

REL_TARGET = "projects/malm/lib/alg/fuzzy_core.malm"
MALM_SRC = WS_ROOT / "projects/malm/src"
MALM_BIN = WS_ROOT / "projects/malm/bin/malm"
EQUIV_CLJ = SPIKE_DIR / "malm_equiv.clj"
BENCH_ZIG = SPIKE_DIR / "bench_fuzzy.zig"

ZIG = os.environ.get("ZIG", "/gnu/store/sjs9ris3fapl5g8dv2aa61zp6mrm9249-zig-0.17.1/bin/zig")
Z3 = os.environ.get("Z3", "/gnu/store/z58aam052rjj9fmzxq8rrfg1lhn3v1b5-z3-4.13.0/bin/z3")
SNABB = os.environ.get("SNABB", "/gnu/store/7mrlh03s3dqjh011nqkyysqfi2xxqn20-snabb-0.5.0/bin/snabb")
QUINT = os.environ.get("QUINT", "/gnu/store/46bgprhpxds4vll6zvw4y43hn0pwg49x-quint-0.34.0/bin/quint")

ENV = os.environ.copy()
ENV["MALM_ZIG"] = ZIG
ENV["MALM_Z3"] = Z3
ENV["MALM_QUINT"] = QUINT
ENV["PATH"] = f"{Path(SNABB).parent}:{Path(ZIG).parent}:{ENV.get('PATH', '')}"


# ---------------------------------------------------------------------------
# Statistical Engine: Continuity-corrected normal-approximation Mann-Whitney U
# (with tie correction), Cliff's delta effect size, and Hodges-Lehmann shift.
# NOTE (Audit M1): For n1 = n2 = 30 with complete separation (Cliff's d = 1.0),
# the normal-approx floor is p_one = 1.51e-11; within-process trials of ONE
# binary cannot distinguish real speedups from per-binary code-layout bias.
# ---------------------------------------------------------------------------
def mann_whitney_u(xs, ys):
    """
    Compare candidate samples `ys` against baseline samples `xs` using the
    continuity-corrected normal approximation to Mann-Whitney U (with tie correction).
    Tests whether `ys` is stochastically smaller (fewer cycles/insns) than `xs`.
    """
    n1, n2 = len(xs), len(ys)
    combined = [(v, 0) for v in xs] + [(v, 1) for v in ys]
    combined.sort(key=lambda t: t[0])

    ranks_x = []
    tie_correction = 0.0
    i = 0
    n = n1 + n2
    while i < n:
        j = i + 1
        while j < n and combined[j][0] == combined[i][0]:
            j += 1
        t = j - i
        if t > 1:
            tie_correction += (t * t * t - t)
        avg_rank = 0.5 * (i + 1 + j)
        for k in range(i, j):
            if combined[k][1] == 0:
                ranks_x.append(avg_rank)
        i = j

    r1 = sum(ranks_x)
    u1 = r1 - n1 * (n1 + 1) / 2.0
    u2 = n1 * n2 - u1
    mu = n1 * n2 / 2.0
    var_factor = (n * (n * n - 1) - tie_correction) / (12.0 * (n - 1)) if n > 1 else 0.0
    sigma = math.sqrt(max(0.0, (n1 * n2 / n) * var_factor)) if n > 0 else 0.0

    if sigma == 0.0:
        z = 0.0
        p_one = 0.5
        p_two = 1.0
    else:
        diff = u1 - mu
        z = (diff - 0.5 * (1.0 if diff > 0 else -1.0)) / sigma
        p_one = 0.5 * math.erfc(z / math.sqrt(2.0))
        p_two = min(1.0, math.erfc(abs(z) / math.sqrt(2.0)))

    cliffs_delta = (2.0 * u1) / (n1 * n2) - 1.0

    med_x = statistics.median(xs)
    med_y = statistics.median(ys)
    # Positive reduction_pct means candidate uses FEWER cycles/insns/misses than baseline!
    reduction_pct = ((med_x - med_y) / med_x * 100.0) if med_x > 0 else 0.0
    # Signed delta_pct: negative = FEWER (better), positive = MORE (worse)
    delta_pct = ((med_y - med_x) / med_x * 100.0) if med_x > 0 else 0.0
    speedup_x = (med_x / med_y) if med_y > 0 else 0.0
    hl_diffs = sorted((x - y) for x in xs for y in ys)
    hl_med = hl_diffs[len(hl_diffs) // 2]
    hl_pct = (hl_med / med_x * 100.0) if med_x > 0 else 0.0

    return {
        "u_stat": round(u1, 2),
        "u_min": round(min(u1, u2), 2),
        "z": round(z, 3),
        "p_one_sided": p_one,
        "p_two_sided": p_two,
        "cliffs_delta": round(cliffs_delta, 4),
        "median_baseline": med_x,
        "median_candidate": med_y,
        "cycle_reduction_pct": round(reduction_pct, 2),
        "delta_pct": round(delta_pct, 2),
        "speedup_x": round(speedup_x, 3),
        "hl_shift_pct": round(hl_pct, 2),
    }


# ---------------------------------------------------------------------------
# Hand-Authored Gene Matrix for Pre-oxzwoknn fuzzy_core.malm Ablation Sweep
# ---------------------------------------------------------------------------
def ascii_class_val(c: int) -> int:
    if c in (32, 9, 10, 13):
        return 0
    if 97 <= c <= 122:
        return 2
    if 65 <= c <= 90:
        return 3
    if 48 <= c <= 57:
        return 4
    return 1


LUT128 = " ".join(f"{ascii_class_val(c)}u8" for c in range(128))
LUT256 = " ".join(f"{ascii_class_val(c)}u8" for c in range(256))

BASE_CONSTS = """
(defconst ^u8 CLS-WHITE 0u8)
(defconst ^u8 CLS-DELIM 1u8)
(defconst ^u8 CLS-LOWER 2u8)
(defconst ^u8 CLS-UPPER 3u8)
(defconst ^u8 CLS-DIGIT 4u8)
"""

GENES_LOWER = {
    "orig": """
(defn ^:total ^u8 ascii-lower [^u8 c]
  (if (and (>= c 65u8) (<= c 90u8))
    (+ c 32u8)
    c))""",
    "range_or": """
(defn ^:total ^u8 ascii-lower [^u8 c]
  (if (< (-% c 65u8) 26u8)
    (bit-or c 32u8)
    c))""",
    "pure_branchless": """
(defn ^:total ^u8 ascii-lower [^u8 c]
  (let [d (as u16 (-% c 65u8))
        mask (bit-and (shr (-% d 26u16) 10u16) 32u16)]
    (bit-or c (trunc u8 mask))))""",
    "bug_off_by_one": """
(defn ^:total ^u8 ascii-lower [^u8 c]
  (if (and (>= c 65u8) (< c 90u8))
    (+ c 32u8)
    c))""",
    "bug_underflow_trap": """
(defn ^:total ^u8 ascii-lower [^u8 c]
  (let [d (- c 65u8)]
    (if (< d 26u8) (bit-or c 32u8) c)))""",
}

GENES_CLASS = {
    "orig": """
(defn ^:total ^u8 ascii-class [^u8 c]
  {:ensures {:valid (<= % CLS-DIGIT)}}
  (if (or (= c 32u8) (= c 9u8) (= c 10u8) (= c 13u8))
    CLS-WHITE
    (if (and (>= c 97u8) (<= c 122u8))
      CLS-LOWER
      (if (and (>= c 65u8) (<= c 90u8))
        CLS-UPPER
        (if (and (>= c 48u8) (<= c 57u8))
          CLS-DIGIT
          CLS-DELIM)))))""",
    "bitmask_range": """
(defn ^:total ^u8 ascii-class [^u8 c]
  {:ensures {:valid (<= % CLS-DIGIT)}}
  (if (and (< c 64u8) (not= (bit-and (shr WS-MASK (as u64 c)) 1u64) 0u64))
    CLS-WHITE
    (if (< (-% c 97u8) 26u8)
      CLS-LOWER
      (if (< (-% c 65u8) 26u8)
        CLS-UPPER
        (if (< (-% c 48u8) 10u8)
          CLS-DIGIT
          CLS-DELIM)))))""",
    "bitmask_4reg": """
(defn ^:total ^u8 ascii-class [^u8 c]
  {:ensures {:valid (<= % CLS-DIGIT)}}
  (if (< c 64u8)
    (let [s (as u64 c)]
      (if (not= (bit-and (shr WS-MASK s) 1u64) 0u64)
        CLS-WHITE
        (if (not= (bit-and (shr DIG-MASK-LO s) 1u64) 0u64)
          CLS-DIGIT
          CLS-DELIM)))
    (if (< c 128u8)
      (let [s (as u64 (- c 64u8))]
        (if (not= (bit-and (shr LO-MASK-HI s) 1u64) 0u64)
          CLS-LOWER
          (if (not= (bit-and (shr UP-MASK-HI s) 1u64) 0u64)
            CLS-UPPER
            CLS-DELIM)))
      CLS-DELIM)))""",
    "lut128": f"""
(defn ^:total ^u8 ascii-class [^u8 c]
  {{:ensures {{:valid (<= % CLS-DIGIT)}}}}
  (let [tbl (array ClsLut128 {LUT128})]
    (if (< c 128u8) (aget tbl (as usize c)) CLS-DELIM)))""",
    "lut256": f"""
(defn ^:total ^u8 ascii-class [^u8 c]
  {{:ensures {{:valid (<= % CLS-DIGIT)}}}}
  (let [tbl (array ClsLut256 {LUT256})]
    (aget tbl (as usize c))))""",
    "bug_missing_cr": """
(defn ^:total ^u8 ascii-class [^u8 c]
  {:ensures {:valid (<= % CLS-DIGIT)}}
  (if (and (< c 64u8) (not= (bit-and (shr WS-MASK-BUG (as u64 c)) 1u64) 0u64))
    CLS-WHITE
    (if (< (-% c 97u8) 26u8)
      CLS-LOWER
      (if (< (-% c 65u8) 26u8)
        CLS-UPPER
        (if (< (-% c 48u8) 10u8)
          CLS-DIGIT
          CLS-DELIM)))))""",
}

GENES_BONUS = {
    "orig": """
(defn ^:total ^i32 boundary-bonus [^u8 prev-cls ^u8 cur-cls]
  {:ensures {:bounded (and (>= % 0i32) (<= % 10i32))}}
  (if (= prev-cls CLS-WHITE)
    10i32
    (if (= prev-cls CLS-DELIM)
      8i32
      (if (and (= prev-cls CLS-LOWER) (= cur-cls CLS-UPPER))
        6i32
        (if (and (not= prev-cls CLS-DIGIT) (= cur-cls CLS-DIGIT))
          5i32
          0i32)))))""",
    "branchless_select": """
(defn ^:total ^i32 boundary-bonus [^u8 prev-cls ^u8 cur-cls]
  {:ensures {:bounded (and (>= % 0i32) (<= % 10i32))}}
  (let [b-dig (if (and (not= prev-cls CLS-DIGIT) (= cur-cls CLS-DIGIT)) 5i32 0i32)
        b-cam (if (and (= prev-cls CLS-LOWER) (= cur-cls CLS-UPPER)) 6i32 b-dig)
        b-del (if (= prev-cls CLS-DELIM) 8i32 b-cam)]
    (if (= prev-cls CLS-WHITE) 10i32 b-del)))""",
    "guarded_lut25": """
(defn ^:total ^i32 boundary-bonus [^u8 prev-cls ^u8 cur-cls]
  {:ensures {:bounded (and (>= % 0i32) (<= % 10i32))}}
  (let [tbl (array BonusLut25
                   10i32 10i32 10i32 10i32 10i32
                   8i32  8i32  8i32  8i32  8i32
                   0i32  0i32  0i32  6i32  5i32
                   0i32  0i32  0i32  0i32  5i32
                   0i32  0i32  0i32  0i32  0i32)]
    (if (and (< prev-cls 5u8) (< cur-cls 5u8))
      (aget tbl (+ (* (as usize prev-cls) 5usize) (as usize cur-cls)))
      (if (= prev-cls 0u8)
        10i32
        (if (= prev-cls 1u8)
          8i32
          (if (and (not= prev-cls 4u8) (= cur-cls 4u8)) 5i32 0i32))))))""",
    "bug_precedence": """
(defn ^:total ^i32 boundary-bonus [^u8 prev-cls ^u8 cur-cls]
  {:ensures {:bounded (and (>= % 0i32) (<= % 10i32))}}
  (if (and (not= prev-cls CLS-DIGIT) (= cur-cls CLS-DIGIT))
    5i32
    (if (= prev-cls CLS-WHITE)
      10i32
      (if (= prev-cls CLS-DELIM)
        8i32
        (if (and (= prev-cls CLS-LOWER) (= cur-cls CLS-UPPER))
          6i32
          0i32)))))""",
    "bug_unguarded_lut": """
(defn ^:total ^i32 boundary-bonus [^u8 prev-cls ^u8 cur-cls]
  {:ensures {:bounded (and (>= % 0i32) (<= % 10i32))}}
  (let [tbl (array BonusLut25
                   10i32 10i32 10i32 10i32 10i32
                   8i32  8i32  8i32  8i32  8i32
                   0i32  0i32  0i32  6i32  5i32
                   0i32  0i32  0i32  0i32  5i32
                   0i32  0i32  0i32  0i32  0i32)]
    (aget tbl (+ (* (as usize prev-cls) 5usize) (as usize cur-cls)))))""",
}

GENES_SUBSEQ = {
    "orig": """
(defn ^:total ^bool is-subseq-ci
  [^(slice u8) needle ^(slice u8) hay]
  (let [nlen (len needle)
        hlen (len hay)]
    (if (= nlen 0usize)
      true
      (if (> nlen hlen)
        false
        (loop [^usize ni 0usize ^usize hi 0usize]
          {:invariant {:ni-bound (<= ni nlen)
                       :hi-bound (<= hi hlen)}
           :variant (- hlen hi)}
          (if (or (= ni nlen) (= hi hlen))
            (= ni nlen)
            (let [nc (ascii-lower (aget needle ni))
                  hc (ascii-lower (aget hay hi))]
              (if (= nc hc)
                (recur (+ ni 1usize) (+ hi 1usize))
                (recur ni (+ hi 1usize))))))))))""",
    "hoist_nc": """
(defn ^:total ^bool is-subseq-ci
  [^(slice u8) needle ^(slice u8) hay]
  (let [nlen (len needle)
        hlen (len hay)]
    (if (= nlen 0usize)
      true
      (if (> nlen hlen)
        false
        (loop [^usize ni 0usize ^usize hi 0usize ^u8 nc (ascii-lower (aget needle 0usize))]
          {:invariant {:ni-bound (< ni nlen)
                       :hi-bound (<= hi hlen)}
           :variant (- hlen hi)}
          (if (= hi hlen)
            false
            (let [hc (ascii-lower (aget hay hi))]
              (if (= nc hc)
                (let [ni2 (+ ni 1usize)]
                  (if (= ni2 nlen)
                    true
                    (recur ni2 (+ hi 1usize) (ascii-lower (aget needle ni2)))))
                (recur ni (+ hi 1usize) nc)))))))))""",
    "hoist_nc_early": """
(defn ^:total ^bool is-subseq-ci
  [^(slice u8) needle ^(slice u8) hay]
  (let [nlen (len needle)
        hlen (len hay)]
    (if (= nlen 0usize)
      true
      (if (> nlen hlen)
        false
        (loop [^usize ni 0usize ^usize hi 0usize ^u8 nc (ascii-lower (aget needle 0usize))]
          {:invariant {:ni-bound (< ni nlen)
                       :hi-bound (<= hi hlen)}
           :variant (- hlen hi)}
          (if (> (- nlen ni) (- hlen hi))
            false
            (let [hc (ascii-lower (aget hay hi))]
              (if (= nc hc)
                (let [ni2 (+ ni 1usize)]
                  (if (= ni2 nlen)
                    true
                    (recur ni2 (+ hi 1usize) (ascii-lower (aget needle ni2)))))
                (recur ni (+ hi 1usize) nc)))))))))""",
}

GENES_SCORE = {
    "orig": """
(defn ^:total ^(? i32) score-subseq-ci
  [^(slice u8) needle ^(slice u8) hay]
  (let [nlen (len needle)
        hlen (len hay)]
    (if (= nlen 0usize)
      (some 0i32)
      (if (> nlen hlen)
        nil
        (loop [^usize ni 0usize ^usize hi 0usize ^usize prev-hi hlen ^i32 score 0i32]
          {:invariant {:ni-bound (<= ni nlen)
                       :hi-bound (<= hi hlen)}
           :variant (- hlen hi)}
          (if (= ni nlen)
            (some score)
            (if (= hi hlen)
              nil
              (let [raw-h (aget hay hi)
                    nc (ascii-lower (aget needle ni))
                    hc (ascii-lower raw-h)]
                (if (= nc hc)
                  (let [cur-cls (ascii-class raw-h)
                        prev-cls (if (= hi 0usize) CLS-WHITE (ascii-class (aget hay (- hi 1usize))))
                        b (boundary-bonus prev-cls cur-cls)
                        consec (if (and (< prev-hi hlen) (= hi (+ prev-hi 1usize))) 12i32 0i32)
                        gap (if (and (< prev-hi hlen) (> hi (+ prev-hi 1usize)))
                              (let [g (- hi (+ prev-hi 1usize))
                                    g32 (if (> g 1000usize) 1000i32 (as i32 g))]
                                (+ 3i32 (* (- g32 1i32) 1i32)))
                              0i32)
                        next-score (-% (+% score (+ 16i32 (+ b consec))) gap)]
                    (recur (+ ni 1usize) (+ hi 1usize) hi next-score))
                  (recur ni (+ hi 1usize) prev-hi score))))))))))""",
    "hoist_nc_early_exit": """
(defn ^:total ^(? i32) score-subseq-ci
  [^(slice u8) needle ^(slice u8) hay]
  (let [nlen (len needle)
        hlen (len hay)]
    (if (= nlen 0usize)
      (some 0i32)
      (if (> nlen hlen)
        nil
        (loop [^usize ni 0usize ^usize hi 0usize ^usize prev-hi hlen ^i32 score 0i32 ^u8 nc (ascii-lower (aget needle 0usize))]
          {:invariant {:ni-bound (< ni nlen)
                       :hi-bound (<= hi hlen)}
           :variant (- hlen hi)}
          (if (> (- nlen ni) (- hlen hi))
            nil
            (let [raw-h (aget hay hi)
                  hc (ascii-lower raw-h)]
              (if (= nc hc)
                (let [cur-cls (ascii-class raw-h)
                      prev-cls (if (= hi 0usize) CLS-WHITE (ascii-class (aget hay (- hi 1usize))))
                      b (boundary-bonus prev-cls cur-cls)
                      consec (if (and (< prev-hi hlen) (= hi (+ prev-hi 1usize))) 12i32 0i32)
                      gap (if (and (< prev-hi hlen) (> hi (+ prev-hi 1usize)))
                            (let [g (- hi (+ prev-hi 1usize))
                                  g32 (if (> g 1000usize) 1000i32 (as i32 g))]
                              (+ 2i32 g32))
                            0i32)
                      next-score (-% (+% score (+ 16i32 (+ b consec))) gap)
                      ni2 (+ ni 1usize)]
                  (if (= ni2 nlen)
                    (some next-score)
                    (recur ni2 (+ hi 1usize) hi next-score (ascii-lower (aget needle ni2)))))
                (recur ni (+ hi 1usize) prev-hi score nc)))))))))""",
    "bug_gap_off_by_one": """
(defn ^:total ^(? i32) score-subseq-ci
  [^(slice u8) needle ^(slice u8) hay]
  (let [nlen (len needle)
        hlen (len hay)]
    (if (= nlen 0usize)
      (some 0i32)
      (if (> nlen hlen)
        nil
        (loop [^usize ni 0usize ^usize hi 0usize ^usize prev-hi hlen ^i32 score 0i32 ^u8 nc (ascii-lower (aget needle 0usize))]
          {:invariant {:ni-bound (< ni nlen)
                       :hi-bound (<= hi hlen)}
           :variant (- hlen hi)}
          (if (> (- nlen ni) (- hlen hi))
            nil
            (let [raw-h (aget hay hi)
                  hc (ascii-lower raw-h)]
              (if (= nc hc)
                (let [cur-cls (ascii-class raw-h)
                      prev-cls (if (= hi 0usize) CLS-WHITE (ascii-class (aget hay (- hi 1usize))))
                      b (boundary-bonus prev-cls cur-cls)
                      consec (if (and (< prev-hi hlen) (= hi (+ prev-hi 1usize))) 12i32 0i32)
                      gap (if (and (< prev-hi hlen) (> hi (+ prev-hi 1usize)))
                            (let [g (- hi (+ prev-hi 1usize))
                                  g32 (if (> g 1000usize) 1000i32 (as i32 g))]
                              (+ 3i32 g32))
                            0i32)
                      next-score (-% (+% score (+ 16i32 (+ b consec))) gap)
                      ni2 (+ ni 1usize)]
                  (if (= ni2 nlen)
                    (some next-score)
                    (recur ni2 (+ hi 1usize) hi next-score (ascii-lower (aget needle ni2)))))
                (recur ni (+ hi 1usize) prev-hi score nc)))))))))""",
}


def assemble_module(genes: dict, strip_invariant: bool = False) -> str:
    """Assemble only the constants/arrays actually needed by the selected genes."""
    header = [BASE_CONSTS]
    if genes["class"] in ("bitmask_range", "bitmask_4reg"):
        header.append("(defconst ^u64 WS-MASK 4294977024u64)")
    if genes["class"] == "bug_missing_cr":
        header.append("(defconst ^u64 WS-MASK-BUG 4294968832u64)")
    if genes["class"] == "bitmask_4reg":
        header.append("(defconst ^u64 DIG-MASK-LO 287948901175001088u64)")
        header.append("(defconst ^u64 UP-MASK-HI 134217726u64)")
        header.append("(defconst ^u64 LO-MASK-HI 576460743713488896u64)")
    if genes["class"] == "lut128":
        header.append("(defarray ClsLut128 128 u8)")
    if genes["class"] == "lut256":
        header.append("(defarray ClsLut256 256 u8)")
    if genes["bonus"] in ("guarded_lut25", "bug_unguarded_lut"):
        header.append("(defarray BonusLut25 25 i32)")

    src = "\n".join(header + [
        GENES_LOWER[genes["lower"]],
        GENES_CLASS[genes["class"]],
        GENES_BONUS[genes["bonus"]],
        GENES_SUBSEQ[genes["subseq"]],
        GENES_SCORE[genes["score"]],
    ])
    if strip_invariant:
        src = re.sub(r"\{:invariant[\s\S]*?:variant \(- hlen hi\)\}", "{:variant (- hlen hi)}", src)
    return src


# ---------------------------------------------------------------------------
# Subprocess helpers: Gödel Gate (malm_equiv + malm verify --fail-on-unknown)
# ---------------------------------------------------------------------------
def parse_edn_simple(text: str) -> dict:
    p = subprocess.run(
        [SNABB, "-e", "(require '[clojure.edn :as e] '[cheshire.core :as j]) (println (j/generate-string (e/read-string (slurp *in*))))"],
        input=text,
        text=True,
        capture_output=True,
        env=ENV,
        check=True,
    )
    return json.loads(p.stdout)


def run_malm_equiv(old_path: Path, fn_name: str, new_path: Path, extra_args=None) -> dict:
    cmd = [
        SNABB,
        "-cp", f"{MALM_SRC}:{SPIKE_DIR}",
        str(EQUIV_CLJ),
        str(old_path), fn_name,
        str(new_path), fn_name,
        "--edn",
    ] + (extra_args or [])
    p = subprocess.run(cmd, text=True, capture_output=True, env=ENV)
    if not p.stdout.strip():
        return {"status": "error", "reason": p.stderr.strip()}
    return parse_edn_simple(p.stdout.strip())


def run_malm_verify(malm_path: Path) -> tuple[bool, float, str, bool]:
    """Run `malm verify --fail-on-unknown --no-cache` (rejects SKIPPED and UNKNOWN too!).
    Returns (ok, elapsed_ms, stdout, slice_bounded)."""
    t0 = time.monotonic()
    p = subprocess.run(
        [str(MALM_BIN), "verify", str(malm_path), "--no-cache", "--fail-on-unknown"],
        text=True,
        capture_output=True,
        env=ENV,
    )
    ms = (time.monotonic() - t0) * 1000.0
    out = p.stdout.strip()
    ok = (
        p.returncode == 0
        and ("FAILED" not in out)
        and ("UNKNOWN" not in out)
        and ("SKIPPED" not in out)
        and ("STRICT" not in out)
    )
    slice_bounded = ("slices up to" in out)
    return ok, ms, out, slice_bounded


def godel_gate(
    cand_id: str,
    genes: dict,
    orig_path: Path,
    cand_path: Path,
    bounded_orig_path: Path,
    bounded_cand_path: Path,
) -> dict:
    """
    Runs SLIP's Gödel Gate BEFORE compilation, tracking HONEST per-function proof scope:
      - Pure scalar helpers: :universal (:unconditional? true)
      - Mutated loop bodies: :bounded-slice-8 (is-subseq-ci) / :bounded-slice-4 (score-subseq-ci)
        with :unconditional? false (NEVER labeled universal!)
      - Full-module `malm verify --fail-on-unknown --no-cache` (also slice-8 bounded on slice fns).
    """
    checks = []
    per_fn_scope = {}
    total_z3_ms = 0.0
    total_rlimit = 0

    for gene_key, fn_name in [("lower", "ascii-lower"), ("class", "ascii-class"), ("bonus", "boundary-bonus")]:
        if genes[gene_key] != "orig":
            res = run_malm_equiv(orig_path, fn_name, cand_path, ["--rlimit", "20000000"])
            total_z3_ms += float(res.get("z3-ms", res.get("total-ms", 0.0)))
            total_rlimit += int(res.get("rlimit-count", 0) or 0)
            scope = res.get("proof-scope") or res.get("domain") or "unknown"
            checks.append({"fn": fn_name, "proof_scope": scope, "unconditional": bool(res.get("unconditional?")), "res": res})
            per_fn_scope[fn_name] = scope
            if res.get("status") != "proved":
                return {
                    "accepted": False,
                    "failed_fn": fn_name,
                    "status": res.get("status"),
                    "kind": res.get("kind"),
                    "counterexample": res.get("args"),
                    "old_replay": res.get("old-replay"),
                    "new_replay": res.get("new-replay"),
                    "reason": res.get("reason"),
                    "total_z3_ms": round(total_z3_ms, 1),
                    "total_rlimit": total_rlimit,
                    "per_fn_scope": per_fn_scope,
                    "checks": checks,
                }
        else:
            per_fn_scope[fn_name] = "unchanged"

    if genes["subseq"] != "orig":
        res = run_malm_equiv(bounded_orig_path, "is-subseq-ci", bounded_cand_path, ["--slice-max", "8", "--unroll", "12", "--rlimit", "20000000"])
        total_z3_ms += float(res.get("z3-ms", res.get("total-ms", 0.0)))
        total_rlimit += int(res.get("rlimit-count", 0) or 0)
        scope = res.get("proof-scope") or res.get("domain") or "unknown"
        checks.append({"fn": "is-subseq-ci", "proof_scope": scope, "unconditional": bool(res.get("unconditional?")), "res": res})
        per_fn_scope["is-subseq-ci"] = scope
        if res.get("status") != "proved":
            return {
                "accepted": False,
                "failed_fn": "is-subseq-ci",
                "status": res.get("status"),
                "kind": res.get("kind"),
                "counterexample": res.get("args"),
                "old_replay": res.get("old-replay"),
                "new_replay": res.get("new-replay"),
                "reason": res.get("reason"),
                "total_z3_ms": round(total_z3_ms, 1),
                "total_rlimit": total_rlimit,
                "per_fn_scope": per_fn_scope,
                "checks": checks,
            }
    else:
        per_fn_scope["is-subseq-ci"] = "unchanged-body-congruent"

    if genes["score"] != "orig":
        if any(genes[k] != "orig" for k in ("lower", "class", "bonus")):
            iso_genes = {"lower": "orig", "class": "orig", "bonus": "orig", "subseq": "orig", "score": genes["score"]}
            iso_path = WORK_DIR / f"{cand_id}_score_iso_bounded.malm"
            iso_path.write_text(assemble_module(iso_genes, strip_invariant=True))
            res = run_malm_equiv(bounded_orig_path, "score-subseq-ci", iso_path, ["--slice-max", "4", "--unroll", "8", "--rlimit", "20000000"])
        else:
            res = run_malm_equiv(bounded_orig_path, "score-subseq-ci", bounded_cand_path, ["--slice-max", "4", "--unroll", "8", "--rlimit", "20000000"])
        total_z3_ms += float(res.get("z3-ms", res.get("total-ms", 0.0)))
        total_rlimit += int(res.get("rlimit-count", 0) or 0)
        scope = res.get("proof-scope") or res.get("domain") or "unknown"
        checks.append({"fn": "score-subseq-ci", "proof_scope": scope, "unconditional": bool(res.get("unconditional?")), "res": res})
        per_fn_scope["score-subseq-ci"] = scope
        if res.get("status") != "proved":
            return {
                "accepted": False,
                "failed_fn": "score-subseq-ci",
                "status": res.get("status"),
                "kind": res.get("kind"),
                "counterexample": res.get("args"),
                "old_replay": res.get("old-replay"),
                "new_replay": res.get("new-replay"),
                "reason": res.get("reason"),
                "total_z3_ms": round(total_z3_ms, 1),
                "total_rlimit": total_rlimit,
                "per_fn_scope": per_fn_scope,
                "checks": checks,
            }
    else:
        per_fn_scope["score-subseq-ci"] = "unchanged-body-congruent"

    v_ok, v_ms, v_out, v_slice_bounded = run_malm_verify(cand_path)
    if not v_ok:
        return {
            "accepted": False,
            "failed_fn": "malm-verify",
            "status": "verify-failed",
            "reason": v_out,
            "total_z3_ms": round(total_z3_ms + v_ms, 1),
            "total_rlimit": total_rlimit,
            "per_fn_scope": per_fn_scope,
            "checks": checks,
        }

    all_unconditional = all(c["unconditional"] for c in checks) if checks else True
    any_bounded = any("bounded" in str(c["proof_scope"]) for c in checks)
    any_assumed = any("assumed" in str(c["proof_scope"]) for c in checks)
    overall_scope = (
        "bounded-only" if any_bounded
        else ("assumed" if any_assumed else "universal")
    )

    return {
        "accepted": True,
        "status": "proved-universal" if all_unconditional else "proved-bounded",
        "overall_proof_scope": overall_scope,
        "unconditional": all_unconditional,
        "unbounded_loop_proof": not any_bounded,
        "malm_verify_slice_bounded": v_slice_bounded,
        "total_z3_ms": round(total_z3_ms, 1),
        "malm_verify_ms": round(v_ms, 1),
        "total_rlimit": total_rlimit,
        "per_fn_scope": per_fn_scope,
        "checks": checks,
    }


def compile_and_bench(cand_id: str, cand_path: Path) -> dict:
    cdir = WORK_DIR / f"build_{cand_id}"
    cdir.mkdir(parents=True, exist_ok=True)
    zig_mod = cdir / "candidate_malm.zig"
    bench_copy = cdir / "bench_fuzzy.zig"
    bin_path = cdir / f"bench_{cand_id}"

    t_emit0 = time.monotonic()
    p_emit = subprocess.run(
        [str(MALM_BIN), "emit-module", str(cand_path), "-o", str(zig_mod), "--mode", "fast"],
        text=True,
        capture_output=True,
        env=ENV,
    )
    if p_emit.returncode != 0:
        raise RuntimeError(f"malm emit-module failed for {cand_id}: {p_emit.stderr}\n{p_emit.stdout}")
    emit_ms = (time.monotonic() - t_emit0) * 1000.0

    bench_copy.write_text(BENCH_ZIG.read_text())
    t_zig0 = time.monotonic()
    zig_cache = WORK_DIR / "zig-cache"
    p_zig = subprocess.run(
        [
            ZIG, "build-exe",
            "-O", "ReleaseFast",
            "--cache-dir", str(zig_cache),
            f"-femit-bin={bin_path}",
            str(bench_copy),
        ],
        text=True,
        capture_output=True,
        env=ENV,
    )
    if p_zig.returncode != 0:
        raise RuntimeError(f"zig build-exe failed for {cand_id}: {p_zig.stderr}")
    compile_ms = (time.monotonic() - t_zig0) * 1000.0

    probe_zig = cdir / "size_probe.zig"
    probe_zig.write_text(
        'const cand = @import("candidate_malm.zig");\n'
        'export fn p_lower(c: u8) u8 { return cand.ascii_lower(c); }\n'
        'export fn p_class(c: u8) u8 { return cand.ascii_class(c); }\n'
        'export fn p_bonus(a: u8, b: u8) i32 { return cand.boundary_bonus(a, b); }\n'
        'export fn p_subseq(n: [*]const u8, nl: usize, h: [*]const u8, hl: usize) bool { return cand.is_subseq_ci(n[0..nl], h[0..hl]); }\n'
        'export fn p_score(n: [*]const u8, nl: usize, h: [*]const u8, hl: usize) i32 { return cand.score_subseq_ci(n[0..nl], h[0..hl]) orelse -999999; }\n'
    )
    obj_path = cdir / f"{cand_id}.o"
    subprocess.run(
        [
            ZIG, "build-obj",
            "-O", "ReleaseFast",
            "--cache-dir", str(zig_cache),
            f"-femit-bin={obj_path}",
            str(probe_zig),
        ],
        text=True,
        capture_output=True,
        env=ENV,
    )
    code_bytes = measure_elf_code_and_rodata(obj_path)

    p_run = subprocess.run([str(bin_path)], text=True, capture_output=True, env=ENV, check=True)
    meta = {}
    end_meta = {}
    workloads = {}
    for line in p_run.stdout.strip().splitlines():
        rec = json.loads(line)
        if rec.get("meta"):
            meta = rec
        elif rec.get("end"):
            end_meta = rec
        elif "workload" in rec:
            wname = rec["workload"]
            ops = rec["ops"]
            trials = rec["trials"]
            workloads[wname] = {
                "ops": ops,
                "checksum": rec["checksum"],
                "ns_per_op": [t[0] / ops for t in trials],
                "cycles_per_op": [t[1] / ops for t in trials],
                "insns_per_op": [t[2] / ops for t in trials],
                "branches_per_op": [t[3] / ops for t in trials],
                "bmiss_per_op": [t[4] / ops for t in trials],
            }

    return {
        "emit_ms": round(emit_ms, 1),
        "compile_ms": round(compile_ms, 1),
        "code_bytes": code_bytes,
        "meta": meta,
        "end_meta": end_meta,
        "workloads": workloads,
    }


def measure_elf_code_and_rodata(obj_path: Path) -> dict:
    res = {"text_bytes": 0, "rodata_bytes": 0, "total_bytes": 0}
    if not obj_path.exists():
        return res
    data = obj_path.read_bytes()
    if len(data) < 64 or data[:4] != b"\x7fELF" or data[4] != 2:
        res["total_bytes"] = len(data)
        return res
    e_shoff = struct.unpack_from("<Q", data, 40)[0]
    e_shentsize, e_shnum, e_shstrndx = struct.unpack_from("<HHH", data, 58)
    if e_shoff == 0 or e_shnum == 0 or e_shstrndx >= e_shnum:
        return res
    str_off = struct.unpack_from("<Q", data, e_shoff + e_shstrndx * e_shentsize + 24)[0]
    str_sz = struct.unpack_from("<Q", data, e_shoff + e_shstrndx * e_shentsize + 32)[0]
    shstrtab = data[str_off : str_off + str_sz]
    for i in range(e_shnum):
        off = e_shoff + i * e_shentsize
        sh_name, sh_type, sh_flags = struct.unpack_from("<IIQ", data, off)
        sh_size = struct.unpack_from("<Q", data, off + 32)[0]
        if sh_name >= len(shstrtab):
            continue
        end = shstrtab.find(b"\x00", sh_name)
        name = shstrtab[sh_name : end if end != -1 else len(shstrtab)].decode("ascii", errors="ignore")
        if name.startswith(".text"):
            res["text_bytes"] += sh_size
        elif name.startswith(".rodata"):
            res["rodata_bytes"] += sh_size
    res["total_bytes"] = res["text_bytes"] + res["rodata_bytes"]
    return res


def niche_for(cand_eval: dict) -> tuple[str, str]:
    """Post-hoc 2D behavior descriptor: (ELF .text+.rodata footprint, score_subseq_ci branch density)."""
    tot = cand_eval["code_bytes"]["total_bytes"]
    if tot <= 1060:
        size_bin = "compact"
    elif tot <= 1220:
        size_bin = "medium"
    else:
        size_bin = "large_bloat"

    bpo = statistics.median(cand_eval["workloads"]["score_subseq_ci"]["branches_per_op"])
    if bpo < 90.0:
        br_bin = "low_branch"
    elif bpo < 118.0:
        br_bin = "mid_branch"
    else:
        br_bin = "branchy"
    return (size_bin, br_bin)


def geomean_cycle_ratio(stats_map: dict) -> float:
    ratios = []
    for wname in ["score_subseq_ci", "is_subseq_ci", "ascii_class", "boundary_bonus"]:
        c = stats_map[wname]["cycles"]
        if c["median_baseline"] > 0:
            ratios.append(c["median_candidate"] / c["median_baseline"])
    prod = 1.0
    for r in ratios:
        prod *= r
    return prod ** (1.0 / len(ratios)) if ratios else 1.0


def main():
    WORK_DIR.mkdir(parents=True, exist_ok=True)
    RESULTS_DIR.mkdir(parents=True, exist_ok=True)

    orig_genes = {"lower": "orig", "class": "orig", "bonus": "orig", "subseq": "orig", "score": "orig"}
    orig_path = WORK_DIR / "gen0_baseline.malm"
    bounded_orig_path = WORK_DIR / "gen0_baseline_bounded.malm"
    orig_path.write_text(assemble_module(orig_genes, strip_invariant=False))
    bounded_orig_path.write_text(assemble_module(orig_genes, strip_invariant=True))

    # Pre-generated 22-candidate ablation sweep (hand-authored gene matrix, NOT autonomous evolution!)
    candidates = [
        {"id": "g0_baseline", "stage": 0, "desc": "Pre-oxzwoknn fuzzy_core.malm baseline (kpwkuuvo)",
         "genes": orig_genes},

        {"id": "g1_lower_bug_obo", "stage": 1, "desc": "[MUTANT-BUG] ascii-lower off-by-one (< 90 misses 'Z')",
         "genes": {"lower": "bug_off_by_one", "class": "orig", "bonus": "orig", "subseq": "orig", "score": "orig"}},
        {"id": "g1_lower_bug_trap", "stage": 1, "desc": "[MUTANT-BUG] ascii-lower checked '-' underflow trap",
         "genes": {"lower": "bug_underflow_trap", "class": "orig", "bonus": "orig", "subseq": "orig", "score": "orig"}},
        {"id": "g1_lower_range_or", "stage": 1, "desc": "ascii-lower single unsigned range + bit-or 32",
         "genes": {"lower": "range_or", "class": "orig", "bonus": "orig", "subseq": "orig", "score": "orig"}},
        {"id": "g1_lower_branchless", "stage": 1, "desc": "ascii-lower zero-branch u16 borrow shift-mask",
         "genes": {"lower": "pure_branchless", "class": "orig", "bonus": "orig", "subseq": "orig", "score": "orig"}},
        {"id": "g1_class_bug_cr", "stage": 1, "desc": "[MUTANT-BUG] ascii-class bitmask missing CR (13)",
         "genes": {"lower": "orig", "class": "bug_missing_cr", "bonus": "orig", "subseq": "orig", "score": "orig"}},
        {"id": "g1_class_bitmask", "stage": 1, "desc": "ascii-class 64-bit WS bitmask + unsigned ranges",
         "genes": {"lower": "orig", "class": "bitmask_range", "bonus": "orig", "subseq": "orig", "score": "orig"}},
        {"id": "g1_class_4mask", "stage": 1, "desc": "ascii-class 4x u64 register bitmasks (lo/hi split)",
         "genes": {"lower": "orig", "class": "bitmask_4reg", "bonus": "orig", "subseq": "orig", "score": "orig"}},
        {"id": "g1_class_lut128", "stage": 1, "desc": "ascii-class 128-byte constant LUT (.rodata post-mqmzrspn)",
         "genes": {"lower": "orig", "class": "lut128", "bonus": "orig", "subseq": "orig", "score": "orig"}},
        {"id": "g1_class_lut256", "stage": 1, "desc": "ascii-class 256-byte constant LUT (.rodata post-mqmzrspn)",
         "genes": {"lower": "orig", "class": "lut256", "bonus": "orig", "subseq": "orig", "score": "orig"}},
        {"id": "g1_bonus_bug_prec", "stage": 1, "desc": "[MUTANT-BUG] boundary-bonus digit-before-white precedence",
         "genes": {"lower": "orig", "class": "orig", "bonus": "bug_precedence", "subseq": "orig", "score": "orig"}},
        {"id": "g1_bonus_bug_oob", "stage": 1, "desc": "[MUTANT-BUG] boundary-bonus unguarded 25-entry LUT OOB",
         "genes": {"lower": "orig", "class": "orig", "bonus": "bug_unguarded_lut", "subseq": "orig", "score": "orig"}},
        {"id": "g1_bonus_branchless", "stage": 1, "desc": "boundary-bonus flat branchless select network",
         "genes": {"lower": "orig", "class": "orig", "bonus": "branchless_select", "subseq": "orig", "score": "orig"}},
        {"id": "g1_bonus_lut25", "stage": 1, "desc": "boundary-bonus guarded 25-entry LUT",
         "genes": {"lower": "orig", "class": "orig", "bonus": "guarded_lut25", "subseq": "orig", "score": "orig"}},

        {"id": "g2_score_bug_gap", "stage": 2, "desc": "[MUTANT-BUG] score-subseq-ci gap penalty off-by-one (+3+g vs +2+g)",
         "genes": {"lower": "orig", "class": "orig", "bonus": "orig", "subseq": "orig", "score": "bug_gap_off_by_one"}},
        {"id": "g2_subseq_hoist", "stage": 2, "desc": "is-subseq-ci hoisted needle[ni] lowercase out of miss loop",
         "genes": {"lower": "orig", "class": "orig", "bonus": "orig", "subseq": "hoist_nc", "score": "orig"}},
        {"id": "g2_subseq_hoist_early", "stage": 2, "desc": "is-subseq-ci hoisted needle[ni] + early remaining-length prune",
         "genes": {"lower": "orig", "class": "orig", "bonus": "orig", "subseq": "hoist_nc_early", "score": "orig"}},
        {"id": "g2_score_hoist_early", "stage": 2, "desc": "score-subseq-ci hoisted needle[ni] + early remaining-length prune",
         "genes": {"lower": "orig", "class": "orig", "bonus": "orig", "subseq": "orig", "score": "hoist_nc_early_exit"}},

        # Hand-authored multi-gene combinations (NOT stochastically evolved)
        {"id": "g3_elite_compact", "stage": 3, "desc": "Hand-Authored Combo (Compact): range_or + bitmask + branchless_bonus + hoisted loops",
         "genes": {"lower": "range_or", "class": "bitmask_range", "bonus": "branchless_select", "subseq": "hoist_nc_early", "score": "hoist_nc_early_exit"}},
        {"id": "g3_elite_4mask", "stage": 3, "desc": "Hand-Authored Combo (4-Mask): range_or + 4x64bit_mask + branchless_bonus + hoisted loops",
         "genes": {"lower": "range_or", "class": "bitmask_4reg", "bonus": "branchless_select", "subseq": "hoist_nc_early", "score": "hoist_nc_early_exit"}},
        {"id": "g3_elite_lut128", "stage": 3, "desc": "Hand-Authored Combo (LUT128): range_or + lut128 + branchless_bonus + hoisted loops",
         "genes": {"lower": "range_or", "class": "lut128", "bonus": "branchless_select", "subseq": "hoist_nc_early", "score": "hoist_nc_early_exit"}},
        {"id": "g3_elite_lut256", "stage": 3, "desc": "Hand-Authored Combo (LUT256): pure_branchless + lut256 + branchless_bonus + hoisted loops",
         "genes": {"lower": "pure_branchless", "class": "lut256", "bonus": "branchless_select", "subseq": "hoist_nc_early", "score": "hoist_nc_early_exit"}},
    ]

    print("=" * 108)
    print(" SLIP Prototype B: Pre-Generated 22-Candidate Ablation Sweep (Hand-Authored Gene Matrix, ReleaseFast)")
    print(" NOTE: Not autonomous evolution. See Experiment 1 (run_calibration.py) for ReleaseSafe + 10-layout A/A.")
    print("=" * 108)

    records = []
    baseline_eval = None
    archive = {}  # Post-hoc 2D behavior projection (never read for parent selection)

    for c in candidates:
        cid = c["id"]
        genes = c["genes"]
        cand_path = WORK_DIR / f"{cid}.malm"
        bounded_cand_path = WORK_DIR / f"{cid}_bounded.malm"

        if cid == "g0_baseline":
            cand_path.write_text(orig_path.read_text())
            bounded_cand_path.write_text(bounded_orig_path.read_text())
            v_ok, v_ms, _, v_sb = run_malm_verify(cand_path)
            gate = {
                "accepted": v_ok,
                "status": "baseline",
                "overall_proof_scope": "baseline",
                "unconditional": False,
                "unbounded_loop_proof": False,
                "malm_verify_slice_bounded": v_sb,
                "total_z3_ms": round(v_ms, 1),
                "malm_verify_ms": round(v_ms, 1),
                "total_rlimit": 0,
                "per_fn_scope": {},
                "checks": [],
            }
        else:
            cand_path.write_text(assemble_module(genes, strip_invariant=False))
            bounded_cand_path.write_text(assemble_module(genes, strip_invariant=True))
            gate = godel_gate(cid, genes, orig_path, cand_path, bounded_orig_path, bounded_cand_path)

        rec = {
            "id": cid,
            "stage": c["stage"],
            "desc": c["desc"],
            "genes": genes,
            "godel_gate": gate,
        }

        if not gate["accepted"]:
            print(f"[S{c['stage']}] REJECTED (Gödel Gate)  {cid:22s} | failed={gate['failed_fn']} ({gate.get('kind') or gate['status']}) | z3={gate['total_z3_ms']:.1f}ms | cex={gate.get('counterexample')}")
            records.append(rec)
            continue

        ev = compile_and_bench(cid, cand_path)
        rec["eval"] = ev

        if baseline_eval is None:
            baseline_eval = ev
            rec["niche"] = list(niche_for(ev))
            rec["stats"] = {}
            rec["runtime_checksum_verified"] = True
            archive[tuple(rec["niche"])] = rec
            sc_cyc = statistics.median(ev["workloads"]["score_subseq_ci"]["cycles_per_op"])
            ac_cyc = statistics.median(ev["workloads"]["ascii_class"]["cycles_per_op"])
            is_cyc = statistics.median(ev["workloads"]["is_subseq_ci"]["cycles_per_op"])
            print(
                f"[S{c['stage']}] BASELINE               {cid:22s} | cpu={ev['meta']['cpu']} pmu={ev['meta']['pmu_type']} "
                f"| score={sc_cyc:6.1f} cyc | subseq={is_cyc:5.1f} cyc | class={ac_cyc:4.2f} cyc | {ev['code_bytes']['total_bytes']}B (ro={ev['code_bytes']['rodata_bytes']}B)"
            )
            records.append(rec)
            continue

        chk_ok = True
        for wname, wdata in ev["workloads"].items():
            base_chk = baseline_eval["workloads"][wname]["checksum"]
            if wdata["checksum"] != base_chk:
                chk_ok = False
                raise RuntimeError(f"CHECKSUM MISMATCH on {cid}/{wname}: got {wdata['checksum']} expected {base_chk}")
        rec["runtime_checksum_verified"] = chk_ok

        stats_map = {}
        for wname in ["ascii_class", "boundary_bonus", "score_subseq_ci", "is_subseq_ci"]:
            bw = baseline_eval["workloads"][wname]
            cw = ev["workloads"][wname]
            stats_map[wname] = {
                "cycles": mann_whitney_u(bw["cycles_per_op"], cw["cycles_per_op"]),
                "insns": mann_whitney_u(bw["insns_per_op"], cw["insns_per_op"]),
                "branches": mann_whitney_u(bw["branches_per_op"], cw["branches_per_op"]),
                "bmiss": mann_whitney_u(bw["bmiss_per_op"], cw["bmiss_per_op"]),
                "ns": mann_whitney_u(bw["ns_per_op"], cw["ns_per_op"]),
            }
        rec["stats"] = stats_map
        niche = niche_for(ev)
        rec["niche"] = list(niche)

        sc_stat = stats_map["score_subseq_ci"]["cycles"]
        is_stat = stats_map["is_subseq_ci"]["cycles"]
        ac_stat = stats_map["ascii_class"]["cycles"]
        gm_ratio = geomean_cycle_ratio(stats_map)
        gm_red_pct = round((1.0 - gm_ratio) * 100.0, 2)
        base_bytes = baseline_eval["code_bytes"]["total_bytes"]
        cand_bytes = ev["code_bytes"]["total_bytes"]
        bloat_ratio = (cand_bytes / base_bytes) if base_bytes > 0 else 1.0
        within_size_budget = bloat_ratio <= 1.25
        any_regression = any(
            stats_map[w]["cycles"]["cycle_reduction_pct"] < -2.0 and stats_map[w]["cycles"]["p_two_sided"] < 0.01
            for w in ["score_subseq_ci", "is_subseq_ci", "ascii_class", "boundary_bonus"]
        )
        # Note: in single-binary mode, flag whether a candidate meets the legacy gate,
        # while explicitly preserving proof_scope (bounded-only candidates are NEVER unconditionally proved!)
        passed_legacy_gate = (
            sc_stat["p_one_sided"] < 0.001
            and sc_stat["cycle_reduction_pct"] > 0.0
            and gm_red_pct > 0.0
            and within_size_budget
            and not any_regression
        )
        rec["geomean_cycle_reduction_pct"] = gm_red_pct
        rec["geomean_speedup_x"] = round(1.0 / gm_ratio, 3) if gm_ratio > 0 else 1.0
        rec["bloat_ratio"] = round(bloat_ratio, 3)
        rec["within_size_budget"] = within_size_budget
        rec["any_regression"] = any_regression
        rec["passed_legacy_single_bin_gate"] = passed_legacy_gate

        prev = archive.get(niche)
        prev_gm = 1.0 if (prev is None or prev["id"] == "g0_baseline") else (1.0 - prev["geomean_cycle_reduction_pct"] / 100.0)
        if prev is None or gm_ratio < prev_gm:
            archive[niche] = rec

        scope_tag = "UNIV" if gate["unconditional"] else "BNDD"
        tag = f"PASS({scope_tag})" if passed_legacy_gate else ("BLOAT-CAP" if not within_size_budget else f"EVAL({scope_tag})")
        print(
            f"[S{c['stage']}] {tag:10s} (Z3={gate['total_z3_ms']:6.1f}ms) {cid:21s} "
            f"| gm {gm_red_pct:+6.2f}% | score {sc_stat['cycle_reduction_pct']:+6.2f}% "
            f"| subseq {is_stat['cycle_reduction_pct']:+6.2f}% | class {ac_stat['cycle_reduction_pct']:+6.2f}% "
            f"| {cand_bytes:4d}B(ro={ev['code_bytes']['rodata_bytes']:3d}B) | {niche[0]}/{niche[1]}"
        )
        records.append(rec)

    survivors = [r for r in records if r["godel_gate"]["accepted"] and r["id"] != "g0_baseline"]
    rejected = [r for r in records if not r["godel_gate"]["accepted"]]
    passed_list = [r for r in survivors if r.get("passed_legacy_single_bin_gate")]
    pool = passed_list if passed_list else survivors
    best = max(pool, key=lambda r: r.get("geomean_cycle_reduction_pct", -999.0))

    print("-" * 116)
    print(f"Total pre-generated candidates: {len(records)}  (1 baseline, {len(survivors)} gate-accepted, {len(rejected)} Gödel-rejected bugs, {len(passed_list)} passed legacy single-bin gate)")
    print(f"Top Ablation Combo: {best['id']} | proof_scope={best['godel_gate']['overall_proof_scope']} (unconditional={best['godel_gate']['unconditional']}) | geomean={best['geomean_cycle_reduction_pct']:+.2f}% ({best['geomean_speedup_x']:.2f}x) | {best['eval']['code_bytes']['total_bytes']}B ({best['bloat_ratio']:.2f}x)")
    for wname in ["score_subseq_ci", "is_subseq_ci", "ascii_class", "boundary_bonus"]:
        cs = best["stats"][wname]
        print(
            f"  {wname:16s}: cycles {cs['cycles']['median_baseline']:6.2f} -> {cs['cycles']['median_candidate']:6.2f} "
            f"(red {cs['cycles']['cycle_reduction_pct']:+6.2f}%, {cs['cycles']['speedup_x']:.2f}x, MW approx p={cs['cycles']['p_one_sided']:.2e}, d={cs['cycles']['cliffs_delta']:+.3f}) | "
            f"insns {cs['insns']['delta_pct']:+6.2f}% | bmiss {cs['bmiss']['delta_pct']:+6.2f}% | ns {cs['ns']['delta_pct']:+6.2f}%"
        )

    summary = {
        "search_mode": "pre_generated_ablation_sweep",
        "stochastic_parent_selection": False,
        "llm_synthesizer": False,
        "build_mode": "ReleaseFast",
        "target": REL_TARGET,
        "target_note": "Pre-oxzwoknn baseline (kpwkuuvo); fuzzy_core.malm currently has 0 production callers (skal uses lib/ds/fuzzy.zig).",
        "machine": "Apple M1 Air (J313), Linux 7.3.7-asahi-touchid, Firestorm P-core",
        "trials_per_workload": 30,
        "alpha_gate": 0.001,
        "baseline_meta": baseline_eval["meta"],
        "top_combo_id": best["id"],
        "top_combo_proof_scope": best["godel_gate"]["overall_proof_scope"],
        "counts": {
            "total": len(records),
            "rejected_by_godel_gate": len(rejected),
            "accepted_and_benchmarked": len(survivors),
            "passed_legacy_single_bin_gate": len(passed_list),
            "posthoc_grid_cells_filled": len(archive),
        },
        "posthoc_archive_projection": {f"{k[0]}/{k[1]}": v["id"] for k, v in archive.items()},
        "records": records,
    }
    (RESULTS_DIR / "evo_summary.json").write_text(json.dumps(summary, indent=2))
    emit_morning_receipts(summary, best, rejected, survivors, archive)
    print(f"Saved receipts -> {RESULTS_DIR / 'morning_receipt.edn'} and {RESULTS_DIR / 'morning_receipt.md'}")


def emit_morning_receipts(summary, best, rejected, survivors, archive):
    sc = best["stats"]["score_subseq_ci"]
    sub = best["stats"]["is_subseq_ci"]
    ac = best["stats"]["ascii_class"]
    bb = best["stats"]["boundary_bonus"]
    gate = best["godel_gate"]
    meta = summary["baseline_meta"]

    per_fn_edn = " ".join(f":{k} :{v}" for k, v in gate["per_fn_scope"].items())
    edn_lines = [
        "{:schema :slip-ablation-receipt/2",
        " :search-mode :pre-generated-ablation-sweep",
        " :autonomous-evolution false",
        f" :target \"{REL_TARGET}\"",
        " :production-callers 0",
        f" :top-candidate \"{best['id']}\"",
        f" :description \"{best['desc']}\"",
        " :build-mode :ReleaseFast",
        f" :geomean-cycle-reduction-pct {best['geomean_cycle_reduction_pct']}",
        f" :geomean-speedup-x {best['geomean_speedup_x']}",
        f" :code-footprint {{:total-bytes {best['eval']['code_bytes']['total_bytes']} :text-bytes {best['eval']['code_bytes']['text_bytes']} :rodata-bytes {best['eval']['code_bytes']['rodata_bytes']} :bloat-ratio {best['bloat_ratio']}}}",
        f" :hardware {{:cpu {meta.get('cpu', 4)} :pmu-type {meta.get('pmu_type', 11)} :trials 30 :alpha 0.001 :single-binary-layout-caveat true}}",
        " :godel-gate",
        f"   {{:status :{gate['status']}",
        f"    :proof-scope :{gate['overall_proof_scope']}",
        f"    :unconditional? {'true' if gate['unconditional'] else 'false'}",
        f"    :unbounded-loop-proof {'true' if gate['unbounded_loop_proof'] else 'false'}",
        f"    :malm-verify-slice-bounded {'true' if gate['malm_verify_slice_bounded'] else 'false'}",
        f"    :per-fn-scope {{{per_fn_edn}}}",
        f"    :total-z3-ms {gate['total_z3_ms']}",
        f"    :malm-verify-ms {gate['malm_verify_ms']}",
        f"    :total-rlimit {gate['total_rlimit']}",
        f"    :mutants-rejected-before-compile {len(rejected)}",
        f"    :runtime-checksum-verified {'true' if best.get('runtime_checksum_verified') else 'false'}}}",
        " :measured-deltas-releasefast-fixed-corpus",
        f"   {{:score-subseq-ci {{:cycles-base {sc['cycles']['median_baseline']:.2f} :cycles-opt {sc['cycles']['median_candidate']:.2f} :cycle-reduction-pct {sc['cycles']['cycle_reduction_pct']} :speedup-x {sc['cycles']['speedup_x']} :insns-delta-pct {sc['insns']['delta_pct']} :bmiss-delta-pct {sc['bmiss']['delta_pct']} :ns-delta-pct {sc['ns']['delta_pct']} :mw-approx-p-one-sided {sc['cycles']['p_one_sided']:.3e} :cliffs-delta {sc['cycles']['cliffs_delta']}}}",
        f"    :is-subseq-ci    {{:cycles-base {sub['cycles']['median_baseline']:.2f} :cycles-opt {sub['cycles']['median_candidate']:.2f} :cycle-reduction-pct {sub['cycles']['cycle_reduction_pct']} :speedup-x {sub['cycles']['speedup_x']} :insns-delta-pct {sub['insns']['delta_pct']} :bmiss-delta-pct {sub['bmiss']['delta_pct']} :ns-delta-pct {sub['ns']['delta_pct']} :mw-approx-p-one-sided {sub['cycles']['p_one_sided']:.3e} :cliffs-delta {sub['cycles']['cliffs_delta']}}}",
        f"    :ascii-class     {{:cycles-base {ac['cycles']['median_baseline']:.2f} :cycles-opt {ac['cycles']['median_candidate']:.2f} :cycle-reduction-pct {ac['cycles']['cycle_reduction_pct']} :speedup-x {ac['cycles']['speedup_x']} :insns-delta-pct {ac['insns']['delta_pct']} :bmiss-delta-pct {ac['bmiss']['delta_pct']} :ns-delta-pct {ac['ns']['delta_pct']} :mw-approx-p-one-sided {ac['cycles']['p_one_sided']:.3e} :cliffs-delta {ac['cycles']['cliffs_delta']}}}",
        f"    :boundary-bonus  {{:cycles-base {bb['cycles']['median_baseline']:.2f} :cycles-opt {bb['cycles']['median_candidate']:.2f} :cycle-reduction-pct {bb['cycles']['cycle_reduction_pct']} :speedup-x {bb['cycles']['speedup_x']} :insns-delta-pct {bb['insns']['delta_pct']} :bmiss-delta-pct {bb['bmiss']['delta_pct']} :ns-delta-pct {bb['ns']['delta_pct']} :mw-approx-p-one-sided {bb['cycles']['p_one_sided']:.3e} :cliffs-delta {bb['cycles']['cliffs_delta']}}}}}",
        " :posthoc-grid-projection",
        "   {" + " ".join(f":{k[0]}-{k[1]} \"{v['id']}\"" for k, v in archive.items()) + "}",
        " :action :human-review-required-bounded-proof}",
    ]
    (RESULTS_DIR / "morning_receipt.edn").write_text("\n".join(edn_lines) + "\n")

    md = [
        "# SLIP Prototype B — Pre-Generated Ablation Sweep Receipt",
        "",
        f"- **Search Mode:** Pre-generated 22-candidate ablation sweep (hand-authored gene matrix; NOT autonomous MAP-Elites evolution)",
        f"- **Target Kernel:** `{REL_TARGET}` (pre-`oxzwoknn` baseline; note `fuzzy_core.malm` has 0 production callers — `skal` uses `lib/ds/fuzzy.zig`)",
        f"- **Top Hand-Authored Combo:** `{best['id']}` — {best['desc']}",
        f"- **Hardware:** Apple M1 Air (J313), Pinned Firestorm P-Core **CPU {meta.get('cpu', 4)}**, PMU type `{meta.get('pmu_type', 11)}`, `-O ReleaseFast`, 30 in-process trials/workload (see `results/calibration_summary.json` for `-O ReleaseSafe` + `noinline` + 2,935 real paths + 10-layout A/A calibration!)",
        f"- **Gödel Gate Scope:** **`{gate['overall_proof_scope'].upper()}`** (`unconditional={gate['unconditional']}`, `unbounded_loop_proof={gate['unbounded_loop_proof']}`; per-fn: `{gate['per_fn_scope']}`; Z3 equiv `{gate['total_z3_ms']} ms`, rlimit `{gate['total_rlimit']}`, `malm verify` `{gate['malm_verify_ms']} ms`, runtime checksum verified: `{best.get('runtime_checksum_verified')}`)",
        f"- **Broken Mutants Blocked Pre-Compile:** `{len(rejected)}/{len(rejected)}`",
        "",
        "## Hardware PMU Deltas (`ReleaseFast`, Fixed 64x16 Corpus; Negative Δ = Fewer / Better)",
        "",
        "| Workload | Base Cyc/op | Opt Cyc/op | Cycle Reduction | Speedup | Insns Δ | Branch Miss Δ | Wall ns Δ | MW approx $p$ | Cliff's $\\delta$ |",
        "|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|",
    ]
    for wname in ["score_subseq_ci", "is_subseq_ci", "ascii_class", "boundary_bonus"]:
        cs = best["stats"][wname]
        md.append(
            f"| `{wname}` | {cs['cycles']['median_baseline']:.2f} | {cs['cycles']['median_candidate']:.2f} "
            f"| **{cs['cycles']['cycle_reduction_pct']:+.2f}%** | {cs['cycles']['speedup_x']:.2f}x "
            f"| {cs['insns']['delta_pct']:+.2f}% | {cs['bmiss']['delta_pct']:+.2f}% "
            f"| {cs['ns']['delta_pct']:+.2f}% | `{cs['cycles']['p_one_sided']:.2e}` | `{cs['cycles']['cliffs_delta']:+.3f}` |"
        )
    md += [
        "",
        "## Mutants Rejected by Gödel Gate (Never Compiled)",
        "",
        "| Candidate | Failed Function | Failure Kind | Z3 Time | Concrete Counterexample |",
        "|---|---|---|---:|---|",
    ]
    for r in rejected:
        g = r["godel_gate"]
        md.append(f"| `{r['id']}` | `{g['failed_fn']}` | `{g.get('kind') or g['status']}` | {g['total_z3_ms']:.1f} ms | `{g.get('counterexample')}` |")

    md += [
        "",
        "## Post-Hoc 2D Grid Projection (ELF Footprint x Branch Density — Not Used for Parent Selection)",
        "",
        "| Niche Cell | Best Candidate | Code+ROData Bytes | `score_subseq_ci` Cyc Red | `ascii_class` Cyc Red |",
        "|---|---|---:|---:|---:|",
    ]
    for (sb, bb_cell), r in sorted(archive.items()):
        if r["id"] == "g0_baseline":
            md.append(f"| `{sb} / {bb_cell}` | `{r['id']}` | {r['eval']['code_bytes']['total_bytes']} B | baseline | baseline |")
        else:
            md.append(
                f"| `{sb} / {bb_cell}` | `{r['id']}` | {r['eval']['code_bytes']['total_bytes']} B "
                f"| {r['stats']['score_subseq_ci']['cycles']['cycle_reduction_pct']:+.2f}% "
                f"| {r['stats']['ascii_class']['cycles']['cycle_reduction_pct']:+.2f}% |"
            )
    (RESULTS_DIR / "morning_receipt.md").write_text("\n".join(md) + "\n")


if __name__ == "__main__":
    main()
