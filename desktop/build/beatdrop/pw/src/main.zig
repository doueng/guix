// SPDX-License-Identifier: GPL-2.0-or-later
//! beatdropd-pw: the user-session half of beatdrop. A PipeWire Audio/Sink
//! named "Built-in Speakers" that forwards what apps play, untouched, plus
//! the desktop volume (as mvsc) and mute, to the privileged beatdropd over
//! /run/beatdropd/audio.sock. beatdropd applies the volume inside Apple's
//! loudness-compensated DSP, so this sink pins PipeWire's own software
//! volume to unity. Replaces GravityLinux beatdropd's --pipewire-sink mode
//! (src/pw_sink.rs and src/pw_sink_shim.c) so the daemon needs no PipeWire.
//!
//!   beatdropd-pw [--audio-socket PATH] [--mvsc 0..1] [--node-name NAME]
const std = @import("std");
const linux = std.os.linux;
const ipc = @import("ipc.zig");
const sink = @import("sink.zig");
const spa = @import("spa.zig");

const MainLoop = opaque {};
const Loop = opaque {};
const Stream = opaque {};
const Properties = opaque {};
const Source = opaque {};

extern fn pw_init(argc: ?*c_int, argv: ?*?[*]?[*:0]u8) void;
extern fn pw_deinit() void;
extern fn pw_main_loop_new(props: ?*const anyopaque) ?*MainLoop;
extern fn pw_main_loop_destroy(l: *MainLoop) void;
extern fn pw_main_loop_get_loop(l: *MainLoop) *Loop;
extern fn pw_main_loop_run(l: *MainLoop) c_int;
extern fn pw_main_loop_quit(l: *MainLoop) c_int;
extern fn pw_loop_add_signal(l: *Loop, signal_number: c_int, func: *const fn (?*anyopaque, c_int) callconv(.c) void, data: ?*anyopaque) ?*Source;
extern fn pw_properties_new(key: ?[*:0]const u8, ...) ?*Properties;
extern fn pw_stream_new_simple(loop: *Loop, name: [*:0]const u8, props: ?*Properties, events: *const spa.StreamEvents, data: ?*anyopaque) ?*Stream;
extern fn pw_stream_destroy(s: *Stream) void;
extern fn pw_stream_connect(s: *Stream, direction: c_int, target: u32, flags: c_int, params: [*]const *const spa.Pod, n: u32) c_int;
extern fn pw_stream_dequeue_buffer(s: *Stream) ?*spa.PwBuffer;
extern fn pw_stream_queue_buffer(s: *Stream, b: *spa.PwBuffer) c_int;
extern fn pw_stream_update_params(s: *Stream, params: [*]const *const spa.Pod, n: u32) c_int;

fn say(comptime fmt: []const u8, args: anytype) void {
    var buf: [512]u8 = undefined;
    const line = std.fmt.bufPrint(&buf, "beatdropd-pw: " ++ fmt ++ "\n", args) catch return;
    _ = linux.write(2, line.ptr, line.len);
}

fn nowMs() u64 {
    var ts: linux.timespec = undefined;
    _ = linux.clock_gettime(.MONOTONIC, &ts);
    return @as(u64, @intCast(ts.sec)) * 1000 + @as(u64, @intCast(ts.nsec)) / 1_000_000;
}

const Socket = struct {
    path: []const u8,
    client: ?ipc.Client = null,
    rcv_timeout_ms: u32 = 2000,

    pub fn connect(self: *Socket) ?ipc.Hello {
        self.client = ipc.Client.connectTimeout(self.path, self.rcv_timeout_ms);
        if (self.client) |c| {
            say("connected to {s}: {d} Hz, {d}-frame periods", .{ self.path, c.hello.rate, c.hello.period });
            return c.hello;
        }
        return null;
    }
    pub fn send(self: *Socket, s: []const f32, mvsc: f32, active: bool, muted: bool) bool {
        return self.client.?.send(s, mvsc, active, muted);
    }
    pub fn close(self: *Socket) void {
        say("lost beatdropd; reconnecting", .{});
        if (self.client) |*c| c.close();
        self.client = null;
    }
};

const SpinLock = struct {
    held: std.atomic.Value(bool) = .init(false),

    fn tryLock(self: *SpinLock) bool {
        return self.held.cmpxchgStrong(false, true, .acquire, .monotonic) == null;
    }
    fn lock(self: *SpinLock) void {
        while (!self.tryLock()) _ = linux.sched_yield();
    }
    fn unlock(self: *SpinLock) void {
        self.held.store(false, .release);
    }
};

const Ctx = struct {
    loop: *MainLoop,
    stream: ?*Stream = null,
    sink: sink.Sink(*Socket),
    /// Guards `sink`: PipeWire's data thread pushes audio, the main loop
    /// sends the pause packet. The data thread only tries the lock.
    lock: SpinLock = .{},
    mvsc: std.atomic.Value(u32),
    muted: std.atomic.Value(bool) = .init(false),
    unity_pending: bool = false,

    fn mvscNow(self: *Ctx) f32 {
        return @bitCast(self.mvsc.load(.monotonic));
    }
};

fn onSignal(data: ?*anyopaque, sig: c_int) callconv(.c) void {
    _ = sig;
    const ctx: *Ctx = @ptrCast(@alignCast(data.?));
    _ = pw_main_loop_quit(ctx.loop);
}

fn onStateChanged(data: ?*anyopaque, old: c_int, state: c_int, err: ?[*:0]const u8) callconv(.c) void {
    _ = old;
    const ctx: *Ctx = @ptrCast(@alignCast(data.?));
    if (state != spa.stream_state_streaming) {
        ctx.lock.lock();
        defer ctx.lock.unlock();
        ctx.sink.push(nowMs(), &.{}, ctx.mvscNow(), false, ctx.muted.load(.monotonic));
    }
    if (state == spa.stream_state_error) {
        say("stream error: {s}", .{if (err) |e| std.mem.span(e) else "unknown"});
        _ = pw_main_loop_quit(ctx.loop);
    }
}

fn pinUnity(ctx: *Ctx) void {
    const s = ctx.stream orelse return;
    var mem: [128]u8 align(8) = undefined;
    var b = spa.Builder{ .buf = &mem };
    const params = [_]*const spa.Pod{spa.buildUnity(&b)};
    _ = pw_stream_update_params(s, &params, 1);
}

fn onParamChanged(data: ?*anyopaque, id: u32, param: ?*const spa.Pod) callconv(.c) void {
    const ctx: *Ctx = @ptrCast(@alignCast(data.?));
    const pod = param orelse return;
    if (id != spa.param_props) return;
    const bytes = @as([*]const u8, @ptrCast(pod))[0 .. @as(usize, pod.size) + 8];
    const p = spa.parseProps(bytes);
    if (p.mute) |m| ctx.muted.store(m, .monotonic);
    const mvsc = if (p.saw_volumes) sink.mvscFromVolumes(p.volumes()) else if (p.volume) |v| sink.mvscFromVolumes(&.{v}) else null;
    if (mvsc) |m| ctx.mvsc.store(@bitCast(m), .monotonic);
    // update_params re-enters param_changed; the flag stops the recursion.
    if (p.soft_not_unity and !ctx.unity_pending) {
        ctx.unity_pending = true;
        pinUnity(ctx);
        ctx.unity_pending = false;
    }
}

fn onProcess(data: ?*anyopaque) callconv(.c) void {
    const ctx: *Ctx = @ptrCast(@alignCast(data.?));
    const s = ctx.stream orelse return;
    const pwb = pw_stream_dequeue_buffer(s) orelse return;
    defer _ = pw_stream_queue_buffer(s, pwb);
    const buf = pwb.buffer orelse return;
    if (buf.n_datas == 0) return;
    const d = &(buf.datas orelse return)[0];
    const base = d.data orelse return;
    const chunk = d.chunk orelse return;
    if (chunk.offset > d.maxsize or chunk.size > d.maxsize - chunk.offset) return;
    const frames = chunk.size / 8;
    if (frames == 0) return;
    const bytes: [*]const u8 = @ptrCast(base);
    const addr = @intFromPtr(bytes + chunk.offset);
    if (addr % @alignOf(f32) != 0) return;
    const samples: [*]const f32 = @ptrCast(@alignCast(bytes + chunk.offset));
    if (!ctx.lock.tryLock()) return;
    defer ctx.lock.unlock();
    ctx.sink.push(nowMs(), samples[0 .. 2 * frames], ctx.mvscNow(), true, ctx.muted.load(.monotonic));
}

const events = spa.StreamEvents{
    .state_changed = onStateChanged,
    .param_changed = onParamChanged,
    .process = onProcess,
};

const Args = struct {
    socket: []const u8 = "/run/beatdropd/audio.sock",
    mvsc: f32 = 1.0,
    node_name: [:0]const u8 = "beatdropd.speakers",
};

fn parseArgs(argv: []const [:0]const u8) error{Usage}!Args {
    var a = Args{};
    var i: usize = 0;
    while (i < argv.len) : (i += 1) {
        const k = argv[i];
        if (i + 1 >= argv.len) return error.Usage;
        const v = argv[i + 1];
        i += 1;
        if (std.mem.eql(u8, k, "--audio-socket")) {
            a.socket = v;
        } else if (std.mem.eql(u8, k, "--mvsc")) {
            a.mvsc = ipc.cleanMvsc(std.fmt.parseFloat(f32, v) catch return error.Usage);
        } else if (std.mem.eql(u8, k, "--node-name")) {
            a.node_name = v;
        } else return error.Usage;
    }
    return a;
}

var ctx_storage: Ctx = undefined;
var socket_storage: Socket = undefined;

pub fn main(init: std.process.Init.Minimal) !void {
    var argv_buf: [16][:0]const u8 = undefined;
    var argc: usize = 0;
    var it = std.process.Args.Iterator.init(init.args);
    _ = it.skip();
    while (it.next()) |a| {
        if (argc == argv_buf.len) return error.Usage;
        argv_buf[argc] = a;
        argc += 1;
    }
    const args = parseArgs(argv_buf[0..argc]) catch {
        say("usage: beatdropd-pw [--audio-socket PATH] [--mvsc 0..1] [--node-name NAME]", .{});
        linux.exit_group(2);
    };
    socket_storage = .{ .path = args.socket };
    // Learn the daemon's rate and period first (2 s), as pw_sink.rs does;
    // without it start at 48 kHz and 256 frames and reconnect later.
    var rate: u32 = 48000;
    var period: u32 = 256;
    var tries: u32 = 0;
    while (tries < 20) : (tries += 1) {
        if (socket_storage.connect()) |h| {
            rate = h.rate;
            period = h.period;
            break;
        }
        const ts = linux.timespec{ .sec = 0, .nsec = 100 * std.time.ns_per_ms };
        _ = linux.nanosleep(&ts, null);
    }
    if (socket_storage.client == null) say("{s} is not up yet; will keep trying", .{args.socket});
    // Bound runtime reconnect handshake so the RT audio thread never stalls for 2 s.
    socket_storage.rcv_timeout_ms = 50;

    pw_init(null, null);
    defer pw_deinit();
    const loop = pw_main_loop_new(null) orelse return error.PipeWire;
    defer pw_main_loop_destroy(loop);
    ctx_storage = .{
        .loop = loop,
        .sink = .{ .transport = &socket_storage, .connected = socket_storage.client != null, .period = period },
        .mvsc = .init(@bitCast(args.mvsc)),
    };
    const pw_loop = pw_main_loop_get_loop(loop);
    _ = pw_loop_add_signal(pw_loop, 2, onSignal, &ctx_storage); // SIGINT
    _ = pw_loop_add_signal(pw_loop, 15, onSignal, &ctx_storage); // SIGTERM
    var latency: [32]u8 = undefined;
    var rate_s: [16]u8 = undefined;
    const lat = try std.fmt.bufPrintSentinel(&latency, "{d}/{d}", .{ period, rate }, 0);
    const rs = try std.fmt.bufPrintSentinel(&rate_s, "{d}", .{rate}, 0);
    const props = pw_properties_new(
        "media.type", "Audio",
        "media.category", "Playback",
        "media.role", "Music",
        "media.class", "Audio/Sink",
        "node.name", args.node_name.ptr,
        "node.description", "Built-in Speakers",
        "node.nick", "Built-in Speakers",
        "device.icon-name", "audio-speakers",
        "priority.session", "1000",
        "priority.driver", "1000",
        "node.latency", lat.ptr,
        "audio.rate", rs.ptr,
        "audio.channels", "2",
        "audio.position", "FL,FR",
        // beatdropd applies the volume (as mvsc) inside Apple's loudness
        // compensated DSP, so PipeWire must store and report volume and
        // mute (wpctl steps and toggles from them) but never apply a gain:
        // clamping its gain range to [1, 1] keeps the samples at unity even
        // before pinUnity re-pins softVolumes. (channelmix.lock-volumes
        // would drop the updates, leaving wpctl stuck at 1.0 and unmuted.)
        "channelmix.min-volume", "1.0",
        "channelmix.max-volume", "1.0",
        @as(?[*:0]const u8, null),
    );
    const stream = pw_stream_new_simple(pw_loop, "Built-in Speakers", props, &events, &ctx_storage) orelse return error.PipeWire;
    defer {
        pw_stream_destroy(stream);
        if (socket_storage.client) |*c| c.close();
        socket_storage.client = null;
    }
    ctx_storage.stream = stream;
    var mem: [256]u8 align(8) = undefined;
    var b = spa.Builder{ .buf = &mem };
    const params = [_]*const spa.Pod{spa.buildFormat(&b, rate)};
    const rc = pw_stream_connect(stream, spa.direction_input, spa.id_any, spa.stream_flag_map_buffers | spa.stream_flag_rt_process, &params, 1);
    if (rc < 0) {
        say("pw_stream_connect failed: {d}", .{rc});
        return error.PipeWire;
    }
    pinUnity(&ctx_storage);
    say("Built-in Speakers sink up ({s}, {d} Hz, {d} frames)", .{ args.node_name, rate, period });
    _ = pw_main_loop_run(loop);
}

test "arguments" {
    const t = std.testing;
    const a = try parseArgs(&.{ "--audio-socket", "/tmp/x.sock", "--mvsc", "2" });
    try t.expectEqualStrings("/tmp/x.sock", a.socket);
    try t.expectEqual(@as(f32, 1), a.mvsc);
    try t.expectError(error.Usage, parseArgs(&.{"--mvsc"}));
    try t.expectError(error.Usage, parseArgs(&.{ "--bogus", "1" }));
    try t.expectError(error.Usage, parseArgs(&.{ "--mvsc", "loud" }));
}

test {
    _ = ipc;
    _ = sink;
    _ = spa;
}
