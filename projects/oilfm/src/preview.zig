//! File preview loader for the right-hand preview pane (text snippet, directory listing, binary/image info).
const std = @import("std");
const linux = std.os.linux;
const sys = @import("sys");
const listing = @import("listing.zig");

pub const PreviewKind = enum {
    empty,
    text,
    dir,
    image_info,
    binary,
    err,
};

pub const Preview = struct {
    kind: PreviewKind = .empty,
    lines: std.ArrayList([]u8) = .empty,
    path: ?[]u8 = null,

    pub fn deinit(self: *Preview, alloc: std.mem.Allocator) void {
        for (self.lines.items) |l| alloc.free(l);
        self.lines.deinit(alloc);
        if (self.path) |p| alloc.free(p);
        self.* = .{};
    }

    pub fn load(self: *Preview, alloc: std.mem.Allocator, abs_path: []const u8, max_lines: usize) !void {
        if (self.path) |p| {
            if (std.mem.eql(u8, p, abs_path)) return;
        }
        self.deinit(alloc);
        self.path = try alloc.dupe(u8, abs_path);

        const st = sys.fstatat(linux.AT.FDCWD, abs_path, 0) catch {
            self.kind = .err;
            try self.lines.append(alloc, try alloc.dupe(u8, "(unreadable)"));
            return;
        };
        const ft = st.mode & linux.S.IFMT;
        if (ft == linux.S.IFDIR) {
            self.kind = .dir;
            const dfd = sys.open(abs_path, .{ .ACCMODE = .RDONLY, .DIRECTORY = true, .CLOEXEC = true }, 0) catch return;
            defer sys.close(dfd);
            var dent_buf: [4096]u8 align(@alignOf(linux.dirent64)) = undefined;
            outer: while (true) {
                const rc = linux.getdents64(dfd, &dent_buf, dent_buf.len);
                if (linux.errno(rc) != .SUCCESS or rc == 0) break;
                var off: usize = 0;
                while (off < rc) {
                    const d: *const linux.dirent64 = @ptrCast(@alignCast(&dent_buf[off]));
                    const name = std.mem.sliceTo(@as([*:0]const u8, @ptrCast(&d.name)), 0);
                    off += d.reclen;
                    if (std.mem.eql(u8, name, ".") or std.mem.eql(u8, name, "..")) continue;
                    const suffix: []const u8 = if (d.type == linux.DT.DIR) "/" else "";
                    try self.lines.append(alloc, try std.fmt.allocPrint(alloc, "{s}{s}", .{ name, suffix }));
                    if (self.lines.items.len >= max_lines) break :outer;
                }
            }
            return;
        }

        const ext = std.fs.path.extension(abs_path);
        const is_img = std.ascii.eqlIgnoreCase(ext, ".png") or std.ascii.eqlIgnoreCase(ext, ".jpg") or
            std.ascii.eqlIgnoreCase(ext, ".jpeg") or std.ascii.eqlIgnoreCase(ext, ".webp");
        if (is_img) {
            self.kind = .image_info;
            try self.lines.append(alloc, try std.fmt.allocPrint(alloc, "Image: {s}", .{std.fs.path.basename(abs_path)}));
            try self.lines.append(alloc, try std.fmt.allocPrint(alloc, "Size:  {d} bytes", .{st.size}));
            return;
        }

        const fd = sys.open(abs_path, .{ .ACCMODE = .RDONLY, .CLOEXEC = true }, 0) catch {
            self.kind = .err;
            return;
        };
        defer sys.close(fd);
        var buf: [8192]u8 = undefined;
        const n = sys.read(fd, &buf) catch 0;
        const sample = buf[0..n];
        if (std.mem.indexOfScalar(u8, sample, 0) != null) {
            self.kind = .binary;
            try self.lines.append(alloc, try std.fmt.allocPrint(alloc, "Binary file ({d} bytes)", .{st.size}));
            return;
        }
        self.kind = .text;
        var it = std.mem.splitScalar(u8, sample, '\n');
        while (it.next()) |ln| {
            const clean = std.mem.trimEnd(u8, ln, "\r");
            try self.lines.append(alloc, try alloc.dupe(u8, clean));
            if (self.lines.items.len >= max_lines) break;
        }
    }
};
