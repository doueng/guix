//! Core application state and action execution driving all 6 Z3-verified Malm modules.
const std = @import("std");
const sys = @import("sys");
const sched_core = @import("sched_core_malm");
const nav_core = @import("nav_core_malm");
const layout_core = @import("layout_core_malm");
const op_core = @import("op_core_malm");
const keymap_core = @import("keymap_core_malm");
const config = @import("config.zig");
const jj = @import("jj.zig");
const parser = @import("parser.zig");
const term_mod = @import("term.zig");
const osc7577 = @import("osc7577.zig");
const lru_mod = @import("malm_lru");

const PreviewCache = lru_mod.LruCache([]u8, [][]u8, std.hash_map.StringContext);
const focus_refresh_min_interval_ms: u64 = 250;

fn freePreviewCacheEntry(alloc: std.mem.Allocator, k: *[]u8, v: *[][]u8) void {
    alloc.free(k.*);
    for (v.*) |line| alloc.free(line);
    alloc.free(v.*);
}

pub const AnnotLine = struct {
    old_line: u32 = 0,
    new_line: u32 = 0,
    prefix: u8 = ' ',
    text: []u8,
};

pub const AnnotFile = struct {
    path: []u8,
    deleted: bool = false,
    diff_lines: std.ArrayList(AnnotLine) = .empty,
    full_lines: std.ArrayList(AnnotLine) = .empty,

    pub fn deinit(self: *AnnotFile, alloc: std.mem.Allocator) void {
        alloc.free(self.path);
        for (self.diff_lines.items) |l| alloc.free(l.text);
        self.diff_lines.deinit(alloc);
        for (self.full_lines.items) |l| alloc.free(l.text);
        self.full_lines.deinit(alloc);
    }
};

pub const Annotation = struct {
    rev_idx: usize,
    rev_short_id: []u8,
    file_path: []u8,
    start_line: usize,
    end_line: usize,
    is_old: bool,
    start_num: u32,
    end_num: u32,
    snippet: []u8,
    body: []u8,

    pub fn deinit(self: Annotation, alloc: std.mem.Allocator) void {
        alloc.free(self.rev_short_id);
        alloc.free(self.file_path);
        alloc.free(self.snippet);
        alloc.free(self.body);
    }
};

pub const PickerItem = struct {
    label: []u8,
    payload: []u8,
    extra_idx: usize = 0,
    rev_idx: usize = 0,
    line_idx: usize = 0,
    is_full_only: bool = false,
};

pub const ChooseCallback = enum {
    none,
    monorepo_project,
    repo_list,
    remove_workspace,
};

pub const ConfirmCallback = enum {
    none,
    undo,
    redo,
    inline_desc_discard,
    bookmark_delete,
    annotation_discard,
};

pub const App = struct {
    alloc: std.mem.Allocator,
    cfg: config.Config,
    runner: jj.Runner,
    term: *term_mod.Term,

    running: bool = true,
    dirty: bool = true,
    focused: bool = true,
    suspended: bool = false,

    // View stack (base is always .revisions)
    view_stack: [8]op_core.ViewKind = .{ .revisions, .revisions, .revisions, .revisions, .revisions, .revisions, .revisions, .revisions },
    view_depth: u8 = 1,
    overlay: op_core.OverlayKind = .none,
    status_expanded: bool = false,

    // Revset & templates
    initial_revset: []u8 = &.{},
    active_revset: []u8 = &.{},
    jj_log_template: []u8 = &.{},

    // Revisions list & ordered multi-selection
    revisions: std.ArrayList(parser.RevisionRow) = .empty,
    rev_offsets: std.ArrayList(u64) = .empty,
    rev_cursor: u32 = 0,
    rev_scroll: u32 = 0,
    selected_ids: std.ArrayList([]u8) = .empty,
    selected_set: std.StringHashMapUnmanaged(void) = .empty,

    // Quick search
    quick_search_query: std.ArrayList(u8) = .empty,
    quick_search_matches: std.ArrayList(u32) = .empty,
    quick_search_idx: u32 = 0,

    // Preview pane
    preview_visible: bool = false,
    preview_pos: layout_core.PreviewPos = .auto,
    preview_pct: u16 = 50,
    preview_lines: std.ArrayList([]u8) = .empty,
    preview_scroll: u32 = 0,
    last_main_h: u16 = 24,
    last_preview_w: u16 = 50,
    last_preview_h: u16 = 24,

    // Inline describe
    desc_buf: std.ArrayList(u8) = .empty,
    desc_orig: []u8 = &.{},
    desc_cursor: usize = 0,
    desc_manual_scroll: bool = false,

    // Details overlay
    details_files: std.ArrayList(parser.FileStatus) = .empty,
    details_cursor: u32 = 0,

    // Operations (rebase / squash / abandon / revert / duplicate)
    op_sources: std.ArrayList([]u8) = .empty,
    op_source_set: std.StringHashMapUnmanaged(void) = .empty,
    rebase_source: op_core.RebaseSource = .revision,
    rebase_target: op_core.RebaseTarget = .onto,
    rebase_skip_emptied: bool = false,
    rebase_insert_after_id: []u8 = &.{},
    squash_keep_emptied: bool = false,
    squash_use_dest_msg: bool = false,
    squash_interactive: bool = false,
    abandon_descendants: bool = false,

    // Diff view
    diff_lines: std.ArrayList([]u8) = .empty,
    diff_scroll: u32 = 0,
    diff_hscroll: u16 = 0,

    // Oplog & Evolog
    oplog_rows: std.ArrayList(parser.OpLogRow) = .empty,
    oplog_cursor: u32 = 0,
    oplog_scroll: u32 = 0,
    evolog_rows: std.ArrayList(parser.RevisionRow) = .empty,
    evolog_cursor: u32 = 0,

    // Bookmarks & Git modals
    bookmarks: std.ArrayList(parser.BookmarkItem) = .empty,
    bookmarks_cursor: u32 = 0,
    remotes: std.ArrayList([]u8) = .empty,
    remote_idx: usize = 0,
    git_cursor: u32 = 0,
    git_push_bookmarks: std.ArrayList(parser.GitPushBookmark) = .empty,
    git_push_cursor: u32 = 0,
    git_push_scroll: u32 = 0,

    // Annotation review view
    annot_rev_idx: usize = 0,
    annot_rev_desc: []u8 = &.{},
    annot_files: std.ArrayList(AnnotFile) = .empty,
    annot_file_idx: usize = 0,
    annot_full_mode: bool = false,
    annot_cursor: usize = 0,
    annot_anchor: usize = 0,
    annot_scroll: u32 = 0,
    annotations: std.ArrayList(Annotation) = .empty,
    annot_dirty: bool = false,
    annot_editing_idx: ?usize = null,

    // Command history
    cmd_history: std.ArrayList([]u8) = .empty,
    cmd_history_cursor: u32 = 0,

    // Generic text input (revset / search / bookmark / exec / password / annotation editor / picker)
    input_buf: std.ArrayList(u8) = .empty,
    input_cursor: usize = 0,
    password_prompt: []u8 = &.{},

    // Choose modal
    choose_title: []u8 = &.{},
    choose_options: std.ArrayList([]u8) = .empty,
    choose_payloads: std.ArrayList([]u8) = .empty,
    choose_extra: []u8 = &.{},
    choose_cursor: u32 = 0,
    choose_ordered: bool = true,
    choose_cb: ChooseCallback = .none,

    // Confirm modal
    confirm_prompt: []u8 = &.{},
    confirm_labels: [4][]const u8 = .{ "No", "Yes", "", "" },
    confirm_count: u8 = 2,
    confirm_choice: u8 = 0,
    confirm_cb: ConfirmCallback = .none,
    confirm_payload: []u8 = &.{},

    // Target picker
    picker_items: std.ArrayList(PickerItem) = .empty,
    picker_cursor: u32 = 0,
    picker_for_comments: bool = false,

    // Help
    help_scroll: u32 = 0,

    // Bounded O(1) LRU preview cache (invalidated on reloadRevisions)
    preview_cache: ?PreviewCache = null,
    quick_search_prev: std.ArrayList(u8) = .empty,

    // Flash & timers (only armed when active — 0 Hz idle!)
    flash_text: []u8 = &.{},
    flash_is_error: bool = false,
    flash_set_ms: u64 = 0,
    last_refresh_ms: u64 = 0,
    last_log_hash: u64 = 0,
    last_log_len: usize = 0,
    has_log_hash: bool = false,

    pub fn init(alloc: std.mem.Allocator, cfg: config.Config, cwd: []const u8, term: *term_mod.Term, cli: config.CliArgs) !App {
        var runner = try jj.Runner.init(alloc, cwd);
        errdefer runner.deinit();

        var app: App = .{
            .alloc = alloc,
            .cfg = cfg,
            .runner = runner,
            .term = term,
            .preview_visible = cfg.preview_show_at_start,
            .preview_pos = cfg.preview_pos,
            .preview_pct = cfg.preview_width_pct,
        };
        if (cli.period) |p| {
            app.cfg.auto_refresh_sec = if (p < 0) 0 else @intCast(p);
        }
        if (cli.limit > 0) {
            app.cfg.limit = cli.limit;
        }
        const rs_init: []const u8 = cli.revset orelse app.cfg.revset;
        app.initial_revset = try alloc.dupe(u8, rs_init);
        app.active_revset = try alloc.dupe(u8, rs_init);
        app.jj_log_template = try app.detectJjLogTemplate();
        app.preview_cache = PreviewCache.init(alloc, 64) catch null;
        app.last_refresh_ms = nowMs();

        try app.reloadRevisions(true);
        app.reportResume();
        return app;
    }

    pub fn reportResume(self: *const App) void {
        var argv_buf: [8][]const u8 = undefined;
        var argc: usize = 0;
        argv_buf[argc] = "jjui";
        argc += 1;
        if (self.active_revset.len > 0 and !std.mem.eql(u8, self.active_revset, self.cfg.revset)) {
            argv_buf[argc] = "-r";
            argc += 1;
            argv_buf[argc] = self.active_revset;
            argc += 1;
        }
        var lim_buf: [16]u8 = undefined;
        if (self.cfg.limit > 0) {
            if (std.fmt.bufPrint(&lim_buf, "{d}", .{self.cfg.limit})) |ls| {
                argv_buf[argc] = "-n";
                argc += 1;
                argv_buf[argc] = ls;
                argc += 1;
            } else |_| {}
        }
        osc7577.emitReport(self.term, argv_buf[0..argc], self.runner.cwd);
    }

    pub fn clearResume(self: *const App) void {
        osc7577.emitClear(self.term);
    }

    pub fn deinit(self: *App) void {
        self.cfg.deinit();
        self.runner.deinit();
        self.alloc.free(self.initial_revset);
        self.alloc.free(self.active_revset);
        self.alloc.free(self.jj_log_template);
        self.clearRevisions();
        self.revisions.deinit(self.alloc);
        self.rev_offsets.deinit(self.alloc);
        self.clearSelected();
        self.selected_ids.deinit(self.alloc);
        self.selected_set.deinit(self.alloc);
        self.quick_search_query.deinit(self.alloc);
        self.quick_search_prev.deinit(self.alloc);
        self.quick_search_matches.deinit(self.alloc);
        if (self.preview_cache) |*pc| pc.deinit(freePreviewCacheEntry);
        self.clearPreview();
        self.preview_lines.deinit(self.alloc);
        self.desc_buf.deinit(self.alloc);
        if (self.desc_orig.len > 0) self.alloc.free(self.desc_orig);
        self.clearDetails();
        self.details_files.deinit(self.alloc);
        self.clearOpSources();
        self.op_sources.deinit(self.alloc);
        self.op_source_set.deinit(self.alloc);
        if (self.rebase_insert_after_id.len > 0) self.alloc.free(self.rebase_insert_after_id);
        self.clearDiff();
        self.diff_lines.deinit(self.alloc);
        self.clearOpLog();
        self.oplog_rows.deinit(self.alloc);
        self.clearEvoLog();
        self.evolog_rows.deinit(self.alloc);
        self.clearBookmarks();
        self.bookmarks.deinit(self.alloc);
        self.clearGitPushBookmarks();
        self.git_push_bookmarks.deinit(self.alloc);
        self.clearRemotes();
        self.remotes.deinit(self.alloc);
        self.clearAnnotFiles();
        self.annot_files.deinit(self.alloc);
        if (self.annot_rev_desc.len > 0) self.alloc.free(self.annot_rev_desc);
        for (self.annotations.items) |a| a.deinit(self.alloc);
        self.annotations.deinit(self.alloc);
        for (self.cmd_history.items) |c| self.alloc.free(c);
        self.cmd_history.deinit(self.alloc);
        self.input_buf.deinit(self.alloc);
        if (self.password_prompt.len > 0) self.alloc.free(self.password_prompt);
        self.clearChoose();
        self.choose_options.deinit(self.alloc);
        self.choose_payloads.deinit(self.alloc);
        if (self.confirm_prompt.len > 0) self.alloc.free(self.confirm_prompt);
        if (self.confirm_payload.len > 0) self.alloc.free(self.confirm_payload);
        self.clearPicker();
        self.picker_items.deinit(self.alloc);
        if (self.flash_text.len > 0) self.alloc.free(self.flash_text);
    }

    pub fn topView(self: *const App) op_core.ViewKind {
        return self.view_stack[self.view_depth - 1];
    }

    fn pushView(self: *App, v: op_core.ViewKind) void {
        if (self.view_depth < self.view_stack.len) {
            self.view_stack[self.view_depth] = v;
            self.view_depth += 1;
        }
    }

    fn popView(self: *App) void {
        if (self.view_depth > 1) {
            self.view_depth -= 1;
        }
    }

    pub fn planWait(self: *const App) sched_core.WaitPlan {
        const now = nowMs();
        const has_flash = self.flash_text.len > 0 and self.cfg.flash_display_sec > 0;
        const flash_rem: i32 = if (has_flash) blk: {
            const budget: u64 = @as(u64, self.cfg.flash_display_sec) * 1000;
            const elapsed = now -| self.flash_set_ms;
            if (elapsed >= budget) break :blk 1;
            break :blk @intCast(@min(budget - elapsed, 3_600_000));
        } else -1;

        const refresh_rem: i32 = if (self.cfg.auto_refresh_sec > 0) blk: {
            const budget: u64 = @as(u64, self.cfg.auto_refresh_sec) * 1000;
            const elapsed = now -| self.last_refresh_ms;
            if (elapsed >= budget) break :blk 1;
            break :blk @intCast(@min(budget - elapsed, 3_600_000));
        } else -1;

        return sched_core.plan_wait(
            self.dirty,
            has_flash,
            flash_rem,
            self.cfg.auto_refresh_sec,
            refresh_rem,
            self.focused,
            self.suspended,
        );
    }

    pub fn onTick(self: *App) void {
        const now = nowMs();
        if (self.flash_text.len > 0) {
            const elapsed = now -| self.flash_set_ms;
            if (sched_core.flash_expired(true, self.cfg.flash_display_sec, elapsed)) {
                self.clearFlash();
                self.dirty = true;
            }
        }
        if (self.cfg.auto_refresh_sec > 0) {
            const budget: u64 = @as(u64, self.cfg.auto_refresh_sec) * 1000;
            const elapsed = now -| self.last_refresh_ms;
            const rem: i32 = if (elapsed >= budget) 0 else @intCast(@min(budget - elapsed, 3_600_000));
            if (sched_core.should_auto_refresh(
                self.focused,
                self.suspended,
                self.cfg.auto_refresh_sec,
                rem,
                false,
                op_core.is_dialog_overlay(self.overlay),
            )) {
                self.last_refresh_ms = now;
                self.reloadRevisions(false) catch {};
                self.dirty = true;
            }
        }
    }

    pub fn setFlash(self: *App, msg: []const u8, is_err: bool) void {
        if (self.flash_text.len > 0) self.alloc.free(self.flash_text);
        const trimmed = std.mem.trim(u8, msg, " \t\r\n");
        self.flash_text = self.alloc.dupe(u8, trimmed) catch &.{};
        self.flash_is_error = is_err;
        self.flash_set_ms = nowMs();
        self.dirty = true;
    }

    pub fn clearFlash(self: *App) void {
        if (self.flash_text.len > 0) {
            self.alloc.free(self.flash_text);
            self.flash_text = &.{};
        }
    }

    fn recordCommand(self: *App, desc: []const u8) void {
        const d = self.alloc.dupe(u8, desc) catch return;
        self.cmd_history.append(self.alloc, d) catch self.alloc.free(d);
    }

    fn detectJjLogTemplate(self: *App) ![]u8 {
        if (self.cfg.template.len > 0) return self.alloc.dupe(u8, self.cfg.template);
        const res = self.runner.runJj(&.{ "config", "get", "templates.log", "--ignore-working-copy" }) catch return self.alloc.dupe(u8, "builtin_log_compact");
        defer res.deinit(self.alloc);
        if (res.ok()) {
            const t = std.mem.trim(u8, res.stdout, " \t\r\n");
            if (t.len > 0) return self.alloc.dupe(u8, t);
        }
        return self.alloc.dupe(u8, "builtin_log_compact");
    }

    pub fn reloadRevisions(self: *App, select_wc: bool) !void {
        _ = try self.reloadRevisionsInternal(select_wc, false, true);
    }

    fn reloadRevisionsInternal(self: *App, select_wc: bool, skip_if_unchanged: bool, refresh_preview: bool) !bool {
        var prev_id: ?[]u8 = null;
        defer if (prev_id) |id| self.alloc.free(id);
        if (!select_wc and self.rev_cursor < self.revisions.items.len) {
            prev_id = try self.alloc.dupe(u8, self.revisions.items[self.rev_cursor].commit.effectiveId());
        }

        const tmpl = try jj.buildLogTemplate(self.alloc, self.jj_log_template);
        defer self.alloc.free(tmpl);

        var args: std.ArrayList([]const u8) = .empty;
        defer args.deinit(self.alloc);
        try args.appendSlice(self.alloc, &.{ "log", "--color", "always", "--quiet" });
        if (self.active_revset.len > 0) {
            try args.appendSlice(self.alloc, &.{ "-r", self.active_revset });
        }
        var lim_buf: [16]u8 = undefined;
        if (self.cfg.limit > 0) {
            const lim_s = std.fmt.bufPrint(&lim_buf, "{d}", .{self.cfg.limit}) catch "0";
            try args.appendSlice(self.alloc, &.{ "--limit", lim_s });
        }
        try args.appendSlice(self.alloc, &.{ "-T", tmpl });

        const res = try self.runner.runJj(args.items);
        defer res.deinit(self.alloc);

        if (!res.ok()) {
            self.setFlash(if (res.stderr.len > 0) res.stderr else "jj log failed", true);
            return false;
        }

        self.last_refresh_ms = nowMs();
        const log_hash = std.hash.Wyhash.hash(0, res.stdout);
        if (skip_if_unchanged and self.has_log_hash and self.last_log_len == res.stdout.len and self.last_log_hash == log_hash and self.revisions.items.len > 0) {
            return false;
        }
        self.last_log_hash = log_hash;
        self.last_log_len = res.stdout.len;
        self.has_log_hash = true;

        if (self.preview_cache) |*pc| pc.clear(freePreviewCacheEntry);
        self.quick_search_prev.clearRetainingCapacity();

        self.clearRevisions();
        self.revisions = try parser.parseLogOutput(self.alloc, res.stdout);
        self.rebuildRevOffsets();

        // Restore cursor to previous ID or working copy.
        if (prev_id) |pid| {
            var found = false;
            for (self.revisions.items, 0..) |*r, i| {
                if (std.mem.eql(u8, r.commit.effectiveId(), pid)) {
                    self.rev_cursor = @intCast(i);
                    found = true;
                    break;
                }
            }
            if (!found) self.rev_cursor = nav_core.clamp_cursor(@intCast(self.revisions.items.len), self.rev_cursor);
        } else {
            self.rev_cursor = 0;
            for (self.revisions.items, 0..) |*r, i| {
                if (r.commit.is_working_copy) {
                    self.rev_cursor = @intCast(i);
                    break;
                }
            }
        }
        self.recomputeQuickSearchMatches();
        if (refresh_preview and self.preview_visible) self.refreshPreview();
        self.dirty = true;
        return true;
    }

    fn refreshOnFocus(self: *App) void {
        const in_details = self.overlay == .details;
        const changed = self.reloadRevisionsInternal(false, true, !in_details) catch return;
        if (changed and in_details) {
            self.refreshDetailsPreservingCursor();
        }
    }

    pub fn currentCommit(self: *const App) ?*const parser.Commit {
        if (self.rev_cursor < self.revisions.items.len) {
            return &self.revisions.items[self.rev_cursor].commit;
        }
        return null;
    }

    pub fn rebuildRevOffsets(self: *App) void {
        self.rev_offsets.clearRetainingCapacity();
        self.rev_offsets.ensureTotalCapacity(self.alloc, self.revisions.items.len + 1) catch return;
        var acc: u64 = 0;
        self.rev_offsets.appendAssumeCapacity(0);
        for (self.revisions.items) |*r| {
            acc += r.lines.items.len;
            self.rev_offsets.appendAssumeCapacity(acc);
        }
    }

    pub fn ensureRevOffsets(self: *App) []const u64 {
        if (self.rev_offsets.items.len != self.revisions.items.len + 1) {
            self.rebuildRevOffsets();
        }
        return self.rev_offsets.items;
    }

    pub fn isSelected(self: *const App, id: []const u8) bool {
        return self.selected_set.contains(id);
    }

    fn toggleSelected(self: *App, id: []const u8) void {
        if (self.selected_set.remove(id)) {
            for (self.selected_ids.items, 0..) |s, i| {
                if (std.mem.eql(u8, s, id)) {
                    self.alloc.free(s);
                    _ = self.selected_ids.orderedRemove(i);
                    return;
                }
            }
            return;
        }
        const dup = self.alloc.dupe(u8, id) catch return;
        self.selected_ids.append(self.alloc, dup) catch {
            self.alloc.free(dup);
            return;
        };
        self.selected_set.put(self.alloc, dup, {}) catch {};
    }

    pub fn isOpSource(self: *const App, id: []const u8) bool {
        return self.op_source_set.contains(id);
    }

    fn snapshotTargetSources(self: *App) void {
        self.clearOpSources();
        if (self.selected_ids.items.len > 0) {
            for (self.selected_ids.items) |id| {
                const dup = self.alloc.dupe(u8, id) catch continue;
                self.op_sources.append(self.alloc, dup) catch {
                    self.alloc.free(dup);
                    continue;
                };
                self.op_source_set.put(self.alloc, dup, {}) catch {};
            }
        } else if (self.currentCommit()) |c| {
            const dup = self.alloc.dupe(u8, c.effectiveId()) catch return;
            self.op_sources.append(self.alloc, dup) catch {
                self.alloc.free(dup);
                return;
            };
            self.op_source_set.put(self.alloc, dup, {}) catch {};
        }
    }

    pub fn refreshPreview(self: *App) void {
        self.clearPreview();
        self.preview_scroll = 0;
        const view = self.topView();

        var tmpl: []const []u8 = self.cfg.revision_cmd.items;
        var repl: jj.Replacements = .{};
        var pw_buf: [16]u8 = undefined;
        repl.preview_width = std.fmt.bufPrint(&pw_buf, "{d}", .{@max(self.last_preview_w, 40)}) catch "80";
        repl.revset = self.active_revset;

        if (view == .oplog) {
            if (self.oplog_cursor >= self.oplog_rows.items.len) return;
            tmpl = self.cfg.oplog_cmd.items;
            repl.operation_id = self.oplog_rows.items[self.oplog_cursor].op_id;
        } else if (view == .evolog) {
            if (self.evolog_cursor >= self.evolog_rows.items.len) return;
            tmpl = self.cfg.evolog_cmd.items;
            repl.commit_id = self.evolog_rows.items[self.evolog_cursor].commit.commit_id;
            repl.change_id = self.evolog_rows.items[self.evolog_cursor].commit.effectiveId();
        } else if (self.overlay == .details and self.details_cursor < self.details_files.items.len) {
            const c = self.currentCommit() orelse return;
            tmpl = self.cfg.file_cmd.items;
            repl.change_id = c.effectiveId();
            repl.commit_id = c.commit_id;
            repl.file = self.details_files.items[self.details_cursor].path;
        } else {
            const c = self.currentCommit() orelse return;
            tmpl = self.cfg.revision_cmd.items;
            repl.change_id = c.effectiveId();
            repl.commit_id = c.commit_id;
        }

        var key_buf: [512]u8 = undefined;
        const cache_key: ?[]const u8 = std.fmt.bufPrint(
            &key_buf,
            "{d}|{d}|{s}|{s}|{s}|{s}",
            .{ @backingInt(view), @backingInt(self.overlay), repl.operation_id, repl.commit_id, repl.file, repl.preview_width },
        ) catch null;

        if (cache_key) |ck| {
            if (self.preview_cache) |*pc| {
                if (pc.getPtr(@constCast(ck))) |cached_lines| {
                    for (cached_lines.*) |line| {
                        const dup = self.alloc.dupe(u8, line) catch break;
                        self.preview_lines.append(self.alloc, dup) catch {
                            self.alloc.free(dup);
                            break;
                        };
                    }
                    return;
                }
            }
        }

        const expanded = jj.expandTemplateArgs(self.alloc, tmpl, repl) catch return;
        defer {
            for (expanded) |s| self.alloc.free(s);
            self.alloc.free(expanded);
        }
        var arg_slices: std.ArrayList([]const u8) = .empty;
        defer arg_slices.deinit(self.alloc);
        for (expanded) |s| arg_slices.append(self.alloc, s) catch return;

        var col_env_buf: [32]u8 = @splat(0);
        const col_s = std.fmt.bufPrint(&col_env_buf, "COLUMNS={d}", .{@max(self.last_preview_w, 60)}) catch "COLUMNS=80";
        const col_z: [*:0]const u8 = if (col_s.len < col_env_buf.len) blk: {
            col_env_buf[col_s.len] = 0;
            break :blk @ptrCast(&col_env_buf);
        } else "COLUMNS=80";
        const extra = [_][*:0]const u8{col_z};
        const res = self.runner.runJjEnv(arg_slices.items, &extra) catch return;
        defer res.deinit(self.alloc);
        const text = if (res.stdout.len > 0) res.stdout else res.stderr;
        var it = std.mem.splitScalar(u8, text, '\n');
        while (it.next()) |line| {
            const dup = self.alloc.dupe(u8, std.mem.trimEnd(u8, line, "\r")) catch break;
            self.preview_lines.append(self.alloc, dup) catch {
                self.alloc.free(dup);
                break;
            };
        }
        if (cache_key) |ck| {
            if (self.preview_cache) |*pc| {
                const k_own = self.alloc.dupe(u8, ck) catch return;
                const v_own = self.alloc.alloc([]u8, self.preview_lines.items.len) catch {
                    self.alloc.free(k_own);
                    return;
                };
                var filled: usize = 0;
                for (self.preview_lines.items, 0..) |l, idx| {
                    v_own[idx] = self.alloc.dupe(u8, l) catch {
                        for (v_own[0..filled]) |fl| self.alloc.free(fl);
                        self.alloc.free(v_own);
                        self.alloc.free(k_own);
                        return;
                    };
                    filled += 1;
                }
                pc.put(k_own, v_own, freePreviewCacheEntry) catch {
                    var kk = k_own;
                    var vv = v_own;
                    freePreviewCacheEntry(self.alloc, &kk, &vv);
                };
            }
        }
    }

    pub fn handleEvent(self: *App, ev: term_mod.InputEvent) void {
        switch (ev) {
            .eof => self.running = false,
            .resize => {
                self.dirty = true;
            },
            .focus => |f| {
                const was_focused = self.focused;
                self.focused = f;
                if (sched_core.should_refresh_on_focus(
                    self.cfg.refresh_on_focus,
                    was_focused,
                    self.focused,
                    self.suspended,
                    false,
                    self.overlay != .none and self.overlay != .details,
                    self.topView() == .revisions,
                    nowMs() -| self.last_refresh_ms,
                    focus_refresh_min_interval_ms,
                )) {
                    self.refreshOnFocus();
                }
                self.dirty = true;
            },
            .wheel => |dir| {
                self.handleWheel(dir);
            },
            .key => |k| {
                self.handleKey(k);
            },
        }
    }

    fn handleWheel(self: *App, dir: i8) void {
        if (self.overlay == .inline_describe) {
            self.desc_manual_scroll = true;
            if (dir > 0) {
                self.rev_scroll +|= 3;
            } else {
                self.rev_scroll -|= 3;
            }
            self.dirty = true;
            return;
        }
        const view = self.topView();
        if (view == .diff) {
            if (dir > 0) self.diff_scroll +|= 3 else self.diff_scroll -|= 3;
            self.dirty = true;
        } else if (view == .revisions) {
            if (dir > 0) self.rev_cursor = nav_core.move_down(@intCast(self.revisions.items.len), self.rev_cursor) else self.rev_cursor = nav_core.move_up(@intCast(self.revisions.items.len), self.rev_cursor);
            if (self.preview_visible) self.refreshPreview();
            self.dirty = true;
        }
    }

    fn handleKey(self: *App, k: term_mod.KeyEvent) void {
        // Git push bookmark list quick numeric shortcuts 1-9 (when nothing is multi-selected)
        if (self.overlay == .git_push and k.kind == .char and !k.ctrl and !k.alt and k.ch >= '1' and k.ch <= '9') {
            if (!self.hasSelectedGitPushBookmarks()) {
                const idx: u32 = k.ch - '1';
                if (idx < self.git_push_bookmarks.items.len) {
                    self.git_push_cursor = idx;
                    self.executeGitPushSelected();
                    return;
                }
            }
        }
        // Choose ordered numeric shortcuts 1-9
        if (self.overlay == .choose and self.choose_ordered and k.kind == .char and !k.ctrl and !k.alt and k.ch >= '1' and k.ch <= '9') {
            const idx: u32 = k.ch - '1';
            if (idx < self.choose_options.items.len) {
                self.choose_cursor = idx;
                self.applyChoose();
                return;
            }
        }

        const act = keymap_core.dispatch_key(
            k.kind,
            k.ch,
            k.ctrl,
            k.alt,
            self.topView(),
            self.overlay,
            self.status_expanded,
            self.preview_visible,
            self.quick_search_query.items.len > 0,
        );
        self.dispatchAction(act, k);
    }

    fn dispatchAction(self: *App, act: keymap_core.ActionId, k: term_mod.KeyEvent) void {
        self.dirty = true;
        switch (act) {
            .noop => {},
            .quit => self.running = false,
            .cancel => self.handleEscape(),
            .expand_status => self.status_expanded = !self.status_expanded,
            .open_help => {
                self.help_scroll = 0;
                self.overlay = .help;
            },
            .suspend_app => {
                // No-op in headless/test; suspend cleanly on real tty
            },
            .focus_next_pane => {},

            // Navigation
            .move_up => self.handleMove(-1, false),
            .move_down => self.handleMove(1, false),
            .page_up => self.handleMove(-@as(i32, @max(self.last_main_h / 2, 5)), true),
            .page_down => self.handleMove(@as(i32, @max(self.last_main_h / 2, 5)), true),
            .half_page_up => self.handleMove(-@as(i32, @max(self.last_main_h / 2, 5)), true),
            .half_page_down => self.handleMove(@as(i32, @max(self.last_main_h / 2, 5)), true),
            .go_to_top => self.handleGoEdge(false),
            .go_to_bottom => self.handleGoEdge(true),
            .scroll_left => self.diff_hscroll -|= 4,
            .scroll_right => self.diff_hscroll +|= 4,
            .jump_to_wc => self.jumpToWorkingCopy(),
            .jump_to_parent => self.jumpToParentOrChild(true),
            .jump_to_children => self.jumpToParentOrChild(false),

            // Preview
            .preview_toggle => {
                self.preview_visible = !self.preview_visible;
                if (self.preview_visible) self.refreshPreview();
            },
            .preview_toggle_bottom => {
                if (!self.preview_visible) {
                    self.preview_visible = true;
                    self.preview_pos = .bottom;
                } else {
                    self.preview_pos = if (self.preview_pos == .bottom) .right else .bottom;
                }
                self.refreshPreview();
            },
            .preview_expand => {
                self.preview_pct = layout_core.adjust_preview_pct(self.preview_pct, @intCast(self.cfg.preview_width_inc));
            },
            .preview_shrink => {
                self.preview_pct = layout_core.adjust_preview_pct(self.preview_pct, -@as(i16, @intCast(self.cfg.preview_width_inc)));
            },
            .preview_scroll_up => self.preview_scroll -|= 1,
            .preview_scroll_down => {
                const max_s = nav_core.scroll_clamp(self.preview_scroll +| 1, @intCast(self.preview_lines.items.len), self.last_preview_h);
                self.preview_scroll = max_s;
            },
            .preview_half_page_up => self.preview_scroll -|= @max(self.last_preview_h / 2, 4),
            .preview_half_page_down => {
                const step = @max(self.last_preview_h / 2, 4);
                self.preview_scroll = nav_core.scroll_clamp(self.preview_scroll +| step, @intCast(self.preview_lines.items.len), self.last_preview_h);
            },

            // Revisions core
            .refresh => {
                self.reloadRevisions(false) catch {};
            },
            .toggle_select => self.handleToggleSelect(),
            .open_details => self.openDetails(),
            .open_inline_describe => self.openInlineDescribe(),
            .open_evolog => self.openEvoLog(),
            .open_bookmarks => self.openBookmarksModal(),
            .open_git => self.openGitModal(),
            .open_oplog => self.openOpLog(),
            .open_annotation => self.openAnnotationView(),
            .open_command_history => {
                self.cmd_history_cursor = 0;
                self.pushView(.command_history);
            },
            .revset_edit => {
                self.input_buf.clearRetainingCapacity();
                self.input_cursor = 0;
                self.overlay = .revset_edit;
            },
            .quick_search => {
                self.input_buf.clearRetainingCapacity();
                self.input_cursor = 0;
                self.overlay = .quick_search_input;
            },
            .quick_search_next => self.cycleQuickSearch(true),
            .quick_search_prev => self.cycleQuickSearch(false),
            .file_search_toggle => self.openFileSearch(),
            .exec_jj => {
                self.input_buf.clearRetainingCapacity();
                self.input_cursor = 0;
                self.overlay = .exec_jj;
            },
            .exec_shell => {
                self.input_buf.clearRetainingCapacity();
                self.input_cursor = 0;
                self.overlay = .exec_shell;
            },

            // Revision operations
            .rev_new => self.execNewRevision(),
            .rev_new_between => {
                self.snapshotTargetSources();
                self.overlay = .new_between;
            },
            .rev_commit => self.execInteractiveJj(&.{"commit"}),
            .rev_edit => self.execEdit(false),
            .rev_force_edit => self.execEdit(true),
            .rev_diff_edit => {
                if (self.currentCommit()) |c| self.execInteractiveJj(&.{ "diffedit", "-r", c.effectiveId() });
            },
            .rev_describe => {
                if (self.currentCommit()) |c| self.execInteractiveJj(&.{ "describe", "--editor", "-r", c.effectiveId() });
            },
            .rev_split => self.execSplit(false),
            .rev_split_parallel => self.execSplit(true),
            .rev_diff => self.openDiffView(),
            .rev_diff_range => {
                self.snapshotTargetSources();
                self.overlay = .diff_range;
            },
            .rev_open_abandon => {
                self.snapshotTargetSources();
                self.abandon_descendants = false;
                self.overlay = .abandon;
            },
            .rev_open_rebase => {
                self.snapshotTargetSources();
                self.rebase_source = .revision;
                self.rebase_target = .onto;
                self.rebase_skip_emptied = false;
                self.setInsertAfterForCursor();
                self.overlay = .rebase;
            },
            .rev_open_squash => self.openSquash(),
            .rev_open_revert => {
                self.snapshotTargetSources();
                self.rebase_target = .onto;
                self.overlay = .revert;
            },
            .rev_open_duplicate => {
                self.snapshotTargetSources();
                self.rebase_target = .onto;
                self.overlay = .duplicate;
            },
            .rev_open_absorb => {
                self.snapshotTargetSources();
                self.overlay = .absorb;
            },
            .rev_open_set_parents => {
                self.snapshotTargetSources();
                self.overlay = .set_parents;
            },
            .rev_open_set_bookmark => {
                self.input_buf.clearRetainingCapacity();
                self.input_cursor = 0;
                self.overlay = .set_bookmark;
            },
            .open_undo => self.openConfirm("Undo last operation?", "Cancel", "Undo", .undo, ""),
            .open_redo => self.openConfirm("Redo operation?", "Cancel", "Redo", .redo, ""),

            // Sub-mode controls
            .apply => self.handleApply(false),
            .force_apply => self.handleApply(true),
            .rebase_src_rev => self.rebase_source = .revision,
            .rebase_src_branch => self.rebase_source = .branch,
            .rebase_src_source => self.rebase_source = .source,
            .rebase_dst_onto => self.rebase_target = .onto,
            .rebase_dst_after => self.rebase_target = .after,
            .rebase_dst_before => self.rebase_target = .before,
            .rebase_dst_insert => {
                self.rebase_target = .insert;
                self.setInsertAfterForCursor();
            },
            .rebase_skip_emptied => self.rebase_skip_emptied = !self.rebase_skip_emptied,
            .squash_keep_emptied => self.squash_keep_emptied = !self.squash_keep_emptied,
            .squash_use_dest_msg => self.squash_use_dest_msg = !self.squash_use_dest_msg,
            .squash_interactive => self.squash_interactive = !self.squash_interactive,
            .toggle_descendants => self.abandon_descendants = !self.abandon_descendants,
            .toggle_wrap => {},
            .toggle_presentation => {
                if (self.topView() == .annotation) {
                    self.annot_full_mode = !self.annot_full_mode;
                    self.annot_cursor = 0;
                    self.annot_anchor = 0;
                    self.annot_scroll = 0;
                }
            },
            .prev_file => self.annotSwitchFile(-1),
            .next_file => self.annotSwitchFile(1),
            .prev_rev => self.annotSwitchRev(-1),
            .next_rev => self.annotSwitchRev(1),
            .select_up => {
                if (self.topView() == .annotation and self.annot_cursor > 0) self.annot_cursor -= 1;
            },
            .select_down => {
                if (self.topView() == .annotation) {
                    const n = self.currentAnnotLines().len;
                    if (self.annot_cursor + 1 < n) self.annot_cursor += 1;
                }
            },
            .annot_add => self.openAnnotationEditor(),
            .annot_delete => self.deleteAnnotationAtCursor(),
            .annot_copy => self.copyAnnotationsToClipboard(),
            .annot_clear => self.clearAllAnnotations(),
            .annot_comment_picker => self.openAnnotationCommentPicker(),
            .target_picker => {
                if (self.topView() == .annotation) self.openAnnotationFilePicker();
            },
            .details_restore => self.execDetailsRestore(),
            .details_invert_select => {
                for (self.details_files.items) |*f| f.selected = !f.selected;
            },
            .bm_delete => self.confirmBookmarkDelete(),
            .bm_move => self.execBookmarkMove(),
            .bm_forget => self.execBookmarkOp("forget"),
            .bm_track => self.execBookmarkTrack(true),
            .bm_untrack => self.execBookmarkTrack(false),
            .git_push => self.openGitPushModal(),
            .git_fetch => self.executeGitFetch(),
            .cycle_remote => {
                if (self.remotes.items.len > 0) self.remote_idx = (self.remote_idx + 1) % self.remotes.items.len;
            },
            .cycle_remote_back => {
                if (self.remotes.items.len > 0) {
                    self.remote_idx = if (self.remote_idx == 0) self.remotes.items.len - 1 else self.remote_idx - 1;
                }
            },
            .oplog_restore => self.execOpLogRestore(false),
            .oplog_revert => self.execOpLogRestore(true),
            .confirm_prev => {
                self.confirm_choice = op_core.confirm_move_choice(self.confirm_choice, self.confirm_count, false);
            },
            .confirm_next => {
                self.confirm_choice = op_core.confirm_move_choice(self.confirm_choice, self.confirm_count, true);
            },
            .confirm_yes => {
                self.confirm_choice = if (self.confirm_count > 1) 1 else 0;
                self.executeConfirm();
            },
            .filter_open => {},

            // Text editing
            .text_input => self.handleTextChar(k.ch),
            .text_newline => self.handleTextChar('\n'),
            .text_backspace => self.handleTextBackspace(),
            .text_delete => self.handleTextDelete(),
            .text_left => self.handleTextLeftRight(-1),
            .text_right => self.handleTextLeftRight(1),
            .text_home => self.handleTextHomeEnd(false),
            .text_end => self.handleTextHomeEnd(true),
            .text_clear => self.handleTextClear(),
            .text_tab, .text_backtab => {},

            // Built-in user workflow actions (ported from desktop/configs/jjui/config.lua)
            .stacks_rebase_all => self.execStacksRebaseAll(),
            .workspace_remove => self.execWorkspaceRemove(),
            .repos_pick => self.execReposPick(),
            .repos_next => self.execReposGo("next"),
            .repos_prev => self.execReposGo("prev"),
            .repos_pending => self.execReposGo("pending"),
        }
    }

    fn handleEscape(self: *App) void {
        // Inline describe unsaved changes guard
        if (self.overlay == .inline_describe) {
            if (!std.mem.eql(u8, self.desc_buf.items, self.desc_orig)) {
                self.openConfirm("You have unsaved changes. Discard them?", "No", "Yes", .inline_desc_discard, "");
                self.overlay = .inline_describe_confirm;
                return;
            }
            self.overlay = .none;
            return;
        }
        // Inline describe confirmation cancel keeps editor open
        if (self.overlay == .inline_describe_confirm) {
            self.overlay = .inline_describe;
            return;
        }
        // Annotation close confirmation cancel keeps annotation view open
        if (self.overlay == .annotation_confirm) {
            self.overlay = .none;
            return;
        }
        // Annotation editor cancel discards draft only
        if (self.overlay == .annotation_editor) {
            self.overlay = .none;
            self.annot_editing_idx = null;
            return;
        }
        // Annotation uncopied comments guard when popping view
        if (!self.status_expanded and self.overlay == .none and self.topView() == .annotation and self.annot_dirty and self.annotations.items.len > 0) {
            self.openConfirm("Discard uncopied comments?", "Keep", "Discard", .annotation_discard, "");
            self.overlay = .annotation_confirm;
            return;
        }

        const esc = op_core.plan_escape(
            self.status_expanded,
            self.overlay,
            self.view_depth,
            self.quick_search_query.items.len > 0,
            self.selected_ids.items.len > 0,
        );
        switch (esc) {
            .close_status_help => self.status_expanded = false,
            .close_overlay => {
                const was_details = (self.overlay == .details);
                self.overlay = .none;
                if (was_details and self.preview_visible) self.refreshPreview();
            },
            .pop_view => {
                self.popView();
                if (self.preview_visible) self.refreshPreview();
            },
            .clear_quick_search => {
                self.quick_search_query.clearRetainingCapacity();
                self.quick_search_matches.clearRetainingCapacity();
                self.quick_search_idx = 0;
            },
            .clear_selection => self.clearSelected(),
            .noop => {},
        }
    }

    fn handleMove(self: *App, delta: i32, is_page: bool) void {
        if (self.overlay == .inline_describe) {
            self.desc_manual_scroll = false;
            self.moveDescCursorVert(delta);
            return;
        }
        if (self.overlay == .choose) {
            const n: u32 = @intCast(self.choose_options.items.len);
            self.choose_cursor = if (delta > 0) nav_core.move_down(n, self.choose_cursor) else nav_core.move_up(n, self.choose_cursor);
            return;
        }
        if (self.overlay == .bookmarks) {
            const n: u32 = @intCast(self.bookmarks.items.len);
            self.bookmarks_cursor = if (delta > 0) nav_core.move_down(n, self.bookmarks_cursor) else nav_core.move_up(n, self.bookmarks_cursor);
            return;
        }
        if (self.overlay == .git) {
            self.git_cursor = if (delta > 0) nav_core.move_down(2, self.git_cursor) else nav_core.move_up(2, self.git_cursor);
            return;
        }
        if (self.overlay == .git_push) {
            const n: u32 = @intCast(self.git_push_bookmarks.items.len);
            if (is_page) {
                const step: u32 = @intCast(@abs(delta));
                self.git_push_cursor = if (delta > 0) nav_core.page_down(n, self.git_push_cursor, step) else nav_core.page_up(n, self.git_push_cursor, step);
            } else {
                self.git_push_cursor = if (delta > 0) nav_core.move_down(n, self.git_push_cursor) else nav_core.move_up(n, self.git_push_cursor);
            }
            return;
        }
        if (self.overlay == .target_picker or self.overlay == .file_search) {
            const n = self.countFilteredPickerItems();
            self.picker_cursor = if (delta > 0) nav_core.move_down(n, self.picker_cursor) else nav_core.move_up(n, self.picker_cursor);
            return;
        }
        if (self.overlay == .help) {
            if (delta > 0) self.help_scroll +|= 1 else self.help_scroll -|= 1;
            return;
        }
        if (self.overlay == .details) {
            const n: u32 = @intCast(self.details_files.items.len);
            self.details_cursor = if (delta > 0) nav_core.move_down(n, self.details_cursor) else nav_core.move_up(n, self.details_cursor);
            if (self.preview_visible) self.refreshPreview();
            return;
        }

        switch (self.topView()) {
            .revisions => {
                const n: u32 = @intCast(self.revisions.items.len);
                const old = self.rev_cursor;
                if (is_page) {
                    const step: u32 = @intCast(@abs(delta));
                    self.rev_cursor = if (delta > 0) nav_core.page_down(n, old, step) else nav_core.page_up(n, old, step);
                } else {
                    self.rev_cursor = if (delta > 0) nav_core.move_down(n, old) else nav_core.move_up(n, old);
                }
                if (self.rev_cursor != old) {
                    if (self.overlay == .rebase and self.rebase_target == .insert) self.setInsertAfterForCursor();
                    if (self.preview_visible) self.refreshPreview();
                }
            },
            .diff => {
                const step: u32 = @intCast(@abs(delta));
                if (delta > 0) {
                    self.diff_scroll = nav_core.scroll_clamp(self.diff_scroll +| step, @intCast(self.diff_lines.items.len), self.last_main_h);
                } else {
                    self.diff_scroll -|= step;
                }
            },
            .oplog => {
                const n: u32 = @intCast(self.oplog_rows.items.len);
                self.oplog_cursor = if (delta > 0) nav_core.move_down(n, self.oplog_cursor) else nav_core.move_up(n, self.oplog_cursor);
                if (self.preview_visible) self.refreshPreview();
            },
            .evolog => {
                const n: u32 = @intCast(self.evolog_rows.items.len);
                self.evolog_cursor = if (delta > 0) nav_core.move_down(n, self.evolog_cursor) else nav_core.move_up(n, self.evolog_cursor);
                if (self.preview_visible) self.refreshPreview();
            },
            .annotation => {
                const n: u32 = @intCast(self.currentAnnotLines().len);
                const step: u32 = @intCast(@abs(delta));
                self.annot_cursor = if (delta > 0)
                    (if (is_page) nav_core.page_down(n, @intCast(self.annot_cursor), step) else nav_core.move_down(n, @intCast(self.annot_cursor)))
                else
                    (if (is_page) nav_core.page_up(n, @intCast(self.annot_cursor), step) else nav_core.move_up(n, @intCast(self.annot_cursor)));
                self.annot_anchor = self.annot_cursor;
            },
            .command_history => {
                const n: u32 = @intCast(self.cmd_history.items.len);
                self.cmd_history_cursor = if (delta > 0) nav_core.move_down(n, self.cmd_history_cursor) else nav_core.move_up(n, self.cmd_history_cursor);
            },
        }
    }

    fn handleGoEdge(self: *App, bottom: bool) void {
        if (self.overlay == .git_push) {
            self.git_push_cursor = if (bottom) nav_core.go_to_bottom(@intCast(self.git_push_bookmarks.items.len)) else 0;
            return;
        }
        switch (self.topView()) {
            .revisions => {
                self.rev_cursor = if (bottom) nav_core.go_to_bottom(@intCast(self.revisions.items.len)) else 0;
                if (self.preview_visible) self.refreshPreview();
            },
            .diff => {
                self.diff_scroll = if (bottom) nav_core.scroll_clamp(@intCast(self.diff_lines.items.len), @intCast(self.diff_lines.items.len), self.last_main_h) else 0;
            },
            .annotation => {
                const n = self.currentAnnotLines().len;
                self.annot_cursor = if (bottom and n > 0) n - 1 else 0;
                self.annot_anchor = self.annot_cursor;
            },
            else => {},
        }
    }

    fn handleToggleSelect(self: *App) void {
        if (self.overlay == .git_push) {
            if (self.git_push_cursor < self.git_push_bookmarks.items.len) {
                self.git_push_bookmarks.items[self.git_push_cursor].selected = !self.git_push_bookmarks.items[self.git_push_cursor].selected;
            }
            return;
        }
        if (self.overlay == .details) {
            if (self.details_cursor < self.details_files.items.len) {
                self.details_files.items[self.details_cursor].selected = !self.details_files.items[self.details_cursor].selected;
            }
            return;
        }
        if (self.currentCommit()) |c| {
            self.toggleSelected(c.effectiveId());
            // Upstream default config overrides Space to toggle_select + move_down!
            if (self.overlay == .none) {
                const n: u32 = @intCast(self.revisions.items.len);
                self.rev_cursor = nav_core.move_down(n, self.rev_cursor);
                if (self.preview_visible) self.refreshPreview();
            }
        }
    }

    fn jumpToWorkingCopy(self: *App) void {
        for (self.revisions.items, 0..) |*r, i| {
            if (r.commit.is_working_copy) {
                self.rev_cursor = @intCast(i);
                if (self.preview_visible) self.refreshPreview();
                return;
            }
        }
    }

    fn jumpToParentOrChild(self: *App, parent: bool) void {
        const c = self.currentCommit() orelse return;
        var rs_buf: [128]u8 = undefined;
        const rs = if (parent)
            std.fmt.bufPrint(&rs_buf, "heads(::{s} & ~{s})", .{ c.commit_id, c.commit_id }) catch return
        else
            std.fmt.bufPrint(&rs_buf, "{s}+", .{c.commit_id}) catch return;
        const res = self.runner.runJj(&.{ "log", "-r", rs, "-n", "1", "--no-graph", "--color", "never", "--quiet", "--ignore-working-copy", "-T", "commit_id.shortest()" }) catch return;
        defer res.deinit(self.alloc);
        const target = std.mem.trim(u8, res.stdout, " \t\r\n");
        if (target.len == 0) return;
        for (self.revisions.items, 0..) |*r, i| {
            if (std.mem.eql(u8, r.commit.commit_id, target)) {
                self.rev_cursor = @intCast(i);
                if (self.preview_visible) self.refreshPreview();
                return;
            }
        }
    }

    fn handleApply(self: *App, force: bool) void {
        switch (self.overlay) {
            .revset_edit => {
                const txt = std.mem.trim(u8, self.input_buf.items, " \t\r\n");
                self.setActiveRevset(txt);
                self.overlay = .none;
                self.reloadRevisions(false) catch {};
            },
            .quick_search_input => {
                self.quick_search_query.clearRetainingCapacity();
                self.quick_search_query.appendSlice(self.alloc, self.input_buf.items) catch {};
                self.overlay = .none;
                self.recomputeQuickSearchMatches();
                if (self.quick_search_matches.items.len > 0) {
                    self.quick_search_idx = 0;
                    self.rev_cursor = self.quick_search_matches.items[0];
                    if (self.preview_visible) self.refreshPreview();
                }
            },
            .inline_describe => self.saveInlineDescribe(force),
            .set_bookmark => self.execSetBookmark(),
            .abandon => self.execAbandon(force),
            .rebase => self.execRebase(force),
            .squash => self.execSquash(force),
            .revert => self.execRevertOrDup("revert"),
            .duplicate => self.execRevertOrDup("duplicate"),
            .choose => self.applyChoose(),
            .confirm, .inline_describe_confirm, .annotation_confirm => self.executeConfirm(),
            .git => {
                if (self.git_cursor == 0) self.openGitPushModal() else self.executeGitFetch();
            },
            .git_push => self.executeGitPushSelected(),
            .exec_jj => self.execCustomJj(),
            .exec_shell => self.execCustomShell(),
            .annotation_editor => self.saveAnnotationEditor(),
            .target_picker, .file_search => self.applyTargetPicker(),
            else => {
                self.overlay = .none;
            },
        }
    }

    fn setActiveRevset(self: *App, rs: []const u8) void {
        const dup = self.alloc.dupe(u8, rs) catch return;
        self.alloc.free(self.active_revset);
        self.active_revset = dup;
        self.reportResume();
    }

    fn recomputeQuickSearchMatches(self: *App) void {
        const q = self.quick_search_query.items;
        if (q.len == 0) {
            self.quick_search_matches.clearRetainingCapacity();
            self.quick_search_prev.clearRetainingCapacity();
            return;
        }
        const prev = self.quick_search_prev.items;
        const can_narrow = prev.len > 0 and q.len > prev.len and std.mem.startsWith(u8, q, prev);
        if (can_narrow) {
            var kept: usize = 0;
            for (self.quick_search_matches.items) |ridx| {
                if (ridx >= self.revisions.items.len) continue;
                const row = &self.revisions.items[ridx];
                var matched = false;
                for (row.lines.items) |l| {
                    if (containsIgnoreCase(l.plain, q)) {
                        matched = true;
                        break;
                    }
                }
                if (matched) {
                    self.quick_search_matches.items[kept] = ridx;
                    kept += 1;
                }
            }
            self.quick_search_matches.shrinkRetainingCapacity(kept);
        } else {
            self.quick_search_matches.clearRetainingCapacity();
            for (self.revisions.items, 0..) |*row, ridx| {
                var matched = false;
                for (row.lines.items) |l| {
                    if (containsIgnoreCase(l.plain, q)) {
                        matched = true;
                        break;
                    }
                }
                if (matched) self.quick_search_matches.append(self.alloc, @intCast(ridx)) catch {};
            }
        }
        self.quick_search_prev.clearRetainingCapacity();
        self.quick_search_prev.appendSlice(self.alloc, q) catch {};
    }

    fn cycleQuickSearch(self: *App, next: bool) void {
        const n: u32 = @intCast(self.quick_search_matches.items.len);
        if (n == 0) return;
        self.quick_search_idx = if (next) nav_core.search_next(n, self.quick_search_idx) else nav_core.search_prev(n, self.quick_search_idx);
        self.rev_cursor = self.quick_search_matches.items[self.quick_search_idx];
        if (self.preview_visible) self.refreshPreview();
    }

    // ---- Inline Describe ----

    fn openInlineDescribe(self: *App) void {
        const c = self.currentCommit() orelse return;
        const res = self.runner.runJj(&.{ "log", "-r", c.effectiveId(), "--template", "description", "--no-graph", "--ignore-working-copy", "--color", "never", "--quiet" }) catch return;
        defer res.deinit(self.alloc);
        const trimmed = std.mem.trimEnd(u8, res.stdout, "\n");
        self.desc_buf.clearRetainingCapacity();
        self.desc_buf.appendSlice(self.alloc, trimmed) catch {};
        if (self.desc_orig.len > 0) self.alloc.free(self.desc_orig);
        self.desc_orig = self.alloc.dupe(u8, trimmed) catch &.{};
        self.desc_cursor = self.desc_buf.items.len;
        self.desc_manual_scroll = false;
        self.overlay = .inline_describe;
    }

    fn saveInlineDescribe(self: *App, force: bool) void {
        const c = self.currentCommit() orelse return;
        var args: std.ArrayList([]const u8) = .empty;
        defer args.deinit(self.alloc);
        args.appendSlice(self.alloc, &.{ "describe", "-r", c.effectiveId(), "--stdin" }) catch return;
        if (force) args.append(self.alloc, "--ignore-immutable") catch {};
        self.recordCommand("jj describe --stdin");
        const res = self.runner.runJjStdin(args.items, self.desc_buf.items) catch return;
        defer res.deinit(self.alloc);
        self.overlay = .none;
        if (!res.ok()) {
            self.setFlash(res.stderr, true);
        } else {
            self.reloadRevisions(false) catch {};
        }
    }

    pub fn inlineDescLineCount(self: *const App) usize {
        var count: usize = 1;
        for (self.desc_buf.items) |ch| {
            if (ch == '\n') count += 1;
        }
        return count;
    }

    pub fn inlineDescCursorLine(self: *const App) usize {
        var line: usize = 0;
        const lim = @min(self.desc_cursor, self.desc_buf.items.len);
        for (self.desc_buf.items[0..lim]) |ch| {
            if (ch == '\n') line += 1;
        }
        return line;
    }

    pub fn inlineDescCursorCol(self: *const App) usize {
        const lim = @min(self.desc_cursor, self.desc_buf.items.len);
        var i = lim;
        while (i > 0 and self.desc_buf.items[i - 1] != '\n') : (i -= 1) {}
        return lim - i;
    }

    pub fn inlineDescLineSlice(self: *const App, target_line: usize) []const u8 {
        var line: usize = 0;
        var start: usize = 0;
        for (self.desc_buf.items, 0..) |ch, i| {
            if (ch == '\n') {
                if (line == target_line) return self.desc_buf.items[start..i];
                line += 1;
                start = i + 1;
            }
        }
        if (line == target_line) return self.desc_buf.items[start..];
        return "";
    }

    fn moveDescCursorVert(self: *App, delta: i32) void {
        const cur_line = self.inlineDescCursorLine();
        const cur_col = self.inlineDescCursorCol();
        const total = self.inlineDescLineCount();
        const next_line: usize = if (delta < 0)
            cur_line -| @as(usize, @intCast(-delta))
        else
            @min(cur_line + @as(usize, @intCast(delta)), total -| 1);

        var line: usize = 0;
        var start: usize = 0;
        var end: usize = self.desc_buf.items.len;
        for (self.desc_buf.items, 0..) |ch, i| {
            if (ch == '\n') {
                if (line == next_line) {
                    end = i;
                    break;
                }
                line += 1;
                start = i + 1;
            }
        }
        self.desc_cursor = @min(start + cur_col, end);
    }

    // ---- Details ----

    fn openDetails(self: *App) void {
        self.loadDetails(false);
    }

    fn refreshDetailsPreservingCursor(self: *App) void {
        self.loadDetails(true);
    }

    fn loadDetails(self: *App, preserve_cursor: bool) void {
        const c = self.currentCommit() orelse {
            self.clearDetails();
            self.overlay = .none;
            return;
        };
        var prev_path: ?[]u8 = null;
        defer if (prev_path) |p| self.alloc.free(p);
        if (preserve_cursor and self.details_cursor < self.details_files.items.len) {
            prev_path = self.alloc.dupe(u8, self.details_files.items[self.details_cursor].path) catch null;
        }
        const res = self.runner.runJj(&.{
            "log",        "-r",                                                                        c.effectiveId(),         "--summary", "--no-graph", "--color", "never", "--quiet",
            "--template", "separate(\";\", diff.files().map(|x| x.target().conflict())) ++ \" $\\n\"", "--ignore-working-copy",
        }) catch return;
        defer res.deinit(self.alloc);
        self.clearDetails();
        self.details_files = parser.parseSummaryOutput(self.alloc, res.stdout) catch .empty;
        if (prev_path) |pp| {
            var found = false;
            for (self.details_files.items, 0..) |f, i| {
                if (std.mem.eql(u8, f.path, pp)) {
                    self.details_cursor = @intCast(i);
                    found = true;
                    break;
                }
            }
            if (!found) self.details_cursor = nav_core.clamp_cursor(@intCast(self.details_files.items.len), self.details_cursor);
        } else {
            self.details_cursor = 0;
        }
        self.overlay = .details;
        if (self.preview_visible) self.refreshPreview();
        self.dirty = true;
    }

    fn execDetailsRestore(self: *App) void {
        const c = self.currentCommit() orelse return;
        if (self.details_cursor >= self.details_files.items.len) return;
        const esc = jj.escapeFileName(self.alloc, self.details_files.items[self.details_cursor].path) catch return;
        defer self.alloc.free(esc);
        const res = self.runner.runJj(&.{ "restore", "-c", c.effectiveId(), esc }) catch return;
        defer res.deinit(self.alloc);
        if (!res.ok()) self.setFlash(res.stderr, true) else self.openDetails();
    }

    // ---- Revision Operations ----

    fn execNewRevision(self: *App) void {
        var args: std.ArrayList([]const u8) = .empty;
        defer args.deinit(self.alloc);
        args.append(self.alloc, "new") catch return;
        if (self.selected_ids.items.len > 0) {
            for (self.selected_ids.items) |id| {
                args.appendSlice(self.alloc, &.{ "-r", id }) catch return;
            }
        } else if (self.currentCommit()) |c| {
            args.appendSlice(self.alloc, &.{ "-r", c.effectiveId() }) catch return;
        }
        self.recordCommand("jj new");
        const res = self.runner.runJj(args.items) catch return;
        defer res.deinit(self.alloc);
        self.clearSelected();
        if (!res.ok()) self.setFlash(res.stderr, true) else self.reloadRevisions(true) catch {};
    }

    fn execEdit(self: *App, force: bool) void {
        const c = self.currentCommit() orelse return;
        var args: std.ArrayList([]const u8) = .empty;
        defer args.deinit(self.alloc);
        args.appendSlice(self.alloc, &.{ "edit", "-r", c.effectiveId() }) catch return;
        if (force) args.append(self.alloc, "--ignore-immutable") catch {};
        self.recordCommand("jj edit");
        const res = self.runner.runJj(args.items) catch return;
        defer res.deinit(self.alloc);
        if (!res.ok()) self.setFlash(res.stderr, true) else self.reloadRevisions(true) catch {};
    }

    fn execSplit(self: *App, parallel: bool) void {
        const c = self.currentCommit() orelse return;
        var args: std.ArrayList([]const u8) = .empty;
        defer args.deinit(self.alloc);
        args.appendSlice(self.alloc, &.{ "split", "-r", c.effectiveId() }) catch return;
        if (parallel) args.append(self.alloc, "--parallel") catch {};
        self.execInteractiveJj(args.items);
    }

    fn execInteractiveJj(self: *App, args: []const []const u8) void {
        self.term.suspendForChild();
        _ = self.runner.runInteractive("jj", args) catch 1;
        self.term.resumeFromChild();
        self.reloadRevisions(false) catch {};
    }

    fn execAbandon(self: *App, force: bool) void {
        var args: std.ArrayList([]const u8) = .empty;
        defer args.deinit(self.alloc);
        args.append(self.alloc, "abandon") catch return;
        if (self.cfg.retain_bookmarks) args.append(self.alloc, "--retain-bookmarks") catch {};
        for (self.op_sources.items) |id| {
            args.appendSlice(self.alloc, &.{ "-r", id }) catch return;
        }
        if (force) args.append(self.alloc, "--ignore-immutable") catch {};
        self.recordCommand("jj abandon");
        const res = self.runner.runJj(args.items) catch return;
        defer res.deinit(self.alloc);
        self.overlay = .none;
        self.clearSelected();
        if (!res.ok()) self.setFlash(res.stderr, true) else self.reloadRevisions(false) catch {};
    }

    fn setInsertAfterForCursor(self: *App) void {
        if (self.rebase_insert_after_id.len > 0) {
            self.alloc.free(self.rebase_insert_after_id);
            self.rebase_insert_after_id = &.{};
        }
        const c = self.currentCommit() orelse return;
        var rs_buf: [128]u8 = undefined;
        const rs = std.fmt.bufPrint(&rs_buf, "heads(::{s} & ~{s})", .{ c.commit_id, c.commit_id }) catch return;
        const res = self.runner.runJj(&.{ "log", "-r", rs, "-n", "1", "--no-graph", "--color", "never", "--quiet", "--ignore-working-copy", "-T", "change_id.shortest()" }) catch return;
        defer res.deinit(self.alloc);
        const p = std.mem.trim(u8, res.stdout, " \t\r\n");
        if (p.len > 0) {
            self.rebase_insert_after_id = self.alloc.dupe(u8, p) catch &.{};
        }
    }

    fn execRebase(self: *App, force: bool) void {
        const dst = self.currentCommit() orelse return;
        const src_flag: []const u8 = switch (self.rebase_source) {
            .revision => "-r",
            .branch => "-b",
            .source => "-s",
        };
        var args: std.ArrayList([]const u8) = .empty;
        defer args.deinit(self.alloc);
        args.append(self.alloc, "rebase") catch return;
        for (self.op_sources.items) |id| {
            args.appendSlice(self.alloc, &.{ src_flag, id }) catch return;
        }
        switch (self.rebase_target) {
            .onto => args.appendSlice(self.alloc, &.{ "-o", dst.effectiveId() }) catch return,
            .after => args.appendSlice(self.alloc, &.{ "-A", dst.effectiveId() }) catch return,
            .before => args.appendSlice(self.alloc, &.{ "-B", dst.effectiveId() }) catch return,
            .insert => {
                args.appendSlice(self.alloc, &.{ "--insert-before", dst.effectiveId() }) catch return;
                if (self.rebase_insert_after_id.len > 0) {
                    args.appendSlice(self.alloc, &.{ "--insert-after", self.rebase_insert_after_id }) catch return;
                }
            },
        }
        if (self.rebase_skip_emptied) args.append(self.alloc, "--skip-emptied") catch {};
        if (force) args.append(self.alloc, "--ignore-immutable") catch {};

        self.recordCommand("jj rebase");
        const res = self.runner.runJj(args.items) catch return;
        defer res.deinit(self.alloc);
        self.overlay = .none;
        self.clearSelected();
        if (!res.ok()) self.setFlash(res.stderr, true) else self.reloadRevisions(false) catch {};
    }

    fn openSquash(self: *App) void {
        self.snapshotTargetSources();
        self.squash_keep_emptied = false;
        self.squash_use_dest_msg = false;
        self.squash_interactive = false;
        self.overlay = .squash;
        // Move cursor to parent of source (default squash destination) and refresh preview!
        self.jumpToParentOrChild(true);
        if (self.preview_visible) self.refreshPreview();
    }

    fn execSquash(self: *App, force: bool) void {
        const dst = self.currentCommit() orelse return;
        var args: std.ArrayList([]const u8) = .empty;
        defer args.deinit(self.alloc);
        args.append(self.alloc, "squash") catch return;
        for (self.op_sources.items) |id| {
            args.appendSlice(self.alloc, &.{ "--from", id }) catch return;
        }
        args.appendSlice(self.alloc, &.{ "--into", dst.effectiveId() }) catch return;
        if (self.squash_keep_emptied) args.append(self.alloc, "--keep-emptied") catch {};
        if (self.squash_use_dest_msg) args.append(self.alloc, "--use-destination-message") catch {};
        if (force) args.append(self.alloc, "--ignore-immutable") catch {};

        self.recordCommand("jj squash");
        if (self.squash_interactive) {
            args.append(self.alloc, "--interactive") catch {};
            self.overlay = .none;
            self.execInteractiveJj(args.items);
            return;
        }
        const res = self.runner.runJj(args.items) catch return;
        defer res.deinit(self.alloc);
        self.overlay = .none;
        self.clearSelected();
        if (!res.ok()) self.setFlash(res.stderr, true) else self.reloadRevisions(false) catch {};
    }

    fn execRevertOrDup(self: *App, verb: []const u8) void {
        const dst = self.currentCommit() orelse return;
        var args: std.ArrayList([]const u8) = .empty;
        defer args.deinit(self.alloc);
        args.append(self.alloc, verb) catch return;
        for (self.op_sources.items) |id| {
            args.appendSlice(self.alloc, &.{ "-r", id }) catch return;
        }
        const tflag: []const u8 = switch (self.rebase_target) {
            .onto => "-o",
            .after => "-A",
            .before => "-B",
            .insert => "-B",
        };
        args.appendSlice(self.alloc, &.{ tflag, dst.effectiveId() }) catch return;
        const res = self.runner.runJj(args.items) catch return;
        defer res.deinit(self.alloc);
        self.overlay = .none;
        if (!res.ok()) self.setFlash(res.stderr, true) else self.reloadRevisions(false) catch {};
    }

    // ---- Diff / Oplog / Evolog ----

    fn openDiffView(self: *App) void {
        self.clearDiff();
        self.diff_scroll = 0;
        self.diff_hscroll = 0;
        const view = self.topView();

        const res = blk: {
            if (view == .oplog) {
                if (self.oplog_cursor >= self.oplog_rows.items.len) return;
                break :blk self.runner.runJj(&.{ "op", "show", self.oplog_rows.items[self.oplog_cursor].op_id, "--color", "always", "--ignore-working-copy" }) catch return;
            } else if (view == .evolog) {
                if (self.evolog_cursor >= self.evolog_rows.items.len) return;
                break :blk self.runner.runJj(&.{ "diff", "-r", self.evolog_rows.items[self.evolog_cursor].commit.commit_id, "--color", "always", "--ignore-working-copy" }) catch return;
            } else if (self.overlay == .details and self.details_cursor < self.details_files.items.len) {
                const c = self.currentCommit() orelse return;
                const esc = jj.escapeFileName(self.alloc, self.details_files.items[self.details_cursor].path) catch return;
                defer self.alloc.free(esc);
                break :blk self.runner.runJj(&.{ "diff", "-r", c.effectiveId(), "--color", "always", "--ignore-working-copy", esc }) catch return;
            } else {
                const c = self.currentCommit() orelse return;
                break :blk self.runner.runJj(&.{ "diff", "-r", c.effectiveId(), "--color", "always", "--ignore-working-copy" }) catch return;
            }
        };
        defer res.deinit(self.alloc);
        const text = if (res.stdout.len > 0) res.stdout else res.stderr;
        var it = std.mem.splitScalar(u8, text, '\n');
        while (it.next()) |line| {
            const dup = self.alloc.dupe(u8, std.mem.trimEnd(u8, line, "\r")) catch break;
            self.diff_lines.append(self.alloc, dup) catch {
                self.alloc.free(dup);
                break;
            };
        }
        self.pushView(.diff);
    }

    fn openOpLog(self: *App) void {
        var lim_buf: [16]u8 = undefined;
        const lim_s = std.fmt.bufPrint(&lim_buf, "{d}", .{self.cfg.oplog_limit}) catch "200";
        const res = self.runner.runJj(&.{ "op", "log", "--color", "always", "--quiet", "--ignore-working-copy", "--limit", lim_s }) catch return;
        defer res.deinit(self.alloc);
        self.clearOpLog();
        self.oplog_rows = parser.parseOpLogOutput(self.alloc, res.stdout) catch .empty;
        self.oplog_cursor = 0;
        self.oplog_scroll = 0;
        self.pushView(.oplog);
        if (self.preview_visible) self.refreshPreview();
    }

    fn execOpLogRestore(self: *App, revert: bool) void {
        if (self.topView() == .oplog and self.oplog_cursor < self.oplog_rows.items.len) {
            const id = self.oplog_rows.items[self.oplog_cursor].op_id;
            const res = self.runner.runJj(&.{ "op", if (revert) "revert" else "restore", id }) catch return;
            defer res.deinit(self.alloc);
            if (!res.ok()) {
                self.setFlash(res.stderr, true);
            } else {
                self.popView();
                self.reloadRevisions(false) catch {};
            }
        }
    }

    fn openEvoLog(self: *App) void {
        const c = self.currentCommit() orelse return;
        const tmpl = jj.buildEvologTemplate(self.alloc) catch return;
        defer self.alloc.free(tmpl);
        const res = self.runner.runJj(&.{ "evolog", "-r", c.effectiveId(), "--color", "always", "--quiet", "--ignore-working-copy", "-T", tmpl }) catch return;
        defer res.deinit(self.alloc);
        self.clearEvoLog();
        self.evolog_rows = parser.parseLogOutput(self.alloc, res.stdout) catch .empty;
        self.evolog_cursor = 0;
        self.pushView(.evolog);
        if (self.preview_visible) self.refreshPreview();
    }

    // ---- Bookmarks & Git ----

    fn loadRemotes(self: *App) void {
        self.clearRemotes();
        const res = self.runner.runJj(&.{ "git", "remote", "list" }) catch return;
        defer res.deinit(self.alloc);
        var it = std.mem.splitScalar(u8, res.stdout, '\n');
        while (it.next()) |line| {
            const t = std.mem.trim(u8, line, " \t\r");
            if (t.len == 0) continue;
            const sp = std.mem.indexOfAny(u8, t, " \t") orelse t.len;
            const dup = self.alloc.dupe(u8, t[0..sp]) catch continue;
            self.remotes.append(self.alloc, dup) catch self.alloc.free(dup);
        }
        if (self.remotes.items.len == 0) {
            const dup = self.alloc.dupe(u8, self.cfg.default_remote) catch return;
            self.remotes.append(self.alloc, dup) catch self.alloc.free(dup);
        }
        self.remote_idx = 0;
    }

    pub fn currentRemote(self: *const App) []const u8 {
        if (self.remote_idx < self.remotes.items.len) return self.remotes.items[self.remote_idx];
        return self.cfg.default_remote;
    }

    fn openBookmarksModal(self: *App) void {
        self.loadRemotes();
        const tmpl = "name ++ \";\" ++ if(remote, remote, \".\") ++ \";\" ++ present ++ \";\" ++ tracked ++ \";\" ++ conflict ++ \";false;\" ++ if(normal_target, normal_target.commit_id().shortest(), \"\") ++ \"\\n\"";
        const res = self.runner.runJj(&.{ "bookmark", "list", "-a", "--template", tmpl, "--color", "never", "--ignore-working-copy" }) catch return;
        defer res.deinit(self.alloc);
        self.clearBookmarks();
        self.bookmarks = parser.parseBookmarksOutput(self.alloc, res.stdout) catch .empty;
        self.bookmarks_cursor = 0;
        self.overlay = .bookmarks;
    }

    fn execSetBookmark(self: *App) void {
        const c = self.currentCommit() orelse return;
        const name = std.mem.trim(u8, self.input_buf.items, " \t\r\n");
        self.overlay = .none;
        if (name.len == 0) return;
        self.recordCommand("jj bookmark set");
        const res = self.runner.runJj(&.{ "bookmark", "set", "-r", c.effectiveId(), name }) catch return;
        defer res.deinit(self.alloc);
        if (!res.ok()) self.setFlash(res.stderr, true) else self.reloadRevisions(false) catch {};
    }

    fn confirmBookmarkDelete(self: *App) void {
        if (self.bookmarks_cursor >= self.bookmarks.items.len) return;
        const name = self.bookmarks.items[self.bookmarks_cursor].name;
        var pbuf: [256]u8 = undefined;
        const prompt = std.fmt.bufPrint(&pbuf, "delete '{s}'?", .{name}) catch "delete bookmark?";
        self.openConfirm(prompt, "Yes", "No", .bookmark_delete, name);
    }

    fn execBookmarkMove(self: *App) void {
        const c = self.currentCommit() orelse return;
        if (self.bookmarks_cursor >= self.bookmarks.items.len) return;
        const esc = jj.escapeExact(self.alloc, self.bookmarks.items[self.bookmarks_cursor].name) catch return;
        defer self.alloc.free(esc);
        const res = self.runner.runJj(&.{ "bookmark", "move", esc, "--to", c.effectiveId() }) catch return;
        defer res.deinit(self.alloc);
        self.overlay = .none;
        if (!res.ok()) self.setFlash(res.stderr, true) else self.reloadRevisions(false) catch {};
    }

    fn execBookmarkOp(self: *App, verb: []const u8) void {
        if (self.bookmarks_cursor >= self.bookmarks.items.len) return;
        const esc = jj.escapeExact(self.alloc, self.bookmarks.items[self.bookmarks_cursor].name) catch return;
        defer self.alloc.free(esc);
        const res = self.runner.runJj(&.{ "bookmark", verb, esc }) catch return;
        defer res.deinit(self.alloc);
        self.overlay = .none;
        if (!res.ok()) self.setFlash(res.stderr, true) else self.reloadRevisions(false) catch {};
    }

    fn execBookmarkTrack(self: *App, track: bool) void {
        if (self.bookmarks_cursor >= self.bookmarks.items.len) return;
        const b = &self.bookmarks.items[self.bookmarks_cursor];
        const esc_b = jj.escapeExact(self.alloc, b.name) catch return;
        defer self.alloc.free(esc_b);
        const rem = if (b.remote.len > 0) b.remote else self.currentRemote();
        const esc_r = jj.escapeExact(self.alloc, rem) catch return;
        defer self.alloc.free(esc_r);
        const res = self.runner.runJj(&.{ "bookmark", if (track) "track" else "untrack", esc_b, "--remote", esc_r }) catch return;
        defer res.deinit(self.alloc);
        self.overlay = .none;
        if (!res.ok()) self.setFlash(res.stderr, true) else self.reloadRevisions(false) catch {};
    }

    fn openGitModal(self: *App) void {
        self.loadRemotes();
        self.git_cursor = 0;
        self.overlay = .git;
    }

    fn openGitPushModal(self: *App) void {
        if (self.remotes.items.len == 0) self.loadRemotes();
        const tmpl = "name ++ \"\\t\" ++ if(remote, remote, \".\") ++ \"\\t\" ++ present ++ \"\\t\" ++ tracked ++ \"\\t\" ++ conflict ++ \"\\t\" ++ synced ++ \"\\t\" ++ if(normal_target, normal_target.commit_id().shortest() ++ \"\\t\" ++ normal_target.description().first_line(), \"\\t\") ++ \"\\n\"";
        const res = self.runner.runJj(&.{ "bookmark", "list", "-a", "--template", tmpl, "--color", "never", "--ignore-working-copy" }) catch return;
        defer res.deinit(self.alloc);
        self.clearGitPushBookmarks();
        self.git_push_bookmarks = parser.parseGitPushBookmarksOutput(self.alloc, res.stdout) catch .empty;
        self.git_push_cursor = 0;
        self.git_push_scroll = 0;
        if (self.currentCommit()) |c| {
            for (self.git_push_bookmarks.items, 0..) |b, i| {
                if (b.present and b.commit_id.len > 0 and std.mem.eql(u8, b.commit_id, c.commit_id)) {
                    self.git_push_cursor = @intCast(i);
                    break;
                }
            }
        }
        self.overlay = .git_push;
    }

    fn hasSelectedGitPushBookmarks(self: *const App) bool {
        for (self.git_push_bookmarks.items) |b| {
            if (b.selected) return true;
        }
        return false;
    }

    fn executeGitPushSelected(self: *App) void {
        if (self.git_push_bookmarks.items.len == 0) {
            self.overlay = .none;
            self.setFlash("no bookmarks to push", true);
            return;
        }
        const rem = self.currentRemote();
        var args: std.ArrayList([]const u8) = .empty;
        defer args.deinit(self.alloc);
        var owned_args: std.ArrayList([]u8) = .empty;
        defer {
            for (owned_args.items) |s| self.alloc.free(s);
            owned_args.deinit(self.alloc);
        }
        args.appendSlice(self.alloc, &.{ "git", "push", "--remote", rem }) catch return;

        var pushed_count: usize = 0;
        var single_name: []const u8 = "";
        const use_selected = self.hasSelectedGitPushBookmarks();
        if (use_selected) {
            for (self.git_push_bookmarks.items) |b| {
                if (!b.selected) continue;
                const esc = jj.escapeExact(self.alloc, b.name) catch continue;
                owned_args.append(self.alloc, esc) catch {
                    self.alloc.free(esc);
                    continue;
                };
                args.appendSlice(self.alloc, &.{ "--bookmark", esc }) catch {};
                single_name = b.name;
                pushed_count += 1;
            }
        } else if (self.git_push_cursor < self.git_push_bookmarks.items.len) {
            const b = &self.git_push_bookmarks.items[self.git_push_cursor];
            const esc = jj.escapeExact(self.alloc, b.name) catch return;
            owned_args.append(self.alloc, esc) catch {
                self.alloc.free(esc);
                return;
            };
            args.appendSlice(self.alloc, &.{ "--bookmark", esc }) catch return;
            single_name = b.name;
            pushed_count = 1;
        }
        if (pushed_count == 0) return;

        self.recordCommand("jj git push");
        const res = self.runner.runJj(args.items) catch return;
        defer res.deinit(self.alloc);
        self.overlay = .none;
        if (!res.ok()) {
            self.setFlash(if (res.stderr.len > 0) res.stderr else "Git process failed", true);
        } else {
            var fbuf: [192]u8 = undefined;
            const msg = if (pushed_count == 1)
                std.fmt.bufPrint(&fbuf, "pushed {s}", .{single_name}) catch "pushed"
            else
                std.fmt.bufPrint(&fbuf, "pushed {d} bookmarks", .{pushed_count}) catch "pushed";
            self.setFlash(msg, false);
            self.reloadRevisions(false) catch {};
        }
    }

    fn executeGitFetch(self: *App) void {
        const rem = self.currentRemote();
        self.recordCommand("jj git fetch");
        const res = self.runner.runJj(&.{ "git", "fetch", "--remote", rem }) catch return;
        defer res.deinit(self.alloc);
        self.overlay = .none;
        if (!res.ok()) {
            self.setFlash(res.stderr, true);
        } else {
            self.setFlash("fetched", false);
            self.reloadRevisions(false) catch {};
        }
    }

    // ---- Annotation Review View ----

    fn openAnnotationView(self: *App) void {
        if (self.revisions.items.len == 0) return;
        self.annot_rev_idx = self.rev_cursor;
        self.annot_full_mode = false;
        self.loadAnnotationRevision(self.annot_rev_idx);
        self.pushView(.annotation);
    }

    fn loadAnnotationRevision(self: *App, rev_idx: usize) void {
        if (rev_idx >= self.revisions.items.len) return;
        self.annot_rev_idx = rev_idx;
        const c = &self.revisions.items[rev_idx].commit;
        // Description first line
        if (self.annot_rev_desc.len > 0) self.alloc.free(self.annot_rev_desc);
        const dres = self.runner.runJj(&.{ "log", "-r", c.effectiveId(), "--no-graph", "--color", "never", "--quiet", "--ignore-working-copy", "-T", "description.first_line()" }) catch null;
        if (dres) |dr| {
            defer dr.deinit(self.alloc);
            self.annot_rev_desc = self.alloc.dupe(u8, std.mem.trim(u8, dr.stdout, " \t\r\n")) catch &.{};
        } else {
            self.annot_rev_desc = &.{};
        }

        self.clearAnnotFiles();
        const res = self.runner.runJj(&.{ "diff", "-r", c.effectiveId(), "--git", "--color", "never", "--ignore-working-copy" }) catch return;
        defer res.deinit(self.alloc);
        self.parseGitDiffForAnnot(res.stdout, c.effectiveId());
        self.annot_file_idx = 0;
        self.annot_cursor = 0;
        self.annot_anchor = 0;
        self.annot_scroll = 0;
    }

    fn parseGitDiffForAnnot(self: *App, diff_out: []const u8, rev_id: []const u8) void {
        var cur_file: ?*AnnotFile = null;
        var old_ln: u32 = 0;
        var new_ln: u32 = 0;
        var in_hunk = false;

        var it = std.mem.splitScalar(u8, diff_out, '\n');
        while (it.next()) |raw| {
            const line = std.mem.trimEnd(u8, raw, "\r");
            if (std.mem.startsWith(u8, line, "diff --git ")) {
                in_hunk = false;
                // Extract b/<path>
                const b_idx = std.mem.indexOf(u8, line, " b/") orelse continue;
                const path = line[b_idx + 3 ..];
                self.annot_files.append(self.alloc, .{
                    .path = self.alloc.dupe(u8, path) catch continue,
                }) catch continue;
                cur_file = &self.annot_files.items[self.annot_files.items.len - 1];
            } else if (cur_file) |f| {
                if (std.mem.startsWith(u8, line, "deleted file mode")) {
                    f.deleted = true;
                } else if (std.mem.startsWith(u8, line, "@@ ")) {
                    in_hunk = true;
                    // Parse @@ -old,cnt +new,cnt @@
                    if (std.mem.indexOfScalar(u8, line, '-')) |mi| {
                        const rest = line[mi + 1 ..];
                        const end = std.mem.indexOfAny(u8, rest, ", ") orelse rest.len;
                        old_ln = std.fmt.parseInt(u32, rest[0..end], 10) catch 1;
                    }
                    if (std.mem.indexOfScalar(u8, line, '+')) |pi| {
                        const rest = line[pi + 1 ..];
                        const end = std.mem.indexOfAny(u8, rest, ", ") orelse rest.len;
                        new_ln = std.fmt.parseInt(u32, rest[0..end], 10) catch 1;
                    }
                } else if (in_hunk and line.len > 0) {
                    const p = line[0];
                    if (p == '+') {
                        f.diff_lines.append(self.alloc, .{ .old_line = 0, .new_line = new_ln, .prefix = '+', .text = self.alloc.dupe(u8, line[1..]) catch continue }) catch {};
                        new_ln += 1;
                    } else if (p == '-') {
                        f.diff_lines.append(self.alloc, .{ .old_line = old_ln, .new_line = 0, .prefix = '-', .text = self.alloc.dupe(u8, line[1..]) catch continue }) catch {};
                        old_ln += 1;
                    } else if (p == ' ') {
                        f.diff_lines.append(self.alloc, .{ .old_line = old_ln, .new_line = new_ln, .prefix = ' ', .text = self.alloc.dupe(u8, line[1..]) catch continue }) catch {};
                        old_ln += 1;
                        new_ln += 1;
                    }
                }
            }
        }

        // Load full file content (current rev, or parent rev if deleted)
        for (self.annot_files.items) |*f| {
            const esc = jj.escapeFileName(self.alloc, f.path) catch continue;
            defer self.alloc.free(esc);
            var rev_arg_buf: [128]u8 = undefined;
            const target_rev = if (f.deleted)
                std.fmt.bufPrint(&rev_arg_buf, "{s}-", .{rev_id}) catch rev_id
            else
                rev_id;
            const fres = self.runner.runJj(&.{ "file", "show", "-r", target_rev, "--color", "never", "--no-pager", "--quiet", "--ignore-working-copy", esc }) catch continue;
            defer fres.deinit(self.alloc);
            var ln: u32 = 1;
            var fit = std.mem.splitScalar(u8, fres.stdout, '\n');
            while (fit.next()) |raw| {
                const l = std.mem.trimEnd(u8, raw, "\r");
                if (l.len == 0 and fit.peek() == null) break;
                f.full_lines.append(self.alloc, .{
                    .old_line = if (f.deleted) ln else 0,
                    .new_line = if (f.deleted) 0 else ln,
                    .prefix = ' ',
                    .text = self.alloc.dupe(u8, l) catch break,
                }) catch {};
                ln += 1;
            }
        }
    }

    pub fn currentAnnotFileName(self: *const App) []const u8 {
        if (self.annot_file_idx < self.annot_files.items.len) return self.annot_files.items[self.annot_file_idx].path;
        return "";
    }

    pub fn currentAnnotLines(self: *const App) []const AnnotLine {
        if (self.annot_file_idx >= self.annot_files.items.len) return &.{};
        const f = &self.annot_files.items[self.annot_file_idx];
        return if (self.annot_full_mode) f.full_lines.items else f.diff_lines.items;
    }

    pub fn countAnnotationsForRev(self: *const App, rev_idx: usize) usize {
        var c: usize = 0;
        for (self.annotations.items) |*a| {
            if (a.rev_idx == rev_idx) c += 1;
        }
        return c;
    }

    fn annotSwitchFile(self: *App, delta: i32) void {
        if (self.topView() != .annotation or self.annot_files.items.len == 0) return;
        const n = self.annot_files.items.len;
        if (delta > 0 and self.annot_file_idx + 1 < n) self.annot_file_idx += 1 else if (delta < 0 and self.annot_file_idx > 0) self.annot_file_idx -= 1;
        self.annot_cursor = 0;
        self.annot_anchor = 0;
        self.annot_scroll = 0;
    }

    fn annotSwitchRev(self: *App, delta: i32) void {
        if (self.topView() != .annotation or self.revisions.items.len == 0) return;
        const n = self.revisions.items.len;
        if (delta > 0 and self.annot_rev_idx + 1 < n) {
            self.loadAnnotationRevision(self.annot_rev_idx + 1);
        } else if (delta < 0 and self.annot_rev_idx > 0) {
            self.loadAnnotationRevision(self.annot_rev_idx - 1);
        }
    }

    fn openAnnotationEditor(self: *App) void {
        const lines = self.currentAnnotLines();
        if (lines.len == 0) return;
        const fname = self.currentAnnotFileName();
        const sel_hi = @max(self.annot_anchor, self.annot_cursor);
        self.input_buf.clearRetainingCapacity();
        self.annot_editing_idx = null;
        for (self.annotations.items, 0..) |*a, i| {
            if (a.rev_idx == self.annot_rev_idx and std.mem.eql(u8, a.file_path, fname) and a.end_line == sel_hi) {
                self.input_buf.appendSlice(self.alloc, a.body) catch {};
                self.annot_editing_idx = i;
                break;
            }
        }
        self.input_cursor = self.input_buf.items.len;
        self.overlay = .annotation_editor;
    }

    fn saveAnnotationEditor(self: *App) void {
        const body = std.mem.trim(u8, self.input_buf.items, " \t\r\n");
        self.overlay = .none;
        if (body.len == 0) return;
        if (self.annot_editing_idx) |idx| {
            if (idx < self.annotations.items.len) {
                const dup = self.alloc.dupe(u8, body) catch return;
                self.alloc.free(self.annotations.items[idx].body);
                self.annotations.items[idx].body = dup;
                self.annot_dirty = true;
            }
            self.annot_editing_idx = null;
            return;
        }
        const lines = self.currentAnnotLines();
        if (lines.len == 0 or self.annot_rev_idx >= self.revisions.items.len) return;
        const lo = @min(self.annot_anchor, self.annot_cursor);
        const hi = @min(@max(self.annot_anchor, self.annot_cursor), lines.len - 1);
        const is_old = (lines[lo].new_line == 0 and lines[lo].old_line > 0);
        const start_num = if (is_old) lines[lo].old_line else lines[lo].new_line;
        const end_num = if (is_old) lines[hi].old_line else lines[hi].new_line;

        var snip: std.ArrayList(u8) = .empty;
        for (lo..hi + 1) |k| {
            if (k > lo) snip.append(self.alloc, '\n') catch {};
            snip.append(self.alloc, lines[k].prefix) catch {};
            snip.appendSlice(self.alloc, lines[k].text) catch {};
        }

        self.annotations.append(self.alloc, .{
            .rev_idx = self.annot_rev_idx,
            .rev_short_id = self.alloc.dupe(u8, self.revisions.items[self.annot_rev_idx].commit.change_id) catch return,
            .file_path = self.alloc.dupe(u8, self.currentAnnotFileName()) catch return,
            .start_line = lo,
            .end_line = hi,
            .is_old = is_old,
            .start_num = start_num,
            .end_num = end_num,
            .snippet = snip.toOwnedSlice(self.alloc) catch return,
            .body = self.alloc.dupe(u8, body) catch return,
        }) catch {};
        self.annot_dirty = true;
        self.annot_anchor = self.annot_cursor;
    }

    fn deleteAnnotationAtCursor(self: *App) void {
        const fname = self.currentAnnotFileName();
        var i: usize = 0;
        while (i < self.annotations.items.len) {
            const a = &self.annotations.items[i];
            if (a.rev_idx == self.annot_rev_idx and std.mem.eql(u8, a.file_path, fname) and self.annot_cursor >= a.start_line and self.annot_cursor <= a.end_line) {
                a.deinit(self.alloc);
                _ = self.annotations.orderedRemove(i);
                return;
            }
            i += 1;
        }
    }

    fn clearAllAnnotations(self: *App) void {
        for (self.annotations.items) |a| a.deinit(self.alloc);
        self.annotations.clearRetainingCapacity();
        self.annot_dirty = false;
    }

    fn copyAnnotationsToClipboard(self: *App) void {
        if (self.annotations.items.len == 0) {
            self.setFlash("No annotations", false);
            return;
        }
        var out: std.ArrayList(u8) = .empty;
        defer out.deinit(self.alloc);
        for (self.annotations.items, 0..) |*a, i| {
            if (i > 0) out.appendSlice(self.alloc, "\n\n") catch {};
            const side: []const u8 = if (a.is_old) "old" else "new";
            var hbuf: [256]u8 = undefined;
            const hdr = if (a.start_num == a.end_num)
                std.fmt.bufPrint(&hbuf, "### @{s} (revision {s}; {s} {d})\n\n```diff\n", .{ a.file_path, a.rev_short_id, side, a.start_num }) catch ""
            else
                std.fmt.bufPrint(&hbuf, "### @{s} (revision {s}; {s} {d}-{d})\n\n```diff\n", .{ a.file_path, a.rev_short_id, side, a.start_num, a.end_num }) catch "";
            out.appendSlice(self.alloc, hdr) catch {};
            out.appendSlice(self.alloc, a.snippet) catch {};
            out.appendSlice(self.alloc, "\n```\n\n") catch {};
            out.appendSlice(self.alloc, a.body) catch {};
        }
        if (jj.copyToClipboard(&self.runner, out.items)) {
            self.annot_dirty = false;
            self.setFlash("Copied annotations", false);
        } else {
            self.setFlash("Failed to copy annotations", true);
        }
    }

    fn openAnnotationCommentPicker(self: *App) void {
        if (self.annotations.items.len == 0) {
            self.setFlash("No annotations", false);
            return;
        }
        self.clearPicker();
        self.picker_for_comments = true;
        for (self.annotations.items, 0..) |*a, i| {
            const lbl = std.fmt.allocPrint(self.alloc, "{s}:{d} {s}", .{ a.file_path, a.start_num, a.body }) catch continue;
            self.picker_items.append(self.alloc, .{
                .label = lbl,
                .payload = self.alloc.dupe(u8, a.file_path) catch continue,
                .extra_idx = i,
                .rev_idx = a.rev_idx,
                .line_idx = a.end_line,
            }) catch {};
        }
        self.input_buf.clearRetainingCapacity();
        self.input_cursor = 0;
        self.picker_cursor = 0;
        self.overlay = .target_picker;
    }

    fn openAnnotationFilePicker(self: *App) void {
        self.clearPicker();
        self.picker_for_comments = false;
        for (self.annot_files.items, 0..) |*f, i| {
            self.picker_items.append(self.alloc, .{
                .label = self.alloc.dupe(u8, f.path) catch continue,
                .payload = self.alloc.dupe(u8, f.path) catch continue,
                .extra_idx = i,
            }) catch {};
        }
        self.input_buf.clearRetainingCapacity();
        self.input_cursor = 0;
        self.picker_cursor = 0;
        self.overlay = .target_picker;
    }

    fn openFileSearch(self: *App) void {
        const c = self.currentCommit() orelse return;
        const res = self.runner.runJj(&.{ "file", "list", "-r", c.commit_id, "--color", "never", "--no-pager", "--quiet", "--ignore-working-copy" }) catch return;
        defer res.deinit(self.alloc);
        self.clearPicker();
        self.picker_for_comments = false;
        var it = std.mem.splitScalar(u8, res.stdout, '\n');
        while (it.next()) |raw| {
            const p = std.mem.trim(u8, raw, " \t\r");
            if (p.len == 0) continue;
            self.picker_items.append(self.alloc, .{
                .label = self.alloc.dupe(u8, p) catch continue,
                .payload = self.alloc.dupe(u8, p) catch continue,
            }) catch {};
        }
        self.input_buf.clearRetainingCapacity();
        self.input_cursor = 0;
        self.picker_cursor = 0;
        self.overlay = .file_search;
    }

    fn countFilteredPickerItems(self: *const App) u32 {
        const q = self.input_buf.items;
        var count: u32 = 0;
        for (self.picker_items.items) |it| {
            if (q.len == 0 or containsIgnoreCase(it.label, q)) count += 1;
        }
        return count;
    }

    fn applyTargetPicker(self: *App) void {
        const q = self.input_buf.items;
        var idx: u32 = 0;
        var picked: ?PickerItem = null;
        for (self.picker_items.items) |it| {
            if (q.len > 0 and !containsIgnoreCase(it.label, q)) continue;
            if (idx == self.picker_cursor) {
                picked = it;
                break;
            }
            idx += 1;
        }
        const was_file_search = (self.overlay == .file_search);
        self.overlay = .none;
        const p = picked orelse return;

        if (was_file_search) {
            var rs_buf: [256]u8 = undefined;
            const rs = std.fmt.bufPrint(&rs_buf, "files(\"{s}\")", .{p.payload}) catch return;
            self.setActiveRevset(rs);
            self.reloadRevisions(false) catch {};
            return;
        }
        if (self.picker_for_comments) {
            if (p.rev_idx != self.annot_rev_idx) self.loadAnnotationRevision(p.rev_idx);
            for (self.annot_files.items, 0..) |*f, fi| {
                if (std.mem.eql(u8, f.path, p.payload)) {
                    self.annot_file_idx = fi;
                    // If line isn't in diff_lines, switch to full mode!
                    if (p.line_idx >= f.diff_lines.items.len) self.annot_full_mode = true;
                    const lines = self.currentAnnotLines();
                    self.annot_cursor = @min(p.line_idx, lines.len -| 1);
                    self.annot_anchor = self.annot_cursor;
                    break;
                }
            }
        } else {
            if (p.extra_idx < self.annot_files.items.len) {
                self.annot_file_idx = p.extra_idx;
                self.annot_cursor = 0;
                self.annot_anchor = 0;
            }
        }
    }

    // ---- Custom jj / shell exec ----

    fn execCustomJj(self: *App) void {
        const line = std.mem.trim(u8, self.input_buf.items, " \t\r\n");
        self.overlay = .none;
        if (line.len == 0) return;
        var args: std.ArrayList([]const u8) = .empty;
        defer args.deinit(self.alloc);
        var it = std.mem.tokenizeScalar(u8, line, ' ');
        while (it.next()) |tok| args.append(self.alloc, tok) catch {};
        self.recordCommand(line);
        const res = self.runner.runJj(args.items) catch return;
        defer res.deinit(self.alloc);
        if (!res.ok()) self.setFlash(res.stderr, true) else {
            if (res.stdout.len > 0) self.setFlash(res.stdout, false);
            self.reloadRevisions(false) catch {};
        }
    }

    fn execCustomShell(self: *App) void {
        const line = std.mem.trim(u8, self.input_buf.items, " \t\r\n");
        self.overlay = .none;
        if (line.len == 0) return;
        self.term.suspendForChild();
        _ = self.runner.runInteractive("sh", &.{ "-c", line }) catch 1;
        self.term.resumeFromChild();
        self.reloadRevisions(false) catch {};
    }

    // ---- Built-in User Workflow Actions (ported from desktop/configs/jjui/config.lua) ----

    fn execStacksRebaseAll(self: *App) void {
        self.recordCommand("jj-rebase-all");
        const res = self.runner.runJj(&.{ "util", "exec", "--", "jj-rebase-all" }) catch {
            self.setFlash("jj-rebase-all failed", true);
            return;
        };
        defer res.deinit(self.alloc);
        if (!res.ok()) {
            self.setFlash(if (res.stderr.len > 0) res.stderr else "jj-rebase-all failed", true);
            return;
        }
        self.setFlash(res.stdout, false);
        self.reloadRevisions(false) catch {};
    }

    fn execWorkspaceRemove(self: *App) void {
        const c = self.currentCommit() orelse return;
        const nres = self.runner.runJj(&.{
            "--ignore-working-copy",                                                                      "log", "--no-graph", "-r", c.effectiveId(), "-T",
            "working_copies.filter(|w| w.name() != \"default\").map(|w| w.name() ++ \"\\n\").join(\"\")",
        }) catch return;
        defer nres.deinit(self.alloc);
        if (!nres.ok()) {
            self.setFlash(nres.stderr, true);
            return;
        }
        const ws_name = std.mem.trim(u8, firstLine(nres.stdout), " \t\r");
        if (ws_name.len == 0) {
            self.setFlash("no other workspace has its working copy here", true);
            return;
        }
        for (ws_name) |ch| {
            const ok = std.ascii.isAlphanumeric(ch) or ch == '.' or ch == '_' or ch == '-';
            if (!ok) {
                var ebuf: [256]u8 = undefined;
                self.setFlash(std.fmt.bufPrint(&ebuf, "jjws takes plain workspace names, not {s}", .{ws_name}) catch "invalid workspace name", true);
                return;
            }
        }
        var cmd_buf: [256]u8 = undefined;
        const plan_cmd = std.fmt.bufPrint(&cmd_buf, "jjws plan {s}", .{ws_name}) catch return;
        const pres = self.runner.runJj(&.{ "util", "exec", "--", "skal", "-c", plan_cmd }) catch return;
        defer pres.deinit(self.alloc);
        if (!pres.ok()) {
            self.setFlash(if (pres.stderr.len > 0) pres.stderr else "jjws plan failed", true);
            return;
        }
        const trimmed = std.mem.trimEnd(u8, pres.stdout, " \t\r\n");
        const tab = std.mem.indexOfScalar(u8, trimmed, '\t');
        const verdict = if (tab) |t| trimmed[0..t] else trimmed;
        const why = if (tab) |t| trimmed[t + 1 ..] else "";
        if (std.mem.eql(u8, verdict, "keep")) {
            var ebuf: [256]u8 = undefined;
            self.setFlash(std.fmt.bufPrint(&ebuf, "{s} is kept: {s}", .{ ws_name, why }) catch "workspace is kept", true);
            return;
        }
        var tbuf: [256]u8 = undefined;
        const title = if (why.len > 0)
            std.fmt.bufPrint(&tbuf, " Remove workspace {s}: {s} ", .{ ws_name, why }) catch " Remove workspace "
        else
            std.fmt.bufPrint(&tbuf, " Remove workspace {s} ", .{ws_name}) catch " Remove workspace ";

        self.clearChoose();
        self.choose_title = self.alloc.dupe(u8, title) catch &.{};
        self.choose_extra = self.alloc.dupe(u8, ws_name) catch &.{};
        self.choose_ordered = true;
        self.choose_cursor = 0;
        self.choose_cb = .remove_workspace;

        if (std.mem.eql(u8, verdict, "delete")) {
            self.addChooseItem("forget and delete the folder", "safe");
            self.addChooseItem("skip", "");
        } else if (std.mem.eql(u8, verdict, "forget")) {
            self.addChooseItem("forget (the folder is gone)", "safe");
            self.addChooseItem("skip", "");
        } else {
            self.addChooseItem("skip", "");
            self.addChooseItem("forget, keep the folder", "forget");
            self.addChooseItem("forget and delete the folder", "delete");
        }
        self.overlay = .choose;
    }

    fn execReposPick(self: *App) void {
        const wres = self.runner.runJj(&.{ "--ignore-working-copy", "workspace", "root" }) catch return;
        defer wres.deinit(self.alloc);
        const cur_root = std.mem.trim(u8, wres.stdout, " \t\r\n");

        var mono_root: []const u8 = cur_root;
        var home_mono_buf: [sys.max_path_bytes]u8 = undefined;
        var subs = self.listMonorepoProjects(mono_root);
        if (subs.items.len == 0) {
            subs.deinit(self.alloc);
            if (sys.getenv("HOME")) |home| {
                const cand = std.fmt.bufPrint(&home_mono_buf, "{s}/guix", .{home}) catch "";
                if (cand.len > 0) {
                    mono_root = cand;
                    subs = self.listMonorepoProjects(mono_root);
                } else {
                    subs = .empty;
                }
            } else {
                subs = .empty;
            }
        }
        defer {
            for (subs.items) |s| self.alloc.free(s);
            subs.deinit(self.alloc);
        }

        if (subs.items.len > 0) {
            self.clearChoose();
            self.choose_title = self.alloc.dupe(u8, " Project (monorepo) ") catch &.{};
            self.choose_extra = self.alloc.dupe(u8, mono_root) catch &.{};
            self.choose_ordered = true;
            self.choose_cursor = 0;
            self.choose_cb = .monorepo_project;
            self.addChooseItem("guix (all)", "");
            for (subs.items) |name| {
                var lbuf: [256]u8 = undefined;
                var rbuf: [256]u8 = undefined;
                const lbl = std.fmt.bufPrint(&lbuf, "projects/{s}", .{name}) catch continue;
                const rs = std.fmt.bufPrint(&rbuf, "present(@) | files(\"projects/{s}\")", .{name}) catch continue;
                self.addChooseItem(lbl, rs);
            }
            self.overlay = .choose;
            return;
        }

        // Fallback: `repos ls --tsv`
        const rres = self.runner.runJj(&.{ "util", "exec", "--", "repos", "ls", "--tsv" }) catch return;
        defer rres.deinit(self.alloc);
        if (!rres.ok()) {
            self.setFlash(rres.stderr, true);
            return;
        }
        self.clearChoose();
        self.choose_title = self.alloc.dupe(u8, "Repo") catch &.{};
        self.choose_ordered = true;
        self.choose_cursor = 0;
        self.choose_cb = .repo_list;
        var it = std.mem.splitScalar(u8, rres.stdout, '\n');
        while (it.next()) |line| {
            const tab = std.mem.indexOfScalar(u8, line, '\t') orelse continue;
            const dir = line[0..tab];
            const lbl = std.mem.trimEnd(u8, line[tab + 1 ..], "\r");
            if (dir.len == 0) {
                if (self.choose_title.len > 0) self.alloc.free(self.choose_title);
                self.choose_title = std.fmt.allocPrint(self.alloc, "Repo{s}", .{lbl}) catch &.{};
                continue;
            }
            self.addChooseItem(lbl, dir);
        }
        if (self.choose_options.items.len > 0) self.overlay = .choose;
    }

    fn listMonorepoProjects(self: *App, root: []const u8) std.ArrayList([]u8) {
        var names: std.ArrayList([]u8) = .empty;
        if (root.len == 0) return names;
        var pbuf: [sys.max_path_bytes]u8 = undefined;
        const pdir = std.fmt.bufPrint(&pbuf, "{s}/projects", .{root}) catch return names;
        const res = self.runner.runJj(&.{ "util", "exec", "--", "ls", "-1", pdir }) catch return names;
        defer res.deinit(self.alloc);
        if (!res.ok()) return names;
        var it = std.mem.splitScalar(u8, res.stdout, '\n');
        while (it.next()) |raw| {
            const t = std.mem.trim(u8, raw, " \t\r");
            if (t.len > 0) {
                const dup = self.alloc.dupe(u8, t) catch continue;
                names.append(self.alloc, dup) catch self.alloc.free(dup);
            }
        }
        std.mem.sort([]u8, names.items, {}, struct {
            fn lt(_: void, a: []u8, b: []u8) bool {
                return std.mem.lessThan(u8, a, b);
            }
        }.lt);
        return names;
    }

    fn execReposGo(self: *App, spec: []const u8) void {
        const res = self.runner.runJj(&.{ "util", "exec", "--", "repos", "to", spec }) catch return;
        defer res.deinit(self.alloc);
        if (!res.ok()) {
            self.setFlash(res.stderr, true);
            return;
        }
        const dir = std.mem.trim(u8, res.stdout, " \t\r\n");
        if (dir.len > 0) {
            self.runner.setCwd(dir) catch return;
            self.setActiveRevset(self.initial_revset);
            self.reloadRevisions(true) catch {};
        }
    }

    fn addChooseItem(self: *App, label: []const u8, payload: []const u8) void {
        const l = self.alloc.dupe(u8, label) catch return;
        const p = self.alloc.dupe(u8, payload) catch {
            self.alloc.free(l);
            return;
        };
        self.choose_options.append(self.alloc, l) catch {
            self.alloc.free(l);
            self.alloc.free(p);
            return;
        };
        self.choose_payloads.append(self.alloc, p) catch {
            self.alloc.free(p);
        };
    }

    fn applyChoose(self: *App) void {
        if (self.choose_cursor >= self.choose_payloads.items.len) {
            self.overlay = .none;
            return;
        }
        const cb = self.choose_cb;
        const payload = self.alloc.dupe(u8, self.choose_payloads.items[self.choose_cursor]) catch return;
        defer self.alloc.free(payload);
        const extra = self.alloc.dupe(u8, self.choose_extra) catch return;
        defer self.alloc.free(extra);
        self.overlay = .none;
        self.choose_cb = .none;

        switch (cb) {
            .none => {},
            .monorepo_project => {
                if (extra.len > 0) self.runner.setCwd(extra) catch {};
                if (payload.len > 0) self.setActiveRevset(payload) else self.setActiveRevset(self.initial_revset);
                self.reloadRevisions(false) catch {};
            },
            .repo_list => {
                if (payload.len > 0) {
                    self.execReposGo(payload);
                }
            },
            .remove_workspace => {
                if (payload.len == 0 or extra.len == 0) return;
                var cmd_buf: [256]u8 = undefined;
                const rm_cmd = std.fmt.bufPrint(&cmd_buf, "jjws rm {s} {s}", .{ extra, payload }) catch return;
                const res = self.runner.runJj(&.{ "util", "exec", "--", "skal", "-c", rm_cmd }) catch return;
                defer res.deinit(self.alloc);
                if (!res.ok()) {
                    self.setFlash(res.stderr, true);
                    return;
                }
                const trimmed = std.mem.trimEnd(u8, res.stdout, " \t\r\n");
                const tab = std.mem.indexOfScalar(u8, trimmed, '\t');
                const removed = if (tab) |t| trimmed[0..t] else trimmed;
                const rwhy = if (tab) |t| trimmed[t + 1 ..] else "";
                var mbuf: [256]u8 = undefined;
                if (std.mem.eql(u8, removed, "no")) {
                    self.setFlash(std.fmt.bufPrint(&mbuf, "{s} not removed: {s}", .{ extra, rwhy }) catch "not removed", true);
                    return;
                }
                const msg = if (rwhy.len > 0)
                    std.fmt.bufPrint(&mbuf, "{s}: {s} ({s})", .{ extra, removed, rwhy }) catch removed
                else
                    std.fmt.bufPrint(&mbuf, "{s}: {s}", .{ extra, removed }) catch removed;
                self.setFlash(msg, false);
                self.reloadRevisions(false) catch {};
            },
        }
    }

    // ---- Confirm Modal ----

    fn openConfirm(self: *App, prompt: []const u8, lbl0: []const u8, lbl1: []const u8, cb: ConfirmCallback, payload: []const u8) void {
        if (self.confirm_prompt.len > 0) self.alloc.free(self.confirm_prompt);
        self.confirm_prompt = self.alloc.dupe(u8, prompt) catch &.{};
        if (self.confirm_payload.len > 0) self.alloc.free(self.confirm_payload);
        self.confirm_payload = self.alloc.dupe(u8, payload) catch &.{};
        self.confirm_labels[0] = lbl0;
        self.confirm_labels[1] = lbl1;
        self.confirm_count = 2;
        self.confirm_choice = 0;
        self.confirm_cb = cb;
        self.overlay = .confirm;
    }

    fn executeConfirm(self: *App) void {
        const cb = self.confirm_cb;
        const choice = self.confirm_choice;
        const payload = self.alloc.dupe(u8, self.confirm_payload) catch &.{};
        defer if (payload.len > 0) self.alloc.free(payload);
        self.confirm_cb = .none;
        self.overlay = .none;

        switch (cb) {
            .none => {},
            .undo => {
                if (choice == 1) {
                    const res = self.runner.runJj(&.{"undo"}) catch return;
                    defer res.deinit(self.alloc);
                    if (!res.ok()) self.setFlash(res.stderr, true) else self.reloadRevisions(false) catch {};
                }
            },
            .redo => {
                if (choice == 1) {
                    const res = self.runner.runJj(&.{"redo"}) catch return;
                    defer res.deinit(self.alloc);
                    if (!res.ok()) self.setFlash(res.stderr, true) else self.reloadRevisions(false) catch {};
                }
            },
            .inline_desc_discard => {
                if (choice == 0) {
                    self.overlay = .inline_describe;
                }
            },
            .bookmark_delete => {
                // Default choice 0 = "Yes" for bookmark delete confirmation (`d` then `Enter`)
                if (choice == 0 and payload.len > 0) {
                    const esc = jj.escapeExact(self.alloc, payload) catch return;
                    defer self.alloc.free(esc);
                    const res = self.runner.runJj(&.{ "bookmark", "delete", esc }) catch return;
                    defer res.deinit(self.alloc);
                    if (!res.ok()) self.setFlash(res.stderr, true) else self.reloadRevisions(false) catch {};
                }
            },
            .annotation_discard => {
                if (choice == 1) {
                    self.clearAllAnnotations();
                    self.popView();
                }
            },
        }
    }

    // ---- Text Buffer Helpers ----

    fn activeTextBuf(self: *App) struct { buf: *std.ArrayList(u8), cur: *usize } {
        if (self.overlay == .inline_describe) {
            return .{ .buf = &self.desc_buf, .cur = &self.desc_cursor };
        }
        return .{ .buf = &self.input_buf, .cur = &self.input_cursor };
    }

    fn handleTextChar(self: *App, ch: u32) void {
        if (ch == 0) return;
        const tb = self.activeTextBuf();
        var ubuf: [4]u8 = undefined;
        const ulen = std.unicode.utf8Encode(@intCast(ch), &ubuf) catch return;
        const pos = @min(tb.cur.*, tb.buf.items.len);
        tb.buf.insertSlice(self.alloc, pos, ubuf[0..ulen]) catch return;
        tb.cur.* = pos + ulen;
        if (self.overlay == .inline_describe) self.desc_manual_scroll = false;
        if (self.overlay == .target_picker or self.overlay == .file_search) self.picker_cursor = 0;
    }

    fn handleTextBackspace(self: *App) void {
        const tb = self.activeTextBuf();
        if (tb.cur.* == 0 or tb.buf.items.len == 0) return;
        var pos = @min(tb.cur.*, tb.buf.items.len);
        pos -= 1;
        while (pos > 0 and (tb.buf.items[pos] & 0xC0) == 0x80) : (pos -= 1) {}
        const n = tb.cur.* - pos;
        for (0..n) |_| _ = tb.buf.orderedRemove(pos);
        tb.cur.* = pos;
    }

    fn handleTextDelete(self: *App) void {
        const tb = self.activeTextBuf();
        const pos = @min(tb.cur.*, tb.buf.items.len);
        if (pos >= tb.buf.items.len) return;
        const n = std.unicode.utf8ByteSequenceLength(tb.buf.items[pos]) catch 1;
        const del = @min(n, tb.buf.items.len - pos);
        for (0..del) |_| _ = tb.buf.orderedRemove(pos);
    }

    fn handleTextLeftRight(self: *App, delta: i32) void {
        const tb = self.activeTextBuf();
        if (delta < 0) {
            if (tb.cur.* == 0) return;
            var pos = @min(tb.cur.*, tb.buf.items.len) - 1;
            while (pos > 0 and (tb.buf.items[pos] & 0xC0) == 0x80) : (pos -= 1) {}
            tb.cur.* = pos;
        } else {
            const pos = @min(tb.cur.*, tb.buf.items.len);
            if (pos >= tb.buf.items.len) return;
            const n = std.unicode.utf8ByteSequenceLength(tb.buf.items[pos]) catch 1;
            tb.cur.* = @min(pos + n, tb.buf.items.len);
        }
    }

    fn handleTextHomeEnd(self: *App, end: bool) void {
        const tb = self.activeTextBuf();
        tb.cur.* = if (end) tb.buf.items.len else 0;
    }

    fn handleTextClear(self: *App) void {
        const tb = self.activeTextBuf();
        tb.buf.clearRetainingCapacity();
        tb.cur.* = 0;
    }

    // ---- Cleanup Helpers ----

    fn clearRevisions(self: *App) void {
        for (self.revisions.items) |*r| r.deinit(self.alloc);
        self.revisions.clearRetainingCapacity();
        self.rev_offsets.clearRetainingCapacity();
    }

    fn clearSelected(self: *App) void {
        self.selected_set.clearRetainingCapacity();
        for (self.selected_ids.items) |s| self.alloc.free(s);
        self.selected_ids.clearRetainingCapacity();
    }

    fn clearPreview(self: *App) void {
        for (self.preview_lines.items) |s| self.alloc.free(s);
        self.preview_lines.clearRetainingCapacity();
    }

    fn clearDetails(self: *App) void {
        for (self.details_files.items) |f| f.deinit(self.alloc);
        self.details_files.clearRetainingCapacity();
    }

    fn clearOpSources(self: *App) void {
        self.op_source_set.clearRetainingCapacity();
        for (self.op_sources.items) |s| self.alloc.free(s);
        self.op_sources.clearRetainingCapacity();
    }

    fn clearDiff(self: *App) void {
        for (self.diff_lines.items) |s| self.alloc.free(s);
        self.diff_lines.clearRetainingCapacity();
    }

    fn clearOpLog(self: *App) void {
        for (self.oplog_rows.items) |*r| r.deinit(self.alloc);
        self.oplog_rows.clearRetainingCapacity();
    }

    fn clearEvoLog(self: *App) void {
        for (self.evolog_rows.items) |*r| r.deinit(self.alloc);
        self.evolog_rows.clearRetainingCapacity();
    }

    fn clearBookmarks(self: *App) void {
        for (self.bookmarks.items) |b| b.deinit(self.alloc);
        self.bookmarks.clearRetainingCapacity();
    }

    fn clearGitPushBookmarks(self: *App) void {
        for (self.git_push_bookmarks.items) |*b| b.deinit(self.alloc);
        self.git_push_bookmarks.clearRetainingCapacity();
    }

    fn clearRemotes(self: *App) void {
        for (self.remotes.items) |r| self.alloc.free(r);
        self.remotes.clearRetainingCapacity();
    }

    fn clearAnnotFiles(self: *App) void {
        for (self.annot_files.items) |*f| f.deinit(self.alloc);
        self.annot_files.clearRetainingCapacity();
    }

    fn clearChoose(self: *App) void {
        if (self.choose_title.len > 0) {
            self.alloc.free(self.choose_title);
            self.choose_title = &.{};
        }
        if (self.choose_extra.len > 0) {
            self.alloc.free(self.choose_extra);
            self.choose_extra = &.{};
        }
        for (self.choose_options.items) |s| self.alloc.free(s);
        self.choose_options.clearRetainingCapacity();
        for (self.choose_payloads.items) |s| self.alloc.free(s);
        self.choose_payloads.clearRetainingCapacity();
    }

    fn clearPicker(self: *App) void {
        for (self.picker_items.items) |it| {
            self.alloc.free(it.label);
            self.alloc.free(it.payload);
        }
        self.picker_items.clearRetainingCapacity();
    }
};

fn nowMs() u64 {
    return sys.monotonicNs() / 1_000_000;
}

fn firstLine(s: []const u8) []const u8 {
    const nl = std.mem.indexOfScalar(u8, s, '\n') orelse s.len;
    return s[0..nl];
}

fn containsIgnoreCase(haystack: []const u8, needle: []const u8) bool {
    if (needle.len == 0) return true;
    if (needle.len > haystack.len) return false;
    var i: usize = 0;
    while (i + needle.len <= haystack.len) : (i += 1) {
        var m = true;
        for (0..needle.len) |j| {
            if (std.ascii.toLower(haystack[i + j]) != std.ascii.toLower(needle[j])) {
                m = false;
                break;
            }
        }
        if (m) return true;
    }
    return false;
}
