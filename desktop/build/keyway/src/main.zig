//! keyway: the M1's key remapper and synthetic input, one process.
//!   keyway run [-c remap.edn] [--fallback FILE] [--socket PATH] [--owner UID:GID]   the daemon (root)
//!   keyway sim [-c remap.edn] [--trace] [--time] [FILE]   kanata-sim's format, for the tests
//!   keyway check [-c remap.edn]          compile the config and report
//!   keyway key 29:1 46:1 46:0 29:0       synthetic keys, through the remaps
//!   keyway raw 29:1 ...                  synthetic keys, past the remaps
//!   keyway chord ctrl+shift+t | type TEXT | focus CLASS | app NAME | state
//!   keyway move DX DY | click left|right|middle | wheel N | backlight [N|+N|-N]
//!   keyway grab | ungrab | reload | attach BENCH-DEVICE
//!   keyway bench [N]                     added latency of the live remapper (root)
const std = @import("std");
const config = @import("config.zig");
const edn = @import("edn.zig");
const engine = @import("engine.zig");
const sim = @import("sim.zig");
const daemon = @import("daemon.zig");
const client = @import("client.zig");
const bench = @import("bench.zig");
const sys = @import("sys.zig");

pub const default_config = "/etc/keyway/remap.edn";

/// The parsed file and compiled tables are static: one of each per process.
var doc: edn.Doc = .{ .src = "" };
var cfg: config.Config = .{};
var eng: engine.Engine = undefined;
var input_buf: [1 << 20]u8 = undefined;

pub fn main(init: std.process.Init.Minimal) !void {
    sys.environ = init.environ;
    var args_buf: [64][]const u8 = undefined;
    var argc: usize = 0;
    var it = std.process.Args.Iterator.init(init.args);
    _ = it.skip();
    while (it.next()) |a| {
        if (argc == args_buf.len) return fatal("too many arguments", .{});
        args_buf[argc] = a;
        argc += 1;
    }
    const args = args_buf[0..argc];
    if (args.len == 0) return usage();
    const cmd = args[0];
    var path: []const u8 = sys.getenv("KEYWAY_CONFIG") orelse default_config;
    var rest_buf: [64][]const u8 = undefined;
    var rest_len: usize = 0;
    var i: usize = 1;
    while (i < args.len) : (i += 1) {
        if (std.mem.eql(u8, args[i], "-c") and i + 1 < args.len) {
            path = args[i + 1];
            i += 1;
        } else {
            rest_buf[rest_len] = args[i];
            rest_len += 1;
        }
    }
    const rest = rest_buf[0..rest_len];

    if (std.mem.eql(u8, cmd, "sim")) {
        try load(path);
        eng = engine.Engine.init(&cfg);
        var trace = false;
        var timed = false;
        var file: ?[]const u8 = null;
        for (rest) |a| {
            if (std.mem.eql(u8, a, "--trace")) trace = true else if (std.mem.eql(u8, a, "--time")) timed = true else file = a;
        }
        const n = if (file) |f| try readFile(f, &input_buf) else try sys.readAll(0, &input_buf);
        var buf: [4096]u8 = undefined;
        var w = std.Io.File.stdout().writerStreaming(sys.io(), &buf);
        sim.run(&cfg, &eng, input_buf[0..n], &w.interface, trace) catch |err| {
            w.interface.flush() catch {};
            return fatal("sim: {s}", .{@errorName(err)});
        };
        try w.interface.flush();
        if (timed and sim.engine_events > 0)
            std.debug.print("engine: {d} key events, {d} ns each on average\n", .{ sim.engine_events, sim.engine_ns / sim.engine_events });
    } else if (std.mem.eql(u8, cmd, "check")) {
        try load(path);
        std.debug.print("{s}: {d} layers, {d} apps, {d} actions, {d} window classes\n", .{ path, cfg.layer_count, cfg.app_count, cfg.action_count, cfg.class_count });
    } else if (std.mem.eql(u8, cmd, "run")) {
        // --fallback FILE: the config to run when PATH fails to load, so a typo in
        // the user's remap.edn leaves the shipped remaps, not none.
        var fallback: ?[]const u8 = null;
        var run_args: [64][]const u8 = undefined;
        var run_len: usize = 0;
        var j: usize = 0;
        while (j < rest.len) : (j += 1) {
            if (std.mem.eql(u8, rest[j], "--fallback") and j + 1 < rest.len) {
                fallback = rest[j + 1];
                j += 1;
            } else {
                run_args[run_len] = rest[j];
                run_len += 1;
            }
        }
        if (tryLoad(path)) |msg| {
            const fb = fallback orelse return fatal("{s}", .{msg});
            std.debug.print("keyway: {s}; running {s}\n", .{ msg, fb });
            path = fb;
            try load(path);
        }
        eng = engine.Engine.init(&cfg);
        daemon.run(.{ .config_path = path, .doc = &doc, .cfg = &cfg, .eng = &eng, .args = run_args[0..run_len] }) catch |err|
            return fatal("run: {s}: {s} ({s})", .{ daemon.stage, @errorName(err), @tagName(sys.last_errno) });
    } else if (std.mem.eql(u8, cmd, "bench")) {
        try bench.run(rest);
    } else if (std.mem.eql(u8, cmd, "help") or std.mem.eql(u8, cmd, "--help")) {
        return usage();
    } else {
        std.process.exit(client.run(cmd, rest));
    }
}

/// Map PATH, parse it in place and compile it into cfg; exits on error.
fn load(path: []const u8) !void {
    if (tryLoad(path)) |msg| return fatal("{s}", .{msg});
}

var load_msg: [512]u8 = undefined;

/// As load, but returns why it failed instead of exiting.
fn tryLoad(path: []const u8) ?[]const u8 {
    const src = mapFile(path) catch |err|
        return std.fmt.bufPrint(&load_msg, "{s}: {s}", .{ path, @errorName(err) }) catch path;
    doc.parse(src) catch |err|
        return std.fmt.bufPrint(&load_msg, "{s}:{d}: {s}", .{ path, lineOf(src, doc.err_at), @errorName(err) }) catch path;
    config.compile(&cfg, &doc) catch
        return std.fmt.bufPrint(&load_msg, "{s}:{d}: {s}", .{ path, lineOf(src, cfg.err_at), cfg.errorMessage() }) catch path;
    return null;
}

pub fn mapFile(path: []const u8) ![]const u8 {
    const f = try sys.open(path, false);
    defer sys.close(f);
    const size = try sys.check(std.os.linux.lseek(f, 0, std.os.linux.SEEK.END));
    if (size == 0 or size > 1 << 20) return error.BadSize;
    const m = try std.posix.mmap(null, size, .{ .READ = true }, .{ .TYPE = .PRIVATE }, f, 0);
    return m[0..size];
}

pub fn lineOf(src: []const u8, at: u32) usize {
    return 1 + std.mem.count(u8, src[0..@min(at, src.len)], "\n");
}

fn readFile(path: []const u8, buf: []u8) !usize {
    const f = try sys.open(path, false);
    defer sys.close(f);
    return sys.readAll(f, buf);
}

fn usage() void {
    std.debug.print(
        \\usage: keyway run|sim|check|bench [-c remap.edn] ...
        \\       keyway key|raw CODE:VALUE ... | chord CHORD | type TEXT | focus CLASS
        \\       keyway app NAME | state | move DX DY | click BUTTON | wheel N | backlight [N|+N|-N]
        \\       keyway grab | ungrab | reload
        \\
    , .{});
    std.process.exit(2);
}

pub fn fatal(comptime fmt: []const u8, args: anytype) error{Fatal} {
    std.debug.print("keyway: " ++ fmt ++ "\n", args);
    std.process.exit(1);
}

test {
    _ = edn;
    _ = config;
    _ = engine;
    _ = @import("engine_test.zig");
    _ = @import("synth.zig");
    _ = daemon;
}
