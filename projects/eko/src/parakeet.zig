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
    dw: []const f32,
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
    conv0: [9][C]f32,
    conv0_b: []const f32,
    conv2: [9][C]f32,
    conv2_b: []const f32,
    conv3: []const f32,
    conv3_b: []const f32,
    conv5: [9][C]f32,
    conv5_b: []const f32,
    conv6: []const f32,
    conv6_b: []const f32,
    pre_out: k.Q8Weight,
    pre_out_b: []const f32,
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

fn layerCount(f: *const gguf.File) LoadError!usize {
    const ours = f.get("parakeet.encoder.layers");
    const converter = f.get("stt.parakeet.encoder.n_layers");
    const n: i64 = if (ours orelse converter) |v|
        v.int() orelse return error.WrongModel
    else blk: {
        var i: usize = 0;
        while (i <= L) : (i += 1) _ = tensor(f, "enc.blocks.{d}.norm_ff1.weight", .{i}) catch break;
        break :blk @intCast(i);
    };
    if (converter) |v| if (v.int() != n) return error.WrongModel;
    if (n < 1 or n > L) return error.WrongModel;
    return @intCast(n);
}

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

pub const Work = struct {
    mel: []f32,
    x: []f32,
    xn: []f32,
    xq: []k.BlockQ8,
    h: []f32,
    q: []f32,
    kk: []f32,
    v: []f32,
    qu: []f32,
    qv: []f32,
    att: []f32,
    pos: []f32,
    p: []f32,
    kt: []f32,
    pt: []f32,
    x16: []f16,
    scores: []f32,
    s1: []f32,
    s2a: []f32,
    s2b: []f32,
    s3a: []f32,
    s3b: []f32,
    flat: []f32,
    enc_proj: []f32,
    wx0_cache: []f32,
    stream_pcm: []f32,
    tokens: []u16,
    pos_cached_t: usize = 0,
    dec_cache: DecodeCache = .{},

    pub fn bytes() usize {
        var w: Work = undefined;
        return w.carve(null);
    }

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
            .{ "wx0_cache", f32, wx0_cache_slots * 4 * PH },
            .{ "stream_pcm", f32, max_stream_window_samples },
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

pub fn encFrames(mel_frames: usize) usize {
    var n = mel_frames;
    for (0..3) |_| n = (n - 1) / 2 + 1;
    return n;
}

fn rowsOf(n_in: usize) usize {
    return (n_in - 1) / 2 + 1;
}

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
    single_channel: bool,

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

const Pointwise = struct {
    x: []const f32,
    y: []f32,
    w: []const f32,
    b: []const f32,
    n: usize,

    const per_task = 16;

    /// 4-position x 4-output-channel register-blocked GEMM + ReLU.
    /// Reuses each 256-float weight row across 4 spatial positions and each input
    /// row across 4 output channels (16 V4 accumulators fit in ARM64 NEON regs).
    fn task(p: *const Pointwise, t: usize) void {
        const V4 = @Vector(4, f32);
        const zero: V4 = @splat(0);
        const p0 = t * per_task;
        const p1 = @min(p0 + per_task, p.n);
        var pos = p0;
        while (pos + 4 <= p1) : (pos += 4) {
            const x0 = p.x[(pos + 0) * C ..][0..C];
            const x1 = p.x[(pos + 1) * C ..][0..C];
            const x2 = p.x[(pos + 2) * C ..][0..C];
            const x3 = p.x[(pos + 3) * C ..][0..C];
            const y0 = p.y[(pos + 0) * C ..][0..C];
            const y1 = p.y[(pos + 1) * C ..][0..C];
            const y2 = p.y[(pos + 2) * C ..][0..C];
            const y3 = p.y[(pos + 3) * C ..][0..C];
            var oc: usize = 0;
            while (oc < C) : (oc += 4) {
                const w0 = p.w[(oc + 0) * C ..][0..C];
                const w1 = p.w[(oc + 1) * C ..][0..C];
                const w2 = p.w[(oc + 2) * C ..][0..C];
                const w3 = p.w[(oc + 3) * C ..][0..C];
                var a00: V4 = zero;
                var a01: V4 = zero;
                var a02: V4 = zero;
                var a03: V4 = zero;
                var a10: V4 = zero;
                var a11: V4 = zero;
                var a12: V4 = zero;
                var a13: V4 = zero;
                var a20: V4 = zero;
                var a21: V4 = zero;
                var a22: V4 = zero;
                var a23: V4 = zero;
                var a30: V4 = zero;
                var a31: V4 = zero;
                var a32: V4 = zero;
                var a33: V4 = zero;
                var i: usize = 0;
                while (i < C) : (i += 4) {
                    const vx0: V4 = x0[i..][0..4].*;
                    const vx1: V4 = x1[i..][0..4].*;
                    const vx2: V4 = x2[i..][0..4].*;
                    const vx3: V4 = x3[i..][0..4].*;
                    const vw0: V4 = w0[i..][0..4].*;
                    const vw1: V4 = w1[i..][0..4].*;
                    const vw2: V4 = w2[i..][0..4].*;
                    const vw3: V4 = w3[i..][0..4].*;
                    a00 += vx0 * vw0;
                    a01 += vx0 * vw1;
                    a02 += vx0 * vw2;
                    a03 += vx0 * vw3;
                    a10 += vx1 * vw0;
                    a11 += vx1 * vw1;
                    a12 += vx1 * vw2;
                    a13 += vx1 * vw3;
                    a20 += vx2 * vw0;
                    a21 += vx2 * vw1;
                    a22 += vx2 * vw2;
                    a23 += vx2 * vw3;
                    a30 += vx3 * vw0;
                    a31 += vx3 * vw1;
                    a32 += vx3 * vw2;
                    a33 += vx3 * vw3;
                }
                const bv: V4 = p.b[oc..][0..4].*;
                const r0: V4 = .{ @reduce(.Add, a00), @reduce(.Add, a01), @reduce(.Add, a02), @reduce(.Add, a03) };
                const r1: V4 = .{ @reduce(.Add, a10), @reduce(.Add, a11), @reduce(.Add, a12), @reduce(.Add, a13) };
                const r2: V4 = .{ @reduce(.Add, a20), @reduce(.Add, a21), @reduce(.Add, a22), @reduce(.Add, a23) };
                const r3: V4 = .{ @reduce(.Add, a30), @reduce(.Add, a31), @reduce(.Add, a32), @reduce(.Add, a33) };
                y0[oc..][0..4].* = @max(r0 + bv, zero);
                y1[oc..][0..4].* = @max(r1 + bv, zero);
                y2[oc..][0..4].* = @max(r2 + bv, zero);
                y3[oc..][0..4].* = @max(r3 + bv, zero);
            }
        }
        while (pos < p1) : (pos += 1) {
            const x = p.x[pos * C ..][0..C];
            const y = p.y[pos * C ..][0..C];
            var oc: usize = 0;
            while (oc < C) : (oc += 4) {
                const w0 = p.w[(oc + 0) * C ..][0..C];
                const w1 = p.w[(oc + 1) * C ..][0..C];
                const w2 = p.w[(oc + 2) * C ..][0..C];
                const w3 = p.w[(oc + 3) * C ..][0..C];
                var a0: V4 = zero;
                var a1: V4 = zero;
                var a2: V4 = zero;
                var a3: V4 = zero;
                var i: usize = 0;
                while (i < C) : (i += 4) {
                    const vx: V4 = x[i..][0..4].*;
                    a0 += vx * @as(V4, w0[i..][0..4].*);
                    a1 += vx * @as(V4, w1[i..][0..4].*);
                    a2 += vx * @as(V4, w2[i..][0..4].*);
                    a3 += vx * @as(V4, w3[i..][0..4].*);
                }
                const bv: V4 = p.b[oc..][0..4].*;
                const r: V4 = .{ @reduce(.Add, a0), @reduce(.Add, a1), @reduce(.Add, a2), @reduce(.Add, a3) };
                y[oc..][0..4].* = @max(r + bv, zero);
            }
        }
    }
};

fn preEncodeTile(m: *const Model, w: *Work, pool: *Pool, n_mel: usize, e0: usize, e1: usize) void {
    const h1 = rowsOf(n_mel);
    const h2 = rowsOf(h1);
    const r2_lo = if (e0 == 0) 0 else 2 * e0 - 1;
    const r2_hi = @min(h2, 2 * (e1 - 1) + 2);
    const r1_lo = if (r2_lo == 0) 0 else 2 * r2_lo - 1;
    const r1_hi = @min(h1, 2 * (r2_hi - 1) + 2);

    const c0: DwStage = .{ .in = w.mel, .in_lo = 0, .in_rows = n_mel, .in_total = n_mel, .in_w = 128, .out = w.s1, .out_lo = r1_lo, .out_w = 64, .w = &m.conv0, .b = m.conv0_b, .single_channel = true };
    pool.each(DwStage, DwStage.task, &c0, r1_hi - r1_lo);
    const c2: DwStage = .{ .in = w.s1, .in_lo = @intCast(r1_lo), .in_rows = r1_hi - r1_lo, .in_total = h1, .in_w = 64, .out = w.s2a, .out_lo = r2_lo, .out_w = 32, .w = &m.conv2, .b = m.conv2_b, .single_channel = false };
    pool.each(DwStage, DwStage.task, &c2, r2_hi - r2_lo);
    const n2 = (r2_hi - r2_lo) * 32;
    const c3: Pointwise = .{ .x = w.s2a, .y = w.s2b, .w = m.conv3, .b = m.conv3_b, .n = n2 };
    pool.each(Pointwise, Pointwise.task, &c3, (n2 + Pointwise.per_task - 1) / Pointwise.per_task);
    const c5: DwStage = .{ .in = w.s2b, .in_lo = @intCast(r2_lo), .in_rows = r2_hi - r2_lo, .in_total = h2, .in_w = 32, .out = w.s3a, .out_lo = e0, .out_w = 16, .w = &m.conv5, .b = m.conv5_b, .single_channel = false };
    pool.each(DwStage, DwStage.task, &c5, e1 - e0);
    const n3 = (e1 - e0) * 16;
    const c6: Pointwise = .{ .x = w.s3a, .y = w.s3b, .w = m.conv6, .b = m.conv6_b, .n = n3 };
    pool.each(Pointwise, Pointwise.task, &c6, (n3 + Pointwise.per_task - 1) / Pointwise.per_task);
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
    valid_frames: usize = std.math.maxInt(usize),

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
            .glu_dw => glu(w, i, c.valid_frames),
            .pos => {},
        }
    }
};

fn eachRow(pool: *Pool, ctx: RowsCtx, n: usize) void {
    pool.each(RowsCtx, RowsCtx.task, &ctx, n);
}

pub const samples_per_enc_frame = 8 * limits.hop; // 1280 samples (80 ms)
pub const max_stream_window_frames = 64;
pub const max_stream_window_samples = max_stream_window_frames * samples_per_enc_frame;

/// Chunked attention + conv overhang mask for NeMo `chunked_limited_with_rc`
/// buffered streaming (matches `transcribe.cpp/src/arch/parakeet/model.cpp`).
pub const StreamMask = struct {
    left_frames: usize,
    chunk_frames: usize,
    right_frames: usize,
    valid_frames: usize,

    pub inline fn bounds(m: StreamMask, q: usize, T: usize) struct { lo: usize, hi: usize } {
        const P = @min(m.valid_frames, T);
        if (q >= P) {
            // Padded overhang query: attend to frame 0 so softmax stays finite;
            // overhang frames are zeroed by conv pad mask and never decoded.
            return .{ .lo = 0, .hi = 0 };
        }
        const c_q = q / m.chunk_frames;
        const start = c_q * m.chunk_frames;
        const lo = if (start > m.left_frames) start - m.left_frames else 0;
        const hi_unclamped = start + m.chunk_frames - 1 + m.right_frames;
        const max_k = if (P > 0) P - 1 else 0;
        const hi = @min(hi_unclamped, max_k);
        return .{ .lo = @min(lo, hi), .hi = hi };
    }
};

fn glu(w: *Work, t: usize, valid_frames: usize) void {
    const V4 = @Vector(4, f32);
    const dst = w.att[t * D ..][0..D];
    if (t >= valid_frames) {
        @memset(dst, 0);
        return;
    }
    const src = w.h[t * 2 * D ..][0 .. 2 * D];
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

pub const attn_block = 8;

const Attn = struct {
    w: *Work,
    t: usize,
    mask: ?StreamMask = null,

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

        // Compute scores[q, j] = sum_d (qu[i,d]*kt[d,j] + qv[i,d]*pt[d,T-1-i+j])
        // with 4 explicit register accumulators (no runtime-indexed array spills)
        // so scores are written once instead of streamed through L1 128 times.
        const h_off = h * DH;
        const zero4: V4 = @splat(0);
        var sq0: usize = 0;
        while (sq0 + 4 <= nq) : (sq0 += 4) {
            const r0 = first + sq0;
            const r1 = r0 + 1;
            const r2 = r0 + 2;
            const r3 = r0 + 3;
            const qu0 = w.qu[r0 * D + h_off ..][0..DH];
            const qu1 = w.qu[r1 * D + h_off ..][0..DH];
            const qu2 = w.qu[r2 * D + h_off ..][0..DH];
            const qu3 = w.qu[r3 * D + h_off ..][0..DH];
            const qv0 = w.qv[r0 * D + h_off ..][0..DH];
            const qv1 = w.qv[r1 * D + h_off ..][0..DH];
            const qv2 = w.qv[r2 * D + h_off ..][0..DH];
            const qv3 = w.qv[r3 * D + h_off ..][0..DH];
            const p0_off = T - 1 - r0;
            const p1_off = T - 1 - r1;
            const p2_off = T - 1 - r2;
            const p3_off = T - 1 - r3;
            var j: usize = 0;
            while (j + 4 <= T) : (j += 4) {
                var a0: V4 = zero4;
                var a1: V4 = zero4;
                var a2: V4 = zero4;
                var a3: V4 = zero4;
                for (0..DH) |d| {
                    const kt_v: V4 = w.kt[(h_off + d) * T + j ..][0..4].*;
                    const prow = w.pt[(h_off + d) * P ..][0..P];
                    a0 += @as(V4, @splat(qu0[d])) * kt_v + @as(V4, @splat(qv0[d])) * @as(V4, prow[p0_off + j ..][0..4].*);
                    a1 += @as(V4, @splat(qu1[d])) * kt_v + @as(V4, @splat(qv1[d])) * @as(V4, prow[p1_off + j ..][0..4].*);
                    a2 += @as(V4, @splat(qu2[d])) * kt_v + @as(V4, @splat(qv2[d])) * @as(V4, prow[p2_off + j ..][0..4].*);
                    a3 += @as(V4, @splat(qu3[d])) * kt_v + @as(V4, @splat(qv3[d])) * @as(V4, prow[p3_off + j ..][0..4].*);
                }
                base[(sq0 + 0) * stride + j ..][0..4].* = a0;
                base[(sq0 + 1) * stride + j ..][0..4].* = a1;
                base[(sq0 + 2) * stride + j ..][0..4].* = a2;
                base[(sq0 + 3) * stride + j ..][0..4].* = a3;
            }
            while (j < T) : (j += 1) {
                var a0: f32 = 0;
                var a1: f32 = 0;
                var a2: f32 = 0;
                var a3: f32 = 0;
                for (0..DH) |d| {
                    const kt_s = w.kt[(h_off + d) * T + j];
                    const prow = w.pt[(h_off + d) * P ..][0..P];
                    a0 += qu0[d] * kt_s + qv0[d] * prow[p0_off + j];
                    a1 += qu1[d] * kt_s + qv1[d] * prow[p1_off + j];
                    a2 += qu2[d] * kt_s + qv2[d] * prow[p2_off + j];
                    a3 += qu3[d] * kt_s + qv3[d] * prow[p3_off + j];
                }
                base[(sq0 + 0) * stride + j] = a0;
                base[(sq0 + 1) * stride + j] = a1;
                base[(sq0 + 2) * stride + j] = a2;
                base[(sq0 + 3) * stride + j] = a3;
            }
        }
        while (sq0 < nq) : (sq0 += 1) {
            const r0 = first + sq0;
            const qu0 = w.qu[r0 * D + h_off ..][0..DH];
            const qv0 = w.qv[r0 * D + h_off ..][0..DH];
            const p0_off = T - 1 - r0;
            var j: usize = 0;
            while (j + 4 <= T) : (j += 4) {
                var a0: V4 = zero4;
                for (0..DH) |d| {
                    const kt_v: V4 = w.kt[(h_off + d) * T + j ..][0..4].*;
                    const prow = w.pt[(h_off + d) * P ..][0..P];
                    a0 += @as(V4, @splat(qu0[d])) * kt_v + @as(V4, @splat(qv0[d])) * @as(V4, prow[p0_off + j ..][0..4].*);
                }
                base[sq0 * stride + j ..][0..4].* = a0;
            }
            while (j < T) : (j += 1) {
                var a0: f32 = 0;
                for (0..DH) |d| {
                    const kt_s = w.kt[(h_off + d) * T + j];
                    const prow = w.pt[(h_off + d) * P ..][0..P];
                    a0 += qu0[d] * kt_s + qv0[d] * prow[p0_off + j];
                }
                base[sq0 * stride + j] = a0;
            }
        }

        const scale = 1.0 / @sqrt(@as(f32, DH));
        for (0..nq) |q| {
            const s = base[q * stride ..][0..n4];
            var mx: f32 = -std.math.inf(f32);
            if (c.mask) |sm| {
                const bd = sm.bounds(first + q, T);
                for (0..T) |kk| {
                    if (kk < bd.lo or kk > bd.hi) {
                        s[kk] = -std.math.inf(f32);
                    } else {
                        s[kk] *= scale;
                        mx = @max(mx, s[kk]);
                    }
                }
            } else {
                for (s[0..T]) |*e| {
                    e.* *= scale;
                    mx = @max(mx, e.*);
                }
            }
            for (s[T..n4]) |*e| e.* = -std.math.inf(f32);
            var sum: V4 = @splat(0);
            var k_i: usize = 0;
            while (k_i < n4) : (k_i += 4) {
                const e = k.exp4(@as(V4, s[k_i..][0..4].*) - @as(V4, @splat(mx)));
                s[k_i..][0..4].* = e;
                sum += e;
            }
            const inv_v: V4 = @splat(1.0 / @reduce(.Add, sum));
            k_i = 0;
            while (k_i < n4) : (k_i += 4) s[k_i..][0..4].* = @as(V4, s[k_i..][0..4].*) * inv_v;
        }

        // Register-blocked scores @ V: accumulate 16 channels x up to 4 queries in
        // NEON registers so w.att is written once instead of T times per query.
        var q0: usize = 0;
        while (q0 < nq) : (q0 += 4) {
            const qn = @min(@as(usize, 4), nq - q0);
            var d: usize = 0;
            while (d < DH) : (d += 16) {
                var a0: [4]V4 = @splat(@splat(0));
                var a1: [4]V4 = @splat(@splat(0));
                var a2: [4]V4 = @splat(@splat(0));
                var a3: [4]V4 = @splat(@splat(0));
                for (0..T) |jj| {
                    const v = w.v[jj * D + h_off + d ..][0..16];
                    const v0: V4 = v[0..4].*;
                    const v1: V4 = v[4..8].*;
                    const v2: V4 = v[8..12].*;
                    const v3: V4 = v[12..16].*;
                    const s0: V4 = @splat(base[(q0 + 0) * stride + jj]);
                    a0[0] += s0 * v0;
                    a0[1] += s0 * v1;
                    a0[2] += s0 * v2;
                    a0[3] += s0 * v3;
                    if (qn > 1) {
                        const s1: V4 = @splat(base[(q0 + 1) * stride + jj]);
                        a1[0] += s1 * v0;
                        a1[1] += s1 * v1;
                        a1[2] += s1 * v2;
                        a1[3] += s1 * v3;
                    }
                    if (qn > 2) {
                        const s2: V4 = @splat(base[(q0 + 2) * stride + jj]);
                        a2[0] += s2 * v0;
                        a2[1] += s2 * v1;
                        a2[2] += s2 * v2;
                        a2[3] += s2 * v3;
                    }
                    if (qn > 3) {
                        const s3: V4 = @splat(base[(q0 + 3) * stride + jj]);
                        a3[0] += s3 * v0;
                        a3[1] += s3 * v1;
                        a3[2] += s3 * v2;
                        a3[3] += s3 * v3;
                    }
                }
                const out0 = w.att[(first + q0 + 0) * D + h_off + d ..][0..16];
                out0[0..4].* = a0[0];
                out0[4..8].* = a0[1];
                out0[8..12].* = a0[2];
                out0[12..16].* = a0[3];
                if (qn > 1) {
                    const out1 = w.att[(first + q0 + 1) * D + h_off + d ..][0..16];
                    out1[0..4].* = a1[0];
                    out1[4..8].* = a1[1];
                    out1[8..12].* = a1[2];
                    out1[12..16].* = a1[3];
                }
                if (qn > 2) {
                    const out2 = w.att[(first + q0 + 2) * D + h_off + d ..][0..16];
                    out2[0..4].* = a2[0];
                    out2[4..8].* = a2[1];
                    out2[8..12].* = a2[2];
                    out2[12..16].* = a2[3];
                }
                if (qn > 3) {
                    const out3 = w.att[(first + q0 + 3) * D + h_off + d ..][0..16];
                    out3[0..4].* = a3[0];
                    out3[4..8].* = a3[1];
                    out3[8..12].* = a3[2];
                    out3[12..16].* = a3[3];
                }
            }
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

pub const Phase = enum { pre, ff, qkv, pos, attn, out, conv_pw, conv_dw, norm };
pub var profile: [@typeInfo(Phase).@"enum".field_names.len]u64 = @splat(0);
var mark: u64 = 0;

fn lap(ph: Phase) void {
    const t = @import("engine.zig").now();
    profile[@intFromEnum(ph)] += t - mark;
    mark = t;
}

fn block(pool: *Pool, w: *Work, b: *const Block, T: usize, mask: ?StreamMask) void {
    const valid_frames = if (mask) |sm| sm.valid_frames else T;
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
    const at: Attn = .{ .w = w, .t = T, .mask = mask };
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
    eachRow(pool, .{ .w = w, .b = b, .t = T, .which = .glu_dw, .valid_frames = valid_frames }, T);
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

const pos_div: [D / 2]f32 = blk: {
    @setEvalBranchQuota(10_000);
    var arr: [D / 2]f32 = undefined;
    const ln10000 = @log(@as(f32, 10000.0));
    for (0..D / 2) |j| {
        arr[j] = @exp(@as(f32, @floatFromInt(2 * j)) * (-ln10000 / @as(f32, D)));
    }
    break :blk arr;
};

fn fillPos(w: *Work, T: usize) void {
    if (w.pos_cached_t == T) return;
    const P = 2 * T - 1;
    for (0..P) |i| {
        const pos: f32 = @floatFromInt(@as(isize, @intCast(T - 1)) - @as(isize, @intCast(i)));
        const row = w.pos[i * D ..][0..D];
        for (0..D / 2) |j| {
            const a = pos * pos_div[j];
            row[2 * j] = @sin(a);
            row[2 * j + 1] = @cos(a);
        }
    }
    w.pos_cached_t = T;
}

pub fn encode(m: *const Model, w: *Work, pool: *Pool, n_mel: usize) usize {
    return encodeMasked(m, w, pool, n_mel, null);
}

pub fn encodeMasked(m: *const Model, w: *Work, pool: *Pool, n_mel: usize, mask: ?StreamMask) usize {
    const T = encFrames(n_mel);
    assert(T <= limits.max_enc_frames);
    if (ane.active()) {
        preEncode(m, w, pool, n_mel, T);
        if (encodeAne(m, w, pool, T, mask)) return T;
        ane.disable();
        std.log.warn("ane-d failed; encoding on the CPU", .{});
    }
    preEncode(m, w, pool, n_mel, T);
    for (m.blocks[0..m.n_layers]) |*b| block(pool, w, b, T, mask);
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

const AneMat = enum(u16) { ff1_up0, ff1_up1, ff1_dn0, ff1_dn1, q, k, v, o, pos, pw1, pw2, ff2_up0, ff2_up1, ff2_dn0, ff2_dn1 };
pub const ane_per_block = @typeInfo(AneMat).@"enum".field_names.len;
pub const max_ane_mats = L * ane_per_block;

fn aneId(block_index: usize, mat: AneMat) u16 {
    return @intCast(block_index * ane_per_block + @intFromEnum(mat));
}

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
        const H4 = @Vector(4, f16);
        for (c.targets) |t| {
            const o = ane.out(t.out, t.n)[r * t.n ..][0..t.n];
            const y = t.y[(c.r0 + r) * t.ldy + t.col ..][0..t.n];
            var j: usize = 0;
            while (j < t.n) : (j += 4) {
                var v: V4 = @floatCast(@as(H4, o[j..][0..4].*));
                if (t.bias) |b| v += @as(V4, b[j..][0..4].*);
                if (t.add) v += @as(V4, y[j..][0..4].*);
                y[j..][0..4].* = v;
            }
        }
    }
};

const FfDownAne = struct {
    h: []const f32,
    x: []f32,
    b2: []const f32,
    r0: usize,

    fn toIn(c: *const FfDownAne, r: usize) void {
        const row = c.h[(c.r0 + r) * FF ..][0..FF];
        k.toF16(row[0 .. FF / 2], ane.in(.x2048, FF / 2)[r * (FF / 2) ..][0 .. FF / 2]);
        k.toF16(row[FF / 2 .. FF], ane.in(.u0, FF / 2)[r * (FF / 2) ..][0 .. FF / 2]);
    }

    fn fromOutAddHalf(c: *const FfDownAne, r: usize) void {
        const V4 = @Vector(4, f32);
        const H4 = @Vector(4, f16);
        const half: V4 = @splat(0.5);
        const o0 = ane.out(.o0, D)[r * D ..][0..D];
        const o1 = ane.out(.o1, D)[r * D ..][0..D];
        const x = c.x[(c.r0 + r) * D ..][0..D];
        var j: usize = 0;
        while (j < D) : (j += 4) {
            const v0: V4 = @floatCast(@as(H4, o0[j..][0..4].*));
            const v1: V4 = @floatCast(@as(H4, o1[j..][0..4].*));
            const b: V4 = c.b2[j..][0..4].*;
            x[j..][0..4].* = @as(V4, x[j..][0..4].*) + half * (v0 + v1 + b);
        }
    }
};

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
    // Batch both K-halves (dn0 + dn1) into a single ANE SUBMIT_BATCH call using
    // .x2048 and .u0 as inputs and .o0/.o1 as outputs, then fuse x += 0.5*(o0+o1+b2).
    const steps = [_]ane.Step{
        .{ .mat = up0 + 2, .in = @intFromEnum(ane.Buf.x2048), .out = @intFromEnum(ane.Buf.o0) },
        .{ .mat = up0 + 3, .in = @intFromEnum(ane.Buf.u0), .out = @intFromEnum(ane.Buf.o1) },
    };
    var r0: usize = 0;
    while (r0 < T) : (r0 += ane.rows) {
        const n = @min(ane.rows, T - r0);
        const c: FfDownAne = .{ .h = w.h, .x = w.x, .b2 = b2, .r0 = r0 };
        pool.each(FfDownAne, FfDownAne.toIn, &c, n);
        if (!ane.run(&steps, sg)) return false;
        pool.each(FfDownAne, FfDownAne.fromOutAddHalf, &c, n);
    }
    return true;
}

fn blockAne(pool: *Pool, w: *Work, b: *const Block, bi: usize, T: usize, mask: ?StreamMask) bool {
    const valid_frames = if (mask) |sm| sm.valid_frames else T;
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
    const at: Attn = .{ .w = w, .t = T, .mask = mask };
    pool.each(Attn, Attn.task, &at, Attn.tasks(T));
    lap(.attn);
    if (!aneLinear(pool, w.att, D, 0, D, T, sg, &.{.{ .mat = aneId(bi, .o), .out = .o0, .n = D, .y = w.x, .ldy = D, .bias = b.bo, .add = true }})) return false;
    lap(.out);

    eachRow(pool, .{ .w = w, .b = b, .t = T, .which = .ln_conv }, T);
    lap(.norm);
    if (!aneLinear(pool, w.xn, D, 0, D, T, sg, &.{.{ .mat = aneId(bi, .pw1), .out = .u0, .n = 2 * D, .y = w.h, .ldy = 2 * D, .bias = b.pw1_b }})) return false;
    lap(.conv_pw);
    eachRow(pool, .{ .w = w, .b = b, .t = T, .which = .glu_dw, .valid_frames = valid_frames }, T);
    const dwc: DwTime = .{ .w = w, .b = b, .t = T };
    pool.each(DwTime, DwTime.task, &dwc, T);
    lap(.conv_dw);
    if (!aneLinear(pool, w.xn, D, 0, D, T, sg, &.{.{ .mat = aneId(bi, .pw2), .out = .o0, .n = D, .y = w.x, .ldy = D, .bias = b.pw2_b, .add = true }})) return false;
    lap(.conv_pw);

    eachRow(pool, .{ .w = w, .b = b, .t = T, .which = .ln_ff2 }, T);
    lap(.norm);
    if (!ffAne(pool, w, T, bi, .ff2_up0, b.ff2_b1, b.ff2_b2)) return false;
    lap(.ff);

    eachRow(pool, .{ .w = w, .b = b, .t = T, .which = .ln_out }, T);
    lap(.norm);
    return true;
}

fn encodeAne(m: *const Model, w: *Work, pool: *Pool, T: usize, mask: ?StreamMask) bool {
    for (m.blocks[0..m.n_layers], 0..) |*b, i| if (!blockAne(pool, w, b, i, T, mask)) return false;
    for (w.x[0 .. T * D]) |v| if (!std.math.isFinite(v)) return false;
    return true;
}

const Lstm = struct {
    h: [limits.pred_layers][PH]f32 = @splat(@splat(0)),
    c: [limits.pred_layers][PH]f32 = @splat(@splat(0)),
};

const wx0_cache_sets = 64;
const wx0_cache_ways = 2;
const wx0_cache_slots = wx0_cache_sets * wx0_cache_ways;
const dec_batch = 4;

pub const DecodeCache = struct {
    model_embed_ptr: usize = 0,
    tags: [wx0_cache_slots]i32 = @splat(-1),
    lru: [wx0_cache_sets]u1 = @splat(0),
    sos_ready: bool = false,
    sos_next: Lstm = .{},
    sos_pred_proj: [JH]f32 = @splat(0),

    fn ensureModel(c: *DecodeCache, m: *const Model) void {
        const ptr = @intFromPtr(m.embed.blocks.ptr);
        if (c.model_embed_ptr == ptr) return;
        c.* = .{ .model_embed_ptr = ptr };
    }
};

/// Stateful RNN-T greedy decoder state carried across streaming chunks
/// (or initialized fresh for 1-shot offline decode).
pub const DecodeState = struct {
    state: Lstm = .{},
    next: Lstm = .{},
    pred_proj: [JH]f32 = @splat(0),
    last_token: ?usize = null,
    pred_ready: bool = false,

    pub fn reset(ds: *DecodeState) void {
        ds.* = .{};
    }
};

fn matvecDec(pool: *Pool, wt: k.Q8Weight, bias: ?[]const f32, x: []const f32, scratch: []k.BlockQ8, y: []f32) void {
    k.quantizeRow(x, scratch[0 .. x.len / 32]);
    k.matmulQ8(pool, wt, bias, scratch, 1, y, wt.rows);
}

fn dequantRow(wt: k.Q8Weight, r: usize, out: []f32) void {
    for (wt.row(r), 0..) |b, i| {
        const d: f32 = b.d;
        for (b.qs, 0..) |q, j| out[i * 32 + j] = d * @as(f32, @floatFromInt(q));
    }
}

fn lookupWx0(m: *const Model, w: *Work, pool: *Pool, tok: usize, scratch: []k.BlockQ8) []const f32 {
    const g_elems = 4 * PH;
    const set = tok & (wx0_cache_sets - 1);
    const s0 = set * wx0_cache_ways;
    const tok_i: i32 = @intCast(tok);
    if (w.dec_cache.tags[s0] == tok_i) {
        w.dec_cache.lru[set] = 1;
        return w.wx0_cache[s0 * g_elems ..][0..g_elems];
    }
    if (w.dec_cache.tags[s0 + 1] == tok_i) {
        w.dec_cache.lru[set] = 0;
        return w.wx0_cache[(s0 + 1) * g_elems ..][0..g_elems];
    }
    const way: usize = if (w.dec_cache.tags[s0] < 0)
        0
    else if (w.dec_cache.tags[s0 + 1] < 0)
        1
    else
        w.dec_cache.lru[set];
    w.dec_cache.tags[s0 + way] = tok_i;
    w.dec_cache.lru[set] = @intCast(way ^ 1);
    const dst = w.wx0_cache[(s0 + way) * g_elems ..][0..g_elems];
    var emb: [PH]f32 = undefined;
    dequantRow(m.embed, tok, &emb);
    matvecDec(pool, m.lstm_wx[0], m.lstm_b[0], &emb, scratch, dst);
    return dst;
}

fn lstmGatesUpdate(gates: []const f32, prev_c: []const f32, out_h: []f32, out_c: []f32) void {
    const V4 = @Vector(4, f32);
    var j: usize = 0;
    while (j < PH) : (j += 4) {
        const i_g = k.sigmoid4(gates[j..][0..4].*);
        const f_g = k.sigmoid4(gates[PH + j ..][0..4].*);
        const g_g = k.tanh4(gates[2 * PH + j ..][0..4].*);
        const o_g = k.sigmoid4(gates[3 * PH + j ..][0..4].*);
        const pc: V4 = prev_c[j..][0..4].*;
        const nc = f_g * pc + i_g * g_g;
        out_c[j..][0..4].* = nc;
        out_h[j..][0..4].* = o_g * k.tanh4(nc);
    }
}

fn predictStep(m: *const Model, w: *Work, pool: *Pool, tok: ?usize, is_sos: bool, from: *const Lstm, to: *Lstm, pred_proj: *[JH]f32) void {
    if (is_sos and w.dec_cache.sos_ready) {
        to.* = w.dec_cache.sos_next;
        pred_proj.* = w.dec_cache.sos_pred_proj;
        return;
    }
    var gates: [4 * PH]f32 = undefined;
    var gh: [4 * PH]f32 = undefined;
    var scratch: [PH / 32]k.BlockQ8 = undefined;

    // Layer 0: reuse cached Wx[0] @ embed[tok] + b[0] (or plain b[0] on SOS).
    const bias0: []const f32 = if (tok) |tk| lookupWx0(m, w, pool, tk, &scratch) else m.lstm_b[0];
    if (is_sos) {
        // h_prev is identically zero on SOS -> Wh[0] @ 0 + b[0] = b[0].
        @memcpy(&gates, bias0);
    } else {
        matvecDec(pool, m.lstm_wh[0], bias0, &from.h[0], &scratch, &gates);
    }
    lstmGatesUpdate(&gates, &from.c[0], &to.h[0], &to.c[0]);

    // Layers 1..L-1
    for (1..limits.pred_layers) |l| {
        const x_in = &to.h[l - 1];
        matvecDec(pool, m.lstm_wx[l], m.lstm_b[l], x_in, &scratch, &gates);
        if (!is_sos) {
            matvecDec(pool, m.lstm_wh[l], null, &from.h[l], &scratch, &gh);
            const V4 = @Vector(4, f32);
            var j: usize = 0;
            while (j < 4 * PH) : (j += 4) {
                gates[j..][0..4].* = @as(V4, gates[j..][0..4].*) + @as(V4, gh[j..][0..4].*);
            }
        }
        lstmGatesUpdate(&gates, &from.c[l], &to.h[l], &to.c[l]);
    }
    matvecDec(pool, m.joint_pred, m.joint_pred_b, &to.h[limits.pred_layers - 1], &scratch, pred_proj);
    if (is_sos) {
        w.dec_cache.sos_next = to.*;
        w.dec_cache.sos_pred_proj = pred_proj.*;
        w.dec_cache.sos_ready = true;
    }
}

/// Decodes `t_count` encoder frames starting at `w.x[t_start * D ..]` into
/// `out_tokens` (starting at `out_start`), updating `ds` in place so callers
/// can run either 1-shot offline or stateful chunked streaming.
pub fn decodeSlice(
    m: *const Model,
    w: *Work,
    pool: *Pool,
    t_start: usize,
    t_count: usize,
    ds: *DecodeState,
    is_offline_start: bool,
    out_start: usize,
) usize {
    if (t_count == 0) return out_start;
    w.dec_cache.ensureModel(m);

    // Project the encoder frames through joint_enc in one batched matmul.
    const x_slice = w.x[t_start * D ..][0 .. t_count * D];
    k.quantizeRows(pool, x_slice, t_count, D, w.xq);
    k.matmulQ8(pool, m.joint_enc, m.joint_enc_b, w.xq, t_count, w.enc_proj, JH);

    if (!ds.pred_ready) {
        predictStep(m, w, pool, ds.last_token, is_offline_start and ds.last_token == null, &ds.state, &ds.next, &ds.pred_proj);
        ds.pred_ready = true;
    }

    var n_tok = out_start;
    var t: usize = 0;
    var symbols: usize = 0;
    var hidden: [dec_batch * JH]f32 = undefined;
    var hq: [dec_batch * (JH / 32)]k.BlockQ8 = undefined;
    var logits: [dec_batch * V]f32 = undefined;
    var batch_base: usize = 0;
    var batch_len: usize = 0;

    const V4 = @Vector(4, f32);
    const zero4: V4 = @splat(0);

    while (t < t_count) {
        // Speculatively batch up to 4 frames through joint_out while predictor is
        // unchanged (reuses joint_out weights 4x across consecutive blank frames).
        if (batch_len == 0 or t < batch_base or t >= batch_base + batch_len) {
            const nb = @min(@as(usize, dec_batch), t_count - t);
            for (0..nb) |b| {
                const ep = w.enc_proj[(t + b) * JH ..][0..JH];
                const dst = hidden[b * JH ..][0..JH];
                var j: usize = 0;
                while (j < JH) : (j += 4) {
                    dst[j..][0..4].* = @max(@as(V4, ep[j..][0..4].*) + @as(V4, ds.pred_proj[j..][0..4].*), zero4);
                }
                k.quantizeRow(dst, hq[b * (JH / 32) ..][0 .. JH / 32]);
            }
            k.matmulQ8(pool, m.joint_out, m.joint_out_b, &hq, nb, &logits, V);
            batch_base = t;
            batch_len = nb;
        }

        const cur_logits = logits[(t - batch_base) * V ..][0..V];
        const best = std.mem.indexOfMax(f32, cur_logits);
        if (best == limits.blank) {
            t += 1;
            symbols = 0;
            continue;
        }
        assert(n_tok < w.tokens.len);
        w.tokens[n_tok] = @intCast(best);
        n_tok += 1;
        ds.state = ds.next;
        ds.last_token = best;
        predictStep(m, w, pool, best, false, &ds.state, &ds.next, &ds.pred_proj);
        batch_len = 0;
        symbols += 1;
        if (symbols >= limits.max_symbols_per_frame) {
            t += 1;
            symbols = 0;
        }
    }
    return n_tok;
}

pub fn decode(m: *const Model, w: *Work, pool: *Pool, T: usize) usize {
    var ds: DecodeState = .{};
    return decodeSlice(m, w, pool, 0, T, &ds, true, 0);
}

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
