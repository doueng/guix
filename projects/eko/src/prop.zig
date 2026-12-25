const std = @import("std");

pub fn seed() u64 {
    const s = std.c.getenv("ZIG_SEED") orelse return 822;
    return std.fmt.parseInt(u64, std.mem.span(s), 10) catch 822;
}

pub fn report(name: []const u8, s: u64, case: usize) void {
    std.debug.print("{s}: case {d} of ZIG_SEED={d}\n", .{ name, case, s });
}

pub fn expectReached(comptime Label: type, counts: std.enums.EnumArray(Label, usize)) !void {
    for (std.enums.values(Label)) |l| if (counts.get(l) == 0) {
        std.debug.print("never reached: {t}\n", .{l});
        return error.NotReached;
    };
}
