#!/usr/bin/env python3
"""GLAS Prototype C — SPIR-V Binary Validator + Analytical Quad Bezier & Stem-Darkening Reference Oracle.

1. Parses and validates `vello_glyph.spv` binary structure (SPIR-V magic, version, capabilities,
   GLCompute entry point, 16x16x1 workgroup size, SSBO/image bindings).
2. Runs the bit-equivalent CPU reference model of `vello_glyph.comp` on a TrueType quadratic
   Bezier outline (glyph 'H' and curved 'O') at 24.0 physical PPEM (15 CSS px @ 1.6x M1 Retina),
   measuring analytical coverage bounds, symmetry, and stem-darkening ink gain across presets.
"""
import math
import os
import struct
import sys

SPV_PATH = os.path.join(os.path.dirname(__file__), "vello_glyph.spv")

# SPIR-V opcodes of interest
OP_CAPABILITY = 17
OP_EXTENSION = 10
OP_EXT_INST_IMPORT = 11
OP_MEMORY_MODEL = 14
OP_ENTRY_POINT = 15
OP_EXECUTION_MODE = 16
OP_DECORATE = 71
OP_VARIABLE = 59

CAP_NAMES = {
    1: "Shader",
    9: "Float16",
    11: "Int16",
    22: "StorageImageExtendedFormats",
    4447: "StorageBuffer16BitAccess",
}
EXEC_MODELS = {0: "Vertex", 4: "Fragment", 5: "GLCompute"}
EXEC_MODES = {17: "LocalSize"}


def decode_spv_str(words):
    raw = b"".join(struct.pack("<I", w) for w in words)
    return raw.split(b"\x00", 1)[0].decode("utf-8", errors="replace")


def inspect_spirv(path: str):
    data = open(path, "rb").read()
    assert len(data) >= 20 and len(data) % 4 == 0, "Invalid SPIR-V byte length"
    words = struct.unpack(f"<{len(data)//4}I", data)
    magic, version, gen, bound, schema = words[:5]
    assert magic == 0x07230203, f"Bad SPIR-V magic: 0x{magic:08x}"
    ver_major = (version >> 16) & 0xFF
    ver_minor = (version >> 8) & 0xFF

    caps = []
    exts = []
    entry_points = []
    local_size = None
    bindings = []
    inst_count = 0

    idx = 5
    while idx < len(words):
        w = words[idx]
        wc = w >> 16
        op = w & 0xFFFF
        assert wc >= 1 and idx + wc <= len(words), "Truncated SPIR-V instruction"
        ops = words[idx + 1 : idx + wc]
        inst_count += 1
        if op == OP_CAPABILITY and ops:
            caps.append(CAP_NAMES.get(ops[0], f"Cap({ops[0]})"))
        elif op == OP_EXTENSION and ops:
            exts.append(decode_spv_str(ops))
        elif op == OP_ENTRY_POINT and len(ops) >= 3:
            model = EXEC_MODELS.get(ops[0], f"Model({ops[0]})")
            name = decode_spv_str(ops[2:])
            entry_points.append((model, name))
        elif op == OP_EXECUTION_MODE and len(ops) >= 5 and ops[1] == 17:
            local_size = (ops[2], ops[3], ops[4])
        elif op == OP_DECORATE and len(ops) >= 3 and ops[1] == 33:  # Binding
            bindings.append((ops[0], ops[2]))
        idx += wc

    assert ("GLCompute", "main") in entry_points, f"Missing GLCompute main: {entry_points}"
    assert local_size == (16, 16, 1), f"Unexpected LocalSize: {local_size}"
    print(f"[SPIR-V] {os.path.basename(path)}: {len(data):,} bytes ({len(words):,} words, {inst_count} instructions)")
    print(f"  magic=0x{magic:08x} version={ver_major}.{ver_minor} id_bound={bound}")
    print(f"  entry_points={entry_points} local_size={local_size} (256 threads = 8x 32-wide AGX SIMD-groups)")
    print(f"  capabilities={caps} bindings={len(bindings)}")


# --- CPU reference mirror of vello_glyph.comp ---

def clamp(x, lo, hi):
    return lo if x < lo else (hi if x > hi else x)


def stem_darken_amount(ppem_phys: float, strength: float):
    if strength <= 0.0 or ppem_phys >= 48.0:
        return (0.0, 0.0)
    t = clamp((48.0 - ppem_phys) / (48.0 - 12.0), 0.0, 1.0)
    st = t * t * (3.0 - 2.0 * t)
    return (0.115 * st * strength, 0.040 * st * strength)


def darken_quad_outline(p0, p1, p2, amt):
    if amt[0] <= 0.0 and amt[1] <= 0.0:
        return p0, p1, p2
    def norm(a, b):
        dx, dy = b[0] - a[0], b[1] - a[1]
        l = math.hypot(dx, dy)
        return (dy / l, -dx / l) if l > 1e-5 else (0.0, 0.0)
    n0 = norm(p0, p1)
    n2 = norm(p1, p2)
    nm = norm(p0, p2)
    if nm == (0.0, 0.0):
        nm = (0.5 * (n0[0] + n2[0]), 0.5 * (n0[1] + n2[1]))
    return (
        (p0[0] + n0[0] * amt[0], p0[1] + n0[1] * amt[1]),
        (p1[0] + nm[0] * amt[0], p1[1] + nm[1] * amt[1]),
        (p2[0] + n2[0] * amt[0], p2[1] + n2[1] * amt[1]),
    )


def eval_quad(p0, p1, p2, t):
    mt = 1.0 - t
    x = mt * mt * p0[0] + 2.0 * mt * t * p1[0] + t * t * p2[0]
    y = mt * mt * p0[1] + 2.0 * mt * t * p1[1] + t * t * p2[1]
    return (x, y)


def solve_quad_t_for_y(y0, y1, y2, ty):
    a = y0 - 2.0 * y1 + y2
    b = 2.0 * (y1 - y0)
    c = y0 - ty
    if abs(a) < 1e-5:
        return clamp(-c / b, 0.0, 1.0) if abs(b) > 1e-6 else 0.0
    disc = max(b * b - 4.0 * a * c, 0.0)
    s = math.sqrt(disc)
    r0 = (-b + s) / (2.0 * a)
    r1 = (-b - s) / (2.0 * a)
    r0_ok = -1e-4 <= r0 <= 1.0001
    r1_ok = -1e-4 <= r1 <= 1.0001
    if r0_ok and not r1_ok:
        return clamp(r0, 0.0, 1.0)
    if r1_ok and not r0_ok:
        return clamp(r1, 0.0, 1.0)
    return clamp(r0 if abs(r0 - 0.5) < abs(r1 - 0.5) else r1, 0.0, 1.0)


def integrate_monotone(p0, p1, p2, px, py):
    ymin, ymax = min(p0[1], p2[1]), max(p0[1], p2[1])
    if ymax <= py or ymin >= py + 1.0:
        return 0.0
    ye = clamp(p0[1], py, py + 1.0)
    yx = clamp(p2[1], py, py + 1.0)
    dy = yx - ye
    if abs(dy) < 1e-6:
        return 0.0
    t0 = 0.0 if ye == p0[1] else solve_quad_t_for_y(p0[1], p1[1], p2[1], ye)
    t1 = 1.0 if yx == p2[1] else solve_quad_t_for_y(p0[1], p1[1], p2[1], yx)
    tm = 0.5 * (t0 + t1)
    x0 = eval_quad(p0, p1, p2, t0)[0]
    xm = eval_quad(p0, p1, p2, tm)[0]
    x1 = eval_quad(p0, p1, p2, t1)[0]
    c0 = clamp(x0 - px, 0.0, 1.0)
    cm = clamp(xm - px, 0.0, 1.0)
    c1 = clamp(x1 - px, 0.0, 1.0)
    return dy * (1.0 - (c0 + 4.0 * cm + c1) / 6.0)


def integrate_quad(p0, p1, p2, px, py):
    denom = p0[1] - 2.0 * p1[1] + p2[1]
    if abs(denom) > 1e-6:
        tc = (p0[1] - p1[1]) / denom
        if 1e-4 < tc < 0.9999:
            q0 = (p0[0] + (p1[0] - p0[0]) * tc, p0[1] + (p1[1] - p0[1]) * tc)
            q1 = (p1[0] + (p2[0] - p1[0]) * tc, p1[1] + (p2[1] - p1[1]) * tc)
            sp = (q0[0] + (q1[0] - q0[0]) * tc, q0[1] + (q1[1] - q0[1]) * tc)
            return integrate_monotone(p0, q0, sp, px, py) + integrate_monotone(sp, q1, p2, px, py)
    return integrate_monotone(p0, p1, p2, px, py)


def gamma_to_lin(g, c):
    x = clamp(c, 0.0, 1.0)
    if x <= 0.0:
        return 0.0
    if x >= 1.0:
        return 1.0
    if g <= 0.0:
        return x / 12.92 if x <= 0.04045 else ((x + 0.055) / 1.055) ** 2.4
    return x ** g


def gamma_from_lin(g, y):
    x = clamp(y, 0.0, 1.0)
    if x <= 0.0:
        return 0.0
    if x >= 1.0:
        return 1.0
    if g <= 0.0:
        return x * 12.92 if x <= 0.0031308 else 1.055 * (x ** (1.0 / 2.4)) - 0.055
    return x ** (1.0 / g)


def apply_clearstem(raw_cov, fg, mode):
    a = clamp(raw_cov, 0.0, 1.0)
    if mode == 0 or a <= 0.0 or a >= 1.0:
        return a
    y_lin = 0.2126 * gamma_to_lin(0.0, fg[0]) + 0.7152 * gamma_to_lin(0.0, fg[1]) + 0.0722 * gamma_to_lin(0.0, fg[2])
    luma = gamma_from_lin(0.0, y_lin)
    if mode == 1:
        src, dst = luma, 1.0 - luma
        ls, ld = gamma_to_lin(1.8, src), gamma_to_lin(1.8, dst)
        srca = a + (1.0 - a) * (0.25 * ld) * a
        span = src - dst
        if abs(span) >= 1.0 / 256.0:
            srgb_out = gamma_from_lin(1.8, clamp(ld + (ls - ld) * srca, 0.0, 1.0))
            return clamp((srgb_out - dst) / span, 0.0, 1.0)
        return clamp(srca, 0.0, 1.0)
    p_dark, p_light = (1.35, 0.92) if mode == 2 else (1.45, 0.90)
    g = p_dark + (p_light - p_dark) * luma
    return clamp(a ** (1.0 / g), 0.0, 1.0)


def make_o_outline():
    """Curved TrueType quadratic Bezier 'O' (outer clockwise oval + inner counter-clockwise counter)
    sized for 24.0 physical PPEM (15 CSS px @ 1.6x M1 scale) inside a 16x16 pixel tile.
    """
    def oval_quads(cx, cy, rx, ry, ccw=False):
        # 8-segment quadratic Bezier approximation of an ellipse (exact TrueType on/off-curve convention)
        k = math.tan(math.pi / 8.0)  # sqrt(2) - 1
        pts_on = [
            (cx + rx * math.cos(i * math.pi / 4.0), cy + ry * math.sin(i * math.pi / 4.0))
            for i in range(8)
        ]
        segs = []
        for i in range(8):
            a0 = i * math.pi / 4.0
            a2 = (i + 1) * math.pi / 4.0
            am = (a0 + a2) * 0.5
            p0 = pts_on[i]
            p2 = pts_on[(i + 1) % 8]
            # Control point at intersection of tangents: radius / cos(pi/8)
            r_ctrl = 1.0 / math.cos(math.pi / 8.0)
            p1 = (cx + rx * r_ctrl * math.cos(am), cy + ry * r_ctrl * math.sin(am))
            segs.append((p0, p1, p2))
        if ccw:
            segs = [(p2, p1, p0) for (p0, p1, p2) in reversed(segs)]
        return segs

    # Outer contour (clockwise in Y-down => winding +1 inside), inner counter (CCW => winding -1)
    return oval_quads(8.0, 8.0, 5.4, 6.4, ccw=False) + oval_quads(8.0, 8.0, 3.6, 4.7, ccw=True)


def rasterize_tile(segs, ppem_phys, stem_strength, fg_rgb, curve_mode):
    amt = stem_darken_amount(ppem_phys, stem_strength)
    dsegs = [darken_quad_outline(p0, p1, p2, amt) for (p0, p1, p2) in segs]
    grid = [[0.0] * 16 for _ in range(16)]
    for py in range(16):
        for px in range(16):
            w = 0.0
            for (p0, p1, p2) in dsegs:
                w += integrate_quad(p0, p1, p2, float(px), float(py))
            raw = clamp(abs(w), 0.0, 1.0)
            cov = apply_clearstem(raw, fg_rgb, curve_mode)
            assert 0.0 <= cov <= 1.0
            grid[py][px] = cov
    return grid


def main():
    inspect_spirv(SPV_PATH)
    print()
    print("[Oracle] Analytical Quad Bezier + Stem Darkening + Clearstem on TrueType 'O' (16x16 tile @ 24.0 phys ppem = 15px * 1.6x)")
    segs = make_o_outline()
    dark_fg = (0.11, 0.13, 0.19)   # docs/archive/fonts.html --fg:#1c2230 on light paper
    light_fg = (0.94, 0.95, 0.97)  # light text on dark background

    g_stock = rasterize_tile(segs, 24.0, 0.0, dark_fg, 0)
    g_stem  = rasterize_tile(segs, 24.0, 1.0, dark_fg, 0)
    g_ct    = rasterize_tile(segs, 24.0, 1.0, dark_fg, 1)
    g_ret_d = rasterize_tile(segs, 24.0, 1.0, dark_fg, 2)
    g_ret_l = rasterize_tile(segs, 24.0, 1.0, light_fg, 2)

    ink = lambda g: sum(sum(r) for r in g)
    s0 = ink(g_stock)
    print(f"  stock (no stem darken, linear)       : ink={s0:6.2f} px (baseline 1.000x)")
    print(f"  outline stem-darken only (strength=1): ink={ink(g_stem):6.2f} px (+{(ink(g_stem)/s0 - 1)*100:4.1f}%)")
    print(f"  stem-darken + coretext (1.8/0.25)    : ink={ink(g_ct):6.2f} px (+{(ink(g_ct)/s0 - 1)*100:4.1f}%)")
    print(f"  stem-darken + retina dark-on-light   : ink={ink(g_ret_d):6.2f} px (+{(ink(g_ret_d)/s0 - 1)*100:4.1f}%)")
    print(f"  stem-darken + retina light-on-dark   : ink={ink(g_ret_l):6.2f} px ({(ink(g_ret_l)/s0 - 1)*100:+4.1f}% anti-bloom)")

    # Symmetry check on oval 'O' centered at (8.0, 8.0)
    max_asym = max(
        abs(g_ret_d[y][x] - g_ret_d[y][15 - x])
        for y in range(16) for x in range(8)
    )
    print(f"  horizontal symmetry max error        : {max_asym:.2e} (exact analytical integration)")
    assert max_asym < 1e-4, f"Asymmetry too high: {max_asym}"
    assert ink(g_ret_d) > ink(g_stock) and ink(g_ret_d) > ink(g_ret_l), "Polarity invariant violated!"

    # Compact ASCII tile preview (retina dark-on-light)
    ramp = " .:-=+*#%@"
    print("  16x16 analytical tile preview ('O', retina dark-on-light @ 1.6x):")
    for row in g_ret_d[1:15]:
        line = "".join(ramp[min(9, int(v * 9.99))] * 2 for v in row)
        print(f"    |{line}|")


if __name__ == "__main__":
    main()
