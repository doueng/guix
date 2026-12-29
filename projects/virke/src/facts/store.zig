//! Single-writer storage engine (factd): hot append-only segment, pre-hashed
//! snabb leaf arena, batch CRC32C crash recovery, seqlock watermark publishing,
//! sorted EAVT/AVET segment sealing, A/B double-buffered manifest, and physical
//! tombstone compaction.
const std = @import("std");
const linux = std.os.linux;
const sys = @import("sys");
const fmt = @import("format.zig");
const privacy = @import("privacy.zig");
const ring = @import("ring.zig");
const fsmod = @import("fs.zig");
const rollup = @import("rollup.zig");

pub const StoreError = error{
    DirCreateFailed,
    OpenFailed,
    WriteFailed,
    TruncateFailed,
    MmapFailed,
    SyncFailed,
    RenameFailed,
    CorruptManifest,
    CorruptSegment,
    SegmentFull,
    DictFull,
    PrivacyViolation,
    TooManySegments,
    PathTooLong,
    OutOfMemory,
    /// The disk (or quota) is full. Nothing acknowledged is lost; the call
    /// can be retried once there is room.
    NoSpaceLeft,
    /// Only from a simulated Fs: the simulated process died during the call.
    Crashed,
};

/// Which clock a datom's tx_ns comes from.
pub const TxClock = enum {
    /// The store stamps every datom with its own wall clock, strictly
    /// increasing across batches and restarts, so a time range is a range of
    /// arrival. What the producer stamped is kept beside it (producer_ns).
    server,
    /// tx_ns is what the producer stamped (the store's clock when it stamped
    /// 0), as stores before the server clock did. For imports and replays
    /// whose times are history, not arrival.
    producer,
};

pub const StoreConfig = struct {
    /// Maximum datoms in a hot segment before sealing (~16 MB default total).
    hot_max_datoms: u32 = 131072,
    /// Maximum leaf/blob arena bytes in a hot segment.
    hot_max_arena: u64 = 8 * 1024 * 1024,
    /// Maximum interned attributes per segment.
    hot_max_dict: u32 = 4096,
    /// Maximum batch check entries in a hot segment.
    hot_max_batches: u32 = 16384,
    /// Maximum age of a hot segment in nanoseconds before auto-seal (default 1 hour).
    hot_max_age_ns: i64 = 3600 * std.time.ns_per_s,
    /// Whether to fsync manifest/sealed files (true in prod, can be disabled in fast fuzz loops).
    fsync_enabled: bool = true,
    /// false seals as older stores did (arrival order, no flag), so
    /// tests can prove readers still answer from segments already on disk.
    sort_tlog_at_seal: bool = true,
    /// Layout of new sealed segments: FORMAT_VERSION_V2, or FORMAT_VERSION to
    /// fall back to one that readers built before v2 can open.
    seal_version: u32 = fmt.FORMAT_VERSION_V2,
    tx_clock: TxClock = .server,
    /// Where files live; a simulation passes its own to inject faults.
    fs: fsmod.Fs = fsmod.real,
};

pub const InputDatom = struct {
    tx_ns: i64,
    entity: u64,
    attr_ns: []const u8,
    attr_name: []const u8,
    val_kind: fmt.ValKind,
    val_raw: u64 = 0,
    /// For snabb_leaf: raw UTF-8 string bytes (when val_raw == SNABB_TAG_STRING),
    /// 8-byte little-endian i64 (when val_raw == SNABB_TAG_LONG),
    /// 8-byte little-endian f64 (when val_raw == SNABB_TAG_DOUBLE).
    /// For flat_blob: raw FBBFLAT1 frame bytes.
    /// For kw_id: "ns\x00name" or raw kw bytes (val_raw ignored if payload non-empty).
    payload: []const u8 = &.{},
    op: fmt.OpKind = .assert,
    producer: u16 = 0,
    flags: u32 = 0,
};

fn ioErr(e: fsmod.Error, step: StoreError) StoreError {
    return switch (e) {
        error.NoSpaceLeft => error.NoSpaceLeft,
        error.Crashed => error.Crashed,
        else => step,
    };
}

pub fn formatSegPath(buf: []u8, dir: []const u8, seg_id: u64, ext: []const u8) StoreError![]const u8 {
    return std.fmt.bufPrint(buf, "{s}/seg-{d:0>6}.{s}", .{ dir, seg_id, ext }) catch return error.PathTooLong;
}

pub fn formatManifestPath(buf: []u8, dir: []const u8) StoreError![]const u8 {
    return std.fmt.bufPrint(buf, "{s}/manifest.bin", .{dir}) catch return error.PathTooLong;
}

pub const LoadedManifest = struct { slot: fmt.ManifestSlot, active_idx: u1 };

pub fn loadManifestSlot(dir: []const u8) StoreError!?LoadedManifest {
    return loadManifestSlotFs(fsmod.real, dir);
}

pub fn loadManifestSlotFs(fs: fsmod.Fs, dir: []const u8) StoreError!?LoadedManifest {
    var path_buf: [sys.max_path_bytes]u8 = undefined;
    const mpath = try formatManifestPath(&path_buf, dir);
    const fd = fs.open(mpath, .read) catch |e| switch (e) {
        error.FileNotFound => return null,
        else => return ioErr(e, error.OpenFailed),
    };
    defer fs.close(fd);

    var raw: [2 * fmt.PAGE_SIZE]u8 align(fmt.PAGE_SIZE) = undefined;
    var read_total: usize = 0;
    while (read_total < raw.len) {
        const n = fs.pread(fd, raw[read_total..], read_total) catch |e| return ioErr(e, error.OpenFailed);
        if (n == 0) break;
        read_total += n;
    }
    if (read_total < fmt.PAGE_SIZE) return null;

    var best_idx: ?u1 = null;
    var best_slot: fmt.ManifestSlot = undefined;
    for ([_]u1{ 0, 1 }) |idx| {
        const off = @as(usize, idx) * fmt.PAGE_SIZE;
        if (off + fmt.PAGE_SIZE > read_total) continue;
        const slot: *const fmt.ManifestSlot = @ptrCast(@alignCast(&raw[off]));
        if (!std.mem.eql(u8, &slot.magic, &fmt.MANIFEST_MAGIC)) continue;
        if (slot.version != fmt.FORMAT_VERSION) continue;
        if (slot.seg_count > fmt.MAX_MANIFEST_SEGS) continue;
        if (slot.crc32 != fmt.manifestSlotCrc(slot)) continue;
        if (best_idx == null or slot.gen > best_slot.gen) {
            best_idx = idx;
            best_slot = slot.*;
        }
    }
    if (best_idx) |idx| {
        return .{ .slot = best_slot, .active_idx = idx };
    }
    return error.CorruptManifest;
}

pub const StoreWriter = struct {
    gpa: std.mem.Allocator,
    dir: []u8,
    cfg: StoreConfig,
    fs: fsmod.Fs,
    manifest_fd: fsmod.Handle,
    manifest: fmt.ManifestSlot,
    active_slot_idx: u1,

    hot_fd: fsmod.Handle = -1,
    hot_map: ?[]align(std.heap.page_size_min) u8 = null,
    hot_hdr: ?*fmt.SegmentHeader = null,
    hot_created_ns: i64 = 0,
    /// The last tx_ns the server clock handed out; the next is past it even
    /// when the wall clock steps back.
    last_tx_ns: i64 = 0,
    /// persistManifest wrote a slot whose sync failed; ensureHot retries it.
    manifest_sync_pending: bool = false,
    /// The hot segment a seal superseded but could not unlink before its
    /// manifest was durable.
    superseded_hot: ?u64 = null,
    /// Sealed segments replaced by a merge/forget whose manifest write landed
    /// in the page cache while its fsync failed; unlinked once durable.
    superseded_sealed: std.ArrayListUnmanaged(u64) = .empty,

    attr_map: std.StringHashMapUnmanaged(u32) = .{},
    attr_keys: std.ArrayListUnmanaged([]u8) = .empty,

    rejected_privacy: u64 = 0,
    recovered_dropped_batches: u64 = 0,

    pub fn open(gpa: std.mem.Allocator, dir: []const u8, cfg: StoreConfig) StoreError!StoreWriter {
        const fs = cfg.fs;
        fs.mkdirp(dir) catch |e| return ioErr(e, error.DirCreateFailed);
        const dir_copy = gpa.dupe(u8, dir) catch return error.OutOfMemory;
        errdefer gpa.free(dir_copy);

        var mpath_buf: [sys.max_path_bytes]u8 = undefined;
        const mpath = try formatManifestPath(&mpath_buf, dir);
        const mfd = fs.open(mpath, .create) catch |e| return ioErr(e, error.OpenFailed);
        errdefer fs.close(mfd);

        var self = StoreWriter{
            .gpa = gpa,
            .dir = dir_copy,
            .cfg = cfg,
            .fs = fs,
            .manifest_fd = mfd,
            .manifest = std.mem.zeroes(fmt.ManifestSlot),
            .active_slot_idx = 0,
        };

        const loaded = try loadManifestSlotFs(fs, dir);

        if (loaded) |l| {
            self.manifest = l.slot;
            self.active_slot_idx = l.active_idx;
            errdefer {
                self.unmapHot();
                self.clearAttrMap();
                self.attr_map.deinit(gpa);
                self.attr_keys.deinit(gpa);
                self.superseded_sealed.deinit(gpa);
            }
            if (cfg.fsync_enabled) try self.settleSlot(&l.slot);
            self.openOrRecoverHotSegment(self.manifest.hot_seg_id) catch |e| switch (e) {
                error.NoSpaceLeft => {},
                else => return e,
            };
            if (self.manifest.last_server_tx_ns > 0) {
                self.last_tx_ns = @max(self.last_tx_ns, self.manifest.last_server_tx_ns);
            } else if (self.manifest.seg_count > 0) {
                var sealed_server_tx_ns: i64 = 0;
                for (self.manifest.segments[0..self.manifest.seg_count]) |entry| {
                    if (entry.max_tx_ns <= sealed_server_tx_ns) continue;
                    var pbuf: [sys.max_path_bytes]u8 = undefined;
                    const path = try formatSegPath(&pbuf, self.dir, entry.seg_id, "sealed");
                    const sfd = self.fs.open(path, .read) catch |e| return ioErr(e, error.OpenFailed);
                    defer self.fs.close(sfd);
                    var fbuf: [4]u8 = undefined;
                    const n = self.fs.pread(sfd, &fbuf, @offsetOf(fmt.SegmentHeader, "flags")) catch |e| return ioErr(e, error.OpenFailed);
                    if (n == 4 and (std.mem.readInt(u32, &fbuf, .little) & fmt.SEG_FLAG_SERVER_TX_NS) != 0) {
                        sealed_server_tx_ns = entry.max_tx_ns;
                    }
                }
                self.manifest.last_server_tx_ns = sealed_server_tx_ns;
                self.last_tx_ns = @max(self.last_tx_ns, sealed_server_tx_ns);
            }
            try self.removeOrphans();
        } else {
            fs.truncate(mfd, 2 * fmt.PAGE_SIZE) catch |e| return ioErr(e, error.TruncateFailed);
            self.manifest.magic = fmt.MANIFEST_MAGIC;
            self.manifest.version = fmt.FORMAT_VERSION;
            self.manifest.gen = 1;
            self.manifest.next_seg_id = 2;
            self.manifest.next_tx_seq = 1;
            self.manifest.hot_seg_id = 1;
            self.manifest.hot_min_tx_seq = 1;
            try self.createFreshHotSegment(1);
            errdefer self.unmapHot();
            const empty = std.mem.zeroes(fmt.ManifestSlot);
            try self.persistManifest(&empty);
        }

        return self;
    }

    pub fn close(self: *StoreWriter) void {
        self.unmapHot();
        self.clearAttrMap();
        self.attr_map.deinit(self.gpa);
        self.attr_keys.deinit(self.gpa);
        self.superseded_sealed.deinit(self.gpa);
        if (self.manifest_fd >= 0) {
            self.fs.close(self.manifest_fd);
            self.manifest_fd = -1;
        }
        self.gpa.free(self.dir);
    }

    fn clearAttrMap(self: *StoreWriter) void {
        for (self.attr_keys.items) |k| self.gpa.free(k);
        self.attr_keys.clearRetainingCapacity();
        self.attr_map.clearRetainingCapacity();
    }

    fn unmapHot(self: *StoreWriter) void {
        if (self.hot_map) |m| {
            self.fs.unmap(m);
            self.hot_map = null;
            self.hot_hdr = null;
        }
        if (self.hot_fd >= 0) {
            self.fs.close(self.hot_fd);
            self.hot_fd = -1;
        }
    }

    fn hotTotalBytes(cfg: StoreConfig) struct {
        tlog_off: u64,
        arena_off: u64,
        dict_off: u64,
        checks_off: u64,
        src_off: u64,
        total_len: usize,
    } {
        const tlog_off: usize = fmt.PAGE_SIZE;
        const tlog_bytes = fmt.alignPage(@as(usize, cfg.hot_max_datoms) * @sizeOf(fmt.Datom));
        const arena_off = tlog_off + tlog_bytes;
        const arena_bytes = fmt.alignPage(@intCast(cfg.hot_max_arena));
        const dict_off = arena_off + arena_bytes;
        const dict_bytes = fmt.alignPage(@as(usize, cfg.hot_max_dict) * @sizeOf(fmt.DictSlot));
        const checks_off = dict_off + dict_bytes;
        const checks_bytes = fmt.alignPage(@as(usize, cfg.hot_max_batches) * @sizeOf(fmt.BatchCheck));
        const src_off = checks_off + checks_bytes;
        const src_bytes = fmt.alignPage(@as(usize, cfg.hot_max_datoms) * @sizeOf(i64)) +
            fmt.alignPage(@as(usize, cfg.hot_max_batches) * @sizeOf(u32));
        return .{
            .tlog_off = tlog_off,
            .arena_off = arena_off,
            .dict_off = dict_off,
            .checks_off = checks_off,
            .src_off = src_off,
            .total_len = src_off + src_bytes,
        };
    }

    fn createFreshHotSegment(self: *StoreWriter, seg_id: u64) StoreError!void {
        self.unmapHot();
        self.clearAttrMap();

        var pbuf: [sys.max_path_bytes]u8 = undefined;
        const path = try formatSegPath(&pbuf, self.dir, seg_id, "hot");
        const fd = self.fs.open(path, .create_trunc) catch |e| return ioErr(e, error.OpenFailed);
        errdefer self.fs.close(fd);

        const layout = hotTotalBytes(self.cfg);
        self.fs.truncate(fd, layout.total_len) catch |e| return ioErr(e, error.TruncateFailed);

        if (self.cfg.fsync_enabled) self.fs.syncDir(self.dir) catch |e| return ioErr(e, error.SyncFailed);
        const base = (self.fs.map(fd, layout.total_len, true) catch |e| return ioErr(e, error.MmapFailed)).ptr;

        const hdr: *fmt.SegmentHeader = @ptrCast(base);
        @memset(base[0..fmt.PAGE_SIZE], 0);
        hdr.magic = fmt.SEG_MAGIC;
        hdr.version = fmt.FORMAT_VERSION;
        hdr.state = fmt.SEG_STATE_HOT;
        hdr.seg_id = seg_id;
        hdr.commit_seq = 0;
        hdr.tlog_off = layout.tlog_off;
        hdr.arena_off = layout.arena_off;
        hdr.dict_off = layout.dict_off;
        hdr.eavt_off = layout.checks_off;
        hdr.src_off = layout.src_off;
        hdr.flags = fmt.SEG_FLAG_PRODUCER_NS_V2 | fmt.SEG_FLAG_TOMBSTONE_TRACKED | (if (self.cfg.tx_clock == .server) fmt.SEG_FLAG_SERVER_TX_NS else 0);
        hdr.max_datoms = self.cfg.hot_max_datoms;
        hdr.max_arena = self.cfg.hot_max_arena;
        hdr.max_dict = self.cfg.hot_max_dict;
        hdr.min_tx_ns = std.math.maxInt(i64);
        hdr.max_tx_ns = std.math.minInt(i64);
        hdr.min_tx_seq = std.math.maxInt(u64);
        hdr.max_tx_seq = 0;

        self.hot_fd = fd;
        self.hot_map = base[0..layout.total_len];
        self.hot_hdr = hdr;
        self.hot_created_ns = self.fs.nowNs();
    }

    fn mapSealed(self: *StoreWriter, path: []const u8) StoreError![]align(std.heap.page_size_min) u8 {
        const fd = self.fs.open(path, .read) catch |e| return ioErr(e, error.OpenFailed);
        defer self.fs.close(fd);
        const size = self.fs.size(fd) catch |e| return ioErr(e, error.OpenFailed);
        if (size < fmt.PAGE_SIZE) return error.CorruptSegment;
        return self.fs.map(fd, @intCast(size), false) catch |e| ioErr(e, error.MmapFailed);
    }

    fn removeOrphans(self: *StoreWriter) StoreError!void {
        const Collect = struct {
            gpa: std.mem.Allocator,
            names: std.ArrayListUnmanaged([]u8) = .empty,
            oom: bool = false,
            fn add(ctx: *anyopaque, name: []const u8) void {
                const c: *@This() = @ptrCast(@alignCast(ctx));
                if (!std.mem.startsWith(u8, name, "seg-")) return;
                const copy = c.gpa.dupe(u8, name) catch {
                    c.oom = true;
                    return;
                };
                c.names.append(c.gpa, copy) catch {
                    c.gpa.free(copy);
                    c.oom = true;
                };
            }
        };
        var c: Collect = .{ .gpa = self.gpa };
        defer {
            for (c.names.items) |n| self.gpa.free(n);
            c.names.deinit(self.gpa);
        }
        self.fs.list(self.dir, &c, Collect.add) catch |e| return ioErr(e, error.OpenFailed);
        if (c.oom) return error.OutOfMemory;
        for (c.names.items) |name| {
            const dot = std.mem.indexOfScalar(u8, name, '.') orelse continue;
            const id = std.fmt.parseInt(u64, name["seg-".len..dot], 10) catch continue;
            const ext = name[dot + 1 ..];
            const keep = if (std.mem.eql(u8, ext, "hot"))
                id == self.manifest.hot_seg_id
            else if (std.mem.eql(u8, ext, "sealed")) blk: {
                for (self.manifest.segments[0..self.manifest.seg_count]) |s| {
                    if (s.seg_id == id) break :blk true;
                }
                break :blk false;
            } else !std.mem.eql(u8, ext, "sealed.tmp");
            if (keep) continue;
            var pbuf: [sys.max_path_bytes]u8 = undefined;
            const path = std.fmt.bufPrint(&pbuf, "{s}/{s}", .{ self.dir, name }) catch continue;
            self.fs.unlink(path) catch |e| if (e == error.Crashed) return error.Crashed;
        }
    }

    fn ensureHot(self: *StoreWriter) StoreError!void {
        if (self.manifest_sync_pending) {
            try self.settleSlot(&self.manifest);
            try self.dropSupersededHot();
        }
        if (self.hot_hdr == null) try self.createFreshHotSegment(self.manifest.hot_seg_id);
    }

    fn settleSlot(self: *StoreWriter, slot: *const fmt.ManifestSlot) StoreError!void {
        var out = slot.*;
        out.crc32 = fmt.manifestSlotCrc(&out);
        const off: u64 = @as(u64, self.active_slot_idx) * fmt.PAGE_SIZE;
        self.fs.pwrite(self.manifest_fd, std.mem.asBytes(&out), off) catch |e| return ioErr(e, error.WriteFailed);
        self.fs.sync(self.manifest_fd) catch |e| return ioErr(e, error.SyncFailed);
        self.manifest_sync_pending = false;
    }

    fn dropSupersededHot(self: *StoreWriter) StoreError!void {
        if (self.superseded_hot) |id| {
            var buf: [sys.max_path_bytes]u8 = undefined;
            self.fs.unlink(try formatSegPath(&buf, self.dir, id, "hot")) catch |e| if (e == error.Crashed) return error.Crashed;
            self.superseded_hot = null;
        }
        while (self.superseded_sealed.items.len > 0) {
            const id = self.superseded_sealed.items[self.superseded_sealed.items.len - 1];
            var buf: [sys.max_path_bytes]u8 = undefined;
            self.fs.unlink(try formatSegPath(&buf, self.dir, id, "sealed")) catch |e| if (e == error.Crashed) return error.Crashed;
            _ = self.superseded_sealed.pop();
        }
    }

    fn openOrRecoverHotSegment(self: *StoreWriter, seg_id: u64) StoreError!void {
        var pbuf: [sys.max_path_bytes]u8 = undefined;
        const path = try formatSegPath(&pbuf, self.dir, seg_id, "hot");
        const fd = self.fs.open(path, .read_write) catch |e| switch (e) {
            error.FileNotFound => return self.createFreshHotSegment(seg_id),
            else => return ioErr(e, error.OpenFailed),
        };
        var fd_open = true;
        errdefer if (fd_open) self.fs.close(fd);

        const size = self.fs.size(fd) catch |e| return ioErr(e, error.OpenFailed);
        if (size < fmt.PAGE_SIZE) {
            self.fs.close(fd);
            fd_open = false;
            return self.createFreshHotSegment(seg_id);
        }
        const total_len: usize = @intCast(size);
        const mapped = self.fs.map(fd, total_len, true) catch |e| return ioErr(e, error.MmapFailed);
        var map_open = true;
        errdefer if (map_open) self.fs.unmap(mapped);
        const base = mapped.ptr;

        const hdr: *fmt.SegmentHeader = @ptrCast(base);
        if (!std.mem.eql(u8, &hdr.magic, &fmt.SEG_MAGIC) or hdr.version != fmt.FORMAT_VERSION or hdr.state != fmt.SEG_STATE_HOT) {
            self.fs.unmap(mapped);
            map_open = false;
            self.fs.close(fd);
            fd_open = false;
            return self.createFreshHotSegment(seg_id);
        }
        const src = hotSrcColumn(hdr, base, total_len);
        const dict_log = if (src != null) hotDictLog(hdr, base, total_len) else null;
        const dict_base: [*]const fmt.DictSlot = @ptrCast(@alignCast(base + @as(usize, @intCast(hdr.dict_off))));
        var logged_dict: u32 = 0;

        const tlog_base: [*]const fmt.Datom = @ptrCast(@alignCast(base + @as(usize, @intCast(hdr.tlog_off))));
        const arena_base: [*]const u8 = base + @as(usize, @intCast(hdr.arena_off));
        const checks_off: usize = @intCast(hdr.eavt_off);
        const max_checks = hotBatchCap(hdr, base, total_len);
        const checks: [*]const fmt.BatchCheck = @ptrCast(@alignCast(base + checks_off));

        var valid_datoms: u64 = 0;
        var valid_arena: u64 = 0;
        var valid_batches: u32 = 0;
        var min_ns: i64 = std.math.maxInt(i64);
        var max_ns: i64 = std.math.minInt(i64);
        var min_seq: u64 = std.math.maxInt(u64);
        var max_seq: u64 = 0;
        var max_attr_plus_1: u32 = 0;

        var bi: usize = 0;
        while (bi < max_checks) : (bi += 1) {
            const bc = checks[bi];
            if (bc.magic != fmt.BATCH_MAGIC) break;
            if (bc.datom_count == 0) break;
            if (valid_datoms + bc.datom_count > hdr.max_datoms) break;
            if (valid_arena + bc.arena_bytes > hdr.max_arena) break;

            var crc_state = fmt.Crc32c.init();
            const d_slice = tlog_base[@intCast(valid_datoms)..@intCast(valid_datoms + bc.datom_count)];
            crc_state.update(std.mem.sliceAsBytes(d_slice));
            crc_state.update(arena_base[@intCast(valid_arena)..@intCast(valid_arena + bc.arena_bytes)]);
            if (src) |s| crc_state.update(std.mem.sliceAsBytes(s[@intCast(valid_datoms)..@intCast(valid_datoms + bc.datom_count)]));
            var dict_after = logged_dict;
            if (dict_log) |dl| {
                if (bi >= dl.len) break;
                dict_after = dl[bi];
                if (dict_after < logged_dict or dict_after > hdr.max_dict) break;
                crc_state.update(std.mem.sliceAsBytes(dict_base[logged_dict..dict_after]));
                crc_state.update(std.mem.asBytes(&dl[bi]));
            }
            if (crc_state.final() != bc.crc32) {
                self.recovered_dropped_batches += 1;
                break;
            }

            for (d_slice) |d| {
                if (d.tx_ns < min_ns) min_ns = d.tx_ns;
                if (d.tx_ns > max_ns) max_ns = d.tx_ns;
                if (d.tx_seq < min_seq) min_seq = d.tx_seq;
                if (d.tx_seq > max_seq) max_seq = d.tx_seq;
                if (d.attr_id + 1 > max_attr_plus_1) max_attr_plus_1 = d.attr_id + 1;
            }
            valid_datoms += bc.datom_count;
            valid_arena += bc.arena_bytes;
            valid_batches += 1;
            logged_dict = dict_after;
        }

        if (bi < max_checks) {
            const bad_check: *fmt.BatchCheck = @ptrCast(@alignCast(base + checks_off + bi * @sizeOf(fmt.BatchCheck)));
            bad_check.* = std.mem.zeroes(fmt.BatchCheck);
        }

        var seq = @atomicLoad(u64, &hdr.commit_seq, .monotonic);
        if ((seq & 1) != 0) seq += 1;
        @atomicStore(u64, &hdr.commit_seq, seq + 1, .release);
        hdr.datom_count = valid_datoms;
        hdr.arena_used = valid_arena;
        hdr.batch_count = valid_batches;
        if (dict_log != null) hdr.dict_count = logged_dict else if (hdr.dict_count > hdr.max_dict) hdr.dict_count = max_attr_plus_1;
        const dict_slots: [*]const fmt.DictSlot = @ptrCast(@alignCast(base + @as(usize, @intCast(hdr.dict_off))));
        var valid_dict: u32 = 0;
        while (valid_dict < hdr.dict_count and valid_dict < hdr.max_dict) : (valid_dict += 1) {
            const ds = dict_slots[valid_dict];
            if (@as(u64, ds.str_off) + ds.ns_len + ds.name_len > valid_arena) break;
        }
        hdr.dict_count = valid_dict;
        hdr.min_tx_ns = min_ns;
        hdr.max_tx_ns = max_ns;
        hdr.min_tx_seq = min_seq;
        hdr.max_tx_seq = max_seq;
        {
            var rec_has_tomb = false;
            for (tlog_base[0..@intCast(valid_datoms)]) |d| {
                if (d.op == .tombstone) {
                    rec_has_tomb = true;
                    break;
                }
            }
            hdr.flags |= fmt.SEG_FLAG_TOMBSTONE_TRACKED;
            if (rec_has_tomb) hdr.flags |= fmt.SEG_FLAG_HAS_TOMBSTONES else hdr.flags &= ~fmt.SEG_FLAG_HAS_TOMBSTONES;
        }
        @atomicStore(u64, &hdr.commit_seq, seq + 2, .release);

        if (max_seq >= self.manifest.next_tx_seq) {
            self.manifest.next_tx_seq = max_seq + 1;
        }

        self.hot_fd = fd;
        fd_open = false;
        self.hot_map = base[0..total_len];
        map_open = false;
        self.hot_hdr = hdr;
        self.hot_created_ns = if (valid_datoms > 0) min_ns else self.fs.nowNs();
        if (valid_datoms > 0 and hdr.flags & fmt.SEG_FLAG_SERVER_TX_NS != 0) self.last_tx_ns = @max(self.last_tx_ns, max_ns);

        self.clearAttrMap();
        var ai: u32 = 0;
        while (ai < valid_dict) : (ai += 1) {
            const ds = dict_slots[ai];
            const ns = arena_base[ds.str_off .. ds.str_off + ds.ns_len];
            const name = arena_base[ds.str_off + ds.ns_len .. ds.str_off + ds.ns_len + ds.name_len];
            try self.rememberAttrKey(ns, name, ai);
        }
    }

    fn hotSrcColumn(hdr: *const fmt.SegmentHeader, base: [*]align(std.heap.page_size_min) u8, len: usize) ?[]i64 {
        const src_off = fmt.segmentSrcOff(hdr);
        if (src_off < fmt.PAGE_SIZE) return null;
        const off: usize = @intCast(src_off);
        const n: usize = @intCast(hdr.max_datoms);
        if (off % 8 != 0 or off > len or n * @sizeOf(i64) > len - off) return null;
        return @as([*]i64, @ptrCast(@alignCast(base + off)))[0..n];
    }

    fn hotDictLog(hdr: *const fmt.SegmentHeader, base: [*]align(std.heap.page_size_min) u8, len: usize) ?[]u32 {
        const src_off = fmt.segmentSrcOff(hdr);
        if (src_off < fmt.PAGE_SIZE) return null;
        const src_bytes = fmt.alignPage(@as(usize, @intCast(hdr.max_datoms)) * @sizeOf(i64));
        const off_u64 = src_off +| src_bytes;
        if (off_u64 > len) return null;
        const off: usize = @intCast(off_u64);
        if (off % @alignOf(u32) != 0) return null;
        return @as([*]u32, @ptrCast(@alignCast(base + off)))[0 .. (len - off) / @sizeOf(u32)];
    }

    fn hotBatchCap(hdr: *const fmt.SegmentHeader, base: [*]align(std.heap.page_size_min) u8, len: usize) usize {
        const checks: usize = @intCast(hdr.eavt_off);
        const src_off = fmt.segmentSrcOff(hdr);
        const end: usize = if (src_off >= fmt.PAGE_SIZE) @intCast(src_off) else len;
        if (end < checks) return 0;
        const cap = (end - checks) / @sizeOf(fmt.BatchCheck);
        return if (hotDictLog(hdr, base, len)) |dl| @min(cap, dl.len) else cap;
    }

    fn rememberAttrKey(self: *StoreWriter, ns: []const u8, name: []const u8, id: u32) StoreError!void {
        const key = self.gpa.alloc(u8, ns.len + 1 + name.len) catch return error.OutOfMemory;
        errdefer self.gpa.free(key);
        @memcpy(key[0..ns.len], ns);
        key[ns.len] = 0;
        @memcpy(key[ns.len + 1 ..], name);
        self.attr_keys.ensureUnusedCapacity(self.gpa, 1) catch return error.OutOfMemory;
        self.attr_map.ensureUnusedCapacity(self.gpa, 1) catch return error.OutOfMemory;
        self.attr_keys.appendAssumeCapacity(key);
        self.attr_map.putAssumeCapacity(key, id);
    }

    fn forgetAttrsFrom(self: *StoreWriter, committed: u32) void {
        while (self.attr_keys.items.len > committed) {
            const key = self.attr_keys.pop().?;
            _ = self.attr_map.remove(key);
            self.gpa.free(key);
        }
    }

    fn internAttr(
        self: *StoreWriter,
        ns: []const u8,
        name: []const u8,
        arena_base: [*]u8,
        arena_cursor: *u64,
        max_arena: u64,
        dict_slots: [*]fmt.DictSlot,
        dict_cursor: *u32,
        max_dict: u32,
    ) StoreError!u32 {
        var stack_key: [256]u8 = undefined;
        const need_key = ns.len + 1 + name.len;
        if (need_key <= stack_key.len) {
            @memcpy(stack_key[0..ns.len], ns);
            stack_key[ns.len] = 0;
            @memcpy(stack_key[ns.len + 1 .. need_key], name);
            if (self.attr_map.get(stack_key[0..need_key])) |id| return id;
        } else {
            const tmp = self.gpa.alloc(u8, need_key) catch return error.OutOfMemory;
            defer self.gpa.free(tmp);
            @memcpy(tmp[0..ns.len], ns);
            tmp[ns.len] = 0;
            @memcpy(tmp[ns.len + 1 ..], name);
            if (self.attr_map.get(tmp)) |id| return id;
        }

        if (dict_cursor.* >= max_dict) return error.DictFull;
        const off = fmt.align8(@intCast(arena_cursor.*));
        const total_str = ns.len + name.len;
        if (off + total_str > max_arena) return error.SegmentFull;

        @memcpy(arena_base[off .. off + ns.len], ns);
        @memcpy(arena_base[off + ns.len .. off + total_str], name);
        arena_cursor.* = @intCast(fmt.align8(off + total_str));

        const id = dict_cursor.*;
        dict_slots[id] = .{
            .str_off = @intCast(off),
            .ns_len = @intCast(ns.len),
            .name_len = @intCast(name.len),
        };
        dict_cursor.* = id + 1;
        try self.rememberAttrKey(ns, name, id);
        return id;
    }

    fn writePreHashedLeaf(
        arena_base: [*]u8,
        arena_cursor: *u64,
        max_arena: u64,
        tag_hint: u64,
        payload: []const u8,
    ) StoreError!struct { off: u64, len: u32 } {
        const off = fmt.align8(@intCast(arena_cursor.*));
        switch (tag_hint) {
            fmt.SNABB_TAG_STRING => {
                const need = @sizeOf(fmt.SnabbStr) + payload.len;
                if (off + need > max_arena) return error.SegmentFull;
                const hu = fmt.utf8JavaHashAndUnits(payload);
                const s: *fmt.SnabbStr = @ptrCast(@alignCast(arena_base + off));
                s.* = .{
                    .h = .{
                        .tag = fmt.SNABB_TAG_STRING,
                        .flags = fmt.SNABB_FLAG_HASHED,
                        .aux = 0,
                        .hash = hu.hash,
                    },
                    .len = @intCast(payload.len),
                    .units = hu.units,
                };
                if (payload.len > 0) {
                    @memcpy(arena_base[off + @sizeOf(fmt.SnabbStr) .. off + need], payload);
                }
                arena_cursor.* = @intCast(fmt.align8(off + need));
                return .{ .off = @intCast(off), .len = @intCast(need) };
            },
            fmt.SNABB_TAG_DOUBLE => {
                if (payload.len < 8) return error.CorruptSegment;
                const need = @sizeOf(fmt.SnabbDouble);
                if (off + need > max_arena) return error.SegmentFull;
                const d_bits = std.mem.readInt(u64, payload[0..8], .little);
                const d_val: f64 = @bitCast(d_bits);
                const obj: *fmt.SnabbDouble = @ptrCast(@alignCast(arena_base + off));
                obj.* = .{
                    .h = .{
                        .tag = fmt.SNABB_TAG_DOUBLE,
                        .flags = fmt.SNABB_FLAG_HASHED,
                        .aux = 0,
                        .hash = fmt.snabbHashDouble(d_val),
                    },
                    .v = d_val,
                };
                arena_cursor.* = @intCast(fmt.align8(off + need));
                return .{ .off = @intCast(off), .len = @intCast(need) };
            },
            fmt.SNABB_TAG_LONG => {
                if (payload.len < 8) return error.CorruptSegment;
                const need = @sizeOf(fmt.SnabbLong);
                if (off + need > max_arena) return error.SegmentFull;
                const l_val = std.mem.readInt(i64, payload[0..8], .little);
                const obj: *fmt.SnabbLong = @ptrCast(@alignCast(arena_base + off));
                obj.* = .{
                    .h = .{
                        .tag = fmt.SNABB_TAG_LONG,
                        .flags = fmt.SNABB_FLAG_HASHED,
                        .aux = 0,
                        .hash = fmt.snabbHashLong(l_val),
                    },
                    .v = l_val,
                };
                arena_cursor.* = @intCast(fmt.align8(off + need));
                return .{ .off = @intCast(off), .len = @intCast(need) };
            },
            else => return error.CorruptSegment,
        }
    }

    /// Appends a batch of datoms atomically to the hot segment, sealing first if needed.
    /// Returns the highest assigned `tx_seq` (or 0 if all items were privacy-filtered).
    pub fn appendBatch(self: *StoreWriter, items: []const InputDatom, durable_sync: bool) StoreError!u64 {
        if (items.len == 0) return 0;
        try self.ensureHot();

        const hdr_check = self.hot_hdr.?;
        var est_arena: u64 = 0;
        for (items) |it| {
            est_arena += fmt.align8(it.attr_ns.len + it.attr_name.len) + fmt.align8(it.payload.len + 32);
        }
        const now_ns: i64 = self.fs.nowNs();
        const age_exceeded = hdr_check.datom_count > 0 and (now_ns - self.hot_created_ns >= self.cfg.hot_max_age_ns);
        const space_exceeded =
            hdr_check.datom_count + items.len > hdr_check.max_datoms or
            hdr_check.arena_used + est_arena > hdr_check.max_arena or
            hdr_check.batch_count + 1 >= @min(self.cfg.hot_max_batches, hotBatchCap(hdr_check, self.hot_map.?.ptr, self.hot_map.?.len));

        if (age_exceeded or space_exceeded) {
            if (hdr_check.datom_count > 0) {
                try self.sealCurrentHot();
            }
        }

        const hdr = self.hot_hdr.?;
        const map = self.hot_map.?;
        const committed_dict = hdr.dict_count;
        const committed_next_tx_seq = self.manifest.next_tx_seq;
        const committed_last_tx_ns = self.last_tx_ns;
        errdefer {
            self.forgetAttrsFrom(committed_dict);
            self.manifest.next_tx_seq = committed_next_tx_seq;
            self.last_tx_ns = committed_last_tx_ns;
        }
        const src_col = hotSrcColumn(hdr, map.ptr, map.len);
        const tlog_base: [*]fmt.Datom = @ptrCast(@alignCast(map.ptr + @as(usize, @intCast(hdr.tlog_off))));
        const arena_base: [*]u8 = map.ptr + @as(usize, @intCast(hdr.arena_off));
        const dict_slots: [*]fmt.DictSlot = @ptrCast(@alignCast(map.ptr + @as(usize, @intCast(hdr.dict_off))));
        const checks: [*]fmt.BatchCheck = @ptrCast(@alignCast(map.ptr + @as(usize, @intCast(hdr.eavt_off))));

        const start_datom: usize = @intCast(hdr.datom_count);
        const start_arena: u64 = hdr.arena_used;
        var datom_cursor: usize = start_datom;
        var arena_cursor: u64 = start_arena;
        var dict_cursor: u32 = hdr.dict_count;

        var min_ns: i64 = hdr.min_tx_ns;
        var max_ns: i64 = hdr.max_tx_ns;
        var min_seq: u64 = hdr.min_tx_seq;
        var max_seq: u64 = hdr.max_tx_seq;
        var last_tx_seq: u64 = 0;
        var batch_has_tombstone: bool = false;

        for (items) |it| {
            if ((it.flags & fmt.FLAG_REDACTION_EXEMPT) == 0 and !privacy.isAttrAllowed(it.attr_ns, it.attr_name)) {
                self.rejected_privacy += 1;
                continue;
            }
            const attr_id = try self.internAttr(
                it.attr_ns,
                it.attr_name,
                arena_base,
                &arena_cursor,
                hdr.max_arena,
                dict_slots,
                &dict_cursor,
                hdr.max_dict,
            );

            var val_raw = it.val_raw;
            var val_len: u32 = 0;
            var val_kind = it.val_kind;

            switch (it.val_kind) {
                .snabb_imm, .entity_ref => {},
                .f64_inline => {},
                .kw_id => {
                    if (it.payload.len > 0) {
                        if (std.mem.indexOfScalar(u8, it.payload, 0)) |z| {
                            val_raw = try self.internAttr(
                                it.payload[0..z],
                                it.payload[z + 1 ..],
                                arena_base,
                                &arena_cursor,
                                hdr.max_arena,
                                dict_slots,
                                &dict_cursor,
                                hdr.max_dict,
                            );
                        } else {
                            val_raw = try self.internAttr(
                                "",
                                it.payload,
                                arena_base,
                                &arena_cursor,
                                hdr.max_arena,
                                dict_slots,
                                &dict_cursor,
                                hdr.max_dict,
                            );
                        }
                    }
                },
                .snabb_leaf => {
                    const res = try writePreHashedLeaf(arena_base, &arena_cursor, hdr.max_arena, it.val_raw, it.payload);
                    val_raw = res.off;
                    val_len = res.len;
                },
                .flat_blob => {
                    const off = fmt.align8(@intCast(arena_cursor));
                    if (off + it.payload.len > hdr.max_arena) return error.SegmentFull;
                    @memcpy(arena_base[off .. off + it.payload.len], it.payload);
                    arena_cursor = @intCast(fmt.align8(off + it.payload.len));
                    val_raw = @intCast(off);
                    val_len = @intCast(it.payload.len);
                    val_kind = .flat_blob;
                },
            }

            const tx_seq = self.manifest.next_tx_seq;
            self.manifest.next_tx_seq += 1;
            last_tx_seq = tx_seq;

            const tx_ns = switch (self.cfg.tx_clock) {
                .server => blk: {
                    self.last_tx_ns = @max(now_ns, self.last_tx_ns + 1);
                    break :blk self.last_tx_ns;
                },
                .producer => if (it.tx_ns != 0) it.tx_ns else now_ns,
            };
            if (src_col) |s| s[datom_cursor] = it.tx_ns;
            if (tx_ns < min_ns) min_ns = tx_ns;
            if (tx_ns > max_ns) max_ns = tx_ns;
            if (tx_seq < min_seq) min_seq = tx_seq;
            if (tx_seq > max_seq) max_seq = tx_seq;

            tlog_base[datom_cursor] = .{
                .tx_ns = tx_ns,
                .tx_seq = tx_seq,
                .entity = it.entity,
                .val_raw = val_raw,
                .attr_id = attr_id,
                .val_len = val_len,
                .val_kind = val_kind,
                .op = it.op,
                .producer = it.producer,
                .flags = it.flags | (if (durable_sync) fmt.FLAG_DURABLE_SYNC else 0),
            };
            if (it.op == .tombstone) batch_has_tombstone = true;
            fmt.bloomAdd(fmt.segmentBloomMut(hdr), it.entity);
            datom_cursor += 1;
        }

        const written = datom_cursor - start_datom;
        if (written == 0) return 0;

        const arena_delta: u32 = @intCast(arena_cursor - start_arena);
        var crc_state = fmt.Crc32c.init();
        crc_state.update(std.mem.sliceAsBytes(tlog_base[start_datom..datom_cursor]));
        crc_state.update(arena_base[@intCast(start_arena)..@intCast(arena_cursor)]);
        if (src_col) |s| crc_state.update(std.mem.sliceAsBytes(s[start_datom..datom_cursor]));
        const batch_idx = hdr.batch_count;
        if (hotDictLog(hdr, map.ptr, map.len)) |dl| {
            dl[batch_idx] = dict_cursor;
            crc_state.update(std.mem.sliceAsBytes(dict_slots[committed_dict..dict_cursor]));
            crc_state.update(std.mem.asBytes(&dl[batch_idx]));
        }
        checks[batch_idx] = .{
            .magic = fmt.BATCH_MAGIC,
            .datom_count = @intCast(written),
            .arena_bytes = arena_delta,
            .crc32 = crc_state.final(),
        };

        if (durable_sync and self.cfg.fsync_enabled) {
            self.fs.sync(self.hot_fd) catch |e| return ioErr(e, error.SyncFailed);
        }

        const seq = @atomicLoad(u64, &hdr.commit_seq, .monotonic);
        @atomicStore(u64, &hdr.commit_seq, seq + 1, .release);
        hdr.arena_used = arena_cursor;
        hdr.dict_count = dict_cursor;
        hdr.datom_count = @intCast(datom_cursor);
        hdr.batch_count = batch_idx + 1;
        hdr.min_tx_ns = min_ns;
        hdr.max_tx_ns = max_ns;
        hdr.min_tx_seq = min_seq;
        hdr.max_tx_seq = max_seq;
        if (batch_has_tombstone) hdr.flags |= fmt.SEG_FLAG_HAS_TOMBSTONES;
        @atomicStore(u64, &hdr.commit_seq, seq + 2, .release);

        return last_tx_seq;
    }

    /// Appends a single RingRecord from a Tier A SPSC ring.
    pub fn appendRingRecord(self: *StoreWriter, r: ring.RingRecord) StoreError!u64 {
        const it = InputDatom{
            .tx_ns = r.tx_ns,
            .entity = r.entity,
            .attr_ns = r.attr_ns,
            .attr_name = r.attr_name,
            .val_kind = r.val_kind,
            .val_raw = r.val_raw,
            .payload = r.payload,
            .op = r.op,
            .producer = r.producer,
            .flags = r.flags,
        };
        return self.appendBatch(&.{it}, false);
    }

    /// Seals the current hot segment into an immutable 16 KB page-aligned `.sealed` file
    /// with sorted EAVT, AVET, 16 KB fence pointers, zone maps, Bloom filter, and CRC32C,
    /// then swaps the A/B manifest slot atomically and opens a fresh hot segment.
    pub fn sealCurrentHot(self: *StoreWriter) StoreError!void {
        try self.ensureHot();
        const hdr = self.hot_hdr.?;
        if (hdr.datom_count == 0) return;
        if (self.manifest.seg_count >= fmt.MAX_MANIFEST_SEGS) try self.makeRoomInManifest();

        const map = self.hot_map.?;
        const n: usize = @intCast(hdr.datom_count);
        const tlog: []const fmt.Datom = @as([*]const fmt.Datom, @ptrCast(@alignCast(map.ptr + @as(usize, @intCast(hdr.tlog_off)))))[0..n];
        const arena: []const u8 = (map.ptr + @as(usize, @intCast(hdr.arena_off)))[0..@intCast(hdr.arena_used)];
        const dict: []const fmt.DictSlot = @as([*]const fmt.DictSlot, @ptrCast(@alignCast(map.ptr + @as(usize, @intCast(hdr.dict_off)))))[0..hdr.dict_count];

        const sealed_id = hdr.seg_id;
        const src: ?[]const i64 = if (hotSrcColumn(hdr, map.ptr, map.len)) |s| s[0..n] else null;
        try self.writeSealedFile(sealed_id, tlog, src, hdr.flags & fmt.SEG_FLAG_SERVER_TX_NS, arena, dict, hdr.min_tx_ns, hdr.max_tx_ns, hdr.min_tx_seq, hdr.max_tx_seq);

        const before = self.manifest;
        const new_hot_id = self.manifest.next_seg_id;
        self.manifest.next_seg_id += 1;
        const idx = self.manifest.seg_count;
        self.manifest.segments[idx] = .{
            .seg_id = sealed_id,
            .min_tx_ns = hdr.min_tx_ns,
            .max_tx_ns = hdr.max_tx_ns,
            .min_tx_seq = hdr.min_tx_seq,
            .max_tx_seq = hdr.max_tx_seq,
        };
        self.manifest.seg_count = idx + 1;
        self.manifest.hot_seg_id = new_hot_id;
        self.manifest.hot_min_tx_seq = self.manifest.next_tx_seq;
        if ((hdr.flags & fmt.SEG_FLAG_SERVER_TX_NS) != 0) {
            self.manifest.last_server_tx_ns = @max(self.manifest.last_server_tx_ns, hdr.max_tx_ns);
        }

        self.persistManifest(&before) catch |e| {
            if (self.manifest.hot_seg_id == new_hot_id) {
                self.unmapHot();
                self.superseded_hot = sealed_id;
            } else {
                var ubuf: [sys.max_path_bytes]u8 = undefined;
                if (formatSegPath(&ubuf, self.dir, sealed_id, "sealed")) |upath| {
                    self.fs.unlink(upath) catch {};
                } else |_| {}
            }
            return e;
        };
        self.unmapHot();
        self.superseded_hot = sealed_id;
        try self.dropSupersededHot();
        try self.createFreshHotSegment(new_hot_id);
    }

    fn writeSealedFile(
        self: *StoreWriter,
        seg_id: u64,
        tlog_in: []const fmt.Datom,
        src_in: ?[]const i64,
        origin_flags: u32,
        arena: []const u8,
        dict: []const fmt.DictSlot,
        min_tx_ns: i64,
        max_tx_ns: i64,
        min_tx_seq: u64,
        max_tx_seq: u64,
    ) StoreError!void {
        const n = tlog_in.len;
        const tlog = self.gpa.dupe(fmt.Datom, tlog_in) catch return error.OutOfMemory;
        defer self.gpa.free(tlog);
        const src = self.gpa.alloc(i64, n) catch return error.OutOfMemory;
        defer self.gpa.free(src);
        if (src_in) |s| @memcpy(src, s) else @memset(src, 0);
        if (self.cfg.sort_tlog_at_seal) {
            const pairs = self.gpa.alloc(TimedDatom, n) catch return error.OutOfMemory;
            defer self.gpa.free(pairs);
            for (pairs, tlog, src) |*p, d, s| p.* = .{ .d = d, .src = s };
            std.mem.sort(TimedDatom, pairs, {}, TimedDatom.less);
            for (pairs, tlog, src) |p, *d, *s| {
                d.* = p.d;
                s.* = p.src;
            }
        }
        const eavt = self.gpa.alloc(fmt.EavtEntry, n) catch return error.OutOfMemory;
        defer self.gpa.free(eavt);
        const avet = self.gpa.alloc(fmt.AvetEntry, n) catch return error.OutOfMemory;
        defer self.gpa.free(avet);

        var bloom: [fmt.BLOOM_BYTES]u8 = @splat(0);
        var zones: [fmt.MAX_ZONES]fmt.ZoneEntry = std.mem.zeroes([fmt.MAX_ZONES]fmt.ZoneEntry);
        var attr_to_zone: [fmt.MAX_ZONES]u16 = @splat(std.math.maxInt(u16));
        var zone_count: u32 = 0;
        var has_tombstone: bool = false;

        for (tlog, 0..) |d, i| {
            if (d.op == .tombstone) has_tombstone = true;
            const vk = fmt.datomValKey(d, arena);
            eavt[i] = .{ .entity = d.entity, .tx_ns = d.tx_ns, .attr_id = d.attr_id, .datom_idx = @intCast(i) };
            avet[i] = .{ .val_key = vk, .tx_ns = d.tx_ns, .attr_id = d.attr_id, .datom_idx = @intCast(i) };
            fmt.bloomAdd(&bloom, d.entity);

            var zi: ?usize = null;
            if (d.attr_id < fmt.MAX_ZONES) {
                const slot = attr_to_zone[d.attr_id];
                if (slot != std.math.maxInt(u16)) zi = slot;
            } else {
                for (zones[0..zone_count], 0..) |*z, k| {
                    if (z.attr_id == d.attr_id) {
                        zi = k;
                        break;
                    }
                }
            }
            if (zi) |k| {
                const z = &zones[k];
                if (vk < z.min_val_key) z.min_val_key = vk;
                if (vk > z.max_val_key) z.max_val_key = vk;
                z.count += 1;
            } else if (zone_count < fmt.MAX_ZONES) {
                if (d.attr_id < fmt.MAX_ZONES) attr_to_zone[d.attr_id] = @intCast(zone_count);
                zones[zone_count] = .{
                    .min_val_key = vk,
                    .max_val_key = vk,
                    .attr_id = d.attr_id,
                    .count = 1,
                };
                zone_count += 1;
            }
        }

        if (n > 32) {
            const eavt_scratch = self.gpa.alloc(fmt.EavtEntry, n) catch return error.OutOfMemory;
            defer self.gpa.free(eavt_scratch);
            radixSortU192(fmt.EavtEntry, eavtKey, eavt, eavt_scratch);
            const avet_scratch = self.gpa.alloc(fmt.AvetEntry, n) catch return error.OutOfMemory;
            defer self.gpa.free(avet_scratch);
            radixSortU192(fmt.AvetEntry, avetKey, avet, avet_scratch);
        } else {
            std.mem.sort(fmt.EavtEntry, eavt, {}, eavtLess);
            std.mem.sort(fmt.AvetEntry, avet, {}, avetLess);
        }

        const eavt_fence_count: usize = if (n == 0) 0 else (n + fmt.FENCE_STRIDE - 1) / fmt.FENCE_STRIDE;
        const avet_fence_count: usize = if (n == 0) 0 else (n + fmt.FENCE_STRIDE - 1) / fmt.FENCE_STRIDE;
        const fences = self.gpa.alloc(fmt.FenceEntry, eavt_fence_count + avet_fence_count) catch return error.OutOfMemory;
        defer self.gpa.free(fences);

        for (0..eavt_fence_count) |fi| {
            const ei = fi * fmt.FENCE_STRIDE;
            fences[fi] = .{
                .key_a = eavt[ei].entity,
                .key_b = eavt[ei].attr_id,
                .entry_idx = @intCast(ei),
            };
        }
        for (0..avet_fence_count) |fi| {
            const ai = fi * fmt.FENCE_STRIDE;
            fences[eavt_fence_count + fi] = .{
                .key_a = avet[ai].attr_id,
                .key_b = avet[ai].val_key,
                .entry_idx = @intCast(ai),
            };
        }

        const v2 = self.cfg.seal_version == fmt.FORMAT_VERSION_V2;
        std.debug.assert(v2 or self.cfg.seal_version == fmt.FORMAT_VERSION);
        const col_bytes = self.gpa.alloc(u8, if (v2) n * @sizeOf(fmt.Datom) else 0) catch return error.OutOfMemory;
        defer self.gpa.free(col_bytes);

        const dict_raw = std.mem.sliceAsBytes(dict);
        const eavt_raw = std.mem.sliceAsBytes(eavt);
        const avet_raw = std.mem.sliceAsBytes(avet);
        const fence_raw = std.mem.sliceAsBytes(fences);
        const src_raw = std.mem.sliceAsBytes(src);
        var section_buf: [fmt.col_count + 6][]const u8 = undefined;
        const tlog_sections: usize = if (v2) fmt.col_count else 1;
        if (v2) {
            section_buf[0..fmt.col_count].* = fmt.transpose(tlog, col_bytes);
        } else {
            section_buf[0] = std.mem.sliceAsBytes(tlog);
        }
        section_buf[tlog_sections..][0..6].* = .{ arena, dict_raw, eavt_raw, avet_raw, fence_raw, src_raw };
        const sections = section_buf[0 .. tlog_sections + 6];

        var section_offs: [section_buf.len]u64 = undefined;
        var total_len: u64 = fmt.PAGE_SIZE;
        for (sections, section_offs[0..sections.len]) |sec, *o| {
            o.* = total_len;
            total_len += fmt.alignPage(sec.len);
        }
        const tail_offs = section_offs[tlog_sections..][0..6];

        var file_crc = fmt.Crc32c.init();
        var zero_page: [fmt.PAGE_SIZE]u8 = @splat(0);
        for (sections) |sec| {
            file_crc.update(sec);
            const pad = fmt.alignPage(sec.len) - sec.len;
            if (pad > 0) file_crc.update(zero_page[0..pad]);
        }

        var hdr: fmt.SegmentHeader = std.mem.zeroes(fmt.SegmentHeader);
        hdr.magic = fmt.SEG_MAGIC;
        hdr.version = self.cfg.seal_version;
        hdr.state = fmt.SEG_STATE_SEALED;
        hdr.seg_id = seg_id;
        hdr.commit_seq = 2;
        hdr.datom_count = n;
        hdr.arena_used = arena.len;
        hdr.dict_count = @intCast(dict.len);
        hdr.min_tx_ns = min_tx_ns;
        hdr.max_tx_ns = max_tx_ns;
        hdr.min_tx_seq = min_tx_seq;
        hdr.max_tx_seq = max_tx_seq;
        hdr.tlog_off = section_offs[0];
        if (v2) hdr.col_offs = section_offs[0..fmt.col_count].*;
        hdr.arena_off = tail_offs[0];
        hdr.dict_off = tail_offs[1];
        hdr.eavt_off = tail_offs[2];
        hdr.avet_off = tail_offs[3];
        hdr.fence_off = tail_offs[4];
        hdr.eavt_count = @intCast(n);
        hdr.avet_count = @intCast(n);
        hdr.eavt_fence_count = @intCast(eavt_fence_count);
        hdr.avet_fence_count = @intCast(avet_fence_count);
        hdr.zone_count = zone_count;
        hdr.src_off = tail_offs[5];
        hdr.flags = fmt.SEG_FLAG_PRODUCER_NS_V2 | fmt.SEG_FLAG_TOMBSTONE_TRACKED |
            (if (has_tombstone) fmt.SEG_FLAG_HAS_TOMBSTONES else 0) |
            origin_flags |
            (if (self.cfg.sort_tlog_at_seal) fmt.SEG_FLAG_TLOG_TIME_SORTED else 0);
        hdr.file_crc32 = file_crc.final();
        hdr.bloom = bloom;
        hdr.zones = zones;
        hdr.header_crc32 = 0;
        hdr.header_crc32 = fmt.crc32c(std.mem.asBytes(&hdr));

        var tmp_buf: [sys.max_path_bytes]u8 = undefined;
        var final_buf: [sys.max_path_bytes]u8 = undefined;
        const tmp_path = try formatSegPath(&tmp_buf, self.dir, seg_id, "sealed.tmp");
        const final_path = try formatSegPath(&final_buf, self.dir, seg_id, "sealed");

        const fs = self.fs;
        const fd = fs.open(tmp_path, .create_trunc) catch |e| return ioErr(e, error.OpenFailed);
        var fd_open = true;
        var renamed = false;
        errdefer {
            if (fd_open) fs.close(fd);
            if (renamed) {
                fs.unlink(final_path) catch {};
            } else {
                fs.unlink(tmp_path) catch {};
            }
        }

        var off: u64 = 0;
        fs.pwrite(fd, std.mem.asBytes(&hdr), off) catch |e| return ioErr(e, error.WriteFailed);
        off += fmt.PAGE_SIZE;
        for (sections) |sec| {
            fs.pwrite(fd, sec, off) catch |e| return ioErr(e, error.WriteFailed);
            const pad = fmt.alignPage(sec.len) - sec.len;
            if (pad > 0) fs.pwrite(fd, zero_page[0..pad], off + sec.len) catch |e| return ioErr(e, error.WriteFailed);
            off += fmt.alignPage(sec.len);
        }
        std.debug.assert(off == total_len);

        if (self.cfg.fsync_enabled) fs.sync(fd) catch |e| return ioErr(e, error.SyncFailed);
        fs.close(fd);
        fd_open = false;

        fs.rename(tmp_path, final_path) catch |e| return ioErr(e, error.RenameFailed);
        renamed = true;
        if (self.cfg.fsync_enabled) fs.syncDir(self.dir) catch |e| return ioErr(e, error.SyncFailed);
    }

    fn persistManifest(self: *StoreWriter, before: *const fmt.ManifestSlot) StoreError!void {
        if (self.manifest_sync_pending) {
            self.settleSlot(before) catch |e| {
                self.manifest = before.*;
                return e;
            };
        }
        const next_idx: u1 = 1 - self.active_slot_idx;
        self.manifest.gen = before.gen + 1;
        self.manifest.crc32 = fmt.manifestSlotCrc(&self.manifest);
        const off: u64 = @as(u64, next_idx) * fmt.PAGE_SIZE;
        self.fs.pwrite(self.manifest_fd, std.mem.asBytes(&self.manifest), off) catch |e| {
            self.manifest = before.*;
            return ioErr(e, error.WriteFailed);
        };
        self.active_slot_idx = next_idx;
        if (self.cfg.fsync_enabled) {
            self.manifest_sync_pending = true;
            self.fs.sync(self.manifest_fd) catch |e| return ioErr(e, error.SyncFailed);
            self.manifest_sync_pending = false;
        }
        if (self.manifest.hot_seg_id != self.superseded_hot) try self.dropSupersededHot();
    }

    /// Physical privacy redaction (`facts forget --entity E`):
    /// 1. Appends a `.tombstone` datom so readers immediately hide `entity`.
    /// 2. Seals current hot segment if it contains `entity`.
    /// 3. Rewrites every sealed segment whose Bloom filter matches `entity`, physically
    ///    removing all datoms for `entity` from disk, atomically swaps manifest, and unlinks old files.
    /// On an error before the swap (a segment that cannot be read, a full disk) every sealed
    /// segment stays as it was, `entity` stays hidden by its tombstone, and the caller may retry.
    pub fn forgetEntity(self: *StoreWriter, entity: u64) StoreError!usize {
        _ = try self.appendBatch(&.{.{
            .tx_ns = self.fs.nowNs(),
            .entity = entity,
            .attr_ns = "facts",
            .attr_name = "tombstone",
            .val_kind = .snabb_imm,
            .val_raw = fmt.SNABB_TRUE,
            .op = .tombstone,
            .producer = @backingInt(fmt.Producer.factd),
            .flags = fmt.FLAG_REDACTION_EXEMPT,
        }}, true);

        try self.sealCurrentHot();

        var removed_total: usize = 0;
        var old_to_unlink: std.ArrayListUnmanaged(u64) = .empty;
        defer old_to_unlink.deinit(self.gpa);
        var new_written: std.ArrayListUnmanaged(u64) = .empty;
        defer new_written.deinit(self.gpa);
        var committed = false;
        errdefer if (!committed) {
            for (new_written.items) |nid| {
                var ubuf: [sys.max_path_bytes]u8 = undefined;
                const upath = formatSegPath(&ubuf, self.dir, nid, "sealed") catch continue;
                self.fs.unlink(upath) catch {};
            }
        };

        var new_segs: [fmt.MAX_MANIFEST_SEGS]fmt.ManifestSegEntry = std.mem.zeroes([fmt.MAX_MANIFEST_SEGS]fmt.ManifestSegEntry);
        var new_seg_count: u32 = 0;
        var next_seg_id = self.manifest.next_seg_id;

        for (self.manifest.segments[0..self.manifest.seg_count]) |seg_entry| {
            var pbuf: [sys.max_path_bytes]u8 = undefined;
            const path = try formatSegPath(&pbuf, self.dir, seg_entry.seg_id, "sealed");
            const m = try self.mapSealed(path);
            defer self.fs.unmap(m);
            const base = m.ptr;
            const s_src = sealedSrc(@ptrCast(base), base, m.len);

            const shdr: *const fmt.SegmentHeader = @ptrCast(base);
            if (!fmt.bloomMayContain(fmt.segmentBloom(shdr), entity)) {
                new_segs[new_seg_count] = seg_entry;
                new_seg_count += 1;
                continue;
            }

            const tlog = fmt.Tlog.ofSealed(shdr, base, m.len) orelse return error.CorruptSegment;
            const arena: []const u8 = (base + @as(usize, @intCast(shdr.arena_off)))[0..@intCast(shdr.arena_used)];
            const dict: []const fmt.DictSlot = @as([*]const fmt.DictSlot, @ptrCast(@alignCast(base + @as(usize, @intCast(shdr.dict_off)))))[0..shdr.dict_count];

            var kept: std.ArrayListUnmanaged(fmt.Datom) = .empty;
            defer kept.deinit(self.gpa);
            var kept_src: std.ArrayListUnmanaged(i64) = .empty;
            defer kept_src.deinit(self.gpa);
            var seg_removed: usize = 0;
            for (0..tlog.count()) |i| {
                if (tlog.entityAt(i) == entity) {
                    seg_removed += 1;
                } else {
                    kept.append(self.gpa, tlog.at(i)) catch return error.OutOfMemory;
                    kept_src.append(self.gpa, if (s_src) |s| s[i] else 0) catch return error.OutOfMemory;
                }
            }

            if (seg_removed == 0) {
                new_segs[new_seg_count] = seg_entry;
                new_seg_count += 1;
                continue;
            }

            removed_total += seg_removed;
            old_to_unlink.append(self.gpa, seg_entry.seg_id) catch return error.OutOfMemory;

            if (kept.items.len > 0) {
                var new_arena: std.ArrayListUnmanaged(u8) = .empty;
                defer new_arena.deinit(self.gpa);
                const new_dict = self.gpa.alloc(fmt.DictSlot, dict.len) catch return error.OutOfMemory;
                defer self.gpa.free(new_dict);

                for (dict, 0..) |ds, di| {
                    const off = fmt.align8(new_arena.items.len);
                    new_arena.resize(self.gpa, off) catch return error.OutOfMemory;
                    const s_len = @as(usize, ds.ns_len) + @as(usize, ds.name_len);
                    new_arena.appendSlice(self.gpa, arena[ds.str_off .. ds.str_off + s_len]) catch return error.OutOfMemory;
                    new_dict[di] = .{ .str_off = @intCast(off), .ns_len = ds.ns_len, .name_len = ds.name_len };
                }

                var min_ns: i64 = std.math.maxInt(i64);
                var max_ns: i64 = std.math.minInt(i64);
                var min_seq: u64 = std.math.maxInt(u64);
                var max_seq: u64 = 0;
                for (kept.items) |*d| {
                    if (d.tx_ns < min_ns) min_ns = d.tx_ns;
                    if (d.tx_ns > max_ns) max_ns = d.tx_ns;
                    if (d.tx_seq < min_seq) min_seq = d.tx_seq;
                    if (d.tx_seq > max_seq) max_seq = d.tx_seq;
                    if (d.val_kind == .snabb_leaf or d.val_kind == .flat_blob) {
                        const old_off: usize = @intCast(d.val_raw);
                        const vlen: usize = @intCast(d.val_len);
                        if (old_off + vlen <= arena.len) {
                            const new_off = fmt.align8(new_arena.items.len);
                            new_arena.resize(self.gpa, new_off) catch return error.OutOfMemory;
                            new_arena.appendSlice(self.gpa, arena[old_off .. old_off + vlen]) catch return error.OutOfMemory;
                            d.val_raw = @intCast(new_off);
                        }
                    }
                }

                new_written.ensureUnusedCapacity(self.gpa, 1) catch return error.OutOfMemory;
                const new_id = next_seg_id;
                next_seg_id += 1;
                const shdr0: *const fmt.SegmentHeader = @ptrCast(base);
                try self.writeSealedFile(new_id, kept.items, kept_src.items, shdr0.flags & (fmt.SEG_FLAG_SERVER_TX_NS | fmt.SEG_FLAG_ROLLED_UP), new_arena.items, new_dict, min_ns, max_ns, min_seq, max_seq);
                new_written.appendAssumeCapacity(new_id);
                new_segs[new_seg_count] = .{
                    .seg_id = new_id,
                    .min_tx_ns = min_ns,
                    .max_tx_ns = max_ns,
                    .min_tx_seq = min_seq,
                    .max_tx_seq = max_seq,
                };
                new_seg_count += 1;
            }
        }

        if (old_to_unlink.items.len > 0) {
            const before = self.manifest;
            self.manifest.segments = new_segs;
            self.manifest.seg_count = new_seg_count;
            self.manifest.next_seg_id = next_seg_id;
            self.persistManifest(&before) catch |e| {
                if (self.manifest.gen != before.gen) {
                    committed = true;
                    self.superseded_sealed.appendSlice(self.gpa, old_to_unlink.items) catch {};
                }
                return e;
            };
            committed = true;

            for (old_to_unlink.items) |old_id| {
                var ubuf: [sys.max_path_bytes]u8 = undefined;
                const upath = formatSegPath(&ubuf, self.dir, old_id, "sealed") catch continue;
                self.fs.unlink(upath) catch {};
            }
        }
        return removed_total;
    }

    /// Drops sealed segments older than `cutoff_ns` (retention enforcement).
    pub fn pruneOlderThan(self: *StoreWriter, cutoff_ns: i64) StoreError!usize {
        var new_segs: [fmt.MAX_MANIFEST_SEGS]fmt.ManifestSegEntry = std.mem.zeroes([fmt.MAX_MANIFEST_SEGS]fmt.ManifestSegEntry);
        var new_count: u32 = 0;
        var pruned: usize = 0;
        var to_unlink: std.ArrayListUnmanaged(u64) = .empty;
        defer to_unlink.deinit(self.gpa);

        for (self.manifest.segments[0..self.manifest.seg_count]) |seg| {
            if (seg.max_tx_ns < cutoff_ns) {
                pruned += 1;
                to_unlink.append(self.gpa, seg.seg_id) catch return error.OutOfMemory;
            } else {
                new_segs[new_count] = seg;
                new_count += 1;
            }
        }
        if (pruned > 0) {
            const before = self.manifest;
            self.manifest.segments = new_segs;
            self.manifest.seg_count = new_count;
            try self.persistManifest(&before);
            for (to_unlink.items) |sid| {
                var ubuf: [sys.max_path_bytes]u8 = undefined;
                const upath = formatSegPath(&ubuf, self.dir, sid, "sealed") catch continue;
                self.fs.unlink(upath) catch {};
            }
        }
        return pruned;
    }

    /// Rolls sealed segments up by age: hourly seals of each finished UTC
    /// day into one segment, then the days of each finished UTC month into
    /// one (by `max_tx_ns`). A manifest slot is one page that holds
    /// MAX_MANIFEST_SEGS; with both tiers a store keeps at most 24 + 31
    /// entries for this month plus one per month before it, so 384 entries
    /// hold 27 years before makeRoomInManifest has to merge further.
    /// Segments older than rollup.warm_after_ns also lose the telemetry
    /// samples rollup.zig does not keep; days go warm one by one before their
    /// month merges, so a month of raw samples is never held at once.
    /// Returns how many manifest entries it freed.
    pub const CompactStats = struct {
        freed: usize = 0,
        upgraded: usize = 0,
    };

    pub fn compactFinishedDays(self: *StoreWriter, now_ns: i64) StoreError!usize {
        const freed = try self.rollUp(.day, now_ns);
        try self.thinWarmSegments(now_ns);
        return freed + try self.rollUp(.month, now_ns);
    }

    /// Upgrade sealed segments written with an older format version (e.g. v1 AoS)
    /// to v2 columnar SoA. When `limit > 0`, upgrades at most `limit` segments per call.
    pub fn compactV1Segments(self: *StoreWriter, now_ns: i64, limit: usize) StoreError!usize {
        if (self.cfg.seal_version < fmt.FORMAT_VERSION_V2) return 0;
        var upgraded: usize = 0;
        var i: usize = 0;
        while (i < self.manifest.seg_count) : (i += 1) {
            const entry = self.manifest.segments[i];
            if (try self.sealedVersion(entry.seg_id) < fmt.FORMAT_VERSION_V2) {
                try self.mergeSegments(i, i + 1, now_ns);
                upgraded += 1;
                if (limit > 0 and upgraded >= limit) break;
            }
        }
        return upgraded;
    }

    /// Run day/month rollups plus full v1 -> v2 columnar upgrade across all sealed segments.
    pub fn compact(self: *StoreWriter, now_ns: i64) StoreError!CompactStats {
        const freed = try self.compactFinishedDays(now_ns);
        const upgraded = try self.compactV1Segments(now_ns, 0);
        return .{ .freed = freed, .upgraded = upgraded };
    }

    fn thinWarmSegments(self: *StoreWriter, now_ns: i64) StoreError!void {
        for (0..self.manifest.seg_count) |i| {
            const entry = self.manifest.segments[i];
            if (!rollup.isWarm(entry.max_tx_ns, now_ns)) continue;
            if (try self.sealedFlags(entry.seg_id) & fmt.SEG_FLAG_ROLLED_UP != 0) continue;
            try self.mergeSegments(i, i + 1, now_ns);
        }
    }

    fn sealedVersion(self: *StoreWriter, seg_id: u64) StoreError!u32 {
        var pbuf: [sys.max_path_bytes]u8 = undefined;
        const path = try formatSegPath(&pbuf, self.dir, seg_id, "sealed");
        const fd = self.fs.open(path, .read) catch |e| return ioErr(e, error.OpenFailed);
        defer self.fs.close(fd);
        var buf: [4]u8 = undefined;
        const n = self.fs.pread(fd, &buf, @offsetOf(fmt.SegmentHeader, "version")) catch |e| return ioErr(e, error.OpenFailed);
        return if (n == buf.len) std.mem.readInt(u32, &buf, .little) else error.CorruptSegment;
    }

    fn sealedFlags(self: *StoreWriter, seg_id: u64) StoreError!u32 {
        var pbuf: [sys.max_path_bytes]u8 = undefined;
        const path = try formatSegPath(&pbuf, self.dir, seg_id, "sealed");
        const fd = self.fs.open(path, .read) catch |e| return ioErr(e, error.OpenFailed);
        defer self.fs.close(fd);
        var buf: [4]u8 = undefined;
        const n = self.fs.pread(fd, &buf, @offsetOf(fmt.SegmentHeader, "flags")) catch |e| return ioErr(e, error.OpenFailed);
        return if (n == buf.len) std.mem.readInt(u32, &buf, .little) else error.CorruptSegment;
    }

    pub const Tier = enum { day, month };

    /// The UTC day, or the UTC month counted from 1970-01, holding `ns`.
    pub fn tierKey(tier: Tier, ns: i64) i64 {
        const day = @divFloor(ns, ns_per_day);
        return switch (tier) {
            .day => day,
            .month => blk: {
                const ed: std.time.epoch.EpochDay = .{ .day = @intCast(@max(day, 0)) };
                const yd = ed.calculateYearDay();
                const md = yd.calculateMonthDay();
                break :blk (@as(i64, yd.year) - 1970) * 12 + @backingInt(md.month) - 1;
            },
        };
    }

    fn rollUp(self: *StoreWriter, tier: Tier, now_ns: i64) StoreError!usize {
        const current = tierKey(tier, now_ns);
        var freed: usize = 0;
        var start: usize = 0;
        while (start < self.manifest.seg_count) {
            const day = tierKey(tier, self.manifest.segments[start].max_tx_ns);
            var end = start + 1;
            while (end < self.manifest.seg_count and
                tierKey(tier, self.manifest.segments[end].max_tx_ns) == day) : (end += 1)
            {}
            if (day < current and end - start >= 2) {
                try self.mergeSegments(start, end, now_ns);
                freed += end - start - 1;
                start += 1;
            } else {
                start = end;
            }
        }
        return freed;
    }

    fn makeRoomInManifest(self: *StoreWriter) StoreError!void {
        const now_ns = self.fs.nowNs();
        if (try self.compactFinishedDays(now_ns) > 0) return;
        const segs = self.manifest.segments[0..self.manifest.seg_count];
        if (segs.len < 2) return error.TooManySegments;
        var best: usize = 0;
        var best_span: u64 = std.math.maxInt(u64);
        for (0..segs.len - 1) |i| {
            const span = segs[i + 1].max_tx_seq -| segs[i].min_tx_seq;
            if (span < best_span) {
                best_span = span;
                best = i;
            }
        }
        try self.mergeSegments(best, best + 2, now_ns);
    }

    fn mergeSegments(self: *StoreWriter, start: usize, end: usize, now_ns: i64) StoreError!void {
        std.debug.assert(end > start and end <= self.manifest.seg_count);
        const gpa = self.gpa;

        var tlog: std.ArrayListUnmanaged(fmt.Datom) = .empty;
        defer tlog.deinit(gpa);
        var arena: std.ArrayListUnmanaged(u8) = .empty;
        defer arena.deinit(gpa);
        var dict: std.ArrayListUnmanaged(fmt.DictSlot) = .empty;
        defer dict.deinit(gpa);
        var ids: std.StringHashMapUnmanaged(u32) = .{};
        defer ids.deinit(gpa);
        var id_keys: std.ArrayListUnmanaged([]u8) = .empty;
        defer {
            for (id_keys.items) |k| gpa.free(k);
            id_keys.deinit(gpa);
        }
        var remap: std.ArrayListUnmanaged(u32) = .empty;
        defer remap.deinit(gpa);

        var src: std.ArrayListUnmanaged(i64) = .empty;
        defer src.deinit(gpa);
        var origin_flags: u32 = fmt.SEG_FLAG_SERVER_TX_NS;

        var min_ns: i64 = std.math.maxInt(i64);
        var max_ns: i64 = std.math.minInt(i64);
        var min_seq: u64 = std.math.maxInt(u64);
        var max_seq: u64 = 0;

        for (self.manifest.segments[start..end]) |entry| {
            var pbuf: [sys.max_path_bytes]u8 = undefined;
            const path = try formatSegPath(&pbuf, self.dir, entry.seg_id, "sealed");
            const m = try self.mapSealed(path);
            defer self.fs.unmap(m);
            const base = m.ptr;
            const len = m.len;

            const shdr: *const fmt.SegmentHeader = @ptrCast(base);
            if (len < fmt.PAGE_SIZE or shdr.state != fmt.SEG_STATE_SEALED) return error.CorruptSegment;
            const s_tlog = fmt.Tlog.ofSealed(shdr, base, len) orelse return error.CorruptSegment;
            const s_arena: []const u8 = (base + @as(usize, @intCast(shdr.arena_off)))[0..@intCast(shdr.arena_used)];
            const s_dict: []const fmt.DictSlot = @as([*]const fmt.DictSlot, @ptrCast(@alignCast(base + @as(usize, @intCast(shdr.dict_off)))))[0..shdr.dict_count];
            origin_flags &= shdr.flags;
            if (sealedSrc(shdr, base, len)) |s| {
                src.appendSlice(gpa, s) catch return error.OutOfMemory;
            } else {
                src.appendNTimes(gpa, 0, s_tlog.count()) catch return error.OutOfMemory;
            }

            remap.clearRetainingCapacity();
            for (s_dict) |ds| {
                const s_len = @as(usize, ds.ns_len) + ds.name_len;
                if (@as(usize, ds.str_off) + s_len > s_arena.len) return error.CorruptSegment;
                const bytes = s_arena[ds.str_off .. ds.str_off + s_len];
                const key = gpa.alloc(u8, s_len + 1) catch return error.OutOfMemory;
                @memcpy(key[0..ds.ns_len], bytes[0..ds.ns_len]);
                key[ds.ns_len] = 0;
                @memcpy(key[ds.ns_len + 1 ..], bytes[ds.ns_len..]);
                if (ids.get(key)) |id| {
                    gpa.free(key);
                    remap.append(gpa, id) catch return error.OutOfMemory;
                    continue;
                }
                id_keys.append(gpa, key) catch {
                    gpa.free(key);
                    return error.OutOfMemory;
                };
                const id: u32 = @intCast(dict.items.len);
                ids.put(gpa, key, id) catch return error.OutOfMemory;
                const off = try appendAligned(gpa, &arena, bytes);
                dict.append(gpa, .{ .str_off = @intCast(off), .ns_len = ds.ns_len, .name_len = ds.name_len }) catch return error.OutOfMemory;
                remap.append(gpa, id) catch return error.OutOfMemory;
            }

            for (0..s_tlog.count()) |i| {
                var d = s_tlog.at(i);
                d.attr_id = if (d.attr_id < remap.items.len) remap.items[d.attr_id] else std.math.maxInt(u32);
                switch (d.val_kind) {
                    .kw_id => d.val_raw = if (d.val_raw < remap.items.len) remap.items[@intCast(d.val_raw)] else std.math.maxInt(u32),
                    .snabb_leaf, .flat_blob => {
                        const off: usize = @intCast(d.val_raw);
                        const vlen: usize = d.val_len;
                        if (off + vlen > s_arena.len) return error.CorruptSegment;
                        d.val_raw = try appendAligned(gpa, &arena, s_arena[off .. off + vlen]);
                    },
                    .snabb_imm, .f64_inline, .entity_ref => {},
                }
                tlog.append(gpa, d) catch return error.OutOfMemory;
            }
            min_ns = @min(min_ns, shdr.min_tx_ns);
            max_ns = @max(max_ns, shdr.max_tx_ns);
            min_seq = @min(min_seq, shdr.min_tx_seq);
            max_seq = @max(max_seq, shdr.max_tx_seq);
        }

        if (rollup.isWarm(max_ns, now_ns)) {
            try dropRolledUp(gpa, &tlog, &src, &arena, dict.items);
            origin_flags |= fmt.SEG_FLAG_ROLLED_UP;
        }

        const new_id = self.manifest.next_seg_id;
        try self.writeSealedFile(new_id, tlog.items, src.items, origin_flags, arena.items, dict.items, min_ns, max_ns, min_seq, max_seq);
        var committed = false;
        errdefer if (!committed) {
            var ubuf: [sys.max_path_bytes]u8 = undefined;
            if (formatSegPath(&ubuf, self.dir, new_id, "sealed")) |upath| {
                self.fs.unlink(upath) catch {};
            } else |_| {}
        };

        const before = self.manifest;
        var old_ids: [fmt.MAX_MANIFEST_SEGS]u64 = undefined;
        const removed = end - start;
        for (self.manifest.segments[start..end], 0..) |e, i| old_ids[i] = e.seg_id;
        self.manifest.next_seg_id = new_id + 1;
        self.manifest.segments[start] = .{
            .seg_id = new_id,
            .min_tx_ns = min_ns,
            .max_tx_ns = max_ns,
            .min_tx_seq = min_seq,
            .max_tx_seq = max_seq,
        };
        const count = self.manifest.seg_count;
        std.mem.copyForwards(fmt.ManifestSegEntry, self.manifest.segments[start + 1 .. count - removed + 1], self.manifest.segments[end..count]);
        @memset(self.manifest.segments[count - removed + 1 .. count], std.mem.zeroes(fmt.ManifestSegEntry));
        self.manifest.seg_count = @intCast(count - removed + 1);
        self.persistManifest(&before) catch |e| {
            if (self.manifest.gen != before.gen) {
                committed = true;
                self.superseded_sealed.appendSlice(self.gpa, old_ids[0..removed]) catch {};
            }
            return e;
        };
        committed = true;

        for (old_ids[0..removed]) |sid| {
            var ubuf: [sys.max_path_bytes]u8 = undefined;
            const upath = formatSegPath(&ubuf, self.dir, sid, "sealed") catch continue;
            self.fs.unlink(upath) catch {};
        }
    }
};

const ns_per_day: i64 = 86400 * std.time.ns_per_s;

fn appendAligned(gpa: std.mem.Allocator, arena: *std.ArrayListUnmanaged(u8), bytes: []const u8) StoreError!u64 {
    const old_len = arena.items.len;
    const off = fmt.align8(old_len);
    arena.resize(gpa, off) catch return error.OutOfMemory;
    @memset(arena.items[old_len..off], 0);
    arena.appendSlice(gpa, bytes) catch return error.OutOfMemory;
    return off;
}

fn dropRolledUp(
    gpa: std.mem.Allocator,
    tlog: *std.ArrayListUnmanaged(fmt.Datom),
    src: *std.ArrayListUnmanaged(i64),
    arena: *std.ArrayListUnmanaged(u8),
    dict: []fmt.DictSlot,
) StoreError!void {
    const keep = gpa.alloc(bool, tlog.items.len) catch return error.OutOfMemory;
    defer gpa.free(keep);
    try rollup.select(gpa, tlog.items, arena.items, dict, keep);

    var packed_arena: std.ArrayListUnmanaged(u8) = .empty;
    errdefer packed_arena.deinit(gpa);
    for (dict) |*ds| {
        const len = @as(usize, ds.ns_len) + ds.name_len;
        ds.str_off = @intCast(try appendAligned(gpa, &packed_arena, arena.items[ds.str_off..][0..len]));
    }
    var n: usize = 0;
    for (keep, 0..) |k, i| {
        if (!k) continue;
        var d = tlog.items[i];
        if (d.val_kind == .snabb_leaf or d.val_kind == .flat_blob) {
            d.val_raw = try appendAligned(gpa, &packed_arena, arena.items[@intCast(d.val_raw)..][0..d.val_len]);
        }
        tlog.items[n] = d;
        src.items[n] = src.items[i];
        n += 1;
    }
    tlog.shrinkRetainingCapacity(n);
    src.shrinkRetainingCapacity(n);
    arena.deinit(gpa);
    arena.* = packed_arena;
}

const TimedDatom = struct {
    d: fmt.Datom,
    src: i64,
    fn less(_: void, a: TimedDatom, b: TimedDatom) bool {
        return tlogLess({}, a.d, b.d);
    }
};

/// The producer-time column of a sealed segment that has one.
pub fn sealedSrc(hdr: *const fmt.SegmentHeader, base: [*]align(std.heap.page_size_min) const u8, len: usize) ?[]const i64 {
    const src_off = fmt.segmentSrcOff(hdr);
    if (src_off < fmt.PAGE_SIZE) return null;
    const off: usize = @intCast(src_off);
    const n: usize = @intCast(hdr.datom_count);
    if (off % 8 != 0 or off > len or n * @sizeOf(i64) > len - off) return null;
    return @as([*]const i64, @ptrCast(@alignCast(base + off)))[0..n];
}

fn tlogLess(_: void, a: fmt.Datom, b: fmt.Datom) bool {
    if (a.tx_ns != b.tx_ns) return a.tx_ns < b.tx_ns;
    return a.tx_seq < b.tx_seq;
}

inline fn i64ToSortable(x: i64) u64 {
    return @as(u64, @bitCast(x)) ^ (@as(u64, 1) << 63);
}

fn eavtKey(a: fmt.EavtEntry) u192 {
    return (@as(u192, a.entity) << 128) |
        (@as(u192, a.attr_id) << 96) |
        (@as(u192, i64ToSortable(a.tx_ns)) << 32) |
        @as(u192, a.datom_idx);
}

fn avetKey(a: fmt.AvetEntry) u192 {
    return (@as(u192, a.attr_id) << 160) |
        (@as(u192, a.val_key) << 96) |
        (@as(u192, i64ToSortable(a.tx_ns)) << 32) |
        @as(u192, a.datom_idx);
}

fn radixSortU192(comptime T: type, comptime keyFn: fn (T) u192, items: []T, scratch: []T) void {
    const n = items.len;
    if (n <= 1) return;
    const n_passes = 24;
    var hists: [n_passes][256]usize = @splat(@splat(0));
    for (items) |it| {
        const k = keyFn(it);
        inline for (0..n_passes) |p| {
            const byte: u8 = @truncate(k >> @intCast(p * 8));
            hists[p][byte] += 1;
        }
    }
    var src = items;
    var dst = scratch[0..n];
    var in_scratch = false;
    inline for (0..n_passes) |p| {
        var trivial = false;
        for (hists[p]) |c| {
            if (c == n) {
                trivial = true;
                break;
            }
            if (c != 0) break;
        }
        if (!trivial) {
            var sum: usize = 0;
            for (&hists[p]) |*c| {
                const cnt = c.*;
                c.* = sum;
                sum += cnt;
            }
            for (src) |it| {
                const k = keyFn(it);
                const byte: u8 = @truncate(k >> @intCast(p * 8));
                const pos = hists[p][byte];
                dst[pos] = it;
                hists[p][byte] = pos + 1;
            }
            const tmp = src;
            src = dst;
            dst = tmp;
            in_scratch = !in_scratch;
        }
    }
    if (in_scratch) @memcpy(items, scratch[0..n]);
}

fn eavtLess(_: void, a: fmt.EavtEntry, b: fmt.EavtEntry) bool {
    if (a.entity != b.entity) return a.entity < b.entity;
    if (a.attr_id != b.attr_id) return a.attr_id < b.attr_id;
    if (a.tx_ns != b.tx_ns) return a.tx_ns < b.tx_ns;
    return a.datom_idx < b.datom_idx;
}

fn avetLess(_: void, a: fmt.AvetEntry, b: fmt.AvetEntry) bool {
    if (a.attr_id != b.attr_id) return a.attr_id < b.attr_id;
    if (a.val_key != b.val_key) return a.val_key < b.val_key;
    if (a.tx_ns != b.tx_ns) return a.tx_ns < b.tx_ns;
    return a.datom_idx < b.datom_idx;
}
