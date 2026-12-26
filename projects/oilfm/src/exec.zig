//! Plan executor: re-stat verification, Trash deletes, two-phase cycle-safe moves, recursive copy, and creates.
const std = @import("std");
const linux = std.os.linux;
const sys = @import("sys");
const listing = @import("listing.zig");
const plan_mod = @import("plan.zig");
const plan_core = @import("plan_core_malm");
const trash = @import("trash.zig");

fn toZ(path: []const u8, buf: *[sys.max_path_bytes]u8) ![*:0]const u8 {
    if (path.len >= buf.len) return error.NameTooLong;
    @memcpy(buf[0..path.len], path);
    buf[path.len] = 0;
    return @ptrCast(buf);
}

fn mkdirAll(path: []const u8) !void {
    var buf: [sys.max_path_bytes]u8 = undefined;
    var i: usize = 1;
    while (i <= path.len) : (i += 1) {
        if (i == path.len or path[i] == '/') {
            const sub = path[0..i];
            if (sub.len == 0) continue;
            const z = try toZ(sub, &buf);
            sys.mkdirZ(z, 0o755) catch |e| switch (e) {
                error.PathAlreadyExists => {},
                else => return e,
            };
        }
    }
}

fn copyFile(src: []const u8, dst: []const u8) !void {
    if (std.fs.path.dirname(dst)) |parent| try mkdirAll(parent);
    const in_fd = try sys.open(src, .{ .ACCMODE = .RDONLY, .CLOEXEC = true }, 0);
    defer sys.close(in_fd);
    const st = try sys.fstat(in_fd);
    const mode: sys.mode_t = @intCast(st.mode & 0o777);
    const out_fd = try sys.open(dst, .{ .ACCMODE = .WRONLY, .CREAT = true, .TRUNC = true, .CLOEXEC = true }, mode);
    defer sys.close(out_fd);

    var buf: [32768]u8 = undefined;
    while (true) {
        const n = try sys.read(in_fd, &buf);
        if (n == 0) break;
        var off: usize = 0;
        while (off < n) {
            off += try sys.write(out_fd, buf[off..n]);
        }
    }
}

pub fn copyRecursive(alloc: std.mem.Allocator, src: []const u8, dst: []const u8) !void {
    const st = try sys.fstatat(linux.AT.FDCWD, src, linux.AT.SYMLINK_NOFOLLOW);
    const ft = st.mode & linux.S.IFMT;
    if (ft == linux.S.IFDIR) {
        try mkdirAll(dst);
        const dir_fd = try sys.open(src, .{ .ACCMODE = .RDONLY, .DIRECTORY = true, .CLOEXEC = true }, 0);
        defer sys.close(dir_fd);
        var dent_buf: [8192]u8 align(@alignOf(linux.dirent64)) = undefined;
        while (true) {
            const rc = linux.getdents64(dir_fd, &dent_buf, dent_buf.len);
            if (linux.errno(rc) != .SUCCESS) return error.InputOutput;
            if (rc == 0) break;
            var off: usize = 0;
            while (off < rc) {
                const d: *const linux.dirent64 = @ptrCast(@alignCast(&dent_buf[off]));
                const name = std.mem.sliceTo(@as([*:0]const u8, @ptrCast(&d.name)), 0);
                off += d.reclen;
                if (std.mem.eql(u8, name, ".") or std.mem.eql(u8, name, "..")) continue;
                const s_child = try listing.joinPath(alloc, src, name);
                defer alloc.free(s_child);
                const d_child = try listing.joinPath(alloc, dst, name);
                defer alloc.free(d_child);
                try copyRecursive(alloc, s_child, d_child);
            }
        }
    } else if (ft == linux.S.IFLNK) {
        var link_buf: [sys.max_path_bytes]u8 = undefined;
        var src_z: [sys.max_path_bytes]u8 = undefined;
        const target = try sys.readlinkZ(try toZ(src, &src_z), &link_buf);
        var t_z: [sys.max_path_bytes]u8 = undefined;
        var d_z: [sys.max_path_bytes]u8 = undefined;
        try sys.symlinkZ(try toZ(target, &t_z), try toZ(dst, &d_z));
    } else {
        try copyFile(src, dst);
    }
}

/// Execute a confirmed plan. Enforces Malm `can_apply_plan` and `delete_allowed` gates.
pub fn executePlan(
    alloc: std.mem.Allocator,
    snap: ?*const listing.Snapshot,
    result: *const plan_mod.PlanResult,
    confirmed: bool,
) !void {
    // 1. Re-stat all snapshot entries referenced by deletes/moves/copies.
    var restat_ok = true;
    if (snap) |s| {
        for (result.ops.items) |op| {
            if (op.id != 0) {
                const e = s.entry(op.id) orelse {
                    restat_ok = false;
                    break;
                };
                if (!(try listing.Snapshot.restatEntry(alloc, e))) {
                    restat_ok = false;
                    break;
                }
            }
        }
    }

    if (!plan_core.can_apply_plan(
        @intCast(result.errors.items.len),
        @intCast(result.ops.items.len),
        confirmed,
        restat_ok,
    )) {
        return if (!restat_ok) error.StaleSnapshot else error.PlanRefused;
    }

    // 2. Deletes -> freedesktop Trash.
    for (result.ops.items) |op| {
        if (op.kind != .delete) continue;
        const in_snap = if (snap) |s| s.entry(op.id) != null else false;
        if (!plan_core.delete_allowed(in_snap, confirmed)) return error.DeleteNotAllowed;
        try trash.moveToTrash(alloc, op.path.?);
    }

    // 3. Two-phase moves (handles rename swaps/cycles a <-> b safely).
    const TempMove = struct { tmp: []u8, to: []const u8 };
    var temps: std.ArrayList(TempMove) = .empty;
    defer {
        for (temps.items) |tm| alloc.free(tm.tmp);
        temps.deinit(alloc);
    }
    var seq: u64 = 0;
    const pid: u64 = @intCast(@max(linux.getpid(), 1));
    for (result.ops.items) |op| {
        if (op.kind != .move) continue;
        const from = op.from.?;
        const to = op.to.?;
        const parent = std.fs.path.dirname(from) orelse "/";
        seq += 1;
        const tmp = try std.fmt.allocPrint(alloc, "{s}/.oilfm-tmp-{d}-{d}", .{ parent, pid, seq });
        var old_z: [sys.max_path_bytes]u8 = undefined;
        var tmp_z: [sys.max_path_bytes]u8 = undefined;
        try sys.renameZ(try toZ(from, &old_z), try toZ(tmp, &tmp_z));
        try temps.append(alloc, .{ .tmp = tmp, .to = to });
    }
    for (temps.items) |tm| {
        if (std.fs.path.dirname(tm.to)) |p| try mkdirAll(p);
        var tmp_z: [sys.max_path_bytes]u8 = undefined;
        var to_z: [sys.max_path_bytes]u8 = undefined;
        try sys.renameZ(try toZ(tm.tmp, &tmp_z), try toZ(tm.to, &to_z));
    }

    // 4. Copies.
    for (result.ops.items) |op| {
        if (op.kind != .copy) continue;
        try copyRecursive(alloc, op.from.?, op.to.?);
    }

    // 5. Creates (dirs, empty files, dropped image blobs).
    for (result.ops.items) |op| {
        switch (op.kind) {
            .create_dir => try mkdirAll(op.path.?),
            .create_file => {
                if (std.fs.path.dirname(op.path.?)) |p| try mkdirAll(p);
                const fd = try sys.open(op.path.?, .{ .ACCMODE = .WRONLY, .CREAT = true, .EXCL = true, .CLOEXEC = true }, 0o644);
                sys.close(fd);
            },
            .create_blob => {
                if (std.fs.path.dirname(op.path.?)) |p| try mkdirAll(p);
                const fd = try sys.open(op.path.?, .{ .ACCMODE = .WRONLY, .CREAT = true, .TRUNC = true, .CLOEXEC = true }, 0o644);
                defer sys.close(fd);
                if (op.blob) |b| {
                    var off: usize = 0;
                    while (off < b.len) off += try sys.write(fd, b[off..]);
                }
            },
            else => {},
        }
    }
}
