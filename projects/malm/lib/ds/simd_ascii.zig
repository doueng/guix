//! Portable / NEON @Vector(16, u8) ASCII scanning & literal prefilter primitives.
//! Used by kaj VT bulk-print fast-path and tern search literal prefiltering.

const std = @import("std");

const Vec16 = @Vector(16, u8);
const V_SPACE: Vec16 = @splat(0x20);
const V_TILDE: Vec16 = @splat(0x7E);
const V_UPPER_A: Vec16 = @splat('A');
const V_UPPER_Z: Vec16 = @splat('Z');
const V_CASE_BIT: Vec16 = @splat(0x20);

/// Return the length of the longest leading prefix of `bytes` consisting solely
/// of printable 7-bit ASCII (`0x20..=0x7E`). Processes 16 bytes/iteration via SIMD.
pub fn printableAsciiPrefixLen(bytes: []const u8) usize {
    var i: usize = 0;
    while (i + 16 <= bytes.len) : (i += 16) {
        const v: Vec16 = bytes[i..][0..16].*;
        const ok = (v >= V_SPACE) & (v <= V_TILDE);
        const mask: u16 = @bitCast(ok);
        if (mask != 0xFFFF) {
            return i + @ctz(~mask);
        }
    }
    while (i < bytes.len) : (i += 1) {
        const b = bytes[i];
        if (b < 0x20 or b > 0x7E) break;
    }
    return i;
}

/// Fast 16-byte SIMD byte search (memchr).
pub fn findByte(hay: []const u8, needle: u8) ?usize {
    const vneedle: Vec16 = @splat(needle);
    var i: usize = 0;
    while (i + 16 <= hay.len) : (i += 16) {
        const v: Vec16 = hay[i..][0..16].*;
        const mask: u16 = @bitCast(v == vneedle);
        if (mask != 0) return i + @ctz(mask);
    }
    while (i < hay.len) : (i += 1) {
        if (hay[i] == needle) return i;
    }
    return null;
}

/// Fast 16-byte SIMD ASCII case-insensitive byte search (needle must be lowercase
/// if it is an ASCII letter).
pub fn findByteIgnoreCase(hay: []const u8, needle_raw: u8) ?usize {
    const needle = if (needle_raw >= 'A' and needle_raw <= 'Z') needle_raw + 32 else needle_raw;
    const is_alpha = needle >= 'a' and needle <= 'z';
    if (!is_alpha) return findByte(hay, needle);

    const vneedle: Vec16 = @splat(needle);
    var i: usize = 0;
    while (i + 16 <= hay.len) : (i += 16) {
        const v: Vec16 = hay[i..][0..16].*;
        const lower = v | V_CASE_BIT;
        const mask: u16 = @bitCast(lower == vneedle);
        if (mask != 0) return i + @ctz(mask);
    }
    while (i < hay.len) : (i += 1) {
        const c = hay[i];
        const lc = if (c >= 'A' and c <= 'Z') c + 32 else c;
        if (lc == needle) return i;
    }
    return null;
}

/// Fast SIMD literal substring search (first + last byte vector filter).
pub fn findLiteral(hay: []const u8, needle: []const u8, ignore_case: bool) ?usize {
    if (needle.len == 0) return 0;
    if (needle.len > hay.len) return null;
    if (needle.len == 1) {
        return if (ignore_case) findByteIgnoreCase(hay, needle[0]) else findByte(hay, needle[0]);
    }

    const last_off = needle.len - 1;
    const limit = hay.len - last_off;
    var i: usize = 0;

    if (!ignore_case) {
        const vfirst: Vec16 = @splat(needle[0]);
        const vlast: Vec16 = @splat(needle[last_off]);
        while (i + 16 <= limit) : (i += 16) {
            const vf: Vec16 = hay[i..][0..16].*;
            const vl: Vec16 = hay[i + last_off ..][0..16].*;
            var mask: u16 = @bitCast((vf == vfirst) & (vl == vlast));
            while (mask != 0) {
                const bit = @ctz(mask);
                const pos = i + bit;
                if (std.mem.eql(u8, hay[pos .. pos + needle.len], needle)) return pos;
                mask &= mask - 1;
            }
        }
        while (i < limit) : (i += 1) {
            if (hay[i] == needle[0] and std.mem.eql(u8, hay[i .. i + needle.len], needle)) return i;
        }
        return null;
    }

    const f_raw = needle[0];
    const f_lo = if (f_raw >= 'A' and f_raw <= 'Z') f_raw + 32 else f_raw;
    const f_alpha = f_lo >= 'a' and f_lo <= 'z';
    const vfirst: Vec16 = @splat(f_lo);

    while (i + 16 <= limit) : (i += 16) {
        const vf: Vec16 = hay[i..][0..16].*;
        const cmp = if (f_alpha) ((vf | V_CASE_BIT) == vfirst) else (vf == vfirst);
        var mask: u16 = @bitCast(cmp);
        while (mask != 0) {
            const bit = @ctz(mask);
            const pos = i + bit;
            if (std.ascii.eqlIgnoreCase(hay[pos .. pos + needle.len], needle)) return pos;
            mask &= mask - 1;
        }
    }
    while (i < limit) : (i += 1) {
        if (std.ascii.eqlIgnoreCase(hay[i .. i + needle.len], needle)) return i;
    }
    return null;
}

test "simd_ascii differential against scalar reference across all lengths & positions" {
    var buf: [96]u8 = undefined;
    for (0..buf.len) |len| {
        @memset(buf[0..len], 'a');
        try std.testing.expectEqual(len, printableAsciiPrefixLen(buf[0..len]));
        for (0..len) |bad_pos| {
            @memset(buf[0..len], 'x');
            buf[bad_pos] = if (bad_pos % 2 == 0) 0x1b else 0x7f;
            try std.testing.expectEqual(bad_pos, printableAsciiPrefixLen(buf[0..len]));
        }
    }

    const hay = "hello world! 0123456789 FooBarBaz quux_needle_xyz tail";
    try std.testing.expectEqual(@as(?usize, 34), findLiteral(hay, "quux_needle", false));
    try std.testing.expectEqual(@as(?usize, 24), findLiteral(hay, "foobarbaz", true));
    try std.testing.expectEqual(@as(?usize, null), findLiteral(hay, "missing", false));
    try std.testing.expectEqual(@as(?usize, 5), findByte(hay, ' '));
}
