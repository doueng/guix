//! root-helper (T322, rewritten event-driven in T465): the few things the
//! desktop needs root for, done for one user only, from the store.
//!
//!   - Protect varv's controller and Router from earlyoom (oom_score_adj -500),
//!     checked once at start and then on each exec (the proc connector).
//!   - Move a heavy job into its own child of the heavy cgroup, whose
//!     memory.max caps every heavy job together; an emptied job cgroup is
//!     removed when its cgroup.events says so (inotify).
//!   - Copy the lines of root-only logs about offload, DNS and earlyoom into
//!     /var/log/root-helper/system.log, as they are written (inotify).
//!   - Snapshot dma-buf and KMS state from debugfs for the user (T361).
//!   - Reboot with a one-shot auto-login token, at most once per
//!     --reboot-interval seconds (T444).
//!   - Cap the battery's charge at 80 or 100 % (T462); the kernel resets it
//!     at boot, when this starts and puts it back. Not on power_supply
//!     uevents: the battery sends about four a second.
//!
//! Requests, one grammar for both ways in: heavy-PID, reboot, dmabuf-snapshot,
//! charge-limit-N. Either an empty file of that name in /run/root-helper/requests
//! (the user's, mode 0700; the file's owner must be the user), or a line on
//! the socket /run/root-helper/socket, whose peer must be the user
//! (SO_PEERCRED); "heavy" alone there means the peer itself. The socket
//! answers "ok" or "refused: WHY". Nothing polls: the loop sleeps in
//! epoll_wait until one of these files, sockets or logs has news.
//!
//! root-helper [--once] [--root DIR] [--user NAME | --uid N] [--heavy-max BYTES]
//!             [--heavy-swap-max BYTES] [--reboot-command PROGRAM] [--reboot-interval S]
//! --root prefixes every path (desktop/build/root-helper/test.bb); --once does
//! the start-up pass (protect, requests, sweep, charge cap, logs) and exits.
const std = @import("std");
const linux = std.os.linux;
const assert = std.debug.assert;

const path_max = 512;
const file_max = 1 << 20;
const name_max = 32;
const leaves_max = 64;
const pid_max = 4194304;

// ---------------------------------------------------------------- config

const Config = struct {
    root: []const u8 = "",
    uid: u32 = 1000,
    heavy_max: []const u8 = "6442450944",
    heavy_swap_max: []const u8 = "2147483648",
    reboot_command: []const u8 = "/run/current-system/profile/sbin/reboot",
    reboot_interval: i64 = 600,
    once: bool = false,
};

var cfg: Config = .{};

fn parseArgs(args: []const []const u8) !void {
    var i: usize = 0;
    var user: ?[]const u8 = null;
    while (i < args.len) : (i += 1) {
        const a = args[i];
        if (std.mem.eql(u8, a, "--once")) {
            cfg.once = true;
            continue;
        }
        if (i + 1 >= args.len) return error.Usage;
        const v = args[i + 1];
        i += 1;
        if (std.mem.eql(u8, a, "--root")) {
            cfg.root = v;
        } else if (std.mem.eql(u8, a, "--user")) {
            user = v;
        } else if (std.mem.eql(u8, a, "--uid")) {
            cfg.uid = try std.fmt.parseInt(u32, v, 10);
        } else if (std.mem.eql(u8, a, "--heavy-max")) {
            _ = try std.fmt.parseInt(u64, v, 10);
            cfg.heavy_max = v;
        } else if (std.mem.eql(u8, a, "--heavy-swap-max")) {
            _ = try std.fmt.parseInt(u64, v, 10);
            cfg.heavy_swap_max = v;
        } else if (std.mem.eql(u8, a, "--reboot-command")) {
            cfg.reboot_command = v;
        } else if (std.mem.eql(u8, a, "--reboot-interval")) {
            cfg.reboot_interval = try std.fmt.parseInt(i64, v, 10);
        } else if (std.mem.eql(u8, a, "--interval")) {
            // The Guile helper's poll interval; nothing polls now.
        } else return error.Usage;
    }
    if (cfg.root.len > 200) return error.Usage;
    if (user) |name| cfg.uid = uidOf(name) orelse return error.NoSuchUser;
}

/// NAME's uid from /etc/passwd (a static binary has no NSS).
fn uidOf(name: []const u8) ?u32 {
    var buf: [64 * 1024]u8 = undefined;
    const text = readFile("/etc/passwd", &buf) orelse return null;
    var lines = std.mem.splitScalar(u8, text, '\n');
    while (lines.next()) |line| {
        var fields = std.mem.splitScalar(u8, line, ':');
        const n = fields.next() orelse continue;
        if (!std.mem.eql(u8, n, name)) continue;
        _ = fields.next();
        const uid = fields.next() orelse return null;
        return std.fmt.parseInt(u32, uid, 10) catch null;
    }
    return null;
}

// ---------------------------------------------------------------- files

/// ROOT ++ PATH as a C string in BUF.
fn at(buf: *[path_max]u8, comptime fmt: []const u8, args: anytype) [:0]const u8 {
    const prefix = std.fmt.bufPrint(buf, "{s}", .{cfg.root}) catch unreachable;
    const rest = std.fmt.bufPrintSentinel(buf[prefix.len..], fmt, args, 0) catch {
        buf[0] = 0;
        return buf[0..0 :0];
    };
    return buf[0 .. prefix.len + rest.len :0];
}

fn ok(rc: usize) bool {
    return linux.errno(rc) == .SUCCESS;
}

fn openZ(path: [*:0]const u8, flags: linux.O, mode: linux.mode_t) ?i32 {
    const rc = linux.open(path, flags, mode);
    if (!ok(rc)) return null;
    return @intCast(rc);
}

fn close(fd: i32) void {
    _ = linux.close(fd);
}

/// The whole of FD from offset 0 into BUF (truncated at BUF's size).
fn readAll(fd: i32, buf: []u8) []u8 {
    var n: usize = 0;
    while (n < buf.len) {
        const rc = linux.read(fd, buf[n..].ptr, buf.len - n);
        if (!ok(rc) or rc == 0) break;
        n += rc;
    }
    return buf[0..n];
}

fn readFile(path: [*:0]const u8, buf: []u8) ?[]u8 {
    const fd = openZ(path, .{ .ACCMODE = .RDONLY, .CLOEXEC = true }, 0) orelse return null;
    defer close(fd);
    return readAll(fd, buf);
}

fn writeAll(fd: i32, data: []const u8) bool {
    var n: usize = 0;
    while (n < data.len) {
        const rc = linux.write(fd, data[n..].ptr, data.len - n);
        if (!ok(rc) or rc == 0) return false;
        n += rc;
    }
    return true;
}

/// Write DATA over PATH, an existing file (a cgroup, proc or sysfs knob); a
/// fixture tree (--root) gets the file made.
fn writeFile(path: [*:0]const u8, data: []const u8) bool {
    const flags: linux.O = .{ .ACCMODE = .WRONLY, .CLOEXEC = true, .NOFOLLOW = true, .CREAT = cfg.root.len > 0, .TRUNC = cfg.root.len > 0 };
    const fd = openZ(path, flags, 0o644) orelse {
        say("cannot write {s}", .{std.mem.span(path)});
        return false;
    };
    defer close(fd);
    return writeAll(fd, data);
}

/// Write DATA to a new file at PATH (mode MODE, then owned by OWNER), through
/// PATH.tmp renamed over it, so no other file or link is ever written through.
fn writePrivate(path: [:0]const u8, data: []const u8, mode: linux.mode_t, owner: ?u32) bool {
    var tmp_buf: [path_max]u8 = undefined;
    const tmp = std.fmt.bufPrintSentinel(&tmp_buf, "{s}.tmp", .{path}, 0) catch return false;
    _ = linux.unlink(tmp);
    const fd = openZ(tmp, .{ .ACCMODE = .WRONLY, .CREAT = true, .EXCL = true, .NOFOLLOW = true, .CLOEXEC = true }, mode) orelse return false;
    const wrote = writeAll(fd, data) and (owner == null or ok(linux.fchown(fd, owner.?, std.math.maxInt(u32))));
    close(fd);
    if (!wrote or !ok(linux.rename(tmp, path))) {
        _ = linux.unlink(tmp);
        return false;
    }
    return true;
}

fn mkdirP(path: [:0]const u8) void {
    var buf: [path_max]u8 = undefined;
    assert(path.len < buf.len);
    @memcpy(buf[0..path.len], path);
    var i: usize = 1;
    while (i <= path.len) : (i += 1) {
        if (i == path.len or buf[i] == '/') {
            const c = buf[i];
            buf[i] = 0;
            _ = linux.mkdir(@ptrCast(&buf), 0o755);
            buf[i] = c;
        }
    }
}

fn statOf(path: [*:0]const u8) ?linux.Statx {
    var st: linux.Statx = undefined;
    const rc = linux.statx(linux.AT.FDCWD, path, linux.AT.SYMLINK_NOFOLLOW, .{ .UID = true, .SIZE = true, .MODE = true, .TYPE = true }, &st);
    if (!ok(rc)) return null;
    return st;
}

fn ownerOf(path: [*:0]const u8) ?u32 {
    const st = statOf(path) orelse return null;
    return st.uid;
}

/// Call F(ctx, name) for each entry of DIR but . and ..; at most 4096 entries.
fn eachEntry(dir: [*:0]const u8, ctx: anytype, comptime f: fn (@TypeOf(ctx), []const u8) void) void {
    const fd = openZ(dir, .{ .ACCMODE = .RDONLY, .DIRECTORY = true, .CLOEXEC = true }, 0) orelse return;
    defer close(fd);
    var buf: [8192]u8 align(8) = undefined;
    var seen: usize = 0;
    while (seen < 1 << 16) {
        const rc = linux.getdents64(fd, &buf, buf.len);
        if (!ok(rc) or rc == 0) return;
        var off: usize = 0;
        while (off < rc) {
            const reclen = std.mem.readInt(u16, buf[off + 16 ..][0..2], .little);
            const name = std.mem.sliceTo(buf[off + 19 .. off + reclen], 0);
            off += reclen;
            seen += 1;
            if (std.mem.eql(u8, name, ".") or std.mem.eql(u8, name, "..")) continue;
            f(ctx, name);
        }
    }
}

fn now() i64 {
    var ts: linux.timespec = undefined;
    _ = linux.clock_gettime(.REALTIME, &ts);
    return ts.sec;
}

// ---------------------------------------------------------------- output

fn say(comptime fmt: []const u8, args: anytype) void {
    std.debug.print(fmt ++ "\n", args);
}

/// "2026-12-13T09:41:00Z" for epoch seconds S (UTC, marked, so obs reads it right).
fn isoTime(buf: *[24]u8, s: i64) []const u8 {
    const es = std.time.epoch.EpochSeconds{ .secs = @intCast(@max(s, 0)) };
    const yd = es.getEpochDay().calculateYearDay();
    const md = yd.calculateMonthDay();
    const ds = es.getDaySeconds();
    return std.fmt.bufPrint(buf, "{d:0>4}-{d:0>2}-{d:0>2}T{d:0>2}:{d:0>2}:{d:0>2}Z", .{
        yd.year, md.month.numeric(), md.day_index + 1, ds.getHoursIntoDay(), ds.getMinutesIntoHour(), ds.getSecondsIntoMinute(),
    }) catch unreachable;
}

/// Append LINES (each ending in a newline) to the user's log, each after a
/// timestamp and PREFIX; past 5 MB the log moves to system.log.1 first.
fn appendLog(prefix: []const u8, lines: []const []const u8) void {
    var dir_buf: [path_max]u8 = undefined;
    mkdirP(at(&dir_buf, "/var/log/root-helper", .{}));
    var p_buf: [path_max]u8 = undefined;
    const p = at(&p_buf, "/var/log/root-helper/system.log", .{});
    if (statOf(p)) |st| if (st.size > 5 * 1024 * 1024) {
        var old_buf: [path_max]u8 = undefined;
        _ = linux.rename(p, at(&old_buf, "/var/log/root-helper/system.log.1", .{}));
    };
    const fd = openZ(p, .{ .ACCMODE = .WRONLY, .CREAT = true, .APPEND = true, .NOFOLLOW = true, .CLOEXEC = true }, 0o644) orelse return;
    defer close(fd);
    _ = linux.fchmod(fd, 0o644);
    var t_buf: [24]u8 = undefined;
    const t = isoTime(&t_buf, now());
    for (lines) |line| {
        _ = writeAll(fd, t);
        _ = writeAll(fd, " ");
        _ = writeAll(fd, prefix);
        _ = writeAll(fd, line);
    }
}

fn logLine(comptime fmt: []const u8, args: anytype) void {
    var buf: [256]u8 = undefined;
    const line = std.fmt.bufPrint(&buf, fmt ++ "\n", args) catch return;
    say("{s}", .{line[0 .. line.len - 1]});
    appendLog("root-helper: ", &.{line});
}

// ---------------------------------------------------------------- requests

pub const Request = union(enum) {
    heavy: i32,
    heavy_self,
    reboot,
    dmabuf_snapshot,
    charge_limit: u8,
};

/// NAME as a request, or null: the whole grammar, nothing else is accepted.
pub fn parseRequest(name: []const u8) ?Request {
    if (name.len == 0 or name.len > name_max) return null;
    for (name) |c| if (!(std.ascii.isLower(c) or std.ascii.isDigit(c) or c == '-')) return null;
    if (std.mem.eql(u8, name, "reboot")) return .reboot;
    if (std.mem.eql(u8, name, "dmabuf-snapshot")) return .dmabuf_snapshot;
    if (std.mem.eql(u8, name, "heavy")) return .heavy_self;
    if (number(name, "heavy-")) |pid| {
        if (pid < 2 or pid > pid_max) return null;
        return .{ .heavy = @intCast(pid) };
    }
    if (number(name, "charge-limit-")) |n| {
        if (n != 80 and n != 100) return null;
        return .{ .charge_limit = @intCast(n) };
    }
    return null;
}

fn number(name: []const u8, prefix: []const u8) ?u32 {
    if (!std.mem.startsWith(u8, name, prefix)) return null;
    const digits = name[prefix.len..];
    if (digits.len == 0 or digits.len > 7 or digits[0] == '0') return null;
    for (digits) |c| if (!std.ascii.isDigit(c)) return null;
    return std.fmt.parseInt(u32, digits, 10) catch null;
}

/// Carry out REQ for the user; PEER is the socket peer's pid, if any. Returns
/// null when done, else why not.
fn handle(req: Request, peer: ?i32) ?[]const u8 {
    switch (req) {
        .heavy => |pid| return heavy(pid),
        .heavy_self => return if (peer) |pid| heavy(pid) else "heavy needs a pid",
        .reboot => return reboot(),
        .dmabuf_snapshot => return dmabufSnapshot(),
        .charge_limit => |n| return chargeLimit(n),
    }
}

fn serveFile(_: void, name: []const u8) void {
    var p_buf: [path_max]u8 = undefined;
    const p = at(&p_buf, "/run/root-helper/requests/{s}", .{name});
    if (p.len == 0) return;
    const owner = ownerOf(p);
    // Consumed first, so a request that reboots or fails is not taken again.
    _ = linux.unlink(p);
    if (owner != cfg.uid) return;
    const req = parseRequest(name) orelse return;
    if (handle(req, null)) |why| say("{s}: {s}", .{ name, why });
}

fn serveRequests() void {
    var p_buf: [path_max]u8 = undefined;
    const dir = at(&p_buf, "/run/root-helper/requests", .{});
    eachEntry(dir, {}, serveFile);
}

fn setupRequests() void {
    var p_buf: [path_max]u8 = undefined;
    const dir = at(&p_buf, "/run/root-helper/requests", .{});
    mkdirP(dir);
    if (ownerOf(dir) != cfg.uid) {
        _ = linux.chown(dir, cfg.uid, std.math.maxInt(u32));
        _ = linux.chmod(dir, 0o700);
    }
}

// ---------------------------------------------------------------- protection

const protected_adj = -500;

fn has(argv: []const u8, seq: []const []const u8) bool {
    var it = std.mem.splitScalar(u8, argv, 0);
    var match: usize = 0;
    while (it.next()) |arg| {
        if (std.mem.eql(u8, arg, seq[match])) {
            match += 1;
            if (match == seq.len) return true;
        } else match = if (std.mem.eql(u8, arg, seq[0])) 1 else 0;
    }
    return false;
}

/// Whether a process with ARGV and ENV (NUL-separated) is the controller or
/// the Router: varv super serve, or the Router's varv acp and Claude Code.
pub fn protectWanted(argv: []const u8, env: []const u8) bool {
    if (has(argv, &.{ "super", "serve" })) {
        if (has(argv, &.{"varv.main"})) return true;
        var it = std.mem.splitScalar(u8, argv, 0);
        while (it.next()) |arg| if (std.mem.endsWith(u8, arg, "/varv")) return true;
    }
    if (!has(env, &.{"VARV_ROLE=router"})) return false;
    if (has(argv, &.{"acp"})) return true;
    var it = std.mem.splitScalar(u8, argv, 0);
    var i: usize = 0;
    while (it.next()) |arg| : (i += 1) {
        if (i == 3) break;
        if (std.mem.indexOf(u8, arg, "claude") != null) return true;
    }
    return false;
}

var proc_buf: [64 * 1024]u8 = undefined;
var env_buf: [256 * 1024]u8 = undefined;

fn protect(pid: u32) void {
    var p_buf: [path_max]u8 = undefined;
    if (ownerOf(at(&p_buf, "/proc/{d}", .{pid})) != cfg.uid) return;
    var a_buf: [16]u8 = undefined;
    const adj_text = readFile(at(&p_buf, "/proc/{d}/oom_score_adj", .{pid}), &a_buf) orelse return;
    const adj = std.fmt.parseInt(i32, std.mem.trim(u8, adj_text, " \n"), 10) catch return;
    if (adj <= protected_adj) return;
    const argv = readFile(at(&p_buf, "/proc/{d}/cmdline", .{pid}), &proc_buf) orelse return;
    const env = readFile(at(&p_buf, "/proc/{d}/environ", .{pid}), &env_buf) orelse return;
    if (!protectWanted(argv, env)) return;
    if (writeFile(at(&p_buf, "/proc/{d}/oom_score_adj", .{pid}), "-500")) {
        var shown: [160]u8 = undefined;
        const n = @min(argv.len, shown.len);
        @memcpy(shown[0..n], argv[0..n]);
        for (shown[0..n]) |*c| if (c.* == 0) {
            c.* = ' ';
        };
        say("protected {d} {s}", .{ pid, shown[0..n] });
    }
}

fn protectEntry(_: void, name: []const u8) void {
    const pid = std.fmt.parseInt(u32, name, 10) catch return;
    protect(pid);
}

fn protectAll() void {
    var p_buf: [path_max]u8 = undefined;
    eachEntry(at(&p_buf, "/proc", .{}), {}, protectEntry);
}

// ---------------------------------------------------------------- heavy jobs

fn enableMemory() void {
    var p_buf: [path_max]u8 = undefined;
    mkdirP(at(&p_buf, "/sys/fs/cgroup/heavy", .{}));
    for ([_][]const u8{ "", "/heavy" }) |sub| {
        var buf: [256]u8 = undefined;
        const f = at(&p_buf, "/sys/fs/cgroup{s}/cgroup.subtree_control", .{sub});
        const have = readFile(f, &buf) orelse "";
        if (std.mem.indexOf(u8, have, "memory") == null) _ = writeFile(f, "+memory");
    }
    var buf: [64]u8 = undefined;
    const max = readFile(at(&p_buf, "/sys/fs/cgroup/heavy/memory.max", .{}), &buf) orelse "";
    if (!std.mem.eql(u8, std.mem.trim(u8, max, " \n"), cfg.heavy_max)) {
        _ = writeFile(at(&p_buf, "/sys/fs/cgroup/heavy/memory.max", .{}), cfg.heavy_max);
        _ = writeFile(at(&p_buf, "/sys/fs/cgroup/heavy/memory.swap.max", .{}), cfg.heavy_swap_max);
    }
}

/// Move PID, a process of the user's, into its own job cgroup under heavy.
/// A pidfd pins it while its owner is checked; one that exits before the
/// move only gets an empty cgroup, which the sweep removes.
fn heavy(pid: i32) ?[]const u8 {
    assert(pid > 0);
    const pidfd_rc = linux.pidfd_open(pid, 0);
    if (!ok(pidfd_rc)) return "no such process";
    const pidfd: i32 = @intCast(pidfd_rc);
    defer close(pidfd);
    var p_buf: [path_max]u8 = undefined;
    if (ownerOf(at(&p_buf, "/proc/{d}", .{pid})) != cfg.uid) return "not the user's process";
    enableMemory();
    const leaf = at(&p_buf, "/sys/fs/cgroup/heavy/job-{d}", .{pid});
    _ = linux.mkdir(leaf, 0o755);
    var f_buf: [path_max]u8 = undefined;
    // One job's OOM kills the whole job, not one of its processes.
    _ = writeFile(at(&f_buf, "/sys/fs/cgroup/heavy/job-{d}/memory.oom.group", .{pid}), "1");
    var n_buf: [16]u8 = undefined;
    const text = std.fmt.bufPrint(&n_buf, "{d}", .{pid}) catch unreachable;
    if (!writeFile(at(&f_buf, "/sys/fs/cgroup/heavy/job-{d}/cgroup.procs", .{pid}), text)) return "cannot move it";
    say("heavy {d}", .{pid});
    watchLeaf(pid);
    return null;
}

fn sweepLeaf(_: void, name: []const u8) void {
    if (!std.mem.startsWith(u8, name, "job-")) return;
    var p_buf: [path_max]u8 = undefined;
    var buf: [256]u8 = undefined;
    const events = readFile(at(&p_buf, "/sys/fs/cgroup/heavy/{s}/cgroup.events", .{name}), &buf) orelse return;
    if (std.mem.indexOf(u8, events, "populated 0") != null) {
        _ = linux.rmdir(at(&p_buf, "/sys/fs/cgroup/heavy/{s}", .{name}));
    } else {
        const pid = std.fmt.parseInt(i32, name[4..], 10) catch return;
        watchLeaf(pid);
    }
}

fn sweepLeaves() void {
    var p_buf: [path_max]u8 = undefined;
    eachEntry(at(&p_buf, "/sys/fs/cgroup/heavy", .{}), {}, sweepLeaf);
}

// ---------------------------------------------------------------- charge cap

var charge_refused: u8 = 0;

fn chargeKnob(buf: *[path_max]u8) ?[:0]const u8 {
    const Find = struct {
        out: *[path_max]u8,
        found: bool = false,
        len: usize = 0,
        fn f(self: *@This(), name: []const u8) void {
            if (self.found) return;
            var p_buf: [path_max]u8 = undefined;
            const p = at(&p_buf, "/sys/class/power_supply/{s}/charge_control_end_threshold", .{name});
            if (statOf(p) == null) return;
            @memcpy(self.out[0 .. p.len + 1], p.ptr[0 .. p.len + 1]);
            self.found = true;
            self.len = p.len;
        }
    };
    var find = Find{ .out = buf };
    var d_buf: [path_max]u8 = undefined;
    eachEntry(at(&d_buf, "/sys/class/power_supply", .{}), &find, Find.f);
    if (!find.found) return null;
    return buf[0..find.len :0];
}

fn readNumber(path: [*:0]const u8) ?u32 {
    var buf: [32]u8 = undefined;
    const t = readFile(path, &buf) orelse return null;
    return std.fmt.parseInt(u32, std.mem.trim(u8, t, " \n"), 10) catch null;
}

/// Write the kept limit to the knob when they differ (after a boot, or a
/// request just taken). A refusal is logged once per limit.
fn applyChargeLimit() void {
    var p_buf: [path_max]u8 = undefined;
    const want = readNumber(at(&p_buf, "/var/lib/root-helper/charge-limit", .{})) orelse return;
    if (want != 80 and want != 100) return;
    if (want == charge_refused) return;
    var k_buf: [path_max]u8 = undefined;
    const knob = chargeKnob(&k_buf) orelse return;
    if (readNumber(knob) == want) return;
    var n_buf: [8]u8 = undefined;
    const text = std.fmt.bufPrint(&n_buf, "{d}", .{want}) catch unreachable;
    if (writeFile(knob, text) and readNumber(knob) == want) {
        logLine("charge limit {d} %", .{want});
    } else {
        charge_refused = @intCast(want);
        logLine("charge limit {d} %: the knob refused it", .{want});
    }
}

fn chargeLimit(n: u8) ?[]const u8 {
    assert(n == 80 or n == 100);
    var d_buf: [path_max]u8 = undefined;
    mkdirP(at(&d_buf, "/var/lib/root-helper", .{}));
    var n_buf: [8]u8 = undefined;
    const text = std.fmt.bufPrint(&n_buf, "{d}", .{n}) catch unreachable;
    if (!writePrivate(at(&d_buf, "/var/lib/root-helper/charge-limit", .{}), text, 0o644, null)) return "cannot keep the limit";
    charge_refused = 0;
    applyChargeLimit();
    return null;
}

// ---------------------------------------------------------------- dma-buf

var snap_buf: [file_max]u8 = undefined;

/// Copy debugfs's dma-buf list and each DRM device's atomic state into
/// /run/root-helper/out/dmabuf-snapshot.txt, the user's alone (0600). out/ is
/// root's, so the user cannot plant a link there.
fn dmabufSnapshot() ?[]const u8 {
    var d_buf: [path_max]u8 = undefined;
    const out = at(&d_buf, "/run/root-helper/out", .{});
    mkdirP(out);
    if (linux.getuid() == 0) _ = linux.chown(out, 0, std.math.maxInt(u32));
    _ = linux.chmod(out, 0o755);
    const Snap = struct {
        len: usize = 0,
        sections: usize = 0,
        fn add(self: *@This(), path: [:0]const u8) void {
            var b: [file_max / 2]u8 = undefined;
            const text = readFile(path, &b) orelse return;
            const head = std.fmt.bufPrint(snap_buf[self.len..], "{s}==== {s}\n", .{ if (self.sections > 0) "\n" else "", path }) catch return;
            self.len += head.len;
            const n = @min(text.len, snap_buf.len - self.len);
            @memcpy(snap_buf[self.len..][0..n], text[0..n]);
            self.len += n;
            self.sections += 1;
        }
        fn dri(self: *@This(), name: []const u8) void {
            var p: [path_max]u8 = undefined;
            self.add(at(&p, "/sys/kernel/debug/dri/{s}/state", .{name}));
        }
    };
    var snap = Snap{};
    var p_buf: [path_max]u8 = undefined;
    snap.add(at(&p_buf, "/sys/kernel/debug/dma_buf/bufinfo", .{}));
    eachEntry(at(&p_buf, "/sys/kernel/debug/dri", .{}), &snap, Snap.dri);
    if (!writePrivate(at(&p_buf, "/run/root-helper/out/dmabuf-snapshot.txt", .{}), snap_buf[0..snap.len], 0o600, cfg.uid))
        return "cannot write the snapshot";
    say("dmabuf snapshot {d} sections", .{snap.sections});
    return null;
}

// ---------------------------------------------------------------- reboot

fn reboot() ?[]const u8 {
    var d_buf: [path_max]u8 = undefined;
    const t = now();
    var l_buf: [path_max]u8 = undefined;
    const last_path = at(&l_buf, "/var/lib/remote-reboot/last", .{});
    if (readNumber(last_path)) |last| {
        const ago = t - @as(i64, last);
        if (ago >= 0 and ago < cfg.reboot_interval) {
            logLine("reboot refused: the last was {d} s ago, under {d} s", .{ ago, cfg.reboot_interval });
            return "rebooted too recently";
        }
    }
    const dir = at(&d_buf, "/var/lib/remote-reboot", .{});
    mkdirP(dir);
    _ = linux.chmod(dir, 0o700);
    var n_buf: [32]u8 = undefined;
    _ = writePrivate(last_path, std.fmt.bufPrint(&n_buf, "{d}", .{t}) catch unreachable, 0o600, null);
    var b_buf: [64]u8 = undefined;
    var p_buf: [path_max]u8 = undefined;
    const boot_id = std.mem.trim(u8, readFile(at(&p_buf, "/proc/sys/kernel/random/boot_id", .{}), &b_buf) orelse "", " \n");
    var tok_buf: [128]u8 = undefined;
    const token = std.fmt.bufPrint(&tok_buf, "{d} {s}\n", .{ t, boot_id }) catch unreachable;
    var a_buf: [path_max]u8 = undefined;
    const autologin = at(&a_buf, "/var/lib/remote-reboot/autologin", .{});
    if (!writePrivate(autologin, token, 0o600, null)) return "cannot arm the auto-login";
    logLine("reboot requested: auto-login armed, rebooting", .{});
    linux.sync();
    const status = run(cfg.reboot_command);
    // Rebooting stops this service, so returning means it failed.
    if (status != 0) {
        _ = linux.unlink(autologin);
        logLine("reboot failed ({d}); auto-login disarmed", .{status});
        return "reboot failed";
    }
    return null;
}

/// Run PROGRAM with no arguments and an empty environment; its exit status.
fn run(program: []const u8) i32 {
    var p_buf: [path_max:0]u8 = undefined;
    if (program.len >= p_buf.len) return -1;
    @memcpy(p_buf[0..program.len], program);
    p_buf[program.len] = 0;
    const argv = [_:null]?[*:0]const u8{@ptrCast(&p_buf)};
    const envp = [_:null]?[*:0]const u8{"PATH=/run/current-system/profile/bin:/run/current-system/profile/sbin"};
    const pid_rc = linux.fork();
    if (!ok(pid_rc)) return -1;
    if (pid_rc == 0) {
        _ = linux.execve(@ptrCast(&p_buf), &argv, &envp);
        linux.exit_group(127);
    }
    var raw: i32 = 0;
    while (true) {
        const rc = linux.wait4(@intCast(pid_rc), &raw, 0, null);
        if (ok(rc)) break;
        if (linux.errno(rc) != .INTR) return -1;
    }
    const status: u32 = @bitCast(raw);
    if (linux.W.IFEXITED(status)) return linux.W.EXITSTATUS(status);
    return 128 + @as(i32, @intCast(@intFromEnum(linux.W.TERMSIG(status))));
}

// ---------------------------------------------------------------- logs

/// A rule matches a line holding its first word, then (later) any of the rest.
const Rule = struct { first: []const u8, then: []const []const u8 = &.{} };
const Source = struct { path: []const u8, rules: []const Rule };

pub const sources = [_]Source{
    .{ .path = "/var/log/messages", .rules = &.{
        .{ .first = "offload" },        .{ .first = "guix-builder" },  .{ .first = "build machine" },
        .{ .first = "dns" },            .{ .first = "resolv" },        .{ .first = "name resolution" },
        .{ .first = "nameserver" },     .{ .first = "tailscale" },
        .{ .first = "networkmanager", .then = &.{ "state", "connect" } },
    } },
    .{ .path = "/var/log/guix-daemon.log", .rules = &.{
        .{ .first = "offload" }, .{ .first = "build machine" }, .{ .first = "guix-builder" },
        .{ .first = "substitut", .then = &.{ "fail", "error", "unreachable" } },
        .{ .first = "cannot" },  .{ .first = "error" },
    } },
    .{ .path = "/var/log/tailscaled.log", .rules = &.{
        .{ .first = "dns" },         .{ .first = "magicdns" },    .{ .first = "health" },
        .{ .first = "unreachable" }, .{ .first = "derp", .then = &.{ "fail", "error" } },
        .{ .first = "link change" }, .{ .first = "timeout" },
    } },
    .{ .path = "/var/log/earlyoom.log", .rules = &.{
        .{ .first = "low memory" }, .{ .first = "sending sig" }, .{ .first = "escalat" },
        .{ .first = "exited" },     .{ .first = "kill failed" }, .{ .first = "error" },
    } },
};

pub fn worthCopying(src: Source, line: []const u8) bool {
    for (src.rules) |rule| {
        const i = std.ascii.findIgnoreCase(line, rule.first) orelse continue;
        if (rule.then.len == 0) return true;
        const rest = line[i + rule.first.len ..];
        for (rule.then) |w| if (std.ascii.findIgnoreCase(rest, w) != null) return true;
    }
    return false;
}

var offsets: [sources.len]?u64 = @splat(null);

/// Offsets kept across restarts, in the Guile helper's format:
/// (("/var/log/messages" . 123) ...).
fn readOffsets() void {
    var p_buf: [path_max]u8 = undefined;
    var buf: [4096]u8 = undefined;
    const text = readFile(at(&p_buf, "/var/lib/root-helper/offsets", .{}), &buf) orelse return;
    for (sources, 0..) |src, i| {
        var key_buf: [64]u8 = undefined;
        const key = std.fmt.bufPrint(&key_buf, "\"{s}\" . ", .{src.path}) catch continue;
        const at_key = std.mem.indexOf(u8, text, key) orelse continue;
        const rest = text[at_key + key.len ..];
        const end = std.mem.indexOfNone(u8, rest, "0123456789") orelse rest.len;
        offsets[i] = std.fmt.parseInt(u64, rest[0..end], 10) catch null;
    }
}

fn writeOffsets() void {
    var buf: [1024]u8 = undefined;
    var len: usize = 0;
    buf[0] = '(';
    len = 1;
    for (sources, 0..) |src, i| {
        const entry = std.fmt.bufPrint(buf[len..], "{s}(\"{s}\" . {d})", .{ if (i > 0) " " else "", src.path, offsets[i] orelse 0 }) catch return;
        len += entry.len;
    }
    buf[len] = ')';
    len += 1;
    var p_buf: [path_max]u8 = undefined;
    mkdirP(at(&p_buf, "/var/lib/root-helper", .{}));
    _ = writePrivate(at(&p_buf, "/var/lib/root-helper/offsets", .{}), buf[0..len], 0o644, null);
}

var chunk: [file_max]u8 = undefined;

/// Copy SRC's new whole lines worth keeping; at most 1 MB a call, the rest the
/// next time (the next inotify event, or the loop's catch-up).
fn copySource(i: usize) bool {
    const src = sources[i];
    var p_buf: [path_max]u8 = undefined;
    const p = at(&p_buf, "{s}", .{src.path});
    const st = statOf(p) orelse {
        offsets[i] = 0;
        return false;
    };
    // First sight: the last 256 kB. A shorter file was rotated: from its start.
    var from = offsets[i] orelse (if (st.size > 262144) st.size - 262144 else 0);
    if (st.size < from) from = 0;
    if (st.size == from) {
        offsets[i] = from;
        return false;
    }
    const fd = openZ(p, .{ .ACCMODE = .RDONLY, .CLOEXEC = true }, 0) orelse return false;
    defer close(fd);
    const want = @min(st.size - from, chunk.len);
    const rc = linux.pread(fd, &chunk, want, @intCast(from));
    if (!ok(rc)) return false;
    const got = chunk[0..rc];
    const whole = (std.mem.lastIndexOfScalar(u8, got, '\n') orelse return false) + 1;
    var lines: [256][]const u8 = undefined;
    var n: usize = 0;
    var it = std.mem.splitScalar(u8, got[0..whole], '\n');
    var copied_upto: usize = 0;
    while (it.next()) |line| {
        if (it.index == null and line.len == 0) break;
        const end = (it.index orelse whole);
        if (worthCopying(src, line)) {
            if (n == lines.len) {
                flush(src, lines[0..n]);
                n = 0;
            }
            lines[n] = got[end - line.len - 1 .. end];
            n += 1;
        }
        copied_upto = end;
    }
    flush(src, lines[0..n]);
    offsets[i] = from + copied_upto;
    return true;
}

fn flush(src: Source, lines: []const []const u8) void {
    if (lines.len == 0) return;
    var prefix_buf: [64]u8 = undefined;
    const name = std.fs.path.basename(src.path);
    const prefix = std.fmt.bufPrint(&prefix_buf, "{s}: ", .{name}) catch unreachable;
    appendLog(prefix, lines);
}

fn copyLogs() void {
    var changed = false;
    for (0..sources.len) |i| {
        var rounds: usize = 0;
        while (rounds < 64 and copySource(i)) : (rounds += 1) changed = true;
    }
    if (changed) writeOffsets();
}

// ---------------------------------------------------------------- events

var epfd: i32 = -1;
var inotify: i32 = -1;
var wd_requests: i32 = -1;
var wd_var_log: i32 = -1;
var wd_logs: [sources.len]i32 = @splat(-1);
const Leaf = struct { wd: i32 = -1, pid: i32 = 0 };
var leaves: [leaves_max]Leaf = @splat(.{});

const IN = linux.IN;

fn watch(path: [*:0]const u8, mask: u32) i32 {
    const rc = linux.inotify_add_watch(inotify, path, mask);
    if (!ok(rc)) return -1;
    return @intCast(rc);
}

fn watchLogs() void {
    for (sources, 0..) |src, i| {
        if (wd_logs[i] >= 0) continue;
        var p_buf: [path_max]u8 = undefined;
        wd_logs[i] = watch(at(&p_buf, "{s}", .{src.path}), IN.MODIFY | IN.MOVE_SELF | IN.DELETE_SELF);
    }
}

fn watchLeaf(pid: i32) void {
    if (inotify < 0) return;
    var p_buf: [path_max]u8 = undefined;
    const wd = watch(at(&p_buf, "/sys/fs/cgroup/heavy/job-{d}/cgroup.events", .{pid}), IN.MODIFY);
    if (wd < 0) return;
    for (&leaves) |*l| if (l.wd == wd) return;
    for (&leaves) |*l| if (l.wd < 0) {
        l.* = .{ .wd = wd, .pid = pid };
        return;
    };
    say("more than {d} heavy jobs; job-{d} is swept at the next start", .{ leaves_max, pid });
}

fn onInotify() void {
    var buf: [4096]u8 align(@alignOf(linux.inotify_event)) = undefined;
    const rc = linux.read(inotify, &buf, buf.len);
    if (!ok(rc)) return;
    var off: usize = 0;
    var requests = false;
    var logs = false;
    while (off < rc) {
        const ev: *const linux.inotify_event = @ptrCast(@alignCast(&buf[off]));
        off += @sizeOf(linux.inotify_event) + ev.len;
        if (ev.wd == wd_requests) requests = true;
        if (ev.wd == wd_var_log) logs = true;
        for (&wd_logs) |*wd| if (ev.wd == wd.*) {
            logs = true;
            if (ev.mask & (IN.MOVE_SELF | IN.DELETE_SELF | IN.IGNORED) != 0) {
                _ = linux.inotify_rm_watch(inotify, wd.*);
                wd.* = -1;
            }
        };
        for (&leaves) |*l| if (ev.wd == l.wd) {
            var p_buf: [path_max]u8 = undefined;
            var e_buf: [256]u8 = undefined;
            const events = readFile(at(&p_buf, "/sys/fs/cgroup/heavy/job-{d}/cgroup.events", .{l.pid}), &e_buf) orelse "populated 0";
            if (ev.mask & IN.IGNORED != 0 or std.mem.indexOf(u8, events, "populated 0") != null) {
                _ = linux.rmdir(at(&p_buf, "/sys/fs/cgroup/heavy/job-{d}", .{l.pid}));
                l.* = .{};
            }
        };
    }
    if (requests) serveRequests();
    if (logs) {
        watchLogs();
        copyLogs();
    }
}

// The proc connector: exec events, filtered in the kernel by a classic BPF
// program so forks and exits never wake the loop.
const CN_IDX_PROC = 1;
const CN_VAL_PROC = 1;
const PROC_CN_MCAST_LISTEN = 1;
const PROC_EVENT_EXEC = 2;
const nlmsg_len = 16;
const cn_len = 20;

var proc_sock: i32 = -1;

fn startProcConnector() void {
    const s_rc = linux.socket(linux.AF.NETLINK, linux.SOCK.DGRAM | linux.SOCK.CLOEXEC | linux.SOCK.NONBLOCK, 11); // NETLINK_CONNECTOR
    if (!ok(s_rc)) return;
    const s: i32 = @intCast(s_rc);
    var addr = linux.sockaddr.nl{ .pid = 0, .groups = CN_IDX_PROC };
    if (!ok(linux.bind(s, @ptrCast(&addr), @sizeOf(linux.sockaddr.nl)))) {
        say("no proc connector (not root?): protecting at start only", .{});
        close(s);
        return;
    }
    // what: u32 at nlmsghdr + cn_msg; BPF loads are big-endian.
    const filter = [_]SockFilter{
        .{ .code = 0x20, .jt = 0, .jf = 0, .k = nlmsg_len + cn_len }, // ld [36]
        .{ .code = 0x15, .jt = 0, .jf = 1, .k = std.mem.nativeToBig(u32, PROC_EVENT_EXEC) }, // jeq exec
        .{ .code = 0x06, .jt = 0, .jf = 0, .k = 0xffff }, // ret all
        .{ .code = 0x06, .jt = 0, .jf = 0, .k = 0 }, // ret drop
    };
    const prog = SockFprog{ .len = filter.len, .filter = &filter };
    _ = linux.setsockopt(s, linux.SOL.SOCKET, linux.SO.ATTACH_FILTER, @ptrCast(&prog), @sizeOf(SockFprog));
    var msg: extern struct { nl: [nlmsg_len]u8, cn: [cn_len]u8, op: u32 } = undefined;
    @memset(std.mem.asBytes(&msg), 0);
    std.mem.writeInt(u32, msg.nl[0..4], @sizeOf(@TypeOf(msg)), .little);
    std.mem.writeInt(u16, msg.nl[4..6], 3, .little); // NLMSG_DONE
    std.mem.writeInt(u32, msg.nl[12..16], @intCast(linux.getpid()), .little);
    std.mem.writeInt(u32, msg.cn[0..4], CN_IDX_PROC, .little);
    std.mem.writeInt(u32, msg.cn[4..8], CN_VAL_PROC, .little);
    std.mem.writeInt(u16, msg.cn[16..18], 4, .little);
    msg.op = PROC_CN_MCAST_LISTEN;
    if (!ok(linux.sendto(s, std.mem.asBytes(&msg), @sizeOf(@TypeOf(msg)), 0, null, 0))) {
        close(s);
        return;
    }
    proc_sock = s;
}

const SockFilter = extern struct { code: u16, jt: u8, jf: u8, k: u32 };
const SockFprog = extern struct { len: u16, filter: [*]const SockFilter };

fn onProc() void {
    var buf: [4096]u8 align(8) = undefined;
    var rounds: usize = 0;
    while (rounds < 64) : (rounds += 1) {
        const rc = linux.recvfrom(proc_sock, &buf, buf.len, 0, null, null);
        if (!ok(rc)) return;
        const base = nlmsg_len + cn_len;
        // proc_event: what u32, cpu u32, timestamp u64, exec: pid, tgid.
        if (rc < base + 24) continue;
        if (std.mem.readInt(u32, buf[base..][0..4], .little) != PROC_EVENT_EXEC) continue;
        const tgid = std.mem.readInt(u32, buf[base + 20 ..][0..4], .little);
        protect(tgid);
    }
}

// The socket: one request line from the user, one answer.
var listen_sock: i32 = -1;

fn startSocket() void {
    var p_buf: [path_max]u8 = undefined;
    const p = at(&p_buf, "/run/root-helper/socket", .{});
    var addr = linux.sockaddr.un{ .path = @splat(0) };
    if (p.len >= addr.path.len) return;
    @memcpy(addr.path[0..p.len], p);
    const s_rc = linux.socket(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.CLOEXEC | linux.SOCK.NONBLOCK, 0);
    if (!ok(s_rc)) return;
    const s: i32 = @intCast(s_rc);
    _ = linux.unlink(p);
    if (!ok(linux.bind(s, @ptrCast(&addr), @sizeOf(linux.sockaddr.un))) or !ok(linux.listen(s, 8))) {
        say("cannot listen on {s}", .{p});
        close(s);
        return;
    }
    // Anyone may connect; only the user is served (SO_PEERCRED).
    _ = linux.chmod(p, 0o666);
    listen_sock = s;
}

const Ucred = extern struct { pid: i32, uid: u32, gid: u32 };
var answer_buf: [96]u8 = undefined;

fn onAccept() void {
    var rounds: usize = 0;
    while (rounds < 16) : (rounds += 1) {
        const c_rc = linux.accept4(listen_sock, null, null, linux.SOCK.CLOEXEC);
        if (!ok(c_rc)) return;
        const c: i32 = @intCast(c_rc);
        defer close(c);
        const answer = serveConnection(c);
        _ = writeAll(c, answer);
    }
}

fn serveConnection(c: i32) []const u8 {
    var cred: Ucred = undefined;
    var len: linux.socklen_t = @sizeOf(Ucred);
    if (!ok(linux.getsockopt(c, linux.SOL.SOCKET, linux.SO.PEERCRED, @ptrCast(&cred), &len))) return "refused: no credentials\n";
    if (cred.uid != cfg.uid) return "refused: not the user\n";
    // A blocking read, bounded by a timeout: only the user gets this far.
    const tv = linux.timeval{ .sec = 1, .usec = 0 };
    _ = linux.setsockopt(c, linux.SOL.SOCKET, linux.SO.RCVTIMEO, @ptrCast(&tv), @sizeOf(linux.timeval));
    var buf: [name_max + 2]u8 = undefined;
    var n: usize = 0;
    while (n < buf.len) {
        const rc = linux.read(c, buf[n..].ptr, buf.len - n);
        if (!ok(rc) or rc == 0) break;
        n += rc;
        if (std.mem.indexOfScalar(u8, buf[0..n], '\n') != null) break;
    }
    const line = std.mem.trimEnd(u8, buf[0..n], "\n");
    if (std.mem.indexOfScalar(u8, line, '\n') != null) return "refused: one request per connection\n";
    const req = parseRequest(line) orelse return "refused: unknown request\n";
    if (handle(req, cred.pid)) |why| {
        say("socket {s}: {s}", .{ line, why });
        return std.fmt.bufPrint(&answer_buf, "refused: {s}\n", .{why}) catch "refused\n";
    }
    return "ok\n";
}

fn addEpoll(fd: i32, tag: u64) void {
    if (fd < 0) return;
    var ev = linux.epoll_event{ .events = linux.EPOLL.IN, .data = .{ .u64 = tag } };
    _ = linux.epoll_ctl(epfd, linux.EPOLL.CTL_ADD, fd, &ev);
}

const Tag = enum(u64) { inotify, proc, listen };

fn loop() noreturn {
    epfd = @intCast(linux.epoll_create1(linux.EPOLL.CLOEXEC));
    addEpoll(inotify, @intFromEnum(Tag.inotify));
    addEpoll(proc_sock, @intFromEnum(Tag.proc));
    addEpoll(listen_sock, @intFromEnum(Tag.listen));
    var events: [8]linux.epoll_event = undefined;
    while (true) {
        const rc = linux.epoll_wait(epfd, &events, events.len, -1);
        if (!ok(rc)) continue;
        for (events[0..rc]) |ev| switch (@as(Tag, @enumFromInt(ev.data.u64))) {
            .inotify => onInotify(),
            .proc => onProc(),
            .listen => onAccept(),
        };
    }
}

// Least privilege: once the netlink sockets are bound, keep only the
// capabilities the work needs, for this process and anything it runs (the
// reboot command), and never gain more (no_new_privs).
const keep_caps = [_]u5{
    0, // CHOWN: the snapshot becomes the user's
    1, // DAC_OVERRIDE: write the user's /proc/PID/oom_score_adj
    2, // DAC_READ_SEARCH: read root-only logs and debugfs
    3, // FOWNER: chmod the requests directory
    19, // SYS_PTRACE: read another uid's /proc/PID/environ
    24, // SYS_RESOURCE: lower oom_score_adj below 0
};

fn dropPrivileges() void {
    if (linux.getuid() != 0) return;
    _ = linux.prctl(38, 1, 0, 0, 0); // PR_SET_NO_NEW_PRIVS
    var mask: u64 = 0;
    for (keep_caps) |c| mask |= @as(u64, 1) << c;
    var cap: u6 = 0;
    while (cap < 41) : (cap += 1) {
        if (mask & (@as(u64, 1) << cap) == 0) _ = linux.prctl(24, cap, 0, 0, 0); // PR_CAPBSET_DROP
    }
    var hdr = linux.cap_user_header_t{ .version = 0x20080522, .pid = 0 };
    const lo: u32 = @truncate(mask);
    const hi: u32 = @truncate(mask >> 32);
    const data = [2]linux.cap_user_data_t{
        .{ .effective = lo, .permitted = lo, .inheritable = 0 },
        .{ .effective = hi, .permitted = hi, .inheritable = 0 },
    };
    if (!ok(linux.capset(&hdr, &data[0]))) say("capset failed: running with root's capabilities", .{});
}

fn startPass() void {
    protectAll();
    setupRequests();
    serveRequests();
    sweepLeaves();
    applyChargeLimit();
    readOffsets();
    copyLogs();
}

pub fn main(init: std.process.Init.Minimal) !void {
    var args_buf: [32][]const u8 = undefined;
    var argc: usize = 0;
    var it = std.process.Args.Iterator.init(init.args);
    _ = it.skip();
    while (it.next()) |a| {
        if (argc == args_buf.len) return error.Usage;
        args_buf[argc] = a;
        argc += 1;
    }
    parseArgs(args_buf[0..argc]) catch |e| {
        say("root-helper: {s}; see the head of desktop/build/root-helper/src/main.zig", .{@errorName(e)});
        linux.exit_group(2);
    };
    if (cfg.once) {
        startPass();
        return;
    }
    const in_rc = linux.inotify_init1(IN.CLOEXEC | IN.NONBLOCK);
    if (ok(in_rc)) inotify = @intCast(in_rc);
    var p_buf: [path_max]u8 = undefined;
    setupRequests();
    wd_requests = watch(at(&p_buf, "/run/root-helper/requests", .{}), IN.CLOSE_WRITE | IN.MOVED_TO);
    wd_var_log = watch(at(&p_buf, "/var/log", .{}), IN.CREATE | IN.MOVED_TO);
    watchLogs();
    startProcConnector();
    startSocket();
    dropPrivileges();
    say("root helper for uid {d}: waiting on events", .{cfg.uid});
    startPass();
    loop();
}

test "the request grammar is exact" {
    const t = std.testing;
    try t.expectEqual(Request{ .heavy = 1234 }, parseRequest("heavy-1234").?);
    try t.expectEqual(Request.heavy_self, parseRequest("heavy").?);
    try t.expectEqual(Request.reboot, parseRequest("reboot").?);
    try t.expectEqual(Request.dmabuf_snapshot, parseRequest("dmabuf-snapshot").?);
    try t.expectEqual(Request{ .charge_limit = 80 }, parseRequest("charge-limit-80").?);
    try t.expectEqual(Request{ .charge_limit = 100 }, parseRequest("charge-limit-100").?);
    for ([_][]const u8{ "", "junk", "heavy-", "heavy-0", "heavy-1", "heavy-01", "heavy-99999999", "heavy--1",
        "heavy-12 ", "Reboot", "reboot\n", "charge-limit-42", "charge-limit-080", "../reboot", "heavy-1/x" }) |bad|
        try t.expectEqual(@as(?Request, null), parseRequest(bad));
}

test "protection: the controller and the Router only" {
    const t = std.testing;
    try t.expect(protectWanted("snabb\x00-m\x00varv.main\x00super\x00serve\x00", ""));
    try t.expect(protectWanted("bb\x00/home/u/projects/varv/bin/varv\x00super\x00serve\x00", ""));
    try t.expect(protectWanted("snabb\x00-m\x00varv.main\x00acp\x00", "VARV_ROLE=router\x00"));
    try t.expect(protectWanted("/lib/ld.so\x00--argv0\x00/n/claude\x00-p\x00", "A=b\x00VARV_ROLE=router\x00"));
    try t.expect(!protectWanted("snabb\x00-m\x00varv.main\x00acp\x00", "VARV_ROLE=worker\x00"));
    try t.expect(!protectWanted("snabb\x00-e\x00(nrepl)\x00", "VARV_ROLE=router\x00"));
    try t.expect(!protectWanted("x\x00super\x00serve\x00", ""));
}

test "log rules" {
    const t = std.testing;
    try t.expect(worthCopying(sources[0], "NetworkManager[2]: <info> state change"));
    try t.expect(!worthCopying(sources[0], "NetworkManager[2]: <info> device added"));
    try t.expect(worthCopying(sources[0], "guix-daemon[1]: OFFLOAD: cannot connect"));
    try t.expect(!worthCopying(sources[3], "mem avail:  1200 of 15000 MiB"));
}
