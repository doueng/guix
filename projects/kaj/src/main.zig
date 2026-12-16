//! kaj — Zig/Malm Session Multiplexer Daemon & CLI (`kaj server`, `kaj ctl`, `kaj status`).
//!
//! Replaces closed-source Rex + brygga hub + brygga-panes with a single MIT-licensed
//! daemon speaking SGTG v2 directly to `segel`, serving local control over
//! `$XDG_RUNTIME_DIR/kaj/kaj.sock` (SO_PEERCRED uid-verified, zero TCP ports),
//! writing `$XDG_RUNTIME_DIR/kaj/kaj.pid` for `kaj-save` Shepherd shutdown, and
//! streaming binary cell-grid deltas + structured `skal` values to `varv.web`.
const std = @import("std");
const linux = std.os.linux;
const sys = @import("sys");
const sgtg2 = @import("sgtg2");
const limits = @import("limits.zig");
const tabs = @import("tabs_malm.zig");
const vt_pane = @import("vt_pane.zig");
const checkpoint = @import("checkpoint.zig");
const hints = @import("hints.zig");
const phone = @import("phone.zig");

var stop_requested = std.atomic.Value(bool).init(false);

fn handleSignal(_: linux.SIG) callconv(.c) void {
    stop_requested.store(true, .release);
}

fn runtimeDir(buf: *[256]u8) []const u8 {
    const xdg = sys.getenv("XDG_RUNTIME_DIR") orelse "/tmp";
    return std.fmt.bufPrint(buf, "{s}/kaj", .{xdg}) catch "/tmp/kaj";
}

fn stateDir(buf: *[256]u8) []const u8 {
    const home = sys.getenv("HOME") orelse "/tmp";
    return std.fmt.bufPrint(buf, "{s}/.local/state/kaj", .{home}) catch "/tmp/kaj-state";
}

const Daemon = struct {
    gpa: std.mem.Allocator,
    strip: tabs.TabStrip = .{},
    panes: [limits.panes_max]vt_pane.Pane = @splat(.{}),
    next_pane_id: u32 = 1,
    listen_fd: i32 = -1,
    sock_path: [300]u8 = @splat(0),
    pid_path: [300]u8 = @splat(0),

    fn init(gpa: std.mem.Allocator) !Daemon {
        var d: Daemon = .{ .gpa = gpa };
        var rdir_buf: [256]u8 = undefined;
        const rdir = runtimeDir(&rdir_buf);
        checkpoint.ensureDir0700(rdir);

        var sdir_buf: [256]u8 = undefined;
        const sdir = stateDir(&sdir_buf);
        checkpoint.ensureDir0700(sdir);
        var vdir_buf: [300]u8 = undefined;
        const vdir = std.fmt.bufPrint(&vdir_buf, "{s}/values", .{sdir}) catch sdir;
        checkpoint.ensureDir0700(vdir);

        // Write PID file for kaj-save Shepherd service
        const pid_s = std.fmt.bufPrint(&d.pid_path, "{s}/kaj.pid", .{rdir}) catch return error.PathTooLong;
        var pid_txt: [32]u8 = undefined;
        const pid_line = std.fmt.bufPrint(&pid_txt, "{d}\n", .{linux.getpid()}) catch return error.PathTooLong;
        try checkpoint.writeFileAtomic0600(pid_s, pid_line);

        // Bind SO_PEERCRED-verified Unix control socket (0600)
        const sock_s = std.fmt.bufPrint(&d.sock_path, "{s}/kaj.sock", .{rdir}) catch return error.PathTooLong;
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

        // Open one initial pane so status/phone always have a live default tab
        _ = try d.createPane(120, 40);
        return d;
    }

    fn deinit(self: *Daemon) void {
        self.saveCheckpoint();
        for (&self.panes) |*p| if (p.used) p.deinit(self.gpa);
        if (self.listen_fd >= 0) _ = linux.close(self.listen_fd);
        _ = linux.unlink(@ptrCast(&self.sock_path));
        _ = linux.unlink(@ptrCast(&self.pid_path));
    }

    fn createPane(self: *Daemon, cols: u16, rows: u16) !u32 {
        for (&self.panes) |*p| {
            if (!p.used) {
                const id = self.next_pane_id;
                self.next_pane_id += 1;
                try p.initPtyVt(self.gpa, id, cols, rows);
                _ = tabs.strip_open(&self.strip, id, p.closeGuard());
                return id;
            }
        }
        return error.TooManyPanes;
    }

    fn findPane(self: *Daemon, id: u32) ?*vt_pane.Pane {
        for (&self.panes) |*p| if (p.used and p.id == id) return p;
        return null;
    }

    fn saveCheckpoint(self: *Daemon) void {
        var sdir_buf: [256]u8 = undefined;
        const sdir = stateDir(&sdir_buf);
        var path_buf: [320]u8 = undefined;
        const path = std.fmt.bufPrint(&path_buf, "{s}/checkpoint.edn", .{sdir}) catch return;

        var items: [limits.tabs_max]checkpoint.PaneCheckpoint = undefined;
        var n: usize = 0;
        for (0..self.strip.count) |i| {
            const pid = self.strip.pane_ids[i];
            const p = self.findPane(pid) orelse continue;
            items[n] = .{
                .pane_id = p.id,
                .title = p.title(),
                .cwd = p.cwd_buf[0..p.cwd_len],
                .argv0 = p.resume_rec.arg(0),
                .arg1 = p.resume_rec.arg(1),
                .arg2 = p.resume_rec.arg(2),
            };
            n += 1;
        }
        var out_buf: [65536]u8 = undefined;
        const edn = checkpoint.formatCheckpointEdn(self.strip.active, items[0..n], &out_buf) catch return;
        checkpoint.writeFileAtomic0600(path, edn) catch {};
    }

    fn handleCtlCommand(self: *Daemon, cmd: []const u8, reply_buf: []u8) []const u8 {
        const trimmed = std.mem.trim(u8, cmd, " \t\r\n");
        if (std.mem.eql(u8, trimmed, "status") or std.mem.eql(u8, trimmed, "pane.list")) {
            var w: checkpoint.BufWriter = .{ .buf = reply_buf };
            w.print("{{\"ok\":true,\"active\":{d},\"tabs\":[", .{self.strip.active}) catch return "{\"ok\":false}\n";
            for (0..self.strip.count) |i| {
                const pid = self.strip.pane_ids[i];
                const p = self.findPane(pid);
                if (i > 0) w.writeByte(',') catch {};
                const title = if (p) |pp| pp.title() else "";
                const cols = if (p) |pp| pp.cols else 120;
                const rows = if (p) |pp| pp.rows else 40;
                const mode = if (p) |pp| @tagName(pp.mode) else "pty_vt";
                w.print("{{\"id\":{d},\"title\":\"{s}\",\"cols\":{d},\"rows\":{d},\"mode\":\"{s}\"}}", .{ pid, title, cols, rows, mode }) catch {};
            }
            w.writeAll("]}\n") catch {};
            return w.written();
        } else if (std.mem.eql(u8, trimmed, "tab.new") or std.mem.eql(u8, trimmed, "mx.tab.new")) {
            const id = self.createPane(120, 40) catch return "{\"ok\":false,\"error\":\"limit\"}\n";
            return std.fmt.bufPrint(reply_buf, "{{\"ok\":true,\"pane_id\":{d},\"active\":{d}}}\n", .{ id, self.strip.active }) catch "{\"ok\":true}\n";
        } else if (std.mem.eql(u8, trimmed, "tab.close") or std.mem.eql(u8, trimmed, "mx.tab.close")) {
            const ok = tabs.strip_close(&self.strip, self.strip.active, false);
            return std.fmt.bufPrint(reply_buf, "{{\"ok\":{s},\"active\":{d}}}\n", .{ if (ok) "true" else "false", self.strip.active }) catch "{\"ok\":true}\n";
        } else if (std.mem.eql(u8, trimmed, "tab.next") or std.mem.eql(u8, trimmed, "mx.tab.next")) {
            self.strip.active = tabs.next_tab_index(self.strip.count, self.strip.active);
            return std.fmt.bufPrint(reply_buf, "{{\"ok\":true,\"active\":{d}}}\n", .{self.strip.active}) catch "{\"ok\":true}\n";
        } else if (std.mem.eql(u8, trimmed, "tab.prev") or std.mem.eql(u8, trimmed, "mx.tab.prev")) {
            self.strip.active = tabs.prev_tab_index(self.strip.count, self.strip.active);
            return std.fmt.bufPrint(reply_buf, "{{\"ok\":true,\"active\":{d}}}\n", .{self.strip.active}) catch "{\"ok\":true}\n";
        } else if (std.mem.eql(u8, trimmed, "checkpoint")) {
            self.saveCheckpoint();
            return "{\"ok\":true,\"checkpoint\":true}\n";
        } else if (std.mem.startsWith(u8, trimmed, "tab.select ")) {
            const slot = std.fmt.parseInt(usize, trimmed["tab.select ".len..], 10) catch 0;
            const idx = tabs.select_slot_index(self.strip.count, slot);
            if (idx < self.strip.count) self.strip.active = idx;
            return std.fmt.bufPrint(reply_buf, "{{\"ok\":true,\"active\":{d}}}\n", .{self.strip.active}) catch "{\"ok\":true}\n";
        } else if (std.mem.startsWith(u8, trimmed, "phone.frame ")) {
            const pid = std.fmt.parseInt(u32, trimmed["phone.frame ".len..], 10) catch 0;
            const p = self.findPane(pid) orelse return "{\"ok\":false,\"error\":\"no-pane\"}\n";
            _ = p.publishIfDue(@intCast(@divTrunc(sys.nanoTimestamp(), 1_000_000)));
            const sl = p.slab_ro orelse return "{\"ok\":false,\"error\":\"no-slab\"}\n";
            var pc: phone.PhoneClient = .{ .pane_id = @intCast(p.id) };
            pc.onPaneUpdated(@max(sl.hdr.pub_gen, 1), @splat(std.math.maxInt(u64)), true);
            var bin_buf: [32768]u8 = undefined;
            const frame = pc.buildNextFrame(sl, p.last_value_edn != null, &bin_buf) orelse return "{\"ok\":false,\"error\":\"empty\"}\n";
            var b64_buf: [49152]u8 = undefined;
            const b64 = std.base64.standard.Encoder.encode(&b64_buf, frame);
            return std.fmt.bufPrint(reply_buf, "{{\"ok\":true,\"pane_id\":{d},\"delta_b64\":\"{s}\"}}\n", .{ p.id, b64 }) catch "{\"ok\":false}\n";
        }
        return "{\"ok\":false,\"error\":\"unknown-command\"}\n";
    }

    fn run(self: *Daemon) !void {
        var sa = std.mem.zeroes(linux.Sigaction);
        sa.handler = .{ .handler = handleSignal };
        _ = linux.sigaction(linux.SIG.TERM, &sa, null);
        _ = linux.sigaction(linux.SIG.INT, &sa, null);

        var pfd = [_]linux.pollfd{.{ .fd = self.listen_fd, .events = linux.POLL.IN, .revents = 0 }};
        var req_buf: [4096]u8 = undefined;
        var reply_buf: [65536]u8 = undefined;

        while (!stop_requested.load(.acquire)) {
            _ = linux.poll(&pfd, 1, 50);
            const now_ms: i64 = @intCast(@divTrunc(sys.nanoTimestamp(), 1_000_000));
            for (&self.panes) |*p| if (p.used) {
                _ = p.publishIfDue(now_ms);
            };
            if ((pfd[0].revents & linux.POLL.IN) != 0) {
                const cfd_rc = linux.accept4(self.listen_fd, null, null, linux.SOCK.CLOEXEC);
                if (@as(isize, @bitCast(cfd_rc)) >= 0) {
                    const cfd: i32 = @intCast(cfd_rc);
                    defer _ = linux.close(cfd);
                    sgtg2.verifyPeerUid(cfd) catch continue;
                    const n_rc = linux.read(cfd, &req_buf, req_buf.len);
                    if (@as(isize, @bitCast(n_rc)) > 0) {
                        const reply = self.handleCtlCommand(req_buf[0..n_rc], &reply_buf);
                        _ = linux.write(cfd, reply.ptr, reply.len);
                    }
                }
            }
        }
    }
};

fn sendCtl(cmd: []const u8) !void {
    var rdir_buf: [256]u8 = undefined;
    const rdir = runtimeDir(&rdir_buf);
    var sock_buf: [300]u8 = undefined;
    const sock_s = try std.fmt.bufPrint(&sock_buf, "{s}/kaj.sock", .{rdir});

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
    _ = linux.write(fd, cmd.ptr, cmd.len);
    var out: [65536]u8 = undefined;
    const n_rc = linux.read(fd, &out, out.len);
    if (@as(isize, @bitCast(n_rc)) > 0) {
        _ = linux.write(1, &out, n_rc);
    }
}

pub fn main(init: std.process.Init) !void {
    const gpa = init.arena.allocator();
    const args = try init.minimal.args.toSlice(gpa);
    if (args.len < 2 or std.mem.eql(u8, args[1], "--help") or std.mem.eql(u8, args[1], "-h")) {
        const usage = "kaj: Zig/Malm SGTG v2 session multiplexer\nUsage: kaj server | kaj status | kaj ctl <cmd>\n";
        _ = linux.write(1, usage.ptr, usage.len);
        return;
    }
    if (std.mem.eql(u8, args[1], "server")) {
        var d = try Daemon.init(gpa);
        defer d.deinit();
        try d.run();
    } else if (std.mem.eql(u8, args[1], "status")) {
        sendCtl("status\n") catch {
            const msg = "{\"ok\":false,\"running\":false}\n";
            _ = linux.write(1, msg.ptr, msg.len);
        };
    } else if (std.mem.eql(u8, args[1], "ctl") and args.len >= 3) {
        var buf: [1024]u8 = undefined;
        var pos: usize = 0;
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
