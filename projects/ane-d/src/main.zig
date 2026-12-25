//! ane-d: a small multi-client inference daemon for the Apple M1 Neural Engine.
//!
//!   ane-d serve [--socket PATH] [--idle-s N] [--device PATH]
//!               [--slab-stream=true|false] [--max-pinned-mb N] [--resident-cap-mb N]
//!               [--cache-dir PATH | --no-cache]
//!   ane-d probe [--device PATH | --socket PATH [--keep] [--v2] [--slab] [--preempt] [--adaptive]]
//!   ane-d status [--socket PATH]
//!   ane-d evict [--socket PATH] [--model ID]
const std = @import("std");
const linux = std.os.linux;
const cache = @import("cache.zig");
const drm = @import("drm.zig");
const governor = @import("governor.zig");
const model = @import("model.zig");
const pack = @import("pack.zig");
const proto = @import("proto.zig");
const proto2 = @import("proto2.zig");
const template = @import("template.zig");
const server = @import("server.zig");
const Client = @import("client.zig");

test {
    _ = cache;
    _ = drm;
    _ = governor;
    _ = pack;
    _ = proto;
    _ = proto2;
    _ = template;
    _ = server;
    _ = model;
    _ = Client;
}

const usage =
    \\usage: ane-d serve [--socket PATH] [--idle-s N] [--device PATH] [--slab-stream=true|false] [--max-pinned-mb N] [--resident-cap-mb N] [--cache-dir PATH | --no-cache]
    \\       ane-d probe [--device PATH | --socket PATH [--keep] [--v2] [--slab] [--preempt] [--adaptive]]
    \\       ane-d status [--socket PATH]
    \\       ane-d evict [--socket PATH] [--model ID]
    \\
;

var manager: model.Manager = undefined;
var path_buf: [108]u8 = undefined;

fn out(comptime fmt: []const u8, args: anytype) void {
    var buf: [1024]u8 = undefined;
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
    var idle_s: u64 = 60;
    var explicit_idle = false;
    var socket_given = false;
    var keep = false;
    var use_v2 = false;
    var test_slab = false;
    var test_preempt = false;
    var test_adaptive = false;
    var evict_id: u16 = proto2.evict_all;
    var cfg: model.Config = .{};
    var explicit_pinned_cap = false;

    while (args.next()) |a| {
        if (std.mem.eql(u8, a, "--device")) {
            device = (args.next() orelse fail("--device needs a path", .{})).ptr;
        } else if (std.mem.eql(u8, a, "--socket")) {
            socket = args.next() orelse fail("--socket needs a path", .{});
            socket_given = true;
        } else if (std.mem.eql(u8, a, "--keep")) {
            keep = true;
        } else if (std.mem.eql(u8, a, "--v2")) {
            use_v2 = true;
        } else if (std.mem.eql(u8, a, "--slab")) {
            test_slab = true;
            use_v2 = true;
        } else if (std.mem.eql(u8, a, "--adaptive")) {
            test_adaptive = true;
            use_v2 = true;
        } else if (std.mem.eql(u8, a, "--resident-cap-mb")) {
            const mb = std.fmt.parseInt(u64, args.next() orelse "", 10) catch fail("--resident-cap-mb needs MiB", .{});
            cfg.resident_cap_bytes = mb * 1024 * 1024;
        } else if (std.mem.eql(u8, a, "--preempt")) {
            test_preempt = true;
            use_v2 = true;
        } else if (std.mem.eql(u8, a, "--idle-s")) {
            idle_s = std.fmt.parseInt(u64, args.next() orelse "", 10) catch fail("--idle-s needs seconds", .{});
            explicit_idle = true;
        } else if (std.mem.eql(u8, a, "--slab-stream=false") or std.mem.eql(u8, a, "--no-slab-stream")) {
            cfg.slab_stream = false;
        } else if (std.mem.eql(u8, a, "--slab-stream=true") or std.mem.eql(u8, a, "--slab-stream")) {
            cfg.slab_stream = true;
        } else if (std.mem.eql(u8, a, "--max-pinned-mb")) {
            const mb = std.fmt.parseInt(u64, args.next() orelse "", 10) catch fail("--max-pinned-mb needs MiB", .{});
            cfg.max_pinned_bytes = mb * 1024 * 1024;
            explicit_pinned_cap = true;
        } else if (std.mem.eql(u8, a, "--cache-dir")) {
            cfg.cache_dir = args.next() orelse fail("--cache-dir needs a path", .{});
            cfg.cache_enabled = true;
        } else if (std.mem.eql(u8, a, "--no-cache")) {
            cfg.cache_enabled = false;
        } else if (std.mem.eql(u8, a, "--model")) {
            evict_id = std.fmt.parseInt(u16, args.next() orelse "", 10) catch fail("--model needs an id", .{});
        } else fail("unknown argument {s}", .{a});
    }

    // Rollback flag --slab-stream=false lifts default 480 MiB cap unless explicitly set.
    if (!cfg.slab_stream and !explicit_pinned_cap) {
        cfg.max_pinned_bytes = 2048 * 1024 * 1024;
    }

    if (std.mem.eql(u8, cmd, "status")) {
        var c = Client.connect(socket) catch fail("no ane-d at {s}", .{socket});
        defer c.close();
        var sr: proto2.StatusReply = undefined;
        if (c.statusV2(&sr)) |_| {
            var total_mats: u32 = 0;
            for (sr.slots) |s| if (s.active != 0) {
                total_mats += s.n_mats;
            };
            if (sr.n_models > 0) {
                out("resident: {d} matrices, {d} slot(s), {d} MiB / {d} MiB cap\n", .{
                    total_mats,
                    sr.n_models,
                    sr.pinned_bytes_total >> 20,
                    sr.pinned_cap_bytes >> 20,
                });
                for (sr.slots) |s| {
                    if (s.active == 0) continue;
                    const key_len = std.mem.indexOfScalar(u8, &s.key, 0) orelse s.key.len;
                    out("  slot {d}: key=\"{s}\" prio=P{d} mode={s} mats={d} group={d} anep={d} refs={d} idle={d}s pinned={d} MiB\n", .{
                        s.model_id,
                        s.key[0..key_len],
                        @intFromEnum(s.priority),
                        @tagName(s.residency),
                        s.n_mats,
                        s.group_size,
                        s.cached_anep,
                        s.refcount,
                        s.idle_s,
                        s.pinned_bytes >> 20,
                    });
                }
            } else {
                out("no model resident\n", .{});
            }
            out("governor: MemAvail={d} MiB PSI(some={d}.{d:0>2}% full={d}.{d:0>2}%) heatpipe={d}.{d}W batt={d}%{s} p3_paused={d} abi=1.{d}\n", .{
                sr.mem_available_bytes >> 20,
                sr.psi_some_avg10_pct100 / 100,
                sr.psi_some_avg10_pct100 % 100,
                sr.psi_full_avg10_pct100 / 100,
                sr.psi_full_avg10_pct100 % 100,
                sr.heatpipe_mw / 1000,
                (sr.heatpipe_mw % 1000) / 100,
                sr.battery_pct,
                if ((sr.flags & 4) != 0) " (discharging)" else " (AC)",
                @intFromBool((sr.flags & 2) != 0),
                sr.abi_minor,
            });
            std.c._exit(0);
        } else |_| {}
        // Fallback to ANE1 status if talking to an older daemon.
        var r: proto.Reply = .{ .status = .ok };
        c.simple(.status, &r) catch {};
        if (r.status == .ok) {
            out("resident: {d} matrices, {d} buffers, {d} MiB\n", .{ r.n_mats, r.n_bufs, r.resident_bytes >> 20 });
        } else out("no model resident\n", .{});
        std.c._exit(0);
    }

    if (std.mem.eql(u8, cmd, "evict")) {
        var c = Client.connect(socket) catch fail("no ane-d at {s}", .{socket});
        defer c.close();
        var r: proto2.Reply = undefined;
        c.evictV2(evict_id, &r) catch fail("evict failed", .{});
        out("evicted (active={d}, pinned={d} MiB)\n", .{ r.active_models, r.pinned_bytes_total >> 20 });
        std.c._exit(0);
    }

    if (std.mem.eql(u8, cmd, "probe") and socket_given) {
        if (test_adaptive) std.c._exit(probeAdaptive(socket));
        if (test_preempt) std.c._exit(probePreempt(socket));
        if (test_slab) std.c._exit(probeSlab(socket));
        client = Client.connect(socket) catch fail("no ane-d at {s}", .{socket});
        keep_model = keep;
        if (use_v2) std.c._exit(probeV2());
        std.c._exit(probeV1());
    }

    const dev = drm.Device.open(device) catch |e| fail("{s}: {t}", .{ device, e });
    manager = model.Manager.init(dev, cfg);
    if (std.mem.eql(u8, cmd, "serve")) {
        const l = server.listen(socket) catch |e| fail("{s}: {t}", .{ socket, e });
        server.log("serving {s}, idle unload after {d} s, slab_stream={s}, cap={d} MiB, P0 resident cap={d} MiB, abi=1.{d}, client buffers={s}", .{
            socket,
            idle_s,
            if (cfg.slab_stream) "on" else "off",
            cfg.max_pinned_bytes >> 20,
            cfg.resident_cap_bytes >> 20,
            dev.abi_minor,
            if (dev.dmabuf_io) "dma-buf" else "device fd",
        });
        server.serve(&manager, l, idle_s * std.time.ns_per_s, explicit_idle);
    } else if (std.mem.eql(u8, cmd, "probe")) {
        defer manager.deinit();
        manager.startPrefetcher();
        std.c._exit(probeV1());
    } else {
        _ = linux.write(2, usage, usage.len);
        std.c._exit(2);
    }
}

// --- probe -----------------------------------------------------------------

/// A file for a probe's weights, in a directory the daemon loads models from.
fn probePath(buf: []u8, name: []const u8) [:0]const u8 {
    var dir_buf: [proto2.path_bytes]u8 = undefined;
    const dir = if (std.c.getenv("ANE_ALLOW_DIR")) |d|
        std.mem.span(d)
    else if (std.c.getenv("HOME")) |h|
        std.fmt.bufPrint(&dir_buf, "{s}/" ++ model.probe_dir, .{h}) catch fail("$HOME is too long", .{})
    else
        fail("probe needs $HOME or $ANE_ALLOW_DIR", .{});
    if (!cache.ensureDir(dir)) fail("cannot create {s}", .{dir});
    return std.fmt.bufPrintSentinel(buf, "{s}/{s}-{d}.bin", .{ dir, name, linux.getpid() }, 0) catch fail("{s} is too long", .{dir});
}

const max_k = 2048;
const max_n = 2048;
var weights: [template.all.len][max_n * max_k]f16 = undefined;
var single_out: [template.all.len][template.rows * max_n]f16 = undefined;
var load_req: proto.Load = undefined;
var reg_req: proto2.RegisterModel = undefined;
var client: ?Client = null;
var keep_model = false;

fn doLoadV1(req: *const proto.Load, r: *proto.Reply, out_slot: *?*model.ModelSlot) proto.Status {
    if (client) |*c| {
        c.load(req, r) catch return if (r.magic == proto.magic) r.status else .device;
        return .ok;
    }
    var slot: *model.ModelSlot = undefined;
    r.status = manager.loadV1(req, server.now(), &slot);
    if (r.status == .ok) {
        out_slot.* = slot;
        manager.fillV1Reply(slot, r);
    }
    return r.status;
}

fn doRunV1(req: *const proto.Run, slot: ?*model.ModelSlot) proto.Status {
    var r: proto.Reply = .{ .status = .ok };
    if (client) |*c| {
        c.run(req, &r) catch return if (r.magic == proto.magic) r.status else .device;
        return .ok;
    }
    const s = slot orelse return .no_model;
    var steps: [proto2.max_steps]proto2.Step = undefined;
    for (req.steps[0..req.n_steps], 0..) |st, i| steps[i] = .{ .mat = st.mat, .in = st.in, .out = st.out };
    return model.v2ToV1Status(manager.runSteps(s.id, &s.v1_io, steps[0..req.n_steps], 0, server.now()));
}

fn mapBufV1(b: proto.Buf) []align(drm.page) u8 {
    const fd = if (client) |c| c.buf_fds[0] else manager.dev.fd;
    const rc = linux.mmap(null, b.bytes, .{ .READ = true, .WRITE = true }, .{ .TYPE = .SHARED }, fd, @intCast(b.offset));
    if (linux.errno(rc) != .SUCCESS) fail("mmap of a buffer failed", .{});
    const p: [*]align(drm.page) u8 = @ptrFromInt(rc);
    return p[0..b.bytes];
}

fn checkAccuracy(t: *const template.Template, xin: []const f16, w: []const f16, yout: []const f16) f64 {
    var num: f64 = 0;
    var den: f64 = 0;
    var row: usize = 0;
    while (row < template.rows) : (row += 17) {
        for (0..t.n) |col| {
            var acc: f64 = 0;
            for (0..t.k) |kk| acc += @as(f64, xin[row * t.k + kk]) * @as(f64, w[col * t.k + kk]);
            const got: f64 = yout[row * t.n + col];
            num += (got - acc) * (got - acc);
            den += acc * acc;
        }
    }
    return @sqrt(num / den);
}

/// The fastest of 50 Runs of `steps`, in ns.
fn bestRunV1(steps: []const proto.Step, slot: ?*model.ModelSlot) u64 {
    var req: proto.Run = std.mem.zeroes(proto.Run);
    req.header = .{ .op = .run };
    req.n_steps = @intCast(steps.len);
    @memcpy(req.steps[0..steps.len], steps);
    var best: u64 = std.math.maxInt(u64);
    for (0..50) |_| {
        const t0 = server.now();
        const st = doRunV1(&req, slot);
        if (st != .ok) fail("probe run of {d} steps: {t}", .{ steps.len, st });
        best = @min(best, server.now() - t0);
    }
    return best;
}

/// Loads one matrix per template via ANE1, runs each alone and all in one Run
/// on random input, and checks 16 rows against an f64 reference.
fn probeV1() u8 {
    var rng = std.Random.DefaultPrng.init(0x5eed);
    const r = rng.random();
    var tmp_buf: [proto2.path_bytes]u8 = undefined;
    const tmp = probePath(&tmp_buf, "probe");
    const tmp_z: [*:0]const u8 = tmp.ptr;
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
    // One input, and an output for each program so that one Run can hold them all.
    load_req.n_bufs = 1 + template.all.len;
    load_req.buf_bytes[0] = template.rows * max_k * 2;
    for (template.all, 1..) |t, b| load_req.buf_bytes[b] = @as(u64, template.rows) * t.n * 2;
    @memcpy(load_req.path[0..tmp.len], tmp);
    const t0 = server.now();
    var reply: proto.Reply = .{ .status = .ok };
    var slot: ?*model.ModelSlot = null;
    const st = doLoadV1(&load_req, &reply, &slot);
    if (st != .ok) fail("probe load: {t}", .{st});
    out("loaded {d} programs, {d} MiB, in {d} ms{s}\n", .{ reply.n_mats, reply.resident_bytes >> 20, (server.now() - t0) / std.time.ns_per_ms, if (client != null) " (through the socket)" else "" });
    const xin: []f16 = @alignCast(std.mem.bytesAsSlice(f16, mapBufV1(reply.bufs[0])));
    var youts: [template.all.len][]f16 = undefined;
    for (&youts, reply.bufs[1..][0..template.all.len]) |*y, b| y.* = @alignCast(std.mem.bytesAsSlice(f16, mapBufV1(b)));
    for (xin) |*v| v.* = @floatCast(r.float(f32) * 2 - 1);

    // Every run comes before the slow CPU checks, during which an idle daemon may unload the model.
    var best: [template.all.len]u64 = undefined;
    for (&best, youts, 0..) |*ns, y, i| {
        ns.* = bestRunV1(&.{.{ .mat = @intCast(i), .in = 0, .out = @intCast(1 + i) }}, slot);
        @memcpy(single_out[i][0..y.len], y);
        @memset(y, 0);
    }
    // Several steps in one Run are what an ABI 1.1 driver gets as one SUBMIT_BATCH.
    var all_steps: [template.all.len]proto.Step = undefined;
    for (&all_steps, 0..) |*s, i| s.* = .{ .mat = @intCast(i), .in = 0, .out = @intCast(1 + i) };
    const all_ns = bestRunV1(&all_steps, slot);
    var differ: usize = 0;
    for (youts, 0..) |y, i| {
        if (!std.mem.eql(u8, std.mem.sliceAsBytes(y), std.mem.sliceAsBytes(single_out[i][0..y.len]))) differ += 1;
    }

    var worst: f64 = 0;
    for (template.all, best, 0..) |t, ns, i| {
        const rel = checkAccuracy(&t, xin, weights[i][0 .. @as(usize, t.n) * t.k], single_out[i][0..youts[i].len]);
        worst = @max(worst, rel);
        const macs = @as(f64, template.rows) * @as(f64, @floatFromInt(t.k)) * @as(f64, @floatFromInt(t.n));
        out("m256 k{d} n{d}: {d:.1} us, {d:.2} TMAC/s, rel err {e:.2}\n", .{ t.k, t.n, @as(f64, @floatFromInt(ns)) / 1e3, macs / @as(f64, @floatFromInt(ns)) / 1e3, rel });
    }
    out("{d} programs in one run: {d:.1} us, {d} outputs differ from single runs\n", .{ all_steps.len, @as(f64, @floatFromInt(all_ns)) / 1e3, differ });
    if (client) |*c| {
        var r2: proto.Reply = .{ .status = .ok };
        if (!keep_model) c.simple(.unload, &r2) catch {};
    } else manager.evictAll();
    if (differ != 0) {
        out("FAIL: programs give other results together than alone\n", .{});
        return 1;
    }
    if (worst > 1e-3) {
        out("FAIL: relative error {e:.2} above 1e-3\n", .{worst});
        return 1;
    }
    out("ok\n", .{});
    return 0;
}

/// Probes ANE2 register_model + run + release_model + evict through the socket.
fn probeV2() u8 {
    var c = &(client orelse fail("probe --v2 requires --socket", .{}));
    defer c.close();
    var rng = std.Random.DefaultPrng.init(0x5eed2);
    const r = rng.random();
    var tmp_buf: [proto2.path_bytes]u8 = undefined;
    const tmp = probePath(&tmp_buf, "probe2");
    const tmp_z: [*:0]const u8 = tmp.ptr;
    const frc = linux.open(tmp_z, .{ .ACCMODE = .RDWR, .CREAT = true, .TRUNC = true, .CLOEXEC = true }, 0o600);
    if (linux.errno(frc) != .SUCCESS) fail("cannot write {s}", .{tmp});
    const mfd: linux.fd_t = @intCast(frc);
    defer {
        _ = linux.close(mfd);
        _ = linux.unlink(tmp_z);
    }

    reg_req = std.mem.zeroes(proto2.RegisterModel);
    reg_req.header = .{ .op = .register_model, .priority = .realtime, .seq = 1 };
    reg_req.residency = .resident;
    _ = std.fmt.bufPrint(&reg_req.key, "probe2 {d}", .{linux.getpid()}) catch unreachable;
    var offset: u64 = 0;
    for (template.all, 0..) |t, i| {
        const w = weights[i][0 .. @as(usize, t.n) * t.k];
        for (w) |*v| v.* = @floatCast((r.float(f32) - 0.5) * 0.1);
        const bytes = std.mem.sliceAsBytes(w);
        _ = linux.pwrite(mfd, bytes.ptr, bytes.len, @intCast(offset));
        reg_req.mats[i] = .{ .offset = offset, .row_bytes = @as(u64, t.k) * 2, .kind = @intFromEnum(pack.Kind.f16), .shape = @intCast(i), .col0 = 0 };
        offset += bytes.len;
    }
    reg_req.n_mats = template.all.len;
    reg_req.n_bufs = 2;
    reg_req.buf_bytes[0] = template.rows * max_k * 2;
    reg_req.buf_bytes[1] = template.rows * max_n * 2;
    @memcpy(reg_req.path[0..tmp.len], tmp);

    var rep: proto2.Reply = undefined;
    c.registerModelV2(&reg_req, &rep) catch fail("ANE2 register_model failed", .{});
    const xin: []f16 = @alignCast(std.mem.bytesAsSlice(f16, c.mapV2(&rep, 0) catch fail("mmap in failed", .{})));
    const yout: []f16 = @alignCast(std.mem.bytesAsSlice(f16, c.mapV2(&rep, 1) catch fail("mmap out failed", .{})));

    var worst: f64 = 0;
    for (template.all, 0..) |t, i| {
        for (xin[0 .. template.rows * t.k]) |*v| v.* = @floatCast(r.float(f32) * 2 - 1);
        var run_r: proto2.Run = std.mem.zeroes(proto2.Run);
        run_r.header = .{ .op = .run, .priority = .realtime, .seq = @intCast(i + 2), .model_id = rep.model_id };
        run_r.n_steps = 1;
        run_r.steps[0] = .{ .mat = @intCast(i), .in = 0, .out = 1 };
        var rr: proto2.Reply = undefined;
        c.runV2(&run_r, &rr) catch fail("ANE2 run failed", .{});
        const rel = checkAccuracy(&t, xin, weights[i][0 .. @as(usize, t.n) * t.k], yout);
        worst = @max(worst, rel);
    }
    var rel_rep: proto2.Reply = undefined;
    c.releaseModelV2(rep.model_id, &rel_rep) catch {};
    if (!keep_model) c.evictV2(rep.model_id, &rel_rep) catch {};
    if (worst > 1e-3) {
        out("FAIL (ANE2): relative error {e:.2}\n", .{worst});
        return 1;
    }
    out("ANE2 probe ok (slot {d}, worst rel err {e:.2}, pinned {d} MiB)\n", .{ rep.model_id, worst, rep.pinned_bytes_total >> 20 });
    return 0;
}

/// Verifies double-buffered ping-pong slab streaming + .anep cache end to end:
/// loads 4 groups x 4 matrices (16 total) with DISTINCT random weights in every
/// group, pins only 2x4 slab BOs (half!), runs all 4 groups sequentially (twice,
/// testing wraparound prefetch 3 -> 0), and checks every single matrix against f64.
fn probeSlab(socket: [:0]const u8) u8 {
    var c = Client.connect(socket) catch fail("no ane-d at {s}", .{socket});
    defer c.close();
    var rng = std.Random.DefaultPrng.init(0x51ab);
    const r = rng.random();
    const n_groups = 4;
    const g_size = 4; // 4 x k1024_n1024 = 8 MiB/group -> 16 MiB slab ring vs 32 MiB full!
    const t = template.get(.k1024_n1024);
    const mat_elems = @as(usize, t.n) * t.k;

    var tmp_buf: [proto2.path_bytes]u8 = undefined;
    const tmp = probePath(&tmp_buf, "slab");
    const tmp_z: [*:0]const u8 = tmp.ptr;
    const frc = linux.open(tmp_z, .{ .ACCMODE = .RDWR, .CREAT = true, .TRUNC = true, .CLOEXEC = true }, 0o600);
    if (linux.errno(frc) != .SUCCESS) fail("cannot write {s}", .{tmp});
    const mfd: linux.fd_t = @intCast(frc);
    defer {
        _ = linux.close(mfd);
        _ = linux.unlink(tmp_z);
    }

    // Store one reference weight matrix per group (we reuse weights[g] for checking mat g*4 + (g%4)).
    reg_req = std.mem.zeroes(proto2.RegisterModel);
    reg_req.header = .{ .op = .register_model, .priority = .realtime, .seq = 1 };
    reg_req.residency = .slab_stream;
    reg_req.group_size = g_size;

    var offset: u64 = 0;
    var content: std.hash.Wyhash = .init(0);
    for (0..n_groups) |g| {
        for (0..g_size) |j| {
            const idx = g * g_size + j;
            const buf = weights[j][0..mat_elems];
            for (buf) |*v| v.* = @floatCast((r.float(f32) - 0.5) * 0.1 * @as(f32, @floatFromInt(g + 1)));
            const bytes = std.mem.sliceAsBytes(buf);
            content.update(bytes);
            _ = linux.pwrite(mfd, bytes.ptr, bytes.len, @intCast(offset));
            reg_req.mats[idx] = .{
                .offset = offset,
                .row_bytes = @as(u64, t.k) * 2,
                .kind = @intFromEnum(pack.Kind.f16),
                .shape = @intFromEnum(template.Shape.k1024_n1024),
                .col0 = 0,
            };
            offset += bytes.len;
        }
    }
    reg_req.n_mats = n_groups * g_size;
    // Keyed by content, not pid: the daemon's .anep cache keys on it, so every
    // run reuses one 32 MiB file instead of leaving a new one behind.
    _ = std.fmt.bufPrint(&reg_req.key, "slabprobe {x:0>16}", .{content.final()}) catch unreachable;
    reg_req.n_bufs = 2;
    reg_req.buf_bytes[0] = template.rows * t.k * 2;
    reg_req.buf_bytes[1] = template.rows * t.n * 2;
    @memcpy(reg_req.path[0..tmp.len], tmp);

    var rep: proto2.Reply = undefined;
    c.registerModelV2(&reg_req, &rep) catch fail("slab register_model failed", .{});
    const pinned_mb = rep.pinned_bytes_total >> 20;
    // 2x4x2 MiB slab = 16 MiB + 1 MiB scratch + 1 MiB IO + 16 KiB btsp <= 24 MiB (full would be ~35 MiB).
    if (pinned_mb > 24) fail("slab pinned too large: {d} MiB", .{pinned_mb});

    const xin: []f16 = @alignCast(std.mem.bytesAsSlice(f16, c.mapV2(&rep, 0) catch fail("mmap in failed", .{})));
    const yout: []f16 = @alignCast(std.mem.bytesAsSlice(f16, c.mapV2(&rep, 1) catch fail("mmap out failed", .{})));
    for (xin[0 .. template.rows * t.k]) |*v| v.* = @floatCast(r.float(f32) * 2 - 1);

    // Run 2 full passes over groups 0..3 and verify EVERY matrix against the file weights!
    var worst: f64 = 0;
    for (0..2) |_| {
        for (0..n_groups) |g| {
            for (0..g_size) |j| {
                const idx: u16 = @intCast(g * g_size + j);
                var run_r: proto2.Run = std.mem.zeroes(proto2.Run);
                run_r.header = .{ .op = .run, .priority = .realtime, .seq = idx + 10, .model_id = rep.model_id };
                run_r.n_steps = 1;
                run_r.slab_group = @intCast(g);
                run_r.steps[0] = .{ .mat = idx, .in = 0, .out = 1 };
                var rr: proto2.Reply = undefined;
                c.runV2(&run_r, &rr) catch fail("slab run failed", .{});

                // Read back exact source weights for matrix `idx` from tmp file and check accuracy.
                const w = weights[0][0..mat_elems];
                const bytes = std.mem.sliceAsBytes(w);
                _ = linux.pread(mfd, bytes.ptr, bytes.len, @intCast(reg_req.mats[idx].offset));
                const rel = checkAccuracy(t, xin, w, yout);
                worst = @max(worst, rel);
            }
        }
    }
    var rel_rep: proto2.Reply = undefined;
    c.releaseModelV2(rep.model_id, &rel_rep) catch {};
    c.evictV2(rep.model_id, &rel_rep) catch {};

    if (worst > 1e-3) {
        out("FAIL (slab): relative error {e:.2} > 1e-3\n", .{worst});
        return 1;
    }
    out("slab probe ok: 4x4 groups streamed in {d} MiB pinned, 2 passes worst rel err {e:.2}\n", .{ pinned_mb, worst });
    return 0;
}

/// Stage 0 adaptive residency gates on one daemon, with a 12x4 model of
/// distinct k1024_n1024 weights (96 MiB) registered three times:
///   A: P0 slab_stream (eko's request), B: P0 resident (baseline),
///   C: P1 slab_stream (never promoted, so it always streams).
/// Pinned gate: A is fully resident when the governor rule says memory is
/// comfortable, and streams in two group slabs otherwise; C always streams.
/// Latency gate: A's best pass is within 10 ms of B's (the Stage 0 <10 ms bar).
fn probeAdaptive(socket: [:0]const u8) u8 {
    var rng = std.Random.DefaultPrng.init(0xada9);
    const r = rng.random();
    const n_groups = 12;
    const g_size = 4;
    const n_mats = n_groups * g_size;
    const t = template.get(.k1024_n1024);
    const mat_elems = @as(usize, t.n) * t.k;
    const mat_bytes = std.mem.alignForward(u64, t.codeBytes(), drm.page);

    var tmp_buf: [proto2.path_bytes]u8 = undefined;
    const tmp = probePath(&tmp_buf, "adaptive");
    const tmp_z: [*:0]const u8 = tmp.ptr;
    const frc = linux.open(tmp_z, .{ .ACCMODE = .RDWR, .CREAT = true, .TRUNC = true, .CLOEXEC = true }, 0o600);
    if (linux.errno(frc) != .SUCCESS) fail("cannot write {s}", .{tmp});
    const mfd: linux.fd_t = @intCast(frc);
    defer {
        _ = linux.close(mfd);
        _ = linux.unlink(tmp_z);
    }

    reg_req = std.mem.zeroes(proto2.RegisterModel);
    reg_req.group_size = g_size;
    reg_req.n_mats = n_mats;
    reg_req.n_bufs = 2;
    reg_req.buf_bytes[0] = template.rows * t.k * 2;
    reg_req.buf_bytes[1] = template.rows * t.n * 2;
    @memcpy(reg_req.path[0..tmp.len], tmp);
    var content: std.hash.Wyhash = .init(0);
    for (0..n_mats) |idx| {
        const w = weights[0][0..mat_elems];
        for (w) |*v| v.* = @floatCast((r.float(f32) - 0.5) * 0.1);
        const bytes = std.mem.sliceAsBytes(w);
        content.update(bytes);
        const off = @as(u64, idx) * bytes.len;
        _ = linux.pwrite(mfd, bytes.ptr, bytes.len, @intCast(off));
        reg_req.mats[idx] = .{ .offset = off, .row_bytes = @as(u64, t.k) * 2, .kind = @intFromEnum(pack.Kind.f16), .shape = @intFromEnum(template.Shape.k1024_n1024), .col0 = 0 };
    }

    // What the daemon's governor should decide (fresh daemon: nothing else pinned).
    var gov = governor.Governor.init();
    gov.sample(server.now());
    const full_bytes = n_mats * mat_bytes + template.max_scratch + template.all.len * drm.page;
    const expect_promote = governor.promoteToResident(gov.telemetry.mem_available_bytes, gov.policy.mem_pressure, 0, full_bytes, model.default_resident_cap_bytes);
    // Within 512 MiB of the headroom line the daemon's own sample may disagree.
    const near_line = @max(gov.telemetry.mem_available_bytes, full_bytes + governor.promote_headroom_bytes) -
        @min(gov.telemetry.mem_available_bytes, full_bytes + governor.promote_headroom_bytes) < 512 * 1024 * 1024;

    const Case = struct { name: []const u8, prio: proto2.Priority, res: proto2.Residency };
    const cases = [_]Case{
        .{ .name = "A", .prio = .realtime, .res = .slab_stream },
        .{ .name = "B", .prio = .realtime, .res = .resident },
        .{ .name = "C", .prio = .interactive, .res = .slab_stream },
    };
    // Content keys, as in probeSlab: A and C reuse their .anep files run to run.
    const content_key = content.final();
    var conns: [cases.len]Client = undefined;
    var reps: [cases.len]proto2.Reply = undefined;
    var best: [cases.len]u64 = @splat(std.math.maxInt(u64));
    var worst: f64 = 0;
    for (cases, 0..) |cs, ci| {
        conns[ci] = Client.connect(socket) catch fail("no ane-d at {s}", .{socket});
        reg_req.header = .{ .op = .register_model, .priority = cs.prio, .seq = @intCast(ci + 1) };
        reg_req.residency = cs.res;
        reg_req.key = @splat(0);
        _ = std.fmt.bufPrint(&reg_req.key, "adaptive {s} {x:0>16}", .{ cs.name, content_key }) catch unreachable;
        conns[ci].registerModelV2(&reg_req, &reps[ci]) catch fail("adaptive register {s} failed", .{cs.name});
        const xin: []f16 = @alignCast(std.mem.bytesAsSlice(f16, conns[ci].mapV2(&reps[ci], 0) catch fail("mmap in failed", .{})));
        const yout: []f16 = @alignCast(std.mem.bytesAsSlice(f16, conns[ci].mapV2(&reps[ci], 1) catch fail("mmap out failed", .{})));
        for (xin[0 .. template.rows * t.k]) |*v| v.* = @floatCast(r.float(f32) * 2 - 1);
        // Pass 0 warms up and checks every matrix; the best of passes 1..5 is timed.
        for (0..6) |pass| {
            const p0 = server.now();
            for (0..n_mats) |idx| {
                var run_r: proto2.Run = std.mem.zeroes(proto2.Run);
                run_r.header = .{ .op = .run, .priority = cs.prio, .seq = @intCast(idx + 10), .model_id = reps[ci].model_id };
                run_r.n_steps = 1;
                run_r.slab_group = @intCast(idx / g_size);
                run_r.steps[0] = .{ .mat = @intCast(idx), .in = 0, .out = 1 };
                var rr: proto2.Reply = undefined;
                conns[ci].runV2(&run_r, &rr) catch fail("adaptive run {s} failed", .{cs.name});
                if (pass == 0) {
                    const w = weights[0][0..mat_elems];
                    _ = linux.pread(mfd, std.mem.sliceAsBytes(w).ptr, mat_elems * 2, @intCast(reg_req.mats[idx].offset));
                    worst = @max(worst, checkAccuracy(t, xin, w, yout));
                }
            }
            if (pass > 0) best[ci] = @min(best[ci], server.now() - p0);
        }
    }

    var sr: proto2.StatusReply = undefined;
    conns[0].statusV2(&sr) catch fail("adaptive status failed", .{});
    var pinned: [cases.len]u64 = @splat(0);
    var mode: [cases.len]proto2.Residency = undefined;
    for (sr.slots) |s| {
        if (s.active == 0) continue;
        for (reps, 0..) |rep, ci| if (rep.model_id == s.model_id) {
            pinned[ci] = s.pinned_bytes;
            mode[ci] = s.residency;
        };
    }
    for (&conns, reps) |*c, rep| {
        var rel: proto2.Reply = undefined;
        c.releaseModelV2(rep.model_id, &rel) catch {};
        c.evictV2(rep.model_id, &rel) catch {};
        c.close();
    }

    const ms = struct {
        fn f(ns: u64) f64 {
            return @as(f64, @floatFromInt(ns)) / 1e6;
        }
    }.f;
    const slab_max = 2 * g_size * mat_bytes;
    const promoted = mode[0] == .resident and pinned[0] >= n_mats * mat_bytes;
    out("adaptive probe: P0 slab request {s} ({d} MiB pinned), pass {d:.2} ms; P0 resident {d:.2} ms ({d} MiB); P1 streamed {d:.2} ms ({d} MiB); MemAvail {d} MiB, worst rel err {e:.2}\n", .{
        if (promoted) "promoted to resident" else "streamed",
        pinned[0] >> 20,
        ms(best[0]),
        ms(best[1]),
        pinned[1] >> 20,
        ms(best[2]),
        pinned[2] >> 20,
        gov.telemetry.mem_available_bytes >> 20,
        worst,
    });
    if (worst > 1e-3) {
        out("FAIL (adaptive): relative error {e:.2} > 1e-3\n", .{worst});
        return 1;
    }
    if (mode[2] != .slab_stream or pinned[2] > slab_max) {
        out("FAIL (adaptive): P1 slab request was not streamed ({d} MiB pinned)\n", .{pinned[2] >> 20});
        return 1;
    }
    if (!promoted and pinned[0] > slab_max) {
        out("FAIL (adaptive): P0 request neither resident nor streamed ({d} MiB pinned)\n", .{pinned[0] >> 20});
        return 1;
    }
    if (promoted != expect_promote and !near_line) {
        out("FAIL (adaptive): P0 slab request {s}, but the governor rule says {s}\n", .{
            if (promoted) "promoted" else "streamed",
            if (expect_promote) "promote" else "stream",
        });
        return 1;
    }
    if (!promoted) {
        out("SKIPPED latency gate: memory not comfortable, P0 streams by design\n", .{});
        return 0;
    }
    if (best[0] > best[1] + 10 * std.time.ns_per_ms) {
        out("FAIL (adaptive): promoted P0 pass {d:.2} ms is over 10 ms slower than resident {d:.2} ms\n", .{ ms(best[0]), ms(best[1]) });
        return 1;
    }
    return 0;
}

/// Synthetic preemption gate (Section 6): a P3 background thread saturates the
/// engine with 64-step batches while a P0 realtime client sends 1-step runs;
/// asserts P0 p99 queue wait <= 2.0 ms.
fn probePreempt(socket: [:0]const u8) u8 {
    var tmp_buf: [proto2.path_bytes]u8 = undefined;
    const tmp = probePath(&tmp_buf, "preempt");
    const tmp_z: [*:0]const u8 = tmp.ptr;
    const frc = linux.open(tmp_z, .{ .ACCMODE = .RDWR, .CREAT = true, .TRUNC = true, .CLOEXEC = true }, 0o600);
    if (linux.errno(frc) != .SUCCESS) fail("cannot write {s}", .{tmp});
    const mfd: linux.fd_t = @intCast(frc);
    defer {
        _ = linux.close(mfd);
        _ = linux.unlink(tmp_z);
    }

    const t = template.get(.k1024_n1024);
    const w = weights[0][0 .. @as(usize, t.n) * t.k];
    @memset(w, 0.01);
    const wbytes = std.mem.sliceAsBytes(w);
    _ = linux.pwrite(mfd, wbytes.ptr, wbytes.len, 0);

    var p0 = Client.connect(socket) catch fail("no ane-d at {s}", .{socket});
    defer p0.close();
    var p3 = Client.connect(socket) catch fail("no ane-d at {s}", .{socket});
    defer p3.close();

    reg_req = std.mem.zeroes(proto2.RegisterModel);
    reg_req.header = .{ .op = .register_model, .priority = .realtime, .seq = 1 };
    reg_req.residency = .resident;
    _ = std.fmt.bufPrint(&reg_req.key, "preempt {d}", .{linux.getpid()}) catch unreachable;
    reg_req.n_mats = 1;
    reg_req.n_bufs = 2;
    reg_req.buf_bytes[0] = template.rows * t.k * 2;
    reg_req.buf_bytes[1] = template.rows * t.n * 2;
    reg_req.mats[0] = .{ .offset = 0, .row_bytes = @as(u64, t.k) * 2, .kind = 0, .shape = 0, .col0 = 0 };
    @memcpy(reg_req.path[0..tmp.len], tmp);

    var rep0: proto2.Reply = undefined;
    p0.registerModelV2(&reg_req, &rep0) catch fail("p0 register failed", .{});
    reg_req.header.priority = .background;
    var rep3: proto2.Reply = undefined;
    p3.registerModelV2(&reg_req, &rep3) catch fail("p3 register failed", .{});

    const Bg = struct {
        c: *Client,
        model_id: u16,
        stop: std.atomic.Value(bool) = .init(false),
        batches: std.atomic.Value(u32) = .init(0),
        refused: std.atomic.Value(u32) = .init(0),

        fn run(bg: *@This()) void {
            var req: proto2.Run = std.mem.zeroes(proto2.Run);
            req.header = .{ .op = .run, .priority = .background, .model_id = bg.model_id };
            req.n_steps = 64;
            for (0..64) |i| req.steps[i] = .{ .mat = 0, .in = 0, .out = 1 };
            while (!bg.stop.load(.acquire)) {
                var rr: proto2.Reply = undefined;
                bg.c.runV2(&req, &rr) catch break;
                // A throttled or refused run never reached the engine.
                if (rr.status == .ok) {
                    _ = bg.batches.fetchAdd(1, .monotonic);
                } else {
                    _ = bg.refused.fetchAdd(1, .monotonic);
                }
            }
        }
    };

    var bg: Bg = .{ .c = &p3, .model_id = rep3.model_id };
    const th = std.Thread.spawn(.{ .stack_size = 1024 * 1024 }, Bg.run, .{&bg}) catch fail("spawn bg failed", .{});

    // Give P3 a moment to saturate the engine.
    var ts_sleep: linux.timespec = .{ .sec = 0, .nsec = 5 * std.time.ns_per_ms };
    _ = linux.nanosleep(&ts_sleep, null);

    var waits: [40]u64 = undefined;
    var walls: [40]u64 = undefined;
    var req0: proto2.Run = std.mem.zeroes(proto2.Run);
    req0.header = .{ .op = .run, .priority = .realtime, .model_id = rep0.model_id };
    req0.n_steps = 1;
    req0.steps[0] = .{ .mat = 0, .in = 0, .out = 1 };
    for (&waits, &walls, 0..) |*slot_w, *slot_wall, i| {
        req0.header.seq = @intCast(i + 10);
        var rr: proto2.Reply = undefined;
        const w0 = server.now();
        p0.runV2(&req0, &rr) catch fail("p0 run failed", .{});
        slot_wall.* = server.now() - w0;
        slot_w.* = rr.queue_wait_ns;
        var gap: linux.timespec = .{ .sec = 0, .nsec = 2 * std.time.ns_per_ms };
        _ = linux.nanosleep(&gap, null);
    }

    bg.stop.store(true, .release);
    th.join();

    var rel: proto2.Reply = undefined;
    p0.releaseModelV2(rep0.model_id, &rel) catch {};
    p3.releaseModelV2(rep3.model_id, &rel) catch {};
    p0.evictV2(rep0.model_id, &rel) catch {};

    std.mem.sort(u64, &waits, {}, std.sort.asc(u64));
    std.mem.sort(u64, &walls, {}, std.sort.asc(u64));
    const p50_wall_us = @as(f64, @floatFromInt(walls[walls.len / 2])) / 1e3;
    const p99_wall_us = @as(f64, @floatFromInt(walls[walls.len - 1])) / 1e3;
    const p99_q_us = @as(f64, @floatFromInt(waits[waits.len - 1])) / 1e3;
    out("preempt probe: P0 e2e p50 {d:.1} us, p99 {d:.1} us (queue p99 {d:.1} us; {d} P3 64-step batches)\n", .{
        p50_wall_us,
        p99_wall_us,
        p99_q_us,
        bg.batches.load(.monotonic),
    });
    if (bg.batches.load(.monotonic) == 0) {
        // Without P3 work on the engine the latency above measures nothing.
        out("FAIL (preempt): no P3 batch ran ({d} refused, e.g. P3 paused by the governor), so P0 never competed with P3\n", .{bg.refused.load(.monotonic)});
        return 1;
    }
    if (p99_wall_us > 2000.0) {
        out("FAIL (preempt): P0 p99 e2e latency {d:.1} us > 2000 us\n", .{p99_wall_us});
        return 1;
    }
    return 0;
}
