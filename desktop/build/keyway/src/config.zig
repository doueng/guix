//! Compiles remap.edn, read in place by edn.zig, into fixed tables the engine
//! indexes per key. Slices (device paths, layer and app names, window classes)
//! still point into the mapped file.
const std = @import("std");
const assert = std.debug.assert;
const edn = @import("edn.zig");
const keys = @import("keys.zig");

pub const max_key = 768;
pub const max_layers = 16;
pub const max_apps = 16;
pub const max_actions = 512;
pub const max_pool = 1024;
pub const max_cases = 128;
pub const max_steps = 128;
pub const max_classes = 32;
pub const max_mods = 16;
pub const max_mod_keys = 8;

pub const Tag = enum(u8) { none, key, chord, tap_hold, while_held, unmod, fork, app, macro };

pub const Span = struct { start: u16 = 0, len: u16 = 0 };

pub const Action = struct {
    tag: Tag,
    /// .key, and the key .while_held holds.
    key: u16 = 0,
    /// .chord and .unmod keys (pool), .app cases, .macro steps.
    list: Span = .{},
    /// .unmod and .fork modifiers (pool), at most max_mod_keys.
    mods: Span = .{},
    /// .tap_hold tap and hold, .fork without and with the modifiers, .app default.
    a: u16 = 0,
    b: u16 = 0,
    layer: u8 = 0,
};

pub const Case = struct { app: u8, action: u16 };
/// A macro step: an action to tap, or a pause when ms > 0.
pub const Step = struct { action: u16 = 0, ms: u16 = 0 };
pub const Class = struct { class: []const u8, app: u8 };

/// Action 0 does nothing. In a layer table it means unmapped: the key falls
/// through to the base layer, then to itself.
pub const unmapped: u16 = 0;

pub const Config = struct {
    layers: [max_layers][max_key]u16 = undefined,
    layer_names: [max_layers][]const u8 = undefined,
    layer_count: u8 = 0,
    app_names: [max_apps][]const u8 = undefined,
    app_count: u8 = 0,
    actions: [max_actions]Action = undefined,
    action_count: u16 = 0,
    pool: [max_pool]u16 = undefined,
    pool_len: u16 = 0,
    cases: [max_cases]Case = undefined,
    case_count: u16 = 0,
    steps: [max_steps]Step = undefined,
    step_count: u16 = 0,
    classes: [max_classes]Class = undefined,
    class_count: u8 = 0,
    mod_names: [max_mods][]const u8 = undefined,
    mod_spans: [max_mods]Span = undefined,
    mod_count: u8 = 0,
    hold_ms: u32 = 200,
    escape: Span = .{},
    device: []const u8 = "",
    trackpad: []const u8 = "",
    /// Why compile failed, and the byte offset in the file.
    err: [160]u8 = undefined,
    err_len: u8 = 0,
    err_at: u32 = 0,

    pub fn span(cfg: *const Config, s: Span) []const u16 {
        assert(s.start + s.len <= cfg.pool_len);
        return cfg.pool[s.start..][0..s.len];
    }

    pub fn action(cfg: *const Config, i: u16) *const Action {
        assert(i < cfg.action_count);
        return &cfg.actions[i];
    }

    pub fn appFor(cfg: *const Config, class: []const u8) u8 {
        for (cfg.classes[0..cfg.class_count]) |c| {
            if (std.mem.eql(u8, c.class, class)) return c.app;
        }
        return 0;
    }

    pub fn appNamed(cfg: *const Config, name: []const u8) ?u8 {
        for (cfg.app_names[0..cfg.app_count], 0..) |n, i| {
            if (std.mem.eql(u8, n, name)) return @intCast(i);
        }
        return null;
    }

    pub fn layerNamed(cfg: *const Config, name: []const u8) ?u8 {
        for (cfg.layer_names[0..cfg.layer_count], 0..) |n, i| {
            if (std.mem.eql(u8, n, name)) return @intCast(i);
        }
        return null;
    }

    pub fn errorMessage(cfg: *const Config) []const u8 {
        return cfg.err[0..cfg.err_len];
    }
};

pub fn keyCode(name: []const u8) ?u16 {
    var lo: usize = 0;
    var hi: usize = keys.names.len;
    while (lo < hi) {
        const mid = (lo + hi) / 2;
        switch (std.mem.order(u8, keys.names[mid].name, name)) {
            .eq => return keys.names[mid].code,
            .lt => lo = mid + 1,
            .gt => hi = mid,
        }
    }
    return null;
}

pub const CompileError = error{Invalid};

const Compiler = struct {
    cfg: *Config,
    doc: *const edn.Doc,

    fn fail(c: *Compiler, at: u32, comptime fmt: []const u8, args: anytype) CompileError {
        const msg = std.fmt.bufPrint(&c.cfg.err, fmt, args) catch c.cfg.err[0..];
        c.cfg.err_len = @intCast(msg.len);
        c.cfg.err_at = at;
        return error.Invalid;
    }

    fn n(c: *Compiler, i: u16) *const edn.Node {
        return c.doc.node(i);
    }

    fn key(c: *Compiler, i: u16) CompileError!u16 {
        const node = c.n(i);
        if (node.kind != .keyword) return c.fail(node.at, "expected a key keyword, got {s}", .{node.text});
        return keyCode(node.text) orelse c.fail(node.at, "unknown key :{s}", .{node.text});
    }

    fn poolPush(c: *Compiler, at: u32, v: u16) CompileError!void {
        if (c.cfg.pool_len == max_pool) return c.fail(at, "more than {d} keys in lists", .{max_pool});
        c.cfg.pool[c.cfg.pool_len] = v;
        c.cfg.pool_len += 1;
    }

    /// Keys from node FIRST and its siblings into the pool.
    fn keyList(c: *Compiler, first: u16) CompileError!Span {
        const start = c.cfg.pool_len;
        var it = first;
        while (it != edn.none) : (it = c.n(it).next) {
            try c.poolPush(c.n(it).at, try c.key(it));
        }
        return .{ .start = start, .len = c.cfg.pool_len - start };
    }

    fn modsNamed(c: *Compiler, i: u16) CompileError!Span {
        const node = c.n(i);
        if (node.kind != .keyword) return c.fail(node.at, "expected a :mods name", .{});
        for (c.cfg.mod_names[0..c.cfg.mod_count], 0..) |name, m| {
            if (std.mem.eql(u8, name, node.text)) return c.cfg.mod_spans[m];
        }
        return c.fail(node.at, "no :mods entry :{s}", .{node.text});
    }

    fn push(c: *Compiler, at: u32, a: Action) CompileError!u16 {
        if (c.cfg.action_count == max_actions) return c.fail(at, "more than {d} actions", .{max_actions});
        c.cfg.actions[c.cfg.action_count] = a;
        c.cfg.action_count += 1;
        return c.cfg.action_count - 1;
    }

    fn nth(c: *Compiler, v: u16, k: u16) u16 {
        var it = c.n(v).first;
        var j: u16 = 0;
        while (j < k and it != edn.none) : (j += 1) it = c.n(it).next;
        return it;
    }

    fn arity(c: *Compiler, v: u16, want: u16, form: []const u8) CompileError!void {
        if (c.n(v).count != want) return c.fail(c.n(v).at, "[:{s} ...] takes {d} arguments", .{ form, want - 1 });
    }

    /// Where an action sits: a key's own, a fork or app branch of one, or a
    /// tap-hold branch or macro step, which only press and release keys.
    const Ctx = enum { top, choice, leaf };

    /// An action. DEPTH bounds nesting; CTX forbids tap-hold below the top and
    /// macros inside tap-holds and macros.
    fn act(c: *Compiler, i: u16, depth: u8, ctx: Ctx) CompileError!u16 {
        const node = c.n(i);
        if (depth > 6) return c.fail(node.at, "actions nest too deep", .{});
        switch (node.kind) {
            .keyword => {
                if (std.mem.eql(u8, node.text, "none")) return c.push(node.at, .{ .tag = .none });
                return c.push(node.at, .{ .tag = .key, .key = try c.key(i) });
            },
            .vector => {},
            else => return c.fail(node.at, "expected a key or an action vector", .{}),
        }
        if (node.count == 0) return c.fail(node.at, "empty action", .{});
        const head = c.n(node.first);
        if (head.kind != .keyword) return c.fail(head.at, "an action starts with a keyword", .{});
        const form = head.text;
        if (std.mem.eql(u8, form, "tap-hold")) {
            if (ctx != .top) return c.fail(node.at, "tap-hold must be a key's own action", .{});
            try c.arity(i, 3, form);
            const tap = try c.act(c.nth(i, 1), depth + 1, .leaf);
            const hold = try c.act(c.nth(i, 2), depth + 1, .leaf);
            return c.push(node.at, .{ .tag = .tap_hold, .a = tap, .b = hold });
        }
        if (std.mem.eql(u8, form, "while-held")) {
            try c.arity(i, 3, form);
            const layer_node = c.n(c.nth(i, 2));
            const layer = c.cfg.layerNamed(layer_node.text) orelse
                return c.fail(layer_node.at, "no layer :{s}", .{layer_node.text});
            if (layer == 0) return c.fail(layer_node.at, "while-held cannot name the base layer", .{});
            return c.push(node.at, .{ .tag = .while_held, .key = try c.key(c.nth(i, 1)), .layer = layer });
        }
        if (std.mem.eql(u8, form, "unmod")) {
            if (node.count < 3) return c.fail(node.at, "[:unmod MODS KEY ...] needs a key", .{});
            const mods = try c.modsNamed(c.nth(i, 1));
            const list = try c.keyList(c.nth(i, 2));
            return c.push(node.at, .{ .tag = .unmod, .mods = mods, .list = list });
        }
        if (std.mem.eql(u8, form, "fork")) {
            try c.arity(i, 4, form);
            const a = try c.act(c.nth(i, 1), depth + 1, branch(ctx));
            const b = try c.act(c.nth(i, 2), depth + 1, branch(ctx));
            return c.push(node.at, .{ .tag = .fork, .a = a, .b = b, .mods = try c.modsNamed(c.nth(i, 3)) });
        }
        if (std.mem.eql(u8, form, "app")) {
            try c.arity(i, 3, form);
            const m = c.nth(i, 1);
            if (c.n(m).kind != .map) return c.fail(c.n(m).at, "[:app {{APP ACTION ...}} DEFAULT]", .{});
            var built: [max_apps]Case = undefined;
            var count: u16 = 0;
            var it = c.n(m).first;
            while (it != edn.none) : (it = c.n(c.n(it).next).next) {
                const app_node = c.n(it);
                const app = c.cfg.appNamed(app_node.text) orelse
                    return c.fail(app_node.at, "no app :{s} in :apps", .{app_node.text});
                if (count == max_apps) return c.fail(app_node.at, "too many app cases", .{});
                built[count] = .{ .app = app, .action = try c.act(app_node.next, depth + 1, branch(ctx)) };
                count += 1;
            }
            const default = try c.act(c.nth(i, 2), depth + 1, branch(ctx));
            if (c.cfg.case_count + count > max_cases) return c.fail(node.at, "more than {d} app cases", .{max_cases});
            const start = c.cfg.case_count;
            @memcpy(c.cfg.cases[start..][0..count], built[0..count]);
            c.cfg.case_count += count;
            return c.push(node.at, .{ .tag = .app, .a = default, .list = .{ .start = start, .len = count } });
        }
        if (std.mem.eql(u8, form, "macro")) {
            if (ctx == .leaf) return c.fail(node.at, "a macro cannot be a tap-hold branch or a macro step", .{});
            var built: [32]Step = undefined;
            var count: u16 = 0;
            var it = head.next;
            while (it != edn.none) : (it = c.n(it).next) {
                if (count == built.len) return c.fail(c.n(it).at, "a macro has at most 32 steps", .{});
                if (c.n(it).kind == .int) {
                    const ms = c.n(it).int;
                    if (ms <= 0 or ms > 5000) return c.fail(c.n(it).at, "a macro pause is 1 to 5000 ms", .{});
                    built[count] = .{ .ms = @intCast(ms) };
                } else {
                    const a = try c.act(it, depth + 1, .leaf);
                    if (c.cfg.actions[a].tag == .while_held) return c.fail(c.n(it).at, "a macro cannot hold a layer", .{});
                    built[count] = .{ .action = a };
                }
                count += 1;
            }
            if (count == 0) return c.fail(node.at, "empty macro", .{});
            if (c.cfg.step_count + count > max_steps) return c.fail(node.at, "more than {d} macro steps", .{max_steps});
            const start = c.cfg.step_count;
            @memcpy(c.cfg.steps[start..][0..count], built[0..count]);
            c.cfg.step_count += count;
            return c.push(node.at, .{ .tag = .macro, .list = .{ .start = start, .len = count } });
        }
        // A vector of keys is a chord.
        const list = try c.keyList(node.first);
        return c.push(node.at, .{ .tag = .chord, .list = list });
    }
};

/// Compile DOC into CFG. On error.Invalid, cfg.errorMessage() says why.
pub fn compile(cfg: *Config, doc: *const edn.Doc) CompileError!void {
    cfg.* = .{};
    var c: Compiler = .{ .cfg = cfg, .doc = doc };
    const root = doc.root;
    if (doc.node(root).kind != .map) return c.fail(0, "remap.edn is a map", .{});
    cfg.actions[0] = .{ .tag = .none };
    cfg.action_count = 1;

    if (field(doc, root, "device", .string)) |d| cfg.device = doc.node(d).text;
    if (field(doc, root, "trackpad", .string)) |d| cfg.trackpad = doc.node(d).text;
    if (field(doc, root, "hold-ms", .int)) |h| {
        const ms = doc.node(h).int;
        if (ms < 50 or ms > 2000) return c.fail(doc.node(h).at, ":hold-ms is 50 to 2000", .{});
        cfg.hold_ms = @intCast(ms);
    }

    if (field(doc, root, "mods", .map)) |m| {
        var it = doc.node(m).first;
        while (it != edn.none) : (it = doc.node(doc.node(it).next).next) {
            const v = doc.node(it).next;
            if (cfg.mod_count == max_mods) return c.fail(doc.node(it).at, "too many :mods", .{});
            if (doc.node(v).kind != .vector or doc.node(v).count == 0 or doc.node(v).count > max_mod_keys)
                return c.fail(doc.node(v).at, "a :mods entry is a vector of 1 to {d} keys", .{max_mod_keys});
            cfg.mod_names[cfg.mod_count] = doc.node(it).text;
            cfg.mod_spans[cfg.mod_count] = try c.keyList(doc.node(v).first);
            cfg.mod_count += 1;
        }
    }

    if (field(doc, root, "escape", .vector)) |e| {
        cfg.escape = try c.keyList(doc.node(e).first);
    }
    if (cfg.escape.len == 0 or cfg.escape.len > 4) return c.fail(0, ":escape names 1 to 4 keys", .{});

    cfg.app_names[0] = "base";
    cfg.app_count = 1;
    if (field(doc, root, "apps", .map)) |m| {
        var it = doc.node(m).first;
        while (it != edn.none) : (it = doc.node(doc.node(it).next).next) {
            const class = doc.node(it);
            const app = doc.node(class.next);
            if (class.kind != .string or app.kind != .keyword)
                return c.fail(class.at, ":apps maps a window class string to an app keyword", .{});
            const id = cfg.appNamed(app.text) orelse blk: {
                if (cfg.app_count == max_apps) return c.fail(app.at, "too many apps", .{});
                cfg.app_names[cfg.app_count] = app.text;
                cfg.app_count += 1;
                break :blk cfg.app_count - 1;
            };
            if (cfg.class_count == max_classes) return c.fail(class.at, "too many window classes", .{});
            cfg.classes[cfg.class_count] = .{ .class = class.text, .app = id };
            cfg.class_count += 1;
        }
    }

    const layers = field(doc, root, "layers", .map) orelse return c.fail(0, "no :layers map", .{});
    if (doc.get(layers, "base") == edn.none) return c.fail(doc.node(layers).at, "no :base layer", .{});
    // Names first, so :while-held can name a later layer; base is layer 0.
    cfg.layer_names[0] = "base";
    cfg.layer_count = 1;
    var it = doc.node(layers).first;
    while (it != edn.none) : (it = doc.node(doc.node(it).next).next) {
        const name = doc.node(it).text;
        if (std.mem.eql(u8, name, "base")) continue;
        if (cfg.layer_count == max_layers) return c.fail(doc.node(it).at, "more than {d} layers", .{max_layers});
        cfg.layer_names[cfg.layer_count] = name;
        cfg.layer_count += 1;
    }
    for (0..cfg.layer_count) |l| @memset(&cfg.layers[l], unmapped);
    it = doc.node(layers).first;
    while (it != edn.none) : (it = doc.node(doc.node(it).next).next) {
        const l = cfg.layerNamed(doc.node(it).text).?;
        const m = doc.node(it).next;
        if (doc.node(m).kind != .map) return c.fail(doc.node(m).at, "a layer maps keys to actions", .{});
        var kv = doc.node(m).first;
        while (kv != edn.none) : (kv = doc.node(doc.node(kv).next).next) {
            const k = try c.key(kv);
            if (cfg.layers[l][k] != unmapped) return c.fail(doc.node(kv).at, "key :{s} twice in a layer", .{doc.node(kv).text});
            cfg.layers[l][k] = try c.act(doc.node(kv).next, 0, .top);
        }
    }
}

fn branch(ctx: Compiler.Ctx) Compiler.Ctx {
    return if (ctx == .leaf) .leaf else .choice;
}

fn field(doc: *const edn.Doc, m: u16, key: []const u8, kind: edn.Kind) ?u16 {
    const v = doc.get(m, key);
    if (v == edn.none or doc.node(v).kind != kind) return null;
    return v;
}

test "key names are kanata's" {
    try std.testing.expectEqual(@as(?u16, 58), keyCode("caps"));
    try std.testing.expectEqual(@as(?u16, 125), keyCode("lmet"));
    try std.testing.expectEqual(@as(?u16, 99), keyCode("prnt"));
    try std.testing.expectEqual(@as(?u16, 464), keyCode("fn"));
    try std.testing.expectEqual(@as(?u16, null), keyCode("nope"));
}
