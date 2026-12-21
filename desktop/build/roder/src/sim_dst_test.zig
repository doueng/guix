//! Stage 2 DST harness for roder/src/engine.zig over virke.sim
//! (docs/deterministic-sim-design.html). A Rig plays the daemon's part around
//! the engine (grab, ungrab, SYN_DROPPED resync, restart, focus updates), and
//! the fault rates come from a virke Swarm FaultProfile.
//!
//! Verifies across 10,000 seeds, a quarter clean and the rest Swarm faults:
//!   - Safety: output key down/up strictly balanced; supp[k] == 0 when no unmod
//!     held; no output dropped; nothing stays down after an ungrab or restart.
//!   - Tap-hold timing: a tick 1 ms before the deadline leaves the key pending,
//!     a tick at the deadline or a trackpad touch resolves it as hold (lctl).
//!   - Liveness: within hold_ms + max_macro_ms of releasing all physical keys,
//!     engine.idle() == true and zero stuck output keys.
//!   - Reach ('sometimes'): each Reach field below counts an outcome read from
//!     engine state (pending, held, app, output, idle) before and after a step,
//!     never a fault or step the harness merely chose.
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

const key_caps: u16 = 58;
const key_lctl: u16 = 29;
const key_esc: u16 = 1;
const key_ins: u16 = 110;
const key_t: u16 = 20;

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
    still_pending_before_deadline: u64 = 0,
    hold_at_deadline: u64 = 0,
    touch_resolved_pending: u64 = 0,
    tap_resolved: u64 = 0,
    layer_entered: u64 = 0,
    layer_exited: u64 = 0,
    unmod_fired: u64 = 0,
    app_scoped_none: u64 = 0,
    app_scoped_unmod: u64 = 0,
    escape_chord_triggered: u64 = 0,
    resync_released: u64 = 0,
    ungrab_released: u64 = 0,
    regrabbed_idle: u64 = 0,
    restart_released: u64 = 0,
    focus_drop_corrected: u64 = 0,
    focus_delay_applied: u64 = 0,
    stall_resolved_hold: u64 = 0,
};

/// Per-step chances, in ppm, of the faults the daemon meets, read from the
/// Swarm profile's closest fault class.
const Faults = struct {
    /// The kernel drops a key event and the daemon sees SYN_DROPPED, then
    /// resyncs: releases go to the engine for keys no longer down.
    drop_event: u32,
    /// A focus update from the compositor is lost, or arrives late.
    focus_drop: u32,
    focus_delay: u32,
    /// `roder ungrab` over the socket; `roder grab` regrabs once keys are up.
    ungrab: u32,
    /// The primary device's read fails: cleanup, exit, Shepherd starts a fresh daemon.
    restart: u32,
    /// The machine sleeps for a minute between two events.
    stall: u32,

    fn of(p: sim.FaultProfile) Faults {
        return .{
            .drop_event = p.partial_write_ppm,
            .focus_drop = p.would_block_ppm,
            .focus_delay = p.ipc_spike_ppm,
            .ungrab = p.broken_pipe_ppm,
            .restart = p.actor_sigkill_ppm + p.crash_before_fsync_ppm,
            .stall = p.wall_clock_jump_ppm,
        };
    }
};

/// The daemon's part around the engine, as daemon.zig does it.
const Rig = struct {
    cfg: *const config.Config,
    e: engine.Engine,
    rng: *sim.RngTree,
    f: Faults,
    reach: ?*Reach,
    hw: [config.max_key]bool = @splat(false),
    out_down: [config.max_key]bool = @splat(false),
    grabbed: bool = true,
    want_grab: bool = true,
    /// The app the engine was last told about; t in :cmd is :none in the terminal.
    app: u8 = 0,
    terminal: u8,
    /// A focus update was lost while the engine's app differed from it.
    stale: bool = false,
    late_focus: ?u8 = null,
    late_steps: u32 = 0,

    fn count(r: *Rig, comptime field: []const u8) void {
        if (r.reach) |p| @field(p, field) += 1;
    }

    /// Applies the engine's output to the app's view of the keys.
    fn drain(r: *Rig) ![]const engine.Out {
        try std.testing.expectEqual(@as(u32, 0), r.e.m.dropped);
        const outs = r.e.drain();
        for (outs) |o| {
            try std.testing.expect(o.code < config.max_key);
            // Never a down for a key already down, nor an up for one that isn't.
            try std.testing.expect(r.out_down[o.code] != o.down);
            r.out_down[o.code] = o.down;
        }
        return outs;
    }

    fn nothingDown(r: *const Rig) !void {
        for (r.out_down) |d| try std.testing.expect(!d);
    }

    fn anyHw(r: *const Rig) bool {
        for (r.hw) |d| if (d) return true;
        return false;
    }

    /// One key event from the hardware.
    fn key(r: *Rig, code: u16, down: bool, t: u64) !void {
        if (r.hw[code] == down) return;
        r.hw[code] = down;
        if (!r.grabbed) {
            // watchEscape: the chord asks for a grab again.
            if (down and r.hw[29] and r.hw[57] and r.hw[1]) r.want_grab = true;
            return;
        }
        if (r.rng.chance(r.f.drop_event)) return r.resync(t);
        const pend = r.e.m.pending;
        const layer = r.e.topLayer();
        r.e.feed(code, down, t);
        const outs = try r.drain();
        if (!down) if (pend) |p| if (p.key == code) {
            try std.testing.expect(r.e.m.pending == null);
            if (outHas(outs, key_esc, true) and outHas(outs, key_esc, false)) r.count("tap_resolved");
        };
        if (down and code == key_t and layer != null) {
            try std.testing.expectEqual(r.app != r.terminal, outHas(outs, key_t, true));
            if (r.app == r.terminal) r.count("app_scoped_none") else r.count("app_scoped_unmod");
        }
        const now_layer = r.e.topLayer();
        if (layer == null and now_layer != null) r.count("layer_entered");
        if (layer != null and now_layer == null) r.count("layer_exited");
        if (outHas(outs, key_ins, true)) {
            // :unmod :meta lifts meta while ins goes out.
            try std.testing.expect(!r.out_down[125]);
            r.count("unmod_fired");
        }
        if (r.e.takeEscaped()) {
            r.count("escape_chord_triggered");
            r.want_grab = false;
            try r.ungrab();
        }
    }

    /// SYN_DROPPED: daemon.zig resync releases what the hardware no longer holds.
    fn resync(r: *Rig, t: u64) !void {
        var released = false;
        for (0..config.max_key) |k| if (r.e.isDown(@intCast(k)) and !r.hw[k]) {
            r.e.feed(@intCast(k), false, t);
            released = true;
        };
        _ = try r.drain();
        if (released) r.count("resync_released");
    }

    /// daemon.zig ungrab: release everything, forget the keys still down.
    fn ungrab(r: *Rig) !void {
        const held = r.anyOut();
        r.e.releaseAll();
        r.e.forgetPhys();
        _ = try r.drain();
        try r.nothingDown();
        try std.testing.expect(r.e.idle());
        r.grabbed = false;
        if (held) r.count("ungrab_released");
    }

    fn anyOut(r: *const Rig) bool {
        for (r.out_down) |d| if (d) return true;
        return false;
    }

    /// daemon.zig tryGrab: only once every key is up. The engine must be idle
    /// then, or a reload would wait for keys it never sees released.
    fn tryGrab(r: *Rig) !void {
        if (r.grabbed or !r.want_grab or r.anyHw()) return;
        try std.testing.expect(r.e.idle());
        r.grabbed = true;
        r.count("regrabbed_idle");
    }

    /// daemon.zig cleanup and exit, then a fresh daemon that grabs once keys are up.
    fn restart(r: *Rig) !void {
        const held = r.anyOut();
        r.e.releaseAll();
        _ = try r.drain();
        try r.nothingDown();
        const app = r.e.m.app;
        r.e = engine.Engine.init(r.cfg);
        try r.setApp(app);
        r.grabbed = false;
        r.want_grab = true;
        if (held) r.count("restart_released");
    }

    fn focus(r: *Rig, app: u8) !void {
        if (r.rng.chance(r.f.focus_drop)) {
            // The engine keeps a stale app until a later update arrives.
            if (r.e.m.app != app) r.stale = true;
            return;
        }
        if (r.late_focus == null and r.rng.chance(r.f.focus_delay)) {
            r.late_focus = app;
            r.late_steps = @intCast(r.rng.range(1, 5));
            return;
        }
        try r.setApp(app);
    }

    fn setApp(r: *Rig, app: u8) !void {
        const before = r.e.m.app;
        r.e.focus(app);
        try std.testing.expectEqual(app, r.e.m.app);
        r.app = app;
        if (r.stale and before != app) {
            r.stale = false;
            r.count("focus_drop_corrected");
        }
    }

    fn lateFocus(r: *Rig) !void {
        const app = r.late_focus orelse return;
        if (r.late_steps > 0) {
            r.late_steps -= 1;
            return;
        }
        r.late_focus = null;
        const before = r.e.m.app;
        try r.setApp(app);
        if (before != app) r.count("focus_delay_applied");
    }

    /// A pending tap-hold was settled as hold: lctl is down for the app.
    fn heldAsHold(r: *Rig, p: anytype) !void {
        try std.testing.expect(r.e.m.pending == null);
        try std.testing.expectEqual(.leaf, r.e.m.held[p.key].state);
        try std.testing.expect(r.out_down[key_lctl]);
    }
};

fn outHas(outs: []const engine.Out, code: u16, down: bool) bool {
    for (outs) |o| if (o.code == code and o.down == down) return true;
    return false;
}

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

    var rng = k.forkRng("roder-keys");
    var fault_rng = k.forkRng("roder-faults");
    var r: Rig = .{ .cfg = &cfg, .e = engine.Engine.init(&cfg), .rng = &fault_rng, .f = Faults.of(profile), .reach = reach, .terminal = cfg.appNamed("terminal").? };
    const ms = std.time.ns_per_ms;

    var s: u32 = 0;
    while (s < steps) : (s += 1) {
        try r.lateFocus();
        try r.tryGrab();
        // Advance virtual clock, sometimes landing right on engine.deadline().
        const now_ms: u64 = k.clock.now_ns / ms;
        if (r.rng.chance(r.f.stall)) {
            // On wake the daemon's timer fires: a hold pending across the
            // stall settles as hold.
            const pend = r.e.m.pending;
            k.clock.advanceBy(60_000 * ms);
            r.e.tick(k.clock.now_ns / ms);
            _ = try r.drain();
            if (pend) |p| {
                try r.heldAsHold(p);
                r.count("stall_resolved_hold");
            }
        } else if (r.e.deadline()) |dl| {
            const pend = r.e.m.pending;
            switch (rng.range(0, 4)) {
                0 => if (dl > now_ms) {
                    k.clock.advanceTo(dl * ms);
                    r.e.tick(dl);
                    _ = try r.drain();
                    if (pend) |p| {
                        try r.heldAsHold(p);
                        r.count("hold_at_deadline");
                    }
                },
                1 => if (dl > now_ms + 1) {
                    k.clock.advanceTo((dl - 1) * ms);
                    r.e.tick(dl - 1);
                    try std.testing.expectEqual(@as(usize, 0), (try r.drain()).len);
                    if (pend) |p| {
                        try std.testing.expectEqual(p, r.e.m.pending.?);
                        r.count("still_pending_before_deadline");
                    }
                },
                2 => {
                    // A trackpad touch settles a pending tap-hold as hold.
                    k.clock.advanceBy(rng.range(1, 30) * ms);
                    r.e.touch(k.clock.now_ns / ms);
                    _ = try r.drain();
                    if (pend) |p| {
                        try r.heldAsHold(p);
                        r.count("touch_resolved_pending");
                    }
                },
                else => k.clock.advanceBy(rng.range(1, 50) * ms),
            }
        } else {
            k.clock.advanceBy(rng.range(1, 50) * ms);
        }

        const t_ms = k.clock.now_ns / ms;
        switch (rng.range(0, 12)) {
            0 => try r.focus(@intCast(rng.range(0, cfg.t.app_count))),
            1 => {
                // The escape chord (:lctl + :spc + :esc), often mid-unmod.
                if (r.e.isDown(125) or rng.range(0, 4) == 0) {
                    try r.key(29, true, t_ms);
                    try r.key(57, true, t_ms + 1);
                    try r.key(1, true, t_ms + 2);
                    try r.key(1, false, t_ms + 3);
                    try r.key(57, false, t_ms + 4);
                    try r.key(29, false, t_ms + 5);
                    k.clock.advanceBy(6 * ms);
                }
            },
            2 => if (r.rng.chance(r.f.ungrab) and r.grabbed) {
                r.want_grab = false;
                try r.ungrab();
            } else if (r.rng.chance(r.f.restart)) {
                try r.restart();
            } else if (!r.grabbed and !r.want_grab and rng.range(0, 2) == 0) {
                r.want_grab = true; // `roder grab`
            },
            else => {
                const code = test_keys[@intCast(rng.range(0, test_keys.len))];
                try r.key(code, !r.hw[code], t_ms);
            },
        }
        for (r.out_down, 0..) |d, code| if (d) {
            _ = k.recordEvent(1, 1, 0, @intCast(code), 1);
        };

        k.hasher.updateU64(r.e.m.app);
        k.hasher.updateU64(r.e.physCount());
        k.hasher.updateU64(@intFromBool(r.grabbed));
        if (opts.record_checkpoints) try k.checkpoint(s);
    }

    // Liveness phase: release every held key and advance past hold_ms + macro window.
    r.f = std.mem.zeroes(Faults);
    var t_rel = k.clock.now_ns / ms;
    for (0..config.max_key) |code| if (r.hw[code]) {
        t_rel += 1;
        try r.key(@intCast(code), false, t_rel);
    };
    try r.lateFocus();
    // Advance virtual clock past hold_ms (200ms) + macro settle window (1000ms).
    t_rel += 1500;
    k.clock.advanceTo(t_rel * ms);
    r.e.tick(t_rel);
    _ = try r.drain();

    // Liveness + Safety: engine must be idle, zero stuck output keys, zero leaked supp[k].
    try std.testing.expect(r.e.idle());
    try r.nothingDown();
    for (r.e.m.supp) |n| try std.testing.expectEqual(@as(u8, 0), n);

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

/// A quarter of the seeds run clean, the rest draw a Swarm fault profile.
fn profileFor(seed: u64) sim.FaultProfile {
    if (seed % 4 == 0) return sim.FaultProfile.clean();
    var rng = sim.RngTree.init(seed).fork("roder-swarm");
    return sim.FaultProfile.swarmDraw(&rng);
}

fn runTenThousandSeeds(reach: *Reach) !void {
    // guix's sim-hunter nightly sets -Dsim-seed-base and -Dsim-seeds; the defaults are seeds 1..10,000.
    const base = sim_options.seed_base;
    for (0..sim_options.seeds) |i| {
        const seed: u64 = 1 + base + i;
        const profile = profileFor(seed);
        var summary = runSeed(std.testing.allocator, seed, profile, 24, .{ .record_checkpoints = false }, reach) catch |e| {
            std.debug.print("sim-hunter: roder seed {d} (seed-base {d}, profile {s}) failed: {s}\n", .{ seed, base, profile.nameSlice(), @errorName(e) });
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

test "Stage 2 roder: 10,000 seeds pass balance, supp=0, tap-hold timing, faults, idle liveness, and reach" {
    var reach: Reach = .{};
    try runTenThousandSeeds(&reach);
    var missed = false;
    std.debug.print("sim reach: {any}\n", .{reach});
    inline for (comptime std.meta.fieldNames(Reach)) |name| {
        const n = @field(reach, name);
        if (sim_options.seeds >= 1000 and n == 0) {
            std.debug.print("sim reach: {s} never happened\n", .{name});
            missed = true;
        }
    }
    try std.testing.expect(!missed);
}

test "Stage 2 roder: 100% double-run determinism" {
    for (0..32) |i| {
        const seed = 2000 + i;
        var report: sim.DeterminismReport = undefined;
        try sim.verifyDeterminism(std.testing.allocator, seed, profileFor(seed), 48, runDet, &report);
    }
}
