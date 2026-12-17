//! Dual-mode Kaj Pane:
//!   - `.pty_vt`: POSIX PTY + bounded 4 MiB drain + Z3-verified Malm VT500/UTF-8
//!     state machine (`vt.malm` -> `vt_malm.zig`) + DEC 2026 sync hold (1000 ms)
//!     + SGR 16/256/24-bit truecolor + scroll regions + alt screen + OSC 7501
//!     agent status + OSC 7577 verified resume publishing directly into a
//!     triple-buffered sealed SGTG v2 slab (zero C dependencies, zero libc).
//!   - `.native_sgtg2`: zero-copy SGTG v2 slab/wake_efd/input_fd received via
//!     SCM_RIGHTS from native `tern` or `skal` and forwarded straight to `segel`,
//!     while mapped read-only in `kaj` for hints, search, and phone delta-sync.
const std = @import("std");
const linux = std.os.linux;
const sgtg2 = @import("sgtg2");
const limits = @import("limits.zig");
const osc7577 = @import("osc7577.zig");
const vt = @import("vt_malm.zig");
const pty = @import("pty.zig");

/// Convert Malm VT ARGB (`0xAARRGGBB`) to SGTG v2 / segel RGBA (`0xAABBGGRR`, little-endian `[R,G,B,A]`).
pub fn argbToRgba(argb: u32) u32 {
    const a = (argb >> 24) & 0xFF;
    const r = (argb >> 16) & 0xFF;
    const g = (argb >> 8) & 0xFF;
    const b = argb & 0xFF;
    return (a << 24) | (b << 16) | (g << 8) | r;
}

/// Catppuccin Mocha defaults matching `desktop/configs/ghostty/{config,tokens.conf}`.
pub const mocha_bg_rgba: u32 = 0x8C2E1E1E; // #1e1e2e @ 55% alpha (frosted glass)
pub const mocha_bg_opaque_rgba: u32 = 0xFF2E1E1E; // #1e1e2e @ 100% alpha (for inverse/dim blend)
pub const mocha_fg_rgba: u32 = 0xFFF4D6CD; // #cdd6f4
pub const mocha_cursor_rgba: u32 = 0xFFF7A6CB; // #cba6f7
pub const mocha_sel_bg_rgba: u32 = 0xFF443231; // #313244 (selection-background)

/// Internal cell flags stored in `Pane.cells[i].attrs` (non-overlapping with `vt.attr_*` bits 0..7
/// and `sgtg2.ATTR_UNDERLINE_MASK` bits 8..10) and translated in `mapAttrsToSgtg2`.
pub const cell_attr_wide: u32 = 1 << 16;
pub const cell_attr_spacer: u32 = 1 << 17;

fn mapColorToSgtg2(argb: u32, is_bg: bool, dyn_fg: ?u32, dyn_bg: ?u32) u32 {
    if (argb == vt.default_bg) {
        if (dyn_bg) |db| {
            const rgba = argbToRgba(db);
            return if (is_bg) ((rgba & 0x00FFFFFF) | 0x8C000000) else rgba;
        }
        return if (is_bg) mocha_bg_rgba else mocha_bg_opaque_rgba;
    }
    if (argb == vt.default_fg) {
        if (dyn_fg) |df| return argbToRgba(df);
        return mocha_fg_rgba;
    }
    return argbToRgba(argb);
}

fn faintChannel(f: u32, b: u32) u32 {
    const ff: f32 = @floatFromInt(f);
    const bb: f32 = @floatFromInt(b);
    const v = @round(@sqrt((ff * ff + bb * bb) * 0.5));
    return @intFromFloat(std.math.clamp(v, 0.0, 255.0));
}

/// Blend SGR 2 (dim/faint) foreground 50% toward background in approximate linear light,
/// matching Ghostty / `brygga-panes` faint rendering.
pub fn blendFaintRgba(fg_rgba: u32, bg_rgba: u32) u32 {
    const r = faintChannel(fg_rgba & 0xFF, bg_rgba & 0xFF);
    const g = faintChannel((fg_rgba >> 8) & 0xFF, (bg_rgba >> 8) & 0xFF);
    const b = faintChannel((fg_rgba >> 16) & 0xFF, (bg_rgba >> 16) & 0xFF);
    const a = (fg_rgba >> 24) & 0xFF;
    return (a << 24) | (b << 16) | (g << 8) | r;
}

fn mapAttrsToSgtg2(vt_attrs: u32, custom_bg: bool) u32 {
    var out: u32 = 0;
    if ((vt_attrs & vt.attr_bold) != 0) out |= sgtg2.ATTR_BOLD;
    if ((vt_attrs & vt.attr_italic) != 0) out |= sgtg2.ATTR_ITALIC;
    if ((vt_attrs & vt.attr_strikethrough) != 0) out |= sgtg2.ATTR_STRIKETHROUGH;
    if ((vt_attrs & vt.attr_overline) != 0) out |= sgtg2.ATTR_OVERLINE;
    if ((vt_attrs & cell_attr_wide) != 0) out |= sgtg2.ATTR_WIDE;
    if ((vt_attrs & cell_attr_spacer) != 0) out |= sgtg2.ATTR_SPACER;
    const ul_style = (vt_attrs & sgtg2.ATTR_UNDERLINE_MASK) >> sgtg2.ATTR_UNDERLINE_SHIFT;
    if (ul_style != 0) {
        out |= (ul_style << sgtg2.ATTR_UNDERLINE_SHIFT);
    } else if ((vt_attrs & vt.attr_underline) != 0) {
        out |= (@as(u32, 1) << sgtg2.ATTR_UNDERLINE_SHIFT);
    }
    if (custom_bg) out |= sgtg2.ATTR_BG_CUSTOM;
    return out;
}

/// DEC Special Graphics (VT100 line-drawing) mapping for 0x5F..0x7E.
fn mapDecSpecialGraphics(cp: u32) u32 {
    return switch (cp) {
        0x5F => 0x00A0, // NBSP
        0x60 => 0x25C6, // ◆
        0x61 => 0x2592, // ▒
        0x62 => 0x2409, // ␉
        0x63 => 0x240C, // ␌
        0x64 => 0x240D, // ␍
        0x65 => 0x240A, // ␊
        0x66 => 0x00B0, // °
        0x67 => 0x00B1, // ±
        0x68 => 0x2424, // ␤
        0x69 => 0x240B, // ␋
        0x6A => 0x2518, // ┘
        0x6B => 0x2510, // ┐
        0x6C => 0x250C, // ┌
        0x6D => 0x2514, // └
        0x6E => 0x253C, // ┼
        0x6F => 0x23BA, // ⎺
        0x70 => 0x23BB, // ⎻
        0x71 => 0x2500, // ─
        0x72 => 0x23BC, // ⎼
        0x73 => 0x23BD, // ⎽
        0x74 => 0x251C, // ├
        0x75 => 0x2524, // ┤
        0x76 => 0x2534, // ┴
        0x77 => 0x252C, // ┬
        0x78 => 0x2502, // │
        0x79 => 0x2264, // ≤
        0x7A => 0x2265, // ≥
        0x7B => 0x03C0, // π
        0x7C => 0x2260, // ≠
        0x7D => 0x00A3, // £
        0x7E => 0x00B7, // ·
        else => cp,
    };
}

/// Unicode cell width: 0 (combining/zero-width), 2 (East Asian Wide / Emoji), or 1.
pub fn charWidth(cp: u32) u2 {
    if (cp == 0) return 0;
    if (cp < 0x20 or (cp >= 0x7F and cp < 0xA0)) return 0;
    if (cp < 0x0300) return 1;
    // Combining diacritical marks, variation selectors, ZWJ/ZWNJ, BOM
    if ((cp >= 0x0300 and cp <= 0x036F) or
        (cp >= 0x1AB0 and cp <= 0x1AFF) or
        (cp >= 0x1DC0 and cp <= 0x1DFF) or
        (cp >= 0x200B and cp <= 0x200F) or
        (cp >= 0x20D0 and cp <= 0x20FF) or
        (cp >= 0xFE00 and cp <= 0xFE0F) or
        (cp >= 0xFE20 and cp <= 0xFE2F) or
        cp == 0xFEFF or
        (cp >= 0xE0100 and cp <= 0xE01EF)) return 0;
    // East Asian Wide / Fullwidth / CJK / Emoji
    if ((cp >= 0x1100 and cp <= 0x115F) or
        cp == 0x2329 or cp == 0x232A or
        (cp >= 0x2E80 and cp <= 0x303E) or
        (cp >= 0x3040 and cp <= 0xA4CF) or
        (cp >= 0xAC00 and cp <= 0xD7A3) or
        (cp >= 0xF900 and cp <= 0xFAFF) or
        (cp >= 0xFE10 and cp <= 0xFE19) or
        (cp >= 0xFE30 and cp <= 0xFE6F) or
        (cp >= 0xFF00 and cp <= 0xFF60) or
        (cp >= 0xFFE0 and cp <= 0xFFE6) or
        (cp >= 0x1F300 and cp <= 0x1FAFF) or
        (cp >= 0x20000 and cp <= 0x3FFFD)) return 2;
    return 1;
}

fn parseHexByte(s: []const u8) ?u8 {
    if (s.len == 0) return null;
    if (s.len == 1) {
        const d = std.fmt.charToDigit(s[0], 16) catch return null;
        return d * 17;
    }
    const hi = std.fmt.charToDigit(s[0], 16) catch return null;
    const lo = std.fmt.charToDigit(s[1], 16) catch return null;
    return (hi << 4) | lo;
}

/// Parse X11/OSC color spec (`rgb:RR/GG/BB`, `rgb:RRRR/GGGG/BBBB`, or `#RRGGBB`) -> ARGB `0xFFRRGGBB`.
pub fn parseOscColor(spec: []const u8) ?u32 {
    if (std.mem.startsWith(u8, spec, "rgb:")) {
        const rest = spec[4..];
        const s1 = std.mem.indexOfScalar(u8, rest, '/') orelse return null;
        const after1 = rest[s1 + 1 ..];
        const s2 = std.mem.indexOfScalar(u8, after1, '/') orelse return null;
        const r = parseHexByte(rest[0..s1]) orelse return null;
        const g = parseHexByte(after1[0..s2]) orelse return null;
        const b = parseHexByte(after1[s2 + 1 ..]) orelse return null;
        return vt.pack_rgba(r, g, b);
    }
    if (spec.len == 7 and spec[0] == '#') {
        const r = parseHexByte(spec[1..3]) orelse return null;
        const g = parseHexByte(spec[3..5]) orelse return null;
        const b = parseHexByte(spec[5..7]) orelse return null;
        return vt.pack_rgba(r, g, b);
    }
    return null;
}

pub const Charset = enum(u8) {
    ascii = 0,
    dec_special = 1,
};

pub const SavedCursorState = struct {
    cx: u16 = 0,
    cy: u16 = 0,
    fg_rgba: u32 = vt.default_fg,
    bg_rgba: u32 = vt.default_bg,
    cur_attrs: u32 = 0,
    origin_mode: bool = false,
    auto_wrap: bool = true,
    g0: Charset = .ascii,
    g1: Charset = .ascii,
    gl_is_g1: bool = false,
};

const SCROLLBACK_LINES: usize = 4096;
const SCROLLBACK_MAX_COLS: usize = 256;

pub const AgentStatus = enum(u8) {
    idle = 0,
    working = 1,
    blocked = 2,
    done = 3,
};

pub const PaneMode = enum(u8) {
    pty_vt = 0,
    native_sgtg2 = 1,
};

pub const Pane = struct {
    used: bool = false,
    id: u32 = 0,
    mode: PaneMode = .pty_vt,
    pid: i32 = -1,
    pty_master_fd: i32 = -1,
    native_ctrl_fd: i32 = -1,

    // SGTG v2 shared memory & wake notification
    slab_fd: i32 = -1,
    wake_fd: i32 = -1,
    input_fd: i32 = -1,
    slab_rw: ?*sgtg2.Sgtg2Slab = null,
    slab_ro: ?*const sgtg2.Sgtg2Slab = null,
    writer: sgtg2.SlabWriter = undefined,

    // Verified Malm VT500 parser + cursor/scroll-region state
    parser: vt.VtParser = .{},
    cur: vt.TermCursor = .{},
    saved_main_cur: vt.TermCursor = .{},
    saved_state: SavedCursorState = .{},
    saved_main_state: SavedCursorState = .{},

    // Terminal modes, charsets, tabstops, and dynamic palette overrides
    g0_charset: Charset = .ascii,
    g1_charset: Charset = .ascii,
    gl_is_g1: bool = false,
    last_printed_cp: u32 = 0,
    mode_app_cursor: bool = false, // DECCKM ?1
    mode_mouse_mask: u8 = 0, // bit 0=?1000, bit 1=?1002, bit 2=?1003
    mode_mouse_sgr: bool = false, // ?1006
    mode_alt_scroll: bool = true, // ?1007 (alternate scroll mode, Ghostty default on)
    mode_bracketed_paste: bool = false, // ?2004
    mode_grapheme: bool = false, // ?2027
    mode_report_visibility: bool = false, // ?2033
    mode_inband_resize: bool = false, // ?2048
    tabstops: [16]u64 = @splat(0), // up to 1024 cols
    dyn_fg: ?u32 = null, // ARGB 0xFFRRGGBB override (OSC 10)
    dyn_bg: ?u32 = null, // ARGB 0xFFRRGGBB override (OSC 11)
    dyn_cursor: ?u32 = null, // ARGB 0xFFRRGGBB override (OSC 12)
    palette_override: [256]u32 = @splat(0), // non-zero = ARGB 0xFFRRGGBB override (OSC 4)

    // Terminal grid state (for .pty_vt mode)
    cols: u16 = 120,
    rows: u16 = 40,
    fg_rgba: u32 = vt.default_fg,
    bg_rgba: u32 = vt.default_bg,
    cur_attrs: u32 = 0,
    cursor_style: u8 = sgtg2.CURSOR_UNDERLINE,
    has_published: bool = false,
    last_pub_cx: u16 = 0,
    last_pub_cy: u16 = 0,
    last_pub_cursor_vis: bool = true,
    last_pub_cursor_style: u8 = sgtg2.CURSOR_UNDERLINE,
    last_pub_focused: bool = true,
    cells: []sgtg2.TermCell = &.{},
    alt_cells: []sgtg2.TermCell = &.{},
    dirty_rows: [8]u64 = @splat(0),
    full_dirty: bool = true,

    osc_buf: [limits.osc7577_max_bytes]u8 = @splat(0),
    osc_len: usize = 0,

    // Metadata, OSC 7501 status, OSC 7577 verified resume, & skal value store
    title_buf: [128]u8 = @splat(0),
    title_len: usize = 0,
    explicit_title: bool = false,
    cwd_buf: [512]u8 = @splat(0),
    cwd_len: usize = 0,
    agent_status: AgentStatus = .idle,
    osc7577_token: [43]u8 = @splat(0),
    resume_rec: osc7577.ResumeRecord = .{},
    last_value_edn: ?[]u8 = null,
    laptop_mapped: bool = true,
    focused: bool = true,
    wl_surface_id: u32 = 0,
    pad_x: u16 = 20,
    pad_y: u16 = 16,
    scale_120: u16 = 240,
    base_font_px: u16 = 25,
    cell_w: u16 = 15,
    cell_h: u16 = 34,
    asc: u16 = 26,

    // Tern pair metadata (T415): when pair_owner_id != 0, this pane is a bottom
    // glass window stacked under pair_owner_id (not its own tab in TabStrip).
    pair_owner_id: u32 = 0,
    pair_rows: u16 = 0,

    // Scrollback ring (allocated per pane; rows zeroed lazily on push)
    scrollback: ?[]sgtg2.TermCell = null,
    sb_cols: u16 = 0,
    sb_head: usize = 0,
    sb_count: usize = 0,
    scroll_offset: usize = 0,

    // Mouse text selection state (visible-viewport cell coordinates)
    sel_active: bool = false,
    sel_has_range: bool = false,
    sel_mode: u8 = 1, // 1=char, 2=word, 3=line
    sel_anchor_col: u16 = 0,
    sel_anchor_row: u16 = 0,
    sel_end_col: u16 = 0,
    sel_end_row: u16 = 0,

    pub fn initPtyVt(self: *Pane, gpa: std.mem.Allocator, id: u32, cols: u16, rows: u16) !void {
        const cur = vt.cursor_init(cols, rows);
        self.* = .{
            .used = true,
            .id = id,
            .mode = .pty_vt,
            .cur = cur,
            .saved_main_cur = cur,
            .cols = cur.cols,
            .rows = cur.rows,
        };
        osc7577.generateToken(&self.osc7577_token);
        const count = @min(@as(usize, cur.cols) * @as(usize, cur.rows), sgtg2.MAX_CELLS);
        self.cells = try gpa.alloc(sgtg2.TermCell, count);
        self.alt_cells = try gpa.alloc(sgtg2.TermCell, count);
        self.clearSlice(self.cells);
        self.clearSlice(self.alt_cells);

        self.slab_fd = try sgtg2.createSealedMemfd("kaj-pane", @sizeOf(sgtg2.Sgtg2Slab));
        self.wake_fd = try sgtg2.createWakeEventfd();
        self.slab_rw = try sgtg2.mmapSlabReadWrite(self.slab_fd);
        self.slab_ro = self.slab_rw;
        self.writer = sgtg2.SlabWriter.init(self.slab_rw.?, id);
        self.syncSlabMetrics();
        self.resetTabstops();
        self.setTitle("skal");
        self.explicit_title = false;
    }

    pub fn resetTabstops(self: *Pane) void {
        self.tabstops = @splat(0);
        var c: u16 = 8;
        while (c < self.cur.cols and c < 1024) : (c += 8) {
            self.setTabstop(c, true);
        }
    }

    fn setTabstop(self: *Pane, col: u16, on: bool) void {
        if (col >= 1024) return;
        const word = col >> 6;
        const bit = @as(u64, 1) << @intCast(col & 63);
        if (on) {
            self.tabstops[word] |= bit;
        } else {
            self.tabstops[word] &= ~bit;
        }
    }

    fn hasTabstop(self: *const Pane, col: u16) bool {
        if (col >= 1024) return false;
        return (self.tabstops[col >> 6] & (@as(u64, 1) << @intCast(col & 63))) != 0;
    }

    fn nextTabstop(self: *const Pane, start_col: u16) u16 {
        const max_c = self.cur.cols -| 1;
        var c = start_col + 1;
        while (c < max_c) : (c += 1) {
            if (self.hasTabstop(c)) return c;
        }
        return max_c;
    }

    fn prevTabstop(self: *const Pane, start_col: u16) u16 {
        if (start_col == 0) return 0;
        var c = start_col - 1;
        while (c > 0) : (c -= 1) {
            if (self.hasTabstop(c)) return c;
        }
        return 0;
    }

    pub fn paletteColor(self: *const Pane, idx: u8) u32 {
        if (self.palette_override[idx] != 0) return self.palette_override[idx];
        return vt.xterm_color256(idx);
    }

    fn saveCursorState(self: *Pane) void {
        vt.cursor_save(&self.cur);
        self.saved_state = .{
            .cx = self.cur.cx,
            .cy = self.cur.cy,
            .fg_rgba = self.fg_rgba,
            .bg_rgba = self.bg_rgba,
            .cur_attrs = self.cur_attrs,
            .origin_mode = self.cur.origin_mode,
            .auto_wrap = self.cur.auto_wrap,
            .g0 = self.g0_charset,
            .g1 = self.g1_charset,
            .gl_is_g1 = self.gl_is_g1,
        };
    }

    fn restoreCursorState(self: *Pane) void {
        self.cur.origin_mode = self.saved_state.origin_mode;
        self.cur.auto_wrap = self.saved_state.auto_wrap;
        self.cur.cx = @min(self.saved_state.cx, self.cur.cols -| 1);
        self.cur.cy = @min(self.saved_state.cy, self.cur.rows -| 1);
        self.cur.pending_wrap = false;
        self.fg_rgba = self.saved_state.fg_rgba;
        self.bg_rgba = self.saved_state.bg_rgba;
        self.cur_attrs = self.saved_state.cur_attrs;
        self.g0_charset = self.saved_state.g0;
        self.g1_charset = self.saved_state.g1;
        self.gl_is_g1 = self.saved_state.gl_is_g1;
    }

    fn softReset(self: *Pane) void {
        self.cur.origin_mode = false;
        self.cur.auto_wrap = true;
        self.cur.cursor_visible = true;
        self.cur.scroll_top = 0;
        self.cur.scroll_bottom = self.cur.rows -| 1;
        self.cur.pending_wrap = false;
        self.fg_rgba = vt.default_fg;
        self.bg_rgba = vt.default_bg;
        self.cur_attrs = 0;
        self.g0_charset = .ascii;
        self.g1_charset = .ascii;
        self.gl_is_g1 = false;
        self.mode_app_cursor = false;
        self.saved_state = .{};
        self.full_dirty = true;
    }

    fn syncSlabMetrics(self: *Pane) void {
        const sl = self.slab_rw orelse return;
        sl.hdr.base_font_px = self.base_font_px;
        sl.hdr.cell_w = self.cell_w;
        sl.hdr.cell_h = self.cell_h;
        sl.hdr.asc = self.asc;
        sl.hdr.scale_num = self.scale_120;
        sl.hdr.scale_den = 120;
        sl.hdr.ul_pos = @min(self.asc + @max(self.base_font_px / 10, 2), self.cell_h -| 1);
        sl.hdr.ul_th = @max(self.base_font_px / 14, 2);
        sl.hdr.st_pos = (self.asc * 2) / 3;
        sl.hdr.st_th = @max(self.base_font_px / 14, 2);
    }

    pub fn spawnPty(self: *Pane, cwd: []const u8, argv_in: []const []const u8) !void {
        if (cwd.len > 0) {
            const cn = @min(cwd.len, self.cwd_buf.len);
            @memcpy(self.cwd_buf[0..cn], cwd[0..cn]);
            self.cwd_len = cn;
        }
        const res = try pty.spawnPty(self.cols, self.rows, cwd, argv_in, self.id, &self.osc7577_token);
        self.pty_master_fd = res.master_fd;
        self.pid = res.child_pid;
    }

    /// Non-blocking drain of PTY master output into the Z3-verified Malm VT500 engine.
    /// Returns true if bytes were read, false on WouldBlock; sets `eof` if PTY closed.
    pub fn drainPty(self: *Pane, now_ms: i64, eof: *bool) bool {
        eof.* = false;
        if (self.pty_master_fd < 0) return false;
        var buf: [16384]u8 = undefined;
        var total: usize = 0;
        while (total < limits.drain_max_bytes) {
            const rc = linux.read(self.pty_master_fd, &buf, buf.len);
            const s: isize = @bitCast(rc);
            if (s > 0) {
                const n: usize = @intCast(s);
                self.feedVt(buf[0..n], now_ms);
                total += n;
            } else if (s == 0) {
                eof.* = true;
                break;
            } else {
                const e = linux.errno(rc);
                if (e == .INTR) continue;
                if (e == .AGAIN) break;
                eof.* = true;
                break;
            }
        }
        return total > 0;
    }

    pub fn modeMouseTrack(self: *const Pane) bool {
        return self.mode_mouse_mask != 0;
    }

    /// Logical pixel height for a Tern pair pane requesting `rows` visible rows
    /// (matched to `resizeFromPixels` so the bottom window gets at least `rows` rows).
    pub fn pairLogicalPx(self: *const Pane, rows: u16) u32 {
        const r: u32 = @max(@as(u32, rows), 2);
        const sc: u32 = @max(@as(u32, self.scale_120), 60);
        const phys_need: u32 = r * @as(u32, self.cell_h) + 2 * @as(u32, self.pad_y);
        const logical_px: u32 = (phys_need * 120 + sc - 1) / sc + 2;
        return std.math.clamp(logical_px, 48, 800);
    }

    pub fn writeInput(self: *Pane, bytes: []const u8) void {
        self.clearSelection();
        if (self.scroll_offset > 0) {
            self.scroll_offset = 0;
            self.full_dirty = true;
        }
        if (self.pty_master_fd >= 0) pty.writeAll(self.pty_master_fd, bytes);
    }

    /// Paste clipboard text atomically: normalizes CR/LF -> CR, strips embedded `\x1b[201~`
    /// end-of-paste spoofing, and wraps in DEC ?2004 bracketed paste (`\x1b[200~`...`\x1b[201~`)
    /// when active so shells/TUIs (`skal`, `tern`, `bash`, `pi`) insert the entire paste at once.
    pub fn pasteInput(self: *Pane, bytes: []const u8) void {
        if (bytes.len == 0) return;
        self.clearSelection();
        if (self.scroll_offset > 0) {
            self.scroll_offset = 0;
            self.full_dirty = true;
        }
        if (self.pty_master_fd < 0) return;

        var buf: [65536]u8 = undefined;
        var pos: usize = 0;
        const bp_start = "\x1b[200~";
        const bp_end = "\x1b[201~";
        const reserve_end: usize = if (self.mode_bracketed_paste) bp_end.len else 0;
        if (self.mode_bracketed_paste) {
            @memcpy(buf[0..bp_start.len], bp_start);
            pos = bp_start.len;
        }

        const cap = buf.len - reserve_end;
        var i: usize = 0;
        while (i < bytes.len and pos < cap) {
            // Strip any embedded bracketed-paste end marker `\x1b[201~`
            if (self.mode_bracketed_paste and i + bp_end.len <= bytes.len and std.mem.eql(u8, bytes[i .. i + bp_end.len], bp_end)) {
                i += bp_end.len;
                continue;
            }
            const c = bytes[i];
            if (c == '\r') {
                buf[pos] = '\r';
                pos += 1;
                if (i + 1 < bytes.len and bytes[i + 1] == '\n') i += 2 else i += 1;
            } else if (c == '\n') {
                buf[pos] = '\r';
                pos += 1;
                i += 1;
            } else {
                buf[pos] = c;
                pos += 1;
                i += 1;
            }
        }

        if (self.mode_bracketed_paste) {
            @memcpy(buf[pos .. pos + bp_end.len], bp_end);
            pos += bp_end.len;
        }
        pty.writeAll(self.pty_master_fd, buf[0..pos]);
    }

    /// Route vertical pointer scroll (`lines > 0` = up into history, `lines < 0` = down):
    /// - Mouse-tracking apps (?1000/?1002/?1003): send SGR/X10 wheel events.
    /// - Alt-screen apps with ?1007 (default on): send Up/Down arrow keys (`tern`, `less`, `jjui`).
    /// - Primary screen: scroll the scrollback viewport.
    pub fn handleWheel(self: *Pane, lines: i32, x_256: i32, y_256: i32) void {
        if (lines == 0) return;
        const up = lines > 0;
        const steps: usize = @min(@as(usize, @intCast(@abs(lines))), 16);
        if (self.modeMouseTrack() and self.pty_master_fd >= 0) {
            const cell = self.pixelToCell(x_256, y_256);
            const col1 = @as(u32, cell.col) + 1;
            const row1 = @as(u32, cell.row) + 1;
            var out: [512]u8 = undefined;
            var pos: usize = 0;
            for (0..steps) |_| {
                if (self.mode_mouse_sgr) {
                    const btn: u32 = if (up) 64 else 65;
                    if (std.fmt.bufPrint(out[pos..], "\x1b[<{d};{d};{d}M", .{ btn, col1, row1 })) |s| {
                        pos += s.len;
                    } else |_| break;
                } else {
                    const cx: u8 = @intCast(@min(col1, 223) + 32);
                    const cy: u8 = @intCast(@min(row1, 223) + 32);
                    const cb: u8 = if (up) (64 + 32) else (65 + 32);
                    if (pos + 6 <= out.len) {
                        @memcpy(out[pos .. pos + 6], &[_]u8{ 0x1b, '[', 'M', cb, cx, cy });
                        pos += 6;
                    }
                }
            }
            if (pos > 0) pty.writeAll(self.pty_master_fd, out[0..pos]);
            return;
        }
        if (self.cur.alt_screen and self.mode_alt_scroll and self.pty_master_fd >= 0) {
            const seq: []const u8 = if (up)
                (if (self.mode_app_cursor) "\x1bOA" else "\x1b[A")
            else
                (if (self.mode_app_cursor) "\x1bOB" else "\x1b[B");
            var out: [64]u8 = undefined;
            var pos: usize = 0;
            for (0..steps) |_| {
                if (pos + seq.len > out.len) break;
                @memcpy(out[pos .. pos + seq.len], seq);
                pos += seq.len;
            }
            if (pos > 0) pty.writeAll(self.pty_master_fd, out[0..pos]);
            return;
        }
        self.scrollBy(lines);
    }

    /// Extract visible screen (plus up to `extra_scrollback` trailing scrollback rows on primary screen)
    /// as plain UTF-8 lines with trailing spaces and blank bottom rows trimmed (for `kaj ctl read`).
    pub fn readPlainText(self: *const Pane, extra_scrollback: usize, out_buf: []u8) usize {
        const cols: usize = self.cur.cols;
        const rows: usize = self.cur.rows;
        const grid = if (self.cur.alt_screen and self.alt_cells.len == self.cells.len) self.alt_cells else self.cells;
        const sb_take: usize = if (self.cur.alt_screen or self.scrollback == null) 0 else @min(extra_scrollback, self.sb_count);

        var last_vis_row: ?usize = null;
        for (0..rows) |r| {
            for (0..cols) |c| {
                const idx = r * cols + c;
                if (idx < grid.len and grid[idx].cp != 0 and grid[idx].cp != ' ') {
                    last_vis_row = r;
                    break;
                }
            }
        }
        const vis_rows_to_emit: usize = if (last_vis_row) |lr| lr + 1 else 0;
        const total_rows = sb_take + vis_rows_to_emit;
        var pos: usize = 0;
        for (0..total_rows) |ri| {
            if (ri > 0 and pos < out_buf.len) {
                out_buf[pos] = '\n';
                pos += 1;
            }
            const row_slice: []const sgtg2.TermCell = if (ri < sb_take) blk: {
                const sb = self.scrollback.?;
                const dist = sb_take - ri;
                const sb_idx = (self.sb_head + SCROLLBACK_LINES - dist) % SCROLLBACK_LINES;
                break :blk sb[sb_idx * SCROLLBACK_MAX_COLS .. sb_idx * SCROLLBACK_MAX_COLS + @min(cols, SCROLLBACK_MAX_COLS)];
            } else blk: {
                const vr = ri - sb_take;
                const start = vr * cols;
                if (start >= grid.len) break :blk &.{};
                break :blk grid[start..@min(start + cols, grid.len)];
            };
            var last_col: ?usize = null;
            for (row_slice, 0..) |cell, c| {
                if (cell.cp != 0 and cell.cp != ' ') last_col = c;
            }
            const end_c = last_col orelse continue;
            for (0..end_c + 1) |c| {
                const cell = row_slice[c];
                if ((cell.attrs & cell_attr_spacer) != 0) continue;
                var cp: u21 = if (cell.cp == 0) ' ' else @intCast(@min(cell.cp, 0x10FFFF));
                if (cp >= 0xD800 and cp <= 0xDFFF) cp = ' ';
                var u8_tmp: [4]u8 = undefined;
                const n = std.unicode.utf8Encode(cp, &u8_tmp) catch 0;
                if (n > 0 and pos + n <= out_buf.len) {
                    @memcpy(out_buf[pos .. pos + n], u8_tmp[0..n]);
                    pos += n;
                }
            }
        }
        if (pos < out_buf.len and total_rows > 0) {
            out_buf[pos] = '\n';
            pos += 1;
        }
        return pos;
    }

    pub fn setFocused(self: *Pane, f: bool) void {
        self.focused = f;
    }

    pub fn scrollBy(self: *Pane, lines: i32) void {
        if (self.cur.alt_screen or self.sb_count == 0) return;
        const cur_off: i64 = @intCast(self.scroll_offset);
        const next_off = std.math.clamp(cur_off + lines, 0, @as(i64, @intCast(self.sb_count)));
        const next_u: usize = @intCast(next_off);
        if (next_u != self.scroll_offset) {
            self.clearSelection();
            self.scroll_offset = next_u;
            self.full_dirty = true;
        }
    }

    pub const SelRange = struct { r0: u16, c0: u16, r1: u16, c1: u16 };

    pub fn normalizedSelection(self: *const Pane) ?SelRange {
        if (!self.sel_has_range) return null;
        if (self.sel_anchor_row < self.sel_end_row or
            (self.sel_anchor_row == self.sel_end_row and self.sel_anchor_col <= self.sel_end_col))
        {
            return .{
                .r0 = self.sel_anchor_row,
                .c0 = self.sel_anchor_col,
                .r1 = self.sel_end_row,
                .c1 = self.sel_end_col,
            };
        }
        return .{
            .r0 = self.sel_end_row,
            .c0 = self.sel_end_col,
            .r1 = self.sel_anchor_row,
            .c1 = self.sel_anchor_col,
        };
    }

    pub fn isSelected(self: *const Pane, row: usize, col: usize) bool {
        const sr = self.normalizedSelection() orelse return false;
        if (row < sr.r0 or row > sr.r1) return false;
        if (sr.r0 == sr.r1) return col >= sr.c0 and col <= sr.c1;
        if (row == sr.r0) return col >= sr.c0;
        if (row == sr.r1) return col <= sr.c1;
        return true;
    }

    fn markSelectionRowsDirty(self: *Pane) void {
        if (self.normalizedSelection()) |sr| {
            var r: usize = sr.r0;
            while (r <= sr.r1 and r < self.rows) : (r += 1) {
                self.markRowDirty(r);
            }
        }
    }

    pub fn clearSelection(self: *Pane) void {
        if (!self.sel_active and !self.sel_has_range) return;
        self.markSelectionRowsDirty();
        self.sel_active = false;
        self.sel_has_range = false;
    }

    pub fn pixelToCell(self: *const Pane, x_256: i32, y_256: i32) struct { col: u16, row: u16 } {
        const phys_x = @divTrunc(@as(i64, x_256) * @as(i64, self.scale_120), 256 * 120);
        const phys_y = @divTrunc(@as(i64, y_256) * @as(i64, self.scale_120), 256 * 120);
        const rel_x = @max(phys_x - @as(i64, self.pad_x), 0);
        const rel_y = @max(phys_y - @as(i64, self.pad_y), 0);
        const cw: i64 = @max(@as(i64, self.cell_w), 1);
        const ch: i64 = @max(@as(i64, self.cell_h), 1);
        const col: u16 = @intCast(@min(@divTrunc(rel_x, cw), @as(i64, self.cols -| 1)));
        const row: u16 = @intCast(@min(@divTrunc(rel_y, ch), @as(i64, self.rows -| 1)));
        return .{ .col = col, .row = row };
    }

    fn visibleCellAt(self: *const Pane, row: usize, col: usize) sgtg2.TermCell {
        const c_usize: usize = self.cur.cols;
        if (row >= self.cur.rows or col >= c_usize) return self.blankCell();
        const sb_off = if (self.cur.alt_screen or self.scrollback == null) 0 else @min(self.scroll_offset, self.sb_count);
        if (sb_off > 0 and row < sb_off) {
            const sb = self.scrollback orelse return self.blankCell();
            const dist_from_head = sb_off - row;
            const sb_idx = (self.sb_head + SCROLLBACK_LINES - dist_from_head) % SCROLLBACK_LINES;
            if (col < SCROLLBACK_MAX_COLS) return sb[sb_idx * SCROLLBACK_MAX_COLS + col];
            return self.blankCell();
        }
        const grid = if (self.cur.alt_screen and self.alt_cells.len == self.cells.len) self.alt_cells else self.cells;
        const idx = (row - sb_off) * c_usize + col;
        if (idx < grid.len) return grid[idx];
        return self.blankCell();
    }

    fn isWordChar(cp: u32) bool {
        if (cp == 0 or cp == ' ' or cp == '\t') return false;
        if ((cp >= 'a' and cp <= 'z') or (cp >= 'A' and cp <= 'Z') or (cp >= '0' and cp <= '9')) return true;
        if (cp >= 0x80) return true;
        return switch (cp) {
            '_', '-', '.', '/', ':', '~', '@', '+', '%', '=', '?', '&' => true,
            else => false,
        };
    }

    fn wordBounds(self: *const Pane, row: u16, col: u16) struct { start: u16, end: u16 } {
        const c0 = self.visibleCellAt(row, col).cp;
        const cls_space = (c0 == 0 or c0 == ' ');
        const cls_word = isWordChar(c0);
        var s: u16 = col;
        var e: u16 = col;
        if (cls_word or cls_space) {
            while (s > 0) {
                const cp = self.visibleCellAt(row, s - 1).cp;
                if (cls_word and !isWordChar(cp)) break;
                if (cls_space and cp != 0 and cp != ' ') break;
                s -= 1;
            }
            while (e + 1 < self.cols) {
                const cp = self.visibleCellAt(row, e + 1).cp;
                if (cls_word and !isWordChar(cp)) break;
                if (cls_space and cp != 0 and cp != ' ') break;
                e += 1;
            }
        }
        return .{ .start = s, .end = e };
    }

    pub fn selectionBegin(self: *Pane, x_256: i32, y_256: i32, clicks: u8) void {
        self.markSelectionRowsDirty();
        const pos = self.pixelToCell(x_256, y_256);
        self.sel_mode = if (clicks >= 3) 3 else if (clicks == 2) 2 else 1;
        self.sel_active = true;
        if (self.sel_mode == 3) {
            self.sel_anchor_col = 0;
            self.sel_anchor_row = pos.row;
            self.sel_end_col = self.cols -| 1;
            self.sel_end_row = pos.row;
            self.sel_has_range = true;
        } else if (self.sel_mode == 2) {
            const wb = self.wordBounds(pos.row, pos.col);
            self.sel_anchor_col = wb.start;
            self.sel_anchor_row = pos.row;
            self.sel_end_col = wb.end;
            self.sel_end_row = pos.row;
            self.sel_has_range = true;
        } else {
            self.sel_anchor_col = pos.col;
            self.sel_anchor_row = pos.row;
            self.sel_end_col = pos.col;
            self.sel_end_row = pos.row;
            self.sel_has_range = false;
        }
        self.markSelectionRowsDirty();
    }

    pub fn selectionDrag(self: *Pane, x_256: i32, y_256: i32) void {
        if (!self.sel_active) return;
        const pos = self.pixelToCell(x_256, y_256);
        self.markSelectionRowsDirty();
        if (self.sel_mode == 3) {
            if (pos.row >= self.sel_anchor_row) {
                self.sel_anchor_col = 0;
                self.sel_end_col = self.cols -| 1;
            } else {
                self.sel_anchor_col = self.cols -| 1;
                self.sel_end_col = 0;
            }
            self.sel_end_row = pos.row;
            self.sel_has_range = true;
        } else if (self.sel_mode == 2) {
            const wb = self.wordBounds(pos.row, pos.col);
            const forward = (pos.row > self.sel_anchor_row) or (pos.row == self.sel_anchor_row and pos.col >= self.sel_anchor_col);
            self.sel_end_row = pos.row;
            self.sel_end_col = if (forward) wb.end else wb.start;
            self.sel_has_range = true;
        } else {
            if (pos.col != self.sel_anchor_col or pos.row != self.sel_anchor_row) {
                self.sel_has_range = true;
            }
            self.sel_end_col = pos.col;
            self.sel_end_row = pos.row;
        }
        self.markSelectionRowsDirty();
    }

    pub fn selectionRelease(self: *Pane) void {
        self.sel_active = false;
    }

    /// Extract the currently selected text into `out_buf` as UTF-8, trimming trailing spaces per line.
    pub fn extractSelection(self: *const Pane, out_buf: []u8) usize {
        const sr = self.normalizedSelection() orelse return 0;
        var pos: usize = 0;
        var r: usize = sr.r0;
        while (r <= sr.r1 and r < self.cur.rows) : (r += 1) {
            if (r > sr.r0) {
                if (pos < out_buf.len) {
                    out_buf[pos] = '\n';
                    pos += 1;
                }
            }
            const c_start: usize = if (r == sr.r0) sr.c0 else 0;
            const c_end_raw: usize = if (r == sr.r1) sr.c1 else (self.cur.cols -| 1);
            const c_end: usize = @min(c_end_raw, self.cur.cols -| 1);
            if (c_start > c_end) continue;

            // Trim trailing blanks on each selected line (matches clipboard-trim-trailing-spaces)
            var last_non_blank: ?usize = null;
            var c: usize = c_start;
            while (c <= c_end) : (c += 1) {
                const cell = self.visibleCellAt(r, c);
                if (cell.cp != 0 and cell.cp != ' ') last_non_blank = c;
            }
            const emit_end = last_non_blank orelse continue;
            c = c_start;
            while (c <= emit_end) : (c += 1) {
                const cell = self.visibleCellAt(r, c);
                if ((cell.attrs & cell_attr_spacer) != 0) continue;
                var cp: u21 = if (cell.cp == 0) ' ' else @intCast(@min(cell.cp, 0x10FFFF));
                if (cp >= 0xD800 and cp <= 0xDFFF) cp = ' ';
                var u8_tmp: [4]u8 = undefined;
                const n = std.unicode.utf8Encode(cp, &u8_tmp) catch 0;
                if (n > 0 and pos + n <= out_buf.len) {
                    @memcpy(out_buf[pos .. pos + n], u8_tmp[0..n]);
                    pos += n;
                }
            }
        }
        return pos;
    }

    /// Resize grid and PTY from Wayland logical dimensions + fractional scale (scale_120).
    pub fn resizeFromPixels(self: *Pane, gpa: std.mem.Allocator, logical_w: u32, logical_h: u32, scale_120: u32) !void {
        const sc: u32 = std.math.clamp(scale_120, 60, 600);
        // 9.375 pt * 4/3 = 12.5 logical px -> scale by sc/120 (25 px at 2x Retina)
        const font_px: u16 = @intCast(std.math.clamp((125 * sc + 600) / 1200, 10, 64));
        const cell_w: u16 = @intCast(@max((@as(u32, font_px) * 60 + 50) / 100, 6));
        const cell_h: u16 = @intCast(@max((@as(u32, font_px) * 136 + 50) / 100, 12));
        const asc: u16 = @intCast(@max((@as(u32, font_px) * 104 + 50) / 100, 8));
        const pad_x: u16 = @intCast((10 * sc + 60) / 120);
        const pad_y: u16 = @intCast((8 * sc + 60) / 120);

        const phys_w: u32 = (logical_w * sc + 60) / 120;
        const phys_h: u32 = (logical_h * sc + 60) / 120;
        const avail_w: u32 = if (phys_w > 2 * @as(u32, pad_x)) phys_w - 2 * @as(u32, pad_x) else cell_w;
        const avail_h: u32 = if (phys_h > 2 * @as(u32, pad_y)) phys_h - 2 * @as(u32, pad_y) else cell_h;

        const new_cols: u16 = @intCast(std.math.clamp(avail_w / cell_w, 8, 256));
        const new_rows: u16 = @intCast(std.math.clamp(avail_h / cell_h, 4, sgtg2.MAX_ROWS));

        const prev_phys_w: u32 = if (self.slab_rw) |sl| sl.hdr.phys_w else 0;
        const prev_phys_h: u32 = if (self.slab_rw) |sl| sl.hdr.phys_h else 0;
        const changed = (self.scale_120 != @as(u16, @intCast(sc))) or
            (prev_phys_w != phys_w) or (prev_phys_h != phys_h) or
            (new_cols != self.cols) or (new_rows != self.rows);

        self.scale_120 = @intCast(sc);
        self.base_font_px = font_px;
        self.cell_w = cell_w;
        self.cell_h = cell_h;
        self.asc = asc;
        self.pad_x = pad_x;
        self.pad_y = pad_y;
        self.syncSlabMetrics();
        if (self.slab_rw) |sl| {
            sl.hdr.phys_w = phys_w;
            sl.hdr.phys_h = phys_h;
        }

        if (new_cols != self.cols or new_rows != self.rows) {
            const new_count = @min(@as(usize, new_cols) * @as(usize, new_rows), sgtg2.MAX_CELLS);
            const new_cells = try gpa.alloc(sgtg2.TermCell, new_count);
            errdefer gpa.free(new_cells);
            const new_alt = try gpa.alloc(sgtg2.TermCell, new_count);
            errdefer gpa.free(new_alt);
            self.clearSlice(new_cells);
            self.clearSlice(new_alt);

            const copy_rows = @min(@as(usize, self.rows), @as(usize, new_rows));
            const copy_cols = @min(@as(usize, self.cols), @as(usize, new_cols));
            for (0..copy_rows) |r| {
                const old_off = r * @as(usize, self.cols);
                const new_off = r * @as(usize, new_cols);
                if (old_off + copy_cols <= self.cells.len and new_off + copy_cols <= new_cells.len) {
                    @memcpy(new_cells[new_off .. new_off + copy_cols], self.cells[old_off .. old_off + copy_cols]);
                }
                if (old_off + copy_cols <= self.alt_cells.len and new_off + copy_cols <= new_alt.len) {
                    @memcpy(new_alt[new_off .. new_off + copy_cols], self.alt_cells[old_off .. old_off + copy_cols]);
                }
            }
            if (self.cells.len > 0) gpa.free(self.cells);
            if (self.alt_cells.len > 0) gpa.free(self.alt_cells);
            self.cells = new_cells;
            self.alt_cells = new_alt;
            self.cols = new_cols;
            self.rows = new_rows;
            self.sel_active = false;
            self.sel_has_range = false;
            vt.cursor_resize(&self.cur, new_cols, new_rows);
            vt.cursor_resize(&self.saved_main_cur, new_cols, new_rows);
            self.resetTabstops();
            pty.setWinsize(self.pty_master_fd, new_cols, new_rows, @intCast(@min(phys_w, 65535)), @intCast(@min(phys_h, 65535)));
            if (self.mode_inband_resize) {
                var rbuf: [64]u8 = undefined;
                if (std.fmt.bufPrint(&rbuf, "\x1b[48;{d};{d};{d};{d}t", .{ new_rows, new_cols, phys_h, phys_w })) |s| {
                    self.writeReply(s);
                } else |_| {}
            }
        } else {
            // Ghostty conformance: resize clears DEC 2026 sync hold even on unchanged cell dimensions
            self.cur.sync_hold = false;
        }
        if (changed) self.full_dirty = true;
    }

    /// Refresh tab title from foreground process (`/proc/<pgrp>/comm`) and cwd from `/proc/<pgrp>/cwd`.
    /// Returns true if title changed.
    pub fn refreshProcessMeta(self: *Pane) bool {
        var cwd_tmp: [512]u8 = undefined;
        if (pty.readProcessCwd(self.pty_master_fd, self.pid, &cwd_tmp)) |c| {
            const cn = @min(c.len, self.cwd_buf.len);
            @memcpy(self.cwd_buf[0..cn], c[0..cn]);
            self.cwd_len = cn;
        }
        if (self.explicit_title) return false;
        var comm_tmp: [64]u8 = undefined;
        if (pty.foregroundComm(self.pty_master_fd, &comm_tmp)) |comm| {
            if (comm.len > 0 and !std.mem.eql(u8, self.title(), comm)) {
                self.setTitle(comm);
                self.explicit_title = false;
                return true;
            }
        }
        return false;
    }

    pub fn pollExited(self: *Pane) bool {
        return pty.pollExited(self.pid);
    }

    fn blankCell(self: *const Pane) sgtg2.TermCell {
        return .{ .cp = ' ', .fg_rgba = self.fg_rgba, .bg_rgba = self.bg_rgba, .attrs = 0 };
    }

    fn clearSlice(self: *const Pane, slice: []sgtg2.TermCell) void {
        const blank = self.blankCell();
        for (slice) |*cell| cell.* = blank;
    }

    fn activeCells(self: *Pane) []sgtg2.TermCell {
        return if (self.cur.alt_screen and self.alt_cells.len == self.cells.len) self.alt_cells else self.cells;
    }

    /// Attach a native SGTG v2 child (tern/skal) using the exact fds it sent via SCM_RIGHTS (zero copy).
    pub fn bindNativeSgtg2(self: *Pane, slab_fd: i32, wake_fd: i32, input_fd: i32) !void {
        const ro = try sgtg2.mmapSlabReadOnly(slab_fd);
        if (self.slab_rw) |s| sgtg2.munmapSlab(s);
        if (self.slab_fd >= 0) _ = linux.close(self.slab_fd);
        if (self.wake_fd >= 0) _ = linux.close(self.wake_fd);
        if (self.input_fd >= 0) _ = linux.close(self.input_fd);

        self.mode = .native_sgtg2;
        self.slab_fd = slab_fd;
        self.wake_fd = wake_fd;
        self.input_fd = input_fd;
        self.slab_rw = null;
        self.slab_ro = ro;
    }

    pub fn deinit(self: *Pane, gpa: std.mem.Allocator) void {
        if (self.pid > 0) pty.sendHup(self.pid);
        if (self.cells.len > 0) gpa.free(self.cells);
        if (self.alt_cells.len > 0) gpa.free(self.alt_cells);
        if (self.scrollback) |sb| gpa.free(sb);
        if (self.last_value_edn) |v| gpa.free(v);
        if (self.slab_rw) |s| {
            sgtg2.munmapSlab(s);
        } else if (self.slab_ro) |s| {
            sgtg2.munmapSlab(s);
        }
        if (self.slab_fd >= 0) _ = linux.close(self.slab_fd);
        if (self.wake_fd >= 0) _ = linux.close(self.wake_fd);
        if (self.input_fd >= 0) _ = linux.close(self.input_fd);
        if (self.pty_master_fd >= 0) _ = linux.close(self.pty_master_fd);
        if (self.native_ctrl_fd >= 0) _ = linux.close(self.native_ctrl_fd);
        self.* = .{};
    }

    pub fn setTitle(self: *Pane, t: []const u8) void {
        const n = @min(t.len, self.title_buf.len);
        @memcpy(self.title_buf[0..n], t[0..n]);
        self.title_len = n;
        self.explicit_title = true;
    }

    pub fn enableScrollback(self: *Pane, gpa: std.mem.Allocator) void {
        if (self.scrollback != null) return;
        // Rows are cleared lazily in pushScrollbackRow before sb_count advances,
        // keeping untouched ring pages unmapped / zero-RSS until needed.
        self.scrollback = gpa.alloc(sgtg2.TermCell, SCROLLBACK_LINES * SCROLLBACK_MAX_COLS) catch null;
    }

    fn pushScrollbackRow(self: *Pane, row_cells: []const sgtg2.TermCell) void {
        const sb = self.scrollback orelse return;
        const dst_off = self.sb_head * SCROLLBACK_MAX_COLS;
        const dst = sb[dst_off .. dst_off + SCROLLBACK_MAX_COLS];
        self.clearSlice(dst);
        const copy_n = @min(row_cells.len, SCROLLBACK_MAX_COLS);
        @memcpy(dst[0..copy_n], row_cells[0..copy_n]);
        self.sb_head = (self.sb_head + 1) % SCROLLBACK_LINES;
        if (self.sb_count < SCROLLBACK_LINES) self.sb_count += 1;
        if (self.scroll_offset > 0) {
            self.scroll_offset = @min(self.scroll_offset + 1, self.sb_count);
            self.full_dirty = true;
        }
    }

    pub fn title(self: *const Pane) []const u8 {
        return self.title_buf[0..self.title_len];
    }

    pub fn closeGuard(self: *const Pane) u8 {
        return switch (self.agent_status) {
            .blocked => 3,
            .working => 2,
            else => if (self.resume_rec.valid and std.mem.eql(u8, self.resume_rec.arg(0), "tern")) 1 else 0,
        };
    }

    fn markRowDirty(self: *Pane, r: usize) void {
        if (r < sgtg2.MAX_ROWS) self.dirty_rows[r >> 6] |= (@as(u64, 1) << @intCast(r & 63));
    }

    /// Feed raw PTY bytes through the Z3-verified Malm VT500/UTF-8 parser.
    pub fn feedVt(self: *Pane, bytes: []const u8, now_ms: i64) void {
        const capped = bytes[0..@min(bytes.len, limits.drain_max_bytes)];
        for (capped) |b| {
            var guard: u8 = 0;
            while (guard < 2) : (guard += 1) {
                const step = vt.vt_feed_byte(&self.parser, b);
                switch (step.action) {
                    .none => {},
                    .print => self.putChar(step.value),
                    .execute => self.handleC0(@truncate(step.value)),
                    .esc_dispatch => self.handleEsc(@truncate(step.value)),
                    .csi_dispatch => self.handleCsi(@truncate(step.value), now_ms),
                    .osc_start => self.osc_len = 0,
                    .osc_put => {
                        if (self.osc_len < self.osc_buf.len) {
                            self.osc_buf[self.osc_len] = @truncate(step.value);
                            self.osc_len += 1;
                        }
                    },
                    .osc_end => self.handleOsc(@truncate(step.value)),
                }
                if (!self.parser.utf8_replay) break;
            }
        }
    }

    fn clearWidePartner(self: *Pane, grid: []sgtg2.TermCell, row_off: usize, col: usize, c: usize) void {
        const idx = row_off + col;
        if (idx >= grid.len) return;
        const attrs = grid[idx].attrs;
        if ((attrs & cell_attr_wide) != 0 and col + 1 < c and idx + 1 < grid.len) {
            grid[idx + 1] = self.blankCell();
        } else if ((attrs & cell_attr_spacer) != 0 and col > 0 and idx > 0) {
            grid[idx - 1] = self.blankCell();
        }
    }

    fn putChar(self: *Pane, cp_in: u32) void {
        const active_cs = if (self.gl_is_g1) self.g1_charset else self.g0_charset;
        const cp = if (active_cs == .dec_special and cp_in >= 0x5F and cp_in <= 0x7E)
            mapDecSpecialGraphics(cp_in)
        else
            cp_in;
        const w = charWidth(cp);
        if (w == 0) return; // combining/zero-width does not advance cursor
        self.last_printed_cp = cp;

        if (self.cur.pending_wrap) {
            self.cur.cx = 0;
            self.cur.pending_wrap = false;
            if (vt.cursor_linefeed(&self.cur)) {
                self.scrollRegionUp(self.cur.scroll_top, self.cur.scroll_bottom, 1);
            }
        }
        const grid = self.activeCells();
        const c_usize: usize = self.cur.cols;
        const inv = (self.cur_attrs & vt.attr_inverse) != 0;
        const hidden = (self.cur_attrs & vt.attr_invisible) != 0;
        const cell_fg = if (inv) self.bg_rgba else self.fg_rgba;
        const cell_bg = if (inv) self.fg_rgba else self.bg_rgba;
        const out_cp: u32 = if (hidden) ' ' else cp;

        if (w == 2 and self.cur.cols >= 2) {
            if (self.cur.cx + 1 >= self.cur.cols) {
                if (self.cur.auto_wrap) {
                    const end_idx = vt.cursor_cell_index(&self.cur);
                    if (end_idx < grid.len) {
                        self.clearWidePartner(grid, @as(usize, self.cur.cy) * c_usize, self.cur.cx, c_usize);
                        grid[end_idx] = self.blankCell();
                        self.markRowDirty(self.cur.cy);
                    }
                    self.cur.cx = 0;
                    self.cur.pending_wrap = false;
                    if (vt.cursor_linefeed(&self.cur)) {
                        self.scrollRegionUp(self.cur.scroll_top, self.cur.scroll_bottom, 1);
                    }
                } else {
                    return;
                }
            }
            const row_off = @as(usize, self.cur.cy) * c_usize;
            const idx = row_off + self.cur.cx;
            if (idx + 1 < grid.len) {
                self.clearWidePartner(grid, row_off, self.cur.cx, c_usize);
                self.clearWidePartner(grid, row_off, self.cur.cx + 1, c_usize);
                grid[idx] = .{
                    .cp = out_cp,
                    .fg_rgba = cell_fg,
                    .bg_rgba = cell_bg,
                    .attrs = self.cur_attrs | cell_attr_wide,
                };
                grid[idx + 1] = .{
                    .cp = 0,
                    .fg_rgba = cell_fg,
                    .bg_rgba = cell_bg,
                    .attrs = self.cur_attrs | cell_attr_spacer,
                };
                self.markRowDirty(self.cur.cy);
            }
            if (self.cur.cx + 2 < self.cur.cols) {
                self.cur.cx += 2;
                self.cur.pending_wrap = false;
            } else {
                self.cur.cx = self.cur.cols - 1;
                self.cur.pending_wrap = self.cur.auto_wrap;
            }
            return;
        }

        const row_off = @as(usize, self.cur.cy) * c_usize;
        const idx = row_off + self.cur.cx;
        if (idx < grid.len) {
            self.clearWidePartner(grid, row_off, self.cur.cx, c_usize);
            grid[idx] = .{
                .cp = out_cp,
                .fg_rgba = cell_fg,
                .bg_rgba = cell_bg,
                .attrs = self.cur_attrs,
            };
            self.markRowDirty(self.cur.cy);
        }
        vt.cursor_advance_after_print(&self.cur);
    }

    fn handleC0(self: *Pane, ch: u8) void {
        switch (ch) {
            '\r' => {
                self.cur.cx = 0;
                self.cur.pending_wrap = false;
            },
            '\n', 0x0b, 0x0c => {
                if (vt.cursor_linefeed(&self.cur)) {
                    self.scrollRegionUp(self.cur.scroll_top, self.cur.scroll_bottom, 1);
                }
            },
            0x08 => vt.cursor_move_left(&self.cur, 1),
            '\t' => {
                self.cur.cx = self.nextTabstop(self.cur.cx);
                self.cur.pending_wrap = false;
            },
            0x0E => self.gl_is_g1 = true, // SO: Shift Out (invoke G1)
            0x0F => self.gl_is_g1 = false, // SI: Shift In (invoke G0)
            else => {},
        }
    }

    fn handleEsc(self: *Pane, final: u8) void {
        const inter = self.parser.intermediate;
        if (inter == '(') {
            self.g0_charset = if (final == '0') .dec_special else .ascii;
            return;
        }
        if (inter == ')') {
            self.g1_charset = if (final == '0') .dec_special else .ascii;
            return;
        }
        if (inter == '#') {
            if (final == '8') {
                // DECALN: Screen Alignment Pattern — fill screen with 'E'
                self.cur.scroll_top = 0;
                self.cur.scroll_bottom = self.cur.rows -| 1;
                self.cur.origin_mode = false;
                self.cur.cx = 0;
                self.cur.cy = 0;
                self.cur.pending_wrap = false;
                const grid = self.activeCells();
                for (grid) |*cell| {
                    cell.* = .{ .cp = 'E', .fg_rgba = vt.default_fg, .bg_rgba = vt.default_bg, .attrs = 0 };
                }
                self.full_dirty = true;
            }
            return;
        }
        if (inter != 0) return;
        switch (final) {
            '7' => self.saveCursorState(),
            '8' => self.restoreCursorState(),
            'D' => {
                if (vt.cursor_linefeed(&self.cur)) {
                    self.scrollRegionUp(self.cur.scroll_top, self.cur.scroll_bottom, 1);
                }
            },
            'E' => {
                self.cur.cx = 0;
                if (vt.cursor_linefeed(&self.cur)) {
                    self.scrollRegionUp(self.cur.scroll_top, self.cur.scroll_bottom, 1);
                }
            },
            'H' => self.setTabstop(self.cur.cx, true), // HTS
            'M' => {
                if (vt.cursor_reverse_index(&self.cur)) {
                    self.scrollRegionDown(self.cur.scroll_top, self.cur.scroll_bottom, 1);
                }
            },
            'c' => {
                // RIS full reset
                self.cur = vt.cursor_init(self.cols, self.rows);
                self.fg_rgba = vt.default_fg;
                self.bg_rgba = vt.default_bg;
                self.cur_attrs = 0;
                self.g0_charset = .ascii;
                self.g1_charset = .ascii;
                self.gl_is_g1 = false;
                self.mode_app_cursor = false;
                self.mode_mouse_mask = 0;
                self.mode_mouse_sgr = false;
                self.mode_alt_scroll = true;
                self.sb_head = 0;
                self.sb_count = 0;
                self.scroll_offset = 0;
                self.mode_bracketed_paste = false;
                self.mode_grapheme = false;
                self.mode_report_visibility = false;
                self.mode_inband_resize = false;
                self.dyn_fg = null;
                self.dyn_bg = null;
                self.dyn_cursor = null;
                self.palette_override = @splat(0);
                self.saved_state = .{};
                self.clearSelection();
                self.resetTabstops();
                self.clearSlice(self.cells);
                self.clearSlice(self.alt_cells);
                self.full_dirty = true;
            },
            else => {},
        }
    }

    fn scrollRegionUp(self: *Pane, top: u16, bottom: u16, count_in: u16) void {
        if (bottom <= top) return;
        const c: usize = self.cur.cols;
        const region_rows: usize = @as(usize, bottom - top) + 1;
        const n: usize = @min(@max(@as(usize, count_in), 1), region_rows);
        const grid = self.activeCells();
        const start = @as(usize, top) * c;
        const end = (@as(usize, bottom) + 1) * c;
        if (end > grid.len) return;
        // Record scrolled-off primary-screen lines into scrollback history
        if (!self.cur.alt_screen and top == 0 and self.scrollback != null) {
            for (0..n) |ri| {
                const roff = ri * c;
                if (roff + c <= grid.len) {
                    self.pushScrollbackRow(grid[roff .. roff + c]);
                }
            }
        }
        const shift = n * c;
        if (shift < end - start) {
            std.mem.copyForwards(sgtg2.TermCell, grid[start .. end - shift], grid[start + shift .. end]);
        }
        self.clearSlice(grid[end - shift .. end]);
        self.full_dirty = true;
    }

    fn scrollRegionDown(self: *Pane, top: u16, bottom: u16, count_in: u16) void {
        if (bottom <= top) return;
        const c: usize = self.cur.cols;
        const region_rows: usize = @as(usize, bottom - top) + 1;
        const n: usize = @min(@max(@as(usize, count_in), 1), region_rows);
        const grid = self.activeCells();
        const start = @as(usize, top) * c;
        const end = (@as(usize, bottom) + 1) * c;
        if (end > grid.len) return;
        // Record scrolled-off primary-screen lines into scrollback history
        if (!self.cur.alt_screen and top == 0 and self.scrollback != null) {
            for (0..n) |ri| {
                const roff = ri * c;
                if (roff + c <= grid.len) {
                    self.pushScrollbackRow(grid[roff .. roff + c]);
                }
            }
        }
        const shift = n * c;
        if (shift < end - start) {
            std.mem.copyBackwards(sgtg2.TermCell, grid[start + shift .. end], grid[start .. end - shift]);
        }
        self.clearSlice(grid[start .. start + shift]);
        self.full_dirty = true;
    }

    fn writeReply(self: *Pane, bytes: []const u8) void {
        if (self.pty_master_fd >= 0 and bytes.len > 0) {
            pty.writeAll(self.pty_master_fd, bytes);
        }
    }

    fn handleCsi(self: *Pane, final: u8, now_ms: i64) void {
        const p = &self.parser;
        if (p.private_prefix == '?') {
            if (p.intermediate == '$' and final == 'p') {
                // DECRQM: Report DEC Private Mode status (1=set, 2=reset, 0=unsupported)
                const mode = vt.parser_param_raw(p, 0, 0);
                const status: u8 = switch (mode) {
                    1 => if (self.mode_app_cursor) 1 else 2,
                    6 => if (self.cur.origin_mode) 1 else 2,
                    7 => if (self.cur.auto_wrap) 1 else 2,
                    25 => if (self.cur.cursor_visible) 1 else 2,
                    47, 1047, 1049 => if (self.cur.alt_screen) 1 else 2,
                    1000 => if ((self.mode_mouse_mask & 1) != 0) 1 else 2,
                    1002 => if ((self.mode_mouse_mask & 2) != 0) 1 else 2,
                    1003 => if ((self.mode_mouse_mask & 4) != 0) 1 else 2,
                    1006 => if (self.mode_mouse_sgr) 1 else 2,
                    1007 => if (self.mode_alt_scroll) 1 else 2,
                    2004 => if (self.mode_bracketed_paste) 1 else 2,
                    2026 => if (self.cur.sync_hold) 1 else 2,
                    2027 => if (self.mode_grapheme) 1 else 2,
                    2033 => if (self.mode_report_visibility) 1 else 2,
                    2048 => if (self.mode_inband_resize) 1 else 2,
                    else => 0,
                };
                var rbuf: [32]u8 = undefined;
                if (std.fmt.bufPrint(&rbuf, "\x1b[?{d};{d}$y", .{ mode, status })) |s| {
                    self.writeReply(s);
                } else |_| {}
                return;
            }
            if (p.intermediate == 0 and final == 'n') {
                const op = vt.parser_param_raw(p, 0, 0);
                if (op == 6) {
                    // DECXCPR: Extended Cursor Position Report (CSI ? row ; col ; page R)
                    const rep_y: u16 = if (self.cur.origin_mode and self.cur.cy >= self.cur.scroll_top)
                        (self.cur.cy - self.cur.scroll_top) + 1
                    else
                        self.cur.cy + 1;
                    var rbuf: [32]u8 = undefined;
                    if (std.fmt.bufPrint(&rbuf, "\x1b[?{d};{d};1R", .{ rep_y, self.cur.cx + 1 })) |s| {
                        self.writeReply(s);
                    } else |_| {}
                } else if (op == 996) {
                    // Color scheme query (Catppuccin Mocha = dark = 1)
                    self.writeReply("\x1b[?997;1n");
                } else if (op == 998) {
                    // Visibility one-shot query (1=visible, 2=occluded)
                    self.writeReply(if (self.laptop_mapped) "\x1b[?999;1n" else "\x1b[?999;2n");
                }
                return;
            }
            if (p.intermediate == 0 and (final == 'h' or final == 'l')) {
                const enable = (final == 'h');
                const n = @max(p.param_count, 1);
                for (0..n) |i| {
                    const mode = vt.parser_param_raw(p, i, 0);
                    switch (mode) {
                        1 => self.mode_app_cursor = enable,
                        6 => vt.cursor_set_origin_mode(&self.cur, enable),
                        7 => self.cur.auto_wrap = enable,
                        25 => self.cur.cursor_visible = enable,
                        1000 => {
                            if (enable) self.mode_mouse_mask |= 1 else self.mode_mouse_mask &= ~@as(u8, 1);
                        },
                        1002 => {
                            if (enable) self.mode_mouse_mask |= 2 else self.mode_mouse_mask &= ~@as(u8, 2);
                        },
                        1003 => {
                            if (enable) self.mode_mouse_mask |= 4 else self.mode_mouse_mask &= ~@as(u8, 4);
                        },
                        1006 => self.mode_mouse_sgr = enable,
                        1007 => self.mode_alt_scroll = enable,
                        2004 => self.mode_bracketed_paste = enable,
                        2026 => {
                            self.cur.sync_hold = enable;
                            if (enable) self.cur.sync_hold_since_ms = @max(now_ms, 0);
                        },
                        2027 => self.mode_grapheme = enable,
                        2033 => {
                            self.mode_report_visibility = enable;
                            if (enable) {
                                self.writeReply(if (self.laptop_mapped) "\x1b[?999;1n" else "\x1b[?999;2n");
                            }
                        },
                        2048 => {
                            self.mode_inband_resize = enable;
                            if (enable) {
                                const pw: u32 = if (self.slab_rw) |sl| sl.hdr.phys_w else @as(u32, self.cols) * @as(u32, self.cell_w);
                                const ph: u32 = if (self.slab_rw) |sl| sl.hdr.phys_h else @as(u32, self.rows) * @as(u32, self.cell_h);
                                var rbuf: [64]u8 = undefined;
                                if (std.fmt.bufPrint(&rbuf, "\x1b[48;{d};{d};{d};{d}t", .{ self.cur.rows, self.cur.cols, ph, pw })) |s| {
                                    self.writeReply(s);
                                } else |_| {}
                            }
                        },
                        1049 => {
                            if (enable and !self.cur.alt_screen) {
                                self.saveCursorState();
                                self.saved_main_state = self.saved_state;
                                self.saved_main_cur = self.cur;
                                self.cur = vt.cursor_init(self.cols, self.rows);
                                self.cur.alt_screen = true;
                                self.clearSelection();
                                self.clearSlice(self.alt_cells);
                                self.full_dirty = true;
                            } else if (!enable and self.cur.alt_screen) {
                                self.cur = self.saved_main_cur;
                                self.cur.alt_screen = false;
                                self.saved_state = self.saved_main_state;
                                self.restoreCursorState();
                                self.clearSelection();
                                self.full_dirty = true;
                            }
                        },
                        1047, 47 => {
                            if (enable and !self.cur.alt_screen) {
                                self.saved_main_cur = self.cur;
                                self.cur.alt_screen = true;
                                self.clearSelection();
                                if (mode == 1047) self.clearSlice(self.alt_cells);
                                self.full_dirty = true;
                            } else if (!enable and self.cur.alt_screen) {
                                self.cur.alt_screen = false;
                                self.clearSelection();
                                self.full_dirty = true;
                            }
                        },
                        else => {},
                    }
                }
            }
            return;
        }
        if (p.private_prefix == '>') {
            if (p.intermediate == 0 and final == 'q') {
                // XTVERSION query
                self.writeReply("\x1bP>|kaj 0.1.0\x1b\\");
            } else if (p.intermediate == 0 and final == 'c') {
                // DA2: Secondary Device Attributes
                if (vt.parser_param_raw(p, 0, 0) == 0) {
                    self.writeReply("\x1b[>1;10;0c");
                }
            }
            return;
        }
        if (p.private_prefix == '=') {
            if (p.intermediate == 0 and final == 'c') {
                // DA3: Tertiary Device Attributes
                if (vt.parser_param_raw(p, 0, 0) == 0) {
                    self.writeReply("\x1bP!|00000000\x1b\\");
                }
            }
            return;
        }
        if (p.private_prefix != 0) return;

        if (p.intermediate == '!' and final == 'p') {
            // DECSTR: Soft Terminal Reset
            self.softReset();
            return;
        }
        if (p.intermediate == ' ' and final == 'q') {
            // DECSCUSR: cursor style (0 resets to user default underline)
            const ps = vt.parser_param_raw(p, 0, 0);
            self.cursor_style = switch (ps) {
                1, 2 => sgtg2.CURSOR_BLOCK,
                5, 6 => sgtg2.CURSOR_BAR,
                else => sgtg2.CURSOR_UNDERLINE,
            };
            return;
        }
        if (p.intermediate != 0) return;

        const grid = self.activeCells();
        const c: usize = self.cur.cols;
        switch (final) {
            'c' => {
                // DA1: Primary Device Attributes
                if (vt.parser_param_raw(p, 0, 0) == 0) {
                    self.writeReply("\x1b[?62;22c");
                }
            },
            'n' => {
                // DSR: Device Status Report
                const mode = vt.parser_param_raw(p, 0, 0);
                if (mode == 5) {
                    self.writeReply("\x1b[0n");
                } else if (mode == 6) {
                    const rep_y: u16 = if (self.cur.origin_mode and self.cur.cy >= self.cur.scroll_top)
                        (self.cur.cy - self.cur.scroll_top) + 1
                    else
                        self.cur.cy + 1;
                    var rbuf: [32]u8 = undefined;
                    if (std.fmt.bufPrint(&rbuf, "\x1b[{d};{d}R", .{ rep_y, self.cur.cx + 1 })) |s| {
                        self.writeReply(s);
                    } else |_| {}
                }
            },
            't' => {
                // XTWINOPS size reports (CSI 14/16/18/19 t)
                const op = vt.parser_param_raw(p, 0, 0);
                const pw: u32 = if (self.slab_rw) |sl| sl.hdr.phys_w else @as(u32, self.cols) * @as(u32, self.cell_w);
                const ph: u32 = if (self.slab_rw) |sl| sl.hdr.phys_h else @as(u32, self.rows) * @as(u32, self.cell_h);
                var rbuf: [48]u8 = undefined;
                switch (op) {
                    14 => if (std.fmt.bufPrint(&rbuf, "\x1b[4;{d};{d}t", .{ ph, pw })) |s| self.writeReply(s) else |_| {},
                    16 => if (std.fmt.bufPrint(&rbuf, "\x1b[6;{d};{d}t", .{ self.cell_h, self.cell_w })) |s| self.writeReply(s) else |_| {},
                    18 => if (std.fmt.bufPrint(&rbuf, "\x1b[8;{d};{d}t", .{ self.cur.rows, self.cur.cols })) |s| self.writeReply(s) else |_| {},
                    19 => if (std.fmt.bufPrint(&rbuf, "\x1b[9;{d};{d}t", .{ self.cur.rows, self.cur.cols })) |s| self.writeReply(s) else |_| {},
                    else => {},
                }
            },
            'A' => vt.cursor_move_up(&self.cur, vt.parser_param(p, 0, 1)),
            'B', 'e' => vt.cursor_move_down(&self.cur, vt.parser_param(p, 0, 1)),
            'C', 'a' => vt.cursor_move_right(&self.cur, vt.parser_param(p, 0, 1)),
            'D' => vt.cursor_move_left(&self.cur, vt.parser_param(p, 0, 1)),
            'E' => {
                self.cur.cx = 0;
                vt.cursor_move_down(&self.cur, vt.parser_param(p, 0, 1));
            },
            'F' => {
                self.cur.cx = 0;
                vt.cursor_move_up(&self.cur, vt.parser_param(p, 0, 1));
            },
            'G', '`' => {
                const col1 = vt.parser_param(p, 0, 1);
                const c0 = if (col1 > 0) col1 - 1 else 0;
                self.cur.cx = @min(c0, self.cur.cols -| 1);
                self.cur.pending_wrap = false;
            },
            'd' => vt.cursor_move_to(&self.cur, vt.parser_param(p, 0, 1), self.cur.cx + 1),
            'H', 'f' => vt.cursor_move_to(&self.cur, vt.parser_param(p, 0, 1), vt.parser_param(p, 1, 1)),
            'I' => {
                // CHT: forward tab stops
                const n = vt.parser_param(p, 0, 1);
                for (0..n) |_| self.cur.cx = self.nextTabstop(self.cur.cx);
                self.cur.pending_wrap = false;
            },
            'Z' => {
                // CBT: backward tab stops
                const n = vt.parser_param(p, 0, 1);
                for (0..n) |_| self.cur.cx = self.prevTabstop(self.cur.cx);
                self.cur.pending_wrap = false;
            },
            'g' => {
                // TBC: Tab Clear
                const mode = vt.parser_param_raw(p, 0, 0);
                if (mode == 0) {
                    self.setTabstop(self.cur.cx, false);
                } else if (mode == 3) {
                    self.tabstops = @splat(0);
                }
            },
            'b' => {
                // REP: Repeat preceding graphic character
                if (self.last_printed_cp != 0) {
                    const n = @min(@as(usize, vt.parser_param(p, 0, 1)), @as(usize, self.cur.cols) * @as(usize, self.cur.rows));
                    const rep_cp = self.last_printed_cp;
                    for (0..n) |_| self.putChar(rep_cp);
                }
            },
            's' => self.saveCursorState(),
            'u' => self.restoreCursorState(),
            'r' => vt.cursor_set_scroll_region(&self.cur, vt.parser_param_raw(p, 0, 1), vt.parser_param_raw(p, 1, 0)),
            'S' => self.scrollRegionUp(self.cur.scroll_top, self.cur.scroll_bottom, vt.parser_param(p, 0, 1)),
            'T' => self.scrollRegionDown(self.cur.scroll_top, self.cur.scroll_bottom, vt.parser_param(p, 0, 1)),
            'L' => {
                if (self.cur.cy >= self.cur.scroll_top and self.cur.cy <= self.cur.scroll_bottom) {
                    self.cur.cx = 0;
                    self.cur.pending_wrap = false;
                    self.scrollRegionDown(self.cur.cy, self.cur.scroll_bottom, vt.parser_param(p, 0, 1));
                }
            },
            'M' => {
                if (self.cur.cy >= self.cur.scroll_top and self.cur.cy <= self.cur.scroll_bottom) {
                    self.cur.cx = 0;
                    self.cur.pending_wrap = false;
                    self.scrollRegionUp(self.cur.cy, self.cur.scroll_bottom, vt.parser_param(p, 0, 1));
                }
            },
            'J' => {
                self.cur.pending_wrap = false;
                const mode = vt.parser_param_raw(p, 0, 0);
                const cur_idx = vt.cursor_cell_index(&self.cur);
                switch (mode) {
                    0 => {
                        if (cur_idx < grid.len) self.clearSlice(grid[cur_idx..]);
                        self.full_dirty = true;
                    },
                    1 => {
                        const end = @min(cur_idx + 1, grid.len);
                        self.clearSlice(grid[0..end]);
                        self.full_dirty = true;
                    },
                    2 => {
                        self.clearSlice(grid);
                        self.full_dirty = true;
                    },
                    3 => {
                        if (!self.cur.alt_screen) {
                            self.sb_head = 0;
                            self.sb_count = 0;
                            self.scroll_offset = 0;
                        }
                        self.full_dirty = true;
                    },
                    else => {},
                }
            },
            'K' => {
                self.cur.pending_wrap = false;
                const mode = vt.parser_param_raw(p, 0, 0);
                const row_off = @as(usize, self.cur.cy) * c;
                const row_end = @min(row_off + c, grid.len);
                const cx_off = @min(row_off + self.cur.cx, row_end);
                switch (mode) {
                    0 => self.clearSlice(grid[cx_off..row_end]),
                    1 => self.clearSlice(grid[row_off..@min(cx_off + 1, row_end)]),
                    2 => self.clearSlice(grid[row_off..row_end]),
                    else => {},
                }
                self.markRowDirty(self.cur.cy);
            },
            'X' => {
                self.cur.pending_wrap = false;
                const n: usize = vt.parser_param(p, 0, 1);
                const row_off = @as(usize, self.cur.cy) * c;
                const start = @min(row_off + self.cur.cx, grid.len);
                const end = @min(start + n, @min(row_off + c, grid.len));
                self.clearSlice(grid[start..end]);
                self.markRowDirty(self.cur.cy);
            },
            '@' => {
                // ICH: insert blank characters
                self.cur.pending_wrap = false;
                const n: usize = @min(@as(usize, vt.parser_param(p, 0, 1)), c - self.cur.cx);
                const row_off = @as(usize, self.cur.cy) * c;
                const row_end = @min(row_off + c, grid.len);
                const pos = @min(row_off + self.cur.cx, row_end);
                if (pos + n < row_end) {
                    std.mem.copyBackwards(sgtg2.TermCell, grid[pos + n .. row_end], grid[pos .. row_end - n]);
                }
                self.clearSlice(grid[pos..@min(pos + n, row_end)]);
                self.markRowDirty(self.cur.cy);
            },
            'P' => {
                // DCH: delete characters
                self.cur.pending_wrap = false;
                const n: usize = @min(@as(usize, vt.parser_param(p, 0, 1)), c - self.cur.cx);
                const row_off = @as(usize, self.cur.cy) * c;
                const row_end = @min(row_off + c, grid.len);
                const pos = @min(row_off + self.cur.cx, row_end);
                if (pos + n < row_end) {
                    std.mem.copyForwards(sgtg2.TermCell, grid[pos .. row_end - n], grid[pos + n .. row_end]);
                }
                self.clearSlice(grid[row_end -| n .. row_end]);
                self.markRowDirty(self.cur.cy);
            },
            'm' => self.handleSgr(),
            else => {},
        }
    }

    fn setUnderlineStyle(self: *Pane, style: u32) void {
        self.cur_attrs &= ~(vt.attr_underline | sgtg2.ATTR_UNDERLINE_MASK);
        if (style >= 1 and style <= 5) {
            self.cur_attrs |= vt.attr_underline | (style << sgtg2.ATTR_UNDERLINE_SHIFT);
        }
    }

    fn parseExtendedColor(self: *const Pane, p: *const vt.VtParser, i: *usize, colon_group_end: usize) ?u32 {
        const has_colon = colon_group_end > i.*;
        if (has_colon) {
            const group_len = colon_group_end - i.* + 1;
            const kind = p.params[i.* + 1];
            i.* = colon_group_end; // always consume the entire colon-linked subparam group
            if (kind == 5 and group_len >= 3) {
                return self.paletteColor(@truncate(p.params[colon_group_end - (group_len - 3)]));
            }
            if (kind == 2) {
                const start = colon_group_end + 1 - group_len;
                if (group_len == 6) {
                    // ISO-8613-3 colon form with colorspace: 38:2:<cs>:R:G:B
                    return vt.pack_rgba(@truncate(p.params[start + 3]), @truncate(p.params[start + 4]), @truncate(p.params[start + 5]));
                } else if (group_len == 5) {
                    // Optional colorspace omitted: 38:2:R:G:B
                    return vt.pack_rgba(@truncate(p.params[start + 2]), @truncate(p.params[start + 3]), @truncate(p.params[start + 4]));
                }
            }
            return null;
        }
        // Semicolon-separated extended color
        if (i.* + 2 < p.param_count and p.params[i.* + 1] == 5) {
            const col = self.paletteColor(@truncate(p.params[i.* + 2]));
            i.* += 2;
            return col;
        }
        if (i.* + 4 < p.param_count and p.params[i.* + 1] == 2) {
            const col = vt.pack_rgba(@truncate(p.params[i.* + 2]), @truncate(p.params[i.* + 3]), @truncate(p.params[i.* + 4]));
            i.* += 4;
            return col;
        }
        return null;
    }

    fn handleSgr(self: *Pane) void {
        const p = &self.parser;
        if (p.param_count == 0) {
            self.cur_attrs = 0;
            self.fg_rgba = vt.default_fg;
            self.bg_rgba = vt.default_bg;
            return;
        }
        var i: usize = 0;
        while (i < p.param_count) : (i += 1) {
            // Find end of any colon-linked subparameter group starting at i
            var group_end = i;
            while (group_end + 1 < p.param_count and vt.parser_param_is_colon(p, group_end)) {
                group_end += 1;
            }
            const has_colon = group_end > i;
            const code = p.params[i];

            if (has_colon) {
                switch (code) {
                    4 => {
                        // 4:0..5 underline style; >2 params (e.g. 4:2:3) is unknown & skipped
                        if (group_end == i + 1) {
                            const st = p.params[i + 1];
                            if (st <= 5) self.setUnderlineStyle(st);
                        }
                        i = group_end;
                    },
                    38 => {
                        if (self.parseExtendedColor(p, &i, group_end)) |col| self.fg_rgba = col;
                    },
                    48 => {
                        if (self.parseExtendedColor(p, &i, group_end)) |col| self.bg_rgba = col;
                    },
                    58 => {
                        // Underline color: consume colon-linked subparams cleanly
                        _ = self.parseExtendedColor(p, &i, group_end);
                    },
                    else => {
                        // Unsupported parameter with colon subparams (e.g. 0:4): skip entire group
                        i = group_end;
                    },
                }
                continue;
            }

            switch (code) {
                0 => {
                    self.cur_attrs = 0;
                    self.fg_rgba = vt.default_fg;
                    self.bg_rgba = vt.default_bg;
                },
                1 => self.cur_attrs |= vt.attr_bold,
                2 => self.cur_attrs |= vt.attr_dim,
                3 => self.cur_attrs |= vt.attr_italic,
                4 => self.setUnderlineStyle(1),
                5, 6 => {}, // blink
                7 => self.cur_attrs |= vt.attr_inverse,
                8 => self.cur_attrs |= vt.attr_invisible,
                9 => self.cur_attrs |= vt.attr_strikethrough,
                21 => self.setUnderlineStyle(2), // double underline
                22 => self.cur_attrs &= ~(vt.attr_bold | vt.attr_dim),
                23 => self.cur_attrs &= ~vt.attr_italic,
                24 => self.setUnderlineStyle(0),
                25 => {}, // reset blink
                27 => self.cur_attrs &= ~vt.attr_inverse,
                28 => self.cur_attrs &= ~vt.attr_invisible,
                29 => self.cur_attrs &= ~vt.attr_strikethrough,
                30...37 => self.fg_rgba = self.paletteColor(@intCast(code - 30)),
                38 => {
                    if (self.parseExtendedColor(p, &i, i)) |col| self.fg_rgba = col;
                },
                39 => self.fg_rgba = vt.default_fg,
                40...47 => self.bg_rgba = self.paletteColor(@intCast(code - 40)),
                48 => {
                    if (self.parseExtendedColor(p, &i, i)) |col| self.bg_rgba = col;
                },
                49 => self.bg_rgba = vt.default_bg,
                53 => self.cur_attrs |= vt.attr_overline,
                55 => self.cur_attrs &= ~vt.attr_overline,
                58 => _ = self.parseExtendedColor(p, &i, i),
                59 => {}, // reset underline color
                90...97 => self.fg_rgba = self.paletteColor(@intCast(code - 90 + 8)),
                100...107 => self.bg_rgba = self.paletteColor(@intCast(code - 100 + 8)),
                else => {},
            }
        }
    }

    fn formatOscColorReply(code: u16, argb: u32, term: u8, buf: []u8) ?[]const u8 {
        const r = (argb >> 16) & 0xFF;
        const g = (argb >> 8) & 0xFF;
        const b = argb & 0xFF;
        const suf: []const u8 = if (term == 0x1B) "\x1b\\" else "\x07";
        return std.fmt.bufPrint(buf, "\x1b]{d};rgb:{x:0>2}{x:0>2}/{x:0>2}{x:0>2}/{x:0>2}{x:0>2}{s}", .{ code, r, r, g, g, b, b, suf }) catch null;
    }

    fn applyDynamicColorOp(self: *Pane, start_code: u16, rest: []const u8, term: u8) void {
        var code = start_code;
        var it = std.mem.splitScalar(u8, rest, ';');
        while (it.next()) |spec| {
            if (code > 12) break;
            if (std.mem.eql(u8, spec, "?")) {
                const col: u32 = switch (code) {
                    10 => self.dyn_fg orelse vt.default_fg,
                    11 => self.dyn_bg orelse vt.default_bg,
                    12 => self.dyn_cursor orelse self.dyn_fg orelse 0xFFCBA6F7,
                    else => vt.default_fg,
                };
                var rbuf: [48]u8 = undefined;
                if (formatOscColorReply(code, col, term, &rbuf)) |out| self.writeReply(out);
            } else if (parseOscColor(spec)) |col| {
                switch (code) {
                    10 => self.dyn_fg = col,
                    11 => self.dyn_bg = col,
                    12 => self.dyn_cursor = col,
                    else => {},
                }
                self.full_dirty = true;
            }
            code += 1;
        }
    }

    fn handleOsc(self: *Pane, term: u8) void {
        const s = self.osc_buf[0..self.osc_len];
        const suf: []const u8 = if (term == 0x1B) "\x1b\\" else "\x07";
        if (std.mem.startsWith(u8, s, "2;") or std.mem.startsWith(u8, s, "0;")) {
            self.setTitle(s[2..]);
        } else if (std.mem.startsWith(u8, s, "4;")) {
            // OSC 4;idx;spec[;idx;spec...] (set or query palette entries)
            var it = std.mem.splitScalar(u8, s[2..], ';');
            while (it.next()) |idx_s| {
                const spec = it.next() orelse break;
                const idx = std.fmt.parseInt(u8, idx_s, 10) catch continue;
                if (std.mem.eql(u8, spec, "?")) {
                    const col = self.paletteColor(idx);
                    const r = (col >> 16) & 0xFF;
                    const g = (col >> 8) & 0xFF;
                    const b = col & 0xFF;
                    var rbuf: [48]u8 = undefined;
                    if (std.fmt.bufPrint(&rbuf, "\x1b]4;{d};rgb:{x:0>2}{x:0>2}/{x:0>2}{x:0>2}/{x:0>2}{x:0>2}{s}", .{ idx, r, r, g, g, b, b, suf })) |out| {
                        self.writeReply(out);
                    } else |_| {}
                } else if (parseOscColor(spec)) |col| {
                    self.palette_override[idx] = col;
                }
            }
        } else if (std.mem.eql(u8, s, "104") or std.mem.eql(u8, s, "104;")) {
            self.palette_override = @splat(0);
        } else if (std.mem.startsWith(u8, s, "104;")) {
            var it = std.mem.splitScalar(u8, s[4..], ';');
            while (it.next()) |idx_s| {
                if (idx_s.len == 0) continue;
                const idx = std.fmt.parseInt(u8, idx_s, 10) catch continue;
                self.palette_override[idx] = 0;
            }
        } else if (std.mem.startsWith(u8, s, "7;file://")) {
            // OSC 7 CWD reporting: file://host/path
            const rest = s["7;file://".len..];
            if (std.mem.indexOfScalar(u8, rest, '/')) |slash| {
                const path = rest[slash..];
                const cn = @min(path.len, self.cwd_buf.len);
                @memcpy(self.cwd_buf[0..cn], path[0..cn]);
                self.cwd_len = cn;
            }
        } else if (std.mem.startsWith(u8, s, "10;")) {
            self.applyDynamicColorOp(10, s[3..], term);
        } else if (std.mem.startsWith(u8, s, "11;")) {
            self.applyDynamicColorOp(11, s[3..], term);
        } else if (std.mem.startsWith(u8, s, "12;")) {
            self.applyDynamicColorOp(12, s[3..], term);
        } else if (std.mem.eql(u8, s, "110") or std.mem.eql(u8, s, "110;")) {
            self.dyn_fg = null;
            self.full_dirty = true;
        } else if (std.mem.eql(u8, s, "111") or std.mem.eql(u8, s, "111;")) {
            self.dyn_bg = null;
            self.full_dirty = true;
        } else if (std.mem.eql(u8, s, "112") or std.mem.eql(u8, s, "112;")) {
            self.dyn_cursor = null;
            self.full_dirty = true;
        } else if (std.mem.startsWith(u8, s, "7501;")) {
            const st = s[5..];
            if (std.mem.indexOf(u8, st, "working") != null) {
                self.agent_status = .working;
            } else if (std.mem.indexOf(u8, st, "blocked") != null) {
                self.agent_status = .blocked;
            } else if (std.mem.indexOf(u8, st, "done") != null) {
                self.agent_status = .done;
            } else {
                self.agent_status = .idle;
            }
        } else if (std.mem.startsWith(u8, s, "7577;")) {
            if (osc7577.parseAndVerify(s[5..], &self.osc7577_token, &osc7577.default_allowlist)) |rec| {
                if (rec.clear) {
                    self.resume_rec = .{};
                } else {
                    self.resume_rec = rec;
                    const cn = @min(rec.cwd_len, self.cwd_buf.len);
                    @memcpy(self.cwd_buf[0..cn], rec.cwd_buf[0..cn]);
                    self.cwd_len = cn;
                }
            }
        }
    }

    /// Publish dirty PTY/VT rows into the pane's triple-buffered SGTG v2 slab
    /// (honoring DEC 2026 sync hold up to 1000 ms timeout) and signal wake_fd.
    pub fn publishIfDue(self: *Pane, now_ms: i64) ?u64 {
        if (self.mode != .pty_vt or self.slab_rw == null) return null;
        if (!vt.sync_may_publish(&self.cur, @max(now_ms, 0))) return null;
        const show_cursor = self.cur.cursor_visible and self.scroll_offset == 0;
        const cursor_changed = !self.has_published or
            self.cur.cx != self.last_pub_cx or
            self.cur.cy != self.last_pub_cy or
            show_cursor != self.last_pub_cursor_vis or
            self.cursor_style != self.last_pub_cursor_style or
            self.focused != self.last_pub_focused;
        var any_dirty = self.full_dirty or cursor_changed;
        if (!any_dirty) {
            for (self.dirty_rows) |w| if (w != 0) {
                any_dirty = true;
                break;
            };
        }
        if (!any_dirty) return null;
        if (!self.full_dirty and cursor_changed) {
            self.markRowDirty(self.last_pub_cy);
            self.markRowDirty(self.cur.cy);
        }

        const grid = self.activeCells();
        const slot = self.writer.beginFrame();
        const c_usize: usize = self.cur.cols;
        const r_usize: usize = self.cur.rows;
        const n = @min(grid.len, sgtg2.MAX_CELLS);

        slot.meta.flags = sgtg2.FLAG_READY |
            (if (self.focused) sgtg2.FLAG_FOCUSED else 0) |
            (if (show_cursor) sgtg2.FLAG_CURSOR_VIS else 0) |
            (if (self.full_dirty) sgtg2.FLAG_FULL_DAMAGE else 0);
        slot.meta.cols = self.cur.cols;
        slot.meta.rows = self.cur.rows;
        slot.meta.cell_count = @intCast(n);
        slot.meta.pad_x = self.pad_x;
        slot.meta.pad_y = self.pad_y;
        slot.meta.cursor_x_px = @floatFromInt(@as(u32, self.pad_x) + @as(u32, self.cur.cx) * @as(u32, self.cell_w));
        slot.meta.cursor_y_px = @floatFromInt(@as(u32, self.pad_y) + @as(u32, self.cur.cy) * @as(u32, self.cell_h));
        slot.meta.cursor_w_px = @floatFromInt(self.cell_w);
        slot.meta.cursor_h_px = @floatFromInt(self.cell_h);
        slot.meta.cursor_style = self.cursor_style;
        const eff_bg_rgba = mapColorToSgtg2(vt.default_bg, true, self.dyn_fg, self.dyn_bg);
        const eff_bg_opaque_rgba = mapColorToSgtg2(vt.default_bg, false, self.dyn_fg, self.dyn_bg);
        const eff_fg_rgba = mapColorToSgtg2(vt.default_fg, false, self.dyn_fg, self.dyn_bg);
        const eff_cursor_rgba = if (self.dyn_cursor) |dc| argbToRgba(dc) else mocha_cursor_rgba;
        slot.meta.cursor_rgba = eff_cursor_rgba;
        slot.meta.bg_rgba = eff_bg_rgba;
        slot.meta.fg_rgba = eff_fg_rgba;
        slot.meta.row_dirty = if (self.full_dirty) @splat(std.math.maxInt(u64)) else self.dirty_rows;

        // Publish rows (supporting scrollback view when scroll_offset > 0) with ARGB->RGBA + dim + attr conversion
        const sb_off = if (self.cur.alt_screen or self.scrollback == null) 0 else @min(self.scroll_offset, self.sb_count);
        for (0..r_usize) |row| {
            const dst_row = row * c_usize;
            if (dst_row + c_usize > n) break;
            if (sb_off > 0 and row < sb_off) {
                const sb = self.scrollback.?;
                const dist_from_head = sb_off - row;
                const sb_idx = (self.sb_head + SCROLLBACK_LINES - dist_from_head) % SCROLLBACK_LINES;
                const src = sb[sb_idx * SCROLLBACK_MAX_COLS .. sb_idx * SCROLLBACK_MAX_COLS + @min(c_usize, SCROLLBACK_MAX_COLS)];
                for (0..c_usize) |col| {
                    const cell = if (col < src.len) src[col] else self.blankCell();
                    const selected = self.isSelected(row, col);
                    const custom_bg = selected or (cell.bg_rgba != vt.default_bg);
                    var fg_out = mapColorToSgtg2(cell.fg_rgba, false, self.dyn_fg, self.dyn_bg);
                    const bg_out = if (selected) mocha_sel_bg_rgba else mapColorToSgtg2(cell.bg_rgba, true, self.dyn_fg, self.dyn_bg);
                    if ((cell.attrs & vt.attr_dim) != 0) {
                        fg_out = blendFaintRgba(fg_out, if (custom_bg) bg_out else eff_bg_opaque_rgba);
                    }
                    slot.cells[dst_row + col] = .{
                        .cp = cell.cp,
                        .fg_rgba = fg_out,
                        .bg_rgba = bg_out,
                        .attrs = mapAttrsToSgtg2(cell.attrs, custom_bg),
                    };
                }
            } else {
                const src_row = (row - sb_off) * c_usize;
                for (0..c_usize) |col| {
                    const cell = grid[src_row + col];
                    const selected = self.isSelected(row, col);
                    const custom_bg = selected or (cell.bg_rgba != vt.default_bg);
                    var fg_out = mapColorToSgtg2(cell.fg_rgba, false, self.dyn_fg, self.dyn_bg);
                    const bg_out = if (selected) mocha_sel_bg_rgba else mapColorToSgtg2(cell.bg_rgba, true, self.dyn_fg, self.dyn_bg);
                    if ((cell.attrs & vt.attr_dim) != 0) {
                        fg_out = blendFaintRgba(fg_out, if (custom_bg) bg_out else eff_bg_opaque_rgba);
                    }
                    slot.cells[dst_row + col] = .{
                        .cp = cell.cp,
                        .fg_rgba = fg_out,
                        .bg_rgba = bg_out,
                        .attrs = mapAttrsToSgtg2(cell.attrs, custom_bg),
                    };
                }
            }
        }

        const gen = self.writer.commitFrame();
        self.full_dirty = false;
        self.dirty_rows = @splat(0);
        self.has_published = true;
        self.last_pub_cx = self.cur.cx;
        self.last_pub_cy = self.cur.cy;
        self.last_pub_cursor_vis = show_cursor;
        self.last_pub_cursor_style = self.cursor_style;
        self.last_pub_focused = self.focused;
        if (self.wake_fd >= 0) sgtg2.signalWake(self.wake_fd);
        return gen;
    }
};
