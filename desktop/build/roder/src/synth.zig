const std = @import("std");
const assert = std.debug.assert;
const config = @import("config.zig");
const sys = @import("sys.zig");

pub const Kind = enum(u8) { key, raw, pause };
pub const Event = struct { kind: Kind, code: u16 = 0, down: bool = false, due: u64 = 0 };

pub const capacity = 8192;

pub const Error = error{ QueueFull, BadEvent, UnknownKey, UnknownRequest, NoTypeable, BadPointer };

pub const Queue = struct {
    buf: [capacity]Event = undefined,
    head: u16 = 0,
    len: u16 = 0,
    tail_due: u64 = 0,
    tail_n: u8 = 0,

    pub fn due(q: *const Queue) ?u64 {
        return if (q.len == 0) null else q.buf[q.head].due;
    }

    pub fn next(q: *Queue, now: u64) ?Event {
        if (q.len == 0 or q.buf[q.head].due > now) return null;
        const ev = q.buf[q.head];
        q.head = @intCast((@as(u32, q.head) + 1) % capacity);
        q.len -= 1;
        return ev;
    }

    fn push(q: *Queue, ev: Event, now: u64) void {
        assert(q.len < capacity);
        var e = ev;
        if (q.tail_due < now) {
            q.tail_due = now;
            q.tail_n = 0;
        }
        if (q.tail_n == 2) {
            q.tail_due += 1;
            q.tail_n = 0;
        }
        q.tail_n += 1;
        e.due = q.tail_due;
        q.buf[(@as(u32, q.head) + q.len) % capacity] = e;
        q.len += 1;
    }

    fn room(q: *const Queue, n: usize) Error!void {
        if (capacity - q.len < n) return error.QueueFull;
    }
};

pub fn parse(q: *Queue, verb: []const u8, arg: []const u8, now: u64) Error!void {
    if (std.mem.eql(u8, verb, "key") or std.mem.eql(u8, verb, "raw")) {
        const kind: Kind = if (verb[0] == 'k') .key else .raw;
        var evs: [256]Event = undefined;
        var n: usize = 0;
        var it = std.mem.tokenizeScalar(u8, arg, ' ');
        while (it.next()) |tok| {
            const colon = std.mem.indexOfScalar(u8, tok, ':') orelse return error.BadEvent;
            const code = std.fmt.parseInt(u16, tok[0..colon], 10) catch return error.BadEvent;
            const value = std.fmt.parseInt(u8, tok[colon + 1 ..], 10) catch return error.BadEvent;
            if (code == 0 or code >= config.max_key or value > 1 or n == evs.len) return error.BadEvent;
            evs[n] = .{ .kind = kind, .code = code, .down = value == 1 };
            n += 1;
        }
        if (n == 0) return error.BadEvent;
        try q.room(n);
        for (evs[0..n]) |e| q.push(e, now);
        return;
    }
    if (std.mem.eql(u8, verb, "chord")) {
        var codes: [8]u16 = undefined;
        var n: usize = 0;
        const trimmed = std.mem.trim(u8, arg, " ");
        var pos: usize = 0;
        while (true) {
            if (n == codes.len) return error.BadEvent;
            const start = pos;
            const name = if (std.mem.indexOfScalarPos(u8, trimmed, start, '+')) |p| blk: {
                const with_plus = trimmed[start .. p + 1];
                if (config.keyCode(with_plus) != null and (p + 1 == trimmed.len or trimmed[p + 1] == '+')) {
                    pos = p + 1;
                    break :blk with_plus;
                }
                pos = p;
                break :blk trimmed[start..p];
            } else blk: {
                pos = trimmed.len;
                break :blk trimmed[start..];
            };
            codes[n] = config.keyCode(name) orelse return error.UnknownKey;
            n += 1;
            if (pos == trimmed.len) break;
            assert(trimmed[pos] == '+');
            pos += 1;
            if (pos == trimmed.len) return error.UnknownKey;
        }
        try q.room(2 * n);
        for (codes[0..n]) |c| q.push(.{ .kind = .key, .code = c, .down = true }, now);
        var i = n;
        while (i > 0) {
            i -= 1;
            q.push(.{ .kind = .key, .code = codes[i], .down = false }, now);
        }
        return;
    }
    if (std.mem.eql(u8, verb, "type")) {
        var need: usize = 0;
        for (arg) |ch| {
            const k = typeable(ch) orelse return error.NoTypeable;
            need += if (k.shift) 4 else 2;
        }
        try q.room(need);
        for (arg) |ch| {
            const k = typeable(ch).?;
            if (k.shift) q.push(.{ .kind = .raw, .code = 42, .down = true }, now);
            q.push(.{ .kind = .raw, .code = k.code, .down = true }, now);
            q.push(.{ .kind = .raw, .code = k.code, .down = false }, now);
            if (k.shift) q.push(.{ .kind = .raw, .code = 42, .down = false }, now);
        }
        return;
    }
    return error.UnknownRequest;
}

const Typed = struct { code: u16, shift: bool };

pub fn typeable(ch: u8) ?Typed {
    const plain = "1234567890-=qwertyuiop[]asdfghjkl;'`\\zxcvbnm,./";
    const shifted = "!@#$%^&*()_+QWERTYUIOP{}ASDFGHJKL:\"~|ZXCVBNM<>?";
    const codes = [_]u16{ 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 30, 31, 32, 33, 34, 35, 36, 37, 38, 39, 40, 41, 43, 44, 45, 46, 47, 48, 49, 50, 51, 52, 53 };
    comptime assert(plain.len == codes.len and shifted.len == codes.len);
    if (std.mem.indexOfScalar(u8, plain, ch)) |i| return .{ .code = codes[i], .shift = false };
    if (std.mem.indexOfScalar(u8, shifted, ch)) |i| return .{ .code = codes[i], .shift = true };
    return switch (ch) {
        ' ' => .{ .code = 57, .shift = false },
        '\n' => .{ .code = 28, .shift = false },
        '\t' => .{ .code = 15, .shift = false },
        else => null,
    };
}

pub fn pointer(verb: []const u8, arg: []const u8, out: *[8]sys.InputEvent) Error!usize {
    const syn: sys.InputEvent = .{ .type = sys.EV_SYN, .code = sys.SYN_REPORT, .value = 0 };
    var it = std.mem.tokenizeScalar(u8, arg, ' ');
    if (std.mem.eql(u8, verb, "move")) {
        const dx = std.fmt.parseInt(i32, it.next() orelse return error.BadPointer, 10) catch return error.BadPointer;
        const dy = std.fmt.parseInt(i32, it.next() orelse return error.BadPointer, 10) catch return error.BadPointer;
        out[0] = .{ .type = sys.EV_REL, .code = sys.REL_X, .value = dx };
        out[1] = .{ .type = sys.EV_REL, .code = sys.REL_Y, .value = dy };
        out[2] = syn;
        return 3;
    }
    if (std.mem.eql(u8, verb, "wheel")) {
        const n = std.fmt.parseInt(i32, it.next() orelse return error.BadPointer, 10) catch return error.BadPointer;
        out[0] = .{ .type = sys.EV_REL, .code = sys.REL_WHEEL, .value = n };
        out[1] = syn;
        return 2;
    }
    if (std.mem.eql(u8, verb, "click")) {
        const name = it.next() orelse "left";
        const code: u16 = if (std.mem.eql(u8, name, "left")) sys.BTN_LEFT else if (std.mem.eql(u8, name, "right")) sys.BTN_RIGHT else if (std.mem.eql(u8, name, "middle")) sys.BTN_MIDDLE else return error.BadPointer;
        out[0] = .{ .type = sys.EV_KEY, .code = code, .value = 1 };
        out[1] = syn;
        out[2] = .{ .type = sys.EV_KEY, .code = code, .value = 0 };
        out[3] = syn;
        return 4;
    }
    return error.UnknownRequest;
}

test "a chord presses in order and releases in reverse, paced" {
    var q: Queue = .{};
    try parse(&q, "chord", "ctrl+shift+t", 100);
    try std.testing.expectEqual(@as(u16, 6), q.len);
    const want = [_]struct { u16, bool }{ .{ 29, true }, .{ 42, true }, .{ 20, true }, .{ 20, false }, .{ 42, false }, .{ 29, false } };
    var t: u64 = 100;
    for (want) |w| {
        const ev = q.next(t + 10).?;
        try std.testing.expectEqual(w[0], ev.code);
        try std.testing.expectEqual(w[1], ev.down);
        try std.testing.expect(ev.due >= t);
        t = ev.due;
    }
    try std.testing.expectEqual(@as(u64, 102), t);
}

test "type refuses what a US keyboard cannot type, queueing nothing" {
    var q: Queue = .{};
    try std.testing.expectError(error.NoTypeable, parse(&q, "type", "ok é", 0));
    try std.testing.expectEqual(@as(u16, 0), q.len);
    try parse(&q, "type", "Hi!", 0);
    try std.testing.expectEqual(@as(u16, 10), q.len);
}

test "chord parses kp+ and rejects trailing +" {
    var q: Queue = .{};
    try parse(&q, "chord", "kp+", 0);
    try std.testing.expectEqual(@as(u16, 2), q.len);
    try std.testing.expectEqual(@as(u16, 78), q.next(10).?.code);
    try std.testing.expectEqual(@as(u16, 78), q.next(10).?.code);

    try parse(&q, "chord", "ctrl+kp+", 0);
    try std.testing.expectEqual(@as(u16, 4), q.len);
    try std.testing.expectEqual(@as(u16, 29), q.next(10).?.code);
    try std.testing.expectEqual(@as(u16, 78), q.next(10).?.code);
    try std.testing.expectEqual(@as(u16, 78), q.next(10).?.code);
    try std.testing.expectEqual(@as(u16, 29), q.next(10).?.code);

    try parse(&q, "chord", "ctrl+kp++a", 0);
    try std.testing.expectEqual(@as(u16, 6), q.len);
    try std.testing.expectError(error.UnknownKey, parse(&q, "chord", "ctrl+", 0));
    try std.testing.expectError(error.UnknownKey, parse(&q, "chord", "kp++", 0));
}

test "pointer rejects unknown verbs" {
    var evs: [8]sys.InputEvent = undefined;
    try std.testing.expectError(error.UnknownRequest, pointer("bogus", "", &evs));
    try std.testing.expectEqual(@as(usize, 4), try pointer("click", "left", &evs));
}
