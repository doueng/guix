//! The daemon: one epoll loop over the UDP port, kaj.sock, the helper's pipes,
//! inotify and a timer. Nothing here waits or polls.
const std = @import("std");
const sys = @import("sys");
const amp = @import("amp.zig");
const peer = @import("peer.zig");
const kaj = @import("bridges/kaj.zig");
const helper = @import("bridges/helper.zig");
const biogate = @import("bridges/biogate.zig");
const Follows = @import("follow.zig").Follows;

const linux = std.os.linux;
const Allocator = std.mem.Allocator;
const Commands = peer.Commands;
const s_us = std.time.us_per_s;

/// How long after a phone was last heard its pane stream and the helper stay,
/// so that taking it out of a pocket shows the present at once.
const idle_after = 600 * s_us;
const kaj_retry = s_us / 2;
const kaj_answers_in = 5 * s_us;
const helper_retry = 5 * s_us;
const helper_answers_in = 120 * s_us;
/// One write to a watched directory is several events.
const settle = 20 * std.time.us_per_ms;
const max_upload = 32 << 20;

pub const Phone = struct {
    key: [32]u8,
    /// Signs biogate approvals, behind Face ID.
    approval: ?[32]u8 = null,
    name: []const u8,
};

pub const Options = struct {
    addr: [4]u8 = .{ 0, 0, 0, 0 },
    port: u16 = 8449,
    kaj_path: []const u8,
    /// A directory only this user can enter, for the status socket and uploads.
    run_dir: []const u8,
    helper_argv: [:null]const ?[*:0]const u8,
    server: peer.Ed25519.KeyPair,
    phones: []const Phone,
};

/// A SESSION_SEND whose pictures are still arriving on stream 2.
const Upload = struct { frame: amp.Frame, sizes: []usize, total: usize };

const Near = struct {
    kaj: kaj.Sub = .{},
    uploads: std.ArrayList(Upload) = .empty,
    follows: Follows = .{},
};

/// Who asked the helper or Kaj something.
const Ticket = struct {
    id: u16 = 0,
    phone: u8 = 0,
    conn: u64 = 0,
    req: u16 = 0,
    msg: amp.Msg = .inbox_sub,
    slot: ?Commands.Slot = null,
    until: u64 = 0,
    used: bool = false,
};

const Call = struct {
    fd: sys.fd_t = -1,
    ask: kaj.Ask = .status,
    ticket: u16 = 0,
    rx: std.ArrayList(u8) = .empty,
};

const Watch = struct { wd: i32, path: []u8, due: ?u64 = null };

const Tag = enum(u32) { udp, timer, inotify, status, helper_in, helper_out, kaj, call };

/// What a command must name so that asking twice runs it once.
fn once(msg: amp.Msg) bool {
    return switch (msg) {
        .decide_cmd, .router_say, .vent_cmd, .followup_cmd, .session_send, .jj_run, .heavy_cmd => true,
        else => false,
    };
}

fn replyOf(msg: amp.Msg) amp.Msg {
    return switch (msg) {
        .inbox_sub => .inbox_snapshot,
        .thread_get => .thread_data,
        .decide_cmd => .decide_ack,
        .transcript_get => .transcript_delta,
        .kaj_history_get => .kaj_history_data,
        .doc_get => .doc_chunk,
        else => msg,
    };
}

fn nowUs() u64 {
    return sys.monotonicNs() / std.time.ns_per_us;
}

fn wallUs() u64 {
    return @intCast(@divFloor(sys.nanoTimestamp(), std.time.ns_per_us));
}

fn check(rc: usize) sys.Error!usize {
    return switch (linux.errno(rc)) {
        .SUCCESS => rc,
        else => |e| sys.fail(e),
    };
}

pub const Gateway = struct {
    gpa: Allocator,
    opts: Options,
    /// Indexed alike: the pinned phones, their sessions and what each has open.
    peers: []peer.Peer,
    near: []Near,
    epoll: sys.fd_t,
    udp: sys.fd_t,
    timer: sys.fd_t,
    inotify: sys.fd_t,
    status: sys.fd_t,
    help: helper.Helper,
    help_after: u64 = 0,
    tickets: [256]Ticket = @splat(.{}),
    ticket_age: u8 = 0,
    calls: [8]Call = @splat(.{}),
    watches: std.ArrayList(Watch) = .empty,
    challenges: biogate.Challenges = .{},
    started: u64,
    stopping: std.atomic.Value(bool) = .init(false),

    pub fn init(gpa: Allocator, opts: Options) !Gateway {
        const boot_ms = wallUs() / 1000;
        const peers = try gpa.alloc(peer.Peer, opts.phones.len);
        errdefer gpa.free(peers);
        for (peers, opts.phones) |*p, phone| p.* = .init(gpa, phone.key, boot_ms);
        const near = try gpa.alloc(Near, opts.phones.len);
        errdefer gpa.free(near);
        @memset(near, .{});

        const epoll: sys.fd_t = @intCast(try check(linux.epoll_create1(linux.EPOLL.CLOEXEC)));
        errdefer sys.close(epoll);
        const udp = try sys.socket(linux.AF.INET, linux.SOCK.DGRAM | linux.SOCK.NONBLOCK | linux.SOCK.CLOEXEC, 0);
        errdefer sys.close(udp);
        const room: u32 = 1 << 20;
        _ = linux.setsockopt(udp, linux.SOL.SOCKET, linux.SO.RCVBUF, @ptrCast(&room), @sizeOf(u32));
        const at: linux.sockaddr.in = .{ .port = std.mem.nativeToBig(u16, opts.port), .addr = @bitCast(opts.addr) };
        try sys.bind(udp, @ptrCast(&at), @sizeOf(@TypeOf(at)));
        const timer: sys.fd_t = @intCast(try check(linux.timerfd_create(.MONOTONIC, .{ .NONBLOCK = true, .CLOEXEC = true })));
        errdefer sys.close(timer);
        const inotify: sys.fd_t = @intCast(try check(linux.inotify_init1(linux.IN.CLOEXEC | linux.IN.NONBLOCK)));
        errdefer sys.close(inotify);
        const status = try listen(opts.run_dir);
        errdefer sys.close(status);

        var g: Gateway = .{
            .gpa = gpa,
            .opts = opts,
            .peers = peers,
            .near = near,
            .epoll = epoll,
            .udp = udp,
            .timer = timer,
            .inotify = inotify,
            .status = status,
            .help = .{ .gpa = gpa, .argv = opts.helper_argv },
            .started = nowUs(),
        };
        try g.poll(udp, .udp, 0, linux.EPOLL.IN);
        try g.poll(timer, .timer, 0, linux.EPOLL.IN);
        try g.poll(inotify, .inotify, 0, linux.EPOLL.IN);
        try g.poll(status, .status, 0, linux.EPOLL.IN);
        return g;
    }

    /// The status socket is also what keeps a second gateway from starting.
    fn listen(run_dir: []const u8) !sys.fd_t {
        var buf: [108]u8 = undefined;
        const path = try std.fmt.bufPrint(&buf, "{s}/ctl.sock", .{run_dir});
        if (kaj.connect(path)) |fd| {
            sys.close(fd);
            return error.AlreadyRunning;
        } else |_| {}
        sys.unlink(path) catch {};
        const fd = try sys.socket(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.NONBLOCK | linux.SOCK.CLOEXEC, 0);
        errdefer sys.close(fd);
        var addr: linux.sockaddr.un = .{ .path = @splat(0) };
        @memcpy(addr.path[0..path.len], path);
        try sys.bind(fd, @ptrCast(&addr), @sizeOf(@TypeOf(addr)));
        try sys.listen(fd, 4);
        return fd;
    }

    pub fn deinit(g: *Gateway) void {
        g.help.deinit();
        for (g.near) |*n| {
            g.dropUploads(n);
            n.uploads.deinit(g.gpa);
            n.follows.forget(g.gpa);
            n.kaj.deinit(g.gpa);
        }
        for (g.peers) |*p| p.deinit();
        for (&g.calls) |*c| {
            if (c.fd >= 0) sys.close(c.fd);
            c.rx.deinit(g.gpa);
        }
        for (g.watches.items) |w| g.gpa.free(w.path);
        g.watches.deinit(g.gpa);
        g.challenges.deinit(g.gpa);
        for ([_]sys.fd_t{ g.epoll, g.udp, g.timer, g.inotify, g.status }) |fd| sys.close(fd);
        g.gpa.free(g.near);
        g.gpa.free(g.peers);
    }

    pub fn boundPort(g: *const Gateway) !u16 {
        var a: linux.sockaddr.in = undefined;
        var len: sys.socklen_t = @sizeOf(@TypeOf(a));
        try sys.getsockname(g.udp, @ptrCast(&a), &len);
        return std.mem.bigToNative(u16, a.port);
    }

    fn poll(g: *Gateway, fd: sys.fd_t, tag: Tag, index: usize, events: u32) !void {
        var ev: linux.epoll_event = .{ .events = events, .data = .{ .u64 = @as(u64, @intFromEnum(tag)) << 32 | index } };
        _ = try check(linux.epoll_ctl(g.epoll, linux.EPOLL.CTL_ADD, fd, &ev));
    }

    pub fn run(g: *Gateway) !void {
        while (!g.stopping.load(.acquire)) try g.step();
    }

    fn step(g: *Gateway) !void {
        g.arm();
        var events: [32]linux.epoll_event = undefined;
        const n = check(linux.epoll_wait(g.epoll, &events, events.len, -1)) catch |e| switch (e) {
            error.Unexpected => return e,
            else => 0,
        };
        for (events[0..n]) |ev| {
            const index: usize = @intCast(ev.data.u64 & 0xFFFF_FFFF);
            switch (@as(Tag, @enumFromInt(ev.data.u64 >> 32))) {
                .udp => try g.onUdp(),
                .timer => {
                    var fired: [8]u8 = undefined;
                    _ = sys.read(g.timer, &fired) catch {};
                },
                .inotify => g.onInotify(),
                .status => g.onStatus(),
                .helper_in => if (g.help.running()) g.help.flush() catch g.helperGone(),
                .helper_out => if (g.help.running()) try g.onHelper(),
                .kaj => g.onKaj(index),
                .call => try g.onCall(&g.calls[index]),
            }
        }
        try g.tick(nowUs());
        try g.send();
    }

    // Time

    fn recent(p: *const peer.Peer, now: u64) bool {
        return p.heard != 0 and now - p.heard < idle_after;
    }

    fn anyNear(g: *const Gateway, now: u64) bool {
        return for (g.peers) |*p| {
            if (recent(p, now)) break true;
        } else false;
    }

    fn wantsHelper(g: *const Gateway, now: u64) bool {
        return !g.help.running() and g.anyNear(now);
    }

    fn arm(g: *Gateway) void {
        const now = nowUs();
        var next: u64 = now + 60 * s_us;
        for (g.peers, g.near) |*p, *n| {
            if (p.deadline(now)) |d| next = @min(next, d);
            if (n.kaj.pane != 0 and n.kaj.fd < 0) next = @min(next, n.kaj.retry_at);
        }
        if (g.wantsHelper(now)) next = @min(next, g.help_after);
        for (g.watches.items) |w| next = @min(next, w.due orelse next);
        for (&g.tickets) |*t| if (t.used) {
            next = @min(next, t.until);
        };
        const at = @max(next, now + 1);
        const spec: linux.itimerspec = .{
            .it_interval = .{ .sec = 0, .nsec = 0 },
            .it_value = .{ .sec = @intCast(at / s_us), .nsec = @intCast(at % s_us * 1000) },
        };
        _ = linux.timerfd_settime(g.timer, .{ .ABSTIME = true }, &spec, null);
    }

    fn tick(g: *Gateway, now: u64) !void {
        for (g.peers, g.near) |*p, *n| {
            if (!recent(p, now) and n.kaj.pane != 0) {
                n.kaj.close();
                n.kaj.pane = 0;
                p.screen.reset(null);
            }
            if (n.kaj.pane != 0 and n.kaj.fd < 0 and now >= n.kaj.retry_at) g.follow(p, n, n.kaj.pane);
            // The phone starts over on its own when its pings go unanswered.
            if (p.session.authed and p.link.worn()) p.hangUp();
        }
        // Without it a connected phone would hear of nothing new until it asks.
        if (g.wantsHelper(now)) g.startHelper() catch {};
        if (g.help.running() and !g.anyNear(now)) g.stopHelper();
        g.catchUp(now);
        for (g.watches.items) |*w| if (w.due) |due| if (now >= due) {
            w.due = null;
            g.help.send(helper.changed, 0, w.path) catch {};
        };
        for (&g.tickets) |*t| if (t.used and now >= t.until) {
            for (&g.calls) |*c| if (c.fd >= 0 and c.ticket == t.id) g.endCall(c);
            try g.answer(t, replyOf(t.msg), amp.flag_error | amp.flag_final, "{\"error\":\"No answer in time; it may still happen\"}");
        };
    }

    // Phones

    fn onUdp(g: *Gateway) !void {
        var buf: [2048]u8 = undefined;
        // Bounded, so that a flood cannot keep the other sources waiting.
        for (0..64) |_| {
            var from: peer.Addr = .{};
            var len: sys.socklen_t = from.bytes.len;
            const n = check(linux.recvfrom(g.udp, &buf, buf.len, 0, @ptrCast(&from.bytes), &len)) catch return;
            from.len = @intCast(len);
            var fresh: u64 = 0;
            while (fresh == 0) _ = linux.getrandom(@ptrCast(&fresh), 8, 0);
            const clock: peer.Peer.Clock = .{ .us = nowUs(), .wall_ms = wallUs() / 1000, .fresh_conn = fresh };
            const routed = try peer.dispatch(g.peers, clock, from, buf[0..n]) orelse continue;
            try g.onEvent(g.indexOf(routed.peer), routed.event);
        }
    }

    fn indexOf(g: *const Gateway, p: *const peer.Peer) u8 {
        return @intCast(p - g.peers.ptr);
    }

    fn onEvent(g: *Gateway, i: u8, event: peer.Event) !void {
        const p = &g.peers[i];
        const n = &g.near[i];
        switch (event) {
            .hello => |h| {
                if (h.fresh) {
                    g.dropUploads(n);
                    g.challenges.forget(i);
                    n.follows.forget(g.gpa);
                } else n.follows.resumed(h.inbox_rev);
                g.startHelper() catch {};
                if (h.pane != 0 and h.pane != n.kaj.pane) g.follow(p, n, h.pane);
                g.tellChallenges(i);
            },
            .sub => |s| if (s.pane == 0) {
                n.kaj.close();
                n.kaj.pane = 0;
                p.screen.reset(null);
            } else if (s.pane != n.kaj.pane or n.kaj.fd < 0) {
                g.follow(p, n, s.pane);
            } else if (s.keyframe) p.screen.restart(),
            .input => |in| n.kaj.input(in) catch g.lostKaj(n),
            .stream => |stream| if (stream == 2) {
                if (p.link.arrived(2) > max_upload) return p.hangUp();
                try g.pumpUploads(i);
            } else while (p.link.receive(stream) catch |e| switch (e) {
                error.OutOfMemory => return error.OutOfMemory,
                // The stream has no frame boundary any more.
                else => return p.hangUp(),
            }) |f| {
                defer g.gpa.free(f.body);
                try g.onFrame(i, f);
            },
        }
    }

    fn send(g: *Gateway) !void {
        const now = nowUs();
        const wall_ms = wallUs() / 1000;
        var buf: [amp.max_packet]u8 = undefined;
        for (g.peers) |*p| {
            while (try p.poll(now, wall_ms, &g.opts.server, &buf)) |bytes| {
                const to = p.addr orelse break;
                // What the kernel refuses is lost like any other datagram.
                _ = linux.sendto(g.udp, bytes.ptr, bytes.len, linux.MSG.NOSIGNAL, @ptrCast(&to.bytes), to.len);
            }
        }
    }

    // Requests

    fn onFrame(g: *Gateway, i: u8, f: amp.Frame) !void {
        switch (f.msg) {
            .kaj_status => try g.askKaj(i, f, .status),
            .kaj_ctl => if (kaj.Ask.parse(g.gpa, f.body)) |ask| {
                try g.askKaj(i, f, ask);
            } else |_| g.refuse(i, f, "Not something the phone may ask of Kaj"),
            .session_send => try g.queueUpload(i, f),
            .biogate_response => {
                const body = g.challenges.judge(g.gpa, g.opts.phones[i].approval, wallUs() / 1000, f.body) catch |e| return switch (e) {
                    error.NoKey => g.refuse(i, f, "This phone has no approval key on the laptop"),
                    error.Expired => g.refuse(i, f, "That request is over"),
                    else => g.refuse(i, f, "The approval is not signed for that request"),
                };
                defer g.gpa.free(body);
                try g.askHelper(i, f, body);
            },
            .inbox_sub,
            .thread_get,
            .decide_cmd,
            .router_say,
            .vent_cmd,
            .followup_cmd,
            .sessions_list,
            .transcript_get,
            .kaj_history_get,
            .kaj_table_data,
            .jj_repos,
            .jj_log,
            .jj_change,
            .jj_diff_chunk,
            .jj_oplog,
            .jj_plan,
            .jj_run,
            .docs_list,
            .doc_get,
            .heavy_snap,
            .heavy_cmd,
            .machine_get,
            .machine_reboot,
            => try g.askHelper(i, f, f.body),
            else => g.refuse(i, f, "Not something this laptop answers"),
        }
    }

    fn refuse(g: *Gateway, i: u8, f: amp.Frame, comptime why: []const u8) void {
        g.tell(i, replyOf(f.msg), amp.flag_error | amp.flag_final, f.req, "{\"error\":\"" ++ why ++ "\"}");
    }

    /// A phone too far behind loses the frame; what it follows is made up for later.
    fn tell(g: *Gateway, i: u8, msg: amp.Msg, flags: u8, req: u16, body: []const u8) void {
        g.peers[i].link.send(msg.stream(), msg, flags, req, body) catch |e| if (e == error.Congested) g.near[i].follows.missed(msg);
    }

    fn take(g: *Gateway, i: u8, f: amp.Frame, for_us: u64) ?*Ticket {
        for (&g.tickets, 0..) |*t, at| if (!t.used) {
            g.ticket_age = @max(g.ticket_age +% 1, 1);
            t.* = .{
                .id = @as(u16, g.ticket_age) << 8 | @as(u16, @intCast(at)),
                .phone = i,
                .conn = g.peers[i].session.conn_id,
                .req = f.req,
                .msg = f.msg,
                .until = nowUs() + for_us,
                .used = true,
            };
            return t;
        };
        return null;
    }

    fn ticket(g: *Gateway, id: u16) ?*Ticket {
        const t = &g.tickets[id & 0xFF];
        return if (t.used and t.id == id) t else null;
    }

    /// Sends one frame of an answer to whoever waits for it now.
    fn answer(g: *Gateway, t: *Ticket, msg: amp.Msg, flags: u8, body: []const u8) !void {
        if (flags & amp.flag_final != 0) t.used = false;
        if (flags & amp.flag_error != 0) g.near[t.phone].follows.missed(t.msg);
        const p = &g.peers[t.phone];
        if (t.slot) |slot| {
            const d = p.commands.get(slot);
            if (d.ticket == t.id) {
                if (d.body) |b| g.gpa.free(b);
                d.body = null;
                d.body = try g.gpa.dupe(u8, body);
                d.msg = msg;
                d.flags = flags;
                // The phone may have asked again, in a later session.
                t.req = d.req;
                t.conn = d.conn;
            }
        }
        if (p.session.conn_id == t.conn) g.tell(t.phone, msg, flags, t.req, body);
    }

    /// The slot of a command that has not run, or null when it was answered here.
    fn claim(g: *Gateway, i: u8, f: amp.Frame) !?Commands.Slot {
        const Body = struct { cmd_id: []const u8 = "" };
        const parsed = std.json.parseFromSlice(Body, g.gpa, f.body, .{ .ignore_unknown_fields = true }) catch {
            g.refuse(i, f, "Not a command");
            return null;
        };
        defer parsed.deinit();
        const p = &g.peers[i];
        switch (p.commands.claim(g.gpa, parsed.value.cmd_id, f.req)) {
            .run => |slot| {
                p.commands.get(slot).conn = p.session.conn_id;
                return slot;
            },
            .seen => |slot| {
                const d = p.commands.get(slot);
                d.conn = p.session.conn_id;
                if (d.body) |b| g.tell(i, d.msg, d.flags, f.req, b);
            },
            .invalid => g.refuse(i, f, "The command has no usable cmd_id"),
        }
        return null;
    }

    fn askHelper(g: *Gateway, i: u8, f: amp.Frame, body: []const u8) !void {
        const slot = if (once(f.msg)) try g.claim(i, f) orelse return else null;
        try g.forward(i, f, slot, body);
    }

    fn forward(g: *Gateway, i: u8, f: amp.Frame, slot: ?Commands.Slot, body: []const u8) !void {
        const t = g.take(i, f, helper_answers_in) orelse {
            // Unanswered, this cmd_id would wait for ever.
            if (slot) |s| g.peers[i].commands.get(s).body = try g.gpa.dupe(u8, "{\"error\":\"The laptop is busy\"}");
            return g.refuse(i, f, "The laptop is busy");
        };
        t.slot = slot;
        if (slot) |s| g.peers[i].commands.get(s).ticket = t.id;
        g.startHelper() catch {};
        try g.near[i].follows.asks(g.gpa, f.msg, body);
        g.help.send(@intFromEnum(f.msg), t.id, body) catch {
            try g.answer(t, replyOf(f.msg), amp.flag_error | amp.flag_final, "{\"error\":\"varv does not answer on the laptop\"}");
        };
    }

    // Pictures

    fn queueUpload(g: *Gateway, i: u8, f: amp.Frame) !void {
        const Body = struct { images: []const struct { bytes: usize } = &.{} };
        const parsed = std.json.parseFromSlice(Body, g.gpa, f.body, .{ .ignore_unknown_fields = true }) catch
            return g.refuse(i, f, "Not a message");
        defer parsed.deinit();
        const sizes = try g.gpa.alloc(usize, parsed.value.images.len);
        errdefer g.gpa.free(sizes);
        var total: usize = 0;
        for (sizes, parsed.value.images) |*s, image| {
            s.* = image.bytes;
            total +|= image.bytes;
        }
        if (total > max_upload) {
            g.gpa.free(sizes);
            return g.refuse(i, f, "Those pictures are too large");
        }
        var kept = f;
        kept.body = try g.gpa.dupe(u8, f.body);
        errdefer g.gpa.free(kept.body);
        try g.near[i].uploads.append(g.gpa, .{ .frame = kept, .sizes = sizes, .total = total });
        try g.pumpUploads(i);
    }

    fn pumpUploads(g: *Gateway, i: u8) !void {
        const n = &g.near[i];
        while (n.uploads.items.len > 0) {
            const raw = try g.peers[i].link.takeRaw(2, n.uploads.items[0].total) orelse return;
            defer g.gpa.free(raw);
            const u = n.uploads.orderedRemove(0);
            defer g.freeUpload(u);
            const slot = try g.claim(i, u.frame) orelse continue;
            const body = try g.store(u, raw);
            defer g.gpa.free(body);
            try g.forward(i, u.frame, slot, body);
        }
    }

    /// Writes the pictures to files, which the helper deletes, and names them.
    fn store(g: *Gateway, u: Upload, raw: []const u8) ![]u8 {
        var arena_state: std.heap.ArenaAllocator = .init(g.gpa);
        defer arena_state.deinit();
        const arena = arena_state.allocator();
        const Body = struct { id: []const u8 = "", text: []const u8 = "", files: []const []const u8 = &.{} };
        var body = try std.json.parseFromSliceLeaky(Body, arena, u.frame.body, .{ .ignore_unknown_fields = true });
        const files = try arena.alloc([]const u8, u.sizes.len);
        var at: usize = 0;
        for (files, u.sizes) |*name, size| {
            var nonce: u64 = 0;
            _ = linux.getrandom(@ptrCast(&nonce), 8, 0);
            name.* = try std.fmt.allocPrint(arena, "{s}/{x}.jpg", .{ g.opts.run_dir, nonce });
            const fd = try sys.open(name.*, .{ .ACCMODE = .WRONLY, .CREAT = true, .EXCL = true, .CLOEXEC = true }, 0o600);
            defer sys.close(fd);
            const end = at + size;
            while (at < end) at += try sys.write(fd, raw[at..end]);
        }
        body.files = files;
        return std.json.Stringify.valueAlloc(g.gpa, body, .{});
    }

    fn freeUpload(g: *Gateway, u: Upload) void {
        g.gpa.free(u.frame.body);
        g.gpa.free(u.sizes);
    }

    fn dropUploads(g: *Gateway, n: *Near) void {
        for (n.uploads.items) |u| g.freeUpload(u);
        n.uploads.clearRetainingCapacity();
    }

    // Kaj

    fn follow(g: *Gateway, p: *peer.Peer, n: *Near, pane: u16) void {
        if (p.screen.pane != pane) p.screen.reset(pane);
        n.kaj.open(g.opts.kaj_path, pane, wallUs()) catch return g.lostKaj(n);
        g.poll(n.kaj.fd, .kaj, n - g.near.ptr, linux.EPOLL.IN) catch g.lostKaj(n);
    }

    fn lostKaj(_: *Gateway, n: *Near) void {
        n.kaj.close();
        n.kaj.retry_at = nowUs() + kaj_retry;
    }

    fn onKaj(g: *Gateway, i: usize) void {
        const n = &g.near[i];
        if (n.kaj.fd < 0) return;
        n.kaj.pump(g.gpa, &g.peers[i].screen) catch g.lostKaj(n);
    }

    fn askKaj(g: *Gateway, i: u8, f: amp.Frame, ask: kaj.Ask) !void {
        const c = for (&g.calls) |*c| {
            if (c.fd < 0) break c;
        } else return g.refuse(i, f, "Kaj is busy");
        const t = g.take(i, f, kaj_answers_in) orelse return g.refuse(i, f, "The laptop is busy");
        c.ask = ask;
        c.ticket = t.id;
        var buf: [32]u8 = undefined;
        g.call(c, ask.line(&buf)) catch try g.kajDown(t);
    }

    fn call(g: *Gateway, c: *Call, line: []const u8) !void {
        c.rx.clearRetainingCapacity();
        const fd = try kaj.connect(g.opts.kaj_path);
        errdefer sys.close(fd);
        if (try sys.send(fd, line) != line.len) return error.WouldBlock;
        try g.poll(fd, .call, (@intFromPtr(c) - @intFromPtr(&g.calls)) / @sizeOf(Call), linux.EPOLL.IN);
        c.fd = fd;
    }

    fn kajDown(g: *Gateway, t: *Ticket) !void {
        try g.answer(t, t.msg, amp.flag_error | amp.flag_final, "{\"error\":\"Kaj does not answer\"}");
    }

    fn endCall(_: *Gateway, c: *Call) void {
        sys.close(c.fd);
        c.fd = -1;
    }

    fn onCall(g: *Gateway, c: *Call) !void {
        if (c.fd < 0) return;
        if (try kaj.drain(g.gpa, c.fd, &c.rx)) return;
        g.endCall(c);
        const t = g.ticket(c.ticket) orelse return;
        const raw = c.rx.items;
        switch (c.ask) {
            .status => {
                const body = kaj.statusForPhone(g.gpa, raw) catch return g.kajDown(t);
                defer g.gpa.free(body);
                try g.answer(t, t.msg, amp.flag_final, body);
            },
            .select_tab => |id| {
                var buf: [32]u8 = undefined;
                const line = kaj.selectLine(g.gpa, raw, id, &buf) catch
                    return g.answer(t, t.msg, amp.flag_error | amp.flag_final, "{\"error\":\"That tab is closed\"}");
                // The same words answer the second question as for any other command.
                c.ask = .new_tab;
                g.call(c, line) catch try g.kajDown(t);
            },
            .new_tab, .close_tab => {
                if (raw.len == 0) return g.kajDown(t);
                const refused = std.mem.startsWith(u8, raw, "{\"ok\":false");
                try g.answer(t, t.msg, amp.flag_final | if (refused) amp.flag_error else 0, std.mem.trimEnd(u8, raw, "\n"));
            },
        }
    }

    // The helper

    fn startHelper(g: *Gateway) !void {
        if (g.help.running()) return;
        if (nowUs() < g.help_after) return error.Closed;
        g.help_after = nowUs() + helper_retry;
        try g.help.start();
        errdefer g.help.stop();
        try g.poll(g.help.out, .helper_out, 0, linux.EPOLL.IN);
        // Edge-triggered: a pipe with room is not news until it was full.
        try g.poll(g.help.in, .helper_in, 0, linux.EPOLL.OUT | linux.EPOLL.ET);
        for (g.near) |*n| n.follows.newHelper();
    }

    /// Ticket 0, so that what the helper answers goes out as pushes do.
    fn catchUp(g: *Gateway, now: u64) void {
        if (!g.help.running()) return;
        for (g.peers, g.near) |*p, *n| {
            if (!p.live(now)) continue;
            var queued: [4]usize = undefined;
            for (&queued, 0..) |*q, stream| q.* = p.link.queued(@intCast(stream));
            var buf: [40]u8 = undefined;
            while (n.follows.next(&buf, queued)) |ask| {
                g.help.send(@intFromEnum(ask.msg), 0, ask.body) catch return g.helperGone();
            }
        }
    }

    fn stopHelper(g: *Gateway) void {
        g.help.stop();
        while (g.watches.items.len > 0) g.unwatch(0);
    }

    fn helperGone(g: *Gateway) void {
        g.stopHelper();
        g.help_after = nowUs() + helper_retry;
        for (&g.tickets) |*t| if (t.used and !isKaj(t.msg)) {
            g.answer(t, replyOf(t.msg), amp.flag_error | amp.flag_final, "{\"error\":\"varv stopped before it answered; it may have happened\"}") catch {};
        };
    }

    fn isKaj(msg: amp.Msg) bool {
        return msg == .kaj_status or msg == .kaj_ctl;
    }

    fn onHelper(g: *Gateway) !void {
        const alive = try g.help.fill();
        while (g.help.next() catch return g.helperGone()) |f| {
            if (g.ticket(f.req)) |t| {
                // More to come shows that it is alive.
                t.until = nowUs() + helper_answers_in;
                try g.answer(t, f.msg, f.flags, f.body);
            } else if (f.req == 0) switch (@intFromEnum(f.msg)) {
                helper.watch => g.watch(f.body) catch {},
                helper.unwatch => for (g.watches.items, 0..) |w, at| {
                    if (!std.mem.eql(u8, w.path, f.body)) continue;
                    g.unwatch(at);
                    break;
                },
                else => {
                    if (f.msg == .biogate_challenge) {
                        g.challenges.add(g.gpa, f.body) catch {};
                        for (0..g.peers.len) |i| g.tellChallenges(@intCast(i));
                    } else for (g.peers, 0..) |*p, i| {
                        if (p.live(nowUs())) g.tell(@intCast(i), f.msg, f.flags, 0, f.body) else g.near[i].follows.missed(f.msg);
                    }
                },
            };
        }
        if (!alive) g.helperGone();
    }

    fn tellChallenges(g: *Gateway, i: u8) void {
        if (!g.peers[i].live(nowUs())) return;
        while (g.challenges.untold(i, wallUs() / 1000)) |body| g.tell(i, .biogate_challenge, amp.flag_final, 0, body);
    }

    // Files

    fn watch(g: *Gateway, path: []const u8) !void {
        const owned = try g.gpa.dupeSentinel(u8, path, 0);
        defer g.gpa.free(owned);
        const mask = linux.IN.CREATE | linux.IN.MODIFY | linux.IN.MOVED_TO | linux.IN.ONLYDIR;
        const wd: i32 = @intCast(try check(linux.inotify_add_watch(g.inotify, owned, mask)));
        for (g.watches.items) |w| if (w.wd == wd) return;
        const kept = try g.gpa.dupe(u8, path);
        errdefer g.gpa.free(kept);
        try g.watches.append(g.gpa, .{ .wd = wd, .path = kept });
    }

    fn unwatch(g: *Gateway, at: usize) void {
        const w = g.watches.swapRemove(at);
        _ = linux.inotify_rm_watch(g.inotify, w.wd);
        g.gpa.free(w.path);
    }

    fn onInotify(g: *Gateway) void {
        var buf: [4096]u8 align(@alignOf(linux.inotify_event)) = undefined;
        while (true) {
            const n = sys.read(g.inotify, &buf) catch return;
            var at: usize = 0;
            while (at < n) {
                const ev: *const linux.inotify_event = @ptrCast(@alignCast(buf[at..].ptr));
                at += @sizeOf(linux.inotify_event) + ev.len;
                for (g.watches.items) |*w| if (w.wd == ev.wd) {
                    w.due = w.due orelse nowUs() + settle;
                };
            }
        }
    }

    // `agents-gw status`

    fn onStatus(g: *Gateway) void {
        const fd = sys.accept(g.status, null, null, linux.SOCK.CLOEXEC | linux.SOCK.NONBLOCK) catch return;
        defer sys.close(fd);
        const body = g.report() catch return;
        defer g.gpa.free(body);
        _ = sys.send(fd, body) catch {};
    }

    fn report(g: *Gateway) ![]u8 {
        const Row = struct { name: []const u8, live: bool, @"heard-s": ?u64, @"rtt-us": u64, pane: u16, kaj: bool, retransmits: u64 };
        const rows = try g.gpa.alloc(Row, g.peers.len);
        defer g.gpa.free(rows);
        const now = nowUs();
        for (rows, g.peers, g.near, g.opts.phones) |*r, *p, *n, phone| r.* = .{
            .name = phone.name,
            .live = p.live(now),
            .@"heard-s" = if (p.heard == 0) null else (now - p.heard) / s_us,
            .@"rtt-us" = p.link.rtt.srtt,
            .pane = n.kaj.pane,
            .kaj = n.kaj.fd >= 0,
            .retransmits = p.link.retransmits,
        };
        return std.json.Stringify.valueAlloc(g.gpa, .{
            .port = try g.boundPort(),
            .@"up-s" = (now - g.started) / s_us,
            .helper = g.help.running(),
            .watches = g.watches.items.len,
            .phones = rows,
        }, .{});
    }
};
