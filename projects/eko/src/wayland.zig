//! A Wayland client just big enough for the HUD: one connection, one
//! layer-shell surface and its shm buffers, written straight to the wire.
//! No libwayland: messages are built in a fixed buffer and sent with
//! sendmsg (file descriptors as SCM_RIGHTS); events are parsed in place.
const std = @import("std");
const linux = std.os.linux;
const assert = std.debug.assert;
const proc = @import("proc.zig");

pub const Error = error{ NoDisplay, Protocol, Disconnected, MissingGlobal };

/// wl_display is object 1; every other object takes the next id, in the
/// order the client creates it (the server refuses a gap).
pub const display: u32 = 1;

pub const Globals = struct {
    compositor: u32 = 0,
    shm: u32 = 0,
    layer_shell: u32 = 0,
    viewporter: u32 = 0,
    fractional_manager: u32 = 0,
};

pub const Event = struct {
    object: u32,
    opcode: u16,
    args: []const u8,

    pub fn uint(e: Event, i: usize) u32 {
        return std.mem.readInt(u32, e.args[i * 4 ..][0..4], .little);
    }

    /// The string argument starting at word i (length word, then bytes).
    pub fn string(e: Event, i: usize) []const u8 {
        const len = e.uint(i);
        if (len == 0) return "";
        return e.args[(i + 1) * 4 ..][0 .. len - 1];
    }
};

pub const Conn = struct {
    fd: proc.fd_t = -1,
    out: [2048]u8 = undefined,
    out_len: usize = 0,
    out_fd: proc.fd_t = -1,
    in: [8192]u8 = undefined,
    in_len: usize = 0,
    in_pos: usize = 0,
    next_id: u32 = 2,

    pub fn connect(c: *Conn) !void {
        const name = std.mem.span(std.c.getenv("WAYLAND_DISPLAY") orelse return error.NoDisplay);
        if (name.len == 0) return error.NoDisplay;
        var a: linux.sockaddr.un = .{ .family = linux.AF.UNIX, .path = @splat(0) };
        if (name[0] == '/') {
            if (name.len >= a.path.len) return error.NoDisplay;
            @memcpy(a.path[0..name.len], name);
        } else {
            const dir = std.mem.span(std.c.getenv("XDG_RUNTIME_DIR") orelse return error.NoDisplay);
            _ = std.fmt.bufPrint(&a.path, "{s}/{s}", .{ dir, name }) catch return error.NoDisplay;
        }
        c.fd = @intCast(try proc.ok(linux.socket(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.CLOEXEC, 0)));
        errdefer proc.close(c.fd);
        _ = try proc.ok(linux.connect(c.fd, &a, @sizeOf(linux.sockaddr.un)));
    }

    pub fn close(c: *Conn) void {
        if (c.fd >= 0) proc.close(c.fd);
        c.fd = -1;
    }

    /// Starts a request; the arguments follow with put*, then end().
    /// The id for the next object the client creates.
    pub fn newId(c: *Conn) u32 {
        defer c.next_id += 1;
        return c.next_id;
    }

    fn begin(c: *Conn, object: u32, opcode: u16) usize {
        if (c.out.len - c.out_len < 256) c.flush() catch {};
        const at = c.out_len;
        c.putU(object);
        c.putU(opcode);
        return at;
    }

    fn end(c: *Conn, at: usize) void {
        const size: u32 = @intCast(c.out_len - at);
        const word = std.mem.readInt(u32, c.out[at + 4 ..][0..4], .little);
        std.mem.writeInt(u32, c.out[at + 4 ..][0..4], (size << 16) | word, .little);
    }

    fn putU(c: *Conn, v: u32) void {
        std.mem.writeInt(u32, c.out[c.out_len..][0..4], v, .little);
        c.out_len += 4;
    }

    fn putI(c: *Conn, v: i32) void {
        c.putU(@bitCast(v));
    }

    fn putS(c: *Conn, s: []const u8) void {
        c.putU(@intCast(s.len + 1));
        @memcpy(c.out[c.out_len..][0..s.len], s);
        const padded = (s.len + 1 + 3) & ~@as(usize, 3);
        @memset(c.out[c.out_len + s.len ..][0 .. padded - s.len], 0);
        c.out_len += padded;
    }

    /// A request of u32/i32 arguments.
    pub fn req(c: *Conn, object: u32, opcode: u16, args: anytype) void {
        const at = c.begin(object, opcode);
        inline for (args) |a| {
            if (@TypeOf(a) == i32) c.putI(a) else c.putU(@intCast(a));
        }
        c.end(at);
    }

    /// wl_registry.bind with the interface spelled out.
    pub fn bind(c: *Conn, registry: u32, name: u32, interface: []const u8, version: u32) u32 {
        const id = c.newId();
        const at = c.begin(registry, 0);
        c.putU(name);
        c.putS(interface);
        c.putU(version);
        c.putU(id);
        c.end(at);
        return id;
    }

    /// zwlr_layer_shell_v1.get_layer_surface(id, surface, output=nil, layer, namespace).
    pub fn getLayerSurface(c: *Conn, shell: u32, surface: u32, layer: u32, namespace: []const u8) u32 {
        const id = c.newId();
        const at = c.begin(shell, 0);
        c.putU(id);
        c.putU(surface);
        c.putU(0);
        c.putU(layer);
        c.putS(namespace);
        c.end(at);
        return id;
    }

    /// wl_shm.create_pool(id, fd, size): the fd goes with this flush.
    pub fn createPool(c: *Conn, shm: u32, fd: proc.fd_t, size: u32) !u32 {
        try c.flush();
        const id = c.newId();
        c.req(shm, 0, .{ id, size });
        c.out_fd = fd;
        try c.flush();
        return id;
    }

    pub fn flush(c: *Conn) !void {
        if (c.out_len == 0) return;
        const iov = [_]std.posix.iovec_const{.{ .base = &c.out, .len = c.out_len }};
        const Cmsg = extern struct { len: usize, level: i32, type: i32, fd: i32, pad: i32 = 0 };
        const cmsg: Cmsg = .{ .len = 20, .level = linux.SOL.SOCKET, .type = 1, .fd = c.out_fd };
        const msg: linux.msghdr_const = .{
            .name = null,
            .namelen = 0,
            .iov = &iov,
            .iovlen = 1,
            .control = if (c.out_fd >= 0) &cmsg else null,
            .controllen = if (c.out_fd >= 0) 24 else 0,
            .flags = 0,
        };
        const n = try proc.ok(linux.sendmsg(c.fd, &msg, linux.MSG.NOSIGNAL));
        if (n != c.out_len) return error.Disconnected;
        c.out_len = 0;
        c.out_fd = -1;
    }

    /// The next whole event, reading more when `block`; null when none is
    /// buffered (and, not blocking, none is waiting).
    pub fn next(c: *Conn, block: bool) !?Event {
        while (true) {
            const have = c.in_len - c.in_pos;
            if (have >= 8) {
                const size = std.mem.readInt(u32, c.in[c.in_pos + 4 ..][0..4], .little) >> 16;
                if (size < 8 or size > c.in.len) return error.Protocol;
                if (have >= size) {
                    const e: Event = .{
                        .object = std.mem.readInt(u32, c.in[c.in_pos..][0..4], .little),
                        .opcode = @truncate(std.mem.readInt(u32, c.in[c.in_pos + 4 ..][0..4], .little)),
                        .args = c.in[c.in_pos + 8 .. c.in_pos + size],
                    };
                    c.in_pos += size;
                    return e;
                }
            }
            // Compact, then read more.
            std.mem.copyForwards(u8, c.in[0..have], c.in[c.in_pos..c.in_len]);
            c.in_len = have;
            c.in_pos = 0;
            if (!block) {
                var fds = [_]linux.pollfd{.{ .fd = c.fd, .events = linux.POLL.IN }};
                if (linux.poll(&fds, 1, 0) != 1) return null;
            }
            var iov = [_]std.posix.iovec{.{ .base = c.in[c.in_len..].ptr, .len = c.in.len - c.in_len }};
            var control: [64]u8 align(8) = undefined;
            var msg: linux.msghdr = .{ .name = null, .namelen = 0, .iov = &iov, .iovlen = 1, .control = &control, .controllen = control.len, .flags = 0 };
            const n = try proc.ok(linux.recvmsg(c.fd, &msg, linux.MSG.CMSG_CLOEXEC));
            if (n == 0) return error.Disconnected;
            // eko binds nothing that sends file descriptors; close any.
            if (msg.controllen >= 20) {
                const fd = std.mem.readInt(i32, control[16..20], .little);
                if (fd >= 0) proc.close(fd);
            }
            c.in_len += n;
        }
    }
};

test "requests are framed as the wire wants: id, size<<16|opcode, padded strings" {
    var c: Conn = .{};
    try std.testing.expectEqual(@as(u32, 2), c.newId());
    try std.testing.expectEqual(@as(u32, 3), c.bind(2, 7, "wl_shm", 1));
    // header 8 + name 4 + string (4 + "wl_shm\0" padded to 8) + version 4 + id 4
    try std.testing.expectEqual(@as(usize, 32), c.out_len);
    try std.testing.expectEqual(@as(u32, 2), std.mem.readInt(u32, c.out[0..4], .little));
    try std.testing.expectEqual(@as(u32, 32 << 16 | 0), std.mem.readInt(u32, c.out[4..8], .little));
    try std.testing.expectEqual(@as(u32, 7), std.mem.readInt(u32, c.out[8..12], .little));
    try std.testing.expectEqual(@as(u32, 7), std.mem.readInt(u32, c.out[12..16], .little));
    try std.testing.expectEqualStrings("wl_shm\x00\x00", c.out[16..24]);
    try std.testing.expectEqual(@as(u32, 3), std.mem.readInt(u32, c.out[28..32], .little));
}

test "events parse from the read buffer" {
    var c: Conn = .{};
    // registry.global(name 9, "wl_compositor", 4)
    var buf: [40]u8 = undefined;
    std.mem.writeInt(u32, buf[0..4], 2, .little);
    std.mem.writeInt(u32, buf[4..8], 36 << 16, .little);
    std.mem.writeInt(u32, buf[8..12], 9, .little);
    std.mem.writeInt(u32, buf[12..16], 14, .little);
    @memcpy(buf[16..32], "wl_compositor\x00\x00\x00");
    std.mem.writeInt(u32, buf[32..36], 4, .little);
    @memcpy(c.in[0..36], buf[0..36]);
    c.in_len = 36;
    const e = (try c.next(false)).?;
    try std.testing.expectEqual(@as(u32, 2), e.object);
    try std.testing.expectEqual(@as(u32, 9), e.uint(0));
    try std.testing.expectEqualStrings("wl_compositor", e.string(1));
    try std.testing.expectEqual(@as(u32, 4), e.uint(6));
}
