//! On-disk binary format for virke.facts: 16 KB page-aligned mmap'd EAVT segments,
//! pre-hashed snabb-compatible leaf objects, sorted EAVT/AVET indexes, zone maps,
//! entity Bloom filter, and A/B double-buffered manifest.
const std = @import("std");

/// Apple Silicon M1 native hardware page size (CONFIG_ARM64_16K_PAGES=y).
pub const PAGE_SIZE: usize = 16 * 1024;
pub const FORMAT_VERSION: u32 = 1;
/// A sealed segment whose T-log is eight page-aligned columns (Tlog.soa)
/// instead of an array of Datom. Hot segments, rings and the manifest stay
/// at FORMAT_VERSION.
pub const FORMAT_VERSION_V2: u32 = 2;

pub const SEG_MAGIC: [8]u8 = "FBBFACT1".*;
pub const MANIFEST_MAGIC: [8]u8 = "FBBMNF01".*;
pub const RING_MAGIC: [8]u8 = "FBBRNG01".*;
pub const BATCH_MAGIC: u32 = 0x54424246;

pub const SEG_STATE_HOT: u32 = 0;
pub const SEG_STATE_SEALED: u32 = 1;

/// MADV_NOHUGEPAGE on Linux (prevents 32 MB THP bloat on 16 KB ARM64 pages).
pub const MADV_NOHUGEPAGE: u32 = 15;

pub inline fn alignPage(n: usize) usize {
    return (n + PAGE_SIZE - 1) & ~(PAGE_SIZE - 1);
}

pub inline fn align8(n: usize) usize {
    return (n + 7) & ~@as(usize, 7);
}

pub const ValKind = enum(u8) {
    /// Raw 64-bit snabb.Value immediate (61-bit fixnum, char, nil, true, false).
    snabb_imm = 0,
    /// IEEE-754 f64 bit pattern (unboxed in native aggs, boxed or leaf-allocated on read).
    f64_inline = 1,
    /// u32 attr/sym dictionary index -> O(1) lookup in reader's kw_lut.
    kw_id = 2,
    /// Byte offset into Leaf Arena -> pre-hashed *SnabbStr / *SnabbDouble / *SnabbLong.
    snabb_leaf = 3,
    /// Byte offset into Leaf/Blob Arena -> self-contained FBBFLAT1 compound EDN frame.
    flat_blob = 4,
    /// u64 Entity ID (foreign reference for Datalog joins).
    entity_ref = 5,
};

pub const OpKind = enum(u8) {
    assert = 1,
    retract = 2,
    /// Full state checkpoint for bounded as-of replay.
    keyframe = 3,
    /// Privacy scrub marker; hides entity immediately and triggers compaction rewrite.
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

pub const FLAG_REDACTION_EXEMPT: u32 = 1 << 0;
pub const FLAG_DURABLE_SYNC: u32 = 1 << 1;

/// 48 bytes: fits cleanly in M1's 128-byte L1 cache lines (8 datoms per 3 cache lines).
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

/// 24-byte EAVT index entry sorted by (entity, attr_id, tx_ns, datom_idx).
pub const EavtEntry = extern struct {
    entity: u64,
    tx_ns: i64,
    attr_id: u32,
    datom_idx: u32,
};
comptime {
    std.debug.assert(@sizeOf(EavtEntry) == 24);
}

/// 24-byte AVET index entry sorted by (attr_id, val_key, tx_ns, datom_idx).
pub const AvetEntry = extern struct {
    val_key: u64,
    tx_ns: i64,
    attr_id: u32,
    datom_idx: u32,
};
comptime {
    std.debug.assert(@sizeOf(AvetEntry) == 24);
}

/// 16 KB block fence pointer for EAVT / AVET binary search (1-2 page faults max).
/// For EAVT: key_a = entity, key_b = (@as(u64, attr_id) << 32) | ... (we store entity & attr_id + tx_ns).
/// For AVET: key_a = attr_id, key_b = val_key.
pub const FenceEntry = extern struct {
    key_a: u64,
    key_b: u64,
    entry_idx: u32,
    _pad: u32 = 0,
};
comptime {
    std.debug.assert(@sizeOf(FenceEntry) == 24);
}

pub const FENCE_STRIDE: usize = PAGE_SIZE / @sizeOf(EavtEntry);

/// Per-attribute zone map for O(1) segment pruning without faulting cold pages.
pub const ZoneEntry = extern struct {
    min_val_key: u64,
    max_val_key: u64,
    attr_id: u32,
    count: u32,
};
comptime {
    std.debug.assert(@sizeOf(ZoneEntry) == 24);
}

/// 8-byte dictionary slot indexed by attr_id; strings live in the arena at arena[str_off..].
/// Layout at arena[str_off]: ns bytes (ns_len) followed immediately by name bytes (name_len).
pub const DictSlot = extern struct {
    str_off: u32,
    ns_len: u16,
    name_len: u16,
};
comptime {
    std.debug.assert(@sizeOf(DictSlot) == 8);
}

/// 16-byte batch integrity record for hot-segment crash tail recovery.
pub const BatchCheck = extern struct {
    magic: u32,
    datom_count: u32,
    arena_bytes: u32,
    crc32: u32,
};
comptime {
    std.debug.assert(@sizeOf(BatchCheck) == 16);
}

pub const BLOOM_BYTES: usize = 2048;
pub const MAX_ZONES: usize = 256;

/// Lives at offset 0 of every segment, padded to exactly 16 KB (Page 0).
pub const SegmentHeader = extern struct {
    magic: [8]u8,
    version: u32,
    state: u32,
    seg_id: u64,
    /// Atomic seqlock / publish watermark (odd while metadata updates; readers acquire).
    commit_seq: u64,
    datom_count: u64,
    arena_used: u64,
    dict_count: u32,
    batch_count: u32,
    min_tx_ns: i64,
    max_tx_ns: i64,
    min_tx_seq: u64,
    max_tx_seq: u64,
    tlog_off: u64,
    arena_off: u64,
    dict_off: u64,
    /// While hot: offset of BatchCheck array for crash recovery.
    /// When sealed: offset of sorted EavtEntry array.
    eavt_off: u64,
    avet_off: u64,
    fence_off: u64,
    eavt_count: u32,
    avet_count: u32,
    eavt_fence_count: u32,
    avet_fence_count: u32,
    zone_count: u32,
    /// Max capacity in hot segments (0 when sealed).
    max_datoms: u32,
    max_arena: u64,
    max_dict: u32,
    header_crc32: u32,
    file_crc32: u32,
    /// SEG_FLAG_* bits. Zero in segments sealed before the flags existed.
    flags: u32,
    bloom: [BLOOM_BYTES]u8,
    zones: [MAX_ZONES]ZoneEntry,
    /// Offset of the producer-time column (SEG_FLAG_PRODUCER_NS_V2): one i64 per
    /// T-log datom, in T-log order. Zero in segments written before it.
    src_off: u64,
    /// Byte offset of each T-log column, indexed by Col. Zero in v1 segments.
    col_offs: [col_count]u64,
    _page_pad: [PAGE_SIZE - 192 - col_count * 8 - BLOOM_BYTES - MAX_ZONES * @sizeOf(ZoneEntry)]u8,
};
comptime {
    std.debug.assert(@sizeOf(SegmentHeader) == PAGE_SIZE);
    std.debug.assert(@offsetOf(SegmentHeader, "magic") == 0);
    std.debug.assert(@offsetOf(SegmentHeader, "version") == 8);
    std.debug.assert(@offsetOf(SegmentHeader, "state") == 12);
    std.debug.assert(@offsetOf(SegmentHeader, "seg_id") == 16);
    std.debug.assert(@offsetOf(SegmentHeader, "commit_seq") == 24);
    std.debug.assert(@offsetOf(SegmentHeader, "datom_count") == 32);
    std.debug.assert(@offsetOf(SegmentHeader, "arena_used") == 40);
    std.debug.assert(@offsetOf(SegmentHeader, "dict_count") == 48);
    std.debug.assert(@offsetOf(SegmentHeader, "batch_count") == 52);
    std.debug.assert(@offsetOf(SegmentHeader, "min_tx_ns") == 56);
    std.debug.assert(@offsetOf(SegmentHeader, "max_tx_ns") == 64);
    std.debug.assert(@offsetOf(SegmentHeader, "min_tx_seq") == 72);
    std.debug.assert(@offsetOf(SegmentHeader, "max_tx_seq") == 80);
    std.debug.assert(@offsetOf(SegmentHeader, "tlog_off") == 88);
    std.debug.assert(@offsetOf(SegmentHeader, "arena_off") == 96);
    std.debug.assert(@offsetOf(SegmentHeader, "dict_off") == 104);
    std.debug.assert(@offsetOf(SegmentHeader, "eavt_off") == 112);
    std.debug.assert(@offsetOf(SegmentHeader, "avet_off") == 120);
    std.debug.assert(@offsetOf(SegmentHeader, "fence_off") == 128);
    std.debug.assert(@offsetOf(SegmentHeader, "eavt_count") == 136);
    std.debug.assert(@offsetOf(SegmentHeader, "avet_count") == 140);
    std.debug.assert(@offsetOf(SegmentHeader, "eavt_fence_count") == 144);
    std.debug.assert(@offsetOf(SegmentHeader, "avet_fence_count") == 148);
    std.debug.assert(@offsetOf(SegmentHeader, "zone_count") == 152);
    std.debug.assert(@offsetOf(SegmentHeader, "max_datoms") == 156);
    std.debug.assert(@offsetOf(SegmentHeader, "max_arena") == 160);
    std.debug.assert(@offsetOf(SegmentHeader, "max_dict") == 168);
    std.debug.assert(@offsetOf(SegmentHeader, "header_crc32") == 172);
    std.debug.assert(@offsetOf(SegmentHeader, "file_crc32") == 176);
    std.debug.assert(@offsetOf(SegmentHeader, "flags") == 180);
    std.debug.assert(@offsetOf(SegmentHeader, "bloom") == 184);
    std.debug.assert(@offsetOf(SegmentHeader, "zones") == 184 + BLOOM_BYTES);
    std.debug.assert(@offsetOf(SegmentHeader, "src_off") == 184 + BLOOM_BYTES + MAX_ZONES * @sizeOf(ZoneEntry));
    std.debug.assert(@offsetOf(SegmentHeader, "col_offs") == 8384);
    std.debug.assert(@offsetOf(SegmentHeader, "_page_pad") == 8448);
}

/// The T-log columns of a v2 segment, in file order. The last three are cold:
/// no scan or aggregate over inline values reads them.
pub const Col = enum(u3) { tx_ns, attr_id, kind_op_prod, entity, val_raw, tx_seq, val_len, flags };
pub const col_count = 8;

/// `val_kind | op << 8 | producer << 16`.
pub const KindOpProd = packed struct(u32) {
    val_kind: ValKind,
    op: OpKind,
    producer: u16,

    pub const op_mask: u32 = 0xff00;
    pub inline fn opBits(op: OpKind) u32 {
        return @as(u32, @backingInt(op)) << 8;
    }
};

pub const SoaColumns = struct {
    tx_ns: []const i64,
    attr_id: []const u32,
    kind_op_prod: []const KindOpProd,
    entity: []const u64,
    val_raw: []const u64,
    tx_seq: []const u64,
    val_len: []const u32,
    flags: []const u32,

    pub fn Elem(comptime col: Col) type {
        return std.meta.Elem(@FieldType(SoaColumns, @tagName(col)));
    }

    const Block = @Vector(16, u32);

    fn blockMask(c: *const SoaColumns, from: usize, attr: ?u32, ops: OpFilter) u16 {
        const kops: [*]const u32 = @ptrCast(c.kind_op_prod.ptr);
        const op = @as(Block, kops[from..][0..16].*) & @as(Block, @splat(KindOpProd.op_mask));
        const dead: u16 = @bitCast(op == @as(Block, @splat(KindOpProd.opBits(.tombstone))));
        var mask = switch (ops) {
            .live => ~dead,
            .asserted => ~(dead | @as(u16, @bitCast(op == @as(Block, @splat(KindOpProd.opBits(.retract)))))),
            .tombstones => dead,
        };
        if (attr) |a| mask &= @bitCast(@as(Block, c.attr_id[from..][0..16].*) == @as(Block, @splat(a)));
        return mask;
    }

    pub inline fn at(c: *const SoaColumns, i: usize) Datom {
        const kop = c.kind_op_prod[i];
        return .{
            .tx_ns = c.tx_ns[i],
            .tx_seq = c.tx_seq[i],
            .entity = c.entity[i],
            .val_raw = c.val_raw[i],
            .attr_id = c.attr_id[i],
            .val_len = c.val_len[i],
            .val_kind = kop.val_kind,
            .op = kop.op,
            .producer = kop.producer,
            .flags = c.flags[i],
        };
    }

    /// The columns of a mapped v2 segment, or null when a column is
    /// misaligned, leaves the file, or overlaps another.
    pub fn fromHeader(hdr: *const SegmentHeader, base: [*]const u8, len: usize) ?SoaColumns {
        if (hdr.datom_count > std.math.maxInt(u32)) return null;
        const n: usize = @intCast(hdr.datom_count);
        var out: SoaColumns = undefined;
        var ends: [col_count]u64 = undefined;
        inline for (comptime std.enums.values(Col)) |col| {
            const ci = @backingInt(col);
            const T = Elem(col);
            const off = hdr.col_offs[ci];
            if (off < PAGE_SIZE or off % PAGE_SIZE != 0 or off > len or n * @sizeOf(T) > len - off) return null;
            ends[ci] = off + n * @sizeOf(T);
            for (hdr.col_offs[0..ci], ends[0..ci]) |o, e| if (off < e and o < ends[ci]) return null;
            const p: [*]const T = @ptrCast(@alignCast(base + @as(usize, @intCast(off))));
            @field(out, @tagName(col)) = p[0..n];
        }
        return out;
    }
};

/// Writes `tlog` as columns into `buf`, which holds exactly as many bytes, and
/// returns them in Col order.
pub fn transpose(tlog: []const Datom, buf: []u8) [col_count][]const u8 {
    std.debug.assert(buf.len == tlog.len * @sizeOf(Datom));
    var out: [col_count][]const u8 = undefined;
    var at: usize = 0;
    inline for (comptime std.enums.values(Col)) |col| {
        const T = SoaColumns.Elem(col);
        const width = @sizeOf(T);
        const bytes = buf[at..][0 .. tlog.len * width];
        at += bytes.len;
        for (tlog, 0..) |d, i| {
            const v: T = if (col == .kind_op_prod)
                .{ .val_kind = d.val_kind, .op = d.op, .producer = d.producer }
            else
                @field(d, @tagName(col));
            bytes[i * width ..][0..width].* = @bitCast(v);
        }
        out[@backingInt(col)] = bytes;
    }
    return out;
}

pub const OpFilter = enum {
    /// All but tombstones.
    live,
    /// All but retractions and tombstones.
    asserted,
    tombstones,

    inline fn admits(f: OpFilter, op: OpKind) bool {
        return switch (f) {
            .live => op != .tombstone,
            .asserted => op != .tombstone and op != .retract,
            .tombstones => op == .tombstone,
        };
    }
};

/// A segment's T-log in either layout.
pub const Tlog = union(enum) {
    aos: []const Datom,
    soa: SoaColumns,

    /// The T-log of a mapped sealed segment, or null when the header does not
    /// describe one that fits in `len` bytes.
    pub fn ofSealed(hdr: *const SegmentHeader, base: [*]const u8, len: usize) ?Tlog {
        switch (hdr.version) {
            FORMAT_VERSION => {
                const n = hdr.datom_count;
                if (hdr.tlog_off < PAGE_SIZE or hdr.tlog_off % @alignOf(Datom) != 0 or hdr.tlog_off > len) return null;
                if (n > (len - hdr.tlog_off) / @sizeOf(Datom)) return null;
                const p: [*]const Datom = @ptrCast(@alignCast(base + @as(usize, @intCast(hdr.tlog_off))));
                return .{ .aos = p[0..@intCast(n)] };
            },
            FORMAT_VERSION_V2 => return .{ .soa = SoaColumns.fromHeader(hdr, base, len) orelse return null },
            else => return null,
        }
    }

    pub inline fn count(t: *const Tlog) usize {
        return switch (t.*) {
            .aos => |a| a.len,
            .soa => |*c| c.tx_ns.len,
        };
    }

    pub inline fn at(t: *const Tlog, i: usize) Datom {
        return switch (t.*) {
            .aos => |a| a[i],
            .soa => |*c| c.at(i),
        };
    }

    pub inline fn txNs(t: *const Tlog, i: usize) i64 {
        return switch (t.*) {
            .aos => |a| a[i].tx_ns,
            .soa => |*c| c.tx_ns[i],
        };
    }

    pub inline fn seqAt(t: *const Tlog, i: usize) u64 {
        return switch (t.*) {
            .aos => |a| a[i].tx_seq,
            .soa => |*c| c.tx_seq[i],
        };
    }

    pub inline fn entityAt(t: *const Tlog, i: usize) u64 {
        return switch (t.*) {
            .aos => |a| a[i].entity,
            .soa => |*c| c.entity[i],
        };
    }

    pub inline fn attrIdAt(t: *const Tlog, i: usize) u32 {
        return switch (t.*) {
            .aos => |a| a[i].attr_id,
            .soa => |*c| c.attr_id[i],
        };
    }

    pub inline fn valueAt(t: *const Tlog, i: usize) struct { ValKind, u64 } {
        return switch (t.*) {
            .aos => |a| .{ a[i].val_kind, a[i].val_raw },
            .soa => |*c| .{ c.kind_op_prod[i].val_kind, c.val_raw[i] },
        };
    }

    pub inline fn opAt(t: *const Tlog, i: usize) OpKind {
        return switch (t.*) {
            .aos => |a| a[i].op,
            .soa => |*c| c.kind_op_prod[i].op,
        };
    }

    /// The indices in [from, to) whose datom passes `ops` and, when given,
    /// carries `attr`.
    pub fn rows(t: *const Tlog, from: usize, to: usize, attr: ?u32, ops: OpFilter) Rows {
        std.debug.assert(to <= t.count());
        return .{ .tlog = t, .at = from, .end = to, .attr = attr, .ops = ops };
    }

    pub const Rows = struct {
        tlog: *const Tlog,
        /// First row not yet tested.
        at: usize,
        end: usize,
        attr: ?u32,
        ops: OpFilter,
        /// Matches of the 16-row block that ends at `at`, not yet returned.
        pending: u16 = 0,

        pub inline fn next(r: *Rows) ?usize {
            switch (r.tlog.*) {
                .aos => |a| while (r.at < r.end) {
                    const i = r.at;
                    r.at += 1;
                    if (r.attr) |want| if (a[i].attr_id != want) continue;
                    if (r.ops.admits(a[i].op)) return i;
                },
                .soa => |*c| while (true) {
                    if (r.pending != 0) {
                        const i = r.at - 16 + @ctz(r.pending);
                        r.pending &= r.pending - 1;
                        return i;
                    }
                    if (r.end -| r.at >= 16) {
                        r.pending = c.blockMask(r.at, r.attr, r.ops);
                        r.at += 16;
                        continue;
                    }
                    while (r.at < r.end) {
                        const i = r.at;
                        r.at += 1;
                        if (r.attr) |want| if (c.attr_id[i] != want) continue;
                        if (r.ops.admits(c.kind_op_prod[i].op)) return i;
                    }
                    return null;
                },
            }
            return null;
        }
    };

    /// First datom at or after `since_ns`; only a time-sorted T-log has one.
    pub fn lowerBound(t: *const Tlog, since_ns: i64) usize {
        var lo: usize = 0;
        var hi: usize = t.count();
        while (lo < hi) {
            const mid = lo + (hi - lo) / 2;
            if (t.txNs(mid) < since_ns) lo = mid + 1 else hi = mid;
        }
        return lo;
    }
};

/// The T-log is ordered by (tx_ns, tx_seq), so a time range is a binary
/// search. Producers stamp their own times and rings drain in turn, so
/// arrival order is not time order; segments without the flag (hot ones,
/// and ones sealed before it) must be scanned whole.
pub const SEG_FLAG_TLOG_TIME_SORTED: u32 = 1 << 0;
/// Legacy producer-time flag from T709 (when src_off lived at offset 184,
/// shifting bloom to 192 and zones to 2240) and briefly after T789.
/// Writers now emit SEG_FLAG_PRODUCER_NS_V2; readers decode both safely.
pub const SEG_FLAG_PRODUCER_NS: u32 = 1 << 1;
/// Every tx_ns in the segment was stamped by the store's clock, never by a
/// producer, so the store can resume its monotone stamps from max_tx_ns.
pub const SEG_FLAG_SERVER_TX_NS: u32 = 1 << 2;
/// The segment carries the producer-time column at post-zones src_off
/// (offset 8376), preserving the v1 bloom (184) and zones (2232) layout.
pub const SEG_FLAG_PRODUCER_NS_V2: u32 = 1 << 3;
/// The segment's telemetry is already rolled up (rollup.zig), so hourly
/// maintenance leaves the file alone. Readers need not know: a rolled-up
/// segment is an ordinary one with fewer datoms.
pub const SEG_FLAG_ROLLED_UP: u32 = 1 << 4;
/// Segment header tracks whether any `.tombstone` datom is present in this segment.
pub const SEG_FLAG_TOMBSTONE_TRACKED: u32 = 1 << 5;
/// At least one `.tombstone` datom exists in this segment (only authoritative when
/// SEG_FLAG_TOMBSTONE_TRACKED is also set).
pub const SEG_FLAG_HAS_TOMBSTONES: u32 = 1 << 6;

/// True for segments written during the T709 window (before T789 moved src_off
/// after zones): legacy SEG_FLAG_PRODUCER_NS is set without V2, and post-zones
/// src_off is not a valid page-aligned offset >= PAGE_SIZE.
pub fn isLegacyShiftedHeader(hdr: *const SegmentHeader) bool {
    if ((hdr.flags & SEG_FLAG_PRODUCER_NS_V2) != 0) return false;
    if ((hdr.flags & SEG_FLAG_PRODUCER_NS) == 0) return false;
    return hdr.src_off < PAGE_SIZE or (hdr.src_off % PAGE_SIZE) != 0;
}

/// Returns the producer-time column byte offset (>= PAGE_SIZE) when present
/// and valid, or 0 otherwise. Never returns an offset inside Page 0.
pub fn segmentSrcOff(hdr: *const SegmentHeader) u64 {
    if ((hdr.flags & SEG_FLAG_PRODUCER_NS_V2) != 0) {
        return if (hdr.src_off >= PAGE_SIZE) hdr.src_off else 0;
    }
    if ((hdr.flags & SEG_FLAG_PRODUCER_NS) != 0) {
        if (hdr.src_off >= PAGE_SIZE and (hdr.src_off % PAGE_SIZE) == 0) {
            return hdr.src_off;
        }
        const raw: [*]const u8 = @ptrCast(hdr);
        const legacy_off = std.mem.readInt(u64, raw[184..192], .little);
        if (legacy_off >= PAGE_SIZE and (legacy_off % PAGE_SIZE) == 0) {
            return legacy_off;
        }
        return 0;
    }
    return 0;
}

/// Returns the Bloom filter slice for `hdr`, accounting for legacy T709
/// headers where bloom sat at offset 192 instead of 184.
pub fn segmentBloom(hdr: *const SegmentHeader) *const [BLOOM_BYTES]u8 {
    if (isLegacyShiftedHeader(hdr)) {
        const raw: [*]const u8 = @ptrCast(hdr);
        return @ptrCast(raw + 192);
    }
    return &hdr.bloom;
}

pub fn segmentBloomMut(hdr: *SegmentHeader) *[BLOOM_BYTES]u8 {
    if (isLegacyShiftedHeader(hdr)) {
        const raw: [*]u8 = @ptrCast(hdr);
        return @ptrCast(raw + 192);
    }
    return &hdr.bloom;
}

/// Returns the active zone map entries for `hdr`, accounting for legacy T709
/// headers where zones sat at offset 2240 instead of 2232.
pub fn segmentZones(hdr: *const SegmentHeader) []const ZoneEntry {
    const count = @min(@as(usize, hdr.zone_count), MAX_ZONES);
    if (isLegacyShiftedHeader(hdr)) {
        const raw: [*]const u8 = @ptrCast(hdr);
        const ptr: [*]const ZoneEntry = @ptrCast(@alignCast(raw + 192 + BLOOM_BYTES));
        return ptr[0..count];
    }
    return hdr.zones[0..count];
}

pub const MAX_MANIFEST_SEGS: usize = 384;

pub const ManifestSegEntry = extern struct {
    seg_id: u64,
    min_tx_ns: i64,
    max_tx_ns: i64,
    min_tx_seq: u64,
    max_tx_seq: u64,
};
comptime {
    std.debug.assert(@sizeOf(ManifestSegEntry) == 40);
}

/// 16 KB slot in manifest.bin (Slot A at 0, Slot B at 16 KB).
pub const ManifestSlot = extern struct {
    magic: [8]u8,
    version: u32,
    seg_count: u32,
    gen: u64,
    next_seg_id: u64,
    next_tx_seq: u64,
    hot_seg_id: u64,
    hot_min_tx_seq: u64,
    /// Highest server-clock tx_ns sealed into this manifest (0 in manifests
    /// written before this field existed).
    last_server_tx_ns: i64,
    segments: [MAX_MANIFEST_SEGS]ManifestSegEntry,
    _pad: [PAGE_SIZE - 64 - MAX_MANIFEST_SEGS * @sizeOf(ManifestSegEntry) - 4]u8,
    crc32: u32,
};
comptime {
    std.debug.assert(@sizeOf(ManifestSlot) == PAGE_SIZE);
    std.debug.assert(@offsetOf(ManifestSlot, "magic") == 0);
    std.debug.assert(@offsetOf(ManifestSlot, "version") == 8);
    std.debug.assert(@offsetOf(ManifestSlot, "seg_count") == 12);
    std.debug.assert(@offsetOf(ManifestSlot, "gen") == 16);
    std.debug.assert(@offsetOf(ManifestSlot, "next_seg_id") == 24);
    std.debug.assert(@offsetOf(ManifestSlot, "next_tx_seq") == 32);
    std.debug.assert(@offsetOf(ManifestSlot, "hot_seg_id") == 40);
    std.debug.assert(@offsetOf(ManifestSlot, "hot_min_tx_seq") == 48);
    std.debug.assert(@offsetOf(ManifestSlot, "last_server_tx_ns") == 56);
    std.debug.assert(@offsetOf(ManifestSlot, "segments") == 64);
    std.debug.assert(@offsetOf(ManifestSlot, "_pad") == 64 + MAX_MANIFEST_SEGS * @sizeOf(ManifestSegEntry));
    std.debug.assert(@offsetOf(ManifestSlot, "crc32") == PAGE_SIZE - 4);
}

pub const Watermark = struct {
    datom_count: u64,
    arena_used: u64,
    dict_count: u32,
    max_tx_seq: u64,
    max_tx_ns: i64,
};

/// Lock-free consistent watermark snapshot from a SegmentHeader.
pub fn readWatermark(hdr: *const SegmentHeader) Watermark {
    while (true) {
        const s1 = @atomicLoad(u64, &hdr.commit_seq, .acquire);
        if ((s1 & 1) != 0) {
            std.atomic.spinLoopHint();
            continue;
        }
        const wm = Watermark{
            .datom_count = @atomicLoad(u64, &hdr.datom_count, .monotonic),
            .arena_used = @atomicLoad(u64, &hdr.arena_used, .monotonic),
            .dict_count = @atomicLoad(u32, &hdr.dict_count, .monotonic),
            .max_tx_seq = @atomicLoad(u64, &hdr.max_tx_seq, .monotonic),
            .max_tx_ns = @atomicLoad(i64, &hdr.max_tx_ns, .monotonic),
        };
        const s2 = @atomicLoad(u64, &hdr.commit_seq, .acquire);
        if (s1 == s2) return wm;
    }
}

pub const Crc32c = std.hash.crc.@"CRC-32/ISCSI";

pub fn crc32c(bytes: []const u8) u32 {
    return Crc32c.hash(bytes);
}

pub fn crc32cUpdate(state: *Crc32c, bytes: []const u8) void {
    state.update(bytes);
}

pub fn manifestSlotCrc(slot: *const ManifestSlot) u32 {
    const raw: [*]const u8 = @ptrCast(slot);
    return crc32c(raw[0 .. PAGE_SIZE - 4]);
}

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

pub fn bloomAdd(bloom: *[BLOOM_BYTES]u8, entity: u64) void {
    const mask: usize = BLOOM_BYTES * 8 - 1;
    const h1 = std.hash.Wyhash.hash(0x1111_2222_3333_4444, std.mem.asBytes(&entity));
    const h2 = std.hash.Wyhash.hash(0x9999_AAAA_BBBB_CCCC, std.mem.asBytes(&entity));
    inline for (0..3) |i| {
        const bit: usize = @intCast((h1 +% @as(u64, i) *% h2) & mask);
        bloom[bit >> 3] |= @as(u8, 1) << @intCast(bit & 7);
    }
}

pub fn bloomMayContain(bloom: *const [BLOOM_BYTES]u8, entity: u64) bool {
    const mask: usize = BLOOM_BYTES * 8 - 1;
    const h1 = std.hash.Wyhash.hash(0x1111_2222_3333_4444, std.mem.asBytes(&entity));
    const h2 = std.hash.Wyhash.hash(0x9999_AAAA_BBBB_CCCC, std.mem.asBytes(&entity));
    inline for (0..3) |i| {
        const bit: usize = @intCast((h1 +% @as(u64, i) *% h2) & mask);
        if ((bloom[bit >> 3] & (@as(u8, 1) << @intCast(bit & 7))) == 0) return false;
    }
    return true;
}

pub inline fn valKeySigned(v: i64) u64 {
    return @as(u64, @bitCast(v)) ^ (@as(u64, 1) << 63);
}

pub inline fn valKeyFloat(v: f64) u64 {
    const bits: u64 = @bitCast(v);
    const mask: u64 = if ((bits >> 63) != 0) ~@as(u64, 0) else (@as(u64, 1) << 63);
    return bits ^ mask;
}

/// First 8 bytes big-endian (zero-padded) for lexicographic prefix range pruning.
pub inline fn valKeyBytes(s: []const u8) u64 {
    var buf: [8]u8 = @splat(0);
    const n = @min(s.len, 8);
    @memcpy(buf[0..n], s[0..n]);
    return std.mem.readInt(u64, &buf, .big);
}

pub const SNABB_TAG_LONG: u8 = 0;
pub const SNABB_TAG_DOUBLE: u8 = 1;
pub const SNABB_TAG_STRING: u8 = 5;
pub const SNABB_FLAG_HASHED: u8 = 1;

pub const SNABB_NIL: u64 = 0b00011;
pub const SNABB_FALSE: u64 = 0b01011;
pub const SNABB_TRUE: u64 = 0b10011;
pub const SNABB_FIX_MIN: i64 = -(1 << 60);
pub const SNABB_FIX_MAX: i64 = (1 << 60) - 1;

pub inline fn snabbFitsFix(i: i64) bool {
    return i >= SNABB_FIX_MIN and i <= SNABB_FIX_MAX;
}

pub inline fn snabbMakeFix(i: i64) u64 {
    std.debug.assert(snabbFitsFix(i));
    return (@as(u64, @bitCast(i)) << 3) | 1;
}

pub inline fn snabbIsFix(bits: u64) bool {
    return (bits & 7) == 1;
}

pub inline fn snabbGetFix(bits: u64) i64 {
    std.debug.assert(snabbIsFix(bits));
    return @as(i64, @bitCast(bits)) >> 3;
}

pub inline fn snabbMakeBool(b: bool) u64 {
    return if (b) SNABB_TRUE else SNABB_FALSE;
}

pub const SnabbObj = extern struct {
    tag: u8,
    flags: u8 = SNABB_FLAG_HASHED,
    aux: u16 = 0,
    hash: u32 = 0,
};
comptime {
    std.debug.assert(@sizeOf(SnabbObj) == 8);
}

pub const SnabbLong = extern struct {
    h: SnabbObj,
    v: i64,
};
comptime {
    std.debug.assert(@sizeOf(SnabbLong) == 16);
}

pub const SnabbDouble = extern struct {
    h: SnabbObj,
    v: f64,
};
comptime {
    std.debug.assert(@sizeOf(SnabbDouble) == 16);
}

pub const SnabbStr = extern struct {
    h: SnabbObj,
    len: u32,
    units: u32,

    pub inline fn bytes(self: *const SnabbStr) []const u8 {
        const base: [*]const u8 = @ptrCast(self);
        return (base + @sizeOf(SnabbStr))[0..self.len];
    }
};
comptime {
    std.debug.assert(@sizeOf(SnabbStr) == 16);
}

const murmur_c1: u32 = 0xcc9e2d51;
const murmur_c2: u32 = 0x1b873593;

inline fn mixK1(k: u32) u32 {
    var k1 = k *% murmur_c1;
    k1 = std.math.rotl(u32, k1, 15);
    return k1 *% murmur_c2;
}

inline fn mixH1(h: u32, k1: u32) u32 {
    var h1 = h ^ k1;
    h1 = std.math.rotl(u32, h1, 13);
    return h1 *% 5 +% 0xe6546b64;
}

inline fn fmix(h: u32, length: u32) u32 {
    var h1 = h ^ length;
    h1 ^= h1 >> 16;
    h1 *%= 0x85ebca6b;
    h1 ^= h1 >> 13;
    h1 *%= 0xc2b2ae35;
    h1 ^= h1 >> 16;
    return h1;
}

pub fn snabbHashInt(input: u32) u32 {
    if (input == 0) return 0;
    return fmix(mixH1(0, mixK1(input)), 4);
}

pub fn snabbHashLong(input: i64) u32 {
    if (input == 0) return 0;
    const u: u64 = @bitCast(input);
    const low: u32 = @truncate(u);
    const high: u32 = @truncate(u >> 32);
    var h1 = mixH1(0, mixK1(low));
    h1 = mixH1(h1, mixK1(high));
    return fmix(h1, 8);
}

pub fn snabbHashDouble(d: f64) u32 {
    if (d == 0) return 0;
    const bits: u64 = if (std.math.isNan(d)) 0x7ff8000000000000 else @bitCast(d);
    return @truncate(bits ^ (bits >> 32));
}

/// Computes both Java String.hashCode and UTF-16 code unit count in one pass.
pub fn utf8JavaHashAndUnits(utf8: []const u8) struct { hash: u32, units: u32 } {
    var h: u32 = 0;
    var units: u32 = 0;
    var i: usize = 0;
    while (i < utf8.len) {
        const b = utf8[i];
        if (b < 0x80) {
            h = h *% 31 +% @as(u32, b);
            units += 1;
            i += 1;
        } else {
            const len = std.unicode.utf8ByteSequenceLength(b) catch {
                h = h *% 31 +% @as(u32, b);
                units += 1;
                i += 1;
                continue;
            };
            if (i + len > utf8.len) {
                h = h *% 31 +% @as(u32, b);
                units += 1;
                i += 1;
                continue;
            }
            const cp = std.unicode.utf8Decode(utf8[i..][0..len]) catch {
                h = h *% 31 +% @as(u32, b);
                units += 1;
                i += 1;
                continue;
            };
            if (cp >= 0x10000) {
                const c = cp - 0x10000;
                h = h *% 31 +% @as(u32, 0xD800 + (c >> 10));
                h = h *% 31 +% @as(u32, 0xDC00 + (c & 0x3FF));
                units += 2;
            } else {
                h = h *% 31 +% @as(u32, cp);
                units += 1;
            }
            i += len;
        }
    }
    return .{ .hash = snabbHashInt(h), .units = units };
}

pub fn snabbHashStr(utf8: []const u8) u32 {
    return utf8JavaHashAndUnits(utf8).hash;
}

/// Computes an order-preserving val_key for a Datom given its arena slice.
pub fn datomValKey(d: Datom, arena: []const u8) u64 {
    return switch (d.val_kind) {
        .snabb_imm => blk: {
            if (snabbIsFix(d.val_raw)) break :blk valKeySigned(snabbGetFix(d.val_raw));
            break :blk d.val_raw;
        },
        .f64_inline => valKeyFloat(@bitCast(d.val_raw)),
        .kw_id, .entity_ref => d.val_raw,
        .snabb_leaf => blk: {
            const off: usize = @intCast(d.val_raw);
            if (off + @sizeOf(SnabbObj) > arena.len) break :blk 0;
            const obj: *const SnabbObj = @ptrCast(@alignCast(arena.ptr + off));
            break :blk switch (obj.tag) {
                SNABB_TAG_LONG => if (off + @sizeOf(SnabbLong) <= arena.len)
                    valKeySigned(@as(*const SnabbLong, @ptrCast(@alignCast(arena.ptr + off))).v)
                else
                    0,
                SNABB_TAG_DOUBLE => if (off + @sizeOf(SnabbDouble) <= arena.len)
                    valKeyFloat(@as(*const SnabbDouble, @ptrCast(@alignCast(arena.ptr + off))).v)
                else
                    0,
                SNABB_TAG_STRING => if (off + @sizeOf(SnabbStr) <= arena.len) blk2: {
                    const s: *const SnabbStr = @ptrCast(@alignCast(arena.ptr + off));
                    if (off + @sizeOf(SnabbStr) + s.len <= arena.len) {
                        break :blk2 valKeyBytes(s.bytes());
                    }
                    break :blk2 0;
                } else 0,
                else => 0,
            };
        },
        .flat_blob => d.val_raw,
    };
}
