//! Whatever a phone misses while silent, congested or without a helper, it ends
//! with the laptop's latest inbox. The helper and the phone are models that take
//! frames as helper.clj and the app do: a patch that skips a revision is worth
//! nothing, and an older snapshot would show.
const std = @import("std");
const Follows = @import("follow.zig").Follows;

const gpa = std.testing.allocator;
const seeds = 2000;
/// How many frames wait for a phone before the next is refused.
const room = 3;

const Frame = union(enum) {
    snapshot: u64,
    patch: struct { from: u64, rev: u64 },
};

const Reach = struct {
    missed_silent: u64 = 0,
    missed_congested: u64 = 0,
    woke_without_hello: u64 = 0,
    resumed_behind: u64 = 0,
    resumed_current: u64 = 0,
    died_with_debt_in_pipe: u64 = 0,
    helper_replaced: u64 = 0,
    cold_starts: u64 = 0,
    failed_reads: u64 = 0,
};

const World = struct {
    follows: Follows = .{},
    /// The revision utkik holds.
    truth: u64 = 1,
    helper: ?struct { rev: u64 = 0, following: bool = false, owes: bool = false } = null,
    /// `since` of each request on its way to the helper.
    pipe: std.ArrayList(u64) = .empty,
    to_phone: std.ArrayList(Frame) = .empty,
    live: bool = true,
    phone: u64 = 0,
    reach: *Reach,

    fn push(w: *World, f: Frame) !void {
        if (!w.live) {
            w.reach.missed_silent += 1;
            return w.follows.missed(.inbox_patch);
        }
        if (w.to_phone.items.len == room) {
            w.reach.missed_congested += 1;
            return w.follows.missed(.inbox_patch);
        }
        try w.to_phone.append(gpa, f);
    }

    fn helperReads(w: *World) !void {
        const h = &(w.helper orelse return);
        while (w.pipe.items.len > 0) {
            const since = w.pipe.orderedRemove(0);
            h.following = true;
            if (h.rev == 0 or since != h.rev) h.owes = true;
        }
        if (!h.following) return;
        const old = h.rev;
        h.rev = w.truth;
        if (h.owes) {
            h.owes = false;
            try w.push(.{ .snapshot = h.rev });
        } else if (old != h.rev) try w.push(.{ .patch = .{ .from = old, .rev = h.rev } });
    }

    fn catchUp(w: *World) !void {
        if (w.helper == null or !w.live) return;
        var buf: [40]u8 = undefined;
        while (w.follows.next(&buf, @splat(w.to_phone.items.len))) |ask| {
            const body = try std.json.parseFromSlice(struct { since: u64 }, gpa, ask.body, .{});
            defer body.deinit();
            try w.pipe.append(gpa, body.value.since);
        }
    }

    fn phoneReads(w: *World) void {
        if (!w.live or w.to_phone.items.len == 0) return;
        switch (w.to_phone.orderedRemove(0)) {
            .snapshot => |rev| w.phone = rev,
            .patch => |p| if (p.from <= w.phone) {
                w.phone = @max(w.phone, p.rev);
            },
        }
    }

    fn startHelper(w: *World) void {
        if (w.helper != null) return;
        w.helper = .{};
        w.follows.newHelper();
    }

    fn step(w: *World, random: std.Random, weights: [8]u8) !void {
        switch (random.weightedIndex(u8, &weights)) {
            0 => w.truth += 1,
            1 => if (random.boolean()) try w.helperReads() else {
                w.reach.failed_reads += 1;
            },
            2 => w.phoneReads(),
            3 => w.live = false,
            4 => if (!w.live) {
                w.live = true;
                w.reach.woke_without_hello += 1;
            },
            5 => {
                w.live = true;
                if (w.phone < w.truth) w.reach.resumed_behind += 1 else w.reach.resumed_current += 1;
                w.follows.resumed(w.phone);
            },
            6 => if (w.helper != null) {
                if (w.pipe.items.len > 0) w.reach.died_with_debt_in_pipe += 1;
                w.reach.helper_replaced += 1;
                w.helper = null;
                w.pipe.clearRetainingCapacity();
            } else w.startHelper(),
            7 => {
                w.reach.cold_starts += 1;
                try w.coldStart();
            },
            else => unreachable,
        }
        try w.catchUp();
    }

    /// The app was killed, and its new session asks for the inbox.
    fn coldStart(w: *World) !void {
        w.live = true;
        w.phone = 0;
        w.to_phone.clearRetainingCapacity();
        w.follows.forget(gpa);
        try w.follows.asks(gpa, .inbox_sub, "{}");
        // Its answer is an error when the helper is gone, else a snapshot.
        const h = &(w.helper orelse return w.follows.missed(.inbox_sub));
        h.following = true;
        if (h.rev == 0) h.rev = w.truth;
        try w.push(.{ .snapshot = h.rev });
    }

    fn deinit(w: *World) void {
        w.follows.forget(gpa);
        w.pipe.deinit(gpa);
        w.to_phone.deinit(gpa);
    }
};

test "a phone that follows the inbox ends with the latest one" {
    var reach: Reach = .{};
    for (0..seeds) |seed| {
        errdefer std.debug.print("follow seed {d}\n", .{seed});
        var rng: std.Random.DefaultPrng = .init(seed);
        const random = rng.random();
        var w: World = .{ .reach = &reach };
        defer w.deinit();
        w.startHelper();
        try w.coldStart();
        var weights: [8]u8 = undefined;
        // Changes and reads often, the rest in some seeds only.
        for (&weights, 0..) |*x, i| x.* = if (i < 2) 30 else random.uintLessThan(u8, 3) * 10;
        for (0..random.intRangeAtMost(u32, 1, 200)) |_| try w.step(random, weights);

        // Nothing changes any more, and the phone is only heard: no HELLO, no request.
        w.live = true;
        w.startHelper();
        for (0..10) |_| {
            try w.catchUp();
            try w.helperReads();
            for (0..room) |_| w.phoneReads();
        }
        try std.testing.expectEqual(w.truth, w.phone);
        // Paid once: a phone that has it all costs nothing more.
        try std.testing.expectEqual(0, w.pipe.items.len + w.to_phone.items.len);
    }
    inline for (comptime std.meta.fieldNames(Reach)) |name| {
        errdefer std.debug.print("rarely reached: {s} ({any})\n", .{ name, reach });
        try std.testing.expect(@field(reach, name) >= seeds / 10);
    }
}
