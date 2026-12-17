//! Edit scrollback (`kaj ctl pane.edit_scrollback [PANE_ID]`, Alt+Space e via `mx.leader.e`):
//! kaj writes a pane's scrollback + primary screen as plain UTF-8 to a private 0600 file
//! and opens it in `$VISUAL`/`$EDITOR` (default nvim) in a tab next to the pane, as Rex's
//! rexmux-scrollback float did. The tab closes with the editor, the shell trap deletes the
//! file, and kaj returns focus to the source pane.
const std = @import("std");
const linux = std.os.linux;

/// Runs as `sh -c script kaj-scrollback FILE`. nvim/vim open read-only at the last line,
/// with no swap, shada or undo files; any other editor gets just the file.
/// Must stay under pty.zig's 512-byte argument limit.
pub const script =
    \\f=$1; trap 'rm -f "$f"' EXIT; trap 'exit 129' HUP TERM
    \\e=${VISUAL:-${EDITOR:-nvim}}
    \\case ${e##*/} in
    \\nvim|vim) $e -R -n -i NONE -c 'setlocal noundofile nobackup bufhidden=wipe' + "$f";;
    \\*) $e "$f";;
    \\esac
;

comptime {
    if (script.len >= 512) @compileError("edit-scrollback script exceeds pty argv limit");
}

/// The argv of the editor tab for `path`.
pub fn argv(path: []const u8) [5][]const u8 {
    return .{ "sh", "-c", script, "kaj-scrollback", path };
}

/// `<dir>/scrollback-<pane>-<stamp>.txt`
pub fn tempPath(buf: []u8, dir: []const u8, pane_id: u32, stamp: i64) ![]const u8 {
    return std.fmt.bufPrint(buf, "{s}/scrollback-{d}-{d}.txt", .{ dir, pane_id, stamp });
}

/// Create `path` exclusively with mode 0600 and write `bytes` to it.
pub fn writePrivateFile(path: []const u8, bytes: []const u8) !void {
    var z: [512]u8 = @splat(0);
    if (path.len >= z.len) return error.PathTooLong;
    @memcpy(z[0..path.len], path);
    const fd_rc = linux.openat(linux.AT.FDCWD, @ptrCast(&z), .{ .ACCMODE = .WRONLY, .CREAT = true, .EXCL = true, .CLOEXEC = true }, 0o600);
    if (@as(isize, @bitCast(fd_rc)) < 0) return error.OpenFailed;
    const fd: i32 = @intCast(fd_rc);
    defer _ = linux.close(fd);
    errdefer _ = linux.unlink(@ptrCast(&z));
    var off: usize = 0;
    while (off < bytes.len) {
        const rc = linux.write(fd, bytes[off..].ptr, bytes.len - off);
        const s: isize = @bitCast(rc);
        if (s < 0) {
            if (linux.errno(rc) == .INTR) continue;
            return error.WriteFailed;
        }
        if (s == 0) return error.WriteFailed;
        off += @intCast(s);
    }
}
