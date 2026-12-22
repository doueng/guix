// Zero-libbpf updater for j313_sched's class_map and cgroup_map, whose fds
// j313-schedd hands over its map socket (handoff.zig).
// Uses raw Linux bpf(2) syscalls so root-helper stays a static musl binary
// with zero added capabilities.
const std = @import("std");
const linux = std.os.linux;
const handoff = @import("j313_handoff");

pub const cls_rt_interactive: u32 = 0;
pub const cls_compositor: u32 = 1;
pub const cls_focused: u32 = 2;
pub const cls_normal: u32 = 3;
pub const cls_batch_bg: u32 = 4;

const BPF_MAP_UPDATE_ELEM: u32 = 2;
const BPF_MAP_DELETE_ELEM: u32 = 3;

const BpfMapAttr = extern struct {
    map_fd: u32 = 0,
    _pad: u32 = 0,
    key: u64 = 0,
    val_or_next: u64 = 0,
    flags: u64 = 0,
};

fn monoNs() u64 {
    var ts: linux.timespec = undefined;
    _ = linux.clock_gettime(.MONOTONIC, &ts);
    return @as(u64, @intCast(ts.sec)) * 1_000_000_000 + @as(u64, @intCast(ts.nsec));
}

/// class_map and cgroup_map from one daemon run: the handoff refuses a
/// Hello lacking either, so pids and cgroups never land in different runs' maps.
pub const Maps = struct {
    client: handoff.Client = .{ .path = "/run/" ++ handoff.socket_run_path, .want = handoff.Slot.class_map.bit() | handoff.Slot.cgroup_map.bit() },
    /// Set when a daemon run not seen before handed its maps over; the caller
    /// re-tags every process and cgroup, because that run's maps start empty.
    reopened: bool = false,

    pub fn ensureOpen(self: *Maps, now_ns: u64) void {
        if (self.client.refresh(now_ns) == .new_generation) self.reopened = true;
    }

    pub fn classFd(self: *const Maps) i32 {
        return self.client.fd(.class_map);
    }

    pub fn cgroupFd(self: *const Maps) i32 {
        return self.client.fd(.cgroup_map);
    }

    pub fn takeReopened(self: *Maps) bool {
        defer self.reopened = false;
        return self.reopened;
    }

    /// Drops the fds after an update says they are unusable, and asks again at once.
    pub fn reset(self: *Maps) void {
        self.client.reset();
        self.client.last_probe_ns = null;
    }
};

var maps: Maps = .{};

/// Check for a respawned or vanished daemon (root-helper's periodic timer).
pub fn refresh() void {
    maps.ensureOpen(monoNs());
}

/// True once after a new j313-schedd run handed its maps over: re-tag everything.
pub fn takeReopened() bool {
    return maps.takeReopened();
}

fn updateElem(fd: i32, key: *const anyopaque, val: *const anyopaque) void {
    var attr = BpfMapAttr{
        .map_fd = @intCast(fd),
        .key = @intFromPtr(key),
        .val_or_next = @intFromPtr(val),
        .flags = 0,
    };
    const rc = linux.syscall3(.bpf, BPF_MAP_UPDATE_ELEM, @intFromPtr(&attr), @sizeOf(BpfMapAttr));
    if (linux.errno(rc) == .BADF or linux.errno(rc) == .NOENT) maps.reset();
}

pub fn tagPid(pid: u32, cls: u32) void {
    maps.ensureOpen(monoNs());
    if (maps.classFd() < 0) return;
    const k: u32 = pid;
    const v: u32 = cls;
    updateElem(maps.classFd(), &k, &v);
}

pub fn tagCgroup(cg_ino: u64, cls: u32) void {
    if (cg_ino == 0) return;
    maps.ensureOpen(monoNs());
    if (maps.cgroupFd() < 0) return;
    const k: u64 = cg_ino;
    const v: u32 = cls;
    updateElem(maps.cgroupFd(), &k, &v);
}

pub fn untagCgroup(cg_ino: u64) void {
    if (cg_ino == 0) return;
    maps.ensureOpen(monoNs());
    if (maps.cgroupFd() < 0) return;
    var k: u64 = cg_ino;
    var attr = BpfMapAttr{
        .map_fd = @intCast(maps.cgroupFd()),
        .key = @intFromPtr(&k),
    };
    const rc = linux.syscall3(.bpf, BPF_MAP_DELETE_ELEM, @intFromPtr(&attr), @sizeOf(BpfMapAttr));
    if (linux.errno(rc) == .BADF) maps.reset();
}

fn argv0Basename(argv: []const u8) []const u8 {
    const end = std.mem.indexOfScalar(u8, argv, 0) orelse argv.len;
    const first = argv[0..end];
    if (std.mem.lastIndexOfScalar(u8, first, '/')) |slash| {
        return first[slash + 1 ..];
    }
    return first;
}

fn hasArg(argv: []const u8, needle: []const u8) bool {
    var it = std.mem.splitScalar(u8, argv, 0);
    while (it.next()) |arg| {
        if (std.mem.eql(u8, arg, needle)) return true;
    }
    return false;
}

fn hasEnv(env: []const u8, needle: []const u8) bool {
    var it = std.mem.splitScalar(u8, env, 0);
    while (it.next()) |entry| {
        if (std.mem.eql(u8, entry, needle)) return true;
    }
    return false;
}

const rt_names = [_][]const u8{
    "roder",
    "beatdropd",
    "beatdropd-pw",
    "pipewire",
    "wireplumber",
    "eko",
    "ane-d",
};

/// Pure semantic classification for j313_sched's class_map.
/// Returns null for tasks left in default CLS_NORMAL (or focus_map-boosted).
pub fn classifyProcess(
    argv: []const u8,
    env: []const u8,
    is_protected_varv: bool,
    is_guixbuilder: bool,
) ?u32 {
    if (argv.len == 0) return null;
    const base = argv0Basename(argv);
    for (rt_names) |name| {
        if (std.mem.eql(u8, base, name)) return cls_rt_interactive;
    }
    // Check argv[1] for wrapped scripts/interpreters (e.g. guile/snabb wrapping eko)
    if (is_protected_varv) return cls_compositor;
    if (is_guixbuilder) return cls_batch_bg;
    if (hasEnv(env, "VARV_ROLE=worker")) return cls_batch_bg;
    if (hasArg(argv, "--type=renderer")) return cls_batch_bg;
    return null;
}

test "classifyProcess matches RT daemons, varv roles, Chrome renderers, and guixbuilders" {
    const t = std.testing;
    try t.expectEqual(@as(?u32, cls_rt_interactive), classifyProcess("/gnu/store/xxx-roder/bin/roder\x00", "", false, false));
    try t.expectEqual(@as(?u32, cls_rt_interactive), classifyProcess("/run/current-system/profile/bin/beatdropd-pw\x00", "", false, false));
    try t.expectEqual(@as(?u32, cls_rt_interactive), classifyProcess("eko\x00--daemon\x00", "", false, false));
    try t.expectEqual(@as(?u32, cls_rt_interactive), classifyProcess("/gnu/store/xxx/bin/ane-d\x00", "", false, false));
    try t.expectEqual(@as(?u32, cls_compositor), classifyProcess("snabb\x00-m\x00varv.main\x00super\x00serve\x00", "", true, false));
    try t.expectEqual(@as(?u32, cls_batch_bg), classifyProcess("snabb\x00-m\x00varv.main\x00acp\x00", "VARV_ROLE=worker\x00", false, false));
    try t.expectEqual(@as(?u32, cls_batch_bg), classifyProcess("/app/extra/chrome\x00--type=renderer\x00", "", false, false));
    try t.expectEqual(@as(?u32, cls_batch_bg), classifyProcess("/gnu/store/xxx/bin/cc1\x00", "", false, true));
    try t.expectEqual(@as(?u32, null), classifyProcess("/gnu/store/xxx/bin/nvim\x00file.zig\x00", "HOME=/home/u\x00", false, false));
}

// Map-following DST against a real handoff socket and real files.
// Promise: whatever root-helper holds is class_map and cgroup_map of the live
// j313-schedd run (both or neither, never a dead run's, even when the new
// run's maps reuse the old inodes); takeReopened() is raised exactly once per
// daemon run, so main.zig re-tags into the empty maps; and a live daemon is
// reattached within one probe interval.
test "class_map/cgroup_map follow j313-schedd respawns and signal a re-tag (seeded DST on a real handoff socket)" {
    const t = std.testing;
    const Fake = handoff.testing.FakeDaemon;
    var reach_respawn_followed: usize = 0;
    var reach_same_identity_followed: usize = 0;
    var reach_exit_closed: usize = 0;
    var reach_reopened: usize = 0;
    var reach_reattached: usize = 0;
    var seed: u64 = 0;
    while (seed < 64) : (seed += 1) {
        var prng = std.Random.DefaultPrng.init(seed);
        errdefer std.debug.print("failing seed {d}\n", .{seed});
        const r = prng.random();
        var d: Fake = .{};
        try d.init("root-helper-handoff", seed);
        defer d.deinit();
        if (r.boolean()) d.startFresh();
        var m = Maps{};
        m.client.path = &d.sock;
        m.client.wait_ms = 0;
        defer m.client.reset();
        // Swarm: per-seed weights over {fresh respawn, same-identity respawn, exit, pump, advance, ensureOpen,
        // holder drop (updateElem's reset while the daemon lives on)}.
        var w: [7]u32 = undefined;
        for (&w) |*x| x.* = r.uintLessThan(u32, 6);
        w[3] += 1;
        w[5] += 1;
        // A quarter of the seeds keep one daemon run alive throughout, so holder drops reattach to it.
        if (seed % 4 == 0) {
            if (!d.up()) d.startFresh();
            for ([_]usize{ 0, 1, 2 }) |k| w[k] = 0;
        }
        const steps = ([_]u32{ 4, 40, 300 })[r.uintLessThan(usize, 3)];
        var now: u64 = 1_000_000_000;
        var signalled_gen: u64 = 0;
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
                2 => d.stop(r.boolean()),
                6 => if (m.client.held()) m.reset(),
                3 => d.pump(),
                4 => now += ([_]u64{ 0, 1_000_000_000, 4_999_999_999, 5_000_000_000, 10_000_000_000 })[r.uintLessThan(usize, 5)],
                else => {
                    const was_open = m.classFd() >= 0;
                    m.ensureOpen(now);
                    const open = m.classFd() >= 0;
                    // Pair: both maps are held, or neither.
                    try t.expectEqual(open, m.cgroupFd() >= 0);
                    if (open) {
                        // Safety: both fds are the live run's objects.
                        try t.expect(d.up());
                        try t.expectEqual(d.generation, Fake.markerOf(m.classFd()));
                        try t.expectEqual(d.generation, Fake.markerOf(m.cgroupFd()));
                    } else if (d.up()) {
                        // Bounded latency: a live daemon is retried within one probe.
                        const c = &m.client;
                        try t.expect(c.pending or (c.last_probe_ns != null and now - c.last_probe_ns.? < c.probe_ns));
                    }
                    if (was_open and !open) reach_exit_closed += 1;
                    // Re-tag signal: exactly once per daemon run that handed maps over.
                    const fresh = open and d.generation != signalled_gen;
                    try t.expectEqual(fresh, m.takeReopened());
                    if (fresh) {
                        reach_reopened += 1;
                        if (signalled_gen != 0) {
                            if (same_identity) reach_same_identity_followed += 1 else reach_respawn_followed += 1;
                        }
                        signalled_gen = d.generation;
                    } else if (open and !was_open) reach_reattached += 1;
                },
            }
        }
    }
    // Reach: respawns of both kinds were followed, exits closed the pair, re-tags signalled.
    try t.expect(reach_respawn_followed > 0);
    try t.expect(reach_same_identity_followed > 0);
    try t.expect(reach_exit_closed > 0);
    try t.expect(reach_reopened > 0);
    try t.expect(reach_reattached > 0);
}
