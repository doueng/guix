const std = @import("std");
const edn = @import("edn.zig");
const config = @import("config.zig");
const engine = @import("engine.zig");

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
    try std.testing.expectEqual(@as(u8, engine.max_stack), e.m.stack_len);
    try std.testing.expectEqual(@as(u32, 1), e.m.dropped);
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
