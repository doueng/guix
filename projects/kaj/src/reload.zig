const std = @import("std");
const linux = std.os.linux;
const sgtg2 = @import("sgtg2");
const limits = @import("limits");
const tabs = @import("tabs_malm");
const vt = @import("vt_malm");
const vt_pane = @import("vt_pane.zig");
const ctl_args = @import("ctl_args.zig");
const scrollback = @import("scrollback.zig");
const osc7577 = @import("osc7577.zig");
const lifecycle = @import("lifecycle_core_malm");

pub const MAGIC: u32 = 0x31524A4B;
pub const VERSION: u32 = 2;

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
            hashU64(h, if (s.layout == .@"packed") @bitOffsetOf(T, name) else @offsetOf(T, name));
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

pub const ReloadHeader = extern struct {
    magic: u32 = MAGIC,
    version: u32 = VERSION,
    abi: u64 = 0,
    generation: u32 = 0,
    listen_fd: i32 = -1,
    lock_fd: i32 = -1,
    next_pane_id: u32 = 1,
    strip_count: u32 = 0,
    strip_active: u32 = 0,
    pane_count: u32 = 0,
    focused_pane_id: u32 = 0,
    strip_pane_ids: [limits.tabs_max]u32 = @splat(0),
    strip_guards: [limits.tabs_max]u8 = @splat(0),
};

comptime {
    if (@offsetOf(ReloadHeader, "magic") != 0) @compileError("ReloadHeader.magic must stay at offset 0");
    if (@offsetOf(ReloadHeader, "version") != 4) @compileError("ReloadHeader.version must stay at offset 4");
}

pub const CursorFlags = packed struct(u8) {
    pending_wrap: bool = false,
    auto_wrap: bool = false,
    origin_mode: bool = false,
    cursor_visible: bool = false,
    alt_screen: bool = false,
    _pad: u3 = 0,
};

pub const PaneModeFlags = packed struct(u16) {
    app_cursor: bool = false,
    mouse_sgr: bool = false,
    alt_scroll: bool = false,
    bracketed_paste: bool = false,
    grapheme: bool = false,
    report_visibility: bool = false,
    inband_resize: bool = false,
    _pad: u9 = 0,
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
    flags: CursorFlags = .{},
    _pad: [3]u8 = @splat(0),

    fn fromVt(c: vt.TermCursor) ReloadCursor {
        return .{
            .cols = c.cols,
            .rows = c.rows,
            .cx = c.cx,
            .cy = c.cy,
            .scroll_top = c.scroll_top,
            .scroll_bottom = c.scroll_bottom,
            .saved_cx = c.saved_cx,
            .saved_cy = c.saved_cy,
            .flags = .{
                .pending_wrap = c.pending_wrap,
                .auto_wrap = c.auto_wrap,
                .origin_mode = c.origin_mode,
                .cursor_visible = c.cursor_visible,
                .alt_screen = c.alt_screen,
            },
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
        c.pending_wrap = self.flags.pending_wrap;
        c.auto_wrap = self.flags.auto_wrap;
        c.origin_mode = self.flags.origin_mode;
        c.cursor_visible = self.flags.cursor_visible;
        c.alt_screen = self.flags.alt_screen;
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
    pair_last: u32 = 0,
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

    mode_bits: PaneModeFlags = .{},
    mode_mouse_mask: u8 = 0,
    kitty_kb_main_len: u8 = 0,
    kitty_kb_alt_len: u8 = 0,
    kitty_kb_main: [vt_pane.KITTY_KB_STACK_CAP]u8 = @splat(0),
    kitty_kb_alt: [vt_pane.KITTY_KB_STACK_CAP]u8 = @splat(0),
    mode_focus_report: u8 = 0,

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

    exit_fd: i32 = -1,
    closing_by_ms: i64 = 0,
    app_id_buf: [ctl_args.class_max]u8 = @splat(0),
    app_id_len: u32 = 0,
    standalone: u8 = 0,
    /// The pane's input_wake_fd, or 0 for none: see inputWakeFd.
    _pad2: [3]u8 = @splat(0),

    /// A field of its own would change ABI, and Kaj then refuses to reload onto the build, so
    /// every shell would have to restart. A build that does not know these bytes writes 0.
    pub fn inputWakeFd(self: *const ReloadPaneRecord) i32 {
        const fd = std.mem.readInt(u24, &self._pad2, .little);
        return if (fd == 0) -1 else fd;
    }

    pub fn setInputWakeFd(self: *ReloadPaneRecord, fd: i32) void {
        std.mem.writeInt(u24, &self._pad2, std.math.cast(u24, fd) orelse 0, .little);
    }
};

pub const ReloadResult = struct {
    listen_fd: i32,
    lock_fd: i32,
    next_pane_id: u32,
    pane_count: usize,
    generation: u32,
    focused_pane_id: u32,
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

pub fn setFdsCloexec(listen_fd: i32, lock_fd: i32, panes: []const vt_pane.Pane, enable: bool) void {
    setCloexec(listen_fd, enable);
    setCloexec(lock_fd, enable);
    for (panes) |*p| {
        if (!p.used) continue;
        setCloexec(p.pty_master_fd, enable);
        setCloexec(p.native_ctrl_fd, enable);
        setCloexec(p.slab_fd, enable);
        setCloexec(p.wake_fd, enable);
        setCloexec(p.input_fd, enable);
        setCloexec(p.input_wake_fd, enable);
        setCloexec(p.vt_slab_fd, enable);
        setCloexec(p.vt_wake_fd, enable);
        setCloexec(p.exit_fd, enable);
    }
}

pub fn serializeToMemfd(
    listen_fd: i32,
    lock_fd: i32,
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
    var focused_pane_id: u32 = 0;
    for (panes) |*p| {
        if (p.used) {
            pane_count += 1;
            if (p.focused) focused_pane_id = p.id;
        }
    }

    var hdr: ReloadHeader = .{
        .abi = ABI,
        .generation = generation,
        .listen_fd = listen_fd,
        .lock_fd = lock_fd,
        .next_pane_id = next_pane_id,
        .strip_count = @intCast(strip.count),
        .strip_active = @intCast(strip.active),
        .pane_count = pane_count,
        .focused_pane_id = focused_pane_id,
        .strip_pane_ids = strip.pane_ids,
        .strip_guards = strip.guards,
    };
    try writeAllFd(fd, std.mem.asBytes(&hdr));

    for (panes) |*p| {
        if (!p.used) continue;
        const mode_bits: PaneModeFlags = .{
            .app_cursor = p.mode_app_cursor,
            .mouse_sgr = p.mode_mouse_sgr,
            .alt_scroll = p.mode_alt_scroll,
            .bracketed_paste = p.mode_bracketed_paste,
            .grapheme = p.mode_grapheme,
            .report_visibility = p.mode_report_visibility,
            .inband_resize = p.mode_inband_resize,
        };

        const sb_n = p.sbCount();
        const val_len: usize = if (p.last_value_edn) |v| v.len else 0;

        var rec: ReloadPaneRecord = .{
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
            .pair_last = p.pair_last,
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
            .mode_focus_report = if (p.mode_focus_report) 1 else 0,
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
            .exit_fd = p.exit_fd,
            .closing_by_ms = p.closing_by_ms,
            .app_id_buf = p.app_id_buf,
            .app_id_len = @intCast(p.app_id_len),
            .standalone = @intFromBool(p.standalone),
        };
        rec.setInputWakeFd(p.input_wake_fd);
        try writeAllFd(fd, std.mem.asBytes(&rec));

        if (p.cells.len > 0) {
            if (p.main_ring.head == 0 or p.cur.cols == 0) {
                try writeAllFd(fd, std.mem.sliceAsBytes(p.cells));
            } else {
                const c: usize = p.cur.cols;
                const rows_u: usize = p.cells.len / c;
                for (0..rows_u) |r| {
                    const pr = p.physRow(false, r);
                    try writeAllFd(fd, std.mem.sliceAsBytes(p.cells[pr * c ..][0..c]));
                }
            }
        }
        if (p.alt_cells.len > 0) {
            if (p.alt_ring.head == 0 or p.cur.cols == 0) {
                try writeAllFd(fd, std.mem.sliceAsBytes(p.alt_cells));
            } else {
                const c: usize = p.cur.cols;
                const rows_u: usize = p.alt_cells.len / c;
                for (0..rows_u) |r| {
                    const pr = p.physRow(true, r);
                    try writeAllFd(fd, std.mem.sliceAsBytes(p.alt_cells[pr * c ..][0..c]));
                }
            }
        }
        if (p.row_wrapped.len > 0) {
            if (p.main_ring.head == 0) {
                try writeAllFd(fd, std.mem.sliceAsBytes(p.row_wrapped));
            } else {
                for (0..p.row_wrapped.len) |r| {
                    const pr = p.physRow(false, r);
                    const b: [1]bool = .{if (pr < p.row_wrapped.len) p.row_wrapped[pr] else false};
                    try writeAllFd(fd, std.mem.sliceAsBytes(&b));
                }
            }
        }

        var row_buf: scrollback.RowBuf = undefined;
        for (0..sb_n) |ri| {
            const row = p.scrollback.?.read(ri, &row_buf);
            const rlen: u16 = @intCast(row.cells.len);
            const meta = [4]u8{ @truncate(rlen), @truncate(rlen >> 8), @intFromBool(row.wrapped), 0 };
            try writeAllFd(fd, &meta);
            try writeAllFd(fd, std.mem.sliceAsBytes(row.cells));
        }

        if (p.last_value_edn) |v| {
            try writeAllFd(fd, v);
        }
    }

    _ = linux.lseek(fd, 0, linux.SEEK.SET);
    return fd;
}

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
            .input_wake_fd = rec.inputWakeFd(),
            .vt_slab_fd = rec.vt_slab_fd,
            .vt_wake_fd = rec.vt_wake_fd,
            .cols = rec.cols,
            .rows = rec.rows,
            .pair_owner_id = rec.pair_owner_id,
            .pair_last = rec.pair_last,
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
            .mode_app_cursor = rec.mode_bits.app_cursor,
            .mode_mouse_sgr = rec.mode_bits.mouse_sgr,
            .mode_alt_scroll = rec.mode_bits.alt_scroll,
            .mode_bracketed_paste = rec.mode_bits.bracketed_paste,
            .mode_grapheme = rec.mode_bits.grapheme,
            .mode_report_visibility = rec.mode_bits.report_visibility,
            .mode_inband_resize = rec.mode_bits.inband_resize,
            .mode_focus_report = rec.mode_focus_report != 0,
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
            .exit_fd = rec.exit_fd,
            .closing_by_ms = rec.closing_by_ms,
            .app_id_buf = rec.app_id_buf,
            .app_id_len = @min(rec.app_id_len, p.app_id_buf.len),
            .standalone = rec.standalone != 0,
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
            var tmp_row: scrollback.RowBuf = undefined;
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
        p.scroll_offset = @min(rec.scroll_offset, p.sbCount());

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
                p.pushNativePlacement();
                p.setInputWakes(true);
            } else {
                p.slab_rw = p.vt_slab_rw;
                p.slab_ro = p.vt_slab_rw;
            }
        }
        p.resumeBinderWatch();
        restored += 1;
    }

    setFdsCloexec(hdr.listen_fd, hdr.lock_fd, panes_out, true);

    return .{
        .listen_fd = hdr.listen_fd,
        .lock_fd = hdr.lock_fd,
        .next_pane_id = hdr.next_pane_id,
        .pane_count = restored,
        .generation = hdr.generation,
        .focused_pane_id = hdr.focused_pane_id,
    };
}
