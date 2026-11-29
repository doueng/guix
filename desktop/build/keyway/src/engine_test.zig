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
