//! Parakeet Unified EN 0.6B: a FastConformer encoder (dw-striding x8
//! subsampling, up to 24 macaron blocks with relative-position attention) and an
//! RNN-T head (2-layer LSTM predictor, joint), computed offline over the
//! whole recording with full attention, as Hex does without live text.
//!
//! Weights are views into the mapped GGUF; the only derived data are the
//! small transposed pre-encode kernels and the fused BatchNorm, in fixed
//! arrays. Activations live in the Work arena, laid out once from limits.
const std = @import("std");
const assert = std.debug.assert;
const limits = @import("limits.zig");
const gguf = @import("gguf.zig");
const k = @import("kernels.zig");
const Pool = @import("pool.zig");
const ane = @import("ane.zig");

const D = limits.d_model;
const H = limits.n_heads;
const DH = limits.d_head;
const FF = limits.d_ff;
const C = limits.sub_channels;
const L = limits.max_layers;
const PH = limits.pred_hidden;
const JH = limits.joint_hidden;
const V = limits.vocab;

pub const Block = struct {
    norm_ff1: [2][]const f32,
    ff1_w1: k.Q8Weight,
    ff1_b1: []const f32,
    ff1_w2: k.Q8Weight,
    ff1_b2: []const f32,
    norm_attn: [2][]const f32,
    wq: k.Q8Weight,
    bq: []const f32,
    wk: k.Q8Weight,
    bk: []const f32,
    wv: k.Q8Weight,
    bv: []const f32,
    wo: k.Q8Weight,
    bo: []const f32,
    wpos: k.Q8Weight,
    bias_u: []const f32,
    bias_v: []const f32,
    norm_conv: [2][]const f32,
    pw1: k.F16Weight,
    pw1_b: []const f32,
    dw: []const f32, // [D][9]
    dw_b: []const f32,
    bn_scale: [D]f32,
    bn_shift: [D]f32,
    pw2: k.F16Weight,
    pw2_b: []const f32,
    norm_ff2: [2][]const f32,
    ff2_w1: k.Q8Weight,
    ff2_b1: []const f32,
    ff2_w2: k.Q8Weight,
    ff2_b2: []const f32,
    norm_out: [2][]const f32,
};

pub const Model = struct {
    file: *const gguf.File,
    // pre-encode, kernels transposed to [tap][channel] for channel vectors
    conv0: [9][C]f32,
    conv0_b: []const f32,
    conv2: [9][C]f32,
    conv2_b: []const f32,
    conv3: []const f32, // [C][C]
    conv3_b: []const f32,
    conv5: [9][C]f32,
    conv5_b: []const f32,
    conv6: []const f32,
    conv6_b: []const f32,
    pre_out: k.Q8Weight,
    pre_out_b: []const f32,
    /// blocks[0..n_layers] are bound; the rest are undefined.
    n_layers: usize,
    blocks: [L]Block,
    embed: k.Q8Weight,
    lstm_wx: [limits.pred_layers]k.Q8Weight,
    lstm_wh: [limits.pred_layers]k.Q8Weight,
    lstm_b: [limits.pred_layers][]const f32,
    joint_enc: k.Q8Weight,
    joint_enc_b: []const f32,
    joint_pred: k.Q8Weight,
    joint_pred_b: []const f32,
    joint_out: k.Q8Weight,
    joint_out_b: []const f32,
    tokens: [V][]const u8,
};

pub const LoadError = error{ WrongModel, MissingTensor, WrongShape };

fn tensor(f: *const gguf.File, comptime fmt: []const u8, args: anytype) LoadError!*const gguf.Tensor {
    var buf: [96]u8 = undefined;
    const name = std.fmt.bufPrint(&buf, fmt, args) catch unreachable;
    return f.tensor(name) orelse error.MissingTensor;
}

fn f32s(f: *const gguf.File, n: usize, comptime fmt: []const u8, args: anytype) LoadError![]const f32 {
    const t = try tensor(f, fmt, args);
    if (t.type != .f32 or t.elems() != n) return error.WrongShape;
    return t.f32s();
}

fn q8(f: *const gguf.File, rows: usize, cols: usize, comptime fmt: []const u8, args: anytype) LoadError!k.Q8Weight {
    const t = try tensor(f, fmt, args);
    if (t.type != .q8_0 or t.ne[0] != cols or t.elems() != rows * cols) return error.WrongShape;
    return .{ .blocks = @alignCast(std.mem.bytesAsSlice(k.BlockQ8, t.data)), .rows = rows, .cols = cols };
}

fn f16w(f: *const gguf.File, rows: usize, cols: usize, comptime fmt: []const u8, args: anytype) LoadError!k.F16Weight {
    const t = try tensor(f, fmt, args);
    if (t.type != .f16 or t.elems() != rows * cols) return error.WrongShape;
    return .{ .data = @alignCast(std.mem.bytesAsSlice(f16, t.data)), .rows = rows, .cols = cols };
}

fn kernel3x3(f: *const gguf.File, comptime name: []const u8, out: *[9][C]f32) LoadError!void {
    const w = try f32s(f, 9 * C, "enc.pre_encode." ++ name ++ ".weight", .{});
    for (0..C) |c| for (0..9) |tap| {
        out[tap][c] = w[c * 9 + tap];
    };
}

fn expectInt(f: *const gguf.File, key: []const u8, want: i64) LoadError!void {
    const v = f.get(key) orelse return error.WrongModel;
    if (v.int() != want) return error.WrongModel;
}

/// How many encoder blocks the file holds. `parakeet.encoder.layers` is
/// what tools/voice/gguf_prune_pack.py writes and
/// `stt.parakeet.encoder.n_layers` what transcribe.cpp's converter does; a
/// file where the two disagree was half edited, so it is refused. Without
/// either, the blocks themselves are counted.
fn layerCount(f: *const gguf.File) LoadError!usize {
    const ours = f.get("parakeet.encoder.layers");
    const converter = f.get("stt.parakeet.encoder.n_layers");
    const n: i64 = if (ours orelse converter) |v|
        v.int() orelse return error.WrongModel
    else blk: {
        var i: usize = 0;
        // One past the limit, so a deeper model is refused, not cut short.
        while (i <= L) : (i += 1) _ = tensor(f, "enc.blocks.{d}.norm_ff1.weight", .{i}) catch break;
        break :blk @intCast(i);
    };
    if (converter) |v| if (v.int() != n) return error.WrongModel;
    if (n < 1 or n > L) return error.WrongModel;
    return @intCast(n);
}

/// Binds every weight of the mapped file, checking the architecture is
/// the one eko computes. Touches only the small tensors it derives from.
pub fn load(m: *Model, f: *const gguf.File) LoadError!void {
    const arch = (f.get("general.architecture") orelse return error.WrongModel).string() orelse return error.WrongModel;
    if (!std.mem.eql(u8, arch, "parakeet")) return error.WrongModel;
    const head = (f.get("stt.parakeet.head_kind") orelse return error.WrongModel).string() orelse "";
    if (!std.mem.eql(u8, head, "rnnt")) return error.WrongModel;
    m.n_layers = try layerCount(f);
    try expectInt(f, "stt.parakeet.encoder.d_model", D);
    try expectInt(f, "stt.parakeet.encoder.n_heads", H);
    try expectInt(f, "stt.parakeet.encoder.d_ff", FF);
    try expectInt(f, "stt.parakeet.encoder.conv_kernel", limits.conv_kernel);
    try expectInt(f, "stt.parakeet.encoder.subsampling_factor", 8);
    try expectInt(f, "stt.parakeet.encoder.subsampling_channels", C);
    try expectInt(f, "stt.parakeet.encoder.xscaling", 1);
    try expectInt(f, "stt.parakeet.predictor.hidden", PH);
    try expectInt(f, "stt.parakeet.predictor.n_layers", limits.pred_layers);
    try expectInt(f, "stt.parakeet.predictor.vocab", V);
    try expectInt(f, "stt.parakeet.joint.hidden", JH);
    try expectInt(f, "stt.frontend.num_mels", limits.n_mels);
    try expectInt(f, "stt.frontend.n_fft", limits.n_fft);
    try expectInt(f, "stt.frontend.hop_length", limits.hop);
    try expectInt(f, "stt.frontend.win_length", limits.win_length);

    m.file = f;
    try kernel3x3(f, "conv.0", &m.conv0);
    m.conv0_b = try f32s(f, C, "enc.pre_encode.conv.0.bias", .{});
    try kernel3x3(f, "conv.2", &m.conv2);
    m.conv2_b = try f32s(f, C, "enc.pre_encode.conv.2.bias", .{});
    m.conv3 = try f32s(f, C * C, "enc.pre_encode.conv.3.weight", .{});
    m.conv3_b = try f32s(f, C, "enc.pre_encode.conv.3.bias", .{});
    try kernel3x3(f, "conv.5", &m.conv5);
    m.conv5_b = try f32s(f, C, "enc.pre_encode.conv.5.bias", .{});
    m.conv6 = try f32s(f, C * C, "enc.pre_encode.conv.6.weight", .{});
    m.conv6_b = try f32s(f, C, "enc.pre_encode.conv.6.bias", .{});
    m.pre_out = try q8(f, D, C * limits.sub_freq, "enc.pre_encode.out.weight", .{});
    m.pre_out_b = try f32s(f, D, "enc.pre_encode.out.bias", .{});

    for (m.blocks[0..m.n_layers], 0..) |*b, i| {
        const p = "enc.blocks.{d}.";
        b.norm_ff1 = .{ try f32s(f, D, p ++ "norm_ff1.weight", .{i}), try f32s(f, D, p ++ "norm_ff1.bias", .{i}) };
        b.ff1_w1 = try q8(f, FF, D, p ++ "ff1.linear1.weight", .{i});
        b.ff1_b1 = try f32s(f, FF, p ++ "ff1.linear1.bias", .{i});
        b.ff1_w2 = try q8(f, D, FF, p ++ "ff1.linear2.weight", .{i});
        b.ff1_b2 = try f32s(f, D, p ++ "ff1.linear2.bias", .{i});
        b.norm_attn = .{ try f32s(f, D, p ++ "norm_attn.weight", .{i}), try f32s(f, D, p ++ "norm_attn.bias", .{i}) };
        b.wq = try q8(f, D, D, p ++ "attn.linear_q.weight", .{i});
        b.bq = try f32s(f, D, p ++ "attn.linear_q.bias", .{i});
        b.wk = try q8(f, D, D, p ++ "attn.linear_k.weight", .{i});
        b.bk = try f32s(f, D, p ++ "attn.linear_k.bias", .{i});
        b.wv = try q8(f, D, D, p ++ "attn.linear_v.weight", .{i});
        b.bv = try f32s(f, D, p ++ "attn.linear_v.bias", .{i});
        b.wo = try q8(f, D, D, p ++ "attn.linear_out.weight", .{i});
        b.bo = try f32s(f, D, p ++ "attn.linear_out.bias", .{i});
        b.wpos = try q8(f, D, D, p ++ "attn.linear_pos.weight", .{i});
        b.bias_u = try f32s(f, D, p ++ "attn.pos_bias_u", .{i});
        b.bias_v = try f32s(f, D, p ++ "attn.pos_bias_v", .{i});
        b.norm_conv = .{ try f32s(f, D, p ++ "norm_conv.weight", .{i}), try f32s(f, D, p ++ "norm_conv.bias", .{i}) };
        b.pw1 = try f16w(f, 2 * D, D, p ++ "conv.pointwise1.weight", .{i});
        b.pw1_b = try f32s(f, 2 * D, p ++ "conv.pointwise1.bias", .{i});
        b.dw = try f32s(f, D * limits.conv_kernel, p ++ "conv.depthwise.weight", .{i});
        b.dw_b = try f32s(f, D, p ++ "conv.depthwise.bias", .{i});
        const g = try f32s(f, D, p ++ "conv.bn.weight", .{i});
        const be = try f32s(f, D, p ++ "conv.bn.bias", .{i});
        const mean = try f32s(f, D, p ++ "conv.bn.running_mean", .{i});
        const vr = try f32s(f, D, p ++ "conv.bn.running_var", .{i});
        for (0..D) |c| {
            b.bn_scale[c] = g[c] / @sqrt(vr[c] + 1e-5);
            b.bn_shift[c] = be[c] - mean[c] * b.bn_scale[c];
        }
        b.pw2 = try f16w(f, D, D, p ++ "conv.pointwise2.weight", .{i});
        b.pw2_b = try f32s(f, D, p ++ "conv.pointwise2.bias", .{i});
        b.norm_ff2 = .{ try f32s(f, D, p ++ "norm_ff2.weight", .{i}), try f32s(f, D, p ++ "norm_ff2.bias", .{i}) };
        b.ff2_w1 = try q8(f, FF, D, p ++ "ff2.linear1.weight", .{i});
        b.ff2_b1 = try f32s(f, FF, p ++ "ff2.linear1.bias", .{i});
        b.ff2_w2 = try q8(f, D, FF, p ++ "ff2.linear2.weight", .{i});
        b.ff2_b2 = try f32s(f, D, p ++ "ff2.linear2.bias", .{i});
        b.norm_out = .{ try f32s(f, D, p ++ "norm_out.weight", .{i}), try f32s(f, D, p ++ "norm_out.bias", .{i}) };
    }

    m.embed = try q8(f, V, PH, "pred.embed.weight", .{});
    for (0..limits.pred_layers) |i| {
        m.lstm_wx[i] = try q8(f, 4 * PH, PH, "pred.lstm.{d}.Wx", .{i});
        m.lstm_wh[i] = try q8(f, 4 * PH, PH, "pred.lstm.{d}.Wh", .{i});
        m.lstm_b[i] = try f32s(f, 4 * PH, "pred.lstm.{d}.bias", .{i});
    }
    m.joint_enc = try q8(f, JH, D, "joint.enc.weight", .{});
    m.joint_enc_b = try f32s(f, JH, "joint.enc.bias", .{});
    m.joint_pred = try q8(f, JH, PH, "joint.pred.weight", .{});
    m.joint_pred_b = try f32s(f, JH, "joint.pred.bias", .{});
    m.joint_out = try q8(f, V, JH, "joint.out.weight", .{});
    m.joint_out_b = try f32s(f, V, "joint.out.bias", .{});

    const toks = f.get("tokenizer.ggml.tokens") orelse return error.WrongModel;
    if (toks.type != .array or toks.len != V) return error.WrongModel;
    var it = toks.strings();
    var i: usize = 0;
    while (it.next()) |s| : (i += 1) m.tokens[i] = s;
}

// ---------------------------------------------------------------------------
// Work arena: every activation, sized for limits.max_seconds.

pub const Work = struct {
    mel: []f32, // [mel frames][128]
    x: []f32, // [T][D] residual
    xn: []f32, // [T][D]
    xq: []k.BlockQ8, // [max(T, 2T-1)][FF/32]
    h: []f32, // [T][FF]
    q: []f32,
    kk: []f32,
    v: []f32,
    qu: []f32,
    qv: []f32,
    att: []f32,
    pos: []f32, // [2T-1][D]
    p: []f32, // [2T-1][D]
    kt: []f32, // [H][DH][T]
    pt: []f32, // [H][DH][2T-1]
    x16: []f16, // [T][D]
    scores: []f32, // [threads][attn_block][T + 4]
    // pre-encode tile
    s1: []f32,
    s2a: []f32,
    s2b: []f32,
    s3a: []f32,
    s3b: []f32,
    flat: []f32, // [sub_tile][C*16]
    // decoder
    enc_proj: []f32, // [T][JH]
    tokens: []u16,

    pub fn bytes() usize {
        var w: Work = undefined;
        return w.carve(null);
    }

    /// Lays the buffers out over mem (or only sums their size), each on
    /// its own page so a short recording touches few pages of each.
    pub fn carve(w: *Work, mem: ?[]align(limits.page) u8) usize {
        const T = limits.max_enc_frames;
        const P = 2 * T - 1;
        const s1_rows = 2 * (2 * limits.sub_tile + 1) + 1;
        const s2_rows = 2 * limits.sub_tile + 1;
        var off: usize = 0;
        const Fields = .{
            .{ "mel", f32, limits.max_mel_frames * limits.n_mels },
            .{ "x", f32, T * D },
            .{ "xn", f32, T * D },
            .{ "xq", k.BlockQ8, P * FF / 32 },
            .{ "h", f32, T * FF },
            .{ "q", f32, T * D },
            .{ "kk", f32, T * D },
            .{ "v", f32, T * D },
            .{ "qu", f32, T * D },
            .{ "qv", f32, T * D },
            .{ "att", f32, T * D },
            .{ "pos", f32, P * D },
            .{ "p", f32, P * D },
            .{ "kt", f32, T * D },
            .{ "pt", f32, P * D },
            .{ "x16", f16, T * 2 * D },
            .{ "scores", f32, limits.threads * attn_block * (T + 4) },
            .{ "s1", f32, s1_rows * 64 * C },
            .{ "s2a", f32, s2_rows * 32 * C },
            .{ "s2b", f32, s2_rows * 32 * C },
            .{ "s3a", f32, limits.sub_tile * 16 * C },
            .{ "s3b", f32, limits.sub_tile * 16 * C },
            .{ "flat", f32, limits.sub_tile * 16 * C },
            .{ "enc_proj", f32, T * JH },
            .{ "tokens", u16, limits.max_tokens },
        };
        inline for (Fields) |fd| {
            const n = fd[2];
            const size = n * @sizeOf(fd[1]);
            if (mem) |m| {
                @field(w, fd[0]) = @alignCast(std.mem.bytesAsSlice(fd[1], m[off..][0..size]));
            }
            off = std.mem.alignForward(usize, off + size, limits.page);
        }
        return off;
    }
};

// ---------------------------------------------------------------------------
// Encoder

pub fn encFrames(mel_frames: usize) usize {
    var n = mel_frames;
    for (0..3) |_| n = (n - 1) / 2 + 1;
    return n;
}

fn rowsOf(n_in: usize) usize {
    return (n_in - 1) / 2 + 1;
}

/// A 3x3 stride-2 pad-1 convolution stage over channel vectors in
/// [time][freq][C] layout. Input rows [in_lo, in_lo + in_rows) of a
/// tensor with in_total rows (others are the zero padding); writes output
/// rows [out_lo, out_lo + out_rows).
const DwStage = struct {
    in: []const f32,
    in_lo: isize,
    in_rows: usize,
    in_total: usize,
    in_w: usize,
    out: []f32,
    out_lo: usize,
    out_w: usize,
    w: *const [9][C]f32,
    b: []const f32,
    single_channel: bool, // conv0: one input channel (mel), C outputs

    fn task(s: *const DwStage, r: usize) void {
        const V4 = @Vector(4, f32);
        const to = s.out_lo + r;
        for (0..s.out_w) |fo| {
            var acc: [C / 4]V4 = undefined;
            for (&acc, 0..) |*a, i| a.* = s.b[i * 4 ..][0..4].*;
            for (0..3) |kh| {
                const ti = @as(isize, @intCast(2 * to + kh)) - 1;
                if (ti < 0 or ti >= s.in_total) continue;
                const row = ti - s.in_lo;
                assert(row >= 0 and row < s.in_rows);
                for (0..3) |kw| {
                    const fi = @as(isize, @intCast(2 * fo + kw)) - 1;
                    if (fi < 0 or fi >= s.in_w) continue;
                    const tap = &s.w[kh * 3 + kw];
                    const base = (@as(usize, @intCast(row)) * s.in_w + @as(usize, @intCast(fi)));
                    if (s.single_channel) {
                        const xv: V4 = @splat(s.in[base]);
                        for (&acc, 0..) |*a, i| a.* += xv * @as(V4, tap[i * 4 ..][0..4].*);
                    } else {
                        const xin = s.in[base * C ..][0..C];
                        for (&acc, 0..) |*a, i| a.* += @as(V4, xin[i * 4 ..][0..4].*) * @as(V4, tap[i * 4 ..][0..4].*);
                    }
                }
            }
            const o = s.out[(r * s.out_w + fo) * C ..][0..C];
            for (acc, 0..) |a, i| o[i * 4 ..][0..4].* = if (s.single_channel) @max(a, @as(V4, @splat(0))) else a;
        }
    }
};

/// Pointwise (1x1) conv C->C with ReLU over n positions: f32 GEMM.
const Pointwise = struct {
    x: []const f32,
    y: []f32,
    w: []const f32, // [C][C]
    b: []const f32,
    n: usize,

    const per_task = 8;

    fn task(p: *const Pointwise, t: usize) void {
        const V4 = @Vector(4, f32);
        const p0 = t * per_task;
        const p1 = @min(p0 + per_task, p.n);
        for (p0..p1) |pos| {
            const x = p.x[pos * C ..][0..C];
            const y = p.y[pos * C ..][0..C];
            for (0..C) |oc| {
                const w = p.w[oc * C ..][0..C];
                var a: V4 = @splat(0);
                var b2: V4 = @splat(0);
                var i: usize = 0;
                while (i < C) : (i += 8) {
                    a += @as(V4, x[i..][0..4].*) * @as(V4, w[i..][0..4].*);
                    b2 += @as(V4, x[i + 4 ..][0..4].*) * @as(V4, w[i + 4 ..][0..4].*);
                }
                y[oc] = @max(@reduce(.Add, a + b2) + p.b[oc], 0);
            }
        }
    }
};

/// Pre-encode for encoder frames [e0, e1) into w.x rows.
fn preEncodeTile(m: *const Model, w: *Work, pool: *Pool, n_mel: usize, e0: usize, e1: usize) void {
    const h1 = rowsOf(n_mel);
    const h2 = rowsOf(h1);
    // stage-2 rows feeding [e0, e1), stage-1 rows feeding those
    const r2_lo = if (e0 == 0) 0 else 2 * e0 - 1;
    const r2_hi = @min(h2, 2 * (e1 - 1) + 2);
    const r1_lo = if (r2_lo == 0) 0 else 2 * r2_lo - 1;
    const r1_hi = @min(h1, 2 * (r2_hi - 1) + 2);

    // conv0 + ReLU: mel [n_mel][128] (1 channel) -> s1 [r1][64][C]
    const c0: DwStage = .{ .in = w.mel, .in_lo = 0, .in_rows = n_mel, .in_total = n_mel, .in_w = 128, .out = w.s1, .out_lo = r1_lo, .out_w = 64, .w = &m.conv0, .b = m.conv0_b, .single_channel = true };
    pool.each(DwStage, DwStage.task, &c0, r1_hi - r1_lo);
    // conv2 depthwise -> s2a, conv3 pointwise + ReLU -> s2b
    const c2: DwStage = .{ .in = w.s1, .in_lo = @intCast(r1_lo), .in_rows = r1_hi - r1_lo, .in_total = h1, .in_w = 64, .out = w.s2a, .out_lo = r2_lo, .out_w = 32, .w = &m.conv2, .b = m.conv2_b, .single_channel = false };
    pool.each(DwStage, DwStage.task, &c2, r2_hi - r2_lo);
    const n2 = (r2_hi - r2_lo) * 32;
    const c3: Pointwise = .{ .x = w.s2a, .y = w.s2b, .w = m.conv3, .b = m.conv3_b, .n = n2 };
    pool.each(Pointwise, Pointwise.task, &c3, (n2 + Pointwise.per_task - 1) / Pointwise.per_task);
    // conv5 depthwise -> s3a, conv6 pointwise + ReLU -> s3b
    const c5: DwStage = .{ .in = w.s2b, .in_lo = @intCast(r2_lo), .in_rows = r2_hi - r2_lo, .in_total = h2, .in_w = 32, .out = w.s3a, .out_lo = e0, .out_w = 16, .w = &m.conv5, .b = m.conv5_b, .single_channel = false };
    pool.each(DwStage, DwStage.task, &c5, e1 - e0);
    const n3 = (e1 - e0) * 16;
    const c6: Pointwise = .{ .x = w.s3a, .y = w.s3b, .w = m.conv6, .b = m.conv6_b, .n = n3 };
    pool.each(Pointwise, Pointwise.task, &c6, (n3 + Pointwise.per_task - 1) / Pointwise.per_task);
    // flatten [t][f][c] -> [t][c*16 + f], then the linear to D
    const nt = e1 - e0;
    for (0..nt) |t| for (0..16) |f| for (0..C) |c| {
        w.flat[t * C * 16 + c * 16 + f] = w.s3b[(t * 16 + f) * C + c];
    };
    k.quantizeRows(pool, w.flat, nt, C * 16, w.xq);
    k.matmulQ8(pool, m.pre_out, m.pre_out_b, w.xq, nt, w.x[e0 * D ..], D);
}

const RowsCtx = struct {
    w: *Work,
    b: *const Block,
    t: usize,
    which: enum { ln_ff1, ln_attn, ln_conv, ln_ff2, ln_out, silu, bias_uv, glu_dw, pos },
    scale: f32 = 0,
    src: []f32 = &.{},

    fn task(c: *const RowsCtx, i: usize) void {
        const w = c.w;
        const b = c.b;
        switch (c.which) {
            .ln_ff1 => k.layerNorm(w.x[i * D ..][0..D], b.norm_ff1[0], b.norm_ff1[1], w.xn[i * D ..][0..D]),
            .ln_attn => k.layerNorm(w.x[i * D ..][0..D], b.norm_attn[0], b.norm_attn[1], w.xn[i * D ..][0..D]),
            .ln_conv => {
                k.layerNorm(w.x[i * D ..][0..D], b.norm_conv[0], b.norm_conv[1], w.xn[i * D ..][0..D]);
                k.toF16(w.xn[i * D ..][0..D], w.x16[i * D ..][0..D]);
            },
            .ln_ff2 => k.layerNorm(w.x[i * D ..][0..D], b.norm_ff2[0], b.norm_ff2[1], w.xn[i * D ..][0..D]),
            .ln_out => {
                k.layerNorm(w.x[i * D ..][0..D], b.norm_out[0], b.norm_out[1], w.xn[i * D ..][0..D]);
                @memcpy(w.x[i * D ..][0..D], w.xn[i * D ..][0..D]);
            },
            .silu => k.silu(w.h[i * FF ..][0..FF]),
            .bias_uv => for (0..D) |j| {
                w.qu[i * D + j] = w.q[i * D + j] + b.bias_u[j];
                w.qv[i * D + j] = w.q[i * D + j] + b.bias_v[j];
            },
            .glu_dw => glu(w, i),
            .pos => {},
        }
    }
};

fn eachRow(pool: *Pool, ctx: RowsCtx, n: usize) void {
    pool.each(RowsCtx, RowsCtx.task, &ctx, n);
}

/// GLU over pointwise1's [T][2D] output in w.h: u = a * sigmoid(g), into
/// w.att as [T][D] (att is free during the conv module).
fn glu(w: *Work, t: usize) void {
    const V4 = @Vector(4, f32);
    const src = w.h[t * 2 * D ..][0 .. 2 * D];
    const dst = w.att[t * D ..][0..D];
    var j: usize = 0;
    while (j < D) : (j += 4) {
        const a: V4 = src[j..][0..4].*;
        const g: V4 = src[D + j ..][0..4].*;
        dst[j..][0..4].* = a * k.sigmoid4(g);
    }
}

const DwTime = struct {
    w: *Work,
    b: *const Block,
    t: usize,
    fn task(c: *const DwTime, i: usize) void {
        const V4 = @Vector(4, f32);
        const w = c.w;
        const b = c.b;
        const out = w.xn[i * D ..][0..D];
        var j: usize = 0;
        while (j < D) : (j += 4) {
            var acc: V4 = b.dw_b[j..][0..4].*;
            for (0..limits.conv_kernel) |tap| {
                const ti = @as(isize, @intCast(i + tap)) - 4;
                if (ti < 0 or ti >= c.t) continue;
                const u: V4 = w.att[@as(usize, @intCast(ti)) * D + j ..][0..4].*;
                const kv: V4 = .{ b.dw[(j + 0) * 9 + tap], b.dw[(j + 1) * 9 + tap], b.dw[(j + 2) * 9 + tap], b.dw[(j + 3) * 9 + tap] };
                acc += u * kv;
            }
            acc = acc * @as(V4, b.bn_scale[j..][0..4].*) + @as(V4, b.bn_shift[j..][0..4].*);
            out[j..][0..4].* = acc * k.sigmoid4(acc);
        }
        k.toF16(out, w.x16[i * D ..][0..D]);
    }
};

/// Transposes K [T][D] and P [P][D] to per-head [H][DH][len] so a query's
/// scores are axpys along contiguous key rows.
const Transpose = struct {
    w: *Work,
    t: usize,
    fn task(c: *const Transpose, h: usize) void {
        const w = c.w;
        const T = c.t;
        const P = 2 * T - 1;
        for (0..DH) |d| {
            const kt = w.kt[(h * DH + d) * T ..][0..T];
            for (kt, 0..) |*e, j| e.* = w.kk[j * D + h * DH + d];
            const pt = w.pt[(h * DH + d) * P ..][0..P];
            for (pt, 0..) |*e, j| e.* = w.p[j * D + h * DH + d];
        }
    }
};

/// Queries per attention task: their key, position and value rows are
/// read once from L2 for the whole block, then reused from L1.
pub const attn_block = 8;

/// Relative-position attention, a head and attn_block queries per task:
/// softmax((q+u).k_j + (q+v).p[T-1-i+j]) / sqrt(DH)) . v, the shifted
/// position row read directly instead of NeMo's pad-and-reshape skew.
const Attn = struct {
    w: *Work,
    t: usize,

    fn tasks(T: usize) usize {
        return H * ((T + attn_block - 1) / attn_block);
    }

    fn task(c: *const Attn, idx: usize) void {
        const V4 = @Vector(4, f32);
        const w = c.w;
        const T = c.t;
        const P = 2 * T - 1;
        const blocks = (T + attn_block - 1) / attn_block;
        const h = idx / blocks;
        const first = (idx % blocks) * attn_block;
        const nq = @min(attn_block, T - first);
        const stride = T + 4;
        const n4 = (T + 3) / 4 * 4;
        const base = w.scores[Pool.slot * attn_block * (limits.max_enc_frames + 4) ..];
        @memset(base[0 .. nq * stride], 0);
        for (0..DH) |d| {
            const kt = w.kt[(h * DH + d) * T ..][0..T];
            const prow = w.pt[(h * DH + d) * P ..][0..P];
            for (0..nq) |q| {
                const i = first + q;
                const s = base[q * stride ..][0..T];
                const pt = prow[T - 1 - i ..][0..T];
                const a: V4 = @splat(w.qu[i * D + h * DH + d]);
                const b: V4 = @splat(w.qv[i * D + h * DH + d]);
                var j: usize = 0;
                while (j + 4 <= T) : (j += 4) {
                    s[j..][0..4].* = @as(V4, s[j..][0..4].*) + a * @as(V4, kt[j..][0..4].*) + b * @as(V4, pt[j..][0..4].*);
                }
                while (j < T) : (j += 1) s[j] += a[0] * kt[j] + b[0] * pt[j];
            }
        }
        const scale = 1.0 / @sqrt(@as(f32, DH));
        var inv: [attn_block]f32 = undefined;
        for (0..nq) |q| {
            const s = base[q * stride ..][0..n4];
            var mx: f32 = -std.math.inf(f32);
            for (s[0..T]) |*e| {
                e.* *= scale;
                mx = @max(mx, e.*);
            }
            for (s[T..n4]) |*e| e.* = -std.math.inf(f32);
            var sum: V4 = @splat(0);
            var j: usize = 0;
            while (j < n4) : (j += 4) {
                const e = k.exp4(@as(V4, s[j..][0..4].*) - @as(V4, @splat(mx)));
                s[j..][0..4].* = e;
                sum += e;
            }
            inv[q] = 1.0 / @reduce(.Add, sum);
            @memset(w.att[(first + q) * D + h * DH ..][0..DH], 0);
        }
        for (0..T) |jj| {
            const v = w.v[jj * D + h * DH ..][0..DH];
            for (0..nq) |q| k.axpy(w.att[(first + q) * D + h * DH ..][0..DH], base[q * stride + jj] * inv[q], v);
        }
    }
};


fn ffModule(pool: *Pool, w: *Work, T: usize, w1: k.Q8Weight, b1: []const f32, w2: k.Q8Weight, b2: []const f32) void {
    k.quantizeRows(pool, w.xn, T, D, w.xq);
    k.matmulQ8(pool, w1, b1, w.xq, T, w.h, FF);
    eachRow(pool, .{ .w = w, .b = undefined, .t = T, .which = .silu }, T);
    k.quantizeRows(pool, w.h, T, FF, w.xq);
    k.matmulQ8(pool, w2, b2, w.xq, T, w.att, D);
    for (0..T * D) |i| w.x[i] += 0.5 * w.att[i];
}

/// Where the encoder's time goes, per phase (eko transcribe --profile).
pub const Phase = enum { pre, ff, qkv, pos, attn, out, conv_pw, conv_dw, norm };
pub var profile: [@typeInfo(Phase).@"enum".field_names.len]u64 = @splat(0);
var mark: u64 = 0;

fn lap(ph: Phase) void {
    const t = @import("engine.zig").now();
    profile[@intFromEnum(ph)] += t - mark;
    mark = t;
}

fn block(pool: *Pool, w: *Work, b: *const Block, T: usize) void {
    mark = @import("engine.zig").now();
    eachRow(pool, .{ .w = w, .b = b, .t = T, .which = .ln_ff1 }, T);
    lap(.norm);
    ffModule(pool, w, T, b.ff1_w1, b.ff1_b1, b.ff1_w2, b.ff1_b2);
    lap(.ff);

    eachRow(pool, .{ .w = w, .b = b, .t = T, .which = .ln_attn }, T);
    lap(.norm);
    k.quantizeRows(pool, w.xn, T, D, w.xq);
    k.matmulQ8(pool, b.wq, b.bq, w.xq, T, w.q, D);
    k.matmulQ8(pool, b.wk, b.bk, w.xq, T, w.kk, D);
    k.matmulQ8(pool, b.wv, b.bv, w.xq, T, w.v, D);
    eachRow(pool, .{ .w = w, .b = b, .t = T, .which = .bias_uv }, T);
    lap(.qkv);
    const P = 2 * T - 1;
    k.quantizeRows(pool, w.pos, P, D, w.xq);
    k.matmulQ8(pool, b.wpos, null, w.xq, P, w.p, D);
    lap(.pos);
    const tr: Transpose = .{ .w = w, .t = T };
    pool.each(Transpose, Transpose.task, &tr, H);
    lap(.pos);
    const at: Attn = .{ .w = w, .t = T };
    pool.each(Attn, Attn.task, &at, Attn.tasks(T));
    lap(.attn);
    k.quantizeRows(pool, w.att, T, D, w.xq);
    k.matmulQ8(pool, b.wo, b.bo, w.xq, T, w.q, D);
    for (0..T * D) |i| w.x[i] += w.q[i];
    lap(.out);

    eachRow(pool, .{ .w = w, .b = b, .t = T, .which = .ln_conv }, T);
    lap(.norm);
    k.matmulF16(pool, b.pw1, b.pw1_b, w.x16, T, w.h);
    lap(.conv_pw);
    eachRow(pool, .{ .w = w, .b = b, .t = T, .which = .glu_dw }, T);
    const dwc: DwTime = .{ .w = w, .b = b, .t = T };
    pool.each(DwTime, DwTime.task, &dwc, T);
    lap(.conv_dw);
    k.matmulF16(pool, b.pw2, b.pw2_b, w.x16, T, w.q);
    for (0..T * D) |i| w.x[i] += w.q[i];
    lap(.conv_pw);

    eachRow(pool, .{ .w = w, .b = b, .t = T, .which = .ln_ff2 }, T);
    lap(.norm);
    ffModule(pool, w, T, b.ff2_w1, b.ff2_b1, b.ff2_w2, b.ff2_b2);
    lap(.ff);

    eachRow(pool, .{ .w = w, .b = b, .t = T, .which = .ln_out }, T);
    lap(.norm);
}

fn fillPos(w: *Work, T: usize) void {
    const P = 2 * T - 1;
    const ln10000 = @log(@as(f32, 10000.0));
    for (0..P) |i| {
        const pos: f32 = @floatFromInt(@as(isize, @intCast(T - 1)) - @as(isize, @intCast(i)));
        const row = w.pos[i * D ..][0..D];
        for (0..D / 2) |j| {
            const div = @exp(@as(f32, @floatFromInt(2 * j)) * (-ln10000 / @as(f32, D)));
            row[2 * j] = @sin(pos * div);
            row[2 * j + 1] = @cos(pos * div);
        }
    }
}

/// Runs the encoder over w.mel (n_mel frames); the output is w.x [T][D].
/// The linears run on the Neural Engine when ane-d is up; a failed run or
/// an fp16 overflow there sends this and every later encode to the CPU.
pub fn encode(m: *const Model, w: *Work, pool: *Pool, n_mel: usize) usize {
    const T = encFrames(n_mel);
    assert(T <= limits.max_enc_frames);
    if (ane.active()) {
        preEncode(m, w, pool, n_mel, T);
        if (encodeAne(m, w, pool, T)) return T;
        ane.disable();
        std.log.warn("ane-d failed; encoding on the CPU", .{});
    }
    preEncode(m, w, pool, n_mel, T);
    for (m.blocks[0..m.n_layers]) |*b| block(pool, w, b, T);
    return T;
}

fn preEncode(m: *const Model, w: *Work, pool: *Pool, n_mel: usize, T: usize) void {
    var e: usize = 0;
    mark = @import("engine.zig").now();
    while (e < T) : (e += limits.sub_tile) preEncodeTile(m, w, pool, n_mel, e, @min(T, e + limits.sub_tile));
    lap(.pre);
    const xs = @sqrt(@as(f32, D));
    for (w.x[0 .. T * D]) |*v| v.* *= xs;
    fillPos(w, T);
}

// ---------------------------------------------------------------------------
// The encoder's linears on the Neural Engine (ane.zig), 256 rows a run.

/// The programs of one block, in ane-d's matrix table at block * per_block.
const AneMat = enum(u16) { ff1_up0, ff1_up1, ff1_dn0, ff1_dn1, q, k, v, o, pos, pw1, pw2, ff2_up0, ff2_up1, ff2_dn0, ff2_dn1 };
pub const ane_per_block = @typeInfo(AneMat).@"enum".field_names.len;
pub const max_ane_mats = L * ane_per_block;

fn aneId(block_index: usize, mat: AneMat) u16 {
    return @intCast(block_index * ane_per_block + @intFromEnum(mat));
}

/// Where each encoder matrix lives in the mapped GGUF, for ane-d: the
/// d_ff-wide ones split in two (column halves of W for the up
/// projections, row halves for the down ones, which eko sums).
/// Fills and returns the n_layers * ane_per_block entries of `out` in use.
pub fn aneMats(m: *const Model, out: *[max_ane_mats]ane.Mat) []const ane.Mat {
    const base = @intFromPtr(m.file.map.ptr);
    const Src = struct {
        fn q8(b0: usize, wt: k.Q8Weight, row0: usize, col0: u32, shape: ane.Shape) ane.Mat {
            const rb = wt.cols / 32 * @sizeOf(k.BlockQ8);
            return .{ .offset = @intFromPtr(wt.blocks.ptr) - b0 + row0 * rb, .row_bytes = rb, .kind = .q8_0, .shape = shape, .col0 = col0 };
        }
        fn f16w(b0: usize, wt: k.F16Weight, shape: ane.Shape) ane.Mat {
            return .{ .offset = @intFromPtr(wt.data.ptr) - b0, .row_bytes = wt.cols * 2, .kind = .f16, .shape = shape, .col0 = 0 };
        }
    };
    for (m.blocks[0..m.n_layers], 0..) |*b, i| {
        const o = out[i * ane_per_block ..][0..ane_per_block];
        o[@intFromEnum(AneMat.ff1_up0)] = Src.q8(base, b.ff1_w1, 0, 0, .k1024_n2048);
        o[@intFromEnum(AneMat.ff1_up1)] = Src.q8(base, b.ff1_w1, FF / 2, 0, .k1024_n2048);
        o[@intFromEnum(AneMat.ff1_dn0)] = Src.q8(base, b.ff1_w2, 0, 0, .k2048_n1024);
        o[@intFromEnum(AneMat.ff1_dn1)] = Src.q8(base, b.ff1_w2, 0, FF / 2, .k2048_n1024);
        o[@intFromEnum(AneMat.q)] = Src.q8(base, b.wq, 0, 0, .k1024_n1024);
        o[@intFromEnum(AneMat.k)] = Src.q8(base, b.wk, 0, 0, .k1024_n1024);
        o[@intFromEnum(AneMat.v)] = Src.q8(base, b.wv, 0, 0, .k1024_n1024);
        o[@intFromEnum(AneMat.o)] = Src.q8(base, b.wo, 0, 0, .k1024_n1024);
        o[@intFromEnum(AneMat.pos)] = Src.q8(base, b.wpos, 0, 0, .k1024_n1024);
        o[@intFromEnum(AneMat.pw1)] = Src.f16w(base, b.pw1, .k1024_n2048);
        o[@intFromEnum(AneMat.pw2)] = Src.f16w(base, b.pw2, .k1024_n1024);
        o[@intFromEnum(AneMat.ff2_up0)] = Src.q8(base, b.ff2_w1, 0, 0, .k1024_n2048);
        o[@intFromEnum(AneMat.ff2_up1)] = Src.q8(base, b.ff2_w1, FF / 2, 0, .k1024_n2048);
        o[@intFromEnum(AneMat.ff2_dn0)] = Src.q8(base, b.ff2_w2, 0, 0, .k2048_n1024);
        o[@intFromEnum(AneMat.ff2_dn1)] = Src.q8(base, b.ff2_w2, 0, FF / 2, .k2048_n1024);
    }
    return out[0 .. m.n_layers * ane_per_block];
}

/// One output of a run: program `mat` into buffer `out` (n wide), then
/// rows of y at column `col` get it (+ bias), replacing or adding.
const Target = struct {
    mat: u16,
    out: ane.Buf,
    n: usize,
    y: []f32,
    ldy: usize,
    col: usize = 0,
    bias: ?[]const f32 = null,
    add: bool = false,
};

const AneRows = struct {
    x: []const f32,
    ldx: usize,
    x_col: usize,
    k: usize,
    r0: usize,
    targets: []const Target,

    fn toIn(c: *const AneRows, r: usize) void {
        const src = c.x[(c.r0 + r) * c.ldx + c.x_col ..][0..c.k];
        k.toF16(src, ane.in(ane.inBuf(c.k), c.k)[r * c.k ..][0..c.k]);
    }

    fn fromOut(c: *const AneRows, r: usize) void {
        const V4 = @Vector(4, f32);
        for (c.targets) |t| {
            const o = ane.out(t.out, t.n)[r * t.n ..][0..t.n];
            const y = t.y[(c.r0 + r) * t.ldy + t.col ..][0..t.n];
            var j: usize = 0;
            while (j < t.n) : (j += 4) {
                var v: V4 = .{ o[j], o[j + 1], o[j + 2], o[j + 3] };
                if (t.bias) |b| v += @as(V4, b[j..][0..4].*);
                if (t.add) v += @as(V4, y[j..][0..4].*);
                y[j..][0..4].* = v;
            }
        }
    }
};

/// y = x[:, x_col .. x_col + kk] W^T for each target, all reading the same
/// input, 256 rows per engine run. False when ane-d fails.
fn aneLinear(pool: *Pool, x: []const f32, ldx: usize, x_col: usize, kk: usize, rows: usize, slab_group: u16, targets: []const Target) bool {
    var steps: [4]ane.Step = undefined;
    for (targets, 0..) |t, i| steps[i] = .{ .mat = t.mat, .in = @intFromEnum(ane.inBuf(kk)), .out = @intFromEnum(t.out) };
    var r0: usize = 0;
    while (r0 < rows) : (r0 += ane.rows) {
        const n = @min(ane.rows, rows - r0);
        const c: AneRows = .{ .x = x, .ldx = ldx, .x_col = x_col, .k = kk, .r0 = r0, .targets = targets };
        pool.each(AneRows, AneRows.toIn, &c, n);
        if (!ane.run(steps[0..targets.len], slab_group)) return false;
        pool.each(AneRows, AneRows.fromOut, &c, n);
    }
    return true;
}

fn ffAne(pool: *Pool, w: *Work, T: usize, bi: usize, first: AneMat, b1: []const f32, b2: []const f32) bool {
    const up0 = aneId(bi, first);
    const sg: u16 = @intCast(bi);
    if (!aneLinear(pool, w.xn, D, 0, D, T, sg, &.{
        .{ .mat = up0, .out = .u0, .n = FF / 2, .y = w.h, .ldy = FF, .bias = b1[0 .. FF / 2] },
        .{ .mat = up0 + 1, .out = .u1, .n = FF / 2, .y = w.h, .ldy = FF, .col = FF / 2, .bias = b1[FF / 2 ..] },
    })) return false;
    eachRow(pool, .{ .w = w, .b = undefined, .t = T, .which = .silu }, T);
    if (!aneLinear(pool, w.h, FF, 0, FF / 2, T, sg, &.{.{ .mat = up0 + 2, .out = .o0, .n = D, .y = w.att, .ldy = D, .bias = b2 }})) return false;
    if (!aneLinear(pool, w.h, FF, FF / 2, FF / 2, T, sg, &.{.{ .mat = up0 + 3, .out = .o0, .n = D, .y = w.att, .ldy = D, .add = true }})) return false;
    for (0..T * D) |i| w.x[i] += 0.5 * w.att[i];
    return true;
}

fn blockAne(pool: *Pool, w: *Work, b: *const Block, bi: usize, T: usize) bool {
    const sg: u16 = @intCast(bi);
    mark = @import("engine.zig").now();
    eachRow(pool, .{ .w = w, .b = b, .t = T, .which = .ln_ff1 }, T);
    lap(.norm);
    if (!ffAne(pool, w, T, bi, .ff1_up0, b.ff1_b1, b.ff1_b2)) return false;
    lap(.ff);

    eachRow(pool, .{ .w = w, .b = b, .t = T, .which = .ln_attn }, T);
    lap(.norm);
    if (!aneLinear(pool, w.xn, D, 0, D, T, sg, &.{
        .{ .mat = aneId(bi, .q), .out = .o0, .n = D, .y = w.q, .ldy = D, .bias = b.bq },
        .{ .mat = aneId(bi, .k), .out = .o1, .n = D, .y = w.kk, .ldy = D, .bias = b.bk },
        .{ .mat = aneId(bi, .v), .out = .o2, .n = D, .y = w.v, .ldy = D, .bias = b.bv },
    })) return false;
    eachRow(pool, .{ .w = w, .b = b, .t = T, .which = .bias_uv }, T);
    lap(.qkv);
    const P = 2 * T - 1;
    if (!aneLinear(pool, w.pos, D, 0, D, P, sg, &.{.{ .mat = aneId(bi, .pos), .out = .o0, .n = D, .y = w.p, .ldy = D }})) return false;
    lap(.pos);
    const tr: Transpose = .{ .w = w, .t = T };
    pool.each(Transpose, Transpose.task, &tr, H);
    lap(.pos);
    const at: Attn = .{ .w = w, .t = T };
    pool.each(Attn, Attn.task, &at, Attn.tasks(T));
    lap(.attn);
    if (!aneLinear(pool, w.att, D, 0, D, T, sg, &.{.{ .mat = aneId(bi, .o), .out = .o0, .n = D, .y = w.q, .ldy = D, .bias = b.bo }})) return false;
    for (0..T * D) |i| w.x[i] += w.q[i];
    lap(.out);

    eachRow(pool, .{ .w = w, .b = b, .t = T, .which = .ln_conv }, T);
    lap(.norm);
    if (!aneLinear(pool, w.xn, D, 0, D, T, sg, &.{.{ .mat = aneId(bi, .pw1), .out = .u0, .n = 2 * D, .y = w.h, .ldy = 2 * D, .bias = b.pw1_b }})) return false;
    lap(.conv_pw);
    eachRow(pool, .{ .w = w, .b = b, .t = T, .which = .glu_dw }, T);
    const dwc: DwTime = .{ .w = w, .b = b, .t = T };
    pool.each(DwTime, DwTime.task, &dwc, T);
    lap(.conv_dw);
    if (!aneLinear(pool, w.xn, D, 0, D, T, sg, &.{.{ .mat = aneId(bi, .pw2), .out = .o0, .n = D, .y = w.q, .ldy = D, .bias = b.pw2_b }})) return false;
    for (0..T * D) |i| w.x[i] += w.q[i];
    lap(.conv_pw);

    eachRow(pool, .{ .w = w, .b = b, .t = T, .which = .ln_ff2 }, T);
    lap(.norm);
    if (!ffAne(pool, w, T, bi, .ff2_up0, b.ff2_b1, b.ff2_b2)) return false;
    lap(.ff);

    eachRow(pool, .{ .w = w, .b = b, .t = T, .which = .ln_out }, T);
    lap(.norm);
    return true;
}

fn encodeAne(m: *const Model, w: *Work, pool: *Pool, T: usize) bool {
    for (m.blocks[0..m.n_layers], 0..) |*b, i| if (!blockAne(pool, w, b, i, T)) return false;
    for (w.x[0 .. T * D]) |v| if (!std.math.isFinite(v)) return false;
    return true;
}

// ---------------------------------------------------------------------------
// RNN-T greedy decode

const Lstm = struct {
    h: [limits.pred_layers][PH]f32,
    c: [limits.pred_layers][PH]f32,
};

fn matvec(pool: *Pool, wt: k.Q8Weight, bias: ?[]const f32, x: []const f32, scratch: []k.BlockQ8, y: []f32) void {
    k.quantizeRow(x, scratch[0 .. x.len / 32]);
    k.matmulQ8(pool, wt, bias, scratch, 1, y, wt.rows);
}

fn dequantRow(wt: k.Q8Weight, r: usize, out: []f32) void {
    for (wt.row(r), 0..) |b, i| {
        const d: f32 = b.d;
        for (b.qs, 0..) |q, j| out[i * 32 + j] = d * @as(f32, @floatFromInt(q));
    }
}

/// One predictor step from state `from` with input token tok (or none).
fn predict(m: *const Model, pool: *Pool, tok: ?usize, from: *const Lstm, to: *Lstm) void {
    var x: [PH]f32 = @splat(0);
    if (tok) |t| dequantRow(m.embed, t, &x);
    var gates: [4 * PH]f32 = undefined;
    var gh: [4 * PH]f32 = undefined;
    var scratch: [PH / 32]k.BlockQ8 = undefined;
    for (0..limits.pred_layers) |l| {
        matvec(pool, m.lstm_wx[l], m.lstm_b[l], &x, &scratch, &gates);
        matvec(pool, m.lstm_wh[l], null, &from.h[l], &scratch, &gh);
        for (0..PH) |j| {
            const i_g = k.sigmoid(gates[j] + gh[j]);
            const f_g = k.sigmoid(gates[PH + j] + gh[PH + j]);
            const g_g = k.tanh(gates[2 * PH + j] + gh[2 * PH + j]);
            const o_g = k.sigmoid(gates[3 * PH + j] + gh[3 * PH + j]);
            to.c[l][j] = f_g * from.c[l][j] + i_g * g_g;
            to.h[l][j] = o_g * k.tanh(to.c[l][j]);
        }
        x = to.h[l];
    }
}

/// Greedy RNN-T over the encoder output in w.x; token ids into w.tokens.
pub fn decode(m: *const Model, w: *Work, pool: *Pool, T: usize) usize {
    k.quantizeRows(pool, w.x, T, D, w.xq);
    k.matmulQ8(pool, m.joint_enc, m.joint_enc_b, w.xq, T, w.enc_proj, JH);

    var state: Lstm = .{ .h = @splat(@splat(0)), .c = @splat(@splat(0)) };
    var next: Lstm = undefined;
    predict(m, pool, null, &state, &next);
    var pred_proj: [JH]f32 = undefined;
    var scratch: [JH / 32]k.BlockQ8 = undefined;
    matvec(pool, m.joint_pred, m.joint_pred_b, &next.h[limits.pred_layers - 1], &scratch, &pred_proj);

    var n_tok: usize = 0;
    var t: usize = 0;
    var symbols: usize = 0;
    var hidden: [JH]f32 = undefined;
    var logits: [V]f32 = undefined;
    while (t < T) {
        const ep = w.enc_proj[t * JH ..][0..JH];
        for (&hidden, ep, pred_proj) |*hh, a, b| hh.* = @max(a + b, 0);
        matvec(pool, m.joint_out, m.joint_out_b, &hidden, &scratch, &logits);
        const best = std.mem.indexOfMax(f32, &logits);
        if (best == limits.blank) {
            t += 1;
            symbols = 0;
            continue;
        }
        assert(n_tok < w.tokens.len);
        w.tokens[n_tok] = @intCast(best);
        n_tok += 1;
        state = next;
        predict(m, pool, best, &state, &next);
        matvec(pool, m.joint_pred, m.joint_pred_b, &next.h[limits.pred_layers - 1], &scratch, &pred_proj);
        symbols += 1;
        if (symbols >= limits.max_symbols_per_frame) {
            t += 1;
            symbols = 0;
        }
    }
    return n_tok;
}

/// SentencePiece pieces to text: U+2581 starts a word.
pub fn detokenize(m: *const Model, ids: []const u16, out: []u8) []const u8 {
    var n: usize = 0;
    for (ids) |id| {
        const piece = m.tokens[id];
        var i: usize = 0;
        while (i < piece.len) {
            if (i + 3 <= piece.len and std.mem.eql(u8, piece[i..][0..3], "\u{2581}")) {
                if (n > 0 and n < out.len) {
                    out[n] = ' ';
                    n += 1;
                }
                i += 3;
            } else {
                if (n < out.len) {
                    out[n] = piece[i];
                    n += 1;
                }
                i += 1;
            }
        }
    }
    return out[0..n];
}

/// A GGUF image with only what layerCount reads, written by hand so the
/// parser under test is not also the oracle.
const TestGguf = struct {
    buf: [16 * 1024]u8 align(std.heap.page_size_min) = undefined,
    len: usize = 0,

    fn put(g: *TestGguf, bytes: []const u8) void {
        @memcpy(g.buf[g.len..][0..bytes.len], bytes);
        g.len += bytes.len;
    }
    fn int(g: *TestGguf, comptime T: type, v: T) void {
        g.put(std.mem.asBytes(&std.mem.nativeToLittle(T, v)));
    }
    fn str(g: *TestGguf, s: []const u8) void {
        g.int(u64, s.len);
        g.put(s);
    }
    /// Key KEY of a type drawn from those a writer may choose for a count.
    fn key(g: *TestGguf, r: std.Random, name: []const u8, v: u64) void {
        g.str(name);
        if (v > std.math.maxInt(u32) or r.boolean()) {
            g.int(u32, @intFromEnum(gguf.ValueType.u64));
            g.int(u64, v);
        } else {
            g.int(u32, @intFromEnum(gguf.ValueType.u32));
            g.int(u32, @intCast(v));
        }
    }
};

test "a file's depth is what it was written with, or the file is refused" {
    const prop = @import("prop.zig");
    const Kind = enum { both_keys, our_key, converter_key, no_key, no_key_gap, keys_disagree, key_not_a_number };
    const ours = "parakeet.encoder.layers";
    const converter = "stt.parakeet.encoder.n_layers";
    const depths = [_]u64{ 0, 1, 2, 12, 16, L - 1, L, L + 1, 2 * L, std.math.maxInt(u32), std.math.maxInt(i64), std.math.maxInt(u64) };

    const seed = prop.seed();
    var prng: std.Random.DefaultPrng = .init(seed);
    const r = prng.random();
    var kinds: std.enums.EnumArray(Kind, usize) = .initFill(0);
    const Outcome = enum { accepted, refused };
    var outcomes: std.enums.EnumArray(Outcome, usize) = .initFill(0);
    var f: gguf.File = undefined;
    for (0..2000) |case| {
        errdefer prop.report("layerCount", seed, case);
        const kind = r.enumValue(Kind);
        const counted = kind == .no_key or kind == .no_key_gap;
        const depth: u64 = if (r.uintLessThan(u8, 4) == 0) r.uintAtMost(u64, L + 2) else depths[r.uintLessThan(usize, if (counted) 9 else depths.len)];
        // With a key the blocks play no part here (load binds them next).
        const blocks: u64 = if (counted) depth else r.uintAtMost(u64, L + 1);
        const strays: u64 = if (kind == .no_key_gap) r.intRangeAtMost(u64, 1, 4) else 0;

        var g: TestGguf = .{};
        g.put("GGUF");
        g.int(u32, 3);
        g.int(u64, blocks + strays);
        g.int(u64, switch (kind) {
            .both_keys, .keys_disagree => 2,
            .no_key, .no_key_gap => 0,
            else => 1,
        });
        switch (kind) {
            .both_keys => {
                g.key(r, ours, depth);
                g.key(r, converter, depth);
            },
            .keys_disagree => {
                g.key(r, ours, depth);
                g.key(r, converter, if (depth == 0) L else depth - 1);
            },
            .our_key => g.key(r, ours, depth),
            .converter_key => g.key(r, converter, depth),
            .key_not_a_number => {
                g.str(if (r.boolean()) ours else converter);
                g.int(u32, @intFromEnum(gguf.ValueType.string));
                g.str("12");
            },
            .no_key, .no_key_gap => {},
        }
        for (0..blocks + strays) |i| {
            var name: [64]u8 = undefined;
            g.str(try std.fmt.bufPrint(&name, "enc.blocks.{d}.norm_ff1.weight", .{if (i < blocks) i else i + 1}));
            g.int(u32, 1);
            g.int(u64, 0);
            g.int(u32, @intFromEnum(gguf.TensorType.f32));
            g.int(u64, 0);
        }
        g.len = std.mem.alignForward(usize, g.len, 32);
        try gguf.parse(&f, g.buf[0..g.len]);

        const readable = kind != .keys_disagree and kind != .key_not_a_number;
        kinds.getPtr(kind).* += 1;
        if (readable and depth >= 1 and depth <= 24) {
            outcomes.getPtr(.accepted).* += 1;
            try std.testing.expectEqual(depth, try layerCount(&f));
        } else {
            outcomes.getPtr(.refused).* += 1;
            try std.testing.expectError(error.WrongModel, layerCount(&f));
        }
    }
    try prop.expectReached(Kind, kinds);
    try prop.expectReached(Outcome, outcomes);
}
