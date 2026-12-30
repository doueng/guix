//! MINNE Native M1 ARM64 NEON .vecidx 384-dim int8 Dense Scanner Benchmark (Zig 0.17.1)
//! Measures exact brute-force SIMD scan latency & throughput at 373, 10k, 50k, and 100k chunks
//! matching the 384-dim Matryoshka int8 .vecidx budget (38 MiB @ 100k chunks) in ane-coprocessor-design.

const std = @import("std");
const linux = std.os.linux;

const DIM: usize = 384;
const LANES: usize = 16; // 128-bit ARM64 NEON vector register
const GROUPS: usize = DIM / LANES; // 24 NEON iterations per 384-dim vector

fn monoNs() u64 {
    var ts: linux.timespec = undefined;
    _ = linux.clock_gettime(.MONOTONIC, &ts);
    return @as(u64, @intCast(ts.sec)) * 1_000_000_000 + @as(u64, @intCast(ts.nsec));
}

fn writeAll(buf: []const u8) void {
    var off: usize = 0;
    while (off < buf.len) {
        const rc = linux.write(1, buf.ptr + off, buf.len - off);
        if (@as(isize, @bitCast(rc)) <= 0) break;
        off += rc;
    }
}

inline fn dot384Neon(a: *const [DIM]i8, b: *const [DIM]i8) i32 {
    var acc0: @Vector(8, i32) = @splat(0);
    var acc1: @Vector(8, i32) = @splat(0);
    comptime var g: usize = 0;
    inline while (g < GROUPS) : (g += 1) {
        const base = g * LANES;
        const va: @Vector(16, i8) = a[base..][0..16].*;
        const vb: @Vector(16, i8) = b[base..][0..16].*;
        const va_lo: @Vector(8, i16) = @as(@Vector(8, i8), @shuffle(i8, va, undefined, [8]i32{ 0, 1, 2, 3, 4, 5, 6, 7 }));
        const vb_lo: @Vector(8, i16) = @as(@Vector(8, i8), @shuffle(i8, vb, undefined, [8]i32{ 0, 1, 2, 3, 4, 5, 6, 7 }));
        const va_hi: @Vector(8, i16) = @as(@Vector(8, i8), @shuffle(i8, va, undefined, [8]i32{ 8, 9, 10, 11, 12, 13, 14, 15 }));
        const vb_hi: @Vector(8, i16) = @as(@Vector(8, i8), @shuffle(i8, vb, undefined, [8]i32{ 8, 9, 10, 11, 12, 13, 14, 15 }));
        const p_lo: @Vector(8, i32) = @as(@Vector(8, i32), va_lo * vb_lo);
        const p_hi: @Vector(8, i32) = @as(@Vector(8, i32), va_hi * vb_hi);
        acc0 += p_lo;
        acc1 += p_hi;
    }
    return @reduce(.Add, acc0 + acc1);
}

const BenchRow = struct {
    n_chunks: usize,
    iters: usize,
};

pub fn main() !void {
    const allocator = std.heap.page_allocator;
    const cases = [_]BenchRow{
        .{ .n_chunks = 373, .iters = 2000 },
        .{ .n_chunks = 10_000, .iters = 200 },
        .{ .n_chunks = 50_000, .iters = 50 },
        .{ .n_chunks = 100_000, .iters = 25 },
    };

    var query: [DIM]i8 = undefined;
    for (0..DIM) |j| {
        const v: i32 = @as(i32, @intCast((j * 37 + 11) % 251)) - 125;
        query[j] = @as(i8, @intCast(v));
    }

    var out_buf: [4096]u8 = undefined;
    const hdr = std.fmt.bufPrint(&out_buf, "=== MINNE Native ARM64 NEON 384d int8 .vecidx Scan Benchmark (Zig 0.17.1) ===\n", .{}) catch unreachable;
    writeAll(hdr);

    for (cases) |c| {
        const vecs = try allocator.alloc([DIM]i8, c.n_chunks);
        defer allocator.free(vecs);
        const scales = try allocator.alloc(f32, c.n_chunks);
        defer allocator.free(scales);

        // Deterministic synthetic corpus filling contiguous 384-byte records
        var s: u64 = 0x9e3779b97f4a7c15 ^ @as(u64, c.n_chunks);
        for (0..c.n_chunks) |i| {
            scales[i] = 0.0078;
            for (0..DIM) |j| {
                s = s *% 6364136223846793005 +% 1442695040888963407;
                vecs[i][j] = @as(i8, @bitCast(@as(u8, @truncate(s >> 56))));
            }
        }

        // Warmup
        var sink: f32 = 0.0;
        for (0..c.n_chunks) |i| {
            const d = dot384Neon(&query, &vecs[i]);
            sink += @as(f32, @floatFromInt(d)) * scales[i];
        }

        const lat_ns = try allocator.alloc(u64, c.iters);
        defer allocator.free(lat_ns);

        var top_id: usize = 0;
        var top_score: f32 = -1e9;
        for (0..c.iters) |it| {
            const t0 = monoNs();
            var best_s: f32 = -1e9;
            var best_i: usize = 0;
            for (0..c.n_chunks) |i| {
                const d = dot384Neon(&query, &vecs[i]);
                const sc = @as(f32, @floatFromInt(d)) * scales[i];
                if (sc > best_s) {
                    best_s = sc;
                    best_i = i;
                }
            }
            const t1 = monoNs();
            lat_ns[it] = t1 - t0;
            top_id = best_i;
            top_score = best_s;
        }
        std.mem.doNotOptimizeAway(&sink);
        std.mem.doNotOptimizeAway(&top_id);
        std.mem.doNotOptimizeAway(&top_score);

        std.mem.sort(u64, lat_ns, {}, std.sort.asc(u64));
        const p50_us = @as(f64, @floatFromInt(lat_ns[c.iters / 2])) / 1000.0;
        const p99_us = @as(f64, @floatFromInt(lat_ns[(c.iters * 99) / 100])) / 1000.0;
        const bytes_scanned = @as(f64, @floatFromInt(c.n_chunks * (DIM + 4)));
        const mib = bytes_scanned / (1024.0 * 1024.0);
        const gbps = (bytes_scanned / (p50_us * 1000.0));

        const line = std.fmt.bufPrint(
            &out_buf,
            "  chunks={d: >7} ({d: >5.2} MiB) | iters={d: >4} | p50={d: >7.2} us ({d:.3} ms) | p99={d: >7.2} us | BW={d:.2} GB/s | top={d}\n",
            .{ c.n_chunks, mib, c.iters, p50_us, p50_us / 1000.0, p99_us, gbps, top_id },
        ) catch unreachable;
        writeAll(line);
    }
}
