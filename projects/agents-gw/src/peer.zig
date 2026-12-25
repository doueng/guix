//! One pinned phone: its session, its streams, its pane and the commands it ran.
//! Every rule about who may do what is asked of the proved core.
const std = @import("std");
const amp = @import("amp.zig");
const core = @import("amp_session_malm");
const Link = @import("transport.zig").Link;
const Screen = @import("screen.zig").Screen;

const Allocator = std.mem.Allocator;
pub const Ed25519 = std.crypto.sign.Ed25519;

/// A phone in a pocket hears nothing: stop sending until it speaks again.
const silent_after = 20 * std.time.us_per_s;

/// A socket address as the kernel gave it.
pub const Addr = struct {
    bytes: [28]u8 align(8) = @splat(0),
    len: u8 = 0,

    pub fn eql(a: Addr, b: Addr) bool {
        return a.len == b.len and std.mem.eql(u8, a.bytes[0..a.len], b.bytes[0..b.len]);
    }
};

pub const Event = union(enum) {
    /// A phone is here; fresh means its streams start from zero.
    hello: struct { fresh: bool, inbox_rev: u64, pane: u16 },
    input: amp.Input,
    sub: struct { pane: u16, keyframe: bool },
    /// Frames may be waiting in link.receive.
    stream: u2,
};

/// The reply of a command that ran, kept for the phone that asks again.
const Done = struct {
    msg: amp.Msg = .decide_ack,
    flags: u8 = 0,
    body: ?[]u8 = null,
    /// The request to answer once the command ends, and the session it came in.
    req: u16 = 0,
    conn: u64 = 0,
    /// Who runs it, so that a late answer cannot land on the slot's next command.
    ticket: u16 = 0,
};

pub const Commands = struct {
    const banks = 8;
    rings: [banks]core.DedupRing = @splat(.{}),
    done: [banks][core.dedup_cap]Done = @splat(@splat(.{})),

    pub const Slot = struct { bank: u3, index: u4 };
    pub const Claim = union(enum) { run: Slot, seen: Slot, invalid };

    pub fn claim(c: *Commands, gpa: Allocator, id: []const u8, req: u16) Claim {
        if (id.len == 0 or id.len > 128) return .invalid;
        var digest: [16]u8 = undefined;
        std.crypto.hash.Blake3.hash(id, &digest, .{});
        const lo = std.mem.readInt(u64, digest[0..8], .little);
        const hi = std.mem.readInt(u64, digest[8..16], .little);
        const bank: u3 = @truncate(lo);
        const ring = &c.rings[bank];
        const at = core.dedup_claim(ring, lo, hi);
        if (at < core.dedup_cap) {
            const d = &c.done[bank][at];
            if (d.body) |b| gpa.free(b);
            d.* = .{ .req = req };
            return .{ .run = .{ .bank = bank, .index = @intCast(at) } };
        }
        const old = core.dedup_find(ring, lo, hi);
        if (old >= core.dedup_cap) return .invalid;
        c.done[bank][old].req = req;
        return .{ .seen = .{ .bank = bank, .index = @intCast(old) } };
    }

    pub fn get(c: *Commands, s: Slot) *Done {
        return &c.done[s.bank][s.index];
    }

    pub fn deinit(c: *Commands, gpa: Allocator) void {
        for (&c.done) |*bank| for (bank) |*d| if (d.body) |b| gpa.free(b);
    }
};

pub const Peer = struct {
    gpa: Allocator,
    key: [32]u8,
    session: core.Peer,
    link: Link,
    screen: Screen,
    commands: Commands = .{},
    addr: ?Addr = null,
    next_seq: u32 = 1,
    heard: u64 = 0,
    pong: ?u64 = null,
    welcome: ?[16]u8 = null,

    /// boot_ms bars every HELLO signed before this process started, which the
    /// replay clock of an earlier process would have refused.
    pub fn init(gpa: Allocator, key: [32]u8, boot_ms: u64) Peer {
        return .{
            .gpa = gpa,
            .key = key,
            .session = .{ .last_ts = boot_ms },
            .link = .{ .gpa = gpa },
            // Microseconds outrun frames, so the count grows across restarts too.
            .screen = .{ .gpa = gpa, .frame_id = boot_ms * 1000 },
        };
    }

    pub fn deinit(p: *Peer) void {
        p.link.deinit();
        p.screen.deinit();
        p.commands.deinit(p.gpa);
    }

    pub fn live(p: *const Peer, now: u64) bool {
        return p.session.authed and p.addr != null and now - p.heard < silent_after;
    }

    pub const Clock = struct { us: u64, wall_ms: u64, fresh_conn: u64 };

    pub fn onHello(p: *Peer, clock: Clock, from: Addr, seq: u32, asked: u64, h: amp.Hello) ?Event {
        const lo = std.mem.readInt(u64, h.nonce[0..8], .little);
        const hi = std.mem.readInt(u64, h.nonce[8..16], .little);
        if (!core.hello_worth_verifying(&p.session, clock.wall_ms, h.ts_ms, lo, hi)) return null;
        const signed = verify(h.key, h.sig, h.signed);
        const verdict = core.on_hello(&p.session, signed, clock.wall_ms, h.ts_ms, lo, hi, asked, clock.fresh_conn, seq);
        if (verdict == core.hello_reject) return null;
        p.welcome = h.nonce.*;
        // A copied HELLO is answered at the address the session already has.
        if (verdict == core.hello_repeat) return null;
        p.addr = from;
        p.hear(clock.us);
        if (verdict == core.hello_new) {
            p.link.deinit();
            p.link = .{ .gpa = p.gpa };
            p.next_seq = 1;
        }
        p.screen.resumeAt(h.pane, h.pane_gen);
        return .{ .hello = .{ .fresh = verdict == core.hello_new, .inbox_rev = h.inbox_rev, .pane = h.pane } };
    }

    pub fn onPacket(p: *Peer, now: u64, from: Addr, pkt: amp.Packet) !?Event {
        switch (core.on_packet(&p.session, pkt.conn, pkt.seq)) {
            core.packet_drop => return null,
            core.packet_migrate => p.addr = from,
            else => {},
        }
        p.hear(now);
        switch (pkt.payload) {
            .ping => |us| p.pong = us,
            .term_input => |i| {
                if (p.screen.pane == i.pane) p.screen.onInput(i.seq);
                return .{ .input = i };
            },
            .term_sub => |s| return .{ .sub = .{ .pane = s.pane, .keyframe = s.keyframe } },
            .term_ack => |a| if (p.screen.pane == a.pane) {
                if (p.screen.acked(now, a.gen)) |us| p.link.rtt.sample(us);
            },
            .stream_data => |d| {
                try p.link.onData(d);
                return .{ .stream = d.stream };
            },
            .stream_ack => |a| p.link.onAck(now, a),
            .hello, .welcome, .pong, .term_delta, .term_delta_frag => {},
        }
        return null;
    }

    /// Ends the session: the phone hears nothing and starts another.
    pub fn hangUp(p: *Peer) void {
        p.session.authed = false;
        p.addr = null;
    }

    fn hear(p: *Peer, now: u64) void {
        if (now - p.heard > std.time.us_per_s) p.link.wake();
        p.heard = now;
    }

    /// The next datagram for p.addr, or null when there is nothing to send now.
    pub fn poll(p: *Peer, now: u64, wall_ms: u64, server: *const Ed25519.KeyPair, buf: *[amp.max_packet]u8) !?[]u8 {
        if (!p.live(now)) return null;
        if (p.welcome) |nonce| {
            p.welcome = null;
            return try p.buildWelcome(wall_ms, server, &nonce, buf);
        }
        const payload: amp.Payload = if (p.pong) |us| blk: {
            p.pong = null;
            break :blk .{ .pong = us };
        } else if (try p.screen.poll(now, p.link.rtt.timeout())) |t|
            t
        else
            p.link.poll(now) orelse return null;
        return amp.encode(buf, .{ .conn = p.session.conn_id, .seq = p.takeSeq(), .payload = payload });
    }

    pub fn deadline(p: *Peer, now: u64) ?u64 {
        if (!p.live(now)) return null;
        const a = p.screen.deadline(p.link.rtt.timeout()) orelse return p.link.deadline();
        return @min(a, p.link.deadline() orelse a);
    }

    fn takeSeq(p: *Peer) u32 {
        defer p.next_seq +%= 1;
        return p.next_seq;
    }

    fn buildWelcome(p: *Peer, wall_ms: u64, server: *const Ed25519.KeyPair, nonce: *const [16]u8, buf: *[amp.max_packet]u8) ![]u8 {
        const key = server.public_key.toBytes();
        var signed: [56]u8 = undefined;
        var w: amp.Writer = .{ .buf = &signed };
        w.bytes(&key);
        w.int(u64, p.session.conn_id);
        w.bytes(nonce);
        const sig = (try server.sign(&signed, null)).toBytes();
        return amp.encode(buf, .{ .conn = p.session.conn_id, .seq = p.takeSeq(), .payload = .{ .welcome = .{
            .key = &key,
            .conn = p.session.conn_id,
            .nonce = nonce,
            .sig = &sig,
            .signed = &signed,
            .server_ms = wall_ms,
        } } });
    }
};

pub fn verify(key: *const [32]u8, sig: *const [64]u8, message: []const u8) bool {
    const k = Ed25519.PublicKey.fromBytes(key.*) catch return false;
    Ed25519.Signature.fromBytes(sig.*).verify(message, k) catch return false;
    return true;
}

pub const Routed = struct { peer: *Peer, event: Event };

/// Gives a datagram to the phone it names. Anything malformed, unknown or
/// refused is dropped without an answer, so the port looks closed.
pub fn dispatch(peers: []Peer, clock: Peer.Clock, from: Addr, bytes: []const u8) !?Routed {
    const pkt = amp.decode(bytes) catch return null;
    for (peers) |*p| {
        const event = switch (pkt.payload) {
            .hello => |h| if (std.mem.eql(u8, h.key, &p.key)) p.onHello(clock, from, pkt.seq, pkt.conn, h) else continue,
            else => if (p.session.authed and pkt.conn == p.session.conn_id) try p.onPacket(clock.us, from, pkt) else continue,
        };
        return .{ .peer = p, .event = event orelse return null };
    }
    return null;
}
