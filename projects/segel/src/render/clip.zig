const std = @import("std");

const m = @import("clip_malm");
pub const Box = m.Box;

pub const Clip = struct {
    region: Box = .{},
    output: Box = .{},

    pub fn whole(self: Clip) bool {
        return self.region.contains(self.output);
    }

    pub fn meets(self: Clip, b: Box) bool {
        return !b.intersect(self.region.intersect(self.output)).empty();
    }
};

pub const Boxes = m.Boxes;

pub fn live(bs: *const Boxes) []const Box {
    std.debug.assert(bs.len <= bs.items.len);
    return bs.items[0..bs.len];
}
