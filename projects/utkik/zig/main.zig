//! Line-protocol helper for the Z3-verified utkik Malm core.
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

pub fn answer(line: []const u8) i64 {
    return answerOr(line) catch err_malformed;
}

fn answerOr(line: []const u8) !i64 {
    var a = Args{ .it = std.mem.tokenizeScalar(u8, line, ' ') };
    const op = a.it.next() orelse return error.Malformed;
    const r: i64 = if (std.mem.eql(u8, op, "abi"))
        ffi.utkik_abi_version()
    else if (std.mem.eql(u8, op, "intent")) blk: {
        const tm = try a.flag();
        const ops = try a.flag();
        const orch = try a.flag();
        break :blk ffi.utkik_classify_intent(tm, ops, orch, try a.flag());
    } else if (std.mem.eql(u8, op, "effmode")) blk: {
        const gm = try a.int(u8);
        break :blk ffi.utkik_effective_accept_mode(gm, try a.int(u8));
    } else if (std.mem.eql(u8, op, "admit")) blk: {
        const en = try a.flag();
        const own = try a.flag();
        const expl = try a.flag();
        const mode = try a.int(u8);
        const lmode = try a.int(u8);
        const rm = try a.flag();
        const fr = try a.flag();
        const dd = try a.flag();
        const cd = try a.flag();
        break :blk ffi.utkik_admit_signal(en, own, expl, mode, lmode, rm, fr, dd, cd, try a.flag());
    } else if (std.mem.eql(u8, op, "loopguard")) blk: {
        const fr = try a.flag();
        const sc = try a.int(u32);
        const ms = try a.int(u32);
        const ir = try a.flag();
        const rt = try a.int(u32);
        const mr = try a.int(u32);
        const am = try a.int(u64);
        break :blk ffi.utkik_step_loop_guard(fr, sc, ms, ir, rt, mr, am, try a.int(u64));
    } else if (std.mem.eql(u8, op, "deliver")) blk: {
        const act = try a.flag();
        const steer = try a.flag();
        break :blk ffi.utkik_select_delivery(act, steer, try a.flag());
    } else if (std.mem.eql(u8, op, "gate")) blk: {
        const s = try a.int(u8);
        const k = try a.int(u8);
        const act = try a.int(u8);
        const ev = try a.int(u64);
        const cv = try a.int(u64);
        break :blk ffi.utkik_step_gate(s, k, act, ev, cv, try a.flag());
    } else if (std.mem.eql(u8, op, "mission")) blk: {
        const p = try a.int(u8);
        const ev = try a.int(u8);
        break :blk ffi.utkik_step_mission(p, ev, try a.flag());
    } else if (std.mem.eql(u8, op, "attention")) blk: {
        const og = try a.flag();
        const fr = try a.flag();
        const ar = try a.flag();
        const qp = try a.flag();
        const arch = try a.flag();
        const gates = try a.int(u32);
        const att = ffi.utkik_classify_attention(og, fr, ar, qp, arch);
        if (att < 0) break :blk att;
        const rank = ffi.utkik_attention_rank(@intCast(att), gates);
        break :blk rank * 10 + @as(i64, att);
    } else if (std.mem.eql(u8, op, "provider")) blk: {
        const h = try a.flag();
        const rl = try a.flag();
        const cw = try a.flag();
        const cf = try a.flag();
        const cs = try a.flag();
        const nw = try a.flag();
        const nf = try a.flag();
        break :blk ffi.utkik_can_use_provider(h, rl, cw, cf, cs, nw, nf, try a.flag());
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
            error.StreamTooLong => blk: {
                _ = try in.interface.discardDelimiterInclusive('\n');
                break :blk err_malformed;
            },
            else => |x| return x,
        };
        try w.print("{d}\n", .{r});
        if (std.mem.indexOfScalar(u8, in.interface.buffered(), '\n') == null) try w.flush();
    }
}

test {
    _ = ffi;
}

test "line protocol matches FFI" {
    const t = std.testing;
    try t.expectEqual(@as(i64, 5), answer("abi"));
    try t.expectEqual(@as(i64, 10000010), answer("attention 1 0 0 0 1 1"));
    try t.expectEqual(@as(i64, 7001), answer("attention 0 1 0 0 0 0"));
    try t.expectEqual(@as(i64, 1), answer("effmode 2 1"));
    try t.expectEqual(@as(i64, 3), answer("admit 1 0 0 2 2 1 1 0 0 0"));
    try t.expectEqual(@as(i64, -9), answer("loopguard 1 0 4 0 0 1 0 1000"));
    try t.expectEqual(@as(i64, 1), answer("loopguard 0 1 4 1 0 1 500 1000"));
    try t.expectEqual(err_malformed, answer("bogus"));
}
