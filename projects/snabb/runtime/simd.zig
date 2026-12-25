const std = @import("std");

pub const V = @Vector(16, u8);
inline fn splat(c: u8) V {
    return @splat(c);
}
inline fn load(b: []const u8, i: usize) V {
    return b[i..][0..16].*;
}
inline fn mask16(m: @Vector(16, bool)) u16 {
    return @bitCast(m);
}

pub fn countScalar(bytes: []const u8) struct { nl: u32, u16s: u32 } {
    var nl: u32 = 0;
    var u16s: u32 = 0;
    for (bytes) |c| {
        nl += @intFromBool(c == '\n');
        u16s += @intFromBool(c & 0xC0 != 0x80);
        u16s += @intFromBool(c >= 0xF0);
    }
    return .{ .nl = nl, .u16s = u16s };
}

pub fn countTern(bytes: []const u8) struct { nl: u32, u16s: u32 } {
    var nl: u32 = 0;
    var u16s: u32 = 0;
    var i: usize = 0;
    while (i + 16 <= bytes.len) : (i += 16) {
        const v: V = bytes[i..][0..16].*;
        const nls: @Vector(16, u1) = @bitCast(v == splat('\n'));
        const lead: @Vector(16, u1) = @bitCast((v & splat(0xC0)) != splat(0x80));
        const four: @Vector(16, u1) = @bitCast(v >= splat(0xF0));
        nl += @reduce(.Add, @as(V, nls));
        u16s += @reduce(.Add, @as(V, lead)) + @as(u32, @reduce(.Add, @as(V, four)));
    }
    const t = countScalar(bytes[i..]);
    return .{ .nl = nl + t.nl, .u16s = u16s + t.u16s };
}

pub fn countSimd(bytes: []const u8) struct { nl: u32, u16s: u32 } {
    var nl: u32 = 0;
    var u16s: u32 = 0;
    var i: usize = 0;
    while (i + 16 <= bytes.len) {
        var a_nl: V = @splat(0);
        var a_u: @Vector(16, u16) = @splat(0);
        var k: usize = 0;
        while (k < 255 and i + 16 <= bytes.len) : ({
            k += 1;
            i += 16;
        }) {
            const v = load(bytes, i);
            a_nl -%= @as(V, @bitCast(@as(@Vector(16, i8), @intCast(@as(@Vector(16, i1), @bitCast(v == splat('\n')))))));
            const lead: V = @intFromBool((v & splat(0xC0)) != splat(0x80));
            const four: V = @intFromBool(v >= splat(0xF0));
            a_u += @as(@Vector(16, u16), lead + four);
        }
        nl += @reduce(.Add, @as(@Vector(16, u32), a_nl));
        u16s += @reduce(.Add, @as(@Vector(16, u32), a_u));
    }
    const t = countScalar(bytes[i..]);
    return .{ .nl = nl + t.nl, .u16s = u16s + t.u16s };
}

pub fn nthNewlineScalar(bytes: []const u8, need0: u64) ?usize {
    var need = need0;
    for (bytes, 0..) |c, off| if (c == '\n') {
        need -= 1;
        if (need == 0) return off + 1;
    };
    return null;
}

pub fn nthNewlineSimd(bytes: []const u8, need0: u64) ?usize {
    var need = need0;
    var at: usize = 0;
    while (at + 16 <= bytes.len) : (at += 16) {
        const m = mask16(load(bytes, at) == splat('\n'));
        const c = @popCount(m);
        if (c >= need) {
            var mm = m;
            while (need > 1) : (need -= 1) mm &= mm - 1;
            return at + @ctz(mm) + 1;
        }
        need -= c;
    }
    return if (nthNewlineScalar(bytes[at..], need)) |o| at + o else null;
}

pub fn unitsScalar(b: []const u8) u32 {
    var units: u32 = 0;
    var i: usize = 0;
    while (i < b.len) {
        const c = b[i];
        if (c < 0x80) {
            i += 1;
            units += 1;
            continue;
        }
        const n = std.unicode.utf8ByteSequenceLength(c) catch 1;
        if (n == 4) units += 2 else units += 1;
        i += n;
    }
    return units;
}

pub fn unitsSimd(b: []const u8) u32 {
    var units: u32 = 0;
    var i: usize = 0;
    while (i + 16 <= b.len) {
        const v = load(b, i);
        if (@reduce(.Max, v) < 0x80) {
            units += 16;
            i += 16;
            continue;
        }
        const end = i + 16;
        while (i < end) {
            const c = b[i];
            if (c < 0x80) {
                i += 1;
                units += 1;
                continue;
            }
            const n = std.unicode.utf8ByteSequenceLength(c) catch 1;
            if (n == 4) units += 2 else units += 1;
            i += n;
        }
    }
    while (i < b.len) {
        const c = b[i];
        if (c < 0x80) {
            i += 1;
            units += 1;
            continue;
        }
        const n = std.unicode.utf8ByteSequenceLength(c) catch 1;
        if (n == 4) units += 2 else units += 1;
        i += n;
    }
    return units;
}

pub fn unitsValid(b: []const u8) u32 {
    return countSimd(b).u16s;
}

pub fn utf8Valid(input: []const u8) bool {
    var i: usize = 0;
    while (i + 32 <= input.len) {
        if (@reduce(.Max, load(input, i) | load(input, i + 16)) < 0x80) {
            i += 32;
            continue;
        }
        var cut = @min(i + 64, input.len);
        while (cut < input.len and input[cut] & 0xC0 == 0x80 and cut < i + 68) cut += 1;
        if (!std.unicode.utf8ValidateSlice(input[i..cut])) return false;
        i = cut;
    }
    return std.unicode.utf8ValidateSlice(input[i..]);
}

pub fn find(h: []const u8, start: usize, n: []const u8) ?usize {
    if (n.len == 0) return if (start <= h.len) start else null;
    if (n.len > h.len or start > h.len - n.len) return null;
    if (n.len == 1) return std.mem.indexOfScalarPos(u8, h, start, n[0]);
    const f = splat(n[0]);
    const l = splat(n[n.len - 1]);
    var i = start;
    const last = h.len - n.len;
    while (i + 16 + n.len - 1 <= h.len) : (i += 16) {
        const e = (load(h, i) == f) & (load(h, i + n.len - 1) == l);
        if (!@reduce(.Or, e)) continue;
        var m = mask16(e);
        while (m != 0) : (m &= m - 1) {
            const at = i + @ctz(m);
            if (std.mem.eql(u8, h[at + 1 ..][0 .. n.len - 2], n[1 .. n.len - 1])) return at;
        }
    }
    while (i <= last) : (i += 1) {
        if (h[i] == n[0] and std.mem.eql(u8, h[i..][0..n.len], n)) return i;
    }
    return null;
}

pub fn nextSpecial(s: []const u8, from: usize) usize {
    var i = from;
    while (i + 16 <= s.len) : (i += 16) {
        const v = load(s, i);
        const m = mask16((v == splat('"')) | (v == splat('\\')) | (v < splat(0x20)));
        if (m != 0) return i + @ctz(m);
    }
    while (i < s.len) : (i += 1) {
        const c = s[i];
        if (c == '"' or c == '\\' or c < 0x20) return i;
    }
    return s.len;
}

pub fn nextQuoteOrBackslash(s: []const u8, from: usize) usize {
    var i = from;
    while (i + 16 <= s.len) : (i += 16) {
        const v = load(s, i);
        const m = mask16((v == splat('"')) | (v == splat('\\')));
        if (m != 0) return i + @ctz(m);
    }
    while (i < s.len) : (i += 1) if (s[i] == '"' or s[i] == '\\') return i;
    return s.len;
}

pub fn lowerAsciiScalar(dst: []u8, src: []const u8) void {
    for (src, dst) |c, *d| d.* = std.ascii.toLower(c);
}
pub fn caseAscii(dst: []u8, src: []const u8, upper: bool) void {
    const lo = splat(if (upper) 'a' else 'A');
    const hi = splat(if (upper) 'z' else 'Z');
    var i: usize = 0;
    while (i + 16 <= src.len) : (i += 16) {
        const v = load(src, i);
        const hit = (v >= lo) & (v <= hi);
        dst[i..][0..16].* = v ^ @select(u8, hit, splat(0x20), splat(0));
    }
    for (src[i..], dst[i..src.len]) |c, *d| d.* = if (upper) std.ascii.toUpper(c) else std.ascii.toLower(c);
}

pub fn lowerAsciiSimd(dst: []u8, src: []const u8) void {
    var i: usize = 0;
    while (i + 16 <= src.len) : (i += 16) {
        const v = load(src, i);
        const up = (v >= splat('A')) & (v <= splat('Z'));
        dst[i..][0..16].* = v | @select(u8, up, splat(0x20), splat(0));
    }
    lowerAsciiScalar(dst[i..src.len], src[i..]);
}
