const std = @import("std");
const linux = std.os.linux;
const sgtg2 = @import("sgtg2");
const wl_server = @import("../native/wl_server.zig");
const drm_dcp = @import("../native/drm_dcp.zig");
const session = @import("../native/session.zig");
const evdev = @import("../input/evdev.zig");
const touchpad = @import("../input/touchpad.zig");
const keymap = @import("keymap_malm");
const sgtg2_pool = @import("../render/sgtg2_pool.zig");
const scene_mod = @import("../render/scene.zig");
const clip = @import("../render/clip.zig");
const hotswap = @import("../hotswap.zig");
const egl = @import("../native/egl_gles.zig");
const dl = @import("../native/draw_list.zig");
const font = @import("../render/font.zig");
const ttf = @import("../render/ttf.zig");
const ui = @import("../render/ui.zig");
const sao_mod = @import("../native/sao.zig");
const frame_facts = @import("frame_facts.zig");
const limits = @import("limits");
const plane = @import("../render/plane.zig");
const sp = @import("../native/scanout_plan.zig");

pub const Config = struct {
    output_w: i32 = 2560,
    output_h: i32 = 1600,
    output_scale: i32 = 2,
    output_scale_120: u32 = 240,
    wayland_sock_path: ?[]const u8 = null,
    sgtg2_sock_path: ?[]const u8 = null,
    seatd_sock_path: ?[]const u8 = null,
    dbus_sock_path: ?[]const u8 = null,
    drm_card_path: ?[]const u8 = null,
    layout: keymap.Layout = .us,
    natural_scroll: bool = true,
    pointer_speed: f32 = 0.0,
    render: RenderMode = .none,
    text: bool = true,
    sao_sock_path: ?[]const u8 = null,
};

pub const StepStats = struct {
    epoll_events: usize = 0,
    input_events: usize = 0,
    drm_events: usize = 0,
    sgtg2_woke: bool = false,
    session_changed: bool = false,
    active_toplevels: usize = 0,
    frame_number: u64 = 0,
    frame: FrameReport = .{},
    present_lat_us: ?u32 = null,
};

pub const EpollFdWatcher = struct {
    epoll_fd: i32 = -1,
    registered_count: usize = 0,
    removed_count: usize = 0,

    pub fn watcher(self: *EpollFdWatcher) sgtg2_pool.FdWatcher {
        return .{
            .ctx = @ptrCast(self),
            .addFd = addFdCb,
            .removeFd = removeFdCb,
        };
    }

    fn addFdCb(ctx: ?*anyopaque, fd: i32) sgtg2_pool.WatchHandle {
        const self: *EpollFdWatcher = @ptrCast(@alignCast(ctx orelse return null));
        if (self.epoll_fd < 0 or fd < 0) return null;
        var ev: linux.epoll_event = .{
            .events = linux.EPOLL.IN | linux.EPOLL.ERR | linux.EPOLL.HUP,
            .data = .{ .fd = fd },
        };
        _ = linux.epoll_ctl(self.epoll_fd, linux.EPOLL.CTL_ADD, fd, &ev);
        self.registered_count += 1;
        return @ptrFromInt(@as(usize, @intCast(fd)) + 1);
    }

    fn removeFdCb(ctx: ?*anyopaque, fd: i32, _: sgtg2_pool.WatchHandle) void {
        const self: *EpollFdWatcher = @ptrCast(@alignCast(ctx orelse return));
        if (self.epoll_fd < 0 or fd < 0) return;
        _ = linux.epoll_ctl(self.epoll_fd, linux.EPOLL.CTL_DEL, fd, null);
        self.removed_count += 1;
    }
};

pub const RenderMode = enum {
    none,
    soft,
    gpu,
};

pub const MAX_DRAW_CMDS = 16384;

const SoftSurface = struct {
    pixels: []u32 = &.{},
    width: u32 = 0,
    height: u32 = 0,
    has_alpha: bool = false,
};

pub const FrameReport = struct {
    rendered: bool = false,
    partial: bool = false,
    repaint_px: u64 = 0,
    bg_built: bool = false,
    checked: bool = false,
    mismatch_px: u64 = 0,
    cmds: usize = 0,
    dropped: usize = 0,
    skipped: usize = 0,
    committed: bool = false,
    in_fence: bool = false,
    out_fence: bool = false,
    direct: bool = false,
    overlay: bool = false,
    video: bool = false,
    planes_refused: bool = false,
    /// Draw plus glFinish, in us, on a sampled frame (GL_TIME_ELAPSED is
    /// wrong on AGX, T405): perf's :gpu-p50-us and :gpu-p99-us.
    gpu_us: ?u32 = null,
};

pub const ClientPlanes = struct {
    const Fb = struct { serial: u64 = 0, fb_id: u32 = 0 };
    const Reject = struct { key: u64 = 0, until: u64 = 0 };
    const reject_frames = 600;

    dev: drm_dcp.DrmDevice = .{},
    fbs: [32]Fb = @splat(.{}),
    holds: plane.Holds = .{},
    accepted: u64 = 0,
    rejects: [8]Reject = @splat(.{}),
    reject_next: usize = 0,
    base_hash: u64 = 0,
    glass_stale: bool = false,

    fn fbFor(self: *ClientPlanes, buf: *const wl_server.Buffer, keep: u64) ?u32 {
        var free: ?*Fb = null;
        for (&self.fbs) |*f| {
            if (f.serial == buf.serial) return f.fb_id;
            if (f.serial == 0) {
                if (free == null or free.?.serial != 0) free = f;
            } else if (free == null and f.serial != keep and !self.holds.held(f.serial)) free = f;
        }
        const slot = free orelse return null;
        const id = self.dev.addClientFb(&dmabufDesc(buf)) orelse return null;
        if (slot.serial != 0) _ = self.dev.rmFb(slot.fb_id);
        slot.* = .{ .serial = buf.serial, .fb_id = id };
        return id;
    }

    pub fn purge(self: *ClientPlanes, wl: *const wl_server.NativeWaylandServer) void {
        for (&self.fbs) |*f| {
            if (f.serial == 0 or self.holds.held(f.serial)) continue;
            const alive = for (&wl.buffers) |*b| {
                if (b.used and b.serial == f.serial) break true;
            } else false;
            if (alive) continue;
            _ = self.dev.rmFb(f.fb_id);
            f.* = .{};
        }
    }

    fn rejected(self: *const ClientPlanes, key: u64, frame: u64) bool {
        for (self.rejects) |r| if (r.key == key and frame < r.until) return true;
        return false;
    }

    fn reject(self: *ClientPlanes, key: u64, frame: u64) void {
        if (self.accepted == key) self.accepted = 0;
        self.rejects[self.reject_next] = .{ .key = key, .until = frame + reject_frames };
        self.reject_next = (self.reject_next + 1) % self.rejects.len;
    }

    pub fn active(self: *const ClientPlanes) bool {
        const h = &self.holds;
        return h.front_primary != 0 or h.front_overlay != 0 or (h.queued and (h.next_primary != 0 or h.next_overlay != 0));
    }
};

pub const OutputRenderer = struct {
    const DrawnWindow = struct { win_id: u64, rect: dl.Rect, first: usize };

    mode: RenderMode = .none,
    width: u32 = 0,
    height: u32 = 0,
    clear: dl.Color = .{ .r = 0.05, .g = 0.06, .b = 0.08, .a = 1 },
    atlas: ?*font.FontAtlas = null,
    cmds: []dl.Cmd = &.{},
    list: dl.DrawList = .{ .width = 0, .height = 0, .clear = .{}, .cmds = &.{} },
    drawn: [limits.layout_rects_max]DrawnWindow = undefined,
    drawn_len: usize = 0,
    drawn_end: usize = 0,
    dirty: bool = true,
    frames: u64 = 0,
    gpu_sample_ns: u64 = 0,
    gpu_sample_fence: i32 = -1,
    gpu_sample_start_ns: u64 = 0,

    soft_fb: []u32 = &.{},
    soft_surfaces: [wl_server.MAX_SURFACES]SoftSurface = @splat(.{}),
    wallpaper: SoftSurface = .{},
    has_wallpaper: bool = false,
    cursor: SoftSurface = .{},
    ui_icons: [dl.MAX_UI_ICONS]SoftSurface = @splat(.{}),
    viewer_px: SoftSurface = .{},
    viewer: ?dl.viewer.Image = null,
    viewer_gen: u32 = 0,

    gpu: egl.Gpu = .{},
    gpu_ready: bool = false,
    offscreen: egl.Target = .{},

    pipe: ?drm_dcp.OutputPipe = null,
    mode_blob: u32 = 0,
    scanout: [drm_dcp.ScanoutState.SLOTS]egl.ScanoutBuffer = @splat(.{}),
    fb_ids: [drm_dcp.ScanoutState.SLOTS]u32 = @splat(0),
    out_fences: [drm_dcp.ScanoutState.SLOTS]i32 = @splat(-1),
    out_fence_slot: i32 = -1,
    state: drm_dcp.ScanoutState = .{},
    wl: ?*const wl_server.NativeWaylandServer = null,
    planes: ClientPlanes = .{},
    draw_all: bool = false,
    shot_due: bool = false,
    video_plane_off: bool = false,
    fullscreen_surface: ?u16 = null,
    locked: bool = false,
    /// True whenever biogate SAO is active: disables Apple DCP hardware overlay
    /// plane and direct scanout so no video subsurface can occlude SAO in hardware.
    sao_active: bool = false,
    /// True on Apple wide-gamut panels (e.g. M1 Display P3 eDP) when sRGB->panel
    /// gamut conversion runs from `offscreen` (sRGB) into `scanout` (panel gamut).
    gamut_active: bool = false,
    gamut_mat: [9]f32 = drm_dcp.srgb_to_p3_linear,
    gamut_offscreen_full: bool = true,
    /// Retina 2x supersampling state (`SEGEL_SUPERSAMPLE_2X=1|2`):
    /// `supersample_hw` scans out a 2x FB directly via DCP plane scaling;
    /// `supersample_gpu` draws 2x into `offscreen` and downscales via Catmull-Rom.
    supersample_hw: bool = false,
    supersample_gpu: bool = false,
    share: ?*OutputRenderer = null,

    damage: ?dl.Rect = null,
    unhashed_change: bool = true,
    cache_glass: bool = false,
    soft_glass: dl.SoftGlassCache = .{},
    damage_check: bool = false,
    check_fb: []u32 = &.{},
    check_px: []u32 = &.{},
    check_target: egl.Target = .{},
    slot_damage: [drm_dcp.ScanoutState.SLOTS]dl.Rect = @splat(.{}),
    slot_full: [drm_dcp.ScanoutState.SLOTS]bool = @splat(true),

    const gpa = std.heap.page_allocator;

    fn res(self: *OutputRenderer) *OutputRenderer {
        return self.share orelse self;
    }

    pub fn initMirror(self: *OutputRenderer, primary: *OutputRenderer, width: u32, height: u32) !void {
        self.* = .{ .share = primary, .clear = primary.clear, .atlas = primary.atlas };
        self.mode = primary.mode;
        self.width = width;
        self.height = height;
        if (self.mode == .none) return;
        self.cmds = try gpa.alloc(dl.Cmd, MAX_DRAW_CMDS);
        errdefer self.deinitMirror();
        self.list = dl.DrawList.init(self.cmds, width, height, self.clear);
        switch (self.mode) {
            .none => {},
            .soft => self.soft_fb = try gpa.alloc(u32, @as(usize, width) * height),
            .gpu => {
                if (!primary.gpu_ready) return error.NoGpu;
                self.offscreen = try primary.gpu.createOffscreenTarget(width, height);
            },
        }
    }

    fn deinitMirror(self: *OutputRenderer) void {
        const p = self.share orelse return;
        if (self.soft_fb.len > 0) gpa.free(self.soft_fb);
        self.soft_fb = &.{};
        if (self.offscreen.fbo != 0 and p.gpu_ready) p.gpu.destroyTarget(&self.offscreen);
        if (self.cmds.len > 0) gpa.free(self.cmds);
        self.cmds = &.{};
        self.* = .{};
    }

    pub fn init(self: *OutputRenderer, mode: RenderMode, width: u32, height: u32, drm_fd: i32) !void {
        self.mode = mode;
        self.width = width;
        self.height = height;
        if (mode == .none) return;
        self.cmds = try gpa.alloc(dl.Cmd, MAX_DRAW_CMDS);
        self.list = dl.DrawList.init(self.cmds, width, height, self.clear);
        switch (mode) {
            .none => {},
            .soft => self.soft_fb = try gpa.alloc(u32, @as(usize, width) * height),
            .gpu => {
                try self.gpu.init(.{ .drm_fd = drm_fd });
                self.gpu_ready = true;
                if (drm_fd < 0) self.offscreen = try self.gpu.createOffscreenTarget(width, height);
            },
        }
    }

    pub fn deinit(self: *OutputRenderer, drm: ?*const drm_dcp.DrmDevice) void {
        if (self.share != null) return self.deinitMirror();
        for (&self.soft_surfaces) |*s| self.dropSoft(s);
        self.dropSoft(&self.wallpaper);
        self.has_wallpaper = false;
        self.dropSoft(&self.cursor);
        for (&self.ui_icons) |*ic| self.dropSoft(ic);
        self.clearViewer();
        self.soft_glass.deinit();
        if (self.check_fb.len > 0) gpa.free(self.check_fb);
        if (self.check_px.len > 0) gpa.free(self.check_px);
        self.check_fb = &.{};
        self.check_px = &.{};
        if (self.check_target.fbo != 0 and self.gpu_ready) self.gpu.destroyTarget(&self.check_target);
        if (self.soft_fb.len > 0) gpa.free(self.soft_fb);
        self.soft_fb = &.{};
        for (&self.out_fences) |*f| closeFd(f);
        closeFd(&self.gpu_sample_fence);
        self.planes.dev.close();
        if (self.gpu_ready) {
            for (&self.scanout, &self.fb_ids) |*sb, *fb| {
                if (fb.* != 0) if (drm) |d| {
                    _ = d.rmFb(fb.*);
                };
                fb.* = 0;
                if (sb.bo != null) self.gpu.freeScanout(sb);
            }
            if (self.offscreen.fbo != 0) self.gpu.destroyTarget(&self.offscreen);
            self.gpu.deinit();
            self.gpu_ready = false;
        }
        if (self.mode_blob != 0) if (drm) |d| {
            _ = d.destroyPropBlob(self.mode_blob);
        };
        self.mode_blob = 0;
        if (self.cmds.len > 0) gpa.free(self.cmds);
        self.cmds = &.{};
        self.mode = .none;
    }

    fn closeFd(fd: *i32) void {
        if (fd.* >= 0) _ = linux.close(fd.*);
        fd.* = -1;
    }

    fn dropSoft(_: *OutputRenderer, s: *SoftSurface) void {
        if (s.pixels.len > 0) gpa.free(s.pixels);
        s.* = .{};
    }

    pub fn commitHook(self: *OutputRenderer) wl_server.CommitHook {
        return .{ .ctx = @ptrCast(self), .func = onCommit };
    }

    fn onCommit(ctx: ?*anyopaque, idx: u16, buf: wl_server.CommittedBuffer) void {
        const self: *OutputRenderer = @ptrCast(@alignCast(ctx orelse return));
        if (idx >= wl_server.MAX_SURFACES) return;
        self.dirty = true;
        switch (buf) {
            .none => {
                self.dropSoft(&self.soft_surfaces[idx]);
                if (self.gpu_ready) self.gpu.dropSurface(idx);
            },
            .shm => |s| switch (self.mode) {
                .none => {},
                .soft => {
                    const w: u32 = @intCast(s.width);
                    const h: u32 = @intCast(s.height);
                    const ss = &self.soft_surfaces[idx];
                    if (ss.width != w or ss.height != h) {
                        self.dropSoft(ss);
                        ss.pixels = gpa.alloc(u32, @as(usize, w) * h) catch return;
                        ss.width = w;
                        ss.height = h;
                    }
                    ss.has_alpha = egl.formatHasAlpha(egl.shmFormatToFourcc(s.format));
                    if (!egl.copyShmToArgb(s.pixels, s.format, w, h, @intCast(s.stride), ss.pixels)) self.dropSoft(ss);
                },
                .gpu => _ = self.gpu.uploadShm(idx, s.pixels, s.format, s.width, s.height, s.stride),
            },
            .dmabuf => |b| if (self.gpu_ready) {
                const desc = dmabufDesc(b);
                _ = self.gpu.importDmabuf(idx, &desc);
            },
        }
    }

    pub fn texOps(self: *const OutputRenderer) ?sgtg2_pool.TexOps {
        if (!self.gpu_ready or !egl.enabled) return null;
        return .{ .uploadRgba = egl.Gpu.uploadRgbaTex, .deleteTex = egl.Gpu.deleteTex };
    }

    fn imageLookup(ctx: ?*anyopaque, surface_id: u64, image_id: u32) ?dl.TexSource {
        const pool: *sgtg2_pool.Sgtg2Pool = @ptrCast(@alignCast(ctx orelse return null));
        const im = pool.findImageTex(surface_id, image_id) orelse return null;
        return .{ .gl = .{ .name = im.gl_tex, .external = im.gl_target != egl.GL_TEXTURE_2D } };
    }

    fn softLookup(ctx: ?*anyopaque, src: dl.TexSource) ?dl.SoftImage {
        const me: *OutputRenderer = @ptrCast(@alignCast(ctx orelse return null));
        const self = me.res();
        return switch (src) {
            .surface => |idx| blk: {
                if (idx >= wl_server.MAX_SURFACES) break :blk null;
                const s = &self.soft_surfaces[idx];
                if (s.pixels.len == 0) break :blk null;
                break :blk .{ .pixels = s.pixels, .width = s.width, .height = s.height, .stride_px = s.width, .has_alpha = s.has_alpha };
            },
            .gl => null,
            .wallpaper => if (self.wallpaper.pixels.len == 0) null else .{ .pixels = self.wallpaper.pixels, .width = self.wallpaper.width, .height = self.wallpaper.height, .stride_px = self.wallpaper.width, .has_alpha = false },
            .cursor => if (self.cursor.pixels.len == 0) null else .{ .pixels = self.cursor.pixels, .width = self.cursor.width, .height = self.cursor.height, .stride_px = self.cursor.width, .has_alpha = true },
            .cursor_atlas => blk: {
                const px = dl.cursor_atlas.sharedPixels();
                if (px.len == 0) break :blk null;
                break :blk .{ .pixels = px, .width = dl.cursor_atlas.ATLAS_W, .height = dl.cursor_atlas.ATLAS_H, .stride_px = dl.cursor_atlas.ATLAS_W, .has_alpha = true };
            },
            .ui_icon => |slot| blk: {
                if (slot == 0 or slot > dl.MAX_UI_ICONS) break :blk null;
                const s = &self.ui_icons[slot - 1];
                if (s.pixels.len == 0) break :blk null;
                break :blk .{ .pixels = s.pixels, .width = s.width, .height = s.height, .stride_px = s.width, .has_alpha = true };
            },
            .viewer => blk: {
                const s = &self.viewer_px;
                if (s.pixels.len == 0) break :blk null;
                break :blk .{ .pixels = s.pixels, .width = s.width, .height = s.height, .stride_px = s.width, .has_alpha = s.has_alpha };
            },
        };
    }

    pub fn setCursorImage(self: *OutputRenderer, argb: []const u32, width: u32, height: u32) bool {
        const n = @as(usize, width) * height;
        if (n == 0 or argb.len < n) return false;
        self.dropSoft(&self.cursor);
        for (&self.ui_icons) |*ic| self.dropSoft(ic);
        switch (self.mode) {
            .none => return false,
            .soft => {
                const px = gpa.alloc(u32, n) catch return false;
                @memcpy(px, argb[0..n]);
                self.cursor.pixels = px;
            },
            .gpu => if (!self.gpu_ready or !self.gpu.setCursorImage(argb[0..n], width, height)) return false,
        }
        self.cursor.width = width;
        self.cursor.height = height;
        self.cursor.has_alpha = true;
        self.dirty = true;
        return true;
    }

    pub fn setUiIcon(self: *OutputRenderer, slot: u16, argb: []const u32, width: u32, height: u32) bool {
        if (slot == 0 or slot > dl.MAX_UI_ICONS) return false;
        const n = @as(usize, width) * height;
        if (n == 0 or argb.len < n) return false;
        const dst = &self.ui_icons[slot - 1];
        self.dropSoft(dst);
        switch (self.mode) {
            .none => return false,
            .soft => {
                const px = gpa.alloc(u32, n) catch return false;
                @memcpy(px, argb[0..n]);
                dst.pixels = px;
            },
            .gpu => if (!self.gpu_ready or !self.gpu.setUiIcon(slot, argb[0..n], width, height)) return false,
        }
        dst.width = width;
        dst.height = height;
        dst.has_alpha = true;
        self.dirty = true;
        return true;
    }

    /// Takes premultiplied RGBA. The old image goes first, so two large ones
    /// never share memory, and a failed load shows nothing rather than the
    /// wrong picture under the new name.
    pub fn setViewer(self: *OutputRenderer, rgba: []const u8, width: u32, height: u32, has_alpha: bool, view: dl.viewer.View) bool {
        self.clearViewer();
        const n = @as(usize, width) * height;
        if (n == 0 or rgba.len < n * 4) return false;
        switch (self.mode) {
            .none => {},
            .soft => {
                const px = gpa.alloc(u32, n) catch return false;
                for (px, 0..) |*p, i| p.* = (@as(u32, rgba[i * 4 + 3]) << 24) | (@as(u32, rgba[i * 4]) << 16) | (@as(u32, rgba[i * 4 + 1]) << 8) | rgba[i * 4 + 2];
                self.viewer_px = .{ .pixels = px, .width = width, .height = height, .has_alpha = has_alpha };
            },
            .gpu => if (!self.gpu_ready or !self.gpu.setViewer(rgba, width, height)) return false,
        }
        self.viewer_gen +%= 1;
        self.viewer = .{ .w = width, .h = height, .has_alpha = has_alpha, .gen = self.viewer_gen, .view = view };
        self.dirty = true;
        return true;
    }

    pub fn clearViewer(self: *OutputRenderer) void {
        self.dropSoft(&self.viewer_px);
        if (self.gpu_ready) self.gpu.clearViewer();
        self.viewer = null;
        self.dirty = true;
    }

    pub fn viewerHeld(self: *const OutputRenderer) bool {
        return self.viewer_px.pixels.len > 0 or (self.gpu_ready and self.gpu.viewerHeld());
    }

    pub fn setWallpaper(self: *OutputRenderer, rgb: []const u8, width: u32, height: u32) bool {
        const n = @as(usize, width) * height;
        if (n == 0 or rgb.len < n * 3) return false;
        self.dropSoft(&self.wallpaper);
        self.has_wallpaper = false;
        switch (self.mode) {
            .none => return false,
            .soft => {
                const px = gpa.alloc(u32, n) catch return false;
                for (px, 0..) |*p, i| p.* = 0xFF000000 | (@as(u32, rgb[i * 3]) << 16) | (@as(u32, rgb[i * 3 + 1]) << 8) | rgb[i * 3 + 2];
                self.wallpaper.pixels = px;
            },
            .gpu => if (!self.gpu_ready or !self.gpu.setWallpaper(rgb, width, height)) return false,
        }
        self.wallpaper.width = width;
        self.wallpaper.height = height;
        self.has_wallpaper = true;
        self.soft_glass.invalidateAll();
        self.dirty = true;
        return true;
    }

    pub const GlassLook = struct {
        windows: ?dl.GlassParams = null,
        cards: ?dl.GlassParams = null,
        ui_shift: usize = 0,
        text_rendering: ttf.TextRendering = .stock,
    };

    pub const lock_clear: dl.Color = .{ .r = 0, .g = 0, .b = 0, .a = 1 };

    pub fn compose(self: *OutputRenderer, wl: *const wl_server.NativeWaylandServer, pool: *sgtg2_pool.Sgtg2Pool, wins: []const scene_mod.PlacedWindow, scale: i32) void {
        self.composeWith(wl, pool, wins, @floatFromInt(@max(scale, 1)), 0, .{}, null, .{});
    }

    pub const SurfaceOf = struct {
        ctx: ?*const anyopaque = null,
        func: ?*const fn (ctx: ?*const anyopaque, wl: *const wl_server.NativeWaylandServer, win_id: u64) ?u16 = null,

        fn get(self: SurfaceOf, wl: *const wl_server.NativeWaylandServer, win_id: u64) ?u16 {
            if (self.func) |f| return f(self.ctx, wl, win_id);
            const ti = win_id -% 1;
            if (ti >= wl.toplevels.len) return null;
            return wl.toplevels[ti].surface_idx;
        }
    };

    pub fn hasLayerNamespace(wl: *const wl_server.NativeWaylandServer, ns: []const u8) bool {
        for (wl.layer_surfaces) |ls| {
            if (!ls.used) continue;
            if (ls.namespace_len != ns.len) continue;
            if (!std.mem.eql(u8, ls.namespace_buf[0..ls.namespace_len], ns)) continue;
            if (ls.surface_idx < wl.surfaces.len and wl.surfaces[ls.surface_idx].used and wl.surfaces[ls.surface_idx].buf_w > 0) return true;
        }
        return false;
    }

    pub fn composeWith(self: *OutputRenderer, wl: *const wl_server.NativeWaylandServer, pool: *sgtg2_pool.Sgtg2Pool, wins: []const scene_mod.PlacedWindow, scale: f32, radius: f32, surface_of: SurfaceOf, ui_tree: ?*const ui.UiTree, glass: GlassLook) void {
        self.locked = wl.seat.locked;
        self.fullscreen_surface = null;
        self.drawn_len = 0;
        if (self.locked) {
            self.list.reset(self.width, self.height, lock_clear);
            const full: dl.Rect = .{ .x = 0, .y = 0, .w = @floatFromInt(self.width), .h = @floatFromInt(self.height) };
            if (wl.lockSurfaceIdx()) |sidx| self.list.addSurface(sidx, full, if (wl.surfaceViewOf(sidx)) |v| v.uv() else .{ 0, 0, 1, 1 }, true, 0);
            return;
        }
        self.list.reset(self.width, self.height, self.clear);
        self.list.text_curve = ttf.curveParams(glass.text_rendering);
        const s: f32 = if (scale > 0) scale else 1;
        const r0 = self.res();
        if (self.share != null) self.atlas = r0.atlas;
        const images: dl.ImageLookup = if (r0.gpu_ready) .{ .ctx = @ptrCast(pool), .find = imageLookup } else .{};
        if (r0.has_wallpaper) {
            const out = self.list.output();
            const c = scene_mod.coverRect(@intCast(r0.wallpaper.width), @intCast(r0.wallpaper.height), out.w, out.h);
            const wp: dl.TexCmd = .{ .src = .wallpaper, .rect = .{ .x = c.x, .y = c.y, .w = c.w, .h = c.h }, .has_alpha = false, .clip = out };
            self.list.wallpaper = wp;
            self.list.addTexture(wp);
        }
        self.addLayers(wl, s, 1);
        const dictating = hasLayerNamespace(wl, "eko");
        const dictation_rim: dl.Color = .{ .r = 0.96, .g = 0.45, .b = 0.30, .a = 0.85 };
        for (wins) |w| {
            self.fullscreen_surface = null;
            const rect: dl.Rect = .{
                .x = @as(f32, @floatFromInt(w.x)) * s,
                .y = @as(f32, @floatFromInt(w.y)) * s,
                .w = @as(f32, @floatFromInt(w.w)) * s,
                .h = @as(f32, @floatFromInt(w.h)) * s,
            };
            if (self.drawn_len < self.drawn.len) {
                self.drawn[self.drawn_len] = .{ .win_id = w.win_id, .rect = rect, .first = self.list.len };
                self.drawn_len += 1;
            }
            const r = if (w.fullscreen) 0 else radius * s;
            const pane = if (glass.windows) |base| (if (w.glass and !w.fullscreen) self.list.addGlassKeyed(rect, r, w.opacity, dl.scaledGlass(w.glass_over.apply(base), s), self.list.output(), w.win_id, !w.floating) else null) else null;
            defer self.list.addGlassRim(pane);
            const win_sidx = surface_of.get(wl, w.win_id);
            const is_dictation_target = dictating and !w.fullscreen and wl.seat.window != 0 and
                win_sidx != null and win_sidx.? < wl.surfaces.len and
                wl_server.SurfaceHandle.bits(wl.surfaceHandle(win_sidx.?)) == wl.seat.window;
            defer if (is_dictation_target) {
                self.list.addRect(.{
                    .rect = rect,
                    .radius = r,
                    .border_w = 2.0 * s,
                    .fill = .{ .r = 0, .g = 0, .b = 0, .a = 0 },
                    .border = dictation_rim,
                    .clip = self.list.output(),
                });
            };
            if (pool.snapshotFor(w.win_id)) |snap| {
                const before = self.list.len;
                self.list.addSgtg2(.{ .surface_id = snap.surface_id, .hdr = &snap.slab.hdr, .meta = snap.res.meta, .slot = snap.res.slot }, rect, r, 1.0, self.atlas, images);
                if (!snap.stillValid()) {
                    self.list.len = before;
                    pool.markTorn(snap.surface_idx);
                }
                continue;
            }
            const sidx = win_sidx orelse continue;
            if (sidx >= wl.surfaces.len or !wl.surfaces[sidx].used) continue;
            const surf = &wl.surfaces[sidx];
            if (w.fullscreen) self.fullscreen_surface = sidx;
            const view = wl_server.windowView(surf.current, surf.buf_w, surf.buf_h);
            const px = pixelSnap(rect);
            const f = surfaceFrame(rect, view, s);
            var tree: [48]wl_server.TreeSurface = undefined;
            const tn = wl.surfaceTree(sidx, &tree);
            for (tree[0..tn]) |t| if (t.below) self.list.addTexture(.{ .src = .{ .surface = t.surface_idx }, .rect = videoSnap(wl, t, treeRect(f, t)), .uv = t.uv, .has_alpha = true, .clip = rect });
            self.list.addTexture(.{ .src = .{ .surface = sidx }, .rect = px, .uv = if (view) |v| v.uv() else .{ 0, 0, 1, 1 }, .has_alpha = true, .radius = r, .clip = rect });
            for (tree[0..tn]) |t| if (!t.popup and !t.below) self.list.addTexture(.{ .src = .{ .surface = t.surface_idx }, .rect = videoSnap(wl, t, treeRect(f, t)), .uv = t.uv, .has_alpha = true, .clip = rect });
        }
        self.drawn_end = self.list.len;
        for (wins) |w| {
            if (pool.snapshotFor(w.win_id) != null) continue;
            const sidx = surface_of.get(wl, w.win_id) orelse continue;
            if (sidx >= wl.surfaces.len or !wl.surfaces[sidx].used) continue;
            const rect: dl.Rect = .{ .x = @as(f32, @floatFromInt(w.x)) * s, .y = @as(f32, @floatFromInt(w.y)) * s, .w = @as(f32, @floatFromInt(w.w)) * s, .h = @as(f32, @floatFromInt(w.h)) * s };
            const surf = &wl.surfaces[sidx];
            const f = surfaceFrame(rect, wl_server.windowView(surf.current, surf.buf_w, surf.buf_h), s);
            var tree: [48]wl_server.TreeSurface = undefined;
            const tn = wl.surfaceTree(sidx, &tree);
            for (tree[0..tn]) |t| if (t.popup) self.list.addTexture(.{ .src = .{ .surface = t.surface_idx }, .rect = treeRect(f, t), .uv = t.uv, .has_alpha = true, .clip = self.list.output() });
        }
        self.addLayers(wl, s, 2);
        self.list.ui_shift = glass.ui_shift;
        self.list.viewer = self.res().viewer;
        if (ui_tree) |t| self.list.addUiTree(t, s, self.atlas, glass.cards);
        self.addLayers(wl, s, 3);
    }

    pub fn hashWindow(self: *const OutputRenderer, h: *std.hash.Wyhash, win_id: u64, n: usize, commits: anytype) bool {
        const drawn = self.drawn[0..self.drawn_len];
        const at = for (drawn, 0..) |d, i| {
            if (d.win_id == win_id) break i;
        } else return false;
        const box = drawn[at].rect;
        for (drawn[at..], at..) |d, i| {
            if (i != at and !dl.DrawList.overlaps(d.rect, box)) continue;
            const end = if (i + 1 < drawn.len) drawn[i + 1].first else self.drawn_end;
            self.list.hashInto(h, d.first, end, commits, .{ .blinking = false });
        }
        self.list.hashInto(h, self.drawn_end, n, commits, .{ .within = box });
        return true;
    }

    fn pixelSnap(r: dl.Rect) dl.Rect {
        return .{ .x = @round(r.x), .y = @round(r.y), .w = @round(r.w), .h = @round(r.h) };
    }

    /// Where to draw tree surface `t`, which belongs at `r`: a video shown 1:1
    /// goes on whole pixels, since a plane that cannot scale (vkms) takes it
    /// only there. Its size is whole, so no edge drifts by more than half one.
    fn videoSnap(wl: *const wl_server.NativeWaylandServer, t: wl_server.TreeSurface, r: dl.Rect) dl.Rect {
        const buf = &wl.buffers[wl.surfaceDmabuf(t.surface_idx) orelse return r];
        if (!plane.isVideoFormat(buf.format)) return r;
        const w = (t.uv[2] - t.uv[0]) * @as(f32, @floatFromInt(buf.width));
        const h = (t.uv[3] - t.uv[1]) * @as(f32, @floatFromInt(buf.height));
        const near = 1.0 / 64.0;
        return if (@abs(w - r.w) < near and @abs(h - r.h) < near) pixelSnap(r) else r;
    }

    fn addLayers(self: *OutputRenderer, wl: *const wl_server.NativeWaylandServer, s: f32, layer: u32) void {
        const out = self.list.output();
        const arr = wl_server.arrangeLayers(&wl.layer_surfaces, out.w / s, out.h / s);
        for (wl.layer_surfaces, 0..) |ls, i| {
            if (if (layer == 1) ls.layer > 1 else ls.layer != layer) continue;
            const v = wl.surfaceViewOf(ls.surface_idx) orelse continue;
            const b = arr.boxes[i] orelse continue;
            const rect: dl.Rect = .{ .x = b[0] * s, .y = b[1] * s, .w = v.sw * s, .h = v.sh * s };
            self.list.addTexture(.{ .src = .{ .surface = ls.surface_idx }, .rect = rect, .uv = v.uv(), .has_alpha = true, .clip = out });
        }
    }

    fn surfaceFrame(rect: dl.Rect, view: ?wl_server.WindowView, s: f32) [4]f32 {
        const v = view orelse return .{ rect.x, rect.y, s, s };
        const kx = if (v.w > 0) rect.w / v.w else s;
        const ky = if (v.h > 0) rect.h / v.h else s;
        return .{ rect.x - v.x * kx, rect.y - v.y * ky, kx, ky };
    }

    fn treeRect(f: [4]f32, t: wl_server.TreeSurface) dl.Rect {
        return .{ .x = f[0] + @as(f32, @floatFromInt(t.x)) * f[2], .y = f[1] + @as(f32, @floatFromInt(t.y)) * f[3], .w = @as(f32, @floatFromInt(t.w)) * f[2], .h = @as(f32, @floatFromInt(t.h)) * f[3] };
    }

    pub fn composeSao(self: *OutputRenderer, ctrl: *const sao_mod.SaoController, scale: f32, glass: ?dl.GlassParams) void {
        self.sao_active = ctrl.blocksUntrustedIo();
        if (self.sao_active) {
            ctrl.renderIntoDrawListEx(&self.list, self.atlas, glass, scale);
        }
    }

    pub fn render(self: *OutputRenderer, drm: ?*const drm_dcp.DrmDevice) FrameReport {
        var rep: FrameReport = .{ .cmds = self.list.len, .dropped = self.list.dropped };
        switch (self.mode) {
            .none => return rep,
            .soft => {
                const t: dl.SoftTarget = .{ .pixels = self.soft_fb, .width = self.width, .height = self.height, .stride_px = self.width };
                const tex: dl.SoftTextures = .{ .ctx = @ptrCast(self.res()), .lookup = softLookup };
                const check = self.damage_check and self.damage != null and self.ensureCheckBuffers();
                if (check) {
                    const ref: dl.SoftTarget = .{ .pixels = self.check_fb, .width = self.width, .height = self.height, .stride_px = self.width };
                    _ = dl.rasterizeCached(&self.list, &ref, tex, self.atlas, null);
                }
                self.limitList(self.damage, &rep);
                const st = dl.rasterizeCached(&self.list, &t, tex, self.atlas, if (self.cache_glass) &self.soft_glass else null);
                rep.skipped = st.skipped;
                rep.bg_built = st.bg_built;
                rep.rendered = true;
                if (check) rep.mismatch_px = countDiff(self.soft_fb, self.check_fb);
                rep.checked = check;
            },
            .gpu => {
                const g = self.res();
                if (!g.gpu_ready) return rep;
                if (drm != null and self.pipe != null) return self.renderScanout(drm.?, rep);
                const check = self.damage_check and self.damage != null and self.ensureCheckBuffers();
                if (check) {
                    _ = g.gpu.drawCached(&self.list, &self.check_target, self.atlas, false);
                    _ = g.gpu.readPixels(&self.check_target, self.check_fb);
                }
                self.limitList(self.damage, &rep);
                const t0 = monoNs();
                const st = g.gpu.drawCached(&self.list, &self.offscreen, self.atlas, self.cache_glass);
                g.gpu.finish();
                rep.gpu_us = elapsedUs(t0);
                rep.skipped = st.skipped;
                rep.bg_built = st.bg_built;
                rep.rendered = true;
                if (check) {
                    rep.checked = g.gpu.readPixels(&self.offscreen, self.check_px);
                    if (rep.checked) rep.mismatch_px = countDiff(self.check_px, self.check_fb);
                }
            },
        }
        self.damage = null;
        self.frames += 1;
        self.dirty = false;
        return rep;
    }

    fn limitList(self: *OutputRenderer, damage: ?dl.Rect, rep: *FrameReport) void {
        if (damage) |d| {
            self.list.limitTo(d);
            const c = self.list.damage.?;
            rep.partial = true;
            rep.repaint_px = @as(u64, @intFromFloat(@ceil(c.w))) * @as(u64, @intFromFloat(@ceil(c.h)));
        } else rep.repaint_px = @as(u64, self.width) * self.height;
    }

    fn ensureCheckBuffers(self: *OutputRenderer) bool {
        const n = @as(usize, self.width) * self.height;
        if (self.check_fb.len != n) {
            if (self.check_fb.len > 0) gpa.free(self.check_fb);
            self.check_fb = gpa.alloc(u32, n) catch {
                self.check_fb = &.{};
                return false;
            };
        }
        if (self.mode != .gpu) return true;
        if (self.check_px.len != n) {
            if (self.check_px.len > 0) gpa.free(self.check_px);
            self.check_px = gpa.alloc(u32, n) catch {
                self.check_px = &.{};
                return false;
            };
        }
        const g = self.res();
        if (self.check_target.fbo != 0 and (self.check_target.width != self.width or self.check_target.height != self.height)) g.gpu.destroyTarget(&self.check_target);
        if (self.check_target.fbo == 0) self.check_target = g.gpu.createOffscreenTarget(self.width, self.height) catch return false;
        return true;
    }

    fn countDiff(a: []const u32, b: []const u32) u64 {
        var n: u64 = 0;
        for (a, b) |x, y| n += @intFromBool((x ^ y) & 0x00FFFFFF != 0);
        return n;
    }

    pub fn setupScanout(self: *OutputRenderer, drm: *const drm_dcp.DrmDevice, pipe: drm_dcp.OutputPipe, nominal_scale: f32) !void {
        if (!self.gpu_ready) return error.NoGpu;
        self.pipe = pipe;
        self.mode_blob = drm.createModeBlob(&pipe.mode) orelse return error.ModeBlobFailed;
        self.state = .{ .slot_count = 2 };
        self.slot_full = @splat(true);
        self.supersample_hw = false;
        self.supersample_gpu = false;

        const gamut_mode = drm_dcp.parseGamutMode(if (std.c.getenv("SEGEL_GAMUT")) |v| std.mem.span(v) else null);
        const want_gamut = switch (gamut_mode) {
            .srgb => false,
            .p3 => true,
            .auto => drm_dcp.isWideGamutApple(pipe.connector_type, pipe.edid),
        };
        const ss_mode = drm_dcp.parseSupersampleMode(if (std.c.getenv("SEGEL_SUPERSAMPLE_2X")) |v| std.mem.span(v) else null);
        const ss = drm_dcp.planSupersample2x(pipe.width(), pipe.height(), nominal_scale, ss_mode);

        // Try zero-cost hardware KMS plane downscaling first when gamut post-pass is off.
        if (ss.active and ss_mode == .auto and !want_gamut) {
            if (self.gpu.allocScanout(ss.render_w, ss.render_h, egl.DRM_FORMAT_XRGB8888)) |sb0| {
                const d0 = &sb0.desc;
                if (drm.addFb2(d0.width, d0.height, d0.format, sb0.handle, d0.planes[0].pitch, d0.planes[0].offset, d0.planes[0].modifier)) |fb0| {
                    if (drm.testPrimaryScale(&pipe, self.mode_blob, fb0, ss.render_w, ss.render_h)) {
                        if (self.gpu.allocScanout(ss.render_w, ss.render_h, egl.DRM_FORMAT_XRGB8888)) |sb1| {
                            const d1 = &sb1.desc;
                            if (drm.addFb2(d1.width, d1.height, d1.format, sb1.handle, d1.planes[0].pitch, d1.planes[0].offset, d1.planes[0].modifier)) |fb1| {
                                self.scanout[0] = sb0;
                                self.scanout[1] = sb1;
                                self.fb_ids[0] = fb0;
                                self.fb_ids[1] = fb1;
                                self.width = ss.render_w;
                                self.height = ss.render_h;
                                self.supersample_hw = true;
                                std.debug.print("segel: supersample_2x: hw-kms ({d}x{d} -> {d}x{d})\n", .{ ss.render_w, ss.render_h, pipe.width(), pipe.height() });
                                return;
                            }
                            var tmp1 = sb1;
                            self.gpu.freeScanout(&tmp1);
                        } else |_| {}
                    }
                    _ = drm.rmFb(fb0);
                }
                var tmp0 = sb0;
                self.gpu.freeScanout(&tmp0);
            } else |_| {}
        }

        for (0..self.state.slot_count) |i| {
            self.scanout[i] = try self.gpu.allocScanout(pipe.width(), pipe.height(), egl.DRM_FORMAT_XRGB8888);
            const d = &self.scanout[i].desc;
            self.fb_ids[i] = drm.addFb2(d.width, d.height, d.format, self.scanout[i].handle, d.planes[0].pitch, d.planes[0].offset, d.planes[0].modifier) orelse return error.AddFbFailed;
        }

        const want_gpu_ss = ss.active and self.gpu.hasDownscale();
        const off_w = if (want_gpu_ss) ss.render_w else pipe.width();
        const off_h = if (want_gpu_ss) ss.render_h else pipe.height();
        if (want_gpu_ss or (want_gamut and self.gpu.hasGamut())) {
            if (self.offscreen.fbo != 0) self.gpu.destroyTarget(&self.offscreen);
            if (self.gpu.createOffscreenTarget(off_w, off_h)) |t| {
                self.offscreen = t;
                self.gamut_offscreen_full = true;
                if (want_gamut) {
                    self.gamut_mat = drm_dcp.srgbToPanelMatrix(pipe.edid);
                    self.gamut_active = true;
                }
                if (want_gpu_ss) {
                    self.width = ss.render_w;
                    self.height = ss.render_h;
                    self.supersample_gpu = true;
                    std.debug.print("segel: supersample_2x: gpu-catmull ({d}x{d} -> {d}x{d})\n", .{ ss.render_w, ss.render_h, pipe.width(), pipe.height() });
                }
            } else |_| {
                self.gamut_active = false;
                self.supersample_gpu = false;
            }
        }
    }

    fn planPlanes(self: *OutputRenderer, drm: *const drm_dcp.DrmDevice, rep: *FrameReport) struct { sp.Plan, drm_dcp.FrameCommit } {
        const none: drm_dcp.FrameCommit = .{ .primary_fb_id = 0 };
        const wl = self.wl orelse return .{ .{}, none };
        const pipe = &self.pipe.?;
        if (self.planes.dev.fd < 0 or self.locked or self.sao_active or self.gamut_active or self.supersample_hw or self.supersample_gpu or self.draw_all or self.shot_due or self.state.needs_modeset) return .{ .{}, none };
        const plan = sp.planFrame(&self.list, .{ .ctx = @ptrCast(wl), .func = clientBuffer }, &pipe.primary.formats, if (pipe.overlay) |*o| &o.formats else null);
        if (plan.primary == null and (plan.overlay == null or self.video_plane_off)) return .{ .{}, none };
        const key = plan.key();
        if (self.planes.rejected(key, self.frames)) return .{ .{}, none };
        var frame: drm_dcp.FrameCommit = .{ .primary_fb_id = self.fb_ids[0] };
        const ok = blk: {
            if (plan.primary) |u| {
                frame.primary_fb_id = self.planes.fbFor(&wl.buffers[u.buf.slot], 0) orelse break :blk false;
                frame.primary_src = u.src;
            }
            if (plan.overlay) |u| frame.plan = .{
                .overlay_active = true,
                .overlay_fb_id = self.planes.fbFor(&wl.buffers[u.buf.slot], if (plan.primary) |p| p.buf.serial else 0) orelse break :blk false,
                .overlay_dst = u.dst,
                .overlay_src = u.src,
            };
            if (self.planes.accepted == key) break :blk true;
            var batch: drm_dcp.AtomicBatch = .{};
            if (!drm_dcp.buildPageFlip(&batch, pipe, frame)) break :blk false;
            break :blk drm.commitBatch(&batch, drm_dcp.DRM_MODE_ATOMIC_TEST_ONLY);
        };
        if (!ok) {
            self.planes.reject(key, self.frames);
            rep.planes_refused = true;
            return .{ .{}, none };
        }
        self.planes.accepted = key;
        return .{ plan, frame };
    }

    fn clientBuffer(ctx: *const anyopaque, si: u16) ?sp.ClientBuffer {
        const wl: *const wl_server.NativeWaylandServer = @ptrCast(@alignCast(ctx));
        const slot = wl.surfaceDmabuf(si) orelse return null;
        const b = &wl.buffers[slot];
        if (b.width <= 0 or b.height <= 0) return null;
        return .{ .serial = b.serial, .slot = slot, .width = @intCast(b.width), .height = @intCast(b.height), .format = b.format, .modifier = b.dmabuf_planes[0].modifier };
    }

    fn baseHash(self: *OutputRenderer, wl: *const wl_server.NativeWaylandServer, video: ?usize) u64 {
        const Commits = struct {
            wl: *const wl_server.NativeWaylandServer,
            pub fn of(c: @This(), i: u16) u64 {
                return c.wl.surfaces[i].commit_count;
            }
        };
        const i = video orelse return self.list.contentHash(self.list.len, Commits{ .wl = wl });
        const src = self.list.cmds[i].texture.src;
        defer self.list.cmds[i].texture.src = src;
        self.list.cmds[i].texture.src = .{ .gl = .{ .name = 0 } };
        return self.list.contentHash(self.list.len, Commits{ .wl = wl });
    }

    fn commitPlanes(self: *OutputRenderer, drm: *const drm_dcp.DrmDevice, plan: *const sp.Plan, frame: drm_dcp.FrameCommit, slot: u8, rep: *FrameReport) bool {
        var batch: drm_dcp.AtomicBatch = .{};
        var out_fence: i32 = -1;
        var f = frame;
        f.out_fence = &out_fence;
        if (!drm_dcp.buildPageFlip(&batch, &self.pipe.?, f) or !drm.commitBatchUser(&batch, self.state.commitFlags(), slot)) {
            closeFd(&out_fence);
            self.state.commitFailed();
            self.planes.reject(plan.key(), self.frames);
            rep.planes_refused = true;
            return false;
        }
        rep.out_fence = out_fence >= 0;
        self.leaveFront(slot, &out_fence);
        self.state.committed(slot);
        self.holdPlanes(plan, rep);
        rep.rendered = true;
        rep.committed = true;
        rep.direct = true;
        self.frames += 1;
        self.dirty = false;
        return true;
    }

    fn leaveFront(self: *OutputRenderer, next: u8, out_fence: *i32) void {
        if (self.state.front) |f| if (f != drm_dcp.ScanoutState.DIRECT and f != next) {
            closeFd(&self.out_fences[f]);
            self.out_fences[f] = out_fence.*;
            return;
        };
        closeFd(out_fence);
    }

    fn holdPlanes(self: *OutputRenderer, plan: *const sp.Plan, rep: *FrameReport) void {
        self.planes.holds.queue(if (plan.primary) |u| u.buf.serial else 0, if (plan.overlay) |u| u.buf.serial else 0);
        rep.overlay = plan.overlay != null;
        rep.video = rep.overlay and plan.primary == null;
    }

    fn renderScanout(self: *OutputRenderer, drm: *const drm_dcp.DrmDevice, rep_in: FrameReport) FrameReport {
        var rep = rep_in;
        const pipe = &self.pipe.?;
        const slot = self.state.acquire() orelse return rep;
        if (!drm_dcp.fenceSignaled(self.out_fences[slot])) return rep;
        closeFd(&self.out_fences[slot]);
        var plan, const planes = self.planPlanes(drm, &rep);
        const frame_damage = self.damage;
        for (&self.slot_damage, &self.slot_full) |*sd, *sf| {
            if (frame_damage) |d| sd.* = sd.unite(d) else sf.* = true;
        }
        self.damage = null;
        const base = if (self.wl) |wl| self.baseHash(wl, if (plan.direct()) null else if (plan.overlay) |u| u.cmd else null) else 0;
        if (plan.direct()) {
            if (self.commitPlanes(drm, &plan, planes, drm_dcp.ScanoutState.DIRECT, &rep)) {
                self.slot_full = @splat(true);
                self.planes.glass_stale = true;
                return rep;
            }
            plan = .{};
        } else if (plan.overlay != null and !self.unhashed_change and base == self.planes.base_hash) if (self.state.front) |f| if (f != drm_dcp.ScanoutState.DIRECT) {
            var again = planes;
            again.primary_fb_id = self.fb_ids[f];
            if (self.commitPlanes(drm, &plan, again, f, &rep)) {
                for (self.list.items()) |c| if (c == .glass and c.glass.rebuild) {
                    self.planes.glass_stale = true;
                };
                return rep;
            }
            plan = .{};
        };
        if (self.planes.glass_stale) for (self.list.cmds[0..self.list.len]) |*c| if (c.* == .glass) {
            c.glass.rebuild = true;
        };
        self.planes.glass_stale = false;
        const use_offscreen = (self.gamut_active or self.supersample_gpu) and self.offscreen.fbo != 0;
        const slot_dmg: ?dl.Rect = if (self.slot_full[slot]) null else self.slot_damage[slot];
        if (use_offscreen) {
            self.limitList(if (self.gamut_offscreen_full) null else frame_damage, &rep);
            self.gamut_offscreen_full = false;
        } else {
            self.limitList(slot_dmg, &rep);
        }
        self.slot_full[slot] = false;
        self.slot_damage[slot] = .{};
        // Harvest previous async GPU fence timing sample without blocking the render thread.
        if (self.gpu_sample_fence >= 0 and drm_dcp.fenceSignaled(self.gpu_sample_fence)) {
            if (drm_dcp.fenceTimestampNs(self.gpu_sample_fence)) |ts| {
                if (ts >= self.gpu_sample_start_ns) {
                    const dt_us = (ts - self.gpu_sample_start_ns) / 1000;
                    rep.gpu_us = @intCast(@min(dt_us, std.math.maxInt(u32)));
                }
            }
            closeFd(&self.gpu_sample_fence);
        }
        const t0 = monoNs();
        const st = if (use_offscreen) blk: {
            const s = self.gpu.drawCached(&self.list, &self.offscreen, self.atlas, self.cache_glass);
            if (self.supersample_gpu) {
                self.gpu.blitDownscale(&self.offscreen, &self.scanout[slot].target, self.gamut_mat, self.gamut_active, slot_dmg);
            } else {
                self.gpu.blitGamut(&self.offscreen, &self.scanout[slot].target, self.gamut_mat, slot_dmg);
            }
            break :blk s;
        } else self.gpu.drawCached(&self.list, &self.scanout[slot].target, self.atlas, self.cache_glass);
        rep.skipped = st.skipped;
        rep.bg_built = st.bg_built;
        rep.rendered = true;
        var in_fence = self.gpu.createFenceFd();
        defer closeFd(&in_fence);
        if (in_fence < 0) {
            self.gpu.finish();
            if (t0 >= self.gpu_sample_ns) {
                rep.gpu_us = elapsedUs(t0);
                self.gpu_sample_ns = t0 + std.time.ns_per_s;
            }
        } else if (t0 >= self.gpu_sample_ns and self.gpu_sample_fence < 0) {
            const dup_rc = linux.fcntl(in_fence, linux.F.DUPFD_CLOEXEC, @as(usize, 0));
            if (linux.errno(dup_rc) == .SUCCESS) {
                self.gpu_sample_fence = @intCast(dup_rc);
                self.gpu_sample_start_ns = t0;
            }
            self.gpu_sample_ns = t0 + std.time.ns_per_s;
        }
        var out_fence: i32 = -1;
        const primary_src: ?plane.FBox = if (self.supersample_hw) .{ .x = 0, .y = 0, .w = @floatFromInt(self.width), .h = @floatFromInt(self.height) } else null;
        const frame: drm_dcp.FrameCommit = .{ .primary_fb_id = self.fb_ids[slot], .primary_src = primary_src, .plan = if (plan.overlay != null) planes.plan else .{}, .in_fence_fd = in_fence, .out_fence = &out_fence };
        var batch: drm_dcp.AtomicBatch = .{};
        const built = if (self.state.needs_modeset)
            drm_dcp.buildModeset(&batch, pipe, self.mode_blob, frame)
        else
            drm_dcp.buildPageFlip(&batch, pipe, frame);
        if (built and drm.commitBatchUser(&batch, self.state.commitFlags(), slot)) {
            rep.in_fence = in_fence >= 0;
            rep.out_fence = out_fence >= 0;
            self.leaveFront(slot, &out_fence);
            self.state.committed(slot);
            self.holdPlanes(&plan, &rep);
            self.planes.base_hash = base;
            self.unhashed_change = false;
            rep.committed = true;
        } else {
            closeFd(&out_fence);
            self.state.commitFailed();
            self.slot_full[slot] = true;
            if (plan.overlay != null) {
                self.planes.reject(plan.key(), self.frames);
                rep.planes_refused = true;
                return rep;
            }
        }
        self.frames += 1;
        self.dirty = false;
        return rep;
    }

    /// DPMS (zwlr_output_power_v1) on the scanout CRTC: ACTIVE=0 for off,
    /// ACTIVE=1 for on. Nothing to do without a pipe or while the seat is
    /// paused (resume re-applies it). False when not applied yet: a flip is
    /// still pending (a modeset then fails with EBUSY) or the kernel refused
    /// the commit; the caller retries next step.
    pub fn setPower(self: *OutputRenderer, drm: *const drm_dcp.DrmDevice, on: bool) bool {
        if (self.pipe == null or self.state.paused) return true;
        const pipe = &self.pipe.?;
        const active = self.state.powerCommit(on) orelse {
            self.state.powered(on);
            return true;
        };
        if (self.state.pending != null) return false;
        var batch: drm_dcp.AtomicBatch = .{};
        if (!drm_dcp.buildCrtcPower(&batch, pipe, active, self.mode_blob) or !drm.commitBatch(&batch, drm_dcp.ScanoutState.power_flags)) {
            self.state.commitFailed();
            return false;
        }
        self.state.powered(on);
        if (on) self.dirty = true;
        return true;
    }

    pub fn readbackRegion(self: *OutputRenderer, x: u32, y: u32, w: u32, h: u32, out: []u32) bool {
        if (w == 0 or h == 0 or x + w > self.width or y + h > self.height) return false;
        if (out.len < @as(usize, w) * h) return false;
        return switch (self.mode) {
            .none => false,
            .soft => blk: {
                for (0..h) |dy| {
                    const src_row = self.soft_fb[@as(usize, y + @as(u32, @intCast(dy))) * self.width + x ..][0..w];
                    @memcpy(out[dy * w ..][0..w], src_row);
                }
                break :blk true;
            },
            .gpu => self.res().gpu_ready and self.state.front != drm_dcp.ScanoutState.DIRECT and self.res().gpu.readPixelsRegion(if (self.pipe != null and !((self.gamut_active or self.supersample_gpu) and self.offscreen.fbo != 0)) &self.scanout[self.state.front orelse 0].target else &self.offscreen, x, y, w, h, out),
        };
    }

    pub fn readback(self: *OutputRenderer, out: []u32) bool {
        return self.readbackRegion(0, 0, self.width, self.height, out);
    }
};

pub const DamageLog = struct {
    pub const cap = 64;
    pub const Entry = struct {
        seq: u64 = 0,
        win_id: u64 = 0,
        x: i32 = 0,
        y: i32 = 0,
        w: i32 = 0,
        h: i32 = 0,
    };
    pub const Query = struct {
        count: usize = 0,
        overflowed: bool = false,
    };

    entries: [cap]Entry = @splat(.{}),
    count: u64 = 0,

    pub fn record(self: *DamageLog, seq: u64, win_id: u64, x: i32, y: i32, w: i32, h: i32) void {
        if (w <= 0 or h <= 0) return;
        self.entries[self.count % cap] = .{ .seq = seq, .win_id = win_id, .x = x, .y = y, .w = w, .h = h };
        self.count += 1;
    }

    pub fn since(self: *const DamageLog, win_id: u64, since_seq: u64, out: []Entry) Query {
        if (self.count == 0) return .{};
        var overflowed = false;
        const start = if (self.count > cap) blk: {
            const s = self.count - cap;
            if (since_seq < self.entries[s % cap].seq) overflowed = true;
            break :blk s;
        } else 0;
        var n: usize = 0;
        var idx = start;
        while (idx < self.count) : (idx += 1) {
            const e = self.entries[idx % cap];
            if (e.win_id != win_id or e.seq <= since_seq) continue;
            if (n < out.len) {
                out[n] = e;
                n += 1;
            } else {
                overflowed = true;
            }
        }
        return .{ .count = n, .overflowed = overflowed };
    }
};

pub const GestureTracker = struct {
    const Gesture = wl_server.NativeWaylandServer.Gesture;
    pub const mm_to_px: f32 = 8.0;

    active: ?Gesture = null,
    fingers: u8 = 0,
    client: usize = 0,
    scale: f32 = 1.0,

    pub fn feed(self: *GestureTracker, wl: *wl_server.NativeWaylandServer, target: ?usize, surface_obj_id: u32, time_ms: u32, ev: evdev.EmittedEvent) void {
        switch (ev) {
            .hold_begin => |h| _ = self.want(wl, target, surface_obj_id, time_ms, .hold, h.fingers),
            .hold_end => |e| if (self.active == .hold) self.end(wl, time_ms, e.cancelled),
            .swipe => |s| if (self.want(wl, target, surface_obj_id, time_ms, .swipe, s.fingers)) {
                wl.sendGestureUpdate(self.client, .swipe, time_ms, s.dx_mm * mm_to_px, s.dy_mm * mm_to_px, 1.0, 0);
            },
            .pinch => |p| if (self.want(wl, target, surface_obj_id, time_ms, .pinch, p.fingers)) {
                self.scale *= p.scale_delta;
                wl.sendGestureUpdate(self.client, .pinch, time_ms, p.dx_mm * mm_to_px, p.dy_mm * mm_to_px, self.scale, p.rotation_deg);
            },
            .gesture_end => |e| self.end(wl, time_ms, e.cancelled),
            else => {},
        }
    }

    fn want(self: *GestureTracker, wl: *wl_server.NativeWaylandServer, target: ?usize, surface_obj_id: u32, time_ms: u32, g: Gesture, fingers: u8) bool {
        if (self.active) |a| {
            if (a == g and self.fingers == fingers and target != null and target.? == self.client) return true;
            self.end(wl, time_ms, true);
        }
        const ci = target orelse return false;
        self.* = .{ .active = g, .fingers = fingers, .client = ci };
        wl.sendGestureBegin(ci, g, time_ms, surface_obj_id, fingers);
        return true;
    }

    pub fn end(self: *GestureTracker, wl: *wl_server.NativeWaylandServer, time_ms: u32, cancelled: bool) void {
        const g = self.active orelse return;
        wl.sendGestureEnd(self.client, g, time_ms, cancelled);
        self.* = .{};
    }
};

pub const DrmSyncobj = struct {
    drm: *const drm_dcp.DrmDevice,
    epoll_fd: i32 = -1,
};

pub fn drmSyncobjOps(s: *const DrmSyncobj) wl_server.SyncobjOps {
    const S = struct {
        fn get(ctx: ?*anyopaque) *const DrmSyncobj {
            return @ptrCast(@alignCast(ctx.?));
        }
        fn import(ctx: ?*anyopaque, fd: i32) ?u32 {
            return get(ctx).drm.syncobjFdToHandle(fd, 0);
        }
        fn ready(ctx: ?*anyopaque, handle: u32, point: u64) bool {
            return get(ctx).drm.syncobjSignaled(handle, point);
        }
        fn watch(ctx: ?*anyopaque, handle: u32, point: u64) i32 {
            const c = get(ctx);
            const rc = linux.eventfd(0, linux.EFD.CLOEXEC | linux.EFD.NONBLOCK);
            if (@as(isize, @bitCast(rc)) < 0) return -1;
            const efd: i32 = @intCast(rc);
            if (!c.drm.syncobjEventfd(handle, point, efd)) {
                _ = linux.close(efd);
                return -1;
            }
            if (c.epoll_fd >= 0) {
                var ev: linux.epoll_event = .{ .events = linux.EPOLL.IN, .data = .{ .fd = efd } };
                _ = linux.epoll_ctl(c.epoll_fd, linux.EPOLL.CTL_ADD, efd, &ev);
            }
            return efd;
        }
        fn unwatch(ctx: ?*anyopaque, fd: i32) void {
            const c = get(ctx);
            if (c.epoll_fd >= 0) _ = linux.epoll_ctl(c.epoll_fd, linux.EPOLL.CTL_DEL, fd, null);
            _ = linux.close(fd);
        }
        fn signal(ctx: ?*anyopaque, handle: u32, point: u64) void {
            _ = get(ctx).drm.syncobjTimelineSignal(handle, point);
        }
        fn destroy(ctx: ?*anyopaque, handle: u32) void {
            _ = get(ctx).drm.syncobjDestroy(handle);
        }
    };
    return .{ .ctx = @ptrCast(@constCast(s)), .import_timeline = S.import, .ready = S.ready, .watch = S.watch, .unwatch = S.unwatch, .signal = S.signal, .destroy_timeline = S.destroy };
}

fn dmabufDesc(b: *const wl_server.Buffer) egl.DmabufDesc {
    var d: egl.DmabufDesc = .{ .width = @intCast(@max(b.width, 0)), .height = @intCast(@max(b.height, 0)), .format = b.format };
    d.plane_count = b.dmabuf_plane_count;
    for (0..@min(b.dmabuf_plane_count, 4)) |i| {
        const p = b.dmabuf_planes[i];
        d.planes[i] = .{ .fd = p.fd, .offset = p.offset, .pitch = p.stride, .modifier = p.modifier };
    }
    return d;
}

pub const Policy = struct {
    ctx: *anyopaque,
    input: *const fn (ctx: *anyopaque, events: []const evdev.EmittedEvent) void,
    compose: *const fn (ctx: *anyopaque) void,
};

pub const NativeCompositor = struct {
    epoll_fd: i32 = -1,
    policy: ?Policy = null,
    sgtg2_watcher: EpollFdWatcher = .{},
    wl: wl_server.NativeWaylandServer = .{},
    drm: drm_dcp.DrmDevice = .{},
    drm_dev_id: i32 = -1,
    seat: session.Session = .none,
    drm_card_buf: [32]u8 = @splat(0),
    hotplug: session.HotplugMonitor = .{},
    evdev_mgr: evdev.EvdevManager = .{},
    sgtg2: sgtg2_pool.Sgtg2Pool = .{},
    scene: scene_mod.Scene = .{},

    tp_cfg: touchpad.Config = .{},
    user_speed: f32 = 0.55,
    natural_scroll: bool = true,
    session_active: bool = true,
    running: bool = true,

    cursor_x: f32 = 640.0,
    cursor_y: f32 = 400.0,
    frame_count: u64 = 0,
    last_page_flip_seq: u32 = 0,
    present: frame_facts.PresentClock = .{},
    last_power_mode: u32 = 1,
    last_locked: bool = false,
    gestures: GestureTracker = .{},
    watched_client_fds: [wl_server.MAX_CLIENTS]i32 = @splat(-1),
    last_layout_hash: u64 = 0,
    placed: [wl_server.MAX_TOPLEVELS]scene_mod.PlacedWindow = undefined,
    placed_count: usize = 0,
    out: OutputRenderer = .{},
    sao: sao_mod.SaoController = .{},
    sao_path_buf: [128]u8 = @splat(0),
    sao_path_len: usize = 0,
    sao_watched_fd: i32 = -1,
    sao_last_active: bool = false,
    mirrors: [wl_server.MAX_OUTPUTS]OutputRenderer = @splat(.{}),
    mirror_scale: [wl_server.MAX_OUTPUTS]f32 = @splat(1.0),
    sgtg2_dirty: bool = false,
    syncobj: DrmSyncobj = .{ .drm = undefined },
    syncobj_node: drm_dcp.DrmDevice = .{},

    pub fn syncSaoGuards(self: *NativeCompositor) void {
        const active = self.sao.blocksUntrustedIo();
        self.wl.setSao(active);
        self.evdev_mgr.drop_virtual = self.wl.seat.route(.roder) == .drop;
        self.out.sao_active = active;
    }

    fn syncSaoWatch(self: *NativeCompositor) void {
        const want = self.sao.sock_fd;
        if (self.sao_watched_fd == want) return;
        if (self.sao_watched_fd >= 0) self.epollDel(self.sao_watched_fd);
        if (want >= 0) self.epollAdd(want);
        self.sao_watched_fd = want;
    }

    fn offerPlanes(self: *NativeCompositor, pipe: *const drm_dcp.OutputPipe) void {
        self.out.planes.dev = self.drm.openSibling();
        if (self.out.planes.dev.fd < 0) return;
        self.out.wl = &self.wl;
        self.wl.scanout_hook = .{ .ctx = @ptrCast(&self.out), .func = onPlane };
        const f = &self.wl.scanout_formats;
        f.device = self.drm.deviceNumber();
        for ([_]u32{ egl.DRM_FORMAT_XRGB8888, egl.DRM_FORMAT_XBGR8888, egl.DRM_FORMAT_XRGB2101010 }) |fmt| {
            var entries: [f.entries.len]drm_dcp.PlaneFormats.Entry = undefined;
            for (entries[0..pipe.primary.formats.append(fmt, &entries, 0)]) |e| {
                if (f.len == f.entries.len) break;
                f.entries[f.len] = .{ .format = e.format, .modifier = e.modifier };
                f.len += 1;
            }
        }
    }

    fn onPlane(ctx: *anyopaque, serial: u64) bool {
        const out: *const OutputRenderer = @ptrCast(@alignCast(ctx));
        return out.planes.holds.held(serial);
    }

    fn serviceScreencopy(self: *NativeCompositor) void {
        if (self.out.planes.active() and self.session_active and self.wl.outputPowerMode(0) != 0) {
            if (!self.out.draw_all) self.out.dirty = true;
            self.out.draw_all = true;
            return;
        }
        self.out.draw_all = false;
        const w: u32 = self.out.width;
        const h: u32 = self.out.height;
        const px = std.heap.page_allocator.alloc(u32, @as(usize, w) * h) catch
            return self.wl.completeScreencopy(null, 0, 0, monoNs());
        defer std.heap.page_allocator.free(px);
        const ok = w > 0 and h > 0 and self.out.readback(px);
        self.wl.completeScreencopy(if (ok) px else null, w, h, monoNs());
    }

    fn tickSao(self: *NativeCompositor, now_ms: i64) void {
        if (self.sao_path_len > 0 and self.sao.sock_fd < 0) {
            _ = self.sao.connectIfNeeded(self.sao_path_buf[0..self.sao_path_len], now_ms);
        }
        self.syncSaoWatch();
        var changed = self.sao.pollSocket(now_ms);
        self.syncSaoWatch();
        if (self.sao.tick(now_ms)) changed = true;
        const active = self.sao.blocksUntrustedIo();
        self.syncSaoGuards();
        if ((changed and active) or active != self.sao_last_active) {
            self.sao_last_active = active;
            self.scene.full_damage = true;
            self.out.dirty = true;
        }
    }

    fn epollAdd(self: *const NativeCompositor, fd: i32) void {
        if (self.epoll_fd < 0 or fd < 0) return;
        var ev: linux.epoll_event = .{
            .events = linux.EPOLL.IN | linux.EPOLL.ERR | linux.EPOLL.HUP,
            .data = .{ .fd = fd },
        };
        _ = linux.epoll_ctl(self.epoll_fd, linux.EPOLL.CTL_ADD, fd, &ev);
    }

    fn epollDel(self: *const NativeCompositor, fd: i32) void {
        if (self.epoll_fd < 0 or fd < 0) return;
        _ = linux.epoll_ctl(self.epoll_fd, linux.EPOLL.CTL_DEL, fd, null);
    }

    pub fn initHeadless(self: *NativeCompositor, cfg: Config) !void {
        try self.initCore(cfg);
        errdefer self.deinit();
        try self.initRenderer(cfg, -1);
        if (cfg.render != .none) self.enableHeadlessSyncobj();
    }

    fn enableHeadlessSyncobj(self: *NativeCompositor) void {
        const rc = linux.open("/dev/dri/renderD128", .{ .ACCMODE = .RDWR, .CLOEXEC = true }, 0);
        if (@as(isize, @bitCast(rc)) < 0) return;
        self.syncobj_node = drm_dcp.DrmDevice.init(@intCast(rc));
        if (!self.syncobj_node.supportsSyncobjTimeline()) return self.syncobj_node.close();
        self.syncobj = .{ .drm = &self.syncobj_node, .epoll_fd = self.epoll_fd };
        self.wl.syncobj_ops = drmSyncobjOps(&self.syncobj);
    }

    fn initRenderer(self: *NativeCompositor, cfg: Config, drm_fd: i32) !void {
        if (cfg.render == .none) return;
        try self.out.init(cfg.render, @intCast(self.wl.output_w), @intCast(self.wl.output_h), drm_fd);
        if (cfg.text) {
            const a = try std.heap.page_allocator.create(font.FontAtlas);
            a.init();
            if (a.isReady()) self.out.atlas = a else {
                a.deinit();
                std.heap.page_allocator.destroy(a);
            }
        }
        self.wl.commit_hook = self.out.commitHook();
        self.sgtg2.setTexOps(self.out.texOps());
    }

    const default_compositor: NativeCompositor = .{};

    fn initCore(self: *NativeCompositor, cfg: Config) !void {
        @memcpy(std.mem.asBytes(self), std.mem.asBytes(&default_compositor));
        hotswap.initDefaults();
        const ep_rc = linux.epoll_create1(linux.EPOLL.CLOEXEC);
        if (@as(isize, @bitCast(ep_rc)) < 0) return error.EpollCreateFailed;
        self.epoll_fd = @intCast(ep_rc);
        self.sgtg2_watcher = .{ .epoll_fd = self.epoll_fd };

        self.wl.output_w = cfg.output_w;
        self.wl.output_h = cfg.output_h;
        self.wl.output_scale = cfg.output_scale;
        self.wl.output_scale_120 = cfg.output_scale_120;
        self.wl.layout = cfg.layout;
        self.user_speed = cfg.pointer_speed;
        self.natural_scroll = cfg.natural_scroll;

        self.evdev_mgr = try evdev.EvdevManager.init();
        self.epollAdd(self.evdev_mgr.epoll_fd);

        if (cfg.wayland_sock_path) |wpath| {
            try self.wl.bindSocket(wpath);
            self.epollAdd(self.wl.listen_fd);
        }

        if (cfg.sgtg2_sock_path) |spath| {
            self.sgtg2.initAtPath(spath, self.sgtg2_watcher.watcher(), null);
        }

        if (cfg.sao_sock_path) |saopath| {
            const n = @min(saopath.len, self.sao_path_buf.len);
            @memcpy(self.sao_path_buf[0..n], saopath[0..n]);
            self.sao_path_len = n;
            _ = self.sao.connectIfNeeded(self.sao_path_buf[0..self.sao_path_len], monoMs());
            self.syncSaoWatch();
        }
    }

    pub fn initDrm(self: *NativeCompositor, cfg: Config) !void {
        try self.initCore(cfg);
        errdefer self.deinit();

        if (try session.openNamedCard()) |fd| {
            self.drm = drm_dcp.DrmDevice.init(fd);
        } else {
            self.seat = try session.Session.open(.{ .seatd_sock_path = cfg.seatd_sock_path, .dbus_sock_path = cfg.dbus_sock_path });
            self.epollAdd(self.seat.fd());
            self.session_active = self.seat.isActive();

            const card = cfg.drm_card_path orelse session.detectKmsCard(&self.drm_card_buf);
            const opened = try self.seat.openDevice(card);
            self.drm_dev_id = opened.device_id;
            self.drm = drm_dcp.DrmDevice.init(opened.fd);
        }
        self.enableSyncobj();
        const topo = self.drm.discoverTopology();
        for (topo.connectors[0..topo.connector_count]) |conn| {
            if (conn.connected and conn.pref_w > 0 and conn.pref_h > 0) {
                self.wl.output_w = @intCast(conn.pref_w);
                self.wl.output_h = @intCast(conn.pref_h);
                break;
            }
        }
        self.epollAdd(self.drm.fd);
        try self.initRenderer(cfg, if (cfg.render == .gpu) self.drm.fd else -1);
        if (cfg.render == .gpu) {
            const pipe = drm_dcp.selectOutputPipe(&topo) orelse return error.NoOutputPipe;
            const nominal_scale = @as(f32, @floatFromInt(cfg.output_scale_120)) / 120.0;
            try self.out.setupScanout(&self.drm, pipe, nominal_scale);
            if (self.out.supersample_hw or self.out.supersample_gpu) {
                self.wl.output_w = @intCast(self.out.width);
                self.wl.output_h = @intCast(self.out.height);
                self.wl.output_scale = 2;
                self.wl.output_scale_120 = 240;
            }
            self.offerPlanes(&pipe);
        }

        if (session.HotplugMonitor.open()) |hp| {
            self.hotplug = hp;
            self.epollAdd(self.hotplug.fd);
        } else |_| {}

        _ = self.scanInputDevices("/dev/input");
    }

    pub fn openInputDevice(self: *NativeCompositor, path: []const u8) bool {
        if (self.seat.fd() < 0) return false;
        if (self.evdev_mgr.findByPath(path) != null) return false;
        const opened = self.seat.openDevice(path) catch |err| {
            var lbuf: [256]u8 = undefined;
            if (std.fmt.bufPrint(&lbuf, "segel: input: cannot open {s}: {s}\n", .{ path, @errorName(err) })) |line| {
                _ = linux.write(2, line.ptr, line.len);
            } else |_| {}
            return false;
        };
        var dev = evdev.EvdevDevice.initFromFd(opened.fd);
        if (dev.is_evdev and dev.kind == .unknown) {
            dev.close();
            _ = self.seat.closeDevice(opened.device_id);
            return false;
        }
        dev.km.layout = self.wl.layout;
        const slot = self.evdev_mgr.addDevice(dev, opened.device_id, path) orelse {
            dev.close();
            _ = self.seat.closeDevice(opened.device_id);
            return false;
        };
        self.evdev_mgr.slots[slot].session_owned = true;
        const attached = &self.evdev_mgr.slots[slot].dev;
        if (attached.name_len > 0) {
            var lbuf: [256]u8 = undefined;
            if (std.fmt.bufPrint(&lbuf, "segel: input: {s} \"{s}\" ({s})\n", .{ @tagName(attached.kind), attached.name(), path })) |line| {
                _ = linux.write(2, line.ptr, line.len);
            } else |_| {}
        }
        return true;
    }

    pub fn scanInputDevices(self: *NativeCompositor, dir_path: [*:0]const u8) usize {
        var nums: [evdev.EvdevManager.MAX_DEVICES * 2]u32 = undefined;
        const count = session.listInputEventNodes(dir_path, &nums);
        const dir_slice = std.mem.span(dir_path);
        var opened: usize = 0;
        for (nums[0..count]) |num| {
            var pbuf: [160]u8 = undefined;
            const full = std.fmt.bufPrint(&pbuf, "{s}/event{d}", .{ dir_slice, num }) catch continue;
            if (self.openInputDevice(full)) opened += 1;
        }
        return opened;
    }

    fn reopenPausedInputDevices(self: *NativeCompositor) void {
        if (self.seat.fd() < 0) return;
        for (&self.evdev_mgr.slots) |*s| {
            if (!s.used or !s.paused or s.path_len == 0) continue;
            var pbuf: [128]u8 = s.path_buf;
            const p = pbuf[0..s.path_len];
            const old_id = s.dev_id;
            const opened = self.seat.openDevice(p) catch continue;
            if (old_id >= 0) _ = self.seat.closeDevice(old_id);
            s.dev_id = opened.device_id;
            if (!self.evdev_mgr.resumeDeviceByDevId(opened.device_id, opened.fd)) {
                _ = linux.close(opened.fd);
            }
        }
    }

    pub fn deinit(self: *NativeCompositor) void {
        if (self.sao_watched_fd >= 0) {
            self.epollDel(self.sao_watched_fd);
            self.sao_watched_fd = -1;
        }
        self.sao.deinit();
        self.sgtg2.deinit();
        for (&self.mirrors) |*m| m.deinit(null);
        self.out.deinit(&self.drm);
        if (self.out.atlas) |a| {
            a.deinit();
            std.heap.page_allocator.destroy(a);
            self.out.atlas = null;
        }
        self.wl.commit_hook = .{};
        if (self.seat.fd() >= 0) {
            for (self.evdev_mgr.slots) |s| {
                if (s.used and s.session_owned and s.dev_id >= 0) _ = self.seat.closeDevice(s.dev_id);
            }
        }
        self.evdev_mgr.deinit();
        self.hotplug.close();
        if (self.drm_dev_id >= 0 and self.seat.fd() >= 0) {
            _ = self.seat.closeDevice(self.drm_dev_id);
            self.drm_dev_id = -1;
        }
        self.drm.close();
        self.seat.close();
        self.wl.deinit();
        self.syncobj_node.close();
        if (self.epoll_fd >= 0) {
            _ = linux.close(self.epoll_fd);
            self.epoll_fd = -1;
        }
    }

    pub fn attachSeatFd(self: *NativeCompositor, fd: i32) void {
        self.seat = .{ .seatd = session.SeatdClient.initFromFd(fd) };
        self.session_active = self.seat.isActive();
        self.epollAdd(self.seat.fd());
    }

    pub fn attachElogindFd(self: *NativeCompositor, fd: i32) void {
        self.seat = .{ .elogind = session.ElogindClient.initFromFd(fd) };
        self.session_active = self.seat.isActive();
        self.epollAdd(self.seat.fd());
    }

    pub fn attachHotplugFd(self: *NativeCompositor, fd: i32) void {
        self.hotplug = .{ .fd = fd };
        self.epollAdd(self.hotplug.fd);
    }

    pub fn attachDrmFd(self: *NativeCompositor, fd: i32) void {
        self.drm = drm_dcp.DrmDevice.init(fd);
        self.epollAdd(self.drm.fd);
    }

    pub fn exportPhoenix(self: *const NativeCompositor) wl_server.PhoenixSnapshot {
        return self.wl.exportPhoenix(self.drm.fd);
    }

    pub fn importPhoenix(self: *NativeCompositor, snap: wl_server.PhoenixSnapshot) !void {
        @memcpy(std.mem.asBytes(self), std.mem.asBytes(&default_compositor));
        hotswap.initDefaults();
        const ep_rc = linux.epoll_create1(linux.EPOLL.CLOEXEC);
        if (@as(isize, @bitCast(ep_rc)) < 0) return error.EpollCreateFailed;
        self.epoll_fd = @intCast(ep_rc);
        self.sgtg2_watcher = .{ .epoll_fd = self.epoll_fd };
        try self.wl.importPhoenixInto(snap);
        self.evdev_mgr = try evdev.EvdevManager.init();
        self.epollAdd(self.evdev_mgr.epoll_fd);
        if (self.wl.listen_fd >= 0) self.epollAdd(self.wl.listen_fd);
        if (snap.drm_fd >= 0) {
            self.drm = drm_dcp.DrmDevice.init(snap.drm_fd);
            self.epollAdd(self.drm.fd);
            self.enableSyncobj();
        }
        self.syncClientEpoll();
    }

    fn enableSyncobj(self: *NativeCompositor) void {
        if (!self.drm.supportsSyncobjTimeline()) return;
        self.syncobj = .{ .drm = &self.drm, .epoll_fd = self.epoll_fd };
        self.wl.syncobj_ops = drmSyncobjOps(&self.syncobj);
    }

    fn syncClientEpoll(self: *NativeCompositor) void {
        for (0..wl_server.MAX_CLIENTS) |i| {
            const want: i32 = if (self.wl.clients[i].used) self.wl.clients[i].fd else -1;
            const prev = self.watched_client_fds[i];
            if (prev != want) {
                if (prev >= 0) self.epollDel(prev);
                if (want >= 0) self.epollAdd(want);
                self.watched_client_fds[i] = want;
            }
        }
    }

    fn ensureFocus(self: *NativeCompositor) void {
        if (self.wl.keyboardFocus() != null) return;
        for (self.wl.toplevels) |tl| {
            if (!tl.used) continue;
            const h = self.wl.surfaceHandle(tl.surface_idx) orelse continue;
            self.wl.claimKeyboard(.window, h);
            self.wl.movePointerFocus(h, self.cursor_x, self.cursor_y);
            return;
        }
    }

    pub fn routeInputEvents(self: *NativeCompositor, events: []const evdev.EmittedEvent) void {
        const log_w: f32 = @floatFromInt(@divTrunc(self.wl.output_w, @max(self.wl.output_scale, 1)));
        const log_h: f32 = @floatFromInt(@divTrunc(self.wl.output_h, @max(self.wl.output_scale, 1)));
        const time_ms: u32 = @truncate(self.frame_count * 16);

        self.wl.notifyActivity(monoMs());
        if (!self.wl.seat.locked) self.ensureFocus() else if (self.wl.keyboardFocus() == null) return;
        const target_ci = self.wl.keyboardClient();
        const target_sid = if (self.wl.surface(self.wl.keyboardFocus())) |s| s.obj_id else 0;

        for (events) |ev| {
            switch (ev) {
                .key => |k| {
                    if (target_ci) |ci| {
                        self.wl.sendKeyboardKey(ci, time_ms, k.evdev_code, k.pressed);
                        const depressed: u32 =
                            (if ((k.mods & keymap.km_mod_shift) != 0) @as(u32, 1) else 0) |
                            (if ((k.mods & keymap.km_mod_ctrl) != 0) @as(u32, 4) else 0) |
                            (if ((k.mods & keymap.km_mod_alt) != 0) @as(u32, 8) else 0) |
                            (if ((k.mods & keymap.km_mod_super) != 0) @as(u32, 64) else 0);
                        const locked: u32 = if ((k.mods & keymap.km_mod_caps) != 0) @as(u32, 2) else 0;
                        self.wl.mods_depressed = depressed;
                        self.wl.mods_locked = locked;
                        self.wl.sendKeyboardModifiers(ci, depressed, 0, locked, 0);
                        _ = self.sgtg2.forwardInput(ci + 1, .{
                            .kind = @intFromEnum(sgtg2.InputKind.key),
                            .mods = k.mods,
                            .state = if (k.pressed) 1 else 0,
                            .keysym = k.keysym,
                            .keycode = k.evdev_code,
                        });
                    }
                },
                .pointer_motion => |m| {
                    self.cursor_x = std.math.clamp(self.cursor_x + m.dx, 0.0, log_w);
                    self.cursor_y = std.math.clamp(self.cursor_y + m.dy, 0.0, log_h);
                    if (target_ci) |ci| {
                        self.wl.sendPointerMotion(ci, time_ms, self.cursor_x, self.cursor_y);
                    }
                },
                .pointer_button => |b| {
                    if (target_ci) |ci| {
                        self.wl.sendPointerButton(ci, time_ms, b.button, b.pressed);
                    }
                },
                .scroll => |s| {
                    if (target_ci) |ci| {
                        self.wl.sendPointerAxisBundle(ci, time_ms, @intFromEnum(s.source), s.natural, s.dx, s.dy, s.v120_x, s.v120_y);
                    }
                },
                .scroll_stop => |st| {
                    if (target_ci) |ci| {
                        self.wl.sendPointerAxisStopBundle(ci, time_ms, @intFromEnum(st.source), st.vertical, st.horizontal);
                    }
                },
                .hold_begin, .hold_end, .swipe, .pinch, .gesture_end => self.gestures.feed(&self.wl, target_ci, target_sid, time_ms, ev),
                else => {},
            }
        }
    }

    fn deliverInput(self: *NativeCompositor, events: []const evdev.EmittedEvent) void {
        if (self.policy) |p| p.input(p.ctx, events) else self.routeInputEvents(events);
    }

    pub fn ensureVirtualEvdev(self: *NativeCompositor, kind: evdev.DeviceKind) ?usize {
        const path = switch (kind) {
            .touchpad => "virtual:touchpad",
            .keyboard => "virtual:keyboard",
            .mouse => "virtual:mouse",
            else => return null,
        };
        if (self.evdev_mgr.findByPath(path)) |idx| return idx;
        var dev: evdev.EvdevDevice = .{ .kind = kind, .fd = -1, .is_virtual = false };
        if (kind == .touchpad) {
            const spi_res = evdev.touchSizeResPerMm(.{ .minimum = 0, .maximum = 5000, .resolution = 0 }, 95.0);
            dev.cal_x = .{ .min = -5600, .max = 5705, .res_per_mm = 95.0 };
            dev.cal_y = .{ .min = -7400, .max = 200, .res_per_mm = 95.0 };
            dev.cal_major_res = spi_res;
            dev.cal_minor_res = spi_res;
            dev.tp.width_mm = dev.cal_x.spanMm();
            dev.tp.height_mm = dev.cal_y.spanMm();
        } else if (kind == .keyboard) {
            dev.km.layout = self.wl.layout;
        }
        return self.evdev_mgr.addVirtualDevice(dev, path);
    }

    pub fn injectEvdevEvents(self: *NativeCompositor, kind: evdev.DeviceKind, raw_events: []const evdev.InputEvent) usize {
        const idx = self.ensureVirtualEvdev(kind) orelse return 0;
        var total: usize = 0;
        var offset: usize = 0;
        while (offset < raw_events.len) {
            const chunk_end = @min(offset + 32, raw_events.len);
            var out: [64]evdev.EmittedEvent = undefined;
            const n = self.evdev_mgr.feedDeviceEvents(idx, raw_events[offset..chunk_end], self.tp_cfg, self.user_speed, self.natural_scroll, &out);
            if (n > 0 and self.session_active) self.deliverInput(out[0..n]);
            total += n;
            offset = chunk_end;
        }
        return total;
    }

    pub fn tickInputDeadlines(self: *NativeCompositor, now_ms: i64) usize {
        var out: [32]evdev.EmittedEvent = undefined;
        const n = self.evdev_mgr.tickDeadlines(now_ms, &out);
        if (n > 0 and self.session_active) self.deliverInput(out[0..n]);
        return n;
    }

    pub fn dumpInputTrace(self: *const NativeCompositor, path: []const u8) !usize {
        return self.evdev_mgr.dumpTrace(path);
    }

    pub fn replayInputTrace(self: *NativeCompositor, path: []const u8) !usize {
        var hdr: evdev.TraceHeader = .{};
        const recs = try std.heap.page_allocator.alloc(evdev.TraceRecord, evdev.EvdevManager.TRACE_CAP);
        defer std.heap.page_allocator.free(recs);
        const count = try evdev.EvdevManager.loadTraceFile(path, &hdr, recs);
        if (self.ensureVirtualEvdev(.touchpad)) |tp_idx| {
            const dev = &self.evdev_mgr.slots[tp_idx].dev;
            dev.cal_x = .{ .min = hdr.cal_x_min, .max = hdr.cal_x_max, .res_per_mm = hdr.cal_x_res };
            dev.cal_y = .{ .min = hdr.cal_y_min, .max = hdr.cal_y_max, .res_per_mm = hdr.cal_y_res };
            dev.cal_major_res = hdr.cal_major_res;
            dev.cal_minor_res = hdr.cal_minor_res;
            dev.tp.width_mm = dev.cal_x.spanMm();
            dev.tp.height_mm = dev.cal_y.spanMm();
        }
        var total: usize = 0;
        for (recs[0..count]) |rec| {
            const kind: evdev.DeviceKind = switch (rec.dev_kind) {
                @intFromEnum(evdev.DeviceKind.keyboard) => .keyboard,
                @intFromEnum(evdev.DeviceKind.mouse) => .mouse,
                @intFromEnum(evdev.DeviceKind.touchpad) => .touchpad,
                else => continue,
            };
            const ie = [1]evdev.InputEvent{rec.toInputEvent()};
            total += self.injectEvdevEvents(kind, &ie);
        }
        return total;
    }

    fn syncSceneLayout(self: *NativeCompositor) usize {
        var wins: [wl_server.MAX_TOPLEVELS]scene_mod.PlacedWindow = undefined;
        var count: usize = 0;
        const log_w = @divTrunc(self.wl.output_w, @max(self.wl.output_scale, 1));
        const log_h = @divTrunc(self.wl.output_h, @max(self.wl.output_scale, 1));
        const out_box: clip.Box = .{ .x = 0, .y = 0, .w = log_w, .h = log_h };

        for (self.wl.toplevels, 0..) |tl, ti| {
            if (!tl.used) continue;
            const win_id: u64 = @intCast(ti + 1);
            const surf_obj_id: u32 = if (tl.surface_idx < self.wl.surfaces.len) self.wl.surfaces[tl.surface_idx].obj_id else 0;
            self.sgtg2.bindWindow(win_id, sgtg2_pool.surfaceKey(self.wl.clients[tl.client_idx].pid, surf_obj_id), tl.title());
            wins[count] = .{
                .win_id = win_id,
                .x = out_box.x,
                .y = out_box.y,
                .w = out_box.w,
                .h = out_box.h,
                .fullscreen = tl.fullscreen,
                .opaque_surface = true,
            };
            count += 1;
        }

        if (count > 1) {
            const slot_w = @divTrunc(log_w, @as(i32, @intCast(count)));
            for (0..count) |i| {
                wins[i].x = @as(i32, @intCast(i)) * slot_w;
                wins[i].w = if (i + 1 == count) log_w - wins[i].x else slot_w;
            }
        }

        var h: u64 = count;
        for (wins[0..count]) |w| {
            h = h *% 1315423911 ^ w.win_id ^ (@as(u64, @intCast(@max(w.w, 0))) << 16) ^ (@as(u64, @intCast(@max(w.x, 0))) << 32);
        }
        @memcpy(self.placed[0..count], wins[0..count]);
        self.placed_count = count;
        if (h != self.last_layout_hash) {
            self.out.dirty = true;
            self.scene.stageLayout(wins[0..count], &.{}, @intCast(self.frame_count * 16));
            self.last_layout_hash = h;
        }
        return count;
    }

    fn applyProtocolRequests(self: *NativeCompositor) void {
        var evs: [wl_server.MAX_VIRTUAL_INPUT]evdev.EmittedEvent = undefined;
        var n: usize = 0;
        while (self.wl.popVirtualInput()) |vi| {
            switch (vi) {
                .motion => |m| {
                    evs[n] = .{ .pointer_motion = .{ .dx = m.dx, .dy = m.dy } };
                    n += 1;
                },
                .motion_absolute => |m| {
                    const log_w: f32 = @floatFromInt(@divTrunc(self.wl.output_w, @max(self.wl.output_scale, 1)));
                    const log_h: f32 = @floatFromInt(@divTrunc(self.wl.output_h, @max(self.wl.output_scale, 1)));
                    const tx = @as(f32, @floatFromInt(m.x)) * log_w / @as(f32, @floatFromInt(m.x_extent));
                    const ty = @as(f32, @floatFromInt(m.y)) * log_h / @as(f32, @floatFromInt(m.y_extent));
                    evs[n] = .{ .pointer_motion = .{ .dx = tx - self.cursor_x, .dy = ty - self.cursor_y } };
                    n += 1;
                },
                .button => |b| {
                    evs[n] = .{ .pointer_button = .{ .button = b.button, .pressed = b.pressed } };
                    n += 1;
                },
                .axis => |a| {
                    evs[n] = .{ .scroll = if (a.axis == 0) .{ .dx = 0, .dy = a.value } else .{ .dx = a.value, .dy = 0 } };
                    n += 1;
                },
                .frame => {},
                .key => |k| {
                    evs[n] = .{ .key = .{ .evdev_code = k.evdev_code, .pressed = k.pressed, .keysym = k.keysym, .codepoint = k.codepoint, .mods = k.mods } };
                    n += 1;
                },
            }
        }
        if (n > 0 and self.session_active) self.deliverInput(evs[0..n]);
        self.wl.flushDeferredSyncs();

        if (self.policy == null) if (self.wl.takeActivation()) |act| {
            if (act.focus) if (self.wl.surfaceOf(act.client_idx, act.surface_obj_id)) |h| self.wl.claimKeyboard(.window, h);
        };

        if (self.wl.outputPowerMode(0) != self.last_power_mode) {
            self.last_power_mode = self.wl.outputPowerMode(0);
            if (self.last_power_mode != 0) {
                self.scene.full_damage = true;
                self.out.dirty = true;
            }
        }

        if (self.wl.seat.locked != self.last_locked) {
            self.last_locked = self.wl.seat.locked;
            self.scene.full_damage = true;
            self.out.dirty = true;
            if (self.last_locked) self.gestures.end(&self.wl, @truncate(self.frame_count * 16), true);
        }
    }

    pub fn addHeadlessOutput(self: *NativeCompositor, w: u32, h: u32, scale: f32, label: []const u8) ?usize {
        if (self.out.mode == .none or self.drm.fd >= 0 or w == 0 or h == 0) return null;
        const slot = self.wl.addOutput(@intCast(w), @intCast(h), @intFromFloat(@ceil(scale)), label) orelse return null;
        self.mirrors[slot].initMirror(&self.out, w, h) catch {
            _ = self.wl.removeOutput(slot);
            return null;
        };
        self.mirror_scale[slot] = scale;
        self.out.dirty = true;
        return slot;
    }

    pub fn removeHeadlessOutput(self: *NativeCompositor, slot: usize) bool {
        if (slot == 0 or slot >= wl_server.MAX_OUTPUTS or !self.wl.removeOutput(slot)) return false;
        self.mirrors[slot].deinit(null);
        self.out.dirty = true;
        return true;
    }

    pub fn renderers(self: *NativeCompositor, buf: *[wl_server.MAX_OUTPUTS]*OutputRenderer) []*OutputRenderer {
        buf[0] = &self.out;
        var n: usize = 1;
        for (self.mirrors[1..], 1..) |*m, i| {
            if (m.share != null and self.wl.outputActive(i)) {
                buf[n] = m;
                n += 1;
            }
        }
        return buf[0..n];
    }

    fn renderMirrors(self: *NativeCompositor) void {
        for (self.mirrors[1..], 1..) |*m, i| {
            if (m.share == null or !self.wl.outputActive(i)) continue;
            if (self.policy == null) m.composeWith(&self.wl, &self.sgtg2, self.placed[0..self.placed_count], self.mirror_scale[i], 0, .{}, null, .{});
            _ = m.render(null);
        }
    }

    pub fn stepOnce(self: *NativeCompositor, timeout_ms: i32) StepStats {
        var stats: StepStats = .{};
        self.syncClientEpoll();

        if (self.epoll_fd >= 0) {
            var evs: [32]linux.epoll_event = undefined;
            // A held commit without an acquire eventfd (pre-6.6 kernel) is re-checked soon.
            var wait_ms = if (self.wl.heldCommits(true) > 0 and (timeout_ms < 0 or timeout_ms > 2)) 2 else timeout_ms;
            if (self.sao.state == .settling and (wait_ms < 0 or wait_ms > 50)) wait_ms = 50;
            if (self.evdev_mgr.nextDeadlineMs(monoMs())) |dl_ms| {
                if (wait_ms < 0 or wait_ms > dl_ms) wait_ms = dl_ms;
            }
            const rc = linux.epoll_wait(self.epoll_fd, &evs, evs.len, wait_ms);
            if (@as(isize, @bitCast(rc)) > 0) {
                stats.epoll_events = @intCast(rc);
            }
        }
        const woke_ns = monoNs();

        self.tickSao(monoMs());

        while (self.seat.pollEvent()) |sev| {
            switch (sev) {
                .disable_seat => {
                    self.session_active = false;
                    _ = self.seat.disableSeatAck();
                    self.out.state.pause();
                    stats.session_changed = true;
                },
                .enable_seat => {
                    self.session_active = true;
                    if (self.seat == .seatd) self.reopenPausedInputDevices();
                    self.scene.full_damage = true;
                    self.out.state.resumeSeat();
                    self.out.dirty = true;
                    stats.session_changed = true;
                },
                .device_paused => |p| {
                    if (p.gone) {
                        _ = self.evdev_mgr.removeDeviceByDevId(p.device_id);
                    } else {
                        _ = self.evdev_mgr.suspendDeviceByDevId(p.device_id);
                    }
                },
                .device_resumed => |r| {
                    if (!self.evdev_mgr.resumeDeviceByDevId(r.device_id, r.fd)) {
                        _ = linux.close(r.fd);
                    }
                },
                .device_opened => |d| if (d.fd >= 0) {
                    _ = linux.close(d.fd);
                },
                else => {},
            }
        }

        while (self.hotplug.pollEvent()) |uev| {
            if (std.mem.eql(u8, uev.subsystem(), "input")) {
                const dn = uev.devname();
                const base = if (std.mem.lastIndexOfScalar(u8, dn, '/')) |slash| dn[slash + 1 ..] else dn;
                if (session.isEventNodeName(base)) {
                    var pbuf: [160]u8 = undefined;
                    if (std.fmt.bufPrint(&pbuf, "/dev/{s}", .{dn})) |full| {
                        switch (uev.action) {
                            .add => _ = self.openInputDevice(full),
                            .remove => {
                                var dev_id: i32 = -1;
                                if (self.evdev_mgr.findByPath(full)) |idx| {
                                    if (self.evdev_mgr.slots[idx].session_owned) {
                                        dev_id = self.evdev_mgr.slots[idx].dev_id;
                                    }
                                }
                                _ = self.evdev_mgr.removeDeviceByPath(full);
                                if (dev_id >= 0) _ = self.seat.closeDevice(dev_id);
                            },
                            else => {},
                        }
                    } else |_| {}
                }
            }
        }

        if (self.session_active) {
            var in_buf: [64]evdev.EmittedEvent = undefined;
            var n_in = self.evdev_mgr.pollEvents(0, self.tp_cfg, self.user_speed, self.natural_scroll, &in_buf);
            if (n_in < in_buf.len) {
                n_in += self.evdev_mgr.tickDeadlines(monoMs(), in_buf[n_in..]);
            }
            stats.input_events = n_in;
            if (n_in > 0) self.deliverInput(in_buf[0..n_in]);
        }

        self.wl.now_ms = monoMs();
        self.wl.step();
        if (self.wl.screencopyPending()) self.serviceScreencopy() else self.out.draw_all = false;
        self.syncClientEpoll();
        self.applyProtocolRequests();

        stats.sgtg2_woke = self.sgtg2.step();
        if (stats.sgtg2_woke) {
            self.scene.full_damage = true;
        }

        stats.active_toplevels = if (self.policy == null) self.syncSceneLayout() else self.placed_count;
        if (self.drm.fd >= 0) {
            var drm_evs: [8]drm_dcp.DrmEvent = undefined;
            const n_drm = self.drm.readEvents(&drm_evs);
            stats.drm_events = n_drm;
            for (drm_evs[0..n_drm]) |de| switch (de) {
                .flip_complete => |fc| {
                    self.last_page_flip_seq = fc.sequence;
                    _ = self.out.state.flipComplete(fc.sequence);
                    self.out.planes.holds.flipped();
                    self.wl.releaseRetired();
                    self.out.planes.purge(&self.wl);
                    if (self.wl.screencopyPending()) self.serviceScreencopy();
                    if (self.present.presented(monoNs())) |us| stats.present_lat_us = us;
                    _ = self.wl.presentFeedback(monoNs(), 16_666_666, fc.sequence, 0x1 | 0x4);
                },
                .vblank => |vb| self.last_page_flip_seq = vb.sequence,
                else => {},
            };
        }

        if (self.drm.fd >= 0 and self.session_active) _ = self.out.setPower(&self.drm, self.wl.outputPowerMode(0) != 0);

        if (self.out.mode != .none and self.session_active and self.wl.outputPowerMode(0) != 0) {
            if (stats.sgtg2_woke) {
                self.out.dirty = true;
                self.sgtg2_dirty = true;
            }
            if (self.out.dirty) {
                self.present.damaged(woke_ns);
                self.sgtg2.uploadPendingImages();
                if (self.policy) |p| p.compose(p.ctx) else {
                    self.out.compose(&self.wl, &self.sgtg2, self.placed[0..self.placed_count], self.wl.output_scale);
                    self.out.composeSao(&self.sao, @floatFromInt(@max(self.wl.output_scale, 1)), null);
                }
                stats.frame = self.out.render(if (self.drm.fd >= 0) &self.drm else null);
                if (stats.frame.committed) self.present.committed();
                if (stats.frame.rendered) self.renderMirrors();
                if (self.drm.fd < 0) {
                    _ = self.wl.presentFeedback(monoNs(), 0, self.frame_count, 0);
                    if (stats.frame.rendered) {
                        self.present.committed();
                        stats.present_lat_us = self.present.presented(monoNs());
                    }
                }
            }
        }
        _ = self.wl.tickIdle(monoMs());

        self.frame_count += 1;
        stats.frame_number = self.frame_count;
        return stats;
    }
};

fn elapsedUs(t0_ns: u64) u32 {
    return @intCast(@min((monoNs() -| t0_ns) / std.time.ns_per_us, std.math.maxInt(u32)));
}

fn monoNs() u64 {
    var ts: linux.timespec = undefined;
    _ = linux.clock_gettime(.MONOTONIC, &ts);
    return @as(u64, @intCast(ts.sec)) * std.time.ns_per_s + @as(u64, @intCast(ts.nsec));
}

pub fn monoMs() i64 {
    return @intCast(monoNs() / std.time.ns_per_ms);
}
