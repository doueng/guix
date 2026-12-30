const std = @import("std");
const sys = @import("sys");
const posix = std.posix;
const limits = @import("limits");
const core = @import("ipc_core_malm");

const alloc = if (@import("builtin").link_libc) std.heap.c_allocator else std.heap.page_allocator;

pub const OutBuf = struct {
    data: []u8 = &.{},
    head: usize = 0,
    tail: usize = 0,

    pub fn pending(self: *const OutBuf) usize {
        return core.outbuf_pending(self.head, self.tail);
    }

    pub fn append2(self: *OutBuf, a: []const u8, b: []const u8, cap: usize) !void {
        const n = self.pending();
        if (!core.can_append(n, a.len, b.len, cap)) return error.Full;
        const add = a.len + b.len;
        if (self.tail + add > self.data.len) {
            if (self.head > 0) {
                std.mem.copyForwards(u8, self.data[0..n], self.data[self.head..self.tail]);
                self.head = 0;
                self.tail = n;
            }
            if (n + add > self.data.len) {
                const want = core.next_cap(self.data.len, n + add);
                self.data = try alloc.realloc(self.data, want);
            }
        }
        @memcpy(self.data[self.tail..][0..a.len], a);
        @memcpy(self.data[self.tail + a.len ..][0..b.len], b);
        self.tail += add;
    }

    pub fn append(self: *OutBuf, a: []const u8, cap: usize) !void {
        return self.append2(a, "", cap);
    }

    pub fn flush(self: *OutBuf, fd: posix.fd_t) !usize {
        var wrote: usize = 0;
        while (self.head < self.tail) {
            const n = sys.send(fd, self.data[self.head..self.tail]) catch |e| switch (e) {
                error.WouldBlock => return wrote,
                else => return e,
            };
            if (n == 0) return wrote;
            self.head += n;
            wrote += n;
        }
        self.head = 0;
        self.tail = 0;
        if (core.should_free_outbuf(self.data.len)) self.deinit();
        return wrote;
    }

    pub fn deinit(self: *OutBuf) void {
        if (self.data.len > 0) alloc.free(self.data);
        self.* = .{};
    }
};

pub const Client = struct {
    fd: posix.fd_t = -1,
    gen: u32 = 0,
    seq: u64 = 0,
    subscriber: bool = false,
    eof: bool = false,
    closing: bool = false,
    pending_replies: u32 = 0,
    last_active_ms: i64 = 0,
    dropped_events: u64 = 0,
    buf: [65536]u8 = undefined,
    len: usize = 0,
    out: OutBuf = .{},

    fn idle(self: *const Client) bool {
        return !self.subscriber and !self.closing and self.pending_replies == 0 and
            self.out.pending() == 0 and !(self.eof and self.len > 0) and
            std.mem.indexOfScalar(u8, self.buf[0..self.len], '\n') == null;
    }
};

pub fn ticket(idx: usize, gen: u32) u64 {
    return core.pack_ticket(idx, gen);
}

comptime {
    std.debug.assert(limits.ipc_clients_max <= 256);
}

pub const IpcServer = struct {
    listen_fd: posix.fd_t = -1,
    path_buf: [256]u8 = @splat(0),
    path_len: usize = 0,
    clients: [limits.ipc_clients_max]Client = @splat(.{}),
    busy: bool = false,
    evicted: u64 = 0,
    accept_seq: u64 = 0,

    pub fn start(self: *IpcServer, path: []const u8) !void {
        const n = @min(path.len, self.path_buf.len - 1);
        @memcpy(self.path_buf[0..n], path[0..n]);
        self.path_buf[n] = 0;
        self.path_len = n;

        sys.unlink(self.path_buf[0..n]) catch {};

        const fd = try sys.socket(posix.AF.UNIX, posix.SOCK.STREAM | posix.SOCK.NONBLOCK | posix.SOCK.CLOEXEC, 0);
        errdefer sys.close(fd);

        var addr: posix.sockaddr.un = .{ .family = posix.AF.UNIX, .path = @splat(0) };
        if (n >= addr.path.len) return error.PathTooLong;
        @memcpy(addr.path[0..n], path[0..n]);

        try sys.bind(fd, @ptrCast(&addr), @sizeOf(posix.sockaddr.un));
        try sys.listen(fd, limits.ipc_listen_backlog);
        self.listen_fd = fd;
    }

    pub fn stop(self: *IpcServer) void {
        for (&self.clients) |*cl| {
            if (cl.fd >= 0) self.closeClient(cl);
        }
        if (self.listen_fd >= 0) {
            sys.close(self.listen_fd);
            self.listen_fd = -1;
        }
        if (self.path_len > 0) {
            sys.unlink(self.path_buf[0..self.path_len]) catch {};
        }
    }

    pub fn pathSlice(self: *const IpcServer) []const u8 {
        return self.path_buf[0..self.path_len];
    }

    fn closeClient(self: *IpcServer, cl: *Client) void {
        _ = self;
        if (cl.fd >= 0) sys.close(cl.fd);
        cl.out.deinit();
        cl.fd = -1;
        cl.subscriber = false;
        cl.eof = false;
        cl.closing = false;
        cl.pending_replies = 0;
        cl.dropped_events = 0;
        cl.len = 0;
    }

    fn closeIfDone(self: *IpcServer, cl: *Client) void {
        if (cl.fd < 0) return;
        if (cl.closing and cl.out.pending() == 0) return self.closeClient(cl);
        if (cl.eof and cl.len == 0 and cl.pending_replies == 0 and !cl.subscriber and cl.out.pending() == 0)
            self.closeClient(cl);
    }

    fn freeSlot(self: *IpcServer) ?*Client {
        for (&self.clients) |*cl| {
            if (cl.fd < 0) return cl;
        }
        return null;
    }

    fn evictIdle(self: *IpcServer, now_ms: i64) ?*Client {
        var victim: ?*Client = null;
        for (&self.clients) |*cl| {
            if (cl.fd < 0 or !cl.idle()) continue;
            if (now_ms - cl.last_active_ms < limits.ipc_evict_idle_ms) continue;
            if (victim == null or cl.last_active_ms < victim.?.last_active_ms) victim = cl;
        }
        const v = victim orelse return null;
        self.closeClient(v);
        self.evicted += 1;
        return v;
    }

    fn listenReadable(self: *IpcServer) bool {
        var pfd = [_]posix.pollfd{.{ .fd = self.listen_fd, .events = posix.POLL.IN, .revents = 0 }};
        const n = sys.poll(&pfd, 0) catch return false;
        return n > 0 and (pfd[0].revents & posix.POLL.IN) != 0;
    }

    pub fn acceptPending(self: *IpcServer, now_ms: i64) void {
        if (self.listen_fd < 0) return;
        var guard: usize = 0;
        while (guard < limits.ipc_listen_backlog) : (guard += 1) {
            const slot = self.freeSlot() orelse blk: {
                if (!self.listenReadable()) return;
                break :blk self.evictIdle(now_ms) orelse return;
            };
            const cfd = sys.accept(self.listen_fd, null, null, posix.SOCK.NONBLOCK | posix.SOCK.CLOEXEC) catch return;
            const gen = slot.gen +% 1;
            self.accept_seq +%= 1;
            slot.* = .{ .fd = cfd, .gen = gen, .seq = self.accept_seq, .last_active_ms = now_ms };
        }
    }

    fn queueEvent(cl: *Client, line: []const u8) void {
        const cap = limits.ipc_subscriber_out_bytes_max;
        if (cl.dropped_events > 0) {
            var nb: [64]u8 = undefined;
            const notice = std.fmt.bufPrint(&nb, "{{:event :overflow :dropped {d}}}\n", .{cl.dropped_events}) catch unreachable;
            cl.out.append(notice, cap) catch {
                if (line.len > 0) cl.dropped_events += 1;
                return;
            };
            cl.dropped_events = 0;
        }
        if (line.len == 0) return;
        cl.out.append(line, cap) catch {
            cl.dropped_events += 1;
        };
    }

    pub fn broadcastEvent(self: *IpcServer, edn_line: []const u8) void {
        for (&self.clients) |*cl| {
            if (cl.fd < 0 or !cl.subscriber) continue;
            queueEvent(cl, edn_line);
            _ = cl.out.flush(cl.fd) catch {
                self.closeClient(cl);
            };
        }
    }

    fn takeLine(
        self: *IpcServer,
        cl: *Client,
        idx: usize,
        line: []const u8,
        ctx: anytype,
        comptime handler: fn (@TypeOf(ctx), u64, []const u8) bool,
    ) bool {
        _ = self;
        if (line.len == 0) return true;
        if (std.mem.eql(u8, line, ":subscribe")) {
            cl.subscriber = true;
            cl.out.append(":subscribed\n", limits.ipc_subscriber_out_bytes_max) catch {};
            return true;
        }
        cl.pending_replies += 1;
        if (handler(ctx, ticket(idx, cl.gen), line)) return true;
        cl.pending_replies -= 1;
        return false;
    }

    fn consume(cl: *Client, n: usize) void {
        const rest = cl.len - n;
        if (rest > 0) std.mem.copyForwards(u8, cl.buf[0..rest], cl.buf[n..cl.len]);
        cl.len = rest;
    }

    pub fn drainClients(
        self: *IpcServer,
        ctx: anytype,
        comptime handler: fn (@TypeOf(ctx), u64, []const u8) bool,
        now_ms: i64,
    ) void {
        self.busy = false;
        // Serve in accept order: slot order would let a newer connection in a low slot overtake an older one.
        var order: [limits.ipc_clients_max]u8 = undefined;
        var n_live: usize = 0;
        for (&self.clients, 0..) |*c, i| {
            if (c.fd < 0) continue;
            var j = n_live;
            while (j > 0 and self.clients[order[j - 1]].seq > c.seq) : (j -= 1) order[j] = order[j - 1];
            order[j] = @intCast(i);
            n_live += 1;
        }
        for (order[0..n_live]) |idx| {
            const cl = &self.clients[idx];
            if (cl.fd < 0) continue;
            if (cl.subscriber and cl.dropped_events > 0) queueEvent(cl, "");
            const wrote = cl.out.flush(cl.fd) catch {
                self.closeClient(cl);
                continue;
            };
            if (wrote > 0 and cl.out.pending() > 0) self.busy = true;
            if (cl.closing) {
                self.closeIfDone(cl);
                continue;
            }
            serve: while (true) {
                while (std.mem.indexOfScalar(u8, cl.buf[0..cl.len], '\n')) |nl| {
                    const line = std.mem.trim(u8, cl.buf[0..nl], " \r\t");
                    if (!self.takeLine(cl, idx, line, ctx, handler)) {
                        self.busy = true;
                        break :serve;
                    }
                    consume(cl, nl + 1);
                }
                if (cl.eof) {
                    const line = std.mem.trim(u8, cl.buf[0..cl.len], " \r\n\t");
                    if (!self.takeLine(cl, idx, line, ctx, handler)) {
                        self.busy = true;
                        break :serve;
                    }
                    cl.len = 0;
                    break :serve;
                }
                if (cl.out.pending() >= limits.ipc_read_pause_bytes) break :serve;
                if (cl.len >= cl.buf.len) {
                    cl.out.append("{:error \"request longer than 64 KB\"}\n", limits.ipc_reply_out_bytes_max) catch {};
                    cl.closing = true;
                    break :serve;
                }
                const n = sys.read(cl.fd, cl.buf[cl.len..]) catch |e| switch (e) {
                    error.WouldBlock => break :serve,
                    else => {
                        self.closeClient(cl);
                        break :serve;
                    },
                };
                cl.last_active_ms = now_ms;
                if (n == 0) {
                    cl.eof = true;
                } else {
                    cl.len += n;
                }
            }
            if (cl.fd >= 0) {
                _ = cl.out.flush(cl.fd) catch {
                    self.closeClient(cl);
                    continue;
                };
                self.closeIfDone(cl);
            }
        }
    }

    pub fn reply(self: *IpcServer, tk: u64, payload: []const u8) void {
        if (!core.ticket_slot_valid(tk)) return;
        const parts = core.unpack_ticket(tk);
        const cl = &self.clients[parts.idx];
        if (cl.fd < 0 or cl.gen != parts.gen) return;
        if (cl.pending_replies > 0) cl.pending_replies -= 1;
        const nl: []const u8 = if (payload.len == 0 or payload[payload.len - 1] != '\n') "\n" else "";
        const cap = limits.ipc_reply_out_bytes_max;
        if (payload.len + nl.len > cap) {
            var eb: [96]u8 = undefined;
            const msg = std.fmt.bufPrint(&eb, "{{:error \"reply of {d} bytes is over segel's IPC limit\"}}\n", .{payload.len}) catch unreachable;
            cl.out.append(msg, cap) catch {
                return self.closeClient(cl);
            };
        } else {
            cl.out.append2(payload, nl, cap) catch {
                return self.closeClient(cl);
            };
        }
        const wrote = cl.out.flush(cl.fd) catch {
            return self.closeClient(cl);
        };
        if (wrote > 0 and cl.out.pending() > 0) self.busy = true;
        self.closeIfDone(cl);
    }
};

pub fn runCtlClient(sock_path: []const u8, expr: []const u8) !void {
    const fd = try sys.socket(posix.AF.UNIX, posix.SOCK.STREAM | posix.SOCK.CLOEXEC, 0);
    defer sys.close(fd);

    var addr: posix.sockaddr.un = .{ .family = posix.AF.UNIX, .path = @splat(0) };
    if (sock_path.len >= addr.path.len) return error.PathTooLong;
    @memcpy(addr.path[0..sock_path.len], sock_path);
    try sys.connect(fd, @ptrCast(&addr), @sizeOf(posix.sockaddr.un));

    try writeAll(fd, expr);
    try writeAll(fd, "\n");
    try sys.shutdown(fd, .send);

    var buf: [4096]u8 = undefined;
    while (true) {
        const n = try sys.read(fd, &buf);
        if (n == 0) break;
        try writeAll(posix.STDOUT_FILENO, buf[0..n]);
    }
}

pub fn ctlRequest(sock_path: []const u8, expr: []const u8, out: []u8) ![]const u8 {
    const fd = try sys.socket(posix.AF.UNIX, posix.SOCK.STREAM | posix.SOCK.CLOEXEC, 0);
    defer sys.close(fd);
    var addr: posix.sockaddr.un = .{ .family = posix.AF.UNIX, .path = @splat(0) };
    if (sock_path.len >= addr.path.len) return error.PathTooLong;
    @memcpy(addr.path[0..sock_path.len], sock_path);
    try sys.connect(fd, @ptrCast(&addr), @sizeOf(posix.sockaddr.un));
    try writeAll(fd, expr);
    try writeAll(fd, "\n");
    try sys.shutdown(fd, .send);
    var n: usize = 0;
    while (n < out.len) {
        const k = try sys.read(fd, out[n..]);
        if (k == 0) break;
        n += k;
    }
    return std.mem.trimEnd(u8, out[0..n], "\n");
}

fn writeAll(fd: posix.fd_t, data: []const u8) !void {
    var off: usize = 0;
    while (off < data.len) off += try sys.write(fd, data[off..]);
}
