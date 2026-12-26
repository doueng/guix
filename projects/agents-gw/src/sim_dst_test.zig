//! Runs the gateway's own session, transport and screen code against the phone's
//! end over a simulated network, on virtual time. Each seed draws its own fault
//! rates and workload. A failing seed prints itself; replay with AMP_SIM_SEED.
const std = @import("std");
const amp = @import("amp.zig");
const lz4 = @import("lz4.zig");
const peer = @import("peer.zig");
const Client = @import("client.zig").Client;
const Header = amp.PhoneDeltaHeader;

const gpa = std.testing.allocator;
const ms = std.time.us_per_ms;
const pane = 7;
const seeds = 400;

const Reach = struct {
    dropped: u64 = 0,
    overtaken: u64 = 0,
    migrated: u64 = 0,
    resumed: u64 = 0,
    cold_starts: u64 = 0,
    early_data: u64 = 0,
    welcome_repeated: u64 = 0,
    copies_refused: u64 = 0,
    forgeries_refused: u64 = 0,
    retransmits: u64 = 0,
    fragments: u64 = 0,
    compressed_frames: u64 = 0,
    keyframes: u64 = 0,
    term_window_full: u64 = 0,
    term_lost: u64 = 0,
    commands_retried: u64 = 0,
    keys_confirmed: u64 = 0,
    long_drop: u64 = 0,
};

const Datagram = struct {
    at: u64,
    n: u64,
    to_server: bool,
    from: peer.Addr,
    copy: bool,
    len: u16,
    bytes: [amp.max_packet]u8,
};

const Command = struct { id: u32, ran: u32 = 0, acked: bool = false };

/// Drawn per seed, so some runs are all loss and others all churn.
const Config = struct {
    drop: u8,
    dup: u8,
    copy: u8,
    latency: u64,
    jitter: u64,
    steps: u32,
    weights: [8]u8,
    cols: u16,
    rows: u16,

    fn draw(r: std.Random) Config {
        var c: Config = .{
            .drop = if (r.boolean()) r.uintAtMost(u8, 30) else 0,
            .dup = if (r.boolean()) r.uintAtMost(u8, 20) else 0,
            .copy = if (r.boolean()) r.uintAtMost(u8, 10) else 0,
            .latency = r.intRangeAtMost(u64, 1, 60) * ms,
            .jitter = if (r.boolean()) r.uintAtMost(u64, 40 * ms) else 0,
            .steps = r.intRangeAtMost(u32, 20, 150),
            .weights = undefined,
            .cols = r.intRangeAtMost(u16, 1, 120),
            .rows = r.intRangeAtMost(u16, 1, 40),
        };
        for (&c.weights) |*w| w.* = if (r.uintLessThan(u8, 3) == 0) 0 else r.intRangeAtMost(u8, 1, 10);
        c.weights[0] = @max(c.weights[0], 1);
        return c;
    }
};

const Sim = struct {
    rng: std.Random.DefaultPrng,
    cfg: Config,
    now: u64 = 5_000 * ms,
    sent: u64 = 0,
    net: std.ArrayList(*Datagram) = .empty,
    peers: [1]peer.Peer,
    server_keys: peer.Ed25519.KeyPair,
    client: Client,
    home: peer.Addr,
    network: u16 = 1,
    reach: *Reach,
    last_arrival: [2]u64 = @splat(0),

    // The pane as Kaj has it, and a digest of it at every generation.
    grid: std.ArrayList([]u8) = .empty,
    gen: u64 = 1,
    checked_gen: u64 = 0,
    digests: std.ArrayList(u64) = .empty,
    cols: u16,
    kaj_applied: u32 = 0,
    key: u32 = 0,

    commands: std.ArrayList(Command) = .empty,
    pushed: u32 = 0,
    pushes_seen: u32 = 0,
    uploaded: u32 = 0,
    uploads_seen: u32 = 0,
    next_ping: u64 = 0,
    next_hello: u64 = 0,

    const evil: peer.Addr = addr(999);
    const forged_seq = 0xFFFF_FFFF;

    /// A HELLO naming the phone's public key, newer than any it signed.
    fn forge(s: *Sim) !void {
        var forger = s.client;
        forger.keys = try peer.Ed25519.KeyPair.generateDeterministic(@splat(9));
        var buf: [amp.max_packet]u8 = undefined;
        forger.ts_ms = s.wall() + 50;
        forger.hello_due = true;
        forger.next_seq = forged_seq - 1;
        const bytes = (try forger.poll(s.now, &buf)).?;
        bytes[12..16].* = @splat(0xFF);
        bytes[amp.header_len..][0..32].* = s.client.keys.public_key.toBytes();
        try s.enqueue(true, evil, true, bytes, s.cfg.latency);
    }

    fn addr(n: u16) peer.Addr {
        var a: peer.Addr = .{ .len = 16 };
        std.mem.writeInt(u16, a.bytes[2..4], n, .little);
        return a;
    }

    fn wall(s: *const Sim) u64 {
        return 1_700_000_000_000 + s.now / ms;
    }

    fn random(s: *Sim) std.Random {
        return s.rng.random();
    }

    fn chance(s: *Sim, percent: u8) bool {
        return s.random().uintLessThan(u8, 100) < percent;
    }

    fn init(seed: u64, reach: *Reach) !Sim {
        var rng: std.Random.DefaultPrng = .init(seed);
        const cfg: Config = .draw(rng.random());
        var key: [2][32]u8 = undefined;
        rng.random().bytes(std.mem.asBytes(&key));
        const client_keys = try peer.Ed25519.KeyPair.generateDeterministic(key[0]);
        const server_keys = try peer.Ed25519.KeyPair.generateDeterministic(key[1]);
        return .{
            .rng = rng,
            .cfg = cfg,
            .cols = cfg.cols,
            .reach = reach,
            .home = addr(1),
            .server_keys = server_keys,
            .peers = .{.init(gpa, client_keys.public_key.toBytes(), 1)},
            .client = .{
                .gpa = gpa,
                .keys = client_keys,
                .server = server_keys.public_key.toBytes(),
                .link = .{ .gpa = gpa },
                .pane = pane,
            },
        };
    }

    fn deinit(s: *Sim) void {
        for (s.net.items) |d| gpa.destroy(d);
        s.net.deinit(gpa);
        for (s.grid.items) |r| gpa.free(r);
        s.grid.deinit(gpa);
        s.digests.deinit(gpa);
        s.commands.deinit(gpa);
        s.peers[0].deinit();
        s.client.deinit();
    }

    fn drawRow(s: *Sim, i: usize) !void {
        const r = s.random();
        var row: std.ArrayList(u8) = .empty;
        const runs = r.uintAtMost(u16, s.cols);
        var head: [4]u8 = undefined;
        std.mem.writeInt(u16, head[0..2], @intCast(i), .little);
        std.mem.writeInt(u16, head[2..4], runs, .little);
        try row.appendSlice(gpa, &head);
        for (0..runs) |_| {
            var cell: [12]u8 = undefined;
            r.bytes(&cell);
            const text = "some text"[0..r.uintAtMost(usize, 9)];
            std.mem.writeInt(u16, cell[10..12], @intCast(text.len), .little);
            try row.appendSlice(gpa, &cell);
            try row.appendSlice(gpa, text);
        }
        gpa.free(s.grid.items[i]);
        s.grid.items[i] = try row.toOwnedSlice(gpa);
    }

    fn digest(rows: []const []u8) u64 {
        var h: std.hash.Wyhash = .init(rows.len);
        for (rows) |r| h.update(r);
        return h.final();
    }

    /// Hands the gateway a Kaj frame with the rows in mask.
    fn publish(s: *Sim, key: bool, changed: []const bool) !void {
        var h = std.mem.zeroes(Header);
        h.pane_id = pane;
        h.gen = s.gen;
        h.cols = s.cols;
        h.rows = @intCast(s.grid.items.len);
        h.flags = if (key) Header.keyframe else 0;
        var body: std.ArrayList(u8) = .empty;
        defer body.deinit(gpa);
        for (s.grid.items, changed) |row, c| {
            if (!c and !key) continue;
            h.changed_rows += 1;
            try body.appendSlice(gpa, row);
        }
        const whole = try std.mem.concat(gpa, u8, &.{ std.mem.asBytes(&h), body.items });
        defer gpa.free(whole);
        while (s.digests.items.len <= s.gen) try s.digests.append(gpa, 0);
        s.digests.items[s.gen] = digest(s.grid.items);
        try s.peers[0].screen.apply(whole, s.kaj_applied);
    }

    fn resize(s: *Sim, rows: u16, cols: u16) !void {
        for (s.grid.items) |r| gpa.free(r);
        s.grid.clearRetainingCapacity();
        s.cols = cols;
        for (0..rows) |i| {
            try s.grid.append(gpa, &.{});
            try s.drawRow(i);
        }
        s.gen += 1;
        const all: [512]bool = @splat(true);
        try s.publish(true, all[0..rows]);
    }

    fn mutate(s: *Sim) !void {
        var changed: [512]bool = @splat(false);
        for (0..s.random().intRangeAtMost(usize, 1, s.grid.items.len)) |_| {
            const i = s.random().uintLessThan(usize, s.grid.items.len);
            changed[i] = true;
            try s.drawRow(i);
        }
        s.gen += s.random().intRangeAtMost(u64, 1, 3);
        try s.publish(false, changed[0..s.grid.items.len]);
    }

    fn transmit(s: *Sim, to_server: bool, bytes: []const u8) !void {
        const copies: usize = if (s.chance(s.cfg.dup)) 2 else 1;
        for (0..copies) |_| {
            if (s.chance(s.cfg.drop)) {
                s.reach.dropped += 1;
                if (s.cfg.drop >= 25) s.reach.long_drop += 1;
                continue;
            }
            const late = if (s.cfg.jitter == 0) 0 else s.random().uintAtMost(u64, s.cfg.jitter);
            try s.enqueue(to_server, s.home, false, bytes, s.cfg.latency + late);
        }
    }

    fn enqueue(s: *Sim, to_server: bool, from: peer.Addr, copy: bool, bytes: []const u8, delay: u64) !void {
        const d = try gpa.create(Datagram);
        errdefer gpa.destroy(d);
        s.sent += 1;
        d.* = .{ .at = s.now + delay, .n = s.sent, .to_server = to_server, .from = from, .copy = copy, .len = @intCast(bytes.len), .bytes = undefined };
        @memcpy(d.bytes[0..bytes.len], bytes);
        try s.net.append(gpa, d);
    }

    fn flush(s: *Sim) !void {
        var buf: [amp.max_packet]u8 = undefined;
        const p = &s.peers[0];
        while (try s.client.poll(s.now, &buf)) |b| try s.transmit(true, b);
        while (true) {
            const before = p.screen.window;
            const b = try p.poll(s.now, s.wall(), &s.server_keys, &buf) orelse break;
            try std.testing.expect(p.screen.window.in_flight <= 2);
            if (p.screen.window.in_flight == 2) s.reach.term_window_full += 1;
            if (before.in_flight > 0 and p.screen.window.in_flight == 1 and p.screen.resent) s.reach.term_lost += 1;
            const pkt = try amp.decode(b);
            if (pkt.payload == .term_delta_frag) s.reach.fragments += 1;
            if (pkt.payload == .term_delta) {
                const h = Header.read(pkt.payload.term_delta.frame).?;
                if (h.flags & Header.compressed != 0) s.reach.compressed_frames += 1;
                if (h.flags & Header.keyframe != 0) s.reach.keyframes += 1;
            }
            // The gateway answers only an address the phone has really used.
            try std.testing.expect(!p.addr.?.eql(evil));
            // An address the phone has left is a black hole.
            if (p.addr.?.eql(s.home)) try s.transmit(false, b);
        }
    }

    fn deliver(s: *Sim, d: *Datagram) !void {
        const side = @intFromBool(d.to_server);
        if (d.n < s.last_arrival[side]) s.reach.overtaken += 1;
        s.last_arrival[side] = @max(d.n, s.last_arrival[side]);
        const bytes = d.bytes[0..d.len];
        if (!d.to_server) return s.client.onDatagram(s.now, bytes);
        const p = &s.peers[0];
        const addr_before = p.addr;
        const conn_before = p.session.conn_id;
        const clock: peer.Peer.Clock = .{ .us = s.now, .wall_ms = s.wall(), .fresh_conn = s.random().int(u64) | 1 };
        const pkt = try amp.decode(bytes);
        const routed = try peer.dispatch(&s.peers, clock, d.from, bytes);
        if (d.copy) {
            try std.testing.expectEqual(conn_before, p.session.conn_id);
            try std.testing.expectEqual(addr_before, p.addr);
            if (pkt.payload == .hello and pkt.seq == forged_seq) {
                s.reach.forgeries_refused += 1;
            } else s.reach.copies_refused += 1;
            return;
        }
        if (addr_before) |a| if (!a.eql(p.addr.?) and conn_before == p.session.conn_id) {
            s.reach.migrated += 1;
        };
        if (pkt.payload == .hello and routed == null and p.welcome != null) s.reach.welcome_repeated += 1;
        if (pkt.payload == .stream_data and routed != null and !s.client.connected) s.reach.early_data += 1;
        // Only what already arrived is copied: whoever holds a packet the
        // gateway has not seen holds the conn_id, which is the session.
        if (s.chance(s.cfg.copy)) try s.enqueue(true, evil, true, bytes, s.random().uintAtMost(u64, 2000 * ms));
        const event = (routed orelse return).event;
        switch (event) {
            .hello => |h| {
                if (h.fresh) {
                    s.pushed = 0;
                    s.uploads_seen = 0;
                } else s.reach.resumed += 1;
            },
            .input => |i| if (i.seq > s.kaj_applied) {
                try std.testing.expectEqual(s.kaj_applied + 1, i.seq);
                s.kaj_applied = i.seq;
                const none: [512]bool = @splat(false);
                try s.publish(false, none[0..s.grid.items.len]);
            },
            .sub => {},
            .stream => |id| while (try p.link.receive(id)) |f| {
                defer gpa.free(f.body);
                if (id == 0) try s.run(p, f) else {
                    try s.checkBody(f, p.session.conn_id, s.uploads_seen);
                    s.uploads_seen += 1;
                }
            },
        }
    }

    fn run(s: *Sim, p: *peer.Peer, f: amp.Frame) !void {
        const id = std.mem.readInt(u32, f.body[0..4], .little);
        switch (p.commands.claim(gpa, f.body, f.req)) {
            .run => |slot| {
                s.commands.items[id].ran += 1;
                p.commands.get(slot).body = try gpa.dupe(u8, f.body);
            },
            .seen => s.reach.commands_retried += 1,
            .invalid => return error.TestUnexpectedResult,
        }
        try std.testing.expect(s.commands.items[id].ran <= 1);
        try p.link.send(0, .decide_ack, amp.flag_final, f.req, f.body);
    }

    /// A body the other end can recompute from the session and its number.
    fn makeBody(conn: u64, n: u32) ![]u8 {
        var rng: std.Random.DefaultPrng = .init(conn ^ n);
        const r = rng.random();
        const len = if (r.uintLessThan(u8, 6) == 0) r.uintAtMost(usize, 90_000) else r.uintAtMost(usize, 3000);
        const body = try gpa.alloc(u8, len);
        if (r.boolean()) r.bytes(body) else for (body) |*b| {
            b.* = "abcd"[r.uintLessThan(usize, 4)];
        }
        return body;
    }

    fn checkBody(_: *Sim, f: amp.Frame, conn: u64, n: u32) !void {
        const want = try makeBody(conn, n);
        defer gpa.free(want);
        try std.testing.expectEqual(@as(u16, @truncate(n)), f.req);
        try std.testing.expectEqualSlices(u8, want, f.body);
    }

    fn issue(s: *Sim, id: u32) !void {
        try s.client.link.send(0, .decide_cmd, 0, @truncate(id), std.mem.asBytes(&id));
    }

    fn clientReads(s: *Sim) !void {
        const c = &s.client;
        for (0..4) |i| while (try c.link.receive(@intCast(i))) |f| {
            defer gpa.free(f.body);
            if (i == 0) {
                s.commands.items[std.mem.readInt(u32, f.body[0..4], .little)].acked = true;
            } else {
                try s.checkBody(f, c.conn, s.pushes_seen);
                s.pushes_seen += 1;
            }
        };
        // Whatever was lost on the way, a frame shown is a frame Kaj drew.
        if (c.gen != 0 and c.gen != s.checked_gen) {
            try std.testing.expectEqual(s.digests.items[c.gen], digest(c.rows.items));
            s.checked_gen = c.gen;
        }
    }

    fn clientTimers(s: *Sim) !void {
        const c = &s.client;
        if (!c.connected and s.now >= s.next_hello) {
            var nonce: [16]u8 = undefined;
            s.random().bytes(&nonce);
            c.hello(s.wall(), nonce);
            s.next_hello = s.now + 400 * ms;
        }
        if (s.now >= s.next_ping) {
            c.ping = s.now;
            // An unconfirmed key goes out again, as the phone's predictor does.
            if (s.key > c.applied) c.input = .{ .pane = pane, .seq = c.applied + 1, .flags = 0, .bytes = "x" };
            s.next_ping = s.now + 300 * ms;
        }
    }

    fn act(s: *Sim) !void {
        const c = &s.client;
        const p = &s.peers[0];
        var total: u32 = 0;
        for (s.cfg.weights) |w| total += w;
        var pick = s.random().uintLessThan(u32, total);
        const action = for (s.cfg.weights, 0..) |w, i| {
            if (pick < w) break i;
            pick -= w;
        } else unreachable;
        switch (action) {
            0 => try s.mutate(),
            1 => {
                const id: u32 = @intCast(s.commands.items.len);
                try s.commands.append(gpa, .{ .id = id });
                try s.issue(id);
            },
            2 => if (s.commands.items.len > 0) {
                // Recent ones: the phone retries what it has not seen settle.
                const back = s.random().uintLessThan(usize, @min(s.commands.items.len, 8));
                try s.issue(@intCast(s.commands.items.len - 1 - back));
            },
            3 => if (p.session.authed) {
                const body = try makeBody(p.session.conn_id, s.pushed);
                defer gpa.free(body);
                try p.link.send(1, .transcript_delta, 0, @truncate(s.pushed), body);
                s.pushed += 1;
            },
            4 => if (c.conn != 0) {
                const body = try makeBody(c.conn, s.uploaded);
                defer gpa.free(body);
                try c.link.send(2, .session_send, 0, @truncate(s.uploaded), body);
                s.uploaded += 1;
            },
            5 => {
                s.network += 1;
                s.home = addr(s.network);
                if (s.random().boolean()) {
                    c.connected = false;
                    s.next_hello = s.now;
                }
            },
            6 => {
                // The app was killed: it knows its keys and unsettled commands only.
                s.reach.cold_starts += 1;
                c.forget();
                s.next_hello = s.now;
            },
            7 => if (s.random().boolean()) {
                s.key += 1;
                c.input = .{ .pane = pane, .seq = c.applied + 1, .flags = 0, .bytes = "x" };
            } else try s.resize(s.random().intRangeAtMost(u16, 1, 40), s.random().intRangeAtMost(u16, 1, 120)),
            else => unreachable,
        }
    }

    fn advance(s: *Sim, until: u64) !void {
        var turns: u32 = 0;
        while (true) : (turns += 1) {
            if (turns > 200_000) return error.TestLivelock;
            const fresh = s.client.fresh;
            try s.clientTimers();
            try s.flush();
            var next = @min(until, s.next_ping);
            if (!s.client.connected) next = @min(next, s.next_hello);
            if (s.peers[0].deadline(s.now)) |t| next = @min(next, t);
            if (s.client.link.deadline()) |t| next = @min(next, t);
            var first: ?usize = null;
            for (s.net.items, 0..) |d, i| {
                if (d.at > next or (first != null and d.n > s.net.items[first.?].n and d.at == next)) continue;
                next = d.at;
                first = i;
            }
            s.now = @max(s.now, next);
            if (first) |i| {
                const d = s.net.swapRemove(i);
                defer gpa.destroy(d);
                try s.deliver(d);
                if (s.client.fresh != fresh) {
                    s.pushes_seen = 0;
                    s.uploaded = 0;
                    for (s.commands.items) |c| if (!c.acked) try s.issue(c.id);
                }
                try s.clientReads();
            } else if (s.now >= until) return;
        }
    }

    fn settled(s: *Sim) bool {
        for (s.commands.items) |c| if (!c.acked) return false;
        return s.client.gen == s.gen and s.pushes_seen == s.pushed and s.uploads_seen == s.uploaded and
            s.client.connected and s.client.applied == s.key;
    }

    fn play(s: *Sim) !void {
        try s.peersWatch();
        for (0..s.cfg.steps) |_| {
            try s.act();
            if (s.chance(s.cfg.copy)) try s.forge();
            try s.advance(s.now + s.random().uintAtMost(u64, 120 * ms));
        }
        // The network heals: everything promised arrives, and soon.
        s.cfg.drop = 0;
        const healed = s.now;
        errdefer std.debug.print("gen {d}/{d} pushes {d}/{d} uploads {d}/{d} keys {d}/{d} connected {} window {any}\n", .{
            s.client.gen,     s.gen,        s.pushes_seen,    s.pushed, s.uploads_seen,
            s.uploaded,       s.client.applied, s.key,        s.client.connected, s.peers[0].screen.window,
        });
        while (!s.settled()) {
            if (s.now - healed > 30_000 * ms) return error.TestNeverSettled;
            try s.advance(s.now + 100 * ms);
        }
        for (s.commands.items) |c| try std.testing.expectEqual(1, c.ran);
        s.reach.keys_confirmed += s.key;
        s.reach.retransmits += s.peers[0].link.retransmits + s.client.link.retransmits;
    }

    fn peersWatch(s: *Sim) !void {
        s.peers[0].screen.reset(pane);
        try s.resize(s.cfg.rows, s.cfg.cols);
    }
};

test "an AMP/1 session keeps its promises over a hostile network" {
    var reach: Reach = .{};
    const only = envSeed();
    const first = only orelse 0;
    const last = if (only) |n| n + 1 else seeds;
    for (first..last) |seed| {
        errdefer std.debug.print("replay: AMP_SIM_SEED={d}\n", .{seed});
        var sim: Sim = try .init(seed, &reach);
        defer sim.deinit();
        try sim.play();
    }
    if (only != null) return;
    inline for (comptime std.meta.fieldNames(Reach)) |name| {
        errdefer std.debug.print("never reached: {s} ({any})\n", .{ name, reach });
        try std.testing.expect(@field(reach, name) >= 20);
    }
}

fn envSeed() ?u64 {
    const text = std.testing.environ.getPosix("AMP_SIM_SEED") orelse return null;
    return std.fmt.parseInt(u64, text, 10) catch null;
}

test "LZ4 gives back every input and never reads or grows past its bounds" {
    var rng: std.Random.DefaultPrng = .init(4);
    const r = rng.random();
    var shrunk: u32 = 0;
    var refused: u32 = 0;
    for (0..3000) |_| {
        const src = try gpa.alloc(u8, r.uintAtMost(usize, if (r.uintLessThan(u8, 20) == 0) 200_000 else 400));
        defer gpa.free(src);
        const letters = r.intRangeAtMost(u16, 1, 256);
        const stretch = r.intRangeAtMost(usize, 1, 600);
        for (src, 0..) |*b, i| b.* = if (i % stretch != 0 and i > 0) src[i - 1] else @truncate(r.uintLessThan(u16, letters));
        const dst = try gpa.alloc(u8, src.len + src.len / 255 + 16);
        defer gpa.free(dst);
        const block = lz4.compress(src, dst).?;
        const back = try lz4.decompress(gpa, block, src.len);
        defer gpa.free(back);
        try std.testing.expectEqualSlices(u8, src, back);
        if (block.len < src.len) shrunk += 1;
        if (src.len > 0) try std.testing.expectError(error.TooLarge, lz4.decompress(gpa, block, src.len - 1));
        block[r.uintLessThan(usize, block.len)] ^= @as(u8, 1) << r.int(u3);
        const cut = block[0..r.uintAtMost(usize, block.len)];
        if (lz4.decompress(gpa, cut, src.len)) |b| gpa.free(b) else |_| refused += 1;
    }
    try std.testing.expect(shrunk > 100 and refused > 100);
}

test "a stream is delivered whole however the sender cuts, repeats and reorders it" {
    const Link = @import("transport.zig").Link;
    var rng: std.Random.DefaultPrng = .init(11);
    const r = rng.random();
    var straddled: u32 = 0;
    var sacked: u32 = 0;
    for (0..300) |_| {
        const text = try gpa.alloc(u8, r.intRangeAtMost(usize, 1, 40_000));
        defer gpa.free(text);
        r.bytes(text);
        const have = try gpa.alloc(u8, text.len);
        defer gpa.free(have);
        @memset(have, 0);
        var link: Link = .{ .gpa = gpa };
        defer link.deinit();
        const x = &link.streams[1].rx;
        var checked: usize = 0;
        const reach_ahead = r.intRangeAtMost(usize, 1, 70_000);
        const longest = r.intRangeAtMost(usize, 1, amp.max_segment);
        while (x.span.nxt < text.len) {
            const back = r.uintAtMost(usize, @min(x.span.nxt, 2000));
            const off = if (r.uintLessThan(u8, 4) == 0) x.span.nxt - back else @min(x.span.nxt + r.uintLessThan(usize, reach_ahead), text.len - 1);
            const len = r.intRangeAtMost(usize, 1, @min(longest, text.len - off));
            const nxt = x.span.nxt;
            if (off < nxt and off + len > nxt) straddled += 1;
            try link.onData(.{ .stream = 1, .off = @intCast(off), .bytes = text[off..][0..len] });
            @memset(have[off..][0..len], 1);
            const ack = link.poll(0).?.stream_ack;
            try std.testing.expectEqual(ack.cum, x.ready.items.len);
            try std.testing.expectEqualSlices(u8, text[checked..ack.cum], x.ready.items[checked..]);
            // The ACK claims nothing that never arrived.
            try std.testing.expect(std.mem.indexOfScalar(u8, have[checked..ack.cum], 0) == null);
            checked = ack.cum;
            for (0..64) |bit| if (ack.sack >> @intCast(bit) & 1 != 0) {
                sacked += 1;
                const from = ack.cum + bit * amp.max_segment;
                try std.testing.expect(std.mem.indexOfScalar(u8, have[from..][0..amp.max_segment], 0) == null);
            };
        }
    }
    try std.testing.expect(straddled > 1000 and sacked > 1000);
}
