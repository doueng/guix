const std = @import("std");
const sys = @import("sys");
const value = @import("value.zig");
const heap = @import("heap.zig");
const gc = @import("gc.zig");
const coll = @import("coll.zig");
const raw = @import("raw.zig");
const err = @import("err.zig");
const num = @import("num.zig");
const str = @import("str.zig");
const ns = @import("ns.zig");
const Entry = @import("builtins.zig").Entry;
const Value = value.Value;
const E = err.Error;
const posix = std.posix;
const linux = std.os.linux;
const gpa = raw.page;

const magic_v1 = "FBBFLAT1".*;
const magic = "FBBFLAT2".*;
const header_bytes: usize = 64;
const max_clone_depth: u32 = 256;

fn fnvMix(h: u64, x: u64) u64 {
    return (h ^ x) *% 0x100000001b3;
}

fn fnvMixBytes(h_in: u64, bytes: []const u8) u64 {
    var h = h_in;
    for (bytes) |b| h = fnvMix(h, b);
    return h;
}

fn mixStructLayout(h_in: u64, comptime T: type, comptime tag_opt: ?value.Tag) u64 {
    var h = h_in;
    if (tag_opt) |t| h = fnvMix(h, @intFromEnum(t));
    h = fnvMix(h, @sizeOf(T));
    h = fnvMix(h, @alignOf(T));
    const st = @typeInfo(T).@"struct";
    inline for (st.field_names, st.field_types) |fname, ftype| {
        h = fnvMixBytes(h, fname);
        h = fnvMix(h, @offsetOf(T, fname));
        h = fnvMix(h, @sizeOf(ftype));
    }
    return h;
}

fn computeAbiHash() u64 {
    @setEvalBranchQuota(20000);
    var h: u64 = 0xcbf29ce484222325;
    h = fnvMix(h, Value.nil.bits());
    h = fnvMix(h, Value.false.bits());
    h = fnvMix(h, Value.true.bits());
    h = fnvMix(h, Value.unbound.bits());
    h = fnvMix(h, @intFromEnum(value.Tag.symbol));
    h = fnvMix(h, @intFromEnum(value.Tag.keyword));
    h = mixStructLayout(h, value.Obj, null);
    const flat_types = .{
        value.Long,
        value.Double,
        value.Ratio,
        value.BigInt,
        value.Str,
        value.List,
        value.Vector,
        value.VNode,
        value.MapEntry,
        value.Shape,
        value.ShapeMap,
        value.ArrayMap,
        value.HashMap,
        value.HNode,
        value.CNode,
        value.ANode,
        value.HashSet,
    };
    inline for (flat_types) |T| {
        h = mixStructLayout(h, T, T.tag);
    }
    return if (h == 0) 1 else h;
}

pub const current_abi_hash: u64 = computeAbiHash();

const HeaderV1 = extern struct {
    magic: [8]u8,
    data_len: u64,
    relocs_n: u64,
    syms_len: u64,
    syms_n: u64,
};

const Header = extern struct {
    magic: [8]u8,
    data_len: u64,
    relocs_n: u64,
    syms_len: u64,
    syms_n: u64,
    abi_hash: u64 = current_abi_hash,
};

comptime {
    std.debug.assert(@sizeOf(HeaderV1) <= header_bytes);
    std.debug.assert(@sizeOf(Header) <= header_bytes);
    std.debug.assert(current_abi_hash != 0);
}

const LegacyV1Vector = extern struct {
    h: value.Obj,
    count: u32,
    shift: u32,
    root: *value.VNode,
    tail: *value.VNode,
    meta: Value,
};

comptime {
    std.debug.assert(@sizeOf(LegacyV1Vector) == 40);
    std.debug.assert(@offsetOf(LegacyV1Vector, "root") == 16);
    std.debug.assert(@offsetOf(LegacyV1Vector, "tail") == 24);
    std.debug.assert(@offsetOf(LegacyV1Vector, "meta") == 32);
}

const V1Tag = struct {
    const long: u8 = 0;
    const double: u8 = 1;
    const ratio: u8 = 2;
    const bigint: u8 = 3;
    const string: u8 = 5;
    const list: u8 = 8;
    const vector: u8 = 13;
    const vnode: u8 = 14;
    const map_entry: u8 = 15;
    const array_map: u8 = 16;
    const hash_map: u8 = 17;
    const hnode: u8 = 18;
    const cnode: u8 = 19;
    const hash_set: u8 = 20;
    const anode: u8 = 45;
    const shape: u8 = 46;
    const shape_map: u8 = 47;
};

const kind_obj: u64 = 0;
const kind_kw: u64 = 1;
const kind_sym: u64 = 2;
const leaf_tag: u64 = 1 << 63;

const MappedRegion = struct {
    ptr: [*]align(std.heap.page_size_min) u8,
    len: usize,
    data_lo: usize,
    data_hi: usize,
};

var mapped_regions: raw.List(MappedRegion) = .empty;
var mapped_total_bytes: usize = 0;

fn trackMapping(mem: []align(std.heap.page_size_min) u8, data_lo: usize, data_hi: usize) void {
    mapped_regions.append(gpa, .{
        .ptr = mem.ptr,
        .len = mem.len,
        .data_lo = data_lo,
        .data_hi = data_hi,
    }) catch {};
    mapped_total_bytes += mem.len;
}

const Writer = struct {
    data: raw.List(u8) = .empty,
    leaves: raw.List(u8) = .empty,
    relocs: raw.List(u64) = .empty,
    syms: raw.List(u8) = .empty,
    syms_n: u32 = 0,
    sym_index: raw.AutoHashMap(usize, u32) = .{},
    copied: raw.AutoHashMap(usize, u64) = .{},
    work_slots: raw.List(usize) = .empty,
    work_vals: coll.ValueList = .{},

    fn deinit(w: *Writer) void {
        w.data.deinit(gpa);
        w.leaves.deinit(gpa);
        w.relocs.deinit(gpa);
        w.syms.deinit(gpa);
        w.sym_index.deinit(gpa);
        w.copied.deinit(gpa);
        w.work_slots.deinit(gpa);
    }

    fn put(w: *Writer, at: usize, word: u64, kind: u64) E!void {
        std.debug.assert(at % 8 == 0 and at + 8 <= w.data.items().len);
        std.mem.writeInt(u64, w.data.items()[at..][0..8], word, .little);
        w.relocs.append(gpa, (@as(u64, at / 8) << 2) | kind) catch return oom();
    }

    fn symIndex(w: *Writer, s: *value.Symbol) E!u32 {
        const key = @intFromPtr(s.base);
        if (w.sym_index.get(key)) |i| return i;
        const nsb: ?[]const u8 = if (s.ns == .nil) null else s.ns.as(value.Str).bytes();
        const name = s.name.as(value.Str).bytes();
        var lens: [8]u8 = undefined;
        std.mem.writeInt(u32, lens[0..4], if (nsb) |b| @intCast(b.len) else std.math.maxInt(u32), .little);
        std.mem.writeInt(u32, lens[4..8], @intCast(name.len), .little);
        w.syms.appendSlice(gpa, &lens) catch return oom();
        if (nsb) |b| w.syms.appendSlice(gpa, b) catch return oom();
        w.syms.appendSlice(gpa, name) catch return oom();
        const i = w.syms_n;
        w.syms_n += 1;
        w.sym_index.put(gpa, key, i) catch return oom();
        return i;
    }

    fn slot(w: *Writer, at: usize, v: Value) E!void {
        if (!v.isObj()) {
            std.mem.writeInt(u64, w.data.items()[at..][0..8], v.bits(), .little);
            return;
        }
        switch (v.obj().tag) {
            .keyword => return w.put(at, try w.symIndex(v.as(value.Keyword).sym), kind_kw),
            .symbol => {
                const s = v.as(value.Symbol);
                if (s.meta != .nil or s.base != s) return err.throwf(.IllegalArgumentException, "snabb.flat/write: a symbol with metadata is not plain data", .{});
                return w.put(at, try w.symIndex(s), kind_sym);
            },
            else => {},
        }
        const off = w.copied.get(v.bits()) orelse try w.copy(v);
        try w.put(at, off, kind_obj);
    }

    fn copy(w: *Writer, v: Value) E!u64 {
        const o = v.obj();
        const base: [*]const u8 = @ptrCast(o);
        var size: usize = 0;
        var is_leaf = false;
        var fields: [4]usize = undefined;
        var nf: usize = 0;
        var trail_at: usize = 0;
        var trail_n: usize = 0;
        switch (o.tag) {
            .long => {
                size = @sizeOf(value.Long);
                is_leaf = true;
            },
            .double => {
                size = @sizeOf(value.Double);
                is_leaf = true;
            },
            .ratio => {
                size = @sizeOf(value.Ratio);
                is_leaf = true;
            },
            .bigint => {
                size = @sizeOf(value.BigInt);
                is_leaf = true;
            },
            .string => {
                size = @sizeOf(value.Str) + v.as(value.Str).len;
                is_leaf = true;
            },
            .list => {
                size = @sizeOf(value.List);
                fields[0..3].* = .{ @offsetOf(value.List, "first"), @offsetOf(value.List, "rest"), @offsetOf(value.List, "meta") };
                nf = 3;
            },
            .vector => {
                const vec = v.as(value.Vector);
                size = @sizeOf(value.Vector);
                fields[0..3].* = .{ @offsetOf(value.Vector, "root"), @offsetOf(value.Vector, "tail"), @offsetOf(value.Vector, "meta") };
                nf = 3;
                if (vec.base != null) {
                    fields[3] = @offsetOf(value.Vector, "base");
                    nf = 4;
                }
            },
            .vnode => {
                size = @sizeOf(value.VNode) + 8 * v.as(value.VNode).len;
                trail_at = @sizeOf(value.VNode);
                trail_n = v.as(value.VNode).len;
            },
            .map_entry => {
                size = @sizeOf(value.MapEntry);
                fields[0..2].* = .{ @offsetOf(value.MapEntry, "key"), @offsetOf(value.MapEntry, "val") };
                nf = 2;
            },
            .shape => {
                size = @sizeOf(value.Shape) + 8 * v.as(value.Shape).len;
                trail_at = @sizeOf(value.Shape);
                trail_n = v.as(value.Shape).len;
            },
            .shape_map => {
                const sm = v.as(value.ShapeMap);
                size = @sizeOf(value.ShapeMap) + 8 * sm.shape.len;
                fields[0..2].* = .{ @offsetOf(value.ShapeMap, "shape"), @offsetOf(value.ShapeMap, "meta") };
                nf = 2;
                trail_at = @sizeOf(value.ShapeMap);
                trail_n = sm.shape.len;
            },
            .array_map => {
                size = @sizeOf(value.ArrayMap) + 8 * v.as(value.ArrayMap).len;
                fields[0] = @offsetOf(value.ArrayMap, "meta");
                nf = 1;
                trail_at = @sizeOf(value.ArrayMap);
                trail_n = v.as(value.ArrayMap).len;
            },
            .hash_map => {
                size = @sizeOf(value.HashMap);
                fields[0..3].* = .{ @offsetOf(value.HashMap, "root"), @offsetOf(value.HashMap, "nil_val"), @offsetOf(value.HashMap, "meta") };
                nf = 3;
            },
            .hnode => {
                size = @sizeOf(value.HNode) + 8 * v.as(value.HNode).len;
                trail_at = @sizeOf(value.HNode);
                trail_n = v.as(value.HNode).len;
            },
            .cnode => {
                size = @sizeOf(value.CNode) + 8 * v.as(value.CNode).len;
                trail_at = @sizeOf(value.CNode);
                trail_n = v.as(value.CNode).len;
            },
            .anode => {
                size = @sizeOf(value.ANode);
                trail_at = @offsetOf(value.ANode, "nodes");
                trail_n = 32;
            },
            .hash_set => {
                size = @sizeOf(value.HashSet);
                fields[0..2].* = .{ @offsetOf(value.HashSet, "map"), @offsetOf(value.HashSet, "meta") };
                nf = 2;
            },
            else => return err.throwf(.IllegalArgumentException, "snabb.flat/write: a {s} is not plain data", .{@tagName(o.tag)}),
        }
        if (is_leaf) {
            const at = std.mem.alignForward(usize, w.leaves.items().len, 8);
            const padded = std.mem.alignForward(usize, size, 8);
            w.leaves.appendNTimes(gpa, 0, at + padded - w.leaves.items().len) catch return oom();
            @memcpy(w.leaves.items()[at..][0..size], base[0..size]);
            const tagged = leaf_tag | @as(u64, at);
            w.copied.put(gpa, v.bits(), tagged) catch return oom();
            return tagged;
        }
        const at = std.mem.alignForward(usize, w.data.items().len, 8);
        const padded = std.mem.alignForward(usize, size, 8);
        w.data.appendNTimes(gpa, 0, at + padded - w.data.items().len) catch return oom();
        @memcpy(w.data.items()[at..][0..size], base[0..size]);
        w.copied.put(gpa, v.bits(), at) catch return oom();
        for (fields[0..nf]) |f| try w.queue(at + f, base + f);
        for (0..trail_n) |i| try w.queue(at + trail_at + 8 * i, base + trail_at + 8 * i);
        return at;
    }

    fn queue(w: *Writer, at: usize, src: [*]const u8) E!void {
        const v = Value.from(std.mem.readInt(u64, src[0..8], .little));
        w.work_slots.append(gpa, at) catch return oom();
        try w.work_vals.append(v);
    }

    fn encode(w: *Writer, v: Value) E!void {
        w.data.appendNTimes(gpa, 0, 8) catch return oom();
        try w.slot(0, v);
        while (w.work_slots.pop()) |slot_at| {
            const job_v = w.work_vals.pop().?;
            try w.slot(slot_at, job_v);
        }
        if (w.leaves.items().len > 0) {
            const page = std.heap.pageSize();
            const leaf_base = if (w.leaves.items().len >= page) blk: {
                const aligned_total = std.mem.alignForward(usize, header_bytes + w.data.items().len, page);
                break :blk aligned_total - header_bytes;
            } else w.data.items().len;
            if (leaf_base > w.data.items().len) {
                w.data.appendNTimes(gpa, 0, leaf_base - w.data.items().len) catch return oom();
            }
            const words: [*]u64 = @ptrCast(@alignCast(w.data.items().ptr));
            for (w.relocs.items()) |r| {
                if ((r & 3) == kind_obj) {
                    const wi: usize = @intCast(r >> 2);
                    const x = words[wi];
                    if ((x & leaf_tag) != 0) {
                        words[wi] = leaf_base + (x & ~leaf_tag);
                    }
                }
            }
            w.data.appendSlice(gpa, w.leaves.items()) catch return oom();
        }
    }
};

fn oom() E {
    return err.throwf(.OutOfMemoryError, "snabb.flat: out of memory", .{});
}

fn cpath(v: Value, buf: *[posix.PATH_MAX + 1]u8) E![:0]const u8 {
    if (!v.is(.string)) return err.throwf(.IllegalArgumentException, "snabb.flat: path must be a string", .{});
    const s = str.bytesOf(v);
    if (s.len > posix.PATH_MAX) return err.throwf(.IOException, "path too long", .{});
    @memcpy(buf[0..s.len], s);
    buf[s.len] = 0;
    return buf[0..s.len :0];
}

fn writeAll(fd: posix.fd_t, part: []const u8, label: []const u8) E!void {
    var done: usize = 0;
    while (done < part.len) {
        done += sys.write(fd, part[done..]) catch |e| return err.throwf(.IOException, "{s}: {s}", .{ label, @errorName(e) });
    }
}

fn writeEncoded(fd: posix.fd_t, w: *const Writer, framed: bool, label: []const u8) E!usize {
    const h = Header{ .magic = magic, .data_len = w.data.items().len, .relocs_n = w.relocs.items().len, .syms_len = w.syms.items().len, .syms_n = w.syms_n };
    var head: [header_bytes]u8 = @splat(0);
    @memcpy(head[0..@sizeOf(Header)], std.mem.asBytes(&h));
    const reloc_bytes = std.mem.sliceAsBytes(w.relocs.items());
    const body_len: u64 = head.len + w.data.items().len + reloc_bytes.len + w.syms.items().len;
    if (framed) {
        var len_buf: [8]u8 = undefined;
        std.mem.writeInt(u64, &len_buf, body_len, .little);
        try writeAll(fd, &len_buf, label);
    }
    const parts = [_][]const u8{ &head, w.data.items(), reloc_bytes, w.syms.items() };
    for (parts) |part| try writeAll(fd, part, label);
    return @intCast(body_len + (if (framed) @as(u64, 8) else 0));
}

const Sections = struct {
    data_len: usize,
    relocs_at: usize,
    relocs_n: usize,
    syms_at: usize,
    syms_len: usize,
    syms_n: usize,
};

fn validateSections(total_len: usize, data_len_u64: u64, relocs_n_u64: u64, syms_len_u64: u64, syms_n_u64: u64, label: []const u8) E!Sections {
    if (total_len < header_bytes + 8) return bad(label);
    const max_body = total_len - header_bytes;
    if (data_len_u64 < 8 or (data_len_u64 & 7) != 0 or data_len_u64 > max_body) return bad(label);
    const data_len: usize = @intCast(data_len_u64);
    const relocs_at = header_bytes + data_len;
    const rem_after_data = total_len - relocs_at;
    if (relocs_n_u64 > rem_after_data / 8) return bad(label);
    const relocs_n: usize = @intCast(relocs_n_u64);
    const syms_at = relocs_at + relocs_n * 8;
    const rem_after_relocs = total_len - syms_at;
    if (syms_len_u64 != rem_after_relocs) return bad(label);
    const syms_len: usize = @intCast(syms_len_u64);
    if (syms_n_u64 > syms_len / 8) return bad(label);
    return .{
        .data_len = data_len,
        .relocs_at = relocs_at,
        .relocs_n = relocs_n,
        .syms_at = syms_at,
        .syms_len = syms_len,
        .syms_n = @intCast(syms_n_u64),
    };
}

fn minSizeForFlatV2Tag(tag_b: u8) ?usize {
    return switch (tag_b) {
        @intFromEnum(value.Tag.long) => @sizeOf(value.Long),
        @intFromEnum(value.Tag.double) => @sizeOf(value.Double),
        @intFromEnum(value.Tag.ratio) => @sizeOf(value.Ratio),
        @intFromEnum(value.Tag.bigint) => @sizeOf(value.BigInt),
        @intFromEnum(value.Tag.string) => @sizeOf(value.Str),
        @intFromEnum(value.Tag.list) => @sizeOf(value.List),
        @intFromEnum(value.Tag.vector) => @sizeOf(value.Vector),
        @intFromEnum(value.Tag.vnode) => @sizeOf(value.VNode),
        @intFromEnum(value.Tag.map_entry) => @sizeOf(value.MapEntry),
        @intFromEnum(value.Tag.array_map) => @sizeOf(value.ArrayMap),
        @intFromEnum(value.Tag.hash_map) => @sizeOf(value.HashMap),
        @intFromEnum(value.Tag.hnode) => @sizeOf(value.HNode),
        @intFromEnum(value.Tag.cnode) => @sizeOf(value.CNode),
        @intFromEnum(value.Tag.hash_set) => @sizeOf(value.HashSet),
        @intFromEnum(value.Tag.anode) => @sizeOf(value.ANode),
        @intFromEnum(value.Tag.shape) => @sizeOf(value.Shape),
        @intFromEnum(value.Tag.shape_map) => @sizeOf(value.ShapeMap),
        else => null,
    };
}

fn relocateAndReturn(mem: []align(std.heap.page_size_min) u8, len: usize, label: []const u8) E!Value {
    if (len < header_bytes + 8) return bad(label);
    const h = std.mem.bytesToValue(Header, mem[0..@sizeOf(Header)]);
    if (std.mem.eql(u8, &h.magic, &magic_v1)) {
        return err.throwf(.IOException, "{s}: legacy FBBFLAT1 format not supported for zero-copy read", .{label});
    }
    if (!std.mem.eql(u8, &h.magic, &magic)) return bad(label);
    if (h.abi_hash != current_abi_hash) {
        return err.throwf(.IOException, "{s}: snabb.flat ABI mismatch (got 0x{x}, expected 0x{x})", .{ label, h.abi_hash, current_abi_hash });
    }
    const sec = try validateSections(len, h.data_len, h.relocs_n, h.syms_len, h.syms_n, label);
    const data = mem[header_bytes..][0..sec.data_len];
    const words: [*]u64 = @ptrCast(@alignCast(data.ptr));
    const names = try heap.slice(*value.Symbol, sec.syms_n);
    var s = mem[sec.syms_at..][0..sec.syms_len];
    for (names) |*n| {
        if (s.len < 8) return bad(label);
        const nl = std.mem.readInt(u32, s[0..4], .little);
        const ml = std.mem.readInt(u32, s[4..8], .little);
        s = s[8..];
        const nsl: usize = if (nl == std.math.maxInt(u32)) 0 else nl;
        const ml_us: usize = ml;
        if (nsl > s.len or ml_us > s.len - nsl) return bad(label);
        n.* = try ns.intern(if (nl == std.math.maxInt(u32)) null else s[0..nsl], s[nsl..][0..ml_us]);
        gc.writeBarrier(@intFromPtr(names.ptr));
        s = s[nsl + ml_us ..];
    }
    const relocs: [*]align(1) const u64 = @ptrCast(mem[sec.relocs_at..].ptr);
    const base = @intFromPtr(data.ptr);
    var root_relocated = false;
    for (relocs[0..sec.relocs_n]) |r| {
        const wi: usize = @intCast(r >> 2);
        if (wi >= sec.data_len / 8) return bad(label);
        if (wi == 0) root_relocated = true;
        const x = words[wi];
        words[wi] = switch (r & 3) {
            kind_obj => blk: {
                if ((x & 7) != 0 or x >= sec.data_len) return bad(label);
                const off: usize = @intCast(x);
                const min_sz = minSizeForFlatV2Tag(data[off]) orelse
                    return err.throwf(.IOException, "{s}: invalid flat tag {d}", .{ label, data[off] });
                if (min_sz > sec.data_len - off) return bad(label);
                break :blk base + off;
            },
            kind_kw => if (x < names.len) (try ns.keywordSym(names[@intCast(x)])).bits() else return bad(label),
            kind_sym => if (x < names.len) Value.fromObj(names[@intCast(x)]).bits() else return bad(label),
            else => return bad(label),
        };
    }
    if (Value.from(words[0]).isObj() and !root_relocated) return bad(label);
    trackMapping(mem, base, base + sec.data_len);
    return Value.from(words[0]);
}

fn writeF(args: []Value) E!Value {
    if (args.len != 2) return err.throwf(.ArityException, "Wrong number of args ({d}) passed to: snabb.flat/write", .{args.len});
    var pbuf: [posix.PATH_MAX + 1]u8 = undefined;
    const p = try cpath(args[0], &pbuf);
    var w: Writer = .{};
    defer w.deinit();
    try w.encode(args[1]);
    const fd = sys.openZ(p, .{ .ACCMODE = .WRONLY, .CREAT = true, .TRUNC = true, .CLOEXEC = true }, 0o644) catch |e| return err.throwf(.IOException, "{s}: {s}", .{ p, @errorName(e) });
    defer sys.close(fd);
    return num.makeLong(@intCast(try writeEncoded(fd, &w, false, p)));
}

fn readF(args: []Value) E!Value {
    if (args.len != 1) return err.throwf(.ArityException, "Wrong number of args ({d}) passed to: snabb.flat/read", .{args.len});
    var pbuf: [posix.PATH_MAX + 1]u8 = undefined;
    const p = try cpath(args[0], &pbuf);
    const fd = sys.openZ(p, .{ .ACCMODE = .RDONLY, .CLOEXEC = true }, 0) catch |e| switch (e) {
        error.FileNotFound => return err.throwf(.FileNotFoundException, "{s} (No such file or directory)", .{p}),
        else => return err.throwf(.IOException, "{s}: {s}", .{ p, @errorName(e) }),
    };
    defer sys.close(fd);
    const st = sys.fstat(fd) catch |e| return err.throwf(.IOException, "{s}: {s}", .{ p, @errorName(e) });
    const len: usize = @intCast(st.size);
    if (len < header_bytes + 8) return bad(p);
    const mem = posix.mmap(null, len, .{ .READ = true, .WRITE = true }, .{ .TYPE = .PRIVATE }, fd, 0) catch |e| return err.throwf(.IOException, "{s}: {s}", .{ p, @errorName(e) });
    errdefer posix.munmap(mem);
    return relocateAndReturn(mem, len, p);
}

fn memfdF(args: []Value) E!Value {
    if (args.len < 1 or args.len > 2) return err.throwf(.ArityException, "Wrong number of args ({d}) passed to: snabb.flat/memfd", .{args.len});
    const cloexec = args.len == 2 and args[1].truthy();
    const flags: u32 = if (cloexec) linux.MFD.CLOEXEC else 0;
    const rc = linux.memfd_create("fbbflat", flags);
    if (linux.errno(rc) != .SUCCESS) return err.throwf(.IOException, "memfd_create failed", .{});
    const fd: posix.fd_t = @intCast(rc);
    errdefer sys.close(fd);
    var w: Writer = .{};
    defer w.deinit();
    try w.encode(args[0]);
    _ = try writeEncoded(fd, &w, false, "memfd");
    sys.lseek_SET(fd, 0) catch {};
    return num.makeLong(fd);
}

fn fdOf(v: Value) E!posix.fd_t {
    const n = try num.toLong(v);
    if (n < 0 or n > std.math.maxInt(posix.fd_t)) {
        return err.throwf(.IllegalArgumentException, "snabb.flat: invalid fd {d}", .{n});
    }
    return @intCast(n);
}

fn writeFdF(args: []Value) E!Value {
    if (args.len != 2) return err.throwf(.ArityException, "Wrong number of args ({d}) passed to: snabb.flat/write-fd", .{args.len});
    const fd = try fdOf(args[0]);
    var w: Writer = .{};
    defer w.deinit();
    try w.encode(args[1]);
    return num.makeLong(@intCast(try writeEncoded(fd, &w, true, "fd")));
}

fn readExact(fd: posix.fd_t, dst: []u8) E!usize {
    const fiber = @import("lib_fiber.zig");
    const lp = @import("lib_proc.zig");
    const rt = @import("rt.zig");
    var got: usize = 0;
    while (got < dst.len) {
        const n: usize = if (fiber.live > 0 or lp.hasWork()) switch (try fiber.parkRead(fd, dst[got..], -1)) {
            .ok => |k| k,
            .timeout => continue,
            .err => |e| switch (e) {
                .AGAIN => continue,
                else => return err.throwf(.IOException, "read-fd: {s}", .{@tagName(e)}),
            },
        } else rt.readFd(fd, dst[got..]) catch |e| switch (e) {
            error.WouldBlock => {
                _ = try fiber.park(0, fd, posix.POLL.IN, -1);
                continue;
            },
            else => return err.throwf(.IOException, "read-fd: {s}", .{@errorName(e)}),
        };
        if (n == 0) return got;
        got += n;
    }
    return got;
}

fn readFdF(args: []Value) E!Value {
    if (args.len != 1) return err.throwf(.ArityException, "Wrong number of args ({d}) passed to: snabb.flat/read-fd", .{args.len});
    const fd = try fdOf(args[0]);
    const st = sys.fstat(fd) catch |e| return err.throwf(.IOException, "read-fd: {s}", .{@errorName(e)});
    if ((st.mode & posix.S.IFMT) == posix.S.IFREG and st.size >= header_bytes + 8) {
        var peek: [8]u8 = undefined;
        const pn = sys.pread(fd, &peek, 0) catch 0;
        if (pn == 8 and std.mem.eql(u8, &peek, &magic)) {
            const len: usize = @intCast(st.size);
            const mem = posix.mmap(null, len, .{ .READ = true, .WRITE = true }, .{ .TYPE = .PRIVATE }, fd, 0) catch |e| return err.throwf(.IOException, "read-fd: {s}", .{@errorName(e)});
            errdefer posix.munmap(mem);
            return relocateAndReturn(mem, len, "memfd");
        }
    }
    var len_buf: [8]u8 = undefined;
    const got_len = try readExact(fd, &len_buf);
    if (got_len == 0) return .nil;
    if (got_len != 8) return bad("pipe");
    const frame_len: usize = @intCast(std.mem.readInt(u64, &len_buf, .little));
    if (frame_len < header_bytes + 8 or frame_len > (512 << 20)) return bad("pipe");
    const map_len = std.mem.alignForward(usize, frame_len, std.heap.pageSize());
    const mem = posix.mmap(null, map_len, .{ .READ = true, .WRITE = true }, .{ .TYPE = .PRIVATE, .ANONYMOUS = true }, -1, 0) catch return oom();
    errdefer posix.munmap(mem);
    if ((try readExact(fd, mem[0..frame_len])) != frame_len) return bad("pipe");
    return relocateAndReturn(mem, frame_len, "pipe");
}

/// Zero-copy values are raw pointers into the mapping, and any view of them may
/// outlive this call. So the collector unmaps the region once nothing reachable
/// points into it; until then the held values stay readable.
fn unmapF(args: []Value) E!Value {
    if (args.len != 1) return err.throwf(.ArityException, "Wrong number of args ({d}) passed to: snabb.flat/unmap!", .{args.len});
    if (!args[0].isObj()) return .false;
    const addr = args[0].bits();
    for (mapped_regions.items(), 0..) |r, i| {
        if (addr >= r.data_lo and addr < r.data_hi) {
            gc.retireMapping(r.ptr[0..r.len]);
            mapped_total_bytes -|= r.len;
            _ = mapped_regions.swapRemove(i);
            return .true;
        }
    }
    return .false;
}

fn mappedBytesF(args: []Value) E!Value {
    if (args.len != 0) return err.throwf(.ArityException, "Wrong number of args ({d}) passed to: snabb.flat/mapped-bytes", .{args.len});
    return num.makeLong(@intCast(mapped_total_bytes));
}

fn bad(p: []const u8) E {
    return err.throwf(.IOException, "{s}: not a snabb.flat file", .{p});
}

pub fn encodeToAlloc(alloc: raw.Allocator, v: Value) E![]u8 {
    var w: Writer = .{};
    defer w.deinit();
    try w.encode(v);
    const h = Header{
        .magic = magic,
        .data_len = w.data.items().len,
        .relocs_n = w.relocs.items().len,
        .syms_len = w.syms.items().len,
        .syms_n = w.syms_n,
    };
    const reloc_bytes = std.mem.sliceAsBytes(w.relocs.items());
    const total = header_bytes + w.data.items().len + reloc_bytes.len + w.syms.items().len;
    const out = alloc.alloc(u8, total) catch return oom();
    @memset(out[0..header_bytes], 0);
    @memcpy(out[0..@sizeOf(Header)], std.mem.asBytes(&h));
    var p: usize = header_bytes;
    @memcpy(out[p .. p + w.data.items().len], w.data.items());
    p += w.data.items().len;
    @memcpy(out[p .. p + reloc_bytes.len], reloc_bytes);
    p += reloc_bytes.len;
    @memcpy(out[p .. p + w.syms.items().len], w.syms.items());
    return out;
}

const RelocatedSlice = struct {
    root: Value,
    base: usize,
    end: usize,
    legacy_v1: bool,
    interned: raw.AutoHashMap(usize, void),

    fn deinit(self: *RelocatedSlice) void {
        self.interned.deinit(gpa);
    }
};

fn relocateSliceIntoArena(arena_alloc: raw.Allocator, blob: []const u8) E!RelocatedSlice {
    if (blob.len < header_bytes + 8) return bad("facts-blob");
    var legacy_v1 = false;
    var sec: Sections = undefined;
    if (std.mem.eql(u8, blob[0..8], &magic)) {
        const h = std.mem.bytesToValue(Header, blob[0..@sizeOf(Header)]);
        if (h.abi_hash != current_abi_hash) {
            return err.throwf(.IOException, "facts-blob: snabb.flat ABI mismatch (got 0x{x}, expected 0x{x})", .{ h.abi_hash, current_abi_hash });
        }
        sec = try validateSections(blob.len, h.data_len, h.relocs_n, h.syms_len, h.syms_n, "facts-blob");
    } else if (std.mem.eql(u8, blob[0..8], &magic_v1)) {
        legacy_v1 = true;
        const h1 = std.mem.bytesToValue(HeaderV1, blob[0..@sizeOf(HeaderV1)]);
        sec = try validateSections(blob.len, h1.data_len, h1.relocs_n, h1.syms_len, h1.syms_n, "facts-blob");
    } else {
        return bad("facts-blob");
    }

    const data = arena_alloc.alignedAlloc(u8, .@"8", sec.data_len) catch return oom();
    @memcpy(data, blob[header_bytes..][0..sec.data_len]);
    const words: [*]u64 = @ptrCast(@alignCast(data.ptr));

    const names = try heap.slice(*value.Symbol, sec.syms_n);
    var s = blob[sec.syms_at..][0..sec.syms_len];
    for (names) |*n| {
        if (s.len < 8) return bad("facts-blob");
        const nl = std.mem.readInt(u32, s[0..4], .little);
        const ml = std.mem.readInt(u32, s[4..8], .little);
        s = s[8..];
        const nsl: usize = if (nl == std.math.maxInt(u32)) 0 else nl;
        const ml_us: usize = ml;
        if (nsl > s.len or ml_us > s.len - nsl) return bad("facts-blob");
        n.* = try ns.intern(if (nl == std.math.maxInt(u32)) null else s[0..nsl], s[nsl..][0..ml_us]);
        gc.writeBarrier(@intFromPtr(names.ptr));
        s = s[nsl + ml_us ..];
    }

    var interned: raw.AutoHashMap(usize, void) = .{};
    errdefer interned.deinit(gpa);

    const relocs: [*]align(1) const u64 = @ptrCast(blob[sec.relocs_at..].ptr);
    const base = @intFromPtr(data.ptr);
    var root_relocated = false;
    for (relocs[0..sec.relocs_n]) |r| {
        const wi: usize = @intCast(r >> 2);
        if (wi >= sec.data_len / 8) return bad("facts-blob");
        if (wi == 0) root_relocated = true;
        const x = words[wi];
        words[wi] = switch (r & 3) {
            kind_obj => if ((x & 7) == 0 and x < sec.data_len) base + x else return bad("facts-blob"),
            kind_kw => blk: {
                if (x >= names.len) return bad("facts-blob");
                const kw = try ns.keywordSym(names[@intCast(x)]);
                interned.put(gpa, kw.bits(), {}) catch return oom();
                break :blk kw.bits();
            },
            kind_sym => blk: {
                if (x >= names.len) return bad("facts-blob");
                const sym_bits = Value.fromObj(names[@intCast(x)]).bits();
                interned.put(gpa, sym_bits, {}) catch return oom();
                break :blk sym_bits;
            },
            else => return bad("facts-blob"),
        };
    }
    const root = Value.from(words[0]);
    if (root.isObj() and !root_relocated) return bad("facts-blob");
    return .{
        .root = root,
        .base = base,
        .end = base + sec.data_len,
        .legacy_v1 = legacy_v1,
        .interned = interned,
    };
}

const CloneCtx = struct {
    base: usize,
    end: usize,
    interned: *const raw.AutoHashMap(usize, void),

    fn checkedPtr(self: *const CloneCtx, comptime T: type, addr: usize) E!*const T {
        if ((addr & 7) != 0 or addr < self.base or addr > self.end or @sizeOf(T) > self.end - addr) {
            return bad("facts-blob");
        }
        return @ptrFromInt(addr);
    }

    fn checkedTrailing(self: *const CloneCtx, comptime T: type, comptime Item: type, addr: usize, count: usize) E![]const Item {
        const hdr_end = addr + @sizeOf(T);
        if (hdr_end > self.end) return bad("facts-blob");
        const avail = self.end - hdr_end;
        if (count > avail / @sizeOf(Item)) return bad("facts-blob");
        const p: [*]const Item = @ptrFromInt(hdr_end);
        return p[0..count];
    }

    fn rawTag(self: *const CloneCtx, addr: usize) E!u8 {
        if ((addr & 7) != 0 or addr < self.base or addr > self.end or @sizeOf(value.Obj) > self.end - addr) {
            return bad("facts-blob");
        }
        return @as(*const u8, @ptrFromInt(addr)).*;
    }
};

fn expectedTagByte(comptime legacy_v1: bool, comptime tag: value.Tag) u8 {
    if (!legacy_v1) return @intFromEnum(tag);
    return switch (tag) {
        .long => V1Tag.long,
        .double => V1Tag.double,
        .ratio => V1Tag.ratio,
        .bigint => V1Tag.bigint,
        .string => V1Tag.string,
        .list => V1Tag.list,
        .vector => V1Tag.vector,
        .vnode => V1Tag.vnode,
        .map_entry => V1Tag.map_entry,
        .array_map => V1Tag.array_map,
        .hash_map => V1Tag.hash_map,
        .hnode => V1Tag.hnode,
        .cnode => V1Tag.cnode,
        .hash_set => V1Tag.hash_set,
        .anode => V1Tag.anode,
        .shape => V1Tag.shape,
        .shape_map => V1Tag.shape_map,
        else => @compileError("unexpected tag in legacy v1"),
    };
}

fn checkedVNodeSlots(comptime legacy_v1: bool, ctx: *const CloneCtx, ptr_addr: usize) E![]const Value {
    if ((try ctx.rawTag(ptr_addr)) != expectedTagByte(legacy_v1, .vnode)) return bad("facts-blob");
    const vn = try ctx.checkedPtr(value.VNode, ptr_addr);
    return ctx.checkedTrailing(value.VNode, Value, ptr_addr, vn.len);
}

fn checkedVecNth(comptime legacy_v1: bool, ctx: *const CloneCtx, count: u32, shift: u32, root_addr: usize, tail_addr: usize, idx: u32) E!Value {
    if (idx >= count) return bad("facts-blob");
    const tail_off: u32 = if (count < 32) 0 else ((count - 1) >> 5) << 5;
    if (idx >= tail_off) {
        const slots = try checkedVNodeSlots(legacy_v1, ctx, tail_addr);
        const pos = idx & 31;
        if (pos >= slots.len) return bad("facts-blob");
        return slots[pos];
    }
    if (shift > 30 or (shift % 5) != 0) return bad("facts-blob");
    var node_addr = root_addr;
    var level = shift;
    while (level > 0) : (level -= 5) {
        const slots = try checkedVNodeSlots(legacy_v1, ctx, node_addr);
        const pos = (idx >> @intCast(level)) & 31;
        if (pos >= slots.len) return bad("facts-blob");
        const child = slots[pos];
        if (!child.isObj()) return bad("facts-blob");
        node_addr = child.bits();
    }
    const leaf = try checkedVNodeSlots(legacy_v1, ctx, node_addr);
    const pos = idx & 31;
    if (pos >= leaf.len) return bad("facts-blob");
    return leaf[pos];
}

fn cloneHmNode(comptime legacy_v1: bool, ctx: *const CloneCtx, nv: Value, kvs_out: *coll.ValueList, hm_depth: u32, depth: u32) E!void {
    if (hm_depth > 8 or depth >= max_clone_depth) return bad("facts-blob");
    if (!nv.isObj()) return bad("facts-blob");
    const addr = nv.bits();
    const tag_b = try ctx.rawTag(addr);
    if (tag_b == expectedTagByte(legacy_v1, .anode)) {
        const an = try ctx.checkedPtr(value.ANode, addr);
        for (an.nodes) |c| {
            if (c != .nil) try cloneHmNode(legacy_v1, ctx, c, kvs_out, hm_depth + 1, depth + 1);
        }
        return;
    }
    if (tag_b == expectedTagByte(legacy_v1, .cnode)) {
        const cn = try ctx.checkedPtr(value.CNode, addr);
        if ((cn.len & 1) != 0) return bad("facts-blob");
        const slots = try ctx.checkedTrailing(value.CNode, Value, addr, cn.len);
        var i: usize = 0;
        while (i < slots.len) : (i += 2) {
            try kvs_out.append(try cloneGraph(legacy_v1, slots[i], ctx, depth + 1));
            try kvs_out.append(try cloneGraph(legacy_v1, slots[i + 1], ctx, depth + 1));
        }
        return;
    }
    if (tag_b == expectedTagByte(legacy_v1, .hnode)) {
        const hn = try ctx.checkedPtr(value.HNode, addr);
        if ((hn.len & 1) != 0) return bad("facts-blob");
        const slots = try ctx.checkedTrailing(value.HNode, Value, addr, hn.len);
        var i: usize = 0;
        while (i < slots.len) : (i += 2) {
            if (slots[i] == .unbound) {
                try cloneHmNode(legacy_v1, ctx, slots[i + 1], kvs_out, hm_depth + 1, depth + 1);
            } else {
                try kvs_out.append(try cloneGraph(legacy_v1, slots[i], ctx, depth + 1));
                try kvs_out.append(try cloneGraph(legacy_v1, slots[i + 1], ctx, depth + 1));
            }
        }
        return;
    }
    return bad("facts-blob");
}

fn attachClonedMeta(comptime legacy_v1: bool, res: Value, raw_meta: Value, ctx: *const CloneCtx, depth: u32) E!Value {
    if (raw_meta == .nil) return res;
    const rt = @import("rt.zig");
    const m = try cloneGraph(legacy_v1, raw_meta, ctx, depth + 1);
    if (!coll.isMap(m)) return bad("facts-blob");
    return rt.withMeta(res, m);
}

fn cloneGraph(comptime legacy_v1: bool, v: Value, ctx: *const CloneCtx, depth: u32) E!Value {
    if (depth >= max_clone_depth) return bad("facts-blob");
    if (!v.isObj()) return v;
    const addr = v.bits();
    if (addr < ctx.base or addr >= ctx.end) {
        if (ctx.interned.get(addr) != null and (v.is(.keyword) or v.is(.symbol))) return v;
        return bad("facts-blob");
    }
    const tag_b = try ctx.rawTag(addr);
    if (tag_b == expectedTagByte(legacy_v1, .long)) {
        const o = try ctx.checkedPtr(value.Long, addr);
        return num.makeLong(o.v);
    }
    if (tag_b == expectedTagByte(legacy_v1, .double)) {
        const o = try ctx.checkedPtr(value.Double, addr);
        return num.makeDouble(o.v);
    }
    if (tag_b == expectedTagByte(legacy_v1, .ratio)) {
        const r = try ctx.checkedPtr(value.Ratio, addr);
        const o = try heap.alloc(value.Ratio, 0);
        o.n = r.n;
        o.d = r.d;
        return Value.fromObj(o);
    }
    if (tag_b == expectedTagByte(legacy_v1, .bigint)) {
        const b = try ctx.checkedPtr(value.BigInt, addr);
        const o = try heap.alloc(value.BigInt, 0);
        o.lo = b.lo;
        o.hi = b.hi;
        return Value.fromObj(o);
    }
    if (tag_b == expectedTagByte(legacy_v1, .string)) {
        const s = try ctx.checkedPtr(value.Str, addr);
        const bytes = try ctx.checkedTrailing(value.Str, u8, addr, s.len);
        return str.fromBytes(bytes);
    }
    if (tag_b == expectedTagByte(legacy_v1, .map_entry)) {
        const me = try ctx.checkedPtr(value.MapEntry, addr);
        return coll.mapEntry(try cloneGraph(legacy_v1, me.key, ctx, depth + 1), try cloneGraph(legacy_v1, me.val, ctx, depth + 1));
    }
    if (tag_b == expectedTagByte(legacy_v1, .vector)) {
        const VecT = if (legacy_v1) LegacyV1Vector else value.Vector;
        const vec = try ctx.checkedPtr(VecT, addr);
        var src_count = vec.count;
        var src_shift = vec.shift;
        var src_root = @intFromPtr(vec.root);
        var src_tail = @intFromPtr(vec.tail);
        var start: u32 = 0;
        if (!legacy_v1) {
            start = vec.start;
            if (vec.base) |b| {
                const base_addr = @intFromPtr(b);
                if ((try ctx.rawTag(base_addr)) != expectedTagByte(false, .vector)) return bad("facts-blob");
                const bvec = try ctx.checkedPtr(value.Vector, base_addr);
                src_count = bvec.count;
                src_shift = bvec.shift;
                src_root = @intFromPtr(bvec.root);
                src_tail = @intFromPtr(bvec.tail);
            }
        }
        if (vec.count > src_count or start > src_count - vec.count) return bad("facts-blob");
        var items: coll.ValueList = .{};
        try items.ensureCapacity(@min(vec.count, 4096));
        for (0..vec.count) |i| {
            const elem = try checkedVecNth(legacy_v1, ctx, src_count, src_shift, src_root, src_tail, start + @as(u32, @intCast(i)));
            try items.append(try cloneGraph(legacy_v1, elem, ctx, depth + 1));
        }
        const res = try coll.vectorFrom(items.items());
        return attachClonedMeta(legacy_v1, res, vec.meta, ctx, depth);
    }
    if (tag_b == expectedTagByte(legacy_v1, .array_map)) {
        const am = try ctx.checkedPtr(value.ArrayMap, addr);
        if ((am.len & 1) != 0) return bad("facts-blob");
        const kvs_in = try ctx.checkedTrailing(value.ArrayMap, Value, addr, am.len);
        var kvs_out: coll.ValueList = .{};
        try kvs_out.ensureCapacity(kvs_in.len);
        for (kvs_in) |x| try kvs_out.append(try cloneGraph(legacy_v1, x, ctx, depth + 1));
        const res = try coll.mapFromKvs(kvs_out.items(), false);
        return attachClonedMeta(legacy_v1, res, am.meta, ctx, depth);
    }
    if (tag_b == expectedTagByte(legacy_v1, .shape_map)) {
        const sm = try ctx.checkedPtr(value.ShapeMap, addr);
        const shape_addr = @intFromPtr(sm.shape);
        if ((try ctx.rawTag(shape_addr)) != expectedTagByte(legacy_v1, .shape)) return bad("facts-blob");
        const sh = try ctx.checkedPtr(value.Shape, shape_addr);
        const ks = try ctx.checkedTrailing(value.Shape, Value, shape_addr, sh.len);
        const vs = try ctx.checkedTrailing(value.ShapeMap, Value, addr, sh.len);
        var kvs_out: coll.ValueList = .{};
        try kvs_out.ensureCapacity(@as(usize, sh.len) * 2);
        for (0..sh.len) |i| {
            try kvs_out.append(try cloneGraph(legacy_v1, ks[i], ctx, depth + 1));
            try kvs_out.append(try cloneGraph(legacy_v1, vs[i], ctx, depth + 1));
        }
        const res = try coll.mapFromKvs(kvs_out.items(), false);
        return attachClonedMeta(legacy_v1, res, sm.meta, ctx, depth);
    }
    if (tag_b == expectedTagByte(legacy_v1, .hash_map)) {
        const hm = try ctx.checkedPtr(value.HashMap, addr);
        var kvs_out: coll.ValueList = .{};
        if (hm.has_nil) {
            try kvs_out.append(.nil);
            try kvs_out.append(try cloneGraph(legacy_v1, hm.nil_val, ctx, depth + 1));
        }
        if (hm.root != .nil) {
            try cloneHmNode(legacy_v1, ctx, hm.root, &kvs_out, 0, depth + 1);
        }
        const res = try coll.mapFromKvs(kvs_out.items(), false);
        return attachClonedMeta(legacy_v1, res, hm.meta, ctx, depth);
    }
    if (tag_b == expectedTagByte(legacy_v1, .hash_set)) {
        const hs = try ctx.checkedPtr(value.HashSet, addr);
        const backing = try cloneGraph(legacy_v1, hs.map, ctx, depth + 1);
        if (!coll.isMap(backing)) return bad("facts-blob");
        const kvs_in = try coll.mapKvs(backing);
        var s = coll.empty_set;
        var i: usize = 0;
        while (i < kvs_in.len) : (i += 2) {
            s = try coll.setConj(s, kvs_in[i]);
        }
        return attachClonedMeta(legacy_v1, s, hs.meta, ctx, depth);
    }
    if (tag_b == expectedTagByte(legacy_v1, .list)) {
        const head = try ctx.checkedPtr(value.List, addr);
        if (head.count == 0) {
            return attachClonedMeta(legacy_v1, coll.empty_list, head.meta, ctx, depth);
        }
        const max_nodes = (ctx.end - ctx.base) / @sizeOf(value.List);
        if (head.count > max_nodes) return bad("facts-blob");
        var items: coll.ValueList = .{};
        try items.ensureCapacity(@intCast(head.count));
        var cur_v = v;
        var remaining = head.count;
        while (remaining > 0) : (remaining -= 1) {
            if (!cur_v.isObj()) return bad("facts-blob");
            const cur_addr = cur_v.bits();
            if ((try ctx.rawTag(cur_addr)) != expectedTagByte(legacy_v1, .list)) return bad("facts-blob");
            const node = try ctx.checkedPtr(value.List, cur_addr);
            if (node.count != remaining) return bad("facts-blob");
            try items.append(try cloneGraph(legacy_v1, node.first, ctx, depth + 1));
            cur_v = node.rest;
        }
        const res = try coll.listFrom(items.items());
        return attachClonedMeta(legacy_v1, res, head.meta, ctx, depth);
    }
    return err.throwf(.IOException, "facts-blob: unsupported flat tag {d}", .{tag_b});
}

pub fn decodeToHeap(blob: []const u8) E!Value {
    var tmp_arena = raw.Arena.init(gpa);
    defer tmp_arena.deinit();
    var rel = try relocateSliceIntoArena(tmp_arena.allocator(), blob);
    defer rel.deinit();
    const ctx = CloneCtx{
        .base = rel.base,
        .end = rel.end,
        .interned = &rel.interned,
    };
    const out = if (rel.legacy_v1)
        try cloneGraph(true, rel.root, &ctx, 0)
    else
        try cloneGraph(false, rel.root, &ctx, 0);
    if (out.isObj()) {
        std.debug.assert(out.bits() < rel.base or out.bits() >= rel.end);
    }
    return out;
}

pub const entries = [_]Entry{
    .{ .name = "snabb.flat/write", .f = writeF },
    .{ .name = "snabb.flat/read", .f = readF },
    .{ .name = "snabb.flat/memfd", .f = memfdF },
    .{ .name = "snabb.flat/write-fd", .f = writeFdF },
    .{ .name = "snabb.flat/read-fd", .f = readFdF },
    .{ .name = "snabb.flat/unmap!", .f = unmapF },
    .{ .name = "snabb.flat/mapped-bytes", .f = mappedBytesF },
};

fn initTestRuntime() !void {
    const S = struct {
        var ready = false;
    };
    if (S.ready) return;
    try heap.init();
    try ns.init();
    try coll.init();
    try @import("classes.zig").init();
    try err.init();
    S.ready = true;
}

test "snabb.flat ABI contract: legacy V1 checkpoint blob decodes safely to heap" {
    try initTestRuntime();

    // Build a genuine pre-orlsrunpopny FBBFLAT1 blob containing:
    //   {:active-ws 6, :windows [{:class "dev.engstrand.KajPane", :ws 1, :floating false}]}
    // using the exact legacy V1 wire layout:
    //   - HeaderV1 ("FBBFLAT1", 40 bytes zero-padded to 64, no abi_hash)
    //   - ShapeMap with raw V1 tag 47, Shape with raw V1 tag 46
    //   - 40-byte LegacyV1Vector with raw V1 tag 13 (no start/_pad_sv/base fields!)
    //   - VNode with raw V1 tag 14, Str with raw V1 tag 5
    var data: std.ArrayList(u8) = .empty;
    defer data.deinit(std.testing.allocator);
    var relocs: std.ArrayList(u64) = .empty;
    defer relocs.deinit(std.testing.allocator);
    var syms: std.ArrayList(u8) = .empty;
    defer syms.deinit(std.testing.allocator);

    const addSym = struct {
        fn f(buf: *std.ArrayList(u8), alloc: std.mem.Allocator, name: []const u8) !void {
            var lens: [8]u8 = undefined;
            std.mem.writeInt(u32, lens[0..4], std.math.maxInt(u32), .little);
            std.mem.writeInt(u32, lens[4..8], @intCast(name.len), .little);
            try buf.appendSlice(alloc, &lens);
            try buf.appendSlice(alloc, name);
        }
    }.f;
    // sym indices: 0=:active-ws, 1=:windows, 2=:class, 3=:ws, 4=:floating
    try addSym(&syms, std.testing.allocator, "active-ws");
    try addSym(&syms, std.testing.allocator, "windows");
    try addSym(&syms, std.testing.allocator, "class");
    try addSym(&syms, std.testing.allocator, "ws");
    try addSym(&syms, std.testing.allocator, "floating");

    const addWord = struct {
        fn f(buf: *std.ArrayList(u8), alloc: std.mem.Allocator, w: u64) !usize {
            const off = buf.items.len;
            var b: [8]u8 = undefined;
            std.mem.writeInt(u64, &b, w, .little);
            try buf.appendSlice(alloc, &b);
            return off;
        }
    }.f;
    const addReloc = struct {
        fn f(rs: *std.ArrayList(u64), alloc: std.mem.Allocator, byte_off: usize, kind: u64) !void {
            try rs.append(alloc, (@as(u64, byte_off / 8) << 2) | kind);
        }
    }.f;

    // Word 0: root pointer placeholder -> patched to outer ShapeMap offset
    const root_slot = try addWord(&data, std.testing.allocator, 0);

    // String: "dev.engstrand.KajPane" (raw V1 tag 5)
    const cls_bytes = "dev.engstrand.KajPane";
    const cls_str_off = data.items.len;
    const cls_hdr = value.Str{
        .h = .{ .tag = @enumFromInt(V1Tag.string) },
        .len = cls_bytes.len,
        .units = cls_bytes.len,
    };
    try data.appendSlice(std.testing.allocator, std.mem.asBytes(&cls_hdr));
    try data.appendSlice(std.testing.allocator, cls_bytes);
    while ((data.items.len & 7) != 0) try data.append(std.testing.allocator, 0);

    // Inner Shape: [:class :ws :floating] (raw V1 tag 46)
    const inner_shape_off = data.items.len;
    const inner_shape = value.Shape{
        .h = .{ .tag = @enumFromInt(V1Tag.shape) },
        .len = 3,
        .all_kw = 1,
    };
    try data.appendSlice(std.testing.allocator, std.mem.asBytes(&inner_shape));
    try addReloc(&relocs, std.testing.allocator, try addWord(&data, std.testing.allocator, 2), kind_kw);
    try addReloc(&relocs, std.testing.allocator, try addWord(&data, std.testing.allocator, 3), kind_kw);
    try addReloc(&relocs, std.testing.allocator, try addWord(&data, std.testing.allocator, 4), kind_kw);

    // Inner ShapeMap: {:class "dev.engstrand.KajPane", :ws 1, :floating false} (raw V1 tag 47)
    const inner_map_off = data.items.len;
    const inner_sm_hdr = value.Obj{ .tag = @enumFromInt(V1Tag.shape_map) };
    try data.appendSlice(std.testing.allocator, std.mem.asBytes(&inner_sm_hdr));
    try addReloc(&relocs, std.testing.allocator, try addWord(&data, std.testing.allocator, inner_shape_off), kind_obj); // shape
    _ = try addWord(&data, std.testing.allocator, Value.nil.bits()); // meta
    try addReloc(&relocs, std.testing.allocator, try addWord(&data, std.testing.allocator, cls_str_off), kind_obj);
    _ = try addWord(&data, std.testing.allocator, Value.makeFix(1).bits());
    _ = try addWord(&data, std.testing.allocator, Value.false.bits());

    // Empty root VNode (raw V1 tag 14) + 1-element tail VNode
    const empty_vn_off = data.items.len;
    const empty_vn = value.VNode{ .h = .{ .tag = @enumFromInt(V1Tag.vnode) }, .len = 0 };
    try data.appendSlice(std.testing.allocator, std.mem.asBytes(&empty_vn));

    const tail_vn_off = data.items.len;
    const tail_vn = value.VNode{ .h = .{ .tag = @enumFromInt(V1Tag.vnode) }, .len = 1 };
    try data.appendSlice(std.testing.allocator, std.mem.asBytes(&tail_vn));
    try addReloc(&relocs, std.testing.allocator, try addWord(&data, std.testing.allocator, inner_map_off), kind_obj);

    // LegacyV1Vector (EXACTLY 40 bytes, immediately followed by outer Shape with NO 16-byte tail!)
    const vec_off = data.items.len;
    const vec_hdr = value.Obj{ .tag = @enumFromInt(V1Tag.vector) };
    try data.appendSlice(std.testing.allocator, std.mem.asBytes(&vec_hdr));
    var cnt_shift: [8]u8 = undefined;
    std.mem.writeInt(u32, cnt_shift[0..4], 1, .little); // count = 1
    std.mem.writeInt(u32, cnt_shift[4..8], 5, .little); // shift = 5
    try data.appendSlice(std.testing.allocator, &cnt_shift);
    try addReloc(&relocs, std.testing.allocator, try addWord(&data, std.testing.allocator, empty_vn_off), kind_obj); // root
    try addReloc(&relocs, std.testing.allocator, try addWord(&data, std.testing.allocator, tail_vn_off), kind_obj); // tail
    _ = try addWord(&data, std.testing.allocator, Value.nil.bits()); // meta
    try std.testing.expectEqual(@as(usize, 40), data.items.len - vec_off);

    // Outer Shape: [:active-ws :windows] (placed IMMEDIATELY after the 40-byte v1 vector!)
    const outer_shape_off = data.items.len;
    const outer_shape = value.Shape{
        .h = .{ .tag = @enumFromInt(V1Tag.shape) },
        .len = 2,
        .all_kw = 1,
    };
    try data.appendSlice(std.testing.allocator, std.mem.asBytes(&outer_shape));
    try addReloc(&relocs, std.testing.allocator, try addWord(&data, std.testing.allocator, 0), kind_kw);
    try addReloc(&relocs, std.testing.allocator, try addWord(&data, std.testing.allocator, 1), kind_kw);

    // Outer ShapeMap: {:active-ws 6, :windows [inner_map]}
    const outer_map_off = data.items.len;
    const outer_sm_hdr = value.Obj{ .tag = @enumFromInt(V1Tag.shape_map) };
    try data.appendSlice(std.testing.allocator, std.mem.asBytes(&outer_sm_hdr));
    try addReloc(&relocs, std.testing.allocator, try addWord(&data, std.testing.allocator, outer_shape_off), kind_obj); // shape
    _ = try addWord(&data, std.testing.allocator, Value.nil.bits()); // meta
    _ = try addWord(&data, std.testing.allocator, Value.makeFix(6).bits());
    try addReloc(&relocs, std.testing.allocator, try addWord(&data, std.testing.allocator, vec_off), kind_obj);

    std.mem.writeInt(u64, data.items[root_slot..][0..8], outer_map_off, .little);
    try addReloc(&relocs, std.testing.allocator, root_slot, kind_obj);

    // Assemble FBBFLAT1 blob
    const h1 = HeaderV1{
        .magic = magic_v1,
        .data_len = data.items.len,
        .relocs_n = relocs.items.len,
        .syms_len = syms.items.len,
        .syms_n = 5,
    };
    const reloc_bytes = std.mem.sliceAsBytes(relocs.items);
    const total = header_bytes + data.items.len + reloc_bytes.len + syms.items.len;
    const blob = try std.testing.allocator.alloc(u8, total);
    defer std.testing.allocator.free(blob);
    @memset(blob[0..header_bytes], 0);
    @memcpy(blob[0..@sizeOf(HeaderV1)], std.mem.asBytes(&h1));
    var p: usize = header_bytes;
    @memcpy(blob[p .. p + data.items.len], data.items);
    p += data.items.len;
    @memcpy(blob[p .. p + reloc_bytes.len], reloc_bytes);
    p += reloc_bytes.len;
    @memcpy(blob[p .. p + syms.items.len], syms.items);

    const decoded = try decodeToHeap(blob);
    try std.testing.expect(coll.isMap(decoded));
    const kw_active = try ns.keywordSym(try ns.intern(null, "active-ws"));
    const kw_windows = try ns.keywordSym(try ns.intern(null, "windows"));
    const kw_class = try ns.keywordSym(try ns.intern(null, "class"));
    const kw_ws = try ns.keywordSym(try ns.intern(null, "ws"));
    const kw_floating = try ns.keywordSym(try ns.intern(null, "floating"));

    try std.testing.expectEqual(Value.makeFix(6), try coll.mapGet(decoded, kw_active, .nil));
    const wins = try coll.mapGet(decoded, kw_windows, .nil);
    try std.testing.expect(wins.is(.vector));
    try std.testing.expectEqual(@as(u32, 1), coll.vecCount(wins));
    const w0 = coll.vecNth(wins, 0);
    try std.testing.expect(coll.isMap(w0));
    const cls = try coll.mapGet(w0, kw_class, .nil);
    try std.testing.expect(cls.is(.string));
    try std.testing.expectEqualStrings("dev.engstrand.KajPane", str.bytesOf(cls));
    try std.testing.expectEqual(Value.makeFix(1), try coll.mapGet(w0, kw_ws, .nil));
    try std.testing.expectEqual(Value.false, try coll.mapGet(w0, kw_floating, .nil));
}

test "snabb.flat ABI guard: subvec round-trip, ABI mismatch, tag drift, overflow, and cycles never crash" {
    try initTestRuntime();

    // 1. Subvec round-trip through encodeToAlloc + decodeToHeap
    var elems: [64]Value = undefined;
    for (&elems, 0..) |*e, i| e.* = Value.makeFix(@intCast(i));
    const full_vec = try coll.vectorFrom(&elems);
    const sv = try coll.vecSubvec(full_vec, 10, 45);
    const sv_blob = try encodeToAlloc(gpa, sv);
    defer gpa.free(sv_blob);
    const sv_back = try decodeToHeap(sv_blob);
    try std.testing.expect(sv_back.is(.vector));
    try std.testing.expectEqual(@as(u32, 35), coll.vecCount(sv_back));
    for (0..35) |i| {
        try std.testing.expectEqual(Value.makeFix(@intCast(10 + i)), coll.vecNth(sv_back, @intCast(i)));
    }

    // 2. Corrupted abi_hash in FBBFLAT2 must throw IOException cleanly
    const bad_abi = try std.testing.allocator.dupe(u8, sv_blob);
    defer std.testing.allocator.free(bad_abi);
    bad_abi[@offsetOf(Header, "abi_hash")] ^= 0x01;
    try std.testing.expectError(error.Thrown, decodeToHeap(bad_abi));
    err.thrown = .nil;

    // 3. Mutating root object's Tag byte to every 0..255 value must NEVER crash or leak arena ptr
    const m = try coll.mapFromKvs(&.{
        try ns.keywordSym(try ns.intern(null, "k")),
        try str.fromBytes("hello"),
    }, false);
    const m_blob = try encodeToAlloc(gpa, m);
    defer gpa.free(m_blob);
    const root_off: usize = @intCast(std.mem.readInt(u64, m_blob[header_bytes..][0..8], .little));
    const mut_blob = try std.testing.allocator.dupe(u8, m_blob);
    defer std.testing.allocator.free(mut_blob);
    for (0..256) |tag_byte| {
        @memcpy(mut_blob, m_blob);
        mut_blob[header_bytes + root_off] = @intCast(tag_byte);
        if (decodeToHeap(mut_blob)) |res| {
            // If it happened to parse as a valid tag, verify it's safe to inspect (no dangling ptr)
            _ = res.isObj();
        } else |_| {
            err.thrown = .nil;
        }
    }

    // 4. Truncation at every byte offset must fail cleanly
    for (0..m_blob.len) |cut| {
        try std.testing.expectError(error.Thrown, decodeToHeap(m_blob[0..cut]));
        err.thrown = .nil;
    }

    // 5. Integer overflow in header section sizes must fail cleanly
    {
        const ovf = try std.testing.allocator.dupe(u8, m_blob);
        defer std.testing.allocator.free(ovf);
        std.mem.writeInt(u64, ovf[@offsetOf(Header, "relocs_n")..][0..8], std.math.maxInt(u64) / 8 + 1, .little);
        try std.testing.expectError(error.Thrown, decodeToHeap(ovf));
        err.thrown = .nil;
    }

    // 6. Forged unrelocated root pointer must fail cleanly
    {
        var forged: [header_bytes + 8]u8 = @splat(0);
        const fh = Header{
            .magic = magic,
            .data_len = 8,
            .relocs_n = 0,
            .syms_len = 0,
            .syms_n = 0,
        };
        @memcpy(forged[0..@sizeOf(Header)], std.mem.asBytes(&fh));
        std.mem.writeInt(u64, forged[header_bytes..][0..8], 0xdeadbeef0000, .little);
        try std.testing.expectError(error.Thrown, decodeToHeap(&forged));
        err.thrown = .nil;
    }

    // 7. Self-referential cyclic list must fail cleanly (no infinite loop / stack overflow)
    {
        var cyc_data: [8 + @sizeOf(value.List)]u8 = @splat(0);
        std.mem.writeInt(u64, cyc_data[0..8], 8, .little);
        const node: *value.List = @ptrCast(@alignCast(&cyc_data[8]));
        node.* = .{
            .h = .{ .tag = .list },
            .first = Value.makeFix(1),
            .rest = Value.from(8),
            .count = 2,
            .meta = .nil,
        };
        const cyc_relocs = [_]u64{
            (0 << 2) | kind_obj,
            (((8 + @offsetOf(value.List, "rest")) / 8) << 2) | kind_obj,
        };
        const ch = Header{
            .magic = magic,
            .data_len = cyc_data.len,
            .relocs_n = cyc_relocs.len,
            .syms_len = 0,
            .syms_n = 0,
        };
        const cyc_blob = try std.testing.allocator.alloc(u8, header_bytes + cyc_data.len + cyc_relocs.len * 8);
        defer std.testing.allocator.free(cyc_blob);
        @memset(cyc_blob[0..header_bytes], 0);
        @memcpy(cyc_blob[0..@sizeOf(Header)], std.mem.asBytes(&ch));
        @memcpy(cyc_blob[header_bytes .. header_bytes + cyc_data.len], &cyc_data);
        @memcpy(cyc_blob[header_bytes + cyc_data.len ..], std.mem.sliceAsBytes(&cyc_relocs));
        try std.testing.expectError(error.Thrown, decodeToHeap(cyc_blob));
        err.thrown = .nil;
    }
}
