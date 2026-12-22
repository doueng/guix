//! Zero-downtime `kaj server --exec-reload` state serialization and restoration via memfd.
//!
//! Preserves `listen_fd`, tab strip, pane metadata, PTY/native/slab/wake/input fds,
//! primary + alt screens, soft-wrap flags, scrollback history, and structured values
//! across `execve("/proc/self/exe", ...)`.
const std = @import("std");
const linux = std.os.linux;
const sgtg2 = @import("sgtg2");
const limits = @import("limits.zig");
const tabs = @import("tabs_malm.zig");
const vt = @import("vt_malm.zig");
const vt_pane = @import("vt_pane.zig");
const osc7577 = @import("osc7577.zig");
const lifecycle = @import("lifecycle_core_malm.zig");

pub const MAGIC: u32 = 0x31524A4B; // "KJR1"
pub const VERSION: u32 = 2;

/// The old daemon writes this state and a different build reads it, so both must
/// agree on every type the memfd carries as raw bytes, the limits that bound it,
/// and the slab layout the new process maps from the old one's fds. `kaj reload`
/// and the daemon compare it before exec; the header carries it so a build that
/// slipped past the probe still refuses the state instead of misreading it.
pub const ABI: u64 = blk: {
    @setEvalBranchQuota(1_000_000);
    var h = std.hash.Fnv1a_64.init();
    layoutHash(ReloadHeader, &h);
    layoutHash(ReloadPaneRecord, &h);
    layoutHash(sgtg2.TermCell, &h);
    layoutHash(sgtg2.Sgtg2Slab, &h);
    for ([_]u64{
        vt_pane.SCROLLBACK_LINES,   vt_pane.SCROLLBACK_MAX_COLS, sgtg2.MAX_CELLS,
        sgtg2.MAX_ROWS,             sgtg2.SLOTS,                 limits.tabs_max,
        limits.panes_max,           limits.value_blob_max_bytes,
    }) |n| hashU64(&h, n);
    break :blk h.final();
};

fn hashU64(h: *std.hash.Fnv1a_64, n: u64) void {
    h.update(&std.mem.toBytes(n));
}

fn layoutHash(comptime T: type, h: *std.hash.Fnv1a_64) void {
    hashU64(h, @sizeOf(T));
    switch (@typeInfo(T)) {
        .@"struct" => |s| for (s.field_names, s.field_types) |name, ty| {
            h.update(name);
            hashU64(h, @offsetOf(T, name));
            layoutHash(ty, h);
        },
        .array => |a| {
            hashU64(h, a.len);
            layoutHash(a.child, h);
        },
        .@"enum" => |e| for (e.field_names, e.field_values) |name, value| {
            h.update(name);
            hashU64(h, value);
        },
        else => h.update(@typeName(T)),
    }
}

/// Offsets 0 and 4 (magic, version) must never move: a newer build reads an older
/// daemon's header to decide whether it can take the state at all.
pub const ReloadHeader = extern struct {
    magic: u32 = MAGIC,
    version: u32 = VERSION,
    abi: u64 = 0,
    generation: u32 = 0,
    listen_fd: i32 = -1,
    next_pane_id: u32 = 1,
    strip_count: u32 = 0,
    strip_active: u32 = 0,
    pane_count: u32 = 0,
    _pad: u32 = 0,
    strip_pane_ids: [limits.tabs_max]u32 = @splat(0),
    strip_guards: [limits.tabs_max]u8 = @splat(0),
};

pub const ReloadCursor = extern struct {
    cols: u16 = 80,
    rows: u16 = 24,
    cx: u16 = 0,
    cy: u16 = 0,
    scroll_top: u16 = 0,
    scroll_bottom: u16 = 23,
    saved_cx: u16 = 0,
    saved_cy: u16 = 0,
    flags: u8 = 0, // bit0=pending_wrap, 1=auto_wrap, 2=origin_mode, 3=cursor_visible, 4=alt_screen
    _pad: [3]u8 = @splat(0),

    fn fromVt(c: vt.TermCursor) ReloadCursor {
        var f: u8 = 0;
        if (c.pending_wrap) f |= 1 << 0;
        if (c.auto_wrap) f |= 1 << 1;
        if (c.origin_mode) f |= 1 << 2;
        if (c.cursor_visible) f |= 1 << 3;
        if (c.alt_screen) f |= 1 << 4;
        return .{
            .cols = c.cols,
            .rows = c.rows,
            .cx = c.cx,
            .cy = c.cy,
            .scroll_top = c.scroll_top,
            .scroll_bottom = c.scroll_bottom,
            .saved_cx = c.saved_cx,
            .saved_cy = c.saved_cy,
            .flags = f,
        };
    }

    fn toVt(self: ReloadCursor) vt.TermCursor {
        var c = vt.cursor_init(self.cols, self.rows);
        c.cx = @min(self.cx, c.cols -| 1);
        c.cy = @min(self.cy, c.rows -| 1);
        const sb = @min(self.scroll_bottom, c.rows -| 1);
        const st = @min(self.scroll_top, sb);
        c.scroll_top = st;
        c.scroll_bottom = sb;
        c.saved_cx = @min(self.saved_cx, c.cols -| 1);
        c.saved_cy = @min(self.saved_cy, c.rows -| 1);
        c.pending_wrap = (self.flags & (1 << 0)) != 0;
        c.auto_wrap = (self.flags & (1 << 1)) != 0;
        c.origin_mode = (self.flags & (1 << 2)) != 0;
        c.cursor_visible = (self.flags & (1 << 3)) != 0;
        c.alt_screen = (self.flags & (1 << 4)) != 0;
        return c;
    }
};

pub const ReloadPaneRecord = extern struct {
    id: u32 = 0,
    mode: u8 = 0,
    agent_status: u8 = 0,
    explicit_title: u8 = 0,
    cursor_style: u8 = sgtg2.CURSOR_UNDERLINE,

    pid: i32 = -1,
    pty_master_fd: i32 = -1,
    native_ctrl_fd: i32 = -1,
    slab_fd: i32 = -1,
    wake_fd: i32 = -1,
    input_fd: i32 = -1,
    vt_slab_fd: i32 = -1,
    vt_wake_fd: i32 = -1,

    cols: u16 = 120,
    rows: u16 = 40,
    pair_owner_id: u32 = 0,
    pair_rows: u16 = 0,
    scale_120: u16 = 240,
    base_font_px: u16 = 25,
    cell_w: u16 = 15,
    cell_h: u16 = 34,
    asc: u16 = 26,
    pad_x: u16 = 20,
    pad_y: u16 = 16,

    cur: ReloadCursor = .{},
    saved_main_cur: ReloadCursor = .{},

    fg_rgba: u32 = vt.default_fg,
    bg_rgba: u32 = vt.default_bg,
    cur_attrs: u32 = 0,

    mode_bits: u16 = 0, // bit0=app_cursor,1=mouse_sgr,2=alt_scroll,3=bracketed_paste,4=grapheme,5=report_vis,6=inband_resize,7=focus_report,8=had the keyboard,9=pair pane that had its tab's keyboard last
    mode_mouse_mask: u8 = 0,
    kitty_kb_main_len: u8 = 0,
    kitty_kb_alt_len: u8 = 0,
    kitty_kb_main: [vt_pane.KITTY_KB_STACK_CAP]u8 = @splat(0),
    kitty_kb_alt: [vt_pane.KITTY_KB_STACK_CAP]u8 = @splat(0),
    _pad0: u8 = 0,

    title_len: u16 = 0,
    cwd_len: u16 = 0,
    title_buf: [128]u8 = @splat(0),
    cwd_buf: [512]u8 = @splat(0),
    osc7577_token: [43]u8 = @splat(0),
    _pad1: u8 = 0,

    scroll_offset: u32 = 0,
    sb_count: u32 = 0,
    cells_count: u32 = 0,
    alt_cells_count: u32 = 0,
    row_wrapped_len: u32 = 0,
    last_value_len: u32 = 0,
};

pub const ReloadResult = struct {
    listen_fd: i32,
    next_pane_id: u32,
    pane_count: usize,
    generation: u32,
};

pub fn setCloexec(fd: i32, enable: bool) void {
    if (fd < 0) return;
    const flags = linux.fcntl(fd, linux.F.GETFD, 0);
    if (@as(isize, @bitCast(flags)) < 0) return;
    const next = if (enable) (flags | linux.FD_CLOEXEC) else (flags & ~@as(usize, linux.FD_CLOEXEC));
    _ = linux.fcntl(fd, linux.F.SETFD, next);
}

fn writeAllFd(fd: i32, data: []const u8) !void {
    var off: usize = 0;
    while (off < data.len) {
        const rc = linux.write(fd, data[off..].ptr, data.len - off);
        const s: isize = @bitCast(rc);
        if (s < 0) {
            if (linux.errno(rc) == .INTR) continue;
            return error.WriteFailed;
        }
        if (s == 0) return error.WriteFailed;
        off += @intCast(s);
    }
}

fn readExactFd(fd: i32, out: []u8) !void {
    var got: usize = 0;
    while (got < out.len) {
        const rc = linux.read(fd, out[got..].ptr, out.len - got);
        const s: isize = @bitCast(rc);
        if (s < 0) {
            if (linux.errno(rc) == .INTR) continue;
            return error.ReadFailed;
        }
        if (s == 0) return error.UnexpectedEof;
        got += @intCast(s);
    }
}

/// Set or clear `FD_CLOEXEC` on `listen_fd` and all open pane descriptors.
pub fn setFdsCloexec(listen_fd: i32, panes: []const vt_pane.Pane, enable: bool) void {
    setCloexec(listen_fd, enable);
    for (panes) |*p| {
        if (!p.used) continue;
        setCloexec(p.pty_master_fd, enable);
        setCloexec(p.native_ctrl_fd, enable);
        setCloexec(p.slab_fd, enable);
        setCloexec(p.wake_fd, enable);
        setCloexec(p.input_fd, enable);
        setCloexec(p.vt_slab_fd, enable);
        setCloexec(p.vt_wake_fd, enable);
    }
}

/// Serialize daemon tab strip, pane metadata, open fd numbers, screen grids, wrapped flags,
/// scrollback history, and structured values into an anonymous memfd positioned at offset 0.
pub fn serializeToMemfd(
    listen_fd: i32,
    next_pane_id: u32,
    generation: u32,
    strip: *const tabs.TabStrip,
    panes: []const vt_pane.Pane,
) !i32 {
    const fd_rc = linux.syscall2(.memfd_create, @intFromPtr("kaj-reload-state"), 0);
    if (@as(isize, @bitCast(fd_rc)) < 0) return error.MemfdFailed;
    const fd: i32 = @intCast(fd_rc);
    errdefer _ = linux.close(fd);

    var pane_count: u32 = 0;
    for (panes) |*p| {
        if (p.used) pane_count += 1;
    }

    var hdr: ReloadHeader = .{
        .abi = ABI,
        .generation = generation,
        .listen_fd = listen_fd,
        .next_pane_id = next_pane_id,
        .strip_count = @intCast(strip.count),
        .strip_active = @intCast(strip.active),
        .pane_count = pane_count,
        .strip_pane_ids = strip.pane_ids,
        .strip_guards = strip.guards,
    };
    try writeAllFd(fd, std.mem.asBytes(&hdr));

    for (panes) |*p| {
        if (!p.used) continue;
        var mode_bits: u16 = 0;
        if (p.mode_app_cursor) mode_bits |= 1 << 0;
        if (p.mode_mouse_sgr) mode_bits |= 1 << 1;
        if (p.mode_alt_scroll) mode_bits |= 1 << 2;
        if (p.mode_bracketed_paste) mode_bits |= 1 << 3;
        if (p.mode_grapheme) mode_bits |= 1 << 4;
        if (p.mode_report_visibility) mode_bits |= 1 << 5;
        if (p.mode_inband_resize) mode_bits |= 1 << 6;
        if (p.mode_focus_report) mode_bits |= 1 << 7;
        if (p.focused) mode_bits |= 1 << 8;
        if (p.pair_owner_id != 0) {
            for (panes) |*o| {
                if (o.used and o.id == p.pair_owner_id and o.pair_last == p.id) mode_bits |= 1 << 9;
            }
        }

        const sb_n: usize = if (p.scrollback != null) p.sb_count else 0;
        const val_len: usize = if (p.last_value_edn) |v| v.len else 0;

        const rec: ReloadPaneRecord = .{
            .id = p.id,
            .mode = @intFromEnum(p.mode),
            .agent_status = @intFromEnum(p.agent_status),
            .explicit_title = if (p.explicit_title) 1 else 0,
            .cursor_style = p.cursor_style,
            .pid = p.pid,
            .pty_master_fd = p.pty_master_fd,
            .native_ctrl_fd = p.native_ctrl_fd,
            .slab_fd = p.slab_fd,
            .wake_fd = p.wake_fd,
            .input_fd = p.input_fd,
            .vt_slab_fd = p.vt_slab_fd,
            .vt_wake_fd = p.vt_wake_fd,
            .cols = p.cols,
            .rows = p.rows,
            .pair_owner_id = p.pair_owner_id,
            .pair_rows = p.pair_rows,
            .scale_120 = p.scale_120,
            .base_font_px = p.base_font_px,
            .cell_w = p.cell_w,
            .cell_h = p.cell_h,
            .asc = p.asc,
            .pad_x = p.pad_x,
            .pad_y = p.pad_y,
            .cur = ReloadCursor.fromVt(p.cur),
            .saved_main_cur = ReloadCursor.fromVt(p.saved_main_cur),
            .fg_rgba = p.fg_rgba,
            .bg_rgba = p.bg_rgba,
            .cur_attrs = p.cur_attrs,
            .mode_bits = mode_bits,
            .mode_mouse_mask = p.mode_mouse_mask,
            .kitty_kb_main_len = p.kitty_kb_main_len,
            .kitty_kb_alt_len = p.kitty_kb_alt_len,
            .kitty_kb_main = p.kitty_kb_main,
            .kitty_kb_alt = p.kitty_kb_alt,
            .title_len = @intCast(p.title_len),
            .cwd_len = @intCast(p.cwd_len),
            .title_buf = p.title_buf,
            .cwd_buf = p.cwd_buf,
            .osc7577_token = p.osc7577_token,
            .scroll_offset = @intCast(p.scroll_offset),
            .sb_count = @intCast(sb_n),
            .cells_count = @intCast(p.cells.len),
            .alt_cells_count = @intCast(p.alt_cells.len),
            .row_wrapped_len = @intCast(p.row_wrapped.len),
            .last_value_len = @intCast(val_len),
        };
        try writeAllFd(fd, std.mem.asBytes(&rec));

        if (p.cells.len > 0) try writeAllFd(fd, std.mem.sliceAsBytes(p.cells));
        if (p.alt_cells.len > 0) try writeAllFd(fd, std.mem.sliceAsBytes(p.alt_cells));
        if (p.row_wrapped.len > 0) try writeAllFd(fd, std.mem.sliceAsBytes(p.row_wrapped));

        if (sb_n > 0) {
            const sb = p.scrollback.?;
            for (0..sb_n) |ri| {
                const dist = sb_n - ri;
                const sb_idx = (p.sb_head + vt_pane.SCROLLBACK_LINES - dist) % vt_pane.SCROLLBACK_LINES;
                const rlen: u16 = if (p.sb_row_lens) |lens| @min(lens[sb_idx], @as(u16, vt_pane.SCROLLBACK_MAX_COLS)) else @min(p.cols, @as(u16, vt_pane.SCROLLBACK_MAX_COLS));
                const wr: u8 = if (p.sb_wrapped) |sw| (if (sw[sb_idx]) 1 else 0) else 0;
                const meta = [4]u8{ @truncate(rlen & 0xFF), @truncate(rlen >> 8), wr, 0 };
                try writeAllFd(fd, &meta);
                if (rlen > 0) {
                    const row_slice = sb[sb_idx * vt_pane.SCROLLBACK_MAX_COLS .. sb_idx * vt_pane.SCROLLBACK_MAX_COLS + rlen];
                    try writeAllFd(fd, std.mem.sliceAsBytes(row_slice));
                }
            }
        }

        if (p.last_value_edn) |v| {
            try writeAllFd(fd, v);
        }
    }

    _ = linux.lseek(fd, 0, linux.SEEK.SET);
    return fd;
}

/// Deserialize daemon state from `state_fd`, re-apply `FD_CLOEXEC`, and optionally mmap slabs.
pub fn deserializeFromFd(
    state_fd: i32,
    gpa: std.mem.Allocator,
    strip_out: *tabs.TabStrip,
    panes_out: *[limits.panes_max]vt_pane.Pane,
    mmap_slabs: bool,
) !ReloadResult {
    _ = linux.lseek(state_fd, 0, linux.SEEK.SET);
    var hdr: ReloadHeader = undefined;
    try readExactFd(state_fd, std.mem.asBytes(&hdr));
    switch (lifecycle.restore_verdict(hdr.magic == MAGIC and hdr.version == VERSION, hdr.abi == ABI, hdr.strip_count, hdr.pane_count, limits.tabs_max, limits.panes_max)) {
        0 => {},
        1 => return error.InvalidReloadHeader,
        2 => return error.ReloadAbiMismatch,
        else => return error.InvalidReloadCounts,
    }

    strip_out.* = .{
        .pane_ids = hdr.strip_pane_ids,
        .guards = hdr.strip_guards,
        .count = hdr.strip_count,
        .active = if (hdr.strip_count > 0) @min(hdr.strip_active, hdr.strip_count - 1) else 0,
    };

    panes_out.* = @splat(.{});
    var restored: usize = 0;
    var pair_had: [limits.panes_max]u32 = @splat(0);

    for (0..hdr.pane_count) |pi| {
        var rec: ReloadPaneRecord = undefined;
        try readExactFd(state_fd, std.mem.asBytes(&rec));
        if (rec.cells_count > sgtg2.MAX_CELLS or rec.alt_cells_count > sgtg2.MAX_CELLS or rec.row_wrapped_len > sgtg2.MAX_ROWS or rec.sb_count > vt_pane.SCROLLBACK_LINES or rec.last_value_len > limits.value_blob_max_bytes) {
            return error.InvalidReloadRecord;
        }

        const p = &panes_out[pi];
        p.* = .{
            .used = true,
            .id = rec.id,
            .mode = if (rec.mode == 1) .native_sgtg2 else .pty_vt,
            .alloc = gpa,
            .pid = rec.pid,
            .pty_master_fd = rec.pty_master_fd,
            .native_ctrl_fd = rec.native_ctrl_fd,
            .slab_fd = rec.slab_fd,
            .wake_fd = rec.wake_fd,
            .input_fd = rec.input_fd,
            .vt_slab_fd = rec.vt_slab_fd,
            .vt_wake_fd = rec.vt_wake_fd,
            .cols = rec.cols,
            .rows = rec.rows,
            .pair_owner_id = rec.pair_owner_id,
            .pair_rows = rec.pair_rows,
            .scale_120 = rec.scale_120,
            .base_font_px = rec.base_font_px,
            .cell_w = rec.cell_w,
            .cell_h = rec.cell_h,
            .asc = rec.asc,
            .pad_x = rec.pad_x,
            .pad_y = rec.pad_y,
            .cur = rec.cur.toVt(),
            .saved_main_cur = rec.saved_main_cur.toVt(),
            .fg_rgba = rec.fg_rgba,
            .bg_rgba = rec.bg_rgba,
            .cur_attrs = rec.cur_attrs,
            .cursor_style = rec.cursor_style,
            .agent_status = switch (rec.agent_status) {
                1 => .working,
                2 => .blocked,
                3 => .done,
                else => .idle,
            },
            .explicit_title = rec.explicit_title != 0,
            .mode_app_cursor = (rec.mode_bits & (1 << 0)) != 0,
            .mode_mouse_sgr = (rec.mode_bits & (1 << 1)) != 0,
            .mode_alt_scroll = (rec.mode_bits & (1 << 2)) != 0,
            .mode_bracketed_paste = (rec.mode_bits & (1 << 3)) != 0,
            .mode_grapheme = (rec.mode_bits & (1 << 4)) != 0,
            .mode_report_visibility = (rec.mode_bits & (1 << 5)) != 0,
            .mode_inband_resize = (rec.mode_bits & (1 << 6)) != 0,
            .mode_focus_report = (rec.mode_bits & (1 << 7)) != 0,
            .focused = (rec.mode_bits & (1 << 8)) != 0,
            .mode_mouse_mask = rec.mode_mouse_mask,
            .kitty_kb_main_len = @min(rec.kitty_kb_main_len, vt_pane.KITTY_KB_STACK_CAP),
            .kitty_kb_alt_len = @min(rec.kitty_kb_alt_len, vt_pane.KITTY_KB_STACK_CAP),
            .kitty_kb_main = rec.kitty_kb_main,
            .kitty_kb_alt = rec.kitty_kb_alt,
            .title_len = @min(rec.title_len, p.title_buf.len),
            .cwd_len = @min(rec.cwd_len, p.cwd_buf.len),
            .title_buf = rec.title_buf,
            .cwd_buf = rec.cwd_buf,
            .osc7577_token = rec.osc7577_token,
            .phone_client = .{ .pane_id = @truncate(rec.id) },
            .full_dirty = true,
        };
        p.resetTabstops();

        if (rec.cells_count > 0) {
            p.cells = try gpa.alloc(sgtg2.TermCell, rec.cells_count);
            try readExactFd(state_fd, std.mem.sliceAsBytes(p.cells));
        }
        if (rec.alt_cells_count > 0) {
            p.alt_cells = try gpa.alloc(sgtg2.TermCell, rec.alt_cells_count);
            try readExactFd(state_fd, std.mem.sliceAsBytes(p.alt_cells));
        }
        if (rec.row_wrapped_len > 0) {
            p.row_wrapped = try gpa.alloc(bool, rec.row_wrapped_len);
            try readExactFd(state_fd, std.mem.sliceAsBytes(p.row_wrapped));
        }

        p.enableScrollback(gpa);
        if (rec.sb_count > 0) {
            var tmp_row: [vt_pane.SCROLLBACK_MAX_COLS]sgtg2.TermCell = undefined;
            for (0..rec.sb_count) |_| {
                var meta: [4]u8 = undefined;
                try readExactFd(state_fd, &meta);
                const rlen: usize = @as(usize, meta[0]) | (@as(usize, meta[1]) << 8);
                const wr = meta[2] != 0;
                if (rlen > vt_pane.SCROLLBACK_MAX_COLS) return error.InvalidReloadRecord;
                if (rlen > 0) {
                    try readExactFd(state_fd, std.mem.sliceAsBytes(tmp_row[0..rlen]));
                }
                p.pushScrollbackRow(tmp_row[0..rlen], wr);
            }
        }
        p.scroll_offset = @min(rec.scroll_offset, p.sb_count);

        if (rec.last_value_len > 0) {
            const val_buf = try gpa.alloc(u8, rec.last_value_len);
            errdefer gpa.free(val_buf);
            try readExactFd(state_fd, val_buf);
            p.last_value_edn = val_buf;
        }

        if (mmap_slabs) {
            if (p.vt_slab_fd >= 0) {
                if (sgtg2.mmapSlabReadWrite(p.vt_slab_fd)) |sl| {
                    p.vt_slab_rw = sl;
                    const pub_slot = @atomicLoad(u32, &sl.hdr.published_slot, .acquire) % sgtg2.SLOTS;
                    p.writer = .{
                        .slab = sl,
                        .next_slot = @intCast((@as(usize, pub_slot) + 1) % sgtg2.SLOTS),
                        .writing_slot = null,
                        .gen = @atomicLoad(u64, &sl.hdr.pub_gen, .acquire),
                    };
                } else |_| {}
            }
            if (p.mode == .native_sgtg2 and p.slab_fd >= 0) {
                p.slab_ro = sgtg2.mmapSlabReadOnly(p.slab_fd) catch null;
                p.slab_rw = null;
                if (p.input_fd >= 0) p.input_ring = sgtg2.mmapInputRing(p.input_fd, true) catch null;
            } else {
                p.slab_rw = p.vt_slab_rw;
                p.slab_ro = p.vt_slab_rw;
            }
        }
        if ((rec.mode_bits & (1 << 9)) != 0) pair_had[restored] = p.id;
        restored += 1;
    }
    for (pair_had) |id| {
        if (id == 0) continue;
        const owner = for (panes_out) |*p| {
            if (p.used and p.id == id) break p.pair_owner_id;
        } else 0;
        for (panes_out) |*o| {
            if (o.used and o.id == owner and owner != 0) o.pair_last = id;
        }
    }

    setFdsCloexec(hdr.listen_fd, panes_out, true);

    return .{
        .listen_fd = hdr.listen_fd,
        .next_pane_id = hdr.next_pane_id,
        .pane_count = restored,
        .generation = hdr.generation,
    };
}
