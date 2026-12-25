const std = @import("std");
const math = @import("draw_list_math_malm");

pub const Rect = math.Rect;

pub const MAX_ZOOM: f32 = 32;
pub const MIN_ZOOM: f32 = 0.05;
const ZOOM_STEP: f32 = 1.25;
const PAN_STEP: f32 = 0.2;

pub const Op = enum { keep, in, out, fit, actual, left, right, up, down };

/// How the viewer looks at its image, apart from any output, so a mirror with
/// another scale can place the same view in its own pixels.
pub const View = struct {
    zoom: ?f32 = null,
    cx: f32 = 0.5,
    cy: f32 = 0.5,
};

pub const Image = struct {
    w: u32,
    h: u32,
    has_alpha: bool,
    /// Tells a reloaded image from the one it replaced, whose size may match.
    gen: u32,
    view: View = .{},
};

pub const Placed = struct {
    rect: Rect,
    scale: f32,
    over_x: bool,
    over_y: bool,
};

/// A scaled output puts the card's edges between pixels. Placing and clipping in
/// the nearest whole ones leaves no edge pixel the image only half reaches.
pub fn snap(box: Rect) Rect {
    const x = @round(box.x);
    const y = @round(box.y);
    return .{ .x = x, .y = y, .w = @round(box.x + box.w) - x, .h = @round(box.y + box.h) - y };
}

/// Small images keep their own size: enlarging an icon to the card blurs it.
pub fn fitScale(iw: f32, ih: f32, box: Rect) f32 {
    if (iw <= 0 or ih <= 0 or box.w <= 0 or box.h <= 0) return 1;
    return @min(1, @min(box.w / iw, box.h / ih));
}

fn scaleOf(im: *const Image, box: Rect) f32 {
    return im.view.zoom orelse fitScale(@floatFromInt(im.w), @floatFromInt(im.h), box);
}

/// The centre stays far enough from the edges that no gap opens beside an
/// image larger than the box.
fn clampCentre(c: f32, side: f32, box: f32) f32 {
    if (side <= box) return 0.5;
    const half = box / 2 / side;
    return std.math.clamp(c, half, 1 - half);
}

fn origin(at: f32, box: f32, side: f32, c: f32) f32 {
    if (side <= box) return @round(at + (box - side) / 2);
    const lo = @round(at + box - side);
    return std.math.clamp(@round(at + box / 2 - clampCentre(c, side, box) * side), @min(lo, at), at);
}

/// Whole pixels everywhere, so 100% maps each image pixel to one output pixel.
pub fn place(im: *const Image, area: Rect) Placed {
    const box = snap(area);
    const s = scaleOf(im, box);
    const w = @max(1, @round(@as(f32, @floatFromInt(im.w)) * s));
    const h = @max(1, @round(@as(f32, @floatFromInt(im.h)) * s));
    return .{
        .rect = .{ .x = origin(box.x, box.w, w, im.view.cx), .y = origin(box.y, box.h, h, im.view.cy), .w = w, .h = h },
        .scale = s,
        .over_x = w > box.w,
        .over_y = h > box.h,
    };
}

pub fn act(im: *const Image, area: Rect, op: Op) View {
    const box = snap(area);
    var v = im.view;
    const p = place(im, box);
    v.cx = clampCentre(v.cx, p.rect.w, box.w);
    v.cy = clampCentre(v.cy, p.rect.h, box.h);
    switch (op) {
        .keep => {},
        .fit => return .{},
        .actual => v.zoom = 1,
        .in, .out => {
            const next = if (op == .in) p.scale * ZOOM_STEP else p.scale / ZOOM_STEP;
            const past_one = (p.scale < 1 and next > 1) or (p.scale > 1 and next < 1);
            const lo = @min(MIN_ZOOM, fitScale(@floatFromInt(im.w), @floatFromInt(im.h), box));
            v.zoom = if (past_one) 1 else std.math.clamp(next, lo, MAX_ZOOM);
        },
        .left => v.cx -= PAN_STEP * box.w / p.rect.w,
        .right => v.cx += PAN_STEP * box.w / p.rect.w,
        .up => v.cy -= PAN_STEP * box.h / p.rect.h,
        .down => v.cy += PAN_STEP * box.h / p.rect.h,
    }
    const q = place(&.{ .w = im.w, .h = im.h, .has_alpha = im.has_alpha, .gen = im.gen, .view = v }, box);
    v.cx = clampCentre(v.cx, q.rect.w, box.w);
    v.cy = clampCentre(v.cy, q.rect.h, box.h);
    return v;
}
