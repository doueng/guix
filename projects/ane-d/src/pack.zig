//! The H13 matmul reads W [N,K] as planes of `group` output columns, each
//! plane K rows of `group` fp16 lanes, ordered by a fixed permutation
//! (mil-hwx-compiler packMatvecInterleave, rows > 128 branch).
const std = @import("std");
const assert = std.debug.assert;
const template = @import("template.zig");
const neon_q8 = @import("malm_neon_q8");

pub const Kind = enum(u32) { f16 = 0, q8_0 = 1 };

pub const q8_block = 32;
const BlockQ8 = extern struct { d: f16 align(1), qs: [q8_block]i8 };
comptime {
    assert(@sizeOf(BlockQ8) == 34);
}

pub const Source = struct {
    kind: Kind,
    base: [*]const u8,
    row_bytes: u64,
    col0: u32,

    pub fn span(s: Source, n: u32, k: u32) u64 {
        const end_col = @as(u64, s.col0) + k;
        const row_used = switch (s.kind) {
            .f16 => end_col * 2,
            .q8_0 => end_col / q8_block * @sizeOf(BlockQ8),
        };
        return (@as(u64, n) - 1) * s.row_bytes + row_used;
    }

    fn row(s: Source, n: u32, k: u32, out: []f16) void {
        assert(out.len == k);
        const r = s.base + n * s.row_bytes;
        switch (s.kind) {
            .f16 => {
                const p: [*]align(1) const f16 = @ptrCast(r + @as(u64, s.col0) * 2);
                for (out, 0..) |*o, i| o.* = p[i];
            },
            .q8_0 => {
                assert(s.col0 % q8_block == 0 and k % q8_block == 0);
                const byte_off = s.col0 / q8_block * @sizeOf(BlockQ8);
                const byte_len = k / q8_block * @sizeOf(BlockQ8);
                neon_q8.dequantRowQ8ToF16((r + byte_off)[0..byte_len], k, out);
            },
        }
    }
};

pub const Geometry = struct {
    rows: u32,
    k: u32,
    n: u32,
    group: u32,
    groups: u32,
    sub_planes: u32,

    pub fn of(rows: u32, k: u32, n: u32) Geometry {
        var group: u32 = @min(16, n / 16);
        if (rows > 128) group = @min(group, 32768 / k);
        group = @max(1, group);
        const sub: u32 = if (rows > 128 and group == 16) 0x10000 / (k * group * 2) else 1;
        return .{ .rows = rows, .k = k, .n = n, .group = group, .groups = n / group, .sub_planes = sub };
    }

    pub fn slot(g: Geometry, plane: u32) u32 {
        if (g.rows <= 128) {
            return (plane % 16) * (g.groups / 16) + plane / 16;
        }
        const tile_planes = 16 * g.sub_planes;
        if (g.sub_planes > 1 and g.groups % tile_planes == 0) {
            const local = plane % tile_planes;
            return (plane / tile_planes) * tile_planes + (local % 16) * g.sub_planes + local / 16;
        }
        return plane;
    }
};

pub fn packPlanes(g: Geometry, src: Source, dst: []f16, p0: u32, p1: u32) void {
    assert(dst.len == @as(u64, g.k) * g.n);
    assert(p1 <= g.groups);
    if (g.group == 16 and (g.k % 8) == 0 and g.k <= 2048) {
        // Fast tiled SIMD transpose path: dequantize 16 rows into L1 scratch,
        // then transpose 8x8 f16 tiles in registers to emit contiguous 16-lane stores.
        var rows_buf: [16][2048]f16 = undefined;
        var plane = p0;
        while (plane < p1) : (plane += 1) {
            const base = @as(u64, g.slot(plane)) * g.k * 16;
            for (0..16) |c| {
                src.row(plane * 16 + @as(u32, @intCast(c)), g.k, rows_buf[c][0..g.k]);
            }
            var ki: usize = 0;
            while (ki < g.k) : (ki += 8) {
                var lo_tile: [8]@Vector(8, f16) = undefined;
                var hi_tile: [8]@Vector(8, f16) = undefined;
                inline for (0..8) |c| {
                    lo_tile[c] = rows_buf[c][ki..][0..8].*;
                    hi_tile[c] = rows_buf[c + 8][ki..][0..8].*;
                }
                const tr_lo = neon_q8.transpose8x8F16(lo_tile);
                const tr_hi = neon_q8.transpose8x8F16(hi_tile);
                inline for (0..8) |dk| {
                    const out_off = base + (ki + dk) * 16;
                    dst[out_off..][0..8].* = tr_lo[dk];
                    dst[out_off + 8 ..][0..8].* = tr_hi[dk];
                }
            }
        }
        return;
    }
    var buf: [2048]f16 = undefined;
    const w = buf[0..g.k];
    var plane = p0;
    while (plane < p1) : (plane += 1) {
        const base = @as(u64, g.slot(plane)) * g.k * g.group;
        for (0..g.group) |c| {
            src.row(plane * g.group + @as(u32, @intCast(c)), g.k, w);
            var at = base + c;
            for (w) |v| {
                dst[at] = v;
                at += g.group;
            }
        }
    }
}

fn testPattern(n: u32, k: u32, out: []u16) void {
    for (0..n) |r| for (0..k) |c| {
        out[r * k + c] = @intCast((r * 31 + c * 7) % 0x7800);
    };
}

test "packing matches the compiler's bytes for every template" {
    const want = [_][]const u8{
        "ecf140d5214ce6554c7afa2bf8876d7c51aa01872253c301ed50da84337ef3db",
        "7998d1d37b4a361a57ee614a65af4492b8d2763369b0ae79291416de7166fa4a",
        "b67a0b6bfe19021bc05aade1b94d05554ec0cc797ec0053ef056160df86374c1",
        "527c6edc4d88bd929c9598a2dc627e9e2992a5f9e35ccf1d8d2f55d2e3cb2232",
        "ae3e0f1f7d72ef349d8f9eba946ba5a6929b7bc120ad26ff2663a282ff132ae2",
        "70551ed100901038d7f163c357415be30424ac22972121a3a0e4f21b029c1b81",
        "e9a1ae3b6245b90dd006cc9c3047f08b6c800d48259bf817f102d19db47cc215",
        "4388d8b3707bb5e457ae0fe0c2630576459a8cd8e5e37f7d902a68095d96c2c8",
        "ae3e0f1f7d72ef349d8f9eba946ba5a6929b7bc120ad26ff2663a282ff132ae2",
        "70551ed100901038d7f163c357415be30424ac22972121a3a0e4f21b029c1b81",
        "e9a1ae3b6245b90dd006cc9c3047f08b6c800d48259bf817f102d19db47cc215",
        "4388d8b3707bb5e457ae0fe0c2630576459a8cd8e5e37f7d902a68095d96c2c8",
    };
    const gpa = std.testing.allocator;
    for (template.all, want) |t, hex| {
        const src = try gpa.alloc(u16, @as(usize, t.k) * t.n);
        defer gpa.free(src);
        testPattern(t.n, t.k, src);
        const dst = try gpa.alloc(f16, @as(usize, t.k) * t.n);
        defer gpa.free(dst);
        const g = Geometry.of(t.rows, t.k, t.n);
        const s: Source = .{ .kind = .f16, .base = @ptrCast(src.ptr), .row_bytes = @as(u64, t.k) * 2, .col0 = 0 };
        packPlanes(g, s, dst, 0, g.groups / 2);
        packPlanes(g, s, dst, g.groups / 2, g.groups);
        var digest: [32]u8 = undefined;
        std.crypto.hash.sha2.Sha256.hash(std.mem.sliceAsBytes(dst), &digest, .{});
        var expect: [32]u8 = undefined;
        _ = try std.fmt.hexToBytes(&expect, hex);
        try std.testing.expectEqualSlices(u8, &expect, &digest);
    }
}

test "Q8_0 rows dequantize from a column offset" {
    var blocks: [3]BlockQ8 = undefined;
    for (&blocks, 0..) |*b, i| {
        b.d = @floatFromInt(i + 1);
        for (&b.qs, 0..) |*q, j| q.* = @intCast(@as(i32, @intCast(j)) - 16);
    }
    const s: Source = .{ .kind = .q8_0, .base = @ptrCast(&blocks), .row_bytes = @sizeOf(@TypeOf(blocks)), .col0 = 32 };
    var out: [64]f16 = undefined;
    s.row(0, 64, &out);
    try std.testing.expectEqual(@as(f16, -32), out[0]);
    try std.testing.expectEqual(@as(f16, 45), out[63]);
    try std.testing.expectEqual(@as(u64, 3 * 34), s.span(1, 64));
}
