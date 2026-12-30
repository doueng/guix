#!/usr/bin/env python3
"""
SVETS Prototype D — Effectful E-Graph Superoptimizer + Z3 Translation Validator.

Implements:
  1. Congruence-closing E-Graph (union-find, hashconsing, worklist rebuild,
     cost-directed bottom-up DP extraction).
  2. Explicit effect-token / memory-state rewrites (store/load forwarding and
     dead-store elimination, modeling Malm's &mut regions via RVSDG state edges).
  3. Apple M1 Firestorm AArch64 cost model (shifted-register ADD_LSL/ADD_LSR,
     MADD fusion, bitmask strength reduction, UDIV elimination).
  4. Z3 SMT-LIB2 bit-vector + array (QF_ABV) translation validation gate that
     proves every extracted AArch64 lowering bit-exact across all 2^64 inputs
     and rejects unsound candidate rewrites with concrete counterexamples.
"""
import os
import subprocess
import sys
import time
from collections import defaultdict

Z3_BIN = os.environ.get(
    "MALM_Z3",
    "/gnu/store/z58aam052rjj9fmzxq8rrfg1lhn3v1b5-z3-4.13.0/bin/z3",
)

# ---------------------------------------------------------------------------
# Apple M1 Firestorm AArch64 Cost Model (latency-weighted uops)
# ---------------------------------------------------------------------------
# Grounded in M1 Firestorm microarchitecture (8-wide decode, 6 integer ALUs,
# 2-cycle/3-cycle IMUL/MADD, 7-12 cycle unpipelined UDIV/SDIV, 4-cycle L1 load).
AARCH64_COST = {
    "var":     0,
    "const":   0,   # small immediate inline or MOVZ
    "mem":     0,
    "add":     1,
    "sub":     1,
    "and":     1,
    "or":      1,
    "xor":     1,
    "lsl":     1,
    "lsr":     1,
    "ashr":    1,
    "add_lsl": 1,   # AArch64 ADD Xd, Xn, Xm, LSL #imm (single 1-cycle ALU uop!)
    "add_lsr": 1,   # AArch64 ADD Xd, Xn, Xm, LSR #imm (single 1-cycle ALU uop!)
    "sub_lsl": 1,   # AArch64 SUB Xd, Xn, Xm, LSL #imm
    "mul":     3,   # M1 Firestorm 64-bit MUL latency = 3 cyc
    "madd":    3,   # AArch64 MADD Xd, Xn, Xm, Xa (fused mul+add = 3 cyc, saves 1 uop+1 cyc)
    "udiv":    10,  # Unpipelined UDIV on Firestorm (~7-12 cycles)
    "urem":    13,  # UDIV + MSUB on AArch64
    "sdiv":    10,
    "smax":    2,   # CMP + CSEL
    "smin":    2,   # CMP + CSEL
    "load":    4,   # L1D hit latency on M1 Firestorm = 4 cycles
    "store":   3,   # Store pipe + store-queue occupancy
}


# ---------------------------------------------------------------------------
# Core E-Graph with Union-Find, Hashcons, Congruence Closure & DP Extraction
# ---------------------------------------------------------------------------
class EGraph:
    def __init__(self):
        self.parent = []
        self.classes = {}       # canonical_id -> set of enodes
        self.hashcons = {}      # canonical enode -> eclass_id
        self.parents_of = defaultdict(list)  # eclass_id -> [(enode, parent_eclass)]
        self.worklist = []

    def find(self, eid):
        while self.parent[eid] != eid:
            self.parent[eid] = self.parent[self.parent[eid]]
            eid = self.parent[eid]
        return eid

    def canonicalize(self, enode):
        op = enode[0]
        if op in ("var", "const", "mem"):
            return enode
        return (op,) + tuple(self.find(c) if isinstance(c, int) else c for c in enode[1:])

    def add(self, enode):
        enode = self.canonicalize(enode)
        if enode in self.hashcons:
            return self.find(self.hashcons[enode])
        eid = len(self.parent)
        self.parent.append(eid)
        self.classes[eid] = {enode}
        self.hashcons[enode] = eid
        if enode[0] not in ("var", "const", "mem"):
            for c in enode[1:]:
                if isinstance(c, int):
                    self.parents_of[self.find(c)].append((enode, eid))
        return eid

    def add_expr(self, expr):
        """Recursively insert nested tuple AST into e-graph."""
        op = expr[0]
        if op in ("var", "const", "mem"):
            return self.add(expr)
        children = []
        for c in expr[1:]:
            if isinstance(c, tuple):
                children.append(self.add_expr(c))
            else:
                children.append(c)  # immediate shift amount etc.
        return self.add((op,) + tuple(children))

    def union(self, a, b):
        ra, rb = self.find(a), self.find(b)
        if ra == rb:
            return ra
        if len(self.classes[ra]) < len(self.classes[rb]):
            ra, rb = rb, ra
        self.parent[rb] = ra
        self.classes[ra] |= self.classes.pop(rb)
        self.parents_of[ra].extend(self.parents_of.pop(rb, []))
        self.worklist.append(ra)
        return ra

    def rebuild(self):
        while self.worklist:
            todo = list({self.find(eid) for eid in self.worklist})
            self.worklist.clear()
            for eid in todo:
                self._repair(eid)

    def _repair(self, eid):
        # Re-canonicalize parent enodes and merge congruent classes
        new_parents = {}
        for pnode, pid in self.parents_of[eid]:
            self.hashcons.pop(pnode, None)
            cp = self.canonicalize(pnode)
            pid = self.find(pid)
            self.hashcons[cp] = pid
            # Update class membership
            if pnode in self.classes.get(pid, set()) and cp != pnode:
                self.classes[pid].discard(pnode)
                self.classes[pid].add(cp)
            if cp in new_parents:
                self.union(pid, new_parents[cp])
            else:
                new_parents[cp] = pid
        self.parents_of[eid] = [(n, self.find(p)) for n, p in new_parents.items()]

    def const_val(self, eid):
        eid = self.find(eid)
        for n in self.classes[eid]:
            if n[0] == "const":
                return n[1]
        return None

    def extract(self, root):
        """Cycle-safe bottom-up DP extraction minimizing Apple M1 AArch64 cost."""
        root = self.find(root)
        best_cost = {cid: float("inf") for cid in self.classes}
        best_node = {}
        changed = True
        while changed:
            changed = False
            for cid, nodes in self.classes.items():
                for n in nodes:
                    op = n[0]
                    c = AARCH64_COST[op]
                    if op not in ("var", "const", "mem"):
                        for ch in n[1:]:
                            if isinstance(ch, int):
                                c += best_cost[self.find(ch)]
                    if c < best_cost[cid]:
                        best_cost[cid] = c
                        best_node[cid] = n
                        changed = True

        def build(cid):
            cid = self.find(cid)
            n = best_node[cid]
            op = n[0]
            if op in ("var", "const", "mem"):
                return n
            return (op,) + tuple(build(ch) if isinstance(ch, int) else ch for ch in n[1:])

        return best_cost[root], build(root)


# ---------------------------------------------------------------------------
# Sound Rewrite Rules (Algebraic, Strength Reduction, AArch64 Fusion, Effectful)
# ---------------------------------------------------------------------------
def is_pow2(v):
    return isinstance(v, int) and v > 0 and (v & (v - 1)) == 0


def log2_exact(v):
    return v.bit_length() - 1


def apply_rewrites(eg):
    """One saturation pass of sound algebraic + AArch64 + effectful memory rewrites."""
    merges = []  # (eid, new_expr_or_eid)

    snapshot = [(cid, list(nodes)) for cid, nodes in eg.classes.items()]
    for cid, nodes in snapshot:
        for n in nodes:
            op = n[0]

            # Constant folding
            if op in ("add", "sub", "mul", "and", "or", "xor", "lsl", "lsr", "udiv", "urem"):
                ca = eg.const_val(n[1])
                cb = eg.const_val(n[2])
                if ca is not None and cb is not None:
                    M64 = (1 << 64) - 1
                    res = None
                    if op == "add":  res = (ca + cb) & M64
                    elif op == "sub": res = (ca - cb) & M64
                    elif op == "mul": res = (ca * cb) & M64
                    elif op == "and": res = ca & cb
                    elif op == "or":  res = ca | cb
                    elif op == "xor": res = ca ^ cb
                    elif op == "lsl" and 0 <= cb < 64: res = (ca << cb) & M64
                    elif op == "lsr" and 0 <= cb < 64: res = ca >> cb
                    elif op == "udiv" and cb != 0: res = ca // cb
                    elif op == "urem" and cb != 0: res = ca % cb
                    if res is not None:
                        merges.append((cid, eg.add(("const", res))))

            # Identities & algebraic cancellation
            if op == "add":
                a, b = eg.find(n[1]), eg.find(n[2])
                ca, cb = eg.const_val(a), eg.const_val(b)
                if cb == 0: merges.append((cid, a))
                if ca == 0: merges.append((cid, b))
                # Commutativity (limited to enable fusion matches)
                merges.append((cid, eg.add(("add", b, a))))
                # MADD fusion: add(mul(x, y), z) -> madd(x, y, z)
                for an in list(eg.classes[a]):
                    if an[0] == "mul":
                        merges.append((cid, eg.add(("madd", an[1], an[2], b))))
                    elif an[0] == "lsl":
                        k = eg.const_val(an[2])
                        if k is not None and 0 <= k <= 63:
                            merges.append((cid, eg.add(("add_lsl", b, an[1], f"#{k}"))))
                    elif an[0] == "lsr":
                        k = eg.const_val(an[2])
                        if k is not None and 0 <= k <= 63:
                            merges.append((cid, eg.add(("add_lsr", b, an[1], f"#{k}"))))
                for bn in list(eg.classes[b]):
                    if bn[0] == "lsl":
                        k = eg.const_val(bn[2])
                        if k is not None and 0 <= k <= 63:
                            merges.append((cid, eg.add(("add_lsl", a, bn[1], f"#{k}"))))
                    elif bn[0] == "lsr":
                        k = eg.const_val(bn[2])
                        if k is not None and 0 <= k <= 63:
                            merges.append((cid, eg.add(("add_lsr", a, bn[1], f"#{k}"))))

            elif op == "sub":
                a, b = eg.find(n[1]), eg.find(n[2])
                if a == b:
                    merges.append((cid, eg.add(("const", 0))))
                if eg.const_val(b) == 0:
                    merges.append((cid, a))
                # Key clip.malm algebraic cancellation: (x + y) - (x + z) == y - z (mod 2^64!)
                for an in list(eg.classes[a]):
                    if an[0] == "add":
                        a1, a2 = eg.find(an[1]), eg.find(an[2])
                        for bn in list(eg.classes[b]):
                            if bn[0] == "add":
                                b1, b2 = eg.find(bn[1]), eg.find(bn[2])
                                if a1 == b1:
                                    merges.append((cid, eg.add(("sub", a2, b2))))
                                if a1 == b2:
                                    merges.append((cid, eg.add(("sub", a2, b1))))
                                if a2 == b1:
                                    merges.append((cid, eg.add(("sub", a1, b2))))
                                if a2 == b2:
                                    merges.append((cid, eg.add(("sub", a1, b1))))

            elif op == "mul":
                a, b = eg.find(n[1]), eg.find(n[2])
                cb = eg.const_val(b)
                if cb == 0:
                    merges.append((cid, eg.add(("const", 0))))
                elif cb == 1:
                    merges.append((cid, a))
                elif cb is not None and is_pow2(cb):
                    k = log2_exact(cb)
                    merges.append((cid, eg.add(("lsl", a, eg.add(("const", k))))))
                elif cb == 3:
                    merges.append((cid, eg.add(("add_lsl", a, a, "#1"))))
                elif cb == 5:
                    merges.append((cid, eg.add(("add_lsl", a, a, "#2"))))
                elif cb == 9:
                    merges.append((cid, eg.add(("add_lsl", a, a, "#3"))))
                elif cb == 10:
                    # x * 10 == (x + (x << 2)) << 1 -> 2 single-cycle AArch64 ALU ops (2 cyc vs 3 cyc MUL!)
                    x5 = eg.add(("add_lsl", a, a, "#2"))
                    merges.append((cid, eg.add(("lsl", x5, eg.add(("const", 1))))))

            elif op == "udiv":
                a, b = eg.find(n[1]), eg.find(n[2])
                cb = eg.const_val(b)
                if cb == 1:
                    merges.append((cid, a))
                elif cb is not None and is_pow2(cb):
                    merges.append((cid, eg.add(("lsr", a, eg.add(("const", log2_exact(cb)))))))

            elif op == "urem":
                a, b = eg.find(n[1]), eg.find(n[2])
                cb = eg.const_val(b)
                if cb == 1:
                    merges.append((cid, eg.add(("const", 0))))
                elif cb is not None and is_pow2(cb):
                    merges.append((cid, eg.add(("and", a, eg.add(("const", cb - 1))))))

            elif op == "smax":
                a, b = eg.find(n[1]), eg.find(n[2])
                if a == b:
                    merges.append((cid, a))

            # Effectful Memory / State-Edge Axioms (McCarthy Array Theory for &mut regions!)
            elif op == "load":
                mem_id, addr_id = eg.find(n[1]), eg.find(n[2])
                for mn in list(eg.classes[mem_id]):
                    if mn[0] == "store":
                        _inner_m, st_addr, st_val = eg.find(mn[1]), eg.find(mn[2]), eg.find(mn[3])
                        if st_addr == addr_id:
                            # Load-store forwarding: load(store(m, p, v), p) == v
                            merges.append((cid, st_val))

            elif op == "store":
                mem_id, addr_id, val_id = eg.find(n[1]), eg.find(n[2]), eg.find(n[3])
                for mn in list(eg.classes[mem_id]):
                    if mn[0] == "store":
                        inner_m, inner_addr, _inner_val = eg.find(mn[1]), eg.find(mn[2]), eg.find(mn[3])
                        if inner_addr == addr_id:
                            # Dead-store elimination: store(store(m, p, v1), p, v2) == store(m, p, v2)
                            merges.append((cid, eg.add(("store", inner_m, addr_id, val_id))))

    merged_any = False
    for a, b in merges:
        if eg.find(a) != eg.find(b):
            eg.union(a, b)
            merged_any = True
    eg.rebuild()
    return merged_any


def expr_cost(expr):
    op = expr[0]
    c = AARCH64_COST[op]
    if op not in ("var", "const", "mem"):
        for ch in expr[1:]:
            if isinstance(ch, tuple):
                c += expr_cost(ch)
    return c


# ---------------------------------------------------------------------------
# Z3 SMT-LIB2 Bit-Vector + Array (QF_ABV) Translation Validation
# ---------------------------------------------------------------------------
def collect_syms(expr, vars_out, mems_out):
    op = expr[0]
    if op == "var":
        vars_out.add(expr[1])
    elif op == "mem":
        mems_out.add(expr[1])
    elif op != "const":
        for ch in expr[1:]:
            if isinstance(ch, tuple):
                collect_syms(ch, vars_out, mems_out)


def to_smt(expr):
    op = expr[0]
    if op == "var":   return expr[1]
    if op == "mem":   return expr[1]
    if op == "const": return f"(_ bv{expr[1] & ((1 << 64) - 1)} 64)"
    if op == "add":   return f"(bvadd {to_smt(expr[1])} {to_smt(expr[2])})"
    if op == "sub":   return f"(bvsub {to_smt(expr[1])} {to_smt(expr[2])})"
    if op == "mul":   return f"(bvmul {to_smt(expr[1])} {to_smt(expr[2])})"
    if op == "and":   return f"(bvand {to_smt(expr[1])} {to_smt(expr[2])})"
    if op == "or":    return f"(bvor {to_smt(expr[1])} {to_smt(expr[2])})"
    if op == "xor":   return f"(bvxor {to_smt(expr[1])} {to_smt(expr[2])})"
    if op == "lsl":   return f"(bvshl {to_smt(expr[1])} {to_smt(expr[2])})"
    if op == "lsr":   return f"(bvlshr {to_smt(expr[1])} {to_smt(expr[2])})"
    if op == "ashr":  return f"(bvashr {to_smt(expr[1])} {to_smt(expr[2])})"
    if op == "udiv":  return f"(bvudiv {to_smt(expr[1])} {to_smt(expr[2])})"
    if op == "urem":  return f"(bvurem {to_smt(expr[1])} {to_smt(expr[2])})"
    if op == "sdiv":  return f"(bvsdiv {to_smt(expr[1])} {to_smt(expr[2])})"
    if op == "madd":  return f"(bvadd (bvmul {to_smt(expr[1])} {to_smt(expr[2])}) {to_smt(expr[3])})"
    if op == "add_lsl":
        k = int(expr[3][1:])
        return f"(bvadd {to_smt(expr[1])} (bvshl {to_smt(expr[2])} (_ bv{k} 64)))"
    if op == "add_lsr":
        k = int(expr[3][1:])
        return f"(bvadd {to_smt(expr[1])} (bvlshr {to_smt(expr[2])} (_ bv{k} 64)))"
    if op == "smax":
        a, b = to_smt(expr[1]), to_smt(expr[2])
        return f"(ite (bvsge {a} {b}) {a} {b})"
    if op == "load":  return f"(select {to_smt(expr[1])} {to_smt(expr[2])})"
    if op == "store": return f"(store {to_smt(expr[1])} {to_smt(expr[2])} {to_smt(expr[3])})"
    raise ValueError(f"Unknown SMT op: {op}")


def z3_validate(orig, opt):
    vs, ms = set(), set()
    collect_syms(orig, vs, ms)
    collect_syms(opt, vs, ms)
    lines = ["(set-logic QF_ABV)"]
    for v in sorted(vs):
        lines.append(f"(declare-const {v} (_ BitVec 64))")
    for m in sorted(ms):
        lines.append(f"(declare-const {m} (Array (_ BitVec 64) (_ BitVec 64)))")
    lines.append(f"(assert (not (= {to_smt(orig)} {to_smt(opt)})))")
    lines.append("(check-sat)")
    lines.append("(get-model)")
    smt = "\n".join(lines) + "\n"

    t0 = time.perf_counter()
    p = subprocess.run([Z3_BIN, "-in"], input=smt, text=True, capture_output=True, check=False)
    dt_ms = (time.perf_counter() - t0) * 1000.0
    out_lines = [l.strip() for l in p.stdout.splitlines() if l.strip()]
    verdict = out_lines[0] if out_lines else "error"
    model = " ".join(out_lines[1:6]) if verdict == "sat" else ""
    return verdict, dt_ms, model


def fmt_aarch64(expr):
    op = expr[0]
    if op == "var": return expr[1]
    if op == "mem": return expr[1]
    if op == "const": return f"#{expr[1]}"
    if op == "add_lsl": return f"ADD({fmt_aarch64(expr[1])}, {fmt_aarch64(expr[2])}, LSL {expr[3]})"
    if op == "add_lsr": return f"ADD({fmt_aarch64(expr[1])}, {fmt_aarch64(expr[2])}, LSR {expr[3]})"
    if op == "madd":    return f"MADD({fmt_aarch64(expr[1])}, {fmt_aarch64(expr[2])}, {fmt_aarch64(expr[3])})"
    return f"{op.upper()}({', '.join(fmt_aarch64(c) if isinstance(c, tuple) else str(c) for c in expr[1:])})"


def run_benchmark(name, src_note, expr):
    t0 = time.perf_counter()
    eg = EGraph()
    root = eg.add_expr(expr)
    orig_cost = expr_cost(expr)
    iters = 0
    for it in range(1, 20):
        iters = it
        if not apply_rewrites(eg):
            break
    opt_cost, opt_expr = eg.extract(root)
    sat_ms = (time.perf_counter() - t0) * 1000.0
    n_classes = len(eg.classes)
    n_nodes = sum(len(s) for s in eg.classes.values())

    verdict, z3_ms, _ = z3_validate(expr, opt_expr)
    assert verdict == "unsat", f"Z3 FAILED to validate {name}: verdict={verdict}"

    print(f"\n[{name}] ({src_note})")
    print(f"  Input IR  (cost={orig_cost:2d} cyc): {fmt_aarch64(expr)}")
    print(f"  Extracted (cost={opt_cost:2d} cyc): {fmt_aarch64(opt_expr)}")
    print(f"  Speedup: {orig_cost / max(opt_cost, 1):.2f}x latency | "
          f"E-graph: {iters} iters, {n_classes} e-classes, {n_nodes} e-nodes ({sat_ms:.2f} ms) | "
          f"Z3 QF_ABV: {verdict.upper()} (PROVED bit-exact in {z3_ms:.2f} ms)")


def main():
    print("=" * 78)
    print("SVETS Prototype D: Effectful E-Graph + Z3 Translation-Validation Superoptimizer")
    print("=" * 78)

    # 1. Segel clip.malm: boxes-subtract residual box height cancellation
    run_benchmark(
        "clip_residual_height",
        "projects/segel/src/render/clip.malm",
        ("smax", ("const", 0),
         ("sub", ("add", ("var", "a_y"), ("var", "a_h")),
                 ("add", ("var", "a_y"), ("var", "i_h")))),
    )

    # 2. FNV-1a / strength reduction + MADD fusion (projects/malm/bench/fnv.malm)
    run_benchmark(
        "fnv_mul_madd_fusion",
        "projects/malm/bench/fnv.malm + MADD",
        ("add",
         ("mul", ("xor", ("var", "h"), ("and", ("var", "i"), ("const", 255))), ("const", 10)),
         ("var", "acc")),
    )

    # 3. ane-d pack.zig: H13 weight-plane slot permutation (groups=64 for N=1024)
    #    (plane % 16) * (64 / 16) + (plane / 16)
    run_benchmark(
        "aned_h13_plane_slot",
        "projects/ane-d/src/pack.zig:68",
        ("add",
         ("mul", ("urem", ("var", "plane"), ("const", 16)),
                 ("udiv", ("const", 64), ("const", 16))),
         ("udiv", ("var", "plane"), ("const", 16))),
    )

    # 4. j313_route.h: cpuperf_scaled 25% schedutil headroom (util + util / 4)
    run_benchmark(
        "j313_headroom_25pct",
        "desktop/build/j313-sched/src/j313_route.h:145",
        ("add",
         ("and", ("var", "u"), ("const", 1023)),
         ("udiv", ("and", ("var", "u"), ("const", 1023)), ("const", 4))),
    )

    # 5. Effectful &mut region: McCarthy store-load forwarding + dead-store elim
    #    Models clip.malm push! mutating (&mut Boxes).len twice and reloading
    run_benchmark(
        "effectful_mut_region",
        "projects/segel/src/render/clip.malm (&mut state edge)",
        ("load",
         ("store",
          ("store", ("mem", "m0"), ("var", "p_len"), ("var", "stale")),
          ("var", "p_len"),
          ("add", ("load", ("store", ("mem", "m0"), ("var", "p_len"), ("var", "x")), ("var", "p_len")),
                  ("const", 1))),
         ("var", "p_len")),
    )

    # 6. Negative Soundness Gate: Unsound Rewrite Rejection Test
    print("\n[negative_gate_unsound_sdiv] (Soundness check: sdiv(x, 2) -/-> ashr(x, 1))")
    bad_orig = ("sdiv", ("var", "x"), ("const", 2))
    bad_opt  = ("ashr", ("var", "x"), ("const", 1))
    verdict, z3_ms, model = z3_validate(bad_orig, bad_opt)
    assert verdict == "sat", "Expected Z3 to reject unsound sdiv->ashr rewrite!"
    print(f"  Candidate rewrite REJECTED by Z3 QF_ABV in {z3_ms:.2f} ms: verdict={verdict.upper()}")
    print(f"  Counterexample witness: {model}")


if __name__ == "__main__":
    main()
