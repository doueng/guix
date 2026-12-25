const std = @import("std");
const linux = std.os.linux;
const posix = std.posix;
const sys = @import("sys");

pub const Error = error{ PathTooLong, Socket, Bind, Listen, Accept, Recv, Connect, Send, NoTerminal };

fn ok(rc: usize) bool {
    return linux.errno(rc) == .SUCCESS;
}

fn addrOf(path: []const u8) Error!linux.sockaddr.un {
    var a = linux.sockaddr.un{ .path = @splat(0) };
    if (path.len >= a.path.len) return error.PathTooLong;
    @memcpy(a.path[0..path.len], path);
    return a;
}

pub fn listen(path: []const u8) Error!posix.fd_t {
    const a = try addrOf(path);
    const rc = linux.socket(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.CLOEXEC, 0);
    if (!ok(rc)) return error.Socket;
    const fd: posix.fd_t = @intCast(rc);
    errdefer _ = linux.close(fd);
    _ = linux.unlink(@ptrCast(&a.path));
    if (!ok(linux.bind(fd, @ptrCast(&a), @sizeOf(linux.sockaddr.un)))) return error.Bind;
    if (!ok(linux.listen(fd, 4))) return error.Listen;
    return fd;
}

pub const Conn = struct { conn: posix.fd_t, in: posix.fd_t, out: posix.fd_t, native_fd: ?posix.fd_t = null };

pub fn accept(l: posix.fd_t) Error!Conn {
    const rc = linux.accept4(l, null, null, linux.SOCK.CLOEXEC);
    if (!ok(rc)) return error.Accept;
    const c: posix.fd_t = @intCast(rc);
    errdefer _ = linux.close(c);
    var byte: [1]u8 = undefined;
    var iov = [_]posix.iovec{.{ .base = &byte, .len = 1 }};
    var ctl: [64]u8 align(@alignOf(linux.cmsghdr)) = undefined;
    var msg = linux.msghdr{ .name = null, .namelen = 0, .iov = &iov, .iovlen = 1, .control = &ctl, .controllen = ctl.len, .flags = 0 };
    const n = linux.recvmsg(c, &msg, linux.MSG.CMSG_CLOEXEC);
    if (!ok(n) or n == 0 or msg.controllen < @sizeOf(linux.cmsghdr)) return error.Recv;
    const h: *const linux.cmsghdr = @ptrCast(&ctl);
    if (h.level != linux.SOL.SOCKET or h.type != linux.SCM.RIGHTS) return error.Recv;
    const data_len = h.len - @sizeOf(linux.cmsghdr);
    if (data_len < 2 * @sizeOf(posix.fd_t)) return error.Recv;
    const fds_ptr: [*]const posix.fd_t = @ptrCast(@alignCast(ctl[@sizeOf(linux.cmsghdr)..].ptr));
    const native_fd: ?posix.fd_t = if (data_len >= 3 * @sizeOf(posix.fd_t)) fds_ptr[2] else null;
    return .{ .conn = c, .in = fds_ptr[0], .out = fds_ptr[1], .native_fd = native_fd };
}

pub fn alive(c: posix.fd_t) bool {
    var buf: [64]u8 = undefined;
    const rc = linux.read(c, &buf, buf.len);
    if (!ok(rc)) return linux.errno(rc) == .AGAIN or linux.errno(rc) == .INTR;
    return rc > 0;
}

var winched = std.atomic.Value(bool).init(false);

fn onWinch(_: posix.SIG) callconv(.c) void {
    winched.store(true, .release);
}

pub fn attachMain(path: []const u8) u8 {
    run(path) catch |e| {
        const m = switch (e) {
            error.Connect => "tern --attach: no Tern listens there\n",
            error.NoTerminal => "tern --attach: stdin is not a terminal\n",
            else => "tern --attach: failed\n",
        };
        _ = linux.write(2, m.ptr, m.len);
        return 1;
    };
    return 0;
}

fn run(path: []const u8) Error!void {
    _ = posix.tcgetattr(0) catch return error.NoTerminal;
    const a = try addrOf(path);
    const rc = linux.socket(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.CLOEXEC, 0);
    if (!ok(rc)) return error.Socket;
    const fd: posix.fd_t = @intCast(rc);
    defer _ = linux.close(fd);
    var tries: usize = 0;
    while (!ok(linux.connect(fd, @ptrCast(&a), @sizeOf(linux.sockaddr.un)))) : (tries += 1) {
        if (tries >= 50) return error.Connect;
        var ts = linux.timespec{ .sec = 0, .nsec = 100 * std.time.ns_per_ms };
        _ = linux.nanosleep(&ts, null);
    }
    const act = posix.Sigaction{ .handler = .{ .handler = onWinch }, .mask = posix.sigemptyset(), .flags = 0 };
    posix.sigaction(posix.SIG.WINCH, &act, null);
    var byte = [_]u8{'t'};
    var iov = [_]posix.iovec_const{.{ .base = &byte, .len = 1 }};
    const native_fd: ?posix.fd_t = blk: {
        const vt = sys.getenv("TERN_VT");
        if (vt != null and std.mem.eql(u8, vt.?, "1")) break :blk null;
        const s = sys.getenv("KAJ_NATIVE_FD") orelse break :blk null;
        const nfd = std.fmt.parseInt(posix.fd_t, s, 10) catch break :blk null;
        if (nfd < 0) break :blk null;
        break :blk nfd;
    };
    const n_fds: usize = if (native_fd != null) 3 else 2;
    const space = @sizeOf(linux.cmsghdr) + 3 * @sizeOf(posix.fd_t);
    const used_space = @sizeOf(linux.cmsghdr) + n_fds * @sizeOf(posix.fd_t);
    var ctl: [space]u8 align(@alignOf(linux.cmsghdr)) = @splat(0);
    const h: *linux.cmsghdr = @ptrCast(&ctl);
    h.* = .{ .len = used_space, .level = linux.SOL.SOCKET, .type = linux.SCM.RIGHTS };
    const fds: [*]posix.fd_t = @ptrCast(@alignCast(ctl[@sizeOf(linux.cmsghdr)..].ptr));
    fds[0] = 0;
    fds[1] = 1;
    if (native_fd) |nfd| fds[2] = nfd;
    const msg = linux.msghdr_const{ .name = null, .namelen = 0, .iov = &iov, .iovlen = 1, .control = &ctl, .controllen = used_space, .flags = 0 };
    if (!ok(linux.sendmsg(fd, &msg, 0))) return error.Send;
    if (native_fd) |nfd| _ = linux.close(nfd);
    while (true) {
        var p = [_]linux.pollfd{.{ .fd = fd, .events = linux.POLL.IN, .revents = 0 }};
        const r = linux.poll(&p, 1, -1);
        if (winched.swap(false, .acq_rel)) {
            const w = "w";
            _ = linux.write(fd, w.ptr, 1);
        }
        if (!ok(r)) continue;
        if (p[0].revents != 0) {
            var buf: [64]u8 = undefined;
            const n = linux.read(fd, &buf, buf.len);
            if (!ok(n) or n == 0) return;
        }
    }
}
