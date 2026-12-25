const std = @import("std");
const sgtg2 = @import("sgtg2");
const limits = @import("limits");
const checkpoint = @import("checkpoint.zig");
const SurfaceText = @import("vt_pane.zig").SurfaceText;

pub const HintMatch = struct {
    row: u16 = 0,
    col_start: u16 = 0,
    col_end: u16 = 0,
    x_px: f32 = 0,
    y_px: f32 = 0,
    w_px: f32 = 0,
    h_px: f32 = 0,
    text: []const u8 = "",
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
    if (std.mem.startsWith(u8, tok, "http://") or std.mem.startsWith(u8, tok, "https://")) return true;
    if (std.mem.indexOfScalar(u8, tok, '/') != null and tok.len >= 4) return true;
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

fn isWordChar(c: u32) bool {
    return (c >= '0' and c <= '9') or (c >= 'A' and c <= 'Z') or (c >= 'a' and c <= 'z') or c == '_';
}

pub fn threadIdEnd(cells: []const sgtg2.TermCell, i: usize) ?usize {
    if (cells[i].cp != 'T' or (i > 0 and isWordChar(cells[i - 1].cp))) return null;
    var e = i + 1;
    while (e < cells.len and cells[e].cp >= '0' and cells[e].cp <= '9') : (e += 1) {}
    if (e == i + 1) return null;
    if (e < cells.len and isWordChar(cells[e].cp)) return null;
    return e;
}

fn cellMatch(s: *const SurfaceText, r: usize, start: usize, end: usize, text: []const u8) HintMatch {
    return .{
        .row = @intCast(r),
        .col_start = @intCast(start),
        .col_end = @intCast(end),
        .x_px = s.x0 + @as(f32, @floatFromInt(start)) * s.cell_w,
        .y_px = s.y0 + @as(f32, @floatFromInt(r)) * s.cell_h,
        .w_px = @as(f32, @floatFromInt(end - start)) * s.cell_w,
        .h_px = s.cell_h,
        .text = text,
    };
}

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
    try checkpoint.writeJsonEscaped(w, m.text);
    try w.writeAll("\"}");
}

pub fn extract(
    surface: *const SurfaceText,
    out: *[limits.hints_max]HintMatch,
    text_buf: *[sgtg2.MAX_CELLS]u8,
) usize {
    const cols = surface.cols;
    var n: usize = 0;

    for (0..surface.rows) |r| {
        const row_cells = surface.row(r);
        const row_text = text_buf[r * cols ..][0..cols];
        var c: usize = 0;
        while (c < cols and n < limits.hints_max) {
            while (c < cols and !isTokenChar(row_cells[c].cp)) : (c += 1) {}
            const start = c;
            while (c < cols and isTokenChar(row_cells[c].cp)) : (c += 1) row_text[c] = @intCast(row_cells[c].cp);
            const tok = row_text[start..c];
            if (isHintWorthy(tok)) {
                out[n] = cellMatch(surface, r, start, c, tok);
                n += 1;
                continue;
            }
            const tok_cells = row_cells[0..c];
            var i = start;
            while (i < c and n < limits.hints_max) : (i += 1) {
                const e = threadIdEnd(tok_cells, i) orelse continue;
                out[n] = cellMatch(surface, r, i, e, row_text[i..e]);
                n += 1;
                i = e - 1;
            }
        }
    }
    return n;
}
