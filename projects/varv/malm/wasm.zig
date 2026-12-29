const s = @import("proofroom_safety_malm.zig");

export fn may_land(tier: u8, origin: u8, sealed: bool, hash_bound: bool, frozen: bool) u8 {
    return s.verdict_code(s.may_land(s.tier_of(tier), s.origin_of(origin), sealed, hash_bound, frozen));
}

export fn may_capture(origin: u8, frozen: bool) u8 {
    return s.verdict_code(s.may_capture(s.origin_of(origin), frozen));
}

export fn glyph_state(ripe: u32, choices: u32, fire: u32) u8 {
    return s.glyph_code(s.glyph_state(ripe, choices, fire));
}

export fn verdict_label(code: u8) [*:0]const u8 {
    const v: s.Verdict = switch (code) {
        0 => .allow,
        1 => .need_seal,
        2 => .deny_frozen,
        3 => .deny_inferred_cap,
        else => .deny_unbound,
    };
    return s.verdict_label(v).ptr;
}
