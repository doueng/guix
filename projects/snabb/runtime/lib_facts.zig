const std = @import("std");
const sys = @import("sys");
const facts = @import("facts");
const fmt = facts.format;
const privacy = facts.privacy;
const ring_mod = facts.ring;
const store_mod = facts.store;
const reader_mod = facts.reader;
const wire_mod = facts.wire;

const value = @import("value.zig");
const heap = @import("heap.zig");
const gc = @import("gc.zig");
const raw = @import("raw.zig");
const err = @import("err.zig");
const num = @import("num.zig");
const str = @import("str.zig");
const ns = @import("ns.zig");
const coll = @import("coll.zig");
const eq = @import("eq.zig");
const eval = @import("eval.zig");
const seq_mod = @import("seq.zig");
const lib_flat = @import("lib_flat.zig");
const Entry = @import("builtins.zig").Entry;
const Value = value.Value;
const E = err.Error;
const gpa = raw.page;

comptime {
    std.debug.assert(@backingInt(value.Tag.long) == fmt.SNABB_TAG_LONG);
    std.debug.assert(@backingInt(value.Tag.double) == fmt.SNABB_TAG_DOUBLE);
    std.debug.assert(@backingInt(value.Tag.string) == fmt.SNABB_TAG_STRING);
    std.debug.assert(value.flag_hashed == fmt.SNABB_FLAG_HASHED);
    std.debug.assert(@sizeOf(value.Obj) == @sizeOf(fmt.SnabbObj));
    std.debug.assert(@sizeOf(value.Long) == @sizeOf(fmt.SnabbLong));
    std.debug.assert(@sizeOf(value.Double) == @sizeOf(fmt.SnabbDouble));
    std.debug.assert(@sizeOf(value.Str) == @sizeOf(fmt.SnabbStr));
    std.debug.assert(@offsetOf(value.Str, "len") == @offsetOf(fmt.SnabbStr, "len"));
    std.debug.assert(@offsetOf(value.Str, "units") == @offsetOf(fmt.SnabbStr, "units"));
    std.debug.assert(value.Value.nil.bits() == fmt.SNABB_NIL);
    std.debug.assert(value.Value.false.bits() == fmt.SNABB_FALSE);
    std.debug.assert(value.Value.true.bits() == fmt.SNABB_TRUE);
}

const MAX_HANDLES: usize = 64;
const MAX_RINGS: usize = 32;

const ReaderHandle = struct {
    in_use: bool = false,
    rd: reader_mod.StoreReader = undefined,
};

const reader_fs: facts.fs.Fs = .{ .ctx = null, .vt = &reader_vt };
const reader_vt: facts.fs.Fs.VTable = blk: {
    var vt = facts.fs.real.vt.*;
    vt.unmap = retireSegment;
    break :blk vt;
};

fn retireSegment(_: ?*anyopaque, mem: []align(facts.fs.PAGE_SIZE) u8) void {
    gc.retireMapping(mem);
}

var handles: [MAX_HANDLES]ReaderHandle = @splat(.{});
var default_handle_id: ?usize = null;

const RingHandle = struct {
    in_use: bool = false,
    ring: ring_mod.SpscRing = undefined,
};
var ring_handles: [MAX_RINGS]RingHandle = @splat(.{});

fn oom() E {
    return err.throwf(.OutOfMemoryError, "snabb.facts: out of memory", .{});
}

fn allocHandle(dir: []const u8) E!usize {
    for (&handles, 0..) |*h, i| {
        if (!h.in_use) {
            h.rd = reader_mod.StoreReader.openFs(gpa.stdAlloc(), dir, reader_fs) catch |e|
                return err.throwf(.IOException, "snabb.facts/open {s}: {s}", .{ dir, @errorName(e) });
            h.in_use = true;
            return i;
        }
    }
    return err.throwf(.IllegalStateException, "snabb.facts: too many open handles", .{});
}

fn closeHandle(h: *ReaderHandle) void {
    h.rd.close();
    @memset(std.mem.asBytes(&h.rd), 0);
    h.in_use = false;
}

fn getHandle(v: Value) E!*ReaderHandle {
    const id_i = try num.toLong(v);
    if (id_i < 0 or id_i >= MAX_HANDLES) return err.throwf(.IllegalArgumentException, "snabb.facts: invalid handle", .{});
    const h = &handles[@intCast(id_i)];
    if (!h.in_use) return err.throwf(.IllegalStateException, "snabb.facts: handle closed", .{});
    return h;
}

fn getDefaultHandle() E!*ReaderHandle {
    if (default_handle_id) |id| {
        if (handles[id].in_use) {
            handles[id].rd.refresh() catch {};
            return &handles[id];
        }
        default_handle_id = null;
    }
    var dir_buf: [sys.max_path_bytes]u8 = undefined;
    const dir = wire_mod.defaultStateDir(&dir_buf) catch return err.throwf(.IOException, "snabb.facts: state dir path too long", .{});
    const id = try allocHandle(dir);
    default_handle_id = id;
    return &handles[id];
}

fn kwParts(v: Value) E!struct { ns: []const u8, name: []const u8 } {
    if (!v.is(.keyword)) return err.throwf(.IllegalArgumentException, "snabb.facts: expected keyword", .{});
    const sym = v.as(value.Keyword).sym;
    const ns_s: []const u8 = if (sym.ns == .nil) "" else sym.ns.as(value.Str).bytes();
    const name_s: []const u8 = sym.name.as(value.Str).bytes();
    return .{ .ns = ns_s, .name = name_s };
}

fn makeKw(ns_s: []const u8, name_s: []const u8) E!Value {
    const s = try ns.intern(if (ns_s.len == 0) null else ns_s, name_s);
    return ns.keywordSym(s);
}

fn makeEntityVal(eid: u64) E!Value {
    const signed: i64 = @bitCast(eid);
    return num.makeLong(signed);
}

fn entityArg(v: Value) E!u64 {
    const signed = try num.toLong(v);
    return @bitCast(signed);
}

fn resolvedValToSnabb(h: *ReaderHandle, rd: reader_mod.ResolvedDatom) E!Value {
    _ = h;
    const d = rd.datom;
    return switch (d.val_kind) {
        .snabb_imm => Value.from(d.val_raw),
        .f64_inline => num.makeDouble(@bitCast(d.val_raw)),
        .entity_ref => makeEntityVal(d.val_raw),
        .kw_id => blk: {
            const an = rd.seg.attrName(@intCast(d.val_raw)) orelse break :blk .nil;
            break :blk try makeKw(an.ns, an.name);
        },
        .snabb_leaf => blk: {
            const ptr = rd.leafPtr() orelse break :blk .nil;
            break :blk Value.from(@intFromPtr(ptr));
        },
        .flat_blob => blk: {
            const blob = rd.flatBlob() orelse break :blk .nil;
            break :blk try lib_flat.decodeToHeap(blob);
        },
    };
}

fn resolvedToMap(h: *ReaderHandle, rd: reader_mod.ResolvedDatom) E!Value {
    const an = rd.attrName() orelse reader_mod.AttrName{ .ns = "", .name = "unknown" };
    const k_e = try makeKw("", "e");
    const k_a = try makeKw("", "a");
    const k_v = try makeKw("", "v");
    const k_t = try makeKw("", "t");
    const k_tx = try makeKw("", "tx");
    const k_op = try makeKw("", "op");
    const k_p = try makeKw("", "producer");

    const op_kw = switch (rd.datom.op) {
        .assert => try makeKw("", "assert"),
        .retract => try makeKw("", "retract"),
        .keyframe => try makeKw("", "keyframe"),
        .tombstone => try makeKw("", "tombstone"),
    };

    const kvs = [_]Value{
        k_e,  try makeEntityVal(rd.datom.entity),
        k_a,  try makeKw(an.ns, an.name),
        k_v,  try resolvedValToSnabb(h, rd),
        k_t,  try num.makeLong(rd.datom.tx_ns),
        k_tx, try num.makeLong(@intCast(rd.datom.tx_seq)),
        k_op, op_kw,
        k_p,  Value.makeFix(@intCast(rd.datom.producer)),
    };
    return coll.mapFromKvs(&kvs, false);
}

fn parseDurationNs(v: Value) E!i64 {
    if (num.isNumber(v)) return num.toLong(v);
    if (!v.is(.string)) return err.throwf(.IllegalArgumentException, "snabb.facts: duration must be int ns or string like \"2h\"", .{});
    const s = str.bytesOf(v);
    if (s.len < 2) return err.throwf(.IllegalArgumentException, "snabb.facts: bad duration {s}", .{s});
    var mult: i64 = 1;
    var digits: []const u8 = s;
    if (std.mem.endsWith(u8, s, "ms")) {
        mult = std.time.ns_per_ms;
        digits = s[0 .. s.len - 2];
    } else if (std.mem.endsWith(u8, s, "us")) {
        mult = std.time.ns_per_us;
        digits = s[0 .. s.len - 2];
    } else if (std.mem.endsWith(u8, s, "ns")) {
        mult = 1;
        digits = s[0 .. s.len - 2];
    } else if (std.mem.endsWith(u8, s, "s")) {
        mult = std.time.ns_per_s;
        digits = s[0 .. s.len - 1];
    } else if (std.mem.endsWith(u8, s, "m")) {
        mult = 60 * std.time.ns_per_s;
        digits = s[0 .. s.len - 1];
    } else if (std.mem.endsWith(u8, s, "h")) {
        mult = 3600 * std.time.ns_per_s;
        digits = s[0 .. s.len - 1];
    } else if (std.mem.endsWith(u8, s, "d")) {
        mult = 86400 * std.time.ns_per_s;
        digits = s[0 .. s.len - 1];
    } else {
        return err.throwf(.IllegalArgumentException, "snabb.facts: bad duration unit {s}", .{s});
    }
    const n = std.fmt.parseInt(i64, digits, 10) catch
        return err.throwf(.IllegalArgumentException, "snabb.facts: bad duration {s}", .{s});
    return n * mult;
}

fn snabbValToKey(v: Value) E!u64 {
    if (v.isFix()) return fmt.valKeySigned(v.fix());
    if (v.is(.long)) return fmt.valKeySigned(v.as(value.Long).v);
    if (v.is(.double)) return fmt.valKeyFloat(v.as(value.Double).v);
    if (v.is(.string)) return fmt.valKeyBytes(str.bytesOf(v));
    if (v == .true) return fmt.SNABB_TRUE;
    if (v == .false) return fmt.SNABB_FALSE;
    if (v == .nil) return fmt.SNABB_NIL;
    return err.throwf(.IllegalArgumentException, "snabb.facts: unsupported range key type", .{});
}

fn isLogicVar(v: Value) bool {
    if (!v.is(.symbol)) return false;
    const s = v.as(value.Symbol);
    if (s.ns != .nil) return false;
    const name = s.name.as(value.Str).bytes();
    return name.len >= 2 and name[0] == '?';
}

const MAX_VARS = 32;

const VarTable = struct {
    names: [MAX_VARS][]const u8 = undefined,
    count: usize = 0,

    fn intern(self: *VarTable, name: []const u8) E!usize {
        for (self.names[0..self.count], 0..) |n, i| {
            if (std.mem.eql(u8, n, name)) return i;
        }
        if (self.count >= MAX_VARS) return err.throwf(.IllegalArgumentException, "snabb.facts/q: too many logic vars (max 32)", .{});
        const idx = self.count;
        self.names[idx] = name;
        self.count += 1;
        return idx;
    }

    fn find(self: *const VarTable, name: []const u8) ?usize {
        for (self.names[0..self.count], 0..) |n, i| {
            if (std.mem.eql(u8, n, name)) return i;
        }
        return null;
    }
};

const BindingRow = struct {
    vals: [MAX_VARS]Value = @splat(.unbound),
    bound_mask: u32 = 0,
    opt_src: u32 = 0,

    inline fn isBound(self: *const BindingRow, idx: usize) bool {
        return (self.bound_mask & (@as(u32, 1) << @intCast(idx))) != 0;
    }

    inline fn set(self: *BindingRow, idx: usize, v: Value) void {
        self.vals[idx] = v;
        self.bound_mask |= @as(u32, 1) << @intCast(idx);
    }

    inline fn get(self: *const BindingRow, idx: usize) ?Value {
        if (!self.isBound(idx)) return null;
        return self.vals[idx];
    }
};

const Term = union(enum) {
    wildcard,
    var_idx: usize,
    constant: Value,
};

const PredOp = enum { gt, lt, ge, le, eq_op, ne_op };

const PatternClause = struct {
    e: Term,
    attr_ns: ?[]const u8,
    attr_name: ?[]const u8,
    a_var: ?usize,
    v: Term,
    t: Term,
};

const PredClause = struct {
    op: PredOp,
    lhs: Term,
    rhs: Term,
};

const NearClause = struct {
    t1: Term,
    t2: Term,
    window_ns: i64,
};

const Clause = union(enum) {
    pattern: PatternClause,
    pred: PredClause,
    near: NearClause,
    optional: []Clause,
};

fn parseTerm(vt: *VarTable, v: Value) E!Term {
    if (v.is(.symbol)) {
        const s = v.as(value.Symbol);
        if (s.ns == .nil) {
            const name = s.name.as(value.Str).bytes();
            if (std.mem.eql(u8, name, "_")) return .wildcard;
            if (name.len >= 2 and name[0] == '?') {
                return .{ .var_idx = try vt.intern(name) };
            }
        }
    }
    return .{ .constant = v };
}

fn parseClauseList(vt: *VarTable, vec_v: Value) E![]Clause {
    if (!vec_v.is(.vector)) return err.throwf(.IllegalArgumentException, "snabb.facts/q: :where must be a vector", .{});
    const n = coll.vecCount(vec_v);
    const out = try heap.slice(Clause, n);
    for (0..n) |i| {
        const c = coll.vecNth(vec_v, @intCast(i));
        out[i] = try parseClause(vt, c);
        gc.writeBarrier(@intFromPtr(out.ptr));
    }
    return out;
}

fn listItems(form: Value, buf: []Value) []Value {
    var len: usize = 0;
    var cur = form;
    while (cur != .nil and len < buf.len) {
        if (cur.is(.list)) {
            const l = cur.as(value.List);
            if (l.count == 0) break;
            buf[len] = l.first;
            cur = l.rest;
        } else if (cur.is(.cons)) {
            const co = cur.as(value.Cons);
            buf[len] = co.first;
            cur = co.more;
        } else break;
        len += 1;
    }
    return buf[0..len];
}

fn parseClause(vt: *VarTable, c: Value) E!Clause {
    if (!c.is(.vector)) return err.throwf(.IllegalArgumentException, "snabb.facts/q: clause must be a vector", .{});
    const n = coll.vecCount(c);
    if (n == 0) return err.throwf(.IllegalArgumentException, "snabb.facts/q: empty clause", .{});
    const first = coll.vecNth(c, 0);

    if (first.is(.list) or first.is(.cons)) {
        var buf: [16]Value = undefined;
        const items = listItems(first, &buf);
        const len = items.len;
        if (len == 0 or !items[0].is(.symbol)) return err.throwf(.IllegalArgumentException, "snabb.facts/q: bad expression clause", .{});
        const op_name = items[0].as(value.Symbol).name.as(value.Str).bytes();

        if (std.mem.eql(u8, op_name, "optional")) {
            const sub = try heap.slice(Clause, len - 1);
            for (1..len) |si| {
                sub[si - 1] = try parseClause(vt, items[si]);
                gc.writeBarrier(@intFromPtr(sub.ptr));
            }
            return .{ .optional = sub };
        }
        if (std.mem.eql(u8, op_name, "near?")) {
            if (len != 4) return err.throwf(.IllegalArgumentException, "snabb.facts/q: near? takes 3 args (t1 t2 window-ms)", .{});
            const win_ms = try num.toLong(items[3]);
            return .{ .near = .{
                .t1 = try parseTerm(vt, items[1]),
                .t2 = try parseTerm(vt, items[2]),
                .window_ns = win_ms * std.time.ns_per_ms,
            } };
        }
        if (len != 3) return err.throwf(.IllegalArgumentException, "snabb.facts/q: predicate {s} takes 2 args", .{op_name});
        const pop: PredOp = if (std.mem.eql(u8, op_name, ">"))
            .gt
        else if (std.mem.eql(u8, op_name, "<"))
            .lt
        else if (std.mem.eql(u8, op_name, ">="))
            .ge
        else if (std.mem.eql(u8, op_name, "<="))
            .le
        else if (std.mem.eql(u8, op_name, "="))
            .eq_op
        else if (std.mem.eql(u8, op_name, "not=") or std.mem.eql(u8, op_name, "!="))
            .ne_op
        else
            return err.throwf(.IllegalArgumentException, "snabb.facts/q: unsupported predicate {s}", .{op_name});
        return .{ .pred = .{
            .op = pop,
            .lhs = try parseTerm(vt, items[1]),
            .rhs = try parseTerm(vt, items[2]),
        } };
    }

    if (n < 3 or n > 4) return err.throwf(.IllegalArgumentException, "snabb.facts/q: pattern clause expects 3 or 4 elements", .{});
    const e_term = try parseTerm(vt, first);
    const a_val = coll.vecNth(c, 1);
    var attr_ns: ?[]const u8 = null;
    var attr_name: ?[]const u8 = null;
    var a_var: ?usize = null;
    if (a_val.is(.keyword)) {
        const kp = try kwParts(a_val);
        attr_ns = kp.ns;
        attr_name = kp.name;
    } else if (isLogicVar(a_val)) {
        a_var = try vt.intern(a_val.as(value.Symbol).name.as(value.Str).bytes());
    } else {
        return err.throwf(.IllegalArgumentException, "snabb.facts/q: attribute must be keyword or ?var", .{});
    }
    const v_term = try parseTerm(vt, coll.vecNth(c, 2));
    const t_term: Term = if (n == 4) try parseTerm(vt, coll.vecNth(c, 3)) else .wildcard;
    return .{ .pattern = .{
        .e = e_term,
        .attr_ns = attr_ns,
        .attr_name = attr_name,
        .a_var = a_var,
        .v = v_term,
        .t = t_term,
    } };
}

fn evalTerm(row: *const BindingRow, t: Term) ?Value {
    return switch (t) {
        .wildcard => null,
        .var_idx => |i| row.get(i),
        .constant => |v| v,
    };
}

fn unifyTerm(row: *BindingRow, t: Term, val: Value) E!bool {
    switch (t) {
        .wildcard => return true,
        .constant => |c| return eq.equiv(c, val),
        .var_idx => |i| {
            if (row.get(i)) |existing| {
                return eq.equiv(existing, val);
            }
            row.set(i, val);
            return true;
        },
    }
}

fn evalPred(row: *const BindingRow, p: PredClause) E!bool {
    const lv = evalTerm(row, p.lhs) orelse return false;
    const rv = evalTerm(row, p.rhs) orelse return false;
    switch (p.op) {
        .eq_op => return eq.equiv(lv, rv),
        .ne_op => return !(try eq.equiv(lv, rv)),
        .gt, .lt, .ge, .le => {
            if (num.isNumber(lv) and num.isNumber(rv)) {
                const a = try num.toDouble(lv);
                const b = try num.toDouble(rv);
                return switch (p.op) {
                    .gt => a > b,
                    .lt => a < b,
                    .ge => a >= b,
                    .le => a <= b,
                    else => unreachable,
                };
            }
            if (lv.is(.string) and rv.is(.string)) {
                const cmp = std.mem.order(u8, str.bytesOf(lv), str.bytesOf(rv));
                return switch (p.op) {
                    .gt => cmp == .gt,
                    .lt => cmp == .lt,
                    .ge => cmp != .lt,
                    .le => cmp != .gt,
                    else => unreachable,
                };
            }
            return false;
        },
    }
}

const RowList = heap.List(BindingRow);

const JoinMode = enum { auto, hash, nested };

const EvalCtx = struct {
    h: *ReaderHandle,
    since_ns: i64,
    until_ns: i64,
    as_of_ns: ?i64,
    join: JoinMode = .auto,
};

const Window = struct { since: i64, until: i64 };

const KeyRange = struct { lo: u64 = 0, hi: u64 = std.math.maxInt(u64) };

fn equalKeys(v: Value) ?KeyRange {
    if (v.is(.double)) {
        const d = v.as(value.Double).v;
        if (d == 0) return .{ .lo = fmt.valKeyFloat(-0.0), .hi = fmt.valKeyFloat(0.0) };
        return .{ .lo = fmt.valKeyFloat(d), .hi = fmt.valKeyFloat(d) };
    }
    const k: u64 = if (v.isFix())
        fmt.valKeySigned(v.fix())
    else if (v.is(.long))
        fmt.valKeySigned(v.as(value.Long).v)
    else if (v.is(.string))
        fmt.valKeyBytes(str.bytesOf(v))
    else if (v == .true or v == .false or v == .nil)
        v.bits()
    else
        return null;
    return .{ .lo = k, .hi = k };
}

fn predKeys(op: PredOp, c: Value) E!?KeyRange {
    if (!(c.isFix() or c.is(.long) or c.is(.double))) return null;
    if (op == .ne_op) return null;
    if (op == .eq_op) return equalKeys(c);
    const d = try num.toDouble(c);
    if (!(@abs(d) < 1 << 53)) return null;
    return switch (op) {
        .gt, .ge => .{ .lo = @min(fmt.valKeySigned(@intFromFloat(@floor(d))), fmt.valKeyFloat(if (d == 0) -0.0 else d)) },
        .lt, .le => .{ .hi = @max(fmt.valKeySigned(@intFromFloat(@ceil(d))), fmt.valKeyFloat(if (d == 0) 0.0 else d)) },
        .eq_op, .ne_op => unreachable,
    };
}

const Pos = enum { e, a, v, t };
const positions = [_]Pos{ .e, .a, .v, .t };

fn patTerm(pat: *const PatternClause, pos: Pos) Term {
    return switch (pos) {
        .e => pat.e,
        .a => if (pat.a_var) |av| .{ .var_idx = av } else .wildcard,
        .v => pat.v,
        .t => pat.t,
    };
}

const ScannedDatom = struct {
    h: *ReaderHandle,
    rd: reader_mod.ResolvedDatom,
    terms: [positions.len]?Value = @splat(null),

    fn term(self: *ScannedDatom, pos: Pos) E!?Value {
        const i = @backingInt(pos);
        if (self.terms[i]) |v| return v;
        const v: Value = switch (pos) {
            .e => try makeEntityVal(self.rd.datom.entity),
            .a => blk: {
                const an = self.rd.attrName() orelse return null;
                break :blk try makeKw(an.ns, an.name);
            },
            .v => try resolvedValToSnabb(self.h, self.rd),
            .t => try num.makeLong(self.rd.datom.tx_ns),
        };
        self.terms[i] = v;
        return v;
    }

    fn unify(self: *ScannedDatom, pat: *const PatternClause, row: *BindingRow) E!bool {
        for (positions) |pos| {
            const t = patTerm(pat, pos);
            if (t == .wildcard) continue;
            const v = (try self.term(pos)) orelse return false;
            if (!try unifyTerm(row, t, v)) return false;
        }
        return true;
    }
};

const PatternScan = struct {
    ectx: *EvalCtx,
    pat: PatternClause,
    near: ?struct { other: Term, win_ns: i64 } = null,
    pred_keys: ?KeyRange = null,

    fn init(ectx: *EvalCtx, pat: PatternClause, next: ?Clause) E!PatternScan {
        var self: PatternScan = .{ .ectx = ectx, .pat = pat };
        switch (next orelse return self) {
            .near => |nc| if (pat.t == .var_idx) {
                const tv = pat.t.var_idx;
                if (nc.t1 == .var_idx and nc.t1.var_idx == tv) {
                    self.near = .{ .other = nc.t2, .win_ns = nc.window_ns };
                } else if (nc.t2 == .var_idx and nc.t2.var_idx == tv) {
                    self.near = .{ .other = nc.t1, .win_ns = nc.window_ns };
                }
            },
            .pred => |pr| if (pat.v == .var_idx and pr.lhs == .var_idx and pr.lhs.var_idx == pat.v.var_idx and pr.rhs == .constant) {
                self.pred_keys = try predKeys(pr.op, pr.rhs.constant);
            },
            else => {},
        }
        return self;
    }

    fn window(self: *const PatternScan, row: *const BindingRow) E!Window {
        var w: Window = .{ .since = self.ectx.since_ns, .until = self.ectx.until_ns };
        if (self.near) |nw| if (evalTerm(row, nw.other)) |other| {
            const center = try num.toLong(other);
            w.since = @max(w.since, center -| nw.win_ns);
            w.until = @min(w.until, center +| nw.win_ns);
        };
        return w;
    }

    fn attrKnown(self: *const PatternScan) bool {
        return self.pat.attr_ns != null and self.pat.attr_name != null;
    }

    fn scan(self: *const PatternScan, e: ?Value, v: ?Value, w: Window, ctx: anytype, comptime cb: fn (@TypeOf(ctx), reader_mod.ResolvedDatom) bool) E!void {
        const rd = &self.ectx.h.rd;
        const pat = &self.pat;
        const until = self.ectx.as_of_ns orelse w.until;
        if (e) |ev| return rd.scanEntity(try entityArg(ev), pat.attr_ns, pat.attr_name, until, ctx, cb);
        if (self.attrKnown()) {
            const by_value = if (v) |vv| equalKeys(vv) else null;
            if (by_value orelse self.pred_keys) |r|
                return rd.scanAvet(pat.attr_ns.?, pat.attr_name.?, r.lo, r.hi, w.since, until, ctx, cb);
        }
        rd.scanTimeRange(w.since, until, pat.attr_ns, pat.attr_name, ctx, cb);
    }
};

fn isAssertedIn(d: fmt.Datom, w: Window) bool {
    return d.op != .retract and d.op != .tombstone and d.tx_ns >= w.since and d.tx_ns <= w.until;
}

fn nestedJoin(ps: *const PatternScan, rows: *RowList) E!void {
    var arena = raw.Arena.init(gpa);
    defer arena.deinit();
    var latest: std.AutoHashMapUnmanaged(u64, ?reader_mod.ResolvedDatom) = .{};

    var next_rows: RowList = .{};
    const Ctx = struct {
        ps: *const PatternScan,
        row: *const BindingRow,
        w: Window,
        out: *RowList,
        failed: ?E = null,

        fn onDatom(self: *@This(), rd: reader_mod.ResolvedDatom) bool {
            self.add(rd) catch |e| {
                self.failed = e;
                return false;
            };
            return true;
        }

        fn add(self: *@This(), rd: reader_mod.ResolvedDatom) E!void {
            if (!isAssertedIn(rd.datom, self.w)) return;
            var d: ScannedDatom = .{ .h = self.ps.ectx.h, .rd = rd };
            var row = self.row.*;
            if (try d.unify(&self.ps.pat, &row)) try self.out.append(row);
        }
    };

    for (rows.items()) |*row| {
        const e = evalTerm(row, ps.pat.e);
        if (ps.ectx.as_of_ns) |as_of| if (e != null and ps.attrKnown()) {
            const eid = try entityArg(e.?);
            const slot = latest.getOrPut(arena.allocator().stdAlloc(), eid) catch return oom();
            if (!slot.found_existing)
                slot.value_ptr.* = ps.ectx.h.rd.latestAttrAsOf(eid, ps.pat.attr_ns.?, ps.pat.attr_name.?, as_of);
            if (slot.value_ptr.*) |rd| {
                var d: ScannedDatom = .{ .h = ps.ectx.h, .rd = rd };
                var out = row.*;
                if (try d.unify(&ps.pat, &out)) try next_rows.append(out);
            }
            continue;
        };
        var ctx: Ctx = .{ .ps = ps, .row = row, .w = try ps.window(row), .out = &next_rows };
        try ps.scan(e, evalTerm(row, ps.pat.v), ctx.w, &ctx, Ctx.onDatom);
        if (ctx.failed) |fe| return fe;
    }
    rows.* = next_rows;
}

const Tombstones = struct {
    rd: *const reader_mod.StoreReader,
    alloc: std.mem.Allocator,
    hot: std.AutoHashMapUnmanaged(u64, i64) = .{},
    first: std.AutoHashMapUnmanaged(u64, i64) = .{},

    const never = std.math.maxInt(i64);

    fn init(rd: *const reader_mod.StoreReader, alloc: std.mem.Allocator) E!Tombstones {
        var self: Tombstones = .{ .rd = rd, .alloc = alloc };
        var ctx: struct {
            t: *Tombstones,
            failed: bool = false,
            fn add(c: *@This(), entity: u64, tx_ns: i64) bool {
                const slot = c.t.hot.getOrPut(c.t.alloc, entity) catch {
                    c.failed = true;
                    return false;
                };
                slot.value_ptr.* = if (slot.found_existing) @min(slot.value_ptr.*, tx_ns) else tx_ns;
                return true;
            }
        } = .{ .t = &self };
        if (rd.hot) |*h| h.scanTombstones(&ctx, @TypeOf(ctx).add);
        return if (ctx.failed) oom() else self;
    }

    fn hides(self: *Tombstones, entity: u64, until: i64) E!bool {
        const slot = self.first.getOrPut(self.alloc, entity) catch return oom();
        if (!slot.found_existing) {
            var t = self.hot.get(entity) orelse never;
            for (self.rd.sealed.items) |*s| {
                if ((s.hdr.flags & fmt.SEG_FLAG_TOMBSTONE_TRACKED) != 0 and
                    (s.hdr.flags & fmt.SEG_FLAG_HAS_TOMBSTONES) == 0) continue;
                if (!fmt.bloomMayContain(fmt.segmentBloom(s.hdr), entity)) continue;
                const eavt = s.eavtSlice();
                var i = s.eavtLowerBound(entity, null);
                while (i < eavt.len and eavt[i].entity == entity) : (i += 1) {
                    if (s.tlog.opAt(eavt[i].datom_idx) == .tombstone) t = @min(t, eavt[i].tx_ns);
                }
            }
            slot.value_ptr.* = t;
        }
        return slot.value_ptr.* != never and slot.value_ptr.* <= until;
    }
};

fn joinKeys(pat: *const PatternClause, bound_in_all: u32, buf: *[positions.len]Pos) []const Pos {
    var n: usize = 0;
    for (positions) |pos| switch (patTerm(pat, pos)) {
        .var_idx => |i| if (bound_in_all & (@as(u32, 1) << @intCast(i)) != 0) {
            buf[n] = pos;
            n += 1;
        },
        else => {},
    };
    return buf[0..n];
}

fn hashJoinPays(ps: *const PatternScan, rows: []const BindingRow, keys: []const Pos, bound_in_some: u32) bool {
    if (keys.len == 0 or ps.ectx.join == .nested) return false;
    const pat = &ps.pat;
    const e_const = pat.e == .constant;
    const e_key = std.mem.indexOfScalar(Pos, keys, .e) != null;
    if (pat.e == .var_idx and !e_key and bound_in_some & (@as(u32, 1) << @intCast(pat.e.var_idx)) != 0) return false;
    if (ps.ectx.as_of_ns != null and (e_const or e_key) and ps.attrKnown()) return false;
    if (e_const and ps.near != null) return false;
    if (ps.ectx.join == .hash) return true;
    if (rows.len < 2) return false;

    const rd = &ps.ectx.h.rd;
    const until = ps.ectx.as_of_ns orelse ps.ectx.until_ns;
    const hot: u64 = if (rd.hot) |*h| h.watermark().datom_count else 0;
    var full = hot;
    for (rd.sealed.items) |*s| {
        if (s.hdr.max_tx_ns >= ps.ectx.since_ns and s.hdr.min_tx_ns <= until) full += s.hdr.datom_count;
    }
    const v_indexed = ps.attrKnown() and
        if (evalTerm(&rows[0], pat.v)) |v| equalKeys(v) != null else ps.pred_keys != null;
    const search = hot + 32 * @as(u64, rd.sealed.items.len) + 1;
    const lookup = if (e_const or e_key or v_indexed) search else full;
    const one_scan = if (e_const or (pat.v == .constant and v_indexed)) search else full;
    return lookup *| rows.len >= one_scan;
}

fn hashJoin(ps: *const PatternScan, keys: []const Pos, rows: *RowList) E!void {
    const none = std.math.maxInt(u32);
    var arena = raw.Arena.init(gpa);
    defer arena.deinit();
    const alloc = arena.allocator();

    const n = rows.len;
    const buckets = alloc.alloc(u32, std.math.ceilPowerOfTwo(usize, n * 2) catch return oom()) catch return oom();
    @memset(buckets, none);
    const chain = alloc.alloc(u32, n) catch return oom();
    const hashes = alloc.alloc(u32, n) catch return oom();
    const windows = alloc.alloc(Window, n) catch return oom();
    var all: Window = .{ .since = std.math.maxInt(i64), .until = std.math.minInt(i64) };
    for (rows.items(), 0..) |*row, i| {
        var h: u32 = 0;
        for (keys) |pos| {
            const v = evalTerm(row, patTerm(&ps.pat, pos)).?;
            if (pos == .e) _ = try entityArg(v);
            h = 31 *% h +% try eq.hasheq(v);
        }
        hashes[i] = h;
        const b = &buckets[h & (buckets.len - 1)];
        chain[i] = b.*;
        b.* = @intCast(i);
        windows[i] = try ps.window(row);
        all.since = @min(all.since, windows[i].since);
        all.until = @max(all.until, windows[i].until);
    }

    var found: RowList = .{};
    const Ctx = struct {
        ps: *const PatternScan,
        keys: []const Pos,
        rows: []const BindingRow,
        buckets: []const u32,
        chain: []const u32,
        hashes: []const u32,
        windows: []const Window,
        all: Window,
        tombs: ?Tombstones,
        alloc: std.mem.Allocator,
        out: *RowList,
        from: std.ArrayListUnmanaged(u32) = .empty,
        failed: ?E = null,

        fn onDatom(self: *@This(), rd: reader_mod.ResolvedDatom) bool {
            self.probe(rd) catch |e| {
                self.failed = e;
                return false;
            };
            return true;
        }

        fn probe(self: *@This(), rd: reader_mod.ResolvedDatom) E!void {
            if (!isAssertedIn(rd.datom, self.all)) return;
            var d: ScannedDatom = .{ .h = self.ps.ectx.h, .rd = rd };
            var h: u32 = 0;
            for (self.keys) |pos| h = 31 *% h +% try eq.hasheq((try d.term(pos)) orelse return);
            var i = self.buckets[h & (self.buckets.len - 1)];
            while (i != none) : (i = self.chain[i]) {
                if (self.hashes[i] != h or !isAssertedIn(rd.datom, self.windows[i])) continue;
                var row = self.rows[i];
                if (!try d.unify(&self.ps.pat, &row)) continue;
                if (self.tombs) |*t| {
                    if (try t.hides(rd.datom.entity, self.ps.ectx.as_of_ns orelse self.windows[i].until)) continue;
                }
                try self.out.append(row);
                self.from.append(self.alloc, i) catch return oom();
            }
        }
    };
    const e_key = std.mem.indexOfScalar(Pos, keys, .e) != null;
    var ctx: Ctx = .{
        .ps = ps,
        .keys = keys,
        .rows = rows.items(),
        .buckets = buckets,
        .chain = chain,
        .hashes = hashes,
        .windows = windows,
        .all = all,
        .tombs = if (e_key) try Tombstones.init(&ps.ectx.h.rd, alloc.stdAlloc()) else null,
        .alloc = alloc.stdAlloc(),
        .out = &found,
    };
    const no_row: BindingRow = .{};
    try ps.scan(evalTerm(&no_row, ps.pat.e), evalTerm(&no_row, ps.pat.v), all, &ctx, Ctx.onDatom);
    if (ctx.failed) |fe| return fe;

    const ends = alloc.alloc(usize, n) catch return oom();
    @memset(ends, 0);
    for (ctx.from.items) |i| ends[i] += 1;
    var at: usize = 0;
    for (ends) |*slot| {
        const count = slot.*;
        slot.* = at;
        at += count;
    }
    var sorted: RowList = .{};
    try sorted.ensureCapacity(found.len);
    sorted.len = found.len;
    for (found.items(), ctx.from.items) |row, i| {
        sorted.set(ends[i], row);
        ends[i] += 1;
    }
    rows.* = sorted;
}

fn evalPattern(ectx: *EvalCtx, pat: PatternClause, next: ?Clause, rows: *RowList) E!void {
    const ps = try PatternScan.init(ectx, pat, next);
    var in_all: u32 = std.math.maxInt(u32);
    var in_some: u32 = 0;
    for (rows.items()) |*row| {
        in_all &= row.bound_mask;
        in_some |= row.bound_mask;
    }
    var buf: [positions.len]Pos = undefined;
    const keys = joinKeys(&ps.pat, in_all, &buf);
    if (hashJoinPays(&ps, rows.items(), keys, in_some)) return hashJoin(&ps, keys, rows);
    return nestedJoin(&ps, rows);
}

fn termVarMask(t: Term) u32 {
    return switch (t) {
        .var_idx => |i| @as(u32, 1) << @intCast(i),
        else => 0,
    };
}

fn patternVarMask(pat: *const PatternClause) u32 {
    var m = termVarMask(pat.e) | termVarMask(pat.v) | termVarMask(pat.t);
    if (pat.a_var) |ai| m |= @as(u32, 1) << @intCast(ai);
    return m;
}

fn clauseVarMask(cl: Clause) u32 {
    return switch (cl) {
        .pattern => |p| patternVarMask(&p),
        .pred => |p| termVarMask(p.lhs) | termVarMask(p.rhs),
        .near => |n| termVarMask(n.t1) | termVarMask(n.t2),
        .optional => |sub| blk: {
            var m: u32 = 0;
            for (sub) |sc| m |= clauseVarMask(sc);
            break :blk m;
        },
    };
}

fn estimatePatternCost(ectx: *EvalCtx, pat: *const PatternClause, bound: u32) u64 {
    var base: u64 = 100_000;
    if (pat.attr_ns != null and pat.attr_name != null) {
        var total: u64 = 0;
        const rd = &ectx.h.rd;
        for (rd.sealed.items) |*s| {
            if (s.hdr.max_tx_ns < ectx.since_ns) continue;
            if (s.hdr.min_tx_ns > ectx.until_ns) continue;
            if (s.findAttrId(pat.attr_ns.?, pat.attr_name.?)) |aid| {
                if (s.zoneForAttr(aid)) |z| {
                    total += z.count;
                } else {
                    total += s.hdr.datom_count;
                }
            }
        }
        if (rd.hot) |*h| total += @max(@as(u64, 1), h.watermark().datom_count / 8);
        base = @max(@as(u64, 1), total);
    } else {
        base = 10_000_000;
    }

    var cost: u64 = base * 1000;
    const e_const = pat.e == .constant;
    const v_const = pat.v == .constant;
    const e_bound = switch (pat.e) {
        .var_idx => |i| (bound & (@as(u32, 1) << @intCast(i))) != 0,
        else => false,
    };
    const v_bound = switch (pat.v) {
        .var_idx => |i| (bound & (@as(u32, 1) << @intCast(i))) != 0,
        else => false,
    };
    const t_bound = switch (pat.t) {
        .var_idx => |i| (bound & (@as(u32, 1) << @intCast(i))) != 0,
        else => false,
    };

    if (e_const) cost = @max(@as(u64, 1), cost / 10_000) else if (e_bound) cost = @max(@as(u64, 1), cost / 500);
    if (v_const) cost = @max(@as(u64, 1), cost / 1_000) else if (v_bound) cost = @max(@as(u64, 1), cost / 100);
    if (t_bound) cost = @max(@as(u64, 1), cost / 10);

    // Strongly avoid Cartesian products when a connected join exists.
    if (bound != 0 and !e_const and !e_bound and !v_bound and !t_bound) {
        cost = std.math.mul(u64, cost, 1000) catch std.math.maxInt(u64);
    }
    return cost;
}

fn patternEntityVarMask(pat: *const PatternClause) u32 {
    return termVarMask(pat.e);
}

fn patternNonIntVarMask(pat: *const PatternClause) u32 {
    var m = termVarMask(pat.v);
    if (pat.a_var) |av| m |= @as(u32, 1) << @intCast(av);
    return m;
}

fn planSegment(ectx: *EvalCtx, clauses: []const Clause, initial_bound: u32, out_buf: []Clause) u32 {
    if (clauses.len == 0) return initial_bound;
    var used: [64]bool = @splat(false);
    var masks: [64]u32 = undefined;
    var may_be_non_int: u32 = initial_bound;
    for (clauses, 0..) |cl, i| {
        masks[i] = clauseVarMask(cl);
        if (cl == .pattern) may_be_non_int |= patternNonIntVarMask(&cl.pattern);
    }

    // Never reorder across clauses that could throw on a non-numeric entity/near
    // var or that reference a variable unbound at their original position.
    var pinned: [64]bool = @splat(false);
    var orig_bound: u32 = initial_bound;
    for (clauses, 0..) |cl, i| {
        pinned[i] = switch (cl) {
            .pattern => |pat| (patternEntityVarMask(&pat) & may_be_non_int) != 0,
            .pred => (masks[i] & orig_bound) != masks[i],
            .near => ((masks[i] & orig_bound) != masks[i]) or ((masks[i] & may_be_non_int) != 0),
            .optional => true,
        };
        orig_bound |= masks[i];
    }

    var deps: [64]u64 = @splat(0);
    for (0..clauses.len) |j| {
        for (0..j) |i| {
            if (pinned[i] or pinned[j]) {
                deps[j] |= @as(u64, 1) << @intCast(i);
            }
        }
    }

    var bound = initial_bound;
    var done_mask: u64 = 0;
    var out_len: usize = 0;

    while (out_len < clauses.len) {
        // 1. Immediately schedule any ready .pred or .near whose vars are all bound.
        var picked: ?usize = null;
        for (clauses, 0..) |cl, i| {
            if (used[i] or (done_mask & deps[i]) != deps[i]) continue;
            switch (cl) {
                .pred, .near => {
                    if ((masks[i] & bound) == masks[i]) {
                        picked = i;
                        break;
                    }
                },
                else => {},
            }
        }
        // 2. Otherwise pick the lowest-cost remaining .pattern.
        if (picked == null) {
            var best_cost: u64 = std.math.maxInt(u64);
            for (clauses, 0..) |cl, i| {
                if (used[i] or (done_mask & deps[i]) != deps[i]) continue;
                if (cl == .pattern) {
                    const c = estimatePatternCost(ectx, &cl.pattern, bound);
                    if (c < best_cost) {
                        best_cost = c;
                        picked = i;
                    }
                }
            }
        }
        // 3. Fallback: pick first remaining ready clause in original order.
        if (picked == null) {
            for (0..clauses.len) |i| {
                if (!used[i] and (done_mask & deps[i]) == deps[i]) {
                    picked = i;
                    break;
                }
            }
        }
        const idx = picked.?;
        used[idx] = true;
        done_mask |= @as(u64, 1) << @intCast(idx);
        out_buf[out_len] = clauses[idx];
        out_len += 1;
        bound |= masks[idx];
    }
    return bound;
}

fn planClauses(ectx: *EvalCtx, clauses: []const Clause, initial_bound: u32, out_buf: *[64]Clause) []const Clause {
    if (clauses.len <= 1 or clauses.len > 64) return clauses;
    // Left-outer-join (.optional) does not commute with patterns/preds across it;
    // plan each contiguous inner-join segment independently while preserving
    // every .optional as an ordering barrier. Do not add optional's vars to
    // guaranteed `bound` because non-matching rows keep their prior bound_mask.
    var bound = initial_bound;
    var seg_start: usize = 0;
    for (clauses, 0..) |cl, i| {
        if (cl == .optional) {
            if (i > seg_start) {
                bound = planSegment(ectx, clauses[seg_start..i], bound, out_buf[seg_start..i]);
            }
            out_buf[i] = cl;
            seg_start = i + 1;
        }
    }
    if (seg_start < clauses.len) {
        _ = planSegment(ectx, clauses[seg_start..], bound, out_buf[seg_start..clauses.len]);
    }
    return out_buf[0..clauses.len];
}

fn evalClauses(
    ectx: *EvalCtx,
    clauses_in: []const Clause,
    rows: *RowList,
) E!void {
    var plan_buf: [64]Clause = undefined;
    var init_bound: u32 = if (rows.len > 0) rows.items()[0].bound_mask else 0;
    for (rows.items()) |*r| init_bound &= r.bound_mask;
    const clauses = planClauses(ectx, clauses_in, init_bound, &plan_buf);
    for (clauses, 0..) |cl, ci| {
        if (rows.len == 0) return;

        switch (cl) {
            .pred => |p| {
                var kept: usize = 0;
                for (rows.items()) |row| {
                    if (try evalPred(&row, p)) {
                        rows.set(kept, row);
                        kept += 1;
                    }
                }
                rows.shrinkRetainingCapacity(kept);
            },
            .near => |nc| {
                var kept: usize = 0;
                for (rows.items()) |row| {
                    const t1v = evalTerm(&row, nc.t1) orelse continue;
                    const t2v = evalTerm(&row, nc.t2) orelse continue;
                    const t1 = try num.toLong(t1v);
                    const t2 = try num.toLong(t2v);
                    const diff = if (t1 >= t2) t1 - t2 else t2 - t1;
                    if (diff <= nc.window_ns) {
                        rows.set(kept, row);
                        kept += 1;
                    }
                }
                rows.shrinkRetainingCapacity(kept);
            },
            .optional => |sub| {
                if (rows.len <= 1) {
                    var next_rows: RowList = .{};
                    for (rows.items()) |row| {
                        var sub_rows: RowList = .{};
                        try sub_rows.append(row);
                        try evalClauses(ectx, sub, &sub_rows);
                        if (sub_rows.len == 0) {
                            try next_rows.append(row);
                        } else {
                            for (sub_rows.items()) |sr| try next_rows.append(sr);
                        }
                    }
                    rows.* = next_rows;
                } else {
                    // Batched left-outer join: tag each input row with its index so inner
                    // patterns can trigger hashJoin instead of O(N*D) row-by-row nested loops.
                    var arena = raw.Arena.init(gpa);
                    defer arena.deinit();
                    const alloc = arena.allocator();

                    const n = rows.len;
                    const saved_src = alloc.alloc(u32, n) catch return oom();
                    var sub_rows: RowList = .{};
                    try sub_rows.ensureCapacity(n);
                    for (rows.items(), 0..) |row, idx| {
                        saved_src[idx] = row.opt_src;
                        var tagged = row;
                        tagged.opt_src = @intCast(idx);
                        try sub_rows.append(tagged);
                    }
                    try evalClauses(ectx, sub, &sub_rows);

                    const counts = alloc.alloc(u32, n) catch return oom();
                    @memset(counts, 0);
                    for (sub_rows.items()) |*sr| counts[sr.opt_src] += 1;

                    const offsets = alloc.alloc(usize, n) catch return oom();
                    var total: usize = 0;
                    for (counts, 0..) |c, idx| {
                        offsets[idx] = total;
                        total += if (c == 0) 1 else c;
                    }

                    var next_rows: RowList = .{};
                    try next_rows.ensureCapacity(total);
                    next_rows.len = total;
                    for (rows.items(), 0..) |row, idx| {
                        if (counts[idx] == 0) {
                            next_rows.set(offsets[idx], row);
                        }
                    }
                    for (sub_rows.items()) |sr| {
                        const idx = sr.opt_src;
                        var restored = sr;
                        restored.opt_src = saved_src[idx];
                        next_rows.set(offsets[idx], restored);
                        offsets[idx] += 1;
                    }
                    rows.* = next_rows;
                }
            },
            .pattern => |pat| try evalPattern(ectx, pat, if (ci + 1 < clauses.len) clauses[ci + 1] else null, rows),
        }
    }
}

fn openF(args: []Value) E!Value {
    if (args.len > 1) return err.throwf(.ArityException, "Wrong number of args ({d}) passed to: snabb.facts/open", .{args.len});
    var dir_buf: [sys.max_path_bytes]u8 = undefined;
    const dir = if (args.len == 1 and args[0] != .nil) blk: {
        if (!args[0].is(.string)) return err.throwf(.IllegalArgumentException, "snabb.facts/open: dir must be a string", .{});
        break :blk str.bytesOf(args[0]);
    } else wire_mod.defaultStateDir(&dir_buf) catch return err.throwf(.IOException, "snabb.facts/open: state dir path too long", .{});
    const id = try allocHandle(dir);
    return Value.makeFix(@intCast(id));
}

fn closeF(args: []Value) E!Value {
    if (args.len != 1) return err.throwf(.ArityException, "Wrong number of args ({d}) passed to: snabb.facts/close!", .{args.len});
    const h = try getHandle(args[0]);
    closeHandle(h);
    return .true;
}

fn refreshF(args: []Value) E!Value {
    if (args.len > 1) return err.throwf(.ArityException, "Wrong number of args ({d}) passed to: snabb.facts/refresh!", .{args.len});
    const h = if (args.len == 1) try getHandle(args[0]) else try getDefaultHandle();
    h.rd.refresh() catch |e| return err.throwf(.IOException, "snabb.facts/refresh!: {s}", .{@errorName(e)});
    return Value.makeFix(@intCast(h.rd.manifest_gen));
}

fn statsF(args: []Value) E!Value {
    if (args.len > 1) return err.throwf(.ArityException, "Wrong number of args ({d}) passed to: snabb.facts/stats", .{args.len});
    const h = if (args.len == 1) try getHandle(args[0]) else try getDefaultHandle();
    const kvs = [_]Value{
        try makeKw("", "manifest-gen"), Value.makeFix(@intCast(h.rd.manifest_gen)),
        try makeKw("", "sealed-count"), Value.makeFix(@intCast(h.rd.sealed.items.len)),
        try makeKw("", "total-datoms"), try num.makeLong(@intCast(h.rd.totalDatoms())),
        try makeKw("", "mapped-bytes"), try num.makeLong(@intCast(h.rd.totalMappedBytes())),
    };
    return coll.mapFromKvs(&kvs, false);
}

fn entityIdF(args: []Value) E!Value {
    if (args.len != 2) return err.throwf(.ArityException, "Wrong number of args ({d}) passed to: snabb.facts/entity-id", .{args.len});
    const ns_s = if (args[0].is(.string)) str.bytesOf(args[0]) else if (args[0].is(.keyword)) (try kwParts(args[0])).name else return err.throwf(.IllegalArgumentException, "snabb.facts/entity-id: ns must be string or keyword", .{});
    const eid: u64 = if (args[1].is(.string))
        fmt.entityId(ns_s, str.bytesOf(args[1]))
    else if (num.isNumber(args[1]))
        fmt.entityIdInt(ns_s, try num.toLong(args[1]))
    else
        return err.throwf(.IllegalArgumentException, "snabb.facts/entity-id: key must be string or int", .{});
    return makeEntityVal(eid);
}

fn entityF(args: []Value) E!Value {
    if (args.len < 2 or args.len > 3) return err.throwf(.ArityException, "Wrong number of args ({d}) passed to: snabb.facts/entity", .{args.len});
    const h = try getHandle(args[0]);
    const eid = try entityArg(args[1]);
    var attr_ns: ?[]const u8 = null;
    var attr_name: ?[]const u8 = null;
    var as_of: ?i64 = null;
    if (args.len == 3 and coll.isMap(args[2])) {
        const av = try coll.mapGet(args[2], try makeKw("", "attr"), .nil);
        if (av != .nil) {
            const kp = try kwParts(av);
            attr_ns = kp.ns;
            attr_name = kp.name;
        }
        const aov = try coll.mapGet(args[2], try makeKw("", "as-of"), .nil);
        if (aov != .nil) as_of = try num.toLong(aov);
    }

    var out: coll.ValueList = .{};
    const Ctx = struct {
        h: *ReaderHandle,
        out: *coll.ValueList,
        failed: ?E = null,
        fn cb(c: *@This(), rd: reader_mod.ResolvedDatom) bool {
            const m = resolvedToMap(c.h, rd) catch |e| {
                c.failed = e;
                return false;
            };
            c.out.append(m) catch |e| {
                c.failed = e;
                return false;
            };
            return true;
        }
    };
    var ctx = Ctx{ .h = h, .out = &out };
    h.rd.scanEntity(eid, attr_ns, attr_name, as_of, &ctx, Ctx.cb);
    if (ctx.failed) |fe| return fe;
    return coll.vectorFrom(out.items());
}

fn asOfF(args: []Value) E!Value {
    if (args.len < 3 or args.len > 4) return err.throwf(.ArityException, "Wrong number of args ({d}) passed to: snabb.facts/as-of", .{args.len});
    const h = try getHandle(args[0]);
    const eid = try entityArg(args[1]);
    const kp = try kwParts(args[2]);
    const t_ns: i64 = if (args.len == 4 and args[3] != .nil) try num.toLong(args[3]) else std.math.maxInt(i64);
    const res = h.rd.latestAttrAsOf(eid, kp.ns, kp.name, t_ns) orelse return .nil;
    return resolvedValToSnabb(h, res);
}

fn rangeF(args: []Value) E!Value {
    if (args.len < 1 or args.len > 2) return err.throwf(.ArityException, "Wrong number of args ({d}) passed to: snabb.facts/range", .{args.len});
    const h = if (args.len == 2) try getHandle(args[0]) else try getDefaultHandle();
    const opts = if (args.len == 2) args[1] else args[0];
    if (!coll.isMap(opts)) return err.throwf(.IllegalArgumentException, "snabb.facts/range: opts must be a map", .{});

    const now_ns: i64 = @intCast(sys.nanoTimestamp());
    var since_ns: i64 = std.math.minInt(i64);
    var until_ns: i64 = std.math.maxInt(i64);
    var limit: usize = 10000;
    var attr_ns: ?[]const u8 = null;
    var attr_name: ?[]const u8 = null;

    const sv = try coll.mapGet(opts, try makeKw("", "since"), .nil);
    if (sv != .nil) {
        if (sv.is(.string)) since_ns = now_ns - (try parseDurationNs(sv)) else since_ns = try num.toLong(sv);
    }
    const uv = try coll.mapGet(opts, try makeKw("", "until"), .nil);
    if (uv != .nil) until_ns = try num.toLong(uv);
    const lv = try coll.mapGet(opts, try makeKw("", "limit"), .nil);
    if (lv != .nil) limit = @intCast(try num.toLong(lv));
    const av = try coll.mapGet(opts, try makeKw("", "attr"), .nil);
    if (av != .nil) {
        const kp = try kwParts(av);
        attr_ns = kp.ns;
        attr_name = kp.name;
    }

    var out: coll.ValueList = .{};
    const Ctx = struct {
        h: *ReaderHandle,
        out: *coll.ValueList,
        limit: usize,
        failed: ?E = null,
        fn cb(c: *@This(), rd: reader_mod.ResolvedDatom) bool {
            if (c.out.len >= c.limit) return false;
            const m = resolvedToMap(c.h, rd) catch |e| {
                c.failed = e;
                return false;
            };
            c.out.append(m) catch |e| {
                c.failed = e;
                return false;
            };
            return true;
        }
    };
    var ctx = Ctx{ .h = h, .out = &out, .limit = limit };
    h.rd.scanTimeRange(since_ns, until_ns, attr_ns, attr_name, &ctx, Ctx.cb);
    if (ctx.failed) |fe| return fe;
    return coll.vectorFrom(out.items());
}

fn avetRangeF(args: []Value) E!Value {
    if (args.len < 4 or args.len > 5) return err.throwf(.ArityException, "Wrong number of args ({d}) passed to: snabb.facts/avet-range", .{args.len});
    const h = try getHandle(args[0]);
    const kp = try kwParts(args[1]);
    const min_vk: u64 = if (args[2] == .nil) 0 else try snabbValToKey(args[2]);
    const max_vk: u64 = if (args[3] == .nil) std.math.maxInt(u64) else try snabbValToKey(args[3]);
    var since_ns: i64 = std.math.minInt(i64);
    var until_ns: i64 = std.math.maxInt(i64);
    var limit: usize = 10000;
    if (args.len == 5 and coll.isMap(args[4])) {
        const sv = try coll.mapGet(args[4], try makeKw("", "since"), .nil);
        if (sv != .nil) since_ns = try num.toLong(sv);
        const uv = try coll.mapGet(args[4], try makeKw("", "until"), .nil);
        if (uv != .nil) until_ns = try num.toLong(uv);
        const lv = try coll.mapGet(args[4], try makeKw("", "limit"), .nil);
        if (lv != .nil) limit = @intCast(try num.toLong(lv));
    }

    var out: coll.ValueList = .{};
    const Ctx = struct {
        h: *ReaderHandle,
        out: *coll.ValueList,
        limit: usize,
        failed: ?E = null,
        fn cb(c: *@This(), rd: reader_mod.ResolvedDatom) bool {
            if (c.out.len >= c.limit) return false;
            const m = resolvedToMap(c.h, rd) catch |e| {
                c.failed = e;
                return false;
            };
            c.out.append(m) catch |e| {
                c.failed = e;
                return false;
            };
            return true;
        }
    };
    var ctx = Ctx{ .h = h, .out = &out, .limit = limit };
    h.rd.scanAvet(kp.ns, kp.name, min_vk, max_vk, since_ns, until_ns, &ctx, Ctx.cb);
    if (ctx.failed) |fe| return fe;
    return coll.vectorFrom(out.items());
}

const AggOp = reader_mod.AggOp;

const FindItem = struct {
    agg: ?AggOp,
    var_idx: usize,
    key: Value,
};

fn parseFindItem(vt: *VarTable, form: Value) E!FindItem {
    if (isLogicVar(form)) {
        const name = form.as(value.Symbol).name.as(value.Str).bytes();
        return .{ .agg = null, .var_idx = try vt.intern(name), .key = try makeKw("", name[1..]) };
    }
    var buf: [3]Value = undefined;
    const items: []const Value = if (form.is(.list) or form.is(.cons)) listItems(form, &buf) else &.{};
    if (items.len != 2 or !items[0].is(.symbol) or !isLogicVar(items[1]))
        return err.throwf(.IllegalArgumentException, "snabb.facts/q: :find items must be ?vars or (count|min|max|sum ?var)", .{});
    const op_name = items[0].as(value.Symbol).name.as(value.Str).bytes();
    const op = std.meta.stringToEnum(AggOp, op_name) orelse
        return err.throwf(.IllegalArgumentException, "snabb.facts/q: unknown aggregate {s} (count, min, max or sum)", .{op_name});
    const name = items[1].as(value.Symbol).name.as(value.Str).bytes();
    const idx = vt.find(name) orelse
        return err.throwf(.IllegalArgumentException, "snabb.facts/q: {s} is in :find but not in :where", .{name});
    var kbuf: [256]u8 = undefined;
    const key = std.fmt.bufPrint(&kbuf, "{s}-{s}", .{ op_name, name[1..] }) catch
        return err.throwf(.IllegalArgumentException, "snabb.facts/q: variable name too long: {s}", .{name});
    return .{ .agg = op, .var_idx = idx, .key = try makeKw("", key) };
}

const Acc = struct {
    n: u64 = 0,
    best: ?u32 = null,
    ints: i128 = 0,
    floats: f64 = 0,
    any_float: bool = false,

    fn add(self: *Acc, op: AggOp, rows: []const BindingRow, row: u32, var_idx: usize) E!void {
        const v = rows[row].get(var_idx) orelse return;
        if (v == .nil) return;
        self.n += 1;
        switch (op) {
            .count => {},
            .sum => {
                if (!num.isNumber(v)) return num.notNumber(v);
                if (num.isLong(v)) {
                    self.ints += num.longOf(v);
                } else {
                    self.floats += try num.toDouble(v);
                    self.any_float = true;
                }
            },
            .min, .max => {
                const b = self.best orelse {
                    self.best = row;
                    return;
                };
                if (try better(op, v, rows[b].get(var_idx).?)) self.best = row;
            },
        }
    }

    fn better(op: AggOp, v: Value, best: Value) E!bool {
        if (num.isNumber(v) and num.isNumber(best)) {
            if (std.math.isNan(try num.toDouble(best))) return false;
            if (std.math.isNan(try num.toDouble(v))) return true;
            const c = try num.compare(v, best);
            if (c == 0) return @backingInt(num.kind(v)) < @backingInt(num.kind(best));
            return if (op == .min) c < 0 else c > 0;
        }
        const c = try eq.compare(v, best);
        return if (op == .min) c < 0 else c > 0;
    }

    fn result(self: *const Acc, op: AggOp, rows: []const BindingRow, var_idx: usize) E!Value {
        switch (op) {
            .count => return num.makeLong(@intCast(self.n)),
            .min, .max => return if (self.best) |b| rows[b].get(var_idx).? else .nil,
            .sum => {
                if (self.n == 0) return .nil;
                return sumValue(self.ints, self.floats, self.any_float);
            },
        }
    }
};

fn aggregate(find: []const FindItem, rows: []const BindingRow) E!Value {
    const none = std.math.maxInt(u32);
    var arena = raw.Arena.init(gpa);
    defer arena.deinit();
    const alloc = arena.allocator();

    const Group = struct { hash: u32, row: u32, next: u32 };
    var groups: std.ArrayListUnmanaged(Group) = .empty;
    var accs: std.ArrayListUnmanaged(Acc) = .empty;
    const buckets = alloc.alloc(u32, std.math.ceilPowerOfTwo(usize, @max(rows.len, 1)) catch return oom()) catch return oom();
    @memset(buckets, none);

    for (rows, 0..) |*row, ri| {
        var h: u32 = 0;
        for (find) |f| {
            if (f.agg == null) h = 31 *% h +% try eq.hasheq(row.get(f.var_idx) orelse .nil);
        }
        const b = &buckets[h & (buckets.len - 1)];
        var g = b.*;
        while (g != none) : (g = groups.items[g].next) {
            if (groups.items[g].hash == h and try sameGroup(find, row, &rows[groups.items[g].row])) break;
        }
        if (g == none) {
            g = @intCast(groups.items.len);
            groups.append(alloc.stdAlloc(), .{ .hash = h, .row = @intCast(ri), .next = b.* }) catch return oom();
            accs.appendNTimes(alloc.stdAlloc(), .{}, find.len) catch return oom();
            b.* = g;
        }
        for (find, accs.items[g * find.len ..][0..find.len]) |f, *acc| {
            if (f.agg) |op| try acc.add(op, rows, @intCast(ri), f.var_idx);
        }
    }

    var results: coll.ValueList = .{};
    var kvs: [MAX_VARS * 2]Value = undefined;
    for (groups.items, 0..) |g, gi| {
        for (find, accs.items[gi * find.len ..][0..find.len], 0..) |f, *acc, i| {
            kvs[i * 2] = f.key;
            kvs[i * 2 + 1] = if (f.agg) |op| try acc.result(op, rows, f.var_idx) else rows[g.row].get(f.var_idx) orelse .nil;
        }
        try results.append(try coll.mapFromKvs(kvs[0 .. find.len * 2], false));
    }
    return coll.vectorFrom(results.items());
}

/// Answers aggregates of one attribute's values without building rows, or null
/// when only rows can. `:join :nested` always builds them, which leaves tests a
/// second opinion.
fn aggregateColumns(ectx: *const EvalCtx, clauses: []const Clause, find: []const FindItem) E!?Value {
    if (ectx.join == .nested or clauses.len != 1 or clauses[0] != .pattern) return null;
    const pat = &clauses[0].pattern;
    if (pat.attr_ns == null or pat.attr_name == null or pat.v != .var_idx) return null;
    const v = pat.v.var_idx;
    for ([_]Term{ pat.e, pat.t }) |t| switch (t) {
        .wildcard => {},
        .var_idx => |i| if (i == v) return null,
        .constant => return null,
    };
    if (pat.e == .var_idx and pat.t == .var_idx and pat.e.var_idx == pat.t.var_idx) return null;
    for (find) |f| if (f.agg == null or f.var_idx != v) return null;

    const until = @min(ectx.as_of_ns orelse ectx.until_ns, ectx.until_ns);
    var kvs: [MAX_VARS * 2]Value = undefined;
    for (find, 0..) |f, i| {
        const acc = switch (f.agg.?) {
            inline else => |op| ectx.h.rd.aggregateRange(ectx.since_ns, until, pat.attr_ns.?, pat.attr_name.?, op),
        } orelse return null;
        if (acc.n == 0) return try coll.vectorFrom(&.{});
        kvs[i * 2] = f.key;
        kvs[i * 2 + 1] = switch (f.agg.?) {
            .count => try num.makeLong(@intCast(acc.n)),
            .min, .max => switch (acc.best.?) {
                .long => |x| try num.makeLong(x),
                .double => |x| try num.makeDouble(x),
            },
            .sum => try sumValue(acc.longs, acc.doubles, acc.any_double),
        };
    }
    return try coll.vectorFrom(&.{try coll.mapFromKvs(kvs[0 .. find.len * 2], false)});
}

fn sumValue(ints: i128, floats: f64, any_float: bool) E!Value {
    if (any_float) return num.makeDouble(floats + @as(f64, @floatFromInt(ints)));
    if (std.math.cast(i64, ints)) |l| return num.makeLong(l);
    return num.makeBig(ints);
}

fn sameGroup(find: []const FindItem, a: *const BindingRow, b: *const BindingRow) E!bool {
    for (find) |f| {
        if (f.agg == null and !try eq.equiv(a.get(f.var_idx) orelse .nil, b.get(f.var_idx) orelse .nil)) return false;
    }
    return true;
}

fn qF(args: []Value) E!Value {
    if (args.len < 1 or args.len > 2) return err.throwf(.ArityException, "Wrong number of args ({d}) passed to: snabb.facts/q", .{args.len});
    const h = if (args.len == 2) try getHandle(args[0]) else try getDefaultHandle();
    const qm = if (args.len == 2) args[1] else args[0];
    if (!coll.isMap(qm)) return err.throwf(.IllegalArgumentException, "snabb.facts/q: query must be a map", .{});

    const find_v = try coll.mapGet(qm, try makeKw("", "find"), .nil);
    const where_v = try coll.mapGet(qm, try makeKw("", "where"), .nil);
    if (!find_v.is(.vector) or !where_v.is(.vector)) {
        return err.throwf(.IllegalArgumentException, "snabb.facts/q: requires :find and :where vectors", .{});
    }

    const now_ns: i64 = @intCast(sys.nanoTimestamp());
    var since_ns: i64 = std.math.minInt(i64);
    var until_ns: i64 = std.math.maxInt(i64);
    var as_of_ns: ?i64 = null;

    const sv = try coll.mapGet(qm, try makeKw("", "since"), .nil);
    if (sv != .nil) {
        if (sv.is(.string)) since_ns = now_ns - (try parseDurationNs(sv)) else since_ns = try num.toLong(sv);
    }
    const uv = try coll.mapGet(qm, try makeKw("", "until"), .nil);
    if (uv != .nil) until_ns = try num.toLong(uv);
    const aov = try coll.mapGet(qm, try makeKw("", "as-of"), .nil);
    if (aov != .nil) as_of_ns = try num.toLong(aov);

    var join: JoinMode = .auto;
    const jv = try coll.mapGet(qm, try makeKw("", "join"), .nil);
    if (jv != .nil) join = std.meta.stringToEnum(JoinMode, (try kwParts(jv)).name) orelse
        return err.throwf(.IllegalArgumentException, "snabb.facts/q: :join must be :auto, :hash or :nested", .{});

    var vt: VarTable = .{};
    const clauses = try parseClauseList(&vt, where_v);

    const find_n = coll.vecCount(find_v);
    if (find_n > MAX_VARS) return err.throwf(.IllegalArgumentException, "snabb.facts/q: too many :find items", .{});
    var find_buf: [MAX_VARS]FindItem = undefined;
    var aggregates = false;
    for (0..find_n) |i| {
        find_buf[i] = try parseFindItem(&vt, coll.vecNth(find_v, @intCast(i)));
        aggregates = aggregates or find_buf[i].agg != null;
    }
    const find = find_buf[0..find_n];
    if (aggregates) for (find, 0..) |f, i| for (find[0..i]) |g| {
        if (f.key == g.key) return err.throwf(.IllegalArgumentException, "snabb.facts/q: two :find items are named :{s}", .{(try kwParts(f.key)).name});
    };

    var ectx = EvalCtx{
        .h = h,
        .since_ns = since_ns,
        .until_ns = until_ns,
        .as_of_ns = as_of_ns,
        .join = join,
    };
    if (aggregates) if (try aggregateColumns(&ectx, clauses, find)) |v| return v;

    var rows: RowList = .{};
    try rows.append(.{});
    try evalClauses(&ectx, clauses, &rows);

    if (aggregates) return aggregate(find, rows.items());

    var results: coll.ValueList = .{};
    var kvs_buf: [MAX_VARS * 2]Value = undefined;
    for (rows.items()) |row| {
        for (find, 0..) |f, i| {
            kvs_buf[i * 2] = f.key;
            kvs_buf[i * 2 + 1] = row.get(f.var_idx) orelse .nil;
        }
        try results.append(try coll.mapFromKvs(kvs_buf[0 .. find.len * 2], false));
    }
    return coll.vectorFrom(results.items());
}

fn mapToInputDatom(alloc: raw.Allocator, m: Value) E!store_mod.InputDatom {
    if (!coll.isMap(m)) return err.throwf(.IllegalArgumentException, "snabb.facts/emit-sync!: datom must be a map", .{});
    const ev = try coll.mapGet(m, try makeKw("", "e"), .nil);
    const av = try coll.mapGet(m, try makeKw("", "a"), .nil);
    const vv = try coll.mapGet(m, try makeKw("", "v"), .nil);
    const tv = try coll.mapGet(m, try makeKw("", "t"), .nil);
    const opv = try coll.mapGet(m, try makeKw("", "op"), .nil);
    const pv = try coll.mapGet(m, try makeKw("", "producer"), .nil);

    const eid = try entityArg(ev);
    const kp = try kwParts(av);
    const tx_ns: i64 = if (tv == .nil) @intCast(sys.nanoTimestamp()) else try num.toLong(tv);
    const producer: u16 = if (pv == .nil) 0 else @intCast(try num.toLong(pv));

    var op: fmt.OpKind = .assert;
    if (opv.is(.keyword)) {
        const on = (try kwParts(opv)).name;
        if (std.mem.eql(u8, on, "retract")) op = .retract else if (std.mem.eql(u8, on, "keyframe")) op = .keyframe else if (std.mem.eql(u8, on, "tombstone")) op = .tombstone;
    }

    var val_kind: fmt.ValKind = .snabb_imm;
    var val_raw: u64 = fmt.SNABB_NIL;
    var payload: []const u8 = &.{};

    if (!vv.isObj()) {
        val_kind = .snabb_imm;
        val_raw = vv.bits();
    } else switch (vv.obj().tag) {
        .string => {
            val_kind = .snabb_leaf;
            val_raw = fmt.SNABB_TAG_STRING;
            payload = str.bytesOf(vv);
        },
        .double => {
            val_kind = .f64_inline;
            val_raw = @bitCast(vv.as(value.Double).v);
        },
        .long => {
            val_kind = .snabb_leaf;
            val_raw = fmt.SNABB_TAG_LONG;
            const buf = alloc.alloc(u8, 8) catch return oom();
            std.mem.writeInt(i64, buf[0..8], vv.as(value.Long).v, .little);
            payload = buf;
        },
        .keyword => {
            val_kind = .kw_id;
            const vkp = try kwParts(vv);
            const buf = alloc.alloc(u8, vkp.ns.len + 1 + vkp.name.len) catch return oom();
            @memcpy(buf[0..vkp.ns.len], vkp.ns);
            buf[vkp.ns.len] = 0;
            @memcpy(buf[vkp.ns.len + 1 ..], vkp.name);
            payload = buf;
        },
        else => {
            val_kind = .flat_blob;
            val_raw = 0;
            payload = try lib_flat.encodeToAlloc(alloc, vv);
        },
    }

    return .{
        .tx_ns = tx_ns,
        .entity = eid,
        .attr_ns = kp.ns,
        .attr_name = kp.name,
        .val_kind = val_kind,
        .val_raw = val_raw,
        .payload = payload,
        .op = op,
        .producer = producer,
        .flags = fmt.FLAG_DURABLE_SYNC,
    };
}

fn emitSyncF(args: []Value) E!Value {
    if (args.len < 1 or args.len > 2) return err.throwf(.ArityException, "Wrong number of args ({d}) passed to: snabb.facts/emit-sync!", .{args.len});
    var sbuf: [sys.max_path_bytes]u8 = undefined;
    const sock = if (args.len == 2) blk: {
        if (!args[0].is(.string)) return err.throwf(.IllegalArgumentException, "snabb.facts/emit-sync!: sock path must be string", .{});
        break :blk str.bytesOf(args[0]);
    } else wire_mod.defaultSockPath(&sbuf) catch return err.throwf(.IOException, "snabb.facts/emit-sync!: sock path too long", .{});
    const vec = if (args.len == 2) args[1] else args[0];
    if (!vec.is(.vector)) return err.throwf(.IllegalArgumentException, "snabb.facts/emit-sync!: datoms must be a vector", .{});

    var tmp_arena = raw.Arena.init(gpa);
    defer tmp_arena.deinit();
    const ta = tmp_arena.allocator();

    const n = coll.vecCount(vec);
    const items = ta.alloc(store_mod.InputDatom, n) catch return oom();
    for (0..n) |i| {
        items[i] = try mapToInputDatom(ta, coll.vecNth(vec, @intCast(i)));
    }
    const seq = wire_mod.clientCommitSync(ta.stdAlloc(), sock, items) catch |e|
        return err.throwf(.IOException, "snabb.facts/emit-sync!: {s}", .{@errorName(e)});
    return num.makeLong(@intCast(seq));
}

fn forgetF(args: []Value) E!Value {
    if (args.len < 1 or args.len > 2) return err.throwf(.ArityException, "Wrong number of args ({d}) passed to: snabb.facts/forget!", .{args.len});
    var sbuf: [sys.max_path_bytes]u8 = undefined;
    const sock = if (args.len == 2) str.bytesOf(args[0]) else wire_mod.defaultSockPath(&sbuf) catch return err.throwf(.IOException, "sock path too long", .{});
    const eid = try entityArg(if (args.len == 2) args[1] else args[0]);
    const removed = wire_mod.clientForgetEntity(sock, eid) catch |e|
        return err.throwf(.IOException, "snabb.facts/forget!: {s}", .{@errorName(e)});
    return num.makeLong(@intCast(removed));
}

fn sealF(args: []Value) E!Value {
    if (args.len > 1) return err.throwf(.ArityException, "Wrong number of args ({d}) passed to: snabb.facts/seal!", .{args.len});
    var sbuf: [sys.max_path_bytes]u8 = undefined;
    const sock = if (args.len == 1) str.bytesOf(args[0]) else wire_mod.defaultSockPath(&sbuf) catch return err.throwf(.IOException, "sock path too long", .{});
    wire_mod.clientSeal(sock) catch |e| return err.throwf(.IOException, "snabb.facts/seal!: {s}", .{@errorName(e)});
    return .true;
}

fn compactF(args: []Value) E!Value {
    if (args.len > 1) return err.throwf(.ArityException, "Wrong number of args ({d}) passed to: snabb.facts/compact!", .{args.len});
    var sbuf: [sys.max_path_bytes]u8 = undefined;
    const sock = if (args.len == 1) str.bytesOf(args[0]) else wire_mod.defaultSockPath(&sbuf) catch return err.throwf(.IOException, "sock path too long", .{});
    const rep = wire_mod.clientCompact(sock) catch |e| return err.throwf(.IOException, "snabb.facts/compact!: {s}", .{@errorName(e)});
    const kvs = [_]Value{
        try makeKw("", "freed"),    try num.makeLong(@intCast(rep.freed)),
        try makeKw("", "upgraded"), try num.makeLong(@intCast(rep.upgraded)),
    };
    return coll.mapFromKvs(&kvs, false);
}

fn statusF(args: []Value) E!Value {
    if (args.len > 1) return err.throwf(.ArityException, "Wrong number of args ({d}) passed to: snabb.facts/status", .{args.len});
    var sbuf: [sys.max_path_bytes]u8 = undefined;
    const sock = if (args.len == 1) str.bytesOf(args[0]) else wire_mod.defaultSockPath(&sbuf) catch return err.throwf(.IOException, "sock path too long", .{});
    const rep = wire_mod.clientStatus(sock) catch |e| return err.throwf(.IOException, "snabb.facts/status: {s}", .{@errorName(e)});
    const kvs = [_]Value{
        try makeKw("", "manifest-gen"),              Value.makeFix(@intCast(rep.manifest_gen)),
        try makeKw("", "sealed-count"),              Value.makeFix(@intCast(rep.sealed_count)),
        try makeKw("", "hot-datoms"),                try num.makeLong(@intCast(rep.hot_datoms)),
        try makeKw("", "total-tx-seq"),              try num.makeLong(@intCast(rep.total_tx_seq)),
        try makeKw("", "rejected-privacy"),          try num.makeLong(@intCast(rep.rejected_privacy)),
        try makeKw("", "recovered-dropped-batches"), try num.makeLong(@intCast(rep.recovered_dropped_batches)),
    };
    return coll.mapFromKvs(&kvs, false);
}

fn watchF(args: []Value) E!Value {
    if (args.len != 2) return err.throwf(.ArityException, "Wrong number of args ({d}) passed to: snabb.facts/watch", .{args.len});
    const opts = args[0];
    const cb_fn = args[1];
    if (!coll.isMap(opts)) return err.throwf(.IllegalArgumentException, "snabb.facts/watch: opts must be a map", .{});

    var sbuf: [sys.max_path_bytes]u8 = undefined;
    const sv = try coll.mapGet(opts, try makeKw("", "sock"), .nil);
    const sock = if (sv.is(.string)) str.bytesOf(sv) else wire_mod.defaultSockPath(&sbuf) catch return err.throwf(.IOException, "sock path too long", .{});

    var dbuf: [sys.max_path_bytes]u8 = undefined;
    const dv = try coll.mapGet(opts, try makeKw("", "dir"), .nil);
    const dir = if (dv.is(.string)) str.bytesOf(dv) else wire_mod.defaultStateDir(&dbuf) catch return err.throwf(.IOException, "dir path too long", .{});

    const attrs_v = try coll.mapGet(opts, try makeKw("", "attrs"), .nil);
    const max_v = try coll.mapGet(opts, try makeKw("", "max-events"), .nil);
    const stats_v = try coll.mapGet(opts, try makeKw("", "stats"), .nil);
    const want_stats = stats_v != .nil and stats_v != .false;
    const max_events: usize = if (max_v == .nil) std.math.maxInt(usize) else @intCast(try num.toLong(max_v));

    var tmp_arena = raw.Arena.init(gpa);
    defer tmp_arena.deinit();
    const ta = tmp_arena.allocator();

    // Copy watched attribute names into a local arena so GC cycles inside `cb_fn` cannot invalidate slices.
    var wanted_list: std.ArrayListUnmanaged(reader_mod.AttrSpec) = .empty;
    var wanted_attrs: ?[]const reader_mod.AttrSpec = null;
    if (attrs_v != .nil and eq.isSet(attrs_v)) {
        var cur = try seq_mod.seq(attrs_v);
        while (cur != .nil) : (cur = try seq_mod.next(cur)) {
            const elem = try seq_mod.first(cur);
            if (!elem.is(.keyword)) continue;
            const kp = try kwParts(elem);
            const ns_copy = ta.dupe(u8, kp.ns) catch return oom();
            const name_copy = ta.dupe(u8, kp.name) catch return oom();
            wanted_list.append(ta.stdAlloc(), .{ .ns = ns_copy, .name = name_copy }) catch return oom();
        }
        wanted_attrs = wanted_list.items;
    }

    const hid = try allocHandle(dir);
    defer {
        closeHandle(&handles[hid]);
    }
    const h = &handles[hid];
    var cursor = reader_mod.SeqCursor.initAtTip(&h.rd);

    const fd = wire_mod.connectUnix(sock) catch |e| return err.throwf(.IOException, "snabb.facts/watch connect: {s}", .{@errorName(e)});
    defer sys.close(fd);
    wire_mod.sendFrame(fd, .subscribe, 0, &.{}) catch |e| return err.throwf(.IOException, "snabb.facts/watch subscribe: {s}", .{@errorName(e)});

    var delivered: usize = 0;
    var notifications: u64 = 0;
    var maps_boxed: u64 = 0;
    var scan_stats: reader_mod.ScanStats = .{};

    const EmitCtx = struct {
        h: *ReaderHandle,
        cb_fn: Value,
        delivered: *usize,
        maps_boxed: *u64,
        max_events: usize,
        failed: ?E = null,
        fn onDatom(c: *@This(), rd: reader_mod.ResolvedDatom) bool {
            if (c.delivered.* >= c.max_events) return false;
            const m = resolvedToMap(c.h, rd) catch |e| {
                c.failed = e;
                return false;
            };
            c.maps_boxed.* += 1;
            _ = eval.call(c.cb_fn, &.{m}) catch |e| {
                c.failed = e;
                return false;
            };
            c.delivered.* += 1;
            return c.delivered.* < c.max_events;
        }
    };

    while (delivered < max_events) {
        var note: wire_mod.WireNotify = undefined;
        wire_mod.readExactSock(fd, std.mem.asBytes(&note)) catch break;
        if (note.magic != wire_mod.WIRE_MAGIC) break;
        notifications += 1;
        // Coalesced notifications already covered by the previous scan need neither refresh nor scan.
        if (note.tx_seq <= cursor.last_tx_seq) continue;
        h.rd.refresh() catch {};

        var ec = EmitCtx{
            .h = h,
            .cb_fn = cb_fn,
            .delivered = &delivered,
            .maps_boxed = &maps_boxed,
            .max_events = max_events,
        };
        h.rd.scanSinceSeq(&cursor, wanted_attrs, if (want_stats) &scan_stats else null, &ec, EmitCtx.onDatom);
        if (ec.failed) |fe| return fe;
    }
    if (want_stats) {
        const kvs = [_]Value{
            try makeKw("", "delivered"),         try num.makeLong(@intCast(delivered)),
            try makeKw("", "notifications"),     try num.makeLong(@intCast(notifications)),
            try makeKw("", "datoms-scanned"),    try num.makeLong(@intCast(scan_stats.datoms_scanned)),
            try makeKw("", "maps-boxed"),        try num.makeLong(@intCast(maps_boxed)),
            try makeKw("", "dict-refreshes"),    try num.makeLong(@intCast(scan_stats.dict_refreshes)),
            try makeKw("", "sealed-spillovers"), try num.makeLong(@intCast(scan_stats.sealed_spillovers)),
        };
        return coll.mapFromKvs(&kvs, false);
    }
    return Value.makeFix(@intCast(delivered));
}

fn ringOpenF(args: []Value) E!Value {
    if (args.len < 1 or args.len > 3) return err.throwf(.ArityException, "Wrong number of args ({d}) passed to: snabb.facts/ring-open", .{args.len});
    const name = if (args[0].is(.string)) str.bytesOf(args[0]) else return err.throwf(.IllegalArgumentException, "ring-open: name must be string", .{});
    var prod: u16 = 0;
    var opts: Value = .nil;
    if (args.len == 2) {
        if (coll.isMap(args[1])) {
            opts = args[1];
            const pv = try coll.mapGet(opts, try makeKw("", "producer"), .nil);
            if (pv != .nil) prod = @intCast(try num.toLong(pv));
        } else {
            prod = @intCast(try num.toLong(args[1]));
        }
    } else if (args.len == 3) {
        prod = @intCast(try num.toLong(args[1]));
        if (!coll.isMap(args[2])) return err.throwf(.IllegalArgumentException, "ring-open: opts must be a map", .{});
        opts = args[2];
    }

    var want_wake = false;
    var wake_on_push = true;
    var sbuf: [sys.max_path_bytes]u8 = undefined;
    var wake_sock: []const u8 = &.{};
    if (opts != .nil) {
        const wv = try coll.mapGet(opts, try makeKw("", "wake"), .nil);
        if (wv == .true) {
            want_wake = true;
            wake_on_push = true;
        } else if (wv.is(.keyword) and std.mem.eql(u8, (try kwParts(wv)).name, "manual")) {
            want_wake = true;
            wake_on_push = false;
        }
        if (want_wake) {
            const sv = try coll.mapGet(opts, try makeKw("", "sock"), .nil);
            wake_sock = if (sv.is(.string))
                str.bytesOf(sv)
            else
                wire_mod.defaultSockPath(&sbuf) catch return err.throwf(.IOException, "sock path too long", .{});
        }
    }

    var pbuf: [sys.max_path_bytes]u8 = undefined;
    const path = if (std.mem.indexOfScalar(u8, name, '/') != null)
        name
    else
        wire_mod.defaultRingPath(&pbuf, name) catch return err.throwf(.IOException, "ring path too long", .{});
    for (&ring_handles, 0..) |*rh, i| {
        if (!rh.in_use) {
            rh.ring = ring_mod.SpscRing.openOrCreate(path, @fromBackingInt(@intCast(prod))) catch |e|
                return err.throwf(.IOException, "snabb.facts/ring-open: {s}", .{@errorName(e)});
            if (want_wake) {
                // clientWakeFd probes `.ping` capabilities first so legacy factd daemons never receive op 10.
                if (wire_mod.clientWakeFd(wake_sock)) |wfd| {
                    rh.ring.setWakeFd(wfd, wake_on_push);
                } else |_| {}
            }
            rh.in_use = true;
            return Value.makeFix(@intCast(i));
        }
    }
    return err.throwf(.IllegalStateException, "snabb.facts: too many open rings", .{});
}

fn ringWakeF(args: []Value) E!Value {
    if (args.len != 1) return err.throwf(.ArityException, "Wrong number of args ({d}) passed to: snabb.facts/ring-wake!", .{args.len});
    const id = try num.toLong(args[0]);
    if (id < 0 or id >= MAX_RINGS or !ring_handles[@intCast(id)].in_use) return err.throwf(.IllegalArgumentException, "invalid ring handle", .{});
    return Value.bool_(ring_handles[@intCast(id)].ring.wake());
}

fn ringPushF(args: []Value) E!Value {
    if (args.len < 4 or args.len > 5) return err.throwf(.ArityException, "Wrong number of args ({d}) passed to: snabb.facts/ring-push!", .{args.len});
    const id = try num.toLong(args[0]);
    if (id < 0 or id >= MAX_RINGS or !ring_handles[@intCast(id)].in_use) return err.throwf(.IllegalArgumentException, "invalid ring handle", .{});
    const rh = &ring_handles[@intCast(id)];
    const eid = try entityArg(args[1]);
    const kp = try kwParts(args[2]);
    const v = args[3];
    var op: fmt.OpKind = .assert;
    if (args.len == 5 and args[4].is(.keyword)) {
        const on = (try kwParts(args[4])).name;
        if (std.mem.eql(u8, on, "retract")) op = .retract else if (std.mem.eql(u8, on, "keyframe")) op = .keyframe;
    }
    const now_ns: i64 = @intCast(sys.nanoTimestamp());
    const ok = if (v.isFix())
        rh.ring.pushInt(now_ns, eid, kp.ns, kp.name, v.fix(), op)
    else if (v.is(.long))
        rh.ring.pushInt(now_ns, eid, kp.ns, kp.name, v.as(value.Long).v, op)
    else if (v.is(.double))
        rh.ring.pushFloat(now_ns, eid, kp.ns, kp.name, v.as(value.Double).v, op)
    else if (v == .true or v == .false)
        rh.ring.pushBool(now_ns, eid, kp.ns, kp.name, v == .true, op)
    else if (v.is(.string))
        rh.ring.pushStr(now_ns, eid, kp.ns, kp.name, str.bytesOf(v), op)
    else blk: {
        const flat = try lib_flat.encodeToAlloc(gpa, v);
        defer gpa.free(flat);
        break :blk rh.ring.pushFlatBlob(now_ns, eid, kp.ns, kp.name, flat, op);
    };
    return Value.bool_(ok);
}

fn ringCloseF(args: []Value) E!Value {
    if (args.len != 1) return err.throwf(.ArityException, "Wrong number of args ({d}) passed to: snabb.facts/ring-close!", .{args.len});
    const id = try num.toLong(args[0]);
    if (id < 0 or id >= MAX_RINGS or !ring_handles[@intCast(id)].in_use) return .false;
    ring_handles[@intCast(id)].ring.close();
    ring_handles[@intCast(id)].in_use = false;
    return .true;
}

fn scrubUrlF(args: []Value) E!Value {
    if (args.len != 1 or !args[0].is(.string)) return err.throwf(.IllegalArgumentException, "snabb.facts/scrub-url expects 1 string", .{});
    const u = str.bytesOf(args[0]);
    var buf: [4096]u8 = undefined;
    const out = privacy.scrubUrl(u, &buf);
    return str.fromBytes(out);
}

fn allowedEnvF(args: []Value) E!Value {
    if (args.len != 1 or !args[0].is(.string)) return err.throwf(.IllegalArgumentException, "snabb.facts/allowed-env? expects 1 string", .{});
    return Value.bool_(privacy.isAllowedEnvKey(str.bytesOf(args[0])));
}

pub const entries = [_]Entry{
    .{ .name = "snabb.facts/open", .f = openF },
    .{ .name = "snabb.facts/close!", .f = closeF },
    .{ .name = "snabb.facts/refresh!", .f = refreshF },
    .{ .name = "snabb.facts/stats", .f = statsF },
    .{ .name = "snabb.facts/entity-id", .f = entityIdF },
    .{ .name = "snabb.facts/entity", .f = entityF },
    .{ .name = "snabb.facts/as-of", .f = asOfF },
    .{ .name = "snabb.facts/range", .f = rangeF },
    .{ .name = "snabb.facts/avet-range", .f = avetRangeF },
    .{ .name = "snabb.facts/q", .f = qF },
    .{ .name = "snabb.facts/emit-sync!", .f = emitSyncF },
    .{ .name = "snabb.facts/forget!", .f = forgetF },
    .{ .name = "snabb.facts/seal!", .f = sealF },
    .{ .name = "snabb.facts/compact!", .f = compactF },
    .{ .name = "snabb.facts/status", .f = statusF },
    .{ .name = "snabb.facts/watch", .f = watchF },
    .{ .name = "snabb.facts/ring-open", .f = ringOpenF },
    .{ .name = "snabb.facts/ring-push!", .f = ringPushF },
    .{ .name = "snabb.facts/ring-wake!", .f = ringWakeF },
    .{ .name = "snabb.facts/ring-close!", .f = ringCloseF },
    .{ .name = "snabb.facts/scrub-url", .f = scrubUrlF },
    .{ .name = "snabb.facts/allowed-env?", .f = allowedEnvF },
};

test "snabb.facts PROT_READ pre-hashed Str/Double/Long hash parity & 0 SIGSEGV" {
    const linux = std.os.linux;
    var rnd: [8]u8 = undefined;
    _ = linux.getrandom(&rnd, rnd.len, 0);
    var dbuf: [128]u8 = undefined;
    const dir = try std.fmt.bufPrint(&dbuf, "/tmp/snabb-facts-ro-{x}", .{std.mem.readInt(u64, &rnd, .little)});
    defer {
        var pbuf: [256]u8 = undefined;
        if (std.fmt.bufPrintSentinel(&pbuf, "{s}/manifest.bin", .{dir}, 0)) |p| _ = linux.unlink(p) else |_| {}
        for (1..5) |id| {
            if (std.fmt.bufPrintSentinel(&pbuf, "{s}/seg-{d:0>6}.hot", .{ dir, id }, 0)) |p| _ = linux.unlink(p) else |_| {}
            if (std.fmt.bufPrintSentinel(&pbuf, "{s}/seg-{d:0>6}.sealed", .{ dir, id }, 0)) |p| _ = linux.unlink(p) else |_| {}
        }
        if (std.fmt.bufPrintSentinel(&pbuf, "{s}", .{dir}, 0)) |p| _ = linux.rmdir(p) else |_| {}
    }

    var w = try store_mod.StoreWriter.open(std.testing.allocator, dir, .{
        .hot_max_datoms = 2048,
        .hot_max_arena = 256 * 1024,
        .hot_max_dict = 64,
        .hot_max_batches = 64,
        .fsync_enabled = false,
    });
    defer w.close();

    var sbuf: [32]u8 = undefined;
    for (0..500) |i| {
        const s = try std.fmt.bufPrint(&sbuf, "chrome-tab-{d}-🚀", .{i});
        const eid = fmt.entityIdInt("test/ro", @intCast(i));
        _ = try w.appendBatch(&.{
            .{ .tx_ns = @intCast(i * 100), .entity = eid, .attr_ns = "test", .attr_name = "label", .val_kind = .snabb_leaf, .val_raw = fmt.SNABB_TAG_STRING, .payload = s },
        }, false);
    }
    try w.sealCurrentHot();

    var rd = try reader_mod.StoreReader.open(std.testing.allocator, dir);
    defer rd.close();

    for (0..500) |i| {
        const s = try std.fmt.bufPrint(&sbuf, "chrome-tab-{d}-🚀", .{i});
        const eid = fmt.entityIdInt("test/ro", @intCast(i));
        const res = rd.latestAttrAsOf(eid, "test", "label", std.math.maxInt(i64)).?;
        const ptr = res.leafPtr().?;
        const sv = Value.from(@intFromPtr(ptr));
        const h_got = try eq.hasheq(sv);
        const h_want = fmt.snabbHashStr(s);
        try std.testing.expectEqual(h_want, h_got);
        try std.testing.expectEqualStrings(s, sv.as(value.Str).bytes());
    }
}
