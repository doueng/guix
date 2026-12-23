// J313 sched_ext closed-loop thermal, battery & PSI policy FSM for obs-sampler.
//
// Reads 5+ pre-opened sysfs/procfs fds via pread(fd, ..., 0) every 2 s active
// (10 s idle) with zero directory scans and zero SQLite I/O, and publishes
// locklessly into j313-schedd's mmap'd policy_map, whose fd the daemon hands
// over its map socket (handoff.zig).
const std = @import("std");
const linux = std.os.linux;
const mem = std.mem;
const core = @import("sched_policy_core_malm.zig");
const handoff = @import("j313_handoff");

pub const Regime = enum(u32) {
    cool_ac = @intFromEnum(core.Regime.cool_ac),
    cool_bat = @intFromEnum(core.Regime.cool_bat),
    warm = @intFromEnum(core.Regime.warm),
    hot_stress = @intFromEnum(core.Regime.hot_stress),

    fn toCore(self: Regime) core.Regime {
        return @enumFromInt(@intFromEnum(self));
    }

    fn fromCore(r: core.Regime) Regime {
        return @enumFromInt(@intFromEnum(r));
    }

    pub fn name(self: Regime) []const u8 {
        return switch (self) {
            .cool_ac => "cool-ac",
            .cool_bat => "cool-bat",
            .warm => "warm",
            .hot_stress => "hot-stress",
        };
    }

    pub fn batchSliceUs(self: Regime) u32 {
        return core.batch_slice_us(self.toCore());
    }

    pub fn allowPSpill(self: Regime) u32 {
        return core.allow_p_spill(self.toCore());
    }
};

pub const policy_flag_psi_high: u32 = core.policy_flag_psi_high;
pub const policy_flag_on_bat: u32 = core.policy_flag_on_bat;
pub const policy_flag_pinned: u32 = core.policy_flag_pinned;

/// Matches desktop/build/j313-sched/src/j313_abi.h struct j313_policy byte-for-byte.
pub const PolicyMap = extern struct {
    seq: u32 = 0,
    regime: u32 = @intFromEnum(Regime.cool_bat),
    batch_slice_us: u32 = 4000,
    allow_p_spill: u32 = 0,
    p_cap_hint: u32 = 0,
    flags: u32 = 0,
    updated_ns: u64 = 0,
    e_cap_hint: u32 = 0,
    reserved: [7]u32 = @splat(0),

    pub fn publish(self: *volatile PolicyMap, next: PolicyMap) void {
        const s = @atomicLoad(u32, @as(*const u32, @ptrCast(@volatileCast(&self.seq))), .monotonic);
        @atomicStore(u32, @as(*u32, @ptrCast(@volatileCast(&self.seq))), s +% 1, .release);
        self.regime = next.regime;
        self.batch_slice_us = next.batch_slice_us;
        self.allow_p_spill = next.allow_p_spill;
        self.p_cap_hint = next.p_cap_hint;
        self.flags = next.flags;
        self.updated_ns = next.updated_ns;
        self.e_cap_hint = next.e_cap_hint;
        @atomicStore(u32, @as(*u32, @ptrCast(@volatileCast(&self.seq))), s +% 2, .release);
    }

    pub fn isPinned(self: *const volatile PolicyMap) bool {
        return (self.flags & policy_flag_pinned) != 0;
    }
};

comptime {
    if (@sizeOf(PolicyMap) != 64) @compileError("PolicyMap ABI mismatch: expected 64 bytes");
    if (@offsetOf(PolicyMap, "updated_ns") != 24) @compileError("PolicyMap.updated_ns offset mismatch");
    if (@offsetOf(PolicyMap, "e_cap_hint") != 32) @compileError("PolicyMap.e_cap_hint offset mismatch");
}

pub const Sample = struct {
    now_ns: u64,
    on_ac: bool,
    heatpipe_w: f64,
    temp_max_c: f64,
    mem_psi_some_avg10: f64,
};

pub const dwell_ns: u64 = core.dwell_ns; // 15 s hysteresis dwell before cooling down
pub const ewma_tau_s: f64 = core.ewma_tau_s;

pub const Fsm = struct {
    core_state: core.Fsm = .{},
    heatpipe_ewma_w: f64 = 0.0,

    pub fn step(self: *Fsm, s: Sample) struct { regime: Regime, changed: bool, policy: PolicyMap } {
        // 10 s EWMA of Heatpipe Power (kept outside Z3 hysteresis core)
        if (!self.core_state.has_sample) {
            self.heatpipe_ewma_w = s.heatpipe_w;
        } else if (s.now_ns > self.core_state.last_ns) {
            const dt_s = @as(f64, @floatFromInt(s.now_ns - self.core_state.last_ns)) / 1e9;
            const alpha = dt_s / (ewma_tau_s + dt_s);
            self.heatpipe_ewma_w = alpha * s.heatpipe_w + (1.0 - alpha) * self.heatpipe_ewma_w;
        }

        const out = core.fsm_step(&self.core_state, .{
            .now_ns = s.now_ns,
            .on_ac = s.on_ac,
            .heatpipe_ewma_w = self.heatpipe_ewma_w,
            .temp_max_c = s.temp_max_c,
            .mem_psi_some_avg10 = s.mem_psi_some_avg10,
        });
        const reg = Regime.fromCore(out.regime);
        const pol = PolicyMap{
            .regime = @intFromEnum(reg),
            .batch_slice_us = out.slice_us,
            .allow_p_spill = out.p_spill,
            .p_cap_hint = 0,
            .flags = out.flags,
            .updated_ns = out.updated_ns,
            .e_cap_hint = out.e_cap,
        };
        return .{ .regime = reg, .changed = out.changed, .policy = pol };
    }
};

// ---- Fast pre-opened sensor fds (zero directory scans per tick) ----

pub fn parsePsiAvg10(text: []const u8) f64 {
    var lines = mem.splitScalar(u8, text, '\n');
    while (lines.next()) |line| {
        if (!mem.startsWith(u8, line, "some ")) continue;
        const idx = mem.indexOf(u8, line, "avg10=") orelse return 0.0;
        const rest = line[idx + 6 ..];
        const end = mem.indexOfAny(u8, rest, " \t\r\n") orelse rest.len;
        return std.fmt.parseFloat(f64, rest[0..end]) catch 0.0;
    }
    return 0.0;
}

fn preadBuf(fd: i32, buf: []u8) ?[]const u8 {
    if (fd < 0) return null;
    const rc = linux.pread(fd, buf.ptr, buf.len, 0);
    if (linux.errno(rc) != .SUCCESS or rc == 0) return null;
    return mem.trim(u8, buf[0..rc], " \r\n\t");
}

fn openRo(path: [*:0]const u8) i32 {
    const rc = linux.open(path, .{ .ACCMODE = .RDONLY, .CLOEXEC = true }, 0);
    if (linux.errno(rc) != .SUCCESS) return -1;
    return @intCast(rc);
}

const page_size: usize = 16384;

pub const Loop = struct {
    fsm: Fsm = .{},
    ac_fd: i32 = -1,
    heatpipe_fd: i32 = -1,
    temp_fds: [8]i32 = @splat(-1),
    temp_len: usize = 0,
    psi_mem_fd: i32 = -1,
    /// Without j313-schedd (or its socket) this holds nothing and the loop
    /// still runs; it only stops publishing.
    maps: handoff.Client = .{ .path = "/run/" ++ handoff.socket_run_path, .want = handoff.Slot.policy_map.bit() },
    map_ptr: ?*volatile PolicyMap = null,
    sensors_discovered: bool = false,

    pub fn discover(self: *Loop) void {
        if (self.sensors_discovered) return;
        self.sensors_discovered = true;
        self.ac_fd = openRo("/sys/class/power_supply/macsmc-ac/online");
        self.psi_mem_fd = openRo("/proc/pressure/memory");

        // Scan /sys/class/hwmon/hwmon* once to pre-open Heatpipe Power & temp/hotspot inputs.
        const hdir = linux.open("/sys/class/hwmon", .{ .ACCMODE = .RDONLY, .DIRECTORY = true, .CLOEXEC = true }, 0);
        if (linux.errno(hdir) != .SUCCESS) return;
        const hfd: i32 = @intCast(hdir);
        defer _ = linux.close(hfd);

        var dbuf: [8192]u8 align(8) = undefined;
        while (true) {
            const n = linux.getdents64(hfd, &dbuf, dbuf.len);
            if (linux.errno(n) != .SUCCESS or n == 0) break;
            var off: usize = 0;
            while (off < n) {
                const reclen = mem.readInt(u16, dbuf[off + 16 ..][0..2], .little);
                const dname = mem.sliceTo(dbuf[off + 19 .. off + reclen], 0);
                off += reclen;
                if (mem.eql(u8, dname, ".") or mem.eql(u8, dname, "..")) continue;
                self.scanHwmonDir(dname);
            }
        }
    }

    fn scanHwmonDir(self: *Loop, dname: []const u8) void {
        var pbuf: [256]u8 = undefined;
        const dir_path = std.fmt.bufPrintSentinel(&pbuf, "/sys/class/hwmon/{s}", .{dname}, 0) catch return;
        const rc = linux.open(dir_path, .{ .ACCMODE = .RDONLY, .DIRECTORY = true, .CLOEXEC = true }, 0);
        if (linux.errno(rc) != .SUCCESS) return;
        const dfd: i32 = @intCast(rc);
        defer _ = linux.close(dfd);

        var fbuf: [8192]u8 align(8) = undefined;
        while (true) {
            const n = linux.getdents64(dfd, &fbuf, fbuf.len);
            if (linux.errno(n) != .SUCCESS or n == 0) break;
            var off: usize = 0;
            while (off < n) {
                const reclen = mem.readInt(u16, fbuf[off + 16 ..][0..2], .little);
                const fname = mem.sliceTo(fbuf[off + 19 .. off + reclen], 0);
                off += reclen;
                if (!mem.endsWith(u8, fname, "_label")) continue;

                var lpath: [256]u8 = undefined;
                const lp = std.fmt.bufPrintSentinel(&lpath, "/sys/class/hwmon/{s}/{s}", .{ dname, fname }, 0) catch continue;
                const lfd = openRo(lp);
                if (lfd < 0) continue;
                var lb: [64]u8 = undefined;
                const label = preadBuf(lfd, &lb) orelse "";
                _ = linux.close(lfd);

                var ipath: [256]u8 = undefined;
                const stem = fname[0 .. fname.len - 6];
                const ip = std.fmt.bufPrintSentinel(&ipath, "/sys/class/hwmon/{s}/{s}_input", .{ dname, stem }, 0) catch continue;

                if (mem.eql(u8, label, "Heatpipe Power") and self.heatpipe_fd < 0) {
                    self.heatpipe_fd = openRo(ip);
                } else if ((std.ascii.findIgnoreCase(label, "temp") != null or
                    std.ascii.findIgnoreCase(label, "hotspot") != null) and
                    self.temp_len < self.temp_fds.len)
                {
                    const tfd = openRo(ip);
                    if (tfd >= 0) {
                        self.temp_fds[self.temp_len] = tfd;
                        self.temp_len += 1;
                    }
                }
            }
        }
    }

    fn ensureMap(self: *Loop, now_ns: u64) void {
        switch (self.maps.refresh(now_ns)) {
            // Unchanged: keep the mapping, or retry an mmap that failed.
            .none => if (self.map_ptr != null or !self.maps.held()) return,
            // A mapping outlives its fd and still takes writes the dead (or
            // replaced) daemon's scheduler never reads, so drop it at once.
            .lost => return self.unmap(),
            .attached, .new_generation => self.unmap(),
        }
        const prot: u32 = 0x1 | 0x2; // PROT_READ | PROT_WRITE
        const mrc = linux.mmap(null, page_size, @bitCast(prot), .{ .TYPE = .SHARED }, self.maps.fd(.policy_map), 0);
        if (linux.errno(mrc) != .SUCCESS) return;
        self.map_ptr = @ptrFromInt(mrc);
    }

    fn unmap(self: *Loop) void {
        if (self.map_ptr) |ptr| _ = linux.munmap(@ptrCast(@volatileCast(ptr)), page_size);
        self.map_ptr = null;
    }

    pub fn deinit(self: *Loop) void {
        self.unmap();
        self.maps.reset();
    }

    pub const TickResult = struct {
        regime: Regime,
        changed: bool,
        allow_p_spill: bool,
        heatpipe_ewma_mw: i64,
        idle_hint: bool,
    };

    pub fn tick(self: *Loop, now_ns: u64, cpu_pct: f64) TickResult {
        self.discover();
        self.ensureMap(now_ns);

        var buf: [256]u8 = undefined;
        const on_ac = if (preadBuf(self.ac_fd, &buf)) |s| mem.eql(u8, s, "1") else true;
        const heatpipe_w = if (preadBuf(self.heatpipe_fd, &buf)) |s|
            (@as(f64, @floatFromInt(std.fmt.parseInt(u64, s, 10) catch 0)) / 1_000_000.0)
        else
            0.0;
        var temp_max_c: f64 = 0.0;
        for (self.temp_fds[0..self.temp_len]) |tfd| {
            if (preadBuf(tfd, &buf)) |s| {
                const mc = std.fmt.parseInt(u64, s, 10) catch 0;
                const c = @as(f64, @floatFromInt(mc)) / 1000.0;
                if (c > temp_max_c) temp_max_c = c;
            }
        }
        const psi_avg10 = if (preadBuf(self.psi_mem_fd, &buf)) |s| parsePsiAvg10(s) else 0.0;

        const res = self.fsm.step(.{
            .now_ns = now_ns,
            .on_ac = on_ac,
            .heatpipe_w = heatpipe_w,
            .temp_max_c = temp_max_c,
            .mem_psi_some_avg10 = psi_avg10,
        });

        if (self.map_ptr) |ptr| {
            if (!ptr.isPinned()) {
                ptr.publish(res.policy);
            }
        }

        return .{
            .regime = res.regime,
            .changed = res.changed,
            .allow_p_spill = res.policy.allow_p_spill != 0,
            .heatpipe_ewma_mw = @intFromFloat(@round(self.fsm.heatpipe_ewma_w * 1000.0)),
            .idle_hint = (cpu_pct < 15.0 and heatpipe_w < 2.0 and psi_avg10 < 1.0),
        };
    }
};

test "FSM immediate escalation, 15s hysteresis dwell, and PSI instant brake" {
    const t = std.testing;
    var fsm = Fsm{};

    // Start cool on AC -> COOL_AC with P-spill enabled
    var r = fsm.step(.{ .now_ns = 1_000_000_000, .on_ac = true, .heatpipe_w = 2.0, .temp_max_c = 35.0, .mem_psi_some_avg10 = 0.0 });
    try t.expectEqual(Regime.cool_ac, r.regime);
    try t.expectEqual(@as(u32, 1), r.policy.allow_p_spill);
    try t.expectEqual(@as(u32, 6000), r.policy.batch_slice_us);

    // Unplug AC -> COOL_BAT only once macsmc-ac has read 0 for 10 s (no 2-4 s chatter)
    r = fsm.step(.{ .now_ns = 3_000_000_000, .on_ac = false, .heatpipe_w = 2.0, .temp_max_c = 35.0, .mem_psi_some_avg10 = 0.0 });
    try t.expectEqual(Regime.cool_ac, r.regime);
    r = fsm.step(.{ .now_ns = 13_000_000_000, .on_ac = false, .heatpipe_w = 2.0, .temp_max_c = 35.0, .mem_psi_some_avg10 = 0.0 });
    try t.expectEqual(Regime.cool_bat, r.regime);
    try t.expectEqual(@as(u32, 0), r.policy.allow_p_spill);

    // Plug back in & spike temperature >= 60C -> immediate WARM (keeps P-spill on AC/warm)
    r = fsm.step(.{ .now_ns = 15_000_000_000, .on_ac = true, .heatpipe_w = 4.0, .temp_max_c = 61.0, .mem_psi_some_avg10 = 0.0 });
    try t.expectEqual(Regime.warm, r.regime);
    try t.expectEqual(@as(u32, 3000), r.policy.batch_slice_us);
    try t.expectEqual(@as(u32, 1), r.policy.allow_p_spill);

    // Drop below 55C & <7.5W -> must stay WARM for 15s dwell (anti-chatter)
    r = fsm.step(.{ .now_ns = 17_000_000_000, .on_ac = true, .heatpipe_w = 2.0, .temp_max_c = 44.0, .mem_psi_some_avg10 = 0.0 });
    try t.expectEqual(Regime.warm, r.regime);
    r = fsm.step(.{ .now_ns = 30_000_000_000, .on_ac = true, .heatpipe_w = 2.0, .temp_max_c = 44.0, .mem_psi_some_avg10 = 0.0 });
    try t.expectEqual(Regime.warm, r.regime); // 13s < 15s
    r = fsm.step(.{ .now_ns = 32_500_000_000, .on_ac = true, .heatpipe_w = 2.0, .temp_max_c = 44.0, .mem_psi_some_avg10 = 0.0 });
    try t.expectEqual(Regime.cool_ac, r.regime); // 15.5s >= 15s -> cooled down!

    // Instant memory PSI > 10% jump straight to HOT_STRESS (earlyoom storm brake)
    r = fsm.step(.{ .now_ns = 34_000_000_000, .on_ac = true, .heatpipe_w = 3.0, .temp_max_c = 40.0, .mem_psi_some_avg10 = 14.5 });
    try t.expectEqual(Regime.hot_stress, r.regime);
    try t.expectEqual(@as(u32, 2000), r.policy.batch_slice_us);
    try t.expectEqual(@as(u32, 0), r.policy.allow_p_spill);
    try t.expect((r.policy.flags & policy_flag_psi_high) != 0);

    // Cool down from HOT_STRESS requires PSI < 2% + <11W + <65C for 15s -> goes to WARM first
    r = fsm.step(.{ .now_ns = 36_000_000_000, .on_ac = true, .heatpipe_w = 3.0, .temp_max_c = 40.0, .mem_psi_some_avg10 = 0.5 });
    try t.expectEqual(Regime.hot_stress, r.regime);
    r = fsm.step(.{ .now_ns = 51_500_000_000, .on_ac = true, .heatpipe_w = 3.0, .temp_max_c = 40.0, .mem_psi_some_avg10 = 0.5 });
    try t.expectEqual(Regime.warm, r.regime);
}

// Promise: background work on the E-cores runs at full speed only in COOL_AC;
// in every other regime the published hint keeps it off the 2064 MHz operating
// point without dropping it below 1704 MHz.
// Oracle: the kernel's own arithmetic, schedutil's 25% headroom rounded up to
// an E-cluster operating point, applied to what a reader of the map sees.
test "published E-core hint holds background work at 1704 MHz outside COOL_AC (seeded property)" {
    const t = std.testing;
    const e_opps_mhz = [_]u32{ 600, 972, 1332, 1704, 2064 };
    var reach_regime: [4]usize = @splat(0);
    var reach_cap_lifted: usize = 0;
    var seed: u64 = 0;
    while (seed < 512) : (seed += 1) {
        errdefer std.debug.print("failing seed {d}\n", .{seed});
        var prng = std.Random.DefaultPrng.init(seed);
        const r = prng.random();
        var fsm = Fsm{};
        var page: PolicyMap = .{};
        // Swarm: each seed picks how often each sensor moves, so some runs sit
        // long enough in one state to serve the 15 s dwell.
        const flip = [_]u8{ 0, 2, 20, 60 };
        const p_ac = flip[r.uintLessThan(usize, 4)];
        const p_heat = flip[r.uintLessThan(usize, 4)];
        const p_psi = flip[r.uintLessThan(usize, 4)];
        var s: Sample = .{ .now_ns = 1, .on_ac = r.boolean(), .heatpipe_w = 2.0, .temp_max_c = 40.0, .mem_psi_some_avg10 = 0.0 };
        var was_capped = false;
        for (0..200) |_| {
            s.now_ns += ([_]u64{ 2, 10 })[r.uintLessThan(usize, 2)] * 1_000_000_000;
            if (r.uintLessThan(u8, 100) < p_ac) s.on_ac = !s.on_ac;
            if (r.uintLessThan(u8, 100) < p_heat) {
                s.heatpipe_w = r.float(f64) * 20.0;
                s.temp_max_c = 30.0 + r.float(f64) * 60.0;
            }
            if (r.uintLessThan(u8, 100) < p_psi) s.mem_psi_some_avg10 = if (r.boolean()) 0.0 else r.float(f64) * 30.0;
            @as(*volatile PolicyMap, &page).publish(fsm.step(s).policy);

            const perf: u32 = if (page.e_cap_hint == 0) 1024 else page.e_cap_hint;
            try t.expect(perf <= 1024);
            const want_mhz = @min(2064, (perf + perf / 4) * 2064 / 1024);
            const mhz = for (e_opps_mhz) |opp| {
                if (opp >= want_mhz) break opp;
            } else unreachable;
            const cool_ac = page.regime == @intFromEnum(Regime.cool_ac);
            try t.expectEqual(@as(u32, if (cool_ac) 2064 else 1704), mhz);

            reach_regime[page.regime] += 1;
            if (was_capped and cool_ac) reach_cap_lifted += 1;
            was_capped = !cool_ac;
        }
    }
    for (reach_regime) |n| try t.expect(n > 1000);
    try t.expect(reach_cap_lifted > 0);
}

test "parsePsiAvg10 extracts avg10 from /proc/pressure/memory" {
    const t = std.testing;
    const text = "some avg10=12.34 avg60=3.21 avg300=1.00 total=99999\nfull avg10=1.50 avg60=0.40 avg300=0.10 total=1234\n";
    try t.expectApproxEqAbs(@as(f64, 12.34), parsePsiAvg10(text), 0.001);
    try t.expectApproxEqAbs(@as(f64, 0.0), parsePsiAvg10(""), 0.001);
}

// Map-following DST against a real handoff socket and real files.
// Promise: whenever obs-sampler has policy_map mapped, a publish lands in the
// map the live j313-schedd run hands out (never a dead run's, even when the
// new run's maps reuse the old inode); a daemon exit unmaps it at the next
// tick; and a live daemon is remapped within one probe interval.
test "policy_map writes follow j313-schedd respawns (seeded DST on a real handoff socket)" {
    const t = std.testing;
    const Fake = handoff.testing.FakeDaemon;
    var reach_respawn_followed: usize = 0;
    var reach_same_identity_followed: usize = 0;
    var reach_exit_unmapped: usize = 0;
    var reach_probe_waited: usize = 0;
    var seed: u64 = 0;
    while (seed < 64) : (seed += 1) {
        var prng = std.Random.DefaultPrng.init(seed);
        errdefer std.debug.print("failing seed {d}\n", .{seed});
        const r = prng.random();
        var d: Fake = .{};
        try d.init("obs-sampler-handoff", seed);
        defer d.deinit();
        if (r.boolean()) d.startFresh();
        var loop = Loop{ .maps = .{ .path = &d.sock, .want = handoff.Slot.policy_map.bit(), .wait_ms = 0 } };
        defer loop.deinit();
        // Swarm: per-seed weights over {fresh respawn, same-identity respawn, exit, pump, advance, tick}.
        var w: [6]u32 = undefined;
        for (&w) |*x| x.* = r.uintLessThan(u32, 6);
        w[3] += 1;
        w[5] += 1;
        const steps = ([_]u32{ 4, 40, 300 })[r.uintLessThan(usize, 3)];
        var now: u64 = 1_000_000_000;
        var marker: u64 = 1;
        var mapped_gen: u64 = 0;
        var exited_while_mapped = false;
        var same_identity = false;
        var step: u32 = 0;
        while (step < steps) : (step += 1) {
            var pick = r.uintLessThan(u32, blk: {
                var s: u32 = 0;
                for (w) |x| s += x;
                break :blk s;
            });
            var op: usize = 0;
            while (pick >= w[op]) : (op += 1) pick -= w[op];
            switch (op) {
                0, 1 => {
                    d.stop(r.boolean());
                    if (op == 1) d.startSameIdentity() else d.startFresh();
                    same_identity = op == 1;
                },
                2 => {
                    if (loop.map_ptr != null) exited_while_mapped = true;
                    d.stop(r.boolean());
                },
                3 => d.pump(),
                4 => now += ([_]u64{ 0, 1_000_000_000, 4_999_999_999, 5_000_000_000, 10_000_000_000 })[r.uintLessThan(usize, 5)],
                else => {
                    const prev_gen = mapped_gen;
                    loop.ensureMap(now);
                    if (loop.map_ptr) |p| {
                        // Safety: the write reaches the live run's map.
                        try t.expect(d.up());
                        marker += 1;
                        p.publish(.{ .updated_ns = marker });
                        var b: [8]u8 = undefined;
                        try t.expectEqual(@as(usize, 8), linux.pread(d.liveFd(.policy_map), &b, 8, @offsetOf(PolicyMap, "updated_ns")));
                        try t.expectEqual(marker, mem.readInt(u64, &b, .little));
                        try t.expectEqual(d.generation, Fake.markerOf(d.liveFd(.policy_map)));
                        mapped_gen = d.generation;
                        if (prev_gen != 0 and prev_gen != mapped_gen) {
                            if (same_identity) reach_same_identity_followed += 1 else reach_respawn_followed += 1;
                        }
                    } else {
                        if (exited_while_mapped and !d.up()) reach_exit_unmapped += 1;
                        if (d.up()) {
                            // Bounded latency: a live daemon is retried within one probe.
                            const c = &loop.maps;
                            try t.expect(c.pending or (c.last_probe_ns != null and now - c.last_probe_ns.? < c.probe_ns));
                            if (!c.pending) reach_probe_waited += 1;
                        }
                    }
                    exited_while_mapped = false;
                },
            }
        }
    }
    // Reach: respawns were followed (with and without inode reuse), exits unmapped, probes waited.
    try t.expect(reach_respawn_followed > 0);
    try t.expect(reach_same_identity_followed > 0);
    try t.expect(reach_exit_unmapped > 0);
    try t.expect(reach_probe_waited > 0);
}
