//! agents-gw: the command line and the files it keeps.
const std = @import("std");
const sys = @import("sys");
const Gateway = @import("gateway.zig").Gateway;
const Phone = @import("gateway.zig").Phone;
const Ed25519 = @import("peer.zig").Ed25519;
const drain = @import("bridges/kaj.zig").drain;
const connect = @import("bridges/kaj.zig").connect;

const linux = std.os.linux;
const Allocator = std.mem.Allocator;

const usage =
    \\agents-gw: the laptop's end of the Agents app
    \\
    \\  agents-gw serve [--bind A.B.C.D] [--port N]
    \\  agents-gw keygen [--host NAME] [--port N]   make the laptop's key once, and print what to type into the phone
    \\  agents-gw keygen --phone NAME               also make a phone key, pin it and print its secret
    \\  agents-gw pair NAME PHONE-KEY [APPROVAL-KEY] pin a phone by the keys its System page shows
    \\  agents-gw paired                            exit 0 once serve can start, 78 before
    \\  agents-gw status
    \\
    \\Keys are in ~/.config/agents-gw (AGENTS_GW_CONFIG). serve reads them when it starts.
    \\
;

const default_port = 8449;

fn say(comptime fmt: []const u8, args: anytype) void {
    var buf: [2048]u8 = undefined;
    const text = std.fmt.bufPrint(&buf, fmt, args) catch return;
    _ = sys.write(1, text) catch {};
}

fn die(comptime fmt: []const u8, args: anytype) noreturn {
    var buf: [1024]u8 = undefined;
    _ = sys.write(2, std.fmt.bufPrint(&buf, "agents-gw: " ++ fmt ++ "\n", args) catch fmt) catch {};
    sys.exit(1);
}

/// EX_CONFIG. Not a crash: `serve` cannot run until someone pairs a phone.
const not_paired = 78;

fn dieUnpaired(todo: []const u8) noreturn {
    _ = sys.write(2, todo) catch {};
    sys.exit(not_paired);
}

const Args = struct {
    bind: [4]u8 = .{ 0, 0, 0, 0 },
    port: u16 = default_port,
    host: ?[]const u8 = null,
    phone: ?[]const u8 = null,
    words: [4][]const u8 = undefined,
    n: usize = 0,
};

fn parse(it: anytype) Args {
    var a: Args = .{};
    if (sys.getenv("AGENTS_GW_PORT")) |p| a.port = std.fmt.parseInt(u16, p, 10) catch die("AGENTS_GW_PORT is not a port", .{});
    while (it.next()) |w| {
        if (!std.mem.startsWith(u8, w, "--")) {
            if (a.n == a.words.len) die("too many words", .{});
            a.words[a.n] = w;
            a.n += 1;
            continue;
        }
        const v = it.next() orelse die("{s} needs a value", .{w});
        if (std.mem.eql(u8, w, "--port")) {
            a.port = std.fmt.parseInt(u16, v, 10) catch die("{s} is not a port", .{v});
        } else if (std.mem.eql(u8, w, "--bind")) {
            a.bind = ip4(v) orelse die("{s} is not an IPv4 address", .{v});
        } else if (std.mem.eql(u8, w, "--host")) {
            a.host = v;
        } else if (std.mem.eql(u8, w, "--phone")) {
            a.phone = v;
        } else die("unknown option {s}", .{w});
    }
    return a;
}

fn ip4(text: []const u8) ?[4]u8 {
    var out: [4]u8 = undefined;
    var parts = std.mem.splitScalar(u8, text, '.');
    for (&out) |*b| b.* = std.fmt.parseInt(u8, parts.next() orelse return null, 10) catch return null;
    return if (parts.next() == null) out else null;
}

fn configPath(arena: Allocator, name: []const u8) [:0]const u8 {
    const dir = if (sys.getenv("AGENTS_GW_CONFIG")) |d| d else blk: {
        const home = sys.getenv("HOME") orelse die("HOME is not set", .{});
        const config = std.fmt.allocPrintSentinel(arena, "{s}/.config", .{home}, 0) catch die("out of memory", .{});
        makeDir(config);
        break :blk std.fmt.allocPrintSentinel(arena, "{s}/agents-gw", .{config}, 0) catch die("out of memory", .{});
    };
    makeDir(dir);
    return std.fmt.allocPrintSentinel(arena, "{s}/{s}", .{ dir, name }, 0) catch die("out of memory", .{});
}

fn makeDir(path: [:0]const u8) void {
    sys.mkdirZ(path, 0o700) catch |e| if (e != error.PathAlreadyExists) die("cannot make {s}: {t}", .{ path, e });
}

fn readFile(arena: Allocator, path: [:0]const u8) !?[]const u8 {
    const fd = sys.openZ(path, .{ .CLOEXEC = true }, 0) catch |e| return if (e == error.FileNotFound) null else e;
    defer sys.close(fd);
    var out: std.ArrayList(u8) = .empty;
    _ = try drain(arena, fd, &out);
    return out.items;
}

fn writeFile(path: [:0]const u8, flags: sys.O, text: []const u8) !void {
    var f = flags;
    f.ACCMODE = .WRONLY;
    f.CREAT = true;
    f.CLOEXEC = true;
    const fd = try sys.openZ(path, f, 0o600);
    defer sys.close(fd);
    if (try sys.write(fd, text) != text.len) return error.NoSpaceLeft;
}

fn hex32(text: []const u8) ?[32]u8 {
    var out: [32]u8 = undefined;
    if (text.len != 64) return null;
    _ = std.fmt.hexToBytes(&out, text) catch return null;
    return out;
}

fn newKeys() Ed25519.KeyPair {
    while (true) {
        var seed: [32]u8 = undefined;
        if (linux.getrandom(&seed, seed.len, 0) != seed.len) die("no random numbers", .{});
        return Ed25519.KeyPair.generateDeterministic(seed) catch continue;
    }
}

fn serverKeys(arena: Allocator, make: bool) !Ed25519.KeyPair {
    const path = configPath(arena, "server.key");
    if (try readFile(arena, path)) |text| {
        const seed = hex32(std.mem.trim(u8, text, " \n")) orelse die("{s} is not a key", .{path});
        return Ed25519.KeyPair.generateDeterministic(seed) catch die("{s} is not a key", .{path});
    }
    if (!make) dieUnpaired("agents-gw: no key yet: run agents-gw keygen\n");
    const keys = newKeys();
    try writeFile(path, .{ .EXCL = true }, &(std.fmt.bytesToHex(keys.secret_key.seed(), .lower) ++ "\n".*));
    return keys;
}

/// One phone a line: its key, its approval key or -, its name.
fn readPhones(arena: Allocator) ![]const Phone {
    const path = configPath(arena, "phones");
    var out: std.ArrayList(Phone) = .empty;
    var lines = std.mem.tokenizeScalar(u8, try readFile(arena, path) orelse "", '\n');
    while (lines.next()) |line| {
        var words = std.mem.tokenizeScalar(u8, line, ' ');
        const key = hex32(words.next() orelse continue) orelse die("{s}: not a phone: {s}", .{ path, line });
        const second = words.next() orelse "-";
        const approval = if (std.mem.eql(u8, second, "-")) null else hex32(second) orelse die("{s}: not a phone: {s}", .{ path, line });
        try out.append(arena, .{ .key = key, .approval = approval, .name = words.next() orelse "phone" });
    }
    if (out.items.len > 64) die("{s}: more than 64 phones", .{path});
    return out.items;
}

fn pair(arena: Allocator, name: []const u8, key: [32]u8, approval: ?[32]u8) !void {
    if (name.len == 0 or std.mem.indexOfAny(u8, name, " \n") != null) die("a name is one word", .{});
    for (try readPhones(arena)) |p| {
        if (std.mem.eql(u8, &p.key, &key)) die("that phone is pinned already, as {s}", .{p.name});
    }
    const second: []const u8 = if (approval) |a| try std.fmt.allocPrint(arena, "{s}", .{std.fmt.bytesToHex(a, .lower)}) else "-";
    const line = try std.fmt.allocPrint(arena, "{s} {s} {s}\n", .{ std.fmt.bytesToHex(key, .lower), second, name });
    try writeFile(configPath(arena, "phones"), .{ .APPEND = true }, line);
}

fn keygen(arena: Allocator, a: Args) !void {
    const server = std.fmt.bytesToHex((try serverKeys(arena, true)).public_key.toBytes(), .lower);
    const host = a.host orelse std.mem.trim(u8, try readFile(arena, "/etc/hostname") orelse "laptop", " \n");
    say("Laptop key  {s}\nPairing     agents://pair?host={s}&port={d}&key={s}", .{ server, host, a.port, server });
    if (a.phone) |name| {
        const keys = newKeys();
        try pair(arena, name, keys.public_key.toBytes(), null);
        // Printed once and kept nowhere: whoever has this is that phone.
        say("&phone={s}", .{std.fmt.bytesToHex(keys.secret_key.seed(), .lower)});
    }
    say("\n", .{});
}

fn runDir(arena: Allocator) ![:0]const u8 {
    const runtime = sys.getenv("XDG_RUNTIME_DIR") orelse die("XDG_RUNTIME_DIR is not set", .{});
    const dir = try std.fmt.allocPrintSentinel(arena, "{s}/agents-gw", .{runtime}, 0);
    makeDir(dir);
    return dir;
}

/// The helper runs on varv's own classpath, from the checkout the desktop uses.
fn helperArgv(arena: Allocator) ![:null]const ?[*:0]const u8 {
    if (sys.getenv("AGENTS_GW_HELPER")) |exe| {
        const argv = try arena.allocSentinel(?[*:0]const u8, 1, null);
        argv[0] = exe;
        return argv;
    }
    const root = sys.getenv("AGENTS_GW_ROOT") orelse
        try std.fmt.allocPrintSentinel(arena, "{s}/guix", .{sys.getenv("HOME") orelse die("HOME is not set", .{})}, 0);
    const argv = try arena.allocSentinel(?[*:0]const u8, 5, null);
    argv[0] = "/usr/bin/env";
    argv[1] = "snabb";
    argv[2] = "--config";
    argv[3] = try std.fmt.allocPrintSentinel(arena, "{s}/projects/varv/bb.edn", .{root}, 0);
    argv[4] = try std.fmt.allocPrintSentinel(arena, "{s}/projects/agents-gw/src/bridges/helper.clj", .{root}, 0);
    return argv;
}

const Paired = struct { phones: []const Phone, server: Ed25519.KeyPair };

fn paired(arena: Allocator) !Paired {
    const phones = try readPhones(arena);
    if (phones.len == 0) dieUnpaired("agents-gw: no phone is pinned: run agents-gw keygen, then agents-gw pair\n");
    return .{ .phones = phones, .server = try serverKeys(arena, false) };
}

fn serve(arena: Allocator, a: Args) !void {
    const keys = try paired(arena);
    const kaj_path = sys.getenv("KAJ_SOCK") orelse
        try std.fmt.allocPrintSentinel(arena, "{s}/kaj/kaj.sock", .{sys.getenv("XDG_RUNTIME_DIR") orelse "/run"}, 0);
    var g = Gateway.init(std.heap.smp_allocator, .{
        .addr = a.bind,
        .port = a.port,
        .kaj_path = kaj_path,
        .run_dir = try runDir(arena),
        .helper_argv = try helperArgv(arena),
        .server = keys.server,
        .phones = keys.phones,
    }) catch |e| switch (e) {
        error.AlreadyRunning => die("another one is serving", .{}),
        error.AddressInUse => die("port {d} is taken", .{a.port}),
        error.AddressNotAvailable => die("that address is not up; is Tailscale running?", .{}),
        else => return e,
    };
    defer g.deinit();
    say("agents-gw: serving {d} phone(s) on port {d}\n", .{ keys.phones.len, a.port });
    try g.run();
}

fn status(arena: Allocator) !void {
    const path = try std.fmt.allocPrint(arena, "{s}/ctl.sock", .{try runDir(arena)});
    const fd = connect(path) catch die("not serving", .{});
    defer sys.close(fd);
    var out: std.ArrayList(u8) = .empty;
    var fds = [1]std.posix.pollfd{.{ .fd = fd, .events = linux.POLL.IN, .revents = 0 }};
    while (try sys.poll(&fds, 2000) > 0) if (!try drain(arena, fd, &out)) break;
    if (out.items.len == 0) die("no answer", .{});
    _ = try sys.write(1, out.items);
    say("\n", .{});
}

pub fn main(init: std.process.Init.Minimal) !void {
    var arena_state: std.heap.ArenaAllocator = .init(std.heap.page_allocator);
    defer arena_state.deinit();
    const arena = arena_state.allocator();
    var it = init.args.iterate();
    _ = it.next();
    const cmd = it.next() orelse "help";
    const a = parse(&it);
    if (std.mem.eql(u8, cmd, "serve")) return serve(arena, a);
    if (std.mem.eql(u8, cmd, "paired")) {
        _ = try paired(arena);
        return;
    }
    if (std.mem.eql(u8, cmd, "keygen")) return keygen(arena, a);
    if (std.mem.eql(u8, cmd, "status")) return status(arena);
    if (std.mem.eql(u8, cmd, "pair")) {
        if (a.n < 2) die("pair NAME PHONE-KEY [APPROVAL-KEY]", .{});
        const key = hex32(a.words[1]) orelse die("a key is 64 hex digits", .{});
        const approval = if (a.n > 2) hex32(a.words[2]) orelse die("a key is 64 hex digits", .{}) else null;
        try pair(arena, a.words[0], key, approval);
        return say("Pinned {s}. Run herd restart agents-gw to let it in.\n", .{a.words[0]});
    }
    say(usage, .{});
}
