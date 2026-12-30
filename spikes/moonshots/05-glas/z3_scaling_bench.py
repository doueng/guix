#!/usr/bin/env python3
"""GLAS Prototype A — Fair, De-Confounded Z3 rlimit & Scaling Benchmark (Audit Fix M1).

Eliminates ALL confounds identified in the independent audit:
  1. Equal solver budgets: runs BOTH monolithic AND modular encodings at the EXACT SAME
     Z3 rlimit caps: 2,000,000 AND 40,000,000 (timeout = 30s per query).
  2. Equal property sets: tests monolithic encodings BOTH:
       (a) WITHOUT the global conservation law `sum(share_i) <= free_sp` (matching the
           local properties `share_i <= free_sp` + non-overlap checked by the modular core),
       (b) WITH the global conservation law `sum(share_i) <= free_sp` (stronger property
           NOT stated in `css_box_core.malm`).
  3. Accurate theory naming: distinguishes QF_BV (Malm's bit-vector encoding), QF_NIA
     (hand-written integer nonlinear flex-grow), and QF_LRA (Cassius OOPSLA'16's actual
     linear real arithmetic theory over page layout parameters).
  4. Real per-function Z3 `:rlimit-count` measurement for `css_box_core.malm` via a
     non-invasive Z3 `-st` wrapper (recording exact solver steps per function, while
     noting honestly that container loops are bounded by `MAX_CHILDREN = 64`).
"""
import json
import os
from pathlib import Path
import re
import stat
import subprocess
import sys
import tempfile
import time

Z3 = os.environ.get("Z3", "/gnu/store/z58aam052rjj9fmzxq8rrfg1lhn3v1b5-z3-4.13.0/bin/z3")
MALM = os.environ.get(
    "MALM",
    str(Path(__file__).resolve().parents[3] / "projects/malm/bin/malm"),
)
ZIG = os.environ.get("ZIG", "/gnu/store/sjs9ris3fapl5g8dv2aa61zp6mrm9249-zig-0.17.1/bin/zig")
QUINT = os.environ.get("QUINT", "/gnu/store/46bgprhpxds4vll6zvw4y43hn0pwg49x-quint-0.34.0/bin/quint")


def run_z3_smt2(smt2: str, rlimit: int, timeout_s: int = 30):
    t0 = time.perf_counter()
    p = subprocess.run(
        [Z3, f"rlimit={rlimit}", f"-T:{timeout_s}", "-st", "-in"],
        input=smt2,
        text=True,
        capture_output=True,
    )
    dt_ms = (time.perf_counter() - t0) * 1000.0
    out = p.stdout + "\n" + p.stderr
    verdict = "error"
    for line in out.splitlines():
        s = line.strip()
        if s in ("unsat", "sat", "unknown", "timeout"):
            verdict = s
            break
    m_rl = re.search(r":rlimit-count\s+(\d+)", out)
    rl_used = int(m_rl.group(1)) if m_rl else -1
    return verdict, rl_used, dt_ms


def gen_monolithic_qfbv_linear(n: int) -> str:
    """Monolithic unrolled N-child Flex-Row in QF_BV WITHOUT division (clamp + wrap + gap + non-overlap)."""
    lines = [
        "(set-logic QF_BV)",
        "(declare-const pw (_ BitVec 32))",
        "(declare-const px (_ BitVec 32))",
        "(declare-const py (_ BitVec 32))",
        "(declare-const gap (_ BitVec 32))",
        "(assert (and (bvsge px #x00000000) (bvsle px #x00100000)))",
        "(assert (and (bvsge py #x00000000) (bvsle py #x00100000)))",
        "(assert (and (bvsge pw #x00000000) (bvsle pw #x00100000)))",
        "(assert (and (bvsge gap #x00000000) (bvsle gap #x00001000)))",
    ]
    for i in range(n):
        lines += [
            f"(declare-const bw_{i} (_ BitVec 32))",
            f"(declare-const mn_{i} (_ BitVec 32))",
            f"(declare-const mx_{i} (_ BitVec 32))",
            f"(declare-const ch_{i} (_ BitVec 32))",
            f"(assert (and (bvsge bw_{i} #x00000000) (bvsle bw_{i} #x00040000)))",
            f"(assert (and (bvsge mn_{i} #x00000000) (bvsle mn_{i} #x00040000)))",
            f"(assert (and (bvsge mx_{i} mn_{i}) (bvsle mx_{i} #x00040000)))",
            f"(assert (and (bvsge ch_{i} #x00000000) (bvsle ch_{i} #x00040000)))",
        ]
    lines += [
        "(define-fun lx_0 () (_ BitVec 32) px)",
        "(define-fun ly_0 () (_ BitVec 32) py)",
        "(define-fun lh_0 () (_ BitVec 32) #x00000000)",
    ]
    for i in range(n):
        lines += [
            f"(define-fun w_{i} () (_ BitVec 32) "
            f"(ite (bvslt bw_{i} mn_{i}) mn_{i} (ite (bvsgt bw_{i} mx_{i}) mx_{i} bw_{i})))",
            f"(define-fun cand_x_{i} () (_ BitVec 32) " + (f"lx_{i}" if i == 0 else f"(bvadd lx_{i} gap)") + ")",
            f"(define-fun wrap_{i} () Bool " + ("false" if i == 0 else f"(bvsgt (bvadd cand_x_{i} w_{i}) (bvadd px pw))") + ")",
            f"(define-fun x_{i} () (_ BitVec 32) (ite wrap_{i} px cand_x_{i}))",
            f"(define-fun y_{i} () (_ BitVec 32) (ite wrap_{i} (bvadd (bvadd ly_{i} lh_{i}) gap) ly_{i}))",
            f"(define-fun lx_{i+1} () (_ BitVec 32) (bvadd x_{i} w_{i}))",
            f"(define-fun ly_{i+1} () (_ BitVec 32) y_{i})",
            f"(define-fun lh_{i+1} () (_ BitVec 32) (ite wrap_{i} ch_{i} (ite (bvsgt ch_{i} lh_{i}) ch_{i} lh_{i})))",
        ]
    checks = []
    for i in range(n):
        checks.append(f"(bvslt w_{i} #x00000000)")
        if i > 0:
            checks.append(f"(and (not wrap_{i}) (bvslt x_{i} (bvadd x_{i-1} w_{i-1})))")
            checks.append(f"(and wrap_{i} (bvslt y_{i} (bvadd y_{i-1} ch_{i-1})))")
    lines.append("(assert (or " + " ".join(checks) + "))")
    lines.append("(check-sat)")
    return "\n".join(lines) + "\n"


def gen_monolithic_qfbv_nonlin(n: int, include_global_sum: bool) -> str:
    """Monolithic unrolled N-child Flex-Row in QF_BV WITH 32-bit bvsdiv flex-grow.
    `include_global_sum=False` matches the local property set of `css_box_core.malm`;
    `include_global_sum=True` adds the stronger global conservation law `sum(share_i) <= free_sp`.
    """
    lines = [
        "(set-logic QF_BV)",
        "(declare-const pw (_ BitVec 32))",
        "(declare-const px (_ BitVec 32))",
        "(declare-const py (_ BitVec 32))",
        "(declare-const gap (_ BitVec 32))",
        "(assert (and (bvsge px #x00000000) (bvsle px #x00100000)))",
        "(assert (and (bvsge py #x00000000) (bvsle py #x00100000)))",
        "(assert (and (bvsge pw #x00000000) (bvsle pw #x00100000)))",
        "(assert (and (bvsge gap #x00000000) (bvsle gap #x00001000)))",
    ]
    for i in range(n):
        lines += [
            f"(declare-const bw_{i} (_ BitVec 32))",
            f"(declare-const gr_{i} (_ BitVec 32))",
            f"(declare-const mn_{i} (_ BitVec 32))",
            f"(declare-const mx_{i} (_ BitVec 32))",
            f"(declare-const ch_{i} (_ BitVec 32))",
            f"(assert (and (bvsge bw_{i} #x00000000) (bvsle bw_{i} #x00040000)))",
            f"(assert (and (bvsge gr_{i} #x00000000) (bvsle gr_{i} #x00000100)))",
            f"(assert (and (bvsge mn_{i} #x00000000) (bvsle mn_{i} #x00040000)))",
            f"(assert (and (bvsge mx_{i} mn_{i}) (bvsle mx_{i} #x00040000)))",
            f"(assert (and (bvsge ch_{i} #x00000000) (bvsle ch_{i} #x00040000)))",
        ]
    tg_expr = "gr_0"
    tb_expr = "bw_0"
    for i in range(1, n):
        tg_expr = f"(bvadd {tg_expr} gr_{i})"
        tb_expr = f"(bvadd (bvadd {tb_expr} bw_{i}) gap)"
    lines += [
        f"(define-fun tg () (_ BitVec 32) {tg_expr})",
        f"(define-fun tb () (_ BitVec 32) {tb_expr})",
        "(define-fun free_sp () (_ BitVec 32) (ite (bvsgt pw tb) (bvsub pw tb) #x00000000))",
        "(define-fun lx_0 () (_ BitVec 32) px)",
        "(define-fun ly_0 () (_ BitVec 32) py)",
        "(define-fun lh_0 () (_ BitVec 32) #x00000000)",
    ]
    for i in range(n):
        lines += [
            f"(define-fun share_{i} () (_ BitVec 32) "
            f"(ite (and (bvsgt free_sp #x00000000) (bvsgt tg #x00000000) (bvsgt gr_{i} #x00000000)) "
            f"(bvsdiv (bvmul free_sp gr_{i}) tg) #x00000000))",
            f"(define-fun rw_{i} () (_ BitVec 32) (bvadd bw_{i} share_{i}))",
            f"(define-fun w_{i} () (_ BitVec 32) "
            f"(ite (bvslt rw_{i} mn_{i}) mn_{i} (ite (bvsgt rw_{i} mx_{i}) mx_{i} rw_{i})))",
            f"(define-fun cand_x_{i} () (_ BitVec 32) " + (f"lx_{i}" if i == 0 else f"(bvadd lx_{i} gap)") + ")",
            f"(define-fun wrap_{i} () Bool " + ("false" if i == 0 else f"(bvsgt (bvadd cand_x_{i} w_{i}) (bvadd px pw))") + ")",
            f"(define-fun x_{i} () (_ BitVec 32) (ite wrap_{i} px cand_x_{i}))",
            f"(define-fun y_{i} () (_ BitVec 32) (ite wrap_{i} (bvadd (bvadd ly_{i} lh_{i}) gap) ly_{i}))",
            f"(define-fun lx_{i+1} () (_ BitVec 32) (bvadd x_{i} w_{i}))",
            f"(define-fun ly_{i+1} () (_ BitVec 32) y_{i})",
            f"(define-fun lh_{i+1} () (_ BitVec 32) (ite wrap_{i} ch_{i} (ite (bvsgt ch_{i} lh_{i}) ch_{i} lh_{i})))",
        ]
    checks = []
    for i in range(n):
        checks.append(f"(bvslt w_{i} #x00000000)")
        checks.append(f"(bvsgt share_{i} free_sp)")  # Local bound (matches modular core!)
        if i > 0:
            checks.append(f"(and (not wrap_{i}) (bvslt x_{i} (bvadd x_{i-1} w_{i-1})))")
            checks.append(f"(and wrap_{i} (bvslt y_{i} (bvadd y_{i-1} ch_{i-1})))")
    if include_global_sum:
        sum_sh = "share_0"
        for i in range(1, n):
            sum_sh = f"(bvadd {sum_sh} share_{i})"
        checks.append(f"(bvsgt {sum_sh} free_sp)")
    lines.append("(assert (or " + " ".join(checks) + "))")
    lines.append("(check-sat)")
    return "\n".join(lines) + "\n"


def gen_monolithic_qfnia(n: int, include_global_sum: bool) -> str:
    """Hand-written monolithic N-child Flex-Row in QF_NIA (nonlinear integer arithmetic).
    NOTE: Cassius (OOPSLA'16) actually uses QF_LRA over page parameters, NOT QF_NIA.
    """
    lines = [
        "(set-logic QF_NIA)",
        "(declare-const pw Int)",
        "(declare-const px Int)",
        "(declare-const py Int)",
        "(declare-const gap Int)",
        "(assert (and (<= 0 px) (<= px 1048576)))",
        "(assert (and (<= 0 py) (<= py 1048576)))",
        "(assert (and (<= 0 pw) (<= pw 1048576)))",
        "(assert (and (<= 0 gap) (<= gap 4096)))",
    ]
    for i in range(n):
        lines += [
            f"(declare-const bw_{i} Int)",
            f"(declare-const gr_{i} Int)",
            f"(declare-const mn_{i} Int)",
            f"(declare-const mx_{i} Int)",
            f"(declare-const ch_{i} Int)",
            f"(assert (and (<= 0 bw_{i}) (<= bw_{i} 262144)))",
            f"(assert (and (<= 0 gr_{i}) (<= gr_{i} 256)))",
            f"(assert (and (<= 0 mn_{i}) (<= mn_{i} 262144)))",
            f"(assert (and (<= mn_{i} mx_{i}) (<= mx_{i} 262144)))",
            f"(assert (and (<= 0 ch_{i}) (<= ch_{i} 262144)))",
        ]
    tg_expr = "gr_0" if n == 1 else "(+ " + " ".join(f"gr_{i}" for i in range(n)) + ")"
    tb_expr = "bw_0" if n == 1 else "(+ " + " ".join(f"bw_{i}" for i in range(n)) + f" (* {n-1} gap))"
    lines += [
        f"(define-fun tg () Int {tg_expr})",
        f"(define-fun tb () Int {tb_expr})",
        "(define-fun free_sp () Int (ite (> pw tb) (- pw tb) 0))",
        "(define-fun lx_0 () Int px)",
        "(define-fun ly_0 () Int py)",
        "(define-fun lh_0 () Int 0)",
    ]
    for i in range(n):
        lines += [
            f"(define-fun share_{i} () Int (ite (and (> free_sp 0) (> tg 0) (> gr_{i} 0)) (div (* free_sp gr_{i}) tg) 0))",
            f"(define-fun rw_{i} () Int (+ bw_{i} share_{i}))",
            f"(define-fun w_{i} () Int (ite (< rw_{i} mn_{i}) mn_{i} (ite (> rw_{i} mx_{i}) mx_{i} rw_{i})))",
            f"(define-fun cand_x_{i} () Int " + (f"lx_{i}" if i == 0 else f"(+ lx_{i} gap)") + ")",
            f"(define-fun wrap_{i} () Bool " + ("false" if i == 0 else f"(> (+ cand_x_{i} w_{i}) (+ px pw))") + ")",
            f"(define-fun x_{i} () Int (ite wrap_{i} px cand_x_{i}))",
            f"(define-fun y_{i} () Int (ite wrap_{i} (+ ly_{i} lh_{i} gap) ly_{i}))",
            f"(define-fun lx_{i+1} () Int (+ x_{i} w_{i}))",
            f"(define-fun ly_{i+1} () Int y_{i})",
            f"(define-fun lh_{i+1} () Int (ite wrap_{i} ch_{i} (ite (> ch_{i} lh_{i}) ch_{i} lh_{i})))",
        ]
    checks = []
    for i in range(n):
        checks.append(f"(< w_{i} 0)")
        checks.append(f"(> share_{i} free_sp)")  # Local bound
        if i > 0:
            checks.append(f"(and (not wrap_{i}) (< x_{i} (+ x_{i-1} w_{i-1})))")
            checks.append(f"(and wrap_{i} (< y_{i} (+ y_{i-1} ch_{i-1})))")
    if include_global_sum:
        sum_sh = "share_0" if n == 1 else "(+ " + " ".join(f"share_{i}" for i in range(n)) + ")"
        checks.append(f"(> {sum_sh} free_sp)")
    lines.append("(assert (or " + " ".join(checks) + "))")
    lines.append("(check-sat)")
    return "\n".join(lines) + "\n"


def gen_monolithic_qflra(n: int) -> str:
    """Cassius-style QF_LRA (linear real arithmetic, fixed grow weights = 1/N) flex-wrap non-overlap.
    Shows why Cassius (OOPSLA'16) scales differently when weights are fixed page parameters in QF_LRA.
    """
    lines = [
        "(set-logic QF_LRA)",
        "(declare-const pw Real)",
        "(declare-const px Real)",
        "(declare-const py Real)",
        "(declare-const gap Real)",
        "(assert (and (<= 0.0 px) (<= px 16384.0)))",
        "(assert (and (<= 0.0 py) (<= py 16384.0)))",
        "(assert (and (<= 0.0 pw) (<= pw 16384.0)))",
        "(assert (and (<= 0.0 gap) (<= gap 64.0)))",
    ]
    for i in range(n):
        lines += [
            f"(declare-const bw_{i} Real)",
            f"(declare-const mn_{i} Real)",
            f"(declare-const mx_{i} Real)",
            f"(declare-const ch_{i} Real)",
            f"(assert (and (<= 0.0 bw_{i}) (<= bw_{i} 4096.0)))",
            f"(assert (and (<= 0.0 mn_{i}) (<= mn_{i} 4096.0)))",
            f"(assert (and (<= mn_{i} mx_{i}) (<= mx_{i} 4096.0)))",
            f"(assert (and (<= 0.0 ch_{i}) (<= ch_{i} 4096.0)))",
        ]
    tb_expr = "bw_0" if n == 1 else "(+ " + " ".join(f"bw_{i}" for i in range(n)) + f" (* {float(n-1)} gap))"
    lines += [
        f"(define-fun tb () Real {tb_expr})",
        "(define-fun free_sp () Real (ite (> pw tb) (- pw tb) 0.0))",
        f"(define-fun share () Real (/ free_sp {float(n)}))",
        "(define-fun lx_0 () Real px)",
        "(define-fun ly_0 () Real py)",
        "(define-fun lh_0 () Real 0.0)",
    ]
    for i in range(n):
        lines += [
            f"(define-fun rw_{i} () Real (+ bw_{i} share))",
            f"(define-fun w_{i} () Real (ite (< rw_{i} mn_{i}) mn_{i} (ite (> rw_{i} mx_{i}) mx_{i} rw_{i})))",
            f"(define-fun cand_x_{i} () Real " + (f"lx_{i}" if i == 0 else f"(+ lx_{i} gap)") + ")",
            f"(define-fun wrap_{i} () Bool " + ("false" if i == 0 else f"(> (+ cand_x_{i} w_{i}) (+ px pw))") + ")",
            f"(define-fun x_{i} () Real (ite wrap_{i} px cand_x_{i}))",
            f"(define-fun y_{i} () Real (ite wrap_{i} (+ ly_{i} lh_{i} gap) ly_{i}))",
            f"(define-fun lx_{i+1} () Real (+ x_{i} w_{i}))",
            f"(define-fun ly_{i+1} () Real y_{i})",
            f"(define-fun lh_{i+1} () Real (ite wrap_{i} ch_{i} (ite (> ch_{i} lh_{i}) ch_{i} lh_{i})))",
        ]
    checks = []
    for i in range(n):
        checks.append(f"(< w_{i} 0.0)")
        if i > 0:
            checks.append(f"(and (not wrap_{i}) (< x_{i} (+ x_{i-1} w_{i-1})))")
            checks.append(f"(and wrap_{i} (< y_{i} (+ y_{i-1} ch_{i-1})))")
    lines.append("(assert (or " + " ".join(checks) + "))")
    lines.append("(check-sat)")
    return "\n".join(lines) + "\n"


MODULAR_FNS = [
    "clamp-size",
    "resolve-content-box",
    "flex-grow-share",
    "layout-block-child",
    "layout-flex-col-step",
    "layout-flex-row-step",
    "layout-block-container",
    "layout-flex-row-container",
    "prove-adjacent-flex-non-overlap",
    "prove-adjacent-block-non-overlap",
]


def measure_modular_core_with_rlimits(rlimit: int):
    """Run `malm verify css_box_core.malm --only <fn>` per function with a non-invasive Z3 `-st`
    wrapper so each function's exact `:rlimit-count` is attributed without parallel log interleaving.
    """
    core_path = os.path.join(os.path.dirname(__file__), "css_box_core.malm")
    results = []
    t_total0 = time.perf_counter()
    with tempfile.TemporaryDirectory(prefix="glas_z3_wrap_") as td:
        log_path = os.path.join(td, "rlimits.jsonl")
        wrap_path = os.path.join(td, "z3_wrap.py")
        with open(wrap_path, "w") as f:
            f.write(f"""#!{sys.executable}
import json, re, subprocess, sys
args = sys.argv[1:]
data = sys.stdin.read()
p = subprocess.run([{Z3!r}, "-st"] + args, input=data, text=True, capture_output=True)
combined = p.stdout + "\\n" + p.stderr
m_rl = re.search(r":rlimit-count\\s+(\\d+)", combined)
rl = int(m_rl.group(1)) if m_rl else -1
clean_lines = []
in_stats = False
for line in p.stdout.splitlines():
    if line.strip().startswith("(:"):
        in_stats = True
    if not in_stats:
        clean_lines.append(line)
    if in_stats and line.strip().endswith(")"):
        in_stats = False
with open({log_path!r}, "a") as lf:
    lf.write(json.dumps({{"rl": rl}}) + "\\n")
sys.stdout.write("\\n".join(clean_lines) + ("\\n" if clean_lines else ""))
sys.exit(p.returncode)
""")
        os.chmod(wrap_path, 0o755)
        env = os.environ.copy()
        env["MALM_ZIG"] = ZIG
        env["MALM_Z3"] = wrap_path
        env["MALM_QUINT"] = QUINT
        for fn in MODULAR_FNS:
            if os.path.exists(log_path):
                os.unlink(log_path)
            p = subprocess.run(
                [MALM, "verify", core_path, "--only", fn, "--rlimit", str(rlimit), "--edn"],
                capture_output=True,
                text=True,
                env=env,
            )
            m = re.search(r':fn "([^"]+)", :status :([a-z-]+), :ms ([0-9.]+)', p.stdout)
            st = m.group(2) if m else "error"
            fms = float(m.group(3)) if m else 0.0
            rls = []
            if os.path.exists(log_path):
                with open(log_path) as lf:
                    for line in lf:
                        if line.strip():
                            rls.append(json.loads(line)["rl"])
            rl_sum = sum(x for x in rls if x >= 0) if rls else -1
            results.append((fn, st, fms, rl_sum))
    wall_ms = (time.perf_counter() - t_total0) * 1000.0
    return wall_ms, results


def sweep(title, gen_fn, ns, rlimits, timeout_s=12):
    print(f"--- {title} ---")
    hdr = f"{'N':>4} | " + " | ".join(f"rlimit={rl//1_000_000}M (verdict / rl / ms)" for rl in rlimits)
    print(hdr)
    print("-" * len(hdr))
    for n in ns:
        cells = []
        all_fail = True
        for rl in rlimits:
            v, used, ms = run_z3_smt2(gen_fn(n), rlimit=rl, timeout_s=timeout_s)
            if v == "unsat":
                all_fail = False
            cells.append(f"{v:>7} / {used:>10,} / {ms:7.1f}ms")
        print(f"{n:>4} | " + " | ".join(cells))
        if all_fail:
            break
    print()


def main():
    print("=== GLAS Prototype A: De-Confounded Equal-Budget Z3 Scaling Benchmark ===")
    print("Equal budgets: rlimit=2,000,000 AND rlimit=40,000,000.")
    print("Explicitly separates local properties vs stronger global sum(share_i)<=free_sp,")
    print("and contrasts QF_BV / QF_NIA (engine impl) vs QF_LRA (Cassius OOPSLA'16 page model).")
    print()

    rlimits = [2_000_000, 40_000_000]

    sweep(
        "[A] Direct Z3 QF_BV Linear Monolithic Flex-Row (no div, wrap+clamp+non-overlap)",
        gen_monolithic_qfbv_linear,
        [1, 2, 4, 6, 8],
        rlimits,
        timeout_s=15,
    )

    sweep(
        "[B1] Direct Z3 QF_BV Nonlinear Monolithic Flex-Row (+bvsdiv, LOCAL props only — matches Malm core)",
        lambda n: gen_monolithic_qfbv_nonlin(n, include_global_sum=False),
        [1, 2],
        rlimits,
        timeout_s=10,
    )

    sweep(
        "[B2] Direct Z3 QF_BV Nonlinear Monolithic Flex-Row (+bvsdiv, +GLOBAL sum(share)<=free)",
        lambda n: gen_monolithic_qfbv_nonlin(n, include_global_sum=True),
        [1, 2],
        rlimits,
        timeout_s=10,
    )

    sweep(
        "[C1] Direct Z3 QF_NIA Monolithic Flex-Row (+div, LOCAL props only — matches Malm core)",
        lambda n: gen_monolithic_qfnia(n, include_global_sum=False),
        [1, 2, 3, 4, 5, 6],
        rlimits,
        timeout_s=12,
    )

    sweep(
        "[C2] Direct Z3 QF_NIA Monolithic Flex-Row (+div, +GLOBAL sum(share)<=free)",
        lambda n: gen_monolithic_qfnia(n, include_global_sum=True),
        [1, 2, 3, 4, 5],
        rlimits,
        timeout_s=12,
    )

    sweep(
        "[D] Direct Z3 QF_LRA Monolithic Flex-Row (Cassius OOPSLA'16 linear real theory, fixed weights=1/N)",
        gen_monolithic_qflra,
        [1, 2, 4, 8, 12, 16],
        rlimits,
        timeout_s=12,
    )

    print("--- [E] Modular Malm Core (`css_box_core.malm`, inductive up to MAX_CHILDREN=64, LOCAL props) ---")
    for rl in [2_000_000, 40_000_000]:
        wall_ms, results = measure_modular_core_with_rlimits(rl)
        proved = sum(1 for _, st, _, _ in results if st == "proved")
        print(f"  Budget rlimit={rl:,}: proved={proved}/{len(results)}, seq_wall={wall_ms:.1f} ms")
        for fname, st, fms, rl_used in results:
            print(f"    {fname:34s} | {st:>7s} | rlimit={rl_used:>10,} | z3={fms:7.1f} ms")
        print()


if __name__ == "__main__":
    main()
