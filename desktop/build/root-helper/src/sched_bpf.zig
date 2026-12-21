// Zero-libbpf pinned map updater for j313_sched's class_map and cgroup_map.
// Uses raw Linux bpf(2) syscalls so root-helper stays a static musl binary
// with zero added capabilities.
const std = @import("std");
const linux = std.os.linux;
const pin_watch = @import("pin_watch.zig");

pub const cls_rt_interactive: u32 = 0;
pub const cls_compositor: u32 = 1;
pub const cls_focused: u32 = 2;
pub const cls_normal: u32 = 3;
pub const cls_batch_bg: u32 = 4;

const BPF_MAP_UPDATE_ELEM: u32 = 2;
const BPF_MAP_DELETE_ELEM: u32 = 3;
const BPF_OBJ_GET: u32 = 7;

const BpfObjAttr = extern struct {
    pathname: u64 = 0,
    bpf_fd: u32 = 0,
    file_flags: u32 = 0,
    path_fd: i32 = 0,
    _pad: u32 = 0,
};

const BpfMapAttr = extern struct {
    map_fd: u32 = 0,
    _pad: u32 = 0,
    key: u64 = 0,
    val_or_next: u64 = 0,
    flags: u64 = 0,
};

const class_map_path: [*:0]const u8 = "/sys/fs/bpf/j313_sched/class_map";
const cgroup_map_path: [*:0]const u8 = "/sys/fs/bpf/j313_sched/cgroup_map";

fn monoSec() i64 {
    var ts: linux.timespec = undefined;
    _ = linux.clock_gettime(.MONOTONIC, &ts);
    return ts.sec;
}

fn bpfObjGet(path: [*:0]const u8) i32 {
    var attr = BpfObjAttr{ .pathname = @intFromPtr(path) };
    const rc = linux.syscall3(.bpf, BPF_OBJ_GET, @intFromPtr(&attr), @sizeOf(BpfObjAttr));
    if (linux.errno(rc) != .SUCCESS) return -1;
    return @intCast(rc);
}

/// The pinned class_map/cgroup_map pair, opened together.
pub const Maps = struct {
    class_path: [*:0]const u8 = class_map_path,
    cgroup_path: [*:0]const u8 = cgroup_map_path,
    open: *const fn ([*:0]const u8) i32 = bpfObjGet,
    class_fd: i32 = -1,
    cgroup_fd: i32 = -1,
    class_id: ?pin_watch.Id = null,
    cgroup_id: ?pin_watch.Id = null,
    last_probe_sec: i64 = -100,
    /// Set when a map pair is opened; the caller re-tags every process and
    /// cgroup, because a fresh j313-schedd starts with empty maps.
    reopened: bool = false,

    pub fn ensureOpen(self: *Maps, now: i64) void {
        if (self.class_fd >= 0 and self.cgroup_fd >= 0) {
            // A map fd stays writable after j313-schedd re-pins, so the pin
            // path is the only sign of a respawn.
            if (pin_watch.current(self.class_path, self.class_id.?) and
                pin_watch.current(self.cgroup_path, self.cgroup_id.?)) return;
            self.reset();
        }
        if (now - self.last_probe_sec < 5) return;
        self.last_probe_sec = now;
        const class = pin_watch.open(self.class_path, self.open);
        const cgroup = pin_watch.open(self.cgroup_path, self.open);
        if (class == null or cgroup == null) {
            // Half a pair would tag pids into one generation's map and cgroups
            // into another's; retry both at the next probe.
            if (class) |o| _ = linux.close(o.fd);
            if (cgroup) |o| _ = linux.close(o.fd);
            return;
        }
        self.class_fd = class.?.fd;
        self.class_id = class.?.id;
        self.cgroup_fd = cgroup.?.fd;
        self.cgroup_id = cgroup.?.id;
        self.reopened = true;
    }

    pub fn takeReopened(self: *Maps) bool {
        defer self.reopened = false;
        return self.reopened;
    }

    pub fn reset(self: *Maps) void {
        if (self.class_fd >= 0) _ = linux.close(self.class_fd);
        if (self.cgroup_fd >= 0) _ = linux.close(self.cgroup_fd);
        self.class_fd = -1;
        self.cgroup_fd = -1;
        self.class_id = null;
        self.cgroup_id = null;
        self.last_probe_sec = -100;
    }
};

var maps: Maps = .{};

/// Re-check the pins (root-helper's periodic timer).
pub fn refresh() void {
    maps.ensureOpen(monoSec());
}

/// True once after j313_sched's maps were (re)opened: re-tag everything.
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
    maps.ensureOpen(monoSec());
    if (maps.class_fd < 0) return;
    const k: u32 = pid;
    const v: u32 = cls;
    updateElem(maps.class_fd, &k, &v);
}

pub fn tagCgroup(cg_ino: u64, cls: u32) void {
    if (cg_ino == 0) return;
    maps.ensureOpen(monoSec());
    if (maps.cgroup_fd < 0) return;
    const k: u64 = cg_ino;
    const v: u32 = cls;
    updateElem(maps.cgroup_fd, &k, &v);
}

pub fn untagCgroup(cg_ino: u64) void {
    if (cg_ino == 0) return;
    maps.ensureOpen(monoSec());
    if (maps.cgroup_fd < 0) return;
    var k: u64 = cg_ino;
    var attr = BpfMapAttr{
        .map_fd = @intCast(maps.cgroup_fd),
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

// Pin-following DST on real files with real inode replacement.
// Promise: after j313-schedd re-pins class_map/cgroup_map (new inodes at the
// same paths) or removes them, the next ensureOpen stops updating the dead
// maps, reopens live pins within the 5 s probe interval, and raises
// takeReopened() exactly once per newly opened pair so main.zig re-tags every
// process and heavy cgroup into the empty maps.  Regular files in a scratch
// dir stand in for the bpffs pins; fstat of the held fd is the oracle for
// which pin root-helper would write to.

const TestPins = struct {
    dir: [96:0]u8 = @splat(0),
    paths: [2][128:0]u8 = @splat(@splat(0)),
    tmp: [128:0]u8 = @splat(0),

    fn init(self: *TestPins, seed: u64) !void {
        const d = try std.fmt.bufPrintSentinel(&self.dir, "/tmp/root-helper-pin-{d}-{d}", .{ linux.getpid(), seed }, 0);
        _ = linux.mkdir(d, 0o700);
        _ = try std.fmt.bufPrintSentinel(&self.paths[0], "{s}/class_map", .{d}, 0);
        _ = try std.fmt.bufPrintSentinel(&self.paths[1], "{s}/cgroup_map", .{d}, 0);
        _ = try std.fmt.bufPrintSentinel(&self.tmp, "{s}/new", .{d}, 0);
    }

    fn pin(self: *TestPins, i: usize) void {
        const rc = linux.open(&self.tmp, .{ .ACCMODE = .RDWR, .CREAT = true, .TRUNC = true, .CLOEXEC = true }, 0o600);
        if (linux.errno(rc) != .SUCCESS) @panic("create pin");
        _ = linux.close(@intCast(rc));
        _ = linux.rename(&self.tmp, &self.paths[i]);
    }

    fn deinit(self: *TestPins) void {
        for (&self.paths) |*p| _ = linux.unlink(p);
        _ = linux.unlink(&self.tmp);
        _ = linux.rmdir(&self.dir);
    }
};

fn openRo(path: [*:0]const u8) i32 {
    const rc = linux.open(path, .{ .ACCMODE = .RDONLY, .CLOEXEC = true }, 0);
    if (linux.errno(rc) != .SUCCESS) return -1;
    return @intCast(rc);
}

fn sameId(a: ?pin_watch.Id, b: ?pin_watch.Id) bool {
    if (a == null or b == null) return a == null and b == null;
    return a.?.eql(b.?);
}

test "class_map/cgroup_map fds follow their pins and signal a re-tag (seeded DST on real inodes)" {
    const t = std.testing;
    var reach_repin_followed: usize = 0;
    var reach_vanish_closed: usize = 0;
    var reach_reopened: usize = 0;
    var seed: u64 = 0;
    while (seed < 64) : (seed += 1) {
        var prng = std.Random.DefaultPrng.init(seed);
        const r = prng.random();
        var pins: TestPins = .{};
        try pins.init(seed);
        defer pins.deinit();
        if (r.boolean()) {
            pins.pin(0);
            pins.pin(1);
        }
        var m = Maps{ .class_path = &pins.paths[0], .cgroup_path = &pins.paths[1], .open = openRo };
        defer m.reset();
        // Swarm: per-seed op weights over {re-pin one, re-pin both, unpin one, advance, ensureOpen}.
        var w: [5]u32 = undefined;
        for (&w) |*x| x.* = r.uintLessThan(u32, 6);
        w[4] += 1;
        const steps = ([_]u32{ 4, 40, 300 })[r.uintLessThan(usize, 3)];
        var now: i64 = 1000;
        var opened: [2]?pin_watch.Id = .{ null, null };
        var step: u32 = 0;
        while (step < steps) : (step += 1) {
            var pick = r.uintLessThan(u32, w[0] + w[1] + w[2] + w[3] + w[4]);
            var op: usize = 0;
            while (pick >= w[op]) : (op += 1) pick -= w[op];
            switch (op) {
                0 => pins.pin(r.uintLessThan(usize, 2)),
                1 => {
                    pins.pin(0);
                    pins.pin(1);
                },
                2 => _ = linux.unlink(&pins.paths[r.uintLessThan(usize, 2)]),
                3 => now += ([_]i64{ 0, 1, 4, 5, 10 })[r.uintLessThan(usize, 5)],
                else => {
                    const was_open = m.class_fd >= 0;
                    const live = [2]?pin_watch.Id{ pin_watch.idOf(&pins.paths[0]), pin_watch.idOf(&pins.paths[1]) };
                    m.ensureOpen(now);
                    const fds = [2]i32{ m.class_fd, m.cgroup_fd };
                    const held = [2]?pin_watch.Id{
                        if (fds[0] >= 0) pin_watch.idOfFd(fds[0]) else null,
                        if (fds[1] >= 0) pin_watch.idOfFd(fds[1]) else null,
                    };
                    // Safety: every held fd is the live pin at its path.
                    for (0..2) |i| if (fds[i] >= 0) try t.expect(sameId(held[i], live[i]));
                    // Pair: both maps are held, or neither.
                    try t.expectEqual(fds[0] >= 0, fds[1] >= 0);
                    // Bounded latency: live pins wait at most one probe interval.
                    if (fds[0] < 0 and live[0] != null and live[1] != null)
                        try t.expect(now - m.last_probe_sec < 5);
                    // Re-tag signal: exactly when a different pair got opened.
                    const fresh = fds[0] >= 0 and !(sameId(held[0], opened[0]) and sameId(held[1], opened[1]));
                    try t.expectEqual(fresh, m.takeReopened());
                    if (fresh) {
                        reach_reopened += 1;
                        if (was_open) reach_repin_followed += 1;
                    }
                    if (was_open and fds[0] < 0) reach_vanish_closed += 1;
                    // A closed pair's inodes are freed and ext4 hands their numbers to the next pins,
                    // so only a held pair's ids say whether the next open is new.
                    opened = held;
                },
            }
        }
    }
    try t.expect(reach_repin_followed > 0);
    try t.expect(reach_vanish_closed > 0);
    try t.expect(reach_reopened > 0);
}
