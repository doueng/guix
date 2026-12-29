//! Fixed-capacity O(1) integer map with optional low-ID direct-index fast path
//! and power-of-2 Fibonacci-hashed open addressing with backward-shift deletion
//! (zero tombstones, zero heap allocations).
//!
//! Designed for hot compositor/runtime tables like Segel's Wayland Client.objects
//! where client IDs are dense low integers (< direct_cap) and server IDs are high
//! integers (>= 0xff000000).
const std = @import("std");

pub fn StaticIntMap(
    comptime K: type,
    comptime V: type,
    comptime hash_cap: usize,
    comptime direct_cap: usize,
) type {
    comptime {
        if (hash_cap == 0 or (hash_cap & (hash_cap - 1)) != 0)
            @compileError("StaticIntMap: hash_cap must be a non-zero power of 2");
        if (@typeInfo(K) != .int or @typeInfo(K).int.signedness != .unsigned)
            @compileError("StaticIntMap: K must be an unsigned integer type");
    }

    const mask: usize = hash_cap - 1;

    return struct {
        const Self = @This();

        pub const Entry = struct {
            used: bool = false,
            key: K = 0,
            val: V = undefined,
        };

        direct: [direct_cap]Entry = @splat(.{}),
        table: [hash_cap]Entry = @splat(.{}),
        len: usize = 0,

        inline fn hashIdx(key: K) usize {
            const k64: u64 = @intCast(key);
            // Fibonacci hashing (64-bit golden ratio multiplier).
            const h: u64 = k64 *% 11400714819323198485;
            const shift: u6 = @intCast(64 - @ctz(@as(u64, hash_cap)));
            return @as(usize, @intCast(h >> shift)) & mask;
        }

        pub inline fn getPtr(self: *Self, key: K) ?*V {
            if (direct_cap > 0 and key < direct_cap) {
                const e = &self.direct[@intCast(key)];
                return if (e.used) &e.val else null;
            }
            var idx = hashIdx(key);
            var probes: usize = 0;
            while (probes < hash_cap) : (probes += 1) {
                const e = &self.table[idx];
                if (!e.used) return null;
                if (e.key == key) return &e.val;
                idx = (idx + 1) & mask;
            }
            return null;
        }

        pub inline fn getPtrConst(self: *const Self, key: K) ?*const V {
            if (direct_cap > 0 and key < direct_cap) {
                const e = &self.direct[@intCast(key)];
                return if (e.used) &e.val else null;
            }
            var idx = hashIdx(key);
            var probes: usize = 0;
            while (probes < hash_cap) : (probes += 1) {
                const e = &self.table[idx];
                if (!e.used) return null;
                if (e.key == key) return &e.val;
                idx = (idx + 1) & mask;
            }
            return null;
        }

        pub inline fn contains(self: *const Self, key: K) bool {
            return self.getPtrConst(key) != null;
        }

        /// Inserts (key, val) if key is not already present. Returns false if key
        /// already exists or the hash table is full.
        pub fn putNew(self: *Self, key: K, val: V) bool {
            if (direct_cap > 0 and key < direct_cap) {
                const e = &self.direct[@intCast(key)];
                if (e.used) return false;
                e.* = .{ .used = true, .key = key, .val = val };
                self.len += 1;
                return true;
            }
            var idx = hashIdx(key);
            var probes: usize = 0;
            while (probes < hash_cap) : (probes += 1) {
                const e = &self.table[idx];
                if (!e.used) {
                    e.* = .{ .used = true, .key = key, .val = val };
                    self.len += 1;
                    return true;
                }
                if (e.key == key) return false;
                idx = (idx + 1) & mask;
            }
            return false;
        }

        /// Removes key using backward-shift deletion so probe chains never
        /// accumulate tombstones. Returns true if the key was present.
        pub fn remove(self: *Self, key: K) bool {
            if (direct_cap > 0 and key < direct_cap) {
                const e = &self.direct[@intCast(key)];
                if (!e.used) return false;
                e.used = false;
                self.len -= 1;
                return true;
            }
            var idx = hashIdx(key);
            var probes: usize = 0;
            while (probes < hash_cap) : (probes += 1) {
                const e = &self.table[idx];
                if (!e.used) return false;
                if (e.key == key) {
                    self.len -= 1;
                    // Backward-shift subsequent entries belonging earlier in the cluster.
                    var hole = idx;
                    var cur = (idx + 1) & mask;
                    while (self.table[cur].used) {
                        const home = hashIdx(self.table[cur].key);
                        const dist_cur = (cur -% home) & mask;
                        const dist_hole = (hole -% home) & mask;
                        if (dist_hole < dist_cur) {
                            self.table[hole] = self.table[cur];
                            hole = cur;
                        }
                        cur = (cur + 1) & mask;
                        if (cur == idx) break;
                    }
                    self.table[hole].used = false;
                    return true;
                }
                idx = (idx + 1) & mask;
            }
            return false;
        }

        pub fn clear(self: *Self) void {
            if (direct_cap > 0) {
                for (&self.direct) |*e| e.used = false;
            }
            for (&self.table) |*e| e.used = false;
            self.len = 0;
        }

        /// Iterator over all live entries (direct then hash table).
        pub const Iterator = struct {
            map: *Self,
            phase: u8 = 0,
            idx: usize = 0,

            pub fn next(it: *Iterator) ?*Entry {
                if (it.phase == 0) {
                    while (it.idx < direct_cap) {
                        const i = it.idx;
                        it.idx += 1;
                        if (it.map.direct[i].used) return &it.map.direct[i];
                    }
                    it.phase = 1;
                    it.idx = 0;
                }
                while (it.idx < hash_cap) {
                    const i = it.idx;
                    it.idx += 1;
                    if (it.map.table[i].used) return &it.map.table[i];
                }
                return null;
            }
        };

        pub fn iterator(self: *Self) Iterator {
            return .{ .map = self };
        }
    };
}

test "StaticIntMap differential against AutoHashMap" {
    const alloc = std.testing.allocator;
    var map: StaticIntMap(u32, u64, 64, 32) = .{};
    var ref = std.AutoHashMap(u32, u64).init(alloc);
    defer ref.deinit();

    var rng = std.Random.DefaultPrng.init(0xdeadbeef);
    const rand = rng.random();

    for (0..4000) |_| {
        const key: u32 = switch (rand.intRangeAtMost(u8, 0, 2)) {
            0 => rand.intRangeLessThan(u32, 0, 32),
            1 => 0xff000000 + rand.intRangeLessThan(u32, 0, 48),
            else => rand.intRangeLessThan(u32, 100, 148),
        };
        const op = rand.intRangeAtMost(u8, 0, 3);
        switch (op) {
            0, 1 => {
                const v = rand.int(u64);
                const ok = map.putNew(key, v);
                const had = ref.contains(key);
                if (had) {
                    try std.testing.expect(!ok);
                } else if (ok) {
                    try ref.put(key, v);
                }
            },
            2 => {
                const removed = map.remove(key);
                const ref_removed = ref.remove(key);
                try std.testing.expectEqual(ref_removed, removed);
            },
            else => {
                const got = map.getPtr(key);
                const exp = ref.get(key);
                if (exp) |ev| {
                    try std.testing.expect(got != null);
                    try std.testing.expectEqual(ev, got.?.*);
                } else {
                    try std.testing.expect(got == null);
                }
            },
        }
        try std.testing.expectEqual(ref.count(), map.len);
    }
}
