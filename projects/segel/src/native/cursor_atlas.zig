const std = @import("std");
const shaders = @import("shaders_malm");

pub const CELL_PX: u32 = 64;
pub const COLS: u32 = 5;
pub const ROWS: u32 = 5;
pub const ATLAS_W: u32 = COLS * CELL_PX;
pub const ATLAS_H: u32 = ROWS * CELL_PX;
pub const LOGICAL_CANVAS: f32 = 24.0;

pub const Glyph = enum(u8) {
    default = 0,
    context_menu = 1,
    help = 2,
    pointer = 3,
    progress = 4,
    wait = 5,
    cell = 6,
    crosshair = 7,
    text = 8,
    vertical_text = 9,
    alias = 10,
    copy = 11,
    move = 12,
    no_drop = 13,
    not_allowed = 14,
    grab = 15,
    grabbing = 16,
    ew_resize = 17,
    ns_resize = 18,
    nesw_resize = 19,
    nwse_resize = 20,
    col_resize = 21,
    row_resize = 22,
    zoom_in = 23,
    zoom_out = 24,
};

pub const ShapeSpec = struct {
    glyph: u8,
    hot_x: f32,
    hot_y: f32,
};

pub fn specForShape(shape: u32) ShapeSpec {
    return switch (shape) {
        1 => .{ .glyph = 0, .hot_x = 4.0, .hot_y = 3.0 },
        2 => .{ .glyph = 1, .hot_x = 4.0, .hot_y = 3.0 },
        3 => .{ .glyph = 2, .hot_x = 4.0, .hot_y = 3.0 },
        4 => .{ .glyph = 3, .hot_x = 9.5, .hot_y = 3.2 },
        5 => .{ .glyph = 4, .hot_x = 4.0, .hot_y = 3.0 },
        6 => .{ .glyph = 5, .hot_x = 12.0, .hot_y = 12.0 },
        7 => .{ .glyph = 6, .hot_x = 12.0, .hot_y = 12.0 },
        8 => .{ .glyph = 7, .hot_x = 12.0, .hot_y = 12.0 },
        9 => .{ .glyph = 8, .hot_x = 12.0, .hot_y = 12.0 },
        10 => .{ .glyph = 9, .hot_x = 12.0, .hot_y = 12.0 },
        11 => .{ .glyph = 10, .hot_x = 4.0, .hot_y = 3.0 },
        12 => .{ .glyph = 11, .hot_x = 4.0, .hot_y = 3.0 },
        13 => .{ .glyph = 12, .hot_x = 12.0, .hot_y = 12.0 },
        14 => .{ .glyph = 13, .hot_x = 4.0, .hot_y = 3.0 },
        15 => .{ .glyph = 14, .hot_x = 12.0, .hot_y = 12.0 },
        16 => .{ .glyph = 15, .hot_x = 12.0, .hot_y = 11.5 },
        17 => .{ .glyph = 16, .hot_x = 12.0, .hot_y = 11.5 },
        18, 25, 26 => .{ .glyph = 17, .hot_x = 12.0, .hot_y = 12.0 },
        19, 22, 27 => .{ .glyph = 18, .hot_x = 12.0, .hot_y = 12.0 },
        20, 24, 28 => .{ .glyph = 19, .hot_x = 12.0, .hot_y = 12.0 },
        21, 23, 29 => .{ .glyph = 20, .hot_x = 12.0, .hot_y = 12.0 },
        30 => .{ .glyph = 21, .hot_x = 12.0, .hot_y = 12.0 },
        31 => .{ .glyph = 22, .hot_x = 12.0, .hot_y = 12.0 },
        32 => .{ .glyph = 12, .hot_x = 12.0, .hot_y = 12.0 },
        33 => .{ .glyph = 23, .hot_x = 10.2, .hot_y = 10.2 },
        34 => .{ .glyph = 24, .hot_x = 10.2, .hot_y = 10.2 },
        else => .{ .glyph = 0, .hot_x = 4.0, .hot_y = 3.0 },
    };
}

pub fn glyphUv(g: u8) [4]f32 {
    const idx: u32 = @min(@as(u32, g), COLS * ROWS - 1);
    const col: f32 = @floatFromInt(idx % COLS);
    const row: f32 = @floatFromInt(idx / COLS);
    const pad_u = 0.5 / @as(f32, @floatFromInt(ATLAS_W));
    const pad_v = 0.5 / @as(f32, @floatFromInt(ATLAS_H));
    const cell_u = @as(f32, @floatFromInt(CELL_PX)) / @as(f32, @floatFromInt(ATLAS_W));
    const cell_v = @as(f32, @floatFromInt(CELL_PX)) / @as(f32, @floatFromInt(ATLAS_H));
    return .{
        col * cell_u + pad_u,
        row * cell_v + pad_v,
        (col + 1.0) * cell_u - pad_u,
        (row + 1.0) * cell_v - pad_v,
    };
}

pub fn shapeRect(shape: u32, cx: f32, cy: f32, size_pt: f32, scale: f32) [4]f32 {
    const sp = specForShape(shape);
    const k = (size_pt / 20.0) * scale;
    const x = @round((cx - sp.hot_x * (size_pt / 20.0)) * scale);
    const y = @round((cy - sp.hot_y * (size_pt / 20.0)) * scale);
    const sz = @round(LOGICAL_CANVAS * k);
    return .{ x, y, sz, sz };
}

pub const Atlas = struct {
    pixels: []u32 = &.{},
    width: u32 = ATLAS_W,
    height: u32 = ATLAS_H,

    pub fn ensureBuilt(self: *Atlas) []const u32 {
        if (self.pixels.len == ATLAS_W * ATLAS_H) return self.pixels;
        const buf = std.heap.page_allocator.alloc(u32, ATLAS_W * ATLAS_H) catch return &.{};
        rasterizeAll(buf);
        self.pixels = buf;
        return buf;
    }

    pub fn deinit(self: *Atlas) void {
        if (self.pixels.len > 0) {
            std.heap.page_allocator.free(self.pixels);
            self.pixels = &.{};
        }
    }
};

var global_atlas: Atlas = .{};

pub fn sharedPixels() []const u32 {
    return global_atlas.ensureBuilt();
}

const Vec2 = [2]f32;

inline fn dot(a: Vec2, b: Vec2) f32 {
    return a[0] * b[0] + a[1] * b[1];
}

inline fn sub(a: Vec2, b: Vec2) Vec2 {
    return .{ a[0] - b[0], a[1] - b[1] };
}

inline fn len(a: Vec2) f32 {
    return @sqrt(a[0] * a[0] + a[1] * a[1]);
}

inline fn clampf(v: f32, lo: f32, hi: f32) f32 {
    return @min(@max(v, lo), hi);
}

inline fn smoothstep(e0: f32, e1: f32, x: f32) f32 {
    const t = clampf((x - e0) / (e1 - e0), 0.0, 1.0);
    return t * t * (3.0 - 2.0 * t);
}

fn sdCircle(p: Vec2, c: Vec2, r: f32) f32 {
    return len(sub(p, c)) - r;
}

fn sdSegment(p: Vec2, a: Vec2, b: Vec2) f32 {
    const pa = sub(p, a);
    const ba = sub(b, a);
    const denom = dot(ba, ba);
    const h = if (denom > 1e-6) clampf(dot(pa, ba) / denom, 0.0, 1.0) else 0.0;
    return len(.{ pa[0] - ba[0] * h, pa[1] - ba[1] * h });
}

fn sdCapsule(p: Vec2, a: Vec2, b: Vec2, r: f32) f32 {
    return sdSegment(p, a, b) - r;
}

fn sdRoundBox(p: Vec2, c: Vec2, half: Vec2, r: f32) f32 {
    return shaders.sd_round_box(.{ p[0] - c[0], p[1] - c[1] }, half, r);
}

fn sdPolygon(p: Vec2, pts: []const Vec2) f32 {
    var d: f32 = dot(sub(p, pts[0]), sub(p, pts[0]));
    var s: f32 = 1.0;
    var j: usize = pts.len - 1;
    for (0..pts.len) |i| {
        const vi = pts[i];
        const vj = pts[j];
        const e = sub(vj, vi);
        const w = sub(p, vi);
        const denom = dot(e, e);
        const h = if (denom > 1e-6) clampf(dot(w, e) / denom, 0.0, 1.0) else 0.0;
        const b: Vec2 = .{ w[0] - e[0] * h, w[1] - e[1] * h };
        d = @min(d, dot(b, b));

        const c1 = p[1] >= vi[1];
        const c2 = p[1] < vj[1];
        const c3 = e[0] * w[1] > e[1] * w[0];
        if ((c1 and c2 and c3) or (!c1 and !c2 and !c3)) s = -s;
        j = i;
    }
    return s * @sqrt(d);
}

fn rotPt(p: Vec2, c: Vec2, cos_a: f32, sin_a: f32) Vec2 {
    const dx = p[0] - c[0];
    const dy = p[1] - c[1];
    return .{ c[0] + dx * cos_a - dy * sin_a, c[1] + dx * sin_a + dy * cos_a };
}

const macos_arrow = [_]Vec2{
    .{ 4.0, 3.0 },
    .{ 4.0, 17.8 },
    .{ 7.4, 14.5 },
    .{ 9.8, 20.0 },
    .{ 11.9, 19.1 },
    .{ 9.5, 13.7 },
    .{ 14.5, 13.7 },
};

fn sdMacosArrow(p: Vec2) f32 {
    return sdPolygon(p, &macos_arrow);
}

fn sdMacosIBeam(p: Vec2) f32 {
    const stem = sdCapsule(p, .{ 12.0, 4.6 }, .{ 12.0, 19.4 }, 0.52);
    const top_l = sdCapsule(p, .{ 9.2, 4.2 }, .{ 11.6, 4.7 }, 0.48);
    const top_r = sdCapsule(p, .{ 12.4, 4.7 }, .{ 14.8, 4.2 }, 0.48);
    const bot_l = sdCapsule(p, .{ 9.2, 19.8 }, .{ 11.6, 19.3 }, 0.48);
    const bot_r = sdCapsule(p, .{ 12.4, 19.3 }, .{ 14.8, 19.8 }, 0.48);
    const mid = sdCapsule(p, .{ 10.6, 12.0 }, .{ 13.4, 12.0 }, 0.42);
    return @min(@min(@min(stem, top_l), @min(top_r, bot_l)), @min(bot_r, mid));
}

fn sdMacosPointerHand(p: Vec2) f32 {
    const idx = sdCapsule(p, .{ 9.5, 3.8 }, .{ 9.5, 12.0 }, 1.25);
    const mid = sdCapsule(p, .{ 11.9, 8.6 }, .{ 11.9, 12.4 }, 1.15);
    const rng = sdCapsule(p, .{ 14.1, 9.3 }, .{ 14.1, 12.8 }, 1.10);
    const pnk = sdCapsule(p, .{ 16.1, 10.4 }, .{ 16.1, 13.4 }, 1.00);
    const thm = sdCapsule(p, .{ 6.0, 11.4 }, .{ 8.6, 14.4 }, 1.20);
    const palm = sdRoundBox(p, .{ 12.3, 14.8 }, .{ 4.5, 3.6 }, 2.4);
    const wrist = sdRoundBox(p, .{ 12.4, 18.6 }, .{ 3.4, 1.8 }, 0.9);
    return @min(@min(@min(idx, mid), @min(rng, pnk)), @min(thm, @min(palm, wrist)));
}

fn sdMacosOpenHand(p: Vec2) f32 {
    const f0 = sdCapsule(p, .{ 6.2, 11.2 }, .{ 8.8, 14.5 }, 1.15);
    const f1 = sdCapsule(p, .{ 8.6, 5.2 }, .{ 9.2, 11.8 }, 1.12);
    const f2 = sdCapsule(p, .{ 11.2, 4.2 }, .{ 11.4, 11.6 }, 1.14);
    const f3 = sdCapsule(p, .{ 13.8, 5.0 }, .{ 13.6, 12.0 }, 1.10);
    const f4 = sdCapsule(p, .{ 16.2, 7.2 }, .{ 15.6, 12.8 }, 1.02);
    const palm = sdRoundBox(p, .{ 12.1, 14.6 }, .{ 4.4, 3.5 }, 2.3);
    const wrist = sdRoundBox(p, .{ 12.2, 18.4 }, .{ 3.2, 1.5 }, 0.8);
    return @min(@min(@min(f0, f1), @min(f2, f3)), @min(f4, @min(palm, wrist)));
}

fn sdMacosClosedHand(p: Vec2) f32 {
    const f1 = sdCapsule(p, .{ 8.6, 8.2 }, .{ 8.9, 12.2 }, 1.20);
    const f2 = sdCapsule(p, .{ 11.1, 7.6 }, .{ 11.2, 12.2 }, 1.22);
    const f3 = sdCapsule(p, .{ 13.6, 8.0 }, .{ 13.5, 12.4 }, 1.18);
    const f4 = sdCapsule(p, .{ 15.8, 9.2 }, .{ 15.5, 13.0 }, 1.08);
    const thm = sdCapsule(p, .{ 6.8, 11.6 }, .{ 9.2, 14.2 }, 1.20);
    const palm = sdRoundBox(p, .{ 12.0, 14.0 }, .{ 4.5, 3.4 }, 2.2);
    const wrist = sdRoundBox(p, .{ 12.1, 17.6 }, .{ 3.2, 1.4 }, 0.8);
    return @min(@min(@min(f1, f2), @min(f3, f4)), @min(thm, @min(palm, wrist)));
}

const horiz_arrow_l = [_]Vec2{ .{ 3.8, 12.0 }, .{ 8.4, 8.3 }, .{ 8.4, 15.7 } };
const horiz_arrow_r = [_]Vec2{ .{ 20.2, 12.0 }, .{ 15.6, 8.3 }, .{ 15.6, 15.7 } };

fn sdDoubleArrowH(p: Vec2) f32 {
    const shaft = sdRoundBox(p, .{ 12.0, 12.0 }, .{ 5.0, 1.15 }, 0.3);
    return @min(shaft, @min(sdPolygon(p, &horiz_arrow_l), sdPolygon(p, &horiz_arrow_r)));
}

fn sdColResize(p: Vec2) f32 {
    const bar = sdCapsule(p, .{ 12.0, 5.2 }, .{ 12.0, 18.8 }, 0.95);
    const l_arr = sdPolygon(.{ p[0] + 0.6, p[1] }, &horiz_arrow_l);
    const r_arr = sdPolygon(.{ p[0] - 0.6, p[1] }, &horiz_arrow_r);
    const shaft = sdRoundBox(p, .{ 12.0, 12.0 }, .{ 5.2, 0.95 }, 0.2);
    return @min(@min(bar, shaft), @min(l_arr, r_arr));
}

fn sdMove4(p: Vec2) f32 {
    const h = sdDoubleArrowH(p);
    const pv = rotPt(p, .{ 12.0, 12.0 }, 0.0, 1.0);
    const v = sdDoubleArrowH(pv);
    return @min(h, v);
}

fn sdCell(p: Vec2) f32 {
    const h = sdRoundBox(p, .{ 12.0, 12.0 }, .{ 6.2, 1.7 }, 0.4);
    const v = sdRoundBox(p, .{ 12.0, 12.0 }, .{ 1.7, 6.2 }, 0.4);
    return @min(h, v);
}

fn sdCrosshair(p: Vec2) f32 {
    const h = sdCapsule(p, .{ 4.5, 12.0 }, .{ 19.5, 12.0 }, 0.55);
    const v = sdCapsule(p, .{ 12.0, 4.5 }, .{ 12.0, 19.5 }, 0.55);
    return @min(h, v);
}

fn sdNotAllowed(p: Vec2) f32 {
    const ring = @abs(sdCircle(p, .{ 12.0, 12.0 }, 6.4)) - 1.25;
    const slash = sdCapsule(p, .{ 7.6, 7.6 }, .{ 16.4, 16.4 }, 1.15);
    return @min(ring, slash);
}

fn sdZoomIn(p: Vec2) f32 {
    const rim = @abs(sdCircle(p, .{ 10.2, 10.2 }, 5.4)) - 1.15;
    const handle = sdCapsule(p, .{ 14.3, 14.3 }, .{ 19.2, 19.2 }, 1.35);
    const plus_h = sdCapsule(p, .{ 7.8, 10.2 }, .{ 12.6, 10.2 }, 0.65);
    const plus_v = sdCapsule(p, .{ 10.2, 7.8 }, .{ 10.2, 12.6 }, 0.65);
    return @min(@min(rim, handle), @min(plus_h, plus_v));
}

fn sdZoomOut(p: Vec2) f32 {
    const rim = @abs(sdCircle(p, .{ 10.2, 10.2 }, 5.4)) - 1.15;
    const handle = sdCapsule(p, .{ 14.3, 14.3 }, .{ 19.2, 19.2 }, 1.35);
    const minus_h = sdCapsule(p, .{ 7.8, 10.2 }, .{ 12.6, 10.2 }, 0.65);
    return @min(@min(rim, handle), minus_h);
}

const Rgba = [4]f32;

inline fn over(dst: Rgba, src: Rgba) Rgba {
    const inv = 1.0 - src[3];
    return .{
        src[0] + dst[0] * inv,
        src[1] + dst[1] * inv,
        src[2] + dst[2] * inv,
        src[3] + dst[3] * inv,
    };
}

inline fn packArgb(c: Rgba) u32 {
    const a: u32 = @intFromFloat(@round(clampf(c[3], 0.0, 1.0) * 255.0));
    const r: u32 = @intFromFloat(@round(clampf(c[0], 0.0, 1.0) * 255.0));
    const g: u32 = @intFromFloat(@round(clampf(c[1], 0.0, 1.0) * 255.0));
    const b: u32 = @intFromFloat(@round(clampf(c[2], 0.0, 1.0) * 255.0));
    return (a << 24) | (r << 16) | (g << 8) | b;
}

fn shadeDarkBody(d_body: f32, d_shadow: f32, outline_w: f32) Rgba {
    const sh_dist = @max(d_shadow - outline_w * 0.75, 0.0);
    const sh_a = 0.34 * @exp(-(sh_dist * sh_dist) / (2.0 * 1.35 * 1.35));
    var col: Rgba = .{ 0.0, 0.0, 0.0, sh_a };

    const cov_out = smoothstep(0.32, -0.32, d_body - outline_w);
    if (cov_out > 0.0) {
        col = over(col, .{ cov_out, cov_out, cov_out, cov_out });
    }
    const cov_in = smoothstep(0.32, -0.32, d_body);
    if (cov_in > 0.0) {
        col = over(col, .{ 0.0, 0.0, 0.0, cov_in });
    }
    return col;
}

fn shadeWhiteBody(d_body: f32, d_shadow: f32, outline_w: f32) Rgba {
    const sh_dist = @max(d_shadow - outline_w * 0.75, 0.0);
    const sh_a = 0.30 * @exp(-(sh_dist * sh_dist) / (2.0 * 1.35 * 1.35));
    var col: Rgba = .{ 0.0, 0.0, 0.0, sh_a };

    const cov_out = smoothstep(0.32, -0.32, d_body - outline_w);
    if (cov_out > 0.0) {
        col = over(col, .{ 0.08 * cov_out, 0.08 * cov_out, 0.08 * cov_out, cov_out });
    }
    const cov_in = smoothstep(0.32, -0.32, d_body);
    if (cov_in > 0.0) {
        col = over(col, .{ cov_in, cov_in, cov_in, cov_in });
    }
    return col;
}

fn overlayBadge(base: Rgba, p: Vec2, center: Vec2, radius: f32, r: f32, g: f32, b: f32, symbol: enum { plus, slash, dot, menu }) Rgba {
    var col = base;
    const d_c = sdCircle(p, center, radius);
    const cov_w = smoothstep(0.30, -0.30, d_c - 0.65);
    if (cov_w > 0.0) col = over(col, .{ cov_w, cov_w, cov_w, cov_w });
    const cov_f = smoothstep(0.30, -0.30, d_c);
    if (cov_f > 0.0) col = over(col, .{ r * cov_f, g * cov_f, b * cov_f, cov_f });
    const d_sym: f32 = switch (symbol) {
        .plus => @min(
            sdCapsule(p, .{ center[0] - radius * 0.55, center[1] }, .{ center[0] + radius * 0.55, center[1] }, 0.52),
            sdCapsule(p, .{ center[0], center[1] - radius * 0.55 }, .{ center[0], center[1] + radius * 0.55 }, 0.52),
        ),
        .slash => sdCapsule(p, .{ center[0] - radius * 0.5, center[1] - radius * 0.5 }, .{ center[0] + radius * 0.5, center[1] + radius * 0.5 }, 0.55),
        .dot => sdCircle(p, center, radius * 0.35),
        .menu => @min(
            sdCapsule(p, .{ center[0] - radius * 0.5, center[1] - 1.1 }, .{ center[0] + radius * 0.5, center[1] - 1.1 }, 0.38),
            @min(
                sdCapsule(p, .{ center[0] - radius * 0.5, center[1] }, .{ center[0] + radius * 0.5, center[1] }, 0.38),
                sdCapsule(p, .{ center[0] - radius * 0.5, center[1] + 1.1 }, .{ center[0] + radius * 0.5, center[1] + 1.1 }, 0.38),
            ),
        ),
    };
    const cov_s = smoothstep(0.28, -0.28, d_sym);
    if (cov_s > 0.0) col = over(col, .{ cov_s, cov_s, cov_s, cov_s });
    return col;
}

fn evalGlyph(g: u8, p: Vec2) Rgba {
    const sp: Vec2 = .{ p[0] - 0.55, p[1] - 1.35 };
    const diag = 0.70710678;
    return switch (g) {
        0 => shadeDarkBody(sdMacosArrow(p), sdMacosArrow(sp), 1.05),
        1 => overlayBadge(shadeDarkBody(sdMacosArrow(p), sdMacosArrow(sp), 1.05), p, .{ 17.5, 17.5 }, 3.4, 0.22, 0.24, 0.30, .menu),
        2 => overlayBadge(shadeDarkBody(sdMacosArrow(p), sdMacosArrow(sp), 1.05), p, .{ 17.5, 17.5 }, 3.4, 0.0, 0.48, 1.0, .dot),
        3 => shadeWhiteBody(sdMacosPointerHand(p), sdMacosPointerHand(sp), 0.95),
        4 => overlayBadge(shadeDarkBody(sdMacosArrow(p), sdMacosArrow(sp), 1.05), p, .{ 17.5, 17.5 }, 3.4, 0.0, 0.48, 1.0, .dot),
        5 => blk: {
            const d_r = @abs(sdCircle(p, .{ 12.0, 12.0 }, 5.6)) - 1.5;
            const d_rs = @abs(sdCircle(sp, .{ 12.0, 12.0 }, 5.6)) - 1.5;
            var c = shadeDarkBody(d_r, d_rs, 0.85);
            if (p[0] >= 12.0 and p[1] <= 12.0) {
                const cov = smoothstep(0.3, -0.3, d_r);
                if (cov > 0.0) c = over(c, .{ 0.04 * cov, 0.52 * cov, 1.0 * cov, cov });
            }
            break :blk c;
        },
        6 => shadeWhiteBody(sdCell(p), sdCell(sp), 0.90),
        7 => shadeDarkBody(sdCrosshair(p), sdCrosshair(sp), 0.85),
        8 => shadeDarkBody(sdMacosIBeam(p), sdMacosIBeam(sp), 0.80),
        9 => shadeDarkBody(sdMacosIBeam(rotPt(p, .{ 12.0, 12.0 }, 0.0, 1.0)), sdMacosIBeam(rotPt(sp, .{ 12.0, 12.0 }, 0.0, 1.0)), 0.80),
        10 => overlayBadge(shadeDarkBody(sdMacosArrow(p), sdMacosArrow(sp), 1.05), p, .{ 17.5, 17.5 }, 3.4, 0.18, 0.18, 0.22, .slash),
        11 => overlayBadge(shadeDarkBody(sdMacosArrow(p), sdMacosArrow(sp), 1.05), p, .{ 17.5, 17.5 }, 3.5, 0.20, 0.78, 0.35, .plus),
        12 => shadeDarkBody(sdMove4(p), sdMove4(sp), 0.90),
        13 => overlayBadge(shadeDarkBody(sdMacosArrow(p), sdMacosArrow(sp), 1.05), p, .{ 17.5, 17.5 }, 3.5, 1.0, 0.23, 0.19, .slash),
        14 => blk: {
            const d = sdNotAllowed(p);
            const ds = sdNotAllowed(sp);
            var c = shadeDarkBody(d, ds, 0.95);
            const cov = smoothstep(0.32, -0.32, d);
            if (cov > 0.0) c = over(c, .{ 0.92 * cov, 0.20 * cov, 0.18 * cov, cov });
            break :blk c;
        },
        15 => shadeWhiteBody(sdMacosOpenHand(p), sdMacosOpenHand(sp), 0.95),
        16 => shadeWhiteBody(sdMacosClosedHand(p), sdMacosClosedHand(sp), 0.95),
        17 => shadeDarkBody(sdDoubleArrowH(p), sdDoubleArrowH(sp), 0.95),
        18 => shadeDarkBody(sdDoubleArrowH(rotPt(p, .{ 12.0, 12.0 }, 0.0, 1.0)), sdDoubleArrowH(rotPt(sp, .{ 12.0, 12.0 }, 0.0, 1.0)), 0.95),
        19 => shadeDarkBody(sdDoubleArrowH(rotPt(p, .{ 12.0, 12.0 }, diag, diag)), sdDoubleArrowH(rotPt(sp, .{ 12.0, 12.0 }, diag, diag)), 0.95),
        20 => shadeDarkBody(sdDoubleArrowH(rotPt(p, .{ 12.0, 12.0 }, diag, -diag)), sdDoubleArrowH(rotPt(sp, .{ 12.0, 12.0 }, diag, -diag)), 0.95),
        21 => shadeDarkBody(sdColResize(p), sdColResize(sp), 0.90),
        22 => shadeDarkBody(sdColResize(rotPt(p, .{ 12.0, 12.0 }, 0.0, 1.0)), sdColResize(rotPt(sp, .{ 12.0, 12.0 }, 0.0, 1.0)), 0.90),
        23 => shadeDarkBody(sdZoomIn(p), sdZoomIn(sp), 0.90),
        24 => shadeDarkBody(sdZoomOut(p), sdZoomOut(sp), 0.90),
        else => shadeDarkBody(sdMacosArrow(p), sdMacosArrow(sp), 1.05),
    };
}

fn rasterizeAll(out: []u32) void {
    const scale = LOGICAL_CANVAS / @as(f32, @floatFromInt(CELL_PX));
    for (0..(COLS * ROWS)) |gi| {
        const g: u8 = @intCast(gi);
        const cx0: u32 = (@as(u32, g) % COLS) * CELL_PX;
        const cy0: u32 = (@as(u32, g) / COLS) * CELL_PX;
        for (0..CELL_PX) |py| {
            const ly = (@as(f32, @floatFromInt(py)) + 0.5) * scale;
            const row_off = (cy0 + @as(u32, @intCast(py))) * ATLAS_W + cx0;
            for (0..CELL_PX) |px| {
                const lx = (@as(f32, @floatFromInt(px)) + 0.5) * scale;
                out[row_off + @as(u32, @intCast(px))] = packArgb(evalGlyph(g, .{ lx, ly }));
            }
        }
    }
}
