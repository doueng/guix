const std = @import("std");
const builtin = @import("builtin");
const linux = std.os.linux;
const sys = @import("sys");
const sgtg2 = @import("sgtg2");
const limits = @import("limits");
const core = @import("sgtg2_core.zig");
const peerPid = @import("../native/wl_server.zig").peerPid;

pub const MAX_CLIENTS: usize = 32;
pub const GL_TEXTURE_2D: u32 = 0x0DE1;

pub const WatchHandle = ?*anyopaque;

pub const FdWatcher = struct {
    ctx: ?*anyopaque = null,
    addFd: *const fn (ctx: ?*anyopaque, fd: i32) WatchHandle,
    removeFd: *const fn (ctx: ?*anyopaque, fd: i32, handle: WatchHandle) void,
};

pub const TexOps = struct {
    uploadRgba: *const fn (width: u32, height: u32, pixels: [*]const u8) u32,
    deleteTex: *const fn (tex: u32) void,
};

const env_c = if (builtin.link_libc) struct {
    extern "c" fn setenv(name: [*:0]const u8, value: [*:0]const u8, overwrite: c_int) c_int;
} else struct {
    fn setenv(_: [*:0]const u8, _: [*:0]const u8, _: c_int) c_int {
        return 0;
    }
};

/// A wl_surface named across clients: every Wayland connection numbers its
/// objects from the same low ids, so the id alone also names a surface in most
/// other apps. 0 (matches nothing) when either part is unknown.
pub fn surfaceKey(pid: u32, obj_id: u32) u64 {
    if (pid == 0 or obj_id == 0) return 0;
    return (@as(u64, pid) << 32) | obj_id;
}

pub const SurfaceEntry = struct {
    used: bool = false,
    surface_id: u64 = 0,
    win_id: u64 = 0,
    bound_pid: u32 = 0,
    wl_surface_key: u64 = 0,
    owner_client: usize = MAX_CLIENTS,
    tag: [32]u8 = @splat(0),
    tag_len: u8 = 0,
    slab_fd: i32 = -1,
    wake_efd: i32 = -1,
    input_fd: i32 = -1,
    input_wake_fd: i32 = -1,
    slab: ?*const sgtg2.Sgtg2Slab = null,
    input_ring: ?*sgtg2.InputRing = null,
    wake_watch: WatchHandle = null,
    last_gen: u64 = 0,
    needs_repaint: bool = false,
    shown: bool = true,
};

pub const ImageTex = struct {
    used: bool = false,
    surface_id: u64 = 0,
    image_id: u32 = 0,
    width: u32 = 0,
    height: u32 = 0,
    stride: u32 = 0,
    fmt: u8 = 0,
    kind: u8 = 0,
    bytes: usize = 0,
    pending_fd: i32 = -1,
    gl_tex: u32 = 0,
    gl_target: u32 = GL_TEXTURE_2D,
};

pub const ClientConn = struct {
    used: bool = false,
    fd: i32 = -1,
    pid: u32 = 0,
    watch: WatchHandle = null,
};

pub const V2Snapshot = struct {
    surface_idx: usize,
    surface_id: u64,
    slab: *const sgtg2.Sgtg2Slab,
    res: sgtg2.ReadResult,

    pub fn stillValid(self: V2Snapshot) bool {
        return sgtg2.validateSeq(self.slab, self.res.slot_idx, self.res.seq);
    }
};

pub const Sgtg2Pool = struct {
    enabled: bool = true,
    listen_fd: i32 = -1,
    listen_watch: WatchHandle = null,
    sock_path: [256]u8 = @splat(0),
    sock_path_len: usize = 0,
    watcher: ?FdWatcher = null,
    tex_ops: ?TexOps = null,

    clients: [MAX_CLIENTS]ClientConn = @splat(.{}),
    surfaces: [limits.sgtg2_surfaces_max]SurfaceEntry = @splat(.{}),
    budget: core.ImageBudget = .{},
    images: [limits.sgtg2_images_max]ImageTex = @splat(.{}),
    frame_counter: u64 = 0,
    any_wake: bool = false,
    topology_changed: bool = false,

    pub fn setTexOps(self: *Sgtg2Pool, ops: ?TexOps) void {
        self.tex_ops = ops;
    }

    pub fn socketPath(self: *const Sgtg2Pool) []const u8 {
        return self.sock_path[0..self.sock_path_len];
    }

    pub fn init(self: *Sgtg2Pool, wayland_display: []const u8, watcher: ?FdWatcher) void {
        const saved_tex_ops = self.tex_ops;
        self.* = .{};
        self.tex_ops = saved_tex_ops;
        self.watcher = watcher;
        if (sys.getenv("SEGEL_GRID")) |v| {
            if (std.mem.eql(u8, v, "0")) {
                self.enabled = false;
                return;
            }
        }
        const xdg = sys.getenv("XDG_RUNTIME_DIR") orelse "/tmp";
        var path_buf: [256]u8 = @splat(0);
        const path = std.fmt.bufPrint(&path_buf, "{s}/segel-sgtg2-{s}.sock", .{ xdg, wayland_display }) catch return;
        self.initAtPath(path, watcher, saved_tex_ops);
    }

    pub fn initAtPath(self: *Sgtg2Pool, path: []const u8, watcher: ?FdWatcher, tex_ops: ?TexOps) void {
        self.* = .{};
        self.watcher = watcher;
        self.tex_ops = tex_ops;
        if (path.len == 0 or path.len >= self.sock_path.len) return;
        @memcpy(self.sock_path[0..path.len], path);
        self.sock_path[path.len] = 0;
        self.sock_path_len = path.len;

        _ = linux.unlink(@ptrCast(&self.sock_path));

        const sfd_rc = linux.socket(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.NONBLOCK | linux.SOCK.CLOEXEC, 0);
        if (@as(isize, @bitCast(sfd_rc)) < 0) return;
        const sfd: i32 = @intCast(sfd_rc);

        var addr: linux.sockaddr.un = .{ .family = linux.AF.UNIX, .path = @splat(0) };
        if (path.len >= addr.path.len) {
            _ = linux.close(sfd);
            return;
        }
        @memcpy(addr.path[0..path.len], path);
        const bind_rc = linux.bind(sfd, @ptrCast(&addr), @sizeOf(linux.sockaddr.un));
        if (@as(isize, @bitCast(bind_rc)) < 0) {
            _ = linux.close(sfd);
            return;
        }
        _ = linux.chmod(@ptrCast(&self.sock_path), 0o600);
        if (@as(isize, @bitCast(linux.listen(sfd, 32))) < 0) {
            _ = linux.close(sfd);
            return;
        }
        self.listen_fd = sfd;
        if (self.watcher) |w| {
            self.listen_watch = w.addFd(w.ctx, sfd);
        }
        _ = env_c.setenv("SGTG2_SOCKET", @ptrCast(&self.sock_path), 1);
    }

    pub fn deinit(self: *Sgtg2Pool) void {
        for (&self.surfaces, 0..) |_, i| self.releaseSurface(i);
        for (&self.images, 0..) |_, i| self.destroyImageSlot(i);
        for (&self.clients, 0..) |_, i| self.closeClient(i);
        if (self.listen_fd >= 0) {
            if (self.watcher) |w| w.removeFd(w.ctx, self.listen_fd, self.listen_watch);
            self.listen_watch = null;
            _ = linux.close(self.listen_fd);
            self.listen_fd = -1;
        }
        if (self.sock_path_len > 0) {
            _ = linux.unlink(@ptrCast(&self.sock_path));
            self.sock_path_len = 0;
        }
    }

    fn closeClient(self: *Sgtg2Pool, idx: usize) void {
        std.debug.assert(idx < MAX_CLIENTS);
        if (!self.clients[idx].used) return;
        if (self.clients[idx].fd >= 0) {
            if (self.watcher) |w| w.removeFd(w.ctx, self.clients[idx].fd, self.clients[idx].watch);
            _ = linux.close(self.clients[idx].fd);
        }
        self.clients[idx] = .{};
        for (&self.surfaces, 0..) |*s, si| {
            if (s.used and s.owner_client == idx) {
                self.releaseSurface(si);
            }
        }
    }

    fn releaseSurface(self: *Sgtg2Pool, idx: usize) void {
        std.debug.assert(idx < limits.sgtg2_surfaces_max);
        const s = &self.surfaces[idx];
        if (!s.used) return;
        const sid = s.surface_id;
        if (s.wake_efd >= 0) {
            if (self.watcher) |w| w.removeFd(w.ctx, s.wake_efd, s.wake_watch);
        }
        if (s.slab) |sl| sgtg2.munmapSlab(sl);
        if (s.input_ring) |ir| sgtg2.munmapInputRing(ir);
        if (s.slab_fd >= 0) _ = linux.close(s.slab_fd);
        if (s.wake_efd >= 0) _ = linux.close(s.wake_efd);
        if (s.input_fd >= 0) _ = linux.close(s.input_fd);
        if (s.input_wake_fd >= 0) _ = linux.close(s.input_wake_fd);
        s.* = .{};
        for (&self.images, 0..) |*im, ii| {
            if (im.used and im.surface_id == sid) {
                self.budget.releaseSlot(ii);
                self.destroyImageSlot(ii);
            }
        }
    }

    fn destroyImageSlot(self: *Sgtg2Pool, idx: usize) void {
        std.debug.assert(idx < limits.sgtg2_images_max);
        const im = &self.images[idx];
        if (!im.used) return;
        if (im.pending_fd >= 0) _ = linux.close(im.pending_fd);
        if (im.gl_tex != 0) {
            if (self.tex_ops) |ops| ops.deleteTex(im.gl_tex);
        }
        im.* = .{};
    }

    pub fn step(self: *Sgtg2Pool) bool {
        if (!self.enabled or self.listen_fd < 0) return false;
        var woke = false;

        while (true) {
            const cfd_rc = linux.accept4(self.listen_fd, null, null, linux.SOCK.NONBLOCK | linux.SOCK.CLOEXEC);
            if (@as(isize, @bitCast(cfd_rc)) < 0) break;
            const cfd: i32 = @intCast(cfd_rc);
            sgtg2.verifyPeerUid(cfd) catch {
                _ = linux.close(cfd);
                continue;
            };
            var placed = false;
            for (&self.clients) |*cl| {
                if (!cl.used) {
                    cl.used = true;
                    cl.fd = cfd;
                    cl.pid = peerPid(cfd);
                    if (self.watcher) |w| {
                        cl.watch = w.addFd(w.ctx, cfd);
                    }
                    placed = true;
                    break;
                }
            }
            if (!placed) _ = linux.close(cfd);
        }

        var payload_buf: [512]u8 = undefined;
        var fds: [sgtg2.MAX_CTRL_FDS]i32 = undefined;
        for (0..MAX_CLIENTS) |ci| {
            if (!self.clients[ci].used) continue;
            const cfd = self.clients[ci].fd;
            var budget_msgs: usize = 0;
            while (budget_msgs < 16) : (budget_msgs += 1) {
                const res = sgtg2.recvMsgWithFds(cfd, &payload_buf, &fds) catch |err| switch (err) {
                    error.WouldBlock => break,
                    else => {
                        self.closeClient(ci);
                        self.topology_changed = true;
                        woke = true;
                        break;
                    },
                };
                if (self.handleMsg(ci, res.hdr, payload_buf[0..res.payload_len], fds[0..res.fd_count])) {
                    self.topology_changed = true;
                    woke = true;
                }
            }
        }

        for (&self.surfaces) |*s| {
            if (!s.used or s.wake_efd < 0) continue;
            if (sgtg2.drainWake(s.wake_efd) > 0) {
                s.needs_repaint = true;
                if (s.shown) woke = true;
            }
        }

        if (woke) self.any_wake = true;
        return woke;
    }

    fn handleMsg(self: *Sgtg2Pool, client_idx: usize, hdr: sgtg2.MsgHeader, payload: []const u8, fds: []const i32) bool {
        std.debug.assert(client_idx < MAX_CLIENTS);
        var keep_fds = false;
        defer if (!keep_fds) {
            for (fds) |fd| _ = linux.close(fd);
        };

        const op = std.enums.fromInt(sgtg2.KajOp, hdr.opcode) orelse return false;
        switch (op) {
            .attach_surface => {
                if (payload.len < @sizeOf(sgtg2.AttachSurfacePayload) or fds.len < 2) return false;
                var p: sgtg2.AttachSurfacePayload = undefined;
                @memcpy(std.mem.asBytes(&p), payload[0..@sizeOf(sgtg2.AttachSurfacePayload)]);
                const slab_fd = fds[0];
                const wake_efd = fds[1];
                const input_fd: i32 = if (fds.len >= 3) fds[2] else -1;

                const slab = sgtg2.mmapSlabReadOnly(slab_fd) catch return false;
                var input_ring: ?*sgtg2.InputRing = null;
                if (input_fd >= 0) {
                    input_ring = sgtg2.mmapInputRing(input_fd, true) catch {
                        sgtg2.munmapSlab(slab);
                        return false;
                    };
                }

                var slot_idx: ?usize = null;
                for (&self.surfaces, 0..) |*s, i| {
                    if (s.used and s.surface_id == p.surface_id) {
                        const prev_win = s.win_id;
                        self.releaseSurface(i);
                        s.win_id = prev_win;
                        slot_idx = i;
                        break;
                    }
                }
                if (slot_idx == null) {
                    for (self.surfaces, 0..) |s, i| {
                        if (!s.used) {
                            slot_idx = i;
                            break;
                        }
                    }
                }
                const si = slot_idx orelse {
                    sgtg2.munmapSlab(slab);
                    if (input_ring) |ir| sgtg2.munmapInputRing(ir);
                    return false;
                };
                std.debug.assert(si < limits.sgtg2_surfaces_max);

                const s = &self.surfaces[si];
                const prev_win = s.win_id;
                s.* = .{
                    .used = true,
                    .surface_id = p.surface_id,
                    .win_id = prev_win,
                    .wl_surface_key = surfaceKey(self.clients[client_idx].pid, p.wl_surface_id),
                    .owner_client = client_idx,
                    .tag = p.tag,
                    .tag_len = @intCast(std.mem.indexOfScalar(u8, &p.tag, 0) orelse p.tag.len),
                    .slab_fd = slab_fd,
                    .wake_efd = wake_efd,
                    .input_fd = input_fd,
                    .input_wake_fd = if (fds.len >= 4) fds[3] else -1,
                    .slab = slab,
                    .input_ring = input_ring,
                    .needs_repaint = true,
                };
                if (self.watcher) |w| {
                    s.wake_watch = w.addFd(w.ctx, wake_efd);
                }
                if (s.input_ring) |ring| ring.setWakes(s.input_wake_fd, true);
                keep_fds = true;
                return true;
            },
            .detach_surface => {
                if (payload.len < @sizeOf(sgtg2.DetachSurfacePayload)) return false;
                var p: sgtg2.DetachSurfacePayload = undefined;
                @memcpy(std.mem.asBytes(&p), payload[0..@sizeOf(sgtg2.DetachSurfacePayload)]);
                for (self.surfaces, 0..) |s, i| {
                    if (s.used and s.surface_id == p.surface_id) {
                        self.releaseSurface(i);
                        return true;
                    }
                }
                return false;
            },
            .attach_image => {
                if (payload.len < @sizeOf(sgtg2.AttachImagePayload) or fds.len < 1) return false;
                var p: sgtg2.AttachImagePayload = undefined;
                @memcpy(std.mem.asBytes(&p), payload[0..@sizeOf(sgtg2.AttachImagePayload)]);
                if (p.width == 0 or p.height == 0 or p.width > 8192 or p.height > 8192) return false;
                const stride = if (p.stride >= p.width * 4) p.stride else p.width * 4;
                const bytes = @as(usize, stride) * @as(usize, p.height);
                if (p.kind == @intFromEnum(sgtg2.ImageFdKind.memfd)) {
                    _ = sgtg2.verifySealedMemfd(fds[0], bytes) catch return false;
                }
                var evicted: [limits.sgtg2_images_max]usize = undefined;
                const acq = self.budget.acquire(p.surface_id, p.image_id, bytes, self.frame_counter, &evicted) orelse return false;
                std.debug.assert(acq.idx < limits.sgtg2_images_max and acq.evicted_len <= evicted.len);
                for (evicted[0..acq.evicted_len]) |ev_idx| {
                    self.destroyImageSlot(ev_idx);
                }
                self.images[acq.idx] = .{
                    .used = true,
                    .surface_id = p.surface_id,
                    .image_id = p.image_id,
                    .width = p.width,
                    .height = p.height,
                    .stride = stride,
                    .fmt = p.fmt,
                    .kind = p.kind,
                    .bytes = bytes,
                    .pending_fd = fds[0],
                    .gl_tex = 0,
                    .gl_target = GL_TEXTURE_2D,
                };
                keep_fds = true;
                return true;
            },
            .drop_image => {
                if (payload.len < @sizeOf(sgtg2.DropImagePayload)) return false;
                var p: sgtg2.DropImagePayload = undefined;
                @memcpy(std.mem.asBytes(&p), payload[0..@sizeOf(sgtg2.DropImagePayload)]);
                if (self.budget.find(p.surface_id, p.image_id)) |idx| {
                    self.budget.releaseSlot(idx);
                    self.destroyImageSlot(idx);
                    return true;
                }
                return false;
            },
            else => return false,
        }
    }

    pub fn uploadPendingImages(self: *Sgtg2Pool) void {
        self.frame_counter += 1;
        const ops = self.tex_ops orelse return;
        for (&self.images) |*im| {
            if (!im.used or im.pending_fd < 0) continue;
            const fd = im.pending_fd;
            im.pending_fd = -1;
            defer _ = linux.close(fd);

            if (im.kind == @intFromEnum(sgtg2.ImageFdKind.memfd)) {
                const rc = linux.mmap(null, im.bytes, .{ .READ = true }, .{ .TYPE = .SHARED }, fd, 0);
                if (@as(isize, @bitCast(rc)) < 0) continue;
                const ptr: [*]const u8 = @ptrFromInt(rc);
                defer _ = linux.munmap(@ptrCast(@constCast(ptr)), im.bytes);

                const tex = ops.uploadRgba(im.width, im.height, ptr);
                if (tex == 0) continue;
                im.gl_tex = tex;
                im.gl_target = GL_TEXTURE_2D;
            }
        }
    }

    pub fn bindWindow(self: *Sgtg2Pool, win_id: u64, wl_surface_key: u64, tag: []const u8) void {
        const win_pid: u32 = @truncate(wl_surface_key >> 32);
        for (&self.surfaces) |*s| {
            if (!s.used) continue;
            const id_match = (wl_surface_key != 0 and s.wl_surface_key == wl_surface_key);
            const tag_match = (tag.len > 0 and s.tag_len > 0 and std.mem.eql(u8, s.tag[0..s.tag_len], tag));
            if (id_match) {
                if (s.win_id != win_id) {
                    s.win_id = win_id;
                    s.bound_pid = win_pid;
                    s.needs_repaint = true;
                }
            } else if (tag_match) {
                const owner_pid: u32 = if (s.owner_client < MAX_CLIENTS and self.clients[s.owner_client].used)
                    self.clients[s.owner_client].pid
                else
                    0;
                if (s.wl_surface_key != 0 and owner_pid != 0 and win_pid != owner_pid) continue;
                if (s.wl_surface_key != 0 and wl_surface_key != 0 and wl_surface_key != s.wl_surface_key) continue;
                if (s.win_id != 0 and s.win_id != win_id) {
                    if (win_pid == 0 or (win_pid != owner_pid and win_pid != s.bound_pid)) continue;
                }
                if (s.win_id != win_id) {
                    s.win_id = win_id;
                    s.bound_pid = win_pid;
                    s.needs_repaint = true;
                }
            }
        }
    }

    pub fn removeWindow(self: *Sgtg2Pool, win_id: u64) void {
        for (&self.surfaces) |*s| {
            if (s.used and s.win_id == win_id) {
                s.win_id = 0;
                s.bound_pid = 0;
            }
        }
    }

    pub fn takeTopologyChanged(self: *Sgtg2Pool) bool {
        const v = self.topology_changed;
        self.topology_changed = false;
        return v;
    }

    pub fn hasUnboundSurface(self: *const Sgtg2Pool) bool {
        for (self.surfaces) |s| {
            if (s.used and s.win_id == 0) return true;
        }
        return false;
    }

    pub fn requestRepaint(self: *Sgtg2Pool, surface_idx: usize) void {
        if (surface_idx >= self.surfaces.len) return;
        if (!self.surfaces[surface_idx].used) return;
        self.surfaces[surface_idx].needs_repaint = true;
        self.any_wake = true;
    }

    pub fn noteShown(self: *Sgtg2Pool, shown: []const u64) void {
        for (&self.surfaces) |*s| {
            if (!s.used or s.win_id == 0) continue;
            s.shown = std.mem.indexOfScalar(u64, shown, s.win_id) != null;
        }
    }

    pub fn hasNeedsRepaint(self: *const Sgtg2Pool, win_id: u64) bool {
        for (self.surfaces) |s| {
            if (s.used and s.win_id == win_id and s.needs_repaint) return true;
        }
        return false;
    }

    /// Return a window-local physical pixel sub-rect {x, y, w, h} covering the
    /// dirty region of WIN_ID's SGTG2 surface, or null when a full-window
    /// repaint is required (FLAG_FULL_DAMAGE, multiple surfaces, or no partial info).
    pub fn damageSubRectFor(self: *const Sgtg2Pool, win_id: u64, win_w_px: f32, win_h_px: f32) ?[4]f32 {
        var found: ?*const SurfaceEntry = null;
        for (&self.surfaces) |*s| {
            if (!s.used or s.win_id != win_id or !s.needs_repaint) continue;
            if (found != null) return null;
            found = s;
        }
        const s = found orelse return null;
        const sl = s.slab orelse return null;
        const res = sgtg2.beginRead(sl) orelse return null;
        const m = &res.meta;
        if ((m.flags & sgtg2.FLAG_FULL_DAMAGE) != 0) return null;
        if (m.damage_rect_count > 0 and m.damage_rect_count <= sgtg2.MAX_DAMAGE_RECTS) {
            var x0: f32 = win_w_px;
            var y0: f32 = win_h_px;
            var x1: f32 = 0;
            var y1: f32 = 0;
            for (m.damage_rects[0..m.damage_rect_count]) |r| {
                if (r[2] <= 0 or r[3] <= 0) continue;
                const rx0: f32 = @max(0, @as(f32, @floatFromInt(r[0])));
                const ry0: f32 = @max(0, @as(f32, @floatFromInt(r[1])));
                const rx1: f32 = @min(win_w_px, rx0 + @as(f32, @floatFromInt(r[2])));
                const ry1: f32 = @min(win_h_px, ry0 + @as(f32, @floatFromInt(r[3])));
                if (rx1 <= rx0 or ry1 <= ry0) continue;
                x0 = @min(x0, rx0);
                y0 = @min(y0, ry0);
                x1 = @max(x1, rx1);
                y1 = @max(y1, ry1);
            }
            if (x1 > x0 and y1 > y0) return .{ x0, y0, x1 - x0, y1 - y0 };
        }
        // Only derive row bands from row_dirty for grid-only frames (no arbitrary spans/rects/images).
        if (m.span_count == 0 and m.rect_count == 0 and m.image_count == 0 and m.table_count == 0) {
            const metrics = m.resolveMetrics(sl.header());
            if (metrics.cell_h == 0) return null;
            var min_row: ?usize = null;
            var max_row: usize = 0;
            for (m.row_dirty, 0..) |bits, wi| {
                if (bits == 0) continue;
                const lo = wi * 64 + @ctz(bits);
                const hi = wi * 64 + (63 - @clz(bits));
                if (min_row == null) min_row = lo;
                max_row = hi;
            }
            const r0 = min_row orelse return null;
            const ch: f32 = @floatFromInt(metrics.cell_h);
            // Pad by 1 row vertically for cursor/descender/padding safety.
            const y0 = @max(0, @as(f32, @floatFromInt(r0)) * ch - ch);
            const y1 = @min(win_h_px, @as(f32, @floatFromInt(max_row + 2)) * ch);
            if (y1 > y0) return .{ 0, y0, win_w_px, y1 - y0 };
        }
        return null;
    }

    pub fn hasReadySurface(self: *const Sgtg2Pool, win_id: u64) bool {
        for (self.surfaces) |s| {
            if (s.used and s.win_id == win_id) {
                if (s.slab) |sl| return sgtg2.beginRead(sl) != null;
            }
        }
        return false;
    }

    pub fn snapshotFor(self: *Sgtg2Pool, win_id: u64) ?V2Snapshot {
        for (&self.surfaces, 0..) |*s, i| {
            if (!s.used or s.win_id != win_id) continue;
            const sl = s.slab orelse return null;
            const res = sgtg2.beginRead(sl) orelse return null;
            std.debug.assert(res.slot_idx < sgtg2.SLOTS);
            std.debug.assert((res.seq & 1) == 0 and res.seq > 0);
            s.last_gen = res.meta.frame_gen;
            s.needs_repaint = false;
            return .{
                .surface_idx = i,
                .surface_id = s.surface_id,
                .slab = sl,
                .res = res,
            };
        }
        return null;
    }

    pub fn markTorn(self: *Sgtg2Pool, surface_idx: usize) void {
        self.surfaces[surface_idx].needs_repaint = true;
    }

    pub fn findImageTex(self: *Sgtg2Pool, surface_id: u64, image_id: u32) ?*const ImageTex {
        const idx = self.budget.find(surface_id, image_id) orelse return null;
        std.debug.assert(idx < limits.sgtg2_images_max);
        if (!self.images[idx].used or self.images[idx].gl_tex == 0) return null;
        self.budget.touch(idx, self.frame_counter);
        return &self.images[idx];
    }

    pub fn forwardInput(self: *Sgtg2Pool, win_id: u64, ev: sgtg2.InputEvent) bool {
        for (self.surfaces) |s| {
            if (s.used and s.win_id == win_id) {
                if (s.input_ring) |ring| return ring.pushWaking(s.input_wake_fd, ev);
                return false;
            }
        }
        return false;
    }
};
