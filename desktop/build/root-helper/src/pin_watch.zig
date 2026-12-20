//! Identity of a pinned bpffs object (/sys/fs/bpf/j313_sched/*).
//!
//! An fd from BPF_OBJ_GET keeps its map alive after the pin is unlinked, and
//! updates through it still succeed, so a holder cannot tell from errors that
//! j313-schedd respawned and pinned new maps.  Holders compare the path's
//! (st_dev, st_ino) against the pin they opened instead.
const std = @import("std");
const linux = std.os.linux;

pub const Id = struct {
    dev_major: u32,
    dev_minor: u32,
    ino: u64,

    pub fn eql(a: Id, b: Id) bool {
        return a.dev_major == b.dev_major and a.dev_minor == b.dev_minor and a.ino == b.ino;
    }
};

fn fromStatx(st: linux.Statx) Id {
    return .{ .dev_major = st.dev_major, .dev_minor = st.dev_minor, .ino = st.ino };
}

/// Identity of whatever is pinned at path now, or null when nothing is.
pub fn idOf(path: [*:0]const u8) ?Id {
    var st: linux.Statx = undefined;
    const rc = linux.statx(linux.AT.FDCWD, path, 0, .{ .INO = true }, &st);
    if (linux.errno(rc) != .SUCCESS) return null;
    return fromStatx(st);
}

/// Identity of the file behind fd (for tests on regular files).
pub fn idOfFd(fd: i32) ?Id {
    var st: linux.Statx = undefined;
    const rc = linux.statx(fd, "", linux.AT.EMPTY_PATH, .{ .INO = true }, &st);
    if (linux.errno(rc) != .SUCCESS) return null;
    return fromStatx(st);
}

pub const Opened = struct { fd: i32, id: Id };

/// open(path) recorded against the pin it came from.  The path is stat'ed
/// before and after, so a re-pin racing the open is never recorded against
/// the wrong object (the caller retries at its next probe).
pub fn open(path: [*:0]const u8, opener: *const fn ([*:0]const u8) i32) ?Opened {
    const before = idOf(path) orelse return null;
    const fd = opener(path);
    if (fd < 0) return null;
    const after = idOf(path);
    if (after == null or !after.?.eql(before)) {
        _ = linux.close(fd);
        return null;
    }
    return .{ .fd = fd, .id = before };
}

/// True while path still names the pin `id` was recorded from.
pub fn current(path: [*:0]const u8, id: Id) bool {
    const now = idOf(path) orelse return false;
    return now.eql(id);
}
