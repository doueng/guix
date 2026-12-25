const std = @import("std");
const webp = @import("webp.zig");

pub const MAX_DIM: u32 = 8192;

pub const DecodedImage = struct {
    width: u32,
    height: u32,
    channels: u8,
    pixels: []u8,

    pub fn deinit(self: *DecodedImage, gpa: std.mem.Allocator) void {
        gpa.free(self.pixels);
        self.* = .{ .width = 0, .height = 0, .channels = 0, .pixels = &.{} };
    }
};

pub const DecodeError = error{
    InvalidHeader,
    UnsupportedFormat,
    CorruptData,
    DimensionsOutOfRange,
    OutOfMemory,
};

pub fn decodeRgb(gpa: std.mem.Allocator, data: []const u8) DecodeError!DecodedImage {
    if (data.len >= 2 and data[0] == 0xFF and data[1] == 0xD8) {
        return decodeJpegRgb(gpa, data);
    }
    if (data.len >= 8 and std.mem.eql(u8, data[0..8], "\x89PNG\r\n\x1a\n")) {
        return dropAlpha(gpa, try decodePngRgba(gpa, data));
    }
    if (webp.isWebp(data)) return dropAlpha(gpa, try webp.decodeRgba(gpa, data));
    return error.InvalidHeader;
}

fn dropAlpha(gpa: std.mem.Allocator, src: DecodedImage) DecodeError!DecodedImage {
    var rgba = src;
    defer rgba.deinit(gpa);
    const npix = @as(usize, rgba.width) * @as(usize, rgba.height);
    const rgb = gpa.alloc(u8, npix * 3) catch return error.OutOfMemory;
    for (0..npix) |i| rgb[i * 3 ..][0..3].* = rgba.pixels[i * 4 ..][0..3].*;
    return .{ .width = rgba.width, .height = rgba.height, .channels = 3, .pixels = rgb };
}

pub fn decodeRgba(gpa: std.mem.Allocator, data: []const u8) DecodeError!DecodedImage {
    if (data.len >= 8 and std.mem.eql(u8, data[0..8], "\x89PNG\r\n\x1a\n")) {
        return decodePngRgba(gpa, data);
    }
    if (data.len >= 2 and data[0] == 0xFF and data[1] == 0xD8) {
        var rgb = try decodeJpegRgb(gpa, data);
        defer rgb.deinit(gpa);
        const npix = @as(usize, rgb.width) * @as(usize, rgb.height);
        const rgba = gpa.alloc(u8, npix * 4) catch return error.OutOfMemory;
        for (0..npix) |i| {
            rgba[i * 4 + 0] = rgb.pixels[i * 3 + 0];
            rgba[i * 4 + 1] = rgb.pixels[i * 3 + 1];
            rgba[i * 4 + 2] = rgb.pixels[i * 3 + 2];
            rgba[i * 4 + 3] = 255;
        }
        return .{ .width = rgb.width, .height = rgb.height, .channels = 4, .pixels = rgba };
    }
    if (webp.isWebp(data)) return webp.decodeRgba(gpa, data);
    return error.InvalidHeader;
}

/// Premultiplies in place and says whether any pixel is see-through.
pub fn premultiply(rgba: []u8) bool {
    var clear = false;
    var i: usize = 0;
    while (i + 4 <= rgba.len) : (i += 4) {
        const a: u32 = rgba[i + 3];
        if (a == 255) continue;
        clear = true;
        for (rgba[i..][0..3]) |*c| c.* = @intCast((@as(u32, c.*) * a + 127) / 255);
    }
    return clear;
}

fn paethPredictor(a: u8, b: u8, c: u8) u8 {
    const ai: i32 = a;
    const bi: i32 = b;
    const ci: i32 = c;
    const p = ai + bi - ci;
    const pa: u32 = @abs(p - ai);
    const pb: u32 = @abs(p - bi);
    const pc: u32 = @abs(p - ci);
    if (pa <= pb and pa <= pc) return a;
    if (pb <= pc) return b;
    return c;
}

pub fn decodePngRgba(gpa: std.mem.Allocator, data: []const u8) DecodeError!DecodedImage {
    if (data.len < 33 or !std.mem.eql(u8, data[0..8], "\x89PNG\r\n\x1a\n")) {
        return error.InvalidHeader;
    }
    var pos: usize = 8;
    var width: u32 = 0;
    var height: u32 = 0;
    var bit_depth: u8 = 0;
    var color_type: u8 = 0;
    var interlace: u8 = 0;
    var seen_ihdr = false;

    var palette: [256][3]u8 = @splat(.{ 0, 0, 0 });
    var palette_len: usize = 0;
    var trns: [256]u8 = @splat(255);
    var trns_len: usize = 0;
    var trns_gray: ?u16 = null;
    var trns_rgb: ?[3]u16 = null;

    var idat: std.ArrayList(u8) = .empty;
    defer idat.deinit(gpa);

    while (pos + 12 <= data.len) {
        const chunk_len = std.mem.readInt(u32, data[pos..][0..4], .big);
        const chunk_type = data[pos + 4 .. pos + 8];
        const body_start = pos + 8;
        if (body_start + chunk_len + 4 > data.len) return error.CorruptData;
        const body = data[body_start .. body_start + chunk_len];
        pos = body_start + chunk_len + 4;

        if (std.mem.eql(u8, chunk_type, "IHDR")) {
            if (body.len != 13) return error.InvalidHeader;
            width = std.mem.readInt(u32, body[0..4], .big);
            height = std.mem.readInt(u32, body[4..8], .big);
            bit_depth = body[8];
            color_type = body[9];
            const comp = body[10];
            const filt = body[11];
            interlace = body[12];
            if (width == 0 or height == 0 or width > MAX_DIM or height > MAX_DIM) return error.DimensionsOutOfRange;
            if (comp != 0 or filt != 0 or interlace != 0) return error.UnsupportedFormat;
            seen_ihdr = true;
        } else if (std.mem.eql(u8, chunk_type, "PLTE")) {
            palette_len = @min(body.len / 3, 256);
            for (0..palette_len) |i| {
                palette[i] = .{ body[i * 3], body[i * 3 + 1], body[i * 3 + 2] };
            }
        } else if (std.mem.eql(u8, chunk_type, "tRNS")) {
            if (color_type == 3) {
                trns_len = @min(body.len, 256);
                @memcpy(trns[0..trns_len], body[0..trns_len]);
            } else if (color_type == 0 and body.len >= 2) {
                trns_gray = std.mem.readInt(u16, body[0..2], .big);
            } else if (color_type == 2 and body.len >= 6) {
                trns_rgb = .{
                    std.mem.readInt(u16, body[0..2], .big),
                    std.mem.readInt(u16, body[2..4], .big),
                    std.mem.readInt(u16, body[4..6], .big),
                };
            }
        } else if (std.mem.eql(u8, chunk_type, "IDAT")) {
            idat.appendSlice(gpa, body) catch return error.OutOfMemory;
        } else if (std.mem.eql(u8, chunk_type, "IEND")) {
            break;
        }
    }
    if (!seen_ihdr or idat.items.len == 0) return error.InvalidHeader;

    const samples_per_px: usize = switch (color_type) {
        0 => 1,
        2 => 3,
        3 => 1,
        4 => 2,
        6 => 4,
        else => return error.UnsupportedFormat,
    };
    if (bit_depth != 1 and bit_depth != 2 and bit_depth != 4 and bit_depth != 8 and bit_depth != 16) {
        return error.UnsupportedFormat;
    }
    const bits_per_px = samples_per_px * bit_depth;
    const row_bytes = (@as(usize, width) * bits_per_px + 7) / 8;
    const filter_bpp: usize = @max(1, bits_per_px / 8);
    const expected_raw = (row_bytes + 1) * @as(usize, height);

    var in_reader = std.Io.Reader.fixed(idat.items);
    const window = gpa.alloc(u8, std.compress.flate.max_window_len) catch return error.OutOfMemory;
    defer gpa.free(window);
    var decomp = std.compress.flate.Decompress.init(&in_reader, .zlib, window);
    const raw = gpa.alloc(u8, expected_raw) catch return error.OutOfMemory;
    defer gpa.free(raw);
    decomp.reader.readSliceAll(raw) catch return error.CorruptData;

    for (0..height) |y| {
        const line_off = y * (row_bytes + 1);
        const ftype = raw[line_off];
        const cur = raw[line_off + 1 .. line_off + 1 + row_bytes];
        const prev: ?[]const u8 = if (y > 0) raw[(y - 1) * (row_bytes + 1) + 1 .. (y - 1) * (row_bytes + 1) + 1 + row_bytes] else null;
        switch (ftype) {
            0 => {},
            1 => {
                for (filter_bpp..row_bytes) |x| {
                    cur[x] +%= cur[x - filter_bpp];
                }
            },
            2 => {
                if (prev) |pr| {
                    for (0..row_bytes) |x| cur[x] +%= pr[x];
                }
            },
            3 => {
                for (0..row_bytes) |x| {
                    const a: u16 = if (x >= filter_bpp) cur[x - filter_bpp] else 0;
                    const b: u16 = if (prev) |pr| pr[x] else 0;
                    cur[x] +%= @intCast((a + b) >> 1);
                }
            },
            4 => {
                for (0..row_bytes) |x| {
                    const a: u8 = if (x >= filter_bpp) cur[x - filter_bpp] else 0;
                    const b: u8 = if (prev) |pr| pr[x] else 0;
                    const c: u8 = if (prev != null and x >= filter_bpp) prev.?[x - filter_bpp] else 0;
                    cur[x] +%= paethPredictor(a, b, c);
                }
            },
            else => return error.CorruptData,
        }
    }

    const out = gpa.alloc(u8, @as(usize, width) * @as(usize, height) * 4) catch return error.OutOfMemory;
    for (0..height) |y| {
        const cur = raw[y * (row_bytes + 1) + 1 .. y * (row_bytes + 1) + 1 + row_bytes];
        for (0..width) |x| {
            const dst = (y * @as(usize, width) + x) * 4;
            switch (color_type) {
                6 => {
                    if (bit_depth == 8) {
                        @memcpy(out[dst .. dst + 4], cur[x * 4 .. x * 4 + 4]);
                    } else if (bit_depth == 16) {
                        out[dst + 0] = cur[x * 8 + 0];
                        out[dst + 1] = cur[x * 8 + 2];
                        out[dst + 2] = cur[x * 8 + 4];
                        out[dst + 3] = cur[x * 8 + 6];
                    }
                },
                2 => {
                    if (bit_depth == 8) {
                        const r = cur[x * 3 + 0];
                        const g = cur[x * 3 + 1];
                        const b = cur[x * 3 + 2];
                        var a: u8 = 255;
                        if (trns_rgb) |t| {
                            if (r == t[0] and g == t[1] and b == t[2]) a = 0;
                        }
                        out[dst..][0..4].* = .{ r, g, b, a };
                    } else if (bit_depth == 16) {
                        out[dst..][0..4].* = .{ cur[x * 6], cur[x * 6 + 2], cur[x * 6 + 4], 255 };
                    }
                },
                3 => {
                    const idx = readSubByteSample(cur, x, bit_depth);
                    const rgb = if (idx < palette_len) palette[idx] else .{ 0, 0, 0 };
                    const a: u8 = if (idx < trns_len) trns[idx] else 255;
                    out[dst..][0..4].* = .{ rgb[0], rgb[1], rgb[2], a };
                },
                0 => {
                    const g = if (bit_depth == 16) cur[x * 2] else scaleSampleTo8(readSubByteSample(cur, x, bit_depth), bit_depth);
                    var a: u8 = 255;
                    if (trns_gray) |tg| {
                        if (g == (tg & 0xFF)) a = 0;
                    }
                    out[dst..][0..4].* = .{ g, g, g, a };
                },
                4 => {
                    if (bit_depth == 8) {
                        const g = cur[x * 2];
                        out[dst..][0..4].* = .{ g, g, g, cur[x * 2 + 1] };
                    } else if (bit_depth == 16) {
                        const g = cur[x * 4];
                        out[dst..][0..4].* = .{ g, g, g, cur[x * 4 + 2] };
                    }
                },
                else => unreachable,
            }
        }
    }
    return .{ .width = width, .height = height, .channels = 4, .pixels = out };
}

fn readSubByteSample(row: []const u8, x: usize, bit_depth: u8) u8 {
    return switch (bit_depth) {
        8 => row[x],
        4 => blk: {
            const b = row[x >> 1];
            break :blk if ((x & 1) == 0) (b >> 4) else (b & 0x0F);
        },
        2 => blk: {
            const b = row[x >> 2];
            const shift: u3 = @intCast(6 - (x & 3) * 2);
            break :blk (b >> shift) & 0x03;
        },
        1 => blk: {
            const b = row[x >> 3];
            const shift: u3 = @intCast(7 - (x & 7));
            break :blk (b >> shift) & 0x01;
        },
        else => 0,
    };
}

fn scaleSampleTo8(v: u8, bit_depth: u8) u8 {
    return switch (bit_depth) {
        1 => if (v != 0) 255 else 0,
        2 => v * 85,
        4 => v * 17,
        else => v,
    };
}

const zigzag = [64]u8{
    0,  1,  8,  16, 9,  2,  3,  10,
    17, 24, 32, 25, 18, 11, 4,  5,
    12, 19, 26, 33, 40, 48, 41, 34,
    27, 20, 13, 6,  7,  14, 21, 28,
    35, 42, 49, 56, 57, 50, 43, 36,
    29, 22, 15, 23, 30, 37, 44, 51,
    58, 59, 52, 45, 38, 31, 39, 46,
    53, 60, 61, 54, 47, 55, 62, 63,
};

const HuffTable = struct {
    valid: bool = false,
    counts: [16]u8 = @splat(0),
    symbols: [256]u8 = @splat(0),
    max_code: [17]i32 = @splat(-1),
    val_offset: [17]i32 = @splat(0),
    fast: [256]u16 = @splat(0),

    fn build(self: *HuffTable) DecodeError!void {
        self.fast = @splat(0);
        var code: i32 = 0;
        var k: usize = 0;
        for (1..17) |bits| {
            const cnt = self.counts[bits - 1];
            if (cnt == 0) {
                self.max_code[bits] = -1;
            } else {
                if (code + cnt > @as(i32, 1) << @intCast(bits)) return error.CorruptData;
                self.val_offset[bits] = @as(i32, @intCast(k)) - code;
                for (0..cnt) |_| {
                    const sym = self.symbols[k];
                    if (bits <= 8) {
                        const shift: u3 = @intCast(8 - bits);
                        const base: usize = @intCast(code << shift);
                        const rep = @as(usize, 1) << shift;
                        for (0..rep) |r| {
                            self.fast[base + r] = (@as(u16, @intCast(bits)) << 8) | sym;
                        }
                    }
                    code += 1;
                    k += 1;
                }
                self.max_code[bits] = code - 1;
            }
            code <<= 1;
        }
        self.valid = true;
    }
};

const BitReader = struct {
    data: []const u8,
    pos: usize,
    buf: u32 = 0,
    bits: u6 = 0,
    eof: bool = false,

    fn fill(self: *BitReader) void {
        while (self.bits <= 24) {
            if (self.pos >= self.data.len) {
                self.eof = true;
                break;
            }
            const b = self.data[self.pos];
            self.pos += 1;
            if (b == 0xFF) {
                if (self.pos < self.data.len and self.data[self.pos] == 0x00) {
                    self.pos += 1;
                } else {
                    self.pos -= 1;
                    self.eof = true;
                    break;
                }
            }
            self.buf = (self.buf << 8) | b;
            self.bits += 8;
        }
    }

    fn peek(self: *BitReader, n: u5) u32 {
        if (self.bits < n) self.fill();
        if (self.bits < n) {
            const missing: u5 = @intCast(n - self.bits);
            return (self.buf << missing) & ((@as(u32, 1) << n) - 1);
        }
        const shift: u5 = @intCast(self.bits - n);
        return (self.buf >> shift) & ((@as(u32, 1) << n) - 1);
    }

    fn drop(self: *BitReader, n: u5) void {
        if (self.bits >= n) {
            self.bits -= n;
        } else {
            self.bits = 0;
        }
    }

    fn getBits(self: *BitReader, n: u5) u32 {
        if (n == 0) return 0;
        const v = self.peek(n);
        self.drop(n);
        return v;
    }

    fn decodeHuff(self: *BitReader, ht: *const HuffTable) ?u8 {
        if (!ht.valid) return null;
        if (self.bits < 8) self.fill();
        const f = ht.fast[self.peek(8)];
        if (f != 0) {
            const len: u5 = @intCast(f >> 8);
            self.drop(len);
            return @truncate(f);
        }
        var code: i32 = 0;
        for (1..17) |bits| {
            code = (code << 1) | @as(i32, @intCast(self.getBits(1)));
            if (code <= ht.max_code[bits]) {
                const idx: usize = @intCast(code + ht.val_offset[bits]);
                return ht.symbols[idx];
            }
        }
        return null;
    }

    fn receiveExtend(self: *BitReader, s: u5) i32 {
        if (s == 0) return 0;
        const v: i32 = @intCast(self.getBits(s));
        const thresh: i32 = @as(i32, 1) << (s - 1);
        if (v < thresh) return v - ((@as(i32, 1) << s) - 1);
        return v;
    }

    fn resetForRestart(self: *BitReader) void {
        self.buf = 0;
        self.bits = 0;
        self.eof = false;
        while (self.pos + 1 < self.data.len) {
            if (self.data[self.pos] == 0xFF) {
                const m = self.data[self.pos + 1];
                if (m >= 0xD0 and m <= 0xD7) {
                    self.pos += 2;
                    return;
                }
                if (m != 0xFF) return;
            }
            self.pos += 1;
        }
    }
};

const JpegComp = struct {
    id: u8 = 0,
    h_samp: u8 = 1,
    v_samp: u8 = 1,
    qt_id: u8 = 0,
    dc_ht: u8 = 0,
    ac_ht: u8 = 0,
    dc_pred: i32 = 0,
    blocks_w: usize = 0,
    blocks_h: usize = 0,
    coeffs: []i16 = &.{},
    pixels: []u8 = &.{},
};

fn idct8x8(block: *const [64]i16, qt: *const [64]u16, out: *[64]u8) void {
    var tmp: [64]f32 = undefined;
    for (0..8) |r| {
        var s: [8]f32 = undefined;
        for (0..8) |k| {
            s[k] = @as(f32, @floatFromInt(block[r * 8 + k])) * @as(f32, @floatFromInt(qt[r * 8 + k]));
        }
        idct1d(&s, tmp[r * 8 ..][0..8]);
    }
    for (0..8) |c| {
        var col: [8]f32 = undefined;
        for (0..8) |k| col[k] = tmp[k * 8 + c];
        var res: [8]f32 = undefined;
        idct1d(&col, &res);
        for (0..8) |r| {
            const v = @round(res[r] * 0.25 + 128.0);
            out[r * 8 + c] = @intFromFloat(std.math.clamp(v, 0.0, 255.0));
        }
    }
}

const cos_table = blk: {
    @setEvalBranchQuota(10000);
    var t: [8][8]f32 = undefined;
    for (0..8) |x| {
        for (0..8) |u| {
            const c: f32 = if (u == 0) 0.7071067811865475 else 1.0;
            const angle = (@as(f64, @floatFromInt(2 * x + 1)) * @as(f64, @floatFromInt(u)) * std.math.pi) / 16.0;
            t[x][u] = c * @as(f32, @floatCast(@cos(angle)));
        }
    }
    break :blk t;
};

fn idct1d(in: *const [8]f32, out: *[8]f32) void {
    for (0..8) |x| {
        var sum: f32 = 0.0;
        inline for (0..8) |u| {
            sum += in[u] * cos_table[x][u];
        }
        out[x] = sum;
    }
}

pub fn decodeJpegRgb(gpa: std.mem.Allocator, data: []const u8) DecodeError!DecodedImage {
    if (data.len < 4 or data[0] != 0xFF or data[1] != 0xD8) return error.InvalidHeader;

    var qts: [4][64]u16 = @splat(@splat(1));
    var dc_hts: [4]HuffTable = @splat(.{});
    var ac_hts: [4]HuffTable = @splat(.{});
    var comps: [4]JpegComp = @splat(.{});
    var num_comps: usize = 0;
    var width: u32 = 0;
    var height: u32 = 0;
    var progressive = false;
    var restart_interval: u16 = 0;
    var max_h: u8 = 1;
    var max_v: u8 = 1;
    var mcu_w: usize = 0;
    var mcu_h: usize = 0;

    defer {
        for (0..num_comps) |i| {
            if (comps[i].coeffs.len > 0) gpa.free(comps[i].coeffs);
            if (comps[i].pixels.len > 0) gpa.free(comps[i].pixels);
        }
    }

    var pos: usize = 2;
    while (pos + 2 <= data.len) {
        if (data[pos] != 0xFF) {
            pos += 1;
            continue;
        }
        while (pos < data.len and data[pos] == 0xFF) pos += 1;
        if (pos >= data.len) break;
        const marker = data[pos];
        pos += 1;

        if (marker == 0xD9) break;
        if (marker == 0x00 or (marker >= 0xD0 and marker <= 0xD7)) continue;
        if (pos + 2 > data.len) return error.CorruptData;
        const seg_len = std.mem.readInt(u16, data[pos..][0..2], .big);
        if (seg_len < 2 or pos + seg_len > data.len) return error.CorruptData;
        const seg = data[pos + 2 .. pos + seg_len];
        pos += seg_len;

        switch (marker) {
            0xDB => {
                var i: usize = 0;
                while (i < seg.len) {
                    const pq_tq = seg[i];
                    i += 1;
                    const prec = pq_tq >> 4;
                    const tq = pq_tq & 0x0F;
                    if (tq >= 4) return error.CorruptData;
                    if (prec == 0) {
                        if (i + 64 > seg.len) return error.CorruptData;
                        for (0..64) |k| qts[tq][zigzag[k]] = seg[i + k];
                        i += 64;
                    } else if (prec == 1) {
                        if (i + 128 > seg.len) return error.CorruptData;
                        for (0..64) |k| qts[tq][zigzag[k]] = std.mem.readInt(u16, seg[i + k * 2 ..][0..2], .big);
                        i += 128;
                    } else return error.UnsupportedFormat;
                }
            },
            0xC4 => {
                var i: usize = 0;
                while (i < seg.len) {
                    if (i + 17 > seg.len) return error.CorruptData;
                    const tc_th = seg[i];
                    i += 1;
                    const tc = tc_th >> 4;
                    const th = tc_th & 0x0F;
                    if (tc > 1 or th >= 4) return error.CorruptData;
                    const ht = if (tc == 0) &dc_hts[th] else &ac_hts[th];
                    var total: usize = 0;
                    for (0..16) |k| {
                        ht.counts[k] = seg[i + k];
                        total += seg[i + k];
                    }
                    i += 16;
                    if (total > 256 or i + total > seg.len) return error.CorruptData;
                    @memcpy(ht.symbols[0..total], seg[i .. i + total]);
                    i += total;
                    try ht.build();
                }
            },
            0xDD => {
                if (seg.len >= 2) restart_interval = std.mem.readInt(u16, seg[0..2], .big);
            },
            0xC0, 0xC2 => {
                if (seg.len < 6) return error.InvalidHeader;
                progressive = (marker == 0xC2);
                const prec = seg[0];
                if (prec != 8) return error.UnsupportedFormat;
                height = std.mem.readInt(u16, seg[1..3], .big);
                width = std.mem.readInt(u16, seg[3..5], .big);
                const count = seg[5];
                if (width == 0 or height == 0 or width > MAX_DIM or height > MAX_DIM) return error.DimensionsOutOfRange;
                if (count != 1 and count != 3) return error.UnsupportedFormat;
                if (num_comps != 0 or seg.len < 6 + @as(usize, count) * 3) return error.CorruptData;
                num_comps = count;

                max_h = 1;
                max_v = 1;
                for (0..num_comps) |ci| {
                    const id = seg[6 + ci * 3];
                    const hv = seg[6 + ci * 3 + 1];
                    const qt_id = seg[6 + ci * 3 + 2];
                    const hs = hv >> 4;
                    const vs = hv & 0x0F;
                    if (hs == 0 or vs == 0 or hs > 4 or vs > 4 or qt_id >= 4) return error.UnsupportedFormat;
                    comps[ci] = .{ .id = id, .h_samp = hs, .v_samp = vs, .qt_id = qt_id };
                    if (hs > max_h) max_h = hs;
                    if (vs > max_v) max_v = vs;
                }
                for (comps[0..num_comps]) |c| {
                    if (max_h % c.h_samp != 0 or max_v % c.v_samp != 0) return error.UnsupportedFormat;
                }
                mcu_w = (width + max_h * 8 - 1) / (max_h * 8);
                mcu_h = (height + max_v * 8 - 1) / (max_v * 8);
                for (0..num_comps) |ci| {
                    comps[ci].blocks_w = mcu_w * comps[ci].h_samp;
                    comps[ci].blocks_h = mcu_h * comps[ci].v_samp;
                    const nblk = comps[ci].blocks_w * comps[ci].blocks_h;
                    comps[ci].coeffs = gpa.alloc(i16, nblk * 64) catch return error.OutOfMemory;
                    @memset(comps[ci].coeffs, 0);
                }
            },
            0xDA => {
                if (num_comps == 0 or seg.len < 4) return error.CorruptData;
                const ns = seg[0];
                if (ns == 0 or ns > num_comps or seg.len < 1 + ns * 2 + 3) return error.CorruptData;
                var scan_comps: [4]usize = undefined;
                for (0..ns) |si| {
                    const cs = seg[1 + si * 2];
                    const td_ta = seg[1 + si * 2 + 1];
                    var found: ?usize = null;
                    for (0..num_comps) |ci| {
                        if (comps[ci].id == cs) {
                            found = ci;
                            break;
                        }
                    }
                    const ci = found orelse return error.CorruptData;
                    comps[ci].dc_ht = td_ta >> 4;
                    comps[ci].ac_ht = td_ta & 0x0F;
                    if (comps[ci].dc_ht >= 4 or comps[ci].ac_ht >= 4) return error.CorruptData;
                    scan_comps[si] = ci;
                }
                const ss = seg[1 + ns * 2];
                const se = seg[1 + ns * 2 + 1];
                const ah_al = seg[1 + ns * 2 + 2];
                const ah: u5 = @intCast(ah_al >> 4);
                const al: u5 = @intCast(ah_al & 0x0F);
                if (progressive and (ah > 13 or al > 13)) return error.CorruptData;

                var br: BitReader = .{ .data = data, .pos = pos };
                for (0..num_comps) |ci| comps[ci].dc_pred = 0;

                if (!progressive) {
                    try decodeBaselineScan(&br, comps[0..num_comps], scan_comps[0..ns], &dc_hts, &ac_hts, mcu_w, mcu_h, restart_interval);
                } else {
                    try decodeProgressiveScan(&br, comps[0..num_comps], scan_comps[0..ns], &dc_hts, &ac_hts, mcu_w, mcu_h, restart_interval, ss, se, ah, al, width, height, max_h, max_v);
                }
                pos = br.pos;
            },
            else => {},
        }
    }

    if (num_comps == 0 or width == 0 or height == 0) return error.InvalidHeader;

    for (0..num_comps) |ci| {
        const cw = comps[ci].blocks_w * 8;
        const ch = comps[ci].blocks_h * 8;
        comps[ci].pixels = gpa.alloc(u8, cw * ch) catch return error.OutOfMemory;
        const qt = &qts[comps[ci].qt_id];
        for (0..comps[ci].blocks_h) |by| {
            for (0..comps[ci].blocks_w) |bx| {
                const blk_idx = by * comps[ci].blocks_w + bx;
                var px8: [64]u8 = undefined;
                idct8x8(comps[ci].coeffs[blk_idx * 64 ..][0..64], qt, &px8);
                for (0..8) |r| {
                    const dst_off = (by * 8 + r) * cw + bx * 8;
                    @memcpy(comps[ci].pixels[dst_off .. dst_off + 8], px8[r * 8 .. r * 8 + 8]);
                }
            }
        }
    }

    const out = gpa.alloc(u8, @as(usize, width) * @as(usize, height) * 3) catch return error.OutOfMemory;
    if (num_comps == 1) {
        const cw = comps[0].blocks_w * 8;
        for (0..height) |y| {
            for (0..width) |x| {
                const v = comps[0].pixels[y * cw + x];
                const d = (y * @as(usize, width) + x) * 3;
                out[d..][0..3].* = .{ v, v, v };
            }
        }
    } else {
        const cw0 = comps[0].blocks_w * 8;
        const cw1 = comps[1].blocks_w * 8;
        const cw2 = comps[2].blocks_w * 8;
        const sx0 = max_h / comps[0].h_samp;
        const sy0 = max_v / comps[0].v_samp;
        const sx1 = max_h / comps[1].h_samp;
        const sy1 = max_v / comps[1].v_samp;
        const sx2 = max_h / comps[2].h_samp;
        const sy2 = max_v / comps[2].v_samp;
        for (0..height) |y| {
            for (0..width) |x| {
                const yv: f32 = @floatFromInt(comps[0].pixels[(y / sy0) * cw0 + (x / sx0)]);
                const cb: f32 = @as(f32, @floatFromInt(comps[1].pixels[(y / sy1) * cw1 + (x / sx1)])) - 128.0;
                const cr: f32 = @as(f32, @floatFromInt(comps[2].pixels[(y / sy2) * cw2 + (x / sx2)])) - 128.0;
                const r = std.math.clamp(@round(yv + 1.402 * cr), 0.0, 255.0);
                const g = std.math.clamp(@round(yv - 0.344136 * cb - 0.714136 * cr), 0.0, 255.0);
                const b = std.math.clamp(@round(yv + 1.772 * cb), 0.0, 255.0);
                const d = (y * @as(usize, width) + x) * 3;
                out[d + 0] = @intFromFloat(r);
                out[d + 1] = @intFromFloat(g);
                out[d + 2] = @intFromFloat(b);
            }
        }
    }
    return .{ .width = width, .height = height, .channels = 3, .pixels = out };
}

fn decodeBaselineBlock(br: *BitReader, coeff: *[64]i16, dc_pred: *i32, dc_ht: *const HuffTable, ac_ht: *const HuffTable) DecodeError!void {
    const s_dc = br.decodeHuff(dc_ht) orelse return error.CorruptData;
    if (s_dc > 15) return error.CorruptData;
    dc_pred.* +|= br.receiveExtend(@intCast(s_dc));
    coeff[0] = @intCast(std.math.clamp(dc_pred.*, -32768, 32767));

    var k: usize = 1;
    while (k < 64) {
        const rs = br.decodeHuff(ac_ht) orelse return error.CorruptData;
        if (rs == 0x00) break;
        const run: usize = rs >> 4;
        const size: u5 = @intCast(rs & 0x0F);
        if (rs == 0xF0) {
            k += 16;
            continue;
        }
        k += run;
        if (k >= 64) break;
        const val = br.receiveExtend(size);
        coeff[zigzag[k]] = @intCast(std.math.clamp(val, -32768, 32767));
        k += 1;
    }
}

fn decodeBaselineScan(
    br: *BitReader,
    comps: []JpegComp,
    scan_comps: []const usize,
    dc_hts: *const [4]HuffTable,
    ac_hts: *const [4]HuffTable,
    mcu_w: usize,
    mcu_h: usize,
    restart_interval: u16,
) DecodeError!void {
    var mcu_idx: usize = 0;
    for (0..mcu_h) |my| {
        for (0..mcu_w) |mx| {
            if (restart_interval > 0 and mcu_idx > 0 and (mcu_idx % restart_interval) == 0) {
                br.resetForRestart();
                for (scan_comps) |ci| comps[ci].dc_pred = 0;
            }
            for (scan_comps) |ci| {
                const c = &comps[ci];
                for (0..c.v_samp) |vy| {
                    for (0..c.h_samp) |hx| {
                        const bx = mx * c.h_samp + hx;
                        const by = my * c.v_samp + vy;
                        const blk = (by * c.blocks_w + bx) * 64;
                        try decodeBaselineBlock(br, c.coeffs[blk..][0..64], &c.dc_pred, &dc_hts[c.dc_ht], &ac_hts[c.ac_ht]);
                    }
                }
            }
            mcu_idx += 1;
        }
    }
}

fn decodeProgressiveScan(
    br: *BitReader,
    comps: []JpegComp,
    scan_comps: []const usize,
    dc_hts: *const [4]HuffTable,
    ac_hts: *const [4]HuffTable,
    mcu_w: usize,
    mcu_h: usize,
    restart_interval: u16,
    ss: u8,
    se: u8,
    ah: u5,
    al: u5,
    width: u32,
    height: u32,
    max_h: u8,
    max_v: u8,
) DecodeError!void {
    if (ss == 0 and se == 0) {
        var mcu_idx: usize = 0;
        for (0..mcu_h) |my| {
            for (0..mcu_w) |mx| {
                if (restart_interval > 0 and mcu_idx > 0 and (mcu_idx % restart_interval) == 0) {
                    br.resetForRestart();
                    for (scan_comps) |ci| comps[ci].dc_pred = 0;
                }
                for (scan_comps) |ci| {
                    const c = &comps[ci];
                    for (0..c.v_samp) |vy| {
                        for (0..c.h_samp) |hx| {
                            const bx = mx * c.h_samp + hx;
                            const by = my * c.v_samp + vy;
                            const blk = (by * c.blocks_w + bx) * 64;
                            if (ah == 0) {
                                const s_dc = br.decodeHuff(&dc_hts[c.dc_ht]) orelse return error.CorruptData;
                                if (s_dc > 15) return error.CorruptData;
                                c.dc_pred +|= br.receiveExtend(@intCast(s_dc));
                                c.coeffs[blk] = @intCast(std.math.clamp(c.dc_pred << al, -32768, 32767));
                            } else {
                                if (br.getBits(1) != 0) {
                                    c.coeffs[blk] |= @as(i16, 1) << @intCast(al);
                                }
                            }
                        }
                    }
                }
                mcu_idx += 1;
            }
        }
    } else {
        const ci = scan_comps[0];
        const c = &comps[ci];
        const comp_w = (width * c.h_samp + max_h - 1) / max_h;
        const comp_h = (height * c.v_samp + max_v - 1) / max_v;
        const bw = (comp_w + 7) / 8;
        const bh = (comp_h + 7) / 8;
        const ac_ht = &ac_hts[c.ac_ht];
        var eob_run: u32 = 0;
        var blk_count: usize = 0;
        for (0..bh) |by| {
            for (0..bw) |bx| {
                if (restart_interval > 0 and blk_count > 0 and (blk_count % restart_interval) == 0) {
                    br.resetForRestart();
                    eob_run = 0;
                }
                const blk = (by * c.blocks_w + bx) * 64;
                const coeff = c.coeffs[blk..][0..64];
                if (ah == 0) {
                    if (eob_run > 0) {
                        eob_run -= 1;
                    } else {
                        var k: usize = ss;
                        while (k <= se and k < 64) {
                            const rs = br.decodeHuff(ac_ht) orelse return error.CorruptData;
                            const r: u5 = @intCast(rs >> 4);
                            const s: u5 = @intCast(rs & 0x0F);
                            if (s == 0) {
                                if (r == 15) {
                                    k += 16;
                                } else {
                                    eob_run = (@as(u32, 1) << r) + br.getBits(r) - 1;
                                    break;
                                }
                            } else {
                                k += r;
                                if (k > se or k >= 64) break;
                                const v = br.receiveExtend(s) << al;
                                coeff[zigzag[k]] = @intCast(std.math.clamp(v, -32768, 32767));
                                k += 1;
                            }
                        }
                    }
                } else {
                    const p1: i16 = @as(i16, 1) << @intCast(al);
                    const m1: i16 = -p1;
                    var k: usize = ss;
                    if (eob_run == 0) {
                        while (k <= se and k < 64) {
                            const rs = br.decodeHuff(ac_ht) orelse return error.CorruptData;
                            var r: usize = rs >> 4;
                            const s: u5 = @intCast(rs & 0x0F);
                            var new_val: i16 = 0;
                            if (s != 0) {
                                new_val = if (br.getBits(1) != 0) p1 else m1;
                            } else if (r != 15) {
                                eob_run = (@as(u32, 1) << @intCast(r)) + br.getBits(@intCast(r));
                                break;
                            }
                            while (k <= se and k < 64) : (k += 1) {
                                const zk = zigzag[k];
                                if (coeff[zk] != 0) {
                                    if (br.getBits(1) != 0) {
                                        coeff[zk] = if (coeff[zk] > 0) coeff[zk] +| p1 else coeff[zk] -| p1;
                                    }
                                } else {
                                    if (r == 0) {
                                        if (s != 0) coeff[zk] = new_val;
                                        k += 1;
                                        break;
                                    }
                                    r -= 1;
                                }
                            }
                        }
                    }
                    if (eob_run > 0) {
                        while (k <= se and k < 64) : (k += 1) {
                            const zk = zigzag[k];
                            if (coeff[zk] != 0 and br.getBits(1) != 0) {
                                coeff[zk] = if (coeff[zk] > 0) coeff[zk] +| p1 else coeff[zk] -| p1;
                            }
                        }
                        eob_run -= 1;
                    }
                }
                blk_count += 1;
            }
        }
    }
}

/// Extract a crop rectangle `[cx..cx+cw, cy..cy+ch]` from an ARGB8888 (`0xAARRGGBB`)
/// framebuffer and optionally scale it to `out_w x out_h` tightly-packed RGB bytes.
pub fn extractCropScaleRgb(
    gpa: std.mem.Allocator,
    fb_argb: []const u32,
    fb_w: u32,
    fb_h: u32,
    cx: u32,
    cy: u32,
    cw: u32,
    ch: u32,
    out_w: u32,
    out_h: u32,
) error{OutOfMemory}![]u8 {
    std.debug.assert(cw > 0 and ch > 0 and out_w > 0 and out_h > 0);
    std.debug.assert(cx + cw <= fb_w and cy + ch <= fb_h);
    const rgb = try gpa.alloc(u8, @as(usize, out_w) * @as(usize, out_h) * 3);
    if (out_w == cw and out_h == ch) {
        var di: usize = 0;
        for (0..ch) |dy| {
            const row = fb_argb[@as(usize, cy + @as(u32, @intCast(dy))) * fb_w + cx ..][0..cw];
            for (row) |p| {
                rgb[di] = @truncate(p >> 16);
                rgb[di + 1] = @truncate(p >> 8);
                rgb[di + 2] = @truncate(p);
                di += 3;
            }
        }
        return rgb;
    }
    // Box-filter downscale / bilinear-ish area average when shrinking, nearest when enlarging.
    const sx: f64 = @as(f64, @floatFromInt(cw)) / @as(f64, @floatFromInt(out_w));
    const sy: f64 = @as(f64, @floatFromInt(ch)) / @as(f64, @floatFromInt(out_h));
    var di: usize = 0;
    for (0..out_h) |oy| {
        const y0_f = @as(f64, @floatFromInt(oy)) * sy;
        const y1_f = @as(f64, @floatFromInt(oy + 1)) * sy;
        const y0: u32 = @min(ch - 1, @as(u32, @intFromFloat(@floor(y0_f))));
        const y1: u32 = @min(ch, @max(y0 + 1, @as(u32, @intFromFloat(@ceil(y1_f)))));
        for (0..out_w) |ox| {
            const x0_f = @as(f64, @floatFromInt(ox)) * sx;
            const x1_f = @as(f64, @floatFromInt(ox + 1)) * sx;
            const x0: u32 = @min(cw - 1, @as(u32, @intFromFloat(@floor(x0_f))));
            const x1: u32 = @min(cw, @max(x0 + 1, @as(u32, @intFromFloat(@ceil(x1_f)))));
            var sr: u64 = 0;
            var sg: u64 = 0;
            var sb: u64 = 0;
            var cnt: u64 = 0;
            var yy = y0;
            while (yy < y1) : (yy += 1) {
                const base = @as(usize, cy + yy) * fb_w + cx;
                var xx = x0;
                while (xx < x1) : (xx += 1) {
                    const p = fb_argb[base + xx];
                    sr += (p >> 16) & 0xFF;
                    sg += (p >> 8) & 0xFF;
                    sb += p & 0xFF;
                    cnt += 1;
                }
            }
            rgb[di] = @intCast((sr + cnt / 2) / cnt);
            rgb[di + 1] = @intCast((sg + cnt / 2) / cnt);
            rgb[di + 2] = @intCast((sb + cnt / 2) / cnt);
            di += 3;
        }
    }
    return rgb;
}

const BitWriter = struct {
    out: *std.ArrayList(u8),
    gpa: std.mem.Allocator,
    bits: u64 = 0,
    nbits: u6 = 0,

    fn writeLsb(self: *BitWriter, val: u32, count: u6) error{OutOfMemory}!void {
        self.bits |= (@as(u64, val) << self.nbits);
        self.nbits += count;
        while (self.nbits >= 8) {
            try self.out.append(self.gpa, @truncate(self.bits));
            self.bits >>= 8;
            self.nbits -= 8;
        }
    }

    fn writeMsb(self: *BitWriter, code: u32, count: u5) error{OutOfMemory}!void {
        var rev: u32 = 0;
        var c = code;
        var i: u5 = 0;
        while (i < count) : (i += 1) {
            rev = (rev << 1) | (c & 1);
            c >>= 1;
        }
        try self.writeLsb(rev, count);
    }

    fn writeFixedLitLen(self: *BitWriter, sym: u16) error{OutOfMemory}!void {
        if (sym <= 143) {
            try self.writeMsb(0x30 + @as(u32, sym), 8);
        } else if (sym <= 255) {
            try self.writeMsb(0x190 + @as(u32, sym - 144), 9);
        } else if (sym <= 279) {
            try self.writeMsb(@as(u32, sym - 256), 7);
        } else {
            try self.writeMsb(0xC0 + @as(u32, sym - 280), 8);
        }
    }

    fn flush(self: *BitWriter) error{OutOfMemory}!void {
        if (self.nbits > 0) {
            try self.out.append(self.gpa, @truncate(self.bits));
            self.bits = 0;
            self.nbits = 0;
        }
    }
};

const len_base = [_]u16{
    3,  4,  5,  6,  7,  8,  9,  10, 11,  13,  15,  17,  19,  23,  27,  31,
    35, 43, 51, 59, 67, 83, 99, 115, 131, 163, 195, 227, 258,
};
const len_extra = [_]u4{
    0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2,
    3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0,
};
const dist_base = [_]u16{
    1,    2,    3,    4,    5,    7,    9,    13,    17,    25,
    33,   49,   65,   97,   129,  193,  257,  385,   513,   769,
    1025, 1537, 2049, 3073, 4097, 6145, 8193, 12289, 16385, 24577,
};
const dist_extra = [_]u4{
    0, 0, 0, 0, 1, 1, 2, 2,  3,  3,
    4, 4, 5, 5, 6, 6, 7, 7,  8,  8,
    9, 9, 10, 10, 11, 11, 12, 12, 13, 13,
};

fn emitLengthDist(bw: *BitWriter, length: usize, dist: usize) error{OutOfMemory}!void {
    var li: usize = 0;
    while (li + 1 < len_base.len and length >= len_base[li + 1]) : (li += 1) {}
    try bw.writeFixedLitLen(@intCast(257 + li));
    if (len_extra[li] > 0) {
        try bw.writeLsb(@intCast(length - len_base[li]), len_extra[li]);
    }
    var di: usize = 0;
    while (di + 1 < dist_base.len and dist >= dist_base[di + 1]) : (di += 1) {}
    try bw.writeMsb(@intCast(di), 5);
    if (dist_extra[di] > 0) {
        try bw.writeLsb(@intCast(dist - dist_base[di]), dist_extra[di]);
    }
}

fn deflateZlibFixed(gpa: std.mem.Allocator, raw: []const u8, out: *std.ArrayList(u8)) error{OutOfMemory}!void {
    // Zlib header: CM=8, CINFO=7, FCHECK=1 (0x7801 % 31 == 0)
    try out.appendSlice(gpa, &.{ 0x78, 0x01 });

    var bw: BitWriter = .{ .out = out, .gpa = gpa };
    // BFINAL=1, BTYPE=01 (fixed Huffman)
    try bw.writeLsb(0b011, 3);

    const hash_bits = 12;
    const hash_size = 1 << hash_bits;
    const head = try gpa.alloc(u32, hash_size);
    defer gpa.free(head);
    @memset(head, std.math.maxInt(u32));

    var pos: usize = 0;
    while (pos < raw.len) {
        var best_len: usize = 0;
        var best_dist: usize = 0;
        if (pos + 3 <= raw.len) {
            const h: usize = ((@as(usize, raw[pos]) << 10) ^ (@as(usize, raw[pos + 1]) << 5) ^ @as(usize, raw[pos + 2])) & (hash_size - 1);
            const prev = head[h];
            head[h] = @intCast(pos);
            if (prev != std.math.maxInt(u32)) {
                const dist = pos - @as(usize, prev);
                if (dist > 0 and dist <= 32768) {
                    const max_l = @min(@as(usize, 258), raw.len - pos);
                    var l: usize = 0;
                    while (l < max_l and raw[@as(usize, prev) + l] == raw[pos + l]) : (l += 1) {}
                    if (l >= 3) {
                        best_len = l;
                        best_dist = dist;
                    }
                }
            }
        }
        if (best_len >= 3) {
            try emitLengthDist(&bw, best_len, best_dist);
            const end_p = pos + best_len;
            pos += 1;
            while (pos < end_p) : (pos += 1) {
                if (pos + 3 <= raw.len) {
                    const h: usize = ((@as(usize, raw[pos]) << 10) ^ (@as(usize, raw[pos + 1]) << 5) ^ @as(usize, raw[pos + 2])) & (hash_size - 1);
                    head[h] = @intCast(pos);
                }
            }
        } else {
            try bw.writeFixedLitLen(raw[pos]);
            pos += 1;
        }
    }
    try bw.writeFixedLitLen(256);
    try bw.flush();

    const adler = std.hash.Adler32.hash(raw);
    var adler_buf: [4]u8 = undefined;
    std.mem.writeInt(u32, &adler_buf, adler, .big);
    try out.appendSlice(gpa, &adler_buf);
}

fn appendPngChunk(gpa: std.mem.Allocator, out: *std.ArrayList(u8), chunk_type: *const [4]u8, body: []const u8) error{OutOfMemory}!void {
    var len_buf: [4]u8 = undefined;
    std.mem.writeInt(u32, &len_buf, @intCast(body.len), .big);
    try out.appendSlice(gpa, &len_buf);
    try out.appendSlice(gpa, chunk_type);
    try out.appendSlice(gpa, body);
    var crc = std.hash.Crc32.init();
    crc.update(chunk_type);
    crc.update(body);
    var crc_buf: [4]u8 = undefined;
    std.mem.writeInt(u32, &crc_buf, crc.final(), .big);
    try out.appendSlice(gpa, &crc_buf);
}

/// Encode tightly-packed 24-bit RGB pixels (`width * height * 3` bytes) into a valid PNG.
pub fn encodePngRgb(gpa: std.mem.Allocator, width: u32, height: u32, rgb: []const u8) error{OutOfMemory}![]u8 {
    std.debug.assert(width > 0 and height > 0 and width <= MAX_DIM and height <= MAX_DIM);
    const stride = @as(usize, width) * 3;
    std.debug.assert(rgb.len >= stride * @as(usize, height));

    // PNG Sub filter (type 1): each byte stores (cur - left) mod 256.
    const raw = try gpa.alloc(u8, (stride + 1) * @as(usize, height));
    defer gpa.free(raw);
    for (0..height) |y| {
        const src = rgb[y * stride ..][0..stride];
        const dst = raw[y * (stride + 1) ..][0 .. stride + 1];
        dst[0] = 1; // Filter type: Sub
        for (0..stride) |x| {
            const left: u8 = if (x >= 3) src[x - 3] else 0;
            dst[1 + x] = src[x] -% left;
        }
    }

    var idat: std.ArrayList(u8) = .empty;
    defer idat.deinit(gpa);
    try deflateZlibFixed(gpa, raw, &idat);

    var png: std.ArrayList(u8) = .empty;
    errdefer png.deinit(gpa);
    try png.appendSlice(gpa, "\x89PNG\r\n\x1a\n");

    var ihdr: [13]u8 = undefined;
    std.mem.writeInt(u32, ihdr[0..4], width, .big);
    std.mem.writeInt(u32, ihdr[4..8], height, .big);
    ihdr[8] = 8; // bit depth
    ihdr[9] = 2; // color type: RGB
    ihdr[10] = 0; // compression
    ihdr[11] = 0; // filter
    ihdr[12] = 0; // interlace
    try appendPngChunk(gpa, &png, "IHDR", &ihdr);
    try appendPngChunk(gpa, &png, "IDAT", idat.items);
    try appendPngChunk(gpa, &png, "IEND", &.{});

    return png.toOwnedSlice(gpa);
}
