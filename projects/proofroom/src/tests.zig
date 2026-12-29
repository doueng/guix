//! Proofroom verification suite:
//! - Pure parse/codec/keymap boundary tests
//! - Z3-proved Malm core differential invariants across all state combinations
//! - Headless sgtg2 SlabWriter rendering invariants (3-column Studio & Lens)
const std = @import("std");
const sgtg2 = @import("sgtg2");
const core = @import("studio_core_malm");
const keymap = @import("keymap.zig");
const client = @import("client.zig");
const app_mod = @import("app.zig");
const render = @import("render.zig");

test "keymap: distinguishes Enter vs Shift+Enter for Lens and Ctrl+u/d" {
    try std.testing.expectEqual(keymap.Key.enter, keymap.translate(28, .{}).?);
    try std.testing.expectEqual(keymap.Key.shift_enter, keymap.translate(28, .{ .shift = true }).?);
    try std.testing.expectEqual(keymap.Key.esc, keymap.translate(1, .{}).?);
    try std.testing.expectEqual(keymap.Key.ctrl_u, keymap.translate(22, .{ .ctrl = true }).?);
    try std.testing.expectEqual(keymap.Key.ctrl_d, keymap.translate(32, .{ .ctrl = true }).?);
    try std.testing.expectEqual(keymap.Key{ .char = 'L' }, keymap.translate(38, .{ .shift = true }).?);
    try std.testing.expect(keymap.translate(23, .{ .super = true }) == null);
}

test "client codec: chunked transfer decoding, JSON escaping, URL encoding, and state parsing" {
    const alloc = std.testing.allocator;

    const chunked = "5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n";
    const dec = try client.decodeChunked(alloc, chunked);
    defer alloc.free(dec);
    try std.testing.expectEqualStrings("hello world", dec);

    var jbuf: std.ArrayList(u8) = .empty;
    defer jbuf.deinit(alloc);
    try client.appendJsonStr(alloc, &jbuf, "line1\n\"quoted\"\\");
    try std.testing.expectEqualStrings("\"line1\\n\\\"quoted\\\"\\\\\"", jbuf.items);

    var ubuf: std.ArrayList(u8) = .empty;
    defer ubuf.deinit(alloc);
    try client.appendUrlEncoded(alloc, &ubuf, "src/my file.zig");
    try std.testing.expectEqualStrings("src/my%20file.zig", ubuf.items);

    const sample =
        \\{"ok":{"frozen":false,"reentry":{"ripe":1,"choices":1,"working":0},"items":[
        \\{"id":"T9","jj":"abcd1234","rev":"abcd1234","project":"segel","slug":"sgtg-img",
        \\"title":"Render image","kind":"choice","tier":"L3","status":"waiting","model":"claude",
        \\"workflow":"change","claim":"Rounded GPU image","summary":"ok","risk":"L3",
        \\"adds":10,"dels":2,"unread":true,
        \\"blast":[{"file":"a/b.zig","changes":12,"adds":10,"dels":2}],
        \\"checks":[{"name":"malm","ok":true}],
        \\"assumptions":["8px radius"],
        \\"visuals":["/tmp/before.png"],
        \\"choice":{"ask_id":"A1","asks_version":3,"question":"Ship?","recommended":"yes",
        \\"reversibility":"rollback","revision":"abcd1234",
        \\"options":[{"id":"yes","label":"Ship it","recommended":true}]}}
        \\]}}
    ;
    var st = try client.parseStateJson(alloc, sample);
    defer st.deinit(alloc);
    try std.testing.expectEqual(@as(usize, 1), st.items.items.len);
    const it = &st.items.items[0];
    try std.testing.expectEqualStrings("T9", it.id);
    try std.testing.expectEqualStrings("L3", it.tier);
    try std.testing.expectEqual(@as(usize, 1), it.blast.items.len);
    try std.testing.expectEqual(@as(usize, 1), it.visuals.items.len);
    try std.testing.expect(it.choice != null);
    try std.testing.expectEqual(@as(i64, 3), it.choice.?.asks_version);
}

test "studio_core Malm invariants: exhaustive modal, filter, theme, and L3 safety matrix" {
    // Exhaustive check across all 80 (tier x origin x sealed x hash_bound x frozen) states
    const tiers = [_]core.Tier{ .l0, .l1, .l2, .l3, .l4 };
    const origins = [_]core.Origin{ .owner, .inferred };
    for (tiers) |t| {
        for (origins) |o| {
            for ([_]bool{ false, true }) |sealed| {
                for ([_]bool{ false, true }) |bound| {
                    for ([_]bool{ false, true }) |frozen| {
                        const v = core.may_land(t, o, sealed, bound, frozen);
                        if (frozen) try std.testing.expectEqual(core.Verdict.deny_frozen, v);
                        if (v == .allow) {
                            try std.testing.expect(!frozen);
                            if (core.tier_rank(t) >= 3) {
                                try std.testing.expectEqual(core.Origin.owner, o);
                                try std.testing.expect(sealed and bound);
                            }
                        }
                    }
                }
            }
        }
    }

    // Esc always exits insert mode; i enters insert on chat column
    try std.testing.expectEqual(core.Mode.normal, core.step_mode(.insert, .esc));
    try std.testing.expectEqual(core.Mode.insert, core.step_mode(.normal, .enter_insert));
    try std.testing.expectEqual(core.Column.chat, core.step_column(.deck, .enter_insert));
    try std.testing.expectEqual(core.Theme.ft, core.toggle_theme(.obsidian));
    try std.testing.expectEqual(core.Theme.obsidian, core.toggle_theme(.ft));
}

test "sgtg2 headless render invariants: Studio 3-column (Obsidian + FT), hunk, X-Ray, and Lens" {
    const alloc = std.testing.allocator;
    const slab = try alloc.create(sgtg2.Sgtg2Slab);
    defer alloc.destroy(slab);
    slab.* = .{};
    var writer = sgtg2.SlabWriter.init(slab, 1);

    // 1. Studio demo mode: render Obsidian, toggle FT, open hunk, open X-Ray, trigger L3 seal modal
    var app = try app_mod.App.init(alloc, false, true);
    defer app.deinit();

    render.drawFrame(&writer, &app, 1600, 1000, 192);
    const snap1 = sgtg2.beginRead(slab).?;
    try std.testing.expect(snap1.meta.span_count > 10);
    try std.testing.expect(snap1.meta.rect_count >= 5);
    try std.testing.expectEqual(render.rgba(0x1E1E2E, 0x8C), snap1.meta.bg_rgba);
    try std.testing.expectEqual(@as(u32, 0), snap1.meta.flags & sgtg2.FLAG_OPAQUE);
    // Regression invariant: every span baseline y_px must leave full ascender & descender room inside its clip rect,
    // and Retina scale (192/120 = 1.6x) must scale font_px proportionally (>= 16px physical).
    for (snap1.slot.spans[0..snap1.meta.span_count]) |sp| {
        const fp: f32 = @floatFromInt(sp.font_px);
        const clip_top: f32 = @floatFromInt(sp.clip_y);
        const clip_bot: f32 = @floatFromInt(@as(i32, sp.clip_y) + @as(i32, sp.clip_h));
        try std.testing.expect(sp.font_px >= 16);
        try std.testing.expect(sp.y_px - fp * 0.80 >= clip_top - 1.5);
        try std.testing.expect(sp.y_px + fp * 0.25 <= clip_bot + 1.5);
    }

    // Toggle FT Warm Broadsheet (#fff1e5) and open Evidence hunk drill-down
    _ = try app.handleKey(.{ .char = 't' });
    _ = try app.handleKey(.{ .char = 'l' }); // deck -> evidence
    _ = try app.handleKey(.enter); // open hunk
    try std.testing.expect(app.hunk_file != null);
    render.drawFrame(&writer, &app, 1600, 1000, 192);
    const snap2 = sgtg2.beginRead(slab).?;
    try std.testing.expectEqual(render.rgba(0xFFF1E5, 0xD8), snap2.meta.bg_rgba);

    // Open Live X-Ray (`x`) and return to Normal after Insert (`i` -> type -> `Esc`)
    _ = try app.handleKey(.{ .char = 'x' });
    try std.testing.expect(app.show_xray);
    render.drawFrame(&writer, &app, 1600, 1000, 192);
    try std.testing.expect(sgtg2.beginRead(slab) != null);

    _ = try app.handleKey(.{ .char = 'i' });
    try std.testing.expectEqual(core.Mode.insert, app.mode);
    try std.testing.expectEqual(core.Column.chat, app.col);
    _ = try app.handleKey(.{ .char = 'h' });
    _ = try app.handleKey(.{ .char = 'i' });
    _ = try app.handleKey(.esc);
    try std.testing.expectEqual(core.Mode.normal, app.mode);

    // 2. Floating Cmd+I Lens: empty Lens emits 0 static text spans; Shift+Enter requests open_studio_and_quit
    var lens = try app_mod.App.init(alloc, true, true);
    defer lens.deinit();
    render.drawFrame(&writer, &lens, 760, 300, 192);
    const empty_lens = sgtg2.beginRead(slab).?;
    try std.testing.expectEqual(@as(u32, 0), empty_lens.meta.span_count);
    _ = try lens.handleKey(.{ .char = 'f' });
    _ = try lens.handleKey(.{ .char = 'i' });
    _ = try lens.handleKey(.{ .char = 'x' });
    render.drawFrame(&writer, &lens, 760, 300, 192);
    try std.testing.expectEqual(@as(u32, 1), sgtg2.beginRead(slab).?.meta.span_count);
    try std.testing.expectEqual(app_mod.Action.open_studio_and_quit, try lens.handleKey(.shift_enter));
}
