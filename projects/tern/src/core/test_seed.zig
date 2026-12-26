const std = @import("std");

pub fn get(default: u64) u64 {
    const s = std.testing.environ.getPosix("ZIG_SEED") orelse
        std.testing.environ.getPosix("TERN_TEST_SEED") orelse
        return default;
    return std.fmt.parseInt(u64, s, 0) catch default;
}

pub fn scale(base: usize) usize {
    if (std.testing.environ.getPosix("TERN_PBT_SCALE")) |s| {
        const mult = std.fmt.parseInt(usize, s, 10) catch return base;
        return base *| std.math.clamp(mult, 1, 1000);
    }
    if (std.testing.environ.getPosix("TEST_BUDGET")) |b| {
        if (std.mem.eql(u8, b, "fast") and base >= 1000) return base / 2;
    }
    return base;
}

pub fn report(seed: u64) void {
    std.debug.print("\nreplay: ZIG_SEED={d} zig build test\n", .{seed});
}

pub fn reportCase(seed: u64, trial: usize, detail: []const u8) void {
    std.debug.print("\nreplay: ZIG_SEED={d} zig build test  (trial {d}: {s})\n", .{ seed, trial, detail });
}

test "get and scale fall back to defaults when unset" {
    if (std.testing.environ.getPosix("ZIG_SEED") == null and
        std.testing.environ.getPosix("TERN_TEST_SEED") == null)
    {
        try std.testing.expectEqual(@as(u64, 7), get(7));
    }
    if (std.testing.environ.getPosix("TERN_PBT_SCALE") == null and
        std.testing.environ.getPosix("TEST_BUDGET") == null)
    {
        try std.testing.expectEqual(@as(usize, 50), scale(50));
    }
}
