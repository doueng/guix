// Zero-libbpf pinned map updater for j313_sched's class_map and cgroup_map.
// Uses raw Linux bpf(2) syscalls so root-helper stays a static musl binary
// with zero added capabilities.
const std = @import("std");
const linux = std.os.linux;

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

var class_fd: i32 = -1;
var cgroup_fd: i32 = -1;
var last_probe_sec: i64 = -100;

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

fn ensureOpen() void {
    if (class_fd >= 0 and cgroup_fd >= 0) return;
    const now = monoSec();
    if (now - last_probe_sec < 5) return;
    last_probe_sec = now;
    if (class_fd < 0) class_fd = bpfObjGet(class_map_path);
    if (cgroup_fd < 0) cgroup_fd = bpfObjGet(cgroup_map_path);
}

fn resetFds() void {
    if (class_fd >= 0) {
        _ = linux.close(class_fd);
        class_fd = -1;
    }
    if (cgroup_fd >= 0) {
        _ = linux.close(cgroup_fd);
        cgroup_fd = -1;
    }
    last_probe_sec = -100;
}

pub fn tagPid(pid: u32, cls: u32) void {
    ensureOpen();
    if (class_fd < 0) return;
    var k: u32 = pid;
    var v: u32 = cls;
    var attr = BpfMapAttr{
        .map_fd = @intCast(class_fd),
        .key = @intFromPtr(&k),
        .val_or_next = @intFromPtr(&v),
        .flags = 0,
    };
    const rc = linux.syscall3(.bpf, BPF_MAP_UPDATE_ELEM, @intFromPtr(&attr), @sizeOf(BpfMapAttr));
    if (linux.errno(rc) == .BADF or linux.errno(rc) == .NOENT) resetFds();
}

pub fn tagCgroup(cg_ino: u64, cls: u32) void {
    if (cg_ino == 0) return;
    ensureOpen();
    if (cgroup_fd < 0) return;
    var k: u64 = cg_ino;
    var v: u32 = cls;
    var attr = BpfMapAttr{
        .map_fd = @intCast(cgroup_fd),
        .key = @intFromPtr(&k),
        .val_or_next = @intFromPtr(&v),
        .flags = 0,
    };
    const rc = linux.syscall3(.bpf, BPF_MAP_UPDATE_ELEM, @intFromPtr(&attr), @sizeOf(BpfMapAttr));
    if (linux.errno(rc) == .BADF or linux.errno(rc) == .NOENT) resetFds();
}

pub fn untagCgroup(cg_ino: u64) void {
    if (cg_ino == 0) return;
    ensureOpen();
    if (cgroup_fd < 0) return;
    var k: u64 = cg_ino;
    var attr = BpfMapAttr{
        .map_fd = @intCast(cgroup_fd),
        .key = @intFromPtr(&k),
    };
    const rc = linux.syscall3(.bpf, BPF_MAP_DELETE_ELEM, @intFromPtr(&attr), @sizeOf(BpfMapAttr));
    if (linux.errno(rc) == .BADF) resetFds();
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
