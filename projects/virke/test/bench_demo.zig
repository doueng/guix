const std = @import("std");
const bench = @import("bench");
const facts = @import("facts");
const fmt = facts.format;
const linux = std.os.linux;

const Sum = struct {
    xs: []const u64,
    fn op(s: *Sum) void {
        var t: u64 = 0;
        for (s.xs) |x| t +%= x;
        bench.keep(t);
    }
};

const Grow = struct {
    a: std.mem.Allocator,
    fn op(g: *Grow) !void {
        var list: std.ArrayList(u64) = .empty;
        defer list.deinit(g.a);
        for (0..100) |i| try list.append(g.a, i);
        bench.keep(list.items.ptr);
    }
};

/// One sealed segment of 64 Ki inline doubles, 16 attributes and 256 entities.
const Sealed = struct {
    buf: [64]u8 = undefined,
    dir: []const u8 = undefined,
    rd: facts.StoreReader = undefined,

    const rows = 65536;
    const base: i64 = 1_700_000_000 * std.time.ns_per_s;
    const step: i64 = std.time.ns_per_ms;
    const since = base + rows / 4 * step;
    const until = base + rows * 3 / 4 * step;
    const names = [_][]const u8{ "a0", "a1", "a2", "a3", "a4", "a5", "a6", "a7", "a8", "a9", "a10", "a11", "a12", "a13", "a14", "a15" };

    fn open(s: *Sealed, gpa: std.mem.Allocator, version: u32) !void {
        s.dir = try std.fmt.bufPrint(&s.buf, "/tmp/virke-bench-{d}-v{d}", .{ linux.getpid(), version });
        errdefer s.unlink();
        try facts.ring.ensureDir0700(s.dir);
        {
            var w = try facts.StoreWriter.open(gpa, s.dir, .{
                .hot_max_datoms = rows + 1,
                .tx_clock = .producer,
                .fsync_enabled = false,
                .seal_version = version,
            });
            defer w.close();
            var prng = std.Random.DefaultPrng.init(43);
            const r = prng.random();
            var batch: [256]facts.InputDatom = undefined;
            var i: usize = 0;
            while (i < rows) : (i += batch.len) {
                for (&batch, i..) |*d, k| d.* = .{
                    .tx_ns = base + @as(i64, @intCast(k)) * step,
                    .entity = 1 + r.uintLessThan(u64, 256),
                    .attr_ns = "bench",
                    .attr_name = names[r.uintLessThan(usize, names.len)],
                    .val_kind = .f64_inline,
                    .val_raw = @bitCast(r.float(f64)),
                };
                _ = try w.appendBatch(&batch, false);
            }
            try w.sealCurrentHot();
        }
        s.rd = try facts.StoreReader.open(gpa, s.dir);
    }

    fn close(s: *Sealed) void {
        s.rd.close();
        s.unlink();
    }

    fn unlink(s: *Sealed) void {
        var b: [128]u8 = undefined;
        for ([_][]const u8{ "manifest.bin", "seg-000001.hot", "seg-000001.sealed", "seg-000002.hot" }) |f| {
            _ = linux.unlink(std.fmt.bufPrintSentinel(&b, "{s}/{s}", .{ s.dir, f }, 0) catch return);
        }
        _ = linux.rmdir(std.fmt.bufPrintSentinel(&b, "{s}", .{s.dir}, 0) catch return);
    }

    fn count(n: *u64, _: facts.ResolvedDatom) bool {
        n.* += 1;
        return true;
    }

    fn scan(s: *Sealed) void {
        var n: u64 = 0;
        s.rd.scanTimeRange(since, until, "bench", "a7", &n, count);
        bench.keep(n);
    }

    fn sum(s: *Sealed) void {
        bench.keep(s.rd.aggregateRange(since, until, "bench", "a7", .sum));
    }

    fn max(s: *Sealed) void {
        bench.keep(s.rd.aggregateRange(since, until, "bench", "a7", .max));
    }

    fn entity(s: *Sealed) void {
        var n: u64 = 0;
        s.rd.scanEntity(77, null, null, null, &n, count);
        bench.keep(n);
    }

    fn latest(s: *Sealed) void {
        bench.keep(s.rd.latestAttrAsOf(77, "bench", "a7", until));
    }
};

pub fn main(init: std.process.Init) !u8 {
    var h = try bench.Harness.init(init);
    defer h.deinit();
    const xs = try init.gpa.alloc(u64, 4096);
    defer init.gpa.free(xs);
    for (xs, 0..) |*x, i| x.* = i;
    var sum: Sum = .{ .xs = xs };
    try h.run("sum/4096", .{ .max_allocs = 0, .bytes = 4096 * 8 }, &sum, Sum.op);
    var grow: Grow = .{ .a = h.allocator() };
    try h.run("arraylist/append-100", .{}, &grow, Grow.op);
    inline for ([_]u32{ fmt.FORMAT_VERSION, fmt.FORMAT_VERSION_V2 }) |v| {
        var s: Sealed = .{};
        try s.open(init.gpa, v);
        defer s.close();
        const tag = std.fmt.comptimePrint("/v{d}", .{v});
        try h.run("facts/scan-range" ++ tag, .{ .max_allocs = 0 }, &s, Sealed.scan);
        try h.run("facts/aggregate-sum" ++ tag, .{ .max_allocs = 0 }, &s, Sealed.sum);
        try h.run("facts/aggregate-max" ++ tag, .{ .max_allocs = 0 }, &s, Sealed.max);
        try h.run("facts/scan-entity" ++ tag, .{ .max_allocs = 0 }, &s, Sealed.entity);
        try h.run("facts/latest-as-of" ++ tag, .{ .max_allocs = 0 }, &s, Sealed.latest);
    }
    return h.finish();
}
