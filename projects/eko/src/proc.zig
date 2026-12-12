//! Child processes and the few system calls eko's dictation needs, over
//! raw Linux calls: no allocation, every buffer static or on the stack.
const std = @import("std");
const linux = std.os.linux;
const assert = std.debug.assert;

pub const fd_t = linux.fd_t;
pub const pid_t = linux.pid_t;

pub fn ok(rc: usize) !usize {
    return switch (linux.errno(rc)) {
        .SUCCESS => rc,
        .NOENT => error.FileNotFound,
        .CONNREFUSED => error.ConnectionRefused,
        .ADDRINUSE => error.AddressInUse,
        .AGAIN => error.WouldBlock,
        .INTR => error.Interrupted,
        .PIPE => error.BrokenPipe,
        else => error.Unexpected,
    };
}

pub fn close(fd: fd_t) void {
    _ = linux.close(fd);
}

pub fn read(fd: fd_t, buf: []u8) !usize {
    while (true) {
        return ok(linux.read(fd, buf.ptr, buf.len)) catch |e| switch (e) {
            error.Interrupted => continue,
            else => e,
        };
    }
}

pub fn writeAll(fd: fd_t, bytes: []const u8) !void {
    var n: usize = 0;
    while (n < bytes.len) {
        n += ok(linux.write(fd, bytes[n..].ptr, bytes.len - n)) catch |e| switch (e) {
            error.Interrupted => continue,
            else => return e,
        };
    }
}

pub fn sleepMs(ms: u64) void {
    const ts: linux.timespec = .{ .sec = @intCast(ms / 1000), .nsec = @intCast((ms % 1000) * std.time.ns_per_ms) };
    _ = linux.nanosleep(&ts, null);
}

/// Monotonic nanoseconds.
pub fn now() u64 {
    var ts: linux.timespec = undefined;
    _ = linux.clock_gettime(.MONOTONIC, &ts);
    return @as(u64, @intCast(ts.sec)) * std.time.ns_per_s + @as(u64, @intCast(ts.nsec));
}

/// libc's fork, so the child's libc (thread ids, locks) stays coherent.
pub fn fork() !pid_t {
    const pid = std.c.fork();
    if (pid < 0) return error.ForkFailed;
    return pid;
}

var exe_buf: [4096]u8 = undefined;

/// The first PATH entry holding an executable NAME, or NAME itself when it
/// has a slash. The result lives until the next call.
pub fn which(name: [:0]const u8) ?[*:0]const u8 {
    if (std.mem.indexOfScalar(u8, name, '/') != null) return name.ptr;
    const path = std.mem.sliceTo(std.c.getenv("PATH") orelse return null, 0);
    var it = std.mem.splitScalar(u8, path, ':');
    while (it.next()) |dir| {
        if (dir.len == 0 or dir.len + name.len + 2 > exe_buf.len) continue;
        @memcpy(exe_buf[0..dir.len], dir);
        exe_buf[dir.len] = '/';
        @memcpy(exe_buf[dir.len + 1 ..][0..name.len], name);
        exe_buf[dir.len + 1 + name.len] = 0;
        const p: [*:0]const u8 = @ptrCast(&exe_buf);
        if (linux.errno(linux.access(p, linux.X_OK)) == .SUCCESS) return p;
    }
    return null;
}

pub const Child = struct {
    pid: pid_t,
    /// The read end of the child's stdout, when piped.
    out: fd_t = -1,
};

/// Runs argv[0] (looked up on PATH) with stdin from /dev/null, stdout to a
/// pipe when `pipe_out`, stderr inherited. Only exec-safe calls run in the
/// child between fork and exec.
pub fn spawn(argv: [*:null]const ?[*:0]const u8, pipe_out: bool) !Child {
    const exe = which(std.mem.span(argv[0].?)) orelse return error.FileNotFound;
    var fds: [2]fd_t = .{ -1, -1 };
    if (pipe_out) _ = try ok(linux.pipe2(&fds, .{ .CLOEXEC = true }));
    const pid = try fork();
    if (pid == 0) {
        const null_fd: fd_t = @intCast(linux.open("/dev/null", .{ .ACCMODE = .RDWR }, 0));
        _ = linux.dup2(null_fd, 0);
        if (pipe_out) _ = linux.dup2(fds[1], 1);
        _ = linux.execve(exe, argv, @ptrCast(std.c.environ));
        std.c._exit(127);
    }
    if (pipe_out) close(fds[1]);
    return .{ .pid = pid, .out = fds[0] };
}

/// Waits for pid; its exit status, or 128 + the signal that ended it.
pub fn wait(pid: pid_t) u8 {
    var status: c_int = 0;
    while (std.c.waitpid(pid, &status, 0) < 0) {
        if (std.c._errno().* != @intFromEnum(linux.E.INTR)) return 255;
    }
    const s: u32 = @bitCast(status);
    if (s & 0x7f == 0) return @intCast((s >> 8) & 0xff);
    return @intCast(128 + (s & 0x7f));
}

pub fn kill(pid: pid_t, sig: linux.SIG) void {
    _ = linux.kill(pid, sig);
}

test "which finds sh and refuses what is not there" {
    try std.testing.expect(which("sh") != null);
    try std.testing.expect(which("eko-no-such-program") == null);
}

test "spawn pipes stdout and reports the exit status" {
    const argv = [_:null]?[*:0]const u8{ "sh", "-c", "printf hello; exit 3" };
    const c = try spawn(&argv, true);
    var buf: [16]u8 = undefined;
    var n: usize = 0;
    while (true) {
        const got = try read(c.out, buf[n..]);
        if (got == 0) break;
        n += got;
    }
    close(c.out);
    try std.testing.expectEqualStrings("hello", buf[0..n]);
    try std.testing.expectEqual(@as(u8, 3), wait(c.pid));
}
