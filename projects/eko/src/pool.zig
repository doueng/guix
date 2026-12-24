//! A fixed pool of compute threads pinned to the M1's P-cores.
//!
//! Spawned once at startup; a parallel op hands every thread the same
//! function and an atomic task counter. Between the ops of one
//! transcription the workers spin briefly (the next op follows within
//! microseconds), then sleep on a futex, so an idle eko has no wakeups.
const std = @import("std");
const linux = std.os.linux;
const assert = std.debug.assert;
const limits = @import("limits.zig");

pub const Fn = *const fn (ctx: *const anyopaque, task: usize) void;

const n_workers = limits.threads - 1;
const spin_limit = 20_000;

gen: std.atomic.Value(u32) = .init(0),
pending: std.atomic.Value(u32) = .init(0),
next: std.atomic.Value(usize) = .init(0),
n_tasks: usize = 0,
func: Fn = undefined,
ctx: *const anyopaque = undefined,
stop: bool = false,
threads: [n_workers]std.Thread = undefined,

const Pool = @This();

fn wake(addr: *const std.atomic.Value(u32), n: u32) void {
    _ = linux.futex_3arg(&addr.raw, .{ .cmd = .WAKE, .private = true }, n);
}

fn waitWhile(addr: *const std.atomic.Value(u32), value: u32) void {
    var spins: u32 = 0;
    while (addr.load(.acquire) == value) {
        if (spins < spin_limit) {
            spins += 1;
            std.atomic.spinLoopHint();
        } else {
            _ = linux.futex_4arg(&addr.raw, .{ .cmd = .WAIT, .private = true }, value, null);
        }
    }
}

/// Pins the calling thread to one CPU.
pub fn pin(cpu: usize) void {
    var set: linux.cpu_set_t = @splat(0);
    set[cpu / @bitSizeOf(usize)] |= @as(usize, 1) << @intCast(cpu % @bitSizeOf(usize));
    linux.sched_setaffinity(0, &set) catch {};
}

pub fn start(p: *Pool) !void {
    p.* = .{};
    for (&p.threads, 0..) |*t, i| {
        t.* = try std.Thread.spawn(.{ .stack_size = 1024 * 1024 }, worker, .{ p, i });
    }
}

/// The calling thread's slot in [0, limits.threads): workers 0..n-2, and
/// the thread that calls run is the last.
pub threadlocal var slot: usize = n_workers;

fn worker(p: *Pool, index: usize) void {
    pin(limits.p_core_first + 1 + index);
    slot = index;
    var seen: u32 = 0;
    while (true) {
        waitWhile(&p.gen, seen);
        seen = p.gen.load(.acquire);
        if (p.stop) return;
        p.work();
        if (p.pending.fetchSub(1, .acq_rel) == 1) wake(&p.pending, 1);
    }
}

fn work(p: *Pool) void {
    while (true) {
        const t = p.next.fetchAdd(1, .monotonic);
        if (t >= p.n_tasks) return;
        p.func(p.ctx, t);
    }
}

/// Runs func(ctx, t) for every t in [0, n_tasks) across the pool and the
/// calling thread, returning when all are done.
pub fn run(p: *Pool, func: Fn, ctx: *const anyopaque, n_tasks: usize) void {
    assert(p.pending.load(.acquire) == 0);
    if (n_tasks == 0) return;
    if (n_tasks == 1) return func(ctx, 0);
    p.func = func;
    p.ctx = ctx;
    p.n_tasks = n_tasks;
    p.next.store(0, .monotonic);
    p.pending.store(n_workers, .release);
    _ = p.gen.fetchAdd(1, .release);
    wake(&p.gen, n_workers);
    p.work();
    while (true) {
        const left = p.pending.load(.acquire);
        if (left == 0) break;
        waitWhile(&p.pending, left);
    }
}

/// Typed convenience: calls f(ctx, task) with ctx's real type.
pub fn each(p: *Pool, comptime T: type, comptime f: fn (*const T, usize) void, ctx: *const T, n_tasks: usize) void {
    const Thunk = struct {
        fn call(c: *const anyopaque, t: usize) void {
            f(@ptrCast(@alignCast(c)), t);
        }
    };
    p.run(Thunk.call, ctx, n_tasks);
}

pub fn shutdown(p: *Pool) void {
    p.stop = true;
    _ = p.gen.fetchAdd(1, .release);
    wake(&p.gen, n_workers);
    for (p.threads) |t| t.join();
}

test "every task runs once" {
    var p: Pool = undefined;
    try p.start();
    defer p.shutdown();
    const Ctx = struct {
        hits: [1000]std.atomic.Value(u32),
        fn f(c: *const @This(), t: usize) void {
            _ = @constCast(&c.hits[t]).fetchAdd(1, .monotonic);
        }
    };
    var c: Ctx = .{ .hits = @splat(.init(0)) };
    var round: usize = 0;
    while (round < 50) : (round += 1) p.each(Ctx, Ctx.f, &c, 1000);
    for (c.hits) |h| try std.testing.expectEqual(@as(u32, 50), h.load(.monotonic));
}
