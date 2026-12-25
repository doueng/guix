const std = @import("std");
const value = @import("value.zig");
const err = @import("err.zig");
const lib_str = @import("lib_str.zig");
const limits = @import("limits.zig");
const ns = @import("ns.zig");
const builtins = @import("builtins.zig");
const Entry = builtins.Entry;
const arity = builtins.implArity;
const Value = value.Value;
const E = err.Error;
const flate = std.compress.flate;

const raw = @import("raw.zig");
const gpa = raw.page;

pub const Container = enum { gzip, zlib, raw };

fn container(v: Value) E!Container {
    if (v.is(.keyword)) {
        const n = ns.symName(Value.fromObj(v.as(value.Keyword).sym));
        if (std.mem.eql(u8, n, "gzip")) return .gzip;
        if (std.mem.eql(u8, n, "zlib")) return .zlib;
        if (std.mem.eql(u8, n, "raw")) return .raw;
    }
    return err.throwf(.IllegalArgumentException, "container must be :gzip, :zlib or :raw", .{});
}

pub const Fail = union(enum) {
    eof: ?[]const u8,
    zip: []const u8,
    too_long,
    oom,
};

const unexpected_end = "Unexpected end of ZLIB input stream";

fn adler32(data: []const u8) u32 {
    var h: std.hash.Adler32 = .{};
    h.update(data);
    return h.adler;
}

fn inflateRaw(input: []const u8, pos: *usize, out: *raw.List(u8), fail: *Fail) error{Failed}!void {
    const rest = input[pos.*..];
    var in_reader = std.Io.Reader.fixed(rest);
    const window = gpa.alloc(u8, flate.max_window_len) catch {
        fail.* = .oom;
        return error.Failed;
    };
    defer gpa.free(window);

    var dec = flate.Decompress.init(&in_reader, .raw, window);
    defer pos.* += in_reader.seek;

    while (true) {
        out.ensureUnusedCapacity(gpa, 64 << 10) catch {
            fail.* = .oom;
            return error.Failed;
        };
        const room = out.unusedCapacitySlice();
        const chunk_len = @min(room.len, 64 << 10);
        const n = dec.reader.readSliceShort(room[0..chunk_len]) catch {
            if (dec.err) |e| {
                if (e == error.EndOfStream) {
                    fail.* = .{ .eof = unexpected_end };
                } else {
                    fail.* = .{ .zip = switch (e) {
                        error.InvalidCode => "invalid code",
                        error.InvalidMatch => "invalid distance too far back",
                        error.WrongStoredBlockNlen => "invalid stored block lengths",
                        error.InvalidBlockType => "invalid block type",
                        error.InvalidDynamicBlockHeader => "invalid dynamic block header",
                        error.OversubscribedHuffmanTree => "oversubscribed huffman tree",
                        error.IncompleteHuffmanTree => "incomplete huffman tree",
                        error.MissingEndOfBlockCode => "missing end of block code",
                        else => "Invalid ZLIB data format",
                    } };
                }
            } else {
                fail.* = .{ .zip = "Invalid ZLIB data format" };
            }
            return error.Failed;
        };
        out.extendLen(n);
        if (out.items().len > limits.http_body_max) {
            fail.* = .too_long;
            return error.Failed;
        }
        if (n < chunk_len) {
            if (dec.state == .end) return;
            fail.* = .{ .eof = unexpected_end };
            return error.Failed;
        }
    }
}

fn inflateZlib(input: []const u8, pos: *usize, out: *raw.List(u8), fail: *Fail) error{Failed}!void {
    const rest = input[pos.*..];
    if (rest.len == 0) {
        fail.* = .{ .eof = unexpected_end };
        return error.Failed;
    }
    if (rest.len < 2) {
        if ((rest[0] & 0x0f) != 8) {
            fail.* = .{ .zip = "unknown compression method" };
            return error.Failed;
        }
        fail.* = .{ .eof = unexpected_end };
        return error.Failed;
    }
    const cmf = rest[0];
    const flg = rest[1];
    if ((@as(u16, cmf) * 256 + flg) % 31 != 0) {
        fail.* = .{ .zip = "incorrect header check" };
        return error.Failed;
    }
    if ((cmf & 0x0f) != 8) {
        fail.* = .{ .zip = "unknown compression method" };
        return error.Failed;
    }
    if ((cmf >> 4) > 7) {
        fail.* = .{ .zip = "invalid window size" };
        return error.Failed;
    }
    pos.* += 2;
    if ((flg & 0x20) != 0) {
        if (input.len - pos.* < 4) {
            fail.* = .{ .eof = unexpected_end };
            return error.Failed;
        }
        pos.* += 4;
        return;
    }
    const start = out.items().len;
    try inflateRaw(input, pos, out, fail);
    if (input.len - pos.* < 4) {
        fail.* = .{ .eof = unexpected_end };
        return error.Failed;
    }
    const want = std.mem.readInt(u32, input[pos.*..][0..4], .big);
    if (want != adler32(out.items()[start..])) {
        fail.* = .{ .zip = "incorrect data check" };
        return error.Failed;
    }
    pos.* += 4;
}

fn gzipHeader(input: []const u8, pos: *usize, fail: *Fail) error{Failed}!void {
    const h = input[pos.*..];
    const eof: Fail = .{ .eof = null };
    if (h.len < 2) {
        fail.* = eof;
        return error.Failed;
    }
    if (h[0] != 0x1f or h[1] != 0x8b) {
        fail.* = .{ .zip = "Not in GZIP format" };
        return error.Failed;
    }
    if (h.len < 3) {
        fail.* = eof;
        return error.Failed;
    }
    if (h[2] != 8) {
        fail.* = .{ .zip = "Unsupported compression method" };
        return error.Failed;
    }
    if (h.len < 10) {
        fail.* = eof;
        return error.Failed;
    }
    const flg = h[3];
    var i: usize = 10;
    if (flg & 4 != 0) {
        if (h.len < i + 2) {
            fail.* = eof;
            return error.Failed;
        }
        i += 2 + @as(usize, std.mem.readInt(u16, h[i..][0..2], .little));
        if (h.len < i) {
            fail.* = eof;
            return error.Failed;
        }
    }
    inline for (.{ 8, 16 }) |bit| {
        if (flg & bit != 0) {
            const nul = std.mem.indexOfScalarPos(u8, h, i, 0) orelse {
                fail.* = eof;
                return error.Failed;
            };
            i = nul + 1;
        }
    }
    if (flg & 2 != 0) {
        if (h.len < i + 2) {
            fail.* = eof;
            return error.Failed;
        }
        if (@as(u16, @truncate(std.hash.Crc32.hash(h[0..i]))) != std.mem.readInt(u16, h[i..][0..2], .little)) {
            fail.* = .{ .zip = "Corrupt GZIP header" };
            return error.Failed;
        }
        i += 2;
    }
    pos.* += i;
}

pub fn inflateInto(input: []const u8, c: Container, out: *raw.List(u8), fail: *Fail) error{Failed}!void {
    var pos: usize = 0;
    switch (c) {
        .zlib => return inflateZlib(input, &pos, out, fail),
        .raw => return inflateRaw(input, &pos, out, fail),
        .gzip => {},
    }
    try gzipHeader(input, &pos, fail);
    while (true) {
        const start = out.items().len;
        try inflateRaw(input, &pos, out, fail);
        if (input.len - pos < 8) {
            fail.* = .{ .eof = null };
            return error.Failed;
        }
        const t = input[pos..][0..8];
        const data = out.items()[start..];
        if (std.mem.readInt(u32, t[0..4], .little) != std.hash.Crc32.hash(data) or
            std.mem.readInt(u32, t[4..8], .little) != @as(u32, @truncate(data.len)))
        {
            fail.* = .{ .zip = "Corrupt GZIP trailer" };
            return error.Failed;
        }
        pos += 8;
        if (pos == input.len) return;
        var next = pos;
        var ignored: Fail = undefined;
        gzipHeader(input, &next, &ignored) catch return;
        pos = next;
    }
}

fn inflate(args: []Value) E!Value {
    try arity(args, 2, "zip-inflate*");
    const input = try lib_str.bytesArg(args[0]);
    const c = try container(args[1]);
    var out = raw.List(u8).empty;
    defer out.deinit(gpa);
    var fail: Fail = undefined;
    inflateInto(input, c, &out, &fail) catch return switch (fail) {
        .eof => |m| if (m) |s| err.throwf(.EOFException, "{s}", .{s}) else err.throwf(.EOFException, "", .{}),
        .zip => |m| err.throwf(.ZipException, "{s}", .{m}),
        .too_long => err.throwf(.ZipException, "inflated data over limits.http_body_max", .{}),
        .oom => err.throwf(.OutOfMemoryError, "inflate", .{}),
    };
    return lib_str.byteArray(out.items());
}

fn deflateRaw(input: []const u8, out: *raw.List(u8)) E!void {
    @import("deflate.zig").deflateRaw(gpa.stdAlloc(), input, out.stdList()) catch return err.throwf(.OutOfMemoryError, "deflate", .{});
}

fn deflate(args: []Value) E!Value {
    try arity(args, 2, "zip-deflate*");
    const input = try lib_str.bytesArg(args[0]);
    const c = try container(args[1]);
    var out = raw.List(u8).empty;
    defer out.deinit(gpa);
    const a = &out;
    const put = struct {
        fn f(l: *raw.List(u8), b: []const u8) E!void {
            l.appendSlice(gpa, b) catch return err.throwf(.OutOfMemoryError, "deflate", .{});
        }
    }.f;
    switch (c) {
        .gzip => try put(a, &.{ 0x1f, 0x8b, 8, 0, 0, 0, 0, 0, 0, 0xff }),
        .zlib => try put(a, &.{ 0x78, 0x9c }),
        .raw => {},
    }
    try deflateRaw(input, a);
    switch (c) {
        .gzip => {
            var t: [8]u8 = undefined;
            std.mem.writeInt(u32, t[0..4], std.hash.Crc32.hash(input), .little);
            std.mem.writeInt(u32, t[4..8], @truncate(input.len), .little);
            try put(a, &t);
        },
        .zlib => {
            var t: [4]u8 = undefined;
            std.mem.writeInt(u32, &t, adler32(input), .big);
            try put(a, &t);
        },
        .raw => {},
    }
    return lib_str.byteArray(out.items());
}

fn crc32(args: []Value) E!Value {
    try arity(args, 4, "zip-crc32*");
    const seed = try @import("num.zig").toLong(args[0]);
    const bs = try lib_str.bytesArg(args[1]);
    const off = try @import("num.zig").toLong(args[2]);
    const len = try @import("num.zig").toLong(args[3]);
    if (off < 0 or len < 0 or off + len > bs.len) return err.throwf(.IndexOutOfBoundsException, "off {d} len {d} of {d}", .{ off, len, bs.len });
    var c = std.hash.Crc32{ .crc = ~@as(u32, @truncate(@as(u64, @bitCast(seed)))) };
    c.update(bs[@intCast(off)..@intCast(off + len)]);
    return @import("num.zig").makeLong(c.final());
}

pub const entries = [_]Entry{
    .{ .name = "zip-inflate*", .f = inflate, .internal = true },
    .{ .name = "zip-deflate*", .f = deflate, .internal = true },
    .{ .name = "zip-crc32*", .f = crc32, .internal = true },
};
