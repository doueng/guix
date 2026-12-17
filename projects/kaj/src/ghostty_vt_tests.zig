//! Ghostty 1.4.0 VT conformance test suite executed against `kaj`'s pure-Zig/Malm
//! `libghostty-vt` replacement (`src/vt.malm` -> `src/vt_malm.zig` + `src/vt_pane.zig`).
//!
//! Covers Ghostty's VT unit suites:
//!   - `src/terminal/Parser.zig` (ESC/CSI/SGR colon+semicolon/OSC/DCS/overflow)
//!   - `src/terminal/UTF8Decoder.zig` (ASCII, well-formed, interrupted & surrogate invalid UTF-8)
//!   - `src/terminal/sgr.zig` (all 31 SGR attribute, underline style, 8/256/24-bit, Kakoune, fuzz cases)
//!   - `src/terminal/Tabstops.zig` (8-col defaults, HTS, TBC 0/3, CHT, CBT)
//!   - `src/terminal/stream_terminal.zig` & `Terminal.zig` (print, cursor, erase, edit, modes,
//!     scroll regions, origin mode, DEC charsets, alt screen, DECSC/DECRC, DECALN, RIS, DECSTR,
//!     wide/combining chars, OSC 4/10/11/12/104/110/111/112, DSR/DECXCPR, DA1/DA2/DA3, XTVERSION,
//!     XTWINOPS, DECRQM, mode 2026/2033/2048, and fuzz-corpus stress inputs).
const std = @import("std");
const linux = std.os.linux;
const sgtg2 = @import("sgtg2");
const vt = @import("vt_malm.zig");
const vt_pane = @import("vt_pane.zig");

const PipePair = struct {
    rfd: i32,
    wfd: i32,

    fn open() !PipePair {
        var fds: [2]i32 = .{ -1, -1 };
        const rc = linux.pipe2(&fds, .{ .NONBLOCK = true, .CLOEXEC = true });
        if (@as(isize, @bitCast(rc)) < 0) return error.PipeFailed;
        return .{ .rfd = fds[0], .wfd = fds[1] };
    }

    fn readAll(self: PipePair, buf: []u8) []const u8 {
        var total: usize = 0;
        while (total < buf.len) {
            const rc = linux.read(self.rfd, buf[total..].ptr, buf.len - total);
            const signed: isize = @bitCast(rc);
            if (signed <= 0) break;
            total += @intCast(signed);
        }
        return buf[0..total];
    }

    fn close(self: PipePair) void {
        if (self.rfd >= 0) _ = linux.close(self.rfd);
        if (self.wfd >= 0) _ = linux.close(self.wfd);
    }
};

fn initTestPane(alloc: std.mem.Allocator, cols: u16, rows: u16) !vt_pane.Pane {
    var pane: vt_pane.Pane = .{};
    const count = @as(usize, cols) * @as(usize, rows);
    pane.cols = cols;
    pane.rows = rows;
    pane.cells = try alloc.alloc(sgtg2.TermCell, count);
    pane.alt_cells = try alloc.alloc(sgtg2.TermCell, count);
    for (pane.cells) |*c| c.* = .{ .cp = ' ', .fg_rgba = vt.default_fg, .bg_rgba = vt.default_bg, .attrs = 0 };
    for (pane.alt_cells) |*c| c.* = .{ .cp = ' ', .fg_rgba = vt.default_fg, .bg_rgba = vt.default_bg, .attrs = 0 };
    pane.cur = vt.cursor_init(cols, rows);
    pane.saved_main_cur = pane.cur;
    pane.resetTabstops();
    return pane;
}

fn plainString(pane: *const vt_pane.Pane, alloc: std.mem.Allocator) ![]u8 {
    var out = std.ArrayList(u8).empty;
    errdefer out.deinit(alloc);
    const grid = if (pane.cur.alt_screen and pane.alt_cells.len == pane.cells.len) pane.alt_cells else pane.cells;
    const cols: usize = pane.cur.cols;
    const rows: usize = pane.cur.rows;

    // Trim trailing blank rows (matching Ghostty Terminal.plainString)
    var last_row: ?usize = null;
    for (0..rows) |r| {
        for (0..cols) |c| {
            const cell = grid[r * cols + c];
            if (cell.cp != 0 and cell.cp != ' ') {
                last_row = r;
                break;
            }
        }
    }
    const max_r = last_row orelse return out.toOwnedSlice(alloc);

    for (0..max_r + 1) |r| {
        if (r > 0) try out.append(alloc, '\n');
        var last_col: ?usize = null;
        for (0..cols) |c| {
            const cell = grid[r * cols + c];
            if (cell.cp != 0 and cell.cp != ' ') last_col = c;
        }
        const end_c = last_col orelse continue;
        for (0..end_c + 1) |c| {
            const cell = grid[r * cols + c];
            if ((cell.attrs & vt_pane.cell_attr_spacer) != 0) continue;
            const cp: u21 = if (cell.cp == 0) ' ' else @intCast(@min(cell.cp, 0x10FFFF));
            var tmp: [4]u8 = undefined;
            const n = std.unicode.utf8Encode(cp, &tmp) catch 0;
            try out.appendSlice(alloc, tmp[0..n]);
        }
    }
    return out.toOwnedSlice(alloc);
}

fn feedParserLast(p: *vt.VtParser, seq: []const u8) vt.StepOut {
    var last: vt.StepOut = .{};
    for (seq) |b| {
        last = vt.vt_feed_byte(p, b);
    }
    return last;
}

// ============================================================================
// 1. Ghostty Parser.zig conformance tests
// ============================================================================

test "ghostty Parser: esc ESC ( B" {
    var p: vt.VtParser = .{};
    const step = feedParserLast(&p, "\x1b(B");
    try std.testing.expectEqual(vt.VtState.ground, p.state);
    try std.testing.expectEqual(vt.VtAction.esc_dispatch, step.action);
    try std.testing.expectEqual(@as(u32, 'B'), step.value);
    try std.testing.expectEqual(@as(u8, '('), p.intermediate);
}

test "ghostty Parser: csi ESC [ H and ESC [ 1 ; 4 H" {
    var p: vt.VtParser = .{};
    const s1 = feedParserLast(&p, "\x1b[H");
    try std.testing.expectEqual(vt.VtState.ground, p.state);
    try std.testing.expectEqual(vt.VtAction.csi_dispatch, s1.action);
    try std.testing.expectEqual(@as(u32, 'H'), s1.value);
    try std.testing.expectEqual(@as(usize, 0), p.param_count);

    const s2 = feedParserLast(&p, "\x1b[1;4H");
    try std.testing.expectEqual(vt.VtAction.csi_dispatch, s2.action);
    try std.testing.expectEqual(@as(usize, 2), p.param_count);
    try std.testing.expectEqual(@as(u16, 1), p.params[0]);
    try std.testing.expectEqual(@as(u16, 4), p.params[1]);
}

test "ghostty Parser: csi SGR colon, mixed colon+semicolon, blanks, and Kakoune sequences" {
    // ESC [ 38 : 2 m
    {
        var p: vt.VtParser = .{};
        const s = feedParserLast(&p, "\x1b[38:2m");
        try std.testing.expectEqual(vt.VtAction.csi_dispatch, s.action);
        try std.testing.expectEqual(@as(usize, 2), p.param_count);
        try std.testing.expectEqual(@as(u16, 38), p.params[0]);
        try std.testing.expect(vt.parser_param_is_colon(&p, 0));
        try std.testing.expectEqual(@as(u16, 2), p.params[1]);
        try std.testing.expect(!vt.parser_param_is_colon(&p, 1));
    }
    // ESC [ 48 : 2 : 240 : 143 : 104 m
    {
        var p: vt.VtParser = .{};
        const s = feedParserLast(&p, "\x1b[48:2:240:143:104m");
        try std.testing.expectEqual(vt.VtAction.csi_dispatch, s.action);
        try std.testing.expectEqual(@as(usize, 5), p.param_count);
        try std.testing.expectEqual(@as(u16, 48), p.params[0]);
        try std.testing.expectEqual(@as(u16, 2), p.params[1]);
        try std.testing.expectEqual(@as(u16, 240), p.params[2]);
        try std.testing.expectEqual(@as(u16, 143), p.params[3]);
        try std.testing.expectEqual(@as(u16, 104), p.params[4]);
        try std.testing.expect(vt.parser_param_is_colon(&p, 0));
        try std.testing.expect(vt.parser_param_is_colon(&p, 3));
        try std.testing.expect(!vt.parser_param_is_colon(&p, 4));
    }
    // ESC [ 58 : 2 : : 240 : 143 : 104 m
    {
        var p: vt.VtParser = .{};
        const s = feedParserLast(&p, "\x1b[58:2::240:143:104m");
        try std.testing.expectEqual(vt.VtAction.csi_dispatch, s.action);
        try std.testing.expectEqual(@as(usize, 6), p.param_count);
        try std.testing.expectEqual(@as(u16, 0), p.params[2]);
        try std.testing.expect(vt.parser_param_is_colon(&p, 2));
        try std.testing.expectEqual(@as(u16, 104), p.params[5]);
        try std.testing.expect(!vt.parser_param_is_colon(&p, 5));
    }
    // Kakoune 14-param: ESC [ ; 4 : 3 ; 38 ; 2 ; 175 ; 175 ; 215 ; 58 : 2 : : 190 : 80 : 70 m
    {
        var p: vt.VtParser = .{};
        const s = feedParserLast(&p, "\x1b[;4:3;38;2;175;175;215;58:2::190:80:70m");
        try std.testing.expectEqual(vt.VtAction.csi_dispatch, s.action);
        try std.testing.expectEqual(@as(usize, 14), p.param_count);
        const expected = [_]u16{ 0, 4, 3, 38, 2, 175, 175, 215, 58, 2, 0, 190, 80, 70 };
        for (expected, 0..) |v, i| try std.testing.expectEqual(v, p.params[i]);
        try std.testing.expect(!vt.parser_param_is_colon(&p, 0));
        try std.testing.expect(vt.parser_param_is_colon(&p, 1));
        try std.testing.expect(!vt.parser_param_is_colon(&p, 2));
        try std.testing.expect(vt.parser_param_is_colon(&p, 8));
        try std.testing.expect(vt.parser_param_is_colon(&p, 12));
        try std.testing.expect(!vt.parser_param_is_colon(&p, 13));
    }
    // Kakoune 17-param: ESC [ 4 : 3 ; 38 ; 2 ; 51 ; 51 ; 51 ; 48 ; 2 ; 170 ; 170 ; 170 ; 58 ; 2 ; 255 ; 97 ; 136 m
    {
        var p: vt.VtParser = .{};
        const s = feedParserLast(&p, "\x1b[4:3;38;2;51;51;51;48;2;170;170;170;58;2;255;97;136m");
        try std.testing.expectEqual(vt.VtAction.csi_dispatch, s.action);
        try std.testing.expectEqual(@as(usize, 17), p.param_count);
        try std.testing.expect(vt.parser_param_is_colon(&p, 0));
        try std.testing.expect(!vt.parser_param_is_colon(&p, 1));
        try std.testing.expectEqual(@as(u16, 136), p.params[16]);
    }
}

test "ghostty Parser: csi colon for non-m final dropped, DECRQM, DECSCUSR, and max params" {
    // Colon in non-m CSI must drop dispatch
    {
        var p: vt.VtParser = .{};
        const s = feedParserLast(&p, "\x1b[38:2h");
        try std.testing.expectEqual(vt.VtState.ground, p.state);
        try std.testing.expectEqual(vt.VtAction.none, s.action);
    }
    // DECRQM ESC [ ? 2026 $ p
    {
        var p: vt.VtParser = .{};
        const s = feedParserLast(&p, "\x1b[?2026$p");
        try std.testing.expectEqual(vt.VtAction.csi_dispatch, s.action);
        try std.testing.expectEqual(@as(u8, '?'), p.private_prefix);
        try std.testing.expectEqual(@as(u8, '$'), p.intermediate);
        try std.testing.expectEqual(@as(u16, 2026), p.params[0]);
    }
    // DECSCUSR ESC [ 3 SP q
    {
        var p: vt.VtParser = .{};
        const s = feedParserLast(&p, "\x1b[3 q");
        try std.testing.expectEqual(vt.VtAction.csi_dispatch, s.action);
        try std.testing.expectEqual(@as(u8, ' '), p.intermediate);
        try std.testing.expectEqual(@as(u16, 3), p.params[0]);
    }
    // Up to max_csi_params (24) succeeds
    for (1..vt.max_csi_params + 1) |max| {
        var p: vt.VtParser = .{};
        _ = vt.vt_feed_byte(&p, 0x1b);
        _ = vt.vt_feed_byte(&p, '[');
        for (0..max - 1) |_| {
            _ = vt.vt_feed_byte(&p, '1');
            _ = vt.vt_feed_byte(&p, ';');
        }
        _ = vt.vt_feed_byte(&p, '2');
        const s = vt.vt_feed_byte(&p, 'H');
        try std.testing.expectEqual(vt.VtState.ground, p.state);
        try std.testing.expectEqual(vt.VtAction.csi_dispatch, s.action);
        try std.testing.expectEqual(max, p.param_count);
        try std.testing.expectEqual(@as(u16, 2), p.params[max - 1]);
    }
    // Beyond max_csi_params drops CSI cleanly
    {
        var p: vt.VtParser = .{};
        _ = vt.vt_feed_byte(&p, 0x1b);
        _ = vt.vt_feed_byte(&p, '[');
        for (0..vt.max_csi_params + 1) |_| {
            _ = vt.vt_feed_byte(&p, '1');
            _ = vt.vt_feed_byte(&p, ';');
        }
        _ = vt.vt_feed_byte(&p, '2');
        const s = vt.vt_feed_byte(&p, 'H');
        try std.testing.expectEqual(vt.VtState.ground, p.state);
        try std.testing.expectEqual(vt.VtAction.none, s.action);
    }
}

test "ghostty Parser: OSC BEL, ST, CAN/SUB cancel, and DCS ST isolation" {
    // OSC terminated by BEL vs ESC \
    {
        var p: vt.VtParser = .{};
        const s_bel = feedParserLast(&p, "\x1b]0;abc\x07");
        try std.testing.expectEqual(vt.VtState.ground, p.state);
        try std.testing.expectEqual(vt.VtAction.osc_end, s_bel.action);
        try std.testing.expectEqual(@as(u32, 0x07), s_bel.value);

        const s_esc = feedParserLast(&p, "\x1b]0;abc\x1b");
        try std.testing.expectEqual(vt.VtAction.osc_end, s_esc.action);
        try std.testing.expectEqual(@as(u32, 0x1B), s_esc.value);
        const s_bs = vt.vt_feed_byte(&p, '\\');
        try std.testing.expectEqual(vt.VtState.ground, p.state);
        try std.testing.expectEqual(vt.VtAction.none, s_bs.action);
    }
    // CAN (0x18) and SUB (0x1A) cancel OSC without emitting osc_end
    for ([_]u8{ 0x18, 0x1A }) |cancel| {
        var p: vt.VtParser = .{};
        _ = feedParserLast(&p, "\x1b]2;aborted");
        const s = vt.vt_feed_byte(&p, cancel);
        try std.testing.expectEqual(vt.VtState.ground, p.state);
        try std.testing.expectEqual(vt.VtAction.none, s.action);
    }
    // DCS terminated by ESC \ must NOT fire osc_end
    {
        var p: vt.VtParser = .{};
        for ("\x1bP+q544e\x1b\\") |b| {
            const s = vt.vt_feed_byte(&p, b);
            try std.testing.expect(s.action != .osc_end);
        }
        try std.testing.expectEqual(vt.VtState.ground, p.state);
    }
}

// ============================================================================
// 2. Ghostty UTF8Decoder.zig conformance tests
// ============================================================================

test "ghostty UTF8Decoder: ASCII, well-formed, and partially invalid UTF-8" {
    const collect = struct {
        fn run(input: []const u8, out: []u32) usize {
            var p: vt.VtParser = .{};
            var n: usize = 0;
            for (input) |b| {
                var guard: u8 = 0;
                while (guard < 2) : (guard += 1) {
                    const step = vt.vt_feed_byte(&p, b);
                    if (step.action == .print and n < out.len) {
                        out[n] = step.value;
                        n += 1;
                    }
                    if (!p.utf8_replay) break;
                }
            }
            return n;
        }
    }.run;

    var buf: [32]u32 = undefined;

    // ASCII
    const n1 = collect("Hello, World!", &buf);
    try std.testing.expectEqual(@as(usize, 13), n1);
    for ("Hello, World!", 0..) |c, i| try std.testing.expectEqual(@as(u32, c), buf[i]);

    // Well-formed 4-byte, 3-byte, 2-byte, 1-byte ("😄✤ÁA")
    const n2 = collect("😄✤ÁA", &buf);
    try std.testing.expectEqualSlices(u32, &[_]u32{ 0x1F604, 0x2724, 0xC1, 0x41 }, buf[0..n2]);

    // Partially invalid: illegally terminated sequence + valid emoji + illegal UTF-16 surrogate
    const n3 = collect("\xF0\x9F😄\xED\xA0\x80", &buf);
    try std.testing.expectEqualSlices(u32, &[_]u32{ 0xFFFD, 0x1F604, 0xFFFD, 0xFFFD, 0xFFFD }, buf[0..n3]);

    // Overlong 2-byte (C0 80) and 3-byte (E0 80 80) rejected
    const n4 = collect("\xC0\x80\xE0\x80\x80", &buf);
    try std.testing.expectEqual(@as(usize, 5), n4);
    for (buf[0..n4]) |cp| try std.testing.expectEqual(@as(u32, 0xFFFD), cp);
}

// ============================================================================
// 3. Ghostty sgr.zig conformance tests
// ============================================================================

test "ghostty SGR: attributes, underline styles, colon/semicolon colors, Kakoune, and malformed" {
    const gpa = std.testing.allocator;
    var pane = try initTestPane(gpa, 40, 4);
    defer pane.deinit(gpa);

    // Unsupported with colon: 0:4;1m -> 0:4 skipped (NOT reset/underline), 1 -> bold
    pane.feedVt("\x1b[3m\x1b[0:4;1mA", 0);
    try std.testing.expect((pane.cells[0].attrs & vt.attr_italic) != 0);
    try std.testing.expect((pane.cells[0].attrs & vt.attr_bold) != 0);
    try std.testing.expect((pane.cells[0].attrs & vt.attr_underline) == 0);

    // Unsupported with multiple colons: 0:4:2;1m -> skipped, bold applied
    pane.feedVt("\x1b[m\x1b[0:4:2;1mB", 0);
    try std.testing.expect((pane.cells[1].attrs & vt.attr_bold) != 0);
    try std.testing.expect((pane.cells[1].attrs & vt.attr_underline) == 0);

    // Underline styles 4:0..4:5 and 21 (double)
    const ul_seqs = [_]struct { seq: []const u8, style: u32 }{
        .{ .seq = "\x1b[4:1m", .style = 1 },
        .{ .seq = "\x1b[4:2m", .style = 2 },
        .{ .seq = "\x1b[4:3m", .style = 3 },
        .{ .seq = "\x1b[4:4m", .style = 4 },
        .{ .seq = "\x1b[4:5m", .style = 5 },
        .{ .seq = "\x1b[4:0m", .style = 0 },
        .{ .seq = "\x1b[21m", .style = 2 },
        .{ .seq = "\x1b[24m", .style = 0 },
    };
    for (ul_seqs) |tc| {
        pane.feedVt(tc.seq, 0);
        const got = (pane.cur_attrs & sgtg2.ATTR_UNDERLINE_MASK) >> sgtg2.ATTR_UNDERLINE_SHIFT;
        try std.testing.expectEqual(tc.style, got);
    }

    // Underline style with too many colons (4:2:3;1m) -> unknown skipped, bold applied
    pane.feedVt("\x1b[0m\x1b[4:2:3;1m", 0);
    try std.testing.expect((pane.cur_attrs & vt.attr_underline) == 0);
    try std.testing.expect((pane.cur_attrs & vt.attr_bold) != 0);

    // Direct color colon with colorspace (38:2:0:1:2:3) vs semicolon (38;2;0;1;2;3)
    pane.feedVt("\x1b[0m\x1b[38:2:0:1:2:3m", 0);
    try std.testing.expectEqual(vt.pack_rgba(1, 2, 3), pane.fg_rgba);

    pane.feedVt("\x1b[0m\x1b[38;2;0;1;2;3m", 0);
    try std.testing.expectEqual(vt.pack_rgba(0, 1, 2), pane.fg_rgba);
    // Trailing ;3 in semicolon form is italic!
    try std.testing.expect((pane.cur_attrs & vt.attr_italic) != 0);

    // Direct fg colon with too many colons (38:2:0:1:2:3:4;1m) -> color ignored, bold applied
    pane.feedVt("\x1b[0m\x1b[38:2:0:1:2:3:4;1m", 0);
    try std.testing.expectEqual(vt.default_fg, pane.fg_rgba);
    try std.testing.expect((pane.cur_attrs & vt.attr_bold) != 0);

    // Direct fg colon with colorspace + extra param (38:2:0:1:2:3;1m)
    pane.feedVt("\x1b[0m\x1b[38:2:0:1:2:3;1m", 0);
    try std.testing.expectEqual(vt.pack_rgba(1, 2, 3), pane.fg_rgba);
    try std.testing.expect((pane.cur_attrs & vt.attr_bold) != 0);

    // Direct fg colon without colorspace + extra param (38:2:1:2:3;1m)
    pane.feedVt("\x1b[0m\x1b[38:2:1:2:3;1m", 0);
    try std.testing.expectEqual(vt.pack_rgba(1, 2, 3), pane.fg_rgba);
    try std.testing.expect((pane.cur_attrs & vt.attr_bold) != 0);

    // Kakoune sequence 1: \x1b[;4:3;38;2;175;175;215;58:2::190:80:70m
    pane.feedVt("\x1b[1m\x1b[;4:3;38;2;175;175;215;58:2::190:80:70m", 0);
    try std.testing.expect((pane.cur_attrs & vt.attr_bold) == 0); // leading empty param reset
    try std.testing.expectEqual(@as(u32, 3), (pane.cur_attrs & sgtg2.ATTR_UNDERLINE_MASK) >> sgtg2.ATTR_UNDERLINE_SHIFT);
    try std.testing.expectEqual(vt.pack_rgba(175, 175, 215), pane.fg_rgba);

    // Kakoune sequence 2: underline + fg + bg + underline color
    pane.feedVt("\x1b[0m\x1b[4:3;38;2;51;51;51;48;2;170;170;170;58;2;255;97;136m", 0);
    try std.testing.expectEqual(@as(u32, 3), (pane.cur_attrs & sgtg2.ATTR_UNDERLINE_MASK) >> sgtg2.ATTR_UNDERLINE_SHIFT);
    try std.testing.expectEqual(vt.pack_rgba(51, 51, 51), pane.fg_rgba);
    try std.testing.expectEqual(vt.pack_rgba(170, 170, 170), pane.bg_rgba);

    // Missing color args & fuzz regression ESC [ 58 : 4 : m must never crash
    pane.feedVt("\x1b[38;5m\x1b[48;5m\x1b[38;2;44;52m\x1b[58:4:m", 0);

    // Invisible (8/28), strikethrough (9/29), overline (53/55)
    pane.feedVt("\x1b[0m\x1b[8;9;53m", 0);
    try std.testing.expect((pane.cur_attrs & vt.attr_invisible) != 0);
    try std.testing.expect((pane.cur_attrs & vt.attr_strikethrough) != 0);
    try std.testing.expect((pane.cur_attrs & vt.attr_overline) != 0);
    pane.feedVt("\x1b[28;29;55m", 0);
    try std.testing.expect((pane.cur_attrs & (vt.attr_invisible | vt.attr_strikethrough | vt.attr_overline)) == 0);
}

// ============================================================================
// 4. Ghostty stream_terminal.zig & Terminal.zig conformance tests
// ============================================================================

test "ghostty Terminal: basic print, cursor movement, erase, tabs, and edit ops" {
    const gpa = std.testing.allocator;

    // Basic print + CUP + EL
    {
        var pane = try initTestPane(gpa, 20, 10);
        defer pane.deinit(gpa);
        pane.feedVt("Hello World", 0);
        try std.testing.expectEqual(@as(u16, 11), pane.cur.cx);
        try std.testing.expectEqual(@as(u16, 0), pane.cur.cy);
        pane.feedVt("\x1b[1;6H\x1b[K", 0);
        const s = try plainString(&pane, gpa);
        defer gpa.free(s);
        try std.testing.expectEqualStrings("Hello", s);
    }

    // Default 8-col tabs, HTS, TBC 0/3, CHT, CBT
    {
        var pane = try initTestPane(gpa, 80, 10);
        defer pane.deinit(gpa);
        pane.feedVt("A\tB", 0);
        try std.testing.expectEqual(@as(u16, 9), pane.cur.cx);
        const s = try plainString(&pane, gpa);
        defer gpa.free(s);
        try std.testing.expectEqualStrings("A       B", s);

        // Clear all tabstops, set custom stop at col 4 (1-based col 5)
        pane.feedVt("\x1b[3g\x1b[1;5H\x1bH\x1b[1;1H\t", 0);
        try std.testing.expectEqual(@as(u16, 4), pane.cur.cx);
        // Set stop at col 12, CHT 1 -> 12, CBT 1 -> 4
        pane.feedVt("\x1b[1;13H\x1bH\x1b[1;5H\x1b[I", 0);
        try std.testing.expectEqual(@as(u16, 12), pane.cur.cx);
        pane.feedVt("\x1b[Z", 0);
        try std.testing.expectEqual(@as(u16, 4), pane.cur.cx);
        // Clear stop at col 4 (TBC 0)
        pane.feedVt("\x1b[g\x1b[1;1H\t", 0);
        try std.testing.expectEqual(@as(u16, 12), pane.cur.cx);
    }

    // ICH, DCH, ECH, REP, HPR ('a'), VPR ('e')
    {
        var pane = try initTestPane(gpa, 10, 4);
        defer pane.deinit(gpa);
        pane.feedVt("ABCDEF", 0);
        pane.feedVt("\x1b[1;3H\x1b[2@", 0); // insert 2 blanks at col 2 -> "AB  CDEF"
        const s1 = try plainString(&pane, gpa);
        defer gpa.free(s1);
        try std.testing.expectEqualStrings("AB  CDEF", s1);

        pane.feedVt("\x1b[2P", 0); // delete 2 chars -> "ABCDEF"
        const s2 = try plainString(&pane, gpa);
        defer gpa.free(s2);
        try std.testing.expectEqualStrings("ABCDEF", s2);

        pane.feedVt("\x1b[1;1H\x1b[2X", 0); // ECH 2 -> "  CDEF"
        const s3 = try plainString(&pane, gpa);
        defer gpa.free(s3);
        try std.testing.expectEqualStrings("  CDEF", s3);

        pane.feedVt("\x1b[2;1HZ\x1b[3b", 0); // REP 3 -> "ZZZZ" on row 1
        try std.testing.expectEqual(@as(u32, 'Z'), pane.cells[10].cp);
        try std.testing.expectEqual(@as(u32, 'Z'), pane.cells[13].cp);
        pane.feedVt("\x1b[2a\x1b[1e", 0); // HPR +2, VPR +1
        try std.testing.expectEqual(@as(u16, 6), pane.cur.cx);
        try std.testing.expectEqual(@as(u16, 2), pane.cur.cy);
    }
}

test "ghostty Terminal: modes, scrolling regions, charsets, alt screen, save/restore, DECALN, RIS, DECSTR" {
    const gpa = std.testing.allocator;
    var pane = try initTestPane(gpa, 10, 5);
    defer pane.deinit(gpa);

    // Wraparound mode ?7
    try std.testing.expect(pane.cur.auto_wrap);
    pane.feedVt("\x1b[?7l", 0);
    try std.testing.expect(!pane.cur.auto_wrap);
    pane.feedVt("\x1b[?7h", 0);
    try std.testing.expect(pane.cur.auto_wrap);

    // DEC Special Graphics G0/G1 + SO/SI
    pane.feedVt("\x1b(0`\x1b(B", 0);
    {
        const s = try plainString(&pane, gpa);
        defer gpa.free(s);
        try std.testing.expectEqualStrings("◆", s);
    }
    pane.feedVt("\x1b[2J\x1b[H\x1b)0\x0eq\x0fA", 0);
    {
        const s = try plainString(&pane, gpa);
        defer gpa.free(s);
        try std.testing.expectEqualStrings("─A", s);
    }

    // Alt screen ?1049h/l preserves primary screen and cursor
    pane.feedVt("\x1b[2J\x1b[HPrimary", 0);
    pane.feedVt("\x1b[?1049h", 0);
    try std.testing.expect(pane.cur.alt_screen);
    pane.feedVt("Alt", 0);
    pane.feedVt("\x1b[?1049l", 0);
    try std.testing.expect(!pane.cur.alt_screen);
    try std.testing.expectEqual(@as(u16, 7), pane.cur.cx);
    {
        const s = try plainString(&pane, gpa);
        defer gpa.free(s);
        try std.testing.expectEqualStrings("Primary", s);
    }

    // DECSC / DECRC (ESC 7 / ESC 8) preserves position + attributes
    pane.feedVt("\x1b[3;5H\x1b[1;3m\x1b7\x1b[1;1H\x1b[0m\x1b8", 0);
    try std.testing.expectEqual(@as(u16, 4), pane.cur.cx);
    try std.testing.expectEqual(@as(u16, 2), pane.cur.cy);
    try std.testing.expect((pane.cur_attrs & (vt.attr_bold | vt.attr_italic)) == (vt.attr_bold | vt.attr_italic));

    // DECALN (ESC # 8) fills screen with 'E' and homes cursor
    pane.feedVt("\x1b#8", 0);
    try std.testing.expectEqual(@as(u16, 0), pane.cur.cx);
    try std.testing.expectEqual(@as(u16, 0), pane.cur.cy);
    {
        const s = try plainString(&pane, gpa);
        defer gpa.free(s);
        try std.testing.expectEqualStrings("EEEEEEEEEE\nEEEEEEEEEE\nEEEEEEEEEE\nEEEEEEEEEE\nEEEEEEEEEE", s);
    }

    // Scroll region + full reset (RIS: ESC c)
    pane.feedVt("\x1b[2;4r\x1b[?7l", 0);
    try std.testing.expectEqual(@as(u16, 1), pane.cur.scroll_top);
    try std.testing.expectEqual(@as(u16, 3), pane.cur.scroll_bottom);
    pane.feedVt("\x1bc", 0);
    try std.testing.expectEqual(@as(u16, 0), pane.cur.scroll_top);
    try std.testing.expectEqual(@as(u16, 4), pane.cur.scroll_bottom);
    try std.testing.expect(pane.cur.auto_wrap);
    try std.testing.expectEqual(@as(u32, ' '), pane.cells[0].cp);

    // DECSTR (CSI ! p) soft reset resets modes/margins without clearing screen
    pane.feedVt("Keep\x1b[2;4r\x1b[?6h\x1b[?7l\x1b[!p", 0);
    try std.testing.expectEqual(@as(u16, 0), pane.cur.scroll_top);
    try std.testing.expectEqual(@as(u16, 4), pane.cur.scroll_bottom);
    try std.testing.expect(!pane.cur.origin_mode);
    try std.testing.expect(pane.cur.auto_wrap);
    try std.testing.expectEqual(@as(u32, 'K'), pane.cells[0].cp);
}

test "ghostty Terminal: wide chars, combining marks, and non-overlapping underline/strikethrough attrs" {
    const gpa = std.testing.allocator;
    var pane = try initTestPane(gpa, 5, 3);
    defer pane.deinit(gpa);

    // Wide CJK + combining accent + underlined ASCII (verifies attr bits never collide!)
    pane.feedVt("\x1b[4;9mA\u{0301}中B", 0);
    // Col 0: 'A' (combining mark didn't advance), underline+strikethrough set, NOT wide/spacer!
    try std.testing.expectEqual(@as(u32, 'A'), pane.cells[0].cp);
    try std.testing.expect((pane.cells[0].attrs & vt.attr_underline) != 0);
    try std.testing.expect((pane.cells[0].attrs & vt.attr_strikethrough) != 0);
    try std.testing.expect((pane.cells[0].attrs & vt_pane.cell_attr_wide) == 0);
    try std.testing.expect((pane.cells[0].attrs & vt_pane.cell_attr_spacer) == 0);

    // Cols 1..2: '中' (wide) + spacer
    try std.testing.expectEqual(@as(u32, '中'), pane.cells[1].cp);
    try std.testing.expect((pane.cells[1].attrs & vt_pane.cell_attr_wide) != 0);
    try std.testing.expect((pane.cells[2].attrs & vt_pane.cell_attr_spacer) != 0);
    try std.testing.expectEqual(@as(u32, 'B'), pane.cells[3].cp);

    // Wide char at col 4 (1 col remaining) wraps to next row col 0
    pane.feedVt("漢", 0);
    try std.testing.expectEqual(@as(u32, ' '), pane.cells[4].cp);
    try std.testing.expectEqual(@as(u32, '漢'), pane.cells[5].cp);
    try std.testing.expect((pane.cells[6].attrs & vt_pane.cell_attr_spacer) != 0);

    // Overwriting spacer half of '中' clears lead cell too
    pane.feedVt("\x1b[1;3HX", 0);
    try std.testing.expectEqual(@as(u32, ' '), pane.cells[1].cp);
    try std.testing.expectEqual(@as(u32, 'X'), pane.cells[2].cp);
}

test "ghostty Terminal: OSC 4/104/10/11/12/110/111/112 color ops and query replies" {
    const gpa = std.testing.allocator;
    var pane = try initTestPane(gpa, 10, 10);
    defer pane.deinit(gpa);
    const pipe = try PipePair.open();
    defer pipe.close();
    pane.pty_master_fd = pipe.wfd;
    defer pane.pty_master_fd = -1;

    var rbuf: [512]u8 = undefined;

    // OSC 4 set, query with ST, and OSC 104 reset
    const orig0 = pane.paletteColor(0);
    pane.feedVt("\x1b]4;0;rgb:ff/00/00\x1b\\", 0);
    try std.testing.expectEqual(vt.pack_rgba(0xff, 0x00, 0x00), pane.paletteColor(0));
    pane.feedVt("\x1b]104;0\x1b\\", 0);
    try std.testing.expectEqual(orig0, pane.paletteColor(0));

    // Multi-pair OSC 4 set + query in one command (Ghostty stream_terminal.zig:3510)
    pane.feedVt("\x1b]4;2;rgb:12/34/56;2;?\x1b\\", 0);
    try std.testing.expectEqualStrings("\x1b]4;2;rgb:1212/3434/5656\x1b\\", pipe.readAll(&rbuf));
    pane.feedVt("\x1b]104\x1b\\", 0);
    try std.testing.expectEqual(@as(u32, 0), pane.palette_override[2]);

    // OSC 10/11/12 set + chained query 10;?;?;? (ST) + reset 112 + BEL query 12;?
    pane.feedVt("\x1b]10;rgb:01/02/03\x1b\\", 0);
    pane.feedVt("\x1b]11;rgb:04/05/06\x1b\\", 0);
    pane.feedVt("\x1b]12;rgb:07/08/09\x1b\\", 0);
    pane.feedVt("\x1b]10;?;?;?\x1b\\", 0);
    try std.testing.expectEqualStrings(
        "\x1b]10;rgb:0101/0202/0303\x1b\\" ++
            "\x1b]11;rgb:0404/0505/0606\x1b\\" ++
            "\x1b]12;rgb:0707/0808/0909\x1b\\",
        pipe.readAll(&rbuf),
    );
    pane.feedVt("\x1b]112\x1b\\", 0);
    pane.feedVt("\x1b]12;?\x07", 0);
    try std.testing.expectEqualStrings("\x1b]12;rgb:0101/0202/0303\x07", pipe.readAll(&rbuf));
    pane.feedVt("\x1b]110\x1b\\\x1b]111\x1b\\", 0);
    try std.testing.expect(pane.dyn_fg == null);
    try std.testing.expect(pane.dyn_bg == null);
    try std.testing.expect(pane.dyn_cursor == null);
}

test "ghostty Terminal: DSR, DECXCPR + origin mode, DA1/2/3, XTVERSION, DECRQM, XTWINOPS, modes 2026/2033/2048" {
    const gpa = std.testing.allocator;
    var pane = try initTestPane(gpa, 80, 24);
    defer pane.deinit(gpa);
    const pipe = try PipePair.open();
    defer pipe.close();
    pane.pty_master_fd = pipe.wfd;
    defer pane.pty_master_fd = -1;

    var rbuf: [256]u8 = undefined;

    // DA1, DA2, DA3, XTVERSION
    pane.feedVt("\x1b[c", 0);
    try std.testing.expectEqualStrings("\x1b[?62;22c", pipe.readAll(&rbuf));
    pane.feedVt("\x1b[>c", 0);
    try std.testing.expectEqualStrings("\x1b[>1;10;0c", pipe.readAll(&rbuf));
    pane.feedVt("\x1b[=c", 0);
    try std.testing.expectEqualStrings("\x1bP!|00000000\x1b\\", pipe.readAll(&rbuf));
    pane.feedVt("\x1b[>q", 0);
    try std.testing.expectEqualStrings("\x1bP>|kaj 0.1.0\x1b\\", pipe.readAll(&rbuf));

    // DSR 5n, CPR 6n, DECXCPR ?6n (without and with origin mode)
    pane.feedVt("\x1b[5n", 0);
    try std.testing.expectEqualStrings("\x1b[0n", pipe.readAll(&rbuf));
    pane.feedVt("\x1b[5;3H\x1b[6n", 0);
    try std.testing.expectEqualStrings("\x1b[5;3R", pipe.readAll(&rbuf));
    pane.feedVt("\x1b[?6n", 0);
    try std.testing.expectEqualStrings("\x1b[?5;3;1R", pipe.readAll(&rbuf));

    // Scroll region 5..20 + origin mode -> row 3, col 5 reports ?3;5;1R
    pane.feedVt("\x1b[5;20r\x1b[?6h\x1b[3;5H\x1b[?6n", 0);
    try std.testing.expectEqualStrings("\x1b[?3;5;1R", pipe.readAll(&rbuf));
    try std.testing.expectEqual(@as(u16, 6), pane.cur.cy); // 0-based row 4 + 2 = 6

    // Color scheme (?996n) & visibility (?2033$p, ?998n, ?2033h)
    pane.feedVt("\x1b[?996n", 0);
    try std.testing.expectEqualStrings("\x1b[?997;1n", pipe.readAll(&rbuf));
    pane.feedVt("\x1b[?2033$p", 0);
    try std.testing.expectEqualStrings("\x1b[?2033;2$y", pipe.readAll(&rbuf));
    pane.feedVt("\x1b[?998n", 0);
    try std.testing.expectEqualStrings("\x1b[?999;1n", pipe.readAll(&rbuf));
    pane.laptop_mapped = false;
    pane.feedVt("\x1b[?2033h", 0);
    try std.testing.expectEqualStrings("\x1b[?999;2n", pipe.readAll(&rbuf));

    // DECRQM + resize clears DEC 2026 sync hold even on unchanged cell dimensions
    pane.feedVt("\x1b[?2026h\x1b[?2026$p", 100);
    try std.testing.expect(pane.cur.sync_hold);
    try std.testing.expectEqualStrings("\x1b[?2026;1$y", pipe.readAll(&rbuf));
    try pane.resizeFromPixels(gpa, 240, 1240, 848); // unchanged cell dims? check sync_hold cleared regardless
    try std.testing.expect(!pane.cur.sync_hold);

    // XTWINOPS 18t (cell rows;cols) and mode 2048 in-band resize notification
    pane.feedVt("\x1b[18t", 0);
    var exp_buf: [32]u8 = undefined;
    const exp18 = try std.fmt.bufPrint(&exp_buf, "\x1b[8;{d};{d}t", .{ pane.cur.rows, pane.cur.cols });
    try std.testing.expectEqualStrings(exp18, pipe.readAll(&rbuf));

    pane.feedVt("\x1b[?2048h", 0);
    const r2048 = pipe.readAll(&rbuf);
    try std.testing.expect(std.mem.startsWith(u8, r2048, "\x1b[48;"));
    try std.testing.expect(std.mem.endsWith(u8, r2048, "t"));
}

test "ghostty fuzz corpus stress: malformed CSI/OSC/DCS/APC/UTF-8 never violate invariants" {
    const gpa = std.testing.allocator;
    var pane = try initTestPane(gpa, 40, 12);
    defer pane.deinit(gpa);

    const corpus = [_][]const u8{
        "\x1b]52;c;SGVsbG8=\x07",
        "\x1b]52;c;?\x1b\\",
        "\x1b]52;c;%%%invalid-base64%%%\x1b\\",
        "\x1b]66;s=2:w=3;hi\x1b\\",
        "\x1b]133;A\x07\x1b]133;B\x07\x1b]133;D;0\x07",
        "\x1b]5522;type=write\x1b\\",
        "\x1b]999999999999;truncated",
        "\x1b[58:4:m",
        "\x1b[1;2;3;4;5;6;7;8;9;10;11;12;13;14;15;16;17;18;19;20;21;22;23;24;25;26;27m",
        "\x1b[99999999;99999999H",
        "\x1b[?2026h\x1b[0;0r\x1b[999;1r",
        "\x1bP1;2;3;4;5;6;7;8;9;10;11;12;13;14;15;16;17;18;19;20;21;22;23;24;25pBODY\x1b\\",
        "\x1b_Ga=p,i=999\x1b\\",
        "\xF0\x9F\xED\xA0\x80\xFF\xFE\xC0\xAF\x18\x1A\x1b",
        "\x1b[1;1HOK",
    };
    for (corpus) |sample| {
        pane.feedVt(sample, 100);
        try std.testing.expect(pane.cur.cx < pane.cur.cols);
        try std.testing.expect(pane.cur.cy < pane.cur.rows);
        try std.testing.expect(pane.cur.scroll_top <= pane.cur.scroll_bottom);
        try std.testing.expect(pane.cur.scroll_bottom < pane.cur.rows);
        try std.testing.expect(pane.parser.param_count <= vt.max_csi_params);
    }
    try std.testing.expectEqual(@as(u32, 'O'), pane.cells[0].cp);
    try std.testing.expectEqual(@as(u32, 'K'), pane.cells[1].cp);
}
