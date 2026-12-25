const std = @import("std");
const sgtg2 = @import("sgtg2");
const limits = @import("limits");
const tabs = @import("tabs_malm");
const ps = @import("phone_sync_malm");
const osc7577 = @import("osc7577.zig");
const hints = @import("hints.zig");
const checkpoint = @import("checkpoint.zig");
const vt_pane = @import("vt_pane.zig");
const scrollback = @import("scrollback.zig");
const phone = @import("phone.zig");
const wayland = @import("wayland.zig");
const pty = @import("pty.zig");
const ctl_args = @import("ctl_args.zig");
const segel_ipc = @import("segel_ipc.zig");
const reload = @import("reload.zig");
const kitty_gfx = @import("kitty_gfx.zig");
const kitty_gfx_core = @import("kitty_gfx_core_malm");
const edit_scrollback = @import("edit_scrollback.zig");
const kaj_main = @import("main.zig");
const lifecycle = @import("lifecycle_core_malm");
const respawn = @import("respawn.zig");
const sys = @import("sys");

/// Runs a property over fresh seeds: at least `min` cases, then on until every label of
/// `Reach` has been set. A fixed count under a random seed misses a rare label now and then
/// with nothing wrong; the cap of 50 x `min` is past any label the generator can reach.
/// Case i is seeded with base + i, so the seed a failure prints replays it as case 0.
fn runSwarm(comptime Reach: type, min: usize, ctx: anytype, case_fn: anytype) !void {
    const base: u64 = if (sys.getenv("KAJ_PROP_SEED")) |s| try std.fmt.parseInt(u64, s, 10) else std.testing.random_seed;
    var reach = std.EnumArray(Reach, bool).initFill(false);
    var i: u64 = 0;
    while (i < min or (i < 50 * min and std.mem.indexOfScalar(bool, &reach.values, false) != null)) : (i += 1) {
        var prng = std.Random.DefaultPrng.init(base +% i);
        @call(.auto, case_fn, ctx ++ .{ prng.random(), &reach }) catch |err| {
            std.debug.print("property failed in case {d}; replay with KAJ_PROP_SEED={d}\n", .{ i, base +% i });
            return err;
        };
    }
    var it = reach.iterator();
    while (it.next()) |e| if (!e.value.*) {
        std.debug.print("property never reached {s} in {d} cases; KAJ_PROP_SEED={d}\n", .{ @tagName(e.key), i, base });
        return error.ReachMissed;
    };
}

/// A directory of this test's own, so runs beside each other share no socket or file.
const TestDir = struct {
    tmp: std.testing.TmpDir,

    fn init() TestDir {
        return .{ .tmp = std.testing.tmpDir(.{}) };
    }
    fn deinit(self: *TestDir) void {
        self.tmp.cleanup();
    }
    /// The path of `leaf` in it ("" for the directory itself), NUL-terminated in `buf`.
    fn path(self: *const TestDir, buf: []u8, leaf: []const u8) ![:0]const u8 {
        return std.fmt.bufPrintSentinel(buf, ".zig-cache/tmp/{s}{s}{s}", .{ self.tmp.sub_path, if (leaf.len > 0) "/" else "", leaf }, 0);
    }
};

/// Time for the clipboard deadlines: it moves only when the code under test waits. Each
/// `arrivals` entry is when the child's next pipe event counts as happening; a wait that
/// covers it blocks until the real event, however long this machine takes to run the child.
const TestClock = struct {
    ms: i64 = 0,
    arrivals: []const i64 = &.{},
    /// After the last arrival the child still answers everything at once.
    responsive: bool = false,

    pub fn now(self: *TestClock) i64 {
        return self.ms;
    }
    pub fn wait(self: *TestClock, pfd: *[1]std.os.linux.pollfd, ms: i64) usize {
        if (self.arrivals.len > 0) {
            if (self.arrivals[0] > self.ms + ms) {
                self.ms += ms;
                return 0;
            }
            self.ms = @max(self.ms, self.arrivals[0]);
            self.arrivals = self.arrivals[1..];
            return std.os.linux.poll(pfd, 1, -1);
        }
        if (self.responsive) return std.os.linux.poll(pfd, 1, -1);
        self.ms += ms;
        return 0;
    }
    pub fn sleep(self: *TestClock, ms: i64) void {
        if (self.responsive) return pty.RealClock.sleep(.{}, 1);
        self.ms += ms;
    }
};

/// Reads the PTY until `needle` shows or the child is gone; no deadline of its own.
fn readUntil(fd: i32, buf: []u8, needle: []const u8) []const u8 {
    const linux = std.os.linux;
    var n: usize = 0;
    while (n < buf.len and std.mem.indexOf(u8, buf[0..n], needle) == null) {
        var pfd = [_]linux.pollfd{.{ .fd = fd, .events = linux.POLL.IN, .revents = 0 }};
        _ = linux.poll(&pfd, 1, -1);
        const rc = linux.read(fd, buf[n..].ptr, buf.len - n);
        const s: isize = @bitCast(rc);
        if (s < 0 and (linux.errno(rc) == .AGAIN or linux.errno(rc) == .INTR)) continue;
        if (s <= 0) break;
        n += @intCast(s);
    }
    return buf[0..n];
}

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

fn signedResume(token: []const u8, argv: []const []const u8, cwd: []const u8, out: []u8) ![]const u8 {
    var body_buf: [512]u8 = undefined;
    var w: usize = 0;
    w += (try std.fmt.bufPrint(body_buf[w..], "pid=7:time=1:argv=", .{})).len;
    for (argv, 0..) |a, i| {
        if (i > 0) {
            body_buf[w] = ',';
            w += 1;
        }
        w += std.base64.standard.Encoder.encode(body_buf[w..], a).len;
    }
    w += (try std.fmt.bufPrint(body_buf[w..], ":cwd=", .{})).len;
    w += std.base64.standard.Encoder.encode(body_buf[w..], cwd).len;
    var mac: [64]u8 = undefined;
    osc7577.computeMacHex(body_buf[0..w], token, &mac);
    return std.fmt.bufPrint(out, "\x1b]7577;{s}:mac={s}\x1b\\", .{ body_buf[0..w], mac });
}

test "agy reports its conversation over OSC 7577; the pane keeps it across a checkpoint round-trip" {
    const gpa = std.testing.allocator;
    var pane: vt_pane.Pane = .{};
    try pane.initPtyVt(gpa, 3, 80, 24);
    defer pane.deinit(gpa);
    osc7577.generateToken(&pane.osc7577_token);

    const conv = "7b7111d1-5fdb-4983-b7dd-d13dcff0217c";
    var seq_buf: [1024]u8 = undefined;
    const seq = try signedResume(&pane.osc7577_token, &.{ "agy", "--conversation", conv }, "/home/engstrand/guix", &seq_buf);
    try std.testing.expect(!pane.resume_dirty);
    pane.feedVt(seq, 10);
    try std.testing.expect(pane.resume_dirty);
    try std.testing.expectEqualStrings("agy", pane.resume_rec.arg(0));
    try std.testing.expectEqualStrings("--conversation", pane.resume_rec.arg(1));
    try std.testing.expectEqualStrings(conv, pane.resume_rec.arg(2));

    // The same record again (say a new prompt) is not a change.
    pane.resume_dirty = false;
    pane.feedVt(seq, 15);
    try std.testing.expect(!pane.resume_dirty);

    // A record signed with another pane's token changes nothing.
    var other: [43]u8 = undefined;
    osc7577.generateToken(&other);
    const forged = try signedResume(&other, &.{ "agy", "--conversation", "x" }, "/tmp", &seq_buf);
    pane.feedVt(forged, 20);
    try std.testing.expect(!pane.resume_dirty);
    try std.testing.expectEqualStrings(conv, pane.resume_rec.arg(2));

    // Checkpoint, parse back, and seed the restored pane the way restore does:
    // a second checkpoint without any new report still names the conversation.
    var edn_buf: [4096]u8 = undefined;
    const edn = try checkpoint.formatCheckpointEdn(0, &.{.{
        .pane_id = 3,
        .title = "agy",
        .cwd = pane.resume_rec.cwd(),
        .argv0 = pane.resume_rec.arg(0),
        .arg1 = pane.resume_rec.arg(1),
        .arg2 = pane.resume_rec.arg(2),
    }}, &edn_buf);
    var restored: [2]checkpoint.RestoredPane = @splat(.{});
    const parsed = checkpoint.parseCheckpointEdn(edn, &restored);
    try std.testing.expectEqual(@as(usize, 1), parsed.count);
    const r = &restored[0];
    const seed = osc7577.recordFromArgv(&.{ r.argv0(), r.arg1(), r.arg2() }, r.cwd());
    try std.testing.expect(seed.valid);
    try std.testing.expectEqualStrings("agy", seed.arg(0));
    try std.testing.expectEqualStrings("--conversation", seed.arg(1));
    try std.testing.expectEqualStrings(conv, seed.arg(2));
    try std.testing.expectEqualStrings("/home/engstrand/guix", seed.cwd());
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

    // Tiny-finger hints extract URL and hex hash with pixel rects from the shown frame
    var surface: vt_pane.SurfaceText = undefined;
    try std.testing.expect(pane.readSurface(&surface));
    var matches: [limits.hints_max]hints.HintMatch = undefined;
    var text_buf: [sgtg2.MAX_CELLS]u8 = undefined;
    const n_hints = hints.extract(&surface, &matches, &text_buf);
    try std.testing.expectEqual(@as(usize, 2), n_hints);
    try std.testing.expectEqualStrings("https://example.org/docs/sgtg", matches[0].text);
    try std.testing.expectEqualStrings("deadbeef42", matches[1].text);

    // `kaj ctl hints` reply: parseable JSON with each match's pixel rect, and
    // still parseable (with fewer matches) when the reply buffer is too small.
    const Reply = struct { ok: bool, pane_id: u32, hints: []const struct { row: u16, col: u16, x: f32, y: f32, w: f32, h: f32, text: []const u8 } };
    var rbuf: [4096]u8 = undefined;
    const full = try std.json.parseFromSlice(Reply, gpa, hints.writeReply(&rbuf, 7, matches[0..n_hints]), .{});
    defer full.deinit();
    try std.testing.expectEqual(@as(u32, 7), full.value.pane_id);
    try std.testing.expectEqual(@as(usize, 2), full.value.hints.len);
    try std.testing.expectEqualStrings("https://example.org/docs/sgtg", full.value.hints[0].text);
    try std.testing.expectEqual(@as(f32, @floatFromInt(29 * @as(u32, pane.cell_w))), full.value.hints[0].w);
    try std.testing.expectEqual(@as(f32, @floatFromInt(pane.cell_h)), full.value.hints[0].h);
    try std.testing.expectEqual(matches[1].x_px, full.value.hints[1].x);
    var small: [128]u8 = undefined;
    const cut = try std.json.parseFromSlice(Reply, gpa, hints.writeReply(&small, 7, matches[0..n_hints]), .{});
    defer cut.deinit();
    try std.testing.expectEqual(@as(usize, 1), cut.value.hints.len);

    // Phone delta-sync: laptop owns PTY size; <= 2 frames in flight; coalescing on slow ACK
    var pc: phone.PhoneClient = .{ .pane_id = 1 };
    try std.testing.expect(!pc.mayResizePty(true));
    pc.fit_to_phone = true;
    try std.testing.expect(!pc.mayResizePty(true)); // still false while laptop mapped!
    try std.testing.expect(pc.mayResizePty(false)); // allowed only when laptop unmapped + fit_to_phone

    var fbuf: [16384]u8 = undefined;
    pc.onPaneUpdated(1, @splat(1), true);
    const f1 = pc.buildNextFrame(pane.slab_ro.?, .{}, &fbuf) orelse return error.TestUnexpectedResult;
    const h1 = try sgtg2.readPhoneHeader(f1);
    try std.testing.expectEqual(@as(u64, 1), h1.gen);
    try std.testing.expect((h1.flags & sgtg2.PHONE_FLAG_KEYFRAME) != 0);

    // Publish gen 2 -> in-flight = 2
    pc.onPaneUpdated(2, @splat(1), false);
    _ = pc.buildNextFrame(pane.slab_ro.?, .{}, &fbuf) orelse return error.TestUnexpectedResult;
    // Publish gen 3 & 4 while 2 unacked -> MUST hold (coalesce)!
    pc.onPaneUpdated(3, @splat(1), false);
    pc.onPaneUpdated(4, @splat(2), false);
    try std.testing.expect(pc.buildNextFrame(pane.slab_ro.?, .{}, &fbuf) == null);

    // ACK gen 1 -> sends single coalesced delta at gen 4
    pc.onAck(1);
    const f4 = pc.buildNextFrame(pane.slab_ro.?, .{ .has_structured_val = true }, &fbuf) orelse return error.TestUnexpectedResult;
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
    const a = wayland.translateKey(wayland.KEY_A, .{}, 0, false);
    try std.testing.expectEqualStrings("a", a.bytes.buf[0..a.bytes.len]);
    const cap_a = wayland.translateKey(wayland.KEY_A, .{ .shift = true }, 0, false);
    try std.testing.expectEqualStrings("A", cap_a.bytes.buf[0..cap_a.bytes.len]);

    // Ctrl+C -> 0x03
    const ctrl_c = wayland.translateKey(wayland.KEY_C, .{ .ctrl = true }, 0, false);
    try std.testing.expectEqual(@as(u8, 0x03), ctrl_c.bytes.buf[0]);

    // Ctrl+Up -> \x1b[1;5A
    const ctrl_up = wayland.translateKey(wayland.KEY_UP, .{ .ctrl = true }, 0, false);
    try std.testing.expectEqualStrings("\x1b[1;5A", ctrl_up.bytes.buf[0..ctrl_up.bytes.len]);

    // Super+Left / Super+Right -> Ctrl-A / Ctrl-E (matching ghostty/config)
    const s_left = wayland.translateKey(wayland.KEY_LEFT, .{ .super = true }, 0, false);
    try std.testing.expectEqual(@as(u8, 0x01), s_left.bytes.buf[0]);
    const s_right = wayland.translateKey(wayland.KEY_RIGHT, .{ .super = true }, 0, false);
    try std.testing.expectEqual(@as(u8, 0x05), s_right.bytes.buf[0]);

    // Shortcuts
    try std.testing.expectEqual(wayland.ActionKind.paste, wayland.translateKey(wayland.KEY_V, .{ .ctrl = true, .shift = true }, 0, false).action);
    try std.testing.expectEqual(wayland.ActionKind.tab_new, wayland.translateKey(wayland.KEY_T, .{ .ctrl = true, .shift = true }, 0, false).action);
    try std.testing.expectEqual(@as(i32, 10), wayland.translateKey(wayland.KEY_PAGEUP, .{ .shift = true }, 0, false).scroll);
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
    try pane.spawnPty("/tmp", &.{ "/bin/sh", "-c", "printf KAJ_PTY_OK" }, &.{});
    var found = false;
    var tries: usize = 0;
    while (true) : (tries += 1) {
        var pfd = [_]std.os.linux.pollfd{.{ .fd = pane.pty_master_fd, .events = std.os.linux.POLL.IN, .revents = 0 }};
        _ = std.os.linux.poll(&pfd, 1, -1);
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
    pane.setFocused(true);
    try std.testing.expect(!pane.full_dirty);
    const gen2 = pane.publishIfDue(120) orelse return error.TestUnexpectedResult;
    try std.testing.expect(gen2 > gen1);
    const snap = sgtg2.beginRead(pane.slab_ro.?).?;
    try std.testing.expect((snap.meta.flags & sgtg2.FLAG_FOCUSED) != 0);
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
    try std.testing.expectEqual(wayland.KeyTranslation{ .action = .copy }, wayland.translateKey(wayland.KEY_C, .{ .ctrl = true, .shift = true }, 0, false));
    try std.testing.expectEqual(wayland.KeyTranslation{ .action = .copy }, wayland.translateKey(wayland.KEY_INSERT, .{ .ctrl = true }, 0, false));
    try std.testing.expectEqual(wayland.KeyTranslation{ .action = .copy }, wayland.translateKey(wayland.KEY_C, .{ .super = true }, 0, false));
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

/// Asked in a pane the compositor has not spoken of, asked after the focus came, changes
/// and repeats while on, changes while off, and a reset while on.
const FocusReach = enum { new_pane, asked_late, changed, same, silent, reset_on };

fn focusReportCase(gpa: std.mem.Allocator, r: std.Random, reach: *std.EnumArray(FocusReach, bool)) !void {
    const linux = std.os.linux;
    const Op = enum { focus, ask, stop, reset, query, text };
    var fds: [2]i32 = .{ -1, -1 };
    try std.testing.expect(@as(isize, @bitCast(linux.pipe2(&fds, .{ .NONBLOCK = true, .CLOEXEC = true }))) >= 0);
    defer _ = linux.close(fds[0]);
    defer _ = linux.close(fds[1]);
    var pane: vt_pane.Pane = .{};
    try pane.initPtyVt(gpa, 1, 20, 6);
    defer pane.deinit(gpa);
    pane.pty_master_fd = fds[1];
    defer pane.pty_master_fd = -1;

    var has = false; // the compositor's word; it has given none for a new pane
    var told = false; // the compositor has said something
    var on = false;
    // Swarm: each case leaves some ops out, never asking.
    var active: [@typeInfo(Op).@"enum".field_names.len]bool = undefined;
    for (&active) |*a| a.* = r.uintLessThan(u32, 4) != 0;
    active[@backingInt(Op.ask)] = true;
    for (0..r.intRangeAtMost(usize, 1, 40)) |_| {
        const op = r.enumValue(Op);
        if (!active[@backingInt(op)]) continue;
        var want: []const u8 = "";
        const word: []const u8 = if (has) "\x1b[I" else "\x1b[O";
        switch (op) {
            .focus => {
                const f = r.boolean();
                if (on and f != has) want = if (f) "\x1b[I" else "\x1b[O";
                if (on and f != has) reach.set(.changed, true);
                if (on and f == has) reach.set(.same, true);
                if (!on and f != has) reach.set(.silent, true);
                has = f;
                told = true;
                pane.setFocused(f);
            },
            .ask => {
                if (!told) reach.set(.new_pane, true);
                if (has and !on) reach.set(.asked_late, true);
                on = true;
                want = word;
                pane.feedVt("\x1b[?1004h", 0);
            },
            .stop => {
                on = false;
                pane.feedVt("\x1b[?1004l", 0);
            },
            .reset => {
                if (on) reach.set(.reset_on, true);
                on = false;
                pane.feedVt("\x1bc", 0);
            },
            .query => {
                want = if (on) "\x1b[?1004;1$y" else "\x1b[?1004;2$y";
                pane.feedVt("\x1b[?1004$p", 0);
            },
            .text => pane.feedVt("row\r\n", 0),
        }
        var buf: [64]u8 = undefined;
        const got: isize = @bitCast(linux.read(fds[0], &buf, buf.len));
        try std.testing.expectEqualStrings(want, if (got > 0) buf[0..@intCast(got)] else "");
    }
}

test "focus reports (?1004) property: a program that turns them on always knows whether its pane has the keyboard" {
    // jjui refreshes its log on focus-in, and a Tern pair frames the pane the keys
    // go to, also when the focus arrived before the program asked.
    try runSwarm(FocusReach, 200, .{std.testing.allocator}, focusReportCase);
}

test "pty.spawn strips SGTG2_SOCKET and provides fresh KAJ_NATIVE_FD socketpair" {
    const argv = [_][]const u8{ "/bin/sh", "-c", "printf 'S=%s;K=%s\\n' \"${SGTG2_SOCKET:-unset}\" \"${KAJ_NATIVE_FD:-unset}\"" };
    const spawned = try pty.spawnPty(80, 24, "", &argv, &.{}, 9, "");
    defer _ = std.os.linux.close(spawned.master_fd);
    defer _ = std.os.linux.close(spawned.native_ctrl_fd);
    try std.testing.expect(spawned.native_ctrl_fd >= 0);

    var out: [256]u8 = undefined;
    const text = readUntil(spawned.master_fd, &out, "\n");
    try std.testing.expect(std.mem.indexOf(u8, text, "S=unset;K=") != null);
    try std.testing.expect(std.mem.indexOf(u8, text, "K=unset") == null);
    const k_pos = std.mem.indexOf(u8, text, ";K=").? + 3;
    var end = k_pos;
    while (end < text.len and text[end] >= '0' and text[end] <= '9') : (end += 1) {}
    const child_fd = try std.fmt.parseInt(i32, text[k_pos..end], 10);
    try std.testing.expect(child_fd >= 3);
}

test "pty.processName prefers argv[0] basename and falls back to comm" {
    const cases = [_]struct { cmdline: []const u8, comm: []const u8, want: []const u8 }{
        // skal's wrapper: exec -a skal …/bin/bb -cp … -m skal.main
        .{ .cmdline = "skal\x00-cp\x00/x/src\x00-m\x00skal.main\x00", .comm = "bb\n", .want = "skal" },
        .{ .cmdline = "/gnu/store/abc-nvim/bin/nvim\x00file\x00", .comm = "nvim\n", .want = "nvim" },
        .{ .cmdline = "-bash\x00", .comm = "bash\n", .want = "bash" },
        .{ .cmdline = "sshd: user@pts/0\x00", .comm = "sshd\n", .want = "sshd" },
        .{ .cmdline = "", .comm = "kworker\n", .want = "kworker" },
        .{ .cmdline = "-\x00", .comm = "sh\n", .want = "sh" },
        .{ .cmdline = "/x/bin/\x00", .comm = "sh\n", .want = "sh" },
    };
    for (cases) |c| try std.testing.expectEqualStrings(c.want, pty.processName(c.cmdline, c.comm));
}

test "pty.foregroundName reports exec -a name of the foreground process, not the binary" {
    const argv = [_][]const u8{ "/bin/sh", "-c", "exec -a skal /bin/sh -c 'echo ready; read x'" };
    const spawned = try pty.spawnPty(80, 24, "", &argv, &.{}, 9, "");
    defer _ = std.os.linux.close(spawned.master_fd);
    defer _ = std.os.linux.close(spawned.native_ctrl_fd);
    defer {
        pty.sendHup(spawned.child_pid);
        var st: i32 = 0;
        _ = std.os.linux.wait4(spawned.child_pid, &st, 0, null);
    }
    var buf: [64]u8 = undefined;
    var out: [64]u8 = undefined;
    _ = readUntil(spawned.master_fd, &out, "ready"); // printed after the exec
    try std.testing.expectEqualStrings("skal", pty.foregroundName(spawned.master_fd, &buf) orelse "");
}

test "pty.runCapture never blocks past its deadline when the child hangs (wl-paste freeze regression)" {
    // Reproduces the 2026-12-19 freeze: wl-paste wrote nothing and never exited
    // because the clipboard owner never answered; kaj sat in a blocking wait4.
    // The hung children never exit, so a wait that skips the clock hangs the test.
    const cases = [_]struct { script: [*:0]const u8, arrivals: []const i64, want: []const u8 }{
        .{ .script = "exec sleep infinity", .arrivals = &.{}, .want = "" }, // silent and hung
        .{ .script = "printf hi; exec sleep infinity", .arrivals = &.{0}, .want = "hi" }, // partial output, then hung
        .{ .script = "sleep 2 & printf gc", .arrivals = &.{0}, .want = "gc" }, // exits, but a grandchild keeps stdout open
    };
    for (cases) |c| {
        const argv = [_:null]?[*:0]const u8{ "/bin/sh", "-c", c.script };
        var out: [64]u8 = undefined;
        var clock: TestClock = .{ .arrivals = c.arrivals };
        const n = pty.runCapture(&clock, &argv, &out, 200);
        try std.testing.expectEqualStrings(c.want, out[0..n]);
        try std.testing.expectEqual(@as(i64, 200), clock.ms);
    }
}

test "pty.runCapture waits for slow-but-finite output until EOF" {
    // The old 20 ms idle cutoff returned an empty paste for owners slower than that.
    const argv = [_:null]?[*:0]const u8{ "/bin/sh", "-c", "printf ok" };
    var out: [64]u8 = undefined;
    var clock: TestClock = .{ .arrivals = &.{ 1990, 1999 }, .responsive = true };
    const n = pty.runCapture(&clock, &argv, &out, 2000);
    try std.testing.expectEqualStrings("ok", out[0..n]);
}

const CopyReach = enum { over_a_pipe, replaced_unread, last_unread, last_published };

/// Copies in a row, each to a program that publishes its text or one that never reads it.
fn copyCase(gpa: std.mem.Allocator, rand: std.Random, reach: *std.EnumArray(CopyReach, bool)) !void {
    var dir = TestDir.init();
    defer dir.deinit();
    var path_buf: [256]u8 = undefined;
    const path = try dir.path(&path_buf, "clipboard");
    var writer: pty.ClipboardWriter = .{};
    defer writer.cancel();

    const max_text = 200 * 1024; // three pipe buffers
    const text = try gpa.alloc(u8, max_text);
    defer gpa.free(text);
    const n = rand.intRangeAtMost(usize, 1, 4);
    for (0..n) |k| {
        const len = if (rand.boolean()) rand.intRangeAtMost(usize, 1, 80) else rand.intRangeAtMost(usize, 1, max_text);
        rand.bytes(text[0..len]);
        const stuck = rand.boolean();
        const argv = [_:null]?[*:0]const u8{ "/bin/sh", "-c", if (stuck) "exec sleep infinity" else "exec cat >\"$0\"", path };
        // A start that waited for the program would hang here on a stuck one.
        try std.testing.expect(writer.start(&argv, text[0..len]));
        if (len > 64 * 1024) reach.set(.over_a_pipe, true);
        if (stuck and k + 1 < n) reach.set(.replaced_unread, true);
        if (k + 1 < n) continue;

        if (stuck) {
            reach.set(.last_unread, true);
            var clock: TestClock = .{};
            writer.settle(&clock, 200);
            try std.testing.expectEqual(@as(i64, 200), clock.ms);
            try std.testing.expect(writer.running()); // a slow copy is late, never lost
        } else {
            reach.set(.last_published, true);
            var clock: TestClock = .{ .responsive = true };
            writer.settle(&clock, 200);
            try std.testing.expect(!writer.running());
            const got = try std.Io.Dir.cwd().readFileAlloc(std.testing.io, path, gpa, .unlimited);
            defer gpa.free(got);
            try std.testing.expectEqualSlices(u8, text[0..len], got);
        }
    }
}

test "copy property: never waits for the program, and the last copy is published whole however slow it is" {
    try runSwarm(CopyReach, 40, .{std.testing.allocator}, copyCase);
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
    try std.testing.expect(pane.sbCount() >= 7);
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
    try std.testing.expectEqual(@as(usize, 0), pane.sbCount());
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

test "KAJ_NATIVE_FD socketpair native_bind, attach/drop_image surface_id rewrite, native_value_put, and detach revert" {
    const gpa = std.testing.allocator;
    const linux = std.os.linux;

    var pane: vt_pane.Pane = .{};
    try pane.initPtyVt(gpa, 42, 80, 24);
    defer pane.deinit(gpa);
    pane.wl_surface_id = 77;

    // Mock segel SGTG v2 socketpair
    var segel_sv: [2]i32 = .{ -1, -1 };
    try std.testing.expect(@as(isize, @bitCast(linux.socketpair(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.NONBLOCK | linux.SOCK.CLOEXEC, 0, &segel_sv))) == 0);
    defer _ = linux.close(segel_sv[1]);
    var segel: segel_ipc.SegelIpc = .{ .sgtg_fd = segel_sv[0] };
    defer segel.deinit();

    // Native child control socketpair (KAJ_NATIVE_FD)
    var native_sv: [2]i32 = .{ -1, -1 };
    try std.testing.expect(@as(isize, @bitCast(linux.socketpair(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.NONBLOCK | linux.SOCK.CLOEXEC, 0, &native_sv))) == 0);
    pane.native_ctrl_fd = native_sv[0];
    var child_fd: i32 = native_sv[1];
    defer if (child_fd >= 0) {
        _ = linux.close(child_fd);
    };

    // Temp state dir for values/<pane-id>.edn
    var tmp = TestDir.init();
    defer tmp.deinit();
    var state_dir_buf: [128]u8 = undefined;
    const state_dir = try tmp.path(&state_dir_buf, "");

    // 1. Native child sends KajOp.native_bind with [slab_fd, wake_fd, input_fd]
    const n_slab = try sgtg2.createSealedMemfd("test-native-slab", @sizeOf(sgtg2.Sgtg2Slab));
    defer _ = linux.close(n_slab);
    const n_wake = try sgtg2.createWakeEventfd();
    defer _ = linux.close(n_wake);
    const n_input = try sgtg2.createSealedMemfd("test-native-input", @sizeOf(sgtg2.InputRing));
    defer _ = linux.close(n_input);

    try sgtg2.sendMsgWithFds(child_fd, .{
        .opcode = @intFromEnum(sgtg2.KajOp.native_bind),
        .payload_len = 0,
    }, &.{}, &.{ n_slab, n_wake, n_input });

    try std.testing.expect(pane.handleNativeControl(gpa, &segel, state_dir, 100));
    try std.testing.expectEqual(vt_pane.PaneMode.native_sgtg2, pane.mode);
    try std.testing.expect(pane.vt_slab_rw != null);
    try std.testing.expect(pane.input_fd >= 0);

    // Verify segel received attach_surface with pane_id=42, flags=1, tag="kaj-pane-42", and 3 fds
    var r_fds: [sgtg2.MAX_CTRL_FDS]i32 = @splat(-1);
    const msg1 = try sgtg2.recvMsgWithFdsAlloc(segel_sv[1], gpa, 4096, &r_fds);
    defer gpa.free(msg1.payload);
    defer {
        for (0..msg1.fd_count) |k| _ = linux.close(r_fds[k]);
    }
    try std.testing.expectEqual(@intFromEnum(sgtg2.KajOp.attach_surface), msg1.hdr.opcode);
    try std.testing.expectEqual(@as(usize, 3), msg1.fd_count);
    var att: sgtg2.AttachSurfacePayload = undefined;
    @memcpy(std.mem.asBytes(&att), msg1.payload);
    try std.testing.expectEqual(@as(u64, 42), att.surface_id);
    try std.testing.expectEqual(@as(u32, 77), att.wl_surface_id);
    try std.testing.expectEqual(@as(u32, 1), att.flags);
    try std.testing.expectEqualStrings("kaj-pane-42", std.mem.sliceTo(&att.tag, 0));

    // 2. Native child sends attach_image with spoofed surface_id=9999 -> must be rewritten to 42!
    const img_fd = try kitty_gfx.createSealedRgbaMemfd(&[_]u8{ 255, 0, 0, 255 });
    defer _ = linux.close(img_fd);
    const img_req: sgtg2.AttachImagePayload = .{
        .surface_id = 9999,
        .image_id = 7,
        .width = 1,
        .height = 1,
        .stride = 4,
    };
    try sgtg2.sendMsgWithFds(child_fd, .{
        .opcode = @intFromEnum(sgtg2.KajOp.attach_image),
        .payload_len = @sizeOf(sgtg2.AttachImagePayload),
    }, std.mem.asBytes(&img_req), &.{img_fd});

    // 3. Native child sends drop_image with spoofed surface_id=9999 -> must be rewritten to 42!
    const drop_req: sgtg2.DropImagePayload = .{ .surface_id = 9999, .image_id = 7 };
    try sgtg2.sendMsgWithFds(child_fd, .{
        .opcode = @intFromEnum(sgtg2.KajOp.drop_image),
        .payload_len = @sizeOf(sgtg2.DropImagePayload),
    }, std.mem.asBytes(&drop_req), &.{});

    // 4. Native child sends native_value_put EDN
    const val_edn = "{:op :ls :count 3}\n";
    try sgtg2.sendMsgWithFds(child_fd, .{
        .opcode = @intFromEnum(sgtg2.KajOp.native_value_put),
        .payload_len = val_edn.len,
    }, val_edn, &.{});

    try std.testing.expect(pane.handleNativeControl(gpa, &segel, state_dir, 110));

    // Check forwarded attach_image
    r_fds = @splat(-1);
    const msg2 = try sgtg2.recvMsgWithFdsAlloc(segel_sv[1], gpa, 4096, &r_fds);
    defer gpa.free(msg2.payload);
    defer {
        for (0..msg2.fd_count) |k| _ = linux.close(r_fds[k]);
    }
    try std.testing.expectEqual(@intFromEnum(sgtg2.KajOp.attach_image), msg2.hdr.opcode);
    try std.testing.expectEqual(@as(usize, 1), msg2.fd_count);
    var att_img: sgtg2.AttachImagePayload = undefined;
    @memcpy(std.mem.asBytes(&att_img), msg2.payload);
    try std.testing.expectEqual(@as(u64, 42), att_img.surface_id);
    try std.testing.expectEqual(@as(u32, 7), att_img.image_id);

    // Check forwarded drop_image
    r_fds = @splat(-1);
    const msg3 = try sgtg2.recvMsgWithFdsAlloc(segel_sv[1], gpa, 4096, &r_fds);
    defer gpa.free(msg3.payload);
    try std.testing.expectEqual(@intFromEnum(sgtg2.KajOp.drop_image), msg3.hdr.opcode);
    var drop_img: sgtg2.DropImagePayload = undefined;
    @memcpy(std.mem.asBytes(&drop_img), msg3.payload);
    try std.testing.expectEqual(@as(u64, 42), drop_img.surface_id);
    try std.testing.expectEqual(@as(u32, 7), drop_img.image_id);

    // Check persisted value EDN
    try std.testing.expectEqualStrings(val_edn, pane.last_value_edn.?);
    var vpath_buf: [200]u8 = undefined;
    const vpath = try std.fmt.bufPrint(&vpath_buf, "{s}/values/42.edn", .{state_dir});
    var vread_buf: [128]u8 = undefined;
    const vdisk = checkpoint.readFileToBuf(vpath, &vread_buf) orelse return error.TestUnexpectedResult;
    try std.testing.expectEqualStrings(val_edn, vdisk);

    // 5. Native child closes socket -> kaj reverts cleanly to .pty_vt and, once the hand-back is
    // over, re-attaches VT slab to segel
    _ = linux.close(child_fd);
    child_fd = -1;
    try std.testing.expect(pane.handleNativeControl(gpa, &segel, state_dir, 120));
    try std.testing.expectEqual(vt_pane.PaneMode.pty_vt, pane.mode);
    try std.testing.expect(pane.slab_rw != null);
    try std.testing.expectEqual(pane.vt_slab_fd, pane.slab_fd);
    try std.testing.expectEqual(@as(i32, -1), pane.input_fd);

    pane.reattachIfDue(&segel, 120 + vt_pane.hand_back_max_ms);
    r_fds = @splat(-1);
    const msg4 = try sgtg2.recvMsgWithFdsAlloc(segel_sv[1], gpa, 4096, &r_fds);
    defer gpa.free(msg4.payload);
    defer {
        for (0..msg4.fd_count) |k| _ = linux.close(r_fds[k]);
    }
    try std.testing.expectEqual(@intFromEnum(sgtg2.KajOp.attach_surface), msg4.hdr.opcode);
    try std.testing.expectEqual(@as(usize, 2), msg4.fd_count);
    @memcpy(std.mem.asBytes(&att), msg4.payload);
    try std.testing.expectEqual(@as(u64, 42), att.surface_id);
    try std.testing.expectEqual(@as(u32, 0), att.flags);
}

test "property: a native child is told the padding and cells the pane's own text has, whatever its size (T889)" {
    // Oracle: the pane's own frame, which segel draws at pad_x, pad_y in cells of cell_w x cell_h,
    // and the window's pixels, worked out here from its logical size and scale.
    const gpa = std.testing.allocator;
    const linux = std.os.linux;
    const seed: u64 = 889;
    var prng = std.Random.DefaultPrng.init(seed);
    const rnd = prng.random();
    var reach: struct { fits: usize = 0, tiny: usize = 0, same: usize = 0, late_bind: usize = 0 } = .{};
    for (0..60) |case| {
        errdefer std.debug.print("seed {d} case {d}\n", .{ seed, case });
        var pane: vt_pane.Pane = .{};
        try pane.initPtyVt(gpa, 44, 80, 24);
        defer pane.deinit(gpa);
        const slab = try sgtg2.createSealedMemfd("test-placed", @sizeOf(sgtg2.Sgtg2Slab));
        const wake = try sgtg2.createWakeEventfd();
        const input = try sgtg2.createSealedMemfd("test-placed-in", @sizeOf(sgtg2.InputRing));
        const ring = try sgtg2.mmapInputRing(input, true);
        defer sgtg2.munmapInputRing(ring);
        ring.* = .{};
        // The pane owns the three once bound.
        var bound = false;
        defer if (!bound) for ([_]i32{ slab, wake, input }) |fd| {
            _ = linux.close(fd);
        };
        const steps = rnd.intRangeAtMost(usize, 1, 12);
        const bind_at = rnd.uintLessThan(usize, steps);
        var told: ?sgtg2.InputEvent = null;
        var own: sgtg2.FrameMeta = undefined;
        var w: u32 = 960;
        var h: u32 = 640;
        var sc: u32 = 192;
        for (0..steps) |step| {
            switch (rnd.uintLessThan(u8, 4)) {
                0 => sc = ([_]u32{ 60, 120, 150, 180, 192, 240, 300, 600 })[rnd.uintLessThan(usize, 8)],
                1 => reach.same += 1,
                else => {
                    w = if (rnd.uintLessThan(u8, 5) == 0) rnd.intRangeAtMost(u32, 1, 60) else rnd.intRangeAtMost(u32, 61, 1700);
                    h = if (rnd.uintLessThan(u8, 5) == 0) rnd.intRangeAtMost(u32, 1, 60) else rnd.intRangeAtMost(u32, 61, 1000);
                },
            }
            try pane.resizeFromPixels(gpa, w, h, sc);
            // The frame the pane itself would show here: a native child leaves it unpublished.
            if (!bound) {
                _ = pane.publishIfDue(@intCast(step * 10_000));
                const sl = pane.slab_rw.?;
                own = sl.slots[sl.hdr.published_slot].meta;
            } else {
                var twin: vt_pane.Pane = .{};
                try twin.initPtyVt(gpa, 45, 80, 24);
                defer twin.deinit(gpa);
                try twin.resizeFromPixels(gpa, w, h, sc);
                _ = twin.publishIfDue(0);
                const sl = twin.slab_rw.?;
                own = sl.slots[sl.hdr.published_slot].meta;
            }
            if (step == bind_at) {
                try pane.bindNativeSgtg2(slab, wake, input);
                bound = true;
                reach.late_bind += @intFromBool(step > 0);
            }
            while (ring.pop()) |ev| {
                try std.testing.expectEqual(@intFromEnum(sgtg2.InputKind.resize), ev.kind);
                told = ev;
            }
            if (!bound) {
                try std.testing.expect(told == null);
                continue;
            }
            const ev = told orelse return error.TestUnexpectedResult;
            try std.testing.expectEqual(@as(f32, @floatFromInt(own.pad_x)), ev.x_px);
            try std.testing.expectEqual(@as(f32, @floatFromInt(own.pad_y)), ev.y_px);
            try std.testing.expectEqual(@as(f32, @floatFromInt(own.cell_w)), ev.dx_px);
            try std.testing.expectEqual(@as(f32, @floatFromInt(own.cell_h)), ev.dy_px);
            try std.testing.expect(ev.x_px > 0 and ev.y_px > 0);
            // The whole pane, padding and part cells too.
            try std.testing.expectEqual([2]u32{ (w * sc + 60) / 120, (h * sc + 60) / 120 }, [2]u32{ ev.width, ev.height });
            // Below 8 by 4 cells the grid stops shrinking with the window.
            if (pane.cols == 8 or pane.rows == 4) {
                reach.tiny += 1;
                continue;
            }
            const scale = @as(f32, @floatFromInt(sc)) / 120;
            try std.testing.expect(2 * ev.x_px + ev.dx_px * @as(f32, @floatFromInt(pane.cols)) <= @as(f32, @floatFromInt(w)) * scale + 0.51);
            try std.testing.expect(2 * ev.y_px + ev.dy_px * @as(f32, @floatFromInt(pane.rows)) <= @as(f32, @floatFromInt(h)) * scale + 0.51);
            reach.fits += 1;
        }
    }
    inline for (@typeInfo(@TypeOf(reach)).@"struct".field_names) |f| try std.testing.expect(@field(reach, f) > 10);
}

test "native_bind maps input_fd; kaj-originated input reaches PTY and InputRing once; detach_surface unmaps and reverts" {
    const gpa = std.testing.allocator;
    const linux = std.os.linux;

    var pane: vt_pane.Pane = .{};
    try pane.initPtyVt(gpa, 43, 80, 24);
    defer pane.deinit(gpa);

    // PTY stand-in: kaj writes the master side; the native child reads the other end.
    var pty_pipe: [2]i32 = .{ -1, -1 };
    try std.testing.expect(@as(isize, @bitCast(linux.pipe2(&pty_pipe, .{ .NONBLOCK = true, .CLOEXEC = true }))) == 0);
    defer _ = linux.close(pty_pipe[0]);
    pane.pty_master_fd = pty_pipe[1];

    var segel_sv: [2]i32 = .{ -1, -1 };
    try std.testing.expect(@as(isize, @bitCast(linux.socketpair(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.NONBLOCK | linux.SOCK.CLOEXEC, 0, &segel_sv))) == 0);
    defer _ = linux.close(segel_sv[1]);
    var segel: segel_ipc.SegelIpc = .{ .sgtg_fd = segel_sv[0] };
    defer segel.deinit();

    var native_sv: [2]i32 = .{ -1, -1 };
    try std.testing.expect(@as(isize, @bitCast(linux.socketpair(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.NONBLOCK | linux.SOCK.CLOEXEC, 0, &native_sv))) == 0);
    pane.native_ctrl_fd = native_sv[0];
    defer _ = linux.close(native_sv[1]);

    const n_slab = try sgtg2.createSealedMemfd("test-native-slab2", @sizeOf(sgtg2.Sgtg2Slab));
    defer _ = linux.close(n_slab);
    const n_wake = try sgtg2.createWakeEventfd();
    defer _ = linux.close(n_wake);
    const n_input = try sgtg2.createSealedMemfd("test-native-input2", @sizeOf(sgtg2.InputRing));
    defer _ = linux.close(n_input);
    const child_ring = try sgtg2.mmapInputRing(n_input, true);
    defer sgtg2.munmapInputRing(child_ring);
    child_ring.* = .{};

    try sgtg2.sendMsgWithFds(native_sv[1], .{ .opcode = @intFromEnum(sgtg2.KajOp.native_bind) }, &.{}, &.{ n_slab, n_wake, n_input });
    try std.testing.expect(pane.handleNativeControl(gpa, &segel, "", 100));
    try std.testing.expectEqual(vt_pane.PaneMode.native_sgtg2, pane.mode);
    try std.testing.expect(pane.input_ring != null);
    const placed = child_ring.pop() orelse return error.TestUnexpectedResult;
    try std.testing.expectEqual(@intFromEnum(sgtg2.InputKind.resize), placed.kind);

    var r_fds: [sgtg2.MAX_CTRL_FDS]i32 = @splat(-1);
    const bind_msg = try sgtg2.recvMsgWithFdsAlloc(segel_sv[1], gpa, 4096, &r_fds);
    gpa.free(bind_msg.payload);
    for (0..bind_msg.fd_count) |k| _ = linux.close(r_fds[k]);
    try std.testing.expectEqual(@as(usize, 3), bind_msg.fd_count);

    // kaj ctl / phone / Wayland keys: the PTY is the one byte channel tern and skal read, so
    // the bytes arrive there exactly once and nothing is mirrored into the ring (T550).
    const text = ":q!\r";
    pane.writeInput(text);
    var pty_buf: [64]u8 = undefined;
    const got: isize = @bitCast(linux.read(pty_pipe[0], &pty_buf, pty_buf.len));
    try std.testing.expectEqualStrings(text, pty_buf[0..@intCast(got)]);
    try std.testing.expect(child_ring.pop() == null);

    // Wheel up two lines -> one pointer_scroll event in physical pixels (default scale_120 = 240 -> 2x)
    // with Wayland sign (negative = up).
    pane.pushNativeScroll(2, 10 * 256, 5 * 256);
    const sc = child_ring.pop() orelse return error.TestUnexpectedResult;
    try std.testing.expectEqual(@intFromEnum(sgtg2.InputKind.pointer_scroll), sc.kind);
    try std.testing.expect(sc.dy_px < 0);
    try std.testing.expectEqual(@as(f32, 20), sc.x_px);
    try std.testing.expectEqual(@as(f32, 10), sc.y_px);

    // Selection, scroll, and copy all use physical pixels at every scale, and our own cells,
    // which the native child never drew, select nothing (T763).
    var sel_prng = std.Random.DefaultPrng.init(763);
    const sr = sel_prng.random();
    for ([_]u16{ 60, 120, 150, 180, 240, 600 }) |scale| for (0..50) |_| {
        pane.scale_120 = scale;
        const x = sr.intRangeAtMost(i32, -512, 4000 * 256);
        const y = sr.intRangeAtMost(i32, -512, 4000 * 256);
        const clicks = sr.intRangeAtMost(u8, 1, 3);
        try std.testing.expect(pane.pushNativePointer(.press, x, y, clicks));
        try std.testing.expect(pane.pushNativePointer(.drag, y, x, clicks));
        try std.testing.expect(pane.pushNativePointer(.release, y, x, clicks));
        pane.pushNativeScroll(1, x, y);
        try std.testing.expect(pane.pushNativeCopy());
        const kinds = [_]sgtg2.InputKind{ .pointer_button, .pointer_motion, .pointer_button };
        var press_x_px: f32 = 0;
        var press_y_px: f32 = 0;
        for (kinds, [_]u8{ 1, 1, 0 }, [_]i32{ x, y, y }, 0..) |kind, state, at, ki| {
            const ev = child_ring.pop() orelse return error.TestUnexpectedResult;
            try std.testing.expectEqual(@intFromEnum(kind), ev.kind);
            try std.testing.expectEqual(state, ev.state);
            try std.testing.expectEqual(@as(u32, clicks), ev.keycode);
            const logical = @as(f64, @floatFromInt(at)) / 256.0;
            try std.testing.expectApproxEqAbs(logical * @as(f64, @floatFromInt(scale)) / 120.0, ev.x_px, 0.01);
            if (ki == 0) {
                press_x_px = ev.x_px;
                press_y_px = ev.y_px;
            }
        }
        const scroll_ev = child_ring.pop() orelse return error.TestUnexpectedResult;
        try std.testing.expectEqual(@intFromEnum(sgtg2.InputKind.pointer_scroll), scroll_ev.kind);
        try std.testing.expectEqual(press_x_px, scroll_ev.x_px);
        try std.testing.expectEqual(press_y_px, scroll_ev.y_px);
        const copy = child_ring.pop() orelse return error.TestUnexpectedResult;
        try std.testing.expectEqual(@as(u32, 0x1008FF57), copy.keysym);
        try std.testing.expect(child_ring.pop() == null);
        try std.testing.expect(pane.normalizedSelection() == null);
    };

    // detach_surface: back to .pty_vt, ring unmapped, VT slab re-attached to segel without input fd.
    try sgtg2.sendMsgWithFds(native_sv[1], .{ .opcode = @intFromEnum(sgtg2.KajOp.detach_surface) }, &.{}, &.{});
    try std.testing.expect(pane.handleNativeControl(gpa, &segel, "", 110));
    try std.testing.expectEqual(vt_pane.PaneMode.pty_vt, pane.mode);
    try std.testing.expect(pane.input_ring == null);
    try std.testing.expectEqual(@as(i32, -1), pane.input_fd);
    try std.testing.expectEqual(pane.vt_slab_fd, pane.slab_fd);
    try std.testing.expectEqual(pane.vt_wake_fd, pane.wake_fd);
    try std.testing.expect(pane.slab_rw != null and pane.slab_rw == pane.vt_slab_rw);

    pane.reattachIfDue(&segel, 110 + vt_pane.hand_back_max_ms);
    r_fds = @splat(-1);
    const det_msg = try sgtg2.recvMsgWithFdsAlloc(segel_sv[1], gpa, 4096, &r_fds);
    defer gpa.free(det_msg.payload);
    defer for (0..det_msg.fd_count) |k| {
        _ = linux.close(r_fds[k]);
    };
    try std.testing.expectEqual(@intFromEnum(sgtg2.KajOp.attach_surface), det_msg.hdr.opcode);
    try std.testing.expectEqual(@as(usize, 2), det_msg.fd_count);

    // After detach, input still reaches the PTY, and the selection is ours again.
    try std.testing.expect(!pane.pushNativePointer(.press, 0, 0, 1));
    try std.testing.expect(!pane.pushNativeCopy());
    pane.writeInput("y");
    const got_y: isize = @bitCast(linux.read(pty_pipe[0], &pty_buf, pty_buf.len));
    try std.testing.expectEqualStrings("y", pty_buf[0..@intCast(got_y)]);
}

test "Checkpoint :values-path format + parse round-trip" {
    var buf: [2048]u8 = undefined;
    const edn = try checkpoint.formatCheckpointEdn(0, &.{
        .{
            .pane_id = 3,
            .title = "skal",
            .cwd = "/home/engstrand/guix",
            .argv0 = "skal",
            .values_path = "/home/engstrand/.local/state/kaj/values/3.edn",
        },
    }, &buf);
    var out: [4]checkpoint.RestoredPane = @splat(.{});
    const parsed = checkpoint.parseCheckpointEdn(edn, &out);
    try std.testing.expectEqual(@as(usize, 1), parsed.count);
    try std.testing.expectEqualStrings("/home/engstrand/.local/state/kaj/values/3.edn", out[0].valuesPath());
}

test "Edit scrollback: text spans scrollback and screen, file is private and exclusive" {
    const gpa = std.testing.allocator;
    const linux = std.os.linux;

    var pane: vt_pane.Pane = .{};
    try pane.initPtyVt(gpa, 7, 40, 3);
    defer pane.deinit(gpa);
    pane.enableScrollback(gpa);
    pane.feedVt("one\r\ntwo\r\nthree\r\nfour\r\nfive", 0);
    try std.testing.expect(pane.sbCount() >= 2);

    const text = try pane.scrollbackText(gpa);
    defer gpa.free(text);
    try std.testing.expectEqualStrings("one\ntwo\nthree\nfour\nfive\n", text);

    var tmp = TestDir.init();
    defer tmp.deinit();
    var dir_buf: [128]u8 = undefined;
    const dir = try tmp.path(&dir_buf, "");

    var path_buf: [256]u8 = undefined;
    const path = try edit_scrollback.tempPath(&path_buf, dir, 7, 1234);
    try std.testing.expect(std.mem.endsWith(u8, path, "/scrollback-7-1234.txt"));
    var pz: [256]u8 = @splat(0);
    @memcpy(pz[0..path.len], path);

    try edit_scrollback.writePrivateFile(path, text);
    // A second write to the same path must fail rather than clobber or follow a planted file.
    try std.testing.expectError(error.OpenFailed, edit_scrollback.writePrivateFile(path, "x"));

    var st: linux.Statx = undefined;
    try std.testing.expectEqual(@as(usize, 0), linux.statx(linux.AT.FDCWD, @ptrCast(&pz), 0, .{ .MODE = true, .SIZE = true }, &st));
    try std.testing.expectEqual(@as(u16, 0o600), st.mode & 0o777);
    try std.testing.expectEqual(@as(u64, text.len), st.size);

    const argv = edit_scrollback.argv(path);
    try std.testing.expectEqualStrings("sh", argv[0]);
    try std.testing.expectEqualStrings(path, argv[4]);
}

test "Scrollback read-only sealed memfd export" {
    const gpa = std.testing.allocator;
    const linux = std.os.linux;

    var pane: vt_pane.Pane = .{};
    try pane.initPtyVt(gpa, 5, 40, 4);
    defer pane.deinit(gpa);
    pane.enableScrollback(gpa);

    pane.feedVt("alpha\r\nbeta\r\ngamma\r\ndelta\r\nepsilon\r\nzeta", 0);
    try std.testing.expect(pane.sbCount() >= 2);

    const exp = try pane.exportScrollbackMemfd(gpa);
    defer _ = linux.close(exp.fd);
    try std.testing.expect(exp.len > 0);

    // Verify all 4 seals are present: WRITE | SHRINK | GROW | SEAL
    const seals_rc = linux.syscall3(.fcntl, @bitCast(@as(isize, exp.fd)), sgtg2.F_GET_SEALS, 0);
    const want_seals = kitty_gfx.F_SEAL_WRITE | sgtg2.F_SEAL_SHRINK | sgtg2.F_SEAL_GROW | sgtg2.F_SEAL_SEAL;
    try std.testing.expectEqual(want_seals, seals_rc & want_seals);

    // Attempting to write to the read-only sealed memfd MUST fail (EPERM)
    const wrc = linux.write(exp.fd, "x", 1);
    try std.testing.expect(@as(isize, @bitCast(wrc)) < 0);

    // Reading returns all scrollback + screen UTF-8 lines
    var read_buf: [512]u8 = undefined;
    const rrc = linux.read(exp.fd, &read_buf, read_buf.len);
    const rs: isize = @bitCast(rrc);
    try std.testing.expectEqual(@as(isize, @intCast(exp.len)), rs);
    const content = read_buf[0..@intCast(rs)];
    try std.testing.expectEqualStrings("alpha\nbeta\ngamma\ndelta\nepsilon\nzeta\n", content);
}

test "--exec-reload state serialization and deserialization round-trip" {
    const gpa = std.testing.allocator;
    const linux = std.os.linux;

    var src_strip: tabs.TabStrip = .{};
    var src_panes: [limits.panes_max]vt_pane.Pane = @splat(.{});
    defer for (&src_panes) |*p| {
        if (p.used) p.deinit(gpa);
    };

    try src_panes[0].initPtyVt(gpa, 1, 10, 4);
    src_panes[0].enableScrollback(gpa);
    src_panes[0].setTitle("work");
    src_panes[0].feedVt("0123456789wrapped\r\nl2\r\nl3\r\nl4\r\nl5", 10);
    src_panes[0].feedVt("\x1b[?2004h\x1b[?1004h\x1b[>5u", 20);
    src_panes[0].pair_last = 2;
    try src_panes[0].storeNativeValue(gpa, "{:k 123}", "");
    _ = src_panes[0].publishIfDue(30);
    _ = tabs.strip_open(&src_strip, 1, 0);

    try src_panes[1].initPtyVt(gpa, 2, 20, 6);
    src_panes[1].enableScrollback(gpa);
    src_panes[1].setTitle("tern-native");
    src_panes[1].focused = true;
    const n_slab = try sgtg2.createSealedMemfd("reload-native-slab", @sizeOf(sgtg2.Sgtg2Slab));
    const n_wake = try sgtg2.createWakeEventfd();
    try src_panes[1].bindNativeSgtg2(n_slab, n_wake, -1);
    _ = tabs.strip_open(&src_strip, 2, 2);
    src_strip.active = 0;

    const state_fd = try reload.serializeToMemfd(99, 98, 10, 0, &src_strip, &src_panes);
    defer _ = linux.close(state_fd);

    var dst_strip: tabs.TabStrip = .{};
    var dst_panes: [limits.panes_max]vt_pane.Pane = @splat(.{});
    // Zero out borrowed fds on dst_panes before deinit so src_panes owns closing them cleanly
    defer for (&dst_panes) |*p| {
        if (p.used) {
            p.pty_master_fd = -1;
            p.native_ctrl_fd = -1;
            p.slab_fd = -1;
            p.wake_fd = -1;
            p.input_fd = -1;
            p.vt_slab_fd = -1;
            p.vt_wake_fd = -1;
            p.deinit(gpa);
        }
    };

    const res = try reload.deserializeFromFd(state_fd, gpa, &dst_strip, &dst_panes, true);
    try std.testing.expectEqual(@as(i32, 99), res.listen_fd);
    try std.testing.expectEqual(@as(u32, 10), res.next_pane_id);
    try std.testing.expectEqual(@as(usize, 2), res.pane_count);
    try std.testing.expectEqual(@as(u32, 2), res.focused_pane_id);
    try std.testing.expectEqual(@as(usize, 2), dst_strip.count);
    try std.testing.expectEqual(@as(usize, 0), dst_strip.active);
    try std.testing.expectEqual(@as(u32, 1), dst_strip.pane_ids[0]);
    try std.testing.expectEqual(@as(u32, 2), dst_strip.pane_ids[1]);

    // Pane 0 restored accurately (screen, scrollback, wrapped flag, modes, kitty kb, value EDN, remapped slab)
    try std.testing.expectEqual(vt_pane.PaneMode.pty_vt, dst_panes[0].mode);
    try std.testing.expectEqualStrings("work", dst_panes[0].title());
    try std.testing.expect(dst_panes[0].mode_bracketed_paste);
    try std.testing.expect(dst_panes[0].mode_focus_report);
    try std.testing.expectEqual(@as(u32, 2), dst_panes[0].pair_last);
    try std.testing.expect(!dst_panes[0].focused);
    try std.testing.expect(!dst_panes[1].focused);
    try std.testing.expectEqual(@as(u8, 5), dst_panes[0].kittyKbFlags());
    try std.testing.expectEqualStrings("{:k 123}", dst_panes[0].last_value_edn.?);
    try std.testing.expectEqual(src_panes[0].sbCount(), dst_panes[0].sbCount());
    try std.testing.expect(dst_panes[0].slab_rw != null);
    var txt_src: [256]u8 = undefined;
    var txt_dst: [256]u8 = undefined;
    const ns = src_panes[0].readPlainText(10, &txt_src);
    const nd = dst_panes[0].readPlainText(10, &txt_dst);
    try std.testing.expectEqualStrings(txt_src[0..ns], txt_dst[0..nd]);

    // Pane 1 restored in native mode with both native slab_ro and intact vt_slab_rw
    try std.testing.expectEqual(vt_pane.PaneMode.native_sgtg2, dst_panes[1].mode);
    try std.testing.expectEqualStrings("tern-native", dst_panes[1].title());
    try std.testing.expect(dst_panes[1].slab_ro != null);
    try std.testing.expect(dst_panes[1].vt_slab_rw != null);
    try std.testing.expectEqual(src_panes[1].slab_fd, dst_panes[1].slab_fd);
    try std.testing.expectEqual(src_panes[1].vt_slab_fd, dst_panes[1].vt_slab_fd);
}

test "VT resize reflow unwraps and re-wraps soft-wrapped lines across screen & scrollback while preserving cursor" {
    const gpa = std.testing.allocator;
    var pane: vt_pane.Pane = .{};
    try pane.initPtyVt(gpa, 20, 10, 5);
    defer pane.deinit(gpa);
    pane.enableScrollback(gpa);

    // 16 chars on 10-col screen -> row 0 "0123456789" (wrapped=true), row 1 "ABCDEF" (wrapped=false), cursor at (6, 1)
    pane.feedVt("0123456789ABCDEF", 0);
    try std.testing.expect(pane.row_wrapped[0]);
    try std.testing.expect(!pane.row_wrapped[1]);
    try std.testing.expectEqual(@as(u16, 6), pane.cur.cx);
    try std.testing.expectEqual(@as(u16, 1), pane.cur.cy);

    // Widen to 20x5 -> unwraps into 1 single row, cursor moves to (16, 0)
    try pane.resizeGrid(gpa, 20, 5);
    try std.testing.expect(!pane.row_wrapped[0]);
    try std.testing.expectEqual(@as(u16, 16), pane.cur.cx);
    try std.testing.expectEqual(@as(u16, 0), pane.cur.cy);
    var txt: [256]u8 = undefined;
    const n1 = pane.readPlainText(0, &txt);
    try std.testing.expectEqualStrings("0123456789ABCDEF\n", txt[0..n1]);

    // Narrow to 6x3 -> wraps into 3 rows ("012345", "6789AB", "CDEF"), cursor at (4, 2)
    try pane.resizeGrid(gpa, 6, 3);
    try std.testing.expect(pane.row_wrapped[0]);
    try std.testing.expect(pane.row_wrapped[1]);
    try std.testing.expect(!pane.row_wrapped[2]);
    try std.testing.expectEqual(@as(u16, 4), pane.cur.cx);
    try std.testing.expectEqual(@as(u16, 2), pane.cur.cy);
    const n2 = pane.readPlainText(0, &txt);
    try std.testing.expectEqualStrings("012345\n6789AB\nCDEF\n", txt[0..n2]);

    // Narrow to 4x3 -> overflows top row into scrollback, then widen back to 20x5 -> restores full single line!
    try pane.resizeGrid(gpa, 4, 3);
    try std.testing.expect(pane.sbCount() >= 1);
    try pane.resizeGrid(gpa, 20, 5);
    try std.testing.expectEqual(@as(usize, 0), pane.sbCount());
    const n3 = pane.readPlainText(0, &txt);
    try std.testing.expectEqualStrings("0123456789ABCDEF\n", txt[0..n3]);
}

test "VT OSC 8 hyperlinks bind URIs to cells without leaking into slab attrs" {
    const gpa = std.testing.allocator;
    var pane: vt_pane.Pane = .{};
    try pane.initPtyVt(gpa, 21, 40, 6);
    defer pane.deinit(gpa);

    pane.feedVt("\x1b]8;id=k1;https://example.org/kaj\x1b\\Link\x1b]8;;\x1b\\ Text", 0);
    try std.testing.expectEqualStrings("https://example.org/kaj", pane.cellHyperlink(0, 0).?);
    try std.testing.expectEqualStrings("https://example.org/kaj", pane.cellHyperlink(0, 3).?);
    try std.testing.expect(pane.cellHyperlink(0, 4) == null);
    try std.testing.expect(pane.cellHyperlink(0, 5) == null);

    // Ensure internal cell_link_mask bits never leak into published SGTG v2 TermCell.attrs
    _ = pane.publishIfDue(10) orelse return error.TestUnexpectedResult;
    const snap = sgtg2.beginRead(pane.slab_ro.?).?;
    try std.testing.expectEqual(@as(u32, 0), snap.slot.cells[0].attrs & vt_pane.cell_link_mask);
}

test "VT Kitty keyboard protocol stack (push/pop/set/query, per-screen) and DECCKM/CSI-u key translation" {
    const gpa = std.testing.allocator;
    const linux = std.os.linux;

    var pane: vt_pane.Pane = .{};
    try pane.initPtyVt(gpa, 22, 40, 6);
    defer pane.deinit(gpa);

    var fds: [2]i32 = .{ -1, -1 };
    try std.testing.expect(@as(isize, @bitCast(linux.pipe2(&fds, .{ .NONBLOCK = true, .CLOEXEC = true }))) == 0);
    defer _ = linux.close(fds[0]);
    pane.pty_master_fd = fds[1];
    defer {
        pane.pty_master_fd = -1;
        _ = linux.close(fds[1]);
    }

    // Default flags = 0
    try std.testing.expectEqual(@as(u8, 0), pane.kittyKbFlags());
    // Push 1, then push 5, query CSI ? u -> \x1b[?5u
    pane.feedVt("\x1b[>1u\x1b[>5u\x1b[?u", 0);
    try std.testing.expectEqual(@as(u8, 5), pane.kittyKbFlags());
    var rbuf: [64]u8 = undefined;
    const n1: usize = @intCast(linux.read(fds[0], &rbuf, rbuf.len));
    try std.testing.expectEqualStrings("\x1b[?5u", rbuf[0..n1]);

    // Mode 2 (OR 8 -> 13), Mode 3 (AND NOT 4 -> 9), Mode 1 (SET 3 -> 3)
    pane.feedVt("\x1b[=8;2u", 0);
    try std.testing.expectEqual(@as(u8, 13), pane.kittyKbFlags());
    pane.feedVt("\x1b[=4;3u", 0);
    try std.testing.expectEqual(@as(u8, 9), pane.kittyKbFlags());
    pane.feedVt("\x1b[=3;1u", 0);
    try std.testing.expectEqual(@as(u8, 3), pane.kittyKbFlags());

    // Alt screen has an independent stack
    pane.feedVt("\x1b[?1049h", 0);
    try std.testing.expectEqual(@as(u8, 0), pane.kittyKbFlags());
    pane.feedVt("\x1b[>7u", 0);
    try std.testing.expectEqual(@as(u8, 7), pane.kittyKbFlags());
    pane.feedVt("\x1b[?1049l", 0);
    try std.testing.expectEqual(@as(u8, 3), pane.kittyKbFlags());

    // Pop 1 -> returns to 1; pop 1 -> returns to 0
    pane.feedVt("\x1b[<1u", 0);
    try std.testing.expectEqual(@as(u8, 1), pane.kittyKbFlags());
    pane.feedVt("\x1b[<1u", 0);
    try std.testing.expectEqual(@as(u8, 0), pane.kittyKbFlags());

    // DECCKM (?1h) arrow keys emit SS3 (\x1bOA) when unmodified and Kitty disambiguate is off
    const up_app = wayland.translateKey(wayland.KEY_UP, .{}, 0, true);
    try std.testing.expectEqualStrings("\x1bOA", up_app.bytes.buf[0..up_app.bytes.len]);
    const up_norm = wayland.translateKey(wayland.KEY_UP, .{}, 0, false);
    try std.testing.expectEqualStrings("\x1b[A", up_norm.bytes.buf[0..up_norm.bytes.len]);

    // Kitty keyboard CSI-u encoding
    const k_esc = wayland.translateKey(wayland.KEY_ESC, .{}, 1, false);
    try std.testing.expectEqualStrings("\x1b[27u", k_esc.bytes.buf[0..k_esc.bytes.len]);
    const k_s_enter = wayland.translateKey(wayland.KEY_ENTER, .{ .shift = true }, 1, false);
    try std.testing.expectEqualStrings("\x1b[13;2u", k_s_enter.bytes.buf[0..k_s_enter.bytes.len]);
    const k_ctrl_a = wayland.translateKey(wayland.KEY_A, .{ .ctrl = true }, 1, false);
    try std.testing.expectEqualStrings("\x1b[97;5u", k_ctrl_a.bytes.buf[0..k_ctrl_a.bytes.len]);
    const k_alt_keys = wayland.translateKey(wayland.KEY_A, .{ .ctrl = true, .shift = true }, 5, false);
    try std.testing.expectEqualStrings("\x1b[97:65;6u", k_alt_keys.bytes.buf[0..k_alt_keys.bytes.len]);
    const k_all = wayland.translateKey(wayland.KEY_A, .{}, 8, false);
    try std.testing.expectEqualStrings("\x1b[97u", k_all.bytes.buf[0..k_all.bytes.len]);
}

fn appendPngChunk(gpa: std.mem.Allocator, out: *std.ArrayListUnmanaged(u8), typ: *const [4]u8, data: []const u8) !void {
    var len_be: [4]u8 = undefined;
    std.mem.writeInt(u32, &len_be, @intCast(data.len), .big);
    try out.appendSlice(gpa, &len_be);
    try out.appendSlice(gpa, typ);
    try out.appendSlice(gpa, data);
    var crc = std.hash.Crc32.init();
    crc.update(typ);
    crc.update(data);
    var crc_be: [4]u8 = undefined;
    std.mem.writeInt(u32, &crc_be, crc.final(), .big);
    try out.appendSlice(gpa, &crc_be);
}

test "VT Kitty graphics APC: chunked RGBA, pure-Zig PNG decode, segel upload, ImagePlacement, and delete" {
    const gpa = std.testing.allocator;
    const linux = std.os.linux;

    var pane: vt_pane.Pane = .{};
    try pane.initPtyVt(gpa, 33, 40, 12);
    defer pane.deinit(gpa);

    var segel_sv: [2]i32 = .{ -1, -1 };
    try std.testing.expect(@as(isize, @bitCast(linux.socketpair(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.NONBLOCK | linux.SOCK.CLOEXEC, 0, &segel_sv))) == 0);
    defer _ = linux.close(segel_sv[1]);
    var segel: segel_ipc.SegelIpc = .{ .sgtg_fd = segel_sv[0] };
    defer segel.deinit();

    // 1. Chunked 2x1 RGBA transmission + display (f=32, s=2, v=1, i=7, m=1 then m=0)
    const rgba_2x1 = [_]u8{ 0x11, 0x22, 0x33, 0xFF, 0x44, 0x55, 0x66, 0x80 };
    var b64_buf: [32]u8 = undefined;
    const b64_full = std.base64.standard.Encoder.encode(&b64_buf, &rgba_2x1);
    const half = b64_full.len / 2;
    var seq_buf: [256]u8 = undefined;
    const seq1 = try std.fmt.bufPrint(&seq_buf, "\x1b_Ga=T,f=32,s=2,v=1,i=7,c=4,r=2,C=1,m=1;{s}\x1b\\\x1b_Gm=0;{s}\x1b\\", .{
        b64_full[0..half], b64_full[half..],
    });
    pane.feedVt(seq1, 100);
    pane.flushPendingImages(&segel);

    // Verify segel received attach_image with sealed RGBA memfd containing exact bytes
    var r_fds: [sgtg2.MAX_CTRL_FDS]i32 = @splat(-1);
    const up1 = try sgtg2.recvMsgWithFdsAlloc(segel_sv[1], gpa, 4096, &r_fds);
    defer gpa.free(up1.payload);
    defer {
        for (0..up1.fd_count) |k| _ = linux.close(r_fds[k]);
    }
    try std.testing.expectEqual(@intFromEnum(sgtg2.KajOp.attach_image), up1.hdr.opcode);
    try std.testing.expectEqual(@as(usize, 1), up1.fd_count);
    var att1: sgtg2.AttachImagePayload = undefined;
    @memcpy(std.mem.asBytes(&att1), up1.payload);
    try std.testing.expectEqual(@as(u64, 33), att1.surface_id);
    try std.testing.expectEqual(@as(u32, 7), att1.image_id);
    try std.testing.expectEqual(@as(u32, 2), att1.width);
    try std.testing.expectEqual(@as(u32, 1), att1.height);
    var px_read: [16]u8 = undefined;
    const pr = linux.read(r_fds[0], &px_read, px_read.len);
    try std.testing.expectEqual(@as(usize, rgba_2x1.len), pr);
    try std.testing.expectEqualSlices(u8, &rgba_2x1, px_read[0..pr]);

    // Publish slab and verify ImagePlacement emitted
    _ = pane.publishIfDue(100) orelse return error.TestUnexpectedResult;
    const snap1 = sgtg2.beginRead(pane.slab_ro.?).?;
    try std.testing.expectEqual(@as(u32, 1), snap1.meta.image_count);
    try std.testing.expectEqual(@as(u32, 7), snap1.slot.images[0].image_id);
    try std.testing.expectEqual(@as(f32, @floatFromInt(4 * pane.cell_w)), snap1.slot.images[0].dst_w);
    try std.testing.expectEqual(@as(f32, @floatFromInt(2 * pane.cell_h)), snap1.slot.images[0].dst_h);

    // 2. Construct a valid 1x1 RGBA PNG (filter=0, pixel=[0xAA, 0xBB, 0xCC, 0xDD]) with stored zlib stream
    var png: std.ArrayListUnmanaged(u8) = .empty;
    defer png.deinit(gpa);
    try png.appendSlice(gpa, &[_]u8{ 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n' });
    const ihdr = [_]u8{ 0, 0, 0, 1, 0, 0, 0, 1, 8, 6, 0, 0, 0 }; // 1x1, 8-bit RGBA
    try appendPngChunk(gpa, &png, "IHDR", &ihdr);
    const raw_scan = [_]u8{ 0, 0xAA, 0xBB, 0xCC, 0xDD }; // filter=None + 1 RGBA pixel
    var adler: std.hash.Adler32 = .{};
    adler.update(&raw_scan);
    const adler_val = adler.adler;
    const zlib_stored = [_]u8{
        0x78, 0x01, // zlib header (deflate, 32K window)
        0x01, // final stored block
        5, 0, // len = 5
        0xFA, 0xFF, // ~len
        0, 0xAA, 0xBB, 0xCC, 0xDD,
        @truncate(adler_val >> 24),
        @truncate(adler_val >> 16),
        @truncate(adler_val >> 8),
        @truncate(adler_val),
    };
    try appendPngChunk(gpa, &png, "IDAT", &zlib_stored);
    try appendPngChunk(gpa, &png, "IEND", &.{});

    const png_b64 = try gpa.alloc(u8, std.base64.standard.Encoder.calcSize(png.items.len));
    defer gpa.free(png_b64);
    _ = std.base64.standard.Encoder.encode(png_b64, png.items);

    var png_seq: std.ArrayListUnmanaged(u8) = .empty;
    defer png_seq.deinit(gpa);
    try png_seq.appendSlice(gpa, "\x1b_Ga=T,f=100,i=8,C=1;");
    try png_seq.appendSlice(gpa, png_b64);
    try png_seq.appendSlice(gpa, "\x1b\\");
    pane.feedVt(png_seq.items, 110);
    pane.flushPendingImages(&segel);

    r_fds = @splat(-1);
    const up2 = try sgtg2.recvMsgWithFdsAlloc(segel_sv[1], gpa, 4096, &r_fds);
    defer gpa.free(up2.payload);
    defer {
        for (0..up2.fd_count) |k| _ = linux.close(r_fds[k]);
    }
    try std.testing.expectEqual(@intFromEnum(sgtg2.KajOp.attach_image), up2.hdr.opcode);
    var att2: sgtg2.AttachImagePayload = undefined;
    @memcpy(std.mem.asBytes(&att2), up2.payload);
    try std.testing.expectEqual(@as(u32, 8), att2.image_id);
    try std.testing.expectEqual(@as(u32, 1), att2.width);
    try std.testing.expectEqual(@as(u32, 1), att2.height);
    const pr2 = linux.read(r_fds[0], &px_read, px_read.len);
    try std.testing.expectEqual(@as(usize, 4), pr2);
    try std.testing.expectEqualSlices(u8, &[_]u8{ 0xAA, 0xBB, 0xCC, 0xDD }, px_read[0..pr2]);

    // 3. Delete image 7 (a=d,d=I,i=7) -> removes placement and queues drop_image to segel
    pane.feedVt("\x1b_Ga=d,d=I,i=7\x1b\\", 120);
    pane.flushPendingImages(&segel);
    r_fds = @splat(-1);
    const dp = try sgtg2.recvMsgWithFdsAlloc(segel_sv[1], gpa, 4096, &r_fds);
    defer gpa.free(dp.payload);
    try std.testing.expectEqual(@intFromEnum(sgtg2.KajOp.drop_image), dp.hdr.opcode);
    var dp_pay: sgtg2.DropImagePayload = undefined;
    @memcpy(std.mem.asBytes(&dp_pay), dp.payload);
    try std.testing.expectEqual(@as(u64, 33), dp_pay.surface_id);
    try std.testing.expectEqual(@as(u32, 7), dp_pay.image_id);

    _ = pane.publishIfDue(120) orelse return error.TestUnexpectedResult;
    const snap2 = sgtg2.beginRead(pane.slab_ro.?).?;
    try std.testing.expectEqual(@as(u32, 1), snap2.meta.image_count);
    try std.testing.expectEqual(@as(u32, 8), snap2.slot.images[0].image_id);
}

/// A PNG of `rgba` in stored deflate blocks.
fn pngOf(gpa: std.mem.Allocator, w: u32, h: u32, rgba: []const u8) ![]u8 {
    var scan: std.ArrayListUnmanaged(u8) = .empty;
    defer scan.deinit(gpa);
    for (0..h) |y| {
        try scan.append(gpa, 0);
        try scan.appendSlice(gpa, rgba[y * w * 4 ..][0 .. w * 4]);
    }
    var zlib: std.ArrayListUnmanaged(u8) = .empty;
    defer zlib.deinit(gpa);
    const len: u16 = @intCast(scan.items.len);
    try zlib.appendSlice(gpa, &.{ 0x78, 0x01, 0x01, @truncate(len), @truncate(len >> 8), @truncate(~len), @truncate(~len >> 8) });
    try zlib.appendSlice(gpa, scan.items);
    var adler: std.hash.Adler32 = .{};
    adler.update(scan.items);
    var sum: [4]u8 = undefined;
    std.mem.writeInt(u32, &sum, adler.adler, .big);
    try zlib.appendSlice(gpa, &sum);

    var png: std.ArrayListUnmanaged(u8) = .empty;
    errdefer png.deinit(gpa);
    try png.appendSlice(gpa, &.{ 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n' });
    var ihdr: [13]u8 = .{ 0, 0, 0, 0, 0, 0, 0, 0, 8, 6, 0, 0, 0 };
    std.mem.writeInt(u32, ihdr[0..4], w, .big);
    std.mem.writeInt(u32, ihdr[4..8], h, .big);
    try appendPngChunk(gpa, &png, "IHDR", &ihdr);
    try appendPngChunk(gpa, &png, "IDAT", zlib.items);
    try appendPngChunk(gpa, &png, "IEND", &.{});
    return png.toOwnedSlice(gpa);
}

const FileImageReach = enum { png, raw, missing, fifo, directory, relative, oversized, virtual, at_cursor, chunked };

fn fileImageCase(gpa: std.mem.Allocator, rnd: std.Random, reach: *std.EnumArray(FileImageReach, bool)) !void {
    const linux = std.os.linux;
    const Named = enum { png, raw, missing, fifo, directory, relative, oversized };
    var dir = TestDir.init();
    defer dir.deinit();

    const w = rnd.intRangeAtMost(u32, 1, 9);
    const h = rnd.intRangeAtMost(u32, 1, 9);
    var pixels: [9 * 9 * 4]u8 = undefined;
    const rgba = pixels[0 .. w * h * 4];
    rnd.bytes(rgba);
    const png = try pngOf(gpa, w, h, rgba);
    defer gpa.free(png);

    const named = rnd.enumValue(Named);
    reach.set(std.meta.stringToEnum(FileImageReach, @tagName(named)).?, true);
    var leaf_buf: [128]u8 = undefined;
    const leaf = try dir.path(&leaf_buf, if (named == .directory) "" else "image");
    switch (named) {
        .missing, .directory => {},
        .fifo => try std.testing.expectEqual(@as(usize, 0), linux.mknodat(linux.AT.FDCWD, leaf, linux.S.IFIFO | 0o600, 0)),
        .png, .raw, .relative, .oversized => {
            const fd: i32 = @intCast(linux.open(leaf, .{ .ACCMODE = .WRONLY, .CREAT = true, .CLOEXEC = true }, 0o600));
            defer _ = linux.close(fd);
            const bytes: []const u8 = if (named == .raw) rgba else png;
            try std.testing.expectEqual(bytes.len, linux.write(fd, bytes.ptr, bytes.len));
            // Bytes past IEND are no error in a PNG, so only its size can refuse this one.
            if (named == .oversized) try std.testing.expectEqual(@as(usize, 0), linux.ftruncate(fd, kitty_gfx.MAX_IMAGE_BYTES + 1));
        },
    }
    var path_buf: [160]u8 = undefined;
    const path = if (named == .relative) leaf else try std.fmt.bufPrint(&path_buf, "/proc/self/cwd/{s}", .{leaf});
    var b64_buf: [256]u8 = undefined;
    const b64 = std.base64.standard.Encoder.encode(&b64_buf, path);

    const id = rnd.intRangeAtMost(u32, 1, 0xffffff);
    const virtual = rnd.boolean();
    const cut = if (rnd.boolean()) rnd.intRangeAtMost(usize, 0, b64.len) else null;
    var ctrl_buf: [128]u8 = undefined;
    const ctrl = try std.fmt.bufPrint(&ctrl_buf, "a=T,t=f,f={d},s={d},v={d},i={d},c=2,r=2,U={d}", .{ @as(u32, if (named == .raw) 32 else 100), w, h, id, @intFromBool(virtual) });

    var pane: vt_pane.Pane = .{};
    try pane.initPtyVt(gpa, 33, 40, 12);
    defer pane.deinit(gpa);
    var seq_buf: [512]u8 = undefined;
    const seq = if (cut) |c|
        try std.fmt.bufPrint(&seq_buf, "\x1b_G{s},m=1;{s}\x1b\\\x1b_Gm=0;{s}\x1b\\", .{ ctrl, b64[0..c], b64[c..] })
    else
        try std.fmt.bufPrint(&seq_buf, "\x1b_G{s};{s}\x1b\\", .{ ctrl, b64 });
    pane.feedVt(seq, 100);

    const shown = named == .png or named == .raw;
    reach.set(.chunked, reach.get(.chunked) or (shown and cut != null));
    reach.set(.virtual, reach.get(.virtual) or (shown and virtual));
    reach.set(.at_cursor, reach.get(.at_cursor) or (shown and !virtual));

    const gfx = pane.kitty_gfx_state.?;
    const uploads = gfx.pending_uploads[0..gfx.pending_upload_count];
    try std.testing.expectEqual(@as(usize, @intFromBool(shown)), uploads.len);
    if (shown) {
        try std.testing.expectEqual(id, uploads[0].image_id);
        try std.testing.expectEqual(w, uploads[0].width);
        try std.testing.expectEqual(h, uploads[0].height);
        var got: [pixels.len + 1]u8 = undefined;
        const n = linux.pread(uploads[0].fd, &got, got.len, 0);
        try std.testing.expectEqualSlices(u8, rgba, got[0..n]);
    }
    _ = pane.publishIfDue(100) orelse return error.TestUnexpectedResult;
    const snap = sgtg2.beginRead(pane.slab_ro.?).?;
    try std.testing.expectEqual(@as(u32, @intFromBool(shown and !virtual)), snap.meta.image_count);
}

// t=f: the pixels of the regular file named reach segel whole, whichever way the path is cut
// into chunks; anything else named is refused without waiting on it. U=1 draws nothing at the
// cursor. Replay a failure with KAJ_PROP_SEED=<seed>.
test "property: an image named by path uploads that file's pixels, and only a regular file's" {
    try runSwarm(FileImageReach, 60, .{std.testing.allocator}, fileImageCase);
}

comptime {
    _ = @import("ghostty_vt_tests.zig");
}


/// Writes one Wayland event (`obj`, `opcode`, u32 args) into the compositor end of a socketpair.
fn wlTestEvent(fd: i32, obj: u32, opcode: u16, words: []const u32) void {
    var buf: [16]u32 = undefined;
    const n = 2 + words.len;
    buf[0] = obj;
    buf[1] = (@as(u32, @intCast(n * 4)) << 16) | opcode;
    for (words, 0..) |w, i| buf[2 + i] = w;
    _ = std.os.linux.write(fd, std.mem.sliceAsBytes(buf[0..n]).ptr, n * 4);
}

/// Reads every pending request the client sent and returns how many were `obj`.`opcode`,
/// storing the first u32 argument of the last match in `arg0`.
fn wlTestCountRequests(fd: i32, obj: u32, opcode: u16, arg0: *u32) usize {
    var buf: [4096]u8 align(4) = undefined;
    const rc = std.os.linux.recvfrom(fd, &buf, buf.len, std.os.linux.MSG.DONTWAIT, null, null);
    const s: isize = @bitCast(rc);
    if (s <= 0) return 0;
    const len: usize = @intCast(s);
    var off: usize = 0;
    var hits: usize = 0;
    while (off + 8 <= len) {
        const o = std.mem.readInt(u32, buf[off..][0..4], .little);
        const w1 = std.mem.readInt(u32, buf[off + 4 ..][0..4], .little);
        const size: usize = w1 >> 16;
        if (size < 8 or off + size > len) break;
        if (o == obj and (w1 & 0xFFFF) == opcode) {
            hits += 1;
            if (size >= 12) arg0.* = std.mem.readInt(u32, buf[off + 8 ..][0..4], .little);
        }
        off += size;
    }
    return hits;
}

test "wayland: keys reach the pane again after the seat drops and regains its keyboard (VT switch)" {
    const linux = std.os.linux;
    var sv: [2]i32 = undefined;
    try std.testing.expectEqual(@as(usize, 0), linux.socketpair(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.NONBLOCK, 0, &sv));
    defer _ = linux.close(sv[1]);
    const wl = try std.testing.allocator.create(wayland.WaylandClient);
    defer std.testing.allocator.destroy(wl);
    wl.* = .{ .fd = sv[0], .seat_id = 7, .seat_ver = 8, .next_id = 20 };
    defer wl.deinit();
    wl.wins[0] = .{ .used = true, .pane_id = 3, .surface_id = 11 };
    var arg: u32 = 0;

    // Seat offers pointer + keyboard: kaj asks for a wl_keyboard.
    wlTestEvent(sv[1], 7, 0, &.{3});
    wl.dispatch();
    try std.testing.expectEqual(@as(usize, 1), wlTestCountRequests(sv[1], 7, 1, &arg));
    const kb1 = arg;
    try std.testing.expect(kb1 != 0);

    // VT switch: segel removes every keyboard, so the seat offers only a pointer and
    // wlroots destroys that wl_keyboard. When the keyboards come back kaj must ask
    // for a fresh one...
    wlTestEvent(sv[1], 7, 0, &.{1});
    wl.dispatch();
    var released_arg: u32 = 0;
    const released = wlTestCountRequests(sv[1], kb1, 0, &released_arg);
    wlTestEvent(sv[1], 7, 0, &.{3});
    wl.dispatch();
    try std.testing.expectEqual(@as(usize, 1), wlTestCountRequests(sv[1], 7, 1, &arg));
    const kb2 = arg;
    try std.testing.expect(kb2 != 0 and kb2 != kb1);
    // ...after releasing the dead one (wl_keyboard.release, seat v3+).
    try std.testing.expectEqual(@as(usize, 1), released);

    // Typing on the new keyboard reaches the focused pane.
    while (wl.popEvent()) |_| {}
    wlTestEvent(sv[1], kb2, 1, &.{ 1, 11, 0 }); // enter(serial, surface, keys=[])
    wlTestEvent(sv[1], kb2, 3, &.{ 2, 0, wayland.KEY_A, 1 }); // key(serial, time, a, pressed)
    wl.dispatch();
    var typed = false;
    while (wl.popEvent()) |ev| switch (ev) {
        .input => |inp| typed = typed or (inp.pane_id == 3 and std.mem.eql(u8, inp.data[0..inp.len], "a")),
        else => {},
    };
    try std.testing.expect(typed);
}


test "segel reconcile: nothing is sent without a live Wayland connection or for panes this daemon has no window for" {
    const linux = std.os.linux;
    var path_buf: [108]u8 = @splat(0);
    var tmp = TestDir.init();
    defer tmp.deinit();
    const path = try tmp.path(&path_buf, "segel.sock");
    const lfd = try testListen(path);
    defer _ = linux.close(lfd);
    var ipc: segel_ipc.SegelIpc = .{};
    defer ipc.deinit();
    @memcpy(ipc.ctl_path[0..path.len], path);
    ipc.ctl_path_len = path.len;

    const ours: segel_ipc.TabSnapshot = .{ .pane_id = 1, .title = "a", .cwd = "/", .guard = 0, .wl_bound = true };
    const stranger: segel_ipc.TabSnapshot = .{ .pane_id = 2, .title = "b", .cwd = "/", .guard = 0 };
    var buf: [16384]u8 = undefined;

    // Headless (no Wayland): even a daemon whose panes all have windows sends nothing.
    try std.testing.expect(!ipc.reconcileTabs(false, 0, &.{ours}, true, 0));
    try std.testing.expectEqual(@as(usize, 0), testAcceptRead(lfd, &buf).len);

    // Live Wayland but no pane of ours has a window: nothing to claim.
    try std.testing.expect(!ipc.reconcileTabs(true, 0, &.{stranger}, true, 0));
    try std.testing.expectEqual(@as(usize, 0), testAcceptRead(lfd, &buf).len);

    // Live Wayland: only the window-bound tab is named, and the active tab maps onto it.
    try std.testing.expect(ipc.reconcileTabs(true, 1, &.{ stranger, ours }, true, 0));
    const msg = testAcceptRead(lfd, &buf);
    try std.testing.expect(std.mem.indexOf(u8, msg, "segel.main/reconcile-kaj-auto!") != null);
    try std.testing.expect(std.mem.indexOf(u8, msg, "\"kaj-pane-1\"") != null);
    try std.testing.expect(std.mem.indexOf(u8, msg, "kaj-pane-2") == null);
}

fn testListen(path: []const u8) !i32 {
    const linux = std.os.linux;
    const fd: i32 = @intCast(linux.socket(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.NONBLOCK | linux.SOCK.CLOEXEC, 0));
    var addr: linux.sockaddr.un = .{ .family = linux.AF.UNIX, .path = @splat(0) };
    @memcpy(addr.path[0..path.len], path);
    if (@as(isize, @bitCast(linux.bind(fd, @ptrCast(&addr), @sizeOf(linux.sockaddr.un)))) < 0) return error.BindFailed;
    if (@as(isize, @bitCast(linux.listen(fd, 8))) < 0) return error.ListenFailed;
    return fd;
}

/// Accepts one pending connection (if any) and returns everything it wrote.
fn testAcceptRead(lfd: i32, buf: []u8) []const u8 {
    const linux = std.os.linux;
    const rc = linux.accept4(lfd, null, null, linux.SOCK.CLOEXEC);
    if (@as(isize, @bitCast(rc)) < 0) return buf[0..0];
    const cfd: i32 = @intCast(rc);
    defer _ = linux.close(cfd);
    var n: usize = 0;
    while (n < buf.len) {
        const r: isize = @bitCast(linux.read(cfd, buf[n..].ptr, buf.len - n));
        if (r <= 0) break;
        n += @intCast(r);
    }
    return buf[0..n];
}

test "kaj ctl redraw republishes every pane with full damage, reasserts its window and reconciles segel" {
    const linux = std.os.linux;
    const gpa = std.testing.allocator;
    var path_buf: [108]u8 = @splat(0);
    var tmp = TestDir.init();
    defer tmp.deinit();
    const path = try tmp.path(&path_buf, "segel.sock");
    const lfd = try testListen(path);
    defer _ = linux.close(lfd);
    var rdir_buf: [256]u8 = undefined;
    const rdir = try tmp.path(&rdir_buf, "");

    const d = try gpa.create(kaj_main.Daemon);
    defer gpa.destroy(d);
    d.* = .{ .gpa = gpa };
    defer d.segel.deinit();
    @memcpy(d.rdir_buf[0..rdir.len], rdir);
    d.rdir_len = rdir.len;
    @memcpy(d.segel.ctl_path[0..path.len], path);
    d.segel.ctl_path_len = path.len;

    const p = &d.panes[0];
    try p.initPtyVt(gpa, 5, 80, 24);
    defer p.deinit(gpa);
    _ = tabs.strip_open(&d.strip, 5, p.closeGuard());
    const gen0 = p.publishIfDue(100) orelse return error.TestUnexpectedResult;
    try std.testing.expect(p.publishIfDue(110) == null); // nothing dirty any more

    var reply: [512]u8 = undefined;
    var buf: [16384]u8 = undefined;

    // Headless daemon: redraw still republishes and answers ok, but never touches segel's tabs.
    const r1 = d.handleCtlCommand("redraw", &reply);
    try std.testing.expect(std.mem.indexOf(u8, r1, "\"ok\":true") != null);
    try std.testing.expect(std.mem.indexOf(u8, r1, "\"published\":1") != null);
    try std.testing.expect(std.mem.indexOf(u8, r1, "\"reconciled\":false") != null);
    try std.testing.expectEqual(@as(usize, 0), testAcceptRead(lfd, &buf).len);
    const snap1 = sgtg2.beginRead(p.slab_ro.?).?;
    try std.testing.expect(snap1.meta.frame_gen > gen0);
    try std.testing.expect((snap1.meta.flags & sgtg2.FLAG_FULL_DAMAGE) != 0);

    // With a live Wayland window for the pane: the alias republishes again, reasserts the
    // window tag (+ commit) and reconciles that tab into segel.
    var sv: [2]i32 = undefined;
    try std.testing.expectEqual(@as(usize, 0), linux.socketpair(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.NONBLOCK, 0, &sv));
    defer _ = linux.close(sv[1]);
    d.wl = .{ .fd = sv[0], .next_id = 20 };
    d.life = lifecycle.connect_ok(lifecycle.connect_begin(lifecycle.session_new(true, 0)));
    defer d.wl.?.deinit();
    d.wl.?.wins[0] = .{ .used = true, .pane_id = 5, .surface_id = 11, .toplevel_id = 12 };
    p.wl_surface_id = 11;

    const r2 = d.handleCtlCommand("pane.redraw", &reply);
    try std.testing.expect(std.mem.indexOf(u8, r2, "\"ok\":true") != null);
    try std.testing.expect(std.mem.indexOf(u8, r2, "\"reconciled\":true") != null);
    const snap2 = sgtg2.beginRead(p.slab_ro.?).?;
    try std.testing.expect(snap2.meta.frame_gen > snap1.meta.frame_gen);
    var arg: u32 = 0;
    try std.testing.expectEqual(@as(usize, 1), wlTestCountRequests(sv[1], 11, 6, &arg)); // wl_surface.commit
    const msg = testAcceptRead(lfd, &buf);
    try std.testing.expect(std.mem.indexOf(u8, msg, "reconcile-kaj-auto!") != null);
    try std.testing.expect(std.mem.indexOf(u8, msg, "\"kaj-pane-5\"") != null);
}

test "wayland: a burst far past 64 events drops no key and keeps the latest configure" {
    const linux = std.os.linux;
    const gpa = std.testing.allocator;
    var sv: [2]i32 = undefined;
    try std.testing.expectEqual(@as(usize, 0), linux.socketpair(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.NONBLOCK, 0, &sv));
    defer _ = linux.close(sv[1]);
    const wl = try gpa.create(wayland.WaylandClient);
    defer gpa.destroy(wl);
    wl.* = .{ .fd = sv[0], .next_id = 40, .keyboard_id = 30 };
    defer wl.deinit();
    wl.wins[0] = .{ .used = true, .pane_id = 3, .surface_id = 11, .xdg_surface_id = 13, .toplevel_id = 12 };
    wl.wins[1] = .{ .used = true, .pane_id = 4, .surface_id = 21, .xdg_surface_id = 23, .toplevel_id = 22 };

    // The compositor's side of the burst, as one byte stream.
    var burst: std.ArrayList(u32) = .empty;
    defer burst.deinit(gpa);
    // First map both panes, then focus pane 3.
    try wlTestAppend(&burst, gpa, 13, 0, &.{1});
    try wlTestAppend(&burst, gpa, 23, 0, &.{2});
    try wlTestAppend(&burst, gpa, 30, 1, &.{ 3, 11, 0 }); // keyboard enter(serial, surface, keys=[])
    // 3000 key presses (well past the ring) with resizes of both panes mixed in.
    const keys: u32 = 3000;
    var serial: u32 = 10;
    for (0..keys) |i| {
        if (i % 100 == 0) {
            const w: u32 = 800 + @as(u32, @intCast(i));
            try wlTestAppend(&burst, gpa, 12, 0, &.{ w, 600, 0 }); // xdg_toplevel.configure(w, h, states=[])
            try wlTestAppend(&burst, gpa, 13, 0, &.{serial}); // xdg_surface.configure(serial)
            try wlTestAppend(&burst, gpa, 22, 0, &.{ w + 1, 500, 0 });
            try wlTestAppend(&burst, gpa, 23, 0, &.{serial + 1});
            serial += 2;
        }
        try wlTestAppend(&burst, gpa, 30, 3, &.{ serial, 0, wayland.KEY_A, 1 }); // key pressed
        serial += 1;
    }
    // Final sizes, after every key.
    try wlTestAppend(&burst, gpa, 12, 0, &.{ 1234, 777, 0 });
    try wlTestAppend(&burst, gpa, 13, 0, &.{serial});
    try wlTestAppend(&burst, gpa, 22, 0, &.{ 4321, 555, 0 });
    try wlTestAppend(&burst, gpa, 23, 0, &.{serial + 1});
    const bytes = std.mem.sliceAsBytes(burst.items);

    var sent: usize = 0;
    var typed: usize = 0;
    var first_maps: usize = 0;
    var last3: [2]u32 = .{ 0, 0 };
    var last4: [2]u32 = .{ 0, 0 };
    var focused = false;
    var max_pending: usize = 0;
    var idle_rounds: usize = 0;
    while (sent < bytes.len or idle_rounds < 3) {
        if (sent < bytes.len) {
            const r: isize = @bitCast(linux.write(sv[1], bytes[sent..].ptr, bytes.len - sent));
            if (r > 0) sent += @intCast(r);
        }
        wl.dispatch();
        max_pending = @max(max_pending, wl.pendingEvents());
        var got = false;
        while (wl.popEvent()) |ev| {
            got = true;
            switch (ev) {
                .input => |inp| {
                    if (inp.pane_id == 3 and std.mem.eql(u8, inp.data[0..inp.len], "a")) typed += 1;
                },
                .configure => |c| {
                    if (c.first_map) first_maps += 1;
                    if (c.pane_id == 3) last3 = .{ c.width, c.height };
                    if (c.pane_id == 4) last4 = .{ c.width, c.height };
                },
                .focus => |f| focused = focused or (f.pane_id == 3 and f.focused),
                else => {},
            }
        }
        idle_rounds = if (got or sent < bytes.len) 0 else idle_rounds + 1;
    }
    try std.testing.expectEqual(@as(usize, keys), typed);
    try std.testing.expect(max_pending > 64); // more than the old 64-slot ring could hold
    try std.testing.expect(focused);
    try std.testing.expectEqual(@as(usize, 2), first_maps);
    try std.testing.expectEqual([2]u32{ 1234, 777 }, last3);
    try std.testing.expectEqual([2]u32{ 4321, 555 }, last4);
}

fn wlTestAppend(list: *std.ArrayList(u32), gpa: std.mem.Allocator, obj: u32, opcode: u16, words: []const u32) !void {
    try list.append(gpa, obj);
    try list.append(gpa, (@as(u32, @intCast((2 + words.len) * 4)) << 16) | opcode);
    try list.appendSlice(gpa, words);
}

test "Malm kitty_gfx_core: parseParams, dimension caps, ImageTable eviction, and PlacementTable" {
    // 1. Untrusted k=v,... parsing (defaults, negative z, invalid f preserving default, overflow -> 0)
    const p = kitty_gfx.parseParams("a=T,f=100,f=bogus,s=64,v=32,i=7,p=3,z=-5,c=4,r=2,C=1,q=2,bad,x=99999999999999,=1,k=");
    try std.testing.expectEqual(@as(u8, 'T'), p.action);
    try std.testing.expect(p.has_action);
    try std.testing.expectEqual(@as(u32, 100), p.fmt); // invalid f=bogus kept previous 100
    try std.testing.expectEqual(@as(u32, 64), p.width);
    try std.testing.expectEqual(@as(u32, 32), p.height);
    try std.testing.expectEqual(@as(u32, 7), p.image_id);
    try std.testing.expectEqual(@as(u32, 3), p.placement_id);
    try std.testing.expectEqual(@as(i32, -5), p.z_index);
    try std.testing.expectEqual(@as(u32, 4), p.cols);
    try std.testing.expectEqual(@as(u32, 2), p.rows);
    try std.testing.expectEqual(@as(u8, 1), p.cursor_policy);
    try std.testing.expectEqual(@as(u8, 2), p.quiet);
    try std.testing.expectEqual(@as(u32, 0), p.src_x); // overflow -> 0

    // 2. Dimension & byte-cap validation (4096 max dim, 16 MiB RGBA cap)
    try std.testing.expect(kitty_gfx_core.validate_dimensions(1, 1));
    try std.testing.expect(kitty_gfx_core.validate_dimensions(2048, 2048)); // 16 MiB exact
    try std.testing.expect(!kitty_gfx_core.validate_dimensions(0, 10));
    try std.testing.expect(!kitty_gfx_core.validate_dimensions(4097, 1));
    try std.testing.expect(!kitty_gfx_core.validate_dimensions(4096, 4096)); // 64 MiB > 16 MiB
    try std.testing.expectEqual(@as(?u64, 16), kitty_gfx_core.expected_payload_bytes(32, 2, 2));
    try std.testing.expectEqual(@as(?u64, 12), kitty_gfx_core.expected_payload_bytes(24, 2, 2));
    try std.testing.expectEqual(@as(?u64, null), kitty_gfx_core.expected_payload_bytes(32, 4096, 4096));
    try std.testing.expectEqual(@as(?u64, null), kitty_gfx_core.expected_payload_bytes(99, 2, 2));

    // 3. ImageTable 32-slot insert, lookup, eviction at capacity, and delete
    var imgs: kitty_gfx_core.ImageTable = .{};
    for (1..33) |i| {
        const res = kitty_gfx_core.image_table_put(&imgs, @intCast(i), 10, 10);
        try std.testing.expectEqual(@as(u32, 0), res.evicted_id);
        try std.testing.expectEqual(@as(?usize, i - 1), kitty_gfx_core.image_table_find(&imgs, @intCast(i)));
    }
    const ev = kitty_gfx_core.image_table_put(&imgs, 99, 16, 16);
    try std.testing.expectEqual(@as(usize, 0), ev.slot);
    try std.testing.expectEqual(@as(u32, 1), ev.evicted_id);
    try std.testing.expect(kitty_gfx_core.image_table_find(&imgs, 1) == null);
    try std.testing.expectEqual(@as(?usize, 0), kitty_gfx_core.image_table_find(&imgs, 99));
    try std.testing.expect(kitty_gfx_core.image_table_delete(&imgs, 99));
    try std.testing.expect(!kitty_gfx_core.image_table_delete(&imgs, 99));

    // 4. PlacementTable upsert, replace by (image_id, placement_id), and remove_for_image
    var pls: kitty_gfx_core.PlacementTable = .{};
    const s1 = kitty_gfx_core.placement_table_upsert(&pls, 7, &p, 1, 2);
    const s2 = kitty_gfx_core.placement_table_upsert(&pls, 7, &p, 5, 6);
    try std.testing.expectEqual(s1, s2);
    try std.testing.expectEqual(@as(u16, 5), pls.slots[s2].col);
    try std.testing.expectEqual(@as(usize, 1), kitty_gfx_core.placement_table_remove_for_image(&pls, 7));
    try std.testing.expectEqual(@as(usize, 0), kitty_gfx_core.placement_table_remove_for_image(&pls, 7));

    // 5. End-to-end KittyGfxState RGBA transmit+display+delete via Malm core
    const gpa = std.testing.allocator;
    var st: kitty_gfx.KittyGfxState = .{};
    defer st.deinit(gpa);
    const apc = "Ga=T,f=32,s=1,v=1,i=42;/wAA/w=="; // 1x1 red pixel RGBA
    st.apcStart();
    for (apc) |b| st.apcPut(gpa, b);
    const r = st.handleApcEnd(gpa, 0, 0, 10, 20);
    try std.testing.expect(r.dirty);
    try std.testing.expectEqualStrings("\x1b_Gi=42;OK\x1b\\", r.reply());
    try std.testing.expectEqual(@as(usize, 1), st.pending_upload_count);
    try std.testing.expect(kitty_gfx_core.image_table_find(&st.image_table, 42) != null);

    // Delete image + placements (d=I)
    const del = "Ga=d,d=I,i=42";
    st.apcStart();
    for (del) |b| st.apcPut(gpa, b);
    const rd = st.handleApcEnd(gpa, 0, 0, 10, 20);
    try std.testing.expect(rd.dirty);
    try std.testing.expect(kitty_gfx_core.image_table_find(&st.image_table, 42) == null);
    try std.testing.expectEqual(@as(usize, 1), st.pending_drop_count);
    try std.testing.expectEqual(@as(u32, 42), st.pending_drops[0]);
}

test "macOS kinetic scroll: finger flick coasts smoothly with exponential decay and cancels instantly on hold/stop" {
    var acc: wayland.ScrollAccumulator = .{};
    acc.onAxisSource(1); // finger

    // Simulate a brisk 3-frame finger flick upward into scrollback (negative axis -> positive lines)
    var lines_active: i32 = 0;
    acc.queueAxisTimed(1000, -18 * 256);
    lines_active += acc.commitFrame(12.0);
    acc.queueAxisTimed(1016, -24 * 256);
    lines_active += acc.commitFrame(12.0);
    acc.queueAxisTimed(1032, -24 * 256);
    lines_active += acc.commitFrame(12.0);
    try std.testing.expect(lines_active > 0);
    try std.testing.expect(acc.vel_px_s < -500.0);

    // Finger lifts (axis_stop) -> coasting starts
    try std.testing.expect(acc.onFingerStop());
    try std.testing.expect(acc.coasting);

    // Tick 60Hz frames until coast stops naturally; lines must keep scrolling upward and stop finitely
    var coast_lines: i32 = 0;
    var ticks: usize = 0;
    while (acc.coasting and ticks < 240) : (ticks += 1) {
        const l = acc.tickCoast(0.0166667, 12.0);
        try std.testing.expect(l >= 0);
        coast_lines += l;
    }
    try std.testing.expect(!acc.coasting);
    try std.testing.expect(coast_lines >= 10);
    try std.testing.expect(ticks > 10 and ticks < 200);

    // Gentle slow scroll does NOT coast on lift
    acc.onAxisSource(1);
    acc.queueAxisTimed(2000, -1 * 256);
    _ = acc.commitFrame(12.0);
    acc.queueAxisTimed(2050, -1 * 256);
    _ = acc.commitFrame(12.0);
    try std.testing.expect(!acc.onFingerStop());
    try std.testing.expect(!acc.coasting);

    // Touch-down cancel (hold.begin) stops an active coast immediately
    acc.onAxisSource(1);
    acc.queueAxisTimed(3000, -24 * 256);
    _ = acc.commitFrame(12.0);
    acc.queueAxisTimed(3016, -24 * 256);
    _ = acc.commitFrame(12.0);
    try std.testing.expect(acc.onFingerStop());
    acc.cancelCoast();
    try std.testing.expect(!acc.coasting);
    try std.testing.expectEqual(@as(i32, 0), acc.tickCoast(0.0166667, 12.0));
}

// Cmd+Y thread ids (T635): a varv thread id (`T` and digits) is a hint exactly
// when it stands alone as a word, and a path token stays one hint with no ids
// picked out of it. The oracle is the generator: it plants each id and slash and
// knows the characters it glued on either side, so it never asks the extractor
// what a word is. Swarm: each case draws its own segment weights, pane size and
// row lengths. Replay a failure with KAJ_PROP_SEED=<seed>.
// Kaj once kept only a token's first 128 cells; the *_128 reach claims keep long
// ids, paths and slashes past that edge in the swarm.
const IdReach = enum { at_row_start, at_row_end, glued_left, glued_right, id_past_cell_128, at_hints_max, id_over_128_cells, id_in_path, path_over_128_cells, slash_past_cell_128 };

/// TEXT_OFF/TEXT_LEN index the typed bytes.
const IdExpect = struct { row: u16, col_start: u16, col_end: u16, text_off: usize, text_len: usize };

const SegKind = enum { id, word, sep_space, sep_token, underscore, symbol, slash };

fn isWordByte(c: u8) bool {
    return std.ascii.isAlphanumeric(c) or c == '_';
}

const IdRow = struct {
    gpa: std.mem.Allocator,
    reach: *std.EnumArray(IdReach, bool),
    expect: *std.ArrayListUnmanaged(IdExpect),
    row: u16,
    cols: u16,
    tok_col: u16 = 0,
    tok_byte: usize = 0,
    tok_slash: bool = false,
    tok_ids: std.ArrayListUnmanaged(IdExpect) = .empty,
    pending: ?IdExpect = null, // planted id whose right neighbour is not drawn yet

    /// The planted id's right neighbour is a boundary (or the row edge).
    fn keepPending(self: *IdRow) !void {
        const p = self.pending orelse return;
        self.pending = null;
        try self.tok_ids.append(self.gpa, p);
    }

    /// The token ends at END_COL: a path of 4+ cells is one hint, else its ids.
    fn endToken(self: *IdRow, bytes: []const u8, end_col: u16) !void {
        try self.keepPending();
        if (self.tok_slash and end_col - self.tok_col >= 4) {
            try self.expect.append(self.gpa, .{ .row = self.row, .col_start = self.tok_col, .col_end = end_col, .text_off = self.tok_byte, .text_len = bytes.len - self.tok_byte });
            if (self.tok_ids.items.len > 0) self.reach.set(.id_in_path, true);
            if (end_col - self.tok_col > 128) self.reach.set(.path_over_128_cells, true);
        } else for (self.tok_ids.items) |p| {
            try self.expect.append(self.gpa, p);
            if (p.col_start == 0) self.reach.set(.at_row_start, true);
            if (p.col_end == self.cols) self.reach.set(.at_row_end, true);
            if (p.col_end - self.tok_col > 128) self.reach.set(.id_past_cell_128, true);
            if (p.text_len > 128) self.reach.set(.id_over_128_cells, true);
        }
        self.tok_ids.clearRetainingCapacity();
        self.tok_slash = false;
    }
};

fn checkThreadIdCase(gpa: std.mem.Allocator, rnd: std.Random, reach: *std.EnumArray(IdReach, bool)) !void {
    const col_menu = [_]u16{ 1, 2, 4, 12, 40, 80, 127, 128, 129, 200, 256 };
    const row_menu = [_]u16{ 1, 2, 5, 24, 60 };
    // Dense cases (full rows of short ids and spaces on a big pane) plant more
    // than hints_max ids; other cases rarely do.
    // Deep cases (no spaces, rare slashes, 256 cols) make row-long tokens whose
    // first slash lies past cell 128.
    const mode = rnd.uintLessThan(u8, 8);
    const dense = mode == 0;
    const deep = mode == 1;
    const cols = if (deep) 256 else if (dense) @max(128, col_menu[rnd.uintLessThan(usize, col_menu.len)]) else col_menu[rnd.uintLessThan(usize, col_menu.len)];
    const rows = if (dense) 60 else row_menu[rnd.uintLessThan(usize, row_menu.len)];
    var weights = std.EnumArray(SegKind, u32).initUndefined();
    for (&weights.values) |*w| w.* = if (rnd.uintLessThan(u8, 4) == 0) 0 else rnd.intRangeAtMost(u32, 1, 10);
    if (weights.get(.id) == 0) weights.set(.id, 1);
    if (dense) {
        for (&weights.values) |*w| w.* = 0;
        weights.set(.id, 1);
        weights.set(.sep_space, 3);
    }
    if (deep) {
        weights.set(.sep_space, 0);
        weights.set(.symbol, 0);
        weights.set(.slash, 1);
    }
    if (rnd.boolean()) weights.set(.slash, 0); // paths swallow ids; leave half the cases without
    var total: u32 = 0;
    for (weights.values) |w| total += w;
    // Long ids and separator runs reach past 128 cells; without them rows
    // pack enough ids to reach hints_max.
    const long_runs = deep or (!dense and rnd.boolean());

    var bytes: std.ArrayListUnmanaged(u8) = .empty;
    defer bytes.deinit(gpa);
    var expect: std.ArrayListUnmanaged(IdExpect) = .empty;
    defer expect.deinit(gpa);

    for (0..rows) |r| {
        if (r > 0) try bytes.appendSlice(gpa, "\r\n");
        const len_menu = [_]u16{ 0, 1, cols / 2, cols };
        const target = if (dense or deep) cols else if (rnd.boolean()) len_menu[rnd.uintLessThan(usize, len_menu.len)] else rnd.uintAtMost(u16, cols);
        var row: IdRow = .{ .gpa = gpa, .reach = reach, .expect = &expect, .row = @intCast(r), .cols = cols, .tok_byte = bytes.items.len };
        defer row.tok_ids.deinit(gpa);
        var col: u16 = 0;
        var last: u8 = ' '; // the row edge is a boundary
        while (true) {
            var pick = rnd.uintLessThan(u32, total);
            var kind: SegKind = .id;
            for (weights.values, 0..) |w, k| {
                if (pick < w) {
                    kind = std.EnumArray(SegKind, u32).Indexer.keyForIndex(k);
                    break;
                }
                pick -= w;
            }
            var seg: [160]u8 = undefined;
            var seg_len: usize = 0; // bytes
            var seg_cols: u16 = 0;
            switch (kind) {
                .id => {
                    const digit_menu = [_]usize{ 1, 2, 3, 4, 9, 126, 127, 128 };
                    const nd = digit_menu[rnd.uintLessThan(usize, if (long_runs) digit_menu.len else 5)];
                    seg[0] = 'T';
                    for (1..nd + 1) |k| seg[k] = '0' + rnd.uintLessThan(u8, 10);
                    seg_len = nd + 1;
                    seg_cols = @intCast(seg_len);
                },
                .word => {
                    const letters = "ghijkmnpqrsuvwxyzGHIJKLMNOPQRSUVWXYZ"; // no hex letter, no T
                    const rest = "ghijkmnpqrsuvwxyzGHIJKLMNOPQRSUVWXYZ0123456789_";
                    const n = rnd.intRangeAtMost(usize, 1, 6);
                    const first = rnd.uintLessThan(usize, n);
                    for (0..n) |k| seg[k] = if (k == first) letters[rnd.uintLessThan(usize, letters.len)] else rest[rnd.uintLessThan(usize, rest.len)];
                    seg_len = n;
                    seg_cols = @intCast(n);
                },
                .sep_space, .sep_token, .underscore, .slash => {
                    const set = switch (kind) {
                        .sep_space => " ,()<>\"';{}",
                        .sep_token => "[]:.!?-=#@*+~|&%$^",
                        .slash => "/",
                        else => "_",
                    };
                    const n = if (long_runs and rnd.uintLessThan(u8, 4) == 0) rnd.intRangeAtMost(usize, 1, 150) else rnd.intRangeAtMost(usize, 1, 3);
                    for (0..n) |k| seg[k] = set[rnd.uintLessThan(usize, set.len)];
                    seg_len = n;
                    seg_cols = @intCast(n);
                },
                .symbol => {
                    const syms = [_][]const u8{ "→", "│", "•" };
                    const s = syms[rnd.uintLessThan(usize, syms.len)];
                    @memcpy(seg[0..s.len], s);
                    seg_len = s.len;
                    seg_cols = 1;
                },
            }
            if (col + seg_cols > target) break;
            if (kind == .symbol or kind == .sep_space) {
                try row.endToken(bytes.items, col);
            } else if (row.pending != null) {
                if (isWordByte(seg[0])) {
                    reach.set(.glued_right, true);
                    row.pending = null;
                } else try row.keepPending();
            }
            if (kind == .slash) {
                // The token's first slash past cell 128 still makes it a path.
                if (!row.tok_slash and col - row.tok_col >= 128) reach.set(.slash_past_cell_128, true);
                row.tok_slash = true;
            }
            if (kind == .id) {
                if (isWordByte(last)) reach.set(.glued_left, true) else {
                    row.pending = .{ .row = @intCast(r), .col_start = col, .col_end = col + seg_cols, .text_off = bytes.items.len, .text_len = seg_len };
                }
            }
            try bytes.appendSlice(gpa, seg[0..seg_len]);
            col += seg_cols;
            last = if (kind == .symbol) ' ' else seg[seg_len - 1];
            if (kind == .symbol or kind == .sep_space) {
                row.tok_col = col;
                row.tok_byte = bytes.items.len;
            }
        }
        try row.endToken(bytes.items, col);
    }
    if (expect.items.len > limits.hints_max) reach.set(.at_hints_max, true);

    var pane: vt_pane.Pane = .{};
    try pane.initPtyVt(gpa, 1, cols, rows);
    defer pane.deinit(gpa);
    pane.feedVt(bytes.items, 0);
    _ = pane.publishIfDue(1000) orelse return error.TestUnexpectedResult;
    var surface: vt_pane.SurfaceText = undefined;
    try std.testing.expect(pane.readSurface(&surface));
    var matches: [limits.hints_max]hints.HintMatch = undefined;
    var text_buf: [sgtg2.MAX_CELLS]u8 = undefined;
    const n = hints.extract(&surface, &matches, &text_buf);
    const want = expect.items[0..@min(expect.items.len, limits.hints_max)];
    errdefer std.debug.print("pane {d}x{d}, typed: {s}\nwant {d} hints, got {d}\n", .{ cols, rows, bytes.items, want.len, n });
    try std.testing.expectEqual(want.len, n);
    for (want, matches[0..n]) |e, m| {
        try std.testing.expectEqualStrings(bytes.items[e.text_off..][0..e.text_len], m.text);
        try std.testing.expectEqual(e.row, m.row);
        try std.testing.expectEqual(e.col_start, m.col_start);
        try std.testing.expectEqual(e.col_end, m.col_end);
        try std.testing.expectEqual(@as(f32, @floatFromInt(@as(u32, pane.pad_x) + @as(u32, e.col_start) * pane.cell_w)), m.x_px);
    }
}

test "hints: a varv thread id is a Cmd+Y hint exactly when it stands alone as a word (swarm PBT)" {
    const gpa = std.testing.allocator;
    try runSwarm(IdReach, 400, .{gpa}, checkThreadIdCase);
}

/// T639 model: the pane of each tab that last had the keyboard. A raise of the active
/// tab focuses that pane while it is still the tab's pair, else the tab's own (0).
const FocusModel = struct {
    owners: [16]u32 = @splat(0),
    last: [16]u32 = @splat(0),
    n: usize = 0,

    fn slot(m: *FocusModel, owner: u32) ?usize {
        for (0..m.n) |i| if (m.owners[i] == owner) return i;
        return null;
    }
};

fn testPairOf(d: *kaj_main.Daemon, owner: u32) u32 {
    for (&d.panes) |*p| if (p.used and p.pair_owner_id == owner) return p.id;
    return 0;
}

fn testFreePane(d: *kaj_main.Daemon) ?*vt_pane.Pane {
    for (&d.panes) |*p| if (!p.used) return p;
    return null;
}

test "T639 property: a raised tab focuses the pane that had the keyboard last, its pair or its own" {
    const gpa = std.testing.allocator;
    const d = try gpa.create(kaj_main.Daemon);
    defer gpa.destroy(d);
    var reach_pair: usize = 0; // raises that must focus the pair
    var reach_gone: usize = 0; // the pair had the keyboard, then closed or was replaced
    var seed: u64 = 0;
    while (seed < 400) : (seed += 1) {
        d.* = .{ .gpa = gpa };
        var m: FocusModel = .{};
        var prng = std.Random.DefaultPrng.init(seed);
        const r = prng.random();
        // Swarm: each case draws its own weights, some ops off entirely.
        var w: [6]u32 = undefined;
        for (&w) |*x| x.* = if (r.uintLessThan(u32, 4) == 0) 0 else r.intRangeAtMost(u32, 1, 10);
        w[4] = @max(w[4], 1); // focus always runs
        const steps = switch (r.uintLessThan(u32, 3)) {
            0 => r.intRangeAtMost(usize, 1, 8),
            1 => r.intRangeAtMost(usize, 9, 60),
            else => r.intRangeAtMost(usize, 61, 300),
        };
        var gone: [16]bool = @splat(false); // the slot's last pair closed while it had the keyboard
        for (0..steps) |_| {
            var total: u32 = 0;
            for (w) |x| total += x;
            var pick = r.uintLessThan(u32, total);
            var op: usize = 0;
            while (pick >= w[op]) : (op += 1) pick -= w[op];
            switch (op) {
                0 => if (m.n < m.owners.len) { // a new tab
                    const p = testFreePane(d) orelse continue;
                    const id = d.next_pane_id;
                    d.next_pane_id += 1;
                    p.* = .{ .used = true, .id = id };
                    _ = tabs.strip_open(&d.strip, id, 0);
                    m.owners[m.n] = id;
                    m.last[m.n] = id;
                    m.n += 1;
                },
                1 => if (m.n > 0) { // a pair opens under a tab, replacing its old one
                    const i = r.uintLessThan(usize, m.n);
                    const old = testPairOf(d, m.owners[i]);
                    if (old != 0) d.findPane(old).?.* = .{};
                    const p = testFreePane(d) orelse continue;
                    const id = d.next_pane_id;
                    d.next_pane_id += 1;
                    p.* = .{ .used = true, .id = id, .pair_owner_id = m.owners[i] };
                    if (old != 0 and m.last[i] == old) gone[i] = true;
                },
                2 => if (m.n > 0) { // a pair closes
                    const i = r.uintLessThan(usize, m.n);
                    const old = testPairOf(d, m.owners[i]);
                    if (old != 0) {
                        d.findPane(old).?.* = .{};
                        if (m.last[i] == old) gone[i] = true;
                    }
                },
                3 => if (m.n > 1) { // a tab closes with its pair
                    const i = r.uintLessThan(usize, m.n);
                    const owner = m.owners[i];
                    const pair = testPairOf(d, owner);
                    if (pair != 0) d.findPane(pair).?.* = .{};
                    d.findPane(owner).?.* = .{};
                    const idx = for (0..d.strip.count) |k| {
                        if (d.strip.pane_ids[k] == owner) break k;
                    } else unreachable;
                    _ = tabs.strip_close(&d.strip, idx, true);
                    m.owners[i] = m.owners[m.n - 1];
                    m.last[i] = m.last[m.n - 1];
                    gone[i] = gone[m.n - 1];
                    m.n -= 1;
                },
                4 => { // keyboard focus: a tab's pane, its pair, an unknown id, or a leave
                    const focused = r.uintLessThan(u32, 5) != 0;
                    const id: u32 = if (m.n == 0 or r.uintLessThan(u32, 8) == 0)
                        r.intRangeAtMost(u32, 0, d.next_pane_id + 2)
                    else blk: {
                        const i = r.uintLessThan(usize, m.n);
                        const pair = testPairOf(d, m.owners[i]);
                        break :blk if (pair != 0 and r.boolean()) pair else m.owners[i];
                    };
                    d.noteFocus(id, focused);
                    if (focused) {
                        for (0..m.n) |i| {
                            if (id == m.owners[i] or (id != 0 and id == testPairOf(d, m.owners[i]))) {
                                m.last[i] = id;
                                gone[i] = false;
                            }
                        }
                    }
                },
                else => if (m.n > 0) { // a tab is raised
                    d.strip.active = r.uintLessThan(usize, d.strip.count);
                },
            }
            // After every step: what a raise of the active tab would focus.
            if (d.strip.count == 0) continue;
            const owner = d.strip.pane_ids[d.strip.active];
            const i = m.slot(owner).?;
            const pair = testPairOf(d, owner);
            const want: u32 = if (pair != 0 and m.last[i] == pair) pair else 0;
            const got = d.raiseFocusPane();
            if (got != want) {
                std.debug.print("seed {d}: active tab {d}, last keyboard pane {d}, pair {d}: raise focuses {d}, want {d}\n", .{ seed, owner, m.last[i], pair, got, want });
                return error.TestUnexpectedResult;
            }
            if (want != 0) reach_pair += 1;
            if (gone[i]) reach_gone += 1;
        }
    }
    // Reach: the property saw both raises that must go to the pair and ones whose pair is gone.
    try std.testing.expect(reach_pair > 100);
    try std.testing.expect(reach_gone > 20);
}

// Exec-reload hands a running daemon's panes to another build through a memfd. The
// promise: that build takes the state whole (every pane's screen and scrollback
// text, cursor and DEC modes, the tabs, the reload count) or refuses it with an error, which is what lets
// `kaj server --exec-reload` hand it back instead of running on a misread state.
// Oracle: the source panes (round trip). Mutations stand for what a different or
// broken build sees: another ABI in the header, a truncated memfd, a flipped byte.
// Swarm: pane count, sizes, line count (under a screen, past it, past the 4096-line
// scrollback ring), line widths and alt-screen use are drawn per case.
// Replay a failure with KAJ_PROP_SEED=<seed>.
const ReloadReach = enum { whole, standalone_closing, scrollback_full, alt_screen, three_panes, abi_refused, truncated_refused, flip_taken, flip_refused };
const ReloadMutation = enum { none, other_abi, truncate, flip };

fn reloadCase(gpa: std.mem.Allocator, rnd: std.Random, reach: *std.EnumArray(ReloadReach, bool)) !void {
    const linux = std.os.linux;
    var src_strip: tabs.TabStrip = .{};
    var src: [limits.panes_max]vt_pane.Pane = @splat(.{});
    defer for (&src) |*p| {
        p.exit_fd = -1;
        if (p.used) p.deinit(gpa);
    };
    const n_panes = rnd.intRangeAtMost(usize, 1, 3);
    for (0..n_panes) |i| {
        const id: u32 = @intCast(i + 1);
        const cols = rnd.intRangeAtMost(u16, 2, 120);
        const rows = rnd.intRangeAtMost(u16, 2, 40);
        try src[i].initPtyVt(gpa, id, cols, rows);
        src[i].enableScrollback(gpa);
        const lines: usize = switch (rnd.uintLessThan(u8, 3)) {
            0 => rnd.uintLessThan(usize, rows),
            1 => rnd.intRangeAtMost(usize, rows, 300),
            else => rnd.intRangeAtMost(usize, vt_pane.SCROLLBACK_LINES - 50, vt_pane.SCROLLBACK_LINES + 200),
        };
        var line: [260]u8 = undefined;
        for (0..lines) |l| {
            const w = rnd.uintLessThan(usize, @min(line.len, @as(usize, cols) * 2 + 1));
            for (line[0..w], 0..) |*c, k| c.* = 'a' + @as(u8, @intCast((l + k) % 26));
            if (l % 5 == 0) {
                var sgr: [32]u8 = undefined;
                src[i].feedVt(std.fmt.bufPrint(&sgr, "\x1b[{d};38;2;{d};7;9;48;5;{d}m", .{ rnd.intRangeAtMost(u8, 1, 9), rnd.int(u8), rnd.int(u8) }) catch unreachable, 0);
            }
            src[i].feedVt(line[0..w], 0);
            src[i].feedVt("\x1b[0m\r\n", 0);
        }
        if (rnd.boolean()) {
            src[i].feedVt("\x1b[?1049hon the alt screen", 0);
            reach.set(.alt_screen, true);
        }
        for ([_]u16{ 1, 6, 7, 25, 1000, 1002, 1003, 1004, 1006, 1007, 2004, 2027, 2033, 2048 }) |mode| {
            var seq: [16]u8 = undefined;
            src[i].feedVt(std.fmt.bufPrint(&seq, "\x1b[?{d}{c}", .{ mode, @as(u8, if (rnd.boolean()) 'h' else 'l') }) catch unreachable, 0);
        }
        if (src[i].sbCount() == vt_pane.SCROLLBACK_LINES) reach.set(.scrollback_full, true);
        if (rnd.boolean()) {
            src[i].standalone = true;
            src[i].app_id_len = rnd.uintAtMost(usize, src[i].app_id_buf.len);
            rnd.bytes(src[i].app_id_buf[0..src[i].app_id_len]);
            if (rnd.boolean()) src[i].exit_fd = rnd.intRangeAtMost(i32, 1 << 20, 1 << 21);
            if (rnd.boolean()) src[i].closing_by_ms = rnd.intRangeAtMost(i64, 1, std.math.maxInt(i64));
            if (src[i].exit_fd >= 0 and src[i].closing_by_ms != 0) reach.set(.standalone_closing, true);
        } else _ = tabs.strip_open(&src_strip, id, 0);
    }
    if (n_panes == 3) reach.set(.three_panes, true);

    const generation = rnd.int(u32);
    // Numbers no fd here has: taking the state sets CLOEXEC on them.
    const listen_fd = rnd.intRangeAtMost(i32, 1 << 20, 1 << 21);
    const lock_fd = rnd.intRangeAtMost(i32, 1 << 20, 1 << 21);
    const fd = try reload.serializeToMemfd(listen_fd, lock_fd, 50, generation, &src_strip, &src);
    defer _ = linux.close(fd);
    const size: usize = @intCast(linux.lseek(fd, 0, linux.SEEK.END));
    const m = rnd.enumValue(ReloadMutation);
    switch (m) {
        .none => {},
        .other_abi => {
            const other = reload.ABI ^ (rnd.int(u64) | 1);
            _ = linux.pwrite(fd, std.mem.asBytes(&other), 8, @offsetOf(reload.ReloadHeader, "abi"));
        },
        .truncate => _ = linux.ftruncate(fd, @intCast(rnd.uintLessThan(usize, size))),
        .flip => {
            // Most bytes are cells, where any value is a valid cell; aim a third of the
            // flips at the header's fixed fields (magic, version, ABI, counts), where
            // most refusals live, and a third at the header and first pane record. With
            // only the latter, 160 cases missed flip_refused on most seeds.
            const meta = @sizeOf(reload.ReloadHeader) + @sizeOf(reload.ReloadPaneRecord);
            const fixed = @offsetOf(reload.ReloadHeader, "strip_pane_ids");
            const off = rnd.uintLessThan(usize, switch (rnd.uintLessThan(u8, 3)) {
                0 => @min(size, fixed),
                1 => @min(size, meta),
                else => size,
            });
            var b: [1]u8 = undefined;
            _ = linux.pread(fd, &b, 1, @intCast(off));
            b[0] ^= rnd.intRangeAtMost(u8, 1, 255);
            _ = linux.pwrite(fd, &b, 1, @intCast(off));
        },
    }

    var dst_strip: tabs.TabStrip = .{};
    var dst: [limits.panes_max]vt_pane.Pane = @splat(.{});
    // The restored fds are the source panes' own (or flipped garbage): never close them here.
    defer for (&dst) |*p| {
        if (p.used) {
            p.exit_fd = -1;
            p.pty_master_fd = -1;
            p.native_ctrl_fd = -1;
            p.slab_fd = -1;
            p.wake_fd = -1;
            p.input_fd = -1;
            p.vt_slab_fd = -1;
            p.vt_wake_fd = -1;
            p.deinit(gpa);
        }
    };
    const res = reload.deserializeFromFd(fd, gpa, &dst_strip, &dst, false) catch |err| {
        switch (m) {
            .none => return err,
            .other_abi => {
                try std.testing.expectEqual(error.ReloadAbiMismatch, err);
                reach.set(.abi_refused, true);
            },
            .truncate => reach.set(.truncated_refused, true),
            .flip => reach.set(.flip_refused, true),
        }
        return;
    };
    switch (m) {
        .other_abi, .truncate => return error.MutatedStateTaken,
        .flip => {
            reach.set(.flip_taken, true);
            return;
        },
        .none => {},
    }
    try std.testing.expectEqual(generation, res.generation);
    try std.testing.expectEqual(n_panes, res.pane_count);
    try std.testing.expectEqual([_]i32{ listen_fd, lock_fd }, [_]i32{ res.listen_fd, res.lock_fd });
    try std.testing.expectEqual(src_strip.count, dst_strip.count);
    try std.testing.expectEqualSlices(u32, src_strip.pane_ids[0..src_strip.count], dst_strip.pane_ids[0..dst_strip.count]);
    for (0..n_panes) |i| {
        try std.testing.expectEqual(src[i].sbCount(), dst[i].sbCount());
        try std.testing.expectEqual(src[i].cur, dst[i].cur);
        try std.testing.expectEqual(src[i].standalone, dst[i].standalone);
        try std.testing.expectEqualStrings(src[i].appId(), dst[i].appId());
        try std.testing.expectEqual(src[i].exit_fd, dst[i].exit_fd);
        try std.testing.expectEqual(src[i].closing_by_ms, dst[i].closing_by_ms);
        inline for (@typeInfo(vt_pane.Pane).@"struct".field_names) |name| {
            if (comptime std.mem.startsWith(u8, name, "mode_")) try std.testing.expectEqual(@field(src[i], name), @field(dst[i], name));
        }
        for (0..src[i].sbCount()) |r| {
            var want_buf: scrollback.RowBuf = undefined;
            var got_buf: scrollback.RowBuf = undefined;
            const want_row = src[i].scrollback.?.read(r, &want_buf);
            const got_row = dst[i].scrollback.?.read(r, &got_buf);
            try std.testing.expectEqualSlices(sgtg2.TermCell, want_row.cells, got_row.cells);
            try std.testing.expectEqual(want_row.wrapped, got_row.wrapped);
        }
        const want = try src[i].scrollbackText(gpa);
        defer gpa.free(want);
        const got = try dst[i].scrollbackText(gpa);
        defer gpa.free(got);
        try std.testing.expectEqualStrings(want, got);
        // Leaving the alt screen in the new build puts the cursor where the old one would.
        for ([_]*vt_pane.Pane{ &src[i], &dst[i] }) |p| {
            p.pty_master_fd = -1;
            p.feedVt("\x1b[?1049l", 0);
        }
        try std.testing.expectEqual([_]u16{ src[i].cur.cx, src[i].cur.cy }, [_]u16{ dst[i].cur.cx, dst[i].cur.cy });
    }
    reach.set(.whole, true);
}

test "exec-reload state is taken whole or refused" {
    try runSwarm(ReloadReach, 160, .{std.testing.allocator}, reloadCase);
}

// The scrollback stores rows packed. The promise: whatever was pushed reads back cell for
// cell, oldest rows leave first once the ring is full, and a popped row is the newest one.
// Oracle: a plain list of the unpacked rows. The allocator checks that nothing leaks.
// Swarm: each case draws its op weights, its length (up to past the 4096-row ring) and how
// cells repeat: long runs, short runs, or every field new in every cell (the largest packed
// row), with values from the varint boundaries as well as the whole u32 range.
const SbReach = enum { ring_full, pop_after_full, widest_row, empty_row, all_fields_change, clear_nonempty };

fn sbValue(rnd: std.Random) u32 {
    const menu = [_]u32{ 0, 1, ' ', 0x7F, 0x80, 0x3FFF, 0x4000, 0x1FFFFF, 0x200000, 0xFFFFFFF, 0x10000000, std.math.maxInt(u32) };
    return if (rnd.boolean()) menu[rnd.uintLessThan(usize, menu.len)] else rnd.int(u32);
}

fn sbRow(rnd: std.Random, buf: *scrollback.RowBuf, change_of_8: u8) []sgtg2.TermCell {
    const cols: usize = switch (rnd.uintLessThan(u8, 8)) {
        0 => 0,
        1 => 1,
        2 => buf.len - 1,
        3 => buf.len,
        else => rnd.uintAtMost(usize, buf.len),
    };
    var cell = scrollback.blank;
    for (buf[0..cols]) |*out| {
        if (rnd.uintLessThan(u8, 8) < change_of_8) cell.cp = sbValue(rnd);
        if (rnd.uintLessThan(u8, 8) < change_of_8) cell.fg_rgba = sbValue(rnd);
        if (rnd.uintLessThan(u8, 8) < change_of_8) cell.bg_rgba = sbValue(rnd);
        if (rnd.uintLessThan(u8, 8) < change_of_8) cell.attrs = sbValue(rnd);
        out.* = cell;
    }
    return buf[0..cols];
}

fn scrollbackCase(gpa: std.mem.Allocator, rnd: std.Random, reach: *std.EnumArray(SbReach, bool)) !void {
    const Kept = struct { cells: []sgtg2.TermCell, wrapped: bool };
    var sb = try scrollback.Scrollback.init(gpa);
    defer sb.deinit();
    var model: std.ArrayListUnmanaged(Kept) = .empty;
    defer {
        for (model.items) |r| gpa.free(r.cells);
        model.deinit(gpa);
    }
    // Rows the ring has dropped stay at the front of the list until the case ends.
    var gone: usize = 0;
    const change_of_8 = ([_]u8{ 0, 1, 4, 8 })[rnd.uintLessThan(usize, 4)];
    const weights = [_]u32{ 200, rnd.uintAtMost(u32, 100), rnd.uintAtMost(u32, 1) };
    const steps: usize = switch (rnd.uintLessThan(u8, 6)) {
        0 => rnd.uintAtMost(usize, 8),
        1 => 2 * scrollback.LINES + rnd.uintLessThan(usize, 2000),
        else => rnd.intRangeAtMost(usize, 9, 400),
    };
    var full_once = false;
    var got: scrollback.RowBuf = undefined;
    var src: scrollback.RowBuf = undefined;
    for (0..steps) |_| {
        switch (rnd.weightedIndex(u32, &weights)) {
            0 => {
                const cells = sbRow(rnd, &src, change_of_8);
                const wrapped = rnd.boolean();
                try std.testing.expect(sb.push(cells, wrapped));
                const copy = try gpa.dupe(sgtg2.TermCell, cells);
                errdefer gpa.free(copy);
                try model.append(gpa, .{ .cells = copy, .wrapped = wrapped });
                if (model.items.len - gone > scrollback.LINES) gone += 1;
                if (cells.len == src.len) reach.set(if (change_of_8 == 8) .all_fields_change else .widest_row, true);
                if (cells.len == 0) reach.set(.empty_row, true);
            },
            1 => {
                const row = sb.pop(&got);
                if (model.items.len == gone) {
                    try std.testing.expect(row == null);
                } else {
                    const want = model.pop().?;
                    defer gpa.free(want.cells);
                    try std.testing.expectEqualSlices(sgtg2.TermCell, want.cells, row.?.cells);
                    try std.testing.expectEqual(want.wrapped, row.?.wrapped);
                    if (full_once) reach.set(.pop_after_full, true);
                }
            },
            else => {
                if (sb.count > 0) reach.set(.clear_nonempty, true);
                sb.clear();
                gone = model.items.len;
            },
        }
        const held = model.items[gone..];
        try std.testing.expectEqual(held.len, sb.count);
        if (held.len == scrollback.LINES) {
            full_once = true;
            reach.set(.ring_full, true);
        }
        if (held.len > 0) {
            const i = rnd.uintLessThan(usize, held.len);
            const row = sb.read(i, &got);
            try std.testing.expectEqualSlices(sgtg2.TermCell, held[i].cells, row.cells);
            try std.testing.expectEqual(held[i].wrapped, sb.isWrapped(i));
        }
    }
    for (model.items[gone..], 0..) |want, i| {
        const row = sb.read(i, &got);
        try std.testing.expectEqualSlices(sgtg2.TermCell, want.cells, row.cells);
        try std.testing.expectEqual(want.wrapped, row.wrapped);
    }
}

test "scrollback rows read back as they were pushed" {
    try runSwarm(SbReach, 60, .{std.testing.allocator}, scrollbackCase);
}

/// Counts live bytes as the daemon's smp_allocator spends them: it rounds each allocation up
/// to a power of two.
const LiveBytes = struct {
    child: std.mem.Allocator,
    live: usize = 0,

    fn size(len: usize) usize {
        return std.math.ceilPowerOfTwoAssert(usize, @max(len, 8));
    }
    fn allocator(self: *LiveBytes) std.mem.Allocator {
        return .{ .ptr = self, .vtable = &.{ .alloc = alloc, .resize = resize, .remap = remap, .free = free } };
    }
    fn alloc(ctx: *anyopaque, len: usize, al: std.mem.Alignment, ra: usize) ?[*]u8 {
        const self: *LiveBytes = @ptrCast(@alignCast(ctx));
        const p = self.child.rawAlloc(len, al, ra) orelse return null;
        self.live += size(len);
        return p;
    }
    fn resize(_: *anyopaque, _: []u8, _: std.mem.Alignment, _: usize, _: usize) bool {
        return false;
    }
    fn remap(_: *anyopaque, _: []u8, _: std.mem.Alignment, _: usize, _: usize) ?[*]u8 {
        return null;
    }
    fn free(ctx: *anyopaque, mem: []u8, al: std.mem.Alignment, ra: usize) void {
        const self: *LiveBytes = @ptrCast(@alignCast(ctx));
        self.child.rawFree(mem, al, ra);
        self.live -= size(mem.len);
    }
};

const LineKind = enum { log, code, listing, box, cjk, blank };

/// One line of what a shell, compiler or agent prints, styled the way they style it and
/// ending in a reset, no wider than `cols`.
fn termLine(rnd: std.Random, kind: LineKind, cols: usize, out: *std.ArrayListUnmanaged(u8), gpa: std.mem.Allocator) !void {
    const words = [_][]const u8{ "src/main.zig", "error:", "expected", "const", "return", "the", "of", "0x7f3a", "->", "build", "(ok)", "scrollback" };
    var tmp: [64]u8 = undefined;
    var left = cols - 1;
    switch (kind) {
        .blank => {},
        .box => {
            try out.appendSlice(gpa, "\x1b[38;2;137;180;250m│\x1b[0m ");
            for (0..left / 2) |_| try out.append(gpa, 'a' + rnd.uintLessThan(u8, 26));
            for (0..left - left / 2 -| 4) |_| try out.append(gpa, ' ');
            try out.appendSlice(gpa, "\x1b[38;2;137;180;250m│");
        },
        .cjk => for (0..rnd.uintAtMost(usize, left / 2)) |_| {
            const cp = rnd.intRangeAtMost(u21, 0x4E00, 0x9FA5);
            const n = std.unicode.utf8Encode(cp, &tmp) catch unreachable;
            try out.appendSlice(gpa, tmp[0..n]);
        },
        .log, .code, .listing => {
            const style_of_8: u8 = switch (kind) {
                .log => 1,
                .listing => 2,
                else => 5,
            };
            const n_words = rnd.intRangeAtMost(usize, 1, 16);
            for (0..n_words) |_| {
                const w = words[rnd.uintLessThan(usize, words.len)];
                if (w.len + 1 > left) break;
                left -= w.len + 1;
                const styled = rnd.uintLessThan(u8, 8) < style_of_8;
                if (styled) try out.appendSlice(gpa, if (rnd.boolean())
                    try std.fmt.bufPrint(&tmp, "\x1b[38;2;{d};{d};{d}m", .{ rnd.int(u8), rnd.int(u8), rnd.int(u8) })
                else
                    try std.fmt.bufPrint(&tmp, "\x1b[1;{d}m", .{rnd.intRangeAtMost(u8, 31, 37)}));
                try out.appendSlice(gpa, w);
                if (styled) try out.appendSlice(gpa, "\x1b[0m");
                try out.append(gpa, ' ');
            }
        },
    }
    try out.appendSlice(gpa, "\x1b[0m\r\n");
}

// The promise: eight tabs with full histories of ordinary output fit in 16 MiB, where a
// flat cell array took 128 MiB, and closing them gives all of it back.
// Swarm: each pane draws its width, up to the widest, and its mix of line kinds.
const BudgetReach = enum { wide_pane, narrow_pane, eight_full };

fn scrollbackBudgetCase(rnd: std.Random, reach: *std.EnumArray(BudgetReach, bool)) !void {
    const gpa = std.testing.allocator;
    var counter: LiveBytes = .{ .child = gpa };
    var panes: [8]vt_pane.Pane = @splat(.{});
    defer for (&panes) |*p| {
        if (p.used) p.deinit(counter.allocator());
    };
    for (&panes, 1..) |*p, id| try p.initPtyVt(counter.allocator(), @intCast(id), rnd.intRangeAtMost(u16, 80, 256), 40);
    const before = counter.live;
    var text: std.ArrayListUnmanaged(u8) = .empty;
    defer text.deinit(gpa);
    var full: usize = 0;
    for (&panes) |*p| {
        p.enableScrollback(counter.allocator());
        reach.set(if (p.cols > 200) .wide_pane else .narrow_pane, true);
        var weights: [std.enums.values(LineKind).len]u32 = undefined;
        for (&weights) |*w| w.* = rnd.intRangeAtMost(u32, 1, 10);
        for (0..scrollback.LINES + 40) |_| {
            text.clearRetainingCapacity();
            try termLine(rnd, @enumFromInt(rnd.weightedIndex(u32, &weights)), p.cols, &text, gpa);
            p.feedVt(text.items, 0);
        }
        if (p.sbCount() == scrollback.LINES) full += 1;
    }
    if (full == panes.len) reach.set(.eight_full, true);
    const used = counter.live - before;
    if (used > 16 << 20) {
        std.debug.print("8 panes of scrollback hold {d} KiB\n", .{used >> 10});
        return error.OverBudget;
    }
    for (&panes) |*p| p.deinit(counter.allocator());
    try std.testing.expectEqual(@as(usize, 0), counter.live);
}

test "eight full scrollbacks fit their memory budget" {
    try runSwarm(BudgetReach, 4, .{}, scrollbackBudgetCase);
}

// The promise: a line scrolled off the screen looks and copies the same when scrolled back
// to. Oracle: a pane tall enough that nothing scrolls, fed the same bytes; its published
// frame has the same cells on the rows that show the same lines.
const ViewReach = enum { all_history, part_history, copied };

fn scrolledViewCase(gpa: std.mem.Allocator, rnd: std.Random, reach: *std.EnumArray(ViewReach, bool)) !void {
    const cols = rnd.intRangeAtMost(u16, 40, 256);
    const tall_rows: u16 = @intCast(@min(sgtg2.MAX_ROWS, sgtg2.MAX_CELLS / cols));
    const rows = rnd.intRangeAtMost(u16, 2, tall_rows / 2);
    var tall: vt_pane.Pane = .{};
    try tall.initPtyVt(gpa, 1, cols, tall_rows);
    defer tall.deinit(gpa);
    var pane: vt_pane.Pane = .{};
    try pane.initPtyVt(gpa, 2, cols, rows);
    defer pane.deinit(gpa);
    pane.enableScrollback(gpa);
    const lines = rnd.intRangeAtMost(usize, rows, tall_rows - 1);
    var text: std.ArrayListUnmanaged(u8) = .empty;
    defer text.deinit(gpa);
    for (0..lines) |_| try termLine(rnd, rnd.enumValue(LineKind), cols, &text, gpa);
    tall.feedVt(text.items, 0);
    pane.feedVt(text.items, 0);

    const history = pane.sbCount();
    try std.testing.expectEqual(lines + 1 - rows, history);
    const offset = rnd.intRangeAtMost(usize, 1, history);
    pane.scrollBy(@intCast(offset));
    reach.set(if (offset >= rows) .all_history else .part_history, true);
    const top = history - offset;
    const want = publishedCells(&tall);
    const got = publishedCells(&pane);
    // Rows the tall pane shares with the view, all of it but the cursor's own.
    for (0..rows) |r| {
        try std.testing.expectEqualSlices(sgtg2.TermCell, want[(top + r) * cols ..][0..cols], got[r * cols ..][0..cols]);
    }

    const pick = rnd.uintLessThan(u16, rows);
    var want_buf: [2048]u8 = undefined;
    var got_buf: [2048]u8 = undefined;
    const want_line = want_buf[0..selectLine(&tall, @intCast(top + pick), &want_buf)];
    const got_line = got_buf[0..selectLine(&pane, pick, &got_buf)];
    try std.testing.expectEqualStrings(want_line, got_line);
    if (got_line.len > 0 and pick < offset) reach.set(.copied, true);
}

fn publishedCells(p: *vt_pane.Pane) []const sgtg2.TermCell {
    p.full_dirty = true;
    _ = p.publishIfDue(0);
    const slab = p.slab_rw.?;
    const slot = @atomicLoad(u32, &slab.hdr.published_slot, .acquire) % sgtg2.SLOTS;
    return &slab.slots[slot].cells;
}

/// Triple-clicks view row `row` and returns the length of the text it copies.
fn selectLine(p: *vt_pane.Pane, row: u16, out: []u8) usize {
    const y = @as(i32, p.pad_y) + @as(i32, row) * p.cell_h + 1;
    p.selectionBegin(0, @divTrunc(y * 256 * 120, p.scale_120) + 256, 3);
    p.selectionRelease();
    return p.extractSelection(out);
}

test "lines scrolled back to look and copy as they did on screen" {
    try runSwarm(ViewReach, 60, .{std.testing.allocator}, scrolledViewCase);
}

// A window is configured several times on the way to its real size: after a kaj reload
// segel maps each one two rows taller than its tab, then shortens it, and a pair pane
// opening takes rows from its owner. The promise: no resize loses, repeats or reorders
// what a pane printed, new output lands after the old, and a scrolled view stays as far
// from the bottom as it was (or as near as the shorter history allows).
// Oracle: the printed characters, in order. Rows wrap and blank differently at each
// size, so spaces and newlines are dropped from both sides.
// Swarm: each case draws which steps run and how often, sizes from the boundary menu
// (1, 2, one or two off the current size, MAX_ROWS) or the whole range, and its length.
// Replay a failure with KAJ_PROP_SEED=<seed>.
const ResizeReach = enum { shrink_full_screen, grow_full_screen, grow_part_screen, reflow, on_alt_screen, while_scrolled, scrolled_past_history, print_after_shrink };
const ResizeStep = enum { print, height, width, both, same, alt, scroll };

fn resizeDim(rnd: std.Random, now: u16, max: u16) u16 {
    return switch (rnd.uintLessThan(u8, 8)) {
        0 => 1,
        1 => 2,
        2 => now -| 1,
        3 => now -| 2,
        4 => now + 1,
        5 => now + 2,
        6 => max,
        else => rnd.intRangeAtMost(u16, 1, max),
    };
}

fn resizeCase(gpa: std.mem.Allocator, rnd: std.Random, reach: *std.EnumArray(ResizeReach, bool)) !void {
    var pane: vt_pane.Pane = .{};
    try pane.initPtyVt(gpa, 1, rnd.intRangeAtMost(u16, 1, 256), rnd.intRangeAtMost(u16, 1, 60));
    defer pane.deinit(gpa);
    pane.enableScrollback(gpa);

    var printed: std.ArrayListUnmanaged(u8) = .empty;
    defer printed.deinit(gpa);
    var weights: [std.enums.values(ResizeStep).len]u32 = undefined;
    for (&weights) |*w| w.* = if (rnd.boolean()) rnd.intRangeAtMost(u32, 1, 10) else 0;
    weights[@intFromEnum(ResizeStep.print)] +|= 1;

    const steps: usize = switch (rnd.uintLessThan(u8, 3)) {
        0 => rnd.intRangeAtMost(usize, 1, 6),
        1 => rnd.intRangeAtMost(usize, 7, 30),
        else => rnd.intRangeAtMost(usize, 31, 80),
    };
    var shrunk = false;
    for (0..steps) |_| {
        const offset = pane.scroll_offset;
        const was_cols = pane.cols;
        const was_rows = pane.rows;
        const full = pane.cur.cy + 1 == pane.rows;
        const step: ResizeStep = @enumFromInt(rnd.weightedIndex(u32, &weights));
        switch (step) {
            .print => {
                if (shrunk) reach.set(.print_after_shrink, true);
                // A 1-column grid spends a row per character: keep the case under the
                // 4096-row history, which drops its oldest rows by design.
                const lines = rnd.uintLessThan(usize, 70);
                for (0..lines) |_| {
                    if (printed.items.len > 3000) break;
                    const w = rnd.uintLessThan(usize, if (rnd.uintLessThan(u8, 8) == 0) 300 else 12);
                    const at = printed.items.len;
                    for (0..w) |k| try printed.append(gpa, 'a' + @as(u8, @intCast((at * 7 + k) % 26)));
                    pane.feedVt(printed.items[at..], 0);
                    // The last line is sometimes left open, as a prompt is.
                    if (rnd.uintLessThan(u8, 10) != 0) pane.feedVt("\r\n", 0);
                }
            },
            .scroll => pane.scrollBy(rnd.intRangeAtMost(i32, -100, 100)),
            .height, .width, .both, .same, .alt => {
                if (step == .alt) {
                    reach.set(.on_alt_screen, true);
                    pane.feedVt("\x1b[?1049h\x1b[2J\x1b[HALT", 0);
                }
                const rows = if (step == .width or step == .same) pane.rows else resizeDim(rnd, pane.rows, sgtg2.MAX_ROWS);
                const cols = if (step == .height or step == .same) pane.cols else resizeDim(rnd, pane.cols, 256);
                const old_rows = pane.rows;
                const old_cols = pane.cols;
                const old_cx = if (pane.cur.alt_screen) pane.saved_main_cur.cx else pane.cur.cx;
                const old_cy = if (pane.cur.alt_screen) pane.saved_main_cur.cy else pane.cur.cy;
                var old_cur_row: [256]sgtg2.TermCell = undefined;
                if (cols == old_cols) {
                    @memcpy(old_cur_row[0..old_cols], pane.cells[@as(usize, old_cy) * old_cols ..][0..old_cols]);
                }
                if (cols != pane.cols) {
                    reach.set(.reflow, true);
                } else if (rows != 0 and rows < old_rows and full) {
                    reach.set(.shrink_full_screen, true);
                } else if (rows > old_rows) {
                    reach.set(if (full and pane.sbCount() > 0) .grow_full_screen else .grow_part_screen, true);
                }
                try pane.resizeGrid(gpa, cols, rows);
                if (cols == old_cols) {
                    const new_cx = if (pane.cur.alt_screen) pane.saved_main_cur.cx else pane.cur.cx;
                    const new_cy = if (pane.cur.alt_screen) pane.saved_main_cur.cy else pane.cur.cy;
                    try std.testing.expectEqual(old_cx, new_cx);
                    try std.testing.expect(new_cy < pane.rows);
                    try std.testing.expectEqualSlices(sgtg2.TermCell, old_cur_row[0..old_cols], pane.cells[@as(usize, new_cy) * old_cols ..][0..old_cols]);
                }
                shrunk = pane.rows < old_rows;
                if (offset > 0) reach.set(if (offset > pane.sbCount()) .scrolled_past_history else .while_scrolled, true);
                try std.testing.expectEqual(@min(offset, pane.sbCount()), pane.scroll_offset);
                if (step == .alt) pane.feedVt("\x1b[?1049l", 0);
            },
        }
        try std.testing.expect(pane.sbCount() < vt_pane.SCROLLBACK_LINES);
        const text = try pane.scrollbackText(gpa);
        defer gpa.free(text);
        var n: usize = 0;
        for (text) |c| if (c != ' ' and c != '\n') {
            text[n] = c;
            n += 1;
        };
        if (std.mem.indexOfDiff(u8, printed.items, text[0..n])) |at| {
            const lo = at -| 10;
            std.debug.print("text changed at character {d} by step {s}, on a {d}x{d} grid now {d}x{d}: printed {d} characters ..{s}, kept {d} ..{s}\n", .{
                at,                @tagName(step), was_cols, was_rows,             pane.cols, pane.rows,
                printed.items.len, printed.items[lo..@min(at + 20, printed.items.len)], n,         text[@min(lo, n)..@min(at + 20, n)],
            });
            return error.TextChanged;
        }
    }
}

test "no resize loses or reorders a pane's text, or moves a scrolled view" {
    try runSwarm(ResizeReach, 300, .{std.testing.allocator}, resizeCase);
}

const ResizeCursorReach = enum {
    cursor_above_content_height_shrink,
    cursor_above_content_width_shrink,
    no_scrollback_shrink,
    grow_consistency_partial_screen,
    scroll_down_one_row,
};

fn trimRowText(pane: *const vt_pane.Pane, row: usize, out: []u8) []const u8 {
    const cols: usize = pane.cols;
    var n: usize = 0;
    for (0..cols) |c| {
        const cp = pane.cells[row * cols + c].cp;
        if (n < out.len) {
            out[n] = if (cp >= 0x20 and cp < 0x7f) @intCast(cp) else ' ';
            n += 1;
        }
    }
    while (n > 0 and out[n - 1] == ' ') n -= 1;
    return out[0..n];
}

fn resizeCursorCase(gpa: std.mem.Allocator, rnd: std.Random, reach: *std.EnumArray(ResizeCursorReach, bool)) !void {
    const cols: u16 = rnd.intRangeAtMost(u16, 16, 80);
    const rows: u16 = rnd.intRangeAtMost(u16, 5, 24);
    const with_sb = rnd.boolean();

    var pane: vt_pane.Pane = .{};
    try pane.initPtyVt(gpa, 1, cols, rows);
    defer pane.deinit(gpa);
    if (with_sb) pane.enableScrollback(gpa);

    // Populate scrollback (if enabled) plus a screen of distinct tagged rows.
    const sb_lines: usize = if (with_sb) rnd.intRangeAtMost(usize, 0, 12) else 0;
    const screen_lines: usize = rnd.intRangeAtMost(usize, 3, rows);
    var line_buf: [32]u8 = undefined;
    for (0..sb_lines + screen_lines) |i| {
        const s = std.fmt.bufPrint(&line_buf, "L{d:0>3}-tag", .{i}) catch unreachable;
        pane.feedVt(s, 0);
        if (i + 1 < sb_lines + screen_lines) pane.feedVt("\r\n", 0);
    }

    // Move cursor strictly above at least one non-blank lower row.
    const used_before = @min(screen_lines, @as(usize, rows));
    const target_cy: u16 = @intCast(rnd.uintLessThan(usize, used_before - 1));
    const target_cx: u16 = rnd.uintLessThan(u16, cols);
    var cup_buf: [32]u8 = undefined;
    pane.feedVt(std.fmt.bufPrint(&cup_buf, "\x1b[{d};{d}H", .{ target_cy + 1, target_cx + 1 }) catch unreachable, 0);
    try std.testing.expectEqual(target_cy, pane.cur.cy);
    try std.testing.expectEqual(target_cx, pane.cur.cx);

    var old_cells: [256]sgtg2.TermCell = undefined;
    @memcpy(old_cells[0..cols], pane.cells[@as(usize, target_cy) * cols ..][0..cols]);
    var old_txt_buf: [256]u8 = undefined;
    const old_txt = trimRowText(&pane, target_cy, &old_txt_buf);
    const sb_before = pane.sbCount();

    const new_rows: u16 = rnd.intRangeAtMost(u16, 1, rows - 1);
    const change_width = rnd.boolean();
    const new_cols: u16 = if (change_width) cols + 1 else cols;

    try pane.resizeGrid(gpa, new_cols, new_rows);

    try std.testing.expect(pane.cur.cy < pane.rows);
    try std.testing.expectEqual(target_cx, pane.cur.cx);
    var new_txt_buf: [256]u8 = undefined;
    const new_txt = trimRowText(&pane, pane.cur.cy, &new_txt_buf);
    try std.testing.expectEqualStrings(old_txt, new_txt);

    if (!change_width) {
        try std.testing.expectEqualSlices(sgtg2.TermCell, old_cells[0..cols], pane.cells[@as(usize, pane.cur.cy) * cols ..][0..cols]);
        if (with_sb) {
            try std.testing.expect(pane.sbCount() <= sb_before + target_cy);
            if (used_before -| new_rows > target_cy) reach.set(.cursor_above_content_height_shrink, true);
        } else {
            try std.testing.expectEqual(@as(usize, 0), pane.sbCount());
            reach.set(.no_scrollback_shrink, true);
        }
    } else {
        if (used_before -| new_rows > target_cy) reach.set(.cursor_above_content_width_shrink, true);
    }

    // Height-only grow vs width+height grow consistency on partial screens with scrollback.
    if (with_sb and sb_lines > 0 and rnd.uintLessThan(u8, 4) == 0) {
        var p_h: vt_pane.Pane = .{};
        var p_wh: vt_pane.Pane = .{};
        try p_h.initPtyVt(gpa, 2, cols, rows);
        defer p_h.deinit(gpa);
        try p_wh.initPtyVt(gpa, 3, cols, rows);
        defer p_wh.deinit(gpa);
        p_h.enableScrollback(gpa);
        p_wh.enableScrollback(gpa);
        for (0..rows + sb_lines) |i| {
            const s = std.fmt.bufPrint(&line_buf, "H{d:0>3}\r\n", .{i}) catch unreachable;
            p_h.feedVt(s, 0);
            p_wh.feedVt(s, 0);
        }
        // Clear screen and print a partial screen (< rows) while scrollback stays non-empty.
        p_h.feedVt("\x1b[2J\x1b[Htop\r\nmid", 0);
        p_wh.feedVt("\x1b[2J\x1b[Htop\r\nmid", 0);
        const grow_rows: u16 = rows + rnd.intRangeAtMost(u16, 1, 10);
        try p_h.resizeGrid(gpa, cols, grow_rows);
        try p_wh.resizeGrid(gpa, cols + 1, grow_rows);
        try std.testing.expectEqual(p_h.sbCount(), p_wh.sbCount());
        try std.testing.expectEqual(p_h.cur.cy, p_wh.cur.cy);
        try std.testing.expectEqual(p_h.cur.cx, p_wh.cur.cx);
        var buf_h: [4096]u8 = undefined;
        var buf_wh: [4096]u8 = undefined;
        const nh = p_h.readPlainText(0, &buf_h);
        const nwh = p_wh.readPlainText(0, &buf_wh);
        try std.testing.expectEqualStrings(buf_h[0..nh], buf_wh[0..nwh]);
        reach.set(.grow_consistency_partial_screen, true);
    }

    // 1-row scrollRegionDown: CSI T / ESC M on a 1-row pane, and CSI L (IL) at scroll_bottom.
    if (!reach.get(.scroll_down_one_row)) {
        var one: vt_pane.Pane = .{};
        try one.initPtyVt(gpa, 4, 10, 1);
        defer one.deinit(gpa);
        var one_buf: [32]u8 = undefined;
        one.feedVt("hello\x1b[T", 0);
        try std.testing.expectEqualStrings("", trimRowText(&one, 0, &one_buf));
        one.feedVt("\rworld\x1bM", 0);
        try std.testing.expectEqualStrings("", trimRowText(&one, 0, &one_buf));

        var reg: vt_pane.Pane = .{};
        try reg.initPtyVt(gpa, 5, 10, 4);
        defer reg.deinit(gpa);
        // Set scroll region rows 1..3 (1-based: 1;3), put cursor on scroll_bottom (row 3), CSI L inserts 1 line on that 1-row slice.
        reg.feedVt("r0\r\nr1\r\nr2\r\nr3\x1b[1;3r\x1b[3;1H\x1b[L", 0);
        try std.testing.expectEqualStrings("r0", trimRowText(&reg, 0, &one_buf));
        try std.testing.expectEqualStrings("r1", trimRowText(&reg, 1, &one_buf));
        try std.testing.expectEqualStrings("", trimRowText(&reg, 2, &one_buf));
        try std.testing.expectEqualStrings("r3", trimRowText(&reg, 3, &one_buf));
        reach.set(.scroll_down_one_row, true);
    }
}

test "resize cursor safety above content, height/width pull consistency, and 1-row scrollRegionDown" {
    try runSwarm(ResizeCursorReach, 200, .{std.testing.allocator}, resizeCursorCase);
}

// Kaj's session lifecycle across segel restarts, seat changes, pair focus and failed
// exec-reloads (T711; lifecycle_core.malm proves the transitions, this drives the
// Daemon that runs them). The promise: kaj (1) sends segel no reconcile without a
// live compositor connection, and one for every reconcile with it; (2) holds a
// wl_keyboard and wl_pointer exactly while the seat offers them, asking for a fresh
// one each time a capability comes back; (3) a raise focuses the tab's pair when
// that pane had the keyboard last and is still open, else the tab's own pane; and
// (4) a reload whose exec fails keeps every pane, focus record and the generation,
// and comes back to the desktop it left with a window for every pane.
// Oracle: LcModel, written from that promise. The compositor and segel are socket
// ends this test holds (the Desktop seam), so it never touches the live session.
// Swarm: per-case op weights (some off), runs of 1 to 300 steps, caps drawn over
// every seat combination, the compositor up or down at each reconnect and reload.
// Replay a failure with KAJ_PROP_SEED=<seed>.
var lc_up: bool = false;
var lc_peer: i32 = -1;
var lc_segel_path: [108]u8 = @splat(0);
var lc_segel_len: usize = 0;

fn lcConnect() ?wayland.WaylandClient {
    const linux = std.os.linux;
    if (!lc_up) return null;
    var sv: [2]i32 = undefined;
    if (linux.socketpair(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.NONBLOCK, 0, &sv) != 0) return null;
    if (lc_peer >= 0) _ = linux.close(lc_peer);
    lc_peer = sv[1];
    return .{ .fd = sv[0], .seat_id = 7, .seat_ver = 8, .next_id = 20, .compositor_id = 2, .xdg_wm_base_id = 3 };
}

fn lcOpenSegel() segel_ipc.SegelIpc {
    var ipc: segel_ipc.SegelIpc = .{};
    @memcpy(ipc.ctl_path[0..lc_segel_len], lc_segel_path[0..lc_segel_len]);
    ipc.ctl_path_len = lc_segel_len;
    ipc.reply_wait_ms = 0;
    return ipc;
}

/// segel's ctl socket, read after kaj has sent and closed: the kernel holds the whole
/// request in the listener's backlog, so nothing here depends on scheduling.
const LcSegel = struct {
    lfd: i32,
    last: [16384]u8 = undefined,

    /// What the last reconcile sent, or empty when it sent nothing.
    fn take(self: *LcSegel) []const u8 {
        return testAcceptRead(self.lfd, &self.last);
    }
};

/// Reads every request kaj sent the compositor; counts wl_seat.get_keyboard and
/// get_pointer on seat 7.
fn lcDrain(fd: i32, get_kb: *usize, get_ptr: *usize) void {
    var buf: [65536]u8 align(4) = undefined;
    var len: usize = 0;
    while (true) {
        const rc = std.os.linux.recvfrom(fd, buf[len..].ptr, buf.len - len, std.os.linux.MSG.DONTWAIT, null, null);
        const s: isize = @bitCast(rc);
        if (s > 0) len += @intCast(s);
        var off: usize = 0;
        while (off + 8 <= len) {
            const o = std.mem.readInt(u32, buf[off..][0..4], .little);
            const w1 = std.mem.readInt(u32, buf[off + 4 ..][0..4], .little);
            const size: usize = w1 >> 16;
            if (size < 8 or off + size > len) break;
            if (o == 7 and (w1 & 0xFFFF) == 1) get_kb.* += 1;
            if (o == 7 and (w1 & 0xFFFF) == 0) get_ptr.* += 1;
            off += size;
        }
        std.mem.copyForwards(u8, buf[0 .. len - off], buf[off..len]);
        len -= off;
        if (s <= 0) return;
    }
}

const LcModel = struct {
    live: bool = false,
    kb: bool = false,
    ptr: bool = false,
    conns: usize = 0,
    generation: u32 = 0,
    owners: [12]u32 = @splat(0),
    last: [12]u32 = @splat(0), // the pane that had the keyboard last: the owner or its pair
    n: usize = 0,

    fn slot(m: *const LcModel, owner: u32) ?usize {
        for (0..m.n) |i| if (m.owners[i] == owner) return i;
        return null;
    }
};

const LcReach = enum {
    pair_raise_after_reconnect,
    reconcile_refused_offline,
    keyboard_regained,
    pointer_regained,
    fallback_back_live,
    fallback_pair_focus_kept,
    fallback_offline,
    reconnect_after_fallback_offline,
};

const LcPane = struct { id: u32, owner: u32, last: u32 };

fn lcNewPane(d: *kaj_main.Daemon, owner: u32) ?u32 {
    const p = testFreePane(d) orelse return null;
    const id = d.next_pane_id;
    d.next_pane_id += 1;
    p.* = .{ .used = true, .id = id, .pair_owner_id = owner };
    if (d.waylandLive()) p.wl_surface_id = d.wl.?.createWindow(id, "t", .grouped) orelse 0;
    return id;
}

fn lcDropPane(d: *kaj_main.Daemon, id: u32) void {
    if (d.wl) |*wl| wl.destroyWindow(id);
    d.findPane(id).?.* = .{};
}

fn lcSnapshot(d: *kaj_main.Daemon, out: *[limits.panes_max]LcPane) usize {
    var n: usize = 0;
    for (&d.panes) |*p| if (p.used) {
        out[n] = .{ .id = p.id, .owner = p.pair_owner_id, .last = p.pair_last };
        n += 1;
    };
    return n;
}

fn lcCase(d: *kaj_main.Daemon, seg: *LcSegel, r: std.Random, reach: *std.EnumArray(LcReach, bool)) !void {
    const linux = std.os.linux;
    d.* = .{ .gpa = std.testing.allocator, .desktop = .{ .connect_wl = lcConnect, .open_segel = lcOpenSegel } };
    d.life = lifecycle.session_new(true, r.int(u32));
    const target = "/nonexistent/kaj-T711-reload-target";
    @memcpy(d.reload_target[0..target.len], target);
    d.reload_target_len = target.len;
    var m: LcModel = .{ .generation = d.life.generation };
    var t_ms: i64 = 1000;
    var get_kb: usize = 0;
    var get_ptr: usize = 0;
    var fell_offline = false;
    lc_up = r.boolean();

    var w: [12]u32 = undefined;
    for (&w) |*x| x.* = if (r.uintLessThan(u32, 4) == 0) 0 else r.intRangeAtMost(u32, 1, 10);
    w[4] = @max(w[4], 1);
    const steps = switch (r.uintLessThan(u32, 3)) {
        0 => r.intRangeAtMost(usize, 1, 8),
        1 => r.intRangeAtMost(usize, 9, 60),
        else => r.intRangeAtMost(usize, 61, 300),
    };
    // One tab to start, as a daemon always has.
    const first = lcNewPane(d, 0).?;
    _ = tabs.strip_open(&d.strip, first, 0);
    m.owners[0] = first;
    m.last[0] = first;
    m.n = 1;

    for (0..steps) |_| {
        var total: u32 = 0;
        for (w) |x| total += x;
        var pick = r.uintLessThan(u32, total);
        var op: usize = 0;
        while (pick >= w[op]) : (op += 1) pick -= w[op];
        switch (op) {
            0 => if (m.n < m.owners.len) { // a new tab
                const id = lcNewPane(d, 0) orelse continue;
                _ = tabs.strip_open(&d.strip, id, 0);
                m.owners[m.n] = id;
                m.last[m.n] = id;
                m.n += 1;
            },
            1 => { // a pair opens under a tab, replacing its old one
                const i = r.uintLessThan(usize, m.n);
                const old = testPairOf(d, m.owners[i]);
                if (old != 0) lcDropPane(d, old);
                _ = lcNewPane(d, m.owners[i]) orelse continue;
            },
            2 => { // a pair closes
                const i = r.uintLessThan(usize, m.n);
                const old = testPairOf(d, m.owners[i]);
                if (old != 0) lcDropPane(d, old);
            },
            3 => if (m.n > 1) { // a tab closes with its pair
                const i = r.uintLessThan(usize, m.n);
                const owner = m.owners[i];
                const pair = testPairOf(d, owner);
                if (pair != 0) lcDropPane(d, pair);
                lcDropPane(d, owner);
                const idx = for (0..d.strip.count) |k| {
                    if (d.strip.pane_ids[k] == owner) break k;
                } else unreachable;
                _ = tabs.strip_close(&d.strip, idx, true);
                m.owners[i] = m.owners[m.n - 1];
                m.last[i] = m.last[m.n - 1];
                m.n -= 1;
            },
            4 => { // keyboard focus moves to a tab's pane or its pair
                const i = r.uintLessThan(usize, m.n);
                const pair = testPairOf(d, m.owners[i]);
                const id = if (pair != 0 and r.boolean()) pair else m.owners[i];
                d.noteFocus(id, true);
                m.last[i] = id;
            },
            5 => { // a tab is raised: segel is told which pane gets the keyboard
                d.strip.active = r.uintLessThan(usize, d.strip.count);
                const owner = d.strip.pane_ids[d.strip.active];
                const pair = testPairOf(d, owner);
                const want: u32 = if (pair != 0 and m.last[m.slot(owner).?] == pair) pair else 0;
                d.reconcileNow(true);
                const msg = seg.take();
                const sent = msg.len > 0;
                try std.testing.expectEqual(m.live, sent);
                if (!sent) reach.set(.reconcile_refused_offline, true);
                if (sent) {
                    var fov_buf: [64]u8 = undefined;
                    const fov = try std.fmt.bufPrint(&fov_buf, "fov (by-tag \"kaj-pane-{d}\")", .{want});
                    if (want != 0) {
                        try std.testing.expect(std.mem.indexOf(u8, msg, fov) != null);
                        if (m.conns > 1) reach.set(.pair_raise_after_reconnect, true);
                    } else try std.testing.expect(std.mem.indexOf(u8, msg, "fov ") == null);
                }
            },
            6 => { // a passive reconcile (a title changed)
                d.reconcileNow(false);
                try std.testing.expectEqual(m.live, seg.take().len > 0);
                if (!m.live) reach.set(.reconcile_refused_offline, true);
            },
            7 => if (m.live) { // segel goes away (restart, crash)
                _ = linux.close(lc_peer);
                lc_peer = -1;
                d.wl.?.dispatch();
                d.noticeDesktopLoss();
                m.live = false;
                m.kb = false;
                m.ptr = false;
                lc_up = r.boolean();
            },
            8 => { // the once-a-second reconnect, to a compositor that may be up
                if (r.uintLessThan(u32, 3) != 0) lc_up = true;
                t_ms += 1000;
                d.reconnectDesktop(t_ms);
                if (!m.live and lc_up) {
                    m.live = true;
                    m.kb = false;
                    m.ptr = false;
                    m.conns += 1;
                    if (fell_offline) reach.set(.reconnect_after_fallback_offline, true);
                    fell_offline = false;
                }
            },
            9 => if (m.live) { // the seat announces its capabilities (a VT switch drops them)
                const caps = r.uintLessThan(u32, 4);
                get_kb = 0;
                get_ptr = 0;
                lcDrain(lc_peer, &get_kb, &get_ptr);
                get_kb = 0;
                get_ptr = 0;
                wlTestEvent(lc_peer, 7, 0, &.{caps});
                d.wl.?.dispatch();
                lcDrain(lc_peer, &get_kb, &get_ptr);
                const want_kb = (caps & 2) != 0;
                const want_ptr = (caps & 1) != 0;
                try std.testing.expectEqual(@as(usize, if (want_kb and !m.kb) 1 else 0), get_kb);
                try std.testing.expectEqual(@as(usize, if (want_ptr and !m.ptr) 1 else 0), get_ptr);
                if (want_kb and !m.kb and m.conns > 0 and get_kb == 1) reach.set(.keyboard_regained, true);
                if (want_ptr and !m.ptr and get_ptr == 1) reach.set(.pointer_regained, true);
                m.kb = want_kb;
                m.ptr = want_ptr;
            },
            10 => { // a reload whose exec fails, to a compositor that may be down meanwhile
                var before: [limits.panes_max]LcPane = undefined;
                const nb = lcSnapshot(d, &before);
                const strip_before = d.strip;
                const was_live = m.live;
                if (r.uintLessThan(u32, 4) == 0) lc_up = false;
                d.life = lifecycle.reload_request(d.life);
                d.performExecReload();
                var after: [limits.panes_max]LcPane = undefined;
                const na = lcSnapshot(d, &after);
                try std.testing.expectEqualSlices(LcPane, before[0..nb], after[0..na]);
                try std.testing.expectEqual(strip_before.count, d.strip.count);
                try std.testing.expectEqualSlices(u32, strip_before.pane_ids[0..strip_before.count], d.strip.pane_ids[0..d.strip.count]);
                try std.testing.expectEqual(m.generation, d.life.generation);
                m.live = was_live and lc_up;
                m.kb = false;
                m.ptr = false;
                if (m.live) {
                    m.conns += 1;
                    reach.set(.fallback_back_live, true);
                    for (0..m.n) |i| {
                        const pair = testPairOf(d, m.owners[i]);
                        if (pair != 0 and m.last[i] == pair) reach.set(.fallback_pair_focus_kept, true);
                    }
                }
                if (was_live and !lc_up) {
                    reach.set(.fallback_offline, true);
                    fell_offline = true;
                }
            },
            else => { // the active tab changes without a raise
                d.strip.active = r.uintLessThan(usize, d.strip.count);
            },
        }
        // After every step: the connection, the seat objects and every window.
        try std.testing.expectEqual(m.live, d.waylandLive());
        if (m.live) {
            try std.testing.expectEqual(m.kb, d.wl.?.keyboard_id != 0);
            try std.testing.expectEqual(m.ptr, d.wl.?.pointer_id != 0);
            for (&d.panes) |*p| if (p.used) try std.testing.expect(p.wl_surface_id != 0);
        }
        // ...and what a raise of the active tab would focus.
        const owner = d.strip.pane_ids[d.strip.active];
        const pair = testPairOf(d, owner);
        const want: u32 = if (pair != 0 and m.last[m.slot(owner).?] == pair) pair else 0;
        try std.testing.expectEqual(want, d.raiseFocusPane());
        if (m.live and lc_peer >= 0) {
            var a: usize = 0;
            var b: usize = 0;
            lcDrain(lc_peer, &a, &b);
        }
    }
    if (d.wl) |*wl| wl.deinit();
    d.wl = null;
    if (lc_peer >= 0) _ = linux.close(lc_peer);
    lc_peer = -1;
}

test "lifecycle property: reconnects, seat regains, pair focus and failed reloads keep the session whole" {
    var tmp = TestDir.init();
    defer tmp.deinit();
    const path = try tmp.path(&lc_segel_path, "segel.sock");
    lc_segel_len = path.len;
    var seg: LcSegel = .{ .lfd = try testListen(path) };
    defer _ = std.os.linux.close(seg.lfd);
    const gpa = std.testing.allocator;
    const d = try gpa.create(kaj_main.Daemon);
    defer gpa.destroy(d);
    try runSwarm(LcReach, 300, .{ d, &seg }, lcCase);
}

fn testConnectUnix(path: []const u8) !i32 {
    const linux = std.os.linux;
    const fd_rc = linux.socket(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.NONBLOCK | linux.SOCK.CLOEXEC, 0);
    if (@as(isize, @bitCast(fd_rc)) < 0) return error.SocketFailed;
    const fd: i32 = @intCast(fd_rc);
    errdefer _ = linux.close(fd);
    var addr: linux.sockaddr.un = .{ .family = linux.AF.UNIX, .path = @splat(0) };
    @memcpy(addr.path[0..path.len], path);
    if (@as(isize, @bitCast(linux.connect(fd, @ptrCast(&addr), @sizeOf(linux.sockaddr.un)))) < 0) return error.ConnectFailed;
    return fd;
}

test "ctl socket: multi-chunk request framing, >32 KiB non-blocking POLL.OUT reply drain, and accept4 reload stop" {
    const linux = std.os.linux;
    const gpa = std.testing.allocator;
    var tmp = TestDir.init();
    defer tmp.deinit();
    var sock_buf: [108]u8 = @splat(0);
    const sock_path = try tmp.path(&sock_buf, "ctl.sock");
    const lfd = try testListen(sock_path);
    defer _ = linux.close(lfd);

    // Shrink socket send buffer on the listener so accepted sockets inherit small buffers
    // and a >32 KiB reply deterministically hits EAGAIN and exercises POLL.OUT draining.
    const small_buf: c_int = 4096;
    _ = linux.setsockopt(lfd, linux.SOL.SOCKET, linux.SO.SNDBUF, std.mem.asBytes(&small_buf), @sizeOf(c_int));

    const d = try gpa.create(kaj_main.Daemon);
    defer gpa.destroy(d);
    d.* = .{ .gpa = gpa, .listen_fd = lfd };
    defer for (&d.ctl_clients) |*c| {
        if (c.fd >= 0 or c.rx_buf.len > 0 or c.tx_buf.len > 0) c.close(gpa);
    };

    try d.panes[0].initPtyVt(gpa, 1, 80, 24);
    defer d.panes[0].deinit(gpa);
    d.panes[0].enableScrollback(gpa);
    _ = tabs.strip_open(&d.strip, 1, 0);

    // Populate >45 KiB of scrollback + screen text (950 lines x 50 bytes = ~47.5 KiB).
    var line_buf: [64]u8 = undefined;
    for (0..950) |i| {
        const line = std.fmt.bufPrint(&line_buf, "line-{d:0>4}-0123456789abcdefghijklmnopqrstuvwxyz!\r\n", .{i}) catch unreachable;
        d.panes[0].feedVt(line, 0);
    }
    var expected_buf: [65536]u8 = undefined;
    const expected_len = d.panes[0].readPlainText(1000, &expected_buf);
    try std.testing.expect(expected_len > 32 * 1024);
    const expected = expected_buf[0..expected_len];

    var reply_buf: [65536]u8 = undefined;

    // 1. Multi-chunk request framing: command arrives in 3 chunks before '\n'.
    const c1 = try testConnectUnix(sock_path);
    defer _ = linux.close(c1);
    _ = linux.write(c1, "sta", 3);
    d.acceptCtl(&reply_buf, 1000);
    try std.testing.expect(d.ctl_clients[0].fd >= 0);
    try std.testing.expectEqual(@as(usize, 3), d.ctl_clients[0].rx_len);
    try std.testing.expect(!d.ctl_clients[0].hasPendingTx());

    _ = linux.write(c1, "tu", 2);
    d.stepCtlClient(&d.ctl_clients[0], &reply_buf, 1010, linux.POLL.IN);
    try std.testing.expect(d.ctl_clients[0].fd >= 0);
    try std.testing.expectEqual(@as(usize, 5), d.ctl_clients[0].rx_len);

    _ = linux.write(c1, "s\n", 2);
    d.stepCtlClient(&d.ctl_clients[0], &reply_buf, 1020, linux.POLL.IN);
    var st_reply: [4096]u8 = undefined;
    var st_got: usize = 0;
    while (st_got < st_reply.len) {
        if (d.ctl_clients[0].fd >= 0 and d.ctl_clients[0].hasPendingTx()) {
            d.stepCtlClient(&d.ctl_clients[0], &reply_buf, 1025, linux.POLL.OUT);
        }
        const rc = linux.read(c1, st_reply[st_got..].ptr, st_reply.len - st_got);
        const s: isize = @bitCast(rc);
        if (s > 0) {
            st_got += @intCast(s);
            continue;
        }
        if (s == 0) break;
        if (linux.errno(rc) == .AGAIN and d.ctl_clients[0].fd < 0) break;
    }
    try std.testing.expectEqual(@as(i32, -1), d.ctl_clients[0].fd);
    try std.testing.expect(std.mem.indexOf(u8, st_reply[0..st_got], "\"ok\":true") != null);

    // 2. Large (>32 KiB) non-blocking reply draining over POLL.OUT without truncation.
    // Send command without '\n' first so we can shrink SO_SNDBUF directly on the accepted
    // server fd (Linux AF_UNIX accepted sockets default to sysctl wmem_default, not listener's).
    const c2 = try testConnectUnix(sock_path);
    defer _ = linux.close(c2);
    _ = linux.setsockopt(c2, linux.SOL.SOCKET, linux.SO.RCVBUF, std.mem.asBytes(&small_buf), @sizeOf(c_int));
    const req_head = "read 1 1000";
    _ = linux.write(c2, req_head.ptr, req_head.len);
    d.acceptCtl(&reply_buf, 2000);
    try std.testing.expect(d.ctl_clients[0].fd >= 0);
    _ = linux.setsockopt(d.ctl_clients[0].fd, linux.SOL.SOCKET, linux.SO.SNDBUF, std.mem.asBytes(&small_buf), @sizeOf(c_int));
    _ = linux.write(c2, "\n", 1);
    d.stepCtlClient(&d.ctl_clients[0], &reply_buf, 2005, linux.POLL.IN);
    // Must have buffered the unwritten tail and switched to POLL.OUT.
    try std.testing.expect(d.ctl_clients[0].fd >= 0);
    try std.testing.expect(d.ctl_clients[0].hasPendingTx());

    const got_buf = try gpa.alloc(u8, expected.len + 4096);
    defer gpa.free(got_buf);
    var got_len: usize = 0;
    var poll_out_steps: usize = 0;
    var guard: usize = 0;
    while (guard < 4096) : (guard += 1) {
        var chunk: [2048]u8 = undefined;
        const rrc = linux.read(c2, &chunk, chunk.len);
        const rs: isize = @bitCast(rrc);
        if (rs > 0) {
            const n: usize = @intCast(rs);
            @memcpy(got_buf[got_len .. got_len + n], chunk[0..n]);
            got_len += n;
        } else if (rs == 0) {
            break;
        }
        if (d.ctl_clients[0].fd >= 0 and d.ctl_clients[0].hasPendingTx()) {
            d.stepCtlClient(&d.ctl_clients[0], &reply_buf, 2010, linux.POLL.OUT);
            poll_out_steps += 1;
        }
    }
    try std.testing.expectEqual(@as(i32, -1), d.ctl_clients[0].fd);
    try std.testing.expect(poll_out_steps > 0);
    try std.testing.expectEqual(expected.len, got_len);
    try std.testing.expectEqualStrings(expected, got_buf[0..got_len]);

    // 3. acceptCtl drains multiple queued clients in one tick, stopping immediately on `reload`.
    const c3 = try testConnectUnix(sock_path);
    defer _ = linux.close(c3);
    const c4 = try testConnectUnix(sock_path);
    defer _ = linux.close(c4);
    const c5 = try testConnectUnix(sock_path);
    defer _ = linux.close(c5);
    _ = linux.write(c3, "status\n", 7);
    _ = linux.write(c4, "reload\n", 7);
    _ = linux.write(c5, "status\n", 7);
    d.acceptCtl(&reply_buf, 3000);
    try std.testing.expectEqual(lifecycle.Reload.requested, d.life.reload);
    // c3 and c4 were answered; c5 stayed in the listen backlog for the new build.
    var b3: [4096]u8 = undefined;
    var b4: [256]u8 = undefined;
    var b5: [256]u8 = undefined;
    try std.testing.expect(@as(isize, @bitCast(linux.read(c3, &b3, b3.len))) > 0);
    const n4: isize = @bitCast(linux.read(c4, &b4, b4.len));
    try std.testing.expect(n4 > 0);
    try std.testing.expect(std.mem.indexOf(u8, b4[0..@intCast(n4)], "\"reloading\":true") != null);
    const r5 = linux.read(c5, &b5, b5.len);
    try std.testing.expect(@as(isize, @bitCast(r5)) < 0 and linux.errno(r5) == .AGAIN);
}

test "reload focus: suppresses non-target ?1004 storms, keeps refocus_pane when unsent, uses :raise? false, and settles after retries exhaust" {
    const linux = std.os.linux;
    const gpa = std.testing.allocator;
    var tmp = TestDir.init();
    defer tmp.deinit();
    var seg_path_buf: [108]u8 = @splat(0);
    const seg_path = try tmp.path(&seg_path_buf, "segel.sock");
    const seg_lfd = try testListen(seg_path);
    defer _ = linux.close(seg_lfd);
    var rdir_buf: [256]u8 = undefined;
    const rdir = try tmp.path(&rdir_buf, "");

    const d = try gpa.create(kaj_main.Daemon);
    defer gpa.destroy(d);
    d.* = .{ .gpa = gpa };
    defer d.segel.deinit();
    @memcpy(d.rdir_buf[0..rdir.len], rdir);
    d.rdir_len = rdir.len;
    @memcpy(d.segel.ctl_path[0..seg_path.len], seg_path);
    d.segel.ctl_path_len = seg_path.len;

    // Two panes with ?1004 focus reporting enabled and pipes as their PTY masters so we can observe focus bytes.
    var p1_pipe: [2]i32 = undefined;
    var p2_pipe: [2]i32 = undefined;
    try std.testing.expectEqual(@as(usize, 0), linux.pipe2(&p1_pipe, .{ .NONBLOCK = true, .CLOEXEC = true }));
    defer {
        _ = linux.close(p1_pipe[0]);
        _ = linux.close(p1_pipe[1]);
    }
    try std.testing.expectEqual(@as(usize, 0), linux.pipe2(&p2_pipe, .{ .NONBLOCK = true, .CLOEXEC = true }));
    defer {
        _ = linux.close(p2_pipe[0]);
        _ = linux.close(p2_pipe[1]);
    }

    try d.panes[0].initPtyVt(gpa, 1, 80, 24);
    defer {
        d.panes[0].pty_master_fd = -1;
        d.panes[0].deinit(gpa);
    }
    d.panes[0].feedVt("\x1b[?1004h", 0);
    d.panes[0].pty_master_fd = p1_pipe[1];
    _ = tabs.strip_open(&d.strip, 1, 0);

    try d.panes[1].initPtyVt(gpa, 2, 80, 24);
    defer {
        d.panes[1].pty_master_fd = -1;
        d.panes[1].deinit(gpa);
    }
    d.panes[1].feedVt("\x1b[?1004h", 0);
    d.panes[1].pty_master_fd = p2_pipe[1];
    _ = tabs.strip_open(&d.strip, 2, 0);
    d.strip.active = 1;
    d.refocus_pane = 2;

    // 1. Offline reconcile (sent == false) must NOT clear refocus_pane.
    d.reconcileNow(false);
    try std.testing.expectEqual(@as(u32, 2), d.refocus_pane);

    // 2. Connect Wayland; transient focus enter+leave on non-target pane 1 must NOT send ?1004 bytes or toggle focused.
    var sv: [2]i32 = undefined;
    try std.testing.expectEqual(@as(usize, 0), linux.socketpair(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.NONBLOCK, 0, &sv));
    defer _ = linux.close(sv[1]);
    d.wl = .{ .fd = sv[0], .next_id = 40, .keyboard_id = 30 };
    defer d.wl.?.deinit();
    d.wl.?.wins[0] = .{ .used = true, .pane_id = 1, .surface_id = 11, .toplevel_id = 12 };
    d.wl.?.wins[1] = .{ .used = true, .pane_id = 2, .surface_id = 21, .toplevel_id = 22 };
    d.panes[0].wl_surface_id = 11;
    d.panes[1].wl_surface_id = 21;
    d.life = lifecycle.connect_ok(lifecycle.connect_begin(lifecycle.session_new(true, 0)));

    wlTestEvent(sv[1], 30, 1, &.{ 1, 11, 0 }); // enter pane 1 (non-target)
    wlTestEvent(sv[1], 30, 2, &.{ 2, 11 }); // leave pane 1 (non-target)
    wlTestEvent(sv[1], 30, 1, &.{ 3, 21, 0 }); // enter pane 2 (target)
    d.wl.?.dispatch();
    d.handleWaylandEvents();

    var p1_out: [32]u8 = undefined;
    const r1 = linux.read(p1_pipe[0], &p1_out, p1_out.len);
    try std.testing.expect(@as(isize, @bitCast(r1)) < 0 and linux.errno(r1) == .AGAIN);
    try std.testing.expect(!d.panes[0].focused);

    var p2_out: [32]u8 = undefined;
    const r2: isize = @bitCast(linux.read(p2_pipe[0], &p2_out, p2_out.len));
    try std.testing.expect(r2 > 0);
    try std.testing.expectEqualStrings("\x1b[I", p2_out[0..@intCast(r2)]);
    try std.testing.expect(d.panes[1].focused);

    // 3. Passive reload reconcile sends fov = refocus_pane WITH `:raise? false`, and awaits reply non-blockingly.
    d.reconcileNow(false);
    try std.testing.expect(d.segel.reconcile_fd >= 0);
    try std.testing.expect(d.segel.unsettled);
    try std.testing.expectEqual(@as(u32, 2), d.refocus_pane);

    const acc = linux.accept4(seg_lfd, null, null, linux.SOCK.CLOEXEC);
    try std.testing.expect(@as(isize, @bitCast(acc)) >= 0);
    const scfd: i32 = @intCast(acc);
    defer _ = linux.close(scfd);
    var req_buf: [16384]u8 = undefined;
    var req_len: usize = 0;
    while (req_len < req_buf.len) {
        const rr: isize = @bitCast(linux.read(scfd, req_buf[req_len..].ptr, req_buf.len - req_len));
        if (rr <= 0) break;
        req_len += @intCast(rr);
    }
    const msg = req_buf[0..req_len];
    try std.testing.expect(std.mem.indexOf(u8, msg, "fov (by-tag \"kaj-pane-2\")") != null);
    try std.testing.expect(std.mem.indexOf(u8, msg, ":raise? false") != null);

    // Reply `:unmapped\n` -> non-blocking poll marks unsettled and schedules retry while keeping refocus_pane.
    _ = linux.write(scfd, ":unmapped\n", 10);
    try std.testing.expectEqual(segel_ipc.ReconcileReply.unsettled, d.segel.pollReconcileReply(1000, true));
    d.finishReconcileAttempt(1000);
    try std.testing.expect(d.segel.unsettled);
    try std.testing.expectEqual(@as(u32, 2), d.refocus_pane);
    try std.testing.expectEqual(@as(u8, 1), d.reconcile_retries);

    // 4. Exhausting retries (>= 30) clears both segel.unsettled (preventing `wait settled` hang) and refocus_pane.
    d.reconcile_retries = 30;
    d.finishReconcileAttempt(5000);
    try std.testing.expect(!d.segel.unsettled);
    try std.testing.expectEqual(@as(u32, 0), d.refocus_pane);
}

const ShownReach = enum { cells, spans, spans_only_frame, scrolled, clipped_span, fixed_span, combining_in_span, wide_in_span, broken_span, bound_without_frame, blank_frame, owner_native, pair_native, back_to_vt, child_hung_up, child_killed, killed_unreaped, killed_before_read, old_child_gone, killed_after_reload };

/// What one pane shows, as the test drew it: the `read` reply and the `hints` matches.
const Shown = struct {
    text: std.ArrayListUnmanaged(u8) = .empty,
    hints: std.ArrayListUnmanaged(Hint) = .empty,

    const Hint = struct { row: u16, col: u16, x: f32, y: f32, w: f32, h: f32, off: usize, len: usize };

    fn clear(s: *Shown) void {
        s.text.clearRetainingCapacity();
        s.hints.clearRetainingCapacity();
    }
    fn deinit(s: *Shown, gpa: std.mem.Allocator) void {
        s.text.deinit(gpa);
        s.hints.deinit(gpa);
    }
};

/// A stand-in for Tern: the far end of a pane's KAJ_NATIVE_FD and the slab it draws in. The
/// bind comes from a process of its own, which then waits to be killed; the test, like the shell
/// that runs Tern, keeps its copy of the far end.
const TestChild = struct {
    ctrl: i32 = -1,
    pid: i32 = -1,
    slab: ?*sgtg2.Sgtg2Slab = null,
    writer: sgtg2.SlabWriter = undefined,
    bound: bool = false,
    /// Kaj has reloaded since the bind.
    reloaded: bool = false,
    vt: Shown = .{},
    native: Shown = .{},

    fn connect(c: *TestChild, p: *vt_pane.Pane) !void {
        const sv = try pty.nativeSocketpair();
        p.native_ctrl_fd = sv[0];
        c.ctrl = sv[1];
    }
    /// A process that sends the bind; back once it has.
    fn spawnBinder(c: *TestChild, slab_fd: i32, wake_fd: i32) !i32 {
        const linux = std.os.linux;
        var sent: [2]i32 = undefined;
        if (linux.errno(linux.pipe2(&sent, .{ .CLOEXEC = true })) != .SUCCESS) return error.PipeFailed;
        defer _ = linux.close(sent[0]);
        const rc = linux.fork();
        if (linux.errno(rc) != .SUCCESS) {
            _ = linux.close(sent[1]);
            return error.ForkFailed;
        }
        if (rc == 0) {
            _ = linux.prctl(@intFromEnum(linux.PR.SET_PDEATHSIG), @intFromEnum(linux.SIG.KILL), 0, 0, 0);
            sgtg2.sendMsgWithFds(c.ctrl, .{ .opcode = @intFromEnum(sgtg2.KajOp.native_bind) }, &.{}, &.{ slab_fd, wake_fd }) catch linux.exit_group(1);
            // Holds nothing of the test's when it says so, so a hang-up still reaches Kaj.
            _ = linux.close_range(0, sent[1] - 1, .{ .UNSHARE = false, .CLOEXEC = false });
            _ = linux.close_range(sent[1] + 1, std.math.maxInt(i32), .{ .UNSHARE = false, .CLOEXEC = false });
            _ = linux.write(sent[1], "s", 1);
            while (true) _ = linux.pause();
        }
        _ = linux.close(sent[1]);
        var b: [1]u8 = undefined;
        const pid: i32 = @intCast(rc);
        if (linux.read(sent[0], &b, 1) != 1) {
            endProcess(pid, true);
            return error.BindNotSent;
        }
        return pid;
    }
    /// Kills PID and waits until it has ended; unless REAP it stays a zombie.
    fn endProcess(pid: i32, reap: bool) void {
        const linux = std.os.linux;
        _ = linux.kill(pid, .KILL);
        var info: linux.siginfo_t = undefined;
        _ = linux.waitid(.PID, pid, &info, linux.W.EXITED | (if (reap) 0 else @as(u32, linux.W.NOWAIT)), null);
    }
    fn endBinder(c: *TestChild) void {
        if (c.pid > 0) endProcess(c.pid, true);
        c.pid = -1;
    }
    /// Binds from a new process. Returns the one it takes over from, -1 for none.
    fn bind(c: *TestChild) !i32 {
        const linux = std.os.linux;
        const slab_fd = try sgtg2.createSealedMemfd("test-shown", @sizeOf(sgtg2.Sgtg2Slab));
        defer _ = linux.close(slab_fd);
        const wake_fd = try sgtg2.createWakeEventfd();
        defer _ = linux.close(wake_fd);
        c.dropSlab();
        c.slab = try sgtg2.mmapSlabReadWrite(slab_fd);
        c.writer = sgtg2.SlabWriter.init(c.slab.?, 1);
        const old = c.pid;
        c.pid = try c.spawnBinder(slab_fd, wake_fd);
        c.bound = true;
        c.reloaded = false;
        c.native.clear();
        return old;
    }
    /// Sends a bind from a process killed before Kaj reads it. Returns its pid, a zombie.
    fn bindAndDie(c: *TestChild) !i32 {
        const slab_fd = try sgtg2.createSealedMemfd("test-shown", @sizeOf(sgtg2.Sgtg2Slab));
        defer _ = std.os.linux.close(slab_fd);
        const wake_fd = try sgtg2.createWakeEventfd();
        defer _ = std.os.linux.close(wake_fd);
        const pid = try c.spawnBinder(slab_fd, wake_fd);
        endProcess(pid, false);
        return pid;
    }
    fn dropSlab(c: *TestChild) void {
        if (c.slab) |s| sgtg2.munmapSlab(s);
        c.slab = null;
    }
    fn deinit(c: *TestChild, gpa: std.mem.Allocator) void {
        c.endBinder();
        c.dropSlab();
        _ = std.os.linux.close(c.ctrl);
        c.vt.deinit(gpa);
        c.native.deinit(gpa);
    }

    /// Publishes a frame made of words, wide characters and hint tokens, at least a blank apart,
    /// each drawn as cells or as a span, and writes down in `native` what a person then sees.
    fn drawFrame(c: *TestChild, gpa: std.mem.Allocator, p: *vt_pane.Pane, rnd: std.Random, reach: *std.EnumArray(ShownReach, bool)) !void {
        const shown = &c.native;
        shown.clear();
        const cols: u16 = ([_]u16{ 8, 40, 80, 120, 256 })[rnd.uintLessThan(usize, 5)];
        const rows: u16 = ([_]u16{ 1, 2, 24, 128 })[rnd.uintLessThan(usize, 4)];
        const cw: u16 = ([_]u16{ 6, 15, 24 })[rnd.uintLessThan(usize, 3)];
        const ch: u16 = ([_]u16{ 12, 34, 60 })[rnd.uintLessThan(usize, 3)];
        const has_grid = rnd.uintLessThan(u8, 4) != 0;
        const span_share = rnd.uintAtMost(u8, 4); // of 4: 0 is Tern's editor, 4 is its Inbox
        const row_share = rnd.uintAtMost(u8, 4);
        const pad: u16 = if (has_grid and rnd.boolean()) 20 else 0;
        const scroll: u16 = if (rnd.boolean()) rnd.uintLessThan(u16, ch) else 0;
        p.phys_w = @as(u32, cols) * cw;
        p.phys_h = @as(u32, rows) * ch;

        c.writer.setMetrics(.{ .cell_w = cw, .cell_h = ch });
        const slot = c.writer.beginFrame();
        const m = &slot.meta;
        m.flags = sgtg2.FLAG_READY;
        m.scroll_y_px = @floatFromInt(scroll);
        if (has_grid) {
            m.cols = cols;
            m.rows = rows;
            m.cell_count = @as(u32, cols) * rows;
            m.pad_x = pad;
            m.pad_y = pad;
            @memset(slot.cells[0..m.cell_count], .{ .cp = if (rnd.boolean()) ' ' else 0 });
        } else reach.set(.spans_only_frame, true);
        const x0: i32 = pad;
        const y0: i32 = if (has_grid) @as(i32, pad) - scroll else 0;

        if (rnd.uintLessThan(u8, 4) == 0) {
            const bad: sgtg2.TextSpan = switch (rnd.uintLessThan(u8, 4)) {
                0 => .{ .y_px = 5, .utf8_off = std.math.maxInt(u32), .utf8_len = 9 },
                1 => .{ .y_px = std.math.nan(f32) },
                2 => .{ .x_px = std.math.inf(f32), .y_px = 5 },
                else => .{ .y_px = 1e30 },
            };
            slot.spans[0] = bad;
            slot.utf8_arena[0] = '#';
            m.utf8_len = 1;
            if (bad.utf8_len == 0) slot.spans[0].utf8_len = 1;
            m.span_count = 1;
            reach.set(.broken_span, true);
        }

        var end: usize = 0;
        for (0..rows) |r| {
            var col: u16 = rnd.uintLessThan(u16, 4);
            var at: u16 = 0; // columns already in the expected line
            while (rnd.uintLessThan(u8, 4) < row_share) {
                const Kind = enum { word, wide, url, path, id };
                const kind: Kind = if (shown.hints.items.len >= 200) .word else rnd.enumValue(Kind);
                var seg: [64]u8 = undefined;
                var len: usize = 0;
                var width: u16 = 0;
                const head: []const u8 = switch (kind) {
                    .word, .wide => "",
                    .url => "https://x.org/",
                    .path => "/tmp/",
                    .id => "T",
                };
                @memcpy(seg[0..head.len], head);
                len = head.len;
                width = @intCast(head.len);
                for (0..rnd.intRangeAtMost(usize, 1, 8)) |_| {
                    if (kind == .wide) {
                        const s = ([_][]const u8{ "日", "본", "🎉" })[rnd.uintLessThan(usize, 3)];
                        @memcpy(seg[len..][0..s.len], s);
                        len += s.len;
                        width += 2;
                    } else {
                        // g to z: a word is never a hash, so only the tokens are hints.
                        seg[len] = if (kind == .id) rnd.intRangeAtMost(u8, '0', '9') else rnd.intRangeAtMost(u8, 'g', 'z');
                        len += 1;
                        width += 1;
                    }
                }
                if (col + width > cols or m.span_count == sgtg2.MAX_SPANS) break;
                var seen_len = len;
                if (has_grid and rnd.uintLessThan(u8, 4) >= span_share) {
                    reach.set(.cells, true);
                    var it = std.unicode.Utf8View.initUnchecked(seg[0..len]).iterator();
                    var i = r * cols + col;
                    while (it.nextCodepoint()) |cp| {
                        slot.cells[i] = .{ .cp = cp, .attrs = if (kind == .wide) sgtg2.ATTR_WIDE else 0 };
                        if (kind == .wide) slot.cells[i + 1] = .{ .attrs = sgtg2.ATTR_SPACER };
                        i += if (kind == .wide) 2 else 1;
                    }
                } else {
                    reach.set(.spans, true);
                    if (kind == .wide) reach.set(.wide_in_span, true);
                    const x = x0 + @as(i32, col) * cw;
                    const y = y0 + @as(i32, @intCast(r)) * ch;
                    var sp: sgtg2.TextSpan = .{ .x_px = @floatFromInt(x), .utf8_off = m.utf8_len };
                    // Layer 0 with the flag scrolls with the page; either one off pins it.
                    const pinned = rnd.uintLessThan(u8, 4) == 0;
                    if (pinned) {
                        if (rnd.boolean()) sp.flags = 0 else sp.layer = 1;
                        if (scroll > 0) reach.set(.fixed_span, true);
                    }
                    sp.y_px = @floatFromInt(y + @divFloor(@as(i32, ch) * 79, 100) + (if (pinned) @as(i32, 0) else scroll));
                    if (rnd.boolean()) {
                        var shown_cols = width;
                        if (kind == .word and width > 1 and rnd.boolean()) {
                            shown_cols = rnd.intRangeLessThan(u16, 1, width);
                            seen_len = shown_cols;
                            reach.set(.clipped_span, true);
                        }
                        sp.clip_x = @intCast(x);
                        sp.clip_y = @intCast(y);
                        sp.clip_w = shown_cols * cw;
                        sp.clip_h = ch;
                    }
                    var out: usize = m.utf8_len;
                    slot.utf8_arena[out] = seg[0];
                    if (kind == .word and rnd.uintLessThan(u8, 4) == 0) {
                        // An accent of its own takes no column, and one cell keeps one character.
                        @memcpy(slot.utf8_arena[out + 1 ..][0..2], "\u{301}");
                        out += 2;
                        reach.set(.combining_in_span, true);
                    }
                    @memcpy(slot.utf8_arena[out + 1 ..][0 .. len - 1], seg[1..len]);
                    out += len;
                    sp.utf8_len = @intCast(out - m.utf8_len);
                    m.utf8_len = @intCast(out);
                    slot.spans[m.span_count] = sp;
                    m.span_count += 1;
                }
                if (scroll > 0) reach.set(.scrolled, true);
                try shown.text.appendNTimes(gpa, ' ', col - at);
                if (kind != .word and kind != .wide) try shown.hints.append(gpa, .{
                    .row = @intCast(r),
                    .col = col,
                    .x = @floatFromInt(x0 + @as(i32, col) * cw),
                    .y = @floatFromInt(y0 + @as(i32, @intCast(r)) * ch),
                    .w = @floatFromInt(width * cw),
                    .h = @floatFromInt(ch),
                    .off = shown.text.items.len,
                    .len = len,
                });
                try shown.text.appendSlice(gpa, seg[0..seen_len]);
                at = col + (if (seen_len < len) @as(u16, @intCast(seen_len)) else width);
                col += width + rnd.intRangeAtMost(u16, 1, 4);
            }
            try shown.text.append(gpa, '\n');
            if (at > 0) end = shown.text.items.len;
        }
        shown.text.shrinkRetainingCapacity(end);
        if (end == 0) reach.set(.blank_frame, true);
        _ = c.writer.commitFrame();
    }

    /// Types a line, or nothing, on a cleared terminal screen: what is behind a native child.
    fn feedTerminal(c: *TestChild, gpa: std.mem.Allocator, p: *vt_pane.Pane, rnd: std.Random) !void {
        c.vt.clear();
        p.feedVt("\x1b[2J\x1b[H", 0);
        if (rnd.uintLessThan(u8, 4) == 0) return;
        try c.vt.text.appendSlice(gpa, "shell /etc/");
        for (0..rnd.intRangeAtMost(usize, 1, 40)) |_| try c.vt.text.append(gpa, rnd.intRangeAtMost(u8, 'a', 'z'));
        p.feedVt(c.vt.text.items, 0);
        try c.vt.hints.append(gpa, .{
            .row = 0,
            .col = 6,
            .x = @floatFromInt(p.pad_x + 6 * p.cell_w),
            .y = @floatFromInt(p.pad_y),
            .w = @floatFromInt((c.vt.text.items.len - 6) * p.cell_w),
            .h = @floatFromInt(p.cell_h),
            .off = 6,
            .len = c.vt.text.items.len - 6,
        });
        try c.vt.text.append(gpa, '\n');
    }
};

/// `kaj reload`: the panes pass to a new daemon through the reload state, their descriptors as they are.
fn reloadPanes(gpa: std.mem.Allocator, d: *kaj_main.Daemon) !void {
    const fd = try reload.serializeToMemfd(-1, -1, 50, 0, &d.strip, &d.panes);
    defer _ = std.os.linux.close(fd);
    const next = try gpa.create([limits.panes_max]vt_pane.Pane);
    defer gpa.destroy(next);
    _ = try reload.deserializeFromFd(fd, gpa, &d.strip, next, true);
    for (&d.panes, next) |*p, *n| {
        if (!p.used) continue;
        // The next configure of its window tells the new daemon the size.
        n.phys_w = p.phys_w;
        n.phys_h = p.phys_h;
        inline for (.{ "pty_master_fd", "native_ctrl_fd", "slab_fd", "wake_fd", "input_fd", "vt_slab_fd", "vt_wake_fd" }) |f| @field(p, f) = -1;
        p.deinit(gpa);
        p.* = n.*;
    }
}

fn checkShownCase(gpa: std.mem.Allocator, rnd: std.Random, reach: *std.EnumArray(ShownReach, bool)) !void {
    const d = try gpa.create(kaj_main.Daemon);
    defer gpa.destroy(d);
    d.* = .{ .gpa = gpa };
    defer d.segel.deinit();
    const ids = [2]u32{ 5, 6 }; // a tab's own pane, and the pair under it
    var kids = [2]TestChild{ .{}, .{} };
    var made: usize = 0;
    defer for (0..made) |i| {
        d.panes[i].deinit(gpa);
        kids[i].deinit(gpa);
    };
    for (ids, 0..) |id, i| {
        try d.panes[i].initPtyVt(gpa, id, 80, 24);
        kids[i].connect(&d.panes[i]) catch |err| {
            d.panes[i].deinit(gpa);
            return err;
        };
        made += 1;
    }
    d.panes[1].pair_owner_id = ids[0];
    _ = tabs.strip_open(&d.strip, ids[0], 0);

    const Op = enum { terminal, bind, frame, detach, hang_up, kill, bind_and_die, reload };
    var weights: [std.enums.values(Op).len]u8 = undefined;
    for (&weights) |*w| w.* = rnd.uintAtMost(u8, 3);
    weights[@intFromEnum(Op.bind)] += 1;
    const steps = ([_]usize{ 2, 8, 24 })[rnd.uintLessThan(usize, 3)];
    const reply = try gpa.alloc(u8, 65536);
    defer gpa.free(reply);
    for (0..steps) |_| {
        const i = rnd.uintLessThan(usize, 2);
        const p = &d.panes[i];
        const c = &kids[i];
        switch (@as(Op, @enumFromInt(rnd.weightedIndex(u8, &weights)))) {
            .terminal => try c.feedTerminal(gpa, p, rnd),
            .bind => {
                const old = try c.bind();
                const old_ends_first = rnd.boolean();
                if (old > 0 and old_ends_first) TestChild.endProcess(old, true);
                _ = p.handleNativeControl(gpa, &d.segel, "", 0);
                if (old > 0 and !old_ends_first) {
                    TestChild.endProcess(old, true);
                    _ = p.handleNativeControl(gpa, &d.segel, "", 0);
                    reach.set(.old_child_gone, true);
                }
                reach.set(.bound_without_frame, true);
            },
            .frame => if (c.bound) {
                try c.drawFrame(gpa, p, rnd, reach);
                reach.set(if (i == 0) .owner_native else .pair_native, true);
            },
            .detach => {
                try sgtg2.sendMsgWithFds(c.ctrl, .{ .opcode = @intFromEnum(sgtg2.KajOp.detach_surface) }, &.{}, &.{});
                _ = p.handleNativeControl(gpa, &d.segel, "", 0);
                if (c.bound and c.vt.text.items.len > 0) reach.set(.back_to_vt, true);
                c.bound = false;
            },
            .hang_up => {
                _ = std.os.linux.close(c.ctrl);
                _ = p.handleNativeControl(gpa, &d.segel, "", 0);
                try c.connect(p);
                if (c.bound and c.vt.text.items.len > 0) reach.set(.child_hung_up, true);
                c.bound = false;
            },
            .kill => if (c.pid > 0) {
                const reaped = rnd.boolean();
                TestChild.endProcess(c.pid, reaped);
                _ = p.handleNativeControl(gpa, &d.segel, "", 0);
                if (c.bound and c.vt.text.items.len > 0) {
                    reach.set(if (reaped) .child_killed else .killed_unreaped, true);
                    if (c.reloaded) reach.set(.killed_after_reload, true);
                }
                if (!reaped) c.endBinder();
                c.pid = -1;
                c.bound = false;
            },
            .bind_and_die => {
                const pid = try c.bindAndDie();
                const reaped = rnd.boolean();
                if (reaped) TestChild.endProcess(pid, true);
                _ = p.handleNativeControl(gpa, &d.segel, "", 0);
                if (!reaped) TestChild.endProcess(pid, true);
                reach.set(.killed_before_read, true);
            },
            .reload => {
                try reloadPanes(gpa, d);
                for (&kids) |*kid| kid.reloaded = kid.bound;
            },
        }
        for (ids, &kids) |id, *kid| {
            const want = if (kid.bound) &kid.native else &kid.vt;
            errdefer std.debug.print("pane {d}, native {}\n", .{ id, kid.bound });
            var cmd: [32]u8 = undefined;
            const got = d.handleCtlCommand(try std.fmt.bufPrint(&cmd, "read {d}{s}", .{ id, if (rnd.boolean()) " 50" else "" }), reply);
            try std.testing.expectEqualStrings(if (want.text.items.len == 0) "\n" else want.text.items, got);

            const Reply = struct { ok: bool, pane_id: u32, hints: []const struct { row: u16, col: u16, x: f32, y: f32, w: f32, h: f32, text: []const u8 } };
            const js = try std.json.parseFromSlice(Reply, gpa, d.handleCtlCommand(try std.fmt.bufPrint(&cmd, "hints {d}", .{id}), reply), .{});
            defer js.deinit();
            try std.testing.expectEqual(id, js.value.pane_id);
            try std.testing.expectEqual(want.hints.items.len, js.value.hints.len);
            for (want.hints.items, js.value.hints) |e, h| {
                try std.testing.expectEqualStrings(want.text.items[e.off..][0..e.len], h.text);
                try std.testing.expectEqual([_]f32{ @floatFromInt(e.row), @floatFromInt(e.col), e.x, e.y, e.w, e.h }, [_]f32{ @floatFromInt(h.row), @floatFromInt(h.col), h.x, h.y, h.w, h.h });
            }
        }
    }
}

test "T838 property: ctl read and hints answer what each pane of a pair shows, drawn by its child or its terminal" {
    try runSwarm(ShownReach, 200, .{std.testing.allocator}, checkShownCase);
}

// A full-screen program that starts or ends never shows a half-made screen (closing the
// Cmd+I popup flashed a bare block cursor). The promise, whoever draws the frame (the program's
// escapes here, or a native child in its own slab) and however the bytes and Kaj's turns fall:
//   - a start wrapped in ?2026 goes from the screen before to the first frame, nothing between,
//     and an end wrapped in it shows nothing until the wrap closes;
//   - after the program hands the terminal back, its last frame stays until something is
//     printed, or hand_back_max_ms passes, and then the terminal shows; a program that ends
//     first never shows it.
// Oracle: `Screen`, which follows what segel would draw: the slab Kaj last attached, and the
// frame published there. Swarm: who draws, cuts in the bytes, the gaps between turns, how a
// native child goes and whether its escapes come before it, the cursor it leaves behind.
// Replay a failure with KAJ_PROP_SEED=<seed>.
const HandBackReach = enum { cut_start, by_escapes, detached, hung_up, killed, escapes_last, prompt, silence, ended, block_cursor, wrapped_end };

/// What a person sees of one pane, as segel draws it.
const Screen = struct {
    sock: i32,
    slab: ?*const sgtg2.Sgtg2Slab = null,

    const Sight = struct { text: [8]u8, cursor: ?u8, cx: f32, cy: f32 };

    fn deinit(s: *Screen) void {
        if (s.slab) |m| sgtg2.munmapSlab(m);
        _ = std.os.linux.close(s.sock);
    }

    fn look(s: *Screen, gpa: std.mem.Allocator) !Sight {
        while (true) {
            var fds: [sgtg2.MAX_CTRL_FDS]i32 = @splat(-1);
            const msg = sgtg2.recvMsgWithFdsAlloc(s.sock, gpa, 4096, &fds) catch |err| {
                if (err == error.WouldBlock) break;
                return err;
            };
            defer gpa.free(msg.payload);
            defer for (fds[0..msg.fd_count]) |fd| {
                _ = std.os.linux.close(fd);
            };
            if (msg.hdr.opcode != @intFromEnum(sgtg2.KajOp.attach_surface)) continue;
            if (s.slab) |m| sgtg2.munmapSlab(m);
            s.slab = try sgtg2.mmapSlabReadOnly(fds[0]);
        }
        const r = sgtg2.beginRead(s.slab orelse return error.NothingAttached) orelse return error.NoFrame;
        var out: Sight = .{ .text = @splat(' '), .cursor = null, .cx = 0, .cy = 0 };
        for (&out.text, r.slot.cells[0..out.text.len]) |*c, cell| {
            if (cell.cp > ' ' and cell.cp < 127) c.* = @intCast(cell.cp);
        }
        if (r.meta.flags & sgtg2.FLAG_CURSOR_VIS != 0) {
            out.cursor = r.meta.cursor_style;
            out.cx = r.meta.cursor_x_px;
            out.cy = r.meta.cursor_y_px;
        }
        return out;
    }
};

fn checkHandBack(gpa: std.mem.Allocator, rnd: std.Random, reach: *std.EnumArray(HandBackReach, bool)) !void {
    const linux = std.os.linux;
    const eq = std.testing.expectEqualDeep;
    var sv: [2]i32 = .{ -1, -1 };
    if (linux.errno(linux.socketpair(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.NONBLOCK | linux.SOCK.CLOEXEC, 0, &sv)) != .SUCCESS) return error.SocketpairFailed;
    var screen: Screen = .{ .sock = sv[1] };
    defer screen.deinit();
    var segel: segel_ipc.SegelIpc = .{ .sgtg_fd = sv[0] };
    defer segel.deinit();

    var pane: vt_pane.Pane = .{};
    try pane.initPtyVt(gpa, 9, 40, 6);
    defer pane.deinit(gpa);
    var child: TestChild = .{};
    try child.connect(&pane);
    defer child.deinit(gpa);

    const Turn = struct {
        pane: *vt_pane.Pane,
        segel: *segel_ipc.SegelIpc,
        screen: *Screen,
        gpa: std.mem.Allocator,
        now: i64 = 1_000,

        /// One turn of Kaj's loop, in its order, and what is on the screen after it.
        fn take(t: *@This(), bytes: []const u8) !Screen.Sight {
            t.pane.feedVt(bytes, t.now);
            _ = t.pane.publishIfDue(t.now);
            _ = t.pane.handleNativeControl(t.gpa, t.segel, "", t.now);
            t.pane.reattachIfDue(t.segel, t.now);
            _ = t.pane.publishIfDue(t.now);
            return t.screen.look(t.gpa);
        }
    };
    var turn: Turn = .{ .pane = &pane, .segel = &segel, .screen = &screen, .gpa = gpa };

    pane.feedVt("shell", turn.now);
    _ = pane.publishIfDue(turn.now);
    _ = segel.attachPaneWithInput(pane.id, 0, pane.slab_fd, pane.wake_fd, -1);
    const shell = try turn.take("");
    try std.testing.expectEqualStrings("shell   ", &shell.text);

    const start = "\x1b[?2026h\x1b[?1049h\x1b[2J\x1b[Hprogram\x1b[3;4H\x1b[6 q\x1b[?2026l";
    var at: usize = 0;
    var frame = shell;
    while (at < start.len) {
        const n = if (rnd.boolean()) start.len - at else rnd.intRangeAtMost(usize, 1, start.len - at);
        at += n;
        turn.now += rnd.intRangeAtMost(i64, 0, 30);
        frame = try turn.take(start[at - n .. at]);
        if (at < start.len) {
            reach.set(.cut_start, true);
            try eq(shell, frame);
        }
    }
    try std.testing.expectEqualStrings("program ", &frame.text);

    const native = rnd.boolean();
    if (native) {
        _ = try child.bind();
        const slot = child.writer.beginFrame();
        slot.meta.flags = sgtg2.FLAG_READY;
        slot.meta.cols = 40;
        slot.meta.rows = 6;
        slot.meta.cell_count = 240;
        @memset(slot.cells[0..240], .{ .cp = 'n' });
        _ = child.writer.commitFrame();
        frame = try turn.take("");
        try std.testing.expectEqualStrings("nnnnnnnn", &frame.text);
    }

    const style = rnd.uintAtMost(u8, 6);
    if (style == 1 or style == 2) reach.set(.block_cursor, true);
    var leave_buf: [64]u8 = undefined;
    const wrapped = rnd.boolean();
    if (wrapped) reach.set(.wrapped_end, true);
    const leave = try std.fmt.bufPrint(&leave_buf, "{s}\x1b[0m\x1b[?25h\x1b[{d} q\x1b[?1049l", .{ if (wrapped) "\x1b[?2026h" else "", style });
    // Its escapes and its going reach Kaj in one turn, or in two in either order.
    const Order = enum { together, escapes_first, escapes_last };
    const order: Order = if (native) rnd.enumValue(Order) else .together;
    if (order == .escapes_first) try eq(frame, try turn.take(leave));
    if (native) switch (rnd.uintLessThan(u8, 3)) {
        0 => {
            try sgtg2.sendMsgWithFds(child.ctrl, .{ .opcode = @intFromEnum(sgtg2.KajOp.detach_surface) }, &.{}, &.{});
            reach.set(.detached, true);
        },
        1 => {
            _ = linux.shutdown(child.ctrl, linux.SHUT.RDWR);
            reach.set(.hung_up, true);
        },
        else => {
            child.endBinder();
            reach.set(.killed, true);
        },
    } else reach.set(.by_escapes, true);
    const handed_back = turn.now;
    try eq(frame, try turn.take(if (order == .together) leave else ""));
    if (order == .escapes_last) {
        reach.set(.escapes_last, true);
        turn.now += rnd.intRangeAtMost(i64, 0, 30);
        try eq(frame, try turn.take(leave));
    }

    const End = enum { prompt, silence, ended };
    const end = rnd.enumValue(End);
    const quiet = rnd.intRangeLessThan(i64, 0, vt_pane.hand_back_max_ms - 30);
    while (turn.now - handed_back < quiet) {
        turn.now = @min(turn.now + rnd.intRangeAtMost(i64, 1, 120), handed_back + quiet);
        try eq(frame, try turn.take(""));
    }
    const after = switch (end) {
        .ended => {
            reach.set(.ended, true);
            return;
        },
        .prompt => blk: {
            reach.set(.prompt, true);
            if (!wrapped) break :blk try turn.take("$");
            try eq(frame, try turn.take("$"));
            break :blk try turn.take("\x1b[?2026l");
        },
        .silence => blk: {
            reach.set(.silence, true);
            if (wrapped) try eq(frame, try turn.take("\x1b[?2026l"));
            turn.now = handed_back + vt_pane.hand_back_max_ms;
            break :blk try turn.take("");
        },
    };
    try std.testing.expectEqualStrings(if (end == .prompt) "shell$  " else "shell   ", &after.text);
    try std.testing.expectEqual(@as(?u8, switch (style) {
        1, 2 => sgtg2.CURSOR_BLOCK,
        5, 6 => sgtg2.CURSOR_BAR,
        else => sgtg2.CURSOR_UNDERLINE,
    }), after.cursor);
}

test "T902 property: a program that starts or ends shows no half-made screen, only the one before and the one after" {
    try runSwarm(HandBackReach, 200, .{std.testing.allocator}, checkHandBack);
}

// `kaj ctl tab.new` and `window.new` hand a program's argv, title and environment to the
// daemon over a one-line text protocol. The promise: whatever bytes the caller's shell
// passed arrive as the same arguments, or the CLI refuses the command as too long; and a
// plain line typed at the socket still splits at its blanks.
// Oracle: round trip against the drawn launch, and for plain lines the words they were
// built from. Swarm: per case a size class for the tokens, bytes biased to the separators
// and the escape character, options in any order, repeated env keys.
// Replay a failure with KAJ_PROP_SEED=<seed>.
const CtlArgsReach = enum { blank_inside, newline, backslash, empty_token, dashes_after_end, bare_argv, repeated_env, refused_too_long, garbage_refused, garbage_taken };

fn ctlToken(rnd: std.Random, buf: []u8, max: usize) []u8 {
    const n = switch (rnd.uintLessThan(u8, 5)) {
        0 => 0,
        1 => 1,
        else => rnd.uintAtMost(usize, @min(buf.len, max)),
    };
    const menu = " \t\n\r\\s0tnr-=;\"'";
    for (buf[0..n]) |*c| c.* = if (rnd.boolean()) menu[rnd.uintLessThan(usize, menu.len)] else rnd.intRangeAtMost(u8, 1, 255);
    return buf[0..n];
}

fn ctlArgsCase(rnd: std.Random, reach: *std.EnumArray(CtlArgsReach, bool)) !void {
    const eqs = std.testing.expectEqualStrings;
    var arena_state = std.heap.ArenaAllocator.init(std.testing.allocator);
    defer arena_state.deinit();
    const arena = arena_state.allocator();
    const max = ([_]usize{ 4, 40, 900 })[rnd.uintLessThan(usize, 3)];
    const kind: ctl_args.Kind = if (rnd.boolean()) .tab else .window;

    const class = ctlToken(rnd, try arena.alloc(u8, ctl_args.class_max), max);
    const title = ctlToken(rnd, try arena.alloc(u8, 900), max);
    const wait = rnd.boolean();
    var env: [6][]const u8 = undefined;
    const env_n = rnd.uintAtMost(usize, env.len);
    for (env[0..env_n], 0..) |*e, i| {
        const key = rnd.uintLessThan(u8, 4);
        e.* = try std.fmt.allocPrint(arena, "K{d}={s}", .{ key, ctlToken(rnd, try arena.alloc(u8, 900), max) });
        for (env[0..i]) |old| if (old[1] == e.*[1]) reach.set(.repeated_env, true);
    }
    var argv: [20][]const u8 = undefined;
    const argv_n = rnd.intRangeAtMost(usize, @intFromBool(kind == .window), argv.len);
    for (argv[0..argv_n]) |*a| a.* = ctlToken(rnd, try arena.alloc(u8, 900), max);
    if (argv_n > 0 and argv[0].len == 0) argv[0] = if (rnd.boolean()) "--wait" else "tern";

    var cli: [64][]const u8 = undefined;
    var n: usize = 0;
    cli[n] = if (kind == .tab) "tab.new" else "window.new";
    n += 1;
    var order = [_]u8{ 0, 1, 2, 3 };
    rnd.shuffle(u8, &order);
    for (order) |o| switch (o) {
        0 => for (env[0..env_n]) |e| {
            cli[n..][0..2].* = .{ "--env", e };
            n += 2;
        },
        1 => if (kind == .window) {
            cli[n..][0..2].* = .{ "--class", class };
            n += 2;
        },
        2 => if (kind == .window) {
            cli[n..][0..2].* = .{ "--title", title };
            n += 2;
        },
        else => if (kind == .window and wait) {
            cli[n] = "--wait";
            n += 1;
        },
    };
    const dashes = argv_n > 0 and std.mem.startsWith(u8, argv[0], "--");
    if (dashes or rnd.boolean()) {
        cli[n] = "--";
        n += 1;
        if (dashes) reach.set(.dashes_after_end, true);
    } else if (argv_n > 0) reach.set(.bare_argv, true);
    for (argv[0..argv_n]) |a| {
        cli[n] = a;
        n += 1;
        if (a.len == 0) reach.set(.empty_token, true);
        if (std.mem.indexOfScalar(u8, a, ' ') != null) reach.set(.blank_inside, true);
        if (std.mem.indexOfScalar(u8, a, '\n') != null) reach.set(.newline, true);
        if (std.mem.indexOfScalar(u8, a, '\\') != null) reach.set(.backslash, true);
    }

    var out: [8191]u8 = undefined;
    var store: [8192]u8 = undefined;
    var toks: [ctl_args.tokens_max][]const u8 = undefined;
    if (ctl_args.encode(cli[0..n], &out)) |line| {
        try std.testing.expect(std.mem.indexOfScalar(u8, line, '\n') == null);
        const args = ctl_args.after(std.mem.trim(u8, line, " \t\r\n"), cli[0]).?;
        const got = try ctl_args.parseLaunch(kind, try ctl_args.decode(args, &store, &toks));
        try eqs(if (kind == .window) class else "", got.class);
        try eqs(if (kind == .window) title else "", got.title);
        try std.testing.expectEqual(kind == .window and wait, got.wait);
        try std.testing.expectEqual(env_n, got.env().len);
        for (env[0..env_n], got.env()) |want, have| try eqs(want, have);
        try std.testing.expectEqual(argv_n, got.argv.len);
        for (argv[0..argv_n], got.argv) |want, have| try eqs(want, have);
    } else |_| {
        var most: usize = 0;
        for (cli[0..n]) |a| most += 2 * @max(a.len, 1) + 1;
        try std.testing.expect(most > out.len);
        reach.set(.refused_too_long, true);
    }

    // A raw client's plain words, however many blanks are between them.
    const words = [_][]const u8{ "tern", "-c", "a=b", "x", "/tmp/f" };
    var plain: std.ArrayListUnmanaged(u8) = .empty;
    var want: [12][]const u8 = undefined;
    const want_n = rnd.uintAtMost(usize, want.len);
    for (want[0..want_n]) |*w| {
        w.* = words[rnd.uintLessThan(usize, words.len)];
        for (0..rnd.intRangeAtMost(usize, 1, 3)) |_| try plain.append(arena, if (rnd.boolean()) ' ' else '\t');
        try plain.appendSlice(arena, w.*);
    }
    const split = try ctl_args.decode(plain.items, &store, &toks);
    try std.testing.expectEqual(want_n, split.len);
    for (want[0..want_n], split) |a, b| try eqs(a, b);

    // Any other line is refused, or means the tokens its canonical spelling does.
    const junk = ctlToken(rnd, try arena.alloc(u8, 60), 60);
    if (ctl_args.decode(junk, &store, &toks)) |tokens| {
        const again = try ctl_args.encode(tokens, &out);
        var store2: [8192]u8 = undefined;
        var toks2: [ctl_args.tokens_max][]const u8 = undefined;
        const back = try ctl_args.decode(again, &store2, &toks2);
        try std.testing.expectEqual(tokens.len, back.len);
        for (tokens, back) |a, b| try eqs(a, b);
        if (tokens.len > 1) reach.set(.garbage_taken, true);
    } else |_| reach.set(.garbage_refused, true);
}

test "ctl launch property: argv, title and env cross the socket whole, and plain lines still split at blanks" {
    try runSwarm(CtlArgsReach, 400, .{}, ctlArgsCase);
}

// A program sets the clipboard with OSC 52. The promise: a write to the clipboard selection
// of up to 1 MiB arrives byte for byte, however the PTY cuts it up; a query, another
// selection, bad base64, an aborted sequence or too much text publishes nothing at all (no
// cut-off copy); and what the program prints next still shows.
// Oracle: the bytes that were encoded, or nothing. Sizes come from the boundaries: base64's
// padding, the 2048-byte OSC buffer the text outgrows, and the 1 MiB limit.
// Replay a failure with KAJ_PROP_SEED=<seed>.
const Osc52Kind = enum { good, query, other_selection, bad_byte, cut_short, aborted };
const Osc52Reach = enum { copied_short, copied_past_osc_buf, copied_at_limit, over_limit, query, other_selection, bad_byte, cut_short, aborted };

fn osc52Case(gpa: std.mem.Allocator, rnd: std.Random, reach: *std.EnumArray(Osc52Reach, bool)) !void {
    var pane: vt_pane.Pane = .{};
    try pane.initPtyVt(gpa, 1, 40, 5);
    defer pane.deinit(gpa);
    const max = vt_pane.OSC52_MAX_BYTES;
    const edge = limits.osc7577_max_bytes / 4 * 3;
    for (0..rnd.intRangeAtMost(usize, 1, 4)) |_| {
        const len: usize = switch (rnd.uintLessThan(u8, 24)) {
            0 => max - rnd.uintAtMost(usize, 3),
            1 => max + rnd.intRangeAtMost(usize, 1, 200),
            2...6 => rnd.uintAtMost(usize, 4),
            7...13 => edge - 12 + rnd.uintAtMost(usize, 24),
            else => rnd.uintAtMost(usize, 20_000),
        };
        const text = try gpa.alloc(u8, len);
        defer gpa.free(text);
        rnd.bytes(text);
        const b64 = try gpa.alloc(u8, std.base64.standard.Encoder.calcSize(len));
        defer gpa.free(b64);
        _ = std.base64.standard.Encoder.encode(b64, text);

        var kind = rnd.enumValue(Osc52Kind);
        if (b64.len == 0 and (kind == .bad_byte or kind == .cut_short)) kind = .good;
        const selection = if (kind == .other_selection) ([_][]const u8{ "p", "s", "q07" })[rnd.uintLessThan(usize, 3)] else ([_][]const u8{ "", "c", "pc", "cs0" })[rnd.uintLessThan(usize, 4)];
        var payload: []const u8 = b64;
        switch (kind) {
            .query => payload = "?",
            .bad_byte => b64[rnd.uintLessThan(usize, b64.len)] = "-_ ?*"[rnd.uintLessThan(usize, 5)],
            .cut_short => payload = b64[0 .. b64.len - 1],
            else => {},
        }
        var seq: std.ArrayListUnmanaged(u8) = .empty;
        defer seq.deinit(gpa);
        try seq.appendSlice(gpa, "\x1b]52;");
        try seq.appendSlice(gpa, selection);
        try seq.append(gpa, ';');
        try seq.appendSlice(gpa, payload);
        try seq.appendSlice(gpa, if (kind == .aborted) "\x18" else if (rnd.boolean()) "\x07" else "\x1b\\");
        try seq.appendSlice(gpa, "\r\x1b[Kshown");

        const cut = ([_]usize{ 7, 4096, 65536 })[if (seq.items.len > 100_000) 2 else rnd.uintLessThan(usize, 3)];
        var off: usize = 0;
        while (off < seq.items.len) {
            const n = @min(seq.items.len - off, rnd.intRangeAtMost(usize, 1, cut));
            pane.feedVt(seq.items[off..][0..n], 0);
            off += n;
        }
        var screen: [256]u8 = undefined;
        try std.testing.expectEqualStrings("shown", std.mem.trim(u8, screen[0..pane.readPlainText(0, &screen)], " \n"));

        if (kind == .good and len > 0 and len <= max) {
            try std.testing.expect(pane.copied != null);
            try std.testing.expect(std.mem.eql(u8, text, pane.copied.?));
            gpa.free(pane.copied.?);
            pane.copied = null;
            reach.set(if (len >= max - 3) .copied_at_limit else if (len > edge) .copied_past_osc_buf else .copied_short, true);
        } else {
            try std.testing.expect(pane.copied == null);
            switch (kind) {
                .good => if (len > max) reach.set(.over_limit, true),
                inline else => |k| reach.set(@field(Osc52Reach, @tagName(k)), true),
            }
        }
    }
}

test "OSC 52 property: a clipboard write arrives whole or not at all, and a query is never answered" {
    try runSwarm(Osc52Reach, 60, .{std.testing.allocator}, osc52Case);
}

// The promise: a program started with `--env` pairs sees each of them (the last of a repeated
// key), everything else as Kaj's shells do, and exactly the argv asked for; and no pair
// reaches a program started later. Oracle: a map built from the pairs over this process's
// own environment; the leak shows because later cases leave drawn keys out.
// Sizes go past the buffers a fixed-size argv copy would be cut to.
// Replay a failure with KAJ_PROP_SEED=<seed>.
const SpawnReach = enum { set, unset_after_set, inherited_replaced, kaj_default_replaced, repeated, many_args, long_arg };
const spawn_keys = [_][:0]const u8{ "KP_A", "KP_B", "HOME", "TERM", "KAJ_PROFILE" };

fn spawnEnvCase(was_set: *[spawn_keys.len]bool, rnd: std.Random, reach: *std.EnumArray(SpawnReach, bool)) !void {
    const linux = std.os.linux;
    var arena_state = std.heap.ArenaAllocator.init(std.testing.allocator);
    defer arena_state.deinit();
    const arena = arena_state.allocator();
    const text = struct {
        fn draw(a: std.mem.Allocator, r: std.Random, max: usize) ![]u8 {
            const buf = try a.alloc(u8, r.uintAtMost(usize, max));
            const menu = "ab =$\\'\"*;~";
            for (buf) |*c| c.* = menu[r.uintLessThan(usize, menu.len)];
            return buf;
        }
    };

    var want: [spawn_keys.len]?[]const u8 = @splat(null);
    var env: [8][]const u8 = undefined;
    const env_n = rnd.uintAtMost(usize, env.len);
    for (env[0..env_n]) |*e| {
        const k = rnd.uintLessThan(usize, spawn_keys.len);
        const v = try text.draw(arena, rnd, 30);
        if (want[k] != null) reach.set(.repeated, true);
        want[k] = v;
        e.* = try std.fmt.allocPrint(arena, "{s}={s}", .{ spawn_keys[k], v });
    }
    const script =
        \\for a in "$@"; do printf '<%s>' "$a"; done
        \\for a in "${KP_A-unset}" "${KP_B-unset}" "${HOME-unset}" "${TERM-unset}" "${KAJ_PROFILE-unset}"; do printf '{%s}' "$a"; done
        \\printf 'pane=%s.' "$KAJ_PANE"; read x
    ;
    var argv: std.ArrayListUnmanaged([]const u8) = .empty;
    try argv.appendSlice(arena, &.{ "/bin/sh", "-c", script, "sh" });
    var expect: std.ArrayListUnmanaged(u8) = .empty;
    const many = rnd.boolean();
    for (0..rnd.uintAtMost(usize, if (many) 100 else 6)) |i| {
        const a = try text.draw(arena, rnd, if (many) 20 else 1500);
        try argv.append(arena, a);
        try expect.print(arena, "<{s}>", .{a});
        if (i >= 8) reach.set(.many_args, true);
        if (a.len >= 512) reach.set(.long_arg, true);
    }
    for (spawn_keys, want, was_set) |key, w, *before| {
        const default: ?[]const u8 = if (std.mem.eql(u8, key, "TERM")) "xterm-256color" else if (std.mem.eql(u8, key, "KAJ_PROFILE")) null else sys.getenv(key);
        try expect.print(arena, "{{{s}}}", .{w orelse default orelse "unset"});
        if (w != null) reach.set(if (std.mem.eql(u8, key, "HOME")) .inherited_replaced else if (std.mem.eql(u8, key, "TERM")) .kaj_default_replaced else .set, true);
        if (w == null and before.*) reach.set(.unset_after_set, true);
        before.* = w != null;
    }
    try expect.appendSlice(arena, "pane=9.");

    const spawned = try pty.spawnPty(80, 24, "", argv.items, env[0..env_n], 9, "");
    defer {
        _ = linux.close(spawned.master_fd);
        _ = linux.close(spawned.native_ctrl_fd);
        var status: i32 = 0;
        _ = linux.wait4(spawned.child_pid, &status, 0, null);
    }
    const buf = try arena.alloc(u8, 65536);
    try std.testing.expectEqualStrings(expect.items, readUntil(spawned.master_fd, buf, "pane=9."));
    // A shell takes the last of two entries for a key and getenv the first: there may be one only.
    var path_buf: [40]u8 = undefined;
    const fd: i32 = @intCast(linux.open(try std.fmt.bufPrintSentinel(&path_buf, "/proc/{d}/environ", .{spawned.child_pid}, 0), .{ .CLOEXEC = true }, 0));
    defer _ = linux.close(fd);
    var len: usize = 0;
    while (len < buf.len) {
        const s: isize = @bitCast(linux.read(fd, buf[len..].ptr, buf.len - len));
        if (s <= 0) break;
        len += @intCast(s);
    }
    var seen: [spawn_keys.len]usize = @splat(0);
    var it = std.mem.splitScalar(u8, buf[0..len], 0);
    while (it.next()) |pair| for (spawn_keys, &seen) |key, *k| {
        if (std.mem.eql(u8, ctl_args.envKey(pair), key)) k.* += 1;
    };
    for (want, seen) |w, k| try holds(k <= 1 and (w == null or k == 1), "a variable is in the environment once");
}

test "spawn property: a program gets its whole argv and its own env pairs, and later ones do not" {
    var was_set: [spawn_keys.len]bool = @splat(false);
    try runSwarm(SpawnReach, 60, .{&was_set}, spawnEnvCase);
}

// `kaj ctl window.new` in a Daemon with real programs. The promise: each standalone window
// carries its --class and --title and is no tab (the strip, `status`'s tabs and segel's tab
// group never change for it); it lives exactly as long as its program, or until its window
// is closed; and a --wait caller hears the program's exit code (128+signal when killed),
// once, after it ended, even from one that ignores the hangup.
// Oracle: how each program was told to end. Programs are ended in a random order beside
// each other; a pidfd says when one is dead, so nothing here waits on a clock.
// Replay a failure with KAJ_PROP_SEED=<seed>.
const AloneEnd = enum { exits, signalled, closed, stubborn };
const AloneReach = enum { exits, signalled, closed, stubborn, waited, not_waited, own_class, group_class, no_tabs, beside_tabs, several };

const AloneWin = struct {
    id: u32,
    client: i32,
    wait: bool,
    end: AloneEnd,
    code: u8,
    toplevel: u32,
    pidfd: i32,
};

/// The last string argument sent with `obj`.`opcode` among `msgs`, or null.
fn wlTestString(msgs: []const u8, obj: u32, opcode: u16) ?[]const u8 {
    var off: usize = 0;
    var last: ?[]const u8 = null;
    while (off + 8 <= msgs.len) {
        const w1 = std.mem.readInt(u32, msgs[off + 4 ..][0..4], .little);
        const size: usize = w1 >> 16;
        if (size < 8 or off + size > msgs.len) break;
        if (std.mem.readInt(u32, msgs[off..][0..4], .little) == obj and (w1 & 0xFFFF) == opcode) {
            last = "";
            if (size >= 12) last = msgs[off + 12 ..][0 .. std.mem.readInt(u32, msgs[off + 8 ..][0..4], .little) - 1];
        }
        off += size;
    }
    return last;
}

fn wlTestRead(buf: []u8) []const u8 {
    const s: isize = @bitCast(std.os.linux.recvfrom(lc_peer, buf.ptr, buf.len, std.os.linux.MSG.DONTWAIT, null, null));
    return buf[0..@intCast(@max(s, 0))];
}

fn aloneRead(fd: i32, buf: []u8) ?[]const u8 {
    const s: isize = @bitCast(std.os.linux.read(fd, buf.ptr, buf.len));
    return if (s < 0) null else buf[0..@intCast(s)];
}

fn holds(ok: bool, comptime promise: []const u8) !void {
    if (ok) return;
    std.debug.print("broken: {s}\n", .{promise});
    return error.PromiseBroken;
}

fn aloneCase(d: *kaj_main.Daemon, seg: *LcSegel, lfd: i32, sock: []const u8, rdir: []const u8, rnd: std.Random, reach: *std.EnumArray(AloneReach, bool)) !void {
    const linux = std.os.linux;
    const t = std.testing;
    d.* = .{ .gpa = t.allocator, .listen_fd = lfd, .desktop = .{ .connect_wl = lcConnect, .open_segel = lcOpenSegel } };
    @memcpy(d.rdir_buf[0..rdir.len], rdir);
    d.rdir_len = rdir.len;
    d.life = lifecycle.session_new(true, 0);
    lc_up = true;
    d.reconnectDesktop(1000);
    try holds(d.waylandLive(), "kaj is on the compositor");
    // As segel does. A compositor without it gets the pane's tag for a title instead.
    d.wl.?.tag_mgr_id = 5;
    defer {
        d.wl.?.deinit();
        d.wl = null;
        _ = linux.close(lc_peer);
        lc_peer = -1;
        for (&d.panes) |*p| if (p.used and p.standalone) {
            _ = linux.kill(p.pid, linux.SIG.KILL);
            p.deinit(t.allocator);
        };
    }
    const n_tabs = rnd.uintAtMost(usize, 3);
    for (0..n_tabs) |_| _ = tabs.strip_open(&d.strip, lcNewPane(d, 0).?, 0);
    if (n_tabs > 0) d.strip.active = rnd.uintLessThan(usize, n_tabs);
    reach.set(if (n_tabs == 0) .no_tabs else .beside_tabs, true);
    d.reconcileNow(false);
    _ = seg.take();
    // Nobody answers for segel here, so Kaj means to name its tabs again; that is not the windows' doing.
    d.life = lifecycle.reconcile_done(d.life);
    const strip = d.strip;

    var wins: [4]AloneWin = undefined;
    var n = rnd.intRangeAtMost(usize, 1, wins.len);
    if (n > 1) reach.set(.several, true);
    var reply: [65536]u8 = undefined;
    var wire: [65536]u8 = undefined;
    var got: [512]u8 = undefined;
    for (wins[0..n], 0..) |*w, i| {
        const end = rnd.enumValue(AloneEnd);
        const code = rnd.int(u8);
        const id = d.next_pane_id;
        var script_buf: [96]u8 = undefined;
        const script = switch (end) {
            .stubborn => "trap '' HUP; printf up; read x",
            else => try std.fmt.bufPrint(&script_buf, "printf up; read x; exit {d}", .{code}),
        };
        var name: [2][24]u8 = undefined;
        const class = if (rnd.boolean()) try std.fmt.bufPrint(&name[0], "dev.test.Alone{d}", .{i}) else "";
        const title = try std.fmt.bufPrint(&name[1], "varv: win \"{d}\"", .{i});
        const wait = rnd.boolean();
        const sh = [_][]const u8{ "/bin/sh", "-c", script };
        const head = [_][]const u8{ "window.new", "--class", class, "--title", title, "--wait" };
        var line: [512]u8 = undefined;
        const req = try ctl_args.encode(head[0..if (wait) 6 else 5], &line);
        line[req.len] = ' ';
        const cmd = try ctl_args.encode(&sh, line[req.len + 1 ..]);
        const total = req.len + 1 + cmd.len;
        line[total] = '\n';

        _ = wlTestRead(&wire);
        const c = try testConnectUnix(sock);
        _ = linux.write(c, &line, total + 1);
        d.acceptCtl(&reply, 1000);
        const p = d.findPane(id) orelse return error.NoWindow;
        const toplevel = for (&d.wl.?.wins) |*win| {
            if (win.used and win.pane_id == id) break win.toplevel_id;
        } else return error.NoWindow;
        const sent = wlTestRead(&wire);
        const app_id = wlTestString(sent, toplevel, 3).?;
        if (class.len > 0) try t.expectEqualStrings(class, app_id) else try holds(app_id.len > 0, "a window without --class has the group's app_id");
        reach.set(if (class.len > 0) .own_class else .group_class, true);
        try t.expectEqualStrings(title, wlTestString(sent, toplevel, 2).?);

        if (wait) {
            try holds(aloneRead(c, &got) == null, "--wait is not answered at once");
        } else {
            var want: [64]u8 = undefined;
            try t.expectEqualStrings(try std.fmt.bufPrint(&want, "{{\"ok\":true,\"pane_id\":{d}}}\n", .{id}), aloneRead(c, &got).?);
        }
        reach.set(if (wait) .waited else .not_waited, true);
        const pidfd: isize = @bitCast(linux.pidfd_open(p.pid, 0));
        try holds(pidfd >= 0, "the program runs");
        w.* = .{ .id = id, .client = c, .wait = wait, .end = end, .code = code, .toplevel = toplevel, .pidfd = @intCast(pidfd) };
        // Its traps are set once it says so.
        var screen: [64]u8 = undefined;
        while (!std.mem.startsWith(u8, screen[0..p.readPlainText(0, &screen)], "up")) {
            var pfd = [_]linux.pollfd{.{ .fd = p.pty_master_fd, .events = linux.POLL.IN, .revents = 0 }};
            _ = linux.poll(&pfd, 1, -1);
            var eof = false;
            _ = p.drainPty(0, &eof);
            if (eof) return error.ProgramEndedEarly;
        }
    }

    while (n > 0) {
        d.reapStandalone(0);
        for (wins[0..n]) |w| {
            try holds(d.findPane(w.id) != null, "a window lives while its program does");
            var needle: [64]u8 = undefined;
            const st = d.handleCtlCommand("status", &reply);
            const at = std.mem.indexOf(u8, st, try std.fmt.bufPrint(&needle, "\"tag\":\"kaj-pane-{d}\"", .{w.id})) orelse return error.NotInStatus;
            try holds(at > std.mem.indexOf(u8, st, "\"windows\":[").?, "status lists it under windows");
        }
        const k = rnd.uintLessThan(usize, n);
        const w = wins[k];
        wins[k] = wins[n - 1];
        n -= 1;
        const p = d.findPane(w.id).?;
        _ = wlTestRead(&wire);
        const sig: linux.SIG = if (w.code % 2 == 0) .KILL else .TERM;
        const want_exit: u32 = switch (w.end) {
            .exits => w.code,
            .signalled => 128 + @as(u32, @intFromEnum(sig)),
            .closed => 129,
            .stubborn => 137,
        };
        switch (w.end) {
            .exits => p.writeInput("\n"),
            .signalled => _ = linux.kill(p.pid, sig),
            .closed, .stubborn => {
                wlTestEvent(lc_peer, w.toplevel, 1, &.{});
                d.wl.?.dispatch();
                d.handleWaylandEvents();
                // The window is gone at once, whatever its program does.
                try holds(wlTestString(wlTestRead(&wire), w.toplevel, 0) != null, "a closed window is gone at once");
            },
        }
        var pfd = [_]linux.pollfd{.{ .fd = w.pidfd, .events = linux.POLL.IN, .revents = 0 }};
        if (w.end == .stubborn) {
            d.reapStandalone(p.closing_by_ms - 1);
            try t.expectEqual(@as(usize, 0), linux.poll(&pfd, 1, 0));
            if (w.wait) try holds(aloneRead(w.client, &got) == null, "--wait is not answered before the program ends");
            d.reapStandalone(p.closing_by_ms);
        }
        _ = linux.poll(&pfd, 1, -1);
        d.reapStandalone(0);
        try holds(d.findPane(w.id) == null, "its pane is gone");
        for (&d.wl.?.wins) |*win| try holds(!win.used or win.pane_id != w.id, "its window is gone");
        if (w.wait) {
            var want: [64]u8 = undefined;
            try t.expectEqualStrings(try std.fmt.bufPrint(&want, "{{\"ok\":true,\"pane_id\":{d},\"exit\":{d}}}\n", .{ w.id, want_exit }), aloneRead(w.client, &got).?);
        }
        try t.expectEqualStrings("", aloneRead(w.client, &got).?);
        _ = linux.close(w.client);
        _ = linux.close(w.pidfd);
        switch (w.end) {
            inline else => |e| reach.set(@field(AloneReach, @tagName(e)), true),
        }
        // Nothing about the tabs moved, and segel was not asked to rearrange them.
        try t.expectEqual(strip.count, d.strip.count);
        try t.expectEqual(strip.active, d.strip.active);
        try t.expectEqualSlices(u32, strip.pane_ids[0..strip.count], d.strip.pane_ids[0..d.strip.count]);
        try holds(!d.life.reconcile_due, "no tab reconcile is due");
        try t.expectEqual(@as(usize, 0), seg.take().len);
    }
}

test "window.new property: a standalone window is no tab, lives as long as its program, and --wait hears its exit code" {
    const linux = std.os.linux;
    var tmp = TestDir.init();
    defer tmp.deinit();
    const path = try tmp.path(&lc_segel_path, "segel.sock");
    lc_segel_len = path.len;
    var seg: LcSegel = .{ .lfd = try testListen(path) };
    defer _ = linux.close(seg.lfd);
    var sock_buf: [108]u8 = undefined;
    const sock = try tmp.path(&sock_buf, "ctl.sock");
    const lfd = try testListen(sock);
    defer _ = linux.close(lfd);
    var rdir_buf: [108]u8 = undefined;
    const rdir = try tmp.path(&rdir_buf, "");
    const gpa = std.testing.allocator;
    const d = try gpa.create(kaj_main.Daemon);
    defer gpa.destroy(d);
    try runSwarm(AloneReach, 40, .{ d, &seg, lfd, sock, rdir }, aloneCase);
}

const RespawnReach = enum { backed_off, fell_back, recovered };

fn respawnCase(rand: std.Random, reach: *std.EnumArray(RespawnReach, bool)) !void {
    var g: respawn.Guard = .{};
    var run: u32 = 0; // quick deaths since the last long run
    for (0..rand.intRangeAtMost(usize, 1, 60)) |_| {
        const lived: i64 = if (rand.boolean()) rand.intRangeLessThan(i64, 0, respawn.quick_ms) else rand.intRangeAtMost(i64, respawn.quick_ms, 600_000);
        const act = g.onExit(lived);
        if (lived >= respawn.quick_ms) {
            // A long run is never punished and forgives earlier crashes.
            try std.testing.expect(act == .again and act.again == 0);
            try std.testing.expectEqual(@as(u8, 0), g.quick);
            if (run > 0) reach.set(.recovered, true);
            run = 0;
            continue;
        }
        run += 1;
        switch (act) {
            .fallback => {
                try std.testing.expectEqual(@as(u32, respawn.quick_deaths_max), run);
                reach.set(.fell_back, true);
                run = 0;
            },
            .again => |d| {
                try std.testing.expect(run < respawn.quick_deaths_max);
                try std.testing.expect(d >= respawn.backoff_first_ms and d <= respawn.backoff_max_ms);
                try std.testing.expectEqual(@min(respawn.backoff_first_ms << @intCast(run - 1), respawn.backoff_max_ms), d);
                reach.set(.backed_off, true);
            },
        }
    }
}

test "respawn: pinned names are skal, utkik and jjui; quick deaths back off, then fall back to skal" {
    try runSwarm(RespawnReach, 200, .{}, respawnCase);
    for ([_][]const u8{ "", "skal", "/usr/bin/jjui", "utkik" }) |n| try std.testing.expect(respawn.pinned(n));
    for ([_][]const u8{ "tern", "bash", "jjuix" }) |n| try std.testing.expect(!respawn.pinned(n));
}

// The phone stream (`kaj.sock` phone.sub) on a Daemon with a real tty. The promise: a phone
// that applies every frame it gets (1) sees what a phone connecting now would see, header
// included, as soon as the 2-frame window has room, and (2) has each input typed once, in
// order, and confirmed only after it was typed.
const PhReach = enum { state_only, skipped_publish, slab_swap, window_full, retransmit_unseen, foreign_pane, split_message, pasted, raw, confirmed };

const ph_kinds = [_]struct { name: []const u8, kind: sgtg2.AppKind }{
    .{ .name = "", .kind = .unknown },
    .{ .name = "skal", .kind = .skal },
    .{ .name = "/gnu/store/abc/bin/antigravity", .kind = .agy },
    .{ .name = "claude", .kind = .claude },
    .{ .name = "pi-sci", .kind = .pi },
    .{ .name = "less", .kind = .unknown },
};

const PhPhone = struct {
    fd: i32,
    rows: [16][4096]u8 = undefined,
    row_lens: [16]usize = @splat(0),
    hdr: sgtg2.PhoneDeltaHeader = .{},
    confirmed: u32 = 0,
    unacked: [2]u64 = @splat(0),
    unacked_n: usize = 0,

    /// Take in every frame waiting on the socket; returns how many.
    fn drain(self: *PhPhone, applied: u32) !usize {
        const linux = std.os.linux;
        var buf: [65536]u8 = undefined;
        const rc: isize = @bitCast(linux.read(self.fd, &buf, buf.len));
        if (rc <= 0) return 0;
        const got = buf[0..@intCast(rc)];
        var pos: usize = 0;
        var n: usize = 0;
        while (pos < got.len) : (n += 1) {
            var mh: sgtg2.MsgHeader = undefined;
            @memcpy(std.mem.asBytes(&mh), got[pos..][0..@sizeOf(sgtg2.MsgHeader)]);
            try std.testing.expectEqual(@intFromEnum(sgtg2.KajOp.phone_delta), mh.opcode);
            const frame = got[pos + @sizeOf(sgtg2.MsgHeader) ..][0..mh.payload_len];
            pos += @sizeOf(sgtg2.MsgHeader) + frame.len;
            try std.testing.expect(mh.req_id >= self.confirmed and mh.req_id <= applied);
            self.confirmed = @intCast(mh.req_id);
            const h = try sgtg2.readPhoneHeader(frame);
            try std.testing.expect(h.gen > self.hdr.gen);
            self.hdr = h;
            try std.testing.expect(self.unacked_n < 2);
            self.unacked[self.unacked_n] = h.gen;
            self.unacked_n += 1;
            try self.takeRows(frame);
        }
        return n;
    }

    fn takeRows(self: *PhPhone, frame: []const u8) !void {
        var p: usize = sgtg2.PHONE_HEADER_LEN;
        const h = try sgtg2.readPhoneHeader(frame);
        for (0..h.changed_rows) |_| {
            const start = p;
            const row = std.mem.readInt(u16, frame[p..][0..2], .little);
            const runs = std.mem.readInt(u16, frame[p + 2 ..][0..2], .little);
            p += 4;
            for (0..runs) |_| p += 12 + @as(usize, std.mem.readInt(u16, frame[p + 10 ..][0..2], .little));
            self.row_lens[row] = p - start;
            @memcpy(self.rows[row][0 .. p - start], frame[start..p]);
        }
        try std.testing.expectEqual(frame.len, p);
    }

    fn ackOldest(self: *PhPhone) !void {
        if (self.unacked_n == 0) return;
        try sgtg2.sendMsgWithFds(self.fd, .{ .opcode = @intFromEnum(sgtg2.KajOp.phone_sub), .payload_len = 0, .req_id = self.unacked[0] }, &.{}, &.{});
        self.unacked[0] = self.unacked[1];
        self.unacked_n -= 1;
    }

    fn expectSees(self: *const PhPhone, slab: *const sgtg2.Sgtg2Slab, want: phone.PaneState) !void {
        var fresh: phone.PhoneClient = .{ .pane_id = self.hdr.pane_id };
        fresh.onPaneUpdated(1, @splat(0), true);
        var buf: [32768]u8 = undefined;
        const frame = fresh.buildNextFrame(slab, .{}, &buf) orelse return error.TestUnexpectedResult;
        var now: PhPhone = .{ .fd = -1 };
        try now.takeRows(frame);
        const h = try sgtg2.readPhoneHeader(frame);
        for (0..h.rows) |r| try std.testing.expectEqualSlices(u8, now.rows[r][0..now.row_lens[r]], self.rows[r][0..self.row_lens[r]]);
        try std.testing.expectEqual(h.cursor_x, self.hdr.cursor_x);
        try std.testing.expectEqual(h.cursor_y, self.hdr.cursor_y);
        const f = self.hdr.flags;
        try std.testing.expectEqual((h.flags & sgtg2.PHONE_FLAG_CURSOR_VIS) != 0, (f & sgtg2.PHONE_FLAG_CURSOR_VIS) != 0);
        try std.testing.expectEqual(want.alt_screen, (f & 0x10) != 0);
        try std.testing.expectEqual(want.predict_echo_ok, (f & 0x20) != 0);
        try std.testing.expectEqual(want.has_structured_val, (f & 0x08) != 0);
        try std.testing.expectEqual(@intFromEnum(want.app_kind), self.hdr.app_kind);
    }
};

/// The program's end of a tty nobody runs in: what is typed into the pane, byte for byte.
const PhTty = struct {
    fd: i32,

    fn open(master: i32) !PhTty {
        const linux = std.os.linux;
        var unlock: c_int = 0;
        _ = linux.ioctl(master, 0x40045431, @intFromPtr(&unlock)); // TIOCSPTLCK
        const rc: isize = @bitCast(linux.ioctl(master, 0x5441, 0o402)); // TIOCGPTPEER, O_RDWR | O_NOCTTY
        if (rc < 0) return error.OpenPtsFailed;
        return .{ .fd = @intCast(rc) };
    }

    fn setModes(self: PhTty, icanon: bool, echo: bool) !void {
        const linux = std.os.linux;
        var t: linux.termios = undefined;
        if (linux.tcgetattr(self.fd, &t) != 0) return error.TcgetattrFailed;
        t.iflag = .{};
        t.lflag = .{ .ICANON = icanon, .ECHO = echo };
        t.cc[@intFromEnum(linux.V.MIN)] = 0;
        t.cc[@intFromEnum(linux.V.TIME)] = 0;
        if (linux.tcsetattr(self.fd, .NOW, &t) != 0) return error.TcsetattrFailed;
    }

    /// Reads until `len` bytes came. The kernel hands typed bytes over from a worker of its
    /// own, so an extra one may show up only in a later read.
    fn typed(self: PhTty, out: []u8, len: usize) []const u8 {
        var n: usize = 0;
        while (n < len) {
            var pfd = [_]std.os.linux.pollfd{.{ .fd = self.fd, .events = std.os.linux.POLL.IN, .revents = 0 }};
            _ = std.os.linux.poll(&pfd, 1, 5000);
            const rc: isize = @bitCast(std.os.linux.read(self.fd, out[n..].ptr, out.len - n));
            if (rc <= 0) break;
            n += @intCast(rc);
        }
        return out[0..n];
    }
};

fn phoneStreamCase(gpa: std.mem.Allocator, d: *kaj_main.Daemon, r: std.Random, reach: *std.EnumArray(PhReach, bool)) !void {
    const linux = std.os.linux;
    const expect = std.testing.expect;
    d.* = .{ .gpa = gpa };
    const p = &d.panes[0];
    const cols = r.intRangeAtMost(u16, 20, 60);
    try p.initPtyVt(gpa, 7, cols, r.intRangeAtMost(u16, 2, 8));
    defer p.deinit(gpa);
    // A program that draws the pane itself hands over a slab with its own generations.
    const native = &d.panes[1];
    try native.initPtyVt(gpa, 8, cols, p.rows);
    defer native.deinit(gpa);
    const own_slab = p.slab_ro;
    defer p.slab_ro = own_slab;
    const m_rc: isize = @bitCast(linux.openat(linux.AT.FDCWD, "/dev/ptmx", .{ .ACCMODE = .RDWR, .NOCTTY = true, .CLOEXEC = true, .NONBLOCK = true }, 0));
    if (m_rc < 0) return error.OpenPtmxFailed;
    p.pty_master_fd = @intCast(m_rc);
    const tty = try PhTty.open(p.pty_master_fd);
    defer _ = linux.close(tty.fd);
    var icanon = r.boolean();
    var echo = r.boolean();
    try tty.setModes(icanon, echo);
    var want: phone.PaneState = .{ .predict_echo_ok = icanon and echo };
    var paste_mode = false;
    var now_ms: i64 = 1;
    _ = p.publishIfDue(now_ms);
    _ = native.publishIfDue(now_ms);

    const sv = try pty.nativeSocketpair();
    for (sv) |fd| {
        const fl = linux.fcntl(fd, linux.F.GETFL, 0);
        _ = linux.fcntl(fd, linux.F.SETFL, fl | @as(u32, @bitCast(linux.O{ .NONBLOCK = true })));
    }
    defer _ = linux.close(sv[1]);
    try expect(d.addPhoneSubscriber(sv[0], 7));
    const sub = &d.phone_subs[0];
    defer if (sub.used) {
        _ = linux.close(sv[0]);
    };
    var ph: PhPhone = .{ .fd = sv[1] };
    var applied: u32 = 0;
    try expect(try ph.drain(applied) == 1);
    try ph.expectSees(p.slab_ro.?, want);

    const Op = enum { draw, alt, kind, termios, structured, swap, paste_mode, input, raw_input, ack };
    var weights: [std.enums.values(Op).len]u8 = undefined;
    for (&weights) |*w| w.* = if (r.uintLessThan(u8, 4) == 0) 0 else r.intRangeAtMost(u8, 1, 10);
    weights[@intFromEnum(Op.ack)] += 1;
    const steps = ([_]usize{ 4, 30, 150 })[r.uintLessThan(usize, 3)];
    for (0..steps) |_| {
        now_ms += 1000;
        const before = p.slab_ro.?;
        const before_gen = @atomicLoad(u64, &before.hdr.pub_gen, .acquire);
        const kept = ph.unacked_n;
        const op: Op = @enumFromInt(r.weightedIndex(u8, &weights));
        switch (op) {
            .draw => for (0..r.intRangeAtMost(usize, 1, 3)) |_| {
                const target = if (p.slab_ro == own_slab) p else native;
                var out: [96]u8 = undefined;
                target.feedVt(switch (r.uintLessThan(u8, 5)) {
                    0 => "\x1b[2J",
                    1 => "\r\nλ",
                    2 => if (r.boolean()) "\x1b[?25l" else "\x1b[?25h",
                    else => try std.fmt.bufPrint(&out, "\x1b[{d};{d}H\x1b[3{d}m{d}", .{ r.intRangeAtMost(u16, 1, p.rows), r.intRangeAtMost(u16, 1, cols), r.uintLessThan(u8, 8), r.int(u16) }),
                }, now_ms);
                _ = target.publishIfDue(now_ms);
            },
            .alt => {
                want.alt_screen = !want.alt_screen;
                p.feedVt(if (want.alt_screen) "\x1b[?1049h" else "\x1b[?1049l", now_ms);
                _ = p.publishIfDue(now_ms);
            },
            .kind => {
                const k = ph_kinds[r.uintLessThan(usize, ph_kinds.len)];
                p.resume_rec = osc7577.recordFromArgv(&.{k.name}, "");
                want.app_kind = k.kind;
            },
            .termios => {
                icanon = r.boolean();
                echo = r.boolean();
                try tty.setModes(icanon, echo);
            },
            .structured => {
                want.has_structured_val = !want.has_structured_val;
                if (p.last_value_edn) |v| gpa.free(v);
                p.last_value_edn = if (want.has_structured_val) try gpa.dupe(u8, "[]") else null;
            },
            .swap => {
                p.slab_ro = if (p.slab_ro == own_slab) native.slab_ro else own_slab;
                reach.set(.slab_swap, true);
            },
            .paste_mode => {
                paste_mode = !paste_mode;
                p.feedVt(if (paste_mode) "\x1b[?2004h" else "\x1b[?2004l", now_ms);
            },
            .ack => for (0..r.intRangeAtMost(usize, 1, 2)) |_| {
                try ph.ackOldest();
                d.handlePhoneSubInput(sub);
                _ = try ph.drain(applied);
            },
            .raw_input, .input => {
                try tty.setModes(false, false);
                var text: [4071]u8 = undefined;
                const len = ([_]usize{ 0, 1, 1, 20, text.len })[r.uintLessThan(usize, 5)];
                for (text[0..len]) |*c| c.* = r.intRangeAtMost(u8, 'a', 'z');
                var msg: [4096]u8 = undefined;
                var mh: sgtg2.MsgHeader = .{ .opcode = @intFromEnum(sgtg2.KajOp.phone_input), .payload_len = undefined, .req_id = 0 };
                var body: usize = @sizeOf(sgtg2.MsgHeader);
                var types = true;
                var pastes = false;
                var retransmit = false;
                if (op == .input) {
                    mh.req_id = 1;
                    const next: u32 = applied +| ([_]u32{ 1, 1, 1, 9, 1 << 31 })[r.uintLessThan(usize, 5)];
                    const seq = if (r.uintLessThan(u8, 3) == 0) r.uintAtMost(u32, applied) else next;
                    const pane: u16 = if (r.uintLessThan(u8, 5) == 0) 8 else 7;
                    const cut = len > 0 and r.uintLessThan(u8, 8) == 0; // claims more bytes than it brings
                    pastes = r.boolean();
                    std.mem.writeInt(u16, msg[body..][0..2], pane, .little);
                    std.mem.writeInt(u32, msg[body + 2 ..][0..4], seq, .little);
                    msg[body + 6] = @intFromBool(pastes);
                    std.mem.writeInt(u16, msg[body + 7 ..][0..2], @intCast(len + @intFromBool(cut)), .little);
                    body += 9;
                    types = pane == 7 and !cut and seq > applied;
                    retransmit = pane == 7 and !cut and seq <= applied;
                    if (pane != 7) reach.set(.foreign_pane, true);
                    if (types) applied = seq;
                } else reach.set(.raw, true);
                @memcpy(msg[body..][0..len], text[0..len]);
                mh.payload_len = @intCast(body + len - @sizeOf(sgtg2.MsgHeader));
                @memcpy(msg[0..@sizeOf(sgtg2.MsgHeader)], std.mem.asBytes(&mh));
                const total = body + len;
                const split = if (r.boolean()) r.uintLessThan(usize, total) else 0;
                if (split > 0) {
                    try expect(linux.write(ph.fd, &msg, split) == split);
                    d.handlePhoneSubInput(sub);
                    reach.set(.split_message, true);
                }
                try expect(linux.write(ph.fd, msg[split..].ptr, total - split) == total - split);
                d.handlePhoneSubInput(sub);

                const wrapped = types and pastes and paste_mode and len > 0;
                if (wrapped) reach.set(.pasted, true);
                var exp_buf: [8192]u8 = undefined;
                const exp = try std.fmt.bufPrint(&exp_buf, "{s}{s}{s}", .{ if (wrapped) "\x1b[200~" else "", if (types) text[0..len] else "", if (wrapped) "\x1b[201~" else "" });
                var got_buf: [8192]u8 = undefined;
                try std.testing.expectEqualStrings(exp, tty.typed(&got_buf, exp.len));
                try tty.setModes(icanon, echo);
                want.predict_echo_ok = false;
                const seen = try ph.drain(applied);
                if (retransmit and kept == 0 and applied > 0) {
                    if (ph.confirmed < applied) return error.RetransmitNotConfirmed;
                    if (seen > 0) reach.set(.retransmit_unseen, true);
                }
            },
        }
        want.predict_echo_ok = icanon and echo and !want.alt_screen;
        const room = ph.unacked_n < 2;
        if (!room) reach.set(.window_full, true);
        const was_state = ph.hdr;
        d.streamPhoneSubs();
        const frames = try ph.drain(applied);
        try expect(sub.used);
        if (room) try ph.expectSees(p.slab_ro.?, want);
        const gen = @atomicLoad(u64, &p.slab_ro.?.hdr.pub_gen, .acquire);
        if (p.slab_ro.? == before and gen > before_gen + 1) reach.set(.skipped_publish, true);
        if (frames > 0 and p.slab_ro.? == before and gen == before_gen and ph.hdr.app_kind != was_state.app_kind) reach.set(.state_only, true);
        if (ph.confirmed > 0 and ph.confirmed == applied) reach.set(.confirmed, true);
    }
    // Nothing more was typed than what was read above.
    try tty.setModes(false, false);
    p.writeInput("!");
    var rest: [64]u8 = undefined;
    try std.testing.expectEqualStrings("!", tty.typed(&rest, 1));
}

test "phone stream property: a phone sees what the pane shows, and its input is typed once and confirmed" {
    const gpa = std.testing.allocator;
    const d = try gpa.create(kaj_main.Daemon);
    defer gpa.destroy(d);
    try runSwarm(PhReach, 200, .{ gpa, d }, phoneStreamCase);
}

test "phone app kind of processes as /proc describes them" {
    const cases = [_]struct { cmdline: []const u8, comm: []const u8, want: sgtg2.AppKind }{
        .{ .cmdline = "skal\x00-cp\x00/x/src\x00", .comm = "bb\n", .want = .skal },
        .{ .cmdline = "/home/u/.local/bin/agy\x00", .comm = "agy\n", .want = .agy },
        .{ .cmdline = "antigravity\x00", .comm = "antigravity\n", .want = .agy },
        // claude's foreign binary under the loader
        .{ .cmdline = "/gnu/store/g/lib/ld-linux-aarch64.so.1\x00--argv0\x00claude\x00/x/claude\x00", .comm = "ld-linux-aarch6\n", .want = .claude },
        .{ .cmdline = "claude-code\x00", .comm = "node\n", .want = .claude },
        .{ .cmdline = "pi-sci\x00", .comm = "node\n", .want = .pi },
        .{ .cmdline = "tern\x00a.zig\x00", .comm = "tern\n", .want = .tern },
        .{ .cmdline = "jjui\x00", .comm = "jjui\n", .want = .jjui },
        .{ .cmdline = "/bin/sh\x00/x/bin/varv\x00", .comm = "varv\n", .want = .varv },
        .{ .cmdline = "vi\x00", .comm = "nvim\n", .want = .nvim },
        .{ .cmdline = "-bash\x00", .comm = "bash\n", .want = .shell },
        .{ .cmdline = "/usr/bin/ninja\x00", .comm = "ninja\n", .want = .build },
        .{ .cmdline = "", .comm = "cargo\n", .want = .build },
        .{ .cmdline = "ternary\x00", .comm = "ternary\n", .want = .unknown },
        .{ .cmdline = "ld-linux-aarch64.so.1\x00", .comm = "", .want = .unknown },
        .{ .cmdline = "", .comm = "", .want = .unknown },
    };
    for (cases) |c| try std.testing.expectEqual(c.want, phone.appKindOfProcess(c.cmdline, c.comm));
}

test "phone app kind follows the tty's foreground job, and a report holds while its program is in front" {
    const gpa = std.testing.allocator;
    const p = try gpa.create(vt_pane.Pane);
    defer gpa.destroy(p);
    try p.initPtyVt(gpa, 9, 80, 24);
    defer p.deinit(gpa);
    const script = "set -m; echo front1; read x; sh -c 'exec -a tern sh -c \"echo job; read x\"'; echo front2; read x";
    try p.spawnPty("", &.{ "/bin/sh", "-c", "exec -a skal sh -c \"$1\"", "sh", script }, &.{});
    defer {
        pty.sendHup(p.pid);
        var st: i32 = 0;
        _ = std.os.linux.wait4(p.pid, &st, 0, null);
        p.pid = 0;
    }
    var out: [256]u8 = undefined;
    _ = readUntil(p.pty_master_fd, &out, "front1");
    try std.testing.expectEqual(sgtg2.AppKind.skal, p.phoneState().app_kind);
    try std.testing.expect(p.phoneState().predict_echo_ok);
    p.resume_rec = osc7577.recordFromArgv(&.{"agy"}, "");
    p.resume_rec.pid = p.pid;
    try std.testing.expectEqual(sgtg2.AppKind.agy, p.phoneState().app_kind);
    p.writeInput("\n");
    _ = readUntil(p.pty_master_fd, &out, "job");
    try std.testing.expectEqual(sgtg2.AppKind.tern, p.phoneState().app_kind);
    p.writeInput("\n");
    _ = readUntil(p.pty_master_fd, &out, "front2");
    try std.testing.expectEqual(sgtg2.AppKind.agy, p.phoneState().app_kind);
}
