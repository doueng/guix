// bench/fnv.malm written by hand.
const std = @import("std");
pub const panic = std.debug.FullPanic(trap);
pub const std_options: std.Options = .{ .enable_segfault_handler = false, .allow_stack_tracing = false };
fn trap(msg: []const u8, _: ?usize) noreturn {
    _ = std.os.linux.write(2, msg.ptr, msg.len);
    std.os.linux.exit_group(70);
}

pub fn main() void {
    var rounds: u64 = 100000000;
    _ = &rounds;
    var h: u64 = 14695981039346656037;
    var i: u64 = 0;
    while (i < rounds) : (i += 1) h = (h ^ (i & 255)) *% 1099511628211;
    var buf: [32]u8 = undefined;
    const s = std.fmt.bufPrint(&buf, "{d}\n", .{h}) catch unreachable;
    _ = std.os.linux.write(1, s.ptr, s.len);
}
