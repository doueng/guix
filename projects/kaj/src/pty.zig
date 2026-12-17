//! Pure-Zig POSIX PTY & child process lifecycle (zero libc, Linux syscalls only).
const std = @import("std");
const linux = std.os.linux;
const sys = @import("sys");

pub const Winsize = extern struct {
    ws_row: u16,
    ws_col: u16,
    ws_xpixel: u16,
    ws_ypixel: u16,
};

const TIOCSCTTY: u32 = 0x540E;
const TIOCGPGRP: u32 = 0x540F;
const TIOCSWINSZ: u32 = 0x5414;
const TIOCGPTN: u32 = 0x80045430;
const TIOCSPTLCK: u32 = 0x40045431;

pub const SpawnResult = struct {
    master_fd: i32,
    child_pid: i32,
    native_ctrl_fd: i32,
};

pub fn setWinsize(master_fd: i32, cols: u16, rows: u16, xpixel: u16, ypixel: u16) void {
    if (master_fd < 0) return;
    var ws: Winsize = .{
        .ws_row = @max(rows, 1),
        .ws_col = @max(cols, 1),
        .ws_xpixel = xpixel,
        .ws_ypixel = ypixel,
    };
    _ = linux.ioctl(master_fd, TIOCSWINSZ, @intFromPtr(&ws));
}

fn isExecutable(path_z: [*:0]const u8) bool {
    const rc = linux.faccessat(linux.AT.FDCWD, path_z, linux.X_OK, 0);
    return @as(isize, @bitCast(rc)) == 0;
}

/// Resolve `cmd` (bare name or path) against `$PATH` into `out_buf` (NUL-terminated).
pub fn resolveExe(cmd: []const u8, out_buf: *[512]u8) ?[*:0]const u8 {
    if (cmd.len == 0 or cmd.len >= out_buf.len) return null;
    if (std.mem.indexOfScalar(u8, cmd, '/') != null) {
        @memcpy(out_buf[0..cmd.len], cmd);
        out_buf[cmd.len] = 0;
        if (isExecutable(@ptrCast(out_buf))) return @ptrCast(out_buf);
        return null;
    }
    const path_env = sys.getenv("PATH") orelse "/run/current-system/profile/bin:/usr/bin:/bin";
    var it = std.mem.splitScalar(u8, path_env, ':');
    while (it.next()) |dir| {
        if (dir.len == 0) continue;
        const cand = std.fmt.bufPrint(out_buf, "{s}/{s}", .{ dir, cmd }) catch continue;
        if (cand.len >= out_buf.len) continue;
        out_buf[cand.len] = 0;
        if (isExecutable(@ptrCast(out_buf))) return @ptrCast(out_buf);
    }
    return null;
}

fn setNonblockCloexec(fd: i32) void {
    const fl = linux.fcntl(fd, linux.F.GETFL, 0);
    if (@as(isize, @bitCast(fl)) >= 0) {
        const nb: usize = @as(u32, @bitCast(linux.O{ .NONBLOCK = true }));
        _ = linux.fcntl(fd, linux.F.SETFL, fl | nb);
    }
    _ = linux.fcntl(fd, linux.F.SETFD, linux.FD_CLOEXEC);
}

/// Spawn a child process attached to a fresh PTY.
/// `argv` slices (0..3): if empty, defaults to `skal`, falling back to `$SHELL`, then `/bin/sh`.
pub fn spawnPty(
    cols: u16,
    rows: u16,
    cwd: []const u8,
    argv_in: []const []const u8,
    pane_id: u32,
    osc7577_token: []const u8,
) !SpawnResult {
    const m_rc = linux.openat(
        linux.AT.FDCWD,
        "/dev/ptmx",
        .{ .ACCMODE = .RDWR, .NOCTTY = true, .CLOEXEC = true, .NONBLOCK = true },
        0,
    );
    if (@as(isize, @bitCast(m_rc)) < 0) return error.OpenPtmxFailed;
    const master: i32 = @intCast(m_rc);
    errdefer _ = linux.close(master);

    var unlock: c_int = 0;
    if (@as(isize, @bitCast(linux.ioctl(master, TIOCSPTLCK, @intFromPtr(&unlock)))) < 0) {
        return error.UnlockPtyFailed;
    }
    var ptn: c_uint = 0;
    if (@as(isize, @bitCast(linux.ioctl(master, TIOCGPTN, @intFromPtr(&ptn)))) < 0) {
        return error.GetPtsFailed;
    }
    setWinsize(master, cols, rows, 0, 0);

    var pts_buf: [64]u8 = @splat(0);
    const pts_s = std.fmt.bufPrint(&pts_buf, "/dev/pts/{d}", .{ptn}) catch return error.PathTooLong;
    pts_buf[pts_s.len] = 0;

    // Create AF_UNIX SOCK_STREAM socketpair for native SGTG v2 handoff (KAJ_NATIVE_FD)
    var sv: [2]i32 = .{ -1, -1 };
    const sp_rc = linux.socketpair(linux.AF.UNIX, linux.SOCK.STREAM, 0, &sv);
    if (@as(isize, @bitCast(sp_rc)) < 0) return error.SocketpairFailed;
    const parent_native_fd: i32 = sv[0];
    var child_native_fd: i32 = sv[1];
    errdefer _ = linux.close(parent_native_fd);
    errdefer _ = linux.close(child_native_fd);
    setNonblockCloexec(parent_native_fd);
    // Guarantee child_native_fd > 2 so child dup3(slave, 0..2) cannot clobber it
    if (child_native_fd <= 2) {
        const dup_rc = linux.fcntl(child_native_fd, linux.F.DUPFD, 3);
        if (@as(isize, @bitCast(dup_rc)) >= 0) {
            _ = linux.close(child_native_fd);
            child_native_fd = @intCast(dup_rc);
        }
    }

    // Resolve command & build argv + envp BEFORE fork so child does zero allocations
    var exe_buf: [512]u8 = @splat(0);
    var arg_storage: [8][512]u8 = @splat(@splat(0));
    var argv_ptrs: [9]?[*:0]const u8 = @splat(null);
    var argc: usize = 0;

    var resolved_exe: ?[*:0]const u8 = null;
    if (argv_in.len > 0 and argv_in[0].len > 0) {
        resolved_exe = resolveExe(argv_in[0], &exe_buf);
        if (resolved_exe != null) {
            for (argv_in, 0..) |a, i| {
                if (i >= 8 or a.len >= 512) break;
                @memcpy(arg_storage[i][0..a.len], a);
                arg_storage[i][a.len] = 0;
                argv_ptrs[i] = @ptrCast(&arg_storage[i]);
                argc += 1;
            }
        }
    }
    if (resolved_exe == null) {
        // Default shell preference: $KAJ_SHELL -> skal -> $SHELL -> /bin/sh
        if (sys.getenv("KAJ_SHELL")) |ks| resolved_exe = resolveExe(ks, &exe_buf);
        if (resolved_exe == null) resolved_exe = resolveExe("skal", &exe_buf);
        if (resolved_exe == null) {
            if (sys.getenv("SHELL")) |sh| resolved_exe = resolveExe(sh, &exe_buf);
        }
        if (resolved_exe == null) resolved_exe = resolveExe("/bin/sh", &exe_buf);
        if (resolved_exe == null) return error.NoShellFound;
        argv_ptrs[0] = resolved_exe;
        argc = 1;
    }
    argv_ptrs[argc] = null;

    // Build environment array (inheriting current environ minus overridden keys)
    var env_ptrs: [256]?[*:0]const u8 = @splat(null);
    var env_n: usize = 0;
    const overrides = [_][]const u8{
        "TERM=", "COLORTERM=", "TERM_PROGRAM=", "KAJ_PANE=", "OSC7577_TOKEN=",
        "SGTG2_SOCKET=", "KAJ_NATIVE_FD=",
    };
    for (sys.environ()) |ep| {
        if (env_n >= 245) break;
        const s = std.mem.sliceTo(ep, 0);
        var skip = false;
        for (overrides) |ov| {
            if (std.mem.startsWith(u8, s, ov)) {
                skip = true;
                break;
            }
        }
        if (!skip) {
            env_ptrs[env_n] = ep;
            env_n += 1;
        }
    }
    var pane_env_buf: [48]u8 = @splat(0);
    const pane_env = std.fmt.bufPrint(&pane_env_buf, "KAJ_PANE={d}", .{pane_id}) catch "KAJ_PANE=1";
    pane_env_buf[pane_env.len] = 0;

    var tok_env_buf: [96]u8 = @splat(0);
    const tok_env = std.fmt.bufPrint(&tok_env_buf, "OSC7577_TOKEN={s}", .{osc7577_token}) catch "OSC7577_TOKEN=";
    tok_env_buf[tok_env.len] = 0;

    var native_env_buf: [48]u8 = @splat(0);
    const native_env = std.fmt.bufPrint(&native_env_buf, "KAJ_NATIVE_FD={d}", .{child_native_fd}) catch "KAJ_NATIVE_FD=";
    native_env_buf[native_env.len] = 0;

    env_ptrs[env_n] = "TERM=xterm-256color";
    env_n += 1;
    env_ptrs[env_n] = "COLORTERM=truecolor";
    env_n += 1;
    env_ptrs[env_n] = "TERM_PROGRAM=kaj";
    env_n += 1;
    env_ptrs[env_n] = @ptrCast(&pane_env_buf);
    env_n += 1;
    env_ptrs[env_n] = @ptrCast(&native_env_buf);
    env_n += 1;
    if (osc7577_token.len > 0) {
        env_ptrs[env_n] = @ptrCast(&tok_env_buf);
        env_n += 1;
    }
    env_ptrs[env_n] = null;

    var cwd_z: [512]u8 = @splat(0);
    const has_cwd = cwd.len > 0 and cwd.len < cwd_z.len;
    if (has_cwd) {
        @memcpy(cwd_z[0..cwd.len], cwd);
        cwd_z[cwd.len] = 0;
    }

    const pid_rc = linux.fork();
    const pid_s: isize = @bitCast(pid_rc);
    if (pid_s < 0) return error.ForkFailed;

    if (pid_s == 0) {
        // Child process: detach session, acquire controlling PTY, exec shell
        _ = linux.close(master);
        _ = linux.close(parent_native_fd);
        _ = linux.setsid();

        const s_rc = linux.openat(linux.AT.FDCWD, @ptrCast(&pts_buf), .{ .ACCMODE = .RDWR }, 0);
        if (@as(isize, @bitCast(s_rc)) < 0) linux.exit_group(126);
        const slave: i32 = @intCast(s_rc);

        _ = linux.ioctl(slave, TIOCSCTTY, 0);
        _ = linux.dup3(slave, 0, 0);
        _ = linux.dup3(slave, 1, 0);
        _ = linux.dup3(slave, 2, 0);
        if (slave > 2) _ = linux.close(slave);

        // Reset SIGINT/SIGTERM/SIGPIPE/SIGHUP to default
        var dfl = std.mem.zeroes(linux.Sigaction);
        dfl.handler = .{ .handler = linux.SIG.DFL };
        _ = linux.sigaction(linux.SIG.INT, &dfl, null);
        _ = linux.sigaction(linux.SIG.TERM, &dfl, null);
        _ = linux.sigaction(linux.SIG.PIPE, &dfl, null);
        _ = linux.sigaction(linux.SIG.HUP, &dfl, null);

        if (has_cwd) {
            _ = linux.chdir(@ptrCast(&cwd_z));
        }
        _ = linux.execve(resolved_exe.?, @ptrCast(&argv_ptrs), @ptrCast(&env_ptrs));
        linux.exit_group(127);
    }

    _ = linux.close(child_native_fd);
    return .{
        .master_fd = master,
        .child_pid = @intCast(pid_s),
        .native_ctrl_fd = parent_native_fd,
    };
}

/// Non-blocking write of input bytes to PTY master fd (retries EINTR, bounded partial writes).
pub fn writeAll(master_fd: i32, bytes: []const u8) void {
    if (master_fd < 0 or bytes.len == 0) return;
    var off: usize = 0;
    var tries: usize = 0;
    while (off < bytes.len and tries < 4096) : (tries += 1) {
        const rc = linux.write(master_fd, bytes[off..].ptr, bytes.len - off);
        const s: isize = @bitCast(rc);
        if (s > 0) {
            off += @intCast(s);
        } else {
            const e = linux.errno(rc);
            if (e == .INTR) continue;
            if (e == .AGAIN) {
                var pfd = [_]linux.pollfd{.{ .fd = master_fd, .events = linux.POLL.OUT, .revents = 0 }};
                _ = linux.poll(&pfd, 1, 5);
                continue;
            }
            break;
        }
    }
}

/// Returns true if the child process has exited (non-blocking wait4).
pub fn pollExited(pid: i32) bool {
    if (pid <= 0) return false;
    var status: i32 = 0;
    const rc = linux.wait4(pid, &status, linux.W.NOHANG, null);
    const s: isize = @bitCast(rc);
    if (s == pid) return true;
    if (s < 0 and linux.errno(rc) == .CHILD) return true;
    return false;
}

pub fn sendHup(pid: i32) void {
    if (pid <= 0) return;
    _ = linux.kill(-pid, linux.SIG.HUP);
    _ = linux.kill(pid, linux.SIG.HUP);
}

/// Read `/proc/<pid>/<leaf>` into `buf`; returns the bytes read or null.
fn readProcFile(pid: i32, leaf: []const u8, buf: []u8) ?[]const u8 {
    var path_buf: [64]u8 = @splat(0);
    const path = std.fmt.bufPrint(&path_buf, "/proc/{d}/{s}", .{ pid, leaf }) catch return null;
    if (path.len >= path_buf.len) return null;
    path_buf[path.len] = 0;
    const fd_rc = linux.openat(linux.AT.FDCWD, @ptrCast(&path_buf), .{ .ACCMODE = .RDONLY, .CLOEXEC = true }, 0);
    if (@as(isize, @bitCast(fd_rc)) < 0) return null;
    const fd: i32 = @intCast(fd_rc);
    defer _ = linux.close(fd);
    const n_rc = linux.read(fd, buf.ptr, buf.len);
    const n_s: isize = @bitCast(n_rc);
    if (n_s <= 0) return null;
    return buf[0..@intCast(n_s)];
}

/// Pick a tab name for a process from its raw `/proc/<pid>/cmdline` and `comm`.
/// Prefers the basename of argv[0], the name the program presents (`exec -a skal bb …`
/// gives argv[0] `skal` while comm stays `bb`); strips a login shell's leading `-`.
/// Falls back to comm when argv[0] is empty or looks like a rewritten status line
/// (whitespace or `:`, e.g. `sshd: user@pts/0`).
pub fn processName(cmdline: []const u8, comm: []const u8) []const u8 {
    const comm_t = std.mem.trim(u8, comm, " \t\r\n");
    const argv0 = cmdline[0 .. std.mem.indexOfScalar(u8, cmdline, 0) orelse cmdline.len];
    if (std.mem.indexOfAny(u8, argv0, " \t\r\n:") != null) return comm_t;
    var name = argv0[if (std.mem.lastIndexOfScalar(u8, argv0, '/')) |i| i + 1 else 0..];
    if (name.len > 0 and name[0] == '-') name = name[1..];
    return if (name.len == 0) comm_t else name;
}

/// Name the tty's foreground process group for tab auto-naming (returns null if unavailable).
/// See `processName` for how argv[0] and `/proc/<pgrp>/comm` are combined.
pub fn foregroundName(master_fd: i32, out_buf: *[64]u8) ?[]const u8 {
    if (master_fd < 0) return null;
    var pgrp: i32 = 0;
    if (@as(isize, @bitCast(linux.ioctl(master_fd, TIOCGPGRP, @intFromPtr(&pgrp)))) < 0 or pgrp <= 0) {
        return null;
    }
    var comm_buf: [64]u8 = undefined;
    const comm = readProcFile(pgrp, "comm", &comm_buf) orelse "";
    var cmd_buf: [1024]u8 = undefined;
    const cmdline = readProcFile(pgrp, "cmdline", &cmd_buf) orelse "";
    const name = processName(cmdline, comm);
    if (name.len == 0) return null;
    const n = @min(name.len, out_buf.len);
    @memcpy(out_buf[0..n], name[0..n]);
    return out_buf[0..n];
}

/// Read current working directory of foreground pgrp (or child pid) from `/proc/<pid>/cwd`.
pub fn readProcessCwd(master_fd: i32, child_pid: i32, out_buf: *[512]u8) ?[]const u8 {
    var target: i32 = child_pid;
    if (master_fd >= 0) {
        var pgrp: i32 = 0;
        if (@as(isize, @bitCast(linux.ioctl(master_fd, TIOCGPGRP, @intFromPtr(&pgrp)))) == 0 and pgrp > 0) {
            target = pgrp;
        }
    }
    if (target <= 0) return null;
    var path_buf: [64]u8 = @splat(0);
    const path = std.fmt.bufPrint(&path_buf, "/proc/{d}/cwd", .{target}) catch return null;
    path_buf[path.len] = 0;
    const rc = linux.readlinkat(linux.AT.FDCWD, @ptrCast(&path_buf), out_buf, out_buf.len);
    const s: isize = @bitCast(rc);
    if (s <= 0) return null;
    return out_buf[0..@intCast(s)];
}

/// Run `wl-paste --no-newline` in a short-lived child pipe and return clipboard bytes (bounded to `out_buf`).
pub fn readClipboard(out_buf: []u8) usize {
    var exe_buf: [512]u8 = @splat(0);
    const exe = resolveExe("wl-paste", &exe_buf) orelse return 0;

    var fds: [2]i32 = .{ -1, -1 };
    if (@as(isize, @bitCast(linux.pipe2(&fds, .{ .CLOEXEC = true }))) < 0) return 0;

    var argv_ptrs = [_]?[*:0]const u8{ exe, "--no-newline", null };
    var env_ptrs: [256]?[*:0]const u8 = @splat(null);
    var env_n: usize = 0;
    for (sys.environ()) |ep| {
        if (env_n >= 255) break;
        env_ptrs[env_n] = ep;
        env_n += 1;
    }
    env_ptrs[env_n] = null;

    const pid_rc = linux.fork();
    const pid_s: isize = @bitCast(pid_rc);
    if (pid_s < 0) {
        _ = linux.close(fds[0]);
        _ = linux.close(fds[1]);
        return 0;
    }
    if (pid_s == 0) {
        _ = linux.close(fds[0]);
        _ = linux.dup3(fds[1], 1, 0);
        _ = linux.close(fds[1]);
        const devnull = linux.openat(linux.AT.FDCWD, "/dev/null", .{ .ACCMODE = .WRONLY }, 0);
        if (@as(isize, @bitCast(devnull)) >= 0) {
            _ = linux.dup3(@intCast(devnull), 2, 0);
            _ = linux.close(@intCast(devnull));
        }
        _ = linux.execve(exe, @ptrCast(&argv_ptrs), @ptrCast(&env_ptrs));
        linux.exit_group(127);
    }

    _ = linux.close(fds[1]);
    defer _ = linux.close(fds[0]);
    setNonblockCloexec(fds[0]);

    var total: usize = 0;
    var rounds: usize = 0;
    while (total < out_buf.len and rounds < 120) : (rounds += 1) {
        var pfd = [_]linux.pollfd{.{ .fd = fds[0], .events = linux.POLL.IN, .revents = 0 }};
        const prc = linux.poll(&pfd, 1, 20);
        if (@as(isize, @bitCast(prc)) <= 0) break;
        const rrc = linux.read(fds[0], out_buf[total..].ptr, out_buf.len - total);
        const rs: isize = @bitCast(rrc);
        if (rs <= 0) break;
        total += @intCast(rs);
    }
    var st: i32 = 0;
    _ = linux.wait4(@intCast(pid_s), &st, 0, null);
    return total;
}

/// Pipe `bytes` into `wl-copy` to publish text to the Wayland clipboard.
pub fn writeClipboard(bytes: []const u8) bool {
    if (bytes.len == 0) return false;
    var exe_buf: [512]u8 = @splat(0);
    const exe = resolveExe("wl-copy", &exe_buf) orelse return false;

    var fds: [2]i32 = .{ -1, -1 };
    if (@as(isize, @bitCast(linux.pipe2(&fds, .{ .CLOEXEC = true }))) < 0) return false;

    var argv_ptrs = [_]?[*:0]const u8{ exe, null };
    var env_ptrs: [256]?[*:0]const u8 = @splat(null);
    var env_n: usize = 0;
    for (sys.environ()) |ep| {
        if (env_n >= 255) break;
        env_ptrs[env_n] = ep;
        env_n += 1;
    }
    env_ptrs[env_n] = null;

    const pid_rc = linux.fork();
    const pid_s: isize = @bitCast(pid_rc);
    if (pid_s < 0) {
        _ = linux.close(fds[0]);
        _ = linux.close(fds[1]);
        return false;
    }
    if (pid_s == 0) {
        _ = linux.close(fds[1]);
        _ = linux.dup3(fds[0], 0, 0);
        _ = linux.close(fds[0]);
        const devnull = linux.openat(linux.AT.FDCWD, "/dev/null", .{ .ACCMODE = .WRONLY }, 0);
        if (@as(isize, @bitCast(devnull)) >= 0) {
            _ = linux.dup3(@intCast(devnull), 1, 0);
            _ = linux.dup3(@intCast(devnull), 2, 0);
            _ = linux.close(@intCast(devnull));
        }
        _ = linux.execve(exe, @ptrCast(&argv_ptrs), @ptrCast(&env_ptrs));
        linux.exit_group(127);
    }

    _ = linux.close(fds[0]);
    var off: usize = 0;
    var tries: usize = 0;
    while (off < bytes.len and tries < 256) : (tries += 1) {
        const wrc = linux.write(fds[1], bytes[off..].ptr, bytes.len - off);
        const ws: isize = @bitCast(wrc);
        if (ws > 0) {
            off += @intCast(ws);
        } else if (linux.errno(wrc) == .INTR) {
            continue;
        } else {
            break;
        }
    }
    _ = linux.close(fds[1]);
    var st: i32 = 0;
    _ = linux.wait4(@intCast(pid_s), &st, 0, null);
    return off == bytes.len;
}
