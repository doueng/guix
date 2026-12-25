const m = @import("roder_malm");
const types = @import("types.zig");
const paths = @import("../paths.zig");

pub const RoderClient = m.RoderClient;

pub fn pathSlice(self: *const RoderClient) []const u8 {
    return self.sock_path_buf[0..self.sock_path_len];
}

pub fn socketPath(buf: []u8, mode: types.BackendMode, env: ?[]const u8, outer_wayland: bool) []const u8 {
    if (env) |path| return path;
    return switch (mode) {
        .auto => if (outer_wayland) "" else paths.run(buf, "roder.sock") catch "",
        .headless, .sim => "",
    };
}

test "socketPath: only the login session falls back to /run/roder.sock" {
    const std = @import("std");
    for ([_]types.BackendMode{ .auto, .headless, .sim }) |mode| {
        for ([_]?[]const u8{ null, "/tmp/x/roder.sock" }) |env| {
            for ([_]bool{ false, true }) |outer| {
                var got_buf: [std.posix.PATH_MAX]u8 = undefined;
                var want_buf: [std.posix.PATH_MAX]u8 = undefined;
                const got = socketPath(&got_buf, mode, env, outer);
                const want: []const u8 = if (env) |e| e else if (mode == .auto and !outer) try paths.run(&want_buf, "roder.sock") else "";
                try std.testing.expectEqualStrings(want, got);
            }
        }
    }
}
