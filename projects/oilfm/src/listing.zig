//! Directory listing, snapshot management, concealed `/<id> <name>` buffer line codec, and re-stat.
const std = @import("std");
const linux = std.os.linux;
const sys = @import("sys");
const session_core = @import("session_core_malm");

pub const SortMode = session_core.SortMode;

pub const Kind = enum(u8) {
    file,
    dir,
    symlink,
    other,
};

pub const Entry = struct {
    id: u64,
    dir: []const u8, // owned by DirSnapshot
    name: []u8,
    kind: Kind,
    size: u64,
    mtime_sec: i64,
    ino: u64,
    dev: u64,

    pub fn isDir(self: *const Entry) bool {
        return self.kind == .dir;
    }
};

pub const DirSnapshot = struct {
    dir: []u8,
    entries: std.ArrayList(Entry) = .empty,
    hidden: std.StringHashMapUnmanaged(void) = .empty,

    pub fn deinit(self: *DirSnapshot, alloc: std.mem.Allocator) void {
        for (self.entries.items) |e| alloc.free(e.name);
        self.entries.deinit(alloc);
        var it = self.hidden.keyIterator();
        while (it.next()) |k| alloc.free(k.*);
        self.hidden.deinit(alloc);
        alloc.free(self.dir);
    }
};

pub const Snapshot = struct {
    next_id: u64 = 1,
    dirs: std.StringHashMapUnmanaged(*DirSnapshot) = .empty,
    by_id: std.AutoHashMapUnmanaged(u64, EntryRef) = .empty,

    pub const EntryRef = struct {
        dir_snap: *DirSnapshot,
        idx: usize,
    };

    pub fn deinit(self: *Snapshot, alloc: std.mem.Allocator) void {
        var it = self.dirs.valueIterator();
        while (it.next()) |ds| {
            ds.*.deinit(alloc);
            alloc.destroy(ds.*);
        }
        self.dirs.deinit(alloc);
        self.by_id.deinit(alloc);
    }

    pub fn entry(self: *const Snapshot, id: u64) ?*const Entry {
        const ref = self.by_id.get(id) orelse return null;
        return &ref.dir_snap.entries.items[ref.idx];
    }

    pub fn readDir(
        self: *Snapshot,
        alloc: std.mem.Allocator,
        dir_path: []const u8,
        show_hidden: bool,
        sort_mode: SortMode,
    ) !*DirSnapshot {
        // Remove previous snapshot for this dir if re-reading.
        if (self.dirs.fetchRemove(dir_path)) |kv| {
            for (kv.value.entries.items) |e| _ = self.by_id.remove(e.id);
            kv.value.deinit(alloc);
            alloc.destroy(kv.value);
        }

        const ds = try alloc.create(DirSnapshot);
        errdefer alloc.destroy(ds);
        ds.* = .{ .dir = try alloc.dupe(u8, dir_path) };
        errdefer ds.deinit(alloc);

        const dir_fd = try sys.open(dir_path, .{ .ACCMODE = .RDONLY, .DIRECTORY = true, .CLOEXEC = true }, 0);
        defer sys.close(dir_fd);

        var dent_buf: [8192]u8 align(@alignOf(linux.dirent64)) = undefined;
        while (true) {
            const rc = linux.getdents64(dir_fd, &dent_buf, dent_buf.len);
            if (linux.errno(rc) != .SUCCESS) return error.InputOutput;
            if (rc == 0) break;
            var off: usize = 0;
            while (off < rc) {
                const d: *const linux.dirent64 = @ptrCast(@alignCast(&dent_buf[off]));
                const name_z: [*:0]const u8 = @ptrCast(&d.name);
                const name = std.mem.sliceTo(name_z, 0);
                off += d.reclen;
                if (std.mem.eql(u8, name, ".") or std.mem.eql(u8, name, "..")) continue;
                const is_hidden = name.len > 0 and name[0] == '.';
                if (is_hidden and !show_hidden) {
                    const dup = try alloc.dupe(u8, name);
                    try ds.hidden.put(alloc, dup, {});
                    continue;
                }
                const st = sys.fstatatZ(dir_fd, name_z, linux.AT.SYMLINK_NOFOLLOW) catch continue;
                const mode_type = st.mode & linux.S.IFMT;
                const kind: Kind = switch (mode_type) {
                    linux.S.IFDIR => .dir,
                    linux.S.IFREG => .file,
                    linux.S.IFLNK => .symlink,
                    else => .other,
                };
                const id = self.next_id;
                self.next_id += 1;
                try ds.entries.append(alloc, .{
                    .id = id,
                    .dir = ds.dir,
                    .name = try alloc.dupe(u8, name),
                    .kind = kind,
                    .size = @intCast(@max(st.size, 0)),
                    .mtime_sec = st.mtim.sec,
                    .ino = st.ino,
                    .dev = st.dev,
                });
            }
        }

        const SortCtx = struct {
            mode: SortMode,
            pub fn lessThan(ctx: @This(), a: Entry, b: Entry) bool {
                const ad = a.kind == .dir;
                const bd = b.kind == .dir;
                if (ad != bd) return ad;
                return switch (ctx.mode) {
                    .name => std.mem.order(u8, a.name, b.name) == .lt,
                    .mtime => if (a.mtime_sec != b.mtime_sec) a.mtime_sec > b.mtime_sec else std.mem.order(u8, a.name, b.name) == .lt,
                    .size => if (a.size != b.size) a.size > b.size else std.mem.order(u8, a.name, b.name) == .lt,
                };
            }
        };
        std.mem.sort(Entry, ds.entries.items, SortCtx{ .mode = sort_mode }, SortCtx.lessThan);

        try self.dirs.put(alloc, ds.dir, ds);
        for (ds.entries.items, 0..) |e, idx| {
            try self.by_id.put(alloc, e.id, .{ .dir_snap = ds, .idx = idx });
        }
        return ds;
    }

    /// Re-stat one entry to verify it hasn't changed on disk since snapshot.
    pub fn restatEntry(alloc: std.mem.Allocator, e: *const Entry) !bool {
        const full = try joinPath(alloc, e.dir, e.name);
        defer alloc.free(full);
        const st = sys.fstatat(linux.AT.FDCWD, full, linux.AT.SYMLINK_NOFOLLOW) catch return false;
        return st.ino == e.ino and st.dev == e.dev;
    }
};

pub fn joinPath(alloc: std.mem.Allocator, dir: []const u8, rel: []const u8) ![]u8 {
    if (std.mem.eql(u8, dir, "/")) {
        return std.fmt.allocPrint(alloc, "/{s}", .{rel});
    }
    const trimmed = std.mem.trimEnd(u8, dir, "/");
    return std.fmt.allocPrint(alloc, "{s}/{s}", .{ trimmed, rel });
}

/// Concealed buffer line representation: `/<id> <name>[/]` for known entries, `<name>[/]` for new ones.
pub const ParsedLine = struct {
    number: usize, // 1-based
    id: ?u64,
    name: []const u8, // slice into input line (without trailing '/')
    dir: bool,
};

/// Returns byte length of concealed `/<digits> ` prefix on a line, or 0 if none.
pub fn concealPrefixLen(line: []const u8) usize {
    if (line.len < 3 or line[0] != '/') return 0;
    var i: usize = 1;
    while (i < line.len and std.ascii.isDigit(line[i])) : (i += 1) {}
    if (i == 1 or i >= line.len or line[i] != ' ') return 0;
    return i + 1;
}

/// Parse one buffer line. Blank lines return null.
pub fn parseLine(line_no: usize, raw: []const u8) ?ParsedLine {
    const trimmed_end = std.mem.trimEnd(u8, raw, "\r");
    if (std.mem.trim(u8, trimmed_end, " \t").len == 0) return null;
    const pref = concealPrefixLen(trimmed_end);
    var id: ?u64 = null;
    var rest = trimmed_end;
    if (pref > 0) {
        id = std.fmt.parseInt(u64, trimmed_end[1 .. pref - 1], 10) catch null;
        rest = trimmed_end[pref..];
    }
    const is_dir = rest.len > 0 and rest[rest.len - 1] == '/';
    const name = if (is_dir) rest[0 .. rest.len - 1] else rest;
    return .{
        .number = line_no,
        .id = id,
        .name = name,
        .dir = is_dir,
    };
}

/// Format a directory snapshot into concealed oil.nvim buffer text (`/<id> <name>[/]\n`).
pub fn formatBuffer(alloc: std.mem.Allocator, ds: *const DirSnapshot) ![]u8 {
    var out: std.ArrayList(u8) = .empty;
    errdefer out.deinit(alloc);
    try out.ensureTotalCapacity(alloc, ds.entries.items.len * 32);
    var num_buf: [24]u8 = undefined;
    for (ds.entries.items) |e| {
        const id_s = std.fmt.bufPrint(&num_buf, "/{d} ", .{e.id}) catch unreachable;
        try out.appendSlice(alloc, id_s);
        try out.appendSlice(alloc, e.name);
        if (e.kind == .dir) try out.append(alloc, '/');
        try out.append(alloc, '\n');
    }
    return out.toOwnedSlice(alloc);
}
