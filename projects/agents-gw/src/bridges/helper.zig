//! The process that answers for varv, utkik, jj, docs and biogate (helper.clj),
//! at the other end of two pipes.
const std = @import("std");
const sys = @import("sys");
const amp = @import("../amp.zig");
const drain = @import("kaj.zig").drain;

const Allocator = std.mem.Allocator;

/// Message types only the pipes carry.
pub const watch: u8 = 0xF0;
pub const unwatch: u8 = 0xF1;
pub const changed: u8 = 0xF2;

/// A helper that stops reading must not take the gateway's memory with it.
const max_waiting = 64 << 20;

pub const Helper = struct {
    gpa: Allocator,
    /// argv, null-terminated for execve.
    argv: [:null]const ?[*:0]const u8,
    pid: sys.pid_t = -1,
    /// Its stdin and stdout.
    in: sys.fd_t = -1,
    out: sys.fd_t = -1,
    tx: std.ArrayList(u8) = .empty,
    rx: std.ArrayList(u8) = .empty,
    at: usize = 0,

    pub fn running(h: *const Helper) bool {
        return h.pid >= 0;
    }

    pub fn start(h: *Helper) sys.Error!void {
        const in = try sys.pipe2(.{ .CLOEXEC = true });
        errdefer for (in) |fd| sys.close(fd);
        const out = try sys.pipe2(.{ .CLOEXEC = true });
        errdefer for (out) |fd| sys.close(fd);
        for ([_]sys.fd_t{ in[1], out[0] }) |fd| {
            _ = try sys.fcntl(fd, std.posix.F.SETFL, @as(u32, @bitCast(sys.O{ .NONBLOCK = true })));
        }
        const env = sys.environZ();
        const pid = try sys.fork();
        if (pid == 0) {
            sys.dup2(in[0], 0) catch sys.exit(126);
            sys.dup2(out[1], 1) catch sys.exit(126);
            sys.execveZ(h.argv[0].?, h.argv.ptr, env) catch {};
            sys.exit(127);
        }
        sys.close(in[0]);
        sys.close(out[1]);
        h.pid = pid;
        h.in = in[1];
        h.out = out[0];
    }

    /// Closing its stdin is how it is asked to stop.
    pub fn stop(h: *Helper) void {
        if (!h.running()) return;
        sys.close(h.in);
        sys.close(h.out);
        _ = std.os.linux.kill(h.pid, .TERM);
        _ = sys.waitpid(h.pid, 0);
        h.pid = -1;
        h.in = -1;
        h.out = -1;
        h.at = 0;
        h.tx.clearAndFree(h.gpa);
        h.rx.clearAndFree(h.gpa);
    }

    pub fn send(h: *Helper, msg: u8, ticket: u16, body: []const u8) !void {
        if (!h.running()) return error.Closed;
        if (h.tx.items.len + body.len > max_waiting) return error.Congested;
        try h.tx.appendSlice(h.gpa, &amp.Frame.head(@enumFromInt(msg), amp.flag_final, ticket, body.len));
        try h.tx.appendSlice(h.gpa, body);
        try h.flush();
    }

    /// Writes what the pipe takes now; the rest waits for the pipe to drain.
    pub fn flush(h: *Helper) !void {
        var done: usize = 0;
        while (done < h.tx.items.len) {
            done += sys.write(h.in, h.tx.items[done..]) catch |e| switch (e) {
                error.WouldBlock => break,
                else => return e,
            };
        }
        const rest = h.tx.items.len - done;
        std.mem.copyForwards(u8, h.tx.items[0..rest], h.tx.items[done..]);
        h.tx.shrinkRetainingCapacity(rest);
    }

    /// False when it has exited.
    pub fn fill(h: *Helper) Allocator.Error!bool {
        const rest = h.rx.items.len - h.at;
        std.mem.copyForwards(u8, h.rx.items[0..rest], h.rx.items[h.at..]);
        h.rx.shrinkRetainingCapacity(rest);
        h.at = 0;
        return drain(h.gpa, h.out, &h.rx);
    }

    /// The next whole message; its body lives until the next fill.
    pub fn next(h: *Helper) !?amp.Frame {
        var r: amp.Reader = .{ .buf = h.rx.items[h.at..] };
        const msg = r.int(u8) catch return null;
        const flags = r.int(u8) catch return null;
        const ticket = r.int(u16) catch return null;
        const len = r.int(u32) catch return null;
        if (len > amp.max_body) return error.TooLarge;
        const body = r.take(len) catch return null;
        h.at += r.pos;
        return .{ .msg = @enumFromInt(msg), .flags = flags, .req = ticket, .body = body };
    }

    pub fn deinit(h: *Helper) void {
        h.stop();
        h.tx.deinit(h.gpa);
        h.rx.deinit(h.gpa);
    }
};
