//! Zero-alloc steady-state circular byte arena with fixed slot ring.
//!
//! Stores up to `max_slots` variable-length byte slices inside a single circular
//! byte buffer. Pushing evicts the oldest slot(s) automatically in O(1) amortized
//! time with zero heap allocations after initialization. Ideal for terminal
//! scrollback rows (kaj) and bounded log/IPC rings.
const std = @import("std");

pub fn ByteRing(comptime Meta: type) type {
    return struct {
        const Self = @This();

        pub const Slot = struct {
            off: u32 = 0,
            len: u32 = 0,
            meta: Meta = undefined,
        };

        gpa: std.mem.Allocator,
        slots: []Slot,
        buf: []u8,
        max_bytes: usize,
        slot_head: usize = 0,
        slot_count: usize = 0,
        byte_head: usize = 0,
        byte_tail: usize = 0,
        byte_used: usize = 0,

        pub fn init(gpa: std.mem.Allocator, max_slots: usize, byte_cap: usize) !Self {
            return initGrowable(gpa, max_slots, byte_cap, byte_cap);
        }

        /// Starts with `initial_bytes` and doubles up to `max_bytes` while
        /// `slot_count < max_slots`, avoiding early eviction and keeping small
        /// rings compact; once at `max_slots`, steady-state pushes are zero-alloc.
        pub fn initGrowable(gpa: std.mem.Allocator, max_slots: usize, initial_bytes: usize, max_bytes: usize) !Self {
            std.debug.assert(max_slots > 0 and initial_bytes > 0 and initial_bytes <= max_bytes);
            const slots = try gpa.alloc(Slot, max_slots);
            errdefer gpa.free(slots);
            const buf = try gpa.alloc(u8, initial_bytes);
            return .{
                .gpa = gpa,
                .slots = slots,
                .buf = buf,
                .max_bytes = max_bytes,
            };
        }

        pub fn deinit(self: *Self) void {
            self.gpa.free(self.slots);
            self.gpa.free(self.buf);
            self.* = undefined;
        }

        pub fn clear(self: *Self) void {
            self.slot_head = 0;
            self.slot_count = 0;
            self.byte_head = 0;
            self.byte_tail = 0;
            self.byte_used = 0;
        }

        pub inline fn len(self: *const Self) usize {
            return self.slot_count;
        }

        fn evictOldest(self: *Self) void {
            std.debug.assert(self.slot_count > 0);
            const old = self.slots[self.slot_head];
            self.slot_head = (self.slot_head + 1) % self.slots.len;
            self.slot_count -= 1;
            if (self.slot_count == 0) {
                self.byte_head = 0;
                self.byte_tail = 0;
                self.byte_used = 0;
            } else {
                const next_off = self.slots[self.slot_head].off;
                // Advance byte_head to next slot's start, accounting for any wrap padding.
                const delta = if (next_off >= old.off)
                    next_off - old.off
                else
                    (self.buf.len - old.off) + next_off;
                self.byte_head = next_off;
                self.byte_used -|= delta;
            }
        }

        fn growBytes(self: *Self, need_extra: usize) bool {
            const min_cap = self.byte_used + need_extra;
            if (min_cap > self.max_bytes) return false;
            var new_cap = @max(self.buf.len * 2, min_cap);
            if (new_cap > self.max_bytes) new_cap = self.max_bytes;
            const fresh = self.gpa.alloc(u8, new_cap) catch return false;
            var cursor: usize = 0;
            for (0..self.slot_count) |i| {
                const sidx = (self.slot_head + i) % self.slots.len;
                const s = &self.slots[sidx];
                @memcpy(fresh[cursor .. cursor + s.len], self.buf[s.off .. s.off + s.len]);
                s.off = @intCast(cursor);
                cursor += s.len;
            }
            self.gpa.free(self.buf);
            self.buf = fresh;
            self.byte_head = 0;
            self.byte_tail = cursor;
            self.byte_used = cursor;
            return true;
        }

        /// Appends a contiguous slice `data` + `meta` to the ring. Grows up to
        /// `max_bytes` if needed while below `max_slots`; evicts oldest entries
        /// once full. Returns false only if `data.len > max_bytes`.
        pub fn push(self: *Self, data: []const u8, meta: Meta) bool {
            if (data.len > self.max_bytes) return false;
            if (data.len > self.buf.len and !self.growBytes(data.len)) return false;

            if (self.slot_count == self.slots.len) {
                self.evictOldest();
            }

            // Ensure contiguous space at byte_tail (grow if below max_bytes, else wrap/evict).
            while (true) {
                if (self.slot_count == 0) {
                    self.byte_head = 0;
                    self.byte_tail = 0;
                    self.byte_used = 0;
                    break;
                }
                const tail_space = self.buf.len - self.byte_tail;
                if (data.len <= tail_space) {
                    const free_contiguous = if (self.byte_tail >= self.byte_head)
                        tail_space
                    else
                        self.byte_head - self.byte_tail;
                    if (data.len <= free_contiguous and self.byte_used + data.len <= self.buf.len) {
                        break;
                    }
                    if (self.buf.len < self.max_bytes and self.growBytes(data.len)) continue;
                    self.evictOldest();
                } else {
                    if (self.byte_tail >= self.byte_head) {
                        if (self.byte_head >= data.len and self.byte_used + tail_space + data.len <= self.buf.len) {
                            self.byte_tail = 0;
                            self.byte_used += tail_space;
                            break;
                        }
                        if (self.buf.len < self.max_bytes and self.growBytes(data.len)) continue;
                        const pad = self.buf.len - self.byte_tail;
                        while (self.slot_count > 0 and self.byte_head < data.len) {
                            self.evictOldest();
                        }
                        if (self.slot_count == 0) {
                            self.byte_head = 0;
                            self.byte_tail = 0;
                            self.byte_used = 0;
                            break;
                        }
                        self.byte_tail = 0;
                        self.byte_used += pad;
                        break;
                    } else {
                        if (self.buf.len < self.max_bytes and self.growBytes(data.len)) continue;
                        self.evictOldest();
                    }
                }
            }

            const off = self.byte_tail;
            @memcpy(self.buf[off .. off + data.len], data);
            self.byte_tail = off + data.len;
            if (self.byte_tail == self.buf.len) self.byte_tail = 0;
            self.byte_used += data.len;

            const sidx = (self.slot_head + self.slot_count) % self.slots.len;
            self.slots[sidx] = .{
                .off = @intCast(off),
                .len = @intCast(data.len),
                .meta = meta,
            };
            self.slot_count += 1;
            return true;
        }

        /// Returns slice & metadata for logical index `i` (0 = oldest, len-1 = newest).
        pub fn get(self: *const Self, i: usize) struct { data: []const u8, meta: Meta } {
            std.debug.assert(i < self.slot_count);
            const s = self.slots[(self.slot_head + i) % self.slots.len];
            return .{
                .data = self.buf[s.off .. s.off + s.len],
                .meta = s.meta,
            };
        }

        /// Removes and returns the newest entry (copies payload into `out_buf`
        /// or returns null if empty). Note: returned slice aliases internal
        /// buffer until the next `push`.
        pub fn popNewest(self: *Self) ?struct { data: []const u8, meta: Meta } {
            if (self.slot_count == 0) return null;
            const last_idx = (self.slot_head + self.slot_count - 1) % self.slots.len;
            const s = self.slots[last_idx];
            self.slot_count -= 1;
            if (self.slot_count == 0) {
                self.slot_head = 0;
                self.byte_head = 0;
                self.byte_tail = 0;
                self.byte_used = 0;
            } else {
                self.byte_tail = s.off;
                self.byte_used -|= s.len;
            }
            return .{
                .data = self.buf[s.off .. s.off + s.len],
                .meta = s.meta,
            };
        }
    };
}

test "ByteRing wraparound and eviction preserve exact payloads" {
    const alloc = std.testing.allocator;
    var ring = try ByteRing(u32).init(alloc, 16, 128);
    defer ring.deinit();

    var buf: [24]u8 = undefined;
    for (0..500) |step| {
        const l = 3 + (step % 19);
        for (0..l) |j| buf[j] = @truncate(step +% j);
        try std.testing.expect(ring.push(buf[0..l], @intCast(step)));

        // Every live item must decode to exact bytes for its meta step.
        for (0..ring.len()) |i| {
            const item = ring.get(i);
            const exp_l = 3 + (item.meta % 19);
            try std.testing.expectEqual(exp_l, item.data.len);
            for (0..exp_l) |j| {
                try std.testing.expectEqual(@as(u8, @truncate(item.meta +% j)), item.data[j]);
            }
        }
    }
}
