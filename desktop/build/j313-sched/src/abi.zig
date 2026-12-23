// Shared Zig wire ABI & zero-libbpf raw syscall helpers for j313_sched maps.
// Matches src/j313_abi.h byte-for-byte (verified by comptime assertions & tests).
const std = @import("std");
const linux = std.os.linux;

pub const pin_dir_default = "/sys/fs/bpf/j313_sched";
/// The fd handoff socket's wire protocol; see handoff.zig.
pub const handoff = @import("handoff.zig");
pub const page_size: usize = 16384;
pub const bpf_fs_magic: i64 = 0xcafe4a11;

pub const Dsq = enum(u64) {
    rt_interactive = 1,
    compositor = 2,
    focused = 3,
    normal = 4,
    batch_bg = 5,
};

pub const Class = enum(u32) {
    rt_interactive = 0,
    compositor = 1,
    focused = 2,
    normal = 3,
    batch_bg = 4,

    pub const count = 5;

    pub fn name(self: Class) []const u8 {
        return switch (self) {
            .rt_interactive => "rt-interactive",
            .compositor => "compositor",
            .focused => "focused",
            .normal => "normal",
            .batch_bg => "batch-bg",
        };
    }
};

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

    pub fn defaultSliceUs(self: Regime) u32 {
        return switch (self) {
            .cool_ac => 6000,
            .cool_bat => 4000,
            .warm => 3000,
            .hot_stress => 2000,
        };
    }

    pub fn allowPSpill(self: Regime) u32 {
        return if (self == .cool_ac or self == .warm) 1 else 0;
    }

    /// obs-sampler's sched_policy_core.malm derives the number (1704 MHz).
    pub fn eCapHint(self: Regime) u32 {
        return if (self == .cool_ac) 0 else 640;
    }
};

pub const focus_flag_animating: u32 = 1 << 0;

pub const policy_flag_psi_high: u32 = 1 << 0;
pub const policy_flag_on_bat: u32 = 1 << 1;
pub const policy_flag_pinned: u32 = 1 << 2;

pub const FocusMap = extern struct {
    seq: u32 = 0,
    compositor_tgid: u32 = 0,
    focused_tgid: u32 = 0,
    focused_aux_tgid: u32 = 0,
    frame_start_ns: u64 = 0,
    next_vblank_ns: u64 = 0,
    refresh_mhz: u32 = 60000,
    flags: u32 = 0,
    reserved: [6]u32 = @splat(0),

    pub fn publish(self: *volatile FocusMap, next: FocusMap) void {
        const s = @atomicLoad(u32, @as(*const u32, @ptrCast(@volatileCast(&self.seq))), .monotonic);
        @atomicStore(u32, @as(*u32, @ptrCast(@volatileCast(&self.seq))), s +% 1, .release);
        self.compositor_tgid = next.compositor_tgid;
        self.focused_tgid = next.focused_tgid;
        self.focused_aux_tgid = next.focused_aux_tgid;
        self.frame_start_ns = next.frame_start_ns;
        self.next_vblank_ns = next.next_vblank_ns;
        self.refresh_mhz = next.refresh_mhz;
        self.flags = next.flags;
        @atomicStore(u32, @as(*u32, @ptrCast(@volatileCast(&self.seq))), s +% 2, .release);
    }

    pub fn snapshot(self: *const volatile FocusMap) FocusMap {
        var out: FocusMap = undefined;
        var tries: usize = 0;
        while (tries < 16) : (tries += 1) {
            const s1 = @atomicLoad(u32, @as(*const u32, @ptrCast(@volatileCast(&self.seq))), .acquire);
            if (s1 & 1 != 0) continue;
            out.seq = s1;
            out.compositor_tgid = self.compositor_tgid;
            out.focused_tgid = self.focused_tgid;
            out.focused_aux_tgid = self.focused_aux_tgid;
            out.frame_start_ns = self.frame_start_ns;
            out.next_vblank_ns = self.next_vblank_ns;
            out.refresh_mhz = self.refresh_mhz;
            out.flags = self.flags;
            out.reserved = @splat(0);
            const s2 = @atomicLoad(u32, @as(*const u32, @ptrCast(@volatileCast(&self.seq))), .acquire);
            if (s1 == s2) return out;
        }
        return out;
    }
};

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

    pub fn snapshot(self: *const volatile PolicyMap) PolicyMap {
        var out: PolicyMap = undefined;
        var tries: usize = 0;
        while (tries < 16) : (tries += 1) {
            const s1 = @atomicLoad(u32, @as(*const u32, @ptrCast(@volatileCast(&self.seq))), .acquire);
            if (s1 & 1 != 0) continue;
            out.seq = s1;
            out.regime = self.regime;
            out.batch_slice_us = self.batch_slice_us;
            out.allow_p_spill = self.allow_p_spill;
            out.p_cap_hint = self.p_cap_hint;
            out.flags = self.flags;
            out.updated_ns = self.updated_ns;
            out.e_cap_hint = self.e_cap_hint;
            out.reserved = @splat(0);
            const s2 = @atomicLoad(u32, @as(*const u32, @ptrCast(@volatileCast(&self.seq))), .acquire);
            if (s1 == s2) return out;
        }
        return out;
    }
};

pub const lat_buckets = 8;

pub const StatsMap = extern struct {
    dispatches: [Class.count]u64 = @splat(0),
    direct_local: u64 = 0,
    preempt_kicks: u64 = 0,
    starve_boosts: u64 = 0,
    p_spills: u64 = 0,
    affinity_fallbacks: u64 = 0,
    wake_lat_buckets: [lat_buckets]u64 = @splat(0),

    pub fn add(self: *StatsMap, other: StatsMap) void {
        for (0..Class.count) |i| self.dispatches[i] += other.dispatches[i];
        self.direct_local += other.direct_local;
        self.preempt_kicks += other.preempt_kicks;
        self.starve_boosts += other.starve_boosts;
        self.p_spills += other.p_spills;
        self.affinity_fallbacks += other.affinity_fallbacks;
        for (0..lat_buckets) |i| self.wake_lat_buckets[i] += other.wake_lat_buckets[i];
    }
};

pub const ExitState = extern struct {
    kind: u32 = 0,
    exit_cpu: i32 = 0,
    exit_code: i64 = 0,
    reason: [128]u8 = @splat(0),
};

comptime {
    if (@sizeOf(FocusMap) != 64) @compileError("FocusMap must be 64 bytes");
    if (@sizeOf(PolicyMap) != 64) @compileError("PolicyMap must be 64 bytes");
    if (@offsetOf(FocusMap, "frame_start_ns") != 16) @compileError("FocusMap.frame_start_ns offset mismatch");
    if (@offsetOf(FocusMap, "next_vblank_ns") != 24) @compileError("FocusMap.next_vblank_ns offset mismatch");
    if (@offsetOf(PolicyMap, "updated_ns") != 24) @compileError("PolicyMap.updated_ns offset mismatch");
    if (@offsetOf(PolicyMap, "e_cap_hint") != 32) @compileError("PolicyMap.e_cap_hint offset mismatch");
    if (@sizeOf(StatsMap) != (5 + 5 + 8) * 8) @compileError("StatsMap size mismatch");
    if (@sizeOf(ExitState) != 144) @compileError("ExitState size mismatch");
}

// ---- Minimal raw Linux BPF syscall wrappers (zero libbpf dependency) ----

const BPF_MAP_LOOKUP_ELEM: u32 = 1;
const BPF_MAP_UPDATE_ELEM: u32 = 2;
const BPF_MAP_DELETE_ELEM: u32 = 3;
const BPF_MAP_GET_NEXT_KEY: u32 = 4;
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

pub const BPF_F_RDONLY: u32 = 1 << 3;

pub fn bpfObjGet(path: [*:0]const u8, file_flags: u32) ?i32 {
    var attr = BpfObjAttr{
        .pathname = @intFromPtr(path),
        .file_flags = file_flags,
    };
    const rc = linux.syscall3(.bpf, BPF_OBJ_GET, @intFromPtr(&attr), @sizeOf(BpfObjAttr));
    if (linux.errno(rc) != .SUCCESS) return null;
    return @intCast(rc);
}

pub fn bpfMapLookup(fd: i32, key: *const anyopaque, val: *anyopaque) bool {
    var attr = BpfMapAttr{
        .map_fd = @intCast(fd),
        .key = @intFromPtr(key),
        .val_or_next = @intFromPtr(val),
    };
    const rc = linux.syscall3(.bpf, BPF_MAP_LOOKUP_ELEM, @intFromPtr(&attr), @sizeOf(BpfMapAttr));
    return linux.errno(rc) == .SUCCESS;
}

pub fn bpfMapUpdate(fd: i32, key: *const anyopaque, val: *const anyopaque, flags: u64) bool {
    var attr = BpfMapAttr{
        .map_fd = @intCast(fd),
        .key = @intFromPtr(key),
        .val_or_next = @intFromPtr(val),
        .flags = flags,
    };
    const rc = linux.syscall3(.bpf, BPF_MAP_UPDATE_ELEM, @intFromPtr(&attr), @sizeOf(BpfMapAttr));
    return linux.errno(rc) == .SUCCESS;
}

pub fn bpfMapDelete(fd: i32, key: *const anyopaque) bool {
    var attr = BpfMapAttr{
        .map_fd = @intCast(fd),
        .key = @intFromPtr(key),
    };
    const rc = linux.syscall3(.bpf, BPF_MAP_DELETE_ELEM, @intFromPtr(&attr), @sizeOf(BpfMapAttr));
    return linux.errno(rc) == .SUCCESS;
}

pub fn bpfMapGetNextKey(fd: i32, key: ?*const anyopaque, next_key: *anyopaque) bool {
    var attr = BpfMapAttr{
        .map_fd = @intCast(fd),
        .key = if (key) |k| @intFromPtr(k) else 0,
        .val_or_next = @intFromPtr(next_key),
    };
    const rc = linux.syscall3(.bpf, BPF_MAP_GET_NEXT_KEY, @intFromPtr(&attr), @sizeOf(BpfMapAttr));
    return linux.errno(rc) == .SUCCESS;
}

pub fn MappedPage(comptime T: type) type {
    return struct {
        fd: i32 = -1,
        ptr: ?*volatile T = null,
        map_len: usize = page_size,

        pub fn open(path: [*:0]const u8, writable: bool) ?@This() {
            // Always a read-write fd: mmap(MAP_SHARED) of an O_RDONLY file drops
            // VM_SHARED, and bpf_map_mmap rejects that, so a BPF_F_RDONLY fd can
            // never be mapped. Read-only callers still get a PROT_READ mapping.
            const fd = bpfObjGet(path, 0) orelse return null;
            const prot: u32 = if (writable) (0x1 | 0x2) else 0x1; // PROT_READ | PROT_WRITE
            const rc = linux.mmap(null, page_size, @bitCast(prot), .{ .TYPE = .SHARED }, fd, 0);
            if (linux.errno(rc) != .SUCCESS) {
                _ = linux.close(fd);
                return null;
            }
            return .{
                .fd = fd,
                .ptr = @ptrFromInt(rc),
                .map_len = page_size,
            };
        }

        pub fn close(self: *@This()) void {
            if (self.ptr) |p| {
                _ = linux.munmap(@ptrCast(@volatileCast(p)), self.map_len);
                self.ptr = null;
            }
            if (self.fd >= 0) {
                _ = linux.close(self.fd);
                self.fd = -1;
            }
        }
    };
}

test "abi struct sizes and seqlock publish/snapshot" {
    const t = std.testing;
    var f: FocusMap = .{};
    const vf: *volatile FocusMap = &f;
    vf.publish(.{
        .compositor_tgid = 123,
        .focused_tgid = 456,
        .focused_aux_tgid = 789,
        .frame_start_ns = 1_000_000,
        .next_vblank_ns = 17_666_666,
        .refresh_mhz = 60000,
        .flags = focus_flag_animating,
    });
    const snap = vf.snapshot();
    try t.expectEqual(@as(u32, 2), snap.seq);
    try t.expectEqual(@as(u32, 123), snap.compositor_tgid);
    try t.expectEqual(@as(u32, 456), snap.focused_tgid);
    try t.expectEqual(@as(u64, 17_666_666), snap.next_vblank_ns);

    var p: PolicyMap = .{};
    const vp: *volatile PolicyMap = &p;
    vp.publish(.{
        .regime = @intFromEnum(Regime.warm),
        .batch_slice_us = 3000,
        .allow_p_spill = 0,
        .flags = policy_flag_on_bat,
        .updated_ns = 99_000_000,
        .e_cap_hint = 768,
    });
    const ps = vp.snapshot();
    try t.expectEqual(@as(u32, 2), ps.seq);
    try t.expectEqual(@as(u32, @intFromEnum(Regime.warm)), ps.regime);
    try t.expectEqual(@as(u32, 3000), ps.batch_slice_us);
    try t.expectEqual(@as(u32, 768), ps.e_cap_hint);
}
