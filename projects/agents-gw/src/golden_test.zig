//! The vectors agents-ios is held to: its tools/check_contract.py lays them out
//! from amp1-wire-contract.md, sharing no code with amp.zig or the app. OpenSSL
//! signed them with the keys of RFC 8032, 7.1, tests 1 and 2.
const std = @import("std");
const amp = @import("amp.zig");
const biogate = @import("bridges/biogate.zig");
const peer = @import("peer.zig");
const Link = @import("transport.zig").Link;

const gpa = std.testing.allocator;

const Golden = struct {
    dropped: []const []const u8,
    packets: []const struct { name: []const u8, type: u8, hex: []const u8 },
    frames: []const struct { name: []const u8, type: u8, flags: u8, req: u16, body: []const u8, hex: []const u8 },
    acks: []const struct { arrivals: []const [2]u32, cum: u32, sack: []const u8 },
    biogate: struct {
        challenge: biogate.Challenge,
        signed: []const u8,
        key: []const u8,
        answer: struct { id: []const u8, approve: bool, signature: []const u8 },
    },
};

fn load(arena: std.mem.Allocator) !Golden {
    return std.json.parseFromSliceLeaky(Golden, arena, @import("amp1_golden").json, .{});
}

fn unhex(arena: std.mem.Allocator, text: []const u8) ![]u8 {
    return std.fmt.hexToBytes(try arena.alloc(u8, text.len / 2), text);
}

const conn = 0x1122334455667788;
const nonce: [16]u8 = .{ 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15 };

/// What the contract's values are for a packet type. The bytes that no reader
/// here can know (keys, signatures, Kaj's frame) come out of the packet itself,
/// at the contract's offsets.
fn wanted(kind: amp.PacketType, p: []const u8) amp.Payload {
    return switch (kind) {
        .hello => .{ .hello = .{
            .key = p[16..][0..32],
            .ts_ms = 1766690000123,
            .nonce = &nonce,
            .signed = p[16..][0..56],
            .sig = p[72..][0..64],
            .inbox_rev = 77,
            .pane = 3,
            .pane_gen = 1 << 40,
        } },
        .welcome => .{ .welcome = .{
            .key = p[16..][0..32],
            .conn = conn,
            .nonce = &nonce,
            .signed = p[16..][0..56],
            .sig = p[72..][0..64],
            .server_ms = 1766690000456,
        } },
        .ping => .{ .ping = 123456789 },
        .pong => .{ .pong = 123456789 },
        .term_input => .{ .term_input = .{ .pane = 81, .seq = 1, .flags = 1, .bytes = "ls\r" } },
        .term_ack => .{ .term_ack = .{ .pane = 81, .gen = 99 } },
        .term_delta => .{ .term_delta = .{ .applied = 5, .frame = p[20..] } },
        .term_delta_frag => .{ .term_delta_frag = .{ .gen = 99, .idx = 1, .total = 3, .chunk = &.{ 1, 2, 3 } } },
        .term_sub => .{ .term_sub = .{ .pane = 81, .keyframe = true } },
        .stream_data => .{ .stream_data = .{ .stream = 1, .off = amp.max_segment, .bytes = "\x31\x02\x09\x00\x02\x00\x00\x00{}" } },
        .stream_ack => .{ .stream_ack = .{ .stream = 3, .cum = 4096, .sack = 0x8000000000000005 } },
    };
}

test "every packet type has the contract's bytes, and its signatures hold" {
    var arena: std.heap.ArenaAllocator = .init(gpa);
    defer arena.deinit();
    var met: std.EnumSet(amp.PacketType) = .{};
    for ((try load(arena.allocator())).packets) |g| {
        errdefer std.debug.print("packet {s}\n", .{g.name});
        const bytes = try unhex(arena.allocator(), g.hex);
        const kind: amp.PacketType = @enumFromInt(g.type);
        const want: amp.Packet = .{ .conn = conn, .seq = 42, .payload = wanted(kind, bytes) };
        var buf: [amp.max_packet]u8 = undefined;
        try std.testing.expectEqualSlices(u8, bytes, amp.encode(&buf, want));
        const got = try amp.decode(bytes);
        try std.testing.expectEqualDeep(want, got);
        switch (got.payload) {
            inline .hello, .welcome => |h| try std.testing.expect(peer.verify(h.key, h.sig, h.signed)),
            else => {},
        }
        met.insert(kind);
    }
    try std.testing.expectEqual(@TypeOf(met).len, met.count());
}

test "packets the contract drops do not decode" {
    var arena: std.heap.ArenaAllocator = .init(gpa);
    defer arena.deinit();
    const dropped = (try load(arena.allocator())).dropped;
    try std.testing.expect(dropped.len > 0);
    for (dropped) |hex| try std.testing.expectError(error.BadValue, amp.decode(try unhex(arena.allocator(), hex)));
}

test "application frames unpack to the contract's bodies" {
    var arena: std.heap.ArenaAllocator = .init(gpa);
    defer arena.deinit();
    for ((try load(arena.allocator())).frames) |g| {
        errdefer std.debug.print("frame {s}\n", .{g.name});
        const bytes = try unhex(arena.allocator(), g.hex);
        const body = try unhex(arena.allocator(), g.body);
        const msg: amp.Msg = @enumFromInt(g.type);
        try std.testing.expectEqualSlices(u8, bytes[0..amp.Frame.head_len], &amp.Frame.head(msg, g.flags, g.req, bytes.len - amp.Frame.head_len));
        var link: Link = .{ .gpa = gpa };
        defer link.deinit();
        try link.onData(.{ .stream = 1, .off = 0, .bytes = bytes });
        const f = (try link.receive(1)).?;
        defer gpa.free(f.body);
        try std.testing.expectEqualDeep(amp.Frame{ .msg = msg, .flags = g.flags & ~amp.flag_lz4, .req = g.req, .body = body }, f);
    }
}

test "a SACK bit covers the contract's stride" {
    var arena: std.heap.ArenaAllocator = .init(gpa);
    defer arena.deinit();
    for ((try load(arena.allocator())).acks) |g| {
        var link: Link = .{ .gpa = gpa };
        defer link.deinit();
        for (g.arrivals) |a| try link.onData(.{ .stream = 2, .off = a[0], .bytes = try arena.allocator().alloc(u8, a[1]) });
        const want: amp.Ack = .{ .stream = 2, .cum = g.cum, .sack = try std.fmt.parseInt(u64, g.sack, 16) };
        try std.testing.expectEqualDeep(amp.Payload{ .stream_ack = want }, link.poll(0).?);
    }
}

test "the phone's approval of a challenge is taken" {
    var arena: std.heap.ArenaAllocator = .init(gpa);
    defer arena.deinit();
    const g = (try load(arena.allocator())).biogate;
    try std.testing.expectEqualSlices(u8, try unhex(arena.allocator(), g.signed), try biogate.signedBytes(arena.allocator(), g.challenge, true));
    var held: biogate.Challenges = .{};
    defer held.deinit(gpa);
    try held.add(gpa, try std.json.Stringify.valueAlloc(arena.allocator(), g.challenge, .{}));
    const answer = try std.json.Stringify.valueAlloc(arena.allocator(), g.answer, .{});
    const key = (try unhex(arena.allocator(), g.key))[0..32].*;
    const passed = try held.judge(gpa, key, g.challenge.expires - 1, answer);
    defer gpa.free(passed);
    try std.testing.expectEqualStrings(answer, passed);
}
