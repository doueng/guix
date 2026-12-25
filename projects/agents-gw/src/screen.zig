//! The rows of the pane a phone watches, each with the generation that last
//! changed it. A frame holds every row newer than what the phone acknowledged,
//! so frames can be lost, reordered or skipped without a keyframe round trip.
const std = @import("std");
const amp = @import("amp.zig");
const lz4 = @import("lz4.zig");
const core = @import("amp_session_malm");

const Allocator = std.mem.Allocator;
const Header = amp.PhoneDeltaHeader;

const max_rows = 512;
/// A frame travels as at most this many TERM_DELTA_FRAG chunks.
const max_frame = 255 * amp.max_frag - 4;

const Row = struct {
    gen: u64 = 0,
    /// One RowDelta record: row_idx, run_count and the runs.
    bytes: []u8 = &.{},
};

pub const Screen = struct {
    gpa: Allocator,
    pane: ?u16 = null,
    rows: std.ArrayList(Row) = .empty,
    head: Header = std.mem.zeroes(Header),
    /// The first generation at this size: a phone behind it gets every row.
    floor: u64 = 0,
    applied: u32 = 0,
    applied_sent: u32 = 0,
    window: core.TermWindow = .{},
    sent_at: u64 = 0,
    /// The last frame built, applied_seq included, and its next chunk to send.
    frame: std.ArrayList(u8) = .empty,
    frame_gen: u64 = 0,
    /// frag_gen on the wire: new for every build, as the phone joins chunks of
    /// equal frag_gen and one generation can be built twice (delta, then keyframe).
    frame_id: u64,
    next_chunk: usize = 0,
    chunks: usize = 0,
    /// Set after a loss: that frame's ACK says nothing about the round trip.
    resent: bool = false,
    oversized: u64 = 0,

    pub fn deinit(s: *Screen) void {
        s.clearRows();
        s.rows.deinit(s.gpa);
        s.frame.deinit(s.gpa);
    }

    fn clearRows(s: *Screen) void {
        for (s.rows.items) |r| s.gpa.free(r.bytes);
        s.rows.clearRetainingCapacity();
    }

    /// Shows another pane, or the same one from a Kaj that lost its state.
    pub fn reset(s: *Screen, pane: ?u16) void {
        s.clearRows();
        s.pane = pane;
        s.head = std.mem.zeroes(Header);
        s.floor = 0;
        s.applied = 0;
        s.applied_sent = 0;
        s.restart();
    }

    /// The phone may hold none of what was sent.
    pub fn restart(s: *Screen) void {
        s.window = .{};
        s.frame_gen = 0;
        s.chunks = 0;
        s.next_chunk = 0;
        s.resent = false;
    }

    /// The phone reconnected holding this generation. Only one it acknowledged
    /// is certain to be from this screen.
    pub fn resumeAt(s: *Screen, pane: u16, gen: u64) void {
        if (s.pane != pane) return;
        const held = gen != 0 and gen == s.window.acked;
        s.restart();
        if (held) s.window = .{ .acked = gen, .older = gen, .newer = gen };
    }

    pub const ApplyError = error{ Corrupt, OutOfMemory, OutOfStep };

    /// Takes one Kaj frame. OutOfStep asks for a keyframe.
    pub fn apply(s: *Screen, payload: []const u8, applied: u32) ApplyError!void {
        const h = Header.read(payload) orelse return error.Corrupt;
        if (h.pane_id != s.pane) return;
        if (h.rows > max_rows or h.flags & Header.compressed != 0) return error.Corrupt;
        const resized = h.cols != s.head.cols or h.rows != s.head.rows;
        const key = h.flags & Header.keyframe != 0;
        if (!key and (resized or s.floor == 0)) return error.OutOfStep;
        if (h.gen < s.head.gen) {
            if (!key) return;
            s.reset(h.pane_id);
        }
        if (resized or s.floor == 0) {
            s.clearRows();
            try s.rows.appendNTimes(s.gpa, .{}, h.rows);
            s.floor = h.gen;
        }
        var r: amp.Reader = .{ .buf = payload[Header.len..] };
        for (0..h.changed_rows) |_| try s.applyRow(&r, h.gen);
        s.head = h;
        s.applied = applied;
    }

    fn applyRow(s: *Screen, r: *amp.Reader, gen: u64) ApplyError!void {
        const from = r.pos;
        const idx = r.int(u16) catch return error.Corrupt;
        const runs = r.int(u16) catch return error.Corrupt;
        for (0..runs) |_| {
            _ = r.take(10) catch return error.Corrupt;
            const n = r.int(u16) catch return error.Corrupt;
            _ = r.take(n) catch return error.Corrupt;
        }
        if (idx >= s.rows.items.len) return error.Corrupt;
        const row = &s.rows.items[idx];
        const bytes = r.buf[from..r.pos];
        if (std.mem.eql(u8, row.bytes, bytes)) return;
        const copy = try s.gpa.dupe(u8, bytes);
        s.gpa.free(row.bytes);
        row.* = .{ .gen = gen, .bytes = copy };
    }

    /// The phone sends a key again when its confirmation was lost.
    pub fn onInput(s: *Screen, seq: u32) void {
        if (seq <= s.applied) s.applied_sent = 0;
    }

    pub fn acked(s: *Screen, now: u64, gen: u64) ?u64 {
        const newest = gen == s.window.newer and s.window.in_flight > 0;
        if (!core.term_acked(&s.window, gen)) return null;
        return if (newest and !s.resent) now - s.sent_at else null;
    }

    fn sending(s: *const Screen) bool {
        return s.next_chunk < s.chunks;
    }

    pub fn deadline(s: *const Screen, timeout: u64) ?u64 {
        return if (s.window.in_flight == 0) null else s.sent_at + timeout;
    }

    /// The next Term packet to send now, or null.
    pub fn poll(s: *Screen, now: u64, timeout: u64) Allocator.Error!?amp.Payload {
        if (s.window.in_flight > 0 and !s.sending() and now >= s.sent_at + timeout) {
            core.term_lost(&s.window);
            s.resent = true;
        }
        // A newer frame waits for the last chunk: the phone drops a frame
        // whose chunks stop, and under load would never complete one.
        if (!s.sending()) {
            if (s.floor == 0) return null;
            if (core.term_can_send(&s.window, s.head.gen)) {
                // The same bytes again, so chunks that did arrive still count.
                if (s.frame_gen != s.head.gen) {
                    if (!try s.build()) return null;
                    s.resent = false;
                }
                _ = core.term_sent(&s.window, s.head.gen);
                std.mem.writeInt(u32, s.frame.items[0..4], s.applied, .little);
                s.applied_sent = s.applied;
                s.sent_at = now;
                s.next_chunk = 0;
                s.chunks = if (s.frame.items.len + amp.header_len <= amp.max_packet)
                    1
                else
                    std.math.divCeil(usize, s.frame.items.len, amp.max_frag) catch unreachable;
            } else if (s.applied != s.applied_sent and s.window.acked == s.head.gen) {
                // A keystroke that changed nothing on screen is confirmed too.
                s.applied_sent = s.applied;
                try s.header(0);
                return .{ .term_delta = .{ .applied = s.applied, .frame = s.frame.items[4..] } };
            } else return null;
        }
        const i = s.next_chunk;
        s.next_chunk += 1;
        if (s.chunks == 1) return .{ .term_delta = .{ .applied = s.applied, .frame = s.frame.items[4..] } };
        const from = i * amp.max_frag;
        return .{ .term_delta_frag = .{
            .gen = s.frame_id,
            .idx = @intCast(i),
            .total = @intCast(s.chunks),
            .chunk = s.frame.items[from..@min(from + amp.max_frag, s.frame.items.len)],
        } };
    }

    fn header(s: *Screen, changed: u16) Allocator.Error!void {
        s.frame.clearRetainingCapacity();
        s.frame_gen = 0;
        try s.frame.appendNTimes(s.gpa, 0, 4);
        var h = s.head;
        h.changed_rows = changed;
        h.flags &= ~(Header.keyframe | Header.compressed);
        try s.frame.appendSlice(s.gpa, std.mem.asBytes(&h));
    }

    fn build(s: *Screen) Allocator.Error!bool {
        const all = s.window.acked < s.floor;
        var changed: u16 = 0;
        var len: usize = 0;
        for (s.rows.items) |r| {
            if (r.bytes.len == 0 or !(all or r.gen > s.window.acked)) continue;
            changed += 1;
            len += r.bytes.len;
        }
        try s.header(changed);
        const flags = 4 + @offsetOf(Header, "flags");
        if (all) s.frame.items[flags] |= Header.keyframe;
        const body = s.frame.items.len;
        try s.frame.ensureUnusedCapacity(s.gpa, 2 * len);
        for (s.rows.items) |r| {
            if (all or r.gen > s.window.acked) s.frame.appendSliceAssumeCapacity(r.bytes);
        }
        if (len > amp.compress_above) {
            const plain = s.frame.items[body..];
            if (lz4.compress(plain, s.frame.unusedCapacitySlice()[0 .. len - 1])) |packed_rows| {
                std.mem.copyForwards(u8, plain[0..packed_rows.len], packed_rows);
                s.frame.items.len = body + packed_rows.len;
                s.frame.items[flags] |= Header.compressed;
            }
        }
        if (s.frame.items.len > max_frame) {
            s.oversized += 1;
            return false;
        }
        s.frame_gen = s.head.gen;
        s.frame_id += 1;
        return true;
    }
};
