const std = @import("std");
const font_mod = @import("font.zig");
const css_mod = @import("css.zig");
const layout_mod = @import("layout.zig");

const FontSet = font_mod.FontSet;
const FontSlot = font_mod.FontSlot;
const AlphaGlyph = font_mod.AlphaGlyph;
const QuadCurve = font_mod.QuadCurve;
const Rgba8 = css_mod.Rgba8;
const PaintBox = layout_mod.PaintBox;
const PaintTextRun = layout_mod.PaintTextRun;

pub const Framebuffer = struct {
    width: u32,
    height: u32,
    pixels: []u8,

    pub fn init(alloc: std.mem.Allocator, width: u32, height: u32, bg: Rgba8) !Framebuffer {
        const len: usize = @as(usize, width) * @as(usize, height) * 4;
        const px = try alloc.alloc(u8, len);
        var i: usize = 0;
        while (i < len) : (i += 4) {
            px[i + 0] = bg.r;
            px[i + 1] = bg.g;
            px[i + 2] = bg.b;
            px[i + 3] = bg.a;
        }
        return .{ .width = width, .height = height, .pixels = px };
    }

    pub fn deinit(self: *Framebuffer, alloc: std.mem.Allocator) void {
        alloc.free(self.pixels);
    }

    fn blendPixel(self: *Framebuffer, x: i32, y: i32, fg: Rgba8, alpha: f32) void {
        if (x < 0 or y < 0 or x >= @as(i32, @intCast(self.width)) or y >= @as(i32, @intCast(self.height))) return;
        const a = std.math.clamp(alpha * (@as(f32, @floatFromInt(fg.a)) / 255.0), 0.0, 1.0);
        if (a <= 0.001) return;
        const idx = (@as(usize, @intCast(y)) * @as(usize, self.width) + @as(usize, @intCast(x))) * 4;
        if (a >= 0.999) {
            self.pixels[idx + 0] = fg.r;
            self.pixels[idx + 1] = fg.g;
            self.pixels[idx + 2] = fg.b;
            self.pixels[idx + 3] = 255;
            return;
        }
        const inv = 1.0 - a;
        self.pixels[idx + 0] = @intFromFloat(@round(@as(f32, @floatFromInt(fg.r)) * a + @as(f32, @floatFromInt(self.pixels[idx + 0])) * inv));
        self.pixels[idx + 1] = @intFromFloat(@round(@as(f32, @floatFromInt(fg.g)) * a + @as(f32, @floatFromInt(self.pixels[idx + 1])) * inv));
        self.pixels[idx + 2] = @intFromFloat(@round(@as(f32, @floatFromInt(fg.b)) * a + @as(f32, @floatFromInt(self.pixels[idx + 2])) * inv));
        self.pixels[idx + 3] = 255;
    }

    pub fn fillRect(self: *Framebuffer, rx: f32, ry: f32, rw: f32, rh: f32, col: Rgba8) void {
        if (col.a == 0 or rw <= 0.0 or rh <= 0.0) return;
        const x0: i32 = @max(0, @as(i32, @intFromFloat(@floor(rx))));
        const y0: i32 = @max(0, @as(i32, @intFromFloat(@floor(ry))));
        const x1: i32 = @min(@as(i32, @intCast(self.width)), @as(i32, @intFromFloat(@ceil(rx + rw))));
        const y1: i32 = @min(@as(i32, @intCast(self.height)), @as(i32, @intFromFloat(@ceil(ry + rh))));
        if (x1 <= x0 or y1 <= y0) return;
        var y = y0;
        while (y < y1) : (y += 1) {
            var x = x0;
            while (x < x1) : (x += 1) {
                self.blendPixel(x, y, col, 1.0);
            }
        }
    }
};

const GlyphKey = struct {
    slot: FontSlot,
    gid: u16,
    size_q: u16,
};

pub fn renderSoftware(
    alloc: std.mem.Allocator,
    fonts: *const FontSet,
    paint_boxes: []const PaintBox,
    paint_runs: []const PaintTextRun,
    width: u32,
    height: u32,
    bg: Rgba8,
    scale: f32,
    mode: font_mod.TextRendering,
) !Framebuffer {
    const fb_w: u32 = @max(1, @as(u32, @intFromFloat(@round(@as(f32, @floatFromInt(width)) * scale))));
    const fb_h: u32 = @max(1, @as(u32, @intFromFloat(@round(@as(f32, @floatFromInt(height)) * scale))));
    var fb = try Framebuffer.init(alloc, fb_w, fb_h, bg);

    for (paint_boxes) |pb| {
        const y_top = pb.y * scale;
        if (y_top >= @as(f32, @floatFromInt(fb_h)) or (pb.y + pb.h) * scale <= 0.0) continue;
        const x = pb.x * scale;
        const w = pb.w * scale;
        const h = pb.h * scale;
        if (pb.bg.a > 0) fb.fillRect(x, y_top, w, h, pb.bg);
        if (pb.bt > 0) fb.fillRect(x, y_top, w, @max(1.0, pb.bt * scale), pb.bt_col);
        if (pb.bb > 0) fb.fillRect(x, y_top + h - @max(1.0, pb.bb * scale), w, @max(1.0, pb.bb * scale), pb.bb_col);
        if (pb.bl > 0) fb.fillRect(x, y_top, @max(1.0, pb.bl * scale), h, pb.bl_col);
        if (pb.br > 0) fb.fillRect(x + w - @max(1.0, pb.br * scale), y_top, @max(1.0, pb.br * scale), h, pb.br_col);
    }

    var cache: std.AutoHashMapUnmanaged(GlyphKey, AlphaGlyph) = .empty;
    defer {
        var it = cache.valueIterator();
        while (it.next()) |g| {
            if (g.pixels.len > 0) alloc.free(g.pixels);
        }
        cache.deinit(alloc);
    }

    for (paint_runs) |run| {
        const base_y = run.baseline_y * scale;
        const fsz_phys = run.font_size_px * scale;
        if (base_y - fsz_phys * 1.5 >= @as(f32, @floatFromInt(fb_h)) or base_y + fsz_phys <= 0.0) continue;

        const face = fonts.get(run.font_slot) orelse continue;
        const size_q: u16 = @intFromFloat(std.math.clamp(@round(fsz_phys * 2.0), 8.0, 1024.0));
        const px_size: f32 = @as(f32, @floatFromInt(size_q)) * 0.5;
        const kern_scale = fsz_phys / @as(f32, @floatFromInt(face.units_per_em));

        const fg_rf = @as(f32, @floatFromInt(run.color.r)) / 255.0;
        const fg_gf = @as(f32, @floatFromInt(run.color.g)) / 255.0;
        const fg_bf = @as(f32, @floatFromInt(run.color.b)) / 255.0;

        var pen_x = run.x * scale;
        var prev_gid: u16 = 0;
        var i: usize = 0;
        while (i < run.text.len) {
            const b = run.text[i];
            var cp: u32 = 0;
            if (b < 128) {
                cp = b;
                i += 1;
            } else {
                const n = std.unicode.utf8ByteSequenceLength(b) catch 1;
                if (i + n <= run.text.len) {
                    cp = std.unicode.utf8Decode(run.text[i .. i + n]) catch 0xFFFD;
                    i += n;
                } else {
                    cp = 0xFFFD;
                    i = run.text.len;
                }
            }
            const gid = if (cp < 128) face.ascii_gid[cp] else face.glyphIndex(cp);
            if (prev_gid != 0 and gid != 0) {
                const k = face.kernPairUnits(prev_gid, gid);
                if (k != 0) pen_x += @as(f32, @floatFromInt(k)) * kern_scale;
            }

            const key = GlyphKey{ .slot = run.font_slot, .gid = gid, .size_q = size_q };
            const gop = try cache.getOrPut(alloc, key);
            if (!gop.found_existing) {
                gop.value_ptr.* = face.rasterizeAlpha(alloc, gid, px_size) orelse AlphaGlyph{
                    .width = 0,
                    .height = 0,
                    .bearing_x = 0,
                    .bearing_y = 0,
                    .advance_x = face.codepointAdvanceEm(cp) * fsz_phys,
                    .pixels = &.{},
                };
            }
            const ag = gop.value_ptr.*;

            if (ag.width > 0 and ag.height > 0) {
                const gx0: i32 = @as(i32, @intFromFloat(@round(pen_x))) + ag.bearing_x;
                const gy0: i32 = @as(i32, @intFromFloat(@round(base_y))) - ag.bearing_y;
                for (0..ag.height) |row| {
                    const py = gy0 + @as(i32, @intCast(row));
                    if (py < 0 or py >= @as(i32, @intCast(fb_h))) continue;
                    for (0..ag.width) |col| {
                        const raw_a = ag.pixels[row * ag.width + col];
                        if (raw_a == 0) continue;
                        const px = gx0 + @as(i32, @intCast(col));
                        const raw_cov = @as(f32, @floatFromInt(raw_a)) / 255.0;
                        const cov = font_mod.applyClearstemCoverage(raw_cov, fg_rf, fg_gf, fg_bf, mode);
                        fb.blendPixel(px, py, run.color, cov);
                    }
                }
            }

            pen_x += ag.advance_x + run.letter_spacing_px * scale;
            prev_gid = gid;
        }
    }

    return fb;
}

pub fn encodePpm(alloc: std.mem.Allocator, fb: *const Framebuffer) ![]u8 {
    var out: std.ArrayListUnmanaged(u8) = .empty;
    var hdr_buf: [64]u8 = undefined;
    const hdr = std.fmt.bufPrint(&hdr_buf, "P6\n{d} {d}\n255\n", .{ fb.width, fb.height }) catch unreachable;
    try out.ensureTotalCapacity(alloc, hdr.len + @as(usize, fb.width) * @as(usize, fb.height) * 3);
    try out.appendSlice(alloc, hdr);
    var i: usize = 0;
    while (i < fb.pixels.len) : (i += 4) {
        try out.append(alloc, fb.pixels[i + 0]);
        try out.append(alloc, fb.pixels[i + 1]);
        try out.append(alloc, fb.pixels[i + 2]);
    }
    return out.toOwnedSlice(alloc);
}

fn crc32(bytes: []const u8) u32 {
    return std.hash.Crc32.hash(bytes);
}

fn adler32(bytes: []const u8) u32 {
    var s1: u32 = 1;
    var s2: u32 = 0;
    for (bytes) |b| {
        s1 = (s1 + b) % 65521;
        s2 = (s2 + s1) % 65521;
    }
    return (s2 << 16) | s1;
}

fn appendPngChunk(out: *std.ArrayListUnmanaged(u8), alloc: std.mem.Allocator, chunk_type: *const [4]u8, payload: []const u8) !void {
    var len_be: [4]u8 = undefined;
    std.mem.writeInt(u32, &len_be, @intCast(payload.len), .big);
    try out.appendSlice(alloc, &len_be);
    const type_start = out.items.len;
    try out.appendSlice(alloc, chunk_type);
    try out.appendSlice(alloc, payload);
    const c = crc32(out.items[type_start..]);
    var crc_be: [4]u8 = undefined;
    std.mem.writeInt(u32, &crc_be, c, .big);
    try out.appendSlice(alloc, &crc_be);
}

// Emit valid RFC 2083 RGB PNG using zlib-wrapped stored deflate blocks so zero C zlib deps are needed under musl.
pub fn encodePng(alloc: std.mem.Allocator, fb: *const Framebuffer) ![]u8 {
    const row_bytes: usize = 1 + @as(usize, fb.width) * 3;
    const raw_len: usize = row_bytes * @as(usize, fb.height);
    const raw = try alloc.alloc(u8, raw_len);
    defer alloc.free(raw);

    for (0..fb.height) |y| {
        const dst_row = y * row_bytes;
        raw[dst_row] = 0;
        const src_row = y * @as(usize, fb.width) * 4;
        for (0..fb.width) |x| {
            raw[dst_row + 1 + x * 3 + 0] = fb.pixels[src_row + x * 4 + 0];
            raw[dst_row + 1 + x * 3 + 1] = fb.pixels[src_row + x * 4 + 1];
            raw[dst_row + 1 + x * 3 + 2] = fb.pixels[src_row + x * 4 + 2];
        }
    }

    const max_block: usize = 65535;
    const n_blocks = @max(@as(usize, 1), (raw_len + max_block - 1) / max_block);
    var zbuf: std.ArrayListUnmanaged(u8) = .empty;
    defer zbuf.deinit(alloc);
    try zbuf.ensureTotalCapacity(alloc, 2 + raw_len + n_blocks * 5 + 4);
    try zbuf.appendSlice(alloc, &.{ 0x78, 0x01 });

    var off: usize = 0;
    while (off < raw_len or off == 0) {
        const rem = raw_len - off;
        const blen: u16 = @intCast(@min(max_block, rem));
        const is_final: u8 = if (off + blen >= raw_len) 1 else 0;
        try zbuf.append(alloc, is_final);
        var l_le: [2]u8 = undefined;
        var nl_le: [2]u8 = undefined;
        std.mem.writeInt(u16, &l_le, blen, .little);
        std.mem.writeInt(u16, &nl_le, ~blen, .little);
        try zbuf.appendSlice(alloc, &l_le);
        try zbuf.appendSlice(alloc, &nl_le);
        try zbuf.appendSlice(alloc, raw[off .. off + blen]);
        off += blen;
        if (off >= raw_len) break;
    }

    var adler_be: [4]u8 = undefined;
    std.mem.writeInt(u32, &adler_be, adler32(raw), .big);
    try zbuf.appendSlice(alloc, &adler_be);

    var out: std.ArrayListUnmanaged(u8) = .empty;
    try out.ensureTotalCapacity(alloc, zbuf.items.len + 128);
    try out.appendSlice(alloc, &.{ 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A });

    var ihdr: [13]u8 = undefined;
    std.mem.writeInt(u32, ihdr[0..4], fb.width, .big);
    std.mem.writeInt(u32, ihdr[4..8], fb.height, .big);
    ihdr[8] = 8;
    ihdr[9] = 2;
    ihdr[10] = 0;
    ihdr[11] = 0;
    ihdr[12] = 0;
    try appendPngChunk(&out, alloc, "IHDR", &ihdr);
    try appendPngChunk(&out, alloc, "IDAT", zbuf.items);
    try appendPngChunk(&out, alloc, "IEND", &.{});
    return out.toOwnedSlice(alloc);
}

// Structs below match the binary ABI consumed by gpu/vk_glyph_runner.c and gpu/vello_glyph.comp.

const SceneHeader = extern struct {
    fb_w: u32,
    fb_h: u32,
    n_segs: u32,
    n_runs: u32,
    n_tiles: u32,
};

const GpuQuadSeg = extern struct {
    p0x: f32,
    p0y: f32,
    p1x: f32,
    p1y: f32,
    p2x: f32,
    p2y: f32,
    pad0: f32 = 0.0,
    pad1: f32 = 0.0,
};

const GpuGlyphRun = extern struct {
    seg_offset: u32,
    seg_count: u32,
    fg_rgba8: u32,
    curve_mode: u32,
    backdrop: [16]i32,
};

const GpuScreenTile = extern struct {
    origin_x: i32,
    origin_y: i32,
    run_offset: u32,
    run_count: u32,
    bg_rgba8: u32,
    pad0: u32 = 0,
    pad1: u32 = 0,
    pad2: u32 = 0,
};

const BinnedRun = struct {
    segs: std.ArrayListUnmanaged(GpuQuadSeg) = .empty,
    fg_rgba8: u32,
    curve_mode: u32,
    backdrop: [16]i32 = @splat(0),
};

// Compute integer left-edge backdrop crossing for a single quadratic curve at scanline y_mid against x_tile.
fn curveBackdropDelta(c: QuadCurve, tile_x: f32, y_mid: f32) i32 {
    const ymin = @min(c.y0, @min(c.cy, c.y1));
    const ymax = @max(c.y0, @max(c.cy, c.y1));
    if (y_mid < ymin or y_mid >= ymax) return 0;

    // Evaluate crossings at 8 monotone linear chords so backdrop matches analytical winding strictly left of tile_x.
    var delta: i32 = 0;
    var prev_x = c.x0;
    var prev_y = c.y0;
    for (1..9) |step| {
        const t = @as(f32, @floatFromInt(step)) / 8.0;
        const mt = 1.0 - t;
        const nx = mt * mt * c.x0 + 2.0 * mt * t * c.cx + t * t * c.x1;
        const ny = mt * mt * c.y0 + 2.0 * mt * t * c.cy + t * t * c.y1;
        if ((prev_y <= y_mid and ny > y_mid) or (ny <= y_mid and prev_y > y_mid)) {
            const frac = (y_mid - prev_y) / (ny - prev_y);
            const x_at = prev_x + frac * (nx - prev_x);
            if (x_at < tile_x) {
                delta += if (ny > prev_y) @as(i32, 1) else @as(i32, -1);
            }
        }
        prev_x = nx;
        prev_y = ny;
    }
    return delta;
}

// Export disjoint 16x16 ScreenTile / GlyphRun / QuadSeg binary scene for Honeykrisp `vk_glyph_runner`.
pub fn exportVulkanGlyphScene(
    alloc: std.mem.Allocator,
    fonts: *const FontSet,
    paint_runs: []const PaintTextRun,
    fb_w: u32,
    fb_h: u32,
    bg: Rgba8,
    scale: f32,
    curve_mode: u32,
) ![]u8 {
    const tiles_x: u32 = (fb_w + 15) / 16;
    const tiles_y: u32 = (fb_h + 15) / 16;
    const total_tiles: usize = @as(usize, tiles_x) * @as(usize, tiles_y);

    var tile_runs = try alloc.alloc(std.ArrayListUnmanaged(BinnedRun), total_tiles);
    defer {
        for (tile_runs) |*tr| {
            for (tr.items) |*br| br.segs.deinit(alloc);
            tr.deinit(alloc);
        }
        alloc.free(tile_runs);
    }
    for (tile_runs) |*tr| tr.* = .empty;

    var raw_curves: std.ArrayListUnmanaged(QuadCurve) = .empty;
    defer raw_curves.deinit(alloc);

    for (paint_runs) |run| {
        const base_y = run.baseline_y * scale;
        const fsz_phys = run.font_size_px * scale;
        if (base_y - fsz_phys * 1.5 >= @as(f32, @floatFromInt(fb_h)) or base_y + fsz_phys <= 0.0) continue;
        const face = fonts.get(run.font_slot) orelse continue;
        const cscale = fsz_phys / @as(f32, @floatFromInt(face.units_per_em));

        var pen_x = run.x * scale;
        var prev_gid: u16 = 0;
        var i: usize = 0;
        while (i < run.text.len) {
            const b = run.text[i];
            var cp: u32 = 0;
            if (b < 128) {
                cp = b;
                i += 1;
            } else {
                const n = std.unicode.utf8ByteSequenceLength(b) catch 1;
                if (i + n <= run.text.len) {
                    cp = std.unicode.utf8Decode(run.text[i .. i + n]) catch 0xFFFD;
                    i += n;
                } else {
                    cp = 0xFFFD;
                    i = run.text.len;
                }
            }
            const gid = if (cp < 128) face.ascii_gid[cp] else face.glyphIndex(cp);
            if (prev_gid != 0 and gid != 0) {
                const k = face.kernPairUnits(prev_gid, gid);
                if (k != 0) pen_x += @as(f32, @floatFromInt(k)) * cscale;
            }

            raw_curves.items.len = 0;
            face.extractCurves(alloc, gid, &raw_curves, 0, cscale, 0, 0, -cscale, pen_x, base_y);
            if (raw_curves.items.len > 0) {
                var min_x: f32 = std.math.inf(f32);
                var max_x: f32 = -std.math.inf(f32);
                var min_y: f32 = std.math.inf(f32);
                var max_y: f32 = -std.math.inf(f32);
                for (raw_curves.items) |cv| {
                    min_x = @min(min_x, @min(cv.x0, @min(cv.cx, cv.x1)));
                    max_x = @max(max_x, @max(cv.x0, @max(cv.cx, cv.x1)));
                    min_y = @min(min_y, @min(cv.y0, @min(cv.cy, cv.y1)));
                    max_y = @max(max_y, @max(cv.y0, @max(cv.cy, cv.y1)));
                }
                const tx0: i32 = @max(0, @as(i32, @intFromFloat(@floor(min_x / 16.0))));
                const ty0: i32 = @max(0, @as(i32, @intFromFloat(@floor(min_y / 16.0))));
                const tx1: i32 = @min(@as(i32, @intCast(tiles_x)) - 1, @as(i32, @intFromFloat(@floor(max_x / 16.0))));
                const ty1: i32 = @min(@as(i32, @intCast(tiles_y)) - 1, @as(i32, @intFromFloat(@floor(max_y / 16.0))));

                var ty = ty0;
                while (ty <= ty1) : (ty += 1) {
                    const tile_y_px: f32 = @floatFromInt(ty * 16);
                    var tx = tx0;
                    while (tx <= tx1) : (tx += 1) {
                        const tile_x_px: f32 = @floatFromInt(tx * 16);
                        var br = BinnedRun{
                            .fg_rgba8 = run.color.pack(),
                            .curve_mode = curve_mode,
                        };
                        for (raw_curves.items) |cv| {
                            const cy_min = @min(cv.y0, @min(cv.cy, cv.y1));
                            const cy_max = @max(cv.y0, @max(cv.cy, cv.y1));
                            if (cy_max <= tile_y_px or cy_min >= tile_y_px + 16.0) continue;

                            for (0..16) |row| {
                                const ym = tile_y_px + @as(f32, @floatFromInt(row)) + 0.5;
                                br.backdrop[row] += curveBackdropDelta(cv, tile_x_px, ym);
                            }

                            const cx_max = @max(cv.x0, @max(cv.cx, cv.x1));
                            if (cx_max <= tile_x_px) continue;
                            try br.segs.append(alloc, .{
                                .p0x = cv.x0 - tile_x_px,
                                .p0y = cv.y0 - tile_y_px,
                                .p1x = cv.cx - tile_x_px,
                                .p1y = cv.cy - tile_y_px,
                                .p2x = cv.x1 - tile_x_px,
                                .p2y = cv.y1 - tile_y_px,
                            });
                        }
                        var any_bd = false;
                        for (br.backdrop) |bd| {
                            if (bd != 0) any_bd = true;
                        }
                        if (br.segs.items.len > 0 or any_bd) {
                            const tidx = @as(usize, @intCast(ty)) * @as(usize, tiles_x) + @as(usize, @intCast(tx));
                            try tile_runs[tidx].append(alloc, br);
                        } else {
                            br.segs.deinit(alloc);
                        }
                    }
                }
            }

            pen_x += face.codepointAdvanceEm(cp) * fsz_phys + run.letter_spacing_px * scale;
            prev_gid = gid;
        }
    }

    var all_segs: std.ArrayListUnmanaged(GpuQuadSeg) = .empty;
    defer all_segs.deinit(alloc);
    var all_runs: std.ArrayListUnmanaged(GpuGlyphRun) = .empty;
    defer all_runs.deinit(alloc);
    var all_tiles: std.ArrayListUnmanaged(GpuScreenTile) = .empty;
    defer all_tiles.deinit(alloc);

    for (0..tiles_y) |ty| {
        for (0..tiles_x) |tx| {
            const tidx = ty * @as(usize, tiles_x) + tx;
            const runs_list = tile_runs[tidx].items;
            const run_off: u32 = @intCast(all_runs.items.len);
            for (runs_list) |br| {
                const seg_off: u32 = @intCast(all_segs.items.len);
                try all_segs.appendSlice(alloc, br.segs.items);
                try all_runs.append(alloc, .{
                    .seg_offset = seg_off,
                    .seg_count = @intCast(br.segs.items.len),
                    .fg_rgba8 = br.fg_rgba8,
                    .curve_mode = br.curve_mode,
                    .backdrop = br.backdrop,
                });
            }
            try all_tiles.append(alloc, .{
                .origin_x = @intCast(tx * 16),
                .origin_y = @intCast(ty * 16),
                .run_offset = run_off,
                .run_count = @intCast(runs_list.len),
                .bg_rgba8 = bg.pack(),
            });
        }
    }

    const hdr = SceneHeader{
        .fb_w = fb_w,
        .fb_h = fb_h,
        .n_segs = @intCast(all_segs.items.len),
        .n_runs = @intCast(all_runs.items.len),
        .n_tiles = @intCast(all_tiles.items.len),
    };

    var out: std.ArrayListUnmanaged(u8) = .empty;
    const total_bytes = @sizeOf(SceneHeader) +
        all_segs.items.len * @sizeOf(GpuQuadSeg) +
        all_runs.items.len * @sizeOf(GpuGlyphRun) +
        all_tiles.items.len * @sizeOf(GpuScreenTile);
    try out.ensureTotalCapacity(alloc, total_bytes);
    try out.appendSlice(alloc, std.mem.asBytes(&hdr));
    try out.appendSlice(alloc, std.mem.sliceAsBytes(all_segs.items));
    try out.appendSlice(alloc, std.mem.sliceAsBytes(all_runs.items));
    try out.appendSlice(alloc, std.mem.sliceAsBytes(all_tiles.items));
    return out.toOwnedSlice(alloc);
}
