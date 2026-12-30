#!/usr/bin/env python3
"""GLAS Prototype A — Z3 rlimit & Solve-Time Scaling Stress Test.

Compares:
  1. Monolithic unrolled CSS Flexbox (flex-grow + clamp + wrap + non-overlap)
     in Malm (via `malm verify --rlimit`) and direct Z3 QF_BV / QF_NIA (`z3 -st`)
     as child count N grows, pinpointing the exact `unknown` cliff.
  2. Modular per-container / 1-step inductive Cassius/Malm decomposition
     (`css_box_core.malm`), which stays O(1) in rlimit regardless of N.
"""
import os
from pathlib import Path
import re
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


def run_z3_smt2(smt2: str, rlimit: int, timeout_s: int = 8):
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
        if s in ("unsat", "sat", "unknown"):
            verdict = s
            break
    m_rl = re.search(r":rlimit-count\s+(\d+)", out)
    m_t = re.search(r":time\s+([0-9.]+)", out)
    rl_used = int(m_rl.group(1)) if m_rl else -1
    z3_s = float(m_t.group(1)) if m_t else (dt_ms / 1000.0)
    return verdict, rl_used, dt_ms, z3_s


def gen_monolithic_qfbv_linear(n: int) -> str:
    """Monolithic unrolled N-child Flexbox row WITHOUT nonlinear bvsdiv (pure clamp + wrap + gap + non-overlap).
    Shows how pure linear bit-vector unrolling scales with N before hitting rlimit.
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
            f"(declare-const mn_{i} (_ BitVec 32))",
            f"(declare-const mx_{i} (_ BitVec 32))",
            f"(declare-const ch_{i} (_ BitVec 32))",
            f"(assert (and (bvsge bw_{i} #x00000000) (bvsle bw_{i} #x00040000)))",
            f"(assert (and (bvsge mn_{i} #x00000000) (bvsle mn_{i} #x00040000)))",
            f"(assert (and (bvsge mx_{i} mn_{i}) (bvsle mx_{i} #x00040000)))",
            f"(assert (and (bvsge ch_{i} #x00000000) (bvsle ch_{i} #x00040000)))",
        ]
    lines.append("(define-fun lx_0 () (_ BitVec 32) px)")
    lines.append("(define-fun ly_0 () (_ BitVec 32) py)")
    lines.append("(define-fun lh_0 () (_ BitVec 32) #x00000000)")
    for i in range(n):
        lines += [
            f"(define-fun w_{i} () (_ BitVec 32) "
            f"(ite (bvslt bw_{i} mn_{i}) mn_{i} (ite (bvsgt bw_{i} mx_{i}) mx_{i} bw_{i})))",
            f"(define-fun cand_x_{i} () (_ BitVec 32) "
            + (f"lx_{i}" if i == 0 else f"(bvadd lx_{i} gap)")
            + ")",
            f"(define-fun wrap_{i} () Bool "
            + ("false" if i == 0 else f"(bvsgt (bvadd cand_x_{i} w_{i}) (bvadd px pw))")
            + ")",
            f"(define-fun x_{i} () (_ BitVec 32) (ite wrap_{i} px cand_x_{i}))",
            f"(define-fun y_{i} () (_ BitVec 32) (ite wrap_{i} (bvadd (bvadd ly_{i} lh_{i}) gap) ly_{i}))",
            f"(define-fun lx_{i+1} () (_ BitVec 32) (bvadd x_{i} w_{i}))",
            f"(define-fun ly_{i+1} () (_ BitVec 32) y_{i})",
            f"(define-fun lh_{i+1} () (_ BitVec 32) "
            f"(ite wrap_{i} ch_{i} (ite (bvsgt ch_{i} lh_{i}) ch_{i} lh_{i})))",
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


def gen_monolithic_qfbv(n: int) -> str:
    """Monolithic unrolled N-child Flexbox row with proportional flex-grow (32-bit BV)
    + min/max clamp + line wrapping + adjacent non-overlap verification.
    Proves unsatisfiability of the negated safety property (UNSAT = PROVED).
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
    # Declare child inputs: basis width, grow weight, min_w, max_w, h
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
    # Sum total grow & basis
    if n == 1:
        lines.append("(define-fun tg () (_ BitVec 32) gr_0)")
        lines.append("(define-fun tb () (_ BitVec 32) bw_0)")
    else:
        tg_expr = "gr_0"
        tb_expr = "bw_0"
        for i in range(1, n):
            tg_expr = f"(bvadd {tg_expr} gr_{i})"
            tb_expr = f"(bvadd (bvadd {tb_expr} bw_{i}) gap)"
        lines.append(f"(define-fun tg () (_ BitVec 32) {tg_expr})")
        lines.append(f"(define-fun tb () (_ BitVec 32) {tb_expr})")

    lines.append("(define-fun free_sp () (_ BitVec 32) (ite (bvsgt pw tb) (bvsub pw tb) #x00000000))")

    # Unrolled placement of all N children with nonlinear BV division for flex-grow + wrap decision
    lines.append("(define-fun lx_0 () (_ BitVec 32) px)")
    lines.append("(define-fun ly_0 () (_ BitVec 32) py)")
    lines.append("(define-fun lh_0 () (_ BitVec 32) #x00000000)")

    for i in range(n):
        lines += [
            f"(define-fun share_{i} () (_ BitVec 32) "
            f"(ite (and (bvsgt free_sp #x00000000) (bvsgt tg #x00000000) (bvsgt gr_{i} #x00000000)) "
            f"(bvsdiv (bvmul free_sp gr_{i}) tg) #x00000000))",
            f"(define-fun rw_{i} () (_ BitVec 32) (bvadd bw_{i} share_{i}))",
            f"(define-fun w_{i} () (_ BitVec 32) "
            f"(ite (bvslt rw_{i} mn_{i}) mn_{i} (ite (bvsgt rw_{i} mx_{i}) mx_{i} rw_{i})))",
            f"(define-fun cand_x_{i} () (_ BitVec 32) "
            + (f"lx_{i}" if i == 0 else f"(bvadd lx_{i} gap)")
            + ")",
            f"(define-fun wrap_{i} () Bool "
            + ("false" if i == 0 else f"(bvsgt (bvadd cand_x_{i} w_{i}) (bvadd px pw))")
            + ")",
            f"(define-fun x_{i} () (_ BitVec 32) (ite wrap_{i} px cand_x_{i}))",
            f"(define-fun y_{i} () (_ BitVec 32) (ite wrap_{i} (bvadd (bvadd ly_{i} lh_{i}) gap) ly_{i}))",
            f"(define-fun lx_{i+1} () (_ BitVec 32) (bvadd x_{i} w_{i}))",
            f"(define-fun ly_{i+1} () (_ BitVec 32) y_{i})",
            f"(define-fun lh_{i+1} () (_ BitVec 32) "
            f"(ite wrap_{i} ch_{i} (ite (bvsgt ch_{i} lh_{i}) ch_{i} lh_{i})))",
        ]

    # Safety property: all boxes non-negative, every adjacent non-wrapped pair non-overlapping,
    # and sum of all flex-grow shares <= free_sp!
    checks = []
    for i in range(n):
        checks.append(f"(bvslt w_{i} #x00000000)")
        if i > 0:
            checks.append(f"(and (not wrap_{i}) (bvslt x_{i} (bvadd x_{i-1} w_{i-1})))")
            checks.append(f"(and wrap_{i} (bvslt y_{i} (bvadd y_{i-1} ch_{i-1})))")
    # Global nonlinear conservation law: sum(share_i) <= free_sp (causes massive BV multiplication/div coupling!)
    sum_sh = "share_0"
    for i in range(1, n):
        sum_sh = f"(bvadd {sum_sh} share_{i})"
    checks.append(f"(bvsgt {sum_sh} free_sp)")

    lines.append("(assert (or " + " ".join(checks) + "))")
    lines.append("(check-sat)")
    return "\n".join(lines) + "\n"


def gen_monolithic_qfnia(n: int) -> str:
    """Same monolithic N-child Flexbox problem in QF_NIA (Cassius-style integer arithmetic)."""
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
    lines.append(f"(define-fun tg () Int {tg_expr})")
    lines.append(f"(define-fun tb () Int {tb_expr})")
    lines.append("(define-fun free_sp () Int (ite (> pw tb) (- pw tb) 0))")
    lines.append("(define-fun lx_0 () Int px)")
    lines.append("(define-fun ly_0 () Int py)")
    lines.append("(define-fun lh_0 () Int 0)")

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
        if i > 0:
            checks.append(f"(and (not wrap_{i}) (< x_{i} (+ x_{i-1} w_{i-1})))")
            checks.append(f"(and wrap_{i} (< y_{i} (+ y_{i-1} ch_{i-1})))")
    sum_sh = "share_0" if n == 1 else "(+ " + " ".join(f"share_{i}" for i in range(n)) + ")"
    checks.append(f"(> {sum_sh} free_sp)")
    lines.append("(assert (or " + " ".join(checks) + "))")
    lines.append("(check-sat)")
    return "\n".join(lines) + "\n"


def gen_monolithic_malm(n: int) -> str:
    """Monolithic unrolled Malm function (NO ^:opaque, NO inductive loop invariant)
    that unrolls N flexbox items with inline flex-grow + wrap + pairwise non-overlap check.
    """
    header = """
(defconst ^i32 MAX-DIM 262144i32)
(defconst ^i32 MAX-COORD 1048576i32)
(defconst ^i32 MAX-GAP 4096i32)
(defconst ^i32 MAX-GROW 256i32)
(defstruct Item [^i32 bw ^i32 gr ^i32 mn ^i32 mx ^i32 h]
  {:invariant [(>= bw 0i32) (<= bw MAX-DIM)
               (>= gr 0i32) (<= gr MAX-GROW)
               (>= mn 0i32) (<= mn MAX-DIM)
               (>= mx 0i32) (<= mx MAX-DIM)
               (>= h 0i32) (<= h MAX-DIM)]})
"""
    params = " ".join(f"^Item it{i}" for i in range(n))
    tg = "(. it0 :gr)" if n == 1 else " ".join(["(+"] * (n - 1)) + " (. it0 :gr) " + " ".join(f"(. it{i} :gr))" for i in range(1, n))
    tb = "(. it0 :bw)"
    for i in range(1, n):
        tb = f"(+ (+ {tb} (. it{i} :bw)) gap)"

    bindings = [
        f"tg {tg}",
        f"tb {tb}",
        "free-sp (if (> pw tb) (- pw tb) 0i32)",
        "lx0 px",
        "ly0 py",
        "lh0 0i32",
    ]
    checks = []
    for i in range(n):
        bindings += [
            f"sh{i} (if (and (> free-sp 0i32) (> tg 0i32) (> (. it{i} :gr) 0i32)) (quot (* free-sp (. it{i} :gr)) tg) 0i32)",
            f"rw{i} (+ (. it{i} :bw) sh{i})",
            f"w{i} (if (< rw{i} (. it{i} :mn)) (. it{i} :mn) (if (> rw{i} (. it{i} :mx)) (. it{i} :mx) rw{i}))",
            f"cx{i} " + (f"lx{i}" if i == 0 else f"(+ lx{i} gap)"),
            f"wr{i} " + ("false" if i == 0 else f"(> (+ cx{i} w{i}) (+ px pw))"),
            f"x{i} (if wr{i} px cx{i})",
            f"y{i} (if wr{i} (+ (+ ly{i} lh{i}) gap) ly{i})",
            f"lx{i+1} (+ x{i} w{i})",
            f"ly{i+1} y{i}",
            f"lh{i+1} (if wr{i} (. it{i} :h) (if (> (. it{i} :h) lh{i}) (. it{i} :h) lh{i}))",
        ]
        checks.append(f"(>= w{i} 0i32)")
        if i > 0:
            checks.append(f"(or wr{i} (>= x{i} (+ x{i-1} w{i-1})))")
            checks.append(f"(or (not wr{i}) (>= y{i} (+ y{i-1} (. it{i-1} :h))))")

    sum_sh = "sh0"
    for i in range(1, n):
        sum_sh = f"(+ {sum_sh} sh{i})"
    checks.append(f"(<= {sum_sh} free-sp)")

    body_and = "true"
    for c in checks:
        body_and = f"(and {body_and} {c})"

    return (
        header
        + f"(defn ^:total ^bool monolithic-flex-{n} [^i32 px ^i32 py ^i32 pw ^i32 gap {params}]\n"
        + "  {:requires [(>= px 0i32) (<= px 65536i32)\n"
        + "              (>= py 0i32) (<= py 65536i32)\n"
        + "              (>= pw 0i32) (<= pw 262144i32)\n"
        + "              (>= gap 0i32) (<= gap MAX-GAP)]\n"
        + "   :ensures {:safe %}}\n"
        + "  (let [" + "\n        ".join(bindings) + "]\n"
        + f"    {body_and}))\n"
    )


def run_malm_monolithic(n: int, rlimit: int):
    src = gen_monolithic_malm(n)
    with tempfile.NamedTemporaryFile("w", suffix=".malm", delete=False) as f:
        f.write(src)
        path = f.name
    try:
        env = os.environ.copy()
        env["MALM_ZIG"] = ZIG
        env["MALM_Z3"] = Z3
        env["MALM_QUINT"] = QUINT
        t0 = time.perf_counter()
        p = subprocess.run(
            [MALM, "verify", path, "--rlimit", str(rlimit), "--edn"],
            capture_output=True,
            text=True,
            env=env,
            timeout=25,
        )
        dt_ms = (time.perf_counter() - t0) * 1000.0
        out = p.stdout.strip()
        m_st = re.search(r":status\s+:([a-z-]+)", out)
        m_ms = re.search(r":ms\s+([0-9.]+)", out)
        m_ck = re.search(r":checks\s+(\d+)", out)
        st = m_st.group(1) if m_st else f"rc={p.returncode}"
        z3_ms = float(m_ms.group(1)) if m_ms else dt_ms
        checks = int(m_ck.group(1)) if m_ck else 0
        return st, z3_ms, checks
    except subprocess.TimeoutExpired:
        return "timeout", 25000.0, 0
    finally:
        os.unlink(path)


def main():
    print("=== GLAS Prototype A: Z3 rlimit & Solve-Time Complexity Scaling ===")
    print()

    rlimit_cap = 2_000_000
    print(f"[0] Direct Z3 QF_BV Linear Monolithic Unrolled Flex-Row (no bvsdiv, wrap+clamp+non-overlap, rlimit={rlimit_cap:,})")
    print(f"{'N':>4} | {'Verdict':>8} | {'Z3 rlimit-count':>16} | {'Wall (ms)':>10}")
    print("-" * 48)
    for n in [1, 2, 4, 8, 12, 16, 24, 32, 48, 64]:
        v, rl, wall_ms, _ = run_z3_smt2(gen_monolithic_qfbv_linear(n), rlimit=rlimit_cap, timeout_s=6)
        print(f"{n:>4} | {v:>8} | {rl:>16,} | {wall_ms:>10.2f}")
        if v == "unknown":
            break

    print()
    print(f"[1] Direct Z3 QF_BV Nonlinear Monolithic Unrolled Flex-Row (+bvsdiv flex-grow, rlimit cap = {rlimit_cap:,})")
    print(f"{'N':>4} | {'Verdict':>8} | {'Z3 rlimit-count':>16} | {'Wall (ms)':>10}")
    print("-" * 48)
    for n in [1, 2, 3, 4, 5, 6, 8]:
        v, rl, wall_ms, _ = run_z3_smt2(gen_monolithic_qfbv(n), rlimit=rlimit_cap, timeout_s=6)
        print(f"{n:>4} | {v:>8} | {rl:>16,} | {wall_ms:>10.2f}")
        if v == "unknown" and n >= 4:
            # Test one more to confirm monotonic cliff
            if n >= 5:
                break

    print()
    print(f"[2] Direct Z3 QF_NIA Monolithic Unrolled Flex-Row (Cassius NIA, rlimit cap = {rlimit_cap:,}, timeout = 6s)")
    print(f"{'N':>4} | {'Verdict':>8} | {'Z3 rlimit-count':>16} | {'Wall (ms)':>10}")
    print("-" * 48)
    for n in [1, 2, 3, 4, 5, 6, 8, 12]:
        v, rl, wall_ms, _ = run_z3_smt2(gen_monolithic_qfnia(n), rlimit=rlimit_cap, timeout_s=6)
        print(f"{n:>4} | {v:>8} | {rl:>16,} | {wall_ms:>10.2f}")
        if v == "unknown" and n >= 6:
            break

    print()
    malm_rl = 2_000_000
    print(f"[3] Malm Monolithic Unrolled Flex-Row (no :opaque / no induction, --rlimit {malm_rl:,})")
    print(f"{'N':>4} | {'Status':>10} | {'Z3 ms':>10} | {'Checks':>7}")
    print("-" * 42)
    for n in [1, 2, 3, 4, 5]:
        st, z3_ms, ck = run_malm_monolithic(n, rlimit=malm_rl)
        print(f"{n:>4} | {st:>10} | {z3_ms:>10.2f} | {ck:>7}")

    print()
    print("[4] Modular Per-Container Cassius/Malm Core (`css_box_core.malm`, inductive for arbitrary N)")
    env = os.environ.copy()
    env["MALM_ZIG"] = ZIG
    env["MALM_Z3"] = Z3
    env["MALM_QUINT"] = QUINT
    core_path = os.path.join(os.path.dirname(__file__), "css_box_core.malm")
    for rl in [500_000, 2_000_000, 40_000_000]:
        t0 = time.perf_counter()
        p = subprocess.run(
            [MALM, "verify", core_path, "--rlimit", str(rl), "--edn"],
            capture_output=True,
            text=True,
            env=env,
        )
        wall_ms = (time.perf_counter() - t0) * 1000.0
        proved = len(re.findall(r":status\s+:proved", p.stdout))
        unknown = len(re.findall(r":status\s+:unknown", p.stdout))
        print(f"  rlimit={rl:>10,} -> proved={proved}/10, unknown={unknown}, total_wall={wall_ms:.1f} ms")


if __name__ == "__main__":
    main()
