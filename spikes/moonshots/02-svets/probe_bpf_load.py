#!/usr/bin/env python3
"""
SVETS Prototype A — Experiment 1: Kernel bpf(BPF_PROG_LOAD) Verifier Probe.

Calls the real Linux bpf(2) syscall (SYS_bpf=280 on aarch64, BPF_PROG_LOAD=5)
via Python ctypes with log_level=1 against the actual j313_select_cpu bytecode
extracted from select_cpu.bpf.o:
  1. Trivial 2-insn BPF_PROG_TYPE_SOCKET_FILTER baseline (privilege check).
  2. Raw j313_select_cpu submitted as BPF_PROG_TYPE_SOCKET_FILTER and
     BPF_PROG_TYPE_STRUCT_OPS (exposing the 5-scalar-arg vs single-ctx-pointer
     ABI gap when privileged, or EPERM when unprivileged).
  3. Wrapped j313_select_cpu (prologue loading r1..r5 constants +
     BPF_PSEUDO_CALL + BPF_EXIT) as BPF_PROG_TYPE_SYSCALL (31) and
     BPF_PROG_TYPE_SOCKET_FILTER (1).

Never attaches or modifies the live j313_sched scheduler; any returned prog fd
is immediately closed.
"""
import ctypes
import errno
import os
import struct
import sys

SYS_bpf = 280  # aarch64 asm-generic/unistd.h
BPF_PROG_LOAD = 5
BPF_PROG_TYPE_SOCKET_FILTER = 1
BPF_PROG_TYPE_STRUCT_OPS = 27
BPF_PROG_TYPE_SYSCALL = 31


class BpfAttrProgLoad(ctypes.Structure):
    _fields_ = [
        ("prog_type", ctypes.c_uint32),
        ("insn_cnt", ctypes.c_uint32),
        ("insns", ctypes.c_uint64),
        ("license", ctypes.c_uint64),
        ("log_level", ctypes.c_uint32),
        ("log_size", ctypes.c_uint32),
        ("log_buf", ctypes.c_uint64),
        ("kern_version", ctypes.c_uint32),
        ("prog_flags", ctypes.c_uint32),
        ("prog_name", ctypes.c_char * 16),
        ("prog_ifindex", ctypes.c_uint32),
        ("expected_attach_type", ctypes.c_uint32),
        ("prog_btf_fd", ctypes.c_uint32),
        ("func_info_rec_size", ctypes.c_uint32),
        ("func_info", ctypes.c_uint64),
        ("func_info_cnt", ctypes.c_uint32),
        ("line_info_rec_size", ctypes.c_uint32),
        ("line_info", ctypes.c_uint64),
        ("line_info_cnt", ctypes.c_uint32),
        ("attach_btf_id", ctypes.c_uint32),
        ("attach_prog_fd", ctypes.c_uint32),
        ("core_relo_cnt", ctypes.c_uint32),
        ("fd_array", ctypes.c_uint64),
        ("core_relos", ctypes.c_uint64),
        ("core_relo_rec_size", ctypes.c_uint32),
        ("log_true_size", ctypes.c_uint32),
    ]


def insn(code, dst, src, off, imm):
    return struct.pack("<BBhi", code, (dst & 0xF) | ((src & 0xF) << 4), off, imm)


def extract_func(elf_path, target_name):
    data = open(elf_path, "rb").read()
    e_shoff, _, _, _, _, e_shentsize, e_shnum, e_shstrndx = struct.unpack_from("<QIHHHHHH", data, 40)
    shdrs = []
    for i in range(e_shnum):
        sh_name, _, _, _, sh_offset, sh_size, _, _, _, _ = struct.unpack_from(
            "<IIQQQQIIQQ", data, e_shoff + i * e_shentsize
        )
        shdrs.append((sh_name, data[sh_offset:sh_offset + sh_size]))
    shstr = shdrs[e_shstrndx][1]
    secs = {}
    for name_off, sdata in shdrs:
        end = shstr.index(b"\x00", name_off)
        secs[shstr[name_off:end].decode("ascii")] = sdata
    symtab, strtab = secs[".symtab"], secs[".strtab"]
    for off in range(0, len(symtab), 24):
        st_name, st_info, _, _, st_value, st_size = struct.unpack_from("<IBBHQQ", symtab, off)
        if (st_info & 0xF) == 2:
            end = strtab.index(b"\x00", st_name)
            if strtab[st_name:end].decode("ascii") == target_name:
                return secs[".text"][st_value:st_value + st_size]
    raise KeyError(f"Function {target_name} not found in {elf_path}")


def read_proc_info():
    unpriv = "unknown"
    try:
        unpriv = open("/proc/sys/kernel/unprivileged_bpf_disabled").read().strip()
    except OSError:
        pass
    capeff = "unknown"
    try:
        for line in open("/proc/self/status"):
            if line.startswith("CapEff:"):
                capeff = line.split(":", 1)[1].strip()
    except OSError:
        pass
    return unpriv, capeff


def main():
    elf_path = sys.argv[1] if len(sys.argv) > 1 else "select_cpu.bpf.o"
    sel_bytes = extract_func(elf_path, "j313_select_cpu")
    unpriv, capeff = read_proc_info()

    print("=" * 78)
    print("SVETS Experiment 1: Kernel bpf(BPF_PROG_LOAD) Verifier Probe (aarch64)")
    print("=" * 78)
    print(f"Target bytecode: j313_select_cpu ({len(sel_bytes)//8} insns, {len(sel_bytes)} B) from {os.path.basename(elf_path)}")
    print(f"Host privilege : unprivileged_bpf_disabled={unpriv}, CapEff={capeff}")

    libc = ctypes.CDLL("libc.so.6", use_errno=True)
    libc.syscall.restype = ctypes.c_long

    # BPF-to-BPF subprogram wrapper: load r1..r5 scalars, pseudo-call (+1), exit
    prologue = b"".join([
        insn(0xB7, 1, 0, 0, 4),  # r1 = CLS_BATCH_BG
        insn(0xB7, 2, 0, 0, 0),  # r2 = policy_bits
        insn(0xB7, 3, 0, 0, 4),  # r3 = prev_cpu
        insn(0xB7, 4, 0, 0, 0),  # r4 = idle_mask
        insn(0xB7, 5, 0, 0, 6),  # r5 = allowed_mask (CPUs 1,2)
        insn(0x85, 0, 1, 0, 1),  # BPF_PSEUDO_CALL -> j313_select_cpu
        insn(0x95, 0, 0, 0, 0),  # BPF_EXIT
    ])
    wrapped = prologue + sel_bytes
    trivial = insn(0xB7, 0, 0, 0, 0) + insn(0x95, 0, 0, 0, 0)

    def try_load(label, ptype, prog_bytes):
        lic = ctypes.create_string_buffer(b"GPL")
        log_buf = ctypes.create_string_buffer(1 << 20)
        insns_buf = ctypes.create_string_buffer(prog_bytes, len(prog_bytes))
        attr = BpfAttrProgLoad()
        attr.prog_type = ptype
        attr.insn_cnt = len(prog_bytes) // 8
        attr.insns = ctypes.addressof(insns_buf)
        attr.license = ctypes.addressof(lic)
        attr.log_level = 1
        attr.log_size = len(log_buf)
        attr.log_buf = ctypes.addressof(log_buf)
        attr.prog_name = label[:15].encode("ascii")
        rc = libc.syscall(
            ctypes.c_long(SYS_bpf),
            ctypes.c_int(BPF_PROG_LOAD),
            ctypes.byref(attr),
            ctypes.c_uint32(ctypes.sizeof(attr)),
        )
        err = ctypes.get_errno() if rc < 0 else 0
        if rc >= 0:
            os.close(rc)
        log_txt = log_buf.value.decode("utf-8", errors="replace").strip()
        ename = errno.errorcode.get(err, "OK") if err else "OK"
        print(
            f"  [{label:<14}] ptype={ptype:2d} insns={attr.insn_cnt:3d}: "
            f"rc={rc:2d} errno={err} ({ename:<6}) log_true_size={attr.log_true_size}"
        )
        if log_txt:
            for line in log_txt.splitlines()[-6:]:
                print(f"    verifier: {line}")
        return rc, err

    r_triv = try_load("trivial_sock", BPF_PROG_TYPE_SOCKET_FILTER, trivial)
    try_load("raw_sel_sock", BPF_PROG_TYPE_SOCKET_FILTER, sel_bytes)
    try_load("wrap_sel_sock", BPF_PROG_TYPE_SOCKET_FILTER, wrapped)
    try_load("wrap_sel_sysc", BPF_PROG_TYPE_SYSCALL, wrapped)
    try_load("raw_sel_sops", BPF_PROG_TYPE_STRUCT_OPS, sel_bytes)

    if r_triv[1] == errno.EPERM and unpriv in ("1", "2"):
        print(
            "  [STATUS] Blocked pre-verifier with EPERM (errno=1): kernel rejects all unprivileged\n"
            "           bpf(BPF_PROG_LOAD) calls at unprivileged_bpf_disabled=" + unpriv + " without CAP_BPF.\n"
            "           Kernel verifier acceptance & 1M-insn pruning budget remain UNTESTED unprivileged.\n"
            "           (Raw entry ABI mismatch is statically proved by verify_bpf_elf.py: pc=1 R2 !read_ok.)"
        )


if __name__ == "__main__":
    main()
