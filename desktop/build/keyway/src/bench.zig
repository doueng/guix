//! `keyway bench [N] [keyway|kanata]`, as root: the latency the live remapper
//! adds, keyway's by default. It creates a virtual keyboard: keyway-bench, which
//! keyway takes on `attach` and kanata's config excludes, or kanata-bench, which
//! kanata takes by itself (it watches /dev/input), so both can run while one is
//! measured. Then it times F23 from
//! the write into keyway-bench to the event on the remapper's own virtual
//! keyboard. F23 is bound nowhere, so the focused window ignores it. The held
//! case holds F22 first, the state in which kanata polls every millisecond.
const std = @import("std");
const linux = std.os.linux;
const sys = @import("sys.zig");
const client = @import("client.zig");

const f22 = 192;
const f23 = 193;

pub fn run(args: []const []const u8) !void {
    if (args.len > 0 and std.mem.eql(u8, args[0], "keys")) return keys(args[1..], false);
    if (args.len > 0 and std.mem.eql(u8, args[0], "chord")) return keys(args[1..], true);
    if (args.len > 0 and std.mem.eql(u8, args[0], "synth")) return synthCheck();
    const n: usize = if (args.len > 0) try std.fmt.parseInt(usize, args[0], 10) else 500;
    if (n == 0 or n > 10000) return error.BadCount;
    const target: []const u8 = if (args.len > 1) args[1] else "keyway";
    if (!std.mem.eql(u8, target, "keyway") and !std.mem.eql(u8, target, "kanata")) return report("bench [N] [keyway|kanata]");
    const bench_name: []const u8 = if (target[1] == 'e') "keyway-bench" else "kanata-bench";
    // kanata takes only devices that look like keyboards, so kanata-bench
    // declares every key; keyway attaches its own by name.
    var all: [768]u16 = undefined;
    const codes: []const u16 = if (bench_name[1] == 'e') &.{ f22, f23 } else sys.keyboardCodes(&all);
    const src = sys.createUinput(bench_name, .{ .bustype = sys.BUS_VIRTUAL, .vendor = 0x6b77, .product = 3, .version = 1 }, codes, false) catch {
        std.debug.print("keyway bench: /dev/uinput: {s} (run as root)\n", .{@tagName(sys.last_errno)});
        return error.Uinput;
    };
    defer _ = linux.ioctl(src, sys.UI_DEV_DESTROY, 0);
    std.Thread.sleep(300 * std.time.ns_per_ms);

    var name_buf: [80]u8 = undefined;
    var out_name: []const u8 = "";
    var out: i32 = -1;
    var src_path_buf: [32]u8 = undefined;
    var src_path: []const u8 = "";
    for (0..64) |i| {
        var pb: [32]u8 = undefined;
        const p = std.fmt.bufPrint(&pb, "/dev/input/event{d}", .{i}) catch unreachable;
        const f = sys.open(p, false) catch continue;
        const name = sys.deviceName(f, &name_buf);
        if (std.mem.eql(u8, name, bench_name)) {
            @memcpy(src_path_buf[0..p.len], p);
            src_path = src_path_buf[0..p.len];
            sys.close(f);
        } else if (out < 0 and std.mem.eql(u8, name, target)) {
            out = f;
            out_name = target;
        } else sys.close(f);
    }
    if (out < 0) return report("the remapper's virtual keyboard was not found; is it running?");
    if (src_path.len == 0) return report("the bench keyboard did not appear in /dev/input");
    if (std.mem.eql(u8, out_name, "keyway")) {
        var line: [64]u8 = undefined;
        var reply: [256]u8 = undefined;
        const req = try std.fmt.bufPrint(&line, "attach {s}\n", .{src_path});
        const got = client.request(req, &reply) catch return report("keyway's socket refused attach");
        if (!std.mem.startsWith(u8, got, "ok")) return report(got);
        std.Thread.sleep(100 * std.time.ns_per_ms);
    }
    try sys.setClockMonotonic(out);

    var idle: [10000]u64 = undefined;
    var held: [10000]u64 = undefined;
    measure(src, out, idle[0..n]) catch return report("no F23 came out of the remapper within a second");
    try key(src, f22, 1);
    std.Thread.sleep(5 * std.time.ns_per_ms);
    measure(src, out, held[0..n]) catch {};
    try key(src, f22, 0);
    print(out_name, "idle", idle[0..n]);
    print(out_name, "F22 held", held[0..n]);
}

/// `keyway bench keys CODE...`: press and release each key code on a keyway-bench
/// keyboard attached to keyway and print what keyway's virtual keyboard emits for
/// it, one line per code: `CODE -> C:V C:V ...`. The live check compares this with
/// `keyway sim`, for the M1's Fn, media, brightness and backlight keys.
/// `keyway bench chord CODE...` presses them all, then releases them in reverse,
/// and prints one line: the escape chord's check.
fn keys(args: []const []const u8, chord: bool) !void {
    var codes: [64]u16 = undefined;
    if (args.len == 0 or args.len > codes.len) return report("bench keys CODE... (1 to 64 codes)");
    for (args, 0..) |a, i| codes[i] = std.fmt.parseInt(u16, a, 10) catch return report("a code is a number");
    const src = sys.createUinput("keyway-bench", .{ .bustype = sys.BUS_VIRTUAL, .vendor = 0x6b77, .product = 3, .version = 1 }, codes[0..args.len], false) catch {
        std.debug.print("keyway bench: /dev/uinput: {s} (run as root)\n", .{@tagName(sys.last_errno)});
        return error.Uinput;
    };
    defer _ = linux.ioctl(src, sys.UI_DEV_DESTROY, 0);
    std.Thread.sleep(300 * std.time.ns_per_ms);
    var name_buf: [80]u8 = undefined;
    var out: i32 = -1;
    var src_path_buf: [32]u8 = undefined;
    var src_path: []const u8 = "";
    for (0..64) |i| {
        var pb: [32]u8 = undefined;
        const p = std.fmt.bufPrint(&pb, "/dev/input/event{d}", .{i}) catch unreachable;
        const f = sys.open(p, false) catch continue;
        const name = sys.deviceName(f, &name_buf);
        if (std.mem.eql(u8, name, "keyway-bench")) {
            @memcpy(src_path_buf[0..p.len], p);
            src_path = src_path_buf[0..p.len];
            sys.close(f);
        } else if (out < 0 and std.mem.eql(u8, name, "keyway")) out = f else sys.close(f);
    }
    if (out < 0) return report("keyway's virtual keyboard was not found; is it running?");
    if (src_path.len == 0) return report("the bench keyboard did not appear in /dev/input");
    var line: [64]u8 = undefined;
    var reply: [256]u8 = undefined;
    const got = client.request(try std.fmt.bufPrint(&line, "attach {s}\n", .{src_path}), &reply) catch return report("keyway's socket refused attach");
    if (!std.mem.startsWith(u8, got, "ok")) return report(got);
    std.Thread.sleep(100 * std.time.ns_per_ms);
    var buf: [64]sys.InputEvent = undefined;
    while ((sys.readEvents(out, &buf) catch 0) > 0) {}
    if (chord) {
        for (codes[0..args.len]) |c| {
            try key(src, c, 1);
            std.Thread.sleep(50 * std.time.ns_per_ms);
        }
        var j = args.len;
        while (j > 0) : (j -= 1) {
            try key(src, codes[j - 1], 0);
            std.Thread.sleep(20 * std.time.ns_per_ms);
        }
        std.Thread.sleep(250 * std.time.ns_per_ms);
        std.debug.print("chord ->", .{});
        while (true) {
            const n = sys.readEvents(out, &buf) catch 0;
            if (n == 0) break;
            for (buf[0..n]) |ev| if (ev.type == sys.EV_KEY and ev.value != 2) std.debug.print(" {d}:{d}", .{ ev.code, ev.value });
        }
        std.debug.print("\n", .{});
        return;
    }
    for (codes[0..args.len]) |c| {
        try key(src, c, 1);
        std.Thread.sleep(30 * std.time.ns_per_ms);
        try key(src, c, 0);
        std.Thread.sleep(250 * std.time.ns_per_ms);
        std.debug.print("{d} ->", .{c});
        while (true) {
            const n = sys.readEvents(out, &buf) catch 0;
            if (n == 0) break;
            for (buf[0..n]) |ev| if (ev.type == sys.EV_KEY and ev.value != 2) std.debug.print(" {d}:{d}", .{ ev.code, ev.value });
        }
        std.debug.print("\n", .{});
    }
}

/// `keyway bench synth`: the socket's synthetic keys come out of keyway's virtual
/// keyboard: `key` (through the remaps) as F23 and `raw` (past them) as F24, keys
/// bound nowhere. Prints each with its latency from the request.
fn synthCheck() !void {
    var name_buf: [80]u8 = undefined;
    var out: i32 = -1;
    for (0..64) |i| {
        var pb: [32]u8 = undefined;
        const p = std.fmt.bufPrint(&pb, "/dev/input/event{d}", .{i}) catch unreachable;
        const f = sys.open(p, false) catch continue;
        if (out < 0 and std.mem.eql(u8, sys.deviceName(f, &name_buf), "keyway")) out = f else sys.close(f);
    }
    if (out < 0) return report("keyway's virtual keyboard was not found; is it running?");
    try sys.setClockMonotonic(out);
    var reply: [256]u8 = undefined;
    for ([_][]const u8{ "key 193:1 193:0\n", "raw 194:1 194:0\n" }, [_]u16{ f23, 194 }) |req, code| {
        const t0 = sys.nowUs();
        const got = client.request(req, &reply) catch return report("keyway's socket refused");
        if (!std.mem.startsWith(u8, got, "ok")) return report(got);
        // The release can arrive in the same read as the press, so one wait sees both.
        const t1 = waitPressRelease(out, code) catch return report("a synthetic key or its release did not come out within a second");
        std.debug.print("synth {s}: {d} out after {d}us\n", .{ req[0..3], code, t1 -| t0 });
    }
}

fn report(msg: []const u8) error{Bench} {
    std.debug.print("keyway bench: {s}\n", .{msg});
    return error.Bench;
}

fn key(src: i32, code: u16, value: i32) !void {
    const evs = [_]sys.InputEvent{
        .{ .type = sys.EV_KEY, .code = code, .value = value },
        .{ .type = sys.EV_SYN, .code = sys.SYN_REPORT, .value = 0 },
    };
    try sys.writeAll(src, std.mem.sliceAsBytes(&evs));
}

/// Press and release F23 for each sample; the sample is the press's latency in us.
fn measure(src: i32, out: i32, samples: []u64) !void {
    for (samples) |*s| {
        for ([_]i32{ 1, 0 }) |v| {
            const t0 = sys.nowUs();
            try key(src, f23, v);
            const t1 = try waitFor(out, f23, v);
            if (v == 1) s.* = t1 -| t0;
        }
        std.Thread.sleep(2 * std.time.ns_per_ms);
    }
}

/// The time of CODE's press, once its release has come out too.
fn waitPressRelease(out: i32, code: u16) !u64 {
    var pfd = [_]linux.pollfd{.{ .fd = out, .events = linux.POLL.IN, .revents = 0 }};
    var buf: [16]sys.InputEvent = undefined;
    var pressed: ?u64 = null;
    while (true) {
        if (linux.poll(&pfd, 1, 1000) == 0) return error.Timeout;
        const n = try sys.readEvents(out, &buf);
        for (buf[0..n]) |ev| {
            if (ev.type != sys.EV_KEY or ev.code != code) continue;
            if (ev.value == 1) pressed = ev.us();
            if (ev.value == 0) if (pressed) |t| return t;
        }
    }
}

fn waitFor(out: i32, code: u16, value: i32) !u64 {
    var pfd = [_]linux.pollfd{.{ .fd = out, .events = linux.POLL.IN, .revents = 0 }};
    var buf: [16]sys.InputEvent = undefined;
    while (true) {
        const r = linux.poll(&pfd, 1, 1000);
        if (r == 0) return error.Timeout;
        const n = try sys.readEvents(out, &buf);
        for (buf[0..n]) |ev| {
            if (ev.type == sys.EV_KEY and ev.code == code and ev.value == value) return ev.us();
        }
    }
}

fn print(who: []const u8, case: []const u8, samples: []u64) void {
    std.mem.sort(u64, samples, {}, std.sort.asc(u64));
    const at = struct {
        fn f(s: []const u64, q: usize) u64 {
            return s[@min(s.len - 1, s.len * q / 100)];
        }
    }.f;
    std.debug.print("{s} {s}: n={d} p50={d}us p90={d}us p99={d}us max={d}us\n", .{
        who, case, samples.len, at(samples, 50), at(samples, 90), at(samples, 99), samples[samples.len - 1],
    });
}
