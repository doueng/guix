//! bio-ssh-agent — Hardware/biogate-gated OpenSSH agent for SSH auth & jj signing.
//!
//! Speaks standard OpenSSH agent protocol (draft-miller-ssh-agent) over SSH_AUTH_SOCK:
//!   - SSH_AGENTC_REQUEST_IDENTITIES (11) -> SSH_AGENT_IDENTITIES_ANSWER (12)
//!   - SSH_AGENTC_SIGN_REQUEST       (13) -> inspects blob strictly:
//!       * "SSHSIG" + namespace "git" -> ActionId.jj_commit_sign
//!       * RFC 4252 userauth publickey -> ActionId.ssh_sign
//!       * Anything else -> REFUSED (fail closed; stops confused-deputy attacks!)
//!     Requests a fresh CapTokenV1 from biogate before signing with its Ed25519 key.
//!
//! The key lives in a 0600 file (default /var/lib/bio-ssh-agent/key) that only
//! `bio-ssh-agent init` creates. The daemon loads that identity or refuses to start: a new one
//! made on its own would invalidate every place the public key is trusted.
//! It runs as the system user bio-ssh-agent, so its clients (--uid, the only uid it answers)
//! cannot read the key and sign without a touch. Root still can; only a key in the SEP stops that.
const std = @import("std");
const linux = std.os.linux;
const cap = @import("cap.zig");

pub const SSH_AGENT_FAILURE: u8 = 5;
pub const SSH_AGENTC_REQUEST_IDENTITIES: u8 = 11;
pub const SSH_AGENT_IDENTITIES_ANSWER: u8 = 12;
pub const SSH_AGENTC_SIGN_REQUEST: u8 = 13;
pub const SSH_AGENT_SIGN_RESPONSE: u8 = 14;

pub const ClassifiedSignBlob = union(enum) {
    jj_commit_sign: struct { namespace: []const u8, hash_alg: []const u8 },
    ssh_sign: struct { username: []const u8, alg: []const u8 },
    unknown,
};

fn readSshString(data: []const u8, pos: *usize) ?[]const u8 {
    if (pos.* + 4 > data.len) return null;
    const len = std.mem.readInt(u32, data[pos.*..][0..4], .big);
    pos.* += 4;
    if (pos.* + len > data.len) return null;
    const s = data[pos.* .. pos.* + len];
    pos.* += len;
    return s;
}

/// Strictly classify the data blob passed in SSH_AGENTC_SIGN_REQUEST.
/// Fail closed on any unrecognized format to prevent confused-deputy signing.
pub fn classifySignBlob(blob: []const u8) ClassifiedSignBlob {
    // Case 1: OpenSSH SSHSIG ("SSHSIG" || string namespace || string reserved || string hash_alg || string H(message))
    if (blob.len >= 6 and std.mem.eql(u8, blob[0..6], "SSHSIG")) {
        var pos: usize = 6;
        const ns = readSshString(blob, &pos) orelse return .unknown;
        _ = readSshString(blob, &pos) orelse return .unknown; // reserved
        const halg = readSshString(blob, &pos) orelse return .unknown;
        _ = readSshString(blob, &pos) orelse return .unknown; // message hash
        if (pos != blob.len) return .unknown;
        if (std.mem.eql(u8, ns, "git")) {
            return .{ .jj_commit_sign = .{ .namespace = ns, .hash_alg = halg } };
        }
        return .unknown;
    }

    // Case 2: RFC 4252 §7 publickey userauth:
    //   string session_id || byte(50) || string username || string "ssh-connection" ||
    //   string "publickey" || byte(1) || string alg_name || string pubkey_blob
    // OpenSSH >= 8.9 on both ends uses its hostbound method instead, which appends the host key.
    var pos: usize = 0;
    _ = readSshString(blob, &pos) orelse return .unknown; // session_id
    if (pos >= blob.len or blob[pos] != 50) return .unknown;
    pos += 1;
    const user = readSshString(blob, &pos) orelse return .unknown;
    const svc = readSshString(blob, &pos) orelse return .unknown;
    if (!std.mem.eql(u8, svc, "ssh-connection")) return .unknown;
    const method = readSshString(blob, &pos) orelse return .unknown;
    const hostbound = std.mem.eql(u8, method, "publickey-hostbound-v00@openssh.com");
    if (!hostbound and !std.mem.eql(u8, method, "publickey")) return .unknown;
    if (pos >= blob.len or blob[pos] != 1) return .unknown;
    pos += 1;
    const alg = readSshString(blob, &pos) orelse return .unknown;
    _ = readSshString(blob, &pos) orelse return .unknown; // pubkey_blob
    if (hostbound) _ = readSshString(blob, &pos) orelse return .unknown; // server host key
    if (pos != blob.len) return .unknown;
    return .{ .ssh_sign = .{ .username = user, .alg = alg } };
}

fn writeU32Be(buf: []u8, pos: *usize, v: u32) void {
    std.mem.writeInt(u32, buf[pos.*..][0..4], v, .big);
    pos.* += 4;
}

fn writeSshString(buf: []u8, pos: *usize, s: []const u8) void {
    writeU32Be(buf, pos, @intCast(s.len));
    @memcpy(buf[pos.* .. pos.* + s.len], s);
    pos.* += s.len;
}

pub fn encodeEd25519PubkeyBlob(pk: [32]u8, out: *[51]u8) []const u8 {
    var pos: usize = 0;
    writeSshString(out, &pos, "ssh-ed25519");
    writeSshString(out, &pos, &pk);
    std.debug.assert(pos == 51);
    return out[0..pos];
}

// Deliberately not the OpenSSH private key format: `ssh-keygen -Y sign -f key.pub` falls back to
// the private file beside it when no agent answers, and would then sign without a touch.
const key_magic = "bio-ssh-agent-key-v1 ";
const key_file_len = key_magic.len + 64 + 1 + 64 + 1; // <seed hex> ' ' <pubkey hex> '\n'
const key_comment = "biogate-ed25519";

const KeyError = error{ NotInitialized, KeyLost, KeyExposed, KeyDamaged, PubMismatch, KeyIo };

fn keyErrorHelp(e: KeyError) []const u8 {
    return switch (e) {
        error.NotInitialized => "no signing key yet; create it once with `sudo -u bio-ssh-agent bio-ssh-agent init`",
        error.KeyLost => "the key is gone but its .pub remains; restore the key, or delete the .pub to accept a new identity from `bio-ssh-agent init`",
        error.KeyExposed => "the key must be a regular file you own with mode 0600; if nobody else read it, chmod 600 it",
        error.KeyDamaged => "the key file is damaged; restore it, or delete it and its .pub to accept a new identity from `bio-ssh-agent init`",
        error.PubMismatch => "the .pub beside the key belongs to another key; restore the matching pair, or delete the .pub to republish it with `bio-ssh-agent init`",
        error.KeyIo => "cannot read or write the key or its directory",
    };
}

fn pubPath(buf: *[512]u8, key_path: []const u8) KeyError![:0]const u8 {
    return std.fmt.bufPrintSentinel(buf, "{s}.pub", .{key_path}, 0) catch error.KeyIo;
}

/// `ssh-ed25519 <base64>`, without the comment.
fn pubLine(kp: cap.Ed25519.KeyPair, out: *[80]u8) []const u8 {
    var blob: [51]u8 = undefined;
    _ = encodeEd25519PubkeyBlob(kp.public_key.toBytes(), &blob);
    @memcpy(out[0..12], "ssh-ed25519 ");
    _ = std.base64.standard.Encoder.encode(out[12..], &blob);
    return out;
}

/// Reads at most buf.len bytes; null when the file cannot be read.
fn readFd(fd: i32, buf: []u8) ?[]u8 {
    var n: usize = 0;
    while (n < buf.len) {
        const rc = linux.read(fd, buf[n..].ptr, buf.len - n);
        if (!cap.ok(rc)) return null;
        if (rc == 0) break;
        n += rc;
    }
    return buf[0..n];
}

fn loadKey(path: [:0]const u8) KeyError!cap.Ed25519.KeyPair {
    // NONBLOCK so that a FIFO at the path is refused below rather than waited on.
    const rc = linux.open(path, .{ .ACCMODE = .RDONLY, .CLOEXEC = true, .NOFOLLOW = true, .NONBLOCK = true }, 0);
    switch (linux.errno(rc)) {
        .SUCCESS => {},
        .NOENT => {
            var buf: [512]u8 = undefined;
            const pub_rc = linux.readlink(try pubPath(&buf, path), &buf, 1);
            return if (linux.errno(pub_rc) == .NOENT) error.NotInitialized else error.KeyLost;
        },
        .LOOP => return error.KeyExposed,
        else => return error.KeyIo,
    }
    const fd: i32 = @intCast(rc);
    defer _ = linux.close(fd);

    var st: linux.Statx = undefined;
    if (!cap.ok(linux.statx(fd, "", linux.AT.EMPTY_PATH, .{ .UID = true, .TYPE = true, .MODE = true }, &st))) return error.KeyIo;
    if (st.mode & linux.S.IFMT != linux.S.IFREG or st.uid != linux.geteuid() or st.mode & 0o077 != 0) return error.KeyExposed;

    var buf: [key_file_len + 1]u8 = undefined;
    defer std.crypto.secureZero(u8, &buf);
    const text = readFd(fd, &buf) orelse return error.KeyIo;
    if (text.len != key_file_len or !std.mem.startsWith(u8, text, key_magic)) return error.KeyDamaged;
    const body = text[key_magic.len..];
    if (body[64] != ' ' or body[129] != '\n') return error.KeyDamaged;
    var seed: [32]u8 = undefined;
    defer std.crypto.secureZero(u8, &seed);
    var want_pub: [32]u8 = undefined;
    _ = cap.decodeHex(body[0..64], &seed) orelse return error.KeyDamaged;
    _ = cap.decodeHex(body[65..129], &want_pub) orelse return error.KeyDamaged;
    const kp = cap.Ed25519.KeyPair.generateDeterministic(seed) catch return error.KeyDamaged;
    // A flipped seed byte is still a valid seed, for an identity nobody trusts.
    if (!std.mem.eql(u8, &kp.public_key.toBytes(), &want_pub)) return error.KeyDamaged;
    return kp;
}

/// Creates PATH with DATA already in it, or returns false and leaves an existing PATH alone.
/// The unnamed file means a crash leaves neither half a key nor a stray copy of one.
fn publishNew(path: [:0]const u8, data: []const u8, mode: u32) KeyError!bool {
    const slash = std.mem.lastIndexOfScalar(u8, path, '/') orelse return error.KeyIo;
    var dir_buf: [512]u8 = undefined;
    const dir = std.fmt.bufPrintSentinel(&dir_buf, "{s}", .{if (slash == 0) "/" else path[0..slash]}, 0) catch return error.KeyIo;
    _ = linux.mkdir(dir, 0o700);

    const rc = linux.open(dir, .{ .ACCMODE = .WRONLY, .CLOEXEC = true, .TMPFILE = true, .DIRECTORY = true }, mode);
    if (!cap.ok(rc)) return error.KeyIo;
    const fd: i32 = @intCast(rc);
    defer _ = linux.close(fd);
    if (!writeAll(fd, data) or !cap.ok(linux.fsync(fd))) return error.KeyIo;

    var proc_buf: [64]u8 = undefined;
    const proc = std.fmt.bufPrintSentinel(&proc_buf, "/proc/self/fd/{d}", .{fd}, 0) catch return error.KeyIo;
    switch (linux.errno(linux.linkat(linux.AT.FDCWD, proc, linux.AT.FDCWD, path, linux.AT.SYMLINK_FOLLOW))) {
        .SUCCESS => {},
        .EXIST => return false,
        else => return error.KeyIo,
    }
    const d_rc = linux.open(dir, .{ .ACCMODE = .RDONLY, .CLOEXEC = true, .DIRECTORY = true }, 0);
    if (!cap.ok(d_rc)) return error.KeyIo;
    defer _ = linux.close(@intCast(d_rc));
    if (!cap.ok(linux.fsync(@intCast(d_rc)))) return error.KeyIo;
    return true;
}

fn publishPub(kp: cap.Ed25519.KeyPair, key_path: []const u8) KeyError!void {
    var path_buf: [512]u8 = undefined;
    const path = try pubPath(&path_buf, key_path);
    var line_buf: [80]u8 = undefined;
    const line = pubLine(kp, &line_buf);
    var text_buf: [128]u8 = undefined;
    const text = std.fmt.bufPrint(&text_buf, "{s} {s}\n", .{ line, key_comment }) catch return error.KeyIo;
    if (try publishNew(path, text, 0o644)) return;

    const rc = linux.open(path, .{ .ACCMODE = .RDONLY, .CLOEXEC = true, .NONBLOCK = true }, 0);
    if (!cap.ok(rc)) return error.PubMismatch;
    defer _ = linux.close(@intCast(rc));
    var have_buf: [80]u8 = undefined;
    const have = readFd(@intCast(rc), &have_buf) orelse return error.PubMismatch;
    if (!std.mem.eql(u8, have, line)) return error.PubMismatch;
}

/// Creates the identity when there is none, and otherwise keeps the one on disk.
fn initKey(path: [:0]const u8) KeyError!cap.Ed25519.KeyPair {
    const kp = loadKey(path) catch |e| switch (e) {
        error.NotInitialized => fresh: {
            var seed: [32]u8 = undefined;
            defer std.crypto.secureZero(u8, &seed);
            cap.fillRandom(&seed) catch return error.KeyIo;
            const new = cap.Ed25519.KeyPair.generateDeterministic(seed) catch return error.KeyIo;
            var text: [key_file_len]u8 = undefined;
            defer std.crypto.secureZero(u8, &text);
            @memcpy(text[0..key_magic.len], key_magic);
            const body = text[key_magic.len..];
            _ = cap.encodeHex(&seed, body[0..64]);
            body[64] = ' ';
            _ = cap.encodeHex(&new.public_key.toBytes(), body[65..129]);
            body[129] = '\n';
            // Losing the race to another init means adopting its identity.
            break :fresh if (try publishNew(path, &text, 0o600)) new else try loadKey(path);
        },
        else => return e,
    };
    try publishPub(kp, path);
    return kp;
}

fn keyFail(path: []const u8, e: KeyError) noreturn {
    var buf: [1024]u8 = undefined;
    const msg = std.fmt.bufPrint(&buf, "bio-ssh-agent: {s}: {s}\n", .{ path, keyErrorHelp(e) }) catch "bio-ssh-agent: signing key unusable\n";
    _ = writeAll(2, msg);
    linux.exit_group(1);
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

fn readExact(fd: i32, out: []u8) bool {
    var off: usize = 0;
    while (off < out.len) {
        const rc = linux.read(fd, out[off..].ptr, out.len - off);
        if (!cap.ok(rc) or rc == 0) return false;
        off += rc;
    }
    return true;
}

fn sendAgentFailure(fd: i32) void {
    const msg = [_]u8{ 0, 0, 0, 1, SSH_AGENT_FAILURE };
    _ = writeAll(fd, &msg);
}

fn requestBiogateApproval(
    biogate_sock: [:0]const u8,
    pubkey_path: [:0]const u8,
    verifier: *cap.CapVerifier,
    action: cap.ActionId,
    args_str: []const u8,
) bool {
    const pk = cap.loadPubkeyFile(pubkey_path) orelse return false;
    verifier.pubkey = pk;

    const s_rc = linux.socket(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.CLOEXEC, 0);
    if (!cap.ok(s_rc)) return false;
    const fd: i32 = @intCast(s_rc);
    defer _ = linux.close(fd);

    var addr = linux.sockaddr.un{ .path = @splat(0) };
    if (biogate_sock.len >= addr.path.len) return false;
    @memcpy(addr.path[0..biogate_sock.len], biogate_sock);
    if (!cap.ok(linux.connect(fd, @ptrCast(&addr), @sizeOf(linux.sockaddr.un)))) return false;

    var hex_buf: [512]u8 = undefined;
    const args_hex = cap.encodeHex(args_str, &hex_buf);
    var req_buf: [640]u8 = undefined;
    const req = std.fmt.bufPrint(&req_buf, "REQ {s} 10 {s}\n", .{ action.name(), args_hex }) catch return false;
    if (!writeAll(fd, req)) return false;

    var resp_buf: [512]u8 = undefined;
    var n: usize = 0;
    while (n < resp_buf.len) {
        const rc = linux.read(fd, resp_buf[n..].ptr, resp_buf.len - n);
        if (!cap.ok(rc) or rc == 0) break;
        n += rc;
        if (std.mem.indexOfScalar(u8, resp_buf[0..n], '\n') != null) break;
    }
    const resp = std.mem.trimEnd(u8, resp_buf[0..n], "\r\n");
    if (!std.mem.startsWith(u8, resp, "OK ")) return false;
    const tok = cap.decodeTokenHex(resp[3..]) orelse return false;

    // Self-verify the minted token against our own identity + biogate pubkey + nonce ring!
    const my_pid: i32 = @intCast(linux.getpid());
    const my_uid: u32 = linux.getuid();
    const my_gid: u32 = linux.getgid();
    const start = cap.readPidStarttime(my_pid) orelse return false;
    const self_exe_rc = linux.open("/proc/self/exe", .{ .ACCMODE = .RDONLY, .CLOEXEC = true }, 0);
    if (!cap.ok(self_exe_rc)) return false;
    const self_exe_fd: i32 = @intCast(self_exe_rc);
    defer _ = linux.close(self_exe_fd);
    const exe_h = cap.hashFdSha256(self_exe_fd) orelse return false;
    const args_h = cap.computeArgsHash(action, args_str);
    return verifier.verifyAndConsume(&tok, .{ .pid = my_pid, .uid = my_uid, .gid = my_gid }, start, exe_h, action, args_h, cap.boottimeNs()) == null;
}

pub fn main(init: std.process.Init.Minimal) !void {
    var sock_path: [:0]const u8 = "/run/bio-ssh-agent/socket";
    var biogate_sock: [:0]const u8 = "/run/biogate/req.sock";
    var pubkey_path: [:0]const u8 = "/run/biogate/pubkey";
    var allow_mock = false;
    var client_uid: u32 = 1000;
    var key_file: [:0]const u8 = "/var/lib/bio-ssh-agent/key";

    var args_buf: [32][:0]const u8 = undefined;
    var argc: usize = 0;
    var it = std.process.Args.Iterator.init(init.args);
    _ = it.skip();
    while (it.next()) |a| {
        if (argc == args_buf.len) return error.Usage;
        args_buf[argc] = a;
        argc += 1;
    }
    const init_only = argc > 0 and std.mem.eql(u8, args_buf[0], "init");
    var i: usize = @intFromBool(init_only);
    while (i < argc) : (i += 1) {
        const a = args_buf[i];
        if (std.mem.eql(u8, a, "--allow-mock-tokens")) {
            allow_mock = true;
            continue;
        }
        if (i + 1 >= argc) return error.Usage;
        const v = args_buf[i + 1];
        i += 1;
        if (std.mem.eql(u8, a, "--socket")) sock_path = v else if (std.mem.eql(u8, a, "--biogate-socket")) biogate_sock = v else if (std.mem.eql(u8, a, "--biogate-pubkey")) pubkey_path = v else if (std.mem.eql(u8, a, "--key-file")) key_file = v else if (std.mem.eql(u8, a, "--uid")) client_uid = try std.fmt.parseInt(u32, v, 10) else return error.Usage;
    }

    if (init_only) {
        const kp = initKey(key_file) catch |e| keyFail(key_file, e);
        var line_buf: [80]u8 = undefined;
        var out: [128]u8 = undefined;
        _ = writeAll(1, try std.fmt.bufPrint(&out, "{s} {s}\n", .{ pubLine(kp, &line_buf), key_comment }));
        return;
    }

    // In production (root biogate), mark non-dumpable to block same-UID ptrace.
    // In --allow-mock-tokens test mode, biogate runs unprivileged and must open /proc/<pid>/exe.
    if (!allow_mock) cap.setNonDumpable();

    const kp = loadKey(key_file) catch |e| keyFail(key_file, e);
    cap.lockSecretMemory(@ptrCast(&kp.secret_key), @sizeOf(@TypeOf(kp.secret_key)));

    var pk_blob: [51]u8 = undefined;
    _ = encodeEd25519PubkeyBlob(kp.public_key.toBytes(), &pk_blob);

    const s_rc = linux.socket(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.CLOEXEC, 0);
    if (!cap.ok(s_rc)) return error.SocketFailed;
    const srv: i32 = @intCast(s_rc);
    defer _ = linux.close(srv);

    var addr = linux.sockaddr.un{ .path = @splat(0) };
    if (sock_path.len >= addr.path.len) return error.PathTooLong;
    @memcpy(addr.path[0..sock_path.len], sock_path);
    _ = linux.unlink(sock_path);
    if (!cap.ok(linux.bind(srv, @ptrCast(&addr), @sizeOf(linux.sockaddr.un)))) return error.BindFailed;
    if (!cap.ok(linux.listen(srv, 16))) return error.ListenFailed;
    // The client has another uid, so the check after accept is what keeps the rest out.
    _ = linux.chmod(sock_path, 0o666);

    var verifier = cap.CapVerifier{ .pubkey = @splat(0), .allow_mock = allow_mock };
    // The kernel reaps the per-client children.
    const ignore = linux.Sigaction{ .handler = .{ .handler = linux.SIG.IGN }, .mask = linux.sigemptyset(), .flags = 0 };
    _ = linux.sigaction(linux.SIG.CHLD, &ignore, null);

    while (true) {
        const c_rc = linux.accept4(srv, null, null, linux.SOCK.CLOEXEC);
        if (!cap.ok(c_rc)) continue;
        const c: i32 = @intCast(c_rc);
        defer _ = linux.close(c);
        const peer = cap.peerCred(c) orelse continue;
        if (peer.uid != client_uid) continue;

        // Every ssh in the session comes here through SSH_AUTH_SOCK, so one client that waits for
        // a touch, or never hangs up, must not hold up the others.
        if (linux.fork() != 0) continue;
        _ = linux.close(srv);
        defer linux.exit_group(0);
        // Memory locks do not survive fork.
        cap.lockSecretMemory(@ptrCast(&kp.secret_key), @sizeOf(@TypeOf(kp.secret_key)));

        while (true) {
            var hdr: [4]u8 = undefined;
            if (!readExact(c, &hdr)) break;
            const mlen = std.mem.readInt(u32, &hdr, .big);
            if (mlen == 0 or mlen > 16384) {
                sendAgentFailure(c);
                break;
            }
            var msg_buf: [16384]u8 = undefined;
            if (!readExact(c, msg_buf[0..mlen])) break;
            const kind = msg_buf[0];
            const payload = msg_buf[1..mlen];

            if (kind == SSH_AGENTC_REQUEST_IDENTITIES) {
                var out: [256]u8 = undefined;
                var pos: usize = 4;
                out[pos] = SSH_AGENT_IDENTITIES_ANSWER;
                pos += 1;
                writeU32Be(&out, &pos, 1);
                writeSshString(&out, &pos, &pk_blob);
                writeSshString(&out, &pos, key_comment);
                std.mem.writeInt(u32, out[0..4], @intCast(pos - 4), .big);
                _ = writeAll(c, out[0..pos]);
            } else if (kind == SSH_AGENTC_SIGN_REQUEST) {
                var pos: usize = 0;
                const req_pk = readSshString(payload, &pos) orelse {
                    sendAgentFailure(c);
                    continue;
                };
                const data = readSshString(payload, &pos) orelse {
                    sendAgentFailure(c);
                    continue;
                };
                if (!std.mem.eql(u8, req_pk, &pk_blob)) {
                    sendAgentFailure(c);
                    continue;
                }
                const cls = classifySignBlob(data);
                var args_str_buf: [160]u8 = undefined;
                var digest: [32]u8 = undefined;
                cap.Sha256.hash(data, &digest, .{});
                var dig_hex: [64]u8 = undefined;
                _ = cap.encodeHex(&digest, &dig_hex);

                const act_and_args: ?struct { a: cap.ActionId, s: []const u8 } = switch (cls) {
                    .jj_commit_sign => |j| .{
                        .a = .jj_commit_sign,
                        .s = std.fmt.bufPrint(&args_str_buf, "ns={s}:{s}:{s}", .{ j.namespace, j.hash_alg, dig_hex[0..16] }) catch "jj",
                    },
                    .ssh_sign => |u| .{
                        .a = .ssh_sign,
                        .s = std.fmt.bufPrint(&args_str_buf, "user={s}:{s}", .{ u.username, dig_hex[0..16] }) catch "ssh",
                    },
                    .unknown => null,
                };
                const aa = act_and_args orelse {
                    sendAgentFailure(c);
                    continue;
                };
                if (!requestBiogateApproval(biogate_sock, pubkey_path, &verifier, aa.a, aa.s)) {
                    sendAgentFailure(c);
                    continue;
                }
                const sig = kp.sign(data, null) catch {
                    sendAgentFailure(c);
                    continue;
                };
                var sig_blob: [83]u8 = undefined;
                var sp: usize = 0;
                writeSshString(&sig_blob, &sp, "ssh-ed25519");
                writeSshString(&sig_blob, &sp, &sig.toBytes());

                var out: [128]u8 = undefined;
                var op: usize = 4;
                out[op] = SSH_AGENT_SIGN_RESPONSE;
                op += 1;
                writeSshString(&out, &op, sig_blob[0..sp]);
                std.mem.writeInt(u32, out[0..4], @intCast(op - 4), .big);
                _ = writeAll(c, out[0..op]);
            } else {
                sendAgentFailure(c);
            }
        }
    }
}

test "bio-ssh-agent classifies SSHSIG git vs RFC4252 userauth and fails closed on unknown" {
    const t = std.testing;

    // 1. Valid SSHSIG git blob
    var sshsig: [128]u8 = undefined;
    @memcpy(sshsig[0..6], "SSHSIG");
    var p: usize = 6;
    writeSshString(&sshsig, &p, "git");
    writeSshString(&sshsig, &p, "");
    writeSshString(&sshsig, &p, "sha512");
    writeSshString(&sshsig, &p, "0123456789abcdef");
    switch (classifySignBlob(sshsig[0..p])) {
        .jj_commit_sign => |j| try t.expectEqualStrings("git", j.namespace),
        else => return error.ExpectedJjSign,
    }

    // 2. Non-git SSHSIG namespace MUST fail closed
    var bad_ns: [128]u8 = undefined;
    @memcpy(bad_ns[0..6], "SSHSIG");
    p = 6;
    writeSshString(&bad_ns, &p, "file");
    writeSshString(&bad_ns, &p, "");
    writeSshString(&bad_ns, &p, "sha512");
    writeSshString(&bad_ns, &p, "0123");
    try t.expect(classifySignBlob(bad_ns[0..p]) == .unknown);

    // 3. Valid RFC 4252 publickey userauth blob
    var ua: [256]u8 = undefined;
    p = 0;
    writeSshString(&ua, &p, "session-id-bytes");
    ua[p] = 50;
    p += 1;
    writeSshString(&ua, &p, "engstrand");
    writeSshString(&ua, &p, "ssh-connection");
    writeSshString(&ua, &p, "publickey");
    ua[p] = 1;
    p += 1;
    writeSshString(&ua, &p, "ssh-ed25519");
    writeSshString(&ua, &p, "pkblob");
    switch (classifySignBlob(ua[0..p])) {
        .ssh_sign => |s| try t.expectEqualStrings("engstrand", s.username),
        else => return error.ExpectedSshSign,
    }

    // 4. Arbitrary / hostile blob fails closed
    try t.expect(classifySignBlob("sign this arbitrary challenge") == .unknown);
}

/// What the key directory should hold, tracked without reading it back through the code under test.
const KeyModel = struct {
    const Key = enum { absent, good, damaged };
    const Pub = enum { absent, good, foreign };
    /// The identity the last successful first init gave, and the bytes it wrote.
    id: ?[32]u8 = null,
    backup: [key_file_len]u8 = undefined,
    key: Key = .absent,
    exposed: bool = false,
    pub_file: Pub = .absent,

    fn loadRefusal(m: *const KeyModel) ?KeyError {
        if (m.key == .absent) return if (m.pub_file == .absent) error.NotInitialized else error.KeyLost;
        if (m.exposed) return error.KeyExposed;
        return if (m.key == .damaged) error.KeyDamaged else null;
    }
};

fn putFile(path: [:0]const u8, data: []const u8, mode: u32) !void {
    _ = linux.unlink(path);
    const rc = linux.open(path, .{ .ACCMODE = .WRONLY, .CREAT = true, .EXCL = true, .CLOEXEC = true }, 0o600);
    if (!cap.ok(rc)) return error.TestWrite;
    defer _ = linux.close(@intCast(rc));
    if (!writeAll(@intCast(rc), data) or !cap.ok(linux.chmod(path, mode))) return error.TestWrite;
}

fn getFile(path: [:0]const u8, buf: []u8) !?[]u8 {
    const rc = linux.open(path, .{ .ACCMODE = .RDONLY, .CLOEXEC = true }, 0);
    if (linux.errno(rc) == .NOENT) return null;
    if (!cap.ok(rc)) return error.TestRead;
    defer _ = linux.close(@intCast(rc));
    return readFd(@intCast(rc), buf) orelse error.TestRead;
}

const KeyReach = std.EnumArray(enum {
    created, restarted, init_kept, pub_republished, not_initialized, key_lost, key_exposed, key_damaged, pub_mismatch, harmless_case_flip,
}, usize);

fn checkKeyCase(seed: u64, reach: *KeyReach) !void {
    const t = std.testing;
    var prng = std.Random.DefaultPrng.init(seed);
    const r = prng.random();
    var dir_buf: [128]u8 = undefined;
    const dir = try std.fmt.bufPrintSentinel(&dir_buf, "/tmp/bio-ssh-agent-key-{d}-{x}", .{ linux.getpid(), seed }, 0);
    var key_buf: [160]u8 = undefined;
    const key = try std.fmt.bufPrintSentinel(&key_buf, "{s}/key", .{dir}, 0);
    var pub_buf: [160]u8 = undefined;
    const pub_file = try std.fmt.bufPrintSentinel(&pub_buf, "{s}/key.pub", .{dir}, 0);
    defer {
        _ = linux.unlink(key);
        _ = linux.unlink(pub_file);
        _ = linux.rmdir(dir);
    }

    const Op = enum { init, restart, rm_key, rm_pub, restore, foreign_pub, chmod, damage };
    // Swarm: some ops are off for a whole case, so states that a mixed run undoes can build up.
    var weights: [8]u32 = undefined;
    for (&weights) |*w| w.* = if (r.uintLessThan(u8, 3) == 0) 0 else r.intRangeAtMost(u32, 1, 6);
    if (r.uintLessThan(u8, 8) != 0) weights[@intFromEnum(Op.init)] = r.intRangeAtMost(u32, 2, 6);
    weights[@intFromEnum(Op.restart)] += 1;
    const steps = switch (r.uintLessThan(u8, 4)) {
        0 => r.intRangeAtMost(usize, 1, 4),
        1, 2 => r.intRangeAtMost(usize, 5, 24),
        else => r.intRangeAtMost(usize, 25, 80),
    };

    var m = KeyModel{};
    for (0..steps) |_| {
        var before_buf: [512]u8 = undefined;
        const before = try getFile(key, &before_buf);
        const op: Op = @enumFromInt(r.weightedIndex(u32, &weights));
        switch (op) {
            .init => {
                const first = m.key == .absent and m.pub_file == .absent;
                const refusal: ?KeyError = if (first) null else m.loadRefusal() orelse
                    if (m.pub_file == .foreign) error.PubMismatch else null;
                if (refusal) |want| {
                    try t.expectError(want, initKey(key));
                    if (want == error.PubMismatch) reach.getPtr(.pub_mismatch).* += 1;
                } else {
                    const got = (try initKey(key)).public_key.toBytes();
                    if (first) {
                        if (m.id) |old| try t.expect(!std.mem.eql(u8, &old, &got));
                        const bytes = (try getFile(key, &before_buf)).?;
                        try t.expectEqual(@as(usize, key_file_len), bytes.len);
                        m = .{ .id = got, .key = .good };
                        @memcpy(&m.backup, bytes);
                        reach.getPtr(.created).* += 1;
                    } else {
                        try t.expectEqualSlices(u8, &m.id.?, &got);
                        reach.getPtr(if (m.pub_file == .absent) .pub_republished else .init_kept).* += 1;
                    }
                    m.pub_file = .good;
                }
                if (!first) {
                    var after_buf: [512]u8 = undefined;
                    const after = try getFile(key, &after_buf);
                    try t.expectEqual(before == null, after == null);
                    if (before) |b| try t.expectEqualSlices(u8, b, after.?);
                }
            },
            .restart => {}, // every step ends in one
            .rm_key => {
                _ = linux.unlink(key);
                m.key = .absent;
            },
            .rm_pub => {
                _ = linux.unlink(pub_file);
                m.pub_file = .absent;
            },
            .restore => if (m.id != null) {
                try putFile(key, &m.backup, 0o600);
                m.key = .good;
                m.exposed = false;
            },
            .foreign_pub => if (m.id != null) {
                const other = try cap.Ed25519.KeyPair.generateDeterministic(@splat(r.int(u8)));
                var line: [80]u8 = undefined;
                try putFile(pub_file, pubLine(other, &line), 0o644);
                m.pub_file = .foreign;
            },
            .chmod => if (m.key != .absent) {
                const modes = [_]u32{ 0o600, 0o400, 0o700, 0o640, 0o604, 0o620, 0o601, 0o644, 0o666 };
                const mode = modes[r.uintLessThan(usize, modes.len)];
                if (!cap.ok(linux.chmod(key, mode))) return error.TestChmod;
                m.exposed = mode % 64 != 0;
            },
            .damage => if (m.id != null) {
                var bytes: [key_file_len + 9]u8 = undefined;
                @memcpy(bytes[0..key_file_len], &m.backup);
                var len: usize = key_file_len;
                m.key = .damaged;
                switch (r.uintLessThan(u8, 4)) {
                    0 => len = r.uintLessThan(usize, key_file_len),
                    1 => {
                        len += r.intRangeAtMost(usize, 1, 9);
                        r.bytes(bytes[key_file_len..len]);
                    },
                    else => {
                        const at = r.uintLessThan(usize, key_file_len);
                        const old = bytes[at];
                        // Bit 5 alone turns a hex letter into its other case, the same number.
                        bytes[at] ^= if (r.boolean()) 0x20 else r.intRangeAtMost(u8, 1, 255);
                        const o = std.fmt.charToDigit(old, 16) catch 16;
                        const n = std.fmt.charToDigit(bytes[at], 16) catch 17;
                        if (at >= key_magic.len and o == n) {
                            m.key = .good;
                            reach.getPtr(.harmless_case_flip).* += 1;
                        }
                    },
                }
                try putFile(key, bytes[0..len], 0o600);
                m.exposed = false;
            },
        }

        if (m.loadRefusal()) |want| {
            try t.expectError(want, loadKey(key));
            reach.getPtr(switch (want) {
                error.NotInitialized => .not_initialized,
                error.KeyLost => .key_lost,
                error.KeyExposed => .key_exposed,
                else => .key_damaged,
            }).* += 1;
        } else {
            try t.expectEqualSlices(u8, &m.id.?, &(try loadKey(key)).public_key.toBytes());
            reach.getPtr(.restarted).* += 1;
        }
    }
}

test "a restart gives the initialized identity or refuses, and only a first init makes one (seeded model)" {
    // BIO_SSH_AGENT_SEED=<n> replays one failing case.
    if (std.testing.environ.getPosix("BIO_SSH_AGENT_SEED")) |s| {
        var reach = KeyReach.initFill(0);
        return checkKeyCase(try std.fmt.parseInt(u64, s, 0), &reach);
    }
    var reach = KeyReach.initFill(0);
    for (0..300) |seed| {
        checkKeyCase(seed, &reach) catch |e| {
            std.debug.print("key identity property failed: BIO_SSH_AGENT_SEED={d} ({s})\n", .{ seed, @errorName(e) });
            return e;
        };
    }
    var it = reach.iterator();
    while (it.next()) |e| if (e.value.* == 0) {
        std.debug.print("never reached: {s}\n", .{@tagName(e.key)});
        return error.ReachClaimMissed;
    };
}
