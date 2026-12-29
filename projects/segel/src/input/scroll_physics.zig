//! macOS-style touchpad Phase 2 physics: exponential momentum scroll inertia,
//! UIScrollView logarithmic rubberband resistance, and damped spring rebound.
const std = @import("std");

/// Apple UIScrollView / macOS rubberband resistance:
///   f(x, d, c) = sign(x) * (|x| * d * c) / (d + c * |x|)
/// Strictly bounded in (-d, d), odd-symmetric, and smooth near 0 with slope c.
pub fn rubberband(x: f32, dim: f32, c: f32) f32 {
    if (!std.math.isFinite(x) or !std.math.isFinite(dim) or !std.math.isFinite(c)) return 0;
    if (dim <= 0 or c <= 0 or x == 0) return 0;
    const ax = @abs(x);
    const mag = (ax * dim * c) / (dim + c * ax);
    return if (x < 0) -mag else mag;
}

/// Critically/under-damped 1D rebound spring (semi-implicit Euler with sub-step
/// clamping so large frame gaps never diverge).
pub const Spring1D = struct {
    pos: f32 = 0,
    vel: f32 = 0,
    target: f32 = 0,
    stiffness: f32 = 240.0,
    damping: f32 = 28.0,

    pub fn settled(self: *const Spring1D) bool {
        return @abs(self.pos - self.target) < 0.25 and @abs(self.vel) < 0.5;
    }

    pub fn step(self: *Spring1D, dt_s: f32) bool {
        if (!std.math.isFinite(dt_s) or dt_s <= 0) return !self.settled();
        var rem = @min(dt_s, 0.1);
        while (rem > 0) {
            const h = @min(rem, 0.008);
            const acc = -self.stiffness * (self.pos - self.target) - self.damping * self.vel;
            self.vel += acc * h;
            self.pos += self.vel * h;
            rem -= h;
        }
        if (self.settled()) {
            self.pos = self.target;
            self.vel = 0;
            return false;
        }
        return true;
    }
};

pub const ScrollMomentum = struct {
    pub const default_tau_ms: f32 = 320.0;
    pub const min_launch_v: f32 = 0.06; // px/ms (~60 px/s)
    pub const stop_v: f32 = 0.008; // px/ms (~8 px/s)
    pub const max_v: f32 = 6.0; // px/ms (~6000 px/s)

    enabled: bool = false,
    coasting: bool = false,
    natural: bool = true,
    vx: f32 = 0, // px/ms
    vy: f32 = 0, // px/ms
    last_feed_ms: i64 = 0,
    last_tick_ms: i64 = 0,
    tau_ms: f32 = default_tau_ms,

    pub const TickOut = struct {
        dx: f32 = 0,
        dy: f32 = 0,
        natural: bool = true,
        stop_v: bool = false,
        stop_h: bool = false,
        active: bool = false,
    };

    pub fn feedFinger(self: *ScrollMomentum, dx: f32, dy: f32, natural: bool, now_ms: i64) void {
        if (!std.math.isFinite(dx) or !std.math.isFinite(dy)) return;
        self.coasting = false;
        self.natural = natural;
        const dt_raw = now_ms - self.last_feed_ms;
        if (self.last_feed_ms == 0 or dt_raw <= 0 or dt_raw > 80) {
            self.vx = std.math.clamp(dx / 16.0, -max_v, max_v);
            self.vy = std.math.clamp(dy / 16.0, -max_v, max_v);
            self.last_feed_ms = now_ms;
            return;
        }
        const dt: f32 = @floatFromInt(@max(dt_raw, 4));
        const inst_x = std.math.clamp(dx / dt, -max_v, max_v);
        const inst_y = std.math.clamp(dy / dt, -max_v, max_v);
        // Reset velocity on direction reversal so opposing gestures respond instantly.
        if (dx != 0 and (self.vx * inst_x) < 0) self.vx = 0;
        if (dy != 0 and (self.vy * inst_y) < 0) self.vy = 0;
        const alpha: f32 = 0.35;
        self.vx = std.math.clamp(self.vx * (1.0 - alpha) + inst_x * alpha, -max_v, max_v);
        self.vy = std.math.clamp(self.vy * (1.0 - alpha) + inst_y * alpha, -max_v, max_v);
        self.last_feed_ms = now_ms;
    }

    pub fn startCoast(self: *ScrollMomentum, vertical: bool, horizontal: bool, now_ms: i64) bool {
        if (!self.enabled) return false;
        if (now_ms - self.last_feed_ms > 90) {
            self.vx = 0;
            self.vy = 0;
            return false;
        }
        if (!vertical) self.vy = 0;
        if (!horizontal) self.vx = 0;
        if (@abs(self.vx) < min_launch_v) self.vx = 0;
        if (@abs(self.vy) < min_launch_v) self.vy = 0;
        if (self.vx == 0 and self.vy == 0) return false;
        self.coasting = true;
        self.last_tick_ms = now_ms;
        return true;
    }

    pub fn cancel(self: *ScrollMomentum) bool {
        const was = self.coasting;
        self.coasting = false;
        self.vx = 0;
        self.vy = 0;
        self.last_feed_ms = 0;
        return was;
    }

    pub fn tick(self: *ScrollMomentum, now_ms: i64) ?TickOut {
        if (!self.coasting) return null;
        const dt_i = now_ms - self.last_tick_ms;
        if (dt_i <= 0) return .{ .active = true, .natural = self.natural };
        const dt: f32 = @floatFromInt(@min(dt_i, 50));
        self.last_tick_ms = now_ms;
        const decay = @exp(-dt / self.tau_ms);
        // Exact integral of v0 * exp(-t / tau) over [0, dt].
        const scale = self.tau_ms * (1.0 - decay);
        const dx = self.vx * scale;
        const dy = self.vy * scale;
        const had_x = self.vx != 0;
        const had_y = self.vy != 0;
        self.vx *= decay;
        self.vy *= decay;
        var emit_stop_h = false;
        var emit_stop_v = false;
        if (had_x and @abs(self.vx) < stop_v) {
            self.vx = 0;
            emit_stop_h = true;
        }
        if (had_y and @abs(self.vy) < stop_v) {
            self.vy = 0;
            emit_stop_v = true;
        }
        self.coasting = (self.vx != 0 or self.vy != 0);
        return .{
            .dx = dx,
            .dy = dy,
            .natural = self.natural,
            .stop_v = emit_stop_v,
            .stop_h = emit_stop_h,
            .active = self.coasting,
        };
    }
};

test "PBT: rubberband is odd-symmetric, strictly monotone, and bounded below dim" {
    var prng = std.Random.DefaultPrng.init(0x70c4_b44d);
    const rng = prng.random();
    var saw_pos: usize = 0;
    var saw_neg: usize = 0;
    for (0..300) |_| {
        const dim = 50.0 + rng.float(f32) * 2000.0;
        const x1 = rng.float(f32) * dim * 4.0;
        const x2 = x1 + 0.5 + rng.float(f32) * 500.0;
        const f1 = rubberband(x1, dim, 0.55);
        const f2 = rubberband(x2, dim, 0.55);
        const fn1 = rubberband(-x1, dim, 0.55);
        try std.testing.expect(f1 >= 0 and f1 < dim);
        try std.testing.expect(f2 > f1 and f2 < dim);
        try std.testing.expect(@abs(f1 + fn1) < 1e-4);
        if (f1 > 0) saw_pos += 1;
        if (fn1 < 0) saw_neg += 1;
    }
    try std.testing.expectEqual(@as(f32, 0), rubberband(std.math.nan(f32), 100, 0.55));
    try std.testing.expect(saw_pos > 0 and saw_neg > 0);
}

test "PBT: ScrollMomentum decays monotonically to stop, resets on reversal, and cancels cleanly" {
    var prng = std.Random.DefaultPrng.init(0x5c20_11aa);
    const rng = prng.random();
    var saw_coast: usize = 0;
    var saw_reverse: usize = 0;
    var saw_cancel: usize = 0;
    for (0..120) |trial| {
        var sm: ScrollMomentum = .{ .enabled = true };
        var t: i64 = 1000;
        const dir: f32 = if (trial % 2 == 0) 1.0 else -1.0;
        const step_dy = dir * (4.0 + rng.float(f32) * 20.0);
        for (0..6) |_| {
            sm.feedFinger(0, step_dy, true, t);
            t += 11;
        }
        if (trial % 3 == 0) {
            sm.feedFinger(0, -step_dy * 0.5, true, t);
            try std.testing.expect(sm.vy * dir <= 0);
            saw_reverse += 1;
            continue;
        }
        try std.testing.expect(sm.startCoast(true, false, t));
        saw_coast += 1;
        if (trial % 5 == 0) {
            try std.testing.expect(sm.cancel());
            try std.testing.expect(!sm.coasting);
            try std.testing.expectEqual(@as(?ScrollMomentum.TickOut, null), sm.tick(t + 16));
            saw_cancel += 1;
            continue;
        }
        var prev_mag: f32 = std.math.inf(f32);
        var stopped = false;
        var steps: usize = 0;
        while (steps < 400) : (steps += 1) {
            t += 16;
            const out = sm.tick(t) orelse break;
            const mag = @abs(out.dy);
            try std.testing.expect(mag <= prev_mag + 1e-4);
            prev_mag = mag;
            if (out.stop_v) {
                stopped = true;
                break;
            }
        }
        try std.testing.expect(stopped and !sm.coasting);
    }
    try std.testing.expect(saw_coast > 0 and saw_reverse > 0 and saw_cancel > 0);
}

test "Spring1D converges to target from arbitrary displacement" {
    var sp: Spring1D = .{ .pos = 180.0, .vel = 400.0, .target = 0.0 };
    var steps: usize = 0;
    while (sp.step(0.016) and steps < 200) : (steps += 1) {}
    try std.testing.expect(sp.settled());
    try std.testing.expectEqual(@as(f32, 0.0), sp.pos);
}
