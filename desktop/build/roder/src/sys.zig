//! Linux input plumbing: raw syscalls, evdev and uinput ioctls, input_event.
const std = @import("std");
const linux = std.os.linux;

pub const Error = error{Sys};

pub var last_errno: linux.E = .SUCCESS;

pub fn check(rc: usize) Error!usize {
    const e = linux.errno(rc);
    if (e != .SUCCESS) {
        last_errno = e;
        return error.Sys;
    }
    return rc;
}

pub fn fd(rc: usize) Error!i32 {
    return @intCast(try check(rc));
}

pub const EV_SYN = 0;
pub const EV_KEY = 1;
pub const EV_REL = 2;
pub const SYN_REPORT = 0;
pub const SYN_DROPPED = 3;
pub const BTN_LEFT = 0x110;
pub const BTN_RIGHT = 0x111;
pub const BTN_MIDDLE = 0x112;
pub const BTN_TOUCH = 0x14a;
pub const REL_X = 0;
pub const REL_Y = 1;
pub const REL_WHEEL = 8;
pub const BUS_VIRTUAL = 0x06;

/// struct input_event on 64-bit Linux.
pub const InputEvent = extern struct {
    sec: i64 = 0,
    usec: i64 = 0,
    type: u16,
    code: u16,
    value: i32,

    pub fn ms(ev: InputEvent) u64 {
        return @as(u64, @intCast(ev.sec)) * 1000 + @as(u64, @intCast(ev.usec)) / 1000;
    }
    pub fn us(ev: InputEvent) u64 {
        return @as(u64, @intCast(ev.sec)) * 1_000_000 + @as(u64, @intCast(ev.usec));
    }
};
comptime {
    std.debug.assert(@sizeOf(InputEvent) == 24);
}

fn ioc(dir: u32, kind: u8, nr: u8, size: u32) u32 {
    return (dir << 30) | (size << 16) | (@as(u32, kind) << 8) | nr;
}
const W = 1;
const R = 2;

pub const EVIOCGRAB = ioc(W, 'E', 0x90, 4);
pub const EVIOCSCLOCKID = ioc(W, 'E', 0xa0, 4);
pub fn EVIOCGKEY(len: u32) u32 {
    return ioc(R, 'E', 0x18, len);
}
pub fn EVIOCGNAME(len: u32) u32 {
    return ioc(R, 'E', 0x06, len);
}
pub fn EVIOCGBIT(ev: u8, len: u32) u32 {
    return ioc(R, 'E', 0x20 + ev, len);
}
pub const UI_SET_EVBIT = ioc(W, 'U', 100, 4);
pub const UI_SET_KEYBIT = ioc(W, 'U', 101, 4);
pub const UI_SET_RELBIT = ioc(W, 'U', 102, 4);
pub const UI_DEV_CREATE = ioc(0, 'U', 1, 0);
pub const UI_DEV_DESTROY = ioc(0, 'U', 2, 0);

pub const InputId = extern struct { bustype: u16, vendor: u16, product: u16, version: u16 };
pub const UinputSetup = extern struct { id: InputId, name: [80]u8, ff_effects_max: u32 = 0 };
pub const UI_DEV_SETUP = ioc(W, 'U', 3, @sizeOf(UinputSetup));
pub const EVIOCGID = ioc(R, 'E', 0x02, @sizeOf(InputId));

pub fn ioctl(f: i32, req: u32, arg: usize) Error!void {
    _ = try check(linux.ioctl(f, req, arg));
}

/// Stamp F's events with CLOCK_MONOTONIC, the engine's clock. evdev reads the
/// clock id through a pointer: passed as a value it fails with EFAULT.
pub fn setClockMonotonic(f: i32) Error!void {
    var clk: c_int = @backingInt(linux.CLOCK.MONOTONIC);
    try ioctl(f, EVIOCSCLOCKID, @intFromPtr(&clk));
}

pub fn open(path: []const u8, write: bool) Error!i32 {
    return openFlags(path, .{ .ACCMODE = if (write) .WRONLY else .RDONLY, .NONBLOCK = true, .CLOEXEC = true });
}

/// Open without O_NONBLOCK so io_uring IORING_OP_READ arms kernel poll instead
/// of completing immediately with -EAGAIN.
pub fn openBlocking(path: []const u8, write: bool) Error!i32 {
    return openFlags(path, .{ .ACCMODE = if (write) .WRONLY else .RDONLY, .CLOEXEC = true });
}

fn openFlags(path: []const u8, flags: linux.O) Error!i32 {
    var buf: [256]u8 = undefined;
    if (path.len >= buf.len) return error.Sys;
    @memcpy(buf[0..path.len], path);
    buf[path.len] = 0;
    return fd(linux.open(@ptrCast(&buf), flags, 0));
}

pub fn close(f: i32) void {
    _ = linux.close(f);
}

pub fn nowUs() u64 {
    var ts: linux.timespec = undefined;
    _ = linux.clock_gettime(.MONOTONIC, &ts);
    return @as(u64, @intCast(ts.sec)) * 1_000_000 + @as(u64, @intCast(ts.nsec)) / 1000;
}

pub fn nowMs() u64 {
    return nowUs() / 1000;
}

pub fn nowNs() u64 {
    var ts: linux.timespec = undefined;
    _ = linux.clock_gettime(.MONOTONIC, &ts);
    return @as(u64, @intCast(ts.sec)) * std.time.ns_per_s + @as(u64, @intCast(ts.nsec));
}

/// Sleep NS nanoseconds (std.Thread.sleep wants an Io since Zig 0.16).
pub fn sleepNs(ns: u64) void {
    var ts: linux.timespec = .{ .sec = @intCast(ns / std.time.ns_per_s), .nsec = @intCast(ns % std.time.ns_per_s) };
    while (linux.errno(linux.nanosleep(&ts, &ts)) == .INTR) {}
}

/// The environment main was started with: Zig 0.17 hands it to main.
pub var environ: std.process.Environ = .empty;

pub fn getenv(key: []const u8) ?[:0]const u8 {
    return environ.getPosix(key);
}

/// An Io for std's buffered stdout writer: blocking, single threaded.
pub fn io() std.Io {
    return std.Io.Threaded.global_single_threaded.io();
}

/// Read F into BUF until BUF is full or F ends; the count read.
pub fn readAll(f: i32, buf: []u8) Error!usize {
    var n: usize = 0;
    while (n < buf.len) {
        const rc = try check(linux.read(f, buf[n..].ptr, buf.len - n));
        if (rc == 0) break;
        n += rc;
    }
    return n;
}

/// Read up to BUF.len events; 0 when none are waiting.
pub fn readEvents(f: i32, buf: []InputEvent) Error!usize {
    const rc = linux.read(f, @ptrCast(buf.ptr), buf.len * @sizeOf(InputEvent));
    const e = linux.errno(rc);
    if (e == .AGAIN) return 0;
    _ = try check(rc);
    return rc / @sizeOf(InputEvent);
}

pub fn writeAll(f: i32, bytes: []const u8) Error!void {
    var off: usize = 0;
    while (off < bytes.len) {
        const rc = linux.write(f, bytes.ptr + off, bytes.len - off);
        if (linux.errno(rc) == .AGAIN) continue;
        off += try check(rc);
    }
}

/// A uinput device: keyboard keys from KEYS, plus pointer buttons and motion when POINTER.
pub fn createUinput(name: []const u8, id: InputId, keys: []const u16, pointer: bool) Error!i32 {
    const f = try open("/dev/uinput", true);
    errdefer close(f);
    try ioctl(f, UI_SET_EVBIT, EV_SYN);
    try ioctl(f, UI_SET_EVBIT, EV_KEY);
    for (keys) |k| try ioctl(f, UI_SET_KEYBIT, k);
    if (pointer) {
        try ioctl(f, UI_SET_EVBIT, EV_REL);
        for ([_]u16{ BTN_LEFT, BTN_RIGHT, BTN_MIDDLE }) |b| try ioctl(f, UI_SET_KEYBIT, b);
        for ([_]u16{ REL_X, REL_Y, REL_WHEEL }) |r| try ioctl(f, UI_SET_RELBIT, r);
    }
    var setup: UinputSetup = .{ .id = id, .name = @splat(0) };
    @memcpy(setup.name[0..@min(name.len, 79)], name[0..@min(name.len, 79)]);
    try ioctl(f, UI_DEV_SETUP, @intFromPtr(&setup));
    try ioctl(f, UI_DEV_CREATE, 0);
    return f;
}

/// The keyboard codes a virtual keyboard declares: every key below 768 except
/// the mouse, joystick and gamepad button ranges, so libinput sees a keyboard.
pub fn keyboardCodes(out: *[768]u16) []const u16 {
    var n: usize = 0;
    for (1..768) |c| {
        if (c >= 0x100 and c < 0x160) continue;
        if (c >= 0x2c0 and c < 0x2e8) continue;
        out[n] = @intCast(c);
        n += 1;
    }
    return out[0..n];
}

pub fn deviceName(f: i32, buf: []u8) []const u8 {
    const rc = linux.ioctl(f, EVIOCGNAME(@intCast(buf.len)), @intFromPtr(buf.ptr));
    if (linux.errno(rc) != .SUCCESS) return "";
    const n = std.mem.indexOfScalar(u8, buf[0..@min(rc, buf.len)], 0) orelse @min(rc, buf.len);
    return buf[0..n];
}

pub fn keysDown(f: i32, bits: *[96]u8) Error!void {
    try ioctl(f, EVIOCGKEY(bits.len), @intFromPtr(bits));
}

pub fn anyDown(bits: *const [96]u8) bool {
    for (bits) |b| if (b != 0) return true;
    return false;
}
