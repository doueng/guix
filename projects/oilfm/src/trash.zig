//! Freedesktop Trash specification writer (~/.local/share/Trash/{files,info}).
const std = @import("std");
const linux = std.os.linux;
const sys = @import("sys");
const uri = @import("uri.zig");
const exec_mod = @import("exec.zig");
const listing = @import("listing.zig");

fn removeRecursive(alloc: std.mem.Allocator, path: []const u8) !void {
    const st = sys.fstatat(linux.AT.FDCWD, path, linux.AT.SYMLINK_NOFOLLOW) catch return;
    if ((st.mode & linux.S.IFMT) == linux.S.IFDIR) {
        const dfd = try sys.open(path, .{ .ACCMODE = .RDONLY, .DIRECTORY = true, .CLOEXEC = true }, 0);
        defer sys.close(dfd);
        var dent_buf: [8192]u8 align(@alignOf(linux.dirent64)) = undefined;
        while (true) {
            const rc = linux.getdents64(dfd, &dent_buf, dent_buf.len);
            if (linux.errno(rc) != .SUCCESS) return error.InputOutput;
            if (rc == 0) break;
            var off: usize = 0;
            while (off < rc) {
                const d: *const linux.dirent64 = @ptrCast(@alignCast(&dent_buf[off]));
                const name = std.mem.sliceTo(@as([*:0]const u8, @ptrCast(&d.name)), 0);
                off += d.reclen;
                if (std.mem.eql(u8, name, ".") or std.mem.eql(u8, name, "..")) continue;
                const child = try listing.joinPath(alloc, path, name);
                defer alloc.free(child);
                try removeRecursive(alloc, child);
            }
        }
        var z: [sys.max_path_bytes]u8 = undefined;
        if (path.len >= z.len) return error.NameTooLong;
        @memcpy(z[0..path.len], path);
        z[path.len] = 0;
        try sys.rmdirZ(@ptrCast(&z));
    } else {
        try sys.unlink(path);
    }
}

fn ensureDir(path: []const u8) void {
    var buf: [sys.max_path_bytes]u8 = undefined;
    if (path.len >= buf.len) return;
    @memcpy(buf[0..path.len], path);
    buf[path.len] = 0;
    sys.mkdirZ(@ptrCast(&buf), 0o700) catch {};
}

fn ensureParents(path: []const u8) void {
    var i: usize = 1;
    while (i < path.len) : (i += 1) {
        if (path[i] == '/') ensureDir(path[0..i]);
    }
    ensureDir(path);
}

fn trashRoot(alloc: std.mem.Allocator) ![]u8 {
    if (sys.getenv("XDG_DATA_HOME")) |xdg| {
        if (xdg.len > 0) return std.fmt.allocPrint(alloc, "{s}/Trash", .{xdg});
    }
    if (sys.getenv("HOME")) |home| {
        if (home.len > 0) return std.fmt.allocPrint(alloc, "{s}/.local/share/Trash", .{home});
    }
    return alloc.dupe(u8, "/tmp/oilfm-Trash");
}

/// Move `abs_path` into the user's freedesktop Trash (with collision-free name + .trashinfo).
pub fn moveToTrash(alloc: std.mem.Allocator, abs_path: []const u8) !void {
    const root = try trashRoot(alloc);
    defer alloc.free(root);
    const files_dir = try std.fmt.allocPrint(alloc, "{s}/files", .{root});
    defer alloc.free(files_dir);
    const info_dir = try std.fmt.allocPrint(alloc, "{s}/info", .{root});
    defer alloc.free(info_dir);
    ensureParents(files_dir);
    ensureParents(info_dir);

    const base = std.fs.path.basename(abs_path);
    var attempt: u32 = 0;
    while (attempt < 1000) : (attempt += 1) {
        const candidate = if (attempt == 0)
            try alloc.dupe(u8, base)
        else
            try std.fmt.allocPrint(alloc, "{s}.{d}", .{ base, attempt });
        defer alloc.free(candidate);

        const info_path = try std.fmt.allocPrint(alloc, "{s}/{s}.trashinfo", .{ info_dir, candidate });
        defer alloc.free(info_path);
        const dst_path = try std.fmt.allocPrint(alloc, "{s}/{s}", .{ files_dir, candidate });
        defer alloc.free(dst_path);

        // Atomically claim the .trashinfo slot with O_CREAT | O_EXCL.
        const fd = sys.open(info_path, .{
            .ACCMODE = .WRONLY,
            .CREAT = true,
            .EXCL = true,
            .CLOEXEC = true,
        }, 0o600) catch |e| switch (e) {
            error.PathAlreadyExists => continue,
            else => return e,
        };
        defer sys.close(fd);

        const encoded_uri = try uri.encodeFileUri(alloc, abs_path);
        defer alloc.free(encoded_uri);
        const rel_encoded = encoded_uri["file://".len..];
        const ts = sys.timestamp();
        const info_txt = try std.fmt.allocPrint(
            alloc,
            "[Trash Info]\nPath={s}\nDeletionDate=1970-01-01T00:00:00\n# Epoch={d}\n",
            .{ rel_encoded, ts },
        );
        defer alloc.free(info_txt);
        _ = try sys.write(fd, info_txt);

        var old_z: [sys.max_path_bytes]u8 = undefined;
        var new_z: [sys.max_path_bytes]u8 = undefined;
        if (abs_path.len >= old_z.len or dst_path.len >= new_z.len) return error.NameTooLong;
        @memcpy(old_z[0..abs_path.len], abs_path);
        old_z[abs_path.len] = 0;
        @memcpy(new_z[0..dst_path.len], dst_path);
        new_z[dst_path.len] = 0;

        sys.renameZ(@ptrCast(&old_z), @ptrCast(&new_z)) catch |e| switch (e) {
            error.NotSameFileSystem => {
                exec_mod.copyRecursive(alloc, abs_path, dst_path) catch |ce| {
                    sys.unlink(info_path) catch {};
                    return ce;
                };
                try removeRecursive(alloc, abs_path);
            },
            else => {
                sys.unlink(info_path) catch {};
                return e;
            },
        };
        return;
    }
    return error.PathAlreadyExists;
}
