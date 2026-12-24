//! NEON compute kernels for the M1 (ARMv8.4 with dotprod and FHM).
//!
//! Matrices are row-major with the reduced dimension contiguous, as the
//! GGUF stores them: a weight W is [out][in], an activation X is [T][in],
//! and Y = X W^T is [T][out]. Q8_0 weights are dotted against activations
//! quantized to Q8_0 per row (as ggml's CPU backend does) with SDOT; F16
//! weights against F16 activations with FMLAL into f32 accumulators.
const std = @import("std");
const assert = std.debug.assert;
const Pool = @import("pool.zig");

pub const BlockQ8 = extern struct {
    d: f16,
    qs: [32]i8,
};
comptime {
    assert(@sizeOf(BlockQ8) == 34);
}

const V4 = @Vector(4, f32);
const I4 = @Vector(4, i32);
const B16 = @Vector(16, i8);
const H8 = @Vector(8, f16);

inline fn sdot(acc: I4, a: B16, b: B16) I4 {
    return asm ("sdot %[acc].4s, %[a].16b, %[b].16b"
        : [acc] "=w" (-> I4),
        : [a] "w" (a),
          [b] "w" (b),
          [_] "0" (acc),
    );
}

inline fn fmlal(acc: V4, a: H8, b: H8) V4 {
    return asm ("fmlal %[acc].4s, %[a].4h, %[b].4h"
        : [acc] "=w" (-> V4),
        : [a] "w" (a),
          [b] "w" (b),
          [_] "0" (acc),
    );
}

inline fn fmlal2(acc: V4, a: H8, b: H8) V4 {
    return asm ("fmlal2 %[acc].4s, %[a].4h, %[b].4h"
        : [acc] "=w" (-> V4),
        : [a] "w" (a),
          [b] "w" (b),
          [_] "0" (acc),
    );
}

inline fn load(comptime V: type, p: anytype) V {
    return @as(*align(1) const V, @ptrCast(p)).*;
}

/// Quantizes one row to Q8_0 (32 values per block, one f16 scale).
pub fn quantizeRow(x: []const f32, out: []BlockQ8) void {
    assert(x.len == out.len * 32);
    for (out, 0..) |*b, i| {
        const v = x[i * 32 ..][0..32];
        var amax: f32 = 0;
        for (v) |e| amax = @max(amax, @abs(e));
        const d = amax / 127.0;
        const id: f32 = if (d != 0) 1.0 / d else 0;
        b.d = @floatCast(d);
        for (v, &b.qs) |e, *q| q.* = @intFromFloat(@round(e * id));
    }
}

pub const Q8Weight = struct {
    /// [rows][cols/32] blocks.
    blocks: []const BlockQ8,
    rows: usize,
    cols: usize,

    pub fn row(w: Q8Weight, r: usize) []const BlockQ8 {
        const n = w.cols / 32;
        return w.blocks[r * n ..][0..n];
    }
};

pub const F16Weight = struct {
    data: []const f16,
    rows: usize,
    cols: usize,
};

inline fn pairAdd(a: I4, b: I4) I4 {
    const ev = @shuffle(i32, a, b, @Vector(4, i32){ 0, 2, -1, -3 });
    const od = @shuffle(i32, a, b, @Vector(4, i32){ 1, 3, -2, -4 });
    return ev + od;
}

/// Four weight rows against C activation rows over nb blocks; out[c] holds
/// the four rows' dots. The 4x4-lane SDOT sums fold into one vector per
/// activation row (ADDP), so each block costs one convert and one FMA per
/// row of x, with the four weight scales as a vector.
inline fn microQ8(comptime C: usize, w: [4][*]const BlockQ8, x: [C][*]const BlockQ8, nb: usize) [C]V4 {
    var acc: [C]V4 = @splat(@splat(0));
    var b: usize = 0;
    while (b < nb) : (b += 1) {
        var wl: [4]B16 = undefined;
        var wh: [4]B16 = undefined;
        inline for (0..4) |r| {
            wl[r] = load(B16, &w[r][b].qs[0]);
            wh[r] = load(B16, &w[r][b].qs[16]);
        }
        const wd: V4 = @floatCast(@Vector(4, f16){ w[0][b].d, w[1][b].d, w[2][b].d, w[3][b].d });
        inline for (0..C) |c| {
            const xl = load(B16, &x[c][b].qs[0]);
            const xh = load(B16, &x[c][b].qs[16]);
            var s: [4]I4 = undefined;
            inline for (0..4) |r| s[r] = sdot(sdot(@splat(0), wl[r], xl), wh[r], xh);
            const p = pairAdd(pairAdd(s[0], s[1]), pairAdd(s[2], s[3]));
            acc[c] += @as(V4, @floatFromInt(p)) * (wd * @as(V4, @splat(@as(f32, x[c][b].d))));
        }
    }
    return acc;
}

/// One weight row against one activation row.
inline fn dotQ8(w: [*]const BlockQ8, x: [*]const BlockQ8, nb: usize) f32 {
    var acc: V4 = @splat(0);
    var b: usize = 0;
    while (b < nb) : (b += 1) {
        const s = sdot(sdot(@splat(0), load(B16, &w[b].qs[0]), load(B16, &x[b].qs[0])), load(B16, &w[b].qs[16]), load(B16, &x[b].qs[16]));
        acc += @as(V4, @floatFromInt(s)) * @as(V4, @splat(@as(f32, w[b].d) * @as(f32, x[b].d)));
    }
    return @reduce(.Add, acc);
}

inline fn microF16(comptime R: usize, comptime C: usize, w: [R][*]const f16, x: [C][*]const f16, n: usize) [R][C]f32 {
    var acc: [R][C]V4 = @splat(@splat(@splat(0)));
    var i: usize = 0;
    while (i < n) : (i += 8) {
        var wv: [R]H8 = undefined;
        inline for (0..R) |r| wv[r] = load(H8, w[r] + i);
        inline for (0..C) |c| {
            const xv = load(H8, x[c] + i);
            inline for (0..R) |r| acc[r][c] = fmlal2(fmlal(acc[r][c], wv[r], xv), wv[r], xv);
        }
    }
    var out: [R][C]f32 = undefined;
    inline for (0..R) |r| inline for (0..C) |c| {
        out[r][c] = @reduce(.Add, acc[r][c]);
    };
    return out;
}

/// Output rows per task: 16 Q8_0 rows of 1024 are 17 KB, so a task's
/// weights stay in L1 while every activation row streams past them.
pub const rows_per_task = 16;

pub const MatmulQ8 = struct {
    w: Q8Weight,
    bias: ?[]const f32,
    x: []const BlockQ8, // [t][cols/32]
    t: usize,
    y: []f32, // [t][ldy], written at column offset y_off
    ldy: usize,

    fn task(m: *const MatmulQ8, index: usize) void {
        const r0 = index * rows_per_task;
        const r1 = @min(r0 + rows_per_task, m.w.rows);
        const nb = m.w.cols / 32;
        var r = r0;
        while (r < r1) {
            if (r + 4 <= r1) {
                m.rows(4, r, nb);
                r += 4;
            } else {
                m.rows(1, r, nb);
                r += 1;
            }
        }
    }

    inline fn rows(m: *const MatmulQ8, comptime R: usize, r: usize, nb: usize) void {
        if (R == 1) {
            for (0..m.t) |t| m.store(t, r, dotQ8(m.w.row(r).ptr, m.x[t * nb ..].ptr, nb));
            return;
        }
        var w: [4][*]const BlockQ8 = undefined;
        inline for (0..4) |i| w[i] = m.w.row(r + i).ptr;
        var t: usize = 0;
        while (t + 4 <= m.t) : (t += 4) {
            const out = microQ8(4, w, .{ m.x[t * nb ..].ptr, m.x[(t + 1) * nb ..].ptr, m.x[(t + 2) * nb ..].ptr, m.x[(t + 3) * nb ..].ptr }, nb);
            inline for (0..4) |c| m.store4(t + c, r, out[c]);
        }
        while (t < m.t) : (t += 1) {
            const out = microQ8(1, w, .{m.x[t * nb ..].ptr}, nb);
            m.store4(t, r, out[0]);
        }
    }

    inline fn store4(m: *const MatmulQ8, t: usize, r: usize, v: V4) void {
        const b: V4 = if (m.bias) |bias| load(V4, bias[r..].ptr) else @splat(0);
        m.y[t * m.ldy + r ..][0..4].* = v + b;
    }

    inline fn store(m: *const MatmulQ8, t: usize, r: usize, v: f32) void {
        m.y[t * m.ldy + r] = v + if (m.bias) |b| b[r] else 0;
    }
};

/// y[t][r] = x[t] . w[r] + bias[r] for t < T, r < rows; x already
/// quantized (quantizeRows).
pub fn matmulQ8(pool: *Pool, w: Q8Weight, bias: ?[]const f32, xq: []const BlockQ8, t: usize, y: []f32, ldy: usize) void {
    assert(w.cols % 32 == 0 and xq.len >= t * w.cols / 32);
    assert(ldy >= w.rows and y.len >= (t - 1) * ldy + w.rows);
    if (bias) |b| assert(b.len == w.rows);
    const m: MatmulQ8 = .{ .w = w, .bias = bias, .x = xq, .t = t, .y = y, .ldy = ldy };
    pool.each(MatmulQ8, MatmulQ8.task, &m, (w.rows + rows_per_task - 1) / rows_per_task);
}

const QuantRows = struct {
    x: []const f32,
    cols: usize,
    out: []BlockQ8,
    fn task(q: *const QuantRows, t: usize) void {
        const nb = q.cols / 32;
        quantizeRow(q.x[t * q.cols ..][0..q.cols], q.out[t * nb ..][0..nb]);
    }
};

pub fn quantizeRows(pool: *Pool, x: []const f32, t: usize, cols: usize, out: []BlockQ8) void {
    assert(cols % 32 == 0 and x.len >= t * cols and out.len >= t * cols / 32);
    const q: QuantRows = .{ .x = x, .cols = cols, .out = out };
    pool.each(QuantRows, QuantRows.task, &q, t);
}

pub const MatmulF16 = struct {
    w: F16Weight,
    bias: ?[]const f32,
    x: []const f16,
    t: usize,
    y: []f32,

    fn task(m: *const MatmulF16, index: usize) void {
        const r0 = index * rows_per_task;
        const r1 = @min(r0 + rows_per_task, m.w.rows);
        var r = r0;
        while (r < r1) {
            if (r + 4 <= r1) {
                m.rows(4, r);
                r += 4;
            } else {
                m.rows(1, r);
                r += 1;
            }
        }
    }

    inline fn rows(m: *const MatmulF16, comptime R: usize, r: usize) void {
        const n = m.w.cols;
        var w: [R][*]const f16 = undefined;
        inline for (0..R) |i| w[i] = m.w.data[(r + i) * n ..].ptr;
        var t: usize = 0;
        while (t < m.t) {
            if (t + 2 <= m.t) {
                const out = microF16(R, 2, w, .{ m.x[t * n ..].ptr, m.x[(t + 1) * n ..].ptr }, n);
                inline for (0..R) |i| inline for (0..2) |c| m.store(t + c, r + i, out[i][c]);
                t += 2;
            } else {
                const out = microF16(R, 1, w, .{m.x[t * n ..].ptr}, n);
                inline for (0..R) |i| m.store(t, r + i, out[i][0]);
                t += 1;
            }
        }
    }

    inline fn store(m: *const MatmulF16, t: usize, r: usize, v: f32) void {
        m.y[t * m.w.rows + r] = v + if (m.bias) |b| b[r] else 0;
    }
};

pub fn matmulF16(pool: *Pool, w: F16Weight, bias: ?[]const f32, x16: []const f16, t: usize, y: []f32) void {
    assert(w.cols % 8 == 0 and x16.len >= t * w.cols and y.len >= t * w.rows);
    const m: MatmulF16 = .{ .w = w, .bias = bias, .x = x16, .t = t, .y = y };
    pool.each(MatmulF16, MatmulF16.task, &m, (w.rows + rows_per_task - 1) / rows_per_task);
}

pub fn toF16(x: []const f32, out: []f16) void {
    assert(out.len >= x.len);
    for (x, out[0..x.len]) |v, *o| o.* = @floatCast(v);
}

// ---- elementwise ----

/// exp on four lanes: Cephes-style range reduction and a degree-6
/// polynomial, about 1 ulp over the range the model reaches.
pub inline fn exp4(x_in: V4) V4 {
    const x = @min(@max(x_in, @as(V4, @splat(-87.3))), @as(V4, @splat(88.3)));
    const n = @round(x * @as(V4, @splat(1.44269504088896341)));
    var r = x - n * @as(V4, @splat(0.693359375));
    r = r - n * @as(V4, @splat(-2.12194440e-4));
    var p: V4 = @splat(1.9875691500e-4);
    p = p * r + @as(V4, @splat(1.3981999507e-3));
    p = p * r + @as(V4, @splat(8.3334519073e-3));
    p = p * r + @as(V4, @splat(4.1665795894e-2));
    p = p * r + @as(V4, @splat(1.6666665459e-1));
    p = p * r + @as(V4, @splat(5.0000001201e-1));
    p = p * r * r + r + @as(V4, @splat(1.0));
    const ni: I4 = @intFromFloat(n);
    const scale: V4 = @bitCast((ni + @as(I4, @splat(127))) << @splat(23));
    return p * scale;
}

pub inline fn sigmoid4(x: V4) V4 {
    return @as(V4, @splat(1.0)) / (@as(V4, @splat(1.0)) + exp4(-x));
}

pub fn silu(x: []f32) void {
    assert(x.len % 4 == 0);
    var i: usize = 0;
    while (i < x.len) : (i += 4) {
        const v = load(V4, x[i..].ptr);
        x[i..][0..4].* = v * sigmoid4(v);
    }
}

pub fn expScalar(x: f32) f32 {
    return exp4(@splat(x))[0];
}

pub fn sigmoid(x: f32) f32 {
    return 1.0 / (1.0 + expScalar(-x));
}

pub fn tanh(x: f32) f32 {
    return 2.0 * sigmoid(2.0 * x) - 1.0;
}

/// y = (x - mean) / sqrt(var + 1e-5) * g + b over one row.
pub fn layerNorm(x: []const f32, g: []const f32, b: []const f32, y: []f32) void {
    assert(x.len % 4 == 0 and g.len == x.len and b.len == x.len and y.len >= x.len);
    var s: V4 = @splat(0);
    var i: usize = 0;
    while (i < x.len) : (i += 4) s += load(V4, x[i..].ptr);
    const mean = @reduce(.Add, s) / @as(f32, @floatFromInt(x.len));
    var q: V4 = @splat(0);
    i = 0;
    while (i < x.len) : (i += 4) {
        const d = load(V4, x[i..].ptr) - @as(V4, @splat(mean));
        q += d * d;
    }
    const inv = 1.0 / @sqrt(@reduce(.Add, q) / @as(f32, @floatFromInt(x.len)) + 1e-5);
    i = 0;
    while (i < x.len) : (i += 4) {
        const d = (load(V4, x[i..].ptr) - @as(V4, @splat(mean))) * @as(V4, @splat(inv));
        y[i..][0..4].* = d * load(V4, g[i..].ptr) + load(V4, b[i..].ptr);
    }
}

/// x += s * y
pub fn axpy(x: []f32, s: f32, y: []const f32) void {
    assert(x.len == y.len and x.len % 4 == 0);
    var i: usize = 0;
    while (i < x.len) : (i += 4) {
        x[i..][0..4].* = load(V4, x[i..].ptr) + @as(V4, @splat(s)) * load(V4, y[i..].ptr);
    }
}

pub fn dot(a: []const f32, b: []const f32) f32 {
    assert(a.len == b.len and a.len % 16 == 0);
    var s0: V4 = @splat(0);
    var s1: V4 = @splat(0);
    var s2: V4 = @splat(0);
    var s3: V4 = @splat(0);
    var i: usize = 0;
    while (i < a.len) : (i += 16) {
        s0 += load(V4, a[i..].ptr) * load(V4, b[i..].ptr);
        s1 += load(V4, a[i + 4 ..].ptr) * load(V4, b[i + 4 ..].ptr);
        s2 += load(V4, a[i + 8 ..].ptr) * load(V4, b[i + 8 ..].ptr);
        s3 += load(V4, a[i + 12 ..].ptr) * load(V4, b[i + 12 ..].ptr);
    }
    return @reduce(.Add, (s0 + s1) + (s2 + s3));
}

// ---- tests: the NEON paths against plain loops ----

const testing = std.testing;

fn refDotQ8(w: []const BlockQ8, x: []const BlockQ8) f32 {
    var s: f32 = 0;
    for (w, x) |a, b| {
        var i: i32 = 0;
        for (a.qs, b.qs) |p, q| i += @as(i32, p) * q;
        s += @as(f32, @floatFromInt(i)) * @as(f32, a.d) * @as(f32, b.d);
    }
    return s;
}

test "q8 matmul matches the scalar dot on ragged shapes" {
    var pool: Pool = undefined;
    try pool.start();
    defer pool.shutdown();
    var prng = std.Random.DefaultPrng.init(7);
    const rnd = prng.random();
    const rows = 37;
    const cols = 96;
    const t = 5;
    var wf: [rows * cols]f32 = undefined;
    var xf: [t * cols]f32 = undefined;
    for (&wf) |*v| v.* = rnd.floatNorm(f32);
    for (&xf) |*v| v.* = rnd.floatNorm(f32);
    var wq: [rows * cols / 32]BlockQ8 = undefined;
    var xq: [t * cols / 32]BlockQ8 = undefined;
    for (0..rows) |r| quantizeRow(wf[r * cols ..][0..cols], wq[r * 3 ..][0..3]);
    quantizeRows(&pool, &xf, t, cols, &xq);
    var bias: [rows]f32 = undefined;
    for (&bias) |*v| v.* = rnd.floatNorm(f32);
    var y: [t * rows]f32 = undefined;
    matmulQ8(&pool, .{ .blocks = &wq, .rows = rows, .cols = cols }, &bias, &xq, t, &y, rows);
    for (0..t) |i| for (0..rows) |r| {
        const want = refDotQ8(wq[r * 3 ..][0..3], xq[i * 3 ..][0..3]) + bias[r];
        try testing.expectApproxEqAbs(want, y[i * rows + r], 1e-3);
    };
}

test "f16 matmul matches f32 math" {
    var pool: Pool = undefined;
    try pool.start();
    defer pool.shutdown();
    var prng = std.Random.DefaultPrng.init(9);
    const rnd = prng.random();
    const rows = 21;
    const cols = 64;
    const t = 3;
    var w: [rows * cols]f16 = undefined;
    var x: [t * cols]f16 = undefined;
    for (&w) |*v| v.* = @floatCast(rnd.floatNorm(f32));
    for (&x) |*v| v.* = @floatCast(rnd.floatNorm(f32));
    var y: [t * rows]f32 = undefined;
    matmulF16(&pool, .{ .data = &w, .rows = rows, .cols = cols }, null, &x, t, &y);
    for (0..t) |i| for (0..rows) |r| {
        var s: f32 = 0;
        for (0..cols) |k| s += @as(f32, w[r * cols + k]) * @as(f32, x[i * cols + k]);
        try testing.expectApproxEqAbs(s, y[i * rows + r], 1e-3);
    };
}

test "exp4 is within 2e-7 relative of std" {
    var x: f32 = -80;
    while (x < 80) : (x += 0.37) {
        const got = exp4(@splat(x))[0];
        const want = @exp(x);
        try testing.expect(@abs(got - want) <= 2e-7 * want + 1e-38);
    }
}
