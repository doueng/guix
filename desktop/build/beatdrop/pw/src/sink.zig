// SPDX-License-Identifier: GPL-2.0-or-later
//! What the bridge does with each PipeWire buffer, apart from PipeWire:
//! cut the stream into the daemon's period-sized packets, send silence
//! packets while paused or muted, reconnect (at most every 250 ms) when the
//! daemon goes away, and map the desktop volume slider to mvsc.
//! Mirrors SinkState in GravityLinux beatdropd's src/pw_sink.rs, with a
//! fixed buffer instead of a growing Vec.
const std = @import("std");
const ipc = @import("ipc.zig");
const assert = std.debug.assert;

/// PipeWire's channelVolumes are cubic (gain = slider^3); mvsc is the slider.
/// The average over channels, like the C shim; NaN or negative entries count as 0.
pub fn mvscFromVolumes(vols: []const f32) ?f32 {
    if (vols.len == 0) return null;
    var sum: f32 = 0;
    for (vols) |v| {
        if (std.math.isFinite(v) and v >= 0) sum += v;
    }
    const slider = std.math.cbrt(sum / @as(f32, @floatFromInt(vols.len)));
    if (!std.math.isFinite(slider) or slider < 0) return 0;
    return @min(slider, 1.0);
}

pub const reconnect_ms: u64 = 250;

/// Transport is a type with `connect() ?Hello`, `send(samples, mvsc, active,
/// muted) bool` and `close()`, so the tests can stand in for the daemon.
pub fn Sink(comptime Transport: type) type {
    return struct {
        const Self = @This();
        transport: Transport,
        connected: bool = false,
        period: u32 = 256,
        last_attempt_ms: ?u64 = null,
        accum: [2 * ipc.max_frames]f32 = undefined,
        accum_len: usize = 0,
        zeros: [2 * ipc.max_frames]f32 = @splat(0),
        sent_packets: u64 = 0,

        fn ensureConnected(self: *Self, now_ms: u64) bool {
            if (self.connected) return true;
            if (self.last_attempt_ms) |last| {
                if (now_ms -% last < reconnect_ms) return false;
            }
            self.last_attempt_ms = now_ms;
            const hello = self.transport.connect() orelse return false;
            assert(hello.period > 0 and hello.period <= ipc.max_frames);
            self.period = hello.period;
            self.accum_len = 0;
            self.connected = true;
            return true;
        }

        fn drop(self: *Self) void {
            self.transport.close();
            self.connected = false;
            self.accum_len = 0;
        }

        fn sendChunk(self: *Self, samples: []const f32, mvsc: f32, active: bool, muted: bool) void {
            if (!self.transport.send(samples, mvsc, active, muted)) {
                self.drop();
                return;
            }
            self.sent_packets += 1;
        }

        /// One PipeWire buffer: interleaved stereo f32, possibly empty.
        pub fn push(self: *Self, now_ms: u64, samples: []const f32, mvsc: f32, active: bool, muted: bool) void {
            assert(samples.len % 2 == 0);
            if (!self.ensureConnected(now_ms)) return;
            const chunk = 2 * @as(usize, self.period);
            if (!active or muted) {
                self.accum_len = 0;
                self.sendChunk(self.zeros[0..chunk], mvsc, active, muted);
                return;
            }
            var rest = samples;
            while (rest.len > 0 and self.connected) {
                const take = @min(rest.len, chunk - self.accum_len);
                @memcpy(self.accum[self.accum_len..][0..take], rest[0..take]);
                self.accum_len += take;
                rest = rest[take..];
                assert(self.accum_len <= chunk);
                if (self.accum_len == chunk) {
                    self.accum_len = 0;
                    self.sendChunk(self.accum[0..chunk], mvsc, true, false);
                }
            }
        }
    };
}

const Fake = struct {
    up: bool = true,
    fail_after: ?u32 = null,
    connects: u32 = 0,
    packets: u32 = 0,
    frames: u32 = 0,
    last_active: bool = false,
    last_muted: bool = false,
    last_first: f32 = -1,
    nonzero_while_idle: bool = false,

    pub fn connect(self: *Fake) ?ipc.Hello {
        if (!self.up) return null;
        self.connects += 1;
        return .{ .rate = 48000, .period = 4 };
    }
    pub fn send(self: *Fake, s: []const f32, mvsc: f32, active: bool, muted: bool) bool {
        _ = mvsc;
        if (self.fail_after) |n| if (self.packets >= n) return false;
        assert(s.len == 8);
        self.packets += 1;
        self.frames += @intCast(s.len / 2);
        self.last_active = active;
        self.last_muted = muted;
        self.last_first = s[0];
        if (!active or muted) {
            for (s) |x| if (x != 0) {
                self.nonzero_while_idle = true;
            };
        }
        return true;
    }
    pub fn close(self: *Fake) void {
        _ = self;
    }
};

test "buffers of any size become period-sized packets, in order" {
    const t = std.testing;
    var s = Sink(*Fake){ .transport = undefined };
    var fake = Fake{};
    s.transport = &fake;
    var samples: [2 * 11]f32 = undefined;
    for (&samples, 0..) |*x, i| x.* = @floatFromInt(i);
    s.push(0, samples[0..6], 1, true, false); // 3 frames: nothing yet
    try t.expectEqual(@as(u32, 0), fake.packets);
    s.push(0, samples[6..22], 1, true, false); // 8 more: 11 frames = 2 packets + 3 left
    try t.expectEqual(@as(u32, 2), fake.packets);
    try t.expectEqual(@as(f32, 8), fake.last_first); // packet 2 starts at frame 4
    try t.expectEqual(@as(usize, 6), s.accum_len);
}

test "pause and mute send silence and drop what was buffered" {
    const t = std.testing;
    var fake = Fake{};
    var s = Sink(*Fake){ .transport = &fake };
    s.push(0, &.{ 1, 1, 1, 1 }, 1, true, false);
    s.push(0, &.{}, 1, false, false);
    try t.expectEqual(@as(u32, 1), fake.packets);
    try t.expect(!fake.last_active);
    try t.expectEqual(@as(usize, 0), s.accum_len);
    s.push(0, &.{ 1, 1, 1, 1, 1, 1, 1, 1 }, 1, true, true);
    try t.expect(fake.last_muted);
    try t.expect(!fake.nonzero_while_idle);
}

test "a lost daemon is retried no more than every 250 ms" {
    const t = std.testing;
    var fake = Fake{ .fail_after = 1 };
    var s = Sink(*Fake){ .transport = &fake };
    s.push(0, &.{ 1, 1, 1, 1, 1, 1, 1, 1 }, 1, true, false);
    s.push(1, &.{ 1, 1, 1, 1, 1, 1, 1, 1 }, 1, true, false); // fails: drops
    try t.expect(!s.connected);
    fake.fail_after = null;
    s.push(100, &.{ 1, 1, 1, 1, 1, 1, 1, 1 }, 1, true, false);
    try t.expectEqual(@as(u32, 1), fake.connects);
    s.push(251, &.{ 1, 1, 1, 1, 1, 1, 1, 1 }, 1, true, false);
    try t.expectEqual(@as(u32, 2), fake.connects);
    try t.expectEqual(@as(u32, 2), fake.packets);
}

test "volume slider to mvsc" {
    const t = std.testing;
    try t.expectApproxEqAbs(@as(f32, 0.5), mvscFromVolumes(&.{ 0.125, 0.125 }).?, 1e-6);
    try t.expectApproxEqAbs(@as(f32, 0.5), mvscFromVolumes(&.{ 0.25, 0.0 }).?, 1e-6);
    try t.expectEqual(@as(f32, 1), mvscFromVolumes(&.{ 8, 8 }).?);
    try t.expectEqual(@as(f32, 0), mvscFromVolumes(&.{ std.math.nan(f32), -1 }).?);
    try t.expectEqual(@as(?f32, null), mvscFromVolumes(&.{}));
}
