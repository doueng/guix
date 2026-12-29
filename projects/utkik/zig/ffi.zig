//! C ABI over the Z3-verified utkik Malm core (malm/utkik_core.malm).
const std = @import("std");
const core = @import("utkik_core_malm");

pub const abi_version: u32 = 5;

pub const err_not_open: i32 = -1;
pub const err_stale_version: i32 = -2;
pub const err_owner_required: i32 = -3;
pub const err_approval_required: i32 = -4;
pub const err_invalid_action: i32 = -5;
pub const err_invalid_transition: i32 = -6;
pub const err_capability_missing: i32 = -7;
pub const err_provider_unavailable: i32 = -8;
pub const err_frozen: i32 = -9;
pub const err_step_budget_exceeded: i32 = -10;
pub const err_retry_budget_exceeded: i32 = -11;
pub const err_wall_time_exceeded: i32 = -12;
pub const err_bad_input: i32 = -100;

fn toEnum(comptime E: type, raw: u8) ?E {
    if (raw >= @typeInfo(E).@"enum".field_names.len) return null;
    return @enumFromInt(raw);
}

fn code(e: anytype) i32 {
    return @intFromEnum(e);
}

fn mapErr(e: anytype) i32 {
    return switch (e) {
        error.NotOpen => err_not_open,
        error.StaleVersion => err_stale_version,
        error.OwnerRequired => err_owner_required,
        error.ApprovalRequired => err_approval_required,
        error.InvalidAction => err_invalid_action,
        error.InvalidTransition => err_invalid_transition,
        error.CapabilityMissing => err_capability_missing,
        error.ProviderUnavailable => err_provider_unavailable,
        error.Frozen => err_frozen,
        error.StepBudgetExceeded => err_step_budget_exceeded,
        error.RetryBudgetExceeded => err_retry_budget_exceeded,
        error.WallTimeExceeded => err_wall_time_exceeded,
    };
}

pub export fn utkik_abi_version() u32 {
    return abi_version;
}

pub export fn utkik_classify_intent(
    targets_mission: bool,
    is_ops: bool,
    explicit_orchestrate: bool,
    explicit_spawn: bool,
) i32 {
    return code(core.classify_intent(.{
        .targets_mission = targets_mission,
        .is_ops = is_ops,
        .explicit_orchestrate = explicit_orchestrate,
        .explicit_spawn = explicit_spawn,
    }));
}

pub export fn utkik_effective_accept_mode(global_mode: u8, loop_mode: u8) i32 {
    const g = toEnum(core.AcceptMode, global_mode) orelse return err_bad_input;
    const l = toEnum(core.AcceptMode, loop_mode) orelse return err_bad_input;
    return code(core.effective_accept_mode(g, l));
}

pub export fn utkik_admit_signal(
    source_enabled: bool,
    actor_owner: bool,
    is_explicit: bool,
    accept_mode: u8,
    loop_accept_mode: u8,
    rule_matched: bool,
    frozen: bool,
    dedup_active: bool,
    cooldown_active: bool,
    daily_cap_hit: bool,
) i32 {
    const mode = toEnum(core.AcceptMode, accept_mode) orelse return err_bad_input;
    const lmode = toEnum(core.AcceptMode, loop_accept_mode) orelse return err_bad_input;
    return code(core.admit_signal(.{
        .source_enabled = source_enabled,
        .actor_owner = actor_owner,
        .is_explicit = is_explicit,
        .accept_mode = mode,
        .loop_accept_mode = lmode,
        .rule_matched = rule_matched,
        .frozen = frozen,
        .dedup_active = dedup_active,
        .cooldown_active = cooldown_active,
        .daily_cap_hit = daily_cap_hit,
    }));
}

pub export fn utkik_step_loop_guard(
    frozen: bool,
    step_count: u32,
    max_steps: u32,
    is_retry: bool,
    retries: u32,
    max_retries: u32,
    active_ms: u64,
    max_active_ms: u64,
) i32 {
    const ok = core.step_loop_guard(.{
        .frozen = frozen,
        .step_count = step_count,
        .max_steps = max_steps,
        .is_retry = is_retry,
        .retries = retries,
        .max_retries = max_retries,
        .active_ms = active_ms,
        .max_active_ms = max_active_ms,
    }) catch |e| return mapErr(e);
    return @intFromBool(ok);
}

pub export fn utkik_select_delivery(
    run_active: bool,
    provider_can_steer: bool,
    is_stop: bool,
) i32 {
    return code(core.select_delivery(run_active, provider_can_steer, is_stop));
}

pub export fn utkik_step_gate(
    state: u8,
    kind: u8,
    action: u8,
    expected_ver: u64,
    current_ver: u64,
    owner_confirmed: bool,
) i32 {
    const s = toEnum(core.GateState, state) orelse return err_bad_input;
    const k = toEnum(core.GateKind, kind) orelse return err_bad_input;
    const a = toEnum(core.GateAction, action) orelse return err_bad_input;
    const next = core.step_gate(s, k, a, expected_ver, current_ver, owner_confirmed) catch |e| return mapErr(e);
    return code(next);
}

pub export fn utkik_step_mission(
    phase: u8,
    event: u8,
    owner_confirmed: bool,
) i32 {
    const p = toEnum(core.MissionPhase, phase) orelse return err_bad_input;
    const ev = toEnum(core.MissionEvent, event) orelse return err_bad_input;
    const next = core.step_mission(p, ev, owner_confirmed) catch |e| return mapErr(e);
    return code(next);
}

pub export fn utkik_classify_attention(
    has_open_gate: bool,
    has_failed_run: bool,
    has_active_run: bool,
    has_queued_prompt: bool,
    archived: bool,
) i32 {
    return code(core.classify_attention(.{
        .has_open_gate = has_open_gate,
        .has_failed_run = has_failed_run,
        .has_active_run = has_active_run,
        .has_queued_prompt = has_queued_prompt,
        .archived = archived,
    }));
}

pub export fn utkik_attention_rank(attention: u8, open_gates: u32) i64 {
    const a = toEnum(core.Attention, attention) orelse return err_bad_input;
    return core.attention_rank(a, open_gates);
}

pub export fn utkik_can_use_provider(
    healthy: bool,
    rate_limited: bool,
    can_workspace: bool,
    can_fork: bool,
    can_steer: bool,
    needs_workspace: bool,
    needs_fork: bool,
    needs_steer: bool,
) i32 {
    const ok = core.can_use_provider(
        .{
            .healthy = healthy,
            .rate_limited = rate_limited,
            .can_workspace = can_workspace,
            .can_fork = can_fork,
            .can_steer = can_steer,
        },
        .{
            .needs_workspace = needs_workspace,
            .needs_fork = needs_fork,
            .needs_steer = needs_steer,
        },
    ) catch |e| return mapErr(e);
    return @intFromBool(ok);
}

test "ffi enforces bad-input and core invariants" {
    const t = std.testing;
    try t.expectEqual(@as(u32, 5), utkik_abi_version());
    try t.expectEqual(@as(i32, 1), utkik_classify_intent(true, true, false, false));
    try t.expectEqual(@as(i32, 0), utkik_classify_intent(false, true, false, false));
    try t.expectEqual(@as(i32, 2), utkik_select_delivery(true, false, false));
    try t.expectEqual(@as(i32, 0), utkik_select_delivery(true, false, true));
    try t.expectEqual(err_approval_required, utkik_step_gate(0, 1, 0, 1, 1, true));
    try t.expectEqual(@as(i32, 1), utkik_step_gate(0, 1, 1, 1, 1, true));
    try t.expectEqual(err_bad_input, utkik_step_gate(99, 0, 0, 1, 1, true));
    try t.expectEqual(err_capability_missing, utkik_can_use_provider(true, false, false, false, false, true, false, false));
    try t.expectEqual(@as(i32, 0), utkik_effective_accept_mode(2, 0));
    try t.expectEqual(@as(i32, 1), utkik_effective_accept_mode(2, 1));
    try t.expectEqual(@as(i32, 2), utkik_effective_accept_mode(2, 2));
    try t.expectEqual(@as(i32, 3), utkik_admit_signal(true, false, false, 2, 2, true, true, false, false, false));
    try t.expectEqual(@as(i32, 0), utkik_admit_signal(true, true, true, 0, 0, false, true, true, true, true));
    try t.expectEqual(err_frozen, utkik_step_loop_guard(true, 0, 4, false, 0, 1, 0, 1000));
    try t.expectEqual(err_step_budget_exceeded, utkik_step_loop_guard(false, 4, 4, false, 0, 1, 0, 1000));
    try t.expectEqual(err_retry_budget_exceeded, utkik_step_loop_guard(false, 2, 4, true, 1, 1, 0, 1000));
    try t.expectEqual(err_wall_time_exceeded, utkik_step_loop_guard(false, 1, 4, false, 0, 1, 1000, 1000));
    try t.expectEqual(@as(i32, 1), utkik_step_loop_guard(false, 1, 4, true, 0, 1, 500, 1000));
}
