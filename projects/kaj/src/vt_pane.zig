//! Dual-mode Kaj Pane:
//!   - `.pty_vt`: POSIX PTY + bounded 4 MiB drain + DEC 2026 sync hold (1000 ms)
//!     + OSC 7501 agent status + OSC 7577 verified resume + VT cell renderer
//!     publishing directly into a triple-buffered sealed SGTG v2 slab.
//!   - `.native_sgtg2`: zero-copy SGTG v2 slab/wake_efd/input_fd received via
//!     SCM_RIGHTS from native `tern` or `skal` and forwarded straight to `segel`,
//!     while mapped read-only in `kaj` for hints, search, and phone delta-sync.
const std = @import("std");
const linux = std.os.linux;
const sgtg2 = @import("sgtg2");
const limits = @import("limits.zig");
const osc7577 = @import("osc7577.zig");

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

const VtParseState = enum(u8) {
    ground,
    esc,
    csi,
    osc,
    osc_esc,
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

    // Terminal grid state (for .pty_vt mode)
    cols: u16 = 120,
    rows: u16 = 40,
    cx: u16 = 0,
    cy: u16 = 0,
    fg_rgba: u32 = 0xFFE5E9F0,
    bg_rgba: u32 = 0xFF141820,
    cur_attrs: u32 = 0,
    cells: []sgtg2.TermCell = &.{},
    dirty_rows: [8]u64 = @splat(0),
    full_dirty: bool = true,

    // DEC 2026 synchronized output hold (1000 ms timeout)
    sync_hold: bool = false,
    sync_hold_since_ms: i64 = 0,

    // VT parser state
    vt_state: VtParseState = .ground,
    csi_buf: [64]u8 = @splat(0),
    csi_len: usize = 0,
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
        self.* = .{
            .used = true,
            .id = id,
            .mode = .pty_vt,
            .cols = cols,
            .rows = rows,
        };
        osc7577.generateToken(&self.osc7577_token);
        const count = @min(@as(usize, cols) * @as(usize, rows), sgtg2.MAX_CELLS);
        self.cells = try gpa.alloc(sgtg2.TermCell, count);
        for (self.cells) |*cell| {
            cell.* = .{ .cp = ' ', .fg_rgba = self.fg_rgba, .bg_rgba = self.bg_rgba, .attrs = 0 };
        }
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

    /// Attach a native SGTG v2 child (tern/skal) using the exact fds it sent via SCM_RIGHTS (zero copy).
    pub fn bindNativeSgtg2(self: *Pane, slab_fd: i32, wake_fd: i32, input_fd: i32) !void {
        const ro = try sgtg2.mmapSlabReadOnly(slab_fd);
        // Clean up any prior PTY slab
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

    /// Close-confirmation guard level for tabs.malm (0=idle, 1=editor, 2=working, 3=blocked).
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

    /// Feed raw PTY bytes into the VT parser (honoring DEC 2026 sync, OSC 2, OSC 7501, OSC 7577).
    pub fn feedVt(self: *Pane, bytes: []const u8, now_ms: i64) void {
        const capped = bytes[0..@min(bytes.len, limits.drain_max_bytes)];
        for (capped) |b| {
            switch (self.vt_state) {
                .ground => {
                    if (b == 0x1b) {
                        self.vt_state = .esc;
                    } else if (b == '\r') {
                        self.cx = 0;
                    } else if (b == '\n') {
                        self.newline();
                    } else if (b == 0x08) {
                        if (self.cx > 0) self.cx -= 1;
                    } else if (b >= 0x20 and b < 0x7f) {
                        self.putChar(b);
                    }
                },
                .esc => {
                    if (b == '[') {
                        self.vt_state = .csi;
                        self.csi_len = 0;
                    } else if (b == ']') {
                        self.vt_state = .osc;
                        self.osc_len = 0;
                    } else {
                        self.vt_state = .ground;
                    }
                },
                .csi => {
                    if (b >= 0x40 and b <= 0x7e) {
                        self.handleCsi(b, now_ms);
                        self.vt_state = .ground;
                    } else if (self.csi_len < self.csi_buf.len) {
                        self.csi_buf[self.csi_len] = b;
                        self.csi_len += 1;
                    }
                },
                .osc => {
                    if (b == 0x07) {
                        self.handleOsc();
                        self.vt_state = .ground;
                    } else if (b == 0x1b) {
                        self.vt_state = .osc_esc;
                    } else if (self.osc_len < self.osc_buf.len) {
                        self.osc_buf[self.osc_len] = b;
                        self.osc_len += 1;
                    }
                },
                .osc_esc => {
                    if (b == '\\') {
                        self.handleOsc();
                    }
                    self.vt_state = .ground;
                },
            }
        }
    }

    fn putChar(self: *Pane, ch: u32) void {
        if (self.cx >= self.cols) {
            self.cx = 0;
            self.newline();
        }
        const idx = @as(usize, self.cy) * @as(usize, self.cols) + @as(usize, self.cx);
        if (idx < self.cells.len) {
            self.cells[idx] = .{
                .cp = ch,
                .fg_rgba = self.fg_rgba,
                .bg_rgba = self.bg_rgba,
                .attrs = self.cur_attrs,
            };
            self.markRowDirty(self.cy);
        }
        self.cx += 1;
    }

    fn newline(self: *Pane) void {
        if (self.cy + 1 < self.rows) {
            self.cy += 1;
        } else if (self.rows > 1) {
            // Scroll up 1 row
            const c = @as(usize, self.cols);
            const total = @as(usize, self.rows) * c;
            if (total <= self.cells.len) {
                std.mem.copyForwards(sgtg2.TermCell, self.cells[0 .. total - c], self.cells[c..total]);
                for (self.cells[total - c .. total]) |*cell| {
                    cell.* = .{ .cp = ' ', .fg_rgba = self.fg_rgba, .bg_rgba = self.bg_rgba, .attrs = 0 };
                }
                self.full_dirty = true;
            }
        }
    }

    fn handleCsi(self: *Pane, final: u8, now_ms: i64) void {
        const params = self.csi_buf[0..self.csi_len];
        // DEC mode 2026 synchronized output hold
        if (std.mem.eql(u8, params, "?2026")) {
            if (final == 'h') {
                self.sync_hold = true;
                self.sync_hold_since_ms = now_ms;
            } else if (final == 'l') {
                self.sync_hold = false;
            }
            return;
        }
        switch (final) {
            'H', 'f' => {
                // Cursor position row;col (1-based)
                var r: u16 = 1;
                var c: u16 = 1;
                if (std.mem.indexOfScalar(u8, params, ';')) |semi| {
                    r = std.fmt.parseInt(u16, params[0..semi], 10) catch 1;
                    c = std.fmt.parseInt(u16, params[semi + 1 ..], 10) catch 1;
                } else if (params.len > 0) {
                    r = std.fmt.parseInt(u16, params, 10) catch 1;
                }
                self.cy = @min(r -| 1, self.rows -| 1);
                self.cx = @min(c -| 1, self.cols -| 1);
            },
            'J' => {
                // Clear screen
                if (std.mem.eql(u8, params, "2") or params.len == 0) {
                    for (self.cells) |*cell| cell.* = .{ .cp = ' ', .fg_rgba = self.fg_rgba, .bg_rgba = self.bg_rgba, .attrs = 0 };
                    self.full_dirty = true;
                }
            },
            'K' => {
                // Clear to end of line
                const row_off = @as(usize, self.cy) * @as(usize, self.cols);
                var x = self.cx;
                while (x < self.cols and row_off + x < self.cells.len) : (x += 1) {
                    self.cells[row_off + x] = .{ .cp = ' ', .fg_rgba = self.fg_rgba, .bg_rgba = self.bg_rgba, .attrs = 0 };
                }
                self.markRowDirty(self.cy);
            },
            'm' => {
                if (params.len == 0 or std.mem.eql(u8, params, "0")) {
                    self.cur_attrs = 0;
                    self.fg_rgba = 0xFFE5E9F0;
                    self.bg_rgba = 0xFF141820;
                } else if (std.mem.eql(u8, params, "1")) {
                    self.cur_attrs |= sgtg2.ATTR_BOLD;
                } else if (std.mem.eql(u8, params, "3")) {
                    self.cur_attrs |= sgtg2.ATTR_ITALIC;
                }
            },
            else => {},
        }
    }

    fn handleOsc(self: *Pane) void {
        const s = self.osc_buf[0..self.osc_len];
        if (std.mem.startsWith(u8, s, "2;") or std.mem.startsWith(u8, s, "0;")) {
            self.setTitle(s[2..]);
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
        if (self.sync_hold) {
            if (now_ms - self.sync_hold_since_ms < limits.sync_hold_timeout_ms) return null;
            self.sync_hold = false; // TigerStyle timeout force-release
        }
        var any_dirty = self.full_dirty;
        if (!any_dirty) {
            for (self.dirty_rows) |w| if (w != 0) {
                any_dirty = true;
                break;
            };
        }
        if (!any_dirty) return null;

        const slot = self.writer.beginFrame();
        const n = @min(self.cells.len, sgtg2.MAX_CELLS);
        slot.meta.flags = sgtg2.FLAG_READY | sgtg2.FLAG_FOCUSED | sgtg2.FLAG_OPAQUE | sgtg2.FLAG_CURSOR_VIS |
            (if (self.full_dirty) sgtg2.FLAG_FULL_DAMAGE else 0);
        slot.meta.cols = self.cols;
        slot.meta.rows = self.rows;
        slot.meta.cell_count = @intCast(n);
        slot.meta.cursor_x_px = @floatFromInt(@as(u32, self.cx) * 12);
        slot.meta.cursor_y_px = @floatFromInt(@as(u32, self.cy) * 24);
        slot.meta.cursor_w_px = 12;
        slot.meta.cursor_h_px = 24;
        slot.meta.cursor_style = sgtg2.CURSOR_BLOCK;
        slot.meta.bg_rgba = self.bg_rgba;
        slot.meta.fg_rgba = self.fg_rgba;
        slot.meta.row_dirty = if (self.full_dirty) @splat(std.math.maxInt(u64)) else self.dirty_rows;
        @memcpy(slot.cells[0..n], self.cells[0..n]);

        const gen = self.writer.commitFrame();
        self.full_dirty = false;
        self.dirty_rows = @splat(0);
        if (self.wake_fd >= 0) sgtg2.signalWake(self.wake_fd);
        return gen;
    }
};
