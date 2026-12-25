//! Upstream ABI 2 is the M2 driver, which reuses command numbers 4-7 for other calls.
const std = @import("std");
const linux = std.os.linux;
const assert = std.debug.assert;

pub const tile_count = 32;
pub const fifo_nid = 0x40;
pub const abi_major = 1;
pub const page = 16 * 1024;
pub const max_batch = 64;

pub const Error = error{ NoDevice, WrongDriver, Unsupported, Ioctl, Mmap };

/// _IOWR('d', nr, T) on arm64; the driver's own calls start at DRM_COMMAND_BASE (0x40).
fn iowr(nr: u8, comptime T: type) u32 {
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

const PrimeHandle = extern struct { handle: u32 = 0, flags: u32 = 0, fd: i32 = -1 };

const SubmitBatch = extern struct { submits_ptr: u64, count: u32, flags: u32 = 0 };

comptime {
    assert(@sizeOf(Version) == 64);
    assert(@sizeOf(BoInit) == 24);
    assert(@sizeOf(Submit) == 152);
    assert(@sizeOf(PrimeHandle) == 12);
    assert(@sizeOf(SubmitBatch) == 16);
}

const ioctl_version = iowr(0x00, Version);
const ioctl_prime_handle_to_fd = iowr(0x2d, PrimeHandle);
const ioctl_prime_fd_to_handle = iowr(0x2e, PrimeHandle);
const ioctl_bo_init = iowr(0x40 + 1, BoInit);
const ioctl_bo_free = iowr(0x40 + 2, BoFree);
const ioctl_submit = iowr(0x40 + 3, Submit);
const ioctl_submit_batch = iowr(0x40 + 0x0c, SubmitBatch);

/// DRM_CLOEXEC | DRM_RDWR, the only flags PRIME_HANDLE_TO_FD accepts.
const prime_flags: u32 = @bitCast(linux.O{ .ACCMODE = .RDWR, .CLOEXEC = true });

pub const Bo = struct {
    handle: u32 = 0,
    size: u64 = 0,
    offset: u64 = 0,
};

pub const Device = struct {
    fd: linux.fd_t,
    abi_minor: i32 = 0,
    dmabuf_io: bool = false,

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
        var d: Device = .{ .fd = fd, .abi_minor = @intCast(v.minor) };
        d.dmabuf_io = d.probeDmabufIo();
        return d;
    }

    pub fn hasAbi11(d: Device) bool {
        return d.abi_minor >= 1;
    }

    /// Tries it on a scratch BO, because the ABI minor does not tell: upstream
    /// 1.1 drivers up to at least v0.5.15 export dma-bufs without an mmap op
    /// (our package patches it in), and a client handed such an fd can only
    /// fail.
    fn probeDmabufIo(d: Device) bool {
        if (!d.hasAbi11()) return false;
        var bo = d.boInit(page) catch return false;
        defer d.boFree(&bo);
        const fd = d.boExportDmabuf(bo.handle) catch return false;
        defer _ = linux.close(fd);
        const rc = linux.mmap(null, page, .{ .READ = true, .WRITE = true }, .{ .TYPE = .SHARED }, fd, 0);
        if (linux.errno(rc) != .SUCCESS) return false;
        _ = linux.munmap(@ptrFromInt(rc), page);
        return true;
    }

    pub fn close(d: Device) void {
        _ = linux.close(d.fd);
    }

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

    /// Maps a dma-buf into the engine's address space (ABI 1.1). A dma-buf this
    /// device file already knows comes back under its existing handle, so the
    /// caller must count uses before it frees one.
    ///
    /// The driver refuses a buffer that is not one run of engine addresses,
    /// and the kernel merges scattered pages into runs of 64 KiB at most.
    pub fn boImportDmabuf(d: Device, fd: linux.fd_t) Error!Bo {
        if (!d.hasAbi11()) return error.Unsupported;
        // PRIME reports no size; a dma-buf's is where SEEK_END lands. Asked
        // first, so that a failure leaves no handle that may be shared to free.
        const size = linux.lseek(fd, 0, linux.SEEK.END);
        if (linux.errno(size) != .SUCCESS) return error.Ioctl;
        var a: PrimeHandle = .{ .fd = fd };
        if (linux.errno(linux.ioctl(d.fd, ioctl_prime_fd_to_handle, @intFromPtr(&a))) != .SUCCESS) return error.Ioctl;
        return .{ .handle = a.handle, .size = size };
    }

    pub fn boExportDmabuf(d: Device, handle: u32) Error!linux.fd_t {
        if (!d.hasAbi11()) return error.Unsupported;
        var a: PrimeHandle = .{ .handle = handle, .flags = prime_flags };
        if (linux.errno(linux.ioctl(d.fd, ioctl_prime_handle_to_fd, @intFromPtr(&a))) != .SUCCESS) return error.Ioctl;
        return a.fd;
    }

    pub fn map(d: Device, bo: Bo) Error![]align(page) u8 {
        const rc = linux.mmap(null, bo.size, .{ .READ = true, .WRITE = true }, .{ .TYPE = .SHARED }, d.fd, @intCast(bo.offset));
        if (linux.errno(rc) != .SUCCESS) return error.Mmap;
        const p: [*]align(page) u8 = @ptrFromInt(rc);
        return p[0..bo.size];
    }

    pub fn submit(d: Device, s: *const Submit) Error!void {
        while (true) {
            switch (linux.errno(linux.ioctl(d.fd, ioctl_submit, @intFromPtr(s)))) {
                .SUCCESS => return,
                .INTR => continue,
                else => return error.Ioctl,
            }
        }
    }

    /// Runs 1..max_batch programs in order in one call (ABI 1.1). The driver
    /// stops at the first failure without saying which, and earlier programs
    /// may have overwritten the inputs of a rerun, so an error is never retried.
    pub fn submitBatch(d: Device, submits: []const Submit) Error!void {
        if (!d.hasAbi11()) return error.Unsupported;
        assert(submits.len >= 1 and submits.len <= max_batch);
        var b: SubmitBatch = .{ .submits_ptr = @intFromPtr(submits.ptr), .count = @intCast(submits.len) };
        if (linux.errno(linux.ioctl(d.fd, ioctl_submit_batch, @intFromPtr(&b))) != .SUCCESS) return error.Ioctl;
    }
};

pub fn unmap(m: []align(page) u8) void {
    _ = linux.munmap(m.ptr, m.len);
}

test "ioctl numbers match the driver's uapi header" {
    try std.testing.expectEqual(@as(u32, 0xc0186441), ioctl_bo_init);
    try std.testing.expectEqual(@as(u32, 0xc0086442), ioctl_bo_free);
    try std.testing.expectEqual(@as(u32, 0xc0986443), ioctl_submit);
    try std.testing.expectEqual(@as(u32, 0xc0406400), ioctl_version);
    try std.testing.expectEqual(@as(u32, 0xc00c642d), ioctl_prime_handle_to_fd);
    try std.testing.expectEqual(@as(u32, 0xc00c642e), ioctl_prime_fd_to_handle);
    try std.testing.expectEqual(@as(u32, 0xc010644c), ioctl_submit_batch);
    try std.testing.expectEqual(@as(u32, 0x80002), prime_flags);
}
