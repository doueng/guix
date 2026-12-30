const std = @import("std");
const linux = std.os.linux;
const sys = @import("sys");
const ctl_args = @import("ctl_args.zig");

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

pub fn nativeSocketpair() ![2]i32 {
    var sv: [2]i32 = undefined;
    const rc = linux.socketpair(linux.AF.UNIX, linux.SOCK.STREAM, 0, &sv);
    if (@as(isize, @bitCast(rc)) < 0) return error.SocketpairFailed;
    setNonblockCloexec(sv[0]);
    passSenderPid(sv[0]);
    return sv;
}

/// Has the kernel stamp each message to `native_fd` with the pid that sent it. A shell and
/// all it runs share the child's end, and peer credentials name only who made the pair: Kaj.
pub fn passSenderPid(native_fd: i32) void {
    const on: c_int = 1;
    _ = linux.setsockopt(native_fd, linux.SOL.SOCKET, linux.SO.PASSCRED, std.mem.asBytes(&on), @sizeOf(c_int));
}

pub fn nextSenderPid(native_fd: i32) i32 {
    // Room for the credentials alone: descriptors in the message are left for the real read.
    const Control = extern struct { len: usize, level: i32, type: i32, pid: i32, uid: u32, gid: u32 };
    var control = std.mem.zeroes(Control);
    var byte: [1]u8 = undefined;
    var iov = [1]std.posix.iovec{.{ .base = &byte, .len = 1 }};
    var msg: linux.msghdr = .{
        .name = null,
        .namelen = 0,
        .iov = &iov,
        .iovlen = 1,
        .control = &control,
        .controllen = @sizeOf(Control),
        .flags = 0,
    };
    const rc = linux.recvmsg(native_fd, &msg, linux.MSG.PEEK | linux.MSG.CMSG_CLOEXEC);
    if (@as(isize, @bitCast(rc)) <= 0) return 0;
    if (control.level != linux.SOL.SOCKET or control.type != linux.SCM.CREDENTIALS) return 0;
    return control.pid;
}

const ZText = struct {
    buf: [16384]u8 = undefined,
    n: usize = 0,

    fn dup(self: *ZText, s: []const u8) error{ArgvTooLong}![*:0]const u8 {
        if (self.buf.len - self.n <= s.len) return error.ArgvTooLong;
        const at = self.buf[self.n..];
        @memcpy(at[0..s.len], s);
        at[s.len] = 0;
        self.n += s.len + 1;
        return at[0..s.len :0].ptr;
    }
};

fn setsKey(pairs: []const []const u8, pair: []const u8) bool {
    const key = ctl_args.envKey(pair);
    for (pairs) |p| if (std.mem.eql(u8, ctl_args.envKey(p), key)) return true;
    return false;
}

pub fn spawnPty(
    cols: u16,
    rows: u16,
    cwd: []const u8,
    argv_in: []const []const u8,
    extra_env: []const []const u8,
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

    const sv = try nativeSocketpair();
    const parent_native_fd: i32 = sv[0];
    var child_native_fd: i32 = sv[1];
    errdefer _ = linux.close(parent_native_fd);
    errdefer _ = linux.close(child_native_fd);
    if (child_native_fd <= 2) {
        const dup_rc = linux.fcntl(child_native_fd, linux.F.DUPFD, 3);
        if (@as(isize, @bitCast(dup_rc)) >= 0) {
            _ = linux.close(child_native_fd);
            child_native_fd = @intCast(dup_rc);
        }
    }

    var exe_buf: [512]u8 = @splat(0);
    var text: ZText = .{};
    var argv_ptrs: [129]?[*:0]const u8 = @splat(null);
    var argc: usize = 0;

    var resolved_exe: ?[*:0]const u8 = null;
    if (argv_in.len > 0 and argv_in[0].len > 0) {
        resolved_exe = resolveExe(argv_in[0], &exe_buf);
        if (resolved_exe != null) {
            if (argv_in.len >= argv_ptrs.len) return error.ArgvTooLong;
            for (argv_in, 0..) |a, i| argv_ptrs[i] = try text.dup(a);
            argc = argv_in.len;
        }
    }
    if (resolved_exe == null) {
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

    var env_ptrs: [512]?[*:0]const u8 = @splat(null);
    var env_n: usize = 0;
    if (extra_env.len > env_ptrs.len / 4) return error.ArgvTooLong;
    const inherit_max = env_ptrs.len - extra_env.len - 8;
    const overrides = [_][]const u8{
        "TERM=", "COLORTERM=", "TERM_PROGRAM=", "KAJ_PANE=", "OSC7577_TOKEN=",
        "SGTG2_SOCKET=", "KAJ_NATIVE_FD=", "KAJ_PROFILE=",
    };
    for (sys.environ()) |ep| {
        if (env_n >= inherit_max) break;
        const s = std.mem.sliceTo(ep, 0);
        var skip = setsKey(extra_env, s);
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

    for ([_][:0]const u8{ "TERM=xterm-256color", "COLORTERM=truecolor", "TERM_PROGRAM=kaj" }) |s| {
        if (setsKey(extra_env, s)) continue;
        env_ptrs[env_n] = s;
        env_n += 1;
    }
    for (extra_env, 0..) |pair, i| {
        if (setsKey(extra_env[i + 1 ..], pair)) continue;
        env_ptrs[env_n] = try text.dup(pair);
        env_n += 1;
    }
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

pub const exit_unknown: u8 = 255;

pub fn reap(pid: i32) ?u8 {
    if (pid <= 0) return null;
    var status: i32 = 0;
    const rc = linux.wait4(pid, &status, linux.W.NOHANG, null);
    const s: isize = @bitCast(rc);
    if (s == pid) {
        const st: u32 = @bitCast(status);
        return if (linux.W.IFEXITED(st)) linux.W.EXITSTATUS(st) else @intCast(128 + (st & 0x7f));
    }
    if (s < 0 and linux.errno(rc) == .CHILD) return exit_unknown;
    return null;
}

pub fn pollExited(pid: i32) bool {
    return reap(pid) != null;
}

/// Programs of closed panes still to reap; SIGKILLed once their grace ends.
const Orphan = struct { pid: i32 = -1, kill_at_ms: i64 = 0 };
var orphans: [64]Orphan = @splat(.{});
const orphan_grace_ms = 10_000;

/// Hang up PID and keep it to reap (see reapOrphans). Past the table it is left be.
pub fn hangupAndReap(pid: i32) void {
    sendHup(pid);
    if (pid <= 0 or reap(pid) != null) return;
    for (&orphans) |*o| {
        if (o.pid > 0) continue;
        o.* = .{ .pid = pid, .kill_at_ms = monoMs() + orphan_grace_ms };
        return;
    }
}

pub fn reapOrphans() void {
    const now = monoMs();
    for (&orphans) |*o| {
        if (o.pid <= 0) continue;
        if (reap(o.pid) != null) {
            o.pid = -1;
        } else if (now >= o.kill_at_ms) {
            _ = linux.kill(-o.pid, linux.SIG.KILL);
            _ = linux.kill(o.pid, linux.SIG.KILL);
        }
    }
}

pub fn sendHup(pid: i32) void {
    if (pid <= 0) return;
    _ = linux.kill(-pid, linux.SIG.HUP);
    _ = linux.kill(pid, linux.SIG.HUP);
}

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

pub fn processName(cmdline: []const u8, comm: []const u8) []const u8 {
    const comm_t = std.mem.trim(u8, comm, " \t\r\n");
    const argv0 = cmdline[0 .. std.mem.indexOfScalar(u8, cmdline, 0) orelse cmdline.len];
    if (std.mem.indexOfAny(u8, argv0, " \t\r\n:") != null) return comm_t;
    var name = argv0[if (std.mem.lastIndexOfScalar(u8, argv0, '/')) |i| i + 1 else 0..];
    if (name.len > 0 and name[0] == '-') name = name[1..];
    return if (name.len == 0) comm_t else name;
}

pub fn foregroundGroup(master_fd: i32) ?i32 {
    if (master_fd < 0) return null;
    var pgrp: i32 = 0;
    if (@as(isize, @bitCast(linux.ioctl(master_fd, TIOCGPGRP, @intFromPtr(&pgrp)))) < 0 or pgrp <= 0) return null;
    return pgrp;
}

pub fn runsOutsideGroup(pid: i32, pgrp: i32) bool {
    if (pid <= 0) return false;
    const rc: isize = @bitCast(linux.syscall1(.getpgid, @intCast(pid)));
    return rc > 0 and rc != pgrp;
}

pub const ProcIdentity = struct {
    cmdline: []const u8 = "",
    comm: []const u8 = "",
    cmd_buf: [1024]u8 = undefined,
    comm_buf: [64]u8 = undefined,

    pub fn read(self: *ProcIdentity, pid: i32) void {
        self.cmdline = readProcFile(pid, "cmdline", &self.cmd_buf) orelse "";
        self.comm = readProcFile(pid, "comm", &self.comm_buf) orelse "";
    }
};

pub fn echoesLines(master_fd: i32) bool {
    if (master_fd < 0) return false;
    var t: linux.termios = undefined;
    if (@as(isize, @bitCast(linux.tcgetattr(master_fd, &t))) < 0) return false;
    return t.lflag.ICANON and t.lflag.ECHO;
}

pub fn foregroundName(master_fd: i32, out_buf: *[64]u8) ?[]const u8 {
    const pgrp = foregroundGroup(master_fd) orelse return null;
    var id: ProcIdentity = .{};
    id.read(pgrp);
    const name = processName(id.cmdline, id.comm);
    if (name.len == 0) return null;
    const n = @min(name.len, out_buf.len);
    @memcpy(out_buf[0..n], name[0..n]);
    return out_buf[0..n];
}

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

pub const clipboard_timeout_ms: i64 = 1000;

pub fn monoMs() i64 {
    var ts: linux.timespec = undefined;
    _ = linux.clock_gettime(.MONOTONIC, &ts);
    return @as(i64, @intCast(ts.sec)) * 1000 + @divTrunc(@as(i64, @intCast(ts.nsec)), 1_000_000);
}

fn spawnOn(argv: [*:null]const ?[*:0]const u8, end: i32, child_fd: i32) ?i32 {
    var env_ptrs: [256]?[*:0]const u8 = @splat(null);
    var env_n: usize = 0;
    for (sys.environ()) |ep| {
        if (env_n >= 255) break;
        env_ptrs[env_n] = ep;
        env_n += 1;
    }
    env_ptrs[env_n] = null;

    const pid: isize = @bitCast(linux.fork());
    if (pid < 0) return null;
    if (pid == 0) {
        if (end != child_fd) {
            _ = linux.dup3(end, child_fd, 0);
        } else {
            _ = linux.fcntl(child_fd, linux.F.SETFD, 0);
        }
        const devnull = linux.openat(linux.AT.FDCWD, "/dev/null", .{ .ACCMODE = .RDWR }, 0);
        if (@as(isize, @bitCast(devnull)) >= 0) {
            const dn: i32 = @intCast(devnull);
            var fd: i32 = 0;
            while (fd <= 2) : (fd += 1) {
                if (fd != child_fd) {
                    if (dn != fd) {
                        _ = linux.dup3(dn, fd, 0);
                    } else {
                        _ = linux.fcntl(fd, linux.F.SETFD, 0);
                    }
                }
            }
            if (dn > 2) _ = linux.close(dn);
        }
        _ = linux.execve(argv[0].?, argv, @ptrCast(&env_ptrs));
        linux.exit_group(127);
    }
    return @intCast(pid);
}

pub const RealClock = struct {
    pub fn now(_: RealClock) i64 {
        return monoMs();
    }
    pub fn wait(_: RealClock, pfd: *[1]linux.pollfd, ms: i64) usize {
        return linux.poll(pfd, 1, @intCast(ms));
    }
    pub fn sleep(_: RealClock, ms: i64) void {
        var ts: linux.timespec = .{ .sec = 0, .nsec = ms * std.time.ns_per_ms };
        _ = linux.nanosleep(&ts, null);
    }
};

fn reapBounded(clock: anytype, pid: i32, deadline: i64) bool {
    var st: i32 = 0;
    while (true) {
        const rc = linux.wait4(pid, &st, linux.W.NOHANG, null);
        const r: isize = @bitCast(rc);
        if (r == pid) {
            const s: u32 = @bitCast(st);
            return linux.W.IFEXITED(s) and linux.W.EXITSTATUS(s) == 0;
        }
        if (r < 0 and linux.errno(rc) != .INTR) return false;
        if (clock.now() >= deadline) break;
        clock.sleep(5);
    }
    killAndReap(pid);
    return false;
}

fn killAndReap(pid: i32) void {
    _ = linux.kill(pid, linux.SIG.KILL);
    var st: i32 = 0;
    while (linux.errno(linux.wait4(pid, &st, 0, null)) == .INTR) {}
}

pub fn runCapture(clock: anytype, argv: [*:null]const ?[*:0]const u8, out_buf: []u8, timeout_ms: i64) usize {
    const deadline = clock.now() + timeout_ms;
    var fds: [2]i32 = .{ -1, -1 };
    if (@as(isize, @bitCast(linux.pipe2(&fds, .{ .CLOEXEC = true }))) < 0) return 0;
    const out_fd = fds[0];
    defer _ = linux.close(out_fd);
    const spawned = spawnOn(argv, fds[1], 1);
    _ = linux.close(fds[1]);
    const pid = spawned orelse return 0;
    setNonblockCloexec(out_fd);

    var total: usize = 0;
    while (total < out_buf.len) {
        const left = deadline - clock.now();
        if (left <= 0) break;
        var pfd = [_]linux.pollfd{.{ .fd = out_fd, .events = linux.POLL.IN, .revents = 0 }};
        const prc = clock.wait(&pfd, left);
        const ps: isize = @bitCast(prc);
        if (ps < 0 and linux.errno(prc) == .INTR) continue;
        if (ps <= 0) break;
        const rrc = linux.read(out_fd, out_buf[total..].ptr, out_buf.len - total);
        const rs: isize = @bitCast(rrc);
        if (rs < 0 and (linux.errno(rrc) == .INTR or linux.errno(rrc) == .AGAIN)) continue;
        if (rs <= 0) break;
        total += @intCast(rs);
    }
    _ = reapBounded(clock, pid, deadline);
    return total;
}

pub const ClipboardWriter = struct {
    pid: i32 = 0,

    pub fn start(self: *ClipboardWriter, argv: [*:null]const ?[*:0]const u8, bytes: []const u8) bool {
        const fd_rc = linux.memfd_create("kaj-copy", linux.MFD.CLOEXEC);
        if (linux.errno(fd_rc) != .SUCCESS) return false;
        const fd: i32 = @intCast(fd_rc);
        defer _ = linux.close(fd);
        var off: usize = 0;
        while (off < bytes.len) {
            const rc = linux.write(fd, bytes[off..].ptr, bytes.len - off);
            if (linux.errno(rc) == .INTR) continue;
            if (linux.errno(rc) != .SUCCESS or rc == 0) return false;
            off += rc;
        }
        _ = linux.lseek(fd, 0, linux.SEEK.SET);
        self.cancel();
        self.pid = spawnOn(argv, fd, 0) orelse return false;
        return true;
    }

    pub fn running(self: *ClipboardWriter) bool {
        if (self.pid > 0 and pollExited(self.pid)) self.pid = 0;
        return self.pid > 0;
    }

    pub fn settle(self: *ClipboardWriter, clock: anytype, timeout_ms: i64) void {
        const deadline = clock.now() + timeout_ms;
        while (self.running() and clock.now() < deadline) clock.sleep(5);
    }

    pub fn cancel(self: *ClipboardWriter) void {
        if (!self.running()) return;
        killAndReap(self.pid);
        self.pid = 0;
    }
};

pub fn readClipboard(copy: *ClipboardWriter, out_buf: []u8) usize {
    var exe_buf: [512]u8 = @splat(0);
    const exe = resolveExe("wl-paste", &exe_buf) orelse return 0;
    copy.settle(RealClock{}, clipboard_timeout_ms);
    const argv = [_:null]?[*:0]const u8{ exe, "--no-newline" };
    return runCapture(RealClock{}, &argv, out_buf, clipboard_timeout_ms);
}

pub fn writeClipboard(copy: *ClipboardWriter, bytes: []const u8) bool {
    if (bytes.len == 0) return false;
    var exe_buf: [512]u8 = @splat(0);
    const exe = resolveExe("wl-copy", &exe_buf) orelse return false;
    const argv = [_:null]?[*:0]const u8{exe};
    return copy.start(&argv, bytes);
}
