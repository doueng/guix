//! Zero-copy PROT_READ | MAP_SHARED reader for virke.facts.
//!
//! Readers never take locks, never write to segment files, and never stall writers.
//! Supports zone-map & Bloom segment pruning, 16 KB fence-accelerated EAVT/AVET
//! binary search, T-log time-range scans, hot-tail reverse scans via lock-free
//! seqlock watermarks, and point-in-time `as-of` reconstruction.
const std = @import("std");
const linux = std.os.linux;
const sys = @import("sys");
const fmt = @import("format.zig");
const store = @import("store.zig");
const fsmod = @import("fs.zig");

pub const ReaderError = error{
    OpenFailed,
    MmapFailed,
    CorruptManifest,
    CorruptSegment,
    PathTooLong,
    OutOfMemory,
};

fn isErr(rc: usize) bool {
    return linux.errno(rc) != .SUCCESS;
}

pub const AttrName = struct {
    ns: []const u8,
    name: []const u8,
};

pub const ResolvedDatom = struct {
    seg: *const MappedSegment,
    datom: fmt.Datom,

    pub inline fn attrName(self: ResolvedDatom) ?AttrName {
        return self.seg.attrName(self.datom.attr_id);
    }

    pub inline fn leafPtr(self: ResolvedDatom) ?[*]const u8 {
        if (self.datom.val_kind != .snabb_leaf) return null;
        return self.seg.arenaSlice(@intCast(self.datom.val_raw), self.datom.val_len);
    }

    pub inline fn flatBlob(self: ResolvedDatom) ?[]const u8 {
        if (self.datom.val_kind != .flat_blob) return null;
        const p = self.seg.arenaSlice(@intCast(self.datom.val_raw), self.datom.val_len) orelse return null;
        return p[0..self.datom.val_len];
    }

    pub inline fn strBytes(self: ResolvedDatom) ?[]const u8 {
        const p = self.leafPtr() orelse return null;
        const obj: *const fmt.SnabbObj = @ptrCast(@alignCast(p));
        if (obj.tag != fmt.SNABB_TAG_STRING) return null;
        const s: *const fmt.SnabbStr = @ptrCast(@alignCast(p));
        return s.bytes();
    }

    pub inline fn intVal(self: ResolvedDatom) ?i64 {
        if (self.datom.val_kind == .snabb_imm and fmt.snabbIsFix(self.datom.val_raw)) {
            return fmt.snabbGetFix(self.datom.val_raw);
        }
        if (self.datom.val_kind == .snabb_leaf) {
            const p = self.leafPtr() orelse return null;
            const obj: *const fmt.SnabbObj = @ptrCast(@alignCast(p));
            if (obj.tag == fmt.SNABB_TAG_LONG) {
                return @as(*const fmt.SnabbLong, @ptrCast(@alignCast(p))).v;
            }
        }
        return null;
    }

    pub inline fn floatVal(self: ResolvedDatom) ?f64 {
        if (self.datom.val_kind == .f64_inline) {
            return @bitCast(self.datom.val_raw);
        }
        if (self.datom.val_kind == .snabb_leaf) {
            const p = self.leafPtr() orelse return null;
            const obj: *const fmt.SnabbObj = @ptrCast(@alignCast(p));
            if (obj.tag == fmt.SNABB_TAG_DOUBLE) {
                return @as(*const fmt.SnabbDouble, @ptrCast(@alignCast(p))).v;
            }
        }
        return null;
    }
};

pub const MappedSegment = struct {
    seg_id: u64,
    is_hot: bool,
    base: [*]align(std.heap.page_size_min) const u8,
    len: usize,
    hdr: *const fmt.SegmentHeader,
    /// Optional opaque pointer for consumer-attached LUT (e.g. snabb's kw_lut).
    user_ctx: usize = 0,
    fs: fsmod.Fs = fsmod.real,
    /// The whole T-log of a sealed segment. Empty for a hot one, whose length
    /// is whatever watermark the caller read; see hotTlog.
    tlog: fmt.Tlog = .{ .aos = &.{} },

    pub fn mapFile(path: []const u8, seg_id: u64, is_hot: bool, verify_crc: bool) ReaderError!MappedSegment {
        return mapFileFs(fsmod.real, path, seg_id, is_hot, verify_crc);
    }

    pub fn mapFileFs(fs: fsmod.Fs, path: []const u8, seg_id: u64, is_hot: bool, verify_crc: bool) ReaderError!MappedSegment {
        const fd = fs.open(path, .read) catch return error.OpenFailed;
        defer fs.close(fd);
        const size = fs.size(fd) catch return error.OpenFailed;
        if (size < fmt.PAGE_SIZE) return error.CorruptSegment;
        const len: usize = @intCast(size);

        const mapped = fs.map(fd, len, false) catch return error.MmapFailed;
        const base: [*]align(std.heap.page_size_min) const u8 = mapped.ptr;

        const hdr: *const fmt.SegmentHeader = @ptrCast(base);
        if (!std.mem.eql(u8, &hdr.magic, &fmt.SEG_MAGIC) or (is_hot and hdr.version != fmt.FORMAT_VERSION)) {
            fs.unmap(mapped);
            return error.CorruptSegment;
        }
        if (!is_hot) {
            if (hdr.state != fmt.SEG_STATE_SEALED) {
                fs.unmap(mapped);
                return error.CorruptSegment;
            }
            if (verify_crc) {
                var hdr_copy = hdr.*;
                hdr_copy.header_crc32 = 0;
                if (fmt.crc32c(std.mem.asBytes(&hdr_copy)) != hdr.header_crc32) {
                    fs.unmap(mapped);
                    return error.CorruptSegment;
                }
                if (fmt.crc32c(base[fmt.PAGE_SIZE..len]) != hdr.file_crc32) {
                    fs.unmap(mapped);
                    return error.CorruptSegment;
                }
            }
        }
        const tlog: fmt.Tlog = if (is_hot) .{ .aos = &.{} } else fmt.Tlog.ofSealed(hdr, base, len) orelse {
            fs.unmap(mapped);
            return error.CorruptSegment;
        };

        return .{
            .seg_id = seg_id,
            .is_hot = is_hot,
            .base = base,
            .len = len,
            .hdr = hdr,
            .fs = fs,
            .tlog = tlog,
        };
    }

    /// What the producer stamped on T-log datom `i` (0 where it stamped
    /// nothing, or when the segment predates the column); tx_ns is the
    /// store's own clock when the segment has SEG_FLAG_SERVER_TX_NS.
    pub fn producerNs(self: *const MappedSegment, i: usize) i64 {
        const src_off = fmt.segmentSrcOff(self.hdr);
        if (src_off < fmt.PAGE_SIZE) return 0;
        const off: usize = @intCast(src_off);
        const n: usize = @intCast(self.hdr.max_datoms);
        const cap = if (self.is_hot) n else @as(usize, @intCast(self.hdr.datom_count));
        if (off % 8 != 0 or i >= cap or off > self.len or (i + 1) * @sizeOf(i64) > self.len - off) return 0;
        return @as([*]const i64, @ptrCast(@alignCast(self.base + off)))[i];
    }

    pub fn unmap(self: *MappedSegment) void {
        if (self.len > 0) {
            self.fs.unmap(@constCast(self.base)[0..self.len]);
            self.len = 0;
        }
    }

    pub inline fn vaStart(self: *const MappedSegment) usize {
        return @intFromPtr(self.base);
    }

    pub inline fn vaEnd(self: *const MappedSegment) usize {
        return @intFromPtr(self.base) + self.len;
    }

    pub inline fn watermark(self: *const MappedSegment) fmt.Watermark {
        if (!self.is_hot) {
            return .{
                .datom_count = self.hdr.datom_count,
                .arena_used = self.hdr.arena_used,
                .dict_count = self.hdr.dict_count,
                .max_tx_seq = self.hdr.max_tx_seq,
                .max_tx_ns = self.hdr.max_tx_ns,
            };
        }
        return fmt.readWatermark(self.hdr);
    }

    pub inline fn readDatom(self: *const MappedSegment, i: usize) fmt.Datom {
        return self.tlog.at(i);
    }

    pub inline fn soaColumns(self: *const MappedSegment) ?fmt.SoaColumns {
        return switch (self.tlog) {
            .aos => null,
            .soa => |c| c,
        };
    }

    /// Every tombstone the segment holds, in T-log order.
    pub fn scanTombstones(self: *const MappedSegment, ctx: anytype, comptime cb: fn (@TypeOf(ctx), entity: u64, tx_ns: i64) bool) void {
        const log = self.committedTlog();
        var it = log.rows(0, log.count(), null, .tombstones);
        while (it.next()) |i| if (!cb(ctx, log.entityAt(i), log.txNs(i))) return;
    }

    /// Every datom a reader may see, in either layout.
    pub fn committedTlog(self: *const MappedSegment) fmt.Tlog {
        return if (self.is_hot) .{ .aos = self.hotTlog(self.watermark().datom_count) } else self.tlog;
    }

    /// The first `count` datoms of a hot segment.
    pub inline fn hotTlog(self: *const MappedSegment, count: u64) []const fmt.Datom {
        std.debug.assert(self.is_hot);
        const off: usize = @intCast(self.hdr.tlog_off);
        const ptr: [*]const fmt.Datom = @ptrCast(@alignCast(self.base + off));
        return ptr[0..@intCast(count)];
    }

    pub inline fn arenaBytes(self: *const MappedSegment, used: u64) []const u8 {
        const off: usize = @intCast(self.hdr.arena_off);
        return (self.base + off)[0..@intCast(used)];
    }

    pub inline fn arenaSlice(self: *const MappedSegment, off: usize, len: usize) ?[*]const u8 {
        const base_off: usize = @intCast(self.hdr.arena_off);
        if (base_off + off + len > self.len) return null;
        return self.base + base_off + off;
    }

    pub inline fn dictSlice(self: *const MappedSegment, count: u32) []const fmt.DictSlot {
        const off: usize = @intCast(self.hdr.dict_off);
        const ptr: [*]const fmt.DictSlot = @ptrCast(@alignCast(self.base + off));
        return ptr[0..count];
    }

    pub fn attrName(self: *const MappedSegment, attr_id: u32) ?AttrName {
        const wm = self.watermark();
        if (attr_id >= wm.dict_count) return null;
        const ds = self.dictSlice(wm.dict_count)[attr_id];
        const arena = self.arenaBytes(wm.arena_used);
        const start: usize = ds.str_off;
        const end = start + ds.ns_len + ds.name_len;
        if (end > arena.len) return null;
        return .{
            .ns = arena[start .. start + ds.ns_len],
            .name = arena[start + ds.ns_len .. end],
        };
    }

    /// Resolves (ns, name) -> attr_id within this segment (linear scan over compact dict, zero-alloc).
    pub fn findAttrId(self: *const MappedSegment, ns: []const u8, name: []const u8) ?u32 {
        const wm = self.watermark();
        const dict = self.dictSlice(wm.dict_count);
        const arena = self.arenaBytes(wm.arena_used);
        for (dict, 0..) |ds, i| {
            if (ds.ns_len != ns.len or ds.name_len != name.len) continue;
            const start: usize = ds.str_off;
            if (start + ds.ns_len + ds.name_len > arena.len) continue;
            if (std.mem.eql(u8, arena[start .. start + ds.ns_len], ns) and
                std.mem.eql(u8, arena[start + ds.ns_len .. start + ds.ns_len + ds.name_len], name))
            {
                return @intCast(i);
            }
        }
        return null;
    }

    pub inline fn eavtSlice(self: *const MappedSegment) []const fmt.EavtEntry {
        if (self.is_hot or self.hdr.eavt_count == 0) return &.{};
        const ptr: [*]const fmt.EavtEntry = @ptrCast(@alignCast(self.base + @as(usize, @intCast(self.hdr.eavt_off))));
        return ptr[0..self.hdr.eavt_count];
    }

    pub inline fn avetSlice(self: *const MappedSegment) []const fmt.AvetEntry {
        if (self.is_hot or self.hdr.avet_count == 0) return &.{};
        const ptr: [*]const fmt.AvetEntry = @ptrCast(@alignCast(self.base + @as(usize, @intCast(self.hdr.avet_off))));
        return ptr[0..self.hdr.avet_count];
    }

    pub inline fn eavtFences(self: *const MappedSegment) []const fmt.FenceEntry {
        if (self.is_hot or self.hdr.eavt_fence_count == 0) return &.{};
        const ptr: [*]const fmt.FenceEntry = @ptrCast(@alignCast(self.base + @as(usize, @intCast(self.hdr.fence_off))));
        return ptr[0..self.hdr.eavt_fence_count];
    }

    pub inline fn avetFences(self: *const MappedSegment) []const fmt.FenceEntry {
        if (self.is_hot or self.hdr.avet_fence_count == 0) return &.{};
        const ptr: [*]const fmt.FenceEntry = @ptrCast(@alignCast(self.base + @as(usize, @intCast(self.hdr.fence_off))));
        return ptr[self.hdr.eavt_fence_count .. self.hdr.eavt_fence_count + self.hdr.avet_fence_count];
    }

    pub fn zoneForAttr(self: *const MappedSegment, attr_id: u32) ?fmt.ZoneEntry {
        if (self.is_hot) return null;
        for (fmt.segmentZones(self.hdr)) |z| {
            if (z.attr_id == attr_id) return z;
        }
        return null;
    }

    /// Fence-accelerated lower_bound on sorted EAVT for (entity, optional attr_id).
    pub fn eavtLowerBound(self: *const MappedSegment, entity: u64, attr_id: ?u32) usize {
        const entries = self.eavtSlice();
        if (entries.len == 0) return 0;
        const fences = self.eavtFences();

        var lo: usize = 0;
        var hi: usize = entries.len;
        if (fences.len > 1) {
            var flo: usize = 0;
            var fhi: usize = fences.len;
            while (flo < fhi) {
                const mid = flo + (fhi - flo) / 2;
                const f = fences[mid];
                const less = if (f.key_a != entity) f.key_a < entity else if (attr_id) |aid| f.key_b < aid else false;
                if (less) {
                    flo = mid + 1;
                } else {
                    fhi = mid;
                }
            }
            const block = if (flo > 0) flo - 1 else 0;
            lo = fences[block].entry_idx;
            hi = if (flo < fences.len) fences[flo].entry_idx else entries.len;
        }

        while (lo < hi) {
            const mid = lo + (hi - lo) / 2;
            const e = entries[mid];
            const less = if (e.entity != entity) e.entity < entity else if (attr_id) |aid| e.attr_id < aid else false;
            if (less) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    /// Fence-accelerated lower_bound on sorted AVET for (attr_id, min_val_key).
    pub fn avetLowerBound(self: *const MappedSegment, attr_id: u32, min_val_key: u64) usize {
        const entries = self.avetSlice();
        if (entries.len == 0) return 0;
        const fences = self.avetFences();

        var lo: usize = 0;
        var hi: usize = entries.len;
        if (fences.len > 1) {
            var flo: usize = 0;
            var fhi: usize = fences.len;
            while (flo < fhi) {
                const mid = flo + (fhi - flo) / 2;
                const f = fences[mid];
                const less = if (f.key_a != attr_id) f.key_a < attr_id else f.key_b < min_val_key;
                if (less) {
                    flo = mid + 1;
                } else {
                    fhi = mid;
                }
            }
            const block = if (flo > 0) flo - 1 else 0;
            lo = fences[block].entry_idx;
            hi = if (flo < fences.len) fences[flo].entry_idx else entries.len;
        }

        while (lo < hi) {
            const mid = lo + (hi - lo) / 2;
            const e = entries[mid];
            const less = if (e.attr_id != attr_id) e.attr_id < attr_id else e.val_key < min_val_key;
            if (less) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }
};

pub const StoreReader = struct {
    gpa: std.mem.Allocator,
    dir: []u8,
    manifest_gen: u64 = 0,
    sealed: std.ArrayListUnmanaged(MappedSegment) = .empty,
    hot: ?MappedSegment = null,
    verify_crc_on_open: bool = false,
    fs: fsmod.Fs = fsmod.real,

    pub fn open(gpa: std.mem.Allocator, dir: []const u8) ReaderError!StoreReader {
        return openFs(gpa, dir, fsmod.real);
    }

    pub fn openFs(gpa: std.mem.Allocator, dir: []const u8, fs: fsmod.Fs) ReaderError!StoreReader {
        const dir_copy = gpa.dupe(u8, dir) catch return error.OutOfMemory;
        errdefer gpa.free(dir_copy);
        var self = StoreReader{
            .gpa = gpa,
            .dir = dir_copy,
            .fs = fs,
        };
        try self.refresh();
        return self;
    }

    pub fn close(self: *StoreReader) void {
        self.unmapAll();
        self.sealed.deinit(self.gpa);
        self.gpa.free(self.dir);
    }

    fn unmapAll(self: *StoreReader) void {
        for (self.sealed.items) |*s| s.unmap();
        self.sealed.clearRetainingCapacity();
        if (self.hot) |*h| {
            h.unmap();
            self.hot = null;
        }
    }

    /// Reloads manifest.bin if its generation advanced; maps newly sealed segments
    /// and the current hot segment while preserving already-mapped segments.
    pub fn refresh(self: *StoreReader) ReaderError!void {
        const loaded = (store.loadManifestSlotFs(self.fs, self.dir) catch |e| switch (e) {
            error.CorruptManifest => return error.CorruptManifest,
            error.PathTooLong => return error.PathTooLong,
            else => return error.OpenFailed,
        }) orelse return;

        if (loaded.slot.gen == self.manifest_gen and self.hot != null) return;

        var next_sealed: std.ArrayListUnmanaged(MappedSegment) = .empty;
        errdefer {
            for (next_sealed.items) |*s| s.unmap();
            next_sealed.deinit(self.gpa);
        }

        for (loaded.slot.segments[0..loaded.slot.seg_count]) |me| {
            var reused: ?MappedSegment = null;
            for (self.sealed.items) |*old| {
                if (old.seg_id == me.seg_id and old.len > 0) {
                    reused = old.*;
                    old.len = 0;
                    break;
                }
            }
            if (reused) |seg| {
                next_sealed.append(self.gpa, seg) catch return error.OutOfMemory;
            } else {
                var pbuf: [sys.max_path_bytes]u8 = undefined;
                const path = store.formatSegPath(&pbuf, self.dir, me.seg_id, "sealed") catch return error.PathTooLong;
                const seg = MappedSegment.mapFileFs(self.fs, path, me.seg_id, false, self.verify_crc_on_open) catch continue;
                next_sealed.append(self.gpa, seg) catch return error.OutOfMemory;
            }
        }

        for (self.sealed.items) |*old| old.unmap();
        self.sealed.deinit(self.gpa);
        self.sealed = next_sealed;

        if (self.hot == null or self.hot.?.seg_id != loaded.slot.hot_seg_id) {
            if (self.hot) |*h| {
                h.unmap();
                self.hot = null;
            }
            var hbuf: [sys.max_path_bytes]u8 = undefined;
            const hpath = store.formatSegPath(&hbuf, self.dir, loaded.slot.hot_seg_id, "hot") catch return error.PathTooLong;
            self.hot = MappedSegment.mapFileFs(self.fs, hpath, loaded.slot.hot_seg_id, true, false) catch null;
        }

        self.manifest_gen = loaded.slot.gen;
    }

    pub fn totalDatoms(self: *const StoreReader) u64 {
        var total: u64 = 0;
        for (self.sealed.items) |*s| total += s.hdr.datom_count;
        if (self.hot) |*h| total += h.watermark().datom_count;
        return total;
    }

    pub fn totalMappedBytes(self: *const StoreReader) usize {
        var total: usize = 0;
        for (self.sealed.items) |*s| total += s.len;
        if (self.hot) |*h| total += h.len;
        return total;
    }

    /// Returns true if a tombstone for `entity` exists at or before `as_of_ns`.
    pub fn isTombstoned(self: *const StoreReader, entity: u64, as_of_ns: i64) bool {
        if (self.hot) |*h| {
            const wm = h.watermark();
            if (wm.datom_count > 0 and fmt.bloomMayContain(fmt.segmentBloom(h.hdr), entity)) {
                const tlog = h.hotTlog(wm.datom_count);
                var i = tlog.len;
                while (i > 0) {
                    i -= 1;
                    const d = tlog[i];
                    if (d.entity == entity and d.op == .tombstone and d.tx_ns <= as_of_ns) return true;
                }
            }
        }
        var si = self.sealed.items.len;
        while (si > 0) {
            si -= 1;
            const s = &self.sealed.items[si];
            if (s.hdr.min_tx_ns > as_of_ns) continue;
            if (!fmt.bloomMayContain(fmt.segmentBloom(s.hdr), entity)) continue;
            const eavt = s.eavtSlice();
            var idx = s.eavtLowerBound(entity, null);
            while (idx < eavt.len and eavt[idx].entity == entity) : (idx += 1) {
                if (eavt[idx].tx_ns <= as_of_ns and s.tlog.opAt(eavt[idx].datom_idx) == .tombstone) return true;
            }
        }
        return false;
    }

    /// Zero-alloc EAVT lookup for `entity` (optional attribute filter & optional `as_of_ns`).
    /// Calls `cb(ctx, ResolvedDatom) bool`; returning false stops iteration early.
    pub fn scanEntity(
        self: *const StoreReader,
        entity: u64,
        attr_ns: ?[]const u8,
        attr_name: ?[]const u8,
        as_of_ns: ?i64,
        ctx: anytype,
        comptime cb: fn (@TypeOf(ctx), ResolvedDatom) bool,
    ) void {
        const limit_ns = as_of_ns orelse std.math.maxInt(i64);
        if (self.isTombstoned(entity, limit_ns)) return;

        for (self.sealed.items) |*s| {
            if (s.hdr.min_tx_ns > limit_ns) continue;
            if (!fmt.bloomMayContain(fmt.segmentBloom(s.hdr), entity)) continue;

            const wanted_attr: ?u32 = if (attr_ns != null and attr_name != null)
                s.findAttrId(attr_ns.?, attr_name.?) orelse continue
            else
                null;

            const eavt = s.eavtSlice();
            var idx = s.eavtLowerBound(entity, wanted_attr);
            while (idx < eavt.len and eavt[idx].entity == entity) : (idx += 1) {
                if (wanted_attr) |aid| {
                    if (eavt[idx].attr_id != aid) break;
                }
                if (eavt[idx].tx_ns > limit_ns) continue;
                if (!cb(ctx, .{ .seg = s, .datom = s.readDatom(eavt[idx].datom_idx) })) return;
            }
        }

        if (self.hot) |*h| {
            const wm = h.watermark();
            if (wm.datom_count == 0) return;
            if (!fmt.bloomMayContain(fmt.segmentBloom(h.hdr), entity)) return;
            const wanted_attr: ?u32 = if (attr_ns != null and attr_name != null)
                h.findAttrId(attr_ns.?, attr_name.?) orelse return
            else
                null;
            const tlog = h.hotTlog(wm.datom_count);
            for (tlog) |d| {
                if (d.entity != entity) continue;
                if (wanted_attr) |aid| {
                    if (d.attr_id != aid) continue;
                }
                if (d.tx_ns > limit_ns) continue;
                if (!cb(ctx, .{ .seg = h, .datom = d })) return;
            }
        }
    }

    /// Zero-alloc point-in-time `as-of` lookup returning the latest asserted value
    /// for (entity, attr_ns/attr_name) at or before `as_of_ns` (returns null if retracted/tombstoned).
    pub fn latestAttrAsOf(
        self: *const StoreReader,
        entity: u64,
        attr_ns: []const u8,
        attr_name: []const u8,
        as_of_ns: i64,
    ) ?ResolvedDatom {
        if (self.isTombstoned(entity, as_of_ns)) return null;

        if (self.hot) |*h| {
            const wm = h.watermark();
            if (wm.datom_count > 0 and fmt.bloomMayContain(fmt.segmentBloom(h.hdr), entity)) {
                if (h.findAttrId(attr_ns, attr_name)) |aid| {
                    const tlog = h.hotTlog(wm.datom_count);
                    var i = tlog.len;
                    while (i > 0) {
                        i -= 1;
                        const d = tlog[i];
                        if (d.entity == entity and d.attr_id == aid and d.tx_ns <= as_of_ns) {
                            if (d.op == .retract or d.op == .tombstone) return null;
                            return .{ .seg = h, .datom = d };
                        }
                    }
                }
            }
        }

        var si = self.sealed.items.len;
        while (si > 0) {
            si -= 1;
            const s = &self.sealed.items[si];
            if (s.hdr.min_tx_ns > as_of_ns) continue;
            if (!fmt.bloomMayContain(fmt.segmentBloom(s.hdr), entity)) continue;
            const aid = s.findAttrId(attr_ns, attr_name) orelse continue;

            const eavt = s.eavtSlice();
            var idx = s.eavtLowerBound(entity, aid);
            var newest: ?u32 = null;
            var newest_seq: u64 = 0;
            while (idx < eavt.len and eavt[idx].entity == entity and eavt[idx].attr_id == aid) : (idx += 1) {
                if (eavt[idx].tx_ns > as_of_ns) break;
                const row = eavt[idx].datom_idx;
                const seq = s.tlog.seqAt(row);
                if (newest == null or seq > newest_seq) {
                    newest = row;
                    newest_seq = seq;
                }
            }
            if (newest) |row| {
                const d = s.readDatom(row);
                return if (d.op == .retract or d.op == .tombstone) null else .{ .seg = s, .datom = d };
            }
        }
        return null;
    }

    /// Zero-alloc AVET range scan for `attr_ns/attr_name` with val_key in [min_vk, max_vk]
    /// and tx_ns in [since_ns, until_ns]. Prunes cold segments via Zone Maps.
    pub fn scanAvet(
        self: *const StoreReader,
        attr_ns: []const u8,
        attr_name: []const u8,
        min_vk: u64,
        max_vk: u64,
        since_ns: i64,
        until_ns: i64,
        ctx: anytype,
        comptime cb: fn (@TypeOf(ctx), ResolvedDatom) bool,
    ) void {
        for (self.sealed.items) |*s| {
            if (s.hdr.max_tx_ns < since_ns or s.hdr.min_tx_ns > until_ns) continue;
            const aid = s.findAttrId(attr_ns, attr_name) orelse continue;
            if (s.zoneForAttr(aid)) |z| {
                if (z.max_val_key < min_vk or z.min_val_key > max_vk) continue;
            }
            const avet = s.avetSlice();
            var idx = s.avetLowerBound(aid, min_vk);
            while (idx < avet.len and avet[idx].attr_id == aid and avet[idx].val_key <= max_vk) : (idx += 1) {
                if (avet[idx].tx_ns < since_ns or avet[idx].tx_ns > until_ns) continue;
                const d = s.readDatom(avet[idx].datom_idx);
                if (d.op == .tombstone) continue;
                if (!cb(ctx, .{ .seg = s, .datom = d })) return;
            }
        }

        if (self.hot) |*h| {
            const wm = h.watermark();
            if (wm.datom_count == 0) return;
            if (wm.max_tx_ns < since_ns or h.hdr.min_tx_ns > until_ns) return;
            const aid = h.findAttrId(attr_ns, attr_name) orelse return;
            const tlog = h.hotTlog(wm.datom_count);
            const arena = h.arenaBytes(wm.arena_used);
            for (tlog) |d| {
                if (d.attr_id != aid) continue;
                if (d.tx_ns < since_ns or d.tx_ns > until_ns) continue;
                if (d.op == .tombstone) continue;
                const vk = fmt.datomValKey(d, arena);
                if (vk < min_vk or vk > max_vk) continue;
                if (!cb(ctx, .{ .seg = h, .datom = d })) return;
            }
        }
    }

    /// Zero-alloc T-log time-range scan in [since_ns, until_ns] (optional
    /// attribute filter). Binary search only where the segment says its
    /// T-log is time-sorted; elsewhere every datom is tested.
    pub fn scanTimeRange(
        self: *const StoreReader,
        since_ns: i64,
        until_ns: i64,
        attr_ns: ?[]const u8,
        attr_name: ?[]const u8,
        ctx: anytype,
        comptime cb: fn (@TypeOf(ctx), ResolvedDatom) bool,
    ) void {
        var it: RangeRows = .{ .rd = self, .since_ns = since_ns, .until_ns = until_ns, .attr_ns = attr_ns, .attr_name = attr_name, .ops = .live };
        while (it.nextSegment()) {
            while (it.next()) |i| {
                if (!cb(ctx, .{ .seg = it.seg, .datom = it.tlog.at(i) })) return;
            }
        }
    }

    /// `op` over the numbers asserted for an attribute in [since_ns, until_ns],
    /// in scanTimeRange order. Null when only the values themselves can answer:
    /// one is not a long or a double, or min/max would compare a long with a
    /// double.
    pub fn aggregateRange(
        self: *const StoreReader,
        since_ns: i64,
        until_ns: i64,
        attr_ns: []const u8,
        attr_name: []const u8,
        comptime op: AggOp,
    ) ?Aggregate {
        var acc: Aggregate = .{};
        var it: RangeRows = .{ .rd = self, .since_ns = since_ns, .until_ns = until_ns, .attr_ns = attr_ns, .attr_name = attr_name, .ops = .asserted };
        while (it.nextSegment()) {
            while (it.next()) |i| {
                const v = numberAt(it.seg, &it.tlog, i) orelse return null;
                if (!acc.add(op, v)) return null;
            }
        }
        return acc;
    }
};

pub const AggOp = enum { count, min, max, sum };

pub const Number = union(enum) { long: i64, double: f64 };

pub const Aggregate = struct {
    n: u64 = 0,
    longs: i128 = 0,
    doubles: f64 = 0,
    any_double: bool = false,
    /// The lowest or highest so far, the earliest among equals. NaN beats all.
    best: ?Number = null,

    inline fn add(acc: *Aggregate, comptime op: AggOp, v: Number) bool {
        acc.n += 1;
        switch (op) {
            .count => {},
            .sum => switch (v) {
                .long => |x| acc.longs += x,
                .double => |x| {
                    acc.doubles += x;
                    acc.any_double = true;
                },
            },
            .min, .max => {
                const best = acc.best orelse {
                    acc.best = v;
                    return true;
                };
                if (std.meta.activeTag(best) != std.meta.activeTag(v)) return false;
                const better = switch (v) {
                    .long => |x| if (op == .min) x < best.long else x > best.long,
                    .double => |x| !std.math.isNan(best.double) and
                        (std.math.isNan(x) or if (op == .min) x < best.double else x > best.double),
                };
                if (better) acc.best = v;
            },
        }
        return true;
    }
};

inline fn numberAt(seg: *const MappedSegment, tlog: *const fmt.Tlog, i: usize) ?Number {
    const kind, const raw = tlog.valueAt(i);
    switch (kind) {
        .snabb_imm => return if (fmt.snabbIsFix(raw)) .{ .long = fmt.snabbGetFix(raw) } else null,
        .f64_inline => return .{ .double = @bitCast(raw) },
        .snabb_leaf => {
            const v: ResolvedDatom = .{ .seg = seg, .datom = tlog.at(i) };
            if (v.intVal()) |x| return .{ .long = x };
            return .{ .double = v.floatVal() orelse return null };
        },
        .kw_id, .flat_blob, .entity_ref => return null,
    }
}

/// The rows of a time range, segment by segment: sealed ones in manifest
/// order, then the hot one.
const RangeRows = struct {
    rd: *const StoreReader,
    since_ns: i64,
    until_ns: i64,
    attr_ns: ?[]const u8,
    attr_name: ?[]const u8,
    ops: fmt.OpFilter,

    seg_idx: usize = 0,
    seg: *const MappedSegment = undefined,
    tlog: fmt.Tlog = undefined,
    rows: fmt.Tlog.Rows = undefined,
    test_time: bool = undefined,

    fn nextSegment(it: *RangeRows) bool {
        while (true) {
            const sealed = it.rd.sealed.items;
            if (it.seg_idx > sealed.len) return false;
            const seg = if (it.seg_idx < sealed.len) &sealed[it.seg_idx] else if (it.rd.hot) |*h| h else return false;
            it.seg_idx += 1;

            const wm = seg.watermark();
            if (wm.datom_count == 0 or wm.max_tx_ns < it.since_ns or seg.hdr.min_tx_ns > it.until_ns) continue;
            const attr: ?u32 = if (it.attr_ns != null and it.attr_name != null)
                seg.findAttrId(it.attr_ns.?, it.attr_name.?) orelse continue
            else
                null;

            it.seg = seg;
            it.tlog = if (seg.is_hot) .{ .aos = seg.hotTlog(wm.datom_count) } else seg.tlog;
            const sorted = !seg.is_hot and seg.hdr.flags & fmt.SEG_FLAG_TLOG_TIME_SORTED != 0;
            it.test_time = !sorted;
            const n = it.tlog.count();
            const from = if (sorted) it.tlog.lowerBound(it.since_ns) else 0;
            const to = if (sorted and it.until_ns != std.math.maxInt(i64)) it.tlog.lowerBound(it.until_ns + 1) else n;
            it.rows = it.tlog.rows(from, @max(from, to), attr, it.ops);
            return true;
        }
    }

    inline fn next(it: *RangeRows) ?usize {
        while (it.rows.next()) |i| {
            if (it.test_time) {
                const t = it.tlog.txNs(i);
                if (t < it.since_ns or t > it.until_ns) continue;
            }
            return i;
        }
        return null;
    }
};
