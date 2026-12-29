//! Reusable front/back diffing helper for TUI cell grids.
//!
//! Tracks `prev` cell state and iterates only changed contiguous runs per row,
//! emitting minimal ANSI cursor positioning instead of redrawing the whole screen.
const std = @import("std");

pub fn DiffTracker(comptime Cell: type, comptime eqlFn: fn (Cell, Cell) bool) type {
    return struct {
        const Self = @This();

        prev: []Cell = &.{},
        prev_w: u16 = 0,
        prev_h: u16 = 0,
        force_full: bool = true,

        pub fn deinit(self: *Self, alloc: std.mem.Allocator) void {
            if (self.prev.len > 0) alloc.free(self.prev);
            self.prev = &.{};
            self.prev_w = 0;
            self.prev_h = 0;
            self.force_full = true;
        }

        pub fn invalidate(self: *Self) void {
            self.force_full = true;
        }

        pub fn ensureSize(self: *Self, alloc: std.mem.Allocator, w: u16, h: u16) !void {
            const total: usize = @as(usize, w) * @as(usize, h);
            if (self.prev_w == w and self.prev_h == h and self.prev.len == total) return;
            if (self.prev.len > 0) alloc.free(self.prev);
            self.prev = try alloc.alloc(Cell, total);
            self.prev_w = w;
            self.prev_h = h;
            self.force_full = true;
        }

        /// Calls `emitRun(ctx, y, x0, x1)` for every maximal contiguous changed
        /// run `[x0, x1)` on row `y`, then copies changed cells into `prev`.
        pub fn diffAndCommit(
            self: *Self,
            cells: []const Cell,
            w: u16,
            h: u16,
            ctx: anytype,
            comptime emitRun: fn (@TypeOf(ctx), u16, u16, u16) void,
        ) void {
            const wu: usize = w;
            const hu: usize = h;
            const full = self.force_full or self.prev.len != wu * hu;

            for (0..hu) |y| {
                const row_off = y * wu;
                if (full) {
                    emitRun(ctx, @intCast(y), 0, w);
                    if (self.prev.len == wu * hu) {
                        @memcpy(self.prev[row_off .. row_off + wu], cells[row_off .. row_off + wu]);
                    }
                } else {
                    var x: usize = 0;
                    while (x < wu) {
                        while (x < wu and eqlFn(cells[row_off + x], self.prev[row_off + x])) : (x += 1) {}
                        if (x >= wu) break;
                        const x0 = x;
                        while (x < wu and !eqlFn(cells[row_off + x], self.prev[row_off + x])) : (x += 1) {}
                        emitRun(ctx, @intCast(y), @intCast(x0), @intCast(x));
                        @memcpy(self.prev[row_off + x0 .. row_off + x], cells[row_off + x0 .. row_off + x]);
                    }
                }
            }
            if (self.prev.len == wu * hu) {
                self.force_full = false;
            }
        }
    };
}

test "DiffTracker emits full on first frame then only changed runs" {
    const Cell = struct { ch: u21, attr: u8 };
    const eq = struct {
        fn f(a: Cell, b: Cell) bool {
            return a.ch == b.ch and a.attr == b.attr;
        }
    }.f;

    var dt: DiffTracker(Cell, eq) = .{};
    defer dt.deinit(std.testing.allocator);
    try dt.ensureSize(std.testing.allocator, 10, 4);

    var cells: [40]Cell = @splat(.{ .ch = ' ', .attr = 0 });
    const Counter = struct {
        runs: usize = 0,
        cells: usize = 0,
        fn cb(c: *@This(), _: u16, x0: u16, x1: u16) void {
            c.runs += 1;
            c.cells += (x1 - x0);
        }
    };

    var c1: Counter = .{};
    dt.diffAndCommit(&cells, 10, 4, &c1, Counter.cb);
    try std.testing.expectEqual(@as(usize, 4), c1.runs);
    try std.testing.expectEqual(@as(usize, 40), c1.cells);

    // Unchanged frame -> 0 runs!
    var c2: Counter = .{};
    dt.diffAndCommit(&cells, 10, 4, &c2, Counter.cb);
    try std.testing.expectEqual(@as(usize, 0), c2.runs);

    // Change 2 cells on row 2 -> 1 run of length 2!
    cells[2 * 10 + 3].ch = 'X';
    cells[2 * 10 + 4].ch = 'Y';
    var c3: Counter = .{};
    dt.diffAndCommit(&cells, 10, 4, &c3, Counter.cb);
    try std.testing.expectEqual(@as(usize, 1), c3.runs);
    try std.testing.expectEqual(@as(usize, 2), c3.cells);
}
