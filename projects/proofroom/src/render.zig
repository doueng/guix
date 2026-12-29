//! 120Hz SGTG v2 renderer for Proofroom:
//! 1) 3-Column Studio (Deck Rail · Evidence & Hunk/X-Ray Canvas · Inline Interrogation Chat)
//!    in Catppuccin Obsidian dark (#11111b/#1e1e2e) + FT Warm Broadsheet (#fff1e5) light mode.
//! 2) Floating `Cmd+I` Glass Lens single-line quick-capture bar (`760x150`).
const std = @import("std");
const sgtg2 = @import("sgtg2");
const core = @import("studio_core_malm");
const app_mod = @import("app.zig");
const client = @import("client.zig");

pub const Palette = struct {
    bg: u32,
    surface: u32,
    surface_alt: u32,
    selected: u32,
    border: u32,
    border_focus: u32,
    fg: u32,
    muted: u32,
    accent: u32,
    green: u32,
    amber: u32,
    red: u32,
    diff_add_bg: u32,
    diff_del_bg: u32,
    modal_bg: u32,
};

pub fn paletteFor(theme: core.Theme) Palette {
    return switch (theme) {
        // Catppuccin Obsidian (Mocha Crust/Base)
        .obsidian => .{
            .bg = 0xFF11111B,
            .surface = 0xFF181825,
            .surface_alt = 0xFF1E1E2E,
            .selected = 0xFF292B40,
            .border = 0xFF313244,
            .border_focus = 0xFF89B4FA,
            .fg = 0xFFCDD6F4,
            .muted = 0xFF9399B2,
            .accent = 0xFF89B4FA,
            .green = 0xFFA6E3A1,
            .amber = 0xFFF9E2AF,
            .red = 0xFFF38BA8,
            .diff_add_bg = 0x26A6E3A1,
            .diff_del_bg = 0x26F38BA8,
            .modal_bg = 0xF5181825,
        },
        // FT Warm Broadsheet (#fff1e5)
        .ft => .{
            .bg = 0xFFFFF1E5,
            .surface = 0xFFFCE7D6,
            .surface_alt = 0xFFF7DEC9,
            .selected = 0xFFEFD2BC,
            .border = 0xFFD9C0AC,
            .border_focus = 0xFF990F3D,
            .fg = 0xFF262A33,
            .muted = 0xFF66605C,
            .accent = 0xFF0D7680,
            .green = 0xFF09814A,
            .amber = 0xFFB06D00,
            .red = 0xFF990F3D,
            .diff_add_bg = 0x2209814A,
            .diff_del_bg = 0x22990F3D,
            .modal_bg = 0xFAFFF1E5,
        },
    };
}

fn addRect(slot: *sgtg2.FrameSlot, x: f32, y: f32, w: f32, h: f32, fill: u32, border: u32, bw: f32, r: f32, layer: u8) void {
    const idx = slot.meta.rect_count;
    if (idx >= sgtg2.MAX_RECTS or w <= 0 or h <= 0) return;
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

fn addSpanClipped(
    slot: *sgtg2.FrameSlot,
    x: f32,
    y: f32,
    max_w: f32,
    txt: []const u8,
    fg: u32,
    font_px: u16,
    face: sgtg2.FontFaceId,
    layer: u8,
) void {
    if (txt.len == 0 or max_w <= 8) return;
    const sidx = slot.meta.span_count;
    if (sidx >= sgtg2.MAX_SPANS) return;
    const off = slot.meta.utf8_len;
    const avail = sgtg2.MAX_UTF8_BYTES - off;
    if (avail == 0) return;
    const n = @min(txt.len, avail);
    @memcpy(slot.utf8_arena[off .. off + n], txt[0..n]);
    slot.meta.utf8_len = @intCast(off + n);
    slot.spans[sidx] = .{
        .x_px = x,
        .y_px = y,
        .clip_x = @intFromFloat(@max(0, x)),
        .clip_y = @intFromFloat(@max(0, y - 4)),
        .clip_w = @intFromFloat(@min(max_w, 32000)),
        .clip_h = @intCast(font_px + 12),
        .utf8_off = off,
        .utf8_len = @intCast(n),
        .font_px = font_px,
        .face_id = @intFromEnum(face),
        .flags = sgtg2.SPAN_ELLIPSIS_CLIP,
        .layer = layer,
        .fg_rgba = fg,
    };
    slot.meta.span_count = sidx + 1;
}

fn addWrappedProse(
    slot: *sgtg2.FrameSlot,
    x: f32,
    start_y: f32,
    max_w: f32,
    max_y: f32,
    txt: []const u8,
    fg: u32,
    font_px: u16,
    line_h: f32,
    face: sgtg2.FontFaceId,
    layer: u8,
) f32 {
    const char_w: f32 = @as(f32, @floatFromInt(font_px)) * 0.56;
    const max_chars: usize = @max(12, @as(usize, @intFromFloat(@floor(max_w / char_w))));
    var y = start_y;
    var paras = std.mem.splitScalar(u8, txt, '\n');
    while (paras.next()) |para| {
        if (y + line_h > max_y) break;
        const trimmed = std.mem.trim(u8, para, "\r");
        if (trimmed.len == 0) {
            y += line_h * 0.5;
            continue;
        }
        var i: usize = 0;
        while (i < trimmed.len and y + line_h <= max_y) {
            const rem = trimmed[i..];
            var take = @min(rem.len, max_chars);
            if (take < rem.len) {
                var back = take;
                while (back > 8 and rem[back] != ' ') : (back -= 1) {}
                if (rem[back] == ' ') take = back;
            }
            const seg = std.mem.trim(u8, rem[0..take], " ");
            if (seg.len > 0) {
                addSpanClipped(slot, x, y, max_w, seg, fg, font_px, face, layer);
                y += line_h;
            }
            i += take;
            while (i < trimmed.len and trimmed[i] == ' ') : (i += 1) {}
        }
    }
    return y;
}

pub fn drawFrame(
    writer: *sgtg2.SlabWriter,
    app: *const app_mod.App,
    width_logical: u32,
    height_logical: u32,
    scale_120: u32,
) void {
    const scale: f32 = @as(f32, @floatFromInt(scale_120)) / 120.0;
    const phys_w: u32 = @max(1, @as(u32, @intFromFloat(@round(@as(f32, @floatFromInt(width_logical)) * scale))));
    const phys_h: u32 = @max(1, @as(u32, @intFromFloat(@round(@as(f32, @floatFromInt(height_logical)) * scale))));
    const fw: f32 = @floatFromInt(phys_w);
    const fh: f32 = @floatFromInt(phys_h);
    const pal = paletteFor(app.theme);

    const slot = writer.beginFrame();
    slot.meta = .{
        .bg_rgba = pal.bg,
        .fg_rgba = pal.fg,
        .flags = sgtg2.FLAG_READY | sgtg2.FLAG_FOCUSED | sgtg2.FLAG_OPAQUE | sgtg2.FLAG_FULL_DAMAGE,
    };
    slot.meta.setMetrics(.{
        .phys_w = phys_w,
        .phys_h = phys_h,
        .scale_num = @intCast(scale_120),
        .scale_den = 120,
        .base_font_px = 19,
        .cell_w = 11,
        .cell_h = 24,
    });

    if (app.lens_mode) {
        drawLens(slot, app, pal, fw, fh);
    } else {
        drawStudio(slot, app, pal, fw, fh);
    }
    _ = writer.commitFrame();
}

fn drawLens(slot: *sgtg2.FrameSlot, app: *const app_mod.App, pal: Palette, fw: f32, fh: f32) void {
    const pad: f32 = 22;
    addRect(slot, 6, 6, fw - 12, fh - 12, pal.surface, pal.border_focus, 2, 14, 0);
    addSpanClipped(slot, pad, 20, fw - pad * 2, "PROOFROOM LENS · SILENT CAPTURE", pal.accent, 14, .mono_bold, 0);

    // Input field box
    const box_y: f32 = 52;
    const box_h: f32 = 54;
    addRect(slot, pad, box_y, fw - pad * 2, box_h, pal.surface_alt, pal.border, 1, 8, 0);
    if (app.lens_input.items.len == 0) {
        addSpanClipped(slot, pad + 14, box_y + 15, fw - pad * 2 - 28, "Describe work to dispatch, or press Shift+Enter to co-design a Brief...", pal.muted, 20, .prose_italic, 0);
    } else {
        addSpanClipped(slot, pad + 14, box_y + 15, fw - pad * 2 - 36, app.lens_input.items, pal.fg, 20, .prose_regular, 0);
        const caret_x = @min(fw - pad - 18, pad + 14 + @as(f32, @floatFromInt(app.lens_input.items.len)) * 10.8);
        addRect(slot, caret_x, box_y + 12, 2.5, 30, pal.accent, 0, 0, 1, 1);
    }

    // Hint strip
    addSpanClipped(slot, pad, fh - 36, fw - pad * 2, app.statusText(), pal.muted, 15, .mono_regular, 0);
}

fn drawStudio(slot: *sgtg2.FrameSlot, app: *const app_mod.App, pal: Palette, fw: f32, fh: f32) void {
    const header_h: f32 = 46;
    const status_h: f32 = 38;
    const body_y = header_h;
    const body_h = @max(100, fh - header_h - status_h);

    // Top bar
    addRect(slot, 0, 0, fw, header_h, pal.surface, pal.border, 1, 0, 0);
    addSpanClipped(slot, 18, 12, 220, "PROOFROOM", pal.fg, 19, .prose_bold, 0);

    var hdr_buf: [160]u8 = undefined;
    const hdr_meta = std.fmt.bufPrint(&hdr_buf, "◆ {d} proof   △ {d} choice   ◐ {d} working{s}", .{
        app.state.ripe,
        app.state.choices,
        app.state.working,
        if (app.state.frozen) "   [FROZEN]" else "",
    }) catch "";
    addSpanClipped(slot, 180, 14, fw - 440, hdr_meta, if (app.state.frozen) pal.red else pal.muted, 16, .mono_regular, 0);

    const theme_lbl = if (app.theme == .obsidian) "[t] Obsidian" else "[t] FT Paper";
    addSpanClipped(slot, @max(220, fw - 230), 14, 210, theme_lbl, pal.muted, 15, .mono_regular, 0);

    // 3-Column geometry: Left Deck (~20%, min 260px), Center Evidence (~46%), Right Chat (~34%)
    const left_w: f32 = @min(360, @max(240, fw * 0.21));
    const center_w: f32 = @max(320, (fw - left_w) * 0.56);
    const right_x = left_w + center_w;
    const right_w = @max(220, fw - right_x);

    // Column backgrounds + active focus top accent bar
    addRect(slot, 0, body_y, left_w, body_h, pal.surface, pal.border, 1, 0, 0);
    addRect(slot, left_w, body_y, center_w, body_h, pal.bg, pal.border, 1, 0, 0);
    addRect(slot, right_x, body_y, right_w, body_h, pal.surface, pal.border, 1, 0, 0);

    switch (app.col) {
        .deck => addRect(slot, 0, body_y, left_w, 3, pal.border_focus, 0, 0, 0, 1),
        .evidence => addRect(slot, left_w, body_y, center_w, 3, pal.border_focus, 0, 0, 0, 1),
        .chat => addRect(slot, right_x, body_y, right_w, 3, pal.border_focus, 0, 0, 0, 1),
    }

    drawDeckRail(slot, app, pal, 0, body_y, left_w, body_h);
    drawEvidenceCanvas(slot, app, pal, left_w, body_y, center_w, body_h);
    drawChatPane(slot, app, pal, right_x, body_y, right_w, body_h);

    // Bottom Vim status bar
    const sy = fh - status_h;
    addRect(slot, 0, sy, fw, status_h, pal.surface, pal.border, 1, 0, 0);
    const mode_lbl = if (app.mode == .insert) "INSERT" else "NORMAL";
    const mode_col = if (app.mode == .insert) pal.green else pal.accent;
    addRect(slot, 12, sy + 7, 82, 24, pal.surface_alt, mode_col, 1, 5, 0);
    addSpanClipped(slot, 22, sy + 10, 72, mode_lbl, mode_col, 15, .mono_bold, 0);

    const status = if (app.statusText().len > 0)
        app.statusText()
    else
        "h/l cols · j/k move · Enter hunk · i chat · L land · u undo · x xray · b bay · f filter · t theme";
    addSpanClipped(slot, 108, sy + 10, fw - 124, status, pal.muted, 15, .mono_regular, 0);

    // L3 explicit seal confirmation modal
    if (app.show_seal_modal) {
        drawSealModal(slot, app, pal, fw, fh);
    }
}

fn drawDeckRail(slot: *sgtg2.FrameSlot, app: *const app_mod.App, pal: Palette, x: f32, y: f32, w: f32, h: f32) void {
    const pad: f32 = 14;
    var fbuf: [64]u8 = undefined;
    const ftxt = std.fmt.bufPrint(&fbuf, "[f] {s} ({d})", .{ app_mod.filterLabel(app.filter), app.filtered.items.len }) catch "All";
    addRect(slot, x + pad, y + 12, w - pad * 2, 28, pal.surface_alt, pal.border, 1, 6, 0);
    addSpanClipped(slot, x + pad + 10, y + 17, w - pad * 2 - 20, ftxt, pal.accent, 15, .mono_bold, 0);

    var cy = y + 52;
    const max_y = y + h - 10;
    const row_h: f32 = 58;
    const max_rows: usize = @max(1, @as(usize, @intFromFloat(@floor((max_y - cy) / row_h))));
    const start_i: usize = if (app.selected_idx >= max_rows) app.selected_idx - max_rows + 1 else 0;

    if (app.filtered.items.len == 0) {
        addSpanClipped(slot, x + pad, cy + 12, w - pad * 2, "Deck clear. Press Cmd+I to capture.", pal.muted, 16, .prose_italic, 0);
        return;
    }

    var idx = start_i;
    while (idx < app.filtered.items.len and cy + row_h <= max_y) : (idx += 1) {
        const it = &app.state.items.items[app.filtered.items[idx]];
        const selected = idx == app.selected_idx;
        if (selected) {
            addRect(slot, x + 8, cy, w - 16, row_h - 6, pal.selected, pal.border_focus, 1, 7, 0);
        }

        const glyph: []const u8 = if (std.mem.eql(u8, it.kind, "choice"))
            "△"
        else if (std.mem.eql(u8, it.kind, "thread"))
            "◐"
        else
            "◆";
        const gcol = if (std.mem.eql(u8, it.kind, "choice"))
            pal.amber
        else if (std.mem.eql(u8, it.kind, "thread"))
            pal.accent
        else
            pal.green;

        var top_buf: [96]u8 = undefined;
        const lock_s = if (std.mem.eql(u8, it.tier, "L3") or std.mem.eql(u8, it.tier, "L4")) " L3" else "";
        const top = std.fmt.bufPrint(&top_buf, "{s} {s}/{s}{s}", .{ glyph, it.project, it.slug, lock_s }) catch it.slug;
        addSpanClipped(slot, x + pad, cy + 8, w - pad * 2, top, if (selected) pal.fg else gcol, 16, .prose_bold, 0);

        var sub_buf: [96]u8 = undefined;
        const jj_short = it.jj[0..@min(it.jj.len, 6)];
        const sub = std.fmt.bufPrint(&sub_buf, "{s} · +{d}/-{d} · {s}", .{ jj_short, it.adds, it.dels, it.status }) catch jj_short;
        addSpanClipped(slot, x + pad + 14, cy + 31, w - pad * 2 - 14, sub, pal.muted, 13, .mono_regular, 0);
        cy += row_h;
    }
}

fn drawEvidenceCanvas(slot: *sgtg2.FrameSlot, app: *const app_mod.App, pal: Palette, x: f32, y: f32, w: f32, h: f32) void {
    const pad: f32 = 24;
    const inner_w = @max(120, w - pad * 2);
    const max_y = y + h - 14;
    const it = app.currentItem() orelse {
        addSpanClipped(slot, x + pad, y + 32, inner_w, "Nothing awaiting verification.", pal.muted, 20, .prose_italic, 0);
        return;
    };

    var cy = y + 20;

    // Eyebrow: project · slug · quiet jj handle · tier
    var eye_buf: [140]u8 = undefined;
    const eye = std.fmt.bufPrint(&eye_buf, "{s} · {s}   jj:{s}   {s}   +{d}/-{d}", .{
        it.project, it.slug, it.jj[0..@min(it.jj.len, 8)], it.tier, it.adds, it.dels,
    }) catch it.slug;
    addSpanClipped(slot, x + pad, cy, inner_w, eye, pal.muted, 14, .mono_regular, 0);
    cy += 24;

    // Editorial proportional Claim headline
    cy = addWrappedProse(slot, x + pad, cy, inner_w, max_y, it.claim, pal.fg, 22, 30, .prose_bold, 0);
    cy += 10;

    // Verification facts ribbon (checks)
    var cx = x + pad;
    for (it.checks.items) |chk| {
        if (cx + 120 > x + w - pad) break;
        const badge_w: f32 = @min(140, @as(f32, @floatFromInt(chk.name.len)) * 9.5 + 34);
        const col = if (chk.ok) pal.green else pal.red;
        addRect(slot, cx, cy, badge_w, 26, pal.surface_alt, col, 1, 6, 0);
        var bbuf: [48]u8 = undefined;
        const btxt = std.fmt.bufPrint(&bbuf, "{s} {s}", .{ if (chk.ok) "✓" else "✗", chk.name }) catch chk.name;
        addSpanClipped(slot, cx + 8, cy + 5, badge_w - 14, btxt, col, 14, .mono_bold, 0);
        cx += badge_w + 8;
    }
    cy += 38;

    // Live X-Ray overlay inside Evidence column (`x`)
    if (app.show_xray) {
        drawXrayPanel(slot, app, pal, x + pad, cy, inner_w, max_y - cy);
        return;
    }

    // Hunk drill-down view (`Enter` on a blast-radius file)
    if (app.hunk_file) |hf| {
        drawHunkPanel(slot, app, pal, hf, x + pad, cy, inner_w, max_y - cy);
        return;
    }

    // Choice Contract card (when open Choice)
    if (it.choice) |*ch| {
        const ch_h: f32 = @min(190, 62 + @as(f32, @floatFromInt(ch.options.items.len)) * 30);
        if (cy + ch_h < max_y) {
            addRect(slot, x + pad, cy, inner_w, ch_h, pal.surface_alt, pal.amber, 1, 8, 0);
            addSpanClipped(slot, x + pad + 14, cy + 12, inner_w - 28, ch.question, pal.fg, 17, .prose_bold, 0);
            var oy = cy + 42;
            for (ch.options.items, 0..) |opt, oi| {
                if (oy + 26 > cy + ch_h) break;
                var obuf: [128]u8 = undefined;
                const rec = if (opt.recommended) " ★ [.]" else "";
                const otxt = std.fmt.bufPrint(&obuf, "[{d}] {s}{s}", .{ oi + 1, opt.label, rec }) catch opt.label;
                addSpanClipped(slot, x + pad + 18, oy, inner_w - 36, otxt, if (opt.recommended) pal.amber else pal.fg, 15, .mono_regular, 0);
                oy += 28;
            }
            cy += ch_h + 14;
        }
    }

    // Inline GPU Visual Proofs (rounded RGBA thumbnails attached to segel)
    if (app.uploaded_visuals.items.len > 0 and cy + 150 < max_y) {
        addSpanClipped(slot, x + pad, cy, inner_w, "VISUAL PROOFS", pal.muted, 13, .mono_bold, 0);
        cy += 22;
        var ix = x + pad;
        for (app.uploaded_visuals.items) |vis| {
            const idx = slot.meta.image_count;
            if (idx >= sgtg2.MAX_IMAGES) break;
            const thumb_w: f32 = @min(260, (inner_w - 14) * 0.5);
            const thumb_h: f32 = 136;
            slot.images[idx] = .{
                .image_id = vis.image_id,
                .layer = 1,
                .flags = sgtg2.IMG_ROUNDED_CLIP,
                .dst_x = ix,
                .dst_y = cy,
                .dst_w = thumb_w,
                .dst_h = thumb_h,
                .radius_px = 8,
            };
            slot.meta.image_count = idx + 1;
            addSpanClipped(slot, ix + 4, cy + thumb_h + 4, thumb_w - 8, vis.label, pal.muted, 12, .mono_regular, 0);
            ix += thumb_w + 14;
        }
        cy += 164;
    } else if (it.visuals.items.len > 0 and cy + 36 < max_y) {
        var vbuf: [120]u8 = undefined;
        const vtxt = std.fmt.bufPrint(&vbuf, "Visual proof attached: {s}", .{std.fs.path.basename(it.visuals.items[0])}) catch "";
        addSpanClipped(slot, x + pad, cy, inner_w, vtxt, pal.accent, 14, .mono_regular, 0);
        cy += 28;
    }

    // Caveats & Assumptions
    if (it.assumptions.items.len > 0 and cy + 40 < max_y) {
        addSpanClipped(slot, x + pad, cy, inner_w, "ASSUMPTIONS & RISK", pal.muted, 13, .mono_bold, 0);
        cy += 20;
        for (it.assumptions.items) |a| {
            if (cy + 24 > max_y) break;
            addSpanClipped(slot, x + pad + 8, cy, inner_w - 12, a, pal.amber, 15, .prose_regular, 0);
            cy += 23;
        }
        cy += 8;
    }

    // Blast-Radius File list (select with j/k, Enter drills into file-scoped hunk!)
    if (cy + 40 < max_y) {
        addSpanClipped(slot, x + pad, cy, inner_w, "BLAST RADIUS  (j/k select · Enter opens hunk)", pal.muted, 13, .mono_bold, 0);
        cy += 24;
        for (it.blast.items, 0..) |bf, bi| {
            if (cy + 30 > max_y) break;
            const focused = app.col == .evidence and bi == app.blast_idx;
            if (focused) {
                addRect(slot, x + pad - 6, cy - 3, inner_w + 12, 28, pal.selected, pal.border_focus, 1, 5, 0);
            }
            var fbuf: [160]u8 = undefined;
            const ftxt = std.fmt.bufPrint(&fbuf, "{s} {s}  (+{d}/-{d})", .{
                if (focused) "▸" else " ", bf.file, bf.adds, bf.dels,
            }) catch bf.file;
            addSpanClipped(slot, x + pad, cy + 2, inner_w, ftxt, if (focused) pal.fg else pal.muted, 15, .mono_regular, 0);
            cy += 30;
        }
    }

    // Action cue at bottom of evidence column
    if (cy + 36 < max_y) {
        const land_cue = if (std.mem.eql(u8, it.tier, "L3")) "[L] Seal & Land (L3)   [x] Live X-Ray   [b] Kaj Bay" else "[L] Land   [u] Undo   [x] Live X-Ray   [b] Kaj Bay";
        addSpanClipped(slot, x + pad, max_y - 24, inner_w, land_cue, pal.accent, 14, .mono_bold, 0);
    }
}

fn drawHunkPanel(slot: *sgtg2.FrameSlot, app: *const app_mod.App, pal: Palette, file_path: []const u8, x: f32, y: f32, w: f32, h: f32) void {
    addRect(slot, x, y, w, h, pal.surface, pal.border_focus, 1, 8, 0);
    var hbuf: [180]u8 = undefined;
    const hdr = std.fmt.bufPrint(&hbuf, "HUNK · {s}   (j/k scroll · Esc back)", .{file_path}) catch file_path;
    addSpanClipped(slot, x + 12, y + 10, w - 24, hdr, pal.accent, 15, .mono_bold, 0);

    const diff_txt = if (app.diff_data) |*d| d.diff else "";
    if (diff_txt.len == 0) {
        addSpanClipped(slot, x + 12, y + 40, w - 24, "No unified diff hunks for this file.", pal.muted, 15, .mono_regular, 0);
        return;
    }

    var cy = y + 38;
    const max_y = y + h - 10;
    var lines = std.mem.splitScalar(u8, diff_txt, '\n');
    var line_no: usize = 0;
    while (lines.next()) |line| : (line_no += 1) {
        if (line_no < app.evidence_scroll) continue;
        if (cy + 20 > max_y) break;
        const col: u32 = if (std.mem.startsWith(u8, line, "+") and !std.mem.startsWith(u8, line, "+++"))
            pal.green
        else if (std.mem.startsWith(u8, line, "-") and !std.mem.startsWith(u8, line, "---"))
            pal.red
        else if (std.mem.startsWith(u8, line, "@@"))
            pal.accent
        else
            pal.fg;
        if (col == pal.green) {
            addRect(slot, x + 4, cy - 2, w - 8, 20, pal.diff_add_bg, 0, 0, 2, 0);
        } else if (col == pal.red) {
            addRect(slot, x + 4, cy - 2, w - 8, 20, pal.diff_del_bg, 0, 0, 2, 0);
        }
        addSpanClipped(slot, x + 12, cy, w - 24, line, col, 14, .mono_regular, 0);
        cy += 21;
    }
}

fn drawXrayPanel(slot: *sgtg2.FrameSlot, app: *const app_mod.App, pal: Palette, x: f32, y: f32, w: f32, h: f32) void {
    addRect(slot, x, y, w, h, pal.surface, pal.accent, 1, 8, 0);
    addSpanClipped(slot, x + 14, y + 12, w - 28, "LIVE X-RAY  (x / Esc to close)", pal.accent, 15, .mono_bold, 0);
    var cy = y + 40;
    const max_y = y + h - 12;

    const xp = if (app.xray_data) |*d| d else {
        addSpanClipped(slot, x + 14, cy, w - 28, "Loading live worker telemetry...", pal.muted, 15, .mono_regular, 0);
        return;
    };

    var mbuf: [180]u8 = undefined;
    const meta = std.fmt.bufPrint(&mbuf, "Worker {s} · {s} · {s} · phase:{s}", .{
        xp.worker, xp.state, xp.model, if (xp.wf_phase.len > 0) xp.wf_phase else "-",
    }) catch "";
    addSpanClipped(slot, x + 14, cy, w - 28, meta, pal.fg, 15, .mono_bold, 0);
    cy += 26;

    if (xp.workspace.len > 0 and cy + 24 < max_y) {
        addSpanClipped(slot, x + 14, cy, w - 28, xp.workspace, pal.muted, 14, .mono_regular, 0);
        cy += 26;
    }
    if (xp.recent_tools.items.len > 0 and cy + 30 < max_y) {
        addSpanClipped(slot, x + 14, cy, w - 28, "RECENT TOOL CALLS", pal.muted, 13, .mono_bold, 0);
        cy += 20;
        for (xp.recent_tools.items) |tool| {
            if (cy + 22 > max_y) break;
            addSpanClipped(slot, x + 18, cy, w - 34, tool, pal.fg, 14, .mono_regular, 0);
            cy += 22;
        }
        cy += 10;
    }
    if (xp.dirty_stat.len > 0 and cy + 30 < max_y) {
        addSpanClipped(slot, x + 14, cy, w - 28, "DIRTY WORKSPACE DIFF STAT", pal.muted, 13, .mono_bold, 0);
        cy += 20;
        var lines = std.mem.splitScalar(u8, xp.dirty_stat, '\n');
        while (lines.next()) |ln| {
            if (cy + 20 > max_y) break;
            addSpanClipped(slot, x + 18, cy, w - 34, ln, pal.amber, 14, .mono_regular, 0);
            cy += 20;
        }
    }
}

fn drawChatPane(slot: *sgtg2.FrameSlot, app: *const app_mod.App, pal: Palette, x: f32, y: f32, w: f32, h: f32) void {
    const pad: f32 = 16;
    const inner_w = @max(120, w - pad * 2);
    const composer_h: f32 = 78;
    const msg_max_y = y + h - composer_h - 14;

    var title_buf: [96]u8 = undefined;
    const title = if (app.chat_data) |*cd|
        std.fmt.bufPrint(&title_buf, "LIVE SESSION · {s} ({s})", .{
            if (cd.worker.len > 0) cd.worker else "warm",
            cd.state,
        }) catch "LIVE SESSION"
    else
        "LIVE SESSION · warm worker";
    addSpanClipped(slot, x + pad, y + 14, inner_w, title, pal.accent, 14, .mono_bold, 0);

    var cy = y + 44;
    if (app.chat_data) |*cd| {
        const start_i = @min(app.chat_scroll, cd.messages.items.len);
        for (cd.messages.items[start_i..]) |*msg| {
            if (cy + 36 > msg_max_y) break;
            const is_user = std.mem.eql(u8, msg.role, "user");
            const role_lbl = if (is_user) "YOU" else "WORKER";
            const role_col = if (is_user) pal.accent else pal.green;
            addSpanClipped(slot, x + pad, cy, inner_w, role_lbl, role_col, 12, .mono_bold, 0);
            cy += 18;
            cy = addWrappedProse(slot, x + pad, cy, inner_w, msg_max_y, msg.text, pal.fg, 16, 22, .prose_regular, 0);
            cy += 12;
        }
    } else {
        addSpanClipped(slot, x + pad, cy, inner_w, "Press i to interrogate or steer this Thread's warm Worker.", pal.muted, 16, .prose_italic, 0);
    }

    // Composer box at bottom of Right Column
    const comp_y = y + h - composer_h - 8;
    const comp_border = if (app.mode == .insert) pal.green else pal.border;
    addRect(slot, x + pad, comp_y, inner_w, composer_h, pal.surface_alt, comp_border, if (app.mode == .insert) 2 else 1, 8, 0);
    if (app.composer.items.len == 0) {
        const ph = if (app.mode == .insert) "Ask a question or request an edit... (Enter sends · Esc normal)" else "[i] Interrogate or edit via warm Worker...";
        addSpanClipped(slot, x + pad + 12, comp_y + 14, inner_w - 24, ph, pal.muted, 15, .prose_italic, 0);
    } else {
        _ = addWrappedProse(slot, x + pad + 12, comp_y + 12, inner_w - 24, comp_y + composer_h - 6, app.composer.items, pal.fg, 16, 22, .prose_regular, 0);
    }
}

fn drawSealModal(slot: *sgtg2.FrameSlot, app: *const app_mod.App, pal: Palette, fw: f32, fh: f32) void {
    const mw: f32 = @min(fw - 80, 620);
    const mh: f32 = 210;
    const mx = (fw - mw) * 0.5;
    const my = (fh - mh) * 0.5;
    addRect(slot, mx, my, mw, mh, pal.modal_bg, pal.red, 2, 12, 2);
    addSpanClipped(slot, mx + 22, my + 20, mw - 44, "L3 EXPLICIT SEAL REQUIRED", pal.red, 18, .mono_bold, 2);
    if (app.currentItem()) |it| {
        addSpanClipped(slot, mx + 22, my + 56, mw - 44, it.claim, pal.fg, 18, .prose_bold, 2);
        addSpanClipped(slot, mx + 22, my + 92, mw - 44, it.risk, pal.amber, 15, .prose_regular, 2);
    }
    addSpanClipped(slot, mx + 22, my + 150, mw - 44, "[y / Enter] Seal & Land      [n / Esc] Cancel", pal.accent, 16, .mono_bold, 2);
}
