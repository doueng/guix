//! Datagrams laid out by hand from the tables of amp1-wire-contract.md, not by
//! amp.zig. OpenSSL signed them with the keys of RFC 8032, 7.1, tests 1 and 2.
const std = @import("std");
const amp = @import("amp.zig");
const peer = @import("peer.zig");

fn hex(comptime text: []const u8) [text.len / 2]u8 {
    @setEvalBranchQuota(10_000);
    var out: [text.len / 2]u8 = undefined;
    _ = std.fmt.hexToBytes(&out, text) catch unreachable;
    return out;
}

const phone_key = hex("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a");
const laptop_key = hex("3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c");
const nonce: [16]u8 = .{ 0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15 };
const conn = 0x1122334455667788;

const hello = hex("4d410101887766554433221101000000d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511afb0c" ++
        "ee569b010000000102030405060708090a0b0c0d0e0f58e3371d7888b2d3f4c1b72006a1e8838680eb15ec65a77f49377a80" ++
        "387bf01c03fe25e0928b1086b352ec6aa93d2c942f1022f1c3eb9139fa9ea3cc022ccb002900000000000000070063000000" ++
        "00000000");
const welcome = hex("4d4101028877665544332211020000003d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c8877" ++
        "665544332211000102030405060708090a0b0c0d0e0fc3c49bb6f53c9fa700ec0ffe05d4f3a3ce05be8b8482ee6202618968" ++
        "2427cf0747762cebdde1643df23188023437b373a60252eaebfd10d36ee31a0b8fb3d108480eee569b010000");

const plain = [_]struct { amp.Payload, []const u8 }{
    .{ .{ .ping = 1000001 }, "4d41010388776655443322110300000041420f0000000000" },
    .{ .{ .pong = 1000001 }, "4d41010488776655443322110400000041420f0000000000" },
    .{ .{ .term_input = .{ .pane = 7, .seq = 258, .flags = 1, .bytes = "ls\n" } }, "4d4101108877665544332211050000000700020100000103006c730a" },
    .{ .{ .term_ack = .{ .pane = 7, .gen = 77 } }, "4d41011188776655443322110600000007004d00000000000000" },
    .{ .{ .term_delta = .{ .applied = 258, .frame = "frame" } }, "4d410112887766554433221107000000020100006672616d65" },
    .{ .{ .term_delta_frag = .{ .gen = 77, .idx = 2, .total = 3, .chunk = "piece" } }, "4d4101138877665544332211080000004d0000000000000002037069656365" },
    .{ .{ .term_sub = .{ .pane = 7, .keyframe = true } }, "4d410114887766554433221109000000070001" },
    .{ .{ .stream_data = .{ .stream = 3, .off = 65536, .bytes = "body" } }, "4d41012088776655443322110a000000030000000100000400626f6479" },
    .{ .{ .stream_ack = .{ .stream = 1, .cum = 2350, .sack = 5 } }, "4d41012188776655443322110b00000001002e0900000500000000000000" },
};

fn expectBoth(want: amp.Packet, golden: []const u8) !void {
    var buf: [amp.max_packet]u8 = undefined;
    try std.testing.expectEqualSlices(u8, golden, amp.encode(&buf, want));
    try std.testing.expectEqualDeep(want, try amp.decode(golden));
}

test "every packet type has the contract's bytes" {
    try expectBoth(.{ .conn = conn, .seq = 1, .payload = .{ .hello = .{
        .key = &phone_key,
        .ts_ms = 1766690000123,
        .nonce = &nonce,
        .signed = hello[16..][0..56],
        .sig = hello[72..][0..64],
        .inbox_rev = 41,
        .pane = 7,
        .pane_gen = 99,
    } } }, &hello);
    try expectBoth(.{ .conn = conn, .seq = 2, .payload = .{ .welcome = .{
        .key = &laptop_key,
        .conn = conn,
        .nonce = &nonce,
        .signed = welcome[16..][0..56],
        .sig = welcome[72..][0..64],
        .server_ms = 1766690000456,
    } } }, &welcome);
    inline for (plain, 3..) |row, seq| try expectBoth(.{ .conn = conn, .seq = seq, .payload = row[0] }, &hex(row[1]));
}

test "the signatures another implementation made are taken" {
    const h = (try amp.decode(&hello)).payload.hello;
    try std.testing.expect(peer.verify(h.key, h.sig, h.signed));
    const w = (try amp.decode(&welcome)).payload.welcome;
    try std.testing.expect(peer.verify(w.key, w.sig, w.signed));
}
