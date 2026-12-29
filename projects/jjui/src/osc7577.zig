//! Native OSC 7577 verified restart/resume reporting for Kaj checkpoints.
//! Matches desktop/lib/resume.clj and projects/kaj/src/osc7577.zig byte-for-byte.
const std = @import("std");
const linux = std.os.linux;
const sys = @import("sys");
const term_mod = @import("term.zig");

pub const max_bytes = 2048;
pub const max_args = 16;

pub fn validToken(tok: []const u8) bool {
    if (tok.len < 22 or tok.len > 64) return false;
    for (tok) |ch| {
        const ok = std.ascii.isAlphanumeric(ch) or ch == '_' or ch == '-';
        if (!ok) return false;
    }
    return true;
}

pub fn isReportable(s: []const u8) bool {
    for (s) |ch| {
        if (ch < 0x20 or (ch >= 0x7f and ch <= 0x9f)) return false;
    }
    return true;
}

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

fn appendBase64(dst: []u8, pos: *usize, src: []const u8) bool {
    const enc_len = std.base64.standard.Encoder.calcSize(src.len);
    if (pos.* + enc_len > dst.len) return false;
    _ = std.base64.standard.Encoder.encode(dst[pos.* .. pos.* + enc_len], src);
    pos.* += enc_len;
    return true;
}

fn appendSlice(dst: []u8, pos: *usize, src: []const u8) bool {
    if (pos.* + src.len > dst.len) return false;
    @memcpy(dst[pos.* .. pos.* + src.len], src);
    pos.* += src.len;
    return true;
}

pub fn formatReport(
    out: *[max_bytes]u8,
    pid: i32,
    time_sec: i64,
    argv: []const []const u8,
    cwd: ?[]const u8,
    token: []const u8,
) ?[]const u8 {
    if (!validToken(token)) return null;
    if (pid <= 0 or time_sec <= 0) return null;
    if (argv.len == 0 or argv.len > max_args) return null;

    const prog = argv[0];
    if (prog.len == 0 or prog[0] == '-') return null;
    if (std.mem.indexOfScalar(u8, prog, '/') != null and prog[0] != '/') return null;
    for (argv) |a| {
        if (!isReportable(a)) return null;
    }
    if (cwd) |c| {
        if (c.len == 0 or c[0] != '/' or !isReportable(c)) return null;
    }

    var body_buf: [max_bytes]u8 = undefined;
    var bpos: usize = 0;
    const hdr = std.fmt.bufPrint(&body_buf, "pid={d}:time={d}:argv=", .{ pid, time_sec }) catch return null;
    bpos = hdr.len;

    for (argv, 0..) |a, i| {
        if (i > 0 and !appendSlice(&body_buf, &bpos, ",")) return null;
        if (!appendBase64(&body_buf, &bpos, a)) return null;
    }
    if (cwd) |c| {
        if (!appendSlice(&body_buf, &bpos, ":cwd=")) return null;
        if (!appendBase64(&body_buf, &bpos, c)) return null;
    }

    const body = body_buf[0..bpos];
    var mac: [64]u8 = undefined;
    computeMacHex(body, token, &mac);

    var opos: usize = 0;
    if (!appendSlice(out, &opos, "\x1b]7577;")) return null;
    if (!appendSlice(out, &opos, body)) return null;
    if (!appendSlice(out, &opos, ":mac=")) return null;
    if (!appendSlice(out, &opos, &mac)) return null;
    if (!appendSlice(out, &opos, "\x1b\\")) return null;
    return out[0..opos];
}

pub fn formatClear(
    out: *[max_bytes]u8,
    pid: i32,
    time_sec: i64,
    token: []const u8,
) ?[]const u8 {
    if (!validToken(token)) return null;
    if (pid <= 0 or time_sec <= 0) return null;

    var body_buf: [128]u8 = undefined;
    const body = std.fmt.bufPrint(&body_buf, "pid={d}:time={d}:clear=1", .{ pid, time_sec }) catch return null;
    var mac: [64]u8 = undefined;
    computeMacHex(body, token, &mac);

    var opos: usize = 0;
    if (!appendSlice(out, &opos, "\x1b]7577;")) return null;
    if (!appendSlice(out, &opos, body)) return null;
    if (!appendSlice(out, &opos, ":mac=")) return null;
    if (!appendSlice(out, &opos, &mac)) return null;
    if (!appendSlice(out, &opos, "\x1b\\")) return null;
    return out[0..opos];
}

fn nowEpochSec() i64 {
    const ns = sys.nanoTimestamp();
    if (ns <= 0) return 1;
    return @intCast(@divTrunc(ns, 1_000_000_000));
}

pub fn emitReport(term: *const term_mod.Term, argv: []const []const u8, cwd: []const u8) void {
    const tok = sys.getenv("OSC7577_TOKEN") orelse return;
    if (!validToken(tok)) return;
    const pid: i32 = @intCast(linux.getpid());
    var buf: [max_bytes]u8 = undefined;
    const seq = formatReport(&buf, pid, nowEpochSec(), argv, cwd, tok) orelse return;
    term.writeAll(seq);
}

pub fn emitClear(term: *const term_mod.Term) void {
    const tok = sys.getenv("OSC7577_TOKEN") orelse return;
    if (!validToken(tok)) return;
    const pid: i32 = @intCast(linux.getpid());
    var buf: [max_bytes]u8 = undefined;
    const seq = formatClear(&buf, pid, nowEpochSec(), tok) orelse return;
    term.writeAll(seq);
}
