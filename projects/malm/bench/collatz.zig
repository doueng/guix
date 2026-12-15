// bench/collatz.malm written by hand, as a Zig programmer would.
const std = @import("std");
pub const panic = std.debug.FullPanic(trap);
pub const std_options: std.Options = .{ .enable_segfault_handler = false, .allow_stack_tracing = false };
fn trap(msg: []const u8, _: ?usize) noreturn {
    _ = std.os.linux.write(2, msg.ptr, msg.len);
    std.os.linux.exit_group(70);
}

fn steps(n0: u64) u32 {
    var n = n0;
    var s: u32 = 0;
    while (n != 1) : (s += 1) {
        n = if (n & 1 == 0) n / 2 else 3 * n + 1;
    }
    return s;
}

pub fn main() void {
    var limit: u64 = 1000000;
    _ = &limit;
    var best: u32 = 0;
    var i: u64 = 1;
    while (i < limit) : (i += 1) best = @max(best, steps(i));
    var buf: [32]u8 = undefined;
    const s = std.fmt.bufPrint(&buf, "{d}\n", .{best}) catch unreachable;
    _ = std.os.linux.write(1, s.ptr, s.len);
}
