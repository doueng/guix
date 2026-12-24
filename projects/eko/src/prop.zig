//! What the property tests share: a seed that one variable replays, and
//! claims that the interesting cases were reached.
const std = @import("std");

/// $ZIG_SEED, else a fixed seed, so the gate is the same run every time and
/// a soak (ZIG_SEED=$RANDOM zig build test) is not.
pub fn seed() u64 {
    const s = std.c.getenv("ZIG_SEED") orelse return 822;
    return std.fmt.parseInt(u64, std.mem.span(s), 10) catch 822;
}

pub fn report(name: []const u8, s: u64, case: usize) void {
    std.debug.print("{s}: case {d} of ZIG_SEED={d}\n", .{ name, case, s });
}

/// Fails when a member of the enum never happened.
pub fn expectReached(comptime Label: type, counts: std.enums.EnumArray(Label, usize)) !void {
    for (std.enums.values(Label)) |l| if (counts.get(l) == 0) {
        std.debug.print("never reached: {t}\n", .{l});
        return error.NotReached;
    };
}
