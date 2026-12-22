// j313-schedd: Root Shepherd daemon loading and supervising j313_sched.bpf.o.
//
// Safety contract:
//   - The struct_ops BPF link is NEVER pinned in bpffs; SIGKILL/OOM/SIGTERM
//     closes the link fd and immediately reverts the kernel to stock EEVDF.
//   - On verifier rejection, logs libbpf diagnostics and exits 78 (EX_CONFIG).
//   - Monitors exit_map + /sys/kernel/sched_ext/state every 5 s and logs exact
//     kernel ejection reasons.
//   - Sweeps dead PIDs from class_map every 30 s as belt-and-suspenders beside
//     BPF's exit_task callback.
const std = @import("std");
const linux = std.os.linux;
const abi = @import("abi.zig");
const handoff = abi.handoff;

const c = @import("libbpf_c");

const bpf_elf = @embedFile("j313_bpf_obj");

const Config = struct {
    pin_dir: [:0]const u8 = abi.pin_dir_default,
    handoff_socket: [:0]const u8 = "/run/" ++ handoff.socket_run_path,
    user_uid: u32 = 1000,
    partial: bool = false,
    dry_run: bool = false,
    verify: bool = false,
};

var cfg: Config = .{};

fn logMsg(comptime fmt: []const u8, args: anytype) void {
    var buf: [1024]u8 = undefined;
    const msg = std.fmt.bufPrint(&buf, "j313-schedd: " ++ fmt ++ "\n", args) catch return;
    _ = linux.write(2, msg.ptr, msg.len);
}

fn libbpfPrint(level: c.enum_libbpf_print_level, fmt: [*c]const u8, args: c.va_list) callconv(.c) c_int {
    if (level == c.LIBBPF_DEBUG) return 0;
    return c.vfprintf(c.stderr, fmt, args);
}

fn parseArgs(init: std.process.Init.Minimal) !void {
    var it = std.process.Args.Iterator.init(init.args);
    _ = it.skip();
    while (it.next()) |arg| {
        if (std.mem.eql(u8, arg, "--partial")) {
            cfg.partial = true;
        } else if (std.mem.eql(u8, arg, "--dry-run")) {
            cfg.dry_run = true;
        } else if (std.mem.eql(u8, arg, "--verify")) {
            cfg.verify = true;
        } else if (std.mem.eql(u8, arg, "--pin-dir")) {
            cfg.pin_dir = it.next() orelse return error.Usage;
        } else if (std.mem.eql(u8, arg, "--handoff-socket")) {
            cfg.handoff_socket = it.next() orelse return error.Usage;
        } else if (std.mem.eql(u8, arg, "--user-uid")) {
            const s = it.next() orelse return error.Usage;
            cfg.user_uid = std.fmt.parseInt(u32, s, 10) catch return error.Usage;
        } else {
            return error.Usage;
        }
    }
}

const Statfs = extern struct {
    f_type: i64,
    f_bsize: i64,
    f_blocks: u64,
    f_bfree: u64,
    f_bavail: u64,
    f_files: u64,
    f_ffree: u64,
    f_fsid: [2]i32,
    f_namelen: i64,
    f_frsize: i64,
    f_flags: i64,
    f_spare: [4]i64,
};

fn isBpffs(path: [*:0]const u8) bool {
    var st: Statfs = undefined;
    const rc = linux.syscall2(.statfs, @intFromPtr(path), @intFromPtr(&st));
    if (linux.errno(rc) != .SUCCESS) return false;
    return st.f_type == abi.bpf_fs_magic;
}

fn ensurePinDir() !void {
    // Check parent directory (typically /sys/fs/bpf) is mounted as bpffs.
    const parent_slice = std.fs.path.dirname(cfg.pin_dir) orelse "/sys/fs/bpf";
    var parent_buf: [512]u8 = undefined;
    const parent_z = std.fmt.bufPrintSentinel(&parent_buf, "{s}", .{parent_slice}, 0) catch return error.PathTooLong;
    if (!isBpffs(parent_z)) {
        logMsg("ERROR: {s} is not mounted as bpffs (mount -t bpf bpffs /sys/fs/bpf)", .{parent_slice});
        return error.NoBpffs;
    }
    const rc = linux.mkdir(cfg.pin_dir, 0o755);
    const err = linux.errno(rc);
    if (err != .SUCCESS and err != .EXIST) {
        logMsg("ERROR: mkdir({s}) failed: {s}", .{ cfg.pin_dir, @tagName(err) });
        return error.MkdirFailed;
    }
    _ = linux.chmod(cfg.pin_dir, 0o755);
}

const PinSpec = struct {
    name: [:0]const u8,
    mode: u32,
    uid: u32,
};

fn pinSpecs(user_uid: u32) [5]PinSpec {
    return .{
        .{ .name = "focus_map", .mode = 0o660, .uid = user_uid },
        .{ .name = "policy_map", .mode = 0o660, .uid = user_uid },
        .{ .name = "class_map", .mode = 0o600, .uid = 0 },
        .{ .name = "cgroup_map", .mode = 0o600, .uid = 0 },
        .{ .name = "stats_map", .mode = 0o444, .uid = 0 },
    };
}

fn unpinAll() void {
    var pbuf: [512]u8 = undefined;
    for (pinSpecs(cfg.user_uid)) |spec| {
        const p = std.fmt.bufPrintSentinel(&pbuf, "{s}/{s}", .{ cfg.pin_dir, spec.name }, 0) catch continue;
        _ = linux.unlink(p);
    }
}

fn pinMaps(obj: *c.bpf_object) !void {
    var pbuf: [512]u8 = undefined;
    for (pinSpecs(cfg.user_uid)) |spec| {
        const map = c.bpf_object__find_map_by_name(obj, spec.name.ptr) orelse {
            logMsg("ERROR: map {s} missing from BPF object", .{spec.name});
            return error.MissingMap;
        };
        const p = std.fmt.bufPrintSentinel(&pbuf, "{s}/{s}", .{ cfg.pin_dir, spec.name }, 0) catch return error.PathTooLong;
        _ = linux.unlink(p);
        if (c.bpf_map__pin(map, p.ptr) != 0) {
            logMsg("ERROR: bpf_map__pin({s}) failed", .{p});
            return error.PinFailed;
        }
        _ = linux.chown(p, spec.uid, std.math.maxInt(u32));
        _ = linux.chmod(p, spec.mode);
    }
}

/// Serves the live map fds to obs-sampler and root-helper.  Without the
/// socket the scheduler still runs; holders just find no maps and leave the
/// safe defaults (stale policy, untagged tasks) in place.
fn startHandoff(obj: *c.bpf_object) ?handoff.Server {
    var fds: [handoff.slot_count]i32 = @splat(-1);
    for (pinSpecs(cfg.user_uid)) |spec| {
        const slot = std.meta.stringToEnum(handoff.Slot, spec.name) orelse continue;
        if (c.bpf_object__find_map_by_name(obj, spec.name.ptr)) |m| fds[@intFromEnum(slot)] = c.bpf_map__fd(m);
    }
    if (std.fs.path.dirname(cfg.handoff_socket)) |dir| {
        var dbuf: [512]u8 = undefined;
        if (std.fmt.bufPrintSentinel(&dbuf, "{s}", .{dir}, 0)) |d| {
            _ = linux.mkdir(d, 0o755);
        } else |_| {}
    }
    var s = handoff.Server{
        .generation = handoff.bootGeneration(),
        .fds = fds,
        .user_uid = cfg.user_uid,
        .path = cfg.handoff_socket,
    };
    s.start() catch |e| {
        logMsg("WARN: handoff socket {s} unavailable ({s}); map holders stay detached", .{ cfg.handoff_socket, @errorName(e) });
        return null;
    };
    return s;
}

fn sweepDeadPids(class_fd: i32) void {
    var cur_key: u32 = 0;
    var next_key: u32 = 0;
    var has_cur = false;
    var stale: [64]u32 = undefined;
    var stale_len: usize = 0;
    var rounds: usize = 0;

    while (rounds < 1024) : (rounds += 1) {
        const ok = abi.bpfMapGetNextKey(class_fd, if (has_cur) &cur_key else null, &next_key);
        if (!ok) break;
        cur_key = next_key;
        has_cur = true;

        var pbuf: [64]u8 = undefined;
        const p = std.fmt.bufPrintSentinel(&pbuf, "/proc/{d}", .{cur_key}, 0) catch continue;
        if (linux.errno(linux.faccessat(linux.AT.FDCWD, p, 0, 0)) != .SUCCESS) {
            if (stale_len < stale.len) {
                stale[stale_len] = cur_key;
                stale_len += 1;
            }
        }
    }
    for (stale[0..stale_len]) |pid| {
        _ = abi.bpfMapDelete(class_fd, &pid);
    }
}

fn readSchedExtState(buf: []u8) []const u8 {
    const rc = linux.open("/sys/kernel/sched_ext/state", .{ .ACCMODE = .RDONLY, .CLOEXEC = true }, 0);
    if (linux.errno(rc) != .SUCCESS) return "unknown";
    const fd: i32 = @intCast(rc);
    defer _ = linux.close(fd);
    const n = linux.read(fd, buf.ptr, buf.len);
    if (linux.errno(n) != .SUCCESS) return "unknown";
    return std.mem.trim(u8, buf[0..n], " \r\n\t");
}

fn monoNs() u64 {
    var ts: linux.timespec = undefined;
    _ = linux.clock_gettime(.MONOTONIC, &ts);
    return @as(u64, @intCast(ts.sec)) * 1_000_000_000 + @as(u64, @intCast(ts.nsec));
}

pub fn main(init: std.process.Init.Minimal) !void {
    parseArgs(init) catch {
        logMsg("usage: j313-schedd [--pin-dir PATH] [--handoff-socket PATH] [--user-uid UID] [--partial] [--dry-run | --verify]", .{});
        linux.exit_group(2);
    };

    _ = c.libbpf_set_print(libbpfPrint);

    const obj = c.bpf_object__open_mem(bpf_elf.ptr, bpf_elf.len, null) orelse {
        logMsg("ERROR: bpf_object__open_mem failed", .{});
        linux.exit_group(78);
    };
    defer c.bpf_object__close(obj);

    const active_ops_name: [:0]const u8 = if (cfg.partial) "j313_ops_partial" else "j313_ops";
    const inactive_ops_name: [:0]const u8 = if (cfg.partial) "j313_ops" else "j313_ops_partial";

    const active_ops = c.bpf_object__find_map_by_name(obj, active_ops_name.ptr) orelse {
        logMsg("ERROR: struct_ops map {s} not found", .{active_ops_name});
        linux.exit_group(78);
    };
    if (c.bpf_object__find_map_by_name(obj, inactive_ops_name.ptr)) |inactive_ops| {
        _ = c.bpf_map__set_autocreate(inactive_ops, false);
    }

    if (cfg.dry_run) {
        for (pinSpecs(cfg.user_uid)) |spec| {
            if (c.bpf_object__find_map_by_name(obj, spec.name.ptr) == null) {
                logMsg("ERROR: dry-run missing map {s}", .{spec.name});
                linux.exit_group(1);
            }
        }
        logMsg("dry-run ok: ELF ({d} bytes), ops={s}, 5 pinned maps verified", .{ bpf_elf.len, active_ops_name });
        return;
    }

    // --verify: run the kernel verifier on the active ops (bpf_object__load) and
    // exit without attaching or pinning, so a rejection fails a check instead of
    // crash-looping the Shepherd service.  Exit 77 means no CAP_BPF, so nothing was verified.
    if (cfg.verify) {
        const rc = c.bpf_object__load(obj);
        if (rc == -@as(c_int, @intFromEnum(linux.E.PERM))) {
            logMsg("verify: no CAP_BPF/CAP_SYS_ADMIN (run as root); nothing verified", .{});
            linux.exit_group(77);
        }
        if (rc != 0) {
            logMsg("ERROR: verify: bpf_object__load({s}) failed rc={d} (verifier rejected)", .{ active_ops_name, rc });
            linux.exit_group(78);
        }
        logMsg("verify ok: kernel verifier accepted ops={s}; not attached", .{active_ops_name});
        return;
    }

    ensurePinDir() catch linux.exit_group(78);

    if (c.bpf_object__load(obj) != 0) {
        logMsg("ERROR: bpf_object__load failed (verifier rejected or missing CAP_BPF); staying on EEVDF", .{});
        linux.exit_group(78);
    }

    // Initialize safe default policy before attaching.
    if (c.bpf_object__find_map_by_name(obj, "policy_map")) |pm| {
        const pfd = c.bpf_map__fd(pm);
        var zero: u32 = 0;
        var init_pol = abi.PolicyMap{
            .regime = @intFromEnum(abi.Regime.cool_bat),
            .batch_slice_us = 4000,
            .allow_p_spill = 0,
            .updated_ns = 0, // stale until obs-sampler ticks -> safe E-only default
        };
        _ = c.bpf_map_update_elem(pfd, &zero, &init_pol, c.BPF_ANY);
    }

    // Attach struct_ops; link stays strictly unpinned in memory so any crash reverts to EEVDF.
    const link = c.bpf_map__attach_struct_ops(active_ops) orelse {
        logMsg("ERROR: bpf_map__attach_struct_ops({s}) failed", .{active_ops_name});
        linux.exit_group(78);
    };
    defer _ = c.bpf_link__destroy(link);

    pinMaps(obj) catch {
        unpinAll();
        linux.exit_group(78);
    };
    defer unpinAll();

    var server = startHandoff(obj);
    defer if (server) |*s| s.stop();

    const class_fd = c.bpf_map__fd(c.bpf_object__find_map_by_name(obj, "class_map").?);
    const exit_fd = c.bpf_map__fd(c.bpf_object__find_map_by_name(obj, "exit_map").?);

    // Block SIGTERM/SIGINT and wait via signalfd + poll.
    var mask = linux.sigemptyset();
    linux.sigaddset(&mask, linux.SIG.TERM);
    linux.sigaddset(&mask, linux.SIG.INT);
    _ = linux.sigprocmask(linux.SIG.BLOCK, &mask, null);
    const sfd_rc = linux.signalfd(-1, &mask, linux.SFD.CLOEXEC | linux.SFD.NONBLOCK);
    if (linux.errno(sfd_rc) != .SUCCESS) {
        logMsg("ERROR: signalfd failed", .{});
        linux.exit_group(1);
    }
    const sfd: i32 = @intCast(sfd_rc);
    defer _ = linux.close(sfd);

    logMsg("attached {s} (partial={}) pin_dir={s} user_uid={d} generation={d}", .{
        active_ops_name, cfg.partial, cfg.pin_dir, cfg.user_uid, if (server) |s| s.generation else 0,
    });

    var last_sweep = monoNs();
    var pfd = [_]linux.pollfd{
        .{ .fd = sfd, .events = linux.POLL.IN, .revents = 0 },
        .{ .fd = if (server) |s| s.listen_fd else -1, .events = linux.POLL.IN, .revents = 0 },
    };

    while (true) {
        const prc = linux.poll(&pfd, pfd.len, 5000);
        if (linux.errno(prc) == .SUCCESS and prc > 0 and (pfd[0].revents & linux.POLL.IN) != 0) {
            var si: linux.signalfd_siginfo = undefined;
            _ = linux.read(sfd, std.mem.asBytes(&si).ptr, @sizeOf(linux.signalfd_siginfo));
            logMsg("signal {d} received; detaching and reverting to EEVDF", .{si.signo});
            break;
        }
        if (server) |*s| s.pump();

        // Check if kernel ejected j313_sched (watchdog, SysRq-S, or scx_bpf_error).
        var zero: u32 = 0;
        var es: abi.ExitState = .{};
        if (abi.bpfMapLookup(exit_fd, &zero, &es) and es.kind != 0) {
            const reason = std.mem.sliceTo(&es.reason, 0);
            logMsg("kernel ejected j313_sched: kind={d} cpu={d} code={d} reason={s}", .{
                es.kind, es.exit_cpu, es.exit_code, reason,
            });
            linux.exit_group(1);
        }

        var sbuf: [64]u8 = undefined;
        const st = readSchedExtState(&sbuf);
        if (!std.mem.eql(u8, st, "enabled")) {
            logMsg("sched_ext state is '{s}' (not enabled); exiting cleanly", .{st});
            linux.exit_group(1);
        }

        const now = monoNs();
        if (now >= last_sweep and (now - last_sweep) >= 30_000_000_000) {
            sweepDeadPids(class_fd);
            last_sweep = now;
        }
    }
}
