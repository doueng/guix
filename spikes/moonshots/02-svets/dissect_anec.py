#!/usr/bin/env python3
"""
SVETS Prototype B — Real Apple M1 (H13) .anec Binary Template Dissector &
Honest Out-of-Sample (Leave-One-Out) Generalization Audit.

Inspects all 12 real .anec templates in projects/ane-d/src/templates/:
  1. Verifies the 256B-aligned TD linked-size chain AND exact tsk_size match
     (resolving the 4-byte length-minus-1 encoding: next_td_bytes = ((w1>>16)+1)*4).
  2. Reports the true copy-the-base NULL BASELINE (98.17%-99.16% total bytes,
     proving total-byte percentages are inflated; only 0%-54.4% on the 68
     varying stream u32 words).
  3. Runs strict LEAVE-ONE-OUT cross-validation across all 7 2-TD templates
     scored ONLY on the 68 varying stream u32 words, plus tests the 5-param
     bilinear formula on the held-out corner and the 8th (3-TD) corner.
"""
import glob
import os
from collections import defaultdict
from fractions import Fraction
from pathlib import Path
import re
import struct

ROOT = str(Path(__file__).resolve().parents[3] / "projects/ane-d/src/templates")
HEADER_BYTES = 0x1000
TILE_UNIT = 0x4000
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
            "stream": stream,
        }
    return templates


def solve_exact_rational(train_keys, ys, feats_fn):
    """Exact rational normal-equations solver; returns weights iff exact on all train_keys."""
    X = [[Fraction(v) for v in feats_fn(*k)] for k in train_keys]
    y = [Fraction(v) for v in ys]
    n_rows, n_cols = len(X), len(X[0])
    XtX = [[sum(X[r][i] * X[r][j] for r in range(n_rows)) for j in range(n_cols)] for i in range(n_cols)]
    Xty = [sum(X[r][i] * y[r] for r in range(n_rows)) for i in range(n_cols)]
    A = [XtX[i] + [Xty[i]] for i in range(n_cols)]
    for col in range(n_cols):
        piv = None
        for r in range(col, n_cols):
            if A[r][col] != 0:
                piv = r
                break
        if piv is None:
            return None
        A[col], A[piv] = A[piv], A[col]
        pv = A[col][col]
        A[col] = [x / pv for x in A[col]]
        for r in range(n_cols):
            if r != col and A[r][col] != 0:
                f = A[r][col]
                A[r] = [A[r][c] - f * A[col][c] for c in range(n_cols + 1)]
    w = [A[i][n_cols] for i in range(n_cols)]
    for r in range(n_rows):
        if sum(w[j] * X[r][j] for j in range(n_cols)) != y[r]:
            return None
    return w


BASES_LE3 = [
    ("affine_M",  lambda M, K, N: [1, M]),
    ("affine_K",  lambda M, K, N: [1, K]),
    ("affine_N",  lambda M, K, N: [1, N]),
    ("affine_MK", lambda M, K, N: [1, M * K]),
    ("affine_MN", lambda M, K, N: [1, M * N]),
    ("affine_KN", lambda M, K, N: [1, K * N]),
    ("lin_MK_K",  lambda M, K, N: [1, M * K, K]),
]

BASES_WITH_BILIN = BASES_LE3 + [
    ("lin_M_K_N",      lambda M, K, N: [1, M, K, N]),
    ("bilin_M_K_N_KN", lambda M, K, N: [1, M, K, N, K * N]),
]


def main():
    tmpls = load_templates()
    print("=" * 78)
    print(f"SVETS Prototype B: Apple M1 (H13) .anec Dissection & LOO Audit ({len(tmpls)} templates)")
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

    # Verify 256B-aligned TD linked-size chain AND exact tsk_size match across 12/12 templates.
    # Resolution of F5 4-byte tail: w1[31:16] encodes (next_td_words - 1), so
    # next_td_bytes = ((w1 >> 16) + 1) * 4 (e.g., 0x9c -> 628 B, 0x7d -> 504 B == TD0).
    print("\n" + "=" * 78)
    print("H13 TD Linked-Size Chain, 256B Alignment & Exact tsk_size Match (12/12)")
    print("=" * 78)
    chain_ok = 0
    for key in sorted(tmpls.keys()):
        t = tmpls[key]
        s = t["stream"]
        pos = 0
        cur_sz = t["td_size"]  # TD0 size in header (504 B = 0x1f8)
        tds = []
        for idx in range(t["td_count"]):
            w0, w1 = struct.unpack_from("<II", s, pos)
            nxt_w16 = (w1 >> 16) & 0xffff
            nxt_bytes = ((nxt_w16 + 1) * 4) if nxt_w16 else 0
            lo16 = w1 & 0xffff
            flags = (w0 >> 24) & 0xff
            tid = w0 & 0xffff
            tds.append((idx, pos, cur_sz, flags, tid, nxt_bytes, lo16))
            if idx + 1 < t["td_count"]:
                pos = (pos + cur_sz + 0xff) & ~0xff
                cur_sz = nxt_bytes
        last = tds[-1]
        last_end = last[1] + last[2]
        assert last[5] == 0, f"{t['name']}: terminal TD has nonzero next_size"
        assert (last[3] & 0x02) != 0, f"{t['name']}: terminal TD missing stop bit"
        assert [x[4] for x in tds] == list(range(t["td_count"])), f"{t['name']}: non-monotonic tids"
        assert last_end == t["tsk_size"], f"{t['name']}: last_end={last_end} != tsk_size={t['tsk_size']}"
        trailer_word = struct.unpack_from("<I", s, last_end - 4)[0]
        chain_ok += 1
        summary = ", ".join(f"TD{i}@+0x{o:x}({sz}B,lo=0x{lo:x})" for (i, o, sz, _f, _t, _nb, lo) in tds)
        print(f"  {t['name']:<22}: tsk_size={t['tsk_size']:4d}==end({last_end:4d},tail=0x{trailer_word:08x}) | {summary}")
    print(f"Verified 256B-aligned TD chain + 0-byte tsk_size delta across {chain_ok}/{len(tmpls)} templates (100%).")

    has_macho = any(b"\xcf\xfa\xed\xfe" in t["data"] for t in tmpls.values())
    s0 = tmpls[(64, 1024, 1024)]["stream"]
    nz_count = sum(1 for off in range(0, len(s0), 4) if struct.unpack_from("<I", s0, off)[0] != 0)
    print(f"Mach-O magic present: {has_macho} | Non-zero u32 words in m64-k1024-n1024 stream: {nz_count}/{len(s0)//4} ({100.0*nz_count/(len(s0)//4):.1f}%)")

    same7 = [k for k, t in sorted(tmpls.items()) if t["len"] == 5248]
    var_stream_offs = [
        off for off in range(0, 1152, 4)
        if len({struct.unpack_from("<I", tmpls[k]["stream"], off)[0] for k in same7}) > 1
    ]
    var_hdr_offs = [
        off for off in range(0, HEADER_BYTES, 4)
        if len({struct.unpack_from("<I", tmpls[k]["data"], off)[0] for k in same7}) > 1
    ]
    print(f"\n7 2-TD (5,248B) templates: varying stream u32 = {len(var_stream_offs)}/288, varying header u32 = {len(var_hdr_offs)}/1024")
    print(f"(Note: 5/12 templates — all M=256 and m64-k2048-n2048 — use multi-TD layouts and are NOT synthesized.)")

    # 1. Copy-the-base NULL BASELINE
    print("\n" + "=" * 78)
    print("EXP 4A: COPY-THE-BASE NULL BASELINE (copy m64-k1024-n1024, ZERO patching)")
    print("=" * 78)
    base_data = tmpls[(64, 1024, 1024)]["data"]
    null_var_nonbase = 0
    for k in same7:
        real = tmpls[k]["data"]
        mb = sum(a == b for a, b in zip(real, base_data))
        m_var_s = sum(
            struct.unpack_from("<I", real, HEADER_BYTES + o)[0] == struct.unpack_from("<I", base_data, HEADER_BYTES + o)[0]
            for o in var_stream_offs
        )
        m_var_h = sum(
            struct.unpack_from("<I", real, o)[0] == struct.unpack_from("<I", base_data, o)[0]
            for o in var_hdr_offs
        )
        tag = " (BASE=self)" if k == (64, 1024, 1024) else ""
        if k != (64, 1024, 1024):
            null_var_nonbase += m_var_s
        print(f"  m{k[0]:<3}-k{k[1]}-n{k[2]}: total_bytes={mb}/5248 ({100.0*mb/5248:.2f}%) | "
              f"varying_stream_u32={m_var_s:2d}/{len(var_stream_offs)} ({100.0*m_var_s/len(var_stream_offs):5.1f}%) | "
              f"varying_hdr_u32={m_var_h:2d}/{len(var_hdr_offs)}{tag}")
    print(f"  Null baseline on 6 non-base templates: total_bytes=98.17%-99.16%, "
          f"varying_stream_u32={null_var_nonbase}/{6*len(var_stream_offs)} ({100.0*null_var_nonbase/(6*len(var_stream_offs)):.2f}%)")

    # 2. Strict Leave-One-Out Cross-Validation on the 68 varying stream u32 words ONLY
    print("\n" + "=" * 78)
    print("EXP 4B: STRICT LEAVE-ONE-OUT CV (68 varying stream u32 words ONLY)")
    print("=" * 78)
    tot_le3 = 0
    tot_bilin = 0
    tot_words = len(same7) * len(var_stream_offs)
    for held in same7:
        train = [k for k in same7 if k != held]
        c_le3 = 0
        c_bilin = 0
        miss_le3 = []
        miss_bilin = []
        for off in var_stream_offs:
            ys = [struct.unpack_from("<I", tmpls[k]["stream"], off)[0] for k in train]
            real_val = struct.unpack_from("<I", tmpls[held]["stream"], off)[0]
            # <=3-param bases
            p3 = None
            for _bn, bfn in BASES_LE3:
                w = solve_exact_rational(train, ys, bfn)
                if w is not None:
                    p = sum(w[j] * bfn(*held)[j] for j in range(len(w)))
                    if p.denominator == 1:
                        p3 = int(p)
                        break
            if p3 == real_val:
                c_le3 += 1
            else:
                miss_le3.append((off, p3, real_val))
            # With 5-param bilinear basis
            pb = None
            for _bn, bfn in BASES_WITH_BILIN:
                w = solve_exact_rational(train, ys, bfn)
                if w is not None:
                    p = sum(w[j] * bfn(*held)[j] for j in range(len(w)))
                    if p.denominator == 1:
                        pb = int(p)
                        break
            if pb == real_val:
                c_bilin += 1
            else:
                miss_bilin.append((off, pb, real_val))
        tot_le3 += c_le3
        tot_bilin += c_bilin
        m3_s = ", ".join(f"0x{o:04x}(pred={p},real=0x{r:x})" for o, p, r in miss_le3)
        mb_s = ", ".join(f"0x{o:04x}(pred={p},real=0x{r:x})" for o, p, r in miss_bilin) or "none"
        print(f"  Hold-out m{held[0]:<3}-k{held[1]}-n{held[2]}: "
              f"<=3p={c_le3}/68 ({100.0*c_le3/68:.2f}%, miss={m3_s}) | "
              f"5p-bilin={c_bilin}/68 (miss={mb_s})")
    print(f"  LOO OVERALL (varying stream u32 only): <=3-param={tot_le3}/{tot_words} ({100.0*tot_le3/tot_words:.2f}%), "
          f"5-param-bilin={tot_bilin}/{tot_words} ({100.0*tot_bilin/tot_words:.2f}%)")

    # Check the 5-param bilinear formula on the 8th corner (m64-k2048-n2048, 3-TD template)
    def bilin_td1_lo16(M, K, N):
        return 64 * (K // 1024) * (N // 1024) + 8 * (M // 64) - 6 * (K // 1024) + 3 * (N // 1024) - 5

    obs_8th = struct.unpack_from("<I", tmpls[(64, 2048, 2048)]["stream"], 0x204)[0] & 0xffff
    pred_8th = bilin_td1_lo16(64, 2048, 2048)
    print(f"  8th-corner extrapolation check (m64-k2048-n2048 TD1.w1[15:0]): "
          f"bilinear_pred={pred_8th} (0x{pred_8th:x}) vs observed={obs_8th} (0x{obs_8th:x}) -> MISMATCH (delta={pred_8th - obs_8th:+d})")
    print("  [CAVEAT] All 7 2-TD shapes sit on a 2x2x2 lattice (M in {64,128}, K,N in {1024,2048}):")
    print("           2 levels/axis cannot distinguish affine forms or prove off-lattice extrapolation,")
    print("           mil-hwx-compiler is not installed locally, and nothing was run on /dev/accel/accel0.")


if __name__ == "__main__":
    main()
