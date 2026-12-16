// SPDX-License-Identifier: GPL-2.0-or-later
//! The client side of beatdropd's audio socket (/run/beatdropd/audio.sock),
//! byte for byte as GravityLinux beatdropd's src/ipc.rs speaks it:
//!
//!   daemon -> client  hello  16 bytes: "BDRH", version u32, rate u32, period u32
//!   client -> daemon  frame  24-byte header "BDRF", flags u32, mvsc f32,
//!                            frames u32, seq u64, then frames x 2 f32 (L, R)
//!   daemon -> client  pace   16 bytes: "BDRP", flags u32, seq u64
//!
//! All integers and floats are little-endian. The daemon trusts nothing it
//! reads, but the client still sends only finite samples and mvsc in [0, 1].
const std = @import("std");
const linux = std.os.linux;
const assert = std.debug.assert;

pub const version: u32 = 1;
pub const flag_active: u32 = 1 << 0;
pub const flag_muted: u32 = 1 << 1;
pub const hello_bytes = 16;
pub const header_bytes = 24;
pub const pace_bytes = 16;
/// The daemon rejects packets with more frames than this.
pub const max_frames = 2048;

pub const Hello = struct {
    rate: u32,
    period: u32,
};

pub const HelloError = error{ BadMagic, BadVersion, BadParams };

pub fn parseHello(buf: *const [hello_bytes]u8) HelloError!Hello {
    if (!std.mem.eql(u8, buf[0..4], "BDRH")) return error.BadMagic;
    if (std.mem.readInt(u32, buf[4..8], .little) != version) return error.BadVersion;
    const rate = std.mem.readInt(u32, buf[8..12], .little);
    const period = std.mem.readInt(u32, buf[12..16], .little);
    if (rate == 0 or period == 0 or period > max_frames) return error.BadParams;
    return .{ .rate = rate, .period = period };
}

pub fn encodeHello(h: Hello) [hello_bytes]u8 {
    var buf: [hello_bytes]u8 = undefined;
    @memcpy(buf[0..4], "BDRH");
    std.mem.writeInt(u32, buf[4..8], version, .little);
    std.mem.writeInt(u32, buf[8..12], h.rate, .little);
    std.mem.writeInt(u32, buf[12..16], h.period, .little);
    return buf;
}

/// mvsc as the daemon wants it: finite and within [0, 1].
pub fn cleanMvsc(mvsc: f32) f32 {
    if (!std.math.isFinite(mvsc)) return 0.0;
    return std.math.clamp(mvsc, 0.0, 1.0);
}

pub const Packet = struct {
    flags: u32,
    mvsc: f32,
    seq: u64,
};

/// Encode one packet into `out`, whose length must be header_bytes plus
/// 8 bytes per frame of `samples` (interleaved L, R). Returns the bytes used.
pub fn encodePacket(out: []u8, p: Packet, samples: []const f32) usize {
    assert(samples.len % 2 == 0);
    const frames = samples.len / 2;
    assert(frames <= max_frames);
    const len = header_bytes + frames * 8;
    assert(out.len >= len);
    @memcpy(out[0..4], "BDRF");
    std.mem.writeInt(u32, out[4..8], p.flags, .little);
    std.mem.writeInt(u32, out[8..12], @bitCast(cleanMvsc(p.mvsc)), .little);
    std.mem.writeInt(u32, out[12..16], @intCast(frames), .little);
    std.mem.writeInt(u64, out[16..24], p.seq, .little);
    for (samples, 0..) |s, i| {
        const clean: f32 = if (std.math.isFinite(s)) s else 0.0;
        const at = header_bytes + i * 4;
        std.mem.writeInt(u32, out[at..][0..4], @bitCast(clean), .little);
    }
    return len;
}

pub const Decoded = struct {
    flags: u32,
    mvsc: f32,
    frames: u32,
    seq: u64,
};

/// Decode a packet header as the daemon does (used by the tests and the mock
/// daemon): mvsc is clamped, an oversized frame count is an error.
pub fn decodeHeader(buf: *const [header_bytes]u8) error{ BadMagic, TooManyFrames }!Decoded {
    if (!std.mem.eql(u8, buf[0..4], "BDRF")) return error.BadMagic;
    const frames = std.mem.readInt(u32, buf[12..16], .little);
    if (frames > max_frames) return error.TooManyFrames;
    return .{
        .flags = std.mem.readInt(u32, buf[4..8], .little),
        .mvsc = cleanMvsc(@bitCast(std.mem.readInt(u32, buf[8..12], .little))),
        .frames = frames,
        .seq = std.mem.readInt(u64, buf[16..24], .little),
    };
}

pub fn encodePace(seq: u64) [pace_bytes]u8 {
    var buf: [pace_bytes]u8 = undefined;
    @memcpy(buf[0..4], "BDRP");
    std.mem.writeInt(u32, buf[4..8], 0, .little);
    std.mem.writeInt(u64, buf[8..16], seq, .little);
    return buf;
}

// ---------------------------------------------------------------------------
// The socket.

fn ok(rc: usize) bool {
    return linux.errno(rc) == .SUCCESS;
}

fn setTimeout(fd: i32, opt: u32, ms: u32) void {
    const tv = linux.timeval{ .sec = @intCast(ms / 1000), .usec = @intCast((ms % 1000) * 1000) };
    _ = linux.setsockopt(fd, linux.SOL.SOCKET, opt, std.mem.asBytes(&tv), @sizeOf(linux.timeval));
}

/// Read exactly `buf.len` bytes; false on EOF, error or timeout.
pub fn readAll(fd: i32, buf: []u8) bool {
    var n: usize = 0;
    while (n < buf.len) {
        const rc = linux.read(fd, buf[n..].ptr, buf.len - n);
        if (!ok(rc)) {
            if (linux.errno(rc) == .INTR) continue;
            return false;
        }
        if (rc == 0) return false;
        n += rc;
    }
    return true;
}

pub fn writeAll(fd: i32, buf: []const u8) bool {
    var n: usize = 0;
    while (n < buf.len) {
        const rc = linux.write(fd, buf[n..].ptr, buf.len - n);
        if (!ok(rc)) {
            if (linux.errno(rc) == .INTR) continue;
            return false;
        }
        n += rc;
    }
    return true;
}

/// writeAll for sockets: MSG_NOSIGNAL, so a daemon that went away is an
/// error to reconnect from, not a SIGPIPE that kills the bridge.
pub fn sendAll(fd: i32, buf: []const u8) bool {
    var n: usize = 0;
    while (n < buf.len) {
        const rc = linux.sendto(fd, buf[n..].ptr, buf.len - n, linux.MSG.NOSIGNAL, null, 0);
        if (!ok(rc)) {
            if (linux.errno(rc) == .INTR) continue;
            return false;
        }
        n += rc;
    }
    return true;
}

pub const Client = struct {
    fd: i32,
    hello: Hello,
    seq: u64 = 0,
    buf: [header_bytes + max_frames * 8]u8 = undefined,

    /// Connect and read the daemon's hello (2 s timeout, like ipc.rs).
    pub fn connect(path: []const u8) ?Client {
        return connectTimeout(path, 2000);
    }

    /// Connect and read the daemon's hello with a bounded receive timeout.
    pub fn connectTimeout(path: []const u8, rcv_timeout_ms: u32) ?Client {
        var addr = linux.sockaddr.un{ .family = linux.AF.UNIX, .path = undefined };
        if (path.len >= addr.path.len) return null;
        @memset(&addr.path, 0);
        @memcpy(addr.path[0..path.len], path);
        const rc = linux.socket(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.CLOEXEC, 0);
        if (!ok(rc)) return null;
        const fd: i32 = @intCast(rc);
        if (!ok(linux.connect(fd, &addr, @sizeOf(linux.sockaddr.un)))) {
            _ = linux.close(fd);
            return null;
        }
        setTimeout(fd, linux.SO.RCVTIMEO, rcv_timeout_ms);
        setTimeout(fd, linux.SO.SNDTIMEO, 25);
        var hb: [hello_bytes]u8 = undefined;
        const hello = if (readAll(fd, &hb)) parseHello(&hb) catch null else null;
        if (hello == null) {
            _ = linux.close(fd);
            return null;
        }
        return .{ .fd = fd, .hello = hello.? };
    }

    pub fn close(self: *Client) void {
        _ = linux.close(self.fd);
        self.fd = -1;
    }

    /// Send one packet, then drain pace acks without blocking. False when
    /// the daemon has gone; the caller reconnects.
    pub fn send(self: *Client, samples: []const f32, mvsc: f32, active: bool, muted: bool) bool {
        assert(self.fd >= 0);
        self.seq +%= 1;
        var flags: u32 = 0;
        if (active) flags |= flag_active;
        if (muted) flags |= flag_muted;
        const len = encodePacket(&self.buf, .{ .flags = flags, .mvsc = mvsc, .seq = self.seq }, samples);
        if (!sendAll(self.fd, self.buf[0..len])) return false;
        var pace: [pace_bytes * 8]u8 = undefined;
        var drained: u32 = 0;
        while (drained < 64) : (drained += 1) {
            const rc = linux.recvfrom(self.fd, &pace, pace.len, linux.MSG.DONTWAIT, null, null);
            if (!ok(rc)) break; // EAGAIN: nothing pending
            if (rc == 0) return false; // the daemon closed the socket
        }
        return true;
    }
};

test "hello round trip and rejection" {
    const t = std.testing;
    const h = try parseHello(&encodeHello(.{ .rate = 48000, .period = 256 }));
    try t.expectEqual(@as(u32, 48000), h.rate);
    try t.expectEqual(@as(u32, 256), h.period);
    var bad = encodeHello(.{ .rate = 48000, .period = 256 });
    bad[0] = 'X';
    try t.expectError(error.BadMagic, parseHello(&bad));
    bad = encodeHello(.{ .rate = 48000, .period = 256 });
    bad[4] = 2;
    try t.expectError(error.BadVersion, parseHello(&bad));
    try t.expectError(error.BadParams, parseHello(&encodeHello(.{ .rate = 48000, .period = 4096 })));
    try t.expectError(error.BadParams, parseHello(&encodeHello(.{ .rate = 0, .period = 256 })));
}

test "a packet carries exactly the ipc.rs bytes" {
    const t = std.testing;
    var out: [header_bytes + 16]u8 = undefined;
    const nan = std.math.nan(f32);
    const len = encodePacket(&out, .{ .flags = flag_active, .mvsc = 0.5, .seq = 7 }, &.{ 0.25, -0.5, nan, std.math.inf(f32) });
    try t.expectEqual(@as(usize, header_bytes + 16), len);
    try t.expectEqualSlices(u8, "BDRF", out[0..4]);
    try t.expectEqual(@as(u32, 1), std.mem.readInt(u32, out[4..8], .little));
    try t.expectEqual(@as(u32, 0x3f000000), std.mem.readInt(u32, out[8..12], .little));
    try t.expectEqual(@as(u32, 2), std.mem.readInt(u32, out[12..16], .little));
    try t.expectEqual(@as(u64, 7), std.mem.readInt(u64, out[16..24], .little));
    try t.expectEqual(@as(u32, 0x3e800000), std.mem.readInt(u32, out[24..28], .little));
    try t.expectEqual(@as(u32, 0xbf000000), std.mem.readInt(u32, out[28..32], .little));
    // Non-finite samples go out as silence.
    try t.expectEqual(@as(u32, 0), std.mem.readInt(u32, out[32..36], .little));
    try t.expectEqual(@as(u32, 0), std.mem.readInt(u32, out[36..40], .little));
    const d = try decodeHeader(out[0..header_bytes]);
    try t.expectEqual(@as(u32, 2), d.frames);
    try t.expectEqual(@as(f32, 0.5), d.mvsc);
}

test "mvsc is finite and in [0, 1] on the wire" {
    const t = std.testing;
    try t.expectEqual(@as(f32, 0), cleanMvsc(std.math.nan(f32)));
    try t.expectEqual(@as(f32, 0), cleanMvsc(-3));
    try t.expectEqual(@as(f32, 1), cleanMvsc(7));
    try t.expectEqual(@as(f32, 0), cleanMvsc(std.math.inf(f32)));
}

test "a closed daemon is an error, not SIGPIPE" {
    const t = std.testing;
    var fds: [2]i32 = undefined;
    try t.expect(ok(linux.socketpair(linux.AF.UNIX, linux.SOCK.STREAM, 0, &fds)));
    _ = linux.close(fds[1]);
    var c = Client{ .fd = fds[0], .hello = .{ .rate = 48000, .period = 2 } };
    defer c.close();
    try t.expect(!c.send(&.{ 0.1, 0.2, 0.3, 0.4 }, 1, true, false));
}

test "client against a socketpair daemon" {
    const t = std.testing;
    var fds: [2]i32 = undefined;
    try t.expect(ok(linux.socketpair(linux.AF.UNIX, linux.SOCK.STREAM, 0, &fds)));
    defer _ = linux.close(fds[1]);
    var c = Client{ .fd = fds[0], .hello = .{ .rate = 48000, .period = 2 } };
    defer c.close();
    _ = writeAll(fds[1], &encodePace(0));
    try t.expect(c.send(&.{ 0.1, 0.2, 0.3, 0.4 }, 0.75, true, false));
    var hdr: [header_bytes]u8 = undefined;
    try t.expect(readAll(fds[1], &hdr));
    const d = try decodeHeader(&hdr);
    try t.expectEqual(@as(u64, 1), d.seq);
    try t.expectEqual(flag_active, d.flags);
    var body: [16]u8 = undefined;
    try t.expect(readAll(fds[1], &body));
    try t.expectEqual(@as(f32, 0.3), @as(f32, @bitCast(std.mem.readInt(u32, body[8..12], .little))));
}
