//! 120Hz SGTG v2 renderer for Proofroom:
//! 1) 3-Column Studio (Deck Rail · Evidence & Hunk/X-Ray Canvas · Inline Interrogation Chat)
//!    in Catppuccin Obsidian dark (#11111b/#1e1e2e) + FT Warm Broadsheet (#fff1e5) light mode.
//! 2) Floating `Cmd+I` Glass Lens single-line quick-capture bar (`760x150` logical).
//!
//! Coordinate contract with `segel/src/native/draw_list.zig`:
//! - All coordinates, sizes, and `font_px` are in PHYSICAL pixels (`logical * scale`).
//! - `TextSpan.y_px` is the glyph BASELINE (`base_y`), so ascenders draw at `base_y - bearing_y`
//!   (~0.82 * font_px above `y_px`) and descenders draw ~0.25 * font_px below `y_px`.
const std = @import("std");
const sgtg2 = @import("sgtg2");
const core = @import("studio_core_malm");
const app_mod = @import("app.zig");

/// Pack RGB hex (e.g. `0x1E1E2E`) + alpha into `segel` sgtg2 `0xAABBGGRR` wire format.
pub inline fn rgba(hex_rgb: u24, alpha: u8) u32 {
    const r: u32 = (hex_rgb >> 16) & 0xFF;
    const g: u32 = (hex_rgb >> 8) & 0xFF;
    const b: u32 = hex_rgb & 0xFF;
    return (@as(u32, alpha) << 24) | (b << 16) | (g << 8) | r;
}

pub const Palette = struct {
    bg: u32,
    lens_bg: u32,
    surface: u32,
    inactive_pane: u32,
    focus_hdr: u32,
    focus_hdr_insert: u32,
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
        // Catppuccin Mocha on segel Liquid Glass (matches tokens.edn :glass :pane alpha 0.55)
        .obsidian => .{
            .bg = rgba(0x1E1E2E, 0x8C),
            .lens_bg = rgba(0x1E1E2E, 0x48),
            .surface = rgba(0x11111B, 0x54),
            .inactive_pane = rgba(0x11111B, 0x6E),
            .focus_hdr = rgba(0x89B4FA, 0x26),
            .focus_hdr_insert = rgba(0xA6E3A1, 0x28),
            .surface_alt = rgba(0x313244, 0x70),
            .selected = rgba(0x89B4FA, 0x32),
            .border = rgba(0x585B70, 0x78),
            .border_focus = rgba(0x89B4FA, 0xF5),
            .fg = rgba(0xCDD6F4, 0xFF),
            .muted = rgba(0xA6ADC8, 0xD8),
            .accent = rgba(0x89B4FA, 0xFF),
            .green = rgba(0xA6E3A1, 0xFF),
            .amber = rgba(0xF9E2AF, 0xFF),
            .red = rgba(0xF38BA8, 0xFF),
            .diff_add_bg = rgba(0xA6E3A1, 0x28),
            .diff_del_bg = rgba(0xF38BA8, 0x28),
            .modal_bg = rgba(0x181825, 0xE8),
        },
        // FT Warm Broadsheet (#fff1e5) frosted glass paper
        .ft => .{
            .bg = rgba(0xFFF1E5, 0xD8),
            .lens_bg = rgba(0xFFF1E5, 0xB8),
            .surface = rgba(0xF6E2D1, 0x9C),
            .inactive_pane = rgba(0xEAD3BE, 0xB8),
            .focus_hdr = rgba(0x990F3D, 0x1E),
            .focus_hdr_insert = rgba(0x09814A, 0x22),
            .surface_alt = rgba(0xEED6C2, 0xA4),
            .selected = rgba(0x990F3D, 0x22),
            .border = rgba(0xC9AE97, 0xA8),
            .border_focus = rgba(0x990F3D, 0xF5),
            .fg = rgba(0x262A33, 0xFF),
            .muted = rgba(0x66605C, 0xE6),
            .accent = rgba(0x0D7680, 0xFF),
            .green = rgba(0x09814A, 0xFF),
            .amber = rgba(0xB06D00, 0xFF),
            .red = rgba(0x990F3D, 0xFF),
            .diff_add_bg = rgba(0x09814A, 0x22),
            .diff_del_bg = rgba(0x990F3D, 0x22),
            .modal_bg = rgba(0xFFF1E5, 0xF5),
        },
    };
}

inline fn sc(logical: f32, scale: f32) f32 {
    return @round(logical * scale);
}

inline fn fpx(logical: f32, scale: f32) u16 {
    return @intFromFloat(@max(10.0, @round(logical * scale)));
}

pub fn leftColWidth(fw: f32, scale: f32) f32 {
    return @min(sc(340, scale), @max(sc(230, scale), fw * 0.22));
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

/// Place a text span whose visual TOP is `y_top` (physical px).
/// Computes the proper font baseline (`y_top + 0.82 * font_px`) for `segel`'s glyph
/// renderer and sets a generous clip rect covering full ascenders and descenders.
fn addSpanTop(
    slot: *sgtg2.FrameSlot,
    x: f32,
    y_top: f32,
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

    const fp: f32 = @floatFromInt(font_px);
    const baseline_y = @round(y_top + fp * 0.82);
    const clip_top = @max(0.0, @floor(y_top - fp * 0.18));
    const clip_h = @min(32000.0, @ceil(fp * 1.48));

    slot.spans[sidx] = .{
        .x_px = @round(x),
        .y_px = baseline_y,
        .clip_x = @intFromFloat(@max(0.0, @floor(x - 2.0))),
        .clip_y = @intFromFloat(clip_top),
        .clip_w = @intFromFloat(@min(@max(8.0, max_w + 4.0), 32000.0)),
        .clip_h = @intFromFloat(clip_h),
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

fn addWrappedText(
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
    // JetBrains Mono advance is ~0.60 * font_px; use 0.62 for clean right breathing room.
    const char_w: f32 = @as(f32, @floatFromInt(font_px)) * 0.62;
    const max_chars: usize = @max(10, @as(usize, @intFromFloat(@floor(max_w / char_w))));
    var y = start_y;
    var paras = std.mem.splitScalar(u8, txt, '\n');
    while (paras.next()) |para| {
        if (y + line_h > max_y) break;
        const trimmed = std.mem.trim(u8, para, "\r");
        if (trimmed.len == 0) {
            y += line_h * 0.45;
            continue;
        }
        var i: usize = 0;
        while (i < trimmed.len and y + line_h <= max_y) {
            const rem = trimmed[i..];
            var take = @min(rem.len, max_chars);
            if (take < rem.len) {
                var back = take;
                while (back > 6 and rem[back] != ' ') : (back -= 1) {}
                if (rem[back] == ' ') take = back;
            }
            const seg = std.mem.trim(u8, rem[0..take], " ");
            if (seg.len > 0) {
                addSpanTop(slot, x, y, max_w, seg, fg, font_px, face, layer);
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
    const scale: f32 = @max(0.5, @as(f32, @floatFromInt(scale_120)) / 120.0);
    const phys_w: u32 = @max(1, @as(u32, @intFromFloat(@round(@as(f32, @floatFromInt(width_logical)) * scale))));
    const phys_h: u32 = @max(1, @as(u32, @intFromFloat(@round(@as(f32, @floatFromInt(height_logical)) * scale))));
    const fw: f32 = @floatFromInt(phys_w);
    const fh: f32 = @floatFromInt(phys_h);
    const pal = paletteFor(app.theme);
    const base_px = fpx(14, scale);

    const slot = writer.beginFrame();
    slot.meta = .{
        .bg_rgba = if (app.lens_mode) pal.lens_bg else pal.bg,
        .fg_rgba = pal.fg,
        // Omit FLAG_OPAQUE so segel composites live Liquid Glass blur & refraction underneath.
        .flags = sgtg2.FLAG_READY | sgtg2.FLAG_FOCUSED | sgtg2.FLAG_FULL_DAMAGE,
    };
    slot.meta.setMetrics(.{
        .phys_w = phys_w,
        .phys_h = phys_h,
        .scale_num = @intCast(scale_120),
        .scale_den = 120,
        .base_font_px = base_px,
        .cell_w = @intFromFloat(@round(@as(f32, @floatFromInt(base_px)) * 0.60)),
        .cell_h = @intFromFloat(@round(@as(f32, @floatFromInt(base_px)) * 1.40)),
        .asc = @intFromFloat(@round(@as(f32, @floatFromInt(base_px)) * 0.82)),
    });

    if (app.lens_mode) {
        drawLens(slot, app, pal, fw, fh, scale);
    } else {
        drawStudio(slot, app, pal, fw, fh, scale);
    }
    _ = writer.commitFrame();
}

fn drawLens(slot: *sgtg2.FrameSlot, app: *const app_mod.App, pal: Palette, fw: f32, fh: f32, scale: f32) void {
    // Ultra-minimal 760x300 pure Liquid Glass canvas: zero static text,
    // clean top-left multi-line wrapping with accent caret at end of text.
    const pad = sc(24, scale);
    const input_px = fpx(16, scale);
    const input_h: f32 = @floatFromInt(input_px);
    const line_h = sc(25, scale);
    const tw = @max(sc(80, scale), fw - pad * 2);
    const max_y = fh - sc(28, scale);
    const char_w = input_h * 0.60;
    const max_chars: usize = @max(10, @as(usize, @intFromFloat(@floor(tw / char_w))));

    var cy = pad;
    var last_len: usize = 0;
    if (app.lens_input.items.len > 0) {
        const txt = app.lens_input.items;
        var i: usize = 0;
        while (i < txt.len and cy + line_h <= max_y) {
            const rem = txt[i..];
            var take = @min(rem.len, max_chars);
            if (take < rem.len) {
                var back = take;
                while (back > 6 and rem[back] != ' ') : (back -= 1) {}
                if (rem[back] == ' ') take = back + 1;
            }
            const seg = rem[0..take];
            addSpanTop(slot, pad, cy, tw, seg, pal.fg, input_px, .prose_regular, 0);
            last_len = seg.len;
            i += take;
            if (i < txt.len) {
                cy += line_h;
                last_len = 0;
            }
        }
    }

    const caret_x = @min(fw - pad - sc(4, scale), pad + @as(f32, @floatFromInt(last_len)) * char_w);
    addRect(slot, caret_x, cy - sc(1, scale), sc(2.2, scale), input_h + sc(3, scale), pal.accent, 0, 0, sc(1, scale), 1);

    if (app.statusText().len > 0) {
        addSpanTop(slot, pad, fh - sc(22, scale), tw, app.statusText(), pal.red, fpx(11, scale), .mono_regular, 0);
    }
}

fn drawPaneFrame(
    slot: *sgtg2.FrameSlot,
    x: f32,
    y: f32,
    w: f32,
    h: f32,
    title: []const u8,
    focused: bool,
    insert_active: bool,
    pal: Palette,
    scale: f32,
) f32 {
    const hdr_h = sc(32, scale);
    const rad = sc(10, scale);
    const focus_col = if (insert_active) pal.green else pal.border_focus;
    const fill = if (focused) @as(u32, 0) else pal.inactive_pane;
    const border_col = if (focused) focus_col else pal.border;
    const bw = if (focused) sc(2.5, scale) else sc(1, scale);

    // Full rounded pane border & subtle inactive scrim so the active pane lifts off the glass
    addRect(slot, x, y, w, h, fill, border_col, bw, rad, 0);

    // Illuminated pane header bar on the focused column
    const hdr_fill = if (focused) (if (insert_active) pal.focus_hdr_insert else pal.focus_hdr) else pal.surface;
    addRect(slot, x + bw, y + bw, @max(0, w - bw * 2), hdr_h, hdr_fill, 0, 0, sc(7, scale), 0);

    var tbuf: [96]u8 = undefined;
    const lbl = if (focused)
        std.fmt.bufPrint(&tbuf, "● {s}", .{title}) catch title
    else
        title;
    addSpanTop(
        slot,
        x + sc(14, scale),
        y + sc(10, scale),
        @max(24, w - sc(28, scale)),
        lbl,
        if (focused) focus_col else pal.muted,
        fpx(12, scale),
        if (focused) .mono_bold else .mono_regular,
        0,
    );
    return y + bw + hdr_h;
}

fn drawStudio(slot: *sgtg2.FrameSlot, app: *const app_mod.App, pal: Palette, fw: f32, fh: f32, scale: f32) void {
    const header_h = sc(44, scale);
    const status_h = sc(36, scale);
    const gap = sc(8, scale);
    const body_y = header_h + gap;
    const body_h = @max(sc(100, scale), fh - header_h - status_h - gap * 2);

    // Top bar
    addRect(slot, 0, 0, fw, header_h, pal.surface, pal.border, sc(1, scale), 0, 0);
    addSpanTop(slot, sc(18, scale), sc(13, scale), sc(160, scale), "PROOFROOM", pal.fg, fpx(15, scale), .mono_bold, 0);

    var hdr_buf: [160]u8 = undefined;
    const hdr_meta = std.fmt.bufPrint(&hdr_buf, "◆ {d} proof   △ {d} choice   ◐ {d} working{s}", .{
        app.state.ripe,
        app.state.choices,
        app.state.working,
        if (app.state.frozen) "   [FROZEN]" else "",
    }) catch "";
    addSpanTop(slot, sc(165, scale), sc(15, scale), fw - sc(380, scale), hdr_meta, if (app.state.frozen) pal.red else pal.muted, fpx(13, scale), .mono_regular, 0);

    const theme_lbl = if (app.theme == .obsidian) "[t] Obsidian" else "[t] FT Paper";
    addSpanTop(slot, @max(sc(180, scale), fw - sc(170, scale)), sc(15, scale), sc(154, scale), theme_lbl, pal.muted, fpx(13, scale), .mono_regular, 0);

    // 3-Column inset Liquid Glass pane geometry
    const usable_w = @max(sc(600, scale), fw - gap * 4);
    const left_x = gap;
    const left_w = leftColWidth(usable_w, scale);
    const center_x = left_x + left_w + gap;
    const center_w = @max(sc(280, scale), (usable_w - left_w) * 0.56);
    const right_x = center_x + center_w + gap;
    const right_w = @max(sc(200, scale), fw - right_x - gap);

    const deck_y = drawPaneFrame(slot, left_x, body_y, left_w, body_h, "DECK", app.col == .deck, false, pal, scale);
    const ev_y = drawPaneFrame(slot, center_x, body_y, center_w, body_h, "EVIDENCE", app.col == .evidence, false, pal, scale);
    var chat_hdr_buf: [64]u8 = undefined;
    const chat_hdr = if (app.chat_data) |*cd|
        std.fmt.bufPrint(&chat_hdr_buf, "LIVE SESSION · {s}", .{if (cd.worker.len > 0) cd.worker else "warm"}) catch "LIVE SESSION"
    else
        "LIVE SESSION";
    const chat_y = drawPaneFrame(slot, right_x, body_y, right_w, body_h, chat_hdr, app.col == .chat, app.col == .chat and app.mode == .insert, pal, scale);

    drawDeckRail(slot, app, pal, left_x, deck_y, left_w, body_y + body_h - deck_y, scale);
    drawEvidenceCanvas(slot, app, pal, center_x, ev_y, center_w, body_y + body_h - ev_y, scale);
    drawChatPane(slot, app, pal, right_x, chat_y, right_w, body_y + body_h - chat_y, scale);

    // Bottom Vim status bar with active mode + active pane pill
    const sy = fh - status_h;
    addRect(slot, 0, sy, fw, status_h, pal.surface, pal.border, sc(1, scale), 0, 0);
    const mode_lbl = if (app.mode == .insert) "INSERT" else "NORMAL";
    const mode_col = if (app.mode == .insert) pal.green else pal.accent;
    addRect(slot, sc(12, scale), sy + sc(6, scale), sc(76, scale), sc(24, scale), pal.surface_alt, mode_col, sc(1, scale), sc(5, scale), 0);
    addSpanTop(slot, sc(22, scale), sy + sc(11, scale), sc(60, scale), mode_lbl, mode_col, fpx(12, scale), .mono_bold, 0);

    const col_lbl: []const u8 = switch (app.col) {
        .deck => "▸ DECK",
        .evidence => "▸ EVIDENCE",
        .chat => "▸ CHAT",
    };
    addRect(slot, sc(96, scale), sy + sc(6, scale), sc(112, scale), sc(24, scale), pal.surface_alt, mode_col, sc(1, scale), sc(5, scale), 0);
    addSpanTop(slot, sc(106, scale), sy + sc(11, scale), sc(96, scale), col_lbl, mode_col, fpx(12, scale), .mono_bold, 0);

    const status = if (app.statusText().len > 0)
        app.statusText()
    else
        "h/l switch pane · j/k move · Enter hunk · i chat · L land · u undo · x xray · b bay · f filter · t theme";
    addSpanTop(slot, sc(220, scale), sy + sc(11, scale), fw - sc(234, scale), status, pal.muted, fpx(12.5, scale), .mono_regular, 0);

    if (app.show_seal_modal) {
        drawSealModal(slot, app, pal, fw, fh, scale);
    }
}

fn drawDeckRail(slot: *sgtg2.FrameSlot, app: *const app_mod.App, pal: Palette, x: f32, y: f32, w: f32, h: f32, scale: f32) void {
    const pad = sc(12, scale);
    var fbuf: [64]u8 = undefined;
    const ftxt = std.fmt.bufPrint(&fbuf, "[f] {s} ({d})", .{ app_mod.filterLabel(app.filter), app.filtered.items.len }) catch "All";
    addRect(slot, x + pad, y + sc(12, scale), w - pad * 2, sc(28, scale), pal.surface_alt, pal.border, sc(1, scale), sc(6, scale), 0);
    addSpanTop(slot, x + pad + sc(10, scale), y + sc(19, scale), w - pad * 2 - sc(20, scale), ftxt, pal.accent, fpx(12.5, scale), .mono_bold, 0);

    var cy = y + sc(52, scale);
    const max_y = y + h - sc(10, scale);
    const row_h = sc(56, scale);
    const max_rows: usize = @max(1, @as(usize, @intFromFloat(@floor((max_y - cy) / row_h))));
    const start_i: usize = if (app.selected_idx >= max_rows) app.selected_idx - max_rows + 1 else 0;

    if (app.filtered.items.len == 0) {
        addSpanTop(slot, x + pad, cy + sc(10, scale), w - pad * 2, "Deck clear. Cmd+I to capture.", pal.muted, fpx(13, scale), .prose_italic, 0);
        return;
    }

    var idx = start_i;
    while (idx < app.filtered.items.len and cy + row_h <= max_y) : (idx += 1) {
        const it = &app.state.items.items[app.filtered.items[idx]];
        const selected = idx == app.selected_idx;
        if (selected) {
            addRect(slot, x + sc(8, scale), cy, w - sc(16, scale), row_h - sc(6, scale), pal.selected, pal.border_focus, sc(1, scale), sc(7, scale), 0);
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
        addSpanTop(slot, x + pad + sc(2, scale), cy + sc(8, scale), w - pad * 2 - sc(4, scale), top, if (selected) pal.fg else gcol, fpx(13, scale), .prose_bold, 0);

        var sub_buf: [96]u8 = undefined;
        const jj_short = it.jj[0..@min(it.jj.len, 6)];
        const sub = std.fmt.bufPrint(&sub_buf, "{s} · +{d}/-{d} · {s}", .{ jj_short, it.adds, it.dels, it.status }) catch jj_short;
        addSpanTop(slot, x + pad + sc(16, scale), cy + sc(29, scale), w - pad * 2 - sc(18, scale), sub, pal.muted, fpx(11.5, scale), .mono_regular, 0);
        cy += row_h;
    }
}

fn drawEvidenceCanvas(slot: *sgtg2.FrameSlot, app: *const app_mod.App, pal: Palette, x: f32, y: f32, w: f32, h: f32, scale: f32) void {
    const pad = sc(22, scale);
    const inner_w = @max(sc(120, scale), w - pad * 2);
    const max_y = y + h - sc(14, scale);
    const it = app.currentItem() orelse {
        addSpanTop(slot, x + pad, y + sc(28, scale), inner_w, "Nothing awaiting verification.", pal.muted, fpx(16, scale), .prose_italic, 0);
        return;
    };

    var cy = y + sc(18, scale);

    var eye_buf: [140]u8 = undefined;
    const eye = std.fmt.bufPrint(&eye_buf, "{s} · {s}   jj:{s}   {s}   +{d}/-{d}", .{
        it.project, it.slug, it.jj[0..@min(it.jj.len, 8)], it.tier, it.adds, it.dels,
    }) catch it.slug;
    addSpanTop(slot, x + pad, cy, inner_w, eye, pal.muted, fpx(12, scale), .mono_regular, 0);
    cy += sc(24, scale);

    // Editorial claim headline
    const claim_px = fpx(18, scale);
    cy = addWrappedText(slot, x + pad, cy, inner_w, max_y, it.claim, pal.fg, claim_px, sc(27, scale), .prose_bold, 0);
    cy += sc(10, scale);

    // Verification facts ribbon
    var cx = x + pad;
    const badge_px = fpx(12, scale);
    const badge_h = sc(26, scale);
    for (it.checks.items) |chk| {
        const btxt_w = @as(f32, @floatFromInt(chk.name.len + 2)) * @as(f32, @floatFromInt(badge_px)) * 0.62 + sc(18, scale);
        const badge_w = @min(sc(170, scale), btxt_w);
        if (cx + badge_w > x + w - pad) break;
        const col = if (chk.ok) pal.green else pal.red;
        addRect(slot, cx, cy, badge_w, badge_h, pal.surface_alt, col, sc(1, scale), sc(6, scale), 0);
        var bbuf: [48]u8 = undefined;
        const btxt = std.fmt.bufPrint(&bbuf, "{s} {s}", .{ if (chk.ok) "✓" else "✗", chk.name }) catch chk.name;
        addSpanTop(slot, cx + sc(8, scale), cy + sc(6, scale), badge_w - sc(12, scale), btxt, col, badge_px, .mono_bold, 0);
        cx += badge_w + sc(8, scale);
    }
    cy += badge_h + sc(14, scale);

    if (app.show_xray) {
        drawXrayPanel(slot, app, pal, x + pad, cy, inner_w, max_y - cy, scale);
        return;
    }

    if (app.hunk_file) |hf| {
        drawHunkPanel(slot, app, pal, hf, x + pad, cy, inner_w, max_y - cy, scale);
        return;
    }

    // Choice Contract card
    if (it.choice) |*ch| {
        const opt_row_h = sc(28, scale);
        const ch_h = @min(sc(210, scale), sc(58, scale) + @as(f32, @floatFromInt(ch.options.items.len)) * opt_row_h);
        if (cy + ch_h < max_y) {
            addRect(slot, x + pad, cy, inner_w, ch_h, pal.surface_alt, pal.amber, sc(1, scale), sc(8, scale), 0);
            addSpanTop(slot, x + pad + sc(14, scale), cy + sc(12, scale), inner_w - sc(28, scale), ch.question, pal.fg, fpx(14, scale), .prose_bold, 0);
            var oy = cy + sc(42, scale);
            for (ch.options.items, 0..) |opt, oi| {
                if (oy + opt_row_h > cy + ch_h) break;
                var obuf: [128]u8 = undefined;
                const rec = if (opt.recommended) " ★ [.]" else "";
                const otxt = std.fmt.bufPrint(&obuf, "[{d}] {s}{s}", .{ oi + 1, opt.label, rec }) catch opt.label;
                addSpanTop(slot, x + pad + sc(16, scale), oy, inner_w - sc(32, scale), otxt, if (opt.recommended) pal.amber else pal.fg, fpx(13, scale), .mono_regular, 0);
                oy += opt_row_h;
            }
            cy += ch_h + sc(14, scale);
        }
    }

    // Inline GPU Visual Proofs
    if (app.uploaded_visuals.items.len > 0 and cy + sc(160, scale) < max_y) {
        addSpanTop(slot, x + pad, cy, inner_w, "VISUAL PROOFS", pal.muted, fpx(11.5, scale), .mono_bold, 0);
        cy += sc(20, scale);
        var ix = x + pad;
        const thumb_h = sc(128, scale);
        for (app.uploaded_visuals.items) |vis| {
            const idx = slot.meta.image_count;
            if (idx >= sgtg2.MAX_IMAGES) break;
            const thumb_w = @min(sc(250, scale), (inner_w - sc(12, scale)) * 0.5);
            slot.images[idx] = .{
                .image_id = vis.image_id,
                .layer = 1,
                .flags = sgtg2.IMG_ROUNDED_CLIP,
                .dst_x = ix,
                .dst_y = cy,
                .dst_w = thumb_w,
                .dst_h = thumb_h,
                .radius_px = sc(8, scale),
            };
            slot.meta.image_count = idx + 1;
            addSpanTop(slot, ix + sc(4, scale), cy + thumb_h + sc(4, scale), thumb_w - sc(8, scale), vis.label, pal.muted, fpx(11, scale), .mono_regular, 0);
            ix += thumb_w + sc(12, scale);
        }
        cy += thumb_h + sc(28, scale);
    } else if (it.visuals.items.len > 0 and cy + sc(32, scale) < max_y) {
        var vbuf: [120]u8 = undefined;
        const vtxt = std.fmt.bufPrint(&vbuf, "Visual proof: {s}", .{std.fs.path.basename(it.visuals.items[0])}) catch "";
        addSpanTop(slot, x + pad, cy, inner_w, vtxt, pal.accent, fpx(12.5, scale), .mono_regular, 0);
        cy += sc(26, scale);
    }

    // Assumptions & Risk
    if (it.assumptions.items.len > 0 and cy + sc(42, scale) < max_y) {
        addSpanTop(slot, x + pad, cy, inner_w, "ASSUMPTIONS & RISK", pal.muted, fpx(11.5, scale), .mono_bold, 0);
        cy += sc(20, scale);
        for (it.assumptions.items) |a| {
            if (cy + sc(24, scale) > max_y) break;
            cy = addWrappedText(slot, x + pad + sc(6, scale), cy, inner_w - sc(10, scale), max_y, a, pal.amber, fpx(13, scale), sc(21, scale), .prose_regular, 0);
        }
        cy += sc(10, scale);
    }

    // Blast-Radius files
    const footer_reserve = sc(34, scale);
    if (cy + sc(44, scale) < max_y - footer_reserve) {
        addSpanTop(slot, x + pad, cy, inner_w, "BLAST RADIUS  (j/k select · Enter opens hunk)", pal.muted, fpx(11.5, scale), .mono_bold, 0);
        cy += sc(24, scale);
        const brow_h = sc(30, scale);
        for (it.blast.items, 0..) |bf, bi| {
            if (cy + brow_h > max_y - footer_reserve) break;
            const focused = app.col == .evidence and bi == app.blast_idx;
            if (focused) {
                addRect(slot, x + pad - sc(6, scale), cy - sc(3, scale), inner_w + sc(12, scale), brow_h - sc(2, scale), pal.selected, pal.border_focus, sc(1, scale), sc(5, scale), 0);
            }
            var fbuf: [160]u8 = undefined;
            const ftxt = std.fmt.bufPrint(&fbuf, "{s} {s}  (+{d}/-{d})", .{
                if (focused) "▸" else " ", bf.file, bf.adds, bf.dels,
            }) catch bf.file;
            addSpanTop(slot, x + pad, cy + sc(4, scale), inner_w, ftxt, if (focused) pal.fg else pal.muted, fpx(13, scale), .mono_regular, 0);
            cy += brow_h;
        }
    }

    const land_cue = if (std.mem.eql(u8, it.tier, "L3")) "[L] Seal & Land (L3)   [x] Live X-Ray   [b] Kaj Bay" else "[L] Land   [u] Undo   [x] Live X-Ray   [b] Kaj Bay";
    addSpanTop(slot, x + pad, max_y - sc(22, scale), inner_w, land_cue, pal.accent, fpx(12.5, scale), .mono_bold, 0);
}

fn drawHunkPanel(slot: *sgtg2.FrameSlot, app: *const app_mod.App, pal: Palette, file_path: []const u8, x: f32, y: f32, w: f32, h: f32, scale: f32) void {
    addRect(slot, x, y, w, h, pal.surface, pal.border_focus, sc(1, scale), sc(8, scale), 0);
    var hbuf: [180]u8 = undefined;
    const hdr = std.fmt.bufPrint(&hbuf, "HUNK · {s}   (j/k scroll · Esc back)", .{file_path}) catch file_path;
    addSpanTop(slot, x + sc(12, scale), y + sc(10, scale), w - sc(24, scale), hdr, pal.accent, fpx(13, scale), .mono_bold, 0);

    const diff_txt = if (app.diff_data) |*d| d.diff else "";
    if (diff_txt.len == 0) {
        addSpanTop(slot, x + sc(12, scale), y + sc(38, scale), w - sc(24, scale), "No unified diff hunks for this file.", pal.muted, fpx(13, scale), .mono_regular, 0);
        return;
    }

    var cy = y + sc(36, scale);
    const line_h = sc(21, scale);
    const max_y = y + h - sc(10, scale);
    var lines = std.mem.splitScalar(u8, diff_txt, '\n');
    var line_no: usize = 0;
    while (lines.next()) |line| : (line_no += 1) {
        if (line_no < app.evidence_scroll) continue;
        if (cy + line_h > max_y) break;
        const col: u32 = if (std.mem.startsWith(u8, line, "+") and !std.mem.startsWith(u8, line, "+++"))
            pal.green
        else if (std.mem.startsWith(u8, line, "-") and !std.mem.startsWith(u8, line, "---"))
            pal.red
        else if (std.mem.startsWith(u8, line, "@@"))
            pal.accent
        else
            pal.fg;
        if (col == pal.green) {
            addRect(slot, x + sc(4, scale), cy - sc(1, scale), w - sc(8, scale), line_h, pal.diff_add_bg, 0, 0, sc(2, scale), 0);
        } else if (col == pal.red) {
            addRect(slot, x + sc(4, scale), cy - sc(1, scale), w - sc(8, scale), line_h, pal.diff_del_bg, 0, 0, sc(2, scale), 0);
        }
        addSpanTop(slot, x + sc(12, scale), cy + sc(2, scale), w - sc(24, scale), line, col, fpx(12, scale), .mono_regular, 0);
        cy += line_h;
    }
}

fn drawXrayPanel(slot: *sgtg2.FrameSlot, app: *const app_mod.App, pal: Palette, x: f32, y: f32, w: f32, h: f32, scale: f32) void {
    addRect(slot, x, y, w, h, pal.surface, pal.accent, sc(1, scale), sc(8, scale), 0);
    addSpanTop(slot, x + sc(14, scale), y + sc(12, scale), w - sc(28, scale), "LIVE X-RAY  (x / Esc to close)", pal.accent, fpx(13, scale), .mono_bold, 0);
    var cy = y + sc(38, scale);
    const max_y = y + h - sc(12, scale);

    const xp = if (app.xray_data) |*d| d else {
        addSpanTop(slot, x + sc(14, scale), cy, w - sc(28, scale), "Loading live worker telemetry...", pal.muted, fpx(13, scale), .mono_regular, 0);
        return;
    };

    var mbuf: [180]u8 = undefined;
    const meta = std.fmt.bufPrint(&mbuf, "Worker {s} · {s} · {s} · phase:{s}", .{
        xp.worker, xp.state, xp.model, if (xp.wf_phase.len > 0) xp.wf_phase else "-",
    }) catch "";
    addSpanTop(slot, x + sc(14, scale), cy, w - sc(28, scale), meta, pal.fg, fpx(13, scale), .mono_bold, 0);
    cy += sc(26, scale);

    if (xp.workspace.len > 0 and cy + sc(24, scale) < max_y) {
        addSpanTop(slot, x + sc(14, scale), cy, w - sc(28, scale), xp.workspace, pal.muted, fpx(12, scale), .mono_regular, 0);
        cy += sc(24, scale);
    }
    if (xp.recent_tools.items.len > 0 and cy + sc(30, scale) < max_y) {
        addSpanTop(slot, x + sc(14, scale), cy, w - sc(28, scale), "RECENT TOOL CALLS", pal.muted, fpx(11.5, scale), .mono_bold, 0);
        cy += sc(20, scale);
        for (xp.recent_tools.items) |tool| {
            if (cy + sc(22, scale) > max_y) break;
            addSpanTop(slot, x + sc(18, scale), cy, w - sc(34, scale), tool, pal.fg, fpx(12, scale), .mono_regular, 0);
            cy += sc(22, scale);
        }
        cy += sc(10, scale);
    }
    if (xp.dirty_stat.len > 0 and cy + sc(30, scale) < max_y) {
        addSpanTop(slot, x + sc(14, scale), cy, w - sc(28, scale), "DIRTY WORKSPACE DIFF STAT", pal.muted, fpx(11.5, scale), .mono_bold, 0);
        cy += sc(20, scale);
        var lines = std.mem.splitScalar(u8, xp.dirty_stat, '\n');
        while (lines.next()) |ln| {
            if (cy + sc(20, scale) > max_y) break;
            addSpanTop(slot, x + sc(18, scale), cy, w - sc(34, scale), ln, pal.amber, fpx(12, scale), .mono_regular, 0);
            cy += sc(20, scale);
        }
    }
}

fn drawChatPane(slot: *sgtg2.FrameSlot, app: *const app_mod.App, pal: Palette, x: f32, y: f32, w: f32, h: f32, scale: f32) void {
    const pad = sc(16, scale);
    const inner_w = @max(sc(120, scale), w - pad * 2);
    const composer_h = sc(76, scale);
    const msg_max_y = y + h - composer_h - sc(16, scale);

    var cy = y + sc(14, scale);
    if (app.chat_data) |*cd| {
        const start_i = @min(app.chat_scroll, cd.messages.items.len);
        for (cd.messages.items[start_i..]) |*msg| {
            if (cy + sc(34, scale) > msg_max_y) break;
            const is_user = std.mem.eql(u8, msg.role, "user");
            const role_lbl = if (is_user) "YOU" else "WORKER";
            const role_col = if (is_user) pal.accent else pal.green;
            addSpanTop(slot, x + pad, cy, inner_w, role_lbl, role_col, fpx(11, scale), .mono_bold, 0);
            cy += sc(18, scale);
            cy = addWrappedText(slot, x + pad, cy, inner_w, msg_max_y, msg.text, pal.fg, fpx(13.5, scale), sc(21, scale), .prose_regular, 0);
            cy += sc(12, scale);
        }
    } else {
        _ = addWrappedText(slot, x + pad, cy, inner_w, msg_max_y, "Press i to interrogate or steer this Thread's warm Worker.", pal.muted, fpx(13.5, scale), sc(21, scale), .prose_italic, 0);
    }

    const comp_y = y + h - composer_h - sc(10, scale);
    const comp_border = if (app.mode == .insert) pal.green else pal.border;
    addRect(slot, x + pad, comp_y, inner_w, composer_h, pal.surface_alt, comp_border, sc(if (app.mode == .insert) 2 else 1, scale), sc(8, scale), 0);
    if (app.composer.items.len == 0) {
        const ph = if (app.mode == .insert) "Ask or edit via warm Worker... (Enter sends · Esc normal)" else "[i] Interrogate or edit via warm Worker...";
        _ = addWrappedText(slot, x + pad + sc(10, scale), comp_y + sc(12, scale), inner_w - sc(20, scale), comp_y + composer_h - sc(8, scale), ph, pal.muted, fpx(13, scale), sc(20, scale), .prose_italic, 0);
    } else {
        _ = addWrappedText(slot, x + pad + sc(10, scale), comp_y + sc(12, scale), inner_w - sc(20, scale), comp_y + composer_h - sc(8, scale), app.composer.items, pal.fg, fpx(13.5, scale), sc(21, scale), .prose_regular, 0);
    }
}

fn drawSealModal(slot: *sgtg2.FrameSlot, app: *const app_mod.App, pal: Palette, fw: f32, fh: f32, scale: f32) void {
    const mw = @min(fw - sc(80, scale), sc(560, scale));
    const mh = sc(200, scale);
    const mx = (fw - mw) * 0.5;
    const my = (fh - mh) * 0.5;
    addRect(slot, mx, my, mw, mh, pal.modal_bg, pal.red, sc(2, scale), sc(12, scale), 2);
    addSpanTop(slot, mx + sc(22, scale), my + sc(20, scale), mw - sc(44, scale), "L3 EXPLICIT SEAL REQUIRED", pal.red, fpx(15, scale), .mono_bold, 2);
    if (app.currentItem()) |it| {
        addSpanTop(slot, mx + sc(22, scale), my + sc(54, scale), mw - sc(44, scale), it.claim, pal.fg, fpx(15, scale), .prose_bold, 2);
        addSpanTop(slot, mx + sc(22, scale), my + sc(90, scale), mw - sc(44, scale), it.risk, pal.amber, fpx(13, scale), .prose_regular, 2);
    }
    addSpanTop(slot, mx + sc(22, scale), my + sc(146, scale), mw - sc(44, scale), "[y / Enter] Seal & Land      [n / Esc] Cancel", pal.accent, fpx(13.5, scale), .mono_bold, 2);
}
