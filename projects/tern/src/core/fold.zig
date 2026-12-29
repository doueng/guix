const std = @import("std");
const test_seed = @import("test_seed.zig");
const core = @import("fold_core_malm");

pub const Range = core.Range;

pub const at = core.at;

pub const next = core.next;

pub const prev = core.prev;

pub const back = core.back;

pub const forward = core.forward;

pub const count = core.count;

pub fn normalize(rs: *std.ArrayList(Range)) void {
    std.mem.sort(Range, rs.items, {}, struct {
        fn lt(_: void, x: Range, y: Range) bool {
            return x.a < y.a;
        }
    }.lt);
    var w: usize = 0;
    for (rs.items) |r| {
        if (r.a > r.z) continue;
        if (w > 0 and r.a <= rs.items[w - 1].z +| 1) {
            rs.items[w - 1].z = @max(rs.items[w - 1].z, r.z);
        } else {
            rs.items[w] = r;
            w += 1;
        }
    }
    rs.shrinkRetainingCapacity(w);
    // Populate hidden_before prefix sums so count/back/forward run in O(log F).
    var acc: u64 = 0;
    for (rs.items) |*r| {
        r.hidden_before = acc;
        acc +|= (r.z - r.a) +| 1;
    }
}

test "fold walks visible lines" {
    const h = [_]Range{ .{ .a = 2, .z = 4, .hidden_before = 0 }, .{ .a = 8, .z = 8, .hidden_before = 3 } };
    try std.testing.expectEqual(@as(u64, 5), next(&h, 1));
    try std.testing.expectEqual(@as(u64, 1), prev(&h, 5));
    try std.testing.expectEqual(@as(u64, 9), next(&h, 7));
    try std.testing.expectEqual(@as(u64, 0), back(&h, 5, 3));
    try std.testing.expectEqual(@as(u64, 9), forward(&h, 1, 4, 20));
    try std.testing.expectEqual(@as(u64, 6), count(&h, 0, 10));
    try std.testing.expect(at(&h, 3) != null);
    try std.testing.expect(at(&h, 5) == null);
    var rs: std.ArrayList(Range) = .empty;
    defer rs.deinit(std.testing.allocator);
    try rs.appendSlice(std.testing.allocator, &.{ .{ .a = 5, .z = 9 }, .{ .a = 1, .z = 2 }, .{ .a = 6, .z = 7 }, .{ .a = 3, .z = 3 } });
    normalize(&rs);
    try std.testing.expectEqualSlices(Range, &.{ .{ .a = 1, .z = 3, .hidden_before = 0 }, .{ .a = 5, .z = 9, .hidden_before = 3 } }, rs.items);
}

test "fold helpers agree with a walk over a bitmap" {
    const seed = test_seed.get(7);
    errdefer test_seed.report(seed);
    var prng = std.Random.DefaultPrng.init(seed);
    const r = prng.random();
    const a = std.testing.allocator;
    const trials = test_seed.scale(500);
    var t: usize = 0;
    while (t < trials) : (t += 1) {
        const len = 1 + r.uintLessThan(usize, 64);
        const density = 1 + r.uintLessThan(u8, 6);
        const bits = try a.alloc(bool, len);
        defer a.free(bits);
        for (bits) |*b| b.* = r.uintLessThan(u8, density) == 0;
        if (t % 2 == 0) bits[0] = true;
        var rs: std.ArrayList(Range) = .empty;
        defer rs.deinit(a);
        var i: u64 = 0;
        while (i < bits.len) : (i += 1) if (bits[i]) {
            var j = i;
            while (j + 1 < bits.len and bits[j + 1]) j += 1;
            try rs.append(a, .{ .a = i, .z = j });
            i = j;
        };
        normalize(&rs);
        const last: u64 = bits.len - 1;
        for (0..bits.len) |l| {
            try std.testing.expectEqual(bits[l], at(rs.items, l) != null);
            var want_next: u64 = l + 1;
            while (want_next < bits.len and bits[want_next]) want_next += 1;
            try std.testing.expectEqual(want_next, next(rs.items, l));
            var want_prev: u64 = l;
            var p: usize = l;
            while (p > 0) {
                p -= 1;
                if (!bits[p]) {
                    want_prev = p;
                    break;
                }
            }
            try std.testing.expectEqual(want_prev, prev(rs.items, l));
            const steps = r.uintLessThan(u64, bits.len + 2);
            var want_back: u64 = l;
            var kb: u64 = 0;
            while (kb < steps) : (kb += 1) {
                var q: usize = @intCast(want_back);
                var found = false;
                while (q > 0) {
                    q -= 1;
                    if (!bits[q]) {
                        want_back = q;
                        found = true;
                        break;
                    }
                }
                if (!found) break;
            }
            try std.testing.expectEqual(want_back, back(rs.items, l, steps));

            var want_fwd: u64 = l;
            var kf: u64 = 0;
            while (kf < steps) : (kf += 1) {
                var q: u64 = want_fwd + 1;
                while (q < bits.len and bits[q]) q += 1;
                if (q > last) break;
                want_fwd = q;
            }
            try std.testing.expectEqual(want_fwd, forward(rs.items, l, steps, last));
        }
        for (0..12) |_| {
            const lo = r.uintAtMost(u64, bits.len);
            const hi = r.uintAtMost(u64, bits.len);
            var want_c: u64 = 0;
            if (hi > lo) {
                for (bits[lo..hi]) |b| {
                    if (!b) want_c += 1;
                }
            }
            try std.testing.expectEqual(want_c, count(rs.items, lo, hi));
        }
    }
}

test "fold normalize handles unsorted, overlapping, adjacent, inverted, and u64 max" {
    const seed = test_seed.get(707);
    errdefer test_seed.report(seed);
    var prng = std.Random.DefaultPrng.init(seed);
    const r = prng.random();
    const a = std.testing.allocator;
    const trials = test_seed.scale(300);
    for (0..trials) |_| {
        var bits: [48]bool = @splat(false);
        var rs: std.ArrayList(Range) = .empty;
        defer rs.deinit(a);
        const n = r.uintLessThan(usize, 16);
        for (0..n) |_| {
            const x = r.uintLessThan(u64, bits.len);
            const y = r.uintLessThan(u64, bits.len);
            try rs.append(a, .{ .a = x, .z = y });
            if (x <= y) {
                for (x..y + 1) |k| bits[k] = true;
            }
        }
        normalize(&rs);
        for (rs.items, 0..) |rng, idx| {
            try std.testing.expect(rng.a <= rng.z);
            if (idx > 0) try std.testing.expect(rs.items[idx - 1].z + 1 < rng.a);
        }
        for (0..bits.len) |l| try std.testing.expectEqual(bits[l], at(rs.items, l) != null);
    }
    const max_u64 = std.math.maxInt(u64);
    var edge: std.ArrayList(Range) = .empty;
    defer edge.deinit(a);
    try edge.appendSlice(a, &.{ .{ .a = max_u64 - 2, .z = max_u64 }, .{ .a = max_u64 - 5, .z = max_u64 - 3 }, .{ .a = 10, .z = 3 } });
    normalize(&edge);
    try std.testing.expectEqual(@as(usize, 1), edge.items.len);
    try std.testing.expectEqual(Range{ .a = max_u64 - 5, .z = max_u64 }, edge.items[0]);
    try std.testing.expectEqual(max_u64, next(edge.items, max_u64 - 6));
    try std.testing.expectEqual(max_u64, forward(edge.items, max_u64 - 6, 5, max_u64));
    try std.testing.expectEqual(@as(u64, 0), count(edge.items, max_u64 - 5, max_u64));
}
