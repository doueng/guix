const std = @import("std");
const sys = @import("sys");
const gesture = @import("gesture_malm");

fn seed() u64 {
    if (sys.getenv("SEGEL_TEST_SEED")) |v| return std.fmt.parseInt(u64, v, 0) catch 0xacc;
    return 0xacc;
}

test "pbt: accel-gain is finite, positive and never falls as speed rises" {
    var prng = std.Random.DefaultPrng.init(seed());
    const rnd = prng.random();
    for (0..20000) |_| {
        const user = rnd.float(f32) * 1.4 - 0.2;
        const a = rnd.float(f32) * 1500.0 - 50.0;
        const b = a + rnd.float(f32) * 400.0;
        const ga = gesture.accel_gain(a, user);
        const gb = gesture.accel_gain(b, user);
        try std.testing.expect(std.math.isFinite(ga) and ga > 0);
        try std.testing.expect(gb >= ga - 1e-4);
    }
}

test "pbt: push-velocity is finite and non-negative for any frame sequence, even dt of zero" {
    var prng = std.Random.DefaultPrng.init(seed());
    const rnd = prng.random();
    for (0..2000) |_| {
        var st: gesture.TouchpadState = .{};
        for (0..12) |_| {
            const dx = rnd.float(f32) * 20.0 - 10.0;
            const dy = rnd.float(f32) * 20.0 - 10.0;
            const dt = if (rnd.boolean()) 0.0 else rnd.float(f32) * 0.05;
            const v = gesture.push_velocity(&st, dx, dy, @sqrt(dx * dx + dy * dy), dt);
            try std.testing.expect(std.math.isFinite(v) and v >= 0);
        }
    }
}

test "pbt: whole-px carry keeps the sub-pixel remainder instead of dropping it" {
    var prng = std.Random.DefaultPrng.init(seed());
    const rnd = prng.random();
    for (0..20000) |_| {
        var carry: f32 = 0;
        var want: f32 = 0;
        var got: f32 = 0;
        for (0..30) |_| {
            const step = rnd.float(f32) * 3.0 - 1.5;
            want += step;
            const t = carry + step;
            const o = gesture.whole_px(t);
            try std.testing.expectEqual(@trunc(t), o);
            carry = t - o;
            got += o;
            try std.testing.expect(@abs(carry) < 1.0);
        }
        try std.testing.expect(@abs(got + carry - want) < 1e-3);
    }
}
