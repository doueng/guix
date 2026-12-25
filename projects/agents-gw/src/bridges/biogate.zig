//! The sudo requests shown to the phones, and whether an approval was signed for
//! exactly one of them.
const std = @import("std");
const amp = @import("../amp.zig");
const verify = @import("../peer.zig").verify;

const Allocator = std.mem.Allocator;

pub const Challenge = struct {
    id: []const u8,
    command: []const u8,
    nonce: []const u8,
    host: []const u8,
    /// Wall clock, ms.
    expires: u64,
};

const options: std.json.ParseOptions = .{ .ignore_unknown_fields = true, .allocate = .alloc_always };

const Held = struct {
    parsed: std.json.Parsed(Challenge),
    body: []u8,
    /// Which phones were shown it, one bit each.
    told: u64 = 0,
};

pub const Challenges = struct {
    held: std.ArrayList(Held) = .empty,

    pub fn deinit(c: *Challenges, gpa: Allocator) void {
        while (c.held.items.len > 0) c.drop(gpa, 0);
        c.held.deinit(gpa);
    }

    fn drop(c: *Challenges, gpa: Allocator, at: usize) void {
        const h = c.held.orderedRemove(at);
        h.parsed.deinit();
        gpa.free(h.body);
    }

    pub fn add(c: *Challenges, gpa: Allocator, body: []const u8) !void {
        const parsed = try std.json.parseFromSlice(Challenge, gpa, body, options);
        errdefer parsed.deinit();
        const kept = try gpa.dupe(u8, body);
        errdefer gpa.free(kept);
        if (c.held.items.len == 8) c.drop(gpa, 0);
        try c.held.append(gpa, .{ .parsed = parsed, .body = kept });
    }

    /// The phone lost its state and must be shown them again.
    pub fn forget(c: *Challenges, phone: u8) void {
        for (c.held.items) |*h| h.told &= ~(@as(u64, 1) << @intCast(phone));
    }

    pub fn untold(c: *Challenges, phone: u8, now_ms: u64) ?[]const u8 {
        const bit = @as(u64, 1) << @intCast(phone);
        for (c.held.items) |*h| {
            if (h.told & bit != 0 or now_ms >= h.parsed.value.expires) continue;
            h.told |= bit;
            return h.body;
        }
        return null;
    }

    /// The answer to pass on, when the phone may give it. An approval is good
    /// once, for the command that was shown, and only with the approval key. A
    /// denial needs no more than the session.
    pub fn judge(c: *Challenges, gpa: Allocator, key: ?[32]u8, now_ms: u64, body: []const u8) ![]u8 {
        const Answer = struct { id: []const u8, approve: bool, signature: []const u8 = "" };
        const parsed = try std.json.parseFromSlice(Answer, gpa, body, options);
        defer parsed.deinit();
        const a = parsed.value;
        const at = for (c.held.items, 0..) |h, at| {
            if (std.mem.eql(u8, h.parsed.value.id, a.id)) break at;
        } else return error.Expired;
        const ch = c.held.items[at].parsed.value;
        if (now_ms >= ch.expires) return error.Expired;
        if (a.approve) {
            const k = key orelse return error.NoKey;
            var sig: [64]u8 = undefined;
            if (a.signature.len != 128) return error.Unsigned;
            _ = std.fmt.hexToBytes(&sig, a.signature) catch return error.Unsigned;
            const signed = try signedBytes(gpa, ch, true);
            defer gpa.free(signed);
            if (!verify(&k, &sig, signed)) return error.Unsigned;
        }
        const out = try std.json.Stringify.valueAlloc(gpa, .{ .id = a.id, .approve = a.approve, .signature = a.signature }, .{});
        c.drop(gpa, at);
        return out;
    }
};

/// What the phone signs: each field behind its length, so no two requests give
/// the same bytes.
pub fn signedBytes(gpa: Allocator, c: Challenge, approve: bool) ![]u8 {
    const fields = [_][]const u8{ "agents-biogate-v1", if (approve) "approve" else "deny", c.id, c.nonce, c.host, c.command };
    var out: std.ArrayList(u8) = .empty;
    errdefer out.deinit(gpa);
    for (fields) |f| {
        var len: [4]u8 = undefined;
        std.mem.writeInt(u32, &len, @intCast(f.len), .little);
        try out.appendSlice(gpa, &len);
        try out.appendSlice(gpa, f);
    }
    return out.toOwnedSlice(gpa);
}
