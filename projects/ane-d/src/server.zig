//! The socket & priority-scheduler loop: one SOCK_SEQPACKET listener,
//! SO_PEERCRED UID verification, dual ANE1/ANE2 protocol handling, 4-tier
//! priority scheduling with step-boundary preemption, and PSI/thermal/battery
//! governor polling (zero wakeups when idle).
const std = @import("std");
const Client = @import("client.zig");
const linux = std.os.linux;
const assert = std.debug.assert;
const drm = @import("drm.zig");
const governor = @import("governor.zig");
const model = @import("model.zig");
const proto = @import("proto.zig");
const proto2 = @import("proto2.zig");

pub const max_clients = proto2.max_clients;

const Ucred = extern struct {
    pid: i32,
    uid: u32,
    gid: u32,
};

const PendingRun = struct {
    active: bool = false,
    is_v2: bool = false,
    priority: proto2.Priority = .realtime,
    model_id: u16 = 0,
    seq: u32 = 0,
    enqueued_ns: u64 = 0,
    first_wait_ns: u64 = 0,
    started: bool = false,
    deadline_ns: u64 = 0,
    slab_group: u16 = 0,
    yield_after_4: bool = false,
    n_steps: u16 = 0,
    next_step: u16 = 0,
    engine_ns: u64 = 0,
    steps: [proto2.max_steps]proto2.Step = undefined,
};

const ClientConn = struct {
    fd: linux.fd_t = -1,
    is_v2: bool = false,
    /// Attached model id (refcounted when is_v2 == true).
    model_id: u16 = 0,
    /// Isolated per-client I/O buffers (ANE2).
    io: model.IoSet = .{},
    job: PendingRun = .{},

    /// Lets go of the ANE2 model and every buffer slot. A slot can be in use
    /// without a model: import_io_buf does not ask for one.
    fn detach(c: *ClientConn, m: *model.Manager, now_ns: u64) void {
        if (c.is_v2 and c.model_id != 0) m.releaseModel(c.model_id, now_ns);
        c.model_id = 0;
        c.is_v2 = false;
        m.freeClientIo(&c.io);
    }

    fn reset(c: *ClientConn, m: *model.Manager, now_ns: u64) void {
        c.detach(m, now_ns);
        if (c.fd >= 0) _ = linux.close(c.fd);
        c.* = .{};
    }
};

var req_buf: [@max(proto.max_request, proto2.max_request)]u8 align(8) = undefined;
var load_v1_req: proto.Load = undefined;
var run_v1_req: proto.Run = undefined;
var reg_v2_req: proto2.RegisterModel = undefined;
var run_v2_req: proto2.Run = undefined;
var clients: [max_clients]ClientConn = @splat(.{});
var last_v1_model_id: u16 = 0;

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
    if (linux.errno(linux.listen(fd, 16)) != .SUCCESS) return error.Listen;
    return fd;
}

fn verifyPeerUid(cfd: linux.fd_t) bool {
    var cred: Ucred = undefined;
    var len: linux.socklen_t = @sizeOf(Ucred);
    if (linux.errno(linux.getsockopt(cfd, linux.SOL.SOCKET, linux.SO.PEERCRED, @ptrCast(&cred), &len)) != .SUCCESS) {
        return false;
    }
    return len >= @sizeOf(Ucred) and cred.uid == linux.getuid();
}

/// Sends `payload` with 0..max_bufs_per_client fds via SCM_RIGHTS.
fn sendBytesWithFds(fd: linux.fd_t, payload: []const u8, fds: []const linux.fd_t) void {
    assert(fds.len <= proto2.max_bufs_per_client);
    var iov = [_]std.posix.iovec_const{.{ .base = payload.ptr, .len = payload.len }};
    const CmsgBuf = extern struct {
        hdr: linux.cmsghdr,
        fds: [proto2.max_bufs_per_client]linux.fd_t = @splat(-1),
    };
    var cmsg: CmsgBuf = .{
        .hdr = .{
            .len = @sizeOf(linux.cmsghdr) + fds.len * @sizeOf(linux.fd_t),
            .level = linux.SOL.SOCKET,
            .type = linux.SCM.RIGHTS,
        },
    };
    for (fds, 0..) |f, i| cmsg.fds[i] = f;
    const ctrl_len: usize = if (fds.len > 0)
        std.mem.alignForward(usize, @sizeOf(linux.cmsghdr) + fds.len * @sizeOf(linux.fd_t), @sizeOf(usize))
    else
        0;
    const msg: linux.msghdr_const = .{
        .name = null,
        .namelen = 0,
        .iov = &iov,
        .iovlen = 1,
        .control = if (fds.len > 0) &cmsg else null,
        .controllen = @intCast(ctrl_len),
        .flags = 0,
    };
    _ = linux.sendmsg(fd, &msg, linux.MSG.NOSIGNAL);
}

fn replyV1(fd: linux.fd_t, r: *const proto.Reply, pass_fd: linux.fd_t) void {
    if (pass_fd >= 0) {
        const fds = [_]linux.fd_t{pass_fd};
        sendBytesWithFds(fd, std.mem.asBytes(r), &fds);
    } else {
        sendBytesWithFds(fd, std.mem.asBytes(r), &.{});
    }
}

fn replyV2(fd: linux.fd_t, r: *const proto2.Reply, fds: []const linux.fd_t) void {
    sendBytesWithFds(fd, std.mem.asBytes(r), fds);
}

fn replyV2Status(fd: linux.fd_t, r: *const proto2.StatusReply) void {
    sendBytesWithFds(fd, std.mem.asBytes(r), &.{});
}

fn recvReq(fd: linux.fd_t, out_fd: *linux.fd_t) ?usize {
    out_fd.* = -1;
    var iov = [_]std.posix.iovec{.{ .base = &req_buf, .len = req_buf.len }};
    const Cmsg = extern struct { hdr: linux.cmsghdr, fd: linux.fd_t, pad: u32 = 0 };
    var cmsg: Cmsg = undefined;
    var msg: linux.msghdr = .{
        .name = null,
        .namelen = 0,
        .iov = &iov,
        .iovlen = 1,
        .control = &cmsg,
        // Room for one fd only: the padding would hold a second, which nobody
        // would close. The kernel drops what does not fit.
        .controllen = @offsetOf(Cmsg, "pad"),
        .flags = 0,
    };
    const rc = linux.recvmsg(fd, &msg, linux.MSG.CMSG_CLOEXEC);
    if (linux.errno(rc) != .SUCCESS) return null;
    if (msg.controllen >= @sizeOf(linux.cmsghdr) + @sizeOf(linux.fd_t) and
        cmsg.hdr.level == linux.SOL.SOCKET and cmsg.hdr.type == linux.SCM.RIGHTS)
    {
        out_fd.* = cmsg.fd;
    }
    if (rc == 0) {
        // The peer hung up, or sent nothing but an fd.
        if (out_fd.* >= 0) _ = linux.close(out_fd.*);
        out_fd.* = -1;
        return null;
    }
    return rc;
}

fn countQueueDepth() u16 {
    var n: u16 = 0;
    for (&clients) |*c| {
        if (c.fd >= 0 and c.job.active) n += 1;
    }
    return n;
}

fn countConnected() u16 {
    var n: u16 = 0;
    for (&clients) |*c| {
        if (c.fd >= 0) n += 1;
    }
    return n;
}

fn handleV1(m: *model.Manager, c: *ClientConn, n: usize, now_ns: u64) void {
    var r: proto.Reply = .{ .status = .bad_request };
    if (n < @sizeOf(proto.Header)) {
        replyV1(c.fd, &r, -1);
        return;
    }
    const h = std.mem.bytesToValue(proto.Header, req_buf[0..@sizeOf(proto.Header)]);
    var pass_fd: linux.fd_t = -1;
    switch (h.op) {
        .load => {
            const fixed = @offsetOf(proto.Load, "mats");
            load_v1_req = std.mem.zeroes(proto.Load);
            if (n >= fixed and n <= @sizeOf(proto.Load)) {
                @memcpy(std.mem.asBytes(&load_v1_req)[0..n], req_buf[0..n]);
                if (load_v1_req.n_mats <= proto.max_mats and n >= fixed + load_v1_req.n_mats * @sizeOf(proto.Mat)) {
                    const was_resident = for (&m.slots) |*s| {
                        if (s.active and std.mem.eql(u8, &s.key, &load_v1_req.key)) break true;
                    } else false;
                    // Before the load, which may find the slot this frees.
                    if (c.is_v2) c.detach(m, now_ns);
                    var slot: *model.ModelSlot = undefined;
                    r.status = m.loadV1(&load_v1_req, now_ns, &slot);
                    r.ns = now() - now_ns;
                    if (r.status == .ok) {
                        c.is_v2 = false;
                        c.model_id = slot.id;
                        last_v1_model_id = slot.id;
                        m.fillV1Reply(slot, &r);
                        pass_fd = m.dev.fd;
                        if (!was_resident) {
                            log("loaded {d} matrices ({s}), {d} MiB pinned, {d} ms", .{
                                slot.n_mats,
                                if (slot.residency == .slab_stream) "slab" else "resident",
                                m.totalPinnedBytes() >> 20,
                                r.ns / std.time.ns_per_ms,
                            });
                        }
                    } else log("load refused: {t}", .{r.status});
                }
            }
            replyV1(c.fd, &r, pass_fd);
        },
        .run => {
            const fixed = @offsetOf(proto.Run, "steps");
            if (n < fixed or n > @sizeOf(proto.Run)) {
                replyV1(c.fd, &r, -1);
                return;
            }
            @memcpy(std.mem.asBytes(&run_v1_req)[0..n], req_buf[0..n]);
            if (run_v1_req.n_steps > proto.max_steps or n < fixed + run_v1_req.n_steps * @sizeOf(proto.Step)) {
                replyV1(c.fd, &r, -1);
                return;
            }
            const mid = if (c.model_id != 0) c.model_id else last_v1_model_id;
            const slot = m.findById(mid) orelse {
                r.status = .no_model;
                replyV1(c.fd, &r, -1);
                return;
            };
            var steps2: [proto2.max_steps]proto2.Step = undefined;
            for (run_v1_req.steps[0..run_v1_req.n_steps], 0..) |s, i| {
                steps2[i] = .{ .mat = s.mat, .in = s.in, .out = s.out };
            }
            const vst = m.validateSteps(slot.id, &slot.v1_io, steps2[0..run_v1_req.n_steps]);
            if (vst != .ok) {
                r.status = model.v2ToV1Status(vst);
                replyV1(c.fd, &r, -1);
                return;
            }
            c.job = .{
                .active = true,
                .is_v2 = false,
                .priority = .realtime,
                .model_id = slot.id,
                .enqueued_ns = now_ns,
                .n_steps = @intCast(run_v1_req.n_steps),
                .steps = steps2,
            };
        },
        .status => {
            const slot = m.findById(if (c.model_id != 0) c.model_id else last_v1_model_id);
            r.status = if (m.activeModelCount() > 0) .ok else .no_model;
            m.fillV1Reply(slot, &r);
            replyV1(c.fd, &r, -1);
        },
        .unload => {
            if (m.activeModelCount() > 0) log("unloaded on request", .{});
            m.evictAll();
            last_v1_model_id = 0;
            r.status = .ok;
            replyV1(c.fd, &r, -1);
        },
        _ => replyV1(c.fd, &r, -1),
    }
}

fn handleV2(m: *model.Manager, gov: *governor.Governor, c: *ClientConn, n: usize, passed_fd: linux.fd_t, now_ns: u64) void {
    defer if (passed_fd >= 0) {
        _ = linux.close(passed_fd);
    };
    if (n < @sizeOf(proto2.Header)) {
        const r: proto2.Reply = .{ .status = .bad_request };
        replyV2(c.fd, &r, &.{});
        return;
    }
    const h = std.mem.bytesToValue(proto2.Header, req_buf[0..@sizeOf(proto2.Header)]);
    switch (h.op) {
        .register_model => {
            var r: proto2.Reply = .{ .status = .bad_request, .seq = h.seq };
            const fixed = @offsetOf(proto2.RegisterModel, "mats");
            if (n < fixed or n > @sizeOf(proto2.RegisterModel)) {
                replyV2(c.fd, &r, &.{});
                return;
            }
            reg_v2_req = std.mem.zeroes(proto2.RegisterModel);
            @memcpy(std.mem.asBytes(&reg_v2_req)[0..n], req_buf[0..n]);
            if (reg_v2_req.n_mats == 0 or reg_v2_req.n_mats > proto2.max_mats_per_model or
                reg_v2_req.n_bufs > proto2.max_bufs_per_client or
                n < fixed + @as(usize, reg_v2_req.n_mats) * @sizeOf(proto2.Mat))
            {
                replyV2(c.fd, &r, &.{});
                return;
            }
            // Reject new P2/P3 loads under memory pressure.
            if (gov.policy.mem_pressure and
                (h.priority == .foreground or h.priority == .background))
            {
                r.status = .no_memory;
                r.pinned_bytes_total = m.totalPinnedBytes();
                replyV2(c.fd, &r, &.{});
                return;
            }
            // Release any prior attachment on this connection.
            if (c.is_v2 and c.model_id != 0) {
                m.releaseModel(c.model_id, now_ns);
                c.model_id = 0;
            }
            const was_resident = for (&m.slots) |*s| {
                if (s.active and std.mem.eql(u8, &s.key, &reg_v2_req.key)) break true;
            } else false;

            var slot: *model.ModelSlot = undefined;
            const st = m.registerModel(&reg_v2_req, now_ns, &slot);
            if (st != .ok) {
                r.status = st;
                r.pinned_bytes_total = m.totalPinnedBytes();
                log("ANE2 register_model refused: {t}", .{st});
                replyV2(c.fd, &r, &.{});
                return;
            }
            const io_st = m.allocClientIo(&c.io, reg_v2_req.buf_bytes[0..reg_v2_req.n_bufs]);
            if (io_st != .ok) {
                r.status = io_st;
                r.pinned_bytes_total = m.totalPinnedBytes();
                replyV2(c.fd, &r, &.{});
                return;
            }
            c.is_v2 = true;
            c.model_id = slot.id;
            slot.refcount += 1;

            r.status = .ok;
            r.model_id = slot.id;
            r.n_bufs = c.io.n_bufs;
            r.active_models = m.activeModelCount();
            r.queue_depth = countQueueDepth();
            r.engine_ns = now() - now_ns;
            r.pinned_bytes_total = m.totalPinnedBytes();
            for (c.io.bufs[0..c.io.n_bufs], 0..) |b, i| {
                r.buf_bytes[i] = b.size;
                r.buf_offsets[i] = b.offset;
            }

            if (!was_resident) {
                log("loaded slot {d}: {d} mats ({s}{s}, group={d}, anep={d}), {d} MiB pinned, {d} ms", .{
                    slot.id,
                    slot.n_mats,
                    @tagName(slot.residency),
                    if (slot.promoted) ", promoted from slab_stream" else "",
                    slot.group_size,
                    @intFromBool(slot.anep.valid),
                    r.pinned_bytes_total >> 20,
                    r.engine_ns / std.time.ns_per_ms,
                });
            }

            // Where a client can map its own dma-bufs it never sees the device fd,
            // through which it could reach every client's buffers.
            if (m.dev.dmabuf_io and c.io.n_bufs > 0) {
                var dmabufs: [proto2.max_bufs_per_client]linux.fd_t = @splat(-1);
                var exported: usize = 0;
                defer for (dmabufs[0..exported]) |dfd| {
                    _ = linux.close(dfd);
                };
                for (c.io.bufs[0..c.io.n_bufs], 0..) |b, i| {
                    dmabufs[i] = m.dev.boExportDmabuf(b.handle) catch {
                        // Not the device fd instead: a client could get it by
                        // using up the daemon's fds.
                        log("ANE2 register_model refused: cannot export buffer {d}", .{i});
                        c.detach(m, now_ns);
                        const refused: proto2.Reply = .{ .status = .device, .seq = h.seq, .pinned_bytes_total = m.totalPinnedBytes() };
                        replyV2(c.fd, &refused, &.{});
                        return;
                    };
                    exported = i + 1;
                }
                r.reply_flags = proto2.reply_flag_dmabuf_io;
                r.buf_offsets = @splat(0);
                replyV2(c.fd, &r, dmabufs[0..exported]);
                return;
            }
            // Otherwise the device fd and an offset per buffer.
            const fds = [_]linux.fd_t{m.dev.fd};
            replyV2(c.fd, &r, if (c.io.n_bufs > 0) &fds else &.{});
        },
        .release_model => {
            var r: proto2.Reply = .{ .status = .ok, .seq = h.seq, .model_id = h.model_id };
            if (c.is_v2 and c.model_id != 0 and (h.model_id == 0 or h.model_id == c.model_id)) c.detach(m, now_ns);
            r.active_models = m.activeModelCount();
            r.pinned_bytes_total = m.totalPinnedBytes();
            replyV2(c.fd, &r, &.{});
        },
        .import_io_buf => {
            var r: proto2.Reply = .{ .status = .bad_request, .seq = h.seq, .model_id = c.model_id };
            if (n >= @sizeOf(proto2.ImportIoBuf) and passed_fd >= 0) {
                const req = std.mem.bytesToValue(proto2.ImportIoBuf, req_buf[0..@sizeOf(proto2.ImportIoBuf)]);
                r.status = m.importIoBuf(&c.io, req.buf_slot, passed_fd);
                r.n_bufs = c.io.n_bufs;
                if (r.status == .ok) r.buf_bytes[req.buf_slot] = c.io.bufs[req.buf_slot].size;
            }
            r.pinned_bytes_total = m.totalPinnedBytes();
            replyV2(c.fd, &r, &.{});
        },
        .run => {
            var r: proto2.Reply = .{ .status = .bad_request, .seq = h.seq, .model_id = h.model_id };
            const fixed = @offsetOf(proto2.Run, "steps");
            if (n < fixed or n > @sizeOf(proto2.Run)) {
                replyV2(c.fd, &r, &.{});
                return;
            }
            @memcpy(std.mem.asBytes(&run_v2_req)[0..n], req_buf[0..n]);
            if (run_v2_req.n_steps > proto2.max_steps or n < fixed + @as(usize, run_v2_req.n_steps) * @sizeOf(proto2.Step)) {
                replyV2(c.fd, &r, &.{});
                return;
            }
            const mid = if (h.model_id != 0) h.model_id else c.model_id;
            if (!c.is_v2 or mid == 0 or mid != c.model_id) {
                r.status = .no_model;
                replyV2(c.fd, &r, &.{});
                return;
            }
            if (h.priority == .background and gov.policy.p3_paused) {
                r.status = .thermal_throttled;
                r.pinned_bytes_total = m.totalPinnedBytes();
                replyV2(c.fd, &r, &.{});
                return;
            }
            const vst = m.validateSteps(mid, &c.io, run_v2_req.steps[0..run_v2_req.n_steps]);
            if (vst != .ok) {
                r.status = vst;
                r.pinned_bytes_total = m.totalPinnedBytes();
                replyV2(c.fd, &r, &.{});
                return;
            }
            c.job = .{
                .active = true,
                .is_v2 = true,
                .priority = h.priority,
                .model_id = mid,
                .seq = h.seq,
                .enqueued_ns = now_ns,
                .deadline_ns = if (run_v2_req.deadline_ms > 0)
                    now_ns + @as(u64, run_v2_req.deadline_ms) * std.time.ns_per_ms
                else
                    0,
                .slab_group = run_v2_req.slab_group,
                .yield_after_4 = (h.flags & proto2.flag_yield_after_4_steps) != 0,
                .n_steps = run_v2_req.n_steps,
                .steps = run_v2_req.steps,
            };
        },
        .status => {
            // Refresh governor on demand so `ane-d status` always shows fresh telemetry.
            gov.sample(now_ns);
            var sr: proto2.StatusReply = undefined;
            m.fillStatus(now_ns, gov, countQueueDepth(), &sr);
            sr.seq = h.seq;
            replyV2Status(c.fd, &sr);
        },
        .evict => {
            var r: proto2.Reply = .{ .status = .ok, .seq = h.seq, .model_id = h.model_id };
            if (h.model_id == proto2.evict_all) {
                if (m.activeModelCount() > 0) log("evicted all models on request", .{});
                m.evictAll();
                for (&clients) |*cl| {
                    if (cl.fd >= 0 and cl.model_id != 0) cl.model_id = 0;
                }
                last_v1_model_id = 0;
            } else {
                if (!m.evictModel(h.model_id)) {
                    r.status = .no_model;
                } else {
                    log("evicted model slot {d} on request", .{h.model_id});
                    for (&clients) |*cl| {
                        if (cl.fd >= 0 and cl.model_id == h.model_id) cl.model_id = 0;
                    }
                    if (last_v1_model_id == h.model_id) last_v1_model_id = 0;
                }
            }
            r.active_models = m.activeModelCount();
            r.pinned_bytes_total = m.totalPinnedBytes();
            replyV2(c.fd, &r, &.{});
        },
        _ => {
            const r: proto2.Reply = .{ .status = .bad_request, .seq = h.seq };
            replyV2(c.fd, &r, &.{});
        },
    }
}

/// Refreshes the governor (at most every 2 s) and hands its memory view to the
/// manager, which decides per load whether a P0 model streams or stays resident.
fn syncMemory(m: *model.Manager, gov: *governor.Governor, now_ns: u64) void {
    _ = gov.pollIfDue(now_ns);
    m.mem = .{ .available_bytes = gov.telemetry.mem_available_bytes, .pressure = gov.policy.mem_pressure };
}

fn serveClientMessage(m: *model.Manager, gov: *governor.Governor, c: *ClientConn) bool {
    var passed_fd: linux.fd_t = -1;
    const n = recvReq(c.fd, &passed_fd) orelse return false;
    const now_ns = now();
    if (n < 4) {
        if (passed_fd >= 0) _ = linux.close(passed_fd);
        const r: proto.Reply = .{ .status = .bad_request };
        replyV1(c.fd, &r, -1);
        return true;
    }
    syncMemory(m, gov, now_ns);
    const magic = std.mem.readInt(u32, req_buf[0..4], .little);
    if (magic == proto2.magic_v2) {
        handleV2(m, gov, c, n, passed_fd, now_ns);
    } else if (magic == proto.magic) {
        if (passed_fd >= 0) _ = linux.close(passed_fd);
        handleV1(m, c, n, now_ns);
    } else {
        if (passed_fd >= 0) _ = linux.close(passed_fd);
        const r: proto.Reply = .{ .status = .bad_request };
        replyV1(c.fd, &r, -1);
    }
    return true;
}

/// Picks the highest-priority runnable job (lowest Priority enum, FIFO tie-break).
fn pickNextJob() ?*ClientConn {
    var best: ?*ClientConn = null;
    for (&clients) |*c| {
        if (c.fd < 0 or !c.job.active) continue;
        if (best) |b| {
            const cp = @intFromEnum(c.job.priority);
            const bp = @intFromEnum(b.job.priority);
            if (cp < bp or (cp == bp and c.job.enqueued_ns < b.job.enqueued_ns)) {
                best = c;
            }
        } else {
            best = c;
        }
    }
    return best;
}

fn finishJob(m: *const model.Manager, c: *ClientConn, status: proto2.Status) void {
    const j = &c.job;
    if (j.is_v2) {
        const r: proto2.Reply = .{
            .status = status,
            .seq = j.seq,
            .model_id = j.model_id,
            .active_models = m.activeModelCount(),
            .queue_depth = countQueueDepth() -| 1,
            .engine_ns = j.engine_ns,
            .queue_wait_ns = j.first_wait_ns,
            .pinned_bytes_total = m.totalPinnedBytes(),
        };
        replyV2(c.fd, &r, &.{});
    } else {
        const r: proto.Reply = .{
            .status = model.v2ToV1Status(status),
            .ns = j.engine_ns,
        };
        replyV1(c.fd, &r, -1);
    }
    j.active = false;
}

fn stepScheduler(m: *model.Manager, gov: *const governor.Governor) void {
    const c = pickNextJob() orelse return;
    const j = &c.job;
    const t0 = now();

    if (j.deadline_ns != 0 and t0 > j.deadline_ns) {
        finishJob(m, c, .timeout);
        return;
    }
    if (j.priority == .background and gov.policy.p3_paused) {
        finishJob(m, c, .thermal_throttled);
        return;
    }
    const slot = m.findById(j.model_id) orelse {
        finishJob(m, c, .no_model);
        return;
    };
    const io: *const model.IoSet = if (j.is_v2) &c.io else &slot.v1_io;

    if (!j.started) {
        j.first_wait_ns = t0 - j.enqueued_ns;
        j.started = true;
    }

    var quantum = j.priority.quantum();
    if (j.yield_after_4 and quantum > 4) quantum = 4;
    // When multiple clients are connected, slice P3 background work to 1 step
    // (~0.11-0.28 ms) so P0 realtime preempts at single-step boundary (<=0.3 ms).
    if (j.priority == .background and countConnected() > 1) quantum = 1;

    const rem = j.n_steps - j.next_step;
    const take: u16 = @min(rem, quantum);
    const st = m.runSteps(
        j.model_id,
        io,
        j.steps[j.next_step .. j.next_step + take],
        j.slab_group,
        t0,
    );
    const t1 = now();
    j.engine_ns += t1 - t0;

    if (st != .ok) {
        finishJob(m, c, st);
        return;
    }
    j.next_step += take;
    if (j.next_step >= j.n_steps) {
        finishJob(m, c, .ok);
    }
}

/// The idle TTLs the governor's policy sets now. An explicit --idle-s (a test's
/// short value) is taken as given: no halving on battery or heat.
fn idleTtl(gov: *const governor.Governor, idle_ns: u64, explicit_idle_override: bool) model.Ttl {
    return .{
        .base_ns = idle_ns,
        .p0_halved = gov.policy.p0_halved and !explicit_idle_override,
        .tier_halved = gov.policy.tier_halved and !explicit_idle_override,
    };
}

pub fn serve(m: *model.Manager, listener: linux.fd_t, idle_ns: u64, explicit_idle_override: bool) noreturn {
    m.startPrefetcher();
    var gov = governor.Governor.init();
    var fds: [1 + max_clients]linux.pollfd = undefined;
    fds[0] = .{ .fd = listener, .events = linux.POLL.IN, .revents = 0 };
    for (&clients) |*c| c.* = .{};

    while (true) {
        for (&clients, 0..) |*c, i| {
            // Do not read another message from a client while its previous Run is still queued.
            fds[1 + i] = .{
                .fd = if (c.fd >= 0 and !c.job.active) c.fd else -1,
                .events = linux.POLL.IN,
                .revents = 0,
            };
        }

        const t_now = now();
        const queued = countQueueDepth();
        const active_models = m.activeModelCount();
        const ttl = idleTtl(&gov, idle_ns, explicit_idle_override);

        var timeout: i32 = -1;
        if (queued > 0) {
            timeout = 0;
        } else if (active_models > 0) {
            // Zero wakeups when idle; every 2 s (or sooner for idle TTL) while models are resident.
            timeout = @intCast(governor.poll_interval_ns / std.time.ns_per_ms);
            if (m.nextIdleDeadlineMs(t_now, ttl)) |dl| {
                timeout = @min(timeout, dl);
            }
        }

        const rc = linux.poll(&fds, fds.len, timeout);
        if (linux.errno(rc) != .SUCCESS) continue;

        if (fds[0].revents & linux.POLL.IN != 0) {
            const c = linux.accept4(listener, null, null, linux.SOCK.CLOEXEC);
            if (linux.errno(c) == .SUCCESS) {
                const cfd: linux.fd_t = @intCast(c);
                if (!verifyPeerUid(cfd)) {
                    log("rejected peer with non-matching UID", .{});
                    _ = linux.close(cfd);
                } else {
                    for (&clients) |*cl| {
                        if (cl.fd == -1) {
                            cl.* = .{ .fd = cfd };
                            break;
                        }
                    } else _ = linux.close(cfd);
                }
            }
        }

        for (&clients, 0..) |*c, i| {
            if (c.fd == -1 or fds[1 + i].revents == 0) continue;
            const alive = (fds[1 + i].revents & linux.POLL.IN != 0) and serveClientMessage(m, &gov, c);
            if (!alive) {
                c.reset(m, now());
            }
        }

        // Governor & idle eviction (only runs while models are resident).
        if (m.activeModelCount() > 0) {
            const t_gov = now();
            // Client messages also poll the governor, so act on the latest
            // policy rather than only on a fresh sample here.
            syncMemory(m, &gov, t_gov);
            if (gov.policy.mem_pressure) {
                const n_ev = m.evictUnderPressure();
                if (n_ev > 0) {
                    log("evicted {d} idle model(s) under memory pressure (MemAvail {d} MiB, PSI full {d}.{d:0>2}%)", .{
                        n_ev,
                        gov.telemetry.mem_available_bytes >> 20,
                        gov.telemetry.psi_full_avg10_pct100 / 100,
                        gov.telemetry.psi_full_avg10_pct100 % 100,
                    });
                }
            }
            while (m.evictOneIdle(t_gov, idleTtl(&gov, idle_ns, explicit_idle_override))) |e| {
                // The TTL that applied, not the base: P1-P3 halve when hot, P0 on battery.
                if (e.ttl_ns % std.time.ns_per_s == 0) {
                    log("unloaded after {d} s idle (P{d})", .{ e.ttl_ns / std.time.ns_per_s, @intFromEnum(e.priority) });
                } else {
                    log("unloaded after {d} ms idle (P{d})", .{ e.ttl_ns / std.time.ns_per_ms, @intFromEnum(e.priority) });
                }
            }
        }

        // Execute one priority-scheduled quantum.
        stepScheduler(m, &gov);
    }
}

/// The process's open fds below 256, as a set.
fn openFds() std.StaticBitSet(256) {
    var s = std.StaticBitSet(256).empty;
    for (0..256) |i| {
        if (linux.errno(linux.fcntl(@intCast(i), linux.F.GETFD, 0)) == .SUCCESS) s.set(i);
    }
    return s;
}

test "an fd sent either way over the socket is held where the protocol says and nowhere else" {
    // The model is which files each side should hold after every message. A
    // file's size tells which one an fd is. Replay a failure with
    // `bazel test --test_arg=--seed=N //projects/ane-d:ane_d_test`.
    const seed: u64 = std.testing.random_seed;
    var prng = std.Random.DefaultPrng.init(seed);
    const r = prng.random();
    errdefer std.debug.print("fd passing property failed, seed {d}\n", .{seed});

    const max = proto2.max_bufs_per_client;
    const before = openFds();
    var files: [max]linux.fd_t = undefined;
    for (&files, 1..) |*f, size| {
        const rc = linux.memfd_create("ane-d-test", linux.MFD.CLOEXEC);
        try std.testing.expectEqual(.SUCCESS, linux.errno(rc));
        f.* = @intCast(rc);
        try std.testing.expectEqual(.SUCCESS, linux.errno(linux.ftruncate(f.*, @intCast(size))));
    }
    var filled: u32 = 0;
    var replaced: u32 = 0;
    var unwanted: u32 = 0;
    var surplus: u32 = 0;
    var bare: u32 = 0;
    for (0..200) |_| {
        var pair: [2]i32 = undefined;
        try std.testing.expectEqual(.SUCCESS, linux.errno(linux.socketpair(linux.AF.UNIX, linux.SOCK.SEQPACKET | linux.SOCK.CLOEXEC, 0, &pair)));
        var client: Client = .{ .fd = pair[1] };
        const idle = openFds();
        var held: [max]usize = undefined;
        var n_held: usize = 0;
        for (0..r.uintAtMost(u8, 12)) |_| {
            var sent: [max]linux.fd_t = undefined;
            var which: [max]usize = undefined;
            const k: usize = switch (r.uintLessThan(u8, 4)) {
                0 => 0,
                1 => max,
                else => r.intRangeAtMost(usize, 1, max),
            };
            for (sent[0..k], which[0..k]) |*f, *w| {
                w.* = r.uintLessThan(usize, max);
                f.* = files[w.*];
            }
            if (r.boolean()) { // The daemon answers a load, or a call that passes no fds.
                const wanted = r.boolean();
                replyV2(pair[0], &.{ .status = if (r.boolean()) .ok else .device }, sent[0..k]);
                var rep: proto2.Reply = undefined;
                var req = std.mem.zeroes(proto2.RegisterModel);
                (if (wanted) client.registerModelV2(&req, &rep) else client.releaseModelV2(0, &rep)) catch |e|
                    try std.testing.expectEqual(error.Refused, e);
                var passed: linux.fd_t = undefined;
                try std.testing.expect(recvReq(pair[0], &passed) != null);
                try std.testing.expectEqual(-1, passed);
                if (wanted and k > 0) {
                    if (n_held > 0) replaced += 1;
                    if (k == max) filled += 1;
                    held = which;
                    n_held = k;
                } else if (k > 0) unwanted += 1;
            } else { // A client sends the daemon a request, with more fds than it may.
                const len = if (r.boolean()) r.intRangeAtMost(usize, 1, 64) else 0;
                const bytes: [64]u8 = @splat(0);
                sendBytesWithFds(pair[1], bytes[0..len], sent[0..k]);
                var passed: linux.fd_t = undefined;
                const got = recvReq(pair[0], &passed);
                try std.testing.expectEqual(if (len == 0) null else len, got);
                if (len > 0 and k > 0) {
                    try std.testing.expectEqual(which[0] + 1, linux.lseek(passed, 0, linux.SEEK.END));
                    _ = linux.close(passed);
                    if (k > 1) surplus += 1;
                } else {
                    try std.testing.expectEqual(-1, passed);
                    if (k > 0) bare += 1;
                }
            }
            var expected = idle;
            for (client.buf_fds[0..client.n_buf_fds], 0..) |f, i| {
                try std.testing.expectEqual(held[i] + 1, linux.lseek(f, 0, linux.SEEK.END));
                expected.set(@intCast(f));
            }
            try std.testing.expectEqual(n_held, client.n_buf_fds);
            try std.testing.expectEqual(expected, openFds());
        }
        client.close();
        _ = linux.close(pair[0]);
    }
    for (files) |f| _ = linux.close(f);
    try std.testing.expectEqual(before, openFds());
    try std.testing.expect(filled > 0 and replaced > 0 and unwanted > 0 and surplus > 0 and bare > 0);
}
