const std = @import("std");
const linux = std.os.linux;
const egl = @import("egl_gles.zig");
const clip = @import("clip_malm");
const plane = @import("../render/plane.zig");

pub const DRM_IOCTL_SET_CLIENT_CAP: u32 = 0x4010_640D;
pub const DRM_IOCTL_PRIME_HANDLE_TO_FD: u32 = 0xC00C_642D;
pub const DRM_IOCTL_PRIME_FD_TO_HANDLE: u32 = 0xC00C_642E;
pub const DRM_IOCTL_MODE_GETRESOURCES: u32 = 0xC040_64A0;
pub const DRM_IOCTL_MODE_GETCRTC: u32 = 0xC068_64A1;
pub const DRM_IOCTL_MODE_GETCONNECTOR: u32 = 0xC050_64A7;
pub const DRM_IOCTL_MODE_GETPROPERTY: u32 = 0xC040_64AA;
pub const DRM_IOCTL_MODE_RMFB: u32 = 0xC004_64AF;
pub const DRM_IOCTL_MODE_GETPLANERESOURCES: u32 = 0xC010_64B5;
pub const DRM_IOCTL_MODE_GETPLANE: u32 = 0xC020_64B6;
pub const DRM_IOCTL_MODE_ADDFB2: u32 = 0xC068_64B8;
pub const DRM_IOCTL_MODE_OBJ_GETPROPERTIES: u32 = 0xC020_64B9;
pub const DRM_IOCTL_MODE_ATOMIC: u32 = 0xC038_64BC;
pub const DRM_IOCTL_MODE_GETPROPBLOB: u32 = 0xC010_64AC;
pub const DRM_IOCTL_GEM_CLOSE: u32 = 0x4008_6409;
pub const DRM_IOCTL_DROP_MASTER: u32 = 0x641F;
pub const DRM_IOCTL_MODE_CREATEPROPBLOB: u32 = 0xC010_64BD;
pub const DRM_IOCTL_MODE_DESTROYPROPBLOB: u32 = 0xC004_64BE;
pub const DRM_IOCTL_SYNCOBJ_CREATE: u32 = 0xC008_64BF;
pub const DRM_IOCTL_SYNCOBJ_DESTROY: u32 = 0xC008_64C0;
pub const DRM_IOCTL_SYNCOBJ_HANDLE_TO_FD: u32 = 0xC010_64C1;
pub const DRM_IOCTL_SYNCOBJ_FD_TO_HANDLE: u32 = 0xC010_64C2;
pub const DRM_IOCTL_SYNCOBJ_TIMELINE_WAIT: u32 = 0xC030_64CA;
pub const DRM_IOCTL_SYNCOBJ_QUERY: u32 = 0xC018_64CB;
pub const DRM_IOCTL_SYNCOBJ_TRANSFER: u32 = 0xC020_64CC;
pub const DRM_IOCTL_SYNCOBJ_TIMELINE_SIGNAL: u32 = 0xC018_64CD;
pub const DRM_IOCTL_SYNCOBJ_EVENTFD: u32 = 0xC018_64CF;
pub const DRM_IOCTL_GET_CAP: u32 = 0xC010_640C;

pub const DRM_CAP_ADDFB2_MODIFIERS: u64 = 0x10;
pub const DRM_CAP_SYNCOBJ: u64 = 0x13;
pub const DRM_CAP_SYNCOBJ_TIMELINE: u64 = 0x14;

pub const DRM_CLIENT_CAP_UNIVERSAL_PLANES: u64 = 2;
pub const DRM_CLIENT_CAP_ATOMIC: u64 = 3;

pub const DRM_MODE_ATOMIC_TEST_ONLY: u32 = 0x0100;
pub const DRM_MODE_ATOMIC_NONBLOCK: u32 = 0x0200;
pub const DRM_MODE_ATOMIC_ALLOW_MODESET: u32 = 0x0400;
pub const DRM_MODE_PAGE_FLIP_EVENT: u32 = 0x01;
pub const DRM_MODE_FB_MODIFIERS: u32 = 1 << 1;

pub const DRM_MODE_OBJECT_CRTC: u32 = 0xCCCC_CCCC;
pub const DRM_MODE_OBJECT_CONNECTOR: u32 = 0xC0C0_C0C0;
pub const DRM_MODE_OBJECT_PLANE: u32 = 0xEEEE_EEEE;

pub const DRM_PLANE_TYPE_OVERLAY: u64 = 0;
pub const DRM_PLANE_TYPE_PRIMARY: u64 = 1;
pub const DRM_PLANE_TYPE_CURSOR: u64 = 2;
pub const DRM_MODE_CONNECTOR_eDP: u32 = 14;

pub const DRM_EVENT_VBLANK: u32 = 0x01;
pub const DRM_EVENT_FLIP_COMPLETE: u32 = 0x02;
pub const DRM_EVENT_CRTC_SEQUENCE: u32 = 0x03;

pub const DRM_SYNCOBJ_CREATE_SIGNALED: u32 = 1 << 0;
pub const DRM_SYNCOBJ_HANDLE_TO_FD_FLAGS_EXPORT_SYNC_FILE: u32 = 1 << 0;
pub const DRM_SYNCOBJ_FD_TO_HANDLE_FLAGS_IMPORT_SYNC_FILE: u32 = 1 << 0;
pub const DRM_SYNCOBJ_WAIT_FLAGS_WAIT_ALL: u32 = 1 << 0;
pub const DRM_SYNCOBJ_WAIT_FLAGS_WAIT_FOR_SUBMIT: u32 = 1 << 1;
pub const DRM_SYNCOBJ_WAIT_FLAGS_WAIT_AVAILABLE: u32 = 1 << 2;

pub const DrmSetClientCap = extern struct {
    capability: u64,
    value: u64,
};

pub const DrmModeModeInfo = extern struct {
    clock: u32 = 0,
    hdisplay: u16 = 0,
    hsync_start: u16 = 0,
    hsync_end: u16 = 0,
    htotal: u16 = 0,
    hskew: u16 = 0,
    vdisplay: u16 = 0,
    vsync_start: u16 = 0,
    vsync_end: u16 = 0,
    vtotal: u16 = 0,
    vscan: u16 = 0,
    vrefresh: u32 = 0,
    flags: u32 = 0,
    type: u32 = 0,
    name: [32]u8 = @splat(0),
};

pub const DrmModeCardRes = extern struct {
    fb_id_ptr: u64 = 0,
    crtc_id_ptr: u64 = 0,
    connector_id_ptr: u64 = 0,
    encoder_id_ptr: u64 = 0,
    count_fbs: u32 = 0,
    count_crtcs: u32 = 0,
    count_connectors: u32 = 0,
    count_encoders: u32 = 0,
    min_width: u32 = 0,
    max_width: u32 = 0,
    min_height: u32 = 0,
    max_height: u32 = 0,
};

pub const DrmModeCrtc = extern struct {
    set_connectors_ptr: u64 = 0,
    count_connectors: u32 = 0,
    crtc_id: u32 = 0,
    fb_id: u32 = 0,
    x: u32 = 0,
    y: u32 = 0,
    gamma_size: u32 = 0,
    mode_valid: u32 = 0,
    mode: DrmModeModeInfo = .{},
};

pub const DrmModeGetConnector = extern struct {
    encoders_ptr: u64 = 0,
    modes_ptr: u64 = 0,
    props_ptr: u64 = 0,
    prop_values_ptr: u64 = 0,
    count_modes: u32 = 0,
    count_props: u32 = 0,
    count_encoders: u32 = 0,
    encoder_id: u32 = 0,
    connector_id: u32 = 0,
    connector_type: u32 = 0,
    connector_type_id: u32 = 0,
    connection: u32 = 0,
    mm_width: u32 = 0,
    mm_height: u32 = 0,
    subpixel: u32 = 0,
    pad: u32 = 0,
};

pub const DrmModeGetPlaneRes = extern struct {
    plane_id_ptr: u64 = 0,
    count_planes: u32 = 0,
    pad: u32 = 0,
};

pub const DrmModeGetPlane = extern struct {
    plane_id: u32 = 0,
    crtc_id: u32 = 0,
    fb_id: u32 = 0,
    possible_crtcs: u32 = 0,
    gamma_size: u32 = 0,
    count_format_types: u32 = 0,
    format_type_ptr: u64 = 0,
};

pub const DrmModeObjGetProperties = extern struct {
    props_ptr: u64 = 0,
    prop_values_ptr: u64 = 0,
    count_props: u32 = 0,
    obj_id: u32 = 0,
    obj_type: u32 = 0,
    pad: u32 = 0,
};

pub const DrmModeGetProperty = extern struct {
    values_ptr: u64 = 0,
    enum_blob_ptr: u64 = 0,
    prop_id: u32 = 0,
    flags: u32 = 0,
    name: [32]u8 = @splat(0),
    count_values: u32 = 0,
    count_enum_blobs: u32 = 0,
};

pub const DrmModeFbCmd2 = extern struct {
    fb_id: u32 = 0,
    width: u32 = 0,
    height: u32 = 0,
    pixel_format: u32 = 0,
    flags: u32 = 0,
    handles: [4]u32 = @splat(0),
    pitches: [4]u32 = @splat(0),
    offsets: [4]u32 = @splat(0),
    pad: u32 = 0,
    modifier: [4]u64 = @splat(0),
};

pub const DrmPrimeHandle = extern struct {
    handle: u32 = 0,
    flags: u32 = 0,
    fd: i32 = -1,
};

pub const DrmSyncobjCreate = extern struct {
    handle: u32 = 0,
    flags: u32 = 0,
};

pub const DrmSyncobjDestroy = extern struct {
    handle: u32 = 0,
    pad: u32 = 0,
};

pub const DrmSyncobjHandle = extern struct {
    handle: u32 = 0,
    flags: u32 = 0,
    fd: i32 = -1,
    pad: u32 = 0,
};

pub const DrmGetCap = extern struct {
    capability: u64 = 0,
    value: u64 = 0,
};

pub const DrmSyncobjTimelineWait = extern struct {
    handles: u64 = 0,
    points: u64 = 0,
    timeout_nsec: i64 = 0,
    count_handles: u32 = 0,
    flags: u32 = 0,
    first_signaled: u32 = 0,
    pad: u32 = 0,
    deadline_nsec: u64 = 0,
};

pub const DrmSyncobjTimelineArray = extern struct {
    handles: u64 = 0,
    points: u64 = 0,
    count_handles: u32 = 0,
    flags: u32 = 0,
};

pub const DrmSyncobjTransfer = extern struct {
    src_handle: u32 = 0,
    dst_handle: u32 = 0,
    src_point: u64 = 0,
    dst_point: u64 = 0,
    flags: u32 = 0,
    pad: u32 = 0,
};

pub const DrmSyncobjEventfd = extern struct {
    handle: u32 = 0,
    flags: u32 = 0,
    point: u64 = 0,
    fd: i32 = -1,
    pad: u32 = 0,
};

comptime {
    std.debug.assert(@sizeOf(DrmSyncobjEventfd) == (DRM_IOCTL_SYNCOBJ_EVENTFD >> 16) & 0x3FFF);
    std.debug.assert(@sizeOf(DrmGetCap) == (DRM_IOCTL_GET_CAP >> 16) & 0x3FFF);
    std.debug.assert(@sizeOf(DrmSyncobjTimelineWait) == (DRM_IOCTL_SYNCOBJ_TIMELINE_WAIT >> 16) & 0x3FFF);
    std.debug.assert(@sizeOf(DrmSyncobjTimelineArray) == (DRM_IOCTL_SYNCOBJ_TIMELINE_SIGNAL >> 16) & 0x3FFF);
    std.debug.assert(@sizeOf(DrmSyncobjTimelineArray) == (DRM_IOCTL_SYNCOBJ_QUERY >> 16) & 0x3FFF);
    std.debug.assert(@sizeOf(DrmSyncobjTransfer) == (DRM_IOCTL_SYNCOBJ_TRANSFER >> 16) & 0x3FFF);
    std.debug.assert(@sizeOf(DrmSyncobjHandle) == (DRM_IOCTL_SYNCOBJ_FD_TO_HANDLE >> 16) & 0x3FFF);
    std.debug.assert(@sizeOf(DrmSyncobjDestroy) == (DRM_IOCTL_SYNCOBJ_DESTROY >> 16) & 0x3FFF);
}

pub const DrmEventHdr = extern struct {
    type: u32,
    length: u32,
};

pub const DrmEventVblank = extern struct {
    base: DrmEventHdr,
    user_data: u64,
    tv_sec: u32,
    tv_usec: u32,
    sequence: u32,
    crtc_id: u32,
};

comptime {
    std.debug.assert(@sizeOf(DrmModeCardRes) == 64);
    std.debug.assert(@sizeOf(DrmModeCrtc) == 104);
    std.debug.assert(@sizeOf(DrmModeGetConnector) == 80);
    std.debug.assert(@sizeOf(DrmModeGetPlaneRes) == 16);
    std.debug.assert(@sizeOf(DrmModeGetPlane) == 32);
    std.debug.assert(@sizeOf(DrmModeObjGetProperties) == 32);
    std.debug.assert(@sizeOf(DrmModeGetProperty) == 64);
    std.debug.assert(@sizeOf(DrmModeFbCmd2) == 104);
    std.debug.assert(@sizeOf(DrmPrimeHandle) == 12);
    std.debug.assert(@sizeOf(DrmSyncobjCreate) == 8);
    std.debug.assert(@sizeOf(DrmSyncobjDestroy) == 8);
    std.debug.assert(@sizeOf(DrmSyncobjHandle) == 16);
    std.debug.assert(@sizeOf(DrmEventVblank) == 32);
}

pub const DrmEvent = union(enum) {
    vblank: struct { user_data: u64, tv_sec: u32, tv_usec: u32, sequence: u32, crtc_id: u32 },
    flip_complete: struct { user_data: u64, tv_sec: u32, tv_usec: u32, sequence: u32, crtc_id: u32 },
    unknown: struct { event_type: u32, length: u32 },
};

pub fn parseDrmEvents(raw: []const u8, out: []DrmEvent) usize {
    var pos: usize = 0;
    var n: usize = 0;
    while (pos + @sizeOf(DrmEventHdr) <= raw.len and n < out.len) {
        var hdr: DrmEventHdr = undefined;
        @memcpy(std.mem.asBytes(&hdr), raw[pos .. pos + @sizeOf(DrmEventHdr)]);
        if (hdr.length < @sizeOf(DrmEventHdr) or pos + hdr.length > raw.len) break;
        if ((hdr.type == DRM_EVENT_VBLANK or hdr.type == DRM_EVENT_FLIP_COMPLETE) and hdr.length >= @sizeOf(DrmEventVblank)) {
            var vb: DrmEventVblank = undefined;
            @memcpy(std.mem.asBytes(&vb), raw[pos .. pos + @sizeOf(DrmEventVblank)]);
            if (hdr.type == DRM_EVENT_FLIP_COMPLETE) {
                out[n] = .{ .flip_complete = .{
                    .user_data = vb.user_data,
                    .tv_sec = vb.tv_sec,
                    .tv_usec = vb.tv_usec,
                    .sequence = vb.sequence,
                    .crtc_id = vb.crtc_id,
                } };
            } else {
                out[n] = .{ .vblank = .{
                    .user_data = vb.user_data,
                    .tv_sec = vb.tv_sec,
                    .tv_usec = vb.tv_usec,
                    .sequence = vb.sequence,
                    .crtc_id = vb.crtc_id,
                } };
            }
        } else {
            out[n] = .{ .unknown = .{ .event_type = hdr.type, .length = hdr.length } };
        }
        n += 1;
        pos += hdr.length;
    }
    return n;
}

pub const DrmModeAtomic = extern struct {
    flags: u32,
    count_objs: u32,
    objs_ptr: u64,
    count_props_ptr: u64,
    props_ptr: u64,
    prop_values_ptr: u64,
    reserved: u64 = 0,
    user_data: u64 = 0,
};

pub const DrmColorLut = extern struct {
    red: u16,
    green: u16,
    blue: u16,
    reserved: u16 = 0,
};

pub const DrmCreateBlob = extern struct {
    data: u64,
    length: u32,
    blob_id: u32 = 0,
};

pub const DrmGetBlob = extern struct {
    blob_id: u32 = 0,
    length: u32 = 0,
    data: u64 = 0,
};

pub const DrmGemClose = extern struct {
    handle: u32,
    pad: u32 = 0,
};

pub const PlaneFormats = struct {
    formats: [64]u32 = @splat(0),
    format_len: usize = 0,
    modifiers: [16]u64 = @splat(0),
    masks: [16]u64 = @splat(0),
    modifier_len: usize = 0,

    pub const Entry = struct { format: u32, modifier: u64 };

    pub fn supports(self: *const PlaneFormats, format: u32, modifier: u64) bool {
        for (self.formats[0..self.format_len], 0..) |f, fi| {
            if (f != format) continue;
            for (self.modifiers[0..self.modifier_len], self.masks[0..self.modifier_len]) |m, mask| {
                if (m == modifier and mask & (@as(u64, 1) << @intCast(fi)) != 0) return true;
            }
        }
        return false;
    }

    pub fn append(self: *const PlaneFormats, format: u32, out: []Entry, n: usize) usize {
        var len = n;
        for (self.modifiers[0..self.modifier_len]) |m| {
            if (len < out.len and self.supports(format, m)) {
                out[len] = .{ .format = format, .modifier = m };
                len += 1;
            }
        }
        return len;
    }

    pub fn linear(list: []const u32) PlaneFormats {
        var r: PlaneFormats = .{ .modifier_len = 1 };
        r.modifiers[0] = egl.DRM_FORMAT_MOD_LINEAR;
        r.format_len = @min(list.len, r.formats.len);
        @memcpy(r.formats[0..r.format_len], list[0..r.format_len]);
        r.masks[0] = std.math.maxInt(u64);
        return r;
    }

    pub fn parse(blob: []const u8) ?PlaneFormats {
        const Header = extern struct { version: u32, flags: u32, count_formats: u32, formats_offset: u32, count_modifiers: u32, modifiers_offset: u32 };
        const Mod = extern struct { formats: u64 align(4), offset: u32, pad: u32, modifier: u64 align(4) };
        if (blob.len < @sizeOf(Header)) return null;
        const hdr = std.mem.bytesToValue(Header, blob[0..@sizeOf(Header)]);
        if (hdr.version != 1) return null;
        const f_end = @as(u64, hdr.formats_offset) + @as(u64, hdr.count_formats) * 4;
        const m_end = @as(u64, hdr.modifiers_offset) + @as(u64, hdr.count_modifiers) * @sizeOf(Mod);
        if (f_end > blob.len or m_end > blob.len) return null;
        var r: PlaneFormats = .{};
        r.format_len = @min(hdr.count_formats, r.formats.len);
        for (r.formats[0..r.format_len], 0..) |*f, i| f.* = std.mem.bytesToValue(u32, blob[hdr.formats_offset + i * 4 ..][0..4]);
        for (0..hdr.count_modifiers) |i| {
            const m = std.mem.bytesToValue(Mod, blob[hdr.modifiers_offset + i * @sizeOf(Mod) ..][0..@sizeOf(Mod)]);
            // `offset` is the format its bit 0 stands for; the kernel splits
            // a modifier into one record per 64 formats.
            if (m.offset != 0) continue;
            if (r.modifier_len == r.modifiers.len) break;
            r.modifiers[r.modifier_len] = m.modifier;
            r.masks[r.modifier_len] = m.formats;
            r.modifier_len += 1;
        }
        return r;
    }
};

pub const DrmPlaneInfo = struct {
    plane_id: u32 = 0,
    formats: PlaneFormats = .{},
    crtc_id: u32 = 0,
    possible_crtcs: u32 = 0,
    plane_type: u64 = DRM_PLANE_TYPE_OVERLAY,
    prop_fb_id: u32 = 0,
    prop_crtc_id: u32 = 0,
    prop_src_x: u32 = 0,
    prop_src_y: u32 = 0,
    prop_src_w: u32 = 0,
    prop_src_h: u32 = 0,
    prop_crtc_x: u32 = 0,
    prop_crtc_y: u32 = 0,
    prop_crtc_w: u32 = 0,
    prop_crtc_h: u32 = 0,
    prop_in_fence_fd: u32 = 0,
};

pub const DrmCrtcInfo = struct {
    crtc_id: u32 = 0,
    gamma_size: u32 = 0,
    mode_valid: bool = false,
    width: u32 = 0,
    height: u32 = 0,
    vrefresh: u32 = 60,
    prop_active: u32 = 0,
    prop_mode_id: u32 = 0,
    prop_gamma_lut: u32 = 0,
    prop_degamma_lut: u32 = 0,
    prop_ctm: u32 = 0,
    prop_out_fence_ptr: u32 = 0,
};

pub const DrmConnectorInfo = struct {
    connector_id: u32 = 0,
    connector_type: u32 = 0,
    connected: bool = false,
    mm_width: u32 = 0,
    mm_height: u32 = 0,
    pref_w: u32 = 0,
    pref_h: u32 = 0,
    pref_vrefresh: u32 = 60,
    pref_mode: DrmModeModeInfo = .{},
    prop_crtc_id: u32 = 0,
    edid: EdidInfo = .{},
};

pub const DrmTopology = struct {
    connectors: [8]DrmConnectorInfo = @splat(.{}),
    connector_count: usize = 0,
    crtcs: [4]DrmCrtcInfo = @splat(.{}),
    crtc_count: usize = 0,
    planes: [16]DrmPlaneInfo = @splat(.{}),
    plane_count: usize = 0,
    primary_plane_idx: ?usize = null,
    overlay_plane_idx: ?usize = null,
};

pub const AtomicBatch = struct {
    objs: [8]u32 = @splat(0),
    prop_counts: [8]u32 = @splat(0),
    props: [64]u32 = @splat(0),
    values: [64]u64 = @splat(0),
    obj_len: usize = 0,
    prop_len: usize = 0,

    pub fn beginObj(self: *AtomicBatch, obj_id: u32) bool {
        if (obj_id == 0 or self.obj_len >= self.objs.len) return false;
        self.objs[self.obj_len] = obj_id;
        self.prop_counts[self.obj_len] = 0;
        self.obj_len += 1;
        return true;
    }

    pub fn addProp(self: *AtomicBatch, prop_id: u32, value: u64) bool {
        if (self.obj_len == 0 or prop_id == 0 or self.prop_len >= self.props.len) return false;
        self.props[self.prop_len] = prop_id;
        self.values[self.prop_len] = value;
        self.prop_len += 1;
        self.prop_counts[self.obj_len - 1] += 1;
        return true;
    }
};

pub const EdidInfo = struct {
    valid: bool = false,
    manufacturer: [3]u8 = .{ 'A', 'P', 'P' },
    width_mm: u32 = 0,
    height_mm: u32 = 0,
    pref_w: u32 = 0,
    pref_h: u32 = 0,
    pref_refresh_mhz: u32 = 60000,
    name_buf: [13]u8 = @splat(0),
    name_len: usize = 0,
    has_primaries: bool = false,
    rx: f32 = 0,
    ry: f32 = 0,
    gx: f32 = 0,
    gy: f32 = 0,
    bx: f32 = 0,
    by: f32 = 0,
    wx: f32 = 0,
    wy: f32 = 0,

    pub fn name(self: *const EdidInfo) []const u8 {
        return self.name_buf[0..self.name_len];
    }
};

/// Exact linear sRGB -> Display P3 (D65) 3x3 row-major matrix.
/// Row sums equal 1.0 (preserving neutral grays/D65 white) and all entries
/// are non-negative since sRGB lies strictly inside Display P3.
pub const srgb_to_p3_linear: [9]f32 = .{
    0.8224620, 0.1775380, 0.0000000,
    0.0331942, 0.9668058, 0.0000000,
    0.0170826, 0.0723974, 0.9105200,
};

pub const GamutMode = enum { auto, p3, srgb };

pub const SupersampleMode = enum { off, auto, gpu };

pub const SupersamplePlan = struct {
    active: bool = false,
    render_w: u32 = 0,
    render_h: u32 = 0,
    logical_w: u32 = 0,
    logical_h: u32 = 0,
    client_scale: f32 = 1.0,
    client_scale_120: u32 = 120,
};

pub fn parseSupersampleMode(val: ?[]const u8) SupersampleMode {
    const s = val orelse return .off;
    if (std.mem.eql(u8, s, "1") or std.mem.eql(u8, s, "auto") or std.mem.eql(u8, s, "hw")) return .auto;
    if (std.mem.eql(u8, s, "2") or std.mem.eql(u8, s, "gpu")) return .gpu;
    return .off;
}

/// Plans Retina-style 2x supersampling for fractional scales (1.01 < scale < 1.99):
/// clients render at integer 2x logical resolution and DCP KMS or GPU downscales
/// to the physical panel (e.g. 2560x1600 @ 1.6x -> 3200x2000 -> 2560x1600).
pub fn planSupersample2x(phys_w: u32, phys_h: u32, scale: f32, mode: SupersampleMode) SupersamplePlan {
    if (mode == .off or phys_w == 0 or phys_h == 0 or !(scale > 1.01 and scale < 1.99)) {
        return .{
            .active = false,
            .render_w = phys_w,
            .render_h = phys_h,
            .logical_w = if (scale > 0) @intFromFloat(@max(1.0, @round(@as(f32, @floatFromInt(phys_w)) / scale))) else phys_w,
            .logical_h = if (scale > 0) @intFromFloat(@max(1.0, @round(@as(f32, @floatFromInt(phys_h)) / scale))) else phys_h,
            .client_scale = if (scale > 0) scale else 1.0,
            .client_scale_120 = if (scale > 0) @intFromFloat(@max(1.0, @round(scale * 120.0))) else 120,
        };
    }
    const lw: u32 = @intFromFloat(@max(1.0, @round(@as(f32, @floatFromInt(phys_w)) / scale)));
    const lh: u32 = @intFromFloat(@max(1.0, @round(@as(f32, @floatFromInt(phys_h)) / scale)));
    const rw = lw * 2;
    const rh = lh * 2;
    if (rw > 8192 or rh > 8192) {
        return .{ .active = false, .render_w = phys_w, .render_h = phys_h, .logical_w = lw, .logical_h = lh, .client_scale = scale, .client_scale_120 = @intFromFloat(@round(scale * 120.0)) };
    }
    return .{
        .active = true,
        .render_w = rw,
        .render_h = rh,
        .logical_w = lw,
        .logical_h = lh,
        .client_scale = 2.0,
        .client_scale_120 = 240,
    };
}

pub fn parseGamutMode(val: ?[]const u8) GamutMode {
    const s = val orelse return .auto;
    if (std.mem.eql(u8, s, "0") or std.mem.eql(u8, s, "srgb") or std.mem.eql(u8, s, "off")) return .srgb;
    if (std.mem.eql(u8, s, "1") or std.mem.eql(u8, s, "p3") or std.mem.eql(u8, s, "on")) return .p3;
    return .auto;
}

pub fn isWideGamutApple(connector_type: u32, info: EdidInfo) bool {
    if (connector_type == DRM_MODE_CONNECTOR_eDP) {
        if (!info.valid) return true;
        if (std.mem.eql(u8, &info.manufacturer, "APP")) return true;
        if (info.has_primaries and info.rx >= 0.665 and info.gy >= 0.670) return true;
        return false;
    }
    if (!info.valid or !std.mem.eql(u8, &info.manufacturer, "APP")) return false;
    const nm = info.name();
    return std.mem.startsWith(u8, nm, "StudioDisplay") or
        std.mem.startsWith(u8, nm, "Studio XDR") or
        std.mem.startsWith(u8, nm, "ProDisplayXDR") or
        (info.has_primaries and info.rx >= 0.665 and info.gy >= 0.670);
}

fn invert3x3(m: [9]f64) ?[9]f64 {
    const c00 = m[4] * m[8] - m[5] * m[7];
    const c01 = -(m[3] * m[8] - m[5] * m[6]);
    const c02 = m[3] * m[7] - m[4] * m[6];
    const det = m[0] * c00 + m[1] * c01 + m[2] * c02;
    if (@abs(det) < 1e-9) return null;
    const inv = 1.0 / det;
    return .{
        c00 * inv,
        -(m[1] * m[8] - m[2] * m[7]) * inv,
        (m[1] * m[5] - m[2] * m[4]) * inv,
        c01 * inv,
        (m[0] * m[8] - m[2] * m[6]) * inv,
        -(m[0] * m[5] - m[2] * m[3]) * inv,
        c02 * inv,
        -(m[0] * m[7] - m[1] * m[6]) * inv,
        (m[0] * m[4] - m[1] * m[3]) * inv,
    };
}

fn rgbToXyzMatrix(rx: f64, ry: f64, gx: f64, gy: f64, bx: f64, by: f64, wx: f64, wy: f64) ?[9]f64 {
    if (ry <= 0.01 or gy <= 0.01 or by <= 0.01 or wy <= 0.01) return null;
    const prim = [9]f64{
        rx / ry,              gx / gy,              bx / by,
        1.0,                  1.0,                  1.0,
        (1.0 - rx - ry) / ry, (1.0 - gx - gy) / gy, (1.0 - bx - by) / by,
    };
    const inv = invert3x3(prim) orelse return null;
    const W = [3]f64{ wx / wy, 1.0, (1.0 - wx - wy) / wy };
    const sr = inv[0] * W[0] + inv[1] * W[1] + inv[2] * W[2];
    const sg = inv[3] * W[0] + inv[4] * W[1] + inv[5] * W[2];
    const sb = inv[6] * W[0] + inv[7] * W[1] + inv[8] * W[2];
    if (sr <= 0 or sg <= 0 or sb <= 0) return null;
    return .{
        prim[0] * sr, prim[1] * sg, prim[2] * sb,
        prim[3] * sr, prim[4] * sg, prim[5] * sb,
        prim[6] * sr, prim[7] * sg, prim[8] * sb,
    };
}

/// Computes the 3x3 relative-colorimetric linear sRGB -> panel RGB matrix from
/// EDID primaries (using D65 white so neutral grays map 1:1 without quantization
/// tint), falling back to exact Display P3 when EDID primaries are absent/invalid.
pub fn srgbToPanelMatrix(info: EdidInfo) [9]f32 {
    if (!info.valid or !info.has_primaries) return srgb_to_p3_linear;
    const srgb_xyz = rgbToXyzMatrix(0.6400, 0.3300, 0.3000, 0.6000, 0.1500, 0.0600, 0.3127, 0.3290) orelse return srgb_to_p3_linear;
    const panel_xyz = rgbToXyzMatrix(info.rx, info.ry, info.gx, info.gy, info.bx, info.by, 0.3127, 0.3290) orelse return srgb_to_p3_linear;
    const xyz_to_panel = invert3x3(panel_xyz) orelse return srgb_to_p3_linear;
    var out: [9]f32 = undefined;
    for (0..3) |r| {
        for (0..3) |c| {
            var sum: f64 = 0;
            for (0..3) |k| sum += xyz_to_panel[r * 3 + k] * srgb_xyz[k * 3 + c];
            if (!std.math.isFinite(sum)) return srgb_to_p3_linear;
            out[r * 3 + c] = @floatCast(sum);
        }
    }
    return out;
}

fn edidChroma(hi: u8, lo: u8, shift: u3) f32 {
    const raw: u16 = (@as(u16, hi) << 2) | ((lo >> shift) & 0x3);
    return @as(f32, @floatFromInt(raw)) / 1024.0;
}

pub fn parseEdid(edid: []const u8) EdidInfo {
    if (edid.len < 128) return .{};
    const magic = [_]u8{ 0x00, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0x00 };
    if (!std.mem.eql(u8, edid[0..8], &magic)) return .{};
    var sum: u8 = 0;
    for (edid[0..128]) |b| sum +%= b;
    if (sum != 0) return .{};

    var info: EdidInfo = .{ .valid = true };
    const mfg = std.mem.readInt(u16, edid[8..10], .big);
    info.manufacturer[0] = @intCast(((mfg >> 10) & 0x1F) + 'A' - 1);
    info.manufacturer[1] = @intCast(((mfg >> 5) & 0x1F) + 'A' - 1);
    info.manufacturer[2] = @intCast((mfg & 0x1F) + 'A' - 1);
    info.width_mm = @as(u32, edid[21]) * 10;
    info.height_mm = @as(u32, edid[22]) * 10;

    info.rx = edidChroma(edid[27], edid[25], 6);
    info.ry = edidChroma(edid[28], edid[25], 4);
    info.gx = edidChroma(edid[29], edid[25], 2);
    info.gy = edidChroma(edid[30], edid[25], 0);
    info.bx = edidChroma(edid[31], edid[26], 6);
    info.by = edidChroma(edid[32], edid[26], 4);
    info.wx = edidChroma(edid[33], edid[26], 2);
    info.wy = edidChroma(edid[34], edid[26], 0);
    info.has_primaries = info.rx > 0.5 and info.ry > 0.2 and info.gx > 0.1 and info.gy > 0.4 and info.bx > 0.05 and info.by > 0.01 and info.wx > 0.2 and info.wy > 0.2;

    const pclk_10khz = std.mem.readInt(u16, edid[54..56], .little);
    if (pclk_10khz > 0) {
        const h_active = @as(u32, edid[56]) | (@as(u32, edid[58] >> 4) << 8);
        const h_blank = @as(u32, edid[57]) | (@as(u32, edid[58] & 0x0F) << 8);
        const v_active = @as(u32, edid[59]) | (@as(u32, edid[61] >> 4) << 8);
        const v_blank = @as(u32, edid[60]) | (@as(u32, edid[61] & 0x0F) << 8);
        info.pref_w = h_active;
        info.pref_h = v_active;
        const total_px: u64 = @as(u64, h_active + h_blank) * @as(u64, v_active + v_blank);
        if (total_px > 0) {
            info.pref_refresh_mhz = @intCast((@as(u64, pclk_10khz) * 10_000 * 1000) / total_px);
        }
        const mm_w = @as(u32, edid[66]) | (@as(u32, edid[68] >> 4) << 8);
        const mm_h = @as(u32, edid[67]) | (@as(u32, edid[68] & 0x0F) << 8);
        if (mm_w > 0 and mm_h > 0) {
            info.width_mm = mm_w;
            info.height_mm = mm_h;
        }
    }

    for ([_]usize{ 72, 90, 108 }) |off| {
        if (edid[off] == 0 and edid[off + 1] == 0 and edid[off + 3] == 0xFC) {
            const raw = edid[off + 5 .. off + 18];
            const nl = std.mem.indexOfScalar(u8, raw, '\n') orelse raw.len;
            const trimmed = std.mem.trimEnd(u8, raw[0..nl], " ");
            @memcpy(info.name_buf[0..trimmed.len], trimmed);
            info.name_len = trimmed.len;
            break;
        }
    }
    return info;
}

pub fn buildHardwareGammaLut(out: []DrmColorLut, kelvin_warmth: f32, gamma: f32) void {
    const w = std.math.clamp(kelvin_warmth, 0.0, 1.0);
    const g_scale: f32 = 1.0 - 0.16 * w;
    const b_scale: f32 = 1.0 - 0.44 * w;
    const inv_n: f32 = if (out.len > 1) 1.0 / @as(f32, @floatFromInt(out.len - 1)) else 1.0;
    const inv_gamma: f32 = if (gamma > 0.1) 1.0 / gamma else 1.0;
    for (out, 0..) |*entry, i| {
        const t = std.math.pow(f32, @as(f32, @floatFromInt(i)) * inv_n, inv_gamma);
        entry.* = .{
            .red = @intFromFloat(std.math.clamp(@round(t * 65535.0), 0.0, 65535.0)),
            .green = @intFromFloat(std.math.clamp(@round(t * g_scale * 65535.0), 0.0, 65535.0)),
            .blue = @intFromFloat(std.math.clamp(@round(t * b_scale * 65535.0), 0.0, 65535.0)),
        };
    }
}

pub const DcpPlanePlan = struct {
    primary_fb_id: u32 = 0,
    overlay_active: bool = false,
    overlay_fb_id: u32 = 0,
    overlay_dst: clip.Box = .{},
    overlay_src: plane.FBox = .{ .x = 0, .y = 0, .w = 0, .h = 0 },
};

pub fn planAppleDcpPlanes(
    primary_fb_id: u32,
    output_box: clip.Box,
    video_fb_id: u32,
    video_fourcc: u32,
    color_coeffs: u32,
    color_range: u32,
    video_dst: clip.Box,
    video_src: plane.FBox,
    above: *const plane.Above,
) DcpPlanePlan {
    var plan: DcpPlanePlan = .{ .primary_fb_id = primary_fb_id };
    if (video_fb_id == 0) return plan;
    if (!plane.isVideoFormat(video_fourcc)) return plan;
    if (!plane.planeColourMatches(color_coeffs, color_range)) return plan;
    const cropped = plane.cropToOutput(video_dst, video_src, output_box) orelse return plan;
    if (above.meets(cropped.dst)) return plan;
    plan.overlay_active = true;
    plan.overlay_fb_id = video_fb_id;
    plan.overlay_dst = cropped.dst;
    plan.overlay_src = cropped.src;
    return plan;
}

pub const OutputPipe = struct {
    connector_id: u32 = 0,
    conn_prop_crtc_id: u32 = 0,
    connector_type: u32 = 0,
    edid: EdidInfo = .{},
    crtc: DrmCrtcInfo = .{},
    primary: DrmPlaneInfo = .{},
    overlay: ?DrmPlaneInfo = null,
    mode: DrmModeModeInfo = .{},

    pub fn width(self: *const OutputPipe) u32 {
        return self.mode.hdisplay;
    }
    pub fn height(self: *const OutputPipe) u32 {
        return self.mode.vdisplay;
    }
};

pub fn selectOutputPipe(topo: *const DrmTopology) ?OutputPipe {
    const conn = for (topo.connectors[0..topo.connector_count]) |c| {
        if (c.connected and c.pref_mode.hdisplay > 0 and c.pref_mode.vdisplay > 0 and c.prop_crtc_id != 0) break c;
    } else return null;
    for (topo.crtcs[0..topo.crtc_count], 0..) |crtc, ci| {
        if (crtc.prop_active == 0 or crtc.prop_mode_id == 0) continue;
        const bit = @as(u32, 1) << @intCast(ci);
        const primary = for (topo.planes[0..topo.plane_count]) |p| {
            if (p.plane_type == DRM_PLANE_TYPE_PRIMARY and (p.possible_crtcs & bit) != 0) break p;
        } else continue;
        if (primary.prop_fb_id == 0 or primary.prop_crtc_id == 0) continue;
        const overlay: ?DrmPlaneInfo = for (topo.planes[0..topo.plane_count]) |p| {
            if (p.plane_type == DRM_PLANE_TYPE_OVERLAY and (p.possible_crtcs & bit) != 0 and p.prop_fb_id != 0) break p;
        } else null;
        return .{
            .connector_id = conn.connector_id,
            .conn_prop_crtc_id = conn.prop_crtc_id,
            .connector_type = conn.connector_type,
            .edid = conn.edid,
            .crtc = crtc,
            .primary = primary,
            .overlay = overlay,
            .mode = conn.pref_mode,
        };
    }
    return null;
}

pub const FrameCommit = struct {
    primary_fb_id: u32,
    primary_src: ?plane.FBox = null,
    plan: DcpPlanePlan = .{},
    in_fence_fd: i32 = -1,
    out_fence: ?*i32 = null,
};

fn fixed16(v: anytype) u64 {
    return switch (@typeInfo(@TypeOf(v))) {
        .float => @intFromFloat(@max(v, 0) * 65536.0),
        else => @as(u64, @intCast(v)) << 16,
    };
}

fn addPlaneState(batch: *AtomicBatch, pl: DrmPlaneInfo, crtc_id: u32, fb_id: u32, src: plane.FBox, dst: clip.Box, in_fence_fd: i32) bool {
    if (!batch.beginObj(pl.plane_id)) return false;
    var ok = batch.addProp(pl.prop_fb_id, fb_id) and batch.addProp(pl.prop_crtc_id, crtc_id);
    ok = ok and batch.addProp(pl.prop_src_x, fixed16(src.x)) and batch.addProp(pl.prop_src_y, fixed16(src.y));
    ok = ok and batch.addProp(pl.prop_src_w, fixed16(src.w)) and batch.addProp(pl.prop_src_h, fixed16(src.h));
    ok = ok and batch.addProp(pl.prop_crtc_x, @as(u64, @bitCast(@as(i64, dst.x)))) and batch.addProp(pl.prop_crtc_y, @as(u64, @bitCast(@as(i64, dst.y))));
    ok = ok and batch.addProp(pl.prop_crtc_w, @intCast(@max(dst.w, 0))) and batch.addProp(pl.prop_crtc_h, @intCast(@max(dst.h, 0)));
    if (ok and in_fence_fd >= 0 and pl.prop_in_fence_fd != 0) ok = batch.addProp(pl.prop_in_fence_fd, @as(u64, @bitCast(@as(i64, in_fence_fd))));
    return ok;
}

pub fn fenceSignaled(fd: i32) bool {
    if (fd < 0) return true;
    var pfd = [1]linux.pollfd{.{ .fd = fd, .events = linux.POLL.IN, .revents = 0 }};
    const rc = linux.poll(&pfd, 1, 0);
    return linux.errno(rc) == .SUCCESS and rc > 0 and (pfd[0].revents & linux.POLL.IN) != 0;
}

const SyncFenceInfo = extern struct {
    obj_name: [32]u8 = @splat(0),
    driver_name: [32]u8 = @splat(0),
    status: i32 = 0,
    flags: u32 = 0,
    timestamp_ns: u64 = 0,
};

const SyncFileInfo = extern struct {
    name: [32]u8 = @splat(0),
    status: i32 = 0,
    flags: u32 = 0,
    num_fences: u32 = 0,
    pad: u32 = 0,
    sync_fence_info: u64 = 0,
};

const SYNC_IOC_FILE_INFO: u32 = 0xC038_3E04;

comptime {
    if (@sizeOf(SyncFenceInfo) != 80) @compileError("SyncFenceInfo ABI mismatch");
    if (@sizeOf(SyncFileInfo) != 56) @compileError("SyncFileInfo ABI mismatch");
}

/// Non-blocking query of a signaled sync_file fence's completion timestamp
/// (CLOCK_MONOTONIC ns). Returns null if unsignaled or unsupported.
pub fn fenceTimestampNs(fd: i32) ?u64 {
    if (fd < 0 or !fenceSignaled(fd)) return null;
    var fences: [4]SyncFenceInfo = @splat(.{});
    var info: SyncFileInfo = .{
        .num_fences = fences.len,
        .sync_fence_info = @intFromPtr(&fences),
    };
    const rc = linux.ioctl(fd, SYNC_IOC_FILE_INFO, @intFromPtr(&info));
    if (linux.errno(rc) != .SUCCESS or info.num_fences == 0) return null;
    const n = @min(@as(usize, info.num_fences), fences.len);
    var max_ts: u64 = 0;
    for (fences[0..n]) |f| {
        if (f.timestamp_ns > max_ts) max_ts = f.timestamp_ns;
    }
    return if (max_ts > 0) max_ts else null;
}

fn addPlaneOff(batch: *AtomicBatch, pl: DrmPlaneInfo) bool {
    return batch.beginObj(pl.plane_id) and batch.addProp(pl.prop_fb_id, 0) and batch.addProp(pl.prop_crtc_id, 0);
}

fn addFramePlanes(batch: *AtomicBatch, pipe: *const OutputPipe, frame: FrameCommit) bool {
    const w = pipe.width();
    const h = pipe.height();
    if (pipe.crtc.prop_out_fence_ptr != 0) {
        if (frame.out_fence) |p| {
            p.* = -1;
            if (!(batch.beginObj(pipe.crtc.crtc_id) and batch.addProp(pipe.crtc.prop_out_fence_ptr, @intFromPtr(p)))) return false;
        }
    }
    const full_src: plane.FBox = .{ .x = 0, .y = 0, .w = @floatFromInt(w), .h = @floatFromInt(h) };
    const full_dst: clip.Box = .{ .w = @intCast(w), .h = @intCast(h) };
    if (!addPlaneState(batch, pipe.primary, pipe.crtc.crtc_id, frame.primary_fb_id, frame.primary_src orelse full_src, full_dst, frame.in_fence_fd)) return false;
    if (pipe.overlay) |ov| {
        if (frame.plan.overlay_active) {
            return addPlaneState(batch, ov, pipe.crtc.crtc_id, frame.plan.overlay_fb_id, frame.plan.overlay_src, frame.plan.overlay_dst, -1);
        }
        return addPlaneOff(batch, ov);
    }
    return !frame.plan.overlay_active;
}

pub fn buildModeset(batch: *AtomicBatch, pipe: *const OutputPipe, mode_blob_id: u32, frame: FrameCommit) bool {
    batch.* = .{};
    if (mode_blob_id == 0) return false;
    if (!(batch.beginObj(pipe.connector_id) and batch.addProp(pipe.conn_prop_crtc_id, pipe.crtc.crtc_id))) return false;
    if (!(batch.beginObj(pipe.crtc.crtc_id) and batch.addProp(pipe.crtc.prop_mode_id, mode_blob_id) and batch.addProp(pipe.crtc.prop_active, 1))) return false;
    var f = frame;
    if (pipe.crtc.prop_out_fence_ptr != 0) if (f.out_fence) |p| {
        p.* = -1;
        if (!batch.addProp(pipe.crtc.prop_out_fence_ptr, @intFromPtr(p))) return false;
        f.out_fence = null;
    };
    return addFramePlanes(batch, pipe, f);
}

pub fn buildPageFlip(batch: *AtomicBatch, pipe: *const OutputPipe, frame: FrameCommit) bool {
    batch.* = .{};
    return addFramePlanes(batch, pipe, frame);
}

pub fn buildCrtcPower(batch: *AtomicBatch, pipe: *const OutputPipe, on: bool, mode_blob_id: u32) bool {
    batch.* = .{};
    if (pipe.crtc.prop_active == 0 or !batch.beginObj(pipe.crtc.crtc_id)) return false;
    if (on) {
        if (mode_blob_id == 0 or pipe.crtc.prop_mode_id == 0) return false;
        if (!batch.addProp(pipe.crtc.prop_mode_id, mode_blob_id)) return false;
    }
    return batch.addProp(pipe.crtc.prop_active, if (on) 1 else 0);
}

pub const ScanoutState = struct {
    pub const SLOTS = 3;
    pub const DIRECT: u8 = SLOTS;

    slot_count: u8 = 2,
    front: ?u8 = null,
    pending: ?u8 = null,
    needs_modeset: bool = true,
    paused: bool = false,
    dpms_off: bool = false,
    submitted: u64 = 0,
    completed: u64 = 0,
    failed: u64 = 0,
    last_sequence: u32 = 0,

    pub fn acquire(self: *const ScanoutState) ?u8 {
        if (self.paused or self.dpms_off or self.pending != null) return null;
        var i: u8 = 0;
        while (i < self.slot_count) : (i += 1) {
            if (self.front == null or self.front.? != i) return i;
        }
        return null;
    }

    pub fn commitFlags(self: *const ScanoutState) u32 {
        return if (self.needs_modeset)
            DRM_MODE_ATOMIC_ALLOW_MODESET | DRM_MODE_PAGE_FLIP_EVENT
        else
            DRM_MODE_ATOMIC_NONBLOCK | DRM_MODE_PAGE_FLIP_EVENT;
    }

    pub fn committed(self: *ScanoutState, slot: u8) void {
        std.debug.assert(self.pending == null and (slot < self.slot_count or slot == DIRECT));
        self.pending = slot;
        self.needs_modeset = false;
        self.submitted += 1;
    }

    pub fn commitFailed(self: *ScanoutState) void {
        self.failed += 1;
    }

    pub fn flipComplete(self: *ScanoutState, sequence: u32) ?u8 {
        const p = self.pending orelse return null;
        const old = self.front;
        self.front = p;
        self.pending = null;
        self.completed += 1;
        self.last_sequence = sequence;
        return old;
    }

    pub const power_flags: u32 = DRM_MODE_ATOMIC_ALLOW_MODESET;

    pub fn powerCommit(self: *const ScanoutState, on: bool) ?bool {
        if (self.dpms_off == !on) return null;
        if (on and self.needs_modeset) return null;
        return on;
    }

    pub fn powered(self: *ScanoutState, on: bool) void {
        self.dpms_off = !on;
    }

    pub fn pause(self: *ScanoutState) void {
        self.paused = true;
    }

    pub fn resumeSeat(self: *ScanoutState) void {
        self.paused = false;
        self.needs_modeset = true;
        self.dpms_off = false;
        self.pending = null;
    }
};

pub const DrmDevice = struct {
    fd: i32 = -1,
    ioctl: *const fn (fd: i32, request: u32, arg: usize) usize = linux.ioctl,
    atomic_enabled: bool = false,
    topology: DrmTopology = .{},

    pub fn init(fd: i32) DrmDevice {
        var dev: DrmDevice = .{ .fd = fd };
        if (fd < 0) return dev;
        var cap_u: DrmSetClientCap = .{ .capability = DRM_CLIENT_CAP_UNIVERSAL_PLANES, .value = 1 };
        _ = linux.ioctl(fd, DRM_IOCTL_SET_CLIENT_CAP, @intFromPtr(&cap_u));
        var cap_a: DrmSetClientCap = .{ .capability = DRM_CLIENT_CAP_ATOMIC, .value = 1 };
        const rc = linux.ioctl(fd, DRM_IOCTL_SET_CLIENT_CAP, @intFromPtr(&cap_a));
        dev.atomic_enabled = (@as(isize, @bitCast(rc)) >= 0);
        return dev;
    }

    pub fn close(self: *DrmDevice) void {
        if (self.fd >= 0) _ = linux.close(self.fd);
        self.fd = -1;
        self.atomic_enabled = false;
    }

    pub fn findObjProp(self: *const DrmDevice, obj_id: u32, obj_type: u32, target_name: []const u8) ?struct { prop_id: u32, value: u64 } {
        if (self.fd < 0) return null;
        var prop_ids: [32]u32 = @splat(0);
        var prop_vals: [32]u64 = @splat(0);
        var req: DrmModeObjGetProperties = .{
            .props_ptr = @intFromPtr(&prop_ids),
            .prop_values_ptr = @intFromPtr(&prop_vals),
            .count_props = prop_ids.len,
            .obj_id = obj_id,
            .obj_type = obj_type,
        };
        if (@as(isize, @bitCast(self.ioctl(self.fd, DRM_IOCTL_MODE_OBJ_GETPROPERTIES, @intFromPtr(&req)))) < 0) return null;
        const count = @min(@as(usize, req.count_props), prop_ids.len);
        for (0..count) |i| {
            var gp: DrmModeGetProperty = .{ .prop_id = prop_ids[i] };
            if (@as(isize, @bitCast(self.ioctl(self.fd, DRM_IOCTL_MODE_GETPROPERTY, @intFromPtr(&gp)))) < 0) continue;
            const pname = std.mem.sliceTo(&gp.name, 0);
            if (std.mem.eql(u8, pname, target_name)) {
                return .{ .prop_id = prop_ids[i], .value = prop_vals[i] };
            }
        }
        return null;
    }

    pub fn discoverTopology(self: *DrmDevice) DrmTopology {
        var topo: DrmTopology = .{};
        if (self.fd < 0) return topo;

        var crtc_ids: [4]u32 = @splat(0);
        var conn_ids: [8]u32 = @splat(0);
        var res: DrmModeCardRes = .{
            .crtc_id_ptr = @intFromPtr(&crtc_ids),
            .connector_id_ptr = @intFromPtr(&conn_ids),
            .count_crtcs = crtc_ids.len,
            .count_connectors = conn_ids.len,
        };
        if (@as(isize, @bitCast(self.ioctl(self.fd, DRM_IOCTL_MODE_GETRESOURCES, @intFromPtr(&res)))) >= 0) {
            const n_crtcs = @min(@as(usize, res.count_crtcs), topo.crtcs.len);
            for (0..n_crtcs) |i| {
                var crtc: DrmModeCrtc = .{ .crtc_id = crtc_ids[i] };
                if (@as(isize, @bitCast(self.ioctl(self.fd, DRM_IOCTL_MODE_GETCRTC, @intFromPtr(&crtc)))) < 0) continue;
                var ci: DrmCrtcInfo = .{
                    .crtc_id = crtc.crtc_id,
                    .gamma_size = crtc.gamma_size,
                    .mode_valid = crtc.mode_valid != 0,
                    .width = crtc.mode.hdisplay,
                    .height = crtc.mode.vdisplay,
                    .vrefresh = if (crtc.mode.vrefresh > 0) crtc.mode.vrefresh else 60,
                };
                if (self.findObjProp(crtc.crtc_id, DRM_MODE_OBJECT_CRTC, "ACTIVE")) |p| ci.prop_active = p.prop_id;
                if (self.findObjProp(crtc.crtc_id, DRM_MODE_OBJECT_CRTC, "MODE_ID")) |p| ci.prop_mode_id = p.prop_id;
                if (self.findObjProp(crtc.crtc_id, DRM_MODE_OBJECT_CRTC, "GAMMA_LUT")) |p| ci.prop_gamma_lut = p.prop_id;
                if (self.findObjProp(crtc.crtc_id, DRM_MODE_OBJECT_CRTC, "DEGAMMA_LUT")) |p| ci.prop_degamma_lut = p.prop_id;
                if (self.findObjProp(crtc.crtc_id, DRM_MODE_OBJECT_CRTC, "CTM")) |p| ci.prop_ctm = p.prop_id;
                if (self.findObjProp(crtc.crtc_id, DRM_MODE_OBJECT_CRTC, "OUT_FENCE_PTR")) |p| ci.prop_out_fence_ptr = p.prop_id;
                topo.crtcs[topo.crtc_count] = ci;
                topo.crtc_count += 1;
            }

            const n_conns = @min(@as(usize, res.count_connectors), topo.connectors.len);
            for (0..n_conns) |i| {
                // The kernel copies no modes at all when they do not all fit; vkms has over 16.
                var modes: [128]DrmModeModeInfo = @splat(.{});
                var conn: DrmModeGetConnector = .{
                    .connector_id = conn_ids[i],
                    .modes_ptr = @intFromPtr(&modes),
                    .count_modes = modes.len,
                };
                if (@as(isize, @bitCast(self.ioctl(self.fd, DRM_IOCTL_MODE_GETCONNECTOR, @intFromPtr(&conn)))) < 0) continue;
                var info: DrmConnectorInfo = .{
                    .connector_id = conn.connector_id,
                    .connector_type = conn.connector_type,
                    .connected = conn.connection == 1,
                    .mm_width = conn.mm_width,
                    .mm_height = conn.mm_height,
                };
                if (conn.count_modes > 0) {
                    info.pref_w = modes[0].hdisplay;
                    info.pref_h = modes[0].vdisplay;
                    info.pref_vrefresh = if (modes[0].vrefresh > 0) modes[0].vrefresh else 60;
                    info.pref_mode = modes[0];
                }
                if (self.findObjProp(conn.connector_id, DRM_MODE_OBJECT_CONNECTOR, "CRTC_ID")) |p| info.prop_crtc_id = p.prop_id;
                info.edid = self.connectorEdid(conn.connector_id);
                topo.connectors[topo.connector_count] = info;
                topo.connector_count += 1;
            }
        }

        var plane_ids: [16]u32 = @splat(0);
        var pres: DrmModeGetPlaneRes = .{
            .plane_id_ptr = @intFromPtr(&plane_ids),
            .count_planes = plane_ids.len,
        };
        if (@as(isize, @bitCast(self.ioctl(self.fd, DRM_IOCTL_MODE_GETPLANERESOURCES, @intFromPtr(&pres)))) >= 0) {
            const n_planes = @min(@as(usize, pres.count_planes), topo.planes.len);
            for (0..n_planes) |i| {
                var pl: DrmModeGetPlane = .{ .plane_id = plane_ids[i] };
                if (@as(isize, @bitCast(self.ioctl(self.fd, DRM_IOCTL_MODE_GETPLANE, @intFromPtr(&pl)))) < 0) continue;
                var pi: DrmPlaneInfo = .{
                    .plane_id = pl.plane_id,
                    .crtc_id = pl.crtc_id,
                    .possible_crtcs = pl.possible_crtcs,
                };
                if (self.findObjProp(pl.plane_id, DRM_MODE_OBJECT_PLANE, "type")) |p| pi.plane_type = p.value;
                if (self.findObjProp(pl.plane_id, DRM_MODE_OBJECT_PLANE, "FB_ID")) |p| pi.prop_fb_id = p.prop_id;
                if (self.findObjProp(pl.plane_id, DRM_MODE_OBJECT_PLANE, "CRTC_ID")) |p| pi.prop_crtc_id = p.prop_id;
                if (self.findObjProp(pl.plane_id, DRM_MODE_OBJECT_PLANE, "SRC_X")) |p| pi.prop_src_x = p.prop_id;
                if (self.findObjProp(pl.plane_id, DRM_MODE_OBJECT_PLANE, "SRC_Y")) |p| pi.prop_src_y = p.prop_id;
                if (self.findObjProp(pl.plane_id, DRM_MODE_OBJECT_PLANE, "SRC_W")) |p| pi.prop_src_w = p.prop_id;
                if (self.findObjProp(pl.plane_id, DRM_MODE_OBJECT_PLANE, "SRC_H")) |p| pi.prop_src_h = p.prop_id;
                if (self.findObjProp(pl.plane_id, DRM_MODE_OBJECT_PLANE, "CRTC_X")) |p| pi.prop_crtc_x = p.prop_id;
                if (self.findObjProp(pl.plane_id, DRM_MODE_OBJECT_PLANE, "CRTC_Y")) |p| pi.prop_crtc_y = p.prop_id;
                if (self.findObjProp(pl.plane_id, DRM_MODE_OBJECT_PLANE, "CRTC_W")) |p| pi.prop_crtc_w = p.prop_id;
                if (self.findObjProp(pl.plane_id, DRM_MODE_OBJECT_PLANE, "CRTC_H")) |p| pi.prop_crtc_h = p.prop_id;
                if (self.findObjProp(pl.plane_id, DRM_MODE_OBJECT_PLANE, "IN_FENCE_FD")) |p| pi.prop_in_fence_fd = p.prop_id;
                pi.formats = self.planeFormats(pl.plane_id);

                const idx = topo.plane_count;
                topo.planes[idx] = pi;
                topo.plane_count += 1;
                if (pi.plane_type == DRM_PLANE_TYPE_PRIMARY and topo.primary_plane_idx == null) topo.primary_plane_idx = idx;
                if (pi.plane_type == DRM_PLANE_TYPE_OVERLAY and topo.overlay_plane_idx == null) topo.overlay_plane_idx = idx;
            }
        }
        self.topology = topo;
        return topo;
    }

    pub fn testPrimaryScale(self: *const DrmDevice, pipe: *const OutputPipe, mode_blob_id: u32, fb_id: u32, src_w: u32, src_h: u32) bool {
        if (self.fd < 0 or fb_id == 0 or mode_blob_id == 0) return false;
        var batch: AtomicBatch = .{};
        const frame: FrameCommit = .{
            .primary_fb_id = fb_id,
            .primary_src = .{ .x = 0, .y = 0, .w = @floatFromInt(src_w), .h = @floatFromInt(src_h) },
        };
        if (!buildModeset(&batch, pipe, mode_blob_id, frame)) return false;
        return self.commitBatch(&batch, DRM_MODE_ATOMIC_TEST_ONLY | DRM_MODE_ATOMIC_ALLOW_MODESET);
    }

    fn connectorEdid(self: *const DrmDevice, conn_id: u32) EdidInfo {
        const p = self.findObjProp(conn_id, DRM_MODE_OBJECT_CONNECTOR, "EDID") orelse return .{};
        if (p.value == 0) return .{};
        var blob: [512]u8 align(8) = undefined;
        var req: DrmGetBlob = .{ .blob_id = @truncate(p.value), .length = 0, .data = 0 };
        if (@as(isize, @bitCast(self.ioctl(self.fd, DRM_IOCTL_MODE_GETPROPBLOB, @intFromPtr(&req)))) < 0) return .{};
        if (req.length < 128 or req.length > blob.len) return .{};
        req.data = @intFromPtr(&blob);
        if (@as(isize, @bitCast(self.ioctl(self.fd, DRM_IOCTL_MODE_GETPROPBLOB, @intFromPtr(&req)))) < 0) return .{};
        return parseEdid(blob[0..req.length]);
    }

    fn planeFormats(self: *const DrmDevice, plane_id: u32) PlaneFormats {
        if (self.findObjProp(plane_id, DRM_MODE_OBJECT_PLANE, "IN_FORMATS")) |p| {
            var blob: [4096]u8 align(8) = undefined;
            var req: DrmGetBlob = .{ .blob_id = @truncate(p.value), .length = blob.len, .data = @intFromPtr(&blob) };
            const rc = self.ioctl(self.fd, DRM_IOCTL_MODE_GETPROPBLOB, @intFromPtr(&req));
            // The kernel copies nothing when the blob's size is not the one
            // asked for, so ask again with the size it answered.
            if (@as(isize, @bitCast(rc)) >= 0 and req.length <= blob.len) {
                const again = self.ioctl(self.fd, DRM_IOCTL_MODE_GETPROPBLOB, @intFromPtr(&req));
                if (@as(isize, @bitCast(again)) >= 0) if (PlaneFormats.parse(blob[0..req.length])) |f| return f;
            }
        }
        var list: [64]u32 = @splat(0);
        var pl: DrmModeGetPlane = .{ .plane_id = plane_id, .count_format_types = list.len, .format_type_ptr = @intFromPtr(&list) };
        if (@as(isize, @bitCast(self.ioctl(self.fd, DRM_IOCTL_MODE_GETPLANE, @intFromPtr(&pl)))) < 0) return .{};
        if (pl.count_format_types > list.len) return .{};
        return PlaneFormats.linear(list[0..pl.count_format_types]);
    }

    pub fn deviceNumber(self: *const DrmDevice) u64 {
        var st: linux.Statx = undefined;
        if (linux.errno(linux.statx(self.fd, "", linux.AT.EMPTY_PATH, .{ .TYPE = true }, &st)) != .SUCCESS) return 0;
        const ma: u64 = st.rdev_major;
        const mi: u64 = st.rdev_minor;
        return ((ma & 0xfffff000) << 32) | ((ma & 0xfff) << 8) | ((mi & 0xffffff00) << 12) | (mi & 0xff);
    }

    /// The same card on a file of its own, so handles imported here never
    /// meet the ones Mesa keeps on `fd` (importing a buffer twice on one file
    /// gives the same handle, and closing it would take it from Mesa).
    pub fn openSibling(self: *const DrmDevice) DrmDevice {
        if (self.fd < 0) return .{};
        var buf: [32]u8 = undefined;
        const path = std.fmt.bufPrintSentinel(&buf, "/proc/self/fd/{d}", .{self.fd}, 0) catch return .{};
        const rc = linux.open(path.ptr, .{ .ACCMODE = .RDWR, .CLOEXEC = true }, 0);
        if (linux.errno(rc) != .SUCCESS) return .{};
        const fd: i32 = @intCast(rc);
        // Opening a card that has no master makes this file its master, and
        // the seat's file could then not commit.
        _ = linux.ioctl(fd, DRM_IOCTL_DROP_MASTER, 0);
        return .{ .fd = fd };
    }

    pub fn addClientFb(self: *const DrmDevice, d: *const egl.DmabufDesc) ?u32 {
        if (self.fd < 0 or d.plane_count == 0 or d.plane_count > 4 or d.width == 0 or d.height == 0) return null;
        const mod = d.planes[0].modifier;
        if (mod == egl.DRM_FORMAT_MOD_INVALID) return null;
        const explicit = (self.getCap(DRM_CAP_ADDFB2_MODIFIERS) orelse 0) != 0;
        if (!explicit and mod != egl.DRM_FORMAT_MOD_LINEAR) return null;
        var req: DrmModeFbCmd2 = .{ .width = d.width, .height = d.height, .pixel_format = d.format, .flags = if (explicit) DRM_MODE_FB_MODIFIERS else 0 };
        defer for (req.handles, 0..) |h, i| {
            if (h == 0 or std.mem.indexOfScalar(u32, req.handles[0..i], h) != null) continue;
            var gc: DrmGemClose = .{ .handle = h };
            _ = self.ioctl(self.fd, DRM_IOCTL_GEM_CLOSE, @intFromPtr(&gc));
        };
        for (d.planes[0..d.plane_count], 0..) |p, i| {
            req.handles[i] = self.primeFdToHandle(p.fd) orelse return null;
            req.pitches[i] = p.pitch;
            req.offsets[i] = p.offset;
            req.modifier[i] = if (explicit) mod else 0;
        }
        const rc = self.ioctl(self.fd, DRM_IOCTL_MODE_ADDFB2, @intFromPtr(&req));
        return if (@as(isize, @bitCast(rc)) < 0) null else req.fb_id;
    }

    pub fn primeFdToHandle(self: *const DrmDevice, dmabuf_fd: i32) ?u32 {
        if (self.fd < 0 or dmabuf_fd < 0) return null;
        var req: DrmPrimeHandle = .{ .fd = dmabuf_fd };
        const rc = self.ioctl(self.fd, DRM_IOCTL_PRIME_FD_TO_HANDLE, @intFromPtr(&req));
        if (@as(isize, @bitCast(rc)) < 0) return null;
        return req.handle;
    }

    /// A framebuffer over a single-plane buffer. A driver without format
    /// modifiers (virtio-gpu) refuses DRM_MODE_FB_MODIFIERS even for LINEAR,
    /// which it then takes unnamed; any other layout it could not scan out.
    pub fn addFb2(
        self: *const DrmDevice,
        width: u32,
        height: u32,
        pixel_format: u32,
        handle: u32,
        pitch: u32,
        offset: u32,
        modifier: u64,
    ) ?u32 {
        if (self.fd < 0 or width == 0 or height == 0) return null;
        const explicit = modifier != egl.DRM_FORMAT_MOD_INVALID and (self.getCap(DRM_CAP_ADDFB2_MODIFIERS) orelse 0) != 0;
        if (!explicit and modifier != egl.DRM_FORMAT_MOD_INVALID and modifier != egl.DRM_FORMAT_MOD_LINEAR) return null;
        var req: DrmModeFbCmd2 = .{
            .width = width,
            .height = height,
            .pixel_format = pixel_format,
            .flags = if (explicit) DRM_MODE_FB_MODIFIERS else 0,
            .handles = .{ handle, 0, 0, 0 },
            .pitches = .{ pitch, 0, 0, 0 },
            .offsets = .{ offset, 0, 0, 0 },
            .modifier = .{ if (explicit) modifier else 0, 0, 0, 0 },
        };
        const rc = self.ioctl(self.fd, DRM_IOCTL_MODE_ADDFB2, @intFromPtr(&req));
        if (@as(isize, @bitCast(rc)) < 0) return null;
        return req.fb_id;
    }

    pub fn rmFb(self: *const DrmDevice, fb_id: u32) bool {
        if (self.fd < 0 or fb_id == 0) return false;
        var id: u32 = fb_id;
        const rc = self.ioctl(self.fd, DRM_IOCTL_MODE_RMFB, @intFromPtr(&id));
        return @as(isize, @bitCast(rc)) >= 0;
    }

    pub fn syncobjCreate(self: *const DrmDevice, flags: u32) ?u32 {
        if (self.fd < 0) return null;
        var req: DrmSyncobjCreate = .{ .flags = flags };
        const rc = self.ioctl(self.fd, DRM_IOCTL_SYNCOBJ_CREATE, @intFromPtr(&req));
        if (@as(isize, @bitCast(rc)) < 0) return null;
        return req.handle;
    }

    pub fn syncobjDestroy(self: *const DrmDevice, handle: u32) bool {
        if (self.fd < 0 or handle == 0) return false;
        var req: DrmSyncobjDestroy = .{ .handle = handle };
        const rc = self.ioctl(self.fd, DRM_IOCTL_SYNCOBJ_DESTROY, @intFromPtr(&req));
        return @as(isize, @bitCast(rc)) >= 0;
    }

    pub fn syncobjFdToHandle(self: *const DrmDevice, sync_fd: i32, flags: u32) ?u32 {
        if (self.fd < 0 or sync_fd < 0) return null;
        var req: DrmSyncobjHandle = .{ .fd = sync_fd, .flags = flags };
        const rc = self.ioctl(self.fd, DRM_IOCTL_SYNCOBJ_FD_TO_HANDLE, @intFromPtr(&req));
        if (@as(isize, @bitCast(rc)) < 0) return null;
        return req.handle;
    }

    pub fn syncobjHandleToFd(self: *const DrmDevice, handle: u32, flags: u32) ?i32 {
        if (self.fd < 0 or handle == 0) return null;
        var req: DrmSyncobjHandle = .{ .handle = handle, .flags = flags };
        const rc = self.ioctl(self.fd, DRM_IOCTL_SYNCOBJ_HANDLE_TO_FD, @intFromPtr(&req));
        if (@as(isize, @bitCast(rc)) < 0) return null;
        return req.fd;
    }

    pub fn createGammaBlob(self: *const DrmDevice, lut: []const DrmColorLut) ?u32 {
        if (self.fd < 0 or lut.len == 0) return null;
        var req: DrmCreateBlob = .{
            .data = @intFromPtr(lut.ptr),
            .length = @intCast(lut.len * @sizeOf(DrmColorLut)),
        };
        const rc = self.ioctl(self.fd, DRM_IOCTL_MODE_CREATEPROPBLOB, @intFromPtr(&req));
        if (@as(isize, @bitCast(rc)) < 0) return null;
        return req.blob_id;
    }

    pub fn destroyPropBlob(self: *const DrmDevice, blob_id: u32) bool {
        if (self.fd < 0 or blob_id == 0) return false;
        var id: u32 = blob_id;
        const rc = self.ioctl(self.fd, DRM_IOCTL_MODE_DESTROYPROPBLOB, @intFromPtr(&id));
        return @as(isize, @bitCast(rc)) >= 0;
    }

    pub fn atomicCommit(
        self: *const DrmDevice,
        objs: []const u32,
        prop_counts: []const u32,
        props: []const u32,
        values: []const u64,
        flags: u32,
    ) bool {
        if (self.fd < 0 or !self.atomic_enabled or objs.len != prop_counts.len) return false;
        var req: DrmModeAtomic = .{
            .flags = flags,
            .count_objs = @intCast(objs.len),
            .objs_ptr = @intFromPtr(objs.ptr),
            .count_props_ptr = @intFromPtr(prop_counts.ptr),
            .props_ptr = @intFromPtr(props.ptr),
            .prop_values_ptr = @intFromPtr(values.ptr),
        };
        const rc = self.ioctl(self.fd, DRM_IOCTL_MODE_ATOMIC, @intFromPtr(&req));
        return @as(isize, @bitCast(rc)) >= 0;
    }

    pub fn commitBatchUser(self: *const DrmDevice, batch: *const AtomicBatch, flags: u32, user_data: u64) bool {
        if (self.fd < 0 or !self.atomic_enabled) return false;
        var req: DrmModeAtomic = .{
            .flags = flags,
            .count_objs = @intCast(batch.obj_len),
            .objs_ptr = @intFromPtr(&batch.objs),
            .count_props_ptr = @intFromPtr(&batch.prop_counts),
            .props_ptr = @intFromPtr(&batch.props),
            .prop_values_ptr = @intFromPtr(&batch.values),
            .user_data = user_data,
        };
        const rc = self.ioctl(self.fd, DRM_IOCTL_MODE_ATOMIC, @intFromPtr(&req));
        return @as(isize, @bitCast(rc)) >= 0;
    }

    pub fn createModeBlob(self: *const DrmDevice, mode: *const DrmModeModeInfo) ?u32 {
        if (self.fd < 0) return null;
        var req: DrmCreateBlob = .{ .data = @intFromPtr(mode), .length = @sizeOf(DrmModeModeInfo) };
        const rc = self.ioctl(self.fd, DRM_IOCTL_MODE_CREATEPROPBLOB, @intFromPtr(&req));
        if (@as(isize, @bitCast(rc)) < 0) return null;
        return req.blob_id;
    }

    pub fn syncobjImportSyncFile(self: *const DrmDevice, handle: u32, sync_fd: i32) bool {
        if (self.fd < 0 or handle == 0 or sync_fd < 0) return false;
        var req: DrmSyncobjHandle = .{ .handle = handle, .flags = DRM_SYNCOBJ_FD_TO_HANDLE_FLAGS_IMPORT_SYNC_FILE, .fd = sync_fd };
        return @as(isize, @bitCast(self.ioctl(self.fd, DRM_IOCTL_SYNCOBJ_FD_TO_HANDLE, @intFromPtr(&req)))) >= 0;
    }

    pub fn syncobjExportSyncFile(self: *const DrmDevice, handle: u32) ?i32 {
        return self.syncobjHandleToFd(handle, DRM_SYNCOBJ_HANDLE_TO_FD_FLAGS_EXPORT_SYNC_FILE);
    }

    pub fn commitBatch(self: *const DrmDevice, batch: *const AtomicBatch, flags: u32) bool {
        return self.atomicCommit(
            batch.objs[0..batch.obj_len],
            batch.prop_counts[0..batch.obj_len],
            batch.props[0..batch.prop_len],
            batch.values[0..batch.prop_len],
            flags,
        );
    }

    pub fn getCap(self: *const DrmDevice, cap: u64) ?u64 {
        if (self.fd < 0) return null;
        var req: DrmGetCap = .{ .capability = cap };
        if (@as(isize, @bitCast(self.ioctl(self.fd, DRM_IOCTL_GET_CAP, @intFromPtr(&req)))) < 0) return null;
        return req.value;
    }

    pub fn supportsSyncobjTimeline(self: *const DrmDevice) bool {
        return (self.getCap(DRM_CAP_SYNCOBJ_TIMELINE) orelse 0) != 0;
    }

    pub fn syncobjTimelineWait(self: *const DrmDevice, handle: u32, point: u64, deadline_ns: i64, flags: u32) bool {
        if (self.fd < 0 or handle == 0) return false;
        var h = handle;
        var p = point;
        var req: DrmSyncobjTimelineWait = .{
            .handles = @intFromPtr(&h),
            .points = @intFromPtr(&p),
            .timeout_nsec = deadline_ns,
            .count_handles = 1,
            .flags = flags | DRM_SYNCOBJ_WAIT_FLAGS_WAIT_ALL,
        };
        return @as(isize, @bitCast(self.ioctl(self.fd, DRM_IOCTL_SYNCOBJ_TIMELINE_WAIT, @intFromPtr(&req)))) >= 0;
    }

    pub fn syncobjTimelineSignal(self: *const DrmDevice, handle: u32, point: u64) bool {
        if (self.fd < 0 or handle == 0) return false;
        var h = handle;
        var p = point;
        var req: DrmSyncobjTimelineArray = .{ .handles = @intFromPtr(&h), .points = @intFromPtr(&p), .count_handles = 1 };
        return @as(isize, @bitCast(self.ioctl(self.fd, DRM_IOCTL_SYNCOBJ_TIMELINE_SIGNAL, @intFromPtr(&req)))) >= 0;
    }

    pub fn syncobjSignaled(self: *const DrmDevice, handle: u32, point: u64) bool {
        return self.syncobjTimelineWait(handle, point, 0, 0);
    }

    pub fn syncobjEventfd(self: *const DrmDevice, handle: u32, point: u64, event_fd: i32) bool {
        if (self.fd < 0 or handle == 0 or event_fd < 0) return false;
        var req: DrmSyncobjEventfd = .{ .handle = handle, .point = point, .fd = event_fd };
        return @as(isize, @bitCast(self.ioctl(self.fd, DRM_IOCTL_SYNCOBJ_EVENTFD, @intFromPtr(&req)))) >= 0;
    }

    pub fn syncobjQuery(self: *const DrmDevice, handle: u32) ?u64 {
        if (self.fd < 0 or handle == 0) return null;
        var h = handle;
        var p: u64 = 0;
        var req: DrmSyncobjTimelineArray = .{ .handles = @intFromPtr(&h), .points = @intFromPtr(&p), .count_handles = 1 };
        if (@as(isize, @bitCast(self.ioctl(self.fd, DRM_IOCTL_SYNCOBJ_QUERY, @intFromPtr(&req)))) < 0) return null;
        return p;
    }

    pub fn syncobjTransfer(self: *const DrmDevice, src: u32, src_point: u64, dst: u32, dst_point: u64) bool {
        if (self.fd < 0 or src == 0 or dst == 0) return false;
        var req: DrmSyncobjTransfer = .{ .src_handle = src, .dst_handle = dst, .src_point = src_point, .dst_point = dst_point };
        return @as(isize, @bitCast(self.ioctl(self.fd, DRM_IOCTL_SYNCOBJ_TRANSFER, @intFromPtr(&req)))) >= 0;
    }

    pub fn readEvents(self: *const DrmDevice, out: []DrmEvent) usize {
        if (self.fd < 0 or out.len == 0) return 0;
        var buf: [1024]u8 = undefined;
        const rc = linux.read(self.fd, &buf, buf.len);
        if (linux.errno(rc) != .SUCCESS or rc == 0) return 0;
        return parseDrmEvents(buf[0..rc], out);
    }
};

test "drm_dcp: headless mock DrmEvent page-flip/vblank reader and AtomicBatch" {
    var pfd: [2]i32 = undefined;
    try std.testing.expectEqual(@as(usize, 0), linux.pipe2(&pfd, .{ .NONBLOCK = true, .CLOEXEC = true }));
    defer _ = linux.close(pfd[0]);
    defer _ = linux.close(pfd[1]);

    const flip_ev: DrmEventVblank = .{
        .base = .{ .type = DRM_EVENT_FLIP_COMPLETE, .length = @sizeOf(DrmEventVblank) },
        .user_data = 0xCAFEBABE,
        .tv_sec = 100,
        .tv_usec = 16667,
        .sequence = 42,
        .crtc_id = 31,
    };
    const vb_ev: DrmEventVblank = .{
        .base = .{ .type = DRM_EVENT_VBLANK, .length = @sizeOf(DrmEventVblank) },
        .user_data = 0x1234,
        .tv_sec = 100,
        .tv_usec = 33333,
        .sequence = 43,
        .crtc_id = 31,
    };
    _ = linux.write(pfd[1], std.mem.asBytes(&flip_ev).ptr, @sizeOf(DrmEventVblank));
    _ = linux.write(pfd[1], std.mem.asBytes(&vb_ev).ptr, @sizeOf(DrmEventVblank));

    var mock_dev: DrmDevice = .{ .fd = pfd[0], .atomic_enabled = false };
    var events: [4]DrmEvent = undefined;
    const n = mock_dev.readEvents(&events);
    try std.testing.expectEqual(@as(usize, 2), n);
    switch (events[0]) {
        .flip_complete => |fc| {
            try std.testing.expectEqual(@as(u64, 0xCAFEBABE), fc.user_data);
            try std.testing.expectEqual(@as(u32, 42), fc.sequence);
            try std.testing.expectEqual(@as(u32, 31), fc.crtc_id);
        },
        else => return error.TestUnexpectedResult,
    }
    switch (events[1]) {
        .vblank => |vb| {
            try std.testing.expectEqual(@as(u32, 43), vb.sequence);
        },
        else => return error.TestUnexpectedResult,
    }

    try std.testing.expectEqual(@as(?u32, null), mock_dev.syncobjCreate(0));
    try std.testing.expectEqual(@as(?u32, null), mock_dev.primeFdToHandle(pfd[1]));
    const topo = mock_dev.discoverTopology();
    try std.testing.expectEqual(@as(usize, 0), topo.connector_count);

    var batch: AtomicBatch = .{};
    try std.testing.expect(batch.beginObj(40));
    try std.testing.expect(batch.addProp(10, 55));
    try std.testing.expect(batch.addProp(11, 31));
    try std.testing.expectEqual(@as(usize, 1), batch.obj_len);
    try std.testing.expectEqual(@as(u32, 2), batch.prop_counts[0]);
    try std.testing.expectEqual(@as(usize, 2), batch.prop_len);
}
