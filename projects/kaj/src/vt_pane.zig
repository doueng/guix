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
    cells: []sgtg2.TermCell = &.{},
    alt_cells: []sgtg2.TermCell = &.{},
    dirty_rows: [8]u64 = @splat(0),
    full_dirty: bool = true,

    osc_buf: [limits.osc7577_max_bytes]u8 = @splat(0),
    osc_len: usize = 0,

    // Metadata, OSC 7501 status, OSC 7577 verified resume, & skal value store
    title_buf: [128]u8 = @splat(0),
    title_len: usize = 0,
    cwd_buf: [512]u8 = @splat(0),
    cwd_len: usize = 0,
    agent_status: AgentStatus = .idle,
    osc7577_token: [43]u8 = @splat(0),
    resume_rec: osc7577.ResumeRecord = .{},
    last_value_edn: ?[]u8 = null,
    laptop_mapped: bool = true,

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
        self.slab_rw.?.hdr.base_font_px = 20;
        self.slab_rw.?.hdr.cell_w = 12;
        self.slab_rw.?.hdr.cell_h = 24;
        self.setTitle("skal");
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
        if (self.cells.len > 0) gpa.free(self.cells);
        if (self.alt_cells.len > 0) gpa.free(self.alt_cells);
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
        const shift = n * c;
        if (shift < end - start) {
            std.mem.copyBackwards(sgtg2.TermCell, grid[start + shift .. end], grid[start .. end - shift]);
        }
        self.clearSlice(grid[start .. start + shift]);
        self.full_dirty = true;
    }

    fn handleCsi(self: *Pane, final: u8, now_ms: i64) void {
        const p = &self.parser;
        if (p.private_prefix == '?') {
            if (final == 'h' or final == 'l') {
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

        const grid = self.activeCells();
        const c: usize = self.cur.cols;
        switch (final) {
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
        var any_dirty = self.full_dirty;
        if (!any_dirty) {
            for (self.dirty_rows) |w| if (w != 0) {
                any_dirty = true;
                break;
            };
        }
        if (!any_dirty) return null;

        const grid = self.activeCells();
        const slot = self.writer.beginFrame();
        const n = @min(grid.len, sgtg2.MAX_CELLS);
        slot.meta.flags = sgtg2.FLAG_READY | sgtg2.FLAG_FOCUSED | sgtg2.FLAG_OPAQUE |
            (if (self.cur.cursor_visible) sgtg2.FLAG_CURSOR_VIS else 0) |
            (if (self.full_dirty) sgtg2.FLAG_FULL_DAMAGE else 0);
        slot.meta.cols = self.cur.cols;
        slot.meta.rows = self.cur.rows;
        slot.meta.cell_count = @intCast(n);
        slot.meta.cursor_x_px = @floatFromInt(@as(u32, self.cur.cx) * 12);
        slot.meta.cursor_y_px = @floatFromInt(@as(u32, self.cur.cy) * 24);
        slot.meta.cursor_w_px = 12;
        slot.meta.cursor_h_px = 24;
        slot.meta.cursor_style = sgtg2.CURSOR_BLOCK;
        slot.meta.bg_rgba = self.bg_rgba;
        slot.meta.fg_rgba = self.fg_rgba;
        slot.meta.row_dirty = if (self.full_dirty) @splat(std.math.maxInt(u64)) else self.dirty_rows;
        @memcpy(slot.cells[0..n], grid[0..n]);

        const gen = self.writer.commitFrame();
        self.full_dirty = false;
        self.dirty_rows = @splat(0);
        if (self.wake_fd >= 0) sgtg2.signalWake(self.wake_fd);
        return gen;
    }
};
