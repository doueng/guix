const std = @import("std");
const dl = @import("draw_list.zig");
const egl = @import("egl_gles.zig");
const clip = @import("../render/clip.zig");
const plane = @import("../render/plane.zig");
const drm = @import("drm_dcp.zig");

const Box = clip.Box;

pub const ClientBuffer = struct {
    serial: u64,
    slot: u16,
    width: u32,
    height: u32,
    format: u32,
    modifier: u64,
};

pub const Lookup = struct {
    ctx: *const anyopaque,
    func: *const fn (ctx: *const anyopaque, surface_idx: u16) ?ClientBuffer,

    fn of(self: Lookup, cmd: *const dl.TexCmd) ?ClientBuffer {
        return switch (cmd.src) {
            .surface => |i| self.func(self.ctx, i),
            else => null,
        };
    }
};

pub const Use = struct {
    cmd: usize,
    buf: ClientBuffer,
    dst: Box,
    src: plane.FBox,
};

pub const Plan = struct {
    primary: ?Use = null,
    overlay: ?Use = null,

    pub fn direct(self: *const Plan) bool {
        return self.primary != null;
    }

    pub fn key(self: *const Plan) u64 {
        var h = std.hash.Wyhash.init(0x923);
        for ([_]?Use{ self.primary, self.overlay }) |use| {
            const u = use orelse {
                h.update("-");
                continue;
            };
            h.update(std.mem.asBytes(&plane.configKey(@intCast(u.buf.width), @intCast(u.buf.height), u.buf.format, u.buf.modifier, u.dst)));
            h.update(std.mem.asBytes(&[_]f64{ u.src.w, u.src.h }));
        }
        return h.final();
    }
};

pub fn planFrame(list: *const dl.DrawList, buffers: Lookup, primary: *const drm.PlaneFormats, overlay: ?*const drm.PlaneFormats) Plan {
    const out: Box = .{ .w = @intCast(list.width), .h = @intCast(list.height) };
    if (planDirect(list, buffers, primary, overlay, out)) |p| return p;
    const ov = overlay orelse return .{};
    return .{ .overlay = planVideo(list, buffers, ov, out) };
}

fn planDirect(list: *const dl.DrawList, buffers: Lookup, primary: *const drm.PlaneFormats, overlay: ?*const drm.PlaneFormats, out: Box) ?Plan {
    var p: Plan = .{};
    var i = list.len;
    while (i > 0) {
        i -= 1;
        const cmd = &list.cmds[i];
        if (visibleBox(cmd, list, out) == null) continue;
        if (cmd.* != .texture) return null;
        const u = useOf(&cmd.texture, i, buffers, out, .exact) orelse return null;
        if (std.meta.eql(u.dst, out) and isOpaque(u.buf.format) and primary.supports(u.buf.format, u.buf.modifier)) {
            p.primary = u;
            return p;
        }
        const ov = overlay orelse return null;
        if (p.overlay != null or !ov.supports(u.buf.format, u.buf.modifier)) return null;
        p.overlay = u;
    }
    return null;
}

fn planVideo(list: *const dl.DrawList, buffers: Lookup, overlay: *const drm.PlaneFormats, out: Box) ?Use {
    var above: plane.Above = .{};
    var i = list.len;
    while (i > 0) : (if (above.overflow) return null) {
        i -= 1;
        const cmd = &list.cmds[i];
        const box = visibleBox(cmd, list, out) orelse continue;
        if (cmd.* == .texture) if (useOf(&cmd.texture, i, buffers, out, .outward)) |u| {
            if (plane.isVideoFormat(u.buf.format) and overlay.supports(u.buf.format, u.buf.modifier) and !above.meets(u.dst)) return u;
        };
        above.add(box);
    }
    return null;
}

fn isOpaque(format: u32) bool {
    return switch (format) {
        egl.DRM_FORMAT_XRGB8888, egl.DRM_FORMAT_XBGR8888, egl.DRM_FORMAT_XRGB2101010 => true,
        else => plane.isVideoFormat(format),
    };
}

const Rounding = enum { exact, outward };

fn useOf(c: *const dl.TexCmd, i: usize, buffers: Lookup, out: Box, rounding: Rounding) ?Use {
    if (c.radius > 0 or c.clip_radius > 0 or c.opacity < 1) return null;
    const buf = buffers.of(c) orelse return null;
    if (!c.has_alpha and !isOpaque(buf.format)) return null;
    if (buf.serial == 0 or buf.width == 0 or buf.height == 0 or buf.modifier == egl.DRM_FORMAT_MOD_INVALID) return null;
    const dst = switch (rounding) {
        .exact => exactBox(c.rect) orelse return null,
        .outward => outwardBox(c.rect) orelse return null,
    };
    const cut = outwardBox(c.clip) orelse return null;
    const bw: f64 = @floatFromInt(buf.width);
    const bh: f64 = @floatFromInt(buf.height);
    const x0 = texel(c.uv[0], bw);
    const y0 = texel(c.uv[1], bh);
    const x1 = texel(c.uv[2], bw);
    const y1 = texel(c.uv[3], bh);
    if (!(x1 > x0 and y1 > y0)) return null;
    const r = plane.cropToOutput(dst, .{ .x = x0, .y = y0, .w = x1 - x0, .h = y1 - y0 }, cut.intersect(out)) orelse return null;
    return .{ .cmd = i, .buf = buf, .dst = r.dst, .src = r.src };
}

const eps = 1.0 / 64.0;

fn texel(u: f32, size: f64) f64 {
    const v = std.math.clamp(@as(f64, u) * size, 0, size);
    const r = @round(v);
    return if (@abs(v - r) < eps) r else v;
}

const far = 1 << 20;

fn boxOf(x0: f32, y0: f32, x1: f32, y1: f32) ?Box {
    for ([_]f32{ x0, y0, x1, y1 }) |v| if (!(@abs(v) < far)) return null;
    if (!(x1 > x0 and y1 > y0)) return null;
    const x: i32 = @intFromFloat(x0);
    const y: i32 = @intFromFloat(y0);
    return .{ .x = x, .y = y, .w = @as(i32, @intFromFloat(x1)) - x, .h = @as(i32, @intFromFloat(y1)) - y };
}

fn nearestBox(r: dl.Rect) ?Box {
    return boxOf(@round(r.x), @round(r.y), @round(r.x + r.w), @round(r.y + r.h));
}

fn outwardBox(r: dl.Rect) ?Box {
    return boxOf(@floor(r.x + eps), @floor(r.y + eps), @ceil(r.x + r.w - eps), @ceil(r.y + r.h - eps));
}

fn exactBox(r: dl.Rect) ?Box {
    for ([_]f32{ r.x, r.y, r.x + r.w, r.y + r.h }) |v| if (!(@abs(v - @round(v)) < eps)) return null;
    return nearestBox(r);
}

fn visibleBox(cmd: *const dl.Cmd, list: *const dl.DrawList, out: Box) ?Box {
    const rect: dl.Rect, const cut: dl.Rect = switch (cmd.*) {
        .rect => |c| r: {
            if (c.fill.a <= 0 and (c.border_w <= 0 or c.border.a <= 0)) return null;
            break :r .{ c.rect, c.clip };
        },
        .texture => |c| t: {
            if (c.opacity <= 0) return null;
            break :t .{ c.rect, c.clip };
        },
        .glyph => |c| .{ c.rect, c.clip },
        .glass => |c| g: {
            const b = c.blurBox(list.width, list.height) orelse break :g .{ c.rect, c.clip };
            return .{ .x = b[0], .y = b[1], .w = b[2], .h = b[3] };
        },
    };
    if (!(rect.w > 0 and rect.h > 0 and cut.w > 0 and cut.h > 0)) return null;
    const box = (outwardBox(rect) orelse out).intersect(outwardBox(cut) orelse out).intersect(out);
    return if (box.w <= 0 or box.h <= 0) null else box;
}
