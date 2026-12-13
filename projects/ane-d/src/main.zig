//! ane-d: a small inference daemon for the Apple M1 Neural Engine.
//!
//!   ane-d serve [--socket PATH] [--idle-s N] [--device PATH]
//!   ane-d probe [--device PATH | --socket PATH [--keep]]
//!   ane-d status [--socket PATH]
//!
//! `serve` holds the engine for clients (proto.zig). `probe` checks the
//! engine end to end: it loads a random matrix of every template shape,
//! runs it and compares with the CPU, in process or, with --socket,
//! through a running ane-d as any client would.
const std = @import("std");
const linux = std.os.linux;
const drm = @import("drm.zig");
const pack = @import("pack.zig");
const proto = @import("proto.zig");
const template = @import("template.zig");
const server = @import("server.zig");
const Model = @import("model.zig");
const Client = @import("client.zig");

test {
    _ = drm;
    _ = pack;
    _ = proto;
    _ = template;
    _ = server;
    _ = Model;
    _ = Client;
}

const usage =
    \\usage: ane-d serve [--socket PATH] [--idle-s N] [--device PATH]
    \\       ane-d probe [--device PATH | --socket PATH [--keep]]
    \\       ane-d status [--socket PATH]
    \\
;

var model: Model = undefined;
var path_buf: [108]u8 = undefined;

fn out(comptime fmt: []const u8, args: anytype) void {
    var buf: [512]u8 = undefined;
    const s = std.fmt.bufPrint(&buf, fmt, args) catch return;
    _ = linux.write(1, s.ptr, s.len);
}

fn fail(comptime fmt: []const u8, args: anytype) noreturn {
    server.log(fmt, args);
    std.c._exit(1);
}

pub fn socketPath() [:0]const u8 {
    if (std.c.getenv("ANE_D_SOCKET")) |p| return std.mem.span(p);
    const dir = if (std.c.getenv("XDG_RUNTIME_DIR")) |d| std.mem.span(d) else "/tmp";
    const s = std.fmt.bufPrint(&path_buf, "{s}/ane-d.sock\x00", .{dir}) catch return "/tmp/ane-d.sock";
    return s[0 .. s.len - 1 :0];
}

pub fn main(init: std.process.Init.Minimal) !void {
    var args = init.args.iterate();
    _ = args.next();
    const cmd = args.next() orelse {
        _ = linux.write(2, usage, usage.len);
        std.c._exit(2);
    };
    var device: [*:0]const u8 = "/dev/accel/accel0";
    var socket: [:0]const u8 = socketPath();
    // A reload costs about 0.3 s and 1 CPU-s (the GGUF in the page cache),
    // and eko uses the CPU only when the key is released before it is done.
    var idle_s: u64 = 60;
    var socket_given = false;
    var keep = false;
    while (args.next()) |a| {
        if (std.mem.eql(u8, a, "--device")) {
            device = (args.next() orelse fail("--device needs a path", .{})).ptr;
        } else if (std.mem.eql(u8, a, "--socket")) {
            socket = args.next() orelse fail("--socket needs a path", .{});
            socket_given = true;
        } else if (std.mem.eql(u8, a, "--keep")) {
            keep = true;
        } else if (std.mem.eql(u8, a, "--idle-s")) {
            idle_s = std.fmt.parseInt(u64, args.next() orelse "", 10) catch fail("--idle-s needs seconds", .{});
        } else fail("unknown argument {s}", .{a});
    }
    if (std.mem.eql(u8, cmd, "status")) {
        var c = Client.connect(socket) catch fail("no ane-d at {s}", .{socket});
        var r: proto.Reply = .{ .status = .ok };
        c.simple(.status, &r) catch {};
        if (r.status == .ok) {
            out("resident: {d} matrices, {d} buffers, {d} MiB\n", .{ r.n_mats, r.n_bufs, r.resident_bytes >> 20 });
        } else out("no model resident\n", .{});
        std.c._exit(0);
    }
    if (std.mem.eql(u8, cmd, "probe") and socket_given) {
        client = Client.connect(socket) catch fail("no ane-d at {s}", .{socket});
        keep_model = keep;
        std.c._exit(probe());
    }
    const dev = drm.Device.open(device) catch |e| fail("{s}: {t}", .{ device, e });
    model = Model.init(dev);
    if (std.mem.eql(u8, cmd, "serve")) {
        const l = server.listen(socket) catch |e| fail("{s}: {t}", .{ socket, e });
        server.log("serving {s}, idle unload after {d} s", .{ socket, idle_s });
        server.serve(&model, l, idle_s * std.time.ns_per_s);
    } else if (std.mem.eql(u8, cmd, "probe")) {
        std.c._exit(probe());
    } else {
        _ = linux.write(2, usage, usage.len);
        std.c._exit(2);
    }
}

// --- probe -----------------------------------------------------------------

const max_k = 2048;
const max_n = 2048;
var weights: [template.all.len][max_n * max_k]f16 = undefined;
var load_req: proto.Load = undefined;
var client: ?Client = null;
var keep_model = false;

fn doLoad(req: *const proto.Load, r: *proto.Reply) proto.Status {
    if (client) |*c| {
        c.load(req, r) catch return if (r.magic == proto.magic) r.status else .device;
        return .ok;
    }
    r.status = model.load(req);
    if (r.status == .ok) model.fill(r);
    return r.status;
}

fn doRun(req: *const proto.Run) proto.Status {
    var r: proto.Reply = .{ .status = .ok };
    if (client) |*c| {
        c.run(req, &r) catch return if (r.magic == proto.magic) r.status else .device;
        return .ok;
    }
    return model.run(req);
}

fn mapBuf(b: proto.Buf) []align(drm.page) u8 {
    const fd = if (client) |c| c.dev_fd else model.dev.fd;
    const rc = linux.mmap(null, b.bytes, .{ .READ = true, .WRITE = true }, .{ .TYPE = .SHARED }, fd, @intCast(b.offset));
    if (linux.errno(rc) != .SUCCESS) fail("mmap of a buffer failed", .{});
    const p: [*]align(drm.page) u8 = @ptrFromInt(rc);
    return p[0..b.bytes];
}

/// Loads one matrix per template through the same path clients use (a
/// file: here a memfd), runs each on random input and checks 16 rows
/// against an f64 reference. Exit 0 when every relative error is within
/// fp16's rounding.
fn probe() u8 {
    var rng = std.Random.DefaultPrng.init(0x5eed);
    const r = rng.random();
    // A real file, since a daemon cannot open this process's fds.
    var tmp_buf: [64]u8 = undefined;
    const tmp = std.fmt.bufPrint(&tmp_buf, "/tmp/ane-d-probe-{d}.bin\x00", .{linux.getpid()}) catch unreachable;
    const tmp_z: [*:0]const u8 = @ptrCast(tmp.ptr);
    const frc = linux.open(tmp_z, .{ .ACCMODE = .RDWR, .CREAT = true, .TRUNC = true, .CLOEXEC = true }, 0o600);
    if (linux.errno(frc) != .SUCCESS) fail("cannot write {s}", .{tmp});
    const mfd: linux.fd_t = @intCast(frc);
    defer {
        _ = linux.close(mfd);
        _ = linux.unlink(tmp_z);
    }
    load_req = std.mem.zeroes(proto.Load);
    load_req.header = .{ .op = .load };
    _ = std.fmt.bufPrint(&load_req.key, "probe {d}", .{linux.getpid()}) catch unreachable;
    var offset: u64 = 0;
    for (template.all, 0..) |t, i| {
        const w = weights[i][0 .. @as(usize, t.n) * t.k];
        for (w) |*v| v.* = @floatCast((r.float(f32) - 0.5) * 0.1);
        const bytes = std.mem.sliceAsBytes(w);
        _ = linux.pwrite(mfd, bytes.ptr, bytes.len, @intCast(offset));
        load_req.mats[i] = .{ .offset = offset, .row_bytes = @as(u64, t.k) * 2, .kind = @intFromEnum(pack.Kind.f16), .shape = @intCast(i), .col0 = 0 };
        offset += bytes.len;
    }
    load_req.n_mats = template.all.len;
    load_req.n_bufs = 2;
    load_req.buf_bytes[0] = template.rows * max_k * 2;
    load_req.buf_bytes[1] = template.rows * max_n * 2;
    @memcpy(load_req.path[0..tmp.len], tmp);
    const t0 = server.now();
    var reply: proto.Reply = .{ .status = .ok };
    const st = doLoad(&load_req, &reply);
    if (st != .ok) fail("probe load: {t}", .{st});
    out("loaded {d} programs, {d} MiB, in {d} ms{s}\n", .{ reply.n_mats, reply.resident_bytes >> 20, (server.now() - t0) / std.time.ns_per_ms, if (client != null) " (through the socket)" else "" });
    const xin: []f16 = @alignCast(std.mem.bytesAsSlice(f16, mapBuf(reply.bufs[0])));
    const yout: []f16 = @alignCast(std.mem.bytesAsSlice(f16, mapBuf(reply.bufs[1])));
    var worst: f64 = 0;
    for (template.all, 0..) |t, i| {
        for (xin[0 .. template.rows * t.k]) |*v| v.* = @floatCast(r.float(f32) * 2 - 1);
        var req: proto.Run = std.mem.zeroes(proto.Run);
        req.header = .{ .op = .run };
        req.n_steps = 1;
        req.steps[0] = .{ .mat = @intCast(i), .in = 0, .out = 1 };
        var best: u64 = std.math.maxInt(u64);
        for (0..50) |_| {
            const s0 = server.now();
            const rs = doRun(&req);
            if (rs != .ok) fail("probe run: {t}", .{rs});
            best = @min(best, server.now() - s0);
        }
        var num: f64 = 0;
        var den: f64 = 0;
        var row: usize = 0;
        while (row < template.rows) : (row += 17) {
            for (0..t.n) |col| {
                var acc: f64 = 0;
                for (0..t.k) |kk| acc += @as(f64, xin[row * t.k + kk]) * @as(f64, weights[i][col * t.k + kk]);
                const got: f64 = yout[row * t.n + col];
                num += (got - acc) * (got - acc);
                den += acc * acc;
            }
        }
        const rel = @sqrt(num / den);
        worst = @max(worst, rel);
        const macs = @as(f64, template.rows) * @as(f64, @floatFromInt(t.k)) * @as(f64, @floatFromInt(t.n));
        out("m256 k{d} n{d}: {d:.1} us, {d:.2} TMAC/s, rel err {e:.2}\n", .{ t.k, t.n, @as(f64, @floatFromInt(best)) / 1e3, macs / @as(f64, @floatFromInt(best)) / 1e3, rel });
    }
    if (client) |*c| {
        var r2: proto.Reply = .{ .status = .ok };
        if (!keep_model) c.simple(.unload, &r2) catch {};
    } else model.unload();
    // fp16 output rounding alone gives ~2e-4; 1e-3 leaves room, not error.
    if (worst > 1e-3) {
        out("FAIL: relative error {e:.2} above 1e-3\n", .{worst});
        return 1;
    }
    out("ok\n", .{});
    return 0;
}
