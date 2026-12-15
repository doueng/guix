// SPDX-License-Identifier: GPL-2.0-or-later
//! beatdropd-mockd: a stand-in for beatdropd's audio socket, for testing
//! beatdropd-pw without the daemon or any audio device. It sends the hello,
//! acks each packet with a pace, appends the active, unmuted samples to
//! OUT (interleaved f32) and one line per packet to LOG:
//! "seq flags mvsc frames". It serves one client, then exits after
//! --packets packets or when the client goes.
//!
//!   beatdropd-mockd --socket PATH --out FILE --log FILE [--period N] [--packets N]
const std = @import("std");
const linux = std.os.linux;
const ipc = @import("ipc.zig");

fn ok(rc: usize) bool {
    return linux.errno(rc) == .SUCCESS;
}

fn openOut(path: [:0]const u8) i32 {
    const rc = linux.open(path, .{ .ACCMODE = .WRONLY, .CREAT = true, .TRUNC = true, .CLOEXEC = true }, 0o644);
    if (!ok(rc)) linux.exit_group(3);
    return @intCast(rc);
}

const Args = struct {
    socket: [:0]const u8 = "",
    out: [:0]const u8 = "",
    log: [:0]const u8 = "",
    period: u32 = 256,
    packets: u64 = std.math.maxInt(u64),
};

fn parseArgs(argv: []const [:0]const u8) ?Args {
    var a = Args{};
    var i: usize = 0;
    while (i + 1 < argv.len) : (i += 2) {
        const k = argv[i];
        const v = argv[i + 1];
        if (std.mem.eql(u8, k, "--socket")) a.socket = v else if (std.mem.eql(u8, k, "--out")) a.out = v else if (std.mem.eql(u8, k, "--log")) a.log = v else if (std.mem.eql(u8, k, "--period")) {
            a.period = std.fmt.parseInt(u32, v, 10) catch return null;
        } else if (std.mem.eql(u8, k, "--packets")) {
            a.packets = std.fmt.parseInt(u64, v, 10) catch return null;
        } else return null;
    }
    if (i != argv.len or a.socket.len == 0 or a.out.len == 0 or a.log.len == 0) return null;
    if (a.period == 0 or a.period > ipc.max_frames) return null;
    return a;
}

/// Serve one client on `fd`; returns the packets read.
pub fn serve(fd: i32, period: u32, max_packets: u64, out_fd: i32, log_fd: i32) u64 {
    if (!ipc.writeAll(fd, &ipc.encodeHello(.{ .rate = 48000, .period = period }))) return 0;
    var n: u64 = 0;
    var body: [ipc.max_frames * 8]u8 = undefined;
    while (n < max_packets) {
        var hdr: [ipc.header_bytes]u8 = undefined;
        if (!ipc.readAll(fd, &hdr)) break;
        const d = ipc.decodeHeader(&hdr) catch break;
        const len = @as(usize, d.frames) * 8;
        if (!ipc.readAll(fd, body[0..len])) break;
        _ = ipc.writeAll(fd, &ipc.encodePace(d.seq));
        if ((d.flags & ipc.flag_active) != 0 and (d.flags & ipc.flag_muted) == 0) _ = ipc.writeAll(out_fd, body[0..len]);
        var line: [96]u8 = undefined;
        const l = std.fmt.bufPrint(&line, "{d} {d} {d:.6} {d}\n", .{ d.seq, d.flags, d.mvsc, d.frames }) catch unreachable;
        _ = ipc.writeAll(log_fd, l);
        n += 1;
    }
    return n;
}

pub fn main(init: std.process.Init.Minimal) !void {
    var argv_buf: [16][:0]const u8 = undefined;
    var argc: usize = 0;
    var it = std.process.Args.Iterator.init(init.args);
    _ = it.skip();
    while (it.next()) |a| {
        if (argc == argv_buf.len) linux.exit_group(2);
        argv_buf[argc] = a;
        argc += 1;
    }
    const args = parseArgs(argv_buf[0..argc]) orelse {
        const u = "usage: beatdropd-mockd --socket PATH --out FILE --log FILE [--period N] [--packets N]\n";
        _ = linux.write(2, u, u.len);
        linux.exit_group(2);
    };
    var addr = linux.sockaddr.un{ .family = linux.AF.UNIX, .path = @splat(0) };
    if (args.socket.len >= addr.path.len) linux.exit_group(2);
    @memcpy(addr.path[0..args.socket.len], args.socket);
    _ = linux.unlink(args.socket);
    const lrc = linux.socket(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.CLOEXEC, 0);
    if (!ok(lrc)) linux.exit_group(3);
    const lfd: i32 = @intCast(lrc);
    if (!ok(linux.bind(lfd, @ptrCast(&addr), @sizeOf(linux.sockaddr.un)))) linux.exit_group(3);
    if (!ok(linux.listen(lfd, 1))) linux.exit_group(3);
    const out_fd = openOut(args.out);
    const log_fd = openOut(args.log);
    const crc = linux.accept4(lfd, null, null, linux.SOCK.CLOEXEC);
    if (!ok(crc)) linux.exit_group(3);
    _ = serve(@intCast(crc), args.period, args.packets, out_fd, log_fd);
    _ = linux.unlink(args.socket);
}

test "the mock serves what the client sends" {
    const t = std.testing;
    var fds: [2]i32 = undefined;
    try t.expect(ok(linux.socketpair(linux.AF.UNIX, linux.SOCK.STREAM, 0, &fds)));
    var pipe_out: [2]i32 = undefined;
    var pipe_log: [2]i32 = undefined;
    try t.expect(ok(linux.pipe2(&pipe_out, .{})));
    try t.expect(ok(linux.pipe2(&pipe_log, .{})));
    // The client side: hello first, then two packets (one muted).
    var hb: [ipc.hello_bytes]u8 = undefined;
    var c = ipc.Client{ .fd = fds[0], .hello = .{ .rate = 48000, .period = 2 } };
    const Srv = struct {
        fn run(fd: i32, o: i32, l: i32) void {
            _ = serve(fd, 2, 2, o, l);
        }
    };
    const th = try std.Thread.spawn(.{}, Srv.run, .{ fds[1], pipe_out[1], pipe_log[1] });
    try t.expect(ipc.readAll(fds[0], &hb));
    try t.expectEqual(@as(u32, 2), (try ipc.parseHello(&hb)).period);
    try t.expect(c.send(&.{ 0.5, -0.5, 0.25, -0.25 }, 0.5, true, false));
    try t.expect(c.send(&.{ 9, 9, 9, 9 }, 0.5, true, true));
    th.join();
    var got: [16]u8 = undefined;
    try t.expect(ipc.readAll(pipe_out[0], &got));
    try t.expectEqual(@as(f32, -0.25), @as(f32, @bitCast(std.mem.readInt(u32, got[12..16], .little))));
    var log: [64]u8 = undefined;
    const n = linux.read(pipe_log[0], &log, log.len);
    try t.expectEqualStrings("1 1 0.500000 2\n2 3 0.500000 2\n", log[0..n]);
    c.close();
    _ = linux.close(fds[1]);
}
