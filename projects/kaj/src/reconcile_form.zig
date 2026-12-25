//! Prints the reconcile form Kaj sends for each case on stdin, so segel's tests can evaluate
//! the real bytes against their own state (projects/segel/test/clj_tests.clj).
//! A case is one line of numbers: raise focus-pane active-index, then five for each tab:
//! pane-id has-window pair-pane-id pair-has-window pair-px.

const std = @import("std");
const linux = std.os.linux;
const segel_ipc = @import("segel_ipc.zig");
const checkpoint = @import("checkpoint.zig");

fn printForm(line: []const u8) !void {
    var nums: [3 + 5 * 64]u32 = undefined;
    var n: usize = 0;
    var it = std.mem.tokenizeScalar(u8, line, ' ');
    while (it.next()) |tok| : (n += 1) {
        if (n == nums.len) return error.TooManyTabs;
        nums[n] = try std.fmt.parseInt(u32, tok, 10);
    }
    if (n < 3 or (n - 3) % 5 != 0) return error.BadCase;
    var tabs: [64]segel_ipc.TabSnapshot = undefined;
    const n_tabs = (n - 3) / 5;
    var titles: [64][16]u8 = undefined;
    for (0..n_tabs) |i| {
        const f = nums[3 + 5 * i ..][0..5];
        tabs[i] = .{
            .pane_id = f[0],
            .title = try std.fmt.bufPrint(&titles[i], "t{d}", .{f[0]}),
            .cwd = "",
            .guard = 0,
            .wl_bound = f[1] != 0,
            .pair_pane_id = f[2],
            .pair_wl_bound = f[3] != 0,
            .pair_px = f[4],
        };
    }
    var owned_buf: [64]segel_ipc.TabSnapshot = undefined;
    const owned = segel_ipc.ownedTabs(nums[2], tabs[0..n_tabs], &owned_buf);
    var out: [16384]u8 = undefined;
    var w: checkpoint.BufWriter = .{ .buf = &out };
    try segel_ipc.writeReconcileForm(&w, owned.tabs, owned.active_pane, nums[0] != 0, nums[1]);
    var off: usize = 0;
    while (off < w.pos) {
        const rc: isize = @bitCast(linux.write(1, out[off..].ptr, w.pos - off));
        if (rc <= 0) return error.WriteFailed;
        off += @intCast(rc);
    }
}

pub fn main() !void {
    var buf: [1 << 20]u8 = undefined;
    var len: usize = 0;
    while (len < buf.len) {
        const rc: isize = @bitCast(linux.read(0, buf[len..].ptr, buf.len - len));
        if (rc < 0) return error.ReadFailed;
        if (rc == 0) break;
        len += @intCast(rc);
    } else return error.InputTooLong;
    var lines = std.mem.tokenizeScalar(u8, buf[0..len], '\n');
    while (lines.next()) |line| try printForm(line);
}
