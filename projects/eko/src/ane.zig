const std = @import("std");
const linux = std.os.linux;
const assert = std.debug.assert;

pub const magic_v1: u32 = 0x31454e41;
pub const magic_v2: u32 = 0x32454e41;
pub const max_mats = 512;
const max_mats_v2 = 1024;
const max_bufs = 16;
const max_steps = 64;
const reply_flag_dmabuf_io: u32 = 1 << 0;

pub var rows: usize = 256;
pub const default_rows: usize = 64;

pub const Kind = enum(u32) { f16 = 0, q8_0 = 1 };
pub const Shape = enum(u32) { k1024_n1024 = 0, k1024_n2048 = 1, k2048_n1024 = 2, k2048_n2048 = 3 };

pub const Mat = extern struct {
    offset: u64,
    row_bytes: u64,
    kind: Kind,
    shape: Shape,
    col0: u32,
    pad: u32 = 0,
};

pub const Step = extern struct { mat: u16, in: u16, out: u16, flags: u16 = 0 };

const Priority = enum(u8) { realtime = 0, interactive = 1, foreground = 2, background = 3 };
const Residency = enum(u8) { resident = 0, slab_stream = 1, ephemeral = 2 };
const OpV2 = enum(u16) { register_model = 1, release_model = 2, import_io_buf = 3, run = 4, status = 5, evict = 6 };
const StatusV2 = enum(i32) { ok = 0, bad_request = 1, _ };

const HeaderV2 = extern struct {
    magic: u32 = magic_v2,
    op: OpV2,
    priority: Priority = .realtime,
    flags: u8 = 0,
    seq: u32 = 0,
    model_id: u16 = 0,
    pad: u16 = 0,
};

const MatV2 = extern struct {
    offset: u64,
    row_bytes: u64,
    kind: u8,
    pad0: [3]u8 = .{ 0, 0, 0 },
    shape: u32,
    col0: u32,
    pad1: u32 = 0,
};

const RegisterModelV2 = extern struct {
    header: HeaderV2 = .{ .op = .register_model },
    key: [32]u8,
    path: [256]u8,
    residency: Residency = .slab_stream,
    pad0: [3]u8 = .{ 0, 0, 0 },
    group_size: u16 = 0,
    n_mats: u16 = 0,
    n_bufs: u16 = 0,
    pad1: u16 = 0,
    buf_bytes: [max_bufs]u64 = @splat(0),
    mats: [max_mats_v2]MatV2 = undefined,
};

const RunV2 = extern struct {
    header: HeaderV2 = .{ .op = .run },
    deadline_ms: u32 = 0,
    n_steps: u16 = 0,
    slab_group: u16 = 0,
    steps: [max_steps]Step = undefined,
};

const ReplyV2 = extern struct {
    magic: u32,
    status: StatusV2,
    seq: u32,
    model_id: u16,
    n_bufs: u16,
    reply_flags: u32,
    active_models: u16,
    queue_depth: u16,
    engine_ns: u64,
    queue_wait_ns: u64,
    pinned_bytes_total: u64,
    buf_bytes: [max_bufs]u64,
    buf_offsets: [max_bufs]u64,
};

const OpV1 = enum(u32) { load = 1, run = 2, status = 3, unload = 4 };
const StatusV1 = enum(i32) { ok = 0, _ };
const HeaderV1 = extern struct { magic: u32 = magic_v1, op: OpV1 };

const LoadV1 = extern struct {
    header: HeaderV1 = .{ .op = .load },
    key: [32]u8,
    path: [256]u8,
    n_mats: u32,
    n_bufs: u32,
    buf_bytes: [max_bufs]u64,
    mats: [max_mats]Mat,
};

const RunV1 = extern struct {
    header: HeaderV1 = .{ .op = .run },
    n_steps: u32,
    pad: u32 = 0,
    steps: [max_steps]Step,
};

const ReplyV1 = extern struct {
    magic: u32,
    status: StatusV1,
    ns: u64,
    n_mats: u32,
    n_bufs: u32,
    resident_bytes: u64,
    bufs: [max_bufs]extern struct { offset: u64, bytes: u64 },
};

comptime {
    assert(@sizeOf(Mat) == 32);
    assert(@sizeOf(MatV2) == 32);
    assert(@sizeOf(Step) == 8);
    assert(@sizeOf(ReplyV1) == 32 + 16 * 16);
    assert(@sizeOf(ReplyV2) == 48 + 16 * 16);
}

pub const Buf = enum(u16) { x1024, x2048, o0, o1, o2, u0, u1 };
const buf_cols = [_]u64{ 1024, 2048, 1024, 1024, 1024, 2048, 2048 };
var active_buf_bytes: [buf_cols.len]u64 = undefined;

fn configuredRows() usize {
    if (std.c.getenv("EKO_ANE_ROWS")) |v| {
        const s = std.mem.span(v);
        if (std.mem.eql(u8, s, "256")) return 256;
        if (std.mem.eql(u8, s, "128")) return 128;
        if (std.mem.eql(u8, s, "64")) return 64;
    }
    return default_rows;
}

fn shapeOffsetFor(r: usize) u32 {
    return switch (r) {
        64 => 4,
        128 => 8,
        else => 0,
    };
}

fn fillBufBytes(r: usize, out_bytes: *[buf_cols.len]u64) void {
    for (buf_cols, 0..) |cols, i| out_bytes[i] = @as(u64, r) * cols * 2;
}

fn makeKey(r: usize, hash: u64) [32]u8 {
    var key: [32]u8 = @splat(0);
    const prefix = switch (r) {
        64 => "eko1m64",
        128 => "eko1m128",
        else => "eko1",
    };
    _ = std.fmt.bufPrint(&key, "{s} {x:0>16}", .{ prefix, hash }) catch unreachable;
    return key;
}

pub fn inBuf(k: usize) Buf {
    return if (k == 1024) .x1024 else .x2048;
}

var sock: linux.fd_t = -1;
var buf_fds: [max_bufs]linux.fd_t = @splat(-1);
var n_buf_fds: usize = 0;
var pending = false;
var use_v2 = true;
var model_id: u16 = 0;
var seq: u32 = 1;
var maps: [buf_cols.len][]align(16384) u8 = @splat(&.{});
var model_hash: u64 = 0;
var on = false;
var reg_v2_req: RegisterModelV2 = undefined;
var load_v1_req: LoadV1 = undefined;
var run_v2_req: RunV2 = undefined;
var run_v1_req: RunV1 = undefined;
var path_buf: [108]u8 = undefined;
pub var load_ns: u64 = 0;

pub fn active() bool {
    return on;
}

pub fn isPending() bool {
    return pending or on;
}

pub fn disable() void {
    on = false;
}

fn closeFds() void {
    for (&maps) |*m| {
        if (m.len > 0) _ = linux.munmap(m.ptr, m.len);
        m.* = &.{};
    }
    for (buf_fds[0..n_buf_fds]) |*f| {
        if (f.* >= 0) _ = linux.close(f.*);
        f.* = -1;
    }
    n_buf_fds = 0;
}

pub fn close() void {
    if (on and use_v2 and sock >= 0 and model_id != 0) {
        const h: HeaderV2 = .{ .op = .release_model, .priority = .realtime, .seq = nextSeq(), .model_id = model_id };
        if (linux.errno(linux.sendto(sock, std.mem.asBytes(&h).ptr, @sizeOf(HeaderV2), linux.MSG.NOSIGNAL, null, 0)) == .SUCCESS) {
            var r: ReplyV2 = undefined;
            _ = recvRaw(std.mem.asBytes(&r), false);
        }
    }
    closeFds();
    if (sock >= 0) _ = linux.close(sock);
    sock = -1;
    model_id = 0;
    pending = false;
    on = false;
}

fn nextSeq() u32 {
    const s = seq;
    seq +%= 1;
    return s;
}

fn socketPath() [*:0]const u8 {
    if (std.c.getenv("ANE_D_SOCKET")) |p| return p;
    const dir = if (std.c.getenv("XDG_RUNTIME_DIR")) |d| std.mem.span(d) else "/tmp";
    const s = std.fmt.bufPrint(&path_buf, "{s}/ane-d.sock\x00", .{dir}) catch return "/tmp/ane-d.sock";
    return @ptrCast(s.ptr);
}

fn isDisabled() bool {
    if (std.c.getenv("ANE_DISABLE")) |v| if (v[0] == '1') return true;
    if (std.c.getenv("EKO_ANE")) |v| if (v[0] == '0') return true;
    return false;
}

pub fn begin(path: [*:0]const u8, file_bytes: u64, mtime_ns: i128, mats: []const Mat, group_size: u16) bool {
    if (isDisabled()) return false;
    const rc = linux.socket(linux.AF.UNIX, linux.SOCK.SEQPACKET | linux.SOCK.CLOEXEC, 0);
    if (linux.errno(rc) != .SUCCESS) return false;
    sock = @intCast(rc);
    var a: linux.sockaddr.un = .{ .family = linux.AF.UNIX, .path = @splat(0) };
    const sp = std.mem.span(socketPath());
    if (sp.len >= a.path.len) return fail();
    @memcpy(a.path[0..sp.len], sp);
    if (linux.errno(linux.connect(sock, &a, @sizeOf(linux.sockaddr.un))) != .SUCCESS) return fail();
    const tv: linux.timeval = .{ .sec = 10, .usec = 0 };
    _ = linux.setsockopt(sock, linux.SOL.SOCKET, linux.SO.RCVTIMEO, @ptrCast(&tv), @sizeOf(linux.timeval));

    assert(mats.len <= max_mats);
    const p = std.mem.span(path);
    if (p.len >= reg_v2_req.path.len) return fail();

    var h = std.hash.Wyhash.init(1);
    h.update(p);
    h.update(std.mem.asBytes(&file_bytes));
    h.update(std.mem.asBytes(&mtime_ns));
    h.update(std.mem.sliceAsBytes(mats));
    model_hash = h.final();

    var v1_buf_bytes: [buf_cols.len]u64 = undefined;
    fillBufBytes(256, &v1_buf_bytes);
    load_v1_req = std.mem.zeroes(LoadV1);
    load_v1_req.header = .{ .op = .load };
    load_v1_req.key = makeKey(256, model_hash);
    @memcpy(load_v1_req.path[0..p.len], p);
    load_v1_req.n_mats = @intCast(mats.len);
    @memcpy(load_v1_req.mats[0..mats.len], mats);
    load_v1_req.n_bufs = buf_cols.len;
    @memcpy(load_v1_req.buf_bytes[0..buf_cols.len], &v1_buf_bytes);

    rows = configuredRows();
    fillBufBytes(rows, &active_buf_bytes);
    const shape_off = shapeOffsetFor(rows);
    reg_v2_req = std.mem.zeroes(RegisterModelV2);
    reg_v2_req.header = .{ .op = .register_model, .priority = .realtime, .seq = nextSeq() };
    reg_v2_req.key = makeKey(rows, model_hash);
    @memcpy(reg_v2_req.path[0..p.len], p);
    reg_v2_req.residency = .slab_stream;
    reg_v2_req.group_size = group_size;
    reg_v2_req.n_mats = @intCast(mats.len);
    reg_v2_req.n_bufs = buf_cols.len;
    @memcpy(reg_v2_req.buf_bytes[0..buf_cols.len], &active_buf_bytes);
    for (mats, 0..) |m, i| {
        reg_v2_req.mats[i] = .{
            .offset = m.offset,
            .row_bytes = m.row_bytes,
            .kind = @intCast(@intFromEnum(m.kind)),
            .shape = @intFromEnum(m.shape) + shape_off,
            .col0 = m.col0,
        };
    }

    use_v2 = true;
    const n = @offsetOf(RegisterModelV2, "mats") + mats.len * @sizeOf(MatV2);
    if (linux.errno(linux.sendto(sock, @ptrCast(&reg_v2_req), n, linux.MSG.NOSIGNAL, null, 0)) != .SUCCESS) return fail();
    pending = true;
    return true;
}

fn fail() bool {
    closeFds();
    if (sock >= 0) _ = linux.close(sock);
    sock = -1;
    model_id = 0;
    pending = false;
    on = false;
    return false;
}

fn recvRaw(out_buf: []u8, expect_fds: bool) ?usize {
    var iov = [_]std.posix.iovec{.{ .base = out_buf.ptr, .len = out_buf.len }};
    const CmsgBuf = extern struct {
        hdr: linux.cmsghdr,
        fds: [max_bufs]linux.fd_t = @splat(-1),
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
        const n = linux.recvmsg(sock, &msg, linux.MSG.CMSG_CLOEXEC);
        switch (linux.errno(n)) {
            .SUCCESS => {
                if (msg.controllen >= @sizeOf(linux.cmsghdr) + @sizeOf(linux.fd_t) and
                    cmsg.hdr.level == linux.SOL.SOCKET and cmsg.hdr.type == linux.SCM.RIGHTS)
                {
                    const fd_bytes = cmsg.hdr.len - @sizeOf(linux.cmsghdr);
                    const count = @min(fd_bytes / @sizeOf(linux.fd_t), max_bufs);
                    if (expect_fds) {
                        closeFds();
                        for (0..count) |i| buf_fds[i] = cmsg.fds[i];
                        n_buf_fds = count;
                    } else {
                        for (0..count) |i| _ = linux.close(cmsg.fds[i]);
                    }
                }
                return n;
            },
            .INTR => continue,
            else => return null,
        }
    }
}

pub fn ready(timeout_ms: i32) bool {
    if (on) return true;
    if (!pending) return false;
    var fds = [_]linux.pollfd{.{ .fd = sock, .events = linux.POLL.IN, .revents = 0 }};
    if (linux.poll(&fds, 1, timeout_ms) != 1) return false;
    pending = false;

    var raw: [@max(@sizeOf(ReplyV1), @sizeOf(ReplyV2))]u8 align(8) = undefined;
    const n = recvRaw(&raw, true) orelse return fail();
    if (n < 4) return fail();
    const got_magic = std.mem.readInt(u32, raw[0..4], .little);

    if (got_magic == magic_v2 and n == @sizeOf(ReplyV2)) {
        var r = std.mem.bytesToValue(ReplyV2, raw[0..@sizeOf(ReplyV2)]);
        // Older ane-d daemons only support M=256 shapes (0..3); transparently
        // fall back when a smaller-M registration is rejected with bad_request.
        if (r.status == .bad_request and rows != 256) {
            rows = 256;
            fillBufBytes(256, &active_buf_bytes);
            reg_v2_req.header.seq = nextSeq();
            reg_v2_req.key = makeKey(256, model_hash);
            @memcpy(reg_v2_req.buf_bytes[0..buf_cols.len], &active_buf_bytes);
            for (0..reg_v2_req.n_mats) |i| reg_v2_req.mats[i].shape &= 3;
            const n2 = @offsetOf(RegisterModelV2, "mats") + @as(usize, reg_v2_req.n_mats) * @sizeOf(MatV2);
            if (linux.errno(linux.sendto(sock, @ptrCast(&reg_v2_req), n2, linux.MSG.NOSIGNAL, null, 0)) != .SUCCESS) return fail();
            const nr2 = recvRaw(&raw, true) orelse return fail();
            if (nr2 != @sizeOf(ReplyV2) or std.mem.readInt(u32, raw[0..4], .little) != magic_v2) return fail();
            r = std.mem.bytesToValue(ReplyV2, raw[0..@sizeOf(ReplyV2)]);
        }
        if (r.status != .ok or r.n_bufs != buf_cols.len) return fail();
        load_ns = r.engine_ns;
        model_id = r.model_id;
        const is_dmabuf = (r.reply_flags & reply_flag_dmabuf_io) != 0;
        if (is_dmabuf and n_buf_fds < buf_cols.len) return fail();
        if (!is_dmabuf and n_buf_fds != 1) return fail();
        for (&maps, 0..) |*m, i| {
            if (r.buf_bytes[i] < active_buf_bytes[i]) return fail();
            const fd = buf_fds[if (is_dmabuf) i else 0];
            const off: i64 = if (is_dmabuf) 0 else @intCast(r.buf_offsets[i]);
            const rc = linux.mmap(null, r.buf_bytes[i], .{ .READ = true, .WRITE = true }, .{ .TYPE = .SHARED }, fd, off);
            if (linux.errno(rc) != .SUCCESS) return fail();
            m.* = @as([*]align(16384) u8, @ptrFromInt(rc))[0..r.buf_bytes[i]];
        }
        use_v2 = true;
        on = true;
        return true;
    }

    if (got_magic == magic_v1 and n == @sizeOf(ReplyV1)) {
        rows = 256;
        fillBufBytes(256, &active_buf_bytes);
        const n1 = @offsetOf(LoadV1, "mats") + load_v1_req.n_mats * @sizeOf(Mat);
        if (linux.errno(linux.sendto(sock, @ptrCast(&load_v1_req), n1, linux.MSG.NOSIGNAL, null, 0)) != .SUCCESS) return fail();
        var r1: ReplyV1 = undefined;
        const nr = recvRaw(std.mem.asBytes(&r1), true) orelse return fail();
        if (nr != @sizeOf(ReplyV1) or r1.magic != magic_v1 or r1.status != .ok) return fail();
        load_ns = r1.ns;
        if (n_buf_fds != 1 or r1.n_bufs != buf_cols.len) return fail();
        for (&maps, 0..) |*m, i| {
            if (r1.bufs[i].bytes < active_buf_bytes[i]) return fail();
            const rc = linux.mmap(null, r1.bufs[i].bytes, .{ .READ = true, .WRITE = true }, .{ .TYPE = .SHARED }, buf_fds[0], @intCast(r1.bufs[i].offset));
            if (linux.errno(rc) != .SUCCESS) return fail();
            m.* = @as([*]align(16384) u8, @ptrFromInt(rc))[0..r1.bufs[i].bytes];
        }
        use_v2 = false;
        on = true;
        return true;
    }

    return fail();
}

pub fn in(b: Buf, k: usize) []f16 {
    return @alignCast(std.mem.bytesAsSlice(f16, maps[@intFromEnum(b)][0 .. rows * k * 2]));
}

pub fn out(b: Buf, n: usize) []const f16 {
    return @alignCast(std.mem.bytesAsSlice(f16, maps[@intFromEnum(b)][0 .. rows * n * 2]));
}

pub fn run(steps: []const Step, slab_group: u16) bool {
    assert(on and steps.len <= max_steps);
    if (use_v2) {
        run_v2_req.header = .{ .op = .run, .priority = .realtime, .seq = nextSeq(), .model_id = model_id };
        run_v2_req.deadline_ms = 0;
        run_v2_req.n_steps = @intCast(steps.len);
        run_v2_req.slab_group = slab_group;
        @memcpy(run_v2_req.steps[0..steps.len], steps);
        const n = @offsetOf(RunV2, "steps") + steps.len * @sizeOf(Step);
        if (linux.errno(linux.sendto(sock, @ptrCast(&run_v2_req), n, linux.MSG.NOSIGNAL, null, 0)) != .SUCCESS) return false;
        var r: ReplyV2 = undefined;
        const nr = recvRaw(std.mem.asBytes(&r), false) orelse return false;
        return nr == @sizeOf(ReplyV2) and r.magic == magic_v2 and r.status == .ok;
    }
    run_v1_req.header = .{ .op = .run };
    run_v1_req.n_steps = @intCast(steps.len);
    @memcpy(run_v1_req.steps[0..steps.len], steps);
    const n = @offsetOf(RunV1, "steps") + steps.len * @sizeOf(Step);
    if (linux.errno(linux.sendto(sock, @ptrCast(&run_v1_req), n, linux.MSG.NOSIGNAL, null, 0)) != .SUCCESS) return false;
    var r: ReplyV1 = undefined;
    const nr = recvRaw(std.mem.asBytes(&r), false) orelse return false;
    return nr == @sizeOf(ReplyV1) and r.magic == magic_v1 and r.status == .ok;
}
