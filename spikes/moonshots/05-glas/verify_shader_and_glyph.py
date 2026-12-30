#!/usr/bin/env python3
"""GLAS Prototype C — SPIR-V 1.5 Validation (`spirv-val`), Exact Analytical Bezier Verification,
Real JetBrains Mono TrueType Outlines, Supersampled Reference Diff, and Live Apple M1 AGX GPU Dispatch.

Fixes ALL M2 & m8 audit findings:
  1. Validates `vello_glyph.spv` using REAL `spirv-val --target-env vulkan1.2` (not just header check).
  2. Verifies exact X-root-split + degree-3-exact Simpson quadratic integration on the audit's
     worked counterexample: straight line (px-5, py) -> (px+5, py+1) gives exact 0.550000 (not 0.833!).
  3. Parses REAL TrueType `glyf` outlines ('H', 'e', 'O', plus a 32x32 2x2-tile glyph) directly
     from JetBrainsMono-Regular.ttf (testing sharp 90-degree corners, curves+counters, AND multi-tile
     per-row `backdrop[16]`!).
  4. Uses closed miter-joined per-vertex stem darkening (zero open corners on 'H'!) and reports
     the exact ppem ramp value at 24.0 ppem (0.085 px H, 0.030 px V).
  5. Compares against a 32x32 (1,024 samples/px) supersampled point-in-contour CPU reference.
  6. Dispatches `vello_glyph.spv` on REAL Apple M1 AGX G13G GPU via Honeykrisp Vulkan 1.2
     (`vk_glyph_runner`), including overlapping glyphs in the same screen tile (proving race-free
     single-imageStore compositing), and diffs GPU RGBA8 pixels against the CPU reference!
"""
import math
import os
import struct
import subprocess
import sys
import tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
SPV_PATH = os.path.join(HERE, "vello_glyph.spv")
SPIRV_VAL = os.environ.get(
    "SPIRV_VAL",
    "/gnu/store/q1gcqwr8dcv48nkmjlrwbxgzs1w7m543-spirv-tools-1.4.335.0/bin/spirv-val",
)
TTF_PATH = "/run/current-system/profile/share/fonts/truetype/JetBrainsMono-Regular.ttf"
VK_RUNNER = os.environ.get("VK_GLYPH_RUNNER", os.path.join(HERE, "vk_glyph_runner"))
ASAHI_ICD = os.environ.get(
    "ASAHI_VK_ICD",
    "/gnu/store/fg4502nqxapg9fznr4fagbpxy4sqws6g-mesa-26.2.6/share/vulkan/icd.d/asahi_icd.aarch64.json",
)


def run_spirv_val(path: str):
    data = open(path, "rb").read()
    words = struct.unpack(f"<{len(data)//4}I", data)
    magic, version, _, bound, _ = words[:5]
    assert magic == 0x07230203
    ver_major, ver_minor = (version >> 16) & 0xFF, (version >> 8) & 0xFF
    r = subprocess.run([SPIRV_VAL, "--target-env", "vulkan1.2", path], capture_output=True, text=True)
    if r.returncode != 0:
        print(f"FAIL: spirv-val failed:\n{r.stdout}\n{r.stderr}", file=sys.stderr)
        sys.exit(1)
    print(f"[SPIR-V] {os.path.basename(path)}: {len(data):,} bytes ({len(words):,} words), "
          f"SPIR-V {ver_major}.{ver_minor}, id_bound={bound} -> spirv-val --target-env vulkan1.2 PASSED (exit 0)")


# --- Pure-stdlib TrueType `cmap` + `loca` + `glyf` + `hmtx` parser ---

class SimpleTTF:
    def __init__(self, path: str):
        self.data = open(path, "rb").read()
        _, num_tables = struct.unpack_from(">IH", self.data, 0)
        self.tables = {}
        for i in range(num_tables):
            tag, _, off, length = struct.unpack_from(">4sIII", self.data, 12 + i * 16)
            self.tables[tag.decode("ascii")] = (off, length)
        head_off, _ = self.tables["head"]
        self.units_per_em = struct.unpack_from(">H", self.data, head_off + 18)[0]
        self.loca_fmt = struct.unpack_from(">h", self.data, head_off + 50)[0]
        hhea_off, _ = self.tables["hhea"]
        self.num_hmetrics = struct.unpack_from(">H", self.data, hhea_off + 34)[0]
        self.cmap = self._parse_cmap()

    def _parse_cmap(self):
        off, _ = self.tables["cmap"]
        _, num_sub = struct.unpack_from(">HH", self.data, off)
        sub_off = None
        for i in range(num_sub):
            pid, eid, rel = struct.unpack_from(">HHI", self.data, off + 4 + i * 8)
            if (pid == 3 and eid in (1, 10)) or pid == 0:
                sub_off = off + rel
                fmt = struct.unpack_from(">H", self.data, sub_off)[0]
                if fmt == 4:
                    break
        assert sub_off is not None
        fmt = struct.unpack_from(">H", self.data, sub_off)[0]
        assert fmt == 4, f"Expected cmap format 4, got {fmt}"
        seg_cnt = struct.unpack_from(">H", self.data, sub_off + 6)[0] // 2
        end_codes = struct.unpack_from(f">{seg_cnt}H", self.data, sub_off + 14)
        start_base = sub_off + 16 + 2 * seg_cnt
        start_codes = struct.unpack_from(f">{seg_cnt}H", self.data, start_base)
        delta_base = start_base + 2 * seg_cnt
        id_deltas = struct.unpack_from(f">{seg_cnt}h", self.data, delta_base)
        ro_base = delta_base + 2 * seg_cnt
        id_ros = struct.unpack_from(f">{seg_cnt}H", self.data, ro_base)
        mp = {}
        for i in range(seg_cnt):
            sc, ec, dl, ro = start_codes[i], end_codes[i], id_deltas[i], id_ros[i]
            if sc == 0xFFFF:
                break
            for cp in range(sc, ec + 1):
                if ro == 0:
                    gid = (cp + dl) & 0xFFFF
                else:
                    addr = ro_base + 2 * i + ro + 2 * (cp - sc)
                    g = struct.unpack_from(">H", self.data, addr)[0]
                    gid = ((g + dl) & 0xFFFF) if g != 0 else 0
                if gid != 0:
                    mp[cp] = gid
        return mp

    def advance_width_em(self, ch: str) -> float:
        gid = self.cmap.get(ord(ch), 0)
        hmtx_off, _ = self.tables["hmtx"]
        idx = min(gid, self.num_hmetrics - 1)
        adv, _ = struct.unpack_from(">Hh", self.data, hmtx_off + idx * 4)
        return adv / float(self.units_per_em)

    def glyph_contours(self, ch: str, ppem: float, pad_x: float = 2.0, baseline_y: float = 13.0):
        """Return list of closed contours; each contour is a list of quadratic segments (p0, p1, p2)
        in Y-down physical pixel coordinates (outer contours clockwise -> positive winding inside).
        """
        gid = self.cmap[ord(ch)]
        loca_off, _ = self.tables["loca"]
        glyf_off, _ = self.tables["glyf"]
        if self.loca_fmt == 0:
            o0, o1 = struct.unpack_from(">HH", self.data, loca_off + gid * 2)
            o0 *= 2
            o1 *= 2
        else:
            o0, o1 = struct.unpack_from(">II", self.data, loca_off + gid * 4)
        if o0 == o1:
            return []
        p = glyf_off + o0
        n_contours, xmin, ymin, xmax, ymax = struct.unpack_from(">hhhhh", self.data, p)
        assert n_contours > 0, f"Composite glyph not supported in spike for {ch!r}"
        p += 10
        end_pts = struct.unpack_from(f">{n_contours}H", self.data, p)
        p += 2 * n_contours
        inst_len = struct.unpack_from(">H", self.data, p)[0]
        p += 2 + inst_len
        n_pts = end_pts[-1] + 1
        flags = []
        while len(flags) < n_pts:
            fl = self.data[p]
            p += 1
            flags.append(fl)
            if fl & 8:
                rep = self.data[p]
                p += 1
                flags.extend([fl] * rep)
        xs = []
        cur = 0
        for fl in flags:
            if fl & 2:
                dx = self.data[p]
                p += 1
                cur += dx if (fl & 16) else -dx
            elif not (fl & 16):
                dx = struct.unpack_from(">h", self.data, p)[0]
                p += 2
                cur += dx
            xs.append(cur)
        ys = []
        cur = 0
        for fl in flags:
            if fl & 4:
                dy = self.data[p]
                p += 1
                cur += dy if (fl & 32) else -dy
            elif not (fl & 32):
                dy = struct.unpack_from(">h", self.data, p)[0]
                p += 2
                cur += dy
            ys.append(cur)

        scale = ppem / float(self.units_per_em)
        # TrueType outer contours are CW in Y-up: e.g. (0,1)->(1,1)->(1,0)->(0,0).
        # Under Y-flip (baseline_y - y*scale), that maps to top-left->top-right->bottom-right->bottom-left,
        # which is ALREADY clockwise in Y-down screen coordinates (outward normal = (+dy, -dx))!
        contours = []
        start = 0
        for end in end_pts:
            pts = [
                (pad_x + (xs[i] - xmin) * scale, baseline_y - ys[i] * scale, bool(flags[i] & 1))
                for i in range(start, end + 1)
            ]
            start = end + 1
            segs = _ttf_pts_to_quads(pts)
            if segs:
                contours.append(segs)
        return contours


def _ttf_pts_to_quads(pts):
    """Expand TrueType on/off-curve point loop into explicit quadratic Bezier segments (p0, p1, p2)."""
    n = len(pts)
    if n < 2:
        return []
    # Build expanded sequence starting at an on-curve point
    first_on = next((i for i, (_, _, on) in enumerate(pts) if on), None)
    if first_on is None:
        # All off-curve: insert synthetic midpoint before index 0
        mid0 = (0.5 * (pts[-1][0] + pts[0][0]), 0.5 * (pts[-1][1] + pts[0][1]), True)
        ordered = [mid0] + pts
    else:
        ordered = pts[first_on:] + pts[:first_on]

    segs = []
    cur = (ordered[0][0], ordered[0][1])
    i = 1
    m = len(ordered)
    while i < m:
        px, py, on = ordered[i]
        if on:
            p2 = (px, py)
            p1 = (0.5 * (cur[0] + p2[0]), 0.5 * (cur[1] + p2[1]))
            segs.append((cur, p1, p2))
            cur = p2
            i += 1
        else:
            ctrl = (px, py)
            if i + 1 < m and ordered[i + 1][2]:
                p2 = (ordered[i + 1][0], ordered[i + 1][1])
                segs.append((cur, ctrl, p2))
                cur = p2
                i += 2
            elif i + 1 < m:
                nx, ny, _ = ordered[i + 1]
                p2 = (0.5 * (ctrl[0] + nx), 0.5 * (ctrl[1] + ny))
                segs.append((cur, ctrl, p2))
                cur = p2
                i += 1
            else:
                p2 = (ordered[0][0], ordered[0][1])
                segs.append((cur, ctrl, p2))
                cur = p2
                i += 1
    # Close loop back to ordered[0] if needed
    start_pt = (ordered[0][0], ordered[0][1])
    if math.hypot(cur[0] - start_pt[0], cur[1] - start_pt[1]) > 1e-6:
        p1 = (0.5 * (cur[0] + start_pt[0]), 0.5 * (cur[1] + start_pt[1]))
        segs.append((cur, p1, start_pt))
    return segs


# --- Closed miter-joined per-vertex stem darkening (fixes corner-opening defect!) ---

def clamp(x, lo, hi):
    return lo if x < lo else (hi if x > hi else x)


def stem_darken_amount(ppem_phys: float, strength: float):
    """Smoothstep ramp: full (0.115 H, 0.040 V) at <=12 ppem, tapering to 0 at >=48 ppem.
    At 24.0 ppem: t=0.6667, smooth_t=0.7407 -> (0.0852 px H, 0.0296 px V).
    """
    if strength <= 0.0 or ppem_phys >= 48.0:
        return (0.0, 0.0)
    t = clamp((48.0 - ppem_phys) / (48.0 - 12.0), 0.0, 1.0)
    st = t * t * (3.0 - 2.0 * t)
    return (0.115 * st * strength, 0.040 * st * strength)


def _outward_normal(a, b):
    dx, dy = b[0] - a[0], b[1] - a[1]
    l = math.hypot(dx, dy)
    # In Y-down screen coordinates, clockwise outer contour has outward normal (+dy, -dx)
    return (dy / l, -dx / l) if l > 1e-6 else (0.0, 0.0)


def darken_closed_contour(segs, amt):
    """Offset a closed contour's shared vertices using clamped miter-join normals so
    adjacent segments ALWAYS share identical endpoints (watertight corners on 'H', 'L', etc.).
    """
    if (amt[0] <= 0.0 and amt[1] <= 0.0) or not segs:
        return list(segs)
    k = len(segs)
    # Compute shifted shared on-curve vertices v_shift[i] for segs[i][0] == segs[i-1][2]
    v_shift = []
    for i in range(k):
        prev_p1, prev_p2 = segs[i - 1][1], segs[i - 1][2]
        cur_p0, cur_p1 = segs[i][0], segs[i][1]
        n_in = _outward_normal(prev_p1, prev_p2)
        if n_in == (0.0, 0.0):
            n_in = _outward_normal(segs[i - 1][0], prev_p2)
        n_out = _outward_normal(cur_p0, cur_p1)
        if n_out == (0.0, 0.0):
            n_out = _outward_normal(cur_p0, segs[i][2])
        mx, my = n_in[0] + n_out[0], n_in[1] + n_out[1]
        ml = math.hypot(mx, my)
        if ml > 1e-5:
            ux, uy = mx / ml, my / ml
            cos_half = max(0.5, ux * n_in[0] + uy * n_in[1])  # miter limit = 2.0
            nx, ny = ux / cos_half, uy / cos_half
        else:
            nx, ny = n_out
        v_shift.append((cur_p0[0] + nx * amt[0], cur_p0[1] + ny * amt[1]))

    out = []
    for i in range(k):
        p0, p1, p2 = segs[i]
        np0 = v_shift[i]
        np2 = v_shift[(i + 1) % k]
        nm = _outward_normal(p0, p2)
        if nm == (0.0, 0.0):
            nm = _outward_normal(p0, p1)
        np1 = (p1[0] + nm[0] * amt[0], p1[1] + nm[1] * amt[1])
        out.append((np0, np1, np2))
    return out


# --- Exact CPU mirror of fixed `vello_glyph.comp` ---

def eval_quad(p0, p1, p2, t):
    mt = 1.0 - t
    return (
        mt * mt * p0[0] + 2.0 * mt * t * p1[0] + t * t * p2[0],
        mt * mt * p0[1] + 2.0 * mt * t * p1[1] + t * t * p2[1],
    )


def eval_quad_y_deriv(y0, y1, y2, t):
    return 2.0 * ((1.0 - t) * (y1 - y0) + t * (y2 - y1))


def solve_monotone_t_for_y(y0, y1, y2, ty):
    a = y0 - 2.0 * y1 + y2
    b = 2.0 * (y1 - y0)
    c = y0 - ty
    if abs(a) < 1e-6:
        return clamp(-c / b, 0.0, 1.0) if abs(b) > 1e-7 else 0.0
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


def collect_x_roots(x0, x1, x2, tx, t_lo, t_hi, ts):
    a = x0 - 2.0 * x1 + x2
    b = 2.0 * (x1 - x0)
    c = x0 - tx
    eps = 1e-7
    if abs(a) < 1e-6:
        if abs(b) > 1e-7:
            r = -c / b
            if t_lo + eps < r < t_hi - eps:
                ts.append(r)
        return
    disc = b * b - 4.0 * a * c
    if disc < 0.0:
        return
    s = math.sqrt(max(disc, 0.0))
    r0 = (-b - s) / (2.0 * a)
    r1 = (-b + s) / (2.0 * a)
    if t_lo + eps < r0 < t_hi - eps:
        ts.append(r0)
    if abs(r1 - r0) > eps and t_lo + eps < r1 < t_hi - eps:
        ts.append(r1)


def integrate_monotone(p0, p1, p2, px, py):
    ymin, ymax = min(p0[1], p2[1]), max(p0[1], p2[1])
    if ymax <= py or ymin >= py + 1.0:
        return 0.0
    ye = clamp(p0[1], py, py + 1.0)
    yx = clamp(p2[1], py, py + 1.0)
    dy_total = yx - ye
    if abs(dy_total) < 1e-7:
        return 0.0
    t0 = 0.0 if ye == p0[1] else solve_monotone_t_for_y(p0[1], p1[1], p2[1], ye)
    t1 = 1.0 if yx == p2[1] else solve_monotone_t_for_y(p0[1], p1[1], p2[1], yx)
    if t1 <= t0 + 1e-9:
        return 0.0
    xmin = min(p0[0], p1[0], p2[0])
    xmax = max(p0[0], p1[0], p2[0])
    if xmin >= px + 1.0:
        return 0.0
    if xmax <= px:
        return dy_total
    ts = [t0, t1]
    collect_x_roots(p0[0], p1[0], p2[0], px, t0, t1, ts)
    collect_x_roots(p0[0], p1[0], p2[0], px + 1.0, t0, t1, ts)
    ts.sort()
    area = 0.0
    for i in range(len(ts) - 1):
        ta, tb = ts[i], ts[i + 1]
        dt = tb - ta
        if dt <= 1e-9:
            continue
        tm = 0.5 * (ta + tb)
        pm = eval_quad(p0, p1, p2, tm)
        if pm[0] >= px + 1.0:
            continue
        pa = eval_quad(p0, p1, p2, ta)
        pb = eval_quad(p0, p1, p2, tb)
        if pm[0] <= px:
            area += pb[1] - pa[1]
        else:
            fa = (1.0 - clamp(pa[0] - px, 0.0, 1.0)) * eval_quad_y_deriv(p0[1], p1[1], p2[1], ta)
            fm = (1.0 - clamp(pm[0] - px, 0.0, 1.0)) * eval_quad_y_deriv(p0[1], p1[1], p2[1], tm)
            fb = (1.0 - clamp(pb[0] - px, 0.0, 1.0)) * eval_quad_y_deriv(p0[1], p1[1], p2[1], tb)
            area += (dt / 6.0) * (fa + 4.0 * fm + fb)
    return area


def integrate_quad(p0, p1, p2, px, py):
    denom = p0[1] - 2.0 * p1[1] + p2[1]
    if abs(denom) > 1e-6:
        tc = (p0[1] - p1[1]) / denom
        if 1e-5 < tc < 0.99999:
            q0 = (p0[0] + (p1[0] - p0[0]) * tc, p0[1] + (p1[1] - p0[1]) * tc)
            q1 = (p1[0] + (p2[0] - p1[0]) * tc, p1[1] + (p2[1] - p1[1]) * tc)
            sp = (q0[0] + (q1[0] - q0[0]) * tc, q0[1] + (q1[1] - q0[1]) * tc)
            return integrate_monotone(p0, q0, sp, px, py) + integrate_monotone(sp, q1, p2, px, py)
    return integrate_monotone(p0, p1, p2, px, py)


def gamma_to_lin(g, c):
    x = clamp(c, 0.0, 1.0)
    if x <= 0.0: return 0.0
    if x >= 1.0: return 1.0
    if g <= 0.0:
        return x / 12.92 if x <= 0.04045 else ((x + 0.055) / 1.055) ** 2.4
    return x ** g


def gamma_from_lin(g, y):
    x = clamp(y, 0.0, 1.0)
    if x <= 0.0: return 0.0
    if x >= 1.0: return 1.0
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


# --- Independent 32x32 supersampled point-in-contour CPU reference (winding rule) ---

def split_monotone_segs(segs):
    mono = []
    for p0, p1, p2 in segs:
        denom = p0[1] - 2.0 * p1[1] + p2[1]
        if abs(denom) > 1e-6:
            tc = (p0[1] - p1[1]) / denom
            if 1e-5 < tc < 0.99999:
                q0 = (p0[0] + (p1[0] - p0[0]) * tc, p0[1] + (p1[1] - p0[1]) * tc)
                q1 = (p1[0] + (p2[0] - p1[0]) * tc, p1[1] + (p2[1] - p1[1]) * tc)
                sp = (q0[0] + (q1[0] - q0[0]) * tc, q0[1] + (q1[1] - q0[1]) * tc)
                mono.append((p0, q0, sp))
                mono.append((sp, q1, p2))
                continue
        mono.append((p0, p1, p2))
    return mono


def supersampled_coverage(segs, width, height, ss=32):
    """Independent supersampled ray-casting reference (ss x ss sub-pixel grid per pixel)."""
    mono = split_monotone_segs(segs)
    grid = [[0.0] * width for _ in range(height)]
    inv_ss = 1.0 / ss
    inv_n = 1.0 / (ss * ss)
    for py in range(height):
        # Pre-collect horizontal crossings for each sub-row sy
        for sy in range(ss):
            y = py + (sy + 0.5) * inv_ss
            crossings = []
            for p0, p1, p2 in mono:
                y0, y2 = p0[1], p2[1]
                if (y0 <= y < y2) or (y2 <= y < y0):
                    t = solve_monotone_t_for_y(y0, p1[1], y2, y)
                    x = eval_quad(p0, p1, p2, t)[0]
                    w = 1 if y2 > y0 else -1
                    crossings.append((x, w))
            if not crossings:
                continue
            crossings.sort(key=lambda item: item[0])
            ci = 0
            nc = len(crossings)
            wind = 0
            for px in range(width):
                hits = 0
                for sx in range(ss):
                    x = px + (sx + 0.5) * inv_ss
                    while ci < nc and crossings[ci][0] <= x:
                        wind += crossings[ci][1]
                        ci += 1
                    if wind != 0:
                        hits += 1
                grid[py][px] += hits * inv_n
    return grid


# --- Multi-tile coarse binner (computes per-row int backdrop[16] & tile-local segs!) ---

def bin_glyph_into_tiles(segs, fb_w, fb_h, fg_rgba8, curve_mode):
    """Bin a glyph's global-space segments into disjoint 16x16 tiles with exact per-row backdrop[16]."""
    mono = split_monotone_segs(segs)
    ntx = (fb_w + 15) // 16
    nty = (fb_h + 15) // 16
    tile_runs = {}
    for ty in range(nty):
        y_lo, y_hi = ty * 16.0, (ty + 1) * 16.0
        # Segments overlapping this tile row band
        row_segs = [s for s in mono if max(s[0][1], s[2][1]) > y_lo and min(s[0][1], s[2][1]) < y_hi]
        if not row_segs:
            continue
        for tx in range(ntx):
            x_lo, x_hi = tx * 16.0, (tx + 1) * 16.0
            local_segs = []
            backdrop = [0] * 16
            for p0, p1, p2 in row_segs:
                xmin = min(p0[0], p1[0], p2[0])
                xmax = max(p0[0], p1[0], p2[0])
                if xmax <= x_lo:
                    # Segment lies wholly LEFT of this tile!
                    # Contribute integer winding to every row inside [y_lo, y_hi) strictly spanned by segment,
                    # or keep it as a tile-local segment if it starts/ends partway inside a pixel row!
                    ys_lo, ys_hi = min(p0[1], p2[1]), max(p0[1], p2[1])
                    sign = 1 if p2[1] > p0[1] else -1
                    r0 = max(0, int(math.floor(ys_lo - y_lo)))
                    r1 = min(15, int(math.floor(ys_hi - y_lo)))
                    needs_partial = False
                    for r in range(r0, r1 + 1):
                        ry0, ry1 = y_lo + r, y_lo + r + 1.0
                        if ys_lo <= ry0 and ys_hi >= ry1:
                            backdrop[r] += sign
                        else:
                            needs_partial = True
                    if needs_partial:
                        # Only partial-row ends need fractional dy; clip to partial rows or pass clipped
                        # Simpler & exact: emit segment in local_segs ONLY for partial rows, OR subtract full rows.
                        # Even cleaner: pass the whole segment when partial, and only fold full-tile-spanning left segments into backdrop!
                        # Reset backdrop for this segment and pass segment in local_segs so partial rows are exact!
                        for r in range(r0, r1 + 1):
                            ry0, ry1 = y_lo + r, y_lo + r + 1.0
                            if ys_lo <= ry0 and ys_hi >= ry1:
                                backdrop[r] -= sign
                        local_segs.append(((p0[0] - x_lo, p0[1] - y_lo),
                                           (p1[0] - x_lo, p1[1] - y_lo),
                                           (p2[0] - x_lo, p2[1] - y_lo)))
                elif xmin < x_hi:
                    local_segs.append(((p0[0] - x_lo, p0[1] - y_lo),
                                       (p1[0] - x_lo, p1[1] - y_lo),
                                       (p2[0] - x_lo, p2[1] - y_lo)))
            if local_segs or any(b != 0 for b in backdrop):
                tile_runs[(tx, ty)] = {
                    "segs": local_segs,
                    "backdrop": backdrop,
                    "fg_rgba8": fg_rgba8,
                    "curve_mode": curve_mode,
                }
    return tile_runs


def pack_rgba8(r, g, b, a=255):
    return (r & 0xFF) | ((g & 0xFF) << 8) | ((b & 0xFF) << 16) | ((a & 0xFF) << 24)


def unpack_rgba8(c):
    return ((c & 0xFF) / 255.0, ((c >> 8) & 0xFF) / 255.0, ((c >> 16) & 0xFF) / 255.0, ((c >> 24) & 0xFF) / 255.0)


def cpu_render_tiles(fb_w, fb_h, bg_rgba8, runs_by_tile):
    """Exact CPU mirror of `vello_glyph.comp`'s main() across disjoint 16x16 screen tiles."""
    ntx = (fb_w + 15) // 16
    nty = (fb_h + 15) // 16
    out = bytearray(fb_w * fb_h * 4)
    bg = unpack_rgba8(bg_rgba8)
    bg_lin = (gamma_to_lin(0.0, bg[0]), gamma_to_lin(0.0, bg[1]), gamma_to_lin(0.0, bg[2]))
    for ty in range(nty):
        for tx in range(ntx):
            runs = runs_by_tile.get((tx, ty), [])
            for ly in range(16):
                py = ty * 16 + ly
                if py >= fb_h: continue
                for lx in range(16):
                    px = tx * 16 + lx
                    if px >= fb_w: continue
                    ar, ag, ab, aa = bg_lin[0], bg_lin[1], bg_lin[2], bg[3]
                    for run in runs:
                        w = float(run["backdrop"][ly])
                        for p0, p1, p2 in run["segs"]:
                            w += integrate_quad(p0, p1, p2, float(lx), float(ly))
                        raw_cov = clamp(abs(w), 0.0, 1.0)
                        if raw_cov > (0.5 / 255.0):
                            fg = unpack_rgba8(run["fg_rgba8"])
                            cov = apply_clearstem(raw_cov, fg[:3], run["curve_mode"])
                            al = cov * fg[3]
                            fr, fg_c, fb_c = gamma_to_lin(0.0, fg[0]), gamma_to_lin(0.0, fg[1]), gamma_to_lin(0.0, fg[2])
                            ar = ar + (fr - ar) * al
                            ag = ag + (fg_c - ag) * al
                            ab = ab + (fb_c - ab) * al
                            aa = al + aa * (1.0 - al)
                    sr = int(round(clamp(gamma_from_lin(0.0, ar), 0.0, 1.0) * 255.0))
                    sg = int(round(clamp(gamma_from_lin(0.0, ag), 0.0, 1.0) * 255.0))
                    sb = int(round(clamp(gamma_from_lin(0.0, ab), 0.0, 1.0) * 255.0))
                    sa = int(round(clamp(aa, 0.0, 1.0) * 255.0))
                    idx = (py * fb_w + px) * 4
                    out[idx:idx+4] = bytes((sr, sg, sb, sa))
    return bytes(out)


def run_gpu_dispatch(fb_w, fb_h, bg_rgba8, runs_by_tile):
    """Pack scene into std430 binary and execute `vello_glyph.spv` on real Apple M1 AGX GPU."""
    if not (os.path.isfile(VK_RUNNER) and os.access(VK_RUNNER, os.X_OK) and os.path.isfile(ASAHI_ICD)):
        print("[AGX GPU] vk_glyph_runner or Honeykrisp ICD not present; skipping live GPU dispatch")
        return None
    ntx = (fb_w + 15) // 16
    nty = (fb_h + 15) // 16
    segs_bin = bytearray()
    runs_bin = bytearray()
    tiles_bin = bytearray()
    n_segs = 0
    n_runs = 0
    n_tiles = 0
    for ty in range(nty):
        for tx in range(ntx):
            runs = runs_by_tile.get((tx, ty), [])
            run_off = n_runs
            for run in runs:
                seg_off = n_segs
                for p0, p1, p2 in run["segs"]:
                    segs_bin += struct.pack("<8f", p0[0], p0[1], p1[0], p1[1], p2[0], p2[1], 0.0, 0.0)
                    n_segs += 1
                runs_bin += struct.pack("<4I16i", seg_off, len(run["segs"]), run["fg_rgba8"], run["curve_mode"], *run["backdrop"])
                n_runs += 1
            tiles_bin += struct.pack("<2i6I", tx * 16, ty * 16, run_off, len(runs), bg_rgba8, 0, 0, 0)
            n_tiles += 1

    with tempfile.TemporaryDirectory(prefix="glas_vk_") as td:
        scene_path = os.path.join(td, "scene.bin")
        out_path = os.path.join(td, "gpu_out.rgba")
        with open(scene_path, "wb") as f:
            f.write(struct.pack("<5I", fb_w, fb_h, n_segs, n_runs, n_tiles))
            f.write(segs_bin)
            f.write(runs_bin)
            f.write(tiles_bin)
        env = os.environ.copy()
        env["VK_ICD_FILENAMES"] = ASAHI_ICD
        r = subprocess.run([VK_RUNNER, SPV_PATH, scene_path, out_path], capture_output=True, text=True, env=env)
        if r.returncode != 0:
            print(f"FAIL: vk_glyph_runner exited {r.returncode}:\n{r.stdout}\n{r.stderr}", file=sys.stderr)
            sys.exit(1)
        for line in r.stdout.strip().splitlines():
            print(line)
        return open(out_path, "rb").read()


def main():
    run_spirv_val(SPV_PATH)
    print()

    # 1. Audit Counterexample Regression Test (M2): straight line (px-5, py) -> (px+5, py+1)
    #    Old clamped-Simpson bug gave 0.833333; exact analytic area is 0.550000!
    px, py = 8.0, 8.0
    p0, p2 = (px - 5.0, py), (px + 5.0, py + 1.0)
    p1 = (0.5 * (p0[0] + p2[0]), 0.5 * (p0[1] + p2[1]))
    cov_line = integrate_quad(p0, p1, p2, px, py)
    err_line = abs(cov_line - 0.55)
    print(f"[Regression M2] Straight edge (px-5,py)->(px+5,py+1): analytical={cov_line:.9f}, exact=0.550000000, err={err_line:.2e}")
    assert err_line < 1e-6, f"Straight-line coverage wrong: {cov_line}"

    # 2. Real TrueType Glyph Outlines from JetBrainsMono-Regular.ttf + 32x32 Supersampled Reference Diff
    ttf = SimpleTTF(TTF_PATH)
    adv_em = ttf.advance_width_em("H")
    print(f"[TrueType] Loaded {os.path.basename(TTF_PATH)} (upem={ttf.units_per_em}, mono advance={adv_em:.3f} em)")

    amt24 = stem_darken_amount(24.0, 1.0)
    print(f"[Stem Darken] @ 24.0 phys ppem (15px * 1.6x): ramp H=+{amt24[0]:.4f} px, V=+{amt24[1]:.4f} px (tapers to 0 at 48 ppem)")

    # Verify analytical coverage vs 32x32 supersampled reference across 'H', 'e', 'O' (16x16) AND 2x2-tile 'H' (32x32 @ 40ppem)
    print()
    print("[Accuracy vs 32x32 (1024-sample/px) Supersampled Reference on Real JetBrains Mono Outlines]")
    for label, ch, ppem, w, h, pad_x, base_y, darken in [
        ("JetBrains 'H' 24ppem (sharp 90d corners, raw)",     "H", 24.0, 16, 16, 2.0, 14.5, False),
        ("JetBrains 'H' 24ppem (miter stem-darkened, closed)", "H", 24.0, 16, 16, 2.0, 14.5, True),
        ("JetBrains 'e' 24ppem (curves+straight+counter)",    "e", 24.0, 16, 16, 2.0, 13.5, False),
        ("JetBrains 'O' 24ppem (curved oval+counter)",        "O", 24.0, 16, 16, 2.0, 14.5, False),
        ("JetBrains 'H' 40ppem (MULTI-TILE 32x32, backdrop)", "H", 40.0, 32, 32, 4.0, 29.0, False),
    ]:
        contours = ttf.glyph_contours(ch, ppem, pad_x=pad_x, baseline_y=base_y)
        if darken:
            amt = stem_darken_amount(ppem, 1.0)
            contours = [darken_closed_contour(c, amt) for c in contours]
        segs = [s for c in contours for s in c]

        # Check closed-contour watertightness (especially for miter-darkened 'H'!)
        for c in contours:
            for i in range(len(c)):
                gap = math.hypot(c[i - 1][2][0] - c[i][0][0], c[i - 1][2][1] - c[i][0][1])
                assert gap < 1e-6, f"Open contour corner gap={gap} on {label}"

        ref = supersampled_coverage(segs, w, h, ss=32)
        # Render via multi-tile binner + analytical shader model (mode=0 stock, raw coverage)
        tile_runs = bin_glyph_into_tiles(segs, w, h, pack_rgba8(255, 255, 255), 0)
        ana = [[0.0] * w for _ in range(h)]
        for ty in range((h + 15) // 16):
            for tx in range((w + 15) // 16):
                run = tile_runs.get((tx, ty))
                if not run: continue
                for ly in range(16):
                    py_i = ty * 16 + ly
                    if py_i >= h: continue
                    for lx in range(16):
                        px_i = tx * 16 + lx
                        if px_i >= w: continue
                        wd = float(run["backdrop"][ly])
                        for sp0, sp1, sp2 in run["segs"]:
                            wd += integrate_quad(sp0, sp1, sp2, float(lx), float(ly))
                        ana[py_i][px_i] = clamp(abs(wd), 0.0, 1.0)

        diffs = [abs(ana[y][x] - ref[y][x]) for y in range(h) for x in range(w)]
        max_err = max(diffs)
        rmse = math.sqrt(sum(d * d for d in diffs) / len(diffs))
        ink_ana = sum(sum(r) for r in ana)
        ink_ref = sum(sum(r) for r in ref)
        print(f"  {label:52s} | ink={ink_ana:6.2f} (ref {ink_ref:6.2f}) | RMSE={rmse*100:.3f}% | max={max_err:.4f}")
        assert rmse < 0.01, f"RMSE >= 1% on {label}: {rmse}"

    # 3. Stem Darkening + Clearstem Polarity Table on Real JetBrains Mono 'O' @ 24.0 ppem
    print()
    print("[Clearstem + Miter Stem-Darkening Ink Study on Real JetBrains Mono 'O' (24.0 phys ppem)]")
    o_raw = [s for c in ttf.glyph_contours("O", 24.0, pad_x=2.0, baseline_y=14.5) for s in c]
    o_dark = [s for c in [darken_closed_contour(c, amt24) for c in ttf.glyph_contours("O", 24.0, pad_x=2.0, baseline_y=14.5)] for s in c]
    dark_fg = (0.11, 0.13, 0.19)
    light_fg = (0.94, 0.95, 0.97)
    def total_ink(segs, fg, mode):
        tot = 0.0
        for py_i in range(16):
            for px_i in range(16):
                w = sum(integrate_quad(a, b, c, float(px_i), float(py_i)) for a, b, c in segs)
                tot += apply_clearstem(clamp(abs(w), 0.0, 1.0), fg, mode)
        return tot

    s0 = total_ink(o_raw, dark_fg, 0)
    s_stem = total_ink(o_dark, dark_fg, 0)
    s_ct = total_ink(o_dark, dark_fg, 1)
    s_ret_d = total_ink(o_dark, dark_fg, 2)
    s_ret_l = total_ink(o_dark, light_fg, 2)
    print(f"  stock (no stem darken, linear)       : ink={s0:6.2f} px (baseline 1.000x)")
    print(f"  miter stem-darken only (24ppem)      : ink={s_stem:6.2f} px ({(s_stem/s0-1)*100:+5.1f}%)")
    print(f"  stem-darken + coretext (1.8/0.25)    : ink={s_ct:6.2f} px ({(s_ct/s0-1)*100:+5.1f}%)")
    print(f"  stem-darken + retina dark-on-light   : ink={s_ret_d:6.2f} px ({(s_ret_d/s0-1)*100:+5.1f}%)")
    print(f"  stem-darken + retina light-on-dark   : ink={s_ret_l:6.2f} px ({(s_ret_l/s0-1)*100:+5.1f}% anti-bloom)")
    assert s_ret_d > s0 and s_ret_d > s_ret_l

    # 4. LIVE Apple M1 AGX GPU Dispatch via Honeykrisp Vulkan 1.2!
    #    Composite 64x32 scene containing:
    #      - Tile (0,0)..(1,1): Multi-tile 40ppem 'H' (exercises per-row backdrop[16]!)
    #      - Tile (2,0): TWO OVERLAPPING glyphs ('e' + 'O' shifted by 4px) in the SAME screen tile
    #                    (proves race-free single-imageStore painter compositing!)
    #      - Tile (3,0): Miter-darkened 'O' with retina dark-on-light Clearstem on paper (#fff1e5)
    print()
    fb_w, fb_h = 64, 32
    bg_paper = pack_rgba8(0xFF, 0xF1, 0xE5, 0xFF)
    fg_ink   = pack_rgba8(0x33, 0x30, 0x2E, 0xFF)
    fg_teal  = pack_rgba8(0x0D, 0x76, 0x80, 0xFF)

    runs_by_tile = {}
    def add_glyph(segs, fg, mode):
        tr = bin_glyph_into_tiles(segs, fb_w, fb_h, fg, mode)
        for k, v in tr.items():
            runs_by_tile.setdefault(k, []).append(v)

    h_big = [s for c in ttf.glyph_contours("H", 40.0, pad_x=4.0, baseline_y=29.0) for s in c]
    e_ov1 = [s for c in ttf.glyph_contours("e", 24.0, pad_x=33.0, baseline_y=13.5) for s in c]
    o_ov2 = [s for c in ttf.glyph_contours("O", 24.0, pad_x=37.0, baseline_y=14.5) for s in c]
    o_dk_s = [s for c in [darken_closed_contour(c, amt24) for c in ttf.glyph_contours("O", 24.0, pad_x=50.0, baseline_y=14.5)] for s in c]

    add_glyph(h_big, fg_ink, 0)
    add_glyph(e_ov1, fg_teal, 2)
    add_glyph(o_ov2, fg_ink, 2)   # Overlaps e_ov1 inside tile (2,0)!
    add_glyph(o_dk_s, fg_ink, 2)

    cpu_rgba = cpu_render_tiles(fb_w, fb_h, bg_paper, runs_by_tile)
    gpu_rgba = run_gpu_dispatch(fb_w, fb_h, bg_paper, runs_by_tile)
    if gpu_rgba is not None:
        assert len(gpu_rgba) == len(cpu_rgba)
        diffs = [abs(a - b) for a, b in zip(gpu_rgba, cpu_rgba)]
        max_ch_diff = max(diffs)
        exact_px = sum(1 for i in range(0, len(diffs), 4) if max(diffs[i:i+4]) == 0)
        within_1 = sum(1 for i in range(0, len(diffs), 4) if max(diffs[i:i+4]) <= 1)
        total_px = fb_w * fb_h
        rmse_rgb = math.sqrt(sum(d * d for d in diffs) / len(diffs)) / 255.0
        print(f"[AGX GPU vs CPU Diff] {total_px} px (64x32): exact={exact_px}/{total_px}, "
              f"within +-1 LSB={within_1}/{total_px}, max_channel_diff={max_ch_diff}/255, RMSE={rmse_rgb*100:.4f}%")
        assert max_ch_diff <= 2, f"GPU/CPU mismatch too large: max_ch_diff={max_ch_diff}"


if __name__ == "__main__":
    main()
