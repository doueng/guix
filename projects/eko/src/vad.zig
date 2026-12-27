const std = @import("std");
const limits = @import("limits.zig");

/// 20 ms frame at 16 kHz (matches Blood Hex `hex_dsp/pause.blood`).
pub const frame_samples = limits.sample_rate / 50; // 320
const speech_margin_db: f32 = 12.0;
const quiet_margin_db: f32 = 4.0;
const min_speech_db: f32 = -55.0;
const quiet_min_db: f32 = -70.0;
const lowest_floor_db: f32 = -90.0;
/// ~3 dB/s at 50 frames/s: drops instantly on quieter frames, rises slowly across speech.
const floor_rise_db_per_frame: f32 = 0.06;

pub const FrameClass = struct {
    quiet: bool,
    speech: bool,
};

pub fn levelDb(frame: []const f32) f32 {
    if (frame.len == 0) return lowest_floor_db;
    var sum_sq: f64 = 0;
    for (frame) |s| sum_sq += @as(f64, s) * @as(f64, s);
    const rms = @sqrt(sum_sq / @as(f64, @floatFromInt(frame.len)));
    if (rms <= 1e-10) return lowest_floor_db;
    return @floatCast(20.0 * @log10(rms));
}

pub const SpeechFrames = struct {
    floor_db: f32 = 0.0,
    has_floor: bool = false,

    pub fn classify(sf: *SpeechFrames, frame: []const f32) FrameClass {
        const lvl = levelDb(frame);
        const fl = if (sf.has_floor and lvl >= sf.floor_db)
            sf.floor_db + floor_rise_db_per_frame
        else
            @max(lvl, lowest_floor_db);
        sf.has_floor = true;
        sf.floor_db = fl;
        const speech_thresh = @max(fl + speech_margin_db, min_speech_db);
        const quiet_thresh = @max(@max(fl, lowest_floor_db) + quiet_margin_db, quiet_min_db);
        return .{
            .quiet = lvl <= quiet_thresh,
            .speech = lvl > speech_thresh,
        };
    }
};

/// Adaptive noise-floor tracker for live push-to-talk dictation.
/// Tracks confirmed speech, contiguous trailing quiet samples, and speech during release tail.
pub const Tracker = struct {
    sf: SpeechFrames = .{},
    buf: [frame_samples]f32 = @splat(0),
    buf_len: usize = 0,
    heard_speech: bool = false,
    quiet_samples: usize = 0,
    tail_speech_samples: usize = 0,
    last_quiet: bool = true,
    last_speech: bool = false,

    pub fn push(tr: *Tracker, samples: []const f32, in_tail: bool) void {
        var off: usize = 0;
        while (off < samples.len) {
            const take = @min(samples.len - off, frame_samples - tr.buf_len);
            @memcpy(tr.buf[tr.buf_len..][0..take], samples[off..][0..take]);
            tr.buf_len += take;
            off += take;
            if (tr.buf_len == frame_samples) {
                const c = tr.sf.classify(&tr.buf);
                tr.last_quiet = c.quiet;
                tr.last_speech = c.speech;
                if (c.speech) {
                    tr.heard_speech = true;
                    tr.quiet_samples = 0;
                    if (in_tail) tr.tail_speech_samples += frame_samples;
                } else if (c.quiet and tr.heard_speech) {
                    tr.quiet_samples += frame_samples;
                    if (in_tail) tr.tail_speech_samples = 0;
                } else {
                    // Ambiguous frame (soft consonant): never credit as quiet silence.
                    tr.quiet_samples = 0;
                    if (in_tail) tr.tail_speech_samples = 0;
                }
                tr.buf_len = 0;
            }
        }
    }

    pub fn quietMs(tr: *const Tracker) u64 {
        return tr.quiet_samples / (limits.sample_rate / 1000);
    }

    /// Speech-aware release tail in ms: credits pre-release silence while
    /// keeping enough margin to drain PipeWire's 20 ms capture quantum.
    pub fn adaptiveTailMs(tr: *const Tracker, base_ms: u64) u64 {
        const q_ms = tr.quietMs();
        if (q_ms >= 120) return @min(base_ms, 25);
        if (q_ms >= 60) return @min(base_ms, 50);
        return base_ms;
    }
};

test "adaptive noise floor separates quiet, speech, and credits pre-release silence" {
    var tr: Tracker = .{};
    var quiet_frame: [frame_samples]f32 = @splat(0.0001);
    var speech_frame: [frame_samples]f32 = undefined;
    for (&speech_frame, 0..) |*s, i| {
        s.* = 0.25 * @sin(2.0 * std.math.pi * 440.0 * @as(f32, @floatFromInt(i)) / 16000.0);
    }

    // Initial room noise does not count as speech or pre-release silence credit.
    for (0..5) |_| tr.push(&quiet_frame, false);
    try std.testing.expect(!tr.heard_speech);
    try std.testing.expectEqual(@as(u64, 80), tr.adaptiveTailMs(80));

    // Speech activates heard_speech and keeps full tail.
    for (0..10) |_| tr.push(&speech_frame, false);
    try std.testing.expect(tr.heard_speech);
    try std.testing.expectEqual(@as(u64, 0), tr.quietMs());
    try std.testing.expectEqual(@as(u64, 80), tr.adaptiveTailMs(80));

    // 3 quiet frames (60 ms) credit down to 50 ms.
    for (0..3) |_| tr.push(&quiet_frame, false);
    try std.testing.expectEqual(@as(u64, 60), tr.quietMs());
    try std.testing.expectEqual(@as(u64, 50), tr.adaptiveTailMs(80));

    // 3 more quiet frames (120 ms total) credit down to 25 ms.
    for (0..3) |_| tr.push(&quiet_frame, false);
    try std.testing.expectEqual(@as(u64, 120), tr.quietMs());
    try std.testing.expectEqual(@as(u64, 25), tr.adaptiveTailMs(80));

    // Resumed speech resets quiet credit back to full 80 ms.
    tr.push(&speech_frame, false);
    try std.testing.expectEqual(@as(u64, 0), tr.quietMs());
    try std.testing.expectEqual(@as(u64, 80), tr.adaptiveTailMs(80));
}
