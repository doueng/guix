//! `keyway run`: one thread reads the keyboard (grabbed), the trackpad (not
//! grabbed, only touches) and the socket; the engine's output goes to a uinput
//! keyboard. Nothing allocates after start, and an idle keyboard costs no wakeups.
//!
//! Failure safety. A crash closes the keyboard's fd, which ends the grab, so the
//! raw keyboard types again. A hang is caught by the watchdog thread, which ends
//! the grab when one batch of events takes over 500 ms. The escape chord
//! (:escape, Left Ctrl+Space+Escape) ends the grab from the keyboard itself, and
//! pressing it again takes the keyboard back.
const std = @import("std");
const linux = std.os.linux;
const assert = std.debug.assert;
const sys = @import("sys.zig");
const edn = @import("edn.zig");
const config = @import("config.zig");
const engine = @import("engine.zig");
const main = @import("main.zig");
const synth = @import("synth.zig");

pub const Options = struct {
    config_path: []const u8,
    doc: *edn.Doc,
    cfg: *config.Config,
    eng: *engine.Engine,
    args: []const []const u8,
};

const max_clients = 4;
const max_line = 2048;
const max_sources = 2;

const Client = struct { fd: i32 = -1, len: u16 = 0, buf: [max_line]u8 = undefined };

const Source = struct { fd: i32 = -1, path: []const u8 = "", grabbed: bool = false };

// Tokens in epoll_event.data.
const tok_timer = 1;
const tok_listen = 2;
const tok_signal = 3;
const tok_trackpad = 4;
const tok_source = 8; // + index
const tok_client = 16; // + index

const State = struct {
    o: Options,
    ep: i32,
    timer: i32,
    listen: i32,
    sig: i32,
    out: i32,
    pointer: i32,
    trackpad: i32 = -1,
    sources: [max_sources]Source = [_]Source{.{}} ** max_sources,
    clients: [max_clients]Client = [_]Client{.{}} ** max_clients,
    /// The user wants the keyboard grabbed; it is, once no key is down.
    want_grab: bool = true,
    queue: synth.Queue = .{},
    /// A reloaded config waiting for every key to be released.
    spare_ready: bool = false,
    /// Monotonic ms of the last physical key from the keyboard, 0 before any.
    last_key_ms: u64 = 0,
    /// The last grab failed because another process holds the device.
    grab_busy: bool = false,
    socket_path: []const u8,
    batch: [512]sys.InputEvent = undefined,
    batch_len: u16 = 0,
};

/// The spare config a reload compiles into, swapped in when the engine is idle.
var spare_doc: edn.Doc = .{ .src = "" };
var spare_cfg: config.Config = .{};
var live_src: []const u8 = "";
var spare_src: []const u8 = "";

/// Microsecond time the current batch started, 0 when idle; the watchdog reads it.
var busy_since = std.atomic.Value(u64).init(0);

/// The startup step under way, so a failure names it: main prints it with the
/// error and errno instead of a bare `error: Sys`.
pub var stage: []const u8 = "arguments";
var watched_fd = std.atomic.Value(i32).init(-1);

pub fn run(o: Options) !void {
    var socket_path: []const u8 = "/run/keyway.sock";
    var owner: ?[2]u32 = null;
    var i: usize = 0;
    while (i < o.args.len) : (i += 1) {
        const a = o.args[i];
        if (std.mem.eql(u8, a, "--socket") and i + 1 < o.args.len) {
            socket_path = o.args[i + 1];
            i += 1;
        } else if (std.mem.eql(u8, a, "--owner") and i + 1 < o.args.len) {
            var parts = std.mem.splitScalar(u8, o.args[i + 1], ':');
            const uid = std.fmt.parseInt(u32, parts.next() orelse "", 10) catch return main.fatal("--owner UID:GID", .{});
            const gid = std.fmt.parseInt(u32, parts.next() orelse "", 10) catch return main.fatal("--owner UID:GID", .{});
            owner = .{ uid, gid };
            i += 1;
        } else return main.fatal("run: unknown argument {s}", .{a});
    }
    live_src = o.doc.src;
    const cfg = o.cfg;
    if (cfg.device.len == 0) return main.fatal("{s}: no :device", .{o.config_path});

    stage = "epoll, timer";
    var st: State = .{
        .o = o,
        .ep = try sys.fd(linux.epoll_create1(linux.EPOLL.CLOEXEC)),
        .timer = try sys.fd(linux.timerfd_create(.MONOTONIC, .{ .NONBLOCK = true, .CLOEXEC = true })),
        .listen = -1,
        .sig = -1,
        .out = -1,
        .pointer = -1,
        .socket_path = socket_path,
    };

    stage = "signals";
    // Signals arrive as reads, so a stop releases every key before exit.
    var mask = linux.sigemptyset();
    linux.sigaddset(&mask, linux.SIG.TERM);
    linux.sigaddset(&mask, linux.SIG.INT);
    linux.sigaddset(&mask, linux.SIG.HUP);
    _ = try sys.check(linux.sigprocmask(linux.SIG.BLOCK, &mask, null));
    st.sig = try sys.fd(linux.signalfd(-1, &mask, linux.SFD.CLOEXEC | linux.SFD.NONBLOCK));

    const kbd = sys.open(cfg.device, false) catch return main.fatal("{s}: {s}", .{ cfg.device, @tagName(sys.last_errno) });
    stage = "keyboard clock";
    try sys.setClockMonotonic(kbd);
    var id: sys.InputId = undefined;
    stage = "keyboard id";
    try sys.ioctl(kbd, sys.EVIOCGID, @intFromPtr(&id));
    st.sources[0] = .{ .fd = kbd, .path = cfg.device };

    // The virtual keyboard keeps the internal keyboard's bus and ids, so libinput's
    // Apple SPI quirk tags it internal and disable-while-typing still pairs it
    // with the trackpad.
    var codes: [768]u16 = undefined;
    st.out = sys.createUinput("keyway", id, sys.keyboardCodes(&codes), false) catch
        return main.fatal("/dev/uinput: {s}", .{@tagName(sys.last_errno)});
    st.pointer = sys.createUinput("keyway pointer", .{ .bustype = sys.BUS_VIRTUAL, .vendor = 0x6b77, .product = 2, .version = 1 }, &.{}, true) catch
        return main.fatal("/dev/uinput: {s}", .{@tagName(sys.last_errno)});

    if (cfg.trackpad.len > 0) {
        if (sys.open(cfg.trackpad, false)) |tp| {
            st.trackpad = tp;
            try add(st.ep, tp, tok_trackpad);
        } else |_| log("trackpad {s}: {s}; tap-hold waits for its timeout", .{ cfg.trackpad, @tagName(sys.last_errno) });
    }

    stage = "socket";
    st.listen = try listenOn(socket_path, owner);
    stage = "epoll";
    try add(st.ep, st.timer, tok_timer);
    try add(st.ep, st.listen, tok_listen);
    try add(st.ep, st.sig, tok_signal);
    try add(st.ep, kbd, tok_source);

    watched_fd.store(kbd, .release);
    stage = "watchdog";
    const dog = try std.Thread.spawn(.{ .stack_size = 64 * 1024 }, watchdog, .{});
    dog.detach();

    log("keyway: {s}, {d} layers, {d} apps; socket {s}", .{ o.config_path, cfg.layer_count, cfg.app_count, socket_path });
    tryGrab(&st);
    if (!st.sources[0].grabbed and st.grab_busy) {
        // Another remapper (kanata, the fallback) holds the keyboard: stand by
        // rather than take it at the next key. `keyway grab` takes it over.
        st.want_grab = false;
        log("keyway: standby: another process holds the keyboard; `keyway grab` takes it", .{});
    }
    stage = "loop";

    var events: [16]linux.epoll_event = undefined;
    while (true) {
        const n = sys.check(linux.epoll_wait(st.ep, &events, events.len, -1)) catch |err| {
            if (sys.last_errno == .INTR) continue;
            return err;
        };
        busy_since.store(sys.nowUs(), .release);
        for (events[0..n]) |ev| {
            const t = ev.data.u64;
            switch (t) {
                tok_timer => {
                    var buf: [8]u8 = undefined;
                    _ = linux.read(st.timer, &buf, 8);
                },
                tok_listen => accept(&st),
                tok_signal => if (signal(&st)) return,
                tok_trackpad => trackpad(&st),
                tok_source...tok_source + max_sources - 1 => source(&st, @intCast(t - tok_source)),
                tok_client...tok_client + max_clients - 1 => clientRead(&st, @intCast(t - tok_client)),
                else => unreachable,
            }
        }
        const now = sys.nowMs();
        st.o.eng.tick(now);
        pump(&st, now);
        flush(&st);
        if (st.spare_ready and st.o.eng.idle()) swap(&st);
        arm(&st);
        busy_since.store(0, .release);
    }
}

fn log(comptime fmt: []const u8, args: anytype) void {
    std.debug.print(fmt ++ "\n", args);
}

fn add(ep: i32, f: i32, token: u64) !void {
    var ev: linux.epoll_event = .{ .events = linux.EPOLL.IN, .data = .{ .u64 = token } };
    _ = try sys.check(linux.epoll_ctl(ep, linux.EPOLL.CTL_ADD, f, &ev));
}

fn listenOn(path: []const u8, owner: ?[2]u32) !i32 {
    const s = try sys.fd(linux.socket(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.CLOEXEC | linux.SOCK.NONBLOCK, 0));
    var addr: linux.sockaddr.un = .{ .family = linux.AF.UNIX, .path = [_]u8{0} ** 108 };
    if (path.len >= addr.path.len) return main.fatal("socket path too long", .{});
    @memcpy(addr.path[0..path.len], path);
    _ = linux.unlink(@ptrCast(&addr.path));
    _ = try sys.check(linux.bind(s, @ptrCast(&addr), @sizeOf(linux.sockaddr.un)));
    // Only the owner may connect: any process that can may type as the user.
    _ = try sys.check(linux.chmod(@ptrCast(&addr.path), 0o600));
    if (owner) |ow| {
        const at_fdcwd: usize = @bitCast(@as(isize, linux.AT.FDCWD));
        _ = try sys.check(linux.syscall5(.fchownat, at_fdcwd, @intFromPtr(&addr.path), ow[0], ow[1], 0));
    }
    _ = try sys.check(linux.listen(s, 8));
    return s;
}

fn watchdog() void {
    while (true) {
        std.Thread.sleep(std.time.ns_per_s);
        const since = busy_since.load(.acquire);
        if (since != 0 and sys.nowUs() -| since > 500_000) {
            const f = watched_fd.load(.acquire);
            _ = linux.ioctl(f, sys.EVIOCGRAB, 0);
            log("keyway: watchdog: a batch took over 500 ms; keyboard released", .{});
            linux.exit_group(70);
        }
    }
}

fn tryGrab(st: *State) void {
    if (!st.want_grab) return;
    st.grab_busy = false;
    for (&st.sources) |*s| {
        if (s.fd < 0 or s.grabbed) continue;
        // Grabbing while a key is down would keep its release from the compositor,
        // which would repeat it forever.
        var bits: [96]u8 = undefined;
        sys.keysDown(s.fd, &bits) catch continue;
        if (sys.anyDown(&bits)) continue;
        sys.ioctl(s.fd, sys.EVIOCGRAB, 1) catch {
            st.grab_busy = sys.last_errno == .BUSY;
            log("keyway: grab {s}: {s}", .{ s.path, @tagName(sys.last_errno) });
            continue;
        };
        s.grabbed = true;
        log("keyway: grabbed {s}", .{s.path});
    }
}

fn ungrab(st: *State, why: []const u8) void {
    st.o.eng.releaseAll();
    flush(st);
    for (&st.sources) |*s| {
        if (s.fd < 0 or !s.grabbed) continue;
        _ = linux.ioctl(s.fd, sys.EVIOCGRAB, 0);
        s.grabbed = false;
    }
    log("keyway: keyboard released ({s})", .{why});
}

fn grabbed(st: *const State, i: u8) bool {
    return st.sources[i].grabbed;
}

fn source(st: *State, i: u8) void {
    const s = &st.sources[i];
    var buf: [64]sys.InputEvent = undefined;
    while (true) {
        const n = sys.readEvents(s.fd, &buf) catch {
            log("keyway: read {s}: {s}", .{ s.path, @tagName(sys.last_errno) });
            if (i == 0) {
                cleanup(st);
                linux.exit_group(1);
            }
            _ = linux.epoll_ctl(st.ep, linux.EPOLL.CTL_DEL, s.fd, null);
            sys.close(s.fd);
            s.* = .{};
            return;
        };
        if (n == 0) break;
        for (buf[0..n]) |ev| {
            if (ev.type == sys.EV_SYN and ev.code == sys.SYN_DROPPED) {
                resync(st, s.fd, ev.ms());
                continue;
            }
            if (ev.type != sys.EV_KEY or ev.value == 2) continue;
            if (i == 0) st.last_key_ms = sys.nowMs();
            if (!s.grabbed) {
                // Ungrabbed, keys reach the compositor raw; keyway only watches for
                // the escape chord, which takes the keyboard back.
                watchEscape(st, ev.code, ev.value == 1);
                continue;
            }
            st.o.eng.feed(ev.code, ev.value == 1, ev.ms());
            flush(st);
            if (i == 0) lat.add(sys.nowUs() -| ev.us());
            if (st.o.eng.escaped) {
                st.o.eng.escaped = false;
                st.want_grab = false;
                ungrab(st, "escape chord");
                // Forget the chord's own keys: their releases go to the compositor.
                st.o.eng.phys = @TypeOf(st.o.eng.phys).initEmpty();
                escape_down = @TypeOf(escape_down).initEmpty();
            }
        }
    }
    if (!s.grabbed) tryGrab(st);
}

/// From each grabbed key's kernel timestamp to its output's write, in real use:
/// what keyway adds, read back by `keyway state` for the soak (T259).
const Latency = struct {
    /// Bucket i counts samples under 2^i us.
    buckets: [24]u32 = [_]u32{0} ** 24,
    n: u32 = 0,
    max: u64 = 0,

    fn add(l: *Latency, us: u64) void {
        const i: usize = @min(l.buckets.len - 1, std.math.log2_int_ceil(u64, @max(us, 1)));
        l.buckets[i] +|= 1;
        l.n +|= 1;
        l.max = @max(l.max, us);
    }

    /// The bucket bound under which Q percent of the samples fall, in us.
    fn quantile(l: *const Latency, q: u32) u64 {
        if (l.n == 0) return 0;
        var seen: u64 = 0;
        for (l.buckets, 0..) |c, i| {
            seen += c;
            if (seen * 100 >= @as(u64, l.n) * q) return @as(u64, 1) << @intCast(i);
        }
        return l.max;
    }
};
var lat: Latency = .{};

/// Physical keys seen while ungrabbed, for the escape chord.
var escape_down = std.StaticBitSet(config.max_key).initEmpty();

fn watchEscape(st: *State, code: u16, down: bool) void {
    if (code >= config.max_key) return;
    escape_down.setValue(code, down);
    const keys = st.o.cfg.span(st.o.cfg.escape);
    for (keys) |k| if (!escape_down.isSet(k)) return;
    if (!st.want_grab) {
        st.want_grab = true;
        log("keyway: escape chord again; grabbing once every key is up", .{});
    }
}

/// The kernel dropped events: release what is no longer down.
fn resync(st: *State, f: i32, t: u64) void {
    var bits: [96]u8 = undefined;
    sys.keysDown(f, &bits) catch return;
    var it = st.o.eng.phys.iterator(.{});
    while (it.next()) |k| {
        if (bits[k / 8] & (@as(u8, 1) << @intCast(k % 8)) == 0) st.o.eng.feed(@intCast(k), false, t);
    }
    flush(st);
}

fn trackpad(st: *State) void {
    var buf: [64]sys.InputEvent = undefined;
    while (true) {
        const n = sys.readEvents(st.trackpad, &buf) catch {
            _ = linux.epoll_ctl(st.ep, linux.EPOLL.CTL_DEL, st.trackpad, null);
            sys.close(st.trackpad);
            st.trackpad = -1;
            return;
        };
        if (n == 0) return;
        for (buf[0..n]) |ev| {
            if (ev.type == sys.EV_KEY and ev.value == 1 and (ev.code == sys.BTN_TOUCH or ev.code == sys.BTN_LEFT)) {
                st.o.eng.touch(sys.nowMs());
                flush(st);
            }
        }
    }
}

/// Write the engine's output to the virtual keyboard, one frame per event.
fn flush(st: *State) void {
    for (st.o.eng.drain()) |o| {
        emitKey(st, o.code, o.down);
    }
    writeBatch(st);
}

fn emitKey(st: *State, code: u16, down: bool) void {
    if (st.batch_len + 2 > st.batch.len) writeBatch(st);
    st.batch[st.batch_len] = .{ .type = sys.EV_KEY, .code = code, .value = @intFromBool(down) };
    st.batch[st.batch_len + 1] = .{ .type = sys.EV_SYN, .code = sys.SYN_REPORT, .value = 0 };
    st.batch_len += 2;
}

fn writeBatch(st: *State) void {
    if (st.batch_len == 0) return;
    sys.writeAll(st.out, std.mem.sliceAsBytes(st.batch[0..st.batch_len])) catch
        log("keyway: uinput write: {s}", .{@tagName(sys.last_errno)});
    st.batch_len = 0;
}

fn pointerEvents(st: *State, evs: []const sys.InputEvent) void {
    sys.writeAll(st.pointer, std.mem.sliceAsBytes(evs)) catch
        log("keyway: pointer write: {s}", .{@tagName(sys.last_errno)});
}

/// Run synthetic events that are due: one keystroke per millisecond, so the
/// compositor's evdev buffer never overflows on a long `type`.
fn pump(st: *State, now: u64) void {
    while (st.queue.next(now)) |ev| {
        switch (ev.kind) {
            .key => {
                st.o.eng.feed(ev.code, ev.down, now);
                flush(st);
            },
            .raw => emitKey(st, ev.code, ev.down),
            .pause => {},
        }
    }
    writeBatch(st);
}

fn arm(st: *State) void {
    var due: ?u64 = st.o.eng.deadline();
    if (st.queue.due()) |q| {
        if (due == null or q < due.?) due = q;
    }
    var spec: linux.itimerspec = .{ .it_interval = .{ .sec = 0, .nsec = 0 }, .it_value = .{ .sec = 0, .nsec = 0 } };
    if (due) |d| {
        const ms = @max(d, 1);
        spec.it_value = .{ .sec = @intCast(ms / 1000), .nsec = @intCast((ms % 1000) * std.time.ns_per_ms) };
    }
    _ = linux.timerfd_settime(st.timer, .{ .ABSTIME = true }, &spec, null);
}

fn signal(st: *State) bool {
    var info: linux.signalfd_siginfo = undefined;
    while (linux.E.init(linux.read(st.sig, @ptrCast(&info), @sizeOf(linux.signalfd_siginfo))) == .SUCCESS) {
        if (info.signo == linux.SIG.HUP) {
            var msg: [160]u8 = undefined;
            log("keyway: SIGHUP: {s}", .{reload(st, &msg)});
            continue;
        }
        log("keyway: signal {d}; releasing keys and exiting", .{info.signo});
        cleanup(st);
        return true;
    }
    return false;
}

fn cleanup(st: *State) void {
    st.o.eng.releaseAll();
    flush(st);
    for (&st.sources) |*s| if (s.fd >= 0 and s.grabbed) {
        _ = linux.ioctl(s.fd, sys.EVIOCGRAB, 0);
    };
    _ = linux.ioctl(st.out, sys.UI_DEV_DESTROY, 0);
    _ = linux.ioctl(st.pointer, sys.UI_DEV_DESTROY, 0);
    var addr: [109]u8 = [_]u8{0} ** 109;
    @memcpy(addr[0..st.socket_path.len], st.socket_path);
    _ = linux.unlink(@ptrCast(&addr));
}

fn reload(st: *State, msg: []u8) []const u8 {
    const src = main.mapFile(st.o.config_path) catch |err|
        return std.fmt.bufPrint(msg, "error: {s}: {s}", .{ st.o.config_path, @errorName(err) }) catch "error";
    spare_doc.parse(src) catch |err| {
        std.posix.munmap(@alignCast(@constCast(src)));
        return std.fmt.bufPrint(msg, "error: line {d}: {s}", .{ main.lineOf(src, spare_doc.err_at), @errorName(err) }) catch "error";
    };
    config.compile(&spare_cfg, &spare_doc) catch {
        const m = std.fmt.bufPrint(msg, "error: line {d}: {s}", .{ main.lineOf(src, spare_cfg.err_at), spare_cfg.errorMessage() }) catch "error";
        std.posix.munmap(@alignCast(@constCast(src)));
        return m;
    };
    if (spare_src.len > 0) std.posix.munmap(@alignCast(@constCast(spare_src)));
    spare_src = src;
    st.spare_ready = true;
    if (st.o.eng.idle()) swap(st);
    return if (st.spare_ready) "ok: reload waits for every key to be released" else "ok: reloaded";
}

/// Swap the live and spare config; the old one becomes the next spare.
fn swap(st: *State) void {
    assert(st.o.eng.idle());
    const app = st.o.eng.app;
    std.mem.swap(config.Config, st.o.cfg, &spare_cfg);
    std.mem.swap(edn.Doc, st.o.doc, &spare_doc);
    std.mem.swap([]const u8, &live_src, &spare_src);
    st.o.eng.* = engine.Engine.init(st.o.cfg);
    st.o.eng.app = if (app < st.o.cfg.app_count) app else 0;
    st.spare_ready = false;
    log("keyway: config reloaded", .{});
}

fn accept(st: *State) void {
    while (true) {
        const rc = linux.accept4(st.listen, null, null, linux.SOCK.CLOEXEC | linux.SOCK.NONBLOCK);
        if (linux.E.init(rc) != .SUCCESS) return;
        const f: i32 = @intCast(rc);
        const slot = for (&st.clients, 0..) |*c, i| {
            if (c.fd < 0) break i;
        } else {
            _ = linux.write(f, "error: busy\n", 12);
            sys.close(f);
            continue;
        };
        st.clients[slot] = .{ .fd = f };
        add(st.ep, f, tok_client + slot) catch {
            sys.close(f);
            st.clients[slot].fd = -1;
        };
    }
}

fn clientRead(st: *State, i: u8) void {
    const c = &st.clients[i];
    const rc = linux.read(c.fd, c.buf[c.len..].ptr, c.buf.len - c.len);
    const e = linux.E.init(rc);
    if (e == .AGAIN) return;
    if (e != .SUCCESS or rc == 0) return clientClose(st, i);
    c.len += @intCast(rc);
    const nl = std.mem.indexOfScalar(u8, c.buf[0..c.len], '\n') orelse {
        if (c.len == c.buf.len) {
            reply(c.fd, "error: line too long");
            clientClose(st, i);
        }
        return;
    };
    var msg: [512]u8 = undefined;
    reply(c.fd, request(st, c.buf[0..nl], &msg));
    clientClose(st, i);
}

fn clientClose(st: *State, i: u8) void {
    const c = &st.clients[i];
    _ = linux.epoll_ctl(st.ep, linux.EPOLL.CTL_DEL, c.fd, null);
    sys.close(c.fd);
    c.* = .{};
}

fn reply(f: i32, text: []const u8) void {
    _ = linux.write(f, text.ptr, text.len);
    _ = linux.write(f, "\n", 1);
}

/// One request line; returns the reply.
fn request(st: *State, line: []const u8, msg: []u8) []const u8 {
    const sp = std.mem.indexOfScalar(u8, line, ' ') orelse line.len;
    const verb = line[0..sp];
    const arg = if (sp < line.len) line[sp + 1 ..] else "";
    const eng = st.o.eng;
    const cfg = st.o.cfg;
    if (std.mem.eql(u8, verb, "focus")) {
        eng.focus(cfg.appFor(arg));
        return std.fmt.bufPrint(msg, "ok {s}", .{cfg.app_names[eng.app]}) catch "ok";
    }
    if (std.mem.eql(u8, verb, "app")) {
        eng.focus(cfg.appNamed(arg) orelse return "error: no such app");
        return "ok";
    }
    if (std.mem.eql(u8, verb, "state")) {
        const top = if (eng.stack_len > 0) cfg.layer_names[eng.stack[eng.stack_len - 1].layer] else "base";
        // idle_ms: since the last physical key, so a caller can pick a moment the
        // person is not typing; -1 before any.
        const idle: i64 = if (st.last_key_ms == 0) -1 else @intCast(sys.nowMs() -| st.last_key_ms);
        return std.fmt.bufPrint(msg, "ok app={s} layer={s} held={d} grabbed={} queued={d} dropped={d} trackpad={} idle_ms={d} keys={d} lat_p50_us={d} lat_p99_us={d} lat_max_us={d}", .{
            cfg.app_names[eng.app], top,              eng.phys.count(), st.sources[0].grabbed, st.queue.len, eng.dropped, st.trackpad >= 0, idle,
            lat.n,                  lat.quantile(50), lat.quantile(99), lat.max,
        }) catch "ok";
    }
    if (std.mem.eql(u8, verb, "grab")) {
        st.want_grab = true;
        tryGrab(st);
        if (st.sources[0].grabbed) return "ok";
        if (st.grab_busy) {
            st.want_grab = false;
            return "error: another process holds the keyboard; stop it first (herd stop kanata)";
        }
        return "ok: grabbing once every key is up";
    }
    if (std.mem.eql(u8, verb, "ungrab")) {
        st.want_grab = false;
        ungrab(st, "socket");
        return "ok";
    }
    if (std.mem.eql(u8, verb, "reload")) return reload(st, msg);
    if (std.mem.eql(u8, verb, "stall")) {
        // Block the event loop for N ms (at most 2000): the crash-safety check
        // that the watchdog lets go of the keyboard when a batch hangs.
        const ms = std.fmt.parseInt(u64, std.mem.trim(u8, arg, " "), 10) catch return "error: stall MS";
        std.Thread.sleep(@as(u64, @min(ms, 2000)) * std.time.ns_per_ms);
        return "ok";
    }
    if (std.mem.eql(u8, verb, "backlight")) return backlight(arg, msg);
    if (std.mem.eql(u8, verb, "attach")) return attach(st, arg);
    if (std.mem.eql(u8, verb, "move") or std.mem.eql(u8, verb, "click") or std.mem.eql(u8, verb, "wheel")) {
        var evs: [8]sys.InputEvent = undefined;
        const n = synth.pointer(verb, arg, &evs) catch |err| return @errorName(err);
        pointerEvents(st, evs[0..n]);
        return "ok";
    }
    synth.parse(&st.queue, verb, arg, sys.nowMs()) catch |err| {
        return std.fmt.bufPrint(msg, "error: {s}", .{@errorName(err)}) catch "error";
    };
    return "ok";
}

const led = "/sys/class/leds/kbd_backlight/";

/// `backlight N`, `+N` or `-N`: the keyboard backlight, 0 to its maximum (255 on
/// the M1 Air), which only root may write.
fn backlight(arg: []const u8, msg: []u8) []const u8 {
    const max = readNumber(led ++ "max_brightness") orelse return "error: no keyboard backlight";
    const now = readNumber(led ++ "brightness") orelse return "error: no keyboard backlight";
    const a = std.mem.trim(u8, arg, " ");
    if (a.len == 0) return std.fmt.bufPrint(msg, "ok {d}/{d}", .{ now, max }) catch "ok";
    const n = std.fmt.parseInt(i64, a, 10) catch return "error: backlight N, +N or -N";
    const want: i64 = if (a[0] == '+' or a[0] == '-') now + n else n;
    const v: u32 = @intCast(std.math.clamp(want, 0, max));
    var buf: [16]u8 = undefined;
    const text = std.fmt.bufPrint(&buf, "{d}\n", .{v}) catch unreachable;
    const f = sys.open(led ++ "brightness", true) catch return "error: cannot write the backlight";
    defer sys.close(f);
    sys.writeAll(f, text) catch return "error: cannot write the backlight";
    return std.fmt.bufPrint(msg, "ok {d}/{d}", .{ v, max }) catch "ok";
}

fn readNumber(path: []const u8) ?i64 {
    const f = sys.open(path, false) catch return null;
    defer sys.close(f);
    var buf: [32]u8 = undefined;
    const rc = linux.read(f, &buf, buf.len);
    if (linux.E.init(rc) != .SUCCESS) return null;
    return std.fmt.parseInt(i64, std.mem.trim(u8, buf[0..rc], " \n"), 10) catch null;
}

/// Take a bench keyboard (keyway bench) as a second source, so its latency is keyway's.
fn attach(st: *State, path: []const u8) []const u8 {
    const f = sys.open(path, false) catch return "error: open";
    var nb: [80]u8 = undefined;
    if (!std.mem.startsWith(u8, sys.deviceName(f, &nb), "keyway-bench")) {
        sys.close(f);
        return "error: only keyway-bench devices attach";
    }
    sys.setClockMonotonic(f) catch {
        sys.close(f);
        return "error: clock";
    };
    const slot: u8 = 1;
    if (st.sources[slot].fd >= 0) {
        _ = linux.epoll_ctl(st.ep, linux.EPOLL.CTL_DEL, st.sources[slot].fd, null);
        sys.close(st.sources[slot].fd);
    }
    st.sources[slot] = .{ .fd = f, .path = "bench" };
    add(st.ep, f, tok_source + slot) catch return "error: epoll";
    // Its own grab, even in standby: the bench keyboard is keyway's alone.
    sys.ioctl(f, sys.EVIOCGRAB, 1) catch return "error: grab";
    st.sources[slot].grabbed = true;
    return "ok";
}

test "latency quantiles are bucket bounds over the samples" {
    var l: Latency = .{};
    try std.testing.expectEqual(@as(u64, 0), l.quantile(50));
    for (0..98) |_| l.add(40);
    l.add(900);
    l.add(5000);
    try std.testing.expectEqual(@as(u64, 64), l.quantile(50));
    try std.testing.expectEqual(@as(u64, 1024), l.quantile(99));
    try std.testing.expectEqual(@as(u64, 5000), l.max);
    try std.testing.expectEqual(@as(u32, 100), l.n);
}
