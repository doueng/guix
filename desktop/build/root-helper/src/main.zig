const std = @import("std");
const linux = std.os.linux;
const assert = std.debug.assert;
const policy = @import("policy_malm");
const sched_bpf = @import("sched_bpf.zig");
const cap_verify = @import("cap_verify.zig");

const path_max = 512;
const file_max = 1 << 20;
const name_max = 32;
const leaves_max = 64;
const pid_max = 4194304;

const Config = struct {
    root: []const u8 = "",
    uid: u32 = 1000,
    heavy_max: []const u8 = "6442450944",
    heavy_swap_max: []const u8 = "2147483648",
    heavy_uclamp_max: []const u8 = "40.00",
    reboot_command: [:0]const u8 = "/run/current-system/profile/sbin/reboot",
    reboot_interval: i64 = 600,
    login_command: ?[:0]const u8 = null,
    login_interval: i64 = 10,
    biogate_pubkey: ?[:0]const u8 = null,
    allow_mock_tokens: bool = false,
    once: bool = false,
};

var cfg: Config = .{};
var cap_verifier: cap_verify.Verifier = .{};

fn parseArgs(args: []const [:0]const u8) !void {
    var i: usize = 0;
    var user: ?[]const u8 = null;
    while (i < args.len) : (i += 1) {
        const a = args[i];
        if (std.mem.eql(u8, a, "--once")) {
            cfg.once = true;
            continue;
        }
        if (std.mem.eql(u8, a, "--allow-mock-tokens")) {
            cfg.allow_mock_tokens = true;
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
        } else if (std.mem.eql(u8, a, "--heavy-uclamp-max")) {
            cfg.heavy_uclamp_max = v;
        } else if (std.mem.eql(u8, a, "--reboot-command")) {
            cfg.reboot_command = v;
        } else if (std.mem.eql(u8, a, "--reboot-interval")) {
            cfg.reboot_interval = try std.fmt.parseInt(i64, v, 10);
        } else if (std.mem.eql(u8, a, "--login-command")) {
            cfg.login_command = v;
        } else if (std.mem.eql(u8, a, "--login-interval")) {
            cfg.login_interval = try std.fmt.parseInt(i64, v, 10);
        } else if (std.mem.eql(u8, a, "--biogate-pubkey")) {
            cfg.biogate_pubkey = v;
        } else if (std.mem.eql(u8, a, "--interval")) {
        } else return error.Usage;
    }
    if (cfg.root.len > 200) return error.Usage;
    if (user) |name| cfg.uid = uidOf(name) orelse return error.NoSuchUser;
    cap_verifier.allow_mock = cfg.allow_mock_tokens;
}

// Static musl binary has no NSS.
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

fn writeFile(path: [*:0]const u8, data: []const u8) bool {
    const flags: linux.O = .{ .ACCMODE = .WRONLY, .CLOEXEC = true, .NOFOLLOW = true, .CREAT = cfg.root.len > 0, .TRUNC = cfg.root.len > 0 };
    const fd = openZ(path, flags, 0o644) orelse {
        say("cannot write {s}", .{std.mem.span(path)});
        return false;
    };
    defer close(fd);
    return writeAll(fd, data);
}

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

fn gidOf(name: []const u8) ?u32 {
    var buf: [64 * 1024]u8 = undefined;
    var p_buf: [path_max]u8 = undefined;
    const text = readFile(at(&p_buf, "/etc/group", .{}), &buf) orelse return null;
    var lines = std.mem.splitScalar(u8, text, '\n');
    while (lines.next()) |line| {
        var fields = std.mem.splitScalar(u8, line, ':');
        const n = fields.next() orelse continue;
        if (!std.mem.eql(u8, n, name)) continue;
        _ = fields.next();
        const gid = fields.next() orelse return null;
        return std.fmt.parseInt(u32, gid, 10) catch null;
    }
    return null;
}

var guixbuild_gid: ?u32 = null;

fn statOf(path: [*:0]const u8) ?linux.Statx {
    var st: linux.Statx = undefined;
    const rc = linux.statx(linux.AT.FDCWD, path, linux.AT.SYMLINK_NOFOLLOW, .{ .UID = true, .GID = true, .INO = true, .SIZE = true, .MODE = true, .TYPE = true }, &st);
    if (!ok(rc)) return null;
    return st;
}

fn ownerOf(path: [*:0]const u8) ?u32 {
    const st = statOf(path) orelse return null;
    return st.uid;
}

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

fn say(comptime fmt: []const u8, args: anytype) void {
    std.debug.print(fmt ++ "\n", args);
}

fn isoTime(buf: *[24]u8, s: i64) []const u8 {
    const es = std.time.epoch.EpochSeconds{ .secs = @intCast(@max(s, 0)) };
    const yd = es.getEpochDay().calculateYearDay();
    const md = yd.calculateMonthDay();
    const ds = es.getDaySeconds();
    return std.fmt.bufPrint(buf, "{d:0>4}-{d:0>2}-{d:0>2}T{d:0>2}:{d:0>2}:{d:0>2}Z", .{
        yd.year, md.month.numeric(), md.day_index + 1, ds.getHoursIntoDay(), ds.getMinutesIntoHour(), ds.getSecondsIntoMinute(),
    }) catch unreachable;
}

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

pub const Request = policy.Request;

pub fn parseRequest(name: []const u8) ?Request {
    return policy.parse_request(name);
}

fn handle(req: Request, peer: ?i32) ?[]const u8 {
    switch (req) {
        .heavy => |pid| return heavy(pid),
        .heavy_self => return if (peer) |pid| heavy(pid) else "heavy needs a pid",
        .protect_self => return if (peer) |pid| protectSelf(pid) else "protect-self needs a socket peer",
        .reboot => return reboot(),
        .login => return login(),
        .dmabuf_snapshot => return dmabufSnapshot(),
        .charge_limit => |n| return chargeLimit(n),
    }
}

fn serveFile(_: void, name: []const u8) void {
    var p_buf: [path_max]u8 = undefined;
    const p = at(&p_buf, "/run/root-helper/requests/{s}", .{name});
    if (p.len == 0) return;
    const owner = ownerOf(p);
    _ = linux.unlink(p);
    if (owner != cfg.uid) return;
    const req = parseRequest(name) orelse return;
    if (cfg.biogate_pubkey != null and req == .reboot) {
        logLine("reboot refused: file-drop requests/reboot retired when biogate is active", .{});
        return;
    }
    // The helper cannot tell which program dropped a file, so a login never comes this way.
    if (req == .login) {
        logLine("login refused: file-drop requests/login is never accepted", .{});
        return;
    }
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

const ProtectOutcome = enum { protected, already, unwanted, missing, write_failed };

/// guix-daemon starts builders at oom_score_adj 1000, which makes earlyoom kill
/// any of them, however small, before everything else. At 0 they rank by size.
fn levelBuilder(pid: u32) void {
    var p_buf: [path_max]u8 = undefined;
    var a_buf: [16]u8 = undefined;
    const path = at(&p_buf, "/proc/{d}/oom_score_adj", .{pid});
    const text = readFile(path, &a_buf) orelse return;
    const adj = std.fmt.parseInt(i32, std.mem.trim(u8, text, " \n"), 10) catch return;
    if (adj > 0) _ = writeFile(path, "0");
}

fn protectPid(pid: u32) ProtectOutcome {
    var p_buf: [path_max]u8 = undefined;
    const st = statOf(at(&p_buf, "/proc/{d}", .{pid})) orelse return .missing;
    const is_user = st.uid == cfg.uid;
    const is_root = st.uid == 0;
    const is_guixbuild = if (guixbuild_gid) |g| st.gid == g else false;
    if (!is_user and !is_root and !is_guixbuild) return .unwanted;

    const argv = readFile(at(&p_buf, "/proc/{d}/cmdline", .{pid}), &proc_buf) orelse return .missing;
    if (argv.len == 0) return .missing;

    const env = if (is_user) (readFile(at(&p_buf, "/proc/{d}/environ", .{pid}), &env_buf) orelse "") else "";
    const wanted = is_user and protectWanted(argv, env);

    if (cfg.root.len == 0) {
        if (sched_bpf.classifyProcess(argv, env, wanted, is_guixbuild)) |cls| {
            sched_bpf.tagPid(pid, cls);
        }
    }

    if (!wanted) {
        if (is_guixbuild and !is_user) levelBuilder(pid);
        return .unwanted;
    }
    var a_buf: [16]u8 = undefined;
    const adj_text = readFile(at(&p_buf, "/proc/{d}/oom_score_adj", .{pid}), &a_buf) orelse return .missing;
    const adj = std.fmt.parseInt(i32, std.mem.trim(u8, adj_text, " \n"), 10) catch return .missing;
    if (adj <= protected_adj) return .already;
    if (writeFile(at(&p_buf, "/proc/{d}/oom_score_adj", .{pid}), "-500")) {
        var shown: [160]u8 = undefined;
        const n = @min(argv.len, shown.len);
        @memcpy(shown[0..n], argv[0..n]);
        for (shown[0..n]) |*c| if (c.* == 0) {
            c.* = ' ';
        };
        say("protected {d} {s}", .{ pid, shown[0..n] });
        return .protected;
    }
    return .write_failed;
}

fn protect(pid: u32) void {
    _ = protectPid(pid);
}

fn protectSelf(pid: i32) ?[]const u8 {
    if (pid <= 0) return "invalid pid";
    return switch (protectPid(@intCast(pid))) {
        .protected, .already => null,
        .unwanted => "not a protected process",
        .missing => "no such process",
        .write_failed => "cannot set oom_score_adj",
    };
}

fn protectEntry(_: void, name: []const u8) void {
    const pid = std.fmt.parseInt(u32, name, 10) catch return;
    protect(pid);
}

fn protectAll() void {
    var p_buf: [path_max]u8 = undefined;
    eachEntry(at(&p_buf, "/proc", .{}), {}, protectEntry);
}

fn enableMemory() void {
    var p_buf: [path_max]u8 = undefined;
    mkdirP(at(&p_buf, "/sys/fs/cgroup/heavy", .{}));
    for ([_][]const u8{ "", "/heavy" }) |sub| {
        var buf: [256]u8 = undefined;
        const f = at(&p_buf, "/sys/fs/cgroup{s}/cgroup.subtree_control", .{sub});
        const have = readFile(f, &buf) orelse "";
        const need_mem = std.mem.indexOf(u8, have, "memory") == null;
        const need_cpu = std.mem.indexOf(u8, have, "cpu") == null;
        if (need_mem and need_cpu) {
            _ = writeFile(f, "+memory +cpu");
        } else if (need_mem) {
            _ = writeFile(f, "+memory");
        } else if (need_cpu) {
            _ = writeFile(f, "+cpu");
        }
    }
    var buf: [64]u8 = undefined;
    const max = readFile(at(&p_buf, "/sys/fs/cgroup/heavy/memory.max", .{}), &buf) orelse "";
    if (!std.mem.eql(u8, std.mem.trim(u8, max, " \n"), cfg.heavy_max)) {
        _ = writeFile(at(&p_buf, "/sys/fs/cgroup/heavy/memory.max", .{}), cfg.heavy_max);
        _ = writeFile(at(&p_buf, "/sys/fs/cgroup/heavy/memory.swap.max", .{}), cfg.heavy_swap_max);
    }
    if (cfg.heavy_uclamp_max.len > 0) {
        const umax = readFile(at(&p_buf, "/sys/fs/cgroup/heavy/cpu.uclamp.max", .{}), &buf) orelse "";
        if (!std.mem.eql(u8, std.mem.trim(u8, umax, " \n"), cfg.heavy_uclamp_max)) {
            _ = writeFile(at(&p_buf, "/sys/fs/cgroup/heavy/cpu.uclamp.max", .{}), cfg.heavy_uclamp_max);
        }
    }
}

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
    const cg_ino: u64 = if (statOf(leaf)) |st| st.ino else 0;
    if (cfg.root.len == 0 and cg_ino != 0) {
        sched_bpf.tagCgroup(cg_ino, sched_bpf.cls_batch_bg);
    }
    var f_buf: [path_max]u8 = undefined;
    _ = writeFile(at(&f_buf, "/sys/fs/cgroup/heavy/job-{d}/memory.oom.group", .{pid}), "1");
    var n_buf: [16]u8 = undefined;
    const text = std.fmt.bufPrint(&n_buf, "{d}", .{pid}) catch unreachable;
    if (!writeFile(at(&f_buf, "/sys/fs/cgroup/heavy/job-{d}/cgroup.procs", .{pid}), text)) return "cannot move it";
    say("heavy {d}", .{pid});
    watchLeaf(pid, cg_ino);
    return null;
}

fn sweepLeaf(_: void, name: []const u8) void {
    if (!std.mem.startsWith(u8, name, "job-")) return;
    var p_buf: [path_max]u8 = undefined;
    var buf: [256]u8 = undefined;
    const events = readFile(at(&p_buf, "/sys/fs/cgroup/heavy/{s}/cgroup.events", .{name}), &buf) orelse return;
    const leaf_dir = at(&p_buf, "/sys/fs/cgroup/heavy/{s}", .{name});
    const cg_ino: u64 = if (statOf(leaf_dir)) |st| st.ino else 0;
    if (std.mem.indexOf(u8, events, "populated 0") != null) {
        if (cfg.root.len == 0 and cg_ino != 0) sched_bpf.untagCgroup(cg_ino);
        _ = linux.rmdir(leaf_dir);
    } else {
        const pid = std.fmt.parseInt(i32, name[4..], 10) catch return;
        if (cfg.root.len == 0 and cg_ino != 0) sched_bpf.tagCgroup(cg_ino, sched_bpf.cls_batch_bg);
        watchLeaf(pid, cg_ino);
    }
}

fn sweepLeaves() void {
    var p_buf: [path_max]u8 = undefined;
    eachEntry(at(&p_buf, "/sys/fs/cgroup/heavy", .{}), {}, sweepLeaf);
}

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

var snap_buf: [file_max]u8 = undefined;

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

/// Seconds since the time recorded at `last_path`, when that is under `interval`.
fn coolingDown(last_path: [:0]const u8, t: i64, interval: i64) ?i64 {
    const last: i64 = readNumber(last_path) orelse return null;
    const ago = t - last;
    const cooling = if (interval >= 0 and interval < 86400 and t >= 0 and t < 4000000000)
        !policy.reboot_cooldown_ok(t, last, interval)
    else
        ago >= 0 and ago < interval;
    return if (cooling) ago else null;
}

/// Record `t` at `last_path` and write the one-shot token greetd's start reads.
fn arm(last_path: [:0]const u8, token_path: [:0]const u8, t: i64) bool {
    var d_buf: [path_max]u8 = undefined;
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
    return writePrivate(token_path, token, 0o600, null);
}

fn reboot() ?[]const u8 {
    const t = now();
    var l_buf: [path_max]u8 = undefined;
    const last_path = at(&l_buf, "/var/lib/remote-reboot/last", .{});
    if (coolingDown(last_path, t, cfg.reboot_interval)) |ago| {
        logLine("reboot refused: the last was {d} s ago, under {d} s", .{ ago, cfg.reboot_interval });
        return "rebooted too recently";
    }
    var a_buf: [path_max]u8 = undefined;
    const autologin = at(&a_buf, "/var/lib/remote-reboot/autologin", .{});
    if (!arm(last_path, autologin, t)) return "cannot arm the auto-login";
    logLine("reboot requested: auto-login armed, rebooting", .{});
    linux.sync();
    const status = run(cfg.reboot_command, &.{cfg.reboot_command});
    if (status != 0) {
        _ = linux.unlink(autologin);
        logLine("reboot failed ({d}); auto-login disarmed", .{status});
        return "reboot failed";
    }
    return null;
}

fn envField(text: []const u8, key: []const u8) []const u8 {
    var lines = std.mem.splitScalar(u8, text, '\n');
    while (lines.next()) |line| {
        const eq = std.mem.indexOfScalar(u8, line, '=') orelse continue;
        if (std.mem.eql(u8, line[0..eq], key)) return std.mem.trim(u8, line[eq + 1 ..], " \r");
    }
    return "";
}

fn hasActiveSession() bool {
    var p_buf: [path_max]u8 = undefined;
    var u_buf: [8192]u8 = undefined;
    const user = readFile(at(&p_buf, "/run/systemd/users/{d}", .{cfg.uid}), &u_buf) orelse return false;
    const sid = envField(user, "DISPLAY");
    if (sid.len == 0) return false;
    var s_buf: [8192]u8 = undefined;
    const session = readFile(at(&p_buf, "/run/systemd/sessions/{s}", .{sid}), &s_buf) orelse return false;
    // An SSH session becomes DISPLAY when nobody is at the screen, and restarting
    // greetd does not end it. Keep in step with desktop? in varv's machine.clj.
    return std.mem.eql(u8, envField(session, "CLASS"), "user") and
        !std.mem.eql(u8, envField(session, "REMOTE"), "1") and
        (std.mem.eql(u8, envField(session, "STATE"), "active") or std.mem.eql(u8, envField(session, "TYPE"), "wayland"));
}

fn login() ?[]const u8 {
    // Restarting greetd ends the session it started, with everything open in it.
    if (hasActiveSession()) {
        logLine("login refused: user already has an active session", .{});
        return "already logged in";
    }
    const t = now();
    var l_buf: [path_max]u8 = undefined;
    const last_path = at(&l_buf, "/var/lib/remote-reboot/last-login", .{});
    if (coolingDown(last_path, t, cfg.login_interval)) |ago| {
        logLine("login refused: the last was {d} s ago, under {d} s", .{ ago, cfg.login_interval });
        return "login requested too recently";
    }
    var a_buf: [path_max]u8 = undefined;
    const token = at(&a_buf, "/var/lib/remote-reboot/login", .{});
    if (!arm(last_path, token, t)) return "cannot arm the login";
    logLine("login requested: one-shot login armed, restarting greetd", .{});
    linux.sync();
    const status = if (cfg.login_command) |program|
        run(program, &.{program})
    else
        run("/run/current-system/profile/bin/herd", &.{ "herd", "restart", "greetd" });
    if (status != 0) {
        _ = linux.unlink(token);
        logLine("login failed ({d}); token disarmed", .{status});
        return "login failed";
    }
    return null;
}

fn run(program: [:0]const u8, argv: [:null]const ?[*:0]const u8) i32 {
    const envp = [_:null]?[*:0]const u8{"PATH=/run/current-system/profile/bin:/run/current-system/profile/sbin"};
    const pid_rc = linux.fork();
    if (!ok(pid_rc)) return -1;
    if (pid_rc == 0) {
        _ = linux.execve(program, argv.ptr, &envp);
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

fn copySource(i: usize) bool {
    const src = sources[i];
    var p_buf: [path_max]u8 = undefined;
    const p = at(&p_buf, "{s}", .{src.path});
    const st = statOf(p) orelse {
        offsets[i] = 0;
        return false;
    };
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

var epfd: i32 = -1;
var inotify: i32 = -1;
var wd_requests: i32 = -1;
var wd_var_log: i32 = -1;
var wd_logs: [sources.len]i32 = @splat(-1);
const Leaf = struct { wd: i32 = -1, pid: i32 = 0, cg_ino: u64 = 0 };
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

fn watchLeaf(pid: i32, cg_ino: u64) void {
    if (inotify < 0) return;
    var p_buf: [path_max]u8 = undefined;
    const wd = watch(at(&p_buf, "/sys/fs/cgroup/heavy/job-{d}/cgroup.events", .{pid}), IN.MODIFY);
    if (wd < 0) return;
    for (&leaves) |*l| if (l.wd == wd) {
        if (cg_ino != 0) l.cg_ino = cg_ino;
        return;
    };
    for (&leaves) |*l| if (l.wd < 0) {
        l.* = .{ .wd = wd, .pid = pid, .cg_ino = cg_ino };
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
                if (cfg.root.len == 0 and l.cg_ino != 0) sched_bpf.untagCgroup(l.cg_ino);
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

const CN_IDX_PROC = 1;
const CN_VAL_PROC = 1;
const PROC_CN_MCAST_LISTEN = 1;
const PROC_EVENT_EXEC = 2;
const nlmsg_len = 16;
const cn_len = 20;

var proc_sock: i32 = -1;

fn startProcConnector() void {
    const s_rc = linux.socket(linux.AF.NETLINK, linux.SOCK.DGRAM | linux.SOCK.CLOEXEC | linux.SOCK.NONBLOCK, 11);
    if (!ok(s_rc)) return;
    const s: i32 = @intCast(s_rc);
    // Size the receive buffer generously to absorb fork/exec bursts without ENOBUFS.
    const rcvbuf: c_int = 1024 * 1024;
    if (!ok(linux.setsockopt(s, linux.SOL.SOCKET, linux.SO.RCVBUFFORCE, @ptrCast(&rcvbuf), @sizeOf(c_int)))) {
        _ = linux.setsockopt(s, linux.SOL.SOCKET, linux.SO.RCVBUF, @ptrCast(&rcvbuf), @sizeOf(c_int));
    }
    var addr = linux.sockaddr.nl{ .pid = 0, .groups = CN_IDX_PROC };
    if (!ok(linux.bind(s, @ptrCast(&addr), @sizeOf(linux.sockaddr.nl)))) {
        say("no proc connector (not root?): protecting at start only", .{});
        close(s);
        return;
    }
    // cBPF loads are big-endian.
    const filter = [_]SockFilter{
        .{ .code = 0x20, .jt = 0, .jf = 0, .k = nlmsg_len + cn_len },
        .{ .code = 0x15, .jt = 0, .jf = 1, .k = std.mem.nativeToBig(u32, PROC_EVENT_EXEC) },
        .{ .code = 0x06, .jt = 0, .jf = 0, .k = 0xffff },
        .{ .code = 0x06, .jt = 0, .jf = 0, .k = 0 },
    };
    const prog = SockFprog{ .len = filter.len, .filter = &filter };
    _ = linux.setsockopt(s, linux.SOL.SOCKET, linux.SO.ATTACH_FILTER, @ptrCast(&prog), @sizeOf(SockFprog));
    var msg: extern struct { nl: [nlmsg_len]u8, cn: [cn_len]u8, op: u32 } = undefined;
    @memset(std.mem.asBytes(&msg), 0);
    std.mem.writeInt(u32, msg.nl[0..4], @sizeOf(@TypeOf(msg)), .little);
    std.mem.writeInt(u16, msg.nl[4..6], 3, .little);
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
    var overflowed = false;
    var nobufs_seen: usize = 0;
    while (true) {
        const rc = linux.recvfrom(proc_sock, &buf, buf.len, 0, null, null);
        if (!ok(rc)) {
            const err = linux.errno(rc);
            if (err == .INTR) continue;
            if (err == .NOBUFS) {
                overflowed = true;
                nobufs_seen += 1;
                if (nobufs_seen >= 16) break;
                continue;
            }
            break;
        }
        const base = nlmsg_len + cn_len;
        if (rc < base + 24) continue;
        if (std.mem.readInt(u32, buf[base..][0..4], .little) != PROC_EVENT_EXEC) continue;
        const tgid = std.mem.readInt(u32, buf[base + 20 ..][0..4], .little);
        protect(tgid);
    }
    if (overflowed) {
        say("proc connector overflow (ENOBUFS): rescanning /proc", .{});
        protectAll();
    }
}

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
    _ = linux.chmod(p, 0o666);
    listen_sock = s;
}

const Gate = struct { action: cap_verify.ActionId, verb: []const u8 };

/// The approval a request needs once biogate is configured, or null for none.
fn gateOf(req: Request) ?Gate {
    return switch (req) {
        .reboot => .{ .action = .root_reboot, .verb = "reboot" },
        .login => .{ .action = .root_login, .verb = "login" },
        .heavy, .heavy_self, .protect_self, .dmabuf_snapshot, .charge_limit => null,
    };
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
        // A client that hung up first must cost its answer, not the daemon: a
        // plain write raises SIGPIPE.
        _ = linux.sendto(c, answer.ptr, answer.len, linux.MSG.NOSIGNAL, null, 0);
    }
}

fn serveConnection(c: i32) []const u8 {
    var cred: Ucred = undefined;
    var len: linux.socklen_t = @sizeOf(Ucred);
    if (!ok(linux.getsockopt(c, linux.SOL.SOCKET, linux.SO.PEERCRED, @ptrCast(&cred), &len))) return "refused: no credentials\n";
    if (cred.uid != cfg.uid) return "refused: not the user\n";
    const tv = linux.timeval{ .sec = 1, .usec = 0 };
    _ = linux.setsockopt(c, linux.SOL.SOCKET, linux.SO.RCVTIMEO, @ptrCast(&tv), @sizeOf(linux.timeval));
    var buf: [512]u8 = undefined;
    var n: usize = 0;
    while (n < buf.len) {
        const rc = linux.read(c, buf[n..].ptr, buf.len - n);
        if (!ok(rc) or rc == 0) break;
        n += rc;
        if (std.mem.indexOfScalar(u8, buf[0..n], '\n') != null) break;
    }
    const line = std.mem.trimEnd(u8, buf[0..n], "\n");
    if (std.mem.indexOfScalar(u8, line, '\n') != null) return "refused: one request per connection\n";

    if (std.mem.startsWith(u8, line, "cap ")) {
        const rest = line[4..];
        const sp = std.mem.indexOfScalar(u8, rest, ' ') orelse return "refused: malformed cap line\n";
        const tok_hex = rest[0..sp];
        const act_str = rest[sp + 1 ..];
        const req = parseRequest(act_str) orelse return "refused: unknown request\n";
        const gate = gateOf(req) orelse return "refused: cap only gates reboot and login in root-helper\n";
        const pk_path = cfg.biogate_pubkey orelse return "refused: biogate not configured\n";
        if (cap_verify.loadPubkeyFile(pk_path)) |pk| {
            cap_verifier.pubkey = pk;
            cap_verifier.has_pubkey = true;
        } else {
            return "refused: biogate pubkey unavailable\n";
        }
        const tok = cap_verify.decodeTokenHex(tok_hex) orelse return "refused: malformed token\n";
        const start = cap_verify.readPidStarttime(cred.pid) orelse return "refused: cannot read peer stat\n";
        const exe_h = cap_verify.readPidExeSha256(cred.pid) orelse return "refused: cannot hash peer exe\n";
        const args_h = cap_verify.computeArgsHash(gate.action, gate.verb);
        if (cap_verifier.verifyAndConsume(&tok, cred.uid, cred.pid, start, exe_h, gate.action, args_h, cap_verify.boottimeNs())) |why| {
            say("socket cap {s}: {s}", .{ gate.verb, why });
            return std.fmt.bufPrint(&answer_buf, "refused: {s}\n", .{why}) catch "refused\n";
        }
        if (handle(req, cred.pid)) |why| {
            say("socket cap {s}: {s}", .{ gate.verb, why });
            return std.fmt.bufPrint(&answer_buf, "refused: {s}\n", .{why}) catch "refused\n";
        }
        return "ok\n";
    }

    const req = parseRequest(line) orelse return "refused: unknown request\n";
    if (cfg.biogate_pubkey != null) if (gateOf(req)) |gate| {
        logLine("{s} refused: unauthenticated socket {s} blocked by biogate", .{ gate.verb, gate.verb });
        return std.fmt.bufPrint(&answer_buf, "refused: {s} requires CapTokenV1\n", .{gate.verb}) catch "refused\n";
    };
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

fn retagOnReopen() void {
    if (cfg.root.len != 0) return;
    sched_bpf.refresh();
    if (!sched_bpf.takeReopened()) return;
    protectAll();
    sweepLeaves();
}

fn loop() noreturn {
    epfd = @intCast(linux.epoll_create1(linux.EPOLL.CLOEXEC));
    addEpoll(inotify, @intFromEnum(Tag.inotify));
    addEpoll(proc_sock, @intFromEnum(Tag.proc));
    addEpoll(listen_sock, @intFromEnum(Tag.listen));
    var events: [8]linux.epoll_event = undefined;
    while (true) {
        const rc = linux.epoll_wait(epfd, &events, events.len, 5000);
        retagOnReopen();
        if (!ok(rc)) continue;
        for (events[0..rc]) |ev| switch (@as(Tag, @enumFromInt(ev.data.u64))) {
            .inotify => onInotify(),
            .proc => onProc(),
            .listen => onAccept(),
        };
    }
}

const keep_caps = [_]u5{ 0, 1, 2, 3, 19, 24 };

fn dropPrivileges() void {
    if (linux.getuid() != 0) return;
    _ = linux.prctl(38, 1, 0, 0, 0);
    var mask: u64 = 0;
    for (keep_caps) |c| mask |= @as(u64, 1) << c;
    var cap: u6 = 0;
    while (cap < 41) : (cap += 1) {
        if (mask & (@as(u64, 1) << cap) == 0) _ = linux.prctl(24, cap, 0, 0, 0);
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
    guixbuild_gid = gidOf("guixbuild");
    protectAll();
    setupRequests();
    serveRequests();
    sweepLeaves();
    applyChargeLimit();
    readOffsets();
    copyLogs();
}

pub fn main(init: std.process.Init.Minimal) !void {
    var args_buf: [32][:0]const u8 = undefined;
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
    try t.expectEqual(Request.protect_self, parseRequest("protect-self").?);
    try t.expectEqual(Request.reboot, parseRequest("reboot").?);
    try t.expectEqual(Request.login, parseRequest("login").?);
    try t.expectEqual(Request.dmabuf_snapshot, parseRequest("dmabuf-snapshot").?);
    try t.expectEqual(Request{ .charge_limit = 80 }, parseRequest("charge-limit-80").?);
    try t.expectEqual(Request{ .charge_limit = 100 }, parseRequest("charge-limit-100").?);
    for ([_][]const u8{ "", "junk", "heavy-", "heavy-0", "heavy-1", "heavy-01", "heavy-99999999", "heavy--1",
        "heavy-12 ", "Reboot", "reboot\n", "Login", "login ", "login-1000", "charge-limit-42", "charge-limit-080", "../reboot", "heavy-1/x" }) |bad|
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

test {
    _ = sched_bpf;
}
