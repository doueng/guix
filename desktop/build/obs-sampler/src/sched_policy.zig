// J313 sched_ext closed-loop thermal, battery & PSI policy FSM for obs-sampler.
//
// Reads 5+ pre-opened sysfs/procfs fds via pread(fd, ..., 0) every 2 s active
// (10 s idle) with zero directory scans and zero SQLite I/O, and publishes
// locklessly into mmap'd /sys/fs/bpf/j313_sched/policy_map.
const std = @import("std");
const linux = std.os.linux;
const mem = std.mem;

pub const Regime = enum(u32) {
    cool_ac = 0,
    cool_bat = 1,
    warm = 2,
    hot_stress = 3,

    pub fn name(self: Regime) []const u8 {
        return switch (self) {
            .cool_ac => "cool-ac",
            .cool_bat => "cool-bat",
            .warm => "warm",
            .hot_stress => "hot-stress",
        };
    }

    pub fn batchSliceUs(self: Regime) u32 {
        return switch (self) {
            .cool_ac => 6000,
            .cool_bat => 4000,
            .warm => 3000,
            .hot_stress => 2000,
        };
    }

    pub fn allowPSpill(self: Regime) u32 {
        return if (self == .cool_ac) 1 else 0;
    }
};

pub const policy_flag_psi_high: u32 = 1 << 0;
pub const policy_flag_on_bat: u32 = 1 << 1;
pub const policy_flag_pinned: u32 = 1 << 2;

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

pub const dwell_ns: u64 = 15_000_000_000; // 15 s hysteresis dwell before cooling down
pub const ewma_tau_s: f64 = 10.0;

pub const Fsm = struct {
    regime: Regime = .cool_bat,
    heatpipe_ewma_w: f64 = 0.0,
    has_sample: bool = false,
    last_ns: u64 = 0,
    cool_since_ns: ?u64 = null,

    pub fn step(self: *Fsm, s: Sample) struct { regime: Regime, changed: bool, policy: PolicyMap } {
        const prev = self.regime;

        // 10 s EWMA of Heatpipe Power
        if (!self.has_sample) {
            self.heatpipe_ewma_w = s.heatpipe_w;
            self.has_sample = true;
            self.regime = if (s.on_ac) .cool_ac else .cool_bat;
        } else if (s.now_ns > self.last_ns) {
            const dt_s = @as(f64, @floatFromInt(s.now_ns - self.last_ns)) / 1e9;
            const alpha = dt_s / (ewma_tau_s + dt_s);
            self.heatpipe_ewma_w = alpha * s.heatpipe_w + (1.0 - alpha) * self.heatpipe_ewma_w;
        }
        self.last_ns = s.now_ns;

        const hp = self.heatpipe_ewma_w;
        const temp = s.temp_max_c;
        const psi = s.mem_psi_some_avg10;

        // Immediate escalations (solid arrows in Fig. 3).
        if (hp >= 9.0 or temp >= 58.0 or psi > 10.0) {
            self.regime = .hot_stress;
            self.cool_since_ns = null;
        } else switch (self.regime) {
            .cool_ac => {
                if (!s.on_ac) {
                    self.regime = if (hp >= 5.0 or temp >= 50.0) .warm else .cool_bat;
                    self.cool_since_ns = null;
                } else if (hp >= 6.0 or temp >= 52.0) {
                    self.regime = .warm;
                    self.cool_since_ns = null;
                }
            },
            .cool_bat => {
                if (s.on_ac) {
                    self.regime = if (hp >= 6.0 or temp >= 52.0) .warm else .cool_ac;
                    self.cool_since_ns = null;
                } else if (hp >= 5.0 or temp >= 50.0) {
                    self.regime = .warm;
                    self.cool_since_ns = null;
                }
            },
            .warm => {
                const cool_ok = if (s.on_ac)
                    (hp < 4.5 and temp < 48.0)
                else
                    (hp < 3.5 and temp < 46.0);
                if (cool_ok) {
                    if (self.cool_since_ns) |since| {
                        if (s.now_ns >= since and (s.now_ns - since) >= dwell_ns) {
                            self.regime = if (s.on_ac) .cool_ac else .cool_bat;
                            self.cool_since_ns = null;
                        }
                    } else {
                        self.cool_since_ns = s.now_ns;
                    }
                } else {
                    self.cool_since_ns = null;
                }
            },
            .hot_stress => {
                if (hp < 7.0 and temp < 54.0 and psi < 2.0) {
                    if (self.cool_since_ns) |since| {
                        if (s.now_ns >= since and (s.now_ns - since) >= dwell_ns) {
                            self.regime = .warm;
                            self.cool_since_ns = null;
                        }
                    } else {
                        self.cool_since_ns = s.now_ns;
                    }
                } else {
                    self.cool_since_ns = null;
                }
            },
        }

        var flags: u32 = 0;
        if (psi > 10.0) flags |= policy_flag_psi_high;
        if (!s.on_ac) flags |= policy_flag_on_bat;

        const pol = PolicyMap{
            .regime = @intFromEnum(self.regime),
            .batch_slice_us = self.regime.batchSliceUs(),
            .allow_p_spill = self.regime.allowPSpill(),
            .p_cap_hint = 0,
            .flags = flags,
            .updated_ns = s.now_ns,
            .e_cap_hint = 0,
        };
        return .{ .regime = self.regime, .changed = (self.regime != prev), .policy = pol };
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
const BPF_OBJ_GET: u32 = 7;
const policy_map_path: [*:0]const u8 = "/sys/fs/bpf/j313_sched/policy_map";

const BpfObjAttr = extern struct {
    pathname: u64 = 0,
    bpf_fd: u32 = 0,
    file_flags: u32 = 0,
    path_fd: i32 = 0,
    _pad: u32 = 0,
};

pub const Loop = struct {
    fsm: Fsm = .{},
    ac_fd: i32 = -1,
    heatpipe_fd: i32 = -1,
    temp_fds: [8]i32 = @splat(-1),
    temp_len: usize = 0,
    psi_mem_fd: i32 = -1,
    map_fd: i32 = -1,
    map_ptr: ?*volatile PolicyMap = null,
    last_map_probe_ns: u64 = 0,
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
        if (self.map_ptr != null) return;
        if (self.last_map_probe_ns != 0 and now_ns >= self.last_map_probe_ns and
            (now_ns - self.last_map_probe_ns) < 5_000_000_000) return;
        self.last_map_probe_ns = now_ns;

        var attr = BpfObjAttr{ .pathname = @intFromPtr(policy_map_path) };
        const rc = linux.syscall3(.bpf, BPF_OBJ_GET, @intFromPtr(&attr), @sizeOf(BpfObjAttr));
        if (linux.errno(rc) != .SUCCESS) return;
        const fd: i32 = @intCast(rc);

        const prot: u32 = 0x1 | 0x2; // PROT_READ | PROT_WRITE
        const mrc = linux.mmap(null, page_size, @bitCast(prot), .{ .TYPE = .SHARED }, fd, 0);
        if (linux.errno(mrc) != .SUCCESS) {
            _ = linux.close(fd);
            return;
        }
        self.map_fd = fd;
        self.map_ptr = @ptrFromInt(mrc);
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

    // Unplug AC -> immediately COOL_BAT (no P-spill)
    r = fsm.step(.{ .now_ns = 3_000_000_000, .on_ac = false, .heatpipe_w = 2.0, .temp_max_c = 35.0, .mem_psi_some_avg10 = 0.0 });
    try t.expectEqual(Regime.cool_bat, r.regime);
    try t.expectEqual(@as(u32, 0), r.policy.allow_p_spill);

    // Plug back in & spike temperature >= 52C -> immediate WARM
    r = fsm.step(.{ .now_ns = 5_000_000_000, .on_ac = true, .heatpipe_w = 4.0, .temp_max_c = 52.5, .mem_psi_some_avg10 = 0.0 });
    try t.expectEqual(Regime.warm, r.regime);
    try t.expectEqual(@as(u32, 3000), r.policy.batch_slice_us);

    // Drop below 48C & <4.5W -> must stay WARM for 15s dwell (anti-chatter)
    r = fsm.step(.{ .now_ns = 7_000_000_000, .on_ac = true, .heatpipe_w = 2.0, .temp_max_c = 44.0, .mem_psi_some_avg10 = 0.0 });
    try t.expectEqual(Regime.warm, r.regime);
    r = fsm.step(.{ .now_ns = 20_000_000_000, .on_ac = true, .heatpipe_w = 2.0, .temp_max_c = 44.0, .mem_psi_some_avg10 = 0.0 });
    try t.expectEqual(Regime.warm, r.regime); // 13s < 15s
    r = fsm.step(.{ .now_ns = 22_500_000_000, .on_ac = true, .heatpipe_w = 2.0, .temp_max_c = 44.0, .mem_psi_some_avg10 = 0.0 });
    try t.expectEqual(Regime.cool_ac, r.regime); // 15.5s >= 15s -> cooled down!

    // Instant memory PSI > 10% jump straight to HOT_STRESS (earlyoom storm brake)
    r = fsm.step(.{ .now_ns = 24_000_000_000, .on_ac = true, .heatpipe_w = 3.0, .temp_max_c = 40.0, .mem_psi_some_avg10 = 14.5 });
    try t.expectEqual(Regime.hot_stress, r.regime);
    try t.expectEqual(@as(u32, 2000), r.policy.batch_slice_us);
    try t.expect((r.policy.flags & policy_flag_psi_high) != 0);

    // Cool down from HOT_STRESS requires PSI < 2% + <7W + <54C for 15s -> goes to WARM first
    r = fsm.step(.{ .now_ns = 26_000_000_000, .on_ac = true, .heatpipe_w = 3.0, .temp_max_c = 40.0, .mem_psi_some_avg10 = 0.5 });
    try t.expectEqual(Regime.hot_stress, r.regime);
    r = fsm.step(.{ .now_ns = 41_500_000_000, .on_ac = true, .heatpipe_w = 3.0, .temp_max_c = 40.0, .mem_psi_some_avg10 = 0.5 });
    try t.expectEqual(Regime.warm, r.regime);
}

test "parsePsiAvg10 extracts avg10 from /proc/pressure/memory" {
    const t = std.testing;
    const text = "some avg10=12.34 avg60=3.21 avg300=1.00 total=99999\nfull avg10=1.50 avg60=0.40 avg300=0.10 total=1234\n";
    try t.expectApproxEqAbs(@as(f64, 12.34), parsePsiAvg10(text), 0.001);
    try t.expectApproxEqAbs(@as(f64, 0.0), parsePsiAvg10(""), 0.001);
}
