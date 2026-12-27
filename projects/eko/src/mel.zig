const std = @import("std");
const assert = std.debug.assert;
const limits = @import("limits.zig");
const Pool = @import("pool.zig");

const n_fft = limits.n_fft;
const half_fft = n_fft / 2;
const n_freq = limits.n_freq;
const n_mels = limits.n_mels;
const hop = limits.hop;
const pad = n_fft / 2;
const win_off = (n_fft - limits.win_length) / 2;
const win_k0 = win_off / 2;
const win_k1 = (win_off + limits.win_length) / 2;

const V4 = @Vector(4, f32);

pub const Frontend = struct {
    window: [n_fft]f32,
    fb: [n_mels][n_freq]f32,
    lo: [n_mels]u16,
    hi: [n_mels]u16,
    bitrev: [half_fft]u8,
    tw_re: [half_fft / 2]f32,
    tw_im: [half_fft / 2]f32,
    rtw_re: [half_fft / 2 + 1]f32,
    rtw_im: [half_fft / 2 + 1]f32,

    pub fn init(f: *Frontend) void {
        f.window = @splat(0);
        for (0..limits.win_length) |k| {
            const kk: f64 = @floatFromInt(k);
            f.window[win_off + k] = @floatCast(0.5 - 0.5 * @cos(2.0 * std.math.pi * kk / @as(f64, limits.win_length - 1)));
        }
        // Bit-reversal table for half_fft = 256 (8 bits).
        for (0..half_fft) |i| {
            f.bitrev[i] = @bitReverse(@as(u8, @intCast(i)));
        }
        for (0..half_fft / 2) |k| {
            const a = -2.0 * std.math.pi * @as(f64, @floatFromInt(k)) / @as(f64, half_fft);
            f.tw_re[k] = @floatCast(@cos(a));
            f.tw_im[k] = @floatCast(@sin(a));
        }
        for (0..half_fft / 2 + 1) |k| {
            const a = -2.0 * std.math.pi * @as(f64, @floatFromInt(k)) / @as(f64, n_fft);
            f.rtw_re[k] = @floatCast(@cos(a));
            f.rtw_im[k] = @floatCast(@sin(a));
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

    pub fn compute(f: *const Frontend, pcm: []const f32, out: []f32) usize {
        return f.computeImpl(null, pcm, out);
    }

    pub fn computePool(f: *const Frontend, pool: *Pool, pcm: []const f32, out: []f32) usize {
        return f.computeImpl(pool, pcm, out);
    }

    fn computeImpl(f: *const Frontend, pool: ?*Pool, pcm: []const f32, out: []f32) usize {
        assert(pcm.len >= pad + 1 and pcm.len <= limits.max_samples);
        const n = frames(pcm.len);
        assert(out.len >= n * n_mels);
        if (pool) |p| {
            if (n >= 64) {
                const tile_frames = 16;
                const tiles = (n + tile_frames - 1) / tile_frames;
                const fctx: FrameTile = .{ .f = f, .pcm = pcm, .out = out, .n = n, .tile = tile_frames };
                p.each(FrameTile, FrameTile.task, &fctx, tiles);
                const nctx: NormBins = .{ .out = out, .n = n };
                p.each(NormBins, NormBins.task, &nctx, n_mels / 16);
                return n;
            }
        }
        f.computeRange(pcm, out, 0, n);
        normalizeBins(out, n, 0, n_mels);
        return n;
    }

    const FrameTile = struct {
        f: *const Frontend,
        pcm: []const f32,
        out: []f32,
        n: usize,
        tile: usize,
        fn task(c: *const FrameTile, idx: usize) void {
            const t0 = idx * c.tile;
            const t1 = @min(t0 + c.tile, c.n);
            c.f.computeRange(c.pcm, c.out, t0, t1);
        }
    };

    const NormBins = struct {
        out: []f32,
        n: usize,
        fn task(c: *const NormBins, idx: usize) void {
            normalizeBins(c.out, c.n, idx * 16, (idx + 1) * 16);
        }
    };

    inline fn sampleF32(pcm: []const f32, i: usize) f32 {
        if (i < pad or i - pad >= pcm.len) return 0;
        const j = i - pad;
        const x = pcm[j];
        return if (j == 0) x else x - @as(f32, 0.97) * pcm[j - 1];
    }

    /// 4-frame lockstep half-size RFFT + sparse Mel filterbank + log.
    /// Packs 4 consecutive frames into the 4 SIMD lanes of `re`/`im` so every
    /// butterfly, unpack, power spectrum, and filterbank dot runs 4x wide with
    /// zero horizontal shuffles.
    fn computeRange(f: *const Frontend, pcm: []const f32, out: []f32, t0: usize, t1: usize) void {
        var t = t0;
        while (t < t1) : (t += 4) {
            const n_valid = @min(@as(usize, 4), t1 - t);
            const s0 = t * hop;
            const s1 = if (n_valid > 1) (t + 1) * hop else s0;
            const s2 = if (n_valid > 2) (t + 2) * hop else s0;
            const s3 = if (n_valid > 3) (t + 3) * hop else s0;

            var re: [half_fft]V4 = @splat(@splat(0));
            var im: [half_fft]V4 = @splat(@splat(0));

            // Window is zero outside [win_off .. win_off + win_length), i.e. k in [28..228).
            // Pack even samples into re[bitrev[k]] and odd samples into im[bitrev[k]].
            const interior = (s0 + win_off > pad) and (s3 + win_off + limits.win_length < pad + pcm.len);
            if (interior) {
                const pre_a: V4 = @splat(0.97);
                const p0 = s0 - pad;
                const p1 = s1 - pad;
                const p2 = s2 - pad;
                const p3 = s3 - pad;
                for (win_k0..win_k1) |k| {
                    const i = k * 2;
                    const br = f.bitrev[k];
                    const we: V4 = @splat(f.window[i]);
                    const wo: V4 = @splat(f.window[i + 1]);
                    const e_cur: V4 = .{ pcm[p0 + i], pcm[p1 + i], pcm[p2 + i], pcm[p3 + i] };
                    const e_prv: V4 = .{ pcm[p0 + i - 1], pcm[p1 + i - 1], pcm[p2 + i - 1], pcm[p3 + i - 1] };
                    const o_cur: V4 = .{ pcm[p0 + i + 1], pcm[p1 + i + 1], pcm[p2 + i + 1], pcm[p3 + i + 1] };
                    re[br] = (e_cur - pre_a * e_prv) * we;
                    im[br] = (o_cur - pre_a * e_cur) * wo;
                }
            } else {
                for (win_k0..win_k1) |k| {
                    const i = k * 2;
                    const br = f.bitrev[k];
                    const we: V4 = @splat(f.window[i]);
                    const wo: V4 = @splat(f.window[i + 1]);
                    const ev: V4 = .{ sampleF32(pcm, s0 + i), sampleF32(pcm, s1 + i), sampleF32(pcm, s2 + i), sampleF32(pcm, s3 + i) };
                    const od: V4 = .{ sampleF32(pcm, s0 + i + 1), sampleF32(pcm, s1 + i + 1), sampleF32(pcm, s2 + i + 1), sampleF32(pcm, s3 + i + 1) };
                    re[br] = ev * we;
                    im[br] = od * wo;
                }
            }

            // 256-point radix-2 DIF/DIT complex FFT across 4 frames in lockstep.
            var len: usize = 2;
            while (len <= half_fft) : (len <<= 1) {
                const half = len >> 1;
                const step = half_fft / len;
                var base: usize = 0;
                while (base < half_fft) : (base += len) {
                    if (half == 1) {
                        const ar = re[base];
                        const ai = im[base];
                        const br_v = re[base + 1];
                        const bi_v = im[base + 1];
                        re[base] = ar + br_v;
                        im[base] = ai + bi_v;
                        re[base + 1] = ar - br_v;
                        im[base + 1] = ai - bi_v;
                    } else {
                        for (0..half) |k| {
                            const wr: V4 = @splat(f.tw_re[k * step]);
                            const wi: V4 = @splat(f.tw_im[k * step]);
                            const a = base + k;
                            const b = a + half;
                            const br_v = re[b];
                            const bi_v = im[b];
                            const vr = br_v * wr - bi_v * wi;
                            const vi = br_v * wi + bi_v * wr;
                            re[b] = re[a] - vr;
                            im[b] = im[a] - vi;
                            re[a] += vr;
                            im[a] += vi;
                        }
                    }
                }
            }

            // Unpack 256-point complex FFT into 257-bin real power spectrum.
            var power: [n_freq]V4 = undefined;
            {
                const dc = re[0] + im[0];
                const nyq = re[0] - im[0];
                power[0] = dc * dc;
                power[half_fft] = nyq * nyq;
                const half_v: V4 = @splat(0.5);
                for (1..half_fft / 2) |k| {
                    const mk = half_fft - k;
                    const ar = re[k];
                    const ai = im[k];
                    const br_v = re[mk];
                    const bi_v = im[mk];
                    const er = (ar + br_v) * half_v;
                    const ei = (ai - bi_v) * half_v;
                    const or_v = (ai + bi_v) * half_v;
                    const oi = (br_v - ar) * half_v;
                    const wr: V4 = @splat(f.rtw_re[k]);
                    const wi: V4 = @splat(f.rtw_im[k]);
                    const tr = or_v * wr - oi * wi;
                    const ti = or_v * wi + oi * wr;
                    const xk_r = er + tr;
                    const xk_i = ei + ti;
                    const xm_r = er - tr;
                    const xm_i = ti - ei;
                    power[k] = xk_r * xk_r + xk_i * xk_i;
                    power[mk] = xm_r * xm_r + xm_i * xm_i;
                }
                const mid = half_fft / 2;
                power[mid] = re[mid] * re[mid] + im[mid] * im[mid];
            }

            // Sparse Mel filterbank + log (4 frames in lockstep).
            const eps: V4 = @splat(5.9604644775390625e-08);
            for (0..n_mels) |m| {
                var s: V4 = @splat(0);
                for (f.lo[m]..f.hi[m]) |k| {
                    s += @as(V4, @splat(f.fb[m][k])) * power[k];
                }
                const lv: V4 = @log(s + eps);
                const arr: [4]f32 = lv;
                for (0..n_valid) |lane| {
                    out[(t + lane) * n_mels + m] = arr[lane];
                }
            }
        }
    }
};

fn normalizeBins(x: []f32, n: usize, m0: usize, m1: usize) void {
    assert(n >= 3);
    const m_norm = n - 1;
    const inv_n = 1.0 / @as(f64, @floatFromInt(m_norm));
    const inv_nm1 = 1.0 / @as(f64, @floatFromInt(m_norm - 1));
    var m = m0;
    while (m + 4 <= m1) : (m += 4) {
        var sum: @Vector(4, f64) = @splat(0);
        for (0..m_norm) |t| {
            const v: V4 = x[t * n_mels + m ..][0..4].*;
            sum += @floatCast(v);
        }
        const mean = sum * @as(@Vector(4, f64), @splat(inv_n));
        var sq: @Vector(4, f64) = @splat(0);
        for (0..m_norm) |t| {
            const v: @Vector(4, f64) = @floatCast(@as(V4, x[t * n_mels + m ..][0..4].*));
            const d = v - mean;
            sq += d * d;
        }
        const mu_f: V4 = @floatCast(mean);
        const inv_f: V4 = .{
            @floatCast(1.0 / (@sqrt(sq[0] * inv_nm1) + 1e-5)),
            @floatCast(1.0 / (@sqrt(sq[1] * inv_nm1) + 1e-5)),
            @floatCast(1.0 / (@sqrt(sq[2] * inv_nm1) + 1e-5)),
            @floatCast(1.0 / (@sqrt(sq[3] * inv_nm1) + 1e-5)),
        };
        for (0..m_norm) |t| {
            const v: V4 = x[t * n_mels + m ..][0..4].*;
            x[t * n_mels + m ..][0..4].* = (v - mu_f) * inv_f;
        }
        x[m_norm * n_mels + m ..][0..4].* = @splat(0);
    }
    while (m < m1) : (m += 1) {
        var sum: f64 = 0;
        for (0..m_norm) |t| sum += x[t * n_mels + m];
        const mean = sum * inv_n;
        var sq: f64 = 0;
        for (0..m_norm) |t| {
            const d = x[t * n_mels + m] - mean;
            sq += d * d;
        }
        const inv = 1.0 / (@sqrt(sq * inv_nm1) + 1e-5);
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

fn refComputeF64(f: *const Frontend, pcm: []const f32, out: []f32) usize {
    const n = Frontend.frames(pcm.len);
    for (0..n) |t| {
        var re: [n_fft]f64 = undefined;
        var im: [n_fft]f64 = @splat(0);
        const start = t * hop;
        for (0..n_fft) |i| {
            const idx = start + i;
            const s: f64 = if (idx < pad or idx - pad >= pcm.len) 0 else blk: {
                const j = idx - pad;
                const x: f64 = pcm[j];
                break :blk if (j == 0) x else x - @as(f64, @as(f32, 0.97)) * @as(f64, pcm[j - 1]);
            };
            re[i] = s * @as(f64, f.window[i]);
        }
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
            var i: usize = 0;
            while (i < n_fft) : (i += len) {
                for (0..len / 2) |k| {
                    const ang = -2.0 * std.math.pi * @as(f64, @floatFromInt(k)) / @as(f64, @floatFromInt(len));
                    const wr = @cos(ang);
                    const wi = @sin(ang);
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
        var power: [n_freq]f32 = undefined;
        for (&power, 0..) |*p, k| p.* = @floatCast(re[k] * re[k] + im[k] * im[k]);
        for (0..n_mels) |m| {
            var s: f32 = 0;
            for (f.lo[m]..f.hi[m]) |k| s += f.fb[m][k] * power[k];
            out[t * n_mels + m] = @log(s + 5.9604644775390625e-08);
        }
    }
    normalizeBins(out, n, 0, n_mels);
    return n;
}

test "4-frame lockstep SIMD RFFT matches scalar f64 reference across ragged and parallel lengths" {
    var f: Frontend = undefined;
    f.init();
    var pool: Pool = undefined;
    try pool.start();
    defer pool.shutdown();

    var prng = std.Random.DefaultPrng.init(42);
    const rnd = prng.random();
    const gpa = std.testing.allocator;

    const lengths = [_]usize{ 400, 560, 800, 1120, 16000, 24320 };
    for (lengths) |n_samp| {
        const pcm = try gpa.alloc(f32, n_samp);
        defer gpa.free(pcm);
        for (pcm, 0..) |*s, i| {
            const tone: f32 = 0.3 * @sin(2.0 * std.math.pi * 1000.0 * @as(f32, @floatFromInt(i)) / 16000.0);
            s.* = tone + 0.1 * rnd.floatNorm(f32);
        }
        const nf = Frontend.frames(n_samp);
        const got = try gpa.alloc(f32, nf * n_mels);
        defer gpa.free(got);
        const want = try gpa.alloc(f32, nf * n_mels);
        defer gpa.free(want);

        try std.testing.expectEqual(nf, f.computePool(&pool, pcm, got));
        try std.testing.expectEqual(nf, refComputeF64(&f, pcm, want));
        var max_diff: f32 = 0;
        for (got, want) |a, b| max_diff = @max(max_diff, @abs(a - b));
        try std.testing.expect(max_diff < 5e-4);
    }
}
