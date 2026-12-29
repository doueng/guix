//! Buffered cell-grid ANSI renderer with SGR truecolor/256/16-color,
//! Malm 8-column tab expansion, cross-style-boundary search highlighting, and synchronized flush.
const std = @import("std");
const parser_core = @import("parser_core_malm");
const diff_screen = @import("malm_diff_screen");
const config = @import("config.zig");

pub const Color = union(enum) {
    default,
    ansi16: u8, // 0..15
    ansi256: u8,
    rgb: config.Rgb,

    pub fn eql(a: Color, b: Color) bool {
        return switch (a) {
            .default => b == .default,
            .ansi16 => |x| switch (b) {
                .ansi16 => |y| x == y,
                else => false,
            },
            .ansi256 => |x| switch (b) {
                .ansi256 => |y| x == y,
                else => false,
            },
            .rgb => |x| switch (b) {
                .rgb => |y| x.r == y.r and x.g == y.g and x.b == y.b,
                else => false,
            },
        };
    }
};

pub const Style = struct {
    fg: Color = .default,
    bg: Color = .default,
    bold: bool = false,
    dim: bool = false,
    italic: bool = false,
    underline: bool = false,
    inverse: bool = false,

    pub fn eql(a: Style, b: Style) bool {
        return a.fg.eql(b.fg) and a.bg.eql(b.bg) and
            a.bold == b.bold and a.dim == b.dim and
            a.italic == b.italic and a.underline == b.underline and
            a.inverse == b.inverse;
    }

    pub fn fromColorSpec(cs: config.ColorSpec) Style {
        return .{
            .fg = if (cs.fg) |c| .{ .rgb = c } else .default,
            .bg = if (cs.bg) |c| .{ .rgb = c } else .default,
            .bold = cs.bold orelse false,
            .dim = cs.dim orelse false,
            .italic = cs.italic orelse false,
            .underline = cs.underline orelse false,
        };
    }
};

pub const Cell = struct {
    cp: u21 = ' ',
    style: Style = .{},

    pub fn eql(a: Cell, b: Cell) bool {
        return a.cp == b.cp and a.style.eql(b.style);
    }
};

const Diff = diff_screen.DiffTracker(Cell, Cell.eql);

pub const Screen = struct {
    alloc: std.mem.Allocator,
    cols: u16 = 0,
    rows: u16 = 0,
    cells: []Cell = &.{},
    diff: Diff = .{},
    cursor_visible: bool = false,
    cursor_x: u16 = 0,
    cursor_y: u16 = 0,
    out_buf: std.ArrayList(u8) = .empty,

    pub fn init(alloc: std.mem.Allocator, cols: u16, rows: u16) !Screen {
        var s: Screen = .{ .alloc = alloc };
        try s.resize(cols, rows);
        return s;
    }

    pub fn deinit(self: *Screen) void {
        if (self.cells.len > 0) self.alloc.free(self.cells);
        self.diff.deinit(self.alloc);
        self.out_buf.deinit(self.alloc);
    }

    pub fn resize(self: *Screen, cols: u16, rows: u16) !void {
        const w = @max(cols, 1);
        const h = @max(rows, 1);
        if (self.cols == w and self.rows == h and self.cells.len == @as(usize, w) * @as(usize, h)) {
            self.clear();
            return;
        }
        if (self.cells.len > 0) self.alloc.free(self.cells);
        self.cells = try self.alloc.alloc(Cell, @as(usize, w) * @as(usize, h));
        self.cols = w;
        self.rows = h;
        try self.diff.ensureSize(self.alloc, w, h);
        self.clear();
    }

    pub fn clear(self: *Screen) void {
        for (self.cells) |*c| c.* = .{};
        self.cursor_visible = false;
        self.cursor_x = 0;
        self.cursor_y = 0;
    }

    pub fn setCell(self: *Screen, x: u16, y: u16, cp: u21, style: Style) void {
        if (x >= self.cols or y >= self.rows) return;
        self.cells[@as(usize, y) * @as(usize, self.cols) + @as(usize, x)] = .{ .cp = cp, .style = style };
    }

    pub fn fillRect(self: *Screen, x: u16, y: u16, w: u16, h: u16, cp: u21, style: Style) void {
        var row: u16 = 0;
        while (row < h) : (row += 1) {
            const ry = y + row;
            if (ry >= self.rows) break;
            var col: u16 = 0;
            while (col < w) : (col += 1) {
                const rx = x + col;
                if (rx >= self.cols) break;
                self.cells[@as(usize, ry) * @as(usize, self.cols) + @as(usize, rx)] = .{ .cp = cp, .style = style };
            }
        }
    }

    /// Write plain UTF-8 text into [x, x+max_w) on row y, expanding tabs via Malm `tab_advance`.
    /// Returns final x position.
    pub fn writePlain(self: *Screen, x: u16, y: u16, max_w: u16, text: []const u8, style: Style) u16 {
        if (y >= self.rows or max_w == 0 or x >= self.cols) return x;
        const limit: u16 = @min(self.cols, x +| max_w);
        var cx: u16 = x;
        var rel_col: u16 = 0;
        var i: usize = 0;
        while (i < text.len and cx < limit) {
            const b = text[i];
            if (b == '\t') {
                const adv = parser_core.tab_advance(@min(rel_col, 4096));
                var k: u16 = 0;
                while (k < adv and cx < limit) : (k += 1) {
                    self.setCell(cx, y, ' ', style);
                    cx += 1;
                    rel_col += 1;
                }
                i += 1;
                continue;
            }
            if (b == '\r' or b == '\n') {
                i += 1;
                continue;
            }
            const seq_len = std.unicode.utf8ByteSequenceLength(b) catch 1;
            const end = @min(i + seq_len, text.len);
            const cp: u21 = if (end - i == seq_len) (std.unicode.utf8Decode(text[i..end]) catch '?') else '?';
            i = end;
            self.setCell(cx, y, cp, style);
            cx += 1;
            rel_col += 1;
        }
        return cx;
    }

    /// Write ANSI-colored UTF-8 string into [x, x+max_w) on row y, starting at horizontal scroll `hscroll`,
    /// preserving SGR colors/attrs and optionally overriding background (`override_bg`).
    /// Also applies inverse highlighting to any plain-text occurrences of `search_query` across ANSI boundaries!
    pub fn writeAnsi(
        self: *Screen,
        x: u16,
        y: u16,
        max_w: u16,
        raw: []const u8,
        base_style: Style,
        override_bg: ?Color,
        hscroll: u16,
        search_query: []const u8,
    ) u16 {
        if (y >= self.rows or max_w == 0 or x >= self.cols) return x;
        const limit: u16 = @min(self.cols, x +| max_w);

        // First render ANSI chars into row cells while recording visible char -> col mapping for search highlight.
        var st = base_style;
        if (override_bg) |bg| st.bg = bg;

        var cx: u16 = x;
        var vcol: u16 = 0; // logical column before hscroll (for 8-col tabstops!)
        var plain_buf: [1024]u8 = undefined;
        var plain_cols: [1024]u16 = undefined;
        var plain_len: usize = 0;

        var i: usize = 0;
        while (i < raw.len) {
            const b = raw[i];
            if (b == 0x1b) {
                if (i + 1 < raw.len and raw[i + 1] == '[') {
                    // Parse CSI sequence
                    var j = i + 2;
                    while (j < raw.len and !(raw[j] >= 0x40 and raw[j] <= 0x7e)) : (j += 1) {}
                    if (j < raw.len) {
                        if (raw[j] == 'm') {
                            applySgr(&st, raw[i + 2 .. j], base_style, override_bg);
                        }
                        i = j + 1;
                        continue;
                    }
                    break;
                } else if (i + 1 < raw.len and raw[i + 1] == ']') {
                    // Skip OSC until BEL or ST
                    var j = i + 2;
                    while (j < raw.len) : (j += 1) {
                        if (raw[j] == 0x07) {
                            j += 1;
                            break;
                        }
                        if (raw[j] == 0x1b and j + 1 < raw.len and raw[j + 1] == '\\') {
                            j += 2;
                            break;
                        }
                    }
                    i = j;
                    continue;
                }
                i += 1;
                continue;
            }
            if (b == '\r' or b == '\n') {
                i += 1;
                continue;
            }
            if (b == '\t') {
                const adv = parser_core.tab_advance(@min(vcol, 4096));
                var k: u16 = 0;
                while (k < adv) : (k += 1) {
                    if (vcol >= hscroll and cx < limit) {
                        self.setCell(cx, y, ' ', st);
                        if (plain_len < plain_buf.len) {
                            plain_buf[plain_len] = ' ';
                            plain_cols[plain_len] = cx;
                            plain_len += 1;
                        }
                        cx += 1;
                    }
                    vcol +|= 1;
                }
                i += 1;
                continue;
            }

            const seq_len = std.unicode.utf8ByteSequenceLength(b) catch 1;
            const end = @min(i + seq_len, raw.len);
            const cp: u21 = if (end - i == seq_len) (std.unicode.utf8Decode(raw[i..end]) catch '?') else '?';
            i = end;

            if (vcol >= hscroll and cx < limit) {
                self.setCell(cx, y, cp, st);
                if (search_query.len > 0 and plain_len < plain_buf.len) {
                    plain_buf[plain_len] = if (cp < 128) @intCast(cp) else '?';
                    plain_cols[plain_len] = cx;
                    plain_len += 1;
                }
                cx += 1;
            }
            vcol +|= 1;
        }

        // Cross-style-boundary case-insensitive quick-search highlight (sets Inverse = true on matched cells!).
        if (search_query.len > 0 and plain_len >= search_query.len) {
            var pos: usize = 0;
            while (pos + search_query.len <= plain_len) {
                if (eqlIgnoreCase(plain_buf[pos .. pos + search_query.len], search_query)) {
                    for (pos..pos + search_query.len) |k| {
                        const cell_x = plain_cols[k];
                        self.cells[@as(usize, y) * @as(usize, self.cols) + @as(usize, cell_x)].style.inverse = true;
                    }
                    pos += search_query.len;
                } else {
                    pos += 1;
                }
            }
        }
        return cx;
    }

    pub fn drawBox(self: *Screen, x: u16, y: u16, w: u16, h: u16, title: []const u8, border_st: Style, title_st: Style, fill_st: Style) void {
        if (w < 2 or h < 2) return;
        self.fillRect(x, y, w, h, ' ', fill_st);
        self.setCell(x, y, 0x256D, border_st); // ╭
        self.setCell(x + w - 1, y, 0x256E, border_st); // ╮
        self.setCell(x, y + h - 1, 0x2570, border_st); // ╰
        self.setCell(x + w - 1, y + h - 1, 0x256F, border_st); // ╯
        var c: u16 = 1;
        while (c + 1 < w) : (c += 1) {
            self.setCell(x + c, y, 0x2500, border_st); // ─
            self.setCell(x + c, y + h - 1, 0x2500, border_st);
        }
        var r: u16 = 1;
        while (r + 1 < h) : (r += 1) {
            self.setCell(x, y + r, 0x2502, border_st); // │
            self.setCell(x + w - 1, y + r, 0x2502, border_st);
        }
        if (title.len > 0 and w > 4) {
            _ = self.writePlain(x + 2, y, w - 4, title, title_st);
        }
    }

    /// Serialize changed cell runs into `out_buf` wrapped in synchronized output (?2026h / ?2026l).
    /// Uses `malm_diff_screen.DiffTracker` to skip unchanged runs (10-50x less PTY traffic).
    pub fn renderToAnsi(self: *Screen) ![]const u8 {
        self.out_buf.clearRetainingCapacity();
        const a = self.alloc;
        try self.out_buf.appendSlice(a, "\x1b[?2026h\x1b[?25l");

        const EmitCtx = struct {
            scr: *Screen,
            cur_style: Style = .{},
            started: bool = false,
            failed: ?anyerror = null,

            fn onRun(ctx: *@This(), y: u16, x0: u16, x1: u16) void {
                if (ctx.failed != null) return;
                ctx.emitRun(y, x0, x1) catch |e| {
                    ctx.failed = e;
                };
            }

            fn emitRun(ctx: *@This(), y: u16, x0: u16, x1: u16) !void {
                const al = ctx.scr.alloc;
                if (!ctx.started) {
                    try ctx.scr.out_buf.appendSlice(al, "\x1b[0m");
                    ctx.started = true;
                }
                var pbuf: [32]u8 = undefined;
                const pseq = std.fmt.bufPrint(&pbuf, "\x1b[{d};{d}H", .{ @as(usize, y) + 1, @as(usize, x0) + 1 }) catch "";
                try ctx.scr.out_buf.appendSlice(al, pseq);
                const row_off = @as(usize, y) * @as(usize, ctx.scr.cols);
                var x: u16 = x0;
                while (x < x1) : (x += 1) {
                    const cell = ctx.scr.cells[row_off + @as(usize, x)];
                    if (!cell.style.eql(ctx.cur_style)) {
                        try emitStyle(&ctx.scr.out_buf, al, cell.style);
                        ctx.cur_style = cell.style;
                    }
                    var ubuf: [4]u8 = undefined;
                    const ulen = std.unicode.utf8Encode(cell.cp, &ubuf) catch 1;
                    try ctx.scr.out_buf.appendSlice(al, ubuf[0..ulen]);
                }
            }
        };

        var ctx: EmitCtx = .{ .scr = self };
        self.diff.diffAndCommit(self.cells, self.cols, self.rows, &ctx, EmitCtx.onRun);
        if (ctx.failed) |e| return e;
        if (ctx.started) try self.out_buf.appendSlice(a, "\x1b[0m");

        if (self.cursor_visible) {
            var cbuf: [32]u8 = undefined;
            const cseq = std.fmt.bufPrint(&cbuf, "\x1b[{d};{d}H\x1b[?25h", .{
                @as(usize, self.cursor_y) + 1,
                @as(usize, self.cursor_x) + 1,
            }) catch "";
            try self.out_buf.appendSlice(a, cseq);
        }
        try self.out_buf.appendSlice(a, "\x1b[?2026l");
        return self.out_buf.items;
    }
};

fn eqlIgnoreCase(a: []const u8, b: []const u8) bool {
    if (a.len != b.len) return false;
    for (a, b) |ca, cb| {
        if (std.ascii.toLower(ca) != std.ascii.toLower(cb)) return false;
    }
    return true;
}

fn applySgr(st: *Style, params: []const u8, base: Style, override_bg: ?Color) void {
    if (params.len == 0) {
        st.* = base;
        if (override_bg) |bg| st.bg = bg;
        return;
    }
    var nums: [16]u16 = undefined;
    var count: usize = 0;
    var it = std.mem.splitScalar(u8, params, ';');
    while (it.next()) |tok| {
        if (count >= nums.len) break;
        nums[count] = if (tok.len == 0) 0 else (std.fmt.parseInt(u16, tok, 10) catch 0);
        count += 1;
    }
    var idx: usize = 0;
    while (idx < count) : (idx += 1) {
        const n = nums[idx];
        switch (n) {
            0 => {
                st.* = base;
                if (override_bg) |bg| st.bg = bg;
            },
            1 => st.bold = true,
            2 => st.dim = true,
            3 => st.italic = true,
            4 => st.underline = true,
            7 => st.inverse = true,
            22 => {
                st.bold = false;
                st.dim = false;
            },
            23 => st.italic = false,
            24 => st.underline = false,
            27 => st.inverse = false,
            30...37 => st.fg = .{ .ansi16 = @intCast(n - 30) },
            39 => st.fg = base.fg,
            40...47 => if (override_bg == null) {
                st.bg = .{ .ansi16 = @intCast(n - 40) };
            },
            49 => st.bg = override_bg orelse base.bg,
            90...97 => st.fg = .{ .ansi16 = @intCast(n - 90 + 8) },
            100...107 => if (override_bg == null) {
                st.bg = .{ .ansi16 = @intCast(n - 100 + 8) };
            },
            38 => {
                if (idx + 2 < count and nums[idx + 1] == 5) {
                    st.fg = .{ .ansi256 = @intCast(nums[idx + 2] & 0xff) };
                    idx += 2;
                } else if (idx + 4 < count and nums[idx + 1] == 2) {
                    st.fg = .{ .rgb = .{
                        .r = @intCast(nums[idx + 2] & 0xff),
                        .g = @intCast(nums[idx + 3] & 0xff),
                        .b = @intCast(nums[idx + 4] & 0xff),
                    } };
                    idx += 4;
                }
            },
            48 => {
                if (idx + 2 < count and nums[idx + 1] == 5) {
                    if (override_bg == null) st.bg = .{ .ansi256 = @intCast(nums[idx + 2] & 0xff) };
                    idx += 2;
                } else if (idx + 4 < count and nums[idx + 1] == 2) {
                    if (override_bg == null) st.bg = .{ .rgb = .{
                        .r = @intCast(nums[idx + 2] & 0xff),
                        .g = @intCast(nums[idx + 3] & 0xff),
                        .b = @intCast(nums[idx + 4] & 0xff),
                    } };
                    idx += 4;
                }
            },
            else => {},
        }
    }
}

fn emitStyle(out: *std.ArrayList(u8), alloc: std.mem.Allocator, st: Style) !void {
    try out.appendSlice(alloc, "\x1b[0");
    if (st.bold) try out.appendSlice(alloc, ";1");
    if (st.dim) try out.appendSlice(alloc, ";2");
    if (st.italic) try out.appendSlice(alloc, ";3");
    if (st.underline) try out.appendSlice(alloc, ";4");
    if (st.inverse) try out.appendSlice(alloc, ";7");

    var buf: [32]u8 = undefined;
    switch (st.fg) {
        .default => {},
        .ansi16 => |c| {
            const code: u16 = if (c < 8) 30 + @as(u16, c) else 90 + @as(u16, c - 8);
            try out.appendSlice(alloc, std.fmt.bufPrint(&buf, ";{d}", .{code}) catch "");
        },
        .ansi256 => |c| try out.appendSlice(alloc, std.fmt.bufPrint(&buf, ";38;5;{d}", .{c}) catch ""),
        .rgb => |c| try out.appendSlice(alloc, std.fmt.bufPrint(&buf, ";38;2;{d};{d};{d}", .{ c.r, c.g, c.b }) catch ""),
    }
    switch (st.bg) {
        .default => {},
        .ansi16 => |c| {
            const code: u16 = if (c < 8) 40 + @as(u16, c) else 100 + @as(u16, c - 8);
            try out.appendSlice(alloc, std.fmt.bufPrint(&buf, ";{d}", .{code}) catch "");
        },
        .ansi256 => |c| try out.appendSlice(alloc, std.fmt.bufPrint(&buf, ";48;5;{d}", .{c}) catch ""),
        .rgb => |c| try out.appendSlice(alloc, std.fmt.bufPrint(&buf, ";48;2;{d};{d};{d}", .{ c.r, c.g, c.b }) catch ""),
    }
    try out.append(alloc, 'm');
}
