#!/usr/bin/env python3
"""
SVETS Prototype B — Real Apple M1 (H13) .anec Binary Template Dissector.
Inspects all 12 real .anec templates in projects/ane-d/src/templates/,
diffs header & task-descriptor (TD) streams across (M, K, N), and quantifies
parametric clean-room ANE emission tractability.
"""
import glob
import os
from pathlib import Path
import re
import struct
import sys
from collections import defaultdict

ROOT = str(Path(__file__).resolve().parents[3] / "projects/ane-d/src/templates")
HEADER_BYTES = 0x1000
TILE_UNIT = 0x4000
TILE_NAMES = {0: "code", 3: "scratch", 4: "out", 5: "in"}

FNAME_RE = re.compile(r"m(\d+)-k(\d+)-n(\d+)\.anec$")


def load_templates():
    templates = {}
    for path in sorted(glob.glob(os.path.join(ROOT, "*.anec"))):
        base = os.path.basename(path)
        m_obj = FNAME_RE.match(base)
        if not m_obj:
            continue
        M, K, N = map(int, m_obj.groups())
        with open(path, "rb") as f:
            data = f.read()
        size, td_size, td_count, tsk_size, krn_size = struct.unpack_from("<QIIQQ", data, 0)
        pad32 = struct.unpack_from("<II", data, 32)
        tiles = struct.unpack_from("<32I", data, 40)
        hdr_tail_nonzero = [
            (off, struct.unpack_from("<I", data, off)[0])
            for off in range(40 + 32 * 4, HEADER_BYTES, 4)
            if struct.unpack_from("<I", data, off)[0] != 0
        ]
        stream = data[HEADER_BYTES:]
        templates[(M, K, N)] = {
            "name": base,
            "data": data,
            "len": len(data),
            "size": size,
            "td_size": td_size,
            "td_count": td_count,
            "tsk_size": tsk_size,
            "krn_size": krn_size,
            "pad32": pad32,
            "tiles": tiles,
            "hdr_tail_nonzero": hdr_tail_nonzero,
            "stream": stream,
        }
    return templates


def inspect_td_headers(t):
    """Parse task descriptors inside the stream (each TD starts with a header word
    encoding nid/tid/flags and register block bitmasks in H13 format)."""
    s = t["stream"]
    td_sz = t["td_size"]
    td_cnt = t["td_count"]
    # Check if stream divides evenly by td_count or if TDs have variable sizes
    # In H13 ANE, td_size is the FIRST TD size (bootstrap TD); subsequent TDs may have
    # their own size or fixed size. Let's inspect all 32-bit words!
    words = struct.unpack_from(f"<{len(s)//4}I", s, 0)
    return words


def diff_pair(a, b, label):
    da, db = a["data"], b["data"]
    hdr_diffs = []
    for off in range(0, HEADER_BYTES, 4):
        wa = struct.unpack_from("<I", da, off)[0]
        wb = struct.unpack_from("<I", db, off)[0]
        if wa != wb:
            hdr_diffs.append((off, wa, wb))

    sa, sb = a["stream"], b["stream"]
    min_s = min(len(sa), len(sb))
    byte_diffs = sum(1 for i in range(min_s) if sa[i] != sb[i]) + abs(len(sa) - len(sb))
    word_diffs = []
    for off in range(0, min_s - (min_s % 4), 4):
        wa = struct.unpack_from("<I", sa, off)[0]
        wb = struct.unpack_from("<I", sb, off)[0]
        if wa != wb:
            word_diffs.append((off, wa, wb))

    total_byte_diffs = sum(1 for i in range(min(len(da), len(db))) if da[i] != db[i]) + abs(len(da) - len(db))
    print(f"\n--- Diff: {label} ---")
    print(f"  A: {a['name']} (file={a['len']}B, stream={len(sa)}B, td_count={a['td_count']}, td_size=0x{a['td_size']:x}, tsk={a['tsk_size']})")
    print(f"  B: {b['name']} (file={b['len']}B, stream={len(sb)}B, td_count={b['td_count']}, td_size=0x{b['td_size']:x}, tsk={b['tsk_size']})")
    print(f"  Total file bytes differing: {total_byte_diffs} / {max(len(da), len(db))} ({100.0*total_byte_diffs/max(len(da), len(db)):.2f}%)")
    print(f"  Header 32-bit words differing ({len(hdr_diffs)}):")
    for off, wa, wb in hdr_diffs:
        print(f"    hdr+0x{off:03x}: 0x{wa:08x} ({wa}) -> 0x{wb:08x} ({wb})")
    print(f"  Stream bytes differing: {byte_diffs} / {max(len(sa), len(sb))} ({100.0*byte_diffs/max(len(sa), len(sb)):.2f}%), "
          f"overlapping u32 word diffs: {len(word_diffs)}")
    for off, wa, wb in word_diffs[:32]:
        xor = wa ^ wb
        print(f"    stream+0x{off:04x} (word {off//4:4d}): 0x{wa:08x} -> 0x{wb:08x}  (xor=0x{xor:08x}, diff={wb-wa:+d})")
    if len(word_diffs) > 32:
        print(f"    ... ({len(word_diffs) - 32} more u32 word diffs)")
    return hdr_diffs, word_diffs, total_byte_diffs


def main():
    tmpls = load_templates()
    print("=" * 78)
    print(f"SVETS Prototype B: Apple M1 (H13) .anec Dissection ({len(tmpls)} templates)")
    print("=" * 78)
    print(f"{'Template':<22} {'FileB':>6} {'StrmB':>6} {'TDs':>4} {'TD0sz':>6} {'TskSz':>6} {'KrnKB':>6} {'Tiles (code/scr/out/in KiB)'}")
    print("-" * 78)
    for key in sorted(tmpls.keys()):
        t = tmpls[key]
        tc = t["tiles"][0] * TILE_UNIT // 1024
        ts = t["tiles"][3] * TILE_UNIT // 1024
        to = t["tiles"][4] * TILE_UNIT // 1024
        ti = t["tiles"][5] * TILE_UNIT // 1024
        print(f"{t['name']:<22} {t['len']:>6} {len(t['stream']):>6} {t['td_count']:>4} "
              f"0x{t['td_size']:04x} {t['tsk_size']:>6} {t['krn_size']//1024:>6} "
              f"{tc}/{ts}/{to}/{ti}")
        if t["hdr_tail_nonzero"]:
            print(f"  [!] Non-zero header tail words: {t['hdr_tail_nonzero'][:8]}")
        if any(t["pad32"]):
            print(f"  [!] pad32 at +0x20: {[hex(x) for x in t['pad32']]}")

    # Check header invariants across all 12 files
    all_tail_zero = all(len(t["hdr_tail_nonzero"]) == 0 for t in tmpls.values())
    print(f"\nHeader bytes 0x00a8..0x0fff all zero across all 12 templates: {all_tail_zero}")
    print(f"Stream-to-TD ratio check:")
    for key in sorted(tmpls.keys()):
        t = tmpls[key]
        ratio = t["tsk_size"] / t["td_count"] if t["td_count"] else 0
        # Inspect first 4 words of each TD assuming fixed size if uniform
        s = t["stream"]
        td_sz = t["td_size"]
        print(f"  {t['name']:<22}: tsk_size={t['tsk_size']:5d}, td_count={t['td_count']:2d}, "
              f"td_size=0x{td_sz:03x} ({td_sz}), tsk/td_count={ratio:.1f}, "
              f"td0_hdr0=0x{struct.unpack_from('<I', s, 0)[0]:08x}, td0_hdr1=0x{struct.unpack_from('<I', s, 4)[0]:08x}")

    # Compare same-td-count group (7 templates with len=5248, stream=1152)
    same_size = [k for k, t in sorted(tmpls.items()) if t["len"] == 5248]
    print(f"\nTemplates with identical 5248-byte layout ({len(same_size)}/12): {same_size}")

    # Specific key diffs requested
    diff_pair(tmpls[(64, 1024, 1024)], tmpls[(128, 1024, 1024)], "M scaling: m64 -> m128 (K=1024, N=1024)")
    diff_pair(tmpls[(128, 1024, 1024)], tmpls[(256, 1024, 1024)], "M scaling: m128 -> m256 (K=1024, N=1024)")
    diff_pair(tmpls[(64, 1024, 1024)], tmpls[(256, 1024, 1024)], "M scaling: m64 -> m256 (K=1024, N=1024)")
    diff_pair(tmpls[(64, 1024, 1024)], tmpls[(64, 2048, 1024)], "K scaling: k1024 -> k2048 (M=64, N=1024)")
    diff_pair(tmpls[(64, 1024, 1024)], tmpls[(64, 1024, 2048)], "N scaling: n1024 -> n2048 (M=64, K=1024)")
    diff_pair(tmpls[(64, 2048, 1024)], tmpls[(64, 2048, 2048)], "N scaling at K=2048: m64-k2048-n1024 -> n2048 (TD split!)")
    diff_pair(tmpls[(128, 1024, 1024)], tmpls[(128, 2048, 2048)], "K&N scaling at M=128: k1024-n1024 -> k2048-n2048")

    # Find EVERY stream word offset that varies across the 7 single-TD/5248B templates
    varying_offsets = defaultdict(dict)
    base_k = same_size[0]
    base_s = tmpls[base_k]["stream"]
    for off in range(0, len(base_s), 4):
        vals = {k: struct.unpack_from("<I", tmpls[k]["stream"], off)[0] for k in same_size}
        if len(set(vals.values())) > 1:
            varying_offsets[off] = vals

    print("\n" + "=" * 78)
    print(f"UNION OF ALL VARYING STREAM WORDS across all {len(same_size)} 5248-byte templates:")
    print(f"Total varying u32 words: {len(varying_offsets)} / {len(base_s)//4} "
          f"({len(varying_offsets)*4} / {len(base_s)} stream bytes = {100.0*len(varying_offsets)*4/len(base_s):.2f}%)")
    print("=" * 78)
    header_cols = " ".join(f"m{m}k{k//1024}n{n//1024:>1}" for (m, k, n) in same_size)
    print(f"{'Off':>6} | {header_cols}")
    print("-" * 78)
    for off in sorted(varying_offsets.keys()):
        vals = varying_offsets[off]
        row = " ".join(f"{vals[k]:08x}" for k in same_size)
        print(f"0x{off:04x} | {row}")

    # Inspect internal TD linked-size chain across all 12 templates
    print("\n" + "=" * 78)
    print("H13 Task Descriptor (TD) Linked-Size Chain & 256B Alignment Verification")
    print("=" * 78)
    chain_ok = 0
    for key in sorted(tmpls.keys()):
        t = tmpls[key]
        s = t["stream"]
        pos = 0
        cur_sz = t["td_size"]
        tds = []
        for idx in range(t["td_count"]):
            w0, w1 = struct.unpack_from("<II", s, pos)
            nxt_bytes = ((w1 >> 16) & 0xffff) * 4
            lo16 = w1 & 0xffff
            flags = (w0 >> 24) & 0xff
            nid = (w0 >> 16) & 0xff
            tid = w0 & 0xffff
            tds.append((idx, pos, cur_sz, flags, nid, tid, nxt_bytes, lo16))
            if idx + 1 < t["td_count"]:
                cur_sz = nxt_bytes
                pos = (pos + tds[-1][2] + 0xff) & ~0xff
        # Verify terminal TD has nxt_bytes==0, bit25 (stop) set, and monotonic tid=0..td_count-1
        last = tds[-1]
        assert last[6] == 0, f"{t['name']}: terminal TD has nonzero next_size={last[6]}"
        assert (last[3] & 0x02) != 0, f"{t['name']}: terminal TD missing stop bit in w0"
        assert [x[5] for x in tds] == list(range(t["td_count"])), f"{t['name']}: non-monotonic tids"
        chain_ok += 1
        summary = ", ".join(
            f"TD{i}@+0x{off:x}({sz}B,f=0x{fl:02x},lo=0x{lo:x})"
            for (i, off, sz, fl, _nid, _tid, _nb, lo) in tds
        )
        print(f"  {t['name']:<22} [{t['td_count']} TDs, strm={len(s):4d}B]: {summary}")
    print(f"Verified 256B-aligned TD chain across {chain_ok}/{len(tmpls)} templates (100%).")

    # Check if there are any ASCII strings or Mach-O magic (0xfeedfacf) inside any .anec
    print("\nMach-O / BinaryPoint / Magic check across all 12 .anec files:")
    has_macho = any(b"\xcf\xfa\xed\xfe" in t["data"] for t in tmpls.values())
    print(f"  Contains Mach-O 64 magic (0xfeedfacf): {has_macho}")
    # Check for float/fixed-point scale words (0x3c00 = fp16 1.0, 0x3f800000 = fp32 1.0)
    s0 = tmpls[(64, 1024, 1024)]["stream"]
    fp16_ones = [off for off in range(0, len(s0), 4) if (struct.unpack_from("<I", s0, off)[0] & 0xffff) == 0x3c00 or (struct.unpack_from("<I", s0, off)[0] >> 16) == 0x3c00]
    fp32_ones = [off for off in range(0, len(s0), 4) if struct.unpack_from("<I", s0, off)[0] == 0x3f800000]
    print(f"  m64-k1024-n1024 stream occurrences of 0x3c00 (fp16 1.0): {[hex(x) for x in fp16_ones]}")
    print(f"  m64-k1024-n1024 stream occurrences of 0x3f800000 (fp32 1.0): {[hex(x) for x in fp32_ones]}")

    # Dump summary of non-zero words + Parametric Synthesis Test across the 7 single-compute-TD templates
    nz_count = sum(1 for off in range(0, len(s0), 4) if struct.unpack_from("<I", s0, off)[0] != 0)
    print(f"\nTotal non-zero u32 words in m64-k1024-n1024 stream: {nz_count} / {len(s0)//4} ({100.0*nz_count/(len(s0)//4):.1f}%)")

    # Parametric synthesis test: derive all 7 5248-byte templates from m64-k1024-n1024 using closed-form (M, K, N) rules
    print("\n" + "=" * 78)
    print("PARAMETRIC CLEAN-ROOM SYNTHESIS TEST (Base = m64-k1024-n1024 -> all 7 2-TD shapes)")
    print("=" * 78)
    base_bytes = tmpls[(64, 1024, 1024)]["data"]

    def synthesize_2td(M, K, N):
        buf = bytearray(base_bytes)
        in_b = 2 * M * K
        out_b = 2 * M * N
        krn_b = 2 * K * N
        per_core = krn_b // 16
        scratch_stride = in_b + 16 * K
        # Header patches (4 KiB ANEC header)
        struct.pack_into("<Q", buf, 0x000, 1152 + krn_b)
        struct.pack_into("<Q", buf, 0x018, krn_b)
        struct.pack_into("<I", buf, 0x028, (1152 + krn_b + TILE_UNIT - 1) // TILE_UNIT)
        struct.pack_into("<I", buf, 0x034, in_b // TILE_UNIT)  # scratch tile = in_b for 2-TD
        struct.pack_into("<I", buf, 0x038, out_b // TILE_UNIT)
        struct.pack_into("<I", buf, 0x03c, in_b // TILE_UNIT)
        # Tensor metadata descriptors in header (+0x168 output, +0x198 input)
        struct.pack_into("<I", buf, 0x178, M)
        struct.pack_into("<I", buf, 0x180, N)
        struct.pack_into("<I", buf, 0x188, out_b)
        struct.pack_into("<I", buf, 0x190, 2 * N)
        struct.pack_into("<I", buf, 0x1a8, M)
        struct.pack_into("<I", buf, 0x1b0, K)
        struct.pack_into("<I", buf, 0x1b8, in_b)
        struct.pack_into("<I", buf, 0x1c0, 2 * K)

        # Stream patches (TD[0]: input repack DRAM->scratch, TD[1]: 1x1 conv matmul)
        def ps(off, val):
            struct.pack_into("<I", buf, HEADER_BYTES + off, val)

        # TD[0] header word 1: hi16 = next_td_words (0x009c), lo16 = in_b / 32KiB - 1
        ps(0x0004, 0x009c0000 | ((in_b // 32768) - 1))
        ps(0x00ac, 0x00010000 | K)
        ps(0x00b8, M)
        ps(0x00bc, M)
        ps(0x00c0, 0x00010000 | K)
        for o in (0x00fc, 0x0104, 0x0108, 0x01ec, 0x01f0):
            ps(o, in_b)
        ps(0x0100, 2 * K)
        for o in (0x016c, 0x01a0, 0x01a4):
            ps(o, scratch_stride)
        for o in (0x0174, 0x0178, 0x017c):
            ps(o, 256 * M)
        ps(0x019c, 2 * M + 16)
        ps(0x01e4, 2 * M)
        ps(0x01e8, 2 * M)

        # TD[1] kernel DMA table (15 non-zero base offsets + 16 core sizes)
        for core in range(1, 16):
            ps(0x0274 + core * 4, core * per_core)
        for core in range(16):
            ps(0x02b4 + core * 4, per_core)
        # TD[1] geometry & strides
        ps(0x0328, 0x00010000 | M)
        ps(0x0334, K)
        ps(0x0338, N)
        ps(0x033c, 0x00010000 | M)
        ps(0x0378, 2 * M)
        ps(0x037c, 2 * M)
        ps(0x0380, in_b)
        ps(0x0384, in_b)
        ps(0x03ec, 2 * M + 16)
        for o in (0x03f0, 0x03f4, 0x0414):
            ps(o, scratch_stride)
        for o in (0x0460, 0x0468, 0x046c):
            ps(o, out_b)
        ps(0x0464, 2 * N)
        return bytes(buf)

    for (M, K, N) in same_size:
        real = tmpls[(M, K, N)]["data"]
        synth = synthesize_2td(M, K, N)
        diff_words = []
        for off in range(0, len(real), 4):
            wr = struct.unpack_from("<I", real, off)[0]
            ws = struct.unpack_from("<I", synth, off)[0]
            if wr != ws:
                diff_words.append((off, ws, wr))
        match_bytes = sum(1 for a, b in zip(real, synth) if a == b)
        print(f"  m{M:<3}-k{K}-n{N}: {match_bytes}/{len(real)} bytes exact ({100.0*match_bytes/len(real):.2f}%), "
              f"residual u32 diffs={len(diff_words)}: " +
              ", ".join(f"stream+0x{o-HEADER_BYTES:04x}(synth=0x{ws:x} vs real=0x{wr:x})" for o, ws, wr in diff_words))


if __name__ == "__main__":
    main()
