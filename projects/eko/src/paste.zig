const std = @import("std");
const linux = std.os.linux;
const proc = @import("proc.zig");

const max_types_bytes = 4096;
const max_snap_bytes = 64 * 1024;
const paste_timeout_ms = 200;
const restore_delay_ms = 120;
const lock_ex: u32 = 2;

var types_buf: [max_types_bytes]u8 = undefined;
var snap_buf: [max_snap_bytes]u8 = undefined;
var snap_mime_buf: [128]u8 = undefined;
var check_buf: [max_snap_bytes]u8 = undefined;
var lock_path_buf: [256]u8 = undefined;

pub fn fnv1a64(bytes: []const u8) u64 {
    var h: u64 = 0xcbf29ce484222325;
    for (bytes) |b| {
        h ^= b;
        h *%= 0x100000001b3;
    }
    return h;
}

fn eqAsciiCi(a: []const u8, b: []const u8) bool {
    if (a.len != b.len) return false;
    for (a, b) |ca, cb| {
        const la = if (ca >= 'A' and ca <= 'Z') ca + 32 else ca;
        const lb = if (cb >= 'A' and cb <= 'Z') cb + 32 else cb;
        if (la != lb) return false;
    }
    return true;
}

fn contains(haystack: []const u8, needle: []const u8) bool {
    return std.mem.indexOf(u8, haystack, needle) != null;
}

pub fn typesAreSecret(types: []const u8) bool {
    return contains(types, "x-kde-passwordManagerHint") or
        contains(types, "org.nspasteboard.ConcealedType");
}

fn findType(types: []const u8, want: []const u8) ?[]const u8 {
    const is_mime = std.mem.indexOfScalar(u8, want, '/') != null;
    var it = std.mem.splitScalar(u8, types, '\n');
    while (it.next()) |line| {
        const t = std.mem.trim(u8, line, " \t\r");
        if (t.len == 0) continue;
        const ok = if (is_mime) eqAsciiCi(t, want) else std.mem.eql(u8, t, want);
        if (ok) return t;
    }
    return null;
}

/// Selects a plain-text MIME type from `wl-paste --list-types` output.
/// Returns null for secret, empty, or non-text clipboards (never reads secrets).
pub fn selectTextMime(types: []const u8) ?[]const u8 {
    if (typesAreSecret(types)) return null;
    const prefs = [_][]const u8{
        "text/plain;charset=utf-8",
        "UTF8_STRING",
        "text/plain",
        "TEXT",
        "STRING",
    };
    for (prefs) |want| {
        if (findType(types, want)) |found| return found;
    }
    return null;
}

/// Selects a non-secret MIME type worth preserving across transient paste:
/// copied file lists first, then UTF-8/plain text.
pub fn selectSnapshotMime(types: []const u8) ?[]const u8 {
    if (typesAreSecret(types)) return null;
    if (findType(types, "text/uri-list")) |found| return found;
    return selectTextMime(types);
}

pub fn restoreAllowed(expected_hash: u64, current: ?[]const u8) bool {
    const cur = current orelse return false;
    return fnv1a64(cur) == expected_hash;
}

const Snapshot = struct {
    mime_len: usize = 0,
    data_len: usize = 0,

    fn valid(s: Snapshot) bool {
        return s.mime_len > 0 and s.data_len > 0;
    }
};

fn acquirePasteLock() ?proc.fd_t {
    const path: [:0]const u8 = if (std.c.getenv("XDG_RUNTIME_DIR")) |d| blk: {
        const dir = std.mem.span(d);
        if (dir.len == 0) break :blk std.fmt.bufPrintSentinel(&lock_path_buf, "/tmp/eko-paste-{d}.lock", .{linux.getuid()}, 0) catch return null;
        break :blk std.fmt.bufPrintSentinel(&lock_path_buf, "{s}/eko-paste.lock", .{dir}, 0) catch return null;
    } else std.fmt.bufPrintSentinel(&lock_path_buf, "/tmp/eko-paste-{d}.lock", .{linux.getuid()}, 0) catch return null;

    const rc = linux.open(path.ptr, .{ .ACCMODE = .RDWR, .CREAT = true, .CLOEXEC = true }, 0o600);
    if (linux.errno(rc) != .SUCCESS) return null;
    const fd: proc.fd_t = @intCast(rc);
    while (true) {
        switch (linux.errno(linux.syscall2(.flock, @bitCast(@as(isize, fd)), lock_ex))) {
            .SUCCESS => return fd,
            .INTR => continue,
            else => {
                proc.close(fd);
                return null;
            },
        }
    }
}

fn readClipboardSnapshot(wl_paste: [*:0]const u8, out_buf: []u8, mime_out: []u8) ?struct { data: []const u8, mime_len: usize } {
    const list_argv = [_:null]?[*:0]const u8{ wl_paste, "--list-types" };
    const types = proc.spawnCapture(&list_argv, &types_buf, paste_timeout_ms) orelse return null;
    const mime = selectSnapshotMime(types) orelse return null;
    if (mime.len >= snap_mime_buf.len or mime.len + 1 > mime_out.len) return null;
    var mime_z: [128]u8 = undefined;
    @memcpy(mime_z[0..mime.len], mime);
    mime_z[mime.len] = 0;
    const read_argv = [_:null]?[*:0]const u8{ wl_paste, "--no-newline", "--type", @ptrCast(&mime_z) };
    const data = proc.spawnCapture(&read_argv, out_buf, paste_timeout_ms) orelse return null;
    @memcpy(mime_out[0..mime.len], mime);
    mime_out[mime.len] = 0;
    return .{ .data = data, .mime_len = mime.len };
}

/// Reads back the transient `--sensitive` UTF-8 text we wrote, without
/// rejecting our own `x-kde-passwordManagerHint` marker.
fn readTransientText(wl_paste: [*:0]const u8, out_buf: []u8) ?[]const u8 {
    const read_argv = [_:null]?[*:0]const u8{ wl_paste, "--no-newline", "--type", "text/plain;charset=utf-8" };
    return proc.spawnCapture(&read_argv, out_buf, paste_timeout_ms);
}

fn writeClipboard(wl_copy: [*:0]const u8, mime_z: [*:0]const u8, data: []const u8, sensitive: bool) bool {
    if (sensitive) {
        const argv = [_:null]?[*:0]const u8{ wl_copy, "--sensitive", "--type", mime_z };
        const status = proc.spawnWriteStdin(&argv, data) catch return false;
        return status == 0;
    }
    const argv = [_:null]?[*:0]const u8{ wl_copy, "--type", mime_z };
    const status = proc.spawnWriteStdin(&argv, data) catch return false;
    return status == 0;
}

fn spawnRestore(wl_copy: [*:0]const u8, wl_paste: [*:0]const u8, expected_hash: u64, snap: Snapshot, lock_fd: ?proc.fd_t) bool {
    if (!snap.valid()) return false;
    const pid = proc.fork() catch return false;
    if (pid != 0) return true;
    // Double-fork so the parent never has to reap us and exits immediately.
    // The inner child inherits lock_fd (O_CLOEXEC keeps wl-copy/wl-paste from
    // holding it) so consecutive pastes wait until restore completes.
    const inner = proc.fork() catch std.c._exit(0);
    if (inner != 0) std.c._exit(0);
    _ = linux.setsid();
    proc.sleepMs(restore_delay_ms);
    const cur = readTransientText(wl_paste, &check_buf);
    if (restoreAllowed(expected_hash, cur)) {
        const mime_z: [*:0]const u8 = @ptrCast(&snap_mime_buf);
        _ = writeClipboard(wl_copy, mime_z, snap_buf[0..snap.data_len], false);
    }
    if (lock_fd) |fd| proc.close(fd);
    std.c._exit(0);
}

/// Fast Wayland paste: acquires an exclusive flock so back-to-back pastes do
/// not clobber each other's saved clipboard, snapshots non-secret clipboard
/// contents, writes UTF-8 via `wl-copy --sensitive` (out of clipboard history),
/// sends one universal `Shift+Insert` chord via `wtype`, and restores the
/// previous clipboard asynchronously once settled.
pub fn paste(text: []const u8, wtype: [*:0]const u8, wl_copy: [*:0]const u8, wl_paste: [*:0]const u8) bool {
    if (std.c.getenv("EKO_PASTE")) |v| if (v[0] == '0') return false;
    const wd = std.c.getenv("WAYLAND_DISPLAY") orelse return false;
    if (wd[0] == 0) return false;

    const lock_fd = acquirePasteLock();
    var lock_handed_off = false;
    defer if (!lock_handed_off) {
        if (lock_fd) |fd| proc.close(fd);
    };

    const want_restore = blk: {
        if (std.c.getenv("EKO_PASTE_RESTORE")) |v| if (v[0] == '0') break :blk false;
        break :blk true;
    };
    var snap: Snapshot = .{};
    if (want_restore) {
        if (readClipboardSnapshot(wl_paste, &snap_buf, &snap_mime_buf)) |r| {
            snap = .{ .mime_len = r.mime_len, .data_len = r.data.len };
        }
    }

    if (!writeClipboard(wl_copy, "text/plain;charset=utf-8", text, true)) return false;

    // Single chord instead of per-character typing (~10 ms/char -> ~15 ms flat).
    const chord = [_:null]?[*:0]const u8{ wtype, "-M", "shift", "-k", "Insert", "-m", "shift" };
    const child = proc.spawn(&chord, false) catch return false;
    if (proc.wait(child.pid) != 0) return false;

    if (snap.valid()) {
        lock_handed_off = spawnRestore(wl_copy, wl_paste, fnv1a64(text), snap, lock_fd);
    }
    return true;
}

test "selectTextMime and selectSnapshotMime reject secrets and prefer uri-list then utf-8 text" {
    try std.testing.expectEqual(@as(?[]const u8, null), selectTextMime("text/plain;charset=utf-8\nx-kde-passwordManagerHint\n"));
    try std.testing.expectEqual(@as(?[]const u8, null), selectTextMime("org.nspasteboard.ConcealedType\nUTF8_STRING\n"));
    try std.testing.expectEqual(@as(?[]const u8, null), selectSnapshotMime("text/uri-list\nx-kde-passwordManagerHint\n"));
    try std.testing.expectEqual(@as(?[]const u8, null), selectTextMime("image/png\nimage/jpeg\n"));
    try std.testing.expectEqualStrings("text/uri-list", selectSnapshotMime("text/plain;charset=utf-8\ntext/uri-list\n").?);
    try std.testing.expectEqualStrings("text/plain;charset=utf-8", selectTextMime("STRING\ntext/plain\ntext/plain;charset=utf-8\n").?);
    try std.testing.expectEqualStrings("UTF8_STRING", selectTextMime("image/png\nUTF8_STRING\n").?);
    try std.testing.expectEqualStrings("TEXT/PLAIN;CHARSET=UTF-8", selectTextMime("TEXT/PLAIN;CHARSET=UTF-8\n").?);
}

test "restoreAllowed only restores when clipboard hash still matches transient paste" {
    const h = fnv1a64("hello world");
    try std.testing.expect(restoreAllowed(h, "hello world"));
    try std.testing.expect(!restoreAllowed(h, "user copied something else"));
    try std.testing.expect(!restoreAllowed(h, null));
}
