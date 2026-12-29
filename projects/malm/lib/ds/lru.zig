//! Bounded O(1) intrusive doubly-linked LRU cache backed by a fixed slot pool
//! and HashMapUnmanaged. Zero per-hit allocations; supports custom value cleanup.

const std = @import("std");

pub const NONE: u32 = std.math.maxInt(u32);

pub fn LruCache(comptime K: type, comptime V: type, comptime Context: type) type {
    return struct {
        const Self = @This();

        const Slot = struct {
            key: K,
            val: V,
            prev: u32 = NONE,
            next: u32 = NONE,
            used: bool = false,
        };

        gpa: std.mem.Allocator,
        slots: []Slot,
        index: std.HashMapUnmanaged(K, u32, Context, 80) = .{},
        head: u32 = NONE,
        tail: u32 = NONE,
        len: u32 = 0,
        cap: u32 = 0,
        free_head: u32 = NONE,

        pub fn init(gpa: std.mem.Allocator, cap: u32) !Self {
            std.debug.assert(cap < NONE);
            const slots = try gpa.alloc(Slot, cap);
            for (slots, 0..) |*s, i| {
                s.* = .{
                    .key = undefined,
                    .val = undefined,
                    .prev = NONE,
                    .next = if (i + 1 < cap) @intCast(i + 1) else NONE,
                    .used = false,
                };
            }
            return .{
                .gpa = gpa,
                .slots = slots,
                .cap = cap,
                .free_head = if (cap > 0) 0 else NONE,
            };
        }

        pub fn deinit(self: *Self, comptime destroyFn: fn (std.mem.Allocator, *K, *V) void) void {
            self.clear(destroyFn);
            self.index.deinit(self.gpa);
            self.gpa.free(self.slots);
            self.* = undefined;
        }

        pub fn clear(self: *Self, comptime destroyFn: fn (std.mem.Allocator, *K, *V) void) void {
            var cur = self.head;
            while (cur != NONE) {
                const nxt = self.slots[cur].next;
                destroyFn(self.gpa, &self.slots[cur].key, &self.slots[cur].val);
                self.slots[cur].used = false;
                cur = nxt;
            }
            self.index.clearRetainingCapacity();
            self.head = NONE;
            self.tail = NONE;
            self.len = 0;
            for (self.slots, 0..) |*s, i| {
                s.prev = NONE;
                s.next = if (i + 1 < self.cap) @intCast(i + 1) else NONE;
                s.used = false;
            }
            self.free_head = if (self.cap > 0) 0 else NONE;
        }

        pub fn count(self: *const Self) u32 {
            return self.len;
        }

        /// O(1) lookup that promotes the hit slot to MRU head.
        pub fn getPtr(self: *Self, key: K) ?*V {
            const slot_idx = self.index.get(key) orelse return null;
            self.moveToFront(slot_idx);
            return &self.slots[slot_idx].val;
        }

        /// O(1) insert or replace; evicts LRU tail if full, invoking `destroyFn`
        /// on any evicted or replaced `(K, V)`.
        pub fn put(
            self: *Self,
            key: K,
            val: V,
            comptime destroyFn: fn (std.mem.Allocator, *K, *V) void,
        ) !void {
            if (self.cap == 0) {
                var k = key;
                var v = val;
                destroyFn(self.gpa, &k, &v);
                return;
            }

            if (self.index.get(key)) |slot_idx| {
                var old_k = self.slots[slot_idx].key;
                var old_v = self.slots[slot_idx].val;
                // Update index key pointer if needed by removing & re-inserting key.
                _ = self.index.remove(old_k);
                self.slots[slot_idx].key = key;
                self.slots[slot_idx].val = val;
                self.index.put(self.gpa, key, slot_idx) catch |err| {
                    // Restore on OOM
                    self.slots[slot_idx].key = old_k;
                    self.slots[slot_idx].val = old_v;
                    self.index.putAssumeCapacity(old_k, slot_idx);
                    return err;
                };
                destroyFn(self.gpa, &old_k, &old_v);
                self.moveToFront(slot_idx);
                return;
            }

            const slot_idx: u32 = if (self.len < self.cap) blk: {
                try self.index.ensureUnusedCapacity(self.gpa, 1);
                const s = self.free_head;
                std.debug.assert(s != NONE);
                self.free_head = self.slots[s].next;
                break :blk s;
            } else blk: {
                // Evict tail and reuse its slot (no extra HashMap capacity needed).
                const ev = self.tail;
                std.debug.assert(ev != NONE);
                self.unlink(ev);
                _ = self.index.remove(self.slots[ev].key);
                destroyFn(self.gpa, &self.slots[ev].key, &self.slots[ev].val);
                self.slots[ev].used = false;
                break :blk ev;
            };

            self.slots[slot_idx] = .{
                .key = key,
                .val = val,
                .prev = NONE,
                .next = NONE,
                .used = true,
            };
            self.pushFront(slot_idx);
            self.index.putAssumeCapacity(key, slot_idx);
        }

        fn pushFront(self: *Self, slot: u32) void {
            self.slots[slot].prev = NONE;
            self.slots[slot].next = self.head;
            if (self.head != NONE) {
                self.slots[self.head].prev = slot;
            } else {
                self.tail = slot;
            }
            self.head = slot;
            self.len += 1;
        }

        fn unlink(self: *Self, slot: u32) void {
            const p = self.slots[slot].prev;
            const n = self.slots[slot].next;
            if (p != NONE) {
                self.slots[p].next = n;
            } else {
                self.head = n;
            }
            if (n != NONE) {
                self.slots[n].prev = p;
            } else {
                self.tail = p;
            }
            self.slots[slot].prev = NONE;
            self.slots[slot].next = NONE;
            self.len -= 1;
        }

        fn moveToFront(self: *Self, slot: u32) void {
            if (self.head == slot) return;
            self.unlink(slot);
            self.pushFront(slot);
        }
    };
}

fn noopDestroy(_: std.mem.Allocator, _: *u32, _: *u64) void {}

test "lru differential against reference array model" {
    const gpa = std.testing.allocator;
    const Ctx = std.hash_map.AutoContext(u32);
    const cap: u32 = 8;

    var cache = try LruCache(u32, u64, Ctx).init(gpa, cap);
    defer cache.deinit(noopDestroy);

    // Simple O(N) reference LRU: MRU at end of list.
    const Pair = struct { k: u32, v: u64 };
    var ref: std.ArrayList(Pair) = .empty;
    defer ref.deinit(gpa);

    var prng = std.Random.DefaultPrng.init(0x1234_5678);
    const rand = prng.random();

    for (0..500) |step| {
        const k = rand.uintLessThan(u32, 14);
        if (rand.boolean()) {
            const v: u64 = @as(u64, step) * 17 + k;
            try cache.put(k, v, noopDestroy);

            var found: ?usize = null;
            for (ref.items, 0..) |p, idx| {
                if (p.k == k) {
                    found = idx;
                    break;
                }
            }
            if (found) |idx| {
                _ = ref.orderedRemove(idx);
            } else if (ref.items.len == cap) {
                _ = ref.orderedRemove(0);
            }
            try ref.append(gpa, .{ .k = k, .v = v });
        } else {
            const got = cache.getPtr(k);
            var ref_got: ?u64 = null;
            for (ref.items, 0..) |p, idx| {
                if (p.k == k) {
                    ref_got = p.v;
                    const item = ref.orderedRemove(idx);
                    try ref.append(gpa, item);
                    break;
                }
            }
            if (ref_got) |rv| {
                try std.testing.expect(got != null);
                try std.testing.expectEqual(rv, got.?.*);
            } else {
                try std.testing.expect(got == null);
            }
        }
        try std.testing.expectEqual(@as(u32, @intCast(ref.items.len)), cache.count());
    }
}
