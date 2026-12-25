const std = @import("std");

pub const Rect = struct {
    x: i32 = 0,
    y: i32 = 0,
    w: i32 = 0,
    h: i32 = 0,

    pub fn intersects(a: Rect, b: Rect) bool {
        if (a.w <= 0 or a.h <= 0 or b.w <= 0 or b.h <= 0) return false;
        return a.x < b.x + b.w and b.x < a.x + a.w and a.y < b.y + b.h and b.y < a.y + a.h;
    }

    pub fn covers(a: Rect, b: Rect) bool {
        return a.x <= b.x and a.y <= b.y and a.x + a.w >= b.x + b.w and a.y + a.h >= b.y + b.h;
    }

    pub fn unionWith(a: Rect, b: Rect) Rect {
        if (a.w <= 0 or a.h <= 0) return b;
        if (b.w <= 0 or b.h <= 0) return a;
        const x1 = @min(a.x, b.x);
        const y1 = @min(a.y, b.y);
        const x2 = @max(a.x + a.w, b.x + b.w);
        const y2 = @max(a.y + a.h, b.y + b.h);
        return .{ .x = x1, .y = y1, .w = x2 - x1, .h = y2 - y1 };
    }
};

pub fn toPhysical(logical: f32, scale: f32) i32 {
    return @intFromFloat(@round(logical * scale));
}

pub const FRect = struct { x: f32, y: f32, w: f32, h: f32 };

pub const Placement = struct { x: f32, y: f32, w: f32, h: f32, clip: bool, backdrop: bool };

pub fn placeBuffer(sw: i32, sh: i32, gx: i32, gy: i32, gw: i32, gh: i32, slot_w: i32, slot_h: i32, px: f32, py: f32, pw: f32, ph: f32, scale: f32) Placement {
    const none = Placement{ .x = px, .y = py, .w = pw, .h = ph, .clip = false, .backdrop = false };
    if (sw <= 0 or sh <= 0) return none;
    const geo_w = if (gw > 0) gw else sw;
    const geo_h = if (gh > 0) gh else sh;
    const off_x: i32 = if (gw > 0) gx else 0;
    const off_y: i32 = if (gh > 0) gy else 0;
    const exact = @abs(geo_w - slot_w) <= 1 and @abs(geo_h - slot_h) <= 1 and off_x == 0 and off_y == 0 and sw == geo_w and sh == geo_h;
    if (exact) return none;
    return .{
        .x = px - @as(f32, @floatFromInt(toPhysical(@floatFromInt(off_x), scale))),
        .y = py - @as(f32, @floatFromInt(toPhysical(@floatFromInt(off_y), scale))),
        .w = @floatFromInt(toPhysical(@floatFromInt(sw), scale)),
        .h = @floatFromInt(toPhysical(@floatFromInt(sh), scale)),
        .clip = true,
        .backdrop = geo_w < slot_w - 1 or geo_h < slot_h - 1,
    };
}

pub fn popupRect(ox: f32, oy: f32, sx: i32, sy: i32, sw: i32, sh: i32, scale: f32) FRect {
    return .{
        .x = ox + @as(f32, @floatFromInt(toPhysical(@floatFromInt(sx), scale))),
        .y = oy + @as(f32, @floatFromInt(toPhysical(@floatFromInt(sy), scale))),
        .w = @floatFromInt(toPhysical(@floatFromInt(@max(sw, 0)), scale)),
        .h = @floatFromInt(toPhysical(@floatFromInt(@max(sh, 0)), scale)),
    };
}

pub fn sourceUv(sx: f64, sy: f64, sw: f64, sh: f64, bw: i32, bh: i32) [4]f32 {
    if (bw <= 0 or bh <= 0 or sw <= 0 or sh <= 0) return .{ 0, 0, 1, 1 };
    const fw: f64 = @floatFromInt(bw);
    const fh: f64 = @floatFromInt(bh);
    return .{ @floatCast(sx / fw), @floatCast(sy / fh), @floatCast(sw / fw), @floatCast(sh / fh) };
}

pub fn coverRect(iw: i32, ih: i32, ow: f32, oh: f32) FRect {
    if (iw <= 0 or ih <= 0) return .{ .x = 0, .y = 0, .w = ow, .h = oh };
    const fw: f32 = @floatFromInt(iw);
    const fh: f32 = @floatFromInt(ih);
    const k = @max(ow / fw, oh / fh);
    const w = fw * k;
    const h = fh * k;
    return .{ .x = (ow - w) / 2.0, .y = (oh - h) / 2.0, .w = w, .h = h };
}

pub fn easeOut(t: f32) f32 {
    const u = 1.0 - std.math.clamp(t, 0.0, 1.0);
    return 1.0 - u * u * u;
}

pub fn lerpRect(a: FRect, b: FRect, k: f32) FRect {
    return .{ .x = a.x + (b.x - a.x) * k, .y = a.y + (b.y - a.y) * k, .w = a.w + (b.w - a.w) * k, .h = a.h + (b.h - a.h) * k };
}

pub fn sameRect(a: FRect, b: FRect) bool {
    return @abs(a.x - b.x) < 0.01 and @abs(a.y - b.y) < 0.01 and @abs(a.w - b.w) < 0.01 and @abs(a.h - b.h) < 0.01;
}
