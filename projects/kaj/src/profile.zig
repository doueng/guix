//! KAJ_PROFILE=<name>: a second Kaj, apart from the main one, as segel's
//! drop-down terminal runs. It keeps its own runtime and state directories
//! ($XDG_RUNTIME_DIR/kaj-<name>, ~/.local/state/kaj-<name>: socket, pid,
//! windows.edn, checkpoint), names its windows dev.engstrand.Kaj.<name> so a
//! segel rule can tell them apart, numbers its panes from pane_id_base so
//! their SGTG v2 surface ids and kaj-pane-<id> tags never meet the main Kaj's,
//! and leaves segel's tab bar alone (no reconcile-kaj-auto!).
//! Unset, empty or malformed (not 1-16 of [a-z0-9]): the main Kaj.
const std = @import("std");
const sys = @import("sys");

/// The first pane id of a profile Kaj; the main Kaj counts from 1.
pub const pane_id_base: u32 = 1 << 20;

pub fn valid(v: []const u8) bool {
    if (v.len == 0 or v.len > 16) return false;
    for (v) |ch| switch (ch) {
        'a'...'z', '0'...'9' => {},
        else => return false,
    };
    return true;
}

/// The profile's name, or null for the main Kaj.
pub fn name() ?[]const u8 {
    const v = sys.getenv("KAJ_PROFILE") orelse return null;
    return if (valid(v)) v else null;
}

/// "" for the main Kaj, "-<name>" for a profile: the suffix of its directories.
pub fn dirSuffix(buf: *[24]u8, n: ?[]const u8) []const u8 {
    const p = n orelse return "";
    return std.fmt.bufPrint(buf, "-{s}", .{p}) catch "";
}

/// The xdg_toplevel app_id of its windows.
pub fn appId(buf: *[48]u8, n: ?[]const u8) []const u8 {
    const p = n orelse return "dev.engstrand.KajPane";
    return std.fmt.bufPrint(buf, "dev.engstrand.Kaj.{s}", .{p}) catch "dev.engstrand.KajPane";
}

pub fn firstPaneId(n: ?[]const u8) u32 {
    return if (n == null) 1 else pane_id_base;
}
