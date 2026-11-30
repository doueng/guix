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
    const n: usize = if (args.len > 0) try std.fmt.parseInt(usize, args[0], 10) else 500;
    if (n == 0 or n > 10000) return error.BadCount;
    const target: []const u8 = if (args.len > 1) args[1] else "keyway";
    if (!std.mem.eql(u8, target, "keyway") and !std.mem.eql(u8, target, "kanata")) return report("bench [N] [keyway|kanata]");
    const bench_name: []const u8 = if (target[1] == 'e') "keyway-bench" else "kanata-bench";
    const src = sys.createUinput(bench_name, .{ .bustype = sys.BUS_VIRTUAL, .vendor = 0x6b77, .product = 3, .version = 1 }, &.{ f22, f23 }, false) catch {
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
