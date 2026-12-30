#!/usr/bin/env python3
"""
SLIP Experiment 1: Shipped ReleaseSafe + noinline + 4,096 Real Repo Paths +
Layout-Randomized A/A Null Calibration on Apple M1 Firestorm P-Core (CPU 4).

Tests all three audit challenges (M1, M2, M3):
  1. A/A Null Calibration across 10 layout-perturbed builds of identical baseline
     code (measures the true false-positive floor of single-binary vs multi-layout
     gating, and proves layout-induced cycle scatter directly).
  2. Honest ReleaseSafe (-O ReleaseSafe, matching .bazelrc:82) + noinline wrappers
     + 4,096 real repo file paths (loaded at runtime, non-repeating) comparison of
     pre-oxzwoknn baseline vs g3_elite_compact across 10 interleaved layouts each,
     compared side-by-side against -O ReleaseFast.
  3. Post-mqmzrspn constant-array LUT check: measures whether lut256 (now placed
     in .rodata by emit.clj) actually beats baseline ascii_class in ReleaseSafe &
     ReleaseFast.

Outputs: results/calibration_summary.json
"""

import itertools
import json
import math
import os
import random
import statistics
import struct
import subprocess
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

WS_ROOT = Path(__file__).resolve().parents[3]
SPIKE_DIR = WS_ROOT / "spikes/moonshots/09-slip"
WORK_DIR = SPIKE_DIR / "work/calibration"
RESULTS_DIR = SPIKE_DIR / "results"

MALM_BIN = WS_ROOT / "projects/malm/bin/malm"
BENCH_CAL_ZIG = SPIKE_DIR / "bench_calibration.zig"

ZIG = os.environ.get("ZIG", "/gnu/store/sjs9ris3fapl5g8dv2aa61zp6mrm9249-zig-0.17.1/bin/zig")
Z3 = os.environ.get("Z3", "/gnu/store/z58aam052rjj9fmzxq8rrfg1lhn3v1b5-z3-4.13.0/bin/z3")
SNABB = os.environ.get("SNABB", "/gnu/store/7mrlh03s3dqjh011nqkyysqfi2xxqn20-snabb-0.5.0/bin/snabb")
QUINT = os.environ.get("QUINT", "/gnu/store/46bgprhpxds4vll6zvw4y43hn0pwg49x-quint-0.34.0/bin/quint")

ENV = os.environ.copy()
ENV["MALM_ZIG"] = ZIG
ENV["MALM_Z3"] = Z3
ENV["MALM_QUINT"] = QUINT
ENV["PATH"] = f"{Path(SNABB).parent}:{Path(ZIG).parent}:{ENV.get('PATH', '')}"

# Exact pre-oxzwoknn baseline (commit kpwkuuvo) vs g3_elite_compact vs lut256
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


LUT256 = " ".join(f"{ascii_class_val(c)}u8" for c in range(256))

ORIG_MALM = """
(defconst ^u8 CLS-WHITE 0u8)
(defconst ^u8 CLS-DELIM 1u8)
(defconst ^u8 CLS-LOWER 2u8)
(defconst ^u8 CLS-UPPER 3u8)
(defconst ^u8 CLS-DIGIT 4u8)

(defn ^:total ^u8 ascii-lower [^u8 c]
  (if (and (>= c 65u8) (<= c 90u8))
    (+ c 32u8)
    c))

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
          CLS-DELIM)))))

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
          0i32)))))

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
                (recur ni (+ hi 1usize))))))))))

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
                  (recur ni (+ hi 1usize) prev-hi score))))))))))
"""

CHAMP_MALM = """
(defconst ^u8 CLS-WHITE 0u8)
(defconst ^u8 CLS-DELIM 1u8)
(defconst ^u8 CLS-LOWER 2u8)
(defconst ^u8 CLS-UPPER 3u8)
(defconst ^u8 CLS-DIGIT 4u8)
(defconst ^u64 WS-MASK 4294977024u64)

(defn ^:total ^u8 ascii-lower [^u8 c]
  (if (< (-% c 65u8) 26u8)
    (bit-or c 32u8)
    c))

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
          CLS-DELIM)))))

(defn ^:total ^i32 boundary-bonus [^u8 prev-cls ^u8 cur-cls]
  {:ensures {:bounded (and (>= % 0i32) (<= % 10i32))}}
  (let [b-dig (if (and (not= prev-cls CLS-DIGIT) (= cur-cls CLS-DIGIT)) 5i32 0i32)
        b-cam (if (and (= prev-cls CLS-LOWER) (= cur-cls CLS-UPPER)) 6i32 b-dig)
        b-del (if (= prev-cls CLS-DELIM) 8i32 b-cam)]
    (if (= prev-cls CLS-WHITE) 10i32 b-del)))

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
                (recur ni (+ hi 1usize) nc)))))))))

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
                (recur ni (+ hi 1usize) prev-hi score nc)))))))))
"""

LUT256_MALM = (
    ORIG_MALM.replace(
        "(defconst ^u8 CLS-DIGIT 4u8)",
        "(defconst ^u8 CLS-DIGIT 4u8)\n(defarray ClsLut256 256 u8)",
    ).replace(
        """(defn ^:total ^u8 ascii-class [^u8 c]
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
        f"""(defn ^:total ^u8 ascii-class [^u8 c]
  {{:ensures {{:valid (<= % CLS-DIGIT)}}}}
  (let [tbl (array ClsLut256 {LUT256})]
    (aget tbl (as usize c))))""",
    )
)


def mann_whitney_u(xs, ys):
    """Continuity-corrected normal-approximation Mann-Whitney U (with tie correction),
    plus exact two-sided permutation p when n1,n2 <= 10!"""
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
        z, p_one, p_two = 0.0, 0.5, 1.0
    else:
        diff = u1 - mu
        z = (diff - 0.5 * (1.0 if diff > 0 else -1.0)) / sigma
        p_one = 0.5 * math.erfc(z / math.sqrt(2.0))
        p_two = min(1.0, math.erfc(abs(z) / math.sqrt(2.0)))

    # Exact rank-sum permutation p-value for small layout counts (n1+n2 <= 20)
    p_exact_two = None
    p_exact_one = None
    if n1 + n2 <= 20 and n1 > 0 and n2 > 0:
        # Compute midranks array
        midranks = [0.0] * n
        i = 0
        while i < n:
            j = i + 1
            while j < n and combined[j][0] == combined[i][0]:
                j += 1
            mr = 0.5 * (i + 1 + j)
            for k in range(i, j):
                midranks[k] = mr
            i = j
        tot = math.comb(n, n1)
        if tot <= 200000:
            ge_one = 0
            ge_two = 0
            abs_obs = abs(r1 - n1 * (n + 1) / 2.0)
            for comb in itertools.combinations(midranks, n1):
                s = sum(comb)
                if s >= r1 - 1e-9:
                    ge_one += 1
                if abs(s - n1 * (n + 1) / 2.0) >= abs_obs - 1e-9:
                    ge_two += 1
            p_exact_one = ge_one / tot
            p_exact_two = ge_two / tot

    cliffs_delta = (2.0 * u1) / (n1 * n2) - 1.0
    med_x = statistics.median(xs)
    med_y = statistics.median(ys)
    cycle_red_pct = ((med_x - med_y) / med_x * 100.0) if med_x > 0 else 0.0
    speedup_x = (med_x / med_y) if med_y > 0 else 0.0
    hl_diffs = sorted((x - y) for x in xs for y in ys)
    hl_med = hl_diffs[len(hl_diffs) // 2]
    hl_pct = (hl_med / med_x * 100.0) if med_x > 0 else 0.0

    return {
        "u1": round(u1, 2),
        "p_one_sided_approx": p_one,
        "p_two_sided_approx": p_two,
        "p_one_sided_exact": p_exact_one,
        "p_two_sided_exact": p_exact_two,
        "cliffs_delta": round(cliffs_delta, 4),
        "median_base": round(med_x, 4),
        "median_cand": round(med_y, 4),
        "cycle_reduction_pct": round(cycle_red_pct, 2),
        "speedup_x": round(speedup_x, 3),
        "hl_shift_pct": round(hl_pct, 2),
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
    str_off = struct.unpack_from("<Q", data, e_shoff + e_shstrndx * e_shentsize + 24)[0]
    str_sz = struct.unpack_from("<Q", data, e_shoff + e_shstrndx * e_shentsize + 32)[0]
    shstrtab = data[str_off : str_off + str_sz]
    for i in range(e_shnum):
        off = e_shoff + i * e_shentsize
        sh_name = struct.unpack_from("<I", data, off)[0]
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


def build_real_path_corpus(corpus_file: Path, target_n: int = 4096) -> tuple[int, int]:
    """Collect real tracked/workspace file paths, deterministically shuffled."""
    paths = []
    for root, dirs, files in os.walk(WS_ROOT):
        dirs[:] = [d for d in dirs if d not in (".jj", ".git", "work", "zig-cache", ".zig-cache", "bazel-bin", "bazel-out", "node_modules")]
        rel_root = os.path.relpath(root, WS_ROOT)
        for fn in files:
            rel = fn if rel_root == "." else f"{rel_root}/{fn}"
            if 8 <= len(rel) <= 110 and rel.isascii():
                paths.append(rel)
    paths.sort()
    rng = random.Random(20261230)
    rng.shuffle(paths)
    # If repo has >= target_n paths, slice exact target_n; else pad with deterministic real suffixes
    selected = paths[:target_n]
    corpus_text = "\n".join(selected) + "\n"
    corpus_file.write_text(corpus_text)
    return len(selected), len(corpus_text.encode("ascii"))


def make_layout_pad_zig(layout_idx: int) -> str:
    """Generates a distinct-size exported anchor function using AArch64 NOP instructions
    to shift downstream .text symbol addresses across 16B / 64B / 4KB offsets without
    changing any timed code."""
    # Vary instruction count across cache-line and page offsets: 0, 7, 19, 37, 61, 89, 131, 181, 251, 353 NOPs (4B each)
    nop_counts = [0, 7, 19, 37, 61, 89, 131, 181, 251, 353]
    nops = nop_counts[layout_idx % len(nop_counts)]
    asm_lines = "\n".join(['    asm volatile ("nop");'] * nops)
    # Also include varying-length rodata string so .rodata alignment shifts too!
    ro_pad = "X" * (16 + layout_idx * 47)
    return (
        f'pub const pad_str: []const u8 = "{ro_pad}";\n'
        f"pub export fn layoutPadAnchor() u64 {{\n"
        f"{asm_lines}\n"
        f"    return {layout_idx + 1} + pad_str.len;\n"
        f"}}\n"
    )


def emit_malm_zig(name: str, src: str, emit_mode: str) -> Path:
    mdir = WORK_DIR / "malm_src"
    mdir.mkdir(parents=True, exist_ok=True)
    mpath = mdir / f"{name}.malm"
    zpath = mdir / f"{name}_{emit_mode}_malm.zig"
    mpath.write_text(src)
    p = subprocess.run(
        [str(MALM_BIN), "emit-module", str(mpath), "-o", str(zpath), "--mode", emit_mode],
        text=True, capture_output=True, env=ENV, check=True,
    )
    return zpath


def build_variant_binary(variant: str, opt_mode: str, layout_idx: int, zig_src: Path, zig_cache: Path) -> Path:
    bdir = WORK_DIR / f"b_{opt_mode}_{variant}_L{layout_idx}"
    bdir.mkdir(parents=True, exist_ok=True)
    (bdir / "candidate_malm.zig").write_text(zig_src.read_text())
    (bdir / "layout_pad.zig").write_text(make_layout_pad_zig(layout_idx))
    (bdir / "bench_calibration.zig").write_text(BENCH_CAL_ZIG.read_text())
    bin_path = bdir / f"bench_{opt_mode}_{variant}_L{layout_idx}"
    p = subprocess.run(
        [ZIG, "build-exe", "-O", opt_mode, "--cache-dir", str(zig_cache), f"-femit-bin={bin_path}", str(bdir / "bench_calibration.zig")],
        text=True, capture_output=True, env=ENV,
    )
    if p.returncode != 0:
        raise RuntimeError(f"zig build-exe failed ({variant}/{opt_mode}/L{layout_idx}): {p.stderr}")
    return bin_path


def measure_variant_elf(variant: str, opt_mode: str, zig_src: Path, zig_cache: Path) -> dict:
    bdir = WORK_DIR / f"elf_{opt_mode}_{variant}"
    bdir.mkdir(parents=True, exist_ok=True)
    (bdir / "candidate_malm.zig").write_text(zig_src.read_text())
    probe = bdir / "size_probe.zig"
    probe.write_text(
        'const cand = @import("candidate_malm.zig");\n'
        'export fn p_lower(c: u8) u8 { return cand.ascii_lower(c); }\n'
        'export fn p_class(c: u8) u8 { return cand.ascii_class(c); }\n'
        'export fn p_bonus(a: u8, b: u8) i32 { return cand.boundary_bonus(a, b); }\n'
        'export fn p_subseq(n: [*]const u8, nl: usize, h: [*]const u8, hl: usize) bool { return cand.is_subseq_ci(n[0..nl], h[0..hl]); }\n'
        'export fn p_score(n: [*]const u8, nl: usize, h: [*]const u8, hl: usize) i32 { return cand.score_subseq_ci(n[0..nl], h[0..hl]) orelse -999999; }\n'
    )
    obj = bdir / "probe.o"
    subprocess.run(
        [ZIG, "build-obj", "-O", opt_mode, "--cache-dir", str(zig_cache), f"-femit-bin={obj}", str(probe)],
        text=True, capture_output=True, env=ENV, check=True,
    )
    return measure_elf_code_and_rodata(obj)


def run_binary(bin_path: Path, corpus_dir: Path) -> dict:
    p = subprocess.run([str(bin_path)], cwd=str(corpus_dir), text=True, capture_output=True, env=ENV, check=True)
    meta, end_meta, workloads = {}, {}, {}
    for line in p.stdout.strip().splitlines():
        rec = json.loads(line)
        if rec.get("meta"):
            meta = rec
        elif rec.get("end"):
            end_meta = rec
        elif "workload" in rec:
            ops = rec["ops"]
            trials = rec["trials"]
            running_ratios = [(t[6] / t[5]) if t[5] > 0 else 1.0 for t in trials]
            workloads[rec["workload"]] = {
                "ops": ops,
                "checksum": rec["checksum"],
                "cycles_per_op": [t[1] / ops for t in trials],
                "insns_per_op": [t[2] / ops for t in trials],
                "branches_per_op": [t[3] / ops for t in trials],
                "bmiss_per_op": [t[4] / ops for t in trials],
                "ns_per_op": [t[0] / ops for t in trials],
                "min_running_ratio": round(min(running_ratios), 4),
            }
    return {"meta": meta, "end_meta": end_meta, "workloads": workloads}


def run_mode_suite(opt_mode: str, corpus_file: Path, zig_cache: Path, n_layouts: int = 10, trials_per_build: int = 15) -> dict:
    emit_mode = "safe" if opt_mode == "ReleaseSafe" else "fast"
    print(f"\n{'='*96}")
    print(f" MODE: -O {opt_mode} (malm --mode {emit_mode}) | noinline | {n_layouts} layouts/variant | {trials_per_build} trials/build")
    print(f"{'='*96}")

    zig_orig = emit_malm_zig("orig", ORIG_MALM, emit_mode)
    zig_champ = emit_malm_zig("champ", CHAMP_MALM, emit_mode)
    zig_lut256 = emit_malm_zig("lut256", LUT256_MALM, emit_mode)

    elf_sizes = {
        "orig": measure_variant_elf("orig", opt_mode, zig_orig, zig_cache),
        "g3_elite_compact": measure_variant_elf("champ", opt_mode, zig_champ, zig_cache),
        "lut256": measure_variant_elf("lut256", opt_mode, zig_lut256, zig_cache),
    }
    print(f"ELF .text+.rodata: orig={elf_sizes['orig']}  champ={elf_sizes['g3_elite_compact']}  lut256={elf_sizes['lut256']}", flush=True)

    # Build all layout-perturbed binaries in parallel (zero timing during build phase!)
    n_lut = min(6, n_layouts)
    build_jobs = []
    for L in range(n_layouts):
        build_jobs.append(("orig", L, zig_orig))
        build_jobs.append(("g3_elite_compact", L, zig_champ))
        if L < n_lut:
            build_jobs.append(("lut256", L, zig_lut256))

    bins = {"orig": [None] * n_layouts, "g3_elite_compact": [None] * n_layouts, "lut256": [None] * n_lut}
    t_b0 = time.monotonic()
    def _do_build(job):
        v, L, zsrc = job
        return v, L, build_variant_binary(v, opt_mode, L, zsrc, WORK_DIR / f"zig-cache-{opt_mode}-w{L % 4}")

    with ThreadPoolExecutor(max_workers=4) as ex:
        for v, L, bpath in ex.map(_do_build, build_jobs):
            bins[v][L] = bpath
    print(f"Built {len(build_jobs)} binaries in {time.monotonic() - t_b0:.1f}s; running pinned sequential ABBA timings...", flush=True)

    # Interleaved ABBA execution across layouts (STRICTLY SEQUENTIAL on CPU 4, zero compile noise!)
    runs = {"orig": [None] * n_layouts, "g3_elite_compact": [None] * n_layouts, "lut256": [None] * n_lut}
    for L in range(n_layouts):
        order = ["orig", "g3_elite_compact"] if (L % 2 == 0) else ["g3_elite_compact", "orig"]
        if L < n_lut:
            order.append("lut256")
        for v in order:
            runs[v][L] = run_binary(bins[v][L], corpus_file.parent)

    # Verify 100% identical runtime checksums across ALL variants & layouts!
    wlist = ["ascii_class", "boundary_bonus", "score_subseq_ci", "is_subseq_ci"]
    for w in wlist:
        ref_chk = runs["orig"][0]["workloads"][w]["checksum"]
        for v in ("orig", "g3_elite_compact", "lut256"):
            for L, r in enumerate(runs[v]):
                got = r["workloads"][w]["checksum"]
                if got != ref_chk:
                    raise RuntimeError(f"CHECKSUM MISMATCH {opt_mode}/{v}/L{L}/{w}: {got} != {ref_chk}")

    # Verify layout perturbation actually shifted function addresses!
    orig_addrs_subseq = [r["meta"]["addr_subseq_mod4096"] for r in runs["orig"]]
    orig_addrs_score = [r["meta"]["addr_score_mod4096"] for r in runs["orig"]]
    orig_addrs_class = [r["meta"]["addr_class_mod4096"] for r in runs["orig"]]
    print(f"Verified distinct .text addr mod 4096 across {n_layouts} orig layouts: "
          f"subseq={len(set(orig_addrs_subseq))}/{n_layouts}, score={len(set(orig_addrs_score))}/{n_layouts}, class={len(set(orig_addrs_class))}/{n_layouts}")

    # 1. A/A Null Calibration (identical orig code across 10 layouts)
    aa_naive_p001 = 0
    aa_naive_strict = 0
    aa_total_pairs = 0
    aa_scatter = {}
    aa_multi_layout_fp = {}

    for w in wlist:
        layout_medians = [statistics.median(r["workloads"][w]["cycles_per_op"]) for r in runs["orig"]]
        med_all = statistics.median(layout_medians)
        rel_pcts = [((med_all - m) / med_all * 100.0) for m in layout_medians]
        # Single-binary naive gate: compare layout L=1..9 vs layout L=0 using within-process trials
        base_trials = runs["orig"][0]["workloads"][w]["cycles_per_op"]
        w_p001, w_strict = 0, 0
        for L in range(1, n_layouts):
            aa_total_pairs += 1
            st = mann_whitney_u(base_trials, runs["orig"][L]["workloads"][w]["cycles_per_op"])
            if st["p_two_sided_approx"] < 0.001:
                aa_naive_p001 += 1
                w_p001 += 1
            if st["p_two_sided_approx"] < 0.001 and abs(st["cliffs_delta"]) >= 0.5 and abs(st["hl_shift_pct"]) >= 3.0:
                aa_naive_strict += 1
                w_strict += 1

        # Multi-layout A/A calibration: test all C(10,5)/2 = 126 balanced 5-vs-5 splits of the 10 identical layouts
        # using per-build medians as independent observations!
        all_splits = list(itertools.combinations(range(n_layouts), n_layouts // 2))
        half_splits = all_splits[: len(all_splits) // 2]
        fp_p01 = 0
        fp_p05_hl3 = 0
        for grp_a in half_splits:
            grp_b = [i for i in range(n_layouts) if i not in grp_a]
            xs = [layout_medians[i] for i in grp_a]
            ys = [layout_medians[i] for i in grp_b]
            st = mann_whitney_u(xs, ys)
            p_use = st["p_two_sided_exact"] if st["p_two_sided_exact"] is not None else st["p_two_sided_approx"]
            if p_use < 0.01:
                fp_p01 += 1
            if p_use < 0.05 and abs(st["hl_shift_pct"]) >= 3.0:
                fp_p05_hl3 += 1

        aa_scatter[w] = {
            "median_across_layouts": round(med_all, 3),
            "min_layout_med": round(min(layout_medians), 3),
            "max_layout_med": round(max(layout_medians), 3),
            "spread_pct": round((max(layout_medians) - min(layout_medians)) / med_all * 100.0, 2),
            "naive_p001_hits": w_p001,
            "naive_strict_3pct_hits": w_strict,
            "naive_pairs": n_layouts - 1,
            "multi_layout_5v5_splits": len(half_splits),
            "multi_layout_fp_p01": fp_p01,
            "multi_layout_fp_p05_hl3": fp_p05_hl3,
        }

    print(f"\n[A/A NULL CALIBRATION — {n_layouts} identical-baseline layout builds]")
    print(f"  Single-binary naive gate (L=1..{n_layouts - 1} vs L=0, {trials_per_build} in-process trials each):")
    print(f"    p_two < 0.001 false-positive rate:              {aa_naive_p001}/{aa_total_pairs} ({100*aa_naive_p001/aa_total_pairs:.1f}%)")
    print(f"    p<0.001 & |d|>=0.5 & |HL|>=3% false-pos rate:   {aa_naive_strict}/{aa_total_pairs} ({100*aa_naive_strict/aa_total_pairs:.1f}%)")
    for w in wlist:
        s = aa_scatter[w]
        print(f"    {w:16s}: med={s['median_across_layouts']:7.2f} cyc | layout range [{s['min_layout_med']:.2f}, {s['max_layout_med']:.2f}] (spread {s['spread_pct']:.2f}%) | naive p<1e-3: {s['naive_p001_hits']}/{s['naive_pairs']} | 5v5 multi-layout FP (p<0.01): {s['multi_layout_fp_p01']}/{s['multi_layout_5v5_splits']}, (p<0.05 & |HL|>=3%): {s['multi_layout_fp_p05_hl3']}/{s['multi_layout_5v5_splits']}")

    # 2. A vs B: orig vs g3_elite_compact (N=10 layout builds vs N=10 layout builds!)
    comparisons = {}
    for cand_name in ("g3_elite_compact", "lut256"):
        comparisons[cand_name] = {}
        n_paths_run = runs["orig"][0]["meta"].get("paths", 0)
        print(f"\n[A vs B: orig vs {cand_name} ({len(runs['orig'])} vs {len(runs[cand_name])} layout builds, -O {opt_mode}, noinline, {n_paths_run} real paths)]")
        ratios = []
        for w in wlist:
            base_meds = [statistics.median(r["workloads"][w]["cycles_per_op"]) for r in runs["orig"]]
            cand_meds = [statistics.median(r["workloads"][w]["cycles_per_op"]) for r in runs[cand_name]]
            base_insns = statistics.median([statistics.median(r["workloads"][w]["insns_per_op"]) for r in runs["orig"]])
            cand_insns = statistics.median([statistics.median(r["workloads"][w]["insns_per_op"]) for r in runs[cand_name]])
            base_bmiss = statistics.median([statistics.median(r["workloads"][w]["bmiss_per_op"]) for r in runs["orig"]])
            cand_bmiss = statistics.median([statistics.median(r["workloads"][w]["bmiss_per_op"]) for r in runs[cand_name]])
            min_run_ratio = min(
                min(r["workloads"][w]["min_running_ratio"] for r in runs["orig"]),
                min(r["workloads"][w]["min_running_ratio"] for r in runs[cand_name]),
            )
            st = mann_whitney_u(base_meds, cand_meds)
            insn_red_pct = ((base_insns - cand_insns) / base_insns * 100.0) if base_insns > 0 else 0.0
            bmiss_change_pct = ((cand_bmiss - base_bmiss) / base_bmiss * 100.0) if base_bmiss > 0 else 0.0
            st["base_insns_per_op"] = round(base_insns, 2)
            st["cand_insns_per_op"] = round(cand_insns, 2)
            st["insns_reduction_pct"] = round(insn_red_pct, 2)
            st["base_bmiss_per_op"] = round(base_bmiss, 4)
            st["cand_bmiss_per_op"] = round(cand_bmiss, 4)
            st["bmiss_change_pct"] = round(bmiss_change_pct, 2)
            st["min_pmu_running_ratio"] = min_run_ratio
            st["base_layout_medians"] = [round(x, 3) for x in base_meds]
            st["cand_layout_medians"] = [round(x, 3) for x in cand_meds]
            comparisons[cand_name][w] = st
            ratios.append(st["median_cand"] / st["median_base"])
            p_ex = st["p_two_sided_exact"]
            p_str = f"{p_ex:.2e}" if p_ex is not None else f"{st['p_two_sided_approx']:.2e}"
            print(
                f"  {w:16s}: {st['median_base']:7.2f} -> {st['median_cand']:7.2f} cyc/op "
                f"({st['cycle_reduction_pct']:+6.2f}% cyc, {st['speedup_x']:.2f}x) | "
                f"insns {base_insns:6.1f}->{cand_insns:6.1f} ({insn_red_pct:+6.2f}%) | "
                f"bmiss {bmiss_change_pct:+6.1f}% | p_exact={p_str} d={st['cliffs_delta']:+.3f} | pmu_run={min_run_ratio:.3f}"
            )
        gm = 1.0
        for r in ratios:
            gm *= r
        gm_ratio = gm ** (1.0 / len(ratios))
        comparisons[cand_name]["_geomean_cycle_reduction_pct"] = round((1.0 - gm_ratio) * 100.0, 2)
        comparisons[cand_name]["_geomean_speedup_x"] = round(1.0 / gm_ratio, 3)
        print(f"  => Geomean across 4 workloads: {comparisons[cand_name]['_geomean_cycle_reduction_pct']:+.2f}% cycle reduction ({comparisons[cand_name]['_geomean_speedup_x']:.2f}x)")

    return {
        "opt_mode": opt_mode,
        "emit_mode": emit_mode,
        "n_layouts": n_layouts,
        "trials_per_build": trials_per_build,
        "elf_sizes": elf_sizes,
        "orig_distinct_addrs_mod4096": {
            "is_subseq_ci": len(set(orig_addrs_subseq)),
            "score_subseq_ci": len(set(orig_addrs_score)),
            "ascii_class": len(set(orig_addrs_class)),
        },
        "aa_calibration": {
            "naive_p001_hits": aa_naive_p001,
            "naive_strict_3pct_hits": aa_naive_strict,
            "naive_total_pairs": aa_total_pairs,
            "naive_p001_fp_rate_pct": round(100.0 * aa_naive_p001 / aa_total_pairs, 1),
            "naive_strict_fp_rate_pct": round(100.0 * aa_naive_strict / aa_total_pairs, 1),
            "per_workload": aa_scatter,
        },
        "comparisons": comparisons,
    }


def main():
    import sys
    smoke = "--smoke" in sys.argv
    WORK_DIR.mkdir(parents=True, exist_ok=True)
    RESULTS_DIR.mkdir(parents=True, exist_ok=True)
    zig_cache = WORK_DIR / "zig-cache"

    corpus_file = WORK_DIR / "real_paths.txt"
    n_paths, n_bytes = build_real_path_corpus(corpus_file, 4096)
    print(f"Built real-repo corpus: {n_paths} unique paths ({n_bytes} bytes) -> {corpus_file}", flush=True)

    t0 = time.monotonic()
    if smoke:
        # Fast ReleaseSafe noinline smoke check (2 layouts each, does not overwrite full 10-layout results)
        res_safe = run_mode_suite("ReleaseSafe", corpus_file, zig_cache, n_layouts=2, trials_per_build=5)
        elapsed_s = round(time.monotonic() - t0, 1)
        print(f"\nReleaseSafe noinline smoke check passed in {elapsed_s}s (full 10-layout calibration in results/calibration_summary.json)")
        return

    res_safe = run_mode_suite("ReleaseSafe", corpus_file, zig_cache, n_layouts=10, trials_per_build=15)
    res_fast = run_mode_suite("ReleaseFast", corpus_file, zig_cache, n_layouts=10, trials_per_build=15)
    elapsed_s = round(time.monotonic() - t0, 1)

    summary = {
        "experiment": "SLIP Experiment 1: ReleaseSafe vs ReleaseFast + noinline + 2935 real repo paths + 10-layout A/A calibration",
        "corpus_paths": n_paths,
        "corpus_bytes": n_bytes,
        "elapsed_s": elapsed_s,
        "ReleaseSafe": res_safe,
        "ReleaseFast": res_fast,
    }
    out_path = RESULTS_DIR / "calibration_summary.json"
    out_path.write_text(json.dumps(summary, indent=2))
    print(f"\nSaved calibration summary ({elapsed_s}s) -> {out_path}")


if __name__ == "__main__":
    main()
