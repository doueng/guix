//! eko's client of ane-d, the Neural Engine daemon
//! (/home/engstrand/projects/ane-d, README "Protocol"): the encoder's
//! linears run there when it is up, on the NEON kernels otherwise.
//!
//! At load eko names the GGUF it maps and where each weight matrix lives
//! in it; ane-d packs them into engine programs once and keeps them until
//! it has been idle a while, so a dictation after another finds them
//! resident. The load reply passes ane-d's device fd and the offsets of
//! eko's I/O buffers: eko maps them and writes inputs and reads outputs in
//! the memory the engine itself reads and writes. A run is one message
//! listing up to 64 matmuls.
//!
//! The records below are copies of ane-d's src/proto.zig (protocol ANE1).
const std = @import("std");
const linux = std.os.linux;
const assert = std.debug.assert;

pub const magic: u32 = 0x31454e41; // "ANE1"
pub const max_mats = 512;
const max_bufs = 16;
const max_steps = 64;

/// Every program takes 256 input rows (fewer are padding).
pub const rows = 256;

pub const Kind = enum(u32) { f16 = 0, q8_0 = 1 };
/// (K, N) of a program: y[256, N] = x[256, K] W^T.
pub const Shape = enum(u32) { k1024_n1024 = 0, k1024_n2048 = 1, k2048_n1024 = 2, k2048_n2048 = 3 };

const Op = enum(u32) { load = 1, run = 2, status = 3, unload = 4 };
const Status = enum(i32) { ok = 0, _ };

pub const Mat = extern struct {
    offset: u64,
    row_bytes: u64,
    kind: Kind,
    shape: Shape,
    col0: u32,
    pad: u32 = 0,
};

const Header = extern struct { magic: u32 = magic, op: Op };

const Load = extern struct {
    header: Header = .{ .op = .load },
    key: [32]u8,
    path: [256]u8,
    n_mats: u32,
    n_bufs: u32,
    buf_bytes: [max_bufs]u64,
    mats: [max_mats]Mat,
};

pub const Step = extern struct { mat: u16, in: u16, out: u16, pad: u16 = 0 };

const Run = extern struct {
    header: Header = .{ .op = .run },
    n_steps: u32,
    pad: u32 = 0,
    steps: [max_steps]Step,
};

const Reply = extern struct {
    magic: u32,
    status: Status,
    ns: u64,
    n_mats: u32,
    n_bufs: u32,
    resident_bytes: u64,
    bufs: [max_bufs]extern struct { offset: u64, bytes: u64 },
};

comptime {
    assert(@sizeOf(Mat) == 32);
    assert(@sizeOf(Reply) == 32 + 16 * 16);
}

/// eko's I/O buffers: one input per K, outputs per N.
pub const Buf = enum(u16) { x1024, x2048, o0, o1, o2, u0, u1 };
const buf_bytes = [_]u64{ rows * 1024 * 2, rows * 2048 * 2, rows * 1024 * 2, rows * 1024 * 2, rows * 1024 * 2, rows * 2048 * 2, rows * 2048 * 2 };

pub fn inBuf(k: usize) Buf {
    return if (k == 1024) .x1024 else .x2048;
}

var sock: linux.fd_t = -1;
var dev_fd: linux.fd_t = -1;
var pending = false;
var maps: [buf_bytes.len][]align(16384) u8 = undefined;
var on = false;
var load_req: Load = undefined;
var run_req: Run = undefined;
var path_buf: [108]u8 = undefined;
/// How long ane-d took to make the model resident (0 when it already was).
pub var load_ns: u64 = 0;

pub fn active() bool {
    return on;
}

/// Stops using ane-d for the rest of this process.
pub fn disable() void {
    on = false;
}

fn socketPath() [*:0]const u8 {
    if (std.c.getenv("ANE_D_SOCKET")) |p| return p;
    const dir = if (std.c.getenv("XDG_RUNTIME_DIR")) |d| std.mem.span(d) else "/tmp";
    const s = std.fmt.bufPrint(&path_buf, "{s}/ane-d.sock\x00", .{dir}) catch return "/tmp/ane-d.sock";
    return @ptrCast(s.ptr);
}

/// Asks ane-d to load `mats` from the file at `path` (size `file_bytes`)
/// without waiting for it; `ready` collects the answer. False when there
/// is no ane-d, or EKO_ANE=0.
pub fn begin(path: [*:0]const u8, file_bytes: u64, mats: []const Mat) bool {
    if (std.c.getenv("EKO_ANE")) |v| if (v[0] == '0') return false;
    const rc = linux.socket(linux.AF.UNIX, linux.SOCK.SEQPACKET | linux.SOCK.CLOEXEC, 0);
    if (linux.errno(rc) != .SUCCESS) return false;
    sock = @intCast(rc);
    var a: linux.sockaddr.un = .{ .family = linux.AF.UNIX, .path = @splat(0) };
    const sp = std.mem.span(socketPath());
    if (sp.len >= a.path.len) return fail();
    @memcpy(a.path[0..sp.len], sp);
    if (linux.errno(linux.connect(sock, &a, @sizeOf(linux.sockaddr.un))) != .SUCCESS) return fail();
    // A daemon that hangs fails a run after 10 s, and the CPU takes over.
    const tv: linux.timeval = .{ .sec = 10, .usec = 0 };
    _ = linux.setsockopt(sock, linux.SOL.SOCKET, linux.SO.RCVTIMEO, @ptrCast(&tv), @sizeOf(linux.timeval));

    assert(mats.len <= max_mats);
    load_req = std.mem.zeroes(Load);
    load_req.header = .{ .op = .load };
    const p = std.mem.span(path);
    if (p.len >= load_req.path.len) return fail();
    @memcpy(load_req.path[0..p.len], p);
    // The key: eko's matrix layout, the file and its size.
    var h = std.hash.Wyhash.init(1);
    h.update(p);
    h.update(std.mem.asBytes(&file_bytes));
    h.update(std.mem.sliceAsBytes(mats));
    _ = std.fmt.bufPrint(&load_req.key, "eko1 {x:0>16}", .{h.final()}) catch unreachable;
    load_req.n_mats = @intCast(mats.len);
    @memcpy(load_req.mats[0..mats.len], mats);
    load_req.n_bufs = buf_bytes.len;
    @memcpy(load_req.buf_bytes[0..buf_bytes.len], &buf_bytes);
    const n = @offsetOf(Load, "mats") + mats.len * @sizeOf(Mat);
    if (linux.errno(linux.sendto(sock, @ptrCast(&load_req), n, linux.MSG.NOSIGNAL, null, 0)) != .SUCCESS) return fail();
    pending = true;
    return true;
}

fn fail() bool {
    if (sock >= 0) _ = linux.close(sock);
    sock = -1;
    pending = false;
    on = false;
    return false;
}

/// Waits up to `timeout_ms` (-1: as long as it takes) for the load begun
/// by `begin`, then maps the buffers. True when the engine is ready.
pub fn ready(timeout_ms: i32) bool {
    if (on) return true;
    if (!pending) return false;
    var fds = [_]linux.pollfd{.{ .fd = sock, .events = linux.POLL.IN, .revents = 0 }};
    if (linux.poll(&fds, 1, timeout_ms) != 1) return false; // still loading: CPU this time
    pending = false;
    var r: Reply = undefined;
    if (!recv(&r)) return fail();
    load_ns = r.ns;
    if (dev_fd < 0 or r.n_bufs != buf_bytes.len) return fail();
    for (&maps, 0..) |*m, i| {
        if (r.bufs[i].bytes < buf_bytes[i]) return fail();
        const rc = linux.mmap(null, r.bufs[i].bytes, .{ .READ = true, .WRITE = true }, .{ .TYPE = .SHARED }, dev_fd, @intCast(r.bufs[i].offset));
        if (linux.errno(rc) != .SUCCESS) return fail();
        m.* = @as([*]align(16384) u8, @ptrFromInt(rc))[0..r.bufs[i].bytes];
    }
    on = true;
    return true;
}

fn recv(r: *Reply) bool {
    var iov = [_]std.posix.iovec{.{ .base = @ptrCast(r), .len = @sizeOf(Reply) }};
    const Cmsg = extern struct { hdr: linux.cmsghdr, fd: linux.fd_t, pad: u32 = 0 };
    var cmsg: Cmsg = undefined;
    var msg: linux.msghdr = .{ .name = null, .namelen = 0, .iov = &iov, .iovlen = 1, .control = &cmsg, .controllen = @sizeOf(Cmsg), .flags = 0 };
    while (true) {
        const n = linux.recvmsg(sock, &msg, linux.MSG.CMSG_CLOEXEC);
        switch (linux.errno(n)) {
            .SUCCESS => {},
            .INTR => continue,
            else => return false,
        }
        if (n != @sizeOf(Reply) or r.magic != magic) return false;
        break;
    }
    if (msg.controllen >= @sizeOf(linux.cmsghdr) + @sizeOf(linux.fd_t) and cmsg.hdr.type == linux.SCM.RIGHTS) {
        if (dev_fd >= 0) _ = linux.close(dev_fd);
        dev_fd = cmsg.fd;
    }
    return r.status == .ok;
}

pub fn in(b: Buf, k: usize) []f16 {
    return @alignCast(std.mem.bytesAsSlice(f16, maps[@intFromEnum(b)][0 .. rows * k * 2]));
}

pub fn out(b: Buf, n: usize) []const f16 {
    return @alignCast(std.mem.bytesAsSlice(f16, maps[@intFromEnum(b)][0 .. rows * n * 2]));
}

/// Runs the steps in order on the engine; false on any failure.
pub fn run(steps: []const Step) bool {
    assert(on and steps.len <= max_steps);
    run_req.header = .{ .op = .run };
    run_req.n_steps = @intCast(steps.len);
    @memcpy(run_req.steps[0..steps.len], steps);
    const n = @offsetOf(Run, "steps") + steps.len * @sizeOf(Step);
    if (linux.errno(linux.sendto(sock, @ptrCast(&run_req), n, linux.MSG.NOSIGNAL, null, 0)) != .SUCCESS) return false;
    var r: Reply = undefined;
    return recv(&r);
}
