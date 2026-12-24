//! A finger landing on the touchpad never moves the pointer; only a finger that
//! moves does. A landing above a resting thumb once threw the pointer up the screen.
const std = @import("std");
const sys = @import("sys");
const evdev = @import("evdev.zig");
const gesture = @import("gesture_malm");
const landings = @import("touch_landings.zig");

/// The most accel_gain can return: the curve's top (2.4 + 27.6) times its largest base.
const max_px_per_mm: f32 = 30.0 * 2.2;

const Contact = struct {
    id: i32,
    land: []const landings.Frame,
    dx: i32,
    dy: i32,

    /// The raw frame AGE frames after touch-down. A contact older than its
    /// recording trembles by one unit, as a resting finger does.
    fn at(c: Contact, age: usize) landings.Frame {
        var f = c.land[@min(age, c.land.len - 1)];
        f[1] = std.math.clamp(f[1] + c.dx, landings.x_min, landings.x_max);
        f[2] = std.math.clamp(f[2] + c.dy + @as(i32, @intCast(age % 2)), landings.y_min, landings.y_max);
        return f;
    }
};

/// Contact I is down in frames [from, to) on slot SLOT.
const Span = struct { c: Contact, slot: i32, from: usize, to: usize };

const Rig = struct {
    dev: evdev.EvdevDevice,
    out: [16]evdev.EmittedEvent = undefined,
    pointer: [2]f32 = .{ 0, 0 },

    fn init() Rig {
        var r: Rig = .{ .dev = .{
            .kind = .touchpad,
            .cal_x = .{ .min = landings.x_min, .max = landings.x_max, .res_per_mm = landings.x_res },
            .cal_y = .{ .min = landings.y_min, .max = landings.y_max, .res_per_mm = landings.y_res },
            .cal_major_res = 1600.0 / gesture.palm_major_mm,
            .cal_minor_res = 1600.0 / gesture.palm_major_mm,
        } };
        r.dev.tp.width_mm = r.dev.cal_x.spanMm();
        r.dev.tp.height_mm = r.dev.cal_y.spanMm();
        return r;
    }

    fn send(r: *Rig, ms: i64, kind: u16, code: u16, value: i32) void {
        const n = r.dev.processEvent(.{
            .tv_sec = @divTrunc(ms, 1000),
            .tv_usec = @mod(ms, 1000) * 1000,
            .type = kind,
            .code = code,
            .value = value,
        }, .{}, 0.55, true, &r.out);
        for (r.out[0..n]) |e| switch (e) {
            .pointer_motion => |m| {
                r.pointer[0] += m.dx;
                r.pointer[1] += m.dy;
            },
            else => {},
        };
    }
};

test "pbt: a finger landing on the touchpad never moves the pointer (recorded M1 landings)" {
    // Promise: in one frame the pointer moves no further than a finger did, at the
    // highest gain; a finger's own travel is the only source of motion. The bound comes
    // from the contacts sent, by tracking id, not from what segel makes of them.
    const Relation = enum { alone, over_resting, swap_slot, swap_id, together };
    var seed: u64 = 0x899;
    if (sys.getenv("SEGEL_TEST_SEED")) |v| seed = std.fmt.parseInt(u64, v, 0) catch seed;
    var prng = std.Random.DefaultPrng.init(seed);
    const rnd = prng.random();
    var reach = struct { alone: usize = 0, over_resting: usize = 0, swap_slot: usize = 0, swap_id: usize = 0, together: usize = 0, handover: usize = 0, thumb: usize = 0, typed: usize = 0, moved: usize = 0 }{};

    for (0..landings.all.len + 4000) |case| {
        // The first cases replay every landing as recorded.
        const as_recorded = case < landings.all.len;
        const rel: Relation = if (as_recorded) .alone else rnd.enumValue(Relation);
        const a: Contact = .{
            .id = 100,
            .land = landings.all[if (as_recorded) case else rnd.uintLessThan(usize, landings.all.len)],
            .dx = if (as_recorded) 0 else rnd.intRangeAtMost(i32, -4000, 4000),
            .dy = if (as_recorded) 0 else rnd.intRangeAtMost(i32, -4000, 4000),
        };
        const b: Contact = .{
            .id = 101,
            .land = landings.all[rnd.uintLessThan(usize, landings.all.len)],
            .dx = rnd.intRangeAtMost(i32, -4000, 4000),
            .dy = rnd.intRangeAtMost(i32, -4000, 4000),
        };
        const rest = rnd.intRangeAtMost(usize, 1, 60);
        const spans: [2]Span = .{
            .{ .c = a, .slot = 0, .from = 0, .to = switch (rel) {
                .alone => a.land.len,
                .swap_slot, .swap_id => rest,
                .over_resting, .together => rest + rnd.intRangeAtMost(usize, 1, 30),
            } },
            .{ .c = b, .slot = if (rel == .swap_id) 0 else 1, .from = switch (rel) {
                .alone => std.math.maxInt(usize),
                .together => 0,
                else => rest,
            }, .to = switch (rel) {
                .alone => 0,
                else => rest + rnd.intRangeAtMost(usize, 1, 30),
            } },
        };

        var rig = Rig.init();
        if (!as_recorded and rnd.uintLessThan(u8, 4) == 0) {
            rig.dev.tp.last_key_ms = 1000 - rnd.intRangeAtMost(i64, 0, 200);
            reach.typed += 1;
        }
        switch (rel) {
            inline else => |r| @field(reach, @tagName(r)) += 1,
        }

        const frames = 1 + @max(spans[0].to, spans[1].to);
        for (0..frames) |i| {
            const ms: i64 = 1000 + 8 * @as(i64, @intCast(i));
            var travel_mm: f32 = 0;
            for (spans) |s| {
                if (i == s.to) {
                    // A slot taken over in the same frame may skip its -1.
                    if (rel == .swap_id and s.c.id == a.id) continue;
                    rig.send(ms, evdev.EV_ABS, evdev.ABS_MT_SLOT, s.slot);
                    rig.send(ms, evdev.EV_ABS, evdev.ABS_MT_TRACKING_ID, -1);
                }
                if (i < s.from or i >= s.to) continue;
                const f = s.c.at(i - s.from);
                rig.send(ms, evdev.EV_ABS, evdev.ABS_MT_SLOT, s.slot);
                if (i == s.from) {
                    rig.send(ms, evdev.EV_ABS, evdev.ABS_MT_TRACKING_ID, s.c.id);
                } else {
                    const p = s.c.at(i - s.from - 1);
                    const x = @as(f32, @floatFromInt(f[1] - p[1])) / landings.x_res;
                    const y = @as(f32, @floatFromInt(f[2] - p[2])) / landings.y_res;
                    travel_mm = @max(travel_mm, @sqrt(x * x + y * y));
                }
                for ([_]u16{ evdev.ABS_MT_POSITION_X, evdev.ABS_MT_POSITION_Y, evdev.ABS_MT_TOUCH_MAJOR, evdev.ABS_MT_TOUCH_MINOR, evdev.ABS_MT_PRESSURE }, f[1..]) |code, v|
                    rig.send(ms, evdev.EV_ABS, code, v);
            }
            const fingers = rig.dev.tp.valid_fingers;
            rig.pointer = .{ 0, 0 };
            rig.send(ms, evdev.EV_SYN, evdev.SYN_REPORT, 0);
            const moved = @sqrt(rig.pointer[0] * rig.pointer[0] + rig.pointer[1] * rig.pointer[1]);
            if (moved > 1) reach.moved += 1;
            if (i > 0 and i == spans[1].from and fingers == 1 and rig.dev.tp.valid_fingers == 1) {
                reach.handover += 1;
                if (rel == .over_resting) reach.thumb += 1;
            }
            if (moved > travel_mm * max_px_per_mm + 0.05) {
                std.debug.print("PBT FAIL [landing]: SEGEL_TEST_SEED=0x{x} case={d} {t} frame={d}: fingers moved {d:.2} mm, pointer {d:.0},{d:.0} px\n", .{ seed, case, rel, i, travel_mm, rig.pointer[0], rig.pointer[1] });
                return error.PointerJumped;
            }
        }
    }
    inline for (@typeInfo(@TypeOf(reach)).@"struct".field_names) |f| {
        if (@field(reach, f) == 0) std.debug.print("never reached: {s}\n", .{f});
        try std.testing.expect(@field(reach, f) > 0);
    }
    if (sys.getenv("SEGEL_TEST_VERBOSE") != null) std.debug.print("{any}\n", .{reach});
}
