//! The daemon itself: real UDP on loopback, a stand-in for kaj.sock that types what
//! it is told to, and `cat` for the helper, whose pipes speak the same frames both ways.
const std = @import("std");
const sys = @import("sys");
const amp = @import("amp.zig");
const kaj = @import("bridges/kaj.zig");
const Gateway = @import("gateway.zig").Gateway;
const Client = @import("client.zig").Client;
const Ed25519 = @import("peer.zig").Ed25519;

const linux = std.os.linux;
const gpa = std.testing.allocator;
const ms = std.time.us_per_ms;
const pane = 7;

fn nowUs() u64 {
    return sys.monotonicNs() / std.time.ns_per_us;
}

fn readable(fd: sys.fd_t, wait_ms: i32) !bool {
    var fds = [1]std.posix.pollfd{.{ .fd = fd, .events = linux.POLL.IN, .revents = 0 }};
    return try sys.poll(&fds, wait_ms) > 0;
}

const FakeKaj = struct {
    fd: sys.fd_t,
    stop: std.atomic.Value(bool) = .init(false),
    failed: ?anyerror = null,

    fn listen(path: []const u8) !sys.fd_t {
        const fd = try sys.socket(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.CLOEXEC, 0);
        errdefer sys.close(fd);
        var addr: linux.sockaddr.un = .{ .path = @splat(0) };
        @memcpy(addr.path[0..path.len], path);
        try sys.bind(fd, @ptrCast(&addr), @sizeOf(@TypeOf(addr)));
        try sys.listen(fd, 4);
        return fd;
    }

    fn run(k: *FakeKaj) void {
        while (!k.stop.load(.acquire)) k.serve() catch |e| {
            k.failed = e;
            return;
        };
    }

    fn serve(k: *FakeKaj) !void {
        if (!try readable(k.fd, 10)) return;
        const fd = try sys.accept(k.fd, null, null, linux.SOCK.CLOEXEC);
        const thread = try std.Thread.spawn(.{}, talk, .{fd});
        thread.detach();
    }

    fn talk(fd: sys.fd_t) void {
        defer sys.close(fd);
        var buf: [4096]u8 = undefined;
        const n = sys.read(fd, &buf) catch return;
        if (std.mem.eql(u8, buf[0..n], "status\n")) {
            _ = sys.send(fd, "{\"ok\":true,\"active\":1,\"tabs\":[{\"id\":3},{\"id\":7,\"title\":\"zsh\"}]}\n") catch {};
            return;
        }
        if (!std.mem.eql(u8, buf[0..n], "phone.sub 7\n")) return;
        frame(fd, 1, 0, "$") catch return;
        var gen: u64 = 1;
        while (true) {
            const h = std.mem.bytesToValue(kaj.MsgHeader, exactly(fd, buf[0..kaj.MsgHeader.len]) catch return);
            const body = exactly(fd, buf[0..h.payload_len]) catch return;
            if (h.opcode != kaj.MsgHeader.phone_input) continue;
            gen += 1;
            frame(fd, gen, std.mem.readInt(u32, body[2..6], .little), body[9..]) catch return;
        }
    }

    fn exactly(fd: sys.fd_t, into: []u8) ![]u8 {
        var at: usize = 0;
        while (at < into.len) {
            const n = try sys.read(fd, into[at..]);
            if (n == 0) return error.Closed;
            at += n;
        }
        return into;
    }

    /// One row holding `text`, as Kaj sends it.
    fn frame(fd: sys.fd_t, gen: u64, applied: u32, text: []const u8) !void {
        var buf: [256]u8 = undefined;
        var w: amp.Writer = .{ .buf = &buf };
        const head: amp.PhoneDeltaHeader = .{
            .pane_id = pane,
            .gen = gen,
            .cols = 80,
            .rows = 2,
            .cursor_x = 0,
            .cursor_y = 0,
            .flags = if (gen == 1) amp.PhoneDeltaHeader.keyframe else 0,
            .app_kind = 0,
            .changed_rows = 1,
        };
        const row_len = 4 + 12 + text.len;
        const msg: kaj.MsgHeader = .{
            .opcode = kaj.MsgHeader.phone_delta,
            .payload_len = @intCast(amp.PhoneDeltaHeader.len + row_len),
            .req_id = applied,
        };
        w.bytes(std.mem.asBytes(&msg));
        w.bytes(std.mem.asBytes(&head));
        w.int(u16, 0);
        w.int(u16, 1);
        w.int(u64, 0);
        w.int(u16, 0);
        w.int(u16, @intCast(text.len));
        w.bytes(text);
        _ = try sys.send(fd, w.done());
    }
};

const Phone = struct {
    client: Client,
    fd: sys.fd_t = -1,
    port: u16,

    /// A new socket is a new source port, which is what a change of network looks like.
    fn move(p: *Phone) !void {
        if (p.fd >= 0) sys.close(p.fd);
        p.fd = try sys.socket(linux.AF.INET, linux.SOCK.DGRAM | linux.SOCK.CLOEXEC, 0);
        const to: linux.sockaddr.in = .{ .port = std.mem.nativeToBig(u16, p.port), .addr = @bitCast([4]u8{ 127, 0, 0, 1 }) };
        try sys.connect(p.fd, @ptrCast(&to), @sizeOf(@TypeOf(to)));
    }

    /// Sends what is due and takes at most one datagram.
    fn turn(p: *Phone) !void {
        var buf: [amp.max_packet]u8 = undefined;
        while (try p.client.poll(nowUs(), &buf)) |bytes| _ = try sys.send(p.fd, bytes);
        if (!try readable(p.fd, 5)) return;
        const n = try sys.read(p.fd, &buf);
        try p.client.onDatagram(nowUs(), buf[0..n]);
    }

    fn ask(p: *Phone, msg: amp.Msg, req: u16, body: []const u8) !amp.Frame {
        try p.client.link.send(msg.stream(), msg, amp.flag_final, req, body);
        const until = nowUs() + 5000 * ms;
        while (nowUs() < until) {
            try p.turn();
            while (try p.client.link.receive(msg.stream())) |f| {
                if (f.req == req) return f;
                gpa.free(f.body);
            }
        }
        return error.NoAnswer;
    }

    fn untilPushed(p: *Phone, body: []const u8) !void {
        const until = nowUs() + 15_000 * ms;
        while (nowUs() < until) {
            try p.turn();
            while (try p.client.link.receive(amp.Msg.inbox_sub.stream())) |f| {
                defer gpa.free(f.body);
                if (f.req == 0 and f.msg == .inbox_sub) return std.testing.expectEqualStrings(body, f.body);
            }
        }
        return error.NeverPushed;
    }

    fn shows(p: *Phone, text: []const u8) bool {
        const c = &p.client;
        return c.rows.items.len == 2 and std.mem.endsWith(u8, c.rows.items[0], text);
    }

    fn untilShows(p: *Phone, text: []const u8) !void {
        const until = nowUs() + 5000 * ms;
        while (!p.shows(text)) {
            if (nowUs() > until) {
                std.debug.print("waited for {s}, conn {x}, gen {d}, rows {d}\n", .{ text, p.client.conn, p.client.gen, p.client.rows.items.len });
                return error.NeverShown;
            }
            try p.turn();
        }
    }
};

fn runGateway(g: *Gateway, failed: *?anyerror) void {
    g.run() catch |e| {
        failed.* = e;
    };
}

test "a key typed on the phone is on its screen within 2 ms, also from a new address" {
    var dir_buf: [64]u8 = undefined;
    const dir = try std.fmt.bufPrintSentinel(&dir_buf, "/tmp/agents-gw-{d}", .{linux.getpid()}, 0);
    try sys.mkdirZ(dir, 0o700);
    var kaj_buf: [80]u8 = undefined;
    const kaj_path = try std.fmt.bufPrintSentinel(&kaj_buf, "{s}/kaj.sock", .{dir}, 0);
    var ctl_buf: [80]u8 = undefined;
    const ctl_path = try std.fmt.bufPrintSentinel(&ctl_buf, "{s}/ctl.sock", .{dir}, 0);
    defer {
        _ = linux.unlink(kaj_path);
        _ = linux.unlink(ctl_path);
        _ = linux.rmdir(dir);
    }

    var fake: FakeKaj = .{ .fd = try FakeKaj.listen(kaj_path) };
    defer sys.close(fake.fd);
    const kaj_thread = try std.Thread.spawn(.{}, FakeKaj.run, .{&fake});
    defer {
        fake.stop.store(true, .release);
        kaj_thread.join();
    }

    const phone_keys = try Ed25519.KeyPair.generateDeterministic(@splat(1));
    const server_keys = try Ed25519.KeyPair.generateDeterministic(@splat(2));
    var g = try Gateway.init(gpa, .{
        .addr = .{ 127, 0, 0, 1 },
        .port = 0,
        .kaj_path = kaj_path,
        .run_dir = dir,
        .helper_argv = &.{ "/usr/bin/env", "cat" },
        .server = server_keys,
        .phones = &.{.{ .key = phone_keys.public_key.toBytes(), .name = "test" }},
    });
    defer g.deinit();
    var failed: ?anyerror = null;
    var phone: Phone = .{ .port = try g.boundPort(), .client = .{
        .gpa = gpa,
        .keys = phone_keys,
        .server = server_keys.public_key.toBytes(),
        .link = .{ .gpa = gpa },
        .pane = pane,
    } };
    defer phone.client.deinit();
    try phone.move();
    defer sys.close(phone.fd);
    const thread = try std.Thread.spawn(.{}, runGateway, .{ &g, &failed });
    defer {
        g.stopping.store(true, .release);
        // The loop sleeps until something arrives.
        _ = sys.send(phone.fd, "wake") catch {};
        thread.join();
    }

    // One signed in the millisecond the gateway started, or before, is refused.
    for (0..100) |n| {
        phone.client.hello(@intCast(@divFloor(sys.nanoTimestamp(), std.time.ns_per_ms)), @splat(@truncate(n)));
        try phone.turn();
        if (phone.client.connected) break;
    }
    try phone.untilShows("$");
    const conn = phone.client.conn;

    var took: [300]u64 = undefined;
    for (&took, 1..) |*t, seq| {
        if (seq == 150) try phone.move();
        var text_buf: [8]u8 = undefined;
        const text = try std.fmt.bufPrint(&text_buf, "k{d}", .{seq});
        const from = nowUs();
        phone.client.input = .{ .pane = pane, .seq = @intCast(seq), .flags = 0, .bytes = text };
        try phone.untilShows(text);
        t.* = nowUs() - from;
        try std.testing.expectEqual(seq, phone.client.applied);
    }
    try std.testing.expectEqual(conn, phone.client.conn);
    std.mem.sort(u64, &took, {}, std.sort.asc(u64));
    errdefer std.debug.print("median {d} us, 99% {d} us\n", .{ took[150], took[297] });
    try std.testing.expect(took[150] < 2 * ms);

    const status = try phone.ask(.kaj_status, 1, "{}");
    defer gpa.free(status.body);
    try std.testing.expect(std.mem.startsWith(u8, status.body, "{\"active\":7,"));

    // Larger than a pipe and an LZ4 threshold.
    const long = try gpa.alloc(u8, 300_000);
    defer gpa.free(long);
    var rng: std.Random.DefaultPrng = .init(5);
    rng.random().bytes(long);
    const echoed = try phone.ask(.docs_list, 2, long);
    defer gpa.free(echoed.body);
    try std.testing.expectEqualSlices(u8, long, echoed.body);

    // `cat` pushes back what the gateway asks on the phone's behalf.
    const asked = try phone.ask(.inbox_sub, 3, "{}");
    gpa.free(asked.body);
    phone.client.inbox_rev = 41;
    phone.client.hello(@intCast(@divFloor(sys.nanoTimestamp(), std.time.ns_per_ms)), @splat(200));
    try phone.untilPushed("{\"since\":41}");
    try std.testing.expectEqual(conn, phone.client.conn);
    _ = linux.kill(g.help.pid, .KILL);
    try phone.untilPushed("{\"since\":41}");
    try std.testing.expectEqual(null, failed);
    try std.testing.expectEqual(null, fake.failed);
}
