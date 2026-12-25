//! kaj — Zig/Malm Session Multiplexer Daemon & CLI (`kaj server`, `kaj ctl`, `kaj status`).
//!
//! Pure-Zig zero-libc static musl binary replacing closed-source Rex + brygga hub
//! + brygga-panes with a single MIT-licensed daemon:
//!   - POSIX PTY + Z3-verified Malm VT500/UTF-8 engine (`vt.malm`)
//!   - Pure-Zig Wayland `dev.engstrand.KajPane` xdg_toplevel windows + US evdev input
//!   - Direct SGTG v2 triple-buffered sealed-memfd slabs + `segel` atomic tab reconciliation
//!   - SO_PEERCRED uid-verified local Unix control socket (`$XDG_RUNTIME_DIR/kaj/kaj.sock`)
//!   - Reboot-safe atomic checkpoint/restore (`~/.local/state/kaj/checkpoint.edn`) + `kaj-save`
//!   - Binary cell-grid delta streaming & interactive input for `varv.web` phone PWA
const std = @import("std");
const linux = std.os.linux;
const sys = @import("sys");
const sgtg2 = @import("sgtg2");
const limits = @import("limits");
const tabs = @import("tabs_malm");
const vt_pane = @import("vt_pane.zig");
const respawn = @import("respawn.zig");
const checkpoint = @import("checkpoint.zig");
const hints = @import("hints.zig");
const phone = @import("phone.zig");
const pty = @import("pty.zig");
const ctl_args = @import("ctl_args.zig");
const wayland = @import("wayland.zig");
const segel_ipc = @import("segel_ipc.zig");
const osc7577 = @import("osc7577.zig");
const profile = @import("profile.zig");
const reload = @import("reload.zig");
const lifecycle = @import("lifecycle_core_malm");
const edit_scrollback = @import("edit_scrollback.zig");

var stop_requested = std.atomic.Value(bool).init(false);

fn handleSignal(_: linux.SIG) callconv(.c) void {
    stop_requested.store(true, .release);
}

fn runtimeDir(buf: *[256]u8) []const u8 {
    const xdg = sys.getenv("XDG_RUNTIME_DIR") orelse "/tmp";
    var sfx: [24]u8 = undefined;
    return std.fmt.bufPrint(buf, "{s}/kaj{s}", .{ xdg, profile.dirSuffix(&sfx, profile.name()) }) catch "/tmp/kaj";
}

fn resolveSocketPath(rdir: []const u8, buf: *[300]u8) ![]const u8 {
    if (sys.getenv("KAJ_SOCKET")) |ks| {
        if (ks.len > 0) {
            if (ks.len >= buf.len) return error.PathTooLong;
            @memcpy(buf[0..ks.len], ks);
            return buf[0..ks.len];
        }
    }
    return std.fmt.bufPrint(buf, "{s}/kaj.sock", .{rdir}) catch return error.PathTooLong;
}

fn stateDir(buf: *[256]u8) []const u8 {
    const home = sys.getenv("HOME") orelse "/tmp";
    var sfx: [24]u8 = undefined;
    return std.fmt.bufPrint(buf, "{s}/.local/state/kaj{s}", .{ home, profile.dirSuffix(&sfx, profile.name()) }) catch "/tmp/kaj-state";
}

fn nowMs() i64 {
    return @intCast(@divTrunc(sys.nanoTimestamp(), 1_000_000));
}

/// When this process started, in epoch ms. Read from the kernel because an exec-reload
/// keeps the process but none of its memory.
fn processStartMs() i64 {
    var buf: [1024]u8 = undefined;
    const stat = checkpoint.readFileToBuf("/proc/self/stat", &buf) orelse return 0;
    // The command name may hold spaces and parentheses; the fields after it cannot.
    const name_end = std.mem.lastIndexOfScalar(u8, stat, ')') orelse return 0;
    var fields = std.mem.tokenizeScalar(u8, stat[name_end + 1 ..], ' ');
    for (3..22) |_| _ = fields.next();
    const ticks = std.fmt.parseInt(i64, fields.next() orelse return 0, 10) catch return 0;
    var boot: linux.timespec = undefined;
    if (linux.clock_gettime(.BOOTTIME, &boot) != 0) return 0;
    const boot_ms = @as(i64, boot.sec) * 1000 + @divTrunc(@as(i64, boot.nsec), 1_000_000);
    // /proc counts in USER_HZ, which Linux fixes at 100.
    return nowMs() - (boot_ms - ticks * 10);
}

const writeJsonEscaped = checkpoint.writeJsonEscaped;

const SCM_RIGHTS: i32 = 1;
/// Resent reconciles while segel maps a new window: 30 x 100 ms.
const reconcile_retries_max: u8 = 30;
const CmsgHdr = extern struct {
    len: usize,
    level: i32,
    type: i32,
};

fn cmsgAlign(n: usize) usize {
    const a: usize = @sizeOf(usize);
    return (n + a - 1) & ~(a - 1);
}

fn sendBytesWithFd(sock_fd: i32, data: []const u8, pass_fd: i32) isize {
    var iov = [1]std.posix.iovec_const{.{ .base = data.ptr, .len = data.len }};
    var cbuf: [64]u8 align(@alignOf(CmsgHdr)) = @splat(0);
    const hdr_len = cmsgAlign(@sizeOf(CmsgHdr));
    const data_len = @sizeOf(i32);
    const ch: *CmsgHdr = @ptrCast(@alignCast(&cbuf[0]));
    ch.* = .{
        .len = hdr_len + data_len,
        .level = linux.SOL.SOCKET,
        .type = SCM_RIGHTS,
    };
    @memcpy(cbuf[hdr_len .. hdr_len + data_len], std.mem.asBytes(&pass_fd));
    const msg: linux.msghdr_const = .{
        .name = null,
        .namelen = 0,
        .iov = &iov,
        .iovlen = 1,
        .control = &cbuf,
        .controllen = cmsgAlign(hdr_len + data_len),
        .flags = 0,
    };
    return @bitCast(linux.sendmsg(sock_fd, &msg, linux.MSG.NOSIGNAL));
}

const PhoneSub = struct {
    used: bool = false,
    fd: i32 = -1,
    pane_id: u32 = 0,
    client: phone.PhoneClient = .{},
    last_seen_gen: u64 = 0,
    last_slab: ?*const sgtg2.Sgtg2Slab = null,
    last_state: phone.PaneState = .{},
    /// The longest message accepted; a longer paste is split by the sender.
    rx_buf: [4096]u8 = @splat(0),
    rx_len: usize = 0,

    fn close(self: *PhoneSub) void {
        if (self.fd >= 0) _ = linux.close(self.fd);
        self.* = .{};
    }
};

/// A `wait` request held open until its condition holds or its deadline passes, so a
/// script or test blocks on the daemon's own state instead of polling it.
const Waiter = struct {
    used: bool = false,
    fd: i32 = -1,
    deadline_ms: i64 = 0,
    kind: enum { text, wayland, reloads, settled } = .text,
    pane_id: u32 = 0,
    arg: u32 = 0,
    needle: [256]u8 = @splat(0),
    needle_len: usize = 0,

    fn finish(self: *Waiter, reply: []const u8) void {
        _ = linux.write(self.fd, reply.ptr, reply.len);
        _ = linux.close(self.fd);
        self.* = .{};
    }
};

const ctl_rx_cap = 8192;

/// An accepted ctl client with per-client request framing (`rx_buf`/`rx_len`, reading until
/// `\n`) and non-blocking reply draining (`tx_buf`/`tx_off`/`tx_len` over `POLL.OUT`).
/// Buffers are heap-allocated on demand so idle slots stay tiny.
pub const CtlClient = struct {
    fd: i32 = -1,
    deadline_ms: i64 = 0,
    rx_buf: []u8 = &.{},
    rx_len: usize = 0,
    tx_buf: []u8 = &.{},
    tx_off: usize = 0,
    tx_len: usize = 0,

    pub fn hasPendingTx(self: *const CtlClient) bool {
        return self.tx_off < self.tx_len;
    }

    pub fn close(self: *CtlClient, gpa: std.mem.Allocator) void {
        if (self.fd >= 0) _ = linux.close(self.fd);
        if (self.rx_buf.len > 0) gpa.free(self.rx_buf);
        if (self.tx_buf.len > 0) gpa.free(self.tx_buf);
        self.* = .{};
    }

    fn detachFd(self: *CtlClient, gpa: std.mem.Allocator) void {
        self.fd = -1;
        self.close(gpa);
    }
};
const ctl_clients_max = 16;
const ctl_request_ms = 30_000;
/// A program told to hang up may still be saving its state; after this it is killed, so a
/// `window.new --wait` caller always gets its answer.
const hangup_grace_ms = 10_000;
/// With a reload pending they get this long: `kaj reload` gives up on the daemon after 10 s.
const ctl_reload_ms = 5_000;

/// How kaj reaches the desktop: the compositor's socket and segel's. The tests hand
/// in ends of their own, so a property never touches the session it runs in.
pub const Desktop = struct {
    connect_wl: *const fn () ?wayland.WaylandClient = wayland.WaylandClient.connect,
    open_segel: *const fn () segel_ipc.SegelIpc = segel_ipc.SegelIpc.init,
};

pub const Daemon = struct {
    gpa: std.mem.Allocator,
    strip: tabs.TabStrip = .{},
    panes: [limits.panes_max]vt_pane.Pane = @splat(.{}),
    phone_subs: [limits.phone_clients_max]PhoneSub = @splat(.{}),
    waiters: [8]Waiter = @splat(.{}),
    copy: pty.ClipboardWriter = .{},
    ctl_clients: [ctl_clients_max]CtlClient = @splat(.{}),
    next_pane_id: u32 = 1,
    listen_fd: i32 = -1,
    /// Holds the flock on kaj.lock. Open until the process dies, reloads included: the lock is
    /// what keeps a second server off kaj.pid and kaj.sock.
    lock_fd: i32 = -1,
    started_ms: i64 = 0,
    rdir_buf: [256]u8 = @splat(0),
    rdir_len: usize = 0,
    sock_path: [300]u8 = @splat(0),
    pid_path: [300]u8 = @splat(0),
    wl: ?wayland.WaylandClient = null,
    segel: segel_ipc.SegelIpc = .{},
    last_meta_ms: i64 = 0,
    /// When the reconcile `life` holds due goes out (coalesces map/create bursts).
    reconcile_due_ms: i64 = 0,
    reconcile_focus_pane: u32 = 0,
    /// After an exec-reload, the pane that had the keyboard: every window is new, and
    /// segel focuses them as they map, so it gets the keyboard back once all have.
    refocus_pane: u32 = 0,
    /// Passive reconciles resent since the last change because segel had not mapped
    /// every window named yet (a pair pane maps after its first reconcile).
    reconcile_retries: u8 = 0,
    /// Connection, reload and reconcile state, moved only by the transitions
    /// lifecycle_core.malm proves (LifecycleMachine).
    life: lifecycle.Session = .{},
    desktop: Desktop = .{},
    /// Binary the next exec-reload runs; empty means this one (/proc/self/exe).
    reload_target: [512]u8 = @splat(0),
    reload_target_len: usize = 0,
    wl_retry_ms: i64 = 0,

    /// `default_tab`: open a shell when the checkpoint restored no tab.
    fn init(gpa: std.mem.Allocator, default_tab: bool) !Daemon {
        var d: Daemon = .{ .gpa = gpa };
        d.next_pane_id = profile.firstPaneId(profile.name());
        const rdir = runtimeDir(&d.rdir_buf);
        d.rdir_len = rdir.len;
        checkpoint.ensureDir0700(rdir);

        var sdir_buf: [256]u8 = undefined;
        const sdir = stateDir(&sdir_buf);
        checkpoint.ensureDir0700(sdir);
        var vdir_buf: [300]u8 = undefined;
        const vdir = std.fmt.bufPrint(&vdir_buf, "{s}/values", .{sdir}) catch sdir;
        checkpoint.ensureDir0700(vdir);

        d.started_ms = processStartMs();
        d.lock_fd = try claimServer(rdir);

        // Write PID file for kaj-save Shepherd service
        const pid_s = std.fmt.bufPrint(&d.pid_path, "{s}/kaj.pid", .{rdir}) catch return error.PathTooLong;
        var pid_txt: [32]u8 = undefined;
        const pid_line = std.fmt.bufPrint(&pid_txt, "{d}\n", .{linux.getpid()}) catch return error.PathTooLong;
        try checkpoint.writeFileAtomic0600(pid_s, pid_line);

        // Bind SO_PEERCRED-verified Unix control socket (0600)
        const sock_s = try resolveSocketPath(rdir, &d.sock_path);
        var sock_z: [300]u8 = @splat(0);
        @memcpy(sock_z[0..sock_s.len], sock_s);
        _ = linux.unlink(@ptrCast(&sock_z));

        const sfd_rc = linux.socket(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.NONBLOCK | linux.SOCK.CLOEXEC, 0);
        if (@as(isize, @bitCast(sfd_rc)) < 0) return error.SocketFailed;
        const sfd: i32 = @intCast(sfd_rc);
        var addr: linux.sockaddr.un = .{ .family = linux.AF.UNIX, .path = @splat(0) };
        if (sock_s.len >= addr.path.len) {
            _ = linux.close(sfd);
            return error.PathTooLong;
        }
        @memcpy(addr.path[0..sock_s.len], sock_s);
        if (@as(isize, @bitCast(linux.bind(sfd, @ptrCast(&addr), @sizeOf(linux.sockaddr.un)))) < 0) {
            _ = linux.close(sfd);
            return error.BindFailed;
        }
        _ = linux.chmod(@ptrCast(&sock_z), 0o600);
        if (@as(isize, @bitCast(linux.listen(sfd, 32))) < 0) {
            _ = linux.close(sfd);
            return error.ListenFailed;
        }
        d.listen_fd = sfd;

        // Connect to desktop Wayland compositor and segel SGTG v2 / ctl sockets if present
        d.life = lifecycle.session_new(wantsWayland(), 0);
        _ = d.connectDesktop();
        d.segel = segel_ipc.SegelIpc.init();

        // Restore saved tabs from checkpoint.edn if present, otherwise open 1 default shell pane
        const restored = d.restoreFromCheckpoint();
        if (restored == 0 and default_tab) {
            _ = try d.createPane(120, 40, "", &.{}, &.{}, null);
        }
        const focus_on_start = if (sys.getenv("KAJ_FOCUS")) |v| std.mem.eql(u8, v, "1") else false;
        d.publishWindowsAndScheduleReconcile(focus_on_start);
        return d;
    }

    /// On error `state_fd` and every pane fd stay open and inheritable, so the caller can
    /// hand the same state to the build that wrote it.
    fn initFromReload(gpa: std.mem.Allocator, state_fd: i32) !Daemon {
        var d: Daemon = .{ .gpa = gpa };
        const rdir = runtimeDir(&d.rdir_buf);
        d.rdir_len = rdir.len;
        checkpoint.ensureDir0700(rdir);

        var sdir_buf: [256]u8 = undefined;
        const sdir = stateDir(&sdir_buf);
        checkpoint.ensureDir0700(sdir);
        var vdir_buf: [300]u8 = undefined;
        const vdir = std.fmt.bufPrint(&vdir_buf, "{s}/values", .{sdir}) catch sdir;
        checkpoint.ensureDir0700(vdir);

        d.started_ms = processStartMs();
        const pid_s = std.fmt.bufPrint(&d.pid_path, "{s}/kaj.pid", .{rdir}) catch return error.PathTooLong;
        var pid_txt: [32]u8 = undefined;
        const pid_line = std.fmt.bufPrint(&pid_txt, "{d}\n", .{linux.getpid()}) catch return error.PathTooLong;
        try checkpoint.writeFileAtomic0600(pid_s, pid_line);
        _ = try resolveSocketPath(rdir, &d.sock_path);

        const res = try reload.deserializeFromFd(state_fd, gpa, &d.strip, &d.panes, true);
        _ = linux.close(state_fd);
        d.listen_fd = res.listen_fd;
        d.lock_fd = res.lock_fd;
        d.next_pane_id = res.next_pane_id;
        // A tab reconcile is what ends the refocus, and without tabs none is sent.
        d.refocus_pane = if (d.strip.count > 0) res.focused_pane_id else 0;
        d.life = lifecycle.session_new(wantsWayland(), res.generation);
        _ = d.connectDesktop();
        d.segel = segel_ipc.SegelIpc.init();
        d.attachAllPanes();
        d.publishWindowsAndScheduleReconcile(false);
        return d;
    }

    /// Give every live pane a window and hand its slab to segel again: after an
    /// exec-reload, and after segel restarts under panes whose shells kept running.
    fn attachAllPanes(self: *Daemon) void {
        const t_ms = nowMs();
        // Standalone windows map last, so they end up in front and focused, as they were.
        for ([_]bool{ false, true }) |standalone| for (&self.panes) |*p| {
            if (!p.used or p.standalone != standalone or p.closing_by_ms != 0) continue;
            p.wl_surface_id = 0;
            p.full_dirty = true;
            if (p.mode == .pty_vt) _ = p.publishIfDue(t_ms);
            _ = self.segel.attachPaneWithInput(p.id, 0, p.slab_fd, p.wake_fd, p.input_fd);
            if (self.wl) |*wl| {
                if (wl.createWindow(p.id, p.title(), windowKind(p))) |surf_id| {
                    p.wl_surface_id = surf_id;
                    wl.syncPaneKeyMode(p.id, p.kittyKbFlags(), p.mode_app_cursor);
                    wl.syncPaneMouseMode(p.id, p.modeMouseTrack());
                    _ = self.segel.attachPaneWithInput(p.id, surf_id, p.slab_fd, p.wake_fd, p.input_fd);
                    wl.reassertTag(p.id);
                }
            }
        };
    }

    fn windowKind(p: *const vt_pane.Pane) wayland.WindowKind {
        return if (p.standalone) .{ .standalone = p.appId() } else .grouped;
    }

    /// Show a pane just made: a first blank frame, its slab at segel, then its window.
    fn mapPane(self: *Daemon, p: *vt_pane.Pane) void {
        _ = p.publishIfDue(nowMs());
        // The slab goes first, so segel binds it on the window's first set_tag.
        _ = self.segel.attachPane(p.id, 0, p.slab_fd, p.wake_fd);
        const wl = &(self.wl orelse return);
        const surf_id = wl.createWindow(p.id, p.title(), windowKind(p)) orelse return;
        p.wl_surface_id = surf_id;
        _ = self.segel.attachPane(p.id, surf_id, p.slab_fd, p.wake_fd);
        wl.reassertTag(p.id);
    }

    /// A segel restart drops kaj's Wayland connection but not its shells. Retry once a
    /// second, since the new segel's socket appears only after it has started.
    pub fn reconnectDesktop(self: *Daemon, t_ms: i64) void {
        if (self.life.wl != .disconnected or t_ms < self.wl_retry_ms) return;
        if (!self.life.wanted) return;
        self.wl_retry_ms = t_ms + 1000;
        for (&self.panes) |*p| p.wl_surface_id = 0;
        if (!self.connectDesktop()) return;
        // The old SGTG socket belonged to the segel that went away.
        self.segel.deinit();
        self.segel = self.desktop.open_segel();
        self.attachAllPanes();
        self.publishWindowsAndScheduleReconcile(false);
    }

    /// Opens a compositor connection when the session wants one and holds none,
    /// replacing a dead client. True when the session is live afterwards.
    fn connectDesktop(self: *Daemon) bool {
        self.life = lifecycle.connect_begin(self.life);
        if (self.life.wl != .connecting) return self.life.wl == .live;
        if (self.wl) |*old| old.deinit();
        self.wl = self.desktop.connect_wl();
        self.life = if (self.wl != null) lifecycle.connect_ok(self.life) else lifecycle.connect_failed(self.life);
        return self.life.wl == .live;
    }

    /// WaylandClient closes its socket when the compositor hangs up; the session
    /// learns it here, after the events read before the hangup are handled.
    pub fn noticeDesktopLoss(self: *Daemon) void {
        if (self.life.wl != .live) return;
        const wl = self.wl orelse return;
        if (wl.fd < 0) self.life = lifecycle.wl_lost(self.life);
    }

    /// `reload <path>`: only exec a binary that says it reads this build's state.
    fn acceptReloadTarget(self: *Daemon, target: []const u8, reply_buf: []u8) ?[]const u8 {
        if (target.len == 0) {
            self.reload_target_len = 0;
            return null;
        }
        if (target[0] != '/' or target.len >= self.reload_target.len) return "{\"ok\":false,\"error\":\"target must be an absolute path\"}\n";
        var path_z: [512]u8 = @splat(0);
        @memcpy(path_z[0..target.len], target);
        const argv = [_:null]?[*:0]const u8{ @ptrCast(&path_z), "reload-abi" };
        var out: [64]u8 = undefined;
        const n = pty.runCapture(pty.RealClock{}, &argv, &out, 10_000);
        const theirs = std.fmt.parseInt(u64, std.mem.trim(u8, out[0..n], " \r\n"), 16) catch
            return "{\"ok\":false,\"error\":\"not-kaj\"}\n";
        if (theirs != reload.ABI) {
            return std.fmt.bufPrint(reply_buf, "{{\"ok\":false,\"error\":\"abi-mismatch\",\"running\":\"{x:0>16}\",\"target\":\"{x:0>16}\"}}\n", .{ reload.ABI, theirs }) catch "{\"ok\":false,\"error\":\"abi-mismatch\"}\n";
        }
        @memcpy(self.reload_target[0..target.len], target);
        self.reload_target[target.len] = 0;
        self.reload_target_len = target.len;
        return null;
    }

    pub fn performExecReload(self: *Daemon) void {
        if (self.life.reload != .requested) return;
        const state_fd = reload.serializeToMemfd(self.listen_fd, self.lock_fd, self.next_pane_id, lifecycle.reload_next_generation(self.life), &self.strip, &self.panes) catch {
            self.life = lifecycle.reload_cancel(self.life);
            return;
        };
        reload.setCloexec(state_fd, false);
        reload.setFdsCloexec(self.listen_fd, self.lock_fd, &self.panes, false);

        self.copy.cancel();
        for (&self.phone_subs) |*sub| {
            if (sub.used) sub.close();
        }
        // Their fds close at exec; telling them why lets a waiter ask the new build again.
        for (&self.waiters) |*w| if (w.used) w.finish("{\"ok\":false,\"error\":\"reloading\"}\n");
        self.life = lifecycle.reload_prepare(self.life);
        if (self.wl) |*wl| {
            wl.deinit();
            self.wl = null;
        }
        self.segel.deinit();

        var fd_buf: [24]u8 = @splat(0);
        const fd_s = std.fmt.bufPrint(&fd_buf, "{d}", .{state_fd}) catch {
            _ = linux.close(state_fd);
            self.reloadFallback();
            return;
        };
        fd_buf[fd_s.len] = 0;

        // The fallback is this build: if the new one refuses the state, it hands it back.
        var self_exe: [512]u8 = @splat(0);
        const self_len = readSelfExe(&self_exe);
        const argv = [_]?[*:0]const u8{
            "kaj",
            "server",
            "--exec-reload",
            @ptrCast(&fd_buf),
            if (self_len > 0) "--fallback" else null,
            if (self_len > 0) @ptrCast(&self_exe) else null,
            null,
        };
        const target: [*:0]const u8 = if (self.reload_target_len > 0) @ptrCast(&self.reload_target) else "/proc/self/exe";
        _ = linux.execve(target, @ptrCast(&argv), sys.environZ());

        _ = linux.close(state_fd);
        self.reloadFallback();
    }

    /// The exec failed: this build keeps every pane and comes back to the desktop it
    /// left, windows included, the way a reconnect after a segel restart does.
    fn reloadFallback(self: *Daemon) void {
        reload.setFdsCloexec(self.listen_fd, self.lock_fd, &self.panes, true);
        self.life = lifecycle.reload_fallback(self.life);
        for (&self.panes) |*p| p.wl_surface_id = 0;
        // Only a session that was connected reconnects now; one that was not keeps
        // waiting for the once-a-second retry, as it did before the reload.
        if (self.life.wl == .connecting) _ = self.connectDesktop();
        self.segel = self.desktop.open_segel();
        self.attachAllPanes();
        self.publishWindowsAndScheduleReconcile(false);
    }

    fn deinit(self: *Daemon) void {
        self.saveCheckpoint();
        self.copy.cancel();
        for (&self.ctl_clients) |*c| {
            if (c.fd >= 0 or c.rx_buf.len > 0 or c.tx_buf.len > 0) c.close(self.gpa);
        }
        for (&self.waiters) |*w| {
            if (w.used) w.finish("{\"ok\":false,\"error\":\"shutdown\"}\n");
        }
        for (&self.phone_subs) |*sub| {
            if (sub.used) sub.close();
        }
        for (&self.panes) |*p| {
            if (p.used) {
                answerExit(p, "{\"ok\":false,\"error\":\"shutdown\"}\n");
                if (self.wl) |*wl| wl.destroyWindow(p.id);
                self.segel.detachPane(p.id);
                p.deinit(self.gpa);
            }
        }
        if (self.wl) |*wl| wl.deinit();
        self.segel.deinit();
        if (self.listen_fd >= 0) _ = linux.close(self.listen_fd);
        _ = linux.unlink(@ptrCast(&self.sock_path));
        _ = linux.unlink(@ptrCast(&self.pid_path));
    }

    fn restoreFromCheckpoint(self: *Daemon) usize {
        var sdir_buf: [256]u8 = undefined;
        const sdir = stateDir(&sdir_buf);
        var path_buf: [320]u8 = undefined;
        const path = std.fmt.bufPrint(&path_buf, "{s}/checkpoint.edn", .{sdir}) catch return 0;

        var raw_buf: [65536]u8 = undefined;
        const raw = checkpoint.readFileToBuf(path, &raw_buf) orelse return 0;
        var items: [limits.tabs_max]checkpoint.RestoredPane = @splat(.{});
        const parsed = checkpoint.parseCheckpointEdn(raw, &items);
        if (parsed.count == 0) return 0;

        var opened: usize = 0;
        for (items[0..parsed.count]) |*it| {
            var argv_arr: [3][]const u8 = .{ "", "", "" };
            var argc: usize = 0;
            // Only honor checkpoint argv if binary is in the OSC 7577 allowlist
            const a0 = it.argv0();
            if (a0.len > 0 and isAllowedBinary(a0)) {
                argv_arr[0] = a0;
                argc = 1;
                if (it.arg1().len > 0) {
                    argv_arr[1] = it.arg1();
                    argc = 2;
                    if (it.arg2().len > 0) {
                        argv_arr[2] = it.arg2();
                        argc = 3;
                    }
                }
            }
            // The program reported this argv before; keep it so the pane stays
            // resumable even if it never reports again before the next restart.
            // Seed before the skal values override: that path names the old pane's file.
            const seed = if (argc > 0) osc7577.recordFromArgv(argv_arr[0..argc], it.cwd()) else osc7577.ResumeRecord{};
            const vp = it.valuesPath();
            if (vp.len > 0 and (argc == 0 or (argc == 1 and std.mem.eql(u8, argv_arr[0], "skal")))) {
                argv_arr[0] = "skal";
                argv_arr[1] = "--restore-values";
                argv_arr[2] = vp;
                argc = 3;
            }
            const t_opt: ?[]const u8 = if (it.title().len > 0) it.title() else null;
            const new_id = self.createPane(120, 40, it.cwd(), argv_arr[0..argc], &.{}, t_opt) catch continue;
            if (self.findPane(new_id)) |np| np.resume_rec = seed;
            opened += 1;
        }
        if (opened > 0 and parsed.active < self.strip.count) {
            self.strip.active = parsed.active;
        }
        return opened;
    }

    fn isAllowedBinary(bin: []const u8) bool {
        for (osc7577.default_allowlist) |allowed| {
            if (std.mem.eql(u8, bin, allowed)) return true;
        }
        return false;
    }

    fn createPane(self: *Daemon, cols: u16, rows: u16, cwd: []const u8, argv: []const []const u8, extra_env: []const []const u8, initial_title: ?[]const u8) !u32 {
        for (&self.panes) |*p| {
            if (!p.used) {
                const id = self.next_pane_id;
                self.next_pane_id += 1;
                try p.initPtyVt(self.gpa, id, cols, rows);
                p.enableScrollback(self.gpa);
                if (initial_title) |t| {
                    p.setTitle(t);
                    p.explicit_title = false;
                }
                // Spawn real shell/program on a POSIX PTY
                p.spawnPty(cwd, argv, extra_env) catch {};
                p.spawned_ms = nowMs();
                self.mapPane(p);
                _ = tabs.strip_open(&self.strip, id, p.closeGuard());
                self.publishWindowsAndScheduleReconcile(true);
                return id;
            }
        }
        return error.TooManyPanes;
    }

    fn findPairForOwner(self: *Daemon, owner_id: u32) ?*vt_pane.Pane {
        if (owner_id == 0) return null;
        for (&self.panes) |*p| if (p.used and p.pair_owner_id == owner_id) return p;
        return null;
    }

    fn destroyPairPane(self: *Daemon, pair_id: u32) bool {
        const p = self.findPane(pair_id) orelse return false;
        if (p.pair_owner_id == 0) return false;
        if (self.wl) |*wl| wl.destroyWindow(pair_id);
        self.segel.detachPane(pair_id);
        p.deinit(self.gpa);
        self.publishWindowsAndScheduleReconcile(false);
        return true;
    }

    /// Create a bottom Tern pair pane (T415) stacked under `owner_id` via segel `:below`.
    /// Not added to `TabStrip` and not persisted to `checkpoint.edn`.
    fn createPairPane(self: *Daemon, owner_id: u32, rows_in: u16, argv: []const []const u8) !u32 {
        const owner = self.findPane(owner_id) orelse return error.NoOwnerPane;
        if (owner.pair_owner_id != 0) return error.NestedPairNotAllowed;
        // Only a tab's layout places a pair below its owner.
        if (owner.standalone) return error.StandaloneOwner;
        const init_cols = owner.cols;
        const cwd = owner.cwd_buf[0..owner.cwd_len];
        const rows: u16 = std.math.clamp(rows_in, 2, 64);

        // Close any leftover pair for this owner before creating a new one
        if (self.findPairForOwner(owner_id)) |old| {
            _ = self.destroyPairPane(old.id);
        }

        for (&self.panes) |*p| {
            if (!p.used) {
                const id = self.next_pane_id;
                self.next_pane_id += 1;
                try p.initPtyVt(self.gpa, id, init_cols, rows);
                p.enableScrollback(self.gpa);
                p.pair_owner_id = owner_id;
                p.pair_rows = rows;
                p.setTitle("tern-pair");
                p.explicit_title = true;
                p.spawnPty(cwd, argv, &.{}) catch {};
                self.mapPane(p);
                self.publishWindowsAndScheduleReconcile(false);
                return id;
            }
        }
        return error.TooManyPanes;
    }

    /// `window.new`: a pane with a window of its own and no tab.
    fn openStandalone(self: *Daemon, cwd: []const u8, launch: *const ctl_args.Launch) !*vt_pane.Pane {
        const p = for (&self.panes) |*p| {
            if (!p.used) break p;
        } else return error.TooManyPanes;
        errdefer p.deinit(self.gpa);
        try p.initPtyVt(self.gpa, self.next_pane_id, 120, 40);
        self.next_pane_id += 1;
        p.enableScrollback(self.gpa);
        p.standalone = true;
        p.app_id_len = launch.class.len;
        @memcpy(p.app_id_buf[0..launch.class.len], launch.class);
        if (launch.title.len > 0) p.setTitle(launch.title);
        try p.spawnPty(cwd, launch.argv, launch.env());
        self.mapPane(p);
        return p;
    }

    /// Take the window away and tell the program to hang up. The pane stays until its
    /// program is reaped, for the exit code a `--wait` caller is owed.
    fn closeStandalone(self: *Daemon, p: *vt_pane.Pane, t_ms: i64) void {
        if (p.closing_by_ms != 0) return;
        if (self.wl) |*wl| wl.destroyWindow(p.id);
        self.segel.detachPane(p.id);
        p.wl_surface_id = 0;
        pty.sendHup(p.pid);
        p.closing_by_ms = t_ms + hangup_grace_ms;
    }

    fn answerExit(p: *vt_pane.Pane, reply: []const u8) void {
        if (p.exit_fd < 0) return;
        _ = linux.write(p.exit_fd, reply.ptr, reply.len);
        _ = linux.close(p.exit_fd);
        p.exit_fd = -1;
    }

    /// Drop each standalone pane whose program has ended, and kill the ones that ignored
    /// a hangup for too long.
    pub fn reapStandalone(self: *Daemon, t_ms: i64) void {
        for (&self.panes) |*p| {
            if (!p.used or !p.standalone) continue;
            if (!p.pollExited()) {
                if (p.closing_by_ms != 0 and t_ms >= p.closing_by_ms) _ = linux.kill(p.pid, linux.SIG.KILL);
                continue;
            }
            // Its last output may still wait in the PTY, with an OSC 52 copy in it.
            var eof = false;
            _ = p.drainPty(t_ms, &eof);
            self.publishCopied(p);
            var buf: [80]u8 = undefined;
            answerExit(p, std.fmt.bufPrint(&buf, "{{\"ok\":true,\"pane_id\":{d},\"exit\":{d}}}\n", .{ p.id, p.exit_code.? }) catch unreachable);
            if (self.wl) |*wl| wl.destroyWindow(p.id);
            self.segel.detachPane(p.id);
            // Reaped: the number may already be another process's.
            p.pid = -1;
            p.deinit(self.gpa);
        }
    }

    /// Put what `p`'s program copied with OSC 52 on the clipboard.
    fn publishCopied(self: *Daemon, p: *vt_pane.Pane) void {
        const text = p.copied orelse return;
        p.copied = null;
        defer self.gpa.free(text);
        _ = pty.writeClipboard(&self.copy, text);
    }

    fn closePaneByIndex(self: *Daemon, tab_idx: usize, force: bool) bool {
        if (tab_idx >= self.strip.count) return false;
        const pid = self.strip.pane_ids[tab_idx];
        const was_active = tab_idx == self.strip.active;
        var return_to: u32 = 0;
        if (self.findPane(pid)) |p| {
            self.strip.guards[tab_idx] = p.closeGuard();
            return_to = p.return_pane_id;
        }
        if (!tabs.strip_close(&self.strip, tab_idx, force)) return false;
        if (was_active and return_to != 0) {
            if (self.findTabIndex(return_to)) |ri| self.strip.active = ri;
        }

        if (self.findPairForOwner(pid)) |pair| {
            const pair_id = pair.id;
            if (self.wl) |*wl| wl.destroyWindow(pair_id);
            self.segel.detachPane(pair_id);
            pair.deinit(self.gpa);
        }
        if (self.findPane(pid)) |p| {
            if (self.wl) |*wl| wl.destroyWindow(pid);
            self.segel.detachPane(pid);
            p.deinit(self.gpa);
        }
        self.publishWindowsAndScheduleReconcile(true);
        return true;
    }

    /// Open pane `pid`'s scrollback in the editor, in a tab right after the pane's own tab.
    fn editScrollback(self: *Daemon, pid: u32) !u32 {
        const src = self.findPane(pid) orelse return error.NoPane;
        const tab_owner = if (src.pair_owner_id != 0) src.pair_owner_id else pid;
        const text = try src.scrollbackText(self.gpa);
        defer self.gpa.free(text);

        var path_buf: [400]u8 = undefined;
        const path = try edit_scrollback.tempPath(&path_buf, self.rdir_buf[0..self.rdir_len], pid, nowMs());
        try edit_scrollback.writePrivateFile(path, text);

        const cwd = src.cwd_buf[0..src.cwd_len];
        const argv = edit_scrollback.argv(path);
        const id = self.createPane(src.cols, src.rows, cwd, &argv, &.{}, "scrollback") catch |e| {
            var z: [path_buf.len + 1]u8 = @splat(0);
            @memcpy(z[0..path.len], path);
            _ = linux.unlink(@ptrCast(&z));
            return e;
        };
        if (self.findPane(id)) |np| {
            np.return_pane_id = tab_owner;
            np.explicit_title = true; // keep "scrollback"; the foreground process is only sh
        }
        if (self.findTabIndex(tab_owner)) |si| {
            const last = self.strip.count - 1;
            if (self.strip.pane_ids[last] == id and si + 1 < last) _ = tabs.strip_move(&self.strip, last, si + 1);
        }
        self.reconcileNow(true);
        return id;
    }

    pub fn findPane(self: *Daemon, id: u32) ?*vt_pane.Pane {
        for (&self.panes) |*p| if (p.used and p.id == id) return p;
        return null;
    }

    fn findTabIndex(self: *const Daemon, pane_id: u32) ?usize {
        for (0..self.strip.count) |i| {
            if (self.strip.pane_ids[i] == pane_id) return i;
        }
        return null;
    }

    fn activePaneId(self: *const Daemon) ?u32 {
        if (self.strip.count == 0 or self.strip.active >= self.strip.count) return null;
        return self.strip.pane_ids[self.strip.active];
    }

    fn buildTabSnapshots(self: *Daemon, out: *[limits.tabs_max]segel_ipc.TabSnapshot) []const segel_ipc.TabSnapshot {
        var n: usize = 0;
        for (0..self.strip.count) |i| {
            const pid = self.strip.pane_ids[i];
            const p = self.findPane(pid) orelse continue;
            var pair_id: u32 = 0;
            var pair_px: u32 = 0;
            var pair_bound = false;
            if (self.findPairForOwner(pid)) |pair| {
                pair_id = pair.id;
                pair_px = p.pairLogicalPx(pair.pair_rows);
                pair_bound = pair.wl_surface_id != 0;
            }
            out[n] = .{
                .pane_id = pid,
                .title = p.title(),
                .cwd = p.cwd_buf[0..p.cwd_len],
                .guard = p.closeGuard(),
                .pair_pane_id = pair_id,
                .pair_px = pair_px,
                .wl_bound = p.wl_surface_id != 0,
                .pair_wl_bound = pair_bound,
            };
            n += 1;
        }
        return out[0..n];
    }

    fn publishWindowsAndScheduleReconcile(self: *Daemon, raise: bool) void {
        var snaps: [limits.tabs_max]segel_ipc.TabSnapshot = undefined;
        const list = self.buildTabSnapshots(&snaps);
        segel_ipc.SegelIpc.writeWindowsEdn(self.rdir_buf[0..self.rdir_len], self.strip.active, list);
        self.reconcile_due_ms = nowMs() + 25;
        self.reconcile_retries = 0;
        self.life = lifecycle.schedule_reconcile(self.life, raise);
    }

    /// kaj holds a live compositor connection (not headless, not disconnected).
    pub fn waylandLive(self: *const Daemon) bool {
        return lifecycle.wl_live(self.life);
    }

    fn waylandState(self: *const Daemon) []const u8 {
        if (!self.life.wanted) return "headless";
        return if (self.waylandLive()) "connected" else "disconnected";
    }

    /// `kaj ctl redraw`: full-damage republish of every pane's SGTG v2 slab, re-attach the
    /// slab and reassert the window tag so segel rebinds, then a passive tab reconcile.
    fn redrawAll(self: *Daemon, reply_buf: []u8) []const u8 {
        const t_ms = nowMs();
        var panes_n: usize = 0;
        var published: usize = 0;
        for (&self.panes) |*p| {
            if (!p.used or p.closing_by_ms != 0) continue;
            panes_n += 1;
            p.full_dirty = true;
            if (p.publishIfDue(t_ms) != null) published += 1;
            _ = self.segel.attachPaneWithInput(p.id, p.wl_surface_id, p.slab_fd, p.wake_fd, p.input_fd);
            if (self.wl) |*wl| {
                if (p.wl_surface_id != 0) wl.reassertTag(p.id);
            }
        }
        var snaps: [limits.tabs_max]segel_ipc.TabSnapshot = undefined;
        const list = self.buildTabSnapshots(&snaps);
        segel_ipc.SegelIpc.writeWindowsEdn(self.rdir_buf[0..self.rdir_len], self.strip.active, list);
        const reconciled = self.segel.reconcileTabs(lifecycle.reconcile_allowed(self.life), self.strip.active, list, false, 0);
        self.life = lifecycle.reconcile_done(self.life);
        self.reconcile_focus_pane = 0;
        if (reconciled and self.segel.reconcile_fd >= 0) {
            self.segel.reconcile_deadline_ms = t_ms + @max(@as(i64, self.segel.reply_wait_ms), 100);
        }
        return std.fmt.bufPrint(reply_buf, "{{\"ok\":true,\"panes\":{d},\"published\":{d},\"reconciled\":{s}}}\n", .{
            panes_n, published, if (reconciled) "true" else "false",
        }) catch "{\"ok\":true}\n";
    }

    /// Pane `pane_id` got (`focused`) or lost the keyboard: a tab remembers whether its
    /// pair pane or its own pane had it last.
    pub fn noteFocus(self: *Daemon, pane_id: u32, focused: bool) void {
        if (!focused) return;
        // Windows mapping after a reload take the keyboard in turn; nobody chose them.
        if (self.refocus_pane != 0 and pane_id != self.refocus_pane) return;
        const p = self.findPane(pane_id) orelse return;
        const owner = if (p.pair_owner_id != 0) (self.findPane(p.pair_owner_id) orelse return) else p;
        owner.pair_last = lifecycle.focus_record(p.id, p.pair_owner_id != 0);
    }

    /// The pane a raise of the active tab focuses: its pair pane when that had the
    /// keyboard last, else 0 (the tab's own pane). Without this, coming back to a Tern
    /// pair (the varv or utkik Inbox: thread over list) focused the top pane, and the
    /// next key typed in the list went to the thread (T639).
    pub fn raiseFocusPane(self: *Daemon) u32 {
        if (self.strip.count == 0 or self.strip.active >= self.strip.count) return 0;
        const owner = self.findPane(self.strip.pane_ids[self.strip.active]) orelse return 0;
        const pair: u32 = if (self.findPairForOwner(owner.id)) |pp| pp.id else 0;
        return lifecycle.raise_target(owner.pair_last, pair);
    }

    pub fn finishReconcileAttempt(self: *Daemon, t_ms: i64) void {
        if (!self.segel.unsettled) {
            self.reconcile_retries = 0;
            self.refocus_pane = 0;
            return;
        }
        // A window segel had not mapped yet was left out (a Tern pair pane then tiles
        // beside its owner instead of below it): name it again shortly, passively.
        if (self.reconcile_retries < reconcile_retries_max) {
            self.reconcile_retries += 1;
            self.reconcile_due_ms = t_ms + 100;
            self.life = lifecycle.schedule_reconcile(self.life, false);
        } else {
            // Retries exhausted: clear unsettled so `wait settled` never hangs forever,
            // and clear refocus_pane so normal focus handling resumes.
            self.segel.unsettled = false;
            self.refocus_pane = 0;
        }
    }

    pub fn reconcileNow(self: *Daemon, raise: bool) void {
        var snaps: [limits.tabs_max]segel_ipc.TabSnapshot = undefined;
        const list = self.buildTabSnapshots(&snaps);
        segel_ipc.SegelIpc.writeWindowsEdn(self.rdir_buf[0..self.rdir_len], self.strip.active, list);
        if (self.reconcile_focus_pane != 0) self.refocus_pane = 0;
        const fov = if (self.reconcile_focus_pane != 0) self.reconcile_focus_pane else if (self.refocus_pane != 0) self.refocus_pane else if (raise) self.raiseFocusPane() else 0;
        const sent = self.segel.reconcileTabs(lifecycle.reconcile_allowed(self.life), self.strip.active, list, raise, fov);
        self.life = lifecycle.reconcile_done(self.life);
        self.reconcile_focus_pane = 0;
        // Do not clear refocus_pane when nothing was sent (e.g. offline/unmapped yet).
        if (!sent) return;
        const t_ms = nowMs();
        if (self.segel.reconcile_fd >= 0) {
            self.segel.reconcile_deadline_ms = t_ms + @max(@as(i64, self.segel.reply_wait_ms), 100);
        } else {
            self.finishReconcileAttempt(t_ms);
        }
    }

    fn saveCheckpoint(self: *Daemon) void {
        var sdir_buf: [256]u8 = undefined;
        const sdir = stateDir(&sdir_buf);
        var path_buf: [320]u8 = undefined;
        const path = std.fmt.bufPrint(&path_buf, "{s}/checkpoint.edn", .{sdir}) catch return;

        var items: [limits.tabs_max]checkpoint.PaneCheckpoint = undefined;
        var val_paths: [limits.tabs_max][340]u8 = undefined;
        var n: usize = 0;
        for (0..self.strip.count) |i| {
            const pid = self.strip.pane_ids[i];
            const p = self.findPane(pid) orelse continue;
            _ = p.refreshProcessMeta();
            const vp: []const u8 = if (p.last_value_edn != null)
                (std.fmt.bufPrint(&val_paths[n], "{s}/values/{d}.edn", .{ sdir, p.id }) catch "")
            else
                "";
            items[n] = .{
                .pane_id = p.id,
                .title = p.title(),
                .cwd = p.cwd_buf[0..p.cwd_len],
                .argv0 = p.resume_rec.arg(0),
                .arg1 = p.resume_rec.arg(1),
                .arg2 = p.resume_rec.arg(2),
                .values_path = vp,
            };
            n += 1;
        }
        var out_buf: [65536]u8 = undefined;
        const edn = checkpoint.formatCheckpointEdn(self.strip.active, items[0..n], &out_buf) catch return;
        checkpoint.writeFileAtomic0600(path, edn) catch {};
    }

    pub fn handleWaylandEvents(self: *Daemon) void {
        const wl = &(self.wl orelse return);
        while (wl.popEvent()) |ev| {
            switch (ev) {
                .none => {},
                .configure => |cfg| {
                    if (self.findPane(cfg.pane_id)) |p| {
                        p.resizeFromPixels(self.gpa, cfg.width, cfg.height, cfg.scale_120) catch {};
                        _ = p.publishIfDue(nowMs());
                        if (cfg.first_map) {
                            // Re-attach + reassert tag on first map so segel binds reliably
                            _ = self.segel.attachPaneWithInput(p.id, p.wl_surface_id, p.slab_fd, p.wake_fd, p.input_fd);
                            wl.reassertTag(p.id);
                            if (!p.standalone) self.publishWindowsAndScheduleReconcile(self.life.reconcile_raise);
                        }
                    }
                },
                .close => |cl| self.dropPane(cl.pane_id),
                .tags_synced => self.publishWindowsAndScheduleReconcile(self.life.reconcile_raise),
                .focus => |f| {
                    // During reload (refocus_pane != 0), segel transiently focuses each
                    // newly-mapped window in turn: suppress focus updates on non-target
                    // panes so ?1004 focus-reporting apps do not receive spurious storms.
                    const is_transient = self.refocus_pane != 0 and f.pane_id != self.refocus_pane;
                    if (!is_transient) self.noteFocus(f.pane_id, f.focused);
                    var owner_for_tab: u32 = f.pane_id;
                    if (self.findPane(f.pane_id)) |p| {
                        if (!is_transient) {
                            p.setFocused(f.focused);
                            _ = p.publishIfDue(nowMs());
                        }
                        if (p.pair_owner_id != 0) owner_for_tab = p.pair_owner_id;
                    }
                    if (f.focused and !is_transient) {
                        if (self.findTabIndex(owner_for_tab)) |idx| {
                            if (self.strip.active != idx) {
                                self.strip.active = idx;
                                var snaps: [limits.tabs_max]segel_ipc.TabSnapshot = undefined;
                                const list = self.buildTabSnapshots(&snaps);
                                segel_ipc.SegelIpc.writeWindowsEdn(self.rdir_buf[0..self.rdir_len], self.strip.active, list);
                            }
                        }
                    }
                },
                .input => |inp| {
                    if (self.findPane(inp.pane_id)) |p| {
                        // PTY only: segel already pushes these keys into a native InputRing.
                        p.writeInput(inp.data[0..inp.len]);
                    }
                },
                .scroll => |sc| {
                    if (self.findPane(sc.pane_id)) |p| {
                        p.pushNativeScroll(sc.lines, sc.x_256, sc.y_256);
                        p.handleWheel(sc.lines, sc.x_256, sc.y_256);
                        _ = p.publishIfDue(nowMs());
                    }
                },
                .mouse_sel => |ms| {
                    if (self.findPane(ms.pane_id)) |p| {
                        switch (ms.kind) {
                            .press => if (!p.pushNativePointer(.press, ms.x_256, ms.y_256, ms.clicks)) p.selectionBegin(ms.x_256, ms.y_256, ms.clicks),
                            .drag => if (!p.pushNativePointer(.drag, ms.x_256, ms.y_256, ms.clicks)) p.selectionDrag(ms.x_256, ms.y_256),
                            .release => if (!p.pushNativePointer(.release, ms.x_256, ms.y_256, ms.clicks)) p.selectionRelease(),
                        }
                        _ = p.publishIfDue(nowMs());
                    }
                },
                .action => |act| {
                    const alone: ?*vt_pane.Pane = if (self.findPane(act.pane_id)) |p| (if (p.standalone) p else null) else null;
                    switch (act.kind) {
                        .copy => {
                            if (self.findPane(act.pane_id)) |p| if (!p.pushNativeCopy()) {
                                var clip: [65536]u8 = undefined;
                                const n = p.extractSelection(&clip);
                                if (n > 0) _ = pty.writeClipboard(&self.copy, clip[0..n]);
                            };
                        },
                        .paste => {
                            if (self.findPane(act.pane_id)) |p| {
                                var clip: [65536]u8 = undefined;
                                const n = pty.readClipboard(&self.copy, &clip);
                                if (n > 0) p.pasteInput(clip[0..n]);
                            }
                        },
                        // A standalone window has no tabs: its keys leave the strip, whose
                        // windows are elsewhere, alone.
                        .tab_new => if (alone == null) {
                            var cwd: []const u8 = "";
                            if (self.findPane(act.pane_id)) |p| cwd = p.cwd_buf[0..p.cwd_len];
                            _ = self.createPane(120, 40, cwd, &.{}, &.{}, null) catch {};
                        },
                        .tab_close => {
                            if (self.findTabIndex(act.pane_id)) |idx| {
                                _ = self.closePaneByIndex(idx, false);
                            } else if (alone) |p| {
                                if (p.closeGuard() == 0) self.closeStandalone(p, nowMs());
                            }
                        },
                        .tab_prev => if (alone == null) {
                            self.strip.active = tabs.prev_tab_index(self.strip.count, self.strip.active);
                            self.reconcileNow(true);
                        },
                        .tab_next => if (alone == null) {
                            self.strip.active = tabs.next_tab_index(self.strip.count, self.strip.active);
                            self.reconcileNow(true);
                        },
                    }
                },
            }
        }
    }

    /// Close pane `id` for good, whichever kind it is.
    fn dropPane(self: *Daemon, id: u32) void {
        if (self.findTabIndex(id)) |idx| {
            _ = self.closePaneByIndex(idx, true);
        } else if (self.findPane(id)) |p| {
            if (p.standalone) self.closeStandalone(p, nowMs()) else _ = self.destroyPairPane(id);
        }
    }

    fn activeCwd(self: *Daemon) []const u8 {
        const p = self.findPane(self.activePaneId() orelse return "") orelse return "";
        return p.cwd_buf[0..p.cwd_len];
    }

    /// The program is there to run, so a typo is an error and not a default shell.
    fn launchable(launch: *const ctl_args.Launch) bool {
        var exe: [512]u8 = undefined;
        return launch.argv.len == 0 or pty.resolveExe(launch.argv[0], &exe) != null;
    }

    fn windowNew(self: *Daemon, c: *CtlClient, args: []const u8, reply_buf: []u8) void {
        var store: [ctl_rx_cap]u8 = undefined;
        var toks: [ctl_args.tokens_max][]const u8 = undefined;
        const tokens = ctl_args.decode(args, &store, &toks) catch |e| return self.queueCtlReply(c, ctl_args.errorReply(e));
        const launch = ctl_args.parseLaunch(.window, tokens) catch |e| return self.queueCtlReply(c, ctl_args.errorReply(e));
        if (!launchable(&launch)) return self.queueCtlReply(c, "{\"ok\":false,\"error\":\"no-exe\"}\n");
        const p = self.openStandalone(self.activeCwd(), &launch) catch |e|
            return self.queueCtlReply(c, if (e == error.TooManyPanes) "{\"ok\":false,\"error\":\"limit\"}\n" else "{\"ok\":false,\"error\":\"spawn\"}\n");
        if (launch.wait) {
            p.exit_fd = c.fd;
            return c.detachFd(self.gpa);
        }
        self.queueCtlReply(c, std.fmt.bufPrint(reply_buf, "{{\"ok\":true,\"pane_id\":{d}}}\n", .{p.id}) catch unreachable);
    }

    pub fn handleCtlCommand(self: *Daemon, cmd: []const u8, reply_buf: []u8) []const u8 {
        const trimmed = std.mem.trim(u8, cmd, " \t\r\n");
        if (std.mem.eql(u8, trimmed, "status") or std.mem.eql(u8, trimmed, "pane.list")) {
            var w: checkpoint.BufWriter = .{ .buf = reply_buf };
            var exe_buf: [512]u8 = @splat(0);
            const exe_len = readSelfExe(&exe_buf);
            w.print("{{\"ok\":true,\"exe\":\"{s}\",\"abi\":\"{x:0>16}\",\"pid\":{d},\"started_ms\":{d},\"reloads\":{d},\"active\":{d},\"wayland\":{s},\"wayland_state\":\"{s}\",\"tabs\":[", .{
                exe_buf[0..exe_len],
                reload.ABI,
                linux.getpid(),
                self.started_ms,
                self.life.generation,
                self.strip.active,
                if (self.waylandLive()) "true" else "false",
                self.waylandState(),
            }) catch return "{\"ok\":false}\n";
            for (0..self.strip.count) |i| {
                const pid = self.strip.pane_ids[i];
                const p = self.findPane(pid);
                if (i > 0) w.writeByte(',') catch {};
                const title = if (p) |pp| pp.title() else "";
                const cwd = if (p) |pp| pp.cwd_buf[0..pp.cwd_len] else "";
                const cols = if (p) |pp| pp.cols else 120;
                const rows = if (p) |pp| pp.rows else 40;
                const mode = if (p) |pp| @tagName(pp.mode) else "pty_vt";
                const guard = if (p) |pp| pp.closeGuard() else 0;
                const st = if (p) |pp| @tagName(pp.agent_status) else "idle";
                const sb_count = if (p) |pp| pp.sbCount() else 0;
                const scroll_offset = if (p) |pp| pp.scroll_offset else 0;
                const pair = self.findPairForOwner(pid);
                const pair_id: u32 = if (pair) |pr| pr.id else 0;
                const pair_rows: u16 = if (pair) |pr| pr.pair_rows else 0;
                // The pane of this tab that had the keyboard last: its pair's id, else 0.
                const pair_focus: u32 = if (p) |pp| pp.pair_last else 0;
                w.print("{{\"id\":{d},\"tag\":\"kaj-pane-{d}\",\"title\":\"", .{ pid, pid }) catch {};
                writeJsonEscaped(&w, title) catch {};
                w.writeAll("\",\"cwd\":\"") catch {};
                writeJsonEscaped(&w, cwd) catch {};
                w.print("\",\"cols\":{d},\"rows\":{d},\"mode\":\"{s}\",\"guard\":{d},\"status\":\"{s}\",\"sb_count\":{d},\"scroll_offset\":{d},\"pair_id\":{d},\"pair_rows\":{d},\"pair_focus\":{d}}}", .{
                    cols, rows, mode, guard, st, sb_count, scroll_offset, pair_id, pair_rows, pair_focus,
                }) catch {};
            }
            w.writeAll("],\"windows\":[") catch {};
            var windows_n: usize = 0;
            for (&self.panes) |*p| {
                if (!p.used or !p.standalone or p.closing_by_ms != 0) continue;
                if (windows_n > 0) w.writeByte(',') catch {};
                windows_n += 1;
                w.print("{{\"id\":{d},\"tag\":\"kaj-pane-{d}\",\"class\":\"", .{ p.id, p.id }) catch {};
                var app_buf: [48]u8 = undefined;
                writeJsonEscaped(&w, if (p.app_id_len > 0) p.appId() else profile.appId(&app_buf, profile.name())) catch {};
                w.writeAll("\",\"title\":\"") catch {};
                writeJsonEscaped(&w, p.title()) catch {};
                w.print("\",\"mode\":\"{s}\"}}", .{@tagName(p.mode)}) catch {};
            }
            w.writeAll("]}\n") catch {};
            return w.written();
        } else if (std.mem.eql(u8, trimmed, "mx.tab.new") or std.mem.eql(u8, trimmed, "mx.leader.t_n")) {
            return self.handleCtlCommand("tab.new", reply_buf);
        } else if (ctl_args.after(trimmed, "tab.new")) |args| {
            var store: [ctl_rx_cap]u8 = undefined;
            if (args.len > store.len) return "{\"ok\":false,\"error\":\"request-too-large\"}\n";
            var toks: [ctl_args.tokens_max][]const u8 = undefined;
            const tokens = ctl_args.decode(args, &store, &toks) catch |e| return ctl_args.errorReply(e);
            const launch = ctl_args.parseLaunch(.tab, tokens) catch |e| return ctl_args.errorReply(e);
            if (!launchable(&launch)) return "{\"ok\":false,\"error\":\"no-exe\"}\n";
            const id = self.createPane(120, 40, self.activeCwd(), launch.argv, launch.env(), null) catch return "{\"ok\":false,\"error\":\"limit\"}\n";
            return std.fmt.bufPrint(reply_buf, "{{\"ok\":true,\"pane_id\":{d},\"active\":{d}}}\n", .{ id, self.strip.active }) catch "{\"ok\":true}\n";
        } else if (std.mem.startsWith(u8, trimmed, "tab.close ")) {
            const rest = std.mem.trim(u8, trimmed["tab.close ".len..], " \t");
            if (std.mem.eql(u8, rest, "--force")) {
                const ok = self.closePaneByIndex(self.strip.active, true);
                return std.fmt.bufPrint(reply_buf, "{{\"ok\":{s},\"active\":{d}}}\n", .{ if (ok) "true" else "false", self.strip.active }) catch "{\"ok\":true}\n";
            }
            // `tab.close <pane_id> [--force]` closes a specific pane by ID without disturbing unrelated tabs
            var it = std.mem.tokenizeAny(u8, rest, " \t");
            const id_s = it.next() orelse return "{\"ok\":false,\"error\":\"usage\"}\n";
            const pid = std.fmt.parseInt(u32, id_s, 10) catch return "{\"ok\":false,\"error\":\"bad-id\"}\n";
            const force = if (it.next()) |fl| std.mem.eql(u8, fl, "--force") else false;
            const idx = self.findTabIndex(pid) orelse return "{\"ok\":false,\"error\":\"no-pane\"}\n";
            const ok = self.closePaneByIndex(idx, force);
            return std.fmt.bufPrint(reply_buf, "{{\"ok\":{s},\"pane_id\":{d},\"active\":{d}}}\n", .{ if (ok) "true" else "false", pid, self.strip.active }) catch "{\"ok\":true}\n";
        } else if (std.mem.eql(u8, trimmed, "tab.close!")) {
            const ok = self.closePaneByIndex(self.strip.active, true);
            return std.fmt.bufPrint(reply_buf, "{{\"ok\":{s},\"active\":{d}}}\n", .{ if (ok) "true" else "false", self.strip.active }) catch "{\"ok\":true}\n";
        } else if (std.mem.eql(u8, trimmed, "tab.close") or std.mem.eql(u8, trimmed, "mx.tab.close") or std.mem.eql(u8, trimmed, "mx.leader.d") or std.mem.eql(u8, trimmed, "mx.leader.t_d") or std.mem.eql(u8, trimmed, "mx.leader.b_d") or std.mem.eql(u8, trimmed, "mx.leader.w_d")) {
            const ok = self.closePaneByIndex(self.strip.active, false);
            return std.fmt.bufPrint(reply_buf, "{{\"ok\":{s},\"active\":{d}}}\n", .{ if (ok) "true" else "false", self.strip.active }) catch "{\"ok\":true}\n";
        } else if (std.mem.eql(u8, trimmed, "tab.next") or std.mem.eql(u8, trimmed, "mx.tab.next") or std.mem.eql(u8, trimmed, "mx.leader.w_w")) {
            self.strip.active = tabs.next_tab_index(self.strip.count, self.strip.active);
            self.reconcileNow(true);
            return std.fmt.bufPrint(reply_buf, "{{\"ok\":true,\"active\":{d}}}\n", .{self.strip.active}) catch "{\"ok\":true}\n";
        } else if (std.mem.eql(u8, trimmed, "tab.prev") or std.mem.eql(u8, trimmed, "mx.tab.prev")) {
            self.strip.active = tabs.prev_tab_index(self.strip.count, self.strip.active);
            self.reconcileNow(true);
            return std.fmt.bufPrint(reply_buf, "{{\"ok\":true,\"active\":{d}}}\n", .{self.strip.active}) catch "{\"ok\":true}\n";
        } else if (std.mem.eql(u8, trimmed, "tab.move_left") or std.mem.eql(u8, trimmed, "mx.leader.t_shift_h")) {
            if (self.strip.active > 0) {
                _ = tabs.strip_move(&self.strip, self.strip.active, self.strip.active - 1);
            }
            self.reconcileNow(true);
            return std.fmt.bufPrint(reply_buf, "{{\"ok\":true,\"active\":{d}}}\n", .{self.strip.active}) catch "{\"ok\":true}\n";
        } else if (std.mem.eql(u8, trimmed, "tab.move_right") or std.mem.eql(u8, trimmed, "mx.leader.t_shift_l")) {
            if (self.strip.active + 1 < self.strip.count) {
                _ = tabs.strip_move(&self.strip, self.strip.active, self.strip.active + 1);
            }
            self.reconcileNow(true);
            return std.fmt.bufPrint(reply_buf, "{{\"ok\":true,\"active\":{d}}}\n", .{self.strip.active}) catch "{\"ok\":true}\n";
        } else if (std.mem.startsWith(u8, trimmed, "tab.rename ")) {
            const new_title = std.mem.trim(u8, trimmed["tab.rename ".len..], " \t");
            if (self.activePaneId()) |aid| {
                if (self.findPane(aid)) |p| {
                    p.setTitle(new_title);
                    if (self.wl) |*wl| wl.setTitle(aid, new_title);
                    self.reconcileNow(false);
                    return "{\"ok\":true}\n";
                }
            }
            return "{\"ok\":false,\"error\":\"no-active-pane\"}\n";
        } else if (std.mem.eql(u8, trimmed, "focus")) {
            if (self.strip.count == 0) {
                _ = self.createPane(120, 40, "", &.{}, &.{}, null) catch return "{\"ok\":false}\n";
            }
            self.reconcileNow(true);
            return std.fmt.bufPrint(reply_buf, "{{\"ok\":true,\"active\":{d}}}\n", .{self.strip.active}) catch "{\"ok\":true}\n";
        } else if (std.mem.eql(u8, trimmed, "redraw") or std.mem.eql(u8, trimmed, "pane.redraw") or std.mem.eql(u8, trimmed, "relayout")) {
            return self.redrawAll(reply_buf);
        } else if (std.mem.eql(u8, trimmed, "checkpoint")) {
            self.saveCheckpoint();
            return "{\"ok\":true,\"checkpoint\":true}\n";
        } else if (std.mem.startsWith(u8, trimmed, "tab.select ") or std.mem.startsWith(u8, trimmed, "mx.tab.select_")) {
            const num_s = if (std.mem.startsWith(u8, trimmed, "tab.select "))
                trimmed["tab.select ".len..]
            else
                trimmed["mx.tab.select_".len..];
            const slot = std.fmt.parseInt(usize, std.mem.trim(u8, num_s, " \t"), 10) catch 0;
            if (self.strip.count == 0) {
                _ = self.createPane(120, 40, "", &.{}, &.{}, null) catch {};
            }
            const idx = tabs.select_slot_index(self.strip.count, slot);
            if (idx < self.strip.count) self.strip.active = idx;
            self.reconcileNow(true);
            return std.fmt.bufPrint(reply_buf, "{{\"ok\":true,\"active\":{d}}}\n", .{self.strip.active}) catch "{\"ok\":true}\n";
        } else if (std.mem.startsWith(u8, trimmed, "input ")) {
            // `input <pane_id> <base64>`
            const rest = trimmed["input ".len..];
            const sp = std.mem.indexOfScalar(u8, rest, ' ') orelse return "{\"ok\":false,\"error\":\"usage\"}\n";
            const pid = std.fmt.parseInt(u32, rest[0..sp], 10) catch return "{\"ok\":false,\"error\":\"bad-id\"}\n";
            const b64 = std.mem.trim(u8, rest[sp + 1 ..], " \t");
            const p = self.findPane(pid) orelse return "{\"ok\":false,\"error\":\"no-pane\"}\n";
            var dec_buf: [4096]u8 = undefined;
            const dec_len = std.base64.standard.Decoder.calcSizeForSlice(b64) catch return "{\"ok\":false,\"error\":\"bad-b64\"}\n";
            if (dec_len > dec_buf.len) return "{\"ok\":false,\"error\":\"too-large\"}\n";
            std.base64.standard.Decoder.decode(dec_buf[0..dec_len], b64) catch return "{\"ok\":false,\"error\":\"bad-b64\"}\n";
            p.writeInput(dec_buf[0..dec_len]);
            return std.fmt.bufPrint(reply_buf, "{{\"ok\":true,\"bytes\":{d}}}\n", .{dec_len}) catch "{\"ok\":true}\n";
        } else if (std.mem.startsWith(u8, trimmed, "paste ")) {
            // `paste <pane_id> <base64>` (honors DEC ?2004 bracketed paste atomically)
            const rest = trimmed["paste ".len..];
            const sp = std.mem.indexOfScalar(u8, rest, ' ') orelse return "{\"ok\":false,\"error\":\"usage\"}\n";
            const pid = std.fmt.parseInt(u32, rest[0..sp], 10) catch return "{\"ok\":false,\"error\":\"bad-id\"}\n";
            const b64 = std.mem.trim(u8, rest[sp + 1 ..], " \t");
            const p = self.findPane(pid) orelse return "{\"ok\":false,\"error\":\"no-pane\"}\n";
            var dec_buf: [16384]u8 = undefined;
            const dec_len = std.base64.standard.Decoder.calcSizeForSlice(b64) catch return "{\"ok\":false,\"error\":\"bad-b64\"}\n";
            if (dec_len > dec_buf.len) return "{\"ok\":false,\"error\":\"too-large\"}\n";
            std.base64.standard.Decoder.decode(dec_buf[0..dec_len], b64) catch return "{\"ok\":false,\"error\":\"bad-b64\"}\n";
            p.pasteInput(dec_buf[0..dec_len]);
            return std.fmt.bufPrint(reply_buf, "{{\"ok\":true,\"bytes\":{d},\"bracketed\":{s}}}\n", .{ dec_len, if (p.mode_bracketed_paste) "true" else "false" }) catch "{\"ok\":true}\n";
        } else if (std.mem.startsWith(u8, trimmed, "pane.resize ")) {
            // `pane.resize <pane_id> <cols> <rows>`: the grid and the PTY's winsize, as a
            // configure would set them; for headless tests that need an exact size.
            var it = std.mem.tokenizeAny(u8, trimmed["pane.resize ".len..], " \t");
            const id_s = it.next() orelse return "{\"ok\":false,\"error\":\"usage\"}\n";
            const cols_s = it.next() orelse return "{\"ok\":false,\"error\":\"usage\"}\n";
            const rows_s = it.next() orelse return "{\"ok\":false,\"error\":\"usage\"}\n";
            const pid = std.fmt.parseInt(u32, id_s, 10) catch return "{\"ok\":false,\"error\":\"bad-id\"}\n";
            const cols = std.fmt.parseInt(u16, cols_s, 10) catch return "{\"ok\":false,\"error\":\"bad-cols\"}\n";
            const rows = std.fmt.parseInt(u16, rows_s, 10) catch return "{\"ok\":false,\"error\":\"bad-rows\"}\n";
            const p = self.findPane(pid) orelse return "{\"ok\":false,\"error\":\"no-pane\"}\n";
            p.resizeGrid(self.gpa, cols, rows) catch return "{\"ok\":false,\"error\":\"resize\"}\n";
            pty.setWinsize(p.pty_master_fd, p.cur.cols, p.cur.rows, @intCast(@min(@as(u32, p.cur.cols) * p.cell_w, 65535)), @intCast(@min(@as(u32, p.cur.rows) * p.cell_h, 65535)));
            return std.fmt.bufPrint(reply_buf, "{{\"ok\":true,\"pane_id\":{d},\"cols\":{d},\"rows\":{d}}}\n", .{ pid, p.cur.cols, p.cur.rows }) catch "{\"ok\":true}\n";
        } else if (std.mem.eql(u8, trimmed, "cursor") or std.mem.startsWith(u8, trimmed, "cursor ")) {
            // `cursor [pane_id]` -> where the cursor is (0-based), whether it shows, and the grid's size.
            const pid: u32 = if (std.mem.startsWith(u8, trimmed, "cursor "))
                (std.fmt.parseInt(u32, std.mem.trim(u8, trimmed["cursor ".len..], " \t"), 10) catch 0)
            else
                (self.activePaneId() orelse 0);
            const p = self.findPane(pid) orelse return "{\"ok\":false,\"error\":\"no-pane\"}\n";
            return std.fmt.bufPrint(reply_buf, "{{\"ok\":true,\"pane_id\":{d},\"row\":{d},\"col\":{d},\"visible\":{s},\"alt\":{s},\"cols\":{d},\"rows\":{d}}}\n", .{
                pid, p.cur.cy, p.cur.cx, if (p.cur.cursor_visible) "true" else "false", if (p.cur.alt_screen) "true" else "false", p.cur.cols, p.cur.rows,
            }) catch "{\"ok\":true}\n";
        } else if (std.mem.eql(u8, trimmed, "read") or std.mem.startsWith(u8, trimmed, "read ")) {
            // `read [pane_id] [scrollback_lines]` -> plain UTF-8 screen text
            var pid: u32 = self.activePaneId() orelse 0;
            var sb_lines: usize = 0;
            if (std.mem.startsWith(u8, trimmed, "read ")) {
                var it = std.mem.tokenizeAny(u8, trimmed["read ".len..], " \t");
                if (it.next()) |s_id| pid = std.fmt.parseInt(u32, s_id, 10) catch 0;
                if (it.next()) |s_sb| sb_lines = std.fmt.parseInt(usize, s_sb, 10) catch 0;
            }
            const p = self.findPane(pid) orelse return "{\"ok\":false,\"error\":\"no-pane\"}\n";
            const n = p.readPlainText(sb_lines, reply_buf);
            // An empty reply would reach the caller as a daemon that hung up (NoReply).
            return if (n == 0) "\n" else reply_buf[0..n];
        } else if (std.mem.startsWith(u8, trimmed, "hints ") or std.mem.eql(u8, trimmed, "hints")) {
            const pid: u32 = if (std.mem.startsWith(u8, trimmed, "hints "))
                (std.fmt.parseInt(u32, std.mem.trim(u8, trimmed["hints ".len..], " \t"), 10) catch 0)
            else
                (self.activePaneId() orelse 0);
            const p = self.findPane(pid) orelse return "{\"ok\":false,\"error\":\"no-pane\"}\n";
            _ = p.publishIfDue(nowMs());
            var surface: vt_pane.SurfaceText = undefined;
            var matches: [limits.hints_max]hints.HintMatch = undefined;
            var text_buf: [sgtg2.MAX_CELLS]u8 = undefined;
            const n = if (p.readSurface(&surface)) hints.extract(&surface, &matches, &text_buf) else 0;
            return hints.writeReply(reply_buf, p.id, matches[0..n]);
        } else if (std.mem.startsWith(u8, trimmed, "pair.open ")) {
            // `pair.open <owner_id> <rows> [--] <exe> [args...]`
            var it = std.mem.tokenizeAny(u8, trimmed["pair.open ".len..], " \t");
            const owner_s = it.next() orelse return "{\"ok\":false,\"error\":\"usage\"}\n";
            const rows_s = it.next() orelse return "{\"ok\":false,\"error\":\"usage\"}\n";
            const owner_id = std.fmt.parseInt(u32, owner_s, 10) catch return "{\"ok\":false,\"error\":\"bad-owner\"}\n";
            const rows = std.fmt.parseInt(u16, rows_s, 10) catch return "{\"ok\":false,\"error\":\"bad-rows\"}\n";
            var argv: [8][]const u8 = undefined;
            var argc: usize = 0;
            while (it.next()) |tok| {
                if (argc == 0 and std.mem.eql(u8, tok, "--")) continue;
                if (argc < argv.len) {
                    argv[argc] = tok;
                    argc += 1;
                }
            }
            if (argc == 0) return "{\"ok\":false,\"error\":\"missing-cmd\"}\n";
            const pair_id = self.createPairPane(owner_id, rows, argv[0..argc]) catch |e| {
                return std.fmt.bufPrint(reply_buf, "{{\"ok\":false,\"error\":\"{s}\"}}\n", .{@errorName(e)}) catch "{\"ok\":false}\n";
            };
            return std.fmt.bufPrint(reply_buf, "{{\"ok\":true,\"pane_id\":{d},\"owner_id\":{d},\"rows\":{d}}}\n", .{ pair_id, owner_id, rows }) catch "{\"ok\":true}\n";
        } else if (std.mem.startsWith(u8, trimmed, "pair.rows ")) {
            // `pair.rows <pair_id> <rows>`
            var it = std.mem.tokenizeAny(u8, trimmed["pair.rows ".len..], " \t");
            const id_s = it.next() orelse return "{\"ok\":false,\"error\":\"usage\"}\n";
            const rows_s = it.next() orelse return "{\"ok\":false,\"error\":\"usage\"}\n";
            const pid = std.fmt.parseInt(u32, id_s, 10) catch return "{\"ok\":false,\"error\":\"bad-id\"}\n";
            const rows = std.fmt.parseInt(u16, rows_s, 10) catch return "{\"ok\":false,\"error\":\"bad-rows\"}\n";
            const p = self.findPane(pid) orelse return "{\"ok\":false,\"error\":\"no-pane\"}\n";
            if (p.pair_owner_id == 0) return "{\"ok\":false,\"error\":\"not-pair\"}\n";
            p.pair_rows = std.math.clamp(rows, 2, 64);
            self.reconcileNow(false);
            return std.fmt.bufPrint(reply_buf, "{{\"ok\":true,\"pane_id\":{d},\"rows\":{d}}}\n", .{ pid, p.pair_rows }) catch "{\"ok\":true}\n";
        } else if (std.mem.startsWith(u8, trimmed, "pair.focus ")) {
            // `pair.focus <pane_id>` (focuses either owner or its bottom pair pane)
            const pid = std.fmt.parseInt(u32, std.mem.trim(u8, trimmed["pair.focus ".len..], " \t"), 10) catch return "{\"ok\":false,\"error\":\"bad-id\"}\n";
            const p = self.findPane(pid) orelse return "{\"ok\":false,\"error\":\"no-pane\"}\n";
            const tab_owner = if (p.pair_owner_id != 0) p.pair_owner_id else pid;
            if (self.findTabIndex(tab_owner)) |idx| {
                self.strip.active = idx;
            }
            self.noteFocus(pid, true);
            self.reconcile_focus_pane = pid;
            self.reconcileNow(true);
            return std.fmt.bufPrint(reply_buf, "{{\"ok\":true,\"pane_id\":{d}}}\n", .{pid}) catch "{\"ok\":true}\n";
        } else if (std.mem.startsWith(u8, trimmed, "pair.close ")) {
            // `pair.close <pair_or_owner_id>`
            const pid = std.fmt.parseInt(u32, std.mem.trim(u8, trimmed["pair.close ".len..], " \t"), 10) catch return "{\"ok\":false,\"error\":\"bad-id\"}\n";
            if (self.destroyPairPane(pid)) {
                return std.fmt.bufPrint(reply_buf, "{{\"ok\":true,\"pane_id\":{d}}}\n", .{pid}) catch "{\"ok\":true}\n";
            }
            if (self.findPairForOwner(pid)) |pr| {
                const pair_id = pr.id;
                _ = self.destroyPairPane(pair_id);
                return std.fmt.bufPrint(reply_buf, "{{\"ok\":true,\"pane_id\":{d}}}\n", .{pair_id}) catch "{\"ok\":true}\n";
            }
            return "{\"ok\":false,\"error\":\"no-pair\"}\n";
        } else if (std.mem.startsWith(u8, trimmed, "phone.ack ")) {
            // `phone.ack <pane_id> <gen>` -> feed PhoneClient.onAck
            var it = std.mem.tokenizeAny(u8, trimmed["phone.ack ".len..], " \t");
            const id_s = it.next() orelse return "{\"ok\":false,\"error\":\"usage\"}\n";
            const gen_s = it.next() orelse return "{\"ok\":false,\"error\":\"usage\"}\n";
            const pid = std.fmt.parseInt(u32, id_s, 10) catch return "{\"ok\":false,\"error\":\"bad-id\"}\n";
            const gen = std.fmt.parseInt(u64, gen_s, 10) catch return "{\"ok\":false,\"error\":\"bad-gen\"}\n";
            const p = self.findPane(pid) orelse return "{\"ok\":false,\"error\":\"no-pane\"}\n";
            p.phone_ack_used = true;
            p.phone_client.onAck(gen);
            for (&self.phone_subs) |*sub| {
                if (sub.used and sub.pane_id == pid) sub.client.onAck(gen);
            }
            return std.fmt.bufPrint(reply_buf, "{{\"ok\":true,\"pane_id\":{d},\"acked_gen\":{d}}}\n", .{ p.id, gen }) catch "{\"ok\":true}\n";
        } else if (std.mem.startsWith(u8, trimmed, "phone.frame ")) {
            // `phone.frame <pane_id> [ack_gen]`
            var it = std.mem.tokenizeAny(u8, trimmed["phone.frame ".len..], " \t");
            const id_s = it.next() orelse return "{\"ok\":false,\"error\":\"usage\"}\n";
            const pid = std.fmt.parseInt(u32, id_s, 10) catch 0;
            const p = self.findPane(pid) orelse return "{\"ok\":false,\"error\":\"no-pane\"}\n";
            if (it.next()) |ack_s| {
                if (std.fmt.parseInt(u64, ack_s, 10)) |ack_gen| {
                    p.phone_ack_used = true;
                    p.phone_client.onAck(ack_gen);
                } else |_| {}
            }
            _ = p.publishIfDue(nowMs());
            const sl = p.slab_ro orelse return "{\"ok\":false,\"error\":\"no-slab\"}\n";
            const cur_gen = @max(@atomicLoad(u64, &sl.hdr.pub_gen, .acquire), 1);
            var bin_buf: [32768]u8 = undefined;
            if (p.phone_ack_used) {
                if (cur_gen > p.phone_client.sync.server_gen) {
                    p.phone_client.onPaneUpdated(cur_gen, @splat(std.math.maxInt(u64)), p.phone_client.sync.server_gen == 0);
                }
                const frame = p.phone_client.buildNextFrame(sl, p.phoneState(), &bin_buf) orelse {
                    return std.fmt.bufPrint(reply_buf, "{{\"ok\":true,\"pane_id\":{d},\"held\":true}}\n", .{p.id}) catch "{\"ok\":true,\"held\":true}\n";
                };
                var b64_buf: [49152]u8 = undefined;
                const b64 = std.base64.standard.Encoder.encode(&b64_buf, frame);
                return std.fmt.bufPrint(reply_buf, "{{\"ok\":true,\"pane_id\":{d},\"delta_b64\":\"{s}\"}}\n", .{ p.id, b64 }) catch "{\"ok\":false}\n";
            }
            // Stateless caller: emit full keyframe snapshot for backwards compatibility
            var pc: phone.PhoneClient = .{ .pane_id = @intCast(p.id) };
            pc.onPaneUpdated(cur_gen, @splat(std.math.maxInt(u64)), true);
            const frame = pc.buildNextFrame(sl, p.phoneState(), &bin_buf) orelse return "{\"ok\":false,\"error\":\"empty\"}\n";
            var b64_buf: [49152]u8 = undefined;
            const b64 = std.base64.standard.Encoder.encode(&b64_buf, frame);
            return std.fmt.bufPrint(reply_buf, "{{\"ok\":true,\"pane_id\":{d},\"delta_b64\":\"{s}\"}}\n", .{ p.id, b64 }) catch "{\"ok\":false}\n";
        } else if (std.mem.eql(u8, trimmed, "pane.edit_scrollback") or std.mem.startsWith(u8, trimmed, "pane.edit_scrollback ") or std.mem.eql(u8, trimmed, "mx.leader.e")) {
            // `pane.edit_scrollback [pane_id]` (Alt+Space e sends `mx.leader.e`)
            const pid: u32 = if (std.mem.startsWith(u8, trimmed, "pane.edit_scrollback "))
                (std.fmt.parseInt(u32, std.mem.trim(u8, trimmed["pane.edit_scrollback ".len..], " \t"), 10) catch return "{\"ok\":false,\"error\":\"bad-id\"}\n")
            else
                (self.activePaneId() orelse return "{\"ok\":false,\"error\":\"no-pane\"}\n");
            if (self.findPane(pid) == null) return "{\"ok\":false,\"error\":\"no-pane\"}\n";
            const id = self.editScrollback(pid) catch |e| {
                return std.fmt.bufPrint(reply_buf, "{{\"ok\":false,\"error\":\"{s}\"}}\n", .{@errorName(e)}) catch "{\"ok\":false}\n";
            };
            return std.fmt.bufPrint(reply_buf, "{{\"ok\":true,\"pane_id\":{d},\"source\":{d},\"active\":{d}}}\n", .{ id, pid, self.strip.active }) catch "{\"ok\":true}\n";
        } else if (std.mem.eql(u8, trimmed, "reload") or std.mem.eql(u8, trimmed, "exec-reload") or std.mem.startsWith(u8, trimmed, "reload ")) {
            const target = if (std.mem.startsWith(u8, trimmed, "reload ")) std.mem.trim(u8, trimmed[7..], " ") else "";
            if (self.acceptReloadTarget(target, reply_buf)) |refusal| return refusal;
            self.life = lifecycle.reload_request(self.life);
            return "{\"ok\":true,\"reloading\":true}\n";
        }
        return "{\"ok\":false,\"error\":\"unknown-command\"}\n";
    }

    fn addWaiter(self: *Daemon, cfd: i32, args: []const u8, t_ms: i64) bool {
        var it = std.mem.tokenizeAny(u8, args, " \t");
        const ms = std.fmt.parseInt(u32, it.next() orelse return false, 10) catch return false;
        const kind = it.next() orelse return false;
        const slot = for (&self.waiters) |*w| {
            if (!w.used) break w;
        } else return false;
        var w: Waiter = .{ .used = true, .fd = cfd, .deadline_ms = t_ms + ms };
        if (std.mem.eql(u8, kind, "text")) {
            w.kind = .text;
            w.pane_id = std.fmt.parseInt(u32, it.next() orelse return false, 10) catch return false;
            const enc = it.next() orelse return false;
            const dec = std.base64.standard.Decoder;
            const n = dec.calcSizeForSlice(enc) catch return false;
            if (n == 0 or n > w.needle.len) return false;
            dec.decode(w.needle[0..n], enc) catch return false;
            w.needle_len = n;
        } else if (std.mem.eql(u8, kind, "wayland") or std.mem.eql(u8, kind, "reloads")) {
            w.kind = if (kind[0] == 'w') .wayland else .reloads;
            w.arg = std.fmt.parseInt(u32, it.next() orelse return false, 10) catch return false;
        } else if (std.mem.eql(u8, kind, "settled")) {
            w.kind = .settled;
        } else return false;
        slot.* = w;
        return true;
    }

    fn checkWaiters(self: *Daemon, t_ms: i64) void {
        var text_buf: [65536]u8 = undefined;
        for (&self.waiters) |*w| {
            if (!w.used) continue;
            const met = switch (w.kind) {
                .text => if (self.findPane(w.pane_id)) |p|
                    std.mem.indexOf(u8, text_buf[0..p.readPlainText(200, &text_buf)], w.needle[0..w.needle_len]) != null
                else {
                    w.finish("{\"ok\":false,\"error\":\"no-pane\"}\n");
                    continue;
                },
                .wayland => self.waylandLive() == (w.arg != 0),
                .reloads => self.life.generation >= w.arg,
                // segel has a window for every pane and has applied the last reconcile.
                .settled => self.waylandLive() and !self.life.reconcile_due and !self.segel.unsettled,
            };
            if (met) {
                w.finish("{\"ok\":true}\n");
            } else if (t_ms >= w.deadline_ms) {
                w.finish("{\"ok\":false,\"error\":\"timeout\"}\n");
            }
        }
    }

    pub fn addPhoneSubscriber(self: *Daemon, cfd: i32, pane_id: u32) bool {
        const p = self.findPane(pane_id) orelse return false;
        for (&self.phone_subs) |*sub| {
            if (!sub.used) {
                sub.* = .{
                    .used = true,
                    .fd = cfd,
                    .pane_id = pane_id,
                    .client = .{ .pane_id = @truncate(pane_id) },
                };
                self.pushPhoneSubFrame(sub, p, true);
                return true;
            }
        }
        return false;
    }

    fn pushPhoneSubFrame(self: *Daemon, sub: *PhoneSub, p: *vt_pane.Pane, force_keyframe: bool) void {
        _ = self;
        const sl = p.slab_ro orelse return;
        const state = p.phoneState();
        const cur_gen = @max(@atomicLoad(u64, &sl.hdr.pub_gen, .acquire), 1);
        const new_grid = force_keyframe or sl != sub.last_slab or cur_gen != sub.last_seen_gen;
        if (new_grid or sub.client.owes_confirm or !std.meta.eql(state, sub.last_state)) {
            var row_dirty: [8]u64 = @splat(0);
            var full = new_grid;
            // A slab records the rows of its last publish only, so they are the whole
            // difference only when that publish directly follows the one sent before.
            if (new_grid and !force_keyframe and sl == sub.last_slab and cur_gen == sub.last_seen_gen +% 1) {
                if (sgtg2.beginRead(sl)) |snap| if (snap.meta.frame_gen == cur_gen) {
                    row_dirty = snap.meta.row_dirty;
                    full = (snap.meta.flags & sgtg2.FLAG_FULL_DAMAGE) != 0;
                };
            }
            // A native program's slab counts from its own start, and a state change has no
            // publish at all, while the phone takes only rising generations.
            sub.client.onPaneUpdated(@max(cur_gen, sub.client.sync.server_gen + 1), row_dirty, full);
            sub.last_seen_gen = cur_gen;
            sub.last_slab = sl;
            sub.last_state = state;
        }
        var bin_buf: [32768]u8 = undefined;
        const frame = sub.client.buildNextFrame(sl, state, &bin_buf) orelse return;
        const hdr: sgtg2.MsgHeader = .{
            .opcode = @intFromEnum(sgtg2.KajOp.phone_delta),
            .payload_len = @intCast(frame.len),
            .req_id = sub.client.sync.last_input_seq,
        };
        sgtg2.sendMsgWithFds(sub.fd, hdr, frame, &.{}) catch |err| {
            if (err != error.WouldBlock) sub.close();
        };
    }

    /// Send every subscriber what changed on its pane since its last frame.
    pub fn streamPhoneSubs(self: *Daemon) void {
        for (&self.phone_subs) |*sub| {
            if (!sub.used) continue;
            if (self.findPane(sub.pane_id)) |p| self.pushPhoneSubFrame(sub, p, false) else sub.close();
        }
    }

    pub fn handlePhoneSubInput(self: *Daemon, sub: *PhoneSub) void {
        if (sub.fd < 0) return;
        const avail = sub.rx_buf.len - sub.rx_len;
        if (avail == 0) {
            sub.rx_len = 0;
        }
        const rc = linux.read(sub.fd, sub.rx_buf[sub.rx_len..].ptr, sub.rx_buf.len - sub.rx_len);
        const s: isize = @bitCast(rc);
        if (s == 0) {
            sub.close();
            return;
        }
        if (s < 0) {
            const e = linux.errno(rc);
            if (e != .AGAIN and e != .INTR) sub.close();
            return;
        }
        sub.rx_len += @intCast(s);

        // Support both binary SGTG v2 frames (KajOp.phone_sub ACK / KajOp.phone_input)
        // and line-based `ack <gen>\n` / `phone.ack <id> <gen>\n`.
        var consumed: usize = 0;
        while (consumed < sub.rx_len) {
            const rem = sub.rx_buf[consumed..sub.rx_len];
            // A header can hold '\n' (a payload of 10 bytes: one typed character), so a cut one
            // is told from a line by its first byte, which no line starts with.
            if (rem[0] == sgtg2.MSG_MAGIC & 0xFF) {
                if (rem.len < @sizeOf(sgtg2.MsgHeader)) break;
                if (std.mem.readInt(u16, rem[0..2], .little) != sgtg2.MSG_MAGIC) {
                    sub.close();
                    return;
                }
                var hdr: sgtg2.MsgHeader = undefined;
                @memcpy(std.mem.asBytes(&hdr), rem[0..@sizeOf(sgtg2.MsgHeader)]);
                const total = @sizeOf(sgtg2.MsgHeader) + hdr.payload_len;
                if (total > sub.rx_buf.len) {
                    sub.close();
                    return;
                }
                if (rem.len < total) break;
                const payload = rem[@sizeOf(sgtg2.MsgHeader)..total];
                if (hdr.opcode == @intFromEnum(sgtg2.KajOp.phone_sub)) {
                    sub.client.onAck(hdr.req_id);
                } else if (hdr.opcode == @intFromEnum(sgtg2.KajOp.phone_input)) {
                    if (self.findPane(sub.pane_id)) |p| {
                        if ((hdr.req_id & sgtg2.KAJ_INPUT_WITH_SEQ) == 0) {
                            p.writeInput(payload);
                        } else if (sgtg2.readPhoneInputSeq(payload)) |in| {
                            sub.client.applyInput(p, in);
                        } else |_| {}
                    }
                }
                consumed += total;
            } else if (std.mem.indexOfScalar(u8, rem, '\n')) |nl| {
                const line = std.mem.trim(u8, rem[0..nl], " \t\r");
                if (std.mem.startsWith(u8, line, "ack ")) {
                    if (std.fmt.parseInt(u64, std.mem.trim(u8, line["ack ".len..], " \t"), 10)) |g| {
                        sub.client.onAck(g);
                    } else |_| {}
                } else if (std.mem.startsWith(u8, line, "phone.ack ")) {
                    var it = std.mem.tokenizeAny(u8, line["phone.ack ".len..], " \t");
                    _ = it.next();
                    if (it.next()) |gs| {
                        if (std.fmt.parseInt(u64, gs, 10)) |g| sub.client.onAck(g) else |_| {}
                    }
                }
                consumed += nl + 1;
            } else {
                break;
            }
        }
        if (consumed > 0) {
            const left = sub.rx_len - consumed;
            if (left > 0) std.mem.copyForwards(u8, sub.rx_buf[0..left], sub.rx_buf[consumed..sub.rx_len]);
            sub.rx_len = left;
        }
        if (sub.used) {
            if (self.findPane(sub.pane_id)) |p| self.pushPhoneSubFrame(sub, p, false);
        }
    }

    fn freeCtlClient(self: *const Daemon) enum { none, some, all } {
        var used: usize = 0;
        for (&self.ctl_clients) |*c| used += @intFromBool(c.fd >= 0);
        return if (used == 0) .all else if (used == ctl_clients_max) .none else .some;
    }

    fn allocCtlSlot(self: *Daemon) ?*CtlClient {
        for (&self.ctl_clients) |*c| {
            if (c.fd < 0) return c;
        }
        return null;
    }

    pub fn acceptCtl(self: *Daemon, reply_buf: []u8, t_ms: i64) void {
        while (self.life.reload != .requested) {
            const slot = self.allocCtlSlot() orelse break;
            const cfd_rc = linux.accept4(self.listen_fd, null, null, linux.SOCK.NONBLOCK | linux.SOCK.CLOEXEC);
            const cfd_s: isize = @bitCast(cfd_rc);
            if (cfd_s < 0) {
                if (linux.errno(cfd_rc) == .INTR) continue;
                break;
            }
            const cfd: i32 = @intCast(cfd_s);
            sgtg2.verifyPeerUid(cfd) catch {
                _ = linux.close(cfd);
                continue;
            };
            slot.* = .{ .fd = cfd, .deadline_ms = t_ms + ctl_request_ms };
            self.stepCtlClient(slot, reply_buf, t_ms, linux.POLL.IN);
        }
    }

    fn queueCtlReply(self: *Daemon, c: *CtlClient, reply: []const u8) void {
        var off: usize = 0;
        while (off < reply.len) {
            const rc = linux.write(c.fd, reply[off..].ptr, reply.len - off);
            const s: isize = @bitCast(rc);
            if (s > 0) {
                off += @intCast(s);
                continue;
            }
            if (s < 0 and linux.errno(rc) == .INTR) continue;
            if (s < 0 and linux.errno(rc) == .AGAIN) {
                const rem = reply[off..];
                const copy = self.gpa.dupe(u8, rem) catch {
                    c.close(self.gpa);
                    return;
                };
                if (c.tx_buf.len > 0) self.gpa.free(c.tx_buf);
                c.tx_buf = copy;
                c.tx_off = 0;
                c.tx_len = copy.len;
                return;
            }
            c.close(self.gpa);
            return;
        }
        c.close(self.gpa);
    }

    fn flushCtlTx(self: *Daemon, c: *CtlClient) void {
        while (c.tx_off < c.tx_len) {
            const rc = linux.write(c.fd, c.tx_buf[c.tx_off..].ptr, c.tx_len - c.tx_off);
            const s: isize = @bitCast(rc);
            if (s > 0) {
                c.tx_off += @intCast(s);
                continue;
            }
            if (s < 0 and linux.errno(rc) == .INTR) continue;
            if (s < 0 and linux.errno(rc) == .AGAIN) return;
            c.close(self.gpa);
            return;
        }
        c.close(self.gpa);
    }

    fn dispatchCtlRequest(self: *Daemon, c: *CtlClient, raw_req: []const u8, reply_buf: []u8, t_ms: i64) void {
        const req = std.mem.trim(u8, raw_req, " \t\r\n");
        if (std.mem.eql(u8, req, "scrollback.fd") or std.mem.startsWith(u8, req, "scrollback.fd ")) {
            const pid: u32 = if (std.mem.startsWith(u8, req, "scrollback.fd "))
                (std.fmt.parseInt(u32, std.mem.trim(u8, req["scrollback.fd ".len..], " \t"), 10) catch 0)
            else
                (self.activePaneId() orelse 0);
            const p = self.findPane(pid) orelse {
                self.queueCtlReply(c, "{\"ok\":false,\"error\":\"no-pane\"}\n");
                return;
            };
            const exp = p.exportScrollbackMemfd(self.gpa) catch {
                self.queueCtlReply(c, "{\"ok\":false,\"error\":\"memfd-failed\"}\n");
                return;
            };
            defer _ = linux.close(exp.fd);
            const reply = std.fmt.bufPrint(reply_buf, "{{\"ok\":true,\"pane_id\":{d},\"bytes\":{d}}}\n", .{ p.id, exp.len }) catch "{\"ok\":true}\n";
            const sent = sendBytesWithFd(c.fd, reply, exp.fd);
            if (sent > 0 and @as(usize, @intCast(sent)) < reply.len) {
                self.queueCtlReply(c, reply[@intCast(sent)..]);
            } else {
                c.close(self.gpa);
            }
        } else if (std.mem.startsWith(u8, req, "wait ")) {
            if (self.addWaiter(c.fd, req["wait ".len..], t_ms)) {
                c.detachFd(self.gpa);
                return;
            }
            self.queueCtlReply(c, "{\"ok\":false,\"error\":\"usage: wait <ms> text <pane> <base64> | wayland <0|1> | reloads <n> | settled\"}\n");
        } else if (std.mem.startsWith(u8, req, "phone.sub ")) {
            const pid = std.fmt.parseInt(u32, std.mem.trim(u8, req["phone.sub ".len..], " \t"), 10) catch 0;
            if (self.addPhoneSubscriber(c.fd, pid)) {
                c.detachFd(self.gpa);
                return;
            }
            self.queueCtlReply(c, "{\"ok\":false,\"error\":\"sub-failed\"}\n");
        } else if (ctl_args.after(req, "window.new")) |args| {
            self.windowNew(c, args, reply_buf);
        } else {
            const reply = self.handleCtlCommand(raw_req, reply_buf);
            self.queueCtlReply(c, reply);
        }
    }

    /// Drive one ctl client according to its poll readiness (`POLL.IN`/`POLL.OUT`/`POLL.HUP`/`POLL.ERR`).
    pub fn stepCtlClient(self: *Daemon, c: *CtlClient, reply_buf: []u8, t_ms: i64, revents: i16) void {
        if (c.fd < 0) return;
        if (c.hasPendingTx()) {
            if ((revents & (linux.POLL.ERR | linux.POLL.HUP)) != 0) {
                c.close(self.gpa);
                return;
            }
            if ((revents & linux.POLL.OUT) != 0) self.flushCtlTx(c);
            return;
        }
        if ((revents & linux.POLL.ERR) != 0 and (revents & linux.POLL.IN) == 0) {
            c.close(self.gpa);
            return;
        }
        if ((revents & (linux.POLL.IN | linux.POLL.HUP)) == 0) return;

        if (c.rx_buf.len == 0) {
            c.rx_buf = self.gpa.alloc(u8, ctl_rx_cap) catch {
                c.close(self.gpa);
                return;
            };
        }
        var eof = false;
        while (c.rx_len < c.rx_buf.len) {
            const rc = linux.read(c.fd, c.rx_buf[c.rx_len..].ptr, c.rx_buf.len - c.rx_len);
            const s: isize = @bitCast(rc);
            if (s > 0) {
                c.rx_len += @intCast(s);
                if (std.mem.indexOfScalar(u8, c.rx_buf[0..c.rx_len], '\n') != null) break;
                continue;
            }
            if (s == 0) {
                eof = true;
                break;
            }
            const e = linux.errno(rc);
            if (e == .INTR) continue;
            if (e == .AGAIN) break;
            c.close(self.gpa);
            return;
        }

        if (std.mem.indexOfScalar(u8, c.rx_buf[0..c.rx_len], '\n')) |nl| {
            self.dispatchCtlRequest(c, c.rx_buf[0..nl], reply_buf, t_ms);
        } else if (eof) {
            if (c.rx_len == 0) {
                c.close(self.gpa);
            } else {
                self.dispatchCtlRequest(c, c.rx_buf[0..c.rx_len], reply_buf, t_ms);
            }
        } else if (c.rx_len == c.rx_buf.len) {
            self.queueCtlReply(c, "{\"ok\":false,\"error\":\"request-too-large\"}\n");
        } else if ((revents & linux.POLL.HUP) != 0 and c.rx_len == 0) {
            c.close(self.gpa);
        }
    }

    fn run(self: *Daemon) !void {
        var sa = std.mem.zeroes(linux.Sigaction);
        sa.handler = .{ .handler = handleSignal };
        _ = linux.sigaction(linux.SIG.TERM, &sa, null);
        _ = linux.sigaction(linux.SIG.INT, &sa, null);
        // Ignore SIGPIPE so closed client sockets never kill the daemon
        var ign = std.mem.zeroes(linux.Sigaction);
        ign.handler = .{ .handler = linux.SIG.IGN };
        _ = linux.sigaction(linux.SIG.PIPE, &ign, null);
        // Scripts that start a server wait for this line instead of retrying ctl; a build
        // that took over by exec-reload prints it again.
        std.debug.print("kaj: listening on {s}\n", .{std.mem.sliceTo(&self.sock_path, 0)});

        var sdir_buf: [256]u8 = undefined;
        const sdir = stateDir(&sdir_buf);

        const max_pfds = 3 * limits.panes_max + limits.phone_clients_max + ctl_clients_max + 8;
        var pfds: [max_pfds]linux.pollfd = undefined;
        var pfd_idx: [max_pfds]usize = undefined;
        var reply_buf: [65536]u8 = undefined;

        while (!stop_requested.load(.acquire)) {
            var nfds: usize = 0;

            // Slot 0: kaj.sock control listener
            // A full table or a pending reload leaves new clients in the backlog.
            var ctl_slot: ?usize = null;
            if (self.life.reload != .requested and self.freeCtlClient() != .none) {
                ctl_slot = nfds;
                pfds[nfds] = .{ .fd = self.listen_fd, .events = linux.POLL.IN, .revents = 0 };
                nfds += 1;
            }
            var ctl_client_slots: [ctl_clients_max]?usize = @splat(null);
            for (&self.ctl_clients, 0..) |*c, ci| {
                if (c.fd >= 0) {
                    ctl_client_slots[ci] = nfds;
                    pfds[nfds] = .{
                        .fd = c.fd,
                        .events = if (c.hasPendingTx()) linux.POLL.OUT else linux.POLL.IN,
                        .revents = 0,
                    };
                    nfds += 1;
                }
            }

            // Pending non-blocking segel reconcile reply socket
            var reconcile_slot: ?usize = null;
            if (self.segel.reconcile_fd >= 0) {
                reconcile_slot = nfds;
                pfds[nfds] = .{ .fd = self.segel.reconcile_fd, .events = linux.POLL.IN, .revents = 0 };
                nfds += 1;
            }

            // Optional Wayland display & repeat timer
            var wl_slot: ?usize = null;
            var rep_slot: ?usize = null;
            var coast_slot: ?usize = null;
            if (self.wl) |*wl| {
                if (wl.fd >= 0) {
                    wl_slot = nfds;
                    pfds[nfds] = .{ .fd = wl.fd, .events = linux.POLL.IN, .revents = 0 };
                    nfds += 1;
                }
                if (wl.repeat_tfd >= 0) {
                    rep_slot = nfds;
                    pfds[nfds] = .{ .fd = wl.repeat_tfd, .events = linux.POLL.IN, .revents = 0 };
                    nfds += 1;
                }
                if (wl.coast_tfd >= 0) {
                    coast_slot = nfds;
                    pfds[nfds] = .{ .fd = wl.coast_tfd, .events = linux.POLL.IN, .revents = 0 };
                    nfds += 1;
                }
            }

            // Active pane PTY master fds
            const pty_start = nfds;
            for (&self.panes, 0..) |*p, pi| {
                if (p.used and p.pty_master_fd >= 0 and !p.pty_hung_up and nfds < pfds.len) {
                    pfds[nfds] = .{ .fd = p.pty_master_fd, .events = linux.POLL.IN, .revents = 0 };
                    pfd_idx[nfds] = pi;
                    nfds += 1;
                }
            }
            const pty_end = nfds;

            // Active pane native_ctrl_fd (KAJ_NATIVE_FD) sockets, and the processes that bound a slab
            const native_start = nfds;
            for (&self.panes, 0..) |*p, pi| {
                for ([_]i32{ p.native_ctrl_fd, p.binder_pidfd }) |fd| {
                    if (p.used and fd >= 0 and nfds < pfds.len) {
                        pfds[nfds] = .{ .fd = fd, .events = linux.POLL.IN, .revents = 0 };
                        pfd_idx[nfds] = pi;
                        nfds += 1;
                    }
                }
            }
            const native_end = nfds;

            // Streaming phone subscribers
            const phone_start = nfds;
            for (&self.phone_subs, 0..) |*sub, si| {
                if (sub.used and sub.fd >= 0 and nfds < pfds.len) {
                    pfds[nfds] = .{ .fd = sub.fd, .events = linux.POLL.IN, .revents = 0 };
                    pfd_idx[nfds] = si;
                    nfds += 1;
                }
            }
            const phone_end = nfds;

            _ = linux.poll(&pfds, nfds, 30);
            const t_ms = nowMs();
            _ = self.copy.running(); // reaps it

            // 1. Wayland display + repeat timer
            if (wl_slot) |ws| {
                if ((pfds[ws].revents & (linux.POLL.IN | linux.POLL.HUP | linux.POLL.ERR)) != 0) {
                    if (self.wl) |*wl| wl.dispatch();
                }
            }
            if (rep_slot) |rs| {
                if ((pfds[rs].revents & linux.POLL.IN) != 0) {
                    if (self.wl) |*wl| wl.handleRepeatTimer();
                }
            }
            if (coast_slot) |cs| {
                if ((pfds[cs].revents & linux.POLL.IN) != 0) {
                    if (self.wl) |*wl| wl.handleCoastTimer();
                }
            }
            self.handleWaylandEvents();
            self.noticeDesktopLoss();

            // 2. PTY output drains -> Malm VT500 -> Kitty gfx uploads -> SGTG v2 publish
            var closed_panes: [limits.panes_max]u32 = undefined;
            var closed_n: usize = 0;
            for (pty_start..pty_end) |fi| {
                const rev = pfds[fi].revents;
                if (rev == 0) continue;
                const p = &self.panes[pfd_idx[fi]];
                if (!p.used) continue;
                var eof = false;
                _ = p.drainPty(t_ms, &eof);
                self.publishCopied(p);
                p.flushPendingImages(&self.segel);
                if (self.wl) |*wl| {
                    wl.syncPaneKeyMode(p.id, p.kittyKbFlags(), p.mode_app_cursor);
                    wl.syncPaneMouseMode(p.id, p.modeMouseTrack());
                }
                _ = p.publishIfDue(t_ms);
                if (p.standalone) {
                    // Its window lasts as long as its program, which reapStandalone watches.
                    p.pty_hung_up = eof;
                    continue;
                }
                if (eof or (rev & linux.POLL.HUP) != 0) {
                    if (p.pollExited() or eof) {
                        closed_panes[closed_n] = p.id;
                        closed_n += 1;
                    }
                }
            }

            // 2b. Native SGTG v2 control socketpair (KAJ_NATIVE_FD) messages
            for (native_start..native_end) |fi| {
                const rev = pfds[fi].revents;
                if (rev == 0) continue;
                const p = &self.panes[pfd_idx[fi]];
                if (!p.used) continue;
                _ = p.handleNativeControl(self.gpa, &self.segel, sdir, t_ms);
            }

            for (closed_panes[0..closed_n]) |pid| self.dropPane(pid);
            self.reapStandalone(t_ms);

            // 3. Flush DEC 2026 timed-out publishes & stream binary deltas to phone subscribers
            for (&self.panes) |*p| if (p.used) {
                p.flushPendingImages(&self.segel);
                p.reattachIfDue(&self.segel, t_ms);
                _ = p.publishIfDue(t_ms);
            };
            for (phone_start..phone_end) |fi| {
                const rev = pfds[fi].revents;
                if (rev == 0) continue;
                const sub = &self.phone_subs[pfd_idx[fi]];
                if (!sub.used) continue;
                if ((rev & (linux.POLL.HUP | linux.POLL.ERR)) != 0 and (rev & linux.POLL.IN) == 0) {
                    sub.close();
                } else if ((rev & linux.POLL.IN) != 0) {
                    self.handlePhoneSubInput(sub);
                }
            }
            self.streamPhoneSubs();

            // 4. Control socket requests (SO_PEERCRED uid-verified, non-blocking)
            for (&self.ctl_clients, 0..) |*c, ci| {
                if (c.fd < 0) continue;
                if (self.life.reload == .requested) c.deadline_ms = @min(c.deadline_ms, t_ms + ctl_reload_ms);
                if (ctl_client_slots[ci]) |slot| {
                    const rev = pfds[slot].revents;
                    if (rev != 0) self.stepCtlClient(c, &reply_buf, t_ms, rev);
                }
                if (c.fd >= 0 and t_ms >= c.deadline_ms) c.close(self.gpa);
            }
            if (ctl_slot) |cs| if ((pfds[cs].revents & linux.POLL.IN) != 0) {
                self.acceptCtl(&reply_buf, t_ms);
            };

            if (self.segel.reconcile_fd >= 0) {
                const ready = if (reconcile_slot) |rs| pfds[rs].revents != 0 else false;
                if (ready or t_ms >= self.segel.reconcile_deadline_ms) {
                    if (self.segel.pollReconcileReply(t_ms, true) != .pending) {
                        self.finishReconcileAttempt(t_ms);
                    }
                }
            }

            self.checkWaiters(t_ms);

            // An accepted client would lose its answer at exec, so each is served first;
            // later ones wait in the listener's backlog for the new build.
            if (self.life.reload == .requested and self.freeCtlClient() == .all) self.performExecReload();

            // 5. Delayed atomic segel tab reconciliation (coalesces rapid map/create bursts)
            if (self.life.reconcile_due and t_ms >= self.reconcile_due_ms) {
                self.reconcileNow(self.life.reconcile_raise);
            }

            // 6. Periodic foreground process title/cwd sync & child reaping (every 500ms)
            if (t_ms - self.last_meta_ms >= 500) {
                self.last_meta_ms = t_ms;
                self.reconnectDesktop(t_ms);
                var any_title_changed = false;
                var dead_ids: [limits.panes_max]u32 = undefined;
                var dead_n: usize = 0;
                for (&self.panes) |*p| {
                    if (!p.used or p.closing_by_ms != 0) continue;
                    if (!p.standalone and p.pollExited()) {
                        if (p.pair_owner_id == 0 and respawn.pinned(p.spawnArgv0())) {
                            if (p.respawn_at_ms == 0) {
                                switch (p.respawn_guard.onExit(t_ms - p.spawned_ms)) {
                                    .again => |d| p.respawn_at_ms = t_ms + d,
                                    .fallback => {
                                        p.respawnInPlace(t_ms, true);
                                        continue;
                                    },
                                }
                            }
                            if (t_ms >= p.respawn_at_ms) p.respawnInPlace(t_ms, false);
                            continue;
                        }
                        dead_ids[dead_n] = p.id;
                        dead_n += 1;
                        continue;
                    }
                    if (p.refreshProcessMeta()) {
                        if (!p.standalone) any_title_changed = true;
                        if (self.wl) |*wl| wl.setTitle(p.id, p.title());
                    }
                }
                for (dead_ids[0..dead_n]) |pid| self.dropPane(pid);
                if (any_title_changed) {
                    self.publishWindowsAndScheduleReconcile(false);
                }
                // Checkpoint as soon as a program reports a new way to resume it, so a
                // crash or power loss still brings the tab back. Closing a tab does not
                // checkpoint: at shutdown children die before kaj, and that would drop them.
                var resume_changed = false;
                for (&self.panes) |*p| {
                    if (p.used and p.resume_dirty) {
                        p.resume_dirty = false;
                        resume_changed = true;
                    }
                }
                if (resume_changed) self.saveCheckpoint();
            }
        }
    }
};

/// Headless and test daemons run with WAYLAND_DISPLAY empty and must never go looking
/// for the user's compositor.
fn wantsWayland() bool {
    const v = sys.getenv("WAYLAND_DISPLAY") orelse return false;
    return v.len > 0;
}

/// The store path of the running build, NUL-terminated in `buf`; 0 when unknown.
fn readSelfExe(buf: *[512]u8) usize {
    const rc = linux.readlinkat(linux.AT.FDCWD, "/proc/self/exe", buf, buf.len - 1);
    const s: isize = @bitCast(rc);
    if (s <= 0) return 0;
    buf[@intCast(s)] = 0;
    return @intCast(s);
}

fn say(comptime fmt: []const u8, args: anytype) void {
    var buf: [2048]u8 = undefined;
    const s = std.fmt.bufPrint(&buf, fmt, args) catch return;
    _ = linux.write(1, s.ptr, s.len);
}

fn jsonField(s: []const u8, comptime key: []const u8) ?[]const u8 {
    const pat = "\"" ++ key ++ "\":";
    const at = std.mem.indexOf(u8, s, pat) orelse return null;
    var rest = s[at + pat.len ..];
    if (rest.len > 0 and rest[0] == '"') {
        rest = rest[1..];
        return rest[0 .. std.mem.indexOfScalar(u8, rest, '"') orelse return null];
    }
    return rest[0 .. std.mem.indexOfAny(u8, rest, ",}") orelse rest.len];
}

/// The new build can only take the state if it was the one asked: the old daemon is
/// told which binary to exec, so `kaj reload` from a fresh profile moves it there.
/// Exit 0: the daemon now runs this build, or none runs. 1: this build refused the
/// state and the old one took it back. 2: no handoff is possible (the state layout
/// differs, or the daemon predates live reload); only a restart picks the build up,
/// and that brings tabs back from the checkpoint with fresh shells.
fn cmdReload() u8 {
    var own_buf: [512]u8 = @splat(0);
    const own = own_buf[0..readSelfExe(&own_buf)];
    var st_buf: [65536]u8 = undefined;
    const st = ctlRequest("status\n", &st_buf) catch {
        say("kaj: no server is running; the next one starts on this build\n", .{});
        return 0;
    };
    const exe = jsonField(st, "exe") orelse {
        say("kaj: the running server predates live reload; restart it once (Restart Kaj): tabs come back from the checkpoint, shells start fresh\n", .{});
        return 2;
    };
    if (std.mem.eql(u8, exe, own)) {
        say("kaj: already running {s}\n", .{own});
        return 0;
    }
    var mine: [16]u8 = undefined;
    _ = std.fmt.bufPrint(&mine, "{x:0>16}", .{reload.ABI}) catch unreachable;
    const theirs = jsonField(st, "abi") orelse "";
    if (!std.mem.eql(u8, theirs, &mine)) {
        say("kaj: {s} keeps its state in another layout (abi {s}, this build {s}); restart Kaj to pick it up: tabs come back from the checkpoint, shells start fresh\n", .{ exe, theirs, &mine });
        return 2;
    }
    const gen0 = std.fmt.parseInt(u32, jsonField(st, "reloads") orelse "0", 10) catch 0;
    var old_buf: [512]u8 = undefined;
    const old = old_buf[0..@min(exe.len, old_buf.len)];
    @memcpy(old, exe[0..old.len]);

    var req_buf: [600]u8 = undefined;
    const req = std.fmt.bufPrint(&req_buf, "reload {s}\n", .{own}) catch return 2;
    var reply_buf: [512]u8 = undefined;
    const reply = ctlRequest(req, &reply_buf) catch {
        say("kaj: the server stopped answering\n", .{});
        return 1;
    };
    if (std.mem.indexOf(u8, reply, "\"ok\":true") == null) {
        say("kaj: the server refused the reload: {s}", .{reply});
        return 2;
    }
    const deadline = nowMs() + 10_000;
    while (nowMs() < deadline) {
        var ts: linux.timespec = .{ .sec = 0, .nsec = 50 * std.time.ns_per_ms };
        _ = linux.nanosleep(&ts, null);
        const now = ctlRequest("status\n", &st_buf) catch continue;
        const gen = std.fmt.parseInt(u32, jsonField(now, "reloads") orelse "0", 10) catch 0;
        if (gen == gen0) continue;
        const exe_now = jsonField(now, "exe") orelse "";
        if (std.mem.eql(u8, exe_now, own)) {
            say("kaj: reloaded {s} -> {s}; tabs, shells and scrollback kept\n", .{ old, own });
            return 0;
        }
        say("kaj: {s} could not take the state, so {s} took it back; tabs and shells kept (its log says why)\n", .{ own, exe_now });
        return 1;
    }
    say("kaj: the server did not come back within 10 s\n", .{});
    return 1;
}

/// Exec the build that wrote `fd_s`'s state, which reads it by definition: the shells
/// survive a new build that cannot. Returns only if that exec fails too.
fn handBack(fallback: [:0]const u8, fd_s: [:0]const u8, err: anyerror) void {
    std.debug.print("kaj: this build cannot take the running state ({s}); handing it back to {s}\n", .{ @errorName(err), fallback });
    const argv = [_:null]?[*:0]const u8{ "kaj", "server", "--exec-reload", fd_s.ptr };
    _ = linux.execve(fallback.ptr, &argv, sys.environZ());
}

/// False when another server holds the lock.
fn tryLock(fd: i32) !bool {
    const rc = linux.flock(fd, linux_lock_ex_nb);
    return switch (linux.errno(rc)) {
        .SUCCESS => true,
        .AGAIN, .INTR => false,
        else => error.LockFailed,
    };
}

/// A starved machine can take over 10 s to save the tabs and exit, or to answer.
const claim_wait_ms = 60_000;
const linux_lock_ex_nb = 2 | 4; // LOCK_EX | LOCK_NB, which std does not name

/// Takes the server lock, once no server answers or still listens on the socket. The socket
/// is asked as well because the lock does not cover all of them: a build older than the lock
/// holds none, and $KAJ_SOCKET may name the socket of a server in another runtime directory.
/// A server on its way out holds both for a moment, so a restart waits for it. The lock file
/// is never unlinked: a second server could then lock a new file while the first holds the old.
fn claimServer(rdir: []const u8) !i32 {
    var path_buf: [300]u8 = undefined;
    const path = std.fmt.bufPrintSentinel(&path_buf, "{s}/kaj.lock", .{rdir}, 0) catch return error.PathTooLong;
    const fd_rc = linux.open(path, .{ .ACCMODE = .RDWR, .CREAT = true, .CLOEXEC = true }, 0o600);
    if (@as(isize, @bitCast(fd_rc)) < 0) return error.LockOpenFailed;
    const fd: i32 = @intCast(fd_rc);
    errdefer _ = linux.close(fd);
    const deadline = nowMs() + claim_wait_ms;
    var held = false;
    while (true) {
        if (!held) held = try tryLock(fd);
        var reply: [64]u8 = undefined;
        if (ctlRequestWithin(1000, "status\n", &reply)) |_| {
            return error.AlreadyRunning;
        } else |err| {
            if (held and err == error.NoServer) return fd;
        }
        if (nowMs() >= deadline) return error.ServerNotAnswering;
        var ts: linux.timespec = .{ .sec = 0, .nsec = 50 * std.time.ns_per_ms };
        _ = linux.nanosleep(&ts, null);
    }
}

fn runningPid(buf: []u8) []const u8 {
    var rdir_buf: [256]u8 = undefined;
    var path_buf: [300]u8 = undefined;
    const path = std.fmt.bufPrint(&path_buf, "{s}/kaj.pid", .{runtimeDir(&rdir_buf)}) catch return "unknown";
    const raw = checkpoint.readFileToBuf(path, buf) orelse return "unknown";
    return std.mem.trim(u8, raw, " \n");
}

fn ctlRequest(cmd: []const u8, out: []u8) ![]const u8 {
    return ctlRequestWithin(0, cmd, out);
}

/// Each socket call gives up after `ms`; 0 waits for as long as the server takes.
fn ctlRequestWithin(ms: u32, cmd: []const u8, out: []u8) ![]const u8 {
    var rdir_buf: [256]u8 = undefined;
    const rdir = runtimeDir(&rdir_buf);
    var sock_buf: [300]u8 = undefined;
    const sock_s = try resolveSocketPath(rdir, &sock_buf);
    const fd_rc = linux.socket(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.CLOEXEC, 0);
    if (@as(isize, @bitCast(fd_rc)) < 0) return error.SocketFailed;
    const fd: i32 = @intCast(fd_rc);
    defer _ = linux.close(fd);
    var addr: linux.sockaddr.un = .{ .family = linux.AF.UNIX, .path = @splat(0) };
    if (sock_s.len >= addr.path.len) return error.PathTooLong;
    @memcpy(addr.path[0..sock_s.len], sock_s);
    const patience: linux.timeval = .{ .sec = ms / 1000, .usec = (ms % 1000) * 1000 };
    for ([_]u32{ linux.SO.RCVTIMEO, linux.SO.SNDTIMEO }) |opt| {
        _ = linux.setsockopt(fd, linux.SOL.SOCKET, opt, std.mem.asBytes(&patience), @sizeOf(linux.timeval));
    }
    const conn_rc = linux.connect(fd, @ptrCast(&addr), @sizeOf(linux.sockaddr.un));
    if (@as(isize, @bitCast(conn_rc)) < 0) return switch (linux.errno(conn_rc)) {
        .NOENT, .CONNREFUSED => error.NoServer,
        else => error.ConnectFailed,
    };
    var off: usize = 0;
    while (off < cmd.len) {
        const ws: isize = @bitCast(linux.write(fd, cmd[off..].ptr, cmd.len - off));
        if (ws <= 0) return error.WriteFailed;
        off += @intCast(ws);
    }
    var got: usize = 0;
    while (got < out.len) {
        const rs: isize = @bitCast(linux.read(fd, out[got..].ptr, out.len - got));
        if (rs <= 0) break;
        got += @intCast(rs);
        if (out[got - 1] == '\n') break;
    }
    if (got == 0) return error.NoReply;
    return out[0..got];
}

fn sendCtl(cmd: []const u8) !void {
    var rdir_buf: [256]u8 = undefined;
    const rdir = runtimeDir(&rdir_buf);
    var sock_buf: [300]u8 = undefined;
    const sock_s = try resolveSocketPath(rdir, &sock_buf);

    const fd_rc = linux.socket(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.CLOEXEC, 0);
    if (@as(isize, @bitCast(fd_rc)) < 0) return error.SocketFailed;
    const fd: i32 = @intCast(fd_rc);
    defer _ = linux.close(fd);

    var addr: linux.sockaddr.un = .{ .family = linux.AF.UNIX, .path = @splat(0) };
    if (sock_s.len >= addr.path.len) return error.PathTooLong;
    @memcpy(addr.path[0..sock_s.len], sock_s);
    if (@as(isize, @bitCast(linux.connect(fd, @ptrCast(&addr), @sizeOf(linux.sockaddr.un)))) < 0) {
        return error.ConnectFailed;
    }
    var off: usize = 0;
    while (off < cmd.len) {
        const wrc = linux.write(fd, cmd[off..].ptr, cmd.len - off);
        const ws: isize = @bitCast(wrc);
        if (ws <= 0) break;
        off += @intCast(ws);
    }
    var got_any = false;
    while (true) {
        var out: [65536]u8 = undefined;
        var iov = [1]std.posix.iovec{.{ .base = &out, .len = out.len }};
        var cbuf: [64]u8 align(@alignOf(CmsgHdr)) = @splat(0);
        var msg: linux.msghdr = .{
            .name = null,
            .namelen = 0,
            .iov = &iov,
            .iovlen = 1,
            .control = &cbuf,
            .controllen = cbuf.len,
            .flags = 0,
        };
        const n_rc = linux.recvmsg(fd, &msg, linux.MSG.CMSG_CLOEXEC);
        const n_s: isize = @bitCast(n_rc);
        if (n_s < 0 and linux.errno(n_rc) == .INTR) continue;
        if (msg.controllen >= @sizeOf(CmsgHdr)) {
            var coff: usize = 0;
            while (coff + @sizeOf(CmsgHdr) <= msg.controllen) {
                const ch: *const CmsgHdr = @ptrCast(@alignCast(&cbuf[coff]));
                if (ch.len < @sizeOf(CmsgHdr) or coff + ch.len > msg.controllen) break;
                if (ch.level == linux.SOL.SOCKET and ch.type == SCM_RIGHTS) {
                    const hlen = cmsgAlign(@sizeOf(CmsgHdr));
                    if (ch.len > hlen) {
                        const data = cbuf[coff + hlen .. coff + ch.len];
                        const nf = data.len / @sizeOf(i32);
                        for (0..nf) |k| {
                            const rfd = std.mem.readInt(i32, data[k * 4 ..][0..4], .little);
                            if (rfd >= 0) _ = linux.close(rfd);
                        }
                    }
                }
                coff += cmsgAlign(ch.len);
            }
        }
        if (n_s <= 0) break;
        got_any = true;
        var woff: usize = 0;
        const n_u: usize = @intCast(n_s);
        while (woff < n_u) {
            const wrc = linux.write(1, out[woff..].ptr, n_u - woff);
            const ws: isize = @bitCast(wrc);
            if (ws < 0 and linux.errno(wrc) == .INTR) continue;
            if (ws <= 0) break;
            woff += @intCast(ws);
        }
    }
    if (!got_any) return error.NoReply;
}

pub fn main(init: std.process.Init) !void {
    // An arena keeps freed memory until exit, and a server lives for weeks. init.gpa records
    // stack traces for every allocation in this build mode, more than a scrollback row takes.
    const gpa = std.heap.smp_allocator;
    const args = try init.minimal.args.toSlice(init.arena.allocator());
    if (args.len < 2 or std.mem.eql(u8, args[1], "--help") or std.mem.eql(u8, args[1], "-h")) {
        const usage = "kaj: Zig/Malm SGTG v2 session multiplexer\nUsage: kaj server [--empty | --exec-reload <fd> [--fallback <exe>]] | kaj reload | kaj reload-abi | kaj status | kaj ctl <cmd>\n";
        _ = linux.write(1, usage.ptr, usage.len);
        return;
    }
    if (std.mem.eql(u8, args[1], "server")) {
        var d = if (args.len >= 4 and std.mem.eql(u8, args[2], "--exec-reload")) blk: {
            const sfd = try std.fmt.parseInt(i32, args[3], 10);
            break :blk Daemon.initFromReload(gpa, sfd) catch |err| {
                if (args.len >= 6 and std.mem.eql(u8, args[4], "--fallback")) handBack(args[5], args[3], err);
                return err;
            };
        } else Daemon.init(gpa, !(args.len >= 3 and std.mem.eql(u8, args[2], "--empty"))) catch |err| switch (err) {
            error.AlreadyRunning => {
                var pid_buf: [32]u8 = undefined;
                say("kaj: already running (pid {s})\n", .{runningPid(&pid_buf)});
                return;
            },
            error.ServerNotAnswering => {
                std.debug.print("kaj: another server holds this session but does not answer; stop it (kaj.pid names it) and start again\n", .{});
                std.process.exit(1);
            },
            else => return err,
        };
        defer d.deinit();
        try d.run();
    } else if (std.mem.eql(u8, args[1], "reload-abi")) {
        say("{x:0>16}\n", .{reload.ABI});
    } else if (std.mem.eql(u8, args[1], "reload")) {
        std.process.exit(cmdReload());
    } else if (std.mem.eql(u8, args[1], "status")) {
        sendCtl("status\n") catch {
            const msg = "{\"ok\":false,\"running\":false}\n";
            _ = linux.write(1, msg.ptr, msg.len);
        };
    } else if (std.mem.eql(u8, args[1], "ctl") and args.len >= 3) {
        var buf: [ctl_rx_cap]u8 = undefined;
        var pos: usize = 0;
        if (ctl_args.framed(args[2])) {
            const line = ctl_args.encode(args[2..], buf[0 .. buf.len - 1]) catch {
                say("{{\"ok\":false,\"error\":\"request-too-large\"}}\n", .{});
                std.process.exit(1);
            };
            buf[line.len] = '\n';
            return sendCtl(buf[0 .. line.len + 1]);
        }
        for (args[2..], 0..) |a, i| {
            if (i > 0 and pos < buf.len) {
                buf[pos] = ' ';
                pos += 1;
            }
            const n = @min(a.len, buf.len - pos - 1);
            @memcpy(buf[pos .. pos + n], a[0..n]);
            pos += n;
        }
        buf[pos] = '\n';
        pos += 1;
        try sendCtl(buf[0..pos]);
    } else {
        const msg = "kaj: unknown subcommand\n";
        _ = linux.write(2, msg.ptr, msg.len);
    }
}
