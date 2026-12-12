//! The desktop's design tokens (T447), read from ~/.config/design/tokens.edn
//! at the start of a session: the HUD's colours. Missing or unreadable,
//! the defaults below are the same values.
const std = @import("std");
const linux = std.os.linux;

/// 0xRRGGBB.
pub const Colors = struct {
    bg: u32 = 0x1e1e2e,
    outline: u32 = 0x45475a,
    accent: u32 = 0xcba6f7,
    current: u32 = 0x89b4fa,
    text_faint: u32 = 0x6c7086,
    /// :glass :card :alpha
    card_alpha: f32 = 0.85,
};

var file_buf: [16 * 1024]u8 = undefined;

pub fn load() Colors {
    var path: [4096]u8 = undefined;
    const p = if (std.c.getenv("EKO_TOKENS")) |t| std.mem.span(t) else blk: {
        const home = std.mem.span(std.c.getenv("HOME") orelse return .{});
        const s = std.fmt.bufPrint(&path, "{s}/.config/design/tokens.edn\x00", .{home}) catch return .{};
        break :blk s[0 .. s.len - 1];
    };
    if (p.len >= path.len) return .{};
    if (p.ptr != &path) {
        @memcpy(path[0..p.len], p);
        path[p.len] = 0;
    }
    const rc = linux.open(@ptrCast(&path), .{ .ACCMODE = .RDONLY, .CLOEXEC = true }, 0);
    if (linux.errno(rc) != .SUCCESS) return .{};
    const fd: i32 = @intCast(rc);
    defer _ = linux.close(fd);
    const n = linux.read(fd, &file_buf, file_buf.len);
    if (linux.errno(n) != .SUCCESS) return .{};
    return parse(file_buf[0..n]);
}

/// Reads the colours by role from the EDN text: `:accent "#cba6f7"`.
pub fn parse(edn: []const u8) Colors {
    var c: Colors = .{};
    const color_at = std.mem.indexOf(u8, edn, ":color") orelse return c;
    const colors = edn[color_at..];
    inline for (.{ .{ "bg", "bg" }, .{ "outline", "outline" }, .{ "accent", "accent" }, .{ "current", "current" }, .{ "text-faint", "text_faint" } }) |kv| {
        if (hex(colors, ":" ++ kv[0] ++ " ")) |v| @field(c, kv[1]) = v;
    }
    if (std.mem.indexOf(u8, edn, ":card {:alpha ")) |i| {
        const s = edn[i + 15 ..];
        const end = std.mem.indexOfAny(u8, s, "} ") orelse s.len;
        c.card_alpha = std.fmt.parseFloat(f32, s[0..end]) catch c.card_alpha;
    }
    return c;
}

fn hex(edn: []const u8, key: []const u8) ?u32 {
    const i = std.mem.indexOf(u8, edn, key) orelse return null;
    const rest = edn[i + key.len ..];
    const q = std.mem.indexOf(u8, rest, "\"#") orelse return null;
    if (q > 4 or rest.len < q + 8) return null;
    return std.fmt.parseInt(u32, rest[q + 2 ..][0..6], 16) catch null;
}

test "colours by role from tokens.edn, defaults for the rest" {
    const c = parse(
        \\{:color {:bg "#101010"         ; base
        \\         :bg-deep "#000000"
        \\         :accent "#abcdef"
        \\         :text-faint "#6c7086"}
        \\ :glass {:card {:alpha 0.9}}}
    );
    try std.testing.expectEqual(@as(u32, 0x101010), c.bg);
    try std.testing.expectEqual(@as(u32, 0xabcdef), c.accent);
    try std.testing.expectEqual(@as(u32, 0x89b4fa), c.current);
    try std.testing.expectEqual(@as(f32, 0.9), c.card_alpha);
}
