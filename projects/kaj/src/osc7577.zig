//! Wire-compatible OSC 7577 program-resume parser, SHA-256 MAC verifier,
//! and trusted binary allowlist enforcement (matching tern/resume.clj & skal/resume.clj).
const std = @import("std");
const linux = std.os.linux;
const limits = @import("limits.zig");

pub const MAX_ARGV = 16;

pub const ResumeRecord = struct {
    valid: bool = false,
    clear: bool = false,
    pid: i32 = 0,
    timestamp: i64 = 0,
    cwd_buf: [512]u8 = @splat(0),
    cwd_len: usize = 0,
    argv_buf: [1024]u8 = @splat(0),
    argv_lens: [MAX_ARGV]u16 = @splat(0),
    argv_offs: [MAX_ARGV]u16 = @splat(0),
    argv_count: usize = 0,

    pub fn cwd(self: *const ResumeRecord) []const u8 {
        return self.cwd_buf[0..self.cwd_len];
    }

    pub fn arg(self: *const ResumeRecord, i: usize) []const u8 {
        if (i >= self.argv_count) return "";
        const o = self.argv_offs[i];
        return self.argv_buf[o .. o + self.argv_lens[i]];
    }
};

pub const default_allowlist = [_][]const u8{
    "skal",
    "tern",
    "pi",
    "jjui",
    "varv",
    "agy",
};

/// Same program, arguments and cwd (pid and time do not matter for resuming).
pub fn sameResume(a: *const ResumeRecord, b: *const ResumeRecord) bool {
    if (a.argv_count != b.argv_count or !std.mem.eql(u8, a.cwd(), b.cwd())) return false;
    for (0..a.argv_count) |i| {
        if (!std.mem.eql(u8, a.arg(i), b.arg(i))) return false;
    }
    return true;
}

/// Build the record a restored pane starts with, from the argv and cwd kaj
/// read back from its checkpoint, so the pane is still resumable after the
/// next restart even if its program never reports again.
pub fn recordFromArgv(argv: []const []const u8, cwd: []const u8) ResumeRecord {
    var rec: ResumeRecord = .{};
    var off: usize = 0;
    for (argv) |a| {
        if (rec.argv_count >= MAX_ARGV or a.len == 0 or off + a.len > rec.argv_buf.len) break;
        @memcpy(rec.argv_buf[off .. off + a.len], a);
        rec.argv_offs[rec.argv_count] = @intCast(off);
        rec.argv_lens[rec.argv_count] = @intCast(a.len);
        rec.argv_count += 1;
        off += a.len;
    }
    const cn = @min(cwd.len, rec.cwd_buf.len);
    @memcpy(rec.cwd_buf[0..cn], cwd[0..cn]);
    rec.cwd_len = cn;
    rec.valid = rec.argv_count > 0;
    return rec;
}

/// Generate a 256-bit base64url token (43 ASCII chars) for OSC7577_TOKEN.
pub fn generateToken(out: *[43]u8) void {
    var raw: [32]u8 = @splat(0);
    _ = linux.getrandom(&raw, raw.len, 0);
    _ = std.base64.url_safe_no_pad.Encoder.encode(out, &raw);
}

/// Check whether `prog` (basename of argv[0]) is on the trusted resume allowlist.
pub fn isTrustedBinary(argv0: []const u8, allowlist: []const []const u8) bool {
    if (argv0.len == 0) return false;
    const base = if (std.mem.lastIndexOfScalar(u8, argv0, '/')) |idx| argv0[idx + 1 ..] else argv0;
    if (base.len == 0) return false;
    for (allowlist) |allowed| {
        if (std.mem.eql(u8, base, allowed)) return true;
    }
    return false;
}

fn hasControlChars(s: []const u8) bool {
    for (s) |ch| {
        if (ch < 0x20 or ch == 0x7f) return true;
    }
    return false;
}

/// Compute lowercase hex SHA-256 of `body + ":" + token` (matching tern & skal).
pub fn computeMacHex(body: []const u8, token: []const u8, out: *[64]u8) void {
    var h = std.crypto.hash.sha2.Sha256.init(.{});
    h.update(body);
    h.update(":");
    h.update(token);
    var digest: [32]u8 = undefined;
    h.final(&digest);
    const hex = "0123456789abcdef";
    for (digest, 0..) |b, i| {
        out[i * 2] = hex[b >> 4];
        out[i * 2 + 1] = hex[b & 0x0f];
    }
}

/// Parse and cryptographically verify an OSC 7577 payload (the text between
/// `\x1b]7577;` and `\x1b\\` or `\x07`).
pub fn parseAndVerify(payload: []const u8, token: []const u8, allowlist: []const []const u8) ?ResumeRecord {
    if (payload.len == 0 or payload.len > limits.osc7577_max_bytes) return null;
    if (token.len < 22 or hasControlChars(payload)) return null;

    const mac_marker = ":mac=";
    const mac_pos = std.mem.lastIndexOf(u8, payload, mac_marker) orelse return null;
    const body = payload[0..mac_pos];
    const mac_hex = payload[mac_pos + mac_marker.len ..];
    if (mac_hex.len != 64) return null;

    var expected: [64]u8 = undefined;
    computeMacHex(body, token, &expected);
    if (!std.crypto.timing_safe.eql([64]u8, expected, mac_hex[0..64].*)) return null;

    var rec: ResumeRecord = .{ .valid = true };
    var it = std.mem.splitScalar(u8, body, ':');
    while (it.next()) |kv| {
        const eq = std.mem.indexOfScalar(u8, kv, '=') orelse continue;
        const k = kv[0..eq];
        const v = kv[eq + 1 ..];
        if (std.mem.eql(u8, k, "pid")) {
            rec.pid = std.fmt.parseInt(i32, v, 10) catch return null;
        } else if (std.mem.eql(u8, k, "time")) {
            rec.timestamp = std.fmt.parseInt(i64, v, 10) catch return null;
        } else if (std.mem.eql(u8, k, "clear")) {
            if (std.mem.eql(u8, v, "1")) rec.clear = true;
        } else if (std.mem.eql(u8, k, "cwd")) {
            const dec = decodeB64(v, &rec.cwd_buf) orelse return null;
            if (dec == 0 or rec.cwd_buf[0] != '/' or hasControlChars(rec.cwd_buf[0..dec])) return null;
            rec.cwd_len = dec;
        } else if (std.mem.eql(u8, k, "argv")) {
            var ait = std.mem.splitScalar(u8, v, ',');
            var off: usize = 0;
            while (ait.next()) |part| {
                if (part.len == 0) continue;
                if (rec.argv_count >= MAX_ARGV) return null;
                const dec = decodeB64(part, rec.argv_buf[off..]) orelse return null;
                if (hasControlChars(rec.argv_buf[off .. off + dec])) return null;
                rec.argv_offs[rec.argv_count] = @intCast(off);
                rec.argv_lens[rec.argv_count] = @intCast(dec);
                rec.argv_count += 1;
                off += dec;
            }
        }
    }

    if (rec.clear) return rec;
    if (rec.cwd_len == 0 or rec.argv_count == 0) return null;
    if (!isTrustedBinary(rec.arg(0), allowlist)) return null;
    return rec;
}

fn decodeB64(encoded: []const u8, out: []u8) ?usize {
    // Accept both standard (with/without padding) and url-safe base64
    var norm: [1024]u8 = undefined;
    if (encoded.len > norm.len) return null;
    var n: usize = 0;
    for (encoded) |ch| {
        if (ch == '=') continue;
        norm[n] = switch (ch) {
            '-' => '+',
            '_' => '/',
            else => ch,
        };
        n += 1;
    }
    const dec_len = std.base64.standard_no_pad.Decoder.calcSizeForSlice(norm[0..n]) catch return null;
    if (dec_len > out.len) return null;
    std.base64.standard_no_pad.Decoder.decode(out[0..dec_len], norm[0..n]) catch return null;
    return dec_len;
}
