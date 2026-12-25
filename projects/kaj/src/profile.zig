const std = @import("std");
const sys = @import("sys");

pub const pane_id_base: u32 = 1 << 20;

pub fn valid(v: []const u8) bool {
    if (v.len == 0 or v.len > 16) return false;
    for (v) |ch| switch (ch) {
        'a'...'z', '0'...'9' => {},
        else => return false,
    };
    return true;
}

pub fn name() ?[]const u8 {
    const v = sys.getenv("KAJ_PROFILE") orelse return null;
    return if (valid(v)) v else null;
}

pub fn dirSuffix(buf: *[24]u8, n: ?[]const u8) []const u8 {
    const p = n orelse return "";
    return std.fmt.bufPrint(buf, "-{s}", .{p}) catch "";
}

pub fn appId(buf: *[48]u8, n: ?[]const u8) []const u8 {
    const p = n orelse return "dev.engstrand.KajPane";
    return std.fmt.bufPrint(buf, "dev.engstrand.Kaj.{s}", .{p}) catch "dev.engstrand.KajPane";
}

pub fn firstPaneId(n: ?[]const u8) u32 {
    return if (n == null) 1 else pane_id_base;
}
