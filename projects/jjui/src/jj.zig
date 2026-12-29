//! Subprocess execution and exact `jj` CLI command builders.
const std = @import("std");
const linux = std.os.linux;
const sys = @import("sys");

pub const JJUIPrefix = "_PREFIX:";

pub const CmdResult = struct {
    exit_code: i32,
    stdout: []u8,
    stderr: []u8,

    pub fn ok(self: CmdResult) bool {
        return self.exit_code == 0;
    }

    pub fn deinit(self: CmdResult, alloc: std.mem.Allocator) void {
        alloc.free(self.stdout);
        alloc.free(self.stderr);
    }
};

pub const Runner = struct {
    alloc: std.mem.Allocator,
    cwd: []u8,

    pub fn init(alloc: std.mem.Allocator, cwd: []const u8) !Runner {
        return .{
            .alloc = alloc,
            .cwd = try alloc.dupe(u8, cwd),
        };
    }

    pub fn deinit(self: *Runner) void {
        self.alloc.free(self.cwd);
    }

    pub fn setCwd(self: *Runner, new_cwd: []const u8) !void {
        const dup = try self.alloc.dupe(u8, new_cwd);
        self.alloc.free(self.cwd);
        self.cwd = dup;
    }

    pub fn runJj(self: *const Runner, args: []const []const u8) !CmdResult {
        return self.runProgram("jj", args, null, null);
    }

    pub fn runJjStdin(self: *const Runner, args: []const []const u8, stdin_data: []const u8) !CmdResult {
        return self.runProgram("jj", args, stdin_data, null);
    }

    pub fn runJjEnv(self: *const Runner, args: []const []const u8, extra_env: ?[]const [*:0]const u8) !CmdResult {
        return self.runProgram("jj", args, null, extra_env);
    }

    pub fn runProgram(
        self: *const Runner,
        program: []const u8,
        args: []const []const u8,
        stdin_data: ?[]const u8,
        extra_env: ?[]const [*:0]const u8,
    ) !CmdResult {
        var exe_buf: [sys.max_path_bytes]u8 = undefined;
        const exe_z = resolveExe(program, &exe_buf) orelse return .{
            .exit_code = 127,
            .stdout = try self.alloc.dupe(u8, ""),
            .stderr = try std.fmt.allocPrint(self.alloc, "{s}: command not found", .{program}),
        };

        const out_pipe = try sys.pipe2(.{ .CLOEXEC = true });
        errdefer {
            sys.close(out_pipe[0]);
            sys.close(out_pipe[1]);
        }
        const err_pipe = try sys.pipe2(.{ .CLOEXEC = true });
        errdefer {
            sys.close(err_pipe[0]);
            sys.close(err_pipe[1]);
        }
        var in_pipe: ?[2]sys.fd_t = null;
        if (stdin_data != null) {
            in_pipe = try sys.pipe2(.{ .CLOEXEC = true });
        }
        errdefer if (in_pipe) |p| {
            sys.close(p[0]);
            sys.close(p[1]);
        };

        // Prepare null-terminated argv in parent before fork.
        var argv_buf = try self.alloc.alloc(?[*:0]const u8, args.len + 2);
        defer self.alloc.free(argv_buf);
        var owned_z = try self.alloc.alloc([:0]u8, args.len);
        defer {
            for (owned_z) |s| self.alloc.free(s);
            self.alloc.free(owned_z);
        }
        argv_buf[0] = exe_z;
        for (args, 0..) |a, i| {
            owned_z[i] = try dupeZ(self.alloc, a);
            argv_buf[i + 1] = owned_z[i].ptr;
        }
        argv_buf[args.len + 1] = null;

        const cwd_z = try dupeZ(self.alloc, self.cwd);
        defer self.alloc.free(cwd_z);

        // Optional merged envp.
        var env_list: std.ArrayList(?[*:0]const u8) = .empty;
        defer env_list.deinit(self.alloc);
        const envp: [*:null]const ?[*:0]const u8 = blk: {
            if (extra_env) |extras| {
                const base = sys.environZ();
                var idx: usize = 0;
                while (base[idx]) |e| : (idx += 1) {
                    try env_list.append(self.alloc, e);
                }
                for (extras) |e| try env_list.append(self.alloc, e);
                try env_list.append(self.alloc, null);
                break :blk @ptrCast(env_list.items.ptr);
            }
            break :blk sys.environZ();
        };

        const pid = try sys.fork();
        if (pid == 0) {
            // Child process.
            if (in_pipe) |ip| {
                sys.close(ip[1]);
                sys.dup2(ip[0], 0) catch sys.exit(126);
                sys.close(ip[0]);
            } else {
                const devnull = sys.open("/dev/null", .{ .ACCMODE = .RDONLY }, 0) catch -1;
                if (devnull >= 0) {
                    sys.dup2(devnull, 0) catch {};
                    sys.close(devnull);
                }
            }
            sys.close(out_pipe[0]);
            sys.close(err_pipe[0]);
            sys.dup2(out_pipe[1], 1) catch sys.exit(126);
            sys.dup2(err_pipe[1], 2) catch sys.exit(126);
            sys.close(out_pipe[1]);
            sys.close(err_pipe[1]);

            _ = linux.chdir(cwd_z.ptr);
            _ = sys.execveZ(exe_z, @ptrCast(argv_buf.ptr), envp) catch {};
            sys.exit(127);
        }

        // Parent process.
        sys.close(out_pipe[1]);
        sys.close(err_pipe[1]);
        if (in_pipe) |ip| {
            sys.close(ip[0]);
            const data = stdin_data.?;
            var off: usize = 0;
            while (off < data.len) {
                const w = sys.write(ip[1], data[off..]) catch break;
                if (w == 0) break;
                off += w;
            }
            sys.close(ip[1]);
        }

        // Drain stdout and stderr simultaneously via poll to avoid pipe deadlock.
        var out_buf: std.ArrayList(u8) = .empty;
        errdefer out_buf.deinit(self.alloc);
        var err_buf: std.ArrayList(u8) = .empty;
        errdefer err_buf.deinit(self.alloc);

        var out_open = true;
        var err_open = true;
        var tmp: [8192]u8 = undefined;
        while (out_open or err_open) {
            var pfds: [2]linux.pollfd = .{
                .{ .fd = if (out_open) out_pipe[0] else -1, .events = linux.POLL.IN, .revents = 0 },
                .{ .fd = if (err_open) err_pipe[0] else -1, .events = linux.POLL.IN, .revents = 0 },
            };
            const prc: isize = @bitCast(linux.poll(&pfds, 2, -1));
            if (prc < 0) {
                if (linux.errno(@as(usize, @bitCast(prc))) == .INTR) continue;
                break;
            }
            if (out_open and (pfds[0].revents & (linux.POLL.IN | linux.POLL.HUP | linux.POLL.ERR)) != 0) {
                const n = sys.read(out_pipe[0], &tmp) catch 0;
                if (n == 0) {
                    out_open = false;
                } else {
                    try out_buf.appendSlice(self.alloc, tmp[0..n]);
                }
            }
            if (err_open and (pfds[1].revents & (linux.POLL.IN | linux.POLL.HUP | linux.POLL.ERR)) != 0) {
                const n = sys.read(err_pipe[0], &tmp) catch 0;
                if (n == 0) {
                    err_open = false;
                } else {
                    try err_buf.appendSlice(self.alloc, tmp[0..n]);
                }
            }
        }
        sys.close(out_pipe[0]);
        sys.close(err_pipe[0]);

        var status: i32 = 0;
        while (true) {
            const wrc: isize = @bitCast(linux.waitpid(pid, &status, 0));
            if (wrc < 0 and linux.errno(@as(usize, @bitCast(wrc))) == .INTR) continue;
            break;
        }
        const st_u: u32 = @bitCast(status);
        const exit_code: i32 = if ((st_u & 0x7f) == 0) @intCast((st_u >> 8) & 0xff) else 128 + @as(i32, @intCast(st_u & 0x7f));
        return .{
            .exit_code = exit_code,
            .stdout = try out_buf.toOwnedSlice(self.alloc),
            .stderr = try err_buf.toOwnedSlice(self.alloc),
        };
    }

    /// Run an interactive command attached directly to the current TTY (used for $EDITOR, jj commit, split, shell).
    pub fn runInteractive(self: *const Runner, program: []const u8, args: []const []const u8) !i32 {
        var exe_buf: [sys.max_path_bytes]u8 = undefined;
        const exe_z = resolveExe(program, &exe_buf) orelse return 127;

        var argv_buf = try self.alloc.alloc(?[*:0]const u8, args.len + 2);
        defer self.alloc.free(argv_buf);
        var owned_z = try self.alloc.alloc([:0]u8, args.len);
        defer {
            for (owned_z) |s| self.alloc.free(s);
            self.alloc.free(owned_z);
        }
        argv_buf[0] = exe_z;
        for (args, 0..) |a, i| {
            owned_z[i] = try dupeZ(self.alloc, a);
            argv_buf[i + 1] = owned_z[i].ptr;
        }
        argv_buf[args.len + 1] = null;

        const cwd_z = try dupeZ(self.alloc, self.cwd);
        defer self.alloc.free(cwd_z);

        const pid = try sys.fork();
        if (pid == 0) {
            _ = linux.chdir(cwd_z.ptr);
            _ = sys.execveZ(exe_z, @ptrCast(argv_buf.ptr), sys.environZ()) catch {};
            sys.exit(127);
        }

        var status: i32 = 0;
        while (true) {
            const wrc: isize = @bitCast(linux.waitpid(pid, &status, 0));
            if (wrc < 0 and linux.errno(@as(usize, @bitCast(wrc))) == .INTR) continue;
            break;
        }
        const st_u: u32 = @bitCast(status);
        return if ((st_u & 0x7f) == 0) @intCast((st_u >> 8) & 0xff) else 128 + @as(i32, @intCast(st_u & 0x7f));
    }
};

fn dupeZ(alloc: std.mem.Allocator, s: []const u8) ![:0]u8 {
    const buf = try alloc.allocSentinel(u8, s.len, 0);
    @memcpy(buf[0..s.len], s);
    return buf;
}

pub fn resolveExe(name: []const u8, buf: *[sys.max_path_bytes]u8) ?[*:0]const u8 {
    if (std.mem.indexOfScalar(u8, name, '/') != null) {
        if (name.len >= buf.len) return null;
        @memcpy(buf[0..name.len], name);
        buf[name.len] = 0;
        if (isExecutable(buf[0..name.len])) return @ptrCast(buf);
        return null;
    }
    const path_env = sys.getenv("PATH") orelse "/run/current-system/profile/bin:/usr/bin:/bin";
    var it = std.mem.splitScalar(u8, path_env, ':');
    while (it.next()) |dir| {
        if (dir.len == 0) continue;
        const cand = std.fmt.bufPrint(buf, "{s}/{s}", .{ dir, name }) catch continue;
        if (cand.len >= buf.len) continue;
        buf[cand.len] = 0;
        if (isExecutable(cand)) return @ptrCast(buf);
    }
    return null;
}

fn isExecutable(path: []const u8) bool {
    const st = sys.fstatat(linux.AT.FDCWD, path, 0) catch return false;
    if ((st.mode & linux.S.IFMT) != linux.S.IFREG) return false;
    return (st.mode & 0o111) != 0;
}

/// Escape a file path for jj filesets: `root:"..."` if trailing `/`, else `file:"..."`.
pub fn escapeFileName(alloc: std.mem.Allocator, path: []const u8) ![]u8 {
    var out: std.ArrayList(u8) = .empty;
    errdefer out.deinit(alloc);
    if (path.len > 0 and path[path.len - 1] == '/') {
        try out.appendSlice(alloc, "root:\"");
    } else {
        try out.appendSlice(alloc, "file:\"");
    }
    for (path) |c| {
        if (c == '\\' or c == '"') try out.append(alloc, '\\');
        try out.append(alloc, c);
    }
    try out.append(alloc, '"');
    return out.toOwnedSlice(alloc);
}

/// Escape an exact bookmark/remote name: `exact:"..."`.
pub fn escapeExact(alloc: std.mem.Allocator, name: []const u8) ![]u8 {
    var out: std.ArrayList(u8) = .empty;
    errdefer out.deinit(alloc);
    try out.appendSlice(alloc, "exact:\"");
    for (name) |c| {
        if (c == '\\' or c == '"') try out.append(alloc, '\\');
        try out.append(alloc, c);
    }
    try out.append(alloc, '"');
    return out.toOwnedSlice(alloc);
}

/// Build the wrapped jj log template with `_PREFIX:` metadata prefix.
pub fn buildLogTemplate(alloc: std.mem.Allocator, inner_template: []const u8) ![]u8 {
    const inner = if (inner_template.len > 0) inner_template else "builtin_log_compact";
    return std.fmt.allocPrint(
        alloc,
        "stringify('_PREFIX:' ++ separate('_PREFIX:', change_id.shortest() ++ if(divergent, \"/\" ++ change_offset), commit_id.shortest(), bookmarks.len() > 0, local_bookmarks.len() > 0, current_working_copy || working_copies.len() > 0, root, empty)) ++ ' ' ++ ({s})",
        .{inner},
    );
}

pub fn buildEvologTemplate(alloc: std.mem.Allocator) ![]u8 {
    return alloc.dupe(
        u8,
        "stringify('_PREFIX:' ++ separate('_PREFIX:', commit.change_id().shortest(), commit.commit_id().shortest(), commit.root(), commit.empty())) ++ ' ' ++ builtin_evolog_compact",
    );
}

pub const Replacements = struct {
    change_id: []const u8 = "",
    commit_id: []const u8 = "",
    file: []const u8 = "",
    operation_id: []const u8 = "",
    revset: []const u8 = "",
    preview_width: []const u8 = "",
};

/// Expand placeholders ($change_id, $commit_id, $file, $operation_id, $revset, $preview_width).
pub fn expandTemplateArgs(alloc: std.mem.Allocator, tmpl: []const []u8, r: Replacements) ![][]u8 {
    var out: std.ArrayList([]u8) = .empty;
    errdefer {
        for (out.items) |s| alloc.free(s);
        out.deinit(alloc);
    }
    for (tmpl) |arg| {
        if (std.mem.eql(u8, arg, "$change_id")) {
            try out.append(alloc, try alloc.dupe(u8, r.change_id));
        } else if (std.mem.eql(u8, arg, "$commit_id")) {
            try out.append(alloc, try alloc.dupe(u8, r.commit_id));
        } else if (std.mem.eql(u8, arg, "$file")) {
            if (r.file.len > 0) {
                try out.append(alloc, try escapeFileName(alloc, r.file));
            }
        } else if (std.mem.eql(u8, arg, "$operation_id")) {
            try out.append(alloc, try alloc.dupe(u8, r.operation_id));
        } else if (std.mem.eql(u8, arg, "$revset")) {
            try out.append(alloc, try alloc.dupe(u8, r.revset));
        } else if (std.mem.eql(u8, arg, "$preview_width")) {
            try out.append(alloc, try alloc.dupe(u8, r.preview_width));
        } else {
            try out.append(alloc, try alloc.dupe(u8, arg));
        }
    }
    return out.toOwnedSlice(alloc);
}

/// Copy text to clipboard via xclip (used by e2e tests) or wl-copy.
pub fn copyToClipboard(runner: *const Runner, text: []const u8) bool {
    var buf: [sys.max_path_bytes]u8 = undefined;
    if (resolveExe("xclip", &buf) != null) {
        const res = runner.runProgram("xclip", &.{ "-selection", "clipboard" }, text, null) catch return false;
        defer res.deinit(runner.alloc);
        return res.ok();
    }
    if (resolveExe("wl-copy", &buf) != null) {
        const res = runner.runProgram("wl-copy", &.{}, text, null) catch return false;
        defer res.deinit(runner.alloc);
        return res.ok();
    }
    return false;
}
