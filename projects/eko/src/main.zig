const std = @import("std");
const sys = @import("sys");
const gguf = @import("gguf.zig");
const wav = @import("wav.zig");
const limits = @import("limits.zig");
const Engine = @import("engine.zig");
const Pool = @import("pool.zig");
const control = @import("control.zig");
const session = @import("session.zig");
const capture = @import("capture.zig");

var engine: Engine = .{};
var model_file: gguf.File = undefined;
var wav_buf: [limits.max_samples]f32 = undefined;

fn out(comptime fmt: []const u8, args: anytype) void {
    var buf: [limits.max_text_bytes + 256]u8 = undefined;
    const s = std.fmt.bufPrint(&buf, fmt, args) catch return;
    _ = std.c.write(1, s.ptr, s.len);
}

fn err(comptime fmt: []const u8, args: anytype) void {
    var buf: [1024]u8 = undefined;
    const s = std.fmt.bufPrint(&buf, fmt, args) catch return;
    _ = std.c.write(2, s.ptr, s.len);
}

var path_buf: [4096]u8 = undefined;

fn modelPath() [*:0]const u8 {
    if (sys.getenv("EKO_MODEL")) |p| if (p.len > 0) return p.ptr;
    const home = sys.getenv("HOME") orelse "/";
    const s = std.fmt.bufPrint(&path_buf, "{s}/.local/share/eko/parakeet-unified-en-0.6b-Q8_0.gguf\x00", .{home}) catch unreachable;
    return @ptrCast(s.ptr);
}

pub fn main(init: std.process.Init.Minimal) !void {
    var args = init.args.iterate();
    _ = args.next();
    const cmd = args.next() orelse return usage();
    if (std.mem.eql(u8, cmd, "inspect")) {
        const path = args.next() orelse return usage();
        try gguf.open(&model_file, path);
        for (model_file.kv_keys[0..model_file.kv_len], model_file.kv_vals[0..model_file.kv_len]) |k, v| {
            if (v.string()) |s| out("{s} = \"{s}\"\n", .{ k, s }) else if (v.type == .array) out("{s} = array[{d}] of {s}\n", .{ k, v.len, @tagName(v.elem) }) else if (v.int()) |i| out("{s} = {d}\n", .{ k, i }) else if (v.float()) |x| out("{s} = {d}\n", .{ k, x });
        }
        for (model_file.tensors[0..model_file.tensor_len]) |t| out("{s} {s} {any}\n", .{ t.name, @tagName(t.type), t.ne[0..t.n_dims] });
        return;
    }
    if (std.mem.eql(u8, cmd, "transcribe")) {
        Pool.pin(limits.p_core_first);
        try engine.init();
        const t0 = Engine.now();
        try engine.load(modelPath());
        engine.accelBegin(modelPath());
        _ = engine.accelReady(30_000);
        defer engine.accelClose();
        const t_load = Engine.now() - t0;
        var stream_mode = false;
        while (args.next()) |arg| {
            if (std.mem.eql(u8, arg, "--stream")) {
                stream_mode = true;
                continue;
            }
            const path = arg;
            const bytes = try readFile(path);
            const pcm = wav.decode(bytes, &wav_buf) catch |e| {
                err("{s}: {t}\n", .{ path, e });
                continue;
            };
            const t1 = Engine.now();
            var text: []const u8 = "";
            var tail_ms: u64 = 0;
            var chunks: usize = 0;
            if (stream_mode) {
                const res = engine.transcribeStream(pcm);
                text = res.text;
                tail_ms = res.last_chunk_ns / 1_000_000;
                chunks = res.chunks;
            } else {
                text = engine.transcribe(pcm);
            }
            const total = Engine.now() - t1;
            out("{s}\n", .{text});
            if (sys.getenv("EKO_PROFILE") != null) {
                const parakeet = @import("parakeet.zig");
                inline for (@typeInfo(parakeet.Phase).@"enum".field_names, 0..) |name, i| err("  {s}: {d}ms\n", .{ name, parakeet.profile[i] / 1_000_000 });
                parakeet.profile = @splat(0);
            }
            const tm = engine.timing;
            if (stream_mode) {
                err("{s}: {d:.2}s audio, load {d}ms, mel {d}ms, encode {d}ms ({d} chunks, {s}), decode {d}ms, total {d}ms, key-up tail {d}ms\n", .{
                    path,                                    @as(f64, @floatFromInt(pcm.len)) / 16000.0,
                    t_load / 1_000_000,                      tm.mel_ns / 1_000_000,
                    tm.encode_ns / 1_000_000,                chunks,
                    if (tm.ane) "ane" else "cpu",
                    tm.decode_ns / 1_000_000,                total / 1_000_000,
                    tail_ms,
                });
            } else {
                err("{s}: {d:.2}s audio, load {d}ms, mel {d}ms, encode {d}ms ({d} frames, {s}), decode {d}ms, total {d}ms\n", .{
                    path,                                    @as(f64, @floatFromInt(pcm.len)) / 16000.0,
                    t_load / 1_000_000,                      tm.mel_ns / 1_000_000,
                    tm.encode_ns / 1_000_000,                tm.enc_frames,
                    if (tm.ane) "ane" else "cpu",
                    tm.decode_ns / 1_000_000,                total / 1_000_000,
                });
            }
        }
        return;
    }
    if (std.mem.eql(u8, cmd, "dictation")) {
        const action = args.next() orelse return usage();
        var print = false;
        var capture_path: []const u8 = sys.getenv("EKO_CAPTURE_DIR") orelse "";
        while (args.next()) |a| {
            if (std.mem.eql(u8, a, "--print")) {
                print = true;
            } else if (std.mem.eql(u8, a, "--capture-dir")) {
                capture_path = args.next() orelse return usage();
                if (capture_path.len == 0) return usage();
            } else return usage();
        }
        const dir = capture.Dir.from(capture_path) catch |e| bad: {
            err("eko: not capturing: {t}\n", .{e});
            break :bad capture.Dir{};
        };
        if (std.mem.eql(u8, action, "start")) return control.start(modelPath(), &dir);
        const result = if (std.mem.eql(u8, action, "stop"))
            control.stop(if (print) .print else .stop, &dir)
        else if (std.mem.eql(u8, action, "toggle"))
            (try control.toggle(modelPath(), &dir)) orelse return
        else
            return usage();
        if (print and result.exit == 0) out("{s}\n", .{result.text});
        if (result.exit != 0) sys.exit(result.exit);
        return;
    }
    return usage();
}

var file_buf: [limits.max_samples * 2 + 4096]u8 = undefined;

fn readFile(path: [:0]const u8) ![]const u8 {
    const fd = try sys.openZ(path, .{ .ACCMODE = .RDONLY }, 0);
    defer sys.close(fd);
    var n: usize = 0;
    while (n < file_buf.len) {
        const got = try sys.pread(fd, file_buf[n..], n);
        if (got == 0) break;
        n += got;
    }
    return file_buf[0..n];
}

fn usage() void {
    out(
        \\usage: eko dictation start|stop|toggle [--print] [--capture-dir DIR]
        \\       eko transcribe FILE.wav...
        \\       eko inspect MODEL.gguf
        \\
    , .{});
    sys.exit(2);
}

test {
    _ = gguf;
    _ = @import("pool.zig");
    _ = @import("kernels.zig");
    _ = @import("mel.zig");
    _ = @import("parakeet.zig");
    _ = @import("wav.zig");
    _ = @import("proc.zig");
    _ = control;
    _ = session;
    _ = @import("hud.zig");
    _ = @import("paste.zig");
    _ = @import("vad.zig");
    _ = @import("tokens.zig");
    _ = @import("wayland.zig");
    _ = capture;
}
