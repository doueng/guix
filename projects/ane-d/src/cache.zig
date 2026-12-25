//! Evictable pre-packed H13 weight cache (.anep).
//!
//! Stores packed H13 fp16 weight payloads in $XDG_CACHE_HOME/ane-d/<hash>.anep
//! (ordinary Linux page cache, freely evicted by the kernel before zram or
//! earlyoom ever activate). Written atomically via temp file + rename(2) using
//! 4 packer threads, and mmap'd read-only for ~25 GB/s ping-pong slab fills.
//! Zero heap allocations.
const std = @import("std");
const linux = std.os.linux;
const assert = std.debug.assert;
const drm = @import("drm.zig");
const pack = @import("pack.zig");
const proto2 = @import("proto2.zig");
const template = @import("template.zig");

pub const file_magic: [8]u8 = "ANEP0001".*;
pub const format_version: u32 = 1;
pub const header_bytes: u64 = drm.page; // 16 KiB
pub const pack_threads = 4;

pub const Header = extern struct {
    magic: [8]u8,
    version: u32,
    n_mats: u32,
    layout_hash: [16]u8,
    total_bytes: u64,
    mat_offsets: [proto2.max_mats_per_model]u64,
};

comptime {
    assert(@sizeOf(Header) <= header_bytes);
}

pub const MappedCache = struct {
    bytes: []align(std.heap.page_size_min) const u8 = &.{},
    mat_offsets: [proto2.max_mats_per_model]u64 = @splat(0),
    n_mats: u32 = 0,
    valid: bool = false,

    pub fn close(c: *MappedCache) void {
        if (c.valid and c.bytes.len > 0) {
            _ = linux.munmap(c.bytes.ptr, c.bytes.len);
        }
        c.* = .{};
    }

    pub fn matWeights(c: *const MappedCache, idx: usize, len: usize) []const u8 {
        assert(c.valid and idx < c.n_mats);
        const off: usize = @intCast(c.mat_offsets[idx]);
        assert(off + len <= c.bytes.len);
        return c.bytes[off..][0..len];
    }
};

var tmp_seq: std.atomic.Value(u32) = .init(0);

/// Computes a 128-bit content/layout hash over the model key, source size, and
/// every matrix descriptor so stale or mismatched .anep files are never reused.
pub fn computeLayoutHash(key: *const [proto2.key_bytes]u8, file_len: u64, mats: []const proto2.Mat) [16]u8 {
    var h = std.crypto.hash.sha2.Sha256.init(.{});
    h.update(&file_magic);
    h.update(key);
    h.update(std.mem.asBytes(&file_len));
    const n: u32 = @intCast(mats.len);
    h.update(std.mem.asBytes(&n));
    for (mats) |m| {
        h.update(std.mem.asBytes(&m.offset));
        h.update(std.mem.asBytes(&m.row_bytes));
        h.update(&.{m.kind});
        h.update(std.mem.asBytes(&m.shape));
        h.update(std.mem.asBytes(&m.col0));
    }
    var digest: [32]u8 = undefined;
    h.final(&digest);
    return digest[0..16].*;
}

/// Resolves the cache directory into `out`, or null if caching is disabled.
pub fn resolveDir(override: ?[]const u8, out: []u8) ?[]const u8 {
    if (override) |dir| {
        if (dir.len == 0 or dir.len >= out.len) return null;
        @memcpy(out[0..dir.len], dir);
        return out[0..dir.len];
    }
    if (std.c.getenv("ANE_D_CACHE")) |v| {
        if (v[0] == '0') return null;
    }
    if (std.c.getenv("ANE_D_CACHE_DIR")) |p| {
        const s = std.mem.span(p);
        if (s.len == 0 or s.len >= out.len) return null;
        @memcpy(out[0..s.len], s);
        return out[0..s.len];
    }
    if (std.c.getenv("XDG_CACHE_HOME")) |p| {
        const s = std.mem.span(p);
        if (s.len > 0) return std.fmt.bufPrint(out, "{s}/ane-d", .{s}) catch null;
    }
    if (std.c.getenv("HOME")) |p| {
        const s = std.mem.span(p);
        if (s.len > 0) return std.fmt.bufPrint(out, "{s}/.cache/ane-d", .{s}) catch null;
    }
    return null;
}

pub fn ensureDir(dir: []const u8) bool {
    if (dir.len == 0 or dir.len >= 255) return false;
    var buf: [256]u8 = undefined;
    var i: usize = 1;
    while (i <= dir.len) : (i += 1) {
        if (i < dir.len and dir[i] != '/') continue;
        @memcpy(buf[0..i], dir[0..i]);
        buf[i] = 0;
        const rc = linux.mkdir(@ptrCast(&buf), 0o700);
        const e = linux.errno(rc);
        if (e != .SUCCESS and e != .EXIST) return false;
    }
    return true;
}

fn openExisting(path_z: [*:0]const u8, expected_hash: [16]u8, mats: []const proto2.Mat) ?MappedCache {
    const rc = linux.open(path_z, .{ .ACCMODE = .RDONLY, .CLOEXEC = true }, 0);
    if (linux.errno(rc) != .SUCCESS) return null;
    const fd: linux.fd_t = @intCast(rc);
    defer _ = linux.close(fd);
    const end = linux.lseek(fd, 0, linux.SEEK.END);
    if (linux.errno(end) != .SUCCESS or end < header_bytes) return null;
    const p = linux.mmap(null, end, .{ .READ = true }, .{ .TYPE = .PRIVATE }, fd, 0);
    if (linux.errno(p) != .SUCCESS) return null;
    const ptr: [*]align(std.heap.page_size_min) const u8 = @ptrFromInt(p);
    const bytes = ptr[0..end];

    const hdr: *const Header = @ptrCast(@alignCast(bytes.ptr));
    if (!std.mem.eql(u8, &hdr.magic, &file_magic) or
        hdr.version != format_version or
        hdr.n_mats != mats.len or
        hdr.total_bytes != end or
        !std.mem.eql(u8, &hdr.layout_hash, &expected_hash))
    {
        _ = linux.munmap(bytes.ptr, bytes.len);
        return null;
    }

    var out: MappedCache = .{ .bytes = bytes, .n_mats = hdr.n_mats, .valid = true };
    for (mats, 0..) |m, i| {
        const shape = std.enums.fromInt(template.Shape, m.shape) orelse {
            out.close();
            return null;
        };
        const t = template.get(shape);
        const off = hdr.mat_offsets[i];
        if (off < header_bytes or off % drm.page != 0 or off + t.weightBytes() > end) {
            out.close();
            return null;
        }
        out.mat_offsets[i] = off;
    }
    return out;
}

const BuildJob = struct {
    src_bytes: [*]const u8,
    mats: []const proto2.Mat,
    dst_bytes: [*]u8,
    offsets: *const [proto2.max_mats_per_model]u64,
    next: std.atomic.Value(u32) = .init(0),

    fn work(j: *BuildJob) void {
        while (true) {
            const i = j.next.fetchAdd(1, .monotonic);
            if (i >= j.mats.len) return;
            const mat = j.mats[i];
            const t = template.get(@enumFromInt(mat.shape));
            const src: pack.Source = .{
                .kind = @enumFromInt(mat.kind),
                .base = j.src_bytes + mat.offset,
                .row_bytes = mat.row_bytes,
                .col0 = mat.col0,
            };
            const w: [*]f16 = @ptrCast(@alignCast(j.dst_bytes + j.offsets[i]));
            const g = pack.Geometry.of(t.k, t.n);
            pack.packPlanes(g, src, w[0 .. @as(usize, t.k) * t.n], 0, g.groups);
        }
    }
};

/// Opens a validated .anep cache for `mats` or atomically packs and builds one
/// on 4 threads. Returns null (without failing the load) if caching is disabled
/// or the filesystem rejects the write.
pub fn openOrBuild(
    cache_dir: []const u8,
    key: *const [proto2.key_bytes]u8,
    src_bytes: []const u8,
    mats: []const proto2.Mat,
) ?MappedCache {
    if (cache_dir.len == 0 or mats.len == 0 or mats.len > proto2.max_mats_per_model) return null;
    const hash = computeLayoutHash(key, src_bytes.len, mats);
    var hex: [32]u8 = undefined;
    const alphabet = "0123456789abcdef";
    for (hash, 0..) |b, i| {
        hex[i * 2] = alphabet[b >> 4];
        hex[i * 2 + 1] = alphabet[b & 0x0f];
    }

    var final_buf: [320]u8 = undefined;
    const final_s = std.fmt.bufPrint(&final_buf, "{s}/{s}.anep\x00", .{ cache_dir, hex }) catch return null;
    const final_z: [*:0]const u8 = @ptrCast(final_s.ptr);

    if (openExisting(final_z, hash, mats)) |hit| return hit;

    if (!ensureDir(cache_dir)) return null;

    var offsets: [proto2.max_mats_per_model]u64 = @splat(0);
    var total: u64 = header_bytes;
    for (mats, 0..) |m, i| {
        const shape = std.enums.fromInt(template.Shape, m.shape) orelse return null;
        const t = template.get(shape);
        offsets[i] = total;
        total = std.mem.alignForward(u64, total + t.weightBytes(), drm.page);
    }

    var tmp_buf: [320]u8 = undefined;
    const seq = tmp_seq.fetchAdd(1, .monotonic);
    const tmp_s = std.fmt.bufPrint(&tmp_buf, "{s}/.tmp-{d}-{d}.anep\x00", .{ cache_dir, linux.getpid(), seq }) catch return null;
    const tmp_z: [*:0]const u8 = @ptrCast(tmp_s.ptr);

    const frc = linux.open(tmp_z, .{ .ACCMODE = .RDWR, .CREAT = true, .TRUNC = true, .CLOEXEC = true }, 0o600);
    if (linux.errno(frc) != .SUCCESS) return null;
    const fd: linux.fd_t = @intCast(frc);
    var keep_tmp = false;
    defer {
        _ = linux.close(fd);
        if (!keep_tmp) _ = linux.unlink(tmp_z);
    }

    if (linux.errno(linux.ftruncate(fd, @intCast(total))) != .SUCCESS) return null;
    const mp = linux.mmap(null, total, .{ .READ = true, .WRITE = true }, .{ .TYPE = .SHARED }, fd, 0);
    if (linux.errno(mp) != .SUCCESS) return null;
    const dst: [*]align(std.heap.page_size_min) u8 = @ptrFromInt(mp);
    defer _ = linux.munmap(dst, total);

    var job: BuildJob = .{
        .src_bytes = src_bytes.ptr,
        .mats = mats,
        .dst_bytes = dst,
        .offsets = &offsets,
    };
    var threads: [pack_threads - 1]?std.Thread = @splat(null);
    for (&threads) |*th| th.* = std.Thread.spawn(.{ .stack_size = 1024 * 1024 }, BuildJob.work, .{&job}) catch null;
    job.work();
    for (threads) |th| if (th) |t| t.join();

    // Commit header only after all weight pages are written.
    @memset(dst[0..header_bytes], 0);
    const hdr: *Header = @ptrCast(dst);
    hdr.version = format_version;
    hdr.n_mats = @intCast(mats.len);
    hdr.layout_hash = hash;
    hdr.total_bytes = total;
    hdr.mat_offsets = offsets;
    hdr.magic = file_magic;

    if (linux.errno(linux.rename(tmp_z, final_z)) != .SUCCESS) return null;
    keep_tmp = true;
    return openExisting(final_z, hash, mats);
}

test "anep cache builds, hits, and matches direct packPlanes bytes" {
    const gpa = std.testing.allocator;
    const t = template.get(.k1024_n1024);
    const n_elems = @as(usize, t.k) * t.n;
    const src_f16 = try gpa.alloc(f16, n_elems);
    defer gpa.free(src_f16);
    for (src_f16, 0..) |*v, i| v.* = @floatFromInt(@as(i32, @intCast(i % 17)) - 8);

    const direct = try gpa.alloc(f16, n_elems);
    defer gpa.free(direct);
    const g = pack.Geometry.of(t.k, t.n);
    pack.packPlanes(g, .{
        .kind = .f16,
        .base = @ptrCast(src_f16.ptr),
        .row_bytes = @as(u64, t.k) * 2,
        .col0 = 0,
    }, direct, 0, g.groups);

    var dir_buf: [128]u8 = undefined;
    const dir = try std.fmt.bufPrint(&dir_buf, "/tmp/ane-d-cache-test-{d}", .{linux.getpid()});
    var dir_z: [129]u8 = undefined;
    @memcpy(dir_z[0..dir.len], dir);
    dir_z[dir.len] = 0;

    var key: [proto2.key_bytes]u8 = @splat(0);
    @memcpy(key[0..4], "test");
    const mats = [_]proto2.Mat{.{
        .offset = 0,
        .row_bytes = @as(u64, t.k) * 2,
        .kind = @intFromEnum(pack.Kind.f16),
        .shape = @intFromEnum(template.Shape.k1024_n1024),
        .col0 = 0,
    }};

    // Miss -> builds .anep
    var c1 = openOrBuild(dir, &key, std.mem.sliceAsBytes(src_f16), &mats) orelse return error.CacheFailed;
    defer c1.close();
    try std.testing.expectEqualSlices(u8, std.mem.sliceAsBytes(direct), c1.matWeights(0, n_elems * 2));

    // Hit -> opens existing .anep with identical packed payload
    var c2 = openOrBuild(dir, &key, std.mem.sliceAsBytes(src_f16), &mats) orelse return error.CacheFailed;
    defer c2.close();
    try std.testing.expectEqualSlices(u8, std.mem.sliceAsBytes(direct), c2.matWeights(0, n_elems * 2));

    // Clean up test file & dir
    const hash = computeLayoutHash(&key, n_elems * 2, &mats);
    var hex: [32]u8 = undefined;
    const alphabet = "0123456789abcdef";
    for (hash, 0..) |b, i| {
        hex[i * 2] = alphabet[b >> 4];
        hex[i * 2 + 1] = alphabet[b & 0x0f];
    }
    var file_buf: [200]u8 = undefined;
    const file_s = try std.fmt.bufPrint(&file_buf, "{s}/{s}.anep\x00", .{ dir, hex });
    _ = linux.unlink(@ptrCast(file_s.ptr));
    _ = linux.rmdir(@ptrCast(&dir_z));
}
