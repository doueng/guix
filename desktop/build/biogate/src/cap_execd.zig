//! cap-execd — Narrow capability-gated privileged executor.
//!
//! Keeps root-helper's strict capability mask untouched while handling
//! capability-gated root mutations:
//!   - root_system_switch: runs the root-owned activate-system.scm make switch built, then checks
//!     the system profile landed on the -system bound into the same token
//!   - root_herd_op: allowlisted (op, service) Shepherd operations
//!   - root_firewall_apply: legacy iptables/ip6tables reload (matching firewall.scm)
//!   - root_log_read: allowlisted root log reads
//!
//! Wire protocol on /run/cap-execd/socket:
//!   <384-hex-CapTokenV1> <action_name> <canonical_args>\n
const std = @import("std");
const linux = std.os.linux;
const cap = @import("cap.zig");

const Config = struct {
    socket_path: [:0]const u8 = "/run/cap-execd/socket",
    pubkey_path: [:0]const u8 = "/run/biogate/pubkey",
    uid: u32 = 1000,
    allow_mock: bool = false,
    dry_run: bool = false,
};

const allowed_herd_ops = [_][]const u8{ "start", "stop", "restart", "enable", "disable" };
const allowed_herd_services = [_][]const u8{
    "bluetooth",       "roder",          "ntpd",        "tailscaled",
    "upower-daemon",   "beatdropd",      "iwd",         "NetworkManager",
    "familiar-firewall", "apple-sep",    "biogate",
};
const allowed_log_paths = [_][]const u8{
    "/var/log/roder.log",
    "/var/log/beatdropd.log",
    "/var/log/biogate.log",
    "/var/log/cap-execd.log",
    "/var/log/j313-schedd.log",
};

fn logMsg(comptime fmt: []const u8, args: anytype) void {
    var buf: [512]u8 = undefined;
    const line = std.fmt.bufPrint(&buf, "cap-execd: " ++ fmt ++ "\n", args) catch return;
    _ = linux.write(2, line.ptr, line.len);
}

fn setSigpipe(handler: ?linux.Sigaction.handler_fn) void {
    const act = linux.Sigaction{ .handler = .{ .handler = handler }, .mask = linux.sigemptyset(), .flags = 0 };
    _ = linux.sigaction(.PIPE, &act, null);
}

fn writeAll(fd: i32, data: []const u8) bool {
    var off: usize = 0;
    while (off < data.len) {
        const rc = linux.write(fd, data[off..].ptr, data.len - off);
        if (!cap.ok(rc) or rc == 0) return false;
        off += rc;
    }
    return true;
}

fn readLine(fd: i32, buf: []u8) ?[]const u8 {
    var n: usize = 0;
    while (n < buf.len) {
        const rc = linux.read(fd, buf[n..].ptr, buf.len - n);
        if (!cap.ok(rc)) return null;
        if (rc == 0) break;
        n += rc;
        if (std.mem.indexOfScalar(u8, buf[0..n], '\n')) |nl|
            return std.mem.trimEnd(u8, buf[0..nl], "\r");
    }
    if (n == 0) return null;
    return std.mem.trimEnd(u8, buf[0..n], "\r\n");
}

pub fn isAllowedHerdOp(args: []const u8) bool {
    var it = std.mem.tokenizeScalar(u8, args, ' ');
    const op = it.next() orelse return false;
    const svc = it.next() orelse return false;
    if (it.next() != null) return false;
    var op_ok = false;
    for (allowed_herd_ops) |a| if (std.mem.eql(u8, op, a)) {
        op_ok = true;
    };
    if (!op_ok) return false;
    for (allowed_herd_services) |s| if (std.mem.eql(u8, svc, s)) return true;
    return false;
}

pub fn isAllowedLogPath(path: []const u8) bool {
    for (allowed_log_paths) |p| if (std.mem.eql(u8, path, p)) return true;
    return false;
}

/// Frames output as `> <line>\n`, which no line of it can turn into a final `ok` or
/// `refused:`. A line longer than the buffer continues on a frame of its own, since the
/// client's buffer is finite.
const LineFramer = struct {
    dst: i32,
    /// Cleared when the client stops taking output.
    alive: bool = true,
    buf: [1024]u8 = undefined,
    len: usize = 0,

    fn feed(self: *LineFramer, data: []const u8) void {
        for (data) |ch| {
            if (ch == '\n') {
                self.emit();
            } else if (ch != '\r') {
                if (self.len == self.buf.len) self.emit();
                self.buf[self.len] = ch;
                self.len += 1;
            }
        }
    }

    fn finish(self: *LineFramer) void {
        if (self.len > 0) self.emit();
    }

    fn emit(self: *LineFramer) void {
        self.alive = self.alive and writeAll(self.dst, "> ") and
            writeAll(self.dst, self.buf[0..self.len]) and writeAll(self.dst, "\n");
        self.len = 0;
    }
};

/// Stream PATH as it is now: bytes appended meanwhile are left out, so a busy log ends.
fn streamLog(path: []const u8, client_fd: i32) ?[]const u8 {
    var p_buf: [64]u8 = undefined;
    const pz = std.fmt.bufPrintSentinel(&p_buf, "{s}", .{path}, 0) catch return "path error";
    const rc = linux.open(pz, .{ .ACCMODE = .RDONLY, .CLOEXEC = true, .NOFOLLOW = true, .NONBLOCK = true }, 0);
    if (!cap.ok(rc)) return "log cannot be opened";
    const fd: i32 = @intCast(rc);
    defer _ = linux.close(fd);
    var st: linux.Statx = undefined;
    if (!cap.ok(linux.statx(fd, "", linux.AT.EMPTY_PATH, .{ .TYPE = true, .SIZE = true }, &st)) or
        (st.mode & linux.S.IFMT) != linux.S.IFREG) return "log is not a regular file";

    // cap-execd serves one client at a time; one that stops reading must not hold it, nor
    // use up the 10 s its next client's token is good for while that client waits in line.
    const tv = linux.timeval{ .sec = 2, .usec = 0 };
    _ = linux.setsockopt(client_fd, linux.SOL.SOCKET, linux.SO.SNDTIMEO, @ptrCast(&tv), @sizeOf(linux.timeval));
    var out = LineFramer{ .dst = client_fd };
    var left: u64 = st.size;
    var rbuf: [4096]u8 = undefined;
    while (left > 0 and out.alive) {
        const n = linux.read(fd, &rbuf, @min(rbuf.len, left));
        if (!cap.ok(n)) return "log read failed";
        if (n == 0) break;
        out.feed(rbuf[0..n]);
        left -= n;
    }
    out.finish();
    if (out.alive) return null;
    // Else the verdict would wait on the same client for another timeout.
    _ = linux.shutdown(client_fd, linux.SHUT.RDWR);
    return "client stopped reading";
}

fn runCmd(argv: []const ?[*:0]const u8, stream_fd: ?i32) i32 {
    const envp = [_:null]?[*:0]const u8{"PATH=/run/current-system/profile/bin:/run/current-system/profile/sbin"};
    var pipe_fds: [2]i32 = .{ -1, -1 };
    const use_pipe = if (stream_fd != null) cap.ok(linux.pipe2(&pipe_fds, .{ .CLOEXEC = true })) else false;

    const pid_rc = linux.fork();
    if (!cap.ok(pid_rc)) {
        if (use_pipe) {
            _ = linux.close(pipe_fds[0]);
            _ = linux.close(pipe_fds[1]);
        }
        return -1;
    }
    if (pid_rc == 0) {
        if (use_pipe) {
            _ = linux.close(pipe_fds[0]);
            _ = linux.dup2(pipe_fds[1], 1);
            _ = linux.dup2(pipe_fds[1], 2);
            _ = linux.close(pipe_fds[1]);
        }
        setSigpipe(linux.SIG.DFL); // an ignored signal stays ignored across exec
        _ = linux.execve(argv[0].?, @ptrCast(argv.ptr), &envp);
        linux.exit_group(127);
    }
    if (use_pipe) {
        _ = linux.close(pipe_fds[1]);
        defer _ = linux.close(pipe_fds[0]);
        var out = LineFramer{ .dst = stream_fd.? };
        var rbuf: [1024]u8 = undefined;
        while (true) {
            const n = linux.read(pipe_fds[0], &rbuf, rbuf.len);
            if (!cap.ok(n) or n == 0) break;
            _ = writeAll(2, rbuf[0..n]);
            out.feed(rbuf[0..n]);
        }
        out.finish();
    }
    var raw: i32 = 0;
    while (true) {
        const rc = linux.wait4(@intCast(pid_rc), &raw, 0, null);
        if (cap.ok(rc)) break;
        if (linux.errno(rc) != .INTR) return -1;
    }
    const status: u32 = @bitCast(raw);
    if (linux.W.IFEXITED(status)) return linux.W.EXITSTATUS(status);
    return 128 + @as(i32, @intCast(@intFromEnum(linux.W.TERMSIG(status))));
}

fn rootOwned(path: [*:0]const u8, kind: u32) bool {
    var st: linux.Statx = undefined;
    if (!cap.ok(linux.statx(linux.AT.FDCWD, path, linux.AT.SYMLINK_NOFOLLOW, .{ .UID = true, .TYPE = true, .MODE = true }, &st)))
        return false;
    return st.uid == 0 and (st.mode & linux.S.IFMT) == kind;
}

/// /var/guix/profiles/system -> system-N-link -> /gnu/store/<hash>-system, both links root's.
fn systemProfileTarget(out: *[256]u8) ?[]const u8 {
    var link_buf: [256]u8 = undefined;
    const rc1 = linux.readlink("/var/guix/profiles/system", &link_buf, link_buf.len);
    if (!cap.ok(rc1) or rc1 >= link_buf.len) return null;
    var gen_buf: [256]u8 = undefined;
    const gen = if (link_buf[0] == '/')
        std.fmt.bufPrintSentinel(&gen_buf, "{s}", .{link_buf[0..rc1]}, 0) catch return null
    else
        std.fmt.bufPrintSentinel(&gen_buf, "/var/guix/profiles/{s}", .{link_buf[0..rc1]}, 0) catch return null;
    const rc2 = linux.readlink(gen, out, out.len);
    if (!cap.ok(rc2) or rc2 >= out.len) return null;
    return out[0..rc2];
}

fn executeAction(cfg: Config, action: cap.ActionId, args: []const u8, client_fd: i32) ?[]const u8 {
    switch (action) {
        .root_system_switch => {
            const sw = cap.parseSystemSwitchArgs(args) orelse
                return "args must be '/gnu/store/<hash>-activate-system.scm /gnu/store/<hash>-system'";
            if (cfg.dry_run) return null;
            var p_buf: [256]u8 = undefined;
            const pz = std.fmt.bufPrintSentinel(&p_buf, "{s}", .{sw.program}, 0) catch return "path error";
            if (!rootOwned(pz, linux.S.IFREG)) return "activate program missing, not root-owned or not a regular file";
            var s_buf: [256]u8 = undefined;
            const sz = std.fmt.bufPrintSentinel(&s_buf, "{s}", .{sw.system}, 0) catch return "path error";
            if (!rootOwned(sz, linux.S.IFDIR)) return "system missing, not root-owned or not a directory";
            // Clear stale m1n1 staging files before bootloader install (matching switch.bb).
            _ = linux.unlink("/boot/efi/m1n1/boot.bin.old");
            _ = linux.unlink("/boot/efi/m1n1/boot.bin.new");
            const argv = [_:null]?[*:0]const u8{ pz, null };
            if (runCmd(&argv, client_fd) != 0) return "activation failed";
            // The token names this system, but the program already ran as root, so this catches a
            // mis-landed activation (reported from root, out of a same-uid caller's reach), not a hostile one.
            var r_buf: [256]u8 = undefined;
            const landed = systemProfileTarget(&r_buf) orelse return "activation ran but /var/guix/profiles/system does not resolve";
            if (!std.mem.eql(u8, landed, sw.system)) {
                logMsg("root_system_switch: {s} switched to {s}, not the approved {s}", .{ sw.program, landed, sw.system });
                return "activation switched to a different system than the one approved";
            }
            return null;
        },
        .root_herd_op => {
            if (!isAllowedHerdOp(args)) return "herd op or service not allowlisted";
            if (cfg.dry_run) return null;
            var it = std.mem.tokenizeScalar(u8, args, ' ');
            const op = it.next().?;
            const svc = it.next().?;
            var op_z: [32]u8 = undefined;
            var svc_z: [64]u8 = undefined;
            const op_s = std.fmt.bufPrintSentinel(&op_z, "{s}", .{op}, 0) catch return "bad op";
            const svc_s = std.fmt.bufPrintSentinel(&svc_z, "{s}", .{svc}, 0) catch return "bad svc";
            const argv = [_:null]?[*:0]const u8{ "/run/current-system/profile/bin/herd", op_s, svc_s, null };
            if (runCmd(&argv, null) != 0) return "herd failed";
            return null;
        },
        .root_firewall_apply => {
            // Matches modules/engstrand/system/firewall.scm (legacy iptables/ip6tables via familiar-firewall).
            if (!std.mem.eql(u8, args, "reload") and !std.mem.eql(u8, args, "restart"))
                return "only reload/restart allowed for familiar-firewall";
            if (cfg.dry_run) return null;
            const argv = [_:null]?[*:0]const u8{ "/run/current-system/profile/bin/herd", "restart", "familiar-firewall", null };
            if (runCmd(&argv, null) != 0) return "firewall restart failed";
            return null;
        },
        .root_log_read => {
            if (!isAllowedLogPath(args)) return "log path not allowlisted";
            if (cfg.dry_run) return null;
            return streamLog(args, client_fd);
        },
        else => return "action not handled by cap-execd",
    }
}

pub fn main(init: std.process.Init.Minimal) !void {
    var cfg = Config{};
    var args_buf: [32][:0]const u8 = undefined;
    var argc: usize = 0;
    var it = std.process.Args.Iterator.init(init.args);
    _ = it.skip();
    while (it.next()) |a| {
        if (argc == args_buf.len) return error.Usage;
        args_buf[argc] = a;
        argc += 1;
    }
    var i: usize = 0;
    while (i < argc) : (i += 1) {
        const a = args_buf[i];
        if (std.mem.eql(u8, a, "--allow-mock-tokens")) {
            cfg.allow_mock = true;
            continue;
        }
        if (std.mem.eql(u8, a, "--dry-run")) {
            cfg.dry_run = true;
            continue;
        }
        if (i + 1 >= argc) return error.Usage;
        const v = args_buf[i + 1];
        i += 1;
        if (std.mem.eql(u8, a, "--socket")) {
            cfg.socket_path = v;
        } else if (std.mem.eql(u8, a, "--pubkey")) {
            cfg.pubkey_path = v;
        } else if (std.mem.eql(u8, a, "--uid")) {
            cfg.uid = try std.fmt.parseInt(u32, v, 10);
        } else return error.Usage;
    }

    cap.setNonDumpable();
    // A client that hangs up mid-output costs its own request, not the daemon.
    setSigpipe(linux.SIG.IGN);

    // Ensure parent dir exists.
    if (std.mem.lastIndexOfScalar(u8, cfg.socket_path, '/')) |slash| {
        if (slash > 0) {
            var d_buf: [256]u8 = undefined;
            if (std.fmt.bufPrintSentinel(&d_buf, "{s}", .{cfg.socket_path[0..slash]}, 0)) |dz| {
                _ = linux.mkdir(dz, 0o755);
            } else |_| {}
        }
    }

    const s_rc = linux.socket(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.CLOEXEC, 0);
    if (!cap.ok(s_rc)) return error.SocketFailed;
    const sock: i32 = @intCast(s_rc);
    defer _ = linux.close(sock);

    var addr = linux.sockaddr.un{ .path = @splat(0) };
    if (cfg.socket_path.len >= addr.path.len) return error.PathTooLong;
    @memcpy(addr.path[0..cfg.socket_path.len], cfg.socket_path);
    _ = linux.unlink(cfg.socket_path);
    if (!cap.ok(linux.bind(sock, @ptrCast(&addr), @sizeOf(linux.sockaddr.un)))) return error.BindFailed;
    if (!cap.ok(linux.listen(sock, 16))) return error.ListenFailed;
    _ = linux.chmod(cfg.socket_path, 0o666);

    var verifier = cap.CapVerifier{
        .pubkey = @splat(0),
        .allow_mock = cfg.allow_mock,
    };

    logMsg("listening on {s} (uid={d}, dry_run={})", .{ cfg.socket_path, cfg.uid, cfg.dry_run });
    while (true) {
        const c_rc = linux.accept4(sock, null, null, linux.SOCK.CLOEXEC);
        if (!cap.ok(c_rc)) continue;
        const c: i32 = @intCast(c_rc);
        defer _ = linux.close(c);

        var peer = cap.inspectPeer(c) orelse {
            _ = writeAll(c, "refused: peer inspection failed\n");
            continue;
        };
        defer peer.deinit();
        if (peer.uid != cfg.uid and peer.uid != 0) {
            _ = writeAll(c, "refused: unauthorized uid\n");
            continue;
        }

        const pk = cap.loadPubkeyFile(cfg.pubkey_path) orelse {
            _ = writeAll(c, "refused: biogate pubkey unavailable\n");
            continue;
        };
        verifier.pubkey = pk;

        var buf: [2048]u8 = undefined;
        const line = readLine(c, &buf) orelse {
            _ = writeAll(c, "refused: empty line\n");
            continue;
        };
        // Grammar: <384-hex-token> <action_name> <canonical_args>
        const sp1 = std.mem.indexOfScalar(u8, line, ' ') orelse {
            _ = writeAll(c, "refused: bad grammar\n");
            continue;
        };
        const tok_hex = line[0..sp1];
        const rest1 = line[sp1 + 1 ..];
        const sp2 = std.mem.indexOfScalar(u8, rest1, ' ');
        const act_name = if (sp2) |idx| rest1[0..idx] else rest1;
        const act_args = if (sp2) |idx| rest1[idx + 1 ..] else "";

        const action = cap.ActionId.fromName(act_name) orelse {
            _ = writeAll(c, "refused: unknown action\n");
            continue;
        };
        const tok = cap.decodeTokenHex(tok_hex) orelse {
            _ = writeAll(c, "refused: malformed token\n");
            continue;
        };
        const expected_hash = cap.computeArgsHash(action, act_args);
        const ucred = cap.Ucred{ .pid = peer.pid, .uid = peer.uid, .gid = peer.gid };
        if (verifier.verifyAndConsume(&tok, ucred, peer.pid_starttime, peer.exe_sha256, action, expected_hash, cap.boottimeNs())) |why| {
            var rbuf: [160]u8 = undefined;
            const msg = std.fmt.bufPrint(&rbuf, "refused: {s}\n", .{why}) catch "refused\n";
            _ = writeAll(c, msg);
            continue;
        }
        if (executeAction(cfg, action, act_args, c)) |why| {
            var rbuf: [160]u8 = undefined;
            const msg = std.fmt.bufPrint(&rbuf, "refused: {s}\n", .{why}) catch "refused\n";
            _ = writeAll(c, msg);
            continue;
        }
        _ = writeAll(c, "ok\n");
    }
}

test "cap-execd path and allowlist validators" {
    const t = std.testing;
    try t.expect(isAllowedHerdOp("restart tailscaled"));
    try t.expect(isAllowedHerdOp("stop roder"));
    try t.expect(!isAllowedHerdOp("stop ssh-daemon"));
    try t.expect(!isAllowedHerdOp("restart roder extra"));
    try t.expect(isAllowedLogPath("/var/log/roder.log"));
    try t.expect(isAllowedLogPath("/var/log/j313-schedd.log"));
    try t.expect(!isAllowedLogPath("/etc/shadow"));
}
