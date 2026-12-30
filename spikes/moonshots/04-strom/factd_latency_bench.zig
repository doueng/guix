//! STRÖM (Project 4) — Isolated Transport Wakeup Benchmark (eventfd vs poll)
//!
//! Measures the real Linux kernel transport latency floor on Apple M1 when a
//! lock-free SPSC ring producer wakes `factd` via `eventfd(2)` (1 syscall/batch)
//! and `factd` wakes a subscriber via a second `eventfd(2)` (simulating a
//! per-view `memfd` delta ring wakeup), contrasted directly against today's
//! `factd` `srv.step(50)` 50 ms poll loop measured by `verify.bb`.

const std = @import("std");
const linux = std.os.linux;

const RING_CAP: usize = 1024;
const RING_MASK: usize = RING_CAP - 1;
const N_ITERS: usize = 1000;

const Datom48 = extern struct {
    tx_ns: i64,
    tx_seq: u64,
    entity: u64,
    val_raw: u64,
    attr_id: u32,
    val_len: u32,
    val_kind: u8,
    op: u8,
    producer: u16,
    flags: u32,
};
comptime {
    std.debug.assert(@sizeOf(Datom48) == 48);
}

const SpscQueue = struct {
    head: std.atomic.Value(u64) align(128) = std.atomic.Value(u64).init(0),
    tail: std.atomic.Value(u64) align(128) = std.atomic.Value(u64).init(0),
    slots: [RING_CAP]Datom48 align(128) = undefined,

    inline fn push(self: *SpscQueue, d: Datom48) bool {
        const t = self.tail.load(.monotonic);
        const h = self.head.load(.acquire);
        if (t - h >= RING_CAP) return false;
        self.slots[@intCast(t & RING_MASK)] = d;
        self.tail.store(t + 1, .release);
        return true;
    }

    inline fn pop(self: *SpscQueue) ?Datom48 {
        const h = self.head.load(.monotonic);
        const t = self.tail.load(.acquire);
        if (h == t) return null;
        const d = self.slots[@intCast(h & RING_MASK)];
        self.head.store(h + 1, .release);
        return d;
    }
};

inline fn nowNs() u64 {
    var ts: linux.timespec = undefined;
    _ = linux.clock_gettime(.MONOTONIC, &ts);
    return @as(u64, @intCast(ts.sec)) * 1_000_000_000 + @as(u64, @intCast(ts.nsec));
}

fn pinCpu(cpu: u6) void {
    var mask: [16]u64 = @splat(0);
    mask[0] = @as(u64, 1) << cpu;
    _ = linux.syscall3(.sched_setaffinity, 0, @sizeOf(@TypeOf(mask)), @intFromPtr(&mask));
}

fn writeAll(fd: i32, bytes: []const u8) void {
    var off: usize = 0;
    while (off < bytes.len) {
        const rc = linux.write(fd, bytes.ptr + off, bytes.len - off);
        if (linux.errno(rc) != .SUCCESS) break;
        off += rc;
    }
}

fn print(comptime fmt: []const u8, args: anytype) void {
    var buf: [2048]u8 = undefined;
    const s = std.fmt.bufPrint(&buf, fmt, args) catch return;
    writeAll(1, s);
}

fn makeEventFd() !i32 {
    const rc = linux.eventfd(0, linux.EFD.CLOEXEC | linux.EFD.NONBLOCK);
    if (linux.errno(rc) != .SUCCESS) return error.EventFdFailed;
    return @intCast(rc);
}

inline fn signalEventFd(fd: i32) void {
    var one: u64 = 1;
    _ = linux.write(fd, std.mem.asBytes(&one), 8);
}

inline fn drainEventFd(fd: i32) void {
    var val: u64 = 0;
    _ = linux.read(fd, std.mem.asBytes(&val), 8);
}

fn waitEventFd(fd: i32, timeout_ms: i32) bool {
    var pfd = [_]linux.pollfd{.{ .fd = fd, .events = linux.POLL.IN, .revents = 0 }};
    const rc = linux.poll(&pfd, 1, timeout_ms);
    if (linux.errno(rc) == .SUCCESS and rc > 0 and (pfd[0].revents & linux.POLL.IN) != 0) {
        drainEventFd(fd);
        return true;
    }
    return false;
}

const SharedCtx = struct {
    in_q: SpscQueue = .{},
    out_q: SpscQueue = .{},
    efd_in: i32 = -1,
    efd_out: i32 = -1,
    efd_ack: i32 = -1,
    done: std.atomic.Value(bool) = std.atomic.Value(bool).init(false),
    lat_1hop_ns: [N_ITERS]u64 = @splat(0),
    lat_2hop_ns: [N_ITERS]u64 = @splat(0),
};

fn factdThread(ctx: *SharedCtx) void {
    pinCpu(5); // Separate P-core simulating factd commit thread
    while (!ctx.done.load(.acquire)) {
        _ = waitEventFd(ctx.efd_in, 10);
        while (ctx.in_q.pop()) |d| {
            const idx: usize = @intCast(d.tx_seq);
            const t_drain = nowNs();
            if (idx < N_ITERS) ctx.lat_1hop_ns[idx] = t_drain - @as(u64, @intCast(d.tx_ns));
            // Push delta to subscriber view ring and wake subscriber via eventfd
            _ = ctx.out_q.push(d);
            signalEventFd(ctx.efd_out);
        }
    }
}

fn subscriberThread(ctx: *SharedCtx) void {
    pinCpu(6); // Separate P-core simulating subscriber watcher thread
    var seen: usize = 0;
    while (seen < N_ITERS) {
        _ = waitEventFd(ctx.efd_out, 50);
        while (ctx.out_q.pop()) |d| {
            const idx: usize = @intCast(d.tx_seq);
            const t_sub = nowNs();
            if (idx < N_ITERS) {
                ctx.lat_2hop_ns[idx] = t_sub - @as(u64, @intCast(d.tx_ns));
                seen += 1;
            }
            signalEventFd(ctx.efd_ack);
        }
    }
}

fn pct(sorted: []const u64, num: usize, den: usize) u64 {
    const rank = (sorted.len * num + den - 1) / den;
    const idx = if (rank == 0) 0 else @min(sorted.len - 1, rank - 1);
    return sorted[idx];
}

pub fn main() !void {
    pinCpu(4); // Producer on P-core CPU 4

    var ctx = SharedCtx{};
    ctx.efd_in = try makeEventFd();
    defer _ = linux.close(ctx.efd_in);
    ctx.efd_out = try makeEventFd();
    defer _ = linux.close(ctx.efd_out);
    ctx.efd_ack = try makeEventFd();
    defer _ = linux.close(ctx.efd_ack);

    const t_factd = try std.Thread.spawn(.{}, factdThread, .{&ctx});
    const t_sub = try std.Thread.spawn(.{}, subscriberThread, .{&ctx});

    // Warm up 20 events before measuring
    for (0..20) |_| {
        const d = Datom48{
            .tx_ns = @intCast(nowNs()),
            .tx_seq = N_ITERS + 1,
            .entity = 1,
            .val_raw = 42,
            .attr_id = 4,
            .val_len = 0,
            .val_kind = 0,
            .op = 1,
            .producer = 1,
            .flags = 0,
        };
        _ = ctx.in_q.push(d);
        signalEventFd(ctx.efd_in);
        _ = waitEventFd(ctx.efd_ack, 100);
    }

    // Measure 1,000 real eventfd-woken 1-hop (producer->factd) and 2-hop (producer->factd->subscriber) latencies
    for (0..N_ITERS) |i| {
        const d = Datom48{
            .tx_ns = @intCast(nowNs()),
            .tx_seq = i,
            .entity = 1,
            .val_raw = i,
            .attr_id = 4,
            .val_len = 0,
            .val_kind = 0,
            .op = 1,
            .producer = 1,
            .flags = 0,
        };
        _ = ctx.in_q.push(d);
        signalEventFd(ctx.efd_in);
        _ = waitEventFd(ctx.efd_ack, 200);
    }

    ctx.done.store(true, .release);
    signalEventFd(ctx.efd_in);
    t_sub.join();
    t_factd.join();

    std.mem.sort(u64, &ctx.lat_1hop_ns, {}, std.sort.asc(u64));
    std.mem.sort(u64, &ctx.lat_2hop_ns, {}, std.sort.asc(u64));

    print("=== Experiment 4B: SPSC Ring + Linux eventfd(2) Wakeup Floor (n={d}, CPUs 4->5->6) ===\n", .{N_ITERS});
    print("1-hop (producer -> factd wake):        p50={d:.2} us  p95={d:.2} us  p99={d:.2} us  max={d:.2} us\n", .{
        @as(f64, @floatFromInt(pct(&ctx.lat_1hop_ns, 50, 100))) / 1000.0,
        @as(f64, @floatFromInt(pct(&ctx.lat_1hop_ns, 95, 100))) / 1000.0,
        @as(f64, @floatFromInt(pct(&ctx.lat_1hop_ns, 99, 100))) / 1000.0,
        @as(f64, @floatFromInt(ctx.lat_1hop_ns[N_ITERS - 1])) / 1000.0,
    });
    print("2-hop (producer -> factd -> watcher):  p50={d:.2} us  p95={d:.2} us  p99={d:.2} us  max={d:.2} us\n", .{
        @as(f64, @floatFromInt(pct(&ctx.lat_2hop_ns, 50, 100))) / 1000.0,
        @as(f64, @floatFromInt(pct(&ctx.lat_2hop_ns, 95, 100))) / 1000.0,
        @as(f64, @floatFromInt(pct(&ctx.lat_2hop_ns, 99, 100))) / 1000.0,
        @as(f64, @floatFromInt(ctx.lat_2hop_ns[N_ITERS - 1])) / 1000.0,
    });
}
