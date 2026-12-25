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
const limits = @import("limits");
const osc7577 = @import("osc7577.zig");
const vt = @import("vt_malm");
const pty = @import("pty.zig");
const respawn = @import("respawn.zig");
const checkpoint = @import("checkpoint.zig");
const ctl_args = @import("ctl_args.zig");
const segel_ipc = @import("segel_ipc.zig");
const phone = @import("phone.zig");
const kitty_gfx = @import("kitty_gfx.zig");
const scrollback = @import("scrollback.zig");

/// Convert Malm VT ARGB (`0xAARRGGBB`) to SGTG v2 / segel RGBA (`0xAABBGGRR`, little-endian `[R,G,B,A]`).
pub fn argbToRgba(argb: u32) u32 {
    const a = (argb >> 24) & 0xFF;
    const r = (argb >> 16) & 0xFF;
    const g = (argb >> 8) & 0xFF;
    const b = argb & 0xFF;
    return (a << 24) | (b << 16) | (g << 8) | r;
}

/// The longest a program's last frame outlives it on screen. A shell prints its prompt, and a
/// popup's program ends, well within this; only a program that says nothing takes all of it.
pub const hand_back_max_ms: i64 = 500;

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
/// 9-bit OSC 8 hyperlink ID in bits 20..28 of internal `Pane.cells[i].attrs` (0 = none, 1..256 = slot id - 1).
pub const cell_link_shift: u5 = 20;
pub const cell_link_mask: u32 = 0x1FF << cell_link_shift;

pub const MAX_HYPERLINKS: usize = 256;
pub const MAX_HYPERLINK_URI: usize = 512;
pub const KITTY_KB_STACK_CAP: usize = 8;

pub const HyperlinkEntry = struct {
    uri: [MAX_HYPERLINK_URI]u8 = @splat(0),
    uri_len: u16 = 0,
    id_hash: u64 = 0,

    pub fn slice(self: *const HyperlinkEntry) []const u8 {
        return self.uri[0..self.uri_len];
    }
};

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

/// What an SGTG v2 frame shows, as text on one cell grid: its cells with its spans laid over
/// them. Tern's Inbox draws its text as spans over blank cells, so neither alone is the screen.
/// About 512 KB, so callers keep it in a frame of their own.
pub const SurfaceText = struct {
    cols: usize,
    rows: usize,
    /// The grid's top-left corner and cell size, in physical pixels of the surface.
    x0: f32,
    y0: f32,
    cell_w: f32,
    cell_h: f32,
    cells: [sgtg2.MAX_CELLS]sgtg2.TermCell,

    /// The frame `slab` shows now; false when its producer has not published one. A frame of
    /// spans alone has no grid, so it gets one covering `phys_w` x `phys_h` pixels.
    pub fn read(self: *SurfaceText, slab: *const sgtg2.Sgtg2Slab, phys_w: u32, phys_h: u32) bool {
        // The producer only comes back to the shown slot two frames on, so a second torn copy
        // in a row is already unlikely.
        for (0..8) |_| {
            const snap = sgtg2.beginRead(slab) orelse continue;
            self.copyFrame(&slab.hdr, snap.slot, &snap.meta, phys_w, phys_h);
            if (sgtg2.validateSeq(slab, snap.slot_idx, snap.seq)) return true;
        }
        return false;
    }

    pub fn row(self: *const SurfaceText, r: usize) []const sgtg2.TermCell {
        return self.cells[r * self.cols ..][0..self.cols];
    }

    fn copyFrame(self: *SurfaceText, hdr: *const sgtg2.Sgtg2SlabHeader, slot: *const sgtg2.FrameSlot, meta: *const sgtg2.FrameMeta, phys_w: u32, phys_h: u32) void {
        const m = meta.resolveMetrics(hdr);
        const cw: u32 = @max(m.cell_w, 1);
        const ch: u32 = @max(m.cell_h, 1);
        const has_grid = meta.cols > 0 and meta.rows > 0;
        self.cell_w = @floatFromInt(cw);
        self.cell_h = @floatFromInt(ch);
        self.cols = if (has_grid) meta.cols else std.math.clamp(phys_w / cw, 1, 256);
        self.rows = if (has_grid) meta.rows else std.math.clamp(phys_h / ch, 1, sgtg2.MAX_CELLS / 256);
        self.x0 = if (has_grid) @as(f32, @floatFromInt(meta.pad_x)) - meta.scroll_x_px else 0;
        self.y0 = if (has_grid) @as(f32, @floatFromInt(meta.pad_y)) - meta.scroll_y_px else 0;

        const n = self.cols * self.rows;
        const drawn = if (has_grid) @min(n, meta.cell_count) else 0;
        @memcpy(self.cells[0..drawn], slot.cells[0..drawn]);
        @memset(self.cells[drawn..n], .{ .cp = ' ' });
        // Any process may be the producer: a control character would break the line it is on.
        for (self.cells[0..drawn]) |*cell| {
            if (cell.cp < 0x20 or (cell.cp >= 0x7F and cell.cp < 0xA0) or !std.unicode.utf8ValidCodepoint(std.math.cast(u21, cell.cp) orelse 0xD800)) cell.cp = ' ';
        }
        for (slot.spans[0..meta.span_count]) |sp| self.addSpan(slot, meta, sp);
    }

    fn addSpan(self: *SurfaceText, slot: *const sgtg2.FrameSlot, meta: *const sgtg2.FrameMeta, sp: sgtg2.TextSpan) void {
        const bytes = sgtg2.spanText(slot, meta, &sp) orelse return;
        // As segel draws it (draw_list.zig): only layer 0 scrolls, and the clip never does.
        const scrolls = sp.layer == 0 and (sp.flags & sgtg2.SPAN_APPLY_SCROLL) != 0;
        const x = sp.x_px - (if (scrolls) meta.scroll_x_px else 0);
        const y = sp.y_px - (if (scrolls) meta.scroll_y_px else 0);
        const r = @floor((y - self.y0) / self.cell_h); // y is the baseline, inside its row
        const c0 = @round((x - self.x0) / self.cell_w);
        if (!(r >= 0 and r < @as(f32, @floatFromInt(self.rows)))) return;
        if (!(@abs(c0) <= sgtg2.MAX_CELLS)) return;
        const line = self.cells[@as(usize, @intFromFloat(r)) * self.cols ..][0..self.cols];
        const clipped = sp.clip_w > 0 and sp.clip_h > 0;
        const clip_x: f32 = @floatFromInt(sp.clip_x);
        const clip_y: f32 = @floatFromInt(sp.clip_y);
        const mid_y = self.y0 + (r + 0.5) * self.cell_h;
        if (clipped and !(mid_y >= clip_y and mid_y < clip_y + @as(f32, @floatFromInt(sp.clip_h)))) return;

        var col: i64 = @intFromFloat(c0);
        var i: usize = 0;
        while (i < bytes.len and col < self.cols) {
            const ch = decodeShared(bytes[i..]);
            i += ch.len;
            const w = charWidth(ch.cp);
            for (0..w) |k| {
                const at = col + @as(i64, @intCast(k));
                const mid_x = self.x0 + (@as(f32, @floatFromInt(at)) + 0.5) * self.cell_w;
                if (at < 0 or at >= self.cols) continue;
                if (clipped and !(mid_x >= clip_x and mid_x < clip_x + @as(f32, @floatFromInt(sp.clip_w)))) continue;
                line[@intCast(at)] = .{ .cp = ch.cp, .attrs = if (k > 0) sgtg2.ATTR_SPACER else 0 };
            }
            col += w;
        }
    }
};

/// The character that starts `bytes`, or U+FFFD for a byte that starts none. Decoded from a
/// copy: the producer may be rewriting the arena, and utf8Decode asserts on bytes that change
/// after their length is taken.
fn decodeShared(bytes: []const u8) struct { cp: u21, len: usize } {
    var b: [4]u8 = undefined;
    const avail = @min(b.len, bytes.len);
    @memcpy(b[0..avail], bytes[0..avail]);
    const len = std.unicode.utf8ByteSequenceLength(b[0]) catch return .{ .cp = 0xFFFD, .len = 1 };
    if (len > avail) return .{ .cp = 0xFFFD, .len = 1 };
    const cp = std.unicode.utf8Decode(b[0..len]) catch return .{ .cp = 0xFFFD, .len = 1 };
    return .{ .cp = cp, .len = len };
}

/// How many of `cells` are left once the blanks at the end are cut.
fn textEnd(cells: []const sgtg2.TermCell) usize {
    var n = cells.len;
    while (n > 0 and (cells[n - 1].cp == 0 or cells[n - 1].cp == ' ')) n -= 1;
    return n;
}

/// A row as UTF-8 without the blanks at its end; `spacer` marks a wide character's second cell.
fn writeRowText(cells: []const sgtg2.TermCell, spacer: u32, out: []u8) usize {
    var pos: usize = 0;
    for (cells[0..textEnd(cells)]) |cell| {
        if ((cell.attrs & spacer) != 0) continue;
        var cp: u21 = if (cell.cp == 0) ' ' else @intCast(@min(cell.cp, 0x10FFFF));
        if (cp >= 0xD800 and cp <= 0xDFFF) cp = ' ';
        var u8_tmp: [4]u8 = undefined;
        const n = std.unicode.utf8Encode(cp, &u8_tmp) catch 0;
        if (n > 0 and pos + n <= out.len) {
            @memcpy(out[pos .. pos + n], u8_tmp[0..n]);
            pos += n;
        }
    }
    return pos;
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

pub const SCROLLBACK_LINES = scrollback.LINES;
pub const SCROLLBACK_MAX_COLS = scrollback.MAX_COLS;

pub const ScrollbackExport = struct {
    fd: i32,
    len: usize,
};

pub const AgentStatus = enum(u8) {
    idle = 0,
    working = 1,
    blocked = 2,
    done = 3,
};

/// The most text one OSC 52 may copy.
pub const OSC52_MAX_BYTES = 1024 * 1024;

pub const PaneMode = enum(u8) {
    pty_vt = 0,
    native_sgtg2 = 1,
};

// asm-generic/fcntl.h; std.os.linux.F (Zig 0.17.1) has these two swapped.
const F_SETOWN = 8;
const F_GETOWN = 9;

pub const Pane = struct {
    used: bool = false,
    id: u32 = 0,
    mode: PaneMode = .pty_vt,
    alloc: ?std.mem.Allocator = null,
    pid: i32 = -1,
    pty_master_fd: i32 = -1,
    native_ctrl_fd: i32 = -1,
    /// The process that bound the native slab, readable once it has ended. Killed, it sends no
    /// detach, and the shell that ran it keeps the socket open: nothing else tells Kaj.
    binder_pidfd: i32 = -1,

    // SGTG v2 shared memory & wake notification (active surface)
    slab_fd: i32 = -1,
    wake_fd: i32 = -1,
    input_fd: i32 = -1,
    /// RW mapping of `input_fd` while `.native_sgtg2`; kaj pushes only input segel never sees.
    input_ring: ?*sgtg2.InputRing = null,
    slab_rw: ?*sgtg2.Sgtg2Slab = null,
    slab_ro: ?*const sgtg2.Sgtg2Slab = null,
    writer: sgtg2.SlabWriter = undefined,

    // Preserved PTY-VT slab/wake fds so native detach cleanly restores .pty_vt
    vt_slab_fd: i32 = -1,
    vt_wake_fd: i32 = -1,
    vt_slab_rw: ?*sgtg2.Sgtg2Slab = null,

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
    mode_focus_report: bool = false, // ?1004 (CSI I / CSI O on focus change)
    mode_grapheme: bool = false, // ?2027
    mode_report_visibility: bool = false, // ?2033
    mode_inband_resize: bool = false, // ?2048
    kitty_kb_main: [KITTY_KB_STACK_CAP]u8 = @splat(0),
    kitty_kb_main_len: u8 = 0,
    kitty_kb_alt: [KITTY_KB_STACK_CAP]u8 = @splat(0),
    kitty_kb_alt_len: u8 = 0,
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
    last_pub_focused: bool = false,
    /// When the program gave the terminal back (left the alternate screen, or its own slab) and
    /// has printed nothing since. What shows then is an empty screen that the program's end or
    /// the next prompt replaces at once, so the program's last frame stays up instead.
    handed_back_ms: ?i64 = null,
    /// The frame that stays up is in the native child's slab: segel still has to be given ours.
    reattach_due: bool = false,
    cells: []sgtg2.TermCell = &.{},
    alt_cells: []sgtg2.TermCell = &.{},
    row_wrapped: []bool = &.{},
    dirty_rows: [8]u64 = @splat(0),
    full_dirty: bool = true,

    osc_buf: [limits.osc7577_max_bytes]u8 = @splat(0),
    osc_len: usize = 0,
    /// An OSC 52 too long for `osc_buf`, whole; every other OSC is cut to fit there.
    osc52: std.ArrayListUnmanaged(u8) = .empty,
    osc52_refused: bool = false,
    /// Text a program put on the clipboard with OSC 52, for the daemon to publish and free.
    copied: ?[]u8 = null,

    // OSC 8 hyperlinks (lazily allocated bounded 256-entry URI table)
    cur_link_id: u16 = 0,
    hyperlinks: ?[]HyperlinkEntry = null,
    hyperlink_next: u16 = 0,

    // Kitty graphics APC state (lazily allocated on first `ESC _ G`)
    kitty_gfx_state: ?*kitty_gfx.KittyGfxState = null,
    apc_ignoring: bool = false,
    apc_seen_first: bool = false,

    // Persistent phone delta-sync controller for ctl phone.frame/phone.ack
    phone_client: phone.PhoneClient = .{},
    phone_ack_used: bool = false,

    // Metadata, OSC 7501 status, OSC 7577 verified resume, & skal value store
    title_buf: [128]u8 = @splat(0),
    title_len: usize = 0,
    explicit_title: bool = false,
    cwd_buf: [512]u8 = @splat(0),
    cwd_len: usize = 0,
    agent_status: AgentStatus = .idle,
    osc7577_token: [43]u8 = @splat(0),
    resume_rec: osc7577.ResumeRecord = .{},
    /// Set when a verified OSC 7577 record changes resume_rec; the daemon checkpoints and clears it.
    resume_dirty: bool = false,
    /// What the tab runs, NUL-separated, so a pinned program can be started again.
    spawn_argv: [384]u8 = @splat(0),
    spawn_argv_len: usize = 0,
    spawned_ms: i64 = 0,
    /// When a pinned program that exited starts again; 0 while none is waiting.
    respawn_at_ms: i64 = 0,
    respawn_guard: respawn.Guard = .{},
    last_value_edn: ?[]u8 = null,
    laptop_mapped: bool = true,
    /// The keyboard is here. False until the compositor says so: a pair pane opens beside
    /// its owner, and only one of the two has it.
    focused: bool = false,
    wl_surface_id: u32 = 0,
    pad_x: u16 = 20,
    pad_y: u16 = 16,
    phys_w: u32 = 0,
    phys_h: u32 = 0,
    scale_120: u16 = 240,
    base_font_px: u16 = 25,
    cell_w: u16 = 15,
    cell_h: u16 = 34,
    asc: u16 = 26,

    // Tern pair metadata (T415): when pair_owner_id != 0, this pane is a bottom
    // glass window stacked under pair_owner_id (not its own tab in TabStrip).
    pair_owner_id: u32 = 0,
    pair_rows: u16 = 0,
    // On a tab's own pane: the id of its pair pane when that, not this one, had the
    // keyboard last, so a raise of the tab focuses the pair (T639); else 0. Set by
    // Daemon.noteFocus. Ids are never reused, so a pair opened later is not it.
    pair_last: u32 = 0,
    /// `window.new`: a window of its own, in no tab. The strip and all built from it
    /// (windows.edn, the checkpoint, segel's tab group) never name this pane.
    standalone: bool = false,
    app_id_buf: [ctl_args.class_max]u8 = @splat(0),
    app_id_len: usize = 0,
    /// The `window.new --wait` client, answered with the exit code; -1 when nobody waits.
    exit_fd: i32 = -1,
    /// A standalone pane whose window is gone but whose program still has to end: when to
    /// kill it (epoch ms), or 0.
    closing_by_ms: i64 = 0,
    /// The program's exit code, once reaped.
    exit_code: ?u8 = null,
    /// Nothing holds the terminal's other end any more; polling it would only spin.
    pty_hung_up: bool = false,

    // Edit-scrollback tab: the pane whose scrollback it shows; focus returns there on close.
    return_pane_id: u32 = 0,

    scrollback: ?scrollback.Scrollback = null,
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
            .alloc = gpa,
            .cur = cur,
            .saved_main_cur = cur,
            .cols = cur.cols,
            .rows = cur.rows,
            .phone_client = .{ .pane_id = @truncate(id) },
        };
        osc7577.generateToken(&self.osc7577_token);
        const count = @min(@as(usize, cur.cols) * @as(usize, cur.rows), sgtg2.MAX_CELLS);
        self.cells = try gpa.alloc(sgtg2.TermCell, count);
        self.alt_cells = try gpa.alloc(sgtg2.TermCell, count);
        self.row_wrapped = try gpa.alloc(bool, cur.rows);
        self.clearSlice(self.cells);
        self.clearSlice(self.alt_cells);
        @memset(self.row_wrapped, false);

        self.slab_fd = try sgtg2.createSealedMemfd("kaj-pane", @sizeOf(sgtg2.Sgtg2Slab));
        self.wake_fd = try sgtg2.createWakeEventfd();
        self.slab_rw = try sgtg2.mmapSlabReadWrite(self.slab_fd);
        self.slab_ro = self.slab_rw;
        self.vt_slab_fd = self.slab_fd;
        self.vt_wake_fd = self.wake_fd;
        self.vt_slab_rw = self.slab_rw;
        self.writer = sgtg2.SlabWriter.init(self.slab_rw.?, id);
        self.initSlabHeaderMetrics();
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

    fn currentMetrics(self: *const Pane) sgtg2.FrameMetrics {
        return .{
            .phys_w = self.phys_w,
            .phys_h = self.phys_h,
            .scale_num = self.scale_120,
            .scale_den = 120,
            .base_font_px = self.base_font_px,
            .cell_w = self.cell_w,
            .cell_h = self.cell_h,
            .asc = self.asc,
            .ul_pos = @min(self.asc + @max(self.base_font_px / 10, 2), self.cell_h -| 1),
            .ul_th = @max(self.base_font_px / 14, 2),
            .st_pos = (self.asc * 2) / 3,
            .st_th = @max(self.base_font_px / 14, 2),
        };
    }

    /// Populate immutable initial header defaults once before handoff and seed writer metrics.
    fn initSlabHeaderMetrics(self: *Pane) void {
        const m = self.currentMetrics();
        if (self.slab_rw) |sl| {
            sl.hdr.phys_w = m.phys_w;
            sl.hdr.phys_h = m.phys_h;
            sl.hdr.scale_num = m.scale_num;
            sl.hdr.scale_den = m.scale_den;
            sl.hdr.base_font_px = m.base_font_px;
            sl.hdr.cell_w = m.cell_w;
            sl.hdr.cell_h = m.cell_h;
            sl.hdr.asc = m.asc;
            sl.hdr.ul_pos = m.ul_pos;
            sl.hdr.ul_th = m.ul_th;
            sl.hdr.st_pos = m.st_pos;
            sl.hdr.st_th = m.st_th;
        }
        self.writer.setMetrics(m);
    }

    /// Update per-frame metrics via SlabWriter (published inside the seqlock window
    /// in FrameMeta, never mutating Sgtg2SlabHeader unsynchronized).
    fn syncSlabMetrics(self: *Pane) void {
        if (self.slab_rw == null) return;
        self.writer.setMetrics(self.currentMetrics());
    }

    pub fn spawnPty(self: *Pane, cwd: []const u8, argv_in: []const []const u8, extra_env: []const []const u8) !void {
        if (cwd.len > 0) {
            const cn = @min(cwd.len, self.cwd_buf.len);
            @memcpy(self.cwd_buf[0..cn], cwd[0..cn]);
            self.cwd_len = cn;
        }
        self.spawn_argv_len = 0;
        var w: usize = 0;
        for (argv_in) |a| {
            if (w + a.len + 1 > self.spawn_argv.len) {
                w = 0;
                break;
            }
            @memcpy(self.spawn_argv[w..][0..a.len], a);
            self.spawn_argv[w + a.len] = 0;
            w += a.len + 1;
        }
        self.spawn_argv_len = w;
        const res = try pty.spawnPty(self.cols, self.rows, cwd, argv_in, extra_env, self.id, &self.osc7577_token);
        if (self.native_ctrl_fd >= 0) _ = linux.close(self.native_ctrl_fd);
        self.pty_master_fd = res.master_fd;
        self.pid = res.child_pid;
        self.native_ctrl_fd = res.native_ctrl_fd;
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

    /// The frame segel shows for this pane, whoever drew it; false before the first one.
    pub fn readSurface(self: *const Pane, out: *SurfaceText) bool {
        const slab = self.slab_ro orelse return false;
        const w = if (self.phys_w > 0) self.phys_w else @as(u32, self.cols) * self.cell_w;
        const h = if (self.phys_h > 0) self.phys_h else @as(u32, self.rows) * self.cell_h;
        return out.read(slab, w, h);
    }

    fn readSurfaceText(self: *const Pane, out_buf: []u8) usize {
        var surface: SurfaceText = undefined;
        if (!self.readSurface(&surface)) return 0;
        var used = surface.rows;
        while (used > 0 and textEnd(surface.row(used - 1)) == 0) used -= 1;
        var pos: usize = 0;
        for (0..used) |r| {
            pos += writeRowText(surface.row(r), sgtg2.ATTR_SPACER, out_buf[pos..]);
            if (pos < out_buf.len) {
                out_buf[pos] = '\n';
                pos += 1;
            }
        }
        return pos;
    }

    /// Extract visible screen (plus up to `extra_scrollback` trailing scrollback rows on primary screen)
    /// as plain UTF-8 lines with trailing spaces and blank bottom rows trimmed (for `kaj ctl read`).
    /// While a native child draws the pane that is its frame alone: our cells and scrollback hold
    /// what was there before it.
    pub fn readPlainText(self: *const Pane, extra_scrollback: usize, out_buf: []u8) usize {
        if (self.mode == .native_sgtg2) return self.readSurfaceText(out_buf);
        const cols: usize = self.cur.cols;
        const rows: usize = self.cur.rows;
        const grid = if (self.cur.alt_screen and self.alt_cells.len == self.cells.len) self.alt_cells else self.cells;
        const sb_take: usize = if (self.cur.alt_screen) 0 else @min(extra_scrollback, self.sbCount());
        var row_buf: scrollback.RowBuf = undefined;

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
                const sb = &self.scrollback.?;
                break :blk sb.read(sb.count - sb_take + ri, &row_buf).cells;
            } else blk: {
                const vr = ri - sb_take;
                const start = vr * cols;
                if (start >= grid.len) break :blk &.{};
                break :blk grid[start..@min(start + cols, grid.len)];
            };
            pos += writeRowText(row_slice, cell_attr_spacer, out_buf[pos..]);
        }
        if (pos < out_buf.len and total_rows > 0) {
            out_buf[pos] = '\n';
            pos += 1;
        }
        return pos;
    }

    /// Full scrollback history + visible primary screen as UTF-8 lines (caller frees).
    pub fn scrollbackText(self: *const Pane, gpa: std.mem.Allocator) ![]u8 {
        var out: std.ArrayListUnmanaged(u8) = .empty;
        errdefer out.deinit(gpa);

        const cols: usize = self.cur.cols;
        const rows: usize = self.cur.rows;
        const grid = self.cells;
        const sb_take = self.sbCount();
        var row_buf: scrollback.RowBuf = undefined;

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

        for (0..total_rows) |ri| {
            if (ri > 0) try out.append(gpa, '\n');
            const row_slice: []const sgtg2.TermCell = if (ri < sb_take) blk: {
                break :blk self.scrollback.?.read(ri, &row_buf).cells;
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
                if (n > 0) try out.appendSlice(gpa, u8_tmp[0..n]);
            }
        }
        if (total_rows > 0) try out.append(gpa, '\n');
        return out.toOwnedSlice(gpa);
    }

    /// Export full scrollback history + visible primary screen as UTF-8 into a read-only
    /// sealed memfd (`F_SEAL_WRITE | F_SEAL_SHRINK | F_SEAL_GROW | F_SEAL_SEAL`).
    pub fn exportScrollbackMemfd(self: *const Pane, gpa: std.mem.Allocator) !ScrollbackExport {
        const text = try self.scrollbackText(gpa);
        defer gpa.free(text);

        const fd_rc = linux.syscall2(.memfd_create, @intFromPtr("kaj-scrollback"), sgtg2.MFD_CLOEXEC | sgtg2.MFD_ALLOW_SEALING);
        if (@as(isize, @bitCast(fd_rc)) < 0) return error.MemfdFailed;
        const fd: i32 = @intCast(fd_rc);
        errdefer _ = linux.close(fd);

        var off: usize = 0;
        while (off < text.len) {
            const wrc = linux.write(fd, text[off..].ptr, text.len - off);
            const ws: isize = @bitCast(wrc);
            if (ws < 0) {
                if (linux.errno(wrc) == .INTR) continue;
                return error.WriteFailed;
            }
            if (ws == 0) return error.WriteFailed;
            off += @intCast(ws);
        }
        _ = linux.lseek(fd, 0, linux.SEEK.SET);

        const seals = kitty_gfx.F_SEAL_WRITE | sgtg2.F_SEAL_SHRINK | sgtg2.F_SEAL_GROW | sgtg2.F_SEAL_SEAL;
        const seal_rc = linux.syscall3(.fcntl, @bitCast(@as(isize, fd)), sgtg2.F_ADD_SEALS, seals);
        if (@as(isize, @bitCast(seal_rc)) < 0) return error.SealFailed;
        return .{ .fd = fd, .len = text.len };
    }

    pub fn setFocused(self: *Pane, f: bool) void {
        const changed = self.focused != f;
        self.focused = f;
        // jjui and other bubbletea apps refresh on focus-in (?1004).
        if (changed and self.mode_focus_report) self.reportFocus();
    }

    fn reportFocus(self: *Pane) void {
        self.writeReply(if (self.focused) "\x1b[I" else "\x1b[O");
    }

    pub fn scrollBy(self: *Pane, lines: i32) void {
        if (self.cur.alt_screen or self.sbCount() == 0) return;
        const cur_off: i64 = @intCast(self.scroll_offset);
        const next_off = std.math.clamp(cur_off + lines, 0, @as(i64, @intCast(self.sbCount())));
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
        const sb_off = self.viewOffset();
        if (row < sb_off) {
            var row_buf: scrollback.RowBuf = undefined;
            const cells = self.viewedHistoryRow(sb_off, row, &row_buf);
            return if (col < cells.len) cells[col] else scrollback.blank;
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

    fn isBlankCellForTrim(cell: sgtg2.TermCell) bool {
        return (cell.cp == 0 or cell.cp == ' ') and cell.bg_rgba == vt.default_bg and (cell.attrs & (vt.attr_underline | vt.attr_strikethrough | vt.attr_overline | sgtg2.ATTR_UNDERLINE_MASK | cell_link_mask)) == 0;
    }

    fn setRowWrapped(self: *Pane, row: usize, wrapped: bool) void {
        if (!self.cur.alt_screen and row < self.row_wrapped.len) {
            self.row_wrapped[row] = wrapped;
        }
    }

    /// Primary-screen rows down to the last one with content or the cursor.
    fn usedRows(self: *const Pane, cy: usize) usize {
        const cols: usize = self.cols;
        const rows: usize = self.rows;
        var last: usize = cy;
        for (0..rows) |r| {
            const roff = r * cols;
            if (roff + cols > self.cells.len) break;
            for (self.cells[roff..][0..cols]) |cell| {
                if (!isBlankCellForTrim(cell)) {
                    last = @max(last, r);
                    break;
                }
            }
            if (r < self.row_wrapped.len and self.row_wrapped[r] and r + 1 < rows) last = @max(last, r + 1);
        }
        return @min(last + 1, rows);
    }

    /// Resize primary/alt grids to `(new_cols, new_rows)`.
    /// On primary-screen width change, unwraps soft-wrapped lines across scrollback + screen
    /// and re-wraps to `new_cols` while preserving cursor position.
    pub fn resizeGrid(self: *Pane, gpa: std.mem.Allocator, new_cols_in: u16, new_rows_in: u16) !void {
        const new_cols: u16 = std.math.clamp(new_cols_in, 1, 256);
        // A slab holds MAX_CELLS and segel refuses a frame that claims more.
        const new_rows: u16 = std.math.clamp(new_rows_in, 1, @as(u16, @intCast(@min(sgtg2.MAX_ROWS, sgtg2.MAX_CELLS / new_cols))));
        if (new_cols == self.cols and new_rows == self.rows) {
            self.cur.sync_hold = false;
            return;
        }

        self.handed_back_ms = null; // a frame of the old size cannot stay

        const new_count = @as(usize, new_cols) * @as(usize, new_rows);
        const new_cells = try gpa.alloc(sgtg2.TermCell, new_count);
        errdefer gpa.free(new_cells);
        const new_alt = try gpa.alloc(sgtg2.TermCell, new_count);
        errdefer gpa.free(new_alt);
        const new_wrapped = try gpa.alloc(bool, new_rows);
        errdefer gpa.free(new_wrapped);

        self.clearSlice(new_cells);
        self.clearSlice(new_alt);
        @memset(new_wrapped, false);

        // Alt screen: simple crop/copy (no reflow)
        const copy_rows = @min(@as(usize, self.rows), @as(usize, new_rows));
        const copy_cols = @min(@as(usize, self.cols), @as(usize, new_cols));
        for (0..copy_rows) |r| {
            const old_off = r * @as(usize, self.cols);
            const new_off = r * @as(usize, new_cols);
            if (old_off + copy_cols <= self.alt_cells.len and new_off + copy_cols <= new_alt.len) {
                @memcpy(new_alt[new_off .. new_off + copy_cols], self.alt_cells[old_off .. old_off + copy_cols]);
            }
        }

        // pushScrollbackRow moves a scrolled view along with new output; rows that only
        // change place here must not, or the view runs off to the top of history.
        const view_offset = self.scroll_offset;
        self.scroll_offset = 0;
        var row_buf: scrollback.RowBuf = undefined;

        var main_cx: u16 = if (self.cur.alt_screen) self.saved_main_cur.cx else self.cur.cx;
        var main_cy: u16 = if (self.cur.alt_screen) self.saved_main_cur.cy else self.cur.cy;
        // Set while the cursor waits past a full row: the next character wraps. Dropped,
        // that character would overwrite the row's last one.
        var main_wrap = if (self.cur.alt_screen) self.saved_main_cur.pending_wrap else self.cur.pending_wrap;

        if (new_cols == self.cols) {
            // Windows get a short configure on the way to their real height (kaj reload,
            // a segel restart, a pair pane opening), so a shrink must give its rows back:
            // they go to scrollback, and a grow pulls them out again using the same rule
            // as width+height reflow (up to new_rows total on screen). Never push the
            // cursor's own row into scrollback when non-blank rows exist below it.
            const cols: usize = self.cols;
            const cy_clamped: usize = @min(@as(usize, main_cy), @as(usize, self.rows) -| 1);
            const used = self.usedRows(cy_clamped);
            const push = @min(used -| @as(usize, new_rows), cy_clamped);
            const sb_n = self.sbCount();
            const pull = @min(@as(usize, new_rows) -| used, sb_n);
            if (self.scrollback) |*sb| {
                for (0..push) |r| self.pushScrollbackRow(self.cells[r * cols ..][0..cols], self.row_wrapped[r]);
                for (0..pull) |i| {
                    const r = pull - 1 - i;
                    const row = sb.pop(&row_buf).?;
                    const len = @min(cols, row.cells.len);
                    @memcpy(new_cells[r * cols ..][0..len], row.cells[0..len]);
                    new_wrapped[r] = row.wrapped;
                }
            }
            const keep = @min(used - push, @as(usize, new_rows) - pull);
            @memcpy(new_cells[pull * cols ..][0 .. keep * cols], self.cells[push * cols ..][0 .. keep * cols]);
            @memcpy(new_wrapped[pull..][0..keep], self.row_wrapped[push..][0..keep]);
            main_cy = @intCast(cy_clamped - push + pull);
        } else {
            // Width change -> reflow primary screen + scrollback
            const old_cols: usize = self.cols;
            const sb_n = self.sbCount();

            const active_screen_rows = self.usedRows(main_cy);
            const total_in_rows = sb_n + active_screen_rows;
            const cursor_in_row: usize = sb_n + @min(@as(usize, main_cy), active_screen_rows -| 1);
            const cursor_in_col: usize = @min(@as(usize, main_cx), old_cols -| 1) + @intFromBool(main_wrap);
            main_wrap = false;

            const OutRow = struct {
                start: usize,
                len: u16,
                wrapped: bool,
            };
            var out_cells: std.ArrayListUnmanaged(sgtg2.TermCell) = .empty;
            defer out_cells.deinit(gpa);
            var out_rows: std.ArrayListUnmanaged(OutRow) = .empty;
            defer out_rows.deinit(gpa);
            var para_cells: std.ArrayListUnmanaged(sgtg2.TermCell) = .empty;
            defer para_cells.deinit(gpa);

            var new_cursor_row: usize = 0;
            var new_cursor_col: usize = 0;
            var cursor_found = false;

            var ri: usize = 0;
            while (ri < total_in_rows) {
                para_cells.clearRetainingCapacity();
                var cur_linear: ?usize = null;

                // Collect one logical paragraph (consecutive rows where wrapped == true)
                var p_end = ri;
                while (p_end < total_in_rows) {
                    const is_wrapped: bool = if (p_end < sb_n) blk: {
                        break :blk self.scrollback.?.isWrapped(p_end);
                    } else blk: {
                        const sr = p_end - sb_n;
                        break :blk if (sr < self.row_wrapped.len) self.row_wrapped[sr] else false;
                    };
                    if (!is_wrapped) break;
                    p_end += 1;
                }
                if (p_end >= total_in_rows) p_end = total_in_rows - 1;

                var r = ri;
                while (r <= p_end) : (r += 1) {
                    const is_last = (r == p_end);
                    const row_slice: []const sgtg2.TermCell = if (r < sb_n) blk: {
                        break :blk self.scrollback.?.read(r, &row_buf).cells;
                    } else blk: {
                        const sr = r - sb_n;
                        const roff = sr * old_cols;
                        break :blk self.cells[roff..@min(roff + old_cols, self.cells.len)];
                    };

                    var take_len = row_slice.len;
                    if (is_last) {
                        var trim = take_len;
                        while (trim > 0 and isBlankCellForTrim(row_slice[trim - 1])) : (trim -= 1) {}
                        if (r == cursor_in_row and cursor_in_col > trim) {
                            trim = @min(cursor_in_col, row_slice.len);
                        }
                        take_len = trim;
                    } else if (take_len > 0 and isBlankCellForTrim(row_slice[take_len - 1])) {
                        // Wide char forced wrap leaves 1 trailing blank cell at end of wrapped row;
                        // drop it if next row starts with a wide char
                        if (r + 1 <= p_end) {
                            const next_first: ?sgtg2.TermCell = if (r + 1 < sb_n) blk: {
                                var next_buf: scrollback.RowBuf = undefined;
                                const next = self.scrollback.?.read(r + 1, &next_buf).cells;
                                break :blk if (next.len > 0) next[0] else null;
                            } else blk: {
                                const nsr = (r + 1) - sb_n;
                                const nroff = nsr * old_cols;
                                break :blk if (nroff < self.cells.len) self.cells[nroff] else null;
                            };
                            if (next_first) |nf| {
                                if ((nf.attrs & cell_attr_wide) != 0) take_len -= 1;
                            }
                        }
                    }

                    if (r == cursor_in_row) {
                        cur_linear = para_cells.items.len + @min(cursor_in_col, take_len);
                    }
                    try para_cells.appendSlice(gpa, row_slice[0..take_len]);
                }

                // Re-wrap `para_cells` to `new_cols`
                const nc: usize = new_cols;
                if (para_cells.items.len == 0) {
                    if (cur_linear != null) {
                        new_cursor_row = out_rows.items.len;
                        new_cursor_col = 0;
                        cursor_found = true;
                    }
                    try out_rows.append(gpa, .{ .start = out_cells.items.len, .len = 0, .wrapped = false });
                } else {
                    var row_start = out_cells.items.len;
                    var col: usize = 0;
                    var idx: usize = 0;
                    while (idx < para_cells.items.len) {
                        const cell = para_cells.items[idx];
                        if ((cell.attrs & cell_attr_spacer) != 0) {
                            idx += 1;
                            continue;
                        }
                        const is_wide = (cell.attrs & cell_attr_wide) != 0 and nc >= 2 and (idx + 1 < para_cells.items.len and (para_cells.items[idx + 1].attrs & cell_attr_spacer) != 0);
                        const w: usize = if (is_wide) 2 else 1;
                        if (col + w > nc) {
                            try out_rows.append(gpa, .{
                                .start = row_start,
                                .len = @intCast(col),
                                .wrapped = true,
                            });
                            row_start = out_cells.items.len;
                            col = 0;
                        }
                        if (cur_linear) |cl| {
                            if (cl == idx or (is_wide and cl == idx + 1)) {
                                new_cursor_row = out_rows.items.len;
                                new_cursor_col = col;
                                cursor_found = true;
                            }
                        }
                        try out_cells.append(gpa, cell);
                        col += 1;
                        if (is_wide) {
                            try out_cells.append(gpa, para_cells.items[idx + 1]);
                            col += 1;
                            idx += 2;
                        } else {
                            idx += 1;
                        }
                    }
                    if (cur_linear) |cl| {
                        if (!cursor_found and cl >= para_cells.items.len) {
                            new_cursor_row = out_rows.items.len;
                            new_cursor_col = @min(col, nc -| 1);
                            main_wrap = col == nc and self.cur.auto_wrap;
                            cursor_found = true;
                        }
                    }
                    try out_rows.append(gpa, .{
                        .start = row_start,
                        .len = @intCast(col),
                        .wrapped = false,
                    });
                }
                ri = p_end + 1;
            }

            // Write reflowed rows back into scrollback + primary screen
            if (self.scrollback) |*sb| sb.clear();
            const total_out = out_rows.items.len;
            const raw_overflow: usize = total_out -| @as(usize, new_rows);
            const overflow: usize = if (cursor_found) @min(raw_overflow, new_cursor_row) else raw_overflow;
            if (overflow > 0 and self.scrollback != null) {
                const sb_start = if (overflow > SCROLLBACK_LINES) overflow - SCROLLBACK_LINES else 0;
                for (sb_start..overflow) |oi| {
                    const orow = out_rows.items[oi];
                    self.pushScrollbackRow(out_cells.items[orow.start .. orow.start + orow.len], orow.wrapped);
                }
            }
            const screen_rows_fill = @min(total_out - overflow, new_rows);
            for (0..screen_rows_fill) |sr| {
                const orow = out_rows.items[overflow + sr];
                const dst_off = sr * @as(usize, new_cols);
                const copy_n = @min(@as(usize, orow.len), @as(usize, new_cols));
                if (dst_off + copy_n <= new_cells.len) {
                    @memcpy(new_cells[dst_off .. dst_off + copy_n], out_cells.items[orow.start .. orow.start + copy_n]);
                }
                new_wrapped[sr] = orow.wrapped;
            }
            if (cursor_found) {
                const cy_rel: usize = if (new_cursor_row >= overflow) new_cursor_row - overflow else 0;
                main_cy = @intCast(@min(cy_rel, @as(usize, new_rows) -| 1));
                main_cx = @intCast(@min(new_cursor_col, @as(usize, new_cols) -| 1));
            } else {
                main_cx = @min(main_cx, new_cols -| 1);
                main_cy = @min(main_cy, new_rows -| 1);
            }
        }

        if (self.cells.len > 0) gpa.free(self.cells);
        if (self.alt_cells.len > 0) gpa.free(self.alt_cells);
        if (self.row_wrapped.len > 0) gpa.free(self.row_wrapped);
        self.cells = new_cells;
        self.alt_cells = new_alt;
        self.row_wrapped = new_wrapped;
        self.cols = new_cols;
        self.rows = new_rows;
        self.sel_active = false;
        self.sel_has_range = false;
        self.scroll_offset = @min(view_offset, self.sbCount());
        vt.cursor_resize(&self.cur, new_cols, new_rows);
        vt.cursor_resize(&self.saved_main_cur, new_cols, new_rows);
        if (self.cur.alt_screen) {
            self.saved_main_cur.cx = main_cx;
            self.saved_main_cur.cy = main_cy;
            self.saved_main_cur.pending_wrap = main_wrap;
        } else {
            self.cur.cx = main_cx;
            self.cur.cy = main_cy;
            self.cur.pending_wrap = main_wrap;
        }
        self.resetTabstops();
        self.full_dirty = true;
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

        const prev_phys_w: u32 = self.phys_w;
        const prev_phys_h: u32 = self.phys_h;
        const changed = (self.scale_120 != @as(u16, @intCast(sc))) or
            (prev_phys_w != phys_w) or (prev_phys_h != phys_h) or
            (new_cols != self.cols) or (new_rows != self.rows);

        self.phys_w = phys_w;
        self.phys_h = phys_h;
        self.scale_120 = @intCast(sc);
        self.base_font_px = font_px;
        self.cell_w = cell_w;
        self.cell_h = cell_h;
        self.asc = asc;
        self.pad_x = pad_x;
        self.pad_y = pad_y;
        self.syncSlabMetrics();

        if (new_cols != self.cols or new_rows != self.rows) {
            try self.resizeGrid(gpa, new_cols, new_rows);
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
        if (changed) {
            self.full_dirty = true;
            // After the winsize, so the child reads the new rows and columns with it.
            self.pushNativePlacement();
        }
    }

    /// Refresh tab title from foreground process name (argv[0], else `/proc/<pgrp>/comm`) and cwd from `/proc/<pgrp>/cwd`.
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
        if (pty.foregroundName(self.pty_master_fd, &comm_tmp)) |comm| {
            if (comm.len > 0 and !std.mem.eql(u8, self.title(), comm)) {
                self.setTitle(comm);
                self.explicit_title = false;
                return true;
            }
        }
        return false;
    }

    /// What the phone is told besides the grid.
    pub fn phoneState(self: *const Pane) phone.PaneState {
        const alt = self.cur.alt_screen;
        return .{
            .app_kind = self.appKind(),
            .alt_screen = alt,
            .predict_echo_ok = !alt and pty.echoesLines(self.pty_master_fd),
            .has_structured_val = self.last_value_edn != null,
        };
    }

    /// The foreground program: what it reported over OSC 7577, else its process. skal's report
    /// stands while the programs it starts run, so a reporter outside the foreground group
    /// does not count.
    fn appKind(self: *const Pane) sgtg2.AppKind {
        const pgrp = pty.foregroundGroup(self.pty_master_fd);
        if (pgrp == null or !pty.runsOutsideGroup(self.resume_rec.pid, pgrp.?)) {
            const reported = phone.appKindOf(self.resume_rec.arg(0));
            if (reported != .unknown) return reported;
        }
        var id: pty.ProcIdentity = .{};
        id.read(pgrp orelse return .unknown);
        return phone.appKindOfProcess(id.cmdline, id.comm);
    }

    /// The tab's program, as spawned; empty argv when it was the default shell.
    pub fn spawnArgv0(self: *const Pane) []const u8 {
        const s = self.spawn_argv[0..self.spawn_argv_len];
        return s[0 .. std.mem.indexOfScalar(u8, s, 0) orelse 0];
    }

    /// Start the same argv again in the same cwd on this pane, keeping its screen and id.
    /// `skal` instead when `fallback`.
    pub fn respawnInPlace(self: *Pane, now_ms: i64, fallback: bool) void {
        var argv_store: [8][]const u8 = undefined;
        var argc: usize = 0;
        if (fallback) {
            argv_store[0] = "skal";
            argc = 1;
        } else {
            var it = std.mem.splitScalar(u8, self.spawn_argv[0..self.spawn_argv_len], 0);
            while (it.next()) |a| {
                if (a.len == 0 or argc == argv_store.len) break;
                argv_store[argc] = a;
                argc += 1;
            }
        }
        var cwd: [512]u8 = undefined;
        const n = self.cwd_len;
        @memcpy(cwd[0..n], self.cwd_buf[0..n]);
        if (self.pty_master_fd >= 0) _ = linux.close(self.pty_master_fd);
        self.pty_master_fd = -1;
        self.exit_code = null;
        self.pty_hung_up = false;
        self.respawn_at_ms = 0;
        self.spawned_ms = now_ms;
        self.spawnPty(cwd[0..n], argv_store[0..argc], &.{}) catch {};
    }

    pub fn pollExited(self: *Pane) bool {
        if (self.exit_code == null) self.exit_code = pty.reap(self.pid);
        return self.exit_code != null;
    }

    pub fn appId(self: *const Pane) []const u8 {
        return self.app_id_buf[0..self.app_id_len];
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
    /// Keeps `vt_slab_fd`/`vt_wake_fd`/`vt_slab_rw` intact so detaching cleanly restores `.pty_vt`.
    pub fn bindNativeSgtg2(self: *Pane, slab_fd: i32, wake_fd: i32, input_fd: i32) !void {
        const ro = try sgtg2.mmapSlabReadOnly(slab_fd);
        const ring: ?*sgtg2.InputRing = if (input_fd >= 0) sgtg2.mmapInputRing(input_fd, true) catch |err| {
            sgtg2.munmapSlab(ro);
            return err;
        } else null;
        self.releaseInputRing();
        if (self.mode == .native_sgtg2) {
            if (self.slab_ro) |s| {
                if (self.vt_slab_rw == null or @intFromPtr(s) != @intFromPtr(self.vt_slab_rw.?)) {
                    sgtg2.munmapSlab(s);
                }
            }
            if (self.slab_fd >= 0 and self.slab_fd != self.vt_slab_fd) _ = linux.close(self.slab_fd);
            if (self.wake_fd >= 0 and self.wake_fd != self.vt_wake_fd) _ = linux.close(self.wake_fd);
            if (self.input_fd >= 0) _ = linux.close(self.input_fd);
        }

        self.mode = .native_sgtg2;
        self.reattach_due = false;
        self.handed_back_ms = null;
        self.slab_fd = slab_fd;
        self.wake_fd = wake_fd;
        self.input_fd = input_fd;
        self.input_ring = ring;
        self.slab_rw = null;
        self.slab_ro = ro;
        self.pushNativePlacement();
    }

    /// Give a native child the padding and cells our own grid has here, and the pane's size. Its
    /// winsize cannot say: the pixels there include the padding and what is left over of a cell,
    /// and are not sent again when only that changes.
    pub fn pushNativePlacement(self: *Pane) void {
        const ring = self.input_ring orelse return;
        _ = ring.push(.{
            .kind = @intFromEnum(sgtg2.InputKind.resize),
            .x_px = @floatFromInt(self.pad_x),
            .y_px = @floatFromInt(self.pad_y),
            .dx_px = @floatFromInt(self.cell_w),
            .dy_px = @floatFromInt(self.cell_h),
            .width = self.phys_w,
            .height = self.phys_h,
        });
    }

    fn releaseInputRing(self: *Pane) void {
        if (self.input_ring) |r| sgtg2.munmapInputRing(r);
        self.input_ring = null;
    }

    /// Convert a Wayland surface-local 24.8 logical coordinate into physical pixels
    /// (matching the coordinate space native SGTG v2 children draw in).
    fn surface256ToPhysPx(self: *const Pane, coord_256: i32) f32 {
        const px = @as(f32, @floatFromInt(self.scale_120)) / (256.0 * 120.0);
        return @as(f32, @floatFromInt(coord_256)) * px;
    }

    /// Mirror a wheel step (`lines > 0` = up into history) as `.pointer_scroll`; segel only
    /// forwards keys, so kaj is the sole source of scroll events for native children.
    /// Surface-local 24.8 in, physical pixels out (`x_px`, `y_px`, `dy_px`; Wayland sign: positive = down).
    pub fn pushNativeScroll(self: *Pane, lines: i32, x_256: i32, y_256: i32) void {
        const ring = self.input_ring orelse return;
        if (self.mode != .native_sgtg2 or lines == 0) return;
        const ch: f32 = @floatFromInt(@max(self.cell_h, 1));
        _ = ring.push(.{
            .kind = @intFromEnum(sgtg2.InputKind.pointer_scroll),
            .x_px = self.surface256ToPhysPx(x_256),
            .y_px = self.surface256ToPhysPx(y_256),
            .dy_px = -@as(f32, @floatFromInt(lines)) * ch,
        });
    }

    /// Hand a step of a left-button selection to a native child: only it knows the text its
    /// frames show, our cells hold none of it. Surface-local 24.8 in, physical pixels out (what
    /// the child draws in); a press carries its click count in `keycode`. False: not native, the
    /// selection is ours to make.
    pub fn pushNativePointer(self: *Pane, kind: enum { press, drag, release }, x_256: i32, y_256: i32, clicks: u8) bool {
        if (self.mode != .native_sgtg2) return false;
        const ring = self.input_ring orelse return true;
        _ = ring.push(.{
            .kind = @intFromEnum(if (kind == .drag) sgtg2.InputKind.pointer_motion else sgtg2.InputKind.pointer_button),
            .state = @intFromBool(kind != .release),
            .button = 0x110,
            .keycode = clicks,
            .x_px = self.surface256ToPhysPx(x_256),
            .y_px = self.surface256ToPhysPx(y_256),
        });
        return true;
    }

    /// Ask a native child to copy its selection, as the XF86Copy key. segel's own copies of keys
    /// in the ring are no help here: a remapped Cmd+C is not among them. False as above.
    pub fn pushNativeCopy(self: *Pane) bool {
        if (self.mode != .native_sgtg2) return false;
        if (self.input_ring) |ring| _ = ring.push(.{ .kind = @intFromEnum(sgtg2.InputKind.key), .state = 1, .keysym = 0x1008FF57 });
        return true;
    }

    /// Bind for the process PID, unless it has ended: nobody would draw, or detach.
    fn bindFrom(self: *Pane, pid: i32, slab_fd: i32, wake_fd: i32, input_fd: i32) !void {
        const pidfd = try openPidfd(pid);
        errdefer if (pidfd >= 0) {
            _ = linux.close(pidfd);
        };
        if (pidfdEnded(pidfd)) return error.ProcessEnded;
        try self.bindNativeSgtg2(slab_fd, wake_fd, input_fd);
        self.watchBinder(pidfd, pid);
    }

    /// Watch the process that bound the native slab. The socket's owner carries its pid
    /// across a reload, so the reload state (and its ABI) needs no field for it.
    fn watchBinder(self: *Pane, pidfd: i32, pid: i32) void {
        self.closeBinder();
        self.binder_pidfd = pidfd;
        _ = linux.fcntl(self.native_ctrl_fd, F_SETOWN, @intCast(pid));
    }

    /// Watch the binder again after a reload.
    pub fn resumeBinderWatch(self: *Pane) void {
        if (self.native_ctrl_fd < 0) return;
        pty.passSenderPid(self.native_ctrl_fd); // a pair made by an older build
        if (self.mode != .native_sgtg2) return;
        const owner: isize = @bitCast(linux.fcntl(self.native_ctrl_fd, F_GETOWN, 0));
        if (owner > 0) self.binder_pidfd = openPidfd(@intCast(owner)) catch -1;
    }

    fn closeBinder(self: *Pane) void {
        if (self.binder_pidfd >= 0) _ = linux.close(self.binder_pidfd);
        self.binder_pidfd = -1;
    }

    /// A descriptor that turns readable when PID ends; -1 when it cannot be watched.
    fn openPidfd(pid: i32) error{ProcessEnded}!i32 {
        if (pid <= 0) return -1;
        const rc = linux.pidfd_open(pid, 0);
        return switch (linux.errno(rc)) {
            .SUCCESS => @intCast(rc),
            .SRCH => error.ProcessEnded,
            else => -1,
        };
    }

    fn pidfdEnded(pidfd: i32) bool {
        var pfd = [1]linux.pollfd{.{ .fd = pidfd, .events = linux.POLL.IN, .revents = 0 }};
        return pidfd >= 0 and linux.poll(&pfd, 1, 0) == 1;
    }

    /// Leave native mode: here the terminal is current again now, for `kaj ctl read` and the
    /// phone, and segel gets it from `reattachIfDue`.
    fn leaveNative(self: *Pane, now_ms: i64) bool {
        if (!self.detachNativeSgtg2()) return false;
        self.handed_back_ms = now_ms;
        self.reattach_due = true;
        _ = self.publishIfDue(now_ms);
        return true;
    }

    /// Show the terminal in segel again after a native child left, once it has something to
    /// show. Until then segel keeps its own mapping of the child's last frame.
    pub fn reattachIfDue(self: *Pane, segel: *segel_ipc.SegelIpc, now_ms: i64) void {
        if (!self.reattach_due or self.closing_by_ms != 0 or self.handBackHolds(now_ms)) return;
        if (!vt.sync_may_publish(&self.cur, @max(now_ms, 0))) return;
        self.reattach_due = false;
        _ = self.publishIfDue(now_ms);
        _ = segel.attachPaneWithInput(self.id, self.wl_surface_id, self.slab_fd, self.wake_fd, -1);
    }

    fn handBackHolds(self: *Pane, now_ms: i64) bool {
        const since = self.handed_back_ms orelse return false;
        if (now_ms >= since and now_ms - since < hand_back_max_ms) return true;
        self.handed_back_ms = null;
        return false;
    }

    /// Revert from `.native_sgtg2` back to `.pty_vt`, restoring the intact VT slab.
    pub fn detachNativeSgtg2(self: *Pane) bool {
        if (self.mode != .native_sgtg2) return false;
        self.closeBinder();
        if (self.slab_ro) |s| {
            if (self.vt_slab_rw == null or @intFromPtr(s) != @intFromPtr(self.vt_slab_rw.?)) {
                sgtg2.munmapSlab(s);
            }
        }
        if (self.slab_fd >= 0 and self.slab_fd != self.vt_slab_fd) _ = linux.close(self.slab_fd);
        if (self.wake_fd >= 0 and self.wake_fd != self.vt_wake_fd) _ = linux.close(self.wake_fd);
        self.releaseInputRing();
        if (self.input_fd >= 0) _ = linux.close(self.input_fd);

        self.mode = .pty_vt;
        self.slab_fd = self.vt_slab_fd;
        self.wake_fd = self.vt_wake_fd;
        self.input_fd = -1;
        self.slab_rw = self.vt_slab_rw;
        self.slab_ro = self.vt_slab_rw;
        self.full_dirty = true;
        return true;
    }

    /// Persist a structured value EDN blob from a native child (`KajOp.native_value_put`)
    /// into memory and atomically to `<state_dir>/values/<pane_id>.edn` (mode 0600).
    pub fn storeNativeValue(self: *Pane, gpa: std.mem.Allocator, data: []const u8, state_dir: []const u8) !void {
        const copy = try gpa.dupe(u8, data);
        if (self.last_value_edn) |old| gpa.free(old);
        self.last_value_edn = copy;

        if (state_dir.len > 0) {
            var vdir_buf: [300]u8 = undefined;
            const vdir = std.fmt.bufPrint(&vdir_buf, "{s}/values", .{state_dir}) catch return;
            checkpoint.ensureDir0700(vdir);
            var vpath_buf: [340]u8 = undefined;
            const vpath = std.fmt.bufPrint(&vpath_buf, "{s}/{d}.edn", .{ vdir, self.id }) catch return;
            try checkpoint.writeFileAtomic0600(vpath, copy);
        }
    }

    /// Drain incoming SGTG v2 messages on `self.native_ctrl_fd` (`KAJ_NATIVE_FD` socketpair)
    /// and forward `attach_surface`/`attach_image`/`drop_image` to `segel` (rewriting `surface_id = self.id`).
    /// On EOF or disconnect, closes `native_ctrl_fd` and cleanly reverts `.native_sgtg2` -> `.pty_vt`;
    /// reverts too once the process that bound the slab has ended.
    pub fn handleNativeControl(
        self: *Pane,
        gpa: std.mem.Allocator,
        segel: *segel_ipc.SegelIpc,
        state_dir: []const u8,
        now_ms: i64,
    ) bool {
        if (self.native_ctrl_fd < 0) return false;
        var handled = false;
        var rounds: usize = 0;
        while (rounds < 32 and self.native_ctrl_fd >= 0) : (rounds += 1) {
            var fds: [sgtg2.MAX_CTRL_FDS]i32 = @splat(-1);
            const sender = pty.nextSenderPid(self.native_ctrl_fd);
            const res = sgtg2.recvMsgWithFdsAlloc(self.native_ctrl_fd, gpa, limits.value_blob_max_bytes, &fds) catch |err| {
                if (err == error.WouldBlock) break;
                // Peer closed or protocol error -> detach native mode and restore VT slab
                _ = linux.close(self.native_ctrl_fd);
                self.native_ctrl_fd = -1;
                if (self.leaveNative(now_ms)) handled = true;
                break;
            };
            defer gpa.free(res.payload);
            handled = true;

            switch (res.hdr.opcode) {
                @intFromEnum(sgtg2.KajOp.native_bind) => {
                    if (res.fd_count >= 2) {
                        const s_fd = fds[0];
                        const w_fd = fds[1];
                        const i_fd: i32 = if (res.fd_count >= 3) fds[2] else -1;
                        for (fds[@min(3, res.fd_count)..res.fd_count]) |fd| _ = linux.close(fd);
                        self.bindFrom(sender, s_fd, w_fd, i_fd) catch {
                            _ = linux.close(s_fd);
                            _ = linux.close(w_fd);
                            if (i_fd >= 0) _ = linux.close(i_fd);
                            continue;
                        };
                        _ = segel.attachPaneWithInput(self.id, self.wl_surface_id, self.slab_fd, self.wake_fd, self.input_fd);
                    } else {
                        for (0..res.fd_count) |k| _ = linux.close(fds[k]);
                    }
                },
                @intFromEnum(sgtg2.KajOp.detach_surface) => {
                    for (0..res.fd_count) |k| _ = linux.close(fds[k]);
                    _ = self.leaveNative(now_ms);
                },
                @intFromEnum(sgtg2.KajOp.attach_image) => {
                    defer {
                        for (0..res.fd_count) |k| _ = linux.close(fds[k]);
                    }
                    if (res.payload.len == @sizeOf(sgtg2.AttachImagePayload) and res.fd_count >= 1) {
                        var payload: sgtg2.AttachImagePayload = undefined;
                        @memcpy(std.mem.asBytes(&payload), res.payload);
                        payload.surface_id = self.id;
                        _ = segel.attachImage(payload, fds[0]);
                    }
                },
                @intFromEnum(sgtg2.KajOp.drop_image) => {
                    defer {
                        for (0..res.fd_count) |k| _ = linux.close(fds[k]);
                    }
                    if (res.payload.len == @sizeOf(sgtg2.DropImagePayload)) {
                        var payload: sgtg2.DropImagePayload = undefined;
                        @memcpy(std.mem.asBytes(&payload), res.payload);
                        payload.surface_id = self.id;
                        _ = segel.dropImage(payload);
                    }
                },
                @intFromEnum(sgtg2.KajOp.native_value_put) => {
                    for (0..res.fd_count) |k| _ = linux.close(fds[k]);
                    self.storeNativeValue(gpa, res.payload, state_dir) catch {};
                },
                else => {
                    for (0..res.fd_count) |k| _ = linux.close(fds[k]);
                },
            }
        }
        if (pidfdEnded(self.binder_pidfd) and self.leaveNative(now_ms)) handled = true;
        return handled;
    }

    pub fn deinit(self: *Pane, gpa: std.mem.Allocator) void {
        if (self.pid > 0) pty.sendHup(self.pid);
        _ = self.detachNativeSgtg2();
        if (self.cells.len > 0) gpa.free(self.cells);
        if (self.alt_cells.len > 0) gpa.free(self.alt_cells);
        if (self.row_wrapped.len > 0) gpa.free(self.row_wrapped);
        if (self.scrollback) |*sb| sb.deinit();
        if (self.hyperlinks) |hl| gpa.free(hl);
        if (self.kitty_gfx_state) |kg| {
            kg.deinit(gpa);
            gpa.destroy(kg);
        }
        if (self.last_value_edn) |v| gpa.free(v);
        if (self.copied) |c| gpa.free(c);
        self.osc52.deinit(gpa);
        if (self.exit_fd >= 0) _ = linux.close(self.exit_fd);
        if (self.slab_rw) |s| {
            sgtg2.munmapSlab(s);
        } else if (self.slab_ro) |s| {
            sgtg2.munmapSlab(s);
        }
        if (self.slab_fd >= 0) _ = linux.close(self.slab_fd);
        if (self.wake_fd >= 0) _ = linux.close(self.wake_fd);
        self.releaseInputRing();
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
        self.scrollback = scrollback.Scrollback.init(gpa) catch null;
    }

    /// Rows of history held.
    pub fn sbCount(self: *const Pane) usize {
        return if (self.scrollback) |*sb| sb.count else 0;
    }

    /// How many rows at the top of the view come from history.
    fn viewOffset(self: *const Pane) usize {
        return if (self.cur.alt_screen) 0 else @min(self.scroll_offset, self.sbCount());
    }

    /// The history row shown at view row `row` when `sb_off` rows of history are in view.
    fn viewedHistoryRow(self: *const Pane, sb_off: usize, row: usize, buf: *scrollback.RowBuf) []const sgtg2.TermCell {
        const sb = &self.scrollback.?;
        return sb.read(sb.count - sb_off + row, buf).cells;
    }

    pub fn pushScrollbackRow(self: *Pane, row_cells: []const sgtg2.TermCell, wrapped: bool) void {
        const sb = if (self.scrollback) |*s| s else return;
        if (!sb.push(row_cells, wrapped)) return;
        if (self.scroll_offset > 0) {
            self.scroll_offset = @min(self.scroll_offset + 1, sb.count);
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

    pub fn kittyKbFlags(self: *const Pane) u8 {
        if (self.cur.alt_screen) {
            return if (self.kitty_kb_alt_len > 0) self.kitty_kb_alt[self.kitty_kb_alt_len - 1] else 0;
        }
        return if (self.kitty_kb_main_len > 0) self.kitty_kb_main[self.kitty_kb_main_len - 1] else 0;
    }

    fn kittyKbPush(self: *Pane, flags: u8) void {
        const stack = if (self.cur.alt_screen) &self.kitty_kb_alt else &self.kitty_kb_main;
        const len_ptr = if (self.cur.alt_screen) &self.kitty_kb_alt_len else &self.kitty_kb_main_len;
        const f: u8 = flags & 0x1F;
        if (len_ptr.* >= KITTY_KB_STACK_CAP) {
            std.mem.copyForwards(u8, stack[0 .. KITTY_KB_STACK_CAP - 1], stack[1..KITTY_KB_STACK_CAP]);
            stack[KITTY_KB_STACK_CAP - 1] = f;
        } else {
            stack[len_ptr.*] = f;
            len_ptr.* += 1;
        }
    }

    fn kittyKbPop(self: *Pane, count: u16) void {
        const len_ptr = if (self.cur.alt_screen) &self.kitty_kb_alt_len else &self.kitty_kb_main_len;
        const n: u8 = @intCast(@min(count, @as(u16, len_ptr.*)));
        len_ptr.* -= n;
    }

    fn kittyKbSet(self: *Pane, flags: u8, mode: u16) void {
        const stack = if (self.cur.alt_screen) &self.kitty_kb_alt else &self.kitty_kb_main;
        const len_ptr = if (self.cur.alt_screen) &self.kitty_kb_alt_len else &self.kitty_kb_main_len;
        const f: u8 = flags & 0x1F;
        if (len_ptr.* == 0) {
            stack[0] = 0;
            len_ptr.* = 1;
        }
        const top = &stack[len_ptr.* - 1];
        switch (mode) {
            1 => top.* = f,
            2 => top.* |= f,
            3 => top.* &= ~f,
            else => {},
        }
    }

    /// Return the OSC 8 hyperlink URI attached to cell `(row, col)` on the active screen, if any.
    pub fn cellHyperlink(self: *const Pane, row: usize, col: usize) ?[]const u8 {
        const tbl = self.hyperlinks orelse return null;
        const c_usize: usize = self.cur.cols;
        if (row >= self.cur.rows or col >= c_usize) return null;
        const grid = if (self.cur.alt_screen and self.alt_cells.len == self.cells.len) self.alt_cells else self.cells;
        const idx = row * c_usize + col;
        if (idx >= grid.len) return null;
        const lid: u32 = (grid[idx].attrs & cell_link_mask) >> cell_link_shift;
        if (lid == 0 or lid > tbl.len) return null;
        const entry = &tbl[lid - 1];
        if (entry.uri_len == 0) return null;
        return entry.slice();
    }

    /// Flush queued Kitty graphics GPU image uploads/drops to `segel`.
    pub fn flushPendingImages(self: *Pane, segel: *segel_ipc.SegelIpc) void {
        if (self.kitty_gfx_state) |kg| {
            kg.flushToSegel(segel, self.id);
        }
    }

    fn ensureKittyGfx(self: *Pane) ?*kitty_gfx.KittyGfxState {
        if (self.kitty_gfx_state) |kg| return kg;
        const gpa = self.alloc orelse return null;
        const kg = gpa.create(kitty_gfx.KittyGfxState) catch return null;
        kg.* = .{};
        self.kitty_gfx_state = kg;
        return kg;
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
                    .osc_start => {
                        self.osc_len = 0;
                        if (self.alloc) |gpa| self.osc52.clearAndFree(gpa);
                        self.osc52_refused = false;
                    },
                    .osc_put => {
                        if (self.osc_len < self.osc_buf.len) {
                            self.osc_buf[self.osc_len] = @truncate(step.value);
                            self.osc_len += 1;
                        } else self.spillOsc52(@truncate(step.value));
                    },
                    .osc_end => self.handleOsc(@truncate(step.value)),
                    .apc_start => {
                        self.apc_ignoring = false;
                        self.apc_seen_first = false;
                        if (self.kitty_gfx_state) |kg| kg.apcStart();
                    },
                    .apc_put => {
                        const byte: u8 = @truncate(step.value);
                        if (!self.apc_seen_first) {
                            self.apc_seen_first = true;
                            if (byte != 'G') {
                                self.apc_ignoring = true;
                            }
                        }
                        if (!self.apc_ignoring) {
                            if (self.alloc) |gpa| {
                                if (self.ensureKittyGfx()) |kg| {
                                    kg.apcPut(gpa, byte);
                                }
                            }
                        }
                    },
                    .apc_end => {
                        if (!self.apc_ignoring) {
                            if (self.alloc) |gpa| {
                                if (self.kitty_gfx_state) |kg| {
                                    const res = kg.handleApcEnd(gpa, self.cur.cx, self.cur.cy, self.cell_w, self.cell_h);
                                    if (res.reply_len > 0) self.writeReply(res.reply());
                                    if (res.dirty) self.full_dirty = true;
                                    if (res.advance_rows > 0) {
                                        var r: u16 = 0;
                                        while (r < res.advance_rows) : (r += 1) {
                                            if (vt.cursor_linefeed(&self.cur)) {
                                                self.scrollRegionUp(self.cur.scroll_top, self.cur.scroll_bottom, 1);
                                            }
                                        }
                                        self.cur.cx = 0;
                                    }
                                }
                            }
                        }
                        self.apc_ignoring = false;
                        self.apc_seen_first = false;
                    },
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
        self.handed_back_ms = null;
        self.last_printed_cp = cp;

        if (self.cur.pending_wrap) {
            self.setRowWrapped(self.cur.cy, true);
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
        const link_bits: u32 = (@as(u32, self.cur_link_id) << cell_link_shift) & cell_link_mask;

        if (w == 2 and self.cur.cols >= 2) {
            if (self.cur.cx + 1 >= self.cur.cols) {
                if (self.cur.auto_wrap) {
                    const end_idx = vt.cursor_cell_index(&self.cur);
                    if (end_idx < grid.len) {
                        self.clearWidePartner(grid, @as(usize, self.cur.cy) * c_usize, self.cur.cx, c_usize);
                        grid[end_idx] = self.blankCell();
                        self.markRowDirty(self.cur.cy);
                    }
                    self.setRowWrapped(self.cur.cy, true);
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
                    .attrs = self.cur_attrs | cell_attr_wide | link_bits,
                };
                grid[idx + 1] = .{
                    .cp = 0,
                    .fg_rgba = cell_fg,
                    .bg_rgba = cell_bg,
                    .attrs = self.cur_attrs | cell_attr_spacer | link_bits,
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
                .attrs = self.cur_attrs | link_bits,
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
                if (self.scrollback) |*sb| sb.clear();
                self.scroll_offset = 0;
                self.mode_bracketed_paste = false;
                self.mode_focus_report = false;
                self.mode_grapheme = false;
                self.mode_report_visibility = false;
                self.mode_inband_resize = false;
                self.kitty_kb_main_len = 0;
                self.kitty_kb_alt_len = 0;
                self.cur_link_id = 0;
                if (self.kitty_gfx_state) |kg| kg.reset();
                self.dyn_fg = null;
                self.dyn_bg = null;
                self.dyn_cursor = null;
                self.palette_override = @splat(0);
                self.saved_state = .{};
                self.clearSelection();
                self.resetTabstops();
                self.clearSlice(self.cells);
                self.clearSlice(self.alt_cells);
                if (self.row_wrapped.len > 0) @memset(self.row_wrapped, false);
                self.full_dirty = true;
            },
            else => {},
        }
    }

    fn scrollRegionUp(self: *Pane, top: u16, bottom: u16, count_in: u16) void {
        if (bottom < top) return;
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
                    const wr = if (ri < self.row_wrapped.len) self.row_wrapped[ri] else false;
                    self.pushScrollbackRow(grid[roff .. roff + c], wr);
                }
            }
        }
        const shift = n * c;
        if (shift < end - start) {
            std.mem.copyForwards(sgtg2.TermCell, grid[start .. end - shift], grid[start + shift .. end]);
        }
        self.clearSlice(grid[end - shift .. end]);
        if (!self.cur.alt_screen and @as(usize, bottom) < self.row_wrapped.len) {
            const t_u: usize = top;
            const b_u: usize = bottom;
            if (n < region_rows) {
                std.mem.copyForwards(bool, self.row_wrapped[t_u .. b_u + 1 - n], self.row_wrapped[t_u + n .. b_u + 1]);
            }
            @memset(self.row_wrapped[b_u + 1 - n .. b_u + 1], false);
        }
        self.full_dirty = true;
    }

    fn scrollRegionDown(self: *Pane, top: u16, bottom: u16, count_in: u16) void {
        if (bottom < top) return;
        const c: usize = self.cur.cols;
        const region_rows: usize = @as(usize, bottom - top) + 1;
        const n: usize = @min(@max(@as(usize, count_in), 1), region_rows);
        const grid = self.activeCells();
        const start = @as(usize, top) * c;
        const end = (@as(usize, bottom) + 1) * c;
        if (end > grid.len) return;
        const shift = n * c;
        if (shift < end - start) {
            std.mem.copyBackwards(sgtg2.TermCell, grid[start + shift .. end], grid[start .. end - shift]);
        }
        self.clearSlice(grid[start .. start + shift]);
        if (!self.cur.alt_screen and @as(usize, bottom) < self.row_wrapped.len) {
            const t_u: usize = top;
            const b_u: usize = bottom;
            if (n < region_rows) {
                std.mem.copyBackwards(bool, self.row_wrapped[t_u + n .. b_u + 1], self.row_wrapped[t_u .. b_u + 1 - n]);
            }
            @memset(self.row_wrapped[t_u .. t_u + n], false);
        }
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
                    1004 => if (self.mode_focus_report) 1 else 2,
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
            if (p.intermediate == 0 and final == 'u') {
                // Kitty keyboard protocol query: CSI ? u -> CSI ? <flags> u
                var rbuf: [24]u8 = undefined;
                if (std.fmt.bufPrint(&rbuf, "\x1b[?{d}u", .{self.kittyKbFlags()})) |s| {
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
                        1004 => {
                            self.mode_focus_report = enable;
                            // As Ghostty does: a program that asks after the focus arrived would
                            // otherwise not know until the next change (a Tern pair drew its focus frame
                            // on the wrong pane).
                            if (enable) self.reportFocus();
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
                                const pw: u32 = if (self.phys_w > 0) self.phys_w else @as(u32, self.cols) * @as(u32, self.cell_w);
                                const ph: u32 = if (self.phys_h > 0) self.phys_h else @as(u32, self.rows) * @as(u32, self.cell_h);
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
                                // A program wraps its first frame, this switch included, in 2026.
                                self.cur.sync_hold = self.saved_main_cur.sync_hold;
                                self.cur.sync_hold_since_ms = self.saved_main_cur.sync_hold_since_ms;
                                self.cur.alt_screen = true;
                                self.kitty_kb_alt_len = 0;
                                self.clearSelection();
                                self.clearSlice(self.alt_cells);
                                self.full_dirty = true;
                            } else if (!enable and self.cur.alt_screen) {
                                const alt = self.cur;
                                self.cur = self.saved_main_cur;
                                self.cur.sync_hold = alt.sync_hold;
                                self.cur.sync_hold_since_ms = alt.sync_hold_since_ms;
                                self.cur.alt_screen = false;
                                if (self.mode == .pty_vt and self.handed_back_ms == null) self.handed_back_ms = now_ms;
                                self.saved_state = self.saved_main_state;
                                self.restoreCursorState();
                                // saved_state keeps where the cursor was before any resize, and
                                // a reload drops it; saved_main_cur follows both.
                                self.cur.cx = self.saved_main_cur.cx;
                                self.cur.cy = self.saved_main_cur.cy;
                                self.cur.pending_wrap = self.saved_main_cur.pending_wrap;
                                self.clearSelection();
                                self.full_dirty = true;
                            }
                        },
                        1047, 47 => {
                            if (enable and !self.cur.alt_screen) {
                                self.saved_main_cur = self.cur;
                                self.cur.alt_screen = true;
                                self.kitty_kb_alt_len = 0;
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
            } else if (p.intermediate == 0 and final == 'u') {
                // Kitty keyboard protocol push: CSI > flags u
                const flags: u8 = @truncate(vt.parser_param_raw(p, 0, 0));
                self.kittyKbPush(flags);
            }
            return;
        }
        if (p.private_prefix == '<') {
            if (p.intermediate == 0 and final == 'u') {
                // Kitty keyboard protocol pop: CSI < n u
                self.kittyKbPop(vt.parser_param(p, 0, 1));
            }
            return;
        }
        if (p.private_prefix == '=') {
            if (p.intermediate == 0 and final == 'c') {
                // DA3: Tertiary Device Attributes
                if (vt.parser_param_raw(p, 0, 0) == 0) {
                    self.writeReply("\x1bP!|00000000\x1b\\");
                }
            } else if (p.intermediate == 0 and final == 'u') {
                // Kitty keyboard protocol set/or/andnot: CSI = flags ; mode u
                const flags: u8 = @truncate(vt.parser_param_raw(p, 0, 0));
                const mode: u16 = vt.parser_param(p, 1, 1);
                self.kittyKbSet(flags, mode);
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
                const pw: u32 = if (self.phys_w > 0) self.phys_w else @as(u32, self.cols) * @as(u32, self.cell_w);
                const ph: u32 = if (self.phys_h > 0) self.phys_h else @as(u32, self.rows) * @as(u32, self.cell_h);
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
                        if (!self.cur.alt_screen and self.cur.cy < self.row_wrapped.len) {
                            @memset(self.row_wrapped[self.cur.cy..], false);
                        }
                        self.full_dirty = true;
                    },
                    1 => {
                        const end = @min(cur_idx + 1, grid.len);
                        self.clearSlice(grid[0..end]);
                        if (!self.cur.alt_screen and self.row_wrapped.len > 0) {
                            const upto = @min(@as(usize, self.cur.cy) + 1, self.row_wrapped.len);
                            @memset(self.row_wrapped[0..upto], false);
                        }
                        self.full_dirty = true;
                    },
                    2 => {
                        self.clearSlice(grid);
                        if (!self.cur.alt_screen and self.row_wrapped.len > 0) {
                            @memset(self.row_wrapped, false);
                        }
                        self.full_dirty = true;
                    },
                    3 => {
                        if (!self.cur.alt_screen) {
                            if (self.scrollback) |*sb| sb.clear();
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
                    0 => {
                        self.clearSlice(grid[cx_off..row_end]);
                        self.setRowWrapped(self.cur.cy, false);
                    },
                    1 => self.clearSlice(grid[row_off..@min(cx_off + 1, row_end)]),
                    2 => {
                        self.clearSlice(grid[row_off..row_end]);
                        self.setRowWrapped(self.cur.cy, false);
                    },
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

    fn spillOsc52(self: *Pane, b: u8) void {
        if (self.osc52_refused or !std.mem.startsWith(u8, &self.osc_buf, "52;")) return;
        const gpa = self.alloc orelse return;
        if (self.osc52.items.len == 0) self.osc52.appendSlice(gpa, &self.osc_buf) catch {
            self.osc52_refused = true;
        };
        // Cut short, the text could still decode, so too much of it is none at all.
        if (self.osc52.items.len >= OSC52_MAX_BYTES / 3 * 4 + 64) self.osc52_refused = true;
        if (!self.osc52_refused) self.osc52.append(gpa, b) catch {
            self.osc52_refused = true;
        };
        if (self.osc52_refused) self.osc52.clearAndFree(gpa);
    }

    /// OSC 52 ; selection ; base64. Only writes: answering `?` would hand the clipboard to
    /// whatever the terminal shows, such as a remote host or a file it cats.
    fn handleClipboardOsc(self: *Pane, s: []const u8) void {
        if (self.osc52_refused) return;
        const semi = std.mem.indexOfScalar(u8, s, ';') orelse return;
        const selection = s[0..semi];
        if (selection.len > 0 and std.mem.indexOfScalar(u8, selection, 'c') == null) return;
        const b64 = s[semi + 1 ..];
        const len = std.base64.standard.Decoder.calcSizeForSlice(b64) catch return;
        if (len == 0 or len > OSC52_MAX_BYTES) return;
        const gpa = self.alloc orelse return;
        const text = gpa.alloc(u8, len) catch return;
        std.base64.standard.Decoder.decode(text, b64) catch return gpa.free(text);
        if (self.copied) |old| gpa.free(old);
        self.copied = text;
    }

    fn handleOsc(self: *Pane, term: u8) void {
        if (std.mem.startsWith(u8, self.osc_buf[0..self.osc_len], "52;")) {
            const whole = if (self.osc52.items.len > 0) self.osc52.items else self.osc_buf[0..self.osc_len];
            self.handleClipboardOsc(whole[3..]);
            if (self.alloc) |gpa| self.osc52.clearAndFree(gpa);
            return;
        }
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
        } else if (std.mem.startsWith(u8, s, "8;")) {
            // OSC 8;params;uri (hyperlinks)
            const rest = s[2..];
            const semi = std.mem.indexOfScalar(u8, rest, ';') orelse return;
            const params = rest[0..semi];
            const uri = rest[semi + 1 ..];
            if (uri.len == 0) {
                self.cur_link_id = 0;
                return;
            }
            const gpa = self.alloc orelse return;
            if (self.hyperlinks == null) {
                const tbl = gpa.alloc(HyperlinkEntry, MAX_HYPERLINKS) catch return;
                @memset(tbl, .{});
                self.hyperlinks = tbl;
            }
            const tbl = self.hyperlinks.?;
            var id_hash: u64 = 0;
            var pit = std.mem.splitScalar(u8, params, ':');
            while (pit.next()) |kv| {
                if (std.mem.startsWith(u8, kv, "id=")) {
                    id_hash = std.hash.Wyhash.hash(0, kv[3..]);
                    break;
                }
            }
            const capped_uri = uri[0..@min(uri.len, MAX_HYPERLINK_URI)];
            for (tbl, 0..) |*e, idx| {
                if (e.uri_len == capped_uri.len and e.id_hash == id_hash and std.mem.eql(u8, e.slice(), capped_uri)) {
                    self.cur_link_id = @intCast(idx + 1);
                    return;
                }
            }
            const slot_idx: usize = self.hyperlink_next % MAX_HYPERLINKS;
            self.hyperlink_next = @intCast((slot_idx + 1) % MAX_HYPERLINKS);
            tbl[slot_idx] = .{ .uri_len = @intCast(capped_uri.len), .id_hash = id_hash };
            @memcpy(tbl[slot_idx].uri[0..capped_uri.len], capped_uri);
            self.cur_link_id = @intCast(slot_idx + 1);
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
                const next: osc7577.ResumeRecord = if (rec.clear) .{} else rec;
                if (!osc7577.sameResume(&self.resume_rec, &next)) self.resume_dirty = true;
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
        if (!self.reattach_due and self.handBackHolds(now_ms)) return null;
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
        const sb_off = self.viewOffset();
        var row_buf: scrollback.RowBuf = undefined;
        for (0..r_usize) |row| {
            const dst_row = row * c_usize;
            if (dst_row + c_usize > n) break;
            if (row < sb_off) {
                const src = self.viewedHistoryRow(sb_off, row, &row_buf);
                for (0..c_usize) |col| {
                    const cell = if (col < src.len) src[col] else scrollback.blank;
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

        if (self.kitty_gfx_state) |kg| {
            slot.meta.image_count = kg.emitPlacements(slot, self.pad_x, self.pad_y, self.cell_w, self.cell_h, sb_off);
        } else {
            slot.meta.image_count = 0;
        }

        const pub_full = self.full_dirty;
        const pub_dirty = slot.meta.row_dirty;
        const gen = self.writer.commitFrame();
        self.phone_client.onPaneUpdated(gen, pub_dirty, pub_full);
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
