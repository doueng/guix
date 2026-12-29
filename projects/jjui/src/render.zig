//! Full TUI frame renderer driving `layout_core_malm`, `nav_core_malm`, `op_core_malm`, and `screen.zig`.
const std = @import("std");
const layout_core = @import("layout_core_malm");
const nav_core = @import("nav_core_malm");
const op_core = @import("op_core_malm");
const prefix_index = @import("malm_prefix_index");
const screen_mod = @import("screen.zig");
const Screen = screen_mod.Screen;
const Style = screen_mod.Style;
const Color = screen_mod.Color;
const app_mod = @import("app.zig");
const App = app_mod.App;

const dim_style: Style = .{ .dim = true };
const marker_src_style: Style = .{ .fg = .{ .rgb = .{ .r = 0x11, .g = 0x11, .b = 0x1b } }, .bg = .{ .rgb = .{ .r = 0xf9, .g = 0xe2, .b = 0xaf } }, .bold = true };
const marker_dst_style: Style = .{ .fg = .{ .rgb = .{ .r = 0x11, .g = 0x11, .b = 0x1b } }, .bg = .{ .rgb = .{ .r = 0xa6, .g = 0xe3, .b = 0xa1 } }, .bold = true };
const marker_danger_style: Style = .{ .fg = .{ .rgb = .{ .r = 0x11, .g = 0x11, .b = 0x1b } }, .bg = .{ .rgb = .{ .r = 0xf3, .g = 0x8b, .b = 0xa8 } }, .bold = true };
const flash_ok_style: Style = .{ .fg = .{ .rgb = .{ .r = 0x11, .g = 0x11, .b = 0x1b } }, .bg = .{ .rgb = .{ .r = 0xa6, .g = 0xe3, .b = 0xa1 } }, .bold = true };
const flash_err_style: Style = .{ .fg = .{ .rgb = .{ .r = 0x11, .g = 0x11, .b = 0x1b } }, .bg = .{ .rgb = .{ .r = 0xf3, .g = 0x8b, .b = 0xa8 } }, .bold = true };
const check_style: Style = .{ .fg = .{ .rgb = .{ .r = 0xa6, .g = 0xe3, .b = 0xa1 } }, .bold = true };
const sep_style: Style = .{ .fg = .{ .rgb = .{ .r = 0x45, .g = 0x47, .b = 0x5a } } };
const help_key_style: Style = .{ .fg = .{ .rgb = .{ .r = 0xcb, .g = 0xa6, .b = 0xf7 } }, .bold = true };

pub fn drawFrame(scr: *Screen, app: *App) void {
    scr.clear();
    const view = app.topView();
    const topbar_h: u16 = if (app.overlay == .revset_edit or app.overlay == .quick_search_input or app.overlay == .set_bookmark or app.overlay == .exec_jj or app.overlay == .exec_shell or app.overlay == .password) 1 else 0;
    const status_h: u16 = if (app.status_expanded) 5 else 1;
    const preview_allowed = (view == .revisions or view == .oplog or view == .evolog) and app.preview_visible;
    const resolved = layout_core.resolve_preview_pos(app.preview_pos, preview_allowed, scr.cols, scr.rows);
    const lay = layout_core.compute_layout(scr.cols, scr.rows, resolved, app.preview_pct, topbar_h, status_h);
    app.last_main_h = lay.main.h;
    app.last_preview_w = lay.preview.w;
    app.last_preview_h = lay.preview.h;

    if (topbar_h > 0) drawTopBar(scr, app, lay.topbar);

    switch (view) {
        .revisions => drawRevisions(scr, app, lay.main),
        .diff => drawDiffView(scr, app, lay.main),
        .oplog => drawOpLogView(scr, app, lay.main),
        .evolog => drawEvoLogView(scr, app, lay.main),
        .annotation => drawAnnotationView(scr, app, lay.main),
        .command_history => drawCommandHistoryView(scr, app, lay.main),
    }

    // Separator & Preview pane
    if (lay.split == .right and lay.sep.w > 0) {
        var r: u16 = 0;
        while (r < lay.sep.h) : (r += 1) {
            scr.setCell(lay.sep.x, lay.sep.y + r, 0x2502, sep_style); // │
        }
        drawPreviewPane(scr, app, lay.preview);
    } else if (lay.split == .bottom and lay.sep.h > 0) {
        var c: u16 = 0;
        while (c < lay.sep.w) : (c += 1) {
            scr.setCell(lay.sep.x + c, lay.sep.y, 0x2500, sep_style); // ─
        }
        drawPreviewPane(scr, app, lay.preview);
    }

    // Modal dialogs
    switch (app.overlay) {
        .bookmarks => drawBookmarksModal(scr, app),
        .git => drawGitModal(scr, app),
        .git_push => drawGitPushModal(scr, app),
        .choose => drawChooseModal(scr, app),
        .confirm, .inline_describe_confirm, .annotation_confirm => drawConfirmModal(scr, app),
        .help => drawHelpModal(scr, app),
        .target_picker => drawTargetPickerModal(scr, app),
        .file_search => drawFileSearchModal(scr, app),
        else => {},
    }

    // Status bar
    drawStatusBar(scr, app, lay.status);

    // Flash message (hidden when command_history is top view, proved by Malm `flash_visible`!)
    if (op_core.flash_visible(view, app.flash_text.len > 0)) {
        drawFlash(scr, app);
    }
}

fn drawTopBar(scr: *Screen, app: *App, rect: layout_core.Rect) void {
    const label: []const u8 = switch (app.overlay) {
        .revset_edit => "revset: ",
        .quick_search_input => "search: ",
        .set_bookmark => "bookmark: ",
        .exec_jj => "jj: ",
        .exec_shell => "$ ",
        .password => app.password_prompt,
        else => "",
    };
    var x = scr.writePlain(rect.x, rect.y, rect.w, label, .{ .bold = true });
    const avail = if (x < rect.x + rect.w) (rect.x + rect.w) - x else 0;
    if (app.overlay == .password) {
        var k: usize = 0;
        while (k < app.input_buf.items.len and x < rect.x + rect.w) : (k += 1) {
            scr.setCell(x, rect.y, '*', .{});
            x += 1;
        }
        scr.cursor_visible = true;
        scr.cursor_x = x;
        scr.cursor_y = rect.y;
    } else {
        const text = app.input_buf.items;
        _ = scr.writePlain(x, rect.y, avail, text, .{});
        const cur_col: u16 = @intCast(@min(app.input_cursor, text.len));
        scr.cursor_visible = true;
        scr.cursor_x = @min(rect.x + rect.w -| 1, x +| cur_col);
        scr.cursor_y = rect.y;
    }
}

const RenderLine = struct {
    kind: enum {
        rev_line,
        inline_desc_line,
        detail_file_line,
        op_marker_line,
    },
    rev_idx: usize,
    sub_idx: usize = 0,
    is_cursor_line: bool = false,
};

fn drawRevisions(scr: *Screen, app: *App, rect: layout_core.Rect) void {
    if (rect.h == 0 or rect.w == 0) return;
    if (app.revisions.items.len == 0) {
        _ = scr.writePlain(rect.x, rect.y, rect.w, "(no revisions)", dim_style);
        return;
    }

    // O(log N + H) virtual list rendering via prefix-sum offsets + Z3-verified
    // malm_prefix_index.locate_offset (materializes only visible `rect.h` rows).
    const offsets = app.ensureRevOffsets();
    const n_revs = app.revisions.items.len;
    const cur_valid = app.rev_cursor < n_revs;
    const cur_idx: usize = if (cur_valid) app.rev_cursor else 0;
    const has_op_marker: u64 = if (cur_valid and (app.overlay == .rebase or app.overlay == .squash or app.overlay == .revert or app.overlay == .duplicate or app.overlay == .abandon)) 1 else 0;
    const cur_insert_at: usize = if (cur_valid) app.revisions.items[cur_idx].insertBeforeElidedIdx() else 0;
    const extra_desc: u64 = if (cur_valid and cur_insert_at > 0 and (app.overlay == .inline_describe or app.overlay == .inline_describe_confirm)) app.inlineDescLineCount() else 0;
    const extra_details: u64 = if (cur_valid and app.overlay == .details) app.details_files.items.len else 0;
    const cur_extra: u64 = has_op_marker + extra_desc + extra_details;

    const total_lines_u64: u64 = if (offsets.len == n_revs + 1) offsets[n_revs] + cur_extra else 0;
    const total_lines: u32 = @intCast(total_lines_u64);
    const target_start: u32 = if (cur_valid and offsets.len == n_revs + 1) @intCast(offsets[cur_idx]) else 0;
    const target_end: u32 = if (cur_valid and offsets.len == n_revs + 1) @intCast(offsets[cur_idx + 1] + cur_extra) else 1;
    const desc_cursor_vline: u32 = if (extra_desc > 0) @intCast(@as(u64, target_start) + has_op_marker + 1 + app.inlineDescCursorLine()) else 0;

    if (app.overlay == .inline_describe or app.overlay == .inline_describe_confirm) {
        if (!app.desc_manual_scroll) {
            app.rev_scroll = nav_core.ensure_span_visible(
                app.rev_scroll,
                desc_cursor_vline,
                @min(desc_cursor_vline + 1, total_lines),
                rect.h,
                total_lines,
            );
        } else {
            app.rev_scroll = nav_core.scroll_clamp(app.rev_scroll, total_lines, rect.h);
        }
    } else {
        app.rev_scroll = nav_core.ensure_span_visible(app.rev_scroll, target_start, target_end, rect.h, total_lines);
    }

    const scroll_u64: u64 = app.rev_scroll;
    var start_ridx: usize = n_revs;
    var skip_in_rev: u64 = 0;
    if (offsets.len == n_revs + 1 and scroll_u64 < total_lines_u64) {
        if (cur_valid and scroll_u64 >= target_start and scroll_u64 < target_end) {
            start_ridx = cur_idx;
            skip_in_rev = scroll_u64 - target_start;
        } else {
            const base_q = if (cur_valid and scroll_u64 >= target_end) scroll_u64 - cur_extra else scroll_u64;
            if (prefix_index.locate_offset(offsets, base_q)) |hit| {
                start_ridx = hit.idx;
                skip_in_rev = hit.sub_offset;
            }
        }
    }

    var vlines: std.ArrayList(RenderLine) = .empty;
    defer vlines.deinit(app.alloc);
    vlines.ensureTotalCapacity(app.alloc, rect.h) catch {};

    var ridx: usize = start_ridx;
    while (ridx < n_revs and vlines.items.len < rect.h) : (ridx += 1) {
        const row = &app.revisions.items[ridx];
        const is_cur = (ridx == app.rev_cursor);
        const insert_at = row.insertBeforeElidedIdx();
        var emitted: u64 = 0;

        if (is_cur and has_op_marker > 0) {
            if (emitted >= skip_in_rev and vlines.items.len < rect.h) {
                vlines.append(app.alloc, .{ .kind = .op_marker_line, .rev_idx = ridx }) catch {};
            }
            emitted += 1;
        }

        var li: usize = 0;
        while (li < insert_at and vlines.items.len < rect.h) : (li += 1) {
            if (emitted >= skip_in_rev and vlines.items.len < rect.h) {
                vlines.append(app.alloc, .{ .kind = .rev_line, .rev_idx = ridx, .sub_idx = li }) catch {};
            }
            emitted += 1;
            if (is_cur and li == 0 and (app.overlay == .inline_describe or app.overlay == .inline_describe_confirm)) {
                const desc_lines = app.inlineDescLineCount();
                const cur_line = app.inlineDescCursorLine();
                var dl: usize = 0;
                while (dl < desc_lines and vlines.items.len < rect.h) : (dl += 1) {
                    if (emitted >= skip_in_rev and vlines.items.len < rect.h) {
                        vlines.append(app.alloc, .{
                            .kind = .inline_desc_line,
                            .rev_idx = ridx,
                            .sub_idx = dl,
                            .is_cursor_line = (dl == cur_line),
                        }) catch {};
                    }
                    emitted += 1;
                }
            }
        }

        if (is_cur and app.overlay == .details) {
            for (app.details_files.items, 0..) |_, fi| {
                if (vlines.items.len >= rect.h) break;
                if (emitted >= skip_in_rev) {
                    vlines.append(app.alloc, .{
                        .kind = .detail_file_line,
                        .rev_idx = ridx,
                        .sub_idx = fi,
                        .is_cursor_line = (fi == app.details_cursor),
                    }) catch {};
                }
                emitted += 1;
            }
        }

        while (li < row.lines.items.len and vlines.items.len < rect.h) : (li += 1) {
            if (emitted >= skip_in_rev) {
                vlines.append(app.alloc, .{ .kind = .rev_line, .rev_idx = ridx, .sub_idx = li }) catch {};
            }
            emitted += 1;
        }
        skip_in_rev = 0;
    }

    const sel_bg: Color = if (app.cfg.selected_style.bg) |bg| .{ .rgb = bg } else .{ .ansi256 = 237 };

    var row_y: u16 = 0;
    while (row_y < rect.h) : (row_y += 1) {
        if (row_y >= vlines.items.len) break;
        const vl = vlines.items[row_y];
        const rev = &app.revisions.items[vl.rev_idx];
        const y = rect.y + row_y;
        const is_cur = (vl.rev_idx == app.rev_cursor);

        switch (vl.kind) {
            .op_marker_line => {
                const cx = scr.writePlain(rect.x, y, rect.w, rev.extended_gutter, dim_style);
                const marker: []const u8 = switch (app.overlay) {
                    .rebase => switch (app.rebase_target) {
                        .onto => "<< onto >>",
                        .after => "<< after >>",
                        .before => "<< before >>",
                        .insert => "<< insert >> between",
                    },
                    .squash => "<< into >>",
                    .abandon => if (app.abandon_descendants) "<< abandon descendants of >>" else "<< abandon >>",
                    .revert => "<< revert >>",
                    .duplicate => "<< duplicate >>",
                    else => "",
                };
                const mst = if (app.overlay == .abandon) marker_danger_style else marker_dst_style;
                if (cx < rect.x + rect.w) {
                    _ = scr.writePlain(cx, y, (rect.x + rect.w) - cx, marker, mst);
                }
            },
            .rev_line => {
                const line = &rev.lines.items[vl.sub_idx];
                const hl_bg: ?Color = if (is_cur and line.is_highlightable and app.overlay != .details and app.overlay != .inline_describe) sel_bg else null;
                if (hl_bg) |bg| {
                    scr.fillRect(rect.x, y, rect.w, 1, ' ', .{ .bg = bg });
                }
                var cx = scr.writeAnsi(rect.x, y, rect.w, line.gutter_raw, .{}, hl_bg, 0, "");
                // Selection checkmark `✓` directly on the commit header line (above description)!
                if (vl.sub_idx == 0 and app.isSelected(rev.commit.effectiveId()) and cx + 2 <= rect.x + rect.w) {
                    var cst = check_style;
                    if (hl_bg) |bg| cst.bg = bg;
                    scr.setCell(cx, y, 0x2713, cst); // ✓
                    scr.setCell(cx + 1, y, ' ', .{ .bg = hl_bg orelse .default });
                    cx += 2;
                }
                // Rebase / squash / abandon badges on header line
                if (vl.sub_idx == 0) {
                    if (app.overlay == .rebase and app.rebase_target == .insert) {
                        if (is_cur) {
                            cx = scr.writePlain(cx, y, (rect.x + rect.w) -| cx, "<< before this >> ", marker_dst_style);
                        } else if (app.rebase_insert_after_id.len > 0 and std.mem.eql(u8, rev.commit.effectiveId(), app.rebase_insert_after_id)) {
                            cx = scr.writePlain(cx, y, (rect.x + rect.w) -| cx, "<< after this >> ", marker_src_style);
                        }
                    } else if (app.overlay == .rebase and app.isOpSource(rev.commit.effectiveId())) {
                        cx = scr.writePlain(cx, y, (rect.x + rect.w) -| cx, "<< move >> ", marker_src_style);
                    } else if (app.overlay == .squash and app.isOpSource(rev.commit.effectiveId())) {
                        cx = scr.writePlain(cx, y, (rect.x + rect.w) -| cx, "<< from >> ", marker_src_style);
                    }
                }
                const avail = (rect.x + rect.w) -| cx;
                _ = scr.writeAnsi(cx, y, avail, line.body_raw, .{}, hl_bg, 0, app.quick_search_query.items);
            },
            .inline_desc_line => {
                const gx = scr.writePlain(rect.x, y, rect.w, rev.extended_gutter, dim_style);
                const avail = (rect.x + rect.w) -| gx;
                scr.fillRect(gx, y, avail, 1, ' ', .{ .bg = sel_bg });
                const dline = app.inlineDescLineSlice(vl.sub_idx);
                _ = scr.writePlain(gx, y, avail, dline, .{ .bg = sel_bg });
                if (vl.is_cursor_line and app.overlay == .inline_describe) {
                    const col_in_line: u16 = @intCast(@min(app.inlineDescCursorCol(), avail -| 1));
                    scr.cursor_visible = true;
                    scr.cursor_x = gx + col_in_line;
                    scr.cursor_y = y;
                }
            },
            .detail_file_line => {
                const f = &app.details_files.items[vl.sub_idx];
                const f_bg: ?Color = if (vl.is_cursor_line) sel_bg else null;
                if (f_bg) |bg| scr.fillRect(rect.x, y, rect.w, 1, ' ', .{ .bg = bg });
                var cx = scr.writePlain(rect.x, y, rect.w, rev.extended_gutter, .{ .dim = true, .bg = f_bg orelse .default });
                if (f.selected and cx + 2 <= rect.x + rect.w) {
                    scr.setCell(cx, y, 0x2713, .{ .fg = check_style.fg, .bg = f_bg orelse .default, .bold = true });
                    cx += 2;
                }
                const st_color: Color = switch (f.status) {
                    'A' => .{ .ansi16 = 2 },
                    'D' => .{ .ansi16 = 1 },
                    else => .{ .ansi16 = 3 },
                };
                if (cx + 2 <= rect.x + rect.w) {
                    scr.setCell(cx, y, f.status, .{ .fg = st_color, .bg = f_bg orelse .default, .bold = true });
                    scr.setCell(cx + 1, y, ' ', .{ .bg = f_bg orelse .default });
                    cx += 2;
                }
                _ = scr.writePlain(cx, y, (rect.x + rect.w) -| cx, f.path, .{ .bg = f_bg orelse .default });
            },
        }
    }
}

fn drawPreviewPane(scr: *Screen, app: *App, rect: layout_core.Rect) void {
    if (rect.w == 0 or rect.h == 0) return;
    const total: u32 = @intCast(app.preview_lines.items.len);
    app.preview_scroll = nav_core.scroll_clamp(app.preview_scroll, total, rect.h);
    var r: u16 = 0;
    while (r < rect.h) : (r += 1) {
        const idx = @as(usize, app.preview_scroll) + @as(usize, r);
        if (idx >= app.preview_lines.items.len) break;
        _ = scr.writeAnsi(rect.x, rect.y + r, rect.w, app.preview_lines.items[idx], .{}, null, 0, "");
    }
}

fn drawDiffView(scr: *Screen, app: *App, rect: layout_core.Rect) void {
    if (rect.w == 0 or rect.h == 0) return;
    const total: u32 = @intCast(app.diff_lines.items.len);
    app.diff_scroll = nav_core.scroll_clamp(app.diff_scroll, total, rect.h);
    var r: u16 = 0;
    while (r < rect.h) : (r += 1) {
        const idx = @as(usize, app.diff_scroll) + @as(usize, r);
        if (idx >= app.diff_lines.items.len) break;
        _ = scr.writeAnsi(rect.x, rect.y + r, rect.w, app.diff_lines.items[idx], .{}, null, app.diff_hscroll, "");
    }
}

fn drawOpLogView(scr: *Screen, app: *App, rect: layout_core.Rect) void {
    if (rect.w == 0 or rect.h == 0) return;
    const sel_bg: Color = if (app.cfg.selected_style.bg) |bg| .{ .rgb = bg } else .{ .ansi256 = 237 };
    var flat_y: u32 = 0;
    var cur_start: u32 = 0;
    var cur_end: u32 = 1;
    for (app.oplog_rows.items, 0..) |*row, i| {
        if (i == app.oplog_cursor) {
            cur_start = flat_y;
            cur_end = flat_y + @as(u32, @intCast(row.lines.items.len));
        }
        flat_y += @intCast(row.lines.items.len);
    }
    app.oplog_scroll = nav_core.ensure_span_visible(app.oplog_scroll, cur_start, cur_end, rect.h, flat_y);

    var line_no: u32 = 0;
    for (app.oplog_rows.items, 0..) |*row, ridx| {
        const is_cur = (ridx == app.oplog_cursor);
        for (row.lines.items) |l| {
            if (line_no >= app.oplog_scroll and line_no < app.oplog_scroll + rect.h) {
                const y: u16 = rect.y + @as(u16, @intCast(line_no - app.oplog_scroll));
                const bg: ?Color = if (is_cur) sel_bg else null;
                if (bg) |b| scr.fillRect(rect.x, y, rect.w, 1, ' ', .{ .bg = b });
                _ = scr.writeAnsi(rect.x, y, rect.w, l, .{}, bg, 0, app.quick_search_query.items);
            }
            line_no += 1;
        }
    }
}

fn drawEvoLogView(scr: *Screen, app: *App, rect: layout_core.Rect) void {
    if (rect.w == 0 or rect.h == 0) return;
    const sel_bg: Color = if (app.cfg.selected_style.bg) |bg| .{ .rgb = bg } else .{ .ansi256 = 237 };
    var line_no: u32 = 0;
    for (app.evolog_rows.items, 0..) |*row, ridx| {
        const is_cur = (ridx == app.evolog_cursor);
        for (row.lines.items) |l| {
            if (line_no < rect.h) {
                const y: u16 = rect.y + @as(u16, @intCast(line_no));
                const bg: ?Color = if (is_cur) sel_bg else null;
                if (bg) |b| scr.fillRect(rect.x, y, rect.w, 1, ' ', .{ .bg = b });
                _ = scr.writeAnsi(rect.x, y, rect.w, l.raw, .{}, bg, 0, "");
            }
            line_no += 1;
        }
    }
}

fn drawAnnotationView(scr: *Screen, app: *App, rect: layout_core.Rect) void {
    if (rect.w == 0 or rect.h < 2) return;
    // Header line: "<file>[ [full]]  (<rev_desc>)  <N> annotations"
    var hdr_buf: [512]u8 = undefined;
    const fname = app.currentAnnotFileName();
    const mode_tag: []const u8 = if (app.annot_full_mode) " [full]" else "";
    const n_annot = app.countAnnotationsForRev(app.annot_rev_idx);
    const hdr = std.fmt.bufPrint(&hdr_buf, "{s}{s}  {s}  {d} annotations", .{
        fname, mode_tag, app.annot_rev_desc, n_annot,
    }) catch fname;
    scr.fillRect(rect.x, rect.y, rect.w, 1, ' ', Style.fromColorSpec(app.cfg.status_title));
    _ = scr.writePlain(rect.x + 1, rect.y, rect.w -| 1, hdr, Style.fromColorSpec(app.cfg.status_title));

    const body_y = rect.y + 1;
    const body_h = rect.h - 1;
    const lines = app.currentAnnotLines();
    if (lines.len == 0) {
        _ = scr.writePlain(rect.x, body_y, rect.w, "(no file content)", dim_style);
        return;
    }

    const sel_bg: Color = if (app.cfg.selected_style.bg) |bg| .{ .rgb = bg } else .{ .ansi256 = 237 };
    const sel_lo = @min(app.annot_anchor, app.annot_cursor);
    const sel_hi = @max(app.annot_anchor, app.annot_cursor);

    // Flatten source lines + inline comments + active editor draft.
    const Item = struct { kind: enum { code, comment, editor }, idx: usize };
    var items: std.ArrayList(Item) = .empty;
    defer items.deinit(app.alloc);

    var cur_vrow: u32 = 0;
    for (lines, 0..) |_, li| {
        if (li == app.annot_cursor) cur_vrow = @intCast(items.items.len);
        items.append(app.alloc, .{ .kind = .code, .idx = li }) catch {};
        // Comments anchored at end_line == li
        for (app.annotations.items, 0..) |*an, ai| {
            if (an.rev_idx == app.annot_rev_idx and std.mem.eql(u8, an.file_path, fname) and an.end_line == li) {
                items.append(app.alloc, .{ .kind = .comment, .idx = ai }) catch {};
            }
        }
        if (app.overlay == .annotation_editor and li == sel_hi) {
            cur_vrow = @intCast(items.items.len);
            items.append(app.alloc, .{ .kind = .editor, .idx = li }) catch {};
        }
    }

    const total: u32 = @intCast(items.items.len);
    app.annot_scroll = nav_core.ensure_span_visible(app.annot_scroll, cur_vrow, @min(cur_vrow + 1, total), body_h, total);

    var r: u16 = 0;
    while (r < body_h) : (r += 1) {
        const idx = @as(usize, app.annot_scroll) + @as(usize, r);
        if (idx >= items.items.len) break;
        const it = items.items[idx];
        const y = body_y + r;
        switch (it.kind) {
            .code => {
                const ln = &lines[it.idx];
                const in_sel = (it.idx >= sel_lo and it.idx <= sel_hi);
                const bg: ?Color = if (in_sel) sel_bg else null;
                if (bg) |b| scr.fillRect(rect.x, y, rect.w, 1, ' ', .{ .bg = b });
                var lnbuf: [16]u8 = undefined;
                const lnum = if (ln.new_line > 0) ln.new_line else ln.old_line;
                const prefix = std.fmt.bufPrint(&lnbuf, "{d:>4} {c}", .{ lnum, ln.prefix }) catch "     ";
                const fg: Color = switch (ln.prefix) {
                    '+' => .{ .ansi16 = 2 },
                    '-' => .{ .ansi16 = 1 },
                    else => .default,
                };
                const cx = scr.writePlain(rect.x, y, rect.w, prefix, .{ .fg = fg, .bg = bg orelse .default });
                _ = scr.writePlain(cx, y, (rect.x + rect.w) -| cx, ln.text, .{ .fg = fg, .bg = bg orelse .default });
            },
            .comment => {
                const an = &app.annotations.items[it.idx];
                var cbuf: [512]u8 = undefined;
                const cstr = std.fmt.bufPrint(&cbuf, "  comment: {s}", .{an.body}) catch "  comment:";
                _ = scr.writePlain(rect.x, y, rect.w, cstr, marker_src_style);
            },
            .editor => {
                scr.fillRect(rect.x, y, rect.w, 1, ' ', .{ .bg = sel_bg });
                const prefix = "  edit (alt+enter save): ";
                const cx = scr.writePlain(rect.x, y, rect.w, prefix, .{ .fg = .{ .rgb = .{ .r = 0xcb, .g = 0xa6, .b = 0xf7 } }, .bg = sel_bg, .bold = true });
                const avail = (rect.x + rect.w) -| cx;
                const txt = app.input_buf.items;
                const vis_start: usize = if (app.input_cursor > avail -| 1 and avail > 1) app.input_cursor - (avail - 1) else 0;
                _ = scr.writePlain(cx, y, avail, txt[vis_start..], .{ .bg = sel_bg });
                scr.cursor_visible = true;
                scr.cursor_x = @min(rect.x + rect.w -| 1, cx +| @as(u16, @intCast(app.input_cursor - vis_start)));
                scr.cursor_y = y;
            },
        }
    }
}

fn drawCommandHistoryView(scr: *Screen, app: *App, rect: layout_core.Rect) void {
    if (rect.w == 0 or rect.h == 0) return;
    if (app.cmd_history.items.len == 0) {
        _ = scr.writePlain(rect.x, rect.y, rect.w, "(no commands yet)", dim_style);
        return;
    }
    const sel_bg: Color = if (app.cfg.selected_style.bg) |bg| .{ .rgb = bg } else .{ .ansi256 = 237 };
    var r: u16 = 0;
    while (r < rect.h and r < app.cmd_history.items.len) : (r += 1) {
        const y = rect.y + r;
        const is_cur = (r == app.cmd_history_cursor);
        if (is_cur) scr.fillRect(rect.x, y, rect.w, 1, ' ', .{ .bg = sel_bg });
        _ = scr.writePlain(rect.x, y, rect.w, app.cmd_history.items[r], .{ .bg = if (is_cur) sel_bg else .default });
    }
}

fn drawBookmarksModal(scr: *Screen, app: *App) void {
    const rect = layout_core.center_modal_rect(scr.cols, scr.rows, 68, 18);
    const border_st = Style.fromColorSpec(app.cfg.choose_border);
    const title_st = Style.fromColorSpec(app.cfg.choose_title);
    const sel_st = Style.fromColorSpec(app.cfg.choose_selected);
    scr.drawBox(rect.x, rect.y, rect.w, rect.h, " Bookmark Operations ", border_st, title_st, .{});
    if (rect.w <= 4 or rect.h <= 4) return;
    var rbuf: [128]u8 = undefined;
    const rem_str = std.fmt.bufPrint(&rbuf, "Remote: {s}  (d:delete m:move f:forget t:track u:untrack tab:remote)", .{app.currentRemote()}) catch "";
    _ = scr.writePlain(rect.x + 2, rect.y + 1, rect.w - 4, rem_str, dim_style);

    const list_h = rect.h - 3;
    var row: u16 = 0;
    while (row < list_h and row < app.bookmarks.items.len) : (row += 1) {
        const b = &app.bookmarks.items[row];
        const is_cur = (row == app.bookmarks_cursor);
        const y = rect.y + 2 + row;
        if (is_cur) scr.fillRect(rect.x + 1, y, rect.w - 2, 1, ' ', sel_st);
        var line_buf: [256]u8 = undefined;
        const label = if (b.remote.len > 0)
            std.fmt.bufPrint(&line_buf, "{s}@{s} ({s})", .{ b.name, b.remote, b.commit_id }) catch b.name
        else
            std.fmt.bufPrint(&line_buf, "{s} ({s})", .{ b.name, b.commit_id }) catch b.name;
        _ = scr.writePlain(rect.x + 2, y, rect.w - 4, label, if (is_cur) sel_st else .{});
    }
}

fn drawGitModal(scr: *Screen, app: *App) void {
    const rect = layout_core.center_modal_rect(scr.cols, scr.rows, 64, 9);
    const border_st = Style.fromColorSpec(app.cfg.choose_border);
    const title_st = Style.fromColorSpec(app.cfg.choose_title);
    const sel_st = Style.fromColorSpec(app.cfg.choose_selected);
    scr.drawBox(rect.x, rect.y, rect.w, rect.h, " Git Operations ", border_st, title_st, .{});
    if (rect.w <= 4 or rect.h <= 4) return;
    var rbuf: [128]u8 = undefined;
    const rem = std.fmt.bufPrint(&rbuf, "Remote: {s}  (tab: remote)", .{app.currentRemote()}) catch "Remote: origin";
    _ = scr.writePlain(rect.x + 2, rect.y + 1, rect.w - 4, rem, .{ .bold = true });

    const opts = [_][]const u8{
        "p  git push",
        "f  git fetch",
    };
    for (opts, 0..) |o, i| {
        const y = rect.y + 3 + @as(u16, @intCast(i));
        const is_cur = (i == app.git_cursor);
        if (is_cur) scr.fillRect(rect.x + 1, y, rect.w - 2, 1, ' ', sel_st);
        _ = scr.writePlain(rect.x + 2, y, rect.w - 4, o, if (is_cur) sel_st else .{});
    }
}

fn drawGitPushModal(scr: *Screen, app: *App) void {
    const total: u32 = @intCast(app.git_push_bookmarks.items.len);
    const want_h: u16 = @intCast(@min(@max(total + 5, 8), 20));
    const want_w: u16 = @intCast(@min(@max(scr.cols -| 8, 56), 84));
    const rect = layout_core.center_modal_rect(scr.cols, scr.rows, want_w, want_h);
    const border_st = Style.fromColorSpec(app.cfg.choose_border);
    const title_st = Style.fromColorSpec(app.cfg.choose_title);
    const sel_st = Style.fromColorSpec(app.cfg.choose_selected);
    scr.drawBox(rect.x, rect.y, rect.w, rect.h, " Git Push ", border_st, title_st, .{});
    if (rect.w <= 4 or rect.h <= 5) return;

    const rem_name = app.currentRemote();
    var rbuf: [160]u8 = undefined;
    const header = std.fmt.bufPrint(&rbuf, "Remote: {s}  (enter:push space:select 1-9:quick tab:remote)", .{rem_name}) catch "Remote: origin";
    _ = scr.writePlain(rect.x + 2, rect.y + 1, rect.w - 4, header, dim_style);

    const list_y = rect.y + 3;
    const list_h: u16 = rect.h - 4;
    if (total == 0) {
        _ = scr.writePlain(rect.x + 2, list_y, rect.w - 4, "(no local bookmarks)", dim_style);
        return;
    }

    app.git_push_scroll = nav_core.ensure_span_visible(
        app.git_push_scroll,
        app.git_push_cursor,
        app.git_push_cursor + 1,
        list_h,
        total,
    );

    var row: u16 = 0;
    while (row < list_h) : (row += 1) {
        const idx: usize = app.git_push_scroll + row;
        if (idx >= app.git_push_bookmarks.items.len) break;
        const b = &app.git_push_bookmarks.items[idx];
        const is_cur = (idx == app.git_push_cursor);
        const y = list_y + row;
        if (is_cur) scr.fillRect(rect.x + 1, y, rect.w - 2, 1, ' ', sel_st);

        const status = b.statusForRemote(rem_name);
        const mark: []const u8 = if (b.selected) "[x]" else "[ ]";
        var nbuf: [8]u8 = undefined;
        const num_prefix: []const u8 = if (idx < 9)
            std.fmt.bufPrint(&nbuf, "{d}. ", .{idx + 1}) catch "   "
        else
            "   ";

        var lbuf: [320]u8 = undefined;
        const line = if (b.present and b.commit_id.len > 0 and b.description.len > 0)
            std.fmt.bufPrint(&lbuf, "{s}{s} {s}  [{s}]  {s} {s}", .{ num_prefix, mark, b.name, status, b.commit_id, b.description }) catch b.name
        else if (b.present and b.commit_id.len > 0)
            std.fmt.bufPrint(&lbuf, "{s}{s} {s}  [{s}]  {s}", .{ num_prefix, mark, b.name, status, b.commit_id }) catch b.name
        else
            std.fmt.bufPrint(&lbuf, "{s}{s} {s}  [{s}]", .{ num_prefix, mark, b.name, status }) catch b.name;

        const row_st = if (is_cur)
            sel_st
        else if (b.selected)
            check_style
        else if (std.mem.eql(u8, status, "synced"))
            dim_style
        else
            Style{};
        _ = scr.writePlain(rect.x + 2, y, rect.w - 4, line, row_st);
    }
}

fn drawChooseModal(scr: *Screen, app: *App) void {
    const want_h: u16 = @intCast(@min(app.choose_options.items.len + 4, 22));
    var max_len: usize = app.choose_title.len + 6;
    for (app.choose_options.items) |opt| max_len = @max(max_len, opt.len + 10);
    const want_w: u16 = @intCast(@min(@max(max_len, 36), scr.cols -| 4));
    const rect = layout_core.center_modal_rect(scr.cols, scr.rows, want_w, @max(want_h, 6));
    const border_st = Style.fromColorSpec(app.cfg.choose_border);
    const title_st = Style.fromColorSpec(app.cfg.choose_title);
    const sel_st = Style.fromColorSpec(app.cfg.choose_selected);

    scr.drawBox(rect.x, rect.y, rect.w, rect.h, "", border_st, title_st, .{});
    if (rect.w <= 4 or rect.h <= 4) return;
    _ = scr.writePlain(rect.x + 2, rect.y + 1, rect.w - 4, std.mem.trim(u8, app.choose_title, " "), title_st);
    const inner_h = rect.h - 3;
    var row: u16 = 0;
    while (row < inner_h and row < app.choose_options.items.len) : (row += 1) {
        const y = rect.y + 2 + row;
        const is_cur = (row == app.choose_cursor);
        if (is_cur) scr.fillRect(rect.x + 1, y, rect.w - 2, 1, ' ', sel_st);
        var lbuf: [256]u8 = undefined;
        const opt = app.choose_options.items[row];
        const text = if (app.choose_ordered and row < 9)
            std.fmt.bufPrint(&lbuf, " {d}. {s}", .{ row + 1, opt }) catch opt
        else
            opt;
        _ = scr.writePlain(rect.x + 2, y, rect.w - 4, text, if (is_cur) sel_st else .{});
    }
}

fn drawConfirmModal(scr: *Screen, app: *App) void {
    const want_w: u16 = @intCast(@min(@max(app.confirm_prompt.len + 8, 44), scr.cols -| 4));
    const rect = layout_core.center_modal_rect(scr.cols, scr.rows, want_w, 6);
    const border_st = Style.fromColorSpec(app.cfg.choose_border);
    const title_st = Style.fromColorSpec(app.cfg.choose_title);
    const sel_st = Style.fromColorSpec(app.cfg.choose_selected);

    scr.drawBox(rect.x, rect.y, rect.w, rect.h, " Confirm ", border_st, title_st, .{});
    if (rect.w <= 4 or rect.h <= 4) return;
    _ = scr.writePlain(rect.x + 2, rect.y + 1, rect.w - 4, app.confirm_prompt, .{ .bold = true });

    var cx = rect.x + 2;
    for (app.confirm_labels[0..app.confirm_count], 0..) |lbl, i| {
        const is_cur = (i == app.confirm_choice);
        var bbuf: [64]u8 = undefined;
        const btn = std.fmt.bufPrint(&bbuf, " [{s}] ", .{lbl}) catch lbl;
        cx = scr.writePlain(cx, rect.y + 3, (rect.x + rect.w - 2) -| cx, btn, if (is_cur) sel_st else .{});
        cx += 1;
    }
}

fn drawTargetPickerModal(scr: *Screen, app: *App) void {
    const rect = layout_core.center_modal_rect(scr.cols, scr.rows, 68, 16);
    const border_st = Style.fromColorSpec(app.cfg.choose_border);
    const title_st = Style.fromColorSpec(app.cfg.choose_title);
    const sel_st = Style.fromColorSpec(app.cfg.choose_selected);
    scr.drawBox(rect.x, rect.y, rect.w, rect.h, " target picker ", border_st, title_st, .{});
    if (rect.w <= 4 or rect.h <= 4) return;

    const px = scr.writePlain(rect.x + 2, rect.y + 1, rect.w - 4, "> ", .{ .bold = true });
    _ = scr.writePlain(px, rect.y + 1, (rect.x + rect.w - 2) -| px, app.input_buf.items, .{});

    var shown: u16 = 0;
    const max_rows = rect.h - 3;
    const q = app.input_buf.items;
    var match_idx: usize = 0;
    for (app.picker_items.items) |item| {
        if (q.len > 0 and !containsIgnoreCase(item.label, q)) continue;
        if (shown < max_rows) {
            const y = rect.y + 2 + shown;
            const is_cur = (match_idx == app.picker_cursor);
            if (is_cur) scr.fillRect(rect.x + 1, y, rect.w - 2, 1, ' ', sel_st);
            _ = scr.writePlain(rect.x + 2, y, rect.w - 4, item.label, if (is_cur) sel_st else .{});
            shown += 1;
        }
        match_idx += 1;
    }
}

fn drawFileSearchModal(scr: *Screen, app: *App) void {
    drawTargetPickerModal(scr, app);
}

fn drawHelpModal(scr: *Screen, app: *App) void {
    const rect = layout_core.center_modal_rect(scr.cols, scr.rows, 72, 20);
    const border_st = Style.fromColorSpec(app.cfg.choose_border);
    const title_st = Style.fromColorSpec(app.cfg.choose_title);
    scr.drawBox(rect.x, rect.y, rect.w, rect.h, " Help (Esc to close) ", border_st, title_st, .{});
    if (rect.w <= 4 or rect.h <= 4) return;
    const lines = [_][]const u8{
        "j/k         move down/up          Space   toggle select",
        "Enter       inline describe       l       details (files)",
        "p / P       toggle preview/bottom d       diff view",
        "M-j / M-k   scroll preview",
        "n / c / e   new / commit / edit   a       abandon",
        "r / S       rebase / squash       u / U   undo / redo",
        "b / B / g   bookmarks / set / git o / v   oplog / evolog",
        "L / /       revset / quick search C       annotations",
        "w / X / M-r repo pick / rm ws / rebase-all",
        "? / F1      expand status / help  q       quit",
    };
    const inner_h = rect.h - 2;
    var r: u16 = 0;
    while (r < inner_h and (app.help_scroll + r) < lines.len) : (r += 1) {
        _ = scr.writePlain(rect.x + 2, rect.y + 1 + r, rect.w - 4, lines[app.help_scroll + r], .{});
    }
}

fn drawStatusBar(scr: *Screen, app: *App, rect: layout_core.Rect) void {
    if (rect.h == 0 or rect.w == 0) return;
    const view = app.topView();

    if (app.status_expanded and rect.h >= 2) {
        scr.fillRect(rect.x, rect.y, rect.w, rect.h - 1, ' ', .{});
        if (app.overlay == .bookmarks) {
            _ = scr.writePlain(rect.x + 1, rect.y, rect.w -| 1, "Bookmarks", .{ .bold = true });
            _ = scr.writePlain(rect.x + 1, rect.y + 1, rect.w -| 1, "m move   d delete   f forget   t track   u untrack   tab next remote   esc close help", help_key_style);
        } else if (app.overlay == .git) {
            _ = scr.writePlain(rect.x + 1, rect.y, rect.w -| 1, "Git", .{ .bold = true });
            _ = scr.writePlain(rect.x + 1, rect.y + 1, rect.w -| 1, "p push bookmarks   f fetch   tab next remote   esc close help", help_key_style);
        } else if (app.overlay == .git_push) {
            _ = scr.writePlain(rect.x + 1, rect.y, rect.w -| 1, "Git Push", .{ .bold = true });
            _ = scr.writePlain(rect.x + 1, rect.y + 1, rect.w -| 1, "j/k move   space select   enter push   1-9 quick push   tab next remote   esc close help", help_key_style);
        } else if (view == .annotation) {
            _ = scr.writePlain(rect.x + 1, rect.y, rect.w -| 1, "Annotation", .{ .bold = true });
            _ = scr.writePlain(rect.x + 1, rect.y + 1, rect.w -| 1, "c comment   x delete comment   y copy annotations   shift+x clear comments   esc close help", help_key_style);
        } else {
            _ = scr.writePlain(rect.x + 1, rect.y, rect.w -| 1, "Revisions", .{ .bold = true });
            _ = scr.writePlain(rect.x + 1, rect.y + 1, rect.w -| 1, "j/k move   enter describe   p preview   d diff   r rebase   S squash   a abandon   esc close help", help_key_style);
        }
    }

    const bar_y = rect.y + rect.h - 1;
    const title_st = Style.fromColorSpec(app.cfg.status_title);
    const mode_name: []const u8 = blk: {
        if (app.overlay == .details) break :blk "details";
        if (app.overlay == .rebase) break :blk "rebase";
        if (app.overlay == .squash) break :blk "squash";
        if (app.overlay == .abandon) break :blk "abandon";
        if (app.overlay == .revset_edit) break :blk "revset";
        if (app.overlay == .inline_describe) break :blk "describe";
        if (app.overlay == .bookmarks) break :blk "bookmarks";
        if (app.overlay == .git) break :blk "git";
        if (app.overlay == .git_push) break :blk "git push";
        break :blk switch (view) {
            .revisions => if (app.quick_search_query.items.len > 0) "quick search" else "revisions",
            .diff => "diff",
            .oplog => "oplog",
            .evolog => "evolog",
            .annotation => "annotation",
            .command_history => "command",
        };
    };

    var mbuf: [64]u8 = undefined;
    const mode_badge = std.fmt.bufPrint(&mbuf, " {s} ", .{mode_name}) catch mode_name;
    const cx = scr.writePlain(rect.x, bar_y, rect.w, mode_badge, title_st);
    const hint: []const u8 = blk: {
        if (app.overlay == .abandon) break :blk "  enter abandon   s descendants   esc cancel";
        if (app.overlay == .rebase) break :blk "  enter apply   s source   r rev   B branch   o onto   a after   b before   i between   esc cancel";
        if (app.overlay == .squash) break :blk "  enter squash   e keep emptied   d dest msg   esc cancel";
        if (app.overlay == .revset_edit) break :blk "  enter apply   esc cancel";
        if (app.overlay == .inline_describe) break :blk "  alt+enter save   esc cancel";
        if (app.overlay == .details) break :blk "  j/k move   d diff   s split   S squash   r restore   esc close";
        if (app.overlay == .git) break :blk "  p push   f fetch   tab remote   esc cancel";
        if (app.overlay == .git_push) break :blk "  enter push   space select   1-9 quick push   tab remote   esc cancel";
        break :blk switch (view) {
            .diff => "     ↑/k up   ↓/j down   w wrap   esc close",
            .oplog => "  d diff   r restore   R revert   esc close",
            .evolog => "  d diff   r restore   s split   esc close",
            .annotation => "  c comment   x delete comment   y copy annotations   shift+x clear comments   v full   ? help",
            .command_history => "  j/k move   esc close",
            .revisions => if (app.quick_search_query.items.len > 0)
                "  ' next   \" prev   esc clear"
            else
                "  j/k move   p preview   d diff   r rebase   a abandon   n new   ? help   q quit",
        };
    };
    _ = scr.writePlain(cx, bar_y, (rect.x + rect.w) -| cx, hint, dim_style);
}

fn drawFlash(scr: *Screen, app: *App) void {
    const st = if (app.flash_is_error) flash_err_style else flash_ok_style;
    var lines_buf: [8][]const u8 = undefined;
    var nlines: usize = 0;
    var max_w: usize = 0;
    var it = std.mem.splitScalar(u8, app.flash_text, '\n');
    while (it.next()) |raw| {
        const l = std.mem.trimEnd(u8, raw, "\r");
        if (nlines < lines_buf.len) {
            lines_buf[nlines] = l;
            nlines += 1;
            max_w = @max(max_w, l.len);
        }
    }
    if (nlines == 0) return;
    const w: u16 = @intCast(@min(max_w + 2, scr.cols));
    const x: u16 = scr.cols -| w;
    const base_y: u16 = scr.rows -| @as(u16, @intCast(nlines + 1));
    for (lines_buf[0..nlines], 0..) |l, i| {
        const y = base_y + @as(u16, @intCast(i));
        if (y >= scr.rows) break;
        scr.fillRect(x, y, w, 1, ' ', st);
        _ = scr.writePlain(x + 1, y, w -| 1, l, st);
    }
}

fn containsIgnoreCase(haystack: []const u8, needle: []const u8) bool {
    if (needle.len == 0) return true;
    if (needle.len > haystack.len) return false;
    var i: usize = 0;
    while (i + needle.len <= haystack.len) : (i += 1) {
        var match = true;
        for (0..needle.len) |j| {
            if (std.ascii.toLower(haystack[i + j]) != std.ascii.toLower(needle[j])) {
                match = false;
                break;
            }
        }
        if (match) return true;
    }
    return false;
}
