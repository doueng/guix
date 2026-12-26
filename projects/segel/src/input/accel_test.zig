const std = @import("std");
const sys = @import("sys");
const gesture = @import("gesture_malm");

fn seed() u64 {
    if (sys.getenv("SEGEL_TEST_SEED")) |v| return std.fmt.parseInt(u64, v, 0) catch 0xacc;
    return 0xacc;
}

test "pbt: accel-gain and scroll-gain are finite, positive, bounded and monotone in speed" {
    var prng = std.Random.DefaultPrng.init(seed());
    const rnd = prng.random();
    var reach = struct {
        neg_speed: usize = 0,
        high_clamp: usize = 0,
        low_user: usize = 0,
        high_user: usize = 0,
        strict_rise: usize = 0,
    }{};

    for (0..10000) |_| {
        const user = rnd.float(f32) * 2.4 - 0.4;
        const a = rnd.float(f32) * 1500.0 - 50.0;
        const b = a + rnd.float(f32) * 400.0;
        if (a < 0) reach.neg_speed += 1;
        if (b > 1200.0) reach.high_clamp += 1;
        if (0.55 + user * 1.15 < 0.35) reach.low_user += 1;
        if (0.55 + user * 1.15 > 2.2) reach.high_user += 1;

        const ga = gesture.accel_gain(a, user);
        const gb = gesture.accel_gain(b, user);
        try std.testing.expect(std.math.isFinite(ga) and ga > 0);
        try std.testing.expect(std.math.isFinite(gb) and gb >= ga - 1e-4);
        // Bounded ceiling: curve < 30.0, clamped_base <= 2.2
        try std.testing.expect(gb <= 30.0 * 2.2 + 1e-3);
        if (a >= 0 and b <= 1200.0 and b - a > 10.0 and gb > ga + 1e-3) reach.strict_rise += 1;

        const sa = gesture.scroll_gain(a);
        const sb = gesture.scroll_gain(b);
        try std.testing.expect(std.math.isFinite(sa) and sa > 0);
        try std.testing.expect(std.math.isFinite(sb) and sb >= sa - 1e-4);
        try std.testing.expect(sb <= 23.8 + 1e-3);
    }

    try std.testing.expect(reach.neg_speed > 0);
    try std.testing.expect(reach.high_clamp > 0);
    try std.testing.expect(reach.low_user > 0);
    try std.testing.expect(reach.high_user > 0);
    try std.testing.expect(reach.strict_rise > 0);
}

test "pbt: push-velocity is finite, damps jittery sub-8ms dt, and resets on reversal" {
    var prng = std.Random.DefaultPrng.init(seed() ^ 0x51);
    const rnd = prng.random();
    var reach = struct {
        jitter_dt: usize = 0,
        normal_dt: usize = 0,
        reversed: usize = 0,
        full_window: usize = 0,
    }{};

    for (0..2000) |_| {
        var st: gesture.TouchpadState = .{};
        for (0..12) |_| {
            const dx = rnd.float(f32) * 20.0 - 10.0;
            const dy = rnd.float(f32) * 20.0 - 10.0;
            const dist = @sqrt(dx * dx + dy * dy);
            const dt = if (rnd.uintLessThan(u8, 3) == 0)
                rnd.float(f32) * 0.0079
            else
                0.008 + rnd.float(f32) * 0.04;
            const prev_dx = st.vel_prev_dx;
            const prev_dy = st.vel_prev_dy;
            const prev_count = st.vel_count;

            const v = gesture.push_velocity(&st, dx, dy, dist, dt);
            try std.testing.expect(std.math.isFinite(v) and v >= 0);

            if (dt < 0.008) {
                reach.jitter_dt += 1;
                // Flooring dt at 8ms bounds single-frame speed to dist / 0.008.
                if (st.vel_count == 1) {
                    try std.testing.expectApproxEqAbs(dist / 0.008, v, 1e-2);
                }
            } else {
                reach.normal_dt += 1;
            }
            if (prev_count > 0 and (dx * prev_dx + dy * prev_dy) < 0.0) {
                reach.reversed += 1;
                try std.testing.expectEqual(@as(u8, 1), st.vel_count);
            }
            if (st.vel_count == 4) reach.full_window += 1;
        }
    }

    try std.testing.expect(reach.jitter_dt > 0);
    try std.testing.expect(reach.normal_dt > 0);
    try std.testing.expect(reach.reversed > 0);
    try std.testing.expect(reach.full_window > 0);
}

test "pbt: slow pointer motion preserves sub-pixel f32 deltas without integer truncation" {
    var prng = std.Random.DefaultPrng.init(seed() ^ 0x99);
    const rnd = prng.random();
    var reach = struct {
        fractional_dx: usize = 0,
        micro_jitter: usize = 0,
    }{};

    for (0..500) |_| {
        var st: gesture.TouchpadState = .{};
        st.width_mm = 115.0;
        st.height_mm = 75.0;
        var x: f32 = 40.0 + rnd.float(f32) * 30.0;
        var y: f32 = 20.0 + rnd.float(f32) * 20.0;
        var now_ms: i64 = 1000;

        // Touch down at center (safe from edge/thumb zones).
        st.slots[0] = .{
            .active = true,
            .just_touched = true,
            .tracking_id = 1,
            .x_mm = x,
            .y_mm = y,
            .major_mm = 6.0,
            .minor_mm = 6.0,
            .pressure = 30,
        };
        _ = gesture.commit_frame_ex(&st, now_ms, 0.008, 0.5, 1.0, false, 180, true, true, false);

        // Slow continuous drift: 0.02..0.15 mm per 8ms frame -> sub-pixel pointer output.
        for (0..25) |_| {
            now_ms += 8;
            const step_x = 0.02 + rnd.float(f32) * 0.13;
            const step_y = (rnd.float(f32) - 0.5) * 0.08;
            x += step_x;
            y += step_y;
            st.slots[0].x_mm = x;
            st.slots[0].y_mm = y;
            const d = gesture.commit_frame_ex(&st, now_ms, 0.008, 0.5, 1.0, false, 180, true, true, false);
            try std.testing.expectEqual(gesture.GestureKind.pointer, d.gesture);
            try std.testing.expect(std.math.isFinite(d.dx) and std.math.isFinite(d.dy));
            // Positive x motion always advances pointer in +x (never quantized away to 0).
            try std.testing.expect(d.dx > 0.0);
            if (@abs(d.dx - @trunc(d.dx)) > 1e-3) reach.fractional_dx += 1;
            const dist = @sqrt(step_x * step_x + step_y * step_y);
            if (dist < gesture.micro_jitter_mm) reach.micro_jitter += 1;
        }
    }

    try std.testing.expect(reach.fractional_dx > 0);
    try std.testing.expect(reach.micro_jitter > 0);
}
