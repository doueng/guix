//! The socket loop: one SOCK_SEQPACKET listener, a fixed table of
//! clients, poll(2) with the idle deadline as its timeout. Requests run
//! one at a time to completion (the engine runs one program at a time
//! anyway); a model unused for `idle_ns` is unloaded.
const std = @import("std");
const linux = std.os.linux;
const assert = std.debug.assert;
const proto = @import("proto.zig");
const Model = @import("model.zig");

pub const max_clients = 8;

var req_buf: [proto.max_request]u8 align(8) = undefined;
var load_req: proto.Load = undefined;
var run_req: proto.Run = undefined;

pub fn now() u64 {
    var ts: linux.timespec = undefined;
    _ = linux.clock_gettime(.MONOTONIC, &ts);
    return @as(u64, @intCast(ts.sec)) * std.time.ns_per_s + @as(u64, @intCast(ts.nsec));
}

pub fn log(comptime fmt: []const u8, args: anytype) void {
    var buf: [512]u8 = undefined;
    const s = std.fmt.bufPrint(&buf, "ane-d: " ++ fmt ++ "\n", args) catch return;
    _ = linux.write(2, s.ptr, s.len);
}

fn address(path: [:0]const u8) linux.sockaddr.un {
    var a: linux.sockaddr.un = .{ .family = linux.AF.UNIX, .path = @splat(0) };
    assert(path.len < a.path.len);
    @memcpy(a.path[0..path.len], path);
    return a;
}

pub fn listen(path: [:0]const u8) !linux.fd_t {
    if (path.len >= 108) return error.NameTooLong;
    const rc = linux.socket(linux.AF.UNIX, linux.SOCK.SEQPACKET | linux.SOCK.CLOEXEC, 0);
    if (linux.errno(rc) != .SUCCESS) return error.Socket;
    const fd: linux.fd_t = @intCast(rc);
    _ = linux.unlink(path);
    const a = address(path);
    if (linux.errno(linux.bind(fd, @ptrCast(&a), @sizeOf(linux.sockaddr.un))) != .SUCCESS) return error.Bind;
    _ = linux.chmod(path, 0o600);
    if (linux.errno(linux.listen(fd, 8)) != .SUCCESS) return error.Listen;
    return fd;
}

/// Sends a reply, with `pass_fd` as SCM_RIGHTS when it is not -1.
fn reply(fd: linux.fd_t, r: *const proto.Reply, pass_fd: linux.fd_t) void {
    var iov = [_]std.posix.iovec_const{.{ .base = @ptrCast(r), .len = @sizeOf(proto.Reply) }};
    const Cmsg = extern struct { hdr: linux.cmsghdr, fd: linux.fd_t, pad: u32 = 0 };
    var cmsg: Cmsg = .{ .hdr = .{ .len = @sizeOf(linux.cmsghdr) + @sizeOf(linux.fd_t), .level = linux.SOL.SOCKET, .type = linux.SCM.RIGHTS }, .fd = pass_fd };
    const msg: linux.msghdr_const = .{
        .name = null,
        .namelen = 0,
        .iov = &iov,
        .iovlen = 1,
        .control = if (pass_fd >= 0) &cmsg else null,
        .controllen = if (pass_fd >= 0) @sizeOf(Cmsg) else 0,
        .flags = 0,
    };
    _ = linux.sendmsg(fd, &msg, linux.MSG.NOSIGNAL);
}

/// Handles one request; false when the client is gone.
fn serveOne(m: *Model, fd: linux.fd_t) bool {
    const rc = linux.recvfrom(fd, &req_buf, req_buf.len, 0, null, null);
    if (linux.errno(rc) != .SUCCESS or rc == 0) return false;
    const n: usize = rc;
    var r: proto.Reply = .{ .status = .bad_request };
    if (n < @sizeOf(proto.Header)) {
        reply(fd, &r, -1);
        return true;
    }
    const h = std.mem.bytesToValue(proto.Header, req_buf[0..@sizeOf(proto.Header)]);
    if (h.magic != proto.magic) {
        reply(fd, &r, -1);
        return true;
    }
    const t0 = now();
    var pass_fd: linux.fd_t = -1;
    switch (h.op) {
        .load => {
            const fixed = @offsetOf(proto.Load, "mats");
            load_req = std.mem.zeroes(proto.Load);
            if (n >= fixed and n <= @sizeOf(proto.Load)) {
                @memcpy(std.mem.asBytes(&load_req)[0..n], req_buf[0..n]);
                if (load_req.n_mats <= proto.max_mats and n >= fixed + load_req.n_mats * @sizeOf(proto.Mat)) {
                    const was = m.loaded and std.mem.eql(u8, &m.key, &load_req.key);
                    r.status = m.load(&load_req);
                    r.ns = now() - t0;
                    if (r.status == .ok) {
                        m.fill(&r);
                        pass_fd = m.dev.fd;
                        if (!was) log("loaded {d} matrices, {d} MiB resident, {d} ms", .{ m.n_mats, m.resident_bytes >> 20, r.ns / std.time.ns_per_ms });
                    } else log("load refused: {t}", .{r.status});
                }
            }
        },
        .run => {
            const fixed = @offsetOf(proto.Run, "steps");
            if (n >= fixed and n <= @sizeOf(proto.Run)) {
                @memcpy(std.mem.asBytes(&run_req)[0..n], req_buf[0..n]);
                if (run_req.n_steps <= proto.max_steps and n >= fixed + run_req.n_steps * @sizeOf(proto.Step)) {
                    r.status = m.run(&run_req);
                    r.ns = now() - t0;
                }
            }
        },
        .status => {
            r.status = if (m.loaded) .ok else .no_model;
            m.fill(&r);
        },
        .unload => {
            if (m.loaded) log("unloaded on request", .{});
            m.unload();
            r.status = .ok;
        },
        _ => {},
    }
    reply(fd, &r, pass_fd);
    return true;
}

pub fn serve(m: *Model, listener: linux.fd_t, idle_ns: u64) noreturn {
    var fds: [1 + max_clients]linux.pollfd = undefined;
    fds[0] = .{ .fd = listener, .events = linux.POLL.IN, .revents = 0 };
    for (fds[1..]) |*f| f.* = .{ .fd = -1, .events = linux.POLL.IN, .revents = 0 };
    var last_use: u64 = now();
    while (true) {
        var timeout: i32 = -1;
        if (m.loaded) {
            const t = now();
            const left = if (t - last_use >= idle_ns) 0 else idle_ns - (t - last_use);
            timeout = @intCast(@min(left / std.time.ns_per_ms + 1, std.math.maxInt(i32)));
        }
        const rc = linux.poll(&fds, fds.len, timeout);
        if (linux.errno(rc) != .SUCCESS) continue;
        if (m.loaded and now() - last_use >= idle_ns) {
            log("unloaded after {d} s idle", .{idle_ns / std.time.ns_per_s});
            m.unload();
        }
        if (fds[0].revents & linux.POLL.IN != 0) {
            const c = linux.accept4(listener, null, null, linux.SOCK.CLOEXEC);
            if (linux.errno(c) == .SUCCESS) {
                const cfd: linux.fd_t = @intCast(c);
                for (fds[1..]) |*f| {
                    if (f.fd == -1) {
                        f.fd = cfd;
                        break;
                    }
                } else _ = linux.close(cfd); // full: the client sees EOF
            }
        }
        for (fds[1..]) |*f| {
            if (f.fd == -1 or f.revents == 0) continue;
            const alive = f.revents & linux.POLL.IN != 0 and serveOne(m, f.fd);
            if (alive) {
                last_use = now();
            } else {
                _ = linux.close(f.fd);
                f.fd = -1;
            }
            f.revents = 0;
        }
    }
}
