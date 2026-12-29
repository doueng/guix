const std = @import("std");
const linux = std.os.linux;
const assert = std.debug.assert;
const limits = @import("limits.zig");
const gguf = @import("gguf.zig");
const mel = @import("mel.zig");
const parakeet = @import("parakeet.zig");
const Pool = @import("pool.zig");
const ane = @import("ane.zig");

pub const Timing = struct {
    mel_ns: u64 = 0,
    encode_ns: u64 = 0,
    decode_ns: u64 = 0,
    enc_frames: usize = 0,
    ane: bool = false,
};

file: gguf.File = undefined,
model: parakeet.Model = undefined,
loaded: bool = false,
work: parakeet.Work = undefined,
arena: []align(limits.page) u8 = &.{},
frontend: mel.Frontend = undefined,
pool: Pool = undefined,
text: [limits.max_text_bytes]u8 = undefined,
timing: Timing = .{},
ane_mats: [parakeet.max_ane_mats]ane.Mat = undefined,

const Engine = @This();

pub fn now() u64 {
    var ts: linux.timespec = undefined;
    _ = linux.clock_gettime(.MONOTONIC, &ts);
    return @as(u64, @intCast(ts.sec)) * std.time.ns_per_s + @as(u64, @intCast(ts.nsec));
}

pub fn init(e: *Engine) !void {
    const size = parakeet.Work.bytes();
    const rc = linux.mmap(null, size, .{ .READ = true, .WRITE = true }, .{ .TYPE = .PRIVATE, .ANONYMOUS = true, .NORESERVE = true }, -1, 0);
    if (linux.errno(rc) != .SUCCESS) return error.OutOfMemory;
    e.arena = @as([*]align(limits.page) u8, @ptrFromInt(rc))[0..size];
    _ = e.work.carve(e.arena);
    e.frontend.init();
    try e.pool.start();
}

pub fn load(e: *Engine, path: [*:0]const u8) !void {
    if (e.loaded) return;
    try gguf.open(&e.file, path);
    errdefer gguf.unmap(&e.file);
    try parakeet.load(&e.model, &e.file);
    e.loaded = true;
}

pub fn accelBegin(e: *Engine, path: [*:0]const u8) void {
    assert(e.loaded);
    const mats = parakeet.aneMats(&e.model, &e.ane_mats);
    _ = ane.begin(path, e.file.map.len, e.file.mtime_ns, mats, parakeet.ane_per_block);
}

pub fn accelReady(e: *Engine, timeout_ms: i32) bool {
    _ = e;
    return ane.ready(timeout_ms);
}

pub fn accelClose(e: *Engine) void {
    _ = e;
    ane.close();
}

pub fn prefault(e: *Engine) void {
    assert(e.loaded);
    const map = e.file.map;
    // Always trigger asynchronous kernel readahead; only block on synchronous
    // MADV_POPULATE_READ when ANE is not handling the 24 encoder blocks. When
    // ane-d is pending/active, eko only reads pre-encode/norms/decoder (~15 MB),
    // so faulting all 698 MB stalls cold dictations by 1-2 s for unused pages.
    _ = linux.madvise(@constCast(map.ptr), map.len, linux.MADV.WILLNEED);
    if (!ane.isPending()) {
        const madv_populate_read = 22;
        _ = linux.madvise(@constCast(map.ptr), map.len, madv_populate_read);
    }
}

pub fn unload(e: *Engine) void {
    if (!e.loaded) return;
    gguf.unmap(&e.file);
    e.loaded = false;
}

pub fn release(e: *Engine) void {
    _ = linux.madvise(e.arena.ptr, e.arena.len, linux.MADV.DONTNEED);
}

pub fn transcribe(e: *Engine, pcm: []const f32) []const u8 {
    assert(e.loaded);
    if (pcm.len < limits.n_fft) return "";
    const n = @min(pcm.len, limits.max_samples);
    const t0 = now();
    const frames = e.frontend.computePool(&e.pool, pcm[0..n], e.work.mel);
    const t1 = now();
    const T = parakeet.encode(&e.model, &e.work, &e.pool, frames);
    const t2 = now();
    const n_tok = parakeet.decode(&e.model, &e.work, &e.pool, T);
    const t3 = now();
    e.timing = .{ .mel_ns = t1 - t0, .encode_ns = t2 - t1, .decode_ns = t3 - t2, .enc_frames = T, .ane = ane.active() };
    return parakeet.detokenize(&e.model, e.work.tokens[0..n_tok], &e.text);
}

/// Buffered sliding-window streaming session matching NeMo / Blood Hex
/// `chunked_limited_with_rc` (`left=1600ms, chunk=640ms, right=80ms` default).
pub const Stream = struct {
    left_frames: usize = 20, // 1600 ms
    chunk_frames: usize = 8, // 640 ms
    right_frames: usize = 1, // 80 ms
    ctx_left: usize = 0,
    ctx_chunk: usize = 0,
    ctx_right: usize = 0,
    next_audio_read: usize = 0,
    initialized: bool = false,
    n_tokens: usize = 0,
    chunks_run: usize = 0,
    dec: parakeet.DecodeState = .{},
    timing: Timing = .{},
    last_chunk_ns: u64 = 0,

    pub fn init() Stream {
        var s: Stream = .{};
        if (std.c.getenv("EKO_STREAM_CHUNK_MS")) |v| {
            if (std.fmt.parseInt(usize, std.mem.span(v), 10) catch null) |ms| {
                if (ms >= 80 and ms <= 2560 and ms % 80 == 0) {
                    s.chunk_frames = ms / 80;
                }
            }
        }
        return s;
    }

    fn samplesLeft(s: *const Stream) usize {
        return s.left_frames * parakeet.samples_per_enc_frame;
    }
    fn samplesChunk(s: *const Stream) usize {
        return s.chunk_frames * parakeet.samples_per_enc_frame;
    }
    fn samplesRight(s: *const Stream) usize {
        return s.right_frames * parakeet.samples_per_enc_frame;
    }

    pub fn readyForChunk(s: *const Stream, available_samples: usize) bool {
        if (available_samples <= s.next_audio_read) return false;
        const avail = available_samples - s.next_audio_read;
        const need = if (!s.initialized) s.samplesChunk() + s.samplesRight() else s.samplesChunk();
        return avail >= need;
    }

    fn emitChunk(s: *Stream, e: *Engine, pcm: []const f32, num_new: usize, is_last: bool, eos_pad: usize) void {
        assert(e.loaded);
        const spf = parakeet.samples_per_enc_frame;
        s.ctx_left += s.ctx_chunk;
        s.ctx_chunk = 0;
        s.ctx_right += num_new;
        if (is_last) {
            s.ctx_chunk = s.ctx_right;
            s.ctx_right = 0;
        } else {
            s.ctx_chunk = s.samplesChunk();
            s.ctx_right -= s.samplesChunk();
        }
        const total_raw = s.ctx_left + s.ctx_chunk + s.ctx_right;
        const expected = s.samplesLeft() + s.samplesChunk() + s.samplesRight();
        if (total_raw > expected) s.ctx_left -= (total_raw - expected);
        s.ctx_chunk += eos_pad;

        const total_now = s.ctx_left + s.ctx_chunk + s.ctx_right;
        if (total_now < limits.n_fft or total_now > e.work.stream_pcm.len) {
            s.next_audio_read += num_new;
            s.initialized = true;
            return;
        }
        const end_abs: isize = @intCast(s.next_audio_read + num_new + eos_pad);
        const start_abs: isize = end_abs - @as(isize, @intCast(total_now));
        const win = e.work.stream_pcm[0..total_now];
        for (0..total_now) |i| {
            const src = start_abs + @as(isize, @intCast(i));
            win[i] = if (src >= 0 and @as(usize, @intCast(src)) < pcm.len) pcm[@intCast(src)] else 0;
        }

        const effective_T = total_now / spf;
        const t0 = now();
        const n_mel = e.frontend.computePool(&e.pool, win, e.work.mel);
        const t1 = now();
        const mask: parakeet.StreamMask = .{
            .left_frames = s.left_frames,
            .chunk_frames = s.chunk_frames,
            .right_frames = s.right_frames,
            .valid_frames = effective_T,
        };
        const T_full = parakeet.encodeMasked(&e.model, &e.work, &e.pool, n_mel, mask);
        const t2 = now();

        const ctx_left_frames = s.ctx_left / spf;
        const ctx_chunk_frames = s.ctx_chunk / spf;
        if (T_full > ctx_left_frames) {
            const avail_t = T_full - ctx_left_frames;
            const to_decode = if (is_last) avail_t else @min(ctx_chunk_frames, avail_t);
            if (to_decode > 0) {
                s.n_tokens = parakeet.decodeSlice(
                    &e.model,
                    &e.work,
                    &e.pool,
                    ctx_left_frames,
                    to_decode,
                    &s.dec,
                    !s.initialized,
                    s.n_tokens,
                );
            }
        }
        const t3 = now();
        s.timing.mel_ns += t1 - t0;
        s.timing.encode_ns += t2 - t1;
        s.timing.decode_ns += t3 - t2;
        s.timing.enc_frames += T_full;
        s.timing.ane = ane.active();
        s.last_chunk_ns = t3 - t0;
        s.next_audio_read += num_new;
        s.initialized = true;
        s.chunks_run += 1;
    }

    /// Processes as many complete chunks as available in `pcm`.
    pub fn feed(s: *Stream, e: *Engine, pcm: []const f32) usize {
        var ran: usize = 0;
        while (s.readyForChunk(pcm.len)) {
            const need = if (!s.initialized) s.samplesChunk() + s.samplesRight() else s.samplesChunk();
            s.emitChunk(e, pcm, need, false, 0);
            ran += 1;
        }
        return ran;
    }

    /// Detokenizes all tokens committed by completed `feed` chunks so far.
    pub fn committedText(s: *const Stream, e: *Engine) []const u8 {
        assert(e.loaded);
        if (s.n_tokens == 0) return "";
        return parakeet.detokenize(&e.model, e.work.tokens[0..s.n_tokens], &e.text);
    }

    /// Flushes remaining unconsumed audio + right-context lookahead and detokenizes.
    pub fn finish(s: *Stream, e: *Engine, pcm: []const f32) []const u8 {
        assert(e.loaded);
        if (pcm.len < limits.n_fft) {
            e.timing = s.timing;
            return "";
        }
        _ = s.feed(e, pcm);
        const rem = if (pcm.len > s.next_audio_read) pcm.len - s.next_audio_read else 0;
        if (rem > 0 or s.ctx_right > 0 or !s.initialized) {
            s.emitChunk(e, pcm, rem, true, s.samplesRight());
        }
        e.timing = s.timing;
        return parakeet.detokenize(&e.model, e.work.tokens[0..s.n_tokens], &e.text);
    }
};

pub fn transcribeStream(e: *Engine, pcm: []const f32) struct { text: []const u8, last_chunk_ns: u64, chunks: usize } {
    var s = Stream.init();
    const n = @min(pcm.len, limits.max_samples);
    const text = s.finish(e, pcm[0..n]);
    return .{ .text = text, .last_chunk_ns = s.last_chunk_ns, .chunks = s.chunks_run };
}
