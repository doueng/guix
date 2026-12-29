const std = @import("std");
const limits = @import("limits");
const ring_mod = @import("../ring.zig");

pub const BackendMode = enum {
    auto,
    headless,
    sim,
};

pub const EventKind = @import("codecs_malm").EventKind;

pub const Event = struct {
    kind: EventKind = .window_map,
    aux: u8 = 0,
    id: u64 = 0,
    a: u32 = 0,
    b: u32 = 0,
    text_buf: [512]u8 = @splat(0),
    text_len: usize = 0,
    extra_buf: [256]u8 = @splat(0),
    extra_len: usize = 0,

    pub fn setText(self: *Event, s: []const u8) void {
        const n = @min(s.len, self.text_buf.len);
        @memcpy(self.text_buf[0..n], s[0..n]);
        self.text_len = n;
    }

    pub fn setExtra(self: *Event, s: []const u8) void {
        const n = @min(s.len, self.extra_buf.len);
        @memcpy(self.extra_buf[0..n], s[0..n]);
        self.extra_len = n;
    }

    pub fn textSlice(self: *const Event) []const u8 {
        return self.text_buf[0..self.text_len];
    }

    pub fn extraSlice(self: *const Event) []const u8 {
        return self.extra_buf[0..self.extra_len];
    }
};

pub const ipc_payload_slots: usize = 8;
pub const ipc_payload_cap: usize = 65536;

pub const IpcPayloadSlot = struct {
    used: bool = false,
    len: usize = 0,
    buf: [ipc_payload_cap]u8 = undefined,
};

pub const EventQueue = struct {
    ring: ring_mod.Ring(Event, limits.event_queue_initial, limits.event_queue_max) = .{},
    dropped: u64 = 0,

    pub fn push(self: *EventQueue, ev: Event) void {
        if (!self.ring.push(ev, std.heap.c_allocator)) {
            self.dropped += 1;
            if (self.dropped == 1) std.debug.print("segel: event queue full at {d}; dropping events\n", .{limits.event_queue_max});
        }
    }

    pub fn pop(self: *EventQueue) ?Event {
        return self.ring.pop();
    }

    pub fn len(self: *const EventQueue) usize {
        return self.ring.count;
    }
};

pub const OutputInfo = struct {
    name: []const u8 = "",
    enabled: bool = true,
    internal: bool = false,
    primary: bool = false,
    w: i32 = 0,
    h: i32 = 0,
    scale: f32 = limits.m1_scale,

    pub fn logical(self: OutputInfo) [2]i32 {
        return .{
            @intFromFloat(@round(@as(f32, @floatFromInt(self.w)) / self.scale)),
            @intFromFloat(@round(@as(f32, @floatFromInt(self.h)) / self.scale)),
        };
    }
};

pub const CursorInfo = struct {
    enabled: bool = false,
    visible: bool = false,
    hw: bool = false,
    has_tex: bool = false,
    w: i32 = 0,
    h: i32 = 0,
    x: f64 = 0,
    y: f64 = 0,
};

pub const CursorDetail = struct {
    compositor_hidden: bool = false,
    client_hidden: bool = false,
    mode: []const u8 = "shape",
    shape: u32 = 1,
    surface_id: u32 = 0,
    reveal_dist: f64 = 0,
    ptr_win: u64 = 0,
    drawn: bool = false,
    drawn_x: i32 = 0,
    drawn_y: i32 = 0,
    drawn_w: i32 = 0,
    drawn_h: i32 = 0,
};

pub const GestureKind = enum { swipe, pinch, hold };
pub const GesturePhase = enum { begin, update, end, cancel };

pub const PopupState = struct { mapped: u32, grab: bool };
