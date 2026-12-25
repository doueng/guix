//! What one phone follows. A push it cannot be given, or a new helper that knows
//! nothing of it, leaves a debt that asking the helper again pays.
const std = @import("std");
const amp = @import("amp.zig");

const Allocator = std.mem.Allocator;

/// The requests that pushes follow, and what those pushes are.
const Topic = enum {
    inbox,
    transcript,
    jj,

    fn of(msg: amp.Msg) ?Topic {
        return switch (msg) {
            .inbox_sub, .inbox_snapshot, .inbox_patch => .inbox,
            .transcript_get, .transcript_delta => .transcript,
            .jj_repos, .jj_oplog => .jj,
            else => null,
        };
    }

    fn request(t: Topic) amp.Msg {
        return switch (t) {
            .inbox => .inbox_sub,
            .transcript => .transcript_get,
            .jj => .jj_repos,
        };
    }
};

const topics = std.enums.values(Topic);

pub const Follows = struct {
    /// The last request for each; a phone shows one transcript at a time.
    asked: std.EnumArray(Topic, ?[]u8) = .initFill(null),
    owed: std.EnumSet(Topic) = .empty,
    /// The inbox the phone said it has. An old answer costs a snapshot, never a
    /// change, because revisions only rise.
    inbox_rev: u64 = 0,

    pub const Ask = struct { msg: amp.Msg, body: []const u8 };

    pub fn asks(f: *Follows, gpa: Allocator, msg: amp.Msg, body: []const u8) Allocator.Error!void {
        const t = Topic.of(msg) orelse return;
        if (t.request() != msg) return;
        const kept = try gpa.dupe(u8, body);
        if (f.asked.get(t)) |old| gpa.free(old);
        f.asked.set(t, kept);
        f.owed.remove(t);
    }

    pub fn missed(f: *Follows, msg: amp.Msg) void {
        const t = Topic.of(msg) orelse return;
        if (f.asked.get(t) != null) f.owed.insert(t);
    }

    pub fn newHelper(f: *Follows) void {
        for (topics) |t| f.missed(t.request());
    }

    pub fn resumed(f: *Follows, inbox_rev: u64) void {
        f.inbox_rev = inbox_rev;
        f.missed(.inbox_sub);
    }

    /// The next debt to ask the helper about, which it answers with pushes.
    /// `queued` is what still waits for the phone on each stream: more would only
    /// be refused again.
    pub fn next(f: *Follows, buf: *[40]u8, queued: [4]usize) ?Ask {
        for (topics) |t| {
            if (!f.owed.contains(t)) continue;
            const msg = t.request();
            if (queued[msg.stream()] != 0) continue;
            f.owed.remove(t);
            return .{ .msg = msg, .body = switch (t) {
                .inbox => std.fmt.bufPrint(buf, "{{\"since\":{d}}}", .{f.inbox_rev}) catch unreachable,
                else => f.asked.get(t).?,
            } };
        }
        return null;
    }

    pub fn forget(f: *Follows, gpa: Allocator) void {
        for (topics) |t| if (f.asked.get(t)) |body| gpa.free(body);
        f.* = .{};
    }
};
