const std = @import("std");
const sys = @import("sys");
const paths = @import("../paths.zig");

pub const Image = struct {
    width: u32,
    height: u32,
    xhot: u32,
    yhot: u32,
    pixels: []u32,

    pub fn deinit(self: *Image, alloc: std.mem.Allocator) void {
        alloc.free(self.pixels);
        self.pixels = &.{};
    }
};

const image_chunk: u32 = 0xfffd0002;
const max_dim: u32 = 512;

pub const default_size: u32 = 20;

fn rd(b: []const u8, o: usize) ?u32 {
    if (o > b.len or b.len - o < 4) return null;
    return std.mem.readInt(u32, b[o..][0..4], .little);
}

fn dist(a: u32, b: u32) u32 {
    return if (a > b) a - b else b - a;
}

pub fn envSize() u32 {
    const s = sys.getenv("XCURSOR_SIZE") orelse return default_size;
    const v = std.fmt.parseInt(u32, s, 10) catch return default_size;
    return if (v == 0) default_size else v;
}

pub fn targetPx(size: u32, scale: f32) u32 {
    const t = @round(@as(f32, @floatFromInt(size)) * @max(scale, 0.1));
    return @intFromFloat(std.math.clamp(t, 1, @as(f32, @floatFromInt(max_dim))));
}

pub fn parseBest(alloc: std.mem.Allocator, bytes: []const u8, target: u32) ?Image {
    if (bytes.len < 16 or !std.mem.eql(u8, bytes[0..4], "Xcur")) return null;
    const ntoc = rd(bytes, 12) orelse return null;
    var best: ?[2]u32 = null;
    var i: usize = 0;
    while (i < ntoc) : (i += 1) {
        const o = 16 + i * 12;
        const kind = rd(bytes, o) orelse return null;
        if (kind != image_chunk) continue;
        const size = rd(bytes, o + 4) orelse return null;
        const pos = rd(bytes, o + 8) orelse return null;
        if (best == null or dist(size, target) < dist(best.?[0], target)) best = .{ size, pos };
    }
    const pos: usize = (best orelse return null)[1];
    const w = rd(bytes, pos + 16) orelse return null;
    const h = rd(bytes, pos + 20) orelse return null;
    const xhot = rd(bytes, pos + 24) orelse return null;
    const yhot = rd(bytes, pos + 28) orelse return null;
    if (w == 0 or h == 0 or w > max_dim or h > max_dim or xhot >= w or yhot >= h) return null;
    const n = @as(usize, w) * h;
    const px0 = pos + 36;
    if (px0 > bytes.len or (bytes.len - px0) / 4 < n) return null;
    const pixels = alloc.alloc(u32, n) catch return null;
    for (pixels, 0..) |*p, k| p.* = std.mem.readInt(u32, bytes[px0 + k * 4 ..][0..4], .little);
    return .{ .width = w, .height = h, .xhot = xhot, .yhot = yhot, .pixels = pixels };
}

const default_dirs = [_][]const u8{ "~/.local/share/icons", "~/.icons", "/usr/share/icons", "/usr/share/pixmaps" };

pub fn loadDefault(alloc: std.mem.Allocator, scale: f32) ?Image {
    const target = targetPx(envSize(), scale);
    const home = sys.getenv("HOME") orelse "";
    const themes = [_][]const u8{ sys.getenv("XCURSOR_THEME") orelse "Adwaita", "Adwaita" };
    for (themes) |theme| {
        if (theme.len == 0 or std.mem.indexOfScalar(u8, theme, '/') != null) continue;
        if (sys.getenv("XCURSOR_PATH")) |p| {
            var it = std.mem.tokenizeScalar(u8, p, ':');
            while (it.next()) |dir| if (loadFrom(alloc, home, dir, theme, target)) |img| return img;
        } else {
            for (default_dirs) |dir| if (loadFrom(alloc, home, dir, theme, target)) |img| return img;
            if (loadFrom(alloc, home, paths.system_icons, theme, target)) |img| return img;
        }
    }
    return null;
}

fn loadFrom(alloc: std.mem.Allocator, home: []const u8, dir: []const u8, theme: []const u8, target: u32) ?Image {
    var buf: [1024]u8 = undefined;
    const path = if (std.mem.startsWith(u8, dir, "~/"))
        std.fmt.bufPrint(&buf, "{s}{s}/{s}/cursors/default", .{ home, dir[1..], theme }) catch return null
    else
        std.fmt.bufPrint(&buf, "{s}/{s}/cursors/default", .{ dir, theme }) catch return null;
    const bytes = std.Io.Dir.cwd().readFileAlloc(sys.io(), path, alloc, .limited(4 << 20)) catch return null;
    defer alloc.free(bytes);
    return parseBest(alloc, bytes, target);
}
