//! AMP/1 bytes, as frozen in amp1-wire-contract.md. Little-endian throughout.
//! The contract leaves three things open; README.md records what this end does.
const std = @import("std");

pub const magic: u16 = 0x414D;
pub const version: u8 = 1;
pub const header_len = 16;
/// Fits Tailscale's 1280-byte MTU under IPv6 and UDP headers.
pub const max_packet = 1200;
pub const stream_overhead = 9;
pub const max_segment = max_packet - header_len - stream_overhead;
pub const frag_overhead = 10;
pub const max_frag = max_packet - header_len - frag_overhead;
/// The phone refuses a longer frame body too.
pub const max_body = 16 << 20;
/// Below this LZ4 saves less than a packet's own overhead.
pub const compress_above = 900;

pub const PacketType = enum(u8) {
    hello = 0x01,
    welcome = 0x02,
    ping = 0x03,
    pong = 0x04,
    term_input = 0x10,
    term_ack = 0x11,
    term_delta = 0x12,
    term_delta_frag = 0x13,
    term_sub = 0x14,
    stream_data = 0x20,
    stream_ack = 0x21,
};

pub const Msg = enum(u8) {
    inbox_sub = 0x01,
    inbox_snapshot = 0x02,
    inbox_patch = 0x03,
    thread_get = 0x04,
    thread_data = 0x05,
    decide_cmd = 0x06,
    decide_ack = 0x07,
    router_say = 0x08,
    vent_cmd = 0x09,
    followup_cmd = 0x0A,
    sessions_list = 0x10,
    transcript_get = 0x11,
    transcript_delta = 0x12,
    session_send = 0x13,
    kaj_status = 0x20,
    kaj_ctl = 0x21,
    kaj_history_get = 0x22,
    kaj_history_data = 0x23,
    kaj_table_data = 0x24,
    jj_repos = 0x30,
    jj_log = 0x31,
    jj_change = 0x32,
    jj_diff_chunk = 0x33,
    jj_oplog = 0x34,
    jj_plan = 0x35,
    jj_run = 0x36,
    docs_list = 0x40,
    doc_get = 0x41,
    doc_chunk = 0x42,
    heavy_snap = 0x50,
    heavy_cmd = 0x51,
    machine_get = 0x52,
    machine_reboot = 0x53,
    biogate_challenge = 0x60,
    biogate_response = 0x61,
    _,

    pub fn stream(m: Msg) u2 {
        return switch (@intFromEnum(m)) {
            0x00...0x0F, 0x20, 0x21 => 0,
            0x50...0xFF => 3,
            else => 1,
        };
    }
};

pub const flag_lz4: u8 = 1;
pub const flag_final: u8 = 2;
pub const flag_error: u8 = 4;

pub const Header = struct { type: PacketType, conn: u64, seq: u32 };

pub const Hello = struct {
    key: *const [32]u8,
    ts_ms: u64,
    nonce: *const [16]u8,
    sig: *const [64]u8,
    /// What sig covers: every field before it.
    signed: []const u8,
    inbox_rev: u64,
    pane: u16,
    pane_gen: u64,
};

pub const Welcome = struct {
    key: *const [32]u8,
    conn: u64,
    nonce: *const [16]u8,
    sig: *const [64]u8,
    signed: []const u8,
    server_ms: u64,
};

pub const Input = struct { pane: u16, seq: u32, flags: u8, bytes: []const u8 };
pub const Frag = struct { gen: u64, idx: u8, total: u8, chunk: []const u8 };
pub const Data = struct { stream: u2, off: u32, bytes: []const u8 };
pub const Ack = struct { stream: u2, cum: u32, sack: u64 };

pub const Payload = union(PacketType) {
    hello: Hello,
    welcome: Welcome,
    ping: u64,
    pong: u64,
    term_input: Input,
    term_ack: struct { pane: u16, gen: u64 },
    term_delta: struct { applied: u32, frame: []const u8 },
    term_delta_frag: Frag,
    term_sub: struct { pane: u16, keyframe: bool },
    stream_data: Data,
    stream_ack: Ack,
};

pub const Packet = struct { conn: u64, seq: u32, payload: Payload };

pub const Reader = struct {
    buf: []const u8,
    pos: usize = 0,

    pub fn int(r: *Reader, comptime T: type) error{Short}!T {
        return std.mem.readInt(T, (try r.take(@sizeOf(T)))[0..@sizeOf(T)], .little);
    }

    pub fn take(r: *Reader, n: usize) error{Short}![]const u8 {
        if (n > r.buf.len - r.pos) return error.Short;
        defer r.pos += n;
        return r.buf[r.pos..][0..n];
    }

    pub fn array(r: *Reader, comptime n: usize) error{Short}!*const [n]u8 {
        return (try r.take(n))[0..n];
    }

    pub fn rest(r: *Reader) []const u8 {
        defer r.pos = r.buf.len;
        return r.buf[r.pos..];
    }
};

/// Writes into a buffer the caller sized for the packet: running out is a bug.
pub const Writer = struct {
    buf: []u8,
    pos: usize = 0,

    pub fn int(w: *Writer, comptime T: type, v: T) void {
        std.mem.writeInt(T, w.buf[w.pos..][0..@sizeOf(T)], v, .little);
        w.pos += @sizeOf(T);
    }

    pub fn bytes(w: *Writer, b: []const u8) void {
        @memcpy(w.buf[w.pos..][0..b.len], b);
        w.pos += b.len;
    }

    pub fn header(w: *Writer, h: Header) void {
        w.int(u16, magic);
        w.int(u8, version);
        w.int(u8, @intFromEnum(h.type));
        w.int(u64, h.conn);
        w.int(u32, h.seq);
    }

    pub fn done(w: *const Writer) []u8 {
        return w.buf[0..w.pos];
    }
};

pub const DecodeError = error{ Short, BadMagic, BadVersion, BadType, BadValue };

pub fn decode(bytes: []const u8) DecodeError!Packet {
    var r: Reader = .{ .buf = bytes };
    if (try r.int(u16) != magic) return error.BadMagic;
    if (try r.int(u8) != version) return error.BadVersion;
    const kind = std.enums.fromInt(PacketType, try r.int(u8)) orelse return error.BadType;
    const conn = try r.int(u64);
    const seq = try r.int(u32);
    const payload: Payload = switch (kind) {
        .hello => .{ .hello = .{
            .key = try r.array(32),
            .ts_ms = try r.int(u64),
            .nonce = try r.array(16),
            .signed = bytes[header_len..r.pos],
            .sig = try r.array(64),
            .inbox_rev = try r.int(u64),
            .pane = try r.int(u16),
            .pane_gen = try r.int(u64),
        } },
        .welcome => .{ .welcome = .{
            .key = try r.array(32),
            .conn = try r.int(u64),
            .nonce = try r.array(16),
            .signed = bytes[header_len..r.pos],
            .sig = try r.array(64),
            .server_ms = try r.int(u64),
        } },
        .ping => .{ .ping = try r.int(u64) },
        .pong => .{ .pong = try r.int(u64) },
        .term_input => blk: {
            const pane = try r.int(u16);
            const input_seq = try r.int(u32);
            const flags = try r.int(u8);
            const n = try r.int(u16);
            break :blk .{ .term_input = .{ .pane = pane, .seq = input_seq, .flags = flags, .bytes = try r.take(n) } };
        },
        .term_ack => .{ .term_ack = .{ .pane = try r.int(u16), .gen = try r.int(u64) } },
        .term_delta => .{ .term_delta = .{ .applied = try r.int(u32), .frame = r.rest() } },
        .term_delta_frag => blk: {
            const f: Frag = .{ .gen = try r.int(u64), .idx = try r.int(u8), .total = try r.int(u8), .chunk = r.rest() };
            if (f.idx >= f.total) return error.BadValue;
            break :blk .{ .term_delta_frag = f };
        },
        .term_sub => .{ .term_sub = .{ .pane = try r.int(u16), .keyframe = try r.int(u8) & 1 != 0 } },
        .stream_data => blk: {
            const id = std.math.cast(u2, try r.int(u16)) orelse return error.BadValue;
            const off = try r.int(u32);
            // Per-packet LZ4 has no defined offset space; frames carry their own.
            if (try r.int(u8) & 2 != 0) return error.BadValue;
            const n = try r.int(u16);
            break :blk .{ .stream_data = .{ .stream = id, .off = off, .bytes = try r.take(n) } };
        },
        .stream_ack => blk: {
            const id = std.math.cast(u2, try r.int(u16)) orelse return error.BadValue;
            break :blk .{ .stream_ack = .{ .stream = id, .cum = try r.int(u32), .sack = try r.int(u64) } };
        },
    };
    return .{ .conn = conn, .seq = seq, .payload = payload };
}

pub fn encode(buf: []u8, p: Packet) []u8 {
    var w: Writer = .{ .buf = buf };
    w.header(.{ .type = p.payload, .conn = p.conn, .seq = p.seq });
    switch (p.payload) {
        .hello => |h| {
            w.bytes(h.key);
            w.int(u64, h.ts_ms);
            w.bytes(h.nonce);
            w.bytes(h.sig);
            w.int(u64, h.inbox_rev);
            w.int(u16, h.pane);
            w.int(u64, h.pane_gen);
        },
        .welcome => |h| {
            w.bytes(h.key);
            w.int(u64, h.conn);
            w.bytes(h.nonce);
            w.bytes(h.sig);
            w.int(u64, h.server_ms);
        },
        .ping, .pong => |us| w.int(u64, us),
        .term_input => |i| {
            w.int(u16, i.pane);
            w.int(u32, i.seq);
            w.int(u8, i.flags);
            w.int(u16, @intCast(i.bytes.len));
            w.bytes(i.bytes);
        },
        .term_ack => |a| {
            w.int(u16, a.pane);
            w.int(u64, a.gen);
        },
        .term_delta => |d| {
            w.int(u32, d.applied);
            w.bytes(d.frame);
        },
        .term_delta_frag => |f| {
            w.int(u64, f.gen);
            w.int(u8, f.idx);
            w.int(u8, f.total);
            w.bytes(f.chunk);
        },
        .term_sub => |s| {
            w.int(u16, s.pane);
            w.int(u8, @intFromBool(s.keyframe));
        },
        .stream_data => |d| {
            w.int(u16, d.stream);
            w.int(u32, d.off);
            w.int(u8, 0);
            w.int(u16, @intCast(d.bytes.len));
            w.bytes(d.bytes);
        },
        .stream_ack => |a| {
            w.int(u16, a.stream);
            w.int(u32, a.cum);
            w.int(u64, a.sack);
        },
    }
    return w.done();
}

pub const Frame = struct {
    msg: Msg,
    flags: u8,
    req: u16,
    body: []const u8,

    pub const head_len = 8;

    pub fn head(msg: Msg, flags: u8, req: u16, len: usize) [head_len]u8 {
        var b: [head_len]u8 = undefined;
        var w: Writer = .{ .buf = &b };
        w.int(u8, @intFromEnum(msg));
        w.int(u8, flags);
        w.int(u16, req);
        w.int(u32, @intCast(len));
        return b;
    }
};

/// Kaj's 22-byte phone frame header, copied from the contract so this builds
/// without virke's sgtg2 module.
pub const PhoneDeltaHeader = extern struct {
    pane_id: u16 align(1),
    gen: u64 align(1),
    cols: u16 align(1),
    rows: u16 align(1),
    cursor_x: i16 align(1),
    cursor_y: i16 align(1),
    flags: u8,
    app_kind: u8,
    changed_rows: u16 align(1),

    pub const len = 22;
    pub const keyframe: u8 = 1;
    pub const compressed: u8 = 4;

    comptime {
        if (@sizeOf(PhoneDeltaHeader) != len) @compileError("PhoneDeltaHeader is 22 bytes on the wire");
        if (@import("builtin").cpu.arch.endian() != .little) @compileError("little-endian hosts only");
    }

    pub fn read(bytes: []const u8) ?PhoneDeltaHeader {
        if (bytes.len < len) return null;
        return std.mem.bytesToValue(PhoneDeltaHeader, bytes[0..len]);
    }
};
