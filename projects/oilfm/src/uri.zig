//! RFC 8089 file:// URI and text/uri-list codec for Wayland drag-and-drop.
const std = @import("std");

fn hexDigit(v: u8) u8 {
    return if (v < 10) '0' + v else 'A' + (v - 10);
}

fn fromHex(c: u8) ?u8 {
    if (c >= '0' and c <= '9') return c - '0';
    if (c >= 'a' and c <= 'f') return c - 'a' + 10;
    if (c >= 'A' and c <= 'F') return c - 'A' + 10;
    return null;
}

fn isUnreserved(b: u8) bool {
    return std.ascii.isAlphanumeric(b) or b == '-' or b == '_' or b == '.' or b == '~' or b == '/';
}

/// Encode an absolute filesystem path as a `file://` URI.
pub fn encodeFileUri(alloc: std.mem.Allocator, path: []const u8) ![]u8 {
    var out: std.ArrayList(u8) = .empty;
    errdefer out.deinit(alloc);
    try out.appendSlice(alloc, "file://");
    for (path) |b| {
        if (isUnreserved(b)) {
            try out.append(alloc, b);
        } else {
            try out.append(alloc, '%');
            try out.append(alloc, hexDigit(b >> 4));
            try out.append(alloc, hexDigit(b & 0x0F));
        }
    }
    return out.toOwnedSlice(alloc);
}

/// Format a slice of absolute paths as a `text/uri-list` payload (`\r\n` separated).
pub fn formatUriList(alloc: std.mem.Allocator, paths: []const []const u8) ![]u8 {
    var out: std.ArrayList(u8) = .empty;
    errdefer out.deinit(alloc);
    for (paths) |p| {
        const u = try encodeFileUri(alloc, p);
        defer alloc.free(u);
        try out.appendSlice(alloc, u);
        try out.appendSlice(alloc, "\r\n");
    }
    return out.toOwnedSlice(alloc);
}

/// Decode one `file://` URI into an absolute path. Returns null for non-file URIs or malformed escapes.
pub fn decodeFileUri(alloc: std.mem.Allocator, raw: []const u8) !?[]u8 {
    const trimmed = std.mem.trim(u8, raw, " \t\r\n");
    if (!std.mem.startsWith(u8, trimmed, "file://")) return null;
    var rest = trimmed["file://".len..];
    if (std.mem.startsWith(u8, rest, "localhost/")) {
        rest = rest["localhost".len..];
    }
    if (rest.len == 0 or rest[0] != '/') return null;

    var out: std.ArrayList(u8) = .empty;
    defer out.deinit(alloc);
    var i: usize = 0;
    while (i < rest.len) {
        if (rest[i] == '%') {
            if (i + 2 >= rest.len) return null;
            const hi = fromHex(rest[i + 1]) orelse return null;
            const lo = fromHex(rest[i + 2]) orelse return null;
            const b = (hi << 4) | lo;
            if (b == 0) return null; // NUL byte forbidden in paths
            try out.append(alloc, b);
            i += 3;
        } else {
            if (rest[i] == 0) return null;
            try out.append(alloc, rest[i]);
            i += 1;
        }
    }
    return try out.toOwnedSlice(alloc);
}

/// Parse a `text/uri-list` payload into owned absolute local paths (skipping `#` comments and non-file URIs).
pub fn parseUriList(alloc: std.mem.Allocator, data: []const u8) !std.ArrayList([]u8) {
    var paths: std.ArrayList([]u8) = .empty;
    errdefer {
        for (paths.items) |p| alloc.free(p);
        paths.deinit(alloc);
    }
    var it = std.mem.splitScalar(u8, data, '\n');
    while (it.next()) |line| {
        const t = std.mem.trim(u8, line, " \t\r");
        if (t.len == 0 or t[0] == '#') continue;
        if (try decodeFileUri(alloc, t)) |p| {
            try paths.append(alloc, p);
        }
    }
    return paths;
}
