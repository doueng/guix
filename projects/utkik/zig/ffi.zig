//! The C ABI of libutkik_core.so: scalar wrappers over the Malm core.
//! Enums travel as their u8 codes (declaration order in malm/utkik_core.malm).
//! A function that can refuse returns i32: a code >= 0 on success, or a
//! negative error code: the CoreErr codes below, and bad_input when an enum
//! code is out of range (never undefined behaviour on a bad byte).
const std = @import("std");
const core = @import("utkik_core_malm.zig");

pub const abi_version: u32 = 2;

pub const err_not_open: i32 = -1;
pub const err_stale_version: i32 = -2;
pub const err_approval_required: i32 = -3;
pub const err_already_dispatched: i32 = -4;
pub const err_invalid_action: i32 = -5;
pub const err_design_approval_required: i32 = -6;
pub const err_mandate_inactive: i32 = -7;
pub const err_policy_drift: i32 = -8;
pub const err_spec_mismatch: i32 = -9;
pub const err_invalid_transition: i32 = -10;
pub const err_bad_input: i32 = -100;

fn toEnum(comptime E: type, raw: u8) ?E {
    if (raw >= @typeInfo(E).@"enum".field_names.len) return null;
    return @enumFromInt(raw);
}

fn code(e: anytype) i32 {
    return @intFromEnum(e);
}

pub export fn utkik_abi_version() u32 {
    return abi_version;
}

pub export fn utkik_classify_bucket(
    has_blocking_card: bool,
    has_due_triage: bool,
    has_trouble: bool,
    work_state: u8,
    has_pending_sent: bool,
    unread: bool,
    snoozed: bool,
    snooze_due: bool,
    archived: bool,
) i32 {
    const ws = toEnum(core.WorkState, work_state) orelse return err_bad_input;
    return code(core.classify_bucket(.{
        .has_blocking_card = has_blocking_card,
        .has_due_triage = has_due_triage,
        .has_trouble = has_trouble,
        .work_state = ws,
        .has_pending_sent = has_pending_sent,
        .unread = unread,
        .snoozed = snoozed,
        .snooze_due = snooze_due,
        .archived = archived,
    }));
}

pub export fn utkik_classify_status(bucket: u8, work_state: u8, has_trouble: bool) i32 {
    const b = toEnum(core.Bucket, bucket) orelse return err_bad_input;
    const ws = toEnum(core.WorkState, work_state) orelse return err_bad_input;
    return code(core.classify_status(b, ws, has_trouble));
}

/// The rank (0 .. 1999999), or err_bad_input.
pub export fn utkik_attention_rank(bucket: u8, open_blocking: u32, due_triage: u32) i64 {
    const b = toEnum(core.Bucket, bucket) orelse return err_bad_input;
    return core.attention_rank(b, open_blocking, due_triage);
}

fn mapCoreErr(e: anytype) i32 {
    return switch (e) {
        error.NotOpen => err_not_open,
        error.StaleVersion => err_stale_version,
        error.ApprovalRequired => err_approval_required,
        error.AlreadyDispatched => err_already_dispatched,
        error.InvalidAction => err_invalid_action,
        error.DesignApprovalRequired => err_design_approval_required,
        error.MandateInactive => err_mandate_inactive,
        error.PolicyDrift => err_policy_drift,
        error.SpecMismatch => err_spec_mismatch,
        error.InvalidTransition => err_invalid_transition,
    };
}

pub export fn utkik_step_card(
    state: u8,
    kind: u8,
    action: u8,
    expected_ver: u64,
    current_ver: u64,
    owner_confirmed: bool,
) i32 {
    const s = toEnum(core.CardState, state) orelse return err_bad_input;
    const k = toEnum(core.CardKind, kind) orelse return err_bad_input;
    const a = toEnum(core.Action, action) orelse return err_bad_input;
    const next = core.step_card(s, k, a, expected_ver, current_ver, owner_confirmed) catch |e| return mapCoreErr(e);
    return code(next);
}

pub export fn utkik_is_unread(milestone_seq: u64, read_seq: u64) bool {
    return core.is_unread(milestone_seq, read_seq);
}

pub export fn utkik_is_snooze_due(has_snooze: bool, snooze_until_ms: i64, now_ms: i64) bool {
    return core.is_snooze_due(has_snooze, snooze_until_ms, now_ms);
}

pub export fn utkik_admit_trigger(
    source_listening: bool,
    actor_allowed: bool,
    is_explicit: bool,
    accept_mode: u8,
    has_matching_rule: bool,
) i32 {
    const mode = toEnum(core.AcceptMode, accept_mode) orelse return err_bad_input;
    return code(core.admit_trigger(.{
        .source_listening = source_listening,
        .actor_allowed = actor_allowed,
        .is_explicit = is_explicit,
        .accept_mode = mode,
        .has_matching_rule = has_matching_rule,
    }));
}

pub export fn utkik_classify_tier(
    explicit_design: bool,
    explicit_small: bool,
    repo_default_big: bool,
    jev_available: bool,
    jev_says_small: bool,
    jev_confident: bool,
) i32 {
    return code(core.classify_tier(.{
        .explicit_design = explicit_design,
        .explicit_small = explicit_small,
        .repo_default_big = repo_default_big,
        .jev_available = jev_available,
        .jev_says_small = jev_says_small,
        .jev_confident = jev_confident,
    }));
}

pub export fn utkik_can_dispatch_assignment(
    mandate_status: u8,
    mandate_tier: u8,
    design_approved: bool,
    executor_role: u8,
    policy_valid: bool,
    spec_match: bool,
) i32 {
    const ms = toEnum(core.MandateStatus, mandate_status) orelse return err_bad_input;
    const mt = toEnum(core.MandateTier, mandate_tier) orelse return err_bad_input;
    const er = toEnum(core.ExecutorRole, executor_role) orelse return err_bad_input;
    const ok = core.can_dispatch_assignment(.{
        .mandate_status = ms,
        .mandate_tier = mt,
        .design_approved = design_approved,
        .executor_role = er,
        .policy_valid = policy_valid,
        .spec_match = spec_match,
    }) catch |e| return mapCoreErr(e);
    return @intFromBool(ok);
}

pub export fn utkik_step_ticket(phase: u8, ev: u8, owner_confirmed: bool) i32 {
    const p = toEnum(core.TicketPhase, phase) orelse return err_bad_input;
    const e = toEnum(core.TicketEvent, ev) orelse return err_bad_input;
    const next = core.step_ticket(p, e, owner_confirmed) catch |err| return mapCoreErr(err);
    return code(next);
}

test "C ABI codes" {
    const t = std.testing;
    // an archived, snoozed thread with a blocking card still needs a decision
    try t.expectEqual(@as(i32, 0), utkik_classify_bucket(true, false, false, 0, false, false, true, false, true));
    try t.expectEqual(err_bad_input, utkik_classify_bucket(false, false, false, 7, false, false, false, false, false));
    try t.expectEqual(@as(i32, 0), utkik_classify_status(0, 4, true));
    try t.expectEqual(err_bad_input, utkik_classify_status(8, 0, false));
    try t.expectEqual(@as(i64, 1999999), utkik_attention_rank(0, 4000, 4000));
    try t.expectEqual(@as(i64, err_bad_input), utkik_attention_rank(8, 0, 0));
    try t.expectEqual(@as(i32, 2), utkik_step_card(0, 1, 2, 3, 3, true));
    try t.expectEqual(err_approval_required, utkik_step_card(0, 1, 3, 3, 3, true));
    try t.expectEqual(err_already_dispatched, utkik_step_card(2, 0, 3, 3, 3, true));
    try t.expectEqual(err_not_open, utkik_step_card(3, 0, 3, 3, 3, true));
    try t.expectEqual(err_invalid_action, utkik_step_card(0, 2, 3, 3, 3, true));
    try t.expectEqual(err_stale_version, utkik_step_card(0, 2, 4, 2, 3, true));
    try t.expectEqual(err_bad_input, utkik_step_card(0, 4, 0, 3, 3, true));
    try t.expectEqual(err_bad_input, utkik_step_card(0, 0, 7, 3, 3, true));
    try t.expect(utkik_is_unread(2, 1));
    try t.expect(!utkik_is_snooze_due(false, 0, 10));
    // gate, tier, dispatch, ticket
    try t.expectEqual(@as(i32, 0), utkik_admit_trigger(true, true, true, 0, false));
    try t.expectEqual(@as(i32, 2), utkik_admit_trigger(true, false, false, 1, true));
    try t.expectEqual(@as(i32, 1), utkik_admit_trigger(true, false, false, 2, true));
    try t.expectEqual(err_bad_input, utkik_admit_trigger(true, true, true, 3, false));
    try t.expectEqual(@as(i32, 0), utkik_classify_tier(true, true, false, true, true, true));
    try t.expectEqual(@as(i32, 1), utkik_classify_tier(false, false, true, true, true, true));
    try t.expectEqual(@as(i32, 0), utkik_classify_tier(false, false, true, true, true, false));
    try t.expectEqual(err_design_approval_required, utkik_can_dispatch_assignment(0, 0, false, 1, true, true));
    try t.expectEqual(@as(i32, 1), utkik_can_dispatch_assignment(0, 0, true, 1, true, true));
    try t.expectEqual(err_mandate_inactive, utkik_can_dispatch_assignment(1, 1, true, 1, true, true));
    try t.expectEqual(err_policy_drift, utkik_can_dispatch_assignment(0, 1, true, 1, false, true));
    try t.expectEqual(err_spec_mismatch, utkik_can_dispatch_assignment(0, 2, true, 1, true, false));
    try t.expectEqual(@as(i32, 1), utkik_step_ticket(3, 4, false));
    try t.expectEqual(err_approval_required, utkik_step_ticket(2, 2, false));
    try t.expectEqual(@as(i32, 3), utkik_step_ticket(2, 2, true));
    try t.expectEqual(err_invalid_transition, utkik_step_ticket(6, 0, true));
}
