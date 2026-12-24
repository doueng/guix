//! Pure-Zig IPC bridge to `segel`:
//!   - SGTG v2 control socket (`$SGTG2_SOCKET` or `$XDG_RUNTIME_DIR/segel-sgtg2-<WAYLAND_DISPLAY>.sock`)
//!     sending sealed memfd + wake eventfd via SCM_RIGHTS.
//!   - `$SEGEL_SOCKET` atomic tab-group reconciliation (`segel.main/reconcile-kaj-auto!`).
//!   - `$XDG_RUNTIME_DIR/kaj/windows.edn` atomic state file for `segel/init.clj` & `mux-tab`.
const std = @import("std");
const linux = std.os.linux;
const sys = @import("sys");
const sgtg2 = @import("sgtg2");
const checkpoint = @import("checkpoint.zig");
const profile = @import("profile.zig");

pub const TabSnapshot = struct {
    pane_id: u32,
    title: []const u8,
    cwd: []const u8,
    guard: u8,
    pair_pane_id: u32 = 0,
    pair_px: u32 = 0,
    /// This daemon created (and still holds) the pane's Wayland window. Only such panes
    /// are ours to reconcile: a tag like `kaj-pane-1` from a headless or secondary daemon
    /// would otherwise resolve to the live daemon's window of the same tag.
    wl_bound: bool = false,
    pair_wl_bound: bool = false,
};

/// Copies the tabs this daemon owns on Wayland into `out` (dropping pair panes without a
/// window) and returns them with the index of `active_idx`'s tab among them (0 if it is
/// not owned).
pub fn ownedTabs(active_idx: usize, tabs: []const TabSnapshot, out: []TabSnapshot) struct { tabs: []TabSnapshot, active: usize } {
    var n: usize = 0;
    var active: usize = 0;
    for (tabs, 0..) |t, i| {
        if (!t.wl_bound or n >= out.len) continue;
        if (i == active_idx) active = n;
        out[n] = t;
        if (!t.pair_wl_bound) {
            out[n].pair_pane_id = 0;
            out[n].pair_px = 0;
        }
        n += 1;
    }
    return .{ .tabs = out[0..n], .active = active };
}

pub const ReconcileReply = enum { pending, settled, unsettled };

pub const SegelIpc = struct {
    sgtg_fd: i32 = -1,
    sgtg_path: [256]u8 = @splat(0),
    sgtg_path_len: usize = 0,
    ctl_path: [256]u8 = @splat(0),
    ctl_path_len: usize = 0,
    reconcile_needed: bool = false,
    /// The last reconcile sent named a window segel had not mapped yet, or got no answer.
    unsettled: bool = false,
    /// Asynchronous deadline (ms) for segel's `:settled` / `:unmapped` reply in the main
    /// poll loop (never blocks the event loop). Tests set 0 to close immediately after write.
    reply_wait_ms: i32 = 150,
    raise_on_reconcile: bool = false,
    /// Pending non-blocking ctl socket awaiting segel's reconcile reply.
    reconcile_fd: i32 = -1,
    reconcile_deadline_ms: i64 = 0,
    reconcile_rx: [256]u8 = @splat(0),
    reconcile_rx_len: usize = 0,

    pub fn init() SegelIpc {
        var self: SegelIpc = .{};
        const xdg = sys.getenv("XDG_RUNTIME_DIR") orelse "/tmp";
        const wl = sys.getenv("WAYLAND_DISPLAY") orelse "wayland-0";

        if (sys.getenv("SGTG2_SOCKET")) |s| {
            const n = @min(s.len, self.sgtg_path.len - 1);
            @memcpy(self.sgtg_path[0..n], s[0..n]);
            self.sgtg_path_len = n;
        } else {
            const p = std.fmt.bufPrint(&self.sgtg_path, "{s}/segel-sgtg2-{s}.sock", .{ xdg, wl }) catch "";
            self.sgtg_path_len = p.len;
        }

        if (sys.getenv("SEGEL_SOCKET")) |s| {
            const n = @min(s.len, self.ctl_path.len - 1);
            @memcpy(self.ctl_path[0..n], s[0..n]);
            self.ctl_path_len = n;
        } else {
            const p = std.fmt.bufPrint(&self.ctl_path, "{s}/segel-{s}.sock", .{ xdg, wl }) catch "";
            self.ctl_path_len = p.len;
        }
        // A profile Kaj (the drop-down) is no tab group of segel's.
        if (profile.name() != null) self.ctl_path_len = 0;

        _ = self.ensureSgtgConnected();
        return self;
    }

    pub fn closeReconcileFd(self: *SegelIpc) void {
        if (self.reconcile_fd >= 0) _ = linux.close(self.reconcile_fd);
        self.reconcile_fd = -1;
        self.reconcile_deadline_ms = 0;
        self.reconcile_rx_len = 0;
    }

    pub fn deinit(self: *SegelIpc) void {
        self.closeReconcileFd();
        if (self.sgtg_fd >= 0) _ = linux.close(self.sgtg_fd);
        self.sgtg_fd = -1;
    }

    fn setNonblock(fd: i32) void {
        const fl = linux.fcntl(fd, linux.F.GETFL, 0);
        if (@as(isize, @bitCast(fl)) >= 0) {
            const nb: usize = @as(u32, @bitCast(linux.O{ .NONBLOCK = true }));
            _ = linux.fcntl(fd, linux.F.SETFL, fl | nb);
        }
    }

    fn connectUnix(path: []const u8) ?i32 {
        if (path.len == 0) return null;
        const fd_rc = linux.socket(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.CLOEXEC, 0);
        if (@as(isize, @bitCast(fd_rc)) < 0) return null;
        const fd: i32 = @intCast(fd_rc);
        var addr: linux.sockaddr.un = .{ .family = linux.AF.UNIX, .path = @splat(0) };
        if (path.len >= addr.path.len) {
            _ = linux.close(fd);
            return null;
        }
        @memcpy(addr.path[0..path.len], path);
        if (@as(isize, @bitCast(linux.connect(fd, @ptrCast(&addr), @sizeOf(linux.sockaddr.un)))) < 0) {
            _ = linux.close(fd);
            return null;
        }
        return fd;
    }

    pub fn ensureSgtgConnected(self: *SegelIpc) bool {
        if (self.sgtg_fd >= 0) return true;
        if (self.sgtg_path_len == 0) return false;
        self.sgtg_fd = connectUnix(self.sgtg_path[0..self.sgtg_path_len]) orelse return false;
        return true;
    }

    pub fn attachPane(self: *SegelIpc, pane_id: u32, wl_surface_id: u32, slab_fd: i32, wake_fd: i32) bool {
        return self.attachPaneWithInput(pane_id, wl_surface_id, slab_fd, wake_fd, -1);
    }

    pub fn attachPaneWithInput(self: *SegelIpc, pane_id: u32, wl_surface_id: u32, slab_fd: i32, wake_fd: i32, input_fd: i32) bool {
        if (slab_fd < 0 or wake_fd < 0) return false;
        if (!self.ensureSgtgConnected()) return false;

        var payload: sgtg2.AttachSurfacePayload = .{
            .surface_id = pane_id,
            .wl_surface_id = wl_surface_id,
            .flags = if (input_fd >= 0) 1 else 0,
        };
        const tag = std.fmt.bufPrint(&payload.tag, "kaj-pane-{d}", .{pane_id}) catch "";
        if (tag.len < payload.tag.len) payload.tag[tag.len] = 0;

        const hdr: sgtg2.MsgHeader = .{
            .opcode = @intFromEnum(sgtg2.KajOp.attach_surface),
            .payload_len = @sizeOf(sgtg2.AttachSurfacePayload),
        };
        const fds3 = [_]i32{ slab_fd, wake_fd, input_fd };
        const fds_slice: []const i32 = if (input_fd >= 0) fds3[0..3] else fds3[0..2];
        sgtg2.sendMsgWithFds(self.sgtg_fd, hdr, std.mem.asBytes(&payload), fds_slice) catch {
            _ = linux.close(self.sgtg_fd);
            self.sgtg_fd = -1;
            return false;
        };
        return true;
    }

    pub fn attachImage(self: *SegelIpc, payload: sgtg2.AttachImagePayload, img_fd: i32) bool {
        if (img_fd < 0) return false;
        if (!self.ensureSgtgConnected()) return false;
        const hdr: sgtg2.MsgHeader = .{
            .opcode = @intFromEnum(sgtg2.KajOp.attach_image),
            .payload_len = @sizeOf(sgtg2.AttachImagePayload),
        };
        const fds = [_]i32{img_fd};
        sgtg2.sendMsgWithFds(self.sgtg_fd, hdr, std.mem.asBytes(&payload), &fds) catch {
            _ = linux.close(self.sgtg_fd);
            self.sgtg_fd = -1;
            return false;
        };
        return true;
    }

    pub fn dropImage(self: *SegelIpc, payload: sgtg2.DropImagePayload) bool {
        if (!self.ensureSgtgConnected()) return false;
        const hdr: sgtg2.MsgHeader = .{
            .opcode = @intFromEnum(sgtg2.KajOp.drop_image),
            .payload_len = @sizeOf(sgtg2.DropImagePayload),
        };
        sgtg2.sendMsgWithFds(self.sgtg_fd, hdr, std.mem.asBytes(&payload), &.{}) catch {
            _ = linux.close(self.sgtg_fd);
            self.sgtg_fd = -1;
            return false;
        };
        return true;
    }

    pub fn detachPane(self: *SegelIpc, pane_id: u32) void {
        if (self.sgtg_fd < 0) return;
        const payload: sgtg2.DetachSurfacePayload = .{ .surface_id = pane_id };
        const hdr: sgtg2.MsgHeader = .{
            .opcode = @intFromEnum(sgtg2.KajOp.detach_surface),
            .payload_len = @sizeOf(sgtg2.DetachSurfacePayload),
        };
        sgtg2.sendMsgWithFds(self.sgtg_fd, hdr, std.mem.asBytes(&payload), &.{}) catch {
            _ = linux.close(self.sgtg_fd);
            self.sgtg_fd = -1;
        };
    }

    /// Publish `$XDG_RUNTIME_DIR/kaj/windows.edn` so `segel/init.clj` and `mux-tab` can
    /// read live Kaj tabs without polling or spawning extra shells.
    pub fn writeWindowsEdn(rdir: []const u8, active_idx: usize, tabs: []const TabSnapshot) void {
        var path_buf: [320]u8 = undefined;
        const path = std.fmt.bufPrint(&path_buf, "{s}/windows.edn", .{rdir}) catch return;
        var out: [16384]u8 = undefined;
        var w: checkpoint.BufWriter = .{ .buf = &out };

        const active_pane: u32 = if (active_idx < tabs.len) tabs[active_idx].pane_id else 0;
        w.print("{{:backend :kaj :active {d} :focus ", .{active_idx}) catch return;
        if (active_pane > 0) {
            w.print("\"kaj-pane-{d}\"", .{active_pane}) catch return;
        } else {
            w.writeAll("nil") catch return;
        }
        w.writeAll(" :tabs [") catch return;
        for (tabs, 0..) |t, i| {
            if (i > 0) w.writeByte(' ') catch return;
            w.print("{{:id {d} :tag \"kaj-pane-{d}\" :label ", .{ t.pane_id, t.pane_id }) catch return;
            checkpoint.writeEscapedEdnString(&w, t.title) catch return;
            w.writeAll(" :cwd ") catch return;
            checkpoint.writeEscapedEdnString(&w, t.cwd) catch return;
            w.print(" :guard {d}}}", .{t.guard}) catch return;
        }
        w.writeAll("]}\n") catch return;
        checkpoint.writeFileAtomic0600(path, w.written()) catch {};
    }

    /// Reconcile Kaj's tab strip (including optional per-tab Tern pair bottom panes) into
    /// `segel`'s native tab bar & `:below` vsplit layout in a single atomic transaction
    /// over `$SEGEL_SOCKET`. Resolves `kaj-pane-<id>` window tags directly inside `segel`.
    /// Sends nothing unless `wayland_live` (kaj holds a live compositor connection), and
    /// only names tabs whose windows this daemon created (`wl_bound`), so a headless or
    /// test daemon pointed at the live `$SEGEL_SOCKET` cannot rearrange the live tabs.
    pub fn reconcileTabs(
        self: *SegelIpc,
        wayland_live: bool,
        active_idx_all: usize,
        all_tabs: []const TabSnapshot,
        raise: bool,
        focus_pane_override: u32,
    ) bool {
        if (!wayland_live or self.ctl_path_len == 0) return false;
        var owned_buf: [64]TabSnapshot = undefined;
        const owned = ownedTabs(active_idx_all, all_tabs, &owned_buf);
        const tabs = owned.tabs;
        const active_idx = owned.active;
        if (tabs.len == 0) return false;
        const fd = connectUnix(self.ctl_path[0..self.ctl_path_len]) orelse return false;
        errdefer _ = linux.close(fd);
        setNonblock(fd);

        var cmd_buf: [16384]u8 = undefined;
        var w: checkpoint.BufWriter = .{ .buf = &cmd_buf };
        const active_pane: u32 = if (active_idx < tabs.len) tabs[active_idx].pane_id else tabs[0].pane_id;

        w.writeAll("(let [by-tag (into {} (keep (fn [[id w]] (when-let [t (:tag w)] [t id])) (:windows @segel.main/wm))) ") catch return false;
        w.writeAll("tags [") catch return false;
        for (tabs, 0..) |t, i| {
            if (i > 0) w.writeByte(' ') catch return false;
            w.print("\"kaj-pane-{d}\"", .{t.pane_id}) catch return false;
        }
        w.writeAll("] ids (vec (keep by-tag tags)) labels (into {} (keep (fn [[tg lbl]] (when-let [id (by-tag tg)] [id lbl])) [") catch return false;
        for (tabs, 0..) |t, i| {
            if (i > 0) w.writeByte(' ') catch return false;
            w.print("[\"kaj-pane-{d}\" ", .{t.pane_id}) catch return false;
            checkpoint.writeEscapedEdnString(&w, t.title) catch return false;
            w.writeByte(']') catch return false;
        }
        // Per-tab layouts + pair->owner lookup for Tern pair bottom panes (T415)
        w.writeAll("])) pair-specs [") catch return false;
        var n_pairs: usize = 0;
        for (tabs) |t| {
            if (t.pair_pane_id != 0) {
                if (n_pairs > 0) w.writeByte(' ') catch return false;
                w.print("[\"kaj-pane-{d}\" \"kaj-pane-{d}\" {d}]", .{ t.pane_id, t.pair_pane_id, t.pair_px }) catch return false;
                n_pairs += 1;
            }
        }
        w.writeAll("] tlayouts (into (into {} (for [id ids] [id {:tiled []}])) (keep (fn [[ot pt px]] (when-let [oid (by-tag ot)] (when-let [pid (by-tag pt)] [oid {:tiled [pid] :below {:window pid :px px}}]))) pair-specs)) ") catch return false;
        w.writeAll("pair-owner (into {} (keep (fn [[ot pt _]] (when-let [oid (by-tag ot)] (when-let [pid (by-tag pt)] [pid oid]))) pair-specs)) ") catch return false;
        w.writeAll("pair-ids (vec (keys pair-owner)) all-ids (into ids pair-ids) ") catch return false;

        if (focus_pane_override != 0) {
            w.print("fov (by-tag \"kaj-pane-{d}\") act (or (pair-owner fov) (when (some #{{fov}} ids) fov) (by-tag \"kaj-pane-{d}\") (first ids)) foc (or fov act) ", .{ focus_pane_override, active_pane }) catch return false;
        } else if (raise) {
            // Until segel maps the active tab's window (just after tab.new) keep the
            // current focus: falling back to the first tab focused its owner pane, and
            // noteFocus then forgot that tab's focused pair pane.
            w.print("cur (:focused @segel.main/wm) new (by-tag \"kaj-pane-{d}\") act (cond new new (some #{{cur}} ids) cur (pair-owner cur) (pair-owner cur) :else (first ids)) foc (cond new new (some #{{cur}} all-ids) cur :else act) ", .{active_pane}) catch return false;
        } else {
            // Passive reconcile (e.g. background title update, pair.open, pair.rows): preserve
            // whichever Kaj tab or pair pane segel currently has focused.
            w.print("cur (:focused @segel.main/wm) act (cond (some #{{cur}} ids) cur (pair-owner cur) (pair-owner cur) :else (or (by-tag \"kaj-pane-{d}\") (first ids))) foc (cond (some #{{cur}} all-ids) cur :else act) ", .{active_pane}) catch return false;
        }
        w.writeAll("act-layout (get tlayouts act) tiled (vec (:tiled act-layout)) below (:below act-layout) ") catch return false;
        w.writeAll("hidden (vec (remove (set tiled) pair-ids)) ") catch return false;
        w.print("spec (cond-> {{:tabs ids :active act :focus foc :tiled tiled :hidden hidden :tab-layouts tlayouts :known all-ids :ours all-ids :labels labels :raise? {s}}} below (assoc :below below))] ", .{if (raise) "true" else "false"}) catch return false;
        // The answer says whether segel had a window for every tag named: one it has
        // not mapped yet (a pair pane just opened) is left out, so its :below is lost
        // until a later reconcile names it again.
        w.print("(when (seq ids) (segel.main/reconcile-kaj-auto! spec)) (if (= (count all-ids) {d}) :settled :unmapped))\n", .{tabs.len + n_pairs}) catch return false;

        const msg = w.written();
        var off: usize = 0;
        while (off < msg.len) {
            const rc = linux.write(fd, msg[off..].ptr, msg.len - off);
            const s: isize = @bitCast(rc);
            if (s < 0 and linux.errno(rc) == .INTR) continue;
            if (s <= 0) {
                _ = linux.close(fd);
                return false;
            }
            off += @intCast(s);
        }
        _ = linux.shutdown(fd, linux.SHUT.WR);

        // Supersede any older in-flight reconcile reply without blocking the event loop.
        self.closeReconcileFd();
        self.unsettled = true;
        if (self.reply_wait_ms <= 0) {
            _ = linux.close(fd);
            return true;
        }
        self.reconcile_fd = fd;
        self.reconcile_rx_len = 0;
        _ = self.pollReconcileReply(0, false);
        return true;
    }

    /// Non-blocking drain of segel's `:settled` / `:unmapped` reply on `reconcile_fd`.
    pub fn pollReconcileReply(self: *SegelIpc, t_ms: i64, check_deadline: bool) ReconcileReply {
        if (self.reconcile_fd < 0) return if (self.unsettled) .unsettled else .settled;
        var done = false;
        while (self.reconcile_rx_len < self.reconcile_rx.len) {
            const rc = linux.read(
                self.reconcile_fd,
                self.reconcile_rx[self.reconcile_rx_len..].ptr,
                self.reconcile_rx.len - self.reconcile_rx_len,
            );
            const s: isize = @bitCast(rc);
            if (s > 0) {
                self.reconcile_rx_len += @intCast(s);
                if (std.mem.indexOfScalar(u8, self.reconcile_rx[0..self.reconcile_rx_len], '\n') != null) {
                    done = true;
                    break;
                }
                continue;
            }
            if (s == 0) {
                done = true;
                break;
            }
            const e = linux.errno(rc);
            if (e == .INTR) continue;
            if (e == .AGAIN) break;
            done = true;
            break;
        }
        if (done or self.reconcile_rx_len == self.reconcile_rx.len) {
            const settled = std.mem.indexOf(u8, self.reconcile_rx[0..self.reconcile_rx_len], ":settled") != null;
            self.unsettled = !settled;
            self.closeReconcileFd();
            return if (settled) .settled else .unsettled;
        }
        if (check_deadline and self.reconcile_deadline_ms > 0 and t_ms >= self.reconcile_deadline_ms) {
            self.unsettled = true;
            self.closeReconcileFd();
            return .unsettled;
        }
        return .pending;
    }
};
