const std = @import("std");
const linux = std.os.linux;
const mem = std.mem;
const assert = std.debug.assert;
const label = @import("label.zig");
const sql = @import("db.zig");
const sched_policy = @import("sched_policy.zig");
const facts = @import("facts");

var policy_loop: sched_policy.Loop = .{};
var last_cpu_pct: f64 = 0.0;

var facts_ring: ?facts.SpscRing = null;
var facts_ring_tried: bool = false;

fn ensureFactsRing() ?*facts.SpscRing {
    if (facts_ring != null) return &facts_ring.?;
    if (facts_ring_tried) return null;
    facts_ring_tried = true;
    if (std.c.getenv("VIRKE_FACTS_DISABLE")) |v| {
        if (std.mem.eql(u8, std.mem.span(v), "1")) return null;
    }
    if ((root.len > 0 or at_override != null) and std.c.getenv("VIRKE_FACTS_RUNTIME_DIR") == null) return null;
    var pbuf: [512]u8 = undefined;
    const rpath = facts.wire.defaultRingPath(&pbuf, "obs") catch return null;
    facts_ring = facts.SpscRing.openOrCreate(rpath, .obs) catch null;
    return if (facts_ring != null) &facts_ring.? else null;
}

fn emitHostVal(r: *facts.SpscRing, tx_ns: i64, eid: u64, attr: []const u8, v: sql.Value) void {
    switch (v) {
        .null => {},
        .int => |n| _ = r.pushInt(tx_ns, eid, "obs", attr, n, .assert),
        .real => |f| _ = r.pushFloat(tx_ns, eid, "obs", attr, f, .assert),
        .text => |t| _ = r.pushStr(tx_ns, eid, "obs", attr, t, .assert),
    }
}

fn emitSchedFacts(at_ms: i64, res: sched_policy.Loop.TickResult) void {
    const r = ensureFactsRing() orelse return;
    const tx_ns: i64 = at_ms * 1_000_000;
    const sched_e = facts.entityId("sched/j313", "local");
    _ = r.pushStr(tx_ns, sched_e, "sched", "regime", res.regime.name(), .assert);
    _ = r.pushBool(tx_ns, sched_e, "sched", "allow-p-spill?", res.allow_p_spill, .assert);
    _ = r.pushInt(tx_ns, sched_e, "sched", "heatpipe-ewma-mw", res.heatpipe_ewma_mw, .assert);
}

fn emitSampleFacts(at_ms: i64, h: *const Host, kept: ?[]Proc) void {
    const r = ensureFactsRing() orelse return;
    const tx_ns: i64 = at_ms * 1_000_000;
    const host_e = facts.entityId("obs/host", "local");
    // Emit every host column (except `at`, carried by tx_ns) with `_` -> `-`
    // so virke.facts stays 1:1 with sql.host_cols without manual subset drift.
    for (sql.host_cols[1..], 1..) |col, i| {
        var abuf: [64]u8 = undefined;
        if (col.len > abuf.len) continue;
        for (col, 0..) |ch, j| abuf[j] = if (ch == '_') '-' else ch;
        emitHostVal(r, tx_ns, host_e, abuf[0..col.len], h.vals[i]);
    }
    if (kept) |rows| for (rows) |row| {
        var ab: [64 * 1024]u8 = undefined;
        var args: [label.args_max][]const u8 = undefined;
        const argv = argvOf(row.pid, &ab, &args);
        var lb: [256]u8 = undefined;
        const l = label.label(&lb, argv, row.comm[0..row.comm_len]);
        const pe = facts.entityId("proc/label", l);
        _ = r.pushStr(tx_ns, pe, "proc", "label", l, .assert);
        const mem_kb: u64 = row.pss_kb orelse row.rss_kb;
        _ = r.pushInt(tx_ns, pe, "proc", "pss-kb", @intCast(mem_kb), .assert);
        if (row.swap_kb) |sw| if (sw > 0) {
            _ = r.pushInt(tx_ns, pe, "proc", "swap-kb", @intCast(sw), .assert);
        };
        if (row.cpu_ms) |cms| _ = r.pushInt(tx_ns, pe, "proc", "cpu-ms", @intCast(cms), .assert);
    };
}

const path_max = 512;
const procs_max = 8192;
const tick_ms = 10;
const minute_ms = 60_000;
const fast_ms = 5_000;

var root: []const u8 = "";

fn at(buf: *[path_max]u8, comptime fmt: []const u8, args: anytype) [:0]const u8 {
    const prefix = std.fmt.bufPrint(buf, "{s}", .{root}) catch unreachable;
    const rest = std.fmt.bufPrintSentinel(buf[prefix.len..], fmt, args, 0) catch {
        buf[0] = 0;
        return buf[0..0 :0];
    };
    return buf[0 .. prefix.len + rest.len :0];
}

fn ok(rc: usize) bool {
    return linux.errno(rc) == .SUCCESS;
}

fn readFile(path: [*:0]const u8, buf: []u8) ?[]u8 {
    const rc = linux.open(path, .{ .ACCMODE = .RDONLY, .CLOEXEC = true }, 0);
    if (!ok(rc)) return null;
    const fd: i32 = @intCast(rc);
    defer _ = linux.close(fd);
    var n: usize = 0;
    while (n < buf.len) {
        const r = linux.read(fd, buf[n..].ptr, buf.len - n);
        if (!ok(r) or r == 0) break;
        n += r;
    }
    return buf[0..n];
}

fn readAt(buf: []u8, comptime fmt: []const u8, args: anytype) ?[]u8 {
    var p: [path_max]u8 = undefined;
    return readFile(at(&p, fmt, args), buf);
}

fn parseU(s: []const u8) ?u64 {
    return std.fmt.parseInt(u64, mem.trim(u8, s, " \n\t"), 10) catch null;
}

fn kvKb(text: []const u8, name: []const u8) ?u64 {
    var lines = mem.splitScalar(u8, text, '\n');
    while (lines.next()) |l| {
        if (l.len <= name.len or !mem.startsWith(u8, l, name) or l[name.len] != ':') continue;
        var it = mem.tokenizeAny(u8, l[name.len + 1 ..], " \t");
        return parseU(it.next() orelse return null);
    }
    return null;
}

fn eachEntry(dir: [*:0]const u8, ctx: anytype, comptime f: fn (@TypeOf(ctx), []const u8) void) void {
    const rc = linux.open(dir, .{ .ACCMODE = .RDONLY, .DIRECTORY = true, .CLOEXEC = true }, 0);
    if (!ok(rc)) return;
    const fd: i32 = @intCast(rc);
    defer _ = linux.close(fd);
    var buf: [16384]u8 align(8) = undefined;
    var rounds: usize = 0;
    while (rounds < 4096) : (rounds += 1) {
        const n = linux.getdents64(fd, &buf, buf.len);
        if (!ok(n) or n == 0) return;
        var off: usize = 0;
        while (off < n) {
            const reclen = mem.readInt(u16, buf[off + 16 ..][0..2], .little);
            const name = mem.sliceTo(buf[off + 19 .. off + reclen], 0);
            off += reclen;
            if (mem.eql(u8, name, ".") or mem.eql(u8, name, "..")) continue;
            f(ctx, name);
        }
    }
}

fn nowMs() i64 {
    var ts: linux.timespec = undefined;
    _ = linux.clock_gettime(.REALTIME, &ts);
    return @as(i64, ts.sec) * 1000 + @divFloor(@as(i64, ts.nsec), 1_000_000);
}

fn monoNs() i64 {
    var ts: linux.timespec = undefined;
    _ = linux.clock_gettime(.MONOTONIC, &ts);
    return @as(i64, ts.sec) * 1_000_000_000 + @as(i64, ts.nsec);
}

const vm_keys = [_][]const u8{ "pswpin", "pswpout", "pgmajfault", "allocstall", "pgscan_direct", "workingset_refault", "oom_kill" };
const Counters = struct {
    busy: ?u64 = null,
    total: ?u64 = null,
    vm: [vm_keys.len]?u64 = @splat(null),
    psi_some: ?u64 = null,
    psi_full: ?u64 = null,
};

const Tick = struct { pid: u32, start: u64, ticks: u64 };

var host_prev: Counters = .{};
var ticks_prev: [procs_max]Tick = undefined;
var ticks_prev_len: usize = 0;

fn prevTicks(pid: u32, start: u64) ?u64 {
    var lo: usize = 0;
    var hi = ticks_prev_len;
    while (lo < hi) {
        const mid = (lo + hi) / 2;
        if (ticks_prev[mid].pid < pid) lo = mid + 1 else hi = mid;
    }
    if (lo < ticks_prev_len and ticks_prev[lo].pid == pid and ticks_prev[lo].start == start) return ticks_prev[lo].ticks;
    return null;
}

fn vmstat(text: []const u8) [vm_keys.len]?u64 {
    var out: [vm_keys.len]?u64 = @splat(null);
    var lines = mem.splitScalar(u8, text, '\n');
    while (lines.next()) |l| {
        const sp = mem.indexOfScalar(u8, l, ' ') orelse continue;
        const k = l[0..sp];
        const v = parseU(l[sp + 1 ..]) orelse continue;
        for (vm_keys, 0..) |key, i| {
            if (mem.eql(u8, k, key) or (mem.startsWith(u8, k, key) and k.len > key.len and k[key.len] == '_'))
                out[i] = (out[i] orelse 0) + v;
        }
    }
    return out;
}

fn psiTotal(text: []const u8, kind: []const u8) ?u64 {
    var lines = mem.splitScalar(u8, text, '\n');
    while (lines.next()) |l| {
        if (!mem.startsWith(u8, l, kind) or l.len <= kind.len or l[kind.len] != ' ') continue;
        const i = mem.indexOf(u8, l, "total=") orelse return null;
        return parseU(l[i + 6 ..]);
    }
    return null;
}

fn delta(before: ?u64, after: ?u64) ?u64 {
    const b = before orelse return null;
    const a = after orelse return null;
    if (a < b) return null;
    return a - b;
}

const Host = struct {
    vals: [sql.host_cols.len]sql.Value = @splat(.null),
    cpu_pct: ?f64 = null,
    psi_some_ms: ?u64 = null,
    fn set(h: *Host, name: []const u8, v: sql.Value) void {
        for (sql.host_cols, 0..) |c, i| if (mem.eql(u8, c, name)) {
            h.vals[i] = v;
            return;
        };
        unreachable;
    }
    fn int(h: *Host, name: []const u8, v: ?u64) void {
        if (v) |n| h.set(name, .{ .int = @intCast(n) });
    }
};

var bat_status_buf: [32]u8 = undefined;

var cached_page_kb: u64 = 0;

fn pageKb() u64 {
    if (cached_page_kb != 0) return cached_page_kb;
    var a: [4096]u8 = undefined;
    var b: [256]u8 = undefined;
    const kb = kvKb(readAt(&a, "/proc/self/status", .{}) orelse "", "VmRSS") orelse return 4;
    const statm = readAt(&b, "/proc/self/statm", .{}) orelse return 4;
    var it = mem.tokenizeScalar(u8, statm, ' ');
    _ = it.next();
    const pages = parseU(it.next() orelse return 4) orelse return 4;
    if (pages == 0) return 4;
    cached_page_kb = @max(4, (kb + pages / 2) / pages);
    return cached_page_kb;
}

const HwCache = struct {
    const max_temps = 32;
    ready: bool = false,
    power_path: [path_max]u8 = undefined,
    power_len: usize = 0,
    heatpipe_path: [path_max]u8 = undefined,
    heatpipe_len: usize = 0,
    temp_paths: [max_temps][path_max]u8 = undefined,
    temp_lens: [max_temps]usize = @splat(0),
    temp_n: usize = 0,

    fn setPath(dst: *[path_max]u8, dst_len: *usize, dir: []const u8, stem: []const u8) void {
        const s = std.fmt.bufPrintSentinel(dst, "{s}/sys/class/hwmon/{s}/{s}_input", .{ root, dir, stem }, 0) catch return;
        dst_len.* = s.len;
    }

    fn scanDir(self: *HwCache, name: []const u8) void {
        const Files = struct {
            cache: *HwCache,
            dir: []const u8,
            fn file(fctx: @This(), f: []const u8) void {
                if (!mem.endsWith(u8, f, "_label")) return;
                var lb: [64]u8 = undefined;
                const l = mem.trim(u8, readAt(&lb, "/sys/class/hwmon/{s}/{s}", .{ fctx.dir, f }) orelse return, " \n");
                const stem = f[0 .. f.len - 6];
                if (mem.eql(u8, l, "Total System Power")) setPath(&fctx.cache.power_path, &fctx.cache.power_len, fctx.dir, stem);
                if (mem.eql(u8, l, "Heatpipe Power")) setPath(&fctx.cache.heatpipe_path, &fctx.cache.heatpipe_len, fctx.dir, stem);
                if ((std.ascii.findIgnoreCase(l, "temp") != null or std.ascii.findIgnoreCase(l, "hotspot") != null) and fctx.cache.temp_n < max_temps) {
                    var len: usize = 0;
                    setPath(&fctx.cache.temp_paths[fctx.cache.temp_n], &len, fctx.dir, stem);
                    if (len > 0) {
                        fctx.cache.temp_lens[fctx.cache.temp_n] = len;
                        fctx.cache.temp_n += 1;
                    }
                }
            }
        };
        var p: [path_max]u8 = undefined;
        eachEntry(at(&p, "/sys/class/hwmon/{s}", .{name}), Files{ .cache = self, .dir = name }, Files.file);
    }

    fn discover(self: *HwCache) void {
        self.power_len = 0;
        self.heatpipe_len = 0;
        self.temp_n = 0;
        var p: [path_max]u8 = undefined;
        eachEntry(at(&p, "/sys/class/hwmon", .{}), self, HwCache.scanDir);
        self.ready = true;
    }

    fn sample(self: *HwCache) Hw {
        if (!self.ready) self.discover();
        var hw = Hw{};
        var vb: [32]u8 = undefined;
        var failed = false;
        if (self.power_len > 0) {
            if (parseU(readFile(self.power_path[0..self.power_len :0], &vb) orelse "")) |v| hw.power = v / 1000 else failed = true;
        }
        if (self.heatpipe_len > 0) {
            if (parseU(readFile(self.heatpipe_path[0..self.heatpipe_len :0], &vb) orelse "")) |v| hw.heatpipe = v / 1000 else failed = true;
        }
        for (0..self.temp_n) |i| {
            if (parseU(readFile(self.temp_paths[i][0..self.temp_lens[i] :0], &vb) orelse "")) |v| {
                hw.temp_max = @max(hw.temp_max orelse 0, v);
            } else failed = true;
        }
        if (failed) self.ready = false;
        return hw;
    }
};

var hw_cache = HwCache{};

const Hw = struct {
    power: ?u64 = null,
    heatpipe: ?u64 = null,
    temp_max: ?u64 = null,
};

const Battery = struct {
    pct: ?u64 = null,
    status: ?[]const u8 = null,
    fn dir(b: *Battery, name: []const u8) void {
        if (b.pct != null or b.status != null) return;
        var tb: [32]u8 = undefined;
        const t = mem.trim(u8, readAt(&tb, "/sys/class/power_supply/{s}/type", .{name}) orelse return, " \n");
        if (!mem.eql(u8, t, "Battery")) return;
        var cb: [32]u8 = undefined;
        b.pct = parseU(readAt(&cb, "/sys/class/power_supply/{s}/capacity", .{name}) orelse "");
        if (readAt(&bat_status_buf, "/sys/class/power_supply/{s}/status", .{name})) |s| b.status = mem.trim(u8, s, " \n");
    }
};

var big: [256 * 1024]u8 = undefined;

fn sampleHost(h: *Host, page: u64) void {
    if (readAt(&big, "/proc/meminfo", .{})) |m| {
        h.int("mem_total_kb", kvKb(m, "MemTotal"));
        h.int("mem_avail_kb", kvKb(m, "MemAvailable"));
        if (kvKb(m, "SwapTotal")) |t| h.set("swap_used_kb", .{ .int = @as(i64, @intCast(t)) - @as(i64, @intCast(kvKb(m, "SwapFree") orelse 0)) });
    }
    var cur: Counters = .{};
    if (readAt(&big, "/proc/stat", .{})) |s| if (mem.startsWith(u8, s, "cpu ")) {
        var it = mem.tokenizeScalar(u8, s[4 .. mem.indexOfScalar(u8, s, '\n') orelse s.len], ' ');
        var f: [8]u64 = @splat(0);
        var i: usize = 0;
        while (it.next()) |w| : (i += 1) {
            if (i == f.len) break;
            f[i] = parseU(w) orelse 0;
        }
        const busy = f[0] + f[1] + f[2] + f[5] + f[6] + f[7];
        cur.busy = busy;
        cur.total = busy + f[3] + f[4];
        if (host_prev.total) |pt| if (cur.total.? > pt) {
            const pct = @round(1000.0 * @as(f64, @floatFromInt(busy - host_prev.busy.?)) / @as(f64, @floatFromInt(cur.total.? - pt))) / 10.0;
            h.cpu_pct = pct;
            h.set("cpu_pct", .{ .real = pct });
        };
    };
    var lb: [128]u8 = undefined;
    if (readAt(&lb, "/proc/loadavg", .{})) |l| if (std.fmt.parseFloat(f64, l[0 .. mem.indexOfScalar(u8, l, ' ') orelse l.len]) catch null) |v| h.set("load1", .{ .real = v });
    if (readAt(&big, "/proc/vmstat", .{})) |v| cur.vm = vmstat(v);
    if (readAt(&big, "/proc/pressure/memory", .{})) |p| {
        cur.psi_some = psiTotal(p, "some");
        cur.psi_full = if (cur.psi_some != null) psiTotal(p, "full") else null;
    }
    if (host_prev.vm[0] != null or host_prev.vm[2] != null) {
        h.int("swap_in_kb", if (delta(host_prev.vm[0], cur.vm[0])) |d| d * page else null);
        h.int("swap_out_kb", if (delta(host_prev.vm[1], cur.vm[1])) |d| d * page else null);
        h.int("majflt", delta(host_prev.vm[2], cur.vm[2]));
        h.int("allocstall", delta(host_prev.vm[3], cur.vm[3]));
        h.int("scan_direct", delta(host_prev.vm[4], cur.vm[4]));
        h.int("refault", delta(host_prev.vm[5], cur.vm[5]));
        h.int("oom_kill", delta(host_prev.vm[6], cur.vm[6]));
    }
    if (delta(host_prev.psi_some, cur.psi_some)) |d| {
        h.psi_some_ms = d / 1000;
        h.int("psi_some_ms", d / 1000);
    }
    if (delta(host_prev.psi_full, cur.psi_full)) |d| h.int("psi_full_ms", d / 1000);
    host_prev = cur;
    var zb: [256]u8 = undefined;
    if (readAt(&zb, "/sys/block/zram0/mm_stat", .{})) |z| {
        var it = mem.tokenizeAny(u8, z, " \n");
        const orig = parseU(it.next() orelse "");
        _ = it.next();
        const used = parseU(it.next() orelse "");
        if (orig != null and used != null) {
            h.int("zram_orig_kb", orig.? / 1024);
            h.int("zram_used_kb", used.? / 1024);
        }
    }
    const hw = hw_cache.sample();
    var p: [path_max]u8 = undefined;
    h.int("power_mw", hw.power);
    h.int("heatpipe_mw", hw.heatpipe);
    if (hw.temp_max) |t| h.set("temp_max_c", .{ .real = @as(f64, @floatFromInt(t)) / 1000.0 });
    var bat = Battery{};
    eachEntry(at(&p, "/sys/class/power_supply", .{}), &bat, Battery.dir);
    h.int("bat_pct", bat.pct);
    if (bat.status) |s| h.set("bat_status", .{ .text = s });
    var sb: [4096]u8 = undefined;
    h.int("collector_rss_kb", kvKb(readAt(&sb, "/proc/self/status", .{}) orelse "", "VmRSS"));
}

const Proc = struct {
    pid: u32,
    start: u64,
    ticks: u64,
    rss_kb: u64,
    pss_kb: ?u64 = null,
    swap_kb: ?u64 = null,
    cpu_ms: ?u64 = null,
    comm: [32]u8 = undefined,
    comm_len: usize = 0,
    fn size(p: Proc) u64 {
        return p.pss_kb orelse p.rss_kb;
    }
};

var procs: [procs_max]Proc = undefined;
var procs_len: usize = 0;

const Scan = struct {
    page: u64,
    fn entry(self: Scan, name: []const u8) void {
        const pid = std.fmt.parseInt(u32, name, 10) catch return;
        if (procs_len == procs.len) return;
        // Skip ~200 kernel threads with one syscall before reading stat/statm.
        var cb: [8]u8 = undefined;
        if ((readAt(&cb, "/proc/{d}/cmdline", .{pid}) orelse return).len == 0) return;
        var sbuf: [1024]u8 = undefined;
        const st = readAt(&sbuf, "/proc/{d}/stat", .{pid}) orelse return;
        // The comm can hold spaces and parentheses: fields count from the last ')'.
        const open = mem.indexOfScalar(u8, st, '(') orelse return;
        const close = mem.lastIndexOfScalar(u8, st, ')') orelse return;
        var f: [20][]const u8 = undefined;
        var n: usize = 0;
        var it = mem.tokenizeAny(u8, st[close + 1 ..], " \n");
        while (it.next()) |w| : (n += 1) {
            if (n == f.len) break;
            f[n] = w;
        }
        if (n < 20) return;
        var mb: [256]u8 = undefined;
        const statm = readAt(&mb, "/proc/{d}/statm", .{pid}) orelse return;
        var sit = mem.tokenizeScalar(u8, statm, ' ');
        _ = sit.next();
        const rss = (parseU(sit.next() orelse return) orelse return) * self.page;
        if (rss == 0) return;
        var p = Proc{ .pid = pid, .start = parseU(f[19]) orelse 0, .ticks = (parseU(f[11]) orelse 0) + (parseU(f[12]) orelse 0), .rss_kb = rss };
        const comm = st[open + 1 .. close];
        p.comm_len = @min(comm.len, p.comm.len);
        @memcpy(p.comm[0..p.comm_len], comm[0..p.comm_len]);
        procs[procs_len] = p;
        procs_len += 1;
    }
};

fn bySize(_: void, a: Proc, b: Proc) bool {
    return a.size() > b.size();
}

fn keepProcs(rows: []Proc, n: usize) []Proc {
    var k: usize = 0;
    for (rows) |r| if (r.size() >= 20480 or (r.cpu_ms orelse 0) >= 100) {
        rows[k] = r;
        k += 1;
    };
    std.sort.pdq(Proc, rows[0..k], {}, bySize);
    return rows[0..@min(k, n)];
}

fn byPid(_: void, a: Tick, b: Tick) bool {
    return a.pid < b.pid;
}

fn sampleProcs(page: u64, with_smaps: bool) []Proc {
    procs_len = 0;
    var p: [path_max]u8 = undefined;
    eachEntry(at(&p, "/proc", .{}), Scan{ .page = page }, Scan.entry);
    for (procs[0..procs_len]) |*r| if (prevTicks(r.pid, r.start)) |before| {
        r.cpu_ms = if (r.ticks >= before) tick_ms * (r.ticks - before) else 0;
    };
    for (procs[0..procs_len], 0..) |r, i| ticks_prev[i] = .{ .pid = r.pid, .start = r.start, .ticks = r.ticks };
    ticks_prev_len = procs_len;
    std.sort.pdq(Tick, ticks_prev[0..ticks_prev_len], {}, byPid);
    const candidates = keepProcs(procs[0..procs_len], 40);
    if (!with_smaps) return candidates;
    // Full smaps_rollup walks VMA/PTEs (~2-3 ms/proc on Chrome/agy); restrict it to the
    // top 20 largest processes where shared RSS/PSS diverges, and use fast O(1) status
    // for ranks 20..40 (obs queries coalesce(pss_kb, rss_kb)).
    for (candidates, 0..) |*r, idx| {
        if (idx < 20) {
            const roll = readAt(&big, "/proc/{d}/smaps_rollup", .{r.pid}) orelse continue;
            if (kvKb(roll, "Pss")) |pss| {
                r.pss_kb = pss;
                r.rss_kb = kvKb(roll, "Rss") orelse r.rss_kb;
                r.swap_kb = kvKb(roll, "Swap") orelse 0;
            }
        } else {
            var stbuf: [4096]u8 = undefined;
            const st = readAt(&stbuf, "/proc/{d}/status", .{r.pid}) orelse continue;
            r.rss_kb = kvKb(st, "VmRSS") orelse r.rss_kb;
            r.swap_kb = kvKb(st, "VmSwap") orelse 0;
        }
    }
    return keepProcs(candidates, 40);
}

fn argvOf(pid: u32, buf: []u8, out: *[label.args_max][]const u8) [][]const u8 {
    const text = readAt(buf, "/proc/{d}/cmdline", .{pid}) orelse return out[0..0];
    var n: usize = 0;
    var it = mem.splitScalar(u8, text, 0);
    while (it.next()) |a| {
        if (a.len == 0) continue;
        if (n == out.len) break;
        out[n] = a;
        n += 1;
    }
    return out[0..n];
}

const CmdKey = struct { pid: u32, start: u64 };
var seen_cmds: [256]CmdKey = undefined;
var seen_cmds_len: usize = 0;

fn cmdRecorded(pid: u32, start: u64) bool {
    for (seen_cmds[0..seen_cmds_len]) |k| if (k.pid == pid and k.start == start) return true;
    return false;
}

fn noteCmdRecorded(pid: u32, start: u64) void {
    if (seen_cmds_len == seen_cmds.len) seen_cmds_len = 0;
    seen_cmds[seen_cmds_len] = .{ .pid = pid, .start = start };
    seen_cmds_len += 1;
}

fn writeSample(db: sql.Db, at_ms: i64, h: *Host, kept: ?[]Proc) !void {
    h.set("at", .{ .int = at_ms });
    try db.exec("begin");
    errdefer db.exec("rollback") catch {};
    try db.runStmt(db.host_stmt.?, &h.vals);
    if (kept) |rows| for (rows) |r| {
        var ab: [64 * 1024]u8 = undefined;
        var args: [label.args_max][]const u8 = undefined;
        const argv = argvOf(r.pid, &ab, &args);
        var lb: [256]u8 = undefined;
        const l = label.label(&lb, argv, r.comm[0..r.comm_len]);
        const opt = struct {
            fn v(x: ?u64) sql.Value {
                return if (x) |n| .{ .int = @intCast(n) } else .null;
            }
        };
        try db.runStmt(db.proc_stmt.?, &.{ .{ .int = at_ms }, .{ .int = r.pid }, .{ .int = @intCast(r.start) }, .{ .text = l }, .{ .text = label.group(l) }, .{ .int = @intCast(r.rss_kb) }, opt.v(r.pss_kb), opt.v(r.swap_kb), opt.v(r.cpu_ms) });
        if (!cmdRecorded(r.pid, r.start)) {
            var sb: [label.argv_max * 2]u8 = undefined;
            try db.runStmt(db.cmd_stmt.?, &.{ .{ .int = r.pid }, .{ .int = @intCast(r.start) }, .{ .int = at_ms }, .{ .text = l }, .{ .text = label.scrub(&sb, argv) } });
            noteCmdRecorded(r.pid, r.start);
        }
    };
    try db.exec("commit");
    emitSampleFacts(at_ms, h, kept);
}

fn loadState(path: [*:0]const u8) void {
    const text = readFile(path, &big) orelse return;
    var lines = mem.splitScalar(u8, text, '\n');
    while (lines.next()) |l| {
        var it = mem.tokenizeScalar(u8, l, ' ');
        const k = it.next() orelse continue;
        if (mem.eql(u8, k, "cpu")) {
            host_prev.busy = parseU(it.next() orelse "");
            host_prev.total = parseU(it.next() orelse "");
        } else if (mem.eql(u8, k, "vm")) {
            for (&host_prev.vm) |*v| v.* = parseU(it.next() orelse "");
        } else if (mem.eql(u8, k, "psi")) {
            host_prev.psi_some = parseU(it.next() orelse "");
            host_prev.psi_full = parseU(it.next() orelse "");
        } else if (mem.eql(u8, k, "t") and ticks_prev_len < ticks_prev.len) {
            ticks_prev[ticks_prev_len] = .{ .pid = @intCast(parseU(it.next() orelse "0") orelse 0), .start = parseU(it.next() orelse "") orelse 0, .ticks = parseU(it.next() orelse "") orelse 0 };
            ticks_prev_len += 1;
        }
    }
}

fn saveState(path: [*:0]const u8) void {
    var len: usize = 0;
    const w = struct {
        fn f(l: *usize, comptime fmt: []const u8, args: anytype) void {
            const s = std.fmt.bufPrint(big[l.*..], fmt, args) catch return;
            l.* += s.len;
        }
    }.f;
    const o = struct {
        fn v(x: ?u64) u64 {
            return x orelse 0;
        }
    };
    if (host_prev.total != null) w(&len, "cpu {d} {d}\n", .{ o.v(host_prev.busy), o.v(host_prev.total) });
    w(&len, "vm", .{});
    for (host_prev.vm) |v| w(&len, " {d}", .{o.v(v)});
    w(&len, "\n", .{});
    if (host_prev.psi_some != null) w(&len, "psi {d} {d}\n", .{ o.v(host_prev.psi_some), o.v(host_prev.psi_full) });
    for (ticks_prev[0..ticks_prev_len]) |t| w(&len, "t {d} {d} {d}\n", .{ t.pid, t.start, t.ticks });
    const rc = linux.open(path, .{ .ACCMODE = .WRONLY, .CREAT = true, .TRUNC = true, .CLOEXEC = true }, 0o600);
    if (!ok(rc)) return;
    _ = linux.write(@intCast(rc), &big, len);
    _ = linux.close(@intCast(rc));
}

var at_override: ?i64 = null;

fn sampleOnce(db: sql.Db, with_procs: bool) !Host {
    const t0 = monoNs();
    const at_ms = at_override orelse nowMs();
    const page = pageKb();
    var h = Host{};
    sampleHost(&h, page);
    const kept = if (with_procs) sampleProcs(page, true) else null;
    h.set("collector_ms", .{ .int = @divFloor(monoNs() - t0, 1_000_000) });
    try writeSample(db, at_ms, &h, kept);
    return h;
}

/// Ignoring SIGCHLD reaps the alerts unseen. An exec keeps it, and the program
/// could then read no exit status of its own children, so the child restores it.
fn ignoreChildren(on: bool) void {
    var sa = linux.Sigaction{ .handler = .{ .handler = if (on) linux.SIG.IGN else linux.SIG.DFL }, .mask = linux.sigemptyset(), .flags = 0 };
    _ = linux.sigaction(.CHLD, &sa, null);
}

fn spawnAlert(program: [:0]const u8) void {
    const pid = linux.fork();
    if (!ok(pid)) return;
    if (pid != 0) return;
    const devnull = linux.open("/dev/null", .{ .ACCMODE = .RDWR }, 0);
    if (ok(devnull)) {
        _ = linux.dup2(@intCast(devnull), 1);
    }
    ignoreChildren(false);
    const argv = [_:null]?[*:0]const u8{ program.ptr, "alert" };
    _ = linux.execve(program.ptr, &argv, std.c.environ);
    linux.exit_group(127);
}

fn sleepUntilMono(deadline_ns: i64) void {
    while (true) {
        const left = deadline_ns - monoNs();
        if (left <= 0) return;
        const ts = linux.timespec{ .sec = @intCast(@divFloor(left, 1_000_000_000)), .nsec = @intCast(@mod(left, 1_000_000_000)) };
        _ = linux.nanosleep(&ts, null);
    }
}

fn stressed(h: Host, interval_ms: i64) bool {
    if (h.psi_some_ms) |ms| if (@as(i64, @intCast(ms)) * 100 > interval_ms) return true;
    if (h.cpu_pct) |pct| if (pct >= 90.0) return true;
    return false;
}

fn serve(db: sql.Db, alert: ?[:0]const u8) noreturn {
    ignoreChildren(true);
    var minutes: u64 = 0;
    var last_prune: i64 = 0;
    var interval_ms: i64 = minute_ms;
    if (sampleOnce(db, true) catch null) |h0| {
        if (h0.cpu_pct) |p| last_cpu_pct = p;
    }
    const init_pol = policy_loop.tick(@intCast(monoNs()), last_cpu_pct);
    emitSchedFacts(nowMs(), init_pol);

    var next_db_mono: i64 = monoNs() + interval_ms * 1_000_000;
    var next_pol_mono: i64 = monoNs() + (if (init_pol.idle_hint) @as(i64, 10_000) else @as(i64, 2_000)) * 1_000_000;

    while (true) {
        const wake_mono = @min(next_db_mono, next_pol_mono);
        sleepUntilMono(wake_mono);
        const cur_mono = monoNs();

        if (cur_mono >= next_pol_mono) {
            const pres = policy_loop.tick(@intCast(cur_mono), last_cpu_pct);
            if (pres.changed) emitSchedFacts(nowMs(), pres);
            const pol_step_ms: i64 = if (pres.idle_hint) 10_000 else 2_000;
            next_pol_mono = cur_mono + pol_step_ms * 1_000_000;
        }

        if (cur_mono >= next_db_mono) {
            const now = nowMs();
            const on_minute = @mod(now, minute_ms) < fast_ms / 2 or interval_ms == minute_ms;
            if (sampleOnce(db, on_minute) catch null) |h| {
                if (h.cpu_pct) |p| last_cpu_pct = p;
                interval_ms = if (stressed(h, if (on_minute) minute_ms else fast_ms)) fast_ms else minute_ms;
                const pres = policy_loop.tick(@intCast(monoNs()), last_cpu_pct);
                emitSchedFacts(now, pres);
            }
            const next_minute = @divFloor(now, minute_ms) * minute_ms + minute_ms;
            const wake_wall = if (interval_ms == fast_ms) @min(now + fast_ms, next_minute) else next_minute;
            next_db_mono = monoNs() + @max(@as(i64, 1000), wake_wall - now) * 1_000_000;
            if (!on_minute) continue;
            minutes += 1;
            if (alert) |a| if (minutes % 5 == 0) spawnAlert(a);
            const t = nowMs();
            if (t - last_prune >= 3_600_000) {
                sql.prune(db, t) catch {};
                last_prune = t;
            }
        }
    }
}

var json_buf: [256 * 1024]u8 = undefined;
var json_len: usize = 0;

fn jsonOut(comptime fmt: []const u8, args: anytype) void {
    const s = std.fmt.bufPrint(json_buf[json_len..], fmt, args) catch return;
    json_len += s.len;
}

fn jsonStr(s: []const u8) void {
    jsonOut("\"", .{});
    for (s) |ch| switch (ch) {
        '"', '\\' => jsonOut("\\{c}", .{ch}),
        0...0x1f => jsonOut("\\u{x:0>4}", .{ch}),
        else => jsonOut("{c}", .{ch}),
    };
    jsonOut("\"", .{});
}

fn flushStdout() void {
    var n: usize = 0;
    while (n < json_len) {
        const r = linux.write(1, json_buf[n..].ptr, json_len - n);
        if (!ok(r) or r == 0) return;
        n += r;
    }
}

fn printJson(h: Host, kept: []Proc) void {
    jsonOut("{{\"host\":{{", .{});
    var first = true;
    for (sql.host_cols, 0..) |c, i| {
        if (mem.eql(u8, c, "collector_ms") or mem.eql(u8, c, "collector_rss_kb")) continue;
        if (h.vals[i] == .null) continue;
        jsonOut("{s}\"", .{if (first) "" else ","});
        for (c) |ch| jsonOut("{c}", .{if (ch == '_') '-' else ch});
        switch (h.vals[i]) {
            .int => |n| jsonOut("\":{d}", .{n}),
            .real => |r| jsonOut("\":{d}", .{r}),
            .text => |t| {
                jsonOut("\":", .{});
                jsonStr(t);
            },
            .null => {},
        }
        first = false;
    }
    jsonOut("}},\"procs\":[", .{});
    for (kept, 0..) |r, i| {
        var ab: [64 * 1024]u8 = undefined;
        var args: [label.args_max][]const u8 = undefined;
        var lb: [256]u8 = undefined;
        const l = label.label(&lb, argvOf(r.pid, &ab, &args), r.comm[0..r.comm_len]);
        jsonOut("{s}{{\"pid\":{d},\"label\":", .{ if (i > 0) "," else "", r.pid });
        jsonStr(l);
        jsonOut(",\"rss-mb\":{d},\"pss-mb\":{d},\"cpu-ms\":{d}}}", .{ r.rss_kb / 1024, (r.pss_kb orelse r.rss_kb) / 1024, r.cpu_ms orelse 0 });
    }
    jsonOut("],\"note\":\"cpu-ms is over the last second\"}}\n", .{});
    flushStdout();
}

pub fn main(init: std.process.Init.Minimal) !void {
    var it = std.process.Args.Iterator.init(init.args);
    _ = it.skip();
    var db_path: ?[:0]const u8 = null;
    var state: ?[:0]const u8 = null;
    var alert: ?[:0]const u8 = null;
    var once = false;
    var now = false;
    while (it.next()) |a| {
        if (mem.eql(u8, a, "--once")) {
            once = true;
        } else if (mem.eql(u8, a, "--now")) {
            now = true;
        } else {
            const v = it.next() orelse return error.Usage;
            if (mem.eql(u8, a, "--db")) db_path = v else if (mem.eql(u8, a, "--at")) at_override = try std.fmt.parseInt(i64, v, 10) else if (mem.eql(u8, a, "--root")) root = v else if (mem.eql(u8, a, "--state")) state = v else if (mem.eql(u8, a, "--alert")) alert = v else return error.Usage;
        }
    }
    if (now) {
        _ = sampleProcs(pageKb(), false);
        var h0 = Host{};
        sampleHost(&h0, pageKb());
        sleepUntilMono(monoNs() + 1_000_000_000);
        var h = Host{};
        sampleHost(&h, pageKb());
        printJson(h, sampleProcs(pageKb(), true));
        return;
    }
    const path = db_path orelse return error.Usage;
    const db = try sql.Db.open(path);
    if (once) {
        if (state) |s| loadState(s);
        _ = try sampleOnce(db, true);
        try sql.prune(db, at_override orelse nowMs());
        if (state) |s| saveState(s);
        db.close();
        return;
    }
    serve(db, alert);
}

test "counters: deltas need both sides and never go negative; vmstat sums split counters" {
    const t = std.testing;
    try t.expectEqual(@as(?u64, null), delta(10, 3));
    try t.expectEqual(@as(?u64, null), delta(null, 3));
    try t.expectEqual(@as(?u64, 7), delta(3, 10));
    const v = vmstat("pswpin 1\nallocstall_dma 1\nallocstall_normal 2\nworkingset_refault_anon 3\nworkingset_refault_file 4\nnr_free 9\n");
    try t.expectEqual(@as(?u64, 3), v[3]);
    try t.expectEqual(@as(?u64, 7), v[5]);
    try t.expectEqual(@as(?u64, null), psiTotal("", "some"));
}

/// A Guix build sandbox has no /bin/sh, only a shell on PATH.
fn shellOnPath(buf: []u8) ![:0]const u8 {
    const path = std.c.getenv("PATH") orelse return error.NoPath;
    var dirs = mem.tokenizeScalar(u8, mem.span(path), ':');
    while (dirs.next()) |dir| {
        const sh = std.fmt.bufPrintSentinel(buf, "{s}/sh", .{dir}, 0) catch continue;
        if (ok(linux.access(sh, linux.X_OK))) return sh;
    }
    return error.NoShellOnPath;
}

test "an alert can read its children's exit status although the sampler ignores its own" {
    const t = std.testing;
    var name_buf: [64]u8 = undefined;
    const program = try std.fmt.bufPrintSentinel(&name_buf, "/tmp/obs-sampler-alert-{d}", .{linux.getpid()}, 0);
    var out_buf: [72]u8 = undefined;
    const out = try std.fmt.bufPrintSentinel(&out_buf, "{s}.out", .{program}, 0);
    var sh_buf: [256]u8 = undefined;
    const sh = try shellOnPath(&sh_buf);
    var script_buf: [512]u8 = undefined;
    const script = try std.fmt.bufPrint(&script_buf, "#!{s}\ngrep SigIgn /proc/self/status > {s}.new\nmv {s}.new {s}\n", .{ sh, program, program, out });
    const fd = linux.open(program, .{ .ACCMODE = .WRONLY, .CREAT = true, .EXCL = true }, 0o700);
    try t.expect(ok(fd));
    defer _ = linux.unlink(program);
    defer _ = linux.unlink(out);
    _ = linux.write(@intCast(fd), script.ptr, script.len);
    _ = linux.close(@intCast(fd));

    ignoreChildren(true);
    defer ignoreChildren(false);
    spawnAlert(program);
    const deadline = monoNs() + 10_000_000_000;
    var got: [64]u8 = undefined;
    const n = while (monoNs() < deadline) {
        const in = linux.open(out, .{}, 0);
        if (ok(in)) {
            defer _ = linux.close(@intCast(in));
            break linux.read(@intCast(in), &got, got.len);
        }
        sleepUntilMono(monoNs() + 10_000_000);
    } else 0;
    try t.expect(ok(n) and n > 8);
    const mask = try std.fmt.parseInt(u64, mem.trim(u8, got[7..n], " \t\n"), 16);
    try t.expectEqual(@as(u64, 0), mask >> (@intFromEnum(linux.SIG.CHLD) - 1) & 1);
}

test {
    _ = label;
    _ = sql;
    _ = sched_policy;
}
