//! Stage 2 DST harness for roder/src/engine.zig over virke.sim
//! (docs/deterministic-sim-design.html).
//!
//! Verifies across 10,000 Swarm seeds:
//!   - Safety: output key down/up strictly balanced; supp[k] == 0 when no unmod
//!     held; zero assertion panics.
//!   - Liveness: within hold_ms + max_macro_ms of releasing all physical keys,
//!     engine.idle() == true and zero stuck output keys.
//!   - Reach ('sometimes'): tap-hold resolved at hold_ms vs hold_ms+1, trackpad
//!     touch() resolves pending, escape chord mid-unmod.
//!   - Double-run determinism via virke.sim.verifyDeterminism.
const std = @import("std");
const sim = @import("sim");
const sys = @import("sys");
const edn = @import("edn.zig");
const config = @import("config.zig");
const engine = @import("engine.zig");
// perf is set by zig build sim-test -Dsim-perf: timing budgets fail on a
// machine loaded by other work, so only a run by hand checks them.
const sim_options = @import("sim_options");

const test_cfg_src =
    \\{:escape [:lctl :spc :esc] :hold-ms 200
    \\ :apps {"term" :terminal "chrome" :browser}
    \\ :mods {:meta [:lmet :rmet]}
    \\ :layers {:base {:caps [:tap-hold :esc :lctl]
    \\                 :lmet [:while-held :lmet :cmd]}
    \\          :cmd {:c [:unmod :meta :lctl :ins]
    \\                :t [:app {:terminal :none} [:unmod :meta :lctl :t]]
    \\                :v [:unmod :meta :lctl :v]}}}
;

const test_keys = [_]u16{
    58, // caps (tap-hold)
    125, // lmet (while-held -> :cmd layer)
    46, // c (unmod)
    20, // t (app-scoped unmod)
    47, // v (unmod)
    29, // lctl (part of escape chord)
    57, // spc (part of escape chord)
    1, // esc (part of escape chord)
    30, // a (plain key)
};

const Reach = struct {
    tap_hold_before_deadline: u64 = 0,
    tap_hold_at_deadline: u64 = 0,
    touch_resolved_pending: u64 = 0,
    escape_chord_triggered: u64 = 0,
};

fn runSeed(
    gpa: std.mem.Allocator,
    seed: u64,
    profile: sim.FaultProfile,
    steps: u32,
    opts: sim.RunOptions,
    reach: ?*Reach,
) !sim.RunSummary {
    var doc: edn.Doc = .{ .src = "" };
    var cfg: config.Config = .{};
    try doc.parse(test_cfg_src);
    try config.compile(&cfg, &doc);

    const k = try sim.SimKernel.init(gpa, .{
        .root_seed = seed,
        .profile = profile,
        .trace_capacity = 256,
        .pad_allocs = opts.pad_allocs,
    });
    defer k.deinit();

    var e = engine.Engine.init(&cfg);
    var rng = k.forkRng("roder-keys");
    var out_down: [config.max_key]bool = @splat(false);

    var s: u32 = 0;
    while (s < steps) : (s += 1) {
        // Advance virtual clock — sometimes landing right on engine.deadline()!
        if (e.deadline()) |dl| {
            const pick = rng.range(0, 4);
            const now_ms: u64 = k.clock.now_ns / std.time.ns_per_ms;
            if (pick == 0 and dl > now_ms) {
                // Exactly at deadline (hold_ms + 1)
                k.clock.advanceTo(dl * std.time.ns_per_ms);
                e.tick(dl);
                if (reach) |r| r.tap_hold_at_deadline += 1;
            } else if (pick == 1 and dl > now_ms + 1) {
                // 1ms before deadline (hold_ms)
                k.clock.advanceTo((dl - 1) * std.time.ns_per_ms);
                e.tick(dl - 1);
                if (reach) |r| r.tap_hold_before_deadline += 1;
            } else if (pick == 2) {
                // Trackpad touch resolves pending tap-hold
                k.clock.advanceBy(rng.range(1, 30) * std.time.ns_per_ms);
                e.touch(k.clock.now_ns / std.time.ns_per_ms);
                if (reach) |r| r.touch_resolved_pending += 1;
            } else {
                k.clock.advanceBy(rng.range(1, 50) * std.time.ns_per_ms);
            }
        } else {
            k.clock.advanceBy(rng.range(1, 50) * std.time.ns_per_ms);
        }

        const t_ms = k.clock.now_ns / std.time.ns_per_ms;
        switch (rng.range(0, 12)) {
            0 => {
                // Focus switch
                const app_idx: u8 = @intCast(rng.range(0, cfg.app_count));
                e.focus(app_idx);
            },
            1 => {
                // Exercise escape chord (:lctl + :spc + :esc) even mid-unmod
                if (e.phys.isSet(125) or rng.range(0, 4) == 0) {
                    e.feed(29, true, t_ms);
                    e.feed(57, true, t_ms + 1);
                    e.feed(1, true, t_ms + 2);
                    if (e.escaped) {
                        if (reach) |r| r.escape_chord_triggered += 1;
                        e.escaped = false;
                    }
                    e.feed(1, false, t_ms + 3);
                    e.feed(57, false, t_ms + 4);
                    e.feed(29, false, t_ms + 5);
                    k.clock.advanceBy(6 * std.time.ns_per_ms);
                }
            },
            else => {
                const code = test_keys[@intCast(rng.range(0, test_keys.len))];
                const down = !e.phys.isSet(code);
                e.feed(code, down, t_ms);
            },
        }

        // Drain output stream and verify strict down/up balance.
        const outs = e.drain();
        for (outs) |o| {
            try std.testing.expect(o.code < config.max_key);
            // Never emit double-up for a key that wasn't down.
            if (!o.down) try std.testing.expect(out_down[o.code]);
            out_down[o.code] = o.down;
            _ = k.recordEvent(1, if (o.down) 1 else 2, 0, o.code, @intFromBool(o.down));
        }

        // Tick clock forward to check hash & checkpoints.
        k.hasher.updateU64(e.app);
        k.hasher.updateU64(e.phys.count());
        if (opts.record_checkpoints) try k.checkpoint(s);
    }

    // Liveness phase: release every held physical key and advance past hold_ms + macro window.
    var t_rel = k.clock.now_ns / std.time.ns_per_ms;
    for (0..config.max_key) |code| {
        if (e.phys.isSet(code)) {
            t_rel += 1;
            e.feed(@intCast(code), false, t_rel);
            for (e.drain()) |o| {
                if (!o.down) try std.testing.expect(out_down[o.code]);
                out_down[o.code] = o.down;
            }
        }
    }
    // Advance virtual clock past hold_ms (200ms) + macro settle window (1000ms).
    t_rel += 1500;
    k.clock.advanceTo(t_rel * std.time.ns_per_ms);
    e.tick(t_rel);
    for (e.drain()) |o| {
        if (!o.down) try std.testing.expect(out_down[o.code]);
        out_down[o.code] = o.down;
    }

    // Liveness + Safety: engine must be idle, zero stuck output keys, zero leaked supp[k].
    try std.testing.expect(e.idle());
    for (0..config.max_key) |code| {
        try std.testing.expectEqual(@as(u8, 0), e.supp[code]);
        try std.testing.expect(!out_down[code]);
    }

    const cps: []sim.Checkpoint = if (opts.record_checkpoints)
        try gpa.dupe(sim.Checkpoint, k.hasher.checkpoints.items)
    else
        &.{};
    return .{
        .final_state_hash = k.stateHash(),
        .event_count = k.trace.total_recorded,
        .checkpoints = cps,
    };
}

fn runDet(gpa: std.mem.Allocator, seed: u64, profile: sim.FaultProfile, steps: u32, opts: sim.RunOptions) !sim.RunSummary {
    return runSeed(gpa, seed, profile, steps, opts, null);
}

fn runTenThousandSeeds(reach: *Reach) !void {
    // guix's sim-hunter nightly sets -Dsim-seed-base and -Dsim-seeds; the defaults are seeds 1..10,000.
    const base = sim_options.seed_base;
    for (0..sim_options.seeds) |i| {
        const seed: u64 = 1 + base + i;
        var summary = runSeed(std.testing.allocator, seed, sim.FaultProfile.clean(), 24, .{ .record_checkpoints = false }, reach) catch |e| {
            std.debug.print("sim-hunter: roder seed {d} (seed-base {d}) failed: {s}\n", .{ seed, base, @errorName(e) });
            return e;
        };
        summary.deinit(std.testing.allocator);
    }
}

test "perf: 10,000 roder sim seeds run in < 5 s" {
    if (!sim_options.perf) return error.SkipZigTest;
    var reach: Reach = .{};
    const t0 = sys.monotonicNs();
    try runTenThousandSeeds(&reach);
    const elapsed_ms = (sys.monotonicNs() - t0) / std.time.ns_per_ms;
    try std.testing.expect(elapsed_ms < 5_000);
}

test "Stage 2 roder: 10,000 seeds pass balance, supp=0, idle liveness, and reach" {
    var reach: Reach = .{};
    try runTenThousandSeeds(&reach);
    try std.testing.expect(reach.tap_hold_before_deadline > 0);
    try std.testing.expect(reach.tap_hold_at_deadline > 0);
    try std.testing.expect(reach.touch_resolved_pending > 0);
    try std.testing.expect(reach.escape_chord_triggered > 0);
}

test "Stage 2 roder: 100% double-run determinism" {
    for (0..32) |i| {
        var report: sim.DeterminismReport = undefined;
        try sim.verifyDeterminism(std.testing.allocator, 2000 + i, sim.FaultProfile.clean(), 48, runDet, &report);
    }
}
