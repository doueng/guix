//! The LZ4 block format, without a size prefix: both ends know a size limit.
const std = @import("std");

const min_match = 4;
/// The format ends every block in five literals and starts no match within
/// twelve bytes of the end.
const tail_literals = 5;
const match_margin = 12;
const hash_bits = 12;

/// Null when the result would not fit in dst, so a dst shorter than src asks
/// for a block only when it saves something.
pub fn compress(src: []const u8, dst: []u8) ?[]u8 {
    var table: [1 << hash_bits]u32 = @splat(0);
    var out: Out = .{ .buf = dst };
    var anchor: usize = 0;
    if (src.len > match_margin) {
        const last_start = src.len - match_margin;
        const match_end = src.len - tail_literals;
        var i: usize = 1;
        while (i <= last_start) {
            const word = std.mem.readInt(u32, src[i..][0..4], .little);
            const slot = &table[(word *% 2654435761) >> (32 - hash_bits)];
            const cand: usize = slot.*;
            slot.* = @intCast(i);
            if (i - cand > 65535 or std.mem.readInt(u32, src[cand..][0..4], .little) != word) {
                // Steps lengthen over data that does not compress.
                i += 1 + ((i - anchor) >> 6);
                continue;
            }
            var len: usize = min_match;
            while (i + len < match_end and src[cand + len] == src[i + len]) len += 1;
            if (!out.sequence(src[anchor..i], i - cand, len)) return null;
            i += len;
            anchor = i;
        }
    }
    if (!out.sequence(src[anchor..], 0, 0)) return null;
    return dst[0..out.pos];
}

const Out = struct {
    buf: []u8,
    pos: usize = 0,

    fn sequence(o: *Out, literals: []const u8, offset: usize, match: usize) bool {
        const worst = 1 + literals.len / 255 + 1 + literals.len + 2 + match / 255 + 1;
        if (worst > o.buf.len - o.pos) return false;
        const m = if (match == 0) 0 else match - min_match;
        const lit_nibble: u8 = @min(literals.len, 15);
        const match_nibble: u8 = @min(m, 15);
        o.put(lit_nibble << 4 | match_nibble);
        o.length(literals.len);
        @memcpy(o.buf[o.pos..][0..literals.len], literals);
        o.pos += literals.len;
        if (match == 0) return true;
        std.mem.writeInt(u16, o.buf[o.pos..][0..2], @intCast(offset), .little);
        o.pos += 2;
        o.length(m);
        return true;
    }

    fn length(o: *Out, n: usize) void {
        if (n < 15) return;
        var left = n - 15;
        while (left >= 255) : (left -= 255) o.put(255);
        o.put(@intCast(left));
    }

    fn put(o: *Out, b: u8) void {
        o.buf[o.pos] = b;
        o.pos += 1;
    }
};

pub const Error = error{ Corrupt, TooLarge, OutOfMemory };

pub fn decompress(gpa: std.mem.Allocator, src: []const u8, limit: usize) Error![]u8 {
    var out: std.ArrayList(u8) = .empty;
    errdefer out.deinit(gpa);
    try out.ensureTotalCapacity(gpa, @min(limit, src.len * 3));
    var i: usize = 0;
    while (true) {
        if (i >= src.len) return error.Corrupt;
        const token = src[i];
        i += 1;
        const lit = try readLength(src, &i, token >> 4);
        if (lit > src.len - i) return error.Corrupt;
        if (lit > limit - out.items.len) return error.TooLarge;
        try out.appendSlice(gpa, src[i..][0..lit]);
        i += lit;
        if (i == src.len) return out.toOwnedSlice(gpa);
        if (src.len - i < 2) return error.Corrupt;
        const offset = std.mem.readInt(u16, src[i..][0..2], .little);
        i += 2;
        const n = try readLength(src, &i, token & 15) + min_match;
        if (offset == 0 or offset > out.items.len) return error.Corrupt;
        if (n > limit - out.items.len) return error.TooLarge;
        try out.ensureUnusedCapacity(gpa, n);
        // Byte by byte: a match may overlap the bytes it is producing.
        for (0..n) |_| out.appendAssumeCapacity(out.items[out.items.len - offset]);
    }
}

fn readLength(src: []const u8, i: *usize, nibble: u8) error{Corrupt}!usize {
    var n: usize = nibble;
    if (nibble != 15) return n;
    while (true) {
        if (i.* >= src.len) return error.Corrupt;
        const b = src[i.*];
        i.* += 1;
        n += b;
        if (b != 255) return n;
    }
}
