//! Multi-slot ANE model manager with shared bootstrap/scratch BOs,
//! double-buffered ping-pong slab streaming backed by evictable .anep page
//! cache, overlapped background prefetch, and a hard pinned-memory budget.
//!
//! Static fixed tables, zero heap allocation in the daemon loop; all pages
//! belong to the kernel (DRM shmem BOs + evictable .anep mmap).
const std = @import("std");
const linux = std.os.linux;
const assert = std.debug.assert;
const cache = @import("cache.zig");
const drm = @import("drm.zig");
const governor = @import("governor.zig");
const pack = @import("pack.zig");
const proto = @import("proto.zig");
const proto2 = @import("proto2.zig");
const template = @import("template.zig");

pub const pack_threads = 4;
pub const max_slab_group = 64;
pub const default_max_pinned_bytes: u64 = 480 * 1024 * 1024;
/// Total pinned bytes allowed while a P0 slab-stream model is promoted to full
/// residency (eko's encoder is 1152 MiB); 0 always streams.
pub const default_resident_cap_bytes: u64 = 1536 * 1024 * 1024;

/// Which idle TTLs apply now: GovernorMachine's tier table scaled from the
/// P0 base (--idle-s), halved for P0 on battery and for P1-P3 on battery or heat.
pub const Ttl = struct {
    base_ns: u64,
    p0_halved: bool = false,
    tier_halved: bool = false,

    pub fn of(t: Ttl, p: proto2.Priority) u64 {
        return governor.core.idle_ttl_ns(@intFromEnum(p), @min(t.base_ns, governor.core.ttl_base_max_ns), t.p0_halved, t.tier_halved);
    }
};

pub const IdleEviction = struct { priority: proto2.Priority, ttl_ns: u64 };

/// Latest governor view of system memory, refreshed by the server before loads.
pub const Memory = struct {
    available_bytes: u64 = std.math.maxInt(u64),
    pressure: bool = false,
};

pub const Config = struct {
    slab_stream: bool = true,
    max_pinned_bytes: u64 = default_max_pinned_bytes,
    resident_cap_bytes: u64 = default_resident_cap_bytes,
    cache_dir: ?[]const u8 = null,
    cache_enabled: bool = true,
};

/// One client's I/O buffers (freed on release_model or disconnect).
pub const IoSet = struct {
    n_bufs: u16 = 0,
    bufs: [proto2.max_bufs_per_client]drm.Bo = @splat(.{}),
    imported: [proto2.max_bufs_per_client]bool = @splat(false),
    bytes_total: u64 = 0,

    pub fn freeAll(io: *IoSet, dev: drm.Device) void {
        for (io.bufs[0..io.n_bufs]) |*b| dev.boFree(b);
        io.* = .{};
    }
};

/// How many client buffer slots use each GEM handle. Importing a dma-buf the
/// device file already knows (sent twice, by two clients, or one of our own
/// buffers sent back) yields its existing handle, and one BO_FREE drops that
/// handle for every slot, after which the kernel may give the number to
/// another client's buffer.
pub const HandleRefs = struct {
    const Entry = struct { handle: u32 = 0, refs: u16 = 0 };
    /// One per slot, and one for a buffer about to replace a slot's.
    entries: [proto2.max_clients * proto2.max_bufs_per_client + 1]Entry = @splat(.{}),

    pub fn retain(h: *HandleRefs, handle: u32) void {
        assert(handle != 0);
        var free: ?*Entry = null;
        for (&h.entries) |*e| {
            if (e.refs == 0) {
                free = free orelse e;
            } else if (e.handle == handle) {
                e.refs += 1;
                return;
            }
        }
        free.?.* = .{ .handle = handle, .refs = 1 };
    }

    /// True when no slot uses the handle any more, so it must be freed.
    pub fn release(h: *HandleRefs, handle: u32) bool {
        for (&h.entries) |*e| {
            if (e.refs == 0 or e.handle != handle) continue;
            e.refs -= 1;
            return e.refs == 0;
        }
        unreachable;
    }
};

const ResidentProgram = struct {
    code: drm.Bo = .{},
    shape: template.Shape = .k1024_n1024,
};

const SlabSlot = struct {
    group: i32 = -1,
    bos: [max_slab_group]drm.Bo = @splat(.{}),
    maps: [max_slab_group][]align(drm.page) u8 = undefined,
    mapped_len: u16 = 0,
    written_shape: [max_slab_group]?template.Shape = @splat(null),
};

/// Where model files may live. Any same-UID client names the path to load, so
/// without this a sandboxed one could have the daemon read whatever the user can.
/// Paths are compared as the kernel resolved them, so a symlink counts as its target.
const Allowlist = struct {
    home: ?[]const u8 = null,
    /// ANE_ALLOW_DIR: one more directory, for isolated tests and probes.
    extra: ?[]const u8 = null,

    const store = "/gnu/store";
    const under_home = [_][]const u8{ ".local/share/eko", ".local/share/ane-models", probe_dir };

    fn fromEnv() Allowlist {
        return .{
            .home = if (std.c.getenv("HOME")) |h| std.mem.span(h) else null,
            .extra = if (std.c.getenv("ANE_ALLOW_DIR")) |d| std.mem.span(d) else null,
        };
    }

    fn admits(a: Allowlist, fd: linux.fd_t) bool {
        var buf: [linux.PATH_MAX]u8 = undefined;
        const file = resolvedPath(fd, &buf) orelse return false;
        if (inside(store, file)) return true;
        if (a.home) |home| for (under_home) |sub| {
            var dir_buf: [linux.PATH_MAX]u8 = undefined;
            const dir = std.fmt.bufPrintSentinel(&dir_buf, "{s}/{s}", .{ home, sub }, 0) catch continue;
            if (insideDir(dir, file)) return true;
        };
        if (a.extra) |extra| {
            var dir_buf: [linux.PATH_MAX]u8 = undefined;
            const dir = std.fmt.bufPrintSentinel(&dir_buf, "{s}", .{extra}, 0) catch return false;
            return insideDir(dir, file);
        }
        return false;
    }

    /// The directory may itself be a symlink, so it is resolved like the file.
    fn insideDir(dir: [:0]const u8, file: []const u8) bool {
        // A relative one would depend on where the daemon was started.
        if (!std.mem.startsWith(u8, dir, "/")) return false;
        const rc = linux.open(dir, .{ .PATH = true, .DIRECTORY = true, .CLOEXEC = true }, 0);
        if (linux.errno(rc) != .SUCCESS) return false;
        const fd: linux.fd_t = @intCast(rc);
        defer _ = linux.close(fd);
        var buf: [linux.PATH_MAX]u8 = undefined;
        return inside(resolvedPath(fd, &buf) orelse return false, file);
    }

    fn inside(dir: []const u8, file: []const u8) bool {
        return file.len > dir.len and std.mem.startsWith(u8, file, dir) and file[dir.len] == '/';
    }

    fn resolvedPath(fd: linux.fd_t, buf: []u8) ?[]const u8 {
        var link_buf: [32]u8 = undefined;
        const link = std.fmt.bufPrintSentinel(&link_buf, "/proc/self/fd/{d}", .{fd}, 0) catch unreachable;
        const n = linux.readlink(link, buf.ptr, buf.len);
        // A full buffer may be a cut-off path.
        if (linux.errno(n) != .SUCCESS or n == buf.len) return null;
        return buf[0..n];
    }
};

/// Under $HOME: where the probes write the models they load.
pub const probe_dir = ".cache/ane-d";

const MappedFile = struct {
    bytes: []align(std.heap.page_size_min) const u8 = &.{},
    valid: bool = false,

    fn open(path: [*:0]const u8, allowed: Allowlist) ?MappedFile {
        // Reject path traversal components ("..").
        const span = std.mem.span(path);
        if (span.len == 0) return null;
        var it = std.mem.splitScalar(u8, span, '/');
        while (it.next()) |comp| {
            if (std.mem.eql(u8, comp, "..")) return null;
        }
        // NONBLOCK: a FIFO without a writer would otherwise hang the daemon.
        const rc = linux.open(path, .{ .ACCMODE = .RDONLY, .CLOEXEC = true, .NONBLOCK = true }, 0);
        if (linux.errno(rc) != .SUCCESS) return null;
        const fd: linux.fd_t = @intCast(rc);
        defer _ = linux.close(fd);
        if (!allowed.admits(fd)) return null;
        var st: linux.Statx = undefined;
        if (linux.errno(linux.statx(fd, "", linux.AT.EMPTY_PATH, .{ .TYPE = true, .SIZE = true }, &st)) != .SUCCESS) return null;
        if ((st.mode & linux.S.IFMT) != linux.S.IFREG or st.size == 0) return null;
        const end: usize = @intCast(st.size);
        const p = linux.mmap(null, end, .{ .READ = true }, .{ .TYPE = .PRIVATE }, fd, 0);
        if (linux.errno(p) != .SUCCESS) return null;
        const ptr: [*]align(std.heap.page_size_min) const u8 = @ptrFromInt(p);
        return .{ .bytes = ptr[0..end], .valid = true };
    }

    fn close(f: *MappedFile) void {
        if (f.valid and f.bytes.len > 0) {
            _ = linux.munmap(f.bytes.ptr, f.bytes.len);
        }
        f.* = .{};
    }
};

pub const ModelSlot = struct {
    active: bool = false,
    id: u16 = 0,
    key: [proto2.key_bytes]u8 = @splat(0),
    priority: proto2.Priority = .realtime,
    residency: proto2.Residency = .resident,
    /// Requested slab_stream but loaded fully resident because memory was
    /// comfortable; evicted first when pressure or the pinned cap needs room.
    promoted: bool = false,
    refcount: u16 = 0,
    last_use_ns: u64 = 0,
    n_mats: u16 = 0,
    group_size: u16 = 0,
    n_groups: u16 = 0,
    pinned_bytes: u64 = 0,
    /// Full-resident programs (when residency != .slab_stream).
    programs: [proto2.max_mats_per_model]ResidentProgram = @splat(.{}),
    /// Double-buffered ping-pong slab ring (when residency == .slab_stream).
    slabs: [2]SlabSlot = .{ .{}, .{} },
    last_slab_used: u1 = 0,
    /// Matrix metadata kept for slab streaming and shape validation.
    mats: [proto2.max_mats_per_model]proto2.Mat = undefined,
    /// Evictable pre-packed .anep cache (page cache, 0 pinned bytes).
    anep: cache.MappedCache = .{},
    /// Fallback read-only source file mmap when .anep is unavailable.
    src_file: MappedFile = .{},
    /// Legacy ANE1 shared I/O buffers (only used by ANE1 clients).
    v1_io: IoSet = .{},

    fn isSlab(s: *const ModelSlot) bool {
        return s.residency == .slab_stream and s.group_size > 0;
    }

    fn groupLen(s: *const ModelSlot, group: u16) u16 {
        const start = @as(u32, group) * s.group_size;
        if (start >= s.n_mats) return 0;
        return @intCast(@min(@as(u32, s.group_size), @as(u32, s.n_mats) - start));
    }

    fn matShape(s: *const ModelSlot, mat_idx: u16) template.Shape {
        return @enumFromInt(s.mats[mat_idx].shape);
    }

    /// Fills `slabs[slot_idx]` with all matrices of `group`.
    fn fillSlabSlot(s: *ModelSlot, slot_idx: u1, group: u16) void {
        const slab = &s.slabs[slot_idx];
        const len = s.groupLen(group);
        const base_mat: u32 = @as(u32, group) * s.group_size;
        for (0..len) |j| {
            const mat_idx: usize = base_mat + j;
            const mat = s.mats[mat_idx];
            const shape: template.Shape = @enumFromInt(mat.shape);
            const t = template.get(shape);
            const dst = slab.maps[j];
            if (slab.written_shape[j] != shape) {
                @memcpy(dst[0..t.stream.len], t.stream);
                slab.written_shape[j] = shape;
            }
            const w_len: usize = @intCast(t.weightBytes());
            if (s.anep.valid) {
                const src_w = s.anep.matWeights(mat_idx, w_len);
                @memcpy(dst[t.stream.len..][0..w_len], src_w);
            } else {
                assert(s.src_file.valid);
                const src: pack.Source = .{
                    .kind = @enumFromInt(mat.kind),
                    .base = s.src_file.bytes.ptr + mat.offset,
                    .row_bytes = mat.row_bytes,
                    .col0 = mat.col0,
                };
                const w: [*]f16 = @ptrCast(@alignCast(dst.ptr + t.stream.len));
                const g = pack.Geometry.of(t.k, t.n);
                pack.packPlanes(g, src, w[0 .. @as(usize, t.k) * t.n], 0, g.groups);
            }
        }
        slab.group = @intCast(group);
    }

    fn freeAll(s: *ModelSlot, dev: drm.Device) void {
        if (s.isSlab()) {
            for (&s.slabs) |*slab| {
                for (0..slab.mapped_len) |j| {
                    drm.unmap(slab.maps[j]);
                    dev.boFree(&slab.bos[j]);
                }
                slab.* = .{};
            }
        } else {
            for (s.programs[0..s.n_mats]) |*p| dev.boFree(&p.code);
        }
        s.anep.close();
        s.src_file.close();
        s.v1_io.freeAll(dev);
        s.active = false;
        s.id = 0;
        s.key = @splat(0);
        s.refcount = 0;
        s.n_mats = 0;
        s.group_size = 0;
        s.n_groups = 0;
        s.pinned_bytes = 0;
    }
};

/// Single persistent background prefetcher thread for ping-pong slab rings.
/// Sleeps on a Linux futex when idle (zero wakeups, zero allocations).
const Prefetcher = struct {
    const State = enum(u32) { idle = 0, pending = 1, running = 2, stop = 3 };

    state: std.atomic.Value(u32) = .init(@intFromEnum(State.idle)),
    slot: ?*ModelSlot = null,
    slab_idx: u1 = 0,
    group: u16 = 0,
    thread: ?std.Thread = null,

    fn wake(addr: *const std.atomic.Value(u32)) void {
        _ = linux.futex_3arg(&addr.raw, .{ .cmd = .WAKE, .private = true }, 1);
    }

    fn waitEqual(addr: *const std.atomic.Value(u32), val: u32) void {
        while (addr.load(.acquire) == val) {
            _ = linux.futex_4arg(&addr.raw, .{ .cmd = .WAIT, .private = true }, val, null);
        }
    }

    fn start(p: *Prefetcher) void {
        if (p.thread != null) return;
        p.thread = std.Thread.spawn(.{ .stack_size = 1024 * 1024 }, worker, .{p}) catch null;
    }

    fn shutdown(p: *Prefetcher) void {
        if (p.thread) |th| {
            p.waitIdle();
            p.state.store(@intFromEnum(State.stop), .release);
            wake(&p.state);
            th.join();
            p.thread = null;
        }
    }

    fn worker(p: *Prefetcher) void {
        while (true) {
            waitEqual(&p.state, @intFromEnum(State.idle));
            const st: State = @enumFromInt(p.state.load(.acquire));
            if (st == .stop) return;
            if (st == .pending) {
                p.state.store(@intFromEnum(State.running), .release);
                if (p.slot) |s| s.fillSlabSlot(p.slab_idx, p.group);
                p.state.store(@intFromEnum(State.idle), .release);
                wake(&p.state);
            }
        }
    }

    fn isIdle(p: *const Prefetcher) bool {
        return p.state.load(.acquire) == @intFromEnum(State.idle);
    }

    fn isBusyOn(p: *const Prefetcher, s: *const ModelSlot, slab_idx: u1) bool {
        if (p.isIdle()) return false;
        return p.slot == s and p.slab_idx == slab_idx;
    }

    fn waitIdle(p: *Prefetcher) void {
        while (true) {
            const st = p.state.load(.acquire);
            if (st == @intFromEnum(State.idle) or st == @intFromEnum(State.stop)) return;
            _ = linux.futex_4arg(&p.state.raw, .{ .cmd = .WAIT, .private = true }, st, null);
        }
    }

    /// Enqueues a non-blocking prefetch if the worker is idle (and running).
    fn tryEnqueue(p: *Prefetcher, s: *ModelSlot, slab_idx: u1, group: u16) void {
        if (p.thread == null) return;
        if (!p.isIdle()) return;
        s.slabs[slab_idx].group = -1;
        p.slot = s;
        p.slab_idx = slab_idx;
        p.group = group;
        p.state.store(@intFromEnum(State.pending), .release);
        wake(&p.state);
    }
};

/// Shared device-wide BOs: one scratch tile (1 MiB) and up to 4 shared
/// bootstrap BOs (16 KiB each, 64 KiB total instead of 360 * 16 KiB = 5.6 MiB).
const SharedBos = struct {
    scratch: drm.Bo = .{},
    btsp: [template.all.len]drm.Bo = @splat(.{}),
    bytes_total: u64 = 0,

    fn ensureScratch(sb: *SharedBos, dev: drm.Device) !drm.Bo {
        if (sb.scratch.handle == 0) {
            sb.scratch = try dev.boInit(template.max_scratch);
            sb.bytes_total += sb.scratch.size;
        }
        return sb.scratch;
    }

    fn ensureBootstrap(sb: *SharedBos, dev: drm.Device, shape: template.Shape) !drm.Bo {
        const idx = @intFromEnum(shape);
        if (sb.btsp[idx].handle == 0) {
            const t = template.get(shape);
            var bo = try dev.boInit(t.td_size);
            errdefer dev.boFree(&bo);
            const m = try dev.map(bo);
            defer drm.unmap(m);
            var buf: [drm.page]u8 = undefined;
            template.writeBootstrap(t, &buf);
            @memcpy(m[0..t.td_size], buf[0..t.td_size]);
            sb.btsp[idx] = bo;
            sb.bytes_total += bo.size;
        }
        return sb.btsp[idx];
    }

    fn freeAll(sb: *SharedBos, dev: drm.Device) void {
        dev.boFree(&sb.scratch);
        for (&sb.btsp) |*b| dev.boFree(b);
        sb.bytes_total = 0;
    }
};

pub const Manager = struct {
    dev: drm.Device,
    cfg: Config,
    shared: SharedBos = .{},
    slots: [proto2.max_models]ModelSlot = @splat(.{}),
    next_model_id: u16 = 1,
    client_io_bytes: u64 = 0,
    io_refs: HandleRefs = .{},
    mem: Memory = .{},
    prefetcher: Prefetcher = .{},
    cache_dir_buf: [256]u8 = @splat(0),
    cache_dir_len: usize = 0,
    /// Temporary mappings used while packing a full-resident model.
    pack_maps: [proto2.max_mats_per_model][]align(drm.page) u8 = undefined,

    pub fn init(dev: drm.Device, cfg: Config) Manager {
        var m: Manager = .{ .dev = dev, .cfg = cfg };
        if (cfg.cache_enabled) {
            if (cache.resolveDir(cfg.cache_dir, &m.cache_dir_buf)) |dir| {
                m.cache_dir_len = dir.len;
            }
        }
        return m;
    }

    pub fn startPrefetcher(m: *Manager) void {
        m.prefetcher.start();
    }

    pub fn deinit(m: *Manager) void {
        m.prefetcher.shutdown();
        m.evictAll();
    }

    pub fn activeModelCount(m: *const Manager) u16 {
        var n: u16 = 0;
        for (&m.slots) |*s| if (s.active) {
            n += 1;
        };
        return n;
    }

    pub fn totalPinnedBytes(m: *const Manager) u64 {
        var total = m.shared.bytes_total + m.client_io_bytes;
        for (&m.slots) |*s| {
            if (s.active) total += s.pinned_bytes + s.v1_io.bytes_total;
        }
        return total;
    }

    fn releaseSharedIfEmpty(m: *Manager) void {
        if (m.activeModelCount() == 0) m.shared.freeAll(m.dev);
    }

    pub fn findById(m: *Manager, model_id: u16) ?*ModelSlot {
        if (model_id == 0) return null;
        for (&m.slots) |*s| {
            if (s.active and s.id == model_id) return s;
        }
        return null;
    }

    fn findByKey(m: *Manager, key: *const [proto2.key_bytes]u8) ?*ModelSlot {
        for (&m.slots) |*s| {
            if (s.active and std.mem.eql(u8, &s.key, key)) return s;
        }
        return null;
    }

    fn allocModelId(m: *Manager) u16 {
        while (true) {
            const id = m.next_model_id;
            m.next_model_id +%= 1;
            if (m.next_model_id == 0 or m.next_model_id == proto2.evict_all) m.next_model_id = 1;
            if (m.findById(id) == null) return id;
        }
    }

    fn evictSlot(m: *Manager, s: *ModelSlot) void {
        if (!s.active) return;
        m.prefetcher.waitIdle();
        s.freeAll(m.dev);
        m.releaseSharedIfEmpty();
    }

    pub fn evictModel(m: *Manager, model_id: u16) bool {
        const s = m.findById(model_id) orelse return false;
        m.evictSlot(s);
        return true;
    }

    pub fn evictAll(m: *Manager) void {
        m.prefetcher.waitIdle();
        for (&m.slots) |*s| {
            if (s.active) s.freeAll(m.dev);
        }
        m.shared.freeAll(m.dev);
    }

    /// Evicts one idle model whose tier TTL has expired and says which tier
    /// and TTL, so the log names the TTL that applied; null when none has.
    pub fn evictOneIdle(m: *Manager, now_ns: u64, ttl: Ttl) ?IdleEviction {
        for (&m.slots) |*s| {
            if (!s.active or s.refcount > 0) continue;
            const t = ttl.of(s.priority);
            if (now_ns >= s.last_use_ns and now_ns - s.last_use_ns >= t) {
                const e: IdleEviction = .{ .priority = s.priority, .ttl_ns = t };
                m.evictSlot(s);
                return e;
            }
        }
        return null;
    }

    /// Returns milliseconds until the soonest idle model TTL expires, or null if none.
    pub fn nextIdleDeadlineMs(m: *const Manager, now_ns: u64, ttl: Ttl) ?i32 {
        var min_left: u64 = std.math.maxInt(u64);
        var any = false;
        for (&m.slots) |*s| {
            if (!s.active or s.refcount > 0) continue;
            any = true;
            const t = ttl.of(s.priority);
            const elapsed = if (now_ns >= s.last_use_ns) now_ns - s.last_use_ns else 0;
            const left = if (elapsed >= t) 0 else t - elapsed;
            min_left = @min(min_left, left);
        }
        if (!any) return null;
        return @intCast(@min(min_left / std.time.ns_per_ms + 1, std.math.maxInt(i32)));
    }

    /// Evicts every idle model GovernorMachine lets go under memory pressure
    /// (promoted ones, then P3 -> P2 -> P1; a streaming P0 stays).
    pub fn evictUnderPressure(m: *Manager) u32 {
        var evicted: u32 = 0;
        while (m.bestVictim(.interactive, true)) |v| {
            if (!governor.core.pressure_evictable(v.promoted, @intFromEnum(v.priority))) break;
            m.evictSlot(v);
            evicted += 1;
        }
        return evicted;
    }

    /// The idle slot GovernorMachine's best_victim picks for a request of
    /// priority req: makeRoom's order (an idle promoted model first) when
    /// promoted_first, findFreeSlot's (priority, then age) otherwise.
    fn bestVictim(m: *Manager, req: proto2.Priority, promoted_first: bool) ?*ModelSlot {
        const core = governor.core;
        var victim: ?*ModelSlot = null;
        for (&m.slots) |*s| {
            if (!s.active or s.refcount > 0) continue;
            const ok = if (promoted_first)
                core.may_evict(s.promoted, @intFromEnum(s.priority), @intFromEnum(req))
            else
                @intFromEnum(s.priority) >= @intFromEnum(req);
            if (!ok) continue;
            if (victim) |v| {
                const better = if (promoted_first)
                    core.victim_better(s.promoted, @intFromEnum(s.priority), s.last_use_ns, v.promoted, @intFromEnum(v.priority), v.last_use_ns)
                else
                    core.victim_better(false, @intFromEnum(s.priority), s.last_use_ns, false, @intFromEnum(v.priority), v.last_use_ns);
                if (better) victim = s;
            } else victim = s;
        }
        return victim;
    }

    /// The pinned budget: the resident cap while a promoted model is loaded
    /// (so its own I/O buffers and small models still fit), else the slab cap.
    fn pinnedCap(m: *const Manager) u64 {
        for (&m.slots) |*s| {
            if (s.active and s.promoted) return @max(m.cfg.max_pinned_bytes, m.cfg.resident_cap_bytes);
        }
        return m.cfg.max_pinned_bytes;
    }

    /// Makes room for `needed_bytes` by evicting idle models of lower or equal
    /// priority (lowest priority first, oldest idle first).
    /// An idle promoted model is evicted first, whatever the requester's priority.
    fn makeRoom(m: *Manager, needed_bytes: u64, req_prio: proto2.Priority, cap: u64) bool {
        while (m.totalPinnedBytes() + needed_bytes > @max(cap, m.pinnedCap())) {
            const v = m.bestVictim(req_prio, true) orelse return false;
            m.evictSlot(v);
        }
        return true;
    }

    fn findFreeSlot(m: *Manager, req_prio: proto2.Priority) ?*ModelSlot {
        for (&m.slots) |*s| if (!s.active) return s;
        // All 8 slots full: evict the lowest-priority oldest idle slot.
        const v = m.bestVictim(req_prio, false) orelse return null;
        m.evictSlot(v);
        return v;
    }

    pub fn allocClientIo(m: *Manager, io: *IoSet, buf_bytes: []const u64) proto2.Status {
        m.freeClientIo(io);
        var need: u64 = 0;
        for (buf_bytes) |b| {
            if (b == 0 or b > 1 << 30) return .bad_request;
            need += std.mem.alignForward(u64, b, drm.page);
        }
        if (m.totalPinnedBytes() + need > m.pinnedCap()) {
            _ = m.makeRoom(need, .realtime, m.cfg.max_pinned_bytes);
        }
        for (buf_bytes, 0..) |b, i| {
            io.bufs[i] = m.dev.boInit(b) catch {
                m.dropIoBufs(io);
                return .no_memory;
            };
            m.io_refs.retain(io.bufs[i].handle);
            io.n_bufs = @intCast(i + 1);
            io.bytes_total += io.bufs[i].size;
        }
        m.client_io_bytes += io.bytes_total;
        return .ok;
    }

    pub fn freeClientIo(m: *Manager, io: *IoSet) void {
        assert(m.client_io_bytes >= io.bytes_total);
        m.client_io_bytes -= io.bytes_total;
        m.dropIoBufs(io);
    }

    fn dropIoBufs(m: *Manager, io: *IoSet) void {
        for (io.bufs[0..io.n_bufs]) |*b| m.dropIoBuf(b);
        io.* = .{};
    }

    fn dropIoBuf(m: *Manager, bo: *drm.Bo) void {
        if (bo.handle == 0) return;
        if (m.io_refs.release(bo.handle)) m.dev.boFree(bo);
        bo.* = .{};
    }

    pub fn importIoBuf(m: *Manager, io: *IoSet, slot: u16, fd: linux.fd_t) proto2.Status {
        if (slot >= proto2.max_bufs_per_client) return .bad_request;
        const bo = m.dev.boImportDmabuf(fd) catch |e| {
            return if (e == error.Unsupported) .unsupported else .device;
        };
        // Before the old buffer goes: the two may be the same handle.
        m.io_refs.retain(bo.handle);
        if (slot < io.n_bufs and io.bufs[slot].handle != 0) {
            if (!io.imported[slot]) {
                m.client_io_bytes -= io.bufs[slot].size;
                io.bytes_total -= io.bufs[slot].size;
            }
            m.dropIoBuf(&io.bufs[slot]);
        }
        io.bufs[slot] = bo;
        io.imported[slot] = true;
        if (slot >= io.n_bufs) io.n_bufs = slot + 1;
        return .ok;
    }

    /// Registers or attaches to a model (ANE2).
    pub fn registerModel(
        m: *Manager,
        req: *const proto2.RegisterModel,
        now_ns: u64,
        out_slot: **ModelSlot,
    ) proto2.Status {
        if (req.n_mats == 0 or req.n_mats > proto2.max_mats_per_model or req.n_bufs > proto2.max_bufs_per_client) {
            return .bad_request;
        }
        const path_len = std.mem.indexOfScalar(u8, &req.path, 0) orelse return .bad_request;
        if (path_len == 0) return .bad_request;

        // Reuse existing resident/streaming model with same key.
        if (m.findByKey(&req.key)) |existing| {
            if (@intFromEnum(req.header.priority) < @intFromEnum(existing.priority)) {
                existing.priority = req.header.priority;
            }
            existing.last_use_ns = now_ns;
            out_slot.* = existing;
            return .ok;
        }

        var file = MappedFile.open(@ptrCast(&req.path), .fromEnv()) orelse return .file;
        var keep_file = false;
        defer if (!keep_file) file.close();

        const mats = req.mats[0..req.n_mats];
        for (mats) |mat| {
            if (!validMat(mat, file.bytes.len)) return .bad_request;
        }

        // Resolve effective residency mode and group size.
        var residency = req.residency;
        var group_size: u16 = 0;
        if (residency == .slab_stream and m.cfg.slab_stream) {
            group_size = resolveGroupSize(mats, req.group_size);
            if (group_size == 0) residency = .resident;
        } else if (residency == .slab_stream and !m.cfg.slab_stream) {
            residency = .resident;
        }

        const shared_bytes: u64 = if (m.shared.scratch.handle == 0) template.max_scratch + template.all.len * drm.page else 0;

        // Stage 0 adaptive residency: streaming copies every weight on every
        // pass (+~60 ms per eko dictation), so P0 loads fully resident while
        // memory is comfortable and streams only under pressure.
        var promoted = false;
        var cap = m.cfg.max_pinned_bytes;
        if (residency == .slab_stream and req.header.priority == .realtime) {
            const full_bytes = estimatePinnedBytes(mats, .resident, 0) + shared_bytes;
            if (governor.promoteToResident(m.mem.available_bytes, m.mem.pressure, m.totalPinnedBytes(), full_bytes, m.cfg.resident_cap_bytes)) {
                residency = .resident;
                group_size = 0;
                promoted = true;
                cap = m.cfg.resident_cap_bytes;
            }
        }
        const est_bytes = estimatePinnedBytes(mats, residency, group_size) + shared_bytes;

        if (!m.makeRoom(est_bytes, req.header.priority, cap)) return .no_memory;
        const slot = m.findFreeSlot(req.header.priority) orelse return .no_memory;

        const st = m.loadIntoSlot(slot, &req.key, req.header.priority, residency, group_size, promoted, mats, &file, &keep_file, now_ns);
        if (st != .ok) return st;
        slot.promoted = promoted;
        out_slot.* = slot;
        return .ok;
    }

    fn loadIntoSlot(
        m: *Manager,
        slot: *ModelSlot,
        key: *const [proto2.key_bytes]u8,
        priority: proto2.Priority,
        residency: proto2.Residency,
        group_size: u16,
        promoted: bool,
        mats: []const proto2.Mat,
        file: *MappedFile,
        keep_file: *bool,
        now_ns: u64,
    ) proto2.Status {
        slot.* = .{};
        slot.id = m.allocModelId();
        slot.key = key.*;
        slot.priority = priority;
        slot.residency = residency;
        slot.n_mats = @intCast(mats.len);
        slot.last_use_ns = now_ns;
        @memcpy(slot.mats[0..mats.len], mats);

        _ = m.shared.ensureScratch(m.dev) catch {
            m.releaseSharedIfEmpty();
            return .no_memory;
        };
        // Ensure shared bootstrap BO for every used template shape (at most 4 BOs = 64 KiB total).
        for (mats) |mat| {
            _ = m.shared.ensureBootstrap(m.dev, @enumFromInt(mat.shape)) catch {
                m.releaseSharedIfEmpty();
                return .no_memory;
            };
        }

        if (residency == .slab_stream and group_size > 0) {
            slot.group_size = group_size;
            slot.n_groups = @intCast((mats.len + group_size - 1) / group_size);
            // Open or atomically build evictable .anep cache (page cache, 0 pinned bytes).
            if (m.cache_dir_len > 0) {
                if (cache.openOrBuild(m.cache_dir_buf[0..m.cache_dir_len], key, file.bytes, mats)) |c| {
                    slot.anep = c;
                }
            }
            if (!slot.anep.valid) {
                // Keep source file mapped read-only as fallback if .anep unavailable.
                slot.src_file = file.*;
                keep_file.* = true;
            }

            // Compute max code BO size for each position within a group across all groups.
            var pos_max_bytes: [max_slab_group]u64 = @splat(0);
            for (mats, 0..) |mat, idx| {
                const pos = idx % group_size;
                const t = template.get(@enumFromInt(mat.shape));
                pos_max_bytes[pos] = @max(pos_max_bytes[pos], t.codeBytes());
            }

            // Allocate 2x ping-pong slab BOs and keep them mapped for zero-syscall memcpy fills.
            for (&slot.slabs) |*slab| {
                for (0..group_size) |j| {
                    var bo = m.dev.boInit(pos_max_bytes[j]) catch {
                        slot.freeAll(m.dev);
                        m.releaseSharedIfEmpty();
                        return .no_memory;
                    };
                    const mp = m.dev.map(bo) catch {
                        m.dev.boFree(&bo);
                        slot.freeAll(m.dev);
                        m.releaseSharedIfEmpty();
                        return .no_memory;
                    };
                    slab.bos[j] = bo;
                    slab.maps[j] = mp;
                    slab.mapped_len = @intCast(j + 1);
                    slot.pinned_bytes += bo.size;
                }
            }
            slot.active = true;
            // Synchronously fill group 0 into slab 0, then prefetch group 1 into slab 1!
            slot.fillSlabSlot(0, 0);
            slot.last_slab_used = 0;
            if (slot.n_groups > 1) {
                m.prefetcher.tryEnqueue(slot, 1, 1);
            }
            return .ok;
        }

        // Full-resident mode (small models or --slab-stream=false).
        var mapped: usize = 0;
        defer for (m.pack_maps[0..mapped]) |mp| drm.unmap(mp);

        for (mats, 0..) |mat, i| {
            const shape: template.Shape = @enumFromInt(mat.shape);
            const t = template.get(shape);
            const p = &slot.programs[i];
            p.shape = shape;
            p.code = m.dev.boInit(t.codeBytes()) catch {
                slot.freeAll(m.dev);
                m.releaseSharedIfEmpty();
                return .no_memory;
            };
            slot.pinned_bytes += p.code.size;
            m.pack_maps[i] = m.dev.map(p.code) catch {
                slot.freeAll(m.dev);
                m.releaseSharedIfEmpty();
                return .no_memory;
            };
            mapped = i + 1;
        }

        // A promoted model copies its pre-packed weights from the .anep cache
        // (one memcpy per load instead of one per pass) rather than re-packing.
        var anep: cache.MappedCache = .{};
        defer anep.close();
        if (promoted and m.cache_dir_len > 0) {
            if (cache.openOrBuild(m.cache_dir_buf[0..m.cache_dir_len], key, file.bytes, mats)) |c| anep = c;
        }
        var job: PackJob = .{
            .maps = m.pack_maps[0..mats.len],
            .mats = mats,
            .src_bytes = file.bytes.ptr,
            .anep = if (anep.valid) &anep else null,
        };
        var threads: [pack_threads - 1]?std.Thread = @splat(null);
        for (&threads) |*th| th.* = std.Thread.spawn(.{ .stack_size = 1024 * 1024 }, PackJob.work, .{&job}) catch null;
        job.work();
        for (threads) |th| if (th) |t| t.join();

        slot.active = true;
        return .ok;
    }

    pub fn releaseModel(m: *Manager, model_id: u16, now_ns: u64) void {
        const s = m.findById(model_id) orelse return;
        if (s.refcount > 0) s.refcount -= 1;
        s.last_use_ns = now_ns;
        if (s.refcount == 0 and s.residency == .ephemeral) {
            m.evictSlot(s);
        }
    }

    /// Ensures `group` is resident in one of `s`'s ping-pong slab slots,
    /// triggers overlapped prefetch of `(group + 1) % n_groups` into the other
    /// slot, and returns the active slab slot index (0 or 1).
    fn ensureSlabGroup(m: *Manager, s: *ModelSlot, group: u16) u1 {
        assert(s.isSlab() and group < s.n_groups);
        // Fast path: already resident in one of the two slots.
        if (!m.prefetcher.isBusyOn(s, 0) and s.slabs[0].group == @as(i32, group)) {
            s.last_slab_used = 0;
            if (s.n_groups > 1) {
                const next_g: u16 = (group + 1) % s.n_groups;
                if (!m.prefetcher.isBusyOn(s, 1) and s.slabs[1].group != @as(i32, next_g)) {
                    m.prefetcher.tryEnqueue(s, 1, next_g);
                }
            }
            return 0;
        }
        if (!m.prefetcher.isBusyOn(s, 1) and s.slabs[1].group == @as(i32, group)) {
            s.last_slab_used = 1;
            if (s.n_groups > 1) {
                const next_g: u16 = (group + 1) % s.n_groups;
                if (!m.prefetcher.isBusyOn(s, 0) and s.slabs[0].group != @as(i32, next_g)) {
                    m.prefetcher.tryEnqueue(s, 0, next_g);
                }
            }
            return 1;
        }

        // Wait for any in-flight prefetch (it may be filling `group` right now!).
        m.prefetcher.waitIdle();
        if (s.slabs[0].group == @as(i32, group)) {
            s.last_slab_used = 0;
            if (s.n_groups > 1) {
                const next_g: u16 = (group + 1) % s.n_groups;
                if (s.slabs[1].group != @as(i32, next_g)) m.prefetcher.tryEnqueue(s, 1, next_g);
            }
            return 0;
        }
        if (s.slabs[1].group == @as(i32, group)) {
            s.last_slab_used = 1;
            if (s.n_groups > 1) {
                const next_g: u16 = (group + 1) % s.n_groups;
                if (s.slabs[0].group != @as(i32, next_g)) m.prefetcher.tryEnqueue(s, 0, next_g);
            }
            return 1;
        }

        // Miss: fill the least-recently-used slot synchronously, then prefetch next.
        const target: u1 = 1 - s.last_slab_used;
        s.fillSlabSlot(target, group);
        s.last_slab_used = target;
        if (s.n_groups > 1) {
            const next_g: u16 = (group + 1) % s.n_groups;
            const other: u1 = 1 - target;
            if (s.slabs[other].group != @as(i32, next_g)) {
                m.prefetcher.tryEnqueue(s, other, next_g);
            }
        }
        return target;
    }

    pub fn validateSteps(m: *Manager, model_id: u16, io: *const IoSet, steps: []const proto2.Step) proto2.Status {
        const s = m.findById(model_id) orelse return .no_model;
        if (steps.len > proto2.max_steps) return .bad_request;
        for (steps) |st| {
            if (st.mat >= s.n_mats or st.in >= io.n_bufs or st.out >= io.n_bufs or st.in == st.out) {
                return .bad_request;
            }
            const t = template.get(s.matShape(st.mat));
            if (io.bufs[st.in].size < t.inBytes() or io.bufs[st.out].size < t.outBytes()) {
                return .bad_request;
            }
        }
        return .ok;
    }

    /// Runs a slice of validated steps on the engine (used per scheduler quantum).
    pub fn runSteps(
        m: *Manager,
        model_id: u16,
        io: *const IoSet,
        steps: []const proto2.Step,
        slab_group_hint: u16,
        now_ns: u64,
    ) proto2.Status {
        const s = m.findById(model_id) orelse return .no_model;
        s.last_use_ns = now_ns;
        if (steps.len == 0) return .ok;

        // If client gave a slab_group hint matching the steps, ensure it upfront.
        if (s.isSlab() and slab_group_hint < s.n_groups) {
            const first_g: u16 = steps[0].mat / s.group_size;
            if (first_g == slab_group_hint) _ = m.ensureSlabGroup(s, slab_group_hint);
        }

        // A resident model's code stays put, so its steps go in one call. A slab model may
        // have to swap a group in between two steps.
        if (m.dev.hasAbi11() and steps.len > 1 and !s.isSlab()) {
            var subs: [proto2.max_steps]drm.Submit = undefined;
            for (steps, 0..) |st, i| {
                const shape = s.matShape(st.mat);
                const t = template.get(shape);
                subs[i] = .{
                    .tsk_size = t.tsk_size,
                    .td_count = t.td_count,
                    .td_size = t.td_size,
                    .handles = @splat(0),
                    .btsp_handle = m.shared.btsp[@intFromEnum(shape)].handle,
                };
                subs[i].handles[template.ch_code] = s.programs[st.mat].code.handle;
                subs[i].handles[template.ch_scratch] = m.shared.scratch.handle;
                subs[i].handles[template.ch_in] = io.bufs[st.in].handle;
                subs[i].handles[template.ch_out] = io.bufs[st.out].handle;
            }
            m.dev.submitBatch(subs[0..steps.len]) catch return .device;
            return .ok;
        }

        for (steps) |st| {
            const shape = s.matShape(st.mat);
            const t = template.get(shape);
            const code_handle = if (s.isSlab()) blk: {
                const g: u16 = st.mat / s.group_size;
                const pos: u16 = st.mat % s.group_size;
                const active_slab = m.ensureSlabGroup(s, g);
                break :blk s.slabs[active_slab].bos[pos].handle;
            } else s.programs[st.mat].code.handle;

            var sub: drm.Submit = .{
                .tsk_size = t.tsk_size,
                .td_count = t.td_count,
                .td_size = t.td_size,
                .handles = @splat(0),
                .btsp_handle = m.shared.btsp[@intFromEnum(shape)].handle,
            };
            sub.handles[template.ch_code] = code_handle;
            sub.handles[template.ch_scratch] = m.shared.scratch.handle;
            sub.handles[template.ch_in] = io.bufs[st.in].handle;
            sub.handles[template.ch_out] = io.bufs[st.out].handle;
            m.dev.submit(&sub) catch return .device;
        }
        return .ok;
    }

    /// Legacy ANE1 load adapter: auto-uses slab streaming on large periodic models
    /// when `--slab-stream=true`, keeping 100% wire compatibility with ANE1 clients.
    pub fn loadV1(m: *Manager, req: *const proto.Load, now_ns: u64, out_slot: **ModelSlot) proto.Status {
        if (req.n_mats == 0 or req.n_mats > proto.max_mats or req.n_bufs > proto.max_bufs) return .bad_request;
        var v2: proto2.RegisterModel = std.mem.zeroes(proto2.RegisterModel);
        v2.header = .{ .op = .register_model, .priority = .realtime };
        v2.key = req.key;
        v2.path = req.path;
        v2.residency = if (m.cfg.slab_stream) .slab_stream else .resident;
        v2.group_size = 0; // auto-detect periodic shape group
        v2.n_mats = @intCast(req.n_mats);
        v2.n_bufs = @intCast(req.n_bufs);
        @memcpy(v2.buf_bytes[0..req.n_bufs], req.buf_bytes[0..req.n_bufs]);
        for (req.mats[0..req.n_mats], 0..) |mat, i| {
            v2.mats[i] = .{
                .offset = mat.offset,
                .row_bytes = mat.row_bytes,
                .kind = @intCast(@min(mat.kind, 255)),
                .shape = mat.shape,
                .col0 = mat.col0,
            };
        }
        var slot: *ModelSlot = undefined;
        const st = m.registerModel(&v2, now_ns, &slot);
        if (st != .ok) return v2ToV1Status(st);
        // Allocate or verify legacy ANE1 shared I/O buffers on the model slot.
        if (slot.v1_io.n_bufs != req.n_bufs or !ioSizesMatch(&slot.v1_io, req.buf_bytes[0..req.n_bufs])) {
            slot.v1_io.freeAll(m.dev);
            for (req.buf_bytes[0..req.n_bufs], 0..) |b, i| {
                if (b == 0 or b > 1 << 30) {
                    slot.v1_io.freeAll(m.dev);
                    return .bad_request;
                }
                slot.v1_io.bufs[i] = m.dev.boInit(b) catch {
                    slot.v1_io.freeAll(m.dev);
                    return .no_memory;
                };
                slot.v1_io.n_bufs = @intCast(i + 1);
                slot.v1_io.bytes_total += slot.v1_io.bufs[i].size;
            }
        }
        out_slot.* = slot;
        return .ok;
    }

    pub fn fillV1Reply(m: *const Manager, slot: ?*const ModelSlot, r: *proto.Reply) void {
        if (slot) |s| {
            r.n_mats = s.n_mats;
            r.n_bufs = s.v1_io.n_bufs;
            r.resident_bytes = m.totalPinnedBytes();
            for (s.v1_io.bufs[0..s.v1_io.n_bufs], 0..) |b, i| {
                r.bufs[i] = .{ .offset = b.offset, .bytes = b.size };
            }
        } else {
            var total_mats: u32 = 0;
            var total_bufs: u32 = 0;
            for (&m.slots) |*s| {
                if (!s.active) continue;
                total_mats += s.n_mats;
                total_bufs += s.v1_io.n_bufs;
            }
            r.n_mats = total_mats;
            r.n_bufs = total_bufs;
            r.resident_bytes = m.totalPinnedBytes();
        }
    }

    pub fn fillStatus(
        m: *const Manager,
        now_ns: u64,
        gov: *const governor.Governor,
        queue_depth: u16,
        out: *proto2.StatusReply,
    ) void {
        out.* = .{
            .status = .ok,
            .n_models = m.activeModelCount(),
            .queue_depth = queue_depth,
            .abi_minor = @intCast(@max(0, m.dev.abi_minor)),
            .flags = (@as(u16, @intFromBool(gov.policy.mem_pressure)) << 0) |
                (@as(u16, @intFromBool(gov.policy.p3_paused)) << 1) |
                (@as(u16, @intFromBool(gov.telemetry.on_battery)) << 2) |
                (@as(u16, @intFromBool(m.cfg.slab_stream)) << 3),
            .pinned_bytes_total = m.totalPinnedBytes(),
            .pinned_cap_bytes = m.cfg.max_pinned_bytes,
            .mem_available_bytes = gov.telemetry.mem_available_bytes,
            .psi_some_avg10_pct100 = gov.telemetry.psi_some_avg10_pct100,
            .psi_full_avg10_pct100 = gov.telemetry.psi_full_avg10_pct100,
            .heatpipe_mw = gov.telemetry.heatpipe_mw,
            .battery_pct = gov.telemetry.battery_pct,
        };
        for (&m.slots, 0..) |*s, i| {
            if (!s.active) continue;
            const idle_ns = if (now_ns >= s.last_use_ns) now_ns - s.last_use_ns else 0;
            out.slots[i] = .{
                .active = 1,
                .priority = s.priority,
                .residency = s.residency,
                .cached_anep = @intFromBool(s.anep.valid),
                .model_id = s.id,
                .refcount = s.refcount,
                .n_mats = s.n_mats,
                .group_size = s.group_size,
                .idle_s = @intCast(@min(idle_ns / std.time.ns_per_s, std.math.maxInt(u32))),
                .pinned_bytes = s.pinned_bytes + s.v1_io.bytes_total,
                .key = s.key,
            };
        }
    }
};

fn ioSizesMatch(io: *const IoSet, want: []const u64) bool {
    if (io.n_bufs != want.len) return false;
    for (want, 0..) |b, i| {
        if (io.bufs[i].size < b) return false;
    }
    return true;
}

pub fn v2ToV1Status(st: proto2.Status) proto.Status {
    return switch (st) {
        .ok => .ok,
        .bad_request => .bad_request,
        .no_model => .no_model,
        .file => .file,
        .no_memory => .no_memory,
        else => .device,
    };
}

fn validMat(mat: proto2.Mat, file_len: u64) bool {
    const shape = std.enums.fromInt(template.Shape, mat.shape) orelse return false;
    const kind = std.enums.fromInt(pack.Kind, mat.kind) orelse return false;
    const t = template.get(shape);
    if (kind == .q8_0 and (mat.col0 % pack.q8_block != 0 or mat.row_bytes % 34 != 0)) return false;
    const src: pack.Source = .{ .kind = kind, .base = undefined, .row_bytes = mat.row_bytes, .col0 = mat.col0 };
    const span = src.span(t.n, t.k);
    return mat.offset <= file_len and span <= file_len - mat.offset;
}

/// Resolves the slab group size for a model requesting slab streaming.
/// Returns 0 if the model is small enough to stay full-resident.
pub fn resolveGroupSize(mats: []const proto2.Mat, requested: u16) u16 {
    if (requested > 0) {
        if (requested > max_slab_group or mats.len <= requested * 2) return 0;
        return requested;
    }
    // Small models (<= 32 matrices) stay full-resident (no benefit from 2x slab ring).
    if (mats.len <= 32) return 0;
    // Detect smallest repeating shape period p in [4 .. max_slab_group] with >= 3 groups.
    const max_p = @min(max_slab_group, mats.len / 3);
    var p: usize = 4;
    while (p <= max_p) : (p += 1) {
        if (mats.len % p != 0) continue;
        var periodic = true;
        var i: usize = p;
        while (i < mats.len) : (i += 1) {
            if (mats[i].shape != mats[i % p].shape) {
                periodic = false;
                break;
            }
        }
        if (periodic) return @intCast(p);
    }
    return 16;
}

pub fn estimatePinnedBytes(mats: []const proto2.Mat, residency: proto2.Residency, group_size: u16) u64 {
    if (residency == .slab_stream and group_size > 0) {
        var pos_max: [max_slab_group]u64 = @splat(0);
        for (mats, 0..) |mat, idx| {
            const pos = idx % group_size;
            const t = template.get(@enumFromInt(mat.shape));
            pos_max[pos] = @max(pos_max[pos], std.mem.alignForward(u64, t.codeBytes(), drm.page));
        }
        var one_slot: u64 = 0;
        for (0..group_size) |j| one_slot += pos_max[j];
        return 2 * one_slot;
    }
    var total: u64 = 0;
    for (mats) |mat| {
        const t = template.get(@enumFromInt(mat.shape));
        total += std.mem.alignForward(u64, t.codeBytes(), drm.page);
    }
    return total;
}

const PackJob = struct {
    maps: [][]align(drm.page) u8,
    mats: []const proto2.Mat,
    src_bytes: [*]const u8,
    anep: ?*const cache.MappedCache = null,
    next: std.atomic.Value(u32) = .init(0),

    fn work(j: *PackJob) void {
        while (true) {
            const i = j.next.fetchAdd(1, .monotonic);
            if (i >= j.mats.len) return;
            const mat = j.mats[i];
            const t = template.get(@enumFromInt(mat.shape));
            const code = j.maps[i];
            if (j.anep) |a| {
                const w_len: usize = @intCast(t.weightBytes());
                @memcpy(code[0..t.stream.len], t.stream);
                @memcpy(code[t.stream.len..][0..w_len], a.matWeights(i, w_len));
                continue;
            }
            const src: pack.Source = .{
                .kind = @enumFromInt(mat.kind),
                .base = j.src_bytes + mat.offset,
                .row_bytes = mat.row_bytes,
                .col0 = mat.col0,
            };
            @memcpy(code[0..t.stream.len], t.stream);
            const w: [*]f16 = @ptrCast(@alignCast(code.ptr + t.stream.len));
            const g = pack.Geometry.of(t.k, t.n);
            pack.packPlanes(g, src, w[0 .. @as(usize, t.k) * t.n], 0, g.groups);
        }
    }
};

test "resolveGroupSize detects Parakeet's 24x15 repeating blocks and estimates <105 MiB pinned" {
    const block_shapes = [_]u32{ 1, 1, 2, 2, 0, 0, 0, 0, 0, 1, 0, 1, 1, 2, 2 };
    var mats: [24 * 15]proto2.Mat = undefined;
    for (0..24) |b| {
        for (block_shapes, 0..) |sh, j| {
            mats[b * 15 + j] = .{ .offset = 0, .row_bytes = 2048, .kind = 0, .shape = sh, .col0 = 0 };
        }
    }
    const g = resolveGroupSize(&mats, 0);
    try std.testing.expectEqual(@as(u16, 15), g);

    const slab_bytes = estimatePinnedBytes(&mats, .slab_stream, g);
    const full_bytes = estimatePinnedBytes(&mats, .resident, 0);
    // Full resident is > 1150 MiB; slab streaming is ~97 MiB (< 105 MiB).
    try std.testing.expect(full_bytes > 1150 * 1024 * 1024);
    try std.testing.expect(slab_bytes < 105 * 1024 * 1024);
    try std.testing.expect(slab_bytes > 90 * 1024 * 1024);

    // Small 4-matrix model (like probe) stays full-resident.
    try std.testing.expectEqual(@as(u16, 0), resolveGroupSize(mats[0..4], 0));
}

test "HandleRefs frees a GEM handle exactly when its last buffer slot lets go" {
    // The model is the kernel's side: a buffer keeps one handle while it is
    // open, BO_FREE closes it, and the lowest closed number is reused first.
    // Replay a failure with `bazel test --test_arg=--seed=N //projects/ane-d:ane_d_test`.
    const seed: u64 = std.testing.random_seed;
    var prng = std.Random.DefaultPrng.init(seed);
    const r = prng.random();
    errdefer std.debug.print("HandleRefs property failed, seed {d}\n", .{seed});

    const n_slots = proto2.max_clients * proto2.max_bufs_per_client;
    var shared_drop: u32 = 0;
    var last_drop: u32 = 0;
    var reused: u32 = 0;
    var same_replaced: u32 = 0;
    var full: u32 = 0;
    for (0..300) |_| {
        var refs: HandleRefs = .{};
        // slot -> buffer, buffer -> handle, handle -> buffer; 0 is none.
        var slots: [n_slots]u16 = @splat(0);
        var handle_of: [n_slots + 2]u16 = @splat(0);
        var owner: [n_slots + 2]u16 = @splat(0);
        var ever: [n_slots + 2]bool = @splat(false);

        // Swarm: how many slots and distinct buffers are in play, and how
        // often a slot is emptied rather than filled. A crowded run first
        // gives every slot its own buffer and then replaces one with another,
        // the most handles ever open; random picks practically never get there.
        const crowded = r.uintLessThan(u8, 8) == 0;
        const slots_used = if (!crowded and r.boolean()) r.intRangeAtMost(u16, 1, 6) else n_slots;
        const bufs = if (crowded) n_slots + 1 else if (r.boolean()) r.intRangeAtMost(u16, 1, 4) else r.intRangeAtMost(u16, 1, n_slots + 1);
        const drop_pct = r.uintAtMost(u8, 60);
        const len: u32 = (if (crowded) @as(u32, n_slots + 1) else 0) + r.uintAtMost(u32, 60);
        // The last pass empties every slot.
        for (0..len + slots_used) |step| {
            const closing = step >= len;
            const filling = crowded and step <= n_slots;
            const slot: usize = if (closing) step - len else if (filling and step < n_slots) step else r.uintLessThan(u16, slots_used);
            const old = slots[slot];
            var new: u16 = 0;
            if (filling or (!closing and r.uintLessThan(u8, 100) >= drop_pct)) {
                new = if (filling) @intCast(step + 1) else r.intRangeAtMost(u16, 1, bufs);
                if (handle_of[new] == 0) {
                    var h: u16 = 1;
                    while (owner[h] != 0) h += 1;
                    if (ever[h]) reused += 1;
                    ever[h] = true;
                    handle_of[new] = h;
                    owner[h] = new;
                }
                refs.retain(handle_of[new]);
                if (new == old) same_replaced += 1;
                if (std.mem.indexOfScalar(u16, owner[1..], 0) == null) full += 1;
            }
            slots[slot] = new;
            if (old != 0) {
                const last = std.mem.indexOfScalar(u16, &slots, old) == null;
                try std.testing.expectEqual(last, refs.release(handle_of[old]));
                if (last) {
                    last_drop += 1;
                    owner[handle_of[old]] = 0;
                    handle_of[old] = 0;
                } else shared_drop += 1;
            }
        }
        for (owner) |b| try std.testing.expectEqual(@as(u16, 0), b);
        for (refs.entries) |e| try std.testing.expectEqual(@as(u16, 0), e.refs);
    }
    try std.testing.expect(shared_drop > 0 and last_drop > 0 and reused > 0 and same_replaced > 0 and full > 0);
}

test "MappedFile maps a file only when the directory it really lies in is allowed" {
    // Where a file may be put, below the test's own root, and what allows it there.
    const Place = struct { dir: []const u8, by: enum { home, extra, nobody } };
    const places = [_]Place{
        .{ .dir = "home/.local/share/eko", .by = .home },
        .{ .dir = "home/.local/share/eko/sub", .by = .home },
        // ane-models is a symlink to here, as a model directory on another disk would be.
        .{ .dir = "disk/models", .by = .home },
        .{ .dir = "home/.cache/ane-d", .by = .home },
        .{ .dir = "extra", .by = .extra },
        .{ .dir = "home/.local/share/eko-other", .by = .nobody },
        .{ .dir = "home/.local/share", .by = .nobody },
        .{ .dir = "home", .by = .nobody },
        .{ .dir = "extra2", .by = .nobody },
        .{ .dir = "", .by = .nobody },
    };
    const Route = enum { direct, file_link, dir_link, proc_fd, dotdot };
    const Kind = enum { file, empty, fifo, directory, missing };
    const Extra = enum { unset, blank, relative, missing, set };

    const Fs = struct {
        root: []const u8,
        fn path(fs: @This(), buf: []u8, comptime fmt: []const u8, args: anytype) [:0]const u8 {
            var rest: [512]u8 = undefined;
            const tail = std.fmt.bufPrint(&rest, fmt, args) catch unreachable;
            return std.fmt.bufPrintSentinel(buf, "{s}/{s}", .{ fs.root, tail }, 0) catch unreachable;
        }
        fn ok(rc: usize) !void {
            if (linux.errno(rc) != .SUCCESS) return error.TestSetup;
        }
    };
    var root_buf: [64]u8 = undefined;
    const fs: Fs = .{ .root = try std.fmt.bufPrint(&root_buf, "/tmp/ane-d-allow-test-{d}", .{linux.getpid()}) };
    var b1: [1024]u8 = undefined;
    var b2: [1024]u8 = undefined;
    const dirs = [_][]const u8{ "", "home", "home/.local", "home/.local/share", "home/.local/share/eko", "home/.local/share/eko/sub", "home/.local/share/eko-other", "home/.cache", "home/.cache/ane-d", "disk", "disk/models", "extra", "extra2" };
    for (dirs) |d| try Fs.ok(linux.mkdir(fs.path(&b1, "{s}", .{d}), 0o700));
    defer {
        var i = dirs.len;
        while (i > 0) : (i -= 1) _ = linux.rmdir(fs.path(&b1, "{s}", .{dirs[i - 1]}));
    }
    try Fs.ok(linux.symlink(fs.path(&b1, "disk/models", .{}), fs.path(&b2, "home/.local/share/ane-models", .{})));
    defer _ = linux.unlink(fs.path(&b1, "home/.local/share/ane-models", .{}));

    var mapped = std.EnumArray(Route, u32).initFill(0);
    var refused = std.EnumArray(Route, u32).initFill(0);
    for (0..3000) |seed| {
        var prng = std.Random.DefaultPrng.init(seed);
        const r = prng.random();
        const place = places[r.uintLessThan(usize, places.len)];
        const from = places[r.uintLessThan(usize, places.len)];
        const route = r.enumValue(Route);
        const kind: Kind = if (r.uintLessThan(u8, 4) != 0) .file else r.enumValue(Kind);
        const has_home = r.uintLessThan(u8, 5) != 0;
        const extra: Extra = if (r.boolean()) .set else r.enumValue(Extra);
        errdefer std.debug.print("allowlist seed {d}: {s} {t} in '{s}' from '{s}', home {}, extra {t}\n", .{ seed, @tagName(kind), route, place.dir, from.dir, has_home, extra });

        var home_buf: [1024]u8 = undefined;
        var extra_buf: [1024]u8 = undefined;
        const allowed: Allowlist = .{
            .home = if (has_home) fs.path(&home_buf, "home", .{}) else null,
            .extra = switch (extra) {
                .unset => null,
                .blank => "",
                .relative => "extra",
                .missing => fs.path(&extra_buf, "gone", .{}),
                .set => fs.path(&extra_buf, "extra", .{}),
            },
        };

        var file_buf: [1024]u8 = undefined;
        const file = fs.path(&file_buf, "{s}/m.bin", .{place.dir});
        const content = std.mem.asBytes(&seed);
        var held: linux.fd_t = -1;
        switch (kind) {
            .file, .empty => {
                const rc = linux.open(file, .{ .ACCMODE = .RDWR, .CREAT = true, .TRUNC = true, .CLOEXEC = true }, 0o600);
                try Fs.ok(rc);
                held = @intCast(rc);
                if (kind == .file) try std.testing.expectEqual(content.len, linux.write(held, content.ptr, content.len));
            },
            .fifo => try Fs.ok(linux.mknod(file, linux.S.IFIFO | 0o600, 0)),
            .directory => try Fs.ok(linux.mkdir(file, 0o700)),
            .missing => {},
        }
        defer {
            if (held >= 0) _ = linux.close(held);
            _ = if (kind == .directory) linux.rmdir(file) else linux.unlink(file);
        }

        var link_buf: [1024]u8 = undefined;
        const link = fs.path(&link_buf, "{s}/link", .{from.dir});
        defer _ = linux.unlink(link);
        var asked_buf: [1024]u8 = undefined;
        const asked: [:0]const u8 = switch (route) {
            .direct => file,
            .file_link => blk: {
                try Fs.ok(linux.symlink(file, link));
                break :blk link;
            },
            .dir_link => blk: {
                var dir_buf: [1024]u8 = undefined;
                try Fs.ok(linux.symlink(fs.path(&dir_buf, "{s}", .{place.dir}), link));
                break :blk fs.path(&asked_buf, "{s}/link/m.bin", .{from.dir});
            },
            .proc_fd => if (held < 0) file else try std.fmt.bufPrintSentinel(&asked_buf, "/proc/self/fd/{d}", .{held}, 0),
            .dotdot => fs.path(&asked_buf, "extra/../{s}/m.bin", .{place.dir}),
        };

        const want = kind == .file and route != .dotdot and switch (place.by) {
            .home => has_home,
            .extra => extra == .set,
            .nobody => false,
        };
        var got = MappedFile.open(asked, allowed);
        defer if (got) |*g| g.close();
        try std.testing.expectEqual(want, got != null);
        if (got) |g| try std.testing.expectEqualSlices(u8, content, g.bytes);
        if (want) mapped.getPtr(route).* += 1 else if (kind == .file) refused.getPtr(route).* += 1;
    }
    // The seeds are fixed, so these cannot miss at random.
    for (std.enums.values(Route)) |route| {
        try std.testing.expect(refused.get(route) > 0);
        if (route != .dotdot) try std.testing.expect(mapped.get(route) > 0);
    }

    try std.testing.expect(Allowlist.inside(Allowlist.store, "/gnu/store/abc-model/m.gguf"));
    try std.testing.expect(!Allowlist.inside(Allowlist.store, "/gnu/store-other/m.gguf"));
}
