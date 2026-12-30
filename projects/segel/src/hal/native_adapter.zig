const std = @import("std");
const sys = @import("sys");
const linux = std.os.linux;
const limits = @import("limits");
const types = @import("types.zig");
const router_mod = @import("../input/router.zig");
const scene_mod = @import("../render/scene.zig");
const ui_mod = @import("../render/ui.zig");
const audit_mod = @import("../render/audit.zig");
const font = @import("../render/font.zig");
const ttf_mod = @import("../render/ttf.zig");
const image = @import("../render/image.zig");
const roder_mod = @import("roder.zig");
const frame_facts = @import("frame_facts.zig");
const facts = @import("facts");
const sched_focus_mod = @import("sched_focus.zig");
const ipc_mod = @import("../bridge/ipc.zig");
const dbus_mod = @import("../bridge/dbus.zig");
const greetd_mod = @import("../bridge/greetd.zig");
const touchpad_mod = @import("../input/touchpad.zig");
const scroll_physics = @import("../input/scroll_physics.zig");
const evdev = @import("../input/evdev.zig");
const keymap = @import("keymap_malm");
const nc_mod = @import("native_compositor.zig");
const drm_dcp = @import("../native/drm_dcp.zig");
const dl = @import("../native/draw_list.zig");
const viewer = dl.viewer;
const annotations_mod = @import("../render/annotations.zig");
const sao_mod = @import("../native/sao.zig");
const xcursor = @import("../native/xcursor.zig");
const wl_server = @import("../native/wl_server.zig");
const wayland_socket = @import("../native/wayland_socket.zig");
const sgtg2 = @import("sgtg2");
const sgtg2_pool = @import("../render/sgtg2_pool.zig");
const native_options = @import("native_options");

pub const BackendMode = types.BackendMode;
pub const EventKind = types.EventKind;
pub const Event = types.Event;
pub const ipc_payload_slots = types.ipc_payload_slots;
pub const ipc_payload_cap = types.ipc_payload_cap;
pub const IpcPayloadSlot = types.IpcPayloadSlot;
pub const EventQueue = types.EventQueue;

extern "c" fn setenv(name: [*:0]const u8, value: [*:0]const u8, overwrite: c_int) c_int;
extern "c" fn unsetenv(name: [*:0]const u8) c_int;

fn copyInto(dst: []u8, len: *usize, src: []const u8) bool {
    const n = @min(src.len, dst.len);
    if (len.* == n and std.mem.eql(u8, dst[0..n], src[0..n])) return false;
    @memcpy(dst[0..n], src[0..n]);
    len.* = n;
    return true;
}

pub const Window = struct {
    used: bool = false,
    mapped: bool = false,
    id: u64 = 0,
    tl: ?wl_server.ToplevelHandle = null,
    app_id: [128]u8 = @splat(0),
    app_id_len: usize = 0,
    title: [128]u8 = @splat(0),
    title_len: usize = 0,
    tag: [64]u8 = @splat(0),
    tag_len: usize = 0,
    mapped_us: i64 = 0,
    shown_us: i64 = 0,
    dialog: bool = false,
    reported: [2]i32 = .{ 0, 0 },
    announced: bool = false,
    awaiting_initial: bool = false,
    created_ms: i64 = 0,
    commit_seen: u64 = 0,
    fs_sent: bool = false,
    last_w: i32 = 0,
    last_h: i32 = 0,
    last_serial: u32 = 0,
    resize_serial: u32 = 0,
    has_preconfig: bool = false,
    preconfig_w: i32 = 0,
    preconfig_h: i32 = 0,
    preconfig_fs: bool = false,

    pub fn appIdSlice(self: *const Window) []const u8 {
        return self.app_id[0..self.app_id_len];
    }
    pub fn titleSlice(self: *const Window) []const u8 {
        return self.title[0..self.title_len];
    }
    pub fn tagSlice(self: *const Window) []const u8 {
        return self.tag[0..self.tag_len];
    }
};

pub const Glass = struct {
    pub fn invalidateAll(_: *Glass) void {}
};

pub const Gpu = struct {
    atlas: font.FontAtlas = .{},
    audit: audit_mod.FrameAudit = .{},
    glass: Glass = .{},
    damage_check: bool = false,
    video_plane_off: bool = false,
    last_pixel_hash: u64 = 0,
    wp_rgb: ?[]u8 = null,
    wp_w: u32 = 0,
    wp_h: u32 = 0,
    wp_dirty: bool = false,
    shot_path: [256]u8 = @splat(0),
    shot_len: usize = 0,

    pub fn requestScreenshot(self: *Gpu, path: []const u8) void {
        const n = @min(path.len, self.shot_path.len - 1);
        @memcpy(self.shot_path[0..n], path[0..n]);
        self.shot_len = n;
    }

    const FileError = error{ Unreadable, FileTooLarge, OutOfMemory };

    /// NONBLOCK, since opening a pipe nobody writes to would stop the compositor.
    fn readImageFile(path: []const u8) FileError![]u8 {
        const gpa = std.heap.page_allocator;
        const fd = sys.open(path, .{ .ACCMODE = .RDONLY, .CLOEXEC = true, .NONBLOCK = true }, 0) catch return error.Unreadable;
        defer sys.close(fd);
        const st = sys.fstat(fd) catch return error.Unreadable;
        if (st.size <= 0) return error.Unreadable;
        if (st.size > 64 * 1024 * 1024) return error.FileTooLarge;
        const size: usize = @intCast(st.size);
        const bytes = try gpa.alloc(u8, size);
        errdefer gpa.free(bytes);
        var off: usize = 0;
        while (off < size) {
            const n = sys.pread(fd, bytes[off..], off) catch return error.Unreadable;
            if (n == 0) return error.Unreadable;
            off += n;
        }
        return bytes;
    }

    pub fn loadWallpaperJpeg(self: *Gpu, path: []const u8) bool {
        const bytes = readImageFile(path) catch return false;
        defer std.heap.page_allocator.free(bytes);
        const decoded = image.decodeRgb(std.heap.page_allocator, bytes) catch return false;
        if (self.wp_rgb) |old| std.heap.page_allocator.free(old);
        self.wp_rgb = decoded.pixels;
        self.wp_w = @intCast(decoded.width);
        self.wp_h = @intCast(decoded.height);
        self.wp_dirty = true;
        return true;
    }

    pub fn wallpaperCpuBytes(self: *const Gpu) usize {
        return if (self.wp_rgb) |b| b.len else 0;
    }

    pub fn decodeIconPng(png_bytes: []const u8) ?struct { argb: []u32, w: u32, h: u32 } {
        const decoded = image.decodeRgba(std.heap.page_allocator, png_bytes) catch return null;
        defer std.heap.page_allocator.free(decoded.pixels);
        const n = @as(usize, decoded.width) * @as(usize, decoded.height);
        if (n == 0 or decoded.width > 512 or decoded.height > 512) return null;
        const argb = std.heap.page_allocator.alloc(u32, n) catch return null;
        for (0..n) |i| {
            const r: u32 = decoded.pixels[i * 4];
            const g: u32 = decoded.pixels[i * 4 + 1];
            const b: u32 = decoded.pixels[i * 4 + 2];
            const a: u32 = decoded.pixels[i * 4 + 3];
            const pr: u32 = (r * a + 127) / 255;
            const pg: u32 = (g * a + 127) / 255;
            const pb: u32 = (b * a + 127) / 255;
            argb[i] = (a << 24) | (pr << 16) | (pg << 8) | pb;
        }
        return .{ .argb = argb, .w = decoded.width, .h = decoded.height };
    }

    fn capture(self: *Gpu, out: *nc_mod.OutputRenderer) void {
        const w: usize = out.width;
        const h: usize = out.height;
        if (w == 0 or h == 0) return;
        const px = std.heap.page_allocator.alloc(u32, w * h) catch return;
        defer std.heap.page_allocator.free(px);
        if (!out.readback(px)) return;
        const rgb = std.heap.page_allocator.alloc(u8, w * h * 3) catch return;
        defer std.heap.page_allocator.free(rgb);
        for (px, 0..) |p, i| {
            rgb[i * 3] = @truncate(p >> 16);
            rgb[i * 3 + 1] = @truncate(p >> 8);
            rgb[i * 3 + 2] = @truncate(p);
        }
        self.last_pixel_hash = std.hash.Wyhash.hash(0, rgb);
        if (self.shot_len == 0) return;
        defer self.shot_len = 0;
        const file = std.Io.Dir.cwd().createFile(sys.io(), self.shot_path[0..self.shot_len], .{}) catch return;
        defer file.close(sys.io());
        var hdr_buf: [64]u8 = undefined;
        const hdr = std.fmt.bufPrint(&hdr_buf, "P6\n{d} {d}\n255\n", .{ w, h }) catch return;
        file.writeStreamingAll(sys.io(), hdr) catch return;
        file.writeStreamingAll(sys.io(), rgb) catch return;
    }
};

comptime {
    std.debug.assert(limits.outputs_max == wl_server.MAX_OUTPUTS);
}

pub const Compositor = struct {
    running: bool = false,
    mode: BackendMode = .auto,
    nc: nc_mod.NativeCompositor = .{},
    scale: f32 = limits.m1_scale,
    socket_name_buf: [64]u8 = @splat(0),
    socket_name_len: usize = 0,
    wl_claim: wayland_socket.Claim = .{},
    output_name: []const u8 = "HEADLESS-1",
    internal: bool = false,
    head_names: [limits.outputs_max][16]u8 = @splat(@splat(0)),
    head_name_len: [limits.outputs_max]usize = @splat(0),
    next_headless: u32 = 2,
    sw_cursors_locked: bool = false,

    frame_sampler: frame_facts.FrameSampler = .{},
    facts_ring: ?facts.SpscRing = null,
    facts_off: bool = false,

    sched_focus: sched_focus_mod.SchedFocus = .{},
    sched_focus_fd: i32 = -1,
    held_us: ?i64 = null,

    next_win_id: u64 = 1,
    focused_win_id: u64 = 0,
    cursor_last_move_ms: i64 = 0,
    cursor_hidden: bool = false,
    cursor_size_pt: f32 = 20.0,
    cursor_hide_on_type: bool = true,
    cursor_hide_idle_ms: i64 = 0,
    cursor_reveal_dist: f32 = 0.0,
    cursor_reveal_min: f32 = 0.0,
    cursor_drawn: ?scene_mod.Rect = null,
    cursor_image: ?struct { w: u32, h: u32, xhot: u32, yhot: u32 } = null,
    cursor_drawn_sig: u64 = 0,
    damage_marks_seen: u64 = 0,
    dbus_wanted: bool = false,
    windows: [limits.windows_max]Window = @splat(.{}),
    idle_inhibited: bool = false,
    ui_buttons: u8 = 0,
    ptr_buttons: u8 = 0,
    overlay_pointer_grab: bool = false,
    ptr_win: u64 = 0,
    ptr_ox: f32 = 0,
    ptr_oy: f32 = 0,
    kb_layer_click: ?wl_server.LayerHandle = null,
    published_focus: ?wl_server.SurfaceHandle = null,
    layer_reserved: [4]i32 = .{ 0, 0, 0, 0 },
    dismiss_buttons: u8 = 0,
    popup_gen_seen: u32 = 0,
    touchpad: touchpad_mod.Config = .{},
    scroll_momentum: scroll_physics.ScrollMomentum = .{},
    animating: bool = false,
    gliding: bool = false,
    was_gliding: bool = false,
    frame_start_us: i64 = 0,
    surf_commit_seen: [wl_server.MAX_SURFACES]u64 = @splat(0),
    was_locked: bool = false,
    was_sao: bool = false,
    roder_ungrabbed: bool = false,
    forwarded_keys: [16]ForwardedKey = @splat(.{}),
    forwarded_keys_len: usize = 0,

    router: router_mod.Router = .{},
    seat_cap: sao_mod.SeatCap = .{},
    agent_held_buttons: [8]u32 = @splat(0),
    agent_held_buttons_len: u8 = 0,
    annotations: annotations_mod.Annotations = .{},
    content_len: usize = 0,
    damage_seq: u64 = 0,
    damage_log: nc_mod.DamageLog = .{},
    scene: scene_mod.Scene = .{},
    staged_ui_tree: ui_mod.UiTree = .{},
    has_staged_ui: bool = false,
    staged_visual_focus: u64 = 0,
    has_staged_focus: bool = false,
    lid_closed: bool = false,
    mirror_fit_scale: [wl_server.MAX_OUTPUTS]f32 = @splat(0),
    gpu: Gpu = .{},
    roder: roder_mod.RoderClient = .{},
    ipc: ipc_mod.IpcServer = .{},
    ipc_payloads: [ipc_payload_slots]IpcPayloadSlot = @splat(.{}),
    ipc_listen_watched: bool = false,
    ipc_client_fd: [limits.ipc_clients_max]i32 = @splat(-1),
    dbus: dbus_mod.DbusNotifications = .{},
    notif_slots: [16]NotifSlot = @splat(.{}),
    greeter: bool = false,
    greetd: greetd_mod.Client = .{},
    greetd_fd: i32 = -1,
    events: EventQueue = .{},
    ipc_queued: usize = 0,

    pub const NotifSlot = struct {
        used: bool = false,
        notif: dbus_mod.Notification = .{},
    };
    pub const DamageEntry = nc_mod.DamageLog.Entry;
    pub const DamageQuery = nc_mod.DamageLog.Query;

    pub fn recordWindowDamage(self: *Compositor, win_id: u64, x: i32, y: i32, w: i32, h: i32) void {
        self.damage_log.record(self.damage_seq, win_id, x, y, w, h);
    }

    pub fn windowDamageSince(self: *const Compositor, win_id: u64, since_seq: u64, out: []DamageEntry) DamageQuery {
        return self.damage_log.since(win_id, since_seq, out);
    }

    pub const GestureKind = types.GestureKind;
    pub const GesturePhase = types.GesturePhase;

    const ForwardedKey = struct {
        keycode: u32 = 0,
        keysym: u32 = 0,
        client: ?wl_server.ClientHandle = null,
        win_id: u64 = 0,
    };

    pub fn socketName(self: *const Compositor) []const u8 {
        return self.socket_name_buf[0..self.socket_name_len];
    }

    fn displayKind(self: *const Compositor) []const u8 {
        return switch (self.mode) {
            .headless => "headless",
            .sim => "sim",
            .auto => "session",
        };
    }

    fn pickSocket(self: *Compositor) ![]const u8 {
        const dir = sys.getenv("XDG_RUNTIME_DIR") orelse "/tmp";
        const kind = self.displayKind();
        var prev_buf: [64]u8 = @splat(0);
        const prev = if (sys.getenv("SEGEL_RESTARTED") != null) wayland_socket.recorded(dir, kind, &prev_buf) else null;
        const from = if (self.mode == .auto) wayland_socket.first else wayland_socket.first_test;
        self.wl_claim = try wayland_socket.claimFrom(dir, prev, from);
        const name = self.wl_claim.name();
        @memcpy(self.socket_name_buf[0..name.len], name);
        self.socket_name_len = name.len;
        return self.wl_claim.path();
    }

    pub fn nowUs(self: *const Compositor) i64 {
        return self.held_us orelse @intCast(@divTrunc(sys.nanoTimestamp(), 1_000));
    }

    fn nowMs(self: *const Compositor) i64 {
        return @divTrunc(self.nowUs(), 1_000);
    }

    pub fn advanceClock(self: *Compositor, ms: u31) void {
        self.held_us = self.nowUs() + @as(i64, ms) * 1_000;
    }

    pub fn init(self: *Compositor, mode: BackendMode, head_w: i32, head_h: i32, scale: f32) !void {
        const greeter = self.greeter;
        self.* = .{};
        self.greeter = greeter;
        self.mode = mode;
        self.seat_cap.since_ns = sao_mod.boottimeNs();
        self.facts_off = greeter or mode == .headless or mode == .sim or sys.getenv("VIRKE_FACTS_DISABLE") != null;
        self.sched_focus = if (mode == .headless or mode == .sim or sys.getenv("SEGEL_DRM_CARD") != null) .{ .disabled = true } else .live();
        self.scale = if (scale > 0) scale else limits.m1_scale;
        self.scene.full_damage = true;
        self.scene.blur_enabled = true;
        self.scene.blur_passes = 2;
        self.scene.blur_offset = 2.0;
        self.scene.corner_radius = 11.0;
        self.scene.resetVisuals();
        if (sys.getenv("SEGEL_TEXT_RENDERING")) |m| self.scene.text_rendering = @intFromEnum(ttf_mod.parseTextRendering(m));
        if (sys.getenv("SEGEL_SCROLL_MOMENTUM")) |v| {
            self.scroll_momentum.enabled = std.mem.eql(u8, v, "1") or std.mem.eql(u8, v, "true") or std.mem.eql(u8, v, "on");
        }
        self.scene.barrier_timeout_ms = limits.barrier_timeout_ms;
        self.ipc.listen_fd = -1;
        for (&self.ipc.clients) |*cl| cl.fd = -1;
        self.dbus.next_id = 1;
        var roder_pbuf: [std.posix.PATH_MAX]u8 = undefined;
        self.roder = roder_mod.RoderClient.init(roder_mod.socketPath(&roder_pbuf, mode, sys.getenv("RODER_SOCKET"), sys.getenv("WAYLAND_DISPLAY") != null));
        self.gpu.atlas.init();

        const sock_path = try self.pickSocket();
        errdefer self.wl_claim.release();
        var sao_pbuf: [std.posix.PATH_MAX]u8 = undefined;
        var cfg: nc_mod.Config = .{
            .output_w = head_w,
            .output_h = head_h,
            .output_scale = @intFromFloat(@ceil(self.scale)),
            .output_scale_120 = @intFromFloat(@round(self.scale * 120)),
            .wayland_sock_path = sock_path,
            .render = if (native_options.native_gpu) .gpu else .soft,
            .text = false,
            .sao_sock_path = sao_mod.socketPath(&sao_pbuf, mode, self.greeter, sys.getenv("SEGEL_SAO_SOCKET")),
        };
        switch (mode) {
            .headless, .sim => self.nc.initHeadless(cfg) catch |err| {
                if (cfg.render != .gpu) return err;
                std.debug.print("segel: GPU composition unavailable ({s}); using SoftRaster\n", .{@errorName(err)});
                cfg.render = .soft;
                try self.nc.initHeadless(cfg);
            },
            .auto => {
                if (sys.getenv("WAYLAND_DISPLAY") != null) {
                    std.debug.print("segel: WAYLAND_DISPLAY is set, and segel has no nested mode; use --headless, or start it on a TTY\n", .{});
                    return error.NestedUnsupported;
                }
                try self.nc.initDrm(cfg);
                if (self.nc.out.supersample_hw or self.nc.out.supersample_gpu) {
                    self.scale = 2.0;
                }
                self.output_name = "eDP-1";
                self.internal = true;
            },
        }
        if (mode == .headless) self.internal = true;
        self.nc.wl.primary_label = self.output_name;
        if (self.gpu.atlas.isReady()) self.nc.out.atlas = &self.gpu.atlas;
        self.nc.wl.defer_initial_configure = true;
        self.nc.wl.presence_managed = true;
        self.nc.wl.capture_clipboard = !self.greeter;
        self.nc.wl.popup_bounds = .{ .ctx = @ptrCast(self), .func = popupBounds };
        self.nc.wl.release_hook = .{ .ctx = @ptrCast(self), .func = releaseForwardedKeys };
        self.nc.policy = .{ .ctx = @ptrCast(self), .input = onInput, .compose = onCompose };
        self.nc.evdev_mgr.on_physical_ctx = @ptrCast(self);
        self.nc.evdev_mgr.on_physical = onPhysical;
        self.nc.sgtg2.init(self.socketName(), self.nc.sgtg2_watcher.watcher());
        self.nc.cursor_x = @as(f32, @floatFromInt(self.logicalW())) / 2;
        self.nc.cursor_y = @as(f32, @floatFromInt(self.logicalH())) / 2;
        self.loadCursorTheme();
        if (mode != .sim) std.debug.print("segel: output: \"{s}\" {d}x{d} scale {d:.2}, cursor drawn by segel\n", .{
            self.output_name, self.nc.wl.output_w, self.nc.wl.output_h, self.scale,
        });

        var ipc_buf: [256]u8 = undefined;
        const ipc_path = if (sys.getenv("SEGEL_LISTEN_SOCKET")) |p| p else blk: {
            const rt_dir = sys.getenv("XDG_RUNTIME_DIR") orelse "/tmp";
            break :blk std.fmt.bufPrint(&ipc_buf, "{s}/segel-{s}.sock", .{ rt_dir, self.socketName() }) catch "/tmp/segel.sock";
        };
        if (!self.greeter) self.ipc.start(ipc_path) catch {};
        self.ipcWatch();

        var zname: [65]u8 = @splat(0);
        @memcpy(zname[0..self.socket_name_len], self.socketName());
        _ = setenv("SEGEL_MODE", switch (mode) {
            .headless => "headless",
            .sim => "sim",
            else => "session",
        }, 1);
        _ = setenv("WAYLAND_DISPLAY", @ptrCast(&zname), 1);
        if (self.ipc.path_len > 0) _ = setenv("SEGEL_SOCKET", @ptrCast(&self.ipc.path_buf[0]), 1);
        _ = setenv("XDG_CURRENT_DESKTOP", "segel", 1);
        _ = setenv("XDG_SESSION_TYPE", "wayland", 1);
        _ = unsetenv("HYPRLAND_INSTANCE_SIGNATURE");
        _ = unsetenv("SWAYSOCK");
        self.dbus_wanted = !self.greeter and ((mode != .headless and mode != .sim) or sys.getenv("SEGEL_DBUS") != null);
        self.cursor_last_move_ms = self.nowMs();
        // Only once init succeeded: a second segel that fails to take the seat must not
        // redirect the live one's next restart to another wayland-N.
        wayland_socket.record(sys.getenv("XDG_RUNTIME_DIR") orelse "/tmp", self.displayKind(), self.socketName());
        self.running = true;
    }

    pub fn deinit(self: *Compositor) void {
        self.running = false;
        self.held_us = null;
        if (self.roder_ungrabbed) {
            self.roder_ungrabbed = false;
            self.roder.setGrab(true);
        }
        self.ipcUnwatchAll();
        if (self.nc.epoll_fd >= 0 and self.sched_focus_fd >= 0) {
            _ = linux.epoll_ctl(self.nc.epoll_fd, linux.EPOLL.CTL_DEL, self.sched_focus_fd, null);
        }
        self.sched_focus_fd = -1;
        self.ipc.stop();
        self.dbus.close();
        self.greetdClose();
        self.nc.policy = null;
        self.nc.out.atlas = null;
        if (self.facts_ring) |*r| r.close();
        self.facts_ring = null;
        self.sched_focus.deinit();
        self.nc.deinit();
        self.wl_claim.release();
        self.gpu.atlas.deinit();
        if (self.gpu.wp_rgb) |b| std.heap.page_allocator.free(b);
        self.gpu.wp_rgb = null;
    }

    fn schedFocusWatch(self: *Compositor) void {
        const ep = self.nc.epoll_fd;
        if (ep < 0) return;
        const want = self.sched_focus.maps.fd();
        if (want == self.sched_focus_fd) return;
        if (self.sched_focus_fd >= 0) _ = linux.epoll_ctl(ep, linux.EPOLL.CTL_DEL, self.sched_focus_fd, null);
        self.sched_focus_fd = -1;
        if (want >= 0 and epollAdd(ep, want)) self.sched_focus_fd = want;
    }

    fn syncSchedFocus(self: *Compositor) void {
        self.sched_focus.follow(self.nc.wl.focusedClientPid());
        self.schedFocusWatch();
    }

    fn refreshMhz(self: *const Compositor) u32 {
        const pipe = self.nc.out.pipe orelse return 0;
        const m = pipe.mode;
        const total: u64 = @as(u64, m.htotal) * m.vtotal;
        if (m.clock > 0 and total > 0) return @intCast(@min(@as(u64, m.clock) * 1_000_000 / total, std.math.maxInt(u32)));
        return m.vrefresh * 1000;
    }

    fn logicalW(self: *const Compositor) i32 {
        return @intFromFloat(@round(@as(f32, @floatFromInt(self.nc.wl.output_w)) / self.scale));
    }

    fn logicalH(self: *const Compositor) i32 {
        return @intFromFloat(@round(@as(f32, @floatFromInt(self.nc.wl.output_h)) / self.scale));
    }

    pub fn step(self: *Compositor, timeout_ms: i32) void {
        if (!self.running) return;
        var wait: i32 = if (self.events.len() > 0 or self.ipc.busy) 0 else timeout_ms;
        if (self.scene.msUntilDeadline(self.nowMs())) |left| wait = @min(wait, @as(i32, @intCast(@min(left + 1, 1000))));
        if (self.animating or self.scroll_momentum.coasting) wait = @min(wait, 8);
        if (self.nc.wl.clipReadActive()) wait = @min(wait, 4);
        if (self.nc.sao.state == .settling) wait = @min(wait, 50);
        if (!self.cursor_hidden and self.cursor_hide_idle_ms > 0) {
            const elapsed = self.nowMs() - self.cursor_last_move_ms;
            const left = self.cursor_hide_idle_ms - elapsed;
            const clamped: i32 = if (left <= 0) 0 else @intCast(@min(left, @as(i64, wait)));
            wait = @min(wait, clamped);
        }
        for (self.windows) |w| {
            if (w.used and w.awaiting_initial) wait = @min(wait, @as(i32, @intCast(limits.initial_configure_ms)));
        }
        if (self.animating or self.scroll_momentum.coasting) self.nc.out.dirty = true;
        self.flushClients();
        self.ipcWatch();
        const stats = self.nc.stepOnce(wait);
        self.syncSaoFocus();
        self.syncKeyboard();
        self.syncLayerReserved();
        if (stats.frame.rendered) self.afterFrame(stats.frame);
        if (stats.present_lat_us) |us| self.scene.perf.recordLatency(us);
        self.scene.perf.acquire_waits = self.nc.wl.acquire_holds;
        self.syncWindows();
        self.nc.wl.replaceReactivePopups();
        self.syncPresence();
        self.applyClientRequests();
        self.syncSchedFocus();

        const now = self.nowMs();
        self.ipc.acceptPending(now);
        self.ipc.drainClients(self, onIpcLine, now);
        self.ipcWatch();
        if (self.nc.sgtg2.takeTopologyChanged() or self.nc.sgtg2.hasUnboundSurface()) self.bindSgtg2();
        self.drainGreetd();
        if (self.dbus_wanted) self.dbus.tick(now, @ptrCast(self), onDbusNotification, onDbusNotificationClose);
        self.initialConfigureFallback(now);
        if (self.scene.checkBarrierTimeout(now)) {
            self.scene.perf.last_flip_wait_us = self.nowUs() - self.scene.perf.staged_at_us;
            self.layoutFlipped();
        }
        self.idle_inhibited = self.nc.wl.idleInhibited();
        if (!self.cursor_hidden and self.cursor_hide_idle_ms > 0 and now - self.cursor_last_move_ms >= self.cursor_hide_idle_ms) {
            self.cursor_hidden = true;
            self.cursor_reveal_min = 0.0;
        }
        if (!rectEql(self.cursorBox(self.scale), self.cursor_drawn) or self.cursorSig() != self.cursor_drawn_sig) self.scheduleDamaged();
        if (!self.nc.running) self.running = false;
    }

    fn layoutFlipped(self: *Compositor) void {
        self.applyStagedTransaction();
        self.syncSuspendedStates();
        self.updatePointerFocus(self.timeMs());
        self.scheduleAllOutputs();
    }

    fn bindSgtg2(self: *Compositor) void {
        for (&self.windows) |*w| {
            if (!w.used) continue;
            const key = self.surfaceKey(w);
            if (w.tag_len > 0) self.nc.sgtg2.bindWindow(w.id, key, w.tagSlice());
            if (w.title_len > 0) self.nc.sgtg2.bindWindow(w.id, key, w.titleSlice());
            if (w.tag_len == 0 and w.title_len == 0) self.nc.sgtg2.bindWindow(w.id, key, "");
        }
        self.scheduleAllOutputs();
    }

    fn ipcWatch(self: *Compositor) void {
        const ep = self.nc.epoll_fd;
        if (ep < 0) return;
        for (&self.ipc.clients, 0..) |*cl, i| {
            const want: i32 = if (cl.fd >= 0 and !cl.eof and !cl.closing and cl.out.pending() == 0) cl.fd else -1;
            if (want == self.ipc_client_fd[i]) continue;
            if (self.ipc_client_fd[i] >= 0) _ = linux.epoll_ctl(ep, linux.EPOLL.CTL_DEL, self.ipc_client_fd[i], null);
            self.ipc_client_fd[i] = -1;
            if (want >= 0 and epollAdd(ep, want)) self.ipc_client_fd[i] = want;
        }
        if (self.ipc.listen_fd < 0) return;
        const full = for (self.ipc.clients) |cl| {
            if (cl.fd < 0) break false;
        } else true;
        if (full and self.ipc_listen_watched) {
            _ = linux.epoll_ctl(ep, linux.EPOLL.CTL_DEL, self.ipc.listen_fd, null);
            self.ipc_listen_watched = false;
        } else if (!full and !self.ipc_listen_watched) {
            self.ipc_listen_watched = epollAdd(ep, self.ipc.listen_fd);
        }
    }

    fn ipcUnwatchAll(self: *Compositor) void {
        const ep = self.nc.epoll_fd;
        for (&self.ipc_client_fd) |*fd| {
            if (fd.* >= 0 and ep >= 0) _ = linux.epoll_ctl(ep, linux.EPOLL.CTL_DEL, fd.*, null);
            fd.* = -1;
        }
        if (self.ipc_listen_watched and ep >= 0) _ = linux.epoll_ctl(ep, linux.EPOLL.CTL_DEL, self.ipc.listen_fd, null);
        self.ipc_listen_watched = false;
    }

    fn epollAdd(ep: i32, fd: i32) bool {
        var ev: linux.epoll_event = .{ .events = linux.EPOLL.IN, .data = .{ .fd = fd } };
        return linux.epoll_ctl(ep, linux.EPOLL.CTL_ADD, fd, &ev) == 0;
    }

    fn onIpcLine(self: *Compositor, ticket: u64, line: []const u8) bool {
        if (self.ipc_queued >= limits.ipc_events_max) return false;
        var ev = Event{ .kind = .ipc_eval, .id = ticket };
        if (line.len <= ev.text_buf.len) {
            ev.setText(line);
        } else {
            const sidx = for (&self.ipc_payloads, 0..) |*slot, i| {
                if (!slot.used) break i;
            } else return false;
            const slot = &self.ipc_payloads[sidx];
            const n = @min(line.len, ipc_payload_cap);
            @memcpy(slot.buf[0..n], line[0..n]);
            slot.len = n;
            slot.used = true;
            ev.a = @intCast(sidx + 1);
        }
        self.events.push(ev);
        self.ipc_queued += 1;
        return true;
    }

    fn onDbusNotification(ctx: *anyopaque, notif: *const dbus_mod.Notification) void {
        const self: *Compositor = @ptrCast(@alignCast(ctx));
        var ev = Event{ .kind = .notification, .id = notif.id, .a = notif.urgency, .b = @bitCast(notif.timeout_ms) };
        if (for (&self.notif_slots, 0..) |*slot, i| {
            if (!slot.used) {
                slot.used = true;
                slot.notif = notif.*;
                break i;
            }
        } else null) |sidx| {
            ev.aux = @intCast(sidx + 1);
        } else {
            ev.setText(notif.summarySlice());
            ev.setExtra(notif.bodySlice());
        }
        self.events.push(ev);
    }

    fn onDbusNotificationClose(ctx: *anyopaque, id: u32) void {
        const self: *Compositor = @ptrCast(@alignCast(ctx));
        self.events.push(.{ .kind = .notification_close, .id = id });
    }

    pub fn dbusActionInvoked(self: *Compositor, id: u32, action_key: []const u8) void {
        self.dbus.emitActionInvoked(id, action_key);
    }

    pub fn dbusNotificationClosed(self: *Compositor, id: u32, reason: u32) void {
        self.dbus.emitNotificationClosed(id, reason);
    }

    pub fn greetdConnect(self: *Compositor, path: []const u8) !void {
        self.greetdClose();
        try self.greetd.connect(path);
        if (self.nc.epoll_fd >= 0 and epollAdd(self.nc.epoll_fd, self.greetd.fd)) self.greetd_fd = self.greetd.fd;
    }

    fn greetdUnwatch(self: *Compositor) void {
        if (self.greetd_fd >= 0 and self.nc.epoll_fd >= 0) _ = linux.epoll_ctl(self.nc.epoll_fd, linux.EPOLL.CTL_DEL, self.greetd_fd, null);
        self.greetd_fd = -1;
    }

    pub fn greetdClose(self: *Compositor) void {
        self.greetdUnwatch();
        self.greetd.close();
    }

    fn drainGreetd(self: *Compositor) void {
        if (!self.greetd.connected()) return;
        var scratch: [greetd_mod.frame_max * 2]u8 = undefined;
        while (self.greetd.next(&scratch)) |r| {
            var ev: Event = .{ .kind = .greetd, .a = @intFromEnum(r.kind) };
            ev.setText(r.text);
            ev.setExtra(r.subtype);
            self.events.push(ev);
            if (r.kind == .lost) {
                self.greetdUnwatch();
                break;
            }
        }
    }

    pub fn getWindowById(self: *Compositor, win_id: u64) ?*Window {
        if (win_id == 0) return null;
        for (&self.windows) |*w| {
            if (w.used and w.id == win_id) return w;
        }
        return null;
    }

    fn toplevelOf(self: *Compositor, w: *const Window) ?*wl_server.Toplevel {
        return self.nc.wl.toplevel(w.tl);
    }

    fn surfaceHandle(self: *Compositor, w: *const Window) ?wl_server.SurfaceHandle {
        const tl = self.toplevelOf(w) orelse return null;
        return self.nc.wl.surfaceHandle(tl.surface_idx);
    }

    fn surfaceObjId(self: *Compositor, w: *const Window) u32 {
        const tl = self.toplevelOf(w) orelse return 0;
        if (tl.surface_idx >= self.nc.wl.surfaces.len) return 0;
        return self.nc.wl.surfaces[tl.surface_idx].obj_id;
    }

    fn surfaceKey(self: *Compositor, w: *const Window) u64 {
        const tl = self.toplevelOf(w) orelse return sgtg2_pool.surfaceKey(0, 0);
        return sgtg2_pool.surfaceKey(self.nc.wl.clients[tl.client_idx].pid, self.surfaceObjId(w));
    }

    fn push(self: *Compositor, kind: EventKind, id: u64, text: []const u8, extra: []const u8) void {
        var ev = Event{ .kind = kind, .id = id };
        ev.setText(text);
        ev.setExtra(extra);
        self.events.push(ev);
    }

    fn syncWindows(self: *Compositor) void {
        const wl = &self.nc.wl;
        for (&self.windows) |*w| {
            if (!w.used or self.toplevelOf(w) != null) continue;
            self.destroyWindow(w);
        }
        for (&wl.toplevels, 0..) |*tl, ti| {
            if (!tl.used) continue;
            const known = for (&self.windows) |*w| {
                if (w.used and wl_server.ToplevelHandle.eql(w.tl, wl.toplevelHandle(ti))) break true;
            } else false;
            if (known) continue;
            const slot = for (&self.windows) |*w| {
                if (!w.used) break w;
            } else {
                wl.sendToplevelClose(ti);
                continue;
            };
            slot.* = .{ .used = true, .id = self.next_win_id, .tl = wl.toplevelHandle(ti), .fs_sent = tl.fullscreen };
            self.next_win_id += 1;
            tl.activated = false;
        }
        for (&self.windows) |*w| {
            if (!w.used) continue;
            const tl = self.toplevelOf(w) orelse continue;
            const key = self.surfaceKey(w);
            if (copyInto(&w.app_id, &w.app_id_len, tl.appId()) and w.announced) self.push(.window_class, w.id, w.appIdSlice(), "");
            if (copyInto(&w.title, &w.title_len, tl.title())) {
                self.nc.sgtg2.bindWindow(w.id, key, w.titleSlice());
                if (w.announced) self.push(.window_title, w.id, w.titleSlice(), "");
            }
            if (copyInto(&w.tag, &w.tag_len, tl.tag())) {
                self.nc.sgtg2.bindWindow(w.id, key, w.tagSlice());
                if (w.announced) self.push(.window_tag, w.id, w.tagSlice(), "");
            }
            if (!w.announced and (tl.initial_committed or tl.configured)) {
                w.announced = true;
                w.awaiting_initial = !tl.configured;
                w.created_ms = self.nowMs();
                if (w.tag_len > 0) self.push(.window_tag, w.id, w.tagSlice(), "");
                var ev = Event{ .kind = .window_new, .id = w.id, .a = @intFromBool(wl.isDialog(tl)) };
                ev.setText(w.appIdSlice());
                ev.setExtra(w.titleSlice());
                self.events.push(ev);
            }
            if (tl.fullscreen != w.fs_sent) {
                w.fs_sent = tl.fullscreen;
                self.events.push(.{ .kind = .window_fullscreen_req, .id = w.id, .a = if (tl.fullscreen) 1 else 0 });
            }
            const surf: *const wl_server.Surface = wl.surface(wl.surfaceHandle(tl.surface_idx)) orelse &.{};
            const committed = surf.commit_count != w.commit_seen;
            if (committed) {
                w.commit_seen = surf.commit_count;
                w.dialog = wl.isDialog(tl);
                const has_buffer = surf.current.buffer_obj_id != 0;
                if (!w.mapped and has_buffer and tl.configured and !w.awaiting_initial) {
                    w.mapped = true;
                    w.mapped_us = self.nowUs();
                    w.shown_us = 0;
                    var ev = Event{ .kind = .window_map, .id = w.id };
                    ev.setText(w.appIdSlice());
                    ev.setExtra(w.titleSlice());
                    if (w.dialog) {
                        w.reported = self.windowDrawnSize(w.id);
                        ev.a = @intCast(w.reported[0]);
                        ev.b = @intCast(w.reported[1]);
                    }
                    self.events.push(ev);
                } else if (w.mapped and !has_buffer) {
                    w.mapped = false;
                    wl.dismissPopupsOf(tl.surface_idx);
                    if (self.ptr_win == w.id) {
                        self.ptr_win = 0;
                        self.updatePointerFocus(self.timeMs());
                    }
                    self.events.push(.{ .kind = .window_unmap, .id = w.id });
                }
                if (self.scene.onClientCommit(w.id, tl.acked_serial)) {
                    self.scene.perf.last_flip_wait_us = self.nowUs() - self.scene.perf.staged_at_us;
                    self.layoutFlipped();
                }
                if (self.scene.placed(w.id) != null) self.scene.perf.client_commits += 1;
            }
            if (w.mapped and w.dialog and !resizeInFlight(w, tl)) {
                const drawn = self.windowDrawnSize(w.id);
                if (drawn[0] > 0 and drawn[1] > 0 and !std.mem.eql(i32, &drawn, &w.reported)) {
                    w.reported = drawn;
                    self.events.push(.{ .kind = .window_size, .id = w.id, .a = @intCast(drawn[0]), .b = @intCast(drawn[1]) });
                }
            }
        }
    }

    fn destroyWindow(self: *Compositor, w: *Window) void {
        const wid = w.id;
        var keep: usize = 0;
        for (self.forwarded_keys[0..self.forwarded_keys_len]) |fk| {
            if (fk.win_id != wid) {
                self.forwarded_keys[keep] = fk;
                keep += 1;
            }
        }
        self.forwarded_keys_len = keep;
        if (w.mapped) self.events.push(.{ .kind = .window_unmap, .id = wid });
        self.nc.sgtg2.removeWindow(wid);
        if (self.focused_win_id == wid) self.focused_win_id = 0;
        if (self.ptr_win == wid) self.ptr_win = 0;
        w.* = .{};
        self.updatePointerFocus(self.timeMs());
        self.events.push(.{ .kind = .window_destroy, .id = wid });
        self.scheduleAllOutputs();
    }

    fn configure(self: *Compositor, w: *Window, tl: *wl_server.Toplevel, width: i32, height: i32) u32 {
        _ = tl;
        const size_changed = width > 0 and height > 0 and (width != w.last_w or height != w.last_h);
        const serial = self.nc.wl.configureToplevel(if (w.tl) |h| h.idx else return 0, width, height);
        if (width > 0 and height > 0) {
            w.last_w = width;
            w.last_h = height;
        }
        if (serial != 0) {
            w.last_serial = serial;
            if (size_changed) w.resize_serial = serial;
        }
        return serial;
    }

    pub fn serialPending(last: u32, acked: u32) bool {
        return last != 0 and @as(i32, @bitCast(last -% acked)) > 0;
    }

    pub fn configureInFlight(w: *const Window, tl: *const wl_server.Toplevel) bool {
        return serialPending(w.last_serial, tl.acked_serial);
    }

    pub fn resizeInFlight(w: *const Window, tl: *const wl_server.Toplevel) bool {
        return serialPending(w.resize_serial, tl.acked_serial);
    }

    pub fn windowDrawnSize(self: *Compositor, win_id: u64) [2]i32 {
        const w = self.getWindowById(win_id) orelse return .{ 0, 0 };
        const tl = self.toplevelOf(w) orelse return .{ 0, 0 };
        const wl = &self.nc.wl;
        if (tl.surface_idx >= wl.surfaces.len) return .{ 0, 0 };
        const surf = &wl.surfaces[tl.surface_idx];
        const view = wl_server.windowView(surf.current, surf.buf_w, surf.buf_h) orelse return .{ 0, 0 };
        return .{ @intFromFloat(@round(view.w)), @intFromFloat(@round(view.h)) };
    }

    fn sizeDiffers(self: *Compositor, w: *const Window, width: i32, height: i32) bool {
        const d = self.windowDrawnSize(w.id);
        if (d[0] <= 0 or d[1] <= 0) return false;
        return @abs(d[0] - width) > 1 or @abs(d[1] - height) > 1;
    }

    pub fn getFocusedClass(self: *Compositor) []const u8 {
        const w = self.getWindowById(self.focused_win_id) orelse return "";
        return w.appIdSlice();
    }

    fn applyVisualActivation(self: *Compositor, target: u64) void {
        for (&self.windows) |*w| {
            if (!w.used or !w.mapped) continue;
            const tl = self.toplevelOf(w) orelse continue;
            const want = w.id == target;
            if (tl.activated == want) continue;
            tl.activated = want;
            _ = self.configure(w, tl, w.last_w, w.last_h);
        }
    }

    pub fn applyStagedTransaction(self: *Compositor) void {
        if (self.has_staged_ui) {
            self.scene.ui_motion.capture(&self.scene.ui_tree);
            self.scene.ui_tree = self.staged_ui_tree;
            self.has_staged_ui = false;
            self.scene.ui_motion.start(&self.scene.ui_tree);
        }
        if (self.has_staged_focus) {
            self.has_staged_focus = false;
            self.applyVisualActivation(self.staged_visual_focus);
        }
    }

    pub fn focusWindow(self: *Compositor, win_id: u64) void {
        const to = if (self.getWindowById(win_id)) |w| self.toplevelOf(w) else null;
        for (self.nc.wl.popups) |pp| {
            if (!pp.used or pp.done_sent) continue;
            if (to) |tl| if (tl.client_idx == pp.client_idx and !(pp.grabbed and self.nc.wl.popupRoot(pp.surface_idx) != tl.surface_idx)) continue;
            self.nc.wl.dismissPopups(pp.client_idx);
            self.scheduleAllOutputs();
        }
        self.focused_win_id = win_id;
        if (self.scene.has_pending) {
            self.staged_visual_focus = win_id;
            self.has_staged_focus = true;
        } else {
            self.has_staged_focus = false;
            self.applyVisualActivation(win_id);
        }
        self.syncKeyboard();
    }

    fn syncKeyboard(self: *Compositor) void {
        const wl = &self.nc.wl;
        const click = wl.layer(self.kb_layer_click);
        const w = self.getWindowById(self.focused_win_id);
        wl.syncKeyboardClaims(
            self.exclusiveLayer(),
            if (click) |ls| if (ls.keyboard_interactivity == 2) wl.surfaceHandle(ls.surface_idx) else null else null,
            if (w) |win| self.surfaceHandle(win) else null,
        );
        self.publishFocus(w);
    }

    fn publishFocus(self: *Compositor, w: ?*const Window) void {
        const h = if (w) |win| self.surfaceHandle(win) else null;
        if (!wl_server.SurfaceHandle.eql(h, self.nc.wl.keyboardFocus())) return;
        if (wl_server.SurfaceHandle.eql(h, self.published_focus)) return;
        self.published_focus = h;
        self.roder.pushFocus(if (h != null) w.?.appIdSlice() else "");
    }

    pub fn closeWindow(self: *Compositor, win_id: u64) void {
        const w = self.getWindowById(win_id) orelse return;
        if (self.toplevelOf(w) != null) self.nc.wl.sendToplevelClose(w.tl.?.idx);
    }

    pub fn setUiIcon(self: *Compositor, slot: u16, png_bytes: []const u8) bool {
        const ic = Gpu.decodeIconPng(png_bytes) orelse return false;
        defer std.heap.page_allocator.free(ic.argb);
        const ok = self.nc.out.setUiIcon(slot, ic.argb, ic.w, ic.h);
        if (ok) {
            self.scene.markFullDamage();
            self.scheduleAllOutputs();
        }
        return ok;
    }

    pub const ViewerError = Gpu.FileError || image.DecodeError || error{UploadFailed};

    /// One background decode. `state` hands ownership over: whoever swaps
    /// second (the thread when done, the compositor when abandoning) frees it.
    const ViewerJob = struct {
        const running = 0;
        const done = 1;
        const abandoned = 2;
        path: []u8,
        view: viewer.View,
        state: std.atomic.Value(u8) = std.atomic.Value(u8).init(running),
        result: ViewerError!image.DecodedImage = error.Unreadable,
        has_alpha: bool = false,

        fn release(job: *ViewerJob) void {
            const gpa = std.heap.page_allocator;
            if (job.result) |*d| {
                var dd = d.*;
                dd.deinit(gpa);
            } else |_| {}
            gpa.free(job.path);
            gpa.destroy(job);
        }

        fn run(job: *ViewerJob) void {
            const gpa = std.heap.page_allocator;
            job.result = blk: {
                const bytes = Gpu.readImageFile(job.path) catch |e| break :blk e;
                defer gpa.free(bytes);
                break :blk image.decodeRgba(gpa, bytes);
            };
            if (job.result) |d| job.has_alpha = image.premultiply(d.pixels) else |_| {}
            if (job.state.swap(done, .acq_rel) == abandoned) job.release();
        }
    };

    var viewer_job: ?*ViewerJob = null;

    fn abandonViewerJob() void {
        const job = viewer_job orelse return;
        viewer_job = null;
        if (job.state.swap(ViewerJob.abandoned, .acq_rel) == ViewerJob.done) job.release();
    }

    /// Start decoding PATH on a worker thread; `pollViewer` uploads it. Drops
    /// the viewer's picture and any earlier load still in flight.
    pub fn loadViewer(self: *Compositor, path: []const u8, view: viewer.View) ViewerError!void {
        const gpa = std.heap.page_allocator;
        self.clearViewer();
        const job = try gpa.create(ViewerJob);
        errdefer gpa.destroy(job);
        job.* = .{ .path = try gpa.dupe(u8, path), .view = view };
        errdefer gpa.free(job.path);
        const th = std.Thread.spawn(.{}, ViewerJob.run, .{job}) catch return error.OutOfMemory;
        th.detach();
        viewer_job = job;
    }

    /// The finished load, if any, uploaded as the viewer's texture.
    pub fn pollViewer(self: *Compositor) ?ViewerError!viewer.Image {
        const job = viewer_job orelse return null;
        if (job.state.load(.acquire) != ViewerJob.done) return null;
        viewer_job = null;
        defer job.release();
        const decoded = job.result catch |e| return e;
        if (!self.nc.out.setViewer(decoded.pixels, decoded.width, decoded.height, job.has_alpha, job.view)) return error.UploadFailed;
        return self.nc.out.viewer.?;
    }

    pub fn clearViewer(self: *Compositor) void {
        abandonViewerJob();
        self.nc.out.clearViewer();
        self.scene.markFullDamage();
        self.scheduleAllOutputs();
    }

    pub fn actViewer(self: *Compositor, op: viewer.Op, w: f32, h: f32) ?viewer.Placed {
        const im = if (self.nc.out.viewer) |*v| v else return null;
        const box: viewer.Rect = .{ .w = w * self.scale, .h = h * self.scale };
        im.view = viewer.act(im, box, op);
        self.scene.markFullDamage();
        self.scheduleAllOutputs();
        return viewer.place(im, box);
    }

    pub fn commitLayout(self: *Compositor, placed: []const scene_mod.PlacedWindow) void {
        var barriers: [limits.barrier_slots_max]scene_mod.BarrierEntry = undefined;
        var b_len: usize = 0;
        for (placed) |pw| {
            const win = self.getWindowById(pw.win_id) orelse continue;
            win.has_preconfig = false;
            const tl = self.toplevelOf(win) orelse continue;
            const want_fs = pw.fullscreen or pw.chromeless;
            const want_tiled = !(pw.floating or want_fs);
            const was_suspended = tl.suspended;
            const states = tl.tiled != want_tiled or tl.fullscreen != want_fs or was_suspended;
            tl.tiled = want_tiled;
            tl.fullscreen = want_fs;
            tl.suspended = false;
            win.fs_sent = want_fs;
            if (pw.floating and win.mapped and !configureInFlight(win, tl) and std.mem.eql(i32, &self.windowDrawnSize(win.id), &.{ pw.w, pw.h })) {
                win.last_w = pw.w;
                win.last_h = pw.h;
            }
            const resize = pw.w > 0 and pw.h > 0 and (pw.w != win.last_w or pw.h != win.last_h);
            var serial: u32 = 0;
            if (resize or states) serial = self.configure(win, tl, if (resize) pw.w else win.last_w, if (resize) pw.h else win.last_h);
            if (b_len >= limits.barrier_slots_max or !win.mapped) continue;
            if (resize and serial != 0) {
                barriers[b_len] = .{ .win_id = pw.win_id, .serial = serial, .acked = false };
                b_len += 1;
            } else if (configureInFlight(win, tl) and self.sizeDiffers(win, pw.w, pw.h)) {
                barriers[b_len] = .{ .win_id = pw.win_id, .serial = win.last_serial, .acked = false };
                b_len += 1;
            } else if (was_suspended and serial != 0 and !self.nc.sgtg2.hasReadySurface(pw.win_id)) {
                barriers[b_len] = .{ .win_id = pw.win_id, .serial = serial, .acked = false };
                b_len += 1;
            }
        }
        self.flushClients();
        self.scene.perf.staged_at_us = self.nowUs();
        self.scene.stageLayout(placed, barriers[0..b_len], self.nowMs());
        if (!self.scene.has_pending) {
            self.scene.perf.last_flip_wait_us = 0;
            self.layoutFlipped();
        }
    }

    fn syncSuspendedStates(self: *Compositor) void {
        for (&self.windows) |*w| {
            if (!w.used or !w.mapped) continue;
            const tl = self.toplevelOf(w) orelse continue;
            const want = !self.scene.isPlaced(w.id);
            var width = w.last_w;
            var height = w.last_h;
            var send = tl.suspended != want;
            if (want and w.has_preconfig) {
                w.has_preconfig = false;
                if (w.preconfig_w != w.last_w or w.preconfig_h != w.last_h) {
                    tl.tiled = false;
                    tl.fullscreen = w.preconfig_fs;
                    w.fs_sent = w.preconfig_fs;
                    width = w.preconfig_w;
                    height = w.preconfig_h;
                    send = true;
                }
            }
            tl.suspended = want;
            if (send) _ = self.configure(w, tl, width, height);
        }
    }

    pub fn flushClients(self: *Compositor) void {
        for (&self.nc.wl.clients) |*cl| {
            if (cl.used) _ = cl.flushTx();
        }
    }

    pub fn preconfigure(self: *Compositor, id: u64, width: i32, height: i32, fullscreen: bool) bool {
        if (width <= 0 or height <= 0) return false;
        if (self.scene.willBePlaced(id)) return false;
        const win = self.getWindowById(id) orelse return false;
        if (!win.mapped) return false;
        const tl = self.toplevelOf(win) orelse return false;
        if (self.scene.isPlaced(id)) {
            win.preconfig_w = width;
            win.preconfig_h = height;
            win.preconfig_fs = fullscreen;
            win.has_preconfig = true;
            return false;
        }
        win.has_preconfig = false;
        if (width == win.last_w and height == win.last_h) return false;
        tl.tiled = false;
        tl.fullscreen = fullscreen;
        win.fs_sent = fullscreen;
        _ = self.configure(win, tl, width, height);
        return true;
    }

    pub fn initialConfigure(self: *Compositor, id: u64, width: i32, height: i32, tiled: bool, fullscreen: bool) void {
        const win = self.getWindowById(id) orelse return;
        if (!win.awaiting_initial) return;
        const tl = self.toplevelOf(win) orelse return;
        win.awaiting_initial = false;
        tl.tiled = tiled and !fullscreen;
        tl.fullscreen = fullscreen;
        win.fs_sent = fullscreen;
        _ = self.configure(win, tl, @max(0, width), @max(0, height));
        self.flushClients();
    }

    fn syncPresence(self: *Compositor) void {
        for (&self.windows) |*w| {
            if (!w.used) continue;
            const tl = self.toplevelOf(w) orelse continue;
            var shown = false;
            if (w.mapped) for (self.scene.active_wins[0..self.scene.active_len]) |pw| {
                if (pw.win_id == w.id) {
                    shown = true;
                    break;
                }
            };
            self.nc.wl.setShown(tl.surface_idx, shown);
        }
    }

    fn initialConfigureFallback(self: *Compositor, now_ms: i64) void {
        for (&self.windows) |*w| {
            if (w.used and w.awaiting_initial and now_ms - w.created_ms >= limits.initial_configure_ms) {
                self.initialConfigure(w.id, 0, 0, false, false);
            }
        }
    }

    pub fn scheduleAllOutputs(self: *Compositor) void {
        self.scene.markFullDamage();
        self.nc.out.dirty = true;
    }

    pub fn scheduleDamaged(self: *Compositor) void {
        self.nc.out.dirty = true;
    }

    fn surfaceOf(ctx: ?*const anyopaque, wl: *const wl_server.NativeWaylandServer, win_id: u64) ?u16 {
        _ = wl;
        const self: *Compositor = @ptrCast(@alignCast(@constCast(ctx orelse return null)));
        const w = self.getWindowById(win_id) orelse return null;
        if (!w.mapped) return null;
        const tl = self.toplevelOf(w) orelse return null;
        return tl.surface_idx;
    }

    fn onCompose(ctx: *anyopaque) void {
        const self: *Compositor = @ptrCast(@alignCast(ctx));
        self.frame_start_us = self.nowUs();
        self.scene.perf.recordFrameStart(self.frame_start_us);
        const now = self.nowMs();
        const gliding = self.scene.tickMotion(now);
        const springing = self.scene.tickUi(now, self.scale);
        const coasting = self.tickScrollMomentum(now);
        self.animating = gliding or springing or coasting;
        self.gliding = gliding;
        self.syncSchedFocus();
        self.sched_focus.publishFrame(self.refreshMhz(), self.animating);
        var wins: [limits.layout_rects_max]scene_mod.PlacedWindow = undefined;
        var n: usize = 0;
        for (self.scene.active_wins[0..self.scene.active_len]) |pw| {
            if (n == wins.len) break;
            var p = pw;
            if (pw.draw.w > 0 and pw.draw.h > 0) {
                p.x = @intFromFloat(@round(pw.draw.x));
                p.y = @intFromFloat(@round(pw.draw.y));
                p.w = @intFromFloat(@round(pw.draw.w));
                p.h = @intFromFloat(@round(pw.draw.h));
            }
            if (self.getWindowById(pw.win_id)) |w| {
                if (w.mapped and w.shown_us == 0) w.shown_us = self.nowUs();
            }
            wins[n] = p;
            n += 1;
        }
        if (self.gpu.wp_dirty) if (self.gpu.wp_rgb) |rgb| {
            self.gpu.wp_dirty = !self.nc.out.setWallpaper(rgb, self.gpu.wp_w, self.gpu.wp_h);
        };
        const sc = &self.scene;
        const look: nc_mod.OutputRenderer.GlassLook = .{
            .windows = if (sc.glass_enabled) sc.glass else null,
            .cards = if (sc.glass_enabled and sc.blur_enabled) sc.glass else null,
            .ui_shift = sc.ui_motion.shift,
            .text_rendering = ttf_mod.fromU8(sc.text_rendering),
        };
        const surface_of: nc_mod.OutputRenderer.SurfaceOf = .{ .ctx = @ptrCast(self), .func = surfaceOf };
        self.damageSgtg2Wakes(wins[0..n]);
        var shown: [limits.layout_rects_max]u64 = undefined;
        for (wins[0..n], shown[0..n]) |w, *id| id.* = w.win_id;
        self.nc.sgtg2.noteShown(shown[0..n]);
        self.nc.out.composeWith(&self.nc.wl, &self.nc.sgtg2, wins[0..n], self.scale, sc.corner_radius, surface_of, &sc.ui_tree, look);
        const cursor = self.cursorBox(self.scale);
        const cursor_sig = self.cursorSig();
        self.content_len = self.nc.out.list.len;
        self.damage_seq += 1;
        self.composeAnnotations(&self.nc.out, self.scale);
        self.composeCursor(&self.nc.out.list, self.scale);
        self.nc.out.composeSao(&self.nc.sao, self.scale, look.cards);
        self.nc.out.video_plane_off = self.gpu.video_plane_off;
        self.nc.out.shot_due = self.gpu.shot_len > 0 or self.gpu.audit.enabled;
        sc.perf.dmabuf_feedback_sent += self.nc.wl.setScanoutSurface(if (self.nc.out.sao_active) null else self.nc.out.fullscreen_surface);
        if (!rectEql(cursor, self.cursor_drawn) or cursor_sig != self.cursor_drawn_sig) {
            if (self.cursor_drawn) |old| sc.addTopDamage(old);
            if (cursor) |b| sc.addTopDamage(b);
            self.cursor_drawn = cursor;
            self.cursor_drawn_sig = cursor_sig;
        }
        self.planFrame();
        for (self.nc.mirrors[1..], 1..) |*m, i| {
            if (m.share == null or !self.nc.wl.outputActive(i)) continue;
            m.composeWith(&self.nc.wl, &self.nc.sgtg2, wins[0..n], self.nc.mirror_scale[i], sc.corner_radius, surface_of, &sc.ui_tree, look);
            self.composeAnnotations(m, self.nc.mirror_scale[i]);
            self.composeCursor(&m.list, self.nc.mirror_scale[i]);
            m.composeSao(&self.nc.sao, self.nc.mirror_scale[i], look.cards);
        }
    }

    fn composeAnnotations(self: *const Compositor, out: *nc_mod.OutputRenderer, scale: f32) void {
        if (!out.locked) out.list.addAnnotations(self.annotations.items(), scale, out.atlas);
    }

    pub fn setAnnotations(self: *Compositor, list: []const annotations_mod.Annotation) void {
        if (list.len == 0 and self.annotations.len == 0) return;
        self.annotations.set(list);
        self.scheduleAllOutputs();
    }

    pub fn frameHash(self: *Compositor, win_id: ?u64) ?u64 {
        const Commits = struct {
            wl: *const wl_server.NativeWaylandServer,
            pub fn of(c: @This(), i: u16) u64 {
                return if (i < c.wl.surfaces.len) c.wl.surfaces[i].commit_count else 0;
            }
        };
        const commits: Commits = .{ .wl = &self.nc.wl };
        const placed = self.scene.active_wins[0..self.scene.active_len];
        var above = placed;
        var h = std.hash.Wyhash.init(0);
        if (win_id) |id| {
            const at = for (placed, 0..) |w, i| {
                if (w.win_id == id) break i;
            } else return null;
            above = placed[at..];
            h.update(std.mem.asBytes(&[_]u32{ self.nc.out.list.width, self.nc.out.list.height }));
            if (!self.nc.out.hashWindow(&h, id, self.content_len, commits)) return null;
            if (surfaceOf(self, &self.nc.wl, id)) |sidx| {
                var tree: [48]wl_server.TreeSurface = undefined;
                for (tree[0..self.nc.wl.surfaceTree(sidx, &tree)]) |t| if (t.popup) {
                    h.update(std.mem.asBytes(&[_]i32{ t.x, t.y, t.w, t.h }));
                    h.update(std.mem.asBytes(&[_]u64{ t.surface_idx, commits.of(t.surface_idx) }));
                };
            }
        } else h.update(std.mem.asBytes(&self.nc.out.list.contentHash(self.content_len, commits)));
        for (above) |w| {
            const target = above[0];
            if (win_id != null and (w.x >= target.x + target.w or target.x >= w.x + w.w or w.y >= target.y + target.h or target.y >= w.y + w.h)) continue;
            h.update(std.mem.asBytes(&w.win_id));
            h.update(std.mem.asBytes(&[_]i32{ w.x, w.y, w.w, w.h }));
        }
        h.update(std.mem.asBytes(&self.focused_win_id));
        h.update(&.{ @intFromBool(self.nc.wl.seat.locked), @intFromBool(self.nc.wl.seat.sao) });
        return h.final();
    }

    fn planFrame(self: *Compositor) void {
        const out = &self.nc.out;
        const sc = &self.scene;
        out.cache_glass = true;
        out.damage_check = self.gpu.damage_check;
        if (sc.damage_marks != self.damage_marks_seen) out.unhashed_change = true;
        defer self.damage_marks_seen = sc.damage_marks;
        self.damageCommits();
        const sao_active = self.nc.sao.blocksUntrustedIo();
        if (self.gliding or self.was_gliding or out.locked or out.locked != self.was_locked or sao_active or sao_active != self.was_sao) sc.markFullDamage();
        self.was_gliding = self.gliding;
        self.was_locked = out.locked;
        self.was_sao = sao_active;
        const items = out.list.cmds[0..out.list.len];
        var lives: usize = 0;
        for (items) |*cmd| switch (cmd.*) {
            .glass => |*gc| {
                if (gc.rim or gc.bg or gc.key == 0) continue;
                const box = gc.blurBox(out.width, out.height) orelse continue;
                const r: scene_mod.Rect = .{ .x = box[0], .y = box[1], .w = box[2], .h = box[3] };
                gc.rebuild = !self.glassKept(gc.key, box) or sc.backdropChanged(r, gc.key);
                if (gc.rebuild) {
                    sc.addTopDamage(r);
                    sc.addDamage(physRect(gc.rect, 0));
                }
                lives += 1;
            },
            else => {},
        };
        if (lives > dl.GLASS_LIVE_MAX) for (items) |*cmd| switch (cmd.*) {
            .glass => |*gc| if (!gc.rim and !gc.bg and gc.key != 0 and !gc.rebuild) {
                gc.rebuild = true;
                if (gc.blurBox(out.width, out.height)) |box| sc.addTopDamage(.{ .x = box[0], .y = box[1], .w = box[2], .h = box[3] });
                sc.addDamage(physRect(gc.rect, 0));
            },
            else => {},
        };
        var rebuilt: [dl.GLASS_SLOTS]bool = @splat(true);
        for (items) |*cmd| switch (cmd.*) {
            .glass => |*gc| {
                if (gc.rim) gc.rebuild = rebuilt[gc.slot % dl.GLASS_SLOTS] else rebuilt[gc.slot % dl.GLASS_SLOTS] = gc.rebuild;
            },
            else => {},
        };
        out.damage = if (sc.full_damage) null else .{
            .x = @floatFromInt(sc.damage.x),
            .y = @floatFromInt(sc.damage.y),
            .w = @floatFromInt(@max(sc.damage.w, 0)),
            .h = @floatFromInt(@max(sc.damage.h, 0)),
        };
    }

    fn glassKept(self: *Compositor, key: u64, box: [4]i32) bool {
        const out = &self.nc.out;
        return switch (out.mode) {
            .soft => out.soft_glass.has(key, box),
            .gpu => out.gpu_ready and out.gpu.glassCached(key, box),
            .none => false,
        };
    }

    fn loadCursorTheme(self: *Compositor) void {
        const alloc = std.heap.page_allocator;
        var img = xcursor.loadDefault(alloc, self.scale) orelse return;
        defer img.deinit(alloc);
        if (!self.nc.out.setCursorImage(img.pixels, img.width, img.height)) return;
        self.cursor_image = .{ .w = img.width, .h = img.height, .xhot = img.xhot, .yhot = img.yhot };
    }

    fn cursorSig(self: *const Compositor) u64 {
        if (self.cursor_hidden) return 0;
        return switch (self.nc.wl.activeCursor(self.nc.wl.pointerClient())) {
            .hidden => 0,
            .shape => |s| 1 + (@as(u64, s) << 1),
            .surface => |cs| (1 << 63) | (@as(u64, cs.surface_idx) << 40) ^ cs.commit_count ^ (@as(u64, @as(u32, @bitCast(cs.hotspot_x))) << 16) ^ @as(u32, @bitCast(cs.hotspot_y)),
        };
    }

    fn composeCursor(self: *const Compositor, list: *dl.DrawList, scale: f32) void {
        if (self.cursor_hidden) return;
        switch (self.nc.wl.activeCursor(self.nc.wl.pointerClient())) {
            .hidden => {},
            .shape => |s| list.addCursorShape(s, self.nc.cursor_x, self.nc.cursor_y, self.cursor_size_pt, scale),
            .surface => |cs| {
                const x = @round((self.nc.cursor_x - @as(f32, @floatFromInt(cs.hotspot_x))) * scale);
                const y = @round((self.nc.cursor_y - @as(f32, @floatFromInt(cs.hotspot_y))) * scale);
                const w = @max(1.0, @round(cs.logical_w * scale));
                const h = @max(1.0, @round(cs.logical_h * scale));
                list.addCursorSurface(cs.surface_idx, .{ .x = x, .y = y, .w = w, .h = h }, cs.uv);
            },
        }
    }

    fn cursorBox(self: *const Compositor, scale: f32) ?scene_mod.Rect {
        if (self.cursor_hidden) return null;
        return switch (self.nc.wl.activeCursor(self.nc.wl.pointerClient())) {
            .hidden => null,
            .shape => |s| blk: {
                const r = dl.cursor_atlas.shapeRect(s, self.nc.cursor_x, self.nc.cursor_y, self.cursor_size_pt, scale);
                break :blk .{ .x = @intFromFloat(r[0]), .y = @intFromFloat(r[1]), .w = @intFromFloat(r[2]), .h = @intFromFloat(r[3]) };
            },
            .surface => |cs| .{
                .x = @intFromFloat(@round((self.nc.cursor_x - @as(f32, @floatFromInt(cs.hotspot_x))) * scale)),
                .y = @intFromFloat(@round((self.nc.cursor_y - @as(f32, @floatFromInt(cs.hotspot_y))) * scale)),
                .w = @intFromFloat(@max(1.0, @round(cs.logical_w * scale))),
                .h = @intFromFloat(@max(1.0, @round(cs.logical_h * scale))),
            },
        };
    }

    fn addPointer(self: *const Compositor, list: *dl.DrawList, box: scene_mod.Rect, scale: f32) void {
        const r: dl.Rect = .{ .x = @floatFromInt(box.x), .y = @floatFromInt(box.y), .w = @floatFromInt(box.w), .h = @floatFromInt(box.h) };
        if (self.cursor_image != null) {
            list.addTexture(.{ .src = .cursor, .rect = r, .has_alpha = true, .clip = list.output() });
        } else list.addArrowCursor(r.x, r.y, dl.arrowUnit(@floatFromInt(xcursor.targetPx(xcursor.envSize(), scale))));
    }

    fn rectEql(a: ?scene_mod.Rect, b: ?scene_mod.Rect) bool {
        if (a == null or b == null) return a == null and b == null;
        return std.meta.eql(a.?, b.?);
    }

    fn physRect(r: dl.Rect, pad: i32) scene_mod.Rect {
        const x0: i32 = @intFromFloat(@floor(r.x));
        const y0: i32 = @intFromFloat(@floor(r.y));
        const x1: i32 = @intFromFloat(@ceil(r.x + r.w));
        const y1: i32 = @intFromFloat(@ceil(r.y + r.h));
        return .{ .x = x0 - pad, .y = y0 - pad, .w = x1 - x0 + 2 * pad, .h = y1 - y0 + 2 * pad };
    }

    fn damageCommits(self: *Compositor) void {
        const wl = &self.nc.wl;
        if (wl.popup_gen != self.popup_gen_seen) {
            self.popup_gen_seen = wl.popup_gen;
            self.scene.markFullDamage();
        }
        for (&wl.surfaces, 0..) |*s, i| {
            if (!s.used) {
                if (self.surf_commit_seen[i] != 0) {
                    self.surf_commit_seen[i] = 0;
                    self.scene.markFullDamage();
                }
                continue;
            }
            if (s.commit_count == self.surf_commit_seen[i]) continue;
            self.surf_commit_seen[i] = s.commit_count;
            const w = self.windowOfSurface(@intCast(i)) orelse {
                if (wl.cursor_surface_idx != null and wl.cursor_surface_idx.? == @as(u16, @intCast(i))) {
                    if (self.cursor_drawn) |old| self.scene.addTopDamage(old);
                    if (self.cursorBox(self.scale)) |cur| self.scene.addTopDamage(cur);
                    continue;
                }
                self.scene.markFullDamage();
                continue;
            };
            const pw = self.scene.placed(w.id) orelse continue;
            const has_sub = s.current.has_damage and s.current.damage.w > 0 and s.current.damage.h > 0;
            if (has_sub) {
                self.recordWindowDamage(w.id, s.current.damage.x, s.current.damage.y, s.current.damage.w, s.current.damage.h);
            } else {
                self.recordWindowDamage(w.id, 0, 0, pw.w, pw.h);
            }
            const s_: f32 = self.scale;
            const unscaled = if (self.windowView(w)) |v|
                (v.x == 0 and v.y == 0 and @abs(v.w - @as(f32, @floatFromInt(pw.w))) < 0.5 and @abs(v.h - @as(f32, @floatFromInt(pw.h))) < 0.5)
            else
                true;
            const dmg = if (has_sub and unscaled) blk: {
                const dx = @max(@as(f32, @floatFromInt(s.current.damage.x)), 0);
                const dy = @max(@as(f32, @floatFromInt(s.current.damage.y)), 0);
                const max_w = @max(@as(f32, @floatFromInt(pw.w)) - dx, 0);
                const max_h = @max(@as(f32, @floatFromInt(pw.h)) - dy, 0);
                const dw = @min(@as(f32, @floatFromInt(s.current.damage.w)), max_w);
                const dh = @min(@as(f32, @floatFromInt(s.current.damage.h)), max_h);
                if (dw > 0 and dh > 0)
                    break :blk physRect(.{
                        .x = (@as(f32, @floatFromInt(pw.x)) + dx) * s_,
                        .y = (@as(f32, @floatFromInt(pw.y)) + dy) * s_,
                        .w = dw * s_,
                        .h = dh * s_,
                    }, 2);
                break :blk physRect(.{ .x = @as(f32, @floatFromInt(pw.x)) * s_, .y = @as(f32, @floatFromInt(pw.y)) * s_, .w = @as(f32, @floatFromInt(pw.w)) * s_, .h = @as(f32, @floatFromInt(pw.h)) * s_ }, 2);
            } else physRect(.{ .x = @as(f32, @floatFromInt(pw.x)) * s_, .y = @as(f32, @floatFromInt(pw.y)) * s_, .w = @as(f32, @floatFromInt(pw.w)) * s_, .h = @as(f32, @floatFromInt(pw.h)) * s_ }, 2);
            if (pw.glass) self.scene.addOwnDamage(w.id, dmg) else self.scene.addDamage(dmg);
        }
    }

    fn damageSgtg2Wakes(self: *Compositor, wins: []const scene_mod.PlacedWindow) void {
        if (!self.nc.sgtg2_dirty) return;
        self.nc.sgtg2_dirty = false;
        const pool = &self.nc.sgtg2;
        if (pool.topology_changed) return self.scene.markFullDamage();
        const s: f32 = self.scale;
        for (wins) |w| {
            if (!pool.hasNeedsRepaint(w.win_id)) continue;
            const wx = @as(f32, @floatFromInt(w.x)) * s;
            const wy = @as(f32, @floatFromInt(w.y)) * s;
            const ww = @as(f32, @floatFromInt(w.w)) * s;
            const wh = @as(f32, @floatFromInt(w.h)) * s;
            const dmg = if (pool.damageSubRectFor(w.win_id, ww, wh)) |sub|
                physRect(.{ .x = wx + sub[0], .y = wy + sub[1], .w = sub[2], .h = sub[3] }, 2)
            else
                physRect(.{ .x = wx, .y = wy, .w = ww, .h = wh }, 2);
            if (w.glass) self.scene.addOwnDamage(w.win_id, dmg) else self.scene.addDamage(dmg);
        }
    }

    fn popupBounds(ctx: ?*anyopaque, root: u16) ?wl_server.PopupBox {
        const self: *Compositor = @ptrCast(@alignCast(ctx orelse return null));
        const w = self.windowOfSurface(root) orelse return null;
        const pw = self.scene.placed(w.id) orelse return null;
        const f = self.surfaceFrame(w, pw);
        return .{ .x = -@as(i32, @intFromFloat(@round(f[0]))), .y = -@as(i32, @intFromFloat(@round(f[1]))), .w = @intCast(self.logicalW()), .h = @intCast(self.logicalH()) };
    }

    const SurfaceHit = struct { surface: ?wl_server.SurfaceHandle, win: u64, ox: f32, oy: f32, kx: f32 = 1, ky: f32 = 1 };

    fn surfaceAt(self: *Compositor, x: f32, y: f32) ?SurfaceHit {
        const wl = &self.nc.wl;
        if (self.layerSurfaceAt(x, y, &.{ 3, 2 })) |h| return h;
        var tree: [48]wl_server.TreeSurface = undefined;
        for (&self.windows) |*w| {
            if (!w.used or !w.mapped) continue;
            const tl = self.toplevelOf(w) orelse continue;
            const pw = self.scene.placed(w.id) orelse continue;
            const n = wl.surfaceTree(tl.surface_idx, &tree);
            var i = n;
            while (i > 0) {
                i -= 1;
                const t = tree[i];
                if (!t.popup) continue;
                const f = self.surfaceFrame(w, pw);
                if (hitTree(f, t, x, y)) |o| return .{ .surface = wl.surfaceHandle(t.surface_idx), .win = w.id, .ox = o[0], .oy = o[1], .kx = f[2], .ky = f[3] };
            }
        }
        const pw = self.scene.windowAt(x, y) orelse return self.layerSurfaceAt(x, y, &.{1});
        const w = self.getWindowById(pw.win_id) orelse return null;
        if (!w.mapped) return null;
        const tl = self.toplevelOf(w) orelse return null;
        const f = self.surfaceFrame(w, pw);
        const n = wl.surfaceTree(tl.surface_idx, &tree);
        var i = n;
        while (i > 0) {
            i -= 1;
            const t = tree[i];
            if (t.popup or t.below) continue;
            if (hitTree(f, t, x, y)) |o| return .{ .surface = wl.surfaceHandle(t.surface_idx), .win = w.id, .ox = o[0], .oy = o[1], .kx = f[2], .ky = f[3] };
        }
        return .{ .surface = self.surfaceHandle(w) orelse return null, .win = w.id, .ox = f[0], .oy = f[1], .kx = f[2], .ky = f[3] };
    }

    fn layerArrangement(self: *const Compositor) wl_server.LayerArrangement {
        return wl_server.arrangeLayers(&self.nc.wl.layer_surfaces, @floatFromInt(self.logicalW()), @floatFromInt(self.logicalH()));
    }

    fn layerSurfaceAt(self: *Compositor, x: f32, y: f32, bands: []const u32) ?SurfaceHit {
        const wl = &self.nc.wl;
        var sizes: [wl_server.MAX_LAYER_SURFACES]?[2]f32 = @splat(null);
        for (wl.layer_surfaces, 0..) |ls, i| if (ls.used) if (wl.surfaceViewOf(ls.surface_idx)) |v| {
            sizes[i] = .{ v.sw, v.sh };
        };
        const arr = self.layerArrangement();
        const i = wl_server.layerAt(&wl.layer_surfaces, arr, &sizes, x, y, bands) orelse return null;
        const h = wl.surfaceHandle(wl.layer_surfaces[i].surface_idx) orelse return null;
        const b = arr.boxes[i].?;
        return .{ .surface = h, .win = 0, .ox = b[0], .oy = b[1] };
    }

    fn layerOf(self: *const Compositor, h: ?wl_server.SurfaceHandle) ?wl_server.LayerHandle {
        const wl = &self.nc.wl;
        if (wl.surface(h) == null) return null;
        for (wl.layer_surfaces, 0..) |ls, i| {
            if (ls.used and ls.configured and ls.surface_idx == h.?.idx) return wl.layerHandle(i);
        }
        return null;
    }

    fn exclusiveLayer(self: *const Compositor) ?wl_server.SurfaceHandle {
        const wl = &self.nc.wl;
        for ([_]u32{ 3, 2 }) |band| {
            var i: usize = wl.layer_surfaces.len;
            while (i > 0) {
                i -= 1;
                const ls = wl.layer_surfaces[i];
                if (!ls.used or !ls.configured or ls.layer != band or ls.keyboard_interactivity != 1) continue;
                if (wl.surfaceViewOf(ls.surface_idx) != null) return wl.surfaceHandle(ls.surface_idx);
            }
        }
        return null;
    }

    fn syncLayerReserved(self: *Compositor) void {
        const r = self.layerArrangement().reserved(@floatFromInt(self.logicalW()), @floatFromInt(self.logicalH()));
        var now: [4]i32 = undefined;
        for (r, 0..) |v, i| now[i] = @intFromFloat(@round(v));
        if (std.mem.eql(i32, &now, &self.layer_reserved)) return;
        self.layer_reserved = now;
        self.events.push(.{ .kind = .output_change });
    }

    pub fn layerReserved(self: *const Compositor) [4]i32 {
        return self.layer_reserved;
    }

    fn surfaceFrame(self: *Compositor, w: *const Window, pw: scene_mod.PlacedWindow) [4]f32 {
        const o = self.layoutPoint(w, pw, 0, 0);
        const v = self.windowView(w) orelse return .{ o[0], o[1], 1, 1 };
        const kx: f32 = if (v.w > 0 and pw.w > 0) @as(f32, @floatFromInt(pw.w)) / v.w else 1;
        const ky: f32 = if (v.h > 0 and pw.h > 0) @as(f32, @floatFromInt(pw.h)) / v.h else 1;
        return .{ o[0], o[1], kx, ky };
    }

    fn hitTree(f: [4]f32, t: wl_server.TreeSurface, x: f32, y: f32) ?[2]f32 {
        const ox = f[0] + @as(f32, @floatFromInt(t.x)) * f[2];
        const oy = f[1] + @as(f32, @floatFromInt(t.y)) * f[3];
        if (x < ox or y < oy or x >= ox + @as(f32, @floatFromInt(t.w)) * f[2] or y >= oy + @as(f32, @floatFromInt(t.h)) * f[3]) return null;
        return .{ ox, oy };
    }

    fn ptrOnPopup(self: *Compositor) bool {
        const wl = &self.nc.wl;
        if (wl.pointerClient() == null) return false;
        var idx = wl.pointer_focus.?.idx;
        var d: u8 = 0;
        while (d < 16) : (d += 1) {
            if (wl.popupOfSurface(idx) != null) return true;
            var parent: ?u16 = null;
            for (wl.subsurfaces) |ss| if (ss.used and ss.surface_idx == idx and ss.parent_surface_idx != idx) {
                parent = ss.parent_surface_idx;
            };
            idx = parent orelse return false;
        }
        return false;
    }

    fn windowOfSurface(self: *Compositor, sidx: u16) ?*Window {
        for (&self.windows) |*w| {
            if (!w.used) continue;
            const tl = self.toplevelOf(w) orelse continue;
            if (tl.surface_idx == sidx) return w;
        }
        return null;
    }

    fn afterFrame(self: *Compositor, rep: nc_mod.FrameReport) void {
        const dt: i64 = self.nowUs() - self.frame_start_us;
        self.scene.perf.recordFrame(@intCast(std.math.clamp(dt, 0, std.math.maxInt(u32))), rep.direct);
        self.emitFrameFact(@intCast(std.math.clamp(dt, 0, std.math.maxInt(u32))));
        const p = &self.scene.perf;
        if (rep.partial) p.partial_damage_frames += 1 else p.full_damage_frames += 1;
        p.repaint_px += rep.repaint_px;
        if (rep.bg_built) p.glass_bg_builds += 1;
        if (rep.overlay) p.overlay_frames += 1;
        if (rep.video) p.video_plane_frames += 1;
        if (rep.planes_refused) p.video_plane_rejected += 1;
        if (rep.gpu_us) |us| p.recordGpu(us);
        for (self.nc.out.list.items()) |cmd| switch (cmd) {
            .glass => |gc| if (!gc.rim and !gc.bg and gc.key != 0) {
                const card = gc.key & dl.card_key != 0;
                if (gc.rebuild) {
                    if (card) p.blur_passes_run += 1 else p.glass_live_builds += 1;
                } else if (card) p.blur_passes_skipped += 1 else p.glass_live_reused += 1;
            },
            else => {},
        };
        if (rep.checked) {
            p.damage_checked += 1;
            if (rep.mismatch_px > 0) {
                p.damage_mismatch_frames += 1;
                p.damage_mismatch_px_max = @max(p.damage_mismatch_px_max, rep.mismatch_px);
            }
        }
        self.scene.clearDamage();
        if (self.gpu.shot_len > 0 or self.gpu.audit.enabled) self.gpu.capture(&self.nc.out);
    }

    fn emitFrameFact(self: *Compositor, draw_us: u32) void {
        if (self.facts_off) return;
        const vrefresh: u32 = if (self.nc.out.pipe) |pipe| pipe.mode.vrefresh else 0;
        const s = self.frame_sampler.observe(self.nowUs(), draw_us, frame_facts.budgetUs(vrefresh)) orelse return;
        if (self.facts_ring == null) {
            var pbuf: [256]u8 = undefined;
            const path = facts.wire.defaultRingPath(&pbuf, "segel") catch return;
            self.facts_ring = facts.SpscRing.openOrCreate(path, .segel) catch return;
        }
        const r = &(self.facts_ring orelse return);
        const tx_ns: i64 = @intCast(sys.nanoTimestamp());
        const eid = facts.entityId("segel/frame", "main");
        _ = r.pushInt(tx_ns, eid, "segel", "frame-draw-us", s.draw_us, .assert);
        _ = r.pushBool(tx_ns, eid, "segel", "frame-miss?", s.miss, .assert);
    }

    pub fn renderNow(self: *Compositor) bool {
        if (self.nc.out.mode == .none) return false;
        self.nc.sgtg2.uploadPendingImages();
        onCompose(@ptrCast(self));
        const drm: ?*const @TypeOf(self.nc.drm) = if (self.nc.drm.fd >= 0) &self.nc.drm else null;
        const report = self.nc.out.render(drm);
        if (!report.rendered) return false;
        for (self.nc.mirrors[1..], 1..) |*m, i| {
            if (m.share != null and self.nc.wl.outputActive(i)) _ = m.render(null);
        }
        self.afterFrame(report);
        if (self.nc.drm.fd < 0) _ = self.nc.wl.presentFeedback(@intCast(self.nowUs() * 1000), 0, self.nc.frame_count, 0);
        return true;
    }

    pub const CaptureFormat = enum { png, ppm };
    pub const CaptureRegion = struct { x: i32, y: i32, w: i32, h: i32 };
    pub const CaptureOpts = struct {
        region: ?CaptureRegion = null,
        scale: ?f32 = null,
        format: CaptureFormat = .png,
        window: ?u64 = null,
    };
    pub const CaptureResult = struct {
        width: u32,
        height: u32,
        damage_seq: u64 = 0,
        frame_hash: ?u64 = null,
    };

    /// Synchronously capture the current output (or a logical region of it)
    /// to PATH as PNG (default) or PPM. Forces a composed render if direct
    /// scanout or a dirty frame is active so readback always succeeds.
    pub fn captureToFile(self: *Compositor, path: []const u8, opts: CaptureOpts) ?CaptureResult {
        if (self.nc.out.mode == .none) return null;
        const fb_w: u32 = self.nc.out.width;
        const fb_h: u32 = self.nc.out.height;
        if (fb_w == 0 or fb_h == 0) return null;

        const need_render = self.nc.out.dirty or
            (self.nc.out.mode == .gpu and
                (self.nc.out.state.front == null or self.nc.out.state.front == drm_dcp.ScanoutState.DIRECT));
        if (need_render) {
            const prev_shot_due = self.nc.out.shot_due;
            self.nc.out.shot_due = true;
            defer self.nc.out.shot_due = prev_shot_due;
            self.scene.markFullDamage();
            _ = self.renderNow();
        }

        const s: f32 = if (self.scale > 0) self.scale else 1.0;
        var cx: u32 = 0;
        var cy: u32 = 0;
        var cw: u32 = fb_w;
        var ch: u32 = fb_h;
        var logical_w: f32 = @floatFromInt(self.logicalW());
        var logical_h: f32 = @floatFromInt(self.logicalH());
        if (opts.region) |r| {
            if (r.w <= 0 or r.h <= 0) return null;
            const x0_i: i64 = @intFromFloat(@round(@as(f32, @floatFromInt(r.x)) * s));
            const y0_i: i64 = @intFromFloat(@round(@as(f32, @floatFromInt(r.y)) * s));
            const x1_i: i64 = @intFromFloat(@round(@as(f32, @floatFromInt(r.x + r.w)) * s));
            const y1_i: i64 = @intFromFloat(@round(@as(f32, @floatFromInt(r.y + r.h)) * s));
            const x0: u32 = @intCast(std.math.clamp(x0_i, 0, @as(i64, fb_w)));
            const y0: u32 = @intCast(std.math.clamp(y0_i, 0, @as(i64, fb_h)));
            const x1: u32 = @intCast(std.math.clamp(x1_i, @as(i64, x0), @as(i64, fb_w)));
            const y1: u32 = @intCast(std.math.clamp(y1_i, @as(i64, y0), @as(i64, fb_h)));
            if (x1 <= x0 or y1 <= y0) return null;
            cx = x0;
            cy = y0;
            cw = x1 - x0;
            ch = y1 - y0;
            logical_w = @as(f32, @floatFromInt(cw)) / s;
            logical_h = @as(f32, @floatFromInt(ch)) / s;
        }

        const gpa = std.heap.page_allocator;
        const px = gpa.alloc(u32, @as(usize, cw) * @as(usize, ch)) catch return null;
        defer gpa.free(px);
        if (!self.nc.out.readbackRegion(cx, cy, cw, ch, px)) return null;

        const out_w: u32 = if (opts.scale) |os|
            std.math.clamp(@as(u32, @intFromFloat(@max(1.0, @round(logical_w * os)))), 1, image.MAX_DIM)
        else
            cw;
        const out_h: u32 = if (opts.scale) |os|
            std.math.clamp(@as(u32, @intFromFloat(@max(1.0, @round(logical_h * os)))), 1, image.MAX_DIM)
        else
            ch;

        const rgb = image.extractCropScaleRgb(gpa, px, cw, ch, 0, 0, cw, ch, out_w, out_h) catch return null;
        defer gpa.free(rgb);

        const file = std.Io.Dir.cwd().createFile(sys.io(), path, .{}) catch return null;
        defer file.close(sys.io());
        switch (opts.format) {
            .ppm => {
                var hdr_buf: [64]u8 = undefined;
                const hdr = std.fmt.bufPrint(&hdr_buf, "P6\n{d} {d}\n255\n", .{ out_w, out_h }) catch return null;
                file.writeStreamingAll(sys.io(), hdr) catch return null;
                file.writeStreamingAll(sys.io(), rgb) catch return null;
            },
            .png => {
                const png = image.encodePngRgb(gpa, out_w, out_h, rgb) catch return null;
                defer gpa.free(png);
                file.writeStreamingAll(sys.io(), png) catch return null;
            },
        }
        return .{
            .width = out_w,
            .height = out_h,
            .damage_seq = self.damage_seq,
            .frame_hash = self.frameHash(opts.window),
        };
    }

    fn timeMs(self: *const Compositor) u32 {
        return @truncate(@as(u64, @intCast(@max(0, self.nowMs()))));
    }

    fn onPhysical(ctx: ?*anyopaque, ie: evdev.InputEvent) void {
        const self: *Compositor = @ptrCast(@alignCast(ctx.?));
        self.router.physicalInput();
        self.releaseAgentButtons();
        if (ie.type == evdev.EV_KEY and ie.code == router_mod.Key.esc and ie.value == 1) self.setAnnotations(&.{});
    }

    fn agentAdmitted(self: *Compositor) bool {
        return self.router.admitAgent() and self.nc.wl.seat.route(.virtual) == .focus;
    }

    pub fn releaseAgentButtons(self: *Compositor) void {
        const n = self.agent_held_buttons_len;
        if (n == 0) return;
        const held = self.agent_held_buttons;
        self.agent_held_buttons_len = 0;
        const t = self.timeMs();
        for (held[0..n]) |btn| {
            self.handlePointerButton(t, btn, false);
        }
    }

    fn trackAgentButton(self: *Compositor, button: u32, pressed: bool) void {
        if (pressed) {
            for (self.agent_held_buttons[0..self.agent_held_buttons_len]) |b| {
                if (b == button) return;
            }
            if (self.agent_held_buttons_len < self.agent_held_buttons.len) {
                self.agent_held_buttons[self.agent_held_buttons_len] = button;
                self.agent_held_buttons_len += 1;
            }
        } else {
            var i: usize = 0;
            while (i < self.agent_held_buttons_len) : (i += 1) {
                if (self.agent_held_buttons[i] == button) {
                    self.agent_held_buttons_len -= 1;
                    self.agent_held_buttons[i] = self.agent_held_buttons[self.agent_held_buttons_len];
                    return;
                }
            }
        }
    }

    pub fn armAgentSeat(self: *Compositor, token: []const u8) ?[]const u8 {
        if (self.seat_cap.refusal(self.mode, sys.getenv("SEGEL_BIOGATE_PUBKEY"), token, sao_mod.boottimeNs())) |why| return why;
        self.router.setAgentSeat(true);
        return null;
    }

    pub fn disarmAgentSeat(self: *Compositor) void {
        self.releaseAgentButtons();
        self.router.setAgentSeat(false);
    }

    pub fn agentKey(self: *Compositor, mods: u8, keycode: u32) bool {
        if (!self.agentAdmitted() or self.nc.wl.keyboardClient() == null) return false;
        self.sendSyntheticKey(mods, keycode);
        return true;
    }

    pub fn agentPointer(self: *Compositor, x: f32, y: f32) bool {
        if (!self.agentAdmitted()) return false;
        self.showCursor();
        self.moveCursor(x, y, self.timeMs());
        return true;
    }

    pub fn agentClick(self: *Compositor, button: u32) bool {
        if (!self.agentAdmitted()) return false;
        const t = self.timeMs();
        self.handlePointerButton(t, button, true);
        self.handlePointerButton(t +% 1, button, false);
        self.trackAgentButton(button, false);
        return true;
    }

    pub fn agentButton(self: *Compositor, button: u32, pressed: bool) bool {
        if (!self.agentAdmitted()) return false;
        self.trackAgentButton(button, pressed);
        self.handlePointerButton(self.timeMs(), button, pressed);
        return true;
    }

    pub fn agentScroll(self: *Compositor, dx: f64, dy: f64) bool {
        if (!self.agentAdmitted()) return false;
        if (!std.math.isFinite(dx) or !std.math.isFinite(dy)) return false;
        if (self.nc.wl.pointerClient()) |ci| {
            self.nc.wl.sendPointerAxisBundle(ci, self.timeMs(), @intFromEnum(evdev.ScrollSource.wheel), false, @floatCast(dx), @floatCast(dy), 0, 0);
        }
        return true;
    }

    fn onInput(ctx: *anyopaque, events: []const evdev.EmittedEvent) void {
        const self: *Compositor = @ptrCast(@alignCast(ctx));
        self.syncSaoFocus();
        const route = self.nc.wl.seat.route(.evdev);
        if (route == .focus) {
            for (events) |ev| switch (ev) {
                .pointer_motion => |m| self.noteCursorMotion(m.dx, m.dy),
                .pointer_button => self.showCursor(),
                else => {},
            };
            return self.nc.routeInputEvents(events);
        }
        if (route == .sao) {
            const now = nc_mod.monoMs();
            for (events) |ev| switch (ev) {
                .key => |k| if (k.pressed) {
                    const changed = switch (k.evdev_code) {
                        1 => self.nc.sao.handlePhysicalKey(.escape, now),
                        15 => self.nc.sao.handlePhysicalKey(.tab_password, now),
                        else => self.nc.sao.handlePhysicalKey(.other, now),
                    };
                    if (changed) {
                        self.syncSaoFocus();
                        self.scheduleAllOutputs();
                    }
                },
                .lid => |l| self.setLid(l.closed),
                else => {},
            };
            return;
        }
        self.nc.wl.notifyActivity(nc_mod.monoMs());
        const t = self.timeMs();
        for (events) |ev| switch (ev) {
            .key => |k| {
                const forwarded = self.dispatchKeyDecision(k.mods, k.evdev_code, k.pressed, false, t, k.keysym, k.codepoint);
                if (forwarded and self.cursor_hide_on_type and k.pressed and !evdev.isModifierKey(k.evdev_code)) {
                    self.cursor_hidden = true;
                    self.cursor_reveal_dist = 0.0;
                    self.cursor_reveal_min = 1.5;
                    if (self.cursor_drawn != null) self.scheduleDamaged();
                }
            },
            .pointer_motion => |m| self.pointerMotion(m.dx, m.dy, t),
            .pointer_button => |b| {
                self.cancelScrollMomentum(t);
                self.handlePointerButton(t, b.button, b.pressed);
            },
            .scroll => |s| {
                if (s.source == .finger) {
                    self.scroll_momentum.feedFinger(s.dx, s.dy, s.natural, self.nowMs());
                } else {
                    self.cancelScrollMomentum(t);
                }
                if (self.nc.wl.pointerClient()) |ci| {
                    self.nc.wl.sendPointerAxisBundle(ci, t, @intFromEnum(s.source), s.natural, s.dx, s.dy, s.v120_x, s.v120_y);
                }
            },
            .scroll_stop => |st| {
                if (st.source == .finger and self.scroll_momentum.startCoast(st.vertical, st.horizontal, self.nowMs())) {
                    self.animating = true;
                    self.scheduleAllOutputs();
                } else if (self.nc.wl.pointerClient()) |ci| {
                    self.nc.wl.sendPointerAxisStopBundle(ci, t, @intFromEnum(st.source), st.vertical, st.horizontal);
                }
            },
            .hold_begin => {
                self.cancelScrollMomentum(t);
                self.nc.gestures.feed(&self.nc.wl, self.nc.wl.pointerClient(), self.ptrSurfaceId(), t, ev);
            },
            .hold_end, .swipe, .pinch, .gesture_end => self.nc.gestures.feed(&self.nc.wl, self.nc.wl.pointerClient(), self.ptrSurfaceId(), t, ev),
            .lid => |l| self.setLid(l.closed),
            .force_click => {},
        };
    }

    fn cancelScrollMomentum(self: *Compositor, time_ms: u32) void {
        if (!self.scroll_momentum.cancel()) return;
        if (self.nc.wl.pointerClient()) |ci| {
            self.nc.wl.sendPointerAxisStopBundle(ci, time_ms, @intFromEnum(evdev.ScrollSource.finger), true, true);
        }
    }

    fn tickScrollMomentum(self: *Compositor, now_ms: i64) bool {
        const tick = self.scroll_momentum.tick(now_ms) orelse return false;
        const ci = self.nc.wl.pointerClient() orelse {
            _ = self.scroll_momentum.cancel();
            return false;
        };
        const t = self.timeMs();
        if (tick.dx != 0 or tick.dy != 0) {
            self.nc.wl.sendPointerAxisBundle(ci, t, @intFromEnum(evdev.ScrollSource.finger), tick.natural, tick.dx, tick.dy, 0, 0);
        }
        if (tick.stop_v or tick.stop_h) {
            self.nc.wl.sendPointerAxisStopBundle(ci, t, @intFromEnum(evdev.ScrollSource.finger), tick.stop_v, tick.stop_h);
        }
        return tick.active;
    }

    fn ptrSurfaceId(self: *const Compositor) u32 {
        const s = self.nc.wl.surface(self.nc.wl.pointer_focus) orelse return 0;
        return s.obj_id;
    }

    fn wlMods(mods: u8) [2]u32 {
        const depressed: u32 =
            (if ((mods & keymap.km_mod_shift) != 0) @as(u32, 1) else 0) |
            (if ((mods & keymap.km_mod_ctrl) != 0) @as(u32, 4) else 0) |
            (if ((mods & keymap.km_mod_alt) != 0) @as(u32, 8) else 0) |
            (if ((mods & keymap.km_mod_super) != 0) @as(u32, 64) else 0);
        const locked: u32 = if ((mods & keymap.km_mod_caps) != 0) 2 else 0;
        return .{ depressed, locked };
    }

    fn recordForwardedKey(self: *Compositor, client: ?wl_server.ClientHandle, win_id: u64, keycode: u32, keysym: u32, pressed: bool) void {
        if (pressed) {
            for (self.forwarded_keys[0..self.forwarded_keys_len]) |*fk| {
                if (fk.keycode == keycode and wl_server.ClientHandle.eql(fk.client, client) and fk.win_id == win_id) {
                    fk.keysym = keysym;
                    return;
                }
            }
            if (self.forwarded_keys_len < self.forwarded_keys.len) {
                self.forwarded_keys[self.forwarded_keys_len] = .{
                    .keycode = keycode,
                    .keysym = keysym,
                    .client = client,
                    .win_id = win_id,
                };
                self.forwarded_keys_len += 1;
            }
        } else {
            var keep: usize = 0;
            for (self.forwarded_keys[0..self.forwarded_keys_len]) |fk| {
                if (fk.keycode != keycode) {
                    self.forwarded_keys[keep] = fk;
                    keep += 1;
                }
            }
            self.forwarded_keys_len = keep;
        }
    }

    fn releaseForwardedKeys(ctx: *anyopaque, old: ?usize) void {
        const self: *Compositor = @ptrCast(@alignCast(ctx));
        const wl = &self.nc.wl;
        const t = self.timeMs();
        for (self.forwarded_keys[0..self.forwarded_keys_len]) |fk| {
            if (wl.client(fk.client) != null) wl.sendKeyboardKey(fk.client.?.idx, t, fk.keycode, false);
            _ = self.nc.sgtg2.forwardInput(fk.win_id, .{
                .kind = @intFromEnum(sgtg2.InputKind.key),
                .mods = 0,
                .state = 0,
                .keysym = fk.keysym,
                .keycode = fk.keycode,
            });
        }
        self.forwarded_keys_len = 0;
        if (wl.mods_depressed != 0) {
            wl.mods_depressed = 0;
            if (old) |ci| wl.sendKeyboardModifiers(ci, 0, 0, wl.mods_locked, 0);
        }
        self.endHolds();
    }

    fn endHolds(self: *Compositor) void {
        while (self.router.drainActiveHold()) |hid| self.events.push(.{ .kind = .hold_end, .id = hid });
    }

    fn syncSaoFocus(self: *Compositor) void {
        self.nc.syncSaoGuards();
        const active = self.nc.wl.seat.sao;
        if (active == self.roder_ungrabbed) return;
        self.roder_ungrabbed = active;
        self.roder.setGrab(!active);
        self.flushClients();
    }

    fn forwardKey(self: *Compositor, mods: u8, keycode: u32, pressed: bool, time_ms: u32, keysym: u32) void {
        const wl = &self.nc.wl;
        const ci = wl.keyboardClient() orelse return;
        const m = wlMods(mods);
        if (m[0] != wl.mods_depressed or m[1] != wl.mods_locked) {
            wl.mods_depressed = m[0];
            wl.mods_locked = m[1];
            wl.sendKeyboardModifiers(ci, m[0], 0, m[1], 0);
        }
        self.recordForwardedKey(wl.clientHandle(ci), self.focused_win_id, keycode, keysym, pressed);
        wl.sendKeyboardKey(ci, time_ms, keycode, pressed);
        _ = self.nc.sgtg2.forwardInput(self.focused_win_id, .{
            .kind = @intFromEnum(sgtg2.InputKind.key),
            .mods = mods,
            .state = if (pressed) 1 else 0,
            .keysym = keysym,
            .keycode = keycode,
        });
    }

    fn dispatchKeyDecision(self: *Compositor, mods: u8, keycode: u32, pressed: bool, is_repeat: bool, time_ms: u32, keysym: u32, codepoint: u32) bool {
        const rmods = mods & (router_mod.Mod.shift | router_mod.Mod.ctrl | router_mod.Mod.alt | router_mod.Mod.super);
        self.nc.wl.syncShortcutsInhibit();
        std.debug.assert(self.router.overlay_grab == self.nc.wl.seat.overlay);
        const decision = if (self.nc.wl.shortcutsInhibited())
            self.router.processInhibited(rmods, keycode, pressed)
        else
            self.router.process(self.getFocusedClass(), rmods, keycode, pressed, is_repeat);
        switch (decision) {
            .forward => {
                self.forwardKey(mods, keycode, pressed, time_ms, keysym);
                return true;
            },
            .swallow => {},
            .vt_switch => |vt| {
                self.endHolds();
                _ = self.nc.seat.switchVt(@intCast(vt));
            },
            .emergency_exit => self.running = false,
            .emergency_reload => self.events.push(.{ .kind = .emergency_reload }),
            .overlay_key => |ok| {
                var ev: Event = .{
                    .kind = .overlay_key,
                    .a = ok.keycode,
                    .b = (@as(u32, ok.mods) << 1) | (if (ok.pressed) @as(u32, 1) else 0),
                    .id = keysym,
                };
                if ((mods & keymap.km_mod_caps) != 0) ev.b |= 1 << 16;
                if (ok.pressed and codepoint >= 0x20 and codepoint != 0x7f) {
                    var buf: [4]u8 = undefined;
                    const n = std.unicode.utf8Encode(@intCast(codepoint), &buf) catch 0;
                    ev.setText(buf[0..n]);
                }
                ev.setExtra(@tagName(self.nc.wl.layout));
                self.events.push(ev);
            },
            .bind_fire => |id| self.events.push(.{ .kind = .bind_fire, .id = id }),
            .hold_start => |id| self.events.push(.{ .kind = .hold_start, .id = id }),
            .hold_end => |id| {
                self.events.push(.{ .kind = .hold_end, .id = id });
                while (self.router.drainHoldRelease(keycode)) |hid| self.events.push(.{ .kind = .hold_end, .id = hid });
            },
            .leader_enter => |nid| self.events.push(.{ .kind = .leader_enter, .id = nid }),
            .leader_fire => |aid| self.events.push(.{ .kind = .leader_fire, .id = aid }),
            .leader_cancel => self.events.push(.{ .kind = .leader_cancel }),
            .remap_send => |rs| self.sendSyntheticKey(rs.mods, rs.keycode),
        }
        return false;
    }

    pub fn sendSyntheticKey(self: *Compositor, mods: u8, keycode: u32) void {
        const wl = &self.nc.wl;
        const ci = wl.keyboardClient() orelse return;
        const m = wlMods(mods);
        const t = self.timeMs();
        wl.sendKeyboardModifiers(ci, m[0], 0, wl.mods_locked, 0);
        wl.sendKeyboardKey(ci, t, keycode, true);
        wl.sendKeyboardKey(ci, t, keycode, false);
        wl.sendKeyboardModifiers(ci, wl.mods_depressed, 0, wl.mods_locked, 0);
    }

    pub fn setClipboard(self: *Compositor, text: []const u8) bool {
        return self.nc.wl.setInternalClipboard(text);
    }

    pub fn clearClipboard(self: *Compositor) void {
        self.nc.wl.clearClipboard();
    }

    pub fn takeClipEvent(self: *Compositor) @import("../native/wl_server.zig").ClipEvent {
        return self.nc.wl.takeClipEvent();
    }

    pub fn setOverlayGrab(self: *Compositor, on: bool) void {
        self.nc.wl.setOverlay(on);
        self.router.overlay_grab = self.nc.wl.seat.overlay;
    }

    pub fn setOverlayPointerGrab(self: *Compositor, on: bool) void {
        self.overlay_pointer_grab = on;
        if (!on) self.updatePointerFocus(self.timeMs());
    }

    fn injectedPhysical(self: *Compositor, etype: u16, code: u32, pressed: bool) void {
        onPhysical(@ptrCast(self), .{ .type = etype, .code = @truncate(code), .value = @intFromBool(pressed) });
    }

    pub fn injectKey(self: *Compositor, mods: u8, keycode: u32, pressed: bool) void {
        self.injectedPhysical(evdev.EV_KEY, keycode, pressed);
        _ = self.dispatchKeyDecision(mods, keycode, pressed, false, self.timeMs(), 0, 0);
    }

    pub fn injectEvdevEvents(self: *Compositor, kind: evdev.DeviceKind, events: []const evdev.InputEvent) ?usize {
        if (self.mode != .headless and self.mode != .sim) return null;
        const n = self.nc.injectEvdevEvents(kind, events);
        self.flushClients();
        return n;
    }

    pub fn tickInputDeadlines(self: *Compositor, now_ms: i64) ?usize {
        if (self.mode != .headless and self.mode != .sim) return null;
        const n = self.nc.tickInputDeadlines(now_ms);
        self.flushClients();
        return n;
    }

    pub fn dumpInputTrace(self: *const Compositor, path: []const u8) !usize {
        return self.nc.dumpInputTrace(path);
    }

    pub fn replayInputTrace(self: *Compositor, path: []const u8) !usize {
        if (self.mode != .headless and self.mode != .sim) return error.NotHeadless;
        const n = try self.nc.replayInputTrace(path);
        self.flushClients();
        return n;
    }

    fn showCursor(self: *Compositor) void {
        self.cursor_last_move_ms = self.nowMs();
        self.cursor_hidden = false;
        self.cursor_reveal_dist = 0.0;
    }

    fn noteCursorMotion(self: *Compositor, dx: f32, dy: f32) void {
        if (self.cursor_hidden) {
            self.cursor_reveal_dist += @sqrt(dx * dx + dy * dy);
            if (self.cursor_reveal_dist > 0 and self.cursor_reveal_dist >= self.cursor_reveal_min) self.showCursor();
        } else {
            self.cursor_last_move_ms = self.nowMs();
        }
    }

    fn moveCursor(self: *Compositor, x: f32, y: f32, time_ms: u32) void {
        self.noteCursorMotion(x - self.nc.cursor_x, y - self.nc.cursor_y);
        self.nc.cursor_x = std.math.clamp(x, 0, @as(f32, @floatFromInt(self.logicalW())));
        self.nc.cursor_y = std.math.clamp(y, 0, @as(f32, @floatFromInt(self.logicalH())));
        if (self.overlay_pointer_grab) {
            self.events.push(.{
                .kind = .overlay_pointer,
                .id = 0,
                .a = @intFromFloat(@round(self.nc.cursor_x)),
                .b = @intFromFloat(@round(self.nc.cursor_y)),
            });
        } else {
            self.updatePointerFocus(time_ms);
        }
        if (!rectEql(self.cursorBox(self.scale), self.cursor_drawn)) self.scheduleDamaged();
    }

    /// Surface-local point of logical (X, Y) over window W placed at PW: the
    /// slot shows the window's xdg geometry (wl_server.WindowView), so its
    /// top-left is the geometry's origin, not the surface's (Chrome's and
    /// GTK's shadow lies outside it). Without this a windowed Chrome got
    /// every click up to 10 px up and left of the pixel under the pointer.
    fn surfacePoint(self: *Compositor, w: *const Window, pw: scene_mod.PlacedWindow, x: f32, y: f32) [2]f32 {
        const dx = x - @as(f32, @floatFromInt(pw.x));
        const dy = y - @as(f32, @floatFromInt(pw.y));
        const v = self.windowView(w) orelse return .{ dx, dy };
        return v.toSurface(dx, dy, @floatFromInt(pw.w), @floatFromInt(pw.h));
    }

    fn layoutPoint(self: *Compositor, w: *const Window, pw: scene_mod.PlacedWindow, sx: f32, sy: f32) [2]f32 {
        const ox: f32 = @floatFromInt(pw.x);
        const oy: f32 = @floatFromInt(pw.y);
        const v = self.windowView(w) orelse return .{ ox + sx, oy + sy };
        const d = v.fromSurface(sx, sy, @floatFromInt(pw.w), @floatFromInt(pw.h));
        return .{ ox + d[0], oy + d[1] };
    }

    fn windowView(self: *Compositor, w: *const Window) ?wl_server.WindowView {
        if (self.nc.sgtg2.hasReadySurface(w.id)) return null;
        const tl = self.toplevelOf(w) orelse return null;
        if (tl.surface_idx >= self.nc.wl.surfaces.len) return null;
        const s = &self.nc.wl.surfaces[tl.surface_idx];
        return wl_server.windowView(s.current, s.buf_w, s.buf_h);
    }

    fn updatePointerFocus(self: *Compositor, time_ms: u32) void {
        const wl = &self.nc.wl;
        const x = self.nc.cursor_x;
        const y = self.nc.cursor_y;
        var over: ?wl_server.SurfaceHandle = null;
        var win: u64 = 0;
        var sx: f32 = 0;
        var sy: f32 = 0;
        var ox: f32 = 0;
        var oy: f32 = 0;
        if (!wl.dndActive() and self.ptr_buttons != 0 and self.ptr_win == 0 and self.layerOf(wl.pointer_focus) != null) {
            over = wl.pointer_focus;
            ox = self.ptr_ox;
            oy = self.ptr_oy;
            sx = x - ox;
            sy = y - oy;
        }
        if (!wl.dndActive() and self.ptr_buttons != 0 and wl.pointerClient() != null and self.ptr_win != 0) {
            if (self.getWindowById(self.ptr_win)) |w| if (w.mapped) {
                if (self.scene.placed(w.id)) |pw| {
                    const f = self.surfaceFrame(w, pw);
                    over = wl.pointer_focus;
                    win = w.id;
                    ox = self.ptr_ox;
                    oy = self.ptr_oy;
                    sx = (x - ox) / f[2];
                    sy = (y - oy) / f[3];
                }
            };
        }
        if (over == null) {
            if (self.surfaceAt(x, y)) |h| {
                over = h.surface;
                win = h.win;
                ox = h.ox;
                oy = h.oy;
                sx = (x - ox) / h.kx;
                sy = (y - oy) / h.ky;
            }
        }
        self.ptr_ox = ox;
        self.ptr_oy = oy;
        if (wl.dndActive()) {
            self.ptr_win = win;
            wl.dndMotion(over, time_ms, sx, sy);
            return;
        }
        if (!wl_server.SurfaceHandle.eql(over, wl.pointer_focus)) {
            self.ptr_win = win;
            wl.movePointerFocus(over, sx, sy);
        } else if (wl.pointerClient()) |ci| {
            wl.sendPointerMotion(ci, time_ms, sx, sy);
        }
        self.syncConstraint();
    }

    fn pointerMotion(self: *Compositor, dx_in: f32, dy_in: f32, time_ms: u32) void {
        const wl = &self.nc.wl;
        if (wl.pointerClient()) |ci| wl.sendRelativeMotion(ci, @as(u64, time_ms) * 1000, dx_in, dy_in, dx_in, dy_in);
        var dx: f64 = dx_in;
        var dy: f64 = dy_in;
        if (wl.activeConstraint()) |idx| {
            const pc = &wl.constraints[idx];
            if (pc.kind == .lock) {
                dx = 0;
                dy = 0;
            } else if (self.scene.placed(self.ptr_win)) |pw| if (self.getWindowById(self.ptr_win)) |w| {
                const s = self.surfacePoint(w, pw, self.nc.cursor_x, self.nc.cursor_y);
                const sx: f64 = s[0];
                const sy: f64 = s[1];
                const region = pc.effectiveRegion(pw.w, pw.h);
                if (wl_server.regionConfine(&region, sx, sy, sx + dx, sy + dy)) |p| {
                    const l = self.layoutPoint(w, pw, @floatCast(p[0]), @floatCast(p[1]));
                    dx = @as(f64, l[0]) - @as(f64, self.nc.cursor_x);
                    dy = @as(f64, l[1]) - @as(f64, self.nc.cursor_y);
                }
            };
        }
        self.moveCursor(@floatCast(@as(f64, self.nc.cursor_x) + dx), @floatCast(@as(f64, self.nc.cursor_y) + dy), time_ms);
    }

    fn syncConstraint(self: *Compositor) void {
        const wl = &self.nc.wl;
        var want: ?u16 = null;
        if (wl.pointerClient() != null) if (wl.constraintFor(wl.pointer_focus.?.idx)) |idx| {
            const pc = &wl.constraints[idx];
            const pw_opt = self.scene.placed(self.ptr_win);
            const w_opt = self.getWindowById(self.ptr_win);
            const inside = !pc.has_region or if (pw_opt != null and w_opt != null) blk: {
                const s = self.surfacePoint(w_opt.?, pw_opt.?, self.nc.cursor_x, self.nc.cursor_y);
                break :blk wl_server.regionBoxAt(&pc.region, @intFromFloat(@floor(s[0])), @intFromFloat(@floor(s[1]))) != null;
            } else false;
            if (pc.active or inside) want = idx;
        };
        const old = wl.activeConstraint();
        if (want == old) return;
        if (old) |o| {
            const pc = &wl.constraints[o];
            if (pc.kind == .lock and pc.hint_set) {
                if (self.windowOfSurface(pc.surface_idx)) |w| if (self.scene.placed(w.id)) |pw| {
                    self.nc.cursor_x, self.nc.cursor_y = self.layoutPoint(w, pw, pc.hint_x, pc.hint_y);
                };
            }
            wl.setConstraintActive(o, false);
        }
        if (want) |w| wl.setConstraintActive(w, true);
    }

    fn windowOfClientSurface(self: *Compositor, ci: usize, sid: u32) ?*Window {
        const si = self.nc.wl.surfaceIdxFor(ci, sid) orelse return null;
        return self.windowOfSurface(si);
    }

    fn applyClientRequests(self: *Compositor) void {
        const wl = &self.nc.wl;
        if (wl.takeActivation()) |act| {
            if (self.windowOfClientSurface(act.client_idx, act.surface_obj_id)) |w|
                self.events.push(.{ .kind = .window_urgent, .id = w.id, .a = if (act.focus) 1 else 0 });
        }
        while (wl.takeBell()) |b| {
            const w = self.windowOfClientSurface(b.client_idx, b.surface_obj_id) orelse continue;
            if (w.id != self.focused_win_id) self.events.push(.{ .kind = .window_urgent, .id = w.id, .a = 0 });
        }
        while (wl.takeFtlRequest()) |r| {
            if (wl.toplevel(r.tl) == null) continue;
            const w = for (&self.windows) |*w| {
                if (w.used and wl_server.ToplevelHandle.eql(w.tl, r.tl)) break w;
            } else continue;
            switch (r.kind) {
                .activate => self.events.push(.{ .kind = .window_urgent, .id = w.id, .a = 1 }),
                .close => wl.sendToplevelClose(r.tl.idx),
                .fullscreen => self.events.push(.{ .kind = .window_fullscreen_req, .id = w.id, .a = 1 }),
                .unfullscreen => self.events.push(.{ .kind = .window_fullscreen_req, .id = w.id, .a = 0 }),
            }
        }
        for (&self.windows) |*w| {
            if (!w.used) continue;
            const tl = self.toplevelOf(w) orelse continue;
            const outs: u8 = if (tl.surface_idx < wl.surfaces.len) wl.surfaces[tl.surface_idx].entered else 0;
            wl.ftlSync(w.tl.?.idx, w.mapped, tl.activated, outs);
        }
        self.syncConstraint();
        wl.syncShortcutsInhibit();
    }

    fn handlePointerButton(self: *Compositor, time_ms: u32, button: u32, pressed: bool) void {
        self.showCursor();
        if (self.overlay_pointer_grab) {
            self.events.push(.{
                .kind = .overlay_pointer,
                .id = (@as(u64, button) << 2) | (if (pressed) @as(u64, 1) else @as(u64, 2)),
                .a = @intFromFloat(@round(self.nc.cursor_x)),
                .b = @intFromFloat(@round(self.nc.cursor_y)),
            });
            self.scheduleAllOutputs();
            return;
        }
        const btn_mouse: u32 = 0x110;
        const bit: u8 = if (button >= btn_mouse and button < btn_mouse + 8) @as(u8, 1) << @intCast(button - btn_mouse) else 0;
        if (!pressed and (self.ui_buttons & bit) != 0) {
            self.ui_buttons &= ~bit;
            return;
        }
        if (!pressed and (self.dismiss_buttons & bit) != 0) {
            self.dismiss_buttons &= ~bit;
            return;
        }
        if (pressed and self.ptr_buttons == 0) if (self.nc.wl.grabbedPopup()) |gi| {
            const gci: usize = self.nc.wl.popups[gi].client_idx;
            self.updatePointerFocus(time_ms);
            const inside = self.nc.wl.pointerClient() == gci and self.ptrOnPopup();
            if (!inside) {
                self.nc.wl.dismissPopups(gci);
                self.scheduleAllOutputs();
                const other = if (self.nc.wl.pointerClient()) |ci| ci != gci else false;
                if (!other) {
                    self.dismiss_buttons |= bit;
                    return;
                }
            }
        };
        if (pressed) {
            const over_ui = self.layerSurfaceAt(self.nc.cursor_x, self.nc.cursor_y, &.{3}) != null;
            if (!over_ui) if (self.scene.ui_tree.hitTest(self.nc.cursor_x, self.nc.cursor_y)) |click_id| {
                self.ui_buttons |= bit;
                self.events.push(.{ .kind = .ui_click, .id = click_id, .a = button });
                return;
            };
            if (self.ptr_buttons == 0) {
                self.updatePointerFocus(time_ms);
                if (self.ptr_win != 0) {
                    self.kb_layer_click = null;
                } else if (self.layerOf(self.nc.wl.pointer_focus)) |lh| {
                    if (self.nc.wl.layer(lh).?.keyboard_interactivity == 2) self.kb_layer_click = lh;
                }
                self.syncKeyboard();
                if (self.ptr_win != 0 and self.ptr_win != self.focused_win_id and !self.ptrOnPopup()) {
                    const wid = self.ptr_win;
                    self.focusWindow(wid);
                    self.events.push(.{ .kind = .window_focus, .id = wid });
                    self.updatePointerFocus(time_ms);
                }
            }
            self.ptr_buttons |= bit;
        } else {
            self.ptr_buttons &= ~bit;
        }
        if (!pressed and self.ptr_buttons == 0 and self.nc.wl.dndActive()) {
            self.nc.wl.dndDrop();
            self.updatePointerFocus(time_ms);
            self.scheduleAllOutputs();
            return;
        }
        if (self.nc.wl.pointerClient()) |ci| {
            self.nc.wl.sendPointerButton(ci, time_ms, button, pressed);
            self.nc.wl.sendPointerFrame(ci);
        }
        if (!pressed and self.ptr_buttons == 0) self.updatePointerFocus(time_ms);
        self.scheduleAllOutputs();
    }

    pub fn injectPointerMotion(self: *Compositor, lx: f64, ly: f64) void {
        self.injectedPhysical(evdev.EV_REL, 0, false);
        self.showCursor();
        self.moveCursor(@floatCast(lx), @floatCast(ly), self.timeMs());
        self.scheduleAllOutputs();
    }

    pub fn injectPointerButton(self: *Compositor, button: u32, pressed: bool) void {
        self.injectedPhysical(evdev.EV_KEY, button, pressed);
        self.handlePointerButton(self.timeMs(), button, pressed);
    }

    pub fn injectTap(self: *Compositor, fingers: u32) ?u32 {
        const button = self.touchpad.tapButton(fingers) orelse return null;
        self.injectedPhysical(evdev.EV_KEY, button, true);
        const t = self.timeMs();
        self.handlePointerButton(t, button, true);
        self.handlePointerButton(t +% 1, button, false);
        return button;
    }

    pub fn injectScroll(self: *Compositor, dy: f64) bool {
        self.injectedPhysical(evdev.EV_ABS, 0, false);
        const ci = self.nc.wl.pointerClient() orelse return true;
        if (dy == 0) {
            self.nc.wl.sendPointerAxisStopBundle(ci, self.timeMs(), @intFromEnum(evdev.ScrollSource.finger), true, false);
        } else {
            self.nc.wl.sendPointerAxisBundle(ci, self.timeMs(), @intFromEnum(evdev.ScrollSource.finger), self.nc.natural_scroll, 0, @floatCast(dy), 0, 0);
        }
        return true;
    }

    pub fn injectGesture(self: *Compositor, kind: GestureKind, phase: GesturePhase, fingers: u32, dx: f64, dy: f64, scale: f64, rotation: f64) bool {
        const g: wl_server.NativeWaylandServer.Gesture = switch (kind) {
            .swipe => .swipe,
            .pinch => .pinch,
            .hold => .hold,
        };
        if (kind == .hold and phase == .update) return false;
        self.injectedPhysical(evdev.EV_ABS, 0, false);
        const ci = self.nc.wl.pointerClient() orelse return true;
        const t = self.timeMs();
        switch (phase) {
            .begin => self.nc.wl.sendGestureBegin(ci, g, t, self.ptrSurfaceId(), fingers),
            .update => self.nc.wl.sendGestureUpdate(ci, g, t, @floatCast(dx), @floatCast(dy), @floatCast(scale), @floatCast(rotation)),
            .end, .cancel => self.nc.wl.sendGestureEnd(ci, g, t, phase == .cancel),
        }
        return true;
    }

    pub fn setLid(self: *Compositor, closed: bool) void {
        if (closed == self.lid_closed) return;
        self.lid_closed = closed;
        for (self.nc.mirrors[1..], 1..) |m, i| {
            if (m.share == null) continue;
            if (closed) {
                self.mirror_fit_scale[i] = self.nc.mirror_scale[i];
                self.nc.mirror_scale[i] = 1.0;
            } else if (self.mirror_fit_scale[i] > 0) {
                self.nc.mirror_scale[i] = self.mirror_fit_scale[i];
            }
        }
        if (self.internal) self.nc.wl.setOutputDark(0, closed);
        self.scheduleAllOutputs();
        self.events.push(.{ .kind = .lid_toggle, .a = if (closed) 1 else 0 });
    }

    fn firstMonitor(self: *Compositor) ?usize {
        for (self.nc.mirrors[1..], 1..) |m, i| {
            if (m.share != null and self.nc.wl.outputActive(i) and self.nc.wl.outputPowerMode(i) != 0) return i;
        }
        return null;
    }

    fn monitorInfo(self: *const Compositor, i: usize) types.OutputInfo {
        const m = &self.nc.mirrors[i];
        return .{
            .name = self.head_names[i][0..self.head_name_len[i]],
            .enabled = self.nc.wl.outputPowerMode(i) != 0,
            .w = @intCast(m.width),
            .h = @intCast(m.height),
            .scale = self.nc.mirror_scale[i],
        };
    }

    pub fn setTouchpad(self: *Compositor, t: touchpad_mod.Config) u32 {
        self.touchpad = t;
        self.nc.tp_cfg = t;
        self.nc.user_speed = t.pointer_speed;
        self.nc.natural_scroll = t.natural_scroll;
        var n: u32 = 0;
        for (self.nc.evdev_mgr.slots) |s| {
            if (s.used and s.dev.kind == .touchpad) n += 1;
        }
        return n;
    }

    pub fn setCursor(self: *Compositor, c: touchpad_mod.CursorConfig) void {
        self.cursor_size_pt = std.math.clamp(c.size, 12.0, 48.0);
        self.cursor_hide_on_type = c.hide_on_type;
        self.cursor_hide_idle_ms = @max(@as(i64, c.hide_idle_ms), 0);
        self.scheduleDamaged();
    }

    fn outputInfo(self: *const Compositor) types.OutputInfo {
        return .{
            .name = self.output_name,
            .enabled = self.nc.wl.outputPowerMode(0) != 0 and !(self.internal and self.lid_closed),
            .internal = self.internal,
            .primary = true,
            .w = self.nc.wl.output_w,
            .h = self.nc.wl.output_h,
            .scale = self.scale,
        };
    }

    pub fn outputInfos(self: *Compositor, buf: *[limits.outputs_max]types.OutputInfo) []types.OutputInfo {
        if (self.nc.out.mode == .none and self.nc.drm.fd < 0 and self.nc.wl.output_w <= 0) return buf[0..0];
        buf[0] = self.outputInfo();
        var n: usize = 1;
        for (self.nc.mirrors[1..], 1..) |m, i| {
            if (m.share == null or !self.nc.wl.outputActive(i) or n == buf.len) continue;
            buf[n] = self.monitorInfo(i);
            n += 1;
        }
        return buf[0..n];
    }

    pub fn primaryOutput(self: *Compositor) ?types.OutputInfo {
        if (self.internal and self.lid_closed) if (self.firstMonitor()) |i| return self.monitorInfo(i);
        return self.outputInfo();
    }

    pub fn cursorPos(self: *const Compositor) ?[2]f64 {
        return .{ self.nc.cursor_x, self.nc.cursor_y };
    }

    pub fn cursorInfos(self: *Compositor, buf: []types.CursorInfo) []types.CursorInfo {
        if (buf.len == 0) return buf[0..0];
        var rbuf: [limits.outputs_max]*nc_mod.OutputRenderer = undefined;
        const outs = self.nc.renderers(&rbuf);
        const n = @min(outs.len, buf.len);
        const box = self.cursorBox(self.scale);
        const w: i32 = if (box) |b| b.w else 0;
        const h: i32 = if (box) |b| b.h else 0;
        for (buf[0..n]) |*ci| ci.* = .{ .enabled = true, .visible = box != null, .hw = false, .w = w, .h = h, .x = self.nc.cursor_x, .y = self.nc.cursor_y };
        return buf[0..n];
    }

    pub fn cursorDetail(self: *const Compositor) types.CursorDetail {
        const active = self.nc.wl.activeCursor(self.nc.wl.pointerClient());
        var det: types.CursorDetail = .{
            .compositor_hidden = self.cursor_hidden,
            .client_hidden = self.nc.wl.cursorHiddenBy(self.nc.wl.pointerClient()),
            .reveal_dist = self.cursor_reveal_dist,
            .ptr_win = self.ptr_win,
        };
        if (self.cursor_drawn) |b| {
            det.drawn = true;
            det.drawn_x = b.x;
            det.drawn_y = b.y;
            det.drawn_w = b.w;
            det.drawn_h = b.h;
        }
        if (self.cursor_hidden) {
            det.mode = "hidden";
        } else switch (active) {
            .hidden => det.mode = "hidden",
            .shape => |s| {
                det.mode = "shape";
                det.shape = s;
            },
            .surface => |cs| {
                det.mode = "surface";
                if (cs.surface_idx < self.nc.wl.surfaces.len) {
                    det.surface_id = self.nc.wl.surfaces[cs.surface_idx].obj_id;
                }
            },
        }
        return det;
    }

    pub fn lockSoftwareCursors(self: *Compositor, lock: bool) void {
        self.sw_cursors_locked = lock;
    }

    pub fn addHeadlessOutput(self: *Compositor, w: u32, h: u32) bool {
        if (self.mode != .headless) return false;
        const lw: f32 = @floatFromInt(@max(1, self.logicalW()));
        const lh: f32 = @floatFromInt(@max(1, self.logicalH()));
        const fit = @min(@as(f32, @floatFromInt(w)) / lw, @as(f32, @floatFromInt(h)) / lh);
        const s = std.math.clamp(@floor(fit * 120.0) / 120.0, 0.5, 4.0);
        var name_buf: [16]u8 = undefined;
        const name = std.fmt.bufPrint(&name_buf, "HEADLESS-{d}", .{self.next_headless}) catch return false;
        const slot = self.nc.addHeadlessOutput(w, h, s, name) orelse return false;
        self.next_headless += 1;
        @memcpy(self.head_names[slot][0..name.len], name);
        self.head_name_len[slot] = name.len;
        self.outputsChanged();
        return true;
    }

    pub fn removeOutput(self: *Compositor, want: i64) bool {
        if (self.mode != .headless) return false;
        var rbuf: [limits.outputs_max]*nc_mod.OutputRenderer = undefined;
        const outs = self.nc.renderers(&rbuf);
        const n: i64 = @intCast(outs.len);
        const i: i64 = if (want < 0) n + want else want;
        if (i <= 0 or i >= n) return false;
        var k: i64 = 0;
        const slot = for (self.nc.mirrors[1..], 1..) |m, s| {
            if (m.share == null or !self.nc.wl.outputActive(s)) continue;
            k += 1;
            if (k == i) break s;
        } else return false;
        if (!self.nc.removeHeadlessOutput(slot)) return false;
        self.head_name_len[slot] = 0;
        self.outputsChanged();
        return true;
    }

    fn outputsChanged(self: *Compositor) void {
        self.scheduleAllOutputs();
        self.events.push(.{ .kind = .output_change });
    }

    pub fn popupState(self: *const Compositor) types.PopupState {
        var n: u32 = 0;
        for (self.nc.wl.popups) |p| {
            if (p.used) n += 1;
        }
        return .{ .mapped = n, .grab = self.nc.wl.grabbedPopup() != null };
    }
};
