//! Atomic checkpoint persistence for kaj (~/.local/state/kaj/checkpoint.edn
//! and ~/.local/state/kaj/values/<pane-id>.edn, mode 0600, fsync + rename).
const std = @import("std");
const linux = std.os.linux;

pub const PaneCheckpoint = struct {
    pane_id: u32 = 0,
    title: []const u8 = "",
    cwd: []const u8 = "",
    argv0: []const u8 = "",
    arg1: []const u8 = "",
    arg2: []const u8 = "",
    values_path: []const u8 = "",
};

/// Atomically write `bytes` to `path` with mode 0600 using tmp + fsync + rename.
pub fn writeFileAtomic0600(path: []const u8, bytes: []const u8) !void {
    var tmp_buf: [512]u8 = @splat(0);
    var path_z: [512]u8 = @splat(0);
    if (path.len + 5 >= tmp_buf.len) return error.PathTooLong;
    @memcpy(path_z[0..path.len], path);
    const tmp = try std.fmt.bufPrint(&tmp_buf, "{s}.tmp", .{path});
    tmp_buf[tmp.len] = 0;

    const fd_rc = linux.open(@ptrCast(&tmp_buf), .{ .ACCMODE = .WRONLY, .CREAT = true, .TRUNC = true, .CLOEXEC = true }, 0o600);
    if (@as(isize, @bitCast(fd_rc)) < 0) return error.OpenFailed;
    const fd: i32 = @intCast(fd_rc);
    errdefer {
        _ = linux.close(fd);
        _ = linux.unlink(@ptrCast(&tmp_buf));
    }

    var written: usize = 0;
    while (written < bytes.len) {
        const wrc = linux.write(fd, bytes[written..].ptr, bytes.len - written);
        if (@as(isize, @bitCast(wrc)) < 0) {
            if (linux.errno(wrc) == .INTR) continue;
            return error.WriteFailed;
        }
        written += wrc;
    }
    _ = linux.fsync(fd);
    _ = linux.close(fd);

    const ren_rc = linux.rename(@ptrCast(&tmp_buf), @ptrCast(&path_z));
    if (@as(isize, @bitCast(ren_rc)) < 0) return error.RenameFailed;
}

pub fn ensureDir0700(path: []const u8) void {
    var z: [512]u8 = @splat(0);
    if (path.len >= z.len) return;
    @memcpy(z[0..path.len], path);
    _ = linux.mkdir(@ptrCast(&z), 0o700);
}

pub const BufWriter = struct {
    buf: []u8,
    pos: usize = 0,

    pub fn writeAll(self: *BufWriter, s: []const u8) error{NoSpaceLeft}!void {
        if (self.pos + s.len > self.buf.len) return error.NoSpaceLeft;
        @memcpy(self.buf[self.pos .. self.pos + s.len], s);
        self.pos += s.len;
    }

    pub fn writeByte(self: *BufWriter, b: u8) error{NoSpaceLeft}!void {
        if (self.pos + 1 > self.buf.len) return error.NoSpaceLeft;
        self.buf[self.pos] = b;
        self.pos += 1;
    }

    pub fn print(self: *BufWriter, comptime fmt: []const u8, args: anytype) error{NoSpaceLeft}!void {
        const s = std.fmt.bufPrint(self.buf[self.pos..], fmt, args) catch return error.NoSpaceLeft;
        self.pos += s.len;
    }

    pub fn written(self: *const BufWriter) []const u8 {
        return self.buf[0..self.pos];
    }
};

pub fn writeEscapedEdnString(w: *BufWriter, s: []const u8) !void {
    try w.writeByte('"');
    for (s) |ch| {
        switch (ch) {
            '"' => try w.writeAll("\\\""),
            '\\' => try w.writeAll("\\\\"),
            '\n' => try w.writeAll("\\n"),
            '\r' => try w.writeAll("\\r"),
            else => try w.writeByte(ch),
        }
    }
    try w.writeByte('"');
}

/// Format a deterministic EDN checkpoint for the active tab strip and panes.
pub fn formatCheckpointEdn(active_idx: usize, panes: []const PaneCheckpoint, out: []u8) ![]const u8 {
    var w: BufWriter = .{ .buf = out };
    try w.print("{{:version 1 :active {d} :panes [", .{active_idx});
    for (panes, 0..) |p, i| {
        if (i > 0) try w.writeByte(' ');
        try w.print("{{:id {d} :title ", .{p.pane_id});
        try writeEscapedEdnString(&w, p.title);
        try w.writeAll(" :cwd ");
        try writeEscapedEdnString(&w, p.cwd);
        try w.writeAll(" :argv [");
        if (p.argv0.len > 0) {
            try writeEscapedEdnString(&w, p.argv0);
            if (p.arg1.len > 0) {
                try w.writeByte(' ');
                try writeEscapedEdnString(&w, p.arg1);
            }
            if (p.arg2.len > 0) {
                try w.writeByte(' ');
                try writeEscapedEdnString(&w, p.arg2);
            }
        }
        try w.writeAll("]");
        if (p.values_path.len > 0) {
            try w.writeAll(" :values-path ");
            try writeEscapedEdnString(&w, p.values_path);
        }
        try w.writeByte('}');
    }
    try w.writeAll("]}\n");
    return w.written();
}
