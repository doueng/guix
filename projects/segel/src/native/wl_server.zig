const std = @import("std");
const builtin = @import("builtin");
const linux = std.os.linux;
const sys = @import("sys");
const limits = @import("limits");
const sgtg2 = @import("sgtg2");
const wire = @import("wl_wire_malm");
const dnd_core = @import("dnd_core_malm");
const clip = @import("clip_malm");
const evdev = @import("../input/evdev.zig");
const keymap = @import("keymap_malm");
const xkb_text = @import("xkb_text.zig");
const presence = @import("../hal/presence.zig");
const seat_mod = @import("../input/seat.zig");
const event_since = @import("wl_event_since.zig");
const static_int_map = @import("malm_static_int_map");

pub const MAX_CLIENTS = 32;
pub const MAX_OBJECTS = 256;
pub const MAX_SURFACES = 128;
const INERT_SURFACE: u16 = std.math.maxInt(u16);
pub const MAX_TOPLEVELS = 64;
pub const MAX_POPUPS = 32;
pub const MAX_POSITIONERS = 32;
pub const MAX_SUBSURFACES = 64;
pub const MAX_LAYER_SURFACES = 32;
pub const MAX_BUFFERS = 128;
pub const MAX_POOLS = 64;
pub const MAX_DATA_SOURCES = 16;
pub const MAX_DATA_OFFERS = 128;
pub const INTERNAL_CLIPBOARD_SOURCE: u16 = std.math.maxInt(u16) - 1;
const internal_clip_mimes = [_][]const u8{
    "text/plain;charset=utf-8",
    "text/plain",
    "UTF8_STRING",
    "STRING",
    "TEXT",
};
const inert_slot: u16 = std.math.maxInt(u16);

pub const ClipEvent = union(enum) {
    none,
    cleared,
    text: []u8,
};

const ClipWrite = struct {
    fd: i32 = -1,
    data: ?[]u8 = null,
    offset: usize = 0,
};
pub const MAX_DMABUF_PARAMS = 32;
pub const MAX_SCREENCOPY_FRAMES = 16;
pub const MAX_SYNC_TIMELINES = 1024;
pub const MAX_SYNC_SURFACES = MAX_SURFACES;
pub const MAX_PRESENTATION_FEEDBACKS = 64;
pub const MAX_VIRTUAL_KEYBOARDS = 8;
pub const MAX_LOCK_SURFACES = 8;
pub const MAX_IDLE_NOTIFICATIONS = 16;
pub const MAX_IDLE_INHIBITORS = 16;
pub const MAX_ACTIVATION_TOKENS = 16;
pub const MAX_VIRTUAL_INPUT = 128;

pub const ObjKind = enum(u8) {
    none = 0,
    display,
    registry,
    callback,
    compositor,
    subcompositor,
    surface,
    subsurface,
    region,
    shm,
    shm_pool,
    buffer,
    xdg_wm_base,
    xdg_positioner,
    xdg_surface,
    xdg_toplevel,
    xdg_popup,
    seat,
    keyboard,
    pointer,
    output,
    viewporter,
    viewport,
    fractional_scale_manager,
    fractional_scale,
    xdg_decoration_manager,
    xdg_toplevel_decoration,
    layer_shell,
    layer_surface,
    data_device_manager,
    data_source,
    data_device,
    data_offer,
    linux_dmabuf,
    linux_buffer_params,
    dmabuf_feedback,
    screencopy_manager,
    screencopy_frame,
    toplevel_tag_manager,
    syncobj_manager,
    syncobj_timeline,
    syncobj_surface,
    presentation,
    presentation_feedback,
    pointer_gestures,
    gesture_swipe,
    gesture_pinch,
    gesture_hold,
    cursor_shape_manager,
    cursor_shape_device,
    data_control_manager,
    data_control_device,
    data_control_source,
    data_control_offer,
    ext_data_control_manager,
    ext_data_control_device,
    ext_data_control_source,
    ext_data_control_offer,
    primary_selection_manager,
    primary_selection_device,
    primary_selection_source,
    primary_selection_offer,
    virtual_keyboard_manager,
    virtual_keyboard,
    virtual_pointer_manager,
    virtual_pointer,
    session_lock_manager,
    session_lock,
    session_lock_surface,
    idle_notifier,
    idle_notification,
    idle_inhibit_manager,
    idle_inhibitor,
    output_power_manager,
    output_power,
    activation,
    activation_token,
    relative_pointer_manager,
    relative_pointer,
    pointer_constraints,
    locked_pointer,
    confined_pointer,
    shortcuts_inhibit_manager,
    shortcuts_inhibitor,
    system_bell,
    ftl_manager,
    ftl_handle,
    ext_ftl_list,
    ext_ftl_handle,
    xdg_output_manager,
    xdg_output,
};

pub fn eventSince(kind: ObjKind, opcode: u16) u32 {
    const events: []const u8 = switch (kind) {
        .none => return 1,
        .display => &event_since.wl_display,
        .registry => &event_since.wl_registry,
        .callback => &event_since.wl_callback,
        .compositor => &event_since.wl_compositor,
        .subcompositor => &event_since.wl_subcompositor,
        .surface => &event_since.wl_surface,
        .subsurface => &event_since.wl_subsurface,
        .region => &event_since.wl_region,
        .shm => &event_since.wl_shm,
        .shm_pool => &event_since.wl_shm_pool,
        .buffer => &event_since.wl_buffer,
        .xdg_wm_base => &event_since.xdg_wm_base,
        .xdg_positioner => &event_since.xdg_positioner,
        .xdg_surface => &event_since.xdg_surface,
        .xdg_toplevel => &event_since.xdg_toplevel,
        .xdg_popup => &event_since.xdg_popup,
        .seat => &event_since.wl_seat,
        .keyboard => &event_since.wl_keyboard,
        .pointer => &event_since.wl_pointer,
        .output => &event_since.wl_output,
        .viewporter => &event_since.wp_viewporter,
        .viewport => &event_since.wp_viewport,
        .fractional_scale_manager => &event_since.wp_fractional_scale_manager_v1,
        .fractional_scale => &event_since.wp_fractional_scale_v1,
        .xdg_decoration_manager => &event_since.zxdg_decoration_manager_v1,
        .xdg_toplevel_decoration => &event_since.zxdg_toplevel_decoration_v1,
        .layer_shell => &event_since.zwlr_layer_shell_v1,
        .layer_surface => &event_since.zwlr_layer_surface_v1,
        .data_device_manager => &event_since.wl_data_device_manager,
        .data_source => &event_since.wl_data_source,
        .data_device => &event_since.wl_data_device,
        .data_offer => &event_since.wl_data_offer,
        .linux_dmabuf => &event_since.zwp_linux_dmabuf_v1,
        .linux_buffer_params => &event_since.zwp_linux_buffer_params_v1,
        .dmabuf_feedback => &event_since.zwp_linux_dmabuf_feedback_v1,
        .screencopy_manager => &event_since.zwlr_screencopy_manager_v1,
        .screencopy_frame => &event_since.zwlr_screencopy_frame_v1,
        .toplevel_tag_manager => &event_since.xdg_toplevel_tag_manager_v1,
        .syncobj_manager => &event_since.wp_linux_drm_syncobj_manager_v1,
        .syncobj_timeline => &event_since.wp_linux_drm_syncobj_timeline_v1,
        .syncobj_surface => &event_since.wp_linux_drm_syncobj_surface_v1,
        .presentation => &event_since.wp_presentation,
        .presentation_feedback => &event_since.wp_presentation_feedback,
        .pointer_gestures => &event_since.zwp_pointer_gestures_v1,
        .gesture_swipe => &event_since.zwp_pointer_gesture_swipe_v1,
        .gesture_pinch => &event_since.zwp_pointer_gesture_pinch_v1,
        .gesture_hold => &event_since.zwp_pointer_gesture_hold_v1,
        .cursor_shape_manager => &event_since.wp_cursor_shape_manager_v1,
        .cursor_shape_device => &event_since.wp_cursor_shape_device_v1,
        .data_control_manager => &event_since.zwlr_data_control_manager_v1,
        .data_control_device => &event_since.zwlr_data_control_device_v1,
        .data_control_source => &event_since.zwlr_data_control_source_v1,
        .data_control_offer => &event_since.zwlr_data_control_offer_v1,
        .ext_data_control_manager => &event_since.ext_data_control_manager_v1,
        .ext_data_control_device => &event_since.ext_data_control_device_v1,
        .ext_data_control_source => &event_since.ext_data_control_source_v1,
        .ext_data_control_offer => &event_since.ext_data_control_offer_v1,
        .primary_selection_manager => &event_since.zwp_primary_selection_device_manager_v1,
        .primary_selection_device => &event_since.zwp_primary_selection_device_v1,
        .primary_selection_source => &event_since.zwp_primary_selection_source_v1,
        .primary_selection_offer => &event_since.zwp_primary_selection_offer_v1,
        .virtual_keyboard_manager => &event_since.zwp_virtual_keyboard_manager_v1,
        .virtual_keyboard => &event_since.zwp_virtual_keyboard_v1,
        .virtual_pointer_manager => &event_since.zwlr_virtual_pointer_manager_v1,
        .virtual_pointer => &event_since.zwlr_virtual_pointer_v1,
        .session_lock_manager => &event_since.ext_session_lock_manager_v1,
        .session_lock => &event_since.ext_session_lock_v1,
        .session_lock_surface => &event_since.ext_session_lock_surface_v1,
        .idle_notifier => &event_since.ext_idle_notifier_v1,
        .idle_notification => &event_since.ext_idle_notification_v1,
        .idle_inhibit_manager => &event_since.zwp_idle_inhibit_manager_v1,
        .idle_inhibitor => &event_since.zwp_idle_inhibitor_v1,
        .output_power_manager => &event_since.zwlr_output_power_manager_v1,
        .output_power => &event_since.zwlr_output_power_v1,
        .activation => &event_since.xdg_activation_v1,
        .activation_token => &event_since.xdg_activation_token_v1,
        .relative_pointer_manager => &event_since.zwp_relative_pointer_manager_v1,
        .relative_pointer => &event_since.zwp_relative_pointer_v1,
        .pointer_constraints => &event_since.zwp_pointer_constraints_v1,
        .locked_pointer => &event_since.zwp_locked_pointer_v1,
        .confined_pointer => &event_since.zwp_confined_pointer_v1,
        .shortcuts_inhibit_manager => &event_since.zwp_keyboard_shortcuts_inhibit_manager_v1,
        .shortcuts_inhibitor => &event_since.zwp_keyboard_shortcuts_inhibitor_v1,
        .system_bell => &event_since.xdg_system_bell_v1,
        .ftl_manager => &event_since.zwlr_foreign_toplevel_manager_v1,
        .ftl_handle => &event_since.zwlr_foreign_toplevel_handle_v1,
        .ext_ftl_list => &event_since.ext_foreign_toplevel_list_v1,
        .ext_ftl_handle => &event_since.ext_foreign_toplevel_handle_v1,
        .xdg_output_manager => &event_since.zxdg_output_manager_v1,
        .xdg_output => &event_since.zxdg_output_v1,
    };
    return if (opcode < events.len) events[opcode] else std.math.maxInt(u32);
}

const dmabuf_formats = [_]u32{ 0x34325258, 0x34325241, 0x3231564E };

pub const FormatModifier = struct { format: u32, modifier: u64 };

pub const ScanoutFormats = struct {
    entries: [32]FormatModifier = undefined,
    len: usize = 0,
    device: u64 = 0,
};

pub const ScanoutHook = struct {
    ctx: *anyopaque = undefined,
    func: ?*const fn (ctx: *anyopaque, serial: u64) bool = null,

    fn onPlane(self: ScanoutHook, serial: u64) bool {
        const f = self.func orelse return false;
        return serial != 0 and f(self.ctx, serial);
    }
};

const Retired = struct {
    serial: u64 = 0,
    client_idx: u16 = 0,
    buffer: u32 = 0,
    point: ?SyncPoint = null,
};

pub const ObjEntry = struct {
    used: bool = false,
    id: u32 = 0,
    kind: ObjKind = .none,
    version: u32 = 1,
    slot_idx: u16 = 0,
    surface_gen: u48 = 0,
};

pub const ShmPool = struct {
    used: bool = false,
    client_idx: u16 = 0,
    fd: i32 = -1,
    size: usize = 0,
    mapped: ?[]align(std.heap.page_size_min) u8 = null,
    /// wl_shm_pool.destroy came while buffers made from it lived: the pool
    /// stays mapped for them (as the protocol says) until the last one goes.
    orphaned: bool = false,

    pub fn view(self: *ShmPool) ?[]const u8 {
        if (self.fd < 0 or self.size == 0) return null;
        if (self.mapped) |m| {
            if (m.len == self.size) return m;
            _ = linux.munmap(m.ptr, m.len);
            self.mapped = null;
        }
        const end = linux.lseek(self.fd, 0, linux.SEEK.END);
        if (linux.errno(end) != .SUCCESS or end < self.size) return null;
        const rc = linux.mmap(null, self.size, .{ .READ = true }, .{ .TYPE = .SHARED }, self.fd, 0);
        if (linux.errno(rc) != .SUCCESS) return null;
        const p: [*]align(std.heap.page_size_min) u8 = @ptrFromInt(rc);
        self.mapped = p[0..self.size];
        return self.mapped.?;
    }

    pub fn deinit(self: *ShmPool) void {
        if (self.mapped) |m| _ = linux.munmap(m.ptr, m.len);
        if (self.fd >= 0) _ = linux.close(self.fd);
        self.* = .{};
    }
};

pub const BufferKind = enum(u8) {
    shm = 0,
    dmabuf = 1,
};

pub const DmabufPlane = struct {
    fd: i32 = -1,
    offset: u32 = 0,
    stride: u32 = 0,
    modifier: u64 = 0,
};

pub const DmabufParams = struct {
    used: bool = false,
    client_idx: u16 = 0,
    plane_count: u8 = 0,
    planes: [4]DmabufPlane = @splat(.{}),

    pub fn deinit(self: *DmabufParams) void {
        for (&self.planes) |*p| {
            if (p.fd >= 0) _ = linux.close(p.fd);
        }
        self.* = .{};
    }
};

pub const Buffer = struct {
    used: bool = false,
    client_idx: u16 = 0,
    obj_id: u32 = 0,
    kind: BufferKind = .shm,
    pool_idx: u16 = 0,
    offset: u32 = 0,
    width: i32 = 0,
    height: i32 = 0,
    stride: i32 = 0,
    format: u32 = 0,
    dmabuf_planes: [4]DmabufPlane = @splat(.{}),
    dmabuf_plane_count: u8 = 0,
    serial: u64 = 0,

    pub fn deinit(self: *Buffer) void {
        if (self.kind == .dmabuf) {
            for (&self.dmabuf_planes) |*p| {
                if (p.fd >= 0) _ = linux.close(p.fd);
            }
        }
        self.* = .{};
    }
};

pub const CommittedBuffer = union(enum) {
    none,
    shm: struct { pixels: []const u8, format: u32, width: i32, height: i32, stride: i32 },
    dmabuf: *const Buffer,
};

pub const CommitHook = struct {
    ctx: ?*anyopaque = null,
    func: ?*const fn (ctx: ?*anyopaque, surface_idx: u16, buf: CommittedBuffer) void = null,

    fn call(self: CommitHook, surface_idx: u16, buf: CommittedBuffer) void {
        if (self.func) |f| f(self.ctx, surface_idx, buf);
    }
};

pub const ReleaseHook = struct {
    ctx: *anyopaque = undefined,
    func: ?*const fn (ctx: *anyopaque, ci: ?usize) void = null,

    fn call(self: ReleaseHook, ci: ?usize) void {
        if (self.func) |f| f(self.ctx, ci);
    }
};

pub const PopupBoundsHook = struct {
    ctx: ?*anyopaque = null,
    func: ?*const fn (ctx: ?*anyopaque, root_surface_idx: u16) ?PopupBox = null,

    fn call(self: PopupBoundsHook, root_surface_idx: u16) ?PopupBox {
        const f = self.func orelse return null;
        return f(self.ctx, root_surface_idx);
    }
};

pub const PopupBox = struct { x: i32 = 0, y: i32 = 0, w: i32 = 0, h: i32 = 0 };

fn edgeLeft(e: u32) bool {
    return e == 3 or e == 5 or e == 6;
}
fn edgeRight(e: u32) bool {
    return e == 4 or e == 7 or e == 8;
}
fn edgeTop(e: u32) bool {
    return e == 1 or e == 5 or e == 7;
}
fn edgeBottom(e: u32) bool {
    return e == 2 or e == 6 or e == 8;
}
fn flipEdgeX(e: u32) u32 {
    return switch (e) {
        3 => 4,
        4 => 3,
        5 => 7,
        7 => 5,
        6 => 8,
        8 => 6,
        else => e,
    };
}
fn flipEdgeY(e: u32) u32 {
    return switch (e) {
        1 => 2,
        2 => 1,
        5 => 6,
        6 => 5,
        7 => 8,
        8 => 7,
        else => e,
    };
}

fn positionerBox(ps: XdgPositioner) PopupBox {
    const w = @max(ps.width, 1);
    const h = @max(ps.height, 1);
    const ax = if (edgeLeft(ps.anchor)) ps.anchor_x else if (edgeRight(ps.anchor)) ps.anchor_x + ps.anchor_w else ps.anchor_x + @divTrunc(ps.anchor_w, 2);
    const ay = if (edgeTop(ps.anchor)) ps.anchor_y else if (edgeBottom(ps.anchor)) ps.anchor_y + ps.anchor_h else ps.anchor_y + @divTrunc(ps.anchor_h, 2);
    const x = if (edgeLeft(ps.gravity)) ax - w else if (edgeRight(ps.gravity)) ax else ax - @divTrunc(w, 2);
    const y = if (edgeTop(ps.gravity)) ay - h else if (edgeBottom(ps.gravity)) ay else ay - @divTrunc(h, 2);
    return .{ .x = x + ps.offset_x, .y = y + ps.offset_y, .w = w, .h = h };
}

pub fn placePopup(ps: XdgPositioner, bounds: ?PopupBox) PopupBox {
    var b = positionerBox(ps);
    const o = bounds orelse return b;
    if (o.w <= 0 or o.h <= 0) return b;
    const slide_x = ps.constraint_adjustment & 1 != 0;
    const slide_y = ps.constraint_adjustment & 2 != 0;
    const flip_x = ps.constraint_adjustment & 4 != 0;
    const flip_y = ps.constraint_adjustment & 8 != 0;
    const resize_x = ps.constraint_adjustment & 16 != 0;
    const resize_y = ps.constraint_adjustment & 32 != 0;
    if (b.x < o.x or b.x + b.w > o.x + o.w) {
        if (flip_x) {
            var f = ps;
            f.anchor = flipEdgeX(ps.anchor);
            f.gravity = flipEdgeX(ps.gravity);
            const fb = positionerBox(f);
            if (fb.x >= o.x and fb.x + fb.w <= o.x + o.w) b.x = fb.x;
        }
        if (slide_x and (b.x < o.x or b.x + b.w > o.x + o.w)) {
            if (b.x + b.w > o.x + o.w) b.x = o.x + o.w - b.w;
            if (b.x < o.x) b.x = o.x;
        }
        if (resize_x and (b.x < o.x or b.x + b.w > o.x + o.w)) {
            const x0 = @max(b.x, o.x);
            const x1 = @min(b.x + b.w, o.x + o.w);
            if (x1 > x0) {
                b.x = x0;
                b.w = x1 - x0;
            }
        }
    }
    if (b.y < o.y or b.y + b.h > o.y + o.h) {
        if (flip_y) {
            var f = ps;
            f.anchor = flipEdgeY(ps.anchor);
            f.gravity = flipEdgeY(ps.gravity);
            const fb = positionerBox(f);
            if (fb.y >= o.y and fb.y + fb.h <= o.y + o.h) b.y = fb.y;
        }
        if (slide_y and (b.y < o.y or b.y + b.h > o.y + o.h)) {
            if (b.y + b.h > o.y + o.h) b.y = o.y + o.h - b.h;
            if (b.y < o.y) b.y = o.y;
        }
        if (resize_y and (b.y < o.y or b.y + b.h > o.y + o.h)) {
            const y0 = @max(b.y, o.y);
            const y1 = @min(b.y + b.h, o.y + o.h);
            if (y1 > y0) {
                b.y = y0;
                b.h = y1 - y0;
            }
        }
    }
    return b;
}

pub const TreeSurface = struct {
    surface_idx: u16,
    x: i32,
    y: i32,
    w: i32,
    h: i32,
    popup: bool,
    popup_idx: u16 = 0,
    below: bool = false,
    uv: [4]f32 = .{ 0, 0, 1, 1 },
};

pub const SurfaceState = struct {
    buffer_obj_id: u32 = 0,
    attached: bool = false,
    frame_cb_id: u32 = 0,
    damage: clip.Box = .{},
    has_damage: bool = false,
    viewport_src: [4]i32 = .{ -256, -256, -256, -256 },
    viewport_dst_w: i32 = -1,
    viewport_dst_h: i32 = -1,
    window_geom: clip.Box = .{},
    has_window_geom: bool = false,
    buffer_scale: i32 = 1,
    min_size: [2]i32 = .{ 0, 0 },
    max_size: [2]i32 = .{ 0, 0 },
    acked_serial: u32 = 0,
};

pub const WindowView = struct {
    x: f32,
    y: f32,
    w: f32,
    h: f32,
    sw: f32,
    sh: f32,
    u0: f32 = 0,
    v0: f32 = 0,
    du: f32 = 1,
    dv: f32 = 1,

    pub fn uv(self: WindowView) [4]f32 {
        return .{
            self.u0 + self.x / self.sw * self.du,
            self.v0 + self.y / self.sh * self.dv,
            self.u0 + (self.x + self.w) / self.sw * self.du,
            self.v0 + (self.y + self.h) / self.sh * self.dv,
        };
    }

    pub fn toSurface(self: WindowView, dx: f32, dy: f32, slot_w: f32, slot_h: f32) [2]f32 {
        const kx = if (slot_w > 0) self.w / slot_w else 1;
        const ky = if (slot_h > 0) self.h / slot_h else 1;
        return .{ self.x + dx * kx, self.y + dy * ky };
    }

    pub fn fromSurface(self: WindowView, sx: f32, sy: f32, slot_w: f32, slot_h: f32) [2]f32 {
        const kx = if (self.w > 0 and slot_w > 0) slot_w / self.w else 1;
        const ky = if (self.h > 0 and slot_h > 0) slot_h / self.h else 1;
        return .{ (sx - self.x) * kx, (sy - self.y) * ky };
    }
};

pub fn surfaceView(st: SurfaceState, buf_w: i32, buf_h: i32) ?WindowView {
    if (buf_w <= 0 or buf_h <= 0) return null;
    const bs: f32 = @floatFromInt(@max(st.buffer_scale, 1));
    const lw = @as(f32, @floatFromInt(buf_w)) / bs;
    const lh = @as(f32, @floatFromInt(buf_h)) / bs;
    const has_src = st.viewport_src[2] > 0 and st.viewport_src[3] > 0 and st.viewport_src[0] >= 0 and st.viewport_src[1] >= 0;
    const src_x: f32 = if (has_src) @as(f32, @floatFromInt(st.viewport_src[0])) / 256.0 else 0;
    const src_y: f32 = if (has_src) @as(f32, @floatFromInt(st.viewport_src[1])) / 256.0 else 0;
    const src_w: f32 = if (has_src) @min(@as(f32, @floatFromInt(st.viewport_src[2])) / 256.0, lw - src_x) else lw;
    const src_h: f32 = if (has_src) @min(@as(f32, @floatFromInt(st.viewport_src[3])) / 256.0, lh - src_y) else lh;
    if (src_w <= 0 or src_h <= 0) return null;
    const sw: f32 = if (st.viewport_dst_w > 0) @floatFromInt(st.viewport_dst_w) else src_w;
    const sh: f32 = if (st.viewport_dst_h > 0) @floatFromInt(st.viewport_dst_h) else src_h;
    return .{ .x = 0, .y = 0, .w = sw, .h = sh, .sw = sw, .sh = sh, .u0 = src_x / lw, .v0 = src_y / lh, .du = src_w / lw, .dv = src_h / lh };
}

pub fn windowView(st: SurfaceState, buf_w: i32, buf_h: i32) ?WindowView {
    const full = surfaceView(st, buf_w, buf_h) orelse return null;
    if (!st.has_window_geom or st.window_geom.w <= 0 or st.window_geom.h <= 0) return full;
    const sw = full.sw;
    const sh = full.sh;
    const x0 = std.math.clamp(@as(f32, @floatFromInt(st.window_geom.x)), 0, sw);
    const y0 = std.math.clamp(@as(f32, @floatFromInt(st.window_geom.y)), 0, sh);
    const x1 = std.math.clamp(@as(f32, @floatFromInt(st.window_geom.x + st.window_geom.w)), 0, sw);
    const y1 = std.math.clamp(@as(f32, @floatFromInt(st.window_geom.y + st.window_geom.h)), 0, sh);
    if (x1 - x0 < 1 or y1 - y0 < 1) return full;
    return .{ .x = x0, .y = y0, .w = x1 - x0, .h = y1 - y0, .sw = sw, .sh = sh, .u0 = full.u0, .v0 = full.v0, .du = full.du, .dv = full.dv };
}

pub fn Handle(comptime tag: @EnumLiteral()) type {
    return packed struct(u64) {
        idx: u16,
        gen: u48,

        pub const kind = tag;

        pub fn bits(h: ?@This()) u64 {
            return if (h) |v| @bitCast(v) else 0;
        }

        pub fn eql(a: ?@This(), b: ?@This()) bool {
            return bits(a) == bits(b);
        }
    };
}
pub const ClientHandle = Handle(.client);
pub const SurfaceHandle = Handle(.surface);
pub const LayerHandle = Handle(.layer);
pub const ToplevelHandle = Handle(.toplevel);

pub const Surface = struct {
    used: bool = false,
    gen: u48 = 0,
    client_idx: u16 = 0,
    obj_id: u32 = 0,
    pending: SurfaceState = .{},
    current: SurfaceState = .{},
    held_buffer: u32 = 0,
    held_serial: u64 = 0,
    held_buffer_slot: ?u16 = null,
    buf_w: i32 = 0,
    buf_h: i32 = 0,
    commit_count: u64 = 0,
    entered_output: bool = false,
    entered: u8 = 0,
    out_mask: u8 = 0,
    held_frame_cb: u32 = 0,
};

pub const Subsurface = struct {
    used: bool = false,
    client_idx: u16 = 0,
    surface_idx: u16 = 0,
    parent_surface_idx: u16 = 0,
    x: i32 = 0,
    y: i32 = 0,
    sync: bool = true,
    z_order: i32 = 0,
};

pub const XdgPositioner = struct {
    used: bool = false,
    client_idx: u16 = 0,
    width: i32 = 0,
    height: i32 = 0,
    anchor_x: i32 = 0,
    anchor_y: i32 = 0,
    anchor_w: i32 = 0,
    anchor_h: i32 = 0,
    anchor: u32 = 0,
    gravity: u32 = 0,
    constraint_adjustment: u32 = 0,
    offset_x: i32 = 0,
    offset_y: i32 = 0,
    reactive: bool = false,
};

pub const Toplevel = struct {
    used: bool = false,
    gen: u48 = 0,
    client_idx: u16 = 0,
    surface_idx: u16 = 0,
    xdg_surface_id: u32 = 0,
    toplevel_id: u32 = 0,
    parent_toplevel_id: u32 = 0,
    title_buf: [128]u8 = @splat(0),
    title_len: usize = 0,
    app_id_buf: [128]u8 = @splat(0),
    app_id_len: usize = 0,
    last_configure_serial: u32 = 0,
    /// The size its last configure gave it, which one that answers a request repeats.
    last_configure_w: i32 = 0,
    last_configure_h: i32 = 0,
    acked_serial: u32 = 0,
    configured: bool = false,
    fullscreen: bool = false,
    maximized: bool = false,
    decoration_mode: u32 = 2,
    close_sent: bool = false,
    tag_buf: [64]u8 = @splat(0),
    tag_len: usize = 0,
    description_buf: [128]u8 = @splat(0),
    description_len: usize = 0,
    initial_committed: bool = false,
    activated: bool = true,
    tiled: bool = false,
    suspended: bool = false,
    ftl_listed: bool = false,
    ftl_activated: bool = false,
    ftl_outputs: u8 = 0,
    ftl_names_hash: u64 = 0,

    pub fn tag(self: *const Toplevel) []const u8 {
        return self.tag_buf[0..self.tag_len];
    }
    pub fn description(self: *const Toplevel) []const u8 {
        return self.description_buf[0..self.description_len];
    }
    pub fn title(self: *const Toplevel) []const u8 {
        return self.title_buf[0..self.title_len];
    }
    pub fn appId(self: *const Toplevel) []const u8 {
        return self.app_id_buf[0..self.app_id_len];
    }
};

pub const XdgPopup = struct {
    used: bool = false,
    client_idx: u16 = 0,
    surface_idx: u16 = 0,
    parent_surface_idx: u16 = 0,
    xdg_surface_id: u32 = 0,
    popup_id: u32 = 0,
    x: i32 = 0,
    y: i32 = 0,
    width: i32 = 0,
    height: i32 = 0,
    last_configure_serial: u32 = 0,
    acked_serial: u32 = 0,
    configured: bool = false,
    grabbed: bool = false,
    done_sent: bool = false,
    positioner: XdgPositioner = .{},
    placed_bounds: ?PopupBox = null,
};

pub const LayerSurface = struct {
    used: bool = false,
    gen: u48 = 0,
    client_idx: u16 = 0,
    surface_idx: u16 = 0,
    obj_id: u32 = 0,
    layer: u32 = 2,
    namespace_buf: [64]u8 = @splat(0),
    namespace_len: usize = 0,
    width: u32 = 0,
    height: u32 = 0,
    anchor: u32 = 0,
    exclusive_zone: i32 = 0,
    margin_top: i32 = 0,
    margin_right: i32 = 0,
    margin_bottom: i32 = 0,
    margin_left: i32 = 0,
    keyboard_interactivity: u32 = 0,
    output_slot: u8 = 0,
    last_configure_serial: u32 = 0,
    acked_serial: u32 = 0,
    configured: bool = false,

    pub fn namespace(self: *const LayerSurface) []const u8 {
        return self.namespace_buf[0..self.namespace_len];
    }
};

pub const layer_anchor_top: u32 = 1;
pub const layer_anchor_bottom: u32 = 2;
pub const layer_anchor_left: u32 = 4;
pub const layer_anchor_right: u32 = 8;

pub fn layerBox(ls: LayerSurface, bw: f32, bh: f32) [4]f32 {
    const x = layerAxis(ls.anchor & layer_anchor_left != 0, ls.anchor & layer_anchor_right != 0, @floatFromInt(ls.width), @floatFromInt(ls.margin_left), @floatFromInt(ls.margin_right), bw);
    const y = layerAxis(ls.anchor & layer_anchor_top != 0, ls.anchor & layer_anchor_bottom != 0, @floatFromInt(ls.height), @floatFromInt(ls.margin_top), @floatFromInt(ls.margin_bottom), bh);
    return .{ x[0], y[0], x[1], y[1] };
}

fn layerAxis(lo: bool, hi: bool, size: f32, m_lo: f32, m_hi: f32, extent: f32) [2]f32 {
    if (size <= 0) return .{ m_lo, @max(extent - m_lo - m_hi, 0) };
    if (lo and !hi) return .{ m_lo, size };
    if (hi and !lo) return .{ extent - size - m_hi, size };
    return .{ (extent - size) / 2, size };
}

pub fn exclusiveEdge(anchor: u32) ?u2 {
    const t = layer_anchor_top;
    const b = layer_anchor_bottom;
    const l = layer_anchor_left;
    const r = layer_anchor_right;
    const a = anchor & (t | b | l | r);
    if (a == t or a == t | l | r) return 0;
    if (a == r or a == r | t | b) return 1;
    if (a == b or a == b | l | r) return 2;
    if (a == l or a == l | t | b) return 3;
    return null;
}

pub const LayerArrangement = struct {
    boxes: [MAX_LAYER_SURFACES]?[4]f32 = @splat(null),
    usable: [4]f32,

    pub fn reserved(self: LayerArrangement, bw: f32, bh: f32) [4]f32 {
        const u = self.usable;
        return .{ u[1], bw - u[0] - u[2], bh - u[1] - u[3], u[0] };
    }
};

pub fn arrangeLayers(layers: []const LayerSurface, bw: f32, bh: f32) LayerArrangement {
    var arr: LayerArrangement = .{ .usable = .{ 0, 0, bw, bh } };
    for ([_]bool{ true, false }) |exclusive| {
        var layer: u32 = 4;
        while (layer > 0) {
            layer -= 1;
            for (layers[0..@min(layers.len, MAX_LAYER_SURFACES)], 0..) |ls, i| {
                if (!ls.used or !ls.configured or @min(ls.layer, 3) != layer) continue;
                if ((ls.exclusive_zone > 0) != exclusive) continue;
                const area = if (ls.exclusive_zone < 0) [4]f32{ 0, 0, bw, bh } else arr.usable;
                const b = layerBox(ls, area[2], area[3]);
                arr.boxes[i] = .{ area[0] + b[0], area[1] + b[1], b[2], b[3] };
                if (!exclusive) continue;
                const edge = exclusiveEdge(ls.anchor) orelse continue;
                const margin: i32 = switch (edge) {
                    0 => ls.margin_top,
                    1 => ls.margin_right,
                    2 => ls.margin_bottom,
                    3 => ls.margin_left,
                };
                const u = &arr.usable;
                const take = std.math.clamp(@as(f32, @floatFromInt(ls.exclusive_zone + margin)), 0, if (edge % 2 == 0) u[3] else u[2]);
                switch (edge) {
                    0 => {
                        u[1] += take;
                        u[3] -= take;
                    },
                    1 => u[2] -= take,
                    2 => u[3] -= take,
                    3 => {
                        u[0] += take;
                        u[2] -= take;
                    },
                }
            }
        }
    }
    return arr;
}

pub fn layerAt(layers: []const LayerSurface, arr: LayerArrangement, sizes: []const ?[2]f32, x: f32, y: f32, bands: []const u32) ?usize {
    for (bands) |band| {
        var i = @min(layers.len, sizes.len, MAX_LAYER_SURFACES);
        while (i > 0) {
            i -= 1;
            const ls = layers[i];
            if (if (band == 1) ls.layer > 1 else ls.layer != band) continue;
            const b = arr.boxes[i] orelse continue;
            const sz = sizes[i] orelse continue;
            if (x >= b[0] and y >= b[1] and x < b[0] + sz[0] and y < b[1] + sz[1]) return i;
        }
    }
    return null;
}

pub const DataSource = struct {
    used: bool = false,
    client_idx: u16 = 0,
    obj_id: u32 = 0,
    family: SelectionFamily = .core,
    dnd_actions: u8 = 0,
    dnd_actions_set: bool = false,
    mime_bufs: [8][64]u8 = @splat(@splat(0)),
    mime_lens: [8]u8 = @splat(0),
    mime_count: usize = 0,

    pub fn addMime(self: *DataSource, mime: []const u8) void {
        if (self.mime_count >= self.mime_bufs.len or mime.len == 0) return;
        const n = @min(mime.len, self.mime_bufs[0].len);
        @memcpy(self.mime_bufs[self.mime_count][0..n], mime[0..n]);
        self.mime_lens[self.mime_count] = @intCast(n);
        self.mime_count += 1;
    }

    pub fn mimeAt(self: *const DataSource, idx: usize) []const u8 {
        return self.mime_bufs[idx][0..self.mime_lens[idx]];
    }
};

pub const DataOffer = struct {
    used: bool = false,
    client_idx: u16 = 0,
    obj_id: u32 = 0,
    source_idx: u16 = 0,
    family: SelectionFamily = .core,
    dev_id: u32 = 0,
    which: Selection = .clipboard,
};

pub const DndSession = struct {
    phase: dnd_core.DndPhase = .idle,
    source_idx: ?u16 = null,
    origin_client: u16 = 0,
    origin_surface: ?SurfaceHandle = null,
    icon_surface: ?SurfaceHandle = null,
    target_surface: ?SurfaceHandle = null,
    target_client: ?u16 = null,
    target_dev_id: u32 = 0,
    target_offer_idx: ?u16 = null,
    target_actions: u32 = 0,
    target_preferred: u32 = 0,
    target_accepted: bool = false,
    chosen_action: u32 = dnd_core.action_none,
};

pub const ScreencopyFrame = struct {
    used: bool = false,
    client_idx: u16 = 0,
    obj_id: u32 = 0,
    /// The manager's bound version: buffer_done (event 6) exists from v3 only,
    /// and a client aborts on an event its version lacks (grim binds v1).
    version: u32 = 1,
    overlay_cursor: bool = false,
    x: i32 = 0,
    y: i32 = 0,
    width: i32 = 0,
    height: i32 = 0,
    copied_buffer_id: u32 = 0,
    copy_pending: bool = false,
    ready_sent: bool = false,
    failed_sent: bool = false,
};

pub const SelectionFamily = enum(u8) {
    core,
    primary,
    wlr_control,
    ext_control,

    fn sourceKind(self: SelectionFamily) ObjKind {
        return switch (self) {
            .core => .data_source,
            .primary => .primary_selection_source,
            .wlr_control => .data_control_source,
            .ext_control => .ext_data_control_source,
        };
    }
    fn offerKind(self: SelectionFamily) ObjKind {
        return switch (self) {
            .core => .data_offer,
            .primary => .primary_selection_offer,
            .wlr_control => .data_control_offer,
            .ext_control => .ext_data_control_offer,
        };
    }
    fn sendOpcode(self: SelectionFamily) u16 {
        return if (self == .core) 1 else 0;
    }
    fn cancelledOpcode(self: SelectionFamily) u16 {
        return if (self == .core) 2 else 1;
    }
};

pub const Selection = enum { clipboard, primary };

pub const SyncTimeline = struct {
    used: bool = false,
    client_idx: u16 = 0,
    obj_id: u32 = 0,
    handle: u32 = 0,
};

pub const SyncPoint = struct {
    timeline_idx: u16 = 0,
    point: u64 = 0,
};

pub const SyncSurface = struct {
    used: bool = false,
    client_idx: u16 = 0,
    obj_id: u32 = 0,
    surface_idx: u16 = 0,
    pending_acquire: ?SyncPoint = null,
    pending_release: ?SyncPoint = null,
    held_release: ?SyncPoint = null,
    pending_attach: bool = false,
    held_commit: ?HeldCommit = null,
};

pub const HeldCommit = struct {
    state: SurfaceState,
    acquire: SyncPoint,
    release: SyncPoint,
    watch_fd: i32 = -1,
};

pub const SyncobjOps = struct {
    ctx: ?*anyopaque = null,
    import_timeline: ?*const fn (ctx: ?*anyopaque, fd: i32) ?u32 = null,
    ready: ?*const fn (ctx: ?*anyopaque, handle: u32, point: u64) bool = null,
    watch: ?*const fn (ctx: ?*anyopaque, handle: u32, point: u64) i32 = null,
    unwatch: ?*const fn (ctx: ?*anyopaque, fd: i32) void = null,
    signal: ?*const fn (ctx: ?*anyopaque, handle: u32, point: u64) void = null,
    destroy_timeline: ?*const fn (ctx: ?*anyopaque, handle: u32) void = null,
};

pub const PresentationFeedback = struct {
    used: bool = false,
    client_idx: u16 = 0,
    obj_id: u32 = 0,
    surface_idx: u16 = 0,
    committed: bool = false,
};

pub const VirtualKeyboard = struct {
    used: bool = false,
    client_idx: u16 = 0,
    obj_id: u32 = 0,
    keymap_fd: i32 = -1,
    keymap_size: u32 = 0,
    grabbed: [4]u64 = @splat(0),
    syms: xkb_text.Keysyms = @splat(0),
    mods: u8 = 0,
};

pub const VirtualInput = union(enum) {
    motion: struct { dx: f32, dy: f32 },
    motion_absolute: struct { x: u32, y: u32, x_extent: u32, y_extent: u32 },
    button: struct { button: u32, pressed: bool },
    axis: struct { axis: u32, value: f32 },
    frame,
    key: struct { evdev_code: u32, pressed: bool, keysym: u32, codepoint: u32, mods: u8 },
};

fn readKeymapSyms(fd: i32, size: u32) xkb_text.Keysyms {
    if (size == 0 or size > 1 << 20) return @splat(0);
    const rc = linux.mmap(null, size, .{ .READ = true }, .{ .TYPE = .PRIVATE }, fd, 0);
    if (linux.errno(rc) != .SUCCESS) return @splat(0);
    const p: [*]const u8 = @ptrFromInt(rc);
    defer _ = linux.munmap(p, size);
    const text = p[0..size];
    return xkb_text.parse(text[0 .. std.mem.indexOfScalar(u8, text, 0) orelse size]);
}

fn kmMods(m: u32) u8 {
    var k: u8 = 0;
    if (m & 1 != 0) k |= keymap.km_mod_shift;
    if (m & 2 != 0) k |= keymap.km_mod_caps;
    if (m & 4 != 0) k |= keymap.km_mod_ctrl;
    if (m & 8 != 0) k |= keymap.km_mod_alt;
    if (m & 64 != 0) k |= keymap.km_mod_super;
    if (m & 128 != 0) k |= keymap.km_mod_altgr;
    return k;
}

pub const LockSurface = struct {
    used: bool = false,
    client_idx: u16 = 0,
    obj_id: u32 = 0,
    surface_idx: u16 = 0,
    configure_serial: u32 = 0,
    acked_serial: u32 = 0,
};

pub const IdleNotification = struct {
    used: bool = false,
    client_idx: u16 = 0,
    obj_id: u32 = 0,
    timeout_ms: u32 = 0,
    since_ms: i64 = 0,
    idled: bool = false,
    input_only: bool = false,
};

pub const IdleInhibitor = struct {
    used: bool = false,
    client_idx: u16 = 0,
    obj_id: u32 = 0,
    surface_idx: u16 = 0,
};

pub const ActivationToken = struct {
    used: bool = false,
    client_idx: u16 = 0,
    obj_id: u32 = 0,
    serial: u32 = 0,
    has_seat: bool = false,
    surface_obj_id: u32 = 0,
    committed: bool = false,
    focus_ok: bool = false,
    invalid: bool = false,
    seq: u32 = 0,
    token_buf: [40]u8 = @splat(0),
    token_len: usize = 0,

    pub fn token(self: *const ActivationToken) []const u8 {
        return self.token_buf[0..self.token_len];
    }
};

pub const ActivationRequest = struct {
    client_idx: u16,
    surface_obj_id: u32,
    focus: bool,
};

pub const MAX_REGIONS = 32;
pub const MAX_CONSTRAINTS = 16;
pub const MAX_SHORTCUT_INHIBITORS = 16;
pub const MAX_BELLS = 8;
pub const MAX_FTL_REQUESTS = 8;

pub const Region = struct {
    used: bool = false,
    client_idx: u16 = 0,
    boxes: clip.Boxes = .{ .items = undefined, .len = 0 },

    pub fn add(self: *Region, b: clip.Box) void {
        regionAdd(&self.boxes, b);
    }
};

pub fn regionAdd(boxes: *clip.Boxes, b: clip.Box) void {
    if (b.empty()) return;
    boxes.subtract(b);
    if (boxes.len < boxes.items.len) {
        boxes.items[boxes.len] = b;
        boxes.len += 1;
    }
}

pub fn regionBoxAt(boxes: *const clip.Boxes, x: i32, y: i32) ?clip.Box {
    for (boxes.items[0..boxes.len]) |b| {
        if (x >= b.x and x < b.x + b.w and y >= b.y and y < b.y + b.h) return b;
    }
    return null;
}

pub fn regionConfine(boxes: *const clip.Boxes, x1: f64, y1: f64, x2: f64, y2: f64) ?[2]f64 {
    const box = regionBoxAt(boxes, @intFromFloat(@floor(x1)), @intFromFloat(@floor(y1))) orelse return null;
    return confineIn(boxes, x1, y1, x2, y2, box, 0);
}

fn confineIn(boxes: *const clip.Boxes, x1: f64, y1: f64, x2: f64, y2: f64, box_in: clip.Box, depth: u8) [2]f64 {
    var box = box_in;
    const bx1: f64 = @floatFromInt(box.x);
    const by1: f64 = @floatFromInt(box.y);
    const bx2: f64 = @floatFromInt(box.x + box.w);
    const by2: f64 = @floatFromInt(box.y + box.h);
    const xc = @max(@min(x2, bx2 - 1), bx1);
    const yc = @max(@min(y2, by2 - 1), by1);
    if (@floor(xc) == @floor(x2) and @floor(yc) == @floor(y2)) return .{ x2, y2 };
    const dx = x2 - x1;
    const dy = y2 - y1;
    const delta = @min(@abs(xc - x1) / @abs(dx), @abs(yc - y1) / @abs(dy));
    const x = @max(@min(delta * dx + x1, bx2 - 1), bx1);
    const y = @max(@min(delta * dy + y1, by2 - 1), by1);
    if (depth >= 16) return .{ x, y };
    const x_ext: i32 = @as(i32, @intFromFloat(@floor(x))) + (if (dx == 0) @as(i32, 0) else if (dx > 0) @as(i32, 1) else -1);
    const y_ext: i32 = @as(i32, @intFromFloat(@floor(y))) + (if (dy == 0) @as(i32, 0) else if (dy > 0) @as(i32, 1) else -1);
    if (regionBoxAt(boxes, x_ext, y_ext)) |next| {
        box = next;
        return confineIn(boxes, x, y, x2, y2, box, depth + 1);
    }
    if (dx == 0 or dy == 0) return .{ x, y };
    const bordering_x = x == bx1 or x == bx2 - 1;
    const bordering_y = y == by1 or y == by2 - 1;
    if (bordering_x == bordering_y) {
        const py = confineIn(boxes, x, y, x, y2, box, depth + 1);
        const px = confineIn(boxes, x, y, x2, y, box, depth + 1);
        if (@abs(px[0] - x) > @abs(py[1] - y)) return .{ px[0], y };
        return .{ x, py[1] };
    }
    if (bordering_x) return confineIn(boxes, x, y, x, y2, box, depth + 1);
    return confineIn(boxes, x, y, x2, y, box, depth + 1);
}

pub const ConstraintKind = enum(u8) { lock, confine };

pub const PointerConstraint = struct {
    used: bool = false,
    client_idx: u16 = 0,
    obj_id: u32 = 0,
    surface_idx: u16 = 0,
    kind: ConstraintKind = .lock,
    persistent: bool = false,
    spent: bool = false,
    active: bool = false,
    has_region: bool = false,
    region: clip.Boxes = .{ .items = undefined, .len = 0 },
    pending_region_set: bool = false,
    pending_has_region: bool = false,
    pending_region: clip.Boxes = .{ .items = undefined, .len = 0 },
    hint_set: bool = false,
    hint_x: f32 = 0,
    hint_y: f32 = 0,
    pending_hint_set: bool = false,
    pending_hint_x: f32 = 0,
    pending_hint_y: f32 = 0,

    pub fn contains(self: *const PointerConstraint, w: i32, h: i32, x: f64, y: f64) bool {
        const px: i32 = @intFromFloat(@floor(x));
        const py: i32 = @intFromFloat(@floor(y));
        if (px < 0 or py < 0 or px >= w or py >= h) return false;
        if (!self.has_region) return true;
        return regionBoxAt(&self.region, px, py) != null;
    }

    pub fn effectiveRegion(self: *const PointerConstraint, w: i32, h: i32) clip.Boxes {
        const surf: clip.Box = .{ .x = 0, .y = 0, .w = w, .h = h };
        var out: clip.Boxes = .{ .items = undefined, .len = 0 };
        if (!self.has_region) return clip.Boxes.of(surf);
        for (self.region.items[0..self.region.len]) |b| {
            const i = b.intersect(surf);
            if (!i.empty()) {
                out.items[out.len] = i;
                out.len += 1;
            }
        }
        return out;
    }
};

pub const ShortcutsInhibitor = struct {
    used: bool = false,
    client_idx: u16 = 0,
    obj_id: u32 = 0,
    surface_idx: u16 = 0,
    active: bool = false,
};

pub const BellRing = struct {
    client_idx: u16,
    surface_obj_id: u32,
};

pub const FtlRequest = struct {
    tl: ToplevelHandle,
    kind: enum(u8) { activate, close, fullscreen, unfullscreen },
};

pub const MAX_OUTPUTS: usize = 4;
pub const OUTPUT_GONE: u16 = 0xffff;

pub const OutputHead = struct {
    used: bool = false,
    name: u32 = 0,
    w: i32 = 0,
    h: i32 = 0,
    scale: i32 = 1,
    label_buf: [16]u8 = @splat(0),
    label_len: usize = 0,

    pub fn label(self: *const OutputHead) []const u8 {
        return self.label_buf[0..self.label_len];
    }
};

pub const GlobalId = struct {
    pub const compositor: u32 = 1;
    pub const subcompositor: u32 = 2;
    pub const shm: u32 = 3;
    pub const xdg_wm_base: u32 = 4;
    pub const seat: u32 = 5;
    pub const output: u32 = 6;
    pub const viewporter: u32 = 7;
    pub const fractional_scale_manager: u32 = 8;
    pub const xdg_decoration_manager: u32 = 9;
    pub const layer_shell: u32 = 10;
    pub const data_device_manager: u32 = 11;
    pub const linux_dmabuf: u32 = 12;
    pub const screencopy_manager: u32 = 13;
    pub const toplevel_tag_manager: u32 = 14;
    pub const syncobj_manager: u32 = 15;
    pub const presentation: u32 = 16;
    pub const pointer_gestures: u32 = 17;
    pub const cursor_shape_manager: u32 = 18;
    pub const data_control_manager: u32 = 19;
    pub const ext_data_control_manager: u32 = 20;
    pub const primary_selection_manager: u32 = 21;
    pub const virtual_keyboard_manager: u32 = 22;
    pub const virtual_pointer_manager: u32 = 23;
    pub const session_lock_manager: u32 = 24;
    pub const idle_notifier: u32 = 25;
    pub const idle_inhibit_manager: u32 = 26;
    pub const output_power_manager: u32 = 27;
    pub const activation: u32 = 28;
    pub const relative_pointer_manager: u32 = 29;
    pub const pointer_constraints: u32 = 30;
    pub const shortcuts_inhibit_manager: u32 = 31;
    pub const system_bell: u32 = 32;
    pub const ftl_manager: u32 = 33;
    pub const ext_ftl_list: u32 = 34;
    pub const xdg_output_manager: u32 = 35;
};

const Ucred = extern struct { pid: i32, uid: u32, gid: u32 };

pub fn peerPid(fd: i32) u32 {
    var cred: Ucred = undefined;
    var len: linux.socklen_t = @sizeOf(Ucred);
    const rc = linux.getsockopt(fd, linux.SOL.SOCKET, linux.SO.PEERCRED, @ptrCast(&cred), &len);
    if (linux.errno(rc) != .SUCCESS or len != @sizeOf(Ucred) or cred.pid <= 0) return 0;
    return @intCast(cred.pid);
}

pub const Client = struct {
    used: bool = false,
    gen: u48 = 0,
    fd: i32 = -1,
    doomed: bool = false,
    errored: bool = false,
    objects: [MAX_OBJECTS]ObjEntry = @splat(.{}),
    obj_index: static_int_map.StaticIntMap(u32, u16, 512, 512) = .{},
    output_objs: [16]u16 = @splat(0),
    output_obj_count: u8 = 0,
    free_hint: u16 = 1,
    next_server_id: u32 = wire.wl_server_id_min,
    rx_buf: [16384]u8 = undefined,
    rx_len: usize = 0,
    rx_fds: [32]i32 = @splat(-1),
    rx_fd_count: usize = 0,
    tx_buf: [32768]u8 = undefined,
    tx_len: usize = 0,
    tx_off: usize = 0,
    last_ping_serial: u32 = 0,
    last_pong_serial: u32 = 0,
    keymap_src: i16 = -1,
    pid: u32 = 0,

    pub fn init(fd: i32) Client {
        var cl: Client = .{ .used = true, .fd = fd, .pid = peerPid(fd) };
        cl.objects[0] = .{ .used = true, .id = 1, .kind = .display, .version = 1 };
        _ = cl.obj_index.putNew(1, 0);
        return cl;
    }

    pub fn deinit(self: *Client) void {
        if (self.fd >= 0) _ = linux.close(self.fd);
        for (self.rx_fds[0..self.rx_fd_count]) |fd| {
            if (fd >= 0) _ = linux.close(fd);
        }
        self.* = .{};
    }

    pub fn allocServerId(self: *Client) u32 {
        const id = self.next_server_id;
        self.next_server_id +%= 1;
        if (self.next_server_id < wire.wl_server_id_min) self.next_server_id = wire.wl_server_id_min;
        return id;
    }

    pub fn findObj(self: *Client, id: u32) ?*ObjEntry {
        const slot = self.obj_index.getPtr(id) orelse return null;
        const o = &self.objects[slot.*];
        return if (o.used and o.id == id) o else null;
    }

    pub fn findFirstObjOfKind(self: *const Client, kind: ObjKind) ?u32 {
        for (self.objects) |o| if (o.used and o.kind == kind) return o.id;
        return null;
    }

    fn newIdFree(self: *Client, id: u32) bool {
        if (id != 0 and !self.obj_index.contains(id)) return true;
        NativeWaylandServer.postError(self, 1, 0, "invalid new id");
        return false;
    }

    fn addObj(self: *Client, id: u32, kind: ObjKind, version: u32, slot_idx: u16) bool {
        return self.addObjGen(id, kind, version, slot_idx, 0);
    }

    fn addObjGen(self: *Client, id: u32, kind: ObjKind, version: u32, slot_idx: u16, surface_gen: u48) bool {
        if (!self.newIdFree(id)) return false;
        const start: usize = self.free_hint;
        for (0..MAX_OBJECTS) |step| {
            const idx = (start + step) % MAX_OBJECTS;
            const o = &self.objects[idx];
            if (!o.used) {
                if (!self.obj_index.putNew(id, @intCast(idx))) return false;
                o.* = .{ .used = true, .id = id, .kind = kind, .version = version, .slot_idx = slot_idx, .surface_gen = surface_gen };
                if (kind == .output and self.output_obj_count < self.output_objs.len) {
                    self.output_objs[self.output_obj_count] = @intCast(idx);
                    self.output_obj_count += 1;
                }
                self.free_hint = @intCast((idx + 1) % MAX_OBJECTS);
                return true;
            }
        }
        return false;
    }

    fn removeObj(self: *Client, id: u32) void {
        if (id <= 1) return;
        if (self.obj_index.getPtr(id)) |slot_ptr| {
            const slot = slot_ptr.*;
            if (self.objects[slot].kind == .output) {
                var i: usize = 0;
                while (i < self.output_obj_count) : (i += 1) {
                    if (self.output_objs[i] == slot) {
                        self.output_obj_count -= 1;
                        self.output_objs[i] = self.output_objs[self.output_obj_count];
                        break;
                    }
                }
            }
            self.objects[slot] = .{};
            _ = self.obj_index.remove(id);
            self.free_hint = slot;
        }
    }

    fn takeRxFd(self: *Client) ?i32 {
        if (self.rx_fd_count == 0) return null;
        const fd = self.rx_fds[0];
        if (self.rx_fd_count > 1) {
            std.mem.copyForwards(i32, self.rx_fds[0 .. self.rx_fd_count - 1], self.rx_fds[1..self.rx_fd_count]);
        }
        self.rx_fd_count -= 1;
        return fd;
    }

    pub fn queueTx(self: *Client, bytes: []const u8) void {
        if (self.tx_off == self.tx_len) {
            self.tx_off = 0;
            self.tx_len = 0;
        }
        if (self.tx_len + bytes.len > self.tx_buf.len) return;
        // Copy message by message, leaving out any event the object's bound
        // version doesn't have: libwayland-client aborts the whole client on
        // one (slurp on wl_seat.name; grim on screencopy buffer_done).
        var pos: usize = 0;
        while (pos < bytes.len) {
            const len = msgLen(bytes[pos..]);
            const msg = bytes[pos .. pos + len];
            pos += len;
            if (!self.speaks(msg)) continue;
            @memcpy(self.tx_buf[self.tx_len .. self.tx_len + len], msg);
            self.tx_len += len;
        }
    }

    fn msgLen(bytes: []const u8) usize {
        if (bytes.len < 8) return bytes.len;
        const size: usize = std.mem.readInt(u32, bytes[4..8], .little) >> 16;
        return if (size < 8 or size > bytes.len) bytes.len else size;
    }

    pub fn speaks(self: *Client, msg: []const u8) bool {
        if (msg.len < 8) return true;
        const id = std.mem.readInt(u32, msg[0..4], .little);
        const opcode: u16 = @truncate(std.mem.readInt(u32, msg[4..8], .little));
        const o = self.findObj(id) orelse return true;
        return o.version >= eventSince(o.kind, opcode);
    }

    pub fn flushTx(self: *Client) bool {
        while (self.tx_off < self.tx_len) {
            const rc = linux.sendto(self.fd, self.tx_buf[self.tx_off..self.tx_len].ptr, self.tx_len - self.tx_off, linux.MSG.NOSIGNAL, null, 0);
            switch (linux.errno(rc)) {
                .SUCCESS => {
                    if (rc == 0) return false;
                    self.tx_off += rc;
                },
                .AGAIN => break,
                .INTR => continue,
                else => return false,
            }
        }
        if (self.tx_off == self.tx_len) {
            self.tx_off = 0;
            self.tx_len = 0;
        }
        return true;
    }

    pub fn sendEventWithFd(self: *Client, bytes: []const u8, fd: i32) bool {
        if (!self.speaks(bytes)) return true;
        _ = self.flushTx();
        const CmsgHdr = extern struct { len: usize, level: i32, type: i32 };
        const aligned_hdr = (@sizeOf(CmsgHdr) + @sizeOf(usize) - 1) & ~@as(usize, @sizeOf(usize) - 1);
        const total = (aligned_hdr + @sizeOf(i32) + @sizeOf(usize) - 1) & ~@as(usize, @sizeOf(usize) - 1);
        var ctrl: [64]u8 align(@alignOf(usize)) = @splat(0);
        const chdr: *CmsgHdr = @ptrCast(&ctrl);
        chdr.* = .{ .len = aligned_hdr + @sizeOf(i32), .level = linux.SOL.SOCKET, .type = 1 };
        std.mem.writeInt(i32, ctrl[aligned_hdr..][0..4], fd, .little);

        var iov = [_]std.posix.iovec_const{.{ .base = bytes.ptr, .len = bytes.len }};
        const msg: linux.msghdr_const = .{
            .name = null,
            .namelen = 0,
            .iov = &iov,
            .iovlen = 1,
            .control = &ctrl,
            .controllen = total,
            .flags = 0,
        };
        const rc = linux.sendmsg(self.fd, &msg, linux.MSG.NOSIGNAL);
        return linux.errno(rc) == .SUCCESS;
    }

    pub fn pumpRx(self: *Client) bool {
        while (self.rx_len < self.rx_buf.len) {
            const CmsgHdr = extern struct { len: usize, level: i32, type: i32 };
            var ctrl: [256]u8 align(@alignOf(usize)) = undefined;
            var iov = [_]std.posix.iovec{.{ .base = self.rx_buf[self.rx_len..].ptr, .len = self.rx_buf.len - self.rx_len }};
            var msg: linux.msghdr = .{
                .name = null,
                .namelen = 0,
                .iov = &iov,
                .iovlen = 1,
                .control = &ctrl,
                .controllen = ctrl.len,
                .flags = 0,
            };
            const rc = linux.recvmsg(self.fd, &msg, linux.MSG.CMSG_CLOEXEC | linux.MSG.DONTWAIT);
            switch (linux.errno(rc)) {
                .SUCCESS => {
                    if (rc == 0) return false;
                    self.rx_len += rc;
                    var off: usize = 0;
                    const clen: usize = msg.controllen;
                    while (off + @sizeOf(CmsgHdr) <= clen) {
                        const chdr: *const CmsgHdr = @ptrCast(@alignCast(&ctrl[off]));
                        if (chdr.len < @sizeOf(CmsgHdr) or off + chdr.len > clen) break;
                        const data_off = off + ((@sizeOf(CmsgHdr) + @sizeOf(usize) - 1) & ~@as(usize, @sizeOf(usize) - 1));
                        if (chdr.level == linux.SOL.SOCKET and chdr.type == 1) {
                            var p = data_off;
                            while (p + 4 <= off + chdr.len) : (p += 4) {
                                const fd = std.mem.readInt(i32, ctrl[p..][0..4], .little);
                                if (self.rx_fd_count < self.rx_fds.len) {
                                    self.rx_fds[self.rx_fd_count] = fd;
                                    self.rx_fd_count += 1;
                                } else {
                                    _ = linux.close(fd);
                                }
                            }
                        }
                        off += (chdr.len + @sizeOf(usize) - 1) & ~@as(usize, @sizeOf(usize) - 1);
                    }
                },
                .AGAIN => break,
                .INTR => continue,
                else => return false,
            }
        }
        return true;
    }
};

pub const WlWriter = struct {
    buf: [wire.wl_max_msg_bytes]u8 = undefined,
    pos: usize = 8,

    pub fn putU32(self: *WlWriter, v: u32) void {
        if (self.pos + 4 <= self.buf.len) {
            std.mem.writeInt(u32, self.buf[self.pos..][0..4], v, .little);
            self.pos += 4;
        }
    }

    pub fn putI32(self: *WlWriter, v: i32) void {
        self.putU32(@bitCast(v));
    }

    pub fn putFixed(self: *WlWriter, v: f32) void {
        const fixed: i32 = @intFromFloat(@round(v * 256.0));
        self.putI32(fixed);
    }

    pub fn putString(self: *WlWriter, s: []const u8) void {
        const len_with_nul: u32 = @intCast(s.len + 1);
        self.putU32(len_with_nul);
        const padded = wire.wl_padded_len(len_with_nul);
        if (self.pos + padded <= self.buf.len) {
            @memset(self.buf[self.pos .. self.pos + padded], 0);
            @memcpy(self.buf[self.pos .. self.pos + s.len], s);
            self.pos += padded;
        }
    }

    pub fn putNullableString(self: *WlWriter, s: ?[]const u8) void {
        if (s) |str| {
            self.putString(str);
        } else {
            self.putU32(0);
        }
    }

    pub fn putArray(self: *WlWriter, bytes: []const u8) void {
        const blen: u32 = @intCast(bytes.len);
        self.putU32(blen);
        const padded = wire.wl_padded_len(blen);
        if (self.pos + padded <= self.buf.len) {
            @memset(self.buf[self.pos .. self.pos + padded], 0);
            @memcpy(self.buf[self.pos .. self.pos + bytes.len], bytes);
            self.pos += padded;
        }
    }

    pub fn putU32Array(self: *WlWriter, vals: []const u32) void {
        const blen: u32 = @intCast(vals.len * 4);
        self.putU32(blen);
        for (vals) |v| self.putU32(v);
    }

    pub fn putEmptyArray(self: *WlWriter) void {
        self.putU32(0);
    }

    pub fn finish(self: *WlWriter, obj_id: u32, opcode: u16) []const u8 {
        std.mem.writeInt(u32, self.buf[0..4], obj_id, .little);
        std.mem.writeInt(u32, self.buf[4..8], wire.pack_size_opcode(self.pos, opcode), .little);
        return self.buf[0..self.pos];
    }
};

pub const PhoenixSnapshot = extern struct {
    magic: u32 = 0x53475058,
    version: u32 = 1,
    listen_fd: i32 = -1,
    drm_fd: i32 = -1,
    next_serial: u32 = 1,
    client_count: u32 = 0,
    client_fds: [MAX_CLIENTS]i32 = @splat(-1),
    output_w: i32 = 2560,
    output_h: i32 = 1600,
    output_scale: i32 = 2,
    output_scale_120: u32 = 240,
};

pub const NativeWaylandServer = struct {
    listen_fd: i32 = -1,
    next_serial: u32 = 1,
    last_gen: u48 = 0,
    acquire_holds: u64 = 0,
    output_w: i32 = 2560,
    output_h: i32 = 1600,
    output_scale: i32 = 2,
    output_scale_120: u32 = 240,
    repeat_rate: i32 = 40,
    repeat_delay: i32 = 250,
    layout: keymap.Layout = .us,
    commit_hook: CommitHook = .{},
    popup_bounds: PopupBoundsHook = .{},
    popup_gen: u32 = 0,
    defer_initial_configure: bool = false,

    clients: [MAX_CLIENTS]Client = @splat(.{}),
    pools: [MAX_POOLS]ShmPool = @splat(.{}),
    buffers: [MAX_BUFFERS]Buffer = @splat(.{}),
    surfaces: [MAX_SURFACES]Surface = @splat(.{}),
    subsurfaces: [MAX_SUBSURFACES]Subsurface = @splat(.{}),
    positioners: [MAX_POSITIONERS]XdgPositioner = @splat(.{}),
    toplevels: [MAX_TOPLEVELS]Toplevel = @splat(.{}),
    popups: [MAX_POPUPS]XdgPopup = @splat(.{}),
    layer_surfaces: [MAX_LAYER_SURFACES]LayerSurface = @splat(.{}),
    data_sources: [MAX_DATA_SOURCES]DataSource = @splat(.{}),
    data_offers: [MAX_DATA_OFFERS]DataOffer = @splat(.{}),
    dmabuf_params: [MAX_DMABUF_PARAMS]DmabufParams = @splat(.{}),
    screencopy_frames: [MAX_SCREENCOPY_FRAMES]ScreencopyFrame = @splat(.{}),

    selection_source_idx: ?u16 = null,
    primary_source_idx: ?u16 = null,
    dnd: DndSession = .{},
    capture_clipboard: bool = false,
    internal_clip_buf: ?[]u8 = null,
    clip_writes: [4]ClipWrite = @splat(.{}),
    clip_read_fd: i32 = -1,
    clip_read_buf: std.ArrayListUnmanaged(u8) = .empty,
    clip_read_overflow: bool = false,
    clip_read_start_ms: i64 = 0,
    clip_ready_buf: ?[]u8 = null,
    clip_cleared: bool = false,
    seat: seat_mod.Seat = .{},
    release_hook: ReleaseHook = .{},
    mods_depressed: u32 = 0,
    mods_locked: u32 = 0,
    pointer_focus: ?SurfaceHandle = null,
    dmabuf_device: u64 = 0,
    scanout_formats: ScanoutFormats = .{},
    scanout_surface: ?u16 = null,
    scanout_hook: ScanoutHook = .{},
    buffer_serial: u64 = 0,
    retired: [16]Retired = @splat(.{}),

    sync_timelines: [MAX_SYNC_TIMELINES]SyncTimeline = @splat(.{}),
    sync_surfaces: [MAX_SYNC_SURFACES]SyncSurface = @splat(.{}),
    syncobj_ops: SyncobjOps = .{},
    feedbacks: [MAX_PRESENTATION_FEEDBACKS]PresentationFeedback = @splat(.{}),
    virtual_keyboards: [MAX_VIRTUAL_KEYBOARDS]VirtualKeyboard = @splat(.{}),
    virtual_input: [MAX_VIRTUAL_INPUT]VirtualInput = undefined,
    virtual_input_head: usize = 0,
    virtual_input_count: usize = 0,
    cursor_shape: u32 = 1,
    cursor_shape_client: ?u16 = null,
    cursor_mode: CursorMode = .shape,
    cursor_surface_idx: ?u16 = null,
    cursor_surface_client: ?u16 = null,
    cursor_hotspot_x: i32 = 0,
    cursor_hotspot_y: i32 = 0,
    cursor_none_client: ?u16 = null,
    lock_client: ?u16 = null,
    lock_obj_id: u32 = 0,
    lock_surfaces: [MAX_LOCK_SURFACES]LockSurface = @splat(.{}),
    idle_notifications: [MAX_IDLE_NOTIFICATIONS]IdleNotification = @splat(.{}),
    idle_inhibitors: [MAX_IDLE_INHIBITORS]IdleInhibitor = @splat(.{}),
    now_ms: i64 = 0,
    last_activity_ms: i64 = 0,
    idle_was_inhibited: bool = false,
    heads: [MAX_OUTPUTS]OutputHead = @splat(.{}),
    next_output_name: u32 = 64,
    primary_label: []const u8 = "HEADLESS-1",
    presence_managed: bool = false,
    activation_tokens: [MAX_ACTIVATION_TOKENS]ActivationToken = @splat(.{}),
    activation_counter: u32 = 0,
    pending_activation: ?ActivationRequest = null,
    regions: [MAX_REGIONS]Region = @splat(.{}),
    constraints: [MAX_CONSTRAINTS]PointerConstraint = @splat(.{}),
    shortcut_inhibitors: [MAX_SHORTCUT_INHIBITORS]ShortcutsInhibitor = @splat(.{}),
    bells: [MAX_BELLS]BellRing = undefined,
    bell_count: usize = 0,
    ftl_requests: [MAX_FTL_REQUESTS]FtlRequest = undefined,
    ftl_request_count: usize = 0,
    deferred_syncs: [8]struct { client_idx: u16, cb_id: u32, serial: u32 } = undefined,
    deferred_sync_count: usize = 0,
    power_off: u8 = 0,
    dark: u8 = 0,

    pub fn deinit(self: *NativeWaylandServer) void {
        for (&self.clients) |*cl| if (cl.used) cl.deinit();
        for (&self.buffers) |*b| if (b.used) b.deinit();
        for (&self.dmabuf_params) |*dp| if (dp.used) dp.deinit();
        for (&self.pools) |*p| if (p.used) p.deinit();
        for (&self.virtual_keyboards) |*vk| if (vk.used and vk.keymap_fd >= 0) {
            _ = std.os.linux.close(vk.keymap_fd);
            vk.* = .{};
        };
        if (self.listen_fd >= 0) _ = linux.close(self.listen_fd);
        self.listen_fd = -1;
        self.cancelClipRead();
        self.freeInternalClipboard();
        if (self.clip_ready_buf) |b| {
            std.heap.c_allocator.free(b);
            self.clip_ready_buf = null;
        }
        for (&self.clip_writes) |*cw| {
            if (cw.fd >= 0) _ = linux.close(cw.fd);
            if (cw.data) |d| std.heap.c_allocator.free(d);
            cw.* = .{};
        }
    }

    pub fn bindSocket(self: *NativeWaylandServer, path: []const u8) !void {
        var z: [108]u8 = @splat(0);
        if (path.len >= z.len) return error.NameTooLong;
        @memcpy(z[0..path.len], path);
        _ = linux.unlink(@ptrCast(&z));
        const rc = linux.socket(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.NONBLOCK | linux.SOCK.CLOEXEC, 0);
        if (@as(isize, @bitCast(rc)) < 0) return error.SocketFailed;
        const fd: i32 = @intCast(rc);
        var addr: linux.sockaddr.un = .{ .family = linux.AF.UNIX, .path = z };
        if (@as(isize, @bitCast(linux.bind(fd, @ptrCast(&addr), @sizeOf(linux.sockaddr.un)))) < 0) {
            _ = linux.close(fd);
            return error.BindFailed;
        }
        if (@as(isize, @bitCast(linux.listen(fd, 32))) < 0) {
            _ = linux.close(fd);
            return error.ListenFailed;
        }
        self.listen_fd = fd;
    }

    pub fn addClientFd(self: *NativeWaylandServer, fd: i32) ?usize {
        for (&self.clients, 0..) |*cl, i| {
            if (!cl.used) {
                cl.* = Client.init(fd);
                cl.gen = self.nextGen();
                return i;
            }
        }
        return null;
    }

    pub fn nextSerial(self: *NativeWaylandServer) u32 {
        const s = self.next_serial;
        self.next_serial +%= 1;
        if (self.next_serial == 0) self.next_serial = 1;
        return s;
    }

    pub fn exportPhoenix(self: *const NativeWaylandServer, drm_fd: i32) PhoenixSnapshot {
        var snap: PhoenixSnapshot = .{
            .listen_fd = self.listen_fd,
            .drm_fd = drm_fd,
            .next_serial = self.next_serial,
            .output_w = self.output_w,
            .output_h = self.output_h,
            .output_scale = self.output_scale,
            .output_scale_120 = self.output_scale_120,
        };
        for (self.clients) |cl| {
            if (cl.used and cl.fd >= 0 and snap.client_count < MAX_CLIENTS) {
                snap.client_fds[snap.client_count] = cl.fd;
                snap.client_count += 1;
            }
        }
        return snap;
    }

    const default_server: NativeWaylandServer = .{};

    pub fn importPhoenixInto(self: *NativeWaylandServer, snap: PhoenixSnapshot) !void {
        if (snap.magic != 0x53475058) return error.InvalidPhoenixMagic;
        if (snap.version != 1) return error.UnsupportedPhoenixVersion;
        if (snap.client_count > MAX_CLIENTS) return error.InvalidClientCount;
        @memcpy(std.mem.asBytes(self), std.mem.asBytes(&default_server));
        self.listen_fd = snap.listen_fd;
        self.next_serial = if (snap.next_serial == 0) 1 else snap.next_serial;
        self.output_w = if (snap.output_w > 0) snap.output_w else 2560;
        self.output_h = if (snap.output_h > 0) snap.output_h else 1600;
        self.output_scale = if (snap.output_scale > 0) snap.output_scale else 2;
        self.output_scale_120 = if (snap.output_scale_120 > 0) snap.output_scale_120 else 240;
        for (0..snap.client_count) |i| {
            if (snap.client_fds[i] >= 0) {
                _ = self.addClientFd(snap.client_fds[i]);
            }
        }
    }

    pub fn importPhoenix(snap: PhoenixSnapshot) !NativeWaylandServer {
        var srv: NativeWaylandServer = undefined;
        try srv.importPhoenixInto(snap);
        return srv;
    }

    pub fn detachFdsWithoutClosing(self: *NativeWaylandServer) void {
        self.listen_fd = -1;
        for (&self.clients) |*cl| {
            cl.fd = -1;
            cl.used = false;
        }
    }

    fn cleanupClient(self: *NativeWaylandServer, ci: usize) void {
        const ci16: u16 = @intCast(ci);
        for (&self.toplevels, 0..) |*tl, ti| if (tl.used and tl.client_idx == ci16) {
            if (tl.ftl_listed) self.ftlUnlist(@intCast(ti));
            tl.* = .{};
        };
        for (&self.popups) |*pp| if (pp.used and pp.client_idx == ci16) {
            pp.* = .{};
            self.popup_gen +%= 1;
        };
        for (&self.positioners) |*ps| if (ps.used and ps.client_idx == ci16) {
            ps.* = .{};
        };
        for (&self.layer_surfaces) |*ls| if (ls.used and ls.client_idx == ci16) {
            ls.* = .{};
        };
        for (&self.subsurfaces) |*ss| if (ss.used and ss.client_idx == ci16) {
            ss.* = .{};
        };
        for (&self.surfaces, 0..) |*s, si| if (s.used and s.client_idx == ci16) {
            self.freeSurface(@intCast(si));
        };
        for (&self.retired) |*r| if (r.serial != 0 and r.client_idx == ci16) {
            if (r.point) |sp| self.signalRelease(sp);
            r.* = .{};
        };
        for (&self.buffers) |*b| if (b.used and b.client_idx == ci16) b.deinit();
        for (&self.dmabuf_params) |*dp| if (dp.used and dp.client_idx == ci16) dp.deinit();
        for (&self.pools) |*p| if (p.used and p.client_idx == ci16) p.deinit();
        self.cleanupProtocolState(ci16);
        for (&self.data_sources, 0..) |*ds, idx| {
            if (ds.used and ds.client_idx == ci16) {
                ds.* = .{};
                self.forgetSource(@intCast(idx));
            }
        }
        for (&self.data_offers) |*do| if (do.used and do.client_idx == ci16) {
            do.* = .{};
        };
        if (self.dnd.phase != .idle) {
            if (self.dnd.origin_client == ci16 or (self.dnd.target_client != null and self.dnd.target_client.? == ci16)) {
                self.dndCancel();
            }
        }
        for (&self.screencopy_frames) |*sf| if (sf.used and sf.client_idx == ci16) {
            sf.* = .{};
        };
        self.clients[ci].deinit();
        self.dropDeadClaims();
    }

    fn nextGen(self: *NativeWaylandServer) u48 {
        self.last_gen += 1;
        return self.last_gen;
    }

    fn live(slots: anytype, h: anytype) ?@TypeOf(&slots[0]) {
        const v = h orelse return null;
        if (v.idx >= slots.len) return null;
        const s = &slots[v.idx];
        return if (s.used and s.gen == v.gen) s else null;
    }

    fn handleAt(comptime H: type, slots: anytype, idx: usize) ?H {
        if (idx >= slots.len or !slots[idx].used) return null;
        return .{ .idx = @intCast(idx), .gen = slots[idx].gen };
    }

    pub fn client(self: *NativeWaylandServer, h: ?ClientHandle) ?*Client {
        return live(&self.clients, h);
    }
    pub fn clientHandle(self: *const NativeWaylandServer, idx: usize) ?ClientHandle {
        return handleAt(ClientHandle, &self.clients, idx);
    }
    pub fn surface(self: *const NativeWaylandServer, h: ?SurfaceHandle) ?*const Surface {
        return live(&self.surfaces, h);
    }
    pub fn surfaceHandle(self: *const NativeWaylandServer, idx: usize) ?SurfaceHandle {
        return handleAt(SurfaceHandle, &self.surfaces, idx);
    }
    pub fn layer(self: *const NativeWaylandServer, h: ?LayerHandle) ?*const LayerSurface {
        return live(&self.layer_surfaces, h);
    }
    pub fn layerHandle(self: *const NativeWaylandServer, idx: usize) ?LayerHandle {
        return handleAt(LayerHandle, &self.layer_surfaces, idx);
    }
    pub fn toplevel(self: *NativeWaylandServer, h: ?ToplevelHandle) ?*Toplevel {
        return live(&self.toplevels, h);
    }
    pub fn toplevelHandle(self: *const NativeWaylandServer, idx: usize) ?ToplevelHandle {
        return handleAt(ToplevelHandle, &self.toplevels, idx);
    }

    pub fn surfaceOf(self: *NativeWaylandServer, ci: usize, id: u32) ?SurfaceHandle {
        return self.surfaceHandle(self.surfaceIdxFor(ci, id) orelse return null);
    }

    pub fn keyboardFocus(self: *const NativeWaylandServer) ?SurfaceHandle {
        const h: SurfaceHandle = @bitCast(self.seat.focus);
        return if (self.surface(h) != null) h else null;
    }

    pub fn keyboardClient(self: *const NativeWaylandServer) ?usize {
        const s = self.surface(self.keyboardFocus()) orelse return null;
        return s.client_idx;
    }

    pub fn claimKeyboard(self: *NativeWaylandServer, level: seat_mod.Level, h: ?SurfaceHandle) void {
        self.moveFocus(self.seat.claim(level, SurfaceHandle.bits(h)));
    }

    pub fn syncKeyboardClaims(self: *NativeWaylandServer, exclusive: ?SurfaceHandle, on_demand: ?SurfaceHandle, window: ?SurfaceHandle) void {
        self.moveFocus(self.seat.syncClaims(
            SurfaceHandle.bits(exclusive),
            SurfaceHandle.bits(on_demand),
            SurfaceHandle.bits(window),
        ));
    }

    fn forgetClaims(self: *NativeWaylandServer, h: ?SurfaceHandle) void {
        self.moveFocus(self.seat.forget(SurfaceHandle.bits(h)));
    }

    pub fn setLocked(self: *NativeWaylandServer, on: bool) void {
        self.moveFocus(self.seat.setLocked(on));
    }
    pub fn setSao(self: *NativeWaylandServer, on: bool) void {
        self.moveFocus(self.seat.setSao(on));
    }
    pub fn setOverlay(self: *NativeWaylandServer, on: bool) void {
        self.moveFocus(self.seat.setOverlay(on));
    }

    fn moveFocus(self: *NativeWaylandServer, t: seat_mod.Transition) void {
        const old: SurfaceHandle = @bitCast(t.leave);
        if (t.release) {
            const ci: ?usize = if (self.surface(old)) |s| s.client_idx else null;
            self.release_hook.call(ci);
        }
        // Naming a surface its client destroyed is fatal to the client.
        if (self.surface(old)) |s| self.emitKeyboardLeave(s.client_idx, s.obj_id);
        if (self.surface(@as(SurfaceHandle, @bitCast(t.enter)))) |s| self.emitKeyboardEnter(s.client_idx, s.obj_id);
    }

    fn dropDeadClaims(self: *NativeWaylandServer) void {
        self.dropDeadClaimsWithPopup(null, false);
    }

    fn dropDeadClaimsWithPopup(self: *NativeWaylandServer, popup_fallback: ?SurfaceHandle, replace_popup: bool) void {
        var b = self.seat.beginBatch();
        for ([_]u64{ self.seat.lock_surface, self.seat.popup, self.seat.exclusive, self.seat.on_demand, self.seat.window }) |c| {
            const h: SurfaceHandle = @bitCast(c);
            if (c != 0 and self.surface(h) == null) b.clearSurface(c);
        }
        if (replace_popup) b.setClaim(.popup, SurfaceHandle.bits(popup_fallback));
        b.setClaim(.lock, SurfaceHandle.bits(if (self.lockSurfaceIdx()) |si| self.surfaceHandle(si) else null));
        self.moveFocus(b.commit());
    }

    fn claimLockSurface(self: *NativeWaylandServer) void {
        self.claimKeyboard(.lock, if (self.lockSurfaceIdx()) |si| self.surfaceHandle(si) else null);
    }

    pub fn sendDeleteId(cl: *Client, id: u32) void {
        if (!wire.is_client_id(id)) return;
        var d: WlWriter = .{};
        d.putU32(id);
        cl.queueTx(d.finish(1, 1));
    }

    fn releaseOrphanPool(self: *NativeWaylandServer, pi: u16) void {
        if (pi >= self.pools.len) return;
        const p = &self.pools[pi];
        if (!p.used or !p.orphaned) return;
        for (self.buffers) |b| if (b.used and b.kind == .shm and b.pool_idx == pi) return;
        p.deinit();
    }

    fn reportCommit(self: *NativeWaylandServer, cl: *Client, surface_idx: u16, buffer_obj_id: u32) void {
        if (buffer_obj_id == 0) {
            if (surface_idx < self.surfaces.len) {
                self.surfaces[surface_idx].buf_w = 0;
                self.surfaces[surface_idx].buf_h = 0;
            }
            if (self.commit_hook.func != null) self.commit_hook.call(surface_idx, .none);
            return;
        }
        const ent = cl.findObj(buffer_obj_id) orelse return;
        if (ent.kind != .buffer or ent.slot_idx >= self.buffers.len) return;
        const b = &self.buffers[ent.slot_idx];
        if (!b.used) return;
        if (surface_idx < self.surfaces.len) {
            self.surfaces[surface_idx].buf_w = b.width;
            self.surfaces[surface_idx].buf_h = b.height;
        }
        if (self.commit_hook.func == null) return;
        switch (b.kind) {
            .dmabuf => self.commit_hook.call(surface_idx, .{ .dmabuf = b }),
            .shm => {
                if (b.pool_idx >= self.pools.len or b.width <= 0 or b.height <= 0 or b.stride <= 0) return;
                const bytes = self.pools[b.pool_idx].view() orelse return;
                const need = @as(usize, b.offset) + @as(usize, @intCast(b.stride)) * @as(usize, @intCast(b.height));
                if (need > bytes.len) return;
                self.commit_hook.call(surface_idx, .{ .shm = .{
                    .pixels = bytes[b.offset..need],
                    .format = b.format,
                    .width = b.width,
                    .height = b.height,
                    .stride = b.stride,
                } });
            },
        }
    }

    fn sendDmabufFeedback(self: *NativeWaylandServer, cl: *Client, fid: u32, scanout: bool) void {
        const Entry = extern struct { format: u32, pad: u32 = 0, modifier: u64 = 0 };
        const direct = if (scanout) self.scanout_formats.entries[0..self.scanout_formats.len] else &.{};
        var table: [dmabuf_formats.len + @typeInfo(@FieldType(ScanoutFormats, "entries")).array.len]Entry = undefined;
        for (dmabuf_formats, 0..) |f, i| table[i] = .{ .format = f };
        for (direct, dmabuf_formats.len..) |e, i| table[i] = .{ .format = e.format, .modifier = e.modifier };
        const bytes = std.mem.sliceAsBytes(table[0 .. dmabuf_formats.len + direct.len]);
        const tfd = sgtg2.createSealedMemfd("segel-dmabuf-formats", bytes.len) catch return;
        defer _ = linux.close(tfd);
        _ = linux.write(tfd, bytes.ptr, bytes.len);
        var tw: WlWriter = .{};
        tw.putU32(@intCast(bytes.len));
        _ = cl.sendEventWithFd(tw.finish(fid, 1), tfd);
        const dev = self.dmabufDevice();
        var mw: WlWriter = .{};
        mw.putArray(std.mem.asBytes(&dev));
        cl.queueTx(mw.finish(fid, 2));
        var idx: [table.len]u16 = undefined;
        for (&idx, 0..) |*x, i| x.* = @intCast(i);
        if (direct.len > 0) sendTranche(cl, fid, self.scanout_formats.device, idx[dmabuf_formats.len..][0..direct.len], tranche_flag_scanout);
        sendTranche(cl, fid, dev, idx[0..dmabuf_formats.len], 0);
        var dnw: WlWriter = .{};
        cl.queueTx(dnw.finish(fid, 0));
        _ = cl.flushTx();
    }

    const tranche_flag_scanout: u32 = 1;

    fn sendTranche(cl: *Client, fid: u32, device: u64, formats: []const u16, flags: u32) void {
        var dw: WlWriter = .{};
        dw.putArray(std.mem.asBytes(&device));
        cl.queueTx(dw.finish(fid, 4));
        var fw: WlWriter = .{};
        fw.putArray(std.mem.sliceAsBytes(formats));
        cl.queueTx(fw.finish(fid, 5));
        var flw: WlWriter = .{};
        flw.putU32(flags);
        cl.queueTx(flw.finish(fid, 6));
        var tdw: WlWriter = .{};
        cl.queueTx(tdw.finish(fid, 3));
    }

    pub fn setScanoutSurface(self: *NativeWaylandServer, si: ?u16) usize {
        const was = self.scanout_surface;
        if (was == si) return 0;
        self.scanout_surface = si;
        if (self.scanout_formats.len == 0) return 0;
        var n: usize = 0;
        for ([_]?u16{ was, si }) |which| {
            const i = which orelse continue;
            const s = &self.surfaces[i];
            if (!s.used) continue;
            const cl = &self.clients[s.client_idx];
            for (cl.objects) |o| if (o.used and o.kind == .dmabuf_feedback and o.slot_idx == i and o.surface_gen == s.gen) {
                self.sendDmabufFeedback(cl, o.id, which == si);
                n += 1;
            };
        }
        return n;
    }

    fn dmabufDevice(self: *NativeWaylandServer) u64 {
        if (self.dmabuf_device == 0) {
            var st: linux.Statx = undefined;
            if (linux.errno(linux.statx(linux.AT.FDCWD, "/dev/dri/renderD128", 0, .{ .TYPE = true }, &st)) == .SUCCESS) {
                const ma: u64 = st.rdev_major;
                const mi: u64 = st.rdev_minor;
                self.dmabuf_device = ((ma & 0xfffff000) << 32) | ((ma & 0xfff) << 8) | ((mi & 0xffffff00) << 12) | (mi & 0xff);
            }
        }
        return if (self.dmabuf_device != 0) self.dmabuf_device else self.scanout_formats.device;
    }

    fn bufferSlot(self: *const NativeWaylandServer, cl: *Client, buffer_obj_id: u32) ?u16 {
        const o = cl.findObj(buffer_obj_id) orelse return null;
        return if (o.kind == .buffer and o.slot_idx < self.buffers.len) o.slot_idx else null;
    }

    fn bufferSerial(self: *const NativeWaylandServer, cl: *Client, buffer_obj_id: u32) u64 {
        const o = cl.findObj(buffer_obj_id) orelse return 0;
        return if (o.kind == .buffer and o.slot_idx < self.buffers.len) self.buffers[o.slot_idx].serial else 0;
    }

    fn isShmBuffer(self: *const NativeWaylandServer, cl: *Client, buffer_obj_id: u32) bool {
        const o = cl.findObj(buffer_obj_id) orelse return false;
        return o.kind == .buffer and o.slot_idx < self.buffers.len and self.buffers[o.slot_idx].kind == .shm;
    }

    fn forgetBuffer(self: *NativeWaylandServer, ci: usize, buffer_obj_id: u32) void {
        for (&self.surfaces) |*s| {
            if (!s.used or s.client_idx != ci) continue;
            if (s.held_buffer == buffer_obj_id) {
                s.held_buffer = 0;
                s.held_buffer_slot = null;
            }
            if (s.pending.buffer_obj_id == buffer_obj_id) s.pending.attached = false;
        }
        self.oweNoRelease(ci, buffer_obj_id);
        for (&self.sync_surfaces) |*ss| {
            if (!ss.used or ss.client_idx != ci) continue;
            if (ss.held_commit) |*h| if (h.state.buffer_obj_id == buffer_obj_id) {
                h.state.attached = false;
            };
        }
    }

    fn oweNoRelease(self: *NativeWaylandServer, ci: usize, buffer_obj_id: u32) void {
        for (&self.retired) |*r| if (r.serial != 0 and r.client_idx == ci and r.buffer == buffer_obj_id) {
            r.buffer = 0;
            if (r.point == null) r.* = .{};
        };
    }

    pub fn surfaceDmabuf(self: *const NativeWaylandServer, si: u16) ?u16 {
        if (si >= self.surfaces.len or !self.surfaces[si].used) return null;
        const s = &self.surfaces[si];
        if (s.held_buffer == 0 or s.held_serial == 0) return null;
        if (s.held_buffer_slot) |slot| {
            if (slot < self.buffers.len and self.buffers[slot].used and self.buffers[slot].serial == s.held_serial) return slot;
        }
        for (&self.buffers, 0..) |*b, i| if (b.used and b.serial == s.held_serial) return @intCast(i);
        return null;
    }

    fn retireBuffer(self: *NativeWaylandServer, ci: usize, serial: u64, buffer_obj_id: u32, point: ?SyncPoint) void {
        if (buffer_obj_id == 0 and point == null) return;
        if (self.scanout_hook.onPlane(serial)) for (&self.retired) |*r| if (r.serial == 0) {
            r.* = .{ .serial = serial, .client_idx = @intCast(ci), .buffer = buffer_obj_id, .point = point };
            return;
        };
        self.sendBufferRelease(ci, buffer_obj_id);
        if (point) |sp| self.signalRelease(sp);
    }

    pub fn releaseRetired(self: *NativeWaylandServer) void {
        for (&self.retired) |*r| {
            if (r.serial == 0 or self.scanout_hook.onPlane(r.serial)) continue;
            const was = r.*;
            r.* = .{};
            self.sendBufferRelease(was.client_idx, was.buffer);
            _ = self.clients[was.client_idx].flushTx();
            if (was.point) |sp| self.signalRelease(sp);
        }
    }

    pub fn sendBufferRelease(self: *NativeWaylandServer, ci: usize, buffer_obj_id: u32) void {
        if (ci >= MAX_CLIENTS or !self.clients[ci].used or buffer_obj_id == 0) return;
        const cl = &self.clients[ci];
        const o = cl.findObj(buffer_obj_id) orelse return;
        // The client may have destroyed the buffer and reused its id (a popup's
        // wl_surface): a release there kills it ('message too short').
        if (o.kind != .buffer) return;
        var w: WlWriter = .{};
        cl.queueTx(w.finish(buffer_obj_id, 0));
    }

    pub fn sendSurfaceEnter(self: *NativeWaylandServer, ci: usize, surface_obj_id: u32) void {
        if (ci >= MAX_CLIENTS or !self.clients[ci].used) return;
        const cl = &self.clients[ci];
        for (cl.objects) |o| {
            if (!o.used or o.kind != .output or !self.outputActive(o.slot_idx)) continue;
            sendSurfaceOutput(cl, surface_obj_id, o.id, 0);
        }
    }

    pub fn sendSurfaceLeave(self: *NativeWaylandServer, ci: usize, surface_obj_id: u32) void {
        if (ci >= MAX_CLIENTS or !self.clients[ci].used) return;
        const cl = &self.clients[ci];
        for (cl.objects) |o| {
            if (!o.used or o.kind != .output or !self.outputActive(o.slot_idx)) continue;
            sendSurfaceOutput(cl, surface_obj_id, o.id, 1);
        }
    }

    fn sendSurfaceOutput(cl: *Client, surface_obj_id: u32, out_id: u32, opcode: u16) void {
        var w: WlWriter = .{};
        w.putU32(out_id);
        cl.queueTx(w.finish(surface_obj_id, opcode));
    }

    pub fn outputActive(self: *const NativeWaylandServer, slot: usize) bool {
        return slot == 0 or (slot < MAX_OUTPUTS and self.heads[slot].used);
    }

    pub fn outputGeom(self: *const NativeWaylandServer, slot: usize) [3]i32 {
        if (slot == 0 or slot >= MAX_OUTPUTS) return .{ self.output_w, self.output_h, self.output_scale };
        const hd = &self.heads[slot];
        return .{ hd.w, hd.h, hd.scale };
    }

    pub fn outputLogical(self: *const NativeWaylandServer, slot: usize) [2]i32 {
        const sl = if (self.outputActive(slot)) slot else 0;
        const g = self.outputGeom(sl);
        if (sl == 0 or sl >= MAX_OUTPUTS) {
            const s120: i64 = @max(self.output_scale_120, 120);
            return .{ @intCast(@max(@divTrunc(@as(i64, g[0]) * 120 + @divTrunc(s120, 2), s120), 1)), @intCast(@max(@divTrunc(@as(i64, g[1]) * 120 + @divTrunc(s120, 2), s120), 1)) };
        }
        const s = @max(g[2], 1);
        return .{ @max(@divTrunc(g[0], s), 1), @max(@divTrunc(g[1], s), 1) };
    }

    pub fn outputCount(self: *const NativeWaylandServer) usize {
        var n: usize = 1;
        for (self.heads[1..]) |hd| {
            if (hd.used) n += 1;
        }
        return n;
    }

    fn outputSlotOfName(self: *const NativeWaylandServer, name: u32) ?u16 {
        if (name == GlobalId.output) return 0;
        for (self.heads[1..], 1..) |hd, i| {
            if (hd.used and hd.name == name) return @intCast(i);
        }
        return null;
    }

    fn sendOutputInfo(self: *const NativeWaylandServer, cl: *Client, obj_id: u32, slot: usize, ver: u32) void {
        const g = self.outputGeom(slot);
        var gw: WlWriter = .{};
        gw.putI32(0);
        gw.putI32(0);
        gw.putI32(0);
        gw.putI32(0);
        gw.putI32(0);
        gw.putString("segel");
        gw.putString("native");
        gw.putI32(0);
        cl.queueTx(gw.finish(obj_id, 0));
        var mw: WlWriter = .{};
        mw.putU32(3);
        mw.putI32(g[0]);
        mw.putI32(g[1]);
        mw.putI32(60000);
        cl.queueTx(mw.finish(obj_id, 1));
        if (ver >= 2) {
            var sw: WlWriter = .{};
            sw.putI32(g[2]);
            cl.queueTx(sw.finish(obj_id, 3));
        }
        if (ver >= 4) {
            var nw: WlWriter = .{};
            nw.putString(if (slot == 0) self.primary_label else self.heads[slot].label());
            cl.queueTx(nw.finish(obj_id, 4));
        }
        if (ver >= 2) {
            var dw: WlWriter = .{};
            cl.queueTx(dw.finish(obj_id, 2));
        }
    }

    fn sendXdgOutputInfo(self: *const NativeWaylandServer, cl: *Client, xid: u32, ver: u32, out_id: u32, out_ver: u32, slot: u16) void {
        if (slot == OUTPUT_GONE or !self.outputActive(slot)) return;
        const lg = self.outputLogical(slot);
        var pw: WlWriter = .{};
        pw.putI32(0);
        pw.putI32(0);
        cl.queueTx(pw.finish(xid, 0));
        var sw: WlWriter = .{};
        sw.putI32(lg[0]);
        sw.putI32(lg[1]);
        cl.queueTx(sw.finish(xid, 1));
        if (ver >= 2) {
            const label = if (slot == 0) self.primary_label else self.heads[slot].label();
            var nw: WlWriter = .{};
            nw.putString(label);
            cl.queueTx(nw.finish(xid, 3));
            var dw: WlWriter = .{};
            dw.putString(label);
            cl.queueTx(dw.finish(xid, 4));
        }
        if (ver >= 3) {
            if (out_ver >= 2) {
                var ow: WlWriter = .{};
                cl.queueTx(ow.finish(out_id, 2));
            }
        } else {
            var xw: WlWriter = .{};
            cl.queueTx(xw.finish(xid, 2));
        }
    }

    fn bindOutput(self: *NativeWaylandServer, ci: usize, new_id: u32, slot: u16, ver: u32) void {
        const cl = &self.clients[ci];
        const v = @min(ver, 4);
        if (!cl.addObj(new_id, .output, v, slot)) return;
        self.sendOutputInfo(cl, new_id, slot, v);
        self.enterBoundOutput(ci, new_id, slot);
    }

    fn enterBoundOutput(self: *NativeWaylandServer, ci: usize, obj_id: u32, slot: u16) void {
        _ = obj_id;
        _ = slot;
        for (&self.surfaces, 0..) |*s, i| {
            if (s.used and s.client_idx == ci and s.out_mask != 0) self.applyPresence(@intCast(i));
        }
    }

    fn applyPresence(self: *NativeWaylandServer, idx: u16) void {
        const s = &self.surfaces[idx];
        if (!s.used or s.client_idx >= MAX_CLIENTS) return;
        const cl = &self.clients[s.client_idx];
        if (!cl.used) return;
        var now: u8 = 0;
        for (cl.output_objs[0..cl.output_obj_count]) |slot| {
            const o = cl.objects[slot];
            if (!o.used or o.kind != .output or !self.outputActive(o.slot_idx)) continue;
            const bit = @as(u8, 1) << @intCast(o.slot_idx);
            const want = (s.out_mask & bit) != 0 and ((self.power_off | self.dark) & bit) == 0;
            if (want and (s.entered & bit) == 0) {
                sendSurfaceOutput(cl, s.obj_id, o.id, 0);
            } else if (!want and (s.entered & bit) != 0) {
                sendSurfaceOutput(cl, s.obj_id, o.id, 1);
            }
            if (want) now |= bit;
        }
        s.entered = now;
    }

    pub fn setShown(self: *NativeWaylandServer, idx: u16, on: bool) void {
        self.setShownDepth(idx, on, 0);
    }

    fn setShownDepth(self: *NativeWaylandServer, idx: u16, on: bool, depth: u8) void {
        if (idx >= self.surfaces.len or depth > 4 or !self.surfaces[idx].used) return;
        const mask: u8 = if (on) 0xff else 0;
        const s = &self.surfaces[idx];
        if (on) {
            if (s.held_frame_cb != 0 and s.client_idx < MAX_CLIENTS and self.clients[s.client_idx].used) {
                sendCallbackDone(&self.clients[s.client_idx], s.held_frame_cb, @truncate(s.commit_count * 16));
                _ = self.clients[s.client_idx].flushTx();
            }
            s.held_frame_cb = 0;
        }
        if (self.surfaces[idx].out_mask != mask or (on and !self.surfaces[idx].entered_output)) {
            self.surfaces[idx].out_mask = mask;
            self.surfaces[idx].entered_output = true;
            self.applyPresence(idx);
        }
        for (&self.subsurfaces) |*ss| {
            if (ss.used and ss.parent_surface_idx == idx and ss.surface_idx != idx) self.setShownDepth(ss.surface_idx, on, depth + 1);
        }
    }

    fn enterOnFirstCommit(self: *NativeWaylandServer, idx: u16) void {
        const s = &self.surfaces[idx];
        s.entered_output = true;
        for (self.layer_surfaces) |ls| {
            if (ls.used and ls.surface_idx == idx) {
                s.out_mask = @as(u8, 1) << @intCast(ls.output_slot);
                return self.applyPresence(idx);
            }
        }
        if (self.popupOfSurface(idx) != null) if (self.offsetInRoot(idx)) |off| {
            s.out_mask = self.surfaces[off.root].out_mask;
            if (s.out_mask != 0) return self.applyPresence(idx);
        };
        const lock = if (self.lockSurfaceIdx()) |li| li == idx else false;
        if (self.presence_managed and !lock) return;
        s.out_mask = 0xff;
        self.applyPresence(idx);
    }

    pub fn addOutput(self: *NativeWaylandServer, w: i32, h: i32, scale: i32, label: []const u8) ?usize {
        const slot = for (self.heads[1..], 1..) |hd, i| {
            if (!hd.used) break i;
        } else return null;
        const hd = &self.heads[slot];
        hd.* = .{ .used = true, .name = self.next_output_name, .w = w, .h = h, .scale = @max(scale, 1) };
        self.next_output_name +%= 1;
        hd.label_len = @min(label.len, hd.label_buf.len);
        @memcpy(hd.label_buf[0..hd.label_len], label[0..hd.label_len]);
        for (&self.clients) |*cl| {
            if (!cl.used) continue;
            for (cl.objects) |o| {
                if (o.used and o.kind == .registry) sendRegistryGlobal(cl, o.id, hd.name, "wl_output", 4);
            }
        }
        return slot;
    }

    pub fn removeOutput(self: *NativeWaylandServer, slot: usize) bool {
        if (slot == 0 or slot >= MAX_OUTPUTS or !self.heads[slot].used) return false;
        const name = self.heads[slot].name;
        const bit = @as(u8, 1) << @intCast(slot);
        for (&self.clients, 0..) |*cl, ci| {
            if (!cl.used) continue;
            for (cl.objects) |o| {
                if (!o.used or o.kind != .output or o.slot_idx != slot) continue;
                for (&self.surfaces) |*s| {
                    if (s.used and s.client_idx == ci and (s.entered & bit) != 0) sendSurfaceOutput(cl, s.obj_id, o.id, 1);
                }
            }
            for (cl.objects) |o| {
                if (!o.used or o.kind != .registry) continue;
                var w: WlWriter = .{};
                w.putU32(name);
                cl.queueTx(w.finish(o.id, 1));
            }
            for (&cl.objects) |*o| {
                if (o.used and o.kind == .output and o.slot_idx == slot) o.slot_idx = OUTPUT_GONE;
            }
        }
        for (&self.surfaces) |*s| s.entered &= ~bit;
        for (&self.layer_surfaces) |*ls| {
            if (!ls.used or ls.output_slot != slot or ls.client_idx >= MAX_CLIENTS) continue;
            const cl = &self.clients[ls.client_idx];
            if (!cl.used) continue;
            var w: WlWriter = .{};
            cl.queueTx(w.finish(ls.obj_id, 1));
            ls.output_slot = 0;
            if (ls.surface_idx < self.surfaces.len) self.surfaces[ls.surface_idx].out_mask = 0;
        }
        self.heads[slot] = .{};
        return true;
    }

    pub fn sendXdgPing(self: *NativeWaylandServer, ci: usize) ?u32 {
        if (ci >= MAX_CLIENTS or !self.clients[ci].used) return null;
        const cl = &self.clients[ci];
        const wm_id = cl.findFirstObjOfKind(.xdg_wm_base) orelse return null;
        const ser = self.nextSerial();
        cl.last_ping_serial = ser;
        var w: WlWriter = .{};
        w.putU32(ser);
        cl.queueTx(w.finish(wm_id, 0));
        _ = cl.flushTx();
        return ser;
    }

    pub fn sendToplevelClose(self: *NativeWaylandServer, tl_idx: usize) void {
        if (tl_idx >= MAX_TOPLEVELS or !self.toplevels[tl_idx].used) return;
        const tl = &self.toplevels[tl_idx];
        const cl = &self.clients[tl.client_idx];
        if (!cl.used) return;
        var w: WlWriter = .{};
        cl.queueTx(w.finish(tl.toplevel_id, 1));
        tl.close_sent = true;
        _ = cl.flushTx();
    }

    pub fn surfaceViewOf(self: *const NativeWaylandServer, idx: u16) ?WindowView {
        if (idx >= self.surfaces.len or !self.surfaces[idx].used) return null;
        const s = &self.surfaces[idx];
        return surfaceView(s.current, s.buf_w, s.buf_h);
    }

    pub fn surfaceLogicalSize(self: *const NativeWaylandServer, idx: u16) [2]i32 {
        const v = self.surfaceViewOf(idx) orelse return .{ 0, 0 };
        return .{ @intFromFloat(@floor(v.sw)), @intFromFloat(@floor(v.sh)) };
    }

    fn geomOrigin(self: *const NativeWaylandServer, idx: u16) [2]i32 {
        if (idx >= self.surfaces.len) return .{ 0, 0 };
        const cur = &self.surfaces[idx].current;
        return if (cur.has_window_geom) .{ cur.window_geom.x, cur.window_geom.y } else .{ 0, 0 };
    }

    pub fn popupOfSurface(self: *const NativeWaylandServer, idx: u16) ?usize {
        for (self.popups, 0..) |pp, i| if (pp.used and pp.surface_idx == idx) return i;
        return null;
    }

    fn subsurfaceOf(self: *const NativeWaylandServer, idx: u16) ?usize {
        for (self.subsurfaces, 0..) |ss, i| if (ss.used and ss.surface_idx == idx and ss.parent_surface_idx != idx) return i;
        return null;
    }

    pub fn offsetInRoot(self: *const NativeWaylandServer, idx: u16) ?struct { root: u16, x: i32, y: i32 } {
        var cur = idx;
        var x: i32 = 0;
        var y: i32 = 0;
        var depth: u8 = 0;
        while (depth < 16) : (depth += 1) {
            if (cur >= self.surfaces.len or !self.surfaces[cur].used) return null;
            if (self.popupOfSurface(cur)) |pi| {
                const pp = &self.popups[pi];
                const own = self.geomOrigin(cur);
                const par = self.geomOrigin(pp.parent_surface_idx);
                x += par[0] + pp.x - own[0];
                y += par[1] + pp.y - own[1];
                if (pp.parent_surface_idx == cur) return null;
                cur = pp.parent_surface_idx;
            } else if (self.subsurfaceOf(cur)) |si| {
                const ss = &self.subsurfaces[si];
                x += ss.x;
                y += ss.y;
                cur = ss.parent_surface_idx;
            } else return .{ .root = cur, .x = x, .y = y };
        }
        return null;
    }

    pub fn surfaceTree(self: *const NativeWaylandServer, root: u16, out: []TreeSurface) usize {
        var n: usize = 0;
        n = self.appendSubsurfaces(root, root, false, 0, out, n, 0, .below);
        for (out[0..n]) |*t| t.below = true;
        n = self.appendSubsurfaces(root, root, false, 0, out, n, 0, .above);
        var depth: u8 = 0;
        while (depth < 8) : (depth += 1) {
            for (self.popups, 0..) |pp, pi| {
                if (!pp.used or !pp.configured) continue;
                const off = self.offsetInRoot(pp.surface_idx) orelse continue;
                if (off.root != root or self.popupDepth(pp.surface_idx) != depth + 1) continue;
                if (n >= out.len) return n;
                const sz = self.surfaceLogicalSize(pp.surface_idx);
                if (sz[0] <= 0 or sz[1] <= 0) continue;
                const uv = self.surfaceViewOf(pp.surface_idx).?.uv();
                n = self.appendSubsurfaces(pp.surface_idx, root, true, @intCast(pi), out, n, 0, .below);
                if (n >= out.len) return n;
                out[n] = .{ .surface_idx = pp.surface_idx, .x = off.x, .y = off.y, .w = sz[0], .h = sz[1], .popup = true, .popup_idx = @intCast(pi), .uv = uv };
                n += 1;
                n = self.appendSubsurfaces(pp.surface_idx, root, true, @intCast(pi), out, n, 0, .above);
            }
        }
        return n;
    }

    fn popupDepth(self: *const NativeWaylandServer, idx: u16) u8 {
        var cur = idx;
        var d: u8 = 0;
        while (d < 16) {
            const pi = self.popupOfSurface(cur) orelse return d;
            d += 1;
            cur = self.popups[pi].parent_surface_idx;
        }
        return d;
    }

    fn restack(self: *NativeWaylandServer, ss: *Subsurface, sibling: u16, above: bool) bool {
        if (ss.surface_idx == INERT_SURFACE) return true;
        if (sibling == ss.surface_idx) return false;
        const ref: ?i32 = if (sibling == ss.parent_surface_idx) null else for (&self.subsurfaces) |*o| {
            if (o.used and o.surface_idx == sibling and o.parent_surface_idx == ss.parent_surface_idx) break o.z_order;
        } else return false;
        const over = if (ref) |z| z >= 0 else above;
        const place: i32 = if (over)
            (if (ref) |z| (if (above) z + 1 else z) else 0)
        else
            (if (ref) |z| (if (above) z else z - 1) else -1);
        for (&self.subsurfaces) |*o| {
            if (!o.used or o == ss or o.parent_surface_idx != ss.parent_surface_idx) continue;
            if (over) {
                if (o.z_order >= place) o.z_order += 1;
            } else if (o.z_order <= place) o.z_order -= 1;
        }
        ss.z_order = place;
        return true;
    }

    fn appendSubsurfaces(self: *const NativeWaylandServer, parent: u16, root: u16, popup: bool, popup_idx: u16, out: []TreeSurface, n_in: usize, depth: u8, side: enum { below, above }) usize {
        var n = n_in;
        if (depth > 4) return n;
        var order: [MAX_SUBSURFACES]u16 = undefined;
        var len: usize = 0;
        for (self.subsurfaces, 0..) |ss, i| {
            if (!ss.used or ss.parent_surface_idx != parent or ss.surface_idx == parent) continue;
            if ((ss.z_order < 0) != (side == .below)) continue;
            var at = len;
            while (at > 0 and self.subsurfaces[order[at - 1]].z_order > ss.z_order) : (at -= 1) order[at] = order[at - 1];
            order[at] = @intCast(i);
            len += 1;
        }
        for (order[0..len]) |i| {
            const ss = self.subsurfaces[i];
            n = self.appendSubsurfaces(ss.surface_idx, root, popup, popup_idx, out, n, depth + 1, .below);
            if (n >= out.len) return n;
            const off = self.offsetInRoot(ss.surface_idx) orelse continue;
            if (off.root != root) continue;
            const sz = self.surfaceLogicalSize(ss.surface_idx);
            if (sz[0] > 0 and sz[1] > 0) {
                const uv = self.surfaceViewOf(ss.surface_idx).?.uv();
                out[n] = .{ .surface_idx = ss.surface_idx, .x = off.x, .y = off.y, .w = sz[0], .h = sz[1], .popup = popup, .popup_idx = popup_idx, .uv = uv };
                n += 1;
            }
            n = self.appendSubsurfaces(ss.surface_idx, root, popup, popup_idx, out, n, depth + 1, .above);
        }
        return n;
    }

    fn popupBounds(self: *NativeWaylandServer, pp: *const XdgPopup) ?PopupBox {
        const off = self.offsetInRoot(pp.parent_surface_idx) orelse return null;
        const rb = self.popup_bounds.call(off.root) orelse return null;
        const g = self.geomOrigin(pp.parent_surface_idx);
        return .{ .x = rb.x - off.x - g[0], .y = rb.y - off.y - g[1], .w = rb.w, .h = rb.h };
    }

    pub fn replaceReactivePopups(self: *NativeWaylandServer) void {
        var d: u8 = 1;
        while (d <= 16) : (d += 1) {
            for (&self.popups) |*pp| {
                if (!pp.used or !pp.configured or !pp.positioner.reactive) continue;
                if (self.popupDepth(pp.surface_idx) != d) continue;
                const nb = self.popupBounds(pp);
                if (std.meta.eql(nb, pp.placed_bounds)) continue;
                const cl = &self.clients[pp.client_idx];
                if (!cl.used) continue;
                self.placePopupSlot(pp, pp.positioner);
                self.sendPopupConfigure(cl, pp);
                _ = cl.flushTx();
            }
        }
    }

    fn placePopupSlot(self: *NativeWaylandServer, pp: *XdgPopup, ps: XdgPositioner) void {
        const bounds = self.popupBounds(pp);
        pp.positioner = ps;
        pp.placed_bounds = bounds;
        const b = placePopup(ps, bounds);
        pp.x = b.x;
        pp.y = b.y;
        pp.width = b.w;
        pp.height = b.h;
        self.popup_gen +%= 1;
    }

    fn parentGrabbingPopup(self: *const NativeWaylandServer, start_surface_idx: u16) ?SurfaceHandle {
        var cur = start_surface_idx;
        var depth: u8 = 0;
        while (depth < 16) : (depth += 1) {
            const pi = self.popupOfSurface(cur) orelse return null;
            const o = self.popups[pi];
            if (o.grabbed and !o.done_sent) {
                if (self.surfaceHandle(o.surface_idx)) |h| return h;
            }
            cur = o.parent_surface_idx;
        }
        return null;
    }

    fn popupLetsGo(self: *NativeWaylandServer, pp: XdgPopup) void {
        if (!pp.grabbed) return;
        const h = self.surfaceHandle(pp.surface_idx) orelse return;
        if (self.seat.popup != SurfaceHandle.bits(h)) return;
        self.claimKeyboard(.popup, self.parentGrabbingPopup(pp.parent_surface_idx));
    }

    fn popupGrab(self: *NativeWaylandServer, ci: usize, pp: *XdgPopup) void {
        pp.grabbed = true;
        if (self.keyboardClient() == ci) self.claimKeyboard(.popup, self.surfaceHandle(pp.surface_idx));
    }

    pub fn grabbedPopup(self: *const NativeWaylandServer) ?usize {
        var best: ?usize = null;
        var best_d: u8 = 0;
        for (self.popups, 0..) |pp, i| {
            if (!pp.used or !pp.grabbed or pp.done_sent) continue;
            const d = self.popupDepth(pp.surface_idx);
            if (best == null or d > best_d) {
                best = i;
                best_d = d;
            }
        }
        return best;
    }

    pub fn dismissPopups(self: *NativeWaylandServer, ci: usize) void {
        var d: u8 = 16;
        while (d > 0) : (d -= 1) {
            for (self.popups, 0..) |pp, i| {
                if (pp.used and pp.client_idx == ci and self.popupDepth(pp.surface_idx) == d) self.sendPopupDone(i);
            }
        }
    }

    pub fn popupRoot(self: *const NativeWaylandServer, idx: u16) u16 {
        var cur = idx;
        var d: u8 = 0;
        while (d < 16) : (d += 1) {
            const pi = self.popupOfSurface(cur) orelse return cur;
            cur = self.popups[pi].parent_surface_idx;
        }
        return cur;
    }

    pub fn dismissPopupsOf(self: *NativeWaylandServer, root: u16) void {
        var d: u8 = 16;
        while (d > 0) : (d -= 1) {
            for (self.popups, 0..) |pp, i| {
                if (pp.used and self.popupDepth(pp.surface_idx) == d and self.popupRoot(pp.surface_idx) == root) self.sendPopupDone(i);
            }
        }
    }

    pub fn sendPopupDone(self: *NativeWaylandServer, popup_idx: usize) void {
        if (popup_idx >= MAX_POPUPS or !self.popups[popup_idx].used) return;
        const pp = &self.popups[popup_idx];
        const cl = &self.clients[pp.client_idx];
        if (!cl.used or pp.done_sent) return;
        pp.done_sent = true;
        var w: WlWriter = .{};
        cl.queueTx(w.finish(pp.popup_id, 1));
        _ = cl.flushTx();
        self.popupLetsGo(pp.*);
    }

    pub fn sendLayerSurfaceClosed(self: *NativeWaylandServer, ls_idx: usize) void {
        if (ls_idx >= MAX_LAYER_SURFACES or !self.layer_surfaces[ls_idx].used) return;
        const ls = &self.layer_surfaces[ls_idx];
        const cl = &self.clients[ls.client_idx];
        if (!cl.used) return;
        var w: WlWriter = .{};
        cl.queueTx(w.finish(ls.obj_id, 1));
        _ = cl.flushTx();
    }

    pub fn focusedClientPid(self: *const NativeWaylandServer) u32 {
        return self.clients[self.keyboardClient() orelse return 0].pid;
    }

    fn emitKeyboardEnterObj(self: *NativeWaylandServer, cl: *Client, kbd_id: u32, surface_obj_id: u32) void {
        var w: WlWriter = .{};
        w.putU32(self.nextSerial());
        w.putU32(surface_obj_id);
        w.putU32Array(&.{});
        cl.queueTx(w.finish(kbd_id, 1));
        var mw: WlWriter = .{};
        mw.putU32(self.nextSerial());
        mw.putU32(self.mods_depressed);
        mw.putU32(0);
        mw.putU32(self.mods_locked);
        mw.putU32(0);
        cl.queueTx(mw.finish(kbd_id, 4));
    }

    fn emitKeyboardEnter(self: *NativeWaylandServer, ci: usize, surface_obj_id: u32) void {
        const cl = &self.clients[ci];
        var any = false;
        for (cl.objects) |o| {
            if (!o.used or o.kind != .keyboard) continue;
            var w: WlWriter = .{};
            w.putU32(self.nextSerial());
            w.putU32(surface_obj_id);
            w.putU32Array(&.{});
            cl.queueTx(w.finish(o.id, 1));
            any = true;
        }
        if (any) self.sendKeyboardModifiers(ci, self.mods_depressed, 0, self.mods_locked, 0);
    }

    fn emitKeyboardLeave(self: *NativeWaylandServer, ci: usize, surface_obj_id: u32) void {
        const cl = &self.clients[ci];
        var any = false;
        for (cl.objects) |o| {
            if (!o.used or o.kind != .keyboard) continue;
            var w: WlWriter = .{};
            w.putU32(self.nextSerial());
            w.putU32(surface_obj_id);
            cl.queueTx(w.finish(o.id, 2));
            any = true;
        }
        if (any) _ = cl.flushTx();
    }

    pub fn sendKeyboardKey(self: *NativeWaylandServer, ci: usize, time_ms: u32, key: u32, pressed: bool) void {
        if (ci >= MAX_CLIENTS or !self.clients[ci].used) return;
        self.ensureKeymap(ci, -1);
        self.emitKeyboardKey(ci, time_ms, key, pressed);
    }

    pub fn sendKeyboardModifiers(self: *NativeWaylandServer, ci: usize, depressed: u32, latched: u32, locked: u32, group: u32) void {
        if (ci >= MAX_CLIENTS or !self.clients[ci].used) return;
        self.ensureKeymap(ci, -1);
        self.emitKeyboardModifiers(ci, depressed, latched, locked, group);
    }

    pub const CursorMode = enum(u8) { shape, surface, hidden };

    pub const ActiveCursor = union(enum) {
        hidden,
        shape: u32,
        surface: struct {
            surface_idx: u16,
            hotspot_x: i32,
            hotspot_y: i32,
            logical_w: f32,
            logical_h: f32,
            uv: [4]f32 = .{ 0, 0, 1, 1 },
            commit_count: u64,
        },
    };

    pub fn cursorHiddenBy(self: *const NativeWaylandServer, ci: ?usize) bool {
        const c = ci orelse return false;
        return self.cursor_none_client != null and self.cursor_none_client.? == c;
    }

    pub fn activeCursor(self: *const NativeWaylandServer, ci: ?usize) ActiveCursor {
        const c = ci orelse return .{ .shape = 1 };
        if (self.cursorHiddenBy(c)) return .hidden;
        if (self.cursor_mode == .surface and self.cursor_surface_client != null and self.cursor_surface_client.? == c) {
            if (self.cursor_surface_idx) |sidx| {
                if (self.surfaceViewOf(sidx)) |v| {
                    return .{ .surface = .{
                        .surface_idx = sidx,
                        .hotspot_x = self.cursor_hotspot_x,
                        .hotspot_y = self.cursor_hotspot_y,
                        .logical_w = v.sw,
                        .logical_h = v.sh,
                        .uv = v.uv(),
                        .commit_count = self.surfaces[sidx].commit_count,
                    } };
                }
            }
        }
        if (self.cursor_shape_client != null and self.cursor_shape_client.? == c) {
            return .{ .shape = self.cursor_shape };
        }
        return .{ .shape = 1 };
    }

    pub fn pointerClient(self: *const NativeWaylandServer) ?usize {
        const s = self.surface(self.pointer_focus) orelse return null;
        return s.client_idx;
    }

    pub fn movePointerFocus(self: *NativeWaylandServer, h: ?SurfaceHandle, sx: f32, sy: f32) void {
        if (SurfaceHandle.eql(h, self.pointer_focus)) return;
        // A surface the client destroyed (a closed menu under the pointer)
        // gets no leave: naming a dead object is fatal to the client.
        if (self.surface(self.pointer_focus)) |s| self.emitPointerLeave(s.client_idx, s.obj_id);
        self.pointer_focus = h;
        if (self.surface(h)) |s| self.emitPointerEnter(s.client_idx, s.obj_id, sx, sy);
    }

    fn emitPointerEnter(self: *NativeWaylandServer, ci: usize, surface_obj_id: u32, sx: f32, sy: f32) void {
        const cl = &self.clients[ci];
        const ptr_id = cl.findFirstObjOfKind(.pointer) orelse return;
        if (self.cursorHiddenBy(ci)) self.cursor_none_client = null;
        if (self.cursor_surface_client == null or self.cursor_surface_client.? != ci) {
            self.cursor_mode = .shape;
            self.cursor_surface_idx = null;
            self.cursor_surface_client = null;
        }
        if (self.cursor_shape_client == null or self.cursor_shape_client.? != ci) {
            self.cursor_shape = 1;
            self.cursor_shape_client = null;
        }
        var w: WlWriter = .{};
        w.putU32(self.nextSerial());
        w.putU32(surface_obj_id);
        w.putFixed(sx);
        w.putFixed(sy);
        cl.queueTx(w.finish(ptr_id, 0));
        self.sendPointerFrame(ci);
    }

    fn emitPointerLeave(self: *NativeWaylandServer, ci: usize, surface_obj_id: u32) void {
        const cl = &self.clients[ci];
        const ptr_id = cl.findFirstObjOfKind(.pointer) orelse return;
        var w: WlWriter = .{};
        w.putU32(self.nextSerial());
        w.putU32(surface_obj_id);
        cl.queueTx(w.finish(ptr_id, 1));
        self.sendPointerFrame(ci);
    }

    pub fn sendPointerMotion(self: *NativeWaylandServer, ci: usize, time_ms: u32, sx: f32, sy: f32) void {
        if (ci >= MAX_CLIENTS or !self.clients[ci].used) return;
        const cl = &self.clients[ci];
        const ptr_id = cl.findFirstObjOfKind(.pointer) orelse return;
        var w: WlWriter = .{};
        w.putU32(time_ms);
        w.putFixed(sx);
        w.putFixed(sy);
        cl.queueTx(w.finish(ptr_id, 2));
        self.sendPointerFrame(ci);
    }

    pub fn sendPointerButton(self: *NativeWaylandServer, ci: usize, time_ms: u32, button: u32, pressed: bool) void {
        if (ci >= MAX_CLIENTS or !self.clients[ci].used) return;
        const cl = &self.clients[ci];
        const ptr_id = cl.findFirstObjOfKind(.pointer) orelse return;
        var w: WlWriter = .{};
        w.putU32(self.nextSerial());
        w.putU32(time_ms);
        w.putU32(button);
        w.putU32(if (pressed) 1 else 0);
        cl.queueTx(w.finish(ptr_id, 3));
        self.sendPointerFrame(ci);
    }

    pub fn sendPointerAxis(self: *NativeWaylandServer, ci: usize, time_ms: u32, axis: u32, value: f32) void {
        if (ci >= MAX_CLIENTS or !self.clients[ci].used) return;
        const cl = &self.clients[ci];
        const ptr_id = cl.findFirstObjOfKind(.pointer) orelse return;
        var w: WlWriter = .{};
        w.putU32(time_ms);
        w.putU32(axis);
        w.putFixed(value);
        cl.queueTx(w.finish(ptr_id, 4));
        self.sendPointerFrame(ci);
    }

    pub fn sendPointerAxisBundle(
        self: *NativeWaylandServer,
        ci: usize,
        time_ms: u32,
        source: u32,
        natural: bool,
        dx: f32,
        dy: f32,
        v120_x: i32,
        v120_y: i32,
    ) void {
        if (ci >= MAX_CLIENTS or !self.clients[ci].used) return;
        if (dx == 0 and dy == 0 and v120_x == 0 and v120_y == 0) return;
        const cl = &self.clients[ci];
        const ptr = for (cl.objects) |o| {
            if (o.used and o.kind == .pointer) break o;
        } else return;

        if (ptr.version >= 5) {
            var sw: WlWriter = .{};
            sw.putU32(source);
            cl.queueTx(sw.finish(ptr.id, 6));
        }
        const rel_dir: u32 = if (natural) 1 else 0;
        if (dy != 0 or v120_y != 0) {
            if (ptr.version >= 9) {
                var dw: WlWriter = .{};
                dw.putU32(0);
                dw.putU32(rel_dir);
                cl.queueTx(dw.finish(ptr.id, 10));
            }
            if (source == 0 and v120_y != 0) {
                if (ptr.version >= 8) {
                    var vw: WlWriter = .{};
                    vw.putU32(0);
                    vw.putI32(v120_y);
                    cl.queueTx(vw.finish(ptr.id, 9));
                } else if (ptr.version >= 5) {
                    const disc = @divTrunc(v120_y, 120);
                    if (disc != 0) {
                        var dw: WlWriter = .{};
                        dw.putU32(0);
                        dw.putI32(disc);
                        cl.queueTx(dw.finish(ptr.id, 8));
                    }
                }
            }
            var aw: WlWriter = .{};
            aw.putU32(time_ms);
            aw.putU32(0);
            aw.putFixed(dy);
            cl.queueTx(aw.finish(ptr.id, 4));
        }
        if (dx != 0 or v120_x != 0) {
            if (ptr.version >= 9) {
                var dw: WlWriter = .{};
                dw.putU32(1);
                dw.putU32(rel_dir);
                cl.queueTx(dw.finish(ptr.id, 10));
            }
            if (source == 0 and v120_x != 0) {
                if (ptr.version >= 8) {
                    var vw: WlWriter = .{};
                    vw.putU32(1);
                    vw.putI32(v120_x);
                    cl.queueTx(vw.finish(ptr.id, 9));
                } else if (ptr.version >= 5) {
                    const disc = @divTrunc(v120_x, 120);
                    if (disc != 0) {
                        var dw: WlWriter = .{};
                        dw.putU32(1);
                        dw.putI32(disc);
                        cl.queueTx(dw.finish(ptr.id, 8));
                    }
                }
            }
            var aw: WlWriter = .{};
            aw.putU32(time_ms);
            aw.putU32(1);
            aw.putFixed(dx);
            cl.queueTx(aw.finish(ptr.id, 4));
        }
        self.sendPointerFrame(ci);
    }

    pub fn sendPointerAxisStopBundle(
        self: *NativeWaylandServer,
        ci: usize,
        time_ms: u32,
        source: u32,
        vertical: bool,
        horizontal: bool,
    ) void {
        if (ci >= MAX_CLIENTS or !self.clients[ci].used) return;
        if (!vertical and !horizontal) return;
        const cl = &self.clients[ci];
        const ptr = for (cl.objects) |o| {
            if (o.used and o.kind == .pointer) break o;
        } else return;
        if (ptr.version < 5) return;

        var sw: WlWriter = .{};
        sw.putU32(source);
        cl.queueTx(sw.finish(ptr.id, 6));
        if (vertical) {
            var w: WlWriter = .{};
            w.putU32(time_ms);
            w.putU32(0);
            cl.queueTx(w.finish(ptr.id, 7));
        }
        if (horizontal) {
            var w: WlWriter = .{};
            w.putU32(time_ms);
            w.putU32(1);
            cl.queueTx(w.finish(ptr.id, 7));
        }
        self.sendPointerFrame(ci);
    }

    pub fn sendPointerFrame(self: *NativeWaylandServer, ci: usize) void {
        if (ci >= MAX_CLIENTS or !self.clients[ci].used) return;
        const cl = &self.clients[ci];
        for (cl.objects) |o| if (o.used and o.kind == .pointer) {
            // wl_pointer.frame = opcode 5, since v5 (an older client has no listener for it).
            if (o.version >= 5) {
                var w: WlWriter = .{};
                cl.queueTx(w.finish(o.id, 5));
            }
            break;
        };
        _ = cl.flushTx();
    }

    pub fn sendSelectionToClient(self: *NativeWaylandServer, ci: usize) void {
        if (ci >= MAX_CLIENTS or !self.clients[ci].used) return;
        const cl = &self.clients[ci];
        const dd_id = cl.findFirstObjOfKind(.data_device) orelse return;
        self.sendOffer(ci, dd_id, .core, .clipboard, 5);
        _ = cl.flushTx();
    }

    fn selectionPtr(self: *NativeWaylandServer, which: Selection) *?u16 {
        return switch (which) {
            .clipboard => &self.selection_source_idx,
            .primary => &self.primary_source_idx,
        };
    }

    pub fn setSelection(self: *NativeWaylandServer, which: Selection, src_idx: ?u16) void {
        const slot = self.selectionPtr(which);
        if (slot.*) |old| {
            if (src_idx == null or old != src_idx.?) {
                if (old == INTERNAL_CLIPBOARD_SOURCE) {
                    self.freeInternalClipboard();
                } else {
                    self.sendSourceCancelled(old);
                }
            }
        }
        slot.* = src_idx;
        self.broadcastSelection(which);
        if (which == .clipboard) self.onClipboardSelectionChanged(src_idx);
    }

    fn freeInternalClipboard(self: *NativeWaylandServer) void {
        if (self.internal_clip_buf) |b| {
            std.heap.c_allocator.free(b);
            self.internal_clip_buf = null;
        }
    }

    pub fn setInternalClipboard(self: *NativeWaylandServer, text: []const u8) bool {
        if (text.len > limits.clipboard_bytes_max) return false;
        const copy = std.heap.c_allocator.dupe(u8, text) catch return false;
        self.cancelClipRead();
        if (self.selection_source_idx) |old| {
            if (old != INTERNAL_CLIPBOARD_SOURCE) self.sendSourceCancelled(old);
        }
        self.freeInternalClipboard();
        self.internal_clip_buf = copy;
        self.selection_source_idx = INTERNAL_CLIPBOARD_SOURCE;
        self.broadcastSelection(.clipboard);
        return true;
    }

    pub fn clearClipboard(self: *NativeWaylandServer) void {
        self.setSelection(.clipboard, null);
    }

    pub fn clipReadActive(self: *const NativeWaylandServer) bool {
        if (self.clip_read_fd >= 0) return true;
        for (self.clip_writes) |cw| if (cw.fd >= 0) return true;
        return false;
    }

    /// Returns the latest completed clipboard capture or clear event.
    /// When `.text` is returned, caller owns the slice and must free it with `std.heap.c_allocator.free`.
    pub fn takeClipEvent(self: *NativeWaylandServer) ClipEvent {
        if (self.clip_ready_buf) |b| {
            self.clip_ready_buf = null;
            self.clip_cleared = false;
            return .{ .text = b };
        }
        if (self.clip_cleared) {
            self.clip_cleared = false;
            return .cleared;
        }
        return .none;
    }

    fn cancelClipRead(self: *NativeWaylandServer) void {
        if (self.clip_read_fd >= 0) {
            _ = linux.close(self.clip_read_fd);
            self.clip_read_fd = -1;
        }
        self.clip_read_buf.deinit(std.heap.c_allocator);
        self.clip_read_buf = .empty;
        self.clip_read_overflow = false;
        self.clip_read_start_ms = 0;
    }

    fn pickTextMime(src: *const DataSource) ?[]const u8 {
        for (0..src.mime_count) |i| {
            if (std.ascii.eqlIgnoreCase(src.mimeAt(i), "x-kde-passwordManagerHint")) return null;
        }
        const preferred = [_][]const u8{
            "text/plain;charset=utf-8",
            "UTF8_STRING",
            "text/plain",
            "TEXT",
            "STRING",
        };
        for (preferred) |want| {
            for (0..src.mime_count) |i| {
                if (std.mem.eql(u8, src.mimeAt(i), want)) return src.mimeAt(i);
            }
        }
        return null;
    }

    fn onClipboardSelectionChanged(self: *NativeWaylandServer, src_idx: ?u16) void {
        if (!self.capture_clipboard) return;
        self.cancelClipRead();
        const si = src_idx orelse {
            if (self.clip_ready_buf) |b| {
                std.heap.c_allocator.free(b);
                self.clip_ready_buf = null;
            }
            self.clip_cleared = true;
            return;
        };
        if (si == INTERNAL_CLIPBOARD_SOURCE) return;
        if (si >= self.data_sources.len or !self.data_sources[si].used) return;
        const src = &self.data_sources[si];
        const mime = pickTextMime(src) orelse return;
        const owner = &self.clients[src.client_idx];
        if (!owner.used) return;
        var fds: [2]i32 = .{ -1, -1 };
        if (@as(isize, @bitCast(linux.pipe2(&fds, .{ .NONBLOCK = true, .CLOEXEC = true }))) < 0) return;
        var sw: WlWriter = .{};
        sw.putString(mime);
        const sent = owner.sendEventWithFd(sw.finish(src.obj_id, src.family.sendOpcode()), fds[1]);
        _ = linux.close(fds[1]);
        if (!sent) {
            _ = linux.close(fds[0]);
            return;
        }
        _ = owner.flushTx();
        self.clip_read_fd = fds[0];
        self.clip_read_overflow = false;
        self.clip_read_start_ms = self.now_ms;
    }

    fn pumpClipRead(self: *NativeWaylandServer) void {
        if (self.clip_read_fd < 0) return;
        var tmp: [8192]u8 = undefined;
        while (true) {
            const rc = linux.read(self.clip_read_fd, &tmp, tmp.len);
            const err = linux.errno(rc);
            if (err == .INTR) continue;
            if (err == .AGAIN) {
                if (self.now_ms > 0 and self.clip_read_start_ms > 0 and self.now_ms - self.clip_read_start_ms > 2000) {
                    self.cancelClipRead();
                }
                return;
            }
            if (err != .SUCCESS) {
                self.cancelClipRead();
                return;
            }
            if (rc == 0) {
                _ = linux.close(self.clip_read_fd);
                self.clip_read_fd = -1;
                if (!self.clip_read_overflow and self.clip_read_buf.items.len > 0 and std.unicode.utf8ValidateSlice(self.clip_read_buf.items)) {
                    if (self.clip_ready_buf) |old| std.heap.c_allocator.free(old);
                    self.clip_ready_buf = self.clip_read_buf.toOwnedSlice(std.heap.c_allocator) catch null;
                    self.clip_cleared = false;
                }
                self.clip_read_buf.deinit(std.heap.c_allocator);
                self.clip_read_buf = .empty;
                self.clip_read_overflow = false;
                self.clip_read_start_ms = 0;
                return;
            }
            if (self.clip_read_buf.items.len + rc > limits.clipboard_bytes_max) {
                self.clip_read_overflow = true;
                self.cancelClipRead();
                return;
            }
            self.clip_read_buf.appendSlice(std.heap.c_allocator, tmp[0..rc]) catch {
                self.cancelClipRead();
                return;
            };
        }
    }

    fn pumpClipWrites(self: *NativeWaylandServer) void {
        for (&self.clip_writes) |*cw| {
            if (cw.fd < 0) continue;
            const data = cw.data orelse {
                _ = linux.close(cw.fd);
                cw.* = .{};
                continue;
            };
            while (cw.offset < data.len) {
                const rc = linux.write(cw.fd, data.ptr + cw.offset, data.len - cw.offset);
                const err = linux.errno(rc);
                if (err == .INTR) continue;
                if (err == .AGAIN) break;
                if (err != .SUCCESS or rc == 0) {
                    cw.offset = data.len;
                    break;
                }
                cw.offset += rc;
            }
            if (cw.offset >= data.len) {
                _ = linux.close(cw.fd);
                std.heap.c_allocator.free(data);
                cw.* = .{};
            }
        }
    }

    fn sendSourceCancelled(self: *NativeWaylandServer, idx: u16) void {
        if (idx >= self.data_sources.len or !self.data_sources[idx].used) return;
        const src = &self.data_sources[idx];
        const owner = &self.clients[src.client_idx];
        if (!owner.used) return;
        var w: WlWriter = .{};
        owner.queueTx(w.finish(src.obj_id, src.family.cancelledOpcode()));
        _ = owner.flushTx();
    }

    fn forgetSource(self: *NativeWaylandServer, idx: u16) void {
        inline for (.{ Selection.clipboard, Selection.primary }) |which| {
            if (self.selectionPtr(which).* == idx) {
                self.selectionPtr(which).* = null;
                self.broadcastSelection(which);
            }
        }
        if (self.dnd.phase != .idle and self.dnd.source_idx == idx) {
            self.dnd.source_idx = null;
            self.dndCancel();
        }
    }

    pub fn dndActive(self: *const NativeWaylandServer) bool {
        return self.dnd.phase == .dragging;
    }

    fn dndSourceActions(self: *const NativeWaylandServer) u32 {
        const si = self.dnd.source_idx orelse return dnd_core.action_none;
        if (si >= self.data_sources.len or !self.data_sources[si].used) return dnd_core.action_none;
        const ds = &self.data_sources[si];
        return if (ds.dnd_actions_set) @as(u32, ds.dnd_actions) else dnd_core.action_copy;
    }

    fn dndSourceVersion(self: *NativeWaylandServer) u32 {
        const si = self.dnd.source_idx orelse return 1;
        if (si >= self.data_sources.len or !self.data_sources[si].used) return 1;
        const ds = &self.data_sources[si];
        const cl = &self.clients[ds.client_idx];
        if (!cl.used) return 1;
        return if (cl.findObj(ds.obj_id)) |o| o.version else 1;
    }

    fn dndSendSourceTarget(self: *NativeWaylandServer, mime: ?[]const u8) void {
        const si = self.dnd.source_idx orelse return;
        if (si >= self.data_sources.len or !self.data_sources[si].used) return;
        const ds = &self.data_sources[si];
        const owner = &self.clients[ds.client_idx];
        if (!owner.used) return;
        var w: WlWriter = .{};
        w.putNullableString(mime);
        owner.queueTx(w.finish(ds.obj_id, 0));
        _ = owner.flushTx();
    }

    fn dndSendSourceAction(self: *NativeWaylandServer, action: u32) void {
        const si = self.dnd.source_idx orelse return;
        if (si >= self.data_sources.len or !self.data_sources[si].used) return;
        if (self.dndSourceVersion() < 3) return;
        const ds = &self.data_sources[si];
        const owner = &self.clients[ds.client_idx];
        if (!owner.used) return;
        var w: WlWriter = .{};
        w.putU32(action);
        owner.queueTx(w.finish(ds.obj_id, 5));
        _ = owner.flushTx();
    }

    fn dndSendSourceEvent(self: *NativeWaylandServer, opcode: u16, min_ver: u32) void {
        const si = self.dnd.source_idx orelse return;
        if (si >= self.data_sources.len or !self.data_sources[si].used) return;
        if (self.dndSourceVersion() < min_ver) return;
        const ds = &self.data_sources[si];
        const owner = &self.clients[ds.client_idx];
        if (!owner.used) return;
        var w: WlWriter = .{};
        owner.queueTx(w.finish(ds.obj_id, opcode));
        _ = owner.flushTx();
    }

    fn dndLeaveTarget(self: *NativeWaylandServer) void {
        if (self.dnd.target_client) |tci| {
            if (tci < MAX_CLIENTS and self.clients[tci].used and self.dnd.target_dev_id != 0) {
                var lw: WlWriter = .{};
                self.clients[tci].queueTx(lw.finish(self.dnd.target_dev_id, 2));
                _ = self.clients[tci].flushTx();
            }
        }
        if (self.dnd.target_offer_idx) |oi| {
            if (oi < self.data_offers.len and self.data_offers[oi].used) {
                const do = &self.data_offers[oi];
                if (do.client_idx < MAX_CLIENTS and self.clients[do.client_idx].used) {
                    if (self.clients[do.client_idx].findObj(do.obj_id)) |o| o.slot_idx = inert_slot;
                }
                do.* = .{};
            }
        }
        self.dnd.target_surface = null;
        self.dnd.target_client = null;
        self.dnd.target_dev_id = 0;
        self.dnd.target_offer_idx = null;
        self.dnd.target_actions = 0;
        self.dnd.target_preferred = 0;
        self.dnd.target_accepted = false;
        self.dnd.chosen_action = dnd_core.action_none;
    }

    fn dndUpdateAction(self: *NativeWaylandServer, offer_idx: u16) void {
        if (offer_idx >= self.data_offers.len or !self.data_offers[offer_idx].used) return;
        const do = &self.data_offers[offer_idx];
        const src_actions = self.dndSourceActions();
        const chosen = dnd_core.negotiate_action(src_actions, self.dnd.target_actions, self.dnd.target_preferred);
        if (chosen != self.dnd.chosen_action) {
            self.dnd.chosen_action = chosen;
            const tcl = &self.clients[do.client_idx];
            if (tcl.used) {
                const over = if (tcl.findObj(do.obj_id)) |o| o.version else 1;
                if (over >= 3) {
                    var ow: WlWriter = .{};
                    ow.putU32(chosen);
                    tcl.queueTx(ow.finish(do.obj_id, 2));
                    _ = tcl.flushTx();
                }
            }
            self.dndSendSourceAction(chosen);
        }
    }

    pub noinline fn dndMotion(self: *NativeWaylandServer, over: ?SurfaceHandle, time_ms: u32, sx: f32, sy: f32) void {
        if (self.dnd.phase != .dragging) return;
        var w: WlWriter = .{};
        if (!SurfaceHandle.eql(over, self.dnd.target_surface)) {
            self.dndLeaveTarget();
            self.dnd.target_surface = over;
            const s = self.surface(over) orelse {
                self.dndSendSourceTarget(null);
                return;
            };
            const tci = s.client_idx;
            const tcl = &self.clients[tci];
            if (!tcl.used) {
                self.dndSendSourceTarget(null);
                return;
            }
            const dd_id = tcl.findFirstObjOfKind(.data_device) orelse {
                self.dndSendSourceTarget(null);
                return;
            };
            var offer_id: u32 = 0;
            var offer_slot: ?u16 = null;
            if (self.dnd.source_idx) |si| {
                if (si < self.data_sources.len and self.data_sources[si].used) {
                    const src = &self.data_sources[si];
                    const oid = tcl.allocServerId();
                    for (&self.data_offers, 0..) |*do, oi| {
                        if (!do.used) {
                            do.* = .{
                                .used = true,
                                .client_idx = @intCast(tci),
                                .obj_id = oid,
                                .source_idx = si,
                                .family = .core,
                                .dev_id = dd_id,
                            };
                            offer_slot = @intCast(oi);
                            break;
                        }
                    }
                    if (offer_slot) |os| {
                        const dev_ver = if (tcl.findObj(dd_id)) |o| o.version else 1;
                        if (tcl.addObj(oid, .data_offer, dev_ver, os)) {
                            offer_id = oid;
                            w.pos = 8;
                            w.putU32(oid);
                            tcl.queueTx(w.finish(dd_id, 0));
                            for (0..src.mime_count) |mi| {
                                w.pos = 8;
                                w.putString(src.mimeAt(mi));
                                tcl.queueTx(w.finish(oid, 0));
                            }
                            if (dev_ver >= 3) {
                                w.pos = 8;
                                w.putU32(self.dndSourceActions());
                                tcl.queueTx(w.finish(oid, 1));
                            }
                        } else {
                            self.data_offers[os] = .{};
                            offer_slot = null;
                        }
                    }
                }
            }
            self.dnd.target_client = @intCast(tci);
            self.dnd.target_dev_id = dd_id;
            self.dnd.target_offer_idx = offer_slot;
            w.pos = 8;
            w.putU32(self.nextSerial());
            w.putU32(s.obj_id);
            w.putFixed(sx);
            w.putFixed(sy);
            w.putU32(offer_id);
            tcl.queueTx(w.finish(dd_id, 1));
            _ = tcl.flushTx();
        } else if (self.dnd.target_client) |tci| {
            if (tci < MAX_CLIENTS and self.clients[tci].used and self.dnd.target_dev_id != 0) {
                w.pos = 8;
                w.putU32(time_ms);
                w.putFixed(sx);
                w.putFixed(sy);
                self.clients[tci].queueTx(w.finish(self.dnd.target_dev_id, 3));
                _ = self.clients[tci].flushTx();
            }
        }
    }

    pub noinline fn dndDrop(self: *NativeWaylandServer) void {
        if (self.dnd.phase != .dragging) return;
        const accepted = self.dnd.target_offer_idx != null and self.dnd.target_accepted;
        const has_target = self.dnd.target_client != null and self.dnd.target_dev_id != 0;
        const src_v3 = self.dndSourceVersion() >= 3;
        if (dnd_core.can_drop(self.dnd.phase, has_target, accepted, self.dnd.chosen_action, src_v3)) {
            self.dnd.phase = dnd_core.step_dnd(self.dnd.phase, .drop_ok);
            const tci = self.dnd.target_client.?;
            if (tci < MAX_CLIENTS and self.clients[tci].used) {
                var dw: WlWriter = .{};
                self.clients[tci].queueTx(dw.finish(self.dnd.target_dev_id, 4));
                _ = self.clients[tci].flushTx();
            }
            self.dndSendSourceEvent(3, 3); // dnd_drop_performed
            // For v1/v2 offers (no finish request), complete immediately after drop.
            const offer_ver: u32 = if (self.dnd.target_offer_idx) |oi| blk: {
                const do = &self.data_offers[oi];
                const tcl = &self.clients[do.client_idx];
                break :blk if (tcl.used) (if (tcl.findObj(do.obj_id)) |o| o.version else 1) else 1;
            } else 1;
            if (offer_ver < 3) {
                self.dndSendSourceEvent(4, 3); // dnd_finished
                self.dnd = .{};
            }
        } else {
            self.dndCancel();
        }
    }

    pub fn dndCancel(self: *NativeWaylandServer) void {
        if (self.dnd.phase == .idle) return;
        const was_dragging = self.dnd.phase == .dragging;
        if (was_dragging) {
            self.dndLeaveTarget();
        } else if (self.dnd.target_offer_idx) |oi| {
            if (oi < self.data_offers.len and self.data_offers[oi].used) {
                const do = &self.data_offers[oi];
                if (do.client_idx < MAX_CLIENTS and self.clients[do.client_idx].used) {
                    if (self.clients[do.client_idx].findObj(do.obj_id)) |o| o.slot_idx = inert_slot;
                }
                do.* = .{};
            }
        }
        if (self.dnd.source_idx) |si| {
            self.sendSourceCancelled(si);
        }
        self.dnd = .{};
        self.dnd.phase = dnd_core.step_dnd(.idle, .cancel);
    }

    fn broadcastSelection(self: *NativeWaylandServer, which: Selection) void {
        for (&self.clients, 0..) |*cl, ci| {
            if (!cl.used) continue;
            var i: usize = 0;
            while (i < MAX_OBJECTS) : (i += 1) {
                const o = cl.objects[i];
                if (!o.used) continue;
                switch (o.kind) {
                    .data_device => if (which == .clipboard) self.sendOffer(ci, o.id, .core, which, 5),
                    .primary_selection_device => if (which == .primary) self.sendOffer(ci, o.id, .primary, which, 1),
                    .data_control_device => {
                        if (which == .clipboard) self.sendOffer(ci, o.id, .wlr_control, which, 1);
                        if (which == .primary and o.version >= 2) self.sendOffer(ci, o.id, .wlr_control, which, 3);
                    },
                    .ext_data_control_device => self.sendOffer(ci, o.id, .ext_control, which, if (which == .clipboard) 1 else 3),
                    else => {},
                }
            }
            _ = cl.flushTx();
        }
    }

    /// Always sends a selection event (or null offer): a fresh device waiting for one hangs (wl-paste).
    fn sendOffer(self: *NativeWaylandServer, ci: usize, dev_id: u32, family: SelectionFamily, which: Selection, sel_opcode: u16) void {
        const cl = &self.clients[ci];
        self.retireOffers(ci, dev_id, which);
        const src_idx = self.selectionPtr(which).*;
        const is_internal = (which == .clipboard and src_idx == INTERNAL_CLIPBOARD_SOURCE and self.internal_clip_buf != null);
        const src: ?*DataSource = if (is_internal) null else if (src_idx) |si| (if (si < self.data_sources.len and self.data_sources[si].used) &self.data_sources[si] else null) else null;
        if (!is_internal and src == null) return sendNullSelection(cl, dev_id, sel_opcode);
        const offer_id = cl.allocServerId();
        var offer_slot: ?u16 = null;
        for (&self.data_offers, 0..) |*do, oi| {
            if (!do.used) {
                do.* = .{ .used = true, .client_idx = @intCast(ci), .obj_id = offer_id, .source_idx = src_idx.?, .family = family, .dev_id = dev_id, .which = which };
                offer_slot = @intCast(oi);
                break;
            }
        }
        const os = offer_slot orelse return sendNullSelection(cl, dev_id, sel_opcode);
        const dev_ver = if (cl.findObj(dev_id)) |o| o.version else 1;
        if (!cl.addObj(offer_id, family.offerKind(), dev_ver, os)) {
            self.data_offers[os] = .{};
            return sendNullSelection(cl, dev_id, sel_opcode);
        }
        var dw: WlWriter = .{};
        dw.putU32(offer_id);
        cl.queueTx(dw.finish(dev_id, 0));
        if (is_internal) {
            for (internal_clip_mimes) |mime| {
                var ow: WlWriter = .{};
                ow.putString(mime);
                cl.queueTx(ow.finish(offer_id, 0));
            }
        } else {
            for (0..src.?.mime_count) |mi| {
                var ow: WlWriter = .{};
                ow.putString(src.?.mimeAt(mi));
                cl.queueTx(ow.finish(offer_id, 0));
            }
        }
        var sw: WlWriter = .{};
        sw.putU32(offer_id);
        cl.queueTx(sw.finish(dev_id, sel_opcode));
    }

    fn sendNullSelection(cl: *Client, dev_id: u32, sel_opcode: u16) void {
        var nw: WlWriter = .{};
        nw.putU32(0);
        cl.queueTx(nw.finish(dev_id, sel_opcode));
    }

    fn retireOffers(self: *NativeWaylandServer, ci: usize, dev_id: u32, which: Selection) void {
        const cl = &self.clients[ci];
        for (&self.data_offers) |*do| if (do.used and do.client_idx == ci and do.dev_id == dev_id and do.which == which) {
            if (cl.findObj(do.obj_id)) |o| o.slot_idx = inert_slot;
            do.* = .{};
        };
    }

    fn inertOfferRequest(cl: *Client, obj_id: u32, receive: bool, destroy: bool) void {
        if (receive) if (cl.takeRxFd()) |fd| {
            _ = linux.close(fd);
        };
        if (destroy) destroyObj(cl, obj_id);
    }

    pub fn screencopyPending(self: *const NativeWaylandServer) bool {
        for (&self.screencopy_frames) |*sf| if (sf.used and sf.copy_pending) return true;
        return false;
    }

    pub fn completeScreencopy(self: *NativeWaylandServer, px: ?[]const u32, w: u32, h: u32, ts_ns: u64) void {
        for (&self.screencopy_frames) |*sf| {
            if (!sf.used or !sf.copy_pending) continue;
            sf.copy_pending = false;
            const cl = &self.clients[sf.client_idx];
            if (!cl.used) {
                sf.* = .{};
                continue;
            }
            const filled = if (px) |p| self.fillScreencopy(sf, p, w, h) else false;
            if (filled) {
                var fw: WlWriter = .{};
                fw.putU32(0);
                cl.queueTx(fw.finish(sf.obj_id, 1));
                const secs = ts_ns / std.time.ns_per_s;
                var rw: WlWriter = .{};
                rw.putU32(@truncate(secs >> 32));
                rw.putU32(@truncate(secs));
                rw.putU32(@intCast(ts_ns % std.time.ns_per_s));
                cl.queueTx(rw.finish(sf.obj_id, 2));
                sf.ready_sent = true;
            } else {
                var fw: WlWriter = .{};
                cl.queueTx(fw.finish(sf.obj_id, 3));
                sf.failed_sent = true;
            }
            _ = cl.flushTx();
        }
    }

    fn fillScreencopy(self: *NativeWaylandServer, sf: *const ScreencopyFrame, px: []const u32, w: u32, h: u32) bool {
        if (px.len < @as(usize, w) * h) return false;
        const cl = &self.clients[sf.client_idx];
        const o = cl.findObj(sf.copied_buffer_id) orelse return false;
        if (o.kind != .buffer or o.slot_idx >= self.buffers.len) return false;
        const b = &self.buffers[o.slot_idx];
        if (!b.used or b.kind != .shm or b.width != sf.width or b.height != sf.height) return false;
        if (b.format != 0 and b.format != 1) return false;
        if (b.stride < b.width * 4 or b.pool_idx >= self.pools.len) return false;
        const pool = &self.pools[b.pool_idx];
        if (!pool.used or pool.fd < 0) return false;
        const bw: usize = @intCast(b.width);
        const bh: usize = @intCast(b.height);
        const stride: usize = @intCast(b.stride);
        if (b.offset + stride * (bh - 1) + bw * 4 > pool.size) return false;
        // A pool shorter than it claims would SIGBUS on the write.
        const end = linux.lseek(pool.fd, 0, linux.SEEK.END);
        if (linux.errno(end) != .SUCCESS or end < pool.size) return false;
        const rc = linux.mmap(null, pool.size, .{ .READ = true, .WRITE = true }, .{ .TYPE = .SHARED }, pool.fd, 0);
        if (linux.errno(rc) != .SUCCESS) return false;
        const base: [*]align(std.heap.page_size_min) u8 = @ptrFromInt(rc);
        defer _ = linux.munmap(base, pool.size);
        for (0..bh) |y| {
            const row = base + b.offset + y * stride;
            const sy = @as(i64, sf.y) + @as(i64, @intCast(y));
            for (0..bw) |x| {
                const sx = @as(i64, sf.x) + @as(i64, @intCast(x));
                const inside = sy >= 0 and sy < h and sx >= 0 and sx < w;
                const v: u32 = if (inside) px[@as(usize, @intCast(sy)) * w + @as(usize, @intCast(sx))] else 0;
                std.mem.writeInt(u32, row[x * 4 ..][0..4], v | 0xff000000, .little);
            }
        }
        return true;
    }

    fn forwardReceive(self: *NativeWaylandServer, offer_idx: u16, mime: []const u8, fd: i32) bool {
        const do = &self.data_offers[offer_idx];
        if (do.source_idx == INTERNAL_CLIPBOARD_SOURCE) {
            const data = self.internal_clip_buf orelse return false;
            const fl = linux.fcntl(fd, linux.F.GETFL, 0);
            if (linux.errno(fl) == .SUCCESS) {
                const nb: usize = @as(u32, @bitCast(linux.O{ .NONBLOCK = true }));
                _ = linux.fcntl(fd, linux.F.SETFL, fl | nb);
            }
            var off: usize = 0;
            while (off < data.len) {
                const rc = linux.write(fd, data.ptr + off, data.len - off);
                const err = linux.errno(rc);
                if (err == .INTR) continue;
                if (err == .AGAIN) {
                    for (&self.clip_writes) |*cw| {
                        if (cw.fd < 0) {
                            const rem = std.heap.c_allocator.dupe(u8, data[off..]) catch return false;
                            cw.* = .{ .fd = fd, .data = rem, .offset = 0 };
                            return true;
                        }
                    }
                    return false;
                }
                if (err != .SUCCESS or rc == 0) return false;
                off += rc;
            }
            return false;
        }
        if (do.source_idx >= self.data_sources.len or !self.data_sources[do.source_idx].used) return false;
        const src = &self.data_sources[do.source_idx];
        const owner = &self.clients[src.client_idx];
        if (!owner.used) return false;
        var sw: WlWriter = .{};
        sw.putString(mime);
        _ = owner.sendEventWithFd(sw.finish(src.obj_id, src.family.sendOpcode()), fd);
        return false;
    }

    fn createSource(self: *NativeWaylandServer, cl: *Client, ci: usize, id: u32, version: u32, family: SelectionFamily) void {
        for (&self.data_sources, 0..) |*ds, dsi| {
            if (!ds.used) {
                ds.* = .{ .used = true, .client_idx = @intCast(ci), .obj_id = id, .family = family };
                _ = cl.addObj(id, family.sourceKind(), version, @intCast(dsi));
                return;
            }
        }
    }

    fn sourceFromId(cl: *Client, id: u32) ?u16 {
        if (id == 0) return null;
        const o = cl.findObj(id) orelse return null;
        return switch (o.kind) {
            .data_source, .primary_selection_source, .data_control_source, .ext_data_control_source => o.slot_idx,
            else => null,
        };
    }

    fn noMemory(cl: *Client, msg: []const u8) void {
        postError(cl, 1, 2, msg);
        cl.doomed = true;
    }

    const Share = enum { surface, toplevel, timeline };

    fn overShare(self: *const NativeWaylandServer, ci: usize, kind: Share) bool {
        var held: usize = 0;
        var used: usize = 0;
        const total: usize, const reserve: usize = switch (kind) {
            .surface => blk: {
                for (self.surfaces) |s| if (s.used) {
                    used += 1;
                    held += @intFromBool(s.client_idx == ci);
                };
                break :blk .{ self.surfaces.len, 16 };
            },
            .toplevel => blk: {
                for (self.toplevels) |t| if (t.used) {
                    used += 1;
                    held += @intFromBool(t.client_idx == ci);
                };
                break :blk .{ self.toplevels.len, 8 };
            },
            .timeline => blk: {
                for (self.sync_timelines) |t| if (t.used) {
                    used += 1;
                    held += @intFromBool(t.client_idx == ci);
                };
                break :blk .{ self.sync_timelines.len, 128 };
            },
        };
        if (used >= total) return true;
        return total - used <= reserve and held >= total / 4;
    }

    pub fn postError(cl: *Client, obj_id: u32, code: u32, msg: []const u8) void {
        if (!builtin.is_test and !cl.errored) {
            const kind = if (cl.findObj(obj_id)) |o| @tagName(o.kind) else "unknown";
            std.debug.print("segel: wayland: protocol error sent to pid {d} at {d}: {s}#{d} error {d}: {s}\n", .{ cl.pid, sys.timestamp(), kind, obj_id, code, msg });
        }
        cl.errored = true;
        var w: WlWriter = .{};
        w.putU32(obj_id);
        w.putU32(code);
        w.putString(msg);
        cl.queueTx(w.finish(1, 0));
    }

    fn syncSurfaceFor(self: *NativeWaylandServer, surface_idx: u16) ?*SyncSurface {
        for (&self.sync_surfaces) |*ss| if (ss.used and ss.surface_idx == surface_idx) return ss;
        return null;
    }

    fn signalRelease(self: *NativeWaylandServer, sp: SyncPoint) void {
        if (sp.timeline_idx >= self.sync_timelines.len or !self.sync_timelines[sp.timeline_idx].used) return;
        if (self.syncobj_ops.signal) |f| f(self.syncobj_ops.ctx, self.sync_timelines[sp.timeline_idx].handle, sp.point);
    }

    fn acquireReady(self: *NativeWaylandServer, sp: SyncPoint) bool {
        if (sp.timeline_idx >= self.sync_timelines.len or !self.sync_timelines[sp.timeline_idx].used) return true;
        const f = self.syncobj_ops.ready orelse return true;
        return f(self.syncobj_ops.ctx, self.sync_timelines[sp.timeline_idx].handle, sp.point);
    }

    fn unwatchHeld(self: *NativeWaylandServer, h: *const HeldCommit) void {
        if (h.watch_fd < 0) return;
        if (self.syncobj_ops.unwatch) |f| f(self.syncobj_ops.ctx, h.watch_fd);
    }

    fn dropHeld(self: *NativeWaylandServer, ss: *SyncSurface) void {
        const h = ss.held_commit orelse return;
        ss.held_commit = null;
        self.unwatchHeld(&h);
        self.signalRelease(h.release);
        if (ss.surface_idx < self.surfaces.len and h.state.attached and self.surfaces[ss.surface_idx].held_buffer != h.state.buffer_obj_id)
            self.sendBufferRelease(ss.client_idx, h.state.buffer_obj_id);
    }

    fn resetSyncSurface(self: *NativeWaylandServer, ss: *SyncSurface) void {
        self.dropHeld(ss);
        const serial = if (ss.surface_idx < self.surfaces.len) self.surfaces[ss.surface_idx].held_serial else 0;
        if (ss.held_release) |sp| self.retireBuffer(ss.client_idx, serial, 0, sp);
        ss.* = .{};
    }

    fn takePending(surf: *Surface) SurfaceState {
        const s = surf.pending;
        surf.pending.frame_cb_id = 0;
        surf.pending.has_damage = false;
        surf.pending.attached = false;
        return s;
    }

    fn timelineHeld(self: *const NativeWaylandServer, idx: u16) bool {
        for (self.sync_surfaces) |ss| if (ss.used) {
            for ([_]?SyncPoint{ ss.pending_acquire, ss.pending_release, ss.held_release }) |p| if (p) |sp| if (sp.timeline_idx == idx) return true;
            if (ss.held_commit) |h| if (h.acquire.timeline_idx == idx or h.release.timeline_idx == idx) return true;
        };
        for (self.retired) |r| if (r.point) |sp| if (sp.timeline_idx == idx) return true;
        return false;
    }

    fn reapTimelines(self: *NativeWaylandServer) void {
        for (&self.sync_timelines, 0..) |*t, i| {
            if (!t.used or t.obj_id != 0 or self.timelineHeld(@intCast(i))) continue;
            if (self.syncobj_ops.destroy_timeline) |f| f(self.syncobj_ops.ctx, t.handle);
            t.* = .{};
        }
    }

    fn applyReadyCommits(self: *NativeWaylandServer) void {
        for (&self.sync_surfaces) |*ss| {
            const h = ss.held_commit orelse continue;
            if (!ss.used or !self.acquireReady(h.acquire)) continue;
            ss.held_commit = null;
            self.unwatchHeld(&h);
            if (ss.surface_idx >= self.surfaces.len or !self.surfaces[ss.surface_idx].used or !self.clients[ss.client_idx].used) continue;
            self.applyCommit(ss.client_idx, ss.surface_idx, h.state, h.release);
        }
    }

    pub fn heldCommits(self: *const NativeWaylandServer, unwatched_only: bool) usize {
        var n: usize = 0;
        for (self.sync_surfaces) |ss| {
            const h = ss.held_commit orelse continue;
            if (ss.used and (!unwatched_only or h.watch_fd < 0)) n += 1;
        }
        return n;
    }

    pub fn presentFeedback(self: *NativeWaylandServer, ts_ns: u64, refresh_ns: u32, seq: u64, flags: u32) usize {
        var n: usize = 0;
        for (&self.feedbacks) |*fb| {
            if (!fb.used or !fb.committed) continue;
            const cl = &self.clients[fb.client_idx];
            if (cl.used) {
                if (cl.findFirstObjOfKind(.output)) |out_id| {
                    var ow: WlWriter = .{};
                    ow.putU32(out_id);
                    cl.queueTx(ow.finish(fb.obj_id, 0));
                }
                const sec = ts_ns / std.time.ns_per_s;
                var w: WlWriter = .{};
                w.putU32(@truncate(sec >> 32));
                w.putU32(@truncate(sec));
                w.putU32(@intCast(ts_ns % std.time.ns_per_s));
                w.putU32(refresh_ns);
                w.putU32(@truncate(seq >> 32));
                w.putU32(@truncate(seq));
                w.putU32(flags);
                cl.queueTx(w.finish(fb.obj_id, 1));
                cl.removeObj(fb.obj_id);
                sendDeleteId(cl, fb.obj_id);
                _ = cl.flushTx();
            }
            fb.* = .{};
            n += 1;
        }
        return n;
    }

    fn discardFeedback(self: *NativeWaylandServer, fb: *PresentationFeedback) void {
        const cl = &self.clients[fb.client_idx];
        if (cl.used) {
            var w: WlWriter = .{};
            cl.queueTx(w.finish(fb.obj_id, 2));
            cl.removeObj(fb.obj_id);
            sendDeleteId(cl, fb.obj_id);
        }
        fb.* = .{};
    }

    fn latchFeedback(self: *NativeWaylandServer, surface_idx: u16) void {
        for (&self.feedbacks) |*fb| {
            if (fb.used and fb.surface_idx == surface_idx and fb.committed) self.discardFeedback(fb);
        }
        for (&self.feedbacks) |*fb| {
            if (fb.used and fb.surface_idx == surface_idx) fb.committed = true;
        }
    }

    fn freeSurface(self: *NativeWaylandServer, si: u16) void {
        if (si >= self.surfaces.len or !self.surfaces[si].used) return;
        if (self.syncSurfaceFor(si)) |ss| if (ss.held_release) |sp| {
            ss.held_release = null;
            self.retireBuffer(ss.client_idx, self.surfaces[si].held_serial, 0, sp);
        };
        self.surfaces[si] = .{};
        self.forgetSurface(si);
        self.commit_hook.call(si, .none);
    }

    fn forgetSurface(self: *NativeWaylandServer, surface_idx: u16) void {
        if (self.scanout_surface == surface_idx) self.scanout_surface = null;
        for (&self.subsurfaces) |*ss| if (ss.used and (ss.surface_idx == surface_idx or ss.parent_surface_idx == surface_idx)) {
            ss.surface_idx = INERT_SURFACE;
            ss.parent_surface_idx = INERT_SURFACE;
        };
        for (&self.toplevels) |*tl| if (tl.used and tl.surface_idx == surface_idx) {
            tl.surface_idx = INERT_SURFACE;
        };
        var popup_fallback: ?SurfaceHandle = null;
        var replace_popup = false;
        for (&self.popups) |*pp| if (pp.used) {
            if (pp.surface_idx == surface_idx) {
                if (pp.grabbed and !pp.done_sent and self.seat.popup != 0) {
                    const cur: SurfaceHandle = @bitCast(self.seat.popup);
                    if (cur.idx == surface_idx) {
                        replace_popup = true;
                        popup_fallback = self.parentGrabbingPopup(pp.parent_surface_idx);
                    }
                }
                pp.surface_idx = INERT_SURFACE;
            }
            if (pp.parent_surface_idx == surface_idx) pp.parent_surface_idx = INERT_SURFACE;
        };
        for (&self.layer_surfaces) |*ls| if (ls.used and ls.surface_idx == surface_idx) {
            ls.surface_idx = INERT_SURFACE;
        };
        for (&self.sync_surfaces) |*ss| if (ss.used and ss.surface_idx == surface_idx) self.resetSyncSurface(ss);
        for (&self.feedbacks) |*fb| if (fb.used and fb.surface_idx == surface_idx) self.discardFeedback(fb);
        for (&self.idle_inhibitors) |*ih| if (ih.used and ih.surface_idx == surface_idx) {
            ih.* = .{};
        };
        for (&self.lock_surfaces) |*ls| if (ls.used and ls.surface_idx == surface_idx) {
            ls.* = .{};
        };
        for (&self.constraints) |*pc| if (pc.used and pc.surface_idx == surface_idx) {
            pc.* = .{};
        };
        for (&self.shortcut_inhibitors) |*ih| if (ih.used and ih.surface_idx == surface_idx) {
            ih.* = .{};
        };
        self.dropDeadClaimsWithPopup(popup_fallback, replace_popup);
    }

    const SyncDecision = union(enum) { reject, apply: ?SyncPoint, hold };

    fn commitSync(self: *NativeWaylandServer, cl: *Client, surface_idx: u16) SyncDecision {
        const ss = self.syncSurfaceFor(surface_idx) orelse return .{ .apply = null };
        const surf = &self.surfaces[surface_idx];
        defer {
            ss.pending_acquire = null;
            ss.pending_release = null;
            ss.pending_attach = false;
        }
        if (!ss.pending_attach) {
            if (ss.pending_acquire != null or ss.pending_release != null) {
                postError(cl, ss.obj_id, 3, "sync points without a buffer");
                return .reject;
            }
            if (ss.held_commit == null) return .{ .apply = null };
            const h = &ss.held_commit.?;
            var next = takePending(surf);
            if (h.state.frame_cb_id != 0) {
                if (next.frame_cb_id == 0) next.frame_cb_id = h.state.frame_cb_id else sendCallbackDone(cl, h.state.frame_cb_id, @truncate(surf.commit_count * 16));
            }
            if (!next.has_damage and h.state.has_damage) {
                next.damage = h.state.damage;
                next.has_damage = true;
            }
            next.attached = next.attached or h.state.attached;
            h.state = next;
            return .hold;
        }
        const acq = ss.pending_acquire orelse {
            postError(cl, ss.obj_id, 4, "no acquire point");
            return .reject;
        };
        const rel = ss.pending_release orelse {
            postError(cl, ss.obj_id, 5, "no release point");
            return .reject;
        };
        if (acq.timeline_idx == rel.timeline_idx and rel.point <= acq.point) {
            postError(cl, ss.obj_id, 6, "release point not after acquire point");
            return .reject;
        }
        if (ss.held_commit) |old| {
            if (old.state.frame_cb_id != 0) sendCallbackDone(cl, old.state.frame_cb_id, @truncate(surf.commit_count * 16));
            self.dropHeld(ss);
        }
        if (self.acquireReady(acq)) return .{ .apply = rel };
        const tl = self.sync_timelines[acq.timeline_idx];
        const fd = if (self.syncobj_ops.watch) |f| f(self.syncobj_ops.ctx, tl.handle, acq.point) else -1;
        ss.held_commit = .{ .state = takePending(surf), .acquire = acq, .release = rel, .watch_fd = fd };
        self.acquire_holds += 1;
        return .hold;
    }

    fn applyCommit(self: *NativeWaylandServer, ci: usize, slot_idx: u16, state: SurfaceState, release: ?SyncPoint) void {
        const cl = &self.clients[ci];
        const surf = &self.surfaces[slot_idx];
        var old_point: ?SyncPoint = null;
        if (state.attached) {
            if (self.syncSurfaceFor(slot_idx)) |ss| {
                old_point = ss.held_release;
                ss.held_release = release;
            }
        } else if (release) |rel| self.signalRelease(rel);
        self.latchFeedback(slot_idx);
        self.latchConstraint(slot_idx);
        surf.current = state;
        surf.commit_count += 1;
        if (state.attached) {
            self.reportCommit(cl, slot_idx, state.buffer_obj_id);
            const replaced = if (surf.held_buffer != state.buffer_obj_id) surf.held_buffer else 0;
            self.retireBuffer(ci, surf.held_serial, replaced, old_point);
            self.oweNoRelease(ci, state.buffer_obj_id);
            surf.held_buffer = state.buffer_obj_id;
            surf.held_buffer_slot = self.bufferSlot(cl, state.buffer_obj_id);
            surf.held_serial = self.bufferSerial(cl, state.buffer_obj_id);
            if (self.isShmBuffer(cl, state.buffer_obj_id)) {
                self.sendBufferRelease(ci, state.buffer_obj_id);
                surf.held_buffer = 0;
                surf.held_buffer_slot = null;
            }
        }

        if (!surf.entered_output) self.enterOnFirstCommit(slot_idx);

        if (surf.current.frame_cb_id != 0) {
            if (self.holdsFrameCallbacks(slot_idx)) {
                if (surf.held_frame_cb != 0) sendCallbackDone(cl, surf.held_frame_cb, @truncate(surf.commit_count * 16));
                surf.held_frame_cb = surf.current.frame_cb_id;
            } else sendCallbackDone(cl, surf.current.frame_cb_id, @truncate(surf.commit_count * 16));
            surf.current.frame_cb_id = 0;
        }
        const log_w = @divTrunc(self.output_w, @max(self.output_scale, 1));
        const log_h = @divTrunc(self.output_h, @max(self.output_scale, 1));
        for (&self.toplevels) |*tl| {
            if (tl.used and tl.surface_idx == slot_idx and !tl.configured) {
                if (self.defer_initial_configure) tl.initial_committed = true else self.sendXdgConfigure(cl, tl, log_w, log_h);
            }
        }
        for (&self.popups) |*pp| {
            if (pp.used and pp.surface_idx == slot_idx and !pp.configured) {
                self.sendPopupConfigure(cl, pp);
            }
        }
        for (&self.layer_surfaces) |*ls| {
            if (ls.used and ls.surface_idx == slot_idx and !ls.configured) {
                self.sendLayerConfigure(cl, ls);
            }
        }
    }

    fn timelinePoint(self: *NativeWaylandServer, cl: *Client, body: []const u8, pos: *usize) ?SyncPoint {
        const tl_id = readU32(body, pos) orelse return null;
        const hi = readU32(body, pos) orelse return null;
        const lo = readU32(body, pos) orelse return null;
        const o = cl.findObj(tl_id) orelse return null;
        if (o.kind != .syncobj_timeline or o.slot_idx >= self.sync_timelines.len) return null;
        return .{ .timeline_idx = o.slot_idx, .point = (@as(u64, hi) << 32) | lo };
    }

    fn cleanupProtocolState(self: *NativeWaylandServer, ci16: u16) void {
        for (&self.sync_surfaces) |*ss| if (ss.used and ss.client_idx == ci16) self.resetSyncSurface(ss);
        for (&self.sync_timelines) |*t| if (t.used and t.client_idx == ci16) {
            if (self.syncobj_ops.destroy_timeline) |f| f(self.syncobj_ops.ctx, t.handle);
            t.* = .{};
        };
        for (&self.feedbacks) |*fb| if (fb.used and fb.client_idx == ci16) {
            fb.* = .{};
        };
        for (&self.virtual_keyboards, 0..) |*vk, vi| if (vk.used and vk.client_idx == ci16) {
            self.dropVirtualKeyboard(@intCast(vi));
        };
        for (&self.lock_surfaces) |*ls| if (ls.used and ls.client_idx == ci16) {
            ls.* = .{};
        };
        if (self.lock_client == ci16) {
            self.lock_client = null;
            self.lock_obj_id = 0;
        }
        for (&self.idle_notifications) |*n| if (n.used and n.client_idx == ci16) {
            n.* = .{};
        };
        for (&self.idle_inhibitors) |*ih| if (ih.used and ih.client_idx == ci16) {
            ih.* = .{};
        };
        for (&self.regions) |*r| if (r.used and r.client_idx == ci16) {
            r.* = .{};
        };
        for (&self.constraints) |*pc| if (pc.used and pc.client_idx == ci16) {
            pc.* = .{};
        };
        for (&self.shortcut_inhibitors) |*ih| if (ih.used and ih.client_idx == ci16) {
            ih.* = .{};
        };
        for (&self.activation_tokens) |*t| if (t.used and t.client_idx == ci16) {
            if (!t.committed) t.* = .{} else t.obj_id = 0;
        };
        if (self.cursor_shape_client == ci16) self.cursor_shape_client = null;
        if (self.cursor_surface_client == ci16) {
            self.cursor_surface_client = null;
            self.cursor_surface_idx = null;
            self.cursor_mode = .shape;
        }
        if (self.cursor_none_client == ci16) self.cursor_none_client = null;
        if (self.pending_activation) |pa| if (pa.client_idx == ci16) {
            self.pending_activation = null;
        };
    }

    fn dropVirtualKeyboard(self: *NativeWaylandServer, vi: u16) void {
        const vk = &self.virtual_keyboards[vi];
        if (vk.keymap_fd >= 0) _ = linux.close(vk.keymap_fd);
        vk.* = .{};
        for (&self.clients, 0..) |*cl, ci| {
            if (cl.used and cl.keymap_src == @as(i16, @intCast(vi))) self.ensureKeymap(ci, -1);
        }
    }

    pub fn flushDeferredSyncs(self: *NativeWaylandServer) void {
        for (self.deferred_syncs[0..self.deferred_sync_count]) |d| {
            if (d.client_idx >= MAX_CLIENTS or !self.clients[d.client_idx].used) continue;
            const cl = &self.clients[d.client_idx];
            sendCallbackDone(cl, d.cb_id, d.serial);
            _ = cl.flushTx();
        }
        self.deferred_sync_count = 0;
    }

    pub fn popVirtualInput(self: *NativeWaylandServer) ?VirtualInput {
        if (self.virtual_input_count == 0) return null;
        const ev = self.virtual_input[self.virtual_input_head];
        self.virtual_input_head = (self.virtual_input_head + 1) % MAX_VIRTUAL_INPUT;
        self.virtual_input_count -= 1;
        return ev;
    }

    fn pushVirtualInput(self: *NativeWaylandServer, ev: VirtualInput) void {
        if (self.seat.route(.virtual) == .drop) return;
        if (self.virtual_input_count >= MAX_VIRTUAL_INPUT) return;
        self.virtual_input[(self.virtual_input_head + self.virtual_input_count) % MAX_VIRTUAL_INPUT] = ev;
        self.virtual_input_count += 1;
    }

    fn pushVirtualKey(self: *NativeWaylandServer, vk: *const VirtualKeyboard, key: u32, pressed: bool) void {
        const sym = if (key + 8 < vk.syms.len) vk.syms[key + 8] else 0;
        self.pushVirtualInput(.{ .key = .{ .evdev_code = key, .pressed = pressed, .keysym = sym, .codepoint = xkb_text.codepointOf(sym), .mods = vk.mods } });
    }

    fn sendDefaultKeymap(self: *NativeWaylandServer, cl: *Client, kid: u32) void {
        const km_txt = evdev.minimalXkbKeymapText(self.layout);
        if (sgtg2.createSealedMemfd("segel-keymap", km_txt.len + 1)) |kfd| {
            defer _ = linux.close(kfd);
            _ = linux.write(kfd, km_txt.ptr, km_txt.len);
            var nul = [_]u8{0};
            _ = linux.write(kfd, &nul, 1);
            var w: WlWriter = .{};
            w.putU32(1);
            w.putU32(@intCast(km_txt.len + 1));
            _ = cl.sendEventWithFd(w.finish(kid, 0), kfd);
        } else |_| {}
    }

    fn ensureKeymap(self: *NativeWaylandServer, ci: usize, src: i16) void {
        const cl = &self.clients[ci];
        if (cl.keymap_src == src) return;
        for (cl.objects) |o| {
            if (!o.used or o.kind != .keyboard) continue;
            if (src < 0) {
                self.sendDefaultKeymap(cl, o.id);
            } else {
                const vk = &self.virtual_keyboards[@intCast(src)];
                if (!vk.used or vk.keymap_fd < 0) return;
                var w: WlWriter = .{};
                w.putU32(1);
                w.putU32(vk.keymap_size);
                _ = cl.sendEventWithFd(w.finish(o.id, 0), vk.keymap_fd);
            }
        }
        cl.keymap_src = src;
    }

    fn emitKeyboardKey(self: *NativeWaylandServer, ci: usize, time_ms: u32, key: u32, pressed: bool) void {
        const cl = &self.clients[ci];
        var any = false;
        for (cl.objects) |o| {
            if (!o.used or o.kind != .keyboard) continue;
            var w: WlWriter = .{};
            w.putU32(self.nextSerial());
            w.putU32(time_ms);
            w.putU32(key);
            w.putU32(if (pressed) 1 else 0);
            cl.queueTx(w.finish(o.id, 3));
            any = true;
        }
        if (any) _ = cl.flushTx();
    }

    pub fn lockSurfaceIdx(self: *const NativeWaylandServer) ?u16 {
        for (self.lock_surfaces) |ls| {
            if (!ls.used or !self.clients[ls.client_idx].used or ls.surface_idx >= self.surfaces.len) continue;
            if (self.surfaces[ls.surface_idx].used) return ls.surface_idx;
        }
        return null;
    }

    pub fn idleInhibited(self: *const NativeWaylandServer) bool {
        const lock = self.lockSurfaceIdx();
        for (self.idle_inhibitors) |ih| {
            if (!ih.used or ih.surface_idx >= self.surfaces.len) continue;
            const s = &self.surfaces[ih.surface_idx];
            const view: presence.Inhibitor = .{ .mapped = s.used and s.buf_w > 0, .shown = s.out_mask != 0, .lock_surface = lock == ih.surface_idx };
            if (presence.inhibitorActive(view, self.seat.locked)) return true;
        }
        return false;
    }

    pub fn idleInhibitorCount(self: *const NativeWaylandServer) usize {
        var n: usize = 0;
        for (self.idle_inhibitors) |ih| n += @intFromBool(ih.used);
        return n;
    }

    pub fn notifyActivity(self: *NativeWaylandServer, now_ms: i64) void {
        self.now_ms = now_ms;
        self.last_activity_ms = now_ms;
        for (&self.idle_notifications) |*n| {
            if (!n.used or !n.idled) continue;
            n.idled = false;
            const cl = &self.clients[n.client_idx];
            if (!cl.used) continue;
            var w: WlWriter = .{};
            cl.queueTx(w.finish(n.obj_id, 1));
            _ = cl.flushTx();
        }
    }

    pub fn tickIdle(self: *NativeWaylandServer, now_ms: i64) usize {
        self.now_ms = now_ms;
        const inhibited = self.idleInhibited();
        const held = inhibited or self.idle_was_inhibited;
        self.idle_was_inhibited = inhibited;
        var n_sent: usize = 0;
        for (&self.idle_notifications) |*n| {
            if (!n.used) continue;
            if (held and !n.input_only) {
                n.since_ms = now_ms;
                if (inhibited and n.idled) {
                    n.idled = false;
                    const cl = &self.clients[n.client_idx];
                    if (cl.used) {
                        var w: WlWriter = .{};
                        cl.queueTx(w.finish(n.obj_id, 1));
                        _ = cl.flushTx();
                    }
                }
                continue;
            }
            if (n.idled) continue;
            const since = @max(self.last_activity_ms, n.since_ms);
            if (now_ms - since < @as(i64, n.timeout_ms)) continue;
            n.idled = true;
            const cl = &self.clients[n.client_idx];
            if (!cl.used) continue;
            var w: WlWriter = .{};
            cl.queueTx(w.finish(n.obj_id, 0));
            _ = cl.flushTx();
            n_sent += 1;
        }
        return n_sent;
    }

    pub fn outputPowerMode(self: *const NativeWaylandServer, slot: usize) u32 {
        if (slot >= MAX_OUTPUTS) return 1;
        return if ((self.power_off & (@as(u8, 1) << @intCast(slot))) != 0) 0 else 1;
    }

    pub fn setOutputPower(self: *NativeWaylandServer, slot: usize, on: bool) void {
        if (slot >= MAX_OUTPUTS or self.outputPowerMode(slot) == @intFromBool(on)) return;
        const bit = @as(u8, 1) << @intCast(slot);
        if (on) self.power_off &= ~bit else self.power_off |= bit;
        for (&self.clients) |*cl| {
            if (!cl.used) continue;
            for (cl.objects) |o| {
                if (!o.used or o.kind != .output_power or o.slot_idx != slot) continue;
                var w: WlWriter = .{};
                w.putU32(@intFromBool(on));
                cl.queueTx(w.finish(o.id, 0));
            }
        }
        for (self.surfaces, 0..) |s, i| if (s.used and s.out_mask != 0) self.applyPresence(@intCast(i));
        for (&self.clients) |*cl| if (cl.used) {
            _ = cl.flushTx();
        };
    }

    pub fn setOutputDark(self: *NativeWaylandServer, slot: usize, on: bool) void {
        if (slot >= MAX_OUTPUTS) return;
        const bit = @as(u8, 1) << @intCast(slot);
        const next = if (on) self.dark | bit else self.dark & ~bit;
        if (next == self.dark) return;
        self.dark = next;
        for (self.surfaces, 0..) |s, i| if (s.used and s.out_mask != 0) self.applyPresence(@intCast(i));
        for (&self.clients) |*cl| if (cl.used) {
            _ = cl.flushTx();
        };
    }

    pub fn takeActivation(self: *NativeWaylandServer) ?ActivationRequest {
        const r = self.pending_activation;
        self.pending_activation = null;
        return r;
    }

    fn emitKeyboardModifiers(self: *NativeWaylandServer, ci: usize, depressed: u32, latched: u32, locked: u32, group: u32) void {
        const cl = &self.clients[ci];
        var any = false;
        for (cl.objects) |o| {
            if (!o.used or o.kind != .keyboard) continue;
            var w: WlWriter = .{};
            w.putU32(self.nextSerial());
            w.putU32(depressed);
            w.putU32(latched);
            w.putU32(locked);
            w.putU32(group);
            cl.queueTx(w.finish(o.id, 4));
            any = true;
        }
        if (any) _ = cl.flushTx();
    }

    pub const Gesture = enum { swipe, pinch, hold };

    fn gestureKind(g: Gesture) ObjKind {
        return switch (g) {
            .swipe => .gesture_swipe,
            .pinch => .gesture_pinch,
            .hold => .gesture_hold,
        };
    }

    pub fn sendGestureBegin(self: *NativeWaylandServer, ci: usize, g: Gesture, time_ms: u32, surface_obj_id: u32, fingers: u32) void {
        if (ci >= MAX_CLIENTS or !self.clients[ci].used) return;
        const cl = &self.clients[ci];
        const ser = self.nextSerial();
        for (cl.objects) |o| {
            if (!o.used or o.kind != gestureKind(g)) continue;
            var w: WlWriter = .{};
            w.putU32(ser);
            w.putU32(time_ms);
            w.putU32(surface_obj_id);
            w.putU32(fingers);
            cl.queueTx(w.finish(o.id, 0));
        }
        _ = cl.flushTx();
    }

    pub fn sendGestureUpdate(self: *NativeWaylandServer, ci: usize, g: Gesture, time_ms: u32, dx: f32, dy: f32, scale: f32, rotation: f32) void {
        if (ci >= MAX_CLIENTS or !self.clients[ci].used or g == .hold) return;
        const cl = &self.clients[ci];
        for (cl.objects) |o| {
            if (!o.used or o.kind != gestureKind(g)) continue;
            var w: WlWriter = .{};
            w.putU32(time_ms);
            w.putFixed(dx);
            w.putFixed(dy);
            if (g == .pinch) {
                w.putFixed(scale);
                w.putFixed(rotation);
            }
            cl.queueTx(w.finish(o.id, 1));
        }
        _ = cl.flushTx();
    }

    pub fn sendGestureEnd(self: *NativeWaylandServer, ci: usize, g: Gesture, time_ms: u32, cancelled: bool) void {
        if (ci >= MAX_CLIENTS or !self.clients[ci].used) return;
        const cl = &self.clients[ci];
        const ser = self.nextSerial();
        for (cl.objects) |o| {
            if (!o.used or o.kind != gestureKind(g)) continue;
            var w: WlWriter = .{};
            w.putU32(ser);
            w.putU32(time_ms);
            w.putI32(if (cancelled) 1 else 0);
            cl.queueTx(w.finish(o.id, if (g == .hold) 1 else 2));
        }
        _ = cl.flushTx();
    }

    fn findToplevelByObj(self: *NativeWaylandServer, cl: *Client, id: u32) ?*Toplevel {
        const o = cl.findObj(id) orelse return null;
        if (o.kind != .xdg_toplevel or o.slot_idx >= self.toplevels.len) return null;
        const tl = &self.toplevels[o.slot_idx];
        return if (tl.used and tl.gen == o.surface_gen) tl else null;
    }

    fn holdsFrameCallbacks(self: *const NativeWaylandServer, idx: u16) bool {
        const s = &self.surfaces[idx];
        if (!self.presence_managed or s.out_mask != 0) return false;
        for (self.toplevels) |tl| {
            if (tl.used and tl.surface_idx == idx) return tl.configured and s.current.acked_serial >= tl.last_configure_serial;
        }
        return false;
    }

    pub fn surfaceIdxFor(self: *NativeWaylandServer, ci: usize, id: u32) ?u16 {
        if (ci >= MAX_CLIENTS or !self.clients[ci].used) return null;
        return self.surfaceIdxOf(&self.clients[ci], id);
    }

    fn surfaceIdxOf(self: *NativeWaylandServer, cl: *Client, id: u32) ?u16 {
        const o = cl.findObj(id) orelse return null;
        if (o.kind != .surface or o.slot_idx >= self.surfaces.len) return null;
        const s = &self.surfaces[o.slot_idx];
        return if (s.used and s.gen == o.surface_gen) o.slot_idx else null;
    }

    pub fn resolveSurface(self: *NativeWaylandServer, ci: usize, obj_id: u32, kind: ObjKind) ?u16 {
        const cl = &self.clients[ci];
        const o = cl.findObj(obj_id) orelse return null;
        if (o.kind != kind or o.slot_idx >= self.surfaces.len) return null;
        const s = &self.surfaces[o.slot_idx];
        if (!s.used or s.client_idx != ci or s.gen != o.surface_gen) return null;
        return o.slot_idx;
    }

    fn resolveToplevel(self: *NativeWaylandServer, ci: usize, obj_id: u32, kind: ObjKind) ?u16 {
        const cl = &self.clients[ci];
        const o = cl.findObj(obj_id) orelse return null;
        if (o.kind != kind or o.slot_idx >= self.toplevels.len) return null;
        const tl = &self.toplevels[o.slot_idx];
        if (!tl.used or tl.client_idx != ci or tl.gen != o.surface_gen) return null;
        return o.slot_idx;
    }

    pub fn findToplevelByTag(self: *NativeWaylandServer, tag: []const u8) ?*Toplevel {
        for (&self.toplevels) |*tl| if (tl.used and tl.tag_len > 0 and std.mem.eql(u8, tl.tag(), tag)) return tl;
        return null;
    }

    fn sendLockSurfaceConfigure(self: *NativeWaylandServer, cl: *Client, ls: *LockSurface) void {
        const ser = self.nextSerial();
        ls.configure_serial = ser;
        var w: WlWriter = .{};
        w.putU32(ser);
        w.putU32(@intCast(@divTrunc(self.output_w, @max(self.output_scale, 1))));
        w.putU32(@intCast(@divTrunc(self.output_h, @max(self.output_scale, 1))));
        cl.queueTx(w.finish(ls.obj_id, 0));
    }

    fn newActivationToken(self: *NativeWaylandServer, ci: usize, id: u32) ?u16 {
        var slot: usize = 0;
        for (self.activation_tokens, 0..) |t, i| {
            if (!t.used or (t.invalid and t.obj_id == 0)) {
                slot = i;
                break;
            }
            if (t.seq < self.activation_tokens[slot].seq) slot = i;
        }
        self.activation_counter +%= 1;
        const at = &self.activation_tokens[slot];
        at.* = .{ .used = true, .client_idx = @intCast(ci), .obj_id = id, .seq = self.activation_counter };
        const s = std.fmt.bufPrint(&at.token_buf, "segel-{x:0>8}-{d}", .{ self.nextSerial() *% 0x9E3779B1, self.activation_counter }) catch return null;
        at.token_len = s.len;
        return @intCast(slot);
    }

    fn findActivationToken(self: *NativeWaylandServer, token: []const u8) ?*ActivationToken {
        for (&self.activation_tokens) |*t| if (t.used and t.committed and !t.invalid and std.mem.eql(u8, t.token(), token)) return t;
        return null;
    }

    pub fn step(self: *NativeWaylandServer) void {
        if (self.listen_fd >= 0) {
            while (true) {
                const rc = linux.accept4(self.listen_fd, null, null, linux.SOCK.NONBLOCK | linux.SOCK.CLOEXEC);
                if (@as(isize, @bitCast(rc)) < 0) break;
                const cfd: i32 = @intCast(rc);
                if (self.addClientFd(cfd) == null) _ = linux.close(cfd);
            }
        }
        self.applyReadyCommits();
        self.reapTimelines();
        self.pumpClipRead();
        self.pumpClipWrites();
        for (&self.clients, 0..) |*cl, ci| {
            if (!cl.used) continue;
            if (!cl.pumpRx()) {
                self.cleanupClient(ci);
                continue;
            }
            var guard: usize = 0;
            while (guard < 64 and cl.rx_len >= wire.wl_hdr_bytes) : (guard += 1) {
                const obj_id = std.mem.readInt(u32, cl.rx_buf[0..4], .little);
                const size_op = std.mem.readInt(u32, cl.rx_buf[4..8], .little);
                const hdr = wire.parse_header(obj_id, size_op, cl.rx_len);
                if (!hdr.valid) {
                    self.cleanupClient(ci);
                    break;
                }
                if (!hdr.complete) break;
                self.dispatch(ci, obj_id, hdr.opcode, cl.rx_buf[8..hdr.msg_bytes]);
                const rem = cl.rx_len - hdr.msg_bytes;
                if (rem > 0) std.mem.copyForwards(u8, cl.rx_buf[0..rem], cl.rx_buf[hdr.msg_bytes..cl.rx_len]);
                cl.rx_len = rem;
                if (cl.doomed) break;
            }
            if (cl.used and cl.doomed) {
                _ = cl.flushTx();
                self.cleanupClient(ci);
                continue;
            }
            if (cl.used) {
                if (!cl.flushTx()) self.cleanupClient(ci);
            }
        }
    }

    fn readU32(body: []const u8, pos: *usize) ?u32 {
        if (pos.* + 4 > body.len) return null;
        const v = std.mem.readInt(u32, body[pos.*..][0..4], .little);
        pos.* += 4;
        return v;
    }

    fn readI32(body: []const u8, pos: *usize) ?i32 {
        return @bitCast(readU32(body, pos) orelse return null);
    }

    fn fixedToF32(v: i32) f32 {
        return @as(f32, @floatFromInt(v)) / 256.0;
    }

    fn readString(body: []const u8, pos: *usize) ?[]const u8 {
        const slen = readU32(body, pos) orelse return null;
        if (slen == 0) return "";
        const next = wire.next_after_array(pos.*, body.len, slen);
        if (next == 0) return null;
        const s = body[pos.* .. pos.* + slen - 1];
        pos.* = next;
        return s;
    }

    fn readNullableString(body: []const u8, pos: *usize) ??[]const u8 {
        const slen = readU32(body, pos) orelse return null;
        if (slen == 0) return @as(?[]const u8, null);
        const next = wire.next_after_array(pos.*, body.len, slen);
        if (next == 0) return null;
        const s = body[pos.* .. pos.* + slen - 1];
        pos.* = next;
        return s;
    }

    fn sendRegistryGlobal(cl: *Client, reg_id: u32, name: u32, iface: []const u8, version: u32) void {
        var w: WlWriter = .{};
        w.putU32(name);
        w.putString(iface);
        w.putU32(version);
        cl.queueTx(w.finish(reg_id, 0));
    }

    fn sendCallbackDone(cl: *Client, cb_id: u32, data: u32) void {
        var w: WlWriter = .{};
        w.putU32(data);
        cl.queueTx(w.finish(cb_id, 0));
        sendDeleteId(cl, cb_id);
    }

    pub fn isDialog(self: *const NativeWaylandServer, tl: *const Toplevel) bool {
        if (tl.parent_toplevel_id != 0) return true;
        if (tl.surface_idx >= self.surfaces.len) return false;
        const st = &self.surfaces[tl.surface_idx].current;
        return st.min_size[0] > 0 and st.min_size[1] > 0 and std.mem.eql(i32, &st.min_size, &st.max_size);
    }

    pub fn configureToplevel(self: *NativeWaylandServer, tl_idx: usize, width: i32, height: i32) u32 {
        if (tl_idx >= self.toplevels.len) return 0;
        const tl = &self.toplevels[tl_idx];
        if (!tl.used or tl.client_idx >= self.clients.len or !self.clients[tl.client_idx].used) return 0;
        self.sendXdgConfigure(&self.clients[tl.client_idx], tl, width, height);
        return tl.last_configure_serial;
    }

    /// The protocol owes a state request a configure. Only the layout sizes a
    /// window: it sends nothing more when its own state already matches, so any
    /// other size given here would stay.
    fn answerStateRequest(self: *NativeWaylandServer, cl: *Client, tl: *Toplevel, first_w: i32, first_h: i32) void {
        const sized = tl.last_configure_w > 0;
        self.sendXdgConfigure(cl, tl, if (sized) tl.last_configure_w else first_w, if (sized) tl.last_configure_h else first_h);
    }

    fn sendXdgConfigure(self: *NativeWaylandServer, cl: *Client, tl: *Toplevel, width: i32, height: i32) void {
        var states_buf: [9]u32 = undefined;
        var states_len: usize = 0;
        if (tl.maximized) {
            states_buf[states_len] = 1;
            states_len += 1;
        }
        if (tl.fullscreen) {
            states_buf[states_len] = 2;
            states_len += 1;
        }
        if (tl.activated) {
            states_buf[states_len] = 4;
            states_len += 1;
        }
        if (tl.tiled) for ([_]u32{ 5, 6, 7, 8 }) |s| {
            states_buf[states_len] = s;
            states_len += 1;
        };
        // SUSPENDED (xdg_wm_base v6): only to clients that bound v6.
        if (tl.suspended and (if (cl.findObj(tl.toplevel_id)) |o| o.version >= 6 else false)) {
            states_buf[states_len] = 9;
            states_len += 1;
        }

        var tw: WlWriter = .{};
        tw.putI32(width);
        tw.putI32(height);
        tw.putU32Array(states_buf[0..states_len]);
        cl.queueTx(tw.finish(tl.toplevel_id, 0));

        const ser = self.nextSerial();
        tl.last_configure_serial = ser;
        if (width > 0 and height > 0) {
            tl.last_configure_w = width;
            tl.last_configure_h = height;
        }
        tl.configured = true;
        var sw: WlWriter = .{};
        sw.putU32(ser);
        cl.queueTx(sw.finish(tl.xdg_surface_id, 0));

        if (tl.surface_idx < self.surfaces.len) {
            const s = &self.surfaces[tl.surface_idx];
            if (s.used and s.held_frame_cb != 0) {
                sendCallbackDone(cl, s.held_frame_cb, @truncate(s.commit_count * 16));
                s.held_frame_cb = 0;
            }
        }
    }

    fn sendPopupConfigure(self: *NativeWaylandServer, cl: *Client, pp: *XdgPopup) void {
        var pw: WlWriter = .{};
        pw.putI32(pp.x);
        pw.putI32(pp.y);
        pw.putI32(pp.width);
        pw.putI32(pp.height);
        cl.queueTx(pw.finish(pp.popup_id, 0));

        const ser = self.nextSerial();
        pp.last_configure_serial = ser;
        pp.configured = true;
        var sw: WlWriter = .{};
        sw.putU32(ser);
        cl.queueTx(sw.finish(pp.xdg_surface_id, 0));
    }

    fn sendLayerConfigure(self: *NativeWaylandServer, cl: *Client, ls: *LayerSurface) void {
        const log = self.outputLogical(ls.output_slot);
        const ser = self.nextSerial();
        ls.last_configure_serial = ser;
        ls.configured = true;
        const box = arrangeLayers(&self.layer_surfaces, @floatFromInt(log[0]), @floatFromInt(log[1])).boxes[(@intFromPtr(ls) - @intFromPtr(&self.layer_surfaces)) / @sizeOf(LayerSurface)];
        const lw: u32 = if (ls.width > 0) ls.width else if (box) |b| @intFromFloat(@max(b[2], 1)) else @intCast(log[0]);
        const lh: u32 = if (ls.height > 0) ls.height else if (box) |b| @intFromFloat(@max(b[3], 1)) else @intCast(log[1]);
        var w: WlWriter = .{};
        w.putU32(ser);
        w.putU32(lw);
        w.putU32(lh);
        cl.queueTx(w.finish(ls.obj_id, 0));
    }

    fn destroyObj(cl: *Client, obj_id: u32) void {
        cl.removeObj(obj_id);
        sendDeleteId(cl, obj_id);
    }

    fn dispatch(self: *NativeWaylandServer, ci: usize, obj_id: u32, opcode: u16, body: []const u8) void {
        const cl = &self.clients[ci];
        const obj = cl.findObj(obj_id) orelse return;
        const kind = obj.kind;
        const slot_idx = obj.slot_idx;
        const obj_ver = obj.version;
        const obj_gen = obj.surface_gen;
        var pos: usize = 0;

        switch (kind) {
            .display => switch (opcode) {
                0 => {
                    const cb_id = readU32(body, &pos) orelse return;
                    if (!cl.newIdFree(cb_id)) return;
                    const ser = self.nextSerial();
                    if (self.virtual_input_count > 0 and self.deferred_sync_count < self.deferred_syncs.len) {
                        self.deferred_syncs[self.deferred_sync_count] = .{ .client_idx = @intCast(ci), .cb_id = cb_id, .serial = ser };
                        self.deferred_sync_count += 1;
                    } else sendCallbackDone(cl, cb_id, ser);
                },
                1 => {
                    const reg_id = readU32(body, &pos) orelse return;
                    if (!cl.addObj(reg_id, .registry, 1, 0)) return;
                    sendRegistryGlobal(cl, reg_id, GlobalId.compositor, "wl_compositor", 6);
                    sendRegistryGlobal(cl, reg_id, GlobalId.subcompositor, "wl_subcompositor", 1);
                    sendRegistryGlobal(cl, reg_id, GlobalId.shm, "wl_shm", 1);
                    sendRegistryGlobal(cl, reg_id, GlobalId.xdg_wm_base, "xdg_wm_base", 6);
                    sendRegistryGlobal(cl, reg_id, GlobalId.seat, "wl_seat", 9);
                    sendRegistryGlobal(cl, reg_id, GlobalId.output, "wl_output", 4);
                    for (self.heads[1..]) |hd| {
                        if (hd.used) sendRegistryGlobal(cl, reg_id, hd.name, "wl_output", 4);
                    }
                    sendRegistryGlobal(cl, reg_id, GlobalId.viewporter, "wp_viewporter", 1);
                    sendRegistryGlobal(cl, reg_id, GlobalId.fractional_scale_manager, "wp_fractional_scale_manager_v1", 1);
                    sendRegistryGlobal(cl, reg_id, GlobalId.xdg_decoration_manager, "zxdg_decoration_manager_v1", 1);
                    sendRegistryGlobal(cl, reg_id, GlobalId.layer_shell, "zwlr_layer_shell_v1", 4);
                    sendRegistryGlobal(cl, reg_id, GlobalId.data_device_manager, "wl_data_device_manager", 3);
                    sendRegistryGlobal(cl, reg_id, GlobalId.linux_dmabuf, "zwp_linux_dmabuf_v1", 4);
                    sendRegistryGlobal(cl, reg_id, GlobalId.screencopy_manager, "zwlr_screencopy_manager_v1", 3);
                    sendRegistryGlobal(cl, reg_id, GlobalId.toplevel_tag_manager, "xdg_toplevel_tag_manager_v1", 1);
                    if (self.syncobj_ops.import_timeline != null)
                        sendRegistryGlobal(cl, reg_id, GlobalId.syncobj_manager, "wp_linux_drm_syncobj_manager_v1", 1);
                    sendRegistryGlobal(cl, reg_id, GlobalId.presentation, "wp_presentation", 1);
                    sendRegistryGlobal(cl, reg_id, GlobalId.pointer_gestures, "zwp_pointer_gestures_v1", 3);
                    sendRegistryGlobal(cl, reg_id, GlobalId.cursor_shape_manager, "wp_cursor_shape_manager_v1", 1);
                    sendRegistryGlobal(cl, reg_id, GlobalId.data_control_manager, "zwlr_data_control_manager_v1", 2);
                    sendRegistryGlobal(cl, reg_id, GlobalId.ext_data_control_manager, "ext_data_control_manager_v1", 1);
                    sendRegistryGlobal(cl, reg_id, GlobalId.primary_selection_manager, "zwp_primary_selection_device_manager_v1", 1);
                    sendRegistryGlobal(cl, reg_id, GlobalId.virtual_keyboard_manager, "zwp_virtual_keyboard_manager_v1", 1);
                    sendRegistryGlobal(cl, reg_id, GlobalId.virtual_pointer_manager, "zwlr_virtual_pointer_manager_v1", 2);
                    sendRegistryGlobal(cl, reg_id, GlobalId.session_lock_manager, "ext_session_lock_manager_v1", 1);
                    sendRegistryGlobal(cl, reg_id, GlobalId.idle_notifier, "ext_idle_notifier_v1", 2);
                    sendRegistryGlobal(cl, reg_id, GlobalId.idle_inhibit_manager, "zwp_idle_inhibit_manager_v1", 1);
                    sendRegistryGlobal(cl, reg_id, GlobalId.output_power_manager, "zwlr_output_power_manager_v1", 1);
                    sendRegistryGlobal(cl, reg_id, GlobalId.activation, "xdg_activation_v1", 1);
                    sendRegistryGlobal(cl, reg_id, GlobalId.relative_pointer_manager, "zwp_relative_pointer_manager_v1", 1);
                    sendRegistryGlobal(cl, reg_id, GlobalId.pointer_constraints, "zwp_pointer_constraints_v1", 1);
                    sendRegistryGlobal(cl, reg_id, GlobalId.shortcuts_inhibit_manager, "zwp_keyboard_shortcuts_inhibit_manager_v1", 1);
                    sendRegistryGlobal(cl, reg_id, GlobalId.system_bell, "xdg_system_bell_v1", 1);
                    sendRegistryGlobal(cl, reg_id, GlobalId.ftl_manager, "zwlr_foreign_toplevel_manager_v1", 3);
                    sendRegistryGlobal(cl, reg_id, GlobalId.ext_ftl_list, "ext_foreign_toplevel_list_v1", 1);
                    // grim and slurp read the output layout from xdg-output; without it they guess before wl_output's events arrive (0x0).
                    sendRegistryGlobal(cl, reg_id, GlobalId.xdg_output_manager, "zxdg_output_manager_v1", 3);
                },
                else => {},
            },
            .registry => {
                if (opcode == 0) {
                    const gname = readU32(body, &pos) orelse return;
                    _ = readString(body, &pos) orelse return;
                    const ver = readU32(body, &pos) orelse return;
                    const new_id = readU32(body, &pos) orelse return;
                    switch (gname) {
                        GlobalId.compositor => _ = cl.addObj(new_id, .compositor, ver, 0),
                        GlobalId.subcompositor => _ = cl.addObj(new_id, .subcompositor, ver, 0),
                        GlobalId.shm => {
                            _ = cl.addObj(new_id, .shm, ver, 0);
                            for ([_]u32{ 0, 1 }) |fmt| {
                                var w: WlWriter = .{};
                                w.putU32(fmt);
                                cl.queueTx(w.finish(new_id, 0));
                            }
                        },
                        GlobalId.xdg_wm_base => _ = cl.addObj(new_id, .xdg_wm_base, ver, 0),
                        GlobalId.seat => {
                            _ = cl.addObj(new_id, .seat, ver, 0);
                            var w: WlWriter = .{};
                            w.putU32(3);
                            cl.queueTx(w.finish(new_id, 0));
                            if (ver >= 2) {
                                var nw: WlWriter = .{};
                                nw.putString("seat0");
                                cl.queueTx(nw.finish(new_id, 1));
                            }
                        },
                        GlobalId.output => self.bindOutput(ci, new_id, 0, ver),
                        GlobalId.viewporter => _ = cl.addObj(new_id, .viewporter, ver, 0),
                        GlobalId.fractional_scale_manager => _ = cl.addObj(new_id, .fractional_scale_manager, ver, 0),
                        GlobalId.xdg_decoration_manager => _ = cl.addObj(new_id, .xdg_decoration_manager, ver, 0),
                        GlobalId.layer_shell => _ = cl.addObj(new_id, .layer_shell, ver, 0),
                        GlobalId.data_device_manager => _ = cl.addObj(new_id, .data_device_manager, ver, 0),
                        GlobalId.linux_dmabuf => {
                            _ = cl.addObj(new_id, .linux_dmabuf, @min(ver, 4), 0);
                            // v4 clients learn formats from the feedback object instead:
                            // the protocol says format and modifier are not sent to them.
                            if (ver < 4) for (dmabuf_formats) |fmt| {
                                var fw: WlWriter = .{};
                                fw.putU32(fmt);
                                cl.queueTx(fw.finish(new_id, 0));
                                var modw: WlWriter = .{};
                                modw.putU32(fmt);
                                modw.putU32(0);
                                modw.putU32(0);
                                cl.queueTx(modw.finish(new_id, 1));
                            };
                        },
                        GlobalId.screencopy_manager => _ = cl.addObj(new_id, .screencopy_manager, ver, 0),
                        GlobalId.toplevel_tag_manager => _ = cl.addObj(new_id, .toplevel_tag_manager, @min(ver, 1), 0),
                        GlobalId.syncobj_manager => {
                            if (self.syncobj_ops.import_timeline != null) _ = cl.addObj(new_id, .syncobj_manager, @min(ver, 1), 0);
                        },
                        GlobalId.presentation => {
                            if (!cl.addObj(new_id, .presentation, @min(ver, 1), 0)) return;
                            var w: WlWriter = .{};
                            w.putU32(1);
                            cl.queueTx(w.finish(new_id, 0));
                        },
                        GlobalId.pointer_gestures => _ = cl.addObj(new_id, .pointer_gestures, @min(ver, 3), 0),
                        GlobalId.cursor_shape_manager => _ = cl.addObj(new_id, .cursor_shape_manager, @min(ver, 1), 0),
                        GlobalId.data_control_manager => _ = cl.addObj(new_id, .data_control_manager, @min(ver, 2), 0),
                        GlobalId.ext_data_control_manager => _ = cl.addObj(new_id, .ext_data_control_manager, @min(ver, 1), 0),
                        GlobalId.primary_selection_manager => _ = cl.addObj(new_id, .primary_selection_manager, @min(ver, 1), 0),
                        GlobalId.virtual_keyboard_manager => _ = cl.addObj(new_id, .virtual_keyboard_manager, @min(ver, 1), 0),
                        GlobalId.virtual_pointer_manager => _ = cl.addObj(new_id, .virtual_pointer_manager, @min(ver, 2), 0),
                        GlobalId.session_lock_manager => _ = cl.addObj(new_id, .session_lock_manager, @min(ver, 1), 0),
                        GlobalId.idle_notifier => _ = cl.addObj(new_id, .idle_notifier, @min(ver, 2), 0),
                        GlobalId.idle_inhibit_manager => _ = cl.addObj(new_id, .idle_inhibit_manager, @min(ver, 1), 0),
                        GlobalId.output_power_manager => _ = cl.addObj(new_id, .output_power_manager, @min(ver, 1), 0),
                        GlobalId.activation => _ = cl.addObj(new_id, .activation, @min(ver, 1), 0),
                        GlobalId.relative_pointer_manager => _ = cl.addObj(new_id, .relative_pointer_manager, 1, 0),
                        GlobalId.pointer_constraints => _ = cl.addObj(new_id, .pointer_constraints, 1, 0),
                        GlobalId.shortcuts_inhibit_manager => _ = cl.addObj(new_id, .shortcuts_inhibit_manager, 1, 0),
                        GlobalId.system_bell => _ = cl.addObj(new_id, .system_bell, 1, 0),
                        GlobalId.ftl_manager => if (cl.addObj(new_id, .ftl_manager, @min(ver, 3), 0)) {
                            for (&self.toplevels, 0..) |*tl, ti| if (tl.used and tl.ftl_listed) self.ftlAnnounceTo(ci, new_id, .ftl_handle, @intCast(ti));
                        },
                        GlobalId.ext_ftl_list => if (cl.addObj(new_id, .ext_ftl_list, 1, 0)) {
                            for (&self.toplevels, 0..) |*tl, ti| if (tl.used and tl.ftl_listed) self.ftlAnnounceTo(ci, new_id, .ext_ftl_handle, @intCast(ti));
                        },
                        GlobalId.xdg_output_manager => _ = cl.addObj(new_id, .xdg_output_manager, @min(ver, 3), 0),
                        else => if (self.outputSlotOfName(gname)) |slot| {
                            self.bindOutput(ci, new_id, slot, ver);
                        } else if (gname >= 64) {
                            _ = cl.addObj(new_id, .output, @min(ver, 4), OUTPUT_GONE);
                        },
                    }
                }
            },
            .compositor => switch (opcode) {
                0 => {
                    const sid = readU32(body, &pos) orelse return;
                    if (self.overShare(ci, .surface)) return noMemory(cl, "no surface slot left for this client");
                    for (&self.surfaces, 0..) |*s, si| {
                        if (!s.used) {
                            s.* = .{ .used = true, .client_idx = @intCast(ci), .obj_id = sid, .gen = self.nextGen() };
                            _ = cl.addObjGen(sid, .surface, obj_ver, @intCast(si), s.gen);
                            break;
                        }
                    }
                },
                1 => {
                    const rid = readU32(body, &pos) orelse return;
                    for (&self.regions, 0..) |*r, ri| if (!r.used) {
                        if (!cl.addObj(rid, .region, 1, @intCast(ri))) return;
                        r.* = .{ .used = true, .client_idx = @intCast(ci) };
                        return;
                    };
                    _ = cl.addObj(rid, .region, 1, MAX_REGIONS);
                },
                else => {},
            },
            .subcompositor => switch (opcode) {
                0 => destroyObj(cl, obj_id),
                1 => {
                    const ssid = readU32(body, &pos) orelse return;
                    const surf_id = readU32(body, &pos) orelse return;
                    const parent_id = readU32(body, &pos) orelse return;
                    const s_idx = self.resolveSurface(ci, surf_id, .surface) orelse return;
                    const p_idx = self.resolveSurface(ci, parent_id, .surface) orelse return;
                    var top: i32 = 0;
                    for (self.subsurfaces) |o| if (o.used and o.parent_surface_idx == p_idx) {
                        top = @max(top, o.z_order + 1);
                    };
                    for (&self.subsurfaces, 0..) |*ss, ssi| {
                        if (!ss.used) {
                            ss.* = .{
                                .used = true,
                                .client_idx = @intCast(ci),
                                .surface_idx = s_idx,
                                .parent_surface_idx = p_idx,
                                .z_order = top,
                            };
                            _ = cl.addObj(ssid, .subsurface, 1, @intCast(ssi));
                            break;
                        }
                    }
                },
                else => {},
            },
            .subsurface => {
                if (slot_idx >= self.subsurfaces.len) return;
                const ss = &self.subsurfaces[slot_idx];
                switch (opcode) {
                    0 => {
                        ss.* = .{};
                        destroyObj(cl, obj_id);
                    },
                    1 => {
                        ss.x = readI32(body, &pos) orelse return;
                        ss.y = readI32(body, &pos) orelse return;
                    },
                    2, 3 => {
                        const sib = self.surfaceIdxOf(cl, readU32(body, &pos) orelse return);
                        if (sib == null or !self.restack(ss, sib.?, opcode == 2)) postError(cl, obj_id, 0, "not a sibling or the parent");
                    },
                    4 => ss.sync = true,
                    5 => ss.sync = false,
                    else => {},
                }
            },
            .region => {
                const r: ?*Region = if (slot_idx < self.regions.len) &self.regions[slot_idx] else null;
                switch (opcode) {
                    0 => {
                        if (r) |rg| rg.* = .{};
                        destroyObj(cl, obj_id);
                    },
                    1, 2 => {
                        const b: clip.Box = .{
                            .x = readI32(body, &pos) orelse return,
                            .y = readI32(body, &pos) orelse return,
                            .w = readI32(body, &pos) orelse return,
                            .h = readI32(body, &pos) orelse return,
                        };
                        const rg = r orelse return;
                        if (opcode == 1) rg.add(b) else rg.boxes.subtract(b);
                    },
                    else => {},
                }
            },
            .shm => {
                if (opcode == 0) {
                    const pid = readU32(body, &pos) orelse return;
                    const size = readI32(body, &pos) orelse return;
                    const fd = cl.takeRxFd() orelse return;
                    if (size <= 0) {
                        _ = linux.close(fd);
                        return;
                    }
                    for (&self.pools, 0..) |*p, pi| {
                        if (!p.used) {
                            p.* = .{ .used = true, .client_idx = @intCast(ci), .fd = fd, .size = @intCast(size) };
                            _ = cl.addObj(pid, .shm_pool, 1, @intCast(pi));
                            return;
                        }
                    }
                    _ = linux.close(fd);
                }
            },
            .shm_pool => switch (opcode) {
                0 => {
                    const bid = readU32(body, &pos) orelse return;
                    const offset = readI32(body, &pos) orelse return;
                    const bw = readI32(body, &pos) orelse return;
                    const bh = readI32(body, &pos) orelse return;
                    const stride = readI32(body, &pos) orelse return;
                    const fmt = readU32(body, &pos) orelse return;
                    for (&self.buffers, 0..) |*b, bi| {
                        if (!b.used) {
                            b.* = .{
                                .used = true,
                                .client_idx = @intCast(ci),
                                .obj_id = bid,
                                .kind = .shm,
                                .pool_idx = slot_idx,
                                .offset = @intCast(@max(offset, 0)),
                                .width = bw,
                                .height = bh,
                                .stride = stride,
                                .format = fmt,
                            };
                            _ = cl.addObj(bid, .buffer, 1, @intCast(bi));
                            break;
                        }
                    }
                },
                1 => {
                    if (slot_idx < self.pools.len) {
                        self.pools[slot_idx].orphaned = true;
                        self.releaseOrphanPool(slot_idx);
                    }
                    destroyObj(cl, obj_id);
                },
                2 => {
                    const sz = readI32(body, &pos) orelse return;
                    if (slot_idx < self.pools.len and sz > 0) self.pools[slot_idx].size = @intCast(sz);
                },
                else => {},
            },
            .buffer => {
                if (opcode == 0) {
                    if (slot_idx < self.buffers.len) {
                        const b = &self.buffers[slot_idx];
                        const pool: ?u16 = if (b.used and b.kind == .shm) b.pool_idx else null;
                        b.deinit();
                        if (pool) |pi| self.releaseOrphanPool(pi);
                    }
                    self.forgetBuffer(ci, obj_id);
                    destroyObj(cl, obj_id);
                }
            },
            .surface => {
                const si = self.resolveSurface(ci, obj_id, .surface) orelse {
                    if (opcode == 0) destroyObj(cl, obj_id);
                    return;
                };
                const surf = &self.surfaces[si];
                switch (opcode) {
                    0 => {
                        self.retireBuffer(ci, surf.held_serial, surf.held_buffer, null);
                        self.freeSurface(si);
                        destroyObj(cl, obj_id);
                    },
                    1 => {
                        surf.pending.buffer_obj_id = readU32(body, &pos) orelse return;
                        surf.pending.attached = true;
                        if (self.syncSurfaceFor(si)) |ss| ss.pending_attach = surf.pending.buffer_obj_id != 0;
                    },
                    2, 9 => {
                        const dx = readI32(body, &pos) orelse return;
                        const dy = readI32(body, &pos) orelse return;
                        const dw = readI32(body, &pos) orelse return;
                        const dh = readI32(body, &pos) orelse return;
                        const b: clip.Box = .{ .x = dx, .y = dy, .w = dw, .h = dh };
                        if (surf.pending.has_damage) {
                            const nx0 = @min(surf.pending.damage.x, b.x);
                            const ny0 = @min(surf.pending.damage.y, b.y);
                            const nx1 = @max(surf.pending.damage.x + surf.pending.damage.w, b.x + b.w);
                            const ny1 = @max(surf.pending.damage.y + surf.pending.damage.h, b.y + b.h);
                            surf.pending.damage = .{ .x = nx0, .y = ny0, .w = nx1 - nx0, .h = ny1 - ny0 };
                        } else {
                            surf.pending.damage = b;
                        }
                        surf.pending.has_damage = true;
                    },
                    3 => {
                        const cb_id = readU32(body, &pos) orelse return;
                        if (!cl.newIdFree(cb_id)) return;
                        surf.pending.frame_cb_id = cb_id;
                    },
                    6 => switch (blk: {
                        for (self.toplevels) |tl| {
                            if (tl.used and tl.surface_idx == si) surf.pending.acked_serial = tl.acked_serial;
                        }
                        break :blk self.commitSync(cl, si);
                    }) {
                        .reject, .hold => {},
                        .apply => |rel| self.applyCommit(ci, si, takePending(surf), rel),
                    },
                    8 => {
                        surf.pending.buffer_scale = @max(readI32(body, &pos) orelse 1, 1);
                    },
                    else => {},
                }
            },
            .xdg_wm_base => switch (opcode) {
                0 => destroyObj(cl, obj_id),
                1 => {
                    const pid = readU32(body, &pos) orelse return;
                    for (&self.positioners, 0..) |*ps, psi| {
                        if (!ps.used) {
                            ps.* = .{ .used = true, .client_idx = @intCast(ci) };
                            _ = cl.addObj(pid, .xdg_positioner, obj_ver, @intCast(psi));
                            break;
                        }
                    }
                },
                2 => {
                    const xsid = readU32(body, &pos) orelse return;
                    const surf_obj_id = readU32(body, &pos) orelse return;
                    const si = self.resolveSurface(ci, surf_obj_id, .surface) orelse return;
                    _ = cl.addObjGen(xsid, .xdg_surface, obj_ver, si, self.surfaces[si].gen);
                },
                3 => {
                    cl.last_pong_serial = readU32(body, &pos) orelse return;
                },
                else => {},
            },
            .xdg_positioner => {
                if (slot_idx >= self.positioners.len) return;
                const ps = &self.positioners[slot_idx];
                switch (opcode) {
                    0 => {
                        ps.* = .{};
                        destroyObj(cl, obj_id);
                    },
                    1 => {
                        ps.width = readI32(body, &pos) orelse return;
                        ps.height = readI32(body, &pos) orelse return;
                    },
                    2 => {
                        ps.anchor_x = readI32(body, &pos) orelse return;
                        ps.anchor_y = readI32(body, &pos) orelse return;
                        ps.anchor_w = readI32(body, &pos) orelse return;
                        ps.anchor_h = readI32(body, &pos) orelse return;
                    },
                    3 => ps.anchor = readU32(body, &pos) orelse return,
                    4 => ps.gravity = readU32(body, &pos) orelse return,
                    5 => ps.constraint_adjustment = readU32(body, &pos) orelse return,
                    6 => {
                        ps.offset_x = readI32(body, &pos) orelse return;
                        ps.offset_y = readI32(body, &pos) orelse return;
                    },
                    7 => ps.reactive = true,
                    else => {},
                }
            },
            .xdg_surface => switch (opcode) {
                0 => destroyObj(cl, obj_id),
                1 => {
                    const tid = readU32(body, &pos) orelse return;
                    const si = self.resolveSurface(ci, obj_id, .xdg_surface) orelse return;
                    if (self.overShare(ci, .toplevel)) return noMemory(cl, "no toplevel slot left for this client");
                    for (&self.toplevels, 0..) |*tl, ti| {
                        if (!tl.used) {
                            tl.* = .{
                                .used = true,
                                .gen = self.nextGen(),
                                .client_idx = @intCast(ci),
                                .surface_idx = si,
                                .xdg_surface_id = obj_id,
                                .toplevel_id = tid,
                            };
                            _ = cl.addObjGen(tid, .xdg_toplevel, obj_ver, @intCast(ti), tl.gen);
                            break;
                        }
                    }
                },
                2 => {
                    const ppid = readU32(body, &pos) orelse return;
                    const parent_xs_id = readU32(body, &pos) orelse return;
                    const pos_id = readU32(body, &pos) orelse return;
                    const si = self.resolveSurface(ci, obj_id, .xdg_surface) orelse return;
                    const pos_obj = cl.findObj(pos_id) orelse return;
                    if (pos_obj.kind != .xdg_positioner or pos_obj.slot_idx >= self.positioners.len) return;
                    const ps = &self.positioners[pos_obj.slot_idx];
                    const parent_surf_idx: u16 = if (parent_xs_id != 0)
                        (self.resolveSurface(ci, parent_xs_id, .xdg_surface) orelse return)
                    else
                        0;
                    for (&self.popups, 0..) |*pp, pi| {
                        if (!pp.used) {
                            pp.* = .{
                                .used = true,
                                .client_idx = @intCast(ci),
                                .surface_idx = si,
                                .parent_surface_idx = parent_surf_idx,
                                .xdg_surface_id = obj_id,
                                .popup_id = ppid,
                            };
                            self.placePopupSlot(pp, ps.*);
                            _ = cl.addObj(ppid, .xdg_popup, obj_ver, @intCast(pi));
                            break;
                        }
                    }
                },
                3 => {
                    const si = self.resolveSurface(ci, obj_id, .xdg_surface) orelse return;
                    const gx = readI32(body, &pos) orelse return;
                    const gy = readI32(body, &pos) orelse return;
                    const gw = readI32(body, &pos) orelse return;
                    const gh = readI32(body, &pos) orelse return;
                    self.surfaces[si].pending.window_geom = .{ .x = gx, .y = gy, .w = gw, .h = gh };
                    self.surfaces[si].pending.has_window_geom = true;
                },
                4 => {
                    const ser = readU32(body, &pos) orelse return;
                    for (&self.toplevels) |*tl| {
                        if (tl.used and tl.client_idx == ci and tl.xdg_surface_id == obj_id) tl.acked_serial = ser;
                    }
                    for (&self.popups) |*pp| {
                        if (pp.used and pp.client_idx == ci and pp.xdg_surface_id == obj_id) pp.acked_serial = ser;
                    }
                },
                else => {},
            },
            .xdg_toplevel => {
                const ti = self.resolveToplevel(ci, obj_id, .xdg_toplevel) orelse {
                    if (opcode == 0) destroyObj(cl, obj_id);
                    return;
                };
                const tl = &self.toplevels[ti];
                const log_w = @divTrunc(self.output_w, @max(self.output_scale, 1));
                const log_h = @divTrunc(self.output_h, @max(self.output_scale, 1));
                switch (opcode) {
                    0 => {
                        if (tl.ftl_listed) self.ftlUnlist(ti);
                        tl.* = .{};
                        destroyObj(cl, obj_id);
                    },
                    1 => tl.parent_toplevel_id = readU32(body, &pos) orelse return,
                    2 => {
                        const s = readString(body, &pos) orelse return;
                        const n = @min(s.len, tl.title_buf.len);
                        @memcpy(tl.title_buf[0..n], s[0..n]);
                        tl.title_len = n;
                    },
                    3 => {
                        const s = readString(body, &pos) orelse return;
                        const n = @min(s.len, tl.app_id_buf.len);
                        @memcpy(tl.app_id_buf[0..n], s[0..n]);
                        tl.app_id_len = n;
                    },
                    7, 8 => {
                        const mw = readI32(body, &pos) orelse return;
                        const mh = readI32(body, &pos) orelse return;
                        if (tl.surface_idx >= self.surfaces.len) return;
                        const pending = &self.surfaces[tl.surface_idx].pending;
                        if (opcode == 7) pending.max_size = .{ mw, mh } else pending.min_size = .{ mw, mh };
                    },
                    9 => {
                        tl.maximized = true;
                        self.answerStateRequest(cl, tl, log_w, log_h);
                    },
                    10 => {
                        tl.maximized = false;
                        self.answerStateRequest(cl, tl, log_w, log_h);
                    },
                    11 => {
                        tl.fullscreen = true;
                        self.answerStateRequest(cl, tl, log_w, log_h);
                    },
                    12 => {
                        tl.fullscreen = false;
                        self.answerStateRequest(cl, tl, log_w, log_h);
                    },
                    else => {},
                }
            },
            .xdg_popup => {
                if (slot_idx >= self.popups.len) return;
                const pp = &self.popups[slot_idx];
                switch (opcode) {
                    0 => {
                        const old = pp.*;
                        pp.* = .{};
                        destroyObj(cl, obj_id);
                        self.popup_gen +%= 1;
                        self.popupLetsGo(old);
                    },
                    1 => self.popupGrab(ci, pp),
                    2 => {
                        const pos_id = readU32(body, &pos) orelse return;
                        const token = readU32(body, &pos) orelse return;
                        const pos_obj = cl.findObj(pos_id) orelse return;
                        if (pos_obj.kind != .xdg_positioner or pos_obj.slot_idx >= self.positioners.len) return;
                        self.placePopupSlot(pp, self.positioners[pos_obj.slot_idx]);
                        var rw: WlWriter = .{};
                        rw.putU32(token);
                        cl.queueTx(rw.finish(pp.popup_id, 2));
                        self.sendPopupConfigure(cl, pp);
                    },
                    else => {},
                }
            },
            .seat => switch (opcode) {
                0 => {
                    const pid = readU32(body, &pos) orelse return;
                    _ = cl.addObj(pid, .pointer, obj_ver, 0);
                },
                1 => {
                    const kid = readU32(body, &pos) orelse return;
                    _ = cl.addObj(kid, .keyboard, obj_ver, 0);
                    const km_txt = evdev.minimalXkbKeymapText(self.layout);
                    if (sgtg2.createSealedMemfd("segel-keymap", km_txt.len + 1)) |kfd| {
                        defer _ = linux.close(kfd);
                        _ = linux.write(kfd, km_txt.ptr, km_txt.len);
                        var nul = [_]u8{0};
                        _ = linux.write(kfd, &nul, 1);
                        var w: WlWriter = .{};
                        w.putU32(1);
                        w.putU32(@intCast(km_txt.len + 1));
                        _ = cl.sendEventWithFd(w.finish(kid, 0), kfd);
                    } else |_| {}
                    var rw: WlWriter = .{};
                    rw.putI32(self.repeat_rate);
                    rw.putI32(self.repeat_delay);
                    cl.queueTx(rw.finish(kid, 5));
                    if (self.surface(self.keyboardFocus())) |s| if (s.client_idx == ci) {
                        self.emitKeyboardEnterObj(cl, kid, s.obj_id);
                        _ = cl.flushTx();
                    };
                },
                3 => destroyObj(cl, obj_id),
                else => {},
            },
            .keyboard => {
                if (opcode == 0) destroyObj(cl, obj_id);
            },
            .pointer => switch (opcode) {
                0 => {
                    _ = readU32(body, &pos) orelse return;
                    const surf = readU32(body, &pos) orelse return;
                    const hx = readI32(body, &pos) orelse 0;
                    const hy = readI32(body, &pos) orelse 0;
                    if (surf == 0) {
                        self.cursor_none_client = @intCast(ci);
                        self.cursor_mode = .hidden;
                        if (self.cursor_surface_client != null and self.cursor_surface_client.? == ci) {
                            self.cursor_surface_idx = null;
                            self.cursor_surface_client = null;
                        }
                    } else {
                        if (self.cursorHiddenBy(ci)) self.cursor_none_client = null;
                        if (self.resolveSurface(ci, surf, .surface)) |si| {
                            self.cursor_mode = .surface;
                            self.cursor_surface_idx = si;
                            self.cursor_surface_client = @intCast(ci);
                            self.cursor_hotspot_x = hx;
                            self.cursor_hotspot_y = hy;
                        }
                    }
                },
                1 => destroyObj(cl, obj_id),
                else => {},
            },
            .output => {
                if (opcode == 0) destroyObj(cl, obj_id);
            },
            .xdg_output_manager => switch (opcode) {
                0 => destroyObj(cl, obj_id),
                1 => {
                    const xid = readU32(body, &pos) orelse return;
                    const out_id = readU32(body, &pos) orelse return;
                    const out = cl.findObj(out_id) orelse return;
                    if (out.kind != .output) return;
                    const slot = out.slot_idx;
                    const out_ver = out.version;
                    const ver = self_ver: {
                        const m = cl.findObj(obj_id) orelse return;
                        break :self_ver m.version;
                    };
                    if (!cl.addObj(xid, .xdg_output, ver, slot)) return;
                    self.sendXdgOutputInfo(cl, xid, ver, out_id, out_ver, slot);
                },
                else => {},
            },
            .xdg_output => {
                if (opcode == 0) destroyObj(cl, obj_id);
            },
            .viewporter => switch (opcode) {
                0 => destroyObj(cl, obj_id),
                1 => {
                    const vid = readU32(body, &pos) orelse return;
                    const surf_id = readU32(body, &pos) orelse return;
                    const si = self.resolveSurface(ci, surf_id, .surface) orelse return;
                    _ = cl.addObjGen(vid, .viewport, 1, si, self.surfaces[si].gen);
                },
                else => {},
            },
            .viewport => {
                switch (opcode) {
                    0 => destroyObj(cl, obj_id),
                    1 => {
                        const si = self.resolveSurface(ci, obj_id, .viewport) orelse return;
                        self.surfaces[si].pending.viewport_src[0] = readI32(body, &pos) orelse return;
                        self.surfaces[si].pending.viewport_src[1] = readI32(body, &pos) orelse return;
                        self.surfaces[si].pending.viewport_src[2] = readI32(body, &pos) orelse return;
                        self.surfaces[si].pending.viewport_src[3] = readI32(body, &pos) orelse return;
                    },
                    2 => {
                        const si = self.resolveSurface(ci, obj_id, .viewport) orelse return;
                        self.surfaces[si].pending.viewport_dst_w = readI32(body, &pos) orelse return;
                        self.surfaces[si].pending.viewport_dst_h = readI32(body, &pos) orelse return;
                    },
                    else => {},
                }
            },
            .fractional_scale_manager => switch (opcode) {
                0 => destroyObj(cl, obj_id),
                1 => {
                    const fid = readU32(body, &pos) orelse return;
                    const surf_id = readU32(body, &pos) orelse return;
                    const si = self.resolveSurface(ci, surf_id, .surface) orelse return;
                    if (!cl.addObjGen(fid, .fractional_scale, 1, si, self.surfaces[si].gen)) return;
                    var w: WlWriter = .{};
                    w.putU32(self.output_scale_120);
                    cl.queueTx(w.finish(fid, 0));
                },
                else => {},
            },
            .fractional_scale => {
                if (opcode == 0) destroyObj(cl, obj_id);
            },
            .xdg_decoration_manager => switch (opcode) {
                0 => destroyObj(cl, obj_id),
                1 => {
                    const did = readU32(body, &pos) orelse return;
                    const tid = readU32(body, &pos) orelse return;
                    const ti = self.resolveToplevel(ci, tid, .xdg_toplevel) orelse return;
                    if (!cl.addObjGen(did, .xdg_toplevel_decoration, 1, ti, self.toplevels[ti].gen)) return;
                    var w: WlWriter = .{};
                    w.putU32(2);
                    cl.queueTx(w.finish(did, 0));
                },
                else => {},
            },
            .xdg_toplevel_decoration => switch (opcode) {
                0 => destroyObj(cl, obj_id),
                1, 2 => {
                    if (self.resolveToplevel(ci, obj_id, .xdg_toplevel_decoration) == null) return;
                    var w: WlWriter = .{};
                    w.putU32(2);
                    cl.queueTx(w.finish(obj_id, 0));
                },
                else => {},
            },
            .layer_shell => switch (opcode) {
                0 => {
                    const lsid = readU32(body, &pos) orelse return;
                    const surf_id = readU32(body, &pos) orelse return;
                    const out_obj = readU32(body, &pos) orelse return;
                    const on_layer = readU32(body, &pos) orelse return;
                    const out_slot: u8 = if (cl.findObj(out_obj)) |o| (if (o.kind == .output and self.outputActive(o.slot_idx)) @intCast(o.slot_idx) else 0) else 0;
                    const ns = readString(body, &pos) orelse return;
                    const si = self.resolveSurface(ci, surf_id, .surface) orelse return;
                    for (&self.layer_surfaces, 0..) |*ls, lsi| {
                        if (!ls.used) {
                            ls.* = .{
                                .used = true,
                                .gen = self.nextGen(),
                                .client_idx = @intCast(ci),
                                .surface_idx = si,
                                .obj_id = lsid,
                                .layer = on_layer,
                                .output_slot = out_slot,
                            };
                            const n = @min(ns.len, ls.namespace_buf.len);
                            @memcpy(ls.namespace_buf[0..n], ns[0..n]);
                            ls.namespace_len = n;
                            _ = cl.addObj(lsid, .layer_surface, obj_ver, @intCast(lsi));
                            break;
                        }
                    }
                },
                1 => destroyObj(cl, obj_id),
                else => {},
            },
            .layer_surface => {
                if (slot_idx >= self.layer_surfaces.len) return;
                const ls = &self.layer_surfaces[slot_idx];
                switch (opcode) {
                    0 => {
                        ls.width = readU32(body, &pos) orelse return;
                        ls.height = readU32(body, &pos) orelse return;
                    },
                    1 => ls.anchor = readU32(body, &pos) orelse return,
                    2 => ls.exclusive_zone = readI32(body, &pos) orelse return,
                    3 => {
                        ls.margin_top = readI32(body, &pos) orelse return;
                        ls.margin_right = readI32(body, &pos) orelse return;
                        ls.margin_bottom = readI32(body, &pos) orelse return;
                        ls.margin_left = readI32(body, &pos) orelse return;
                    },
                    4 => ls.keyboard_interactivity = readU32(body, &pos) orelse return,
                    6 => ls.acked_serial = readU32(body, &pos) orelse return,
                    7 => {
                        const h = self.surfaceHandle(ls.surface_idx);
                        ls.* = .{};
                        destroyObj(cl, obj_id);
                        self.forgetClaims(h);
                    },
                    8 => ls.layer = readU32(body, &pos) orelse return,
                    else => {},
                }
            },
            .data_device_manager => switch (opcode) {
                0 => {
                    const dsid = readU32(body, &pos) orelse return;
                    self.createSource(cl, ci, dsid, obj_ver, .core);
                },
                1 => {
                    const ddid = readU32(body, &pos) orelse return;
                    _ = readU32(body, &pos) orelse return;
                    if (!cl.addObj(ddid, .data_device, obj_ver, 0)) return;
                    if (self.selection_source_idx != null) self.sendOffer(ci, ddid, .core, .clipboard, 5);
                },
                else => {},
            },
            .data_source => {
                if (slot_idx >= self.data_sources.len) return;
                const ds = &self.data_sources[slot_idx];
                switch (opcode) {
                    0 => {
                        const mime = readString(body, &pos) orelse return;
                        ds.addMime(mime);
                    },
                    1 => {
                        ds.* = .{};
                        self.forgetSource(slot_idx);
                        destroyObj(cl, obj_id);
                    },
                    2 => {
                        const dnd_actions = readU32(body, &pos) orelse return;
                        ds.dnd_actions = @truncate(dnd_actions & dnd_core.action_mask);
                        ds.dnd_actions_set = true;
                    },
                    else => {},
                }
            },
            .data_device => switch (opcode) {
                0 => {
                    const src_id = readU32(body, &pos) orelse return;
                    const origin_id = readU32(body, &pos) orelse return;
                    const icon_id = readU32(body, &pos) orelse return;
                    _ = readU32(body, &pos) orelse return; // serial
                    if (self.dnd.phase != .idle) return;
                    const origin_si = self.resolveSurface(ci, origin_id, .surface) orelse return;
                    const src = sourceFromId(cl, src_id);
                    if (src_id != 0 and (src == null or self.data_sources[src.?].family != .core)) return;
                    const icon_h: ?SurfaceHandle = if (icon_id != 0)
                        if (self.resolveSurface(ci, icon_id, .surface)) |isi| self.surfaceHandle(isi) else null
                    else
                        null;
                    if (self.surface(self.pointer_focus)) |ps| self.emitPointerLeave(ps.client_idx, ps.obj_id);
                    self.pointer_focus = null;
                    self.dnd = .{
                        .phase = dnd_core.step_dnd(self.dnd.phase, .start),
                        .source_idx = src,
                        .origin_client = @intCast(ci),
                        .origin_surface = self.surfaceHandle(origin_si),
                        .icon_surface = icon_h,
                    };
                },
                1 => {
                    const src_id = readU32(body, &pos) orelse return;
                    _ = readU32(body, &pos) orelse return;
                    const src = sourceFromId(cl, src_id);
                    if (src_id != 0 and (src == null or self.data_sources[src.?].family != .core)) return;
                    self.setSelection(.clipboard, src);
                },
                2 => destroyObj(cl, obj_id),
                else => {},
            },
            .data_offer => {
                if (slot_idx >= self.data_offers.len) return inertOfferRequest(cl, obj_id, opcode == 1, opcode == 2);
                const do = &self.data_offers[slot_idx];
                switch (opcode) {
                    0 => {
                        _ = readU32(body, &pos) orelse return; // serial
                        const mime = readNullableString(body, &pos) orelse return;
                        if (self.dnd.target_offer_idx == slot_idx) {
                            self.dnd.target_accepted = (mime != null);
                            self.dndSendSourceTarget(mime);
                        }
                    },
                    1 => {
                        const mime = readString(body, &pos) orelse return;
                        const fd = cl.takeRxFd() orelse return;
                        if (!self.forwardReceive(slot_idx, mime, fd)) _ = linux.close(fd);
                    },
                    2 => {
                        if (self.dnd.target_offer_idx == slot_idx and self.dnd.phase == .dropped) {
                            self.dndCancel();
                        } else {
                            do.* = .{};
                        }
                        destroyObj(cl, obj_id);
                    },
                    3 => {
                        if (self.dnd.target_offer_idx == slot_idx and self.dnd.phase == .dropped) {
                            self.dndSendSourceEvent(4, 3); // dnd_finished
                            self.dnd.target_offer_idx = null;
                            self.dnd = .{};
                            self.dnd.phase = dnd_core.step_dnd(.dropped, .finish);
                        }
                    },
                    4 => {
                        const dnd_actions = readU32(body, &pos) orelse return;
                        const preferred = readU32(body, &pos) orelse return;
                        if (self.dnd.target_offer_idx == slot_idx) {
                            self.dnd.target_actions = dnd_actions;
                            self.dnd.target_preferred = preferred;
                            self.dndUpdateAction(slot_idx);
                        }
                    },
                    else => {},
                }
            },
            .linux_dmabuf => switch (opcode) {
                0 => destroyObj(cl, obj_id),
                1 => {
                    const pid = readU32(body, &pos) orelse return;
                    for (&self.dmabuf_params, 0..) |*dp, dpi| {
                        if (!dp.used) {
                            dp.* = .{ .used = true, .client_idx = @intCast(ci) };
                            _ = cl.addObj(pid, .linux_buffer_params, obj_ver, @intCast(dpi));
                            break;
                        }
                    }
                },
                2, 3 => {
                    const fid = readU32(body, &pos) orelse return;
                    const si: ?u16 = if (opcode == 3) self.resolveSurface(ci, readU32(body, &pos) orelse return, .surface) else null;
                    const gen = if (si) |i| self.surfaces[i].gen else 0;
                    if (!cl.addObjGen(fid, .dmabuf_feedback, obj_ver, si orelse INERT_SURFACE, gen)) return;
                    self.sendDmabufFeedback(cl, fid, si != null and si == self.scanout_surface);
                },
                else => {},
            },
            .dmabuf_feedback => if (opcode == 0) destroyObj(cl, obj_id),
            .linux_buffer_params => {
                if (slot_idx >= self.dmabuf_params.len) return;
                const dp = &self.dmabuf_params[slot_idx];
                switch (opcode) {
                    0 => {
                        dp.deinit();
                        destroyObj(cl, obj_id);
                    },
                    1 => {
                        const plane_idx = readU32(body, &pos) orelse return;
                        const offset = readU32(body, &pos) orelse return;
                        const stride = readU32(body, &pos) orelse return;
                        const mod_hi = readU32(body, &pos) orelse return;
                        const mod_lo = readU32(body, &pos) orelse return;
                        const fd = cl.takeRxFd() orelse return;
                        if (plane_idx < 4) {
                            if (dp.planes[plane_idx].fd >= 0) _ = linux.close(dp.planes[plane_idx].fd);
                            dp.planes[plane_idx] = .{
                                .fd = fd,
                                .offset = offset,
                                .stride = stride,
                                .modifier = (@as(u64, mod_hi) << 32) | @as(u64, mod_lo),
                            };
                            if (plane_idx + 1 > dp.plane_count) dp.plane_count = @intCast(plane_idx + 1);
                        } else {
                            _ = linux.close(fd);
                        }
                    },
                    2, 3 => {
                        const is_immed = (opcode == 3);
                        const bid = if (is_immed) (readU32(body, &pos) orelse return) else cl.allocServerId();
                        const bw = readI32(body, &pos) orelse return;
                        const bh = readI32(body, &pos) orelse return;
                        const fmt = readU32(body, &pos) orelse return;
                        _ = readU32(body, &pos) orelse return;
                        for (&self.buffers, 0..) |*b, bi| {
                            if (!b.used) {
                                self.buffer_serial += 1;
                                b.* = .{
                                    .used = true,
                                    .client_idx = @intCast(ci),
                                    .obj_id = bid,
                                    .kind = .dmabuf,
                                    .serial = self.buffer_serial,
                                    .width = bw,
                                    .height = bh,
                                    .stride = @intCast(dp.planes[0].stride),
                                    .format = fmt,
                                    .dmabuf_planes = dp.planes,
                                    .dmabuf_plane_count = dp.plane_count,
                                };
                                for (&dp.planes) |*p| p.fd = -1;
                                dp.plane_count = 0;
                                _ = cl.addObj(bid, .buffer, 1, @intCast(bi));
                                if (!is_immed) {
                                    var cw: WlWriter = .{};
                                    cw.putU32(bid);
                                    cl.queueTx(cw.finish(obj_id, 0));
                                }
                                break;
                            }
                        }
                    },
                    else => {},
                }
            },
            .screencopy_manager => switch (opcode) {
                0, 1 => {
                    const fid = readU32(body, &pos) orelse return;
                    const ov_cur = (readI32(body, &pos) orelse return) != 0;
                    _ = readU32(body, &pos) orelse return;
                    var rx: i32 = 0;
                    var ry: i32 = 0;
                    var rw: i32 = self.output_w;
                    var rh: i32 = self.output_h;
                    if (opcode == 1) {
                        rx = readI32(body, &pos) orelse return;
                        ry = readI32(body, &pos) orelse return;
                        rw = readI32(body, &pos) orelse return;
                        rh = readI32(body, &pos) orelse return;
                    }
                    if (opcode == 1) {
                        const s120: i32 = @intCast(@max(self.output_scale_120, 120));
                        rx = @divTrunc(rx * s120, 120);
                        ry = @divTrunc(ry * s120, 120);
                        rw = @divTrunc(rw * s120, 120);
                        rh = @divTrunc(rh * s120, 120);
                    }
                    if (self.seat.sao or self.seat.locked) {
                        // Refuse screencopy while SAO or lockscreen is active (failed = event 3;
                        // 4 is damage, which a v1 client such as grim aborts on).
                        if (cl.addObj(fid, .screencopy_frame, obj.version, inert_slot)) {
                            var fw: WlWriter = .{};
                            cl.queueTx(fw.finish(fid, 3));
                        }
                        return;
                    }
                    for (&self.screencopy_frames, 0..) |*sf, sfi| {
                        if (!sf.used) {
                            sf.* = .{
                                .used = true,
                                .client_idx = @intCast(ci),
                                .obj_id = fid,
                                .overlay_cursor = ov_cur,
                                .x = rx,
                                .y = ry,
                                .width = @max(rw, 1),
                                .height = @max(rh, 1),
                                .version = obj.version,
                            };
                            _ = cl.addObj(fid, .screencopy_frame, obj.version, @intCast(sfi));
                            var bw: WlWriter = .{};
                            bw.putU32(1);
                            bw.putU32(@intCast(sf.width));
                            bw.putU32(@intCast(sf.height));
                            bw.putU32(@intCast(sf.width * 4));
                            cl.queueTx(bw.finish(fid, 0));
                            if (obj.version >= 3) {
                                var dw: WlWriter = .{};
                                cl.queueTx(dw.finish(fid, 6));
                            }
                            break;
                        }
                    }
                },
                2 => destroyObj(cl, obj_id),
                else => {},
            },
            .screencopy_frame => {
                if (slot_idx >= self.screencopy_frames.len) {
                    if (opcode == 1) destroyObj(cl, obj_id);
                    return;
                }
                const sf = &self.screencopy_frames[slot_idx];
                switch (opcode) {
                    0, 2 => {
                        const bid = readU32(body, &pos) orelse return;
                        if (sf.copy_pending or sf.ready_sent or sf.failed_sent) return;
                        sf.copied_buffer_id = bid;
                        sf.copy_pending = true;
                    },
                    1 => {
                        sf.* = .{};
                        destroyObj(cl, obj_id);
                    },
                    else => {},
                }
            },
            .toplevel_tag_manager => switch (opcode) {
                0 => destroyObj(cl, obj_id),
                1, 2 => {
                    const tl_id = readU32(body, &pos) orelse return;
                    const s = readString(body, &pos) orelse return;
                    const tl = self.findToplevelByObj(cl, tl_id) orelse return;
                    if (opcode == 1) {
                        const n = @min(s.len, tl.tag_buf.len);
                        @memcpy(tl.tag_buf[0..n], s[0..n]);
                        tl.tag_len = n;
                    } else {
                        const n = @min(s.len, tl.description_buf.len);
                        @memcpy(tl.description_buf[0..n], s[0..n]);
                        tl.description_len = n;
                    }
                },
                else => {},
            },
            .syncobj_manager => switch (opcode) {
                0 => destroyObj(cl, obj_id),
                1 => {
                    const id = readU32(body, &pos) orelse return;
                    const sid = readU32(body, &pos) orelse return;
                    const si = self.surfaceIdxOf(cl, sid) orelse return;
                    if (self.syncSurfaceFor(si) != null) return postError(cl, obj_id, 0, "surface already has a syncobj surface");
                    for (&self.sync_surfaces, 0..) |*ss, i| if (!ss.used) {
                        if (!cl.addObj(id, .syncobj_surface, 1, @intCast(i))) return;
                        ss.* = .{ .used = true, .client_idx = @intCast(ci), .obj_id = id, .surface_idx = si };
                        return;
                    };
                },
                2 => {
                    const id = readU32(body, &pos) orelse return;
                    const fd = cl.takeRxFd() orelse return;
                    defer _ = linux.close(fd);
                    self.reapTimelines();
                    if (self.overShare(ci, .timeline)) return noMemory(cl, "no timeline slot left for this client");
                    const imp = self.syncobj_ops.import_timeline orelse return;
                    const handle = imp(self.syncobj_ops.ctx, fd) orelse return postError(cl, obj_id, 1, "invalid timeline fd");
                    for (&self.sync_timelines, 0..) |*t, i| if (!t.used) {
                        if (!cl.addObj(id, .syncobj_timeline, 1, @intCast(i))) break;
                        t.* = .{ .used = true, .client_idx = @intCast(ci), .obj_id = id, .handle = handle };
                        return;
                    };
                    if (self.syncobj_ops.destroy_timeline) |f| f(self.syncobj_ops.ctx, handle);
                    noMemory(cl, "no object slot left for this timeline");
                },
                else => {},
            },
            .syncobj_timeline => if (opcode == 0) {
                if (slot_idx < self.sync_timelines.len) self.sync_timelines[slot_idx].obj_id = 0;
                destroyObj(cl, obj_id);
            },
            .syncobj_surface => {
                if (slot_idx >= self.sync_surfaces.len) return;
                const ss = &self.sync_surfaces[slot_idx];
                switch (opcode) {
                    0 => {
                        self.resetSyncSurface(ss);
                        destroyObj(cl, obj_id);
                    },
                    1, 2 => {
                        if (!ss.used) return postError(cl, obj_id, 1, "surface destroyed");
                        const sp = self.timelinePoint(cl, body, &pos) orelse return;
                        if (opcode == 1) ss.pending_acquire = sp else ss.pending_release = sp;
                    },
                    else => {},
                }
            },
            .presentation => switch (opcode) {
                0 => destroyObj(cl, obj_id),
                1 => {
                    const sid = readU32(body, &pos) orelse return;
                    const id = readU32(body, &pos) orelse return;
                    const si = self.surfaceIdxOf(cl, sid) orelse return;
                    for (&self.feedbacks, 0..) |*fb, i| if (!fb.used) {
                        if (!cl.addObj(id, .presentation_feedback, 1, @intCast(i))) return;
                        fb.* = .{ .used = true, .client_idx = @intCast(ci), .obj_id = id, .surface_idx = si };
                        return;
                    };
                    if (!cl.newIdFree(id)) return;
                    var w: WlWriter = .{};
                    cl.queueTx(w.finish(id, 2));
                    sendDeleteId(cl, id);
                },
                else => {},
            },
            .pointer_gestures => switch (opcode) {
                0, 1, 3 => {
                    const id = readU32(body, &pos) orelse return;
                    _ = readU32(body, &pos) orelse return;
                    const k: ObjKind = switch (opcode) {
                        0 => .gesture_swipe,
                        1 => .gesture_pinch,
                        else => .gesture_hold,
                    };
                    _ = cl.addObj(id, k, obj.version, 0);
                },
                2 => destroyObj(cl, obj_id),
                else => {},
            },
            .gesture_swipe, .gesture_pinch, .gesture_hold => if (opcode == 0) destroyObj(cl, obj_id),
            .cursor_shape_manager => switch (opcode) {
                0 => destroyObj(cl, obj_id),
                1, 2 => {
                    const id = readU32(body, &pos) orelse return;
                    _ = readU32(body, &pos) orelse return;
                    _ = cl.addObj(id, .cursor_shape_device, obj.version, 0);
                },
                else => {},
            },
            .cursor_shape_device => switch (opcode) {
                0 => destroyObj(cl, obj_id),
                1 => {
                    _ = readU32(body, &pos) orelse return;
                    const shape = readU32(body, &pos) orelse return;
                    if (shape < 1 or shape > 34) return postError(cl, obj_id, 1, "invalid shape");
                    self.cursor_shape = shape;
                    self.cursor_shape_client = @intCast(ci);
                    self.cursor_mode = .shape;
                    if (self.cursor_surface_client != null and self.cursor_surface_client.? == ci) {
                        self.cursor_surface_idx = null;
                        self.cursor_surface_client = null;
                    }
                    if (self.cursorHiddenBy(ci)) self.cursor_none_client = null;
                },
                else => {},
            },
            .primary_selection_manager, .data_control_manager, .ext_data_control_manager => {
                const fam: SelectionFamily = switch (kind) {
                    .primary_selection_manager => .primary,
                    .data_control_manager => .wlr_control,
                    else => .ext_control,
                };
                switch (opcode) {
                    0 => self.createSource(cl, ci, readU32(body, &pos) orelse return, obj.version, fam),
                    1 => {
                        const id = readU32(body, &pos) orelse return;
                        _ = readU32(body, &pos) orelse return;
                        const dk: ObjKind = switch (fam) {
                            .primary => .primary_selection_device,
                            .wlr_control => .data_control_device,
                            else => .ext_data_control_device,
                        };
                        if (!cl.addObj(id, dk, obj.version, 0)) return;
                        switch (fam) {
                            .primary => self.sendOffer(ci, id, .primary, .primary, 1),
                            .wlr_control => {
                                self.sendOffer(ci, id, .wlr_control, .clipboard, 1);
                                if (obj.version >= 2) self.sendOffer(ci, id, .wlr_control, .primary, 3);
                            },
                            else => {
                                self.sendOffer(ci, id, .ext_control, .clipboard, 1);
                                self.sendOffer(ci, id, .ext_control, .primary, 3);
                            },
                        }
                    },
                    2 => destroyObj(cl, obj_id),
                    else => {},
                }
            },
            .primary_selection_device, .data_control_device, .ext_data_control_device => switch (opcode) {
                0, 2 => {
                    if (kind == .primary_selection_device and opcode == 2) return;
                    const src_id = readU32(body, &pos) orelse return;
                    const want: SelectionFamily = switch (kind) {
                        .primary_selection_device => .primary,
                        .data_control_device => .wlr_control,
                        else => .ext_control,
                    };
                    const src = sourceFromId(cl, src_id);
                    if (src_id != 0 and (src == null or self.data_sources[src.?].family != want)) return;
                    const which: Selection = if (kind == .primary_selection_device or opcode == 2) .primary else .clipboard;
                    self.setSelection(which, src);
                },
                1 => destroyObj(cl, obj_id),
                else => {},
            },
            .primary_selection_source, .data_control_source, .ext_data_control_source => {
                if (slot_idx >= self.data_sources.len) return;
                const ds = &self.data_sources[slot_idx];
                switch (opcode) {
                    0 => ds.addMime(readString(body, &pos) orelse return),
                    1 => {
                        ds.* = .{};
                        self.forgetSource(slot_idx);
                        destroyObj(cl, obj_id);
                    },
                    else => {},
                }
            },
            .primary_selection_offer, .data_control_offer, .ext_data_control_offer => {
                if (slot_idx >= self.data_offers.len) return inertOfferRequest(cl, obj_id, opcode == 0, opcode == 1);
                switch (opcode) {
                    0 => {
                        const mime = readString(body, &pos) orelse return;
                        const fd = cl.takeRxFd() orelse return;
                        if (!self.forwardReceive(slot_idx, mime, fd)) _ = linux.close(fd);
                    },
                    1 => {
                        self.data_offers[slot_idx] = .{};
                        destroyObj(cl, obj_id);
                    },
                    else => {},
                }
            },
            .virtual_keyboard_manager => if (opcode == 0) {
                _ = readU32(body, &pos) orelse return;
                const id = readU32(body, &pos) orelse return;
                for (&self.virtual_keyboards, 0..) |*vk, i| if (!vk.used) {
                    if (!cl.addObj(id, .virtual_keyboard, 1, @intCast(i))) return;
                    vk.* = .{ .used = true, .client_idx = @intCast(ci), .obj_id = id };
                    return;
                };
            },
            .virtual_keyboard => {
                if (slot_idx >= self.virtual_keyboards.len) return;
                const vk = &self.virtual_keyboards[slot_idx];
                switch (opcode) {
                    0 => {
                        _ = readU32(body, &pos) orelse return;
                        const size = readU32(body, &pos) orelse return;
                        const fd = cl.takeRxFd() orelse return;
                        if (vk.keymap_fd >= 0) _ = linux.close(vk.keymap_fd);
                        vk.keymap_fd = fd;
                        vk.keymap_size = size;
                        vk.syms = readKeymapSyms(fd, size);
                        for (&self.clients) |*c| if (c.used and c.keymap_src == @as(i16, @intCast(slot_idx))) {
                            c.keymap_src = -2;
                        };
                    },
                    1 => {
                        const time_ms = readU32(body, &pos) orelse return;
                        const key = readU32(body, &pos) orelse return;
                        const state = readU32(body, &pos) orelse return;
                        if (vk.keymap_fd < 0) return postError(cl, obj_id, 0, "no keymap");
                        const to = self.seat.route(.virtual);
                        if (to == .drop) return;
                        const grab = to == .router;
                        if (key < 256) {
                            const bit = @as(u64, 1) << @intCast(key & 63);
                            const word = &vk.grabbed[key >> 6];
                            if (state != 0 and grab) {
                                word.* |= bit;
                                return self.pushVirtualKey(vk, key, true);
                            }
                            if (state == 0 and (word.* & bit) != 0) {
                                word.* &= ~bit;
                                return self.pushVirtualKey(vk, key, false);
                            }
                        } else if (state != 0 and grab) return;
                        const target = self.keyboardClient() orelse return;
                        self.ensureKeymap(target, @intCast(slot_idx));
                        self.emitKeyboardKey(target, time_ms, key, state != 0);
                    },
                    2 => {
                        if (self.seat.route(.virtual) == .drop) return;
                        const d = readU32(body, &pos) orelse return;
                        const la = readU32(body, &pos) orelse return;
                        const lo = readU32(body, &pos) orelse return;
                        const g = readU32(body, &pos) orelse return;
                        vk.mods = kmMods(d | la | lo);
                        if (vk.keymap_fd < 0) return postError(cl, obj_id, 0, "no keymap");
                        const target = self.keyboardClient() orelse return;
                        self.ensureKeymap(target, @intCast(slot_idx));
                        self.emitKeyboardModifiers(target, d, la, lo, g);
                    },
                    3 => {
                        self.dropVirtualKeyboard(slot_idx);
                        destroyObj(cl, obj_id);
                    },
                    else => {},
                }
            },
            .virtual_pointer_manager => switch (opcode) {
                0, 2 => {
                    _ = readU32(body, &pos) orelse return;
                    if (opcode == 2) _ = readU32(body, &pos) orelse return;
                    const id = readU32(body, &pos) orelse return;
                    _ = cl.addObj(id, .virtual_pointer, 1, 0);
                },
                1 => destroyObj(cl, obj_id),
                else => {},
            },
            .virtual_pointer => switch (opcode) {
                0 => {
                    _ = readU32(body, &pos) orelse return;
                    const dx = readI32(body, &pos) orelse return;
                    const dy = readI32(body, &pos) orelse return;
                    self.pushVirtualInput(.{ .motion = .{ .dx = fixedToF32(dx), .dy = fixedToF32(dy) } });
                },
                1 => {
                    _ = readU32(body, &pos) orelse return;
                    const x = readU32(body, &pos) orelse return;
                    const y = readU32(body, &pos) orelse return;
                    const xe = readU32(body, &pos) orelse return;
                    const ye = readU32(body, &pos) orelse return;
                    if (xe == 0 or ye == 0) return;
                    self.pushVirtualInput(.{ .motion_absolute = .{ .x = x, .y = y, .x_extent = xe, .y_extent = ye } });
                },
                2 => {
                    _ = readU32(body, &pos) orelse return;
                    const b = readU32(body, &pos) orelse return;
                    const st = readU32(body, &pos) orelse return;
                    self.pushVirtualInput(.{ .button = .{ .button = b, .pressed = st != 0 } });
                },
                3 => {
                    _ = readU32(body, &pos) orelse return;
                    const ax = readU32(body, &pos) orelse return;
                    const v = readI32(body, &pos) orelse return;
                    self.pushVirtualInput(.{ .axis = .{ .axis = ax, .value = fixedToF32(v) } });
                },
                4 => self.pushVirtualInput(.frame),
                8 => destroyObj(cl, obj_id),
                else => {},
            },
            .session_lock_manager => switch (opcode) {
                0 => destroyObj(cl, obj_id),
                1 => {
                    const id = readU32(body, &pos) orelse return;
                    if (!cl.addObj(id, .session_lock, 1, 0)) return;
                    var w: WlWriter = .{};
                    if (self.lock_client != null) {
                        cl.queueTx(w.finish(id, 1));
                        return;
                    }
                    self.lock_client = @intCast(ci);
                    self.lock_obj_id = id;
                    self.setLocked(true);
                    cl.queueTx(w.finish(id, 0));
                },
                else => {},
            },
            .session_lock => {
                const owner = self.lock_client == @as(u16, @intCast(ci)) and self.lock_obj_id == obj_id;
                switch (opcode) {
                    0 => {
                        if (owner) {
                            self.lock_client = null;
                            self.lock_obj_id = 0;
                        }
                        destroyObj(cl, obj_id);
                    },
                    1 => {
                        const id = readU32(body, &pos) orelse return;
                        const sid = readU32(body, &pos) orelse return;
                        _ = readU32(body, &pos) orelse return;
                        if (!owner) return;
                        const si = self.surfaceIdxOf(cl, sid) orelse return;
                        for (&self.lock_surfaces, 0..) |*ls, i| if (!ls.used) {
                            if (!cl.addObj(id, .session_lock_surface, 1, @intCast(i))) return;
                            ls.* = .{ .used = true, .client_idx = @intCast(ci), .obj_id = id, .surface_idx = si };
                            self.sendLockSurfaceConfigure(cl, ls);
                            self.claimLockSurface();
                            return;
                        };
                    },
                    2 => {
                        if (owner) {
                            self.lock_client = null;
                            self.lock_obj_id = 0;
                            for (&self.lock_surfaces) |*ls| if (ls.used and ls.client_idx == ci) {
                                ls.* = .{};
                            };
                            self.setLocked(false);
                            self.claimLockSurface();
                        }
                        destroyObj(cl, obj_id);
                    },
                    else => {},
                }
            },
            .session_lock_surface => {
                if (slot_idx >= self.lock_surfaces.len) return;
                switch (opcode) {
                    0 => {
                        self.lock_surfaces[slot_idx] = .{};
                        destroyObj(cl, obj_id);
                        self.claimLockSurface();
                    },
                    1 => self.lock_surfaces[slot_idx].acked_serial = readU32(body, &pos) orelse return,
                    else => {},
                }
            },
            .idle_notifier => switch (opcode) {
                0 => destroyObj(cl, obj_id),
                1, 2 => {
                    const id = readU32(body, &pos) orelse return;
                    const timeout = readU32(body, &pos) orelse return;
                    _ = readU32(body, &pos) orelse return;
                    for (&self.idle_notifications, 0..) |*n, i| if (!n.used) {
                        if (!cl.addObj(id, .idle_notification, 1, @intCast(i))) return;
                        n.* = .{ .used = true, .client_idx = @intCast(ci), .obj_id = id, .timeout_ms = timeout, .since_ms = self.now_ms, .input_only = opcode == 2 };
                        return;
                    };
                },
                else => {},
            },
            .idle_notification => if (opcode == 0) {
                if (slot_idx < self.idle_notifications.len) self.idle_notifications[slot_idx] = .{};
                destroyObj(cl, obj_id);
            },
            .idle_inhibit_manager => switch (opcode) {
                0 => destroyObj(cl, obj_id),
                1 => {
                    const id = readU32(body, &pos) orelse return;
                    const sid = readU32(body, &pos) orelse return;
                    const si = self.surfaceIdxOf(cl, sid) orelse return;
                    for (&self.idle_inhibitors, 0..) |*ih, i| if (!ih.used) {
                        if (!cl.addObj(id, .idle_inhibitor, 1, @intCast(i))) return;
                        ih.* = .{ .used = true, .client_idx = @intCast(ci), .obj_id = id, .surface_idx = si };
                        return;
                    };
                },
                else => {},
            },
            .idle_inhibitor => if (opcode == 0) {
                if (slot_idx < self.idle_inhibitors.len) self.idle_inhibitors[slot_idx] = .{};
                destroyObj(cl, obj_id);
            },
            .output_power_manager => switch (opcode) {
                0 => {
                    const id = readU32(body, &pos) orelse return;
                    const out_id = readU32(body, &pos) orelse return;
                    const o = cl.findObj(out_id) orelse return;
                    if (o.kind != .output) return;
                    const slot = o.slot_idx;
                    if (!cl.addObj(id, .output_power, 1, slot)) return;
                    var w: WlWriter = .{};
                    if (slot == OUTPUT_GONE or !self.outputActive(slot)) {
                        cl.queueTx(w.finish(id, 1));
                        return;
                    }
                    w.putU32(self.outputPowerMode(slot));
                    cl.queueTx(w.finish(id, 0));
                },
                1 => destroyObj(cl, obj_id),
                else => {},
            },
            .output_power => switch (opcode) {
                0 => {
                    const mode = readU32(body, &pos) orelse return;
                    if (mode > 1) return postError(cl, obj_id, 1, "invalid mode");
                    if (slot_idx == OUTPUT_GONE or !self.outputActive(slot_idx)) return;
                    self.setOutputPower(slot_idx, mode == 1);
                },
                1 => destroyObj(cl, obj_id),
                else => {},
            },
            .activation => switch (opcode) {
                0 => destroyObj(cl, obj_id),
                1 => {
                    const id = readU32(body, &pos) orelse return;
                    const slot = self.newActivationToken(ci, id) orelse return;
                    if (!cl.addObj(id, .activation_token, 1, slot)) self.activation_tokens[slot] = .{};
                },
                2 => {
                    const tok = readString(body, &pos) orelse return;
                    const sid = readU32(body, &pos) orelse return;
                    if (self.surfaceIdxOf(cl, sid) == null) return;
                    const at = self.findActivationToken(tok) orelse return;
                    self.pending_activation = .{ .client_idx = @intCast(ci), .surface_obj_id = sid, .focus = at.focus_ok };
                    at.* = .{};
                },
                else => {},
            },
            .activation_token => {
                if (slot_idx >= self.activation_tokens.len) return;
                const at = &self.activation_tokens[slot_idx];
                if (!at.used or at.obj_id != obj_id or at.client_idx != ci) {
                    if (opcode == 4) destroyObj(cl, obj_id);
                    return;
                }
                switch (opcode) {
                    0 => {
                        at.serial = readU32(body, &pos) orelse return;
                        at.has_seat = true;
                    },
                    1 => _ = readString(body, &pos) orelse return,
                    2 => at.surface_obj_id = readU32(body, &pos) orelse return,
                    3 => {
                        if (at.committed) return postError(cl, obj_id, 0, "token already used");
                        at.committed = true;
                        const from = self.surfaceOf(ci, at.surface_obj_id);
                        const has_kb = from != null and SurfaceHandle.eql(from, self.keyboardFocus());
                        at.focus_ok = at.has_seat and has_kb;
                        at.invalid = at.has_seat and at.surface_obj_id != 0 and !has_kb and (from == null or !SurfaceHandle.eql(from, self.pointer_focus));
                        var w: WlWriter = .{};
                        w.putString(at.token());
                        cl.queueTx(w.finish(obj_id, 0));
                    },
                    4 => {
                        if (!at.committed) at.* = .{} else at.obj_id = 0;
                        destroyObj(cl, obj_id);
                    },
                    else => {},
                }
            },
            .relative_pointer_manager => switch (opcode) {
                0 => destroyObj(cl, obj_id),
                1 => {
                    const id = readU32(body, &pos) orelse return;
                    _ = cl.addObj(id, .relative_pointer, 1, 0);
                },
                else => {},
            },
            .relative_pointer => if (opcode == 0) destroyObj(cl, obj_id),
            .pointer_constraints => switch (opcode) {
                0 => destroyObj(cl, obj_id),
                1, 2 => {
                    const id = readU32(body, &pos) orelse return;
                    const sid = readU32(body, &pos) orelse return;
                    _ = readU32(body, &pos) orelse return;
                    const rid = readU32(body, &pos) orelse return;
                    const lifetime = readU32(body, &pos) orelse return;
                    const si = self.surfaceIdxOf(cl, sid) orelse return;
                    if (lifetime != 1 and lifetime != 2) return postError(cl, obj_id, 0, "invalid lifetime");
                    if (self.constraintOn(si)) |old| if (self.constraints[old].spent) {
                        self.constraints[old] = .{};
                    };
                    if (self.constraintOn(si) != null) return postError(cl, obj_id, 1, "surface already constrained");
                    const okind: ObjKind = if (opcode == 1) .locked_pointer else .confined_pointer;
                    for (&self.constraints, 0..) |*pc, i| if (!pc.used) {
                        if (!cl.addObj(id, okind, 1, @intCast(i))) return;
                        pc.* = .{
                            .used = true,
                            .client_idx = @intCast(ci),
                            .obj_id = id,
                            .surface_idx = si,
                            .kind = if (opcode == 1) .lock else .confine,
                            .persistent = lifetime == 2,
                        };
                        if (self.regionOf(cl, rid)) |rg| {
                            pc.has_region = true;
                            pc.region = rg.boxes;
                        }
                        return;
                    };
                },
                else => {},
            },
            .locked_pointer, .confined_pointer => {
                const pc: ?*PointerConstraint = if (slot_idx < self.constraints.len and self.constraints[slot_idx].used and
                    self.constraints[slot_idx].obj_id == obj_id and self.constraints[slot_idx].client_idx == ci) &self.constraints[slot_idx] else null;
                const set_region_op: u16 = if (kind == .locked_pointer) 2 else 1;
                if (opcode == 0) {
                    if (pc) |p| p.* = .{};
                    destroyObj(cl, obj_id);
                } else if (opcode == set_region_op) {
                    const rid = readU32(body, &pos) orelse return;
                    const p = pc orelse return;
                    p.pending_region_set = true;
                    p.pending_has_region = false;
                    if (self.regionOf(cl, rid)) |rg| {
                        p.pending_has_region = true;
                        p.pending_region = rg.boxes;
                    }
                } else if (kind == .locked_pointer and opcode == 1) {
                    const x = readI32(body, &pos) orelse return;
                    const y = readI32(body, &pos) orelse return;
                    const p = pc orelse return;
                    p.pending_hint_set = true;
                    p.pending_hint_x = fixedToF32(x);
                    p.pending_hint_y = fixedToF32(y);
                }
            },
            .shortcuts_inhibit_manager => switch (opcode) {
                0 => destroyObj(cl, obj_id),
                1 => {
                    const id = readU32(body, &pos) orelse return;
                    const sid = readU32(body, &pos) orelse return;
                    _ = readU32(body, &pos) orelse return;
                    const si = self.surfaceIdxOf(cl, sid) orelse return;
                    for (self.shortcut_inhibitors) |ih| if (ih.used and ih.surface_idx == si)
                        return postError(cl, obj_id, 0, "already inhibited");
                    for (&self.shortcut_inhibitors, 0..) |*ih, i| if (!ih.used) {
                        if (!cl.addObj(id, .shortcuts_inhibitor, 1, @intCast(i))) return;
                        ih.* = .{ .used = true, .client_idx = @intCast(ci), .obj_id = id, .surface_idx = si };
                        return;
                    };
                },
                else => {},
            },
            .shortcuts_inhibitor => if (opcode == 0) {
                if (slot_idx < self.shortcut_inhibitors.len and
                    self.shortcut_inhibitors[slot_idx].used and
                    self.shortcut_inhibitors[slot_idx].client_idx == ci and
                    self.shortcut_inhibitors[slot_idx].obj_id == obj_id)
                    self.shortcut_inhibitors[slot_idx] = .{};
                destroyObj(cl, obj_id);
            },
            .system_bell => switch (opcode) {
                0 => destroyObj(cl, obj_id),
                1 => {
                    const sid = readU32(body, &pos) orelse return;
                    if (self.bell_count < self.bells.len) {
                        self.bells[self.bell_count] = .{ .client_idx = @intCast(ci), .surface_obj_id = sid };
                        self.bell_count += 1;
                    }
                },
                else => {},
            },
            .ftl_manager, .ext_ftl_list => if (opcode == 0) {
                var w: WlWriter = .{};
                cl.queueTx(w.finish(obj_id, 1));
                destroyObj(cl, obj_id);
            } else if (opcode == 1 and kind == .ext_ftl_list) destroyObj(cl, obj_id),
            .ext_ftl_handle => if (opcode == 0) destroyObj(cl, obj_id),
            .ftl_handle => switch (opcode) {
                7 => destroyObj(cl, obj_id),
                4, 5, 8, 9 => {
                    const h = self.toplevelHandle(slot_idx) orelse return;
                    if (h.gen != obj_gen) return;
                    if (self.ftl_request_count == self.ftl_requests.len) return;
                    self.ftl_requests[self.ftl_request_count] = .{ .tl = h, .kind = switch (opcode) {
                        4 => .activate,
                        5 => .close,
                        8 => .fullscreen,
                        else => .unfullscreen,
                    } };
                    self.ftl_request_count += 1;
                },
                else => {},
            },
            else => {},
        }
    }

    fn regionOf(self: *NativeWaylandServer, cl: *Client, id: u32) ?*Region {
        if (id == 0) return null;
        const o = cl.findObj(id) orelse return null;
        if (o.kind != .region or o.slot_idx >= self.regions.len or !self.regions[o.slot_idx].used) return null;
        return &self.regions[o.slot_idx];
    }

    pub fn constraintOn(self: *const NativeWaylandServer, surface_idx: u16) ?u16 {
        for (self.constraints, 0..) |pc, i| if (pc.used and pc.surface_idx == surface_idx) return @intCast(i);
        return null;
    }

    pub fn constraintFor(self: *const NativeWaylandServer, surface_idx: u16) ?u16 {
        const i = self.constraintOn(surface_idx) orelse return null;
        return if (self.constraints[i].spent) null else i;
    }

    pub fn activeConstraint(self: *const NativeWaylandServer) ?u16 {
        for (self.constraints, 0..) |pc, i| if (pc.used and pc.active) return @intCast(i);
        return null;
    }

    pub fn setConstraintActive(self: *NativeWaylandServer, idx: u16, on: bool) void {
        if (idx >= self.constraints.len) return;
        const pc = &self.constraints[idx];
        if (!pc.used or pc.active == on or (on and pc.spent)) return;
        pc.active = on;
        if (!on and !pc.persistent) pc.spent = true;
        const cl = &self.clients[pc.client_idx];
        if (!cl.used) return;
        var w: WlWriter = .{};
        cl.queueTx(w.finish(pc.obj_id, if (on) 0 else 1));
        _ = cl.flushTx();
    }

    fn latchConstraint(self: *NativeWaylandServer, surface_idx: u16) void {
        const i = self.constraintOn(surface_idx) orelse return;
        const pc = &self.constraints[i];
        if (pc.pending_region_set) {
            pc.has_region = pc.pending_has_region;
            pc.region = pc.pending_region;
            pc.pending_region_set = false;
        }
        if (pc.pending_hint_set) {
            pc.hint_set = true;
            pc.hint_x = pc.pending_hint_x;
            pc.hint_y = pc.pending_hint_y;
            pc.pending_hint_set = false;
        }
    }

    pub fn sendRelativeMotion(self: *NativeWaylandServer, ci: usize, utime_us: u64, dx: f64, dy: f64, dx_unaccel: f64, dy_unaccel: f64) void {
        if (ci >= MAX_CLIENTS or !self.clients[ci].used) return;
        const cl = &self.clients[ci];
        for (cl.objects) |o| {
            if (!o.used or o.kind != .relative_pointer) continue;
            var w: WlWriter = .{};
            w.putU32(@truncate(utime_us >> 32));
            w.putU32(@truncate(utime_us));
            w.putFixed(@floatCast(dx));
            w.putFixed(@floatCast(dy));
            w.putFixed(@floatCast(dx_unaccel));
            w.putFixed(@floatCast(dy_unaccel));
            cl.queueTx(w.finish(o.id, 0));
        }
        _ = cl.flushTx();
    }

    pub fn syncShortcutsInhibit(self: *NativeWaylandServer) void {
        const kb = self.keyboardFocus();
        for (&self.shortcut_inhibitors) |*ih| {
            if (!ih.used) continue;
            const want = kb != null and kb.?.idx == ih.surface_idx;
            if (want == ih.active) continue;
            ih.active = want;
            const cl = &self.clients[ih.client_idx];
            if (!cl.used) continue;
            var w: WlWriter = .{};
            cl.queueTx(w.finish(ih.obj_id, if (want) 0 else 1));
            _ = cl.flushTx();
        }
    }

    pub fn shortcutsInhibited(self: *const NativeWaylandServer) bool {
        for (self.shortcut_inhibitors) |ih| if (ih.used and ih.active) return true;
        return false;
    }

    pub fn takeBell(self: *NativeWaylandServer) ?BellRing {
        if (self.bell_count == 0) return null;
        const r = self.bells[0];
        std.mem.copyForwards(BellRing, self.bells[0 .. self.bell_count - 1], self.bells[1..self.bell_count]);
        self.bell_count -= 1;
        return r;
    }

    pub fn takeFtlRequest(self: *NativeWaylandServer) ?FtlRequest {
        if (self.ftl_request_count == 0) return null;
        const r = self.ftl_requests[0];
        std.mem.copyForwards(FtlRequest, self.ftl_requests[0 .. self.ftl_request_count - 1], self.ftl_requests[1..self.ftl_request_count]);
        self.ftl_request_count -= 1;
        return r;
    }

    fn ftlNamesHash(tl: *const Toplevel) u64 {
        var h = std.hash.Wyhash.init(0);
        h.update(tl.title());
        h.update(&.{0});
        h.update(tl.appId());
        return h.final();
    }

    fn ftlAnnounceTo(self: *NativeWaylandServer, ci: usize, mgr_id: u32, kind: ObjKind, ti: u16) void {
        const cl = &self.clients[ci];
        const hid = cl.allocServerId();
        const mgr_ver = if (cl.findObj(mgr_id)) |o| o.version else 1;
        if (!cl.addObjGen(hid, kind, mgr_ver, ti, self.toplevels[ti].gen)) return;
        var w: WlWriter = .{};
        w.putU32(hid);
        cl.queueTx(w.finish(mgr_id, 0));
        self.ftlSendState(cl, hid, kind, &self.toplevels[ti], true, true, true, true, 0);
    }

    fn ftlSendState(self: *NativeWaylandServer, cl: *Client, hid: u32, kind: ObjKind, tl: *const Toplevel, initial: bool, names: bool, state: bool, outputs: bool, was_outputs: u8) void {
        _ = self;
        if (kind == .ext_ftl_handle) {
            if (!names) return;
            if (initial) {
                var iw: WlWriter = .{};
                var ibuf: [24]u8 = undefined;
                iw.putString(std.fmt.bufPrint(&ibuf, "segel-{d}-{d}", .{ tl.client_idx, tl.toplevel_id }) catch "segel");
                cl.queueTx(iw.finish(hid, 4));
            }
            var tw: WlWriter = .{};
            tw.putString(tl.title());
            cl.queueTx(tw.finish(hid, 2));
            var aw: WlWriter = .{};
            aw.putString(tl.appId());
            cl.queueTx(aw.finish(hid, 3));
            var dw: WlWriter = .{};
            cl.queueTx(dw.finish(hid, 1));
            return;
        }
        if (names) {
            var tw: WlWriter = .{};
            tw.putString(tl.title());
            cl.queueTx(tw.finish(hid, 0));
            var aw: WlWriter = .{};
            aw.putString(tl.appId());
            cl.queueTx(aw.finish(hid, 1));
        }
        if (outputs) {
            for (cl.objects) |o| {
                if (!o.used or o.kind != .output or o.slot_idx >= MAX_OUTPUTS) continue;
                const bit = @as(u8, 1) << @intCast(o.slot_idx);
                const was = (was_outputs & bit) != 0;
                const now = (tl.ftl_outputs & bit) != 0;
                if (was == now) continue;
                var ow: WlWriter = .{};
                ow.putU32(o.id);
                cl.queueTx(ow.finish(hid, if (now) 2 else 3));
            }
        }
        if (state) {
            var states: [2]u32 = undefined;
            var n: usize = 0;
            if (tl.ftl_activated) {
                states[n] = 2;
                n += 1;
            }
            if (tl.fullscreen) {
                states[n] = 3;
                n += 1;
            }
            var sw: WlWriter = .{};
            sw.putU32Array(states[0..n]);
            cl.queueTx(sw.finish(hid, 4));
        }
        var dw: WlWriter = .{};
        cl.queueTx(dw.finish(hid, 5));
    }

    pub fn ftlSync(self: *NativeWaylandServer, ti: usize, listed: bool, activated: bool, outputs: u8) void {
        if (ti >= self.toplevels.len) return;
        const tl = &self.toplevels[ti];
        if (!tl.used) return;
        const t16: u16 = @intCast(ti);
        if (!listed) {
            if (tl.ftl_listed) self.ftlUnlist(t16);
            return;
        }
        const hash = ftlNamesHash(tl);
        if (!tl.ftl_listed) {
            tl.ftl_listed = true;
            tl.ftl_activated = activated;
            tl.ftl_outputs = outputs;
            tl.ftl_names_hash = hash;
            for (&self.clients, 0..) |*cl, ci| {
                if (!cl.used) continue;
                for (cl.objects) |o| {
                    if (!o.used) continue;
                    if (o.kind == .ftl_manager) self.ftlAnnounceTo(ci, o.id, .ftl_handle, t16);
                    if (o.kind == .ext_ftl_list) self.ftlAnnounceTo(ci, o.id, .ext_ftl_handle, t16);
                }
                _ = cl.flushTx();
            }
            return;
        }
        const names = hash != tl.ftl_names_hash;
        const state = activated != tl.ftl_activated;
        const was_outputs = tl.ftl_outputs;
        if (!names and !state and outputs == was_outputs) return;
        tl.ftl_names_hash = hash;
        tl.ftl_activated = activated;
        tl.ftl_outputs = outputs;
        for (&self.clients) |*cl| {
            if (!cl.used) continue;
            for (cl.objects) |o| {
                if (!o.used or o.slot_idx != t16 or o.surface_gen != tl.gen) continue;
                if (o.kind == .ftl_handle) self.ftlSendState(cl, o.id, .ftl_handle, tl, false, names, state, outputs != was_outputs, was_outputs);
                if (o.kind == .ext_ftl_handle and names) self.ftlSendState(cl, o.id, .ext_ftl_handle, tl, false, true, false, false, 0);
            }
            _ = cl.flushTx();
        }
    }

    fn ftlUnlist(self: *NativeWaylandServer, ti: u16) void {
        if (ti < self.toplevels.len) self.toplevels[ti].ftl_listed = false;
        for (&self.clients) |*cl| {
            if (!cl.used) continue;
            for (&cl.objects) |*o| {
                if (!o.used or o.slot_idx != ti or (o.kind != .ftl_handle and o.kind != .ext_ftl_handle)) continue;
                var w: WlWriter = .{};
                cl.queueTx(w.finish(o.id, if (o.kind == .ftl_handle) 6 else 0));
                o.slot_idx = FTL_INERT;
                o.surface_gen = 0;
            }
            _ = cl.flushTx();
        }
    }
};

const FTL_INERT: u16 = 0xffff;
