//! roder's microbenchmarks: the engine's work per key event, which the
//! daemon does between reading evdev and writing uinput, with the user's
//! remap.edn, on a P-core with counters (virke's bench harness;
//! docs/zig-perf-tooling.html). `roder bench`, as root, stays the
//! end-to-end latency through the kernel.
//!
//!   zig build bench [-- --long]   zig build perf   zig build check-allocations
const std = @import("std");
const bench = @import("bench");
const roder = @import("roder");
const remap = @import("remap");
const engine = roder.engine;

const caps = 58;
const lmet = 125;
const key_c = 46;
const key_t = 20;
const word = [_]u16{ 20, 18, 31, 20 }; // t e s t

const Keys = struct {
    e: engine.Engine,
    t: u64 = 0,

    fn tap(k: *Keys, code: u16) void {
        k.t += 30;
        k.e.feed(code, true, k.t);
        k.t += 30;
        k.e.feed(code, false, k.t);
    }

    /// Plain typing: each key falls through to itself.
    fn typing(k: *Keys) void {
        for (word) |c| k.tap(c);
        bench.keep(k.e.drain().len);
    }

    /// Caps tapped: the tap-hold resolves to Escape on release.
    fn tapHold(k: *Keys) void {
        k.tap(caps);
        bench.keep(k.e.drain().len);
    }

    /// Cmd+C: the cmd layer while Cmd is held, Ctrl+Insert out.
    fn chord(k: *Keys) void {
        k.t += 30;
        k.e.feed(lmet, true, k.t);
        k.tap(key_c);
        k.tap(key_t);
        k.t += 30;
        k.e.feed(lmet, false, k.t);
        bench.keep(k.e.drain().len);
    }
};

/// remap.edn read and compiled, as `roder reload` does.
const Compile = struct {
    doc: roder.edn.Doc = .{ .src = "" },
    cfg: roder.config.Config = .{},
    fn op(c: *Compile) !void {
        try c.doc.parse(remap.src);
        try roder.config.compile(&c.cfg, &c.doc);
        bench.keep(c.cfg.app_count);
    }
};

pub fn main(init: std.process.Init) !u8 {
    var h = try bench.Harness.init(init);
    defer h.deinit();
    const comp = try init.gpa.create(Compile);
    defer init.gpa.destroy(comp);
    comp.* = .{};
    try h.run("config/compile-remap", .{ .max_allocs = 0, .bytes = remap.src.len }, comp, Compile.op);

    const k = try init.gpa.create(Keys);
    defer init.gpa.destroy(k);
    k.* = .{ .e = engine.Engine.init(&comp.cfg) };
    try h.run("engine/type-4-keys", .{ .max_allocs = 0 }, k, Keys.typing);
    try h.run("engine/caps-tap", .{ .max_allocs = 0 }, k, Keys.tapHold);
    try h.run("engine/cmd-chord", .{ .max_allocs = 0 }, k, Keys.chord);
    return h.finish();
}
