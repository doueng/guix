//! Generic 8-bit LSB radix sort for fixed-width integer and multi-field tuple keys.
//! O(N) time with automatic skip of all-constant byte passes.

const std = @import("std");

/// Convert signed i64 to order-preserving unsigned u64 by flipping the sign bit.
pub inline fn i64ToSortable(x: i64) u64 {
    return @as(u64, @bitCast(x)) ^ (@as(u64, 1) << 63);
}

/// Convert signed i32 to order-preserving unsigned u32 by flipping the sign bit.
pub inline fn i32ToSortable(x: i32) u32 {
    return @as(u32, @bitCast(x)) ^ (@as(u32, 1) << 31);
}

/// Stable 8-bit LSB radix sort over a caller-supplied fixed-width unsigned key
/// (`u8`, `u16`, `u32`, `u64`, `u128`, or arbitrary `uN` where `N % 8 == 0`).
/// `KeyFn` must expose `pub fn key(item: T) KeyInt`.
/// Uses `scratch` (length >= `items.len`) to avoid internal allocations.
/// Falls back to insertion sort for small slices (`n <= 32`).
pub fn sortByKeyScratch(
    comptime T: type,
    comptime KeyInt: type,
    comptime keyFn: fn (T) KeyInt,
    items: []T,
    scratch: []T,
) void {
    const n = items.len;
    if (n <= 1) return;
    if (n <= 32) {
        insertionSort(T, KeyInt, keyFn, items);
        return;
    }
    std.debug.assert(scratch.len >= n);

    const bits = @bitSizeOf(KeyInt);
    comptime {
        if (bits == 0 or (bits % 8) != 0) @compileError("KeyInt bit-width must be a non-zero multiple of 8");
    }
    const n_passes = bits / 8;

    // Single pass builds histograms for ALL byte lanes up front so constant
    // lanes are skipped in O(1) without touching `items` again.
    var hists: [n_passes][256]usize = @splat(@splat(0));
    for (items) |it| {
        const k = keyFn(it);
        inline for (0..n_passes) |p| {
            const byte: u8 = @truncate(k >> @intCast(p * 8));
            hists[p][byte] += 1;
        }
    }

    var src = items;
    var dst = scratch[0..n];
    var in_scratch = false;

    inline for (0..n_passes) |p| {
        // Skip byte pass if all items share the same byte value in this lane.
        var trivial = false;
        for (hists[p]) |c| {
            if (c == n) {
                trivial = true;
                break;
            }
            if (c != 0) break;
        }
        if (!trivial) {
            var sum: usize = 0;
            for (&hists[p]) |*c| {
                const cnt = c.*;
                c.* = sum;
                sum += cnt;
            }
            for (src) |it| {
                const k = keyFn(it);
                const byte: u8 = @truncate(k >> @intCast(p * 8));
                const pos = hists[p][byte];
                dst[pos] = it;
                hists[p][byte] = pos + 1;
            }
            const tmp = src;
            src = dst;
            dst = tmp;
            in_scratch = !in_scratch;
        }
    }

    if (in_scratch) {
        @memcpy(items, scratch[0..n]);
    }
}

/// Allocating convenience wrapper around `sortByKeyScratch`.
pub fn sortByKeyAlloc(
    comptime T: type,
    comptime KeyInt: type,
    comptime keyFn: fn (T) KeyInt,
    gpa: std.mem.Allocator,
    items: []T,
) error{OutOfMemory}!void {
    if (items.len <= 32) {
        insertionSort(T, KeyInt, keyFn, items);
        return;
    }
    const scratch = try gpa.alloc(T, items.len);
    defer gpa.free(scratch);
    sortByKeyScratch(T, KeyInt, keyFn, items, scratch);
}

fn insertionSort(
    comptime T: type,
    comptime KeyInt: type,
    comptime keyFn: fn (T) KeyInt,
    items: []T,
) void {
    if (items.len <= 1) return;
    for (1..items.len) |i| {
        const cur = items[i];
        const cur_k = keyFn(cur);
        var j = i;
        while (j > 0 and keyFn(items[j - 1]) > cur_k) : (j -= 1) {
            items[j] = items[j - 1];
        }
        items[j] = cur;
    }
}

test "radix_sort differential vs std.mem.sort on u64 and composite u128 signed keys" {
    const gpa = std.testing.allocator;
    const Entry = struct {
        entity: u64,
        attr_id: u32,
        tx_ns: i64,
        idx: u32,

        fn sortKey(e: @This()) u192 {
            // Pack (entity: u64, attr_id: u32, sortable(tx_ns): u64, idx: u32) -> u192
            // Wait: 64 + 32 + 64 + 32 = 192 bits.
            const tx_u: u64 = i64ToSortable(e.tx_ns);
            return (@as(u192, e.entity) << 128) |
                (@as(u192, e.attr_id) << 96) |
                (@as(u192, tx_u) << 32) |
                @as(u192, e.idx);
        }

        fn less(_: void, a: @This(), b: @This()) bool {
            if (a.entity != b.entity) return a.entity < b.entity;
            if (a.attr_id != b.attr_id) return a.attr_id < b.attr_id;
            if (a.tx_ns != b.tx_ns) return a.tx_ns < b.tx_ns;
            return a.idx < b.idx;
        }
    };

    var prng = std.Random.DefaultPrng.init(0x5eed_cafe);
    const rand = prng.random();

    for ([_]usize{ 0, 1, 2, 15, 32, 33, 257, 4096 }) |n| {
        const a = try gpa.alloc(Entry, n);
        defer gpa.free(a);
        const b = try gpa.alloc(Entry, n);
        defer gpa.free(b);

        for (0..n) |i| {
            const e: Entry = .{
                .entity = if (i % 5 == 0) rand.int(u64) else rand.uintLessThan(u64, 16),
                .attr_id = rand.uintLessThan(u32, 64),
                .tx_ns = if (i % 7 == 0) rand.int(i64) else @as(i64, @intCast(i)) - 1000,
                .idx = @intCast(i),
            };
            a[i] = e;
            b[i] = e;
        }

        try sortByKeyAlloc(Entry, u192, Entry.sortKey, gpa, a);
        std.mem.sort(Entry, b, {}, Entry.less);
        try std.testing.expectEqualSlices(Entry, b, a);
    }
}
