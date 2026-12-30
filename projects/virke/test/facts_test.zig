const std = @import("std");
const facts = @import("facts");
const fmt = facts.format;
const privacy = facts.privacy;
const ring = facts.ring;
const store = facts.store;
const reader = facts.reader;
const wire = facts.wire;
const linux = std.os.linux;

fn makeTempDir(buf: []u8, tag: []const u8) ![]const u8 {
    var rnd: [8]u8 = undefined;
    _ = linux.getrandom(&rnd, rnd.len, 0);
    const v = std.mem.readInt(u64, &rnd, .little);
    const path = try std.fmt.bufPrint(buf, "/tmp/virke-facts-test-{s}-{x}", .{ tag, v });
    try ring.ensureDir0700(path);
    return path;
}

fn cleanupDir(path: []const u8) void {
    var pbuf: [512]u8 = undefined;
    if (std.fmt.bufPrintSentinel(&pbuf, "{s}/manifest.bin", .{path}, 0)) |p| _ = linux.unlink(p) else |_| {}
    for (1..20) |id| {
        if (std.fmt.bufPrintSentinel(&pbuf, "{s}/seg-{d:0>6}.hot", .{ path, id }, 0)) |p| _ = linux.unlink(p) else |_| {}
        if (std.fmt.bufPrintSentinel(&pbuf, "{s}/seg-{d:0>6}.sealed", .{ path, id }, 0)) |p| _ = linux.unlink(p) else |_| {}
        if (std.fmt.bufPrintSentinel(&pbuf, "{s}/seg-{d:0>6}.sealed.tmp", .{ path, id }, 0)) |p| _ = linux.unlink(p) else |_| {}
    }
    if (std.fmt.bufPrintSentinel(&pbuf, "{s}/test.ring", .{path}, 0)) |p| _ = linux.unlink(p) else |_| {}
    if (std.fmt.bufPrintSentinel(&pbuf, "{s}", .{path}, 0)) |p| _ = linux.rmdir(p) else |_| {}
}

test "format sizes and snabb pre-hash parity" {
    try std.testing.expectEqual(@as(usize, 48), @sizeOf(fmt.Datom));
    try std.testing.expectEqual(@as(usize, 16384), @sizeOf(fmt.SegmentHeader));
    try std.testing.expectEqual(@as(usize, 16384), @sizeOf(fmt.ManifestSlot));
    try std.testing.expectEqual(@as(usize, 24), @sizeOf(fmt.EavtEntry));
    try std.testing.expectEqual(@as(usize, 24), @sizeOf(fmt.AvetEntry));
    try std.testing.expectEqual(@as(usize, 16), @sizeOf(fmt.SnabbLong));
    try std.testing.expectEqual(@as(usize, 16), @sizeOf(fmt.SnabbDouble));
    try std.testing.expectEqual(@as(usize, 16), @sizeOf(fmt.SnabbStr));

    try std.testing.expectEqual(@as(u32, 1392991556), fmt.snabbHashLong(1));
    try std.testing.expectEqual(@as(u32, 0), fmt.snabbHashLong(0));
    try std.testing.expectEqual(@as(u32, 0), fmt.snabbHashDouble(0.0));
    try std.testing.expectEqual(@as(u32, 0), fmt.snabbHashDouble(-0.0));

    const ascii = fmt.utf8JavaHashAndUnits("chrome renderer");
    try std.testing.expectEqual(@as(u32, 15), ascii.units);
    const emoji = fmt.utf8JavaHashAndUnits("a🚀b");
    try std.testing.expectEqual(@as(u32, 4), emoji.units);
}

test "valKey order-preserving encoding" {
    const ints = [_]i64{ std.math.minInt(i64), -1000, -1, 0, 1, 42, std.math.maxInt(i64) };
    for (0..ints.len - 1) |i| {
        try std.testing.expect(fmt.valKeySigned(ints[i]) < fmt.valKeySigned(ints[i + 1]));
    }
    const floats = [_]f64{ -1e9, -10.5, -0.001, 0.0, 0.001, 16.6, 1e9 };
    for (0..floats.len - 1) |i| {
        try std.testing.expect(fmt.valKeyFloat(floats[i]) < fmt.valKeyFloat(floats[i + 1]));
    }
    try std.testing.expect(fmt.valKeyBytes("alpha") < fmt.valKeyBytes("beta"));
    try std.testing.expect(fmt.valKeyBytes("chrome") < fmt.valKeyBytes("chromium"));
}

test "privacy filter rejects forbidden attrs, secrets, and scrubs auth URLs" {
    try std.testing.expect(!privacy.isAttrAllowed("roder", "raw-key"));
    try std.testing.expect(!privacy.isAttrAllowed("clip", "text"));
    try std.testing.expect(!privacy.isAttrAllowed("proc", "cmdline"));
    try std.testing.expect(!privacy.isAttrAllowed("env", "ANTHROPIC_API_KEY"));
    try std.testing.expect(!privacy.isAttrAllowed("skal", "osc7577-token"));
    try std.testing.expect(privacy.isAttrAllowed("obs", "psi-some-ms"));
    try std.testing.expect(privacy.isAttrAllowed("segel", "ws-tree"));

    try std.testing.expect(privacy.isAllowedEnvKey("PWD"));
    try std.testing.expect(privacy.isAllowedEnvKey("GUIX_ENVIRONMENT"));
    try std.testing.expect(!privacy.isAllowedEnvKey("OSC7577_TOKEN"));
    try std.testing.expect(!privacy.isAllowedEnvKey("AWS_SECRET_ACCESS_KEY"));

    try std.testing.expect(privacy.isSensitiveFocus("pinentry-gtk", ""));
    try std.testing.expect(!privacy.isSensitiveFocus("kaj", "skal"));

    var out: [256]u8 = undefined;
    const scrubbed = privacy.scrubUrl("https://accounts.google.com/oauth2?code=secret123#frag", &out);
    try std.testing.expectEqualStrings("https://accounts.google.com/oauth2", scrubbed);
    const clean = privacy.scrubUrl("https://docs.ziglang.org/std#mem", &out);
    try std.testing.expectEqualStrings("https://docs.ziglang.org/std#mem", clean);
}

test "SPSC ring push/drain wrap-around, overflow, and privacy rejection" {
    const buf: []align(fmt.PAGE_SIZE) u8 = try std.testing.allocator.alignedAlloc(u8, .fromByteUnits(fmt.PAGE_SIZE), ring.RING_TOTAL_SIZE);
    defer std.testing.allocator.free(buf);

    var r = ring.SpscRing.initInMemory(buf, .segel);

    try std.testing.expect(!r.pushStr(100, 1, "roder", "raw-key", "hunter2", .assert));
    try std.testing.expectEqual(@as(u64, 1), r.rejectedPrivacyCount());

    var total_drained: usize = 0;
    const Ctx = struct {
        count: *usize,
        last_val: i64 = 0,
        fn onRec(c: *@This(), rec: ring.RingRecord) void {
            c.count.* += 1;
            if (rec.val_kind == .snabb_imm and fmt.snabbIsFix(rec.val_raw)) {
                c.last_val = fmt.snabbGetFix(rec.val_raw);
            }
        }
    };
    var ctx = Ctx{ .count = &total_drained };

    for (0..6000) |i| {
        const ok = r.pushInt(@intCast(i * 1000), @intCast(i + 1), "segel", "frame-draw-us", @intCast(i), .assert);
        if (!ok) {
            _ = r.drain(256, &ctx, Ctx.onRec);
            try std.testing.expect(r.pushInt(@intCast(i * 1000), @intCast(i + 1), "segel", "frame-draw-us", @intCast(i), .assert));
        }
    }
    while (r.drain(512, &ctx, Ctx.onRec) > 0) {}
    try std.testing.expectEqual(@as(usize, 6000), total_drained);
    try std.testing.expectEqual(@as(i64, 5999), ctx.last_val);
}

test "store append, seal, EAVT/AVET/T-log/as-of, and pre-hashed leaf read" {
    var dbuf: [256]u8 = undefined;
    const dir = try makeTempDir(&dbuf, "basic");
    defer cleanupDir(dir);

    const cfg = store.StoreConfig{
        .tx_clock = .producer,
        .hot_max_datoms = 256,
        .hot_max_arena = 64 * 1024,
        .hot_max_dict = 128,
        .hot_max_batches = 64,
        .fsync_enabled = false,
    };

    var w = try store.StoreWriter.open(std.testing.allocator, dir, cfg);
    defer w.close();

    const e_ws2 = fmt.entityId("segel/ws", "2");
    const e_proc = fmt.entityId("proc/label", "chrome renderer");
    const e_frame = fmt.entityId("segel/frame", "main");

    const seq1 = try w.appendBatch(&.{
        .{ .tx_ns = 1000, .entity = e_ws2, .attr_ns = "segel", .attr_name = "ws-layout", .val_kind = .snabb_leaf, .val_raw = fmt.SNABB_TAG_STRING, .payload = "[:hsplit 0.5]" },
        .{ .tx_ns = 1000, .entity = e_proc, .attr_ns = "proc", .attr_name = "label", .val_kind = .snabb_leaf, .val_raw = fmt.SNABB_TAG_STRING, .payload = "chrome renderer" },
        .{ .tx_ns = 1000, .entity = e_frame, .attr_ns = "segel", .attr_name = "frame-draw-us", .val_kind = .snabb_imm, .val_raw = fmt.snabbMakeFix(4200) },
        .{ .tx_ns = 1500, .entity = e_frame, .attr_ns = "segel", .attr_name = "frame-draw-us", .val_kind = .snabb_imm, .val_raw = fmt.snabbMakeFix(28410) },
        .{ .tx_ns = 1500, .entity = e_proc, .attr_ns = "proc", .attr_name = "cmdline", .val_kind = .snabb_leaf, .val_raw = fmt.SNABB_TAG_STRING, .payload = "secret-bridge-token" },
    }, true);
    try std.testing.expectEqual(@as(u64, 4), seq1);
    try std.testing.expectEqual(@as(u64, 1), w.rejected_privacy);

    try w.sealCurrentHot();

    _ = try w.appendBatch(&.{
        .{ .tx_ns = 2000, .entity = e_ws2, .attr_ns = "segel", .attr_name = "ws-layout", .val_kind = .snabb_leaf, .val_raw = fmt.SNABB_TAG_STRING, .payload = "[:vsplit 0.65]" },
    }, true);

    var rd = try reader.StoreReader.open(std.testing.allocator, dir);
    defer rd.close();
    rd.verify_crc_on_open = true;

    try std.testing.expectEqual(@as(usize, 1), rd.sealed.items.len);
    try std.testing.expectEqual(@as(u64, 5), rd.totalDatoms());

    const at_1200 = rd.latestAttrAsOf(e_ws2, "segel", "ws-layout", 1200).?;
    try std.testing.expectEqualStrings("[:hsplit 0.5]", at_1200.strBytes().?);

    const leaf_str: *const fmt.SnabbStr = @ptrCast(@alignCast(at_1200.leafPtr().?));
    try std.testing.expectEqual(fmt.SNABB_TAG_STRING, leaf_str.h.tag);
    try std.testing.expectEqual(fmt.SNABB_FLAG_HASHED, leaf_str.h.flags);
    try std.testing.expectEqual(fmt.snabbHashStr("[:hsplit 0.5]"), leaf_str.h.hash);

    const at_2500 = rd.latestAttrAsOf(e_ws2, "segel", "ws-layout", 2500).?;
    try std.testing.expectEqualStrings("[:vsplit 0.65]", at_2500.strBytes().?);

    var hits: usize = 0;
    var hit_val: i64 = 0;
    const AvCtx = struct {
        hits: *usize,
        val: *i64,
        fn cb(c: *@This(), d: reader.ResolvedDatom) bool {
            c.hits.* += 1;
            c.val.* = d.intVal().?;
            return true;
        }
    };
    var av_ctx = AvCtx{ .hits = &hits, .val = &hit_val };
    rd.scanAvet("segel", "frame-draw-us", fmt.valKeySigned(16601), std.math.maxInt(u64), 0, 5000, &av_ctx, AvCtx.cb);
    try std.testing.expectEqual(@as(usize, 1), hits);
    try std.testing.expectEqual(@as(i64, 28410), hit_val);
}

test "crash recovery: corrupt hot batch tail and corrupt A/B manifest slot fallback" {
    var dbuf: [256]u8 = undefined;
    const dir = try makeTempDir(&dbuf, "crash");
    defer cleanupDir(dir);

    const cfg = store.StoreConfig{
        .tx_clock = .producer,
        .hot_max_datoms = 128,
        .hot_max_arena = 32 * 1024,
        .hot_max_dict = 64,
        .hot_max_batches = 32,
        .fsync_enabled = false,
    };

    const e1 = fmt.entityId("test", "e1");
    {
        var w = try store.StoreWriter.open(std.testing.allocator, dir, cfg);
        defer w.close();
        _ = try w.appendBatch(&.{
            .{ .tx_ns = 100, .entity = e1, .attr_ns = "k", .attr_name = "v", .val_kind = .snabb_imm, .val_raw = fmt.snabbMakeFix(10) },
        }, true);
        _ = try w.appendBatch(&.{
            .{ .tx_ns = 200, .entity = e1, .attr_ns = "k", .attr_name = "v", .val_kind = .snabb_imm, .val_raw = fmt.snabbMakeFix(20) },
        }, true);

        const hdr = w.hot_hdr.?;
        const checks: [*]fmt.BatchCheck = @ptrCast(@alignCast(w.hot_map.?.ptr + @as(usize, @intCast(hdr.eavt_off))));
        checks[1].crc32 ^= 0xDEADBEEF;

        try w.sealCurrentHot();
        _ = try w.appendBatch(&.{
            .{ .tx_ns = 300, .entity = e1, .attr_ns = "k", .attr_name = "v", .val_kind = .snabb_imm, .val_raw = fmt.snabbMakeFix(30) },
        }, true);
        _ = try w.appendBatch(&.{
            .{ .tx_ns = 400, .entity = e1, .attr_ns = "k", .attr_name = "v", .val_kind = .snabb_imm, .val_raw = fmt.snabbMakeFix(40) },
        }, true);
        const hdr2 = w.hot_hdr.?;
        const checks2: [*]fmt.BatchCheck = @ptrCast(@alignCast(w.hot_map.?.ptr + @as(usize, @intCast(hdr2.eavt_off))));
        checks2[1].crc32 ^= 0xCAFEBABE;

        var bad_bytes: [64]u8 = @splat(0xFF);
        const bad_slot_off: i64 = @intCast(@as(usize, 1 - w.active_slot_idx) * fmt.PAGE_SIZE);
        _ = linux.pwrite(w.manifest_fd, &bad_bytes, bad_bytes.len, bad_slot_off);
    }

    var w2 = try store.StoreWriter.open(std.testing.allocator, dir, cfg);
    defer w2.close();
    try std.testing.expectEqual(@as(u64, 1), w2.recovered_dropped_batches);
    try std.testing.expectEqual(@as(u64, 1), w2.hot_hdr.?.datom_count);

    var rd = try reader.StoreReader.open(std.testing.allocator, dir);
    defer rd.close();
    const latest = rd.latestAttrAsOf(e1, "k", "v", 1000).?;
    try std.testing.expectEqual(@as(i64, 30), latest.intVal().?);
}

test "physical privacy redaction: forgetEntity removes bytes from disk" {
    var dbuf: [256]u8 = undefined;
    const dir = try makeTempDir(&dbuf, "forget");
    defer cleanupDir(dir);

    const cfg = store.StoreConfig{
        .tx_clock = .producer,
        .hot_max_datoms = 128,
        .hot_max_arena = 32 * 1024,
        .hot_max_dict = 64,
        .hot_max_batches = 32,
        .fsync_enabled = false,
    };

    var w = try store.StoreWriter.open(std.testing.allocator, dir, cfg);
    defer w.close();

    const e_keep = fmt.entityId("keep", "1");
    const e_drop = fmt.entityId("drop", "secret-entity");
    const secret_marker = "UNIQUE_SCRUB_MARKER_987654321";

    _ = try w.appendBatch(&.{
        .{ .tx_ns = 100, .entity = e_keep, .attr_ns = "app", .attr_name = "title", .val_kind = .snabb_leaf, .val_raw = fmt.SNABB_TAG_STRING, .payload = "keep me" },
        .{ .tx_ns = 100, .entity = e_drop, .attr_ns = "app", .attr_name = "title", .val_kind = .snabb_leaf, .val_raw = fmt.SNABB_TAG_STRING, .payload = secret_marker },
    }, true);
    try w.sealCurrentHot();

    const removed = try w.forgetEntity(e_drop);
    try std.testing.expect(removed >= 1);

    var rd = try reader.StoreReader.open(std.testing.allocator, dir);
    defer rd.close();
    try std.testing.expect(rd.latestAttrAsOf(e_drop, "app", "title", 1000) == null);
    try std.testing.expectEqualStrings("keep me", rd.latestAttrAsOf(e_keep, "app", "title", 1000).?.strBytes().?);

    for (rd.sealed.items) |*s| {
        const raw = s.base[0..s.len];
        try std.testing.expect(std.mem.indexOf(u8, raw, secret_marker) == null);
    }
}

test "concurrent writer + 4 readers seqlock stress test" {
    var dbuf: [256]u8 = undefined;
    const dir = try makeTempDir(&dbuf, "concurrent");
    defer cleanupDir(dir);

    const cfg = store.StoreConfig{
        .hot_max_datoms = 512,
        .hot_max_arena = 64 * 1024,
        .hot_max_dict = 64,
        .hot_max_batches = 256,
        .fsync_enabled = false,
    };

    var w = try store.StoreWriter.open(std.testing.allocator, dir, cfg);
    defer w.close();

    var done = std.atomic.Value(bool).init(false);
    var bad_reads = std.atomic.Value(u64).init(0);

    const ReaderThread = struct {
        fn run(d: []const u8, stop: *std.atomic.Value(bool), errs: *std.atomic.Value(u64)) void {
            var rd = reader.StoreReader.open(std.heap.page_allocator, d) catch {
                _ = errs.fetchAdd(1, .monotonic);
                return;
            };
            defer rd.close();
            var prev_seq: u64 = 0;
            while (!stop.load(.acquire)) {
                rd.refresh() catch {};
                if (rd.hot) |*h| {
                    const wm = h.watermark();
                    if (wm.datom_count > 0) {
                        const tlog = h.hotTlog(wm.datom_count);
                        const last = tlog[tlog.len - 1];
                        if (last.tx_seq < prev_seq and h.seg_id == rd.hot.?.seg_id) {
                            _ = errs.fetchAdd(1, .monotonic);
                        }
                        if (last.tx_seq > prev_seq) prev_seq = last.tx_seq;
                    }
                }
            }
        }
    };

    var threads: [4]std.Thread = undefined;
    for (&threads) |*t| {
        t.* = try std.Thread.spawn(.{}, ReaderThread.run, .{ dir, &done, &bad_reads });
    }

    const ent = fmt.entityId("stress", "counter");
    for (1..200) |i| {
        _ = try w.appendBatch(&.{
            .{ .tx_ns = @intCast(i * 1000), .entity = ent, .attr_ns = "stress", .attr_name = "n", .val_kind = .snabb_imm, .val_raw = fmt.snabbMakeFix(@intCast(i)) },
        }, false);
        if (i % 60 == 0) try w.sealCurrentHot();
    }

    done.store(true, .release);
    for (&threads) |*t| t.join();
    try std.testing.expectEqual(@as(u64, 0), bad_reads.load(.acquire));
}

test "wire batch encode/decode round-trip" {
    const items = [_]store.InputDatom{
        .{ .tx_ns = 12345, .entity = 42, .attr_ns = "obs", .attr_name = "psi-some-ms", .val_kind = .snabb_imm, .val_raw = fmt.snabbMakeFix(12), .op = .assert, .producer = @backingInt(fmt.Producer.obs) },
        .{ .tx_ns = 12346, .entity = 43, .attr_ns = "segel", .attr_name = "focus", .val_kind = .snabb_leaf, .val_raw = fmt.SNABB_TAG_STRING, .payload = "kaj", .op = .assert, .producer = @backingInt(fmt.Producer.segel) },
    };
    const encoded = try wire.encodeBatch(std.testing.allocator, &items);
    defer std.testing.allocator.free(encoded);
    const decoded = try wire.decodeBatch(std.testing.allocator, encoded);
    defer std.testing.allocator.free(decoded);
    try std.testing.expectEqual(@as(usize, 2), decoded.len);
    try std.testing.expectEqualStrings("obs", decoded[0].attr_ns);
    try std.testing.expectEqualStrings("psi-some-ms", decoded[0].attr_name);
    try std.testing.expectEqualStrings("kaj", decoded[1].payload);
}

const sys = @import("sys");

fn pbtSeed() u64 {
    if (sys.getenv("VIRKE_PBT_SEED")) |s| return std.fmt.parseInt(u64, s, 0) catch 0;
    var rnd: [8]u8 = undefined;
    _ = linux.getrandom(&rnd, rnd.len, 0);
    return std.mem.readInt(u64, &rnd, .little);
}

fn pick(r: std.Random, comptime T: type, menu: []const T) T {
    return menu[r.uintLessThan(usize, menu.len)];
}

fn ringCandidates(dir: []const u8, name: []const u8, out: *[9][256]u8, lens: *[9]usize) void {
    const pid = linux.getpid();
    for (0..9) |k| {
        const s = (if (k == 0)
            std.fmt.bufPrint(&out[k], "{s}/{s}.ring", .{ dir, name })
        else if (k == 1)
            std.fmt.bufPrint(&out[k], "{s}/{s}-{d}.ring", .{ dir, name, pid })
        else
            std.fmt.bufPrint(&out[k], "{s}/{s}-{d}-{d}.ring", .{ dir, name, pid, k - 1 })) catch unreachable;
        lens[k] = s.len;
    }
}

const MAX_RECS: usize = 6000;

const ProducerThread = struct {
    r: ring.SpscRing,
    id: u64,
    n: usize,
    accepted: [MAX_RECS]bool = @splat(false),
    refused: usize = 0,
    fn run(self: *ProducerThread) void {
        for (0..self.n) |i| {
            const ok = self.r.pushInt(@intCast(i), self.id, "segel", "frame-draw-us", @intCast(i), .assert);
            self.accepted[i] = ok;
            if (!ok) self.refused += 1;
        }
    }
};

const Consumer = struct {
    rings: [9]?ring.SpscRing = @splat(null),
    paths: *[9][256]u8,
    lens: *[9]usize,
    got: *[10][MAX_RECS]u8,
    last: [10]i64 = @splat(-1),
    out_of_order: usize = 0,
    phantom: usize = 0,

    fn onRec(c: *Consumer, rec: ring.RingRecord) void {
        if (rec.entity == 0 or rec.entity > 10 or !fmt.snabbIsFix(rec.val_raw)) {
            c.phantom += 1;
            return;
        }
        const v = fmt.snabbGetFix(rec.val_raw);
        const p: usize = @intCast(rec.entity - 1);
        if (v < 0 or v >= MAX_RECS) {
            c.phantom += 1;
            return;
        }
        if (v <= c.last[p]) c.out_of_order += 1;
        c.last[p] = v;
        c.got[p][@intCast(v)] +|= 1;
    }

    fn step(c: *Consumer) void {
        for (0..9) |k| {
            if (c.rings[k] == null) {
                c.rings[k] = ring.SpscRing.openExisting(c.paths[k][0..c.lens[k]]) catch null;
            }
            if (c.rings[k]) |*r| _ = r.drain(4096, c, Consumer.onRec);
        }
    }
};

const ConsumerThread = struct {
    c: *Consumer,
    stop: *std.atomic.Value(bool),
    fn run(self: *ConsumerThread) void {
        while (!self.stop.load(.acquire)) self.c.step();
    }
};

test "PBT: concurrent producers of one ring name each get a ring of their own; every accepted record drains once, in order, untorn; only orphaned per-process rings are reaped" {
    const seed = pbtSeed();
    errdefer std.debug.print("ring PBT seed: VIRKE_PBT_SEED={d}\n", .{seed});
    var prng = std.Random.DefaultPrng.init(seed);
    const r = prng.random();

    var reach_shared_name: usize = 0;
    var reach_busy: usize = 0;
    var reach_refused: usize = 0;
    var reach_reaped: usize = 0;

    for (0..24) |case| {
        var dbuf: [256]u8 = undefined;
        const dir = try makeTempDir(&dbuf, "rings");
        var paths: [9][256]u8 = undefined;
        var lens: [9]usize = undefined;
        ringCandidates(dir, "segel", &paths, &lens);
        defer {
            for (0..9) |k| sys.unlink(paths[k][0..lens[k]]) catch {};
            var z: [257]u8 = undefined;
            @memcpy(z[0..dir.len], dir);
            z[dir.len] = 0;
            _ = linux.rmdir(@ptrCast(&z));
        }

        const want = pick(r, usize, &.{ 1, 2, 3, 9, 10, 10 });
        const n = pick(r, usize, &.{ 0, 1, 64, 1500, MAX_RECS, MAX_RECS, MAX_RECS, MAX_RECS });
        const concurrent_consumer = case % 3 == 0;

        const producers = try std.testing.allocator.alloc(ProducerThread, want);
        defer std.testing.allocator.free(producers);
        var opened: usize = 0;
        for (0..want) |i| {
            if (ring.SpscRing.openOrCreate(paths[0][0..lens[0]], .segel)) |h| {
                producers[opened] = .{ .r = h, .id = i + 1, .n = n };
                opened += 1;
            } else |e| {
                try std.testing.expectEqual(error.RingBusy, e);
                reach_busy += 1;
            }
        }
        defer for (producers[0..opened]) |*p| p.r.close();
        try std.testing.expectEqual(@min(want, 9), opened);
        if (opened > 1) reach_shared_name += 1;
        for (producers[0..opened], 0..) |*a, i| for (producers[i + 1 .. opened]) |*b| {
            const sa = try sys.fstat(a.r.fd);
            const sb = try sys.fstat(b.r.fd);
            try std.testing.expect(sa.ino != sb.ino);
        };

        var got: [10][MAX_RECS]u8 = @splat(@splat(0));
        var cons = Consumer{ .paths = &paths, .lens = &lens, .got = &got };
        defer for (&cons.rings) |*o| if (o.*) |*h| h.close();
        var stop = std.atomic.Value(bool).init(false);
        var ct = ConsumerThread{ .c = &cons, .stop = &stop };
        var cthread: ?std.Thread = if (concurrent_consumer) try std.Thread.spawn(.{}, ConsumerThread.run, .{&ct}) else null;

        var threads: [9]std.Thread = undefined;
        for (producers[0..opened], 0..) |*p, i| threads[i] = try std.Thread.spawn(.{}, ProducerThread.run, .{p});
        for (threads[0..opened]) |t| t.join();
        stop.store(true, .release);
        if (cthread) |t| t.join();
        cthread = null;
        cons.step();
        cons.step();

        try std.testing.expectEqual(@as(usize, 0), cons.phantom);
        try std.testing.expectEqual(@as(usize, 0), cons.out_of_order);
        for (cons.rings) |o| if (o) |h| try std.testing.expectEqual(@as(u64, 0), h.tornBytes());
        for (producers[0..opened]) |*p| {
            if (p.refused > 0) reach_refused += 1;
            try std.testing.expectEqual(@as(u64, p.refused), p.r.droppedCount());
            for (0..n) |i| {
                try std.testing.expectEqual(@as(u8, if (p.accepted[i]) 1 else 0), got[p.id - 1][i]);
            }
        }

        var closed: [9]bool = @splat(false);
        for (producers[0..opened], 0..) |*p, i| if (r.boolean()) {
            p.r.close();
            closed[i] = true;
        };
        cons.step();
        for (0..9) |k| {
            const name_start = dir.len + 1;
            const name = paths[k][name_start..lens[k]];
            const h = if (cons.rings[k]) |*hh| hh else continue;
            var owner_open = false;
            for (producers[0..opened], 0..) |*p, i| {
                if (closed[i]) continue;
                const sp = try sys.fstat(p.r.fd);
                const sc = try sys.fstat(h.fd);
                if (sp.ino == sc.ino) owner_open = true;
            }
            const reap = ring.isPerProcessName(name) and h.reapable();
            if (owner_open) try std.testing.expect(!reap);
            if (reap) {
                reach_reaped += 1;
                try sys.unlink(paths[k][0..lens[k]]);
                h.close();
                cons.rings[k] = null;
            }
        }
        var again = try ring.SpscRing.openOrCreate(paths[0][0..lens[0]], .segel);
        defer again.close();
        try std.testing.expect(again.pushInt(1, 1, "segel", "frame-draw-us", 0, .assert));
        var seen_again = false;
        for (0..9) |k| {
            const st = sys.fstatat(linux.AT.FDCWD, paths[k][0..lens[k]], 0) catch continue;
            const sa = try sys.fstat(again.fd);
            if (st.ino == sa.ino) seen_again = true;
        }
        try std.testing.expect(seen_again);
    }
    try std.testing.expect(reach_shared_name > 0);
    try std.testing.expect(reach_busy > 0);
    try std.testing.expect(reach_refused > 0);
    try std.testing.expect(reach_reaped > 0);
}

test "PBT: scanTimeRange returns exactly the datoms in [since, until] over hot and sealed segments, whatever order producers stamp tx_ns in" {
    const seed = pbtSeed();
    errdefer std.debug.print("tlog PBT seed: VIRKE_PBT_SEED={d}\n", .{seed});
    var prng = std.Random.DefaultPrng.init(seed);
    const r = prng.random();
    const gpa = std.testing.allocator;

    var reach_unsorted_sealed: usize = 0;
    var reach_nonempty_hit: usize = 0;
    var reach_legacy_out_of_order: usize = 0;
    var reach_future_history: usize = 0;

    // The first two rounds are pinned: 40 random rounds miss the future-history or legacy case on a rare seed.
    for (0..40) |round| {
        var dbuf: [256]u8 = undefined;
        const dir = try makeTempDir(&dbuf, "tlog");
        defer cleanupDir(dir);

        const n = if (round < 2) 900 else pick(r, usize, &.{ 0, 1, 2, 255, 256, 257, 900 });
        const shape: u8 = switch (round) {
            0 => 6,
            1 => 1,
            else => r.uintLessThan(u8, 7),
        };
        const now: i64 = 1_766_000_000 * std.time.ns_per_s;
        const tx = try gpa.alloc(i64, n);
        defer gpa.free(tx);
        const attr_b = try gpa.alloc(bool, n);
        defer gpa.free(attr_b);
        for (0..n) |i| {
            const ii: i64 = @intCast(i);
            tx[i] = switch (shape) {
                0 => now + ii * 1000,
                1 => now - ii * 1000,
                2 => r.intRangeAtMost(i64, 1, 50_000) * std.time.ns_per_s,
                3 => if (r.boolean()) now + r.intRangeAtMost(i64, 0, 3600) * std.time.ns_per_s else r.intRangeAtMost(i64, 1, 3000) * std.time.ns_per_s,
                4 => now + r.intRangeAtMost(i64, 0, 3) * 1000,
                6 => std.math.maxInt(i64) - r.intRangeAtMost(i64, 0, 1 << 60),
                else => pick(r, i64, &.{ 1, 2, 1000, now - 1, now, now + 1, std.math.maxInt(i64) - 1 }),
            };
            attr_b[i] = r.boolean();
        }

        const seal_p = pick(r, u32, &.{ 0, 10, 50, 100 });
        const legacy = if (round < 2) round == 1 else r.uintLessThan(u8, 3) == 0;
        {
            var w = try store.StoreWriter.open(gpa, dir, .{
                .tx_clock = .producer,
                .hot_max_datoms = 256,
                .hot_max_arena = 64 * 1024,
                .hot_max_dict = 64,
                .hot_max_batches = 64,
                .fsync_enabled = false,
                .sort_tlog_at_seal = !legacy,
                .seal_version = pick(r, u32, &.{ fmt.FORMAT_VERSION, fmt.FORMAT_VERSION_V2 }),
            });
            defer w.close();
            var i: usize = 0;
            var batch: [64]store.InputDatom = undefined;
            while (i < n) {
                const len = @min(n - i, 1 + r.uintLessThan(usize, 64));
                for (0..len) |j| {
                    batch[j] = .{
                        .tx_ns = tx[i + j],
                        .entity = @intCast(i + j + 1),
                        .attr_ns = "obs",
                        .attr_name = if (attr_b[i + j]) "load1" else "mem-avail-kb",
                        .val_kind = .snabb_imm,
                        .val_raw = fmt.snabbMakeFix(@intCast(i + j)),
                    };
                }
                _ = try w.appendBatch(batch[0..len], false);
                i += len;
                if (r.uintLessThan(u32, 100) < seal_p) try w.sealCurrentHot();
            }
        }

        var rd = try reader.StoreReader.open(gpa, dir);
        defer rd.close();
        for (rd.sealed.items) |*s| {
            const tl = &s.tlog;
            if (legacy) {
                try std.testing.expect((s.hdr.flags & fmt.SEG_FLAG_TLOG_TIME_SORTED) == 0);
                for (1..tl.count()) |k| {
                    if (tl.txNs(k - 1) > tl.txNs(k)) {
                        reach_legacy_out_of_order += 1;
                        break;
                    }
                }
                continue;
            }
            try std.testing.expect((s.hdr.flags & fmt.SEG_FLAG_TLOG_TIME_SORTED) != 0);
            for (1..tl.count()) |k| {
                if (tl.txNs(k - 1) > tl.txNs(k)) return error.SealedTlogNotSorted;
            }
            if (shape != 0 and tl.count() > 1) reach_unsorted_sealed += 1;
        }

        const seen = try gpa.alloc(u8, n + 1);
        defer gpa.free(seen);
        for (0..12) |_| {
            const ends = [_]i64{ std.math.minInt(i64), 0, 1, now - 1, now, now + 1, std.math.maxInt(i64) };
            var a = if (n > 0 and r.boolean()) tx[r.uintLessThan(usize, n)] + r.intRangeAtMost(i64, -1, 1) else pick(r, i64, &ends);
            var b = if (n > 0 and r.boolean()) tx[r.uintLessThan(usize, n)] + r.intRangeAtMost(i64, -1, 1) else pick(r, i64, &ends);
            if (a > b) std.mem.swap(i64, &a, &b);
            const filter = r.uintLessThan(u8, 3);
            @memset(seen, 0);
            const Ctx = struct {
                seen: []u8,
                fn cb(c: *@This(), d: reader.ResolvedDatom) bool {
                    const e: usize = @intCast(d.datom.entity);
                    if (e < c.seen.len) c.seen[e] +|= 1;
                    return true;
                }
            };
            var ctx = Ctx{ .seen = seen };
            const an: ?[]const u8 = if (filter == 0) null else "obs";
            const nm: ?[]const u8 = if (filter == 0) null else if (filter == 1) "load1" else "mem-avail-kb";
            rd.scanTimeRange(a, b, an, nm, &ctx, Ctx.cb);
            for (0..n) |i| {
                const in_window = tx[i] >= a and tx[i] <= b;
                const in_attr = filter == 0 or (filter == 1) == attr_b[i];
                const expect: u8 = if (in_window and in_attr) 1 else 0;
                if (expect == 1) reach_nonempty_hit += 1;
                try std.testing.expectEqual(expect, seen[i + 1]);
            }
        }

        {
            var w = try store.StoreWriter.open(gpa, dir, .{
                .hot_max_datoms = 256,
                .hot_max_arena = 64 * 1024,
                .hot_max_dict = 64,
                .hot_max_batches = 64,
                .fsync_enabled = false,
            });
            defer w.close();
            const before = w.fs.nowNs();
            const one = [_]store.InputDatom{.{ .tx_ns = 0, .entity = n + 1, .attr_ns = "obs", .attr_name = "load1", .val_kind = .snabb_imm, .val_raw = fmt.snabbMakeFix(0) }};
            _ = try w.appendBatch(&one, false);
            const after = w.fs.nowNs();
            if (n > 0 and std.mem.max(i64, tx) > after) reach_future_history += 1;
            try std.testing.expect(w.last_tx_ns >= before and w.last_tx_ns <= after);
        }
    }
    try std.testing.expect(reach_future_history > 0);
    try std.testing.expect(reach_unsorted_sealed > 0);
    try std.testing.expect(reach_nonempty_hit > 0);
    try std.testing.expect(reach_legacy_out_of_order > 0);
}

const LayoutValue = union(enum) { long: i64, double: f64, boolean: bool, text: u8 };

const LayoutFact = struct { tx_ns: i64, entity: u64, attr: u8, op: fmt.OpKind, val: LayoutValue };

const Datoms = struct {
    gpa: std.mem.Allocator,
    items: std.ArrayListUnmanaged(fmt.Datom) = .empty,
    limit: usize = std.math.maxInt(usize),
    failed: bool = false,

    fn cb(self: *Datoms, rd: reader.ResolvedDatom) bool {
        self.items.append(self.gpa, rd.datom) catch {
            self.failed = true;
            return false;
        };
        return self.items.items.len < self.limit;
    }
};

const LayoutReach = struct {
    v2_segments: usize = 0,
    mixed_stores: usize = 0,
    v2_rolled_up_from_v1: usize = 0,
    v2_block: usize = 0,
    v2_unsorted: usize = 0,
    tombstone: usize = 0,
    as_of_hit: usize = 0,
    agg_number: usize = 0,
    agg_refused: usize = 0,
    agg_nan: usize = 0,
};

fn sameNumber(want: ?reader.Number, got: ?reader.Number) bool {
    const w = want orelse return got == null;
    const g = got orelse return false;
    return switch (w) {
        .long => |x| g == .long and g.long == x,
        .double => |x| g == .double and (g.double == x or (std.math.isNan(x) and std.math.isNan(g.double))),
    };
}

/// The aggregate over the log itself, or null where a value is not a number
/// or min/max would mix longs and doubles.
fn modelAggregate(log: []const LayoutFact, since: i64, until: i64, attr: u8, op: reader.AggOp) ?reader.Aggregate {
    var out: reader.Aggregate = .{};
    var saw_long = false;
    var saw_double = false;
    var saw_nan = false;
    var low: f64 = std.math.inf(f64);
    var high: f64 = -std.math.inf(f64);
    var low_long: i64 = std.math.maxInt(i64);
    var high_long: i64 = std.math.minInt(i64);
    for (log) |f| {
        if (f.attr != attr or f.tx_ns < since or f.tx_ns > until) continue;
        if (f.op == .retract or f.op == .tombstone) continue;
        out.n += 1;
        switch (f.val) {
            .long => |x| {
                saw_long = true;
                if (op == .sum) out.longs += x;
                low_long = @min(low_long, x);
                high_long = @max(high_long, x);
            },
            .double => |x| {
                saw_double = true;
                if (op == .sum) out.doubles += x;
                if (std.math.isNan(x)) saw_nan = true;
                low = @min(low, x);
                high = @max(high, x);
            },
            else => return null,
        }
    }
    out.any_double = op == .sum and saw_double;
    if (op == .min or op == .max) {
        if (saw_long and saw_double) return null;
        if (saw_long) out.best = .{ .long = if (op == .min) low_long else high_long };
        if (saw_double) out.best = .{ .double = if (saw_nan) std.math.nan(f64) else if (op == .min) low else high };
    }
    return out;
}

fn expectSameReads(gpa: std.mem.Allocator, r: std.Random, a: *const reader.StoreReader, b: *const reader.StoreReader, log: []const LayoutFact, n_ent: u64, reach: *LayoutReach) !void {
    const attrs = [_][]const u8{ "a0", "a1", "a2", "absent" };
    for (0..24) |_| {
        var lo = if (log.len > 0 and r.boolean()) log[r.uintLessThan(usize, log.len)].tx_ns + r.intRangeAtMost(i64, -1, 1) else pick(r, i64, &.{ std.math.minInt(i64), 0, std.math.maxInt(i64) });
        var hi = if (log.len > 0 and r.boolean()) log[r.uintLessThan(usize, log.len)].tx_ns + r.intRangeAtMost(i64, -1, 1) else pick(r, i64, &.{ std.math.minInt(i64), 0, std.math.maxInt(i64) });
        if (lo > hi and r.uintLessThan(u8, 8) != 0) std.mem.swap(i64, &lo, &hi);
        const attr = r.uintLessThan(u8, attrs.len);
        const by_attr = r.boolean();
        const ns: ?[]const u8 = if (by_attr) "lay" else null;
        const name: ?[]const u8 = if (by_attr) attrs[attr] else null;
        const entity = r.uintLessThan(u64, n_ent + 1) + 1;
        const keys = [2]u64{ fmt.valKeySigned(r.intRangeAtMost(i64, -60, 60)), if (r.boolean()) std.math.maxInt(u64) else fmt.valKeySigned(r.intRangeAtMost(i64, -60, 60)) };
        const limit = pick(r, usize, &.{ 1, 17, std.math.maxInt(usize) });

        var got: [2]Datoms = undefined;
        var as_of: [2]?reader.ResolvedDatom = undefined;
        for (&got, &as_of, [_]*const reader.StoreReader{ a, b }) |*g, *latest, rd| {
            g.* = .{ .gpa = gpa, .limit = limit };
            rd.scanTimeRange(lo, hi, ns, name, g, Datoms.cb);
            rd.scanEntity(entity, ns, name, hi, g, Datoms.cb);
            rd.scanAvet("lay", attrs[attr], keys[0], keys[1], lo, hi, g, Datoms.cb);
            latest.* = rd.latestAttrAsOf(entity, "lay", attrs[attr], hi);
        }
        defer for (&got) |*g| g.items.deinit(gpa);
        try std.testing.expect(!got[0].failed and !got[1].failed);
        try std.testing.expectEqualSlices(u8, std.mem.sliceAsBytes(got[0].items.items), std.mem.sliceAsBytes(got[1].items.items));
        try std.testing.expectEqual(as_of[0] == null, as_of[1] == null);
        if (as_of[0]) |w| {
            reach.as_of_hit += 1;
            try std.testing.expectEqual(w.datom, as_of[1].?.datom);
        }

        inline for (comptime std.enums.values(reader.AggOp)) |op| {
            const want = modelAggregate(log, lo, hi, attr, op);
            for ([_]*const reader.StoreReader{ a, b }) |rd| {
                const res = rd.aggregateRange(lo, hi, "lay", attrs[attr], op);
                try std.testing.expectEqual(want == null, res == null);
                const w = want orelse continue;
                const g = res.?;
                try std.testing.expectEqual(w.n, g.n);
                try std.testing.expectEqual(w.longs, g.longs);
                try std.testing.expectEqual(w.any_double, g.any_double);
                // Quarters below 2^20 sum exactly, so row order cannot show here.
                try std.testing.expect(sameNumber(.{ .double = w.doubles }, .{ .double = g.doubles }));
                try std.testing.expect(sameNumber(w.best, g.best));
            }
            if (want) |w| {
                if (w.n > 0) reach.agg_number += 1;
                if (w.best) |x| if (x == .double and std.math.isNan(x.double)) {
                    reach.agg_nan += 1;
                };
            } else reach.agg_refused += 1;
        }
    }
}

test "PBT: a store sealed as columns answers every read as one sealed as rows, before and after a roll-up" {
    const seed = pbtSeed();
    errdefer std.debug.print("layout PBT seed: VIRKE_PBT_SEED={d}\n", .{seed});
    var prng = std.Random.DefaultPrng.init(seed);
    const r = prng.random();
    const gpa = std.testing.allocator;
    var reach: LayoutReach = .{};

    for (0..60) |_| {
        var dbufs: [2][256]u8 = undefined;
        const dirs = [2][]const u8{ try makeTempDir(&dbufs[0], "rows"), try makeTempDir(&dbufs[1], "cols") };
        defer for (dirs) |d| cleanupDir(d);
        const cfg: store.StoreConfig = .{
            .tx_clock = .producer,
            .hot_max_datoms = 512,
            .hot_max_arena = 64 * 1024,
            .hot_max_dict = 64,
            .hot_max_batches = 512,
            .fsync_enabled = false,
            .sort_tlog_at_seal = r.uintLessThan(u8, 4) != 0,
            .seal_version = fmt.FORMAT_VERSION,
        };
        var ws: [2]store.StoreWriter = undefined;
        ws[0] = try store.StoreWriter.open(gpa, dirs[0], cfg);
        defer ws[0].close();
        ws[1] = try store.StoreWriter.open(gpa, dirs[1], cfg);
        defer ws[1].close();

        var log: std.ArrayListUnmanaged(LayoutFact) = .empty;
        defer log.deinit(gpa);
        const n = pick(r, usize, &.{ 0, 1, 15, 16, 17, 33, 400, 1500 });
        const n_ent = pick(r, u64, &.{ 1, 3, 40 });
        const v2_odds = pick(r, u8, &.{ 50, 100 });
        // Two of three attributes hold one numeric type, so aggregates over
        // them are not all refused; the last may hold anything.
        const attr_double = [2]bool{ r.boolean(), r.boolean() };
        const odd_values = r.boolean();
        const nan_odds = pick(r, u8, &.{ 0, 0, 10 });
        const op_odds = pick(r, u8, &.{ 0, 5, 40 });
        const now: i64 = 1_766_000_000 * std.time.ns_per_s;
        const span = pick(r, i64, &.{ 3, 1_000_000, 40 * 24 * std.time.ns_per_hour });

        while (log.items.len < n) {
            const len = @min(n - log.items.len, 1 + r.uintLessThan(usize, 48));
            var batch: [48]store.InputDatom = undefined;
            var payloads: [48][8]u8 = undefined;
            for (batch[0..len], payloads[0..len]) |*it, *payload| {
                const attr = r.uintLessThan(u8, 3);
                const kind = if (attr < 2) @as(u8, if (attr_double[attr]) 1 else 0) else if (odd_values) r.uintLessThan(u8, 4) else r.uintLessThan(u8, 2);
                const val: LayoutValue = switch (kind) {
                    0 => .{ .long = if (r.uintLessThan(u8, 8) == 0) pick(r, i64, &.{ std.math.minInt(i64), std.math.maxInt(i64), 0 }) else r.intRangeAtMost(i64, -50, 50) },
                    1 => .{ .double = if (r.uintLessThan(u8, 100) < nan_odds) std.math.nan(f64) else @as(f64, @floatFromInt(r.intRangeAtMost(i32, -4000, 4000))) / 4 },
                    2 => .{ .boolean = r.boolean() },
                    else => .{ .text = r.int(u8) },
                };
                const f: LayoutFact = .{
                    .tx_ns = now + r.intRangeAtMost(i64, 0, span),
                    .entity = r.uintLessThan(u64, n_ent) + 1,
                    .attr = attr,
                    .op = if (r.uintLessThan(u8, 100) < op_odds) pick(r, fmt.OpKind, &.{ .retract, .keyframe, .tombstone }) else .assert,
                    .val = val,
                };
                it.* = .{
                    .tx_ns = f.tx_ns,
                    .entity = f.entity,
                    .attr_ns = "lay",
                    .attr_name = ([_][]const u8{ "a0", "a1", "a2" })[attr],
                    .val_kind = .snabb_leaf,
                    .val_raw = 0,
                    .payload = payload,
                    .op = f.op,
                    .producer = r.int(u16),
                };
                switch (val) {
                    .long => |x| if (x >= -50 and x <= 50 and r.boolean()) {
                        it.val_kind = .snabb_imm;
                        it.val_raw = fmt.snabbMakeFix(x);
                        it.payload = &.{};
                    } else {
                        std.mem.writeInt(i64, payload, x, .little);
                        it.val_raw = fmt.SNABB_TAG_LONG;
                    },
                    .double => |x| if (r.boolean()) {
                        it.val_kind = .f64_inline;
                        it.val_raw = @bitCast(x);
                        it.payload = &.{};
                    } else {
                        std.mem.writeInt(u64, payload, @bitCast(x), .little);
                        it.val_raw = fmt.SNABB_TAG_DOUBLE;
                    },
                    .boolean => |x| {
                        it.val_kind = .snabb_imm;
                        it.val_raw = if (x) fmt.SNABB_TRUE else fmt.SNABB_FALSE;
                        it.payload = &.{};
                    },
                    .text => |x| {
                        payload.* = @splat('a' + x % 26);
                        it.val_raw = fmt.SNABB_TAG_STRING;
                    },
                }
                if (f.op == .tombstone) reach.tombstone += 1;
                try log.append(gpa, f);
            }
            for (&ws) |*w| _ = try w.appendBatch(batch[0..len], false);
            if (r.uintLessThan(u8, 100) < 15) {
                ws[1].cfg.seal_version = if (r.uintLessThan(u8, 100) < v2_odds) fmt.FORMAT_VERSION_V2 else fmt.FORMAT_VERSION;
                for (&ws) |*w| try w.sealCurrentHot();
            }
        }

        var had_v1 = false;
        for (0..2) |round| {
            var rds: [2]reader.StoreReader = undefined;
            rds[0] = try reader.StoreReader.open(gpa, dirs[0]);
            defer rds[0].close();
            rds[1] = try reader.StoreReader.open(gpa, dirs[1]);
            defer rds[1].close();
            for (rds[0].sealed.items) |*s| try std.testing.expect(s.soaColumns() == null);
            var v1: usize = 0;
            var v2: usize = 0;
            for (rds[1].sealed.items) |*s| if (s.soaColumns()) |c| {
                v2 += 1;
                if (c.tx_ns.len >= 16) reach.v2_block += 1;
                if (!cfg.sort_tlog_at_seal) reach.v2_unsorted += 1;
            } else {
                v1 += 1;
            };
            reach.v2_segments += v2;
            if (v1 > 0 and v2 > 0) reach.mixed_stores += 1;
            if (round == 1 and had_v1 and v1 == 0 and v2 > 0) reach.v2_rolled_up_from_v1 += 1;
            had_v1 = v1 > 0;
            try expectSameReads(gpa, r, &rds[0], &rds[1], log.items, n_ent, &reach);

            ws[1].cfg.seal_version = fmt.FORMAT_VERSION_V2;
            for (&ws) |*w| _ = try w.compactFinishedDays(now + 90 * 24 * std.time.ns_per_hour);
        }
    }
    inline for (@typeInfo(LayoutReach).@"struct".field_names) |name| {
        errdefer std.debug.print("never reached: {s}\n", .{name});
        try std.testing.expect(@field(reach, name) > 0);
    }
}

test "a scan or aggregate over inline values never touches a cold column page" {
    const gpa = std.testing.allocator;
    var dbuf: [256]u8 = undefined;
    const dir = try makeTempDir(&dbuf, "cold");
    defer cleanupDir(dir);
    var want: i128 = 0;
    {
        var w = try store.StoreWriter.open(gpa, dir, .{ .tx_clock = .producer, .hot_max_datoms = 4096, .fsync_enabled = false });
        defer w.close();
        for (0..2000) |i| {
            want += @intCast(i);
            _ = try w.appendBatch(&.{.{ .tx_ns = @intCast(i + 1), .entity = i % 7 + 1, .attr_ns = "lay", .attr_name = if (i < 1990) "a0" else "late", .val_kind = .snabb_imm, .val_raw = fmt.snabbMakeFix(@intCast(i)) }}, false);
        }
        try w.sealCurrentHot();
    }
    var rd = try reader.StoreReader.open(gpa, dir);
    defer rd.close();
    const s = &rd.sealed.items[0];
    // A read of a protected page kills the test with SIGSEGV.
    inline for (.{ fmt.Col.tx_seq, fmt.Col.val_len, fmt.Col.flags }) |col| {
        const len = fmt.alignPage(s.tlog.count() * @sizeOf(fmt.SoaColumns.Elem(col)));
        const rc = linux.mprotect(s.base + @as(usize, @intCast(s.hdr.col_offs[@backingInt(col)])), len, .{});
        try std.testing.expectEqual(linux.E.SUCCESS, linux.errno(rc));
    }
    var sum: i128 = 0;
    for ([_][]const u8{ "a0", "late" }) |name| sum += rd.aggregateRange(0, std.math.maxInt(i64), "lay", name, .sum).?.longs;
    try std.testing.expectEqual(want, sum);
    var none: Datoms = .{ .gpa = gpa };
    rd.scanTimeRange(1, 1900, "lay", "late", &none, Datoms.cb);
    try std.testing.expectEqual(@as(usize, 0), none.items.items.len);
}

test "PBT: a v2 segment whose column table is misaligned, out of the file or overlapping is refused" {
    const seed = pbtSeed();
    errdefer std.debug.print("column table PBT seed: VIRKE_PBT_SEED={d}\n", .{seed});
    var prng = std.Random.DefaultPrng.init(seed);
    const r = prng.random();
    const widths = [fmt.col_count]u64{ 8, 4, 4, 8, 8, 8, 4, 4 };
    const page: u64 = fmt.PAGE_SIZE;
    var accepted: usize = 0;
    var refused: [3]usize = @splat(0);
    const file = try std.testing.allocator.alignedAlloc(u8, .fromByteUnits(fmt.PAGE_SIZE), 24 * fmt.PAGE_SIZE);
    defer std.testing.allocator.free(file);
    for (0..4000) |_| {
        var hdr = std.mem.zeroes(fmt.SegmentHeader);
        hdr.version = fmt.FORMAT_VERSION_V2;
        const n = pick(r, u64, &.{ 0, 1, 2048, 2049, 4096, 4097 });
        hdr.datom_count = n;
        var at: u64 = page;
        for (&hdr.col_offs, widths) |*o, w| {
            o.* = at;
            at += fmt.alignPage(@intCast(n * w));
        }
        for (0..r.uintLessThan(usize, 3)) |_| {
            const o = &hdr.col_offs[r.uintLessThan(usize, fmt.col_count)];
            o.* = switch (r.uintLessThan(u8, 5)) {
                0 => r.uintLessThan(u64, 26) * page,
                1 => o.* +% pick(r, u64, &.{ 1, 4, 8, 4096 }),
                2 => pick(r, u64, &.{ 0, std.math.maxInt(u64), std.math.maxInt(u64) - page + 1, file.len }),
                3 => hdr.col_offs[r.uintLessThan(usize, fmt.col_count)],
                else => o.* -| page,
            };
        }
        // One owner per page: whole pages, so an overlap is a page claimed twice.
        var owners: [24]u8 = @splat(0);
        var bad: ?usize = null;
        for (hdr.col_offs, widths) |o, w| {
            if (o % page != 0) {
                bad = 0;
            } else if (o < page or o > file.len or n * w > file.len - o) {
                bad = bad orelse 1;
            } else for (0..@intCast((n * w + page - 1) / page)) |p| {
                const slot = &owners[@as(usize, @intCast(o / page)) + p];
                slot.* += 1;
                if (slot.* > 1) bad = bad orelse 2;
            }
        }
        const got = fmt.Tlog.ofSealed(&hdr, file.ptr, file.len);
        try std.testing.expectEqual(bad == null, got != null);
        if (bad) |b| refused[b] += 1 else accepted += 1;
    }
    try std.testing.expect(accepted > 0);
    for (refused) |k| try std.testing.expect(k > 0);
}

test "PBT: a restart with another hot_max_batches keeps every durable record" {
    const seed = pbtSeed();
    errdefer std.debug.print("batch-limit PBT seed: VIRKE_PBT_SEED={d}\n", .{seed});
    var prng = std.Random.DefaultPrng.init(seed);
    const r = prng.random();
    const gpa = std.testing.allocator;
    const menu = [_]u32{ 8, 64, 4096, 4097, 8192, 16384 };
    var reach_past_file: usize = 0;
    for (0..12) |_| {
        var dbuf: [256]u8 = undefined;
        const dir = try makeTempDir(&dbuf, "blim");
        defer cleanupDir(dir);
        var total: u64 = 0;
        var made_with: u32 = 0;
        for (0..2 + r.uintLessThan(usize, 4)) |_| {
            const lim = menu[r.uintLessThan(usize, menu.len)];
            if (made_with == 0) made_with = lim;
            if (fmt.alignPage(@as(usize, made_with) * 4) / 4 < lim) reach_past_file += 1;
            var w = try store.StoreWriter.open(gpa, dir, .{ .hot_max_batches = lim, .hot_max_datoms = 1024, .hot_max_arena = 256 * 1024, .hot_max_dict = 64 });
            defer w.close();
            for (0..1 + r.uintLessThan(usize, 6)) |_| {
                total += 1;
                const one = [_]store.InputDatom{.{ .tx_ns = 0, .entity = total, .attr_ns = "obs", .attr_name = if (r.boolean()) "a" else "b", .val_kind = .snabb_imm, .val_raw = fmt.snabbMakeFix(0) }};
                _ = try w.appendBatch(&one, true);
            }
        }
        var rd = try reader.StoreReader.open(gpa, dir);
        defer rd.close();
        var got: u64 = 0;
        for (rd.sealed.items) |*sg| got += sg.tlog.count();
        if (rd.hot) |*h| got += h.hotTlog(h.watermark().datom_count).len;
        try std.testing.expectEqual(total, got);
    }
    try std.testing.expect(reach_past_file > 0);
}

const compact_replay_seed: ?u64 = null;
const compact_cases: usize = 48;

const Kind = enum { imm, str, long, dbl, kw, blob };

const ModelDatom = struct {
    tx_seq: u64,
    tx_ns: i64,
    entity: u64,
    attr: u8,
    op: fmt.OpKind,
    kind: Kind,
    int: i64 = 0,
    float: f64 = 0,
    bytes: []const u8 = &.{},
    kw: u8 = 0,
};

const CompactReach = struct {
    hit_cap: usize = 0,
    merged_days: usize = 0,
    poison: usize = 0,
    kw_across_segments: usize = 0,
};

fn attrName(buf: *[16]u8, i: u8) []const u8 {
    return std.fmt.bufPrint(buf, "attr-{d}", .{i}) catch unreachable;
}

fn kwName(buf: *[16]u8, i: u8) []const u8 {
    return std.fmt.bufPrint(buf, "kw-{d}", .{i}) catch unreachable;
}

fn unlinkStore(dir: []const u8, max_id: u64) void {
    var pbuf: [512]u8 = undefined;
    for ([_][]const u8{ "manifest.bin", "factd.lock" }) |f| {
        if (std.fmt.bufPrintSentinel(&pbuf, "{s}/{s}", .{ dir, f }, 0)) |p| _ = linux.unlink(p) else |_| {}
    }
    var id: u64 = 1;
    while (id <= max_id) : (id += 1) {
        for ([_][]const u8{ "hot", "sealed", "sealed.tmp" }) |ext| {
            if (std.fmt.bufPrintSentinel(&pbuf, "{s}/seg-{d:0>6}.{s}", .{ dir, id, ext }, 0)) |p| _ = linux.unlink(p) else |_| {}
        }
    }
    if (std.fmt.bufPrintSentinel(&pbuf, "{s}", .{dir}, 0)) |p| _ = linux.rmdir(p) else |_| {}
}

const Collected = struct {
    gpa: std.mem.Allocator,
    items: std.ArrayListUnmanaged(ModelDatom) = .empty,
    arena: std.heap.ArenaAllocator,
    failed: bool = false,

    fn cb(self: *Collected, rd: reader.ResolvedDatom) bool {
        const d = rd.datom;
        const an = rd.attrName() orelse {
            self.failed = true;
            return false;
        };
        var m = ModelDatom{
            .tx_seq = d.tx_seq,
            .tx_ns = d.tx_ns,
            .entity = d.entity,
            .attr = std.fmt.parseInt(u8, an.name["attr-".len..], 10) catch 255,
            .op = d.op,
            .kind = .imm,
        };
        if (!std.mem.eql(u8, an.ns, "prop")) m.attr = 255;
        switch (d.val_kind) {
            .snabb_imm => {
                m.kind = .imm;
                m.int = rd.intVal() orelse 0;
            },
            .snabb_leaf => {
                if (rd.strBytes()) |s| {
                    m.kind = .str;
                    m.bytes = self.arena.allocator().dupe(u8, s) catch return false;
                } else if (rd.floatVal()) |f| {
                    m.kind = .dbl;
                    m.float = f;
                } else {
                    m.kind = .long;
                    m.int = rd.intVal() orelse 0;
                }
            },
            .kw_id => {
                m.kind = .kw;
                const kn = rd.seg.attrName(@intCast(d.val_raw)) orelse {
                    self.failed = true;
                    return false;
                };
                m.kw = if (std.mem.eql(u8, kn.ns, "kwns")) std.fmt.parseInt(u8, kn.name["kw-".len..], 10) catch 255 else 255;
            },
            .flat_blob => {
                m.kind = .blob;
                m.bytes = self.arena.allocator().dupe(u8, rd.flatBlob() orelse &.{}) catch return false;
            },
            else => self.failed = true,
        }
        self.items.append(self.gpa, m) catch return false;
        return true;
    }
};

fn modelLess(_: void, a: ModelDatom, b: ModelDatom) bool {
    return a.tx_seq < b.tx_seq;
}

fn expectSameDatom(want: ModelDatom, got: ModelDatom) !void {
    try std.testing.expectEqual(want.tx_seq, got.tx_seq);
    try std.testing.expectEqual(want.tx_ns, got.tx_ns);
    try std.testing.expectEqual(want.entity, got.entity);
    try std.testing.expectEqual(want.attr, got.attr);
    try std.testing.expectEqual(want.op, got.op);
    try std.testing.expectEqual(want.kind, got.kind);
    switch (want.kind) {
        .imm, .long => try std.testing.expectEqual(want.int, got.int),
        .dbl => try std.testing.expectEqual(want.float, got.float),
        .str, .blob => try std.testing.expectEqualSlices(u8, want.bytes, got.bytes),
        .kw => try std.testing.expectEqual(want.kw, got.kw),
    }
}

fn checkReads(gpa: std.mem.Allocator, dir: []const u8, model: []const ModelDatom, rng: std.Random, n_ent: u8, n_attr: u8) !void {
    var rd = try reader.StoreReader.open(gpa, dir);
    defer rd.close();
    try std.testing.expectEqual(@as(u64, model.len), rd.totalDatoms());

    var col = Collected{ .gpa = gpa, .arena = std.heap.ArenaAllocator.init(gpa) };
    defer {
        col.items.deinit(gpa);
        col.arena.deinit();
    }
    rd.scanTimeRange(std.math.minInt(i64), std.math.maxInt(i64), null, null, &col, Collected.cb);
    try std.testing.expect(!col.failed);
    std.mem.sort(ModelDatom, col.items.items, {}, modelLess);
    try std.testing.expectEqual(model.len, col.items.items.len);
    for (model, col.items.items) |w, g| try expectSameDatom(w, g);

    if (model.len > 0) {
        const lo_i = rng.uintLessThan(usize, model.len);
        const hi_i = lo_i + rng.uintLessThan(usize, model.len - lo_i);
        const lo = model[lo_i].tx_ns;
        const hi = model[hi_i].tx_ns;
        var win = Collected{ .gpa = gpa, .arena = std.heap.ArenaAllocator.init(gpa) };
        defer {
            win.items.deinit(gpa);
            win.arena.deinit();
        }
        rd.scanTimeRange(lo, hi, null, null, &win, Collected.cb);
        var want: usize = 0;
        for (model) |m| {
            if (m.tx_ns >= lo and m.tx_ns <= hi) want += 1;
        }
        try std.testing.expectEqual(want, win.items.items.len);
    }

    const probes = [_]i64{ std.math.minInt(i64) + 1, if (model.len > 0) model[model.len / 2].tx_ns else 0, std.math.maxInt(i64) };
    var nbuf: [16]u8 = undefined;
    for (0..n_ent) |e| {
        for (0..n_attr) |a| {
            for (probes) |as_of| {
                var best: ?ModelDatom = null;
                for (model) |m| {
                    if (m.entity == e + 1 and m.attr == a and m.tx_ns <= as_of) best = m;
                }
                const got = rd.latestAttrAsOf(@intCast(e + 1), "prop", attrName(&nbuf, @intCast(a)), as_of);
                if (best == null or best.?.op == .retract) {
                    try std.testing.expect(got == null);
                } else {
                    const g = got orelse return error.TestExpectedEqual;
                    try std.testing.expectEqual(best.?.tx_seq, g.datom.tx_seq);
                }
            }
        }
    }
}

fn runCompactCase(gpa: std.mem.Allocator, seed: u64, reach: *CompactReach) !void {
    var prng = std.Random.DefaultPrng.init(seed);
    const rng = prng.random();

    var dbuf: [256]u8 = undefined;
    const dir = try std.fmt.bufPrint(&dbuf, "/tmp/virke-facts-test-compact-{x}", .{seed ^ @as(u64, @bitCast(@as(i64, @intCast(linux.getpid()))))});
    try ring.ensureDir0700(dir);

    const cfg = store.StoreConfig{
        .tx_clock = .producer,
        .hot_max_datoms = 64,
        .hot_max_arena = 16 * 1024,
        .hot_max_dict = 32,
        .hot_max_batches = 16,
        .fsync_enabled = false,
    };
    var w = try store.StoreWriter.open(gpa, dir, cfg);
    var closed = false;
    defer {
        const max_id = w.manifest.next_seg_id;
        if (!closed) w.close();
        unlinkStore(dir, max_id);
    }

    const kinds_mask: u8 = 1 + rng.uintLessThan(u8, 63);
    const n_attr: u8 = 1 + rng.uintLessThan(u8, 8);
    const n_ent: u8 = 1 + rng.uintLessThan(u8, 6);
    const n_kw: u8 = 1 + rng.uintLessThan(u8, 6);
    const cap = fmt.MAX_MANIFEST_SEGS;
    const seg_menu = [_]usize{ 0, 1, 2, 3, 24, 60, cap - 1, cap, cap + 1, cap + 7 };
    const n_segs = seg_menu[rng.uintLessThan(usize, seg_menu.len)];
    const jump_menu = [_]i64{ 0, 1, std.time.ns_per_s, 3600 * std.time.ns_per_s, 86400 * std.time.ns_per_s };
    const max_jump = jump_menu[rng.uintLessThan(usize, jump_menu.len)];
    const poison_rate: u8 = if (rng.boolean()) 0 else 1 + rng.uintLessThan(u8, 4);
    const seal_last = rng.boolean();

    var model: std.ArrayListUnmanaged(ModelDatom) = .empty;
    defer model.deinit(gpa);
    var payloads = std.heap.ArenaAllocator.init(gpa);
    defer payloads.deinit();
    var kw_segs: [8]u64 = @splat(0);

    var now: i64 = @as(i64, 1_700_000_000) * std.time.ns_per_s + rng.int(i32);
    var anbuf: [16]u8 = undefined;
    var kwbuf: [16]u8 = undefined;
    var poison_buf: [20 * 1024]u8 = @splat('p');

    for (0..n_segs) |si| {
        const per = 1 + rng.uintLessThan(usize, 6);
        var items: [6]store.InputDatom = undefined;
        var pending: [6]ModelDatom = undefined;
        const late = max_jump > 0 and rng.uintLessThan(u8, 3) == 0;
        for (0..per) |i| {
            if (max_jump > 0) now += rng.intRangeAtMost(i64, 0, max_jump);
            var kind: Kind = @fromBackingInt(@intCast(rng.uintLessThan(u8, 6)));
            while ((kinds_mask >> @backingInt(kind)) & 1 == 0) kind = @fromBackingInt(@intCast((@backingInt(kind) + 1) % 6));
            const a = rng.uintLessThan(u8, n_attr);
            const e: u64 = 1 + rng.uintLessThan(u8, n_ent);
            const op: fmt.OpKind = if (rng.uintLessThan(u8, 8) == 0) .retract else .assert;
            const tx = if (i == 0 and late) now - rng.intRangeAtMost(i64, 1, max_jump) else now;
            var m = ModelDatom{ .tx_seq = 0, .tx_ns = tx, .entity = e, .attr = a, .op = op, .kind = kind };
            var it = store.InputDatom{ .tx_ns = tx, .entity = e, .attr_ns = "prop", .attr_name = attrName(&anbuf, a), .val_kind = .snabb_imm, .op = op };
            it.attr_name = try payloads.allocator().dupe(u8, it.attr_name);
            switch (kind) {
                .imm => {
                    m.int = rng.intRangeAtMost(i64, -1000, 1000);
                    it.val_raw = fmt.snabbMakeFix(m.int);
                },
                .str, .blob => {
                    const len = rng.uintLessThan(usize, 40);
                    const b = try payloads.allocator().alloc(u8, len);
                    rng.bytes(b);
                    if (kind == .str) {
                        for (b) |*c| c.* = 'a' + c.* % 26;
                    }
                    m.bytes = b;
                    it.payload = b;
                    it.val_kind = if (kind == .str) .snabb_leaf else .flat_blob;
                    if (kind == .str) it.val_raw = fmt.SNABB_TAG_STRING;
                },
                .long, .dbl => {
                    const b = try payloads.allocator().alloc(u8, 8);
                    if (kind == .long) {
                        m.int = rng.int(i64);
                        std.mem.writeInt(i64, b[0..8], m.int, .little);
                        it.val_raw = fmt.SNABB_TAG_LONG;
                    } else {
                        m.float = @as(f64, @floatFromInt(rng.int(i32))) / 7.0;
                        std.mem.writeInt(u64, b[0..8], @bitCast(m.float), .little);
                        it.val_raw = fmt.SNABB_TAG_DOUBLE;
                    }
                    it.payload = b;
                    it.val_kind = .snabb_leaf;
                },
                .kw => {
                    m.kw = rng.uintLessThan(u8, n_kw);
                    const name = kwName(&kwbuf, m.kw);
                    const b = try payloads.allocator().alloc(u8, 5 + name.len);
                    @memcpy(b[0..4], "kwns");
                    b[4] = 0;
                    @memcpy(b[5..], name);
                    it.payload = b;
                    it.val_kind = .kw_id;
                    if (kw_segs[m.kw] != 0 and kw_segs[m.kw] != si + 1) reach.kw_across_segments += 1;
                    kw_segs[m.kw] = si + 1;
                },
            }
            items[i] = it;
            pending[i] = m;
        }

        if (poison_rate > 0 and rng.uintLessThan(u8, 4) < poison_rate) {
            var pname: [16]u8 = undefined;
            const pn = try std.fmt.bufPrint(&pname, "poison-{d}", .{si});
            const bad = [_]store.InputDatom{
                .{ .tx_ns = now, .entity = 1, .attr_ns = "prop", .attr_name = pn, .val_kind = .snabb_imm, .val_raw = fmt.snabbMakeFix(1) },
                .{ .tx_ns = now, .entity = 1, .attr_ns = "prop", .attr_name = "attr-0", .val_kind = .flat_blob, .payload = &poison_buf },
            };
            try std.testing.expectError(error.SegmentFull, w.appendBatch(&bad, false));
            reach.poison += 1;
        }

        const before = w.manifest.next_tx_seq;
        const last = try w.appendBatch(items[0..per], false);
        try std.testing.expectEqual(before + per - 1, last);
        for (pending[0..per], 0..) |*m, i| {
            m.tx_seq = before + i;
            try model.append(gpa, m.*);
        }

        if (si + 1 < n_segs or seal_last) {
            if (w.manifest.seg_count == cap) reach.hit_cap += 1;
            w.cfg.seal_version = pick(rng, u32, &.{ fmt.FORMAT_VERSION, fmt.FORMAT_VERSION_V2 });
            try w.sealCurrentHot();
            try std.testing.expect(w.manifest.seg_count <= cap);
        }
    }

    try checkReads(gpa, dir, model.items, rng, n_ent, n_attr);

    const now_menu = [_]i64{ std.math.minInt(i64) / 2, now, now + 86400 * std.time.ns_per_s, std.math.maxInt(i64) / 2 };
    const roll_at = now_menu[rng.uintLessThan(usize, now_menu.len)];
    const freed = try w.compactFinishedDays(roll_at);
    if (freed > 0) reach.merged_days += 1;
    const today = @divFloor(roll_at, 86400 * std.time.ns_per_s);
    const segs = w.manifest.segments[0..w.manifest.seg_count];
    for (segs[0..segs.len -| 1], segs[@min(1, segs.len)..]) |a, b| {
        const da = @divFloor(a.max_tx_ns, 86400 * std.time.ns_per_s);
        const db = @divFloor(b.max_tx_ns, 86400 * std.time.ns_per_s);
        try std.testing.expect(!(da == db and da < today));
    }
    try checkReads(gpa, dir, model.items, rng, n_ent, n_attr);

    w.close();
    closed = true;
    w = try store.StoreWriter.open(gpa, dir, cfg);
    closed = false;
    try checkReads(gpa, dir, model.items, rng, n_ent, n_attr);
}

test "property: compaction and the manifest cap preserve every read" {
    const gpa = std.testing.allocator;
    var reach = CompactReach{};
    if (compact_replay_seed) |seed| return runCompactCase(gpa, seed, &reach);
    var rnd: [8]u8 = undefined;
    _ = linux.getrandom(&rnd, rnd.len, 0);
    const base = std.mem.readInt(u64, &rnd, .little);
    for (0..compact_cases) |i| {
        const seed = base +% i;
        runCompactCase(gpa, seed, &reach) catch |e| {
            std.debug.print("compaction property failed: set compact_replay_seed = 0x{x}\n", .{seed});
            return e;
        };
    }
    try std.testing.expect(reach.hit_cap > 0);
    try std.testing.expect(reach.merged_days > 0);
    try std.testing.expect(reach.poison > 0);
    try std.testing.expect(reach.kw_across_segments > 0);
}

const rollup_replay_seed: ?u64 = null;
const rollup_cases: usize = 64;

const RollValue = union(enum) { int: i64, float: f64, nan, boolean: bool, text: u8 };

const RollDatom = struct {
    tx_ns: i64,
    entity: u64,
    attr: usize,
    op: fmt.OpKind,
    durable: bool,
    val: RollValue,

    fn order(a: RollDatom, b: RollDatom) ?std.math.Order {
        if (std.meta.activeTag(a.val) != std.meta.activeTag(b.val)) return null;
        return switch (a.val) {
            .int => |v| std.math.order(v, b.val.int),
            .float => |v| std.math.order(v, b.val.float),
            .boolean => |v| std.math.order(@intFromBool(v), @intFromBool(b.val.boolean)),
            .text, .nan => null,
        };
    }
};

const roll_attrs = [_]struct { ns: []const u8, name: []const u8, rolls: bool }{
    .{ .ns = "proc", .name = "pss-kb", .rolls = true },
    .{ .ns = "segel", .name = "frame-draw-us", .rolls = true },
    .{ .ns = "segel", .name = "checkpoint", .rolls = true },
    .{ .ns = "segel", .name = "frame", .rolls = false },
    .{ .ns = "segel", .name = "checkpoint-note", .rolls = false },
    .{ .ns = "process", .name = "pss-kb", .rolls = false },
    .{ .ns = "varv", .name = "worker-state", .rolls = false },
};

const RollReach = struct {
    dropped: usize = 0,
    warm_whole: usize = 0,
    merged_after_roll: usize = 0,
    cold: usize = 0,
    durable_kept: usize = 0,
    retract_kept: usize = 0,
    forgot_from_warm: usize = 0,
};

const roll_hour: i64 = std.time.ns_per_hour;

fn rollSurvives(part: []const RollDatom, i: usize) bool {
    const d = part[i];
    if (!roll_attrs[d.attr].rolls or d.durable or d.op == .retract) return true;
    var lowest = true;
    var highest = true;
    var newest = true;
    const ordered = d.val != .text and d.val != .nan;
    for (part, 0..) |o, j| {
        if (j == i or o.entity != d.entity or o.attr != d.attr or o.durable or o.op == .retract) continue;
        if (@divFloor(o.tx_ns, roll_hour) != @divFloor(d.tx_ns, roll_hour)) continue;
        if (std.meta.activeTag(o.val) != std.meta.activeTag(d.val)) continue;
        if (j > i) newest = false;
        const ord = o.order(d) orelse continue;
        if (ord == .lt or (ord == .eq and j > i)) lowest = false;
        if (ord == .gt or (ord == .eq and j > i)) highest = false;
    }
    return newest or (ordered and (lowest or highest));
}

fn expectRollValue(want: RollDatom, seg: *const reader.MappedSegment, d: fmt.Datom) !void {
    const an = seg.attrName(d.attr_id) orelse return error.TestExpectedEqual;
    try std.testing.expectEqualStrings(roll_attrs[want.attr].ns, an.ns);
    try std.testing.expectEqualStrings(roll_attrs[want.attr].name, an.name);
    try std.testing.expectEqual(want.tx_ns, d.tx_ns);
    try std.testing.expectEqual(want.entity, d.entity);
    try std.testing.expectEqual(want.op, d.op);
    const leaf = if (d.val_kind == .snabb_leaf) seg.arenaSlice(@intCast(d.val_raw), d.val_len).? else undefined;
    switch (want.val) {
        .int => |v| try std.testing.expectEqual(v, if (d.val_kind == .snabb_leaf)
            @as(*const fmt.SnabbLong, @ptrCast(@alignCast(leaf))).v
        else
            fmt.snabbGetFix(d.val_raw)),
        .float => |v| try std.testing.expectEqual(v, if (d.val_kind == .snabb_leaf)
            @as(*const fmt.SnabbDouble, @ptrCast(@alignCast(leaf))).v
        else
            @as(f64, @bitCast(d.val_raw))),
        .nan => try std.testing.expect(std.math.isNan(if (d.val_kind == .snabb_leaf)
            @as(*const fmt.SnabbDouble, @ptrCast(@alignCast(leaf))).v
        else
            @as(f64, @bitCast(d.val_raw)))),
        .boolean => |v| try std.testing.expectEqual(fmt.snabbMakeBool(v), d.val_raw),
        .text => |c| {
            const s: *const fmt.SnabbStr = @ptrCast(@alignCast(leaf));
            var buf: [32]u8 = undefined;
            try std.testing.expectEqualStrings(rollText(&buf, c), s.bytes());
        },
    }
}

fn rollText(buf: *[32]u8, c: u8) []u8 {
    const n = c % 33;
    @memset(buf[0..n], 'a' + c % 26);
    return buf[0..n];
}

fn checkRolledUp(gpa: std.mem.Allocator, dir: []const u8, model: []const RollDatom, now: i64, rolled_before: i64, reach: *RollReach) !void {
    var rd = try reader.StoreReader.open(gpa, dir);
    defer rd.close();
    var next: usize = 0;
    for (rd.sealed.items) |*sg| {
        try std.testing.expectEqual(next + 1, sg.hdr.min_tx_seq);
        const part = model[next..@intCast(sg.hdr.max_tx_seq)];
        next += part.len;
        const present = try gpa.alloc(bool, part.len);
        defer gpa.free(present);
        @memset(present, false);
        for (0..sg.tlog.count()) |di| {
            const d = sg.readDatom(di);
            const i: usize = @intCast(d.tx_seq - sg.hdr.min_tx_seq);
            if (present[i]) return error.DuplicateDatom;
            present[i] = true;
            try expectRollValue(part[i], sg, d);
        }
        var newest: i64 = std.math.minInt(i64);
        for (part) |d| newest = @max(newest, d.tx_ns);
        const warm = newest < now - 48 * roll_hour;
        if (warm) reach.warm_whole += 1 else reach.cold += 1;
        for (part, present, 0..) |d, here, i| {
            const survives = rollSurvives(part, i);
            if (warm) {
                try std.testing.expectEqual(survives, here);
            } else if (survives or d.tx_ns >= rolled_before) {
                try std.testing.expect(here);
            }
            if (!here) reach.dropped += 1;
            if (warm and roll_attrs[d.attr].rolls) {
                if (d.durable) reach.durable_kept += 1;
                if (d.op == .retract) reach.retract_kept += 1;
            }
        }
    }
    try std.testing.expectEqual(model.len, next);

    for (model) |probe| {
        const end = (@divFloor(probe.tx_ns, roll_hour) + 1) * roll_hour - 1;
        var best: ?usize = null;
        for (model, 0..) |d, i| {
            if (d.entity == probe.entity and d.attr == probe.attr and d.tx_ns <= end) best = i;
        }
        const a = roll_attrs[probe.attr];
        const got = rd.latestAttrAsOf(probe.entity, a.ns, a.name, end);
        if (model[best.?].op == .retract) {
            try std.testing.expect(got == null);
        } else {
            try std.testing.expectEqual(best.? + 1, (got orelse return error.TestExpectedEqual).datom.tx_seq);
        }
    }
}

fn runRollupCase(gpa: std.mem.Allocator, seed: u64, reach: *RollReach) !void {
    var prng = std.Random.DefaultPrng.init(seed);
    const rng = prng.random();
    var dbuf: [256]u8 = undefined;
    const dir = try std.fmt.bufPrint(&dbuf, "/tmp/virke-facts-test-rollup-{x}", .{seed ^ @as(u64, @bitCast(@as(i64, @intCast(linux.getpid()))))});
    try ring.ensureDir0700(dir);
    var w = try store.StoreWriter.open(gpa, dir, .{
        .tx_clock = .producer,
        .hot_max_datoms = 64,
        .hot_max_arena = 16 * 1024,
        .hot_max_dict = 16,
        .hot_max_batches = 64,
        .fsync_enabled = false,
    });
    defer {
        const max_id = w.manifest.next_seg_id;
        w.close();
        unlinkStore(dir, max_id);
    }

    const size_menu = [_]usize{ 0, 1, 2, 3, 40, 300 };
    const months = rng.uintLessThan(u8, 4) == 0;
    const n = if (months) 300 else size_menu[rng.uintLessThan(usize, size_menu.len)];
    const gap_menu = [_]i64{ 0, 1, std.time.ns_per_min, 10 * std.time.ns_per_min, roll_hour, 9 * roll_hour };
    const max_gap = if (months) 9 * roll_hour else gap_menu[rng.uintLessThan(usize, gap_menu.len)];
    const spread_menu = [_]i64{ 0, 1, 1000, fmt.SNABB_FIX_MAX };
    const spread = spread_menu[rng.uintLessThan(usize, spread_menu.len)];
    const n_attr = 1 + rng.uintLessThan(usize, roll_attrs.len);
    const n_ent = 1 + rng.uintLessThan(u64, 3);
    const seal_one_in = 1 + rng.uintLessThan(u32, if (months) 8 else 40);
    const compact_one_in = 1 + rng.uintLessThan(u32, if (months) 20 else 60);
    const mixed = rng.uintLessThan(u8, 4) == 0;
    const case_shape = rng.uintLessThan(u8, 4);

    var model: std.ArrayListUnmanaged(RollDatom) = .empty;
    defer model.deinit(gpa);
    const start_hour = @divFloor(@as(i64, 1_700_000_000) * std.time.ns_per_s, roll_hour);
    const start_menu = [_]i64{ 0, -1, 1, rng.intRangeLessThan(i64, 0, 40 * 24 * roll_hour) };
    var now = start_hour * roll_hour + start_menu[rng.uintLessThan(usize, start_menu.len)];
    var rolled_before: i64 = std.math.minInt(i64);
    while (model.items.len < n) {
        if (max_gap > 0) now += rng.intRangeAtMost(i64, 0, max_gap);
        const late = max_gap > 0 and rng.uintLessThan(u8, 8) == 0;
        const durable = rng.uintLessThan(u8, 10) == 0;
        const attr = rng.uintLessThan(usize, n_attr);
        const v = rng.intRangeAtMost(i64, -spread, spread);
        const shape = if (mixed) rng.uintLessThan(u8, 4) else case_shape;
        const d: RollDatom = .{
            .tx_ns = if (late) now - rng.intRangeAtMost(i64, 0, max_gap) else now,
            .entity = 1 + rng.uintLessThan(u64, n_ent),
            .attr = attr,
            .op = switch (rng.uintLessThan(u8, 10)) {
                0 => .retract,
                1 => .keyframe,
                else => .assert,
            },
            .durable = durable,
            .val = switch (shape) {
                0 => .{ .int = v },
                1 => if (rng.uintLessThan(u8, 8) == 0) .nan else .{ .float = @as(f64, @floatFromInt(v)) / 8 },
                2 => .{ .boolean = v > 0 },
                else => .{ .text = @truncate(@as(u64, @bitCast(v))) },
            },
        };
        var it: store.InputDatom = .{
            .tx_ns = d.tx_ns,
            .entity = d.entity,
            .attr_ns = roll_attrs[attr].ns,
            .attr_name = roll_attrs[attr].name,
            .val_kind = .snabb_imm,
            .op = d.op,
        };
        var b8: [8]u8 = undefined;
        var text: [32]u8 = undefined;
        const as_leaf = rng.boolean();
        const nan = std.math.copysign(std.math.nan(f64), if (rng.boolean()) @as(f64, 1) else -1);
        const float: f64 = if (d.val == .float) d.val.float else nan;
        if (d.val == .text or (as_leaf and d.val != .boolean)) it.val_kind = .snabb_leaf;
        switch (d.val) {
            .int => |x| if (as_leaf) {
                std.mem.writeInt(i64, &b8, x, .little);
                it.val_raw = fmt.SNABB_TAG_LONG;
                it.payload = &b8;
            } else {
                it.val_raw = fmt.snabbMakeFix(x);
            },
            .float, .nan => if (as_leaf) {
                std.mem.writeInt(u64, &b8, @bitCast(float), .little);
                it.val_raw = fmt.SNABB_TAG_DOUBLE;
                it.payload = &b8;
            } else {
                it.val_kind = .f64_inline;
                it.val_raw = @bitCast(float);
            },
            .boolean => |x| it.val_raw = fmt.snabbMakeBool(x),
            .text => |c| {
                it.val_raw = fmt.SNABB_TAG_STRING;
                it.payload = rollText(&text, c);
            },
        }
        _ = try w.appendBatch(&.{it}, durable);
        try model.append(gpa, d);
        if (rng.uintLessThan(u32, seal_one_in) == 0) try w.sealCurrentHot();
        if (rng.uintLessThan(u32, compact_one_in) == 0) {
            _ = try w.compactFinishedDays(now);
            rolled_before = @max(rolled_before, now - 48 * roll_hour);
        }
    }
    try w.sealCurrentHot();
    const age_menu = [_]i64{ 0, 48 * roll_hour, 48 * roll_hour + 1, 60 * 24 * roll_hour };
    now += if (months) 60 * 24 * roll_hour else age_menu[rng.uintLessThan(usize, age_menu.len)];
    var rolled_segs: usize = 0;
    for (w.manifest.segments[0..w.manifest.seg_count]) |sg| {
        if (sg.max_tx_ns < rolled_before) rolled_segs += 1;
    }
    const freed = try w.compactFinishedDays(now);
    if (freed > 0 and rolled_segs >= 2) reach.merged_after_roll += 1;
    rolled_before = @max(rolled_before, now - 48 * roll_hour);
    try checkRolledUp(gpa, dir, model.items, now, rolled_before, reach);

    const settled = w.manifest.next_seg_id;
    try std.testing.expectEqual(@as(usize, 0), try w.compactFinishedDays(now));
    try std.testing.expectEqual(settled, w.manifest.next_seg_id);

    if (model.items.len == 0) return;
    var before = try reader.StoreReader.open(gpa, dir);
    defer before.close();
    const gone = model.items[rng.uintLessThan(usize, model.items.len)].entity;
    if (rolled_before > model.items[model.items.len - 1].tx_ns) reach.forgot_from_warm += 1;
    _ = try w.forgetEntity(gone);
    var after = try reader.StoreReader.open(gpa, dir);
    defer after.close();
    var want: std.ArrayListUnmanaged(u64) = .empty;
    defer want.deinit(gpa);
    var got: std.ArrayListUnmanaged(u64) = .empty;
    defer got.deinit(gpa);
    for (before.sealed.items) |*sg| for (0..sg.tlog.count()) |i| {
        const d = sg.readDatom(i);
        if (d.entity != gone) try want.append(gpa, d.tx_seq);
    };
    for (after.sealed.items) |*sg| for (0..sg.tlog.count()) |i| {
        const d = sg.readDatom(i);
        try got.append(gpa, d.tx_seq);
        try expectRollValue(model.items[@intCast(d.tx_seq - 1)], sg, d);
    };
    try std.testing.expectEqualSlices(u64, want.items, got.items);
}

test "property: a warm roll-up keeps each hour's lowest, highest and newest sample and every other fact" {
    const gpa = std.testing.allocator;
    var reach = RollReach{};
    if (rollup_replay_seed) |seed| return runRollupCase(gpa, seed, &reach);
    var rnd: [8]u8 = undefined;
    _ = linux.getrandom(&rnd, rnd.len, 0);
    const base = std.mem.readInt(u64, &rnd, .little);
    for (0..rollup_cases) |i| {
        const seed = base +% i;
        runRollupCase(gpa, seed, &reach) catch |e| {
            std.debug.print("roll-up property failed: set rollup_replay_seed = 0x{x}\n", .{seed});
            return e;
        };
    }
    inline for (@typeInfo(RollReach).@"struct".field_names) |name| {
        if (@field(reach, name) == 0) {
            std.debug.print("never reached: {s} (base seed 0x{x})\n", .{ name, base });
            return error.ReachMissed;
        }
    }
}

test "clientStatus reads old short and new full status replies" {
    var dbuf: [256]u8 = undefined;
    const dir = try makeTempDir(&dbuf, "status-compat");
    defer cleanupDir(dir);
    var sbuf: [300]u8 = undefined;
    const sock = try std.fmt.bufPrint(&sbuf, "{s}/factd.sock", .{dir});
    var szbuf: [300]u8 = undefined;
    const sockz = try std.fmt.bufPrintSentinel(&szbuf, "{s}", .{sock}, 0);
    defer _ = linux.unlink(sockz);

    const full = wire.WireStatusReply{
        .magic = wire.WIRE_MAGIC,
        .status = 0,
        .manifest_gen = 7,
        .sealed_count = 3,
        .hot_datoms = 11,
        .total_tx_seq = 42,
        .rejected_privacy = 5,
        .recovered_dropped_batches = 2,
        .failed_ring_batches = 9,
    };
    const old_len = @offsetOf(wire.WireStatusReply, "failed_ring_batches");

    const lfd: i32 = @intCast(linux.socket(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.CLOEXEC, 0));
    defer _ = linux.close(lfd);
    const addr = try wire.makeUnixAddr(sock);
    try std.testing.expectEqual(@as(usize, 0), linux.bind(lfd, @ptrCast(&addr), @sizeOf(@TypeOf(addr))));
    try std.testing.expectEqual(@as(usize, 0), linux.listen(lfd, 4));

    const Server = struct {
        fn run(fd: i32, reply: []const u8) void {
            const cfd: i32 = @intCast(linux.accept(fd, null, null));
            defer _ = linux.close(cfd);
            var hdr: [@sizeOf(wire.WireHeader)]u8 = undefined;
            wire.readExactSock(cfd, &hdr) catch return;
            wire.writeAllSock(cfd, reply) catch {};
        }
    };

    var n: usize = 0;
    while (n <= @sizeOf(wire.WireStatusReply)) : (n += 1) {
        const t = try std.Thread.spawn(.{}, Server.run, .{ lfd, std.mem.asBytes(&full)[0..n] });
        const got = wire.clientStatus(sock);
        t.join();
        if (n < old_len) {
            try std.testing.expectError(error.IoFailed, got);
            continue;
        }
        const rep = try got;
        try std.testing.expectEqualSlices(u8, std.mem.asBytes(&full)[0..old_len], std.mem.asBytes(&rep)[0..old_len]);
        if (n == old_len) try std.testing.expectEqual(@as(u64, 0), rep.failed_ring_batches);
        if (n == @sizeOf(wire.WireStatusReply)) try std.testing.expectEqual(full, rep);
    }
}

test "SegmentHeader ABI binary compatibility: legacy v1, T709 shifted, zero src_off guard, and V2" {
    const gpa = std.testing.allocator;
    var dbuf: [256]u8 = undefined;
    const dir = try makeTempDir(&dbuf, "hdr-abi");
    defer cleanupDir(dir);

    const cfg = store.StoreConfig{
        .hot_max_datoms = 64,
        .hot_max_arena = 16 * 1024,
        .hot_max_dict = 32,
        .hot_max_batches = 32,
        .fsync_enabled = false,
        // The shifted headers below are older than v2.
        .seal_version = fmt.FORMAT_VERSION,
    };

    const ent = fmt.entityId("abi", "compat-entity");
    const prod_ns: i64 = 123_456_789_012;
    {
        var w = try store.StoreWriter.open(gpa, dir, cfg);
        defer w.close();
        _ = try w.appendBatch(&.{
            .{
                .tx_ns = prod_ns,
                .entity = ent,
                .attr_ns = "abi",
                .attr_name = "metric",
                .val_kind = .snabb_imm,
                .val_raw = fmt.snabbMakeFix(777),
                .flags = fmt.FLAG_REDACTION_EXEMPT,
            },
        }, true);
        const hhdr = w.hot_hdr.?;
        try std.testing.expect((hhdr.flags & fmt.SEG_FLAG_PRODUCER_NS_V2) != 0);
        try std.testing.expect((hhdr.flags & fmt.SEG_FLAG_PRODUCER_NS) == 0);
        try std.testing.expect(hhdr.src_off >= fmt.PAGE_SIZE);
        try w.sealCurrentHot();
    }

    var spbuf: [512]u8 = undefined;
    const seg_path = try store.formatSegPath(&spbuf, dir, 1, "sealed");

    var orig_hdr: fmt.SegmentHeader = undefined;
    {
        var rd = try reader.StoreReader.open(gpa, dir);
        defer rd.close();
        rd.verify_crc_on_open = true;
        try std.testing.expectEqual(@as(usize, 1), rd.sealed.items.len);
        const s = &rd.sealed.items[0];
        orig_hdr = s.hdr.*;
        try std.testing.expect((s.hdr.flags & fmt.SEG_FLAG_PRODUCER_NS_V2) != 0);
        try std.testing.expect((s.hdr.flags & fmt.SEG_FLAG_PRODUCER_NS) == 0);
        try std.testing.expect(s.hdr.src_off >= fmt.PAGE_SIZE);
        try std.testing.expect(!fmt.isLegacyShiftedHeader(s.hdr));
        try std.testing.expectEqual(prod_ns, s.producerNs(0));
        try std.testing.expectEqual(@as(i64, 777), rd.latestAttrAsOf(ent, "abi", "metric", std.math.maxInt(i64)).?.intVal().?);
    }

    const writeHeader = struct {
        fn run(path: []const u8, raw_hdr: *[fmt.PAGE_SIZE]u8) !void {
            @memset(raw_hdr[172..176], 0);
            const crc = fmt.crc32c(raw_hdr);
            std.mem.writeInt(u32, raw_hdr[172..176], crc, .little);
            const fd = try sys.open(path, .{ .ACCMODE = .RDWR, .CLOEXEC = true }, 0);
            defer sys.close(fd);
            var done: usize = 0;
            while (done < raw_hdr.len) {
                const rc = linux.pwrite(fd, raw_hdr[done..].ptr, raw_hdr.len - done, @intCast(done));
                try std.testing.expectEqual(linux.E.SUCCESS, linux.errno(rc));
                done += rc;
            }
        }
    }.run;

    {
        var raw: [fmt.PAGE_SIZE]u8 align(fmt.PAGE_SIZE) = std.mem.asBytes(&orig_hdr).*;
        const h: *fmt.SegmentHeader = @ptrCast(&raw);
        h.flags = fmt.SEG_FLAG_TLOG_TIME_SORTED;
        h.src_off = 0;
        try writeHeader(seg_path, &raw);

        var rd = try reader.StoreReader.open(gpa, dir);
        defer rd.close();
        rd.verify_crc_on_open = true;
        const s = &rd.sealed.items[0];
        try std.testing.expectEqual(orig_hdr.seg_id, s.hdr.seg_id);
        try std.testing.expectEqual(orig_hdr.datom_count, s.hdr.datom_count);
        try std.testing.expectEqual(@as(u64, 0), s.hdr.src_off);
        try std.testing.expectEqual(@as(i64, 0), s.producerNs(0));
        try std.testing.expect(store.sealedSrc(s.hdr, s.base, s.len) == null);
        try std.testing.expectEqual(@as(i64, 777), rd.latestAttrAsOf(ent, "abi", "metric", std.math.maxInt(i64)).?.intVal().?);
        try std.testing.expect(s.zoneForAttr(0) != null);
    }

    {
        var raw: [fmt.PAGE_SIZE]u8 align(fmt.PAGE_SIZE) = std.mem.asBytes(&orig_hdr).*;
        const legacy_flags: u32 = (orig_hdr.flags & ~fmt.SEG_FLAG_PRODUCER_NS_V2) | fmt.SEG_FLAG_PRODUCER_NS;
        std.mem.writeInt(u32, raw[180..184], legacy_flags, .little);
        @memset(raw[184..], 0);
        std.mem.writeInt(u64, raw[184..192], orig_hdr.src_off, .little);
        @memcpy(raw[192 .. 192 + fmt.BLOOM_BYTES], &orig_hdr.bloom);
        const zones_bytes = std.mem.asBytes(&orig_hdr.zones);
        @memcpy(raw[192 + fmt.BLOOM_BYTES .. 192 + fmt.BLOOM_BYTES + zones_bytes.len], zones_bytes);
        try writeHeader(seg_path, &raw);

        var rd = try reader.StoreReader.open(gpa, dir);
        defer rd.close();
        rd.verify_crc_on_open = true;
        const s = &rd.sealed.items[0];
        try std.testing.expect(fmt.isLegacyShiftedHeader(s.hdr));
        try std.testing.expectEqual(prod_ns, s.producerNs(0));
        try std.testing.expectEqual(prod_ns, store.sealedSrc(s.hdr, s.base, s.len).?[0]);
        try std.testing.expectEqual(@as(i64, 777), rd.latestAttrAsOf(ent, "abi", "metric", std.math.maxInt(i64)).?.intVal().?);
        const z = s.zoneForAttr(0).?;
        try std.testing.expectEqual(fmt.valKeySigned(777), z.min_val_key);
        try std.testing.expectEqual(fmt.valKeySigned(777), z.max_val_key);
    }

    {
        var raw: [fmt.PAGE_SIZE]u8 align(fmt.PAGE_SIZE) = std.mem.asBytes(&orig_hdr).*;
        const h: *fmt.SegmentHeader = @ptrCast(&raw);
        h.flags = fmt.SEG_FLAG_PRODUCER_NS_V2 | fmt.SEG_FLAG_TLOG_TIME_SORTED;
        h.src_off = 0;
        try writeHeader(seg_path, &raw);

        var rd = try reader.StoreReader.open(gpa, dir);
        defer rd.close();
        rd.verify_crc_on_open = true;
        const s = &rd.sealed.items[0];
        const magic_i64: i64 = @bitCast(std.mem.readInt(u64, &fmt.SEG_MAGIC, .little));
        try std.testing.expect(s.producerNs(0) != magic_i64);
        try std.testing.expectEqual(@as(i64, 0), s.producerNs(0));
        try std.testing.expect(store.sealedSrc(s.hdr, s.base, s.len) == null);
    }

    {
        var hdir_buf: [256]u8 = undefined;
        const hdir = try makeTempDir(&hdir_buf, "hot-zero-src");
        defer cleanupDir(hdir);
        {
            var w = try store.StoreWriter.open(gpa, hdir, cfg);
            defer w.close();
            w.hot_hdr.?.src_off = 0;
            _ = try w.appendBatch(&.{
                .{
                    .tx_ns = prod_ns,
                    .entity = ent,
                    .attr_ns = "abi",
                    .attr_name = "metric",
                    .val_kind = .snabb_imm,
                    .val_raw = fmt.snabbMakeFix(888),
                    .flags = fmt.FLAG_REDACTION_EXEMPT,
                },
            }, true);
            try std.testing.expectEqualSlices(u8, &fmt.SEG_MAGIC, &w.hot_hdr.?.magic);
        }
        var w2 = try store.StoreWriter.open(gpa, hdir, cfg);
        defer w2.close();
        try std.testing.expectEqual(@as(u64, 1), w2.hot_hdr.?.datom_count);
        try std.testing.expectEqual(@as(u64, 0), w2.recovered_dropped_batches);
        try std.testing.expectEqualSlices(u8, &fmt.SEG_MAGIC, &w2.hot_hdr.?.magic);

        var rd = try reader.StoreReader.open(gpa, hdir);
        defer rd.close();
        try std.testing.expectEqual(@as(i64, 0), rd.hot.?.producerNs(0));
        try std.testing.expectEqual(@as(i64, 888), rd.latestAttrAsOf(ent, "abi", "metric", std.math.maxInt(i64)).?.intVal().?);
    }
}

test "ManifestSlot.last_server_tx_ns persists across restarts and falls back cleanly on legacy manifests" {
    const gpa = std.testing.allocator;
    var dbuf: [256]u8 = undefined;
    const dir = try makeTempDir(&dbuf, "srv-clk");
    defer cleanupDir(dir);

    const cfg = store.StoreConfig{
        .hot_max_datoms = 64,
        .hot_max_arena = 16 * 1024,
        .hot_max_dict = 32,
        .hot_max_batches = 32,
        .fsync_enabled = false,
    };

    var sealed_tx: i64 = 0;
    {
        var w = try store.StoreWriter.open(gpa, dir, cfg);
        defer w.close();
        _ = try w.appendBatch(&.{.{
            .tx_ns = 0,
            .entity = fmt.entityId("clk", "1"),
            .attr_ns = "clk",
            .attr_name = "v",
            .val_kind = .snabb_imm,
            .val_raw = fmt.snabbMakeFix(1),
            .flags = fmt.FLAG_REDACTION_EXEMPT,
        }}, true);
        try w.sealCurrentHot();
        sealed_tx = w.manifest.last_server_tx_ns;
        try std.testing.expect(sealed_tx > 0);
        try std.testing.expectEqual(sealed_tx, w.last_tx_ns);
    }

    {
        var w = try store.StoreWriter.open(gpa, dir, cfg);
        defer w.close();
        try std.testing.expectEqual(sealed_tx, w.last_tx_ns);
        try std.testing.expectEqual(sealed_tx, w.manifest.last_server_tx_ns);
    }

    {
        var mpath_buf: [512]u8 = undefined;
        const mpath = try store.formatManifestPath(&mpath_buf, dir);
        var loaded = (try store.loadManifestSlot(dir)).?;
        loaded.slot.last_server_tx_ns = 0;
        loaded.slot.crc32 = fmt.manifestSlotCrc(&loaded.slot);
        const fd = try sys.open(mpath, .{ .ACCMODE = .RDWR, .CLOEXEC = true }, 0);
        defer sys.close(fd);
        const off: i64 = @intCast(@as(usize, loaded.active_idx) * fmt.PAGE_SIZE);
        const bytes = std.mem.asBytes(&loaded.slot);
        try std.testing.expectEqual(bytes.len, linux.pwrite(fd, bytes.ptr, bytes.len, off));

        var w = try store.StoreWriter.open(gpa, dir, cfg);
        defer w.close();
        try std.testing.expectEqual(sealed_tx, w.last_tx_ns);
        try std.testing.expectEqual(sealed_tx, w.manifest.last_server_tx_ns);
    }

    {
        var hbuf: [512]u8 = undefined;
        const loaded = (try store.loadManifestSlot(dir)).?;
        const hpath = try store.formatSegPath(&hbuf, dir, loaded.slot.hot_seg_id, "hot");
        {
            const fd = try sys.open(hpath, .{ .ACCMODE = .RDWR, .CREAT = true, .TRUNC = true, .CLOEXEC = true }, 0o600);
            defer sys.close(fd);
            try sys.ftruncate(fd, 64);
        }
        {
            var w = try store.StoreWriter.open(gpa, dir, cfg);
            defer w.close();
            try std.testing.expect(w.hot_hdr != null);
            try std.testing.expectEqualSlices(u8, &fmt.SEG_MAGIC, &w.hot_hdr.?.magic);
        }
        {
            const fd = try sys.open(hpath, .{ .ACCMODE = .RDWR, .CLOEXEC = true }, 0);
            defer sys.close(fd);
            const bad = "BADMAGIC".*;
            try std.testing.expectEqual(bad.len, linux.pwrite(fd, &bad, bad.len, 0));
        }
        {
            var w = try store.StoreWriter.open(gpa, dir, cfg);
            defer w.close();
            try std.testing.expect(w.hot_hdr != null);
            try std.testing.expectEqualSlices(u8, &fmt.SEG_MAGIC, &w.hot_hdr.?.magic);
        }
    }
}

test "compact upgrades legacy v1 sealed segments (including already-rolled-up) to v2 columnar with identical reads" {
    const gpa = std.testing.allocator;
    var dbuf: [256]u8 = undefined;
    const dir = try makeTempDir(&dbuf, "compact-v1-v2");
    defer cleanupDir(dir);

    const e1 = fmt.entityId("obs/host", "local");
    var now_ns: i64 = 0;

    // Seed two v1 sealed segments and roll them up while still on v1.
    {
        var w = try store.StoreWriter.open(gpa, dir, .{ .seal_version = fmt.FORMAT_VERSION });
        defer w.close();
        _ = try w.appendBatch(&.{
            .{ .tx_ns = 0, .entity = e1, .attr_ns = "obs", .attr_name = "cpu-pct", .val_kind = .f64_inline, .val_raw = @bitCast(@as(f64, 12.5)), .op = .assert, .producer = 1 },
        }, true);
        try w.sealCurrentHot();
        _ = try w.appendBatch(&.{
            .{ .tx_ns = 0, .entity = e1, .attr_ns = "obs", .attr_name = "cpu-pct", .val_kind = .f64_inline, .val_raw = @bitCast(@as(f64, 24.0)), .op = .assert, .producer = 1 },
        }, true);
        try w.sealCurrentHot();
        now_ns = w.last_tx_ns + 4 * 86400 * std.time.ns_per_s;
        _ = try w.compactFinishedDays(now_ns);
    }

    // Snapshot pre-compaction datoms via StoreReader (compactFinishedDays merged the
    // two same-day v1 segments into 1 warm rolled-up v1 segment).
    var want_seqs: std.ArrayListUnmanaged(u64) = .empty;
    defer want_seqs.deinit(gpa);
    {
        var rd = try reader.StoreReader.open(gpa, dir);
        defer rd.close();
        for (rd.sealed.items) |*sg| for (0..sg.tlog.count()) |i| {
            try want_seqs.append(gpa, sg.readDatom(i).tx_seq);
        };
        try std.testing.expectEqual(@as(usize, 2), want_seqs.items.len);
    }

    // Reopen with default v2 seal_version and compact: the rolled-up v1 segment upgrades to v2.
    {
        var w = try store.StoreWriter.open(gpa, dir, .{ .seal_version = fmt.FORMAT_VERSION_V2 });
        defer w.close();
        const st = try w.compact(now_ns);
        try std.testing.expectEqual(@as(usize, 1), st.upgraded);
        try std.testing.expectEqual(@as(usize, 0), try w.compactV1Segments(now_ns, 0));

        // Verify every sealed segment file on disk now carries FORMAT_VERSION_V2 and preserves ROLLED_UP.
        for (w.manifest.segments[0..w.manifest.seg_count]) |seg| {
            var pbuf: [512]u8 = undefined;
            const path = try store.formatSegPath(&pbuf, dir, seg.seg_id, "sealed");
            const fd = try sys.open(path, .{ .ACCMODE = .RDONLY, .CLOEXEC = true }, 0);
            defer sys.close(fd);
            var hdr: fmt.SegmentHeader = undefined;
            try std.testing.expectEqual(@sizeOf(fmt.SegmentHeader), try sys.pread(fd, std.mem.asBytes(&hdr), 0));
            try std.testing.expectEqual(fmt.FORMAT_VERSION_V2, hdr.version);
            try std.testing.expect((hdr.flags & fmt.SEG_FLAG_ROLLED_UP) != 0);
        }
    }

    // Verify reads remain bit-identical after v1 -> v2 upgrade.
    {
        var rd = try reader.StoreReader.open(gpa, dir);
        defer rd.close();
        var got_seqs: std.ArrayListUnmanaged(u64) = .empty;
        defer got_seqs.deinit(gpa);
        var vals: std.ArrayListUnmanaged(f64) = .empty;
        defer vals.deinit(gpa);
        for (rd.sealed.items) |*sg| for (0..sg.tlog.count()) |i| {
            const d = sg.readDatom(i);
            try got_seqs.append(gpa, d.tx_seq);
            try vals.append(gpa, @as(f64, @bitCast(d.val_raw)));
        };
        try std.testing.expectEqualSlices(u64, want_seqs.items, got_seqs.items);
        try std.testing.expectEqual(@as(f64, 12.5), vals.items[0]);
        try std.testing.expectEqual(@as(f64, 24.0), vals.items[1]);
    }
}

test "scanSinceSeq and SegAttrFilter differential model PBT across seals, forgets, dict growth, and overflow" {
    const gpa = std.testing.allocator;
    const seed = pbtSeed();

    var prng = std.Random.DefaultPrng.init(seed);
    const rng = prng.random();

    const Reach = struct {
        hot_incremental: usize = 0,
        dict_refresh: usize = 0,
        sealed_spillover: usize = 0,
        producer_clock_sealed: usize = 0,
        forget_entity: usize = 0,
        early_stop_resume: usize = 0,
        overflow_attr_id: usize = 0,
        overflow_saturated: usize = 0,
        zero_match_skip: usize = 0,
        tombstone_skipped: usize = 0,
    };
    var reach: Reach = .{};
    errdefer std.debug.print("scanSinceSeq PBT seed: VIRKE_PBT_SEED={d} reach={}\n", .{ seed, reach });

    // Build a deterministic 320-attribute vocabulary so trials can cross the 256-bit mask and 32-slot overflow boundaries.
    var attr_names_buf: [320][12]u8 = undefined;
    var attr_specs: [320]reader.AttrSpec = undefined;
    for (0..320) |idx| {
        const name = std.fmt.bufPrint(&attr_names_buf[idx], "a{d:0>3}", .{idx}) catch unreachable;
        attr_specs[idx] = .{ .ns = "pbt", .name = name };
    }

    const SeqModelDatom = struct {
        tx_seq: u64,
        entity: u64,
        attr_idx: u16,
        val: i64,
        op: fmt.OpKind,
        forgotten: bool = false,
    };

    const Stratum = enum {
        swarm,
        high_dict_overflow,
        high_dict_saturated,
        producer_clock,
        zero_match_then_grow,
        forget_and_tombstone,
    };

    const trials: usize = 24;
    for (0..trials) |trial| {
        // First 6 trials guarantee every risky state stratum executes; remaining 18 sample swarm policies freely.
        const stratum: Stratum = switch (trial) {
            0 => .high_dict_overflow,
            1 => .high_dict_saturated,
            2 => .producer_clock,
            3 => .zero_match_then_grow,
            4 => .forget_and_tombstone,
            else => .swarm,
        };

        var dbuf: [256]u8 = undefined;
        const dir = try makeTempDir(&dbuf, "seq-pbt");
        var max_seg_id: u64 = 32;
        defer {
            var pbuf: [512]u8 = undefined;
            if (std.fmt.bufPrintSentinel(&pbuf, "{s}/manifest.bin", .{dir}, 0)) |p| _ = linux.unlink(p) else |_| {}
            var id: u64 = 1;
            while (id <= max_seg_id) : (id += 1) {
                if (std.fmt.bufPrintSentinel(&pbuf, "{s}/seg-{d:0>6}.hot", .{ dir, id }, 0)) |p| _ = linux.unlink(p) else |_| {}
                if (std.fmt.bufPrintSentinel(&pbuf, "{s}/seg-{d:0>6}.sealed", .{ dir, id }, 0)) |p| _ = linux.unlink(p) else |_| {}
                if (std.fmt.bufPrintSentinel(&pbuf, "{s}/seg-{d:0>6}.sealed.tmp", .{ dir, id }, 0)) |p| _ = linux.unlink(p) else |_| {}
            }
            if (std.fmt.bufPrintSentinel(&pbuf, "{s}", .{dir}, 0)) |p| _ = linux.rmdir(p) else |_| {}
        }

        const use_producer_clock = (stratum == .producer_clock) or (stratum == .swarm and rng.uintLessThan(u8, 4) == 0);
        const need_high_dict = (stratum == .high_dict_overflow or stratum == .high_dict_saturated);

        var w = try store.StoreWriter.open(gpa, dir, .{
            .hot_max_datoms = if (need_high_dict) 2048 else 64,
            .hot_max_arena = 128 * 1024,
            .hot_max_dict = if (need_high_dict) 512 else 64,
            .hot_max_batches = if (need_high_dict) 512 else 32,
            .fsync_enabled = false,
            .tx_clock = if (use_producer_clock) .producer else .server,
        });
        defer w.close();

        var rd = try reader.StoreReader.open(gpa, dir);
        defer rd.close();

        var model: std.ArrayListUnmanaged(SeqModelDatom) = .empty;
        defer model.deinit(gpa);

        const entities = [_]u64{
            fmt.entityId("pbt/e", "0"),
            fmt.entityId("pbt/e", "1"),
            fmt.entityId("pbt/e", "2"),
            fmt.entityId("pbt/e", "3"),
            fmt.entityId("pbt/e", "4"),
            fmt.entityId("pbt/e", "5"),
        };

        var wanted_buf: [64]reader.AttrSpec = undefined;
        var wanted_bits: [320]bool = @splat(false);
        var wanted_slice: ?[]const reader.AttrSpec = null;

        switch (stratum) {
            .high_dict_overflow => {
                // Seed 265 distinct attributes before attaching the cursor so watched attrs land past the 256-bit mask.
                var seed_batch: [265]store.InputDatom = undefined;
                for (0..265) |k| {
                    seed_batch[k] = .{
                        .tx_ns = @intCast(1_000_000 + k),
                        .entity = entities[k % entities.len],
                        .attr_ns = attr_specs[k].ns,
                        .attr_name = attr_specs[k].name,
                        .val_kind = .snabb_imm,
                        .val_raw = fmt.snabbMakeFix(@intCast(k)),
                        .op = .assert,
                        .producer = 1,
                    };
                }
                _ = try w.appendBatch(&seed_batch, false);
                try rd.refresh();
                for (0..4) |j| {
                    const idx: usize = 256 + j * 2;
                    wanted_buf[j] = attr_specs[idx];
                    wanted_bits[idx] = true;
                }
                wanted_slice = wanted_buf[0..4];
            },
            .high_dict_saturated => {
                // Seed 310 attributes and watch 40 with attr_id >= 256 to overflow the 32-slot array into exact-name fallback.
                var seed_batch: [310]store.InputDatom = undefined;
                for (0..310) |k| {
                    seed_batch[k] = .{
                        .tx_ns = @intCast(1_000_000 + k),
                        .entity = entities[k % entities.len],
                        .attr_ns = attr_specs[k].ns,
                        .attr_name = attr_specs[k].name,
                        .val_kind = .snabb_imm,
                        .val_raw = fmt.snabbMakeFix(@intCast(k)),
                        .op = .assert,
                        .producer = 1,
                    };
                }
                _ = try w.appendBatch(&seed_batch, false);
                try rd.refresh();
                for (0..40) |j| {
                    const idx: usize = 256 + j;
                    wanted_buf[j] = attr_specs[idx];
                    wanted_bits[idx] = true;
                }
                wanted_slice = wanted_buf[0..40];
            },
            .zero_match_then_grow => {
                wanted_buf[0] = attr_specs[12];
                wanted_bits[12] = true;
                wanted_slice = wanted_buf[0..1];
            },
            .producer_clock, .forget_and_tombstone => {
                wanted_buf[0] = attr_specs[1];
                wanted_buf[1] = attr_specs[3];
                wanted_bits[1] = true;
                wanted_bits[3] = true;
                wanted_slice = wanted_buf[0..2];
            },
            .swarm => {
                const mode = rng.uintLessThan(u8, 4);
                if (mode == 0) {
                    wanted_slice = null;
                } else if (mode == 1) {
                    wanted_slice = wanted_buf[0..0];
                } else if (mode == 2) {
                    const idx = rng.uintLessThan(usize, 12);
                    wanted_buf[0] = attr_specs[idx];
                    wanted_bits[idx] = true;
                    wanted_slice = wanted_buf[0..1];
                } else {
                    const count = 2 + rng.uintLessThan(usize, 5);
                    var n_w: usize = 0;
                    for (0..count) |_| {
                        const idx = rng.uintLessThan(usize, 16);
                        if (!wanted_bits[idx]) {
                            wanted_bits[idx] = true;
                            wanted_buf[n_w] = attr_specs[idx];
                            n_w += 1;
                        }
                    }
                    wanted_slice = wanted_buf[0..n_w];
                }
                // Half of swarm trials start from non-empty history so initAtTip is exercised across sealed and hot tips.
                if (rng.boolean()) {
                    const pre_n = 1 + rng.uintLessThan(usize, 8);
                    for (0..pre_n) |k| {
                        const aidx = rng.uintLessThan(usize, 10);
                        _ = try w.appendBatch(&.{.{
                            .tx_ns = @intCast(500_000 + k * 10),
                            .entity = entities[rng.uintLessThan(usize, entities.len)],
                            .attr_ns = attr_specs[aidx].ns,
                            .attr_name = attr_specs[aidx].name,
                            .val_kind = .snabb_imm,
                            .val_raw = fmt.snabbMakeFix(@intCast(k)),
                            .op = .assert,
                            .producer = 1,
                        }}, false);
                    }
                    if (rng.boolean()) try w.sealCurrentHot();
                    try rd.refresh();
                }
            },
        }

        var cursor = reader.SeqCursor.initAtTip(&rd);
        var model_cursor_seq: u64 = cursor.last_tx_seq;
        var next_val: i64 = 1;
        var base_ns: i64 = 10_000_000;

        // Per-trial swarm action weights keep state trajectories diverse instead of averaging out.
        const w_append: u32 = 3 + rng.uintLessThan(u32, 8);
        const w_seal: u32 = 1 + rng.uintLessThan(u32, 4);
        const w_forget: u32 = if (stratum == .forget_and_tombstone) 4 else rng.uintLessThan(u32, 3);
        const w_tomb: u32 = if (stratum == .forget_and_tombstone) 4 else rng.uintLessThan(u32, 3);
        const total_w = w_append + w_seal + w_forget + w_tomb;

        const steps: usize = switch (stratum) {
            .swarm => 8 + rng.uintLessThan(usize, 28),
            else => 14,
        };

        for (0..steps) |step| {
            // Deterministic phase progression in targeted strata guarantees the precondition executes before scanning.
            const action: u8 = blk: {
                if (stratum == .high_dict_overflow or stratum == .high_dict_saturated) {
                    if (step < 4) break :blk 0;
                }
                if (stratum == .zero_match_then_grow) {
                    if (step < 4) break :blk 0;
                    if (step == 4) break :blk 4;
                }
                if (stratum == .producer_clock) {
                    if (step == 3 or step == 4) break :blk 0;
                    if (step == 5) break :blk 1;
                }
                if (stratum == .forget_and_tombstone) {
                    if (step == 0) break :blk 0;
                    if (step == 3) break :blk 3;
                    if (step == 6) break :blk 1;
                    if (step == 7) break :blk 2;
                }
                const draw = rng.uintLessThan(u32, total_w);
                if (draw < w_append) break :blk 0;
                if (draw < w_append + w_seal) break :blk 1;
                if (draw < w_append + w_seal + w_forget) break :blk 2;
                break :blk 3;
            };

            switch (action) {
                0, 4 => {
                    const batch_len: usize = if (stratum == .zero_match_then_grow and action == 4)
                        2
                    else
                        1 + rng.uintLessThan(usize, 10);
                    var batch_buf: [12]store.InputDatom = undefined;
                    var batch_aidx: [12]u16 = undefined;
                    for (0..batch_len) |bi| {
                        const aidx: u16 = switch (stratum) {
                            .high_dict_overflow => if (bi == 0) 256 else if (rng.boolean()) @intCast(256 + rng.uintLessThan(usize, 10)) else @intCast(rng.uintLessThan(usize, 256)),
                            .high_dict_saturated => if (bi == 0) 295 else if (rng.boolean()) @intCast(256 + rng.uintLessThan(usize, 54)) else @intCast(rng.uintLessThan(usize, 256)),
                            .zero_match_then_grow => if (action == 4) 12 else @intCast(rng.uintLessThan(usize, 8)),
                            .producer_clock => if (step == 3 or step == 4) (if (bi == 0) 1 else if (bi == 1) 3 else @intCast(rng.uintLessThan(usize, 8))) else @intCast(rng.uintLessThan(usize, 16)),
                            .forget_and_tombstone => if (step == 0 and bi == 0) 1 else @intCast(rng.uintLessThan(usize, 16)),
                            else => @intCast(rng.uintLessThan(usize, 16)),
                        };
                        const op: fmt.OpKind = switch (rng.uintLessThan(u8, 6)) {
                            0 => .retract,
                            1 => .keyframe,
                            else => .assert,
                        };
                        const ts: i64 = if (use_producer_clock)
                            // Reversed producer timestamps force sealed T-log sorting to diverge from tx_seq order.
                            base_ns - @as(i64, @intCast(rng.uintLessThan(usize, 5000)))
                        else
                            base_ns;
                        base_ns += 1000;
                        const ent = entities[rng.uintLessThan(usize, entities.len)];
                        const val = next_val;
                        next_val += 1;
                        batch_aidx[bi] = aidx;
                        batch_buf[bi] = .{
                            .tx_ns = ts,
                            .entity = ent,
                            .attr_ns = attr_specs[aidx].ns,
                            .attr_name = attr_specs[aidx].name,
                            .val_kind = .snabb_imm,
                            .val_raw = fmt.snabbMakeFix(val),
                            .op = op,
                            .producer = 1,
                        };
                    }
                    const high_seq = w.appendBatch(batch_buf[0..batch_len], false) catch |e| switch (e) {
                        error.SegmentFull, error.DictFull => blk2: {
                            try w.sealCurrentHot();
                            break :blk2 try w.appendBatch(batch_buf[0..batch_len], false);
                        },
                        else => return e,
                    };
                    const first_seq = high_seq - @as(u64, @intCast(batch_len)) + 1;
                    for (0..batch_len) |bi| {
                        try model.append(gpa, .{
                            .tx_seq = first_seq + bi,
                            .entity = batch_buf[bi].entity,
                            .attr_idx = batch_aidx[bi],
                            .val = fmt.snabbGetFix(batch_buf[bi].val_raw),
                            .op = batch_buf[bi].op,
                        });
                    }
                },
                1 => {
                    try w.sealCurrentHot();
                },
                2 => {
                    const ent = entities[rng.uintLessThan(usize, entities.len)];
                    _ = try w.forgetEntity(ent);
                    for (model.items) |*md| {
                        if (md.entity == ent) md.forgotten = true;
                    }
                    reach.forget_entity += 1;
                },
                3 => {
                    const ent = entities[rng.uintLessThan(usize, entities.len)];
                    base_ns += 1000;
                    _ = w.appendBatch(&.{.{
                        .tx_ns = base_ns,
                        .entity = ent,
                        .attr_ns = "facts",
                        .attr_name = "tombstone",
                        .val_kind = .snabb_imm,
                        .val_raw = fmt.SNABB_TRUE,
                        .op = .tombstone,
                        .producer = 1,
                        .flags = fmt.FLAG_REDACTION_EXEMPT,
                    }}, false) catch |e| switch (e) {
                        error.SegmentFull, error.DictFull => blk2: {
                            try w.sealCurrentHot();
                            break :blk2 try w.appendBatch(&.{.{
                                .tx_ns = base_ns,
                                .entity = ent,
                                .attr_ns = "facts",
                                .attr_name = "tombstone",
                                .val_kind = .snabb_imm,
                                .val_raw = fmt.SNABB_TRUE,
                                .op = .tombstone,
                                .producer = 1,
                                .flags = fmt.FLAG_REDACTION_EXEMPT,
                            }}, false);
                        },
                        else => return e,
                    };
                },
                else => unreachable,
            }

            if (w.manifest.next_seg_id + 4 > max_seg_id) max_seg_id = w.manifest.next_seg_id + 4;

            // Skip scanning on some steps so multi-batch bursts and cross-seal spillovers accumulate.
            if (stratum == .producer_clock and (step == 3 or step == 4)) continue;
            const force_scan = (step == steps - 1) or
                (stratum == .zero_match_then_grow and (step == 3 or step == 4)) or
                (stratum == .producer_clock and step == 5) or
                (stratum == .forget_and_tombstone and step == 3) or
                ((stratum == .high_dict_overflow or stratum == .high_dict_saturated) and step == 3);
            if (!force_scan and rng.uintLessThan(u8, 3) == 0) continue;

            try rd.refresh();

            // Build the independent expected slice from the pure model.
            var expected: std.ArrayListUnmanaged(SeqModelDatom) = .empty;
            defer expected.deinit(gpa);
            for (model.items) |md| {
                if (md.forgotten or md.op == .tombstone) continue;
                if (md.tx_seq <= model_cursor_seq) continue;
                if (wanted_slice != null and !wanted_bits[md.attr_idx]) continue;
                try expected.append(gpa, md);
            }

            const prev_hot_cursor = cursor.hot_cursor;
            const prev_hot_seg = cursor.hot_seg_id;
            const prev_manifest_gen = cursor.manifest_gen;
            const early_limit: usize = if (expected.items.len >= 2 and rng.uintLessThan(u8, 3) == 0)
                1 + rng.uintLessThan(usize, expected.items.len - 1)
            else
                std.math.maxInt(usize);

            var got: std.ArrayListUnmanaged(SeqModelDatom) = .empty;
            defer got.deinit(gpa);

            const CollectCtx = struct {
                gpa: std.mem.Allocator,
                got: *std.ArrayListUnmanaged(SeqModelDatom),
                limit: usize,
                oom: bool = false,
                fn onDatom(c: *@This(), rdm: reader.ResolvedDatom) bool {
                    const an = rdm.attrName() orelse {
                        c.oom = true;
                        return false;
                    };
                    const aidx = std.fmt.parseInt(u16, an.name[1..], 10) catch {
                        c.oom = true;
                        return false;
                    };
                    c.got.append(c.gpa, .{
                        .tx_seq = rdm.datom.tx_seq,
                        .entity = rdm.datom.entity,
                        .attr_idx = aidx,
                        .val = rdm.intVal() orelse 0,
                        .op = rdm.datom.op,
                    }) catch {
                        c.oom = true;
                        return false;
                    };
                    return c.got.items.len < c.limit;
                }
            };
            var cctx = CollectCtx{ .gpa = gpa, .got = &got, .limit = early_limit };
            var st: reader.ScanStats = .{};
            rd.scanSinceSeq(&cursor, wanted_slice, &st, &cctx, CollectCtx.onDatom);
            try std.testing.expect(!cctx.oom);

            const want_n = @min(expected.items.len, early_limit);
            try std.testing.expectEqual(want_n, got.items.len);
            for (0..want_n) |gi| {
                try std.testing.expectEqual(expected.items[gi].tx_seq, got.items[gi].tx_seq);
                try std.testing.expectEqual(expected.items[gi].entity, got.items[gi].entity);
                try std.testing.expectEqual(expected.items[gi].attr_idx, got.items[gi].attr_idx);
                try std.testing.expectEqual(expected.items[gi].val, got.items[gi].val);
                try std.testing.expectEqual(expected.items[gi].op, got.items[gi].op);
                if (gi > 0) try std.testing.expect(got.items[gi].tx_seq > got.items[gi - 1].tx_seq);
            }

            if (want_n < expected.items.len) {
                model_cursor_seq = got.items[want_n - 1].tx_seq;
                reach.early_stop_resume += 1;
            } else {
                model_cursor_seq = @max(model_cursor_seq, cursor.last_tx_seq);
            }

            if (st.dict_refreshes > 0 and prev_hot_cursor > 0 and prev_hot_seg == cursor.hot_seg_id) {
                reach.dict_refresh += 1;
            }
            if (prev_hot_cursor > 0 and prev_hot_seg == cursor.hot_seg_id and prev_manifest_gen == rd.manifest_gen and st.datoms_scanned > 0) {
                // Incremental cursor must never rescan datoms before prev_hot_cursor on the same hot segment.
                try std.testing.expect(st.datoms_scanned <= cursor.hot_cursor - prev_hot_cursor);
                reach.hot_incremental += 1;
            }
            if (st.tombstones_skipped > 0) {
                reach.tombstone_skipped += st.tombstones_skipped;
            }
            if (st.sealed_spillovers > 0) {
                reach.sealed_spillover += 1;
                if (use_producer_clock and got.items.len > 0) reach.producer_clock_sealed += 1;
            }
            if (stratum == .high_dict_overflow and got.items.len > 0) {
                for (got.items) |g| {
                    if (g.attr_idx >= 256) reach.overflow_attr_id += 1;
                }
            }
            if (stratum == .high_dict_saturated and cursor.hot_filter.overflow_saturated and got.items.len > 0) {
                reach.overflow_saturated += 1;
            }
            if (stratum == .zero_match_then_grow and step == 3 and st.datoms_scanned == 0 and got.items.len == 0) {
                reach.zero_match_skip += 1;
            }
        }
    }

    try std.testing.expect(reach.hot_incremental > 0);
    try std.testing.expect(reach.dict_refresh > 0);
    try std.testing.expect(reach.sealed_spillover > 0);
    try std.testing.expect(reach.producer_clock_sealed > 0);
    try std.testing.expect(reach.forget_entity > 0);
    try std.testing.expect(reach.early_stop_resume > 0);
    try std.testing.expect(reach.overflow_attr_id > 0);
    try std.testing.expect(reach.overflow_saturated > 0);
    try std.testing.expect(reach.zero_match_skip > 0);
    try std.testing.expect(reach.tombstone_skipped > 0);
}
