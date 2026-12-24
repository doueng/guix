//! BPF_F_MMAPABLE focus_map writer for j313_sched.
//!
//! Writes segel's compositor PID, focused Wayland client PID, and vblank
//! deadline into j313-schedd's focus_map via 3 atomic stores (~15 ns) on the
//! 60/120 Hz render thread, watching the daemon's map socket via virke's
//! non-blocking `j313_handoff` module. Degrades to a no-op if j313-schedd is
//! not running and attaches when it starts.
const std = @import("std");
const linux = std.os.linux;
const sys = @import("sys");

pub const page_size: usize = 16384;
pub const focus_flag_animating: u32 = 1 << 0;

/// Matches desktop/build/j313-sched/src/j313_abi.h struct j313_focus byte-for-byte.
pub const FocusMap = extern struct {
    seq: u32 = 0,
    compositor_tgid: u32 = 0,
    focused_tgid: u32 = 0,
    focused_aux_tgid: u32 = 0,
    frame_start_ns: u64 = 0,
    next_vblank_ns: u64 = 0,
    refresh_mhz: u32 = 60000,
    flags: u32 = 0,
    reserved: [6]u32 = @splat(0),

    pub fn publish(self: *volatile FocusMap, next: FocusMap) void {
        std.debug.assert(next.next_vblank_ns >= next.frame_start_ns);
        std.debug.assert(next.refresh_mhz > 0);
        const s = @atomicLoad(u32, @as(*const u32, @ptrCast(@volatileCast(&self.seq))), .monotonic);
        const odd = s +% 1;
        @atomicStore(u32, @as(*u32, @ptrCast(@volatileCast(&self.seq))), odd, .release);
        self.compositor_tgid = next.compositor_tgid;
        self.focused_tgid = next.focused_tgid;
        self.focused_aux_tgid = next.focused_aux_tgid;
        self.frame_start_ns = next.frame_start_ns;
        self.next_vblank_ns = next.next_vblank_ns;
        self.refresh_mhz = next.refresh_mhz;
        self.flags = next.flags;
        const even = s +% 2;
        std.debug.assert(((odd ^ even) & 1) == 1);
        @atomicStore(u32, @as(*u32, @ptrCast(@volatileCast(&self.seq))), even, .release);
    }
};

comptime {
    if (@sizeOf(FocusMap) != 64) @compileError("FocusMap ABI mismatch: expected 64 bytes");
    if (@offsetOf(FocusMap, "frame_start_ns") != 16) @compileError("FocusMap.frame_start_ns offset mismatch");
    if (@offsetOf(FocusMap, "next_vblank_ns") != 24) @compileError("FocusMap.next_vblank_ns offset mismatch");
}

const handoff = @import("j313_handoff");
const runtime_ctx = @import("runtime_ctx");

fn monoNs() u64 {
    var ts: linux.timespec = undefined;
    _ = linux.clock_gettime(.MONOTONIC, &ts);
    return @as(u64, @intCast(ts.sec)) * 1_000_000_000 + @as(u64, @intCast(ts.nsec));
}

/// Which of Chromium's processes a cmdline names. A zygote rewrites its forks'
/// argv as one space-joined string, so both separators split it.
const Role = enum { gpu, gpu_zygote, other_chromium, unrelated };

fn roleOf(cmdline: []const u8) Role {
    var chromium = false;
    var zygote = false;
    var unsandboxed = false;
    var it = std.mem.tokenizeAny(u8, cmdline, " \x00");
    while (it.next()) |arg| {
        if (std.mem.eql(u8, arg, "--type=gpu-process")) return .gpu;
        if (std.mem.startsWith(u8, arg, "--type=")) chromium = true;
        if (std.mem.eql(u8, arg, "--type=zygote")) zygote = true;
        if (std.mem.eql(u8, arg, "--no-zygote-sandbox")) unsandboxed = true;
    }
    if (zygote and unsandboxed) return .gpu_zygote;
    return if (chromium) .other_chromium else .unrelated;
}

/// The process beside a focused client that draws for it.
///
/// Only Chromium (Chrome, Electron) has one the compositor can name: its
/// browser process holds the Wayland connection while its GPU process
/// rasterizes and composites. The rest have none, and publish 0:
///   - A single-process client is its own renderer. So is an SGTG v2 producer:
///     its slab binds to a window only when the pid that attached it is the
///     Wayland client's (sgtg2_pool.surfaceKey), so Kaj's panes are Kaj's pid,
///     and the program inside a pane is known to Kaj alone.
///   - Chrome's active-tab renderer: no protocol says which of the renderers
///     it is, and boosting a background tab's would be worse than none.
pub const Helper = union(enum) {
    none,
    /// A Chromium client whose GPU process is not up (yet, or after a crash).
    starting,
    pid: u32,

    fn tgid(self: Helper) u32 {
        return switch (self) {
            .pid => |p| p,
            .none, .starting => 0,
        };
    }

    /// Looks for CLIENT's helper under PROC. The GPU process is the browser's
    /// child, or its unsandboxed zygote's; the sandboxed zygote, parent of
    /// every tab's renderer, is not descended into.
    fn find(proc: []const u8, client: u32) Helper {
        if (client == 0) return .none;
        const own = Children.scan(proc, client);
        if (own.gpu != 0) return .{ .pid = own.gpu };
        if (own.gpu_zygote != 0) {
            const forked = Children.scan(proc, own.gpu_zygote);
            if (forked.gpu != 0) return .{ .pid = forked.gpu };
        }
        return if (own.chromium) .starting else .none;
    }

    /// A pid that exited or was reused fails its own cmdline.
    fn alive(self: Helper, proc: []const u8) bool {
        return switch (self) {
            .pid => |p| roleAt(proc, p) == .gpu,
            .none, .starting => false,
        };
    }
};

/// The Chromium processes among one process's children, 0 for none.
const Children = struct {
    gpu: u32 = 0,
    gpu_zygote: u32 = 0,
    chromium: bool = false,

    /// The kernel lists children under the thread that forked them, and Chrome
    /// forks from a launcher thread too, so every thread is asked.
    fn scan(proc: []const u8, parent: u32) Children {
        var found: Children = .{};
        var path_buf: [path_max]u8 = undefined;
        const dir = std.fmt.bufPrintSentinel(&path_buf, "{s}/{d}/task", .{ proc, parent }, 0) catch return found;
        const rc = linux.open(dir, .{ .ACCMODE = .RDONLY, .DIRECTORY = true, .CLOEXEC = true }, 0);
        if (linux.errno(rc) != .SUCCESS) return found;
        const dfd: i32 = @intCast(rc);
        defer _ = linux.close(dfd);
        var buf: [4096]u8 align(8) = undefined;
        while (true) {
            const n = linux.getdents64(dfd, &buf, buf.len);
            if (linux.errno(n) != .SUCCESS or n == 0) return found;
            var off: usize = 0;
            while (off < n) {
                const d: *const linux.dirent64 = @ptrCast(@alignCast(&buf[off]));
                const name = std.mem.sliceTo(@as([*:0]const u8, @ptrCast(&buf[off + @offsetOf(linux.dirent64, "name")])), 0);
                off += d.reclen;
                const tid = std.fmt.parseInt(u32, name, 10) catch continue;
                var kids_buf: [2048]u8 = undefined;
                const kids = readProc(&kids_buf, "{s}/{d}/task/{d}/children", .{ proc, parent, tid });
                var it = std.mem.tokenizeScalar(u8, kids, ' ');
                while (it.next()) |kid| {
                    const pid = std.fmt.parseInt(u32, kid, 10) catch continue;
                    switch (roleAt(proc, pid)) {
                        .gpu => {
                            found.gpu = pid;
                            return found;
                        },
                        .gpu_zygote => {
                            found.gpu_zygote = pid;
                            found.chromium = true;
                        },
                        .other_chromium => found.chromium = true,
                        .unrelated => {},
                    }
                }
            }
        }
    }
};

const path_max = 256;

/// Chromium's --type comes within the first arguments, so a prefix will do.
fn roleAt(proc: []const u8, pid: u32) Role {
    var buf: [1024]u8 = undefined;
    return roleOf(readProc(&buf, "{s}/{d}/cmdline", .{ proc, pid }));
}

fn readProc(buf: []u8, comptime fmt: []const u8, args: anytype) []const u8 {
    var path_buf: [path_max]u8 = undefined;
    const path = std.fmt.bufPrintSentinel(&path_buf, fmt, args, 0) catch return "";
    const rc = linux.open(path, .{ .ACCMODE = .RDONLY, .CLOEXEC = true }, 0);
    if (linux.errno(rc) != .SUCCESS) return "";
    defer _ = linux.close(@intCast(rc));
    const n = linux.read(@intCast(rc), buf.ptr, buf.len);
    return if (linux.errno(n) == .SUCCESS) buf[0..n] else "";
}

pub const SchedFocus = struct {
    /// focus_map's fd, handed over by j313-schedd's map socket. The daemon's
    /// connection closing is how a respawn shows, so no pin path or inode is
    /// compared (a re-pinned map can reuse the old inode number).
    /// Non-blocking (`wait_ms = 0`): never stall the 120 Hz render thread.
    maps: handoff.Client = .{ .want = handoff.Slot.focus_map.bit(), .wait_ms = 0 },
    ptr: ?*volatile FocusMap = null,
    compositor_tgid: u32 = 0,
    focused_tgid: u32 = 0,
    focused_aux_tgid: u32 = 0,
    helper: Helper = .none,
    helper_checked_ns: u64 = 0,
    proc: []const u8 = "/proc",
    last_refresh_mhz: u32 = 60000,
    last_flags: u32 = 0,
    /// Headless, sim and SEGEL_DRM_CARD segels (tests) leave the live scheduler's focus_map alone.
    disabled: bool = false,

    /// segel's writer for the running j313-schedd, disabled when its socket's
    /// path cannot be resolved.
    pub fn live() SchedFocus {
        var self: SchedFocus = .{};
        if (handoff.Client.initCtx(runtime_ctx.Ctx.fromEnv(), handoff.Slot.focus_map.bit())) |client| {
            self.maps = client;
        } else |_| {
            self.disabled = true;
        }
        return self;
    }

    /// Drive a pending non-blocking handshake or disconnect wakeup from epoll,
    /// republishing the current focus if a new generation just attached.
    pub fn poll(self: *SchedFocus) void {
        if (self.disabled) return;
        const had_ptr = self.ptr != null;
        const now = monoNs();
        self.ensureMapped(now);
        if (!had_ptr and self.ptr != null) self.publishCurrent(now);
    }

    /// Advances the non-blocking handoff client; steady-state epoll wakeups
    /// call poll() only when the socket becomes readable/closed.
    fn ensureMapped(self: *SchedFocus, now_ns: u64) void {
        if (self.disabled) return;
        if (self.compositor_tgid == 0) {
            const p = linux.getpid();
            if (p > 0) self.compositor_tgid = @intCast(p);
        }
        switch (self.maps.refresh(now_ns)) {
            .none => {},
            .lost => self.unmap(),
            // A run's fds replace whatever was mapped. Callers publish right after
            // this, which republishes the whole focus state (compositor, focused
            // and aux tgids) into the new run's zeroed map.
            .attached, .new_generation => {
                self.unmap();
                const prot: u32 = 0x1 | 0x2; // PROT_READ | PROT_WRITE
                const mrc = linux.mmap(null, page_size, @bitCast(prot), .{ .TYPE = .SHARED }, self.maps.mapFd(.focus_map), 0);
                // Not mappable: drop the fds and try again after a probe interval.
                if (linux.errno(mrc) != .SUCCESS) return self.maps.reset();
                self.ptr = @ptrFromInt(mrc);
            },
        }
    }

    fn publishCurrent(self: *SchedFocus, now: u64) void {
        const ptr = self.ptr orelse return;
        const eff_refresh = @max(self.last_refresh_mhz, 60000);
        const period_ns: u64 = 1_000_000_000_000 / @as(u64, eff_refresh);
        ptr.publish(.{
            .compositor_tgid = self.compositor_tgid,
            .focused_tgid = self.focused_tgid,
            .focused_aux_tgid = self.focused_aux_tgid,
            .frame_start_ns = now,
            .next_vblank_ns = now + period_ns,
            .refresh_mhz = eff_refresh,
            .flags = self.last_flags,
        });
    }

    /// How long a crashed GPU process, or one that started after its browser
    /// took the focus, goes unnoticed.
    const helper_recheck_ns: u64 = 1_000_000_000;

    /// Publish CLIENT (0: nobody) as the focused process, with its helper.
    /// Cheap when nothing changed: every event-loop turn and frame calls it.
    pub fn follow(self: *SchedFocus, client: u32) void {
        self.followAt(client, monoNs());
    }

    fn followAt(self: *SchedFocus, client: u32, now: u64) void {
        if (self.disabled) return;
        const moved = client != self.focused_tgid;
        if (moved) {
            self.helper = Helper.find(self.proc, client);
            self.helper_checked_ns = now;
        } else if (self.helper != .none and now -| self.helper_checked_ns >= helper_recheck_ns) {
            self.helper_checked_ns = now;
            if (!self.helper.alive(self.proc)) self.helper = Helper.find(self.proc, client);
        }
        const aux = self.helper.tgid();
        if (moved or aux != self.focused_aux_tgid) {
            self.setFocusAt(client, aux, now);
        } else if (self.maps.fd() >= 0) {
            self.poll();
        }
    }

    fn setFocusAt(self: *SchedFocus, tgid: u32, aux_tgid: u32, now: u64) void {
        self.focused_tgid = tgid;
        self.focused_aux_tgid = aux_tgid;
        self.ensureMapped(now);
        const ptr = self.ptr orelse return;
        const period_ns: u64 = 1_000_000_000_000 / @as(u64, @max(self.last_refresh_mhz, 60000));
        ptr.publish(.{
            .compositor_tgid = self.compositor_tgid,
            .focused_tgid = tgid,
            .focused_aux_tgid = aux_tgid,
            .frame_start_ns = now,
            .next_vblank_ns = now + period_ns,
            .refresh_mhz = self.last_refresh_mhz,
            .flags = self.last_flags,
        });
    }

    pub fn publishFrame(self: *SchedFocus, refresh_mhz: u32, animating: bool) void {
        self.publishFrameAt(refresh_mhz, animating, monoNs());
    }

    fn publishFrameAt(self: *SchedFocus, refresh_mhz: u32, animating: bool, now: u64) void {
        const eff_refresh = if (refresh_mhz >= 30000) refresh_mhz else 60000;
        const flags: u32 = if (animating) focus_flag_animating else 0;
        self.last_refresh_mhz = eff_refresh;
        self.last_flags = flags;
        self.ensureMapped(now);
        const ptr = self.ptr orelse return;
        const period_ns: u64 = 1_000_000_000_000 / @as(u64, eff_refresh);
        ptr.publish(.{
            .compositor_tgid = self.compositor_tgid,
            .focused_tgid = self.focused_tgid,
            .focused_aux_tgid = self.focused_aux_tgid,
            .frame_start_ns = now,
            .next_vblank_ns = now + period_ns,
            .refresh_mhz = eff_refresh,
            .flags = flags,
        });
    }

    pub fn deinit(self: *SchedFocus) void {
        self.unmap();
        self.maps.reset();
    }

    fn unmap(self: *SchedFocus) void {
        if (self.ptr) |p| {
            _ = linux.munmap(@ptrCast(@volatileCast(p)), page_size);
            self.ptr = null;
        }
    }
};

test "FocusMap ABI layout and seqlock publish" {
    const t = std.testing;
    var page: FocusMap = .{};
    const vpage: *volatile FocusMap = &page;
    vpage.publish(.{
        .compositor_tgid = 42,
        .focused_tgid = 999,
        .focused_aux_tgid = 0,
        .frame_start_ns = 10_000_000,
        .next_vblank_ns = 26_666_666,
        .refresh_mhz = 60000,
        .flags = focus_flag_animating,
    });
    try t.expectEqual(@as(u32, 2), page.seq);
    try t.expectEqual(@as(u32, 42), page.compositor_tgid);
    try t.expectEqual(@as(u32, 999), page.focused_tgid);
    try t.expectEqual(@as(u64, 26_666_666), page.next_vblank_ns);
    try t.expectEqual(focus_flag_animating, page.flags);

    // SchedFocus must never stall the render thread with a blocking wait_ms.
    const sf_default: SchedFocus = .{};
    try t.expectEqual(@as(i32, 0), sf_default.maps.wait_ms);
}

// Promise: the published aux is the focused client's own GPU process, whatever
// starts, crashes and takes the focus: right at once when the focus moves, within
// helper_recheck_ns when the process changes under it, and never another
// client's. The oracle is the generated process table, written as a /proc tree.
test "focused_aux_tgid follows the focused client's GPU process (seeded process tables)" {
    const t = std.testing;
    const Client = struct {
        const Shape = enum { plain, gpu_is_child, gpu_from_zygote };
        shape: Shape,
        pid: u32,
        threads: u32,
        fork_thread: u32,
        gpu: u32 = 0,

        fn kin(self: @This()) u32 {
            return self.pid + 10;
        }
        fn sandboxed(self: @This()) u32 {
            return self.pid + 11;
        }
        fn renderer(self: @This()) u32 {
            return self.pid + 12;
        }
    };
    const Table = struct {
        dir: std.Io.Dir,
        spaces: bool,

        fn put(self: @This(), comptime fmt: []const u8, args: anytype, data: []const u8) !void {
            var b: [128]u8 = undefined;
            const path = try std.fmt.bufPrint(&b, fmt, args);
            try self.dir.createDirPath(t.io, std.fs.path.dirname(path).?);
            try self.dir.writeFile(t.io, .{ .sub_path = path, .data = data });
        }
        /// PID with ARGV, and KIDS under its thread THREAD of THREADS.
        fn process(self: @This(), pid: u32, argv: []const u8, threads: u32, thread: u32, kids: []const u32) !void {
            var b: [128]u8 = undefined;
            const joined = b[0..argv.len];
            @memcpy(joined, argv);
            if (!self.spaces) std.mem.replaceScalar(u8, joined, ' ', 0);
            try self.put("{d}/cmdline", .{pid}, joined);
            for (0..threads) |i| {
                var kb: [128]u8 = undefined;
                var len: usize = 0;
                if (i == thread) for (kids) |k| {
                    if (k != 0) len += (try std.fmt.bufPrint(kb[len..], "{d} ", .{k})).len;
                };
                try self.put("{d}/task/{d}/children", .{ pid, pid + i }, kb[0..len]);
            }
        }
        fn write(self: @This(), c: Client) !void {
            switch (c.shape) {
                .plain => {
                    try self.process(c.pid, "foot", c.threads, c.fork_thread, &.{ c.kin(), c.sandboxed() });
                    try self.process(c.kin(), "grep type=gpu-process", 1, 0, &.{});
                    try self.process(c.sandboxed(), "x --type=gpu-processes", 1, 0, &.{});
                },
                .gpu_is_child => {
                    try self.process(c.pid, "chrome --no-zygote", c.threads, c.fork_thread, &.{ c.kin(), c.gpu });
                    try self.process(c.kin(), "chrome --type=utility", 1, 0, &.{});
                },
                .gpu_from_zygote => {
                    try self.process(c.pid, "chrome", c.threads, c.fork_thread, &.{ c.kin(), c.sandboxed() });
                    try self.process(c.kin(), "chrome --type=zygote --no-zygote-sandbox", 1, 0, &.{c.gpu});
                    try self.process(c.sandboxed(), "chrome --type=zygote", 1, 0, &.{c.renderer()});
                    try self.process(c.renderer(), "chrome --type=renderer", 1, 0, &.{});
                },
            }
            if (c.gpu != 0) try self.process(c.gpu, "/app/extra/chrome --type=gpu-process --ozone-platform=wayland", 1, 0, &.{});
        }
        fn kill(self: @This(), pid: u32) !void {
            var b: [16]u8 = undefined;
            try self.dir.deleteTree(t.io, try std.fmt.bufPrint(&b, "{d}", .{pid}));
        }
    };
    const Reach = enum { gpu_is_child, gpu_from_zygote, other_thread, crash_noticed, start_noticed, cleared_on_move };
    var reach: std.EnumArray(Reach, usize) = .initFill(0);
    const only: ?u64 = if (sys.getenv("SEGEL_AUX_SEED")) |s| try std.fmt.parseInt(u64, s, 10) else null;
    var seed: u64 = only orelse 0;
    const end = if (only) |s| s + 1 else 64;
    while (seed < end) : (seed += 1) {
        errdefer std.debug.print("failing case: SEGEL_AUX_SEED={d}\n", .{seed});
        var prng = std.Random.DefaultPrng.init(seed);
        const r = prng.random();
        var tmp = t.tmpDir(.{});
        defer tmp.cleanup();
        var proc_buf: [96]u8 = undefined;
        const table: Table = .{ .dir = tmp.dir, .spaces = r.boolean() };

        var clients: [4]Client = undefined;
        const n_clients = r.intRangeAtMost(usize, 1, clients.len);
        for (clients[0..n_clients], 1..) |*c, i| {
            const threads = r.intRangeAtMost(u32, 1, 4);
            c.* = .{ .shape = r.enumValue(Client.Shape), .pid = @intCast(i * 100), .threads = threads, .fork_thread = r.uintLessThan(u32, threads) };
            try table.write(c.*);
        }

        var sf: SchedFocus = .{ .proc = try std.fmt.bufPrint(&proc_buf, ".zig-cache/tmp/{s}", .{tmp.sub_path}) };
        var sock_buf: [128:0]u8 = @splat(0);
        sf.maps.path = try std.fmt.bufPrintSentinel(&sock_buf, "{s}/no-daemon", .{sf.proc}, 0);
        defer sf.deinit();

        // Swarm: per-seed weights over {GPU starts, GPU exits, focus moves, time passes}.
        var w: [4]u32 = undefined;
        for (&w) |*x| x.* = r.uintLessThan(u32, 6);
        w[2] += 1;
        var focus: ?usize = null;
        var now: u64 = 1_000_000_000;
        var truth_since: u64 = now;
        var next_gpu: u32 = 1000;
        for (0..([_]usize{ 4, 20, 80 })[r.uintLessThan(usize, 3)]) |_| {
            const before = sf.focused_aux_tgid;
            var moved = false;
            const c = &clients[r.uintLessThan(usize, n_clients)];
            const is_focused = if (focus) |f| c == &clients[f] else false;
            switch (r.weightedIndex(u32, &w)) {
                0 => if (c.shape != .plain and c.gpu == 0) {
                    c.gpu = next_gpu;
                    next_gpu += 1;
                    try table.write(c.*);
                    if (is_focused) truth_since = now;
                },
                1 => if (c.gpu != 0) {
                    try table.kill(c.gpu);
                    c.gpu = 0;
                    try table.write(c.*);
                    if (is_focused) truth_since = now;
                },
                2 => {
                    const to: ?usize = if (r.uintLessThan(u32, 5) == 0) null else r.uintLessThan(usize, n_clients);
                    moved = to != focus;
                    focus = to;
                },
                else => now += ([_]u64{ 1, 16_666_666, 999_999_999, 1_000_000_000, 60_000_000_000 })[r.uintLessThan(usize, 5)],
            }
            sf.followAt(if (focus) |f| clients[f].pid else 0, now);

            const aux = sf.focused_aux_tgid;
            const truth = if (focus) |f| clients[f].gpu else 0;
            try t.expectEqual(if (focus) |f| clients[f].pid else 0, sf.focused_tgid);
            if (moved or now - truth_since >= 1_000_000_000) {
                try t.expectEqual(truth, aux);
            } else if (aux != truth) {
                try t.expectEqual(before, aux);
            }
            if (moved and before != 0 and aux == 0) reach.getPtr(.cleared_on_move).* += 1;
            if (!moved and before != 0 and aux == 0) reach.getPtr(.crash_noticed).* += 1;
            if (!moved and before == 0 and aux != 0) reach.getPtr(.start_noticed).* += 1;
            if (aux != 0) {
                const f = clients[focus.?];
                reach.getPtr(if (f.shape == .gpu_is_child) .gpu_is_child else .gpu_from_zygote).* += 1;
                if (f.fork_thread != 0) reach.getPtr(.other_thread).* += 1;
            }
        }
    }
    if (only != null) return;
    var it = reach.iterator();
    while (it.next()) |e| {
        errdefer std.debug.print("never reached: {s}\n", .{@tagName(e.key)});
        try t.expect(e.value.* > 0);
    }
}

// Map-following DST against a real handoff socket and real files.
// Promise: whatever page segel writes is the live j313-schedd run's focus_map
// (never a dead run's, even when the new run's map reuses the old inode); a
// tick after attaching leaves that map holding segel's whole focus state; a
// daemon exit unmaps at the next tick; a live daemon is reattached within one
// probe interval.
test "focus_map writes follow j313-schedd respawns and republish the focus (seeded DST on a real handoff socket)" {
    const t = std.testing;
    const marker_off: u64 = 8192;
    const Fake = struct {
        const Self = @This();
        dir: [96:0]u8 = @splat(0),
        sock: [128:0]u8 = @splat(0),
        paths: [handoff.slot_count][128:0]u8 = @splat(@splat(0)),
        fds: [handoff.slot_count]i32 = @splat(-1),
        server: ?handoff.Server = null,
        generation: u64 = 0,

        fn init(self: *Self, tag: []const u8, seed: u64) !void {
            const d = try std.fmt.bufPrintSentinel(&self.dir, "/tmp/{s}-{d}-{d}", .{ tag, linux.getpid(), seed }, 0);
            _ = linux.mkdir(d, 0o700);
            _ = try std.fmt.bufPrintSentinel(&self.sock, "{s}/maps.sock", .{d}, 0);
            for (&self.paths, 0..) |*p, i| _ = try std.fmt.bufPrintSentinel(p, "{s}/map{d}", .{ d, i }, 0);
        }
        fn up(self: *const Self) bool {
            return self.server != null;
        }
        fn ino(path: [*:0]const u8) ?u64 {
            var st: linux.Statx = undefined;
            if (!handoff.ok(linux.statx(linux.AT.FDCWD, path, 0, .{ .INO = true }, &st))) return null;
            return st.ino;
        }
        fn startFresh(self: *Self) void {
            for (&self.paths) |*p| {
                _ = linux.unlink(p);
                const rc = linux.open(p, .{ .ACCMODE = .RDWR, .CREAT = true, .EXCL = true, .CLOEXEC = true }, 0o600);
                if (!handoff.ok(rc)) @panic("create stand-in map");
                _ = linux.ftruncate(@intCast(rc), page_size);
                handoff.closeFd(@intCast(rc));
            }
            self.launch();
        }
        fn startSameIdentity(self: *Self) void {
            if (ino(&self.paths[0]) == null) return self.startFresh();
            self.launch();
        }
        fn launch(self: *Self) void {
            self.generation += 1;
            for (&self.paths, &self.fds) |*p, *f| {
                const rc = linux.open(p, .{ .ACCMODE = .RDWR, .CLOEXEC = true }, 0);
                if (!handoff.ok(rc)) @panic("open stand-in map");
                f.* = @intCast(rc);
                const g = self.generation;
                _ = linux.pwrite(f.*, std.mem.asBytes(&g), 8, marker_off);
            }
            self.server = .{
                .generation = self.generation,
                .fds = self.fds,
                .user_uid = linux.getuid(),
                .user_grant = handoff.all_slots,
                .path = &self.sock,
            };
            self.server.?.start() catch @panic("fake daemon listen");
        }
        fn stop(self: *Self, crash: bool) void {
            if (self.server) |*s| {
                if (crash) {
                    for (&s.conns) |c| handoff.closeFd(c);
                    handoff.closeFd(s.listen_fd);
                } else s.stop();
            }
            self.server = null;
            for (&self.fds) |*f| {
                handoff.closeFd(f.*);
                f.* = -1;
            }
        }
        fn pump(self: *Self) void {
            if (self.server) |*s| s.pump();
        }
        fn liveFd(self: *const Self, slot: handoff.Slot) i32 {
            return self.fds[@intFromEnum(slot)];
        }
        fn deinit(self: *Self) void {
            self.stop(false);
            for (&self.paths) |*p| _ = linux.unlink(p);
            _ = linux.unlink(&self.sock);
            _ = linux.rmdir(&self.dir);
        }
    };
    const pid: u32 = @intCast(linux.getpid());
    var reach_respawn_followed: usize = 0;
    var reach_same_identity_followed: usize = 0;
    var reach_exit_unmapped: usize = 0;
    var seed: u64 = 0;
    while (seed < 64) : (seed += 1) {
        var prng = std.Random.DefaultPrng.init(seed);
        errdefer std.debug.print("failing seed {d}\n", .{seed});
        const r = prng.random();
        var d: Fake = .{};
        try d.init("segel-sched-focus", seed);
        defer d.deinit();
        if (r.boolean()) d.startFresh();
        var sf = SchedFocus{};
        sf.maps.path = &d.sock;
        sf.maps.wait_ms = 0;
        defer sf.deinit();
        // Swarm: per-seed weights over {fresh respawn, same-identity respawn, exit, pump, advance,
        // setFocus tick, publishFrame tick}.
        var w: [7]u32 = undefined;
        for (&w) |*x| x.* = r.uintLessThan(u32, 6);
        w[3] += 1;
        w[6] += 1;
        const steps = ([_]u32{ 4, 40, 300 })[r.uintLessThan(usize, 3)];
        var now: u64 = 1_000_000_000;
        var mapped_gen: u64 = 0;
        var restarted_since: enum { no, fresh, same } = .no;
        var step: u32 = 0;
        while (step < steps) : (step += 1) {
            var pick = r.uintLessThan(u32, blk: {
                var s: u32 = 0;
                for (w) |x| s += x;
                break :blk s;
            });
            var op: usize = 0;
            while (pick >= w[op]) : (op += 1) pick -= w[op];
            switch (op) {
                0, 1 => {
                    d.stop(r.boolean());
                    if (op == 1) d.startSameIdentity() else d.startFresh();
                    restarted_since = if (op == 1) .same else .fresh;
                },
                2 => d.stop(r.boolean()),
                3 => d.pump(),
                4 => now += ([_]u64{ 0, 16_666_666, 1_000_000_000, 4_999_999_999, 5_000_000_000, 10_000_000_000 })[r.uintLessThan(usize, 6)],
                else => {
                    const was_mapped = sf.ptr != null;
                    if (op == 5)
                        sf.setFocusAt(r.uintLessThan(u32, 1 << 22), r.uintLessThan(u32, 3), now)
                    else
                        sf.publishFrameAt(([_]u32{ 0, 60000, 120000 })[r.uintLessThan(usize, 3)], r.boolean(), now);
                    if (sf.ptr) |p| {
                        // Safety: the mapped page is the live run's focus_map.
                        try t.expect(d.up());
                        try t.expectEqual(d.generation, sf.maps.generation);
                        const page: [*]const volatile u8 = @ptrCast(p);
                        var g: u64 = 0;
                        for (std.mem.asBytes(&g), 0..) |*b, i| b.* = page[marker_off + i];
                        try t.expectEqual(d.generation, g);
                        // Republish: the live map holds the whole focus state.
                        var bytes: [@sizeOf(FocusMap)]u8 = undefined;
                        try t.expectEqual(bytes.len, linux.pread(d.liveFd(.focus_map), &bytes, bytes.len, 0));
                        const live = std.mem.bytesToValue(FocusMap, &bytes);
                        try t.expect(live.seq != 0 and live.seq % 2 == 0);
                        try t.expectEqual(pid, live.compositor_tgid);
                        try t.expectEqual(sf.focused_tgid, live.focused_tgid);
                        try t.expectEqual(sf.focused_aux_tgid, live.focused_aux_tgid);
                        try t.expectEqual(sf.last_refresh_mhz, live.refresh_mhz);
                        try t.expectEqual(sf.last_flags, live.flags);
                        if (sf.maps.generation != mapped_gen) {
                            switch (restarted_since) {
                                .fresh => reach_respawn_followed += 1,
                                .same => reach_same_identity_followed += 1,
                                .no => {},
                            }
                            restarted_since = .no;
                            mapped_gen = sf.maps.generation;
                        }
                    } else {
                        for (sf.maps.fds) |f| try t.expectEqual(@as(i32, -1), f);
                        if (was_mapped) reach_exit_unmapped += 1;
                        // Bounded latency: a live daemon is retried within one probe.
                        const c = &sf.maps;
                        if (d.up()) try t.expect(c.pending or (c.last_probe_ns != null and now - c.last_probe_ns.? < c.probe_ns));
                    }
                },
            }
        }
    }
    // Reach: respawns of both kinds were followed, exits unmapped.
    try t.expect(reach_respawn_followed > 0);
    try t.expect(reach_same_identity_followed > 0);
    try t.expect(reach_exit_unmapped > 0);
}
