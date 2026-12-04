//! `keyway sim`: kanata-sim's text format, so the differential test feeds the same
//! file to both. Input tokens: d:KEY u:KEY t:MS ls:APP and, keyway's own, tp (a
//! trackpad touch). Output: out:↓Name and out:↑Name, with t:Nms lines for time
//! passing between outputs, in kanata-sim's spelling. With trace, a line
//! st:PENDING LAYER APP DOWN UNMODS follows each input, for the property tests.
const std = @import("std");
const config = @import("config.zig");
const engine = @import("engine.zig");
const keys = @import("keys.zig");
const sys = @import("sys.zig");

pub const Error = error{BadToken} || std.Io.Writer.Error;

/// Nanoseconds spent in the engine and the events it took, for --time.
pub var engine_ns: u64 = 0;
pub var engine_events: u64 = 0;

pub fn run(cfg: *const config.Config, eng: *engine.Engine, input: []const u8, w: *std.Io.Writer, trace: bool) Error!void {
    var now: u64 = 0;
    var last: u64 = 0;
    var it = std.mem.tokenizeAny(u8, input, " \t\r\n");
    while (it.next()) |tok| {
        defer if (trace) state(cfg, eng, w) catch {};
        if (std.mem.eql(u8, tok, "tp")) {
            eng.touch(now);
            try flush(eng, now, &last, w);
            continue;
        }
        const colon = std.mem.indexOfScalar(u8, tok, ':') orelse return bad(w, tok);
        const kind = tok[0..colon];
        const arg = tok[colon + 1 ..];
        if (std.mem.eql(u8, kind, "t")) {
            const ms = std.fmt.parseInt(u64, arg, 10) catch return bad(w, tok);
            const end = now + ms;
            while (eng.deadline()) |d| {
                if (d > end) break;
                now = @max(now, d);
                eng.tick(now);
                try flush(eng, now, &last, w);
            }
            now = end;
            eng.tick(now);
            try flush(eng, now, &last, w);
        } else if (std.mem.eql(u8, kind, "ls")) {
            eng.focus(cfg.appNamed(arg) orelse return bad(w, tok));
        } else if (std.mem.eql(u8, kind, "d") or std.mem.eql(u8, kind, "u")) {
            const code = config.keyCode(arg) orelse return bad(w, tok);
            const t0 = sys.nowNs();
            eng.feed(code, kind[0] == 'd', now);
            engine_ns += sys.nowNs() - t0;
            engine_events += 1;
            try flush(eng, now, &last, w);
        } else return bad(w, tok);
    }
}

fn state(cfg: *const config.Config, eng: *const engine.Engine, w: *std.Io.Writer) std.Io.Writer.Error!void {
    var down: u32 = 0;
    var unmods: u32 = 0;
    for (eng.count, eng.supp) |c, s| {
        if (c > 0 and s == 0) down += 1;
        if (s > 0) unmods += 1;
    }
    const pending = if (eng.pending) |p| keys.sim_names[p.key] else "-";
    const layer = if (eng.stack_len > 0) cfg.layer_names[eng.stack[eng.stack_len - 1].layer] else "base";
    try w.print("st:{s} {s} {s} {d} {d}\n", .{ pending, layer, cfg.app_names[eng.app], down, unmods });
}

fn bad(w: *std.Io.Writer, tok: []const u8) Error {
    try w.print("error: bad sim token {s}\n", .{tok});
    return error.BadToken;
}

fn flush(eng: *engine.Engine, now: u64, last: *u64, w: *std.Io.Writer) std.Io.Writer.Error!void {
    const outs = eng.drain();
    if (outs.len == 0) return;
    if (now > last.*) try w.print("t:{d}ms\n", .{now - last.*});
    last.* = now;
    for (outs) |o| {
        const name = keys.sim_names[o.code];
        try w.print("out:{s}{s}\n", .{ if (o.down) "↓" else "↑", name });
    }
}
