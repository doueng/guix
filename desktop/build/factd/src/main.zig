const std = @import("std");
const linux = std.os.linux;
const posix = std.posix;
const sys = @import("sys");
const facts = @import("facts");
const fmt = facts.format;
const ring_mod = facts.ring;
const store_mod = facts.store;
const wire_mod = facts.wire;

var g_stop = std.atomic.Value(bool).init(false);

fn handleSignal(_: linux.SIG) callconv(.c) void {
    g_stop.store(true, .release);
}

fn installSignalHandlers() void {
    const act = linux.Sigaction{
        .handler = .{ .handler = handleSignal },
        .mask = linux.sigemptyset(),
        .flags = 0,
    };
    _ = linux.sigaction(.TERM, &act, null);
    _ = linux.sigaction(.INT, &act, null);
    const ign = linux.Sigaction{
        .handler = .{ .handler = linux.SIG.IGN },
        .mask = linux.sigemptyset(),
        .flags = 0,
    };
    _ = linux.sigaction(.PIPE, &ign, null);
}

const OpenRing = struct {
    name: []u8,
    ring: ring_mod.SpscRing,
    torn_logged: u64 = 0,
};

const MAX_SUBSCRIBERS = 32;

const Server = struct {
    gpa: std.mem.Allocator,
    writer: store_mod.StoreWriter,
    rings_dir: []u8,
    sock_path: []u8,
    listen_fd: sys.socket_t,
    wake_fd: sys.fd_t,
    wake_count: u64 = 0,
    // Per-minute drain window, written back as :factd/* facts so obs can audit wake latency and batch cost.
    mt_lat_max_ns: i64 = 0,
    mt_batch_max_ns: i64 = 0,
    mt_batch_sum_ns: i64 = 0,
    mt_batches: u64 = 0,
    mt_last_emit_ns: i64 = 0,
    rings: std.ArrayListUnmanaged(OpenRing) = .empty,
    subscribers: [MAX_SUBSCRIBERS]sys.fd_t = @splat(-1),
    retention_days: i64 = 90,
    last_prune_ns: i64 = 0,
    last_scan_ns: i64 = 0,
    failed_ring_batches: u64 = 0,
    last_fail_log_ns: i64 = 0,

    pub fn init(gpa: std.mem.Allocator, state_dir: []const u8, runtime_dir: []const u8, cfg: store_mod.StoreConfig, retention_days: i64) !Server {
        try ring_mod.ensureDir0700(state_dir);
        try ring_mod.ensureDir0700(runtime_dir);

        const rings_dir = try std.fmt.allocPrint(gpa, "{s}/rings", .{runtime_dir});
        errdefer gpa.free(rings_dir);
        try ring_mod.ensureDir0700(rings_dir);

        const sock_path = try std.fmt.allocPrint(gpa, "{s}/factd.sock", .{runtime_dir});
        errdefer gpa.free(sock_path);

        var writer = try store_mod.StoreWriter.open(gpa, state_dir, cfg);
        errdefer writer.close();

        sys.unlink(sock_path) catch {};
        const addr = try wire_mod.makeUnixAddr(sock_path);
        const lfd = sys.socket(posix.AF.UNIX, posix.SOCK.STREAM | posix.SOCK.NONBLOCK | posix.SOCK.CLOEXEC, 0) catch return error.SocketFailed;
        errdefer sys.close(lfd);
        sys.bind(lfd, @ptrCast(&addr), @sizeOf(posix.sockaddr.un)) catch return error.BindFailed;
        var spz: [sys.max_path_bytes]u8 = undefined;
        @memcpy(spz[0..sock_path.len], sock_path);
        spz[sock_path.len] = 0;
        _ = linux.fchmodat(linux.AT.FDCWD, @ptrCast(&spz), 0o600);
        sys.listen(lfd, 32) catch return error.ListenFailed;

        const efd_rc = linux.eventfd(0, linux.EFD.CLOEXEC | linux.EFD.NONBLOCK);
        if (linux.errno(efd_rc) != .SUCCESS) return error.EventFdFailed;
        const wake_fd: sys.fd_t = @intCast(efd_rc);
        errdefer sys.close(wake_fd);

        return .{
            .gpa = gpa,
            .writer = writer,
            .rings_dir = rings_dir,
            .sock_path = sock_path,
            .listen_fd = lfd,
            .wake_fd = wake_fd,
            .retention_days = retention_days,
            .last_prune_ns = @intCast(sys.nanoTimestamp()),
        };
    }

    pub fn deinit(self: *Server) void {
        for (self.rings.items) |*r| {
            r.ring.close();
            self.gpa.free(r.name);
        }
        self.rings.deinit(self.gpa);
        for (&self.subscribers) |*fd| {
            if (fd.* >= 0) {
                sys.close(fd.*);
                fd.* = -1;
            }
        }
        if (self.wake_fd >= 0) {
            sys.close(self.wake_fd);
            self.wake_fd = -1;
        }
        if (self.listen_fd >= 0) {
            sys.close(self.listen_fd);
            self.listen_fd = -1;
        }
        sys.unlink(self.sock_path) catch {};
        self.writer.close();
        self.gpa.free(self.rings_dir);
        self.gpa.free(self.sock_path);
    }

    fn hasRing(self: *const Server, name: []const u8) bool {
        for (self.rings.items) |r| {
            if (std.mem.eql(u8, r.name, name)) return true;
        }
        return false;
    }

    pub fn scanRingsDir(self: *Server) void {
        const dfd = sys.open(self.rings_dir, .{ .ACCMODE = .RDONLY, .DIRECTORY = true, .CLOEXEC = true }, 0) catch return;
        defer sys.close(dfd);

        var buf: [8192]u8 align(@alignOf(linux.dirent64)) = undefined;
        while (true) {
            const rc = linux.getdents64(dfd, &buf, buf.len);
            if (linux.errno(rc) != .SUCCESS or rc == 0) break;
            var pos: usize = 0;
            while (pos < rc) {
                const de: *const linux.dirent64 = @ptrCast(@alignCast(&buf[pos]));
                const name_ptr: [*:0]const u8 = @ptrCast(&de.name);
                const name = std.mem.sliceTo(name_ptr, 0);
                if (std.mem.endsWith(u8, name, ".ring") and !self.hasRing(name)) {
                    var pbuf: [sys.max_path_bytes]u8 = undefined;
                    if (std.fmt.bufPrint(&pbuf, "{s}/{s}", .{ self.rings_dir, name })) |full_path| {
                        if (ring_mod.SpscRing.openExisting(full_path)) |opened| {
                            if (self.gpa.dupe(u8, name)) |name_copy| {
                                self.rings.append(self.gpa, .{ .name = name_copy, .ring = opened }) catch {
                                    var tmp = opened;
                                    tmp.close();
                                    self.gpa.free(name_copy);
                                };
                            } else |_| {
                                var tmp = opened;
                                tmp.close();
                            }
                        } else |_| {}
                    } else |_| {}
                }
                pos += de.reclen;
            }
        }
    }

    pub fn reapOrphanRings(self: *Server) void {
        var i: usize = 0;
        while (i < self.rings.items.len) {
            const r = &self.rings.items[i];
            if (!ring_mod.isPerProcessName(r.name) or !r.ring.reapable()) {
                i += 1;
                continue;
            }
            var pbuf: [sys.max_path_bytes]u8 = undefined;
            if (std.fmt.bufPrint(&pbuf, "{s}/{s}", .{ self.rings_dir, r.name })) |full_path| {
                sys.unlink(full_path) catch {};
            } else |_| {}
            r.ring.close();
            self.gpa.free(r.name);
            _ = self.rings.swapRemove(i);
        }
    }

    fn notifySubscribers(self: *Server, tx_seq: u64, tx_ns: i64) void {
        if (tx_seq == 0) return;
        const note = wire_mod.WireNotify{
            .magic = wire_mod.WIRE_MAGIC,
            ._pad = 0,
            .tx_seq = tx_seq,
            .tx_ns = tx_ns,
        };
        const bytes = std.mem.asBytes(&note);
        for (&self.subscribers) |*fd| {
            if (fd.* < 0) continue;
            const n = sys.send(fd.*, bytes) catch 0;
            if (n != bytes.len) {
                sys.close(fd.*);
                fd.* = -1;
            }
        }
    }

    pub fn drainAllRings(self: *Server) usize {
        var total_drained: usize = 0;
        var batch: std.ArrayListUnmanaged(store_mod.InputDatom) = .empty;
        defer batch.deinit(self.gpa);

        const DrainCtx = struct {
            gpa: std.mem.Allocator,
            batch: *std.ArrayListUnmanaged(store_mod.InputDatom),
            fn onRec(c: *@This(), rec: ring_mod.RingRecord) void {
                c.batch.append(c.gpa, .{
                    .tx_ns = rec.tx_ns,
                    .entity = rec.entity,
                    .attr_ns = rec.attr_ns,
                    .attr_name = rec.attr_name,
                    .val_kind = rec.val_kind,
                    .val_raw = rec.val_raw,
                    .payload = rec.payload,
                    .op = rec.op,
                    .producer = rec.producer,
                    .flags = rec.flags,
                }) catch {};
            }
        };

        var max_tx_seq: u64 = 0;
        var max_tx_ns: i64 = 0;

        for (self.rings.items) |*r| {
            // Bounded to 8 * 2048 > 256 KB ring capacity so one wake empties bursts without starving listen_fd.
            var rounds: usize = 0;
            while (rounds < 8) : (rounds += 1) {
                batch.clearRetainingCapacity();
                var dctx = DrainCtx{ .gpa = self.gpa, .batch = &batch };
                const n = r.ring.drain(2048, &dctx, DrainCtx.onRec);
                const torn = r.ring.tornBytes();
                if (torn != r.torn_logged) {
                    printStderr("factd: ring {s} lost {d} torn bytes (two writers on one ring?)\n", .{ r.name, torn - r.torn_logged });
                    r.torn_logged = torn;
                }
                if (n > 0 and batch.items.len > 0) {
                    const t_start = sys.nanoTimestamp();
                    defer {
                        const t_end: i64 = @intCast(sys.nanoTimestamp());
                        const dur = t_end - @as(i64, @intCast(t_start));
                        self.mt_batches += 1;
                        self.mt_batch_sum_ns += dur;
                        self.mt_batch_max_ns = @max(self.mt_batch_max_ns, dur);
                        self.mt_lat_max_ns = @max(self.mt_lat_max_ns, @as(i64, @intCast(t_start)) - batch.items[0].tx_ns);
                    }
                    if (self.append(batch.items, false)) |seq| {
                        if (seq > max_tx_seq) {
                            max_tx_seq = seq;
                            max_tx_ns = batch.items[batch.items.len - 1].tx_ns;
                        }
                        total_drained += batch.items.len;
                    } else |e| {
                        self.failed_ring_batches += 1;
                        self.logFailure("dropped {d} datoms from {s}: {s} ({d} ring batches lost so far)", .{ batch.items.len, r.name, @errorName(e), self.failed_ring_batches });
                    }
                }
                if (n < 2048) break;
            }
        }

        self.emitDrainMetrics();

        if (max_tx_seq > 0) {
            self.notifySubscribers(max_tx_seq, if (max_tx_ns != 0) max_tx_ns else @intCast(sys.nanoTimestamp()));
        }
        return total_drained;
    }

    /// Once a minute, write the window's wake latency (oldest datom's tx_ns to drain start) and batch cost as facts.
    fn emitDrainMetrics(self: *Server) void {
        const now: i64 = @intCast(sys.nanoTimestamp());
        if (self.mt_last_emit_ns == 0) self.mt_last_emit_ns = now;
        if (self.mt_batches == 0 or now - self.mt_last_emit_ns < 60 * std.time.ns_per_s) return;
        const e = fmt.entityId("factd", "drain");
        const vals = [_]struct { name: []const u8, v: f64 }{
            .{ .name = "wake-latency-us", .v = @as(f64, @floatFromInt(self.mt_lat_max_ns)) / 1000.0 },
            .{ .name = "batch-us-max", .v = @as(f64, @floatFromInt(self.mt_batch_max_ns)) / 1000.0 },
            .{ .name = "batch-us-mean", .v = @as(f64, @floatFromInt(self.mt_batch_sum_ns)) / 1000.0 / @as(f64, @floatFromInt(self.mt_batches)) },
        };
        var items: [vals.len]store_mod.InputDatom = undefined;
        for (vals, 0..) |v, i| items[i] = .{ .tx_ns = now, .entity = e, .attr_ns = "factd", .attr_name = v.name, .val_kind = .f64_inline, .val_raw = @bitCast(v.v) };
        self.mt_lat_max_ns = 0;
        self.mt_batch_max_ns = 0;
        self.mt_batch_sum_ns = 0;
        self.mt_batches = 0;
        self.mt_last_emit_ns = now;
        _ = self.append(&items, false) catch {};
    }

    fn append(self: *Server, items: []const store_mod.InputDatom, durable: bool) store_mod.StoreError!u64 {
        return self.writer.appendBatch(items, durable) catch |e| switch (e) {
            error.SegmentFull, error.DictFull => {
                try self.writer.sealCurrentHot();
                return self.writer.appendBatch(items, durable);
            },
            else => return e,
        };
    }

    fn logFailure(self: *Server, comptime f: []const u8, args: anytype) void {
        const now: i64 = @intCast(sys.nanoTimestamp());
        if (self.last_fail_log_ns != 0 and now - self.last_fail_log_ns < 60 * std.time.ns_per_s) return;
        self.last_fail_log_ns = now;
        printStderr("factd: " ++ f ++ "\n", args);
    }

    fn maintain(self: *Server, now_ns: i64) void {
        const cutoff = now_ns - self.retention_days * 86400 * std.time.ns_per_s;
        _ = self.writer.pruneOlderThan(cutoff) catch |e| printStderr("factd: retention prune failed: {s}\n", .{@errorName(e)});
        _ = self.writer.compactFinishedDays(now_ns) catch |e| printStderr("factd: day compaction failed: {s}\n", .{@errorName(e)});
        // Upgrade at most 1 legacy v1 segment per hourly maintenance tick so old stores
        // converge to v2 columnar format automatically without stalling live ingest.
        _ = self.writer.compactV1Segments(now_ns, 1) catch |e| printStderr("factd: v1 upgrade failed: {s}\n", .{@errorName(e)});
    }

    fn handleClient(self: *Server, cfd: sys.fd_t) void {
        const frame = wire_mod.recvFrame(cfd, self.gpa) catch {
            sys.close(cfd);
            return;
        };
        defer self.gpa.free(frame.body);

        switch (frame.hdr.op) {
            .ping => {
                const rep = wire_mod.WireReply{ .magic = wire_mod.WIRE_MAGIC, .status = 0, .val0 = 1, .val1 = wire_mod.WIRE_CAP_WAKE_FD };
                wire_mod.writeAllSock(cfd, std.mem.asBytes(&rep)) catch {};
                sys.close(cfd);
            },
            .commit_batch => {
                var rep = wire_mod.WireReply{ .magic = wire_mod.WIRE_MAGIC, .status = 0, .val0 = 0, .val1 = 0 };
                if (wire_mod.decodeBatch(self.gpa, frame.body)) |items| {
                    defer self.gpa.free(items);
                    const durable = (frame.hdr.flags & 1) != 0;
                    if (self.append(items, durable)) |seq| {
                        rep.val0 = seq;
                        rep.val1 = items.len;
                        const last_ns = if (items.len > 0 and items[items.len - 1].tx_ns != 0)
                            items[items.len - 1].tx_ns
                        else
                            @as(i64, @intCast(sys.nanoTimestamp()));
                        self.notifySubscribers(seq, last_ns);
                    } else |_| {
                        rep.status = 2;
                    }
                } else |_| {
                    rep.status = 1;
                }
                wire_mod.writeAllSock(cfd, std.mem.asBytes(&rep)) catch {};
                sys.close(cfd);
            },
            .status => {
                const hot_datoms = if (self.writer.hot_hdr) |h| h.datom_count else 0;
                const rep = wire_mod.WireStatusReply{
                    .magic = wire_mod.WIRE_MAGIC,
                    .status = 0,
                    .manifest_gen = self.writer.manifest.gen,
                    .sealed_count = self.writer.manifest.seg_count,
                    .hot_datoms = hot_datoms,
                    .total_tx_seq = self.writer.manifest.next_tx_seq -| 1,
                    .rejected_privacy = self.writer.rejected_privacy,
                    .recovered_dropped_batches = self.writer.recovered_dropped_batches,
                    .failed_ring_batches = self.failed_ring_batches,
                };
                wire_mod.writeAllSock(cfd, std.mem.asBytes(&rep)) catch {};
                sys.close(cfd);
            },
            .seal => {
                var rep = wire_mod.WireReply{ .magic = wire_mod.WIRE_MAGIC, .status = 0, .val0 = 0, .val1 = 0 };
                self.writer.sealCurrentHot() catch {
                    rep.status = 3;
                };
                rep.val0 = self.writer.manifest.seg_count;
                wire_mod.writeAllSock(cfd, std.mem.asBytes(&rep)) catch {};
                sys.close(cfd);
            },
            .compact => {
                var rep = wire_mod.WireReply{ .magic = wire_mod.WIRE_MAGIC, .status = 0, .val0 = 0, .val1 = 0 };
                const now_ns: i64 = @intCast(sys.nanoTimestamp());
                if (self.writer.compact(now_ns)) |st| {
                    rep.val0 = st.freed;
                    rep.val1 = st.upgraded;
                } else |_| {
                    rep.status = 6;
                }
                wire_mod.writeAllSock(cfd, std.mem.asBytes(&rep)) catch {};
                sys.close(cfd);
            },
            .forget_entity => {
                var rep = wire_mod.WireReply{ .magic = wire_mod.WIRE_MAGIC, .status = 0, .val0 = 0, .val1 = 0 };
                if (frame.body.len >= 8) {
                    const eid = std.mem.readInt(u64, frame.body[0..8], .little);
                    if (self.writer.forgetEntity(eid)) |removed| {
                        rep.val0 = removed;
                    } else |_| {
                        rep.status = 4;
                    }
                } else {
                    rep.status = 1;
                }
                wire_mod.writeAllSock(cfd, std.mem.asBytes(&rep)) catch {};
                sys.close(cfd);
            },
            .prune_older => {
                var rep = wire_mod.WireReply{ .magic = wire_mod.WIRE_MAGIC, .status = 0, .val0 = 0, .val1 = 0 };
                if (frame.body.len >= 8) {
                    const cutoff = std.mem.readInt(i64, frame.body[0..8], .little);
                    if (self.writer.pruneOlderThan(cutoff)) |pruned| {
                        rep.val0 = pruned;
                    } else |_| {
                        rep.status = 5;
                    }
                } else {
                    rep.status = 1;
                }
                wire_mod.writeAllSock(cfd, std.mem.asBytes(&rep)) catch {};
                sys.close(cfd);
            },
            .ring_attach => {
                const rep = wire_mod.WireReply{ .magic = wire_mod.WIRE_MAGIC, .status = 6, .val0 = 0, .val1 = 0 };
                wire_mod.writeAllSock(cfd, std.mem.asBytes(&rep)) catch {};
                sys.close(cfd);
            },
            .subscribe => {
                var stored = false;
                for (&self.subscribers) |*slot| {
                    if (slot.* < 0) {
                        slot.* = cfd;
                        stored = true;
                        break;
                    }
                }
                if (!stored) sys.close(cfd);
            },
            .wake_fd => {
                self.scanRingsDir();
                wire_mod.serveWakeFd(cfd, self.wake_fd) catch {};
                sys.close(cfd);
            },
            else => {
                const rep = wire_mod.WireReply{ .magic = wire_mod.WIRE_MAGIC, .status = 1, .val0 = 0, .val1 = 0 };
                wire_mod.writeAllSock(cfd, std.mem.asBytes(&rep)) catch {};
                sys.close(cfd);
            },
        }
    }

    pub fn step(self: *Server, poll_ms: i32) void {
        const now_ns: i64 = @intCast(sys.nanoTimestamp());
        if (now_ns - self.last_scan_ns >= 100 * std.time.ns_per_ms) {
            self.reapOrphanRings();
            self.scanRingsDir();
            self.last_scan_ns = now_ns;
        }

        var pfds = [_]posix.pollfd{
            .{ .fd = self.listen_fd, .events = posix.POLL.IN, .revents = 0 },
            .{ .fd = self.wake_fd, .events = posix.POLL.IN, .revents = 0 },
        };
        _ = linux.poll(&pfds, pfds.len, poll_ms);

        if ((pfds[0].revents & posix.POLL.IN) != 0) {
            while (true) {
                const cfd = sys.accept(self.listen_fd, null, null, posix.SOCK.CLOEXEC) catch break;
                self.handleClient(cfd);
            }
        }

        var woke = false;
        if ((pfds[1].revents & posix.POLL.IN) != 0) {
            // Drain before reading ring tails so concurrent pushes re-arm poll instead of losing wakes.
            var cnt: u64 = 0;
            _ = linux.read(self.wake_fd, std.mem.asBytes(&cnt), @sizeOf(u64));
            self.wake_count += 1;
            woke = true;
        }

        const drained = self.drainAllRings();
        if (woke and drained == 0) {
            // A producer may have opened a new ring file after the last periodic directory scan.
            self.scanRingsDir();
            _ = self.drainAllRings();
        }

        if (now_ns - self.last_prune_ns >= 3600 * std.time.ns_per_s) {
            self.maintain(now_ns);
            self.last_prune_ns = now_ns;
        }
    }
};

fn printStderr(comptime f: []const u8, args: anytype) void {
    var buf: [512]u8 = undefined;
    const s = std.fmt.bufPrint(&buf, f, args) catch return;
    _ = sys.write(2, s) catch {};
}

fn printStdout(comptime f: []const u8, args: anytype) void {
    var buf: [512]u8 = undefined;
    const s = std.fmt.bufPrint(&buf, f, args) catch return;
    _ = sys.write(1, s) catch {};
}

const usage =
    \\usage: factd [command] [--dir STATE] [--runtime-dir RUN] [--retention-days N]
    \\
    \\  serve                 run the daemon (default; one per state and runtime dir);
    \\                        prints "factd: ready" once its socket listens
    \\  status                print counters as EDN
    \\  seal                  seal the hot segment now
    \\  compact               compact finished days and upgrade v1 segments to v2 columnar
    \\  ping                  check the daemon answers
    \\  forget <entity-id>    physically remove an entity
    \\  forget-key <ns> <key> physically remove the entity for ns/key
    \\
;

fn commandArity(name: []const u8) ?usize {
    const table = .{ .{ "serve", 0 }, .{ "status", 0 }, .{ "seal", 0 }, .{ "compact", 0 }, .{ "ping", 0 }, .{ "forget", 1 }, .{ "forget-key", 2 } };
    inline for (table) |entry| {
        if (std.mem.eql(u8, name, entry[0])) return entry[1];
    }
    return null;
}

fn usageError(comptime f: []const u8, args: anytype) u8 {
    printStderr("factd: " ++ f ++ "\n", args);
    _ = sys.write(2, usage) catch {};
    return 2;
}

/// Takes an exclusive flock on DIR/factd.lock and leaks the fd on purpose:
/// the lock must live exactly as long as the process.
fn lockDir(dir: []const u8) !void {
    var buf: [sys.max_path_bytes]u8 = undefined;
    const path = try std.fmt.bufPrint(&buf, "{s}/factd.lock", .{dir});
    const fd = try sys.open(path, .{ .ACCMODE = .RDWR, .CREAT = true, .CLOEXEC = true }, 0o600);
    errdefer sys.close(fd);
    try sys.flock(fd, posix.LOCK.EX | posix.LOCK.NB);
}

fn ringsTornBytes(rings_dir: []const u8) u64 {
    var pz: [sys.max_path_bytes]u8 = undefined;
    const dpath = std.fmt.bufPrintSentinel(&pz, "{s}", .{rings_dir}, 0) catch return 0;
    const drc = linux.open(dpath, .{ .ACCMODE = .RDONLY, .DIRECTORY = true, .CLOEXEC = true }, 0);
    if (linux.errno(drc) != .SUCCESS) return 0;
    const dfd: i32 = @intCast(drc);
    defer _ = linux.close(dfd);
    var total: u64 = 0;
    var buf: [8192]u8 align(@alignOf(linux.dirent64)) = undefined;
    while (true) {
        const rc = linux.getdents64(dfd, &buf, buf.len);
        if (linux.errno(rc) != .SUCCESS or rc == 0) break;
        var pos: usize = 0;
        while (pos < rc) {
            const de: *const linux.dirent64 = @ptrCast(@alignCast(&buf[pos]));
            pos += de.reclen;
            const name_ptr: [*:0]const u8 = @ptrCast(&de.name);
            if (!std.mem.endsWith(u8, std.mem.sliceTo(name_ptr, 0), ".ring")) continue;
            const frc = linux.openat(dfd, name_ptr, .{ .ACCMODE = .RDONLY, .CLOEXEC = true }, 0);
            if (linux.errno(frc) != .SUCCESS) continue;
            const fd: i32 = @intCast(frc);
            defer _ = linux.close(fd);
            var magic: [8]u8 = undefined;
            var torn: [8]u8 = undefined;
            if (linux.pread(fd, &magic, magic.len, 0) != magic.len) continue;
            if (!std.mem.eql(u8, &magic, &fmt.RING_MAGIC)) continue;
            if (linux.pread(fd, &torn, torn.len, @offsetOf(ring_mod.RingHeader, "torn_bytes")) != torn.len) continue;
            total +|= std.mem.readInt(u64, &torn, .little);
        }
    }
    return total;
}

fn lockFailed(dir: []const u8, e: anyerror) u8 {
    if (e == error.Locked) {
        printStderr("factd: another factd already serves {s}\n", .{dir});
    } else {
        printStderr("factd: cannot lock {s}/factd.lock: {s}\n", .{ dir, @errorName(e) });
    }
    return 1;
}

pub fn main(init: std.process.Init) !u8 {
    const gpa = std.heap.page_allocator;
    var args_it = try init.minimal.args.iterateAllocator(gpa);
    defer args_it.deinit();
    _ = args_it.next();

    var cmd: ?[]const u8 = null;
    var state_dir_arg: ?[]const u8 = null;
    var runtime_dir_arg: ?[]const u8 = null;
    var retention_days: i64 = 90;
    var pos_args: [2][]const u8 = undefined;
    var pos_n: usize = 0;

    while (args_it.next()) |arg| {
        if (std.mem.eql(u8, arg, "--help") or std.mem.eql(u8, arg, "-h")) {
            _ = sys.write(1, usage) catch {};
            return 0;
        } else if (std.mem.eql(u8, arg, "--dir") or
            std.mem.eql(u8, arg, "--runtime-dir") or
            std.mem.eql(u8, arg, "--retention-days"))
        {
            const v = args_it.next() orelse return usageError("{s} needs a value", .{arg});
            if (std.mem.eql(u8, arg, "--dir")) {
                state_dir_arg = v;
            } else if (std.mem.eql(u8, arg, "--runtime-dir")) {
                runtime_dir_arg = v;
            } else {
                retention_days = std.fmt.parseInt(i64, v, 10) catch return usageError("--retention-days wants a whole number of days, got {s}", .{v});
                if (retention_days < 1) return usageError("--retention-days must be at least 1, got {s}", .{v});
            }
        } else if (std.mem.startsWith(u8, arg, "-")) {
            return usageError("unknown option {s}", .{arg});
        } else if (cmd == null) {
            if (commandArity(arg) == null) return usageError("unknown command {s}", .{arg});
            cmd = arg;
        } else if (pos_n < commandArity(cmd.?).?) {
            pos_args[pos_n] = arg;
            pos_n += 1;
        } else {
            return usageError("unexpected argument {s} for {s}", .{ arg, cmd.? });
        }
    }
    const command = cmd orelse "serve";
    if (pos_n != commandArity(command).?) return usageError("{s} takes {d} argument(s)", .{ command, commandArity(command).? });

    var sdbuf: [sys.max_path_bytes]u8 = undefined;
    var rdbuf: [sys.max_path_bytes]u8 = undefined;
    const state_dir = state_dir_arg orelse try wire_mod.defaultStateDir(&sdbuf);
    const runtime_dir = runtime_dir_arg orelse try wire_mod.defaultRuntimeDir(&rdbuf);

    var sock_buf: [sys.max_path_bytes]u8 = undefined;
    const sock_path = try std.fmt.bufPrint(&sock_buf, "{s}/factd.sock", .{runtime_dir});

    if (std.mem.eql(u8, command, "ping")) {
        const fd = wire_mod.connectUnix(sock_path) catch {
            printStderr("factd: cannot connect to {s}\n", .{sock_path});
            return 1;
        };
        defer sys.close(fd);
        try wire_mod.sendFrame(fd, .ping, 0, &.{});
        var rep: wire_mod.WireReply = undefined;
        try wire_mod.readExactSock(fd, std.mem.asBytes(&rep));
        printStdout("ok\n", .{});
        return 0;
    }

    if (std.mem.eql(u8, command, "status")) {
        const rep = wire_mod.clientStatus(sock_path) catch |e| {
            printStderr("factd status failed ({s}): {s}\n", .{ sock_path, @errorName(e) });
            return 1;
        };
        var rings_buf: [sys.max_path_bytes]u8 = undefined;
        const rings_dir = std.fmt.bufPrint(&rings_buf, "{s}/rings", .{runtime_dir}) catch runtime_dir;
        printStdout("{{:manifest-gen {d} :sealed-count {d} :hot-datoms {d} :total-tx-seq {d} :rejected-privacy {d} :recovered-dropped-batches {d} :failed-ring-batches {d} :torn-bytes {d} :manifest-segs-max {d}}}\n", .{
            rep.manifest_gen,
            rep.sealed_count,
            rep.hot_datoms,
            rep.total_tx_seq,
            rep.rejected_privacy,
            rep.recovered_dropped_batches,
            rep.failed_ring_batches,
            ringsTornBytes(rings_dir),
            fmt.MAX_MANIFEST_SEGS,
        });
        return 0;
    }

    if (std.mem.eql(u8, command, "seal")) {
        wire_mod.clientSeal(sock_path) catch |e| {
            printStderr("factd seal failed: {s}\n", .{@errorName(e)});
            return 1;
        };
        printStdout("sealed\n", .{});
        return 0;
    }

    if (std.mem.eql(u8, command, "compact")) {
        const rep = wire_mod.clientCompact(sock_path) catch |e| {
            printStderr("factd compact failed: {s}\n", .{@errorName(e)});
            return 1;
        };
        printStdout("{{:freed {d} :upgraded {d}}}\n", .{ rep.freed, rep.upgraded });
        return 0;
    }

    if (std.mem.eql(u8, command, "forget")) {
        const eid = std.fmt.parseInt(u64, pos_args[0], 0) catch {
            printStderr("factd forget: invalid entity id\n", .{});
            return 2;
        };
        const removed = wire_mod.clientForgetEntity(sock_path, eid) catch |e| {
            printStderr("factd forget failed: {s}\n", .{@errorName(e)});
            return 1;
        };
        printStdout("{{:entity {d} :removed {d}}}\n", .{ eid, removed });
        return 0;
    }

    if (std.mem.eql(u8, command, "forget-key")) {
        const eid = fmt.entityId(pos_args[0], pos_args[1]);
        const removed = wire_mod.clientForgetEntity(sock_path, eid) catch |e| {
            printStderr("factd forget-key failed: {s}\n", .{@errorName(e)});
            return 1;
        };
        printStdout("{{:entity {d} :removed {d}}}\n", .{ eid, removed });
        return 0;
    }

    ring_mod.ensureDir0700(state_dir) catch {};
    ring_mod.ensureDir0700(runtime_dir) catch {};
    lockDir(state_dir) catch |e| return lockFailed(state_dir, e);
    if (!std.mem.eql(u8, state_dir, runtime_dir)) lockDir(runtime_dir) catch |e| return lockFailed(runtime_dir, e);
    installSignalHandlers();
    var srv = Server.init(gpa, state_dir, runtime_dir, .{}, retention_days) catch |e| {
        printStderr("factd: failed to start: {s}\n", .{@errorName(e)});
        return 1;
    };
    defer srv.deinit();

    srv.maintain(@intCast(sys.nanoTimestamp()));
    srv.scanRingsDir();
    printStdout("factd: ready\n", .{});
    while (!g_stop.load(.acquire)) {
        srv.step(50);
    }
    _ = srv.drainAllRings();
    return 0;
}

test "factd end-to-end ring ingest, Tier B durable commit, and physical forget" {
    var rnd: [8]u8 = undefined;
    _ = linux.getrandom(&rnd, rnd.len, 0);
    const tok = std.mem.readInt(u64, &rnd, .little);
    var sbuf: [128]u8 = undefined;
    var rbuf: [128]u8 = undefined;
    const sdir = try std.fmt.bufPrint(&sbuf, "/tmp/factd-test-s-{x}", .{tok});
    const rdir = try std.fmt.bufPrint(&rbuf, "/tmp/factd-test-r-{x}", .{tok});

    var srv = try Server.init(std.testing.allocator, sdir, rdir, .{
        .hot_max_datoms = 128,
        .hot_max_arena = 32 * 1024,
        .hot_max_dict = 64,
        .hot_max_batches = 32,
        .fsync_enabled = false,
    }, 90);
    defer {
        srv.deinit();
        var pbuf: [256]u8 = undefined;
        if (std.fmt.bufPrintSentinel(&pbuf, "{s}/manifest.bin", .{sdir}, 0)) |p| _ = linux.unlink(p) else |_| {}
        for (1..10) |id| {
            if (std.fmt.bufPrintSentinel(&pbuf, "{s}/seg-{d:0>6}.hot", .{ sdir, id }, 0)) |p| _ = linux.unlink(p) else |_| {}
            if (std.fmt.bufPrintSentinel(&pbuf, "{s}/seg-{d:0>6}.sealed", .{ sdir, id }, 0)) |p| _ = linux.unlink(p) else |_| {}
        }
        if (std.fmt.bufPrintSentinel(&pbuf, "{s}/rings/obs.ring", .{rdir}, 0)) |p| _ = linux.unlink(p) else |_| {}
        if (std.fmt.bufPrintSentinel(&pbuf, "{s}/rings", .{rdir}, 0)) |p| _ = linux.rmdir(p) else |_| {}
        if (std.fmt.bufPrintSentinel(&pbuf, "{s}", .{rdir}, 0)) |p| _ = linux.rmdir(p) else |_| {}
        if (std.fmt.bufPrintSentinel(&pbuf, "{s}", .{sdir}, 0)) |p| _ = linux.rmdir(p) else |_| {}
    }

    var ring_path_buf: [256]u8 = undefined;
    const rpath = try std.fmt.bufPrint(&ring_path_buf, "{s}/rings/obs.ring", .{rdir});
    var prod_ring = try ring_mod.SpscRing.openOrCreate(rpath, .obs);
    defer prod_ring.close();

    const host_e = fmt.entityId("obs/host", "local");
    try std.testing.expect(prod_ring.pushInt(1000, host_e, "obs", "psi-some-ms", 42, .assert));

    srv.scanRingsDir();
    const drained = srv.drainAllRings();
    try std.testing.expectEqual(@as(usize, 1), drained);

    var rd = try facts.StoreReader.open(std.testing.allocator, sdir);
    defer rd.close();
    const as_of: i64 = @intCast(sys.nanoTimestamp());
    try std.testing.expectEqual(@as(i64, 42), rd.latestAttrAsOf(host_e, "obs", "psi-some-ms", as_of).?.intVal().?);
}

test "factd ingests every producer that shares a ring name, then reaps only the exited per-process rings" {
    var rnd: [8]u8 = undefined;
    _ = linux.getrandom(&rnd, rnd.len, 0);
    const tok = std.mem.readInt(u64, &rnd, .little);
    var sbuf: [128]u8 = undefined;
    var rbuf: [128]u8 = undefined;
    const sdir = try std.fmt.bufPrint(&sbuf, "/tmp/factd-reap-s-{x}", .{tok});
    const rdir = try std.fmt.bufPrint(&rbuf, "/tmp/factd-reap-r-{x}", .{tok});
    var srv = try Server.init(std.testing.allocator, sdir, rdir, .{ .fsync_enabled = false }, 90);
    var base_buf: [256]u8 = undefined;
    const base = try std.fmt.bufPrint(&base_buf, "{s}/rings/varv.ring", .{rdir});
    defer {
        srv.deinit();
        var pbuf: [256]u8 = undefined;
        if (std.fmt.bufPrintSentinel(&pbuf, "{s}/manifest.bin", .{sdir}, 0)) |p| _ = linux.unlink(p) else |_| {}
        for (1..10) |id| {
            if (std.fmt.bufPrintSentinel(&pbuf, "{s}/seg-{d:0>6}.hot", .{ sdir, id }, 0)) |p| _ = linux.unlink(p) else |_| {}
            if (std.fmt.bufPrintSentinel(&pbuf, "{s}/seg-{d:0>6}.sealed", .{ sdir, id }, 0)) |p| _ = linux.unlink(p) else |_| {}
        }
        _ = sys.unlink(base) catch {};
        if (std.fmt.bufPrintSentinel(&pbuf, "{s}/rings", .{rdir}, 0)) |p| _ = linux.rmdir(p) else |_| {}
        if (std.fmt.bufPrintSentinel(&pbuf, "{s}", .{rdir}, 0)) |p| _ = linux.rmdir(p) else |_| {}
        if (std.fmt.bufPrintSentinel(&pbuf, "{s}", .{sdir}, 0)) |p| _ = linux.rmdir(p) else |_| {}
    }

    var a = try ring_mod.SpscRing.openOrCreate(base, .varv);
    var b = try ring_mod.SpscRing.openOrCreate(base, .varv);
    var c = try ring_mod.SpscRing.openOrCreate(base, .varv);
    defer a.close();
    const e = fmt.entityId("varv/session", "t");
    const now: i64 = @intCast(sys.nanoTimestamp());
    for ([_]*ring_mod.SpscRing{ &a, &b, &c }, 0..) |r, i| {
        try std.testing.expect(r.pushInt(now + @as(i64, @intCast(i)), e, "varv", "turn-ms", @intCast(i), .assert));
    }
    srv.scanRingsDir();
    try std.testing.expectEqual(@as(usize, 3), srv.rings.items.len);
    try std.testing.expectEqual(@as(usize, 3), srv.drainAllRings());
    const after: i64 = @intCast(sys.nanoTimestamp());

    b.close();
    c.close();
    srv.reapOrphanRings();
    try std.testing.expectEqual(@as(usize, 1), srv.rings.items.len);
    try std.testing.expectEqualStrings("varv.ring", srv.rings.items[0].name);
    var pid_buf: [256]u8 = undefined;
    const pid_ring = try std.fmt.bufPrint(&pid_buf, "{s}/rings/varv-{d}.ring", .{ rdir, linux.getpid() });
    try std.testing.expectError(error.FileNotFound, sys.fstatat(linux.AT.FDCWD, pid_ring, 0));
    try std.testing.expectEqual(@as(u64, 0), srv.rings.items[0].ring.tornBytes());

    var rd = try facts.StoreReader.open(std.testing.allocator, sdir);
    defer rd.close();
    var n: usize = 0;
    const Ctx = struct {
        n: *usize,
        fn cb(cx: *@This(), _: facts.reader.ResolvedDatom) bool {
            cx.n.* += 1;
            return true;
        }
    };
    var ctx = Ctx{ .n = &n };
    rd.scanTimeRange(now - 1, after + 1, "varv", "turn-ms", &ctx, Ctx.cb);
    try std.testing.expectEqual(@as(usize, 3), n);
}

test "factd ring_attach replies with explicit non-zero status instead of silent hangup" {
    var rnd: [8]u8 = undefined;
    _ = linux.getrandom(&rnd, rnd.len, 0);
    const tok = std.mem.readInt(u64, &rnd, .little);
    var sbuf: [128]u8 = undefined;
    var rbuf: [128]u8 = undefined;
    const sdir = try std.fmt.bufPrint(&sbuf, "/tmp/factd-attach-s-{x}", .{tok});
    const rdir = try std.fmt.bufPrint(&rbuf, "/tmp/factd-attach-r-{x}", .{tok});
    var srv = try Server.init(std.testing.allocator, sdir, rdir, .{ .fsync_enabled = false }, 90);
    defer {
        srv.deinit();
        var pbuf: [256]u8 = undefined;
        if (std.fmt.bufPrintSentinel(&pbuf, "{s}/manifest.bin", .{sdir}, 0)) |p| _ = linux.unlink(p) else |_| {}
        for (1..10) |id| {
            if (std.fmt.bufPrintSentinel(&pbuf, "{s}/seg-{d:0>6}.hot", .{ sdir, id }, 0)) |p| _ = linux.unlink(p) else |_| {}
        }
        if (std.fmt.bufPrintSentinel(&pbuf, "{s}/rings", .{rdir}, 0)) |p| _ = linux.rmdir(p) else |_| {}
        if (std.fmt.bufPrintSentinel(&pbuf, "{s}", .{rdir}, 0)) |p| _ = linux.rmdir(p) else |_| {}
        if (std.fmt.bufPrintSentinel(&pbuf, "{s}", .{sdir}, 0)) |p| _ = linux.rmdir(p) else |_| {}
    }

    const cfd = try wire_mod.connectUnix(srv.sock_path);
    defer sys.close(cfd);
    var body: [2]u8 = undefined;
    std.mem.writeInt(u16, &body, @backingInt(fmt.Producer.obs), .little);
    try wire_mod.sendFrame(cfd, .ring_attach, 0, &body);
    srv.step(10);
    var rep: wire_mod.WireReply = undefined;
    try wire_mod.readExactSock(cfd, std.mem.asBytes(&rep));
    try std.testing.expectEqual(wire_mod.WIRE_MAGIC, rep.magic);
    try std.testing.expect(rep.status != 0);
}

test "status reads every ring's torn bytes from its header, and skips files that are not rings" {
    var rnd: [8]u8 = undefined;
    _ = linux.getrandom(&rnd, rnd.len, 0);
    const tok = std.mem.readInt(u64, &rnd, .little);
    var dbuf: [128]u8 = undefined;
    const dir = try std.fmt.bufPrint(&dbuf, "/tmp/factd-torn-{x}", .{tok});
    try ring_mod.ensureDir0700(dir);
    var pa: [256]u8 = undefined;
    var pb: [256]u8 = undefined;
    var pc: [256]u8 = undefined;
    const a_path = try std.fmt.bufPrint(&pa, "{s}/obs.ring", .{dir});
    const b_path = try std.fmt.bufPrint(&pb, "{s}/segel.ring", .{dir});
    const junk_path = try std.fmt.bufPrintSentinel(&pc, "{s}/junk.ring", .{dir}, 0);
    defer {
        _ = sys.unlink(a_path) catch {};
        _ = sys.unlink(b_path) catch {};
        _ = linux.unlink(junk_path);
        var z: [128]u8 = undefined;
        if (std.fmt.bufPrintSentinel(&z, "{s}", .{dir}, 0)) |p| _ = linux.rmdir(p) else |_| {}
    }
    try std.testing.expectEqual(@as(u64, 0), ringsTornBytes(dir));
    var a = try ring_mod.SpscRing.openOrCreate(a_path, .obs);
    defer a.close();
    var b = try ring_mod.SpscRing.openOrCreate(b_path, .segel);
    defer b.close();
    const jfd = linux.open(junk_path, .{ .ACCMODE = .WRONLY, .CREAT = true, .CLOEXEC = true }, 0o600);
    _ = linux.write(@intCast(jfd), "not a ring header, but long enough to read", 43);
    _ = linux.close(@intCast(jfd));
    try std.testing.expectEqual(@as(u64, 0), ringsTornBytes(dir));
    @atomicStore(u64, &a.hdr.torn_bytes, 7, .monotonic);
    @atomicStore(u64, &b.hdr.torn_bytes, 5, .monotonic);
    try std.testing.expectEqual(@as(u64, 12), ringsTornBytes(dir));
}

test "factd eventfd wake_fd breaks poll sleep, drains bursts, and keeps legacy rings compatible" {
    var rnd: [8]u8 = undefined;
    _ = linux.getrandom(&rnd, rnd.len, 0);
    const tok = std.mem.readInt(u64, &rnd, .little);
    var sbuf: [128]u8 = undefined;
    var rbuf: [128]u8 = undefined;
    const sdir = try std.fmt.bufPrint(&sbuf, "/tmp/factd-wake-s-{x}", .{tok});
    const rdir = try std.fmt.bufPrint(&rbuf, "/tmp/factd-wake-r-{x}", .{tok});

    var srv = try Server.init(std.testing.allocator, sdir, rdir, .{
        .hot_max_datoms = 8192,
        .hot_max_arena = 256 * 1024,
        .hot_max_dict = 64,
        .hot_max_batches = 64,
        .fsync_enabled = false,
    }, 90);
    defer {
        srv.deinit();
        var pbuf: [256]u8 = undefined;
        if (std.fmt.bufPrintSentinel(&pbuf, "{s}/manifest.bin", .{sdir}, 0)) |p| _ = linux.unlink(p) else |_| {}
        for (1..16) |id| {
            if (std.fmt.bufPrintSentinel(&pbuf, "{s}/seg-{d:0>6}.hot", .{ sdir, id }, 0)) |p| _ = linux.unlink(p) else |_| {}
            if (std.fmt.bufPrintSentinel(&pbuf, "{s}/seg-{d:0>6}.sealed", .{ sdir, id }, 0)) |p| _ = linux.unlink(p) else |_| {}
        }
        if (std.fmt.bufPrintSentinel(&pbuf, "{s}/rings/fast.ring", .{rdir}, 0)) |p| _ = linux.unlink(p) else |_| {}
        if (std.fmt.bufPrintSentinel(&pbuf, "{s}/rings/legacy.ring", .{rdir}, 0)) |p| _ = linux.unlink(p) else |_| {}
        if (std.fmt.bufPrintSentinel(&pbuf, "{s}/rings", .{rdir}, 0)) |p| _ = linux.rmdir(p) else |_| {}
        if (std.fmt.bufPrintSentinel(&pbuf, "{s}", .{rdir}, 0)) |p| _ = linux.rmdir(p) else |_| {}
        if (std.fmt.bufPrintSentinel(&pbuf, "{s}", .{sdir}, 0)) |p| _ = linux.rmdir(p) else |_| {}
    }

    var fast_buf: [256]u8 = undefined;
    const fast_path = try std.fmt.bufPrint(&fast_buf, "{s}/rings/fast.ring", .{rdir});
    var fast_ring = try ring_mod.SpscRing.openOrCreate(fast_path, .obs);
    defer fast_ring.close();

    // Register a subscriber and obtain factd's wakeup eventfd through the public clientWakeFd API.
    const sub_fd = try wire_mod.connectUnix(srv.sock_path);
    defer sys.close(sub_fd);
    try wire_mod.sendFrame(sub_fd, .subscribe, 0, &.{});
    srv.step(10);

    const WakeClient = struct {
        sock: []const u8,
        wfd: sys.fd_t = -1,
        err_seen: bool = false,
        done: std.atomic.Value(bool) = std.atomic.Value(bool).init(false),
        fn run(c: *@This()) void {
            defer c.done.store(true, .release);
            if (wire_mod.clientWakeFd(c.sock)) |fd| {
                c.wfd = fd;
            } else |_| {
                c.err_seen = true;
            }
        }
    };
    var wc = WakeClient{ .sock = srv.sock_path };
    const wth = try std.Thread.spawn(.{}, WakeClient.run, .{&wc});
    while (!wc.done.load(.acquire)) {
        srv.step(50);
    }
    wth.join();
    try std.testing.expect(!wc.err_seen);
    try std.testing.expect(wc.wfd >= 0);
    fast_ring.setWakeFd(wc.wfd, true);

    const host_e = fmt.entityId("obs/host", "wake-test");
    const StepThread = struct {
        fn run(s: *Server) void {
            s.step(5000);
        }
    };

    try std.testing.expectEqual(@as(u64, 0), srv.wake_count);
    const t0: i64 = @intCast(sys.nanoTimestamp());
    const th1 = try std.Thread.spawn(.{}, StepThread.run, .{&srv});
    try std.testing.expect(fast_ring.pushInt(t0, host_e, "obs", "wake-lat", 77, .assert));
    var note1: wire_mod.WireNotify = undefined;
    try wire_mod.readExactSock(sub_fd, std.mem.asBytes(&note1));
    th1.join();
    try std.testing.expectEqual(wire_mod.WIRE_MAGIC, note1.magic);
    try std.testing.expectEqual(@as(u64, 1), note1.tx_seq);
    // Asserts eventfd readiness directly instead of wall-clock latency so stalled CI hosts cannot flake.
    try std.testing.expectEqual(@as(u64, 1), srv.wake_count);

    // Manual batch mode pushes >2048 datoms without per-push syscalls, then wakes once.
    fast_ring.wake_on_push = false;
    const burst_n: usize = 2500;
    const t1: i64 = @intCast(sys.nanoTimestamp());
    const th2 = try std.Thread.spawn(.{}, StepThread.run, .{&srv});
    for (0..burst_n) |i| {
        try std.testing.expect(fast_ring.pushInt(t1 + @as(i64, @intCast(i)), host_e, "obs", "burst", @intCast(i), .assert));
    }
    try std.testing.expect(fast_ring.wake());
    var note2: wire_mod.WireNotify = undefined;
    try wire_mod.readExactSock(sub_fd, std.mem.asBytes(&note2));
    th2.join();
    try std.testing.expectEqual(@as(u64, 1 + burst_n), note2.tx_seq);
    try std.testing.expectEqual(@as(u64, 2), srv.wake_count);

    // Legacy rings without wake_fd still drain via the periodic poll fallback.
    var leg_buf: [256]u8 = undefined;
    const leg_path = try std.fmt.bufPrint(&leg_buf, "{s}/rings/legacy.ring", .{rdir});
    var leg_ring = try ring_mod.SpscRing.openOrCreate(leg_path, .obs);
    defer leg_ring.close();
    try std.testing.expect(!leg_ring.wake());
    try std.testing.expect(leg_ring.pushInt(t1 + 9999, host_e, "obs", "legacy", 99, .assert));
    srv.scanRingsDir();
    srv.step(10);
    var note3: wire_mod.WireNotify = undefined;
    try wire_mod.readExactSock(sub_fd, std.mem.asBytes(&note3));
    try std.testing.expectEqual(@as(u64, 2 + burst_n), note3.tx_seq);
    try std.testing.expectEqual(@as(u64, 2), srv.wake_count);

    // Unknown opcodes must return an explicit error reply instead of silent hangup or UB.
    const unk_fd = try wire_mod.connectUnix(srv.sock_path);
    defer sys.close(unk_fd);
    try wire_mod.sendFrame(unk_fd, @enumFromInt(999), 0, &.{});
    srv.step(10);
    var unk_rep: wire_mod.WireReply = undefined;
    try wire_mod.readExactSock(unk_fd, std.mem.asBytes(&unk_rep));
    try std.testing.expectEqual(wire_mod.WIRE_MAGIC, unk_rep.magic);
    try std.testing.expect(unk_rep.status != 0);

    var rd = try facts.StoreReader.open(std.testing.allocator, sdir);
    defer rd.close();
    try std.testing.expectEqual(@as(u64, 2 + burst_n), rd.totalDatoms());
}

test "clientWakeFd never sends op 10 to a legacy factd whose ping reply has val1 == 0" {
    var rnd: [8]u8 = undefined;
    _ = linux.getrandom(&rnd, rnd.len, 0);
    const tok = std.mem.readInt(u64, &rnd, .little);
    var sp_buf: [128]u8 = undefined;
    const sp = try std.fmt.bufPrint(&sp_buf, "/tmp/factd-legacy-ping-{x}.sock", .{tok});
    sys.unlink(sp) catch {};
    defer sys.unlink(sp) catch {};

    const addr = try wire_mod.makeUnixAddr(sp);
    const lfd = try sys.socket(posix.AF.UNIX, posix.SOCK.STREAM | posix.SOCK.CLOEXEC | posix.SOCK.NONBLOCK, 0);
    defer sys.close(lfd);
    try sys.bind(lfd, @ptrCast(&addr), @sizeOf(posix.sockaddr.un));
    try sys.listen(lfd, 8);

    const LegacyServer = struct {
        lfd: sys.socket_t,
        stop: std.atomic.Value(bool) = std.atomic.Value(bool).init(false),
        pings_seen: usize = 0,
        non_ping_seen: usize = 0,
        fn run(s: *@This()) void {
            while (!s.stop.load(.acquire)) {
                var pfd = [_]posix.pollfd{.{ .fd = s.lfd, .events = posix.POLL.IN, .revents = 0 }};
                _ = linux.poll(&pfd, 1, 20);
                if ((pfd[0].revents & posix.POLL.IN) == 0) continue;
                const cfd = sys.accept(s.lfd, null, null, posix.SOCK.CLOEXEC) catch continue;
                defer sys.close(cfd);
                const frame = wire_mod.recvFrame(cfd, std.testing.allocator) catch continue;
                defer std.testing.allocator.free(frame.body);
                if (frame.hdr.op == .ping) {
                    s.pings_seen += 1;
                    // Legacy pre-Phase-0.5 factd returns val0=1, val1=0 and would panic on op 10.
                    const rep = wire_mod.WireReply{ .magic = wire_mod.WIRE_MAGIC, .status = 0, .val0 = 1, .val1 = 0 };
                    wire_mod.writeAllSock(cfd, std.mem.asBytes(&rep)) catch {};
                } else {
                    s.non_ping_seen += 1;
                }
            }
        }
    };
    var ls = LegacyServer{ .lfd = lfd };
    const th = try std.Thread.spawn(.{}, LegacyServer.run, .{&ls});
    try std.testing.expectError(error.ServerError, wire_mod.clientWakeFd(sp));
    ls.stop.store(true, .release);
    th.join();
    try std.testing.expectEqual(@as(usize, 1), ls.pings_seen);
    try std.testing.expectEqual(@as(usize, 0), ls.non_ping_seen);
}
