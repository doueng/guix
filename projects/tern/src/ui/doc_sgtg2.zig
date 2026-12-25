//! Structured docs (doc.zig) onto an SGTG v2 FrameSlot: each window that
//! shows a buffer with a doc gets its layout as JetBrains Mono spans and
//! glass LayerRects in place of its cells. Everything else on the slice
//! (the command line, other windows, separators) stays the cell grid.
//!
//! Spans sit on the cell grid's columns, so a layout that fits the
//! window's columns fits its pixels; each is clipped to its window too.
const std = @import("std");
const proto = @import("sgtg2");
const doc = @import("doc.zig");
const fold = @import("../core/fold.zig");

/// Where the keys go, as one window sees it: it is the only window, the
/// keys go to it, or they go to another window.
pub const Focus = enum(u8) { alone, keys, other };

/// A window showing a doc, in the slice's rows.
pub const View = struct {
    d: *const doc.Doc,
    x: u16,
    y: u16,
    w: u16,
    h: u16,
    /// Rows of it to paint, from the top: a popup has those below.
    shown: u16 = std.math.maxInt(u16),
    top: u64 = 0,
    cursor: u64 = 0,
    select: bool = true,
    focus: Focus = .alone,
    hidden: []const fold.Range = &.{},
    mark: ?doc.Mark = null,
    /// Rows under the window that the line round it takes in: the screen's
    /// bottom line, which is no window's, or the line would stop short of the pane.
    foot: u16 = 0,
};

/// Everything a view's pixels come from: the doc's hash, the window,
/// where it is scrolled, the cursor's line, the focus and what is selected. Equal for an idle redraw,
/// so the frame is not published again.
pub fn hashViews(h: *std.hash.Wyhash, views: []const View) void {
    for (views) |v| {
        const parts = .{ v.d.hash, v.x, v.y, v.w, v.h, v.shown, v.top, v.cursor, v.select, v.focus, v.hidden.len, v.foot };
        inline for (parts) |p| h.update(std.mem.asBytes(&p));
        for (v.hidden) |r| h.update(std.mem.asBytes(&r));
        if (v.mark) |m| inline for (.{ m.b.edits, m.r.kind, m.r.from, m.r.to, m.r.l1, m.r.l2, m.r.c1, m.r.c2, m.ts }) |p| h.update(std.mem.asBytes(&p));
    }
}

fn rgba(rgb: doc.Rgb, alpha: u8) u32 {
    const r: u32 = (rgb >> 16) & 0xFF;
    const g: u32 = (rgb >> 8) & 0xFF;
    const b: u32 = rgb & 0xFF;
    return r | (g << 8) | (b << 16) | (@as(u32, alpha) << 24);
}

fn faceId(f: doc.Face) u8 {
    return @backingInt(switch (f) {
        .regular => proto.FontFaceId.mono_regular,
        .bold => proto.FontFaceId.mono_bold,
        .italic => proto.FontFaceId.mono_italic,
    });
}

/// Draw order and z: cards under their stripes, code frames, the
/// cursor's line, what is selected, then pills; the slot's 128 rects go to cards first.
const order = [_]doc.BoxKind{ .card, .stripe, .code, .select, .region, .pill, .rule };

/// The line around the window the keys go to. It stays inside the pane, or it
/// would be cut off: where the window ends with the grid the line is on the
/// pane's edge, and elsewhere it is on the window's own edge.
/// See-through, as it is always on screen and must not pull the eye. A pane may
/// end between two pixels, where a 1px line all but fades out.
const frame_px: f32 = 1.5;
pub const frame_rgba = rgba(doc.col_current, 0x73);

var out_buf: doc.Out = .{};

/// Pixels between each side of the grid and the surface's own.
pub const Room = struct { left: f32 = 0, above: f32 = 0, right: f32 = 0, below: f32 = 0 };

/// VIEWS painted over SLOT, whose cells and spans the grid translation
/// already wrote for the slice. AROUND is what the surface has past the grid.
pub fn paint(slot: *proto.FrameSlot, views: []const View, cell_w: u16, cell_h: u16, font_px: u16, asc: u16, glass: bool, around: Room) void {
    const cw: f32 = @floatFromInt(@max(cell_w, 1));
    const ch: f32 = @floatFromInt(@max(cell_h, 1));
    const asc_f: f32 = @floatFromInt(@min(@max(asc, 8), @max(cell_h, 9) - 1));
    const scols = slot.meta.cols;
    const srows = slot.meta.rows;
    var span_n = slot.meta.span_count;
    var utf8_n = slot.meta.utf8_len;
    var rect_n = slot.meta.rect_count;
    for (views) |v| {
        const x1 = @min(@as(u32, v.x) + v.w, scols);
        const full = @min(@as(u32, v.y) + v.h, srows);
        const y1 = @min(full, @as(u32, v.y) + v.shown);
        if (x1 <= v.x or y1 <= v.y) continue;
        // The window's cells give way to the layout.
        for (v.y..y1) |r| {
            for (v.x..x1) |c| slot.cells[r * scols + c] = .{ .cp = ' ', .fg_rgba = slot.meta.fg_rgba, .bg_rgba = 0, .attrs = 0 };
            slot.meta.markRowDirty(r);
        }
        // Nor does a picture placed from the grid show through.
        var ii: u32 = 0;
        var keep: u32 = 0;
        while (ii < slot.meta.image_count) : (ii += 1) {
            const im = slot.images[ii];
            const inside = im.dst_x >= @as(f32, @floatFromInt(v.x)) * cw and im.dst_x < @as(f32, @floatFromInt(x1)) * cw and
                im.dst_y >= @as(f32, @floatFromInt(v.y)) * ch and im.dst_y < @as(f32, @floatFromInt(y1)) * ch;
            if (inside) continue;
            slot.images[keep] = im;
            keep += 1;
        }
        slot.meta.image_count = keep;
        const o = &out_buf;
        doc.layout(v.d, .{ .w = @intCast(x1 - v.x), .h = @intCast(full - v.y), .top = v.top, .cursor = v.cursor, .select = v.select, .hidden = v.hidden, .mark = v.mark }, o);
        const clip_x: i16 = @intFromFloat(@as(f32, @floatFromInt(v.x)) * cw);
        const clip_y: i16 = @intFromFloat(@as(f32, @floatFromInt(v.y)) * ch);
        const clip_w: u16 = @intFromFloat(@as(f32, @floatFromInt(x1 - v.x)) * cw);
        const clip_h: u16 = @intFromFloat(@as(f32, @floatFromInt(y1 - v.y)) * ch);
        // One rect is kept back: a page with more boxes than the slot holds,
        // this one or one above, must not cost the frame that says where the
        // keys go.
        const room = proto.MAX_RECTS - 1;
        for (order) |kind| {
            for (o.boxesSlice()) |b| {
                if (b.kind != kind or rect_n >= room or v.y + b.row >= y1) continue;
                const bx = (@as(f32, @floatFromInt(v.x)) + @as(f32, @floatFromInt(b.col))) * cw;
                const by = (@as(f32, @floatFromInt(v.y)) + @as(f32, @floatFromInt(b.row))) * ch;
                const bw = @as(f32, @floatFromInt(b.cols)) * cw;
                const bh = @as(f32, @floatFromInt(@min(b.rows, y1 - v.y - b.row))) * ch;
                slot.rects[rect_n] = switch (kind) {
                    // Inset 2px top and bottom: cards on adjacent rows stay apart.
                    .card => .{ .x_px = bx, .y_px = by + 2, .w_px = bw, .h_px = bh - 4, .radius_px = 10, .border_w_px = 1, .fill_rgba = rgba(b.rgb, if (glass) 0x99 else 0xff), .border_rgba = rgba(doc.col_raised, 0xff), .z_index = 0 },
                    .stripe => .{ .x_px = bx + 1, .y_px = by + 6, .w_px = 3, .h_px = @max(bh - 12, 0), .radius_px = 1.5, .fill_rgba = rgba(b.rgb, 0xff), .z_index = 1 },
                    .code => .{ .x_px = bx, .y_px = by + 1, .w_px = bw, .h_px = bh - 2, .radius_px = 6, .fill_rgba = rgba(b.rgb, 0xcc), .z_index = 2 },
                    .select => .{ .x_px = bx, .y_px = by + 1, .w_px = bw, .h_px = bh - 2, .radius_px = 6, .fill_rgba = if (v.focus == .other) rgba(doc.col_dim, 0x1c) else rgba(b.rgb, 0x2e), .z_index = 3 },
                    // See-through and under the pills, so every colour on it stays.
                    .region => .{ .x_px = bx, .y_px = by, .w_px = bw, .h_px = bh, .radius_px = 3, .fill_rgba = rgba(b.rgb, 0x50), .z_index = 3 },
                    .pill => .{ .x_px = bx, .y_px = by + 3, .w_px = bw, .h_px = bh - 6, .radius_px = (bh - 6) / 2, .fill_rgba = rgba(b.rgb, 0x30), .z_index = 4 },
                    .rule => .{ .x_px = bx, .y_px = by + bh / 2, .w_px = bw, .h_px = 1, .fill_rgba = rgba(b.rgb, 0x66), .z_index = 1 },
                };
                rect_n += 1;
            }
        }
        if (v.focus == .keys and rect_n < proto.MAX_RECTS) {
            const left = if (v.x == 0) around.left else 0;
            const above = if (v.y == 0) around.above else 0;
            const right = if (x1 == scols) around.right else 0;
            const foot = if (y1 == @as(u32, v.y) + v.h) @min(v.foot, srows - y1) else 0;
            const below = @as(f32, @floatFromInt(foot)) * ch + if (y1 + foot == srows) around.below else 0;
            slot.rects[rect_n] = .{ .x_px = @as(f32, @floatFromInt(clip_x)) - left, .y_px = @as(f32, @floatFromInt(clip_y)) - above, .w_px = @as(f32, @floatFromInt(clip_w)) + left + right, .h_px = @as(f32, @floatFromInt(clip_h)) + above + below, .radius_px = 10, .border_w_px = frame_px, .border_rgba = frame_rgba, .z_index = 5 };
            rect_n += 1;
        }
        for (o.textsSlice()) |t| {
            if (v.y + t.row >= y1) continue;
            if (span_n >= proto.MAX_SPANS) break;
            const len: u32 = @intCast(@min(t.bytes.len, std.math.maxInt(u16)));
            if (utf8_n + len > proto.MAX_UTF8_BYTES) break;
            @memcpy(slot.utf8_arena[utf8_n .. utf8_n + len], t.bytes[0..len]);
            slot.spans[span_n] = .{
                .x_px = (@as(f32, @floatFromInt(v.x)) + @as(f32, @floatFromInt(t.col))) * cw,
                .y_px = (@as(f32, @floatFromInt(v.y)) + @as(f32, @floatFromInt(t.row))) * ch + asc_f,
                .clip_x = clip_x,
                .clip_y = clip_y,
                .clip_w = clip_w,
                .clip_h = clip_h,
                .utf8_off = utf8_n,
                .utf8_len = @intCast(len),
                .font_px = @max(font_px, 8),
                .face_id = faceId(t.face),
                .flags = proto.SPAN_APPLY_SCROLL,
                .fg_rgba = rgba(t.rgb, 0xff),
            };
            utf8_n += len;
            span_n += 1;
        }
    }
    slot.meta.span_count = span_n;
    slot.meta.utf8_len = utf8_n;
    slot.meta.rect_count = rect_n;
}
