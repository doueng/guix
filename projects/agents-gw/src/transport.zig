//! Four reliable byte streams over datagrams, and the frames inside them.
//! No sockets and no clock: callers pass the time and send what poll returns,
//! so the simulation runs exactly this code. Both ends of AMP/1 use a Link.
const std = @import("std");
const amp = @import("amp.zig");
const lz4 = @import("lz4.zig");
const core = @import("amp_session_malm");

const Allocator = std.mem.Allocator;
const slot = amp.max_segment;
const max_segments = 64;
/// How far past the next expected byte a receiver keeps data.
const window = max_segments * slot;
const ms = std.time.us_per_ms;

pub const Rtt = struct {
    srtt: u64 = 0,
    vari: u64 = 0,

    pub fn sample(r: *Rtt, us: u64) void {
        if (r.srtt == 0) {
            r.srtt = @max(us, 1);
            r.vari = us / 2;
            return;
        }
        const diff = if (us > r.srtt) us - r.srtt else r.srtt - us;
        r.vari = (3 * r.vari + diff) / 4;
        r.srtt = @max((7 * r.srtt + us) / 8, 1);
    }

    pub fn timeout(r: *const Rtt) u64 {
        if (r.srtt == 0) return 250 * ms;
        return std.math.clamp(r.srtt + 4 * r.vari + 5 * ms, 25 * ms, 2000 * ms);
    }
};

const Segment = struct {
    off: u32,
    len: u16,
    tries: u8 = 0,
    sacked: bool = false,
    lost: bool = false,
    sent: u64 = 0,
};

const Tx = struct {
    span: core.SendSpan = .{},
    /// Bytes from span.una on; the first span.nxt - span.una of them are sent.
    buf: std.ArrayList(u8) = .empty,
    start: usize = 0,
    segs: [max_segments]Segment = undefined,
    first: usize = 0,
    count: usize = 0,

    fn at(t: *Tx, i: usize) *Segment {
        return &t.segs[(t.first + i) % max_segments];
    }

    fn queued(t: *const Tx) usize {
        return t.buf.items.len - t.start;
    }

    fn unsent(t: *const Tx) usize {
        return t.queued() - (t.span.nxt - t.span.una);
    }

    fn drop(t: *Tx, n: usize) void {
        t.start += n;
        if (t.start == t.buf.items.len) {
            t.start = 0;
            t.buf.clearRetainingCapacity();
        } else if (t.start > 256 * 1024) {
            const rest = t.queued();
            std.mem.copyForwards(u8, t.buf.items[0..rest], t.buf.items[t.start..]);
            t.buf.shrinkRetainingCapacity(rest);
            t.start = 0;
        }
    }
};

const Range = struct { off: u32, end: u32 };

const Rx = struct {
    span: core.RecvSpan = .{},
    /// In-order bytes not yet cut into frames.
    ready: std.ArrayList(u8) = .empty,
    /// Bytes past a gap, held at their offset modulo the window.
    held: []u8 = &.{},
    ranges: [max_segments]Range = undefined,
    range_count: usize = 0,
    ack_due: bool = false,

    fn hold(x: *Rx, gpa: Allocator, off: u32, bytes: []const u8) !void {
        if (x.held.len == 0) x.held = try gpa.alloc(u8, window);
        const end = off + @as(u32, @intCast(bytes.len));
        var merged: Range = .{ .off = off, .end = end };
        var kept: [max_segments]Range = undefined;
        var n: usize = 0;
        for (x.ranges[0..x.range_count]) |r| {
            if (r.off <= merged.end and merged.off <= r.end) {
                merged = .{ .off = @min(r.off, merged.off), .end = @max(r.end, merged.end) };
            } else {
                kept[n] = r;
                n += 1;
            }
        }
        if (n == max_segments) return;
        for (bytes, 0..) |b, i| x.held[(off + i) % window] = b;
        kept[n] = merged;
        x.range_count = n + 1;
        x.ranges = kept;
    }

    /// Moves held bytes that have become next in order to ready.
    fn release(x: *Rx, gpa: Allocator) !void {
        var i: usize = 0;
        while (i < x.range_count) {
            const r = x.ranges[i];
            if (r.off > x.span.nxt) {
                i += 1;
                continue;
            }
            const len = r.end - r.off;
            try x.ready.ensureUnusedCapacity(gpa, len);
            const fresh = core.recv_advance(&x.span, r.off, len);
            for (r.end - fresh..r.end) |at| x.ready.appendAssumeCapacity(x.held[at % window]);
            x.range_count -= 1;
            x.ranges[i] = x.ranges[x.range_count];
            i = 0;
        }
        if (x.range_count == 0 and x.held.len > 0) {
            gpa.free(x.held);
            x.held = &.{};
        }
    }

    /// Bit i covers the 1175 bytes at cum + i * 1175 and is set only when all
    /// of them are here, so it means the same however the sender cut them.
    fn sack(x: *const Rx) u64 {
        var bits: u64 = 0;
        for (x.ranges[0..x.range_count]) |r| {
            const from = std.math.divCeil(u32, r.off - x.span.nxt, slot) catch unreachable;
            const to = (r.end - x.span.nxt) / slot;
            var i = from;
            while (i < @min(to, 64)) : (i += 1) bits |= @as(u64, 1) << @intCast(i);
        }
        return bits;
    }
};

const Stream = struct {
    tx: Tx = .{},
    rx: Rx = .{},
};

pub const max_queued = 24 << 20;

pub const Link = struct {
    gpa: Allocator,
    streams: [4]Stream = .{ .{}, .{}, .{}, .{} },
    rtt: Rtt = .{},
    window: u32 = 16,
    slow_start: bool = true,
    credit: u32 = 0,
    shrunk_at: u64 = 0,
    backoff: u3 = 0,
    retransmits: u64 = 0,

    pub fn deinit(l: *Link) void {
        for (&l.streams) |*s| {
            s.tx.buf.deinit(l.gpa);
            s.rx.ready.deinit(l.gpa);
            l.gpa.free(s.rx.held);
        }
    }

    pub const SendError = error{ OutOfMemory, TooLarge, Congested };

    /// Queues one application frame, compressed when that makes it smaller.
    pub fn send(l: *Link, stream: u2, msg: amp.Msg, flags: u8, req: u16, body: []const u8) SendError!void {
        if (body.len > amp.max_body) return error.TooLarge;
        const buf = &l.streams[stream].tx.buf;
        if (l.streams[stream].tx.queued() + body.len > max_queued) return error.Congested;
        try buf.ensureUnusedCapacity(l.gpa, amp.Frame.head_len + body.len);
        const room = buf.unusedCapacitySlice();
        if (body.len > amp.compress_above) {
            if (lz4.compress(body, room[amp.Frame.head_len..][0 .. body.len - 1])) |packed_body| {
                room[0..amp.Frame.head_len].* = amp.Frame.head(msg, flags | amp.flag_lz4, req, packed_body.len);
                buf.items.len += amp.Frame.head_len + packed_body.len;
                return;
            }
        }
        buf.appendSliceAssumeCapacity(&amp.Frame.head(msg, flags, req, body.len));
        buf.appendSliceAssumeCapacity(body);
    }

    /// Queues bytes that already hold whole frames.
    pub fn sendRaw(l: *Link, stream: u2, bytes: []const u8) SendError!void {
        if (l.streams[stream].tx.queued() + bytes.len > max_queued) return error.Congested;
        try l.streams[stream].tx.buf.appendSlice(l.gpa, bytes);
    }

    pub fn queued(l: *const Link, stream: u2) usize {
        return l.streams[stream].tx.queued();
    }

    pub fn onData(l: *Link, d: amp.Data) !void {
        const x = &l.streams[d.stream].rx;
        x.ack_due = true;
        const n: u32 = @intCast(d.bytes.len);
        if (n == 0 or n > std.math.maxInt(u32) - d.off) return;
        const end = d.off + n;
        if (end <= x.span.nxt or end - x.span.nxt > window) return;
        if (d.off > x.span.nxt) return x.hold(l.gpa, d.off, d.bytes);
        // Reserved first: the span must not pass bytes that were not stored.
        try x.ready.ensureUnusedCapacity(l.gpa, n);
        const fresh = core.recv_advance(&x.span, d.off, n);
        x.ready.appendSliceAssumeCapacity(d.bytes[n - fresh ..]);
        try x.release(l.gpa);
    }

    pub fn onAck(l: *Link, now: u64, a: amp.Ack) void {
        const t = &l.streams[a.stream].tx;
        const freed = core.span_ack(&t.span, a.cum);
        if (freed > 0) l.backoff = 0;
        t.drop(freed);
        while (t.count > 0) {
            const s = t.at(0);
            if (s.off + s.len > t.span.una) break;
            l.acked(now, s);
            t.first = (t.first + 1) % max_segments;
            t.count -= 1;
        }
        if (t.count > 0 and t.at(0).off < t.span.una) {
            const s = t.at(0);
            s.len -= @intCast(t.span.una - s.off);
            s.off = t.span.una;
        }
        if (a.cum != t.span.una or a.sack == 0) return;
        var top: u32 = 0;
        for (0..t.count) |i| {
            const s = t.at(i);
            if (!s.sacked and covered(a, s.*)) {
                l.acked(now, s);
                s.sacked = true;
            }
            if (s.sacked) top = s.off;
        }
        for (0..t.count) |i| {
            const s = t.at(i);
            if (s.sacked or s.lost) continue;
            if (top >= s.off + 3 * slot and now - s.sent > l.rtt.srtt) {
                s.lost = true;
                l.shrink(now);
            }
        }
    }

    fn covered(a: amp.Ack, s: Segment) bool {
        if (s.off < a.cum) return false;
        const from = (s.off - a.cum) / slot;
        const to = std.math.divCeil(u32, s.off + s.len - a.cum, slot) catch unreachable;
        if (to > 64) return false;
        for (from..to) |i| if (a.sack >> @intCast(i) & 1 == 0) return false;
        return true;
    }

    fn acked(l: *Link, now: u64, s: *const Segment) void {
        if (s.sacked) return;
        if (s.tries == 1) l.rtt.sample(now - s.sent);
        if (l.slow_start) {
            l.window += 1;
        } else {
            l.credit += 1;
            if (l.credit >= l.window) {
                l.window += 1;
                l.credit = 0;
            }
        }
        l.window = @min(l.window, 2 * max_segments);
    }

    fn shrink(l: *Link, now: u64) void {
        if (l.shrunk_at != 0 and now - l.shrunk_at < l.rtt.srtt) return;
        l.shrunk_at = now;
        l.slow_start = false;
        l.window = @max(l.window / 2, 8);
    }

    fn timeout(l: *const Link) u64 {
        return @min(l.rtt.timeout() << l.backoff, 3000 * ms);
    }

    fn inFlight(l: *Link) u32 {
        var n: u32 = 0;
        for (&l.streams) |*s| {
            for (0..s.tx.count) |i| {
                const g = s.tx.at(i);
                if (!g.sacked and !g.lost) n += 1;
            }
        }
        return n;
    }

    /// Biogate and system pushes go ahead of transcripts, and those ahead of uploads.
    const priority = [4]u2{ 0, 3, 1, 2 };

    /// The next stream packet to send now, or null.
    pub fn poll(l: *Link, now: u64) ?amp.Payload {
        for (&l.streams, 0..) |*s, i| {
            if (!s.rx.ack_due) continue;
            s.rx.ack_due = false;
            return .{ .stream_ack = .{ .stream = @intCast(i), .cum = s.rx.span.nxt, .sack = s.rx.sack() } };
        }
        l.expire(now);
        for (priority) |i| {
            const t = &l.streams[i].tx;
            for (0..t.count) |k| {
                const s = t.at(k);
                if (!s.lost) continue;
                s.lost = false;
                l.retransmits += 1;
                return emit(t, i, s, now);
            }
        }
        if (l.inFlight() >= l.window) return null;
        for (priority) |i| {
            const t = &l.streams[i].tx;
            if (t.count == max_segments or t.unsent() == 0) continue;
            const len: u16 = @intCast(@min(t.unsent(), slot));
            // The receiver drops what lies past its window.
            if (t.span.nxt - t.span.una + len > window) continue;
            const off = t.span.nxt;
            if (!core.span_send(&t.span, len)) continue;
            t.count += 1;
            const s = t.at(t.count - 1);
            s.* = .{ .off = off, .len = len };
            return emit(t, i, s, now);
        }
        return null;
    }

    fn emit(t: *Tx, stream: u2, s: *Segment, now: u64) amp.Payload {
        s.sent = now;
        s.tries +|= 1;
        const from = t.start + (s.off - t.span.una);
        return .{ .stream_data = .{ .stream = stream, .off = s.off, .bytes = t.buf.items[from..][0..s.len] } };
    }

    /// After a timeout only each stream's first segment goes out again: it is
    /// what holds the stream up, and its ACK tells which others are missing.
    /// A SACK never excuses it, so a peer that reads the bitmap differently
    /// costs a retransmission and not the stream.
    fn expire(l: *Link, now: u64) void {
        var late = false;
        for (&l.streams) |*st| {
            if (st.tx.count == 0) continue;
            const s = st.tx.at(0);
            if (s.lost or now - s.sent < l.timeout()) continue;
            s.lost = true;
            late = true;
        }
        if (late) {
            l.shrink(now);
            if (l.backoff < 6) l.backoff += 1;
        }
    }

    /// When poll could next return something it does not now.
    pub fn deadline(l: *Link) ?u64 {
        var at: ?u64 = null;
        for (&l.streams) |*st| {
            if (st.tx.count == 0) continue;
            const due = st.tx.at(0).sent + l.timeout();
            at = @min(at orelse due, due);
        }
        return at;
    }

    /// The peer was silent and is back: try at once instead of after the backoff.
    pub fn wake(l: *Link) void {
        if (l.backoff < 2) return;
        l.backoff = 0;
        for (&l.streams) |*st| {
            if (st.tx.count > 0) st.tx.at(0).lost = true;
        }
    }

    /// Whether the 32-bit stream offsets are close enough to their end that the
    /// session should start over while it is quiet.
    pub fn worn(l: *const Link) bool {
        for (&l.streams) |*s| {
            if (s.tx.span.nxt > 3 << 30 or s.rx.span.nxt > 3 << 30) return true;
        }
        return false;
    }

    /// Bytes of a stream that carries no frames, once n of them are here.
    pub fn takeRaw(l: *Link, stream: u2, n: usize) Allocator.Error!?[]u8 {
        const ready = &l.streams[stream].rx.ready;
        if (ready.items.len < n) return null;
        const raw = try l.gpa.dupe(u8, ready.items[0..n]);
        const rest = ready.items.len - n;
        std.mem.copyForwards(u8, ready.items[0..rest], ready.items[n..]);
        ready.shrinkRetainingCapacity(rest);
        if (rest == 0) ready.clearAndFree(l.gpa);
        return raw;
    }

    pub fn arrived(l: *const Link, stream: u2) usize {
        return l.streams[stream].rx.ready.items.len;
    }

    /// The next whole frame of a stream. The body is the caller's to free.
    pub fn receive(l: *Link, stream: u2) !?amp.Frame {
        const x = &l.streams[stream].rx;
        var r: amp.Reader = .{ .buf = x.ready.items };
        const msg = r.int(u8) catch return null;
        const flags = r.int(u8) catch return null;
        const req = r.int(u16) catch return null;
        const len = r.int(u32) catch return null;
        if (len > amp.max_body) return error.TooLarge;
        const raw = r.take(len) catch return null;
        const body = if (flags & amp.flag_lz4 != 0)
            try lz4.decompress(l.gpa, raw, amp.max_body)
        else
            try l.gpa.dupe(u8, raw);
        const rest = x.ready.items.len - r.pos;
        std.mem.copyForwards(u8, x.ready.items[0..rest], x.ready.items[r.pos..]);
        x.ready.shrinkRetainingCapacity(rest);
        if (rest == 0 and x.ready.capacity > 256 * 1024) x.ready.clearAndFree(l.gpa);
        return .{ .msg = @enumFromInt(msg), .flags = flags & ~amp.flag_lz4, .req = req, .body = body };
    }
};
