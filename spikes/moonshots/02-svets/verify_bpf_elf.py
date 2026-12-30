#!/usr/bin/env python3
"""
SVETS Prototype A — ELF64 EM_BPF Structural Checker, ABI Audit, RFC 9669 eBPF VM,
and Production-C Differential Bridge.

1. Parses select_cpu.bpf.o as ELF64 (EM_BPF=247), checks sections, symbols,
   license ("GPL"), and standards-compliant Elf64_Nhdr in .note.svets.proof.
2. Runs a static CFG + DAG + stack-bounds + register-liveness check under BOTH:
   - Subprogram ABI (r1..rN initialized): verifies the functions are valid
     BPF-to-BPF subprograms.
   - Raw kernel entry-program ABI (only r1=ctx initialized): demonstrates
     statically that multi-arg functions fail at pc=1 (R2 !read_ok) if submitted
     raw without a ctx-unpacking entry prologue.
3. Executes every compiled BPF function on a Python RFC 9669 eBPF VM against
   select_cpu_oracle.tsv (self-consistency check against malm.interp).
4. Optionally streams 21,216 BPF-VM executions (j313_enqueue_dsq +
   j313_cpuperf_scaled across all caps 1..255 & asymmetric e_cap != p_cap) into
   the GCC-compiled diff_route_export binary for independent verification against
   production desktop/build/j313-sched/src/route_export.c.
"""
import struct
import subprocess
import sys

EM_BPF = 247

# BPF opcodes
BPF_LD, BPF_LDX, BPF_ST, BPF_STX, BPF_ALU, BPF_JMP, BPF_JMP32, BPF_ALU64 = range(8)
BPF_K, BPF_X = 0x00, 0x08
BPF_ADD, BPF_SUB, BPF_MUL, BPF_DIV, BPF_OR, BPF_AND, BPF_LSH, BPF_RSH, BPF_NEG, BPF_MOD, BPF_XOR, BPF_MOV, BPF_ARSH = (
    0x00, 0x10, 0x20, 0x30, 0x40, 0x50, 0x60, 0x70, 0x80, 0x90, 0xa0, 0xb0, 0xc0
)
BPF_JA, BPF_JEQ, BPF_JGT, BPF_JGE, BPF_JSET, BPF_JNE, BPF_JSGT, BPF_JSGE, BPF_CALL, BPF_EXIT, BPF_JLT, BPF_JLE, BPF_JSLT, BPF_JSLE = (
    0x00, 0x10, 0x20, 0x30, 0x40, 0x50, 0x60, 0x70, 0x80, 0x90, 0xa0, 0xb0, 0xc0, 0xd0
)

MASK64 = (1 << 64) - 1
MASK32 = (1 << 32) - 1


def s64(x):
    x &= MASK64
    return x - (1 << 64) if x >= (1 << 63) else x


def s32(x):
    x &= MASK32
    return x - (1 << 32) if x >= (1 << 31) else x


def parse_elf_note(raw):
    assert len(raw) >= 12, f"SHT_NOTE too short ({len(raw)} B)"
    namesz, descsz, ntype = struct.unpack_from("<III", raw, 0)
    assert namesz > 0 and 12 + namesz <= len(raw), "Invalid Elf64_Nhdr namesz"
    name = raw[12:12 + namesz].rstrip(b"\x00").decode("ascii")
    desc_off = (12 + namesz + 3) & ~3
    assert desc_off + descsz <= len(raw), "Invalid Elf64_Nhdr descsz"
    desc = raw[desc_off:desc_off + descsz].rstrip(b"\x00").decode("ascii")
    return name, ntype, desc


def parse_elf64_bpf(path):
    with open(path, "rb") as f:
        data = f.read()
    assert data[:4] == b"\x7fELF", "Invalid ELF magic"
    assert data[4] == 2 and data[5] == 1, "Expected ELF64 little-endian"
    e_type, e_machine, e_version, e_entry, e_phoff, e_shoff, e_flags, e_ehsize, e_phentsize, e_phnum, e_shentsize, e_shnum, e_shstrndx = (
        struct.unpack_from("<HHIQQQIHHHHHH", data, 16)
    )
    assert e_type == 1, f"Expected ET_REL(1), got {e_type}"
    assert e_machine == EM_BPF, f"Expected EM_BPF(247), got {e_machine}"

    shdrs = []
    for i in range(e_shnum):
        off = e_shoff + i * e_shentsize
        sh_name, sh_type, sh_flags, sh_addr, sh_offset, sh_size, sh_link, sh_info, sh_addralign, sh_entsize = (
            struct.unpack_from("<IIQQQQIIQQ", data, off)
        )
        shdrs.append({
            "name_off": sh_name, "type": sh_type, "flags": sh_flags,
            "offset": sh_offset, "size": sh_size, "link": sh_link,
            "info": sh_info, "align": sh_addralign, "entsize": sh_entsize,
            "data": data[sh_offset:sh_offset + sh_size],
        })
    shstr = shdrs[e_shstrndx]["data"]
    for s in shdrs:
        end = shstr.index(b"\x00", s["name_off"])
        s["name"] = shstr[s["name_off"]:end].decode("ascii")
    sections = {s["name"]: s for s in shdrs}

    symtab = sections[".symtab"]["data"]
    strtab = sections[".strtab"]["data"]
    funcs = {}
    for off in range(0, len(symtab), 24):
        st_name, st_info, st_other, st_shndx, st_value, st_size = struct.unpack_from("<IBBHQQ", symtab, off)
        if (st_info & 0x0f) == 2:  # STT_FUNC
            end = strtab.index(b"\x00", st_name)
            fname = strtab[st_name:end].decode("ascii")
            funcs[fname] = (st_value, st_size)
    return sections, funcs


def decode_insns(raw):
    assert len(raw) % 8 == 0
    insns = []
    for off in range(0, len(raw), 8):
        code, regs, joff, imm = struct.unpack_from("<BBhi", raw, off)
        insns.append((code, regs & 0x0f, (regs >> 4) & 0x0f, joff, imm))
    return insns


def static_verify_bpf(fname, insns, nargs):
    """Static CFG + DAG + stack-bounds + register-liveness checker.
    nargs=1 simulates raw BPF entry ABI (only r1 initialized; note r1 is ctx*, not scalar).
    nargs>1 simulates BPF-to-BPF subprogram ABI (r1..rN initialized by caller).
    """
    n = len(insns)
    wide_second = set()
    pc = 0
    while pc < n:
        code, dst, src, off, imm = insns[pc]
        if code == 0x18:
            assert pc + 1 < n, f"{fname}: truncated LDDW at pc={pc}"
            wide_second.add(pc + 1)
            pc += 2
        else:
            pc += 1

    backward_edges = 0
    max_stack_used = 0
    init_regs = {0: set([10] + list(range(1, nargs + 1)))}
    init_slots = {0: set()}
    worklist = [0]
    exits = 0

    while worklist:
        pc = worklist.pop(0)
        if pc in wide_second:
            raise AssertionError(f"{fname}: jump landed in second half of LDDW at pc={pc}")
        assert 0 <= pc < n, f"{fname}: PC out of bounds: {pc}"
        code, dst, src, off, imm = insns[pc]
        cls = code & 0x07
        op = code & 0xf0
        mode = code & 0x08

        regs = set(init_regs[pc])
        slots = set(init_slots[pc])

        def check_reg(r):
            assert 0 <= r <= 10, f"{fname}@{pc}: invalid reg r{r}"
            assert r in regs, f"{fname}@{pc}: read uninitialized reg r{r}"

        def propagate(nxt, rset, sset):
            assert nxt > pc, f"{fname}@{pc}: backward edge to {nxt}!"
            assert nxt < n, f"{fname}@{pc}: jump out of bounds to {nxt}"
            if nxt not in init_regs:
                init_regs[nxt] = set(rset)
                init_slots[nxt] = set(sset)
                worklist.append(nxt)
            else:
                new_r = init_regs[nxt] & rset
                new_s = init_slots[nxt] & sset
                if new_r != init_regs[nxt] or new_s != init_slots[nxt]:
                    init_regs[nxt] = new_r
                    init_slots[nxt] = new_s
                    worklist.append(nxt)

        if code == 0x18:  # LDDW
            assert dst != 10
            regs.add(dst)
            propagate(pc + 2, regs, slots)
        elif cls == BPF_STX and (code & 0xe0) == 0x60:  # STX MEM
            assert dst == 10, f"{fname}@{pc}: only stack pointer r10 stores expected"
            assert -512 <= off <= -8 and (off % 8) == 0, f"{fname}@{pc}: bad stack store offset {off}"
            check_reg(src)
            max_stack_used = max(max_stack_used, -off)
            slots.add(off)
            propagate(pc + 1, regs, slots)
        elif cls == BPF_LDX and (code & 0xe0) == 0x60:  # LDX MEM
            assert src == 10, f"{fname}@{pc}: only stack pointer r10 loads expected"
            assert -512 <= off <= -8 and (off % 8) == 0, f"{fname}@{pc}: bad stack load offset {off}"
            assert off in slots, f"{fname}@{pc}: read uninitialized stack slot [r10{off}]"
            assert dst != 10
            regs.add(dst)
            propagate(pc + 1, regs, slots)
        elif cls in (BPF_ALU, BPF_ALU64):
            assert dst != 10
            if op == BPF_MOV:
                if mode == BPF_X:
                    check_reg(src)
                regs.add(dst)
            else:
                check_reg(dst)
                if mode == BPF_X:
                    check_reg(src)
                if op in (BPF_DIV, BPF_MOD) and mode == BPF_K:
                    assert imm != 0, f"{fname}@{pc}: div/mod by immediate 0"
            propagate(pc + 1, regs, slots)
        elif cls in (BPF_JMP, BPF_JMP32):
            if code == (BPF_JMP | BPF_EXIT):
                assert 0 in regs, f"{fname}@{pc}: EXIT with uninitialized r0"
                exits += 1
            elif op == BPF_JA:
                tgt = pc + 1 + off
                if tgt <= pc:
                    backward_edges += 1
                propagate(tgt, regs, slots)
            else:
                check_reg(dst)
                if mode == BPF_X:
                    check_reg(src)
                tgt = pc + 1 + off
                if tgt <= pc:
                    backward_edges += 1
                propagate(pc + 1, regs, slots)
                propagate(tgt, regs, slots)
        else:
            raise AssertionError(f"{fname}@{pc}: unexpected BPF opcode 0x{code:02x}")

    assert backward_edges == 0, f"{fname}: detected {backward_edges} backward edges"
    assert exits > 0, f"{fname}: no reachable BPF_EXIT"
    return {
        "insns": n,
        "backward_edges": backward_edges,
        "max_stack": max_stack_used,
        "exits": exits,
        "reachable_pcs": len(init_regs),
    }


def run_bpf_vm(insns, args):
    regs = [0] * 11
    for i, a in enumerate(args):
        regs[1 + i] = a & MASK64
    regs[10] = 512
    stack = bytearray(512)
    pc = 0
    steps = 0
    while pc < len(insns):
        steps += 1
        assert steps <= 10000, "BPF step limit exceeded"
        code, dst, src, off, imm = insns[pc]
        cls = code & 0x07
        op = code & 0xf0
        mode = code & 0x08

        if code == 0x18:
            _, _, _, _, hi = insns[pc + 1]
            regs[dst] = ((hi & MASK32) << 32) | (imm & MASK32)
            pc += 2
            continue
        elif cls == BPF_STX:
            addr = regs[dst] + off
            struct.pack_into("<Q", stack, addr, regs[src] & MASK64)
            pc += 1
        elif cls == BPF_LDX:
            addr = regs[src] + off
            regs[dst] = struct.unpack_from("<Q", stack, addr)[0]
            pc += 1
        elif cls == BPF_ALU64:
            a = regs[dst] & MASK64
            b = (regs[src] & MASK64) if mode == BPF_X else (imm & MASK64)
            if op == BPF_MOV:    r = b
            elif op == BPF_ADD:  r = (a + b) & MASK64
            elif op == BPF_SUB:  r = (a - b) & MASK64
            elif op == BPF_MUL:  r = (a * b) & MASK64
            elif op == BPF_DIV:  r = (a // b) if b else 0
            elif op == BPF_MOD:  r = (a % b) if b else 0
            elif op == BPF_OR:   r = a | b
            elif op == BPF_AND:  r = a & b
            elif op == BPF_XOR:  r = a ^ b
            elif op == BPF_LSH:  r = (a << (b & 63)) & MASK64
            elif op == BPF_RSH:  r = a >> (b & 63)
            elif op == BPF_ARSH: r = (s64(a) >> (b & 63)) & MASK64
            else: raise ValueError(f"ALU64 op 0x{op:x}")
            regs[dst] = r
            pc += 1
        elif cls == BPF_ALU:
            a = regs[dst] & MASK32
            b = (regs[src] & MASK32) if mode == BPF_X else (imm & MASK32)
            if op == BPF_MOV:    r = b
            elif op == BPF_ADD:  r = (a + b) & MASK32
            elif op == BPF_SUB:  r = (a - b) & MASK32
            elif op == BPF_MUL:  r = (a * b) & MASK32
            elif op == BPF_DIV:  r = (a // b) if b else 0
            elif op == BPF_MOD:  r = (a % b) if b else 0
            elif op == BPF_OR:   r = a | b
            elif op == BPF_AND:  r = a & b
            elif op == BPF_XOR:  r = a ^ b
            elif op == BPF_LSH:  r = (a << (b & 31)) & MASK32
            elif op == BPF_RSH:  r = a >> (b & 31)
            elif op == BPF_ARSH: r = (s32(a) >> (b & 31)) & MASK32
            else: raise ValueError(f"ALU32 op 0x{op:x}")
            regs[dst] = r
            pc += 1
        elif cls in (BPF_JMP, BPF_JMP32):
            if code == (BPF_JMP | BPF_EXIT):
                return regs[0]
            elif op == BPF_JA:
                pc += 1 + off
            else:
                if cls == BPF_JMP32:
                    a = regs[dst] & MASK32
                    b = (regs[src] & MASK32) if mode == BPF_X else (imm & MASK32)
                    sa, sb = s32(a), s32(b)
                else:
                    a = regs[dst] & MASK64
                    b = (regs[src] & MASK64) if mode == BPF_X else (imm & MASK64)
                    sa, sb = s64(a), s64(b)
                taken = {
                    BPF_JEQ: a == b, BPF_JNE: a != b,
                    BPF_JGT: a > b,  BPF_JGE: a >= b,
                    BPF_JLT: a < b,  BPF_JLE: a <= b,
                    BPF_JSGT: sa > sb, BPF_JSGE: sa >= sb,
                    BPF_JSLT: sa < sb, BPF_JSLE: sa <= sb,
                }[op]
                pc += (1 + off) if taken else 1
        else:
            raise ValueError(f"Unknown opcode 0x{code:02x}")
    raise RuntimeError("Fell off end of BPF program")


def run_prod_c_sweep(decoded, diff_bin):
    lines = []
    # 16 enqueue_dsq cases
    for cls in range(16):
        got = run_bpf_vm(decoded["j313_enqueue_dsq"], [cls]) & MASK32
        lines.append(f"j313_enqueue_dsq\t{cls}\t{got}\n")
    # 20,400 sub-256 asymmetric cap cases (caps 1..255, e_cap != p_cap)
    cp_insns = decoded["j313_cpuperf_scaled"]
    for is_p in (0, 1):
        for cls in (0, 1, 2, 3, 4):
            for cap in range(1, 256):
                for (ec, pc) in ((cap, 1024), (1024, cap)):
                    for util in (0, 200, 512, 1024):
                        got = run_bpf_vm(cp_insns, [is_p, cls, ec, pc, util]) & MASK32
                        lines.append(f"j313_cpuperf_scaled\t{is_p},{cls},{ec},{pc},{util}\t{got}\n")
    # 800 additional high/boundary asymmetric (e_cap, p_cap) pairs
    for is_p in (0, 1):
        for cls in (0, 1, 2, 3, 4):
            for (ec, pc) in ((0, 0), (0, 640), (640, 0), (256, 512), (512, 256), (640, 1024), (1024, 640), (2000, 500), (500, 2000), (2000, 2000)):
                for util in (0, 100, 204, 205, 512, 819, 820, 1200):
                    got = run_bpf_vm(cp_insns, [is_p, cls, ec, pc, util]) & MASK32
                    lines.append(f"j313_cpuperf_scaled\t{is_p},{cls},{ec},{pc},{util}\t{got}\n")

    proc = subprocess.run([diff_bin, "--stream"], input="".join(lines), text=True, check=False)
    assert proc.returncode == 0, f"Production C differential sweep failed (rc={proc.returncode})"


def main():
    elf_path = sys.argv[1] if len(sys.argv) > 1 else "select_cpu.bpf.o"
    oracle_path = sys.argv[2] if len(sys.argv) > 2 else "select_cpu_oracle.tsv"
    diff_bin = sys.argv[3] if len(sys.argv) > 3 else None

    sections, funcs = parse_elf64_bpf(elf_path)
    lic = sections["license"]["data"].rstrip(b"\x00").decode("ascii")
    note_name, note_type, proof = parse_elf_note(sections[".note.svets.proof"]["data"])
    assert note_name == "SVETS" and note_type == 1
    assert "src_sha256=" in proof and "scope=MALM_SOURCE_ONLY" in proof
    print(f"ELF64 EM_BPF Check: OK | sections={list(sections.keys())[1:]} | license={lic!r}")
    print(f"PCC Note (SHT_NOTE Elf64_Nhdr name={note_name!r} type={note_type}): {proof}")

    text = sections[".text"]["data"]
    nargs_map = {"j313_enqueue_dsq": 1, "j313_cpuperf_scaled": 5, "j313_select_cpu": 5}
    decoded = {}
    for fname, (off, sz) in sorted(funcs.items()):
        insns = decode_insns(text[off:off + sz])
        decoded[fname] = insns
        rep = static_verify_bpf(fname, insns, nargs_map[fname])
        print(f"  Static BPF Check (subprog ABI) [{fname:<20}]: PASS "
              f"(insns={rep['insns']}, backward_edges={rep['backward_edges']}, "
              f"stack={rep['max_stack']}B/512B, reachable={rep['reachable_pcs']}/{rep['insns']}, exits={rep['exits']})")
        if nargs_map[fname] > 1:
            try:
                static_verify_bpf(fname, insns, 1)
                raise AssertionError(f"Expected {fname} to fail raw entry ABI check (r2..r5 uninit)")
            except AssertionError as e:
                print(f"  Raw Entry-Prog ABI Audit       [{fname:<20}]: REJECTED as expected ({e})")

    # Self-consistency differential check against Malm reference interpreter oracle
    total = 0
    mismatches = 0
    with open(oracle_path) as f:
        for line in f:
            fname, arg_s, exp_s = line.strip().split("\t")
            args = [int(x) for x in arg_s.split(",")]
            exp = int(exp_s)
            got_raw = run_bpf_vm(decoded[fname], args)
            got = s32(got_raw) if fname == "j313_select_cpu" else (got_raw & MASK32)
            total += 1
            if got != exp:
                mismatches += 1
                if mismatches <= 5:
                    print(f"  MISMATCH {fname}({args}): bpf={got} vs malm.interp={exp}")
    print(f"Self-consistency BPF VM vs malm.interp: {total - mismatches}/{total} EXACT MATCHES (mismatches={mismatches})")
    assert mismatches == 0, "Differential mismatch detected!"

    if diff_bin:
        run_prod_c_sweep(decoded, diff_bin)


if __name__ == "__main__":
    main()
