//! ANE2 multi-client wire protocol: fixed-size little-endian records over
//! SOCK_SEQPACKET (same socket as ANE1, distinguished by header.magic).
//!
//! Supports up to 8 resident model slots, 16 clients, 1024 matrices per model,
//! 4-tier priority scheduling, slab streaming hints, explicit eviction, and
//! per-client isolated I/O buffers (dma-buf fds on ABI 1.1+, device fd fallback
//! on ABI 1.0).
const std = @import("std");
const assert = std.debug.assert;

pub const magic_v2: u32 = 0x32454e41; // "ANE2"
pub const max_models = 8;
pub const max_clients = 16;
pub const max_mats_per_model = 1024;
pub const max_bufs_per_client = 16;
pub const max_steps = 64;
pub const path_bytes = 256;
pub const key_bytes = 32;

pub const evict_all: u16 = 0xffff;

/// Header.flags bits
pub const flag_non_blocking_load: u8 = 1 << 0;
pub const flag_yield_after_4_steps: u8 = 1 << 1;

/// Reply.reply_flags bits
pub const reply_flag_dmabuf_io: u32 = 1 << 0;

pub const Priority = enum(u8) {
    realtime = 0, // eko live dictation, active audio
    interactive = 1, // palette query, screen OCR
    foreground = 2, // local classifier, distiller, triage
    background = 3, // background indexer

    /// Steps executed before re-checking higher-priority arrivals.
    pub fn quantum(p: Priority) u16 {
        return switch (p) {
            .realtime => max_steps,
            .interactive => 16,
            .foreground => 8,
            .background => 4,
        };
    }

    /// Idle eviction TTL scaled from the daemon's base P0 idle timeout.
    /// With default base_p0_ns = 60 s:
    ///   AC:      P0=60s, P1=180s, P2=90s, P3=15s
    ///   Battery: P0=30s, P1=60s,  P2=30s, P3=5s
    pub fn idleTtlNs(p: Priority, base_p0_ns: u64, ttl_halved: bool) u64 {
        const min_ns: u64 = std.time.ns_per_s;
        if (ttl_halved) {
            return switch (p) {
                .realtime => @max(min_ns, base_p0_ns / 2),
                .interactive => @max(min_ns, base_p0_ns),
                .foreground => @max(min_ns, base_p0_ns / 2),
                .background => @max(min_ns, base_p0_ns / 12),
            };
        }
        return switch (p) {
            .realtime => @max(min_ns, base_p0_ns),
            .interactive => @max(min_ns, base_p0_ns * 3),
            .foreground => @max(min_ns, (base_p0_ns * 3) / 2),
            .background => @max(min_ns, base_p0_ns / 4),
        };
    }
};

pub const Residency = enum(u8) {
    resident = 0, // keep all BOs pinned until idle TTL or PSI eviction
    slab_stream = 1, // keep 2x layer slab pinned; stream weights from .anep / source
    ephemeral = 2, // drop immediately after last client closes
};

pub const WeightKind = enum(u8) {
    f16 = 0,
    q8_0 = 1,
    h13_i8_row = 2,
    anep_prepacked = 3,
};

pub const Op = enum(u16) {
    register_model = 1,
    release_model = 2,
    import_io_buf = 3,
    run = 4,
    status = 5,
    evict = 6,
    _,
};

pub const Status = enum(i32) {
    ok = 0,
    bad_request = 1,
    no_model = 2,
    busy = 3,
    timeout = 4,
    no_memory = 5,
    thermal_throttled = 6,
    device = 7,
    file = 8,
    unsupported = 9,
    _,
};

pub const Header = extern struct {
    magic: u32 = magic_v2,
    op: Op,
    priority: Priority = .interactive,
    flags: u8 = 0,
    seq: u32 = 0,
    model_id: u16 = 0,
    pad: u16 = 0,
};

pub const Mat = extern struct {
    offset: u64,
    row_bytes: u64,
    kind: u8,
    pad0: [3]u8 = .{ 0, 0, 0 },
    shape: u32,
    col0: u32,
    pad1: u32 = 0,
};

pub const RegisterModel = extern struct {
    header: Header = .{ .op = .register_model },
    key: [key_bytes]u8,
    path: [path_bytes]u8,
    residency: Residency = .slab_stream,
    pad0: [3]u8 = .{ 0, 0, 0 },
    /// For slab_stream: matrices per layer/group (0 = auto-detect repeating shape group).
    group_size: u16 = 0,
    n_mats: u16 = 0,
    n_bufs: u16 = 0,
    pad1: u16 = 0,
    buf_bytes: [max_bufs_per_client]u64 = @splat(0),
    mats: [max_mats_per_model]Mat = undefined,
};

pub const ImportIoBuf = extern struct {
    header: Header = .{ .op = .import_io_buf },
    buf_slot: u16 = 0,
    flags: u16 = 0,
    pad: u32 = 0,
};

pub const Step = extern struct {
    mat: u16,
    in: u16,
    out: u16,
    flags: u16 = 0,
};

pub const Run = extern struct {
    header: Header = .{ .op = .run },
    deadline_ms: u32 = 0,
    n_steps: u16 = 0,
    slab_group: u16 = 0,
    steps: [max_steps]Step = undefined,
};

pub const Reply = extern struct {
    magic: u32 = magic_v2,
    status: Status,
    seq: u32 = 0,
    model_id: u16 = 0,
    n_bufs: u16 = 0,
    reply_flags: u32 = 0,
    active_models: u16 = 0,
    queue_depth: u16 = 0,
    engine_ns: u64 = 0,
    queue_wait_ns: u64 = 0,
    pinned_bytes_total: u64 = 0,
    buf_bytes: [max_bufs_per_client]u64 = @splat(0),
    buf_offsets: [max_bufs_per_client]u64 = @splat(0),
};

pub const SlotInfo = extern struct {
    active: u8 = 0,
    priority: Priority = .realtime,
    residency: Residency = .resident,
    cached_anep: u8 = 0,
    model_id: u16 = 0,
    refcount: u16 = 0,
    n_mats: u16 = 0,
    group_size: u16 = 0,
    idle_s: u32 = 0,
    pinned_bytes: u64 = 0,
    key: [key_bytes]u8 = @splat(0),
};

pub const StatusReply = extern struct {
    magic: u32 = magic_v2,
    status: Status = .ok,
    seq: u32 = 0,
    n_models: u16 = 0,
    queue_depth: u16 = 0,
    abi_minor: u16 = 0,
    flags: u16 = 0, // bit 0: mem_pressure, bit 1: p3_paused, bit 2: on_battery, bit 3: slab_stream_enabled
    pinned_bytes_total: u64 = 0,
    pinned_cap_bytes: u64 = 0,
    mem_available_bytes: u64 = 0,
    psi_some_avg10_pct100: u32 = 0,
    psi_full_avg10_pct100: u32 = 0,
    heatpipe_mw: u32 = 0,
    battery_pct: u32 = 100,
    slots: [max_models]SlotInfo = @splat(.{}),
};

pub const max_request = @max(@sizeOf(RegisterModel), @sizeOf(Run));

comptime {
    assert(@sizeOf(Header) == 16);
    assert(@sizeOf(Mat) == 32);
    assert(@sizeOf(Step) == 8);
    assert(@sizeOf(Run) == 16 + 8 + max_steps * 8);
    assert(@sizeOf(Reply) == 48 + max_bufs_per_client * 16);
    assert(@sizeOf(SlotInfo) == 56);
    assert(@sizeOf(RegisterModel) < 64 * 1024);
}

test "priority quanta and idle TTLs match design table" {
    const s = std.time.ns_per_s;
    try std.testing.expectEqual(@as(u16, 64), Priority.realtime.quantum());
    try std.testing.expectEqual(@as(u16, 16), Priority.interactive.quantum());
    try std.testing.expectEqual(@as(u16, 8), Priority.foreground.quantum());
    try std.testing.expectEqual(@as(u16, 4), Priority.background.quantum());

    // AC (60s base): P0=60s, P1=180s, P2=90s, P3=15s
    try std.testing.expectEqual(60 * s, Priority.realtime.idleTtlNs(60 * s, false));
    try std.testing.expectEqual(180 * s, Priority.interactive.idleTtlNs(60 * s, false));
    try std.testing.expectEqual(90 * s, Priority.foreground.idleTtlNs(60 * s, false));
    try std.testing.expectEqual(15 * s, Priority.background.idleTtlNs(60 * s, false));

    // Battery / hot (60s base): P0=30s, P1=60s, P2=30s, P3=5s
    try std.testing.expectEqual(30 * s, Priority.realtime.idleTtlNs(60 * s, true));
    try std.testing.expectEqual(60 * s, Priority.interactive.idleTtlNs(60 * s, true));
    try std.testing.expectEqual(30 * s, Priority.foreground.idleTtlNs(60 * s, true));
    try std.testing.expectEqual(5 * s, Priority.background.idleTtlNs(60 * s, true));
}
