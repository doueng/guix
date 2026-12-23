//! One dictation, from `eko dictation start` to the typed text, in a
//! process of its own: eko keeps nothing resident between dictations.
//!
//! The start command binds the control socket and forks the session,
//! which at once starts the recorder (pw-record, raw 16 kHz mono s16 on
//! a pipe), then maps the model and faults its pages in on another thread
//! while the person speaks. A stop (or reaching limits.max_seconds) reads
//! on for a short tail, so the words said as the key went up arrive,
//! stops the recorder, transcribes, and types the text (wtype) or hands
//! it to the client that asked to print it. Then the process exits and
//! the kernel takes back everything; the model's pages stay in the page
//! cache for the next dictation.
const std = @import("std");
const linux = std.os.linux;
const assert = std.debug.assert;
const options = @import("options");
const limits = @import("limits.zig");
const proc = @import("proc.zig");
const Engine = @import("engine.zig");
const Pool = @import("pool.zig");
const Hud = @import("hud.zig");
const training = @import("capture.zig");
const facts = @import("facts");
const sys = @import("sys");

fn countWords(text: []const u8) u64 {
    var count: u64 = 0;
    var in_word = false;
    for (text) |ch| {
        const ws = (ch == ' ' or ch == '\t' or ch == '\n' or ch == '\r');
        if (!ws and !in_word) {
            count += 1;
            in_word = true;
        } else if (ws) {
            in_word = false;
        }
    }
    return count;
}

/// Emit dictation metadata ONLY (:eko/span-ms, :eko/ane-active?, :eko/word-count).
/// Strictly zero audio samples and zero transcript text go to the fact ring.
fn emitEkoFacts(span_ms: u64, ane_active: bool, word_count: u64) void {
    if (std.c.getenv("VIRKE_FACTS_DISABLE")) |v| {
        if (std.mem.eql(u8, std.mem.span(v), "1")) return;
    }
    var pbuf: [512]u8 = undefined;
    const rpath = facts.wire.defaultRingPath(&pbuf, "eko") catch return;
    var r = facts.SpscRing.openOrCreate(rpath, .eko) catch return;
    defer r.close();
    var ts: linux.timespec = undefined;
    _ = linux.clock_gettime(.REALTIME, &ts);
    const tx_ns: i64 = @as(i64, ts.sec) * std.time.ns_per_s + ts.nsec;
    const eid = facts.entityId("eko/dictation", "local");
    _ = r.pushInt(tx_ns, eid, "eko", "span-ms", @intCast(span_ms), .assert);
    _ = r.pushBool(tx_ns, eid, "eko", "ane-active?", ane_active, .assert);
    _ = r.pushInt(tx_ns, eid, "eko", "word-count", @intCast(word_count), .assert);
}

fn cstr(comptime s: []const u8) [*:0]const u8 {
    return (s ++ "\x00")[0..s.len :0];
}
const pw_record = cstr(options.pw_record);
const wtype = cstr(options.wtype);

/// The control protocol: the client sends one command byte and a capture
/// directory ended by a NUL (nothing before it: whatever the start chose);
/// the session answers with one status byte and, for `print`, the text,
/// then closes.
pub const Command = enum(u8) {
    /// Stop and type the text into the focused window.
    stop = 's',
    /// Stop and send the text back instead of typing it.
    print = 'p',
};

pub const Status = enum(u8) {
    ok = '0',
    error_ = '1',
    /// Nothing was said: the transcript is empty.
    silence = '4',
};

/// How long the session reads on after a stop. PipeWire delivers capture
/// a quantum or two late; this tail holds the words said as the key went
/// up. On the M1 (pw-record, 20 ms latency) 2.00 s held gave 2.05 s of
/// audio with a 120 ms tail, so capture runs ~20 ms behind: 80 ms holds it.
pub const tail_ms = 80;

var engine: Engine = .{};
var hud: Hud = .{};
var capture: [limits.max_samples]i16 = undefined;
var pcm: [limits.max_samples]f32 = undefined;
var argv_text: [limits.max_text_bytes + 1]u8 = undefined;

const Loader = struct {
    model: [*:0]const u8,
    err: ?anyerror = null,
    ns: u64 = 0,

    fn run(l: *Loader) void {
        const t0 = proc.now();
        engine.init() catch |e| {
            l.err = e;
            return;
        };
        engine.load(l.model) catch |e| {
            l.err = e;
            return;
        };
        // ane-d packs the encoder from the same file while it prefaults.
        engine.accelBegin(l.model);
        engine.prefault();
        l.ns = proc.now() - t0;
    }
};

fn log(comptime fmt: []const u8, args: anytype) void {
    var buf: [1024]u8 = undefined;
    const s = std.fmt.bufPrint(&buf, fmt ++ "\n", args) catch return;
    proc.writeAll(2, s) catch {};
}

fn recorderArgv() [*:null]const ?[*:0]const u8 {
    const S = struct {
        var custom: [1:null]?[*:0]const u8 = .{null};
        const default = [_:null]?[*:0]const u8{ pw_record, "--raw", "--rate", "16000", "--channels", "1", "--format", "s16", "--latency", "20ms", "-" };
    };
    if (std.c.getenv("EKO_RECORDER")) |r| {
        S.custom[0] = r;
        return &S.custom;
    }
    return &S.default;
}

/// Types text into the focused window: wtype, or $EKO_TYPER (tests), as
/// TYPER -- TEXT.
fn typeText(text: []const u8) !void {
    @memcpy(argv_text[0..text.len], text);
    argv_text[text.len] = 0;
    const typer: [*:0]const u8 = std.c.getenv("EKO_TYPER") orelse wtype;
    const argv = [_:null]?[*:0]const u8{ typer, "--", @ptrCast(&argv_text) };
    const child = try proc.spawn(&argv, false);
    const status = proc.wait(child.pid);
    if (status != 0) return error.TyperFailed;
}

/// The bytes up to a NUL, or null when they do not come within 200 ms.
fn readDir(client: proc.fd_t) ?training.Dir {
    var d: training.Dir = .{};
    const deadline = proc.now() + 200 * std.time.ns_per_ms;
    while (d.len < d.buf.len) {
        const t = proc.now();
        if (t >= deadline) return null;
        var fds = [_]linux.pollfd{.{ .fd = client, .events = linux.POLL.IN }};
        if (linux.poll(&fds, 1, @intCast((deadline - t) / std.time.ns_per_ms + 1)) != 1) return null;
        const n = proc.read(client, d.buf[d.len..]) catch return null;
        if (n == 0) return null;
        if (std.mem.indexOfScalar(u8, d.buf[d.len..][0..n], 0)) |end| {
            d.len += end;
            return d;
        }
        d.len += n;
    }
    return null;
}

/// The session: `listener` is the bound, listening control socket.
/// `start_dir` is where to keep the clip, unless the stop names another.
/// Returns the process exit status.
pub fn run(listener: proc.fd_t, socket_path: [*:0]const u8, model: [*:0]const u8, start_dir: *const training.Dir) u8 {
    const t_start = proc.now();
    const recorder = proc.spawn(recorderArgv(), true) catch |e| {
        log("eko: recorder: {t}", .{e});
        return 1;
    };
    var loader: Loader = .{ .model = model };
    const loader_thread = std.Thread.spawn(.{ .stack_size = 1024 * 1024 }, Loader.run, .{&loader}) catch |e| {
        log("eko: loader thread: {t}", .{e});
        return 1;
    };

    if (std.c.getenv("EKO_NO_HUD") == null) hud.show() catch |e| log("eko: no HUD: {t}", .{e});

    const bytes: []u8 = std.mem.sliceAsBytes(&capture);
    var got: usize = 0; // bytes captured
    var t_first: u64 = 0;
    var client: proc.fd_t = -1;
    var command: Command = .stop;
    var capture_dir = start_dir.*;
    var t_stop: u64 = 0;
    var recorder_open = true;

    // Record until a stop arrives, the recorder ends or the buffer fills.
    while (t_stop == 0 and recorder_open and got < bytes.len) {
        var fds = [_]linux.pollfd{
            .{ .fd = recorder.out, .events = linux.POLL.IN },
            .{ .fd = listener, .events = linux.POLL.IN },
            .{ .fd = hud.fd(), .events = linux.POLL.IN },
        };
        _ = linux.poll(&fds, fds.len, -1);
        if (fds[2].revents != 0) hud.dispatch();
        if (fds[0].revents != 0) {
            const n = proc.read(recorder.out, bytes[got..]) catch 0;
            if (n == 0) recorder_open = false;
            if (got == 0 and n > 0) t_first = proc.now();
            got += n;
            hud.level(capture[(got - n) / 2 .. got / 2]);
            hud.tick();
        }
        if (fds[1].revents != 0) {
            const c: proc.fd_t = @intCast(linux.accept4(listener, null, null, linux.SOCK.CLOEXEC));
            if (c >= 0) {
                // A client that connects and says nothing (a start or
                // toggle checking for a session) is dropped after 200 ms.
                var b: [1]u8 = .{0};
                var cfd = [_]linux.pollfd{.{ .fd = c, .events = linux.POLL.IN }};
                const ready = linux.poll(&cfd, 1, 200) == 1;
                const n = if (ready) proc.read(c, &b) catch 0 else 0;
                if (n == 1 and (b[0] == @intFromEnum(Command.stop) or b[0] == @intFromEnum(Command.print))) {
                    client = c;
                    command = @enumFromInt(b[0]);
                    t_stop = proc.now();
                } else proc.close(c);
            }
        }
    }
    if (t_stop == 0) t_stop = proc.now();
    hud.dispatch();
    hud.draw(.transcribing);
    // A new `start` from here on begins a new session.
    _ = linux.unlink(socket_path);
    proc.close(listener);

    // The tail: what was said as the key went up.
    const tail_end = t_stop + tail_ms * std.time.ns_per_ms;
    while (recorder_open and got < bytes.len) {
        const t = proc.now();
        if (t >= tail_end) break;
        var fds = [_]linux.pollfd{.{ .fd = recorder.out, .events = linux.POLL.IN }};
        _ = linux.poll(&fds, 1, @intCast((tail_end - t) / std.time.ns_per_ms + 1));
        if (fds[0].revents == 0) continue;
        const n = proc.read(recorder.out, bytes[got..]) catch 0;
        if (n == 0) recorder_open = false;
        got += n;
    }
    proc.kill(recorder.pid, .TERM);
    proc.close(recorder.out);
    _ = proc.wait(recorder.pid);

    if (client >= 0) if (readDir(client)) |d| if (d.len > 0) {
        capture_dir = d;
    };

    const samples = got / 2;
    const lag_ms: i64 = if (t_first == 0) 0 else @as(i64, @intCast((t_stop - t_start) / std.time.ns_per_ms)) - @as(i64, @intCast(samples / 16));
    for (capture[0..samples], pcm[0..samples]) |s, *f| f.* = @as(f32, @floatFromInt(s)) / 32768.0;

    loader_thread.join();
    if (loader.err) |e| {
        log("eko: model: {t}", .{e});
        reply(client, .error_, "eko: the model did not load");
        return 1;
    }
    Pool.pin(limits.p_core_first);
    // A cold ane-d still loading: the CPU this time, the engine next time.
    _ = engine.accelReady(0);
    defer engine.accelClose();
    const text = engine.transcribe(pcm[0..samples]);
    const t_done = proc.now();
    var status: Status = if (text.len == 0) .silence else .ok;
    if (command == .stop and text.len > 0) {
        typeText(text) catch |e| {
            log("eko: typing: {t}", .{e});
            status = .error_;
        };
    }
    const t_typed = proc.now();
    hud.hide();
    reply(client, status, if (command == .print) text else "");
    if (capture_dir.len > 0 and text.len > 0) training.save(capture_dir.slice(), .{
        .samples = capture[0..samples],
        .text = text,
        .model = std.fs.path.basename(std.mem.span(model)),
        .unix_ns = sys.nanoTimestamp(),
    }) catch |e| log("eko: capture to {s}: {t}", .{ capture_dir.slice(), e });
    const tm = engine.timing;
    emitEkoFacts((t_done - t_stop) / std.time.ns_per_ms, tm.ane, countWords(text));
    log("eko: {d:.2}s audio, first sample {d}ms after start, lag {d}ms, load+prefault {d}ms, mel {d}ms, encode {d}ms ({s}), decode {d}ms, stop to text {d}ms, to typed {d}ms, {d} bytes", .{
        @as(f64, @floatFromInt(samples)) / 16000.0,
        if (t_first == 0) 0 else (t_first - t_start) / std.time.ns_per_ms,
        lag_ms,
        loader.ns / std.time.ns_per_ms,
        tm.mel_ns / std.time.ns_per_ms,
        tm.encode_ns / std.time.ns_per_ms,
        if (tm.ane) "ane" else "cpu",
        tm.decode_ns / std.time.ns_per_ms,
        (t_done - t_stop) / std.time.ns_per_ms,
        (t_typed - t_stop) / std.time.ns_per_ms,
        text.len,
    });
    return if (status == .error_) 1 else 0;
}

fn reply(client: proc.fd_t, status: Status, text: []const u8) void {
    if (client < 0) return;
    proc.writeAll(client, &.{@intFromEnum(status)}) catch {};
    proc.writeAll(client, text) catch {};
    proc.close(client);
}
