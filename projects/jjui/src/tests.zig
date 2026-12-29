//! Property-based, parser/codec boundary, and scheduler wakeup tests for jjui (Malm + Zig).
const std = @import("std");
const sched_core = @import("sched_core_malm");
const nav_core = @import("nav_core_malm");
const layout_core = @import("layout_core_malm");
const op_core = @import("op_core_malm");
const parser_core = @import("parser_core_malm");
const keymap_core = @import("keymap_core_malm");
const config = @import("config.zig");
const jj = @import("jj.zig");
const parser = @import("parser.zig");
const screen_mod = @import("screen.zig");
const osc7577 = @import("osc7577.zig");

test "property: sched_core guarantees 0 Hz infinite sleep whenever idle or unfocused" {
    var prng = std.Random.DefaultPrng.init(0x7711_0001);
    const r = prng.random();
    var reached = std.EnumSet(enum { immediate, timed_flash, timed_refresh, infinite_idle, infinite_unfocused, suspended }).empty;

    for (0..500) |_| {
        const dirty = r.boolean();
        const has_flash = r.boolean();
        const flash_rem: i32 = r.intRangeAtMost(i32, -100, 5000);
        const auto_sec: u32 = if (r.boolean()) 0 else r.intRangeAtMost(u32, 1, 60);
        const refresh_rem: i32 = r.intRangeAtMost(i32, -100, 60000);
        const focused = r.boolean();
        const suspended = r.boolean();

        const plan = sched_core.plan_wait(dirty, has_flash, flash_rem, auto_sec, refresh_rem, focused, suspended);

        if (dirty) {
            try std.testing.expectEqual(sched_core.WaitKind.immediate, plan.kind);
            try std.testing.expectEqual(@as(i32, 0), plan.timeout_ms);
            reached.insert(.immediate);
        } else if (suspended) {
            try std.testing.expectEqual(sched_core.WaitKind.infinite, plan.kind);
            try std.testing.expectEqual(@as(i32, -1), plan.timeout_ms);
            reached.insert(.suspended);
        } else if (!has_flash and (!focused or auto_sec == 0)) {
            try std.testing.expectEqual(sched_core.WaitKind.infinite, plan.kind);
            try std.testing.expectEqual(@as(i32, -1), plan.timeout_ms);
            if (!focused and auto_sec > 0) reached.insert(.infinite_unfocused) else reached.insert(.infinite_idle);
        } else {
            try std.testing.expectEqual(sched_core.WaitKind.timed, plan.kind);
            try std.testing.expect(plan.timeout_ms > 0);
            if (has_flash) reached.insert(.timed_flash) else reached.insert(.timed_refresh);
        }
    }
    try std.testing.expectEqual(@as(usize, 6), reached.count());
}

test "property: sched_core focus-refresh fires only on clean focus-gain edge respecting cooldown" {
    var prng = std.Random.DefaultPrng.init(0x7711_0004);
    const r = prng.random();
    var reached = std.EnumSet(enum {
        refresh,
        disabled,
        already_focused,
        focus_out,
        suspended,
        child_running,
        busy_overlay,
        non_revisions,
        throttled,
    }).empty;

    for (0..1000) |_| {
        const enabled = r.boolean();
        const was_focused = r.boolean();
        const focused = r.boolean();
        const suspended = r.boolean();
        const child_running = r.boolean();
        const busy_overlay = r.boolean();
        const in_revisions = r.boolean();
        const min_ms: u64 = r.intRangeAtMost(u64, 0, 500);
        const elapsed_ms: u64 = r.intRangeAtMost(u64, 0, 1000);

        const got = sched_core.should_refresh_on_focus(
            enabled,
            was_focused,
            focused,
            suspended,
            child_running,
            busy_overlay,
            in_revisions,
            elapsed_ms,
            min_ms,
        );
        const expected = enabled and !was_focused and focused and !suspended and !child_running and !busy_overlay and in_revisions and elapsed_ms >= min_ms;
        try std.testing.expectEqual(expected, got);

        if (got) {
            reached.insert(.refresh);
        } else if (!enabled) {
            reached.insert(.disabled);
        } else if (was_focused) {
            reached.insert(.already_focused);
        } else if (!focused) {
            reached.insert(.focus_out);
        } else if (suspended) {
            reached.insert(.suspended);
        } else if (child_running) {
            reached.insert(.child_running);
        } else if (busy_overlay) {
            reached.insert(.busy_overlay);
        } else if (!in_revisions) {
            reached.insert(.non_revisions);
        } else {
            reached.insert(.throttled);
        }
    }
    try std.testing.expectEqual(@as(usize, 9), reached.count());
}

test "property: layout_core auto placement and non-overlapping bounds across terminal sizes" {
    var prng = std.Random.DefaultPrng.init(0x7711_0002);
    const r = prng.random();
    var reached = std.EnumSet(enum { right_split, bottom_split, hidden, narrow_fallback }).empty;

    // Explicit oracle sizes: 100x30 -> right, 40x80 -> bottom
    try std.testing.expectEqual(layout_core.ResolvedSplit.right, layout_core.resolve_preview_pos(.auto, true, 100, 30));
    try std.testing.expectEqual(layout_core.ResolvedSplit.bottom, layout_core.resolve_preview_pos(.auto, true, 40, 80));

    for (0..400) |_| {
        const cols: u16 = r.intRangeAtMost(u16, 1, 300);
        const rows: u16 = r.intRangeAtMost(u16, 1, 120);
        const vis = r.boolean();
        const pos_raw = r.intRangeAtMost(u8, 0, 2);
        const cfg_pos: layout_core.PreviewPos = @fromBackingInt(@intCast(pos_raw));
        const pct: u16 = r.intRangeAtMost(u16, 10, 95);
        const top_h: u16 = r.intRangeAtMost(u16, 0, 2);
        const st_h: u16 = r.intRangeAtMost(u16, 1, 5);

        const resolved = layout_core.resolve_preview_pos(cfg_pos, vis, cols, rows);
        const lay = layout_core.compute_layout(cols, rows, resolved, pct, top_h, st_h);

        try std.testing.expect(@as(u32, lay.main.x) + lay.main.w <= cols);
        try std.testing.expect(@as(u32, lay.main.y) + lay.main.h <= rows);
        try std.testing.expect(@as(u32, lay.preview.x) + lay.preview.w <= cols);
        try std.testing.expect(@as(u32, lay.preview.y) + lay.preview.h <= rows);

        if (!vis) {
            reached.insert(.hidden);
        } else if (lay.split == .right) {
            try std.testing.expectEqual(@as(u16, 1), lay.sep.w);
            try std.testing.expectEqual(lay.main.x + lay.main.w, lay.sep.x);
            try std.testing.expectEqual(lay.sep.x + 1, lay.preview.x);
            reached.insert(.right_split);
        } else if (lay.split == .bottom) {
            try std.testing.expectEqual(@as(u16, 1), lay.sep.h);
            try std.testing.expectEqual(lay.main.y + lay.main.h, lay.sep.y);
            try std.testing.expectEqual(lay.sep.y + 1, lay.preview.y);
            reached.insert(.bottom_split);
        } else {
            reached.insert(.narrow_fallback);
        }
    }
    try std.testing.expectEqual(@as(usize, 4), reached.count());
}

test "property: nav_core cursor, scroll, and search-next/prev stay strictly in bounds" {
    var prng = std.Random.DefaultPrng.init(0x7711_0003);
    const r = prng.random();
    var reached = std.EnumSet(enum { empty, wrap_next, wrap_prev, scroll_stays }).empty;

    for (0..400) |_| {
        const count: u32 = if (r.intRangeAtMost(u8, 0, 10) == 0) 0 else r.intRangeAtMost(u32, 1, 500);
        const cur: u32 = r.intRangeAtMost(u32, 0, 600);
        const u = nav_core.move_up(count, cur);
        const d = nav_core.move_down(count, cur);
        const sn = nav_core.search_next(count, cur);
        const sp = nav_core.search_prev(count, cur);

        if (count == 0) {
            try std.testing.expectEqual(@as(u32, 0), u);
            try std.testing.expectEqual(@as(u32, 0), d);
            try std.testing.expectEqual(@as(u32, 0), sn);
            try std.testing.expectEqual(@as(u32, 0), sp);
            reached.insert(.empty);
        } else {
            try std.testing.expect(u < count);
            try std.testing.expect(d < count);
            try std.testing.expect(sn < count);
            try std.testing.expect(sp < count);
            if (cur >= count - 1 and sn == 0) reached.insert(.wrap_next);
            if (cur == 0 and sp == count - 1) reached.insert(.wrap_prev);
        }
    }
    // Moving up inside viewport keeps scroll stable (inline describe long test invariant).
    const s = nav_core.ensure_span_visible(20, 38, 39, 25, 45);
    try std.testing.expectEqual(@as(u32, 20), s);
    reached.insert(.scroll_stays);
    try std.testing.expectEqual(@as(usize, 4), reached.count());
}

test "codec: jj _PREFIX log parser handles 3..8 fields, working copy, elided, and ANSI" {
    const alloc = std.testing.allocator;
    const sample =
        "@  _PREFIX:abcdefgh_PREFIX:12345678_PREFIX:false_PREFIX:false_PREFIX:true_PREFIX:false_PREFIX:true \x1b[1;35ma\x1b[0mbcdefgh 2026-12-29 initial\n" ++
        "│  second line\n" ++
        "~  (elided revisions)\n" ++
        "◆  _PREFIX:zzzzzzzz_PREFIX:00000000_PREFIX:false_PREFIX:false_PREFIX:false_PREFIX:true_PREFIX:true zzzzzzzz root()\n";

    var rows = try parser.parseLogOutput(alloc, sample);
    defer {
        for (rows.items) |*row| row.deinit(alloc);
        rows.deinit(alloc);
    }

    try std.testing.expectEqual(@as(usize, 2), rows.items.len);
    try std.testing.expectEqualStrings("abcdefgh", rows.items[0].commit.change_id);
    try std.testing.expectEqualStrings("12345678", rows.items[0].commit.commit_id);
    try std.testing.expect(rows.items[0].commit.is_working_copy);
    try std.testing.expect(rows.items[0].commit.is_empty);
    try std.testing.expectEqual(@as(usize, 3), rows.items[0].lines.items.len);
    try std.testing.expectEqual(@as(usize, 2), rows.items[0].insertBeforeElidedIdx());
    try std.testing.expect(rows.items[0].lines.items[2].is_elided);

    try std.testing.expectEqualStrings("zzzzzzzz", rows.items[1].commit.change_id);
    try std.testing.expect(rows.items[1].commit.is_root);
}

test "codec: oplog parser recognizes 12-char lowercase hex op IDs via Malm" {
    const alloc = std.testing.allocator;
    const sample =
        "@  \x1b[34m0123456789ab\x1b[0m engstrand 2026-12-29\n" ++
        "│  args: jj commit -m 'hello'\n" ++
        "○  \x1b[34mfedcba987654\x1b[0m engstrand 2026-12-29\n" ++
        "│  args: jj git init\n";
    var rows = try parser.parseOpLogOutput(alloc, sample);
    defer {
        for (rows.items) |*r| r.deinit(alloc);
        rows.deinit(alloc);
    }
    try std.testing.expectEqual(@as(usize, 2), rows.items.len);
    try std.testing.expectEqualStrings("0123456789ab", rows.items[0].op_id);
    try std.testing.expectEqual(@as(usize, 2), rows.items[0].lines.items.len);
    try std.testing.expectEqualStrings("fedcba987654", rows.items[1].op_id);
}

test "codec: screen expands tabs to 8-col stops and highlights quick search across ANSI style boundaries" {
    const alloc = std.testing.allocator;
    var scr = try screen_mod.Screen.init(alloc, 40, 4);
    defer scr.deinit();

    // Tab indentation (scenario_tab_diff_test.go)
    _ = scr.writeAnsi(0, 0, 40, "\tindented line", .{}, null, 0, "");
    for (0..8) |c| try std.testing.expectEqual(@as(u21, ' '), scr.cells[c].cp);
    try std.testing.expectEqual(@as(u21, 'i'), scr.cells[8].cp);

    // Quick search across ANSI style boundary (scenario_quick_search_style_boundary_test.go)
    _ = scr.writeAnsi(0, 1, 40, "x \x1b[1;35mab\x1b[0m\x1b[2mcdefgh\x1b[0m y", .{}, null, 0, "abcdefgh");
    const row1 = scr.cells[40..80];
    for (2..10) |c| {
        try std.testing.expect(row1[c].style.inverse);
    }
    try std.testing.expect(!row1[1].style.inverse);
    try std.testing.expect(!row1[10].style.inverse);
}

test "codec: config.toml parser reads preview, revisions, ui, and color tokens" {
    const alloc = std.testing.allocator;
    var cfg = try config.Config.initDefault(alloc);
    defer cfg.deinit();

    try std.testing.expect(cfg.refresh_on_focus);
    cfg.parseToml(
        \\[revisions]
        \\revset = "connected(log)"
        \\log_batch_size = 20
        \\[preview]
        \\show_at_start = true
        \\position = "auto"
        \\revision_command = ["jjui-show-fancy", "$change_id"]
        \\[ui]
        \\auto_refresh_interval = 0
        \\refresh_on_focus = false
        \\[ui.colors]
        \\"status title" = { fg = "#123456", bg = "#654321", bold = true }
    );
    try std.testing.expectEqualStrings("connected(log)", cfg.revset);
    try std.testing.expectEqual(@as(u32, 20), cfg.log_batch_size);
    try std.testing.expect(cfg.preview_show_at_start);
    try std.testing.expect(!cfg.refresh_on_focus);
    try std.testing.expectEqual(layout_core.PreviewPos.auto, cfg.preview_pos);
    try std.testing.expectEqual(@as(usize, 2), cfg.revision_cmd.items.len);
    try std.testing.expectEqualStrings("jjui-show-fancy", cfg.revision_cmd.items[0]);
    try std.testing.expectEqual(@as(u8, 0x12), cfg.status_title.fg.?.r);
    try std.testing.expectEqual(@as(u8, 0x65), cfg.status_title.bg.?.r);
    try std.testing.expect(cfg.status_title.bold.?);
}

test "codec: jj file and exact bookmark escaping" {
    const alloc = std.testing.allocator;
    const f1 = try jj.escapeFileName(alloc, "a/b \"c\".txt");
    defer alloc.free(f1);
    try std.testing.expectEqualStrings("file:\"a/b \\\"c\\\".txt\"", f1);

    const d1 = try jj.escapeFileName(alloc, "dir/");
    defer alloc.free(d1);
    try std.testing.expectEqualStrings("root:\"dir/\"", d1);

    const b1 = try jj.escapeExact(alloc, "1.3.63-+-json-length-fix");
    defer alloc.free(b1);
    try std.testing.expectEqualStrings("exact:\"1.3.63-+-json-length-fix\"", b1);
}

test "codec: git push bookmarks parser classifies local, remote, deleted, and ignores remote-only" {
    const alloc = std.testing.allocator;
    const sample =
        "ahead-bm\t.\ttrue\tfalse\tfalse\tfalse\t8a357299\tcommit 2; with semi\n" ++
        "ahead-bm\tgit\ttrue\ttrue\tfalse\ttrue\t8a357299\tcommit 2; with semi\n" ++
        "ahead-bm\torigin\ttrue\ttrue\tfalse\tfalse\t9f9179cc\tcommit 1\n" ++
        "deleted-bm\t.\tfalse\tfalse\tfalse\tfalse\t\t\n" ++
        "deleted-bm\torigin\ttrue\ttrue\tfalse\tfalse\t9f9179cc\tcommit 1\n" ++
        "\"1.3.63-+-fix\"\t.\ttrue\tfalse\tfalse\ttrue\tabcdef12\tspecial name\n" ++
        "remote-only\torigin\ttrue\tfalse\tfalse\tfalse\t9f9179cc\tcommit 1\n" ++
        "synced-bm\t.\ttrue\tfalse\tfalse\ttrue\t9f9179cc\tcommit 1\n" ++
        "synced-bm\torigin\ttrue\ttrue\tfalse\ttrue\t9f9179cc\tcommit 1\n";

    var items = try parser.parseGitPushBookmarksOutput(alloc, sample);
    defer {
        for (items.items) |*b| b.deinit(alloc);
        items.deinit(alloc);
    }

    try std.testing.expectEqual(@as(usize, 4), items.items.len);
    try std.testing.expectEqualStrings("ahead-bm", items.items[0].name);
    try std.testing.expectEqualStrings("8a357299", items.items[0].commit_id);
    try std.testing.expectEqualStrings("commit 2; with semi", items.items[0].description);
    try std.testing.expectEqualStrings("ahead", items.items[0].statusForRemote("origin"));
    try std.testing.expectEqualStrings("new", items.items[0].statusForRemote("upstream"));

    try std.testing.expectEqualStrings("deleted-bm", items.items[1].name);
    try std.testing.expect(!items.items[1].present);
    try std.testing.expectEqualStrings("deleted", items.items[1].statusForRemote("origin"));

    try std.testing.expectEqualStrings("1.3.63-+-fix", items.items[2].name);
    try std.testing.expectEqualStrings("new", items.items[2].statusForRemote("origin"));

    try std.testing.expectEqualStrings("synced-bm", items.items[3].name);
    try std.testing.expectEqualStrings("synced", items.items[3].statusForRemote("origin"));
}

test "invariants: keymap_core blocks preview scroll and F1 under diff and blocks rev-new in dialogs" {
    // Ctrl+N in diff -> noop (never preview_scroll_down)
    try std.testing.expectEqual(
        keymap_core.ActionId.noop,
        keymap_core.dispatch_key(.char, 'n', true, false, .diff, .none, false, true, false),
    );
    // Ctrl+N in revisions with preview visible -> preview_scroll_down
    try std.testing.expectEqual(
        keymap_core.ActionId.preview_scroll_down,
        keymap_core.dispatch_key(.char, 'n', true, false, .revisions, .none, false, true, false),
    );
    // Ctrl+N in details with preview visible -> preview_scroll_down
    try std.testing.expectEqual(
        keymap_core.ActionId.preview_scroll_down,
        keymap_core.dispatch_key(.char, 'n', true, false, .revisions, .details, false, true, false),
    );
    // F1 under diff -> noop
    try std.testing.expectEqual(
        keymap_core.ActionId.noop,
        keymap_core.dispatch_key(.f1, 0, false, false, .diff, .none, false, false, false),
    );
    // 'n' inside bookmarks dialog -> noop (never rev_new)
    try std.testing.expectEqual(
        keymap_core.ActionId.noop,
        keymap_core.dispatch_key(.char, 'n', false, false, .revisions, .bookmarks, false, false, false),
    );
    // Git modal -> push bookmark picker keymap invariants
    try std.testing.expectEqual(
        keymap_core.ActionId.open_git,
        keymap_core.dispatch_key(.char, 'g', false, false, .revisions, .none, false, false, false),
    );
    try std.testing.expectEqual(
        keymap_core.ActionId.git_push,
        keymap_core.dispatch_key(.char, 'p', false, false, .revisions, .git, false, false, false),
    );
    try std.testing.expectEqual(
        keymap_core.ActionId.git_fetch,
        keymap_core.dispatch_key(.char, 'f', false, false, .revisions, .git, false, false, false),
    );
    try std.testing.expectEqual(
        keymap_core.ActionId.toggle_select,
        keymap_core.dispatch_key(.char, ' ', false, false, .revisions, .git_push, false, false, false),
    );
    try std.testing.expectEqual(
        keymap_core.ActionId.move_down,
        keymap_core.dispatch_key(.char, 'j', false, false, .revisions, .git_push, false, false, false),
    );
    try std.testing.expectEqual(
        keymap_core.ActionId.move_up,
        keymap_core.dispatch_key(.char, 'k', false, false, .revisions, .git_push, false, false, false),
    );
    try std.testing.expectEqual(
        keymap_core.ActionId.apply,
        keymap_core.dispatch_key(.enter, 0, false, false, .revisions, .git_push, false, false, false),
    );
    try std.testing.expectEqual(
        keymap_core.ActionId.noop,
        keymap_core.dispatch_key(.char, 'f', false, false, .revisions, .git_push, false, false, false),
    );
    try std.testing.expectEqual(
        keymap_core.ActionId.noop,
        keymap_core.dispatch_key(.char, 'n', false, false, .revisions, .git_push, false, false, false),
    );
    // Built-in user workflow actions in revisions
    try std.testing.expectEqual(
        keymap_core.ActionId.stacks_rebase_all,
        keymap_core.dispatch_key(.char, 'r', false, true, .revisions, .none, false, false, false),
    );
    try std.testing.expectEqual(
        keymap_core.ActionId.workspace_remove,
        keymap_core.dispatch_key(.char, 'X', false, false, .revisions, .none, false, false, false),
    );
    try std.testing.expectEqual(
        keymap_core.ActionId.repos_pick,
        keymap_core.dispatch_key(.char, 'w', false, false, .revisions, .none, false, false, false),
    );
}

test "codec: OSC 7577 matches resume_test.clj golden SHA-256 MAC vectors and rejects invalid inputs" {
    const token = "dummy-token-replace-me";
    var buf: [osc7577.max_bytes]u8 = undefined;

    // Golden vector 1: argv only
    const s1 = osc7577.formatReport(&buf, 74877, 1795543200, &.{ "nvim", "-S", "/home/user/.local/state/nvim/sessions/8f2c1d.vim" }, null, token).?;
    try std.testing.expect(std.mem.endsWith(u8, s1, ":mac=9dbb99bfb856749a87563839d7ce9062818d78cf25909db93f309e0cd3b1909b\x1b\\"));

    // Golden vector 2: clear=1
    const s2 = osc7577.formatClear(&buf, 74877, 1795543200, token).?;
    try std.testing.expect(std.mem.endsWith(u8, s2, ":mac=c30603369f98fef581a4098be889175b0c74f0641e49f8b25f4326cb38f97c93\x1b\\"));

    // Golden vector 3: argv + cwd
    const s3 = osc7577.formatReport(&buf, 74877, 1795543200, &.{"lazygit"}, "/home/user/src/project", token).?;
    try std.testing.expect(std.mem.endsWith(u8, s3, ":mac=35cb909805c380336efd3689a125acc774a9dec8422a1d21492ebec06ca758e1\x1b\\"));

    // Golden vector 4: exact full wire bytes
    const s4 = osc7577.formatReport(&buf, 90412, 1795543200, &.{ "resume-wrap", "ssh", "devbox" }, null, token).?;
    try std.testing.expectEqualStrings(
        "\x1b]7577;pid=90412:time=1795543200:argv=cmVzdW1lLXdyYXA=,c3No,ZGV2Ym94:mac=e76149d0ba54a83570ffab0583867dacdfa23928ba9d18604f0badea88b62b65\x1b\\",
        s4,
    );

    // Rejections: short token, control chars, relative cwd, flag argv0, zero pid
    try std.testing.expect(osc7577.formatReport(&buf, 1, 1, &.{"jjui"}, "/tmp", "short") == null);
    try std.testing.expect(osc7577.formatReport(&buf, 1, 1, &.{ "jjui", "a\nb" }, "/tmp", token) == null);
    try std.testing.expect(osc7577.formatReport(&buf, 1, 1, &.{"jjui"}, "rel/dir", token) == null);
    try std.testing.expect(osc7577.formatReport(&buf, 1, 1, &.{"-bad"}, "/tmp", token) == null);
    try std.testing.expect(osc7577.formatReport(&buf, 0, 1, &.{"jjui"}, "/tmp", token) == null);
}
