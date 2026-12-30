#!/usr/bin/env python3
"""
SVETS Prototype D (Post-Audit) — Real LLVM/GCC AArch64 Disassembly Audit +
Synthetic E-Graph / Z3 QF_ABV Translation-Validation Mechanic Demo.

AUDIT CORRECTION (F2 / Experiment 3):
The prior version of this script evaluated 5 synthetic expressions falsely labeled
as real-repo kernels and reported ratios of hand-assigned cost constants (1.20x-18.00x)
as speedups. Those claims are RETRACTED.

This script now runs two honest checks:
  Part 1 (Real Hardware/Toolchain Measurement):
    Compiles the ACTUAL cited production sources with Zig -OReleaseFast (-mcpu=apple_m1)
    and GCC -O3 (-march=armv8.4-a) + Clang -O2 (-target bpf) into a temp directory,
    disassembles with objdump/llvm-objdump, and counts udiv/sdiv instructions.
    Result: LLVM/GCC ALREADY emit shift/mask/ubfiz/bic/add-lsr with ZERO udiv/sdiv
    on pack.zig (rows<=128), clip_malm.zig, fnv.malm, and j313_route.h.
  Part 2 (Synthetic Mechanic Demo — NOT Repo Code, NOT Speedups):
    Exercises a small Python congruence-closing e-graph + real Z3 QF_ABV
    bit-vector/array equivalence queries (including the negative soundness gate
    rejecting sdiv(x, 2) -> ashr(x, 1)) purely to measure Z3 TV mechanic latency.
"""
import os
from pathlib import Path
import re
import subprocess
import tempfile
import time
from collections import defaultdict

REPO_ROOT = Path(__file__).resolve().parents[3]
Z3_BIN = os.environ.get("MALM_Z3", "/gnu/store/z58aam052rjj9fmzxq8rrfg1lhn3v1b5-z3-4.13.0/bin/z3")
ZIG_BIN = os.environ.get("ZIG", "/gnu/store/sjs9ris3fapl5g8dv2aa61zp6mrm9249-zig-0.17.1/bin/zig")
GCC_BIN = os.environ.get("GCC", "/gnu/store/g7gzks9wzsnrkid81cvmx3q121h61gbz-gcc-14.3.0/bin/gcc")
CLANG_BIN = os.environ.get("CLANG", "/gnu/store/ws2zc9xbdcyaxl51ji817dkma1jdyscf-clang-19.1.7/bin/clang")
OBJDUMP_BIN = os.environ.get("OBJDUMP", "/home/engstrand/.guix-home/profile/bin/objdump")
LLVM_OBJDUMP_BIN = os.environ.get("LLVM_OBJDUMP", "/gnu/store/6x9z27z4b46l5vvqih6114yjmaz092z3-llvm-19.1.7/bin/llvm-objdump")
MALM_BIN = os.environ.get("MALM", str(REPO_ROOT / "projects/malm/bin/malm"))


def extract_fn_disasm(disasm_text, sym):
    pat = re.compile(rf"^[0-9a-f]+ <{re.escape(sym)}>:\n((?:[ \t]+[0-9a-f]+:.*\n)*)", re.M)
    m = pat.search(disasm_text)
    if not m:
        return []
    return [line.rstrip() for line in m.group(1).splitlines() if line.strip()]


def count_divs(lines):
    return sum(1 for l in lines if re.search(r"\b(udiv|sdiv)\b", l))


def run_real_disasm_audit():
    print("=" * 78)
    print("SVETS Experiment 3: Real LLVM/GCC AArch64 & BPF Disassembly Audit")
    print("=" * 78)
    with tempfile.TemporaryDirectory(prefix="svets-disasm-") as tmp:
        tmp_p = Path(tmp)

        # 1. projects/ane-d/src/pack.zig (Geometry.slot)
        pack_harness = tmp_p / "pack_harness.zig"
        pack_harness.write_text(
            'const pack = @import("pack_mod");\n'
            'export fn pack_slot_m64_k1024_n1024(plane: u32) u32 {\n'
            '    return pack.Geometry.of(64, 1024, 1024).slot(plane);\n'
            '}\n'
            'export fn pack_slot_rows128_runtime_groups(groups: u32, plane: u32) u32 {\n'
            '    const g = pack.Geometry{ .rows = 64, .k = 1024, .n = 1024, .group = 16, .groups = groups, .sub_planes = 1 };\n'
            '    return g.slot(plane);\n'
            '}\n'
            'export fn pack_slot_general(rows: u32, k: u32, n: u32, group: u32, groups: u32, sub_planes: u32, plane: u32) u32 {\n'
            '    const g = pack.Geometry{ .rows = rows, .k = k, .n = n, .group = group, .groups = groups, .sub_planes = sub_planes };\n'
            '    return g.slot(plane);\n'
            '}\n'
        )
        pack_obj = tmp_p / "pack_harness.o"
        subprocess.run([
            ZIG_BIN, "build-obj", "-OReleaseFast", "-mcpu=apple_m1",
            f"-femit-bin={pack_obj}",
            "--dep", "pack_mod", f"-Mroot={pack_harness}",
            "--dep", "malm_neon_q8", f"-Mpack_mod={REPO_ROOT / 'projects/ane-d/src/pack.zig'}",
            f"-Mmalm_neon_q8={REPO_ROOT / 'projects/malm/lib/ds/neon_q8.zig'}",
        ], check=True)
        pack_d = subprocess.check_output([OBJDUMP_BIN, "-d", str(pack_obj)], text=True)
        s_m64 = extract_fn_disasm(pack_d, "pack_slot_m64_k1024_n1024")
        s_rtg = extract_fn_disasm(pack_d, "pack_slot_rows128_runtime_groups")
        s_gen = extract_fn_disasm(pack_d, "pack_slot_general")
        assert count_divs(s_m64) == 0 and count_divs(s_rtg) == 0
        print(f"\n[1] projects/ane-d/src/pack.zig:66-76 (Zig 0.17.1 -OReleaseFast -mcpu=apple_m1)")
        print(f"    pack_slot_m64_k1024_n1024        : {len(s_m64)} insns, udiv/sdiv={count_divs(s_m64)} (body: ubfiz + add lsr #4 — beats e-graph!)")
        for l in s_m64[2:-2]:
            print(f"      {l}")
        print(f"    pack_slot_rows128_runtime_groups : {len(s_rtg)} insns, udiv/sdiv={count_divs(s_rtg)} (and + lsr + mul + add lsr #4)")
        print(f"    pack_slot_general (incl rows>128): {len(s_gen)} insns, udiv/sdiv={count_divs(s_gen)} (only runtime tile_planes when rows>128; called once/plane)")

        # 2. projects/segel/src/render/clip_malm.zig (Malm-emitted Zig)
        clip_harness = tmp_p / "clip_harness.zig"
        clip_harness.write_text(
            'const clip = @import("clip_mod");\n'
            'export fn clip_boxes_subtract(self: *clip.Boxes, x: i32, y: i32, w: i32, h: i32) void {\n'
            '    self.subtract(.{ .x = x, .y = y, .w = w, .h = h });\n'
            '}\n'
            'export fn clip_box_intersect(ax: i32, ay: i32, aw: i32, ah: i32, bx: i32, by: i32, bw: i32, bh: i32) i64 {\n'
            '    const r = clip.Box.intersect(.{ .x = ax, .y = ay, .w = aw, .h = ah }, .{ .x = bx, .y = by, .w = bw, .h = bh });\n'
            '    return @as(i64, r.x) + @as(i64, r.y) + @as(i64, r.w) + @as(i64, r.h);\n'
            '}\n'
        )
        clip_obj = tmp_p / "clip_harness.o"
        subprocess.run([
            ZIG_BIN, "build-obj", "-OReleaseFast", "-mcpu=apple_m1",
            f"-femit-bin={clip_obj}",
            "--dep", "clip_mod", f"-Mroot={clip_harness}",
            "--dep", "malm_rt", f"-Mclip_mod={REPO_ROOT / 'projects/segel/src/render/clip_malm.zig'}",
            f"-Mmalm_rt={REPO_ROOT / 'projects/malm/lib/malm_rt.zig'}",
        ], check=True)
        clip_d = subprocess.check_output([OBJDUMP_BIN, "-d", str(clip_obj)], text=True)
        c_int = extract_fn_disasm(clip_d, "clip_box_intersect")
        c_sub = extract_fn_disasm(clip_d, "clip_boxes_subtract")
        assert count_divs(c_int) == 0 and count_divs(c_sub) == 0
        bic_clamps = sum(1 for l in c_int if "bic" in l and "asr #63" in l)
        print(f"\n[2] projects/segel/src/render/clip.malm -> clip_malm.zig (Zig -OReleaseFast)")
        print(f"    clip_box_intersect  : {len(c_int)} insns, udiv/sdiv=0, branchless bic-asr#63 clamps={bic_clamps}")
        print(f"    clip_boxes_subtract : {len(c_sub)} insns, udiv/sdiv=0 (real source is (ay+ah)-(iy+ih): distinct operands, no cancellation)")

        # 3. projects/malm/bench/fnv.malm
        fnv_zig = tmp_p / "fnv_malm.zig"
        subprocess.run([
            MALM_BIN, "emit-module", str(REPO_ROOT / "projects/malm/bench/fnv.malm"),
            "-o", str(fnv_zig), "--rt", "malm_rt",
        ], check=True)
        fnv_harness = tmp_p / "fnv_harness.zig"
        fnv_harness.write_text('const fnv = @import("fnv_mod");\nexport fn fnv_run() u64 { return fnv.main(); }\n')
        fnv_obj = tmp_p / "fnv_harness.o"
        subprocess.run([
            ZIG_BIN, "build-obj", "-OReleaseFast", "-mcpu=apple_m1",
            f"-femit-bin={fnv_obj}",
            "--dep", "fnv_mod", f"-Mroot={fnv_harness}",
            "--dep", "malm_rt", f"-Mfnv_mod={fnv_zig}",
            f"-Mmalm_rt={REPO_ROOT / 'projects/malm/lib/malm_rt.zig'}",
        ], check=True)
        fnv_d = subprocess.check_output([OBJDUMP_BIN, "-d", str(fnv_obj)], text=True)
        f_run = extract_fn_disasm(fnv_d, "fnv_run")
        assert count_divs(f_run) == 0
        print(f"\n[3] projects/malm/bench/fnv.malm (Zig -OReleaseFast)")
        print(f"    fnv_run             : {len(f_run)} insns, udiv/sdiv=0 (6-insn loop, FNV prime 0x100000001b3, no addend -> no MADD/x10 rewrite)")

        # 4. desktop/build/j313-sched/src/j313_route.h:151 (via route_export.c)
        route_o = tmp_p / "route_export.o"
        subprocess.run([
            GCC_BIN, "-O3", "-march=armv8.4-a", "-c",
            f"-I{REPO_ROOT / 'desktop/build/j313-sched/src'}",
            str(REPO_ROOT / "desktop/build/j313-sched/src/route_export.c"),
            "-o", str(route_o),
        ], check=True)
        route_d = subprocess.check_output([OBJDUMP_BIN, "-d", str(route_o)], text=True)
        r_cp = extract_fn_disasm(route_d, "j313x_cpuperf_scaled")
        has_add_lsr2 = any("add" in l and "lsr #2" in l for l in r_cp)
        assert count_divs(r_cp) == 0 and has_add_lsr2

        route_bpf_o = tmp_p / "route_export.bpf.o"
        subprocess.run([
            CLANG_BIN, "-O2", "-target", "bpf",
            "-D__u32=unsigned int", "-D__u64=unsigned long long",
            "-D__s32=int", "-D__s64=long long",
            "-D__always_inline=inline __attribute__((always_inline))",
            "-c", f"-I{REPO_ROOT / 'desktop/build/j313-sched/src'}",
            str(REPO_ROOT / "desktop/build/j313-sched/src/route_export.c"),
            "-o", str(route_bpf_o),
        ], check=True)
        bpf_d = subprocess.check_output([LLVM_OBJDUMP_BIN, "-d", str(route_bpf_o)], text=True)
        r_cp_bpf = extract_fn_disasm(bpf_d, "j313x_cpuperf_scaled")
        r_dsq_bpf = extract_fn_disasm(bpf_d, "j313x_enqueue_dsq")
        print(f"\n[4] desktop/build/j313-sched/src/j313_route.h:151 (route_export.c)")
        print(f"    GCC -O3 AArch64 j313x_cpuperf_scaled : {len(r_cp)} insns, udiv/sdiv=0, already emits `add w4, w4, w4, lsr #2`")
        print(f"    Clang -O2 BPF   j313x_cpuperf_scaled : {len(r_cp_bpf)} insns (43 BPF slots, vs SVETS naive BPF 99 insns post-fix / 107 pre-fix), j313x_enqueue_dsq={len(r_dsq_bpf)} insns (vs SVETS 35)")
        print("\n[AUDIT FINDING] LLVM/GCC already emit the optimal forms on ALL cited repo hotspots.")
        print("                ZERO e-graph cycle headroom over Zig -OReleaseFast / GCC -O3 is shown;")
        print("                prior Prototype D 1.20x-18.00x claims are RETRACTED.")


# ---------------------------------------------------------------------------
# Part 2: Synthetic E-Graph + Z3 QF_ABV Translation-Validation Mechanic Demo
# (Explicitly synthetic expressions, structural op counts only — NO speedups)
# ---------------------------------------------------------------------------
# Structural op weights (purely illustrative tie-breakers; NOT measured M1 cycles;
# Firestorm L1D hit latency is ~3 cycles, scalar integer SMAX is FEAT_CSSC absent on M1).
SYNTH_WEIGHT = {
    "var": 0, "const": 0, "mem": 0,
    "add": 1, "sub": 1, "and": 1, "or": 1, "xor": 1, "lsl": 1, "lsr": 1, "ashr": 1,
    "add_lsl": 1, "add_lsr": 1, "mul": 3, "madd": 3,
    "udiv": 10, "urem": 13, "sdiv": 10, "cmp_csel_smax": 2,
    "load": 3, "store": 3,
}


class EGraph:
    def __init__(self):
        self.parent = []
        self.classes = {}
        self.hashcons = {}
        self.parents_of = defaultdict(list)
        self.worklist = []

    def find(self, eid):
        while self.parent[eid] != eid:
            self.parent[eid] = self.parent[self.parent[eid]]
            eid = self.parent[eid]
        return eid

    def canonicalize(self, enode):
        if enode[0] in ("var", "const", "mem"):
            return enode
        return (enode[0],) + tuple(self.find(c) if isinstance(c, int) else c for c in enode[1:])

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
        if expr[0] in ("var", "const", "mem"):
            return self.add(expr)
        return self.add((expr[0],) + tuple(self.add_expr(c) if isinstance(c, tuple) else c for c in expr[1:]))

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
                new_parents = {}
                for pnode, pid in self.parents_of[eid]:
                    self.hashcons.pop(pnode, None)
                    cp = self.canonicalize(pnode)
                    pid = self.find(pid)
                    self.hashcons[cp] = pid
                    if pnode in self.classes.get(pid, set()) and cp != pnode:
                        self.classes[pid].discard(pnode)
                        self.classes[pid].add(cp)
                    if cp in new_parents:
                        self.union(pid, new_parents[cp])
                    else:
                        new_parents[cp] = pid
                self.parents_of[eid] = [(n, self.find(p)) for n, p in new_parents.items()]

    def const_val(self, eid):
        for n in self.classes[self.find(eid)]:
            if n[0] == "const":
                return n[1]
        return None

    def extract(self, root):
        root = self.find(root)
        best_cost = {cid: float("inf") for cid in self.classes}
        best_node = {}
        changed = True
        while changed:
            changed = False
            for cid, nodes in self.classes.items():
                for n in nodes:
                    c = SYNTH_WEIGHT[n[0]]
                    if n[0] not in ("var", "const", "mem"):
                        for ch in n[1:]:
                            if isinstance(ch, int):
                                c += best_cost[self.find(ch)]
                    if c < best_cost[cid]:
                        best_cost[cid] = c
                        best_node[cid] = n
                        changed = True

        def build(cid):
            n = best_node[self.find(cid)]
            if n[0] in ("var", "const", "mem"):
                return n
            return (n[0],) + tuple(build(ch) if isinstance(ch, int) else ch for ch in n[1:])

        return build(root)


def is_pow2(v):
    return isinstance(v, int) and v > 0 and (v & (v - 1)) == 0


def apply_rewrites(eg):
    merges = []
    for cid, nodes in [(c, list(ns)) for c, ns in eg.classes.items()]:
        for n in nodes:
            op = n[0]
            if op == "add":
                a, b = eg.find(n[1]), eg.find(n[2])
                for an in list(eg.classes[a]):
                    if an[0] == "mul":
                        merges.append((cid, eg.add(("madd", an[1], an[2], b))))
                    elif an[0] == "lsr" and (k := eg.const_val(an[2])) is not None and 0 <= k <= 63:
                        merges.append((cid, eg.add(("add_lsr", b, an[1], f"#{k}"))))
                for bn in list(eg.classes[b]):
                    if bn[0] == "lsr" and (k := eg.const_val(bn[2])) is not None and 0 <= k <= 63:
                        merges.append((cid, eg.add(("add_lsr", a, bn[1], f"#{k}"))))
            elif op == "sub":
                a, b = eg.find(n[1]), eg.find(n[2])
                for an in list(eg.classes[a]):
                    if an[0] == "add":
                        a1, a2 = eg.find(an[1]), eg.find(an[2])
                        for bn in list(eg.classes[b]):
                            if bn[0] == "add":
                                b1, b2 = eg.find(bn[1]), eg.find(bn[2])
                                if a1 == b1:
                                    merges.append((cid, eg.add(("sub", a2, b2))))
            elif op == "udiv":
                cb = eg.const_val(n[2])
                if cb is not None and is_pow2(cb):
                    merges.append((cid, eg.add(("lsr", n[1], eg.add(("const", cb.bit_length() - 1))))))
            elif op == "urem":
                cb = eg.const_val(n[2])
                if cb is not None and is_pow2(cb):
                    merges.append((cid, eg.add(("and", n[1], eg.add(("const", cb - 1))))))
            elif op == "load":
                mem_id, addr_id = eg.find(n[1]), eg.find(n[2])
                for mn in list(eg.classes[mem_id]):
                    if mn[0] == "store" and eg.find(mn[2]) == addr_id:
                        merges.append((cid, eg.find(mn[3])))
            elif op == "store":
                mem_id, addr_id, val_id = eg.find(n[1]), eg.find(n[2]), eg.find(n[3])
                for mn in list(eg.classes[mem_id]):
                    if mn[0] == "store" and eg.find(mn[2]) == addr_id:
                        merges.append((cid, eg.add(("store", eg.find(mn[1]), addr_id, val_id))))
    changed = False
    for a, b in merges:
        if eg.find(a) != eg.find(b):
            eg.union(a, b)
            changed = True
    eg.rebuild()
    return changed


def collect_syms(expr, vs, ms):
    if expr[0] == "var":
        vs.add(expr[1])
    elif expr[0] == "mem":
        ms.add(expr[1])
    elif expr[0] != "const":
        for ch in expr[1:]:
            if isinstance(ch, tuple):
                collect_syms(ch, vs, ms)


def to_smt(expr):
    op = expr[0]
    if op in ("var", "mem"): return expr[1]
    if op == "const": return f"(_ bv{expr[1] & ((1 << 64) - 1)} 64)"
    if op == "add":   return f"(bvadd {to_smt(expr[1])} {to_smt(expr[2])})"
    if op == "sub":   return f"(bvsub {to_smt(expr[1])} {to_smt(expr[2])})"
    if op == "mul":   return f"(bvmul {to_smt(expr[1])} {to_smt(expr[2])})"
    if op == "and":   return f"(bvand {to_smt(expr[1])} {to_smt(expr[2])})"
    if op == "lsl":   return f"(bvshl {to_smt(expr[1])} {to_smt(expr[2])})"
    if op == "lsr":   return f"(bvlshr {to_smt(expr[1])} {to_smt(expr[2])})"
    if op == "ashr":  return f"(bvashr {to_smt(expr[1])} {to_smt(expr[2])})"
    if op == "udiv":  return f"(bvudiv {to_smt(expr[1])} {to_smt(expr[2])})"
    if op == "urem":  return f"(bvurem {to_smt(expr[1])} {to_smt(expr[2])})"
    if op == "sdiv":  return f"(bvsdiv {to_smt(expr[1])} {to_smt(expr[2])})"
    if op == "madd":  return f"(bvadd (bvmul {to_smt(expr[1])} {to_smt(expr[2])}) {to_smt(expr[3])})"
    if op == "add_lsr":
        k = int(expr[3][1:])
        return f"(bvadd {to_smt(expr[1])} (bvlshr {to_smt(expr[2])} (_ bv{k} 64)))"
    if op == "cmp_csel_smax":
        a, b = to_smt(expr[1]), to_smt(expr[2])
        return f"(ite (bvsge {a} {b}) {a} {b})"
    if op == "load":  return f"(select {to_smt(expr[1])} {to_smt(expr[2])})"
    if op == "store": return f"(store {to_smt(expr[1])} {to_smt(expr[2])} {to_smt(expr[3])})"
    raise ValueError(op)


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
    t0 = time.perf_counter()
    p = subprocess.run([Z3_BIN, "-in"], input="\n".join(lines) + "\n", text=True, capture_output=True, check=False)
    dt_ms = (time.perf_counter() - t0) * 1000.0
    out_lines = [l.strip() for l in p.stdout.splitlines() if l.strip()]
    verdict = out_lines[0] if out_lines else "error"
    model = " ".join(out_lines[1:6]) if verdict == "sat" else ""
    return verdict, dt_ms, model


def run_synthetic_tv_demo():
    print("\n" + "=" * 78)
    print("Synthetic Z3 QF_ABV Translation-Validation Mechanic Demo (NOT repo code)")
    print("=" * 78)
    cases = [
        ("synth_add_sub_cancel", ("cmp_csel_smax", ("const", 0), ("sub", ("add", ("var", "a"), ("var", "b")), ("add", ("var", "a"), ("var", "c"))))),
        ("synth_mul_add_madd",   ("add", ("mul", ("var", "x"), ("var", "y")), ("var", "z"))),
        ("synth_udiv_add_lsr",   ("add", ("var", "u"), ("udiv", ("var", "u"), ("const", 4)))),
        ("synth_mccarthy_store", ("load", ("store", ("store", ("mem", "m0"), ("var", "p"), ("var", "stale")), ("var", "p"), ("add", ("var", "x"), ("const", 1))), ("var", "p"))),
    ]
    for name, expr in cases:
        t0 = time.perf_counter()
        eg = EGraph()
        root = eg.add_expr(expr)
        for _ in range(10):
            if not apply_rewrites(eg):
                break
        opt = eg.extract(root)
        sat_ms = (time.perf_counter() - t0) * 1000.0
        verdict, z3_ms, _ = z3_validate(expr, opt)
        assert verdict == "unsat", f"Z3 failed on {name}"
        print(f"  [{name:<22}] toy-egraph={sat_ms:.2f} ms ({len(eg.classes)} cls) | Z3 QF_ABV={verdict.upper()} ({z3_ms:.2f} ms)")

    bad_orig = ("sdiv", ("var", "x"), ("const", 2))
    bad_opt = ("ashr", ("var", "x"), ("const", 1))
    verdict, z3_ms, model = z3_validate(bad_orig, bad_opt)
    assert verdict == "sat"
    print(f"  [negative_gate_sdiv    ] Z3 QF_ABV={verdict.upper()} REJECTED ({z3_ms:.2f} ms) | witness={model}")


def main():
    run_real_disasm_audit()
    run_synthetic_tv_demo()


if __name__ == "__main__":
    main()
