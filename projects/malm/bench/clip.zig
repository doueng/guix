// Hand-written Zig benchmark using segel/src/render/clip.zig's exact Box & Boxes.
const std = @import("std");
pub const panic = std.debug.FullPanic(trap);
pub const std_options: std.Options = .{ .enable_segfault_handler = false, .allow_stack_tracing = false };
fn trap(msg: []const u8, _: ?usize) noreturn {
    _ = std.os.linux.write(2, msg.ptr, msg.len);
    std.os.linux.exit_group(70);
}

const Box = struct {
    x: i32 = 0,
    y: i32 = 0,
    w: i32 = 0,
    h: i32 = 0,
    fn empty(self: Box) bool { return self.w <= 0 or self.h <= 0; }
    fn intersect(a: Box, b: Box) Box {
        const x0 = @max(a.x, b.x);
        const y0 = @max(a.y, b.y);
        const x1 = @min(a.x + a.w, b.x + b.w);
        const y1 = @min(a.y + a.h, b.y + b.h);
        return .{ .x = x0, .y = y0, .w = @max(0, x1 - x0), .h = @max(0, y1 - y0) };
    }
};

const Boxes = struct {
    items: [32]Box = undefined,
    len: usize = 0,
    fn of(b: Box) Boxes {
        var r: Boxes = .{};
        if (!b.empty()) { r.items[0] = b; r.len = 1; }
        return r;
    }
    fn slice(self: *const Boxes) []const Box { return self.items[0..self.len]; }
    fn push(self: *Boxes, b: Box) bool {
        if (self.len == self.items.len) return false;
        self.items[self.len] = b;
        self.len += 1;
        return true;
    }
    fn subtract(self: *Boxes, cut: Box) void {
        if (cut.empty()) return;
        var out: Boxes = .{};
        for (self.slice()) |a| {
            const i = a.intersect(cut);
            if (i.empty()) {
                if (!out.push(a)) return;
                continue;
            }
            const pieces = [4]Box{
                .{ .x = a.x, .y = a.y, .w = a.w, .h = i.y - a.y },
                .{ .x = a.x, .y = i.y + i.h, .w = a.w, .h = a.y + a.h - (i.y + i.h) },
                .{ .x = a.x, .y = i.y, .w = i.x - a.x, .h = i.h },
                .{ .x = i.x + i.w, .y = i.y, .w = a.x + a.w - (i.x + i.w), .h = i.h },
            };
            for (pieces) |p| {
                if (!p.empty() and !out.push(p)) return;
            }
        }
        self.* = out;
    }
    fn area(self: *const Boxes) i64 {
        var n: i64 = 0;
        for (self.slice()) |b| n += @as(i64, b.w) * b.h;
        return n;
    }
};

pub fn main() void {
    var rounds: i32 = 50000;
    _ = &rounds;
    var total: i64 = 0;
    var r: i32 = 0;
    while (r < rounds) : (r += 1) {
        const off: i32 = @rem(r, 200);
        var bs = Boxes.of(.{ .x = 0, .y = 0, .w = 2560, .h = 1600 });
        bs.subtract(.{ .x = 40 + off, .y = 40, .w = 1100, .h = 720 });
        bs.subtract(.{ .x = 1200 + off, .y = 60, .w = 1100, .h = 720 });
        bs.subtract(.{ .x = 80, .y = 820 + off, .w = 1050, .h = 640 });
        bs.subtract(.{ .x = 1220, .y = 840 + off, .w = 1050, .h = 640 });
        bs.subtract(.{ .x = 600 + off, .y = 300 + off, .w = 900, .h = 600 });
        total += bs.area();
    }
    var buf: [32]u8 = undefined;
    const s = std.fmt.bufPrint(&buf, "{d}\n", .{total}) catch unreachable;
    _ = std.os.linux.write(1, s.ptr, s.len);
}
