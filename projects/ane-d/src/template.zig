//! The programs ane-d runs: constant-weight matmuls y[256,N] = x[256,K] W^T
//! for K, N in {1024, 2048}, the four shapes Parakeet-class encoders need.
//! Each template is an H13 ANEC container minted once by mil-hwx-compiler
//! (templates/README.md) with zero weights, cut where the weights begin:
//! the 4 KiB header and the task stream. ane-d appends packed weights at
//! load, so any weight matrix of a template's shape becomes a program
//! without a compiler on the machine.
const std = @import("std");
const assert = std.debug.assert;
const drm = @import("drm.zig");

pub const rows = 256;
/// Tile channels of the templates' task streams (checked at comptime).
pub const ch_code = 0;
pub const ch_scratch = 3;
pub const ch_out = 4;
pub const ch_in = 5;

const header_bytes = 0x1000;
const tile_unit = 0x4000; // H13 island containers count tiles in 16 KiB

pub const Shape = enum(u32) {
    k1024_n1024 = 0,
    k1024_n2048 = 1,
    k2048_n1024 = 2,
    k2048_n2048 = 3,
};

pub const Template = struct {
    k: u32,
    n: u32,
    /// The ANEC payload before the weights: the task stream, padded to 16.
    stream: []const u8,
    tsk_size: u64,
    td_count: u32,
    td_size: u32,
    /// Bytes each tile channel needs (0 when the program does not use it).
    tiles: [drm.tile_count]u64,

    pub fn weightBytes(t: *const Template) u64 {
        return @as(u64, t.k) * t.n * 2;
    }
    pub fn inBytes(t: *const Template) u64 {
        return @as(u64, rows) * t.k * 2;
    }
    pub fn outBytes(t: *const Template) u64 {
        return @as(u64, rows) * t.n * 2;
    }
    /// The program BO: stream then weights, at least the code tile.
    pub fn codeBytes(t: *const Template) u64 {
        return @max(t.tiles[ch_code], t.stream.len + t.weightBytes());
    }
};

fn parse(comptime file: []const u8, comptime k: u32, comptime n: u32) Template {
    @setEvalBranchQuota(100_000);
    const le = std.mem.readInt;
    const size = le(u64, file[0..8], .little);
    const td_size = le(u32, file[8..12], .little);
    const td_count = le(u32, file[12..16], .little);
    const tsk_size = le(u64, file[16..24], .little);
    const krn_size = le(u64, file[24..32], .little);
    var tiles: [drm.tile_count]u64 = undefined;
    for (&tiles, 0..) |*t, i| t.* = @as(u64, le(u32, file[40 + 4 * i ..][0..4], .little)) * tile_unit;
    const stream = file[header_bytes..];
    // The weights start where the stream ends, 16-aligned (ane_bind_kernel).
    assert(stream.len == std.mem.alignForward(u64, tsk_size, 16));
    assert(krn_size == @as(u64, k) * n * 2);
    assert(size == stream.len + krn_size);
    for (tiles, 0..) |t, i| assert((t != 0) == (i == ch_code or i == ch_scratch or i == ch_in or i == ch_out));
    assert(tiles[ch_in] == @as(u64, rows) * k * 2);
    assert(tiles[ch_out] == @as(u64, rows) * n * 2);
    return .{ .k = k, .n = n, .stream = stream, .tsk_size = tsk_size, .td_count = td_count, .td_size = td_size, .tiles = tiles };
}

pub const all = [_]Template{
    parse(@embedFile("templates/m256-k1024-n1024.anec"), 1024, 1024),
    parse(@embedFile("templates/m256-k1024-n2048.anec"), 1024, 2048),
    parse(@embedFile("templates/m256-k2048-n1024.anec"), 2048, 1024),
    parse(@embedFile("templates/m256-k2048-n2048.anec"), 2048, 2048),
};

pub fn get(s: Shape) *const Template {
    return &all[@intFromEnum(s)];
}

pub const max_scratch: u64 = blk: {
    var m: u64 = 0;
    for (all) |t| m = @max(m, t.tiles[ch_scratch]);
    break :blk m;
};

/// The bootstrap descriptor: the stream's first td_size bytes with the
/// queue id the driver submits on (libane set_nid).
pub fn writeBootstrap(t: *const Template, out: []u8) void {
    assert(out.len >= t.td_size);
    @memcpy(out[0..t.td_size], t.stream[0..t.td_size]);
    var hdr0 = std.mem.readInt(u32, out[0..4], .little);
    hdr0 = (hdr0 & 0xf00ffff) | (@as(u32, drm.fifo_nid) << 16);
    std.mem.writeInt(u32, out[0..4], hdr0, .little);
}

test "templates parse and agree with their shapes" {
    for (all, 0..) |t, i| {
        try std.testing.expectEqual(@as(u32, @intCast(i)), @intFromEnum(@as(Shape, @enumFromInt(i))));
        try std.testing.expect(t.codeBytes() >= t.stream.len + t.weightBytes());
        try std.testing.expect(t.td_size <= t.stream.len);
    }
    try std.testing.expectEqual(@as(u64, 1 << 20), max_scratch);
}
