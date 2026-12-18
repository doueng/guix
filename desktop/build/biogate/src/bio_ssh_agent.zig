//! bio-ssh-agent — Hardware/biogate-gated OpenSSH agent for SSH auth & jj signing.
//!
//! Speaks standard OpenSSH agent protocol (draft-miller-ssh-agent) over SSH_AUTH_SOCK:
//!   - SSH_AGENTC_REQUEST_IDENTITIES (11) -> SSH_AGENT_IDENTITIES_ANSWER (12)
//!   - SSH_AGENTC_SIGN_REQUEST       (13) -> inspects blob strictly:
//!       * "SSHSIG" + namespace "git" -> ActionId.jj_commit_sign
//!       * RFC 4252 userauth publickey -> ActionId.ssh_sign
//!       * Anything else -> REFUSED (fail closed; stops confused-deputy attacks!)
//!     Requests a fresh CapTokenV1 from biogate before signing with its isolated
//!     Ed25519 key held in mlock()'d RAM.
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
    var pos: usize = 0;
    _ = readSshString(blob, &pos) orelse return .unknown; // session_id
    if (pos >= blob.len or blob[pos] != 50) return .unknown;
    pos += 1;
    const user = readSshString(blob, &pos) orelse return .unknown;
    const svc = readSshString(blob, &pos) orelse return .unknown;
    if (!std.mem.eql(u8, svc, "ssh-connection")) return .unknown;
    const method = readSshString(blob, &pos) orelse return .unknown;
    if (!std.mem.eql(u8, method, "publickey")) return .unknown;
    if (pos >= blob.len or blob[pos] != 1) return .unknown;
    pos += 1;
    const alg = readSshString(blob, &pos) orelse return .unknown;
    _ = readSshString(blob, &pos) orelse return .unknown; // pubkey_blob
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
    var sock_path: [:0]const u8 = "/run/user/1000/bio-ssh-agent.sock";
    var biogate_sock: [:0]const u8 = "/run/biogate/req.sock";
    var pubkey_path: [:0]const u8 = "/run/biogate/pubkey";
    var allow_mock = false;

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
            allow_mock = true;
            continue;
        }
        if (i + 1 >= argc) return error.Usage;
        const v = args_buf[i + 1];
        i += 1;
        if (std.mem.eql(u8, a, "--socket")) sock_path = v else if (std.mem.eql(u8, a, "--biogate-socket")) biogate_sock = v else if (std.mem.eql(u8, a, "--biogate-pubkey")) pubkey_path = v else return error.Usage;
    }

    // In production (root biogate), mark non-dumpable to block same-UID ptrace.
    // In --allow-mock-tokens test mode, biogate runs unprivileged and must open /proc/<pid>/exe.
    if (!allow_mock) cap.setNonDumpable();

    // Generate Tier A isolated Ed25519 key in mlock()'d RAM.
    var seed: [cap.Ed25519.KeyPair.seed_length]u8 = undefined;
    try cap.fillRandom(&seed);
    defer std.crypto.secureZero(u8, &seed);
    const kp = try cap.Ed25519.KeyPair.generateDeterministic(seed);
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
    _ = linux.chmod(sock_path, 0o600);

    var verifier = cap.CapVerifier{ .pubkey = @splat(0), .allow_mock = allow_mock };

    while (true) {
        const c_rc = linux.accept4(srv, null, null, linux.SOCK.CLOEXEC);
        if (!cap.ok(c_rc)) continue;
        const c: i32 = @intCast(c_rc);
        defer _ = linux.close(c);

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
                const comment = "biogate-ed25519";
                var out: [256]u8 = undefined;
                var pos: usize = 4;
                out[pos] = SSH_AGENT_IDENTITIES_ANSWER;
                pos += 1;
                writeU32Be(&out, &pos, 1);
                writeSshString(&out, &pos, &pk_blob);
                writeSshString(&out, &pos, comment);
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
