//! ReleaseSafe / ReleaseFast noinline PMU Calibration Harness for SLIP.
//! - Loads a real non-repeating repo-path corpus from disk at runtime (no comptime folding).
//! - Invokes every candidate kernel via @call(.never_inline, ...) so LLVM cannot inline
//!   kernels into the timing loop.
//! - Includes a build-time layout_pad.zig anchor so A/A calibration shifts .text addresses
//!   across cache-line (64B) and page (4KB) offsets without changing any executed logic.
//! - Reports perf_event_open running/enabled ratio (preemption transparency) alongside
//!   CPU_CYCLES, INSTRUCTIONS, BRANCH_INSTRUCTIONS, BRANCH_MISSES on Firestorm P-core CPU 4.
const std = @import("std");
const linux = std.os.linux;
const cand = @import("candidate_malm.zig");
const pad = @import("layout_pad.zig");

const TARGET_CPU: u32 = 4; // Firestorm P-core 0 on Apple M1 (CPUs 4-7)
const WARMUP_TRIALS: usize = 2;
const MAX_TRIALS: usize = 30;
const MAX_CORPUS_BYTES: usize = 512 * 1024;
const MAX_PATHS: usize = 8192;

const NEEDLES = [_][]const u8{
    "malm",
    "segel",
    "clip",
    "fuzz",
    "build",
    "render",
    "policy",
    "zz_nomatch",
};

// ---------------------------------------------------------------------------
// Low-level Linux / M1 Firestorm PMU helpers (Zig 0.17.1 clean)
// ---------------------------------------------------------------------------
fn writeAll(fd: linux.fd_t, data: []const u8) void {
    var off: usize = 0;
    while (off < data.len) {
        const rc = linux.write(fd, data[off..].ptr, data.len - off);
        if (linux.errno(rc) != .SUCCESS or rc == 0) return;
        off += rc;
    }
}

fn readFilePath(path: [*:0]const u8, buf: []u8) ?[]u8 {
    const rc = linux.open(path, .{ .CLOEXEC = true }, 0);
    if (linux.errno(rc) != .SUCCESS) return null;
    const fd: linux.fd_t = @intCast(rc);
    defer _ = linux.close(fd);
    var len: usize = 0;
    while (len < buf.len) {
        const n = linux.read(fd, buf[len..].ptr, buf.len - len);
        if (linux.errno(n) != .SUCCESS or n == 0) break;
        len += n;
    }
    return buf[0..len];
}

fn pinToCpu(cpu: u32) bool {
    var mask: linux.cpu_set_t = @splat(0);
    const w = @bitSizeOf(usize);
    mask[cpu / w] |= @as(usize, 1) << @intCast(cpu % w);
    linux.sched_setaffinity(0, &mask) catch return false;
    _ = linux.sched_yield();
    return true;
}

fn currentCpu() u32 {
    var cpu: u32 = 999;
    const rc = linux.syscall3(.getcpu, @intFromPtr(&cpu), 0, 0);
    if (linux.errno(rc) != .SUCCESS) return 999;
    return cpu;
}

fn monotonicNs() u64 {
    var ts: linux.timespec = undefined;
    _ = linux.clock_gettime(.MONOTONIC, &ts);
    return @as(u64, @intCast(ts.sec)) * 1_000_000_000 + @as(u64, @intCast(ts.nsec));
}

fn firestormPmuType() u32 {
    var buf: [64]u8 = undefined;
    const s = readFilePath("/sys/bus/event_source/devices/apple_firestorm_pmu/type", &buf) orelse return 0;
    return std.fmt.parseInt(u32, std.mem.trim(u8, s, " \r\n\t"), 10) catch 0;
}

fn readSysInt(path: [*:0]const u8) i64 {
    var buf: [64]u8 = undefined;
    const s = readFilePath(path, &buf) orelse return -1;
    return std.fmt.parseInt(i64, std.mem.trim(u8, s, " \r\n\t"), 10) catch -1;
}

const PmuSample = struct {
    ns: u64,
    cycles: u64,
    instructions: u64,
    branches: u64,
    branch_misses: u64,
    enabled_ns: u64,
    running_ns: u64,
};

const PmuGroup = struct {
    fds: [4]linux.fd_t = .{ -1, -1, -1, -1 },
    len: usize = 0,
    pmu_type: u32 = 0,

    fn open() PmuGroup {
        var g = PmuGroup{ .pmu_type = firestormPmuType() };
        const HW = linux.PERF.COUNT.HW;
        const hw_ids = [4]u64{
            @intFromEnum(HW.CPU_CYCLES),
            @intFromEnum(HW.INSTRUCTIONS),
            @intFromEnum(HW.BRANCH_INSTRUCTIONS),
            @intFromEnum(HW.BRANCH_MISSES),
        };
        const read_format: u64 = 1 | 2 | 8; // TOTAL_TIME_ENABLED | RUNNING | GROUP
        for (hw_ids, 0..) |hw_id, idx| {
            var attr: linux.perf_event_attr = .{
                .type = .HARDWARE,
                .config = (@as(u64, g.pmu_type) << 32) | hw_id,
                .read_format = read_format,
                .flags = .{
                    .disabled = idx == 0,
                    .exclude_kernel = true,
                    .exclude_hv = true,
                },
            };
            const leader: linux.fd_t = if (idx == 0) -1 else g.fds[0];
            const rc = linux.perf_event_open(&attr, 0, -1, leader, linux.PERF.FLAG.FD_CLOEXEC);
            if (linux.errno(rc) != .SUCCESS) {
                g.close();
                return .{ .pmu_type = g.pmu_type };
            }
            g.fds[idx] = @intCast(rc);
            g.len = idx + 1;
        }
        return g;
    }

    fn close(g: *PmuGroup) void {
        for (g.fds[0..g.len]) |fd| {
            if (fd >= 0) _ = linux.close(fd);
        }
        g.len = 0;
    }

    fn start(g: *PmuGroup) void {
        if (g.len == 0) return;
        _ = linux.ioctl(g.fds[0], linux.PERF.EVENT_IOC.RESET, linux.PERF.IOC_FLAG_GROUP);
        _ = linux.ioctl(g.fds[0], linux.PERF.EVENT_IOC.ENABLE, linux.PERF.IOC_FLAG_GROUP);
    }

    fn stop(g: *PmuGroup, elapsed_ns: u64) PmuSample {
        if (g.len < 4) return .{ .ns = elapsed_ns, .cycles = 0, .instructions = 0, .branches = 0, .branch_misses = 0, .enabled_ns = 0, .running_ns = 0 };
        _ = linux.ioctl(g.fds[0], linux.PERF.EVENT_IOC.DISABLE, linux.PERF.IOC_FLAG_GROUP);
        var buf: [7]u64 = .{ 0, 0, 0, 0, 0, 0, 0 };
        const want = 7 * @sizeOf(u64);
        const n = linux.read(g.fds[0], @ptrCast(&buf), want);
        if (linux.errno(n) != .SUCCESS or n != want or buf[2] == 0) {
            return .{ .ns = elapsed_ns, .cycles = 0, .instructions = 0, .branches = 0, .branch_misses = 0, .enabled_ns = 0, .running_ns = 0 };
        }
        const enabled = buf[1];
        const running = buf[2];
        var vals: [4]u64 = undefined;
        for (0..4) |i| {
            const raw = buf[3 + i];
            vals[i] = if (running >= enabled) raw else @as(u64, @intFromFloat(@as(f64, @floatFromInt(raw)) * @as(f64, @floatFromInt(enabled)) / @as(f64, @floatFromInt(running))));
        }
        return .{
            .ns = elapsed_ns,
            .cycles = vals[0],
            .instructions = vals[1],
            .branches = vals[2],
            .branch_misses = vals[3],
            .enabled_ns = enabled,
            .running_ns = running,
        };
    }
};

// ---------------------------------------------------------------------------
// Explicit noinline kernel wrappers (prevents loop specialization & inlining)
// ---------------------------------------------------------------------------
noinline fn callAsciiClass(b: u8) u8 {
    return @call(.never_inline, cand.ascii_class, .{b});
}

noinline fn callBoundaryBonus(p: u8, c: u8) i32 {
    return @call(.never_inline, cand.boundary_bonus, .{ p, c });
}

noinline fn callIsSubseq(needle: []const u8, hay: []const u8) bool {
    return @call(.never_inline, cand.is_subseq_ci, .{ needle, hay });
}

noinline fn callScoreSubseq(needle: []const u8, hay: []const u8) ?i32 {
    return @call(.never_inline, cand.score_subseq_ci, .{ needle, hay });
}

// ---------------------------------------------------------------------------
// Non-repeating real-corpus workloads
// ---------------------------------------------------------------------------
noinline fn runAsciiClass(corpus: []const u8) u64 {
    var acc: u64 = 0;
    for (corpus) |b| {
        acc +%= @as(u64, callAsciiClass(b));
    }
    std.mem.doNotOptimizeAway(&acc);
    return acc;
}

noinline fn runBoundaryBonus(classes: []const u8) u64 {
    var acc: u64 = 0;
    const n = classes.len - 1;
    var i: usize = 0;
    while (i < n) : (i += 1) {
        const bonus = callBoundaryBonus(classes[i], classes[i + 1]);
        acc +%= @as(u64, @bitCast(@as(i64, bonus)));
    }
    std.mem.doNotOptimizeAway(&acc);
    return acc;
}

noinline fn runScoreSubseq(paths: []const []const u8) u64 {
    var acc: u64 = 0;
    for (NEEDLES) |needle| {
        for (paths) |hay| {
            if (callScoreSubseq(needle, hay)) |sc| {
                acc = acc *% 1315423911 +% @as(u64, @bitCast(@as(i64, sc)));
            } else {
                acc ^= 0x9e3779b97f4a7c15;
            }
        }
    }
    std.mem.doNotOptimizeAway(&acc);
    return acc;
}

noinline fn runIsSubseq(paths: []const []const u8) u64 {
    var acc: u64 = 0;
    for (NEEDLES) |needle| {
        for (paths) |hay| {
            if (callIsSubseq(needle, hay)) {
                acc +%= 1;
            }
        }
    }
    std.mem.doNotOptimizeAway(&acc);
    return acc;
}

fn emitWorkloadJson(
    name: []const u8,
    ops_per_trial: u64,
    checksum: u64,
    samples: []const PmuSample,
) void {
    var buf: [32768]u8 = undefined;
    var pos: usize = 0;
    const append = struct {
        fn f(b: []u8, p: *usize, s: []const u8) void {
            if (p.* + s.len > b.len) return;
            @memcpy(b[p.* .. p.* + s.len], s);
            p.* += s.len;
        }
    }.f;

    var tmp: [256]u8 = undefined;
    append(&buf, &pos, std.fmt.bufPrint(&tmp, "{{\"workload\":\"{s}\",\"ops\":{d},\"checksum\":{d},\"trials\":[", .{ name, ops_per_trial, checksum }) catch return);
    for (samples, 0..) |s, i| {
        if (i > 0) append(&buf, &pos, ",");
        append(&buf, &pos, std.fmt.bufPrint(&tmp, "[{d},{d},{d},{d},{d},{d},{d}]", .{
            s.ns, s.cycles, s.instructions, s.branches, s.branch_misses, s.enabled_ns, s.running_ns,
        }) catch return);
    }
    append(&buf, &pos, "]}\n");
    writeAll(1, buf[0..pos]);
}

var g_corpus_buf: [MAX_CORPUS_BYTES]u8 = undefined;
var g_cls_buf: [MAX_CORPUS_BYTES]u8 = undefined;
var g_paths: [MAX_PATHS][]const u8 = undefined;

pub fn main() !void {
    // Anchor layout_pad into the final binary without running it during timed loops.
    const pad_tag = pad.layoutPadAnchor();
    std.mem.doNotOptimizeAway(&pad_tag);

    const num_trials: usize = 15;
    const corpus = readFilePath("real_paths.txt", &g_corpus_buf) orelse return error.CorpusReadFailed;

    var num_paths: usize = 0;
    var start: usize = 0;
    for (corpus, 0..) |b, i| {
        if (b == '\n') {
            if (i > start and num_paths < MAX_PATHS) {
                g_paths[num_paths] = corpus[start..i];
                num_paths += 1;
            }
            start = i + 1;
        }
    }
    if (start < corpus.len and num_paths < MAX_PATHS) {
        g_paths[num_paths] = corpus[start..corpus.len];
        num_paths += 1;
    }
    const paths = g_paths[0..num_paths];

    for (corpus, 0..) |b, i| {
        g_cls_buf[i] = callAsciiClass(b);
    }
    const classes = g_cls_buf[0..corpus.len];

    const pinned = pinToCpu(TARGET_CPU);
    const actual_cpu = currentCpu();
    const freq_before = readSysInt("/sys/devices/system/cpu/cpu4/cpufreq/scaling_cur_freq");
    const temp_before = readSysInt("/sys/class/thermal/thermal_zone0/temp");

    var pmu = PmuGroup.open();
    defer pmu.close();

    const addr_class = @intFromPtr(&cand.ascii_class);
    const addr_subseq = @intFromPtr(&cand.is_subseq_ci);
    const addr_score = @intFromPtr(&cand.score_subseq_ci);

    var meta_buf: [768]u8 = undefined;
    const meta = std.fmt.bufPrint(&meta_buf, "{{\"meta\":true,\"pinned\":{},\"cpu\":{d},\"pmu_type\":{d},\"pmu_events\":{d},\"paths\":{d},\"corpus_bytes\":{d},\"trials\":{d},\"pad_tag\":{d},\"addr_class_mod4096\":{d},\"addr_subseq_mod4096\":{d},\"addr_score_mod4096\":{d},\"freq_khz_before\":{d},\"temp_mc_before\":{d}}}\n", .{
        pinned, actual_cpu, pmu.pmu_type, pmu.len, num_paths, corpus.len, num_trials, pad_tag,
        addr_class % 4096, addr_subseq % 4096, addr_score % 4096, freq_before, temp_before,
    }) catch return;
    writeAll(1, meta);

    var samples: [MAX_TRIALS]PmuSample = undefined;

    // 1. ascii_class over entire runtime corpus (~180K unique bytes/trial, noinline)
    {
        var chk: u64 = 0;
        for (0..WARMUP_TRIALS) |_| chk = runAsciiClass(corpus);
        for (0..num_trials) |t| {
            pmu.start();
            const t0 = monotonicNs();
            chk = runAsciiClass(corpus);
            const dt = monotonicNs() - t0;
            samples[t] = pmu.stop(dt);
        }
        emitWorkloadJson("ascii_class", corpus.len, chk, samples[0..num_trials]);
    }

    // 2. boundary_bonus over adjacent pairs (~180K calls/trial, noinline)
    {
        var chk: u64 = 0;
        for (0..WARMUP_TRIALS) |_| chk = runBoundaryBonus(classes);
        for (0..num_trials) |t| {
            pmu.start();
            const t0 = monotonicNs();
            chk = runBoundaryBonus(classes);
            const dt = monotonicNs() - t0;
            samples[t] = pmu.stop(dt);
        }
        emitWorkloadJson("boundary_bonus", classes.len - 1, chk, samples[0..num_trials]);
    }

    // 3. score_subseq_ci over 4,096 real paths x 8 queries (32,768 unique pairs/trial, noinline)
    {
        var chk: u64 = 0;
        for (0..WARMUP_TRIALS) |_| chk = runScoreSubseq(paths);
        for (0..num_trials) |t| {
            pmu.start();
            const t0 = monotonicNs();
            chk = runScoreSubseq(paths);
            const dt = monotonicNs() - t0;
            samples[t] = pmu.stop(dt);
        }
        emitWorkloadJson("score_subseq_ci", @as(u64, NEEDLES.len) * @as(u64, paths.len), chk, samples[0..num_trials]);
    }

    // 4. is_subseq_ci over 4,096 real paths x 8 queries (32,768 unique pairs/trial, noinline)
    {
        var chk: u64 = 0;
        for (0..WARMUP_TRIALS) |_| chk = runIsSubseq(paths);
        for (0..num_trials) |t| {
            pmu.start();
            const t0 = monotonicNs();
            chk = runIsSubseq(paths);
            const dt = monotonicNs() - t0;
            samples[t] = pmu.stop(dt);
        }
        emitWorkloadJson("is_subseq_ci", @as(u64, NEEDLES.len) * @as(u64, paths.len), chk, samples[0..num_trials]);
    }

    const freq_after = readSysInt("/sys/devices/system/cpu/cpu4/cpufreq/scaling_cur_freq");
    const temp_after = readSysInt("/sys/class/thermal/thermal_zone0/temp");
    const end_meta = std.fmt.bufPrint(&meta_buf, "{{\"end\":true,\"freq_khz_after\":{d},\"temp_mc_after\":{d}}}\n", .{ freq_after, temp_after }) catch return;
    writeAll(1, end_meta);
}
