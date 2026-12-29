const std = @import("std");
const linux = std.os.linux;
const assert = std.debug.assert;
const options = @import("options");
const limits = @import("limits.zig");
const proc = @import("proc.zig");
const Engine = @import("engine.zig");
const Pool = @import("pool.zig");
const Hud = @import("hud.zig");
const paste = @import("paste.zig");
const vad = @import("vad.zig");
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
const wl_copy = cstr(options.wl_copy);
const wl_paste = cstr(options.wl_paste);

pub const Command = enum(u8) {
    stop = 's',
    print = 'p',
};

pub const Status = enum(u8) {
    ok = '0',
    error_ = '1',
    silence = '4',
};

/// Base release tail after key-up. PipeWire delivers capture ~20 ms behind;
/// adaptive VAD shortens this to 25-50 ms after pre-release quiet and extends
/// up to max_tail_ms if sustained speech continues past key-up.
pub const tail_ms = 80;
const max_tail_ms = 160;
const speculative_quiet_ms = 240;
const max_burst_ahead_ms = 500;

var engine: Engine = .{};
var hud: Hud = .{};
var capture: [limits.max_samples]i16 = undefined;
var pcm: [limits.max_samples]f32 = undefined;
var argv_text: [limits.max_text_bytes + 1]u8 = undefined;
var spec_text_buf: [limits.max_text_bytes]u8 = undefined;
var live_emitted_buf: [limits.max_text_bytes]u8 = undefined;

const Loader = struct {
    model: [*:0]const u8,
    err: ?anyerror = null,
    ns: u64 = 0,
    done: std.atomic.Value(bool) = .init(false),

    fn run(l: *Loader) void {
        defer l.done.store(true, .release);
        const t0 = proc.now();
        engine.init() catch |e| {
            l.err = e;
            return;
        };
        engine.load(l.model) catch |e| {
            l.err = e;
            return;
        };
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

fn typeText(text: []const u8) !void {
    // Explicit EKO_TYPER (tests / user override) always wins; otherwise prefer
    // clipboard paste (wl-copy + Shift+Insert) to avoid wtype's ~10 ms/char lag,
    // falling back to wtype -- text if clipboard tools or Wayland are unavailable.
    if (std.c.getenv("EKO_TYPER")) |typer| {
        @memcpy(argv_text[0..text.len], text);
        argv_text[text.len] = 0;
        const argv = [_:null]?[*:0]const u8{ typer, "--", @ptrCast(&argv_text) };
        const child = try proc.spawn(&argv, false);
        const status = proc.wait(child.pid);
        if (status != 0) return error.TyperFailed;
        return;
    }
    if (paste.paste(text, wtype, wl_copy, wl_paste)) return;
    @memcpy(argv_text[0..text.len], text);
    argv_text[text.len] = 0;
    const argv = [_:null]?[*:0]const u8{ wtype, "--", @ptrCast(&argv_text) };
    const child = try proc.spawn(&argv, false);
    const status = proc.wait(child.pid);
    if (status != 0) return error.TyperFailed;
}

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

fn liveTypeEnabled() bool {
    if (std.c.getenv("EKO_LIVE_TYPE")) |v| {
        const s = std.mem.span(v);
        return std.mem.eql(u8, s, "1") or std.mem.eql(u8, s, "true");
    }
    return false;
}

/// Returns the end byte offset of the last complete space-delimited word at or
/// after `emitted`, so incremental live typing never splits a BPE subword.
pub fn liveCommitBoundary(emitted: usize, committed: []const u8) usize {
    if (committed.len <= emitted) return emitted;
    if (std.mem.lastIndexOfScalar(u8, committed[emitted..], ' ')) |rel| {
        return emitted + rel + 1;
    }
    return emitted;
}

/// Returns the untyped suffix of `final_text` after already-emitted `prefix`.
pub fn liveSuffix(prefix: []const u8, final_text: []const u8) []const u8 {
    if (prefix.len == 0) return final_text;
    if (std.mem.startsWith(u8, final_text, prefix)) return final_text[prefix.len..];
    var common: usize = 0;
    const lim = @min(prefix.len, final_text.len);
    while (common < lim and prefix[common] == final_text[common]) : (common += 1) {}
    return final_text[common..];
}

fn streamConfig() struct { enabled: bool, force: bool } {
    if (std.c.getenv("EKO_STREAM")) |v| {
        const s = std.mem.span(v);
        if (std.mem.eql(u8, s, "0")) return .{ .enabled = false, .force = false };
        if (std.mem.eql(u8, s, "force")) return .{ .enabled = true, .force = true };
    }
    return .{ .enabled = true, .force = false };
}

fn convertPcm(from: usize, to: usize) void {
    for (capture[from..to], pcm[from..to]) |s, *f| f.* = @as(f32, @floatFromInt(s)) / 32768.0;
}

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
    var got: usize = 0;
    var pcm_len: usize = 0;
    var t_first: u64 = 0;
    var client: proc.fd_t = -1;
    var command: Command = .stop;
    var capture_dir = start_dir.*;
    var t_stop: u64 = 0;
    var recorder_open = true;

    const scfg = streamConfig();
    var stream_on = scfg.enabled;
    const live_type = stream_on and liveTypeEnabled();
    var live_emitted_len: usize = 0;
    var stream = Engine.Stream.init();
    var loader_joined = false;
    var accel_polled_ready = false;
    var tracker: vad.Tracker = .{};
    var spec_ready = false;
    var spec_len: usize = 0;
    var spec_resume_samples: usize = 0;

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
            const new_samples = got / 2;
            if (new_samples > pcm_len) {
                hud.level(capture[pcm_len..new_samples]);
                hud.tick();
                convertPcm(pcm_len, new_samples);
                tracker.push(pcm[pcm_len..new_samples], false);
                if (spec_ready) {
                    if (tracker.last_speech) {
                        spec_resume_samples += new_samples - pcm_len;
                        if (spec_resume_samples >= 2 * vad.frame_samples) {
                            spec_ready = false;
                            spec_len = 0;
                            spec_resume_samples = 0;
                        }
                    } else if (tracker.last_quiet) {
                        spec_resume_samples = 0;
                    }
                }
                pcm_len = new_samples;
                if (stream_on and !scfg.force and stream.chunks_run == 0) {
                    const elapsed_ms = (proc.now() - t_start) / std.time.ns_per_ms;
                    const audio_ms = pcm_len / (limits.sample_rate / 1000);
                    if (audio_ms > elapsed_ms + max_burst_ahead_ms) stream_on = false;
                }
            }
        }
        if (fds[1].revents != 0) {
            const c: proc.fd_t = @intCast(linux.accept4(listener, null, null, linux.SOCK.CLOEXEC));
            if (c >= 0) {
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

        // Overlap buffered streaming with live capture once the model is loaded
        // and ANE (if pending) is ready. Skip non-realtime burst feeds unless forced.
        if (t_stop == 0 and recorder_open and stream_on) {
            if (!loader_joined and loader.done.load(.acquire)) {
                loader_thread.join();
                loader_joined = true;
                if (loader.err == null) Pool.pin(limits.p_core_first);
            }
            if (loader_joined and loader.err == null) {
                if (!accel_polled_ready) {
                    if (engine.accelReady(0) or !@import("ane.zig").isPending()) {
                        accel_polled_ready = true;
                    }
                }
                if (accel_polled_ready) {
                    if (!spec_ready and stream.readyForChunk(pcm_len)) {
                        const need = if (!stream.initialized)
                            (stream.chunk_frames + stream.right_frames) * @import("parakeet.zig").samples_per_enc_frame
                        else
                            stream.chunk_frames * @import("parakeet.zig").samples_per_enc_frame;
                        if (stream.feed(&engine, pcm[0 .. stream.next_audio_read + need]) > 0 and live_type) {
                            const committed = stream.committedText(&engine);
                            const next_end = liveCommitBoundary(live_emitted_len, committed);
                            if (next_end > live_emitted_len and next_end <= live_emitted_buf.len) {
                                const delta = committed[live_emitted_len..next_end];
                                if (typeText(delta)) |_| {
                                    @memcpy(live_emitted_buf[0..next_end], committed[0..next_end]);
                                    live_emitted_len = next_end;
                                } else |_| {}
                            }
                        }
                    } else if (!spec_ready and !live_type and stream.chunks_run > 0 and tracker.heard_speech and tracker.quietMs() >= speculative_quiet_ms) {
                        // Speculative pre-finalize on a value copy of `stream` so resumed
                        // speech can discard it and keep streaming without losing state.
                        var spec_copy = stream;
                        const txt = spec_copy.finish(&engine, pcm[0..pcm_len]);
                        if (txt.len > 0) {
                            @memcpy(spec_text_buf[0..txt.len], txt);
                            spec_len = txt.len;
                            spec_ready = true;
                            spec_resume_samples = 0;
                        }
                    }
                }
            }
        }
    }
    if (t_stop == 0) t_stop = proc.now();
    hud.dispatch();
    hud.draw(.transcribing);
    _ = linux.unlink(socket_path);
    proc.close(listener);

    if (!spec_ready) {
        const init_tail = tracker.adaptiveTailMs(tail_ms);
        var tail_end = t_stop + init_tail * std.time.ns_per_ms;
        const base_due = t_stop + tail_ms * std.time.ns_per_ms;
        const max_due = t_stop + max_tail_ms * std.time.ns_per_ms;
        while (recorder_open and got < bytes.len) {
            const t = proc.now();
            if (t >= tail_end) break;
            var fds = [_]linux.pollfd{.{ .fd = recorder.out, .events = linux.POLL.IN }};
            _ = linux.poll(&fds, 1, @intCast((tail_end - t) / std.time.ns_per_ms + 1));
            if (fds[0].revents == 0) continue;
            const n = proc.read(recorder.out, bytes[got..]) catch 0;
            if (n == 0) recorder_open = false;
            got += n;
            const new_samples = got / 2;
            if (new_samples > pcm_len) {
                convertPcm(pcm_len, new_samples);
                tracker.push(pcm[pcm_len..new_samples], true);
                pcm_len = new_samples;
                // Restore full base tail if a soft trailing consonant arrives after
                // pre-release quiet credit; extend up to max_tail_ms on active speech.
                if (!tracker.last_quiet and base_due > tail_end) tail_end = base_due;
                if (tracker.tail_speech_samples >= 2 * vad.frame_samples) {
                    const want = proc.now() + 60 * std.time.ns_per_ms;
                    tail_end = @max(tail_end, @min(want, max_due));
                }
            }
        }
    }
    proc.kill(recorder.pid, .TERM);
    proc.close(recorder.out);
    _ = proc.wait(recorder.pid);

    if (client >= 0) if (readDir(client)) |d| if (d.len > 0) {
        capture_dir = d;
    };

    const samples = got / 2;
    if (samples > pcm_len) {
        convertPcm(pcm_len, samples);
        pcm_len = samples;
    }
    const lag_ms: i64 = if (t_first == 0) 0 else @as(i64, @intCast((t_stop - t_start) / std.time.ns_per_ms)) - @as(i64, @intCast(samples / 16));

    if (!loader_joined) loader_thread.join();
    if (loader.err) |e| {
        log("eko: model: {t}", .{e});
        reply(client, .error_, "eko: the model did not load");
        return 1;
    }
    Pool.pin(limits.p_core_first);
    _ = engine.accelReady(0);
    defer engine.accelClose();

    var mode_tag: []const u8 = "offline";
    const text = if (spec_ready) blk: {
        mode_tag = "spec";
        break :blk spec_text_buf[0..spec_len];
    } else if (stream_on and (stream.chunks_run > 0 or scfg.force)) blk: {
        mode_tag = "stream";
        break :blk stream.finish(&engine, pcm[0..samples]);
    } else engine.transcribe(pcm[0..samples]);

    const t_done = proc.now();
    var status: Status = if (text.len == 0) .silence else .ok;
    if (command == .stop and text.len > 0) {
        const to_type = if (live_emitted_len > 0) liveSuffix(live_emitted_buf[0..live_emitted_len], text) else text;
        if (to_type.len > 0) {
            typeText(to_type) catch |e| {
                log("eko: typing: {t}", .{e});
                status = .error_;
            };
        }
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
    log("eko: {d:.2}s audio, first sample {d}ms after start, lag {d}ms, load+prefault {d}ms, mel {d}ms, encode {d}ms ({s},{s}), decode {d}ms, stop to text {d}ms, to typed {d}ms, {d} bytes", .{
        @as(f64, @floatFromInt(samples)) / 16000.0,
        if (t_first == 0) 0 else (t_first - t_start) / std.time.ns_per_ms,
        lag_ms,
        loader.ns / std.time.ns_per_ms,
        tm.mel_ns / std.time.ns_per_ms,
        tm.encode_ns / std.time.ns_per_ms,
        if (tm.ane) "ane" else "cpu",
        mode_tag,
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

test "liveCommitBoundary emits only complete words and liveSuffix avoids duplicates" {
    try std.testing.expectEqual(@as(usize, 0), liveCommitBoundary(0, "hello"));
    try std.testing.expectEqual(@as(usize, 6), liveCommitBoundary(0, "hello wor"));
    try std.testing.expectEqual(@as(usize, 12), liveCommitBoundary(6, "hello world how"));
    try std.testing.expectEqualStrings("world!", liveSuffix("hello ", "hello world!"));
    try std.testing.expectEqualStrings("", liveSuffix("done", "done"));
    try std.testing.expectEqualStrings("there", liveSuffix("hello ", "hello there"));
}
