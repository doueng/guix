//! The remapping state machine: physical key events in, output key events out.
//! Pure and static: no allocation and no syscalls, so the daemon, `keyway sim`,
//! the property tests and the Quint traces all run this same code.
const std = @import("std");
const assert = std.debug.assert;
const config = @import("config.zig");
const Config = config.Config;
const max_key = config.max_key;

pub const Out = struct { code: u16, down: bool };

/// Held keys whose action is the key itself carry this instead of an action.
const self_leaf: u16 = std.math.maxInt(u16);

const Held = struct {
    state: enum(u8) { up, pending, leaf } = .up,
    leaf: u16 = config.unmapped,
    /// Which of an unmod's modifiers it released, to press again on release.
    mask: u8 = 0,
};

const Pending = struct { key: u16, deadline: u64, action: u16 };
const Delayed = struct { due: u64, action: u16, step: u16 };

pub const max_stack = 8;
pub const max_delayed = 8;
pub const max_out = 1024;

pub const Engine = struct {
    cfg: *const Config,
    now: u64 = 0,
    /// The focused app, from :apps; 0 is base.
    app: u8 = 0,
    /// Output presses per key, and how many unmods hold it released.
    count: [max_key]u8 = [_]u8{0} ** max_key,
    supp: [max_key]u8 = [_]u8{0} ** max_key,
    /// When each output key was first pressed, to release modifiers in press
    /// order as kanata does.
    since: [max_key]u32 = [_]u32{0} ** max_key,
    clock: u32 = 0,
    held: [max_key]Held = [_]Held{.{}} ** max_key,
    phys: std.StaticBitSet(max_key) = std.StaticBitSet(max_key).initEmpty(),
    /// Layers held by :while-held keys, newest last.
    stack: [max_stack]struct { key: u16, layer: u8 } = undefined,
    stack_len: u8 = 0,
    pending: ?Pending = null,
    delayed: [max_delayed]Delayed = undefined,
    delayed_len: u8 = 0,
    out: [max_out]Out = undefined,
    out_len: u16 = 0,
    /// Set when the escape chord fired; the daemon ungrabs and clears it.
    escaped: bool = false,
    /// Macro tails dropped because the delay queue was full.
    dropped: u32 = 0,

    pub fn init(cfg: *const Config) Engine {
        return .{ .cfg = cfg };
    }

    /// Output events since the last drain.
    pub fn drain(e: *Engine) []const Out {
        const o = e.out[0..e.out_len];
        e.out_len = 0;
        return o;
    }

    /// True when no key is held and nothing waits, so the config can be swapped.
    pub fn idle(e: *const Engine) bool {
        return e.phys.count() == 0 and e.pending == null and e.delayed_len == 0 and e.stack_len == 0;
    }

    /// The earliest time tick() has work, or null.
    pub fn deadline(e: *const Engine) ?u64 {
        var d: ?u64 = if (e.pending) |p| p.deadline else null;
        for (e.delayed[0..e.delayed_len]) |x| {
            if (d == null or x.due < d.?) d = x.due;
        }
        return d;
    }

    pub fn feed(e: *Engine, code: u16, down: bool, t: u64) void {
        e.advance(t);
        if (code >= max_key) return;
        if (down) {
            if (e.phys.isSet(code)) return;
            e.phys.set(code);
            if (e.escapeHeld()) return e.escape();
            if (e.pending) |p| {
                if (p.key != code) e.resolveHold();
            }
            e.press(code);
        } else {
            if (!e.phys.isSet(code)) return;
            e.phys.unset(code);
            e.release(code);
        }
    }

    /// Time passes: tap-holds past their timeout hold, paused macros go on.
    pub fn tick(e: *Engine, t: u64) void {
        e.advance(t);
    }

    /// A finger touched the trackpad: a pending tap-hold is meant as a modifier.
    pub fn touch(e: *Engine, t: u64) void {
        e.advance(t);
        if (e.pending != null) e.resolveHold();
    }

    pub fn focus(e: *Engine, app: u8) void {
        assert(app < e.cfg.app_count);
        e.app = app;
    }

    /// Release every output key and forget all state, as the escape chord does.
    pub fn releaseAll(e: *Engine) void {
        for (0..max_key) |k| {
            if (e.count[k] > 0 and e.supp[k] == 0) e.emit(@intCast(k), false);
        }
        @memset(&e.count, 0);
        @memset(&e.supp, 0);
        @memset(&e.held, .{});
        e.stack_len = 0;
        e.pending = null;
        e.delayed_len = 0;
    }

    fn advance(e: *Engine, t: u64) void {
        if (t > e.now) e.now = t;
        if (e.pending) |p| {
            if (e.now >= p.deadline) e.resolveHold();
        }
        var i: u8 = 0;
        while (i < e.delayed_len) {
            const d = e.delayed[i];
            if (d.due <= e.now) {
                e.delayed[i] = e.delayed[e.delayed_len - 1];
                e.delayed_len -= 1;
                e.runMacro(d.action, d.step);
            } else i += 1;
        }
    }

    fn escapeHeld(e: *const Engine) bool {
        for (e.cfg.span(e.cfg.escape)) |k| {
            if (!e.phys.isSet(k)) return false;
        }
        return true;
    }

    fn escape(e: *Engine) void {
        e.releaseAll();
        e.escaped = true;
    }

    fn emit(e: *Engine, code: u16, down: bool) void {
        assert(e.out_len < max_out);
        e.out[e.out_len] = .{ .code = code, .down = down };
        e.out_len += 1;
    }

    fn outPress(e: *Engine, k: u16) void {
        assert(e.count[k] < 255);
        e.count[k] += 1;
        if (e.count[k] == 1) {
            e.clock += 1;
            e.since[k] = e.clock;
            if (e.supp[k] == 0) e.emit(k, true);
        }
    }

    fn outRelease(e: *Engine, k: u16) void {
        if (e.count[k] == 0) return;
        e.count[k] -= 1;
        if (e.count[k] == 0 and e.supp[k] == 0) e.emit(k, false);
    }

    fn anyHeld(e: *const Engine, mods: config.Span) bool {
        for (e.cfg.span(mods)) |m| {
            if (e.count[m] > 0) return true;
        }
        return false;
    }

    /// The newest held layer that maps K, else base; as kanata, which falls
    /// through every held layer before the first.
    fn lookup(e: *const Engine, k: u16) u16 {
        var i = e.stack_len;
        while (i > 0) {
            i -= 1;
            const a = e.cfg.layers[e.stack[i].layer][k];
            if (a != config.unmapped) return a;
        }
        return e.cfg.layers[0][k];
    }

    /// Fork and app choices made now, at press time, down to an action that holds.
    fn resolve(e: *const Engine, start: u16) u16 {
        var a = start;
        var depth: u8 = 0;
        while (depth < 8) : (depth += 1) {
            const act = e.cfg.action(a);
            switch (act.tag) {
                .fork => a = if (e.anyHeld(act.mods)) act.b else act.a,
                .app => {
                    var next = act.a;
                    for (e.cfg.cases[act.list.start..][0..act.list.len]) |c| {
                        if (c.app == e.app) next = c.action;
                    }
                    a = next;
                },
                else => return a,
            }
        }
        unreachable;
    }

    fn press(e: *Engine, k: u16) void {
        assert(e.held[k].state == .up);
        const a = e.lookup(k);
        if (a == config.unmapped) {
            e.held[k] = .{ .state = .leaf, .leaf = self_leaf };
            e.outPress(k);
            return;
        }
        switch (e.cfg.action(a).tag) {
            .tap_hold => {
                assert(e.pending == null);
                e.held[k] = .{ .state = .pending };
                // Released at exactly hold-ms is still a tap, as in kanata.
                e.pending = .{ .key = k, .deadline = e.now + e.cfg.hold_ms + 1, .action = a };
            },
            else => {
                const leaf = e.resolve(a);
                if (e.cfg.action(leaf).tag == .macro) {
                    e.held[k] = .{ .state = .leaf, .leaf = 0 };
                    e.runMacro(leaf, 0);
                } else {
                    e.held[k] = .{ .state = .leaf, .leaf = leaf, .mask = e.leafDown(k, leaf) };
                }
            },
        }
    }

    fn release(e: *Engine, k: u16) void {
        const h = e.held[k];
        e.held[k] = .{};
        switch (h.state) {
            .up => {},
            .pending => {
                const p = e.pending.?;
                assert(p.key == k);
                e.pending = null;
                const tap = e.resolve(e.cfg.action(p.action).a);
                const mask = e.leafDown(k, tap);
                e.leafUp(k, tap, mask);
            },
            .leaf => if (h.leaf == self_leaf) e.outRelease(k) else e.leafUp(k, h.leaf, h.mask),
        }
    }

    fn resolveHold(e: *Engine) void {
        const p = e.pending.?;
        e.pending = null;
        assert(e.held[p.key].state == .pending);
        const hold = e.resolve(e.cfg.action(p.action).b);
        e.held[p.key] = .{ .state = .leaf, .leaf = hold, .mask = e.leafDown(p.key, hold) };
    }

    /// Press what action LEAF holds for physical key K; returns the unmod mask.
    fn leafDown(e: *Engine, k: u16, leaf: u16) u8 {
        const act = e.cfg.action(leaf);
        switch (act.tag) {
            .none => {},
            .key => e.outPress(act.key),
            .chord => for (e.cfg.span(act.list)) |x| e.outPress(x),
            .while_held => {
                e.outPress(act.key);
                assert(e.stack_len < max_stack);
                e.stack[e.stack_len] = .{ .key = k, .layer = act.layer };
                e.stack_len += 1;
            },
            .unmod => {
                var mask: u8 = 0;
                var order: [config.max_mod_keys]u8 = undefined;
                const mods = e.cfg.span(act.mods);
                // Every listed modifier stays up while the key is held, also
                // one pressed meanwhile, as in kanata.
                for (e.modOrder(mods, &order)) |i| {
                    const m = mods[i];
                    if (e.count[m] > 0 and e.supp[m] == 0) e.emit(m, false);
                    assert(e.supp[m] < 255);
                    e.supp[m] += 1;
                    mask |= @as(u8, 1) << @intCast(i);
                }
                for (e.cfg.span(act.list)) |x| e.outPress(x);
                return mask;
            },
            .tap_hold, .fork, .app, .macro => unreachable,
        }
        return 0;
    }

    fn leafUp(e: *Engine, k: u16, leaf: u16, mask: u8) void {
        const act = e.cfg.action(leaf);
        switch (act.tag) {
            .none => {},
            .key => e.outRelease(act.key),
            .chord => for (e.cfg.span(act.list)) |x| e.outRelease(x),
            .while_held => {
                e.outRelease(act.key);
                var i: u8 = 0;
                while (i < e.stack_len) : (i += 1) {
                    if (e.stack[i].key == k) {
                        std.mem.copyForwards(@TypeOf(e.stack[0]), e.stack[i .. e.stack_len - 1], e.stack[i + 1 .. e.stack_len]);
                        e.stack_len -= 1;
                        break;
                    }
                }
            },
            .unmod => {
                for (e.cfg.span(act.list)) |x| e.outRelease(x);
                var order: [config.max_mod_keys]u8 = undefined;
                const mods = e.cfg.span(act.mods);
                for (e.modOrder(mods, &order)) |i| {
                    const m = mods[i];
                    if (mask & (@as(u8, 1) << @intCast(i)) != 0) {
                        assert(e.supp[m] > 0);
                        e.supp[m] -= 1;
                        if (e.supp[m] == 0 and e.count[m] > 0) e.emit(m, true);
                    }
                }
            },
            .tap_hold, .fork, .app, .macro => unreachable,
        }
    }

    /// Indices into MODS, oldest press first.
    fn modOrder(e: *const Engine, mods: []const u16, order: *[config.max_mod_keys]u8) []const u8 {
        assert(mods.len <= config.max_mod_keys);
        for (0..mods.len) |i| order[i] = @intCast(i);
        const Ctx = struct {
            e: *const Engine,
            mods: []const u16,
            fn lt(c: @This(), a: u8, b: u8) bool {
                return c.e.since[c.mods[a]] < c.e.since[c.mods[b]];
            }
        };
        std.sort.insertion(u8, order[0..mods.len], Ctx{ .e = e, .mods = mods }, Ctx.lt);
        return order[0..mods.len];
    }

    /// Tap each step of macro A from step I, until a pause, which it queues.
    fn runMacro(e: *Engine, a: u16, from: u16) void {
        const act = e.cfg.action(a);
        assert(act.tag == .macro);
        var i = from;
        while (i < act.list.len) : (i += 1) {
            const step = e.cfg.steps[act.list.start + i];
            if (step.ms > 0) {
                if (e.delayed_len == max_delayed) {
                    e.dropped += 1;
                    return;
                }
                e.delayed[e.delayed_len] = .{ .due = e.now + step.ms, .action = a, .step = i + 1 };
                e.delayed_len += 1;
                return;
            }
            const leaf = e.resolve(step.action);
            const mask = e.leafDown(0, leaf);
            e.leafUp(0, leaf, mask);
        }
    }
};
