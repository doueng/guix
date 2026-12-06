//! `keyway run`: one thread reads the keyboard (grabbed), the trackpad (not
//! grabbed, only touches) and the socket via io_uring; the engine's output goes
//! to a uinput keyboard. Nothing allocates after start, and an idle keyboard
//! costs no wakeups.
//!
//! Hot path: proactive IORING_OP_READs stay armed on evdev and IORING_OP_WRITE
//! submits uinput output together with the re-armed read and any deadline
//! (IORING_ENTER_EXT_ARG), collapsing a keystroke to a single io_uring_enter.
//!
//! Failure safety. A crash closes the keyboard's fd (and the io_uring fd),
//! which ends the grab, so the raw keyboard types again. A hang is caught by
//! the watchdog thread, which ends the grab when one batch of events takes
//! over 500 ms. The escape chord (:escape, Left Ctrl+Space+Escape) ends the
//! grab from the keyboard itself, and pressing it again takes the keyboard back.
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

// Registered fixed-file indices for hot input/output fds.
const fix_out: i32 = 0;
const fix_src0: i32 = 1;
const fix_src1: i32 = 2;
const fix_trackpad: i32 = 3;
const fix_count: u32 = 4;

const Client = struct {
    fd: i32 = -1,
    gen: u16 = 0,
    len: u16 = 0,
    armed: bool = false,
    buf: [max_line]u8 = undefined,
};

const Source = struct {
    fd: i32 = -1,
    path: []const u8 = "",
    grabbed: bool = false,
    gen: u16 = 0,
    armed: bool = false,
    buf: [64]sys.InputEvent = undefined,
};

const OpKind = enum(u8) {
    source = 1,
    trackpad = 2,
    listen = 3,
    signal = 4,
    client = 5,
    write = 6,
    cancel = 7,
};

const Token = packed struct(u64) {
    kind: OpKind,
    idx: u8 = 0,
    gen: u16 = 0,
    _pad: u32 = 0,

    fn toU64(t: Token) u64 {
        return @bitCast(t);
    }
    fn fromU64(v: u64) Token {
        return @bitCast(v);
    }
};

const State = struct {
    o: Options,
    ring: linux.IoUring,
    fixed_files: bool = false,
    listen: i32 = -1,
    listen_armed: bool = false,
    sig: i32 = -1,
    sig_armed: bool = false,
    sig_info: linux.signalfd_siginfo = undefined,
    out: i32 = -1,
    pointer: i32 = -1,
    trackpad: i32 = -1,
    tp_armed: bool = false,
    tp_buf: [64]sys.InputEvent = undefined,
    sources: [max_sources]Source = @splat(.{}),
    clients: [max_clients]Client = @splat(.{}),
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
    /// Staging buffer for uinput output emitted during the current tick.
    batch: [512]sys.InputEvent = undefined,
    batch_len: u16 = 0,
    /// Buffer owned by the kernel while an async uinput WRITE SQE is in flight.
    tx_buf: [512]sys.InputEvent = undefined,
    tx_len: u16 = 0,
    tx_inflight: bool = false,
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

fn initRing(entries: u16) !linux.IoUring {
    const flags = linux.IORING_SETUP_SINGLE_ISSUER | linux.IORING_SETUP_DEFER_TASKRUN | linux.IORING_SETUP_SUBMIT_ALL;
    return linux.IoUring.init(entries, flags) catch |err| switch (err) {
        error.ArgumentsInvalid => linux.IoUring.init(entries, 0),
        else => err,
    };
}

/// Submit pending SQEs and wait for at least `min_complete` CQEs, or until
/// `timeout` elapses (null waits indefinitely). Timeout and EINTR return normally.
fn enterWait(ring: *linux.IoUring, to_submit: u32, min_complete: u32, timeout: ?*const linux.kernel_timespec) sys.Error!void {
    if (to_submit == 0 and min_complete == 0) return;
    var flags: u32 = if (min_complete > 0 or ring.cq_ring_needs_flush()) linux.IORING_ENTER_GETEVENTS else 0;
    const rc = if (timeout) |ts| blk: {
        flags |= linux.IORING_ENTER_EXT_ARG;
        var arg: linux.io_uring_getevents_arg = .{
            .sigmask = 0,
            .sigmask_sz = 0,
            .pad = 0,
            .ts = @intFromPtr(ts),
        };
        break :blk linux.syscall6(
            .io_uring_enter,
            @as(usize, @bitCast(@as(isize, ring.fd))),
            to_submit,
            min_complete,
            flags,
            @intFromPtr(&arg),
            @sizeOf(linux.io_uring_getevents_arg),
        );
    } else linux.io_uring_enter(ring.fd, to_submit, min_complete, flags, null);

    const e = linux.errno(rc);
    if (e == .SUCCESS or e == .TIME or e == .INTR) return;
    sys.last_errno = e;
    return error.Sys;
}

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

    stage = "io_uring";
    var st: State = .{
        .o = o,
        .ring = try initRing(64),
        .socket_path = socket_path,
    };
    defer st.ring.deinit();

    if (st.ring.register_files_sparse(fix_count)) |_| {
        st.fixed_files = true;
    } else |_| {}

    stage = "signals";
    // Signals arrive as io_uring reads, so a stop releases every key before exit.
    var mask = linux.sigemptyset();
    linux.sigaddset(&mask, linux.SIG.TERM);
    linux.sigaddset(&mask, linux.SIG.INT);
    linux.sigaddset(&mask, linux.SIG.HUP);
    _ = try sys.check(linux.sigprocmask(linux.SIG.BLOCK, &mask, null));
    st.sig = try sys.fd(linux.signalfd(-1, &mask, linux.SFD.CLOEXEC));

    const kbd = sys.openBlocking(cfg.device, false) catch return main.fatal("{s}: {s}", .{ cfg.device, @tagName(sys.last_errno) });
    stage = "keyboard clock";
    try sys.setClockMonotonic(kbd);
    var id: sys.InputId = undefined;
    stage = "keyboard id";
    try sys.ioctl(kbd, sys.EVIOCGID, @intFromPtr(&id));
    st.sources[0] = .{ .fd = kbd, .path = cfg.device, .gen = 1 };

    // The virtual keyboard keeps the internal keyboard's bus and ids, so libinput's
    // Apple SPI quirk tags it internal and disable-while-typing still pairs it
    // with the trackpad.
    var codes: [768]u16 = undefined;
    st.out = sys.createUinput("keyway", id, sys.keyboardCodes(&codes), false) catch
        return main.fatal("/dev/uinput: {s}", .{@tagName(sys.last_errno)});
    st.pointer = sys.createUinput("keyway pointer", .{ .bustype = sys.BUS_VIRTUAL, .vendor = 0x6b77, .product = 2, .version = 1 }, &.{}, true) catch
        return main.fatal("/dev/uinput: {s}", .{@tagName(sys.last_errno)});

    if (cfg.trackpad.len > 0) {
        if (sys.openBlocking(cfg.trackpad, false)) |tp| {
            st.trackpad = tp;
        } else |_| log("trackpad {s}: {s}; tap-hold waits for its timeout", .{ cfg.trackpad, @tagName(sys.last_errno) });
    }

    if (st.fixed_files) {
        const reg = [_]linux.fd_t{ st.out, kbd, -1, st.trackpad };
        st.ring.register_files_update(0, &reg) catch {
            st.fixed_files = false;
        };
    }

    stage = "socket";
    st.listen = try listenOn(socket_path, owner);

    watched_fd.store(kbd, .release);
    stage = "watchdog";
    const dog = try std.Thread.spawn(.{ .stack_size = 64 * 1024 }, watchdog, .{});
    dog.detach();

    log("keyway: {s}, {d} layers, {d} apps; socket {s} (io_uring)", .{ o.config_path, cfg.layer_count, cfg.app_count, socket_path });
    tryGrab(&st);
    if (!st.sources[0].grabbed and st.grab_busy) {
        // Another remapper (kanata, the fallback) holds the keyboard: stand by
        // rather than take it at the next key. `keyway grab` takes it over.
        st.want_grab = false;
        log("keyway: standby: another process holds the keyboard; `keyway grab` takes it", .{});
    }
    stage = "loop";

    var cqes: [32]linux.io_uring_cqe = undefined;
    while (true) {
        queueTx(&st);
        armAll(&st);
        const to_submit = st.ring.flush_sq();
        const due = nextDeadline(&st);
        var ts: linux.kernel_timespec = undefined;
        var ts_ptr: ?*const linux.kernel_timespec = null;
        var min_complete: u32 = 1 + @as(u32, @intFromBool(st.tx_inflight));
        if (due) |d| {
            const now_ns = sys.nowNs();
            const due_ns = @max(d, 1) * std.time.ns_per_ms;
            if (due_ns <= now_ns) {
                ts = .{ .sec = 0, .nsec = 0 };
                min_complete = @intFromBool(st.tx_inflight);
            } else {
                const delta = due_ns - now_ns;
                ts = .{
                    .sec = @intCast(delta / std.time.ns_per_s),
                    .nsec = @intCast(delta % std.time.ns_per_s),
                };
            }
            ts_ptr = &ts;
        }

        try enterWait(&st.ring, to_submit, min_complete, ts_ptr);
        busy_since.store(sys.nowUs(), .release);

        while (true) {
            const n = st.ring.copy_cqes(&cqes, 0) catch break;
            if (n == 0) break;
            for (cqes[0..n]) |cqe| {
                const tok = Token.fromU64(cqe.user_data);
                switch (tok.kind) {
                    .write => {
                        st.tx_inflight = false;
                        if (cqe.res < 0) {
                            log("keyway: uinput write: {s}", .{@tagName(cqe.err())});
                        }
                    },
                    .source => handleSource(&st, tok.idx, tok.gen, cqe.res),
                    .trackpad => handleTrackpad(&st, cqe.res),
                    .signal => if (handleSignal(&st, cqe.res)) return,
                    .listen => handleAccept(&st, cqe.res),
                    .client => handleClientRead(&st, tok.idx, tok.gen, cqe.res),
                    .cancel => {},
                }
            }
        }

        const now = sys.nowMs();
        st.o.eng.tick(now);
        pump(&st, now);
        flush(&st);
        if (st.spare_ready and st.o.eng.idle()) swap(&st);
        busy_since.store(0, .release);
    }
}

fn log(comptime fmt: []const u8, args: anytype) void {
    std.debug.print(fmt ++ "\n", args);
}

fn sourceFixedSlot(i: u8) i32 {
    return if (i == 0) fix_src0 else fix_src1;
}

fn getSqe(st: *State) *linux.io_uring_sqe {
    return st.ring.get_sqe() catch {
        _ = st.ring.submit() catch {};
        return st.ring.get_sqe() catch unreachable;
    };
}

fn armAll(st: *State) void {
    for (&st.sources, 0..) |*s, idx| {
        if (s.fd < 0 or s.armed) continue;
        const sqe = getSqe(st);
        const bytes = std.mem.sliceAsBytes(&s.buf);
        if (st.fixed_files) {
            sqe.prep_read(sourceFixedSlot(@intCast(idx)), bytes, 0);
            sqe.flags |= linux.IOSQE_FIXED_FILE;
        } else {
            sqe.prep_read(s.fd, bytes, 0);
        }
        sqe.user_data = (Token{ .kind = .source, .idx = @intCast(idx), .gen = s.gen }).toU64();
        s.armed = true;
    }
    if (st.trackpad >= 0 and !st.tp_armed) {
        const sqe = getSqe(st);
        const bytes = std.mem.sliceAsBytes(&st.tp_buf);
        if (st.fixed_files) {
            sqe.prep_read(fix_trackpad, bytes, 0);
            sqe.flags |= linux.IOSQE_FIXED_FILE;
        } else {
            sqe.prep_read(st.trackpad, bytes, 0);
        }
        sqe.user_data = (Token{ .kind = .trackpad }).toU64();
        st.tp_armed = true;
    }
    if (st.sig >= 0 and !st.sig_armed) {
        const sqe = getSqe(st);
        sqe.prep_read(st.sig, std.mem.asBytes(&st.sig_info), 0);
        sqe.user_data = (Token{ .kind = .signal }).toU64();
        st.sig_armed = true;
    }
    if (st.listen >= 0 and !st.listen_armed) {
        const sqe = getSqe(st);
        sqe.prep_accept(st.listen, null, null, linux.SOCK.CLOEXEC);
        sqe.user_data = (Token{ .kind = .listen }).toU64();
        st.listen_armed = true;
    }
    for (&st.clients, 0..) |*c, idx| {
        if (c.fd < 0 or c.armed) continue;
        const sqe = getSqe(st);
        sqe.prep_read(c.fd, c.buf[c.len..], 0);
        sqe.user_data = (Token{ .kind = .client, .idx = @intCast(idx), .gen = c.gen }).toU64();
        c.armed = true;
    }
}

fn waitTx(st: *State) void {
    while (st.tx_inflight) {
        const to_submit = st.ring.flush_sq();
        enterWait(&st.ring, to_submit, 1, null) catch return;
        var cqes: [16]linux.io_uring_cqe = undefined;
        const n = st.ring.copy_cqes(&cqes, 0) catch return;
        for (cqes[0..n]) |cqe| {
            const tok = Token.fromU64(cqe.user_data);
            switch (tok.kind) {
                .write => {
                    st.tx_inflight = false;
                    if (cqe.res < 0) log("keyway: uinput write: {s}", .{@tagName(cqe.err())});
                },
                .source => handleSource(st, tok.idx, tok.gen, cqe.res),
                .trackpad => handleTrackpad(st, cqe.res),
                .signal => _ = handleSignal(st, cqe.res),
                .listen => handleAccept(st, cqe.res),
                .client => handleClientRead(st, tok.idx, tok.gen, cqe.res),
                .cancel => {},
            }
        }
    }
}

fn queueTx(st: *State) void {
    if (st.batch_len == 0) return;
    if (st.tx_inflight) waitTx(st);
    @memcpy(st.tx_buf[0..st.batch_len], st.batch[0..st.batch_len]);
    st.tx_len = st.batch_len;
    st.batch_len = 0;
    const sqe = getSqe(st);
    const bytes = std.mem.sliceAsBytes(st.tx_buf[0..st.tx_len]);
    if (st.fixed_files) {
        sqe.prep_write(fix_out, bytes, 0);
        sqe.flags |= linux.IOSQE_FIXED_FILE;
    } else {
        sqe.prep_write(st.out, bytes, 0);
    }
    sqe.user_data = (Token{ .kind = .write }).toU64();
    st.tx_inflight = true;
}

fn nextDeadline(st: *const State) ?u64 {
    var due: ?u64 = st.o.eng.deadline();
    if (st.queue.due()) |q| {
        if (due == null or q < due.?) due = q;
    }
    return due;
}

fn listenOn(path: []const u8, owner: ?[2]u32) !i32 {
    const s = try sys.fd(linux.socket(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.CLOEXEC, 0));
    var addr: linux.sockaddr.un = .{ .family = linux.AF.UNIX, .path = @splat(0) };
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
        sys.sleepNs(std.time.ns_per_s);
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
    flushSync(st);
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

fn handleSource(st: *State, i: u8, gen: u16, res: i32) void {
    if (i >= max_sources) return;
    const s = &st.sources[i];
    if (s.fd < 0 or s.gen != gen) return;
    s.armed = false;
    if (res < 0) {
        const e: linux.E = @enumFromInt(-res);
        if (e == .AGAIN or e == .INTR or e == .CANCELED) return;
        log("keyway: read {s}: {s}", .{ s.path, @tagName(e) });
        if (i == 0) {
            cleanup(st);
            linux.exit_group(1);
        }
        if (st.fixed_files) {
            const none = [_]linux.fd_t{-1};
            st.ring.register_files_update(@intCast(sourceFixedSlot(i)), &none) catch {};
        }
        sys.close(s.fd);
        s.* = .{ .gen = s.gen +% 1 };
        return;
    }
    const n = @as(usize, @intCast(res)) / @sizeOf(sys.InputEvent);
    for (s.buf[0..n]) |ev| {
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
            st.o.eng.phys = @TypeOf(st.o.eng.phys).empty;
            escape_down = @TypeOf(escape_down).empty;
        }
    }
    if (!s.grabbed) tryGrab(st);
}

/// From each grabbed key's kernel timestamp to its output's write, in real use:
/// what keyway adds, read back by `keyway state` for the soak (T259).
const Latency = struct {
    /// Bucket i counts samples under 2^i us.
    buckets: [24]u32 = @splat(0),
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
var escape_down = std.StaticBitSet(config.max_key).empty;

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

fn handleTrackpad(st: *State, res: i32) void {
    if (st.trackpad < 0) return;
    st.tp_armed = false;
    if (res < 0) {
        const e: linux.E = @enumFromInt(-res);
        if (e == .AGAIN or e == .INTR or e == .CANCELED) return;
        if (st.fixed_files) {
            const none = [_]linux.fd_t{-1};
            st.ring.register_files_update(fix_trackpad, &none) catch {};
        }
        sys.close(st.trackpad);
        st.trackpad = -1;
        return;
    }
    const n = @as(usize, @intCast(res)) / @sizeOf(sys.InputEvent);
    for (st.tp_buf[0..n]) |ev| {
        if (ev.type == sys.EV_KEY and ev.value == 1 and (ev.code == sys.BTN_TOUCH or ev.code == sys.BTN_LEFT)) {
            st.o.eng.touch(sys.nowMs());
            flush(st);
        }
    }
}

/// Drain the engine's output into the uinput batch; queueTx submits it in the
/// loop's single io_uring_enter.
fn flush(st: *State) void {
    for (st.o.eng.drain()) |o| {
        emitKey(st, o.code, o.down);
    }
}

/// Flush all pending engine output synchronously (used before ungrab/destroy).
fn flushSync(st: *State) void {
    flush(st);
    writeBatchSync(st);
}

fn emitKey(st: *State, code: u16, down: bool) void {
    if (st.batch_len + 2 > st.batch.len) writeBatchSync(st);
    st.batch[st.batch_len] = .{ .type = sys.EV_KEY, .code = code, .value = @intFromBool(down) };
    st.batch[st.batch_len + 1] = .{ .type = sys.EV_SYN, .code = sys.SYN_REPORT, .value = 0 };
    st.batch_len += 2;
}

fn writeBatchSync(st: *State) void {
    if (st.tx_inflight) waitTx(st);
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
}

fn handleSignal(st: *State, res: i32) bool {
    st.sig_armed = false;
    if (res < @sizeOf(linux.signalfd_siginfo)) return false;
    if (st.sig_info.signo == @backingInt(linux.SIG.HUP)) {
        var msg: [160]u8 = undefined;
        log("keyway: SIGHUP: {s}", .{reload(st, &msg)});
        return false;
    }
    log("keyway: signal {d}; releasing keys and exiting", .{st.sig_info.signo});
    cleanup(st);
    return true;
}

fn cleanup(st: *State) void {
    st.o.eng.releaseAll();
    flushSync(st);
    for (&st.sources) |*s| if (s.fd >= 0 and s.grabbed) {
        _ = linux.ioctl(s.fd, sys.EVIOCGRAB, 0);
    };
    _ = linux.ioctl(st.out, sys.UI_DEV_DESTROY, 0);
    _ = linux.ioctl(st.pointer, sys.UI_DEV_DESTROY, 0);
    var addr: [109]u8 = @splat(0);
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

fn handleAccept(st: *State, res: i32) void {
    st.listen_armed = false;
    if (res < 0) return;
    const f: i32 = res;
    const slot = for (&st.clients, 0..) |*c, idx| {
        if (c.fd < 0) break idx;
    } else {
        _ = linux.write(f, "error: busy\n", 12);
        sys.close(f);
        return;
    };
    const next_gen = st.clients[slot].gen +% 1;
    st.clients[slot] = .{ .fd = f, .gen = next_gen };
}

fn handleClientRead(st: *State, i: u8, gen: u16, res: i32) void {
    if (i >= max_clients) return;
    const c = &st.clients[i];
    if (c.fd < 0 or c.gen != gen) return;
    c.armed = false;
    if (res <= 0) {
        if (res < 0) {
            const e: linux.E = @enumFromInt(-res);
            if (e == .AGAIN or e == .INTR) return;
        }
        return clientClose(st, i);
    }
    c.len += @intCast(res);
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
    const next_gen = c.gen +% 1;
    if (c.fd >= 0) sys.close(c.fd);
    c.* = .{ .gen = next_gen };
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
        sys.sleepNs(@as(u64, @min(ms, 2000)) * std.time.ns_per_ms);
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
    if (linux.errno(rc) != .SUCCESS) return null;
    return std.fmt.parseInt(i64, std.mem.trim(u8, buf[0..rc], " \n"), 10) catch null;
}

/// Take a bench keyboard (keyway bench) as a second source, so its latency is keyway's.
fn attach(st: *State, path: []const u8) []const u8 {
    const f = sys.openBlocking(path, false) catch return "error: open";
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
    const prev = &st.sources[slot];
    const next_gen = prev.gen +% 1;
    if (prev.fd >= 0) {
        if (prev.armed) {
            const sqe = getSqe(st);
            sqe.prep_cancel((Token{ .kind = .source, .idx = slot, .gen = prev.gen }).toU64(), 0);
            sqe.user_data = (Token{ .kind = .cancel }).toU64();
        }
        if (st.fixed_files) {
            const none = [_]linux.fd_t{-1};
            st.ring.register_files_update(fix_src1, &none) catch {};
        }
        sys.close(prev.fd);
    }
    st.sources[slot] = .{ .fd = f, .path = "bench", .gen = next_gen };
    if (st.fixed_files) {
        const reg = [_]linux.fd_t{f};
        st.ring.register_files_update(fix_src1, &reg) catch {
            st.fixed_files = false;
        };
    }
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

test "io_uring proactive read, fixed files, batched write, and ext-arg timeout" {
    var ring = try initRing(32);
    defer ring.deinit();

    // Pipe simulating evdev -> uinput round-trip in a single io_uring_enter.
    var p_in: [2]i32 = undefined;
    var p_out: [2]i32 = undefined;
    try std.testing.expectEqual(linux.E.SUCCESS, linux.errno(linux.pipe2(&p_in, .{ .CLOEXEC = true })));
    defer {
        sys.close(p_in[0]);
        sys.close(p_in[1]);
    }
    try std.testing.expectEqual(linux.E.SUCCESS, linux.errno(linux.pipe2(&p_out, .{ .CLOEXEC = true })));
    defer {
        sys.close(p_out[0]);
        sys.close(p_out[1]);
    }

    // Exercise fixed file registration as daemon.run does for kbd/uinput.
    try ring.register_files_sparse(2);
    const fds = [_]linux.fd_t{ p_out[1], p_in[0] };
    try ring.register_files_update(0, &fds);

    // Arm a read on fixed fd 1 (p_in[0]) and verify timeout fires with 0 CQEs.
    var rbuf: [16]u8 = undefined;
    const sqe0 = try ring.get_sqe();
    sqe0.prep_read(1, &rbuf, 0);
    sqe0.flags |= linux.IOSQE_FIXED_FILE;
    sqe0.user_data = (Token{ .kind = .source, .idx = 0, .gen = 1 }).toU64();
    var ts = linux.kernel_timespec{ .sec = 0, .nsec = 5 * std.time.ns_per_ms };
    try enterWait(&ring, ring.flush_sq(), 1, &ts);
    try std.testing.expectEqual(@as(u32, 0), ring.cq_ready());

    // Now write input; the already-armed read completes immediately.
    const msg = "key!";
    try std.testing.expectEqual(@as(usize, msg.len), linux.write(p_in[1], msg.ptr, msg.len));
    try enterWait(&ring, 0, 1, null);
    var cqes: [4]linux.io_uring_cqe = undefined;
    const n1 = try ring.copy_cqes(&cqes, 0);
    try std.testing.expectEqual(@as(u32, 1), n1);
    try std.testing.expectEqual(@as(i32, msg.len), cqes[0].res);
    try std.testing.expectEqualStrings(msg, rbuf[0..@intCast(cqes[0].res)]);

    // Submit WRITE(p_out) + re-armed READ(p_in) with min_complete=2 and a short timeout:
    // WRITE completes inline while READ waits until timeout expires (single syscall).
    const sqe_w = try ring.get_sqe();
    sqe_w.prep_write(0, msg, 0);
    sqe_w.flags |= linux.IOSQE_FIXED_FILE;
    sqe_w.user_data = (Token{ .kind = .write }).toU64();
    const sqe_r = try ring.get_sqe();
    sqe_r.prep_read(1, &rbuf, 0);
    sqe_r.flags |= linux.IOSQE_FIXED_FILE;
    sqe_r.user_data = (Token{ .kind = .source, .idx = 0, .gen = 1 }).toU64();
    ts = .{ .sec = 0, .nsec = 5 * std.time.ns_per_ms };
    try enterWait(&ring, ring.flush_sq(), 2, &ts);
    const n2 = try ring.copy_cqes(&cqes, 0);
    try std.testing.expectEqual(@as(u32, 1), n2);
    try std.testing.expectEqual(OpKind.write, Token.fromU64(cqes[0].user_data).kind);
    try std.testing.expectEqual(@as(i32, msg.len), cqes[0].res);

    var out_buf: [16]u8 = undefined;
    const nr = linux.read(p_out[0], &out_buf, out_buf.len);
    try std.testing.expectEqual(@as(usize, msg.len), nr);
    try std.testing.expectEqualStrings(msg, out_buf[0..nr]);
}
