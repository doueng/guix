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

    const now = monoNs();
    var out: [4096]u8 = undefined;
    var len: usize = 0;
    const emit = struct {
        fn f(buf: []u8, l: *usize, comptime fmt: []const u8, args: anytype) void {
            const s = std.fmt.bufPrint(buf[l.*..], fmt, args) catch return;
            l.* += s.len;
        }
    }.f;

    if (as_json) {
        emit(&out, &len, "{{\"state\":\"{s}\",\"switch-all\":\"{s}\",\"nr-rejected\":\"{s}\",\"enable-seq\":\"{s}\"", .{
            state, switch_all, nr_rejected, enable_seq,
        });
        if (policy_opt) |pol| {
            const reg_name = if (pol.regime <= 3) @as(abi.Regime, @enumFromInt(pol.regime)).name() else "unknown";
            var age_buf: [24]u8 = undefined;
            const age_ms = ageText(&age_buf, pol.updated_ns, now, "null");
            emit(&out, &len, ",\"policy\":{{\"regime\":\"{s}\",\"batch-slice-us\":{d},\"allow-p-spill\":{},\"pinned\":{},\"age-ms\":{s}}}", .{
                reg_name,
                pol.batch_slice_us,
                pol.allow_p_spill != 0,
                (pol.flags & abi.policy_flag_pinned) != 0,
                age_ms,
            });
        }
        if (focus_opt) |f| {
            var age_buf: [24]u8 = undefined;
            const age_ms = ageText(&age_buf, f.frame_start_ns, now, "null");
            emit(&out, &len, ",\"focus\":{{\"compositor-tgid\":{d},\"focused-tgid\":{d},\"refresh-mhz\":{d},\"animating\":{},\"age-ms\":{s}}}", .{
                f.compositor_tgid,
                f.focused_tgid,
                f.refresh_mhz,
                (f.flags & abi.focus_flag_animating) != 0,
                age_ms,
            });
        }
        if (stats_opt) |st| {
            emit(&out, &len, ",\"stats\":{{\"rt\":{d},\"compositor\":{d},\"focused\":{d},\"normal\":{d},\"batch-bg\":{d},\"direct-local\":{d},\"preempt-kicks\":{d},\"starve-boosts\":{d},\"p-spills\":{d},\"affinity-fallbacks\":{d}}}", .{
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
        if (class_cnt) |cc| emit(&out, &len, ",\"class-map-entries\":{d}", .{cc});
        if (cgroup_cnt) |gc| emit(&out, &len, ",\"cgroup-map-entries\":{d}", .{gc});
        emit(&out, &len, "}}\n", .{});
    } else {
        emit(&out, &len, "{{:state \"{s}\" :switch-all \"{s}\" :nr-rejected \"{s}\" :enable-seq \"{s}\"", .{
            state, switch_all, nr_rejected, enable_seq,
        });
        if (policy_opt) |pol| {
            const reg_name = if (pol.regime <= 3) @as(abi.Regime, @enumFromInt(pol.regime)).name() else "unknown";
            var age_buf: [24]u8 = undefined;
            const age_ms = ageText(&age_buf, pol.updated_ns, now, "nil");
            emit(&out, &len, "\n :policy {{:regime :{s} :batch-slice-us {d} :allow-p-spill? {} :pinned? {} :age-ms {s}}}", .{
                reg_name,
                pol.batch_slice_us,
                pol.allow_p_spill != 0,
                (pol.flags & abi.policy_flag_pinned) != 0,
                age_ms,
            });
        }
        if (focus_opt) |f| {
            var age_buf: [24]u8 = undefined;
            const age_ms = ageText(&age_buf, f.frame_start_ns, now, "nil");
            emit(&out, &len, "\n :focus  {{:compositor-tgid {d} :focused-tgid {d} :refresh-mhz {d} :animating? {} :age-ms {s}}}", .{
                f.compositor_tgid,
                f.focused_tgid,
                f.refresh_mhz,
                (f.flags & abi.focus_flag_animating) != 0,
                age_ms,
            });
        }
        if (stats_opt) |st| {
            emit(&out, &len, "\n :stats  {{:dispatches {{:rt {d} :compositor {d} :focused {d} :normal {d} :batch-bg {d}}}\n           :direct-local {d} :preempt-kicks {d} :starve-boosts {d} :p-spills {d} :affinity-fallbacks {d}\n           :wake-lat-buckets [{d} {d} {d} {d} {d} {d} {d} {d}]}}", .{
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
        if (class_cnt) |cc| emit(&out, &len, "\n :class-map-entries {d}", .{cc});
        if (cgroup_cnt) |gc| emit(&out, &len, " :cgroup-map-entries {d}", .{gc});
        emit(&out, &len, "}}\n", .{});
    }

    writeAll(1, out[0..len]);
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
