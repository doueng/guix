const std = @import("std");
const assert = std.debug.assert;
const Buffer = @import("buffer.zig").Buffer;

pub const long_line_bytes: u64 = 64 * 1024;

pub fn lines(b: *const Buffer) u64 {
    const n = b.lines();
    const l = b.len();
    if (l > 0 and b.byteAt(l - 1) == '\n') return n - 1;
    return n;
}

pub fn lastLine(b: *const Buffer) u64 {
    return lines(b) - 1;
}

pub fn start(b: *const Buffer, line: u64) u64 {
    return b.lineStart(line);
}

pub fn nul(b: *const Buffer, line: u64) u64 {
    return b.lineEnd(line);
}

pub fn lineOf(b: *const Buffer, pos: u64) u64 {
    const l = b.lineOf(pos);
    return @min(l, lastLine(b));
}

pub fn lineLen(b: *const Buffer, line: u64) u64 {
    return nul(b, line) - start(b, line);
}

pub fn empty(b: *const Buffer, line: u64) bool {
    return lineLen(b, line) == 0;
}

pub fn seqLen(c: u8) u3 {
    if (c < 0x80) return 1;
    if (c < 0xC0) return 1;
    if (c < 0xE0) return 2;
    if (c < 0xF0) return 3;
    if (c < 0xF8) return 4;
    return 1;
}

pub fn decodeAt(s: []const u8, i: usize) struct { cp: u21, len: usize } {
    const n: usize = seqLen(s[i]);
    if (n == 1 or i + n > s.len) return .{ .cp = s[i], .len = 1 };
    const cp = std.unicode.utf8Decode(s[i .. i + n]) catch return .{ .cp = s[i], .len = 1 };
    return .{ .cp = cp, .len = n };
}

pub fn charAt(b: *const Buffer, pos: u64) struct { cp: u21, len: u3 } {
    const c = b.byteAt(pos);
    const n = seqLen(c);
    if (n == 1) return .{ .cp = c, .len = 1 };
    var buf: [4]u8 = undefined;
    const got = b.read(pos, buf[0..n]);
    if (got.len < n) return .{ .cp = c, .len = 1 };
    const cp = std.unicode.utf8Decode(got) catch return .{ .cp = c, .len = 1 };
    return .{ .cp = cp, .len = n };
}

pub fn nextChar(b: *const Buffer, pos: u64) u64 {
    if (pos >= b.len()) return pos;
    return @min(b.len(), pos + charAt(b, pos).len);
}

pub fn prevChar(b: *const Buffer, pos: u64) u64 {
    if (pos == 0) return 0;
    var p = pos - 1;
    var k: usize = 0;
    while (p > 0 and k < 3 and b.byteAt(p) & 0xC0 == 0x80) : (k += 1) p -= 1;
    return p;
}

pub fn isBlank(cp: u21) bool {
    return cp == ' ' or cp == '\t';
}

pub fn isKeyword(cp: u21) bool {
    return (cp >= 'a' and cp <= 'z') or (cp >= 'A' and cp <= 'Z') or (cp >= '0' and cp <= '9') or cp == '_' or (cp >= 0xC0 and !isUnicodePunct(cp));
}

fn isUnicodePunct(cp: u21) bool {
    return (cp >= 0x2000 and cp <= 0x206F) or (cp >= 0x3000 and cp <= 0x303F) or cp == 0xD7 or cp == 0xF7 or (cp >= 0xFF00 and cp <= 0xFF0F);
}

pub fn class(b: *const Buffer, pos: u64, big: bool) u2 {
    const c = b.byteAt(pos);
    if (pos >= b.len() or c == '\n' or c == ' ' or c == '\t') return 0;
    if (big) return 1;
    const ch = charAt(b, pos);
    if (ch.cp == 0x3000) return 0;
    return if (isKeyword(ch.cp)) 2 else 1;
}

pub fn inc(b: *const Buffer, pos: *u64) i8 {
    const line = lineOf(b, pos.*);
    const n = nul(b, line);
    if (pos.* < n) {
        pos.* = nextChar(b, pos.*);
        return if (pos.* >= n) 2 else 0;
    }
    if (line < lastLine(b)) {
        pos.* = start(b, line + 1);
        return 1;
    }
    return -1;
}

pub fn dec(b: *const Buffer, pos: *u64) i8 {
    const line = lineOf(b, pos.*);
    const s = start(b, line);
    if (pos.* > s) {
        pos.* = prevChar(b, pos.*);
        return 0;
    }
    if (line > 0) {
        pos.* = nul(b, line - 1);
        return 1;
    }
    return -1;
}

pub fn firstNonBlank(b: *const Buffer, line: u64) u64 {
    var p = start(b, line);
    const n = nul(b, line);
    while (p < n) : (p += 1) {
        const c = b.byteAt(p);
        if (c != ' ' and c != '\t') break;
    }
    return p;
}

pub fn lastChar(b: *const Buffer, line: u64) u64 {
    const s = start(b, line);
    const n = nul(b, line);
    if (n == s) return s;
    return prevChar(b, n);
}

pub fn width(cp: u21) u2 {
    if (cp < 0x300) return 1;
    if ((cp >= 0x300 and cp <= 0x36F) or (cp >= 0x200B and cp <= 0x200F) or (cp >= 0xFE00 and cp <= 0xFE0F) or (cp >= 0x1AB0 and cp <= 0x1AFF) or (cp >= 0x20D0 and cp <= 0x20FF) or (cp >= 0xE0100 and cp <= 0xE01EF) or cp == 0x200D) return 0;
    if ((cp >= 0x1100 and cp <= 0x115F) or (cp >= 0x2E80 and cp <= 0xA4CF and cp != 0x303F) or (cp >= 0xAC00 and cp <= 0xD7A3) or
        (cp >= 0xF900 and cp <= 0xFAFF) or (cp >= 0xFE30 and cp <= 0xFE4F) or (cp >= 0xFF00 and cp <= 0xFF60) or (cp >= 0xFFE0 and cp <= 0xFFE6) or
        (cp >= 0x1F300 and cp <= 0x1F64F) or (cp >= 0x1F900 and cp <= 0x1F9FF) or (cp >= 0x1F680 and cp <= 0x1F6FF) or (cp >= 0x20000 and cp <= 0x3FFFD)) return 2;
    return 1;
}

pub fn cells(cp: u21, col: u64, tabstop: u64) u64 {
    if (cp == '\t') return tabstop - col % tabstop;
    if (cp < 0x20 or cp == 0x7F) return 2;
    return width(cp);
}

pub fn drawCells(cp: u21, col: u64, tabstop: u64) u64 {
    if (cp == '\t') return tabstop - col % tabstop;
    return @max(width(cp), 1);
}

pub fn column(b: *const Buffer, pos: u64, tabstop: u64) u64 {
    const line = lineOf(b, pos);
    const s = start(b, line);
    if (lineLen(b, line) > long_line_bytes) return pos - s;
    var p = s;
    var col: u64 = 0;
    while (p < pos) {
        const ch = charAt(b, p);
        col += cells(ch.cp, col, tabstop);
        p += ch.len;
    }
    return col;
}

pub fn atColumn(b: *const Buffer, line: u64, want: u64, tabstop: u64, past_end: bool) u64 {
    const s = start(b, line);
    const n = nul(b, line);
    if (n - s > long_line_bytes) {
        const p = s + @min(want, n - s);
        if (!past_end and p >= n and n > s) return lastChar(b, line);
        return p;
    }
    var p = s;
    var col: u64 = 0;
    while (p < n) {
        const ch = charAt(b, p);
        const w = cells(ch.cp, col, tabstop);
        if (col + w > want) break;
        col += w;
        p += ch.len;
    }
    if (!past_end and p >= n and n > s) return lastChar(b, line);
    return p;
}

pub fn indentLen(b: *const Buffer, line: u64) u64 {
    return firstNonBlank(b, line) - start(b, line);
}

pub fn indentWidth(b: *const Buffer, line: u64, tabstop: u64) u64 {
    return column(b, firstNonBlank(b, line), tabstop);
}

pub fn dupe(a: std.mem.Allocator, b: *const Buffer, from: u64, to: u64) ![]u8 {
    assert(from <= to);
    const out = try a.alloc(u8, @intCast(to - from));
    _ = b.read(from, out);
    return out;
}

const piece = @import("piece.zig");
const test_seed = @import("test_seed.zig");
test "decodeAt: a byte that starts no valid sequence is one code point" {
    const s = "caf\xe9 \x80x\xe2\x97\x8f\xe2\x97";
    var i: usize = 0;
    var cps: [16]u21 = undefined;
    var n: usize = 0;
    while (i < s.len) : (n += 1) {
        const d = decodeAt(s, i);
        cps[n] = d.cp;
        i += d.len;
    }
    try std.testing.expectEqualSlices(u21, &.{ 'c', 'a', 'f', 0xe9, ' ', 0x80, 'x', 0x25cf, 0xe2, 0x97 }, cps[0..n]);
}

test "vim lines and inc/dec" {
    var pool = piece.Pool{};
    var t = "ab\n\ncd\n".*;
    const b = try Buffer.initBytes(&pool, &t, false);
    defer b.deinit();
    try std.testing.expectEqual(@as(u64, 3), lines(b));
    var p: u64 = 0;
    try std.testing.expectEqual(@as(i8, 0), inc(b, &p));
    try std.testing.expectEqual(@as(i8, 2), inc(b, &p));
    try std.testing.expectEqual(@as(u64, 2), p);
    try std.testing.expectEqual(@as(i8, 1), inc(b, &p));
    try std.testing.expectEqual(@as(u64, 3), p);
    try std.testing.expectEqual(@as(i8, 1), inc(b, &p));
    try std.testing.expectEqual(@as(u64, 4), p);
    _ = inc(b, &p);
    _ = inc(b, &p);
    try std.testing.expectEqual(@as(u64, 6), p);
    try std.testing.expectEqual(@as(i8, -1), inc(b, &p));
    try std.testing.expectEqual(@as(i8, 0), dec(b, &p));
}

test "property: decodeAt/charAt/nextChar/prevChar, inc/dec inverse, and column/atColumn roundtrip" {
    const a = std.testing.allocator;
    const seed = test_seed.get(101);
    errdefer test_seed.report(seed);
    var prng = std.Random.DefaultPrng.init(seed);
    const r = prng.random();
    const valid_toks = [_][]const u8{
        "a", "z", " ", "\t", "\n", "\x01", "\x7f",
        "\xc3\xa9",
        "\xcc\x81",
        "\xe6\x97\xa5",
        "\xf0\x9f\x98\x80",
    };
    const tabstops = [_]u64{ 1, 2, 4, 8 };
    const trials = test_seed.scale(200);
    var buf: std.ArrayList(u8) = .empty;
    defer buf.deinit(a);
    var fwd: std.ArrayList(u64) = .empty;
    defer fwd.deinit(a);
    var bwd: std.ArrayList(u64) = .empty;
    defer bwd.deinit(a);

    for (0..trials) |_| {
        buf.clearRetainingCapacity();
        const nt = r.uintLessThan(usize, 40);
        for (0..nt) |_| try buf.appendSlice(a, valid_toks[r.uintLessThan(usize, valid_toks.len)]);
        var pool = piece.Pool{};
        const b = try Buffer.initBytes(&pool, buf.items, false);
        defer b.deinit();

        var i: usize = 0;
        while (i < buf.items.len) {
            const d = decodeAt(buf.items, i);
            const c = charAt(b, i);
            try std.testing.expectEqual(d.cp, c.cp);
            try std.testing.expectEqual(d.len, @as(usize, c.len));
            try std.testing.expect(d.len >= 1 and d.len <= 4 and i + d.len <= buf.items.len);
            const nxt = nextChar(b, i);
            try std.testing.expectEqual(@as(u64, i + d.len), nxt);
            try std.testing.expectEqual(@as(u64, i), prevChar(b, nxt));
            i += d.len;
        }
        try std.testing.expectEqual(@as(u64, 0), prevChar(b, 0));
        try std.testing.expectEqual(b.len(), nextChar(b, b.len()));

        fwd.clearRetainingCapacity();
        bwd.clearRetainingCapacity();
        var p: u64 = 0;
        try fwd.append(a, p);
        while (inc(b, &p) != -1) try fwd.append(a, p);
        try bwd.append(a, p);
        while (dec(b, &p) != -1) try bwd.append(a, p);
        std.mem.reverse(u64, bwd.items);
        try std.testing.expectEqualSlices(u64, fwd.items, bwd.items);

        const ts = tabstops[r.uintLessThan(usize, tabstops.len)];
        const nl = lines(b);
        for (0..nl) |ln| {
            const s = start(b, ln);
            const n = nul(b, ln);
            var q = s;
            while (q <= n) {
                const col = column(b, q, ts);
                const got_past = atColumn(b, ln, col, ts, true);
                try std.testing.expectEqual(col, column(b, got_past, ts));
                const got_norm = atColumn(b, ln, col, ts, false);
                try std.testing.expect(got_norm >= s and got_norm <= lastChar(b, ln));
                if (q == n) break;
                q = nextChar(b, q);
            }
            try std.testing.expectEqual(n, atColumn(b, ln, 100_000, ts, true));
            try std.testing.expectEqual(lastChar(b, ln), atColumn(b, ln, 100_000, ts, false));
        }
    }

    for (0..trials) |_| {
        const len = 1 + r.uintLessThan(usize, 64);
        var raw: [64]u8 = undefined;
        r.bytes(raw[0..len]);
        var pool = piece.Pool{};
        const b = try Buffer.initBytes(&pool, raw[0..len], false);
        defer b.deinit();
        for (0..len) |idx| {
            const d = decodeAt(raw[0..len], idx);
            const c = charAt(b, idx);
            try std.testing.expectEqual(d.cp, c.cp);
            try std.testing.expectEqual(d.len, @as(usize, c.len));
            try std.testing.expect(d.len >= 1 and idx + d.len <= len);
            try std.testing.expect(nextChar(b, idx) > idx);
            if (idx > 0) try std.testing.expect(prevChar(b, idx) < idx);
        }
        var p: u64 = 0;
        var steps: usize = 0;
        while (p < b.len()) : (steps += 1) {
            const nxt = nextChar(b, p);
            try std.testing.expect(nxt > p);
            p = nxt;
            try std.testing.expect(steps <= len);
        }
        steps = 0;
        while (p > 0) : (steps += 1) {
            const prv = prevChar(b, p);
            try std.testing.expect(prv < p);
            p = prv;
            try std.testing.expect(steps <= len);
        }
    }
}
