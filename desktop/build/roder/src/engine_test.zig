const std = @import("std");
const edn = @import("edn.zig");
const config = @import("config.zig");
const engine = @import("engine.zig");

var doc: edn.Doc = .{ .src = "" };
var cfg: config.Config = .{};

const src =
    \\{:escape [:lctl :spc :esc] :hold-ms 200
    \\ :apps {"term" :terminal}
    \\ :mods {:meta [:lmet :rmet]}
    \\ :layers {:base {:caps [:tap-hold :esc :lctl] :lmet [:while-held :lmet :cmd]}
    \\          :cmd {:c [:unmod :meta :lctl :ins]
    \\                :t [:app {:terminal :none} [:unmod :meta :lctl :t]]}}}
;

fn setup() !engine.Engine {
    try doc.parse(src);
    try config.compile(&cfg, &doc);
    return engine.Engine.init(&cfg);
}

fn expectOut(e: *engine.Engine, want: []const struct { u16, bool }) !void {
    const got = e.drain();
    try std.testing.expectEqual(want.len, got.len);
    for (want, got) |w, g| {
        try std.testing.expectEqual(w[0], g.code);
        try std.testing.expectEqual(w[1], g.down);
    }
}

test "caps tapped is escape, held is ctrl, and another key makes it ctrl at once" {
    var e = try setup();
    e.feed(58, true, 0);
    e.feed(58, false, 50);
    try expectOut(&e, &.{ .{ 1, true }, .{ 1, false } });
    e.feed(58, true, 100);
    try std.testing.expectEqual(@as(?u64, 301), e.deadline());
    e.tick(301);
    try expectOut(&e, &.{.{ 29, true }});
    e.feed(58, false, 310);
    try expectOut(&e, &.{.{ 29, false }});
    e.feed(58, true, 400);
    e.feed(46, true, 410);
    try expectOut(&e, &.{ .{ 29, true }, .{ 46, true } });
    try std.testing.expectEqual(@as(?u64, null), e.deadline());
}

test "a trackpad touch makes a pending caps ctrl" {
    var e = try setup();
    e.feed(58, true, 0);
    e.touch(20);
    try expectOut(&e, &.{.{ 29, true }});
}

test "cmd+c releases cmd, sends ctrl+insert, then presses cmd again" {
    var e = try setup();
    e.feed(125, true, 0);
    e.feed(46, true, 10);
    e.feed(46, false, 20);
    e.feed(125, false, 30);
    try expectOut(&e, &.{ .{ 125, true }, .{ 125, false }, .{ 29, true }, .{ 110, true }, .{ 29, false }, .{ 110, false }, .{ 125, true }, .{ 125, false } });
    try std.testing.expect(e.idle());
}

test "the app is read at press time" {
    var e = try setup();
    e.focus(cfg.appFor("term"));
    e.feed(125, true, 0);
    e.feed(20, true, 10);
    e.feed(20, false, 20);
    try expectOut(&e, &.{.{ 125, true }});
}

test "the escape chord releases every key" {
    var e = try setup();
    e.feed(30, true, 0);
    e.feed(29, true, 1);
    e.feed(57, true, 2);
    _ = e.drain();
    e.feed(1, true, 3);
    try std.testing.expect(e.escaped);
    const out = e.drain();
    try std.testing.expectEqual(@as(usize, 3), out.len);
    for (out) |o| try std.testing.expect(!o.down);
}

test "verified roder_engine_malm tap-hold, layer unmod, and invariants" {
    const rm = @import("roder_engine_malm.zig");
    var s = rm.roder_init();
    // Caps tap: press T -> release T -> clean
    s.pressKey(rm.key_t);
    try std.testing.expectEqual(@as(?u8, rm.key_t), s.pending);
    s.releaseKey(rm.key_t);
    try std.testing.expect(s.allUpClean());
    try std.testing.expect(!s.protocol_bad);
    // Caps + A -> resolves T to hold (C) + A
    s.pressKey(rm.key_t);
    s.pressKey(rm.key_a);
    try std.testing.expectEqual(@as(u8, (1 << rm.out_c) | (1 << rm.out_a)), s.app_mask);
    s.releaseKey(rm.key_a);
    s.releaseKey(rm.key_t);
    try std.testing.expect(s.allUpClean());
    // Cmd(M) + X -> suppresses G, emits C+X; release X restores G
    s.pressKey(rm.key_m);
    s.pressKey(rm.key_x);
    try std.testing.expectEqual(@as(u8, (1 << rm.out_c) | (1 << rm.out_x)), s.app_mask);
    s.releaseKey(rm.key_x);
    try std.testing.expectEqual(@as(u8, (1 << rm.out_g)), s.app_mask);
    s.releaseKey(rm.key_m);
    try std.testing.expect(s.allUpClean());
    // Touchpad resolves pending S to hold H
    s.pressKey(rm.key_s);
    s.onTouchpad();
    try std.testing.expectEqual(@as(u8, (1 << rm.out_h)), s.app_mask);
    s.releaseKey(rm.key_s);
    try std.testing.expect(s.allUpClean());
    try std.testing.expect(rm.roder_structural_inv(s));
}

test "more than max_stack simultaneous while-held keys do not panic" {
    const many =
        \\{:escape [:lctl :spc :esc]
        \\ :layers {:base {:a [:while-held :a :nav] :b [:while-held :b :nav] :c [:while-held :c :nav]
        \\                 :d [:while-held :d :nav] :e [:while-held :e :nav] :f [:while-held :f :nav]
        \\                 :g [:while-held :g :nav] :h [:while-held :h :nav] :i [:while-held :i :nav]}
        \\          :nav {:j :down}}}
    ;
    var d: edn.Doc = .{ .src = "" };
    var c: config.Config = .{};
    try d.parse(many);
    try config.compile(&c, &d);
    var e = engine.Engine.init(&c);
    const ks = [_]u16{ 30, 48, 46, 32, 18, 33, 34, 35, 23 }; // a b c d e f g h i
    for (ks, 0..) |k, idx| e.feed(k, true, idx);
    try std.testing.expectEqual(@as(u8, engine.max_stack), e.stack_len);
    try std.testing.expectEqual(@as(u32, 1), e.dropped);
    for (ks, 0..) |k, idx| e.feed(k, false, 100 + idx);
    try std.testing.expect(e.idle());
}

test "deadlines saturate near maxInt(u64) without overflow" {
    const with_macro =
        \\{:escape [:lctl :spc :esc] :hold-ms 200
        \\ :layers {:base {:caps [:tap-hold :esc :lctl]
        \\                 :m [:macro :a 100 :b]}}}
    ;
    var d: edn.Doc = .{ .src = "" };
    var c: config.Config = .{};
    try d.parse(with_macro);
    try config.compile(&c, &d);
    var e = engine.Engine.init(&c);
    const near_max = std.math.maxInt(u64) - 5;
    e.feed(58, true, near_max);
    try std.testing.expectEqual(@as(?u64, std.math.maxInt(u64)), e.deadline());
    e.feed(58, false, near_max + 1);
    e.feed(50, true, near_max); // m -> macro with 100ms pause
    try std.testing.expectEqual(@as(?u64, std.math.maxInt(u64)), e.deadline());
    e.tick(std.math.maxInt(u64));
    e.feed(50, false, std.math.maxInt(u64));
    try std.testing.expect(e.idle());
}

test "config rejects while-held nested inside macro fork or app" {
    const via_fork =
        \\{:escape [:lctl :spc :esc]
        \\ :mods {:s [:lsft]}
        \\ :layers {:base {:m [:macro [:fork [:while-held :lctl :nav] :a :s]]}
        \\          :nav {:j :down}}}
    ;
    var d: edn.Doc = .{ .src = "" };
    var c: config.Config = .{};
    try d.parse(via_fork);
    try std.testing.expectError(error.Invalid, config.compile(&c, &d));

    const via_app =
        \\{:escape [:lctl :spc :esc]
        \\ :apps {"term" :terminal}
        \\ :layers {:base {:m [:macro [:app {:terminal [:while-held :lctl :nav]} :a]]}
        \\          :nav {:j :down}}}
    ;
    try d.parse(via_app);
    try std.testing.expectError(error.Invalid, config.compile(&c, &d));
}
