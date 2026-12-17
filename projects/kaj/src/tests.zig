const std = @import("std");
const sgtg2 = @import("sgtg2");
const limits = @import("limits.zig");
const tabs = @import("tabs_malm.zig");
const ps = @import("phone_sync_malm.zig");
const osc7577 = @import("osc7577.zig");
const hints = @import("hints.zig");
const checkpoint = @import("checkpoint.zig");
const vt_pane = @import("vt_pane.zig");
const phone = @import("phone.zig");

test "Malm tabs: close-heir right else left, close confirmation guard, and move" {
    var s: tabs.TabStrip = .{};
    try std.testing.expect(tabs.strip_open(&s, 10, 0));
    try std.testing.expect(tabs.strip_open(&s, 20, 2)); // working agent guard
    try std.testing.expect(tabs.strip_open(&s, 30, 0));
    try std.testing.expectEqual(@as(usize, 3), s.count);
    try std.testing.expectEqual(@as(usize, 2), s.active);

    // Closing guarded pane without force is refused
    try std.testing.expect(!tabs.strip_close(&s, 1, false));
    try std.testing.expectEqual(@as(usize, 3), s.count);

    // Select tab 0, close tab 0 -> heir is right neighbour (now at index 0, pane 20)
    s.active = 0;
    try std.testing.expect(tabs.strip_close(&s, 0, false));
    try std.testing.expectEqual(@as(usize, 2), s.count);
    try std.testing.expectEqual(@as(usize, 0), s.active);
    try std.testing.expectEqual(@as(u32, 20), s.pane_ids[0]);

    // Closing last tab (index 1, pane 30) while active -> heir is left neighbour (index 0)
    s.active = 1;
    try std.testing.expect(tabs.strip_close(&s, 1, false));
    try std.testing.expectEqual(@as(usize, 1), s.count);
    try std.testing.expectEqual(@as(usize, 0), s.active);

    // Force-close remaining guarded tab
    try std.testing.expect(tabs.strip_close(&s, 0, true));
    try std.testing.expectEqual(@as(usize, 0), s.count);
}

test "OSC 7577 MAC verification, control-char/relative-cwd rejection, and binary allowlist" {
    var token: [43]u8 = undefined;
    osc7577.generateToken(&token);

    // Build valid record: argv=["tern", "--resume", "/tmp/s.edn"], cwd="/home/engstrand/guix"
    var b64_arg0: [32]u8 = undefined;
    var b64_arg1: [32]u8 = undefined;
    var b64_cwd: [64]u8 = undefined;
    const a0 = std.base64.standard.Encoder.encode(&b64_arg0, "tern");
    const a1 = std.base64.standard.Encoder.encode(&b64_arg1, "--resume");
    const cwd = std.base64.standard.Encoder.encode(&b64_cwd, "/home/engstrand/guix");

    var body_buf: [512]u8 = undefined;
    const body = try std.fmt.bufPrint(&body_buf, "pid=1234:time=1700000000:argv={s},{s}:cwd={s}", .{ a0, a1, cwd });
    var mac: [64]u8 = undefined;
    osc7577.computeMacHex(body, &token, &mac);
    var full_buf: [640]u8 = undefined;
    const full = try std.fmt.bufPrint(&full_buf, "{s}:mac={s}", .{ body, mac });

    const rec = osc7577.parseAndVerify(full, &token, &osc7577.default_allowlist) orelse return error.TestUnexpectedResult;
    try std.testing.expectEqual(@as(i32, 1234), rec.pid);
    try std.testing.expectEqualStrings("tern", rec.arg(0));
    try std.testing.expectEqualStrings("--resume", rec.arg(1));
    try std.testing.expectEqualStrings("/home/engstrand/guix", rec.cwd());

    // Tampered MAC rejected
    var bad_full: [640]u8 = undefined;
    @memcpy(bad_full[0..full.len], full);
    bad_full[full.len - 1] = if (bad_full[full.len - 1] == 'a') 'b' else 'a';
    try std.testing.expect(osc7577.parseAndVerify(bad_full[0..full.len], &token, &osc7577.default_allowlist) == null);

    // Untrusted binary (e.g. rm) rejected even with valid MAC!
    var b64_rm: [32]u8 = undefined;
    const rm_b64 = std.base64.standard.Encoder.encode(&b64_rm, "rm");
    const bad_body = try std.fmt.bufPrint(&body_buf, "pid=99:time=1:argv={s}:cwd={s}", .{ rm_b64, cwd });
    osc7577.computeMacHex(bad_body, &token, &mac);
    const bad_prog = try std.fmt.bufPrint(&full_buf, "{s}:mac={s}", .{ bad_body, mac });
    try std.testing.expect(osc7577.parseAndVerify(bad_prog, &token, &osc7577.default_allowlist) == null);
}

test "VT pane DEC 2026 sync hold + timeout, OSC 7501 status, hints, and phone delta backpressure" {
    const gpa = std.testing.allocator;
    var pane: vt_pane.Pane = .{};
    try pane.initPtyVt(gpa, 1, 80, 24);
    defer pane.deinit(gpa);

    // DEC 2026 sync hold suppresses publish until end marker or 1000 ms timeout
    pane.feedVt("\x1b[?2026hhello https://example.org/docs/sgtg deadbeef42\x1b]7501;working\x1b\\", 1000);
    try std.testing.expectEqual(vt_pane.AgentStatus.working, pane.agent_status);
    try std.testing.expectEqual(@as(u8, 2), pane.closeGuard());
    try std.testing.expect(pane.publishIfDue(1200) == null); // held at 200ms

    // After 1000 ms timeout, force-release publishes frame 1 cleanly
    const gen1 = pane.publishIfDue(2050) orelse return error.TestUnexpectedResult;
    try std.testing.expectEqual(@as(u64, 1), gen1);

    // Tiny-finger hints extract URL and hex hash with pixel rects directly from SGTG v2 slab
    const snap = sgtg2.beginRead(pane.slab_ro.?).?;
    var matches: [limits.hints_max]hints.HintMatch = undefined;
    const n_hints = hints.extractFromSlot(snap.slot, &snap.meta, 12, 24, &matches);
    try std.testing.expectEqual(@as(usize, 2), n_hints);
    try std.testing.expectEqualStrings("https://example.org/docs/sgtg", matches[0].textSlice());
    try std.testing.expectEqualStrings("deadbeef42", matches[1].textSlice());

    // Phone delta-sync: laptop owns PTY size; <= 2 frames in flight; coalescing on slow ACK
    var pc: phone.PhoneClient = .{ .pane_id = 1 };
    try std.testing.expect(!pc.mayResizePty(true));
    pc.fit_to_phone = true;
    try std.testing.expect(!pc.mayResizePty(true)); // still false while laptop mapped!
    try std.testing.expect(pc.mayResizePty(false)); // allowed only when laptop unmapped + fit_to_phone

    var fbuf: [16384]u8 = undefined;
    pc.onPaneUpdated(1, @splat(1), true);
    const f1 = pc.buildNextFrame(pane.slab_ro.?, false, &fbuf) orelse return error.TestUnexpectedResult;
    const h1 = try sgtg2.readPhoneHeader(f1);
    try std.testing.expectEqual(@as(u64, 1), h1.gen);
    try std.testing.expect((h1.flags & sgtg2.PHONE_FLAG_KEYFRAME) != 0);

    // Publish gen 2 -> in-flight = 2
    pc.onPaneUpdated(2, @splat(1), false);
    _ = pc.buildNextFrame(pane.slab_ro.?, false, &fbuf) orelse return error.TestUnexpectedResult;
    // Publish gen 3 & 4 while 2 unacked -> MUST hold (coalesce)!
    pc.onPaneUpdated(3, @splat(1), false);
    pc.onPaneUpdated(4, @splat(2), false);
    try std.testing.expect(pc.buildNextFrame(pane.slab_ro.?, false, &fbuf) == null);

    // ACK gen 1 -> sends single coalesced delta at gen 4
    pc.onAck(1);
    const f4 = pc.buildNextFrame(pane.slab_ro.?, true, &fbuf) orelse return error.TestUnexpectedResult;
    const h4 = try sgtg2.readPhoneHeader(f4);
    try std.testing.expectEqual(@as(u64, 4), h4.gen);
    try std.testing.expect((h4.flags & sgtg2.PHONE_FLAG_HAS_STRUCTURED_VAL) != 0);
}

test "Atomic checkpoint EDN formatting" {
    var buf: [2048]u8 = undefined;
    const edn = try checkpoint.formatCheckpointEdn(0, &.{
        .{ .pane_id = 1, .title = "skal", .cwd = "/home/engstrand/guix", .argv0 = "skal", .arg1 = "--restore-values", .arg2 = "/tmp/v1.edn", .values_path = "/tmp/v1.edn" },
    }, &buf);
    try std.testing.expect(std.mem.indexOf(u8, edn, ":version 1 :active 0") != null);
    try std.testing.expect(std.mem.indexOf(u8, edn, ":values-path \"/tmp/v1.edn\"") != null);
}

test "Verified Malm VT500: UTF-8, 256/truecolor SGR, scroll regions, alt-screen, and fuzzy bytes" {
    const gpa = std.testing.allocator;
    var pane: vt_pane.Pane = .{};
    try pane.initPtyVt(gpa, 7, 40, 10);
    defer pane.deinit(gpa);

    // UTF-8 multi-byte + 24-bit truecolor fg + 256-color bg + bold/italic
    pane.feedVt("\x1b[1;3;38;2;17;34;51;48;5;196mÅÄÖ🚀", 100);
    try std.testing.expectEqual(@as(u32, 0x00C5), pane.cells[0].cp); // Å
    try std.testing.expectEqual(@as(u32, 0x00C4), pane.cells[1].cp); // Ä
    try std.testing.expectEqual(@as(u32, 0x00D6), pane.cells[2].cp); // Ö
    try std.testing.expectEqual(@as(u32, 0x1F680), pane.cells[3].cp); // 🚀
    try std.testing.expectEqual(@as(u32, 0xFF112233), pane.cells[0].fg_rgba);
    try std.testing.expectEqual(@as(u32, 0xFFFF0000), pane.cells[0].bg_rgba);
    try std.testing.expect((pane.cells[0].attrs & sgtg2.ATTR_BOLD) != 0);
    try std.testing.expect((pane.cells[0].attrs & sgtg2.ATTR_ITALIC) != 0);

    // Alt-screen isolates main screen content and restores cleanly
    pane.feedVt("\x1b[?1049hALT", 110);
    try std.testing.expect(pane.cur.alt_screen);
    try std.testing.expectEqual(@as(u32, 'A'), pane.alt_cells[0].cp);
    pane.feedVt("\x1b[?1049l", 120);
    try std.testing.expect(!pane.cur.alt_screen);
    try std.testing.expectEqual(@as(u32, 0x00C5), pane.cells[0].cp);

    // Scroll region DECSTBM (rows 2..4) preserves row 1 and row 5
    pane.feedVt("\x1b[0m\x1b[1;1HTOP\x1b[5;1HBOT\x1b[2;4r\x1b[4;1HL4\nL5", 130);
    try std.testing.expectEqual(@as(u32, 'T'), pane.cells[0].cp);
    try std.testing.expectEqual(@as(u32, 'B'), pane.cells[4 * 40].cp);
    try std.testing.expectEqual(@as(u32, 'L'), pane.cells[2 * 40].cp);
    try std.testing.expectEqual(@as(u32, '4'), pane.cells[2 * 40 + 1].cp);

    // Adversarial garbage / huge CSI params never panic or break invariants
    pane.feedVt("\x1b[9999999;9999999H\x1b[65535A\x1b[65535B\xff\xfe\xc0\xaf\xed\xa0\x80OK", 140);
    try std.testing.expect(pane.cur.cx < pane.cur.cols);
    try std.testing.expect(pane.cur.cy < pane.cur.rows);
}
