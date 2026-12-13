//! A client of ane-d's socket (proto.zig): the reference for other
//! programs' copies, and what `ane-d probe --socket` drives.
const std = @import("std");
const linux = std.os.linux;
const proto = @import("proto.zig");

pub const Error = error{ NoDaemon, Io, Refused };

fd: linux.fd_t,
/// The device fd a load passed, for mapping its buffers (-1 before).
dev_fd: linux.fd_t = -1,

const Client = @This();

pub fn connect(path: [:0]const u8) Error!Client {
    const rc = linux.socket(linux.AF.UNIX, linux.SOCK.SEQPACKET | linux.SOCK.CLOEXEC, 0);
    if (linux.errno(rc) != .SUCCESS) return error.NoDaemon;
    const fd: linux.fd_t = @intCast(rc);
    var a: linux.sockaddr.un = .{ .family = linux.AF.UNIX, .path = @splat(0) };
    if (path.len >= a.path.len) return error.NoDaemon;
    @memcpy(a.path[0..path.len], path);
    if (linux.errno(linux.connect(fd, &a, @sizeOf(linux.sockaddr.un))) != .SUCCESS) {
        _ = linux.close(fd);
        return error.NoDaemon;
    }
    return .{ .fd = fd };
}

pub fn close(c: *Client) void {
    _ = linux.close(c.fd);
    if (c.dev_fd >= 0) _ = linux.close(c.dev_fd);
    c.* = .{ .fd = -1 };
}

fn call(c: *Client, req: []const u8, r: *proto.Reply) Error!void {
    if (linux.errno(linux.sendto(c.fd, req.ptr, req.len, linux.MSG.NOSIGNAL, null, 0)) != .SUCCESS) return error.Io;
    var iov = [_]std.posix.iovec{.{ .base = @ptrCast(r), .len = @sizeOf(proto.Reply) }};
    const Cmsg = extern struct { hdr: linux.cmsghdr, fd: linux.fd_t, pad: u32 = 0 };
    var cmsg: Cmsg = undefined;
    var msg: linux.msghdr = .{ .name = null, .namelen = 0, .iov = &iov, .iovlen = 1, .control = &cmsg, .controllen = @sizeOf(Cmsg), .flags = 0 };
    const n = linux.recvmsg(c.fd, &msg, linux.MSG.CMSG_CLOEXEC);
    if (linux.errno(n) != .SUCCESS or n != @sizeOf(proto.Reply) or r.magic != proto.magic) return error.Io;
    if (msg.controllen >= @sizeOf(linux.cmsghdr) + @sizeOf(linux.fd_t) and cmsg.hdr.level == linux.SOL.SOCKET and cmsg.hdr.type == linux.SCM.RIGHTS) {
        if (c.dev_fd >= 0) _ = linux.close(c.dev_fd);
        c.dev_fd = cmsg.fd;
    }
    if (r.status != .ok) return error.Refused;
}

/// Sends only the matrices in use, so a small model sends a small message.
pub fn load(c: *Client, req: *const proto.Load, r: *proto.Reply) Error!void {
    const n = @offsetOf(proto.Load, "mats") + req.n_mats * @sizeOf(proto.Mat);
    return c.call(std.mem.asBytes(req)[0..n], r);
}

pub fn run(c: *Client, req: *const proto.Run, r: *proto.Reply) Error!void {
    const n = @offsetOf(proto.Run, "steps") + req.n_steps * @sizeOf(proto.Step);
    return c.call(std.mem.asBytes(req)[0..n], r);
}

pub fn simple(c: *Client, op: proto.Op, r: *proto.Reply) Error!void {
    const h: proto.Header = .{ .op = op };
    return c.call(std.mem.asBytes(&h), r);
}

/// Maps a buffer of the last load through the device fd it passed.
pub fn map(c: *const Client, b: proto.Buf) Error![]align(16384) u8 {
    const rc = linux.mmap(null, b.bytes, .{ .READ = true, .WRITE = true }, .{ .TYPE = .SHARED }, c.dev_fd, @intCast(b.offset));
    if (linux.errno(rc) != .SUCCESS) return error.Io;
    const p: [*]align(16384) u8 = @ptrFromInt(rc);
    return p[0..b.bytes];
}
