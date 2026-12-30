//! STRÖM (Project 4) — Audited Incremental Specialized Aggregator, Scale-Out
//! Wyhash Two-Sided Join, Full-Recompute Comparison & Cold-mmap v2 SoA Benchmark
//!
//! Honest Scope Note (post independent audit):
//!   - `StromEngine` is a FIXED-SLOT SPECIALIZED INCREMENTAL AGGREGATOR + 4-level
//!     ref-count propagator (NOT a general DBSP Datalog-to-circuit compiler).
//!   - It imports the Z3-verified scalar/ring helpers from `dbsp_core_malm.zig`
//!     and is verified under BOTH `-O ReleaseSafe` (every Malm `:requires`,
//!     `:ensures`, and `:invariant` active at runtime) and `-O ReleaseFast`.
//!   - Benchmarks directly compare Incremental vs Full-Recompute-Per-Batch across
//!     realistic desktop cardinalities (16 and 64 entities) AND scale-out Wyhash
//!     cardinalities (4,096 and 16,384 entities) using real 48-byte `virke.facts`
//!     `Datom` records and real 64-bit Wyhash entity IDs (`format.zig:679-686`).
//!   - Memory tracking covers ALL runtime state (engine + bounded circular
//!     `UndoRing` + `KeyframeStore`), and the +1M churn soak actively writes every
//!     datom through the bounded circular `UndoRing` (never `undo = null`).
//!   - Benchmark C writes a real 16 KB page-aligned `FORMAT_VERSION_V2` SoA file,
//!     evicts page cache via `fadvise64(POSIX_FADV_DONTNEED)`, mmaps it cold, and
//!     measures BOTH filter-only scan AND true end-to-end backfill (scan + dict
//!     remap + view ingestion).

const std = @import("std");
const builtin = @import("builtin");
const linux = std.os.linux;
const Allocator = std.mem.Allocator;
const Alignment = std.mem.Alignment;
const dbsp = @import("dbsp_core_malm.zig");
const malm_rt = @import("malm_rt.zig");

// ============================================================================
// 1. Exact virke.facts Binary Layout & Wyhash Entity IDs (format.zig)
// ============================================================================

pub const PAGE_SIZE: usize = 16 * 1024;
pub const FORMAT_VERSION_V2: u32 = 2;
pub const SEG_MAGIC: [8]u8 = "VKFACTS1".*;
pub const HOT_MAX_DATOMS: usize = 131_072; // StoreConfig.hot_max_datoms (store.zig:51)
pub const POSIX_FADV_DONTNEED: usize = 4;

pub const ValKind = enum(u8) {
    snabb_imm = 0,
    f64_inline = 1,
    kw_id = 2,
    snabb_leaf = 3,
    flat_blob = 4,
    entity_ref = 5,
};

pub const OpKind = enum(u8) {
    assert = 1,
    retract = 2,
    /// Value-carrying full state checkpoint (format.zig:51-52, rollup.zig:98).
    keyframe = 3,
    /// Irreversible privacy erasure (`facts forget`).
    tombstone = 4,
};

pub const Producer = enum(u16) {
    unknown = 0,
    obs = 1,
    segel = 2,
    roder = 3,
    eko = 4,
    varv = 5,
    tern = 6,
    skal = 7,
    chrome = 8,
    kaj = 9,
    factd = 10,
    spejare = 11,
    malm = 12,
    bench = 13,
    _,
};

/// Exact 48-byte virke.facts Datom (`projects/virke/src/facts/format.zig:79-93`).
pub const Datom = extern struct {
    tx_ns: i64,
    tx_seq: u64,
    entity: u64,
    val_raw: u64,
    attr_id: u32,
    val_len: u32,
    val_kind: ValKind,
    op: OpKind,
    producer: u16,
    flags: u32,
};
comptime {
    std.debug.assert(@sizeOf(Datom) == 48);
}

/// Exact `projects/virke/src/facts/format.zig:679-686` Wyhash entity ID.
pub fn entityId(ns: []const u8, key: []const u8) u64 {
    var h = std.hash.Wyhash.init(0x5649_524B_4546_4143);
    h.update(ns);
    h.update(&.{0});
    h.update(key);
    const id = h.final();
    return if (id == 0) 1 else id;
}

pub fn entityIdInt(ns: []const u8, key: i64) u64 {
    var buf: [8]u8 = undefined;
    std.mem.writeInt(i64, &buf, key, .little);
    return entityId(ns, &buf);
}

// Synthetic View A/B/C scenario attributes (clearly marked synthetic where not yet emitted in repo):
// Note: in production virke.facts today, obs emits :obs/temp-max-c & :obs/psi-some-ms,
// segel emits :segel/frame-draw-us, :segel/frame-miss?, :segel/active-ws, :segel/focus,
// :segel/checkpoint, :segel/ws-tree, and varv emits :varv/worker-state, :varv/ask-open?,
// :varv/heavy-slot-holder, :varv/open-threads, :varv/focused-thread.
const ATTR_SYN_WIN_WS: u32 = 1; // synthetic proposed attr (not yet emitted by segel)
const ATTR_SEGEL_FOCUS: u32 = 2; // real repo attr (:segel/focus)
const ATTR_SYN_WS_LAYOUT: u32 = 3; // synthetic proposed attr (not yet emitted by segel)
const ATTR_OBS_TEMP_MAX_C: u32 = 4; // real repo attr (:obs/temp-max-c, scaled deci-C)
const ATTR_OBS_PSI_SOME_MS: u32 = 5; // real repo attr (:obs/psi-some-ms)
const ATTR_VARV_ASK_GROUP: u32 = 10; // open ask keyed by 64-bit (area, kind) group signature
const ATTR_SYN_JJ_CHANGE: u32 = 20; // synthetic proposed attr
const ATTR_SYN_BAZEL_ACTION: u32 = 21; // synthetic proposed attr
const ATTR_SYN_WORKER_ACT: u32 = 22; // synthetic proposed attr
const ATTR_PROC_CPU_PCT: u32 = 23; // models derived :proc/cpu-ms delta per worker

// Real repo attributes exercised in Benchmark B (scale-out Wyhash dynamic 2-sided join)
const ATTR_SEGEL_FRAME_DRAW_US: u32 = 101;
const ATTR_PROC_PSS_KB: u32 = 102;
const ATTR_VARV_WORKER_STATE: u32 = 103;
const ATTR_SCHED_REGIME: u32 = 104;

// Domain bounds for fixed-slot desktop specialized aggregator
const MAX_WINDOWS: usize = 64;
const MAX_WORKSPACES: usize = 8;
const MAX_LAYOUTS: usize = 4;
const MAX_ASKS: usize = 64;
const ASK_GROUP_CAP: usize = 256; // open-addressing map for arbitrary group keys (no hard 6-class cap!)
const ASK_GROUP_MASK: usize = ASK_GROUP_CAP - 1;
const MAX_CHANGES: usize = 32;
const MAX_ACTIONS: usize = 32;
const MAX_WORKERS: usize = 16;
const SLIDING_WIN_CAP: u32 = 4096;
const UNDO_RING_CAP: u32 = 262_144; // 262,144 * 20 B = 5,242,880 B (5.0 MiB) bounded circular undo ring

// Aligned with real desktop/build/obs-sampler/src/sched_policy_core.malm:126-138
const THERMAL_TEMP_THRESH: i64 = 720; // 72.0 C (real sched_policy_core.malm trigger!)
const THERMAL_CLEAR_THRESH: i64 = 650; // 65.0 C (real sched_policy_core.malm clear!)
const PSI_THRESH: i64 = 10; // > 10 ms (real sched_policy_core.malm trigger!)
const PCORE_HOG_THRESH: i64 = 90; // 90%

const NUM_BATCHES: usize = 10_000;
const BATCH_SIZE: usize = 20;
const TOTAL_DATOMS: usize = NUM_BATCHES * BATCH_SIZE; // 200,000 datoms
const NUM_EPOCHS: usize = 100;
const BATCHES_PER_EPOCH: usize = NUM_BATCHES / NUM_EPOCHS; // 100 batches = 2,000 datoms/epoch

// ============================================================================
// 2. Low-Level Linux Helpers (Zig 0.17.1 safe)
// ============================================================================

inline fn nowNs() u64 {
    var ts: linux.timespec = undefined;
    _ = linux.clock_gettime(.MONOTONIC, &ts);
    return @as(u64, @intCast(ts.sec)) * 1_000_000_000 + @as(u64, @intCast(ts.nsec));
}

fn writeAll(fd: i32, bytes: []const u8) void {
    var off: usize = 0;
    while (off < bytes.len) {
        const rc = linux.write(fd, bytes.ptr + off, bytes.len - off);
        if (linux.errno(rc) != .SUCCESS) break;
        off += rc;
    }
}

fn print(comptime fmt: []const u8, args: anytype) void {
    var buf: [4096]u8 = undefined;
    const s = std.fmt.bufPrint(&buf, fmt, args) catch return;
    writeAll(1, s);
}

fn pinToCpu(cpu_id: u6) bool {
    var mask: [16]u64 = @splat(0);
    mask[0] = @as(u64, 1) << cpu_id;
    const rc = linux.syscall3(.sched_setaffinity, 0, @sizeOf(@TypeOf(mask)), @intFromPtr(&mask));
    return linux.errno(rc) == .SUCCESS;
}

fn currentCpu() u32 {
    var cpu: u32 = 999;
    var node: u32 = 0;
    _ = linux.syscall3(.getcpu, @intFromPtr(&cpu), @intFromPtr(&node), 0);
    return cpu;
}

const ProcMem = struct {
    vm_rss_kb: u64 = 0,
    vm_hwm_kb: u64 = 0,
};

fn readProcMem() ProcMem {
    var res = ProcMem{};
    const fd_rc = linux.openat(linux.AT.FDCWD, "/proc/self/status", .{ .ACCMODE = .RDONLY }, 0);
    if (linux.errno(fd_rc) != .SUCCESS) return res;
    const fd: i32 = @intCast(fd_rc);
    defer _ = linux.close(fd);

    var buf: [8192]u8 = undefined;
    const n_rc = linux.read(fd, &buf, buf.len);
    if (linux.errno(n_rc) != .SUCCESS or n_rc == 0) return res;
    const text = buf[0..n_rc];

    var lines = std.mem.splitScalar(u8, text, '\n');
    while (lines.next()) |line| {
        if (std.mem.startsWith(u8, line, "VmRSS:")) {
            res.vm_rss_kb = parseKbField(line["VmRSS:".len..]);
        } else if (std.mem.startsWith(u8, line, "VmHWM:")) {
            res.vm_hwm_kb = parseKbField(line["VmHWM:".len..]);
        }
    }
    return res;
}

fn parseKbField(rest: []const u8) u64 {
    const trimmed = std.mem.trim(u8, rest, " \t");
    var i: usize = 0;
    while (i < trimmed.len and trimmed[i] >= '0' and trimmed[i] <= '9') : (i += 1) {}
    return std.fmt.parseInt(u64, trimmed[0..i], 10) catch 0;
}

// ============================================================================
// 3. Tracking Allocator (Accounts for Engine + Circular UndoRing + Keyframes!)
// ============================================================================

const TrackingAllocator = struct {
    parent: Allocator,
    live: u64 = 0,
    peak: u64 = 0,
    allocs: u64 = 0,
    frees: u64 = 0,

    const vtable: Allocator.VTable = .{
        .alloc = alloc,
        .resize = resize,
        .remap = remap,
        .free = free,
    };

    pub fn allocator(self: *TrackingAllocator) Allocator {
        return .{ .ptr = self, .vtable = &vtable };
    }

    fn alloc(ctx: *anyopaque, len: usize, a: Alignment, ra: usize) ?[*]u8 {
        const self: *TrackingAllocator = @ptrCast(@alignCast(ctx));
        const p = self.parent.rawAlloc(len, a, ra) orelse return null;
        self.allocs += 1;
        self.live += len;
        if (self.live > self.peak) self.peak = self.live;
        return p;
    }

    fn resize(ctx: *anyopaque, mem: []u8, a: Alignment, new_len: usize, ra: usize) bool {
        const self: *TrackingAllocator = @ptrCast(@alignCast(ctx));
        if (!self.parent.rawResize(mem, a, new_len, ra)) return false;
        self.live = self.live + new_len - mem.len;
        if (self.live > self.peak) self.peak = self.live;
        return true;
    }

    fn remap(ctx: *anyopaque, mem: []u8, a: Alignment, new_len: usize, ra: usize) ?[*]u8 {
        const self: *TrackingAllocator = @ptrCast(@alignCast(ctx));
        const p = self.parent.rawRemap(mem, a, new_len, ra) orelse return null;
        self.live = self.live + new_len - mem.len;
        if (self.live > self.peak) self.peak = self.live;
        return p;
    }

    fn free(ctx: *anyopaque, mem: []u8, a: Alignment, ra: usize) void {
        const self: *TrackingAllocator = @ptrCast(@alignCast(ctx));
        self.parent.rawFree(mem, a, ra);
        self.frees += 1;
        self.live -= mem.len;
    }
};

// ============================================================================
// 4. Deterministic PRNG & FNV-1a Hasher
// ============================================================================

const SplitMix64 = struct {
    state: u64,
    inline fn next(self: *SplitMix64) u64 {
        self.state +%= 0x9e3779b97f4a7c15;
        var z = self.state;
        z = (z ^ (z >> 30)) *% 0xbf58476d1ce4e5b9;
        z = (z ^ (z >> 27)) *% 0x94d049bb133111eb;
        return z ^ (z >> 31);
    }
    inline fn range(self: *SplitMix64, n: u64) u64 {
        return self.next() % n;
    }
};

inline fn fnvMix(h: u64, x: u64) u64 {
    return (h ^ x) *% 0x100000001b3;
}

// ============================================================================
// 5. Bounded Circular UndoRing (Tracked!) & Keyframe Snapshot
// ============================================================================

const UndoEntry = extern struct {
    attr_id: u32,
    entity: u32,
    prev_val: u32,
    new_val: u32,
    prev_present: u8,
    new_present: u8,
    op: OpKind,
    _pad: u8 = 0,
};
comptime {
    std.debug.assert(@sizeOf(UndoEntry) == 20);
}

/// Bounded circular reverse-delta journal backed by Z3-verified `dbsp.WindowRingState`.
/// Pre-allocated and pre-faulted inside the engine's `TrackingAllocator` so that
/// 100% of undo memory is accounted for and stays flat under infinite churn.
const CircularUndoRing = struct {
    ring: dbsp.WindowRingState,
    buf: []UndoEntry,

    pub fn init(alloc: Allocator, cap: u32) !CircularUndoRing {
        const buf = try alloc.alloc(UndoEntry, cap);
        // Pre-fault every page deterministically at init so steady-state ingest incurs 0 faults!
        @memset(buf, std.mem.zeroes(UndoEntry));
        return .{
            .ring = dbsp.window_init(cap),
            .buf = buf,
        };
    }

    pub fn deinit(self: *CircularUndoRing, alloc: Allocator) void {
        alloc.free(self.buf);
    }

    pub inline fn push(self: *CircularUndoRing, entry: UndoEntry) void {
        const slot = dbsp.window_write_slot(&self.ring);
        _ = dbsp.window_push_step(&self.ring);
        self.buf[slot] = entry;
    }

    /// Reads the k-th pushed entry (0-indexed logical tx index) if still retained in the ring.
    pub inline fn getLogical(self: *const CircularUndoRing, tx_idx: u64) ?*const UndoEntry {
        const oldest = self.ring.total_evicted;
        if (tx_idx < oldest or tx_idx >= self.ring.total_pushed) return null;
        const offset = tx_idx - oldest;
        const slot: usize = @intCast((@as(u64, self.ring.head) + offset) % @as(u64, self.ring.cap));
        return &self.buf[slot];
    }

    pub fn byteFootprint(self: *const CircularUndoRing) u64 {
        return @as(u64, self.ring.cap) * @sizeOf(UndoEntry);
    }
};

const AskGroupSlot = struct {
    key: u32 = 0, // 0 = empty slot; non-zero = (area_id << 16 | kind_id) | 1
    count: i64 = 0,
};

const KeyframeSnapshot = struct {
    tx_idx: u32,
    win_ws: [MAX_WINDOWS]u8,
    win_present: [MAX_WINDOWS]u8,
    win_focus: [MAX_WINDOWS]u8,
    ws_layout: [MAX_WORKSPACES]u8,
    ws_present: [MAX_WORKSPACES]u8,
    soc_temp: i64,
    psi_ms: i64,
    thermal_hot: i64,
    ask_group_key: [MAX_ASKS]u32,
    ask_present: [MAX_ASKS]u8,
    jj_active: [MAX_CHANGES]u8,
    action_change: [MAX_ACTIONS]u8,
    action_present: [MAX_ACTIONS]u8,
    worker_action: [MAX_WORKERS]u8,
    worker_present: [MAX_WORKERS]u8,
    worker_pcore: [MAX_WORKERS]i64,
    tombstone_win_mask: u64,
    tombstone_ask_mask: u64,
    tombstone_worker_mask: u16,
};

const TelemetrySample = struct {
    temp: i64,
    psi: i64,
    was_hot: i64,
};
comptime {
    std.debug.assert(@sizeOf(TelemetrySample) == 24);
}

const ProvenanceTrace = struct {
    active: bool,
    worker_id: u8,
    action_id: u8,
    change_id: u8,
    active_hog_count: i64,
};

// ============================================================================
// 6. Fixed-Slot Specialized Incremental Aggregator (`StromEngine`)
//    (Honest description: specialized per-attribute switch + 4-level ref-count
//     propagator + open-addressing key-grouping map; NOT a general DBSP compiler)
// ============================================================================

const StromEngine = struct {
    // Active cardinality bounds (allows benchmarking 16-entity vs 64-entity desktop scale)
    win_cap: usize = MAX_WINDOWS,
    ws_cap: usize = MAX_WORKSPACES,
    ask_cap: usize = MAX_ASKS,
    worker_cap: usize = MAX_WORKERS,

    // --- View A: window ⋈ workspace ⋈ thermal ---
    win_ws: [MAX_WINDOWS]u8 = @splat(0),
    win_present: [MAX_WINDOWS]u8 = @splat(0),
    win_focus: [MAX_WINDOWS]u8 = @splat(0),
    ws_layout: [MAX_WORKSPACES]u8 = @splat(0),
    ws_present: [MAX_WORKSPACES]u8 = @splat(0),

    soc_temp: i64 = 450, // 45.0 C baseline
    psi_ms: i64 = 0,
    thermal_hot: i64 = 0, // {0, 1} via verified threshold_delta + distinct_delta

    join_live_rows: i64 = 0,
    join_focused_hot_rows: i64 = 0,
    join_by_layout: [MAX_LAYOUTS]i64 = @splat(0),
    join_hot_by_layout: [MAX_LAYOUTS]i64 = @splat(0),

    // Bounded Sliding-Window Ring (24 B * 4096 = 98,304 B exact, Z3-verified WindowRingState)
    obs_ring_state: dbsp.WindowRingState,
    obs_ring_buf: [SLIDING_WIN_CAP]TelemetrySample = undefined,
    obs_window_temp_sum: i64 = 0,
    obs_window_hot_count: i64 = 0,

    // --- View B: Honest Key-Grouping Aggregation (GROUP BY arbitrary 32-bit key) ---
    ask_group_key: [MAX_ASKS]u32 = @splat(0),
    ask_present: [MAX_ASKS]u8 = @splat(0),
    group_map: [ASK_GROUP_CAP]AskGroupSlot = @splat(.{}),
    open_groups: i64 = 0, // distinct non-empty groups via dbsp.distinct_delta
    peak_open_asks: i64 = 0,
    peak_open_groups: i64 = 0,
    cur_open_asks: i64 = 0,

    // --- View C: 4-Level Causal Ref-Count Propagator + Hysteresis ---
    jj_active: [MAX_CHANGES]u8 = @splat(0),
    action_change: [MAX_ACTIONS]u8 = @splat(0),
    action_present: [MAX_ACTIONS]u8 = @splat(0),
    worker_action: [MAX_WORKERS]u8 = @splat(0),
    worker_present: [MAX_WORKERS]u8 = @splat(0),
    worker_pcore: [MAX_WORKERS]i64 = @splat(0),

    action_supported: [MAX_ACTIONS]i64 = @splat(0),
    worker_supported: [MAX_WORKERS]i64 = @splat(0),
    pcore_hog_supported: [MAX_WORKERS]i64 = @splat(0),
    hog_total_support: i64 = 0,
    thermal_throttle_support: i64 = 0,
    thermal_throttle_believed: i64 = 0,
    tms_triggers: u64 = 0,
    tms_auto_retractions: u64 = 0,

    // Schmitt-trigger hysteresis state (real sched_policy_core.malm: 72C/65C + 15s dwell)
    hyst_hot: bool = false,
    hyst_cool_since_ns: i64 = 0,
    hyst_triggers: u64 = 0,
    hyst_clears: u64 = 0,

    // Privacy tombstone tracking across ALL entity classes (windows, asks, workers)
    tombstone_win_mask: u64 = 0,
    tombstone_ask_mask: u64 = 0,
    tombstone_worker_mask: u16 = 0,

    datoms_processed: u64 = 0,
    join_delta_emits: u64 = 0,

    pub fn init() StromEngine {
        var eng = StromEngine{
            .obs_ring_state = dbsp.window_init(SLIDING_WIN_CAP),
        };
        @memset(&eng.obs_ring_buf, .{ .temp = 0, .psi = 0, .was_hot = 0 });
        return eng;
    }

    pub fn initScaled(win_cap: usize, ws_cap: usize, ask_cap: usize, worker_cap: usize) StromEngine {
        var eng = init();
        eng.win_cap = @min(win_cap, MAX_WINDOWS);
        eng.ws_cap = @min(ws_cap, MAX_WORKSPACES);
        eng.ask_cap = @min(ask_cap, MAX_ASKS);
        eng.worker_cap = @min(worker_cap, MAX_WORKERS);
        return eng;
    }

    inline fn askGroupSlotIndex(key: u32) usize {
        var k: u32 = key;
        k ^= k >> 16;
        k *%= 0x7feb352d;
        k ^= k >> 15;
        return @intCast(k & ASK_GROUP_MASK);
    }

    fn updateGroupCount(self: *StromEngine, key: u32, delta: i64) void {
        const nz_key: u32 = if (key == 0) 1 else key;
        var idx = askGroupSlotIndex(nz_key);
        while (true) : (idx = (idx + 1) & ASK_GROUP_MASK) {
            const slot = &self.group_map[idx];
            if (slot.key == 0) {
                if (delta > 0) {
                    const dd = dbsp.distinct_delta(0, delta);
                    slot.key = nz_key;
                    slot.count = dbsp.dbsp_integrate_step(0, delta);
                    self.open_groups = dbsp.dbsp_integrate_step(self.open_groups, dd);
                }
                return;
            } else if (slot.key == nz_key) {
                const prev_c = slot.count;
                const dd = dbsp.distinct_delta(prev_c, delta);
                slot.count = dbsp.dbsp_integrate_step(prev_c, delta);
                self.open_groups = dbsp.dbsp_integrate_step(self.open_groups, dd);
                if (slot.count == 0) {
                    // Backward-shift deletion so open-addressing map never leaks tombstones!
                    self.deleteGroupSlotAt(idx);
                }
                return;
            }
        }
    }

    fn deleteGroupSlotAt(self: *StromEngine, start_idx: usize) void {
        var hole = start_idx;
        var cur = (hole + 1) & ASK_GROUP_MASK;
        while (self.group_map[cur].key != 0) : (cur = (cur + 1) & ASK_GROUP_MASK) {
            const home = askGroupSlotIndex(self.group_map[cur].key);
            const dist_cur = (cur -% home) & ASK_GROUP_MASK;
            const dist_hole = (cur -% hole) & ASK_GROUP_MASK;
            if (dist_cur >= dist_hole) {
                self.group_map[hole] = self.group_map[cur];
                hole = cur;
            }
        }
        self.group_map[hole] = .{};
    }

    /// Recomputes ALL derived counters for Views A, B, and C from base tables.
    /// Used BOTH for differential oracle checks AND for Experiment 1A (Full Recompute vs Incremental).
    pub fn rebuildDerivedFromBase(self: *StromEngine) void {
        self.join_live_rows = 0;
        self.join_focused_hot_rows = 0;
        self.join_by_layout = @splat(0);
        self.join_hot_by_layout = @splat(0);

        const th_temp = dbsp.threshold_weight(self.soc_temp, THERMAL_TEMP_THRESH);
        const th_psi = dbsp.threshold_weight(self.psi_ms, PSI_THRESH + 1);
        self.thermal_hot = dbsp.distinct_weight(th_temp + th_psi);

        for (0..self.win_cap) |w| {
            if (self.win_present[w] == 0) continue;
            const ws = self.win_ws[w];
            if (ws < self.ws_cap and self.ws_present[ws] != 0) {
                const lay = self.ws_layout[ws];
                self.join_live_rows += 1;
                self.join_by_layout[lay] += 1;
                if (self.thermal_hot > 0) {
                    self.join_hot_by_layout[lay] += 1;
                    if (self.win_focus[w] != 0) self.join_focused_hot_rows += 1;
                }
            }
        }

        // Rebuild View B open-addressing group map
        self.group_map = @splat(.{});
        self.cur_open_asks = 0;
        self.open_groups = 0;
        for (0..self.ask_cap) |a| {
            if (self.ask_present[a] != 0) {
                self.cur_open_asks += 1;
                self.updateGroupCount(self.ask_group_key[a], 1);
            }
        }

        // Rebuild View C 4-level causal ref-count lattice
        self.action_supported = @splat(0);
        for (0..MAX_ACTIONS) |a| {
            if (self.action_present[a] != 0) {
                const c = self.action_change[a];
                if (c < MAX_CHANGES and self.jj_active[c] != 0) {
                    self.action_supported[a] = 1;
                }
            }
        }
        self.worker_supported = @splat(0);
        self.pcore_hog_supported = @splat(0);
        self.hog_total_support = 0;
        for (0..self.worker_cap) |w| {
            if (self.worker_present[w] != 0) {
                const a = self.worker_action[w];
                if (a < MAX_ACTIONS and self.action_supported[a] > 0) {
                    self.worker_supported[w] = 1;
                    if (self.worker_pcore[w] >= PCORE_HOG_THRESH) {
                        self.pcore_hog_supported[w] = 1;
                        self.hog_total_support += 1;
                    }
                }
            }
        }
        self.thermal_throttle_support = if (self.soc_temp >= THERMAL_TEMP_THRESH) self.hog_total_support else 0;
        self.thermal_throttle_believed = dbsp.distinct_weight(self.thermal_throttle_support);
    }

    // ---- View A Incremental Join Helper ----
    inline fn applyWinJoinDelta(self: *StromEngine, w: usize, ws: u8, dw: i16) void {
        if (ws >= self.ws_cap or self.ws_present[ws] == 0) return;
        const lay = self.ws_layout[ws];
        const b: i16 = 1;
        const jd: i64 = @intCast(dbsp.dbsp_bilinear_delta(0, dw, b, 0));
        self.join_live_rows = dbsp.dbsp_integrate_step(self.join_live_rows, jd);
        self.join_by_layout[lay] = dbsp.dbsp_integrate_step(self.join_by_layout[lay], jd);
        if (self.thermal_hot > 0) {
            self.join_hot_by_layout[lay] = dbsp.dbsp_integrate_step(self.join_hot_by_layout[lay], jd);
            if (self.win_focus[w] != 0) {
                self.join_focused_hot_rows = dbsp.dbsp_integrate_step(self.join_focused_hot_rows, jd);
            }
        }
        self.join_delta_emits += 1;
    }

    inline fn updateThermalHot(self: *StromEngine, new_temp: i64, new_psi: i64, tx_ns: i64) void {
        const old_temp_hot: i64 = dbsp.threshold_weight(self.soc_temp, THERMAL_TEMP_THRESH);
        const old_psi_hot: i64 = dbsp.threshold_weight(self.psi_ms, PSI_THRESH + 1);
        const old_comb: i64 = dbsp.zset_add(old_temp_hot, old_psi_hot);

        const d_temp = dbsp.dbsp_diff_step(self.soc_temp, new_temp);
        const d_psi = dbsp.dbsp_diff_step(self.psi_ms, new_psi);
        const dt_temp = dbsp.threshold_delta(self.soc_temp, d_temp, THERMAL_TEMP_THRESH);
        const dt_psi = dbsp.threshold_delta(self.psi_ms, d_psi, PSI_THRESH + 1);
        const d_comb = dbsp.zset_add(dt_temp, dt_psi);
        const d_hot = dbsp.distinct_delta(old_comb, d_comb);

        // Update Z3-verified Schmitt-trigger hysteresis (72C/65C + 15s dwell)
        if (tx_ns > 0) {
            const is_cool = (new_temp < THERMAL_CLEAR_THRESH) and (new_psi < 2);
            if (!is_cool) {
                self.hyst_cool_since_ns = 0;
            } else if (self.hyst_cool_since_ns == 0) {
                self.hyst_cool_since_ns = tx_ns;
            }
            const cool_elapsed: u64 = if (is_cool and self.hyst_cool_since_ns > 0 and tx_ns >= self.hyst_cool_since_ns)
                @intCast(tx_ns - self.hyst_cool_since_ns)
            else
                0;
            const next_hyst = dbsp.thermal_hysteresis_step(self.hyst_hot, new_temp, new_psi, cool_elapsed);
            if (next_hyst and !self.hyst_hot) self.hyst_triggers += 1;
            if (!next_hyst and self.hyst_hot) self.hyst_clears += 1;
            self.hyst_hot = next_hyst;
        }

        if (dt_temp != 0) {
            const new_sup: i64 = if (new_temp >= THERMAL_TEMP_THRESH) self.hog_total_support else 0;
            const d_sup = dbsp.dbsp_diff_step(self.thermal_throttle_support, new_sup);
            if (d_sup != 0) {
                const d_bel = dbsp.tms_support_delta(self.thermal_throttle_support, d_sup);
                self.thermal_throttle_support = dbsp.dbsp_integrate_step(self.thermal_throttle_support, d_sup);
                self.thermal_throttle_believed = dbsp.dbsp_integrate_step(self.thermal_throttle_believed, d_bel);
                if (d_bel > 0) self.tms_triggers += 1;
                if (d_bel < 0) self.tms_auto_retractions += 1;
            }
        }

        self.soc_temp = new_temp;
        self.psi_ms = new_psi;

        if (d_hot != 0) {
            self.thermal_hot = dbsp.dbsp_integrate_step(self.thermal_hot, d_hot);
            for (0..MAX_LAYOUTS) |l| {
                const w_l = self.join_by_layout[l];
                if (w_l != 0) {
                    const jd: i64 = @intCast(dbsp.zset_mul(@intCast(w_l), @intCast(d_hot)));
                    self.join_hot_by_layout[l] = dbsp.dbsp_integrate_step(self.join_hot_by_layout[l], jd);
                }
            }
            var f_cnt: i64 = 0;
            for (0..self.win_cap) |w| {
                if (self.win_present[w] != 0 and self.win_focus[w] != 0) {
                    const ws = self.win_ws[w];
                    if (ws < self.ws_cap and self.ws_present[ws] != 0) f_cnt += 1;
                }
            }
            const f_jd: i64 = @intCast(dbsp.zset_mul(@intCast(f_cnt), @intCast(d_hot)));
            self.join_focused_hot_rows = dbsp.dbsp_integrate_step(self.join_focused_hot_rows, f_jd);
            self.join_delta_emits += 1;
        }
    }

    // ---- View C 4-Level Causal Ref-Count Propagator Helpers ----
    fn propagateHogDelta(self: *StromEngine, w: usize, new_hog: i64) void {
        const old_hog = self.pcore_hog_supported[w];
        if (old_hog == new_hog) return;
        const dh = dbsp.dbsp_diff_step(old_hog, new_hog);
        self.pcore_hog_supported[w] = new_hog;
        self.hog_total_support = dbsp.dbsp_integrate_step(self.hog_total_support, dh);

        if (self.soc_temp >= THERMAL_TEMP_THRESH) {
            const d_bel = dbsp.tms_support_delta(self.thermal_throttle_support, dh);
            self.thermal_throttle_support = dbsp.dbsp_integrate_step(self.thermal_throttle_support, dh);
            self.thermal_throttle_believed = dbsp.dbsp_integrate_step(self.thermal_throttle_believed, d_bel);
            if (d_bel > 0) self.tms_triggers += 1;
            if (d_bel < 0) self.tms_auto_retractions += 1;
        }
    }

    fn propagateWorkerSupport(self: *StromEngine, w: usize) void {
        const new_sup: i64 = if (self.worker_present[w] != 0 and
            self.worker_action[w] < MAX_ACTIONS and
            self.action_supported[self.worker_action[w]] > 0) 1 else 0;
        if (new_sup == self.worker_supported[w]) return;
        self.worker_supported[w] = new_sup;
        const new_hog: i64 = if (new_sup > 0 and self.worker_pcore[w] >= PCORE_HOG_THRESH) 1 else 0;
        self.propagateHogDelta(w, new_hog);
    }

    fn propagateActionSupport(self: *StromEngine, a: usize) void {
        const new_sup: i64 = if (self.action_present[a] != 0 and
            self.action_change[a] < MAX_CHANGES and
            self.jj_active[self.action_change[a]] != 0) 1 else 0;
        if (new_sup == self.action_supported[a]) return;
        self.action_supported[a] = new_sup;
        for (0..self.worker_cap) |w| {
            if (self.worker_present[w] != 0 and self.worker_action[w] == a) {
                self.propagateWorkerSupport(w);
            }
        }
    }

    pub fn traceThermalProvenance(self: *const StromEngine) ProvenanceTrace {
        if (self.thermal_throttle_believed == 0) {
            return .{ .active = false, .worker_id = 0, .action_id = 0, .change_id = 0, .active_hog_count = 0 };
        }
        // Linear scan over MAX_WORKERS (16 slots) returning first supported hog
        for (0..self.worker_cap) |w| {
            if (self.pcore_hog_supported[w] > 0) {
                const a = self.worker_action[w];
                const c = self.action_change[a];
                return .{
                    .active = true,
                    .worker_id = @intCast(w),
                    .action_id = a,
                    .change_id = c,
                    .active_hog_count = self.hog_total_support,
                };
            }
        }
        return .{ .active = false, .worker_id = 0, .action_id = 0, .change_id = 0, .active_hog_count = 0 };
    }

    /// Base-table-only mutation (no derived view updates!) used for Experiment 1A
    /// (Full Recompute Per Batch comparison against incremental ingestion).
    pub fn applyBaseOnly(self: *StromEngine, d: *const Datom) void {
        self.datoms_processed += 1;
        if (d.op == .tombstone) {
            switch (d.attr_id) {
                ATTR_VARV_ASK_GROUP => {
                    const a: usize = @intCast(d.entity % self.ask_cap);
                    self.tombstone_ask_mask |= (@as(u64, 1) << @intCast(a));
                    self.ask_present[a] = 0;
                },
                ATTR_SYN_WORKER_ACT, ATTR_PROC_CPU_PCT => {
                    const w: usize = @intCast(d.entity % self.worker_cap);
                    self.tombstone_worker_mask |= (@as(u16, 1) << @intCast(w));
                    self.worker_present[w] = 0;
                    self.worker_pcore[w] = 0;
                },
                else => {
                    const w: usize = @intCast(d.entity % self.win_cap);
                    self.tombstone_win_mask |= (@as(u64, 1) << @intCast(w));
                    self.win_present[w] = 0;
                    self.win_focus[w] = 0;
                },
            }
            return;
        }
        // Note: OpKind.keyframe is VALUE-CARRYING (matching format.zig:51-52 / rollup.zig:98)!
        switch (d.attr_id) {
            ATTR_SYN_WIN_WS => {
                const w: usize = @intCast(d.entity % self.win_cap);
                if ((self.tombstone_win_mask & (@as(u64, 1) << @intCast(w))) != 0) return;
                if (d.op == .retract) {
                    self.win_present[w] = 0;
                } else {
                    self.win_present[w] = 1;
                    self.win_ws[w] = @intCast(d.val_raw % self.ws_cap);
                }
            },
            ATTR_SEGEL_FOCUS => {
                const w: usize = @intCast(d.entity % self.win_cap);
                if ((self.tombstone_win_mask & (@as(u64, 1) << @intCast(w))) != 0) return;
                self.win_focus[w] = if (d.op == .retract or d.val_raw == 0) 0 else 1;
            },
            ATTR_SYN_WS_LAYOUT => {
                const ws: usize = @intCast(d.entity % self.ws_cap);
                if (d.op == .retract) {
                    self.ws_present[ws] = 0;
                } else {
                    self.ws_present[ws] = 1;
                    self.ws_layout[ws] = @intCast(d.val_raw % MAX_LAYOUTS);
                }
            },
            ATTR_OBS_TEMP_MAX_C => {
                self.soc_temp = @intCast(d.val_raw);
            },
            ATTR_OBS_PSI_SOME_MS => {
                self.psi_ms = @intCast(d.val_raw);
            },
            ATTR_VARV_ASK_GROUP => {
                const a: usize = @intCast(d.entity % self.ask_cap);
                if ((self.tombstone_ask_mask & (@as(u64, 1) << @intCast(a))) != 0) return;
                if (d.op == .retract) {
                    self.ask_present[a] = 0;
                } else {
                    self.ask_present[a] = 1;
                    self.ask_group_key[a] = @intCast(d.val_raw & 0xffff_ffff);
                }
            },
            ATTR_SYN_JJ_CHANGE => {
                const c: usize = @intCast(d.entity % MAX_CHANGES);
                self.jj_active[c] = if (d.op == .retract or d.val_raw == 0) 0 else 1;
            },
            ATTR_SYN_BAZEL_ACTION => {
                const a: usize = @intCast(d.entity % MAX_ACTIONS);
                if (d.op == .retract) {
                    self.action_present[a] = 0;
                } else {
                    self.action_present[a] = 1;
                    self.action_change[a] = @intCast(d.val_raw % MAX_CHANGES);
                }
            },
            ATTR_SYN_WORKER_ACT => {
                const w: usize = @intCast(d.entity % self.worker_cap);
                if ((self.tombstone_worker_mask & (@as(u16, 1) << @intCast(w))) != 0) return;
                if (d.op == .retract) {
                    self.worker_present[w] = 0;
                } else {
                    self.worker_present[w] = 1;
                    self.worker_action[w] = @intCast(d.val_raw % MAX_ACTIONS);
                }
            },
            ATTR_PROC_CPU_PCT => {
                const w: usize = @intCast(d.entity % self.worker_cap);
                if ((self.tombstone_worker_mask & (@as(u16, 1) << @intCast(w))) != 0) return;
                self.worker_pcore[w] = if (d.op == .retract) 0 else @intCast(d.val_raw);
            },
            else => {},
        }
    }

    /// Incremental ingestion of one 48-byte Datom into all 3 standing views,
    /// optionally writing to a bounded `CircularUndoRing`.
    /// Note: `OpKind.keyframe` is VALUE-CARRYING (applied identically to `.assert`!).
    pub fn ingestDatom(self: *StromEngine, d: *const Datom, undo_ring: ?*CircularUndoRing, record_obs_ring: bool) void {
        self.datoms_processed += 1;

        var u = UndoEntry{
            .attr_id = d.attr_id,
            .entity = @intCast(d.entity & 0xffff_ffff),
            .prev_val = 0,
            .new_val = @intCast(d.val_raw & 0xffff_ffff),
            .prev_present = 0,
            .new_present = 0,
            .op = d.op,
        };

        // Irreversible privacy tombstone covering ALL entity classes (windows, asks, workers)
        if (d.op == .tombstone) {
            switch (d.attr_id) {
                ATTR_VARV_ASK_GROUP => {
                    const a: usize = @intCast(d.entity % self.ask_cap);
                    self.tombstone_ask_mask |= (@as(u64, 1) << @intCast(a));
                    if (self.ask_present[a] != 0) {
                        self.updateGroupCount(self.ask_group_key[a], -1);
                        self.ask_present[a] = 0;
                        self.cur_open_asks = dbsp.dbsp_integrate_step(self.cur_open_asks, -1);
                    }
                },
                ATTR_SYN_WORKER_ACT, ATTR_PROC_CPU_PCT => {
                    const w: usize = @intCast(d.entity % self.worker_cap);
                    self.tombstone_worker_mask |= (@as(u16, 1) << @intCast(w));
                    self.worker_present[w] = 0;
                    self.worker_pcore[w] = 0;
                    self.propagateWorkerSupport(w);
                },
                else => {
                    const w: usize = @intCast(d.entity % self.win_cap);
                    self.tombstone_win_mask |= (@as(u64, 1) << @intCast(w));
                    if (self.win_present[w] != 0) {
                        self.applyWinJoinDelta(w, self.win_ws[w], -1);
                        self.win_present[w] = 0;
                        self.win_focus[w] = 0;
                    }
                },
            }
            if (undo_ring) |ur| ur.push(u);
            return;
        }

        // Both `.assert` and `.keyframe` are value-carrying!
        switch (d.attr_id) {
            ATTR_SYN_WIN_WS => {
                const w: usize = @intCast(d.entity % self.win_cap);
                if ((self.tombstone_win_mask & (@as(u64, 1) << @intCast(w))) != 0) {
                    if (undo_ring) |ur| ur.push(u);
                    return;
                }
                u.prev_present = self.win_present[w];
                u.prev_val = self.win_ws[w];
                if (d.op == .retract) {
                    if (self.win_present[w] != 0) {
                        self.applyWinJoinDelta(w, self.win_ws[w], -1);
                        self.win_present[w] = 0;
                    }
                    u.new_present = 0;
                } else {
                    const new_ws: u8 = @intCast(d.val_raw % self.ws_cap);
                    if (self.win_present[w] != 0) {
                        if (self.win_ws[w] != new_ws) {
                            self.applyWinJoinDelta(w, self.win_ws[w], -1);
                            self.win_ws[w] = new_ws;
                            self.applyWinJoinDelta(w, new_ws, 1);
                        }
                    } else {
                        self.win_present[w] = 1;
                        self.win_ws[w] = new_ws;
                        self.applyWinJoinDelta(w, new_ws, 1);
                    }
                    u.new_present = 1;
                    u.new_val = new_ws;
                }
            },

            ATTR_SEGEL_FOCUS => {
                const w: usize = @intCast(d.entity % self.win_cap);
                if ((self.tombstone_win_mask & (@as(u64, 1) << @intCast(w))) != 0) {
                    if (undo_ring) |ur| ur.push(u);
                    return;
                }
                const old_f = self.win_focus[w];
                const new_f: u8 = if (d.op == .retract or d.val_raw == 0) 0 else 1;
                u.prev_val = old_f;
                u.new_val = new_f;
                u.prev_present = 1;
                u.new_present = 1;
                if (old_f != new_f) {
                    self.win_focus[w] = new_f;
                    if (self.win_present[w] != 0 and self.thermal_hot > 0) {
                        const ws = self.win_ws[w];
                        if (ws < self.ws_cap and self.ws_present[ws] != 0) {
                            const df = dbsp.dbsp_diff_step(@as(i64, old_f), @as(i64, new_f));
                            self.join_focused_hot_rows = dbsp.dbsp_integrate_step(self.join_focused_hot_rows, df);
                            self.join_delta_emits += 1;
                        }
                    }
                }
            },

            ATTR_SYN_WS_LAYOUT => {
                const ws: usize = @intCast(d.entity % self.ws_cap);
                u.prev_present = self.ws_present[ws];
                u.prev_val = self.ws_layout[ws];
                if (d.op == .retract) {
                    if (self.ws_present[ws] != 0) {
                        const old_lay = self.ws_layout[ws];
                        for (0..self.win_cap) |w| {
                            if (self.win_present[w] != 0 and self.win_ws[w] == ws) {
                                self.join_live_rows = dbsp.dbsp_integrate_step(self.join_live_rows, -1);
                                self.join_by_layout[old_lay] = dbsp.dbsp_integrate_step(self.join_by_layout[old_lay], -1);
                                if (self.thermal_hot > 0) {
                                    self.join_hot_by_layout[old_lay] = dbsp.dbsp_integrate_step(self.join_hot_by_layout[old_lay], -1);
                                    if (self.win_focus[w] != 0) self.join_focused_hot_rows = dbsp.dbsp_integrate_step(self.join_focused_hot_rows, -1);
                                }
                            }
                        }
                        self.ws_present[ws] = 0;
                        self.join_delta_emits += 1;
                    }
                    u.new_present = 0;
                } else {
                    const new_lay: u8 = @intCast(d.val_raw % MAX_LAYOUTS);
                    if (self.ws_present[ws] == 0) {
                        self.ws_present[ws] = 1;
                        self.ws_layout[ws] = new_lay;
                        for (0..self.win_cap) |w| {
                            if (self.win_present[w] != 0 and self.win_ws[w] == ws) {
                                self.join_live_rows = dbsp.dbsp_integrate_step(self.join_live_rows, 1);
                                self.join_by_layout[new_lay] = dbsp.dbsp_integrate_step(self.join_by_layout[new_lay], 1);
                                if (self.thermal_hot > 0) {
                                    self.join_hot_by_layout[new_lay] = dbsp.dbsp_integrate_step(self.join_hot_by_layout[new_lay], 1);
                                    if (self.win_focus[w] != 0) self.join_focused_hot_rows = dbsp.dbsp_integrate_step(self.join_focused_hot_rows, 1);
                                }
                            }
                        }
                        self.join_delta_emits += 1;
                    } else if (self.ws_layout[ws] != new_lay) {
                        const old_lay = self.ws_layout[ws];
                        self.ws_layout[ws] = new_lay;
                        var moved: i64 = 0;
                        for (0..self.win_cap) |w| {
                            if (self.win_present[w] != 0 and self.win_ws[w] == ws) moved += 1;
                        }
                        if (moved > 0) {
                            const neg_moved = dbsp.zset_neg(moved);
                            self.join_by_layout[old_lay] = dbsp.dbsp_integrate_step(self.join_by_layout[old_lay], neg_moved);
                            self.join_by_layout[new_lay] = dbsp.dbsp_integrate_step(self.join_by_layout[new_lay], moved);
                            if (self.thermal_hot > 0) {
                                self.join_hot_by_layout[old_lay] = dbsp.dbsp_integrate_step(self.join_hot_by_layout[old_lay], neg_moved);
                                self.join_hot_by_layout[new_lay] = dbsp.dbsp_integrate_step(self.join_hot_by_layout[new_lay], moved);
                            }
                            self.join_delta_emits += 1;
                        }
                    }
                    u.new_present = 1;
                    u.new_val = new_lay;
                }
            },

            ATTR_OBS_TEMP_MAX_C => {
                u.prev_present = 1;
                u.prev_val = @intCast(self.soc_temp);
                const new_temp: i64 = @intCast(d.val_raw);
                u.new_present = 1;
                u.new_val = @intCast(new_temp);
                self.updateThermalHot(new_temp, self.psi_ms, d.tx_ns);

                if (record_obs_ring) {
                    const slot = dbsp.window_write_slot(&self.obs_ring_state);
                    const evicted = dbsp.window_push_step(&self.obs_ring_state);
                    if (evicted) {
                        const old_s = self.obs_ring_buf[slot];
                        self.obs_window_temp_sum = dbsp.zset_add_sat(self.obs_window_temp_sum, dbsp.zset_neg(old_s.temp));
                        self.obs_window_hot_count = dbsp.zset_add_sat(self.obs_window_hot_count, dbsp.zset_neg(old_s.was_hot));
                    }
                    const is_hot = dbsp.threshold_weight(new_temp, THERMAL_TEMP_THRESH);
                    self.obs_ring_buf[slot] = .{ .temp = new_temp, .psi = self.psi_ms, .was_hot = is_hot };
                    self.obs_window_temp_sum = dbsp.zset_add_sat(self.obs_window_temp_sum, new_temp);
                    self.obs_window_hot_count = dbsp.zset_add_sat(self.obs_window_hot_count, is_hot);
                }
            },

            ATTR_OBS_PSI_SOME_MS => {
                u.prev_present = 1;
                u.prev_val = @intCast(self.psi_ms);
                const new_psi: i64 = @intCast(d.val_raw);
                u.new_present = 1;
                u.new_val = @intCast(new_psi);
                self.updateThermalHot(self.soc_temp, new_psi, d.tx_ns);
            },

            ATTR_VARV_ASK_GROUP => {
                const a: usize = @intCast(d.entity % self.ask_cap);
                if ((self.tombstone_ask_mask & (@as(u64, 1) << @intCast(a))) != 0) {
                    if (undo_ring) |ur| ur.push(u);
                    return;
                }
                u.prev_present = self.ask_present[a];
                u.prev_val = self.ask_group_key[a];
                if (d.op == .retract) {
                    if (self.ask_present[a] != 0) {
                        self.updateGroupCount(self.ask_group_key[a], -1);
                        self.ask_present[a] = 0;
                        self.cur_open_asks = dbsp.dbsp_integrate_step(self.cur_open_asks, -1);
                    }
                    u.new_present = 0;
                } else {
                    const new_key: u32 = @intCast(d.val_raw & 0xffff_ffff);
                    if (self.ask_present[a] != 0) {
                        const old_key = self.ask_group_key[a];
                        if (old_key != new_key) {
                            self.updateGroupCount(old_key, -1);
                            self.updateGroupCount(new_key, 1);
                            self.ask_group_key[a] = new_key;
                        }
                    } else {
                        self.updateGroupCount(new_key, 1);
                        self.ask_present[a] = 1;
                        self.ask_group_key[a] = new_key;
                        self.cur_open_asks = dbsp.dbsp_integrate_step(self.cur_open_asks, 1);
                        if (self.cur_open_asks > self.peak_open_asks) self.peak_open_asks = self.cur_open_asks;
                        if (self.open_groups > self.peak_open_groups) self.peak_open_groups = self.open_groups;
                    }
                    u.new_present = 1;
                    u.new_val = new_key;
                }
            },

            ATTR_SYN_JJ_CHANGE => {
                const c: usize = @intCast(d.entity % MAX_CHANGES);
                u.prev_present = self.jj_active[c];
                u.prev_val = self.jj_active[c];
                const new_active: u8 = if (d.op == .retract or d.val_raw == 0) 0 else 1;
                u.new_present = new_active;
                u.new_val = new_active;
                if (self.jj_active[c] != new_active) {
                    self.jj_active[c] = new_active;
                    for (0..MAX_ACTIONS) |a| {
                        if (self.action_present[a] != 0 and self.action_change[a] == c) {
                            self.propagateActionSupport(a);
                        }
                    }
                }
            },

            ATTR_SYN_BAZEL_ACTION => {
                const a: usize = @intCast(d.entity % MAX_ACTIONS);
                u.prev_present = self.action_present[a];
                u.prev_val = self.action_change[a];
                if (d.op == .retract) {
                    self.action_present[a] = 0;
                    u.new_present = 0;
                } else {
                    self.action_present[a] = 1;
                    self.action_change[a] = @intCast(d.val_raw % MAX_CHANGES);
                    u.new_present = 1;
                    u.new_val = self.action_change[a];
                }
                self.propagateActionSupport(a);
            },

            ATTR_SYN_WORKER_ACT => {
                const w: usize = @intCast(d.entity % self.worker_cap);
                if ((self.tombstone_worker_mask & (@as(u16, 1) << @intCast(w))) != 0) {
                    if (undo_ring) |ur| ur.push(u);
                    return;
                }
                u.prev_present = self.worker_present[w];
                u.prev_val = self.worker_action[w];
                if (d.op == .retract) {
                    self.worker_present[w] = 0;
                    u.new_present = 0;
                } else {
                    self.worker_present[w] = 1;
                    self.worker_action[w] = @intCast(d.val_raw % MAX_ACTIONS);
                    u.new_present = 1;
                    u.new_val = self.worker_action[w];
                }
                self.propagateWorkerSupport(w);
            },

            ATTR_PROC_CPU_PCT => {
                const w: usize = @intCast(d.entity % self.worker_cap);
                if ((self.tombstone_worker_mask & (@as(u16, 1) << @intCast(w))) != 0) {
                    if (undo_ring) |ur| ur.push(u);
                    return;
                }
                u.prev_present = 1;
                u.prev_val = @intCast(self.worker_pcore[w]);
                const new_pct: i64 = if (d.op == .retract) 0 else @intCast(d.val_raw);
                u.new_present = 1;
                u.new_val = @intCast(new_pct);
                self.worker_pcore[w] = new_pct;
                const new_hog: i64 = if (self.worker_supported[w] > 0 and new_pct >= PCORE_HOG_THRESH) 1 else 0;
                self.propagateHogDelta(w, new_hog);
            },

            else => {},
        }

        if (undo_ring) |ur| ur.push(u);
    }

    pub fn applyInverseUndo(self: *StromEngine, u: *const UndoEntry) void {
        if (u.op == .tombstone) return;
        const synthetic = Datom{
            .tx_ns = 0,
            .tx_seq = 0,
            .entity = u.entity,
            .val_raw = u.prev_val,
            .attr_id = u.attr_id,
            .val_len = 0,
            .val_kind = .snabb_imm,
            .op = if (u.prev_present != 0) .assert else .retract,
            .producer = 0,
            .flags = 0,
        };
        self.ingestDatom(&synthetic, null, false);
    }

    pub fn captureKeyframe(self: *const StromEngine, tx_idx: u32) KeyframeSnapshot {
        return .{
            .tx_idx = tx_idx,
            .win_ws = self.win_ws,
            .win_present = self.win_present,
            .win_focus = self.win_focus,
            .ws_layout = self.ws_layout,
            .ws_present = self.ws_present,
            .soc_temp = self.soc_temp,
            .psi_ms = self.psi_ms,
            .thermal_hot = self.thermal_hot,
            .ask_group_key = self.ask_group_key,
            .ask_present = self.ask_present,
            .jj_active = self.jj_active,
            .action_change = self.action_change,
            .action_present = self.action_present,
            .worker_action = self.worker_action,
            .worker_present = self.worker_present,
            .worker_pcore = self.worker_pcore,
            .tombstone_win_mask = self.tombstone_win_mask,
            .tombstone_ask_mask = self.tombstone_ask_mask,
            .tombstone_worker_mask = self.tombstone_worker_mask,
        };
    }

    pub fn restoreKeyframe(
        self: *StromEngine,
        kf: *const KeyframeSnapshot,
        tomb_win: u64,
        tomb_ask: u64,
        tomb_wrk: u16,
    ) void {
        self.win_ws = kf.win_ws;
        self.win_present = kf.win_present;
        self.win_focus = kf.win_focus;
        self.ws_layout = kf.ws_layout;
        self.ws_present = kf.ws_present;
        self.soc_temp = kf.soc_temp;
        self.psi_ms = kf.psi_ms;
        self.thermal_hot = kf.thermal_hot;
        self.ask_group_key = kf.ask_group_key;
        self.ask_present = kf.ask_present;
        self.jj_active = kf.jj_active;
        self.action_change = kf.action_change;
        self.action_present = kf.action_present;
        self.worker_action = kf.worker_action;
        self.worker_present = kf.worker_present;
        self.worker_pcore = kf.worker_pcore;
        self.tombstone_win_mask = tomb_win;
        self.tombstone_ask_mask = tomb_ask;
        self.tombstone_worker_mask = tomb_wrk;
        for (0..self.win_cap) |w| {
            if ((tomb_win & (@as(u64, 1) << @intCast(w))) != 0) {
                self.win_present[w] = 0;
                self.win_focus[w] = 0;
            }
        }
        for (0..self.ask_cap) |a| {
            if ((tomb_ask & (@as(u64, 1) << @intCast(a))) != 0) {
                self.ask_present[a] = 0;
            }
        }
        for (0..self.worker_cap) |w| {
            if ((tomb_wrk & (@as(u16, 1) << @intCast(w))) != 0) {
                self.worker_present[w] = 0;
                self.worker_pcore[w] = 0;
            }
        }
        self.rebuildDerivedFromBase();
    }

    /// Full state hash covering BOTH base tables AND derived standing-view outputs!
    /// Used by the independent ground-truth log-replay oracle across all 100 random jumps.
    pub fn fullStateHash(self: *const StromEngine) u64 {
        var h: u64 = 0xcbf29ce484222325;
        // Base tables
        for (0..self.win_cap) |w| {
            h = fnvMix(h, self.win_present[w]);
            if (self.win_present[w] != 0) h = fnvMix(h, self.win_ws[w]);
            h = fnvMix(h, self.win_focus[w]);
        }
        for (0..self.ws_cap) |ws| {
            h = fnvMix(h, self.ws_present[ws]);
            if (self.ws_present[ws] != 0) h = fnvMix(h, self.ws_layout[ws]);
        }
        h = fnvMix(h, @bitCast(self.soc_temp));
        h = fnvMix(h, @bitCast(self.psi_ms));
        for (0..self.ask_cap) |a| {
            h = fnvMix(h, self.ask_present[a]);
            if (self.ask_present[a] != 0) h = fnvMix(h, self.ask_group_key[a]);
        }
        for (0..MAX_CHANGES) |c| h = fnvMix(h, self.jj_active[c]);
        for (0..MAX_ACTIONS) |a| {
            h = fnvMix(h, self.action_present[a]);
            if (self.action_present[a] != 0) h = fnvMix(h, self.action_change[a]);
        }
        for (0..self.worker_cap) |w| {
            h = fnvMix(h, self.worker_present[w]);
            if (self.worker_present[w] != 0) h = fnvMix(h, self.worker_action[w]);
            h = fnvMix(h, @bitCast(self.worker_pcore[w]));
        }
        // Derived outputs
        h = fnvMix(h, @bitCast(self.join_live_rows));
        h = fnvMix(h, @bitCast(self.join_focused_hot_rows));
        h = fnvMix(h, @bitCast(self.thermal_hot));
        for (self.join_by_layout) |v| h = fnvMix(h, @bitCast(v));
        for (self.join_hot_by_layout) |v| h = fnvMix(h, @bitCast(v));
        h = fnvMix(h, @bitCast(self.open_groups));
        h = fnvMix(h, @bitCast(self.cur_open_asks));
        h = fnvMix(h, @bitCast(self.hog_total_support));
        h = fnvMix(h, @bitCast(self.thermal_throttle_support));
        h = fnvMix(h, @bitCast(self.thermal_throttle_believed));
        return h;
    }

    pub fn verifyDifferentialOracle(self: *const StromEngine) bool {
        var oracle = self.*;
        oracle.rebuildDerivedFromBase();
        return self.fullStateHash() == oracle.fullStateHash();
    }

    /// Verifies sliding-window aggregates (`obs_window_temp_sum`, `obs_window_hot_count`)
    /// directly against the physical ring contents (fixes audit finding m3!).
    pub fn verifySlidingWindowOracle(self: *const StromEngine) bool {
        var ref_temp_sum: i64 = 0;
        var ref_hot_cnt: i64 = 0;
        const n: usize = @intCast(self.obs_ring_state.count);
        const cap: usize = @intCast(self.obs_ring_state.cap);
        const head: usize = @intCast(self.obs_ring_state.head);
        for (0..n) |i| {
            const slot = (head + i) % cap;
            ref_temp_sum += self.obs_ring_buf[slot].temp;
            ref_hot_cnt += self.obs_ring_buf[slot].was_hot;
        }
        return (ref_temp_sum == self.obs_window_temp_sum) and (ref_hot_cnt == self.obs_window_hot_count);
    }
};

/// Independent ground-truth log replay oracle (replays raw_datoms[0..target_tx] from scratch
/// onto a fresh engine with global tombstones enforced — fixes audit findings M6 & m8!).
fn replayLogOracle(
    raw_datoms: []const Datom,
    target_tx: usize,
    tomb_win: u64,
    tomb_ask: u64,
    tomb_wrk: u16,
) u64 {
    var ref = StromEngine.init();
    ref.tombstone_win_mask = tomb_win;
    ref.tombstone_ask_mask = tomb_ask;
    ref.tombstone_worker_mask = tomb_wrk;
    for (raw_datoms[0..target_tx]) |*d| {
        ref.applyBaseOnly(d);
    }
    ref.rebuildDerivedFromBase();
    return ref.fullStateHash();
}

// ============================================================================
// 7. Synthetic Multi-View Workload Generator (200,000 Datoms)
// ============================================================================

fn generateWorkload(datoms: []Datom, win_cap: usize, ws_cap: usize, ask_cap: usize, worker_cap: usize) void {
    var rng = SplitMix64{ .state = 0x5752_4F4D_2026_0004 };
    var tx_ns: i64 = 1_760_000_000_000_000_000;
    var seq: u64 = 1;

    var idx: usize = 0;
    for (0..ws_cap) |ws| {
        datoms[idx] = .{
            .tx_ns = tx_ns,
            .tx_seq = seq,
            .entity = ws,
            .val_raw = ws % MAX_LAYOUTS,
            .attr_id = ATTR_SYN_WS_LAYOUT,
            .val_len = 0,
            .val_kind = .snabb_imm,
            .op = .keyframe, // value-carrying keyframe!
            .producer = @intFromEnum(Producer.segel),
            .flags = 0,
        };
        idx += 1;
        seq += 1;
        tx_ns += 1000;
    }

    // Seed skewed/clustered group keys across `ask_cap` asks (e.g., 80% in top 6 incident
    // signatures, 20% in long-tail signatures [7..24]) — NO artificial mod-6 ceiling!
    for (0..ask_cap) |ask| {
        const gkey: u32 = if (rng.range(100) < 80)
            @intCast(0x1000 + rng.range(6))
        else
            @intCast(0x2000 + rng.range(18));
        datoms[idx] = .{
            .tx_ns = tx_ns,
            .tx_seq = seq,
            .entity = ask,
            .val_raw = gkey,
            .attr_id = ATTR_VARV_ASK_GROUP,
            .val_len = 0,
            .val_kind = .snabb_imm,
            .op = .assert,
            .producer = @intFromEnum(Producer.varv),
            .flags = 0,
        };
        idx += 1;
        seq += 1;
        tx_ns += 1000;
    }

    while (idx < datoms.len) : ({
        idx += 1;
        seq += 1;
        tx_ns += 50_000;
    }) {
        // Periodic value-carrying keyframe at epoch boundaries (asserts workspace layout + marks epoch)
        if (idx % (BATCHES_PER_EPOCH * BATCH_SIZE) == 0) {
            const ws = (idx / (BATCHES_PER_EPOCH * BATCH_SIZE)) % ws_cap;
            datoms[idx] = .{
                .tx_ns = tx_ns,
                .tx_seq = seq,
                .entity = ws,
                .val_raw = rng.range(MAX_LAYOUTS),
                .attr_id = ATTR_SYN_WS_LAYOUT,
                .val_len = 0,
                .val_kind = .snabb_imm,
                .op = .keyframe,
                .producer = @intFromEnum(Producer.segel),
                .flags = 0,
            };
            continue;
        }

        const r = rng.range(100);
        if (r < 25) {
            const temp = 480 + rng.range(420); // 48.0 C .. 90.0 C
            datoms[idx] = .{
                .tx_ns = tx_ns,
                .tx_seq = seq,
                .entity = 1,
                .val_raw = temp,
                .attr_id = ATTR_OBS_TEMP_MAX_C,
                .val_len = 0,
                .val_kind = .snabb_imm,
                .op = .assert,
                .producer = @intFromEnum(Producer.obs),
                .flags = 0,
            };
        } else if (r < 35) {
            datoms[idx] = .{
                .tx_ns = tx_ns,
                .tx_seq = seq,
                .entity = 1,
                .val_raw = rng.range(25),
                .attr_id = ATTR_OBS_PSI_SOME_MS,
                .val_len = 0,
                .val_kind = .snabb_imm,
                .op = .assert,
                .producer = @intFromEnum(Producer.obs),
                .flags = 0,
            };
        } else if (r < 48) {
            const is_ret = rng.range(10) == 0;
            datoms[idx] = .{
                .tx_ns = tx_ns,
                .tx_seq = seq,
                .entity = rng.range(win_cap),
                .val_raw = rng.range(ws_cap),
                .attr_id = ATTR_SYN_WIN_WS,
                .val_len = 0,
                .val_kind = .snabb_imm,
                .op = if (is_ret) .retract else .assert,
                .producer = @intFromEnum(Producer.segel),
                .flags = 0,
            };
        } else if (r < 56) {
            datoms[idx] = .{
                .tx_ns = tx_ns,
                .tx_seq = seq,
                .entity = rng.range(win_cap),
                .val_raw = rng.range(2),
                .attr_id = ATTR_SEGEL_FOCUS,
                .val_len = 0,
                .val_kind = .snabb_imm,
                .op = .assert,
                .producer = @intFromEnum(Producer.segel),
                .flags = 0,
            };
        } else if (r < 60) {
            datoms[idx] = .{
                .tx_ns = tx_ns,
                .tx_seq = seq,
                .entity = rng.range(ws_cap),
                .val_raw = rng.range(MAX_LAYOUTS),
                .attr_id = ATTR_SYN_WS_LAYOUT,
                .val_len = 0,
                .val_kind = .snabb_imm,
                .op = .assert,
                .producer = @intFromEnum(Producer.segel),
                .flags = 0,
            };
        } else if (r < 80) {
            const is_ret = rng.range(3) == 0;
            const gkey: u32 = if (rng.range(100) < 80)
                @intCast(0x1000 + rng.range(6))
            else
                @intCast(0x2000 + rng.range(18));
            datoms[idx] = .{
                .tx_ns = tx_ns,
                .tx_seq = seq,
                .entity = rng.range(ask_cap),
                .val_raw = gkey,
                .attr_id = ATTR_VARV_ASK_GROUP,
                .val_len = 0,
                .val_kind = .snabb_imm,
                .op = if (is_ret) .retract else .assert,
                .producer = @intFromEnum(Producer.varv),
                .flags = 0,
            };
        } else if (r < 85) {
            const is_ret = rng.range(4) == 0;
            datoms[idx] = .{
                .tx_ns = tx_ns,
                .tx_seq = seq,
                .entity = rng.range(MAX_CHANGES),
                .val_raw = 1,
                .attr_id = ATTR_SYN_JJ_CHANGE,
                .val_len = 0,
                .val_kind = .snabb_imm,
                .op = if (is_ret) .retract else .assert,
                .producer = @intFromEnum(Producer.varv),
                .flags = 0,
            };
        } else if (r < 90) {
            const is_ret = rng.range(4) == 0;
            datoms[idx] = .{
                .tx_ns = tx_ns,
                .tx_seq = seq,
                .entity = rng.range(MAX_ACTIONS),
                .val_raw = rng.range(MAX_CHANGES),
                .attr_id = ATTR_SYN_BAZEL_ACTION,
                .val_len = 0,
                .val_kind = .entity_ref,
                .op = if (is_ret) .retract else .assert,
                .producer = @intFromEnum(Producer.varv),
                .flags = 0,
            };
        } else if (r < 95) {
            const is_ret = rng.range(4) == 0;
            datoms[idx] = .{
                .tx_ns = tx_ns,
                .tx_seq = seq,
                .entity = rng.range(worker_cap),
                .val_raw = rng.range(MAX_ACTIONS),
                .attr_id = ATTR_SYN_WORKER_ACT,
                .val_len = 0,
                .val_kind = .entity_ref,
                .op = if (is_ret) .retract else .assert,
                .producer = @intFromEnum(Producer.varv),
                .flags = 0,
            };
        } else {
            datoms[idx] = .{
                .tx_ns = tx_ns,
                .tx_seq = seq,
                .entity = rng.range(worker_cap),
                .val_raw = 10 + rng.range(250),
                .attr_id = ATTR_PROC_CPU_PCT,
                .val_len = 0,
                .val_kind = .snabb_imm,
                .op = .assert,
                .producer = @intFromEnum(Producer.obs),
                .flags = 0,
            };
        }
    }
}

// ============================================================================
// 8. Standalone Scenarios:
//    (a) 4-Level Causal Ref-Count Provenance + Auto-Retraction
//    (b) Schmitt-Trigger Hysteresis (72 C / 65 C, 15 s dwell — anti-flapping)
//    (c) Adversarial Uniform-Key View B Grouping (64 distinct keys -> 64 groups!)
// ============================================================================

fn runStandaloneScenarios() bool {
    // (a) Causal ref-count multi-cause provenance & auto-retraction
    {
        var eng = StromEngine.init();
        var tx: u64 = 1;
        const emit = struct {
            fn go(e: *StromEngine, t: *u64, ent: u64, attr: u32, val: u64, op: OpKind) void {
                const d = Datom{
                    .tx_ns = @intCast(t.* * 1_000_000_000),
                    .tx_seq = t.*,
                    .entity = ent,
                    .val_raw = val,
                    .attr_id = attr,
                    .val_len = 0,
                    .val_kind = .snabb_imm,
                    .op = op,
                    .producer = @intFromEnum(Producer.varv),
                    .flags = 0,
                };
                t.* += 1;
                e.ingestDatom(&d, null, false);
            }
        }.go;

        emit(&eng, &tx, 7, ATTR_SYN_JJ_CHANGE, 1, .assert);
        emit(&eng, &tx, 3, ATTR_SYN_BAZEL_ACTION, 7, .assert);
        emit(&eng, &tx, 2, ATTR_SYN_WORKER_ACT, 3, .assert);
        emit(&eng, &tx, 2, ATTR_PROC_CPU_PCT, 185, .assert);

        emit(&eng, &tx, 9, ATTR_SYN_JJ_CHANGE, 1, .assert);
        emit(&eng, &tx, 5, ATTR_SYN_BAZEL_ACTION, 9, .assert);
        emit(&eng, &tx, 4, ATTR_SYN_WORKER_ACT, 5, .assert);
        emit(&eng, &tx, 4, ATTR_PROC_CPU_PCT, 140, .assert);

        // Below 72.0 C (68.0 C) -> NOT believed
        emit(&eng, &tx, 1, ATTR_OBS_TEMP_MAX_C, 680, .assert);
        if (eng.thermal_throttle_believed != 0) return false;

        // Crosses 72.0 C (74.5 C) -> believed with 2 hogs
        emit(&eng, &tx, 1, ATTR_OBS_TEMP_MAX_C, 745, .assert);
        const t1 = eng.traceThermalProvenance();
        if (!t1.active or t1.active_hog_count != 2 or t1.worker_id != 2 or t1.action_id != 3 or t1.change_id != 7) return false;

        // Retract chain #1 -> persists with chain #2
        emit(&eng, &tx, 7, ATTR_SYN_JJ_CHANGE, 0, .retract);
        const t2 = eng.traceThermalProvenance();
        if (!t2.active or t2.active_hog_count != 1 or t2.worker_id != 4 or t2.action_id != 5 or t2.change_id != 9) return false;

        // Retract chain #2 -> automatically retracts
        emit(&eng, &tx, 9, ATTR_SYN_JJ_CHANGE, 0, .retract);
        const t3 = eng.traceThermalProvenance();
        if (t3.active or eng.thermal_throttle_believed != 0 or eng.thermal_throttle_support != 0) return false;
        if (!eng.verifyDifferentialOracle()) return false;
    }

    // (b) Schmitt-trigger thermal hysteresis (72 C trigger / 65 C clear, 15 s dwell)
    //     Feeds noisy temp oscillating 66..74 C every second for 30 s, then cools to 62 C for 20 s.
    {
        var eng = StromEngine.init();
        var t_sec: i64 = 1;
        // Oscillate 73 C <-> 67 C (inside hysteresis band) for 20 s: MUST trigger ONCE and NEVER flap!
        while (t_sec <= 20) : (t_sec += 1) {
            const temp: u64 = if (@mod(t_sec, 2) == 1) 730 else 670;
            const d = Datom{
                .tx_ns = t_sec * 1_000_000_000,
                .tx_seq = @intCast(t_sec),
                .entity = 1,
                .val_raw = temp,
                .attr_id = ATTR_OBS_TEMP_MAX_C,
                .val_len = 0,
                .val_kind = .snabb_imm,
                .op = .assert,
                .producer = @intFromEnum(Producer.obs),
                .flags = 0,
            };
            eng.ingestDatom(&d, null, false);
        }
        if (!eng.hyst_hot or eng.hyst_triggers != 1 or eng.hyst_clears != 0) return false;
        // Cool to 62.0 C for 14 s: MUST still hold hot (dwell < 15 s)!
        while (t_sec <= 35) : (t_sec += 1) {
            const d = Datom{
                .tx_ns = t_sec * 1_000_000_000,
                .tx_seq = @intCast(t_sec),
                .entity = 1,
                .val_raw = 620,
                .attr_id = ATTR_OBS_TEMP_MAX_C,
                .val_len = 0,
                .val_kind = .snabb_imm,
                .op = .assert,
                .producer = @intFromEnum(Producer.obs),
                .flags = 0,
            };
            eng.ingestDatom(&d, null, false);
        }
        if (!eng.hyst_hot or eng.hyst_clears != 0) return false;
        // 15th cool second -> MUST clear cleanly!
        const d_clr = Datom{
            .tx_ns = t_sec * 1_000_000_000,
            .tx_seq = @intCast(t_sec),
            .entity = 1,
            .val_raw = 620,
            .attr_id = ATTR_OBS_TEMP_MAX_C,
            .val_len = 0,
            .val_kind = .snabb_imm,
            .op = .assert,
            .producer = @intFromEnum(Producer.obs),
            .flags = 0,
        };
        eng.ingestDatom(&d_clr, null, false);
        if (eng.hyst_hot or eng.hyst_triggers != 1 or eng.hyst_clears != 1) return false;
    }

    // (c) Adversarial uniform-key check on View B: 64 asks with 64 distinct keys -> 64 groups!
    //     Proves View B is an honest key-grouping aggregation (not hard-coded mod-6!).
    {
        var eng = StromEngine.init();
        for (0..MAX_ASKS) |a| {
            const d = Datom{
                .tx_ns = @intCast((a + 1) * 1000),
                .tx_seq = a + 1,
                .entity = a,
                .val_raw = 0x9000 + a, // 64 distinct keys
                .attr_id = ATTR_VARV_ASK_GROUP,
                .val_len = 0,
                .val_kind = .snabb_imm,
                .op = .assert,
                .producer = @intFromEnum(Producer.varv),
                .flags = 0,
            };
            eng.ingestDatom(&d, null, false);
        }
        if (eng.cur_open_asks != 64 or eng.open_groups != 64) return false;
        if (!eng.verifyDifferentialOracle()) return false;
    }

    return true;
}

// ============================================================================
// 9. Experiment 1A: Full Recompute vs Incremental at Desktop Cardinalities
// ============================================================================

const RecomputeCmpResult = struct {
    inc_dps: f64,
    inc_p50_us: f64,
    inc_p95_us: f64,
    inc_p99_us: f64,
    rec_dps: f64,
    rec_p50_us: f64,
    rec_p95_us: f64,
    rec_p99_us: f64,
    speedup_x: f64,
    hash_match: bool,
};

fn runDesktopRecomputeCompare(
    alloc: Allocator,
    win_cap: usize,
    ws_cap: usize,
    ask_cap: usize,
    worker_cap: usize,
) !RecomputeCmpResult {
    const datoms = try alloc.alignedAlloc(Datom, .fromByteUnits(PAGE_SIZE), TOTAL_DATOMS);
    defer alloc.free(datoms);
    generateWorkload(datoms, win_cap, ws_cap, ask_cap, worker_cap);

    const inc_lat = try alloc.alloc(u64, NUM_BATCHES);
    defer alloc.free(inc_lat);
    const rec_lat = try alloc.alloc(u64, NUM_BATCHES);
    defer alloc.free(rec_lat);

    var eng_inc = StromEngine.initScaled(win_cap, ws_cap, ask_cap, worker_cap);
    const t_i0 = nowNs();
    for (0..NUM_BATCHES) |b| {
        const base = b * BATCH_SIZE;
        const tb0 = nowNs();
        for (0..BATCH_SIZE) |j| {
            eng_inc.ingestDatom(&datoms[base + j], null, false);
        }
        inc_lat[b] = nowNs() - tb0;
    }
    const inc_ns = nowNs() - t_i0;

    var eng_rec = StromEngine.initScaled(win_cap, ws_cap, ask_cap, worker_cap);
    const t_r0 = nowNs();
    for (0..NUM_BATCHES) |b| {
        const base = b * BATCH_SIZE;
        const tb0 = nowNs();
        for (0..BATCH_SIZE) |j| {
            eng_rec.applyBaseOnly(&datoms[base + j]);
        }
        eng_rec.rebuildDerivedFromBase();
        rec_lat[b] = nowNs() - tb0;
    }
    const rec_ns = nowNs() - t_r0;

    const hash_match = (eng_inc.fullStateHash() == eng_rec.fullStateHash());
    std.mem.sort(u64, inc_lat, {}, std.sort.asc(u64));
    std.mem.sort(u64, rec_lat, {}, std.sort.asc(u64));

    const inc_dps = (@as(f64, @floatFromInt(TOTAL_DATOMS)) * 1_000_000_000.0) / @as(f64, @floatFromInt(@max(inc_ns, 1)));
    const rec_dps = (@as(f64, @floatFromInt(TOTAL_DATOMS)) * 1_000_000_000.0) / @as(f64, @floatFromInt(@max(rec_ns, 1)));

    return .{
        .inc_dps = inc_dps,
        .inc_p50_us = @as(f64, @floatFromInt(percentile(inc_lat, 50, 100))) / 1000.0,
        .inc_p95_us = @as(f64, @floatFromInt(percentile(inc_lat, 95, 100))) / 1000.0,
        .inc_p99_us = @as(f64, @floatFromInt(percentile(inc_lat, 99, 100))) / 1000.0,
        .rec_dps = rec_dps,
        .rec_p50_us = @as(f64, @floatFromInt(percentile(rec_lat, 50, 100))) / 1000.0,
        .rec_p95_us = @as(f64, @floatFromInt(percentile(rec_lat, 95, 100))) / 1000.0,
        .rec_p99_us = @as(f64, @floatFromInt(percentile(rec_lat, 99, 100))) / 1000.0,
        .speedup_x = inc_dps / @max(rec_dps, 1.0),
        .hash_match = hash_match,
    };
}

// ============================================================================
// 10. Benchmark B: Scale-Out Real 64-bit Wyhash Dynamic Two-Sided Join
//     (Real 48-byte Datoms, backward-shift deletion, non-zero da & db in
//      dbsp_bilinear_delta, AND direct Full-Recompute-Per-Batch comparison!)
// ============================================================================

const HashZEntry = struct {
    key: u64 = 0, // 0 = empty; real 64-bit Wyhash entity ID (non-zero per format.zig:684)
    grp: u32 = 0,
    weight: i32 = 0,
};

const ScaleOutResult = struct {
    entities: usize,
    groups: usize,
    inc_dps: f64,
    inc_p50_us: f64,
    inc_p95_us: f64,
    inc_p99_us: f64,
    inc_max_us: f64,
    rec_dps: f64,
    rec_p50_us: f64,
    rec_p95_us: f64,
    speedup_x: f64,
    live_entities: i64,
    live_join_rows: i64,
    active_groups: i64,
    nonzero_both_sides_batches: u64,
    table_bytes: usize,
    oracle_ok: bool,
};

inline fn hash64Mask(x: u64, mask: usize) usize {
    var k = x;
    k ^= k >> 33;
    k *%= 0xff51afd7ed558ccd;
    k ^= k >> 33;
    k *%= 0xc4ceb9fe1a85ec53;
    k ^= k >> 33;
    return @intCast(k & mask);
}

fn deleteHashEntry(tbl: []HashZEntry, mask: usize, start_idx: usize) void {
    var hole = start_idx;
    var cur = (hole + 1) & mask;
    while (tbl[cur].key != 0) : (cur = (cur + 1) & mask) {
        const home = hash64Mask(tbl[cur].key, mask);
        const dist_cur = (cur -% home) & mask;
        const dist_hole = (cur -% hole) & mask;
        if (dist_cur >= dist_hole) {
            tbl[hole] = tbl[cur];
            hole = cur;
        }
    }
    tbl[hole] = .{};
}

fn runScaleOutWyhashJoinBench(
    alloc: Allocator,
    n_entities: usize,
    hash_cap: usize,
    n_groups: usize,
    rec_batches: usize,
) !ScaleOutResult {
    const hash_mask = hash_cap - 1;

    // Pre-generate real 64-bit Wyhash entity IDs (`virke.facts` format.zig:679-686)
    const entity_ids = try alloc.alloc(u64, n_entities);
    defer alloc.free(entity_ids);
    for (0..n_entities) |i| {
        entity_ids[i] = entityIdInt("proc/entity", @intCast(i + 1));
    }

    // Generate 200,000 real 48-byte Datoms mixing:
    //   90% left-side entity upserts/retracts (:proc/pss-kb -> group bucket)
    //   10% right-side dynamic group-active toggles (:sched/regime -> active {0,1})
    // So BOTH sides mutate dynamically in the SAME 20-Datom batch!
    const datoms = try alloc.alignedAlloc(Datom, .fromByteUnits(PAGE_SIZE), TOTAL_DATOMS);
    defer alloc.free(datoms);
    var rng = SplitMix64{ .state = 0x5CA1_E007_2026_0004 ^ @as(u64, n_entities) };
    for (0..TOTAL_DATOMS) |i| {
        if (rng.range(10) == 0) {
            // Right-side dynamic relation mutation (:sched/regime toggle for group g)
            const g = rng.range(n_groups);
            datoms[i] = .{
                .tx_ns = @intCast(1_760_000_000_000_000_000 + i * 50_000),
                .tx_seq = i + 1,
                .entity = entityIdInt("sched/group", @intCast(g)),
                .val_raw = (g << 1) | rng.range(2),
                .attr_id = ATTR_SCHED_REGIME,
                .val_len = 0,
                .val_kind = .snabb_imm,
                .op = .assert,
                .producer = @intFromEnum(Producer.obs),
                .flags = 0,
            };
        } else {
            const ei = rng.range(n_entities);
            const is_ret = rng.range(5) == 0;
            datoms[i] = .{
                .tx_ns = @intCast(1_760_000_000_000_000_000 + i * 50_000),
                .tx_seq = i + 1,
                .entity = entity_ids[ei],
                .val_raw = rng.range(n_groups),
                .attr_id = ATTR_PROC_PSS_KB,
                .val_len = 0,
                .val_kind = .snabb_imm,
                .op = if (is_ret) .retract else .assert,
                .producer = @intFromEnum(Producer.obs),
                .flags = 0,
            };
        }
    }

    const left_tbl = try alloc.alloc(HashZEntry, hash_cap);
    defer alloc.free(left_tbl);
    @memset(left_tbl, .{});

    const right_active = try alloc.alloc(i64, n_groups);
    defer alloc.free(right_active);
    const group_counts = try alloc.alloc(i64, n_groups);
    defer alloc.free(group_counts);
    const delta_a = try alloc.alloc(i64, n_groups);
    defer alloc.free(delta_a);
    const delta_b = try alloc.alloc(i64, n_groups);
    defer alloc.free(delta_b);
    const touched_groups = try alloc.alloc(u32, BATCH_SIZE * 2);
    defer alloc.free(touched_groups);
    const touched_mark = try alloc.alloc(u32, n_groups);
    defer alloc.free(touched_mark);
    @memset(group_counts, 0);
    @memset(delta_a, 0);
    @memset(delta_b, 0);
    @memset(touched_mark, 0);
    for (0..n_groups) |g| right_active[g] = if ((g & 3) != 3) 1 else 0;

    const batch_ns = try alloc.alloc(u64, NUM_BATCHES);
    defer alloc.free(batch_ns);

    var live_entities: i64 = 0;
    var live_join_rows: i64 = 0;
    var active_groups: i64 = 0;
    var nonzero_both_sides_batches: u64 = 0;

    // 1. Incremental Two-Sided Dynamic Bilinear DBSP Join (per 20-Datom batch)
    const t0 = nowNs();
    for (0..NUM_BATCHES) |b| {
        const mark: u32 = @intCast(b + 1);
        var n_touched: usize = 0;
        const base = b * BATCH_SIZE;
        const tb0 = nowNs();

        // Accumulate batch deltas for BOTH left (delta_a[g]) and right (delta_b[g]) sides!
        for (0..BATCH_SIZE) |j| {
            const d = &datoms[base + j];
            if (d.attr_id == ATTR_SCHED_REGIME) {
                const g: u32 = @intCast(d.val_raw >> 1);
                const new_b: i64 = @intCast(d.val_raw & 1);
                const cur_b = right_active[g] + delta_b[g];
                const db = dbsp.dbsp_diff_step(cur_b, new_b);
                if (db != 0) {
                    delta_b[g] = dbsp.zset_add(delta_b[g], db);
                    if (touched_mark[g] != mark) {
                        touched_mark[g] = mark;
                        touched_groups[n_touched] = g;
                        n_touched += 1;
                    }
                }
            } else {
                const new_g: u32 = @intCast(d.val_raw);
                const is_ret = (d.op == .retract);
                var idx = hash64Mask(d.entity, hash_mask);
                while (true) : (idx = (idx + 1) & hash_mask) {
                    const slot = &left_tbl[idx];
                    if (slot.key == 0) {
                        if (!is_ret) {
                            slot.key = d.entity;
                            slot.grp = new_g;
                            slot.weight = 1;
                            live_entities = dbsp.dbsp_integrate_step(live_entities, 1);
                            delta_a[new_g] = dbsp.zset_add(delta_a[new_g], 1);
                            if (touched_mark[new_g] != mark) {
                                touched_mark[new_g] = mark;
                                touched_groups[n_touched] = new_g;
                                n_touched += 1;
                            }
                        }
                        break;
                    } else if (slot.key == d.entity) {
                        const old_g = slot.grp;
                        if (is_ret) {
                            // Real backward-shift deletion frees the slot!
                            deleteHashEntry(left_tbl, hash_mask, idx);
                            live_entities = dbsp.dbsp_integrate_step(live_entities, -1);
                            delta_a[old_g] = dbsp.zset_add(delta_a[old_g], -1);
                            if (touched_mark[old_g] != mark) {
                                touched_mark[old_g] = mark;
                                touched_groups[n_touched] = old_g;
                                n_touched += 1;
                            }
                        } else if (old_g != new_g) {
                            slot.grp = new_g;
                            delta_a[old_g] = dbsp.zset_add(delta_a[old_g], -1);
                            if (touched_mark[old_g] != mark) {
                                touched_mark[old_g] = mark;
                                touched_groups[n_touched] = old_g;
                                n_touched += 1;
                            }
                            delta_a[new_g] = dbsp.zset_add(delta_a[new_g], 1);
                            if (touched_mark[new_g] != mark) {
                                touched_mark[new_g] = mark;
                                touched_groups[n_touched] = new_g;
                                n_touched += 1;
                            }
                        }
                        break;
                    }
                }
            }
        }

        // Apply exact DBSP bilinear join delta on touched groups:
        //   Delta(A join B)[g] = da*b + (a + da)*db  (uses Z3-verified dbsp_bilinear_delta
        //   with genuinely non-zero da AND non-zero db whenever both sides change!)
        for (touched_groups[0..n_touched]) |g| {
            const a_prev = group_counts[g];
            const da = delta_a[g];
            const b_prev = right_active[g];
            const db = delta_b[g];
            delta_a[g] = 0;
            delta_b[g] = 0;

            if (da != 0 and db != 0) nonzero_both_sides_batches += 1;

            // Use Z3-verified i16 bilinear delta when within [-90, 90] (true for 4k/16k avg group size ~16),
            // else exact i64 2-term formula.
            const jd: i64 = if (a_prev >= -90 and a_prev <= 90 and da >= -90 and da <= 90 and
                b_prev >= -90 and b_prev <= 90 and db >= -90 and db <= 90)
                @intCast(dbsp.dbsp_bilinear_delta(@intCast(a_prev), @intCast(da), @intCast(b_prev), @intCast(db)))
            else
                da * b_prev + (a_prev + da) * db;

            live_join_rows = dbsp.dbsp_integrate_step(live_join_rows, jd);
            if (da != 0) {
                const dd = dbsp.distinct_delta(a_prev, da);
                group_counts[g] = dbsp.dbsp_integrate_step(a_prev, da);
                active_groups = dbsp.dbsp_integrate_step(active_groups, dd);
            }
            if (db != 0) {
                right_active[g] = dbsp.dbsp_integrate_step(b_prev, db);
            }
        }
        batch_ns[b] = nowNs() - tb0;
    }
    const inc_elapsed_ns = nowNs() - t0;

    // Differential oracle over full hash table
    var ref_entities: i64 = 0;
    var ref_join: i64 = 0;
    const ref_grp = try alloc.alloc(i64, n_groups);
    defer alloc.free(ref_grp);
    @memset(ref_grp, 0);
    for (left_tbl) |slot| {
        if (slot.key != 0 and slot.weight > 0) {
            ref_entities += 1;
            ref_grp[slot.grp] += 1;
            if (right_active[slot.grp] > 0) ref_join += 1;
        }
    }
    var ref_active_groups: i64 = 0;
    for (ref_grp) |c| {
        if (c > 0) ref_active_groups += 1;
    }
    const oracle_ok = (ref_entities == live_entities) and (ref_join == live_join_rows) and (ref_active_groups == active_groups);

    // 2. Full-Recompute-Per-Batch Baseline on the EXACT same Wyhash stream (`rec_batches` batches)
    @memset(left_tbl, .{});
    for (0..n_groups) |g| right_active[g] = if ((g & 3) != 3) 1 else 0;
    const rec_lat = try alloc.alloc(u64, rec_batches);
    defer alloc.free(rec_lat);
    var rec_sink: i64 = 0;

    const tr0 = nowNs();
    for (0..rec_batches) |b| {
        const base = b * BATCH_SIZE;
        const tb0 = nowNs();
        // Apply base updates only
        for (0..BATCH_SIZE) |j| {
            const d = &datoms[base + j];
            if (d.attr_id == ATTR_SCHED_REGIME) {
                const g: u32 = @intCast(d.val_raw >> 1);
                right_active[g] = @intCast(d.val_raw & 1);
            } else {
                const new_g: u32 = @intCast(d.val_raw);
                const is_ret = (d.op == .retract);
                var idx = hash64Mask(d.entity, hash_mask);
                while (true) : (idx = (idx + 1) & hash_mask) {
                    const slot = &left_tbl[idx];
                    if (slot.key == 0) {
                        if (!is_ret) {
                            slot.key = d.entity;
                            slot.grp = new_g;
                            slot.weight = 1;
                        }
                        break;
                    } else if (slot.key == d.entity) {
                        if (is_ret) {
                            deleteHashEntry(left_tbl, hash_mask, idx);
                        } else {
                            slot.grp = new_g;
                        }
                        break;
                    }
                }
            }
        }
        // Full recompute of join + active groups by scanning the hash table
        @memset(ref_grp, 0);
        var j_cnt: i64 = 0;
        for (left_tbl) |slot| {
            if (slot.key != 0) {
                ref_grp[slot.grp] += 1;
                if (right_active[slot.grp] > 0) j_cnt += 1;
            }
        }
        var ag_cnt: i64 = 0;
        for (ref_grp) |c| {
            if (c > 0) ag_cnt += 1;
        }
        rec_sink +%= j_cnt +% ag_cnt;
        rec_lat[b] = nowNs() - tb0;
    }
    const rec_elapsed_ns = nowNs() - tr0;
    std.mem.doNotOptimizeAway(rec_sink);

    std.mem.sort(u64, batch_ns, {}, std.sort.asc(u64));
    std.mem.sort(u64, rec_lat, {}, std.sort.asc(u64));

    const inc_dps = (@as(f64, @floatFromInt(TOTAL_DATOMS)) * 1_000_000_000.0) / @as(f64, @floatFromInt(@max(inc_elapsed_ns, 1)));
    const rec_dps = (@as(f64, @floatFromInt(rec_batches * BATCH_SIZE)) * 1_000_000_000.0) / @as(f64, @floatFromInt(@max(rec_elapsed_ns, 1)));

    return .{
        .entities = n_entities,
        .groups = n_groups,
        .inc_dps = inc_dps,
        .inc_p50_us = @as(f64, @floatFromInt(percentile(batch_ns, 50, 100))) / 1000.0,
        .inc_p95_us = @as(f64, @floatFromInt(percentile(batch_ns, 95, 100))) / 1000.0,
        .inc_p99_us = @as(f64, @floatFromInt(percentile(batch_ns, 99, 100))) / 1000.0,
        .inc_max_us = @as(f64, @floatFromInt(batch_ns[batch_ns.len - 1])) / 1000.0,
        .rec_dps = rec_dps,
        .rec_p50_us = @as(f64, @floatFromInt(percentile(rec_lat, 50, 100))) / 1000.0,
        .rec_p95_us = @as(f64, @floatFromInt(percentile(rec_lat, 95, 100))) / 1000.0,
        .speedup_x = inc_dps / @max(rec_dps, 1.0),
        .live_entities = live_entities,
        .live_join_rows = live_join_rows,
        .active_groups = active_groups,
        .nonzero_both_sides_batches = nonzero_both_sides_batches,
        .table_bytes = hash_cap * @sizeOf(HashZEntry) + n_groups * @sizeOf(i64) * 4,
        .oracle_ok = oracle_ok,
    };
}

// ============================================================================
// 11. Benchmark C: Real Cold-mmap v2 SoA Columnar File Scan + True Backfill
//     Writes a real 16 KB page-aligned v2 SoA segment file to /tmp, calls
//     fdatasync + fadvise64(POSIX_FADV_DONTNEED) to evict OS page cache, mmaps
//     it cold, and measures:
//       (1) Cold mmap 16-lane SIMD filter-only scan (real page faults)
//       (2) Warm mmap 16-lane SIMD filter-only scan (page-cache resident)
//       (3) True End-to-End Backfill (cold mmap scan + per-segment attr remap
//           + full view ingestion into StromEngine!)
// ============================================================================

const V2Header = extern struct {
    magic: [8]u8,
    version: u32,
    datom_count: u32,
    col_offs: [8]u64, // page-aligned byte offsets for all 8 SoA columns
    dict_remap: [64]u32, // per-segment attr_id -> global attr_id remap table
};

const ColdMmapResult = struct {
    n_datoms: usize,
    file_bytes: usize,
    fadvise_ok: bool,
    cold_filter_us: f64,
    cold_filter_dps: f64,
    warm_filter_us: f64,
    warm_filter_dps: f64,
    matched: u64,
    cold_backfill_us: f64,
    cold_backfill_dps: f64,
    warm_backfill_us: f64,
    warm_backfill_dps: f64,
};

inline fn alignPage(x: usize) usize {
    return (x + PAGE_SIZE - 1) & ~(PAGE_SIZE - 1);
}

fn runColdMmapV2SoaBench(alloc: Allocator, datoms: []const Datom, n: usize) !ColdMmapResult {
    const slice = datoms[0..n];
    // Compute 16 KB page-aligned layout matching projects/virke/src/facts/format.zig:262-315
    const off_tx_ns: usize = PAGE_SIZE;
    const off_attr: usize = alignPage(off_tx_ns + n * @sizeOf(i64));
    const off_kop: usize = alignPage(off_attr + n * @sizeOf(u32));
    const off_ent: usize = alignPage(off_kop + n * @sizeOf(u32));
    const off_val: usize = alignPage(off_ent + n * @sizeOf(u64));
    const off_seq: usize = alignPage(off_val + n * @sizeOf(u64));
    const off_vlen: usize = alignPage(off_seq + n * @sizeOf(u64));
    const off_flags: usize = alignPage(off_vlen + n * @sizeOf(u32));
    const total_bytes: usize = alignPage(off_flags + n * @sizeOf(u32));

    const staging = try alloc.alignedAlloc(u8, .fromByteUnits(PAGE_SIZE), total_bytes);
    defer alloc.free(staging);
    @memset(staging, 0);

    var hdr = V2Header{
        .magic = SEG_MAGIC,
        .version = FORMAT_VERSION_V2,
        .datom_count = @intCast(n),
        .col_offs = .{ off_tx_ns, off_attr, off_kop, off_ent, off_val, off_seq, off_vlen, off_flags },
        .dict_remap = @splat(0),
    };
    // Per-segment local attr IDs [1..32] remapped back to global IDs (modeling store.zig:321,640-667)
    for (0..64) |a| hdr.dict_remap[a] = @intCast(a);
    @memcpy(staging[0..@sizeOf(V2Header)], std.mem.asBytes(&hdr));

    const col_tx_ns: [*]i64 = @ptrCast(@alignCast(staging.ptr + off_tx_ns));
    const col_attr: [*]u32 = @ptrCast(@alignCast(staging.ptr + off_attr));
    const col_kop: [*]u32 = @ptrCast(@alignCast(staging.ptr + off_kop));
    const col_ent: [*]u64 = @ptrCast(@alignCast(staging.ptr + off_ent));
    const col_val: [*]u64 = @ptrCast(@alignCast(staging.ptr + off_val));
    const col_seq: [*]u64 = @ptrCast(@alignCast(staging.ptr + off_seq));
    const col_vlen: [*]u32 = @ptrCast(@alignCast(staging.ptr + off_vlen));
    const col_flags: [*]u32 = @ptrCast(@alignCast(staging.ptr + off_flags));

    for (slice, 0..) |d, i| {
        col_tx_ns[i] = d.tx_ns;
        col_attr[i] = d.attr_id;
        col_kop[i] = @as(u32, @intFromEnum(d.val_kind)) |
            (@as(u32, @intFromEnum(d.op)) << 8) |
            (@as(u32, d.producer) << 16);
        col_ent[i] = d.entity;
        col_val[i] = d.val_raw;
        col_seq[i] = d.tx_seq;
        col_vlen[i] = d.val_len;
        col_flags[i] = d.flags;
    }

    var path_buf: [128]u8 = undefined;
    const path_z = try std.fmt.bufPrintSentinel(&path_buf, "/tmp/strom_v2_cold_{d}_{d}.sealed", .{ linux.getpid(), n }, 0);
    defer _ = linux.unlink(path_z);

    // Write file, fdatasync, evict OS page cache via fadvise64(DONTNEED), and close write fd
    {
        const wfd_rc = linux.openat(
            linux.AT.FDCWD,
            path_z,
            .{ .ACCMODE = .RDWR, .CREAT = true, .TRUNC = true },
            0o600,
        );
        if (linux.errno(wfd_rc) != .SUCCESS) return error.OpenWriteFailed;
        const wfd: i32 = @intCast(wfd_rc);
        defer _ = linux.close(wfd);
        var off: usize = 0;
        while (off < total_bytes) {
            const rc = linux.write(wfd, staging.ptr + off, total_bytes - off);
            if (linux.errno(rc) != .SUCCESS) return error.WriteFailed;
            off += rc;
        }
        _ = linux.fdatasync(wfd);
    }

    // Helper: open, fadvise(DONTNEED) if cold, mmap, run fn, munmap, close
    const rfd_rc = linux.openat(linux.AT.FDCWD, path_z, .{ .ACCMODE = .RDONLY }, 0);
    if (linux.errno(rfd_rc) != .SUCCESS) return error.OpenReadFailed;
    const rfd: i32 = @intCast(rfd_rc);
    defer _ = linux.close(rfd);

    // 1. Cold filter-only scan (after fadvise64 DONTNEED evicts page cache!)
    const fadv_rc1 = linux.syscall4(.fadvise64, @intCast(rfd), 0, total_bytes, POSIX_FADV_DONTNEED);
    const fadvise_ok = (linux.errno(fadv_rc1) == .SUCCESS);

    const map_rc1 = linux.mmap(null, total_bytes, .{ .READ = true }, .{ .TYPE = .SHARED }, rfd, 0);
    if (linux.errno(map_rc1) != .SUCCESS) return error.MmapFailed;
    const base1: [*]const u8 = @ptrFromInt(map_rc1);
    defer _ = linux.munmap(@ptrCast(@constCast(base1)), total_bytes);

    const m_hdr1: *const V2Header = @ptrCast(@alignCast(base1));
    const m_attr1: [*]const u32 = @ptrCast(@alignCast(base1 + m_hdr1.col_offs[1]));
    const m_kop1: [*]const u32 = @ptrCast(@alignCast(base1 + m_hdr1.col_offs[2]));
    const m_val1: [*]const u64 = @ptrCast(@alignCast(base1 + m_hdr1.col_offs[4]));

    const Block = @Vector(16, u32);
    const op_mask: Block = @splat(0xff00);
    const tomb_bits: Block = @splat(@as(u32, @intFromEnum(OpKind.tombstone)) << 8);
    const target_attr: Block = @splat(ATTR_OBS_TEMP_MAX_C);

    var matched: u64 = 0;
    var temp_sum: u64 = 0;
    const tc0 = nowNs();
    var i: usize = 0;
    while (i + 16 <= n) : (i += 16) {
        const kops: Block = m_kop1[i..][0..16].*;
        const attrs: Block = m_attr1[i..][0..16].*;
        const live_m: u16 = ~@as(u16, @bitCast((kops & op_mask) == tomb_bits));
        const attr_m: u16 = @bitCast(attrs == target_attr);
        var m: u16 = live_m & attr_m;
        while (m != 0) {
            const lane = @ctz(m);
            temp_sum +%= m_val1[i + lane];
            matched += 1;
            m &= m - 1;
        }
    }
    const cold_filter_ns = nowNs() - tc0;
    std.mem.doNotOptimizeAway(temp_sum);

    // 2. Warm filter-only scan (pages now resident in page cache + mapped)
    var warm_sum: u64 = 0;
    const tw0 = nowNs();
    i = 0;
    while (i + 16 <= n) : (i += 16) {
        const kops: Block = m_kop1[i..][0..16].*;
        const attrs: Block = m_attr1[i..][0..16].*;
        const live_m: u16 = ~@as(u16, @bitCast((kops & op_mask) == tomb_bits));
        const attr_m: u16 = @bitCast(attrs == target_attr);
        var m: u16 = live_m & attr_m;
        while (m != 0) {
            const lane = @ctz(m);
            warm_sum +%= m_val1[i + lane];
            m &= m - 1;
        }
    }
    const warm_filter_ns = nowNs() - tw0;
    std.mem.doNotOptimizeAway(warm_sum);

    // 3. True End-to-End Backfill (evict page cache again, then scan ALL live datoms +
    //    per-segment attr remap + full view ingestion into a fresh StromEngine!)
    _ = linux.syscall4(.fadvise64, @intCast(rfd), 0, total_bytes, POSIX_FADV_DONTNEED);
    const map_rc2 = linux.mmap(null, total_bytes, .{ .READ = true }, .{ .TYPE = .SHARED }, rfd, 0);
    if (linux.errno(map_rc2) != .SUCCESS) return error.MmapFailed;
    const base2: [*]const u8 = @ptrFromInt(map_rc2);
    defer _ = linux.munmap(@ptrCast(@constCast(base2)), total_bytes);

    const m_hdr2: *const V2Header = @ptrCast(@alignCast(base2));
    const m_tx2: [*]const i64 = @ptrCast(@alignCast(base2 + m_hdr2.col_offs[0]));
    const m_attr2: [*]const u32 = @ptrCast(@alignCast(base2 + m_hdr2.col_offs[1]));
    const m_kop2: [*]const u32 = @ptrCast(@alignCast(base2 + m_hdr2.col_offs[2]));
    const m_ent2: [*]const u64 = @ptrCast(@alignCast(base2 + m_hdr2.col_offs[3]));
    const m_val2: [*]const u64 = @ptrCast(@alignCast(base2 + m_hdr2.col_offs[4]));

    var bf_eng_cold = StromEngine.init();
    const tbc0 = nowNs();
    i = 0;
    while (i + 16 <= n) : (i += 16) {
        const kops: Block = m_kop2[i..][0..16].*;
        var m: u16 = ~@as(u16, @bitCast((kops & op_mask) == tomb_bits));
        while (m != 0) {
            const lane = @ctz(m);
            const idx = i + lane;
            const kop_u = m_kop2[idx];
            const local_a = m_attr2[idx];
            const global_a = if (local_a < 64) m_hdr2.dict_remap[local_a] else local_a;
            const d = Datom{
                .tx_ns = m_tx2[idx],
                .tx_seq = idx + 1,
                .entity = m_ent2[idx],
                .val_raw = m_val2[idx],
                .attr_id = global_a,
                .val_len = 0,
                .val_kind = @enumFromInt(@as(u8, @truncate(kop_u))),
                .op = @enumFromInt(@as(u8, @truncate(kop_u >> 8))),
                .producer = @truncate(kop_u >> 16),
                .flags = 0,
            };
            bf_eng_cold.ingestDatom(&d, null, true);
            m &= m - 1;
        }
    }
    const cold_backfill_ns = nowNs() - tbc0;
    std.mem.doNotOptimizeAway(bf_eng_cold.join_live_rows);

    // 4. Warm End-to-End Backfill (page-cache resident)
    var bf_eng_warm = StromEngine.init();
    const tbw0 = nowNs();
    i = 0;
    while (i + 16 <= n) : (i += 16) {
        const kops: Block = m_kop2[i..][0..16].*;
        var m: u16 = ~@as(u16, @bitCast((kops & op_mask) == tomb_bits));
        while (m != 0) {
            const lane = @ctz(m);
            const idx = i + lane;
            const kop_u = m_kop2[idx];
            const local_a = m_attr2[idx];
            const global_a = if (local_a < 64) m_hdr2.dict_remap[local_a] else local_a;
            const d = Datom{
                .tx_ns = m_tx2[idx],
                .tx_seq = idx + 1,
                .entity = m_ent2[idx],
                .val_raw = m_val2[idx],
                .attr_id = global_a,
                .val_len = 0,
                .val_kind = @enumFromInt(@as(u8, @truncate(kop_u))),
                .op = @enumFromInt(@as(u8, @truncate(kop_u >> 8))),
                .producer = @truncate(kop_u >> 16),
                .flags = 0,
            };
            bf_eng_warm.ingestDatom(&d, null, true);
            m &= m - 1;
        }
    }
    const warm_backfill_ns = nowNs() - tbw0;
    std.mem.doNotOptimizeAway(bf_eng_warm.join_live_rows);

    const n_f = @as(f64, @floatFromInt(n));
    return .{
        .n_datoms = n,
        .file_bytes = total_bytes,
        .fadvise_ok = fadvise_ok,
        .cold_filter_us = @as(f64, @floatFromInt(cold_filter_ns)) / 1000.0,
        .cold_filter_dps = (n_f * 1_000_000_000.0) / @as(f64, @floatFromInt(@max(cold_filter_ns, 1))),
        .warm_filter_us = @as(f64, @floatFromInt(warm_filter_ns)) / 1000.0,
        .warm_filter_dps = (n_f * 1_000_000_000.0) / @as(f64, @floatFromInt(@max(warm_filter_ns, 1))),
        .matched = matched,
        .cold_backfill_us = @as(f64, @floatFromInt(cold_backfill_ns)) / 1000.0,
        .cold_backfill_dps = (n_f * 1_000_000_000.0) / @as(f64, @floatFromInt(@max(cold_backfill_ns, 1))),
        .warm_backfill_us = @as(f64, @floatFromInt(warm_backfill_ns)) / 1000.0,
        .warm_backfill_dps = (n_f * 1_000_000_000.0) / @as(f64, @floatFromInt(@max(warm_backfill_ns, 1))),
    };
}

// ============================================================================
// 12. Percentile Helpers & Main Driver
// ============================================================================

/// Nearest-rank percentile (1-indexed: ceil(len * num / den) - 1) so p95/p99 on N=100 are distinct.
fn percentile(sorted: []const u64, num: usize, den: usize) u64 {
    if (sorted.len == 0) return 0;
    const rank = (sorted.len * num + den - 1) / den;
    const idx = if (rank == 0) 0 else @min(sorted.len - 1, rank - 1);
    return sorted[idx];
}

fn percentileF64(sorted: []const f64, num: usize, den: usize) f64 {
    if (sorted.len == 0) return 0;
    const rank = (sorted.len * num + den - 1) / den;
    const idx = if (rank == 0) 0 else @min(sorted.len - 1, rank - 1);
    return sorted[idx];
}

pub fn main(init: std.process.Init) !u8 {
    const gpa = std.heap.page_allocator;
    var args_it = try init.minimal.args.iterateAllocator(gpa);
    defer args_it.deinit();
    _ = args_it.next();

    var pin_cpu: ?u6 = null;
    var trials: usize = 1;
    var trials_only: bool = false;

    while (args_it.next()) |arg| {
        if (std.mem.eql(u8, arg, "--cpu")) {
            if (args_it.next()) |v| {
                pin_cpu = std.fmt.parseInt(u6, v, 10) catch 4;
            }
        } else if (std.mem.eql(u8, arg, "--trials")) {
            if (args_it.next()) |v| {
                trials = std.fmt.parseInt(usize, v, 10) catch 1;
            }
        } else if (std.mem.eql(u8, arg, "--trials-only")) {
            trials_only = true;
        }
    }

    var pinned = false;
    if (pin_cpu) |c| {
        pinned = pinToCpu(c);
    }
    const cpu_now = currentCpu();
    const os_page_size = std.heap.pageSize();
    if (os_page_size != PAGE_SIZE) {
        print("[WARN] runtime page size {d} != expected 16384\n", .{os_page_size});
    }

    const mode_name: []const u8 = @tagName(builtin.mode);

    // Multi-trial mode (for 30-trial P-core / E-core variance reporting in ReleaseSafe & ReleaseFast!)
    if (trials_only) {
        var harness_alloc = std.heap.page_allocator;
        const raw_datoms = try harness_alloc.alignedAlloc(Datom, .fromByteUnits(PAGE_SIZE), TOTAL_DATOMS);
        defer harness_alloc.free(raw_datoms);
        generateWorkload(raw_datoms, MAX_WINDOWS, MAX_WORKSPACES, MAX_ASKS, MAX_WORKERS);

        var undo_ring = try CircularUndoRing.init(harness_alloc, UNDO_RING_CAP);
        defer undo_ring.deinit(harness_alloc);

        const dps_a = try harness_alloc.alloc(f64, trials);
        defer harness_alloc.free(dps_a);
        const p50_a = try harness_alloc.alloc(f64, trials);
        defer harness_alloc.free(p50_a);
        const p95_a = try harness_alloc.alloc(f64, trials);
        defer harness_alloc.free(p95_a);
        const p99_a = try harness_alloc.alloc(f64, trials);
        defer harness_alloc.free(p99_a);

        const dps_rec64 = try harness_alloc.alloc(f64, trials);
        defer harness_alloc.free(dps_rec64);
        const dps_rec16 = try harness_alloc.alloc(f64, trials);
        defer harness_alloc.free(dps_rec16);
        const dps_inc16 = try harness_alloc.alloc(f64, trials);
        defer harness_alloc.free(dps_inc16);
        const dps_b4k_inc = try harness_alloc.alloc(f64, trials);
        defer harness_alloc.free(dps_b4k_inc);
        const dps_b4k_rec = try harness_alloc.alloc(f64, trials);
        defer harness_alloc.free(dps_b4k_rec);

        const batch_lat_ns = try harness_alloc.alloc(u64, NUM_BATCHES);
        defer harness_alloc.free(batch_lat_ns);

        // 1 warm-up pass (not recorded)
        {
            var eng = StromEngine.init();
            for (raw_datoms) |*d| eng.ingestDatom(d, &undo_ring, true);
            std.mem.doNotOptimizeAway(eng.join_live_rows);
        }

        for (0..trials) |t| {
            // Bench A (64-entity incremental + circular undo ring)
            var eng = StromEngine.init();
            undo_ring.ring = dbsp.window_init(UNDO_RING_CAP);
            const t0 = nowNs();
            for (0..NUM_BATCHES) |b| {
                const base = b * BATCH_SIZE;
                const tb0 = nowNs();
                for (0..BATCH_SIZE) |j| {
                    eng.ingestDatom(&raw_datoms[base + j], &undo_ring, true);
                }
                batch_lat_ns[b] = nowNs() - tb0;
            }
            const dt = nowNs() - t0;
            std.mem.doNotOptimizeAway(eng.join_live_rows);
            std.mem.sort(u64, batch_lat_ns, {}, std.sort.asc(u64));
            dps_a[t] = (@as(f64, @floatFromInt(TOTAL_DATOMS)) * 1e9) / @as(f64, @floatFromInt(@max(dt, 1))) / 1e6;
            p50_a[t] = @as(f64, @floatFromInt(percentile(batch_lat_ns, 50, 100))) / 1000.0;
            p95_a[t] = @as(f64, @floatFromInt(percentile(batch_lat_ns, 95, 100))) / 1000.0;
            p99_a[t] = @as(f64, @floatFromInt(percentile(batch_lat_ns, 99, 100))) / 1000.0;

            // Full recompute 64-entity
            const r64 = try runDesktopRecomputeCompare(harness_alloc, 64, 8, 64, 16);
            if (!r64.hash_match) return 1;
            dps_rec64[t] = r64.rec_dps / 1e6;

            // Incremental vs Full recompute 16-entity
            const r16 = try runDesktopRecomputeCompare(harness_alloc, 16, 4, 16, 8);
            if (!r16.hash_match) return 1;
            dps_inc16[t] = r16.inc_dps / 1e6;
            dps_rec16[t] = r16.rec_dps / 1e6;

            // Scale-out 4,096 Wyhash entities (incremental vs full recompute)
            const r4k = try runScaleOutWyhashJoinBench(harness_alloc, 4096, 8192, 256, 200);
            if (!r4k.oracle_ok) return 1;
            dps_b4k_inc[t] = r4k.inc_dps / 1e6;
            dps_b4k_rec[t] = r4k.rec_dps / 1e6;
        }

        const sortF64 = struct {
            fn lt(_: void, a: f64, b: f64) bool {
                return a < b;
            }
        }.lt;
        std.mem.sort(f64, dps_a, {}, sortF64);
        std.mem.sort(f64, p50_a, {}, sortF64);
        std.mem.sort(f64, p95_a, {}, sortF64);
        std.mem.sort(f64, p99_a, {}, sortF64);
        std.mem.sort(f64, dps_rec64, {}, sortF64);
        std.mem.sort(f64, dps_inc16, {}, sortF64);
        std.mem.sort(f64, dps_rec16, {}, sortF64);
        std.mem.sort(f64, dps_b4k_inc, {}, sortF64);
        std.mem.sort(f64, dps_b4k_rec, {}, sortF64);

        print("TRIALS mode={s} cpu={d} n={d} contracts_active={}\n", .{ mode_name, currentCpu(), trials, malm_rt.safe_mode });
        print("  BenchA_64_inc_M_dps:  median={d:.2}  p05={d:.2}  p95={d:.2}  min={d:.2}  max={d:.2}\n", .{
            percentileF64(dps_a, 50, 100), percentileF64(dps_a, 5, 100), percentileF64(dps_a, 95, 100), dps_a[0], dps_a[trials - 1],
        });
        print("  BenchA_64_batch_us:   p50_med={d:.2} (p95={d:.2})  p95_med={d:.2} (p95={d:.2})  p99_med={d:.2} (p95={d:.2})\n", .{
            percentileF64(p50_a, 50, 100), percentileF64(p50_a, 95, 100),
            percentileF64(p95_a, 50, 100), percentileF64(p95_a, 95, 100),
            percentileF64(p99_a, 50, 100), percentileF64(p99_a, 95, 100),
        });
        print("  BenchA_64_rec_M_dps:  median={d:.2}  p05={d:.2}  p95={d:.2}  (inc/rec={d:.2}x)\n", .{
            percentileF64(dps_rec64, 50, 100), percentileF64(dps_rec64, 5, 100), percentileF64(dps_rec64, 95, 100),
            percentileF64(dps_a, 50, 100) / @max(percentileF64(dps_rec64, 50, 100), 0.001),
        });
        print("  Desktop_16_M_dps:     inc_med={d:.2}  rec_med={d:.2}  (inc/rec={d:.2}x)\n", .{
            percentileF64(dps_inc16, 50, 100), percentileF64(dps_rec16, 50, 100),
            percentileF64(dps_inc16, 50, 100) / @max(percentileF64(dps_rec16, 50, 100), 0.001),
        });
        print("  Wyhash_4096_M_dps:    inc_med={d:.2} (p05={d:.2} p95={d:.2})  rec_med={d:.2} (p05={d:.2} p95={d:.2})  (inc/rec={d:.1}x)\n", .{
            percentileF64(dps_b4k_inc, 50, 100), percentileF64(dps_b4k_inc, 5, 100), percentileF64(dps_b4k_inc, 95, 100),
            percentileF64(dps_b4k_rec, 50, 100), percentileF64(dps_b4k_rec, 5, 100), percentileF64(dps_b4k_rec, 95, 100),
            percentileF64(dps_b4k_inc, 50, 100) / @max(percentileF64(dps_b4k_rec, 50, 100), 0.001),
        });
        return 0;
    }

    // ========================================================================
    // Full Verification + Single Detailed Profile Run
    // ========================================================================
    print("=== STRÖM (Project 4) Audited Specialized Aggregator & Experiment Suite ===\n", .{});
    print("Build mode={s} malm_contracts_active={} pinned={} active_cpu={d} datom_bytes={d} runtime_page_bytes={d}\n", .{
        mode_name, malm_rt.safe_mode, pinned, cpu_now, @sizeOf(Datom), os_page_size,
    });

    var harness_alloc = std.heap.page_allocator;
    var engine_tracker = TrackingAllocator{ .parent = std.heap.page_allocator };
    const eng_alloc = engine_tracker.allocator();

    // Standalone correctness checks: causal provenance, hysteresis anti-flapping, adversarial View B
    const scen_ok = runStandaloneScenarios();
    print("[CHECK] Standalone scenarios (TMS provenance + 72C/65C 15s hysteresis + 64-key adversarial View B): {s}\n", .{
        if (scen_ok) "PASS" else "FAIL",
    });
    if (!scen_ok) return 1;

    // Generate synthetic 200,000-Datom stream
    const raw_datoms = try harness_alloc.alignedAlloc(Datom, .fromByteUnits(PAGE_SIZE), TOTAL_DATOMS);
    defer harness_alloc.free(raw_datoms);
    generateWorkload(raw_datoms, MAX_WINDOWS, MAX_WORKSPACES, MAX_ASKS, MAX_WORKERS);

    const batch_lat_ns = try harness_alloc.alloc(u64, NUM_BATCHES);
    defer harness_alloc.free(batch_lat_ns);

    // Allocate ALL engine runtime structures inside TrackingAllocator (fixes Audit M3!):
    //   1. StromEngine (incl. 4,096 x 24 B = 98,304 B obs ring)
    //   2. CircularUndoRing (262,144 x 20 B = 5,242,880 B pre-faulted!)
    //   3. KeyframeStore (101 x KeyframeSnapshot)
    const eng = try eng_alloc.create(StromEngine);
    defer eng_alloc.destroy(eng);
    eng.* = StromEngine.init();

    var undo_ring = try CircularUndoRing.init(eng_alloc, UNDO_RING_CAP);
    defer undo_ring.deinit(eng_alloc);

    const keyframes = try eng_alloc.alloc(KeyframeSnapshot, NUM_EPOCHS + 1);
    defer eng_alloc.free(keyframes);
    @memset(keyframes, std.mem.zeroes(KeyframeSnapshot));

    var epoch_hashes: [NUM_EPOCHS + 1]u64 = @splat(0);

    const eng_bytes_init = engine_tracker.live;
    const mem_start = readProcMem();

    keyframes[0] = eng.captureKeyframe(0);
    epoch_hashes[0] = eng.fullStateHash();

    // 3. Timed 200,000-Datom Ingestion writing every datom to the tracked CircularUndoRing
    var eng_bytes_25: u64 = 0;
    var eng_bytes_50: u64 = 0;
    var eng_bytes_75: u64 = 0;
    var rss_25: u64 = 0;
    var rss_50: u64 = 0;
    var rss_75: u64 = 0;

    const t_ingest_start = nowNs();
    for (0..NUM_BATCHES) |b| {
        const base = b * BATCH_SIZE;
        const tb0 = nowNs();
        for (0..BATCH_SIZE) |j| {
            eng.ingestDatom(&raw_datoms[base + j], &undo_ring, true);
        }
        batch_lat_ns[b] = nowNs() - tb0;

        if ((b + 1) % BATCHES_PER_EPOCH == 0) {
            const ep = (b + 1) / BATCHES_PER_EPOCH;
            keyframes[ep] = eng.captureKeyframe(@intCast(base + BATCH_SIZE));
            epoch_hashes[ep] = eng.fullStateHash();
        }
        if (b == NUM_BATCHES / 4) {
            eng_bytes_25 = engine_tracker.live;
            rss_25 = readProcMem().vm_rss_kb;
        } else if (b == NUM_BATCHES / 2) {
            eng_bytes_50 = engine_tracker.live;
            rss_50 = readProcMem().vm_rss_kb;
        } else if (b == (3 * NUM_BATCHES) / 4) {
            eng_bytes_75 = engine_tracker.live;
            rss_75 = readProcMem().vm_rss_kb;
        }
    }
    const total_ingest_ns = nowNs() - t_ingest_start;
    const eng_bytes_100 = engine_tracker.live;
    const mem_after_200k = readProcMem();

    const oracle_ok = eng.verifyDifferentialOracle();
    const win_oracle_ok = eng.verifySlidingWindowOracle();
    const tip_replay_ok = (eng.fullStateHash() == replayLogOracle(raw_datoms, TOTAL_DATOMS, 0, 0, 0));
    print("[CHECK] Differential oracle + sliding-window oracle + independent log-replay oracle: {s}\n", .{
        if (oracle_ok and win_oracle_ok and tip_replay_ok) "PASS" else "FAIL",
    });
    if (!oracle_ok or !win_oracle_ok or !tip_replay_ok) return 1;

    std.mem.sort(u64, batch_lat_ns, {}, std.sort.asc(u64));
    const throughput_dps = (@as(f64, @floatFromInt(TOTAL_DATOMS)) * 1e9) / @as(f64, @floatFromInt(@max(total_ingest_ns, 1)));

    print("\n--- Bench A: Fixed-Slot Specialized Aggregator (200k synthetic Datoms, CPU {d}, {s}) ---\n", .{ currentCpu(), mode_name });
    print("Total elapsed:     {d:.2} ms | Throughput: {d:.2} M Datoms/sec\n", .{
        @as(f64, @floatFromInt(total_ingest_ns)) / 1e6, throughput_dps / 1e6,
    });
    print("Batch latency:     p50={d:.2} us  p95={d:.2} us  p99={d:.2} us  p99.9={d:.2} us  max={d:.2} us (24 MHz timer = 41.67 ns quant)\n", .{
        @as(f64, @floatFromInt(percentile(batch_lat_ns, 50, 100))) / 1000.0,
        @as(f64, @floatFromInt(percentile(batch_lat_ns, 95, 100))) / 1000.0,
        @as(f64, @floatFromInt(percentile(batch_lat_ns, 99, 100))) / 1000.0,
        @as(f64, @floatFromInt(percentile(batch_lat_ns, 999, 1000))) / 1000.0,
        @as(f64, @floatFromInt(batch_lat_ns[batch_lat_ns.len - 1])) / 1000.0,
    });
    print("View A (window⋈ws⋈thermal): live_rows={d} focused_hot={d} emits={d} obs_ring={d}/{d} ({d} B exact @ 24 B/slot, evicted={d})\n", .{
        eng.join_live_rows, eng.join_focused_hot_rows, eng.join_delta_emits,
        eng.obs_ring_state.count, eng.obs_ring_state.cap, dbsp.window_sample_bytes(&eng.obs_ring_state),
        eng.obs_ring_state.total_evicted,
    });
    print("View B (key-grouping GROUP BY): peak_asks={d} -> peak_groups={d} (skewed input ratio={d:.2}x; cur_asks={d}, cur_groups={d})\n", .{
        eng.peak_open_asks, eng.peak_open_groups,
        @as(f64, @floatFromInt(eng.peak_open_asks)) / @as(f64, @floatFromInt(@max(eng.peak_open_groups, 1))),
        eng.cur_open_asks, eng.open_groups,
    });
    const prov = eng.traceThermalProvenance();
    print("View C (4-level ref-count): raw_triggers={d} raw_retracts={d} (flapping on synthetic uniform 48-90C) | hyst(72C/65C,15s) triggers={d} clears={d} | tip_active={} hogs={d}\n", .{
        eng.tms_triggers, eng.tms_auto_retractions, eng.hyst_triggers, eng.hyst_clears, prov.active, prov.active_hog_count,
    });

    // 4. Time-Travel Scrub + Independent Ground-Truth Log Replay Oracle on ALL 100 Random Jumps!
    const tip_hash = eng.fullStateHash();
    var rev_lat_ns: [NUM_EPOCHS]u64 = undefined;
    var fwd_lat_ns: [NUM_EPOCHS]u64 = undefined;
    var rand_lat_ns: [NUM_EPOCHS]u64 = undefined;

    var cursor: usize = TOTAL_DATOMS;
    for (0..NUM_EPOCHS) |step| {
        const target_ep = NUM_EPOCHS - 1 - step;
        const target_tx = target_ep * BATCHES_PER_EPOCH * BATCH_SIZE;
        const ts0 = nowNs();
        while (cursor > target_tx) {
            cursor -= 1;
            const u = undo_ring.getLogical(cursor) orelse return 1;
            eng.applyInverseUndo(u);
        }
        rev_lat_ns[step] = nowNs() - ts0;
        if (eng.fullStateHash() != epoch_hashes[target_ep]) return 1;
    }

    for (0..NUM_EPOCHS) |step| {
        const target_ep = step + 1;
        const target_tx = target_ep * BATCHES_PER_EPOCH * BATCH_SIZE;
        const ts0 = nowNs();
        while (cursor < target_tx) {
            eng.ingestDatom(&raw_datoms[cursor], null, false);
            cursor += 1;
        }
        fwd_lat_ns[step] = nowNs() - ts0;
        if (eng.fullStateHash() != epoch_hashes[target_ep]) return 1;
    }
    if (eng.fullStateHash() != tip_hash) return 1;

    var scrub_rng = SplitMix64{ .state = 0xCAFE_BABE_100 };
    for (0..NUM_EPOCHS) |i| {
        const target_ep: usize = @intCast(scrub_rng.range(NUM_EPOCHS + 1));
        const intra_off: usize = if (target_ep == NUM_EPOCHS) 0 else @intCast(scrub_rng.range(BATCHES_PER_EPOCH * BATCH_SIZE));
        const target_tx = target_ep * BATCHES_PER_EPOCH * BATCH_SIZE + intra_off;

        const ts0 = nowNs();
        const dist_direct = if (target_tx >= cursor) target_tx - cursor else cursor - target_tx;
        if (intra_off < dist_direct) {
            eng.restoreKeyframe(&keyframes[target_ep], eng.tombstone_win_mask, eng.tombstone_ask_mask, eng.tombstone_worker_mask);
            cursor = target_ep * BATCHES_PER_EPOCH * BATCH_SIZE;
            while (cursor < target_tx) {
                eng.ingestDatom(&raw_datoms[cursor], null, false);
                cursor += 1;
            }
        } else if (target_tx >= cursor) {
            while (cursor < target_tx) {
                eng.ingestDatom(&raw_datoms[cursor], null, false);
                cursor += 1;
            }
        } else {
            while (cursor > target_tx) {
                cursor -= 1;
                const u = undo_ring.getLogical(cursor) orelse return 1;
                eng.applyInverseUndo(u);
            }
        }
        rand_lat_ns[i] = nowNs() - ts0;

        // Ground-truth check against independent from-scratch log replay oracle (fixes Audit M6/m8!)
        const expected_hash = replayLogOracle(raw_datoms, target_tx, eng.tombstone_win_mask, eng.tombstone_ask_mask, eng.tombstone_worker_mask);
        if (eng.fullStateHash() != expected_hash) return 1;
    }

    // All-entity privacy tombstones (window 5, ask 7, worker 2) + post-tombstone assert drop check!
    eng.restoreKeyframe(&keyframes[NUM_EPOCHS], 0, 0, 0);
    const tomb_win = Datom{ .tx_ns = 9_999_999_999_991, .tx_seq = 999_991, .entity = 5, .val_raw = 0, .attr_id = ATTR_SYN_WIN_WS, .val_len = 0, .val_kind = .snabb_imm, .op = .tombstone, .producer = @intFromEnum(Producer.factd), .flags = 0 };
    const tomb_ask = Datom{ .tx_ns = 9_999_999_999_992, .tx_seq = 999_992, .entity = 7, .val_raw = 0, .attr_id = ATTR_VARV_ASK_GROUP, .val_len = 0, .val_kind = .snabb_imm, .op = .tombstone, .producer = @intFromEnum(Producer.factd), .flags = 0 };
    const tomb_wrk = Datom{ .tx_ns = 9_999_999_999_993, .tx_seq = 999_993, .entity = 2, .val_raw = 0, .attr_id = ATTR_SYN_WORKER_ACT, .val_len = 0, .val_kind = .snabb_imm, .op = .tombstone, .producer = @intFromEnum(Producer.factd), .flags = 0 };
    eng.ingestDatom(&tomb_win, null, false);
    eng.ingestDatom(&tomb_ask, null, false);
    eng.ingestDatom(&tomb_wrk, null, false);

    // Post-tombstone assertions MUST be actively dropped!
    const late_win = Datom{ .tx_ns = 9_999_999_999_994, .tx_seq = 999_994, .entity = 5, .val_raw = 1, .attr_id = ATTR_SYN_WIN_WS, .val_len = 0, .val_kind = .snabb_imm, .op = .assert, .producer = @intFromEnum(Producer.segel), .flags = 0 };
    const late_ask = Datom{ .tx_ns = 9_999_999_999_995, .tx_seq = 999_995, .entity = 7, .val_raw = 0x1001, .attr_id = ATTR_VARV_ASK_GROUP, .val_len = 0, .val_kind = .snabb_imm, .op = .assert, .producer = @intFromEnum(Producer.varv), .flags = 0 };
    const late_wrk = Datom{ .tx_ns = 9_999_999_999_996, .tx_seq = 999_996, .entity = 2, .val_raw = 3, .attr_id = ATTR_SYN_WORKER_ACT, .val_len = 0, .val_kind = .snabb_imm, .op = .assert, .producer = @intFromEnum(Producer.varv), .flags = 0 };
    eng.ingestDatom(&late_win, null, false);
    eng.ingestDatom(&late_ask, null, false);
    eng.ingestDatom(&late_wrk, null, false);
    if (eng.win_present[5] != 0 or eng.ask_present[7] != 0 or eng.worker_present[2] != 0) return 1;

    // Scrub back to epoch 50 and verify tombstoned entities do NOT resurrect AND match ground-truth oracle!
    eng.restoreKeyframe(&keyframes[50], eng.tombstone_win_mask, eng.tombstone_ask_mask, eng.tombstone_worker_mask);
    if (eng.win_present[5] != 0 or eng.ask_present[7] != 0 or eng.worker_present[2] != 0) return 1;
    const ep50_tomb_oracle = replayLogOracle(raw_datoms, 50 * BATCHES_PER_EPOCH * BATCH_SIZE, eng.tombstone_win_mask, eng.tombstone_ask_mask, eng.tombstone_worker_mask);
    if (eng.fullStateHash() != ep50_tomb_oracle) return 1;

    std.mem.sort(u64, &rev_lat_ns, {}, std.sort.asc(u64));
    std.mem.sort(u64, &fwd_lat_ns, {}, std.sort.asc(u64));
    std.mem.sort(u64, &rand_lat_ns, {}, std.sort.asc(u64));

    print("\n--- In-RAM Time-Travel Scrub (100 ts, independent log-replay oracle checked; excludes render/IPC) ---\n", .{});
    print("[CHECK] 100-epoch reverse/forward + 100 random jumps (ground-truth oracle) + all-entity tombstone & post-tombstone drop: PASS\n", .{});
    print("Reverse 1-epoch (2,000 datoms): p50={d:.2} us  p95={d:.2} us  p99={d:.2} us  max={d:.2} us\n", .{
        @as(f64, @floatFromInt(percentile(&rev_lat_ns, 50, 100))) / 1000.0,
        @as(f64, @floatFromInt(percentile(&rev_lat_ns, 95, 100))) / 1000.0,
        @as(f64, @floatFromInt(percentile(&rev_lat_ns, 99, 100))) / 1000.0,
        @as(f64, @floatFromInt(rev_lat_ns[NUM_EPOCHS - 1])) / 1000.0,
    });
    print("Forward 1-epoch (2,000 datoms): p50={d:.2} us  p95={d:.2} us  p99={d:.2} us  max={d:.2} us\n", .{
        @as(f64, @floatFromInt(percentile(&fwd_lat_ns, 50, 100))) / 1000.0,
        @as(f64, @floatFromInt(percentile(&fwd_lat_ns, 95, 100))) / 1000.0,
        @as(f64, @floatFromInt(percentile(&fwd_lat_ns, 99, 100))) / 1000.0,
        @as(f64, @floatFromInt(fwd_lat_ns[NUM_EPOCHS - 1])) / 1000.0,
    });
    print("Random jump (kf+delta, 100 ts): p50={d:.2} us  p95={d:.2} us  p99={d:.2} us  max={d:.2} us\n", .{
        @as(f64, @floatFromInt(percentile(&rand_lat_ns, 50, 100))) / 1000.0,
        @as(f64, @floatFromInt(percentile(&rand_lat_ns, 95, 100))) / 1000.0,
        @as(f64, @floatFromInt(percentile(&rand_lat_ns, 99, 100))) / 1000.0,
        @as(f64, @floatFromInt(rand_lat_ns[NUM_EPOCHS - 1])) / 1000.0,
    });

    // 5. +1,000,000-Datom High-Churn Soak WITH Bounded Circular UndoRing ACTIVE (NEVER undo=null!)
    eng.tombstone_win_mask = 0;
    eng.tombstone_ask_mask = 0;
    eng.tombstone_worker_mask = 0;
    for (0..5) |_| {
        for (raw_datoms) |*d| {
            eng.ingestDatom(d, &undo_ring, true);
        }
    }
    const eng_bytes_1m = engine_tracker.live;
    const eng_peak_1m = engine_tracker.peak;
    const mem_after_1m = readProcMem();

    const obs_conserved = (eng.obs_ring_state.total_pushed == @as(u64, eng.obs_ring_state.count) + eng.obs_ring_state.total_evicted);
    const undo_conserved = (undo_ring.ring.total_pushed == @as(u64, undo_ring.ring.count) + undo_ring.ring.total_evicted);
    const soak_win_oracle = eng.verifySlidingWindowOracle();

    print("\n--- Honest Bounded Memory Profile (Engine + Circular UndoRing + Keyframes ALL Tracked!) ---\n", .{});
    print("Tracked breakdown: engine={d} B  undo_ring={d} B ({d} x 20 B)  keyframes={d} B ({d} x {d} B)  total={d} B ({d:.2} MiB)\n", .{
        @sizeOf(StromEngine),
        undo_ring.byteFootprint(), UNDO_RING_CAP,
        keyframes.len * @sizeOf(KeyframeSnapshot), keyframes.len, @sizeOf(KeyframeSnapshot),
        eng_bytes_init, @as(f64, @floatFromInt(eng_bytes_init)) / (1024.0 * 1024.0),
    });
    print("Tracked heap live: init={d}  25%={d}  50%={d}  75%={d}  200k={d}  +1M_soak={d}  peak={d}  allocs={d}\n", .{
        eng_bytes_init, eng_bytes_25, eng_bytes_50, eng_bytes_75, eng_bytes_100, eng_bytes_1m, eng_peak_1m, engine_tracker.allocs,
    });
    print("Process VmRSS/HWM: start={d} KB  25%={d} KB  50%={d} KB  75%={d} KB  200k={d} KB  +1M_soak={d} KB  VmHWM={d} KB\n", .{
        mem_start.vm_rss_kb, rss_25, rss_50, rss_75, mem_after_200k.vm_rss_kb, mem_after_1m.vm_rss_kb, mem_after_1m.vm_hwm_kb,
    });
    print("obs_ring check:    pushed={d} == live({d}) + evicted({d}) | window_oracle={} | bytes={d} B\n", .{
        eng.obs_ring_state.total_pushed, eng.obs_ring_state.count, eng.obs_ring_state.total_evicted,
        soak_win_oracle, dbsp.window_sample_bytes(&eng.obs_ring_state),
    });
    print("undo_ring check:   pushed={d} == live({d}) + evicted({d}) | bytes={d} B (ACTIVE during +1M soak!)\n", .{
        undo_ring.ring.total_pushed, undo_ring.ring.count, undo_ring.ring.total_evicted,
        dbsp.window_undo_bytes(&undo_ring.ring),
    });
    if (!obs_conserved or !undo_conserved or !soak_win_oracle or eng_bytes_1m != eng_bytes_init) return 1;

    // 6. Experiment 1A: Incremental vs Full-Recompute-Per-Batch across Desktop (16, 64) & Scale-Out (4096, 16384)
    const cmp16 = try runDesktopRecomputeCompare(harness_alloc, 16, 4, 16, 8);
    const cmp64 = try runDesktopRecomputeCompare(harness_alloc, 64, 8, 64, 16);
    const scale4k = try runScaleOutWyhashJoinBench(harness_alloc, 4096, 8192, 256, 500);
    const scale16k = try runScaleOutWyhashJoinBench(harness_alloc, 16384, 32768, 1024, 250);
    if (!cmp16.hash_match or !cmp64.hash_match or !scale4k.oracle_ok or !scale16k.oracle_ok) return 1;

    print("\n--- Experiment 1A: Incremental vs Full-Recompute-Per-Batch (20-Datom Batches, {s}, CPU {d}) ---\n", .{ mode_name, currentCpu() });
    print("Desktop 16 ent:   inc={d:.2} M/s (p50={d:.2} p95={d:.2} us) | full_recompute={d:.2} M/s (p50={d:.2} p95={d:.2} us) | ratio={d:.2}x | match={}\n", .{
        cmp16.inc_dps / 1e6, cmp16.inc_p50_us, cmp16.inc_p95_us,
        cmp16.rec_dps / 1e6, cmp16.rec_p50_us, cmp16.rec_p95_us,
        cmp16.speedup_x, cmp16.hash_match,
    });
    print("Desktop 64 ent:   inc={d:.2} M/s (p50={d:.2} p95={d:.2} us) | full_recompute={d:.2} M/s (p50={d:.2} p95={d:.2} us) | ratio={d:.2}x | match={}\n", .{
        cmp64.inc_dps / 1e6, cmp64.inc_p50_us, cmp64.inc_p95_us,
        cmp64.rec_dps / 1e6, cmp64.rec_p50_us, cmp64.rec_p95_us,
        cmp64.speedup_x, cmp64.hash_match,
    });
    print("Wyhash 4,096 ent: inc={d:.2} M/s (p50={d:.2} p95={d:.2} us) | full_recompute={d:.2} M/s (p50={d:.2} p95={d:.2} us) | ratio={d:.1}x | both_sides_nonzero={d} | oracle={}\n", .{
        scale4k.inc_dps / 1e6, scale4k.inc_p50_us, scale4k.inc_p95_us,
        scale4k.rec_dps / 1e6, scale4k.rec_p50_us, scale4k.rec_p95_us,
        scale4k.speedup_x, scale4k.nonzero_both_sides_batches, scale4k.oracle_ok,
    });
    print("Wyhash 16,384 ent: inc={d:.2} M/s (p50={d:.2} p95={d:.2} p99={d:.2} us) | full_recompute={d:.2} M/s (p50={d:.2} p95={d:.2} us) | ratio={d:.1}x | table={d:.1} KB | both_sides_nonzero={d} | live={d} join={d} grps={d}/{d} | oracle={}\n", .{
        scale16k.inc_dps / 1e6, scale16k.inc_p50_us, scale16k.inc_p95_us, scale16k.inc_p99_us,
        scale16k.rec_dps / 1e6, scale16k.rec_p50_us, scale16k.rec_p95_us,
        scale16k.speedup_x, @as(f64, @floatFromInt(scale16k.table_bytes)) / 1024.0,
        scale16k.nonzero_both_sides_batches, scale16k.live_entities, scale16k.live_join_rows,
        scale16k.active_groups, scale16k.groups, scale16k.oracle_ok,
    });

    // 7. Experiment 3: Real Cold-mmap v2 SoA Columnar File Scan + True End-to-End Backfill
    const cold131k = try runColdMmapV2SoaBench(harness_alloc, raw_datoms, HOT_MAX_DATOMS);
    const cold200k = try runColdMmapV2SoaBench(harness_alloc, raw_datoms, TOTAL_DATOMS);
    print("\n--- Experiment 3: Real Cold-mmap v2 SoA Columnar File Scan & End-to-End Backfill ---\n", .{});
    print("131,072 Datoms (1 full sealed segment, {d:.2} MiB, fadvise_DONTNEED={}):\n", .{
        @as(f64, @floatFromInt(cold131k.file_bytes)) / (1024.0 * 1024.0), cold131k.fadvise_ok,
    });
    print("  Cold mmap filter-only:   {d:.1} us ({d:.2} M Datoms/sec, matched={d})\n", .{
        cold131k.cold_filter_us, cold131k.cold_filter_dps / 1e6, cold131k.matched,
    });
    print("  Warm mmap filter-only:   {d:.1} us ({d:.2} M Datoms/sec)\n", .{
        cold131k.warm_filter_us, cold131k.warm_filter_dps / 1e6,
    });
    print("  Cold E2E backfill (scan+remap+ingest): {d:.1} us ({d:.2} ms, {d:.2} M Datoms/sec)\n", .{
        cold131k.cold_backfill_us, cold131k.cold_backfill_us / 1000.0, cold131k.cold_backfill_dps / 1e6,
    });
    print("  Warm E2E backfill (scan+remap+ingest): {d:.1} us ({d:.2} ms, {d:.2} M Datoms/sec)\n", .{
        cold131k.warm_backfill_us, cold131k.warm_backfill_us / 1000.0, cold131k.warm_backfill_dps / 1e6,
    });
    print("200,000 Datoms ({d:.2} MiB, fadvise_DONTNEED={}):\n", .{
        @as(f64, @floatFromInt(cold200k.file_bytes)) / (1024.0 * 1024.0), cold200k.fadvise_ok,
    });
    print("  Cold mmap filter-only:   {d:.1} us ({d:.2} M Datoms/sec, matched={d})\n", .{
        cold200k.cold_filter_us, cold200k.cold_filter_dps / 1e6, cold200k.matched,
    });
    print("  Warm mmap filter-only:   {d:.1} us ({d:.2} M Datoms/sec)\n", .{
        cold200k.warm_filter_us, cold200k.warm_filter_dps / 1e6,
    });
    print("  Cold E2E backfill (scan+remap+ingest): {d:.1} us ({d:.2} ms, {d:.2} M Datoms/sec)\n", .{
        cold200k.cold_backfill_us, cold200k.cold_backfill_us / 1000.0, cold200k.cold_backfill_dps / 1e6,
    });
    print("  Warm E2E backfill (scan+remap+ingest): {d:.1} us ({d:.2} ms, {d:.2} M Datoms/sec)\n", .{
        cold200k.warm_backfill_us, cold200k.warm_backfill_us / 1000.0, cold200k.warm_backfill_dps / 1e6,
    });

    return 0;
}
