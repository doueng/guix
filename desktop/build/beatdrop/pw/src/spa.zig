// SPDX-License-Identifier: GPL-2.0-or-later
//! The few PipeWire and SPA types beatdropd-pw touches, declared by hand
//! instead of @cImport, because SPA's pod API is static inline functions and
//! variadic macros. Layouts and constants are PipeWire 1.6's (checked by the
//! golden pod bytes below, which the C SPA builder produced).
const std = @import("std");
const assert = std.debug.assert;

pub const type_bool: u32 = 2;
pub const type_id: u32 = 3;
pub const type_int: u32 = 4;
pub const type_float: u32 = 6;
pub const type_array: u32 = 13;
pub const type_object: u32 = 15;
pub const object_props: u32 = 262146;
pub const object_format: u32 = 262147;
pub const param_props: u32 = 2;
pub const param_enum_format: u32 = 3;
pub const format_media_type: u32 = 1;
pub const format_media_subtype: u32 = 2;
pub const format_audio_format: u32 = 65537;
pub const format_audio_rate: u32 = 65539;
pub const format_audio_channels: u32 = 65540;
pub const format_audio_position: u32 = 65541;
pub const media_type_audio: u32 = 1;
pub const media_subtype_raw: u32 = 1;
pub const audio_format_f32: u32 = 283;
pub const channel_fl: u32 = 3;
pub const channel_fr: u32 = 4;
pub const prop_volume: u32 = 65539;
pub const prop_mute: u32 = 65540;
pub const prop_channel_volumes: u32 = 65544;
pub const prop_soft_mute: u32 = 65551;
pub const prop_soft_volumes: u32 = 65552;

pub const direction_input: c_int = 0;
pub const id_any: u32 = 0xffff_ffff;
pub const stream_flag_autoconnect: c_int = 1;
pub const stream_flag_map_buffers: c_int = 4;
pub const stream_flag_rt_process: c_int = 16;
pub const stream_state_error: c_int = -1;
pub const stream_state_streaming: c_int = 3;

pub const Pod = extern struct { size: u32, type: u32 };
pub const Chunk = extern struct { offset: u32, size: u32, stride: i32, flags: i32 };
pub const Data = extern struct {
    type: u32,
    flags: u32,
    fd: i64,
    mapoffset: u32,
    maxsize: u32,
    data: ?*anyopaque,
    chunk: ?*Chunk,
};
pub const Buffer = extern struct { n_metas: u32, n_datas: u32, metas: ?*anyopaque, datas: ?[*]Data };
pub const PwBuffer = extern struct { buffer: ?*Buffer, user_data: ?*anyopaque, size: u64, requested: u64, time: u64 };
pub const Hook = extern struct { opaque_words: [6]usize = @splat(0) };

pub const StreamEvents = extern struct {
    version: u32 = 2,
    destroy: ?*const fn (?*anyopaque) callconv(.c) void = null,
    state_changed: ?*const fn (?*anyopaque, c_int, c_int, ?[*:0]const u8) callconv(.c) void = null,
    control_info: ?*const anyopaque = null,
    io_changed: ?*const anyopaque = null,
    param_changed: ?*const fn (?*anyopaque, u32, ?*const Pod) callconv(.c) void = null,
    add_buffer: ?*const anyopaque = null,
    remove_buffer: ?*const anyopaque = null,
    process: ?*const fn (?*anyopaque) callconv(.c) void = null,
    drained: ?*const anyopaque = null,
    command: ?*const anyopaque = null,
    trigger_done: ?*const anyopaque = null,
};

comptime {
    assert(@sizeOf(StreamEvents) == 96);
    assert(@offsetOf(StreamEvents, "param_changed") == 40);
    assert(@offsetOf(StreamEvents, "process") == 64);
    assert(@sizeOf(PwBuffer) == 40);
    assert(@sizeOf(Buffer) == 24);
    assert(@sizeOf(Data) == 40 and @offsetOf(Data, "maxsize") == 20 and @offsetOf(Data, "chunk") == 32);
    assert(@sizeOf(Chunk) == 16);
    assert(@sizeOf(Hook) == 48);
}

/// Writes pods into a fixed buffer; 8-byte aligned like spa_pod_builder.
pub const Builder = struct {
    buf: []align(8) u8,
    len: usize = 0,

    fn put(self: *Builder, v: u32) void {
        assert(self.len + 4 <= self.buf.len);
        std.mem.writeInt(u32, self.buf[self.len..][0..4], v, .little);
        self.len += 4;
    }
    fn pad(self: *Builder) void {
        while (self.len % 8 != 0) self.put(0);
    }
    /// Starts an object; returns the offset to pass to endObject.
    pub fn beginObject(self: *Builder, object_type: u32, id: u32) usize {
        assert(self.len % 8 == 0);
        const at = self.len;
        self.put(0);
        self.put(type_object);
        self.put(object_type);
        self.put(id);
        return at;
    }
    pub fn endObject(self: *Builder, at: usize) *const Pod {
        const size: u32 = @intCast(self.len - at - 8);
        std.mem.writeInt(u32, self.buf[at..][0..4], size, .little);
        return @ptrCast(@alignCast(&self.buf[at]));
    }
    fn propScalar(self: *Builder, key: u32, t: u32, v: u32) void {
        self.put(key);
        self.put(0);
        self.put(4);
        self.put(t);
        self.put(v);
        self.pad();
    }
    pub fn propId(self: *Builder, key: u32, v: u32) void {
        self.propScalar(key, type_id, v);
    }
    pub fn propInt(self: *Builder, key: u32, v: u32) void {
        self.propScalar(key, type_int, v);
    }
    pub fn propBool(self: *Builder, key: u32, v: bool) void {
        self.propScalar(key, type_bool, @intFromBool(v));
    }
    pub fn propArray(self: *Builder, key: u32, child_type: u32, items: []const u32) void {
        self.put(key);
        self.put(0);
        self.put(@intCast(8 + 4 * items.len));
        self.put(type_array);
        self.put(4);
        self.put(child_type);
        for (items) |v| self.put(v);
        self.pad();
    }
};

/// EnumFormat: raw F32 audio at `rate`, stereo FL FR.
pub fn buildFormat(b: *Builder, rate: u32) *const Pod {
    const at = b.beginObject(object_format, param_enum_format);
    b.propId(format_media_type, media_type_audio);
    b.propId(format_media_subtype, media_subtype_raw);
    b.propId(format_audio_format, audio_format_f32);
    b.propInt(format_audio_rate, rate);
    b.propInt(format_audio_channels, 2);
    b.propArray(format_audio_position, type_id, &.{ channel_fl, channel_fr });
    return b.endObject(at);
}

/// Props that pin PipeWire's own volume to unity: softMute false, softVolumes 1, 1.
pub fn buildUnity(b: *Builder) *const Pod {
    const at = b.beginObject(object_props, param_props);
    b.propBool(prop_soft_mute, false);
    const one: u32 = @bitCast(@as(f32, 1.0));
    b.propArray(prop_soft_volumes, type_float, &.{ one, one });
    return b.endObject(at);
}

pub const Props = struct {
    mute: ?bool = null,
    volumes_buf: [16]f32 = undefined,
    volumes_len: usize = 0,
    saw_volumes: bool = false,
    volume: ?f32 = null,
    /// softVolumes not at unity or softMute on: PipeWire would scale again.
    soft_not_unity: bool = false,

    pub fn volumes(self: *const Props) []const f32 {
        return self.volumes_buf[0..self.volumes_len];
    }
};

fn rd(bytes: []const u8, at: usize) u32 {
    return std.mem.readInt(u32, bytes[at..][0..4], .little);
}

/// Parse a Props object. Malformed or truncated input yields what was read
/// before the damage; nothing is trusted beyond the pod's own size.
pub fn parseProps(pod: []const u8) Props {
    var p = Props{};
    if (pod.len < 16 or rd(pod, 4) != type_object) return p;
    const end = @min(pod.len, 8 + @as(usize, rd(pod, 0)));
    var at: usize = 16;
    var guard: u32 = 0;
    while (at + 16 <= end and guard < 256) : (guard += 1) {
        const key = rd(pod, at);
        const vsize = rd(pod, at + 8);
        const vtype = rd(pod, at + 12);
        const body = at + 16;
        if (body + vsize > end) break;
        const value = pod[body .. body + vsize];
        switch (key) {
            prop_mute => if (vtype == type_bool and vsize >= 4) {
                p.mute = rd(value, 0) != 0;
            },
            prop_volume => if (vtype == type_float and vsize >= 4) {
                p.volume = @bitCast(rd(value, 0));
            },
            prop_soft_mute => if (vtype == type_bool and vsize >= 4 and rd(value, 0) != 0) {
                p.soft_not_unity = true;
            },
            prop_channel_volumes, prop_soft_volumes => if (vtype == type_array and vsize >= 8 and
                rd(value, 0) == 4 and rd(value, 4) == type_float)
            {
                const n = @min((vsize - 8) / 4, p.volumes_buf.len);
                for (0..n) |i| {
                    const v: f32 = @bitCast(rd(value, 8 + 4 * i));
                    if (key == prop_channel_volumes) {
                        p.volumes_buf[i] = v;
                    } else if (!(@abs(v - 1.0) <= 1e-3)) {
                        p.soft_not_unity = true;
                    }
                }
                if (key == prop_channel_volumes) {
                    p.volumes_len = n;
                    p.saw_volumes = true;
                }
            },
            else => {},
        }
        at = body + std.mem.alignForward(usize, vsize, 8);
    }
    return p;
}

fn hex(comptime s: []const u8) [s.len / 2]u8 {
    var out: [s.len / 2]u8 = undefined;
    _ = std.fmt.hexToBytes(&out, s) catch unreachable;
    return out;
}

const golden_format = hex("a00000000f0000000300040003000000010000000000000004000000030000000100000000000000020000000000000004000000030000000100000000000000010001000000000004000000030000001b010000000000000300010000000000040000000400000080bb0000000000000400010000000000040000000400000002000000000000000500010000000000100000000d00000004000000030000000300000004000000");
const golden_unity = hex("400000000f00000002000400020000000f00010000000000040000000200000000000000000000001000010000000000100000000d00000004000000060000000000803f0000803f");

test "pods match the C SPA builder byte for byte" {
    const t = std.testing;
    var mem: [256]u8 align(8) = undefined;
    var b = Builder{ .buf = &mem };
    const f = buildFormat(&b, 48000);
    const fb = @as([*]const u8, @ptrCast(f))[0 .. f.size + 8];
    try t.expectEqualSlices(u8, &golden_format, fb);
    var b2 = Builder{ .buf = &mem };
    const u = buildUnity(&b2);
    try t.expectEqualSlices(u8, &golden_unity, @as([*]const u8, @ptrCast(u))[0 .. u.size + 8]);
}

test "props: volumes, mute and soft volume" {
    const t = std.testing;
    const unity = parseProps(&golden_unity);
    try t.expect(!unity.soft_not_unity);
    try t.expect(!unity.saw_volumes);
    var mem: [256]u8 align(8) = undefined;
    var b = Builder{ .buf = &mem };
    const at = b.beginObject(object_props, param_props);
    b.propBool(prop_mute, true);
    b.propArray(prop_channel_volumes, type_float, &.{ @bitCast(@as(f32, 0.125)), @bitCast(@as(f32, 0.5)) });
    b.propArray(prop_soft_volumes, type_float, &.{ @bitCast(@as(f32, 0.3)), @bitCast(@as(f32, 1.0)) });
    const pod = b.endObject(at);
    const p = parseProps(@as([*]const u8, @ptrCast(pod))[0 .. pod.size + 8]);
    try t.expectEqual(@as(?bool, true), p.mute);
    try t.expectEqualSlices(f32, &.{ 0.125, 0.5 }, p.volumes());
    try t.expect(p.soft_not_unity);
}

test "props: truncated and hostile pods read nothing past their end" {
    const t = std.testing;
    var bytes = golden_unity;
    std.mem.writeInt(u32, bytes[0..4], 0xffff_ffff, .little); // claims 4 GiB
    _ = parseProps(&bytes);
    _ = parseProps(golden_unity[0..20]);
    _ = parseProps(&.{});
    var odd = golden_unity;
    std.mem.writeInt(u32, odd[24..28], 0xffff_fff0, .little); // a prop value larger than the pod
    try t.expect(!parseProps(&odd).soft_not_unity);
}
