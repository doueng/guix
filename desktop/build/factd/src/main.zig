//! factd: Single-writer static Zig daemon (~2.5 MB RSS, zero-libc) for virke.facts.
//!
//! - Drains per-producer SPSC shared-memory rings in $XDG_RUNTIME_DIR/virke-facts/rings/*.ring every 50 ms
//! - Serves Tier B synchronous durable commits & control ops over $XDG_RUNTIME_DIR/virke-facts/factd.sock
//! - Publishes lock-free seqlock watermarks, seals immutable 16 KB-aligned segments with EAVT/AVET + CRC32C,
//!   notifies reactive watchers, enforces privacy & retention, and handles physical entity redaction.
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
    /// torn_bytes already reported, so the log names each new loss once.
    torn_logged: u64 = 0,
};

const MAX_SUBSCRIBERS = 32;

const Server = struct {
    gpa: std.mem.Allocator,
    writer: store_mod.StoreWriter,
    rings_dir: []u8,
    sock_path: []u8,
    listen_fd: sys.socket_t,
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

        // Remove stale socket and bind fresh 0600 Unix domain listener.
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

        return .{
            .gpa = gpa,
            .writer = writer,
            .rings_dir = rings_dir,
            .sock_path = sock_path,
            .listen_fd = lfd,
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

    /// Discovers any new `*.ring` files in `rings_dir` using raw Linux getdents64 (libc-free).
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

    /// Removes `<name>-<pid>.ring` files whose producer has exited and whose
    /// records are all drained; without this every short-lived producer
    /// process (each varv or skal) would leave a ring behind for good.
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

    /// Drains up to 2048 pending records per producer ring in one batched append.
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
            batch.clearRetainingCapacity();
            var dctx = DrainCtx{ .gpa = self.gpa, .batch = &batch };
            const n = r.ring.drain(2048, &dctx, DrainCtx.onRec);
            const torn = r.ring.tornBytes();
            if (torn != r.torn_logged) {
                printStderr("factd: ring {s} lost {d} torn bytes (two writers on one ring?)\n", .{ r.name, torn - r.torn_logged });
                r.torn_logged = torn;
            }
            if (n > 0 and batch.items.len > 0) {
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
        }

        if (max_tx_seq > 0) {
            self.notifySubscribers(max_tx_seq, if (max_tx_ns != 0) max_tx_ns else @intCast(sys.nanoTimestamp()));
        }
        return total_drained;
    }

    /// appendBatch seals first only when its own size estimate says the batch
    /// will not fit; when the estimate is short it fails with SegmentFull or
    /// DictFull and rolls back, so one retry into a fresh segment stores it.
    fn append(self: *Server, items: []const store_mod.InputDatom, durable: bool) store_mod.StoreError!u64 {
        return self.writer.appendBatch(items, durable) catch |e| switch (e) {
            error.SegmentFull, error.DictFull => {
                try self.writer.sealCurrentHot();
                return self.writer.appendBatch(items, durable);
            },
            else => return e,
        };
    }

    /// At most one line a minute: a store that keeps failing would otherwise
    /// write twenty lines a second into the Shepherd log.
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
    }

    fn handleClient(self: *Server, cfd: sys.fd_t) void {
        const frame = wire_mod.recvFrame(cfd, self.gpa) catch {
            sys.close(cfd);
            return;
        };
        defer self.gpa.free(frame.body);

        switch (frame.hdr.op) {
            .ping => {
                const rep = wire_mod.WireReply{ .magic = wire_mod.WIRE_MAGIC, .status = 0, .val0 = 1, .val1 = 0 };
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
            // No memfd rings yet: reply with an explicit error status so
            // virke's clientAttachRing falls back cleanly to a named ring.
            .ring_attach => {
                const rep = wire_mod.WireReply{ .magic = wire_mod.WIRE_MAGIC, .status = 6, .val0 = 0, .val1 = 0 };
                wire_mod.writeAllSock(cfd, std.mem.asBytes(&rep)) catch {};
                sys.close(cfd);
            },
            .subscribe => {
                // Keep socket open for zero-polling WireNotify pushes.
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
        }
    }

    pub fn step(self: *Server, poll_ms: i32) void {
        const now_ns: i64 = @intCast(sys.nanoTimestamp());
        if (now_ns - self.last_scan_ns >= 100 * std.time.ns_per_ms) {
            self.reapOrphanRings();
            self.scanRingsDir();
            self.last_scan_ns = now_ns;
        }

        // Wait up to poll_ms (50 ms) for incoming Tier B socket connections.
        var pfds = [_]posix.pollfd{
            .{ .fd = self.listen_fd, .events = posix.POLL.IN, .revents = 0 },
        };
        _ = linux.poll(&pfds, pfds.len, poll_ms);

        if ((pfds[0].revents & posix.POLL.IN) != 0) {
            while (true) {
                const cfd = sys.accept(self.listen_fd, null, null, posix.SOCK.CLOEXEC) catch break;
                self.handleClient(cfd);
            }
        }

        // Drain Tier A SPSC producer rings.
        _ = self.drainAllRings();

        // Hourly retention (default 90 days) and day roll-up.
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
    \\  ping                  check the daemon answers
    \\  forget <entity-id>    physically remove an entity
    \\  forget-key <ns> <key> physically remove the entity for ns/key
    \\
;

/// Positional arguments each command takes, or null for an unknown command.
fn commandArity(name: []const u8) ?usize {
    const table = .{ .{ "serve", 0 }, .{ "status", 0 }, .{ "seal", 0 }, .{ "ping", 0 }, .{ "forget", 1 }, .{ "forget-key", 2 } };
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

/// Torn bytes summed over the `*.ring` headers in RINGS_DIR. It preads each
/// header instead of mapping it, because `status` runs beside a live daemon and
/// producers and must not hold a writable mapping of their rings.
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
    _ = args_it.next(); // argv[0]

    // Anything unrecognised is an error rather than a fall-through to serve:
    // `factd --help` once started a second writer on the live store.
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

    // Default: serve mode.
    // The lock goes before Server.init, which unlinks and rebinds the socket
    // and opens the hot segment for writing; a loser must touch neither.
    // The kernel drops the lock when the process exits, so it never goes stale.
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

    // A store that hit the manifest cap before day roll-ups existed shrinks
    // here instead of waiting an hour.
    srv.maintain(@intCast(sys.nanoTimestamp()));
    srv.scanRingsDir();
    // One line on stdout once the socket listens and startup work is done,
    // so a supervisor or test can wait on it instead of polling the socket.
    printStdout("factd: ready\n", .{});
    while (!g_stop.load(.acquire)) {
        srv.step(50);
    }
    // Final flush before graceful shutdown.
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
        // Best-effort cleanup of temp dirs.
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

    // Create a Tier A producer ring and emit an obs metric.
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

    // Three handles stand in for three varv processes asking for "varv".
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

    // b and c exit; a (on the base name) lives on.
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
