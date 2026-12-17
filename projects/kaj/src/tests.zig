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
const wayland = @import("wayland.zig");
const pty = @import("pty.zig");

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

test "Checkpoint EDN format + parse round-trip" {
    var buf: [2048]u8 = undefined;
    const edn = try checkpoint.formatCheckpointEdn(1, &.{
        .{ .pane_id = 1, .title = "skal", .cwd = "/home/engstrand/guix", .argv0 = "skal" },
        .{ .pane_id = 2, .title = "tern \"dev\"", .cwd = "/tmp", .argv0 = "tern", .arg1 = "--resume", .arg2 = "/tmp/s.edn" },
    }, &buf);
    var out: [8]checkpoint.RestoredPane = @splat(.{});
    const parsed = checkpoint.parseCheckpointEdn(edn, &out);
    try std.testing.expectEqual(@as(usize, 1), parsed.active);
    try std.testing.expectEqual(@as(usize, 2), parsed.count);
    try std.testing.expectEqualStrings("skal", out[0].title());
    try std.testing.expectEqualStrings("/home/engstrand/guix", out[0].cwd());
    try std.testing.expectEqualStrings("skal", out[0].argv0());
    try std.testing.expectEqualStrings("tern \"dev\"", out[1].title());
    try std.testing.expectEqualStrings("tern", out[1].argv0());
    try std.testing.expectEqualStrings("--resume", out[1].arg1());
    try std.testing.expectEqualStrings("/tmp/s.edn", out[1].arg2());
}

test "Wayland US evdev key translation (VT sequences, Ctrl/Alt/Super, shortcuts)" {
    // Plain 'a' and Shift+'a'
    const a = wayland.translateKey(wayland.KEY_A, .{});
    try std.testing.expectEqualStrings("a", a.bytes.buf[0..a.bytes.len]);
    const cap_a = wayland.translateKey(wayland.KEY_A, .{ .shift = true });
    try std.testing.expectEqualStrings("A", cap_a.bytes.buf[0..cap_a.bytes.len]);

    // Ctrl+C -> 0x03
    const ctrl_c = wayland.translateKey(wayland.KEY_C, .{ .ctrl = true });
    try std.testing.expectEqual(@as(u8, 0x03), ctrl_c.bytes.buf[0]);

    // Ctrl+Up -> \x1b[1;5A
    const ctrl_up = wayland.translateKey(wayland.KEY_UP, .{ .ctrl = true });
    try std.testing.expectEqualStrings("\x1b[1;5A", ctrl_up.bytes.buf[0..ctrl_up.bytes.len]);

    // Super+Left / Super+Right -> Ctrl-A / Ctrl-E (matching ghostty/config)
    const s_left = wayland.translateKey(wayland.KEY_LEFT, .{ .super = true });
    try std.testing.expectEqual(@as(u8, 0x01), s_left.bytes.buf[0]);
    const s_right = wayland.translateKey(wayland.KEY_RIGHT, .{ .super = true });
    try std.testing.expectEqual(@as(u8, 0x05), s_right.bytes.buf[0]);

    // Shortcuts
    try std.testing.expectEqual(wayland.ActionKind.paste, wayland.translateKey(wayland.KEY_V, .{ .ctrl = true, .shift = true }).action);
    try std.testing.expectEqual(wayland.ActionKind.tab_new, wayland.translateKey(wayland.KEY_T, .{ .ctrl = true, .shift = true }).action);
    try std.testing.expectEqual(@as(i32, 10), wayland.translateKey(wayland.KEY_PAGEUP, .{ .shift = true }).scroll);
}

test "ARGB->RGBA packing, resizeFromPixels metrics, and real POSIX PTY drain" {
    // ARGB 0xFF112233 (R=0x11, G=0x22, B=0x33) -> segel RGBA 0xFF332211
    try std.testing.expectEqual(@as(u32, 0xFF332211), vt_pane.argbToRgba(0xFF112233));

    const gpa = std.testing.allocator;
    var pane: vt_pane.Pane = .{};
    try pane.initPtyVt(gpa, 9, 40, 12);
    defer pane.deinit(gpa);
    pane.enableScrollback(gpa);

    try pane.resizeFromPixels(gpa, 1280, 800, 240);
    try std.testing.expect(pane.cols >= 80);
    try std.testing.expect(pane.rows >= 20);
    try std.testing.expect(pane.slab_ro.?.hdr.asc > 0);
    try std.testing.expect(pane.slab_ro.?.hdr.cell_w > 0);
    try std.testing.expect(pane.slab_ro.?.hdr.cell_h > 0);

    // Spawn a real shell on a POSIX PTY and verify output lands in SGTG v2 slab
    try pane.spawnPty("/tmp", &.{ "/bin/sh", "-c", "printf KAJ_PTY_OK" });
    var found = false;
    var tries: usize = 0;
    while (tries < 50) : (tries += 1) {
        var pfd = [_]std.os.linux.pollfd{.{ .fd = pane.pty_master_fd, .events = std.os.linux.POLL.IN, .revents = 0 }};
        _ = std.os.linux.poll(&pfd, 1, 20);
        var eof = false;
        _ = pane.drainPty(1000 + @as(i64, @intCast(tries * 20)), &eof);
        _ = pane.publishIfDue(1000 + @as(i64, @intCast(tries * 20)));
        if (sgtg2.beginRead(pane.slab_ro.?)) |snap| {
            var line: [32]u8 = undefined;
            const n = @min(@as(usize, snap.meta.cols), line.len);
            for (0..n) |i| line[i] = @truncate(snap.slot.cells[i].cp);
            if (std.mem.indexOf(u8, line[0..n], "KAJ_PTY_OK") != null) {
                found = true;
                break;
            }
        }
        if (eof) break;
    }
    try std.testing.expect(found);
}

test "Catppuccin Mocha palette, SGR 2 dim blend, private CSI guard, cursor-only publish, and capability queries" {
    const gpa = std.testing.allocator;
    var pane: vt_pane.Pane = .{};
    try pane.initPtyVt(gpa, 11, 80, 24);
    defer pane.deinit(gpa);

    // 1. Catppuccin Mocha 16-color palette (red #f38ba8, yellow #f9e2af, blue #89b4fa, bright black #585b70)
    //    and private CSI >4;2m / >5u must NOT leak into SGR underline/dim or cursor restore!
    pane.feedVt("\x1b[>4;2m\x1b[>5u\x1b[31mR\x1b[33mY\x1b[94mB\x1b[90mG\x1b[0;2mD\x1b[0m", 100);
    _ = pane.publishIfDue(100) orelse return error.TestUnexpectedResult;
    const snap = sgtg2.beginRead(pane.slab_ro.?).?;

    // 'R' has Mocha red (#f38ba8 -> RGBA 0xFFA88BF3) and NO underline from >4;2m
    try std.testing.expectEqual(@as(u32, 'R'), snap.slot.cells[0].cp);
    try std.testing.expectEqual(@as(u32, 0xFFA88BF3), snap.slot.cells[0].fg_rgba);
    try std.testing.expectEqual(@as(u32, 0), snap.slot.cells[0].attrs & sgtg2.ATTR_UNDERLINE_MASK);
    // 'Y' has Mocha yellow (#f9e2af -> RGBA 0xFFAFE2F9)
    try std.testing.expectEqual(@as(u32, 0xFFAFE2F9), snap.slot.cells[1].fg_rgba);
    // 'B' has Mocha blue (#89b4fa -> RGBA 0xFFFAB489)
    try std.testing.expectEqual(@as(u32, 0xFFFAB489), snap.slot.cells[2].fg_rgba);
    // 'G' has Mocha surface2 (#585b70 -> RGBA 0xFF705B58)
    try std.testing.expectEqual(@as(u32, 0xFF705B58), snap.slot.cells[3].fg_rgba);
    // 'D' has SGR 2 dim applied: noticeably dimmer than full mocha_fg_rgba (#cdd6f4)
    const dim_r = snap.slot.cells[4].fg_rgba & 0xFF;
    const full_r = vt_pane.mocha_fg_rgba & 0xFF;
    try std.testing.expect(dim_r < full_r - 30 and dim_r > 80);

    // 2. Cursor-only movement (e.g. agy Space: \x1b[?25l\x1b[C\x1b[?25h) MUST trigger publish!
    try std.testing.expect(pane.publishIfDue(110) == null); // nothing changed
    pane.feedVt("\x1b[?25l\x1b[C\x1b[?25h", 120);
    const gen_sp = pane.publishIfDue(120) orelse return error.TestUnexpectedResult;
    try std.testing.expect(gen_sp > 1);
    const snap2 = sgtg2.beginRead(pane.slab_ro.?).?;
    try std.testing.expectEqual(@as(f32, @floatFromInt(@as(u32, pane.pad_x) + 6 * @as(u32, pane.cell_w))), snap2.meta.cursor_x_px);

    // 3. Colon-separated ISO-8613-3 truecolor: 38:2::17:34:51m
    pane.feedVt("\x1b[38:2::17:34:51mC", 130);
    try std.testing.expectEqual(@as(u32, 0xFF112233), pane.cells[6].fg_rgba);

    // 4. Capability queries write proper replies back to PTY master fd
    var fds: [2]i32 = .{ -1, -1 };
    const prc = std.os.linux.pipe2(&fds, .{ .NONBLOCK = true, .CLOEXEC = true });
    try std.testing.expect(@as(isize, @bitCast(prc)) == 0);
    defer _ = std.os.linux.close(fds[0]);
    pane.pty_master_fd = fds[1];
    defer {
        pane.pty_master_fd = -1;
        _ = std.os.linux.close(fds[1]);
    }
    pane.feedVt("\x1b[>q\x1b[c\x1b[?2026$p\x1b]11;?\x07\x1b[6n", 140);
    var reply_buf: [256]u8 = undefined;
    const rrc = std.os.linux.read(fds[0], &reply_buf, reply_buf.len);
    const rs: isize = @bitCast(rrc);
    try std.testing.expect(rs > 0);
    const reply = reply_buf[0..@intCast(rs)];
    try std.testing.expect(std.mem.indexOf(u8, reply, "\x1bP>|kaj ") != null);
    try std.testing.expect(std.mem.indexOf(u8, reply, "\x1b[?62;22c") != null);
    try std.testing.expect(std.mem.indexOf(u8, reply, "\x1b[?2026;2$y") != null);
    try std.testing.expect(std.mem.indexOf(u8, reply, "\x1b]11;rgb:1e1e/1e1e/2e2e\x07") != null);
    try std.testing.expect(std.mem.indexOf(u8, reply, "\x1b[1;8R") != null);
}

test "no-op resize and focus toggle avoid full-damage republish storms" {
    const gpa = std.testing.allocator;
    var pane: vt_pane.Pane = .{};
    try pane.initPtyVt(gpa, 11, 80, 24);
    defer pane.deinit(gpa);

    try pane.resizeFromPixels(gpa, 1280, 800, 192);
    const gen1 = pane.publishIfDue(100) orelse return error.TestUnexpectedResult;
    try std.testing.expect(gen1 >= 1);

    // Repeating resize with identical dimensions/scale must not mark full_dirty or republish.
    try pane.resizeFromPixels(gpa, 1280, 800, 192);
    try std.testing.expect(!pane.full_dirty);
    try std.testing.expect(pane.publishIfDue(110) == null);

    // Focus change updates FLAG_FOCUSED without FLAG_FULL_DAMAGE.
    pane.setFocused(false);
    try std.testing.expect(!pane.full_dirty);
    const gen2 = pane.publishIfDue(120) orelse return error.TestUnexpectedResult;
    try std.testing.expect(gen2 > gen1);
    const snap = sgtg2.beginRead(pane.slab_ro.?).?;
    try std.testing.expect((snap.meta.flags & sgtg2.FLAG_FOCUSED) == 0);
    try std.testing.expect((snap.meta.flags & sgtg2.FLAG_FULL_DAMAGE) == 0);
}

test "mouse selection drag, double-click word, triple-click line, highlight, and copy keys" {
    const gpa = std.testing.allocator;
    var pane: vt_pane.Pane = .{};
    try pane.initPtyVt(gpa, 12, 40, 6);
    defer pane.deinit(gpa);
    pane.scale_120 = 120; // 1x scale: 1 logical px == 1 physical px
    pane.pad_x = 10;
    pane.pad_y = 8;
    pane.cell_w = 10;
    pane.cell_h = 20;
    pane.feedVt("hello world_123 foo\r\nsecond line   \r\nthird", 100);
    _ = pane.publishIfDue(100);

    // Helper: logical 24.8 fixed coordinate for center of (col, row) at 1x scale
    const cx = struct {
        fn f(col: i32) i32 {
            return (10 + col * 10 + 5) * 256;
        }
    }.f;
    const cy = struct {
        fn f(row: i32) i32 {
            return (8 + row * 20 + 10) * 256;
        }
    }.f;

    // 1. Char drag selection across 2 lines (backward drag too)
    pane.selectionBegin(cx(6), cy(0), 1);
    try std.testing.expect(!pane.sel_has_range);
    pane.selectionDrag(cx(5), cy(1));
    pane.selectionRelease();
    try std.testing.expect(pane.sel_has_range);
    _ = pane.publishIfDue(110);
    const snap = sgtg2.beginRead(pane.slab_ro.?).?;
    // Row 0 col 6 ('w') highlighted with mocha_sel_bg_rgba + ATTR_BG_CUSTOM
    try std.testing.expectEqual(vt_pane.mocha_sel_bg_rgba, snap.slot.cells[6].bg_rgba);
    try std.testing.expect((snap.slot.cells[6].attrs & sgtg2.ATTR_BG_CUSTOM) != 0);
    // Row 0 col 5 (' ') not highlighted
    try std.testing.expectEqual(vt_pane.mocha_bg_rgba, snap.slot.cells[5].bg_rgba);

    var buf: [256]u8 = undefined;
    const n1 = pane.extractSelection(&buf);
    try std.testing.expectEqualStrings("world_123 foo\nsecond", buf[0..n1]);

    // 2. Double-click selects whole word "world_123"
    pane.selectionBegin(cx(8), cy(0), 2);
    pane.selectionRelease();
    const n2 = pane.extractSelection(&buf);
    try std.testing.expectEqualStrings("world_123", buf[0..n2]);

    // 3. Triple-click selects whole line with trailing spaces trimmed
    pane.selectionBegin(cx(2), cy(1), 3);
    pane.selectionRelease();
    const n3 = pane.extractSelection(&buf);
    try std.testing.expectEqualStrings("second line", buf[0..n3]);

    // 4. Bare single-click clears selection
    pane.selectionBegin(cx(0), cy(0), 1);
    pane.selectionRelease();
    try std.testing.expectEqual(@as(usize, 0), pane.extractSelection(&buf));

    // 5. Copy shortcuts: Ctrl+Shift+C, Ctrl+Insert (roder Cmd+C), Super+C
    try std.testing.expectEqual(wayland.KeyTranslation{ .action = .copy }, wayland.translateKey(wayland.KEY_C, .{ .ctrl = true, .shift = true }));
    try std.testing.expectEqual(wayland.KeyTranslation{ .action = .copy }, wayland.translateKey(wayland.KEY_INSERT, .{ .ctrl = true }));
    try std.testing.expectEqual(wayland.KeyTranslation{ .action = .copy }, wayland.translateKey(wayland.KEY_C, .{ .super = true }));
}

test "smooth touchpad scroll accumulator, wheel detents, alt-screen scroll, and bracketed paste" {
    // 1. Touchpad smooth scroll: sub-pixel events must accumulate instead of jumping 3 lines each
    var sa: wayland.ScrollAccumulator = .{};
    sa.onAxisSource(1); // WL_POINTER_AXIS_SOURCE_FINGER
    // 4 small upward events of 4.0 logical px each (cell_h = 17.0) -> 16 px < 17 px => 0 lines!
    for (0..4) |_| {
        try std.testing.expectEqual(@as(i32, 0), sa.onAxis(-4 * 256, 17.0));
    }
    // One more 4.0 px event -> 20 px >= 17 px => +1 line (up into scrollback), remainder ~3/17
    try std.testing.expectEqual(@as(i32, 1), sa.onAxis(-4 * 256, 17.0));
    // Direction reversal discards stale positive remainder and starts fresh downward
    try std.testing.expectEqual(@as(i32, 0), sa.onAxis(8 * 256, 17.0));
    try std.testing.expectEqual(@as(i32, -1), sa.onAxis(10 * 256, 17.0));
    // axis_stop clears fractional remainder
    try std.testing.expectEqual(@as(i32, 0), sa.onAxis(-12 * 256, 17.0));
    sa.onStop();
    try std.testing.expectEqual(@as(i32, 0), sa.onAxis(-12 * 256, 17.0));

    // 2. Discrete mouse wheel: 1 detent (v120 = -120) -> +3 lines
    sa.onStop();
    sa.onAxisSource(0); // WL_POINTER_AXIS_SOURCE_WHEEL
    sa.onAxisValue120(-120);
    try std.testing.expectEqual(@as(i32, 3), sa.onAxis(-15 * 256, 17.0));
    sa.onFrame();

    // 3. Bracketed paste (?2004h), paste-end neutralization, and alt-screen/SGR wheel routing
    const gpa = std.testing.allocator;
    var fds: [2]i32 = .{ -1, -1 };
    const prc = std.os.linux.pipe2(&fds, .{ .NONBLOCK = true, .CLOEXEC = true });
    try std.testing.expect(@as(isize, @bitCast(prc)) >= 0);
    defer _ = std.os.linux.close(fds[0]);
    defer _ = std.os.linux.close(fds[1]);

    var pane: vt_pane.Pane = .{};
    try pane.initPtyVt(gpa, 1, 20, 6);
    defer pane.deinit(gpa);
    pane.pty_master_fd = fds[1];
    defer pane.pty_master_fd = -1;

    const readPipe = struct {
        fn drain(fd: i32, out: []u8) []const u8 {
            const rc = std.os.linux.read(fd, out.ptr, out.len);
            const s: isize = @bitCast(rc);
            return if (s > 0) out[0..@intCast(s)] else "";
        }
    }.drain;

    var rbuf: [256]u8 = undefined;
    // Enable bracketed paste (?2004h) -> atomic wrapped paste with CR normalization & spoof strip
    pane.feedVt("\x1b[?2004h", 0);
    pane.pasteInput("line1\r\nline2\x1b[201~evil\nline3");
    try std.testing.expectEqualStrings("\x1b[200~line1\rline2evil\rline3\x1b[201~", readPipe(fds[0], &rbuf));

    // Disable bracketed paste (?2004l) -> direct normalized paste
    pane.feedVt("\x1b[?2004l", 0);
    pane.pasteInput("hello\nworld");
    try std.testing.expectEqualStrings("hello\rworld", readPipe(fds[0], &rbuf));

    // Alt-screen alternate scroll (?1049h, default ?1007 on) sends Up/Down arrow keys
    pane.feedVt("\x1b[?1049h", 0);
    pane.handleWheel(2, 0, 0);
    try std.testing.expectEqualStrings("\x1b[A\x1b[A", readPipe(fds[0], &rbuf));
    // SGR mouse wheel (?1000h + ?1006h)
    pane.feedVt("\x1b[?1000h\x1b[?1006h", 0);
    pane.handleWheel(-1, 0, 0);
    try std.testing.expectEqualStrings("\x1b[<65;1;1M", readPipe(fds[0], &rbuf));

    // readPlainText extracts visible lines cleanly
    pane.feedVt("\x1b[?1049l\x1b[2J\x1b[Hrow1\r\nrow2 中", 0);
    var txt: [256]u8 = undefined;
    const tn = pane.readPlainText(0, &txt);
    try std.testing.expectEqualStrings("row1\nrow2 中\n", txt[0..tn]);
}

test "pty.spawn strips SGTG2_SOCKET and KAJ_NATIVE_FD so tern/varv inbox runs in PTY mode" {
    const argv = [_][]const u8{ "/bin/sh", "-c", "printf 'S=%s;K=%s\\n' \"${SGTG2_SOCKET:-unset}\" \"${KAJ_NATIVE_FD:-unset}\"" };
    const spawned = try pty.spawnPty(80, 24, "", &argv, 9, "");
    defer _ = std.os.linux.close(spawned.master_fd);

    var out: [256]u8 = undefined;
    var total: usize = 0;
    for (0..80) |_| {
        var pfd = [_]std.os.linux.pollfd{.{ .fd = spawned.master_fd, .events = std.os.linux.POLL.IN, .revents = 0 }};
        if (@as(isize, @bitCast(std.os.linux.poll(&pfd, 1, 25))) > 0) {
            const rc = std.os.linux.read(spawned.master_fd, out[total..].ptr, out.len - total);
            const s: isize = @bitCast(rc);
            if (s <= 0) break;
            total += @intCast(s);
            if (std.mem.indexOf(u8, out[0..total], "K=unset") != null) break;
        }
    }
    try std.testing.expect(std.mem.indexOf(u8, out[0..total], "S=unset;K=unset") != null);
}

test "Primary-screen scrollback records scrolled lines, pins viewport on PTY output, and resets on keystroke" {
    const gpa = std.testing.allocator;
    var pane: vt_pane.Pane = .{};
    try pane.initPtyVt(gpa, 11, 40, 5);
    defer pane.deinit(gpa);
    pane.enableScrollback(gpa);

    // Emit 12 lines into a 5-row screen -> at least 7 lines pushed into scrollback
    for (1..13) |i| {
        var line: [32]u8 = undefined;
        const s = try std.fmt.bufPrint(&line, "line-{d}\r\n", .{i});
        pane.feedVt(s, 0);
    }
    try std.testing.expect(pane.sb_count >= 7);
    try std.testing.expectEqual(@as(usize, 0), pane.scroll_offset);

    // Wheel up scrolls viewport into scrollback
    pane.handleWheel(4, 0, 0);
    try std.testing.expectEqual(@as(usize, 4), pane.scroll_offset);

    // New PTY output arriving via scroll keeps scrolled-up viewport pinned instead of snapping to 0
    pane.feedVt("line-13\r\n", 0);
    try std.testing.expectEqual(@as(usize, 5), pane.scroll_offset);

    // User typing snaps back to bottom
    pane.writeInput("a");
    try std.testing.expectEqual(@as(usize, 0), pane.scroll_offset);

    // CSI 3 J clears scrollback
    pane.feedVt("\x1b[3J", 0);
    try std.testing.expectEqual(@as(usize, 0), pane.sb_count);
}

test "Mouse tracking modes ?1000/?1002/?1003 are independent bits and ScrollAccumulator commits on frame" {
    const gpa = std.testing.allocator;
    var pane: vt_pane.Pane = .{};
    try pane.initPtyVt(gpa, 12, 40, 10);
    defer pane.deinit(gpa);

    // Enabling ?1002 and then clearing ?1003 must NOT disable ?1002
    pane.feedVt("\x1b[?1002h\x1b[?1003l\x1b[?1006h", 0);
    try std.testing.expect(pane.modeMouseTrack());
    try std.testing.expect(pane.mode_mouse_sgr);
    pane.feedVt("\x1b[?1002l", 0);
    try std.testing.expect(!pane.modeMouseTrack());

    // Wayland v5+ frame commit: axis queued BEFORE axis_source/value120 commits cleanly on frame
    var acc: wayland.ScrollAccumulator = .{};
    acc.queueAxis(-15 * 256);
    acc.onAxisSource(0); // wheel
    acc.onAxisValue120(-120);
    try std.testing.expectEqual(@as(i32, 3), acc.commitFrame(12.0));
    try std.testing.expectEqual(@as(i32, 0), acc.commitFrame(12.0));

    // pairLogicalPx yields enough height for requested rows across 1x, 1.5x, 2x scales
    for ([_]u32{ 120, 180, 240 }) |sc| {
        try pane.resizeFromPixels(gpa, 960, 640, sc);
        const px = pane.pairLogicalPx(11);
        var pair_p: vt_pane.Pane = .{};
        try pair_p.initPtyVt(gpa, 13, 40, 11);
        defer pair_p.deinit(gpa);
        try pair_p.resizeFromPixels(gpa, 960, px, sc);
        try std.testing.expect(pair_p.rows >= 11);
    }
}

comptime {
    _ = @import("ghostty_vt_tests.zig");
}

