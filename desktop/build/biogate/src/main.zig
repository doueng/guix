//! biogate — Root-owned Touch ID & WebAuthn capability minter.
//!
//! Mints single-use 192-byte Ed25519 CapTokenV1 capabilities bound via
//! SO_PEERPIDFD to (uid, pid, pid_starttime, exe_sha256, action_id, args_sha256).
//! Backends: direct /dev/sep-bio (Aurora ABI v5), iPhone WebAuthn (:8444),
//! password fallback, and mock-sensor for test-display verification.
const std = @import("std");
const linux = std.os.linux;
const cap = @import("cap.zig");
const sep_bio = @import("sep_bio.zig");
const webauthn = @import("webauthn.zig");
const policy = @import("cap_policy_malm");
const sao = @import("sao_session_malm");

const trust_words = [_][]const u8{
    "amber",  "anchor", "birch",  "cedar",  "cinder", "cobalt", "copper", "coral",
    "drift",  "ember",  "falcon", "fjord",  "flint",  "garnet", "glade",  "granite",
    "harbor", "hazel",  "indigo", "jasper", "kelp",   "larch",  "lichen", "linden",
    "maple",  "meadow", "nickel", "ochre",  "osprey", "pebble", "quartz", "summit",
};

const max_sao_exes = 2;

/// The SHA-256 of a pinned executable, keyed by the file it resolved to, so an
/// unchanged pin is not rehashed on every connection.
const ExeCache = struct {
    valid: bool = false,
    dev_major: u32 = 0,
    dev_minor: u32 = 0,
    ino: u64 = 0,
    size: u64 = 0,
    mtime_sec: i64 = 0,
    sha256: [32]u8 = @splat(0),
};

/// Hash of the file PATH resolves to now. Resolving on each call is what lets a
/// pin like /run/current-system/profile/bin/segel admit the segel a switch
/// installed, which segel-session moves onto at its next restart.
fn pinnedExeSha256(path: [:0]const u8, cache: *ExeCache) ?[32]u8 {
    const rc = linux.open(path, .{ .ACCMODE = .RDONLY, .CLOEXEC = true }, 0);
    if (!cap.ok(rc)) return null;
    const fd: i32 = @intCast(rc);
    defer _ = linux.close(fd);
    var st: linux.Statx = undefined;
    if (!cap.ok(linux.statx(fd, "", linux.AT.EMPTY_PATH, .{ .INO = true, .SIZE = true, .MTIME = true }, &st))) return null;
    const c = cache.*;
    if (c.valid and c.ino == st.ino and c.dev_major == st.dev_major and c.dev_minor == st.dev_minor and
        c.size == st.size and c.mtime_sec == st.mtime.sec) return c.sha256;
    const h = cap.hashFdSha256(fd) orelse return null;
    cache.* = .{ .valid = true, .dev_major = st.dev_major, .dev_minor = st.dev_minor, .ino = st.ino, .size = st.size, .mtime_sec = st.mtime.sec, .sha256 = h };
    return h;
}

const DaemonConfig = struct {
    run_dir: []const u8 = "/run/biogate",
    uid: u32 = 1000,
    /// bio-ssh-agent's own uid, which may ask for signatures and nothing else.
    agent_uid: ?u32 = null,
    sep_device: [:0]const u8 = "/dev/sep-bio",
    sep_rearm: [:0]const u8 = "/dev/sep-bio-rearm",
    mock_sensor: ?[:0]const u8 = null,
    /// Executables allowed to hold the SAO slot (none set: any binary). Paths, not
    /// hashes, so a pin through /run/current-system follows each system switch.
    sao_exes: [max_sao_exes][:0]const u8 = undefined,
    sao_exes_len: usize = 0,
    webauthn_port: u16 = 0, // e.g. 8767 for Tailscale Serve :8446
    webauthn_rp_id: []const u8 = "asahi-guix.tailbf68ad.ts.net",
    webauthn_origin: []const u8 = "https://asahi-guix.tailbf68ad.ts.net:8446",
    passkey_path: [:0]const u8 = "/var/lib/touchid/passkey",
    /// Hex Ed25519 key the agents gateway's phones sign approvals with; none set: no such route.
    approval_key_path: ?[:0]const u8 = null,
    timeout_ms: u64 = 15000,
    boot_pw_cleared: bool = false,
    /// linux-pam's unix_chkpwd and the account it checks; `biogate rearm` is refused without both.
    password_check: ?[:0]const u8 = null,
    password_user: ?[:0]const u8 = null,
};

fn logMsg(comptime fmt: []const u8, args: anytype) void {
    if (@import("builtin").is_test) return;
    var buf: [512]u8 = undefined;
    const line = std.fmt.bufPrint(&buf, "biogate: " ++ fmt ++ "\n", args) catch return;
    _ = linux.write(2, line.ptr, line.len);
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
        if (std.mem.indexOfScalar(u8, buf[0..n], '\n')) |nl| {
            return std.mem.trimEnd(u8, buf[0..nl], "\r");
        }
    }
    if (n == 0) return null;
    return std.mem.trimEnd(u8, buf[0..n], "\r\n");
}

/// Longest password unix_chkpwd reads, without its NUL.
const max_password = 511;

/// Ask unix_chkpwd whether PW is USER's password, so every hash the system uses works.
fn checkPassword(checker: [:0]const u8, user: [:0]const u8, pw: []const u8) !void {
    var fds: [2]i32 = undefined;
    if (!cap.ok(linux.pipe2(&fds, .{ .CLOEXEC = true }))) return error.PasswordCheckFailed;
    const pid_rc = linux.fork();
    if (pid_rc == 0) {
        _ = linux.dup2(fds[0], 0);
        const argv = [_:null]?[*:0]const u8{ checker.ptr, user.ptr, "nonull", null };
        const envp = [_:null]?[*:0]const u8{};
        _ = linux.execve(checker.ptr, &argv, &envp);
        linux.exit_group(127);
    }
    _ = linux.close(fds[0]);
    if (!cap.ok(pid_rc)) {
        _ = linux.close(fds[1]);
        return error.PasswordCheckFailed;
    }
    // Fits the pipe, so this cannot block on a checker that never reads.
    const sent = writeAll(fds[1], pw) and writeAll(fds[1], "\x00");
    _ = linux.close(fds[1]);
    var raw: i32 = 0;
    while (true) {
        const rc = linux.wait4(@intCast(pid_rc), &raw, 0, null);
        if (cap.ok(rc)) break;
        if (linux.errno(rc) != .INTR) return error.PasswordCheckFailed;
    }
    const status: u32 = @bitCast(raw);
    if (!linux.W.IFEXITED(status)) return error.PasswordCheckFailed;
    const pam_auth_err = 7;
    switch (linux.W.EXITSTATUS(status)) {
        0 => if (!sent) return error.PasswordCheckFailed,
        pam_auth_err => return error.WrongPassword,
        else => |code| {
            logMsg("{s} exited {d} for {s}", .{ checker, code, user });
            return error.PasswordCheckFailed;
        },
    }
}

fn makeUnixListener(path: [*:0]const u8, mode: linux.mode_t) !i32 {
    const s_rc = linux.socket(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.CLOEXEC | linux.SOCK.NONBLOCK, 0);
    if (!cap.ok(s_rc)) return error.SocketFailed;
    const s: i32 = @intCast(s_rc);
    errdefer _ = linux.close(s);

    var addr = linux.sockaddr.un{ .path = @splat(0) };
    const plen = std.mem.len(path);
    if (plen >= addr.path.len) return error.PathTooLong;
    @memcpy(addr.path[0..plen], path[0..plen]);
    _ = linux.unlink(path);
    if (!cap.ok(linux.bind(s, @ptrCast(&addr), @sizeOf(linux.sockaddr.un)))) return error.BindFailed;
    if (!cap.ok(linux.listen(s, 16))) return error.ListenFailed;
    _ = linux.chmod(path, mode);
    return s;
}

fn makeTcpLoopbackListener(port: u16) !i32 {
    const s_rc = linux.socket(linux.AF.INET, linux.SOCK.STREAM | linux.SOCK.CLOEXEC | linux.SOCK.NONBLOCK, 0);
    if (!cap.ok(s_rc)) return error.SocketFailed;
    const s: i32 = @intCast(s_rc);
    errdefer _ = linux.close(s);

    const one: i32 = 1;
    _ = linux.setsockopt(s, linux.SOL.SOCKET, linux.SO.REUSEADDR, @ptrCast(&one), @sizeOf(i32));
    var addr = linux.sockaddr.in{
        .port = std.mem.nativeToBig(u16, port),
        .addr = std.mem.nativeToBig(u32, 0x7f000001), // 127.0.0.1
    };
    if (!cap.ok(linux.bind(s, @ptrCast(&addr), @sizeOf(linux.sockaddr.in)))) return error.BindFailed;
    if (!cap.ok(linux.listen(s, 8))) return error.ListenFailed;
    return s;
}

fn writeAtomicFile(dir: []const u8, name: []const u8, content: []const u8, mode: linux.mode_t) !void {
    var tmp_buf: [512]u8 = undefined;
    var dst_buf: [512]u8 = undefined;
    const tmp = try std.fmt.bufPrintSentinel(&tmp_buf, "{s}/.{s}.tmp", .{ dir, name }, 0);
    const dst = try std.fmt.bufPrintSentinel(&dst_buf, "{s}/{s}", .{ dir, name }, 0);

    const rc = linux.open(tmp, .{ .ACCMODE = .WRONLY, .CREAT = true, .TRUNC = true, .CLOEXEC = true }, mode);
    if (!cap.ok(rc)) return error.OpenFailed;
    const fd: i32 = @intCast(rc);
    const wrote = writeAll(fd, content);
    _ = linux.fchmod(fd, mode);
    _ = linux.close(fd);
    if (!wrote) {
        _ = linux.unlink(tmp);
        return error.WriteFailed;
    }
    if (!cap.ok(linux.rename(tmp, dst))) {
        _ = linux.unlink(tmp);
        return error.RenameFailed;
    }
}

fn generateTrustPhrase(out: *[48]u8) []const u8 {
    var rnd: [2]u8 = .{ 0, 0 };
    cap.fillRandom(&rnd) catch {};
    const w1 = trust_words[rnd[0] % trust_words.len];
    const w2 = trust_words[rnd[1] % trust_words.len];
    return std.fmt.bufPrint(out, "{s}-{s}", .{ w1, w2 }) catch "amber-cedar";
}

/// The values of `k=v;k=v` args, when they are exactly KEYS in order and none is empty.
fn boundValues(comptime keys: []const []const u8, args: []const u8) ?[keys.len][]const u8 {
    var out: [keys.len][]const u8 = undefined;
    var it = std.mem.splitScalar(u8, args, ';');
    for (keys, &out) |key, *value| {
        const rest = std.mem.cutPrefix(u8, it.next() orelse return null, key) orelse return null;
        value.* = std.mem.cutPrefix(u8, rest, "=") orelse return null;
        if (value.len == 0) return null;
    }
    return if (it.next() == null) out else null;
}

/// VALUE as printable ASCII in at most buf.len bytes, with "..." where text was dropped.
fn clipValue(value: []const u8, keep: enum { head, tail }, buf: *[32]u8) []const u8 {
    const dots = "...";
    const n = @min(value.len, buf.len);
    const kept = if (keep == .head) value[0..n] else value[value.len - n ..];
    for (kept, buf[0..n]) |ch, *b| b.* = if (std.ascii.isPrint(ch)) ch else '?';
    if (n < value.len) @memcpy(if (keep == .head) buf[n - dots.len .. n] else buf[0..dots.len], dots);
    return buf[0..n];
}

/// "<verb> on <host>: <what>". The host comes first and keeps its end: the overlay cuts long lines
/// on the right, and the end of a name ("paypal.com.evil.example") says whose site it is.
fn formatHostSummary(out: []u8, verb: []const u8, host: []const u8, what: []const u8) []const u8 {
    var host_buf: [32]u8 = undefined;
    var what_buf: [32]u8 = undefined;
    return std.fmt.bufPrint(out, "{s} on {s}: {s}", .{ verb, clipValue(host, .tail, &host_buf), clipValue(what, .head, &what_buf) }) catch verb;
}

/// Format structured human-readable action summary (never freeform caller prose).
fn formatActionSummary(action: cap.ActionId, args: []const u8, out: []u8) []const u8 {
    const safe_len = @min(args.len, 64);
    var clean: [64]u8 = undefined;
    for (args[0..safe_len], 0..) |ch, i| {
        clean[i] = if (ch >= 0x20 and ch <= 0x7e and ch != '\n' and ch != '\r') ch else '?';
    }
    const arg_view = clean[0..safe_len];
    return switch (action) {
        .root_reboot => std.fmt.bufPrint(out, "Reboot laptop and arm auto-login", .{}) catch "reboot",
        // The program's full hash is what make switch prints for the human to compare: it names the
        // code that runs as root, and the SAO line has room for one 32-char hash, not two paths.
        .root_system_switch => if (cap.parseSystemSwitchArgs(args)) |sw|
            std.fmt.bufPrint(out, "Switch system: {s}", .{sw.programHash()}) catch "system switch"
        else
            "system switch (malformed args)",
        .root_firewall_apply => std.fmt.bufPrint(out, "Apply iptables firewall ({s})", .{arg_view}) catch "firewall",
        .root_herd_op => std.fmt.bufPrint(out, "Shepherd service op: {s}", .{arg_view}) catch "herd op",
        .root_roder_grab => std.fmt.bufPrint(out, "Roder input grab: {s}", .{arg_view}) catch "roder grab",
        .root_log_read => std.fmt.bufPrint(out, "Read root log: {s}", .{arg_view}) catch "log read",
        .segel_unlock => std.fmt.bufPrint(out, "Unlock desktop session", .{}) catch "unlock",
        .varv_vcs_push => std.fmt.bufPrint(out, "varv VCS push: {s}", .{arg_view}) catch "vcs push",
        .varv_local_access => std.fmt.bufPrint(out, "varv local/ secret access: {s}", .{arg_view}) catch "local access",
        .varv_net_egress => std.fmt.bufPrint(out, "varv network egress: {s}", .{arg_view}) catch "net egress",
        .varv_budget_override => std.fmt.bufPrint(out, "varv budget override: {s}", .{arg_view}) catch "budget",
        .ssh_sign => std.fmt.bufPrint(out, "SSH authentication: {s}", .{arg_view}) catch "ssh sign",
        .jj_commit_sign => std.fmt.bufPrint(out, "Sign jj commit: {s}", .{arg_view}) catch "jj sign",
        .cua_submit => if (boundValues(&.{ "action-label", "host", "state-hash", "task-id" }, args)) |v|
            formatHostSummary(out, "Agent submit", v[1], v[0])
        else
            "Agent submit (malformed args)",
        .cua_credential => if (boundValues(&.{ "host", "state-hash", "task-id", "vault-entry" }, args)) |v|
            formatHostSummary(out, "Agent login", v[0], v[3])
        else
            "Agent login (malformed args)",
        .cua_payment => if (boundValues(&.{ "amount", "host", "state-hash", "task-id" }, args)) |v|
            formatHostSummary(out, "Agent payment", v[1], v[0])
        else
            "Agent payment (malformed args)",
        .cua_live_control => if (boundValues(&.{ "task-id", "ttl-s" }, args)) |v| blk: {
            var ttl_buf: [32]u8 = undefined;
            var task_buf: [32]u8 = undefined;
            break :blk std.fmt.bufPrint(out, "Agent mouse and keyboard for {s} s: {s}", .{ clipValue(v[1], .head, &ttl_buf), clipValue(v[0], .head, &task_buf) }) catch "Agent mouse and keyboard";
        } else "Agent mouse and keyboard (malformed args)",
    };
}

const PendingVerdict = enum { waiting, webauthn_ok, denied };

const PendingRequest = struct {
    active: bool = false,
    req_id: u64 = 0,
    action: cap.ActionId = .root_herd_op,
    args_hash: [32]u8 = @splat(0),
    hash_hex: [64]u8 = @splat('0'),
    summary_buf: [160]u8 = @splat(0),
    summary_len: usize = 0,
    nonce: [16]u8 = @splat(0),
    challenge: [32]u8 = @splat(0),
    verdict: PendingVerdict = .waiting,

    fn summary(self: *const PendingRequest) []const u8 {
        return self.summary_buf[0..self.summary_len];
    }
};

fn loadPasskeyFile(path: [*:0]const u8) ?webauthn.PasskeyRecord {
    const rc = linux.open(path, .{ .ACCMODE = .RDONLY, .CLOEXEC = true }, 0);
    if (!cap.ok(rc)) return null;
    const fd: i32 = @intCast(rc);
    defer _ = linux.close(fd);
    var buf: [512]u8 = undefined;
    const n = linux.read(fd, &buf, buf.len);
    if (!cap.ok(n) or n == 0) return null;
    return webauthn.parsePasskey(buf[0..n]) catch null;
}

fn loadApprovalKey(path: [*:0]const u8) ?[32]u8 {
    const rc = linux.open(path, .{ .ACCMODE = .RDONLY, .CLOEXEC = true }, 0);
    if (!cap.ok(rc)) return null;
    const fd: i32 = @intCast(rc);
    defer _ = linux.close(fd);
    var buf: [80]u8 = undefined;
    const n = linux.read(fd, &buf, buf.len);
    if (!cap.ok(n)) return null;
    var key: [32]u8 = undefined;
    _ = std.fmt.hexToBytes(&key, std.mem.trim(u8, buf[0..n], " \r\n")) catch return null;
    return key;
}

/// What the phone signs, as agents-gw's bridges/biogate.zig lays it out: each field behind its length.
fn approvalBytes(out: []u8, id: []const u8, nonce: []const u8, host: []const u8, command: []const u8) ?[]u8 {
    const fields = [_][]const u8{ "agents-biogate-v1", "approve", id, nonce, host, command };
    var at: usize = 0;
    for (fields) |f| {
        if (at + 4 + f.len > out.len) return null;
        std.mem.writeInt(u32, out[at..][0..4], @intCast(f.len), .little);
        @memcpy(out[at + 4 ..][0..f.len], f);
        at += 4 + f.len;
    }
    return out[0..at];
}

fn savePasskeyFile(path: []const u8, rec: *const webauthn.PasskeyRecord) !void {
    const slash = std.mem.lastIndexOfScalar(u8, path, '/') orelse return error.BadPath;
    const dir = path[0..slash];
    const name = path[slash + 1 ..];
    var dir_z_buf: [512]u8 = undefined;
    const dir_z = try std.fmt.bufPrintSentinel(&dir_z_buf, "{s}", .{dir}, 0);
    _ = linux.mkdir(dir_z, 0o700);
    var ser_buf: [512]u8 = undefined;
    const ser = try webauthn.serializePasskey(rec, &ser_buf);
    try writeAtomicFile(dir, name, ser, 0o600);
}

fn constantTimeEql(a: []const u8, b: []const u8) bool {
    if (a.len != b.len) return false;
    var diff: u8 = 0;
    for (a, b) |x, y| diff |= x ^ y;
    return diff == 0;
}

fn writeJsonEscaped(dst: []u8, src: []const u8) []const u8 {
    var j: usize = 0;
    for (src) |ch| {
        if (ch == '"' or ch == '\\') {
            if (j + 2 > dst.len) break;
            dst[j] = '\\';
            dst[j + 1] = ch;
            j += 2;
        } else if (ch >= 0x20 and ch <= 0x7e) {
            if (j + 1 > dst.len) break;
            dst[j] = ch;
            j += 1;
        }
    }
    return dst[0..j];
}

const Daemon = struct {
    cfg: DaemonConfig,
    kp: cap.Ed25519.KeyPair,
    boot_gen: [8]u8,
    trust_phrase_buf: [48]u8 = undefined,
    trust_phrase_len: usize = 0,
    state: policy.BiogateState,
    next_req_id: u64 = 1,
    match_epoch: u64 = 0,
    req_sock: i32 = -1,
    sao_sock: i32 = -1,
    sao_client: i32 = -1,
    http_sock: i32 = -1,
    passkey: ?webauthn.PasskeyRecord = null,
    pending: PendingRequest = .{},
    /// Who holds sao_client and how much of a partial line sao_rx_buf holds;
    /// sao_client is open exactly while sao_state.held.
    sao_state: sao.SaoSession = .{},
    sao_rx_buf: [sao.rx_cap]u8 = @splat(0),
    sao_exe_cache: [max_sao_exes]ExeCache = @splat(.{}),

    /// Hashes the peer's executable only when a pin needs it: that takes up to a
    /// second for a large binary, during which no request is served.
    fn saoExeAllowed(self: *Daemon, client_fd: i32) bool {
        const n = self.cfg.sao_exes_len;
        if (n == 0) return true;
        var peer = cap.inspectPeer(client_fd) orelse return false;
        defer peer.deinit();
        for (self.cfg.sao_exes[0..n], self.sao_exe_cache[0..n]) |path, *cache| {
            const pin = pinnedExeSha256(path, cache) orelse continue;
            if (std.mem.eql(u8, &pin, &peer.exe_sha256)) return true;
        }
        return false;
    }

    fn trustPhrase(self: *const Daemon) []const u8 {
        return self.trust_phrase_buf[0..self.trust_phrase_len];
    }

    fn closeSaoClient(self: *Daemon) void {
        _ = linux.close(self.sao_client);
        self.sao_client = -1;
    }

    fn sendSao(self: *Daemon, msg: []const u8) void {
        if (!self.sao_state.held) return;
        if (!writeAll(self.sao_client, msg)) {
            sao.write_failed(&self.sao_state);
            self.closeSaoClient();
        }
    }

    /// Reads until EAGAIN, so a holder that left behind any number of unread lines
    /// still frees the slot within this one call.
    fn pollSaoClient(self: *Daemon) void {
        while (self.sao_state.held) {
            const start = self.sao_state.rx_len;
            const rc = linux.read(self.sao_client, self.sao_rx_buf[start..].ptr, sao.rx_room(self.sao_state));
            const s: isize = @bitCast(rc);
            // A peer that closes with SHOW/RESULT lines still unread resets the
            // socket (ECONNRESET) instead of sending EOF; both mean the holder is
            // gone, and keeping it would block the next compositor from the slot.
            const gone = s == 0 or (s < 0 and switch (linux.errno(rc)) {
                .AGAIN, .INTR => false,
                else => true,
            });
            if (gone) {
                sao.peer_gone(&self.sao_state);
                self.closeSaoClient();
                return;
            }
            if (s < 0) return;
            const total = start + rc;
            var end: usize = 0;
            while (std.mem.indexOfScalarPos(u8, self.sao_rx_buf[0..total], end, '\n')) |nl| {
                const line = std.mem.trimEnd(u8, self.sao_rx_buf[end..nl], "\r");
                if (std.mem.startsWith(u8, line, "CANCEL ")) {
                    _ = sao.cancel_line(&self.sao_state, std.fmt.parseInt(u64, line[7..], 10) catch 0);
                }
                end = nl + 1;
            }
            if (!sao.rx_read(&self.sao_state, rc, end)) {
                logMsg("evicted SAO holder: a line filled the {d}-byte buffer without a newline", .{sao.rx_cap});
                self.closeSaoClient();
                return;
            }
            const rest = self.sao_state.rx_len;
            if (end > 0 and rest > 0) std.mem.copyForwards(u8, self.sao_rx_buf[0..rest], self.sao_rx_buf[end..total]);
        }
    }

    fn pumpHttpAndSao(self: *Daemon) void {
        self.acceptSaoIfReady();
        self.pollSaoClient();
        if (self.http_sock >= 0) {
            while (true) {
                const c_rc = linux.accept4(self.http_sock, null, null, linux.SOCK.CLOEXEC);
                if (!cap.ok(c_rc)) break;
                self.handleHttpConnection(@intCast(c_rc));
            }
        }
    }

    fn acceptSaoIfReady(self: *Daemon) void {
        if (self.sao_sock < 0) return;
        const c_rc = linux.accept4(self.sao_sock, null, null, linux.SOCK.CLOEXEC | linux.SOCK.NONBLOCK);
        if (!cap.ok(c_rc)) return;
        const c: i32 = @intCast(c_rc);
        const peer = cap.peerCred(c) orelse {
            _ = linux.close(c);
            return;
        };
        // Hashing a pinned binary is skipped for a peer whose uid is refused anyway.
        const exe_ok = sao.uid_allowed(peer.uid, self.cfg.uid) and self.saoExeAllowed(c);
        // Reading first frees a slot whose holder has gone, so only a live one refuses.
        self.pollSaoClient();
        const pid: u32 = @bitCast(peer.pid);
        // A live holder keeps the slot (sao_session.malm's no-hijack), so a test segel or
        // another process running the pinned binary cannot take the trust phrase.
        const verdict = sao.peer_connect(&self.sao_state, peer.uid, self.cfg.uid, exe_ok, pid);
        switch (verdict) {
            sao.admit => {},
            sao.refuse_uid => logMsg("refused sao.sock peer uid={d}", .{peer.uid}),
            sao.refuse_exe => logMsg("refused sao.sock peer pid={d}: executable is not a pinned --sao-exe", .{peer.pid}),
            else => logMsg("refused sao.sock peer pid={d}: slot held", .{peer.pid}),
        }
        if (verdict != sao.admit) {
            _ = linux.close(c);
            return;
        }
        self.sao_client = c;
        var hello: [128]u8 = undefined;
        const line = std.fmt.bufPrint(&hello, "HELLO {s}\n", .{self.trustPhrase()}) catch return;
        self.sendSao(line);
        logMsg("SAO compositor connected (pid={d})", .{peer.pid});
    }

    /// Query the mock-sensor UNIX socket for deterministic automated tests.
    /// Protocol: biogate sends `PROMPT <req_id> <action> <hash8> <summary>\n`,
    /// mock sensor replies `MATCH\n`, `PW_OK\n`, `FAIL\n`, or `DENY\n`. `MATCH <ns>\n` is a
    /// finger that landed <ns> after the prompt, whatever the real clock says, so a test of
    /// the settle guard neither waits for it nor races it.
    fn awaitMockSensor(self: *Daemon, req_id: u64, action: cap.ActionId, hash8: []const u8, summary: []const u8) ?cap.AuthMethod {
        const sock_path = self.cfg.mock_sensor orelse return null;
        const s_rc = linux.socket(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.CLOEXEC, 0);
        if (!cap.ok(s_rc)) return null;
        const fd: i32 = @intCast(s_rc);
        defer _ = linux.close(fd);

        var addr = linux.sockaddr.un{ .path = @splat(0) };
        const plen = sock_path.len;
        if (plen >= addr.path.len) return null;
        @memcpy(addr.path[0..plen], sock_path);
        if (!cap.ok(linux.connect(fd, @ptrCast(&addr), @sizeOf(linux.sockaddr.un)))) return null;

        const tv = linux.timeval{ .sec = @intCast(@max(self.cfg.timeout_ms / 1000, 1)), .usec = 0 };
        _ = linux.setsockopt(fd, linux.SOL.SOCKET, linux.SO.RCVTIMEO, @ptrCast(&tv), @sizeOf(linux.timeval));

        var req_buf: [256]u8 = undefined;
        const prompt = std.fmt.bufPrint(&req_buf, "PROMPT {d} {s} {s} {s}\n", .{ req_id, action.name(), hash8, summary }) catch return null;
        if (!writeAll(fd, prompt)) return null;

        var reply_buf: [64]u8 = undefined;
        const reply = readLine(fd, &reply_buf) orelse return null;
        const landed_ns: ?u64 = if (std.mem.cutPrefix(u8, reply, "MATCH ")) |ns|
            std.fmt.parseInt(u64, ns, 10) catch return null
        else
            null;
        // Advance Malm clock to actual CLOCK_BOOTTIME before checking 500ms settle guard!
        const now_ns = if (landed_ns) |ns| self.state.shown_at_ns +| ns else cap.boottimeNs();
        if (now_ns > self.state.now_ns) {
            const dt = @min(now_ns - self.state.now_ns, 60_000_000_000);
            policy.advance_clock(&self.state, dt);
        }
        if (landed_ns != null or std.mem.eql(u8, reply, "MATCH")) {
            // Validate settle-before-arm guard through Malm-verified biometric_match!
            if (!policy.biometric_match(&self.state, @backingInt(cap.AuthMethod.touchid_sep))) {
                logMsg("mock MATCH rejected by Malm policy (settle guard or lockout)", .{});
                return null;
            }
            return .mock_test;
        }
        if (std.mem.eql(u8, reply, "PW_OK")) {
            if (!policy.password_ok(&self.state)) return null;
            return .pam_password;
        }
        if (std.mem.eql(u8, reply, "FAIL")) {
            _ = policy.biometric_fail(&self.state);
            return null;
        }
        return null;
    }

    /// End a Touch ID lockout with the account password. The driver does not check the
    /// password: its first re-arm seals its key record with whatever it is given, so nothing
    /// unverified may reach it. While nothing is locked the password is not checked either,
    /// which leaves this socket no password oracle.
    fn handleRearm(self: *Daemon, client_fd: i32, pw_hex: []const u8) void {
        const why = self.rearm(pw_hex) catch |e| {
            logMsg("rearm refused: {s}", .{@errorName(e)});
            var out: [96]u8 = undefined;
            _ = writeAll(client_fd, std.fmt.bufPrint(&out, "DENIED {s}\n", .{@errorName(e)}) catch "DENIED\n");
            return;
        };
        logMsg("rearm: {s}", .{why});
        var out: [96]u8 = undefined;
        _ = writeAll(client_fd, std.fmt.bufPrint(&out, "OK {s}\n", .{why}) catch "OK\n");
    }

    fn rearm(self: *Daemon, pw_hex: []const u8) ![]const u8 {
        const checker = self.cfg.password_check orelse return error.NoPasswordCheck;
        const user = self.cfg.password_user orelse return error.NoPasswordCheck;

        var pw_buf: [max_password]u8 = undefined;
        defer std.crypto.secureZero(u8, &pw_buf);
        const pw = cap.decodeHex(pw_hex, &pw_buf) orelse return error.BadPassword;
        if (pw.len == 0 or std.mem.indexOfScalar(u8, pw, 0) != null) return error.BadPassword;

        // A mock sensor has no SEP behind it, so only biogate's own lockout applies.
        var dev_opt: ?sep_bio.AppleSepDevice = null;
        if (self.cfg.mock_sensor == null) dev_opt = try sep_bio.AppleSepDevice.open(self.cfg.sep_device, self.cfg.sep_rearm);
        defer if (dev_opt) |*d| d.close();

        const sep_locked = if (dev_opt) |*d| (try d.lockoutState()).locked != 0 else false;
        if (!self.state.locked_out and !sep_locked) return "not locked";

        checkPassword(checker, user, pw) catch |e| {
            // Same cost per guess as a wrong password at sudo.
            const ts = linux.timespec{ .sec = 2, .nsec = 0 };
            _ = linux.nanosleep(&ts, null);
            return e;
        };
        if (dev_opt) |*d| {
            try d.rearm(pw);
            if ((try d.lockoutState()).locked != 0) return error.StillLocked;
        }
        policy.password_rearm(&self.state);
        return "rearmed";
    }

    fn handleReqConnection(self: *Daemon, client_fd: i32) void {
        defer _ = linux.close(client_fd);
        const tv = linux.timeval{ .sec = 2, .usec = 0 };
        _ = linux.setsockopt(client_fd, linux.SOL.SOCKET, linux.SO.RCVTIMEO, @ptrCast(&tv), @sizeOf(linux.timeval));

        var peer = cap.inspectPeer(client_fd) orelse {
            _ = writeAll(client_fd, "DENIED peer inspection failed\n");
            return;
        };
        defer peer.deinit();
        const owner = peer.uid == self.cfg.uid or peer.uid == 0;
        if (!owner and peer.uid != self.cfg.agent_uid) {
            _ = writeAll(client_fd, "DENIED unauthorized uid\n");
            return;
        }

        var line_buf: [2048]u8 = undefined;
        defer std.crypto.secureZero(u8, &line_buf); // a REARM line holds the password
        const line = readLine(client_fd, &line_buf) orelse {
            _ = writeAll(client_fd, "DENIED empty request\n");
            return;
        };
        // Grammar: REQ <action_name> <ttl_s> <args_hex>, or REARM <password_hex>
        var it = std.mem.tokenizeScalar(u8, line, ' ');
        const verb = it.next() orelse {
            _ = writeAll(client_fd, "DENIED bad grammar\n");
            return;
        };
        if (owner and std.mem.eql(u8, verb, "REARM")) {
            self.handleRearm(client_fd, it.next() orelse "");
            return;
        }
        if (!std.mem.eql(u8, verb, "REQ")) {
            _ = writeAll(client_fd, "DENIED unknown verb\n");
            return;
        }
        const act_name = it.next() orelse {
            _ = writeAll(client_fd, "DENIED missing action\n");
            return;
        };
        const action = cap.ActionId.fromName(act_name) orelse {
            _ = writeAll(client_fd, "DENIED unknown action\n");
            return;
        };
        if (!owner and action != .ssh_sign and action != .jj_commit_sign) {
            _ = writeAll(client_fd, "DENIED action not allowed for this uid\n");
            return;
        }
        const ttl_str = it.next() orelse {
            _ = writeAll(client_fd, "DENIED missing ttl\n");
            return;
        };
        const ttl_s = std.fmt.parseInt(u64, ttl_str, 10) catch {
            _ = writeAll(client_fd, "DENIED bad ttl\n");
            return;
        };
        if (ttl_s == 0 or ttl_s > 15) {
            _ = writeAll(client_fd, "DENIED ttl out of bounds (1..15)\n");
            return;
        }
        const args_hex = it.next() orelse "";
        var args_buf: [1024]u8 = undefined;
        const args_bytes = if (args_hex.len == 0)
            args_buf[0..0]
        else
            cap.decodeHex(args_hex, &args_buf) orelse {
                _ = writeAll(client_fd, "DENIED bad args hex\n");
                return;
            };

        // A prompt for a switch must name a whole build, so a malformed one never reaches the human.
        if (action == .root_system_switch and cap.parseSystemSwitchArgs(args_bytes) == null) {
            _ = writeAll(client_fd, "DENIED root_system_switch args must be '<activate-system.scm> <system>' store paths\n");
            return;
        }

        // Sync Malm clock to CLOCK_BOOTTIME and transition SAO via Malm state machine.
        self.state.now_ns = cap.boottimeNs();
        const req_id = self.next_req_id;
        self.next_req_id += 1;
        if (!policy.show_prompt(&self.state, req_id)) {
            _ = writeAll(client_fd, "DENIED sao busy or locked\n");
            return;
        }

        const args_hash = cap.computeArgsHash(action, args_bytes);
        var hash_hex: [64]u8 = undefined;
        _ = cap.encodeHex(&args_hash, &hash_hex);
        const hash8 = hash_hex[0..8];

        var sum_buf: [160]u8 = undefined;
        const summary = formatActionSummary(action, args_bytes, &sum_buf);

        var sao_msg: [320]u8 = undefined;
        if (std.fmt.bufPrint(&sao_msg, "SHOW {d} {s} {s} {s} {s} {s}\n", .{
            req_id, action.name(), action.riskLevel(), hash8, self.trustPhrase(), summary,
        })) |m| {
            self.sendSao(m);
        } else |_| {}

        // Publish pending request for concurrent iPhone Face ID WebAuthn approval.
        var req_nonce: [16]u8 = undefined;
        cap.fillRandom(&req_nonce) catch {};
        self.pending = .{
            .active = true,
            .req_id = req_id,
            .action = action,
            .args_hash = args_hash,
            .hash_hex = hash_hex,
            .summary_len = summary.len,
            .nonce = req_nonce,
            .challenge = webauthn.computeChallenge(req_nonce, args_hash),
            .verdict = .waiting,
        };
        @memcpy(self.pending.summary_buf[0..summary.len], summary);
        sao.clear_cancel(&self.sao_state);
        defer self.pending.active = false;

        // Attestation dispatch: mock sensor (testing) -> concurrent /dev/sep-bio + WebAuthn HTTP + SAO Cancel.
        var method_opt: ?cap.AuthMethod = null;
        if (self.cfg.mock_sensor != null) {
            method_opt = self.awaitMockSensor(req_id, action, hash8, summary);
        } else {
            var dev_opt: ?sep_bio.AppleSepDevice = null;
            if (!sep_bio.isLidClosed()) {
                if (sep_bio.AppleSepDevice.open(self.cfg.sep_device, self.cfg.sep_rearm)) |dev_c| {
                    dev_opt = dev_c;
                } else |_| {
                    logMsg("/dev/sep-bio unavailable for req {d}", .{req_id});
                }
            }
            defer if (dev_opt) |*d| d.close();

            const has_webauthn = self.http_sock >= 0 and self.passkey != null and action.allowsPhoneWebAuthn();
            if (dev_opt != null or has_webauthn) {
                var sep_armed = false;
                var sep_nonce: [sep_bio.SEP_BIO_NONCE_LEN]u8 = undefined;
                cap.fillRandom(&sep_nonce) catch {};
                // Allow a longer window (60s) when waiting exclusively on iPhone Face ID (e.g. lid closed).
                const eff_timeout_ms: u64 = if (dev_opt == null and has_webauthn) @max(self.cfg.timeout_ms, 60_000) else self.cfg.timeout_ms;
                const deadline_ns = cap.boottimeNs() + eff_timeout_ms * std.time.ns_per_ms;

                while (cap.boottimeNs() < deadline_ns) {
                    self.pumpHttpAndSao();

                    if (sao.cancelled(self.sao_state, req_id) or self.pending.verdict == .denied) {
                        if (sep_armed) if (dev_opt) |*d| d.cancel();
                        break;
                    }

                    const now_ns = cap.boottimeNs();
                    const settled = now_ns >= self.state.shown_at_ns + cap.settle_guard_ns;

                    if (self.pending.verdict == .webauthn_ok and settled) {
                        if (sep_armed) if (dev_opt) |*d| d.cancel();
                        self.state.now_ns = now_ns;
                        if (policy.biometric_match(&self.state, @backingInt(cap.AuthMethod.webauthn_phone))) {
                            method_opt = .webauthn_phone;
                        } else {
                            logMsg("WebAuthn matched but policy rejected (sao_state={d}, boot_pw_cleared={}, locked_out={})", .{
                                self.state.sao_state, self.state.boot_pw_cleared, self.state.locked_out,
                            });
                        }
                        break;
                    }

                    if (settled and !sep_armed) {
                        if (dev_opt) |*d| {
                            d.startVerify(sep_nonce) catch |e| switch (e) {
                                error.LockedOut => {
                                    self.state.locked_out = true;
                                    logMsg("SEP locked out; run `biogate rearm` or use the iPhone passkey", .{});
                                    d.close();
                                    dev_opt = null;
                                    if (!has_webauthn) break;
                                },
                                else => {
                                    logMsg("SEP startVerify failed: {s}", .{@errorName(e)});
                                    d.close();
                                    dev_opt = null;
                                    if (!has_webauthn) break;
                                },
                            };
                            if (dev_opt != null) sep_armed = true;
                        }
                    }

                    if (sep_armed) {
                        if (dev_opt) |*d| {
                            if (d.pollVerify()) |outcome| {
                                sep_armed = false;
                                switch (outcome) {
                                    .matched => {
                                        self.state.now_ns = cap.boottimeNs();
                                        if (policy.biometric_match(&self.state, @backingInt(cap.AuthMethod.touchid_sep))) {
                                            method_opt = .touchid_sep;
                                        } else {
                                            logMsg("SEP matched but policy rejected (sao_state={d}, boot_pw_cleared={}, locked_out={})", .{
                                                self.state.sao_state, self.state.boot_pw_cleared, self.state.locked_out,
                                            });
                                        }
                                        break;
                                    },
                                    .locked_out => {
                                        self.state.locked_out = true;
                                        logMsg("SEP locked out; run `biogate rearm`", .{});
                                        if (!has_webauthn) break;
                                    },
                                    else => {
                                        _ = policy.biometric_fail(&self.state);
                                        break;
                                    },
                                }
                            }
                        }
                    }

                    const ts = linux.timespec{ .sec = 0, .nsec = 25 * std.time.ns_per_ms };
                    _ = linux.nanosleep(&ts, null);
                }
                if (sep_armed) if (dev_opt) |*d| d.cancel();
            }
        }

        // Complete settling -> idle so next prompt can run.
        if (self.state.sao_state == policy.sao_prompting or self.state.sao_state == policy.sao_pw_fallback) {
            _ = policy.physical_key(&self.state, 1); // cancel -> settling
        }
        _ = policy.settle_done(&self.state);

        const method = method_opt orelse {
            var res_msg: [96]u8 = undefined;
            if (std.fmt.bufPrint(&res_msg, "RESULT {d} DENIED attestation_failed\n", .{req_id})) |m| self.sendSao(m) else |_| {}
            _ = writeAll(client_fd, "DENIED attestation failed\n");
            return;
        };

        var nonce: [16]u8 = undefined;
        cap.fillRandom(&nonce) catch {
            _ = writeAll(client_fd, "DENIED rng error\n");
            return;
        };
        const issued = cap.boottimeNs();
        self.match_epoch += 1;
        const body = cap.CapTokenBody{
            .auth_method = method,
            .action_id = action,
            .uid = peer.uid,
            .pid = peer.pid,
            .pid_starttime = peer.pid_starttime,
            .issued_mono_ns = issued,
            .expiry_mono_ns = issued + ttl_s * std.time.ns_per_s,
            .sep_match_epoch = self.match_epoch,
            .exe_sha256 = peer.exe_sha256,
            .args_sha256 = args_hash,
            .nonce = nonce,
        };
        const tok = cap.signToken(self.kp, body) catch {
            _ = writeAll(client_fd, "DENIED sign failed\n");
            return;
        };
        var tok_hex: [384]u8 = undefined;
        const hex = cap.encodeHex(&tok.toBytes(), &tok_hex);

        var ok_sao: [96]u8 = undefined;
        if (std.fmt.bufPrint(&ok_sao, "RESULT {d} OK {s}\n", .{ req_id, method.name() })) |m| self.sendSao(m) else |_| {}

        var out_buf: [400]u8 = undefined;
        const resp = std.fmt.bufPrint(&out_buf, "OK {s}\n", .{hex}) catch return;
        _ = writeAll(client_fd, resp);
    }

    fn sendHttp(fd: i32, status: []const u8, content_type: []const u8, body: []const u8) void {
        var hdr: [320]u8 = undefined;
        const h = std.fmt.bufPrint(
            &hdr,
            "HTTP/1.1 {s}\r\nContent-Type: {s}\r\nContent-Length: {d}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n",
            .{ status, content_type, body.len },
        ) catch return;
        _ = writeAll(fd, h);
        if (body.len > 0) _ = writeAll(fd, body);
    }

    fn readHttpRequest(fd: i32, buf: []u8) ?[]const u8 {
        const tv = linux.timeval{ .sec = 1, .usec = 0 };
        _ = linux.setsockopt(fd, linux.SOL.SOCKET, linux.SO.RCVTIMEO, @ptrCast(&tv), @sizeOf(linux.timeval));
        var total: usize = 0;
        var expected_total: ?usize = null;
        while (total < buf.len) {
            const rc = linux.read(fd, buf[total..].ptr, buf.len - total);
            if (!cap.ok(rc)) break;
            if (rc == 0) break;
            total += rc;
            if (expected_total == null) {
                if (std.mem.indexOf(u8, buf[0..total], "\r\n\r\n")) |hdr_end| {
                    const headers = buf[0..hdr_end];
                    var cl: usize = 0;
                    var lit = std.mem.splitSequence(u8, headers, "\r\n");
                    while (lit.next()) |hline| {
                        if (hline.len > 15 and std.ascii.eqlIgnoreCase(hline[0..15], "content-length:")) {
                            cl = std.fmt.parseInt(usize, std.mem.trim(u8, hline[15..], " \t"), 10) catch 0;
                        }
                    }
                    expected_total = hdr_end + 4 + cl;
                }
            }
            if (expected_total) |exp| {
                if (total >= exp) break;
            }
        }
        if (total == 0) return null;
        return buf[0..total];
    }

    fn validateEnrollToken(self: *const Daemon, provided: []const u8) bool {
        if (provided.len != 32) return false;
        var pbuf: [512]u8 = undefined;
        const path = std.fmt.bufPrintSentinel(&pbuf, "{s}/enroll.token", .{self.cfg.run_dir}, 0) catch return false;
        const rc = linux.open(path, .{ .ACCMODE = .RDONLY, .CLOEXEC = true }, 0);
        if (!cap.ok(rc)) return false;
        const fd: i32 = @intCast(rc);
        defer _ = linux.close(fd);
        var buf: [128]u8 = undefined;
        const n = linux.read(fd, &buf, buf.len);
        if (!cap.ok(n) or n == 0) return false;
        const line = std.mem.trim(u8, buf[0..n], " \t\r\n");
        var it = std.mem.tokenizeScalar(u8, line, ' ');
        const tok = it.next() orelse return false;
        const exp_s = it.next() orelse return false;
        const exp_ns = std.fmt.parseInt(u64, exp_s, 10) catch return false;
        if (cap.boottimeNs() > exp_ns) return false;
        return constantTimeEql(tok, provided);
    }

    fn consumeEnrollToken(self: *const Daemon) void {
        var pbuf: [512]u8 = undefined;
        const path = std.fmt.bufPrintSentinel(&pbuf, "{s}/enroll.token", .{self.cfg.run_dir}, 0) catch return;
        _ = linux.unlink(path);
    }

    fn handleHttpConnection(self: *Daemon, fd: i32) void {
        defer _ = linux.close(fd);
        var buf: [4096]u8 = undefined;
        const req = readHttpRequest(fd, &buf) orelse return;
        const first_end = std.mem.indexOf(u8, req, "\r\n") orelse return;
        const first_line = req[0..first_end];
        var fl = std.mem.tokenizeScalar(u8, first_line, ' ');
        const method = fl.next() orelse return;
        const raw_target = fl.next() orelse return;
        const target = if (std.mem.indexOfScalar(u8, raw_target, '?')) |q| raw_target[0..q] else raw_target;
        const body = if (std.mem.indexOf(u8, req, "\r\n\r\n")) |he| req[he + 4 ..] else "";

        if (std.mem.eql(u8, method, "GET")) {
            if (std.mem.eql(u8, target, "/health")) {
                var out: [160]u8 = undefined;
                const j = std.fmt.bufPrint(&out, "{{\"status\":\"ok\",\"passkey_enrolled\":{},\"pending\":{}}}\n", .{
                    self.passkey != null, self.pending.active,
                }) catch return;
                sendHttp(fd, "200 OK", "application/json", j);
                return;
            }
            if (std.mem.eql(u8, target, "/") or std.mem.startsWith(u8, target, "/approve/")) {
                sendHttp(fd, "200 OK", "text/html; charset=utf-8", webauthn.approval_page_html);
                return;
            }
            if (std.mem.startsWith(u8, target, "/enroll/")) {
                const tok = target["/enroll/".len..];
                if (!self.validateEnrollToken(tok)) {
                    sendHttp(fd, "403 Forbidden", "text/plain", "invalid or expired enrollment token\n");
                    return;
                }
                sendHttp(fd, "200 OK", "text/html; charset=utf-8", webauthn.enroll_page_html);
                return;
            }
            if (std.mem.startsWith(u8, target, "/api/enroll-info/")) {
                const tok = target["/api/enroll-info/".len..];
                if (!self.validateEnrollToken(tok)) {
                    sendHttp(fd, "403 Forbidden", "text/plain", "invalid or expired enrollment token\n");
                    return;
                }
                var chal: [32]u8 = undefined;
                cap.fillRandom(&chal) catch {};
                var b64_buf: [64]u8 = undefined;
                const b64_chal = webauthn.base64UrlNoPadEncode(&chal, &b64_buf);
                var out: [512]u8 = undefined;
                const j = std.fmt.bufPrint(&out, "{{\"rp_id\":\"{s}\",\"origin\":\"{s}\",\"challenge_b64u\":\"{s}\"}}\n", .{
                    self.cfg.webauthn_rp_id, self.cfg.webauthn_origin, b64_chal,
                }) catch return;
                sendHttp(fd, "200 OK", "application/json", j);
                return;
            }
            if (std.mem.eql(u8, target, "/api/pending") or std.mem.startsWith(u8, target, "/api/pending/")) {
                if (!self.pending.active or self.pending.verdict != .waiting) {
                    sendHttp(fd, "404 Not Found", "application/json", "{\"error\":\"no_pending\"}\n");
                    return;
                }
                if (std.mem.startsWith(u8, target, "/api/pending/")) {
                    const id_s = target["/api/pending/".len..];
                    const want_id = std.fmt.parseInt(u64, id_s, 10) catch 0;
                    if (want_id != self.pending.req_id) {
                        sendHttp(fd, "404 Not Found", "application/json", "{\"error\":\"id_mismatch\"}\n");
                        return;
                    }
                }
                var chal_b64: [64]u8 = undefined;
                const chal_s = webauthn.base64UrlNoPadEncode(&self.pending.challenge, &chal_b64);
                var cid_b64: [256]u8 = undefined;
                const cid_s = if (self.passkey) |pk|
                    webauthn.base64UrlNoPadEncode(pk.cred_id[0..pk.cred_id_len], &cid_b64)
                else
                    "";
                var sum_esc: [320]u8 = undefined;
                const sum_j = writeJsonEscaped(&sum_esc, self.pending.summary());
                var out: [1024]u8 = undefined;
                const j = std.fmt.bufPrint(
                    &out,
                    "{{\"id\":{d},\"action\":\"{s}\",\"risk\":\"{s}\",\"args_sha256\":\"{s}\",\"summary\":\"{s}\",\"trust_phrase\":\"{s}\",\"rp_id\":\"{s}\",\"challenge_b64u\":\"{s}\",\"cred_id_b64u\":\"{s}\"}}\n",
                    .{
                        self.pending.req_id,
                        self.pending.action.name(),
                        self.pending.action.riskLevel(),
                        self.pending.hash_hex,
                        sum_j,
                        self.trustPhrase(),
                        self.cfg.webauthn_rp_id,
                        chal_s,
                        cid_s,
                    },
                ) catch return;
                sendHttp(fd, "200 OK", "application/json", j);
                return;
            }
        } else if (std.mem.eql(u8, method, "POST")) {
            if (std.mem.startsWith(u8, target, "/api/enroll/")) {
                const tok = target["/api/enroll/".len..];
                if (!self.validateEnrollToken(tok)) {
                    sendHttp(fd, "403 Forbidden", "text/plain", "invalid or expired enrollment token\n");
                    return;
                }
                const cid_b64 = webauthn.extractJsonString(body, "credId") orelse {
                    sendHttp(fd, "400 Bad Request", "text/plain", "missing credId\n");
                    return;
                };
                const pk_b64 = webauthn.extractJsonString(body, "pubkeySec1") orelse {
                    sendHttp(fd, "400 Bad Request", "text/plain", "missing pubkeySec1\n");
                    return;
                };
                var rec = webauthn.PasskeyRecord{};
                const cid = webauthn.base64UrlDecode(cid_b64, &rec.cred_id) orelse {
                    sendHttp(fd, "400 Bad Request", "text/plain", "invalid credId\n");
                    return;
                };
                if (cid.len == 0) {
                    sendHttp(fd, "400 Bad Request", "text/plain", "empty credId\n");
                    return;
                }
                rec.cred_id_len = cid.len;
                const pk = webauthn.base64UrlDecode(pk_b64, &rec.pubkey_sec1) orelse {
                    sendHttp(fd, "400 Bad Request", "text/plain", "invalid pubkeySec1\n");
                    return;
                };
                if (pk.len != 65 or rec.pubkey_sec1[0] != 0x04) {
                    sendHttp(fd, "400 Bad Request", "text/plain", "expected 65-byte uncompressed P-256 key\n");
                    return;
                }
                _ = std.crypto.sign.ecdsa.EcdsaP256Sha256.PublicKey.fromSec1(&rec.pubkey_sec1) catch {
                    sendHttp(fd, "400 Bad Request", "text/plain", "invalid P-256 point\n");
                    return;
                };
                savePasskeyFile(self.cfg.passkey_path, &rec) catch {
                    sendHttp(fd, "500 Internal Server Error", "text/plain", "failed to save passkey\n");
                    return;
                };
                self.passkey = rec;
                self.consumeEnrollToken();
                logMsg("enrolled iPhone WebAuthn passkey -> {s}", .{self.cfg.passkey_path});
                sendHttp(fd, "200 OK", "application/json", "{\"ok\":true}\n");
                return;
            }
            if (std.mem.startsWith(u8, target, "/api/assert/")) {
                if (!self.pending.active or self.pending.verdict != .waiting) {
                    sendHttp(fd, "404 Not Found", "text/plain", "no pending request\n");
                    return;
                }
                const id_s = target["/api/assert/".len..];
                const want_id = std.fmt.parseInt(u64, id_s, 10) catch 0;
                if (want_id != self.pending.req_id) {
                    sendHttp(fd, "404 Not Found", "text/plain", "request id mismatch\n");
                    return;
                }
                if (!self.pending.action.allowsPhoneWebAuthn()) {
                    sendHttp(fd, "403 Forbidden", "text/plain", "this action needs Touch ID on the laptop\n");
                    return;
                }
                const pk_ptr = &(self.passkey orelse {
                    sendHttp(fd, "403 Forbidden", "text/plain", "no passkey enrolled\n");
                    return;
                });
                const auth_b64 = webauthn.extractJsonString(body, "authenticatorData") orelse {
                    sendHttp(fd, "400 Bad Request", "text/plain", "missing authenticatorData\n");
                    return;
                };
                const cd_b64 = webauthn.extractJsonString(body, "clientDataJSON") orelse {
                    sendHttp(fd, "400 Bad Request", "text/plain", "missing clientDataJSON\n");
                    return;
                };
                const sig_b64 = webauthn.extractJsonString(body, "signature") orelse {
                    sendHttp(fd, "400 Bad Request", "text/plain", "missing signature\n");
                    return;
                };
                var auth_buf: [256]u8 = undefined;
                var cd_buf: [1024]u8 = undefined;
                var sig_buf: [128]u8 = undefined;
                const auth_bytes = webauthn.base64UrlDecode(auth_b64, &auth_buf) orelse {
                    sendHttp(fd, "400 Bad Request", "text/plain", "bad authenticatorData\n");
                    return;
                };
                const cd_bytes = webauthn.base64UrlDecode(cd_b64, &cd_buf) orelse {
                    sendHttp(fd, "400 Bad Request", "text/plain", "bad clientDataJSON\n");
                    return;
                };
                const sig_bytes = webauthn.base64UrlDecode(sig_b64, &sig_buf) orelse {
                    sendHttp(fd, "400 Bad Request", "text/plain", "bad signature\n");
                    return;
                };
                const vr = webauthn.verifyAssertion(pk_ptr, .{
                    .rp_id = self.cfg.webauthn_rp_id,
                    .expected_origin = self.cfg.webauthn_origin,
                    .expected_challenge = self.pending.challenge,
                    .authenticator_data = auth_bytes,
                    .client_data_json = cd_bytes,
                    .signature_der = sig_bytes,
                }) catch |e| {
                    logMsg("WebAuthn assertion rejected: {s}", .{@errorName(e)});
                    sendHttp(fd, "403 Forbidden", "text/plain", @errorName(e));
                    return;
                };
                if (vr.new_sign_count > 0) {
                    savePasskeyFile(self.cfg.passkey_path, pk_ptr) catch {};
                }
                self.pending.verdict = .webauthn_ok;
                logMsg("WebAuthn Face ID assertion verified for req {d}", .{self.pending.req_id});
                sendHttp(fd, "200 OK", "application/json", "{\"ok\":true}\n");
                return;
            }
            if (std.mem.startsWith(u8, target, "/api/approve-signed/")) {
                const key_path = self.cfg.approval_key_path orelse {
                    sendHttp(fd, "403 Forbidden", "text/plain", "no approval key pinned\n");
                    return;
                };
                const key = loadApprovalKey(key_path) orelse {
                    sendHttp(fd, "403 Forbidden", "text/plain", "no approval key pinned\n");
                    return;
                };
                const want_id = std.fmt.parseInt(u64, target["/api/approve-signed/".len..], 10) catch 0;
                if (!self.pending.active or self.pending.verdict != .waiting or want_id != self.pending.req_id) {
                    sendHttp(fd, "404 Not Found", "text/plain", "no such pending request\n");
                    return;
                }
                if (!self.pending.action.allowsPhoneWebAuthn()) {
                    sendHttp(fd, "403 Forbidden", "text/plain", "this action needs Touch ID on the laptop\n");
                    return;
                }
                const sig_hex = webauthn.extractJsonString(body, "signature") orelse "";
                var sig: [64]u8 = undefined;
                if (sig_hex.len != 128) {
                    sendHttp(fd, "400 Bad Request", "text/plain", "bad signature\n");
                    return;
                }
                _ = std.fmt.hexToBytes(&sig, sig_hex) catch {
                    sendHttp(fd, "400 Bad Request", "text/plain", "bad signature\n");
                    return;
                };
                var id_buf: [24]u8 = undefined;
                const id_str = std.fmt.bufPrint(&id_buf, "{d}", .{self.pending.req_id}) catch return;
                var chal_b64: [64]u8 = undefined;
                const nonce = webauthn.base64UrlNoPadEncode(&self.pending.challenge, &chal_b64);
                const host = std.mem.sliceTo(&std.posix.uname().nodename, 0);
                var msg_buf: [512]u8 = undefined;
                const msg = approvalBytes(&msg_buf, id_str, nonce, host, self.pending.summary()) orelse return;
                const pk = cap.Ed25519.PublicKey.fromBytes(key) catch {
                    sendHttp(fd, "403 Forbidden", "text/plain", "bad approval key\n");
                    return;
                };
                cap.Ed25519.Signature.fromBytes(sig).verify(msg, pk) catch {
                    logMsg("approval signature rejected for req {d}", .{self.pending.req_id});
                    sendHttp(fd, "403 Forbidden", "text/plain", "signature does not match\n");
                    return;
                };
                self.pending.verdict = .webauthn_ok;
                logMsg("phone-signed approval verified for req {d}", .{self.pending.req_id});
                sendHttp(fd, "200 OK", "application/json", "{\"ok\":true}\n");
                return;
            }
            if (std.mem.startsWith(u8, target, "/api/deny/")) {
                if (self.pending.active) {
                    const id_s = target["/api/deny/".len..];
                    const want_id = std.fmt.parseInt(u64, id_s, 10) catch 0;
                    if (want_id == self.pending.req_id) self.pending.verdict = .denied;
                }
                sendHttp(fd, "200 OK", "application/json", "{\"ok\":true}\n");
                return;
            }
        }
        sendHttp(fd, "404 Not Found", "text/plain", "not found\n");
    }

    fn run(self: *Daemon) !noreturn {
        const ep_rc = linux.epoll_create1(linux.EPOLL.CLOEXEC);
        if (!cap.ok(ep_rc)) return error.EpollFailed;
        const epfd: i32 = @intCast(ep_rc);

        const addFd = struct {
            fn add(ep: i32, fd: i32, tag: u64) void {
                if (fd < 0) return;
                var ev = linux.epoll_event{ .events = linux.EPOLL.IN, .data = .{ .u64 = tag } };
                _ = linux.epoll_ctl(ep, linux.EPOLL.CTL_ADD, fd, &ev);
            }
        }.add;

        addFd(epfd, self.req_sock, 1);
        addFd(epfd, self.sao_sock, 2);
        addFd(epfd, self.http_sock, 3);

        var events: [8]linux.epoll_event = undefined;
        while (true) {
            const rc = linux.epoll_wait(epfd, &events, events.len, 250);
            if (!cap.ok(rc)) continue;
            for (events[0..rc]) |ev| {
                switch (ev.data.u64) {
                    1 => {
                        while (true) {
                            const c_rc = linux.accept4(self.req_sock, null, null, linux.SOCK.CLOEXEC);
                            if (!cap.ok(c_rc)) break;
                            self.handleReqConnection(@intCast(c_rc));
                        }
                    },
                    2 => self.acceptSaoIfReady(),
                    3 => {
                        while (true) {
                            const c_rc = linux.accept4(self.http_sock, null, null, linux.SOCK.CLOEXEC);
                            if (!cap.ok(c_rc)) break;
                            self.handleHttpConnection(@intCast(c_rc));
                        }
                    },
                    else => {},
                }
            }
        }
    }
};

fn cmdDaemon(args: []const [:0]const u8) !void {
    var cfg = DaemonConfig{};
    var i: usize = 0;
    while (i < args.len) : (i += 1) {
        const a = args[i];
        if (std.mem.eql(u8, a, "--boot-pw-cleared")) {
            cfg.boot_pw_cleared = true;
            continue;
        }
        if (i + 1 >= args.len) return error.Usage;
        const v = args[i + 1];
        i += 1;
        if (std.mem.eql(u8, a, "--run-dir")) {
            cfg.run_dir = v;
        } else if (std.mem.eql(u8, a, "--uid")) {
            cfg.uid = try std.fmt.parseInt(u32, v, 10);
        } else if (std.mem.eql(u8, a, "--agent-uid")) {
            cfg.agent_uid = try std.fmt.parseInt(u32, v, 10);
        } else if (std.mem.eql(u8, a, "--sep-device")) {
            cfg.sep_device = v;
        } else if (std.mem.eql(u8, a, "--sep-rearm")) {
            cfg.sep_rearm = v;
        } else if (std.mem.eql(u8, a, "--password-check")) {
            cfg.password_check = v;
        } else if (std.mem.eql(u8, a, "--password-user")) {
            cfg.password_user = v;
        } else if (std.mem.eql(u8, a, "--mock-sensor")) {
            cfg.mock_sensor = v;
        } else if (std.mem.eql(u8, a, "--webauthn-port")) {
            cfg.webauthn_port = try std.fmt.parseInt(u16, v, 10);
        } else if (std.mem.eql(u8, a, "--webauthn-rp-id")) {
            cfg.webauthn_rp_id = v;
        } else if (std.mem.eql(u8, a, "--webauthn-origin")) {
            cfg.webauthn_origin = v;
        } else if (std.mem.eql(u8, a, "--passkey-path")) {
            cfg.passkey_path = v;
        } else if (std.mem.eql(u8, a, "--approval-key")) {
            cfg.approval_key_path = v;
        } else if (std.mem.eql(u8, a, "--timeout-ms")) {
            cfg.timeout_ms = try std.fmt.parseInt(u64, v, 10);
        } else if (std.mem.eql(u8, a, "--sao-exe")) {
            if (cfg.sao_exes_len == max_sao_exes) return error.Usage;
            cfg.sao_exes[cfg.sao_exes_len] = v;
            cfg.sao_exes_len += 1;
        } else return error.Usage;
    }

    // Prevent same-UID ptrace / core dump disclosure of signing key.
    cap.setNonDumpable();

    var dir_z_buf: [512]u8 = undefined;
    const dir_z = try std.fmt.bufPrintSentinel(&dir_z_buf, "{s}", .{cfg.run_dir}, 0);
    _ = linux.mkdir(dir_z, 0o755);

    var seed: [cap.Ed25519.KeyPair.seed_length]u8 = undefined;
    try cap.fillRandom(&seed);
    defer std.crypto.secureZero(u8, &seed);
    var d = Daemon{
        .cfg = cfg,
        .kp = try cap.Ed25519.KeyPair.generateDeterministic(seed),
        .boot_gen = undefined,
        .state = policy.biogate_init(),
    };
    cap.lockSecretMemory(@ptrCast(&d.kp.secret_key), @sizeOf(@TypeOf(d.kp.secret_key)));
    d.state.boot_pw_cleared = cfg.boot_pw_cleared;
    d.passkey = loadPasskeyFile(cfg.passkey_path);
    try cap.fillRandom(&d.boot_gen);

    // A SAO or req.sock peer that closes before biogate writes to it must cost
    // that write (EPIPE, then the holder is released), not the daemon.
    const ign_pipe = linux.Sigaction{ .handler = .{ .handler = linux.SIG.IGN }, .mask = linux.sigemptyset(), .flags = 0 };
    _ = linux.sigaction(.PIPE, &ign_pipe, null);

    const phrase = generateTrustPhrase(&d.trust_phrase_buf);
    d.trust_phrase_len = phrase.len;

    // Atomically publish Ed25519 public key + boot generation ID (0644).
    var pk_line_buf: [96]u8 = undefined;
    var pk_hex: [64]u8 = undefined;
    var gen_hex: [16]u8 = undefined;
    _ = cap.encodeHex(&d.kp.public_key.toBytes(), &pk_hex);
    _ = cap.encodeHex(&d.boot_gen, &gen_hex);
    const pk_line = try std.fmt.bufPrint(&pk_line_buf, "{s} {s}\n", .{ pk_hex, gen_hex });
    try writeAtomicFile(cfg.run_dir, "pubkey", pk_line, 0o644);

    var req_path_buf: [512]u8 = undefined;
    var sao_path_buf: [512]u8 = undefined;
    const req_path = try std.fmt.bufPrintSentinel(&req_path_buf, "{s}/req.sock", .{cfg.run_dir}, 0);
    const sao_path = try std.fmt.bufPrintSentinel(&sao_path_buf, "{s}/sao.sock", .{cfg.run_dir}, 0);
    d.req_sock = try makeUnixListener(req_path, 0o666);
    d.sao_sock = try makeUnixListener(sao_path, 0o666);
    if (cfg.webauthn_port > 0) {
        d.http_sock = try makeTcpLoopbackListener(cfg.webauthn_port);
        logMsg("WebAuthn approval UI listening on 127.0.0.1:{d} (origin={s}, passkey={})", .{
            cfg.webauthn_port, cfg.webauthn_origin, d.passkey != null,
        });
    }

    logMsg("ready in {s} (uid={d}, trust_phrase={s})", .{ cfg.run_dir, cfg.uid, d.trustPhrase() });
    try d.run();
}

fn cmdRequest(args: []const [:0]const u8) !void {
    var sock_path: [:0]const u8 = "/run/biogate/req.sock";
    var action_name: ?[]const u8 = null;
    var ttl_s: u64 = 10;
    var payload: []const u8 = "";

    var i: usize = 0;
    while (i < args.len) : (i += 1) {
        if (i + 1 >= args.len) return error.Usage;
        const a = args[i];
        const v = args[i + 1];
        i += 1;
        if (std.mem.eql(u8, a, "--socket")) {
            sock_path = v;
        } else if (std.mem.eql(u8, a, "--action")) {
            action_name = v;
        } else if (std.mem.eql(u8, a, "--ttl")) {
            ttl_s = try std.fmt.parseInt(u64, v, 10);
        } else if (std.mem.eql(u8, a, "--args")) {
            payload = v;
        } else return error.Usage;
    }
    const act = action_name orelse return error.Usage;
    if (cap.ActionId.fromName(act) == null) return error.UnknownAction;

    const s_rc = linux.socket(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.CLOEXEC, 0);
    if (!cap.ok(s_rc)) return error.SocketFailed;
    const fd: i32 = @intCast(s_rc);
    defer _ = linux.close(fd);

    var addr = linux.sockaddr.un{ .path = @splat(0) };
    if (sock_path.len >= addr.path.len) return error.PathTooLong;
    @memcpy(addr.path[0..sock_path.len], sock_path);
    if (!cap.ok(linux.connect(fd, @ptrCast(&addr), @sizeOf(linux.sockaddr.un)))) return error.ConnectFailed;

    var hex_buf: [2048]u8 = undefined;
    const args_hex = cap.encodeHex(payload, &hex_buf);
    var req_buf: [2200]u8 = undefined;
    const req = try std.fmt.bufPrint(&req_buf, "REQ {s} {d} {s}\n", .{ act, ttl_s, args_hex });
    if (!writeAll(fd, req)) return error.WriteFailed;

    var resp_buf: [512]u8 = undefined;
    const resp = readLine(fd, &resp_buf) orelse return error.NoResponse;
    if (std.mem.startsWith(u8, resp, "OK ")) {
        const tok = resp[3..];
        _ = writeAll(1, tok);
        _ = writeAll(1, "\n");
        return;
    }
    logMsg("{s}", .{resp});
    linux.exit_group(1);
}

fn cmdStatus(args: []const [:0]const u8) !void {
    var sep_path: [:0]const u8 = "/dev/sep-bio";
    var rearm_path: [:0]const u8 = "/dev/sep-bio-rearm";
    var run_dir: []const u8 = "/run/biogate";
    var passkey_path: [:0]const u8 = "/var/lib/touchid/passkey";
    var i: usize = 0;
    while (i < args.len) : (i += 1) {
        if (i + 1 >= args.len) return error.Usage;
        const a = args[i];
        const v = args[i + 1];
        i += 1;
        if (std.mem.eql(u8, a, "--sep-device")) sep_path = v else if (std.mem.eql(u8, a, "--sep-rearm")) rearm_path = v else if (std.mem.eql(u8, a, "--run-dir")) run_dir = v else if (std.mem.eql(u8, a, "--passkey-path")) passkey_path = v else return error.Usage;
    }

    var pk_path_buf: [512]u8 = undefined;
    const pk_path = try std.fmt.bufPrintSentinel(&pk_path_buf, "{s}/pubkey", .{run_dir}, 0);
    const has_pk = cap.loadPubkeyFile(pk_path) != null;
    const has_passkey = loadPasskeyFile(passkey_path) != null;

    var out: [512]u8 = undefined;
    if (sep_bio.AppleSepDevice.open(sep_path, rearm_path)) |dev_c| {
        var dev = dev_c;
        defer dev.close();
        const info = dev.getInfo() catch sep_bio.SepBioInfo{};
        const lo = dev.lockoutState() catch sep_bio.SepBioLockout{};
        const s = try std.fmt.bufPrint(&out, "pubkey_ready={}\npasskey_enrolled={}\nlid_closed={}\nsep_device=present\nsep_abi={d}\nsensor_present={d}\nenrolled={d}/{d}\nlockout_locked={d}\nlockout_failures={d}\n", .{
            has_pk, has_passkey, sep_bio.isLidClosed(), info.version, info.sensor_present, info.enrolled, info.capacity, lo.locked, lo.failures,
        });
        _ = writeAll(1, s);
    } else |err| {
        // The node is root-only (0600), so an unprivileged caller sees EACCES on a present device.
        const state = switch (err) {
            error.PermissionDenied => "present_unprivileged",
            error.DeviceAbsent => "absent",
            else => "unavailable",
        };
        const s = try std.fmt.bufPrint(&out, "pubkey_ready={}\npasskey_enrolled={}\nlid_closed={}\nsep_device={s}\n", .{
            has_pk, has_passkey, sep_bio.isLidClosed(), state,
        });
        _ = writeAll(1, s);
    }
}

fn onSignal(_: linux.SIG) callconv(.c) void {}

/// Read a password line from stdin, hiding it on a terminal. A signal ends the read, so
/// that echo is back on before biogate exits.
fn readPassword(buf: []u8) ![]const u8 {
    var tio: linux.termios = undefined;
    if (!cap.ok(linux.tcgetattr(0, &tio))) return readLine(0, buf) orelse error.NoPassword;
    const act = linux.Sigaction{ .handler = .{ .handler = onSignal }, .mask = linux.sigemptyset(), .flags = 0 };
    _ = linux.sigaction(.INT, &act, null);
    _ = linux.sigaction(.TERM, &act, null);
    const saved = tio;
    tio.lflag.ECHO = false;
    _ = linux.tcsetattr(0, .FLUSH, &tio);
    defer {
        _ = linux.tcsetattr(0, .FLUSH, &saved);
        _ = writeAll(2, "\n");
    }
    _ = writeAll(2, "Password to re-arm Touch ID: ");
    return readLine(0, buf) orelse error.NoPassword;
}

/// End a Touch ID lockout. The daemon does the work: it is root, and its own policy
/// state stays locked until it sees the password too.
fn cmdRearm(args: []const [:0]const u8) !void {
    var sock_path: [:0]const u8 = "/run/biogate/req.sock";
    if (args.len == 2 and std.mem.eql(u8, args[0], "--socket")) {
        sock_path = args[1];
    } else if (args.len != 0) return error.Usage;

    cap.setNonDumpable();
    var pw_buf: [max_password + 2]u8 = undefined;
    defer std.crypto.secureZero(u8, &pw_buf);
    const pw = try readPassword(&pw_buf);
    if (pw.len == 0 or pw.len > max_password) return error.BadPassword;

    const s_rc = linux.socket(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.CLOEXEC, 0);
    if (!cap.ok(s_rc)) return error.SocketFailed;
    const fd: i32 = @intCast(s_rc);
    defer _ = linux.close(fd);
    var addr = linux.sockaddr.un{ .path = @splat(0) };
    if (sock_path.len >= addr.path.len) return error.PathTooLong;
    @memcpy(addr.path[0..sock_path.len], sock_path);
    if (!cap.ok(linux.connect(fd, @ptrCast(&addr), @sizeOf(linux.sockaddr.un)))) return error.ConnectFailed;

    var hex_buf: [2 * max_password]u8 = undefined;
    defer std.crypto.secureZero(u8, &hex_buf);
    const hex = cap.encodeHex(pw, &hex_buf);
    if (!writeAll(fd, "REARM ") or !writeAll(fd, hex) or !writeAll(fd, "\n")) return error.WriteFailed;

    var resp_buf: [128]u8 = undefined;
    const resp = readLine(fd, &resp_buf) orelse return error.NoResponse;
    _ = writeAll(1, resp);
    _ = writeAll(1, "\n");
    if (!std.mem.startsWith(u8, resp, "OK ")) linux.exit_group(2);
}

fn cmdExec(args: []const [:0]const u8) !void {
    var biogate_sock: [:0]const u8 = "/run/biogate/req.sock";
    var target_sock: [:0]const u8 = "/run/cap-execd/socket";
    var action_name: ?[]const u8 = null;
    var ttl_s: u64 = 10;
    var payload: []const u8 = "";

    var i: usize = 0;
    while (i < args.len) : (i += 1) {
        if (i + 1 >= args.len) return error.Usage;
        const a = args[i];
        const v = args[i + 1];
        i += 1;
        if (std.mem.eql(u8, a, "--socket")) biogate_sock = v else if (std.mem.eql(u8, a, "--target")) target_sock = v else if (std.mem.eql(u8, a, "--action")) action_name = v else if (std.mem.eql(u8, a, "--ttl")) ttl_s = try std.fmt.parseInt(u64, v, 10) else if (std.mem.eql(u8, a, "--args")) payload = v else return error.Usage;
    }
    const act = action_name orelse return error.Usage;
    const act_id = cap.ActionId.fromName(act) orelse return error.UnknownAction;

    // 1. Mint CapTokenV1 bound to THIS process's pid + starttime + exe_sha256.
    const s1_rc = linux.socket(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.CLOEXEC, 0);
    if (!cap.ok(s1_rc)) return error.SocketFailed;
    const fd1: i32 = @intCast(s1_rc);
    defer _ = linux.close(fd1);
    var addr1 = linux.sockaddr.un{ .path = @splat(0) };
    if (biogate_sock.len >= addr1.path.len) return error.PathTooLong;
    @memcpy(addr1.path[0..biogate_sock.len], biogate_sock);
    if (!cap.ok(linux.connect(fd1, @ptrCast(&addr1), @sizeOf(linux.sockaddr.un)))) return error.ConnectFailed;

    var hex_buf: [2048]u8 = undefined;
    const args_hex = cap.encodeHex(payload, &hex_buf);
    var req_buf: [2200]u8 = undefined;
    const req = try std.fmt.bufPrint(&req_buf, "REQ {s} {d} {s}\n", .{ act, ttl_s, args_hex });
    if (!writeAll(fd1, req)) return error.WriteFailed;

    var resp_buf: [512]u8 = undefined;
    const resp = readLine(fd1, &resp_buf) orelse return error.NoResponse;
    if (!std.mem.startsWith(u8, resp, "OK ")) {
        logMsg("{s}", .{resp});
        // Exit code 2 indicates attestation was denied/cancelled before execution.
        linux.exit_group(2);
    }
    const tok_hex = resp[3..];

    // 2. Immediately redeem the token on cap-execd (or root-helper for root_reboot).
    const s2_rc = linux.socket(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.CLOEXEC, 0);
    if (!cap.ok(s2_rc)) return error.SocketFailed;
    const fd2: i32 = @intCast(s2_rc);
    defer _ = linux.close(fd2);
    var addr2 = linux.sockaddr.un{ .path = @splat(0) };
    if (target_sock.len >= addr2.path.len) return error.PathTooLong;
    @memcpy(addr2.path[0..target_sock.len], target_sock);
    if (!cap.ok(linux.connect(fd2, @ptrCast(&addr2), @sizeOf(linux.sockaddr.un)))) return error.TargetConnectFailed;

    var cmd_buf: [1536]u8 = undefined;
    const cmd_line = if (act_id == .root_reboot and std.mem.indexOf(u8, target_sock, "root-helper") != null)
        try std.fmt.bufPrint(&cmd_buf, "cap {s} reboot\n", .{tok_hex})
    else
        try std.fmt.bufPrint(&cmd_buf, "{s} {s} {s}\n", .{ tok_hex, act, payload });
    if (!writeAll(fd2, cmd_line)) return error.WriteFailed;

    // Stream any "> <line>" output from cap-execd until final "ok" or "refused: ...".
    var rx_buf: [2048]u8 = undefined;
    var rx_len: usize = 0;
    while (true) {
        while (std.mem.indexOfScalar(u8, rx_buf[0..rx_len], '\n')) |nl| {
            const line = std.mem.trimEnd(u8, rx_buf[0..nl], "\r");
            const rem = rx_len - (nl + 1);
            if (std.mem.startsWith(u8, line, "> ")) {
                _ = writeAll(1, line[2..]);
                _ = writeAll(1, "\n");
            } else {
                _ = writeAll(1, line);
                _ = writeAll(1, "\n");
                if (std.mem.eql(u8, line, "ok")) return;
                linux.exit_group(1);
            }
            if (rem > 0) std.mem.copyForwards(u8, rx_buf[0..rem], rx_buf[nl + 1 .. rx_len]);
            rx_len = rem;
        }
        if (rx_len == rx_buf.len) rx_len = 0;
        const n = linux.read(fd2, rx_buf[rx_len..].ptr, rx_buf.len - rx_len);
        if (!cap.ok(n) or n == 0) return error.NoTargetResponse;
        rx_len += n;
    }
}

fn cmdEnroll(args: []const [:0]const u8) !void {
    var sep_path: [:0]const u8 = "/dev/sep-bio";
    const rearm_path: [:0]const u8 = "/dev/sep-bio-rearm";
    var uid: u32 = 1000;
    var finger: u32 = 7;
    var label: []const u8 = "primary";

    var i: usize = 0;
    while (i < args.len) : (i += 1) {
        if (i + 1 >= args.len) return error.Usage;
        const a = args[i];
        const v = args[i + 1];
        i += 1;
        if (std.mem.eql(u8, a, "--sep-device")) sep_path = v else if (std.mem.eql(u8, a, "--uid")) uid = try std.fmt.parseInt(u32, v, 10) else if (std.mem.eql(u8, a, "--finger")) finger = try std.fmt.parseInt(u32, v, 10) else if (std.mem.eql(u8, a, "--label")) label = v else return error.Usage;
    }

    var dev = try sep_bio.AppleSepDevice.open(sep_path, rearm_path);
    defer dev.close();

    var req = sep_bio.SepBioEnrolStart{ .account_uid = uid, .finger = finger };
    try sep_bio.formatEnrolLabel(finger, label, &req.label);

    // Prepare empty Linux owner context if 0 enrolled identities exist.
    _ = linux.ioctl(dev.bio_fd, sep_bio.IOCTL_PREPARE_ENROL, @intFromPtr(&req));
    const src = linux.ioctl(dev.bio_fd, sep_bio.IOCTL_ENROL_START, @intFromPtr(&req));
    if (!cap.ok(src)) {
        logMsg("SEP_BIO_ENROL_START failed: {s}", .{@tagName(linux.errno(src))});
        return error.EnrolStartFailed;
    }

    logMsg("Touch and lift your finger on the power button repeatedly...", .{});
    var last_stage: u32 = 0xffff_ffff;
    var last_guidance: u32 = 0;
    while (true) {
        var poll: sep_bio.SepBioEnrolPoll = .{};
        const prc = linux.ioctl(dev.bio_fd, sep_bio.IOCTL_ENROL_POLL, @intFromPtr(&poll));
        if (!cap.ok(prc)) {
            dev.cancel();
            return error.EnrolPollFailed;
        }
        if (poll.stage != last_stage) {
            last_stage = poll.stage;
            logMsg("enrol stage {d}/{d} ({d}%)", .{ poll.stage, poll.stages_total, poll.progress_percent });
        }
        if (poll.guidance != last_guidance) {
            last_guidance = poll.guidance;
            if (sep_bio.guidanceText(poll.guidance)) |hint| logMsg("hint: {s}", .{hint});
        }
        if (poll.state == sep_bio.SEP_BIO_STATE_DONE) {
            var uuid_hex: [32]u8 = undefined;
            _ = cap.encodeHex(&poll.uuid, &uuid_hex);
            logMsg("enrolled identity uuid={s}", .{uuid_hex});
            return;
        }
        if (poll.state == sep_bio.SEP_BIO_STATE_FAILED) {
            logMsg("enrollment failed (status={d}, guidance={d})", .{ poll.status, poll.guidance });
            return error.EnrolFailed;
        }
        const ts = linux.timespec{ .sec = 0, .nsec = 50 * std.time.ns_per_ms };
        _ = linux.nanosleep(&ts, null);
    }
}

fn cmdEnrollPasskey(args: []const [:0]const u8) !void {
    var run_dir: []const u8 = "/run/biogate";
    var origin: []const u8 = "https://asahi-guix.tailbf68ad.ts.net:8446";
    var ttl_s: u64 = 180;
    var i: usize = 0;
    while (i < args.len) : (i += 1) {
        if (i + 1 >= args.len) return error.Usage;
        const a = args[i];
        const v = args[i + 1];
        i += 1;
        if (std.mem.eql(u8, a, "--run-dir")) run_dir = v else if (std.mem.eql(u8, a, "--origin")) origin = v else if (std.mem.eql(u8, a, "--ttl")) ttl_s = try std.fmt.parseInt(u64, v, 10) else return error.Usage;
    }
    var rnd: [16]u8 = undefined;
    try cap.fillRandom(&rnd);
    var tok_hex: [32]u8 = undefined;
    _ = cap.encodeHex(&rnd, &tok_hex);
    const exp_ns = cap.boottimeNs() + ttl_s * std.time.ns_per_s;
    var content_buf: [96]u8 = undefined;
    const content = try std.fmt.bufPrint(&content_buf, "{s} {d}\n", .{ tok_hex, exp_ns });
    try writeAtomicFile(run_dir, "enroll.token", content, 0o600);
    var out_buf: [512]u8 = undefined;
    const msg = try std.fmt.bufPrint(&out_buf, "Open on iPhone Safari (valid {d}s, single-use):\n{s}/enroll/{s}\n", .{ ttl_s, origin, tok_hex });
    _ = writeAll(1, msg);
}

pub fn main(init: std.process.Init.Minimal) !void {
    var args_buf: [64][:0]const u8 = undefined;
    var argc: usize = 0;
    var it = std.process.Args.Iterator.init(init.args);
    _ = it.skip();
    while (it.next()) |a| {
        if (argc == args_buf.len) return error.Usage;
        args_buf[argc] = a;
        argc += 1;
    }
    if (argc == 0) {
        logMsg("usage: biogate daemon|request|exec|status|rearm|enroll|enroll-passkey [flags]", .{});
        linux.exit_group(2);
    }
    const sub = args_buf[0];
    const rest = args_buf[1..argc];
    const res = if (std.mem.eql(u8, sub, "daemon"))
        cmdDaemon(rest)
    else if (std.mem.eql(u8, sub, "request"))
        cmdRequest(rest)
    else if (std.mem.eql(u8, sub, "exec"))
        cmdExec(rest)
    else if (std.mem.eql(u8, sub, "status"))
        cmdStatus(rest)
    else if (std.mem.eql(u8, sub, "rearm"))
        cmdRearm(rest)
    else if (std.mem.eql(u8, sub, "enroll"))
        cmdEnroll(rest)
    else if (std.mem.eql(u8, sub, "enroll-passkey"))
        cmdEnrollPasskey(rest)
    else
        error.Usage;

    res catch |e| {
        logMsg("error: {s}", .{@errorName(e)});
        linux.exit_group(1);
    };
}

test "biogate imports all sub-module tests" {
    _ = cap;
    _ = sep_bio;
    _ = webauthn;
}

test "WebAuthn HTTP endpoints: enroll -> pending -> signed P-256 assert -> webauthn_ok" {
    const t = std.testing;
    const EcdsaP256 = std.crypto.sign.ecdsa.EcdsaP256Sha256;
    const Sha256 = std.crypto.hash.sha2.Sha256;

    const tmp_dir = "/tmp/biogate-http-unit";
    _ = linux.mkdir(tmp_dir, 0o700);
    const pk_path = "/tmp/biogate-http-unit/passkey";
    _ = linux.unlink(pk_path);
    defer _ = linux.unlink(pk_path);
    defer _ = linux.unlink("/tmp/biogate-http-unit/enroll.token");

    const seed: [cap.Ed25519.KeyPair.seed_length]u8 = @splat(0x21);
    var d = Daemon{
        .cfg = .{
            .run_dir = tmp_dir,
            .passkey_path = pk_path,
            .webauthn_rp_id = "asahi-guix.tailbf68ad.ts.net",
            .webauthn_origin = "https://asahi-guix.tailbf68ad.ts.net:8446",
        },
        .kp = try cap.Ed25519.KeyPair.generateDeterministic(seed),
        .boot_gen = @splat(0x11),
        .state = policy.biogate_init(),
    };
    const phrase = "cobalt-cedar";
    @memcpy(d.trust_phrase_buf[0..phrase.len], phrase);
    d.trust_phrase_len = phrase.len;

    const httpRoundtrip = struct {
        fn run(daemon: *Daemon, raw_req: []const u8, out: []u8) []const u8 {
            var fds: [2]i32 = undefined;
            _ = linux.socketpair(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.CLOEXEC, 0, &fds);
            _ = writeAll(fds[1], raw_req);
            _ = linux.shutdown(fds[1], linux.SHUT.WR);
            daemon.handleHttpConnection(fds[0]);
            var n: usize = 0;
            while (n < out.len) {
                const rc = linux.read(fds[1], out[n..].ptr, out.len - n);
                if (!cap.ok(rc) or rc == 0) break;
                n += rc;
            }
            _ = linux.close(fds[1]);
            return out[0..n];
        }
    }.run;

    // 1. Write valid one-time enroll token and enroll a fresh P-256 passkey.
    const tok_hex = "0123456789abcdef0123456789abcdef";
    var tok_line_buf: [96]u8 = undefined;
    const tok_line = try std.fmt.bufPrint(&tok_line_buf, "{s} {d}\n", .{ tok_hex, cap.boottimeNs() + 60 * std.time.ns_per_s });
    try writeAtomicFile(tmp_dir, "enroll.token", tok_line, 0o600);

    const p256_seed: [EcdsaP256.KeyPair.seed_length]u8 = @splat(0x55);
    const p256_kp = try EcdsaP256.KeyPair.generateDeterministic(p256_seed);
    const sec1 = p256_kp.public_key.toUncompressedSec1();
    var pk_b64: [128]u8 = undefined;
    const pk_s = webauthn.base64UrlNoPadEncode(&sec1, &pk_b64);
    var cid_b64: [32]u8 = undefined;
    const cid_s = webauthn.base64UrlNoPadEncode("iphone-cred-1", &cid_b64);

    var body_buf: [512]u8 = undefined;
    const enroll_body = try std.fmt.bufPrint(&body_buf, "{{\"credId\":\"{s}\",\"pubkeySec1\":\"{s}\"}}", .{ cid_s, pk_s });
    var req_buf: [1024]u8 = undefined;
    const enroll_req = try std.fmt.bufPrint(&req_buf, "POST /api/enroll/{s} HTTP/1.1\r\nContent-Length: {d}\r\n\r\n{s}", .{ tok_hex, enroll_body.len, enroll_body });
    var resp_buf: [2048]u8 = undefined;
    const r1 = httpRoundtrip(&d, enroll_req, &resp_buf);
    try t.expect(std.mem.startsWith(u8, r1, "HTTP/1.1 200 OK"));
    try t.expect(d.passkey != null);

    // Token must be single-use (second POST -> 403).
    const r1_replay = httpRoundtrip(&d, enroll_req, &resp_buf);
    try t.expect(std.mem.startsWith(u8, r1_replay, "HTTP/1.1 403 Forbidden"));

    // 2. Stage pending request and query GET /api/pending.
    const args_h = cap.computeArgsHash(.root_herd_op, "restart tailscaled");
    var hash_hex: [64]u8 = undefined;
    _ = cap.encodeHex(&args_h, &hash_hex);
    const nonce: [16]u8 = @splat(0x42);
    const chal = webauthn.computeChallenge(nonce, args_h);
    d.pending = .{
        .active = true,
        .req_id = 7,
        .action = .root_herd_op,
        .args_hash = args_h,
        .hash_hex = hash_hex,
        .summary_len = 18,
        .nonce = nonce,
        .challenge = chal,
        .verdict = .waiting,
    };
    @memcpy(d.pending.summary_buf[0..18], "restart tailscaled");

    const r2 = httpRoundtrip(&d, "GET /api/pending HTTP/1.1\r\n\r\n", &resp_buf);
    try t.expect(std.mem.startsWith(u8, r2, "HTTP/1.1 200 OK"));
    try t.expect(std.mem.indexOf(u8, r2, "\"action\":\"root_herd_op\"") != null);
    try t.expect(std.mem.indexOf(u8, r2, "\"trust_phrase\":\"cobalt-cedar\"") != null);

    // 3. Build real signed P-256 WebAuthn assertion and POST /api/assert/7.
    var chal_b64: [64]u8 = undefined;
    const chal_s = webauthn.base64UrlNoPadEncode(&chal, &chal_b64);
    var cd_buf: [256]u8 = undefined;
    const cd_json = try std.fmt.bufPrint(&cd_buf, "{{\"type\":\"webauthn.get\",\"challenge\":\"{s}\",\"origin\":\"{s}\"}}", .{ chal_s, d.cfg.webauthn_origin });
    var auth_data: [37]u8 = undefined;
    var rph: [32]u8 = undefined;
    Sha256.hash(d.cfg.webauthn_rp_id, &rph, .{});
    @memcpy(auth_data[0..32], &rph);
    auth_data[32] = webauthn.FLAG_UP | webauthn.FLAG_UV;
    var cd_hash: [32]u8 = undefined;
    Sha256.hash(cd_json, &cd_hash, .{});

    // The same valid Face ID assertion for every action: the laptop-only ones must be refused
    // even though the signature is good.
    const laptop_only = [_]cap.ActionId{
        .root_system_switch, .root_firewall_apply, .root_roder_grab,
        .root_log_read,      .segel_unlock,        .varv_local_access,
        .cua_credential,     .cua_payment,         .cua_live_control,
    };
    for (std.enums.values(cap.ActionId), 1..) |action, sign_count| {
        d.pending.action = action;
        d.pending.verdict = .waiting;
        std.mem.writeInt(u32, auth_data[33..37], @intCast(sign_count), .big);
        var signer = try p256_kp.signer(null);
        signer.update(&auth_data);
        signer.update(&cd_hash);
        const sig = try signer.finalize();
        var der_buf: [EcdsaP256.Signature.der_encoded_length_max]u8 = undefined;
        const der = sig.toDer(&der_buf);

        var ad_b64: [128]u8 = undefined;
        var cd_b64: [512]u8 = undefined;
        var sg_b64: [160]u8 = undefined;
        const assert_body = try std.fmt.bufPrint(&body_buf, "{{\"authenticatorData\":\"{s}\",\"clientDataJSON\":\"{s}\",\"signature\":\"{s}\"}}", .{
            webauthn.base64UrlNoPadEncode(&auth_data, &ad_b64),
            webauthn.base64UrlNoPadEncode(cd_json, &cd_b64),
            webauthn.base64UrlNoPadEncode(der, &sg_b64),
        });
        const assert_req = try std.fmt.bufPrint(&req_buf, "POST /api/assert/7 HTTP/1.1\r\nContent-Length: {d}\r\n\r\n{s}", .{ assert_body.len, assert_body });
        const r3 = httpRoundtrip(&d, assert_req, &resp_buf);
        const refused = std.mem.indexOfScalar(cap.ActionId, &laptop_only, action) != null;
        try t.expect(std.mem.startsWith(u8, r3, if (refused) "HTTP/1.1 403 Forbidden" else "HTTP/1.1 200 OK"));
        try t.expectEqual(if (refused) PendingVerdict.waiting else PendingVerdict.webauthn_ok, d.pending.verdict);
    }
}
