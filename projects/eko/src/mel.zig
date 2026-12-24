//! NeMo's log-mel front end for Parakeet, as transcribe.cpp computes it:
//! pre-emphasis 0.97, zero padding of n_fft/2 on each side, a symmetric
//! Hann window of 400 centred in a 512-point FFT (fp64), power spectrum,
//! 128 Slaney mel bands to 8 kHz, log(x + 2^-24), then per-band
//! normalisation over all but the last frame (unbiased std + 1e-5), the
//! last frame zeroed as NeMo masks it.
const std = @import("std");
const assert = std.debug.assert;
const limits = @import("limits.zig");

const n_fft = limits.n_fft;
const n_freq = limits.n_freq;
const n_mels = limits.n_mels;
const hop = limits.hop;
const pad = n_fft / 2;

pub const Frontend = struct {
    window: [n_fft]f64,
    /// [mel][freq]; each band is non-zero only in [lo, hi).
    fb: [n_mels][n_freq]f32,
    lo: [n_mels]u16,
    hi: [n_mels]u16,
    twiddle_re: [n_fft / 2]f64,
    twiddle_im: [n_fft / 2]f64,

    pub fn init(f: *Frontend) void {
        f.window = @splat(0);
        const off = (n_fft - limits.win_length) / 2;
        for (0..limits.win_length) |k| {
            const kk: f64 = @floatFromInt(k);
            f.window[off + k] = 0.5 - 0.5 * @cos(2.0 * std.math.pi * kk / @as(f64, limits.win_length - 1));
        }
        for (0..n_fft / 2) |k| {
            const a = -2.0 * std.math.pi * @as(f64, @floatFromInt(k)) / n_fft;
            f.twiddle_re[k] = @cos(a);
            f.twiddle_im[k] = @sin(a);
        }
        buildFilterbank(f);
    }

    fn buildFilterbank(f: *Frontend) void {
        var hz: [n_mels + 2]f64 = undefined;
        const mmin = hzToMel(0);
        const mmax = hzToMel(8000);
        for (&hz, 0..) |*h, m| h.* = melToHz(mmin + (mmax - mmin) * @as(f64, @floatFromInt(m)) / (n_mels + 1));
        for (0..n_mels) |m| {
            const enorm = 2.0 / (hz[m + 2] - hz[m]);
            var lo: u16 = n_freq;
            var hi: u16 = 0;
            for (0..n_freq) |k| {
                const fk = @as(f64, limits.sample_rate) * @as(f64, @floatFromInt(k)) / n_fft;
                const lower = (fk - hz[m]) / (hz[m + 1] - hz[m]);
                const upper = (hz[m + 2] - fk) / (hz[m + 2] - hz[m + 1]);
                const w = @max(0.0, @min(lower, upper));
                f.fb[m][k] = @floatCast(w * enorm);
                if (f.fb[m][k] != 0) {
                    lo = @min(lo, @as(u16, @intCast(k)));
                    hi = @max(hi, @as(u16, @intCast(k + 1)));
                }
            }
            if (hi == 0) lo = 0;
            f.lo[m] = lo;
            f.hi[m] = hi;
        }
    }

    pub fn frames(n_samples: usize) usize {
        return n_samples / hop + 1;
    }

    /// Writes [frames][n_mels] into out and returns the frame count.
    /// pcm is 16 kHz mono in [-1, 1].
    pub fn compute(f: *const Frontend, pcm: []const f32, out: []f32) usize {
        assert(pcm.len >= pad + 1 and pcm.len <= limits.max_samples);
        const n = frames(pcm.len);
        assert(out.len >= n * n_mels);
        for (0..n) |t| f.frame(pcm, t, out[t * n_mels ..][0..n_mels]);
        normalize(out, n);
        return n;
    }

    /// The pre-emphasised, zero-padded signal at padded index i.
    inline fn sample(pcm: []const f32, i: usize) f64 {
        if (i < pad or i - pad >= pcm.len) return 0;
        const j = i - pad;
        const x: f64 = pcm[j];
        return if (j == 0) x else x - @as(f64, @as(f32, 0.97)) * @as(f64, pcm[j - 1]);
    }

    fn frame(f: *const Frontend, pcm: []const f32, t: usize, out: []f32) void {
        var re: [n_fft]f64 = undefined;
        var im: [n_fft]f64 = @splat(0);
        const start = t * hop;
        for (0..n_fft) |i| re[i] = sample(pcm, start + i) * f.window[i];
        f.fft(&re, &im);
        var power: [n_freq]f32 = undefined;
        for (&power, 0..) |*p, k| p.* = @floatCast(re[k] * re[k] + im[k] * im[k]);
        for (0..n_mels) |m| {
            var s: f32 = 0;
            for (f.lo[m]..f.hi[m]) |k| s += f.fb[m][k] * power[k];
            out[m] = @log(s + 5.9604644775390625e-08);
        }
    }

    fn fft(f: *const Frontend, re: *[n_fft]f64, im: *[n_fft]f64) void {
        var j: usize = 0;
        for (1..n_fft) |i| {
            var bit: usize = n_fft >> 1;
            while (j & bit != 0) : (bit >>= 1) j ^= bit;
            j ^= bit;
            if (i < j) {
                std.mem.swap(f64, &re[i], &re[j]);
                std.mem.swap(f64, &im[i], &im[j]);
            }
        }
        var len: usize = 2;
        while (len <= n_fft) : (len <<= 1) {
            const step = n_fft / len;
            var i: usize = 0;
            while (i < n_fft) : (i += len) {
                for (0..len / 2) |k| {
                    const wr = f.twiddle_re[k * step];
                    const wi = f.twiddle_im[k * step];
                    const a = i + k;
                    const b = a + len / 2;
                    const vr = re[b] * wr - im[b] * wi;
                    const vi = re[b] * wi + im[b] * wr;
                    re[b] = re[a] - vr;
                    im[b] = im[a] - vi;
                    re[a] += vr;
                    im[a] += vi;
                }
            }
        }
    }
};

fn normalize(x: []f32, n: usize) void {
    assert(n >= 3);
    const m_norm = n - 1;
    for (0..n_mels) |m| {
        var sum: f64 = 0;
        for (0..m_norm) |t| sum += x[t * n_mels + m];
        const mean = sum / @as(f64, @floatFromInt(m_norm));
        var sq: f64 = 0;
        for (0..m_norm) |t| {
            const d = x[t * n_mels + m] - mean;
            sq += d * d;
        }
        const inv = 1.0 / (@sqrt(sq / @as(f64, @floatFromInt(m_norm - 1))) + 1e-5);
        for (0..m_norm) |t| x[t * n_mels + m] = @floatCast((x[t * n_mels + m] - mean) * inv);
        x[m_norm * n_mels + m] = 0;
    }
}

fn hzToMel(hz: f64) f64 {
    const fsp = 200.0 / 3.0;
    const min_log_hz = 1000.0;
    const logstep = @log(6.4) / 27.0;
    if (hz < min_log_hz) return hz / fsp;
    return min_log_hz / fsp + @log(hz / min_log_hz) / logstep;
}

fn melToHz(mel: f64) f64 {
    const fsp = 200.0 / 3.0;
    const min_log_hz = 1000.0;
    const logstep = @log(6.4) / 27.0;
    const min_log_mel = min_log_hz / fsp;
    if (mel < min_log_mel) return mel * fsp;
    return min_log_hz * @exp(logstep * (mel - min_log_mel));
}

test "a 1 kHz tone peaks in the band holding 1 kHz" {
    var f: Frontend = undefined;
    f.init();
    var pcm: [16000]f32 = undefined;
    for (&pcm, 0..) |*s, i| s.* = 0.5 * @sin(2.0 * std.math.pi * 1000.0 * @as(f32, @floatFromInt(i)) / 16000.0);
    try std.testing.expectEqual(@as(usize, 101), Frontend.frames(pcm.len));
    var row: [n_mels]f32 = undefined;
    f.frame(&pcm, 50, &row);
    var best: usize = 0;
    for (row, 0..) |v, m| {
        if (v > row[best]) best = m;
    }
    try std.testing.expect(f.lo[best] <= 32 and f.hi[best] > 32); // bin 32 = 1000 Hz
}
