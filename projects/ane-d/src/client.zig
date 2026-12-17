//! Reference client of ane-d's socket (supports both ANE1 and ANE2):
//! used by `ane-d status`, `ane-d evict`, and `ane-d probe --socket`.
const std = @import("std");
const linux = std.os.linux;
const proto = @import("proto.zig");
const proto2 = @import("proto2.zig");

pub const Error = error{ NoDaemon, Io, Refused };

fd: linux.fd_t,
/// The device fd passed on ABI 1 loads (-1 before or when using ABI 2 dma-bufs).
dev_fd: linux.fd_t = -1,
/// Per-buffer dma-buf fds passed on ABI 2 loads.
buf_fds: [proto2.max_bufs_per_client]linux.fd_t = @splat(-1),
n_buf_fds: u16 = 0,

const Client = @This();

pub fn connect(path: [:0]const u8) Error!Client {
    const rc = linux.socket(linux.AF.UNIX, linux.SOCK.SEQPACKET | linux.SOCK.CLOEXEC, 0);
    if (linux.errno(rc) != .SUCCESS) return error.NoDaemon;
    const fd: linux.fd_t = @intCast(rc);
    var a: linux.sockaddr.un = .{ .family = linux.AF.UNIX, .path = @splat(0) };
    if (path.len >= a.path.len) {
        _ = linux.close(fd);
        return error.NoDaemon;
    }
    @memcpy(a.path[0..path.len], path);
    if (linux.errno(linux.connect(fd, &a, @sizeOf(linux.sockaddr.un))) != .SUCCESS) {
        _ = linux.close(fd);
        return error.NoDaemon;
    }
    return .{ .fd = fd };
}

fn closePassedFds(c: *Client) void {
    if (c.dev_fd >= 0) {
        _ = linux.close(c.dev_fd);
        c.dev_fd = -1;
    }
    for (c.buf_fds[0..c.n_buf_fds]) |*f| {
        if (f.* >= 0) _ = linux.close(f.*);
        f.* = -1;
    }
    c.n_buf_fds = 0;
}

pub fn close(c: *Client) void {
    c.closePassedFds();
    if (c.fd >= 0) _ = linux.close(c.fd);
    c.* = .{ .fd = -1 };
}

fn recvRaw(c: *Client, out: []u8, expect_fds: bool) Error!usize {
    var iov = [_]std.posix.iovec{.{ .base = out.ptr, .len = out.len }};
    const CmsgBuf = extern struct {
        hdr: linux.cmsghdr,
        fds: [proto2.max_bufs_per_client]linux.fd_t = @splat(-1),
    };
    var cmsg: CmsgBuf = undefined;
    var msg: linux.msghdr = .{
        .name = null,
        .namelen = 0,
        .iov = &iov,
        .iovlen = 1,
        .control = &cmsg,
        .controllen = @sizeOf(CmsgBuf),
        .flags = 0,
    };
    while (true) {
        const n = linux.recvmsg(c.fd, &msg, linux.MSG.CMSG_CLOEXEC);
        switch (linux.errno(n)) {
            .SUCCESS => {
                if (msg.controllen >= @sizeOf(linux.cmsghdr) + @sizeOf(linux.fd_t) and
                    cmsg.hdr.level == linux.SOL.SOCKET and cmsg.hdr.type == linux.SCM.RIGHTS)
                {
                    const fd_bytes = cmsg.hdr.len - @sizeOf(linux.cmsghdr);
                    const count = @min(fd_bytes / @sizeOf(linux.fd_t), proto2.max_bufs_per_client);
                    if (expect_fds) {
                        c.closePassedFds();
                        for (0..count) |i| c.buf_fds[i] = cmsg.fds[i];
                        c.n_buf_fds = @intCast(count);
                        if (count == 1) c.dev_fd = cmsg.fds[0];
                    } else {
                        for (0..count) |i| _ = linux.close(cmsg.fds[i]);
                    }
                }
                return n;
            },
            .INTR => continue,
            else => return error.Io,
        }
    }
}

fn callV1(c: *Client, req: []const u8, r: *proto.Reply, expect_fd: bool) Error!void {
    if (linux.errno(linux.sendto(c.fd, req.ptr, req.len, linux.MSG.NOSIGNAL, null, 0)) != .SUCCESS) return error.Io;
    const n = try c.recvRaw(std.mem.asBytes(r), expect_fd);
    if (n != @sizeOf(proto.Reply) or r.magic != proto.magic) return error.Io;
    if (r.status != .ok) return error.Refused;
}

/// ANE1 load.
pub fn load(c: *Client, req: *const proto.Load, r: *proto.Reply) Error!void {
    const n = @offsetOf(proto.Load, "mats") + req.n_mats * @sizeOf(proto.Mat);
    return c.callV1(std.mem.asBytes(req)[0..n], r, true);
}

/// ANE1 run.
pub fn run(c: *Client, req: *const proto.Run, r: *proto.Reply) Error!void {
    const n = @offsetOf(proto.Run, "steps") + req.n_steps * @sizeOf(proto.Step);
    return c.callV1(std.mem.asBytes(req)[0..n], r, false);
}

/// ANE1 simple op (status / unload).
pub fn simple(c: *Client, op: proto.Op, r: *proto.Reply) Error!void {
    const h: proto.Header = .{ .op = op };
    return c.callV1(std.mem.asBytes(&h), r, false);
}

/// Maps an ANE1 buffer through the passed device fd.
pub fn map(c: *const Client, b: proto.Buf) Error![]align(16384) u8 {
    const rc = linux.mmap(null, b.bytes, .{ .READ = true, .WRITE = true }, .{ .TYPE = .SHARED }, c.dev_fd, @intCast(b.offset));
    if (linux.errno(rc) != .SUCCESS) return error.Io;
    const p: [*]align(16384) u8 = @ptrFromInt(rc);
    return p[0..b.bytes];
}

// --- ANE2 calls ------------------------------------------------------------

fn callV2(c: *Client, req: []const u8, r: *proto2.Reply, expect_fds: bool) Error!void {
    if (linux.errno(linux.sendto(c.fd, req.ptr, req.len, linux.MSG.NOSIGNAL, null, 0)) != .SUCCESS) return error.Io;
    const n = try c.recvRaw(std.mem.asBytes(r), expect_fds);
    if (n != @sizeOf(proto2.Reply) or r.magic != proto2.magic_v2) return error.Io;
    if (r.status != .ok) return error.Refused;
}

pub fn registerModelV2(c: *Client, req: *const proto2.RegisterModel, r: *proto2.Reply) Error!void {
    const n = @offsetOf(proto2.RegisterModel, "mats") + @as(usize, req.n_mats) * @sizeOf(proto2.Mat);
    return c.callV2(std.mem.asBytes(req)[0..n], r, true);
}

pub fn runV2(c: *Client, req: *const proto2.Run, r: *proto2.Reply) Error!void {
    const n = @offsetOf(proto2.Run, "steps") + @as(usize, req.n_steps) * @sizeOf(proto2.Step);
    return c.callV2(std.mem.asBytes(req)[0..n], r, false);
}

pub fn releaseModelV2(c: *Client, model_id: u16, r: *proto2.Reply) Error!void {
    const h: proto2.Header = .{ .op = .release_model, .model_id = model_id };
    return c.callV2(std.mem.asBytes(&h), r, false);
}

pub fn evictV2(c: *Client, model_id: u16, r: *proto2.Reply) Error!void {
    const h: proto2.Header = .{ .op = .evict, .model_id = model_id };
    return c.callV2(std.mem.asBytes(&h), r, false);
}

pub fn statusV2(c: *Client, sr: *proto2.StatusReply) Error!void {
    const h: proto2.Header = .{ .op = .status };
    if (linux.errno(linux.sendto(c.fd, std.mem.asBytes(&h).ptr, @sizeOf(proto2.Header), linux.MSG.NOSIGNAL, null, 0)) != .SUCCESS) return error.Io;
    const n = try c.recvRaw(std.mem.asBytes(sr), false);
    if (n != @sizeOf(proto2.StatusReply) or sr.magic != proto2.magic_v2) return error.Io;
    if (sr.status != .ok) return error.Refused;
}

/// Maps buffer `idx` from an ANE2 register_model reply (handles both ABI 2
/// per-buffer dma-buf fds and ABI 1 device fd + offsets).
pub fn mapV2(c: *const Client, r: *const proto2.Reply, idx: usize) Error![]align(16384) u8 {
    if (idx >= r.n_bufs) return error.Io;
    const is_dmabuf = (r.reply_flags & proto2.reply_flag_dmabuf_io) != 0;
    const fd = if (is_dmabuf) c.buf_fds[idx] else c.dev_fd;
    const off: i64 = if (is_dmabuf) 0 else @intCast(r.buf_offsets[idx]);
    if (fd < 0) return error.Io;
    const rc = linux.mmap(null, r.buf_bytes[idx], .{ .READ = true, .WRITE = true }, .{ .TYPE = .SHARED }, fd, off);
    if (linux.errno(rc) != .SUCCESS) return error.Io;
    const p: [*]align(16384) u8 = @ptrFromInt(rc);
    return p[0..r.buf_bytes[idx]];
}
