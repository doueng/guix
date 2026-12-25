const std = @import("std");
const value = @import("value.zig");
const err = @import("err.zig");
const str = @import("str.zig");
const coll = @import("coll.zig");
const seq = @import("seq.zig");
const ns = @import("ns.zig");
const rt = @import("rt.zig");
const num = @import("num.zig");
const eval = @import("eval.zig");
const limits = @import("limits.zig");
const Value = value.Value;
const E = err.Error;
const B = str.Builder;

pub fn javaDouble(b: *B, d: f64) E!void {
    if (std.math.isNan(d)) return b.append("NaN");
    if (std.math.isInf(d)) return b.append(if (d > 0) "Infinity" else "-Infinity");
    if (d == 0) return b.append(if (std.math.signbit(d)) "-0.0" else "0.0");
    var tmp: [64]u8 = undefined;
    const sci = std.fmt.bufPrint(&tmp, "{e}", .{d}) catch unreachable;
    var s = sci;
    var neg = false;
    if (s[0] == '-') {
        neg = true;
        s = s[1..];
    }
    const epos = std.mem.indexOfScalar(u8, s, 'e').?;
    const mant = s[0..epos];
    const exp = std.fmt.parseInt(i32, s[epos + 1 ..], 10) catch 0;
    var digits: [32]u8 = undefined;
    var nd: usize = 0;
    for (mant) |c| if (c != '.') {
        digits[nd] = c;
        nd += 1;
    };
    while (nd > 1 and digits[nd - 1] == '0') nd -= 1;
    if (neg) try b.byte('-');
    const ad = @abs(d);
    if (ad >= 1e-3 and ad < 1e7) {
        if (exp >= 0) {
            const ip: usize = @intCast(exp + 1);
            var i: usize = 0;
            while (i < ip) : (i += 1) try b.byte(if (i < nd) digits[i] else '0');
            try b.byte('.');
            if (nd > ip) try b.append(digits[ip..nd]) else try b.byte('0');
        } else {
            try b.append("0.");
            var z: i32 = -1;
            while (z > exp) : (z -= 1) try b.byte('0');
            try b.append(digits[0..nd]);
        }
        return;
    }
    try b.byte(digits[0]);
    try b.byte('.');
    if (nd > 1) try b.append(digits[1..nd]) else try b.byte('0');
    try b.print("E{d}", .{exp});
}

pub fn className(b: *B, v: Value) E!void {
    const c = try rt.classOf(v);
    if (c == .nil) return b.append("nil");
    try b.append(c.as(value.Class).name.as(value.Str).bytes());
}

const Ctx = struct {
    readably: bool,
    length: ?i64,
    level: ?i64,
    depth: u32 = 0,
    base: u32 = 0,
    ns_maps: bool = false,
    meta: bool = false,
};

pub fn prStr(b: *B, v: Value, readably: bool) E!void {
    const r = readably and (try eval.deref(rt.print_readably_var)).truthy();
    var ctx = Ctx{ .readably = r, .length = try rt.printLimit(.length), .level = try rt.printLimit(.level), .ns_maps = (try eval.deref(rt.print_ns_maps_var)).truthy(), .meta = r and (try eval.deref(rt.print_meta_var)).truthy() };
    return pr(b, v, &ctx);
}

pub fn prMethod(b: *B, v: Value) E!void {
    const r = (try eval.deref(rt.print_readably_var)).truthy();
    var ctx = Ctx{ .readably = r, .length = try rt.printLimit(.length), .level = try rt.printLimit(.level), .ns_maps = (try eval.deref(rt.print_ns_maps_var)).truthy(), .meta = r and (try eval.deref(rt.print_meta_var)).truthy() };
    if (active) |a| {
        ctx.readably = a.readably;
        ctx.meta = a.readably and ctx.meta;
        ctx.depth = a.depth;
        ctx.base = a.depth;
        const saved = active;
        active = null;
        defer active = saved;
        return pr(b, v, &ctx);
    }
    return pr(b, v, &ctx);
}

pub fn strOf(b: *B, v: Value) E!void {
    if (v == .nil) return;
    if (v.is(.string)) return b.append(v.as(value.Str).bytes());
    if (v.isChar()) return b.char(v.char());
    if (v.is(.double)) return javaDouble(b, v.as(value.Double).v);
    if (v.is(.regex)) return b.append(v.as(value.Regex).src.as(value.Str).bytes());
    if (v.is(.namespace)) return b.append(ns.nsName(v.as(value.Namespace)));
    if (v.is(.class)) {
        try b.append("class ");
        return b.append(v.as(value.Class).name.as(value.Str).bytes());
    }
    if (v.is(.record)) {
        if (try @import("lib_host.zig").strOf(b, v)) return;
        if (try rt.objMethod(v, "toString")) |f| return strOf(b, try rt.callObjMethod(f, v, &.{}));
        if (!v.as(value.Record).class.record) return objectName(b, v);
    }
    if (v.is(.bigint)) return b.print("{d}", .{v.as(value.BigInt).get()});
    if (v.is(.atom) and v.obj().aux == 1) return b.print("java.lang.Object@{x}", .{identity(v)});
    if (v.is(.lazy_seq)) {
        try b.append("clojure.lang.LazySeq@");
        const h = try @import("eq.zig").hasheq(v);
        return b.print("{x}", .{h});
    }
    var ctx = Ctx{ .readably = @import("builtins.zig").isColl(v), .length = null, .level = null };
    return pr(b, v, &ctx);
}

fn charName(c: u21) ?[]const u8 {
    return switch (c) {
        '\n' => "newline",
        ' ' => "space",
        '\t' => "tab",
        8 => "backspace",
        12 => "formfeed",
        '\r' => "return",
        else => null,
    };
}

fn prString(b: *B, s: []const u8) E!void {
    try b.byte('"');
    var i: usize = 0;
    while (i < s.len) {
        const j = @import("simd.zig").nextSpecial(s, i);
        try b.raw(s[i..j]);
        if (j >= s.len) break;
        i = j + 1;
        const c = s[j];
        switch (c) {
            '"' => try b.append("\\\""),
            '\\' => try b.append("\\\\"),
            '\n' => try b.append("\\n"),
            '\t' => try b.append("\\t"),
            '\r' => try b.append("\\r"),
            12 => try b.append("\\f"),
            8 => try b.append("\\b"),
            else => try b.byte(c),
        }
    }
    try b.byte('"');
}

fn symbolText(b: *B, s: *value.Symbol) E!void {
    if (s.ns != .nil) {
        try b.append(s.ns.as(value.Str).bytes());
        try b.byte('/');
    }
    try b.append(s.name.as(value.Str).bytes());
}

fn identity(v: Value) u32 {
    const x = v.bits() >> 3;
    return @truncate(x ^ (x >> 29));
}

fn arrayClassName(b: *B, n: []const u8) E!void {
    var dims: usize = 0;
    while (dims < n.len and n[dims] == '[') dims += 1;
    const rest = n[dims..];
    const elem: []const u8 = if (rest.len > 2 and rest[0] == 'L') rest[1 .. rest.len - 1] else if (rest.len == 1) switch (rest[0]) {
        'J' => "long",
        'I' => "int",
        'D' => "double",
        'F' => "float",
        'B' => "byte",
        'C' => "char",
        'S' => "short",
        'Z' => "boolean",
        else => rest,
    } else rest;
    try b.append(elem);
    return b.print("/{d}", .{dims});
}

fn objectName(b: *B, v: Value) E!void {
    try b.append(v.as(value.Record).class.name.as(value.Str).bytes());
    try b.print("@{x}", .{identity(v)});
}

fn objectTag(b: *B, class: []const u8, v: Value) E!void {
    if (class.len > 0 and class[0] == '[') return b.print("#object[\"{s}\" 0x{x} ", .{ class, identity(v) });
    try b.print("#object[{s} 0x{x} ", .{ class, identity(v) });
}

pub var print_hook: Value = .nil;
pub var print_hook_classes: Value = .nil;

fn wantsHook(v: Value) bool {
    if (print_hook_classes == .nil) return true;
    if (!v.is(.record)) return false;
    const c = Value.fromObj(v.as(value.Record).class);
    var i: u32 = 0;
    while (i < coll.vecCount(print_hook_classes)) : (i += 1) {
        if (coll.vecNth(print_hook_classes, i) == c) return true;
    }
    return false;
}

var active: ?*Ctx = null;

fn hooked(b: *B, v: Value, ctx: *Ctx) E!bool {
    const saved = active;
    active = ctx;
    defer active = saved;
    const r = if (ctx.level) |l| blk: {
        const lvl = try num.makeLong(l - @as(i64, ctx.depth - ctx.base));
        try eval.pushBindings(try coll.mapFromKvs(&.{ Value.fromObj(rt.print_level_var), lvl }, false));
        defer eval.popBindings();
        break :blk try eval.call(print_hook, &.{v});
    } else try eval.call(print_hook, &.{v});
    if (r == .nil) return false;
    try b.append(str.bytesOf(r));
    return true;
}

fn prMeta(b: *B, v: Value, ctx: *Ctx) E!void {
    switch (v.obj().tag) {
        .symbol, .list, .cons, .lazy_seq, .vector, .array_map, .shape_map, .hash_map, .sorted_map, .hash_set, .sorted_set => {},
        else => return,
    }
    const m = try rt.meta(v);
    if (m == .nil or !m.isObj() or coll.mapCount(m) == 0) return;
    try b.byte('^');
    const tag = try coll.mapGet(m, try ns.kw("tag"), .nil);
    try pr(b, if (coll.mapCount(m) == 1 and tag != .nil) tag else m, ctx);
    try b.byte(' ');
}

pub fn pr(b: *B, v: Value, ctx: *Ctx) E!void {
    if (print_hook != .nil and wantsHook(v) and try hooked(b, v, ctx)) return;
    if (v == .nil) return b.append("nil");
    if (v == .true) return b.append("true");
    if (v == .false) return b.append("false");
    if (v.isFix()) return b.print("{d}", .{v.fix()});
    if (v.isChar()) {
        if (!ctx.readably) return b.char(v.char());
        try b.byte('\\');
        if (charName(v.char())) |n| return b.append(n);
        return b.char(v.char());
    }
    if (!v.isObj()) return b.append("#<unknown>");
    ctx.depth += 1;
    defer ctx.depth -= 1;
    if (ctx.depth > limits.printer_depth_max) return err.throwf(.StackOverflowError, "print nesting too deep (limits.printer_depth_max)", .{});
    if (ctx.meta) try prMeta(b, v, ctx);
    switch (v.obj().tag) {
        .long => return b.print("{d}", .{v.as(value.Long).v}),
        .double => {
            const d = v.as(value.Double).v;
            if (std.math.isNan(d)) return b.append("##NaN");
            if (std.math.isInf(d)) return b.append(if (d > 0) "##Inf" else "##-Inf");
            return javaDouble(b, d);
        },
        .ratio => return b.print("{d}/{d}", .{ v.as(value.Ratio).n, v.as(value.Ratio).d }),
        .bigint => {
            try b.print("{d}", .{v.as(value.BigInt).get()});
            return b.byte('N');
        },
        .bigdec => {
            try b.append(v.as(value.BigDec).text.as(value.Str).bytes());
            if (ctx.readably) try b.byte('M');
            return;
        },
        .string => {
            if (ctx.readably) return prString(b, v.as(value.Str).bytes());
            return b.append(v.as(value.Str).bytes());
        },
        .symbol => return symbolText(b, v.as(value.Symbol)),
        .keyword => {
            try b.byte(':');
            return symbolText(b, v.as(value.Keyword).sym);
        },
        .vector, .map_entry => return prSeq(b, v, "[", "]", ctx),
        .list, .cons, .lazy_seq, .chunked_cons, .arr_seq, .vec_seq, .str_seq, .range, .iter_seq => return prSeq(b, v, "(", ")", ctx),
        .hash_set, .sorted_set => return prSeq(b, v, "#{", "}", ctx),
        .array_map, .shape_map, .hash_map, .sorted_map => return prMap(b, v, ctx),
        .record => {
            const r = v.as(value.Record);
            if (try @import("lib_host.zig").pr(b, v)) return;
            if (!r.class.record) {
                if (try @import("builtins.zig").hostEntry(r.class, "as")) |f| return pr(b, try eval.call(f, &.{v}), ctx);
                if (try @import("builtins.zig").hostEntry(r.class, "pr")) |f| {
                    try objectTag(b, r.class.name.as(value.Str).bytes(), v);
                    try pr(b, try eval.call(f, &.{v}), ctx);
                    return b.byte(']');
                }
                try objectTag(b, r.class.name.as(value.Str).bytes(), v);
                try b.byte('"');
                try strOf(b, v);
                return b.append("\"]");
            }
            try b.byte('#');
            try b.append(r.class.name.as(value.Str).bytes());
            return prMap(b, v, ctx);
        },
        .var_ => {
            const x = v.as(value.Var);
            try b.append("#'");
            try b.append(sciName(ns.nsName(x.ns)));
            try b.byte('/');
            return b.append(x.sym.name.as(value.Str).bytes());
        },
        .class => {
            const n = v.as(value.Class).name.as(value.Str).bytes();
            if (n.len > 1 and n[0] == '[') return arrayClassName(b, n);
            return b.append(n);
        },
        .regex => {
            try b.append("#\"");
            try b.append(v.as(value.Regex).src.as(value.Str).bytes());
            return b.byte('"');
        },
        .namespace => {
            try objectTag(b, "sci.lang.Namespace", v);
            try b.byte('"');
            try b.append(ns.nsName(v.as(value.Namespace)));
            return b.append("\"]");
        },
        .atom => {
            if (v.obj().aux == 1) {
                try objectTag(b, "java.lang.Object", v);
                return b.print("\"java.lang.Object@{x}\"]", .{identity(v)});
            }
            try objectTag(b, "clojure.lang.Atom", v);
            try b.append("{:status :ready, :val ");
            try pr(b, v.as(value.Atom).val, ctx);
            return b.append("}]");
        },
        .volatile_ => {
            try objectTag(b, "clojure.lang.Volatile", v);
            try b.append("{:status :ready, :val ");
            try pr(b, v.as(value.Volatile).val, ctx);
            return b.append("}]");
        },
        .delay => return prDelay(b, v, ctx),
        .reduced => {
            try objectTag(b, "clojure.lang.Reduced", v);
            try b.append("{:status :ready, :val ");
            try pr(b, v.as(value.Reduced).val, ctx);
            return b.append("}]");
        },
        .fn_, .native => {
            const name = try rt.fnClassName(v);
            try objectTag(b, name, v);
            try b.byte('"');
            try b.append(name);
            try b.print("@{x}\"]", .{identity(v)});
        },
        .exception => return prException(b, v, ctx),
        .type_inst => return b.append("#<type>"),
        .array => {
            const cn = @import("lib_arr.zig").className(v.as(value.Array).kind);
            try objectTag(b, cn, v);
            try b.print("\"{s}@{x}\"]", .{ cn, identity(v) });
        },
        .string_builder => {
            const sb = v.as(value.StringBuilder);
            const s = if (sb.buf) |p| p[0..sb.len] else &[_]u8{};
            if (ctx.readably) return prString(b, s);
            return b.append(s);
        },
        .transient => {
            try objectTag(b, "clojure.lang.ATransientMap", v);
            return b.append("]");
        },
        .matcher => {
            try objectTag(b, "java.util.regex.Matcher", v);
            try b.append("\"java.util.regex.Matcher[pattern=");
            try b.append(v.as(value.Matcher).re.src.as(value.Str).bytes());
            return b.append("]\"]");
        },
        .chunk => {
            try objectTag(b, "clojure.lang.ArrayChunk", v);
            return b.append("]");
        },
        else => return b.append("#<object>"),
    }
}

fn prDelay(b: *B, v: Value, ctx: *Ctx) E!void {
    const d = v.as(value.Delay);
    const cls = switch (d.kind) {
        0 => "clojure.lang.Delay",
        1 => "clojure.core$future_call$reify__8477",
        else => "clojure.core$promise$reify__8524",
    };
    try objectTag(b, cls, v);
    if (!d.done) return b.append("{:status :pending, :val nil}]");
    try b.append("{:status :ready, :val ");
    try pr(b, d.val, ctx);
    return b.append("}]");
}

fn prException(b: *B, v: Value, ctx: *Ctx) E!void {
    const e = v.as(value.Exception);
    try b.append("#error {\n :cause ");
    try pr(b, e.msg, ctx);
    if (e.data != .nil) {
        try b.append("\n :data ");
        try pr(b, e.data, ctx);
    }
    try b.append("\n :via\n [{:type ");
    try b.append(e.class.name.as(value.Str).bytes());
    try b.append("\n   :message ");
    try pr(b, e.msg, ctx);
    if (e.data != .nil) {
        try b.append("\n   :data ");
        try pr(b, e.data, ctx);
    }
    try b.append("}]\n :trace\n []}");
}

fn sciName(n: []const u8) []const u8 {
    if (!std.mem.startsWith(u8, n, "sci.c")) return n;
    var i: usize = 5;
    while (i < n.len and std.ascii.isDigit(n[i])) : (i += 1) {}
    if (i == 5 or i + 1 >= n.len or n[i] != '.') return n;
    return n[i + 1 ..];
}

fn levelExceeded(b: *B, ctx: *Ctx) E!bool {
    if (ctx.level) |lvl| {
        if (@as(i64, ctx.depth - ctx.base) > lvl) {
            try b.byte('#');
            return true;
        }
    }
    return false;
}

fn prSeq(b: *B, v: Value, open: []const u8, close: []const u8, ctx: *Ctx) E!void {
    if (try levelExceeded(b, ctx)) return;
    try b.append(open);
    var s = try seq.seq(v);
    var i: i64 = 0;
    while (s != .nil) : (i += 1) {
        if (i > 0) try b.byte(' ');
        if (ctx.length) |n| {
            if (i >= n) {
                try b.append("...");
                break;
            }
        }
        try pr(b, try seq.first(s), ctx);
        s = try seq.next(s);
    }
    try b.append(close);
}

fn sharedKeyNs(v: Value) E!?[]const u8 {
    var s = try seq.seq(v);
    var shared: ?[]const u8 = null;
    var n: u64 = 0;
    while (s != .nil) : (n += 1) {
        const k = coll.vecNth(try seq.first(s), 0);
        const sym: *value.Symbol = if (k.is(.keyword)) k.as(value.Keyword).sym else if (k.is(.symbol)) k.as(value.Symbol) else return null;
        if (sym.ns == .nil) return null;
        const kns = sym.ns.as(value.Str).bytes();
        if (shared) |x| {
            if (!std.mem.eql(u8, x, kns)) return null;
        } else shared = kns;
        s = try seq.next(s);
    }
    return shared;
}

fn prMap(b: *B, v: Value, ctx: *Ctx) E!void {
    if (try levelExceeded(b, ctx)) return;
    if (ctx.ns_maps and v.obj().tag != .record) {
        if (try sharedKeyNs(v)) |kns| {
            try b.append("#:");
            try b.append(kns);
            try b.byte('{');
            var s = try seq.seq(v);
            var i: i64 = 0;
            while (s != .nil) : (i += 1) {
                if (i > 0) try b.append(", ");
                if (ctx.length) |n| {
                    if (i >= n) {
                        try b.append("...");
                        break;
                    }
                }
                const e = try seq.first(s);
                const k = coll.vecNth(e, 0);
                if (k.is(.keyword)) try b.byte(':');
                const sym: *value.Symbol = if (k.is(.keyword)) k.as(value.Keyword).sym else k.as(value.Symbol);
                try b.append(sym.name.as(value.Str).bytes());
                try b.byte(' ');
                try pr(b, coll.vecNth(e, 1), ctx);
                s = try seq.next(s);
            }
            return b.byte('}');
        }
    }
    try b.byte('{');
    var s = try seq.seq(v);
    var i: i64 = 0;
    while (s != .nil) : (i += 1) {
        if (i > 0) try b.append(", ");
        if (ctx.length) |n| {
            if (i >= n) {
                try b.append("...");
                break;
            }
        }
        const e = try seq.first(s);
        try pr(b, coll.vecNth(e, 0), ctx);
        try b.byte(' ');
        try pr(b, coll.vecNth(e, 1), ctx);
        s = try seq.next(s);
    }
    try b.byte('}');
}
