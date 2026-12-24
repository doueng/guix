// j313-schedctl: Inspect and control the live J313 sched_ext BPF scheduler.
//
// Zero libbpf dependency — uses raw BPF syscalls and BPF_F_MMAPABLE maps.
// Commands:
//   j313-schedctl status [--json] [--pin-dir PATH]
//   j313-schedctl regime <cool-ac|cool-bat|warm|hot|auto> [--pin-dir PATH]
//   j313-schedctl abi-check
const std = @import("std");
const linux = std.os.linux;
const abi = @import("abi.zig");

fn writeAll(fd: i32, s: []const u8) void {
    var off: usize = 0;
    while (off < s.len) {
        const rc = linux.write(fd, s[off..].ptr, s.len - off);
        if (linux.errno(rc) != .SUCCESS or rc == 0) return;
        off += rc;
    }
}

fn readSysfs(path: [*:0]const u8, buf: []u8) []const u8 {
    const rc = linux.open(path, .{ .ACCMODE = .RDONLY, .CLOEXEC = true }, 0);
    if (linux.errno(rc) != .SUCCESS) return "";
    const fd: i32 = @intCast(rc);
    defer _ = linux.close(fd);
    const n = linux.read(fd, buf.ptr, buf.len);
    if (linux.errno(n) != .SUCCESS) return "";
    return std.mem.trim(u8, buf[0..n], " \r\n\t");
}

fn monoNs() u64 {
    var ts: linux.timespec = undefined;
    _ = linux.clock_gettime(.MONOTONIC, &ts);
    return @as(u64, @intCast(ts.sec)) * 1_000_000_000 + @as(u64, @intCast(ts.nsec));
}

fn countMapEntries(path: [*:0]const u8, comptime KeyT: type) ?u32 {
    const fd = abi.bpfObjGet(path, abi.BPF_F_RDONLY) orelse return null;
    defer _ = linux.close(fd);
    var cur: KeyT = undefined;
    var next: KeyT = undefined;
    var has_cur = false;
    var count: u32 = 0;
    while (count < 4096) : (count += 1) {
        if (!abi.bpfMapGetNextKey(fd, if (has_cur) &cur else null, &next)) break;
        cur = next;
        has_cur = true;
    }
    return count;
}

fn readTotalStats(path: [*:0]const u8) ?abi.StatsMap {
    const fd = abi.bpfObjGet(path, abi.BPF_F_RDONLY) orelse return null;
    defer _ = linux.close(fd);
    // Support up to 64 possible CPUs (J313 has 8).
    var per_cpu: [64]abi.StatsMap = @splat(.{});
    var zero: u32 = 0;
    if (!abi.bpfMapLookup(fd, &zero, &per_cpu[0])) return null;
    var total: abi.StatsMap = .{};
    for (0..8) |i| total.add(per_cpu[i]);
    return total;
}

fn regimeFromName(s: []const u8) ?abi.Regime {
    if (std.mem.eql(u8, s, "cool-ac")) return .cool_ac;
    if (std.mem.eql(u8, s, "cool-bat")) return .cool_bat;
    if (std.mem.eql(u8, s, "warm")) return .warm;
    if (std.mem.eql(u8, s, "hot") or std.mem.eql(u8, s, "hot-stress")) return .hot_stress;
    return null;
}

/// Milliseconds since stamp_ns, or `none` when the writer never stamped the
/// map (stamp 0): a never-written map must not read as fresh.
fn ageText(buf: *[24]u8, stamp_ns: u64, now: u64, none: []const u8) []const u8 {
    if (stamp_ns == 0) return none;
    const ms = if (now >= stamp_ns) (now - stamp_ns) / 1_000_000 else 0;
    return std.fmt.bufPrint(buf, "{d}", .{ms}) catch none;
}

const Status = struct {
    state: []const u8 = "",
    switch_all: []const u8 = "",
    nr_rejected: []const u8 = "",
    enable_seq: []const u8 = "",
    policy: ?abi.PolicyMap = null,
    focus: ?abi.FocusMap = null,
    stats: ?abi.StatsMap = null,
    class_entries: ?u32 = null,
    cgroup_entries: ?u32 = null,
};

fn cmdStatus(pin_dir: []const u8, as_json: bool) void {
    var s1: [64]u8 = undefined;
    var s2: [32]u8 = undefined;
    var s3: [32]u8 = undefined;
    var s4: [32]u8 = undefined;
    const state = readSysfs("/sys/kernel/sched_ext/state", &s1);
    const switch_all = readSysfs("/sys/kernel/sched_ext/switch_all", &s2);
    const nr_rejected = readSysfs("/sys/kernel/sched_ext/nr_rejected", &s3);
    const enable_seq = readSysfs("/sys/kernel/sched_ext/enable_seq", &s4);

    var pbuf: [512]u8 = undefined;
    var focus_opt: ?abi.FocusMap = null;
    if (std.fmt.bufPrintSentinel(&pbuf, "{s}/focus_map", .{pin_dir}, 0) catch null) |fp| {
        if (abi.MappedPage(abi.FocusMap).open(fp, false)) |m| {
            var mm = m;
            defer mm.close();
            if (mm.ptr) |ptr| focus_opt = ptr.snapshot();
        }
    }

    var policy_opt: ?abi.PolicyMap = null;
    if (std.fmt.bufPrintSentinel(&pbuf, "{s}/policy_map", .{pin_dir}, 0) catch null) |pp| {
        if (abi.MappedPage(abi.PolicyMap).open(pp, false)) |m| {
            var mm = m;
            defer mm.close();
            if (mm.ptr) |ptr| policy_opt = ptr.snapshot();
        }
    }

    var stats_opt: ?abi.StatsMap = null;
    if (std.fmt.bufPrintSentinel(&pbuf, "{s}/stats_map", .{pin_dir}, 0) catch null) |sp| {
        stats_opt = readTotalStats(sp);
    }

    const class_cnt = if (std.fmt.bufPrintSentinel(&pbuf, "{s}/class_map", .{pin_dir}, 0) catch null) |cp|
        countMapEntries(cp, u32)
    else
        null;
    const cgroup_cnt = if (std.fmt.bufPrintSentinel(&pbuf, "{s}/cgroup_map", .{pin_dir}, 0) catch null) |gp|
        countMapEntries(gp, u64)
    else
        null;

    var out: [4096]u8 = undefined;
    writeAll(1, renderStatus(&out, .{
        .state = state,
        .switch_all = switch_all,
        .nr_rejected = nr_rejected,
        .enable_seq = enable_seq,
        .policy = policy_opt,
        .focus = focus_opt,
        .stats = stats_opt,
        .class_entries = class_cnt,
        .cgroup_entries = cgroup_cnt,
    }, monoNs(), as_json));
}

fn renderStatus(out: []u8, s: Status, now: u64, as_json: bool) []const u8 {
    var len: usize = 0;
    const emit = struct {
        fn f(buf: []u8, l: *usize, comptime fmt: []const u8, args: anytype) void {
            const text = std.fmt.bufPrint(buf[l.*..], fmt, args) catch return;
            l.* += text.len;
        }
    }.f;

    if (as_json) {
        emit(out, &len, "{{\"state\":\"{s}\",\"switch-all\":\"{s}\",\"nr-rejected\":\"{s}\",\"enable-seq\":\"{s}\"", .{
            s.state, s.switch_all, s.nr_rejected, s.enable_seq,
        });
        if (s.policy) |pol| {
            const reg_name = if (pol.regime <= 3) @as(abi.Regime, @enumFromInt(pol.regime)).name() else "unknown";
            var age_buf: [24]u8 = undefined;
            const age_ms = ageText(&age_buf, pol.updated_ns, now, "null");
            emit(out, &len, ",\"policy\":{{\"regime\":\"{s}\",\"batch-slice-us\":{d},\"allow-p-spill\":{},\"pinned\":{},\"p-cap-hint\":{d},\"e-cap-hint\":{d},\"age-ms\":{s}}}", .{
                reg_name,
                pol.batch_slice_us,
                pol.allow_p_spill != 0,
                (pol.flags & abi.policy_flag_pinned) != 0,
                pol.p_cap_hint,
                pol.e_cap_hint,
                age_ms,
            });
        }
        if (s.focus) |f| {
            var age_buf: [24]u8 = undefined;
            const age_ms = ageText(&age_buf, f.frame_start_ns, now, "null");
            emit(out, &len, ",\"focus\":{{\"compositor-tgid\":{d},\"focused-tgid\":{d},\"focused-aux-tgid\":{d},\"refresh-mhz\":{d},\"animating\":{},\"age-ms\":{s}}}", .{
                f.compositor_tgid,
                f.focused_tgid,
                f.focused_aux_tgid,
                f.refresh_mhz,
                (f.flags & abi.focus_flag_animating) != 0,
                age_ms,
            });
        }
        if (s.stats) |st| {
            emit(out, &len, ",\"stats\":{{\"rt\":{d},\"compositor\":{d},\"focused\":{d},\"normal\":{d},\"batch-bg\":{d},\"direct-local\":{d},\"preempt-kicks\":{d},\"starve-boosts\":{d},\"p-spills\":{d},\"affinity-fallbacks\":{d}}}", .{
                st.dispatches[0],
                st.dispatches[1],
                st.dispatches[2],
                st.dispatches[3],
                st.dispatches[4],
                st.direct_local,
                st.preempt_kicks,
                st.starve_boosts,
                st.p_spills,
                st.affinity_fallbacks,
            });
        }
        if (s.class_entries) |cc| emit(out, &len, ",\"class-map-entries\":{d}", .{cc});
        if (s.cgroup_entries) |gc| emit(out, &len, ",\"cgroup-map-entries\":{d}", .{gc});
        emit(out, &len, "}}\n", .{});
    } else {
        emit(out, &len, "{{:state \"{s}\" :switch-all \"{s}\" :nr-rejected \"{s}\" :enable-seq \"{s}\"", .{
            s.state, s.switch_all, s.nr_rejected, s.enable_seq,
        });
        if (s.policy) |pol| {
            const reg_name = if (pol.regime <= 3) @as(abi.Regime, @enumFromInt(pol.regime)).name() else "unknown";
            var age_buf: [24]u8 = undefined;
            const age_ms = ageText(&age_buf, pol.updated_ns, now, "nil");
            emit(out, &len, "\n :policy {{:regime :{s} :batch-slice-us {d} :allow-p-spill? {} :pinned? {} :p-cap-hint {d} :e-cap-hint {d} :age-ms {s}}}", .{
                reg_name,
                pol.batch_slice_us,
                pol.allow_p_spill != 0,
                (pol.flags & abi.policy_flag_pinned) != 0,
                pol.p_cap_hint,
                pol.e_cap_hint,
                age_ms,
            });
        }
        if (s.focus) |f| {
            var age_buf: [24]u8 = undefined;
            const age_ms = ageText(&age_buf, f.frame_start_ns, now, "nil");
            emit(out, &len, "\n :focus  {{:compositor-tgid {d} :focused-tgid {d} :focused-aux-tgid {d} :refresh-mhz {d} :animating? {} :age-ms {s}}}", .{
                f.compositor_tgid,
                f.focused_tgid,
                f.focused_aux_tgid,
                f.refresh_mhz,
                (f.flags & abi.focus_flag_animating) != 0,
                age_ms,
            });
        }
        if (s.stats) |st| {
            emit(out, &len, "\n :stats  {{:dispatches {{:rt {d} :compositor {d} :focused {d} :normal {d} :batch-bg {d}}}\n           :direct-local {d} :preempt-kicks {d} :starve-boosts {d} :p-spills {d} :affinity-fallbacks {d}\n           :wake-lat-buckets [{d} {d} {d} {d} {d} {d} {d} {d}]}}", .{
                st.dispatches[0],
                st.dispatches[1],
                st.dispatches[2],
                st.dispatches[3],
                st.dispatches[4],
                st.direct_local,
                st.preempt_kicks,
                st.starve_boosts,
                st.p_spills,
                st.affinity_fallbacks,
                st.wake_lat_buckets[0],
                st.wake_lat_buckets[1],
                st.wake_lat_buckets[2],
                st.wake_lat_buckets[3],
                st.wake_lat_buckets[4],
                st.wake_lat_buckets[5],
                st.wake_lat_buckets[6],
                st.wake_lat_buckets[7],
            });
        }
        if (s.class_entries) |cc| emit(out, &len, "\n :class-map-entries {d}", .{cc});
        if (s.cgroup_entries) |gc| emit(out, &len, " :cgroup-map-entries {d}", .{gc});
        emit(out, &len, "}}\n", .{});
    }

    return out[0..len];
}

fn cmdRegime(pin_dir: []const u8, arg: []const u8) !void {
    var pbuf: [512]u8 = undefined;
    const pp = std.fmt.bufPrintSentinel(&pbuf, "{s}/policy_map", .{pin_dir}, 0) catch return error.PathTooLong;
    var page = abi.MappedPage(abi.PolicyMap).open(pp, true) orelse {
        writeAll(2, "j313-schedctl: cannot open policy_map (is j313-schedd running?)\n");
        linux.exit_group(1);
    };
    defer page.close();
    const ptr = page.ptr orelse return error.MmapFailed;

    if (std.mem.eql(u8, arg, "auto")) {
        var next = ptr.snapshot();
        next.flags &= ~abi.policy_flag_pinned;
        next.updated_ns = monoNs();
        ptr.publish(next);
        writeAll(1, "{:regime :auto :pinned? false}\n");
        return;
    }

    const reg = regimeFromName(arg) orelse {
        writeAll(2, "j313-schedctl: regime must be cool-ac | cool-bat | warm | hot | auto\n");
        linux.exit_group(2);
    };
    ptr.publish(.{
        .regime = @intFromEnum(reg),
        .batch_slice_us = reg.defaultSliceUs(),
        .allow_p_spill = reg.allowPSpill(),
        .flags = abi.policy_flag_pinned,
        .updated_ns = monoNs(),
        .e_cap_hint = reg.eCapHint(),
    });
    var buf: [128]u8 = undefined;
    const msg = std.fmt.bufPrint(&buf, "{{:regime :{s} :batch-slice-us {d} :allow-p-spill? {} :pinned? true}}\n", .{
        reg.name(), reg.defaultSliceUs(), reg.allowPSpill() != 0,
    }) catch return;
    writeAll(1, msg);
}

fn cmdAbiCheck() void {
    var buf: [256]u8 = undefined;
    const msg = std.fmt.bufPrint(&buf, "{{:focus-bytes {d} :policy-bytes {d} :stats-bytes {d} :exit-bytes {d} :page-size {d}}}\n", .{
        @sizeOf(abi.FocusMap),
        @sizeOf(abi.PolicyMap),
        @sizeOf(abi.StatsMap),
        @sizeOf(abi.ExitState),
        abi.page_size,
    }) catch return;
    writeAll(1, msg);
}

pub fn main(init: std.process.Init.Minimal) !void {
    var it = std.process.Args.Iterator.init(init.args);
    _ = it.skip();
    const cmd = it.next() orelse "status";
    var pin_dir: []const u8 = abi.pin_dir_default;
    var as_json = false;
    var pos_arg: ?[]const u8 = null;

    while (it.next()) |a| {
        if (std.mem.eql(u8, a, "--json")) {
            as_json = true;
        } else if (std.mem.eql(u8, a, "--pin-dir")) {
            pin_dir = it.next() orelse {
                writeAll(2, "j313-schedctl: --pin-dir needs a path\n");
                linux.exit_group(2);
            };
        } else if (pos_arg == null) {
            pos_arg = a;
        } else {
            writeAll(2, "usage: j313-schedctl [status [--json] | regime <cool-ac|cool-bat|warm|hot|auto> | abi-check]\n");
            linux.exit_group(2);
        }
    }

    if (std.mem.eql(u8, cmd, "status")) {
        cmdStatus(pin_dir, as_json);
    } else if (std.mem.eql(u8, cmd, "regime")) {
        const arg = pos_arg orelse {
            writeAll(2, "usage: j313-schedctl regime <cool-ac|cool-bat|warm|hot|auto>\n");
            linux.exit_group(2);
        };
        try cmdRegime(pin_dir, arg);
    } else if (std.mem.eql(u8, cmd, "abi-check")) {
        cmdAbiCheck();
    } else {
        writeAll(2, "usage: j313-schedctl [status [--json] | regime <cool-ac|cool-bat|warm|hot|auto> | abi-check]\n");
        linux.exit_group(2);
    }
}

test "regime name parser" {
    const t = std.testing;
    try t.expectEqual(abi.Regime.cool_ac, regimeFromName("cool-ac").?);
    try t.expectEqual(abi.Regime.cool_bat, regimeFromName("cool-bat").?);
    try t.expectEqual(abi.Regime.warm, regimeFromName("warm").?);
    try t.expectEqual(abi.Regime.hot_stress, regimeFromName("hot").?);
    try t.expectEqual(@as(?abi.Regime, null), regimeFromName("bogus"));
}

/// The number `field` holds in `section` (:policy, :focus) of an EDN status.
fn ednInt(text: []const u8, section: []const u8, field: []const u8) !u64 {
    const from = std.mem.indexOf(u8, text, section) orelse return error.NoSection;
    const end = std.mem.indexOfScalarPos(u8, text, from, '}') orelse return error.NoSection;
    var it = std.mem.tokenizeAny(u8, text[from..end], " {");
    while (it.next()) |tok| {
        if (std.mem.eql(u8, tok, field)) return std.fmt.parseInt(u64, it.next() orelse return error.NoValue, 10);
    }
    return error.NoField;
}

test "status prints the policy and focus maps' numbers, in EDN and in JSON" {
    const t = std.testing;
    const Field = struct { json: []const u8, edn: []const u8, want: u64 };
    var absent: u32 = 0;
    var both: u32 = 0;
    for (0..500) |seed| {
        errdefer std.debug.print("ctl status: seed {d}\n", .{seed});
        var prng = std.Random.DefaultPrng.init(seed);
        const r = prng.random();
        const draw = struct {
            fn f(rnd: std.Random) u32 {
                const menu = [_]u32{ 0, 1, 640, 1024, std.math.maxInt(u32) };
                return if (rnd.boolean()) menu[rnd.uintLessThan(usize, menu.len)] else rnd.int(u32);
            }
        }.f;
        const pol: abi.PolicyMap = .{
            .regime = r.uintAtMost(u32, 5),
            .batch_slice_us = draw(r),
            .p_cap_hint = draw(r),
            .e_cap_hint = draw(r),
            .flags = draw(r),
            .updated_ns = r.int(u64),
        };
        const foc: abi.FocusMap = .{
            .compositor_tgid = draw(r),
            .focused_tgid = draw(r),
            .focused_aux_tgid = draw(r),
            .refresh_mhz = draw(r),
            .flags = draw(r),
            .frame_start_ns = r.int(u64),
        };
        const has_policy = r.uintLessThan(u8, 4) != 0;
        const has_focus = r.uintLessThan(u8, 4) != 0;
        const status: Status = .{
            .state = "enabled",
            .policy = if (has_policy) pol else null,
            .focus = if (has_focus) foc else null,
            // The widest counters: a status cut short by its buffer would not parse.
            .stats = .{ .dispatches = @splat(std.math.maxInt(u64)), .wake_lat_buckets = @splat(std.math.maxInt(u64)) },
            .class_entries = draw(r),
        };
        const now = r.int(u64);
        var edn_buf: [4096]u8 = undefined;
        var json_buf: [4096]u8 = undefined;
        const edn = renderStatus(&edn_buf, status, now, false);
        const json = renderStatus(&json_buf, status, now, true);
        const parsed = try std.json.parseFromSlice(std.json.Value, t.allocator, json, .{});
        defer parsed.deinit();
        const root = parsed.value.object;

        const sections = [_]struct { name: []const u8, edn: []const u8, there: bool, fields: []const Field }{
            .{ .name = "policy", .edn = ":policy", .there = has_policy, .fields = &.{
                .{ .json = "batch-slice-us", .edn = ":batch-slice-us", .want = pol.batch_slice_us },
                .{ .json = "p-cap-hint", .edn = ":p-cap-hint", .want = pol.p_cap_hint },
                .{ .json = "e-cap-hint", .edn = ":e-cap-hint", .want = pol.e_cap_hint },
            } },
            .{ .name = "focus", .edn = ":focus ", .there = has_focus, .fields = &.{
                .{ .json = "compositor-tgid", .edn = ":compositor-tgid", .want = foc.compositor_tgid },
                .{ .json = "focused-tgid", .edn = ":focused-tgid", .want = foc.focused_tgid },
                .{ .json = "focused-aux-tgid", .edn = ":focused-aux-tgid", .want = foc.focused_aux_tgid },
                .{ .json = "refresh-mhz", .edn = ":refresh-mhz", .want = foc.refresh_mhz },
            } },
        };
        for (sections) |s| {
            if (!s.there) {
                absent += 1;
                try t.expect(root.get(s.name) == null);
                try t.expect(std.mem.indexOf(u8, edn, s.edn) == null);
                continue;
            }
            for (s.fields) |f| {
                try t.expectEqual(@as(i64, @intCast(f.want)), root.get(s.name).?.object.get(f.json).?.integer);
                try t.expectEqual(f.want, try ednInt(edn, s.edn, f.edn));
            }
        }
        if (has_policy and has_focus) both += 1;
        try t.expect(std.mem.endsWith(u8, edn, "}\n"));
    }
    // The seeds are fixed, so these cannot miss at random.
    try t.expect(absent > 0 and both > 0);
}
