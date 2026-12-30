const std = @import("std");
const core = @import("css_box_core_malm");
const html_mod = @import("html.zig");
const css_mod = @import("css.zig");
const font_mod = @import("font.zig");

const DomTree = html_mod.DomTree;
const DomNode = html_mod.DomNode;
const NO_NODE = html_mod.NO_NODE;
const ComputedStyle = css_mod.ComputedStyle;
const Rgba8 = css_mod.Rgba8;
const FontSet = font_mod.FontSet;
const FontSlot = font_mod.FontSlot;

pub const FX: f32 = @floatFromInt(core.FX_SCALE);
pub const MAX_LAYOUT_DEPTH: u32 = 128;
const MAX_TABLE_COLS: usize = 24;

pub fn pxToFx(px: f32) i32 {
    if (!std.math.isFinite(px) or px <= 0.0) return 0;
    const scaled = px * FX;
    if (!std.math.isFinite(scaled) or scaled >= @as(f32, @floatFromInt(core.MAX_DIM))) return core.MAX_DIM;
    return @intFromFloat(@round(scaled));
}

pub fn insetToFx(px: f32) i32 {
    if (!std.math.isFinite(px) or px <= 0.0) return 0;
    const scaled = px * FX;
    if (!std.math.isFinite(scaled) or scaled >= @as(f32, @floatFromInt(core.MAX_INSET))) return core.MAX_INSET;
    return @intFromFloat(@round(scaled));
}

pub fn fxToPx(fx: i32) f32 {
    return @as(f32, @floatFromInt(fx)) / FX;
}

pub fn isSecretInput(nd: *const DomNode) bool {
    return nd.tag == .input and std.ascii.eqlIgnoreCase(nd.input_type, "password");
}

// CSS 2.1 §8.3.1 vertical margin collapse: both non-negative take max, both negative take min, opposite signs sum.
pub fn collapseMarginsPx(a: f32, b: f32) f32 {
    if (!std.math.isFinite(a) or !std.math.isFinite(b)) return 0.0;
    if (a >= 0.0 and b >= 0.0) return @max(a, b);
    if (a < 0.0 and b < 0.0) return @min(a, b);
    return a + b;
}

pub const PaintBox = struct {
    x: f32,
    y: f32,
    w: f32,
    h: f32,
    bg: Rgba8,
    bt: f32 = 0.0,
    br: f32 = 0.0,
    bb: f32 = 0.0,
    bl: f32 = 0.0,
    bt_col: Rgba8 = .{ .r = 0, .g = 0, .b = 0, .a = 0 },
    br_col: Rgba8 = .{ .r = 0, .g = 0, .b = 0, .a = 0 },
    bb_col: Rgba8 = .{ .r = 0, .g = 0, .b = 0, .a = 0 },
    bl_col: Rgba8 = .{ .r = 0, .g = 0, .b = 0, .a = 0 },
};

pub const PaintTextRun = struct {
    x: f32,
    baseline_y: f32,
    font_slot: FontSlot,
    font_size_px: f32,
    letter_spacing_px: f32,
    color: Rgba8,
    text: []const u8,
};

const TableLayoutInfo = struct {
    col_count: usize = 0,
    col_w_fx: [MAX_TABLE_COLS]i32 = @splat(0),
    row_span_remain: [MAX_TABLE_COLS]u16 = @splat(0),
    active: bool = false,
};

const BlockMarginResult = struct {
    box: core.LayoutBox,
    eff_mt: f32,
    eff_mb: f32,
    collapsed_through: bool,
};

const InlineCursor = struct {
    x: f32,
    y: f32,
    line_h: f32,
    block_lh: f32,
    avail_left: f32,
    avail_w: f32,
    has_content_on_line: bool = false,
    pending_space_w: f32 = 0.0,
    max_x: f32 = 0.0,
};

const InlineBounds = struct {
    min_x: f32 = std.math.inf(f32),
    min_y: f32 = std.math.inf(f32),
    max_x: f32 = -std.math.inf(f32),
    max_y: f32 = -std.math.inf(f32),
    has_any: bool = false,

    fn include(self: *InlineBounds, x0: f32, y0: f32, x1: f32, y1: f32) void {
        if (!self.has_any) {
            self.min_x = x0;
            self.min_y = y0;
            self.max_x = x1;
            self.max_y = y1;
            self.has_any = true;
        } else {
            self.min_x = @min(self.min_x, x0);
            self.min_y = @min(self.min_y, y0);
            self.max_x = @max(self.max_x, x1);
            self.max_y = @max(self.max_y, y1);
        }
    }

    fn mergeFrom(self: *InlineBounds, other: InlineBounds) void {
        if (other.has_any) self.include(other.min_x, other.min_y, other.max_x, other.max_y);
    }
};

pub const LayoutState = struct {
    alloc: std.mem.Allocator,
    dom: *const DomTree,
    styles: []const ComputedStyle,
    fonts: *const FontSet,
    root_font_px: f32,
    boxes: []core.LayoutBox,
    has_box: []bool,
    paint_boxes: std.ArrayListUnmanaged(PaintBox) = .empty,
    paint_runs: std.ArrayListUnmanaged(PaintTextRun) = .empty,
    emit_paint: bool = false,
    malm_calls: u64 = 0,
    boxes_laid_out: u64 = 0,
    invariant_failures: u64 = 0,
    sha256: std.crypto.hash.sha2.Sha256 = std.crypto.hash.sha2.Sha256.init(.{}),
    dom_rev_hex: [32]u8 = @splat('0'),
    active_table: TableLayoutInfo = .{},

    fn hashU32(self: *LayoutState, v: u32) void {
        var b: [4]u8 = undefined;
        std.mem.writeInt(u32, &b, v, .little);
        self.sha256.update(&b);
    }

    fn hashI32(self: *LayoutState, v: i32) void {
        var b: [4]u8 = undefined;
        std.mem.writeInt(i32, &b, v, .little);
        self.sha256.update(&b);
    }

    fn hashSlice(self: *LayoutState, s: []const u8) void {
        self.hashU32(@intCast(s.len));
        self.sha256.update(s);
    }

    pub fn finalizeDomRev(self: *LayoutState) void {
        var digest: [32]u8 = undefined;
        self.sha256.final(&digest);
        const hex = "0123456789abcdef";
        for (0..16) |i| {
            self.dom_rev_hex[i * 2] = hex[(digest[i] >> 4) & 0xF];
            self.dom_rev_hex[i * 2 + 1] = hex[digest[i] & 0xF];
        }
    }

    fn recordBox(self: *LayoutState, nid: u32, b: core.LayoutBox) void {
        if (b.w < 0 or b.h < 0 or b.x < 0 or b.y < 0) self.invariant_failures += 1;
        const already = self.has_box[nid];
        self.boxes[nid] = b;
        self.has_box[nid] = true;
        if (!already) {
            self.boxes_laid_out += 1;
            const nd = &self.dom.nodes.items[nid];
            self.hashU32(nid);
            self.hashU32(nd.parent);
            self.hashSlice(nd.tag_name);
            self.hashSlice(nd.id);
            self.hashSlice(nd.class_attr);
            self.hashSlice(nd.href);
            self.hashSlice(nd.aria_label);
            self.hashSlice(nd.form_action);
            self.hashSlice(nd.input_type);
            self.hashSlice(nd.input_name);
            if (isSecretInput(nd)) {
                self.hashSlice("<SECRET>");
            } else {
                self.hashSlice(nd.input_value);
                self.hashSlice(nd.text);
            }
            self.hashI32(b.x);
            self.hashI32(b.y);
            self.hashI32(b.w);
            self.hashI32(b.h);
        }
    }

    fn maybeEmitPaintBox(self: *LayoutState, nid: u32, b: core.LayoutBox) void {
        if (!self.emit_paint) return;
        const st = self.styles[nid];
        const has_bg = st.bg_color.a > 0;
        const has_border = st.border_top > 0 or st.border_right > 0 or st.border_bottom > 0 or st.border_left > 0;
        if (!has_bg and !has_border) return;
        self.paint_boxes.append(self.alloc, .{
            .x = fxToPx(b.x),
            .y = fxToPx(b.y),
            .w = fxToPx(b.w),
            .h = fxToPx(b.h),
            .bg = st.bg_color,
            .bt = st.border_top,
            .br = st.border_right,
            .bb = st.border_bottom,
            .bl = st.border_left,
            .bt_col = st.border_top_color,
            .br_col = st.border_right_color,
            .bb_col = st.border_bottom_color,
            .bl_col = st.border_left_color,
        }) catch {};
    }

    fn isOutOfFlow(st: ComputedStyle) bool {
        return st.float_kind != .none or st.pos_abs;
    }

    fn hasBlockChildren(self: *const LayoutState, nid: u32) bool {
        var c = self.dom.nodes.items[nid].first_child;
        while (c != NO_NODE) : (c = self.dom.nodes.items[c].next_sibling) {
            const cst = self.styles[c];
            if (cst.display == .none or isOutOfFlow(cst)) continue;
            if (cst.display != .inline_el and cst.display != .inline_block) return true;
        }
        return false;
    }

    fn establishesBfc(self: *const LayoutState, nid: u32) bool {
        const nd = &self.dom.nodes.items[nid];
        const st = self.styles[nid];
        return nd.tag == .document or nd.tag == .html or
            st.display == .flex_row or st.display == .flex_col or st.display == .flex_row_wrap or
            st.display == .grid_cols or st.display == .table or st.display == .table_cell or
            st.display == .inline_block or st.float_kind != .none or st.pos_abs;
    }

    fn shiftSubtreeY(self: *LayoutState, nid: u32, dy_fx: i32, paint_box_start: usize, paint_run_start: usize, depth: u32) void {
        if (dy_fx == 0 or depth >= MAX_LAYOUT_DEPTH) return;
        if (self.has_box[nid]) {
            const ny = @as(i64, self.boxes[nid].y) + @as(i64, dy_fx);
            self.boxes[nid].y = @intCast(std.math.clamp(ny, 0, core.MAX_COORD));
        }
        var c = self.dom.nodes.items[nid].first_child;
        while (c != NO_NODE) : (c = self.dom.nodes.items[c].next_sibling) {
            self.shiftSubtreeYOnly(c, dy_fx, depth + 1);
        }
        if (self.emit_paint) {
            const dy_px = fxToPx(dy_fx);
            for (self.paint_boxes.items[paint_box_start..]) |*pb| pb.y += dy_px;
            for (self.paint_runs.items[paint_run_start..]) |*pr| pr.baseline_y += dy_px;
        }
    }

    fn shiftSubtreeYOnly(self: *LayoutState, nid: u32, dy_fx: i32, depth: u32) void {
        if (depth >= MAX_LAYOUT_DEPTH) return;
        if (self.has_box[nid]) {
            const ny = @as(i64, self.boxes[nid].y) + @as(i64, dy_fx);
            self.boxes[nid].y = @intCast(std.math.clamp(ny, 0, core.MAX_COORD));
        }
        var c = self.dom.nodes.items[nid].first_child;
        while (c != NO_NODE) : (c = self.dom.nodes.items[c].next_sibling) {
            self.shiftSubtreeYOnly(c, dy_fx, depth + 1);
        }
    }

    fn resolvePadPx(st: ComputedStyle, parent_w_px: f32) struct { top: f32, right: f32, bottom: f32, left: f32 } {
        return .{
            .top = @max(0.0, st.pad_top),
            .right = @max(0.0, if (st.pad_right_pct > 0.0) parent_w_px * st.pad_right_pct / 100.0 else st.pad_right),
            .bottom = @max(0.0, st.pad_bottom),
            .left = @max(0.0, if (st.pad_left_pct > 0.0) parent_w_px * st.pad_left_pct / 100.0 else st.pad_left),
        };
    }

    fn resolveMarginX(st: ComputedStyle, parent_w_px: f32) struct { left: f32, right: f32 } {
        return .{
            .left = if (st.margin_left_pct != 0.0) parent_w_px * st.margin_left_pct / 100.0 else st.margin_left,
            .right = if (st.margin_right_pct != 0.0) parent_w_px * st.margin_right_pct / 100.0 else st.margin_right,
        };
    }

    // Return byte length of next UAX#14 breakable segment within a word (after '-', en-dash, or em-dash).
    fn nextWordSegment(word: []const u8) usize {
        var idx: usize = 0;
        while (idx < word.len) {
            const b = word[idx];
            if (b == '-' and idx > 0 and idx + 1 < word.len) {
                return idx + 1;
            }
            if (b == 0xE2 and idx + 2 < word.len and word[idx + 1] == 0x80 and (word[idx + 2] == 0x93 or word[idx + 2] == 0x94)) {
                if (idx > 0 and idx + 3 < word.len) return idx + 3;
                idx += 3;
                continue;
            }
            idx += 1;
        }
        return word.len;
    }

    // Measure min-content (longest unbreakable segment) and max-content (longest single line) for CSS auto table sizing.
    fn measureIntrinsicInline(self: *const LayoutState, nid: u32, min_w: *f32, max_w: *f32, depth: u32) void {
        var best_line: f32 = 0.0;
        var cur_line: f32 = 0.0;
        self.measureIntrinsicInlineInner(nid, min_w, &cur_line, &best_line, depth);
        if (cur_line > best_line) best_line = cur_line;
        if (best_line > max_w.*) max_w.* = best_line;
    }

    fn measureIntrinsicInlineInner(self: *const LayoutState, nid: u32, min_w: *f32, cur_line: *f32, best_line: *f32, depth: u32) void {
        if (depth >= MAX_LAYOUT_DEPTH) return;
        const nd = &self.dom.nodes.items[nid];
        const st = self.styles[nid];
        if (st.display == .none or isOutOfFlow(st) or nd.tag == .wbr) return;
        if (nd.tag == .br) {
            if (cur_line.* > best_line.*) best_line.* = cur_line.*;
            cur_line.* = 0.0;
            return;
        }

        if (nd.tag == .text) {
            const slot = st.fontSlot();
            const fsz = st.font_size_px;
            const ls = st.letter_spacing_px;
            if (st.white_space == .pre) {
                var lit = std.mem.splitScalar(u8, nd.text, '\n');
                while (lit.next()) |line| {
                    const lw = self.fonts.measureWidthPx(slot, line, fsz, ls);
                    if (lw > best_line.*) best_line.* = lw;
                    if (lw > min_w.*) min_w.* = lw;
                }
                cur_line.* = 0.0;
                return;
            }
            var i: usize = 0;
            const space_w = self.fonts.measureWidthPx(slot, " ", fsz, ls);
            var had_leading_ws = false;
            while (i < nd.text.len) {
                if (std.ascii.isWhitespace(nd.text[i])) {
                    while (i < nd.text.len and std.ascii.isWhitespace(nd.text[i])) : (i += 1) {}
                    had_leading_ws = true;
                    continue;
                }
                const start = i;
                while (i < nd.text.len and !std.ascii.isWhitespace(nd.text[i])) : (i += 1) {}
                const word = nd.text[start..i];
                const ww = self.fonts.measureWidthPx(slot, word, fsz, ls);
                if (st.white_space == .nowrap) {
                    if (ww > min_w.*) min_w.* = ww;
                } else {
                    var rem = word;
                    while (rem.len > 0) {
                        const seg_len = nextWordSegment(rem);
                        const sw = self.fonts.measureWidthPx(slot, rem[0..seg_len], fsz, ls);
                        if (sw > min_w.*) min_w.* = sw;
                        rem = rem[seg_len..];
                    }
                }
                if (cur_line.* > 0.0 and had_leading_ws) cur_line.* += space_w;
                cur_line.* += ww;
                had_leading_ws = false;
            }
            return;
        }

        const extra_h = st.pad_left + st.pad_right + st.border_left + st.border_right;
        var child_min: f32 = 0.0;
        var child_best: f32 = 0.0;
        var child_cur: f32 = 0.0;
        var c = nd.first_child;
        while (c != NO_NODE) : (c = self.dom.nodes.items[c].next_sibling) {
            const cst = self.styles[c];
            if (cst.display == .none or isOutOfFlow(cst)) continue;
            if (cst.display == .inline_el or cst.display == .inline_block) {
                self.measureIntrinsicInlineInner(c, &child_min, &child_cur, &child_best, depth + 1);
            } else {
                if (child_cur > child_best) child_best = child_cur;
                child_cur = 0.0;
                var bm: f32 = 0.0;
                var bx: f32 = 0.0;
                self.measureIntrinsicInline(c, &bm, &bx, depth + 1);
                if (bm > child_min) child_min = bm;
                if (bx > child_best) child_best = bx;
            }
        }
        if (child_cur > child_best) child_best = child_cur;
        if (child_min + extra_h > min_w.*) min_w.* = child_min + extra_h;
        if (st.display == .inline_el or st.display == .inline_block) {
            cur_line.* += child_best + extra_h;
        } else {
            if (cur_line.* > best_line.*) best_line.* = cur_line.*;
            cur_line.* = 0.0;
            if (child_best + extra_h > best_line.*) best_line.* = child_best + extra_h;
        }
    }

    fn collectTableRows(
        self: *const LayoutState,
        nid: u32,
        rows: *std.ArrayListUnmanaged(u32),
        depth: u32,
    ) void {
        if (depth >= 8) return;
        const st = self.styles[nid];
        if (st.display == .none) return;
        if (st.display == .table_row) {
            rows.append(self.alloc, nid) catch {};
            return;
        }
        var c = self.dom.nodes.items[nid].first_child;
        while (c != NO_NODE) : (c = self.dom.nodes.items[c].next_sibling) {
            if (self.styles[c].display != .table) {
                self.collectTableRows(c, rows, depth + 1);
            }
        }
    }

    fn computeTableColumns(self: *const LayoutState, table_nid: u32, avail_w_fx: i32) TableLayoutInfo {
        var rows: std.ArrayListUnmanaged(u32) = .empty;
        defer rows.deinit(self.alloc);
        self.collectTableRows(table_nid, &rows, 0);

        var col_min: [MAX_TABLE_COLS]f32 = @splat(0.0);
        var col_max: [MAX_TABLE_COLS]f32 = @splat(0.0);
        var col_pct: [MAX_TABLE_COLS]f32 = @splat(0.0);
        var col_px: [MAX_TABLE_COLS]f32 = @splat(-1.0);
        var span_remain: [MAX_TABLE_COLS]u16 = @splat(0);
        var col_count: usize = 0;

        for (rows.items) |rid| {
            var ci: usize = 0;
            var cell = self.dom.nodes.items[rid].first_child;
            while (cell != NO_NODE) : (cell = self.dom.nodes.items[cell].next_sibling) {
                const cnd = &self.dom.nodes.items[cell];
                const cst = self.styles[cell];
                if (cst.display == .none or cnd.tag == .text) continue;
                while (ci < MAX_TABLE_COLS and span_remain[ci] > 0) : (ci += 1) {}
                if (ci >= MAX_TABLE_COLS) break;
                const cs: usize = @min(MAX_TABLE_COLS - ci, @as(usize, @max(@as(u16, 1), cnd.colspan)));
                if (ci + cs > col_count) col_count = ci + cs;

                if (cs == 1) {
                    if (cst.width_pct > 0.0 and col_pct[ci] <= 0.0) col_pct[ci] = cst.width_pct;
                    if (cst.width_px >= 0.0 and col_px[ci] < 0.0) col_px[ci] = cst.width_px;
                    var mn: f32 = 0.0;
                    var mx: f32 = 0.0;
                    self.measureIntrinsicInline(cell, &mn, &mx, 0);
                    if (mn > col_min[ci]) col_min[ci] = mn;
                    if (mx > col_max[ci]) col_max[ci] = mx;
                }
                if (cnd.rowspan > 1) {
                    for (0..cs) |k| span_remain[ci + k] = cnd.rowspan;
                }
                ci += cs;
            }
            for (0..MAX_TABLE_COLS) |k| {
                if (span_remain[k] > 0) span_remain[k] -= 1;
            }
        }

        var info = TableLayoutInfo{ .col_count = col_count, .active = col_count > 0 };
        if (col_count == 0) return info;

        const st_table = self.styles[table_nid];
        const explicit_table_w = st_table.width_px >= 0.0 or st_table.width_pct > 0.0;
        const avail_px = fxToPx(avail_w_fx);
        var widths: [MAX_TABLE_COLS]f32 = @splat(0.0);
        var fixed_mask: [MAX_TABLE_COLS]bool = @splat(false);
        var used_fixed: f32 = 0.0;
        var flex_min_sum: f32 = 0.0;
        var flex_max_sum: f32 = 0.0;
        var flex_cnt: usize = 0;

        for (0..col_count) |ci| {
            if (col_pct[ci] > 0.0) {
                widths[ci] = avail_px * (col_pct[ci] / 100.0);
                fixed_mask[ci] = true;
                used_fixed += widths[ci];
            } else if (col_px[ci] >= 0.0) {
                widths[ci] = col_px[ci];
                fixed_mask[ci] = true;
                used_fixed += widths[ci];
            } else {
                const mn = @max(16.0, col_min[ci]);
                const mx = @max(mn, col_max[ci]);
                col_min[ci] = mn;
                col_max[ci] = mx;
                flex_min_sum += mn;
                flex_max_sum += mx;
                flex_cnt += 1;
            }
        }

        const rem_px = @max(0.0, avail_px - used_fixed);
        if (flex_cnt > 0) {
            if (rem_px >= flex_max_sum and flex_max_sum > 0.0) {
                if (explicit_table_w) {
                    const extra = rem_px - flex_max_sum;
                    for (0..col_count) |ci| {
                        if (!fixed_mask[ci]) {
                            widths[ci] = col_max[ci] + extra * (col_max[ci] / flex_max_sum);
                        }
                    }
                } else {
                    for (0..col_count) |ci| {
                        if (!fixed_mask[ci]) widths[ci] = col_max[ci];
                    }
                }
            } else if (rem_px <= flex_min_sum and flex_min_sum > 0.0) {
                // CSS Tables Level 3: auto columns never shrink below their min-content width.
                for (0..col_count) |ci| {
                    if (!fixed_mask[ci]) {
                        widths[ci] = col_min[ci];
                    }
                }
            } else {
                const span = @max(1.0, flex_max_sum - flex_min_sum);
                const frac = std.math.clamp((rem_px - flex_min_sum) / span, 0.0, 1.0);
                for (0..col_count) |ci| {
                    if (!fixed_mask[ci]) {
                        widths[ci] = col_min[ci] + frac * (col_max[ci] - col_min[ci]);
                    }
                }
            }
        }

        var sum_fx: i32 = 0;
        for (0..col_count) |ci| {
            const wfx = pxToFx(widths[ci]);
            info.col_w_fx[ci] = wfx;
            sum_fx +|= wfx;
        }
        // Absorb rounding remainder into the last column when the table fills avail_w_fx without overflowing it.
        if (explicit_table_w and col_count > 0 and avail_w_fx > 0 and sum_fx < avail_w_fx) {
            const diff = avail_w_fx - sum_fx;
            if (info.col_w_fx[col_count - 1] + diff >= 0) {
                info.col_w_fx[col_count - 1] += diff;
            }
        }
        return info;
    }

    pub fn layoutNode(self: *LayoutState, nid: u32, container: core.LayoutBox) core.LayoutBox {
        return self.layoutNodeFull(nid, container, fxToPx(container.w), false, 0).box;
    }

    fn layoutNodeFull(
        self: *LayoutState,
        nid: u32,
        container: core.LayoutBox,
        containing_w_px: f32,
        width_pre_resolved: bool,
        depth: u32,
    ) BlockMarginResult {
        if (depth >= MAX_LAYOUT_DEPTH) {
            const zero = core.LayoutBox{ .x = container.x, .y = container.y, .w = 0, .h = 0 };
            self.recordBox(nid, zero);
            return .{ .box = zero, .eff_mt = 0, .eff_mb = 0, .collapsed_through = true };
        }
        const st = self.styles[nid];
        const nd = &self.dom.nodes.items[nid];
        if (st.display == .none) {
            const zero = core.LayoutBox{ .x = container.x, .y = container.y, .w = 0, .h = 0 };
            self.recordBox(nid, zero);
            return .{ .box = zero, .eff_mt = 0, .eff_mb = 0, .collapsed_through = true };
        }

        // CSS 2.1 §8.4: percentage padding always resolves against the containing block's width.
        const pad_px = resolvePadPx(st, containing_w_px);
        // Under border-collapse: collapse, shared adjacent cell borders count once per row/col instead of twice.
        const eff_bt = if (st.display == .table_cell and st.border_collapse and st.border_bottom > 0.0) 0.0 else st.border_top;
        const eff_bl = if (st.display == .table_cell and st.border_collapse and st.border_right > 0.0) 0.0 else st.border_left;
        const border_h_px = eff_bl + st.border_right;
        const border_v_px = eff_bt + st.border_bottom;
        const pad_h_px = pad_px.left + pad_px.right;
        const pad_v_px = pad_px.top + pad_px.bottom;

        var target_w_fx = container.w;
        if (!width_pre_resolved) {
            if (st.width_px >= 0.0) {
                const outer = if (st.border_box) st.width_px else st.width_px + pad_h_px + border_h_px;
                target_w_fx = pxToFx(outer);
            } else if (st.width_pct > 0.0) {
                const raw = containing_w_px * (st.width_pct / 100.0);
                const outer = if (st.border_box) raw else raw + pad_h_px + border_h_px;
                target_w_fx = pxToFx(outer);
            }
        }
        const min_w_fx = pxToFx(st.min_width_px);
        var max_w_fx = core.MAX_DIM;
        if (!width_pre_resolved) {
            if (st.max_width_px >= 0.0) {
                const outer = if (st.border_box) st.max_width_px else st.max_width_px + pad_h_px + border_h_px;
                max_w_fx = pxToFx(outer);
            } else if (st.max_width_pct > 0.0) {
                max_w_fx = pxToFx(containing_w_px * (st.max_width_pct / 100.0));
            }
        }
        self.malm_calls += 1;
        var resolved_w = core.clamp_size(target_w_fx, min_w_fx, max_w_fx);

        var box_x = container.x;
        if (!width_pre_resolved and st.margin_auto_x and container.w > resolved_w) {
            box_x = @min(core.MAX_COORD, container.x + @divTrunc(container.w - resolved_w, 2));
        }

        const total_inset = core.Insets{
            .top = insetToFx(pad_px.top + eff_bt),
            .right = insetToFx(pad_px.right + st.border_right),
            .bottom = insetToFx(pad_px.bottom + st.border_bottom),
            .left = insetToFx(pad_px.left + eff_bl),
        };
        const outer_probe = core.LayoutBox{ .x = box_x, .y = container.y, .w = resolved_w, .h = core.MAX_DIM };
        self.malm_calls += 1;
        const content = core.resolve_content_box(outer_probe, total_inset);

        const paint_box_idx = self.paint_boxes.items.len;
        if (self.emit_paint) {
            // Reserve background paint slot before children so backgrounds paint behind descendant text.
            self.maybeEmitPaintBox(nid, .{ .x = box_x, .y = container.y, .w = resolved_w, .h = 0 });
        }

        var used_h_fx: i32 = 0;
        var eff_mt = st.margin_top;
        var eff_mb = st.margin_bottom;
        var collapsed_through = false;

        if (nd.tag == .hr) {
            used_h_fx = 0;
        } else if (nd.tag == .svg) {
            if (nd.viewbox_w > 0.0 and nd.viewbox_h > 0.0 and (st.width_pct > 0.0 or nd.attr_h <= 0.0)) {
                const avail_px = @max(1.0, fxToPx(content.w));
                const drawn_w = if (st.width_pct > 0.0) avail_px else if (nd.attr_w > 0.0) @min(avail_px, nd.attr_w) else avail_px;
                used_h_fx = pxToFx(drawn_w * (nd.viewbox_h / nd.viewbox_w));
            } else if (nd.attr_h > 0.0) {
                used_h_fx = pxToFx(nd.attr_h);
            } else {
                used_h_fx = pxToFx(150.0);
            }
        } else if (st.display == .table) {
            const prev_table = self.active_table;
            self.active_table = self.computeTableColumns(nid, content.w);
            var sum_cols_fx: i32 = 0;
            for (0..self.active_table.col_count) |ci| sum_cols_fx +|= self.active_table.col_w_fx[ci];
            const table_inner_w = if (sum_cols_fx > content.w)
                sum_cols_fx
            else if (st.width_px < 0.0 and st.width_pct <= 0.0 and sum_cols_fx > 0)
                sum_cols_fx
            else
                content.w;
            if (table_inner_w != content.w) {
                resolved_w = @min(core.MAX_DIM, table_inner_w +| total_inset.left +| total_inset.right);
            }
            const br = self.layoutBlockChildren(nid, .{ .x = content.x, .y = content.y, .w = table_inner_w, .h = content.h }, true, depth);
            used_h_fx = br.used_h_fx;
            self.active_table = prev_table;
        } else if (st.display == .table_row) {
            used_h_fx = self.layoutTableRow(nid, content, depth);
        } else if (st.display == .flex_row or st.display == .flex_row_wrap) {
            used_h_fx = self.layoutRowAsFlex(nid, content, insetToFx(st.gap_px), st.display == .flex_row_wrap, depth);
        } else if (st.display == .flex_col) {
            used_h_fx = self.layoutFlexColChildren(nid, content, insetToFx(st.gap_px), depth);
        } else if (st.display == .grid_cols and st.grid_cols > 1) {
            used_h_fx = self.layoutGridChildren(nid, content, st.grid_cols, insetToFx(st.gap_px), depth);
        } else if (self.hasBlockChildren(nid)) {
            const is_bfc = self.establishesBfc(nid);
            const has_top_sep = is_bfc or pad_px.top > 0.0 or st.border_top > 0.0;
            const has_bot_sep = is_bfc or pad_px.bottom > 0.0 or st.border_bottom > 0.0;
            const br = self.layoutBlockChildren(nid, content, has_top_sep, depth);
            used_h_fx = br.used_h_fx;
            if (!has_top_sep and br.has_flow_child) {
                eff_mt = collapseMarginsPx(eff_mt, br.first_child_mt);
            }
            if (!has_bot_sep and br.has_flow_child) {
                eff_mb = collapseMarginsPx(eff_mb, br.last_child_mb);
            } else if (br.has_flow_child and has_bot_sep and !is_bfc) {
                // Non-BFC block with bottom padding/border still encloses its last child's bottom margin.
                used_h_fx = @min(core.MAX_COORD, used_h_fx +| pxToFx(@max(0.0, br.last_child_mb)));
            } else if (br.has_flow_child and is_bfc) {
                // BFC containers (body, html, flex, table) enclose their last flow child's bottom margin.
                if (br.last_child_mb > 0.0) {
                    used_h_fx = @min(core.MAX_COORD, used_h_fx +| pxToFx(br.last_child_mb));
                }
            }
            if (!br.has_flow_child and used_h_fx == 0 and pad_v_px == 0.0 and border_v_px == 0.0 and st.height_px < 0.0 and st.min_height_px <= 0.0) {
                collapsed_through = !is_bfc;
            }
        } else {
            used_h_fx = self.layoutInlineFormattingContext(nid, content, depth);
            if (used_h_fx == 0 and pad_v_px == 0.0 and border_v_px == 0.0 and st.height_px < 0.0 and st.min_height_px <= 0.0 and !self.establishesBfc(nid)) {
                collapsed_through = true;
            }
        }

        const total_h_raw: i32 = @min(536870912, used_h_fx +| total_inset.top +| total_inset.bottom);
        const min_h_fx = pxToFx(st.min_height_px);
        const explicit_h_fx: i32 = if (st.height_px >= 0.0)
            pxToFx(if (st.border_box) st.height_px else st.height_px + pad_v_px + border_v_px)
        else
            total_h_raw;

        self.malm_calls += 1;
        const final_h = core.clamp_size(explicit_h_fx, min_h_fx, core.MAX_DIM);

        const final_box = core.LayoutBox{
            .x = box_x,
            .y = container.y,
            .w = resolved_w,
            .h = final_h,
        };
        if (self.emit_paint and paint_box_idx < self.paint_boxes.items.len) {
            self.paint_boxes.items[paint_box_idx].w = fxToPx(resolved_w);
            self.paint_boxes.items[paint_box_idx].h = fxToPx(final_h);
        }
        self.recordBox(nid, final_box);
        return .{
            .box = final_box,
            .eff_mt = eff_mt,
            .eff_mb = eff_mb,
            .collapsed_through = collapsed_through,
        };
    }

    fn flushInlineNewline(cur: *InlineCursor, default_lh: f32) void {
        const adv = @max(cur.block_lh, if (cur.line_h > 0.0) cur.line_h else default_lh);
        cur.y += adv;
        cur.x = cur.avail_left;
        cur.line_h = 0.0;
        cur.has_content_on_line = false;
        cur.pending_space_w = 0.0;
    }

    fn layoutInlineNode(
        self: *LayoutState,
        nid: u32,
        cur: *InlineCursor,
        parent_content: core.LayoutBox,
        out_bounds: ?*InlineBounds,
        depth: u32,
    ) void {
        if (depth >= MAX_LAYOUT_DEPTH) return;
        const nd = &self.dom.nodes.items[nid];
        const st = self.styles[nid];
        if (st.display == .none) return;

        // Floated sidenotes / absolute elements do not inflate their host paragraph's inline height.
        if (isOutOfFlow(st)) {
            const p_w_px = fxToPx(parent_content.w);
            const float_w_px = if (st.width_pct > 0.0)
                p_w_px * (st.width_pct / 100.0)
            else if (st.width_px >= 0.0)
                st.width_px
            else
                p_w_px * 0.4;
            const mr_px = if (st.margin_right_pct != 0.0) p_w_px * (st.margin_right_pct / 100.0) else st.margin_right;
            const fx_x = @max(0.0, fxToPx(parent_content.x) + p_w_px - float_w_px - mr_px);
            const fbox = core.LayoutBox{
                .x = pxToFx(fx_x),
                .y = pxToFx(cur.y),
                .w = pxToFx(float_w_px),
                .h = core.MAX_DIM,
            };
            _ = self.layoutNodeFull(nid, fbox, p_w_px, true, depth + 1);
            return;
        }

        const lh = st.resolvedLineHeightPx(self.fonts, self.root_font_px);

        if (nd.tag == .br) {
            flushInlineNewline(cur, lh);
            return;
        }
        if (nd.tag == .wbr) {
            self.recordBox(nid, .{ .x = 0, .y = 0, .w = 0, .h = 0 });
            return;
        }

        if (nd.tag == .text) {
            const slot = st.fontSlot();
            const fsz = st.font_size_px;
            const ls = st.letter_spacing_px;
            const asc_px = if (self.fonts.get(slot)) |f| f.ascenderPx(fsz) else fsz * 0.8;
            const font_h = self.fonts.normalLineHeightPx(slot, fsz);
            const half_lead = @max(0.0, (lh - font_h) * 0.5);

            if (st.white_space == .pre) {
                var text = nd.text;
                if (text.len > 0 and text[0] == '\n') text = text[1..];
                var lit = std.mem.splitScalar(u8, text, '\n');
                var first = true;
                var tb = InlineBounds{};
                while (lit.next()) |line| {
                    if (!first) flushInlineNewline(cur, lh);
                    first = false;
                    const lw = self.fonts.measureWidthPx(slot, line, fsz, ls);
                    if (self.emit_paint and line.len > 0) {
                        self.paint_runs.append(self.alloc, .{
                            .x = cur.x,
                            .baseline_y = cur.y + half_lead + asc_px,
                            .font_slot = slot,
                            .font_size_px = fsz,
                            .letter_spacing_px = ls,
                            .color = st.color,
                            .text = line,
                        }) catch {};
                    }
                    tb.include(cur.x, cur.y + half_lead, cur.x + lw, cur.y + half_lead + font_h);
                    cur.x += lw;
                    if (cur.x > cur.max_x) cur.max_x = cur.x;
                    cur.line_h = @max(cur.line_h, @max(cur.block_lh, lh));
                    cur.has_content_on_line = true;
                }
                if (out_bounds) |ob| ob.mergeFrom(tb);
                return;
            }

            const space_w = self.fonts.measureWidthPx(slot, " ", fsz, ls);
            var tb = InlineBounds{};
            var i: usize = 0;
            while (i < nd.text.len) {
                if (std.ascii.isWhitespace(nd.text[i])) {
                    while (i < nd.text.len and std.ascii.isWhitespace(nd.text[i])) : (i += 1) {}
                    if (cur.has_content_on_line) cur.pending_space_w = space_w;
                    continue;
                }
                const wstart = i;
                while (i < nd.text.len and !std.ascii.isWhitespace(nd.text[i])) : (i += 1) {}
                var rem = nd.text[wstart..i];
                var first_seg = true;
                while (rem.len > 0) {
                    const whole_w = self.fonts.measureWidthPx(slot, rem, fsz, ls);
                    const seg_len = if (st.white_space != .nowrap and (cur.x - cur.avail_left) + (if (first_seg) cur.pending_space_w else 0.0) + whole_w > cur.avail_w + 0.25)
                        nextWordSegment(rem)
                    else
                        rem.len;
                    const seg = rem[0..seg_len];
                    const ww = if (seg_len == rem.len) whole_w else self.fonts.measureWidthPx(slot, seg, fsz, ls);
                    rem = rem[seg_len..];

                    if (st.white_space != .nowrap and cur.has_content_on_line and
                        (cur.x - cur.avail_left) + (if (first_seg) cur.pending_space_w else 0.0) + ww > cur.avail_w + 0.25)
                    {
                        flushInlineNewline(cur, lh);
                    } else if (first_seg and cur.pending_space_w > 0.0) {
                        cur.x += cur.pending_space_w;
                        cur.pending_space_w = 0.0;
                    }
                    first_seg = false;

                    const eff_line_h = @max(cur.block_lh, lh);
                    const eff_half_lead = @max(0.0, (eff_line_h - font_h) * 0.5);
                    if (self.emit_paint) {
                        self.paint_runs.append(self.alloc, .{
                            .x = cur.x,
                            .baseline_y = cur.y + eff_half_lead + asc_px,
                            .font_slot = slot,
                            .font_size_px = fsz,
                            .letter_spacing_px = ls,
                            .color = st.color,
                            .text = seg,
                        }) catch {};
                    }
                    tb.include(cur.x, cur.y + eff_half_lead, cur.x + ww, cur.y + eff_half_lead + font_h);
                    cur.x += ww;
                    if (cur.x > cur.max_x) cur.max_x = cur.x;
                    cur.line_h = @max(cur.line_h, eff_line_h);
                    cur.has_content_on_line = true;
                }
            }
            if (out_bounds) |ob| ob.mergeFrom(tb);
            if (tb.has_any) {
                self.recordBox(nid, .{
                    .x = pxToFx(tb.min_x),
                    .y = pxToFx(tb.min_y),
                    .w = pxToFx(@max(0.0, tb.max_x - tb.min_x)),
                    .h = pxToFx(@max(0.0, tb.max_y - tb.min_y)),
                });
            }
            return;
        }

        if (st.display == .inline_block) {
            var mn: f32 = 0.0;
            var mx: f32 = 0.0;
            self.measureIntrinsicInline(nid, &mn, &mx, depth + 1);
            const ib_w = if (st.width_px >= 0.0) st.width_px else @min(cur.avail_w, @max(mn, mx));
            const outer_w = ib_w + st.margin_left + st.margin_right;
            if (cur.has_content_on_line and (cur.x - cur.avail_left) + cur.pending_space_w + outer_w > cur.avail_w + 0.25) {
                flushInlineNewline(cur, lh);
            } else if (cur.pending_space_w > 0.0) {
                cur.x += cur.pending_space_w;
                cur.pending_space_w = 0.0;
            }
            const ib_x = cur.x + st.margin_left;
            const ib_container = core.LayoutBox{
                .x = pxToFx(ib_x),
                .y = pxToFx(cur.y + st.margin_top),
                .w = pxToFx(ib_w),
                .h = core.MAX_DIM,
            };
            const laid = self.layoutNodeFull(nid, ib_container, fxToPx(parent_content.w), true, depth + 1).box;
            const laid_w_px = fxToPx(laid.w);
            const laid_h_px = fxToPx(laid.h) + st.margin_top + st.margin_bottom;
            if (out_bounds) |ob| ob.include(ib_x, fxToPx(laid.y), ib_x + laid_w_px, fxToPx(laid.y) + fxToPx(laid.h));
            cur.x = ib_x + laid_w_px + st.margin_right;
            if (cur.x > cur.max_x) cur.max_x = cur.x;
            if (laid_h_px > cur.line_h) cur.line_h = laid_h_px;
            cur.line_h = @max(cur.line_h, cur.block_lh);
            cur.has_content_on_line = true;
            return;
        }

        // Regular inline element (`<a>`, `<code>`, `<span>`, `<strong>`, `<em>`).
        const pad_l = st.pad_left + st.border_left;
        const pad_r = st.pad_right + st.border_right;
        const pad_t = st.pad_top + st.border_top;
        const pad_b = st.pad_bottom + st.border_bottom;

        // If the first word of a padded inline element would overflow the line, wrap before applying left padding.
        if (cur.has_content_on_line and st.white_space != .nowrap and (pad_l > 0.0 or st.margin_left > 0.0)) {
            var mn_w: f32 = 0.0;
            var mx_w: f32 = 0.0;
            self.measureIntrinsicInline(nid, &mn_w, &mx_w, depth + 1);
            if ((cur.x - cur.avail_left) + cur.pending_space_w + st.margin_left + mn_w > cur.avail_w + 0.25) {
                flushInlineNewline(cur, lh);
            }
        }
        if (cur.pending_space_w > 0.0 and nd.first_child != NO_NODE) {
            cur.x += cur.pending_space_w;
            cur.pending_space_w = 0.0;
        }
        cur.x += st.margin_left + pad_l;
        const fallback_x = cur.x - pad_l;
        const fallback_y = cur.y;

        const paint_idx = self.paint_boxes.items.len;
        if (self.emit_paint and (st.bg_color.a > 0 or st.border_top > 0 or st.border_bottom > 0)) {
            self.maybeEmitPaintBox(nid, .{ .x = pxToFx(fallback_x), .y = pxToFx(fallback_y), .w = 0, .h = pxToFx(lh) });
        }

        var my_bounds = InlineBounds{};
        var c = nd.first_child;
        while (c != NO_NODE) : (c = self.dom.nodes.items[c].next_sibling) {
            self.layoutInlineNode(c, cur, parent_content, &my_bounds, depth + 1);
        }

        cur.x += pad_r;
        const box_x = if (my_bounds.has_any) my_bounds.min_x - pad_l else fallback_x;
        const box_y = if (my_bounds.has_any) my_bounds.min_y - pad_t else fallback_y;
        const box_w = if (my_bounds.has_any) @max(0.0, (my_bounds.max_x + pad_r) - box_x) else pad_l + pad_r;
        const box_h = if (my_bounds.has_any) @max(0.0, (my_bounds.max_y + pad_b) - box_y) else self.fonts.normalLineHeightPx(st.fontSlot(), st.font_size_px) + pad_t + pad_b;
        if (self.emit_paint and paint_idx < self.paint_boxes.items.len) {
            self.paint_boxes.items[paint_idx].x = box_x;
            self.paint_boxes.items[paint_idx].y = box_y;
            self.paint_boxes.items[paint_idx].w = box_w;
            self.paint_boxes.items[paint_idx].h = box_h;
        }
        cur.x += st.margin_right;
        if (cur.x > cur.max_x) cur.max_x = cur.x;
        if (out_bounds) |ob| {
            if (my_bounds.has_any) ob.include(box_x, box_y, box_x + box_w, box_y + box_h);
        }

        self.recordBox(nid, .{
            .x = pxToFx(box_x),
            .y = pxToFx(box_y),
            .w = pxToFx(box_w),
            .h = pxToFx(box_h),
        });
    }

    fn layoutInlineFormattingContext(self: *LayoutState, nid: u32, content: core.LayoutBox, depth: u32) i32 {
        const nd = &self.dom.nodes.items[nid];
        if (nd.first_child == NO_NODE) return 0;

        const block_lh = self.styles[nid].resolvedLineHeightPx(self.fonts, self.root_font_px);
        var cur = InlineCursor{
            .x = fxToPx(content.x),
            .y = fxToPx(content.y),
            .line_h = 0.0,
            .block_lh = block_lh,
            .avail_left = fxToPx(content.x),
            .avail_w = @max(1.0, fxToPx(content.w)),
            .max_x = fxToPx(content.x),
        };

        var c = nd.first_child;
        while (c != NO_NODE) : (c = self.dom.nodes.items[c].next_sibling) {
            self.layoutInlineNode(c, &cur, content, null, depth + 1);
        }

        if (!cur.has_content_on_line and cur.y == fxToPx(content.y)) {
            return 0;
        }
        const total_h_px = (cur.y - fxToPx(content.y)) + cur.line_h;
        return pxToFx(total_h_px);
    }

    fn layoutTableRow(self: *LayoutState, nid: u32, content: core.LayoutBox, depth: u32) i32 {
        if (!self.active_table.active or self.active_table.col_count == 0) {
            return self.layoutRowAsFlex(nid, content, 0, false, depth);
        }

        var cur = core.FlexRowCursor{
            .line_x = content.x,
            .line_y = content.y,
            .line_h = 0,
            .max_right = content.x,
            .items_on_line = 0,
        };

        var cell_nids: [MAX_TABLE_COLS]u32 = undefined;
        var cell_paint_idx: [MAX_TABLE_COLS]usize = undefined;
        var cell_rowspans: [MAX_TABLE_COLS]u16 = undefined;
        var cell_count: usize = 0;
        var max_row_h: i32 = 0;
        var col_idx: usize = 0;

        var c = self.dom.nodes.items[nid].first_child;
        while (c != NO_NODE) : (c = self.dom.nodes.items[c].next_sibling) {
            const cnd = &self.dom.nodes.items[c];
            const cst = self.styles[c];
            if (cst.display == .none or cnd.tag == .text) continue;

            // Advance past columns occupied by active rowspans from earlier rows.
            while (col_idx < self.active_table.col_count and self.active_table.row_span_remain[col_idx] > 0) : (col_idx += 1) {
                cur.line_x = @min(core.MAX_COORD, cur.line_x +| self.active_table.col_w_fx[col_idx]);
                if (cur.line_x > cur.max_right) cur.max_right = cur.line_x;
            }

            const span = @max(@as(usize, 1), @as(usize, cnd.colspan));
            var cell_w_fx: i32 = 0;
            for (0..span) |k| {
                if (col_idx + k < self.active_table.col_count) {
                    cell_w_fx +|= self.active_table.col_w_fx[col_idx + k];
                    if (cnd.rowspan > 1) {
                        self.active_table.row_span_remain[col_idx + k] = cnd.rowspan;
                    }
                }
            }
            col_idx += span;

            const probe_spec = core.ChildSpec{
                .display = .flex_row,
                .explicit_w = cell_w_fx,
                .explicit_h = -1,
                .min_w = 0,
                .max_w = core.MAX_DIM,
                .min_h = 0,
                .max_h = core.MAX_DIM,
                .flex_grow = 0,
                .intrinsic_w = cell_w_fx,
                .intrinsic_h = 0,
            };
            self.malm_calls += 1;
            const probe = core.layout_flex_row_step(content, cur, probe_spec, 0, 0, false);

            const pb_before = self.paint_boxes.items.len;
            const laid = self.layoutNodeFull(c, probe.box, fxToPx(content.w), true, depth + 1).box;
            const contrib_h = if (cnd.rowspan > 1) @divTrunc(laid.h, @as(i32, cnd.rowspan)) else laid.h;
            if (contrib_h > max_row_h) max_row_h = contrib_h;

            if (cell_count < MAX_TABLE_COLS) {
                cell_nids[cell_count] = c;
                cell_paint_idx[cell_count] = pb_before;
                cell_rowspans[cell_count] = cnd.rowspan;
                cell_count += 1;
            }

            var final_spec = probe_spec;
            final_spec.explicit_h = contrib_h;
            self.malm_calls += 1;
            const committed = core.layout_flex_row_step(content, cur, final_spec, 0, 0, false);
            cur = committed.cursor;
        }

        // Decrement active rowspans now that this row is placed.
        for (0..self.active_table.col_count) |k| {
            if (self.active_table.row_span_remain[k] > 0) self.active_table.row_span_remain[k] -= 1;
        }

        // Equalize single-row cell heights across the row to match CSS table row box semantics.
        for (0..cell_count) |k| {
            if (cell_rowspans[k] > 1) continue;
            const cnid = cell_nids[k];
            self.boxes[cnid].h = max_row_h;
            if (self.emit_paint and cell_paint_idx[k] < self.paint_boxes.items.len) {
                self.paint_boxes.items[cell_paint_idx[k]].h = fxToPx(max_row_h);
            }
        }
        return max_row_h;
    }

    fn layoutGridChildren(self: *LayoutState, nid: u32, content: core.LayoutBox, cols: u32, gap_fx: i32, depth: u32) i32 {
        const safe_cols: i32 = @intCast(@max(@as(u32, 1), @min(@as(u32, 64), cols)));
        const total_gaps: i32 = @min(core.MAX_DIM, gap_fx * (safe_cols - 1));
        const track_w: i32 = if (content.w > total_gaps) @divTrunc(content.w - total_gaps, safe_cols) else 0;

        var cur = core.FlexRowCursor{
            .line_x = content.x,
            .line_y = content.y,
            .line_h = 0,
            .max_right = content.x,
            .items_on_line = 0,
        };

        var col_idx: i32 = 0;
        var c = self.dom.nodes.items[nid].first_child;
        while (c != NO_NODE) : (c = self.dom.nodes.items[c].next_sibling) {
            const cst = self.styles[c];
            if (cst.display == .none or self.dom.nodes.items[c].tag == .text or isOutOfFlow(cst)) continue;

            if (col_idx >= safe_cols) {
                cur.line_x = content.x;
                cur.line_y = @min(core.MAX_COORD, cur.line_y +| cur.line_h +| gap_fx);
                cur.line_h = 0;
                cur.items_on_line = 0;
                col_idx = 0;
            }

            const probe_spec = core.ChildSpec{
                .display = .flex_row,
                .explicit_w = track_w,
                .explicit_h = -1,
                .min_w = 0,
                .max_w = core.MAX_DIM,
                .min_h = 0,
                .max_h = core.MAX_DIM,
                .flex_grow = 0,
                .intrinsic_w = track_w,
                .intrinsic_h = 0,
                .margin = .{
                    .top = insetToFx(cst.margin_top),
                    .right = insetToFx(cst.margin_right),
                    .bottom = insetToFx(cst.margin_bottom),
                    .left = insetToFx(cst.margin_left),
                },
            };
            self.malm_calls += 1;
            const probe = core.layout_flex_row_step(content, cur, probe_spec, 0, gap_fx, false);
            const child_box = self.layoutNodeFull(c, probe.box, fxToPx(content.w), true, depth + 1).box;

            var final_spec = probe_spec;
            final_spec.explicit_h = child_box.h;
            self.malm_calls += 1;
            const committed = core.layout_flex_row_step(content, cur, final_spec, 0, gap_fx, false);
            cur = committed.cursor;
            col_idx += 1;
        }
        return @min(core.MAX_COORD, (cur.line_y - content.y) +| cur.line_h);
    }

    fn layoutFlexColChildren(self: *LayoutState, nid: u32, content: core.LayoutBox, gap_fx: i32, depth: u32) i32 {
        var cursor_y = content.y;
        var has_prev = false;
        var c = self.dom.nodes.items[nid].first_child;
        while (c != NO_NODE) : (c = self.dom.nodes.items[c].next_sibling) {
            const cnd = &self.dom.nodes.items[c];
            const cst = self.styles[c];
            if (cst.display == .none or isOutOfFlow(cst)) continue;
            if (cnd.tag == .text) continue;

            const probe_spec = core.ChildSpec{
                .display = .flex_col,
                .explicit_w = if (cst.width_px >= 0.0) pxToFx(cst.width_px) else -1,
                .explicit_h = -1,
                .min_w = pxToFx(cst.min_width_px),
                .max_w = if (cst.max_width_px >= 0.0) pxToFx(cst.max_width_px) else core.MAX_DIM,
                .min_h = 0,
                .max_h = core.MAX_DIM,
                .flex_grow = @min(core.MAX_GROW, cst.flex_grow),
                .intrinsic_w = content.w,
                .intrinsic_h = 0,
                .margin = .{
                    .top = insetToFx(cst.margin_top),
                    .right = insetToFx(cst.margin_right),
                    .bottom = insetToFx(cst.margin_bottom),
                    .left = insetToFx(cst.margin_left),
                },
            };
            self.malm_calls += 1;
            const probe = core.layout_flex_col_step(content, cursor_y, probe_spec, 0, gap_fx, has_prev);
            const laid = self.layoutNodeFull(c, probe.box, fxToPx(content.w), false, depth + 1).box;

            var final_spec = probe_spec;
            final_spec.explicit_h = laid.h;
            self.malm_calls += 1;
            const committed = core.layout_flex_col_step(content, cursor_y, final_spec, 0, gap_fx, has_prev);
            cursor_y = committed.next_y;
            has_prev = true;
        }
        return @min(core.MAX_COORD, cursor_y - content.y);
    }

    fn layoutRowAsFlex(self: *LayoutState, nid: u32, content: core.LayoutBox, gap_fx: i32, allow_wrap: bool, depth: u32) i32 {
        var vis_count: u32 = 0;
        var total_grow: i32 = 0;
        var total_fixed: i32 = 0;
        var c = self.dom.nodes.items[nid].first_child;
        while (c != NO_NODE) : (c = self.dom.nodes.items[c].next_sibling) {
            const cst = self.styles[c];
            if (cst.display == .none or self.dom.nodes.items[c].tag == .text or isOutOfFlow(cst)) continue;
            vis_count += 1;
            if (cst.width_pct > 0.0) {
                total_fixed = @min(core.MAX_DIM, total_fixed +| pxToFx(fxToPx(content.w) * (cst.width_pct / 100.0)));
            } else if (cst.width_px >= 0.0) {
                total_fixed = @min(core.MAX_DIM, total_fixed +| pxToFx(cst.width_px));
            } else if (cst.flex_grow > 0) {
                total_grow = @min(core.MAX_TOTAL_GROW, total_grow + @min(core.MAX_GROW, cst.flex_grow));
            } else {
                var mn: f32 = 0.0;
                var mx: f32 = 0.0;
                self.measureIntrinsicInline(c, &mn, &mx, depth + 1);
                total_fixed = @min(core.MAX_DIM, total_fixed +| pxToFx(@min(fxToPx(content.w), @max(mn, mx))));
            }
        }
        if (vis_count == 0) return 0;

        const total_gaps: i32 = if (vis_count > 1) @min(core.MAX_DIM, gap_fx * @as(i32, @intCast(vis_count - 1))) else 0;
        const raw_free: i32 = if (content.w > total_fixed +| total_gaps) content.w - (total_fixed +| total_gaps) else 0;
        const free_space: i32 = @min(core.MAX_FLEX_FREE, raw_free);

        var cur = core.FlexRowCursor{
            .line_x = content.x,
            .line_y = content.y,
            .line_h = 0,
            .max_right = content.x,
            .items_on_line = 0,
        };

        c = self.dom.nodes.items[nid].first_child;
        while (c != NO_NODE) : (c = self.dom.nodes.items[c].next_sibling) {
            const cst = self.styles[c];
            if (cst.display == .none or self.dom.nodes.items[c].tag == .text or isOutOfFlow(cst)) continue;

            var item_w: i32 = 0;
            var extra_w: i32 = 0;
            if (cst.width_pct > 0.0) {
                item_w = pxToFx(fxToPx(content.w) * (cst.width_pct / 100.0));
            } else if (cst.width_px >= 0.0) {
                item_w = pxToFx(cst.width_px);
            } else if (cst.flex_grow > 0) {
                self.malm_calls += 1;
                extra_w = core.flex_grow_share(free_space, @min(core.MAX_GROW, cst.flex_grow), @max(1, total_grow));
            } else {
                var mn: f32 = 0.0;
                var mx: f32 = 0.0;
                self.measureIntrinsicInline(c, &mn, &mx, depth + 1);
                item_w = pxToFx(@min(fxToPx(content.w), @max(mn, mx)));
            }

            const probe_spec = core.ChildSpec{
                .display = .flex_row,
                .explicit_w = item_w,
                .explicit_h = -1,
                .min_w = pxToFx(cst.min_width_px),
                .max_w = if (cst.max_width_px >= 0.0) pxToFx(cst.max_width_px) else core.MAX_DIM,
                .min_h = 0,
                .max_h = core.MAX_DIM,
                .flex_grow = @min(core.MAX_GROW, cst.flex_grow),
                .intrinsic_w = item_w,
                .intrinsic_h = 0,
                .margin = .{
                    .top = insetToFx(cst.margin_top),
                    .right = insetToFx(cst.margin_right),
                    .bottom = insetToFx(cst.margin_bottom),
                    .left = insetToFx(cst.margin_left),
                },
            };
            self.malm_calls += 1;
            const probe = core.layout_flex_row_step(content, cur, probe_spec, extra_w, gap_fx, allow_wrap);
            const child_box = self.layoutNodeFull(c, probe.box, fxToPx(content.w), true, depth + 1).box;

            var final_spec = probe_spec;
            final_spec.explicit_h = child_box.h;
            self.malm_calls += 1;
            const committed = core.layout_flex_row_step(content, cur, final_spec, extra_w, gap_fx, allow_wrap);
            cur = committed.cursor;
        }
        return @min(core.MAX_COORD, (cur.line_y - content.y) +| cur.line_h);
    }

    const BlockChildrenResult = struct {
        used_h_fx: i32,
        first_child_mt: f32,
        last_child_mb: f32,
        has_flow_child: bool,
    };

    fn layoutBlockChildren(
        self: *LayoutState,
        nid: u32,
        content: core.LayoutBox,
        parent_has_top_sep: bool,
        depth: u32,
    ) BlockChildrenResult {
        var cursor_y = content.y;
        var prev_mb: f32 = 0.0;
        var has_flow = false;
        var first_mt: f32 = 0.0;
        const parent_w_px = fxToPx(content.w);

        var c = self.dom.nodes.items[nid].first_child;
        while (c != NO_NODE) {
            const cnd = &self.dom.nodes.items[c];
            const cst = self.styles[c];
            if (cst.display == .none) {
                c = cnd.next_sibling;
                continue;
            }

            if (isOutOfFlow(cst)) {
                const float_w_px = if (cst.width_pct > 0.0)
                    parent_w_px * (cst.width_pct / 100.0)
                else if (cst.width_px >= 0.0)
                    cst.width_px
                else
                    parent_w_px * 0.4;
                const mr_px = if (cst.margin_right_pct != 0.0) parent_w_px * (cst.margin_right_pct / 100.0) else cst.margin_right;
                const fx_x = @max(0.0, fxToPx(content.x) + parent_w_px - float_w_px - mr_px);
                _ = self.layoutNodeFull(c, .{
                    .x = pxToFx(fx_x),
                    .y = cursor_y,
                    .w = pxToFx(float_w_px),
                    .h = core.MAX_DIM,
                }, parent_w_px, true, depth + 1);
                c = cnd.next_sibling;
                continue;
            }

            // CSS 2.1 §9.2.1.1: group consecutive inline/text children into one anonymous block IFC box.
            if (cnd.tag == .text or cst.display == .inline_el or cst.display == .inline_block) {
                var has_non_ws = false;
                var probe_c = c;
                while (probe_c != NO_NODE) : (probe_c = self.dom.nodes.items[probe_c].next_sibling) {
                    const pnd = &self.dom.nodes.items[probe_c];
                    const pst = self.styles[probe_c];
                    if (pst.display == .none or isOutOfFlow(pst)) continue;
                    if (pnd.tag != .text and pst.display != .inline_el and pst.display != .inline_block) break;
                    if (pnd.tag != .text) {
                        has_non_ws = true;
                    } else {
                        for (pnd.text) |ch| {
                            if (!std.ascii.isWhitespace(ch)) {
                                has_non_ws = true;
                                break;
                            }
                        }
                    }
                }
                if (!has_non_ws) {
                    c = probe_c;
                    continue;
                }
                if (has_flow and prev_mb > 0.0) {
                    cursor_y = @min(core.MAX_COORD, cursor_y +| pxToFx(prev_mb));
                    prev_mb = 0.0;
                }
                var icur = InlineCursor{
                    .x = fxToPx(content.x),
                    .y = fxToPx(cursor_y),
                    .line_h = 0.0,
                    .block_lh = self.styles[nid].resolvedLineHeightPx(self.fonts, self.root_font_px),
                    .avail_left = fxToPx(content.x),
                    .avail_w = @max(1.0, parent_w_px),
                    .max_x = fxToPx(content.x),
                };
                var run_c = c;
                while (run_c != probe_c and run_c != NO_NODE) : (run_c = self.dom.nodes.items[run_c].next_sibling) {
                    self.layoutInlineNode(run_c, &icur, content, null, depth + 1);
                }
                const th = if (icur.has_content_on_line or icur.y > fxToPx(cursor_y))
                    pxToFx((icur.y - fxToPx(cursor_y)) + icur.line_h)
                else
                    0;
                if (th > 0) {
                    const spec = core.ChildSpec{
                        .display = .block,
                        .explicit_w = content.w,
                        .explicit_h = th,
                        .intrinsic_w = content.w,
                        .intrinsic_h = th,
                    };
                    self.malm_calls += 1;
                    const step = core.layout_block_child(content, cursor_y, spec);
                    cursor_y = step.next_y;
                    has_flow = true;
                    prev_mb = 0.0;
                }
                c = probe_c;
                continue;
            }

            const mx = resolveMarginX(cst, parent_w_px);
            const cpad = resolvePadPx(cst, parent_w_px);
            const pad_border_h = cpad.left + cpad.right + cst.border_left + cst.border_right;
            const probe_spec = core.ChildSpec{
                .display = .block,
                .explicit_w = if (cst.width_px >= 0.0)
                    pxToFx(if (cst.border_box) cst.width_px else cst.width_px + pad_border_h)
                else if (cst.width_pct > 0.0)
                    pxToFx(if (cst.border_box) parent_w_px * (cst.width_pct / 100.0) else parent_w_px * (cst.width_pct / 100.0) + pad_border_h)
                else
                    -1,
                .explicit_h = -1,
                .min_w = pxToFx(cst.min_width_px),
                .max_w = if (cst.max_width_px >= 0.0)
                    pxToFx(if (cst.border_box) cst.max_width_px else cst.max_width_px + pad_border_h)
                else if (cst.max_width_pct > 0.0)
                    pxToFx(parent_w_px * (cst.max_width_pct / 100.0))
                else
                    core.MAX_DIM,
                .min_h = 0,
                .max_h = core.MAX_DIM,
                .intrinsic_w = content.w,
                .intrinsic_h = 0,
                .margin = .{
                    .top = 0,
                    .right = insetToFx(@max(0.0, mx.right)),
                    .bottom = 0,
                    .left = insetToFx(@max(0.0, mx.left)),
                },
            };

            self.malm_calls += 1;
            var probe = core.layout_block_child(content, cursor_y, probe_spec);
            if (cst.margin_auto_x and content.w > probe.box.w) {
                probe.box.x = @min(core.MAX_COORD, content.x + @divTrunc(content.w - probe.box.w, 2));
            }

            const pb_start = self.paint_boxes.items.len;
            const pr_start = self.paint_runs.items.len;
            const child_res = self.layoutNodeFull(c, probe.box, parent_w_px, true, depth + 1);

            if (child_res.collapsed_through) {
                const through_m = collapseMarginsPx(child_res.eff_mt, child_res.eff_mb);
                if (!has_flow) {
                    first_mt = collapseMarginsPx(first_mt, through_m);
                    prev_mb = first_mt;
                } else {
                    prev_mb = collapseMarginsPx(prev_mb, through_m);
                }
                c = cnd.next_sibling;
                continue;
            }

            var gap_px: f32 = 0.0;
            if (!has_flow) {
                first_mt = child_res.eff_mt;
                if (parent_has_top_sep) gap_px = child_res.eff_mt;
            } else {
                gap_px = collapseMarginsPx(prev_mb, child_res.eff_mt);
            }

            const gap_fx = pxToFx(@max(0.0, gap_px));
            if (gap_fx > 0) {
                self.shiftSubtreeY(c, gap_fx, pb_start, pr_start, 0);
            }

            var final_spec = probe_spec;
            final_spec.explicit_h = child_res.box.h;
            final_spec.margin.top = insetToFx(@max(0.0, gap_px));
            final_spec.margin.bottom = 0;
            self.malm_calls += 1;
            const committed = core.layout_block_child(content, cursor_y, final_spec);
            cursor_y = committed.next_y;
            prev_mb = child_res.eff_mb;
            has_flow = true;
            c = cnd.next_sibling;
        }

        return .{
            .used_h_fx = @min(core.MAX_COORD, cursor_y - content.y),
            .first_child_mt = first_mt,
            .last_child_mb = prev_mb,
            .has_flow_child = has_flow,
        };
    }
};
