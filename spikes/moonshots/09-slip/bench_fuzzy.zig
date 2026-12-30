//! Pinned Apple M1 Firestorm P-Core (CPU 4) PMU Benchmark Harness for SLIP.
//! Measures exact hardware CPU_CYCLES, INSTRUCTIONS, BRANCH_INSTRUCTIONS,
//! BRANCH_MISSES (via apple_firestorm_pmu perf_event_open) and monotonic ns
//! across 30 trials per workload on a real ~/guix fuzzy-search path corpus.
const std = @import("std");
const linux = std.os.linux;
const cand = @import("candidate_malm.zig");

const TARGET_CPU: u32 = 4; // Firestorm P-core 0 on Apple M1 (CPUs 4-7)
const WARMUP_TRIALS: usize = 3;
const NUM_TRIALS: usize = 30;

// ---------------------------------------------------------------------------
// Real ~/guix path & mixed-identifier corpus (64 haystacks x 16 queries)
// ---------------------------------------------------------------------------
const HAYSTACKS = [_][]const u8{
    "projects/malm/lib/alg/fuzzy_core.malm",
    "projects/malm/lib/alg/dirty_clip.malm",
    "projects/malm/lib/alg/syntax_core.malm",
    "projects/malm/lib/alg/prefix_index.malm",
    "projects/malm/lib/alg/radix_core.malm",
    "projects/malm/lib/alg/diff_core.malm",
    "projects/malm/lib/alg/fenwick.malm",
    "projects/malm/lib/alg/lru_core.malm",
    "projects/segel/src/render/sgtg2_core.malm",
    "projects/segel/src/render/clip.malm",
    "projects/segel/src/render/ttf_math.malm",
    "projects/segel/src/render/ui_motion.malm",
    "projects/segel/src/render/scene_state.malm",
    "projects/segel/src/render/glass.malm",
    "projects/segel/src/input/touchpad.malm",
    "projects/segel/src/input/router.malm",
    "projects/segel/src/native/draw_list.zig",
    "projects/segel/src/native/wl_wire.malm",
    "projects/segel/src/bridge/dbus_wire.malm",
    "projects/kaj/src/vt_pane.zig",
    "projects/kaj/src/kitty_gfx_core.malm",
    "projects/kaj/src/lifecycle_core.malm",
    "projects/kaj/src/phone_sync.malm",
    "projects/tern/src/core/fold_core.malm",
    "projects/tern/src/vim/motion_kernel.malm",
    "projects/skal/native/frecency_core.malm",
    "projects/skal/native/width_core.malm",
    "projects/virke/src/perf.zig",
    "projects/virke/src/bench.zig",
    "projects/virke/src/sim.zig",
    "projects/virke/src/sgtg2.zig",
    "projects/ane-d/src/governor_core.malm",
    "desktop/build/biogate/src/cap_policy.malm",
    "desktop/build/biogate/src/sao_session.malm",
    "desktop/build/j313-sched/src/j313_sched.bpf.c",
    "desktop/build/obs-sampler/src/sched_policy_core.malm",
    "desktop/build/roder/src/roder_engine.malm",
    "desktop/build/beatdrop/pw/src/sink_policy.malm",
    "desktop/bin/builder-prebuild",
    "desktop/bin/compiler-facts",
    "modules/engstrand/asahi/boot.scm",
    "modules/engstrand/build/m1n1.scm",
    "CamelCaseHandler_v2/HTTP2StreamParser.zig",
    "AppleM1FirestormPMU/Counters2026_v3.zig",
    "Z3BitVectorSolver/QF_BV_EquivProof.smt2",
    "Stage2MMU_16K_Granule/VTTBR_EL2_CoW.S",
    "MapElitesArchive/Gen042_Survivor_07.edn",
    "ReFlexRefinement/FlexibleLoopInvariant.lean",
    "src/UI/WindowManager/FocusRingV2.clj",
    "lib/crypto/FNV1a_64bit_HashTable.c",
    "docs/moonshots/09-slip-rfc.md",
    "docs/moonshots/01-kol-rfc.md",
    "  tab\tseparated\r\n  Mixed123_ASCII/Path-99.txt",
    "   leading spaces and\tCamelCase99/Item007.json",
    "UPPERCASE_CONFIG_2026/KERNEL_PARAM_MAX_4096.conf",
    "0123456789/alpha_BETA_gamma/delta-EPSILON.rs",
    "a/b/c/d/e/f/g/h/i/j/k/l/m/n/o/p/q/r/s/t/u/v/w/x",
    "projects/jjui/src/malm/keymap_core.malm",
    "projects/jjui/src/malm/layout_core.malm",
    "projects/jjui/src/malm/parser_core.malm",
    "projects/oilfm/src/session_core.malm",
    "projects/spejare/malm/spejare_gate.malm",
    "projects/varv/src/varv/super/workspace.clj",
    "projects/snabb/src/snabb/facts/datalog.clj",
};

const NEEDLES = [_][]const u8{
    "fuzz",
    "sgtg",
    "clip",
    "malm",
    "capPol",
    "vt_p",
    "perf",
    "m1n1",
    "http2",
    "z3bv",
    "cow",
    "slip",
    "mix99",
    "abc",
    "j313",
    "zz_nomatch_qq",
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

fn readFileSmall(path: [*:0]const u8, buf: []u8) ?[]u8 {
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
    const s = readFileSmall("/sys/bus/event_source/devices/apple_firestorm_pmu/type", &buf) orelse return 0;
    return std.fmt.parseInt(u32, std.mem.trim(u8, s, " \r\n\t"), 10) catch 0;
}

fn readSysInt(path: [*:0]const u8) i64 {
    var buf: [64]u8 = undefined;
    const s = readFileSmall(path, &buf) orelse return -1;
    return std.fmt.parseInt(i64, std.mem.trim(u8, s, " \r\n\t"), 10) catch -1;
}

const PmuSample = struct {
    ns: u64,
    cycles: u64,
    instructions: u64,
    branches: u64,
    branch_misses: u64,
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
        if (g.len < 4) return .{ .ns = elapsed_ns, .cycles = 0, .instructions = 0, .branches = 0, .branch_misses = 0 };
        _ = linux.ioctl(g.fds[0], linux.PERF.EVENT_IOC.DISABLE, linux.PERF.IOC_FLAG_GROUP);
        var buf: [7]u64 = .{ 0, 0, 0, 0, 0, 0, 0 };
        const want = 7 * @sizeOf(u64);
        const n = linux.read(g.fds[0], @ptrCast(&buf), want);
        if (linux.errno(n) != .SUCCESS or n != want or buf[2] == 0) {
            return .{ .ns = elapsed_ns, .cycles = 0, .instructions = 0, .branches = 0, .branch_misses = 0 };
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
        };
    }
};

// ---------------------------------------------------------------------------
// Workloads (all prevent dead-code elimination via checksum + doNotOptimizeAway)
// ---------------------------------------------------------------------------
noinline fn runAsciiClass(corpus: []const u8, reps: usize) u64 {
    var acc: u64 = 0;
    for (0..reps) |_| {
        for (corpus) |b| {
            acc +%= @as(u64, cand.ascii_class(b));
        }
    }
    std.mem.doNotOptimizeAway(&acc);
    return acc;
}

noinline fn runBoundaryBonus(classes: []const u8, reps: usize) u64 {
    var acc: u64 = 0;
    const n = classes.len - 1;
    for (0..reps) |_| {
        var i: usize = 0;
        while (i < n) : (i += 1) {
            const bonus = cand.boundary_bonus(classes[i], classes[i + 1]);
            acc +%= @as(u64, @bitCast(@as(i64, bonus)));
        }
    }
    std.mem.doNotOptimizeAway(&acc);
    return acc;
}

noinline fn runScoreSubseq(reps: usize) u64 {
    var acc: u64 = 0;
    for (0..reps) |_| {
        for (NEEDLES) |needle| {
            for (HAYSTACKS) |hay| {
                if (cand.score_subseq_ci(needle, hay)) |sc| {
                    acc = acc *% 1315423911 +% @as(u64, @bitCast(@as(i64, sc)));
                } else {
                    acc ^= 0x9e3779b97f4a7c15;
                }
            }
        }
    }
    std.mem.doNotOptimizeAway(&acc);
    return acc;
}

noinline fn runIsSubseq(reps: usize) u64 {
    var acc: u64 = 0;
    for (0..reps) |_| {
        for (NEEDLES) |needle| {
            for (HAYSTACKS) |hay| {
                if (cand.is_subseq_ci(needle, hay)) {
                    acc +%= 1;
                }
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
    var buf: [16384]u8 = undefined;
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
        append(&buf, &pos, std.fmt.bufPrint(&tmp, "[{d},{d},{d},{d},{d}]", .{ s.ns, s.cycles, s.instructions, s.branches, s.branch_misses }) catch return);
    }
    append(&buf, &pos, "]}\n");
    writeAll(1, buf[0..pos]);
}

pub fn main() !void {
    const pinned = pinToCpu(TARGET_CPU);
    const actual_cpu = currentCpu();
    const freq_before = readSysInt("/sys/devices/system/cpu/cpu4/cpufreq/scaling_cur_freq");
    const temp_before = readSysInt("/sys/class/thermal/thermal_zone0/temp");

    var pmu = PmuGroup.open();
    defer pmu.close();

    // Flatten corpus into a contiguous buffer for micro-kernel benchmarks
    var corpus_buf: [8192]u8 = undefined;
    var corpus_len: usize = 0;
    for (HAYSTACKS) |h| {
        if (corpus_len + h.len + 1 <= corpus_buf.len) {
            @memcpy(corpus_buf[corpus_len .. corpus_len + h.len], h);
            corpus_len += h.len;
            corpus_buf[corpus_len] = '\n';
            corpus_len += 1;
        }
    }
    const corpus = corpus_buf[0..corpus_len];

    // Precompute class sequence using candidate's ascii_class (checked by checksum!)
    var cls_buf: [8192]u8 = undefined;
    for (corpus, 0..) |b, i| {
        cls_buf[i] = cand.ascii_class(b);
    }
    const classes = cls_buf[0..corpus_len];

    // Meta line
    var meta_buf: [512]u8 = undefined;
    const meta = std.fmt.bufPrint(&meta_buf, "{{\"meta\":true,\"pinned\":{},\"cpu\":{d},\"pmu_type\":{d},\"pmu_events\":{d},\"corpus_bytes\":{d},\"freq_khz_before\":{d},\"temp_mc_before\":{d}}}\n", .{
        pinned, actual_cpu, pmu.pmu_type, pmu.len, corpus_len, freq_before, temp_before,
    }) catch return;
    writeAll(1, meta);

    // 1. ascii_class micro-benchmark: 200 reps * corpus_len (~480K calls / trial)
    {
        const reps: usize = 200;
        var samples: [NUM_TRIALS]PmuSample = undefined;
        var chk: u64 = 0;
        for (0..WARMUP_TRIALS) |_| chk = runAsciiClass(corpus, reps);
        for (0..NUM_TRIALS) |t| {
            pmu.start();
            const t0 = monotonicNs();
            chk = runAsciiClass(corpus, reps);
            const dt = monotonicNs() - t0;
            samples[t] = pmu.stop(dt);
        }
        emitWorkloadJson("ascii_class", @as(u64, reps) * @as(u64, corpus_len), chk, &samples);
    }

    // 2. boundary_bonus micro-benchmark: 200 reps * (corpus_len - 1)
    {
        const reps: usize = 200;
        var samples: [NUM_TRIALS]PmuSample = undefined;
        var chk: u64 = 0;
        for (0..WARMUP_TRIALS) |_| chk = runBoundaryBonus(classes, reps);
        for (0..NUM_TRIALS) |t| {
            pmu.start();
            const t0 = monotonicNs();
            chk = runBoundaryBonus(classes, reps);
            const dt = monotonicNs() - t0;
            samples[t] = pmu.stop(dt);
        }
        emitWorkloadJson("boundary_bonus", @as(u64, reps) * @as(u64, corpus_len - 1), chk, &samples);
    }

    // 3. score_subseq_ci E2E benchmark: 80 reps * 1024 (needle, hay) pairs (~82K matches / trial)
    {
        const reps: usize = 80;
        var samples: [NUM_TRIALS]PmuSample = undefined;
        var chk: u64 = 0;
        for (0..WARMUP_TRIALS) |_| chk = runScoreSubseq(reps);
        for (0..NUM_TRIALS) |t| {
            pmu.start();
            const t0 = monotonicNs();
            chk = runScoreSubseq(reps);
            const dt = monotonicNs() - t0;
            samples[t] = pmu.stop(dt);
        }
        emitWorkloadJson("score_subseq_ci", @as(u64, reps) * @as(u64, NEEDLES.len * HAYSTACKS.len), chk, &samples);
    }

    // 4. is_subseq_ci E2E benchmark: 120 reps * 1024 (needle, hay) pairs (~123K checks / trial)
    {
        const reps: usize = 120;
        var samples: [NUM_TRIALS]PmuSample = undefined;
        var chk: u64 = 0;
        for (0..WARMUP_TRIALS) |_| chk = runIsSubseq(reps);
        for (0..NUM_TRIALS) |t| {
            pmu.start();
            const t0 = monotonicNs();
            chk = runIsSubseq(reps);
            const dt = monotonicNs() - t0;
            samples[t] = pmu.stop(dt);
        }
        emitWorkloadJson("is_subseq_ci", @as(u64, reps) * @as(u64, NEEDLES.len * HAYSTACKS.len), chk, &samples);
    }

    const freq_after = readSysInt("/sys/devices/system/cpu/cpu4/cpufreq/scaling_cur_freq");
    const temp_after = readSysInt("/sys/class/thermal/thermal_zone0/temp");
    const end_meta = std.fmt.bufPrint(&meta_buf, "{{\"end\":true,\"freq_khz_after\":{d},\"temp_mc_after\":{d}}}\n", .{ freq_after, temp_after }) catch return;
    writeAll(1, end_meta);
}
