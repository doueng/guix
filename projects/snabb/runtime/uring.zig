const std = @import("std");
const linux = std.os.linux;
const sys = @import("sys");
const limits = @import("limits.zig");
const build_options = @import("build_options");

pub const Kind = enum(u8) {
    none = 0,
    fiber = 1,
    pump_read = 2,
    pump_write = 3,
    pump_poll = 4,
    watch = 5,
    cancel = 6,
    fiber_io = 7,
};

pub const Token = packed struct(u64) {
    kind: Kind = .none,
    idx: u16 = 0,
    gen: u32 = 0,
    _pad: u8 = 0,

    pub fn toU64(t: Token) u64 {
        return @bitCast(t);
    }
    pub fn fromU64(v: u64) Token {
        return @bitCast(v);
    }
};

comptime {
    std.debug.assert(@sizeOf(Token) == @sizeOf(u64));
    std.debug.assert(limits.fibers_max <= std.math.maxInt(u16));
    std.debug.assert(limits.pumps_max <= std.math.maxInt(u16));
    std.debug.assert(limits.watch_fds_max <= std.math.maxInt(u16));
}

pub var ready: bool = false;
pub var ring: linux.IoUring = undefined;

pub fn init() void {
    if (ready) return;
    if (sys.getenv("FBB_NO_URING") != null) return;
    ring = initRing(limits.uring_sq_entries, limits.uring_cq_entries) catch return;
    ready = true;
}

pub fn initRing(sq_entries: u16, cq_entries: u32) !linux.IoUring {
    std.debug.assert(sq_entries > 0 and cq_entries >= sq_entries);
    var p = std.mem.zeroInit(linux.io_uring_params, .{
        .flags = linux.IORING_SETUP_CQSIZE |
            linux.IORING_SETUP_SINGLE_ISSUER |
            linux.IORING_SETUP_DEFER_TASKRUN |
            linux.IORING_SETUP_SUBMIT_ALL,
        .cq_entries = cq_entries,
    });
    var r = linux.IoUring.init_params(sq_entries, &p) catch |e| switch (e) {
        error.ArgumentsInvalid => blk: {
            var p2 = std.mem.zeroInit(linux.io_uring_params, .{
                .flags = linux.IORING_SETUP_CQSIZE,
                .cq_entries = cq_entries,
            });
            break :blk try (linux.IoUring.init_params(sq_entries, &p2) catch linux.IoUring.init(sq_entries, 0));
        },
        else => return e,
    };
    if ((r.features & linux.IORING_FEAT_EXT_ARG) == 0) {
        r.deinit();
        return error.NotSupported;
    }
    return r;
}

pub fn getSqe() !*linux.io_uring_sqe {
    std.debug.assert(ready);
    return ring.get_sqe() catch |e| switch (e) {
        error.SubmissionQueueFull => {
            _ = try ring.submit();
            return try ring.get_sqe();
        },
    };
}

pub fn needsGetEvents(r: *linux.IoUring) bool {
    const IORING_SQ_TASKRUN: u32 = 1 << 2;
    const flags = @atomicLoad(u32, r.sq.flags, .acquire);
    return (flags & (linux.IORING_SQ_CQ_OVERFLOW | IORING_SQ_TASKRUN)) != 0;
}

var sim_enters: u32 = 0;

/// Only the test build has this: the kernel's failures cannot be brought on
/// from outside. FBB_SIM_URING_FAULTS is `first:count:errno,...`, over the
/// calls that reach the kernel, counted from 0.
fn simFault() ?linux.E {
    if (comptime !build_options.sim) return null;
    const plan = sys.getenv("FBB_SIM_URING_FAULTS") orelse return null;
    const at = sim_enters;
    sim_enters +%= 1;
    var bursts = std.mem.tokenizeScalar(u8, plan, ',');
    while (bursts.next()) |b| {
        var part = std.mem.splitScalar(u8, b, ':');
        const first = std.fmt.parseInt(u32, part.first(), 10) catch @panic("FBB_SIM_URING_FAULTS: bad first");
        const count = std.fmt.parseInt(u32, part.next() orelse "", 10) catch @panic("FBB_SIM_URING_FAULTS: bad count");
        const errno = std.fmt.parseInt(u16, part.next() orelse "", 10) catch @panic("FBB_SIM_URING_FAULTS: bad errno");
        if (at >= first and at - first < count) return @fromBackingInt(errno);
    }
    return null;
}

const IORING_ENTER_NO_IOWAIT: u32 = 1 << 7;
const IORING_FEAT_NO_IOWAIT: u32 = 1 << 17;

pub fn enterRing(r: *linux.IoUring, min_complete: u32, timeout_ns: i64) !void {
    const to_submit = r.flush_sq();
    const need_events = needsGetEvents(r);
    if (to_submit == 0 and min_complete == 0 and !need_events) return;

    var flags: u32 = if (min_complete > 0 or timeout_ns == 0 or need_events)
        linux.IORING_ENTER_GETEVENTS
    else
        0;
    if ((flags & linux.IORING_ENTER_GETEVENTS) != 0 and (r.features & IORING_FEAT_NO_IOWAIT) != 0)
        flags |= IORING_ENTER_NO_IOWAIT;

    if (simFault()) |e| return enterError(e);
    const rc = if (min_complete > 0 and timeout_ns > 0) blk: {
        flags |= linux.IORING_ENTER_EXT_ARG;
        const ts = linux.kernel_timespec{
            .sec = @intCast(@divTrunc(timeout_ns, std.time.ns_per_s)),
            .nsec = @intCast(@rem(timeout_ns, std.time.ns_per_s)),
        };
        var arg: linux.io_uring_getevents_arg = .{
            .sigmask = 0,
            .sigmask_sz = 0,
            .pad = 0,
            .ts = @intFromPtr(&ts),
        };
        break :blk linux.syscall6(
            .io_uring_enter,
            @as(usize, @bitCast(@as(isize, r.fd))),
            to_submit,
            min_complete,
            flags,
            @intFromPtr(&arg),
            @sizeOf(linux.io_uring_getevents_arg),
        );
    } else linux.io_uring_enter(r.fd, to_submit, min_complete, flags, null);

    return enterError(linux.errno(rc));
}

fn enterError(e: linux.E) !void {
    switch (e) {
        .SUCCESS, .TIME, .INTR => return,
        .AGAIN, .BUSY => return error.SystemResources,
        else => return error.IoUringEnterFailed,
    }
}

pub fn enter(min_complete: u32, timeout_ns: i64) !void {
    std.debug.assert(ready);
    return enterRing(&ring, min_complete, timeout_ns);
}

pub fn flush() void {
    if (!ready) return;
    enter(0, 0) catch {};
}

pub fn cancel(target_user_data: u64) bool {
    if (!ready) return false;
    const sqe = getSqe() catch return false;
    sqe.prep_cancel(target_user_data, 0);
    sqe.user_data = (Token{ .kind = .cancel }).toU64();
    return true;
}

test "uring proactive pipe read/write" {
    var r = try initRing(32, 64);
    defer r.deinit();

    var p: [2]linux.fd_t = undefined;
    try std.testing.expectEqual(linux.E.SUCCESS, linux.errno(linux.pipe2(&p, .{ .CLOEXEC = true })));
    defer {
        _ = linux.close(p[0]);
        _ = linux.close(p[1]);
    }

    const msg = "snabb-uring";
    var buf: [32]u8 = undefined;
    const sqe_r = try r.get_sqe();
    sqe_r.prep_read(p[0], &buf, std.math.maxInt(u64));
    sqe_r.user_data = (Token{ .kind = .pump_read, .idx = 1, .gen = 7 }).toU64();

    const sqe_w = try r.get_sqe();
    sqe_w.prep_write(p[1], msg, std.math.maxInt(u64));
    sqe_w.user_data = (Token{ .kind = .pump_write, .idx = 2, .gen = 9 }).toU64();

    _ = try r.submit_and_wait(2);
    var cqes: [4]linux.io_uring_cqe = undefined;
    const n = try r.copy_cqes(&cqes, 0);
    try std.testing.expectEqual(@as(u32, 2), n);

    var saw_read = false;
    var saw_write = false;
    for (cqes[0..n]) |cqe| {
        const tok = Token.fromU64(cqe.user_data);
        try std.testing.expectEqual(@as(i32, msg.len), cqe.res);
        if (tok.kind == .pump_read) {
            try std.testing.expectEqual(@as(u16, 1), tok.idx);
            try std.testing.expectEqual(@as(u32, 7), tok.gen);
            try std.testing.expectEqualStrings(msg, buf[0..@intCast(cqe.res)]);
            saw_read = true;
        } else if (tok.kind == .pump_write) {
            try std.testing.expectEqual(@as(u16, 2), tok.idx);
            try std.testing.expectEqual(@as(u32, 9), tok.gen);
            saw_write = true;
        }
    }
    try std.testing.expect(saw_read and saw_write);
}

test "uring poll_add, cancel, and ext-arg timeout" {
    var r = try initRing(16, 64);
    defer r.deinit();

    var p: [2]linux.fd_t = undefined;
    try std.testing.expectEqual(linux.E.SUCCESS, linux.errno(linux.pipe2(&p, .{ .CLOEXEC = true })));
    defer {
        _ = linux.close(p[0]);
        _ = linux.close(p[1]);
    }

    const poll_tok = (Token{ .kind = .fiber, .idx = 3, .gen = 11 }).toU64();
    const sqe_p = try r.get_sqe();
    sqe_p.prep_poll_add(p[0], std.posix.POLL.IN);
    sqe_p.user_data = poll_tok;

    try enterRing(&r, 1, 5 * std.time.ns_per_ms);
    try std.testing.expectEqual(@as(u32, 0), r.cq_ready());

    const sqe_c = try r.get_sqe();
    sqe_c.prep_cancel(poll_tok, 0);
    sqe_c.user_data = (Token{ .kind = .cancel }).toU64();

    try enterRing(&r, 2, 100 * std.time.ns_per_ms);
    var cqes: [8]linux.io_uring_cqe = undefined;
    const n = try r.copy_cqes(&cqes, 0);
    try std.testing.expectEqual(@as(u32, 2), n);

    var saw_canceled = false;
    var saw_cancel_ack = false;
    for (cqes[0..n]) |cqe| {
        const tok = Token.fromU64(cqe.user_data);
        if (tok.kind == .fiber) {
            try std.testing.expectEqual(-@as(i32, @backingInt(linux.E.CANCELED)), cqe.res);
            saw_canceled = true;
        } else if (tok.kind == .cancel) {
            try std.testing.expectEqual(@as(i32, 0), cqe.res);
            saw_cancel_ack = true;
        }
    }
    try std.testing.expect(saw_canceled and saw_cancel_ack);
}

test "uring proactive read cancel delivers CQE before buffer reuse" {
    var r = try initRing(16, 64);
    defer r.deinit();

    var p: [2]linux.fd_t = undefined;
    try std.testing.expectEqual(linux.E.SUCCESS, linux.errno(linux.pipe2(&p, .{ .CLOEXEC = true })));
    defer {
        _ = linux.close(p[0]);
        _ = linux.close(p[1]);
    }

    var buf: [16]u8 = undefined;
    const read_tok = (Token{ .kind = .fiber_io, .idx = 5, .gen = 2 }).toU64();
    const sqe_r = try r.get_sqe();
    sqe_r.prep_read(p[0], &buf, std.math.maxInt(u64));
    sqe_r.user_data = read_tok;
    try enterRing(&r, 0, 0);

    const sqe_c = try r.get_sqe();
    sqe_c.prep_cancel(read_tok, 0);
    sqe_c.user_data = (Token{ .kind = .cancel }).toU64();
    try enterRing(&r, 2, 100 * std.time.ns_per_ms);

    var cqes: [4]linux.io_uring_cqe = undefined;
    const n = try r.copy_cqes(&cqes, 0);
    try std.testing.expectEqual(@as(u32, 2), n);
    var saw_io = false;
    for (cqes[0..n]) |cqe| {
        const tok = Token.fromU64(cqe.user_data);
        if (tok.kind == .fiber_io) {
            try std.testing.expectEqual(-@as(i32, @backingInt(linux.E.CANCELED)), cqe.res);
            saw_io = true;
        }
    }
    try std.testing.expect(saw_io);
}
