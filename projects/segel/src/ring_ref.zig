const std = @import("std");

pub fn Ring(comptime T: type, comptime initial: usize, comptime max: usize) type {
    comptime std.debug.assert(initial > 0 and initial <= max);
    return struct {
        const Self = @This();

        items: []T = &.{},
        head: usize = 0,
        count: usize = 0,
        dropped: u64 = 0,

        pub fn push(self: *Self, item: T, alloc: std.mem.Allocator) bool {
            if (self.count == self.items.len) {
                self.grow(alloc) catch {
                    self.dropped += 1;
                    return false;
                };
            }
            self.items[(self.head + self.count) % self.items.len] = item;
            self.count += 1;
            return true;
        }

        pub fn pop(self: *Self) ?T {
            if (self.count == 0) return null;
            const item = self.items[self.head];
            self.head = (self.head + 1) % self.items.len;
            self.count -= 1;
            return item;
        }

        fn grow(self: *Self, alloc: std.mem.Allocator) !void {
            const old = self.items.len;
            if (old >= max) return error.Full;
            const items = try alloc.alloc(T, if (old == 0) initial else @min(old * 2, max));
            var i: usize = 0;
            while (i < self.count) : (i += 1) items[i] = self.items[(self.head + i) % old];
            if (old > 0) alloc.free(self.items);
            self.items = items;
            self.head = 0;
        }

        pub fn deinit(self: *Self, alloc: std.mem.Allocator) void {
            if (self.items.len > 0) alloc.free(self.items);
            self.* = .{};
        }
    };
}
