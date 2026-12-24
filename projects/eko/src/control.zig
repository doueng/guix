//! The `eko dictation` commands, Hex's shape: start, stop [--print],
//! toggle. They talk to the session (session.zig) over a Unix socket at
//! $EKO_SOCKET, else $XDG_RUNTIME_DIR/eko.sock. No session means no
//! dictation: there is no daemon.
const std = @import("std");
const linux = std.os.linux;
const proc = @import("proc.zig");
const session = @import("session.zig");
const CaptureDir = @import("capture.zig").Dir;

var path_buf: [108]u8 = undefined;

fn printZ(buf: []u8, comptime fmt: []const u8, args: anytype) ![:0]u8 {
    const s = try std.fmt.bufPrint(buf, fmt ++ "\x00", args);
    return s[0 .. s.len - 1 :0];
}

pub fn socketPath() [:0]const u8 {
    if (std.c.getenv("EKO_SOCKET")) |p| return std.mem.span(p);
    const dir = if (std.c.getenv("XDG_RUNTIME_DIR")) |d| std.mem.span(d) else "/tmp";
    return printZ(&path_buf, "{s}/eko.sock", .{dir}) catch "/tmp/eko.sock";
}

fn address(path: [:0]const u8) linux.sockaddr.un {
    var a: linux.sockaddr.un = .{ .family = linux.AF.UNIX, .path = @splat(0) };
    @memcpy(a.path[0..path.len], path);
    return a;
}

fn socket() !proc.fd_t {
    return @intCast(try proc.ok(linux.socket(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.CLOEXEC, 0)));
}

/// A connection to the running session, or null when there is none.
fn connect(path: [:0]const u8) ?proc.fd_t {
    const fd = socket() catch return null;
    const a = address(path);
    if (linux.errno(linux.connect(fd, &a, @sizeOf(linux.sockaddr.un))) == .SUCCESS) return fd;
    proc.close(fd);
    return null;
}

/// Starts a session unless one is recording: binds the socket, then forks
/// the session and returns, so a `stop` that follows finds it.
pub fn start(model: [*:0]const u8, capture_dir: *const CaptureDir) !void {
    const path = socketPath();
    // Two starts at once: the lock lets one of them bind.
    var lock_path: [112]u8 = undefined;
    const lp = try printZ(&lock_path, "{s}.lock", .{path});
    const lock: proc.fd_t = @intCast(try proc.ok(linux.open(lp, .{ .ACCMODE = .RDWR, .CREAT = true, .CLOEXEC = true }, 0o600)));
    defer proc.close(lock);
    _ = linux.flock(lock, 2); // LOCK_EX

    if (connect(path)) |fd| {
        proc.close(fd); // Already recording: repeating changes nothing.
        return;
    }
    _ = linux.unlink(path);
    const listener = try socket();
    const a = address(path);
    _ = try proc.ok(linux.bind(listener, @ptrCast(&a), @sizeOf(linux.sockaddr.un)));
    _ = try proc.ok(linux.listen(listener, 8));

    const pid = try proc.fork();
    if (pid != 0) {
        proc.close(listener);
        return;
    }
    // The session: its own process group, stdio to the log.
    _ = linux.setsid();
    proc.close(lock);
    redirectToLog();
    std.c._exit(session.run(listener, path.ptr, model, capture_dir));
}

/// Session logs: $XDG_STATE_HOME/eko/eko.log (one line per dictation),
/// truncated once past 1 MiB.
fn redirectToLog() void {
    var buf: [4096]u8 = undefined;
    const state = if (std.c.getenv("XDG_STATE_HOME")) |s| std.mem.span(s) else blk: {
        const home = if (std.c.getenv("HOME")) |h| std.mem.span(h) else "/tmp";
        break :blk std.fmt.bufPrint(buf[2048..], "{s}/.local/state", .{home}) catch "/tmp";
    };
    const dir = printZ(&buf, "{s}/eko", .{state}) catch return;
    // mkdir -p
    for (dir[1..], 1..) |c, i| if (c == '/') {
        buf[i] = 0;
        _ = linux.mkdir(@ptrCast(&buf), 0o700);
        buf[i] = '/';
    };
    _ = linux.mkdir(dir, 0o700);
    var file_buf: [4096]u8 = undefined;
    const file = printZ(&file_buf, "{s}/eko.log", .{dir}) catch return;
    const fd: i32 = @bitCast(@as(u32, @truncate(linux.open(file, .{ .ACCMODE = .WRONLY, .CREAT = true, .APPEND = true }, 0o600))));
    if (fd < 0) return;
    if (linux.lseek(fd, 0, linux.SEEK.END) > 1 << 20) _ = linux.ftruncate(fd, 0);
    _ = linux.dup2(fd, 1);
    _ = linux.dup2(fd, 2);
    if (fd > 2) proc.close(fd);
}

pub const StopResult = struct {
    /// 0, 1 (error) or 4 (nothing said), as `hex dictation stop` exits.
    exit: u8,
    text: []const u8,
};

var reply_buf: [@import("limits.zig").max_text_bytes + 1]u8 = undefined;

/// Stops the session and waits for its answer. A press and its release
/// run as two processes; on a quick tap the release may come first, so
/// this waits up to 500 ms for a session to appear.
pub fn stop(cmd: session.Command, capture_dir: *const CaptureDir) StopResult {
    const path = socketPath();
    var waited: u32 = 0;
    const fd = while (true) {
        if (connect(path)) |fd| break fd;
        if (waited >= 500) return .{ .exit = if (cmd == .print) 4 else 0, .text = "" };
        proc.sleepMs(10);
        waited += 10;
    };
    defer proc.close(fd);
    var request: [@sizeOf(CaptureDir) + 2]u8 = undefined;
    const req = std.fmt.bufPrint(&request, "{c}{s}\x00", .{ @intFromEnum(cmd), capture_dir.slice() }) catch unreachable;
    proc.writeAll(fd, req) catch return .{ .exit = 1, .text = "" };
    var n: usize = 0;
    while (n < reply_buf.len) {
        const got = proc.read(fd, reply_buf[n..]) catch break;
        if (got == 0) break;
        n += got;
    }
    if (n == 0) return .{ .exit = 1, .text = "" };
    const status: session.Status = std.enums.fromInt(session.Status, reply_buf[0]) orelse .error_;
    return .{ .exit = switch (status) {
        .ok => 0,
        .silence => 4,
        .error_ => 1,
    }, .text = reply_buf[1..n] };
}

/// Stops a recording session, else starts one.
pub fn toggle(model: [*:0]const u8, capture_dir: *const CaptureDir) !?StopResult {
    if (connect(socketPath())) |fd| {
        proc.close(fd);
        return stop(.stop, capture_dir);
    }
    try start(model, capture_dir);
    return null;
}
