//! WebP still images: VP8 (RFC 6386 key frames), VP8L and ALPH (RFC 9649).
//! Output matches libwebp's default decoder bit for bit, including its chroma upsampling.

const std = @import("std");
const image = @import("image.zig");
const tables = @import("webp_tables.zig");

const Allocator = std.mem.Allocator;
const Error = image.DecodeError;
const DecodedImage = image.DecodedImage;

pub fn isWebp(data: []const u8) bool {
    return data.len >= 12 and std.mem.eql(u8, data[0..4], "RIFF") and std.mem.eql(u8, data[8..12], "WEBP");
}

/// Animated files are rejected: the viewer shows still images only.
pub fn decodeRgba(gpa: Allocator, data: []const u8) Error!DecodedImage {
    if (!isWebp(data)) return error.InvalidHeader;
    const riff_len: usize = std.mem.readInt(u32, data[4..8], .little);
    if (riff_len < 4 or riff_len > data.len - 8) return error.CorruptData;
    const body = data[12 .. 8 + riff_len];

    var arena_state = std.heap.ArenaAllocator.init(gpa);
    defer arena_state.deinit();
    const arena = arena_state.allocator();

    var canvas: ?[2]u32 = null;
    var alph: ?[]const u8 = null;
    var pos: usize = 0;
    while (body.len - pos >= 8) {
        const tag = body[pos..][0..4];
        const len: usize = std.mem.readInt(u32, body[pos + 4 ..][0..4], .little);
        pos += 8;
        if (len > body.len - pos) return error.CorruptData;
        const chunk = body[pos..][0..len];
        pos = @min(body.len, pos + len + (len & 1));

        if (std.mem.eql(u8, tag, "VP8X")) {
            if (len < 10) return error.CorruptData;
            if (chunk[0] & 0x02 != 0) return error.UnsupportedFormat;
            canvas = .{
                @as(u32, std.mem.readInt(u24, chunk[4..7], .little)) + 1,
                @as(u32, std.mem.readInt(u24, chunk[7..10], .little)) + 1,
            };
        } else if (std.mem.eql(u8, tag, "ALPH")) {
            alph = chunk;
        } else if (std.mem.eql(u8, tag, "VP8L")) {
            const dims = try losslessDims(chunk);
            try checkCanvas(canvas, dims);
            var br = LosslessBits{ .data = chunk, .pos = 5 };
            const argb = try decodeArgb(arena, &br, dims[0], dims[1]);
            const out = try gpa.alloc(u8, argb.len * 4);
            for (argb, 0..) |px, i| {
                out[i * 4 ..][0..4].* = .{ @truncate(px >> 16), @truncate(px >> 8), @truncate(px), @truncate(px >> 24) };
            }
            return .{ .width = dims[0], .height = dims[1], .channels = 4, .pixels = out };
        } else if (std.mem.eql(u8, tag, "VP8 ")) {
            const dims = try lossyDims(chunk);
            try checkCanvas(canvas, dims);
            const alpha: ?[]const u8 = if (alph) |a| try decodeAlpha(arena, a, dims[0], dims[1]) else null;
            const frame = try decodeLossy(arena, chunk, dims);
            const out = try gpa.alloc(u8, @as(usize, dims[0]) * dims[1] * 4);
            frame.toRgba(dims[0], dims[1], alpha, out);
            return .{ .width = dims[0], .height = dims[1], .channels = 4, .pixels = out };
        }
    }
    return error.CorruptData;
}

fn checkDims(w: u32, h: u32) Error![2]u32 {
    if (w == 0 or h == 0 or w > image.MAX_DIM or h > image.MAX_DIM) return error.DimensionsOutOfRange;
    return .{ w, h };
}

fn checkCanvas(canvas: ?[2]u32, dims: [2]u32) Error!void {
    const c = canvas orelse return;
    if (c[0] != dims[0] or c[1] != dims[1]) return error.CorruptData;
}

// VP8L and ALPH

const LosslessBits = struct {
    data: []const u8,
    pos: usize = 0,
    acc: u64 = 0,
    have: u32 = 0,
    /// Zero bits supplied past the end; `check` rejects the stream once any are used.
    padding: u32 = 0,

    fn fill(self: *LosslessBits) void {
        while (self.have <= 56) {
            if (self.pos < self.data.len) {
                self.acc |= @as(u64, self.data[self.pos]) << @intCast(self.have);
                self.pos += 1;
            } else {
                self.padding +|= 8;
            }
            self.have += 8;
        }
    }

    fn drop(self: *LosslessBits, n: u32) void {
        self.acc >>= @intCast(n);
        self.have -= n;
    }

    fn read(self: *LosslessBits, n: u5) u32 {
        if (self.have < n) self.fill();
        const v: u32 = @truncate(self.acc & ((@as(u64, 1) << n) - 1));
        self.drop(n);
        return v;
    }

    fn check(self: *const LosslessBits) Error!void {
        if (self.padding > self.have) return error.CorruptData;
    }
};

const max_code_len = 15;
const lut_bits = 8;

/// A canonical prefix code; symbols and lookup entries live in the shared `CodeStore`.
const PrefixCode = struct {
    /// Set when the code has one symbol, which then takes no bits.
    single: ?u16 = null,
    lut_at: u32 = 0,
    sorted_at: u32 = 0,
    count: [max_code_len + 1]u16 = @splat(0),

    fn next(self: *const PrefixCode, store: []const u16, br: *LosslessBits) Error!u32 {
        if (self.single) |s| return s;
        if (br.have < max_code_len) br.fill();
        const entry = store[self.lut_at + @as(usize, @intCast(br.acc & ((1 << lut_bits) - 1)))];
        if (entry != 0) {
            br.drop(entry & 15);
            return entry >> 4;
        }
        var code: u32 = 0;
        var first: u32 = 0;
        var index: u32 = 0;
        for (1..max_code_len + 1) |len| {
            code |= @intCast((br.acc >> @intCast(len - 1)) & 1);
            const n = self.count[len];
            if (code < first + n) {
                br.drop(@intCast(len));
                return store[self.sorted_at + index + (code - first)];
            }
            index += n;
            first = (first + n) << 1;
            code <<= 1;
        }
        return error.CorruptData;
    }
};

const CodeStore = std.ArrayList(u16);

fn buildCode(arena: Allocator, store: *CodeStore, lengths: []const u8) Error!PrefixCode {
    var code = PrefixCode{};
    var used: usize = 0;
    var last: usize = 0;
    for (lengths, 0..) |len, sym| {
        if (len == 0) continue;
        code.count[len] += 1;
        used += 1;
        last = sym;
    }
    if (used == 0) return error.CorruptData;
    if (used == 1) {
        code.single = @intCast(last);
        return code;
    }
    var offsets: [max_code_len + 2]u32 = @splat(0);
    var next_code: [max_code_len + 2]u32 = @splat(0);
    var room: i32 = 1;
    for (1..max_code_len + 1) |len| {
        const n = code.count[len];
        room = (room << 1) - n;
        if (room < 0) return error.CorruptData;
        offsets[len + 1] = offsets[len] + n;
        next_code[len + 1] = (next_code[len] + n) << 1;
    }
    if (room != 0) return error.CorruptData;

    code.sorted_at = @intCast(store.items.len);
    const sorted = try store.addManyAsSlice(arena, used);
    for (lengths, 0..) |len, sym| {
        if (len == 0) continue;
        sorted[offsets[len]] = @intCast(sym);
        offsets[len] += 1;
    }
    code.lut_at = @intCast(store.items.len);
    const lut = try store.addManyAsSlice(arena, 1 << lut_bits);
    @memset(lut, 0);
    for (lengths, 0..) |len, sym| {
        if (len == 0) continue;
        const c = next_code[len];
        next_code[len] += 1;
        if (len > lut_bits) continue;
        var i: usize = @bitReverse(@as(u32, c)) >> @intCast(32 - @as(u32, len));
        while (i < lut.len) : (i += @as(usize, 1) << @intCast(len)) lut[i] = @intCast(sym << 4 | len);
    }
    return code;
}

const literal_codes = 256;
const length_codes = 24;
const distance_codes = 40;
const max_cache_bits = 11;

fn readCode(arena: Allocator, store: *CodeStore, br: *LosslessBits, alphabet: usize) Error!PrefixCode {
    var lengths_buf: [literal_codes + length_codes + (1 << max_cache_bits)]u8 = @splat(0);
    const lengths = lengths_buf[0..alphabet];
    if (br.read(1) == 1) {
        const two = br.read(1) == 1;
        const wide = br.read(1) == 1;
        const first = br.read(if (wide) 8 else 1);
        if (first >= alphabet) return error.CorruptData;
        lengths[first] = 1;
        if (two) {
            const second = br.read(8);
            if (second >= alphabet) return error.CorruptData;
            lengths[second] = 1;
        }
        return buildCode(arena, store, lengths);
    }

    const order = [19]u8{ 17, 18, 0, 1, 2, 3, 4, 5, 16, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15 };
    var meta_lengths: [19]u8 = @splat(0);
    for (order[0 .. br.read(4) + 4]) |i| meta_lengths[i] = @intCast(br.read(3));
    const mark = store.items.len;
    const meta = try buildCode(arena, store, &meta_lengths);
    var tokens: usize = alphabet;
    if (br.read(1) == 1) {
        const nbits: u5 = @intCast(2 + 2 * br.read(3));
        tokens = 2 + br.read(nbits);
        if (tokens > alphabet) return error.CorruptData;
    }
    var prev: u8 = 8;
    var sym: usize = 0;
    while (sym < alphabet and tokens > 0) : (tokens -= 1) {
        const t = try meta.next(store.items, br);
        if (t < 16) {
            lengths[sym] = @intCast(t);
            if (t != 0) prev = @intCast(t);
            sym += 1;
            continue;
        }
        const repeat: usize = switch (t) {
            16 => 3 + br.read(2),
            17 => 3 + br.read(3),
            else => 11 + br.read(7),
        };
        if (repeat > alphabet - sym) return error.CorruptData;
        @memset(lengths[sym..][0..repeat], if (t == 16) prev else 0);
        sym += repeat;
    }
    try br.check();
    store.shrinkRetainingCapacity(mark);
    return buildCode(arena, store, lengths);
}

const Group = struct { green: PrefixCode, red: PrefixCode, blue: PrefixCode, alpha: PrefixCode, dist: PrefixCode };

fn tiles(size: u32, bits: u5) u32 {
    return (size + (@as(u32, 1) << bits) - 1) >> bits;
}

/// LZ77 lengths and distances share one encoding: a prefix symbol plus raw extra bits.
fn readExtended(br: *LosslessBits, sym: u32) u32 {
    if (sym < 4) return sym + 1;
    const extra: u5 = @intCast((sym - 2) >> 1);
    return ((2 + (sym & 1)) << extra) + br.read(extra) + 1;
}

/// `top` marks the main image, the only one that may split into prefix-code groups.
fn decodePixels(arena: Allocator, br: *LosslessBits, w: u32, h: u32, top: bool) Error![]u32 {
    var cache_bits: u5 = 0;
    if (br.read(1) == 1) {
        cache_bits = @intCast(br.read(4));
        if (cache_bits < 1 or cache_bits > max_cache_bits) return error.CorruptData;
    }
    var group_bits: u5 = 0;
    var group_map: []const u32 = &.{};
    var group_count: usize = 1;
    if (top and br.read(1) == 1) {
        group_bits = @intCast(br.read(3) + 2);
        const map = try decodePixels(arena, br, tiles(w, group_bits), tiles(h, group_bits), false);
        for (map) |*px| {
            px.* = (px.* >> 8) & 0xffff;
            group_count = @max(group_count, px.* + 1);
        }
        group_map = map;
    }
    const cache_size: usize = if (cache_bits == 0) 0 else @as(usize, 1) << cache_bits;
    var store: CodeStore = .empty;
    var groups: std.ArrayList(Group) = .empty;
    for (0..group_count) |_| {
        try groups.append(arena, .{
            .green = try readCode(arena, &store, br, literal_codes + length_codes + cache_size),
            .red = try readCode(arena, &store, br, 256),
            .blue = try readCode(arena, &store, br, 256),
            .alpha = try readCode(arena, &store, br, 256),
            .dist = try readCode(arena, &store, br, distance_codes),
        });
        try br.check();
    }

    const out = try arena.alloc(u32, @as(usize, w) * h);
    const cache = try arena.alloc(u32, cache_size);
    @memset(cache, 0);
    const codes = store.items;
    const group_stride = tiles(w, group_bits);
    var at: usize = 0;
    while (at < out.len) {
        const x = at % w;
        const y = at / w;
        const group = &groups.items[if (group_map.len == 0) 0 else group_map[(y >> group_bits) * group_stride + (x >> group_bits)]];
        // The group can only change at a tile edge or after a copy.
        const run_end = @min(at - x + w, if (group_map.len == 0) std.math.maxInt(usize) else at - x + (((x >> group_bits) + 1) << group_bits));
        while (at < run_end) {
            const green = try group.green.next(codes, br);
            if (green >= literal_codes and green < literal_codes + length_codes) {
                const len = readExtended(br, green - literal_codes);
                const dist_code = readExtended(br, try group.dist.next(codes, br));
                const dist = planeDistance(dist_code, w);
                if (dist > at or len > out.len - at) return error.CorruptData;
                for (at..at + len) |i| {
                    out[i] = out[i - dist];
                    if (cache_bits != 0) cache[cacheSlot(out[i], cache_bits)] = out[i];
                }
                at += len;
                break;
            }
            const px = if (green < literal_codes) blk: {
                const red = try group.red.next(codes, br);
                const blue = try group.blue.next(codes, br);
                const alpha = try group.alpha.next(codes, br);
                break :blk alpha << 24 | red << 16 | green << 8 | blue;
            } else cache[green - literal_codes - length_codes];
            out[at] = px;
            if (cache_bits != 0) cache[cacheSlot(px, cache_bits)] = px;
            at += 1;
        }
        try br.check();
    }
    return out;
}

fn cacheSlot(px: u32, bits: u5) usize {
    return (px *% 0x1e35a7bd) >> @intCast(32 - @as(u32, bits));
}

fn planeDistance(code: u32, w: u32) usize {
    if (code > tables.code_to_plane.len) return code - tables.code_to_plane.len;
    const p: i64 = tables.code_to_plane[code - 1];
    return @intCast(@max(1, (p >> 4) * w + 8 - (p & 15)));
}

const Transform = struct {
    kind: enum { predictor, cross_color, subtract_green, palette },
    bits: u5 = 0,
    /// Image width once this transform is undone.
    width: u32,
    data: []const u32 = &.{},
};

fn decodeArgb(arena: Allocator, br: *LosslessBits, w: u32, h: u32) Error![]u32 {
    var list: [4]Transform = undefined;
    var n: usize = 0;
    var seen: u4 = 0;
    var coded_w = w;
    while (br.read(1) == 1) {
        const id: u2 = @intCast(br.read(2));
        if (seen & (@as(u4, 1) << id) != 0) return error.CorruptData;
        seen |= @as(u4, 1) << id;
        var t = Transform{ .kind = @fromBackingInt(@intCast(id)), .width = coded_w };
        switch (t.kind) {
            .predictor, .cross_color => {
                t.bits = @intCast(br.read(3) + 2);
                t.data = try decodePixels(arena, br, tiles(coded_w, t.bits), tiles(h, t.bits), false);
            },
            .subtract_green => {},
            .palette => {
                const colors = br.read(8) + 1;
                t.bits = if (colors > 16) 0 else if (colors > 4) 1 else if (colors > 2) 2 else 3;
                const palette = try decodePixels(arena, br, colors, 1, false);
                for (1..palette.len) |i| palette[i] = addPixels(palette[i], palette[i - 1]);
                t.data = palette;
                coded_w = tiles(coded_w, t.bits);
            },
        }
        list[n] = t;
        n += 1;
    }
    var px = try decodePixels(arena, br, coded_w, h, true);
    while (n > 0) {
        n -= 1;
        switch (list[n].kind) {
            .predictor => undoPredictor(px, list[n]),
            .cross_color => undoCrossColor(px, list[n]),
            .subtract_green => for (px) |*p| {
                const g = (p.* >> 8) & 0xff;
                p.* = addPixels(p.*, g << 16 | g);
            },
            .palette => px = try undoPalette(arena, px, list[n], h),
        }
    }
    return px;
}

fn addPixels(a: u32, b: u32) u32 {
    const hi = (a & 0xff00ff00) +% (b & 0xff00ff00);
    const lo = (a & 0x00ff00ff) +% (b & 0x00ff00ff);
    return (hi & 0xff00ff00) | (lo & 0x00ff00ff);
}

fn average(a: u32, b: u32) u32 {
    return (((a ^ b) & 0xfefefefe) >> 1) +% (a & b);
}

fn channel(px: u32, comptime shift: u5) i32 {
    return @intCast((px >> shift) & 0xff);
}

fn clip8(v: i32) u8 {
    return @intCast(std.math.clamp(v, 0, 255));
}

fn select(left: u32, above: u32, corner: u32) u32 {
    var to_left: u32 = 0;
    var to_above: u32 = 0;
    inline for (.{ 0, 8, 16, 24 }) |s| {
        to_left += @abs(channel(above, s) - channel(corner, s));
        to_above += @abs(channel(left, s) - channel(corner, s));
    }
    return if (to_left < to_above) left else above;
}

fn gradientFull(a: u32, b: u32, c: u32) u32 {
    var out: u32 = 0;
    inline for (.{ 0, 8, 16, 24 }) |s| {
        out |= @as(u32, clip8(channel(a, s) + channel(b, s) - channel(c, s))) << s;
    }
    return out;
}

fn gradientHalf(a: u32, b: u32) u32 {
    var out: u32 = 0;
    inline for (.{ 0, 8, 16, 24 }) |s| {
        out |= @as(u32, clip8(channel(a, s) + @divTrunc(channel(a, s) - channel(b, s), 2))) << s;
    }
    return out;
}

fn undoPredictor(px: []u32, t: Transform) void {
    const w: usize = t.width;
    px[0] = addPixels(px[0], 0xff000000);
    for (1..w) |x| px[x] = addPixels(px[x], px[x - 1]);
    const stride = tiles(t.width, t.bits);
    var row: usize = w;
    while (row < px.len) : (row += w) {
        px[row] = addPixels(px[row], px[row - w]);
        const modes = t.data[((row / w) >> t.bits) * stride ..];
        for (1..w) |x| {
            const i = row + x;
            const left = px[i - 1];
            const above = px[i - w];
            const corner = px[i - w - 1];
            // In the last column this is the current row's first pixel, as the format defines.
            const right = px[i - w + 1];
            const pred = switch ((modes[x >> t.bits] >> 8) & 15) {
                1 => left,
                2 => above,
                3 => right,
                4 => corner,
                5 => average(average(left, right), above),
                6 => average(left, corner),
                7 => average(left, above),
                8 => average(corner, above),
                9 => average(above, right),
                10 => average(average(left, corner), average(above, right)),
                11 => select(left, above, corner),
                12 => gradientFull(left, above, corner),
                13 => gradientHalf(average(left, above), corner),
                else => 0xff000000,
            };
            px[i] = addPixels(px[i], pred);
        }
    }
}

fn colorDelta(factor: u32, c: u32) u32 {
    const f: i32 = @as(i8, @bitCast(@as(u8, @truncate(factor))));
    const v: i32 = @as(i8, @bitCast(@as(u8, @truncate(c))));
    return @bitCast((f * v) >> 5);
}

fn undoCrossColor(px: []u32, t: Transform) void {
    const stride = tiles(t.width, t.bits);
    for (px, 0..) |*p, i| {
        const x = i % t.width;
        const y = i / t.width;
        const m = t.data[(y >> t.bits) * stride + (x >> t.bits)];
        const green = p.* >> 8;
        const red = ((p.* >> 16) +% colorDelta(m, green)) & 0xff;
        const blue = (p.* +% colorDelta(m >> 8, green) +% colorDelta(m >> 16, red)) & 0xff;
        p.* = (p.* & 0xff00ff00) | red << 16 | blue;
    }
}

fn undoPalette(arena: Allocator, px: []const u32, t: Transform, h: u32) Error![]u32 {
    const out = try arena.alloc(u32, @as(usize, t.width) * h);
    const stride = tiles(t.width, t.bits);
    const depth = @as(u5, 8) >> @intCast(t.bits);
    const mask = (@as(u32, 1) << depth) - 1;
    const in_byte = (@as(usize, 1) << t.bits) - 1;
    for (0..h) |y| {
        for (0..t.width) |x| {
            const packed_px = px[y * stride + (x >> t.bits)] >> 8;
            const index = (packed_px >> @intCast((x & in_byte) * depth)) & mask;
            out[y * t.width + x] = if (index < t.data.len) t.data[index] else 0;
        }
    }
    return out;
}

fn losslessDims(chunk: []const u8) Error![2]u32 {
    if (chunk.len < 5 or chunk[0] != 0x2f) return error.CorruptData;
    const v = std.mem.readInt(u32, chunk[1..5], .little);
    if (v >> 29 != 0) return error.UnsupportedFormat;
    return checkDims((v & 0x3fff) + 1, ((v >> 14) & 0x3fff) + 1);
}

fn decodeAlpha(arena: Allocator, chunk: []const u8, w: u32, h: u32) Error![]u8 {
    if (chunk.len < 1) return error.CorruptData;
    const out = try arena.alloc(u8, @as(usize, w) * h);
    switch (chunk[0] & 3) {
        0 => {
            if (chunk.len - 1 < out.len) return error.CorruptData;
            @memcpy(out, chunk[1..][0..out.len]);
        },
        1 => {
            var br = LosslessBits{ .data = chunk, .pos = 1 };
            const argb = try decodeArgb(arena, &br, w, h);
            for (out, argb) |*a, px| a.* = @truncate(px >> 8);
        },
        else => return error.UnsupportedFormat,
    }
    const filter = (chunk[0] >> 2) & 3;
    if (filter == 0) return out;
    for (1..w) |x| out[x] +%= out[x - 1];
    var row: usize = w;
    while (row < out.len) : (row += w) {
        out[row] +%= out[row - w];
        for (row + 1..row + w) |i| {
            out[i] +%= switch (filter) {
                1 => out[i - 1],
                2 => out[i - w],
                else => clip8(@as(i32, out[i - 1]) + out[i - w] - out[i - w - 1]),
            };
        }
    }
    return out;
}

// VP8 key frames

const BoolBits = struct {
    data: []const u8,
    pos: usize = 0,
    value: u64 = 0,
    range: u32 = 254,
    bits: i32 = -8,
    overrun: u32 = 0,

    /// Encoders may drop trailing zero bytes, so a few missing ones are not an error.
    const max_overrun = 2;

    fn bit(self: *BoolBits, prob: u32) u1 {
        while (self.bits < 0) {
            const byte: u64 = if (self.pos < self.data.len) self.data[self.pos] else blk: {
                self.overrun +|= 1;
                break :blk 0;
            };
            self.pos += 1;
            self.value = self.value << 8 | byte;
            self.bits += 8;
        }
        const at: u6 = @intCast(self.bits);
        const split = (self.range * prob) >> 8;
        var full: u32 = undefined;
        const one = (self.value >> at) > split;
        if (one) {
            self.value -= @as(u64, split + 1) << at;
            full = self.range - split;
        } else {
            full = split + 1;
        }
        const shift: u5 = @intCast(@clz(@as(u8, @intCast(full))));
        self.range = (full << shift) - 1;
        self.bits -= shift;
        return @intFromBool(one);
    }

    fn flag(self: *BoolBits) bool {
        return self.bit(128) == 1;
    }

    fn literal(self: *BoolBits, n: usize) u32 {
        var v: u32 = 0;
        for (0..n) |_| v = v << 1 | self.bit(128);
        return v;
    }

    fn signed(self: *BoolBits, n: usize) i32 {
        const v: i32 = @intCast(self.literal(n));
        return if (self.flag()) -v else v;
    }

    fn optional(self: *BoolBits, n: usize) i32 {
        return if (self.flag()) self.signed(n) else 0;
    }

    fn check(self: *const BoolBits) Error!void {
        if (self.overrun > max_overrun) return error.CorruptData;
    }
};

fn lossyDims(chunk: []const u8) Error![2]u32 {
    if (chunk.len < 10 or !std.mem.eql(u8, chunk[3..6], "\x9d\x01\x2a")) return error.CorruptData;
    if (chunk[0] & 1 != 0 or (chunk[0] >> 1) & 7 > 3) return error.UnsupportedFormat;
    return checkDims(std.mem.readInt(u16, chunk[6..8], .little) & 0x3fff, std.mem.readInt(u16, chunk[8..10], .little) & 0x3fff);
}

/// Indexes `bmode_probs`; whole-block modes use the first four.
const Mode = enum(u8) { dc, tm, ve, he, rd, vr, ld, vl, hd, hu };

const Quant = struct { y1: [2]i32, y2: [2]i32, uv: [2]i32 };

/// `limit` 0 leaves the block unfiltered.
const Filter = struct { limit: i32 = 0, inner_limit: i32 = 0, hev: i32 = 0, inner: bool = false };

const Frame = struct {
    y: []u8,
    u: []u8,
    v: []u8,
    y_stride: usize,

    fn toRgba(self: *const Frame, w: usize, h: usize, alpha: ?[]const u8, out: []u8) void {
        const stride = self.y_stride / 2;
        const cw = (w + 1) / 2;
        const ch = (h + 1) / 2;
        for (0..h) |y| {
            const near = (y / 2) * stride;
            const far = neighbour(y, ch) * stride;
            for (0..w) |x| {
                const cx = x / 2;
                const luma: i32 = self.y[y * self.y_stride + x];
                const side: ?usize = if (x == 0 or (x & 1 == 1 and cx + 1 == cw)) null else neighbour(x, cw);
                const u = upsample(self.u, near, far, cx, side);
                const v = upsample(self.v, near, far, cx, side);
                const i = y * w + x;
                const base = (luma * 19077) >> 8;
                out[i * 4 ..][0..4].* = .{
                    clip8((base + ((v * 26149) >> 8) - 14234) >> 6),
                    clip8((base - ((u * 6419) >> 8) - ((v * 13320) >> 8) + 8708) >> 6),
                    clip8((base + ((u * 33050) >> 8) - 17685) >> 6),
                    if (alpha) |a| a[i] else 255,
                };
            }
        }
    }

    /// The second closest chroma sample, or the closest one at the image edge.
    fn neighbour(at: usize, count: usize) usize {
        const c = at / 2;
        if (at & 1 == 1) return @min(c + 1, count - 1);
        return if (c == 0) 0 else c - 1;
    }

    fn upsample(plane: []const u8, near: usize, far: usize, x: usize, side: ?usize) i32 {
        const n: i32 = plane[near + x];
        const v: i32 = plane[far + x];
        const sx = side orelse return (3 * n + v + 2) >> 2;
        const s: i32 = plane[near + sx];
        const d: i32 = plane[far + sx];
        return (((n + 3 * s + 3 * v + d + 8) >> 3) + n) >> 1;
    }
};

const Block = struct {
    /// Row and column 0 hold the neighbours; columns 17..20 of the luma rows hold the samples above right.
    y: [17][21]u8,
    c: [2][9][9]u8,
};

const Lossy = struct {
    head: BoolBits,
    probs: [tables.coeff_probs.len]u8 = tables.coeff_probs,
    quant: [4]Quant = undefined,
    filters: [4][2]Filter = @splat(@splat(.{})),
    segment_probs: ?[3]u32 = null,
    skip_prob: ?u32 = null,
    /// Coefficient flags of the blocks above and left: 4 luma, 2 u, 2 v, 1 luma DC.
    nz_top: [][9]u1,
    nz_left: [9]u1 = @splat(0),
    modes_top: [][4]Mode,
    modes_left: [4]Mode = @splat(.dc),

    fn coeffs(self: *const Lossy, br: *BoolBits, kind: usize, ctx: usize, dq: [2]i32, first: usize, out: *[16]i32) usize {
        const zigzag = [16]u8{ 0, 1, 4, 8, 5, 2, 3, 6, 9, 12, 13, 10, 7, 11, 14, 15 };
        var n = first;
        var p = self.tokenProbs(kind, n, ctx);
        while (n < 16) {
            if (br.bit(p[0]) == 0) return n;
            while (br.bit(p[1]) == 0) {
                n += 1;
                if (n == 16) return 16;
                p = self.tokenProbs(kind, n, 0);
            }
            var v: i32 = 1;
            var next_ctx: usize = 1;
            if (br.bit(p[2]) == 1) {
                v = largeValue(br, p);
                next_ctx = 2;
            }
            if (br.flag()) v = -v;
            out[zigzag[n]] = @as(i16, @truncate(v * dq[@intFromBool(n > 0)]));
            n += 1;
            if (n < 16) p = self.tokenProbs(kind, n, next_ctx);
        }
        return 16;
    }

    fn tokenProbs(self: *const Lossy, kind: usize, n: usize, ctx: usize) *const [11]u8 {
        const bands = [16]u8{ 0, 1, 2, 3, 6, 4, 5, 6, 6, 6, 6, 6, 6, 6, 6, 7 };
        return self.probs[((kind * 8 + bands[n]) * 3 + ctx) * 11 ..][0..11];
    }

    fn largeValue(br: *BoolBits, p: *const [11]u8) i32 {
        if (br.bit(p[3]) == 0) {
            if (br.bit(p[4]) == 0) return 2;
            return 3 + @as(i32, br.bit(p[5]));
        }
        if (br.bit(p[6]) == 0) {
            if (br.bit(p[7]) == 0) return 5 + @as(i32, br.bit(159));
            const hi: i32 = br.bit(165);
            return 7 + 2 * hi + br.bit(145);
        }
        const extra = [4][]const u8{
            &.{ 173, 148, 140 },
            &.{ 176, 155, 140, 135 },
            &.{ 180, 157, 141, 134, 130 },
            &.{ 254, 254, 243, 230, 196, 177, 153, 140, 133, 130, 129 },
        };
        const hi: usize = br.bit(p[8]);
        const cat = 2 * hi + br.bit(p[9 + hi]);
        var v: i32 = 0;
        for (extra[cat]) |prob| v = v << 1 | br.bit(prob);
        return v + 3 + (@as(i32, 8) << @intCast(cat));
    }

    fn header(self: *Lossy) usize {
        const br = &self.head;
        _ = br.literal(2);
        var seg_quant: [4]i32 = @splat(0);
        var seg_level: [4]i32 = @splat(0);
        var absolute = false;
        if (br.flag()) {
            const update_map = br.flag();
            if (br.flag()) {
                absolute = br.flag();
                for (&seg_quant) |*q| q.* = br.optional(7);
                for (&seg_level) |*l| l.* = br.optional(6);
            }
            if (update_map) {
                var probs: [3]u32 = undefined;
                for (&probs) |*p| p.* = if (br.flag()) br.literal(8) else 255;
                self.segment_probs = probs;
            }
        }
        const simple = br.flag();
        const level: i32 = @intCast(br.literal(6));
        const sharpness: i32 = @intCast(br.literal(3));
        var ref_delta: [4]i32 = @splat(0);
        var mode_delta: [4]i32 = @splat(0);
        if (br.flag() and br.flag()) {
            for (&ref_delta) |*d| d.* = br.optional(6);
            for (&mode_delta) |*d| d.* = br.optional(6);
        }
        const partitions = @as(usize, 1) << @intCast(br.literal(2));

        const base_q: i32 = @intCast(br.literal(7));
        var deltas: [5]i32 = undefined;
        for (&deltas) |*d| d.* = br.optional(4);
        for (&self.quant, &self.filters, seg_quant, seg_level) |*quant, *filters, sq, sl| {
            const q = if (absolute) sq else base_q + sq;
            quant.* = .{
                .y1 = .{ dcQuant(q + deltas[0], 127), acQuant(q) },
                .y2 = .{ dcQuant(q + deltas[1], 127) * 2, @max(8, (acQuant(q + deltas[2]) * 101581) >> 16) },
                .uv = .{ dcQuant(q + deltas[3], 117), acQuant(q + deltas[4]) },
            };
            if (level == 0) continue;
            for (filters, 0..) |*f, sub_blocks| {
                var l = (if (absolute) sl else level + sl) + ref_delta[0];
                if (sub_blocks == 1) l += mode_delta[0];
                l = std.math.clamp(l, 0, 63);
                if (l == 0) continue;
                var inner = l;
                if (sharpness > 0) {
                    inner >>= if (sharpness > 4) 2 else 1;
                    inner = @min(inner, 9 - sharpness);
                }
                inner = @max(inner, 1);
                f.* = .{
                    .limit = 2 * l + inner,
                    // The simple filter has no interior limit, so 0 tells the two apart.
                    .inner_limit = if (simple) 0 else inner,
                    .hev = if (l >= 40) 2 else if (l >= 15) 1 else 0,
                    .inner = sub_blocks == 1,
                };
            }
        }
        _ = br.flag();
        for (&self.probs, tables.coeff_update_probs) |*p, update| {
            if (br.bit(update) == 1) p.* = @intCast(br.literal(8));
        }
        if (br.flag()) self.skip_prob = br.literal(8);
        return partitions;
    }

    fn dcQuant(q: i32, max: i32) i32 {
        return tables.dc_quant[@intCast(std.math.clamp(q, 0, max))];
    }

    fn acQuant(q: i32) i32 {
        return tables.ac_quant[@intCast(std.math.clamp(q, 0, 127))];
    }

    fn subMode(br: *BoolBits, above: Mode, left: Mode) Mode {
        const p = tables.bmode_probs[(@as(usize, @backingInt(above)) * 10 + @backingInt(left)) * 9 ..][0..9];
        if (br.bit(p[0]) == 0) return .dc;
        if (br.bit(p[1]) == 0) return .tm;
        if (br.bit(p[2]) == 0) return .ve;
        if (br.bit(p[3]) == 0) {
            if (br.bit(p[4]) == 0) return .he;
            return if (br.bit(p[5]) == 0) .rd else .vr;
        }
        if (br.bit(p[6]) == 0) return .ld;
        if (br.bit(p[7]) == 0) return .vl;
        return if (br.bit(p[8]) == 0) .hd else .hu;
    }

    /// Decodes one macroblock into `frame` and returns the loop filter it needs.
    fn macroblock(self: *Lossy, tokens: *BoolBits, frame: *Frame, mx: usize, my: usize) Filter {
        const br = &self.head;
        var segment: usize = 0;
        if (self.segment_probs) |p| {
            segment = if (br.bit(p[0]) == 0) br.bit(p[1]) else 2 + @as(usize, br.bit(p[2]));
        }
        const skip = if (self.skip_prob) |p| br.bit(p) == 1 else false;
        const above = &self.modes_top[mx];
        const split = br.bit(145) == 0;
        var modes: [16]Mode = undefined;
        if (split) {
            for (0..4) |y| {
                for (0..4) |x| {
                    const m = subMode(br, above[x], self.modes_left[y]);
                    above[x] = m;
                    self.modes_left[y] = m;
                    modes[y * 4 + x] = m;
                }
            }
        } else {
            const m: Mode = if (br.bit(156) == 1)
                (if (br.flag()) .tm else .he)
            else if (br.bit(163) == 1) .ve else .dc;
            above.* = @splat(m);
            self.modes_left = @splat(m);
            modes[0] = m;
        }
        const chroma_mode: Mode = if (br.bit(142) == 0) .dc else if (br.bit(114) == 0) .ve else if (br.bit(183) == 1) .tm else .he;

        const top = &self.nz_top[mx];
        const left = &self.nz_left;
        const quant = &self.quant[segment];
        var residual: [24][16]i32 = @splat(@splat(0));
        var any = false;
        if (skip) {
            const keep_top = top[8];
            const keep_left = left[8];
            top.* = @splat(0);
            left.* = @splat(0);
            // A split block has no luma DC block, so it leaves that context alone.
            if (split) {
                top[8] = keep_top;
                left[8] = keep_left;
            }
        } else {
            var kind: usize = 3;
            if (!split) {
                kind = 0;
                var dc: [16]i32 = @splat(0);
                const n = self.coeffs(tokens, 1, @as(usize, top[8]) + left[8], quant.y2, 0, &dc);
                top[8] = @intFromBool(n > 0);
                left[8] = top[8];
                inverseWalsh(&dc, residual[0..16]);
            }
            const first: usize = @intFromBool(!split);
            for (0..24) |b| {
                const luma = b < 16;
                const tx = if (luma) b & 3 else 4 + ((b - 16) >> 2) * 2 + (b & 1);
                const ly = if (luma) b >> 2 else 4 + ((b - 16) >> 2) * 2 + ((b >> 1) & 1);
                const ctx = @as(usize, top[tx]) + left[ly];
                const start = if (luma) first else 0;
                const n = self.coeffs(tokens, if (luma) kind else 2, ctx, if (luma) quant.y1 else quant.uv, start, &residual[b]);
                top[tx] = @intFromBool(n > start);
                left[ly] = top[tx];
                any = any or n > 1 or residual[b][0] != 0;
            }
        }
        var block = loadNeighbours(frame, mx, my, self.nz_top.len);
        if (split) {
            for (modes, 0..) |m, b| {
                predictSub(&block.y, b >> 2, b & 3, m);
                addResidual(21, &block.y, (b >> 2) * 4 + 1, (b & 3) * 4 + 1, &residual[b]);
            }
        } else {
            predictWhole(21, 16, &block.y, modes[0], mx > 0, my > 0);
            for (0..16) |b| addResidual(21, &block.y, (b >> 2) * 4 + 1, (b & 3) * 4 + 1, &residual[b]);
        }
        for (&block.c, 0..) |*c, plane| {
            predictWhole(9, 8, c, chroma_mode, mx > 0, my > 0);
            for (0..4) |b| addResidual(9, c, (b >> 1) * 4 + 1, (b & 1) * 4 + 1, &residual[16 + plane * 4 + b]);
        }
        const stride = frame.y_stride;
        for (0..16) |y| @memcpy(frame.y[(my * 16 + y) * stride + mx * 16 ..][0..16], block.y[y + 1][1..17]);
        for ([2][]u8{ frame.u, frame.v }, &block.c) |plane, *c| {
            for (0..8) |y| @memcpy(plane[(my * 8 + y) * (stride / 2) + mx * 8 ..][0..8], c[y + 1][1..9]);
        }
        var filter = self.filters[segment][@intFromBool(split)];
        filter.inner = filter.inner or any;
        return filter;
    }
};

/// Samples outside the frame read as 127 above and 129 to the left.
fn loadNeighbours(frame: *const Frame, mx: usize, my: usize, mbw: usize) Block {
    var b: Block = undefined;
    loadEdges(21, 16, &b.y, frame.y, frame.y_stride, mx, my);
    loadEdges(9, 8, &b.c[0], frame.u, frame.y_stride / 2, mx, my);
    loadEdges(9, 8, &b.c[1], frame.v, frame.y_stride / 2, mx, my);
    var right: [4]u8 = @splat(127);
    if (my > 0) {
        const row = frame.y[(my * 16 - 1) * frame.y_stride ..];
        right = if (mx + 1 < mbw) row[mx * 16 + 16 ..][0..4].* else @splat(row[mx * 16 + 15]);
    }
    // Every row of sub-blocks predicts from the macroblock above right, not from the block beside it.
    for ([4]usize{ 0, 4, 8, 12 }) |y| b.y[y][17..21].* = right;
    return b;
}

fn loadEdges(comptime cols: usize, comptime n: usize, b: *[n + 1][cols]u8, plane: []const u8, stride: usize, mx: usize, my: usize) void {
    const at = my * n * stride + mx * n;
    if (my > 0) @memcpy(b[0][1 .. n + 1], plane[at - stride ..][0..n]) else @memset(b[0][1 .. n + 1], 127);
    for (1..n + 1) |y| b[y][0] = if (mx > 0) plane[at + (y - 1) * stride - 1] else 129;
    b[0][0] = if (my == 0) 127 else if (mx == 0) 129 else plane[at - stride - 1];
}

fn predictWhole(comptime cols: usize, comptime n: usize, b: *[n + 1][cols]u8, mode: Mode, has_left: bool, has_top: bool) void {
    var fill: u8 = 128;
    if (mode == .dc and (has_left or has_top)) {
        var sum: u32 = 0;
        for (1..n + 1) |i| {
            if (has_top) sum += b[0][i];
            if (has_left) sum += b[i][0];
        }
        const total: u32 = if (has_left and has_top) 2 * n else n;
        fill = @intCast((sum + total / 2) / total);
    }
    for (b[1..]) |*row| {
        for (row[1 .. n + 1], 1..) |*px, x| {
            px.* = switch (mode) {
                .tm => clip8(@as(i32, row[0]) + b[0][x] - b[0][0]),
                .ve => b[0][x],
                .he => row[0],
                else => fill,
            };
        }
    }
}

fn avg2(a: u32, b: u32) u8 {
    return @intCast((a + b + 1) >> 1);
}

fn avg3(a: u32, b: u32, c: u32) u8 {
    return @intCast((a + 2 * b + c + 2) >> 2);
}

fn predictSub(y: *[17][21]u8, by: usize, bx: usize, mode: Mode) void {
    const r0 = by * 4;
    const c0 = bx * 4;
    // Neighbours in one line, from the bottom left (0) over the corner (4) to the top right (12).
    var e: [13]u32 = undefined;
    for (0..4) |i| e[i] = y[r0 + 4 - i][c0];
    for (0..9) |i| e[4 + i] = y[r0][c0 + i];
    var fill: u32 = 4;
    for (0..4) |i| fill += e[i] + e[5 + i];
    for (0..4) |r| {
        for (0..4) |c| {
            const d = 4 + c - r;
            y[r0 + 1 + r][c0 + 1 + c] = switch (mode) {
                .dc => @intCast(fill >> 3),
                .tm => clip8(@as(i32, @intCast(e[3 - r] + e[5 + c])) - @as(i32, @intCast(e[4]))),
                .ve => avg3(e[4 + c], e[5 + c], e[6 + c]),
                .he => avg3(e[4 - r], e[3 - r], e[if (r == 3) 0 else 2 - r]),
                .rd => avg3(e[d - 1], e[d], e[d + 1]),
                .ld => avg3(e[5 + c + r], e[6 + c + r], e[@min(12, 7 + c + r)]),
                .vr => blk: {
                    const i = 2 * c + 1;
                    if (i < r) break :blk avg3(e[6 - r], e[5 - r], e[4 - r]);
                    const at = 4 + c - (r >> 1);
                    break :blk if (r & 1 == 0) avg2(e[at], e[at + 1]) else avg3(e[at - 1], e[at], e[at + 1]);
                },
                .hd => blk: {
                    if (c > 2 * r + 1) break :blk avg3(e[c + 2 - r], e[c + 3 - r], e[c + 4 - r]);
                    const at = 3 - r + (c >> 1);
                    break :blk if (c & 1 == 0) avg2(e[at], e[at + 1]) else avg3(e[at], e[at + 1], e[at + 2]);
                },
                .vl => blk: {
                    if (c == 3 and r >= 2) break :blk avg3(e[7 + r], e[8 + r], e[9 + r]);
                    const at = 5 + c + (r >> 1);
                    break :blk if (r & 1 == 0) avg2(e[at], e[at + 1]) else avg3(e[at], e[at + 1], e[at + 2]);
                },
                .hu => blk: {
                    const i = r + (c >> 1);
                    if (i >= 3) break :blk @intCast(e[0]);
                    if (c & 1 == 0) break :blk avg2(e[3 - i], e[2 - i]);
                    break :blk avg3(e[3 - i], e[2 - i], e[if (i == 2) 0 else 1 - i]);
                },
            };
        }
    }
}

fn inverseWalsh(in: *const [16]i32, out: *[16][16]i32) void {
    var tmp: [16]i32 = undefined;
    for (0..4) |i| {
        const a0 = in[i] + in[12 + i];
        const a1 = in[4 + i] + in[8 + i];
        const a2 = in[4 + i] - in[8 + i];
        const a3 = in[i] - in[12 + i];
        tmp[i] = a0 + a1;
        tmp[8 + i] = a0 - a1;
        tmp[4 + i] = a3 + a2;
        tmp[12 + i] = a3 - a2;
    }
    for (0..4) |i| {
        const row = tmp[i * 4 ..][0..4];
        const a0 = row[0] + 3 + row[3];
        const a1 = row[1] + row[2];
        const a2 = row[1] - row[2];
        const a3 = row[0] + 3 - row[3];
        for ([4]i32{ a0 + a1, a3 + a2, a0 - a1, a3 - a2 }, 0..) |v, x| {
            out[i * 4 + x][0] = @as(i16, @truncate(v >> 3));
        }
    }
}

fn mul1(a: i32) i32 {
    return @intCast(((@as(i64, a) * 20091) >> 16) + a);
}

fn mul2(a: i32) i32 {
    return @intCast((@as(i64, a) * 35468) >> 16);
}

fn addResidual(comptime cols: usize, b: anytype, r0: usize, c0: usize, in: *const [16]i32) void {
    if (std.mem.allEqual(i32, in, 0)) return;
    var tmp: [16]i32 = undefined;
    for (0..4) |i| {
        const s = in[i] + in[8 + i];
        const d = in[i] - in[8 + i];
        const c = mul2(in[4 + i]) - mul1(in[12 + i]);
        const e = mul1(in[4 + i]) + mul2(in[12 + i]);
        tmp[i * 4 ..][0..4].* = .{ s + e, d + c, d - c, s - e };
    }
    for (0..4) |i| {
        const s = tmp[i] + 4 + tmp[8 + i];
        const d = tmp[i] + 4 - tmp[8 + i];
        const c = mul2(tmp[4 + i]) - mul1(tmp[12 + i]);
        const e = mul1(tmp[4 + i]) + mul2(tmp[12 + i]);
        const row: *[cols]u8 = &b[r0 + i];
        for ([4]i32{ s + e, d + c, d - c, s - e }, 0..) |v, x| {
            row[c0 + x] = clip8(row[c0 + x] + (v >> 3));
        }
    }
}

fn decodeLossy(arena: Allocator, chunk: []const u8, dims: [2]u32) Error!Frame {
    const tag = std.mem.readInt(u24, chunk[0..3], .little);
    const head_len: usize = tag >> 5;
    const body = chunk[10..];
    if (head_len > body.len) return error.CorruptData;
    const mbw: usize = (dims[0] + 15) / 16;
    const mbh: usize = (dims[1] + 15) / 16;

    var dec = Lossy{
        .head = .{ .data = body[0..head_len] },
        .nz_top = try arena.alloc([9]u1, mbw),
        .modes_top = try arena.alloc([4]Mode, mbw),
    };
    @memset(dec.nz_top, @splat(0));
    @memset(dec.modes_top, @splat(.dc));
    const count = dec.header();
    try dec.head.check();

    var parts: [8]BoolBits = undefined;
    const sizes_len = 3 * (count - 1);
    if (sizes_len > body.len - head_len) return error.CorruptData;
    const sizes = body[head_len..][0..sizes_len];
    var rest = body[head_len + sizes_len ..];
    for (0..count) |i| {
        const len: usize = if (i + 1 < count) std.mem.readInt(u24, sizes[i * 3 ..][0..3], .little) else rest.len;
        if (len > rest.len) return error.CorruptData;
        parts[i] = .{ .data = rest[0..len] };
        rest = rest[len..];
    }

    const luma = mbw * mbh * 256;
    var frame = Frame{
        .y = try arena.alloc(u8, luma),
        .u = try arena.alloc(u8, luma / 4),
        .v = try arena.alloc(u8, luma / 4),
        .y_stride = mbw * 16,
    };
    const filters = try arena.alloc(Filter, mbw * mbh);
    for (0..mbh) |my| {
        dec.nz_left = @splat(0);
        dec.modes_left = @splat(.dc);
        const tokens = &parts[my & (count - 1)];
        for (0..mbw) |mx| filters[my * mbw + mx] = dec.macroblock(tokens, &frame, mx, my);
        try dec.head.check();
        try tokens.check();
    }
    // Prediction reads unfiltered samples, so filtering waits for the whole frame.
    for (filters, 0..) |f, i| filterBlock(&frame, f, i % mbw, i / mbw);
    return frame;
}

fn filterBlock(frame: *Frame, f: Filter, mx: usize, my: usize) void {
    if (f.limit == 0) return;
    const ys = frame.y_stride;
    const cs = ys / 2;
    const ya = my * 16 * ys + mx * 16;
    const ca = my * 8 * cs + mx * 8;
    const simple = f.inner_limit == 0;
    // Left edges, inner columns, top edge, inner rows: later passes read earlier results.
    inline for (.{ true, false }) |columns| {
        const across = if (columns) 1 else ys;
        const along = if (columns) ys else 1;
        const c_across = if (columns) 1 else cs;
        const c_along = if (columns) cs else 1;
        if ((if (columns) mx else my) > 0) {
            filterEdge(frame.y, ya, across, along, 16, f, f.limit + 4, !simple);
            if (!simple) for ([2][]u8{ frame.u, frame.v }) |c| filterEdge(c, ca, c_across, c_along, 8, f, f.limit + 4, true);
        }
        if (f.inner) {
            for (1..4) |i| filterEdge(frame.y, ya + i * 4 * across, across, along, 16, f, f.limit, false);
            if (!simple) for ([2][]u8{ frame.u, frame.v }) |c| filterEdge(c, ca + 4 * c_across, c_across, c_along, 8, f, f.limit, false);
        }
    }
}

fn clamp7(v: i32) i32 {
    return std.math.clamp(v, -128, 127);
}

fn clamp4(v: i32) i32 {
    return std.math.clamp(v, -16, 15);
}

fn filterEdge(plane: []u8, start: usize, across: usize, along: usize, n: usize, f: Filter, limit: i32, wide: bool) void {
    const simple = f.inner_limit == 0;
    for (0..n) |i| {
        const at = start + i * along;
        const p1: i32 = plane[at - 2 * across];
        const p0: i32 = plane[at - across];
        const q0: i32 = plane[at];
        const q1: i32 = plane[at + across];
        if (4 * @abs(p0 - q0) + @abs(p1 - q1) > 2 * limit + 1) continue;
        var sharp = simple;
        if (!simple) {
            const p3: i32 = plane[at - 4 * across];
            const p2: i32 = plane[at - 3 * across];
            const q2: i32 = plane[at + 2 * across];
            const q3: i32 = plane[at + 3 * across];
            if (@max(@abs(p3 - p2), @abs(p2 - p1), @abs(p1 - p0), @abs(q3 - q2), @abs(q2 - q1), @abs(q1 - q0)) > f.inner_limit) continue;
            sharp = @max(@abs(p1 - p0), @abs(q1 - q0)) > f.hev;
            if (!sharp and wide) {
                const a = clamp7(3 * (q0 - p0) + clamp7(p1 - q1));
                const a1 = (27 * a + 63) >> 7;
                const a2 = (18 * a + 63) >> 7;
                const a3 = (9 * a + 63) >> 7;
                plane[at - 3 * across] = clip8(p2 + a3);
                plane[at - 2 * across] = clip8(p1 + a2);
                plane[at - across] = clip8(p0 + a1);
                plane[at] = clip8(q0 - a1);
                plane[at + across] = clip8(q1 - a2);
                plane[at + 2 * across] = clip8(q2 - a3);
                continue;
            }
        }
        const a = 3 * (q0 - p0) + (if (sharp) clamp7(p1 - q1) else 0);
        const a1 = clamp4((a + 4) >> 3);
        plane[at - across] = clip8(p0 + clamp4((a + 3) >> 3));
        plane[at] = clip8(q0 - a1);
        if (!sharp) {
            const a3 = (a1 + 1) >> 1;
            plane[at - 2 * across] = clip8(p1 + a3);
            plane[at + across] = clip8(q1 - a3);
        }
    }
}
