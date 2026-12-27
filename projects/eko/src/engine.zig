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
