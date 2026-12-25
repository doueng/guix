const std = @import("std");
const limits = @import("limits");

comptime {
    std.debug.assert(limits.outputs_max <= 8);
}

pub const Mask = u8;

pub const Box = struct {
    x: i32,
    y: i32,
    w: i32,
    h: i32,

    pub fn overlaps(a: Box, b: Box) bool {
        if (a.w <= 0 or a.h <= 0 or b.w <= 0 or b.h <= 0) return false;
        const ax2 = @as(i64, a.x) + a.w;
        const ay2 = @as(i64, a.y) + a.h;
        const bx2 = @as(i64, b.x) + b.w;
        const by2 = @as(i64, b.y) + b.h;
        return a.x < bx2 and b.x < ax2 and a.y < by2 and b.y < ay2;
    }
};

pub fn bit(slot: usize) Mask {
    return @as(Mask, 1) << @intCast(slot);
}

pub fn outputsOf(box: ?Box, outputs: []const ?Box) Mask {
    const b = box orelse return 0;
    var m: Mask = 0;
    for (outputs[0..@min(outputs.len, 8)], 0..) |ob, i| {
        const o = ob orelse continue;
        if (b.overlaps(o)) m |= bit(i);
    }
    return m;
}

pub const Change = struct {
    enter: Mask,
    leave: Mask,

    pub fn none(self: Change) bool {
        return self.enter == 0 and self.leave == 0;
    }
};

pub fn change(entered: Mask, want: Mask) Change {
    return .{ .enter = want & ~entered, .leave = entered & ~want };
}

pub const Token = struct {
    seat: bool,
    from_focused: bool,
};

pub const Activation = enum { focus, urgent };

pub fn activation(t: Token) Activation {
    return if (t.seat and t.from_focused) .focus else .urgent;
}

pub const Inhibitor = struct {
    mapped: bool,
    shown: bool,
    lock_surface: bool = false,
};

pub fn inhibitorActive(i: Inhibitor, locked: bool) bool {
    if (!i.mapped) return false;
    if (locked) return i.lock_surface;
    return i.shown;
}

pub fn idleInhibited(inhibitors: []const Inhibitor, locked: bool) bool {
    for (inhibitors) |i| {
        if (inhibitorActive(i, locked)) return true;
    }
    return false;
}
