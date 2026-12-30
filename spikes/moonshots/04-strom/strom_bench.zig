//! STRÖM (Project 4) — High-Throughput DBSP + Radul-Sussman TMS Propagator Benchmark
//!
//! Executes on a single pinned Apple M1 Firestorm P-core (CPU 4) using:
//!   - virke.facts exact 48-byte `Datom` extern struct & 16 KB page-aligned segment buffer
//!   - Z3-verified Malm DBSP Z-set algebra core (`dbsp_core_malm.zig`) on the hot path
//!   - 3 simultaneous live OS standing views:
//!       View A: `segel` focus + workspace layout 3-way incremental join (`window ⋈ workspace ⋈ thermal`)
//!               with bounded sliding-window compaction (`WindowRingState`, cap 4096)
//!       View B: `varv` Decision Compression (64 concurrent agent asks -> O(log N) <= 6 batches)
//!       View C: Radul-Sussman Truth Maintenance Propagator (TMS) backward causal provenance
//!               (`thermal_throttle <- j313_pcore_hog <- varv_worker <- bazel_action <- jj_change`)
//!               with multi-cause redundancy and automatic retraction on root-cause clear
//!   - 100-timestamp bitemporal time-travel scrub (inverse deltas + keyframes) with bit-exact
//!     hash verification and differential oracle validation.

const std = @import("std");
const linux = std.os.linux;
const Allocator = std.mem.Allocator;
const Alignment = std.mem.Alignment;
const dbsp = @import("dbsp_core_malm.zig");

// ============================================================================
// 1. Exact virke.facts Binary Layout (projects/virke/src/facts/format.zig)
// ============================================================================

pub const PAGE_SIZE: usize = 16 * 1024;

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
    keyframe = 3,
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

/// Exact 48-byte virke.facts Datom (8 datoms per 3 M1 128-byte L1 cache lines).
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

// Attribute dictionary IDs
const ATTR_SEGEL_WIN_WS: u32 = 1;
const ATTR_SEGEL_WIN_FOCUS: u32 = 2;
const ATTR_SEGEL_WS_LAYOUT: u32 = 3;
const ATTR_OBS_SOC_TEMP: u32 = 4; // deci-Celsius (e.g. 850 = 85.0 C)
const ATTR_OBS_PSI_SOME: u32 = 5; // ms in interval (threshold >= 20)
const ATTR_VARV_ASK_CLASS: u32 = 10; // equivalence class id [0..5]
const ATTR_JJ_CHANGE: u32 = 20;
const ATTR_BAZEL_ACTION: u32 = 21;
const ATTR_VARV_WORKER_ACT: u32 = 22;
const ATTR_J313_PCORE_PCT: u32 = 23; // percentage [0..400], hog >= 90
const ATTR_KEYFRAME_MARK: u32 = 99;

// Domain bounds (fixed bounded tables for deterministic O(1) incremental ops)
const MAX_WINDOWS: usize = 64;
const MAX_WORKSPACES: usize = 8;
const MAX_LAYOUTS: usize = 4;
const MAX_ASKS: usize = 64;
const MAX_ASK_CLASSES: usize = 6; // ceil(log2(64)) = 6 decision batches
const MAX_CHANGES: usize = 32;
const MAX_ACTIONS: usize = 32;
const MAX_WORKERS: usize = 16;
const SLIDING_WIN_CAP: u32 = 4096;

const THERMAL_TEMP_THRESH: i64 = 850; // 85.0 C
const PSI_THRESH: i64 = 20; // 20 ms
const PCORE_HOG_THRESH: i64 = 90; // 90%

const NUM_BATCHES: usize = 10_000;
const BATCH_SIZE: usize = 20;
const TOTAL_DATOMS: usize = NUM_BATCHES * BATCH_SIZE; // 200,000 datoms
const NUM_EPOCHS: usize = 100;
const BATCHES_PER_EPOCH: usize = NUM_BATCHES / NUM_EPOCHS; // 100 batches = 2,000 datoms/epoch

// ============================================================================
// 2. Low-Level Linux Helpers (Zig 0.17.1 safe: raw std.os.linux syscalls)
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
// 3. Tracking Allocator (Proves Zero Heap Growth During Engine Execution)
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
// 4. Deterministic PRNG (SplitMix64) & FNV-1a State Hasher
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
// 5. Undo Record & Keyframe Snapshot (For Bitemporal Time-Travel Scrubbing)
// ============================================================================

const UndoEntry = struct {
    attr_id: u32,
    entity: u32,
    prev_val: u32,
    new_val: u32,
    prev_present: u8,
    new_present: u8,
    op: OpKind,
    _pad: u8 = 0,
};

const KeyframeSnapshot = struct {
    tx_idx: u32,
    // View A base + derived
    win_ws: [MAX_WINDOWS]u8,
    win_present: [MAX_WINDOWS]u8,
    win_focus: [MAX_WINDOWS]u8,
    ws_layout: [MAX_WORKSPACES]u8,
    ws_present: [MAX_WORKSPACES]u8,
    soc_temp: i64,
    psi_ms: i64,
    thermal_hot: i64,
    // View B
    ask_class: [MAX_ASKS]u8,
    ask_present: [MAX_ASKS]u8,
    class_counts: [MAX_ASK_CLASSES]i64,
    open_batches: i64,
    // View C TMS
    jj_active: [MAX_CHANGES]u8,
    action_change: [MAX_ACTIONS]u8,
    action_present: [MAX_ACTIONS]u8,
    worker_action: [MAX_WORKERS]u8,
    worker_present: [MAX_WORKERS]u8,
    worker_pcore: [MAX_WORKERS]i64,
    // Tombstoned entity mask (low 64 windows)
    tombstone_win_mask: u64,
};

// ============================================================================
// 6. STRÖM Engine: 3 Simultaneous DBSP + Radul-Sussman TMS Standing Views
// ============================================================================

const TelemetrySample = struct {
    temp: i64,
    psi: i64,
    was_hot: i64,
};

const ProvenanceTrace = struct {
    active: bool,
    worker_id: u8,
    action_id: u8,
    change_id: u8,
    active_hog_count: i64,
};

const StromEngine = struct {
    // --- View A: segel Focus + Workspace Layout ⋈ Thermal (3-way incremental DBSP join) ---
    win_ws: [MAX_WINDOWS]u8 = @splat(0),
    win_present: [MAX_WINDOWS]u8 = @splat(0),
    win_focus: [MAX_WINDOWS]u8 = @splat(0),
    ws_layout: [MAX_WORKSPACES]u8 = @splat(0),
    ws_present: [MAX_WORKSPACES]u8 = @splat(0),

    soc_temp: i64 = 450, // 45.0 C baseline
    psi_ms: i64 = 0,
    thermal_hot: i64 = 0, // Z-set weight in {0, 1} via verified threshold_delta

    // Materialized 3-way join Z-set: join_weight[win][ws][layout] in {-1, 0, +1}
    // plus hot-focused count per layout maintained incrementally via bilinear DBSP delta!
    join_live_rows: i64 = 0,
    join_focused_hot_rows: i64 = 0,
    join_by_layout: [MAX_LAYOUTS]i64 = @splat(0),
    join_hot_by_layout: [MAX_LAYOUTS]i64 = @splat(0),

    // Bounded Sliding-Window Compaction for obs telemetry (Z3-verified WindowRingState!)
    obs_ring_state: dbsp.WindowRingState,
    obs_ring_buf: [SLIDING_WIN_CAP]TelemetrySample = undefined,
    obs_window_temp_sum: i64 = 0,
    obs_window_hot_count: i64 = 0,

    // --- View B: varv Decision Compression (64 asks -> O(log N) <= 6 equivalence batches) ---
    ask_class: [MAX_ASKS]u8 = @splat(0),
    ask_present: [MAX_ASKS]u8 = @splat(0),
    class_counts: [MAX_ASK_CLASSES]i64 = @splat(0), // Z-set weight per equivalence class
    open_batches: i64 = 0, // distinct count of non-empty batches via dbsp.distinct_delta
    peak_open_asks: i64 = 0,
    peak_open_batches: i64 = 0,
    cur_open_asks: i64 = 0,

    // --- View C: Radul-Sussman TMS Propagator (Causal Provenance + Auto-Retraction) ---
    // Premise layer
    jj_active: [MAX_CHANGES]u8 = @splat(0),
    action_change: [MAX_ACTIONS]u8 = @splat(0),
    action_present: [MAX_ACTIONS]u8 = @splat(0),
    worker_action: [MAX_WORKERS]u8 = @splat(0),
    worker_present: [MAX_WORKERS]u8 = @splat(0),
    worker_pcore: [MAX_WORKERS]i64 = @splat(0),

    // Derived TMS lattice cells & justification support counts
    action_supported: [MAX_ACTIONS]i64 = @splat(0), // 1 iff action_present & jj_active[c]
    worker_supported: [MAX_WORKERS]i64 = @splat(0), // 1 iff worker_present & action_supported[a]
    pcore_hog_supported: [MAX_WORKERS]i64 = @splat(0), // 1 iff worker_pcore >= 90 & worker_supported[w]
    hog_total_support: i64 = 0, // total active hog justifications
    thermal_throttle_support: i64 = 0, // active justifications for thermal_throttle
    thermal_throttle_believed: i64 = 0, // 0 or 1 via dbsp.tms_support_delta
    tms_triggers: u64 = 0,
    tms_auto_retractions: u64 = 0,

    // Privacy tombstone tracking (entity IDs in [0..63] for windows)
    tombstone_win_mask: u64 = 0,

    // Counters
    datoms_processed: u64 = 0,
    join_delta_emits: u64 = 0,

    pub fn init() StromEngine {
        var eng = StromEngine{
            .obs_ring_state = dbsp.window_init(SLIDING_WIN_CAP),
        };
        @memset(&eng.obs_ring_buf, .{ .temp = 0, .psi = 0, .was_hot = 0 });
        return eng;
    }

    /// Recomputes derived View A join counters and View C TMS support cells from base state
    /// (used ONLY on keyframe restore or differential oracle check — never on hot path!).
    fn rebuildDerivedFromBase(self: *StromEngine) void {
        self.join_live_rows = 0;
        self.join_focused_hot_rows = 0;
        self.join_by_layout = @splat(0);
        self.join_hot_by_layout = @splat(0);

        for (0..MAX_WINDOWS) |w| {
            if (self.win_present[w] == 0) continue;
            const ws = self.win_ws[w];
            if (ws < MAX_WORKSPACES and self.ws_present[ws] != 0) {
                const lay = self.ws_layout[ws];
                self.join_live_rows += 1;
                self.join_by_layout[lay] += 1;
                if (self.thermal_hot > 0) {
                    self.join_hot_by_layout[lay] += 1;
                    if (self.win_focus[w] != 0) self.join_focused_hot_rows += 1;
                }
            }
        }

        // Rebuild View B counters
        self.class_counts = @splat(0);
        self.cur_open_asks = 0;
        for (0..MAX_ASKS) |a| {
            if (self.ask_present[a] != 0) {
                self.class_counts[self.ask_class[a]] += 1;
                self.cur_open_asks += 1;
            }
        }
        self.open_batches = 0;
        for (self.class_counts) |c| {
            if (c > 0) self.open_batches += 1;
        }

        // Rebuild View C TMS support lattice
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
        for (0..MAX_WORKERS) |w| {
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

    // ---- View A Bilinear Incremental Join Helper ----
    inline fn applyWinJoinDelta(self: *StromEngine, w: usize, ws: u8, dw: i16) void {
        if (ws >= MAX_WORKSPACES or self.ws_present[ws] == 0) return;
        const lay = self.ws_layout[ws];
        const b: i16 = 1;
        // Verified DBSP bilinear join weight delta: Delta(W join WS) = dw * b
        const jd: i64 = @intCast(dbsp.dbsp_bilinear_delta(0, dw, b, 0));
        self.join_live_rows = dbsp.zset_add(self.join_live_rows, jd);
        self.join_by_layout[lay] = dbsp.zset_add(self.join_by_layout[lay], jd);
        if (self.thermal_hot > 0) {
            self.join_hot_by_layout[lay] = dbsp.zset_add(self.join_hot_by_layout[lay], jd);
            if (self.win_focus[w] != 0) {
                self.join_focused_hot_rows = dbsp.zset_add(self.join_focused_hot_rows, jd);
            }
        }
        self.join_delta_emits += 1;
    }

    inline fn updateThermalHot(self: *StromEngine, new_temp: i64, new_psi: i64) void {
        const old_temp_hot: i64 = dbsp.threshold_weight(self.soc_temp, THERMAL_TEMP_THRESH);
        const old_psi_hot: i64 = dbsp.threshold_weight(self.psi_ms, PSI_THRESH);
        const old_comb: i64 = old_temp_hot + old_psi_hot;

        const dt_temp = dbsp.threshold_delta(self.soc_temp, new_temp - self.soc_temp, THERMAL_TEMP_THRESH);
        const dt_psi = dbsp.threshold_delta(self.psi_ms, new_psi - self.psi_ms, PSI_THRESH);
        const d_comb = dbsp.zset_add(dt_temp, dt_psi);

        const d_hot = dbsp.distinct_delta(old_comb, d_comb);

        // Update TMS thermal_throttle premise whenever soc_temp crosses threshold
        if (dt_temp != 0) {
            const new_sup: i64 = if (new_temp >= THERMAL_TEMP_THRESH) self.hog_total_support else 0;
            const d_sup = new_sup - self.thermal_throttle_support;
            if (d_sup != 0) {
                const d_bel = dbsp.tms_support_delta(self.thermal_throttle_support, d_sup);
                self.thermal_throttle_support = new_sup;
                self.thermal_throttle_believed = dbsp.zset_add(self.thermal_throttle_believed, d_bel);
                if (d_bel > 0) self.tms_triggers += 1;
                if (d_bel < 0) self.tms_auto_retractions += 1;
            }
        }

        self.soc_temp = new_temp;
        self.psi_ms = new_psi;

        if (d_hot != 0) {
            self.thermal_hot = dbsp.zset_add(self.thermal_hot, d_hot);
            // Incremental 3rd-way join delta: Delta(R_thermal) join (R_window join R_workspace)
            for (0..MAX_LAYOUTS) |l| {
                const w_l = self.join_by_layout[l];
                if (w_l != 0) {
                    const jd = dbsp.zset_mul(@intCast(w_l), @intCast(d_hot));
                    self.join_hot_by_layout[l] = dbsp.zset_add(self.join_hot_by_layout[l], jd);
                }
            }
            // Update focused hot count
            var f_cnt: i64 = 0;
            for (0..MAX_WINDOWS) |w| {
                if (self.win_present[w] != 0 and self.win_focus[w] != 0) {
                    const ws = self.win_ws[w];
                    if (ws < MAX_WORKSPACES and self.ws_present[ws] != 0) f_cnt += 1;
                }
            }
            self.join_focused_hot_rows = dbsp.zset_add(
                self.join_focused_hot_rows,
                dbsp.zset_mul(@intCast(f_cnt), @intCast(d_hot)),
            );
            self.join_delta_emits += 1;
        }
    }

    // ---- View C Radul-Sussman TMS Incremental Propagator Helpers ----
    fn propagateHogDelta(self: *StromEngine, w: usize, new_hog: i64) void {
        const old_hog = self.pcore_hog_supported[w];
        if (old_hog == new_hog) return;
        const dh = new_hog - old_hog;
        self.pcore_hog_supported[w] = new_hog;
        self.hog_total_support = dbsp.zset_add(self.hog_total_support, dh);

        if (self.soc_temp >= THERMAL_TEMP_THRESH) {
            const d_bel = dbsp.tms_support_delta(self.thermal_throttle_support, dh);
            self.thermal_throttle_support = dbsp.zset_add(self.thermal_throttle_support, dh);
            self.thermal_throttle_believed = dbsp.zset_add(self.thermal_throttle_believed, d_bel);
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
        // Propagate forward to any dependent worker cells
        for (0..MAX_WORKERS) |w| {
            if (self.worker_present[w] != 0 and self.worker_action[w] == a) {
                self.propagateWorkerSupport(w);
            }
        }
    }

    /// Resolve exact backward causal provenance chain from `thermal_throttle`:
    ///   thermal_throttle <- j313_pcore_hog <- varv_worker <- bazel_action <- jj_change
    pub fn traceThermalProvenance(self: *const StromEngine) ProvenanceTrace {
        if (self.thermal_throttle_believed == 0) {
            return .{ .active = false, .worker_id = 0, .action_id = 0, .change_id = 0, .active_hog_count = 0 };
        }
        for (0..MAX_WORKERS) |w| {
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

    /// Ingest one 48-byte virke.facts Datom into all 3 standing views simultaneously,
    /// optionally recording an O(1) UndoEntry for bitemporal reverse scrubbing.
    pub fn ingestDatom(self: *StromEngine, d: *const Datom, undo_out: ?*UndoEntry, record_obs_ring: bool) void {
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

        if (d.op == .keyframe) {
            if (undo_out) |out| out.* = u;
            return;
        }

        // Physical privacy tombstone: erase entity immediately and block future assertions
        if (d.op == .tombstone) {
            const w: usize = @intCast(d.entity % MAX_WINDOWS);
            self.tombstone_win_mask |= (@as(u64, 1) << @intCast(w));
            if (self.win_present[w] != 0) {
                self.applyWinJoinDelta(w, self.win_ws[w], -1);
                self.win_present[w] = 0;
                self.win_focus[w] = 0;
            }
            if (undo_out) |out| out.* = u;
            return;
        }

        switch (d.attr_id) {
            ATTR_SEGEL_WIN_WS => {
                const w: usize = @intCast(d.entity % MAX_WINDOWS);
                if ((self.tombstone_win_mask & (@as(u64, 1) << @intCast(w))) != 0) {
                    if (undo_out) |out| out.* = u;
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
                    const new_ws: u8 = @intCast(d.val_raw % MAX_WORKSPACES);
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

            ATTR_SEGEL_WIN_FOCUS => {
                const w: usize = @intCast(d.entity % MAX_WINDOWS);
                if ((self.tombstone_win_mask & (@as(u64, 1) << @intCast(w))) != 0) {
                    if (undo_out) |out| out.* = u;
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
                        if (ws < MAX_WORKSPACES and self.ws_present[ws] != 0) {
                            const df: i64 = @as(i64, new_f) - @as(i64, old_f);
                            self.join_focused_hot_rows = dbsp.zset_add(self.join_focused_hot_rows, df);
                            self.join_delta_emits += 1;
                        }
                    }
                }
            },

            ATTR_SEGEL_WS_LAYOUT => {
                const ws: usize = @intCast(d.entity % MAX_WORKSPACES);
                u.prev_present = self.ws_present[ws];
                u.prev_val = self.ws_layout[ws];
                if (d.op == .retract) {
                    if (self.ws_present[ws] != 0) {
                        const old_lay = self.ws_layout[ws];
                        for (0..MAX_WINDOWS) |w| {
                            if (self.win_present[w] != 0 and self.win_ws[w] == ws) {
                                self.join_live_rows = dbsp.zset_add(self.join_live_rows, -1);
                                self.join_by_layout[old_lay] = dbsp.zset_add(self.join_by_layout[old_lay], -1);
                                if (self.thermal_hot > 0) {
                                    self.join_hot_by_layout[old_lay] = dbsp.zset_add(self.join_hot_by_layout[old_lay], -1);
                                    if (self.win_focus[w] != 0) self.join_focused_hot_rows = dbsp.zset_add(self.join_focused_hot_rows, -1);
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
                        for (0..MAX_WINDOWS) |w| {
                            if (self.win_present[w] != 0 and self.win_ws[w] == ws) {
                                self.join_live_rows = dbsp.zset_add(self.join_live_rows, 1);
                                self.join_by_layout[new_lay] = dbsp.zset_add(self.join_by_layout[new_lay], 1);
                                if (self.thermal_hot > 0) {
                                    self.join_hot_by_layout[new_lay] = dbsp.zset_add(self.join_hot_by_layout[new_lay], 1);
                                    if (self.win_focus[w] != 0) self.join_focused_hot_rows = dbsp.zset_add(self.join_focused_hot_rows, 1);
                                }
                            }
                        }
                        self.join_delta_emits += 1;
                    } else if (self.ws_layout[ws] != new_lay) {
                        const old_lay = self.ws_layout[ws];
                        self.ws_layout[ws] = new_lay;
                        var moved: i64 = 0;
                        for (0..MAX_WINDOWS) |w| {
                            if (self.win_present[w] != 0 and self.win_ws[w] == ws) moved += 1;
                        }
                        if (moved > 0) {
                            self.join_by_layout[old_lay] = dbsp.zset_add(self.join_by_layout[old_lay], dbsp.zset_neg(moved));
                            self.join_by_layout[new_lay] = dbsp.zset_add(self.join_by_layout[new_lay], moved);
                            if (self.thermal_hot > 0) {
                                self.join_hot_by_layout[old_lay] = dbsp.zset_add(self.join_hot_by_layout[old_lay], dbsp.zset_neg(moved));
                                self.join_hot_by_layout[new_lay] = dbsp.zset_add(self.join_hot_by_layout[new_lay], moved);
                            }
                            self.join_delta_emits += 1;
                        }
                    }
                    u.new_present = 1;
                    u.new_val = new_lay;
                }
            },

            ATTR_OBS_SOC_TEMP => {
                u.prev_present = 1;
                u.prev_val = @intCast(self.soc_temp);
                const new_temp: i64 = @intCast(d.val_raw);
                u.new_present = 1;
                u.new_val = @intCast(new_temp);
                self.updateThermalHot(new_temp, self.psi_ms);

                if (record_obs_ring) {
                    // Sliding-window compaction backed by Z3-verified WindowRingState!
                    const slot = dbsp.window_write_slot(&self.obs_ring_state);
                    const evicted = dbsp.window_push_step(&self.obs_ring_state);
                    if (evicted) {
                        const old_s = self.obs_ring_buf[slot];
                        // Retract evicted sample (-weight) from sliding window aggregates
                        self.obs_window_temp_sum = dbsp.zset_add(self.obs_window_temp_sum, dbsp.zset_neg(old_s.temp));
                        self.obs_window_hot_count = dbsp.zset_add(self.obs_window_hot_count, dbsp.zset_neg(old_s.was_hot));
                    }
                    const is_hot = dbsp.threshold_weight(new_temp, THERMAL_TEMP_THRESH);
                    self.obs_ring_buf[slot] = .{ .temp = new_temp, .psi = self.psi_ms, .was_hot = is_hot };
                    self.obs_window_temp_sum = dbsp.zset_add(self.obs_window_temp_sum, new_temp);
                    self.obs_window_hot_count = dbsp.zset_add(self.obs_window_hot_count, is_hot);
                }
            },

            ATTR_OBS_PSI_SOME => {
                u.prev_present = 1;
                u.prev_val = @intCast(self.psi_ms);
                const new_psi: i64 = @intCast(d.val_raw);
                u.new_present = 1;
                u.new_val = @intCast(new_psi);
                self.updateThermalHot(self.soc_temp, new_psi);
            },

            ATTR_VARV_ASK_CLASS => {
                const a: usize = @intCast(d.entity % MAX_ASKS);
                u.prev_present = self.ask_present[a];
                u.prev_val = self.ask_class[a];
                if (d.op == .retract) {
                    if (self.ask_present[a] != 0) {
                        const cls = self.ask_class[a];
                        const prev_c = self.class_counts[cls];
                        const dd = dbsp.distinct_delta(prev_c, -1);
                        self.class_counts[cls] = dbsp.zset_add(prev_c, -1);
                        self.open_batches = dbsp.zset_add(self.open_batches, dd);
                        self.ask_present[a] = 0;
                        self.cur_open_asks = dbsp.zset_add(self.cur_open_asks, -1);
                    }
                    u.new_present = 0;
                } else {
                    const new_cls: u8 = @intCast(d.val_raw % MAX_ASK_CLASSES);
                    if (self.ask_present[a] != 0) {
                        const old_cls = self.ask_class[a];
                        if (old_cls != new_cls) {
                            const dd1 = dbsp.distinct_delta(self.class_counts[old_cls], -1);
                            self.class_counts[old_cls] = dbsp.zset_add(self.class_counts[old_cls], -1);
                            self.open_batches = dbsp.zset_add(self.open_batches, dd1);

                            const dd2 = dbsp.distinct_delta(self.class_counts[new_cls], 1);
                            self.class_counts[new_cls] = dbsp.zset_add(self.class_counts[new_cls], 1);
                            self.open_batches = dbsp.zset_add(self.open_batches, dd2);
                            self.ask_class[a] = new_cls;
                        }
                    } else {
                        const dd = dbsp.distinct_delta(self.class_counts[new_cls], 1);
                        self.class_counts[new_cls] = dbsp.zset_add(self.class_counts[new_cls], 1);
                        self.open_batches = dbsp.zset_add(self.open_batches, dd);
                        self.ask_present[a] = 1;
                        self.ask_class[a] = new_cls;
                        self.cur_open_asks = dbsp.zset_add(self.cur_open_asks, 1);
                        if (self.cur_open_asks > self.peak_open_asks) self.peak_open_asks = self.cur_open_asks;
                        if (self.open_batches > self.peak_open_batches) self.peak_open_batches = self.open_batches;
                    }
                    u.new_present = 1;
                    u.new_val = new_cls;
                }
            },

            ATTR_JJ_CHANGE => {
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

            ATTR_BAZEL_ACTION => {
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

            ATTR_VARV_WORKER_ACT => {
                const w: usize = @intCast(d.entity % MAX_WORKERS);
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

            ATTR_J313_PCORE_PCT => {
                const w: usize = @intCast(d.entity % MAX_WORKERS);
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

        if (undo_out) |out| out.* = u;
    }

    /// Apply the exact DBSP inverse delta of `u` (stepping backward by 1 Datom).
    pub fn applyInverseUndo(self: *StromEngine, u: *const UndoEntry) void {
        if (u.op == .keyframe or u.op == .tombstone) return;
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
            .ask_class = self.ask_class,
            .ask_present = self.ask_present,
            .class_counts = self.class_counts,
            .open_batches = self.open_batches,
            .jj_active = self.jj_active,
            .action_change = self.action_change,
            .action_present = self.action_present,
            .worker_action = self.worker_action,
            .worker_present = self.worker_present,
            .worker_pcore = self.worker_pcore,
            .tombstone_win_mask = self.tombstone_win_mask,
        };
    }

    pub fn restoreKeyframe(self: *StromEngine, kf: *const KeyframeSnapshot, global_tombstone_mask: u64) void {
        self.win_ws = kf.win_ws;
        self.win_present = kf.win_present;
        self.win_focus = kf.win_focus;
        self.ws_layout = kf.ws_layout;
        self.ws_present = kf.ws_present;
        self.soc_temp = kf.soc_temp;
        self.psi_ms = kf.psi_ms;
        self.thermal_hot = kf.thermal_hot;
        self.ask_class = kf.ask_class;
        self.ask_present = kf.ask_present;
        self.jj_active = kf.jj_active;
        self.action_change = kf.action_change;
        self.action_present = kf.action_present;
        self.worker_action = kf.worker_action;
        self.worker_present = kf.worker_present;
        self.worker_pcore = kf.worker_pcore;
        self.tombstone_win_mask = global_tombstone_mask;
        // Enforce monotonic privacy tombstone erasure across historical keyframes
        for (0..MAX_WINDOWS) |w| {
            if ((global_tombstone_mask & (@as(u64, 1) << @intCast(w))) != 0) {
                self.win_present[w] = 0;
                self.win_focus[w] = 0;
            }
        }
        self.rebuildDerivedFromBase();
    }

    /// Deterministic FNV-1a 64-bit hash over ALL materialized standing view outputs (A, B, C).
    pub fn viewStateHash(self: *const StromEngine) u64 {
        var h: u64 = 0xcbf29ce484222325;
        h = fnvMix(h, @bitCast(self.join_live_rows));
        h = fnvMix(h, @bitCast(self.join_focused_hot_rows));
        h = fnvMix(h, @bitCast(self.thermal_hot));
        for (self.join_by_layout) |v| h = fnvMix(h, @bitCast(v));
        for (self.join_hot_by_layout) |v| h = fnvMix(h, @bitCast(v));
        for (self.class_counts) |v| h = fnvMix(h, @bitCast(v));
        h = fnvMix(h, @bitCast(self.open_batches));
        h = fnvMix(h, @bitCast(self.cur_open_asks));
        h = fnvMix(h, @bitCast(self.hog_total_support));
        h = fnvMix(h, @bitCast(self.thermal_throttle_support));
        h = fnvMix(h, @bitCast(self.thermal_throttle_believed));
        return h;
    }

    /// Differential oracle check: recompute all 3 derived views from scratch over
    /// base tables and verify 100% bit-exact agreement with incrementally maintained state.
    pub fn verifyDifferentialOracle(self: *const StromEngine) bool {
        var oracle = self.*;
        oracle.rebuildDerivedFromBase();
        return self.join_live_rows == oracle.join_live_rows and
            self.join_focused_hot_rows == oracle.join_focused_hot_rows and
            std.mem.eql(i64, &self.join_by_layout, &oracle.join_by_layout) and
            std.mem.eql(i64, &self.join_hot_by_layout, &oracle.join_hot_by_layout) and
            std.mem.eql(i64, &self.class_counts, &oracle.class_counts) and
            self.open_batches == oracle.open_batches and
            self.cur_open_asks == oracle.cur_open_asks and
            self.hog_total_support == oracle.hog_total_support and
            self.thermal_throttle_support == oracle.thermal_throttle_support and
            self.thermal_throttle_believed == oracle.thermal_throttle_believed;
    }
};

// ============================================================================
// 7. Synthetic Workload Generator (200,000 Realistic Multi-Producer Datoms)
// ============================================================================

fn generateWorkload(datoms: []Datom) void {
    var rng = SplitMix64{ .state = 0x5752_4F4D_2026_0004 };
    var tx_ns: i64 = 1_760_000_000_000_000_000;
    var seq: u64 = 1;

    // Seed initial workspaces [0..7], 64 agent asks (proving 64 -> 6 compression),
    // and causal TMS chain entities in the first 100 datoms.
    var idx: usize = 0;
    for (0..MAX_WORKSPACES) |ws| {
        datoms[idx] = .{
            .tx_ns = tx_ns,
            .tx_seq = seq,
            .entity = ws,
            .val_raw = ws % MAX_LAYOUTS,
            .attr_id = ATTR_SEGEL_WS_LAYOUT,
            .val_len = 0,
            .val_kind = .snabb_imm,
            .op = .assert,
            .producer = @intFromEnum(Producer.segel),
            .flags = 0,
        };
        idx += 1;
        seq += 1;
        tx_ns += 1000;
    }
    // Open all 64 worker asks into 6 equivalence classes right away
    for (0..MAX_ASKS) |ask| {
        datoms[idx] = .{
            .tx_ns = tx_ns,
            .tx_seq = seq,
            .entity = ask,
            .val_raw = ask % MAX_ASK_CLASSES,
            .attr_id = ATTR_VARV_ASK_CLASS,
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

    // Fill remaining stream up to TOTAL_DATOMS with realistic OS event mix:
    //   35% obs thermal/PSI telemetry (high-churn sliding-window compaction!)
    //   25% segel window moves / focus / workspace layout mutations
    //   20% varv agent ask opens / re-classifications / batch resolutions
    //   20% Radul-Sussman TMS causal chain events (jj -> bazel -> worker -> j313 pcore)
    while (idx < datoms.len) : ({
        idx += 1;
        seq += 1;
        tx_ns += 50_000; // 50 us spacing
    }) {
        // Periodic keyframe marker at epoch boundaries
        if (idx % (BATCHES_PER_EPOCH * BATCH_SIZE) == 0) {
            datoms[idx] = .{
                .tx_ns = tx_ns,
                .tx_seq = seq,
                .entity = 0,
                .val_raw = idx / (BATCHES_PER_EPOCH * BATCH_SIZE),
                .attr_id = ATTR_KEYFRAME_MARK,
                .val_len = 0,
                .val_kind = .snabb_imm,
                .op = .keyframe,
                .producer = @intFromEnum(Producer.factd),
                .flags = 0,
            };
            continue;
        }

        const r = rng.range(100);
        if (r < 25) {
            // obs soc temp oscillating between 48C and 94C (triggers thermal transitions)
            const temp = 480 + rng.range(460);
            datoms[idx] = .{
                .tx_ns = tx_ns,
                .tx_seq = seq,
                .entity = 1,
                .val_raw = temp,
                .attr_id = ATTR_OBS_SOC_TEMP,
                .val_len = 0,
                .val_kind = .snabb_imm,
                .op = .assert,
                .producer = @intFromEnum(Producer.obs),
                .flags = 0,
            };
        } else if (r < 35) {
            // obs memory PSI some_ms [0..35]
            datoms[idx] = .{
                .tx_ns = tx_ns,
                .tx_seq = seq,
                .entity = 1,
                .val_raw = rng.range(36),
                .attr_id = ATTR_OBS_PSI_SOME,
                .val_len = 0,
                .val_kind = .snabb_imm,
                .op = .assert,
                .producer = @intFromEnum(Producer.obs),
                .flags = 0,
            };
        } else if (r < 48) {
            // segel window workspace assignment / close
            const w = rng.range(MAX_WINDOWS);
            const is_ret = rng.range(10) == 0;
            datoms[idx] = .{
                .tx_ns = tx_ns,
                .tx_seq = seq,
                .entity = w,
                .val_raw = rng.range(MAX_WORKSPACES),
                .attr_id = ATTR_SEGEL_WIN_WS,
                .val_len = 0,
                .val_kind = .snabb_imm,
                .op = if (is_ret) .retract else .assert,
                .producer = @intFromEnum(Producer.segel),
                .flags = 0,
            };
        } else if (r < 56) {
            // segel window focus toggle
            datoms[idx] = .{
                .tx_ns = tx_ns,
                .tx_seq = seq,
                .entity = rng.range(MAX_WINDOWS),
                .val_raw = rng.range(2),
                .attr_id = ATTR_SEGEL_WIN_FOCUS,
                .val_len = 0,
                .val_kind = .snabb_imm,
                .op = .assert,
                .producer = @intFromEnum(Producer.segel),
                .flags = 0,
            };
        } else if (r < 60) {
            // segel workspace layout change
            datoms[idx] = .{
                .tx_ns = tx_ns,
                .tx_seq = seq,
                .entity = rng.range(MAX_WORKSPACES),
                .val_raw = rng.range(MAX_LAYOUTS),
                .attr_id = ATTR_SEGEL_WS_LAYOUT,
                .val_len = 0,
                .val_kind = .snabb_imm,
                .op = .assert,
                .producer = @intFromEnum(Producer.segel),
                .flags = 0,
            };
        } else if (r < 80) {
            // varv ask open / retract across 64 concurrent agent asks
            const ask = rng.range(MAX_ASKS);
            const is_ret = rng.range(3) == 0;
            datoms[idx] = .{
                .tx_ns = tx_ns,
                .tx_seq = seq,
                .entity = ask,
                .val_raw = rng.range(MAX_ASK_CLASSES),
                .attr_id = ATTR_VARV_ASK_CLASS,
                .val_len = 0,
                .val_kind = .snabb_imm,
                .op = if (is_ret) .retract else .assert,
                .producer = @intFromEnum(Producer.varv),
                .flags = 0,
            };
        } else if (r < 85) {
            // TMS: jj_change assert / retract
            const c = rng.range(MAX_CHANGES);
            const is_ret = rng.range(4) == 0;
            datoms[idx] = .{
                .tx_ns = tx_ns,
                .tx_seq = seq,
                .entity = c,
                .val_raw = 1,
                .attr_id = ATTR_JJ_CHANGE,
                .val_len = 0,
                .val_kind = .snabb_imm,
                .op = if (is_ret) .retract else .assert,
                .producer = @intFromEnum(Producer.varv),
                .flags = 0,
            };
        } else if (r < 90) {
            // TMS: bazel_action -> jj_change
            const a = rng.range(MAX_ACTIONS);
            const is_ret = rng.range(4) == 0;
            datoms[idx] = .{
                .tx_ns = tx_ns,
                .tx_seq = seq,
                .entity = a,
                .val_raw = rng.range(MAX_CHANGES),
                .attr_id = ATTR_BAZEL_ACTION,
                .val_len = 0,
                .val_kind = .entity_ref,
                .op = if (is_ret) .retract else .assert,
                .producer = @intFromEnum(Producer.varv),
                .flags = 0,
            };
        } else if (r < 95) {
            // TMS: varv_worker -> bazel_action
            const w = rng.range(MAX_WORKERS);
            const is_ret = rng.range(4) == 0;
            datoms[idx] = .{
                .tx_ns = tx_ns,
                .tx_seq = seq,
                .entity = w,
                .val_raw = rng.range(MAX_ACTIONS),
                .attr_id = ATTR_VARV_WORKER_ACT,
                .val_len = 0,
                .val_kind = .entity_ref,
                .op = if (is_ret) .retract else .assert,
                .producer = @intFromEnum(Producer.varv),
                .flags = 0,
            };
        } else {
            // TMS: obs j313 P-core hogging pct [10..260]
            datoms[idx] = .{
                .tx_ns = tx_ns,
                .tx_seq = seq,
                .entity = rng.range(MAX_WORKERS),
                .val_raw = 10 + rng.range(250),
                .attr_id = ATTR_J313_PCORE_PCT,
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
// 8. Standalone Radul-Sussman TMS Multi-Cause & Auto-Retraction Scenario Test
// ============================================================================

fn runTmsScenarioVerification() bool {
    var eng = StromEngine.init();
    var tx: u64 = 1;
    const emit = struct {
        fn go(e: *StromEngine, t: *u64, ent: u64, attr: u32, val: u64, op: OpKind) void {
            const d = Datom{
                .tx_ns = @intCast(t.* * 1000),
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

    // Build causal chain #1: jj_change(7) -> bazel_action(3) -> varv_worker(2) -> pcore_hog(185%)
    emit(&eng, &tx, 7, ATTR_JJ_CHANGE, 1, .assert);
    emit(&eng, &tx, 3, ATTR_BAZEL_ACTION, 7, .assert);
    emit(&eng, &tx, 2, ATTR_VARV_WORKER_ACT, 3, .assert);
    emit(&eng, &tx, 2, ATTR_J313_PCORE_PCT, 185, .assert);

    // Build causal chain #2 (redundant cause): jj_change(9) -> bazel_action(5) -> varv_worker(4) -> pcore_hog(140%)
    emit(&eng, &tx, 9, ATTR_JJ_CHANGE, 1, .assert);
    emit(&eng, &tx, 5, ATTR_BAZEL_ACTION, 9, .assert);
    emit(&eng, &tx, 4, ATTR_VARV_WORKER_ACT, 5, .assert);
    emit(&eng, &tx, 4, ATTR_J313_PCORE_PCT, 140, .assert);

    // Before SoC hits 85C, thermal_throttle must NOT be believed
    emit(&eng, &tx, 1, ATTR_OBS_SOC_TEMP, 720, .assert);
    if (eng.thermal_throttle_believed != 0) return false;

    // SoC spikes to 89.5C -> thermal_throttle activates with 2 active justifications!
    emit(&eng, &tx, 1, ATTR_OBS_SOC_TEMP, 895, .assert);
    const t1 = eng.traceThermalProvenance();
    if (!t1.active or t1.active_hog_count != 2 or t1.worker_id != 2 or t1.action_id != 3 or t1.change_id != 7) {
        return false;
    }

    // Retract root cause #1 (jj_change 7 lands!): TMS must KEEP thermal_throttle believed
    // because redundant chain #2 is still active, and provenance must shift to worker 4 -> action 5 -> change 9!
    emit(&eng, &tx, 7, ATTR_JJ_CHANGE, 0, .retract);
    const t2 = eng.traceThermalProvenance();
    if (!t2.active or t2.active_hog_count != 1 or t2.worker_id != 4 or t2.action_id != 5 or t2.change_id != 9) {
        return false;
    }

    // Retract root cause #2 (jj_change 9 lands!): TMS must AUTOMATICALLY RETRACT thermal_throttle!
    emit(&eng, &tx, 9, ATTR_JJ_CHANGE, 0, .retract);
    const t3 = eng.traceThermalProvenance();
    if (t3.active or eng.thermal_throttle_believed != 0 or eng.thermal_throttle_support != 0) {
        return false;
    }

    return eng.verifyDifferentialOracle();
}

// ============================================================================
// 8b. Benchmark B: Scale-Out Hash-Indexed Z-Set Join (16,384 Entities, L2-Resident)
//     & virke.facts FORMAT_VERSION_V2 SoA Columnar SIMD Scan Bootstrap
// ============================================================================

const HASH_CAP: usize = 32768; // power-of-2 open-addressing table (> 2x load margin for 16k keys)
const HASH_MASK: usize = HASH_CAP - 1;
const SCALE_ENTITIES: usize = 16384;
const SCALE_GROUPS: usize = 1024;

const HashZEntry = struct {
    key: u64 = 0, // 0 = empty slot
    val: u32 = 0,
    weight: i32 = 0,
};

const ScaleOutResult = struct {
    throughput_dps: f64,
    p50_us: f64,
    p99_us: f64,
    p999_us: f64,
    max_us: f64,
    live_entities: i64,
    live_join_rows: i64,
    active_groups: i64,
    table_bytes: usize,
    oracle_ok: bool,
};

fn hash64(x: u64) usize {
    var k = x;
    k ^= k >> 33;
    k *%= 0xff51afd7ed558ccd;
    k ^= k >> 33;
    k *%= 0xc4ceb9fe1a85ec53;
    k ^= k >> 33;
    return @intCast(k & HASH_MASK);
}

fn runScaleOutHashJoinBench(alloc: Allocator) !ScaleOutResult {
    const left_tbl = try alloc.alloc(HashZEntry, HASH_CAP);
    defer alloc.free(left_tbl);
    @memset(left_tbl, .{});

    const right_group_active = try alloc.alloc(i64, SCALE_GROUPS);
    defer alloc.free(right_group_active);
    const group_counts = try alloc.alloc(i64, SCALE_GROUPS);
    defer alloc.free(group_counts);
    @memset(group_counts, 0);

    // Activate 75% of the 1,024 right-side dimension groups
    for (0..SCALE_GROUPS) |g| {
        right_group_active[g] = if ((g & 3) != 3) 1 else 0;
    }

    const batch_ns = try alloc.alloc(u64, NUM_BATCHES);
    defer alloc.free(batch_ns);

    // Pre-generate 200,000 scale-out entity deltas across 16,384 unique 64-bit entity IDs
    const ops = try alloc.alloc(struct { key: u64, grp: u32, retract: bool }, TOTAL_DATOMS);
    defer alloc.free(ops);
    var rng = SplitMix64{ .state = 0x5CA1_E007_2026_0004 };
    for (0..TOTAL_DATOMS) |i| {
        const eid = (rng.range(SCALE_ENTITIES) + 1) *% 0x9e3779b97f4a7c15;
        ops[i] = .{
            .key = if (eid == 0) 1 else eid,
            .grp = @intCast(rng.range(SCALE_GROUPS)),
            .retract = rng.range(5) == 0,
        };
    }

    var live_entities: i64 = 0;
    var live_join_rows: i64 = 0;
    var active_groups: i64 = 0;

    const t0 = nowNs();
    for (0..NUM_BATCHES) |b| {
        const base = b * BATCH_SIZE;
        const tb0 = nowNs();
        for (0..BATCH_SIZE) |j| {
            const ev = ops[base + j];
            var idx = hash64(ev.key);
            while (true) : (idx = (idx + 1) & HASH_MASK) {
                const slot = &left_tbl[idx];
                if (slot.key == 0) {
                    if (!ev.retract) {
                        slot.key = ev.key;
                        slot.val = ev.grp;
                        slot.weight = 1;
                        live_entities = dbsp.zset_add(live_entities, 1);
                        const dd = dbsp.distinct_delta(group_counts[ev.grp], 1);
                        group_counts[ev.grp] = dbsp.zset_add(group_counts[ev.grp], 1);
                        active_groups = dbsp.zset_add(active_groups, dd);
                        const jd: i64 = @intCast(dbsp.dbsp_bilinear_delta(0, 1, @intCast(right_group_active[ev.grp]), 0));
                        live_join_rows = dbsp.zset_add(live_join_rows, jd);
                    }
                    break;
                } else if (slot.key == ev.key) {
                    if (ev.retract) {
                        if (slot.weight > 0) {
                            const old_g = slot.val;
                            slot.weight = 0;
                            live_entities = dbsp.zset_add(live_entities, -1);
                            const dd = dbsp.distinct_delta(group_counts[old_g], -1);
                            group_counts[old_g] = dbsp.zset_add(group_counts[old_g], -1);
                            active_groups = dbsp.zset_add(active_groups, dd);
                            const jd: i64 = @intCast(dbsp.dbsp_bilinear_delta(1, -1, @intCast(right_group_active[old_g]), 0));
                            live_join_rows = dbsp.zset_add(live_join_rows, jd);
                        }
                    } else {
                        if (slot.weight == 0) {
                            slot.val = ev.grp;
                            slot.weight = 1;
                            live_entities = dbsp.zset_add(live_entities, 1);
                            const dd = dbsp.distinct_delta(group_counts[ev.grp], 1);
                            group_counts[ev.grp] = dbsp.zset_add(group_counts[ev.grp], 1);
                            active_groups = dbsp.zset_add(active_groups, dd);
                            const jd: i64 = @intCast(dbsp.dbsp_bilinear_delta(0, 1, @intCast(right_group_active[ev.grp]), 0));
                            live_join_rows = dbsp.zset_add(live_join_rows, jd);
                        } else if (slot.val != ev.grp) {
                            const old_g = slot.val;
                            const dd1 = dbsp.distinct_delta(group_counts[old_g], -1);
                            group_counts[old_g] = dbsp.zset_add(group_counts[old_g], -1);
                            active_groups = dbsp.zset_add(active_groups, dd1);
                            const jd1: i64 = @intCast(dbsp.dbsp_bilinear_delta(1, -1, @intCast(right_group_active[old_g]), 0));
                            live_join_rows = dbsp.zset_add(live_join_rows, jd1);

                            slot.val = ev.grp;
                            const dd2 = dbsp.distinct_delta(group_counts[ev.grp], 1);
                            group_counts[ev.grp] = dbsp.zset_add(group_counts[ev.grp], 1);
                            active_groups = dbsp.zset_add(active_groups, dd2);
                            const jd2: i64 = @intCast(dbsp.dbsp_bilinear_delta(0, 1, @intCast(right_group_active[ev.grp]), 0));
                            live_join_rows = dbsp.zset_add(live_join_rows, jd2);
                        }
                    }
                    break;
                }
            }
        }
        batch_ns[b] = nowNs() - tb0;
    }
    const elapsed_ns = nowNs() - t0;

    // Differential oracle check over full 32,768-slot hash table
    var ref_entities: i64 = 0;
    var ref_join: i64 = 0;
    var ref_grp: [SCALE_GROUPS]i64 = @splat(0);
    for (left_tbl) |slot| {
        if (slot.key != 0 and slot.weight > 0) {
            ref_entities += 1;
            ref_grp[slot.val] += 1;
            if (right_group_active[slot.val] > 0) ref_join += 1;
        }
    }
    var ref_active_groups: i64 = 0;
    for (ref_grp) |c| {
        if (c > 0) ref_active_groups += 1;
    }
    const oracle_ok = (ref_entities == live_entities) and (ref_join == live_join_rows) and (ref_active_groups == active_groups);

    std.mem.sort(u64, batch_ns, {}, std.sort.asc(u64));
    return .{
        .throughput_dps = (@as(f64, @floatFromInt(TOTAL_DATOMS)) * 1_000_000_000.0) / @as(f64, @floatFromInt(elapsed_ns)),
        .p50_us = @as(f64, @floatFromInt(percentile(batch_ns, 50, 100))) / 1000.0,
        .p99_us = @as(f64, @floatFromInt(percentile(batch_ns, 99, 100))) / 1000.0,
        .p999_us = @as(f64, @floatFromInt(percentile(batch_ns, 999, 1000))) / 1000.0,
        .max_us = @as(f64, @floatFromInt(batch_ns[batch_ns.len - 1])) / 1000.0,
        .live_entities = live_entities,
        .live_join_rows = live_join_rows,
        .active_groups = active_groups,
        .table_bytes = HASH_CAP * @sizeOf(HashZEntry) + SCALE_GROUPS * @sizeOf(i64) * 2,
        .oracle_ok = oracle_ok,
    };
}

/// Benchmarks cold bootstrap filtering over virke.facts FORMAT_VERSION_V2 16 KB page-aligned
/// SoA columns using exact 16-lane NEON/SIMD blockMask (format.zig:286).
fn runSoaSimdBootstrapBench(alloc: Allocator, datoms: []const Datom) !struct { elapsed_us: f64, matched: u64, dps: f64 } {
    const n = datoms.len;
    const attr_col = try alloc.alignedAlloc(u32, .fromByteUnits(PAGE_SIZE), n);
    defer alloc.free(attr_col);
    const kop_col = try alloc.alignedAlloc(u32, .fromByteUnits(PAGE_SIZE), n);
    defer alloc.free(kop_col);
    const val_col = try alloc.alignedAlloc(u64, .fromByteUnits(PAGE_SIZE), n);
    defer alloc.free(val_col);

    for (datoms, 0..) |d, i| {
        attr_col[i] = d.attr_id;
        kop_col[i] = @as(u32, @intFromEnum(d.val_kind)) |
            (@as(u32, @intFromEnum(d.op)) << 8) |
            (@as(u32, d.producer) << 16);
        val_col[i] = d.val_raw;
    }

    const Block = @Vector(16, u32);
    const op_mask: Block = @splat(0xff00);
    const tomb_bits: Block = @splat(@as(u32, @intFromEnum(OpKind.tombstone)) << 8);
    const target_attr: Block = @splat(ATTR_OBS_SOC_TEMP);

    var matched: u64 = 0;
    var temp_sum: u64 = 0;
    const t0 = nowNs();
    var i: usize = 0;
    while (i + 16 <= n) : (i += 16) {
        const kops: Block = kop_col[i..][0..16].*;
        const attrs: Block = attr_col[i..][0..16].*;
        const live_m: u16 = ~@as(u16, @bitCast((kops & op_mask) == tomb_bits));
        const attr_m: u16 = @bitCast(attrs == target_attr);
        var m: u16 = live_m & attr_m;
        while (m != 0) {
            const lane = @ctz(m);
            temp_sum +%= val_col[i + lane];
            matched += 1;
            m &= m - 1;
        }
    }
    const elapsed_ns = nowNs() - t0;
    std.mem.doNotOptimizeAway(temp_sum);
    return .{
        .elapsed_us = @as(f64, @floatFromInt(elapsed_ns)) / 1000.0,
        .matched = matched,
        .dps = (@as(f64, @floatFromInt(n)) * 1_000_000_000.0) / @as(f64, @floatFromInt(@max(elapsed_ns, 1))),
    };
}

// ============================================================================
// 9. Percentile Helper & Main Benchmark Driver
// ============================================================================

fn percentile(sorted: []const u64, num: usize, den: usize) u64 {
    if (sorted.len == 0) return 0;
    const idx = @min(sorted.len - 1, (sorted.len * num) / den);
    return sorted[idx];
}

pub fn main() !void {
    const pinned = pinToCpu(4);
    const cpu_now = currentCpu();

    print("=== STRÖM (Project 4) DBSP + Radul-Sussman TMS Benchmark ===\n", .{});
    print("CPU affinity: pinned_cpu4={} active_cpu={} datom_bytes={} page_bytes={}\n", .{
        pinned, cpu_now, @sizeOf(Datom), PAGE_SIZE,
    });

    // Separate allocator for harness buffers vs engine working set
    var harness_alloc = std.heap.page_allocator;
    var engine_tracker = TrackingAllocator{ .parent = std.heap.page_allocator };
    const eng_alloc = engine_tracker.allocator();

    // Allocate 16 KB page-aligned segment buffer for the 200,000-Datom workload
    const raw_datoms = try harness_alloc.alignedAlloc(Datom, .fromByteUnits(PAGE_SIZE), TOTAL_DATOMS);
    defer harness_alloc.free(raw_datoms);
    generateWorkload(raw_datoms);

    // Allocate Undo journal + 101 Keyframe snapshots (epochs 0..100) + batch latency array
    const undo_log = try harness_alloc.alloc(UndoEntry, TOTAL_DATOMS);
    defer harness_alloc.free(undo_log);
    const keyframes = try harness_alloc.alloc(KeyframeSnapshot, NUM_EPOCHS + 1);
    defer harness_alloc.free(keyframes);
    var epoch_hashes: [NUM_EPOCHS + 1]u64 = @splat(0);

    const batch_lat_ns = try harness_alloc.alloc(u64, NUM_BATCHES);
    defer harness_alloc.free(batch_lat_ns);

    // 1. Verify Radul-Sussman TMS multi-cause provenance & auto-retraction scenario
    const tms_ok = runTmsScenarioVerification();
    print("[CHECK] Radul-Sussman TMS causal provenance + multi-cause auto-retraction: {s}\n", .{
        if (tms_ok) "PASS" else "FAIL",
    });
    if (!tms_ok) return error.TmsScenarioFailed;

    // 2. Allocate STRÖM Engine inside its dedicated TrackingAllocator
    const eng = try eng_alloc.create(StromEngine);
    defer eng_alloc.destroy(eng);
    eng.* = StromEngine.init();

    const eng_bytes_init = engine_tracker.live;
    const mem_start = readProcMem();

    // Epoch 0 snapshot (before any datoms)
    keyframes[0] = eng.captureKeyframe(0);
    epoch_hashes[0] = eng.viewStateHash();

    // 3. Timed 200,000-Datom Ingestion Across All 3 Simultaneous Standing Views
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
            const idx = base + j;
            eng.ingestDatom(&raw_datoms[idx], &undo_log[idx], true);
        }
        const tb1 = nowNs();
        batch_lat_ns[b] = tb1 - tb0;

        if ((b + 1) % BATCHES_PER_EPOCH == 0) {
            const ep = (b + 1) / BATCHES_PER_EPOCH;
            keyframes[ep] = eng.captureKeyframe(@intCast(base + BATCH_SIZE));
            epoch_hashes[ep] = eng.viewStateHash();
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
    const t_ingest_end = nowNs();
    const total_ingest_ns = t_ingest_end - t_ingest_start;
    const eng_bytes_100 = engine_tracker.live;
    const mem_after_200k = readProcMem();

    // Verify Differential Oracle at end of 200,000-Datom stream
    const oracle_ok = eng.verifyDifferentialOracle();
    print("[CHECK] Differential oracle (incremental DBSP+TMS == from-scratch recompute): {s}\n", .{
        if (oracle_ok) "PASS" else "FAIL",
    });
    if (!oracle_ok) return error.OracleMismatch;

    // Sort batch latencies to compute p50, p95, p99, p99.9, max
    std.mem.sort(u64, batch_lat_ns, {}, std.sort.asc(u64));
    const p50_ns = percentile(batch_lat_ns, 50, 100);
    const p95_ns = percentile(batch_lat_ns, 95, 100);
    const p99_ns = percentile(batch_lat_ns, 99, 100);
    const p999_ns = percentile(batch_lat_ns, 999, 1000);
    const max_ns = batch_lat_ns[batch_lat_ns.len - 1];

    const throughput_dps: f64 = (@as(f64, @floatFromInt(TOTAL_DATOMS)) * 1_000_000_000.0) / @as(f64, @floatFromInt(total_ingest_ns));

    print("\n--- Ingestion Throughput & Latency (200,000 Datoms, 10,000 x 20-Datom batches, CPU {d}) ---\n", .{currentCpu()});
    print("Total elapsed:     {d:.3} ms\n", .{@as(f64, @floatFromInt(total_ingest_ns)) / 1_000_000.0});
    print("Throughput:        {d:.0} Datoms/sec ({d:.2} M Datoms/sec)\n", .{ throughput_dps, throughput_dps / 1_000_000.0 });
    print("Batch p50 latency: {d:.3} us ({d} ns)\n", .{ @as(f64, @floatFromInt(p50_ns)) / 1000.0, p50_ns });
    print("Batch p95 latency: {d:.3} us ({d} ns)\n", .{ @as(f64, @floatFromInt(p95_ns)) / 1000.0, p95_ns });
    print("Batch p99 latency: {d:.3} us ({d} ns)\n", .{ @as(f64, @floatFromInt(p99_ns)) / 1000.0, p99_ns });
    print("Batch p99.9 lat:   {d:.3} us ({d} ns)\n", .{ @as(f64, @floatFromInt(p999_ns)) / 1000.0, p999_ns });
    print("Batch max latency: {d:.3} us ({d} ns)\n", .{ @as(f64, @floatFromInt(max_ns)) / 1000.0, max_ns });

    print("\n--- Standing Views Summary ---\n", .{});
    print("View A (segel ⋈ ws ⋈ thermal): live_join_rows={d} focused_hot={d} join_deltas={d} ring_live={d}/{d} ring_evicted={d} ring_bytes={d}\n", .{
        eng.join_live_rows,
        eng.join_focused_hot_rows,
        eng.join_delta_emits,
        eng.obs_ring_state.count,
        eng.obs_ring_state.cap,
        eng.obs_ring_state.total_evicted,
        dbsp.window_mem_bytes(&eng.obs_ring_state),
    });
    print("View B (varv Decision Compression): peak_open_asks={d} -> peak_decision_batches={d} (ratio={d:.2}x, cur_asks={d}, cur_batches={d})\n", .{
        eng.peak_open_asks,
        eng.peak_open_batches,
        @as(f64, @floatFromInt(eng.peak_open_asks)) / @as(f64, @floatFromInt(@max(eng.peak_open_batches, 1))),
        eng.cur_open_asks,
        eng.open_batches,
    });
    const prov = eng.traceThermalProvenance();
    print("View C (Radul-Sussman TMS): triggers={d} auto_retractions={d} tip_active={} tip_hogs={d} (chain: worker={d}->action={d}->jj_change={d})\n", .{
        eng.tms_triggers,
        eng.tms_auto_retractions,
        prov.active,
        prov.active_hog_count,
        prov.worker_id,
        prov.action_id,
        prov.change_id,
    });

    // 4. Time-Travel Scrub Benchmark across 100 Timestamps (Reverse + Forward + 100 Random Jumps)
    const tip_hash = eng.viewStateHash();
    var rev_lat_ns: [NUM_EPOCHS]u64 = undefined;
    var fwd_lat_ns: [NUM_EPOCHS]u64 = undefined;
    var rand_lat_ns: [NUM_EPOCHS]u64 = undefined;

    // 4a. Sequential Reverse Scrub: Epoch 100 -> 99 -> ... -> 0 using ONLY DBSP inverse deltas!
    var cursor: usize = TOTAL_DATOMS;
    for (0..NUM_EPOCHS) |step| {
        const target_ep = NUM_EPOCHS - 1 - step;
        const target_tx = target_ep * BATCHES_PER_EPOCH * BATCH_SIZE;
        const ts0 = nowNs();
        while (cursor > target_tx) {
            cursor -= 1;
            eng.applyInverseUndo(&undo_log[cursor]);
        }
        const ts1 = nowNs();
        rev_lat_ns[step] = ts1 - ts0;
        if (eng.viewStateHash() != epoch_hashes[target_ep]) {
            print("[FAIL] Reverse scrub hash mismatch at epoch {d}!\n", .{target_ep});
            return error.ReverseScrubMismatch;
        }
    }

    // 4b. Sequential Forward Scrub: Epoch 0 -> 1 -> ... -> 100 using forward deltas!
    for (0..NUM_EPOCHS) |step| {
        const target_ep = step + 1;
        const target_tx = target_ep * BATCHES_PER_EPOCH * BATCH_SIZE;
        const ts0 = nowNs();
        while (cursor < target_tx) {
            eng.ingestDatom(&raw_datoms[cursor], null, false);
            cursor += 1;
        }
        const ts1 = nowNs();
        fwd_lat_ns[step] = ts1 - ts0;
        if (eng.viewStateHash() != epoch_hashes[target_ep]) {
            print("[FAIL] Forward scrub hash mismatch at epoch {d}!\n", .{target_ep});
            return error.ForwardScrubMismatch;
        }
    }
    if (eng.viewStateHash() != tip_hash) return error.RoundTripHashMismatch;

    // 4c. 100 Random-Access Scrub Jumps across all timestamps [0..TOTAL_DATOMS]
    //     Uses nearest keyframe <= target + incremental forward deltas (or inverse deltas when closer!)
    var scrub_rng = SplitMix64{ .state = 0xCAFE_BABE_100 };
    for (0..NUM_EPOCHS) |i| {
        // Pick an arbitrary intra-epoch target timestamp AND verify against an epoch checkpoint jump
        const target_ep: usize = @intCast(scrub_rng.range(NUM_EPOCHS + 1));
        const intra_off: usize = if (target_ep == NUM_EPOCHS) 0 else @intCast(scrub_rng.range(BATCHES_PER_EPOCH * BATCH_SIZE));
        const target_tx = target_ep * BATCHES_PER_EPOCH * BATCH_SIZE + intra_off;

        const ts0 = nowNs();
        const dist_direct = if (target_tx >= cursor) target_tx - cursor else cursor - target_tx;
        const dist_from_kf = intra_off;
        if (dist_from_kf < dist_direct) {
            eng.restoreKeyframe(&keyframes[target_ep], eng.tombstone_win_mask);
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
                eng.applyInverseUndo(&undo_log[cursor]);
            }
        }
        const ts1 = nowNs();
        rand_lat_ns[i] = ts1 - ts0;

        // Also assert differential oracle holds after EVERY random jump
        if (!eng.verifyDifferentialOracle()) return error.RandomJumpOracleMismatch;
    }

    // Return to tip via keyframe[100] and verify exact equivalence
    eng.restoreKeyframe(&keyframes[NUM_EPOCHS], eng.tombstone_win_mask);
    if (eng.viewStateHash() != tip_hash) return error.KeyframeTipMismatch;

    // 4d. Privacy Tombstone Non-Resurrection Check
    const tomb_d = Datom{
        .tx_ns = 9_999_999_999_999,
        .tx_seq = 999_999,
        .entity = 5,
        .val_raw = 0,
        .attr_id = ATTR_SEGEL_WIN_WS,
        .val_len = 0,
        .val_kind = .snabb_imm,
        .op = .tombstone,
        .producer = @intFromEnum(Producer.factd),
        .flags = 0,
    };
    eng.ingestDatom(&tomb_d, null, false);
    eng.restoreKeyframe(&keyframes[50], eng.tombstone_win_mask);
    if (eng.win_present[5] != 0) return error.TombstoneResurrected;

    std.mem.sort(u64, &rev_lat_ns, {}, std.sort.asc(u64));
    std.mem.sort(u64, &fwd_lat_ns, {}, std.sort.asc(u64));
    std.mem.sort(u64, &rand_lat_ns, {}, std.sort.asc(u64));

    print("\n--- Time-Travel Scrub Across 100 Timestamps (60 fps budget = 16,667 us) ---\n", .{});
    print("[CHECK] 100-epoch reverse+forward bit-exact hash equivalence + privacy tombstone: PASS\n", .{});
    print("Reverse 1-epoch inverse-delta (2,000 datoms): p50={d:.2} us  p99={d:.2} us  max={d:.2} us\n", .{
        @as(f64, @floatFromInt(percentile(&rev_lat_ns, 50, 100))) / 1000.0,
        @as(f64, @floatFromInt(percentile(&rev_lat_ns, 99, 100))) / 1000.0,
        @as(f64, @floatFromInt(rev_lat_ns[NUM_EPOCHS - 1])) / 1000.0,
    });
    print("Forward 1-epoch delta (2,000 datoms):         p50={d:.2} us  p99={d:.2} us  max={d:.2} us\n", .{
        @as(f64, @floatFromInt(percentile(&fwd_lat_ns, 50, 100))) / 1000.0,
        @as(f64, @floatFromInt(percentile(&fwd_lat_ns, 99, 100))) / 1000.0,
        @as(f64, @floatFromInt(fwd_lat_ns[NUM_EPOCHS - 1])) / 1000.0,
    });
    print("Random-access jump (keyframe+delta, 100 ts):  p50={d:.2} us  p99={d:.2} us  max={d:.2} us\n", .{
        @as(f64, @floatFromInt(percentile(&rand_lat_ns, 50, 100))) / 1000.0,
        @as(f64, @floatFromInt(percentile(&rand_lat_ns, 99, 100))) / 1000.0,
        @as(f64, @floatFromInt(rand_lat_ns[NUM_EPOCHS - 1])) / 1000.0,
    });

    // 5. High-Churn Memory Bounding Soak: replay 1,000,000 more Datoms (5x stream) and check heap/RSS!
    for (0..5) |_| {
        for (raw_datoms) |*d| {
            eng.ingestDatom(d, null, true);
        }
    }
    const eng_bytes_1m = engine_tracker.live;
    const eng_peak_1m = engine_tracker.peak;
    const mem_after_1m = readProcMem();

    print("\n--- Bounded Memory Profile (Engine Heap + Kernel /proc/self/status RSS) ---\n", .{});
    print("Engine heap live bytes: init={d}  25%={d}  50%={d}  75%={d}  100%(200k)={d}  +1M_churn={d}  peak={d}  allocs={d}\n", .{
        eng_bytes_init, eng_bytes_25, eng_bytes_50, eng_bytes_75, eng_bytes_100, eng_bytes_1m, eng_peak_1m, engine_tracker.allocs,
    });
    print("Process VmRSS / VmHWM:  start={d} KB  25%={d} KB  50%={d} KB  75%={d} KB  200k={d} KB  +1M_churn={d} KB  VmHWM={d} KB\n", .{
        mem_start.vm_rss_kb, rss_25, rss_50, rss_75, mem_after_200k.vm_rss_kb, mem_after_1m.vm_rss_kb, mem_after_1m.vm_hwm_kb,
    });
    print("Ring eviction check:    pushed={d} == live({d}) + evicted({d}) -> {s}\n", .{
        eng.obs_ring_state.total_pushed,
        eng.obs_ring_state.count,
        eng.obs_ring_state.total_evicted,
        if (eng.obs_ring_state.total_pushed == @as(u64, eng.obs_ring_state.count) + eng.obs_ring_state.total_evicted and
            eng.obs_ring_state.count <= SLIDING_WIN_CAP and eng_bytes_1m == eng_bytes_init) "PASS (ZERO GROWTH)" else "FAIL",
    });
    if (eng_bytes_1m != eng_bytes_init) return error.MemoryNotBounded;

    // 6. Benchmark B: Scale-Out Dynamic Hash-Indexed Z-Set Join (16,384 Entities, L2-Resident)
    const scale = try runScaleOutHashJoinBench(harness_alloc);
    print("\n--- Benchmark B: Scale-Out Hash-Indexed Z-Set Join (16,384 entities, 32k slots, 200k Datoms) ---\n", .{});
    print("Table footprint:   {d} bytes ({d:.1} KB) | oracle={s}\n", .{
        scale.table_bytes,
        @as(f64, @floatFromInt(scale.table_bytes)) / 1024.0,
        if (scale.oracle_ok) "PASS" else "FAIL",
    });
    print("Throughput:        {d:.0} Datoms/sec ({d:.2} M Datoms/sec)\n", .{
        scale.throughput_dps, scale.throughput_dps / 1_000_000.0,
    });
    print("Batch latency:     p50={d:.3} us  p99={d:.3} us  p99.9={d:.3} us  max={d:.3} us\n", .{
        scale.p50_us, scale.p99_us, scale.p999_us, scale.max_us,
    });
    print("Final state:       live_entities={d} live_join_rows={d} active_groups={d}/{d}\n", .{
        scale.live_entities, scale.live_join_rows, scale.active_groups, SCALE_GROUPS,
    });
    if (!scale.oracle_ok) return error.ScaleOutOracleMismatch;

    // 7. Benchmark C: virke.facts FORMAT_VERSION_V2 SoA Columnar 16-Lane SIMD Bootstrap Scan
    const soa = try runSoaSimdBootstrapBench(harness_alloc, raw_datoms);
    print("\n--- Benchmark C: virke.facts v2 SoA Columnar 16-Lane SIMD Cold Bootstrap (200k Datoms) ---\n", .{});
    print("Scan elapsed:      {d:.2} us  | matched={d}  | scan_rate={d:.2} M Datoms/sec\n", .{
        soa.elapsed_us, soa.matched, soa.dps / 1_000_000.0,
    });
}
