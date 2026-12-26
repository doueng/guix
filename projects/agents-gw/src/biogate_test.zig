//! An approval passes for exactly the request it was signed for, once and in time.
//! The oracle is which one thing the seed got wrong.
const std = @import("std");
const biogate = @import("bridges/biogate.zig");
const Ed25519 = @import("peer.zig").Ed25519;

const gpa = std.testing.allocator;

const Wrong = enum { nothing, denied, bit, stranger, other_request, denial_signed, no_key, late, unknown_id, twice };

test "only a signature over the request shown approves it" {
    var rng: std.Random.DefaultPrng = .init(61);
    const r = rng.random();
    var reach: std.EnumArray(Wrong, u32) = .initFill(0);
    const stranger = try Ed25519.KeyPair.generateDeterministic(@splat(201));
    var key_pool: [16]Ed25519.KeyPair = undefined;
    for (&key_pool, 1..) |*kp, i| {
        kp.* = try Ed25519.KeyPair.generateDeterministic(@splat(@intCast(i)));
    }
    for (0..1500) |n| {
        const wrong = r.enumValue(Wrong);
        errdefer std.debug.print("case {d}: {t}\n", .{ n, wrong });
        reach.getPtr(wrong).* += 1;
        const keys = key_pool[r.uintLessThan(usize, key_pool.len)];

        var held: biogate.Challenges = .{};
        defer held.deinit(gpa);
        // Texts that share pieces, so that only field lengths tell some apart.
        var texts: [2][3][8]u8 = undefined;
        for (&texts) |*t| for (t) |*s| for (s) |*c| {
            c.* = "ab"[r.uintLessThan(usize, 2)];
        };
        var asked: [2]biogate.Challenge = undefined;
        for (&asked, &texts, [_][]const u8{ "1", "12" }) |*a, *t, id| {
            a.* = .{
                .id = id,
                .nonce = t[0][0..r.uintAtMost(usize, 8)],
                .host = t[1][0..r.uintAtMost(usize, 8)],
                .command = t[2][0..r.uintAtMost(usize, 8)],
                .expires = 1000 + r.uintLessThan(u64, 1000),
            };
            const body = try std.json.Stringify.valueAlloc(gpa, a.*, .{});
            defer gpa.free(body);
            try held.add(gpa, body);
        }
        const which = r.uintLessThan(usize, 2);
        const shown = asked[which];
        const signed = try biogate.signedBytes(gpa, if (wrong == .other_request) asked[1 - which] else shown, wrong != .denial_signed);
        defer gpa.free(signed);
        var sig = (try (if (wrong == .stranger) stranger else keys).sign(signed, null)).toBytes();
        if (wrong == .bit) sig[r.uintLessThan(usize, 64)] ^= @as(u8, 1) << r.int(u3);
        const answer = try std.json.Stringify.valueAlloc(gpa, .{
            .id = if (wrong == .unknown_id) "121" else shown.id,
            .approve = wrong != .denied,
            .signature = if (wrong == .denied) "" else &std.fmt.bytesToHex(sig, .lower),
        }, .{});
        defer gpa.free(answer);
        const now = if (wrong == .late) shown.expires + r.uintLessThan(u64, 3) else shown.expires - r.intRangeAtMost(u64, 1, 900);
        const key: ?[32]u8 = if (wrong == .no_key) null else keys.public_key.toBytes();

        const verdict = held.judge(gpa, key, now, answer);
        switch (wrong) {
            .nothing, .denied, .twice => gpa.free(try verdict),
            .bit, .stranger, .other_request, .denial_signed => try std.testing.expectError(error.Unsigned, verdict),
            .no_key => try std.testing.expectError(error.NoKey, verdict),
            .late, .unknown_id => try std.testing.expectError(error.Expired, verdict),
        }
        if (wrong == .twice) try std.testing.expectError(error.Expired, held.judge(gpa, key, now, answer));
    }
    for (reach.values) |n| try std.testing.expect(n > 50);
}
