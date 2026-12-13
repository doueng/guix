//! ane-d's wire protocol: fixed-size little-endian records over a
//! SOCK_SEQPACKET Unix socket, one request and one reply per message.
//! Clients keep their own copy of these records (README, Protocol).
//!
//!   load    the model: a file to map and its weight matrices, plus the
//!           I/O buffers the client wants. The reply carries each buffer's
//!           mmap offset and, as SCM_RIGHTS, the device fd to map them
//!           with: inputs and outputs then live in memory the engine reads
//!           and writes directly. Loading a key that is already resident
//!           returns at once.
//!   run     a list of steps, each one matmul: buffer `in` through matrix
//!           `mat` into buffer `out`, in order, on the engine.
//!   status  what is resident.
//!   unload  drops the model now (it also goes after --idle-s unused).
const std = @import("std");
const assert = std.debug.assert;

pub const magic: u32 = 0x31454e41; // "ANE1"
pub const max_mats = 512;
pub const max_bufs = 16;
pub const max_steps = 64;
pub const path_bytes = 256;
pub const key_bytes = 32;

pub const Op = enum(u32) { load = 1, run = 2, status = 3, unload = 4, _ };

pub const Status = enum(i32) {
    ok = 0,
    bad_request = 1,
    no_model = 2,
    device = 3,
    file = 4,
    no_memory = 5,
    _,
};

/// One weight matrix W [N,K]: `shape` names (K, N) (template.Shape);
/// row n starts at file offset + n * row_bytes, at column col0, stored as
/// `kind` (pack.Kind).
pub const Mat = extern struct {
    offset: u64,
    row_bytes: u64,
    kind: u32,
    shape: u32,
    col0: u32,
    pad: u32 = 0,
};

pub const Header = extern struct {
    magic: u32 = magic,
    op: Op,
};

pub const Load = extern struct {
    header: Header = .{ .op = .load },
    /// The client's identity for this model (e.g. a hash of path, size and
    /// mtime); equal keys mean the resident model is reused.
    key: [key_bytes]u8,
    path: [path_bytes]u8,
    n_mats: u32,
    n_bufs: u32,
    buf_bytes: [max_bufs]u64,
    mats: [max_mats]Mat,
};

pub const Step = extern struct { mat: u16, in: u16, out: u16, pad: u16 = 0 };

pub const Run = extern struct {
    header: Header = .{ .op = .run },
    n_steps: u32,
    pad: u32 = 0,
    steps: [max_steps]Step,
};

pub const Buf = extern struct { offset: u64 = 0, bytes: u64 = 0 };

pub const Reply = extern struct {
    magic: u32 = magic,
    status: Status,
    /// Engine wall time of a run; load time of a load.
    ns: u64 = 0,
    /// Resident: matrices and bytes pinned for them.
    n_mats: u32 = 0,
    n_bufs: u32 = 0,
    resident_bytes: u64 = 0,
    bufs: [max_bufs]Buf = @splat(.{}),
};

pub const max_request = @max(@sizeOf(Load), @sizeOf(Run));

comptime {
    assert(@sizeOf(Mat) == 32);
    assert(@sizeOf(Step) == 8);
    assert(@sizeOf(Load) == 8 + 32 + 256 + 8 + 128 + 512 * 32);
    assert(@sizeOf(Reply) == 32 + 16 * 16);
}
