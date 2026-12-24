//! Shared 192-byte Ed25519 capability wire format, verifier, and peer identity
//! inspection (SO_PEERPIDFD + SO_PEERCRED + /proc/<pid>/stat + /proc/<pid>/exe).
//!
//! Shared across biogate (minter), root-helper, cap-execd, and bio-ssh-agent.
//! Calls Z3+Quint-verified predicates from cap_policy_malm.zig.
const std = @import("std");
const linux = std.os.linux;
const policy = @import("cap_policy_malm.zig");

pub const Ed25519 = std.crypto.sign.Ed25519;
pub const Sha256 = std.crypto.hash.sha2.Sha256;

pub const magic_v1: [4]u8 = .{ 'B', 'G', 'C', 1 };
pub const sig_domain = "biogate-cap-v1\x00";
pub const max_ttl_ns: u64 = 15 * std.time.ns_per_s;
pub const settle_guard_ns: u64 = 500 * std.time.ns_per_ms;

pub const AuthMethod = enum(u8) {
    touchid_sep = 1, // Physical Mesa sensor match via /dev/sep-bio (SBIO)
    webauthn_phone = 2, // iPhone Face ID/Touch ID Passkey assertion over Tailscale :8444
    pam_password = 3, // Local password fallback (post-boot or SEP lockout)
    mock_test = 255, // Only accepted when verifier launched with --allow-mock-tokens

    pub fn fromU8(v: u8) ?AuthMethod {
        return switch (v) {
            1 => .touchid_sep,
            2 => .webauthn_phone,
            3 => .pam_password,
            255 => .mock_test,
            else => null,
        };
    }

    pub fn name(self: AuthMethod) []const u8 {
        return switch (self) {
            .touchid_sep => "touchid_sep",
            .webauthn_phone => "webauthn_phone",
            .pam_password => "pam_password",
            .mock_test => "mock_test",
        };
    }
};

pub const ActionId = enum(u16) {
    root_reboot = 0x0001,
    root_system_switch = 0x0002,
    root_firewall_apply = 0x0003,
    root_herd_op = 0x0004,
    root_roder_grab = 0x0005,
    root_log_read = 0x0006,
    segel_unlock = 0x0101,
    varv_vcs_push = 0x0201,
    varv_local_access = 0x0202,
    varv_net_egress = 0x0203,
    varv_budget_override = 0x0204,
    ssh_sign = 0x0301,
    jj_commit_sign = 0x0302,
    cua_submit = 0x0401,
    cua_credential = 0x0402,
    cua_payment = 0x0403,
    cua_live_control = 0x0404,

    pub fn fromName(s: []const u8) ?ActionId {
        return std.meta.stringToEnum(ActionId, s);
    }

    pub fn name(self: ActionId) []const u8 {
        return @tagName(self);
    }

    pub fn riskLevel(self: ActionId) []const u8 {
        return switch (self) {
            .root_reboot, .root_system_switch, .root_firewall_apply, .varv_local_access, .cua_credential, .cua_payment, .cua_live_control => "danger",
            .root_herd_op, .root_roder_grab, .root_log_read, .varv_vcs_push, .varv_net_egress, .cua_submit => "warn",
            .segel_unlock, .varv_budget_override, .ssh_sign, .jj_commit_sign => "normal",
        };
    }

    pub fn allowsPhoneWebAuthn(self: ActionId) bool {
        return switch (self) {
            // Root-equivalent system mutations & local/ secrets require local confirmation
            // unless explicitly overridden in policy; safe remote ops allow iPhone Face ID.
            .root_reboot,
            .root_herd_op,
            .varv_vcs_push,
            .varv_net_egress,
            .varv_budget_override,
            .ssh_sign,
            .jj_commit_sign,
            .cua_submit,
            => true,
            .root_system_switch,
            .root_firewall_apply,
            .root_roder_grab,
            .root_log_read,
            .segel_unlock,
            .varv_local_access,
            .cua_credential,
            .cua_payment,
            .cua_live_control,
            => false,
        };
    }

    /// Whether biogate takes a phone assertion for this action. The older actions above that are
    /// laptop-only on paper have always accepted one (make switch with the lid closed), so only the
    /// cua_ actions are held to allowsPhoneWebAuthn until the owner decides to close the rest.
    pub fn acceptsPhoneAssertion(self: ActionId) bool {
        return switch (self) {
            .cua_submit, .cua_credential, .cua_payment, .cua_live_control => self.allowsPhoneWebAuthn(),
            else => true,
        };
    }
};

pub const CapTokenBody = extern struct {
    magic: [4]u8 = magic_v1, // 0..4
    flags: u8 = 1, // 4..5   bit 0: single_use (always 1 in v1)
    auth_method: AuthMethod, // 5..6
    action_id: ActionId, // 6..8
    uid: u32, // 8..12  SO_PEERCRED uid of requester
    pid: i32, // 12..16 SO_PEERCRED pid of requester
    pid_starttime: u64, // 16..24 /proc/<pid>/stat field 22 (defeats PID reuse)
    issued_mono_ns: u64, // 24..32 CLOCK_BOOTTIME nanoseconds
    expiry_mono_ns: u64, // 32..40 issued_mono_ns + ttl_ns (max 15s)
    sep_match_epoch: u64, // 40..48 monotonic counter incremented per attestation
    exe_sha256: [32]u8, // 48..80 SHA-256 of open(/proc/<pid>/exe) at request time
    args_sha256: [32]u8, // 80..112 SHA-256(action_id_le16 || "\0" || canonical_args)
    nonce: [16]u8, // 112..128 128-bit CSPRNG single-use nonce
};

pub const CapTokenV1 = extern struct {
    body: CapTokenBody, // 0..128
    sig: [64]u8, // 128..192 Ed25519(biogate_sk, "biogate-cap-v1\x00" || body)

    comptime {
        std.debug.assert(@sizeOf(CapTokenBody) == 128);
        std.debug.assert(@sizeOf(CapTokenV1) == 192);
    }

    pub fn toBytes(self: *const CapTokenV1) [192]u8 {
        return std.mem.asBytes(self).*;
    }

    pub fn fromBytes(raw: *const [192]u8) CapTokenV1 {
        return std.mem.bytesToValue(CapTokenV1, raw);
    }
};

pub fn computeArgsHash(action_id: ActionId, canonical_args: []const u8) [32]u8 {
    var h = Sha256.init(.{});
    var id_le: [2]u8 = undefined;
    std.mem.writeInt(u16, &id_le, @intFromEnum(action_id), .little);
    h.update(&id_le);
    h.update(&[_]u8{0});
    h.update(canonical_args);
    var out: [32]u8 = undefined;
    h.final(&out);
    return out;
}

fn isNixBase32Hash(hash_part: []const u8) bool {
    if (hash_part.len != 32) return false;
    for (hash_part) |c| {
        const ok_c = (c >= '0' and c <= '9') or (c >= 'a' and c <= 'z');
        if (!ok_c or c == 'e' or c == 'o' or c == 't' or c == 'u') return false;
    }
    return true;
}

/// The 32-char hash of `/gnu/store/<hash><suffix>`, or null when the path has any other shape
/// (traversal, spaces, wrong suffix), so callers never build argv or prompts from a loose path.
pub fn storeHash(path: []const u8, suffix: []const u8) ?[]const u8 {
    const prefix = "/gnu/store/";
    if (path.len != prefix.len + 32 + suffix.len) return null;
    if (!std.mem.startsWith(u8, path, prefix) or !std.mem.endsWith(u8, path, suffix)) return null;
    const h = path[prefix.len .. prefix.len + 32];
    return if (isNixBase32Hash(h)) h else null;
}

/// root_system_switch args: `<program> <system>`, the activate-system.scm make switch built and
/// the -system it activates. Both sit under the token's args hash, so biogate's prompt and
/// cap-execd's post-activation check name the same build the token was minted for.
pub const SystemSwitchArgs = struct {
    program: []const u8,
    system: []const u8,

    pub fn programHash(self: SystemSwitchArgs) []const u8 {
        return self.program[11..43];
    }
};

pub fn parseSystemSwitchArgs(args: []const u8) ?SystemSwitchArgs {
    const sp = std.mem.indexOfScalar(u8, args, ' ') orelse return null;
    const program = args[0..sp];
    const system = args[sp + 1 ..];
    _ = storeHash(program, "-activate-system.scm") orelse return null;
    _ = storeHash(system, "-system") orelse return null;
    return .{ .program = program, .system = system };
}

pub fn signToken(kp: Ed25519.KeyPair, body: CapTokenBody) !CapTokenV1 {
    var msg: [sig_domain.len + 128]u8 = undefined;
    @memcpy(msg[0..sig_domain.len], sig_domain);
    @memcpy(msg[sig_domain.len..], std.mem.asBytes(&body));
    const sig = try kp.sign(&msg, null);
    return .{
        .body = body,
        .sig = sig.toBytes(),
    };
}

pub fn encodeHex(bytes: []const u8, out: []u8) []const u8 {
    const alphabet = "0123456789abcdef";
    std.debug.assert(out.len >= bytes.len * 2);
    for (bytes, 0..) |b, i| {
        out[i * 2] = alphabet[b >> 4];
        out[i * 2 + 1] = alphabet[b & 0x0f];
    }
    return out[0 .. bytes.len * 2];
}

fn hexNib(c: u8) ?u8 {
    return switch (c) {
        '0'...'9' => c - '0',
        'a'...'f' => c - 'a' + 10,
        'A'...'F' => c - 'A' + 10,
        else => null,
    };
}

pub fn decodeHex(hex: []const u8, out: []u8) ?[]u8 {
    if (hex.len % 2 != 0 or out.len < hex.len / 2) return null;
    const n = hex.len / 2;
    for (0..n) |i| {
        const hi = hexNib(hex[i * 2]) orelse return null;
        const lo = hexNib(hex[i * 2 + 1]) orelse return null;
        out[i] = (hi << 4) | lo;
    }
    return out[0..n];
}

pub fn decodeTokenHex(hex: []const u8) ?CapTokenV1 {
    if (hex.len != 384) return null;
    var raw: [192]u8 = undefined;
    _ = decodeHex(hex, &raw) orelse return null;
    // Validate enum discriminants before interpreting bytes as CapTokenV1.
    if (AuthMethod.fromU8(raw[5]) == null) return null;
    const act_u16 = std.mem.readInt(u16, raw[6..8], .little);
    if (std.enums.fromInt(ActionId, act_u16) == null) return null;
    return CapTokenV1.fromBytes(&raw);
}

pub const Ucred = extern struct { pid: i32, uid: u32, gid: u32 };

pub const PeerIdentity = struct {
    uid: u32,
    gid: u32,
    pid: i32,
    pid_starttime: u64,
    exe_sha256: [32]u8,
    pidfd: i32 = -1,

    pub fn deinit(self: *PeerIdentity) void {
        if (self.pidfd >= 0) {
            _ = linux.close(self.pidfd);
            self.pidfd = -1;
        }
    }
};

const NonceEntry = struct {
    nonce: [16]u8,
    expiry_mono_ns: u64,
};

pub const CapVerifier = struct {
    pubkey: [32]u8,
    seen: [256]NonceEntry = undefined,
    seen_len: usize = 0,
    allow_mock: bool = false,

    pub fn verifyAndConsume(
        self: *CapVerifier,
        tok: *const CapTokenV1,
        peer: Ucred,
        peer_starttime: u64,
        peer_exe_sha256: [32]u8,
        expected_action: ActionId,
        expected_args_sha256: [32]u8,
        now_mono_ns: u64,
    ) ?[]const u8 {
        if (!std.mem.eql(u8, &tok.body.magic, &magic_v1)) return "bad token version";
        if ((tok.body.flags & 1) == 0) return "missing single_use flag";
        if (!policy.mock_allowed(@intFromEnum(tok.body.auth_method), self.allow_mock))
            return "mock token refused";
        if (tok.body.action_id != expected_action) return "action mismatch";
        if (tok.body.uid != peer.uid or tok.body.pid != peer.pid) return "peer mismatch";
        if (tok.body.pid_starttime != peer_starttime) return "pid reused";
        if (!std.mem.eql(u8, &tok.body.exe_sha256, &peer_exe_sha256)) return "binary mismatch";
        if (!std.mem.eql(u8, &tok.body.args_sha256, &expected_args_sha256)) return "args hash mismatch";
        if (!policy.ttl_valid(tok.body.issued_mono_ns, tok.body.expiry_mono_ns, now_mono_ns))
            return "token expired or ttl invalid";

        var msg: [sig_domain.len + 128]u8 = undefined;
        @memcpy(msg[0..sig_domain.len], sig_domain);
        @memcpy(msg[sig_domain.len..], std.mem.asBytes(&tok.body));
        const sig = Ed25519.Signature.fromBytes(tok.sig);
        const pk = Ed25519.PublicKey.fromBytes(self.pubkey) catch return "bad pubkey";
        sig.verify(&msg, pk) catch return "bad signature";

        // Replay check & single-use consumption (prune expired entries first).
        var write_idx: usize = 0;
        for (self.seen[0..self.seen_len]) |e| {
            if (e.expiry_mono_ns < now_mono_ns) continue;
            if (std.mem.eql(u8, &e.nonce, &tok.body.nonce)) return "nonce replayed";
            self.seen[write_idx] = e;
            write_idx += 1;
        }
        self.seen_len = write_idx;
        if (self.seen_len == self.seen.len) return "nonce table saturated"; // fail closed
        self.seen[self.seen_len] = .{
            .nonce = tok.body.nonce,
            .expiry_mono_ns = tok.body.expiry_mono_ns,
        };
        self.seen_len += 1;
        return null;
    }
};

// ---- Linux kernel helpers ----

pub fn ok(rc: usize) bool {
    return linux.errno(rc) == .SUCCESS;
}

/// CLOCK_BOOTTIME nanoseconds (monotonic and ticks across suspend).
pub fn boottimeNs() u64 {
    var ts: linux.timespec = undefined;
    const rc = linux.clock_gettime(linux.CLOCK.BOOTTIME, &ts);
    if (!ok(rc)) return 0;
    const sec: u64 = if (ts.sec > 0) @intCast(ts.sec) else 0;
    const nsec: u64 = if (ts.nsec > 0) @intCast(ts.nsec) else 0;
    return sec * std.time.ns_per_s + nsec;
}

pub fn fillRandom(buf: []u8) !void {
    var off: usize = 0;
    while (off < buf.len) {
        const rc = linux.getrandom(buf[off..].ptr, buf.len - off, 0);
        if (!ok(rc)) return error.GetRandomFailed;
        if (rc == 0) return error.GetRandomFailed;
        off += rc;
    }
}

/// Prevent same-UID processes from attaching via ptrace or reading /proc/<pid>/mem.
pub fn setNonDumpable() void {
    const PR_SET_DUMPABLE = 4;
    _ = linux.prctl(PR_SET_DUMPABLE, 0, 0, 0, 0);
}

/// Lock sensitive key bytes in RAM and exclude them from core dumps.
pub fn lockSecretMemory(ptr: [*]const u8, len: usize) void {
    const MADV_DONTDUMP = 16;
    _ = linux.mlock(ptr, len);
    _ = linux.madvise(@ptrCast(@constCast(ptr)), len, MADV_DONTDUMP);
}

/// Linux 6.5+ SO_PEERPIDFD sockopt (77 on generic/arm64 Linux).
const SO_PEERPIDFD: u32 = 77;

/// Parse field 22 (starttime in clock ticks) from /proc/<pid>/stat content.
/// Handles process names containing spaces or ')' by locating the LAST ')'.
pub fn parseProcStatStarttime(stat_text: []const u8) ?u64 {
    const rparen = std.mem.lastIndexOfScalar(u8, stat_text, ')') orelse return null;
    if (rparen + 2 >= stat_text.len) return null;
    const rest = std.mem.trimStart(u8, stat_text[rparen + 1 ..], " ");
    // Field 3 (state) is index 0 in `rest`; field 22 (starttime) is index 19.
    var it = std.mem.tokenizeScalar(u8, rest, ' ');
    var idx: usize = 0;
    while (it.next()) |tok| : (idx += 1) {
        if (idx == 19) return std.fmt.parseInt(u64, tok, 10) catch null;
    }
    return null;
}

pub fn hashFdSha256(fd: i32) ?[32]u8 {
    var h = Sha256.init(.{});
    var buf: [16384]u8 = undefined;
    var off: i64 = 0;
    while (true) {
        const rc = linux.pread(fd, &buf, buf.len, off);
        if (!ok(rc)) return null;
        if (rc == 0) break;
        h.update(buf[0..rc]);
        off += @intCast(rc);
    }
    var out: [32]u8 = undefined;
    h.final(&out);
    return out;
}

pub fn readPidStarttime(pid: i32) ?u64 {
    var path_buf: [64]u8 = undefined;
    const path = std.fmt.bufPrintSentinel(&path_buf, "/proc/{d}/stat", .{pid}, 0) catch return null;
    const rc = linux.open(path, .{ .ACCMODE = .RDONLY, .CLOEXEC = true }, 0);
    if (!ok(rc)) return null;
    const fd: i32 = @intCast(rc);
    defer _ = linux.close(fd);
    var buf: [2048]u8 = undefined;
    const n = linux.read(fd, &buf, buf.len);
    if (!ok(n) or n == 0) return null;
    return parseProcStatStarttime(buf[0..n]);
}

pub fn readPidExeSha256(pid: i32) ?[32]u8 {
    var path_buf: [64]u8 = undefined;
    const path = std.fmt.bufPrintSentinel(&path_buf, "/proc/{d}/exe", .{pid}, 0) catch return null;
    const rc = linux.open(path, .{ .ACCMODE = .RDONLY, .CLOEXEC = true }, 0);
    if (!ok(rc)) return null;
    const fd: i32 = @intCast(rc);
    defer _ = linux.close(fd);
    return hashFdSha256(fd);
}

/// Inspect a connected UNIX domain socket peer using atomic SO_PEERPIDFD + SO_PEERCRED.
pub fn peerCred(sock_fd: i32) ?Ucred {
    var cred: Ucred = undefined;
    var clen: linux.socklen_t = @sizeOf(Ucred);
    if (!ok(linux.getsockopt(sock_fd, linux.SOL.SOCKET, linux.SO.PEERCRED, @ptrCast(&cred), &clen)))
        return null;
    if (cred.pid <= 0) return null;
    return cred;
}

pub fn inspectPeer(sock_fd: i32) ?PeerIdentity {
    const cred = peerCred(sock_fd) orelse return null;

    // Acquire race-free pidfd via Linux 6.5+ SO_PEERPIDFD (falls back to pidfd_open if unsupported).
    var pidfd: i32 = -1;
    var pflen: linux.socklen_t = @sizeOf(i32);
    if (!ok(linux.getsockopt(sock_fd, linux.SOL.SOCKET, SO_PEERPIDFD, @ptrCast(&pidfd), &pflen))) {
        const pfd_rc = linux.pidfd_open(cred.pid, 0);
        if (ok(pfd_rc)) pidfd = @intCast(pfd_rc);
    }
    errdefer if (pidfd >= 0) {
        _ = linux.close(pidfd);
    };

    const start = readPidStarttime(cred.pid) orelse {
        if (pidfd >= 0) _ = linux.close(pidfd);
        return null;
    };
    const exe_hash = readPidExeSha256(cred.pid) orelse {
        if (pidfd >= 0) _ = linux.close(pidfd);
        return null;
    };

    // Re-check starttime after hashing exe to confirm no PID reuse during inspection
    // if SO_PEERPIDFD was unavailable.
    const start2 = readPidStarttime(cred.pid) orelse {
        if (pidfd >= 0) _ = linux.close(pidfd);
        return null;
    };
    if (start != start2) {
        if (pidfd >= 0) _ = linux.close(pidfd);
        return null;
    }

    return .{
        .uid = cred.uid,
        .gid = cred.gid,
        .pid = cred.pid,
        .pid_starttime = start,
        .exe_sha256 = exe_hash,
        .pidfd = pidfd,
    };
}

/// Read 32-byte raw or 64-char hex pubkey from file.
pub fn loadPubkeyFile(path: [*:0]const u8) ?[32]u8 {
    const rc = linux.open(path, .{ .ACCMODE = .RDONLY, .CLOEXEC = true }, 0);
    if (!ok(rc)) return null;
    const fd: i32 = @intCast(rc);
    defer _ = linux.close(fd);
    var buf: [128]u8 = undefined;
    const n = linux.read(fd, &buf, buf.len);
    if (!ok(n) or n == 0) return null;
    const data = buf[0..n];
    if (data.len == 32) return data[0..32].*;
    const trimmed = std.mem.trim(u8, data, " \t\r\n");
    // Support "<64-hex> <boot-gen-hex>" format or bare 64-hex.
    if (trimmed.len >= 64) {
        var pk: [32]u8 = undefined;
        if (decodeHex(trimmed[0..64], &pk) != null) return pk;
    }
    return null;
}

// ---- Unit Tests ----

test "CapTokenV1 layout, sign/verify, bit-flip, replay, and saturation" {
    const t = std.testing;
    var seed: [Ed25519.KeyPair.seed_length]u8 = undefined;
    try fillRandom(&seed);
    const kp = try Ed25519.KeyPair.generateDeterministic(seed);
    var verifier = CapVerifier{ .pubkey = kp.public_key.toBytes(), .allow_mock = false };

    const args_h = computeArgsHash(.root_reboot, "reboot");
    const exe_h: [32]u8 = @splat(0x42);
    const nonce: [16]u8 = .{ 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16 };
    const issued: u64 = 100 * std.time.ns_per_s;
    const expiry: u64 = issued + 10 * std.time.ns_per_s;
    const peer = Ucred{ .pid = 1234, .uid = 1000, .gid = 100 };

    const body = CapTokenBody{
        .auth_method = .touchid_sep,
        .action_id = .root_reboot,
        .uid = 1000,
        .pid = 1234,
        .pid_starttime = 55555,
        .issued_mono_ns = issued,
        .expiry_mono_ns = expiry,
        .sep_match_epoch = 1,
        .exe_sha256 = exe_h,
        .args_sha256 = args_h,
        .nonce = nonce,
    };
    const tok = try signToken(kp, body);

    // Hex round-trip
    var hex_buf: [384]u8 = undefined;
    const hex = encodeHex(&tok.toBytes(), &hex_buf);
    const decoded = decodeTokenHex(hex).?;
    try t.expectEqualSlices(u8, &tok.toBytes(), &decoded.toBytes());

    // Every single bit flip in all 128 body bytes must fail verification.
    for (0..128) |byte_idx| {
        var raw = tok.toBytes();
        raw[byte_idx] ^= 0x01;
        const tampered = CapTokenV1.fromBytes(&raw);
        var v_tmp = CapVerifier{ .pubkey = kp.public_key.toBytes(), .allow_mock = true };
        try t.expect(v_tmp.verifyAndConsume(&tampered, peer, 55555, exe_h, .root_reboot, args_h, issued + 1000) != null);
    }

    // Wrong action, args, peer, starttime, exe, expired, ttl > 15s
    try t.expect(verifier.verifyAndConsume(&tok, peer, 55555, exe_h, .root_system_switch, args_h, issued + 1) != null);
    try t.expect(verifier.verifyAndConsume(&tok, peer, 55555, exe_h, .root_reboot, @splat(0), issued + 1) != null);
    try t.expect(verifier.verifyAndConsume(&tok, .{ .pid = 9999, .uid = 1000, .gid = 100 }, 55555, exe_h, .root_reboot, args_h, issued + 1) != null);
    try t.expect(verifier.verifyAndConsume(&tok, peer, 55556, exe_h, .root_reboot, args_h, issued + 1) != null);
    try t.expect(verifier.verifyAndConsume(&tok, peer, 55555, @splat(0x43), .root_reboot, args_h, issued + 1) != null);
    try t.expect(verifier.verifyAndConsume(&tok, peer, 55555, exe_h, .root_reboot, args_h, expiry + 1) != null);

    var long_body = body;
    long_body.expiry_mono_ns = issued + 16 * std.time.ns_per_s;
    const long_tok = try signToken(kp, long_body);
    try t.expect(verifier.verifyAndConsume(&long_tok, peer, 55555, exe_h, .root_reboot, args_h, issued + 1) != null);

    // Mock token refused when allow_mock == false
    var mock_body = body;
    mock_body.auth_method = .mock_test;
    const mock_tok = try signToken(kp, mock_body);
    try t.expect(verifier.verifyAndConsume(&mock_tok, peer, 55555, exe_h, .root_reboot, args_h, issued + 1) != null);

    // Valid token succeeds once, immediate replay fails.
    try t.expectEqual(@as(?[]const u8, null), verifier.verifyAndConsume(&tok, peer, 55555, exe_h, .root_reboot, args_h, issued + 500));
    try t.expect(verifier.verifyAndConsume(&tok, peer, 55555, exe_h, .root_reboot, args_h, issued + 600) != null);

    // Nonce table saturation fails closed (256 entries active, 257th refused).
    var v_sat = CapVerifier{ .pubkey = kp.public_key.toBytes(), .allow_mock = false };
    for (0..257) |i| {
        var b = body;
        std.mem.writeInt(u64, b.nonce[0..8], @intCast(i + 100), .little);
        const tk = try signToken(kp, b);
        const res = v_sat.verifyAndConsume(&tk, peer, 55555, exe_h, .root_reboot, args_h, issued + 1);
        if (i < 256) {
            try t.expectEqual(@as(?[]const u8, null), res);
        } else {
            try t.expectEqualStrings("nonce table saturated", res.?);
        }
    }
}

/// One generated case: a valid pair, then single-byte swaps, inserted and deleted spans, and
/// reordered forms, each judged by an oracle that does not call storeHash.
fn checkSwitchArgsCase(r: std.Random) !void {
    const t = std.testing;
    const alphabet = "0123456789abcdfghijklmnpqrsvwxyz";
    // Bytes a loose parser would let through: path syntax, separators, near-miss hash chars.
    const hostile = "/. \n\x00eotuA-" ++ alphabet;
    // Hash bytes sit at [11,43) in the program and [64+11,64+43) in the system path.
    const in_hash = struct {
        fn f(i: usize) bool {
            return (i >= 11 and i < 43) or (i >= 75 and i < 107);
        }
    }.f;
    var buf: [114]u8 = undefined;
    @memcpy(buf[0..11], "/gnu/store/");
    for (buf[11..43]) |*c| c.* = alphabet[r.uintLessThan(usize, alphabet.len)];
    @memcpy(buf[43..64], "-activate-system.scm ");
    @memcpy(buf[64..75], "/gnu/store/");
    for (buf[75..107]) |*c| c.* = alphabet[r.uintLessThan(usize, alphabet.len)];
    @memcpy(buf[107..114], "-system");
    const sw = parseSystemSwitchArgs(&buf) orelse return error.ValidPairRefused;
    try t.expectEqualStrings(buf[11..43], sw.programHash());
    try t.expectEqualStrings(buf[64..], sw.system);

    // One byte replaced: still valid only if it lands inside a hash and stays base32.
    const pos = r.uintLessThan(usize, buf.len);
    const old = buf[pos];
    const new = if (r.boolean()) r.int(u8) else hostile[r.uintLessThan(usize, hostile.len)];
    buf[pos] = new;
    const want = new == old or (in_hash(pos) and std.mem.indexOfScalar(u8, alphabet, new) != null);
    if ((parseSystemSwitchArgs(&buf) != null) != want) return error.ByteSwapMisjudged;
    buf[pos] = old;

    // Every valid pair is exactly 114 bytes, so inserting or deleting any span must be refused;
    // an insertion of "/../x" before a suffix is the traversal a loose length check would admit.
    var grown: [114 + 16]u8 = undefined;
    const ins_at = r.uintAtMost(usize, buf.len);
    const ins_len = r.uintLessThanBiased(usize, 16) + 1;
    @memcpy(grown[0..ins_at], buf[0..ins_at]);
    for (grown[ins_at .. ins_at + ins_len]) |*c| c.* = hostile[r.uintLessThan(usize, hostile.len)];
    @memcpy(grown[ins_at + ins_len .. buf.len + ins_len], buf[ins_at..]);
    if (parseSystemSwitchArgs(grown[0 .. buf.len + ins_len]) != null) return error.InsertionAccepted;
    var shrunk: [114]u8 = undefined;
    const del_at = r.uintLessThan(usize, buf.len);
    const del_len = r.uintLessThan(usize, buf.len - del_at) + 1;
    @memcpy(shrunk[0..del_at], buf[0..del_at]);
    @memcpy(shrunk[del_at .. buf.len - del_len], buf[del_at + del_len ..]);
    if (parseSystemSwitchArgs(shrunk[0 .. buf.len - del_len]) != null) return error.DeletionAccepted;

    // A lone path or the pair in system-first order names no complete build.
    if (parseSystemSwitchArgs(buf[0..63]) != null) return error.LoneProgramAccepted;
    if (parseSystemSwitchArgs(buf[64..]) != null) return error.LoneSystemAccepted;
    var swapped: [114]u8 = undefined;
    @memcpy(swapped[0..50], buf[64..114]);
    swapped[50] = ' ';
    @memcpy(swapped[51..114], buf[0..63]);
    if (parseSystemSwitchArgs(&swapped) != null) return error.SwappedAccepted;
}

test "parseSystemSwitchArgs accepts exactly <program> <system> and nothing a byte away" {
    // Each case has its own seed, printed on failure; set base_seed to it to replay that case first.
    const base_seed: u64 = 0x5157_c4ed;
    for (0..4000) |i| {
        const seed = base_seed +% i;
        var prng = std.Random.DefaultPrng.init(seed);
        checkSwitchArgsCase(prng.random()) catch |e| {
            std.debug.print("parseSystemSwitchArgs property failed: seed 0x{x} ({s})\n", .{ seed, @errorName(e) });
            return e;
        };
    }
}

test "parseProcStatStarttime handles parens and spaces in comm" {
    const t = std.testing;
    const sample = "1234 (my (weird) proc) S 1 1234 1234 0 -1 4194304 10 0 0 0 1 2 0 0 20 0 1 0 9876543 100 50";
    try t.expectEqual(@as(?u64, 9876543), parseProcStatStarttime(sample));
}
