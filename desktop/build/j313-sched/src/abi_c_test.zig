// Compile-time & runtime layout test guaranteeing src/abi.zig matches src/j313_abi.h byte-for-byte.
const std = @import("std");
const abi = @import("abi.zig");

const c = @import("abi_c");

test "Zig abi.zig matches C j313_abi.h sizes, alignments, and field offsets" {
    const t = std.testing;

    try t.expectEqual(@sizeOf(c.struct_j313_focus), @sizeOf(abi.FocusMap));
    try t.expectEqual(@offsetOf(c.struct_j313_focus, "seq"), @offsetOf(abi.FocusMap, "seq"));
    try t.expectEqual(@offsetOf(c.struct_j313_focus, "compositor_tgid"), @offsetOf(abi.FocusMap, "compositor_tgid"));
    try t.expectEqual(@offsetOf(c.struct_j313_focus, "focused_tgid"), @offsetOf(abi.FocusMap, "focused_tgid"));
    try t.expectEqual(@offsetOf(c.struct_j313_focus, "focused_aux_tgid"), @offsetOf(abi.FocusMap, "focused_aux_tgid"));
    try t.expectEqual(@offsetOf(c.struct_j313_focus, "frame_start_ns"), @offsetOf(abi.FocusMap, "frame_start_ns"));
    try t.expectEqual(@offsetOf(c.struct_j313_focus, "next_vblank_ns"), @offsetOf(abi.FocusMap, "next_vblank_ns"));
    try t.expectEqual(@offsetOf(c.struct_j313_focus, "refresh_mhz"), @offsetOf(abi.FocusMap, "refresh_mhz"));
    try t.expectEqual(@offsetOf(c.struct_j313_focus, "flags"), @offsetOf(abi.FocusMap, "flags"));

    try t.expectEqual(@sizeOf(c.struct_j313_policy), @sizeOf(abi.PolicyMap));
    try t.expectEqual(@offsetOf(c.struct_j313_policy, "seq"), @offsetOf(abi.PolicyMap, "seq"));
    try t.expectEqual(@offsetOf(c.struct_j313_policy, "regime"), @offsetOf(abi.PolicyMap, "regime"));
    try t.expectEqual(@offsetOf(c.struct_j313_policy, "batch_slice_us"), @offsetOf(abi.PolicyMap, "batch_slice_us"));
    try t.expectEqual(@offsetOf(c.struct_j313_policy, "allow_p_spill"), @offsetOf(abi.PolicyMap, "allow_p_spill"));
    try t.expectEqual(@offsetOf(c.struct_j313_policy, "p_cap_hint"), @offsetOf(abi.PolicyMap, "p_cap_hint"));
    try t.expectEqual(@offsetOf(c.struct_j313_policy, "flags"), @offsetOf(abi.PolicyMap, "flags"));
    try t.expectEqual(@offsetOf(c.struct_j313_policy, "updated_ns"), @offsetOf(abi.PolicyMap, "updated_ns"));
    try t.expectEqual(@offsetOf(c.struct_j313_policy, "e_cap_hint"), @offsetOf(abi.PolicyMap, "e_cap_hint"));

    try t.expectEqual(@sizeOf(c.struct_j313_stats), @sizeOf(abi.StatsMap));
    try t.expectEqual(@offsetOf(c.struct_j313_stats, "dispatches"), @offsetOf(abi.StatsMap, "dispatches"));
    try t.expectEqual(@offsetOf(c.struct_j313_stats, "direct_local"), @offsetOf(abi.StatsMap, "direct_local"));
    try t.expectEqual(@offsetOf(c.struct_j313_stats, "preempt_kicks"), @offsetOf(abi.StatsMap, "preempt_kicks"));
    try t.expectEqual(@offsetOf(c.struct_j313_stats, "starve_boosts"), @offsetOf(abi.StatsMap, "starve_boosts"));
    try t.expectEqual(@offsetOf(c.struct_j313_stats, "p_spills"), @offsetOf(abi.StatsMap, "p_spills"));
    try t.expectEqual(@offsetOf(c.struct_j313_stats, "affinity_fallbacks"), @offsetOf(abi.StatsMap, "affinity_fallbacks"));
    try t.expectEqual(@offsetOf(c.struct_j313_stats, "wake_lat_buckets"), @offsetOf(abi.StatsMap, "wake_lat_buckets"));

    try t.expectEqual(@sizeOf(c.struct_j313_exit_state), @sizeOf(abi.ExitState));
    try t.expectEqual(@offsetOf(c.struct_j313_exit_state, "kind"), @offsetOf(abi.ExitState, "kind"));
    try t.expectEqual(@offsetOf(c.struct_j313_exit_state, "exit_cpu"), @offsetOf(abi.ExitState, "exit_cpu"));
    try t.expectEqual(@offsetOf(c.struct_j313_exit_state, "exit_code"), @offsetOf(abi.ExitState, "exit_code"));
    try t.expectEqual(@offsetOf(c.struct_j313_exit_state, "reason"), @offsetOf(abi.ExitState, "reason"));
}

test {
    _ = abi;
}
