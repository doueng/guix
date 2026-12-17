//! Tiny-finger hint extractor for kaj (URLs, paths, hex hashes). Returns physical
//! pixel rects straight from an SGTG v2 slab's cell grid; desktop/bin/kaj-hints in
//! ~/guix labels them in segel's hint overlay (Cmd+Y) and copies the pick.
const std = @import("std");
const sgtg2 = @import("sgtg2");
const limits = @import("limits.zig");
const checkpoint = @import("checkpoint.zig");

pub const HintMatch = struct {
    row: u16 = 0,
    col_start: u16 = 0,
    col_end: u16 = 0,
    x_px: f32 = 0,
    y_px: f32 = 0,
    w_px: f32 = 0,
    h_px: f32 = 0,
    text: [128]u8 = @splat(0),
    text_len: u8 = 0,

    pub fn textSlice(self: *const HintMatch) []const u8 {
        return self.text[0..self.text_len];
    }
};

fn isTokenChar(c: u32) bool {
    if (c < 0x21 or c > 0x7e) return false;
    return switch (@as(u8, @intCast(c))) {
        '(', ')', '<', '>', '"', '\'', ',', ';', '{', '}' => false,
        else => true,
    };
}

fn isHintWorthy(tok: []const u8) bool {
    if (tok.len < 4) return false;
    // URL
    if (std.mem.startsWith(u8, tok, "http://") or std.mem.startsWith(u8, tok, "https://")) return true;
    // Path containing '/'
    if (std.mem.indexOfScalar(u8, tok, '/') != null and tok.len >= 4) return true;
    // Hex hash / change id (>= 7 hex/lowercase chars)
    if (tok.len >= 7 and tok.len <= 40) {
        var all_hex = true;
        var has_digit = false;
        for (tok) |ch| {
            if (ch >= '0' and ch <= '9') {
                has_digit = true;
            } else if (!((ch >= 'a' and ch <= 'f') or (ch >= 'A' and ch <= 'F'))) {
                all_hex = false;
                break;
            }
        }
        if (all_hex and has_digit) return true;
    }
    return false;
}

/// The `kaj ctl hints` reply: one object per match, x/y/w/h in physical pixels
/// from the pane surface's top-left corner. Matches that do not fit in `buf`
/// are dropped whole, so the reply stays valid JSON.
pub fn writeReply(buf: []u8, pane_id: u32, matches: []const HintMatch) []const u8 {
    const tail = "]}\n";
    var w: checkpoint.BufWriter = .{ .buf = buf[0 .. buf.len - tail.len] };
    w.print("{{\"ok\":true,\"pane_id\":{d},\"hints\":[", .{pane_id}) catch return "{\"ok\":false}\n";
    for (matches, 0..) |*m, i| {
        const mark = w.pos;
        writeMatch(&w, m, i > 0) catch {
            w.pos = mark;
            break;
        };
    }
    @memcpy(buf[w.pos .. w.pos + tail.len], tail);
    return buf[0 .. w.pos + tail.len];
}

fn writeMatch(w: *checkpoint.BufWriter, m: *const HintMatch, comma: bool) !void {
    if (comma) try w.writeByte(',');
    try w.print("{{\"row\":{d},\"col\":{d},\"x\":{d},\"y\":{d},\"w\":{d},\"h\":{d},\"text\":\"", .{ m.row, m.col_start, m.x_px, m.y_px, m.w_px, m.h_px });
    try checkpoint.writeJsonEscaped(w, m.textSlice());
    try w.writeAll("\"}");
}

/// Extract hint matches + pixel rects directly from an SGTG v2 FrameSlot (zero heap alloc).
pub fn extractFromSlot(
    slot: *const sgtg2.FrameSlot,
    meta: *const sgtg2.FrameMeta,
    cell_w: u16,
    cell_h: u16,
    out: *[limits.hints_max]HintMatch,
) usize {
    const cw: f32 = @floatFromInt(@max(cell_w, 1));
    const ch: f32 = @floatFromInt(@max(cell_h, 1));
    const cols: usize = meta.cols;
    const rows: usize = meta.rows;
    const cell_limit = @min(@as(usize, meta.cell_count), sgtg2.MAX_CELLS);
    var n: usize = 0;

    for (0..rows) |r| {
        const row_off = r * cols;
        if (row_off + cols > cell_limit) break;
        const row_cells = slot.cells[row_off .. row_off + cols];
        var c: usize = 0;
        while (c < cols and n < limits.hints_max) {
            while (c < cols and !isTokenChar(row_cells[c].cp)) : (c += 1) {}
            const start = c;
            var tok_buf: [128]u8 = undefined;
            var tlen: usize = 0;
            while (c < cols and isTokenChar(row_cells[c].cp)) : (c += 1) {
                if (tlen < tok_buf.len) {
                    tok_buf[tlen] = @intCast(row_cells[c].cp);
                    tlen += 1;
                }
            }
            const tok = tok_buf[0..tlen];
            if (isHintWorthy(tok)) {
                var m: HintMatch = .{
                    .row = @intCast(r),
                    .col_start = @intCast(start),
                    .col_end = @intCast(c),
                    .x_px = @as(f32, @floatFromInt(meta.pad_x)) + @as(f32, @floatFromInt(start)) * cw,
                    .y_px = @as(f32, @floatFromInt(meta.pad_y)) + @as(f32, @floatFromInt(r)) * ch,
                    .w_px = @as(f32, @floatFromInt(c - start)) * cw,
                    .h_px = ch,
                    .text_len = @intCast(tlen),
                };
                @memcpy(m.text[0..tlen], tok);
                out[n] = m;
                n += 1;
            }
        }
    }
    return n;
}
