//! spejare-gate: the Malm policy core as a line protocol, because snabb is a
//! static binary and cannot load a shared library. One request a line on
//! stdin, one decimal answer a line on stdout:
//!
//!   abi                                                -> abi version
//!   enter MODE CAP                                     -> Decision code
//!   decide MODE KIND EXPECTED CURRENT PREEMPTED CAP    -> Decision code
//!   mark SHAPE A B C D OUT-W OUT-H INDEX               -> Decision code
//!
//! Enums are u8 codes in the order malm/spejare_gate.malm declares them, the
//! frame hashes are 16 hex digits, flags are 0 or 1. An enum code out of range
//! is InvalidAction; a line that does not parse answers err_malformed. Neither
//! is ever Ok, so a client that garbles a request is refused.
const std = @import("std");
const core = @import("spejare_gate_malm.zig");

pub const abi_version: i64 = 1;
pub const err_malformed: i64 = -101;

const Error = error{ Malformed, UnknownCode };

const Args = struct {
    it: std.mem.TokenIterator(u8, .scalar),

    fn int(self: *Args, comptime T: type) Error!T {
        return std.fmt.parseInt(T, self.it.next() orelse return error.Malformed, 10) catch error.Malformed;
    }

    fn flag(self: *Args) Error!bool {
        return try self.int(u1) == 1;
    }

    fn hash(self: *Args) Error!u64 {
        const tok = self.it.next() orelse return error.Malformed;
        // Shorter or signed text would let a truncated hash compare equal.
        if (tok.len != 16) return error.Malformed;
        for (tok) |c| if (!std.ascii.isHex(c)) return error.Malformed;
        return std.fmt.parseInt(u64, tok, 16) catch error.Malformed;
    }

    fn code(self: *Args, comptime E: type) Error!E {
        const raw = try self.int(u8);
        if (raw >= @typeInfo(E).@"enum".field_names.len) return error.UnknownCode;
        return @enumFromInt(raw);
    }

    fn done(self: *Args) Error!void {
        if (self.it.next() != null) return error.Malformed;
    }
};

pub fn answer(line: []const u8) i64 {
    return answerOr(line) catch |e| switch (e) {
        error.Malformed => err_malformed,
        error.UnknownCode => @intFromEnum(core.Decision.invalid_action),
    };
}

fn answerOr(line: []const u8) Error!i64 {
    var a = Args{ .it = std.mem.tokenizeScalar(u8, line, ' ') };
    const op = a.it.next() orelse return error.Malformed;
    if (std.mem.eql(u8, op, "abi")) {
        try a.done();
        return abi_version;
    }
    const d: core.Decision = if (std.mem.eql(u8, op, "enter")) blk: {
        const mode = try a.code(core.SessionMode);
        const cap = try a.flag();
        try a.done();
        break :blk core.enter_mode(mode, cap);
    } else if (std.mem.eql(u8, op, "decide")) blk: {
        const p = core.Proposal{
            .mode = try a.code(core.SessionMode),
            .kind = try a.code(core.ActionKind),
            .expected_hash = try a.hash(),
            .current_hash = try a.hash(),
            .human_preempted = try a.flag(),
            .valid_cap_token = try a.flag(),
        };
        try a.done();
        break :blk core.decide(p);
    } else if (std.mem.eql(u8, op, "mark")) blk: {
        const m = core.Mark{
            .shape = try a.code(core.Shape),
            .a = try a.int(i64),
            .b = try a.int(i64),
            .c = try a.int(i64),
            .d = try a.int(i64),
            .out_w = try a.int(i64),
            .out_h = try a.int(i64),
            .index = try a.int(u32),
        };
        try a.done();
        break :blk core.decide_mark(m);
    } else return error.Malformed;
    return @intFromEnum(d);
}

pub fn main(init: std.process.Init) !void {
    const io = init.io;
    var in_buf: [4096]u8 = undefined;
    var out_buf: [256]u8 = undefined;
    var in = std.Io.File.stdin().readerStreaming(io, &in_buf);
    var out = std.Io.File.stdout().writerStreaming(io, &out_buf);
    const w = &out.interface;
    while (true) {
        const r = if (in.interface.takeDelimiter('\n')) |maybe| answer(maybe orelse return) else |e| switch (e) {
            error.StreamTooLong => blk: {
                _ = try in.interface.discardDelimiterInclusive('\n');
                break :blk err_malformed;
            },
            else => |x| return x,
        };
        try w.print("{d}\n", .{r});
        try w.flush();
    }
}
