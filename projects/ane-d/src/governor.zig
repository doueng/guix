//! Memory pressure (PSI + MemAvailable), battery, and SMC heatpipe governor.
//!
//! Zero heap allocations, zero wakeups while idle (polled by server.zig every
//! 2 s only while at least one model is resident). Thresholds match the J313
//! M1 envelope in docs/ane-coprocessor-design.html:
//!   - MemAvailable < 2.2 GiB or PSI full avg10 > 10%: evict idle P3->P2->P1
//!     models proactively before earlyoom (1.5 GiB floor) ever fires.
//!   - SMC heatpipe > 12 W, PSI some avg10 > 5%, or discharging < 20% battery:
//!     pause P3 background work and halve P1/P2 idle TTLs (P0 stays unaffected).
//!   - promoteToResident: a P0 slab-stream model loads fully resident while
//!     MemAvailable stays >= 4.4 GiB after pinning it; idle promoted models
//!     are evicted under pressure and reload streaming.
const std = @import("std");
const linux = std.os.linux;

pub const poll_interval_ns: u64 = 2 * std.time.ns_per_s;

pub const mem_available_floor_bytes: u64 = 2200 * 1024 * 1024;
pub const psi_full_evict_pct100: u32 = 1000; // 10.00%
pub const psi_some_pause_pct100: u32 = 500; // 5.00%
pub const heatpipe_throttle_mw: u32 = 12_000; // 12.0 W
pub const battery_low_pct: u8 = 20;

/// Stage 0 adaptive residency: pinning a promoted model must leave at least
/// twice the pressure floor available, so the promotion itself never pushes the
/// governor into memory pressure.
pub const promote_headroom_bytes: u64 = 2 * mem_available_floor_bytes;

/// Whether a P0 slab-stream model of `full_bytes` should load fully resident
/// (no per-pass weight copies) instead of streaming through the 2-slab ring.
pub fn promoteToResident(mem_available_bytes: u64, mem_pressure: bool, pinned_total: u64, full_bytes: u64, resident_cap: u64) bool {
    if (mem_pressure) return false;
    if (full_bytes > resident_cap or pinned_total > resident_cap - full_bytes) return false;
    return mem_available_bytes >= full_bytes and mem_available_bytes - full_bytes >= promote_headroom_bytes;
}

pub const Telemetry = struct {
    mem_available_bytes: u64 = std.math.maxInt(u64),
    psi_some_avg10_pct100: u32 = 0,
    psi_full_avg10_pct100: u32 = 0,
    heatpipe_mw: u32 = 0,
    battery_pct: u8 = 100,
    on_battery: bool = false,
};

pub const Policy = struct {
    mem_pressure: bool = false,
    p3_paused: bool = false,
    ttl_halved: bool = false,
};

pub fn evaluate(t: Telemetry) Policy {
    const mem_pressure = t.mem_available_bytes < mem_available_floor_bytes or
        t.psi_full_avg10_pct100 > psi_full_evict_pct100;
    const thermal_hot = t.heatpipe_mw > heatpipe_throttle_mw;
    const low_battery = t.on_battery and t.battery_pct < battery_low_pct;
    const psi_some_high = t.psi_some_avg10_pct100 > psi_some_pause_pct100;
    return .{
        .mem_pressure = mem_pressure,
        .p3_paused = mem_pressure or thermal_hot or low_battery or psi_some_high,
        .ttl_halved = t.on_battery or thermal_hot,
    };
}

pub const Governor = struct {
    heatpipe_path: [96]u8 = @splat(0),
    heatpipe_path_len: usize = 0,
    telemetry: Telemetry = .{},
    policy: Policy = .{},
    last_poll_ns: u64 = 0,

    pub fn init() Governor {
        var g: Governor = .{};
        g.findHeatpipePath();
        return g;
    }

    fn findHeatpipePath(g: *Governor) void {
        var idx: u32 = 0;
        while (idx < 16) : (idx += 1) {
            var name_path_buf: [64]u8 = undefined;
            const name_path = std.fmt.bufPrint(&name_path_buf, "/sys/class/hwmon/hwmon{d}/name\x00", .{idx}) catch continue;
            var content: [64]u8 = undefined;
            const got = readSmallFile(@ptrCast(name_path.ptr), &content) orelse continue;
            const trimmed = std.mem.trim(u8, got, " \t\r\n");
            if (std.mem.eql(u8, trimmed, "macsmc_hwmon")) {
                const p = std.fmt.bufPrint(&g.heatpipe_path, "/sys/class/hwmon/hwmon{d}/power3_input\x00", .{idx}) catch return;
                g.heatpipe_path_len = p.len - 1;
                return;
            }
        }
    }

    pub fn sample(g: *Governor, now_ns: u64) void {
        var t: Telemetry = .{};
        var buf: [4096]u8 = undefined;
        if (readSmallFile("/proc/meminfo", &buf)) |s| {
            if (parseMemAvailable(s)) |bytes| t.mem_available_bytes = bytes;
        }
        if (readSmallFile("/proc/pressure/memory", &buf)) |s| {
            const psi = parsePsi(s);
            t.psi_some_avg10_pct100 = psi.some;
            t.psi_full_avg10_pct100 = psi.full;
        }
        if (readSmallFile("/sys/class/power_supply/macsmc-battery/status", &buf)) |s| {
            t.on_battery = std.mem.eql(u8, std.mem.trim(u8, s, " \t\r\n"), "Discharging");
        }
        if (readSmallFile("/sys/class/power_supply/macsmc-battery/capacity", &buf)) |s| {
            const trimmed = std.mem.trim(u8, s, " \t\r\n");
            t.battery_pct = std.fmt.parseInt(u8, trimmed, 10) catch 100;
        }
        if (g.heatpipe_path_len > 0) {
            if (readSmallFile(@ptrCast(&g.heatpipe_path), &buf)) |s| {
                const trimmed = std.mem.trim(u8, s, " \t\r\n");
                // hwmon power*_input is in microwatts; convert to milliwatts.
                const uw = std.fmt.parseInt(i64, trimmed, 10) catch 0;
                t.heatpipe_mw = if (uw > 0) @intCast(@min(@divTrunc(uw, 1000), std.math.maxInt(u32))) else 0;
            }
        }
        g.telemetry = t;
        g.policy = evaluate(t);
        g.last_poll_ns = now_ns;
    }

    pub fn pollIfDue(g: *Governor, now_ns: u64) bool {
        if (g.last_poll_ns != 0 and now_ns - g.last_poll_ns < poll_interval_ns) return false;
        g.sample(now_ns);
        return true;
    }
};

fn readSmallFile(path: [*:0]const u8, buf: []u8) ?[]const u8 {
    const rc = linux.open(path, .{ .ACCMODE = .RDONLY, .CLOEXEC = true }, 0);
    if (linux.errno(rc) != .SUCCESS) return null;
    const fd: linux.fd_t = @intCast(rc);
    defer _ = linux.close(fd);
    var total: usize = 0;
    while (total < buf.len) {
        const n = linux.read(fd, buf[total..].ptr, buf.len - total);
        switch (linux.errno(n)) {
            .SUCCESS => {
                if (n == 0) break;
                total += n;
            },
            .INTR => continue,
            else => return null,
        }
    }
    return buf[0..total];
}

pub fn parseMemAvailable(text: []const u8) ?u64 {
    var it = std.mem.splitScalar(u8, text, '\n');
    while (it.next()) |line| {
        if (!std.mem.startsWith(u8, line, "MemAvailable:")) continue;
        const rest = std.mem.trimStart(u8, line["MemAvailable:".len..], " \t");
        var tok = std.mem.tokenizeAny(u8, rest, " \t");
        const num = tok.next() orelse return null;
        const kb = std.fmt.parseInt(u64, num, 10) catch return null;
        return kb * 1024;
    }
    return null;
}

pub fn parsePsiAvg10Pct100(line: []const u8) ?u32 {
    const marker = "avg10=";
    const pos = std.mem.indexOf(u8, line, marker) orelse return null;
    const start = pos + marker.len;
    const rest = line[start..];
    var end: usize = 0;
    while (end < rest.len and rest[end] != ' ' and rest[end] != '\t' and rest[end] != '\n') : (end += 1) {}
    const val = rest[0..end];
    if (std.mem.indexOfScalar(u8, val, '.')) |dot| {
        const whole = std.fmt.parseInt(u32, val[0..dot], 10) catch return null;
        const frac_s = val[dot + 1 ..];
        var frac: u32 = 0;
        if (frac_s.len >= 1) frac += (@as(u32, frac_s[0] - '0')) * 10;
        if (frac_s.len >= 2) frac += @as(u32, frac_s[1] - '0');
        return whole * 100 + frac;
    }
    const whole = std.fmt.parseInt(u32, val, 10) catch return null;
    return whole * 100;
}

pub fn parsePsi(text: []const u8) struct { some: u32, full: u32 } {
    var some: u32 = 0;
    var full: u32 = 0;
    var it = std.mem.splitScalar(u8, text, '\n');
    while (it.next()) |line| {
        if (std.mem.startsWith(u8, line, "some ")) {
            some = parsePsiAvg10Pct100(line) orelse 0;
        } else if (std.mem.startsWith(u8, line, "full ")) {
            full = parsePsiAvg10Pct100(line) orelse 0;
        }
    }
    return .{ .some = some, .full = full };
}

test "parseMemAvailable parses /proc/meminfo" {
    const sample =
        \\MemTotal:       16025728 kB
        \\MemFree:         2048000 kB
        \\MemAvailable:    8969408 kB
        \\Buffers:          123456 kB
        \\
    ;
    try std.testing.expectEqual(@as(?u64, 8969408 * 1024), parseMemAvailable(sample));
    try std.testing.expectEqual(@as(?u64, null), parseMemAvailable("MemTotal: 100 kB\n"));
}

test "parsePsi parses /proc/pressure/memory" {
    const sample =
        \\some avg10=6.25 avg60=1.50 avg300=0.40 total=17121378
        \\full avg10=12.05 avg60=2.00 avg300=0.10 total=13444778
        \\
    ;
    const psi = parsePsi(sample);
    try std.testing.expectEqual(@as(u32, 625), psi.some);
    try std.testing.expectEqual(@as(u32, 1205), psi.full);
}

test "promoteToResident never pins past the cap or into pressure, and is monotone in free memory" {
    // Replay a failure with `zig build test -- --seed N` (zig's test runner seed).
    const seed: u64 = std.testing.random_seed;
    var prng = std.Random.DefaultPrng.init(seed);
    const r = prng.random();
    const gib: u64 = 1024 * 1024 * 1024;
    errdefer std.debug.print("promoteToResident property failed, seed {d}\n", .{seed});
    var promoted: u32 = 0;
    var streamed_while_calm: u32 = 0;
    for (0..20_000) |_| {
        // Swarm: each case picks which dimension is near a boundary.
        const avail = if (r.boolean()) r.uintAtMost(u64, 16 * gib) else promote_headroom_bytes + r.uintAtMost(u64, 2 * gib);
        const full = r.uintAtMost(u64, 2 * gib);
        const cap = if (r.uintLessThan(u8, 4) == 0) 0 else r.uintAtMost(u64, 3 * gib);
        const pinned = r.uintAtMost(u64, cap +| gib);
        const psi_full: u32 = if (r.uintLessThan(u8, 4) == 0) r.uintAtMost(u32, 3000) else 0;
        const pressure = evaluate(.{ .mem_available_bytes = avail, .psi_full_avg10_pct100 = psi_full }).mem_pressure;
        const p = promoteToResident(avail, pressure, pinned, full, cap);
        if (!p and !pressure) streamed_while_calm += 1;
        if (p) {
            promoted += 1;
            try std.testing.expect(!pressure);
            try std.testing.expect(pinned + full <= cap);
            // After pinning, the governor must still see no memory pressure.
            try std.testing.expect(!evaluate(.{ .mem_available_bytes = avail - full, .psi_full_avg10_pct100 = psi_full }).mem_pressure);
            // More free memory or fewer pinned bytes never turns promotion off.
            try std.testing.expect(promoteToResident(avail +| r.uintAtMost(u64, gib), false, pinned, full, cap));
            try std.testing.expect(promoteToResident(avail, false, pinned - r.uintAtMost(u64, pinned), full, cap));
        }
    }
    // Reach: both outcomes occur without pressure (cap and headroom both bind).
    try std.testing.expect(promoted > 1000 and streamed_while_calm > 1000);
}

test "governor policy thresholds match design envelope" {
    // Healthy AC machine
    const ok = evaluate(.{ .mem_available_bytes = 6 * 1024 * 1024 * 1024, .heatpipe_mw = 4000, .battery_pct = 85, .on_battery = false });
    try std.testing.expect(!ok.mem_pressure);
    try std.testing.expect(!ok.p3_paused);
    try std.testing.expect(!ok.ttl_halved);

    // Low MemAvailable (< 2.2 GiB) triggers mem_pressure + pauses P3
    const low_mem = evaluate(.{ .mem_available_bytes = 2000 * 1024 * 1024 });
    try std.testing.expect(low_mem.mem_pressure);
    try std.testing.expect(low_mem.p3_paused);

    // PSI full > 10% triggers mem_pressure
    const psi_full = evaluate(.{ .psi_full_avg10_pct100 = 1001 });
    try std.testing.expect(psi_full.mem_pressure);
    try std.testing.expect(psi_full.p3_paused);

    // PSI some > 5% pauses P3 without full mem_pressure
    const psi_some = evaluate(.{ .psi_some_avg10_pct100 = 501 });
    try std.testing.expect(!psi_some.mem_pressure);
    try std.testing.expect(psi_some.p3_paused);

    // Heatpipe > 12 W pauses P3 and halves TTLs
    const hot = evaluate(.{ .heatpipe_mw = 12_500 });
    try std.testing.expect(!hot.mem_pressure);
    try std.testing.expect(hot.p3_paused);
    try std.testing.expect(hot.ttl_halved);

    // Battery discharging < 20% pauses P3 and halves TTLs
    const low_batt = evaluate(.{ .on_battery = true, .battery_pct = 19 });
    try std.testing.expect(!low_batt.mem_pressure);
    try std.testing.expect(low_batt.p3_paused);
    try std.testing.expect(low_batt.ttl_halved);

    // Battery discharging >= 20% halves TTLs but does not pause P3
    const ok_batt = evaluate(.{ .on_battery = true, .battery_pct = 60 });
    try std.testing.expect(!ok_batt.p3_paused);
    try std.testing.expect(ok_batt.ttl_halved);
}
