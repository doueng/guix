//! The resident model: one program per weight matrix, the client's I/O
//! buffers and the shared scratch tile, all buffer objects in fixed
//! tables (no allocation; the kernel owns the pages). Loading packs every
//! matrix from the mapped file on `pack_threads` threads; unloading frees
//! every BO, so an idle ane-d pins nothing.
const std = @import("std");
const linux = std.os.linux;
const assert = std.debug.assert;
const drm = @import("drm.zig");
const pack = @import("pack.zig");
const proto = @import("proto.zig");
const template = @import("template.zig");

pub const pack_threads = 4;

const Program = struct {
    code: drm.Bo = .{},
    btsp: drm.Bo = .{},
    shape: template.Shape = .k1024_n1024,
};

dev: drm.Device,
loaded: bool = false,
key: [proto.key_bytes]u8 = @splat(0),
n_mats: u32 = 0,
programs: [proto.max_mats]Program = @splat(.{}),
n_bufs: u32 = 0,
bufs: [proto.max_bufs]drm.Bo = @splat(.{}),
scratch: drm.Bo = .{},
resident_bytes: u64 = 0,

/// Mappings of the code BOs while a load packs them.
maps: [proto.max_mats][]align(drm.page) u8 = undefined,

const Model = @This();

pub fn init(dev: drm.Device) Model {
    return .{ .dev = dev };
}

pub fn unload(m: *Model) void {
    for (m.programs[0..m.n_mats]) |*p| {
        m.dev.boFree(&p.code);
        m.dev.boFree(&p.btsp);
    }
    for (m.bufs[0..m.n_bufs]) |*b| m.dev.boFree(b);
    m.dev.boFree(&m.scratch);
    m.loaded = false;
    m.n_mats = 0;
    m.n_bufs = 0;
    m.resident_bytes = 0;
    m.key = @splat(0);
}

const File = struct {
    bytes: []align(drm.page) const u8,

    fn open(path: [*:0]const u8) ?File {
        const rc = linux.open(path, .{ .ACCMODE = .RDONLY, .CLOEXEC = true }, 0);
        if (linux.errno(rc) != .SUCCESS) return null;
        const fd: linux.fd_t = @intCast(rc);
        defer _ = linux.close(fd);
        const end = linux.lseek(fd, 0, linux.SEEK.END);
        if (linux.errno(end) != .SUCCESS or end == 0) return null;
        const p = linux.mmap(null, end, .{ .READ = true }, .{ .TYPE = .PRIVATE }, fd, 0);
        if (linux.errno(p) != .SUCCESS) return null;
        const ptr: [*]align(drm.page) const u8 = @ptrFromInt(p);
        return .{ .bytes = ptr[0..end] };
    }

    fn close(f: File) void {
        _ = linux.munmap(f.bytes.ptr, f.bytes.len);
    }
};

fn validMat(mat: proto.Mat, file_len: u64) bool {
    const shape = std.enums.fromInt(template.Shape, mat.shape) orelse return false;
    const kind = std.enums.fromInt(pack.Kind, mat.kind) orelse return false;
    const t = template.get(shape);
    if (kind == .q8_0 and (mat.col0 % pack.q8_block != 0 or mat.row_bytes % 34 != 0)) return false;
    const src: pack.Source = .{ .kind = kind, .base = undefined, .row_bytes = mat.row_bytes, .col0 = mat.col0 };
    const span = src.span(t.n, t.k);
    return mat.offset <= file_len and span <= file_len - mat.offset;
}

const PackJob = struct {
    m: *Model,
    req: *const proto.Load,
    file: File,
    next: std.atomic.Value(u32) = .init(0),

    fn work(j: *PackJob) void {
        while (true) {
            const i = j.next.fetchAdd(1, .monotonic);
            if (i >= j.req.n_mats) return;
            const mat = j.req.mats[i];
            const t = template.get(@enumFromInt(mat.shape));
            const src: pack.Source = .{
                .kind = @enumFromInt(mat.kind),
                .base = j.file.bytes.ptr + mat.offset,
                .row_bytes = mat.row_bytes,
                .col0 = mat.col0,
            };
            const code = j.m.maps[i];
            @memcpy(code[0..t.stream.len], t.stream);
            const w: [*]f16 = @ptrCast(@alignCast(code.ptr + t.stream.len));
            const g = pack.Geometry.of(t.k, t.n);
            pack.packPlanes(g, src, w[0 .. @as(usize, t.k) * t.n], 0, g.groups);
        }
    }
};

/// Loads the request's matrices and buffers, replacing what is resident.
/// A resident model with the same key is kept as it is.
pub fn load(m: *Model, req: *const proto.Load) proto.Status {
    if (req.n_mats == 0 or req.n_mats > proto.max_mats or req.n_bufs > proto.max_bufs) return .bad_request;
    const path_len = std.mem.indexOfScalar(u8, &req.path, 0) orelse return .bad_request;
    if (path_len == 0) return .bad_request;
    if (m.loaded and std.mem.eql(u8, &m.key, &req.key)) return .ok;

    const file = File.open(@ptrCast(&req.path)) orelse return .file;
    defer file.close();
    for (req.mats[0..req.n_mats]) |mat| if (!validMat(mat, file.bytes.len)) return .bad_request;
    for (req.buf_bytes[0..req.n_bufs]) |b| if (b == 0 or b > 1 << 30) return .bad_request;

    m.unload();
    return m.loadInto(req, file) catch |e| {
        m.unload();
        return switch (e) {
            error.Ioctl, error.Mmap => .no_memory,
            else => .device,
        };
    };
}

fn loadInto(m: *Model, req: *const proto.Load, file: File) !proto.Status {
    m.scratch = try m.dev.boInit(template.max_scratch);
    m.resident_bytes = m.scratch.size;
    var btsp: [drm.page]u8 = undefined;
    for (req.mats[0..req.n_mats], 0..) |mat, i| {
        const t = template.get(@enumFromInt(mat.shape));
        const p = &m.programs[i];
        p.shape = @enumFromInt(mat.shape);
        m.n_mats = @intCast(i + 1);
        p.code = try m.dev.boInit(t.codeBytes());
        p.btsp = try m.dev.boInit(t.td_size);
        m.resident_bytes += p.code.size + p.btsp.size;
        m.maps[i] = try m.dev.map(p.code);
        const b = try m.dev.map(p.btsp);
        defer drm.unmap(b);
        template.writeBootstrap(t, &btsp);
        @memcpy(b[0..t.td_size], btsp[0..t.td_size]);
    }
    defer for (m.maps[0..m.n_mats]) |map| drm.unmap(map);

    var job: PackJob = .{ .m = m, .req = req, .file = file };
    var threads: [pack_threads - 1]?std.Thread = @splat(null);
    for (&threads) |*t| t.* = std.Thread.spawn(.{ .stack_size = 1024 * 1024 }, PackJob.work, .{&job}) catch null;
    job.work();
    for (threads) |t| if (t) |th| th.join();

    for (req.buf_bytes[0..req.n_bufs], 0..) |bytes, i| {
        m.bufs[i] = try m.dev.boInit(bytes);
        m.n_bufs = @intCast(i + 1);
        m.resident_bytes += m.bufs[i].size;
    }
    m.key = req.key;
    m.loaded = true;
    return .ok;
}

pub fn fill(m: *const Model, r: *proto.Reply) void {
    r.n_mats = m.n_mats;
    r.n_bufs = m.n_bufs;
    r.resident_bytes = m.resident_bytes;
    for (m.bufs[0..m.n_bufs], 0..) |b, i| r.bufs[i] = .{ .offset = b.offset, .bytes = b.size };
}

/// Runs each step in order on the engine.
pub fn run(m: *Model, req: *const proto.Run) proto.Status {
    if (!m.loaded) return .no_model;
    if (req.n_steps > proto.max_steps) return .bad_request;
    for (req.steps[0..req.n_steps]) |s| {
        if (s.mat >= m.n_mats or s.in >= m.n_bufs or s.out >= m.n_bufs or s.in == s.out) return .bad_request;
        const t = template.get(m.programs[s.mat].shape);
        if (m.bufs[s.in].size < t.inBytes() or m.bufs[s.out].size < t.outBytes()) return .bad_request;
    }
    for (req.steps[0..req.n_steps]) |s| {
        const p = &m.programs[s.mat];
        const t = template.get(p.shape);
        var sub: drm.Submit = .{
            .tsk_size = t.tsk_size,
            .td_count = t.td_count,
            .td_size = t.td_size,
            .handles = @splat(0),
            .btsp_handle = p.btsp.handle,
        };
        sub.handles[template.ch_code] = p.code.handle;
        sub.handles[template.ch_scratch] = m.scratch.handle;
        sub.handles[template.ch_in] = m.bufs[s.in].handle;
        sub.handles[template.ch_out] = m.bufs[s.out].handle;
        m.dev.submit(&sub) catch return .device;
    }
    return .ok;
}
