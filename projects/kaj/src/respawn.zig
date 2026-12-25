//! Restart in place: a tab running skal, utkik or jjui comes back when its program exits,
//! so quitting jjui does not close the tab. A program that dies at once backs off, then
//! gives way to skal so its error stays on screen.
const std = @import("std");

pub const quick_ms: i64 = 2000;
pub const backoff_first_ms: i64 = 1000;
pub const backoff_max_ms: i64 = 30000;
pub const quick_deaths_max: u8 = 5;

/// Programs whose tab is restarted. An empty argv runs skal.
pub fn pinned(argv0: []const u8) bool {
    if (argv0.len == 0) return true;
    const base = argv0[if (std.mem.lastIndexOfScalar(u8, argv0, '/')) |i| i + 1 else 0..];
    for ([_][]const u8{ "skal", "utkik", "jjui" }) |n| if (std.mem.eql(u8, base, n)) return true;
    return false;
}

pub const Action = union(enum) {
    /// Respawn the same argv once this many ms have passed.
    again: i64,
    /// Too many quick deaths: respawn skal instead.
    fallback,
};

pub const Guard = struct {
    quick: u8 = 0,

    /// The program ran `lived_ms` and exited.
    pub fn onExit(self: *Guard, lived_ms: i64) Action {
        if (lived_ms >= quick_ms) {
            self.quick = 0;
            return .{ .again = 0 };
        }
        self.quick +|= 1;
        if (self.quick >= quick_deaths_max) {
            self.quick = 0;
            return .fallback;
        }
        const shift: u6 = @intCast(@min(self.quick - 1, 20));
        return .{ .again = @min(backoff_first_ms << shift, backoff_max_ms) };
    }
};
