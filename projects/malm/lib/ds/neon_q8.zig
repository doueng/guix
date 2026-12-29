//! Shared SIMD Q8_0 quantization/dequantization and tiled f16 transpose kernels
//! for ARM64 NEON (Apple M1 / Asahi) with portable vector fallback.
//!
//! Used by `eko` (Parakeet speech inference) and `ane-d` (ANE weight plane packing).
const std = @import("std");

pub const Q8_BLOCK = 32;
pub const Q8_BYTES = 34;

/// SIMD 4-wide Q8_0 quantization of `n` f32 elements (n must be a multiple of 32)
/// into 34-byte blocks (f16 scale + 32 i8 quants).
pub fn quantizeRowQ8(out: []u8, src: []const f32, n: usize) void {
    const nb = n / Q8_BLOCK;
    const Vec4 = @Vector(4, f32);
    const Vec4i = @Vector(4, i32);
    const zero: Vec4 = @splat(0.0);

    for (0..nb) |b| {
        const base = b * Q8_BLOCK;
        const s = src[base .. base + Q8_BLOCK];

        var vmax: Vec4 = zero;
        inline for (0..8) |k| {
            const v: Vec4 = s[k * 4 ..][0..4].*;
            vmax = @max(vmax, @abs(v));
        }
        const amax = @reduce(.Max, vmax);
        const d: f32 = amax / 127.0;
        const id: f32 = if (d != 0.0) 1.0 / d else 0.0;
        const vid: Vec4 = @splat(id);

        const dst = out[b * Q8_BYTES ..];
        const d16: f16 = @floatCast(d);
        const bits: u16 = @bitCast(d16);
        dst[0] = @truncate(bits);
        dst[1] = @truncate(bits >> 8);
        const q = dst[2..34];

        inline for (0..8) |k| {
            const v: Vec4 = s[k * 4 ..][0..4].*;
            const r: Vec4i = @intFromFloat(@round(v * vid));
            q[k * 4 + 0] = @bitCast(@as(i8, @intCast(r[0])));
            q[k * 4 + 1] = @bitCast(@as(i8, @intCast(r[1])));
            q[k * 4 + 2] = @bitCast(@as(i8, @intCast(r[2])));
            q[k * 4 + 3] = @bitCast(@as(i8, @intCast(r[3])));
        }
    }
}

/// Vectorized Q8_0 -> f16 dequantization of a single row of `k` elements
/// (k must be a multiple of 32).
pub fn dequantRowQ8ToF16(src_q8: []const u8, k: usize, out: []f16) void {
    const nb = k / Q8_BLOCK;
    const Vec8f = @Vector(8, f32);
    const Vec8h = @Vector(8, f16);
    const Vec8i = @Vector(8, i8);

    for (0..nb) |b| {
        const blk = src_q8[b * Q8_BYTES ..];
        const bits = std.mem.readInt(u16, blk[0..2], .little);
        const d: f32 = @floatCast(@as(f16, @bitCast(bits)));
        const vd: Vec8f = @splat(d);
        const qs: *const [32]i8 = @ptrCast(blk[2..34]);
        const dst = out[b * Q8_BLOCK ..];

        inline for (0..4) |g| {
            const qi: Vec8i = qs[g * 8 ..][0..8].*;
            const qf: Vec8f = @floatFromInt(qi);
            const h: Vec8h = @floatCast(qf * vd);
            dst[g * 8 ..][0..8].* = h;
        }
    }
}

/// Transposes an 8x8 tile of f16 values in registers using vector shuffles,
/// turning strided column scatters into contiguous vector stores.
pub inline fn transpose8x8F16(rows: [8]@Vector(8, f16)) [8]@Vector(8, f16) {
    const V = @Vector(8, f16);
    // Stage 1: 2x2 interleave (pairs)
    const a0: V = @shuffle(f16, rows[0], rows[1], [8]i32{ 0, -1, 1, -2, 2, -3, 3, -4 });
    const a1: V = @shuffle(f16, rows[0], rows[1], [8]i32{ 4, -5, 5, -6, 6, -7, 7, -8 });
    const a2: V = @shuffle(f16, rows[2], rows[3], [8]i32{ 0, -1, 1, -2, 2, -3, 3, -4 });
    const a3: V = @shuffle(f16, rows[2], rows[3], [8]i32{ 4, -5, 5, -6, 6, -7, 7, -8 });
    const a4: V = @shuffle(f16, rows[4], rows[5], [8]i32{ 0, -1, 1, -2, 2, -3, 3, -4 });
    const a5: V = @shuffle(f16, rows[4], rows[5], [8]i32{ 4, -5, 5, -6, 6, -7, 7, -8 });
    const a6: V = @shuffle(f16, rows[6], rows[7], [8]i32{ 0, -1, 1, -2, 2, -3, 3, -4 });
    const a7: V = @shuffle(f16, rows[6], rows[7], [8]i32{ 4, -5, 5, -6, 6, -7, 7, -8 });

    // Stage 2: 4x4 interleave (quads)
    const b0: V = @shuffle(f16, a0, a2, [8]i32{ 0, 1, -1, -2, 2, 3, -3, -4 });
    const b1: V = @shuffle(f16, a0, a2, [8]i32{ 4, 5, -5, -6, 6, 7, -7, -8 });
    const b2: V = @shuffle(f16, a1, a3, [8]i32{ 0, 1, -1, -2, 2, 3, -3, -4 });
    const b3: V = @shuffle(f16, a1, a3, [8]i32{ 4, 5, -5, -6, 6, 7, -7, -8 });
    const b4: V = @shuffle(f16, a4, a6, [8]i32{ 0, 1, -1, -2, 2, 3, -3, -4 });
    const b5: V = @shuffle(f16, a4, a6, [8]i32{ 4, 5, -5, -6, 6, 7, -7, -8 });
    const b6: V = @shuffle(f16, a5, a7, [8]i32{ 0, 1, -1, -2, 2, 3, -3, -4 });
    const b7: V = @shuffle(f16, a5, a7, [8]i32{ 4, 5, -5, -6, 6, 7, -7, -8 });

    // Stage 3: 8x8 interleave (octets)
    return .{
        @shuffle(f16, b0, b4, [8]i32{ 0, 1, 2, 3, -1, -2, -3, -4 }),
        @shuffle(f16, b0, b4, [8]i32{ 4, 5, 6, 7, -5, -6, -7, -8 }),
        @shuffle(f16, b1, b5, [8]i32{ 0, 1, 2, 3, -1, -2, -3, -4 }),
        @shuffle(f16, b1, b5, [8]i32{ 4, 5, 6, 7, -5, -6, -7, -8 }),
        @shuffle(f16, b2, b6, [8]i32{ 0, 1, 2, 3, -1, -2, -3, -4 }),
        @shuffle(f16, b2, b6, [8]i32{ 4, 5, 6, 7, -5, -6, -7, -8 }),
        @shuffle(f16, b3, b7, [8]i32{ 0, 1, 2, 3, -1, -2, -3, -4 }),
        @shuffle(f16, b3, b7, [8]i32{ 4, 5, 6, 7, -5, -6, -7, -8 }),
    };
}

test "quantizeRowQ8 and dequantRowQ8ToF16 roundtrip + transpose8x8F16 exact" {
    var src: [64]f32 = undefined;
    for (&src, 0..) |*x, i| x.* = (@as(f32, @floatFromInt(@as(i32, @intCast(i)) - 32))) * 0.125;
    var q8: [2 * Q8_BYTES]u8 = undefined;
    quantizeRowQ8(&q8, &src, 64);

    var dec: [64]f16 = undefined;
    dequantRowQ8ToF16(&q8, 64, &dec);
    for (src, dec) |orig, got| {
        try std.testing.expect(@abs(orig - @as(f32, @floatCast(got))) < 0.05);
    }

    var tile: [8]@Vector(8, f16) = undefined;
    for (0..8) |r| {
        var arr: [8]f16 = undefined;
        for (0..8) |c| arr[c] = @floatFromInt(r * 10 + c);
        tile[r] = arr;
    }
    const tr = transpose8x8F16(tile);
    for (0..8) |r| {
        const arr: [8]f16 = tr[r];
        for (0..8) |c| {
            try std.testing.expectEqual(@as(f16, @floatFromInt(c * 10 + r)), arr[c]);
        }
    }
}
