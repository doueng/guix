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

fn mapColorToSgtg2(argb: u32, is_bg: bool) u32 {
    if (argb == vt.default_bg) return if (is_bg) mocha_bg_rgba else mocha_bg_opaque_rgba;
    if (argb == vt.default_fg) return mocha_fg_rgba;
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
    if ((vt_attrs & vt.attr_underline) != 0) out |= (@as(u32, 1) << sgtg2.ATTR_UNDERLINE_SHIFT);
    if ((vt_attrs & vt.attr_strikethrough) != 0) out |= sgtg2.ATTR_STRIKETHROUGH;
    if (custom_bg) out |= sgtg2.ATTR_BG_CUSTOM;
    return out;
}

const SCROLLBACK_LINES: usize = 256;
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

    // Scrollback ring (allocated lazily on first scroll to keep unit tests tiny)
    scrollback: ?[]sgtg2.TermCell = null,
    sb_cols: u16 = 0,
    sb_head: usize = 0,
    sb_count: usize = 0,
    scroll_offset: usize = 0,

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
        self.setTitle("skal");
        self.explicit_title = false;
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
        if (total > 0 and self.scroll_offset > 0) {
            self.scroll_offset = 0;
            self.full_dirty = true;
        }
        return total > 0;
    }

    pub fn writeInput(self: *Pane, bytes: []const u8) void {
        if (self.scroll_offset > 0) {
            self.scroll_offset = 0;
            self.full_dirty = true;
        }
        if (self.pty_master_fd >= 0) pty.writeAll(self.pty_master_fd, bytes);
    }

    pub fn setFocused(self: *Pane, f: bool) void {
        if (self.focused != f) {
            self.focused = f;
            self.full_dirty = true;
        }
    }

    pub fn scrollBy(self: *Pane, lines: i32) void {
        if (self.cur.alt_screen or self.sb_count == 0) return;
        const cur_off: i64 = @intCast(self.scroll_offset);
        const next_off = std.math.clamp(cur_off + lines, 0, @as(i64, @intCast(self.sb_count)));
        const next_u: usize = @intCast(next_off);
        if (next_u != self.scroll_offset) {
            self.scroll_offset = next_u;
            self.full_dirty = true;
        }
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
            vt.cursor_resize(&self.cur, new_cols, new_rows);
            vt.cursor_resize(&self.saved_main_cur, new_cols, new_rows);
            pty.setWinsize(self.pty_master_fd, new_cols, new_rows, @intCast(@min(phys_w, 65535)), @intCast(@min(phys_h, 65535)));
        }
        self.full_dirty = true;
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
        self.scrollback = gpa.alloc(sgtg2.TermCell, SCROLLBACK_LINES * SCROLLBACK_MAX_COLS) catch null;
        if (self.scrollback) |sb| self.clearSlice(sb);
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
                .osc_end => self.handleOsc(),
            }
        }
    }

    fn putChar(self: *Pane, cp: u32) void {
        if (self.cur.pending_wrap) {
            self.cur.cx = 0;
            self.cur.pending_wrap = false;
            if (vt.cursor_linefeed(&self.cur)) {
                self.scrollRegionUp(self.cur.scroll_top, self.cur.scroll_bottom, 1);
            }
        }
        const idx = vt.cursor_cell_index(&self.cur);
        const grid = self.activeCells();
        if (idx < grid.len) {
            const inv = (self.cur_attrs & vt.attr_inverse) != 0;
            grid[idx] = .{
                .cp = cp,
                .fg_rgba = if (inv) self.bg_rgba else self.fg_rgba,
                .bg_rgba = if (inv) self.fg_rgba else self.bg_rgba,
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
                const next_tab: u16 = ((self.cur.cx / 8) + 1) * 8;
                self.cur.cx = @min(next_tab, self.cur.cols -| 1);
                self.cur.pending_wrap = false;
            },
            else => {},
        }
    }

    fn handleEsc(self: *Pane, final: u8) void {
        switch (final) {
            '7' => vt.cursor_save(&self.cur),
            '8' => vt.cursor_restore(&self.cur),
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
        if (!self.cur.alt_screen and top == 0) {
            for (0..n) |ri| {
                const ro = ri * c;
                if (ro + c <= grid.len) self.pushScrollbackRow(grid[ro .. ro + c]);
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
        if (!self.cur.alt_screen and top == 0) {
            for (0..n) |ri| {
                const ro = ri * c;
                if (ro + c <= grid.len) self.pushScrollbackRow(grid[ro .. ro + c]);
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
                    2026 => if (self.cur.sync_hold) 1 else 2,
                    25 => if (self.cur.cursor_visible) 1 else 2,
                    7 => if (self.cur.auto_wrap) 1 else 2,
                    1049, 1047, 47 => if (self.cur.alt_screen) 1 else 2,
                    else => 0,
                };
                var rbuf: [32]u8 = undefined;
                if (std.fmt.bufPrint(&rbuf, "\x1b[?{d};{d}$y", .{ mode, status })) |s| {
                    self.writeReply(s);
                } else |_| {}
                return;
            }
            if (p.intermediate == 0 and (final == 'h' or final == 'l')) {
                const enable = (final == 'h');
                const n = @max(p.param_count, 1);
                for (0..n) |i| {
                    const mode = vt.parser_param_raw(p, i, 0);
                    switch (mode) {
                        25 => self.cur.cursor_visible = enable,
                        7 => self.cur.auto_wrap = enable,
                        2026 => {
                            self.cur.sync_hold = enable;
                            if (enable) self.cur.sync_hold_since_ms = @max(now_ms, 0);
                        },
                        1049, 1047, 47 => {
                            if (enable and !self.cur.alt_screen) {
                                self.saved_main_cur = self.cur;
                                self.cur = vt.cursor_init(self.cols, self.rows);
                                self.cur.alt_screen = true;
                                self.clearSlice(self.alt_cells);
                                self.full_dirty = true;
                            } else if (!enable and self.cur.alt_screen) {
                                self.cur = self.saved_main_cur;
                                self.cur.alt_screen = false;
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
            }
            return;
        }
        if (p.private_prefix != 0) return;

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
                    var rbuf: [32]u8 = undefined;
                    if (std.fmt.bufPrint(&rbuf, "\x1b[{d};{d}R", .{ self.cur.cy + 1, self.cur.cx + 1 })) |s| {
                        self.writeReply(s);
                    } else |_| {}
                }
            },
            'A' => vt.cursor_move_up(&self.cur, vt.parser_param(p, 0, 1)),
            'B' => vt.cursor_move_down(&self.cur, vt.parser_param(p, 0, 1)),
            'C' => vt.cursor_move_right(&self.cur, vt.parser_param(p, 0, 1)),
            'D' => vt.cursor_move_left(&self.cur, vt.parser_param(p, 0, 1)),
            'E' => {
                self.cur.cx = 0;
                vt.cursor_move_down(&self.cur, vt.parser_param(p, 0, 1));
            },
            'F' => {
                self.cur.cx = 0;
                vt.cursor_move_up(&self.cur, vt.parser_param(p, 0, 1));
            },
            'G', '`' => vt.cursor_move_to(&self.cur, self.cur.cy + 1, vt.parser_param(p, 0, 1)),
            'd' => vt.cursor_move_to(&self.cur, vt.parser_param(p, 0, 1), self.cur.cx + 1),
            'H', 'f' => vt.cursor_move_to(&self.cur, vt.parser_param(p, 0, 1), vt.parser_param(p, 1, 1)),
            's' => vt.cursor_save(&self.cur),
            'u' => vt.cursor_restore(&self.cur),
            'r' => vt.cursor_set_scroll_region(&self.cur, vt.parser_param_raw(p, 0, 1), vt.parser_param_raw(p, 1, 0)),
            'S' => self.scrollRegionUp(self.cur.scroll_top, self.cur.scroll_bottom, vt.parser_param(p, 0, 1)),
            'T' => self.scrollRegionDown(self.cur.scroll_top, self.cur.scroll_bottom, vt.parser_param(p, 0, 1)),
            'L' => {
                if (self.cur.cy >= self.cur.scroll_top and self.cur.cy <= self.cur.scroll_bottom) {
                    self.scrollRegionDown(self.cur.cy, self.cur.scroll_bottom, vt.parser_param(p, 0, 1));
                }
            },
            'M' => {
                if (self.cur.cy >= self.cur.scroll_top and self.cur.cy <= self.cur.scroll_bottom) {
                    self.scrollRegionUp(self.cur.cy, self.cur.scroll_bottom, vt.parser_param(p, 0, 1));
                }
            },
            'J' => {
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
                    2, 3 => {
                        self.clearSlice(grid);
                        self.full_dirty = true;
                    },
                    else => {},
                }
            },
            'K' => {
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
                const n: usize = vt.parser_param(p, 0, 1);
                const row_off = @as(usize, self.cur.cy) * c;
                const start = @min(row_off + self.cur.cx, grid.len);
                const end = @min(start + n, @min(row_off + c, grid.len));
                self.clearSlice(grid[start..end]);
                self.markRowDirty(self.cur.cy);
            },
            '@' => {
                // ICH: insert blank characters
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
            const code = p.params[i];
            switch (code) {
                0 => {
                    self.cur_attrs = 0;
                    self.fg_rgba = vt.default_fg;
                    self.bg_rgba = vt.default_bg;
                },
                1 => self.cur_attrs |= vt.attr_bold,
                2 => self.cur_attrs |= vt.attr_dim,
                3 => self.cur_attrs |= vt.attr_italic,
                4 => self.cur_attrs |= vt.attr_underline,
                7 => self.cur_attrs |= vt.attr_inverse,
                9 => self.cur_attrs |= vt.attr_strikethrough,
                22 => self.cur_attrs &= ~(vt.attr_bold | vt.attr_dim),
                23 => self.cur_attrs &= ~vt.attr_italic,
                24 => self.cur_attrs &= ~vt.attr_underline,
                27 => self.cur_attrs &= ~vt.attr_inverse,
                29 => self.cur_attrs &= ~vt.attr_strikethrough,
                30...37 => self.fg_rgba = vt.xterm_color256(@intCast(code - 30)),
                38 => {
                    if (i + 2 < p.param_count and p.params[i + 1] == 5) {
                        self.fg_rgba = vt.xterm_color256(@truncate(p.params[i + 2]));
                        i += 2;
                    } else if (p.used_colon and i + 5 < p.param_count and p.params[i + 1] == 2) {
                        // ISO-8613-3 colon form: 38:2:<colorspace>:R:G:B
                        self.fg_rgba = vt.pack_rgba(@truncate(p.params[i + 3]), @truncate(p.params[i + 4]), @truncate(p.params[i + 5]));
                        i += 5;
                    } else if (i + 4 < p.param_count and p.params[i + 1] == 2) {
                        self.fg_rgba = vt.pack_rgba(@truncate(p.params[i + 2]), @truncate(p.params[i + 3]), @truncate(p.params[i + 4]));
                        i += 4;
                    }
                },
                39 => self.fg_rgba = vt.default_fg,
                40...47 => self.bg_rgba = vt.xterm_color256(@intCast(code - 40)),
                48 => {
                    if (i + 2 < p.param_count and p.params[i + 1] == 5) {
                        self.bg_rgba = vt.xterm_color256(@truncate(p.params[i + 2]));
                        i += 2;
                    } else if (p.used_colon and i + 5 < p.param_count and p.params[i + 1] == 2) {
                        self.bg_rgba = vt.pack_rgba(@truncate(p.params[i + 3]), @truncate(p.params[i + 4]), @truncate(p.params[i + 5]));
                        i += 5;
                    } else if (i + 4 < p.param_count and p.params[i + 1] == 2) {
                        self.bg_rgba = vt.pack_rgba(@truncate(p.params[i + 2]), @truncate(p.params[i + 3]), @truncate(p.params[i + 4]));
                        i += 4;
                    }
                },
                49 => self.bg_rgba = vt.default_bg,
                90...97 => self.fg_rgba = vt.xterm_color256(@intCast(code - 90 + 8)),
                100...107 => self.bg_rgba = vt.xterm_color256(@intCast(code - 100 + 8)),
                else => {},
            }
        }
    }

    fn handleOsc(self: *Pane) void {
        const s = self.osc_buf[0..self.osc_len];
        if (std.mem.startsWith(u8, s, "2;") or std.mem.startsWith(u8, s, "0;")) {
            self.setTitle(s[2..]);
        } else if (std.mem.startsWith(u8, s, "7;file://")) {
            // OSC 7 CWD reporting: file://host/path
            const rest = s["7;file://".len..];
            if (std.mem.indexOfScalar(u8, rest, '/')) |slash| {
                const path = rest[slash..];
                const cn = @min(path.len, self.cwd_buf.len);
                @memcpy(self.cwd_buf[0..cn], path[0..cn]);
                self.cwd_len = cn;
            }
        } else if (std.mem.eql(u8, s, "10;?")) {
            self.writeReply("\x1b]10;rgb:cdcd/d6d6/f4f4\x07");
        } else if (std.mem.eql(u8, s, "11;?")) {
            self.writeReply("\x1b]11;rgb:1e1e/1e1e/2e2e\x07");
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
        slot.meta.cursor_rgba = mocha_cursor_rgba;
        slot.meta.bg_rgba = mocha_bg_rgba;
        slot.meta.fg_rgba = mocha_fg_rgba;
        slot.meta.row_dirty = if (self.full_dirty) @splat(std.math.maxInt(u64)) else self.dirty_rows;

        // Publish rows (supporting scrollback view when scroll_offset > 0) with ARGB->RGBA + dim + attr conversion
        const sb_off = if (self.cur.alt_screen) 0 else @min(self.scroll_offset, self.sb_count);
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
                    const custom_bg = cell.bg_rgba != vt.default_bg;
                    var fg_out = mapColorToSgtg2(cell.fg_rgba, false);
                    const bg_out = mapColorToSgtg2(cell.bg_rgba, true);
                    if ((cell.attrs & vt.attr_dim) != 0) {
                        fg_out = blendFaintRgba(fg_out, if (custom_bg) bg_out else mocha_bg_opaque_rgba);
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
                    const custom_bg = cell.bg_rgba != vt.default_bg;
                    var fg_out = mapColorToSgtg2(cell.fg_rgba, false);
                    const bg_out = mapColorToSgtg2(cell.bg_rgba, true);
                    if ((cell.attrs & vt.attr_dim) != 0) {
                        fg_out = blendFaintRgba(fg_out, if (custom_bg) bg_out else mocha_bg_opaque_rgba);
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
