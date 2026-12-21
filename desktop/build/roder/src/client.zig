const std = @import("std");
const linux = std.os.linux;
const sys = @import("sys.zig");

/// Set by a client verb's `--socket PATH`; wins over RODER_SOCKET, so a test
/// can aim the client away from the live daemon's /run/roder.sock.
var socket_override: ?[]const u8 = null;

pub fn socketPath() []const u8 {
    return socket_override orelse sys.getenv("RODER_SOCKET") orelse "/run/roder.sock";
}

pub fn run(verb: []const u8, args: []const []const u8) u8 {
    var line: [2048]u8 = undefined;
    var n: usize = 0;
    for (verb) |ch| {
        line[n] = ch;
        n += 1;
    }
    var i: usize = 0;
    while (i < args.len) : (i += 1) {
        const a = args[i];
        if (std.mem.eql(u8, a, "--socket")) {
            if (i + 1 == args.len) return die("--socket needs a path");
            socket_override = args[i + 1];
            i += 1;
            continue;
        }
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
        std.debug.print("roder: {s}: {s}\n", .{ socketPath(), @tagName(sys.last_errno) });
        return 1;
    };
    sys.writeAll(1, got) catch {};
    return if (std.mem.startsWith(u8, got, "ok")) 0 else 1;
}

pub fn request(line: []const u8, reply: []u8) sys.Error![]const u8 {
    const s = try connect(socketPath());
    defer sys.close(s);
    try sys.writeAll(s, line);
    var n: usize = 0;
    while (n < reply.len) {
        const rc = try sys.check(linux.read(s, reply[n..].ptr, reply.len - n));
        if (rc == 0) break;
        n += rc;
    }
    return reply[0..n];
}

fn connect(path: []const u8) sys.Error!i32 {
    const s = try sys.fd(linux.socket(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.CLOEXEC, 0));
    errdefer sys.close(s);
    var addr: linux.sockaddr.un = .{ .family = linux.AF.UNIX, .path = @splat(0) };
    if (path.len >= addr.path.len) return error.Sys;
    @memcpy(addr.path[0..path.len], path);
    _ = try sys.check(linux.connect(s, @ptrCast(&addr), @sizeOf(linux.sockaddr.un)));
    return s;
}

fn die(msg: []const u8) u8 {
    std.debug.print("roder: {s}\n", .{msg});
    return 2;
}
