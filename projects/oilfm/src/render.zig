//! SGTG v2 renderer for oilfm: header bar, concealed Vim directory buffer, preview pane, and overlays.
const std = @import("std");
const sgtg2 = @import("sgtg2");
const tern = @import("tern_vim");
const listing = @import("listing.zig");
const session_mod = @import("session.zig");

pub const Colors = struct {
    pub const bg: u32 = 0xFF141820;
    pub const header_bg: u32 = 0xFF1B212C;
    pub const status_bg: u32 = 0xFF1B212C;
    pub const divider: u32 = 0xFF2E3748;
    pub const fg: u32 = 0xFFE5E9F0;
    pub const muted: u32 = 0xFF7A869A;
    pub const dir: u32 = 0xFF88C0D0;
    pub const accent: u32 = 0xFF81A1C1;
    pub const drop_border: u32 = 0xFFA3BE8C;
    pub const cursor_line: u32 = 0xFF222A38;
    pub const visual_bg: u32 = 0xFF2F3D54;
    pub const red: u32 = 0xFFBF616A;
    pub const green: u32 = 0xFFA3BE8C;
    pub const yellow: u32 = 0xFFEBCB8B;
    pub const modal_bg: u32 = 0xF21A202B;
};

pub const Layout = struct {
    header_h: f32 = 42,
    status_h: f32 = 36,
    row_h: f32 = 28,
    pad_x: f32 = 16,
    font_px: u16 = 20,
    cell_w: f32 = 12,
};

fn addRect(slot: *sgtg2.FrameSlot, x: f32, y: f32, w: f32, h: f32, fill: u32, border: u32, bw: f32, r: f32, layer: u8) void {
    const idx = slot.meta.rect_count;
    if (idx >= sgtg2.MAX_RECTS) return;
    slot.rects[idx] = .{
        .x_px = x,
        .y_px = y,
        .w_px = w,
        .h_px = h,
        .radius_px = r,
        .border_w_px = bw,
        .fill_rgba = fill,
        .border_rgba = border,
        .layer = layer,
        .flags = 0,
    };
    slot.meta.rect_count = idx + 1;
}

fn addSpan(slot: *sgtg2.FrameSlot, x: f32, y: f32, txt: []const u8, fg: u32, font_px: u16, face: sgtg2.FontFaceId, layer: u8) void {
    if (txt.len == 0) return;
    const sidx = slot.meta.span_count;
    if (sidx >= sgtg2.MAX_SPANS) return;
    const off = slot.meta.utf8_len;
    if (off + txt.len > sgtg2.MAX_UTF8_BYTES) return;
    @memcpy(slot.utf8_arena[off .. off + txt.len], txt);
    slot.meta.utf8_len = @intCast(off + txt.len);
    slot.spans[sidx] = .{
        .x_px = x,
        .y_px = y,
        .utf8_off = off,
        .utf8_len = @intCast(txt.len),
        .font_px = font_px,
        .face_id = @intFromEnum(face),
        .flags = 0,
        .layer = layer,
        .fg_rgba = fg,
    };
    slot.meta.span_count = sidx + 1;
}

/// Convert a pointer Y coordinate (in logical pixels) to a 0-based buffer row index.
pub fn yToRow(y_logical: f32, scale: f32, scroll_row: usize) ?usize {
    const lay: Layout = .{};
    const y_px = y_logical * scale;
    if (y_px < lay.header_h) return null;
    const rel = y_px - lay.header_h - 6.0;
    if (rel < 0) return null;
    return scroll_row + @as(usize, @intFromFloat(@floor(rel / lay.row_h)));
}

pub fn drawFrame(
    writer: *sgtg2.SlabWriter,
    sess: *session_mod.Session,
    width_logical: u32,
    height_logical: u32,
    scale_120: u32,
    dnd_hover: bool,
    scroll_row: usize,
) void {
    const scale: f32 = @as(f32, @floatFromInt(scale_120)) / 120.0;
    const phys_w: u32 = @max(1, @as(u32, @intFromFloat(@round(@as(f32, @floatFromInt(width_logical)) * scale))));
    const phys_h: u32 = @max(1, @as(u32, @intFromFloat(@round(@as(f32, @floatFromInt(height_logical)) * scale))));
    const fw: f32 = @floatFromInt(phys_w);
    const fh: f32 = @floatFromInt(phys_h);
    const lay: Layout = .{};

    const slot = writer.beginFrame();
    slot.meta = .{
        .bg_rgba = Colors.bg,
        .fg_rgba = Colors.fg,
        .flags = sgtg2.FLAG_READY | sgtg2.FLAG_FOCUSED | sgtg2.FLAG_OPAQUE | sgtg2.FLAG_FULL_DAMAGE,
    };
    slot.meta.setMetrics(.{
        .phys_w = phys_w,
        .phys_h = phys_h,
        .scale_num = @intCast(scale_120),
        .scale_den = 120,
        .base_font_px = lay.font_px,
        .cell_w = @intFromFloat(lay.cell_w),
        .cell_h = @intFromFloat(lay.row_h),
    });

    // Header bar.
    addRect(slot, 0, 0, fw, lay.header_h, Colors.header_bg, Colors.divider, 1, 0, 0);
    addSpan(slot, lay.pad_x, 10, sess.cwd, Colors.fg, lay.font_px, .mono_bold, 0);

    var badge_buf: [64]u8 = undefined;
    const sort_name: []const u8 = switch (sess.sort_mode) {
        .name => "name",
        .mtime => "mtime",
        .size => "size",
    };
    const badge = std.fmt.bufPrint(&badge_buf, "sort:{s} {s}", .{
        sort_name,
        if (sess.show_hidden) "[hidden]" else "",
    }) catch "";
    addSpan(slot, @max(lay.pad_x, fw - 260), 11, badge, Colors.muted, 17, .mono_regular, 0);

    // Main content geometry.
    const body_y = lay.header_h;
    const body_h = @max(0, fh - lay.header_h - lay.status_h);
    const split_x = if (sess.show_preview and fw >= 700) fw * 0.58 else fw;

    // Drop target highlight border.
    if (dnd_hover) {
        addRect(slot, 4, body_y + 4, split_x - 8, @max(0, body_h - 8), 0x18A3BE8C, Colors.drop_border, 3, 6, 0);
    }

    // Directory buffer lines (concealing `/<id> ` prefix).
    const b = sess.ed.curBuf();
    const total_lines: usize = if (b.len() == 0) 0 else @intCast(tern.text.lastLine(b) + 1);
    const cur_line: usize = if (b.len() == 0) 0 else @intCast(tern.text.lineOf(b, sess.ed.win().cursor));
    const vis_rows: usize = @intFromFloat(@max(1, @floor(body_h / lay.row_h)));

    var vis_lo: usize = std.math.maxInt(usize);
    var vis_hi: usize = 0;
    if (sess.vim.mode == .visual or sess.vim.mode == .visual_line or sess.vim.mode == .visual_block) {
        const a: usize = @intCast(tern.text.lineOf(b, sess.vim.vis_anchor));
        vis_lo = @min(a, cur_line);
        vis_hi = @max(a, cur_line);
    }

    var stack_buf: [1024]u8 = undefined;
    var row: usize = 0;
    while (row < vis_rows and scroll_row + row < total_lines) : (row += 1) {
        const l = scroll_row + row;
        const y = body_y + 6.0 + @as(f32, @floatFromInt(row)) * lay.row_h;
        if (l >= vis_lo and l <= vis_hi) {
            addRect(slot, 4, y - 2, split_x - 8, lay.row_h, Colors.visual_bg, 0, 0, 4, 0);
        } else if (l == cur_line) {
            addRect(slot, 4, y - 2, split_x - 8, lay.row_h, Colors.cursor_line, 0, 0, 4, 0);
        }

        const s = tern.text.start(b, l);
        const e = tern.text.nul(b, l);
        const len: usize = @intCast(e - s);
        const heap_raw: ?[]u8 = if (len > stack_buf.len) (tern.text.dupe(sess.alloc, b, s, e) catch continue) else null;
        defer if (heap_raw) |hr| sess.alloc.free(hr);
        const raw: []const u8 = heap_raw orelse b.read(s, stack_buf[0..len]);
        const pref = listing.concealPrefixLen(raw);
        const visible = raw[pref..];
        const is_dir = visible.len > 0 and visible[visible.len - 1] == '/';
        const color = if (is_dir) Colors.dir else if (pref == 0) Colors.green else Colors.fg;
        addSpan(slot, lay.pad_x, y + 3, visible, color, lay.font_px, if (is_dir) .mono_bold else .mono_regular, 0);

        if (l == cur_line and sess.overlay == .none) {
            const cur_off = if (sess.ed.win().cursor >= s + pref) sess.ed.win().cursor - (s + pref) else 0;
            const cx = lay.pad_x + @as(f32, @floatFromInt(cur_off)) * lay.cell_w;
            const cw: f32 = if (sess.vim.mode == .insert) 2.5 else lay.cell_w;
            addRect(slot, cx, y + 1, cw, lay.row_h - 4, Colors.accent, 0, 0, 1, 1);
        }
    }

    // Preview pane.
    if (sess.show_preview and fw >= 700) {
        addRect(slot, split_x, body_y, 1, body_h, Colors.divider, 0, 0, 0, 0);
        const px = split_x + 14;
        for (sess.preview.lines.items, 0..) |pl, pi| {
            if (pi >= vis_rows) break;
            const py = body_y + 8.0 + @as(f32, @floatFromInt(pi)) * 24.0;
            addSpan(slot, px, py, pl, Colors.muted, 17, .mono_regular, 0);
        }
    }

    // Status / cmdline bar.
    const sy = fh - lay.status_h;
    addRect(slot, 0, sy, fw, lay.status_h, Colors.status_bg, Colors.divider, 1, 0, 0);
    if (sess.vim.mode == .cmdline) {
        var cbuf: [256]u8 = undefined;
        const ctxt = std.fmt.bufPrint(&cbuf, "{c}{s}", .{ sess.vim.cmd_kind, sess.vim.cmd.items }) catch ":";
        addSpan(slot, lay.pad_x, sy + 8, ctxt, Colors.fg, 18, .mono_regular, 0);
    } else {
        const mode_str: []const u8 = switch (sess.vim.mode) {
            .normal => "NORMAL",
            .insert => "INSERT",
            .visual => "VISUAL",
            .visual_line => "V-LINE",
            .visual_block => "V-BLOCK",
            .replace => "REPLACE",
            .cmdline => "CMD",
        };
        addSpan(slot, lay.pad_x, sy + 8, mode_str, Colors.accent, 17, .mono_bold, 0);
        if (sess.statusText().len > 0) {
            addSpan(slot, lay.pad_x + 95, sy + 8, sess.statusText(), Colors.yellow, 17, .mono_regular, 0);
        }
    }

    // Modal overlays (confirm / help / error / palette).
    if (sess.overlay != .none) {
        const mw = @min(fw - 80, 760);
        const mh = @min(fh - 120, 480);
        const mx = (fw - mw) * 0.5;
        const my = (fh - mh) * 0.5;
        addRect(slot, mx, my, mw, mh, Colors.modal_bg, Colors.accent, 2, 10, 2);

        switch (sess.overlay) {
            .confirm => {
                const has_dels = if (sess.pending_plan) |*p| p.hasDeletes() else false;
                const title = if (has_dels)
                    "Confirm changes (y: apply, n/Esc: cancel — deletes present)"
                else
                    "Confirm changes (y/Enter: apply, n/Esc: cancel)";
                addSpan(slot, mx + 18, my + 16, title, Colors.yellow, 18, .mono_bold, 2);
                if (sess.pending_plan) |*p| {
                    for (p.ops.items, 0..) |*op, oi| {
                        if (oi >= 14) break;
                        const lbl = op.formatLabel(sess.alloc) catch continue;
                        defer sess.alloc.free(lbl);
                        const col = if (op.kind == .delete) Colors.red else if (op.kind == .create_dir or op.kind == .create_file or op.kind == .create_blob) Colors.green else Colors.fg;
                        addSpan(slot, mx + 18, my + 52 + @as(f32, @floatFromInt(oi)) * 26, lbl, col, 17, .mono_regular, 2);
                    }
                }
            },
            .error_msg => {
                addSpan(slot, mx + 18, my + 16, "Cannot apply changes (Esc/Enter to close):", Colors.red, 18, .mono_bold, 2);
                if (sess.pending_plan) |*p| {
                    for (p.errors.items, 0..) |e, ei| {
                        if (ei >= 14) break;
                        addSpan(slot, mx + 18, my + 52 + @as(f32, @floatFromInt(ei)) * 26, e.message, Colors.fg, 17, .mono_regular, 2);
                    }
                }
            },
            .help => {
                const lines = [_][]const u8{
                    "oilfm (Malm + Zig + Tern Vim)",
                    "h / -      Parent dir        l / Enter  Open dir/file",
                    "i/a/o/cw   Edit names        dd / yy/p  Delete / Copy-Move",
                    ":w / C-s   Save & confirm    :e! / gR   Reload",
                    "g.         Toggle hidden     gs         Cycle sort",
                    "gp / C-p   Toggle preview    gy / gx    Copy path / xdg-open",
                    "Drag row   Drag files to Chrome   Drop from Chrome to copy/save",
                };
                for (lines, 0..) |ln, li| {
                    addSpan(slot, mx + 18, my + 20 + @as(f32, @floatFromInt(li)) * 28, ln, if (li == 0) Colors.accent else Colors.fg, 17, .mono_regular, 2);
                }
            },
            .palette => {
                addSpan(slot, mx + 18, my + 18, "Commands: :w (save)  :e! (reload)  g. (hidden)  gs (sort)  gp (preview)  g? (help)", Colors.fg, 17, .mono_regular, 2);
            },
            .none => {},
        }
    }

    _ = writer.commitFrame();
}
