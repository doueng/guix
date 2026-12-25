const std = @import("std");
const linux = std.os.linux;
const proto = @import("sgtg2");
const sgtg2 = @import("sgtg2.zig");

/// A Kaj or segel built before the input wake fd never signals, so its rings are looked at on
/// this period instead.
pub const poll_ms: i64 = 16;

pub const Wait = struct { fd: i32, ms: i64 };

/// One fd that is readable when the terminal, an input ring or a resize has something for Tern.
pub const InputWait = struct {
    ep: i32 = -1,
    bell: i32 = -1,

    pub fn plan(self: *InputWait, tty: i32, surfaces: []const *sgtg2.Backend, left_ms: i64) Wait {
        for (surfaces) |b| {
            if (b.active) break;
        } else return .{ .fd = tty, .ms = left_ms };
        const slow: i64 = if (left_ms < 0) poll_ms else @min(left_ms, poll_ms);
        if (self.ep < 0 and !self.open(tty)) return .{ .fd = tty, .ms = slow };
        var all_wake = true;
        for (surfaces) |b| {
            if (!b.active) continue;
            if (b.watched_by < 0 and b.input_wake_fd >= 0 and add(self.ep, b.input_wake_fd)) b.watched_by = self.ep;
            const ring = b.input_ring orelse continue;
            if (b.watched_by < 0 or !ring.wakesConsumer()) all_wake = false;
        }
        return .{ .fd = self.ep, .ms = if (all_wake) left_ms else slow };
    }

    /// Takes the signals, so call it before reading the rings: an event pushed after that
    /// signals again.
    pub fn drain(self: *InputWait, surfaces: []const *sgtg2.Backend) bool {
        var rang = self.bell >= 0 and proto.drainWake(self.bell) > 0;
        for (surfaces) |b| {
            if (b.input_wake_fd >= 0 and proto.drainWake(b.input_wake_fd) > 0) rang = true;
        }
        return rang;
    }

    /// Called from the SIGWINCH handler.
    pub fn ringBell(self: *const InputWait) void {
        if (self.bell >= 0) proto.signalWake(self.bell);
    }

    fn open(self: *InputWait, tty: i32) bool {
        const rc: isize = @bitCast(linux.epoll_create1(linux.EPOLL.CLOEXEC));
        if (rc < 0) return false;
        const ep: i32 = @intCast(rc);
        const bell = proto.createWakeEventfd() catch {
            _ = linux.close(ep);
            return false;
        };
        if (!add(ep, bell) or !add(ep, tty)) {
            _ = linux.close(bell);
            _ = linux.close(ep);
            return false;
        }
        self.* = .{ .ep = ep, .bell = bell };
        return true;
    }

    pub fn close(self: *InputWait) void {
        if (self.ep >= 0) _ = linux.close(self.ep);
        if (self.bell >= 0) _ = linux.close(self.bell);
        self.* = .{};
    }
};

fn add(ep: i32, fd: i32) bool {
    var ev: linux.epoll_event = .{ .events = linux.EPOLL.IN, .data = .{ .fd = fd } };
    return linux.errno(linux.epoll_ctl(ep, linux.EPOLL.CTL_ADD, fd, &ev)) == .SUCCESS;
}

pub var global: InputWait = .{};

const test_seed = @import("../core/test_seed.zig");

fn readable(fd: i32, ms: i32) bool {
    var p = [_]linux.pollfd{.{ .fd = fd, .events = linux.POLL.IN, .revents = 0 }};
    return linux.poll(&p, 1, ms) == 1;
}

/// The far end of a Tern surface: Kaj (native_bind) or segel (attach_surface), holding its own
/// copies of the ring and the wake fd as the real one does.
const Producer = struct {
    sock: i32,
    fds: [proto.MAX_CTRL_FDS]i32,
    ring: *proto.InputRing,

    fn attach(b: *sgtg2.Backend, via_kaj: bool) !Producer {
        var sv: [2]i32 = undefined;
        try std.testing.expectEqual(@as(usize, 0), linux.socketpair(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.CLOEXEC, 0, &sv));
        try std.testing.expect(b.attachSocket(sv[0], via_kaj));
        var buf: [256]u8 = undefined;
        var fds: [proto.MAX_CTRL_FDS]i32 = @splat(-1);
        const msg = try proto.recvMsgWithFds(sv[1], &buf, &fds);
        try std.testing.expectEqual(@as(usize, 4), msg.fd_count);
        return .{ .sock = sv[1], .fds = fds, .ring = try proto.mmapInputRing(fds[2], true) };
    }

    fn close(self: *Producer) void {
        proto.munmapInputRing(self.ring);
        for (self.fds) |fd| _ = linux.close(fd);
        _ = linux.close(self.sock);
    }
};

test "property: Tern blocks without a timer only when every event will wake it, and sleeps once the rings are empty" {
    const seed = test_seed.get(0x978);
    errdefer test_seed.report(seed);
    var prng = std.Random.DefaultPrng.init(seed);
    const r = prng.random();
    var reached = std.EnumSet(enum { blocked, polled, idle, two_surfaces, detached, tty, bell, unsignalled }).empty;

    for (0..test_seed.scale(60)) |_| {
        const tty = try proto.createWakeEventfd();
        defer _ = linux.close(tty);
        var w: InputWait = .{};
        defer w.close();
        var a: sgtg2.Backend = .{};
        var b: sgtg2.Backend = .{};
        const surfaces = [_]*sgtg2.Backend{ &a, &b };
        var far = [_]?Producer{ null, null };
        defer for (surfaces, &far) |s, *f| {
            s.deinit();
            if (f.*) |*p| p.close();
        };
        var on = [_]bool{ false, false };
        var queued = [_]usize{ 0, 0 };
        var typed = false;

        for (0..60) |_| {
            const i = r.uintLessThan(usize, 2);
            switch (r.uintLessThan(u8, 12)) {
                0, 1 => if (far[i] == null) {
                    far[i] = try Producer.attach(surfaces[i], r.boolean());
                    on[i] = false;
                    queued[i] = 0;
                },
                2 => if (far[i]) |*p| {
                    // Tern leaves first and the far end still holds the fds.
                    surfaces[i].deinit();
                    proto.signalWake(p.fds[3]);
                    p.close();
                    far[i] = null;
                    queued[i] = 0;
                    reached.insert(.detached);
                },
                3, 4, 5 => if (far[i]) |p| {
                    on[i] = r.uintLessThan(u8, 4) != 0;
                    p.ring.setWakes(p.fds[3], on[i]);
                },
                6, 7, 8 => if (far[i]) |p| {
                    if (p.ring.pushWaking(if (on[i]) p.fds[3] else -1, .{ .keycode = 7 })) queued[i] += 1;
                },
                9 => if (!typed) {
                    proto.signalWake(tty);
                    typed = true;
                    reached.insert(.tty);
                },
                10 => if (w.bell >= 0) {
                    w.ringBell();
                    try std.testing.expect(readable(w.ep, 0));
                    reached.insert(.bell);
                },
                else => {},
            }

            const left: i64 = if (r.boolean()) -1 else r.uintLessThan(u16, 5000);
            const wait = w.plan(tty, &surfaces, left);
            const live = far[0] != null or far[1] != null;
            const promised = for (far, on) |f, o| {
                if (f != null and !o) break false;
            } else true;
            if (far[0] != null and far[1] != null) reached.insert(.two_surfaces);
            if (promised) {
                try std.testing.expectEqual(left, wait.ms);
                if (live) reached.insert(.blocked);
            } else {
                try std.testing.expect(wait.ms >= 0 and wait.ms <= poll_ms);
                reached.insert(.polled);
                if (queued[0] + queued[1] > 0 and !readable(wait.fd, 0)) reached.insert(.unsignalled);
            }
            if (typed) try std.testing.expect(readable(wait.fd, 0));
            if (promised and queued[0] + queued[1] > 0) try std.testing.expect(readable(wait.fd, 0));

            if (r.uintLessThan(u8, 3) == 0) {
                _ = w.drain(&surfaces);
                for (surfaces, &queued) |s, *q| {
                    while (s.pollInput()) |ev| {
                        try std.testing.expectEqual(@as(u32, 7), ev.keycode);
                        q.* -= 1;
                    }
                    try std.testing.expectEqual(@as(usize, 0), q.*);
                }
                if (typed) _ = proto.drainWake(tty);
                typed = false;
                try std.testing.expect(!readable(w.plan(tty, &surfaces, -1).fd, 0));
                if (live) reached.insert(.idle);
            }
        }
    }
    try std.testing.expectEqual(@TypeOf(reached).full, reached);
}

test "property: a consumer that blocks on the fd takes every event of a producer on another thread" {
    const seed = test_seed.get(0x979);
    errdefer test_seed.report(seed);
    var prng = std.Random.DefaultPrng.init(seed);
    const total: u32 = @intCast(test_seed.scale(20_000));

    const tty = try proto.createWakeEventfd();
    defer _ = linux.close(tty);
    var w: InputWait = .{};
    defer w.close();
    var b: sgtg2.Backend = .{};
    defer b.deinit();
    const surfaces = [_]*sgtg2.Backend{&b};
    var far = try Producer.attach(&b, true);
    defer far.close();
    far.ring.setWakes(far.fds[3], true);

    const thread = try std.Thread.spawn(.{}, struct {
        fn run(p: *const Producer, n: u32, s: u64) void {
            var rng = std.Random.DefaultPrng.init(s);
            var i: u32 = 0;
            while (i < n) {
                if (p.ring.pushWaking(p.fds[3], .{ .keycode = i })) i += 1 else _ = linux.sched_yield();
                if (rng.random().uintLessThan(u8, 8) == 0) _ = linux.sched_yield();
            }
        }
    }.run, .{ &far, total, prng.random().int(u64) });
    defer thread.join();

    var want: u32 = 0;
    var waits: u32 = 0;
    while (want < total) : (waits += 1) {
        const wait = w.plan(tty, &surfaces, -1);
        try std.testing.expectEqual(@as(i64, -1), wait.ms);
        // Ten seconds stands for forever: only a lost wake can last that long.
        if (!readable(wait.fd, 10_000)) return error.LostWake;
        _ = w.drain(&surfaces);
        while (b.pollInput()) |ev| : (want += 1) try std.testing.expectEqual(want, ev.keycode);
    }
    try std.testing.expect(waits > 1);
}
