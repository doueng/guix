//! GGUF (v3) reader over a read-only shared mapping.
//!
//! Nothing is copied: keys, strings and tensor data are slices into the
//! mapping, so the weights stay in the page cache, shared with every
//! process that maps the same file, and the kernel pages them in on first
//! touch and may drop them again under pressure (they are clean).
//! The tables are fixed arrays sized by the limits below (TigerBeetle
//! style: no allocation, a model larger than the limits is refused).
const std = @import("std");
const linux = std.os.linux;
const sys = @import("sys");
const assert = std.debug.assert;

pub const max_kv = 128;
pub const max_tensors = 1024;
pub const max_dims = 4;

pub const ValueType = enum(u32) {
    u8 = 0,
    i8 = 1,
    u16 = 2,
    i16 = 3,
    u32 = 4,
    i32 = 5,
    f32 = 6,
    bool = 7,
    string = 8,
    array = 9,
    u64 = 10,
    i64 = 11,
    f64 = 12,
    _,
};

/// The ggml tensor types eko reads.
pub const TensorType = enum(u32) {
    f32 = 0,
    f16 = 1,
    q8_0 = 8,
    _,

    pub fn blockBytes(t: TensorType) usize {
        return switch (t) {
            .f32 => 4,
            .f16 => 2,
            .q8_0 => 34,
            _ => 0,
        };
    }
    pub fn blockElems(t: TensorType) usize {
        return switch (t) {
            .f32, .f16 => 1,
            .q8_0 => 32,
            _ => 0,
        };
    }
};

pub const Value = struct {
    type: ValueType,
    /// The raw bytes of the value (for arrays: of the elements).
    bytes: []const u8,
    /// Arrays: the element type and count.
    elem: ValueType = .u8,
    len: u64 = 0,

    pub fn int(v: Value) ?i64 {
        return switch (v.type) {
            .u8 => v.bytes[0],
            .i8 => @as(i8, @bitCast(v.bytes[0])),
            .u16 => std.mem.readInt(u16, v.bytes[0..2], .little),
            .i16 => std.mem.readInt(i16, v.bytes[0..2], .little),
            .u32 => std.mem.readInt(u32, v.bytes[0..4], .little),
            .i32 => std.mem.readInt(i32, v.bytes[0..4], .little),
            .u64 => std.math.cast(i64, std.mem.readInt(u64, v.bytes[0..8], .little)),
            .i64 => std.mem.readInt(i64, v.bytes[0..8], .little),
            .bool => v.bytes[0],
            else => null,
        };
    }
    pub fn float(v: Value) ?f64 {
        return switch (v.type) {
            .f32 => @as(f32, @bitCast(std.mem.readInt(u32, v.bytes[0..4], .little))),
            .f64 => @bitCast(std.mem.readInt(u64, v.bytes[0..8], .little)),
            else => if (v.int()) |i| @floatFromInt(i) else null,
        };
    }
    pub fn string(v: Value) ?[]const u8 {
        return if (v.type == .string) v.bytes else null;
    }
    /// The i-th element of an integer array.
    pub fn intAt(v: Value, i: usize) i64 {
        assert(v.type == .array and i < v.len);
        const w = scalarSize(v.elem).?;
        const one: Value = .{ .type = v.elem, .bytes = v.bytes[i * w ..][0..w] };
        return one.int().?;
    }
    pub fn floatAt(v: Value, i: usize) f64 {
        assert(v.type == .array and i < v.len);
        const w = scalarSize(v.elem).?;
        const one: Value = .{ .type = v.elem, .bytes = v.bytes[i * w ..][0..w] };
        return one.float().?;
    }
    /// Iterates the strings of a string array.
    pub fn strings(v: Value) StringIter {
        assert(v.type == .array and v.elem == .string);
        return .{ .rest = v.bytes, .left = v.len };
    }
};

pub const StringIter = struct {
    rest: []const u8,
    left: u64,
    pub fn next(it: *StringIter) ?[]const u8 {
        if (it.left == 0) return null;
        it.left -= 1;
        const n: usize = @intCast(std.mem.readInt(u64, it.rest[0..8], .little));
        const s = it.rest[8..][0..n];
        it.rest = it.rest[8 + n ..];
        return s;
    }
};

pub const Tensor = struct {
    name: []const u8,
    type: TensorType,
    n_dims: u32,
    /// ggml order: ne[0] is the innermost (contiguous) dimension.
    ne: [max_dims]u64,
    data: []const u8,

    pub fn elems(t: Tensor) u64 {
        var n: u64 = 1;
        for (t.ne[0..t.n_dims]) |d| n *= d;
        return n;
    }
    pub fn f32s(t: Tensor) []const f32 {
        assert(t.type == .f32);
        return @alignCast(std.mem.bytesAsSlice(f32, t.data));
    }
};

pub const Error = error{ NotGguf, UnsupportedVersion, TooManyKv, TooManyTensors, Truncated, BadType };

pub const File = struct {
    map: []align(std.heap.page_size_min) const u8,
    /// When the file was last written: a retrained model keeps its path and size.
    mtime_ns: i128 = 0,
    kv_keys: [max_kv][]const u8 = undefined,
    kv_vals: [max_kv]Value = undefined,
    kv_len: usize = 0,
    tensors: [max_tensors]Tensor = undefined,
    tensor_len: usize = 0,

    pub fn get(f: *const File, key: []const u8) ?Value {
        for (f.kv_keys[0..f.kv_len], 0..) |k, i| if (std.mem.eql(u8, k, key)) return f.kv_vals[i];
        return null;
    }
    pub fn tensor(f: *const File, name: []const u8) ?*const Tensor {
        for (f.tensors[0..f.tensor_len]) |*t| if (std.mem.eql(u8, t.name, name)) return t;
        return null;
    }
};

fn scalarSize(t: ValueType) ?usize {
    return switch (t) {
        .u8, .i8, .bool => 1,
        .u16, .i16 => 2,
        .u32, .i32, .f32 => 4,
        .u64, .i64, .f64 => 8,
        else => null,
    };
}

const Reader = struct {
    b: []const u8,
    pos: usize = 0,
    fn take(r: *Reader, n: usize) Error![]const u8 {
        if (r.b.len - r.pos < n) return error.Truncated;
        defer r.pos += n;
        return r.b[r.pos..][0..n];
    }
    fn int(r: *Reader, comptime T: type) Error!T {
        return std.mem.readInt(T, (try r.take(@sizeOf(T)))[0..@sizeOf(T)], .little);
    }
    fn str(r: *Reader) Error![]const u8 {
        const n = try r.int(u64);
        return r.take(@intCast(n));
    }
    /// Skips one value of type t, returning its bytes.
    fn value(r: *Reader, t: ValueType) Error!Value {
        if (scalarSize(t)) |n| return .{ .type = t, .bytes = try r.take(n) };
        switch (t) {
            .string => return .{ .type = .string, .bytes = try r.str() },
            .array => {
                const et: ValueType = @enumFromInt(try r.int(u32));
                const n = try r.int(u64);
                const start = r.pos;
                if (scalarSize(et)) |w| {
                    _ = try r.take(@intCast(n * w));
                } else if (et == .string) {
                    var i: u64 = 0;
                    while (i < n) : (i += 1) _ = try r.str();
                } else return error.BadType;
                return .{ .type = .array, .elem = et, .len = n, .bytes = r.b[start..r.pos] };
            },
            else => return error.BadType,
        }
    }
};

/// Parses a GGUF image already in memory (the mapping, or a test buffer).
pub fn parse(f: *File, bytes: []align(std.heap.page_size_min) const u8) Error!void {
    f.* = .{ .map = bytes };
    var r: Reader = .{ .b = bytes };
    if (!std.mem.eql(u8, try r.take(4), "GGUF")) return error.NotGguf;
    const version = try r.int(u32);
    if (version != 3) return error.UnsupportedVersion;
    const n_tensors = try r.int(u64);
    const n_kv = try r.int(u64);
    if (n_kv > max_kv) return error.TooManyKv;
    if (n_tensors > max_tensors) return error.TooManyTensors;
    var i: usize = 0;
    while (i < n_kv) : (i += 1) {
        f.kv_keys[i] = try r.str();
        f.kv_vals[i] = try r.value(@enumFromInt(try r.int(u32)));
    }
    f.kv_len = @intCast(n_kv);
    const alignment: u64 = if (f.get("general.alignment")) |v| @intCast(v.int().?) else 32;
    assert(alignment > 0 and alignment % 32 == 0);
    var offsets: [max_tensors]u64 = undefined;
    i = 0;
    while (i < n_tensors) : (i += 1) {
        const t = &f.tensors[i];
        t.name = try r.str();
        t.n_dims = try r.int(u32);
        if (t.n_dims == 0 or t.n_dims > max_dims) return error.BadType;
        t.ne = .{ 1, 1, 1, 1 };
        for (t.ne[0..t.n_dims]) |*d| d.* = try r.int(u64);
        t.type = @enumFromInt(try r.int(u32));
        offsets[i] = try r.int(u64);
    }
    f.tensor_len = @intCast(n_tensors);
    const data_start = std.mem.alignForward(u64, r.pos, alignment);
    for (f.tensors[0..f.tensor_len], offsets[0..f.tensor_len]) |*t, off| {
        const bb = t.type.blockBytes();
        const be = t.type.blockElems();
        const n = t.elems();
        if (bb == 0) {
            // A type eko does not compute with: keep the name, no data.
            t.data = &.{};
            continue;
        }
        if (n % be != 0) return error.BadType;
        const size = n / be * bb;
        const start = data_start + off;
        if (start + size > bytes.len) return error.Truncated;
        t.data = bytes[@intCast(start)..][0..@intCast(size)];
    }
}

/// Maps path read-only and shared, and parses it. The mapping lives until
/// unmap; nothing else is allocated.
pub fn open(f: *File, path: [*:0]const u8) !void {
    const fd = try sys.openZ(path, .{ .ACCMODE = .RDONLY, .CLOEXEC = true }, 0);
    defer sys.close(fd);
    const st = try sys.fstat(fd);
    const len: usize = @intCast(st.size);
    const rc = linux.mmap(null, len, .{ .READ = true }, .{ .TYPE = .SHARED }, fd, 0);
    if (linux.errno(rc) != .SUCCESS) return error.Mmap;
    const map: [*]align(std.heap.page_size_min) const u8 = @ptrFromInt(rc);
    // Tell the kernel the access is random: no readahead of the 700 MB
    // file when the header is read, only the pages a layer touches.
    _ = linux.madvise(@ptrFromInt(rc), len, linux.MADV.RANDOM);
    errdefer _ = linux.munmap(map, len);
    try parse(f, map[0..len]);
    f.mtime_ns = @as(i128, st.mtim.sec) * std.time.ns_per_s + st.mtim.nsec;
}

pub fn unmap(f: *File) void {
    _ = linux.munmap(f.map.ptr, f.map.len);
    f.map = &.{};
}
