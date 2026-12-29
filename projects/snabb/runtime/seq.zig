const std = @import("std");
const value = @import("value.zig");
const heap = @import("heap.zig");
const err = @import("err.zig");
const coll = @import("coll.zig");
const str = @import("str.zig");
const eval = @import("eval.zig");
const printer = @import("printer.zig");
const Value = value.Value;
const E = err.Error;

pub const chunk_size = 32;

pub fn arrSeq(items: []Value, owner: Value) E!Value {
    if (items.len == 0) return .nil;
    const s = try heap.alloc(value.ArrSeq, 0);
    s.* = .{ .h = .{ .tag = .arr_seq }, .items = items.ptr, .i = 0, .n = @intCast(items.len), .owner = owner, .meta = .nil };
    return Value.fromObj(s);
}

pub fn arrSeqCopy(items: []const Value) E!Value {
    if (items.len == 0) return .nil;
    const p: [*]Value = @ptrCast(@alignCast(try heap.bytes(items.len * 8)));
    @memcpy(p[0..items.len], items);
    return arrSeq(p[0..items.len], .nil);
}

fn vecSeq(vec: *value.Vector, i: u32) E!Value {
    if (i >= vec.count) return .nil;
    const src = vec.base orelse vec;
    const s = try heap.alloc(value.VecSeq, 0);
    s.* = .{ .h = .{ .tag = .vec_seq }, .vec = src, .i = vec.start + i, .end = vec.start + vec.count, .rev = 0, .meta = .nil };
    return Value.fromObj(s);
}

pub fn vecRSeq(vec: *value.Vector) E!Value {
    if (vec.count == 0) return .nil;
    const src = vec.base orelse vec;
    const s = try heap.alloc(value.VecSeq, 0);
    s.* = .{ .h = .{ .tag = .vec_seq }, .vec = src, .i = vec.start, .end = vec.start + vec.count, .rev = 1, .meta = .nil };
    return Value.fromObj(s);
}

fn mapSeq(m: Value) E!Value {
    const kvs = try coll.mapKvs(m);
    if (kvs.len == 0) return .nil;
    const n = kvs.len / 2;
    const p: [*]Value = @ptrCast(@alignCast(try heap.bytes(n * 8)));
    var i: usize = 0;
    while (i < n) : (i += 1) {
        p[i] = try coll.mapEntry(kvs[2 * i], kvs[2 * i + 1]);
        @import("gc.zig").writeBarrier(@intFromPtr(p));
    }
    return arrSeq(p[0..n], .nil);
}

fn keysSeq(m: Value) E!Value {
    const kvs = try coll.mapKvs(m);
    if (kvs.len == 0) return .nil;
    const n = kvs.len / 2;
    const p: [*]Value = @ptrCast(@alignCast(try heap.bytes(n * 8)));
    var i: usize = 0;
    while (i < n) : (i += 1) p[i] = kvs[2 * i];
    return arrSeq(p[0..n], .nil);
}

pub fn rangeOf(start: i64, step: i64, count: i64) E!Value {
    if (count == 0) return coll.empty_list;
    const r = try heap.alloc(value.Range, 0);
    r.* = .{ .h = .{ .tag = .range }, .start = start, .step = step, .count = count, .meta = .nil };
    return Value.fromObj(r);
}

pub fn realize(ls: *value.LazySeq) E!Value {
    if (ls.realized) {
        if (ls.realizing) return awaitRealized(ls);
        return ls.sv;
    }
    if (@import("lib_fiber.zig").live > 0) return realizeShared(ls);
    ls.realized = true;
    return realizeBody(ls);
}

fn realizeBody(ls: *value.LazySeq) E!Value {
    var r: Value = .nil;
    if (ls.step) |p| {
        ls.step = null;
        const f: *const fn (*value.LazySeq) E!Value = @ptrCast(@alignCast(p));
        r = try f(ls);
    } else {
        r = eval.call(ls.fn_, &.{}) catch |e| {
            ls.realized = false;
            return e;
        };
        ls.fn_ = .nil;
    }
    var depth: u32 = 0;
    while (r.is(.lazy_seq)) : (depth += 1) {
        std.debug.assert(depth < 1 << 30);
        r = try realize(r.as(value.LazySeq));
    }
    ls.sv = try seq(r);
    @import("gc.zig").writeBarrier(@intFromPtr(ls));
    return ls.sv;
}

noinline fn realizeShared(ls: *value.LazySeq) E!Value {
    const fiber = @import("lib_fiber.zig");
    ls.realized = true;
    ls.realizing = true;
    ls.owner = @intCast(fiber.current());
    defer {
        ls.realizing = false;
        if (ls.waited) {
            ls.waited = false;
            _ = fiber.unpark(@intFromPtr(ls));
        }
    }
    return realizeBody(ls);
}

fn awaitRealized(ls: *value.LazySeq) E!Value {
    const fiber = @import("lib_fiber.zig");
    if (ls.owner == fiber.current()) return ls.sv;
    while (ls.realizing) {
        ls.waited = true;
        _ = try fiber.park(@intFromPtr(ls), -1, 0, -1);
    }
    if (!ls.realized) return realize(ls);
    return ls.sv;
}

pub fn lazy(step: *const fn (*value.LazySeq) E!Value, a: Value, b: Value, c: Value) E!Value {
    const ls = try heap.alloc(value.LazySeq, 0);
    ls.* = .{ .h = .{ .tag = .lazy_seq }, .fn_ = .nil, .sv = .nil, .meta = .nil, .step = step, .a = a, .b = b, .c = c };
    return Value.fromObj(ls);
}

pub fn lazyFn(f: Value) E!Value {
    const ls = try heap.alloc(value.LazySeq, 0);
    ls.* = .{ .h = .{ .tag = .lazy_seq }, .fn_ = f, .sv = .nil, .meta = .nil };
    return Value.fromObj(ls);
}

pub fn chunkOf(items: []const Value) E!Value {
    const p: [*]Value = @ptrCast(@alignCast(try heap.bytes(items.len * 8)));
    @memcpy(p[0..items.len], items);
    return chunkOwned(p[0..items.len]);
}

pub fn chunkOwned(items: []Value) E!Value {
    const c = try heap.alloc(value.Chunk, 0);
    c.items = items.ptr;
    c.off = 0;
    c.end = @intCast(items.len);
    return Value.fromObj(c);
}

pub fn chunkedCons(chunk: Value, tail: Value) E!Value {
    const ch = chunk.as(value.Chunk);
    if (ch.count() == 0) return seq(tail);
    const c = try heap.alloc(value.ChunkedCons, 0);
    c.* = .{ .h = .{ .tag = .chunked_cons }, .chunk = chunk, .more = tail, .meta = .nil };
    return Value.fromObj(c);
}

pub fn notSeqable(v: Value) E {
    var b = str.Builder{};
    printer.className(&b, v) catch {};
    return err.throwf(.IllegalArgumentException, "Don't know how to create ISeq from: {s}", .{b.slice()});
}

pub fn seq(v: Value) E!Value {
    if (v == .nil) return .nil;
    if (!v.isObj()) return notSeqable(v);
    switch (v.obj().tag) {
        .list => return if (v.as(value.List).count == 0) .nil else v,
        .cons, .chunked_cons, .arr_seq, .vec_seq, .str_seq, .range => return v,
        .lazy_seq => return realize(v.as(value.LazySeq)),
        .vector => return vecSeq(v.as(value.Vector), 0),
        .map_entry => {
            const e = v.as(value.MapEntry);
            return arrSeqCopy(&.{ e.key, e.val });
        },
        .array_map, .shape_map, .hash_map, .sorted_map => return mapSeq(v),
        .hash_set => return keysSeq(v.as(value.HashSet).map),
        .sorted_set => return keysSeq(v.as(value.SortedSet).map),
        .string => {
            const s = v.as(value.Str);
            if (s.units == 0) return .nil;
            const ss = try heap.alloc(value.StrSeq, 0);
            ss.* = .{ .h = .{ .tag = .str_seq }, .s = s, .byte = 0, .unit = 0, .meta = .nil };
            return Value.fromObj(ss);
        },
        .array => {
            const a = v.as(value.Array);
            if (a.len == 0) return .nil;
            if (a.kind == 0 or a.kind == 9) return arrSeq(a.items(), v);
            const p: [*]Value = @ptrCast(@alignCast(try heap.bytes(@as(usize, a.len) * 8)));
            const lib_arr = @import("lib_arr.zig");
            for (0..a.len) |i| {
                p[i] = try lib_arr.getElem(a, i);
                @import("gc.zig").writeBarrier(@intFromPtr(p));
            }
            return arrSeq(p[0..a.len], .nil);
        },
        .record => {
            const rt = @import("rt.zig");
            if (try rt.objMethod(v, "seq")) |f| return seq(try rt.callObjMethod(f, v, &.{}));
            if (!v.as(value.Record).class.record) return notSeqable(v);
            return recordSeq(v);
        },
        .iter_seq => return v,
        else => return notSeqable(v),
    }
}

fn recordSeq(v: Value) E!Value {
    const r = v.as(value.Record);
    const names = r.class.fields;
    const n = coll.vecCount(names);
    var buf: [64]Value = undefined;
    var items: std.ArrayListUnmanaged(Value) = .initBuffer(&buf);
    var i: u32 = 0;
    while (i < n) : (i += 1) {
        if (items.items.len == items.capacity) break;
        const k = try @import("ns.zig").keyword(.nil, coll.vecNth(names, i).as(value.Symbol).name);
        items.appendAssumeCapacity(try coll.mapEntry(k, r.fields()[i]));
    }
    var s = try arrSeqCopy(items.items);
    if (r.ext != .nil) {
        const ext = try seq(r.ext);
        if (s == .nil) return ext;
        return concat2(s, ext);
    }
    if (s == .nil) s = .nil;
    return s;
}

fn concat2(a: Value, b: Value) E!Value {
    const xs = try toSlice(a);
    var r = b;
    var i = xs.len;
    while (i > 0) {
        i -= 1;
        r = try coll.cons(xs[i], r);
    }
    return r;
}

pub fn first(v: Value) E!Value {
    const s = if (isSeq(v)) v else try seq(v);
    if (s == .nil) return .nil;
    return switch (s.obj().tag) {
        .list => s.as(value.List).first,
        .cons => s.as(value.Cons).first,
        .chunked_cons => blk: {
            const ch = s.as(value.ChunkedCons).chunk.as(value.Chunk);
            break :blk ch.items[ch.off];
        },
        .arr_seq => blk: {
            const a = s.as(value.ArrSeq);
            break :blk a.items[a.i];
        },
        .vec_seq => blk: {
            const a = s.as(value.VecSeq);
            const idx = if (a.rev != 0) a.end - 1 else a.i;
            break :blk coll.vecNth(Value.fromObj(a.vec), idx);
        },
        .str_seq => Value.makeChar(strSeqChar(s.as(value.StrSeq))),
        .range => Value.makeFix(s.as(value.Range).start),
        .lazy_seq => first(try realize(s.as(value.LazySeq))),
        .iter_seq => s.as(value.Cons).first,
        else => unreachable,
    };
}

pub inline fn isSeq(v: Value) bool {
    const t = v.tag() orelse return false;
    return switch (t) {
        .cons, .chunked_cons, .arr_seq, .vec_seq, .str_seq, .range, .lazy_seq => true,
        .list => v.as(value.List).count > 0,
        else => false,
    };
}

pub fn next(v: Value) E!Value {
    const s = if (isSeq(v)) v else try seq(v);
    if (s == .nil) return .nil;
    return switch (s.obj().tag) {
        .list => blk: {
            const l = s.as(value.List);
            break :blk if (l.count <= 1) .nil else l.rest;
        },
        .cons => seq(s.as(value.Cons).more),
        .lazy_seq => next(try realize(s.as(value.LazySeq))),
        else => seq(try more(s)),
    };
}

pub fn rest(v: Value) E!Value {
    const s = if (isSeq(v)) v else try seq(v);
    if (s == .nil) return coll.empty_list;
    if (s.is(.lazy_seq)) {
        const r = try realize(s.as(value.LazySeq));
        if (r == .nil) return coll.empty_list;
        return rest(r);
    }
    return more(s);
}

fn more(s: Value) E!Value {
    switch (s.obj().tag) {
        .list => {
            const l = s.as(value.List);
            return if (l.count <= 1) coll.empty_list else l.rest;
        },
        .cons => {
            const m = s.as(value.Cons).more;
            return if (m == .nil) coll.empty_list else m;
        },
        .chunked_cons => {
            const c = s.as(value.ChunkedCons);
            const ch = c.chunk.as(value.Chunk);
            if (ch.count() > 1) {
                const view = try chunkView(ch, ch.off + 1);
                const r = try heap.alloc(value.ChunkedCons, 0);
                r.* = .{ .h = .{ .tag = .chunked_cons }, .chunk = view, .more = c.more, .meta = .nil };
                return Value.fromObj(r);
            }
            return if (c.more == .nil) coll.empty_list else c.more;
        },
        .arr_seq => {
            const a = s.as(value.ArrSeq);
            if (a.i + 1 >= a.n) return coll.empty_list;
            const r = try heap.alloc(value.ArrSeq, 0);
            r.* = .{ .h = .{ .tag = .arr_seq }, .items = a.items, .i = a.i + 1, .n = a.n, .owner = a.owner, .meta = .nil };
            return Value.fromObj(r);
        },
        .vec_seq => {
            const a = s.as(value.VecSeq);
            if (a.rev != 0) {
                if (a.end <= a.i + 1) return coll.empty_list;
                const r = try heap.alloc(value.VecSeq, 0);
                r.* = .{ .h = .{ .tag = .vec_seq }, .vec = a.vec, .i = a.i, .end = a.end - 1, .rev = 1, .meta = .nil };
                return Value.fromObj(r);
            }
            if (a.i + 1 >= a.end) return coll.empty_list;
            const r = try heap.alloc(value.VecSeq, 0);
            r.* = .{ .h = .{ .tag = .vec_seq }, .vec = a.vec, .i = a.i + 1, .end = a.end, .rev = 0, .meta = .nil };
            return Value.fromObj(r);
        },
        .str_seq => {
            const a = s.as(value.StrSeq);
            if (a.unit + 1 >= a.s.units) return coll.empty_list;
            const b = a.s.bytes();
            const n: u32 = std.unicode.utf8ByteSequenceLength(b[a.byte]) catch 1;
            const r = try heap.alloc(value.StrSeq, 0);
            r.* = .{ .h = .{ .tag = .str_seq }, .s = a.s, .byte = a.byte, .unit = a.unit + 1, .meta = .nil };
            if (n == 4 and a.h.aux == 0) {
                r.h.aux = 1;
            } else {
                r.byte = a.byte + n;
            }
            return Value.fromObj(r);
        },
        .range => {
            const r = s.as(value.Range);
            if (r.count == 1) return coll.empty_list;
            const st = std.math.add(i64, r.start, r.step) catch return coll.empty_list;
            return rangeOf(st, r.step, if (r.count < 0) -1 else r.count - 1);
        },
        else => unreachable,
    }
}

fn strSeqChar(a: *value.StrSeq) u21 {
    const b = a.s.bytes();
    const n = std.unicode.utf8ByteSequenceLength(b[a.byte]) catch return b[a.byte];
    const cp = std.unicode.utf8Decode(b[a.byte .. a.byte + n]) catch return b[a.byte];
    if (cp < 0x10000) return cp;
    const c = cp - 0x10000;
    if (a.h.aux == 0) return @intCast(0xD800 + (c >> 10));
    return @intCast(0xDC00 + (c & 0x3FF));
}

fn chunkView(ch: *value.Chunk, off: u32) E!Value {
    std.debug.assert(off <= ch.end);
    const c = try heap.alloc(value.Chunk, 0);
    c.items = ch.items;
    c.off = off;
    c.end = ch.end;
    return Value.fromObj(c);
}

pub fn isChunked(s: Value) bool {
    const t = s.tag() orelse return false;
    if (t == .vec_seq) return s.as(value.VecSeq).rev == 0;
    return t == .chunked_cons or t == .range;
}

pub fn chunkFirst(s: Value) E!Value {
    switch (s.obj().tag) {
        .chunked_cons => return s.as(value.ChunkedCons).chunk,
        .vec_seq => {
            const a = s.as(value.VecSeq);
            const leaf = coll.vecLeaf(a.vec, a.i);
            const start = a.i & 31;
            const end = @min(leaf.len, start + (a.end - a.i));
            return chunkOf(leaf[start..end]);
        },
        .range => {
            const r = s.as(value.Range);
            const n: usize = if (r.count < 0) chunk_size else @intCast(@min(r.count, chunk_size));
            var buf: [chunk_size]Value = undefined;
            var x = r.start;
            var i: usize = 0;
            while (i < n) : (i += 1) {
                buf[i] = try @import("num.zig").makeLong(x);
                x +%= r.step;
            }
            return chunkOf(buf[0..n]);
        },
        else => unreachable,
    }
}

pub fn chunkRest(s: Value) E!Value {
    switch (s.obj().tag) {
        .chunked_cons => {
            const m = s.as(value.ChunkedCons).more;
            return if (m == .nil) coll.empty_list else m;
        },
        .vec_seq => {
            const a = s.as(value.VecSeq);
            const leaf_end = (a.i | 31) + 1;
            if (leaf_end >= a.end) return coll.empty_list;
            const r = try heap.alloc(value.VecSeq, 0);
            r.* = .{ .h = .{ .tag = .vec_seq }, .vec = a.vec, .i = leaf_end, .end = a.end, .meta = .nil };
            return Value.fromObj(r);
        },
        .range => {
            const r = s.as(value.Range);
            if (r.count >= 0 and r.count <= chunk_size) return coll.empty_list;
            const st = std.math.add(i64, r.start, r.step * chunk_size) catch return coll.empty_list;
            return rangeOf(st, r.step, if (r.count < 0) -1 else r.count - chunk_size);
        },
        else => unreachable,
    }
}

pub fn countSeq(v: Value) E!u64 {
    var n: u64 = 0;
    var s = try seq(v);
    while (s != .nil) {
        switch (s.obj().tag) {
            .list => return n + s.as(value.List).count,
            .arr_seq => {
                const a = s.as(value.ArrSeq);
                return n + (a.n - a.i);
            },
            .vec_seq => {
                const a = s.as(value.VecSeq);
                return n + (a.end - a.i);
            },
            .range => {
                const r = s.as(value.Range);
                if (r.count >= 0) return n + @as(u64, @intCast(r.count));
            },
            .chunked_cons => {
                const ch = s.as(value.ChunkedCons).chunk.as(value.Chunk);
                n += ch.count();
                s = try seq(s.as(value.ChunkedCons).more);
                continue;
            },
            else => {},
        }
        n += 1;
        s = try next(s);
    }
    return n;
}

fn vecSeqSlice(vs: *value.VecSeq) E![]Value {
    std.debug.assert(vs.i <= vs.end and vs.end <= vs.vec.count);
    const len: usize = vs.end - vs.i;
    const p: [*]Value = @ptrCast(@alignCast(try heap.bytes(len * 8 + 8)));
    var i: u32 = vs.i;
    while (i < vs.end) {
        const leaf = coll.vecLeaf(vs.vec, i);
        const from = i & 31;
        const k = @min(leaf.len - from, vs.end - i);
        @memcpy(p[i - vs.i ..][0..k], leaf[from..][0..k]);
        i += @intCast(k);
    }
    if (vs.rev != 0) std.mem.reverse(Value, p[0..len]);
    return p[0..len];
}

pub fn toSlice(v: Value) E![]Value {
    if (v.is(.vector)) {
        const vec = v.as(value.Vector);
        const src = vec.base orelse vec;
        const start = vec.start;
        const end = start + vec.count;
        const p: [*]Value = @ptrCast(@alignCast(try heap.bytes(@as(usize, vec.count) * 8 + 8)));
        var i: u32 = start;
        while (i < end) {
            const leaf = coll.vecLeaf(src, i);
            const from = i & 31;
            const k = @min(leaf.len - from, end - i);
            @memcpy(p[i - start ..][0..k], leaf[from..][0..k]);
            i += @intCast(k);
        }
        return p[0..vec.count];
    }
    if (v.is(.vec_seq)) return vecSeqSlice(v.as(value.VecSeq));
    var cap: usize = 16;
    var p: [*]Value = @ptrCast(@alignCast(try heap.bytes(cap * 8)));
    var n: usize = 0;
    var s = try seq(v);
    if (s != .nil and s.is(.vec_seq)) return vecSeqSlice(s.as(value.VecSeq));
    while (s != .nil) {
        if (s.is(.chunked_cons)) {
            const ch = s.as(value.ChunkedCons).chunk.as(value.Chunk);
            const vals = ch.vals();
            if (n + vals.len > cap) {
                const ncap = @max(cap * 2, n + vals.len);
                const np: [*]Value = @ptrCast(@alignCast(try heap.bytes(ncap * 8)));
                @memcpy(np[0..n], p[0..n]);
                p = np;
                cap = ncap;
            }
            @memcpy(p[n .. n + vals.len], vals);
            @import("gc.zig").writeBarrier(@intFromPtr(p));
            n += vals.len;
            s = try seq(s.as(value.ChunkedCons).more);
            continue;
        }
        if (n == cap) {
            const np: [*]Value = @ptrCast(@alignCast(try heap.bytes(cap * 16)));
            @memcpy(np[0..n], p[0..n]);
            p = np;
            cap *= 2;
        }
        p[n] = try first(s);
        @import("gc.zig").writeBarrier(@intFromPtr(p));
        n += 1;
        s = try next(s);
    }
    return p[0..n];
}
