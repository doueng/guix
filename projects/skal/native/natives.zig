const std = @import("std");
const sys = @import("sys");
const posix = std.posix;
const snabb = @import("snabb");
const embedded = @import("embedded");
const api = snabb.api;
const Value = api.value.Value;
const E = api.err.Error;
pub const width = @import("width.zig");
const sgtg2 = @import("sgtg2.zig");
const fuzzy = @import("malm_fuzzy");
const frecency_core = @import("frecency_core_malm");

fn keymapEdnF(args: []Value) E!Value {
    if (args.len != 0) return api.err.throwf(.ArityException, "Wrong number of args ({d}) passed to: skal.native/keymap-edn", .{args.len});
    return api.str.fromBytes(embedded.keymap_edn);
}

fn termSizeF(args: []Value) E!Value {
    if (args.len != 0) return api.err.throwf(.ArityException, "Wrong number of args ({d}) passed to: skal.native/term-size", .{args.len});
    const fds = [_]posix.fd_t{ 0, 1, 2 };
    for (fds) |fd| {
        var ws: posix.winsize = .{ .row = 0, .col = 0, .xpixel = 0, .ypixel = 0 };
        const rc = std.os.linux.ioctl(fd, std.os.linux.T.IOCGWINSZ, @intFromPtr(&ws));
        if (rc == 0 and ws.col > 0) {
            return api.coll.vectorFrom(&.{ Value.makeFix(ws.col), Value.makeFix(ws.row) });
        }
    }
    return api.coll.vectorFrom(&.{ Value.makeFix(0), Value.makeFix(0) });
}

fn readProcFile(path: []const u8, buf: []u8) ?[]const u8 {
    const fd = sys.open(path, .{ .ACCMODE = .RDONLY, .CLOEXEC = true }, 0) catch return null;
    defer sys.close(fd);
    var total: usize = 0;
    while (total < buf.len) {
        const n = posix.read(fd, buf[total..]) catch return null;
        if (n == 0) break;
        total += n;
    }
    return buf[0..total];
}

fn procInfoF(args: []Value) E!Value {
    if (args.len != 1) return api.err.throwf(.ArityException, "Wrong number of args ({d}) passed to: skal.native/proc-info", .{args.len});
    if (!args[0].is(.string)) return .nil;
    const pid_s = api.str.bytesOf(args[0]);
    const pid = std.fmt.parseInt(i64, pid_s, 10) catch return .nil;

    var path_buf: [64]u8 = undefined;
    var stat_buf: [2048]u8 = undefined;
    const stat_path = std.fmt.bufPrint(&path_buf, "/proc/{s}/stat", .{pid_s}) catch return .nil;
    const stat_txt = readProcFile(stat_path, &stat_buf) orelse return .nil;

    const l = std.mem.indexOfScalar(u8, stat_txt, '(') orelse return .nil;
    const r = std.mem.lastIndexOfScalar(u8, stat_txt, ')') orelse return .nil;
    if (r <= l or r + 2 >= stat_txt.len) return .nil;
    const comm = stat_txt[l + 1 .. r];
    const rest = stat_txt[r + 2 ..];

    var fields: [24][]const u8 = undefined;
    var nf: usize = 0;
    var it = std.mem.splitScalar(u8, rest, ' ');
    while (it.next()) |tok| {
        if (nf < fields.len) {
            fields[nf] = tok;
            nf += 1;
        }
    }
    if (nf < 18) return .nil;

    const st_ch = if (fields[0].len > 0) fields[0][0] else '?';
    const state_kw = try api.ns.kw(switch (st_ch) {
        'R' => "running",
        'S' => "sleeping",
        'D' => "disk",
        'Z' => "zombie",
        'T' => "stopped",
        't' => "traced",
        'I' => "idle",
        else => fields[0],
    });
    const ppid = std.fmt.parseInt(i64, fields[1], 10) catch 0;
    const utime = std.fmt.parseInt(i64, fields[11], 10) catch 0;
    const stime = std.fmt.parseInt(i64, fields[12], 10) catch 0;
    const threads = std.fmt.parseInt(i64, fields[17], 10) catch 1;

    var status_buf: [4096]u8 = undefined;
    const status_path = std.fmt.bufPrint(&path_buf, "/proc/{s}/status", .{pid_s}) catch return .nil;
    const status_txt = readProcFile(status_path, &status_buf) orelse "";
    var uid_str: []const u8 = "0";
    var rss_kb: i64 = 0;
    var sit = std.mem.splitScalar(u8, status_txt, '\n');
    while (sit.next()) |line| {
        if (std.mem.startsWith(u8, line, "Uid:")) {
            var lit = std.mem.tokenizeAny(u8, line[4..], " \t");
            if (lit.next()) |u| uid_str = u;
        } else if (std.mem.startsWith(u8, line, "VmRSS:")) {
            var lit = std.mem.tokenizeAny(u8, line[6..], " \t");
            if (lit.next()) |kb| rss_kb = std.fmt.parseInt(i64, kb, 10) catch 0;
        }
    }

    var cmd_buf: [4096]u8 = undefined;
    const cmd_path = std.fmt.bufPrint(&path_buf, "/proc/{s}/cmdline", .{pid_s}) catch return .nil;
    const cmd_raw = readProcFile(cmd_path, &cmd_buf) orelse "";
    var cmd_clean: [4096]u8 = undefined;
    var cmd_len: usize = 0;
    for (cmd_raw) |b| {
        if (cmd_len >= cmd_clean.len) break;
        cmd_clean[cmd_len] = if (b == 0) ' ' else b;
        cmd_len += 1;
    }
    const trimmed_cmd = std.mem.trim(u8, cmd_clean[0..cmd_len], " \t\r\n");
    var bracket_buf: [256]u8 = undefined;
    const final_cmd = if (trimmed_cmd.len > 0)
        trimmed_cmd
    else
        std.fmt.bufPrint(&bracket_buf, "[{s}]", .{comm}) catch comm;

    const cpu_d = try api.heap.alloc(api.value.Double, 0);
    cpu_d.v = @as(f64, @floatFromInt(utime + stime)) / 100.0;

    return api.coll.mapFromKvs(&.{
        try api.ns.kw("pid"),     Value.makeFix(pid),
        try api.ns.kw("ppid"),    Value.makeFix(ppid),
        try api.ns.kw("name"),    try api.str.fromBytes(comm),
        try api.ns.kw("state"),   state_kw,
        try api.ns.kw("uid"),     try api.str.fromBytes(uid_str),
        try api.ns.kw("cpu-s"),   Value.fromObj(cpu_d),
        try api.ns.kw("mem"),     Value.makeFix(rss_kb * 1024),
        try api.ns.kw("threads"), Value.makeFix(threads),
        try api.ns.kw("command"), try api.str.fromBytes(final_cmd),
    }, false);
}

fn displayWidthF(args: []Value) E!Value {
    if (args.len != 1) return api.err.throwf(.ArityException, "Wrong number of args ({d}) passed to: skal.native/display-width", .{args.len});
    if (!args[0].is(.string)) return api.err.throwf(.IllegalArgumentException, "display-width takes a string", .{});
    return Value.makeFix(@intCast(width.displayWidth(api.str.bytesOf(args[0]))));
}

fn cutF(args: []Value) E!Value {
    if (args.len != 2) return api.err.throwf(.ArityException, "Wrong number of args ({d}) passed to: skal.native/cut", .{args.len});
    if (!args[0].is(.string) or !args[1].isFix()) return api.err.throwf(.IllegalArgumentException, "cut takes a string and a number", .{});
    const b = api.str.bytesOf(args[0]);
    const n = width.cutBytes(b, @intCast(@max(0, args[1].fix())));
    return if (n == b.len) args[0] else api.str.fromBytes(b[0..n]);
}

fn sgtg2ActiveF(args: []Value) E!Value {
    if (args.len != 0) return api.err.throwf(.ArityException, "Wrong number of args ({d}) passed to: skal.native/sgtg2-active?", .{args.len});
    return if (sgtg2.global.isActive()) .true else .false;
}

fn sgtg2PutValueF(args: []Value) E!Value {
    if (args.len != 2) return api.err.throwf(.ArityException, "Wrong number of args ({d}) passed to: skal.native/sgtg2-put-value!", .{args.len});
    if (!args[0].is(.string) or !args[1].isFix()) return api.err.throwf(.IllegalArgumentException, "sgtg2-put-value! takes an EDN string and an fd", .{});
    const fd = args[1].fix();
    return if (sgtg2.global.putValueSnapshot(if (fd >= 0 and fd <= std.math.maxInt(i32)) @intCast(fd) else -1, api.str.bytesOf(args[0]))) .true else .false;
}

fn sgtg2HandOffF(args: []Value) E!Value {
    if (args.len != 0) return api.err.throwf(.ArityException, "Wrong number of args ({d}) passed to: skal.native/sgtg2-hand-off!", .{args.len});
    return if (sgtg2.global.handOff()) .true else .false;
}

fn fuzzySearchF(args: []Value) E!Value {
    if (args.len < 2 or args.len > 3) return api.err.throwf(.ArityException, "Wrong number of args ({d}) passed to: skal.native/fuzzy-search", .{args.len});
    const cands_v = args[0];
    if (!cands_v.is(.vector)) return api.err.throwf(.IllegalArgumentException, "fuzzy-search expects a vector of candidates", .{});
    if (!args[1].is(.string)) return api.err.throwf(.IllegalArgumentException, "fuzzy-search expects a query string", .{});
    const limit: usize = if (args.len == 3 and args[2] != .nil) blk: {
        if (!args[2].isFix()) return api.err.throwf(.IllegalArgumentException, "fuzzy-search limit must be an integer", .{});
        const lv = args[2].fix();
        break :blk if (lv > 0) @intCast(lv) else 0;
    } else 0;

    const n = api.coll.vecCount(cands_v);
    const query = api.str.bytesOf(args[1]);
    const kw_line = try api.ns.kw("line");
    const kw_lower = try api.ns.kw("lower");
    const kw_score = try api.ns.kw("score");
    const kw_pos = try api.ns.kw("pos");

    const alloc = std.heap.page_allocator;
    const lines = alloc.alloc([]const u8, n) catch return api.err.throwf(.OutOfMemoryError, "fuzzy-search: oom", .{});
    defer alloc.free(lines);
    const lowers = alloc.alloc([]const u8, n) catch return api.err.throwf(.OutOfMemoryError, "fuzzy-search: oom", .{});
    defer alloc.free(lowers);
    const line_vals = alloc.alloc(Value, n) catch return api.err.throwf(.OutOfMemoryError, "fuzzy-search: oom", .{});
    defer alloc.free(line_vals);

    for (0..n) |i| {
        const item = api.coll.vecNth(cands_v, @intCast(i));
        if (item.is(.string)) {
            line_vals[i] = item;
            const b = api.str.bytesOf(item);
            lines[i] = b;
            lowers[i] = b;
        } else {
            const lv = try api.coll.mapGet(item, kw_line, .nil);
            const lowv = try api.coll.mapGet(item, kw_lower, lv);
            line_vals[i] = lv;
            lines[i] = if (lv.is(.string)) api.str.bytesOf(lv) else "";
            lowers[i] = if (lowv.is(.string)) api.str.bytesOf(lowv) else lines[i];
        }
    }

    var hits = fuzzy.searchTopK(alloc, lines, lowers, query, limit) catch return api.err.throwf(.OutOfMemoryError, "fuzzy-search: oom", .{});
    defer hits.deinit(alloc);

    var parsed = fuzzy.parseQuery(alloc, query) catch return api.err.throwf(.OutOfMemoryError, "fuzzy-search: oom", .{});
    defer parsed.deinit(alloc);

    var pos_u32: std.ArrayList(u32) = .empty;
    defer pos_u32.deinit(alloc);
    var pos_vals: std.ArrayList(Value) = .empty;
    defer pos_vals.deinit(alloc);

    const out_vals = alloc.alloc(Value, hits.items.len) catch return api.err.throwf(.OutOfMemoryError, "fuzzy-search: oom", .{});
    defer alloc.free(out_vals);

    for (hits.items, 0..) |hit, hi| {
        pos_u32.clearRetainingCapacity();
        if (parsed.sets.items.len > 0) {
            _ = fuzzy.matchParsed(&parsed, lines[hit.idx], lowers[hit.idx], &pos_u32, alloc) catch {};
        }
        pos_vals.clearRetainingCapacity();
        pos_vals.ensureTotalCapacity(alloc, pos_u32.items.len) catch return api.err.throwf(.OutOfMemoryError, "fuzzy-search: oom", .{});
        for (pos_u32.items) |p| pos_vals.appendAssumeCapacity(Value.makeFix(@intCast(p)));
        const pos_vec = try api.coll.vectorFrom(pos_vals.items);
        out_vals[hi] = try api.coll.mapFromKvs(&.{
            kw_line,  line_vals[hit.idx],
            kw_score, Value.makeFix(hit.score),
            kw_pos,   pos_vec,
        }, false);
    }
    return api.coll.vectorFrom(out_vals);
}

fn sgtg2TakeBackF(args: []Value) E!Value {
    if (args.len != 1) return api.err.throwf(.ArityException, "Wrong number of args ({d}) passed to: skal.native/sgtg2-take-back!", .{args.len});
    if (!args[0].isFix()) return api.err.throwf(.IllegalArgumentException, "sgtg2-take-back! takes an fd", .{});
    const fd = args[0].fix();
    return if (sgtg2.global.takeBack(if (fd >= 0 and fd <= std.math.maxInt(i32)) @intCast(fd) else -1)) .true else .false;
}

fn frecencyBumpF(args: []Value) E!Value {
    if (args.len != 2 or !args[0].isFix() or !args[1].isFix())
        return api.err.throwf(.IllegalArgumentException, "frecency-bump takes two integers", .{});
    const s: u64 = @intCast(@max(0, args[0].fix()));
    const a: u64 = @intCast(@max(0, args[1].fix()));
    return Value.makeFix(@intCast(frecency_core.bump_score(@min(s, frecency_core.max_score), @min(a, frecency_core.max_score))));
}

fn frecencyScoreF(args: []Value) E!Value {
    if (args.len != 2 or !args[0].isFix() or !args[1].isFix())
        return api.err.throwf(.IllegalArgumentException, "frecency-score takes two integers", .{});
    const s: u64 = @intCast(@max(0, args[0].fix()));
    const age: u64 = @intCast(@max(0, args[1].fix()));
    return Value.makeFix(@intCast(frecency_core.frecency_score(@min(s, frecency_core.max_score), age)));
}

fn frecencyAgingScaleF(args: []Value) E!Value {
    if (args.len != 2 or !args[0].isFix() or !args[1].isFix())
        return api.err.throwf(.IllegalArgumentException, "frecency-aging-scale takes two integers", .{});
    const total: u64 = @intCast(@max(0, args[0].fix()));
    const max_t: u64 = @intCast(@max(1, @min(args[1].fix(), 1_000_000_000_000)));
    return Value.makeFix(@intCast(frecency_core.aging_scale(total, max_t)));
}

fn frecencyApplyAgingF(args: []Value) E!Value {
    if (args.len != 2 or !args[0].isFix() or !args[1].isFix())
        return api.err.throwf(.IllegalArgumentException, "frecency-apply-aging takes two integers", .{});
    const s: u64 = @intCast(@max(0, args[0].fix()));
    const k: u64 = @intCast(@max(0, args[1].fix()));
    return Value.makeFix(@intCast(frecency_core.apply_aging(@min(s, frecency_core.max_score), @min(k, frecency_core.scale_unit))));
}

pub fn register() !void {
    const native_ns = try api.ns.findOrCreateNs(try api.ns.intern(null, "skal.native"));
    _ = try api.ns.defNative(native_ns, "keymap-edn", try api.builtins.makeNative("skal.native/keymap-edn", keymapEdnF));
    _ = try api.ns.defNative(native_ns, "term-size", try api.builtins.makeNative("skal.native/term-size", termSizeF));
    _ = try api.ns.defNative(native_ns, "proc-info", try api.builtins.makeNative("skal.native/proc-info", procInfoF));
    _ = try api.ns.defNative(native_ns, "display-width", try api.builtins.makeNative("skal.native/display-width", displayWidthF));
    _ = try api.ns.defNative(native_ns, "cut", try api.builtins.makeNative("skal.native/cut", cutF));
    _ = try api.ns.defNative(native_ns, "fuzzy-search", try api.builtins.makeNative("skal.native/fuzzy-search", fuzzySearchF));
    _ = try api.ns.defNative(native_ns, "frecency-bump", try api.builtins.makeNative("skal.native/frecency-bump", frecencyBumpF));
    _ = try api.ns.defNative(native_ns, "frecency-score", try api.builtins.makeNative("skal.native/frecency-score", frecencyScoreF));
    _ = try api.ns.defNative(native_ns, "frecency-aging-scale", try api.builtins.makeNative("skal.native/frecency-aging-scale", frecencyAgingScaleF));
    _ = try api.ns.defNative(native_ns, "frecency-apply-aging", try api.builtins.makeNative("skal.native/frecency-apply-aging", frecencyApplyAgingF));
    _ = try api.ns.defNative(native_ns, "sgtg2-active?", try api.builtins.makeNative("skal.native/sgtg2-active?", sgtg2ActiveF));
    _ = try api.ns.defNative(native_ns, "sgtg2-put-value!", try api.builtins.makeNative("skal.native/sgtg2-put-value!", sgtg2PutValueF));
    _ = try api.ns.defNative(native_ns, "sgtg2-hand-off!", try api.builtins.makeNative("skal.native/sgtg2-hand-off!", sgtg2HandOffF));
    _ = try api.ns.defNative(native_ns, "sgtg2-take-back!", try api.builtins.makeNative("skal.native/sgtg2-take-back!", sgtg2TakeBackF));
}

pub const libs = blk: {
    var out: [embedded.libs.len]snabb.Lib = undefined;
    for (embedded.libs, 0..) |l, i| {
        out[i] = .{ .name = l.name, .src = l.src };
    }
    break :blk out;
};
