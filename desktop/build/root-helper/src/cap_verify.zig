//! Standalone 192-byte Ed25519 CapTokenV1 verifier for root-helper.
//! Wire-identical to desktop/build/biogate/src/cap.zig.
const std = @import("std");
const linux = std.os.linux;

pub const Ed25519 = std.crypto.sign.Ed25519;
pub const Sha256 = std.crypto.hash.sha2.Sha256;

pub const magic_v1: [4]u8 = .{ 'B', 'G', 'C', 1 };
pub const sig_domain = "biogate-cap-v1\x00";
pub const max_ttl_ns: u64 = 15 * std.time.ns_per_s;

pub const AuthMethod = enum(u8) {
    touchid_sep = 1,
    webauthn_phone = 2,
    pam_password = 3,
    mock_test = 255,

    pub fn fromU8(v: u8) ?AuthMethod {
        return switch (v) {
            1 => .touchid_sep,
            2 => .webauthn_phone,
            3 => .pam_password,
            255 => .mock_test,
            else => null,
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
};

pub const CapTokenBody = extern struct {
    magic: [4]u8 = magic_v1,
    flags: u8 = 1,
    auth_method: AuthMethod,
    action_id: ActionId,
    uid: u32,
    pid: i32,
    pid_starttime: u64,
    issued_mono_ns: u64,
    expiry_mono_ns: u64,
    sep_match_epoch: u64,
    exe_sha256: [32]u8,
    args_sha256: [32]u8,
    nonce: [16]u8,
};

pub const CapTokenV1 = extern struct {
    body: CapTokenBody,
    sig: [64]u8,

    comptime {
        std.debug.assert(@sizeOf(CapTokenBody) == 128);
        std.debug.assert(@sizeOf(CapTokenV1) == 192);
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
    if (AuthMethod.fromU8(raw[5]) == null) return null;
    const act_u16 = std.mem.readInt(u16, raw[6..8], .little);
    const valid_act = switch (act_u16) {
        0x0001...0x0006, 0x0101, 0x0201...0x0204, 0x0301, 0x0302 => true,
        else => false,
    };
    if (!valid_act) return null;
    return std.mem.bytesToValue(CapTokenV1, &raw);
}

fn ok(rc: usize) bool {
    return linux.errno(rc) == .SUCCESS;
}

pub fn boottimeNs() u64 {
    var ts: linux.timespec = undefined;
    if (!ok(linux.clock_gettime(linux.CLOCK.BOOTTIME, &ts))) return 0;
    const sec: u64 = if (ts.sec > 0) @intCast(ts.sec) else 0;
    const nsec: u64 = if (ts.nsec > 0) @intCast(ts.nsec) else 0;
    return sec * std.time.ns_per_s + nsec;
}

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
    if (trimmed.len >= 64) {
        var pk: [32]u8 = undefined;
        if (decodeHex(trimmed[0..64], &pk) != null) return pk;
    }
    return null;
}

pub fn parseProcStatStarttime(stat_text: []const u8) ?u64 {
    const rparen = std.mem.lastIndexOfScalar(u8, stat_text, ')') orelse return null;
    if (rparen + 2 >= stat_text.len) return null;
    const rest = std.mem.trimStart(u8, stat_text[rparen + 1 ..], " ");
    var it = std.mem.tokenizeScalar(u8, rest, ' ');
    var idx: usize = 0;
    while (it.next()) |tok| : (idx += 1) {
        if (idx == 19) return std.fmt.parseInt(u64, tok, 10) catch null;
    }
    return null;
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
    var h = Sha256.init(.{});
    var buf: [16384]u8 = undefined;
    var off: i64 = 0;
    while (true) {
        const n = linux.pread(fd, &buf, buf.len, off);
        if (!ok(n)) return null;
        if (n == 0) break;
        h.update(buf[0..n]);
        off += @intCast(n);
    }
    var out: [32]u8 = undefined;
    h.final(&out);
    return out;
}

const NonceEntry = struct { nonce: [16]u8, expiry_mono_ns: u64 };

pub const Verifier = struct {
    pubkey: [32]u8 = @splat(0),
    has_pubkey: bool = false,
    allow_mock: bool = false,
    seen: [256]NonceEntry = undefined,
    seen_len: usize = 0,

    pub fn verifyAndConsume(
        self: *Verifier,
        tok: *const CapTokenV1,
        uid: u32,
        pid: i32,
        peer_starttime: u64,
        peer_exe_sha256: [32]u8,
        expected_action: ActionId,
        expected_args_sha256: [32]u8,
        now_mono_ns: u64,
    ) ?[]const u8 {
        if (!self.has_pubkey) return "biogate pubkey unavailable";
        if (!std.mem.eql(u8, &tok.body.magic, &magic_v1)) return "bad token version";
        if ((tok.body.flags & 1) == 0) return "missing single_use flag";
        if (tok.body.auth_method == .mock_test and !self.allow_mock) return "mock token refused";
        if (tok.body.action_id != expected_action) return "action mismatch";
        if (tok.body.uid != uid or tok.body.pid != pid) return "peer mismatch";
        if (tok.body.pid_starttime != peer_starttime) return "pid reused";
        if (!std.mem.eql(u8, &tok.body.exe_sha256, &peer_exe_sha256)) return "binary mismatch";
        if (!std.mem.eql(u8, &tok.body.args_sha256, &expected_args_sha256)) return "args hash mismatch";
        if (tok.body.expiry_mono_ns < tok.body.issued_mono_ns) return "bad ttl";
        if (tok.body.expiry_mono_ns - tok.body.issued_mono_ns > max_ttl_ns) return "ttl too long";
        if (now_mono_ns < tok.body.issued_mono_ns or now_mono_ns > tok.body.expiry_mono_ns) return "token expired";

        var msg: [sig_domain.len + 128]u8 = undefined;
        @memcpy(msg[0..sig_domain.len], sig_domain);
        @memcpy(msg[sig_domain.len..], std.mem.asBytes(&tok.body));
        const sig = Ed25519.Signature.fromBytes(tok.sig);
        const pk = Ed25519.PublicKey.fromBytes(self.pubkey) catch return "bad pubkey";
        sig.verify(&msg, pk) catch return "bad signature";

        var w: usize = 0;
        for (self.seen[0..self.seen_len]) |e| {
            if (e.expiry_mono_ns < now_mono_ns) continue;
            if (std.mem.eql(u8, &e.nonce, &tok.body.nonce)) return "nonce replayed";
            self.seen[w] = e;
            w += 1;
        }
        self.seen_len = w;
        if (self.seen_len == self.seen.len) return "nonce table saturated";
        self.seen[self.seen_len] = .{ .nonce = tok.body.nonce, .expiry_mono_ns = tok.body.expiry_mono_ns };
        self.seen_len += 1;
        return null;
    }
};
