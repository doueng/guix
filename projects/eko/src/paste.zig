const std = @import("std");
const linux = std.os.linux;
const proc = @import("proc.zig");

const max_types_bytes = 4096;
const max_snap_bytes = 64 * 1024;
const paste_timeout_ms = 200;
const restore_delay_ms = 120;

var types_buf: [max_types_bytes]u8 = undefined;
var snap_buf: [max_snap_bytes]u8 = undefined;
var snap_mime_buf: [128]u8 = undefined;
var check_buf: [max_snap_bytes]u8 = undefined;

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

fn readClipboardText(wl_paste: [*:0]const u8, out_buf: []u8, mime_out: ?[]u8) ?struct { data: []const u8, mime_len: usize } {
    const list_argv = [_:null]?[*:0]const u8{ wl_paste, "--list-types" };
    const types = proc.spawnCapture(&list_argv, &types_buf, paste_timeout_ms) orelse return null;
    const mime = selectTextMime(types) orelse return null;
    if (mime.len >= snap_mime_buf.len) return null;
    var mime_z: [128]u8 = undefined;
    @memcpy(mime_z[0..mime.len], mime);
    mime_z[mime.len] = 0;
    const read_argv = [_:null]?[*:0]const u8{ wl_paste, "--no-newline", "--type", @ptrCast(&mime_z) };
    const data = proc.spawnCapture(&read_argv, out_buf, paste_timeout_ms) orelse return null;
    if (mime_out) |mo| {
        if (mime.len + 1 > mo.len) return null;
        @memcpy(mo[0..mime.len], mime);
        mo[mime.len] = 0;
    }
    return .{ .data = data, .mime_len = mime.len };
}

fn writeClipboard(wl_copy: [*:0]const u8, mime_z: [*:0]const u8, data: []const u8) bool {
    const argv = [_:null]?[*:0]const u8{ wl_copy, "--type", mime_z };
    const status = proc.spawnWriteStdin(&argv, data) catch return false;
    return status == 0;
}

fn spawnRestore(wl_copy: [*:0]const u8, wl_paste: [*:0]const u8, expected_hash: u64, snap: Snapshot) void {
    if (!snap.valid()) return;
    const pid = proc.fork() catch return;
    if (pid != 0) return;
    // Double-fork so the parent never has to reap us and exits immediately.
    const inner = proc.fork() catch std.c._exit(0);
    if (inner != 0) std.c._exit(0);
    _ = linux.setsid();
    proc.sleepMs(restore_delay_ms);
    const cur = if (readClipboardText(wl_paste, &check_buf, null)) |r| r.data else null;
    if (restoreAllowed(expected_hash, cur)) {
        const mime_z: [*:0]const u8 = @ptrCast(&snap_mime_buf);
        _ = writeClipboard(wl_copy, mime_z, snap_buf[0..snap.data_len]);
    }
    std.c._exit(0);
}

/// Fast Wayland paste: snapshots clipboard (skipping secrets), writes UTF-8 via
/// `wl-copy`, sends one universal `Shift+Insert` chord via `wtype` (works in
/// Chrome, Kaj, Tern, Emacs, Neovim, GTK, JetBrains on this desktop), and
/// restores the previous clipboard asynchronously once settled.
pub fn paste(text: []const u8, wtype: [*:0]const u8, wl_copy: [*:0]const u8, wl_paste: [*:0]const u8) bool {
    if (std.c.getenv("EKO_PASTE")) |v| if (v[0] == '0') return false;
    const wd = std.c.getenv("WAYLAND_DISPLAY") orelse return false;
    if (wd[0] == 0) return false;

    const want_restore = blk: {
        if (std.c.getenv("EKO_PASTE_RESTORE")) |v| if (v[0] == '0') break :blk false;
        break :blk true;
    };
    var snap: Snapshot = .{};
    if (want_restore) {
        if (readClipboardText(wl_paste, &snap_buf, &snap_mime_buf)) |r| {
            snap = .{ .mime_len = r.mime_len, .data_len = r.data.len };
        }
    }

    if (!writeClipboard(wl_copy, "text/plain;charset=utf-8", text)) return false;

    // Single chord instead of per-character typing (~10 ms/char -> ~15 ms flat).
    const chord = [_:null]?[*:0]const u8{ wtype, "-M", "shift", "-k", "Insert", "-m", "shift" };
    const child = proc.spawn(&chord, false) catch return false;
    if (proc.wait(child.pid) != 0) return false;

    if (snap.valid()) {
        spawnRestore(wl_copy, wl_paste, fnv1a64(text), snap);
    }
    return true;
}

test "selectTextMime rejects secret clipboards and prefers utf-8 plain text" {
    try std.testing.expectEqual(@as(?[]const u8, null), selectTextMime("text/plain;charset=utf-8\nx-kde-passwordManagerHint\n"));
    try std.testing.expectEqual(@as(?[]const u8, null), selectTextMime("org.nspasteboard.ConcealedType\nUTF8_STRING\n"));
    try std.testing.expectEqual(@as(?[]const u8, null), selectTextMime("image/png\nimage/jpeg\n"));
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
