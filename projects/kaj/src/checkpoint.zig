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
    if (path.len == 0 or path.len >= z.len) return;
    @memcpy(z[0..path.len], path);
    // Recursive mkdir -p for parent directories (e.g. ~/.local/state/kaj)
    var i: usize = 1;
    while (i < path.len) : (i += 1) {
        if (z[i] == '/') {
            z[i] = 0;
            _ = linux.mkdir(@ptrCast(&z), 0o700);
            z[i] = '/';
        }
    }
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

pub fn writeJsonEscaped(w: *BufWriter, s: []const u8) !void {
    for (s) |ch| {
        switch (ch) {
            '"' => try w.writeAll("\\\""),
            '\\' => try w.writeAll("\\\\"),
            '\n' => try w.writeAll("\\n"),
            '\r' => try w.writeAll("\\r"),
            '\t' => try w.writeAll("\\t"),
            else => {
                if (ch >= 0x20) try w.writeByte(ch);
            },
        }
    }
}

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

pub const RestoredPane = struct {
    title_buf: [128]u8 = @splat(0),
    title_len: usize = 0,
    cwd_buf: [512]u8 = @splat(0),
    cwd_len: usize = 0,
    argv0_buf: [128]u8 = @splat(0),
    argv0_len: usize = 0,
    arg1_buf: [256]u8 = @splat(0),
    arg1_len: usize = 0,
    arg2_buf: [256]u8 = @splat(0),
    arg2_len: usize = 0,
    values_path_buf: [512]u8 = @splat(0),
    values_path_len: usize = 0,

    pub fn title(self: *const RestoredPane) []const u8 {
        return self.title_buf[0..self.title_len];
    }
    pub fn cwd(self: *const RestoredPane) []const u8 {
        return self.cwd_buf[0..self.cwd_len];
    }
    pub fn argv0(self: *const RestoredPane) []const u8 {
        return self.argv0_buf[0..self.argv0_len];
    }
    pub fn arg1(self: *const RestoredPane) []const u8 {
        return self.arg1_buf[0..self.arg1_len];
    }
    pub fn arg2(self: *const RestoredPane) []const u8 {
        return self.arg2_buf[0..self.arg2_len];
    }
    pub fn valuesPath(self: *const RestoredPane) []const u8 {
        return self.values_path_buf[0..self.values_path_len];
    }
};

pub const ParsedCheckpoint = struct {
    active: usize = 0,
    count: usize = 0,
};

fn readEdnQuoted(src: []const u8, pos: *usize, out: []u8) ?usize {
    while (pos.* < src.len and (src[pos.*] == ' ' or src[pos.*] == '\t' or src[pos.*] == '\n' or src[pos.*] == '\r')) : (pos.* += 1) {}
    if (pos.* >= src.len or src[pos.*] != '"') return null;
    pos.* += 1;
    var n: usize = 0;
    while (pos.* < src.len) : (pos.* += 1) {
        const ch = src[pos.*];
        if (ch == '"') {
            pos.* += 1;
            return n;
        }
        if (ch == '\\' and pos.* + 1 < src.len) {
            pos.* += 1;
            const esc: u8 = switch (src[pos.*]) {
                'n' => '\n',
                'r' => '\r',
                't' => '\t',
                else => src[pos.*],
            };
            if (n < out.len) {
                out[n] = esc;
                n += 1;
            }
        } else if (n < out.len) {
            out[n] = ch;
            n += 1;
        }
    }
    return null;
}

/// Parse EDN checkpoint produced by `formatCheckpointEdn` back into `out`.
pub fn parseCheckpointEdn(src: []const u8, out: []RestoredPane) ParsedCheckpoint {
    var res: ParsedCheckpoint = .{};
    if (std.mem.indexOf(u8, src, ":active ")) |ai| {
        var p = ai + ":active ".len;
        const start = p;
        while (p < src.len and src[p] >= '0' and src[p] <= '9') : (p += 1) {}
        if (p > start) res.active = std.fmt.parseInt(usize, src[start..p], 10) catch 0;
    }
    const panes_idx = std.mem.indexOf(u8, src, ":panes [") orelse return res;
    var pos = panes_idx + ":panes [".len;
    while (pos < src.len and res.count < out.len) {
        while (pos < src.len and src[pos] != '{' and src[pos] != ']') : (pos += 1) {}
        if (pos >= src.len or src[pos] == ']') break;
        pos += 1;
        var item: RestoredPane = .{};
        while (pos < src.len and src[pos] != '}') {
            while (pos < src.len and (src[pos] == ' ' or src[pos] == ',' or src[pos] == '\n' or src[pos] == '\r' or src[pos] == '\t')) : (pos += 1) {}
            if (pos >= src.len or src[pos] == '}') break;
            if (std.mem.startsWith(u8, src[pos..], ":title ")) {
                pos += ":title ".len;
                item.title_len = readEdnQuoted(src, &pos, &item.title_buf) orelse 0;
            } else if (std.mem.startsWith(u8, src[pos..], ":cwd ")) {
                pos += ":cwd ".len;
                item.cwd_len = readEdnQuoted(src, &pos, &item.cwd_buf) orelse 0;
            } else if (std.mem.startsWith(u8, src[pos..], ":values-path ")) {
                pos += ":values-path ".len;
                item.values_path_len = readEdnQuoted(src, &pos, &item.values_path_buf) orelse 0;
            } else if (std.mem.startsWith(u8, src[pos..], ":argv [")) {
                pos += ":argv [".len;
                var ai: usize = 0;
                while (pos < src.len and src[pos] != ']') {
                    while (pos < src.len and (src[pos] == ' ' or src[pos] == ',')) : (pos += 1) {}
                    if (pos >= src.len or src[pos] == ']') break;
                    if (ai == 0) {
                        item.argv0_len = readEdnQuoted(src, &pos, &item.argv0_buf) orelse break;
                    } else if (ai == 1) {
                        item.arg1_len = readEdnQuoted(src, &pos, &item.arg1_buf) orelse break;
                    } else if (ai == 2) {
                        item.arg2_len = readEdnQuoted(src, &pos, &item.arg2_buf) orelse break;
                    } else {
                        var skip_buf: [64]u8 = undefined;
                        _ = readEdnQuoted(src, &pos, &skip_buf) orelse break;
                    }
                    ai += 1;
                }
                if (pos < src.len and src[pos] == ']') pos += 1;
            } else {
                // Skip unknown key/value token
                if (src[pos] == '"') {
                    var skip_buf: [64]u8 = undefined;
                    _ = readEdnQuoted(src, &pos, &skip_buf) orelse {
                        pos += 1;
                    };
                } else {
                    pos += 1;
                }
            }
        }
        if (pos < src.len and src[pos] == '}') pos += 1;
        out[res.count] = item;
        res.count += 1;
    }
    return res;
}

pub fn readFileToBuf(path: []const u8, out: []u8) ?[]const u8 {
    var z: [512]u8 = @splat(0);
    if (path.len >= z.len) return null;
    @memcpy(z[0..path.len], path);
    const fd_rc = linux.openat(linux.AT.FDCWD, @ptrCast(&z), .{ .ACCMODE = .RDONLY, .CLOEXEC = true }, 0);
    if (@as(isize, @bitCast(fd_rc)) < 0) return null;
    const fd: i32 = @intCast(fd_rc);
    defer _ = linux.close(fd);
    var total: usize = 0;
    while (total < out.len) {
        const rrc = linux.read(fd, out[total..].ptr, out.len - total);
        const s: isize = @bitCast(rrc);
        if (s <= 0) break;
        total += @intCast(s);
    }
    return out[0..total];
}
