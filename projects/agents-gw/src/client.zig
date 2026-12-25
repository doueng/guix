//! The phone's end of AMP/1: the simulation, the integration test and
//! `agents-gw ping` drive the server through it.
const std = @import("std");
const amp = @import("amp.zig");
const lz4 = @import("lz4.zig");
const Link = @import("transport.zig").Link;
const peer = @import("peer.zig");

const Allocator = std.mem.Allocator;
const Ed25519 = peer.Ed25519;

/// TERM_DELTA_FRAG chunks of the newest generation, as the phone joins them.
const Joiner = struct {
    gen: u64 = 0,
    total: u8 = 0,
    have: std.StaticBitSet(256) = .empty,
    chunks: [255]std.ArrayList(u8) = @splat(.empty),

    fn add(j: *Joiner, gpa: Allocator, f: amp.Frag) !?[]u8 {
        if (f.gen < j.gen) return null;
        if (f.gen > j.gen or f.total != j.total) {
            j.gen = f.gen;
            j.total = f.total;
            j.have = .empty;
        }
        j.chunks[f.idx].clearRetainingCapacity();
        try j.chunks[f.idx].appendSlice(gpa, f.chunk);
        j.have.set(f.idx);
        if (j.have.count() != j.total) return null;
        j.have = .empty;
        var whole: std.ArrayList(u8) = .empty;
        errdefer whole.deinit(gpa);
        for (j.chunks[0..j.total]) |c| try whole.appendSlice(gpa, c.items);
        return try whole.toOwnedSlice(gpa);
    }
};

pub const Client = struct {
    gpa: Allocator,
    keys: Ed25519.KeyPair,
    server: [32]u8,
    link: Link,
    conn: u64 = 0,
    connected: bool = false,
    next_seq: u32 = 1,
    nonce: [16]u8 = @splat(0),
    hello_due: bool = false,
    ts_ms: u64 = 0,
    ping: ?u64 = null,
    rtt_us: ?u64 = null,
    inbox_rev: u64 = 0,
    pane: u16 = 0,
    gen: u64 = 0,
    applied: u32 = 0,
    sub: ?bool = null,
    ack: ?u64 = null,
    input: ?amp.Input = null,
    rows: std.ArrayList([]u8) = .empty,
    joiner: Joiner = .{},
    /// Sessions that began with empty streams.
    fresh: u32 = 0,

    pub fn deinit(c: *Client) void {
        c.link.deinit();
        for (c.rows.items) |r| c.gpa.free(r);
        c.rows.deinit(c.gpa);
        for (&c.joiner.chunks) |*k| k.deinit(c.gpa);
    }

    /// The app was killed: only its keys are left.
    pub fn forget(c: *Client) void {
        c.link.deinit();
        c.link = .{ .gpa = c.gpa };
        c.conn = 0;
        c.gen = 0;
        c.connected = false;
        c.ack = null;
        c.joiner.gen = 0;
        c.joiner.have = .empty;
    }

    /// Signs a HELLO; data queued under the present conn goes out right behind it.
    pub fn hello(c: *Client, wall_ms: u64, nonce: [16]u8) void {
        c.ts_ms = @max(wall_ms, c.ts_ms + 1);
        c.nonce = nonce;
        c.hello_due = true;
    }

    pub fn poll(c: *Client, now: u64, buf: *[amp.max_packet]u8) !?[]u8 {
        if (c.hello_due) {
            c.hello_due = false;
            const key = c.keys.public_key.toBytes();
            var signed: [56]u8 = undefined;
            var w: amp.Writer = .{ .buf = &signed };
            w.bytes(&key);
            w.int(u64, c.ts_ms);
            w.bytes(&c.nonce);
            const sig = (try c.keys.sign(&signed, null)).toBytes();
            return c.packet(buf, .{ .hello = .{
                .key = &key,
                .ts_ms = c.ts_ms,
                .nonce = &c.nonce,
                .sig = &sig,
                .signed = &signed,
                .inbox_rev = c.inbox_rev,
                .pane = c.pane,
                .pane_gen = c.gen,
            } });
        }
        if (c.conn == 0) return null;
        if (c.ping) |us| {
            c.ping = null;
            return c.packet(buf, .{ .ping = us });
        }
        if (c.sub) |keyframe| {
            c.sub = null;
            return c.packet(buf, .{ .term_sub = .{ .pane = c.pane, .keyframe = keyframe } });
        }
        if (c.ack) |gen| {
            c.ack = null;
            return c.packet(buf, .{ .term_ack = .{ .pane = c.pane, .gen = gen } });
        }
        if (c.input) |i| {
            c.input = null;
            return c.packet(buf, .{ .term_input = i });
        }
        return c.packet(buf, c.link.poll(now) orelse return null);
    }

    fn packet(c: *Client, buf: []u8, payload: amp.Payload) []u8 {
        defer c.next_seq += 1;
        return amp.encode(buf, .{ .conn = c.conn, .seq = c.next_seq, .payload = payload });
    }

    pub fn onDatagram(c: *Client, now: u64, bytes: []const u8) !void {
        const pkt = try amp.decode(bytes);
        if (pkt.payload == .welcome) return c.onWelcome(pkt.payload.welcome);
        if (c.conn == 0 or pkt.conn != c.conn) return;
        switch (pkt.payload) {
            .pong => |us| c.rtt_us = now - us,
            .stream_data => |d| try c.link.onData(d),
            .stream_ack => |a| c.link.onAck(now, a),
            .term_delta => |d| try c.onFrame(d.applied, d.frame),
            .term_delta_frag => |f| if (try c.joiner.add(c.gpa, f)) |whole| {
                defer c.gpa.free(whole);
                if (whole.len < 4) return error.Corrupt;
                try c.onFrame(std.mem.readInt(u32, whole[0..4], .little), whole[4..]);
            },
            else => {},
        }
    }

    fn onWelcome(c: *Client, w: amp.Welcome) !void {
        if (!std.mem.eql(u8, w.key, &c.server) or !std.mem.eql(u8, w.nonce, &c.nonce)) return;
        if (!peer.verify(w.key, w.sig, w.signed)) return error.BadSignature;
        c.connected = true;
        if (w.conn == c.conn) return;
        c.conn = w.conn;
        c.link.deinit();
        c.link = .{ .gpa = c.gpa };
        c.fresh += 1;
    }

    fn onFrame(c: *Client, applied: u32, frame: []const u8) !void {
        const h = amp.PhoneDeltaHeader.read(frame) orelse return error.Corrupt;
        if (h.pane_id != c.pane) return;
        c.applied = @max(c.applied, applied);
        // The ACK for a frame it already has may be the one that was lost.
        c.ack = @max(h.gen, c.gen);
        if (h.gen <= c.gen) return;
        const body = frame[amp.PhoneDeltaHeader.len..];
        const plain = if (h.flags & amp.PhoneDeltaHeader.compressed != 0)
            try lz4.decompress(c.gpa, body, amp.max_body)
        else
            try c.gpa.dupe(u8, body);
        defer c.gpa.free(plain);
        if (h.flags & amp.PhoneDeltaHeader.keyframe != 0) {
            for (c.rows.items) |r| c.gpa.free(r);
            c.rows.clearRetainingCapacity();
            try c.rows.appendNTimes(c.gpa, &.{}, h.rows);
        }
        var r: amp.Reader = .{ .buf = plain };
        for (0..h.changed_rows) |_| {
            const from = r.pos;
            const idx = try r.int(u16);
            for (0..try r.int(u16)) |_| {
                _ = try r.take(10);
                _ = try r.take(try r.int(u16));
            }
            if (idx >= c.rows.items.len) return error.Corrupt;
            const copy = try c.gpa.dupe(u8, plain[from..r.pos]);
            c.gpa.free(c.rows.items[idx]);
            c.rows.items[idx] = copy;
        }
        c.gen = h.gen;
    }
};
