//! The M1 ANE's DRM accel interface (omarchy-ane's `ane` module, ABI 1):
//! buffer objects and the synchronous SUBMIT, over raw ioctls. A buffer
//! object (BO) is shmem the driver pins and maps into the engine's 32-bit
//! address space; the CPU maps the same pages through the device fd, so
//! inputs and outputs cross unified memory without a copy.
const std = @import("std");
const linux = std.os.linux;
const assert = std.debug.assert;

pub const tile_count = 32;
/// The engine queue that runs submitted programs (ane_accel.h).
pub const fifo_nid = 0x40;
/// SUBMIT guarantees terminal completion and CPU-visible outputs.
pub const abi_major = 1;
/// BOs are 16 KiB pages (the M1's page size under Asahi).
pub const page = 16 * 1024;

pub const Error = error{ NoDevice, WrongDriver, Ioctl, Mmap };

fn iowr(nr: u8, comptime T: type) u32 {
    // _IOWR('d', DRM_COMMAND_BASE + nr, T) on arm64.
    return (3 << 30) | (@as(u32, @sizeOf(T)) << 16) | (@as(u32, 'd') << 8) | nr;
}

const Version = extern struct {
    major: c_int,
    minor: c_int,
    patch: c_int,
    name_len: usize,
    name: ?[*]u8,
    date_len: usize,
    date: ?[*]u8,
    desc_len: usize,
    desc: ?[*]u8,
};

const BoInit = extern struct { handle: u32 = 0, pad: u32 = 0, size: u64, offset: u64 = 0 };
const BoFree = extern struct { handle: u32, pad: u32 = 0 };

pub const Submit = extern struct {
    tsk_size: u64,
    td_count: u32,
    td_size: u32,
    handles: [tile_count]u32,
    btsp_handle: u32,
    pad: u32 = 0,
};

comptime {
    assert(@sizeOf(Version) == 64);
    assert(@sizeOf(BoInit) == 24);
    assert(@sizeOf(Submit) == 152);
}

const ioctl_version: u32 = (3 << 30) | (@as(u32, @sizeOf(Version)) << 16) | (@as(u32, 'd') << 8) | 0x00;
const ioctl_bo_init = iowr(0x40 + 1, BoInit);
const ioctl_bo_free = iowr(0x40 + 2, BoFree);
const ioctl_submit = iowr(0x40 + 3, Submit);

pub const Bo = struct {
    handle: u32 = 0,
    size: u64 = 0,
    /// The fake offset that maps this BO through the device fd.
    offset: u64 = 0,
};

pub const Device = struct {
    fd: linux.fd_t,

    /// Opens /dev/accel/accel0 (or `path`) and checks it is the M1 `ane`
    /// driver at ABI 1.
    pub fn open(path: [*:0]const u8) Error!Device {
        const rc = linux.open(path, .{ .ACCMODE = .RDWR, .CLOEXEC = true }, 0);
        if (linux.errno(rc) != .SUCCESS) return error.NoDevice;
        const fd: linux.fd_t = @intCast(rc);
        errdefer _ = linux.close(fd);
        var name: [16]u8 = undefined;
        var v: Version = .{ .major = 0, .minor = 0, .patch = 0, .name_len = name.len, .name = &name, .date_len = 0, .date = null, .desc_len = 0, .desc = null };
        if (linux.errno(linux.ioctl(fd, ioctl_version, @intFromPtr(&v))) != .SUCCESS) return error.WrongDriver;
        if (v.major != abi_major) return error.WrongDriver;
        if (!std.mem.eql(u8, name[0..@min(v.name_len, name.len)], "ane")) return error.WrongDriver;
        return .{ .fd = fd };
    }

    pub fn close(d: Device) void {
        _ = linux.close(d.fd);
    }

    /// A zeroed BO of at least `size` bytes, mapped into the engine.
    pub fn boInit(d: Device, size: u64) Error!Bo {
        assert(size > 0);
        const rounded = std.mem.alignForward(u64, size, page);
        var a: BoInit = .{ .size = rounded };
        if (linux.errno(linux.ioctl(d.fd, ioctl_bo_init, @intFromPtr(&a))) != .SUCCESS) return error.Ioctl;
        return .{ .handle = a.handle, .size = rounded, .offset = a.offset };
    }

    pub fn boFree(d: Device, bo: *Bo) void {
        if (bo.handle == 0) return;
        var a: BoFree = .{ .handle = bo.handle };
        _ = linux.ioctl(d.fd, ioctl_bo_free, @intFromPtr(&a));
        bo.* = .{};
    }

    pub fn map(d: Device, bo: Bo) Error![]align(page) u8 {
        const rc = linux.mmap(null, bo.size, .{ .READ = true, .WRITE = true }, .{ .TYPE = .SHARED }, d.fd, @intCast(bo.offset));
        if (linux.errno(rc) != .SUCCESS) return error.Mmap;
        const p: [*]align(page) u8 = @ptrFromInt(rc);
        return p[0..bo.size];
    }

    /// Runs one program to completion; the outputs are CPU-visible on return.
    pub fn submit(d: Device, s: *const Submit) Error!void {
        while (true) {
            switch (linux.errno(linux.ioctl(d.fd, ioctl_submit, @intFromPtr(s)))) {
                .SUCCESS => return,
                .INTR => continue,
                else => return error.Ioctl,
            }
        }
    }
};

pub fn unmap(m: []align(page) u8) void {
    _ = linux.munmap(m.ptr, m.len);
}

test "ioctl numbers match the driver's uapi header" {
    // DRM_IOWR(DRM_COMMAND_BASE + n, ...) as the C macros compute them.
    try std.testing.expectEqual(@as(u32, 0xc0186441), ioctl_bo_init);
    try std.testing.expectEqual(@as(u32, 0xc0086442), ioctl_bo_free);
    try std.testing.expectEqual(@as(u32, 0xc0986443), ioctl_submit);
    try std.testing.expectEqual(@as(u32, 0xc0406400), ioctl_version);
}
