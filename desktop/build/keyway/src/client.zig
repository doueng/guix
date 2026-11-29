//! The command line's side of the socket: one request line, one reply line.
const std = @import("std");
const linux = std.os.linux;
const sys = @import("sys.zig");

pub fn socketPath() []const u8 {
    return std.posix.getenv("KEYWAY_SOCKET") orelse "/run/keyway.sock";
}

/// Send VERB and ARGS joined by spaces; print the reply. Exit status 0 on ok.
pub fn run(verb: []const u8, args: []const []const u8) u8 {
    var line: [2048]u8 = undefined;
    var n: usize = 0;
    for (verb) |ch| {
        line[n] = ch;
        n += 1;
    }
    for (args) |a| {
        if (n + 1 + a.len + 1 > line.len) return die("request too long");
        line[n] = ' ';
        @memcpy(line[n + 1 ..][0..a.len], a);
        n += 1 + a.len;
    }
    if (std.mem.indexOfScalar(u8, line[0..n], '\n') != null) return die("a request is one line");
    line[n] = '\n';
    n += 1;
    var reply: [1024]u8 = undefined;
    const got = request(line[0..n], &reply) catch {
        std.debug.print("keyway: {s}: {s}\n", .{ socketPath(), @tagName(sys.last_errno) });
        return 1;
    };
    std.fs.File.stdout().writeAll(got) catch {};
    return if (std.mem.startsWith(u8, got, "ok")) 0 else 1;
}

pub fn request(line: []const u8, reply: []u8) sys.Error![]const u8 {
    const s = try sys.fd(linux.socket(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.CLOEXEC, 0));
    defer sys.close(s);
    var addr: linux.sockaddr.un = .{ .family = linux.AF.UNIX, .path = [_]u8{0} ** 108 };
    const path = socketPath();
    if (path.len >= addr.path.len) return error.Sys;
    @memcpy(addr.path[0..path.len], path);
    _ = try sys.check(linux.connect(s, @ptrCast(&addr), @sizeOf(linux.sockaddr.un)));
    try sys.writeAll(s, line);
    var n: usize = 0;
    while (n < reply.len) {
        const rc = try sys.check(linux.read(s, reply[n..].ptr, reply.len - n));
        if (rc == 0) break;
        n += rc;
    }
    return reply[0..n];
}

fn die(msg: []const u8) u8 {
    std.debug.print("keyway: {s}\n", .{msg});
    return 2;
}
