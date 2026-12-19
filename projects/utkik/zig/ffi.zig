//! The C ABI of libutkik_core.so: scalar wrappers over the Malm core.
//! Enums travel as their u8 codes (declaration order in malm/utkik_core.malm).
//! A function that can refuse returns i32: a code >= 0 on success, or a
//! negative error code: the CoreErr codes below, and bad_input when an enum
//! code is out of range (never undefined behaviour on a bad byte).
const std = @import("std");
const core = @import("utkik_core_malm.zig");

pub const abi_version: u32 = 1;

pub const err_not_open: i32 = -1;
pub const err_stale_version: i32 = -2;
pub const err_approval_required: i32 = -3;
pub const err_already_dispatched: i32 = -4;
pub const err_invalid_action: i32 = -5;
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
    const next = core.step_card(s, k, a, expected_ver, current_ver, owner_confirmed) catch |e| return switch (e) {
        error.NotOpen => err_not_open,
        error.StaleVersion => err_stale_version,
        error.ApprovalRequired => err_approval_required,
        error.AlreadyDispatched => err_already_dispatched,
        error.InvalidAction => err_invalid_action,
    };
    return code(next);
}

pub export fn utkik_is_unread(milestone_seq: u64, read_seq: u64) bool {
    return core.is_unread(milestone_seq, read_seq);
}

pub export fn utkik_is_snooze_due(has_snooze: bool, snooze_until_ms: i64, now_ms: i64) bool {
    return core.is_snooze_due(has_snooze, snooze_until_ms, now_ms);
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
}
