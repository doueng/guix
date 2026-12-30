//! MINNE Native M1 ARM64 NEON Real-mmap .vecidx 384-dim int8 Dense Scanner Benchmark (Zig 0.17.1)
//!
//! Format (MINNEVC2, 16 KB page-aligned SoA on disk, 392 B payload per chunk):
//!   [0 .. 16384): Header (magic "MINNEVC2", dim=384, count=N, layout=1)
//!   [vecs_off ..):     N * 384 B int8 quantized vectors (16 KB aligned)
//!   [scales_off ..):   N * 4 B f32 scales (16 KB aligned)
//!   [span_ids_off ..): N * 4 B u32 span_ids (16 KB aligned)
//!
//! Audit fixes (C3, M1, M2):
//!   - Uses REAL read-only file-backed mmap() on disk (NOT anonymous page_allocator RAM!).
//!   - Measures BOTH cold first scan after fsync + posix_fadvise(POSIX_FADV_DONTNEED) (prior to mmap)
//!     AND warm page-cache scan across 200+ iterations so p99 is a genuine 99th percentile.
//!   - Includes a real bitemporal validity bitset mask AND a top-10 candidate buffer in the timed loop.
//!   - Logs actual CPU core ID and migration count via linux.getcpu() so pinned P-core (taskset -c 4)
//!     vs E-core (taskset -c 0) measurements are directly verified.
//!   - Scans the real Python-built `out/minne.vecidx` (373 chunks) when present, and clearly labels
//!     10k/50k/100k rows as synthetic file-backed mmap corpora.

const std = @import("std");
const linux = std.os.linux;

const PAGE_ALIGN: usize = 16384; // Apple M1 native 16 KB page size
const DIM: usize = 384;
const LANES: usize = 16; // 128-bit ARM64 NEON register
const GROUPS: usize = DIM / LANES; // 24 NEON iterations per 384-dim vector
const TOP_K: usize = 10;

fn alignUp(val: usize, alignment: usize) usize {
    return (val + alignment - 1) & ~(alignment - 1);
}

fn monoNs() u64 {
    var ts: linux.timespec = undefined;
    _ = linux.clock_gettime(.MONOTONIC, &ts);
    return @as(u64, @intCast(ts.sec)) * 1_000_000_000 + @as(u64, @intCast(ts.nsec));
}

fn currentCpu() usize {
    var cpu: usize = 0;
    _ = linux.getcpu(&cpu, null);
    return cpu;
}

fn writeFdAll(fd: linux.fd_t, buf: []const u8) !void {
    var off: usize = 0;
    while (off < buf.len) {
        const rc = linux.write(fd, buf.ptr + off, buf.len - off);
        const signed: isize = @bitCast(rc);
        if (signed <= 0) return error.WriteFailed;
        off += rc;
    }
}

fn writeStdout(buf: []const u8) void {
    writeFdAll(1, buf) catch {};
}

fn checkLinuxRc(rc: usize) !usize {
    const signed: isize = @bitCast(rc);
    if (signed < 0 and signed >= -4095) {
        return error.SyscallFailed;
    }
    return rc;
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

const Candidate = struct {
    score: f32,
    span_id: u32,
};

inline fn insertTopK(top: *[TOP_K]Candidate, min_idx: *usize, min_score: *f32, score: f32, span_id: u32) void {
    top[min_idx.*] = .{ .score = score, .span_id = span_id };
    var mi: usize = 0;
    var ms: f32 = top[0].score;
    inline for (1..TOP_K) |k| {
        if (top[k].score < ms) {
            ms = top[k].score;
            mi = k;
        }
    }
    min_idx.* = mi;
    min_score.* = ms;
}

const FileLayout = struct {
    vecs_off: usize,
    scales_off: usize,
    ids_off: usize,
    total_size: usize,
};

fn computeLayout(n_chunks: usize) FileLayout {
    const vecs_off = PAGE_ALIGN;
    const scales_off = vecs_off + alignUp(n_chunks * DIM, PAGE_ALIGN);
    const ids_off = scales_off + alignUp(n_chunks * @sizeOf(f32), PAGE_ALIGN);
    const total_size = ids_off + alignUp(n_chunks * @sizeOf(u32), PAGE_ALIGN);
    return .{
        .vecs_off = vecs_off,
        .scales_off = scales_off,
        .ids_off = ids_off,
        .total_size = total_size,
    };
}

fn writeSyntheticVecidx(path: [*:0]const u8, n_chunks: usize) !usize {
    const layout = computeLayout(n_chunks);
    const open_rc = try checkLinuxRc(linux.open(
        path,
        .{ .ACCMODE = .RDWR, .CREAT = true, .TRUNC = true },
        0o644,
    ));
    const fd: linux.fd_t = @intCast(open_rc);
    defer _ = linux.close(fd);

    _ = try checkLinuxRc(linux.ftruncate(fd, @intCast(layout.total_size)));

    // Map RW just to populate deterministically, then fsync + munmap so we can evict cleanly.
    const map_rc = try checkLinuxRc(linux.mmap(
        null,
        layout.total_size,
        .{ .READ = true, .WRITE = true },
        .{ .TYPE = .SHARED },
        fd,
        0,
    ));
    const base: [*]u8 = @ptrFromInt(map_rc);
    defer _ = linux.munmap(base, layout.total_size);

    @memset(base[0..PAGE_ALIGN], 0);
    @memcpy(base[0..8], "MINNEVC2");
    std.mem.writeInt(u32, base[8..12], @as(u32, DIM), .little);
    std.mem.writeInt(u32, base[12..16], @as(u32, @intCast(n_chunks)), .little);
    std.mem.writeInt(u32, base[16..20], 1, .little);

    const vecs: [*][DIM]i8 = @ptrCast(@alignCast(base + layout.vecs_off));
    const scales: [*]f32 = @ptrCast(@alignCast(base + layout.scales_off));
    const ids: [*]u32 = @ptrCast(@alignCast(base + layout.ids_off));

    var s: u64 = 0x9e3779b97f4a7c15 ^ @as(u64, n_chunks);
    for (0..n_chunks) |i| {
        scales[i] = 0.0078;
        ids[i] = @as(u32, @intCast(i + 1));
        for (0..DIM) |j| {
            s = s *% 6364136223846793005 +% 1442695040888963407;
            vecs[i][j] = @as(i8, @bitCast(@as(u8, @truncate(s >> 56))));
        }
    }

    _ = try checkLinuxRc(linux.fsync(fd));
    return layout.total_size;
}

fn scanOnce(
    query: *const [DIM]i8,
    vecs: [*]const [DIM]i8,
    scales: [*]const f32,
    ids: [*]const u32,
    valid_bits: []const u64,
    n_chunks: usize,
) Candidate {
    var top: [TOP_K]Candidate = undefined;
    inline for (0..TOP_K) |k| {
        top[k] = .{ .score = -1e9, .span_id = 0 };
    }
    var min_idx: usize = 0;
    var min_score: f32 = -1e9;

    for (0..n_chunks) |i| {
        // Real bitemporal validity bitset pre-filter check
        const word = valid_bits[i >> 6];
        if (((word >> @intCast(i & 63)) & 1) == 0) continue;

        const d = dot384Neon(query, &vecs[i]);
        const sc = @as(f32, @floatFromInt(d)) * scales[i];
        if (sc > min_score) {
            insertTopK(&top, &min_idx, &min_score, sc, ids[i]);
        }
    }

    var best = top[0];
    inline for (1..TOP_K) |k| {
        if (top[k].score > best.score) best = top[k];
    }
    return best;
}

fn benchMmapFile(
    allocator: std.mem.Allocator,
    label: []const u8,
    path: [*:0]const u8,
    iters: usize,
    query: *const [DIM]i8,
) !void {
    // Open read-only and advise kernel to drop clean page cache BEFORE mmap()
    // so the very first scan genuinely faults the 16 KB pages from storage/cache.
    const open_rc = try checkLinuxRc(linux.open(path, .{ .ACCMODE = .RDONLY }, 0));
    const fd: linux.fd_t = @intCast(open_rc);
    defer _ = linux.close(fd);

    // Read 20-byte header via mmap of first page or direct read
    var hdr_bytes: [20]u8 = undefined;
    const rrc = try checkLinuxRc(linux.read(fd, &hdr_bytes, hdr_bytes.len));
    if (rrc < 20 or !std.mem.eql(u8, hdr_bytes[0..8], "MINNEVC2")) {
        return error.InvalidVecidxHeader;
    }
    const dim = std.mem.readInt(u32, hdr_bytes[8..12], .little);
    const n_chunks: usize = std.mem.readInt(u32, hdr_bytes[12..16], .little);
    if (dim != DIM or n_chunks == 0) return error.InvalidVecidxHeader;

    const layout = computeLayout(n_chunks);

    // Evict page cache for the whole file before mapping (cold-cache measurement)
    _ = linux.fadvise(fd, 0, @intCast(layout.total_size), linux.POSIX_FADV.DONTNEED);

    const map_rc = try checkLinuxRc(linux.mmap(
        null,
        layout.total_size,
        .{ .READ = true },
        .{ .TYPE = .SHARED },
        fd,
        0,
    ));
    const base: [*]const u8 = @ptrFromInt(map_rc);
    defer _ = linux.munmap(base, layout.total_size);

    const vecs: [*]const [DIM]i8 = @ptrCast(@alignCast(base + layout.vecs_off));
    const scales: [*]const f32 = @ptrCast(@alignCast(base + layout.scales_off));
    const ids: [*]const u32 = @ptrCast(@alignCast(base + layout.ids_off));

    // Build bitemporal validity bitset (~93.75% active chunks: every 16th bit cleared as superseded)
    const n_words = (n_chunks + 63) / 64;
    const valid_bits = try allocator.alloc(u64, n_words);
    defer allocator.free(valid_bits);
    for (0..n_words) |w| {
        valid_bits[w] = 0xFFFE_FFFE_FFFE_FFFE; // 15/16 active, 1/16 filtered out
    }

    // 1. Cold first scan (page-cache evicted via POSIX_FADV_DONTNEED)
    const c_t0 = monoNs();
    const cold_best = scanOnce(query, vecs, scales, ids, valid_bits, n_chunks);
    const c_t1 = monoNs();
    const cold_ms = @as(f64, @floatFromInt(c_t1 - c_t0)) / 1_000_000.0;
    std.mem.doNotOptimizeAway(&cold_best);

    // 2. Warmup pass
    const warm_best = scanOnce(query, vecs, scales, ids, valid_bits, n_chunks);
    std.mem.doNotOptimizeAway(&warm_best);

    // 3. Warm timed iterations with per-iteration CPU verification
    const lat_ns = try allocator.alloc(u64, iters);
    defer allocator.free(lat_ns);

    var first_cpu = currentCpu();
    var last_cpu = first_cpu;
    var min_cpu = first_cpu;
    var max_cpu = first_cpu;
    var migrations: usize = 0;
    var top_cand = warm_best;

    for (0..iters) |it| {
        const cpu_before = currentCpu();
        if (cpu_before != last_cpu) {
            migrations += 1;
            last_cpu = cpu_before;
        }
        if (cpu_before < min_cpu) min_cpu = cpu_before;
        if (cpu_before > max_cpu) max_cpu = cpu_before;

        const t0 = monoNs();
        top_cand = scanOnce(query, vecs, scales, ids, valid_bits, n_chunks);
        const t1 = monoNs();
        lat_ns[it] = t1 - t0;

        const cpu_after = currentCpu();
        if (cpu_after != last_cpu) {
            migrations += 1;
            last_cpu = cpu_after;
        }
        if (cpu_after < min_cpu) min_cpu = cpu_after;
        if (cpu_after > max_cpu) max_cpu = cpu_after;
    }
    std.mem.doNotOptimizeAway(&top_cand);
    std.mem.doNotOptimizeAway(&first_cpu);

    std.mem.sort(u64, lat_ns, {}, std.sort.asc(u64));
    const p50_us = @as(f64, @floatFromInt(lat_ns[iters / 2])) / 1000.0;
    const p99_us = @as(f64, @floatFromInt(lat_ns[(iters * 99) / 100])) / 1000.0;
    const active_ratio: f64 = 15.0 / 16.0;
    const file_mib = @as(f64, @floatFromInt(layout.total_size)) / (1024.0 * 1024.0);
    // Effective payload bytes scanned (active vectors + scales + span_ids)
    const bytes_scanned = @as(f64, @floatFromInt(n_chunks)) * (active_ratio * @as(f64, DIM + 8));
    const gbps = bytes_scanned / (p50_us * 1000.0);

    var out_buf: [512]u8 = undefined;
    const line = std.fmt.bufPrint(
        &out_buf,
        "  {s: <18} | chunks={d: >7} | file={d: >5.2} MiB | iters={d: >4} | cold={d: >6.2} ms | p50={d: >7.2} us ({d:.3} ms) | p99={d: >7.2} us | BW={d: >5.2} GB/s | cpu={d}..{d} (mig={d}) | top_span={d}\n",
        .{ label, n_chunks, file_mib, iters, cold_ms, p50_us, p50_us / 1000.0, p99_us, gbps, min_cpu, max_cpu, migrations, top_cand.span_id },
    ) catch unreachable;
    writeStdout(line);
}

const SynthRow = struct {
    n_chunks: usize,
    iters: usize,
    path: [*:0]const u8,
};

pub fn main() !void {
    const allocator = std.heap.page_allocator;

    var query: [DIM]i8 = undefined;
    for (0..DIM) |j| {
        const v: i32 = @as(i32, @intCast((j * 37 + 11) % 251)) - 125;
        query[j] = @as(i8, @intCast(v));
    }

    var out_buf: [512]u8 = undefined;
    const start_cpu = currentCpu();
    const hdr = std.fmt.bufPrint(
        &out_buf,
        "=== MINNE Native ARM64 NEON Real-mmap .vecidx Scan Benchmark (Zig 0.17.1, start_cpu={d}, top-10 + bitset mask) ===\n",
        .{start_cpu},
    ) catch unreachable;
    writeStdout(hdr);

    // Row 1: Scan REAL Python-generated corpus file `out/minne.vecidx` if present
    const real_path: [*:0]const u8 = "out/minne.vecidx";
    benchMmapFile(allocator, "REAL minne.vecidx", real_path, 2000, &query) catch {
        writeStdout("  [note] out/minne.vecidx not found or wrong header; skipping real-corpus row\n");
    };

    // Rows 2-4: Synthetic file-backed 16 KB-aligned mmap corpora (200 iterations each!)
    const synth_rows = [_]SynthRow{
        .{ .n_chunks = 10_000, .iters = 200, .path = "out/synth_10k.vecidx" },
        .{ .n_chunks = 50_000, .iters = 200, .path = "out/synth_50k.vecidx" },
        .{ .n_chunks = 100_000, .iters = 200, .path = "out/synth_100k.vecidx" },
    };

    for (synth_rows) |row| {
        _ = try writeSyntheticVecidx(row.path, row.n_chunks);
        defer _ = linux.unlink(row.path);
        try benchMmapFile(allocator, "SYNTH mmap file", row.path, row.iters, &query);
    }
}
