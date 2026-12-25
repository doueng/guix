const std = @import("std");
const runtime_ctx = @import("runtime_ctx");

pub const system_profile: [:0]const u8 = "/run/current-system/profile";
pub const system_bin: [:0]const u8 = system_profile ++ "/bin";
pub const system_icons: [:0]const u8 = system_profile ++ "/share/icons";
pub const system_fonts: [:0]const u8 = system_profile ++ "/share/fonts";
pub const system_fonts_truetype: [:0]const u8 = system_profile ++ "/share/fonts/truetype";

pub fn run(buf: []u8, rel: []const u8) runtime_ctx.Error![:0]const u8 {
    return runtime_ctx.Ctx.fromEnv().pathZ(buf, .run, rel);
}

test "paths: immutable Guix profile assets stay unprefixed while runtime sockets use caller buffer" {
    try std.testing.expectEqualStrings("/run/current-system/profile/share/fonts/truetype", system_fonts_truetype);
    try std.testing.expectEqualStrings("/run/current-system/profile/share/icons", system_icons);
    try std.testing.expectEqualStrings("/run/current-system/profile/bin", system_bin);
    var b1: [std.posix.PATH_MAX]u8 = undefined;
    var b2: [std.posix.PATH_MAX]u8 = undefined;
    const p1 = try run(&b1, "roder.sock");
    const p2 = try run(&b2, "biogate/sao.sock");
    try std.testing.expect(std.mem.endsWith(u8, p1, "/run/roder.sock"));
    try std.testing.expect(std.mem.endsWith(u8, p2, "/run/biogate/sao.sock"));
    try std.testing.expect(p1.ptr != p2.ptr);
}
