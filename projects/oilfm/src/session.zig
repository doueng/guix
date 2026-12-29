//! Oilfm session: drives Tern's pure-Zig Vim engine over multi-directory concealed buffers.
const std = @import("std");
const linux = std.os.linux;
const sys = @import("sys");
const tern = @import("tern_vim");
const listing = @import("listing.zig");
const plan_mod = @import("plan.zig");
const exec_mod = @import("exec.zig");
const preview_mod = @import("preview.zig");
const session_core = @import("session_core_malm");
const plan_core = @import("plan_core_malm");

pub const OverlayState = session_core.OverlayState;
pub const SortMode = session_core.SortMode;

pub const ExternalAction = union(enum) {
    none,
    quit,
    open_external: []u8,
    copy_clipboard: []u8,
};

pub const Session = struct {
    alloc: std.mem.Allocator,
    ed: *tern.Editor,
    vim: tern.Vim,
    snap: listing.Snapshot = .{},
    start_dir: []u8,
    cwd: []u8,
    dir_bufs: std.StringHashMapUnmanaged(tern.editor.Handle) = .empty,
    show_hidden: bool = false,
    sort_mode: SortMode = .name,
    show_preview: bool = true,
    preview: preview_mod.Preview = .{},
    overlay: OverlayState = .none,
    pending_plan: ?plan_mod.PlanResult = null,
    pending_is_drop: bool = false,
    status_msg: [256]u8 = @splat(0),
    status_len: usize = 0,
    pending_g: bool = false,
    pending_spc: bool = false,

    pub fn init(alloc: std.mem.Allocator, start_dir_in: []const u8) !Session {
        var rp_buf: [sys.max_path_bytes]u8 = undefined;
        var z_buf: [sys.max_path_bytes]u8 = undefined;
        const resolved = blk: {
            if (start_dir_in.len < z_buf.len) {
                @memcpy(z_buf[0..start_dir_in.len], start_dir_in);
                z_buf[start_dir_in.len] = 0;
                if (sys.realpathZ(@ptrCast(&z_buf), &rp_buf)) |rp| {
                    break :blk try alloc.dupe(u8, rp);
                } else |_| {}
            }
            break :blk try alloc.dupe(u8, start_dir_in);
        };
        errdefer alloc.free(resolved);

        const ed = try alloc.create(tern.Editor);
        errdefer alloc.destroy(ed);
        ed.* = .{};
        try ed.init();

        var self: Session = .{
            .alloc = alloc,
            .ed = ed,
            .vim = .{ .ed = ed },
            .start_dir = try alloc.dupe(u8, resolved),
            .cwd = resolved,
        };
        try self.openDir(self.cwd, null);
        return self;
    }

    pub fn deinit(self: *Session) void {
        if (self.pending_plan) |*p| p.deinit(self.alloc);
        self.preview.deinit(self.alloc);
        var it = self.dir_bufs.keyIterator();
        while (it.next()) |k| self.alloc.free(k.*);
        self.dir_bufs.deinit(self.alloc);
        self.snap.deinit(self.alloc);
        self.alloc.destroy(self.ed);
        self.alloc.free(self.start_dir);
        self.alloc.free(self.cwd);
    }

    pub fn setStatus(self: *Session, msg: []const u8) void {
        const n = @min(msg.len, self.status_msg.len);
        @memcpy(self.status_msg[0..n], msg[0..n]);
        self.status_len = n;
    }

    pub fn statusText(self: *const Session) []const u8 {
        return self.status_msg[0..self.status_len];
    }

    pub fn openDir(self: *Session, dir_path: []const u8, focus_name: ?[]const u8) !void {
        const owned_dir = try self.alloc.dupe(u8, dir_path);
        defer self.alloc.free(owned_dir);

        if (self.dir_bufs.get(owned_dir)) |h| {
            self.ed.win().buf = h;
            self.ed.win().cursor = 0;
        } else {
            const ds = try self.snap.readDir(self.alloc, owned_dir, self.show_hidden, self.sort_mode);
            const txt = try listing.formatBuffer(self.alloc, ds);
            defer self.alloc.free(txt);
            const h = try self.ed.scratch(owned_dir, txt);
            const k = try self.alloc.dupe(u8, owned_dir);
            try self.dir_bufs.put(self.alloc, k, h);
            self.ed.win().buf = h;
            self.ed.win().cursor = 0;
        }

        const new_cwd = try self.alloc.dupe(u8, owned_dir);
        self.alloc.free(self.cwd);
        self.cwd = new_cwd;

        if (focus_name) |fname| {
            self.focusEntryName(fname);
        }
        self.clampCursorPastConceal();
        self.refreshPreview();
    }

    pub fn reloadAll(self: *Session) !void {
        const cur = try self.alloc.dupe(u8, self.cwd);
        defer self.alloc.free(cur);

        // Drop all dir buffers and re-read current directory cleanly.
        var it = self.dir_bufs.keyIterator();
        while (it.next()) |k| self.alloc.free(k.*);
        self.dir_bufs.clearRetainingCapacity();
        self.snap.deinit(self.alloc);
        self.snap = .{};
        try self.openDir(cur, null);
    }

    fn focusEntryName(self: *Session, fname: []const u8) void {
        const b = self.ed.curBuf();
        const total = tern.text.lastLine(b) + 1;
        var stack_buf: [1024]u8 = undefined;
        var l: u64 = 0;
        while (l < total) : (l += 1) {
            const s = tern.text.start(b, l);
            const e = tern.text.nul(b, l);
            const len: usize = @intCast(e - s);
            const heap_raw: ?[]u8 = if (len > stack_buf.len) (tern.text.dupe(self.alloc, b, s, e) catch continue) else null;
            defer if (heap_raw) |hr| self.alloc.free(hr);
            const raw: []const u8 = heap_raw orelse b.read(s, stack_buf[0..len]);
            if (listing.parseLine(@intCast(l + 1), raw)) |pl| {
                if (std.mem.eql(u8, pl.name, fname)) {
                    const pref = listing.concealPrefixLen(raw);
                    self.ed.win().cursor = s + pref;
                    return;
                }
            }
        }
    }

    pub fn clampCursorPastConceal(self: *Session) void {
        const b = self.ed.curBuf();
        if (b.len() == 0) return;
        const w = self.ed.win();
        if (w.cursor > b.len()) w.cursor = b.len();
        const l = tern.text.lineOf(b, w.cursor);
        const s = tern.text.start(b, l);
        const e = tern.text.nul(b, l);
        const len: usize = @intCast(e - s);
        var stack_buf: [1024]u8 = undefined;
        const heap_raw: ?[]u8 = if (len > stack_buf.len) (tern.text.dupe(self.alloc, b, s, e) catch return) else null;
        defer if (heap_raw) |hr| self.alloc.free(hr);
        const raw: []const u8 = heap_raw orelse b.read(s, stack_buf[0..len]);
        const pref = listing.concealPrefixLen(raw);
        if (w.cursor < s + pref) {
            w.cursor = @min(s + pref, e);
        }
    }

    pub fn currentLinePath(self: *Session) !?[]u8 {
        const b = self.ed.curBuf();
        if (b.len() == 0) return null;
        const l = tern.text.lineOf(b, self.ed.win().cursor);
        const s = tern.text.start(b, l);
        const e = tern.text.nul(b, l);
        const raw = try tern.text.dupe(self.alloc, b, s, e);
        defer self.alloc.free(raw);
        const pl = listing.parseLine(@intCast(l + 1), raw) orelse return null;
        return try listing.joinPath(self.alloc, self.cwd, pl.name);
    }

    /// Return absolute paths for the row at `row_idx` (or all rows in visual selection if `row_idx` is inside it).
    pub fn pathsForDrag(self: *Session, row_idx: usize) !std.ArrayList([]u8) {
        var out: std.ArrayList([]u8) = .empty;
        errdefer {
            for (out.items) |p| self.alloc.free(p);
            out.deinit(self.alloc);
        }
        const b = self.ed.curBuf();
        const total: usize = @intCast(tern.text.lastLine(b) + 1);
        if (total == 0) return out;

        var lo: usize = @min(row_idx, total - 1);
        var hi: usize = lo;
        if (self.vim.mode == .visual or self.vim.mode == .visual_line or self.vim.mode == .visual_block) {
            const a: usize = @intCast(tern.text.lineOf(b, self.vim.vis_anchor));
            const c: usize = @intCast(tern.text.lineOf(b, self.ed.win().cursor));
            const vlo = @min(a, c);
            const vhi = @max(a, c);
            if (row_idx >= vlo and row_idx <= vhi) {
                lo = vlo;
                hi = vhi;
            }
        }
        var l = lo;
        while (l <= hi and l < total) : (l += 1) {
            const s = tern.text.start(b, l);
            const e = tern.text.nul(b, l);
            const raw = try tern.text.dupe(self.alloc, b, s, e);
            defer self.alloc.free(raw);
            if (listing.parseLine(l + 1, raw)) |pl| {
                const full = try listing.joinPath(self.alloc, self.cwd, pl.name);
                try out.append(self.alloc, full);
            }
        }
        return out;
    }

    pub fn refreshPreview(self: *Session) void {
        if (!self.show_preview) return;
        const p = (self.currentLinePath() catch null) orelse return;
        defer self.alloc.free(p);
        self.preview.load(self.alloc, p, 48) catch {};
    }

    pub fn stageSavePlan(self: *Session) !void {
        var bufs: std.ArrayList(plan_mod.DirBuffer) = .empty;
        defer {
            for (bufs.items) |db| self.alloc.free(db.text);
            bufs.deinit(self.alloc);
        }
        var it = self.dir_bufs.iterator();
        while (it.next()) |kv| {
            const b = self.ed.buffer(kv.value_ptr.*) orelse continue;
            const txt = try tern.text.dupe(self.alloc, b, 0, b.len());
            try bufs.append(self.alloc, .{ .dir = kv.key_ptr.*, .text = txt });
        }
        var res = try plan_mod.computePlan(self.alloc, &self.snap, bufs.items);
        if (res.errors.items.len > 0) {
            self.setStatus(res.errors.items[0].message);
            if (self.pending_plan) |*old| old.deinit(self.alloc);
            self.pending_plan = res;
            self.overlay = .error_msg;
            return;
        }
        if (res.ops.items.len == 0) {
            res.deinit(self.alloc);
            self.setStatus("No changes");
            return;
        }
        if (self.pending_plan) |*old| old.deinit(self.alloc);
        self.pending_plan = res;
        self.pending_is_drop = false;
        self.overlay = .confirm;
    }

    pub fn stageDropUris(self: *Session, src_paths: []const []const u8, is_move: bool) !void {
        var res = try plan_mod.planFileDrop(self.alloc, self.cwd, src_paths, is_move);
        if (res.ops.items.len == 0) {
            res.deinit(self.alloc);
            self.setStatus("Nothing to drop");
            return;
        }
        if (self.pending_plan) |*old| old.deinit(self.alloc);
        self.pending_plan = res;
        self.pending_is_drop = true;
        self.overlay = .confirm;
    }

    pub fn stageDropImage(self: *Session, ext: []const u8, bytes: []const u8) !void {
        const ts = sys.timestamp();
        const fname = try std.fmt.allocPrint(self.alloc, "dropped-{d}.{s}", .{ ts, ext });
        defer self.alloc.free(fname);
        const res = try plan_mod.planBlobDrop(self.alloc, self.cwd, fname, bytes);
        if (self.pending_plan) |*old| old.deinit(self.alloc);
        self.pending_plan = res;
        self.pending_is_drop = true;
        self.overlay = .confirm;
    }

    fn handleConfirmKey(self: *Session, k: tern.Key) !void {
        const act: session_core.ConfirmAction = switch (k) {
            'y', 'Y' => .accept_y,
            tern.keys.enter => .accept_enter,
            'n', 'N', 'q', tern.keys.esc => .cancel,
            else => .other,
        };
        const has_dels = if (self.pending_plan) |*p| p.hasDeletes() else false;
        const commits = session_core.confirm_commits(self.overlay, act, has_dels);
        self.overlay = session_core.step_confirm(self.overlay, act, has_dels);
        if (commits) {
            if (self.pending_plan) |*p| {
                const snap_ptr: ?*const listing.Snapshot = if (self.pending_is_drop) null else &self.snap;
                exec_mod.executePlan(self.alloc, snap_ptr, p, true) catch |e| {
                    var msg_buf: [128]u8 = undefined;
                    const msg = std.fmt.bufPrint(&msg_buf, "Apply failed: {s}", .{@errorName(e)}) catch "Apply failed";
                    self.setStatus(msg);
                    p.deinit(self.alloc);
                    self.pending_plan = null;
                    return;
                };
                p.deinit(self.alloc);
                self.pending_plan = null;
                try self.reloadAll();
                self.setStatus("Applied changes");
            }
        } else if (self.overlay == .none) {
            if (self.pending_plan) |*p| {
                p.deinit(self.alloc);
                self.pending_plan = null;
            }
            self.setStatus("Cancelled");
        }
    }

    pub fn handleKey(self: *Session, k: tern.Key) !ExternalAction {
        if (self.overlay == .confirm) {
            try self.handleConfirmKey(k);
            return .none;
        }
        if (self.overlay != .none) {
            if (k == tern.keys.esc or k == 'q' or k == tern.keys.enter) {
                self.overlay = .none;
                if (self.pending_plan) |*p| {
                    p.deinit(self.alloc);
                    self.pending_plan = null;
                }
            }
            return .none;
        }

        // Ctrl+S saves from normal or insert mode.
        if (k == tern.keys.ctrlKey('s')) {
            if (self.vim.mode == .insert) try self.vim.feed(tern.keys.esc, true, false);
            try self.stageSavePlan();
            return .none;
        }
        // Ctrl+P toggles preview.
        if (k == tern.keys.ctrlKey('p')) {
            self.show_preview = !self.show_preview;
            self.refreshPreview();
            return .none;
        }

        // Intercept ex commands (:w, :q, :e!) on Enter in cmdline mode.
        if (self.vim.mode == .cmdline and k == tern.keys.enter) {
            const cmd = std.mem.trim(u8, self.vim.cmd.items, " \t");
            if (self.vim.cmd_kind == ':') {
                if (std.mem.eql(u8, cmd, "w") or std.mem.eql(u8, cmd, "write")) {
                    self.vim.mode = .normal;
                    self.vim.cmd.clearRetainingCapacity();
                    try self.stageSavePlan();
                    return .none;
                } else if (std.mem.eql(u8, cmd, "q") or std.mem.eql(u8, cmd, "quit") or std.mem.eql(u8, cmd, "q!")) {
                    self.vim.mode = .normal;
                    self.vim.cmd.clearRetainingCapacity();
                    return .quit;
                } else if (std.mem.eql(u8, cmd, "e!") or std.mem.eql(u8, cmd, "edit!")) {
                    self.vim.mode = .normal;
                    self.vim.cmd.clearRetainingCapacity();
                    try self.reloadAll();
                    self.setStatus("Reloaded");
                    return .none;
                }
            }
        }

        // Normal-mode oilfm bindings (when no operator/prefix is pending in Tern).
        if (self.vim.mode == .normal and self.vim.pending == .none and self.vim.op == .none) {
            if (self.pending_g) {
                self.pending_g = false;
                switch (k) {
                    '.' => {
                        self.show_hidden = !self.show_hidden;
                        try self.reloadAll();
                        self.setStatus(if (self.show_hidden) "Hidden files: shown" else "Hidden files: hidden");
                        return .none;
                    },
                    's' => {
                        self.sort_mode = session_core.next_sort(self.sort_mode);
                        try self.reloadAll();
                        self.setStatus(switch (self.sort_mode) {
                            .name => "Sort: name",
                            .mtime => "Sort: mtime",
                            .size => "Sort: size",
                        });
                        return .none;
                    },
                    'p' => {
                        self.show_preview = !self.show_preview;
                        self.refreshPreview();
                        return .none;
                    },
                    'R' => {
                        try self.reloadAll();
                        self.setStatus("Reloaded");
                        return .none;
                    },
                    '?' => {
                        self.overlay = .help;
                        return .none;
                    },
                    'x' => {
                        if (try self.currentLinePath()) |p| return .{ .open_external = p };
                        return .none;
                    },
                    'y' => {
                        if (try self.currentLinePath()) |p| {
                            self.setStatus("Copied path");
                            return .{ .copy_clipboard = p };
                        }
                        return .none;
                    },
                    else => {
                        // Forward `g` then `k` to Tern (e.g. `gg`).
                        try self.vim.feed('g', true, false);
                        try self.vim.feed(k, true, false);
                        self.clampCursorPastConceal();
                        self.refreshPreview();
                        return .none;
                    },
                }
            }
            if (self.pending_spc) {
                self.pending_spc = false;
                if (k == ' ') {
                    self.overlay = .palette;
                    return .none;
                }
            }
            switch (k) {
                'g' => {
                    self.pending_g = true;
                    return .none;
                },
                ' ' => {
                    self.pending_spc = true;
                    return .none;
                },
                'q' => return .quit,
                'h', '-' => {
                    const parent = std.fs.path.dirname(self.cwd) orelse "/";
                    const base = try self.alloc.dupe(u8, std.fs.path.basename(self.cwd));
                    defer self.alloc.free(base);
                    if (!std.mem.eql(u8, parent, self.cwd)) {
                        try self.openDir(parent, base);
                    }
                    return .none;
                },
                'l', tern.keys.enter => {
                    const p = (try self.currentLinePath()) orelse return .none;
                    const st = sys.fstatat(linux.AT.FDCWD, p, 0) catch {
                        self.alloc.free(p);
                        return .none;
                    };
                    if ((st.mode & linux.S.IFMT) == linux.S.IFDIR) {
                        defer self.alloc.free(p);
                        try self.openDir(p, null);
                        return .none;
                    }
                    return .{ .open_external = p };
                },
                '_' => {
                    try self.openDir(self.start_dir, null);
                    return .none;
                },
                '~' => {
                    if (sys.getenv("HOME")) |home| {
                        try self.openDir(home, null);
                    }
                    return .none;
                },
                else => {},
            }
        }

        try self.vim.feed(k, true, false);
        self.clampCursorPastConceal();
        self.refreshPreview();
        return .none;
    }
};
