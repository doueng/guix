//! utkik-core: the C ABI of zig/ffi.zig as a line protocol, for hosts that
//! cannot load libutkik_core.so (snabb is static and loads only SQLite and libc).
//! One request a line on stdin, one decimal answer a line on stdout:
//!
//!   abi                               -> abi version
//!   thread MS RS S UNTIL NOW A OB DT T WS P
//!                                     -> RANK*1000 + Bucket*100 + Status*10 + unread:
//!                                        one thread's unread, snooze, bucket, status, rank
//!   bucket B D T WS P U S SD A        -> Bucket code (flags 0/1, WS a WorkState code)
//!   status B WS T                     -> Status code
//!   rank B OPEN-BLOCKING DUE-TRIAGE   -> rank
//!   step S K A EXPECTED CURRENT OWNER -> CardState code or a negative error code
//!   unread MILESTONE READ             -> 0/1
//!   snooze HAS UNTIL-MS NOW-MS        -> 0/1
//!   admit L A E MODE RULE             -> AdmitVerdict code
//!   tier ED ES RB JA JS JC            -> MandateTier code
//!   dispatch MS MT DA ER PV SM        -> 1 or a negative error code
//!   ticket P EV OWNER                 -> TicketPhase code or a negative error code
//!
//! Codes are those of ffi.zig; a line that does not parse answers err_malformed.
//! Requests may be pipelined: answers are flushed once no whole request is
//! left in the input buffer, so many lines cost few system calls.
//! It exits 0 at end of input.
const std = @import("std");
const ffi = @import("ffi.zig");

pub const err_malformed: i64 = -101;

const Args = struct {
    it: std.mem.TokenIterator(u8, .scalar),

    fn int(self: *Args, comptime T: type) !T {
        const tok = self.it.next() orelse return error.Malformed;
        return std.fmt.parseInt(T, tok, 10) catch error.Malformed;
    }

    fn flag(self: *Args) !bool {
        return switch (try self.int(u1)) {
            0 => false,
            1 => true,
        };
    }

    fn done(self: *Args) !void {
        if (self.it.next() != null) return error.Malformed;
    }
};

/// The answer to one request line.
pub fn answer(line: []const u8) i64 {
    return answerOr(line) catch err_malformed;
}

fn answerOr(line: []const u8) !i64 {
    var a = Args{ .it = std.mem.tokenizeScalar(u8, line, ' ') };
    const op = a.it.next() orelse return error.Malformed;
    const r: i64 = if (std.mem.eql(u8, op, "abi"))
        ffi.utkik_abi_version()
    else if (std.mem.eql(u8, op, "thread")) blk: {
        const milestone = try a.int(u64);
        const read = try a.int(u64);
        const snoozed = try a.flag();
        const until = try a.int(i64);
        const now = try a.int(i64);
        const archived = try a.flag();
        const open_blocking = try a.int(u32);
        const due_triage = try a.int(u32);
        const trouble = try a.flag();
        const ws = try a.int(u8);
        const pending = try a.flag();
        const unread = ffi.utkik_is_unread(milestone, read);
        const snooze_due = ffi.utkik_is_snooze_due(snoozed, until, now);
        const b = ffi.utkik_classify_bucket(open_blocking > 0, due_triage > 0, trouble, ws, pending, unread, snoozed, snooze_due, archived);
        if (b < 0) break :blk b;
        const s = ffi.utkik_classify_status(@intCast(b), ws, trouble);
        const rank = ffi.utkik_attention_rank(@intCast(b), open_blocking, due_triage);
        // Bucket and Status travel as one decimal digit each, so an eleventh code must not pass.
        std.debug.assert(b < 10 and s >= 0 and s < 10 and rank >= 0);
        break :blk rank * 1000 + @as(i64, b) * 100 + @as(i64, s) * 10 + @intFromBool(unread);
    } else if (std.mem.eql(u8, op, "bucket")) blk: {
        const blocking = try a.flag();
        const due = try a.flag();
        const trouble = try a.flag();
        const ws = try a.int(u8);
        const pending = try a.flag();
        const unread = try a.flag();
        const snoozed = try a.flag();
        const snooze_due = try a.flag();
        const archived = try a.flag();
        break :blk ffi.utkik_classify_bucket(blocking, due, trouble, ws, pending, unread, snoozed, snooze_due, archived);
    } else if (std.mem.eql(u8, op, "status")) blk: {
        const b = try a.int(u8);
        const ws = try a.int(u8);
        break :blk ffi.utkik_classify_status(b, ws, try a.flag());
    } else if (std.mem.eql(u8, op, "rank")) blk: {
        const b = try a.int(u8);
        const open_blocking = try a.int(u32);
        break :blk ffi.utkik_attention_rank(b, open_blocking, try a.int(u32));
    } else if (std.mem.eql(u8, op, "step")) blk: {
        const s = try a.int(u8);
        const k = try a.int(u8);
        const act = try a.int(u8);
        const ev = try a.int(u64);
        const cv = try a.int(u64);
        break :blk ffi.utkik_step_card(s, k, act, ev, cv, try a.flag());
    } else if (std.mem.eql(u8, op, "unread")) blk: {
        const m = try a.int(u64);
        break :blk @intFromBool(ffi.utkik_is_unread(m, try a.int(u64)));
    } else if (std.mem.eql(u8, op, "snooze")) blk: {
        const has = try a.flag();
        const until = try a.int(i64);
        break :blk @intFromBool(ffi.utkik_is_snooze_due(has, until, try a.int(i64)));
    } else if (std.mem.eql(u8, op, "admit")) blk: {
        const l = try a.flag();
        const actor = try a.flag();
        const expl = try a.flag();
        const mode = try a.int(u8);
        break :blk ffi.utkik_admit_trigger(l, actor, expl, mode, try a.flag());
    } else if (std.mem.eql(u8, op, "tier")) blk: {
        const ed = try a.flag();
        const es = try a.flag();
        const rb = try a.flag();
        const ja = try a.flag();
        const js = try a.flag();
        break :blk ffi.utkik_classify_tier(ed, es, rb, ja, js, try a.flag());
    } else if (std.mem.eql(u8, op, "dispatch")) blk: {
        const ms = try a.int(u8);
        const mt = try a.int(u8);
        const da = try a.flag();
        const er = try a.int(u8);
        const pv = try a.flag();
        break :blk ffi.utkik_can_dispatch_assignment(ms, mt, da, er, pv, try a.flag());
    } else if (std.mem.eql(u8, op, "ticket")) blk: {
        const p = try a.int(u8);
        const ev = try a.int(u8);
        break :blk ffi.utkik_step_ticket(p, ev, try a.flag());
    } else return error.Malformed;
    try a.done();
    return r;
}

pub fn main(init: std.process.Init) !void {
    const io = init.io;
    var in_buf: [4096]u8 = undefined;
    var out_buf: [4096]u8 = undefined;
    var in = std.Io.File.stdin().readerStreaming(io, &in_buf);
    var out = std.Io.File.stdout().writerStreaming(io, &out_buf);
    const w = &out.interface;
    while (true) {
        const r = if (in.interface.takeDelimiter('\n')) |maybe| blk: {
            const line = maybe orelse return;
            break :blk answer(std.mem.trimEnd(u8, line, "\r"));
        } else |e| switch (e) {
            // a line longer than the buffer: answer it as malformed, skip the rest
            error.StreamTooLong => blk: {
                _ = try in.interface.discardDelimiterInclusive('\n');
                break :blk err_malformed;
            },
            else => |x| return x,
        };
        try w.print("{d}\n", .{r});
        // A buffered whole line is answered before the next read can block, so its
        // client is not left waiting on an answer held back here.
        if (std.mem.indexOfScalar(u8, in.interface.buffered(), '\n') == null) try w.flush();
    }
}

test {
    _ = ffi;
}

test "the protocol answers through the C ABI" {
    const t = std.testing;
    try t.expectEqual(@as(i64, 3), answer("abi"));
    try t.expectEqual(@as(i64, 1002003001), answer("thread 4 3 1 9 5 1 2 3 0 0 0"));
    try t.expectEqual(@as(i64, 200640), answer("thread 3 3 1 9 5 0 0 0 1 2 0"));
    try t.expectEqual(ffi.err_bad_input, answer("thread 3 3 0 0 5 0 0 0 0 7 0"));
    try t.expectEqual(err_malformed, answer("thread 3 3 0 0 5 0 0 0 0 0"));
    try t.expectEqual(@as(i64, 0), answer("bucket 1 0 0 0 0 0 1 0 1"));
    try t.expectEqual(@as(i64, 7), answer("bucket 0 0 0 0 0 0 0 0 1"));
    try t.expectEqual(@as(i64, 1002003), answer("rank 0 2 3"));
    try t.expectEqual(@as(i64, 2), answer("step 0 0 3 5 5 1"));
    try t.expectEqual(ffi.err_approval_required, answer("step 0 0 3 5 5 0"));
    try t.expectEqual(ffi.err_stale_version, answer("step 0 0 3 4 5 1"));
    try t.expectEqual(ffi.err_bad_input, answer("step 9 0 3 5 5 1"));
    try t.expectEqual(@as(i64, 1), answer("unread 4 3"));
    try t.expectEqual(@as(i64, 1), answer("snooze 1 -5 0"));
    try t.expectEqual(@as(i64, 2), answer("admit 1 0 0 1 1"));
    try t.expectEqual(@as(i64, 0), answer("tier 0 0 1 1 1 0"));
    try t.expectEqual(ffi.err_design_approval_required, answer("dispatch 0 0 0 1 1 1"));
    try t.expectEqual(@as(i64, 1), answer("ticket 3 4 0"));
    try t.expectEqual(err_malformed, answer(""));
    try t.expectEqual(err_malformed, answer("step 0 0 3 5 5"));
    try t.expectEqual(err_malformed, answer("step 0 0 3 5 5 1 9"));
    try t.expectEqual(err_malformed, answer("unread 2 x"));
    try t.expectEqual(err_malformed, answer("bucket 2 0 0 0 0 0 0 0 0"));
    try t.expectEqual(err_malformed, answer("launch"));
}
