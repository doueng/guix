//! Proofroom Studio & Cmd+I Lens application state controller.
//! Enforces Z3-proved modal, column, filter, theme, and L3 safety transitions from `studio_core.malm`.
const std = @import("std");
const linux = std.os.linux;
const sys = @import("sys");
const core = @import("studio_core_malm");
const keymap = @import("keymap.zig");
const client = @import("client.zig");

pub const Action = union(enum) {
    none,
    quit,
    open_studio_and_quit,
    upload_visuals,
};

pub const UploadedVisual = struct {
    image_id: u32,
    width: u32,
    height: u32,
    label: []u8,
};

pub const App = struct {
    alloc: std.mem.Allocator,
    http: client.HttpClient,
    lens_mode: bool = false,
    demo_mode: bool = false,

    // Z3-verified core state
    col: core.Column = .deck,
    mode: core.Mode = .normal,
    filter: core.Filter = .all,
    theme: core.Theme = .obsidian,

    // Data state
    state: client.StatePayload = .{},
    filtered: std.ArrayList(usize) = .empty,
    selected_idx: usize = 0, // index into `filtered`
    blast_idx: usize = 0,

    // Evidence pane overlays & scroll
    hunk_file: ?[]u8 = null,
    diff_data: ?client.DiffPayload = null,
    show_xray: bool = false,
    xray_data: ?client.XrayPayload = null,
    show_seal_modal: bool = false,
    evidence_scroll: usize = 0,
    chat_scroll: usize = 0,

    // Continuous inline interrogation chat (Right column)
    chat_data: ?client.ChatPayload = null,
    composer: std.ArrayList(u8) = .empty,

    // Cmd+I Lens composer
    lens_input: std.ArrayList(u8) = .empty,

    // Uploaded GPU visual proof textures for current item
    visuals_for_id: ?[]u8 = null,
    uploaded_visuals: std.ArrayList(UploadedVisual) = .empty,
    next_image_id: u32 = 100,

    // Undo stack & status strip
    last_landed_id: ?[]u8 = null,
    status_buf: [192]u8 = @splat(0),
    status_len: usize = 0,
    offline: bool = false,

    pub fn init(alloc: std.mem.Allocator, lens_mode: bool, demo_mode: bool) !App {
        var self: App = .{
            .alloc = alloc,
            .http = client.HttpClient.init(alloc),
            .lens_mode = lens_mode,
            .demo_mode = demo_mode,
        };
        if (lens_mode) {
            self.setStatus("Enter: dispatch now · Shift+Enter: co-design in Studio · Esc: cancel");
            return self;
        }
        if (demo_mode) {
            try self.loadDemoState();
        } else {
            self.refreshState();
        }
        return self;
    }

    pub fn deinit(self: *App) void {
        self.http.deinit();
        self.state.deinit(self.alloc);
        self.filtered.deinit(self.alloc);
        if (self.hunk_file) |f| self.alloc.free(f);
        if (self.diff_data) |*d| d.deinit(self.alloc);
        if (self.xray_data) |*x| x.deinit(self.alloc);
        if (self.chat_data) |*c| c.deinit(self.alloc);
        self.composer.deinit(self.alloc);
        self.lens_input.deinit(self.alloc);
        if (self.visuals_for_id) |id| self.alloc.free(id);
        for (self.uploaded_visuals.items) |v| self.alloc.free(v.label);
        self.uploaded_visuals.deinit(self.alloc);
        if (self.last_landed_id) |id| self.alloc.free(id);
    }

    pub fn statusText(self: *const App) []const u8 {
        return self.status_buf[0..self.status_len];
    }

    pub fn setStatus(self: *App, msg: []const u8) void {
        const n = @min(msg.len, self.status_buf.len);
        @memcpy(self.status_buf[0..n], msg[0..n]);
        self.status_len = n;
    }

    pub fn setStatusFmt(self: *App, comptime fmt: []const u8, args: anytype) void {
        const s = std.fmt.bufPrint(&self.status_buf, fmt, args) catch "";
        self.status_len = s.len;
    }

    pub fn currentItem(self: *const App) ?*const client.Item {
        if (self.filtered.items.len == 0) return null;
        const idx = @min(self.selected_idx, self.filtered.items.len - 1);
        const real = self.filtered.items[idx];
        if (real >= self.state.items.items.len) return null;
        return &self.state.items.items[real];
    }

    pub fn rebuildFilter(self: *App) void {
        const prev_id: ?[]u8 = if (self.currentItem()) |it|
            (self.alloc.dupe(u8, it.id) catch null)
        else
            null;
        defer if (prev_id) |id| self.alloc.free(id);

        self.filtered.clearRetainingCapacity();
        for (self.state.items.items, 0..) |*it, i| {
            const keep = switch (self.filter) {
                .all => true,
                .proof => std.mem.eql(u8, it.kind, "proof"),
                .choice => std.mem.eql(u8, it.kind, "choice"),
                .working => std.mem.eql(u8, it.kind, "thread") or std.mem.eql(u8, it.status, "working"),
                .l3 => std.mem.eql(u8, it.tier, "L3") or std.mem.eql(u8, it.tier, "L4"),
            };
            if (keep) self.filtered.append(self.alloc, i) catch {};
        }

        self.selected_idx = 0;
        if (prev_id) |pid| {
            for (self.filtered.items, 0..) |real, fi| {
                if (std.mem.eql(u8, self.state.items.items[real].id, pid)) {
                    self.selected_idx = fi;
                    break;
                }
            }
        }
        self.clampSubSelection();
    }

    fn clampSubSelection(self: *App) void {
        if (self.currentItem()) |it| {
            if (it.blast.items.len == 0) {
                self.blast_idx = 0;
            } else if (self.blast_idx >= it.blast.items.len) {
                self.blast_idx = it.blast.items.len - 1;
            }
        } else {
            self.blast_idx = 0;
        }
    }

    pub fn refreshState(self: *App) void {
        if (self.demo_mode) {
            self.rebuildFilter();
            return;
        }
        const next = self.http.fetchState() catch {
            self.offline = true;
            if (self.state.items.items.len == 0) {
                self.loadDemoState() catch {};
                self.setStatus("varv.web offline (127.0.0.1:8766) — showing demo deck · r to reconnect");
            } else {
                self.setStatus("Refresh failed (varv.web unreachable)");
            }
            return;
        };
        self.offline = false;
        self.state.deinit(self.alloc);
        self.state = next;
        self.rebuildFilter();
        self.loadSelectedDetail();
        self.setStatusFmt("Synced · {d} proof · {d} choice · {d} working", .{
            self.state.ripe, self.state.choices, self.state.working,
        });
    }

    pub fn loadSelectedDetail(self: *App) void {
        const it = self.currentItem() orelse return;
        const id_copy = self.alloc.dupe(u8, it.id) catch return;
        defer self.alloc.free(id_copy);

        self.blast_idx = 0;
        self.evidence_scroll = 0;
        self.chat_scroll = 0;
        if (self.hunk_file) |f| {
            self.alloc.free(f);
            self.hunk_file = null;
        }
        if (self.diff_data) |*d| {
            d.deinit(self.alloc);
            self.diff_data = null;
        }

        if (!self.demo_mode and !self.offline) {
            if (self.http.fetchChat(id_copy)) |cp| {
                if (self.chat_data) |*old| old.deinit(self.alloc);
                self.chat_data = cp;
            } else |_| {}
            if (self.show_xray) {
                if (self.http.fetchXray(id_copy)) |xp| {
                    if (self.xray_data) |*old| old.deinit(self.alloc);
                    self.xray_data = xp;
                } else |_| {}
            }
        }
    }

    pub fn handleKey(self: *App, key: keymap.Key) !Action {
        if (self.lens_mode) return self.handleLensKey(key);
        if (self.show_seal_modal) return self.handleSealModalKey(key);
        if (self.mode == .insert) return self.handleInsertKey(key);
        return self.handleNormalKey(key);
    }

    fn handleLensKey(self: *App, key: keymap.Key) !Action {
        switch (key) {
            .esc, .ctrl_c => return .quit,
            .backspace => {
                if (self.lens_input.items.len > 0) _ = self.lens_input.pop();
            },
            .ctrl_u => self.lens_input.clearRetainingCapacity(),
            .enter => {
                const txt = std.mem.trim(u8, self.lens_input.items, " \t\r\n");
                if (txt.len == 0) return .quit;
                if (self.demo_mode) return .quit;
                const ok = self.http.capture(txt, false) catch false;
                if (ok) return .quit;
                self.setStatus("Dispatch failed — check varv.web on :8766 (Esc to close)");
            },
            .shift_enter => {
                const txt = std.mem.trim(u8, self.lens_input.items, " \t\r\n");
                if (txt.len == 0) return .open_studio_and_quit;
                if (!self.demo_mode) {
                    _ = self.http.capture(txt, true) catch false;
                }
                return .open_studio_and_quit;
            },
            .char => |c| {
                if (c >= 0x20 and c < 0x7f and self.lens_input.items.len < 240) {
                    try self.lens_input.append(self.alloc, c);
                }
            },
            else => {},
        }
        return .none;
    }

    fn handleSealModalKey(self: *App, key: keymap.Key) !Action {
        switch (key) {
            .esc => {
                self.show_seal_modal = false;
                self.setStatus("L3 seal cancelled");
            },
            .char => |c| {
                if (c == 'n' or c == 'N' or c == 'q') {
                    self.show_seal_modal = false;
                    self.setStatus("L3 seal cancelled");
                } else if (c == 'y' or c == 'Y') {
                    self.show_seal_modal = false;
                    self.executeLand(true);
                }
            },
            .enter => {
                self.show_seal_modal = false;
                self.executeLand(true);
            },
            else => {},
        }
        return .none;
    }

    fn handleInsertKey(self: *App, key: keymap.Key) !Action {
        switch (key) {
            .esc => {
                self.mode = core.step_mode(self.mode, .esc);
                self.setStatus("-- NORMAL --");
            },
            .backspace => {
                if (self.composer.items.len > 0) _ = self.composer.pop();
            },
            .ctrl_u => self.composer.clearRetainingCapacity(),
            .enter => {
                const txt = std.mem.trim(u8, self.composer.items, " \t\r\n");
                if (txt.len > 0) {
                    try self.sendInlineChat(txt);
                    self.composer.clearRetainingCapacity();
                }
                self.mode = core.step_mode(self.mode, .esc);
            },
            .char => |c| {
                if (c >= 0x20 and c < 0x7f and self.composer.items.len < 512) {
                    try self.composer.append(self.alloc, c);
                }
            },
            else => {},
        }
        return .none;
    }

    fn handleNormalKey(self: *App, key: keymap.Key) !Action {
        switch (key) {
            .esc => {
                if (self.hunk_file != null) {
                    self.alloc.free(self.hunk_file.?);
                    self.hunk_file = null;
                    self.evidence_scroll = 0;
                    self.setStatus("Closed hunk view");
                } else if (self.show_xray) {
                    self.show_xray = false;
                    self.setStatus("Closed Live X-Ray");
                }
                self.mode = core.step_mode(self.mode, .esc);
            },
            .left => self.col = core.step_column(self.col, .col_left),
            .right => self.col = core.step_column(self.col, .col_right),
            .down => return self.moveDown(),
            .up => return self.moveUp(),
            .ctrl_d, .page_down => self.scrollColumn(8),
            .ctrl_u, .page_up => self.scrollColumn(-8),
            .enter => {
                if (self.col == .evidence) {
                    self.toggleBlastHunk();
                } else if (self.col == .deck) {
                    self.col = .evidence;
                } else if (self.col == .chat) {
                    self.col = core.step_column(self.col, .enter_insert);
                    self.mode = core.step_mode(self.mode, .enter_insert);
                    self.setStatus("-- INSERT (Enter sends to warm worker · Esc returns to Normal) --");
                }
            },
            .char => |c| switch (c) {
                'q' => return .quit,
                'h' => self.col = core.step_column(self.col, .col_left),
                'l' => self.col = core.step_column(self.col, .col_right),
                'j' => return self.moveDown(),
                'k' => return self.moveUp(),
                'i' => {
                    self.col = core.step_column(self.col, .enter_insert);
                    self.mode = core.step_mode(self.mode, .enter_insert);
                    self.setStatus("-- INSERT (Enter sends to warm worker · Esc returns to Normal) --");
                },
                'f' => {
                    self.filter = core.next_filter(self.filter);
                    self.rebuildFilter();
                    self.loadSelectedDetail();
                    self.setStatusFmt("Filter: {s} ({d})", .{ filterLabel(self.filter), self.filtered.items.len });
                    return .upload_visuals;
                },
                't' => {
                    self.theme = core.toggle_theme(self.theme);
                    self.setStatusFmt("Theme: {s}", .{if (self.theme == .obsidian) "Catppuccin Obsidian" else "FT Warm Broadsheet"});
                },
                'x' => {
                    self.show_xray = !self.show_xray;
                    if (self.show_xray) {
                        self.loadXray();
                        self.setStatus("Live X-Ray open (x / Esc to close)");
                    } else {
                        self.setStatus("Live X-Ray closed");
                    }
                },
                'L' => self.requestLand(),
                'u' => self.undoLastLand(),
                'b' => self.openMechanicsBay(),
                'F' => self.toggleFreeze(),
                'r' => {
                    self.refreshState();
                    return .upload_visuals;
                },
                '1', '2', '3', '4' => self.pickChoiceIndex(@intCast(c - '1')),
                '.' => self.pickRecommendedChoice(),
                else => {},
            },
            else => {},
        }
        return .none;
    }

    fn moveDown(self: *App) Action {
        switch (self.col) {
            .deck => {
                if (self.selected_idx + 1 < self.filtered.items.len) {
                    self.selected_idx += 1;
                    self.loadSelectedDetail();
                    return .upload_visuals;
                }
            },
            .evidence => {
                if (self.hunk_file != null or self.show_xray) {
                    self.evidence_scroll += 2;
                } else if (self.currentItem()) |it| {
                    if (self.blast_idx + 1 < it.blast.items.len) {
                        self.blast_idx += 1;
                    } else {
                        self.evidence_scroll += 2;
                    }
                }
            },
            .chat => self.chat_scroll += 2,
        }
        return .none;
    }

    fn moveUp(self: *App) Action {
        switch (self.col) {
            .deck => {
                if (self.selected_idx > 0) {
                    self.selected_idx -= 1;
                    self.loadSelectedDetail();
                    return .upload_visuals;
                }
            },
            .evidence => {
                if (self.hunk_file != null or self.show_xray) {
                    self.evidence_scroll -|= 2;
                } else if (self.evidence_scroll > 0) {
                    self.evidence_scroll -|= 2;
                } else if (self.blast_idx > 0) {
                    self.blast_idx -= 1;
                }
            },
            .chat => self.chat_scroll -|= 2,
        }
        return .none;
    }

    fn scrollColumn(self: *App, delta: i32) void {
        if (self.col == .chat) {
            if (delta > 0) self.chat_scroll += @intCast(delta) else self.chat_scroll -|= @intCast(-delta);
        } else {
            if (delta > 0) self.evidence_scroll += @intCast(delta) else self.evidence_scroll -|= @intCast(-delta);
        }
    }

    fn toggleBlastHunk(self: *App) void {
        const it = self.currentItem() orelse return;
        if (it.blast.items.len == 0) {
            self.setStatus("No changed files in blast radius");
            return;
        }
        const bf = it.blast.items[@min(self.blast_idx, it.blast.items.len - 1)];
        if (self.hunk_file) |cur| {
            if (std.mem.eql(u8, cur, bf.file)) {
                self.alloc.free(cur);
                self.hunk_file = null;
                self.evidence_scroll = 0;
                self.setStatus("Collapsed hunk");
                return;
            }
            self.alloc.free(cur);
            self.hunk_file = null;
        }
        self.hunk_file = self.alloc.dupe(u8, bf.file) catch return;
        self.evidence_scroll = 0;

        if (self.demo_mode or self.offline) {
            if (self.diff_data) |*old| old.deinit(self.alloc);
            const demo_diff = std.fmt.allocPrint(
                self.alloc,
                "diff --git a/{s} b/{s}\n@@ -42,6 +42,10 @@\n+  // Verified change in {s}\n+  if (verdict != .allow) return error.SafetyDenied;\n-  // legacy unchecked path\n",
                .{ bf.file, bf.file, bf.file },
            ) catch return;
            self.diff_data = .{ .diff = demo_diff, .raw_trace = self.alloc.dupe(u8, "") catch "" };
            self.setStatusFmt("Hunk: {s} (Esc/Enter to close)", .{bf.file});
            return;
        }
        if (self.http.fetchDiff(it.id, bf.file)) |dp| {
            if (self.diff_data) |*old| old.deinit(self.alloc);
            self.diff_data = dp;
            self.setStatusFmt("Hunk: {s} (Esc/Enter to close)", .{bf.file});
        } else |_| {
            self.setStatus("Failed to load hunk diff");
        }
    }

    fn loadXray(self: *App) void {
        const it = self.currentItem() orelse return;
        if (self.demo_mode or self.offline) {
            if (self.xray_data) |*old| old.deinit(self.alloc);
            var xp: client.XrayPayload = .{
                .worker = self.alloc.dupe(u8, "W1") catch "",
                .state = self.alloc.dupe(u8, it.status) catch "",
                .model = self.alloc.dupe(u8, it.model) catch "",
                .workflow = self.alloc.dupe(u8, it.workflow) catch "",
                .workspace = self.alloc.dupe(u8, ".jj-workspaces/demo") catch "",
                .wf_phase = self.alloc.dupe(u8, "verify") catch "",
                .busy = std.mem.eql(u8, it.status, "working"),
                .dirty_stat = self.alloc.dupe(u8, "projects/proofroom/src/app.zig | 42 ++++++----") catch "",
            };
            xp.recent_tools.append(self.alloc, self.alloc.dupe(u8, "bazel test //projects/proofroom/... -> PASS") catch "") catch {};
            self.xray_data = xp;
            return;
        }
        if (self.http.fetchXray(it.id)) |xp| {
            if (self.xray_data) |*old| old.deinit(self.alloc);
            self.xray_data = xp;
        } else |_| {
            self.setStatus("X-Ray fetch failed");
        }
    }

    fn sendInlineChat(self: *App, txt: []const u8) !void {
        const it = self.currentItem() orelse {
            self.setStatus("No active thread to message");
            return;
        };
        if (self.chat_data == null) {
            self.chat_data = .{
                .worker = try self.alloc.dupe(u8, "W1"),
                .model = try self.alloc.dupe(u8, it.model),
                .state = try self.alloc.dupe(u8, it.status),
            };
        }
        try self.chat_data.?.messages.append(self.alloc, .{
            .role = try self.alloc.dupe(u8, "user"),
            .text = try self.alloc.dupe(u8, txt),
        });

        if (self.demo_mode or self.offline) {
            try self.chat_data.?.messages.append(self.alloc, .{
                .role = try self.alloc.dupe(u8, "assistant"),
                .text = try self.alloc.dupe(u8, "Demo mode: warm worker would inspect & reply inline here."),
            });
            self.setStatus("Sent (demo)");
            return;
        }
        const ok = self.http.sendChat(it.id, txt) catch false;
        if (ok) {
            self.setStatusFmt("Sent to {s} · warm worker active", .{it.slug});
        } else {
            self.setStatus("Send failed (frozen or worker unreachable)");
        }
    }

    fn requestLand(self: *App) void {
        const it = self.currentItem() orelse return;
        const tier = parseTier(it.tier);
        const hash_bound = (it.rev != null) or (it.choice != null and it.choice.?.revision != null);
        const verdict = core.may_land(tier, .owner, false, hash_bound, self.state.frozen);
        switch (verdict) {
            .allow => self.executeLand(false),
            .need_seal => {
                self.show_seal_modal = true;
                self.setStatus("L3+ change requires explicit seal confirmation (y/Enter to seal, Esc to cancel)");
            },
            .deny_frozen => self.setStatus("Blocked by Z3 safety kernel: Proofroom is FROZEN (Shift+F to unfreeze)"),
            .deny_unbound => self.setStatus("Blocked by Z3 safety kernel: revision hash not bound"),
            .deny_inferred_cap => self.setStatus("Blocked by Z3 safety kernel: inferred work capped at L2"),
        }
    }

    fn executeLand(self: *App, sealed: bool) void {
        const it = self.currentItem() orelse return;
        const id_copy = self.alloc.dupe(u8, it.id) catch return;
        defer self.alloc.free(id_copy);

        const tier = parseTier(it.tier);
        const hash_bound = (it.rev != null) or (it.choice != null and it.choice.?.revision != null);
        const verdict = core.may_land(tier, .owner, sealed, hash_bound, self.state.frozen);
        if (verdict != .allow) {
            self.setStatus("Z3 safety kernel refused land");
            return;
        }

        if (self.last_landed_id) |old| self.alloc.free(old);
        self.last_landed_id = self.alloc.dupe(u8, id_copy) catch null;

        if (self.demo_mode or self.offline) {
            self.setStatusFmt("Landed {s} (demo) · u to undo", .{it.slug});
            return;
        }
        const resp = self.http.land(it, sealed) catch {
            self.setStatus("Land request failed");
            return;
        };
        defer self.alloc.free(resp);
        if (std.mem.indexOf(u8, resp, "\"error\"") != null) {
            self.setStatus("Land refused by backend safety kernel");
        } else {
            self.setStatusFmt("Landed {s} · press u to undo", .{it.slug});
            self.refreshState();
        }
    }

    fn undoLastLand(self: *App) void {
        const id = self.last_landed_id orelse {
            self.setStatus("Nothing to undo");
            return;
        };
        if (self.demo_mode or self.offline) {
            self.setStatusFmt("Undid {s} (demo)", .{id});
            return;
        }
        const ok = self.http.unland(id) catch false;
        if (ok) {
            self.setStatusFmt("Restored {s}", .{id});
            self.refreshState();
        } else {
            self.setStatus("Undo failed");
        }
    }

    fn pickChoiceIndex(self: *App, idx: usize) void {
        const it = self.currentItem() orelse return;
        const ch = it.choice orelse {
            self.setStatus("No open Choice on this item");
            return;
        };
        if (idx >= ch.options.items.len) return;
        const opt = ch.options.items[idx];
        if (self.demo_mode or self.offline) {
            self.setStatusFmt("Picked [{d}] {s} (demo)", .{ idx + 1, opt.label });
            return;
        }
        const ok = self.http.chooseOption(it.id, ch.ask_id, ch.asks_version, opt.id) catch false;
        if (ok) {
            self.setStatusFmt("Picked [{d}] {s}", .{ idx + 1, opt.label });
            self.refreshState();
        } else {
            self.setStatus("Choice submission failed");
        }
    }

    fn pickRecommendedChoice(self: *App) void {
        const it = self.currentItem() orelse return;
        const ch = it.choice orelse return;
        for (ch.options.items, 0..) |o, i| {
            if (o.recommended or std.mem.eql(u8, o.id, ch.recommended)) {
                self.pickChoiceIndex(i);
                return;
            }
        }
        if (ch.options.items.len > 0) self.pickChoiceIndex(0);
    }

    fn openMechanicsBay(self: *App) void {
        const it = self.currentItem() orelse return;
        if (self.demo_mode or self.offline) {
            self.setStatusFmt("Mechanic's Bay -> Kaj tab {s}·{s} (demo)", .{ it.project, it.slug });
            return;
        }
        const ok = self.http.openBay(it.id) catch false;
        if (ok) {
            self.setStatusFmt("Opened Kaj Mechanic's Bay tab ({s}·{s})", .{ it.project, it.slug });
        } else {
            self.setStatus("Mechanic's Bay open failed");
        }
    }

    fn toggleFreeze(self: *App) void {
        const next = !self.state.frozen;
        self.state.frozen = next;
        if (!self.demo_mode and !self.offline) {
            _ = self.http.setFreeze(next) catch false;
        }
        self.setStatus(if (next) "FROZEN — all lands & captures halted (Shift+F to resume)" else "Unfrozen — normal operation");
    }

    /// Decode and upload any inline visual proof images (`.png`/`.jpg`) for the selected item.
    pub fn syncVisualTextures(self: *App, wl: anytype) void {
        const it = self.currentItem() orelse return;
        if (self.visuals_for_id) |cur| {
            if (std.mem.eql(u8, cur, it.id)) return;
            self.alloc.free(cur);
            self.visuals_for_id = null;
        }
        for (self.uploaded_visuals.items) |v| self.alloc.free(v.label);
        self.uploaded_visuals.clearRetainingCapacity();

        self.visuals_for_id = self.alloc.dupe(u8, it.id) catch return;
        for (it.visuals.items) |path| {
            if (self.uploaded_visuals.items.len >= 2) break;
            if (decodeImageViaFfmpeg(self.alloc, path, 360, 200)) |img| {
                defer self.alloc.free(img.rgba);
                const id = self.next_image_id;
                self.next_image_id += 1;
                if (wl.attachImage(id, img.w, img.h, img.rgba)) {
                    const base = std.fs.path.basename(path);
                    self.uploaded_visuals.append(self.alloc, .{
                        .image_id = id,
                        .width = img.w,
                        .height = img.h,
                        .label = self.alloc.dupe(u8, base) catch continue,
                    }) catch {};
                }
            }
        }
    }

    pub fn loadDemoState(self: *App) !void {
        self.state.deinit(self.alloc);
        self.state = .{ .frozen = false, .ripe = 2, .choices = 1, .working = 1 };

        // Item 1: Choice
        var it1: client.Item = .{
            .id = try self.alloc.dupe(u8, "T401"),
            .jj = try self.alloc.dupe(u8, "kxyz91ab"),
            .rev = try self.alloc.dupe(u8, "kxyz91ab"),
            .project = try self.alloc.dupe(u8, "segel"),
            .slug = try self.alloc.dupe(u8, "rounded-visual-proofs"),
            .title = try self.alloc.dupe(u8, "Enable rounded clip on inline visual proofs?"),
            .kind = try self.alloc.dupe(u8, "choice"),
            .tier = try self.alloc.dupe(u8, "L2"),
            .status = try self.alloc.dupe(u8, "waiting"),
            .model = try self.alloc.dupe(u8, "claude/claude-opus-5-6"),
            .workflow = try self.alloc.dupe(u8, "change"),
            .claim = try self.alloc.dupe(u8, "Zero-copy memfd RGBA textures render before/after screenshots at 120Hz in sgtg2."),
            .summary = try self.alloc.dupe(u8, "Verified 120Hz compositing with IMG_ROUNDED_CLIP across Retina fractional scale."),
            .risk = try self.alloc.dupe(u8, "Reversible local change; 1-key undo."),
            .adds = 84,
            .dels = 12,
            .unread = true,
        };
        try it1.blast.append(self.alloc, .{ .file = try self.alloc.dupe(u8, "projects/proofroom/src/wayland.zig"), .changes = 48, .adds = 44, .dels = 4 });
        try it1.blast.append(self.alloc, .{ .file = try self.alloc.dupe(u8, "projects/proofroom/src/render.zig"), .changes = 48, .adds = 40, .dels = 8 });
        try it1.checks.append(self.alloc, .{ .name = try self.alloc.dupe(u8, "malm"), .ok = true });
        try it1.checks.append(self.alloc, .{ .name = try self.alloc.dupe(u8, "zig-test"), .ok = true });
        try it1.assumptions.append(self.alloc, try self.alloc.dupe(u8, "Assumes 8px rounded radius matches Obsidian card chrome"));
        var ch1: client.Choice = .{
            .ask_id = try self.alloc.dupe(u8, "A1"),
            .asks_version = 1,
            .question = try self.alloc.dupe(u8, "Use 8px rounded GPU clip or sharp edge for visual proofs?"),
            .recommended = try self.alloc.dupe(u8, "rounded"),
            .reversibility = try self.alloc.dupe(u8, "undoable"),
            .revision = try self.alloc.dupe(u8, "kxyz91ab"),
        };
        try ch1.options.append(self.alloc, .{ .id = try self.alloc.dupe(u8, "rounded"), .label = try self.alloc.dupe(u8, "8px rounded GPU clip"), .recommended = true });
        try ch1.options.append(self.alloc, .{ .id = try self.alloc.dupe(u8, "sharp"), .label = try self.alloc.dupe(u8, "Sharp pixel-exact frame"), .recommended = false });
        it1.choice = ch1;
        try self.state.items.append(self.alloc, it1);

        // Item 2: Proof (L2)
        var it2: client.Item = .{
            .id = try self.alloc.dupe(u8, "T402"),
            .jj = try self.alloc.dupe(u8, "qnpuuzks"),
            .rev = try self.alloc.dupe(u8, "qnpuuzks"),
            .project = try self.alloc.dupe(u8, "varv"),
            .slug = try self.alloc.dupe(u8, "inline-chat-xray-api"),
            .title = try self.alloc.dupe(u8, "Add inline chat, X-ray, and X-Varv-Token auth"),
            .kind = try self.alloc.dupe(u8, "proof"),
            .tier = try self.alloc.dupe(u8, "L2"),
            .status = try self.alloc.dupe(u8, "done"),
            .model = try self.alloc.dupe(u8, "claude/claude-opus-5-6"),
            .workflow = try self.alloc.dupe(u8, "change"),
            .claim = try self.alloc.dupe(u8, "Native loopback clients talk directly to warm Workers with constant-time token auth."),
            .summary = try self.alloc.dupe(u8, "3/3 Bazel targets pass (proofroom_test, web_test, layer_dag_test)."),
            .risk = try self.alloc.dupe(u8, "Touches 3 files in projects/varv; 1-key jj undo."),
            .adds = 142,
            .dels = 6,
        };
        try it2.blast.append(self.alloc, .{ .file = try self.alloc.dupe(u8, "projects/varv/src/varv/proofroom.clj"), .changes = 92, .adds = 90, .dels = 2 });
        try it2.blast.append(self.alloc, .{ .file = try self.alloc.dupe(u8, "projects/varv/src/varv/web.clj"), .changes = 56, .adds = 52, .dels = 4 });
        try it2.checks.append(self.alloc, .{ .name = try self.alloc.dupe(u8, "check"), .ok = true });
        try it2.checks.append(self.alloc, .{ .name = try self.alloc.dupe(u8, "merge-check"), .ok = true });
        try self.state.items.append(self.alloc, it2);

        // Item 3: L3 Proof
        var it3: client.Item = .{
            .id = try self.alloc.dupe(u8, "T403"),
            .jj = try self.alloc.dupe(u8, "m98a3c12"),
            .rev = try self.alloc.dupe(u8, "m98a3c12"),
            .project = try self.alloc.dupe(u8, "guix"),
            .slug = try self.alloc.dupe(u8, "wire-proofroom-segel-ws3"),
            .title = try self.alloc.dupe(u8, "Switch Cmd+I Lens and WS 3 rules in segel"),
            .kind = try self.alloc.dupe(u8, "proof"),
            .tier = try self.alloc.dupe(u8, "L3"),
            .status = try self.alloc.dupe(u8, "done"),
            .model = try self.alloc.dupe(u8, "gemini/neon"),
            .workflow = try self.alloc.dupe(u8, "change"),
            .claim = try self.alloc.dupe(u8, "Removed segel corner glyph; wired Cmd+I floating Lens and WS 3 Proofroom Studio."),
            .summary = try self.alloc.dupe(u8, "Requires L3 explicit confirmation before landing system/home rule changes."),
            .risk = try self.alloc.dupe(u8, "Touches desktop/configs/segel/init.clj — requires L3 seal."),
            .adds = 28,
            .dels = 54,
        };
        try it3.blast.append(self.alloc, .{ .file = try self.alloc.dupe(u8, "desktop/configs/segel/init.clj"), .changes = 24, .adds = 18, .dels = 6 });
        try it3.checks.append(self.alloc, .{ .name = try self.alloc.dupe(u8, "malm"), .ok = true });
        try self.state.items.append(self.alloc, it3);

        self.chat_data = .{
            .worker = try self.alloc.dupe(u8, "W1"),
            .model = try self.alloc.dupe(u8, "claude/claude-opus-5-6"),
            .state = try self.alloc.dupe(u8, "warm"),
        };
        try self.chat_data.?.messages.append(self.alloc, .{
            .role = try self.alloc.dupe(u8, "user"),
            .text = try self.alloc.dupe(u8, "Build native Proofroom Studio + Cmd+I Lens on sgtg2."),
        });
        try self.chat_data.?.messages.append(self.alloc, .{
            .role = try self.alloc.dupe(u8, "assistant"),
            .text = try self.alloc.dupe(u8, "Ready in sandbox. Press i to ask a question or request an edit directly in this warm session."),
        });

        self.rebuildFilter();
    }
};

pub fn parseTier(s: []const u8) core.Tier {
    if (std.ascii.eqlIgnoreCase(s, "l0")) return .l0;
    if (std.ascii.eqlIgnoreCase(s, "l1")) return .l1;
    if (std.ascii.eqlIgnoreCase(s, "l2")) return .l2;
    if (std.ascii.eqlIgnoreCase(s, "l3")) return .l3;
    if (std.ascii.eqlIgnoreCase(s, "l4")) return .l4;
    return .l2;
}

pub fn filterLabel(f: core.Filter) []const u8 {
    return switch (f) {
        .all => "All",
        .proof => "Proof",
        .choice => "Choice",
        .working => "Working",
        .l3 => "L3",
    };
}

const DecodedRgba = struct { w: u32, h: u32, rgba: []u8 };

/// Best-effort bounded RGBA thumbnail decode via `ffmpeg` if installed on the host.
fn decodeImageViaFfmpeg(alloc: std.mem.Allocator, path: []const u8, w: u32, h: u32) ?DecodedRgba {
    const fds = sys.pipe2(.{ .CLOEXEC = true }) catch return null;
    const pid = sys.fork() catch {
        sys.close(fds[0]);
        sys.close(fds[1]);
        return null;
    };
    if (pid == 0) {
        sys.close(fds[0]);
        sys.dup2(fds[1], 1) catch sys.exit(1);
        sys.close(fds[1]);
        var path_z: [512]u8 = undefined;
        if (path.len >= path_z.len) sys.exit(1);
        @memcpy(path_z[0..path.len], path);
        path_z[path.len] = 0;
        var vf_buf: [64]u8 = undefined;
        const vf = std.fmt.bufPrint(vf_buf[0 .. vf_buf.len - 1], "scale={d}:{d}", .{ w, h }) catch sys.exit(1);
        vf_buf[vf.len] = 0;
        const argv = [_]?[*:0]const u8{
            "/run/current-system/profile/bin/ffmpeg",
            "-v",
            "error",
            "-i",
            @ptrCast(&path_z),
            "-frames:v",
            "1",
            "-vf",
            @ptrCast(&vf_buf),
            "-f",
            "rawvideo",
            "-pix_fmt",
            "rgba",
            "-",
            null,
        };
        _ = sys.execveZ("/run/current-system/profile/bin/ffmpeg", @ptrCast(&argv), sys.environZ()) catch {};
        sys.exit(127);
    }
    sys.close(fds[1]);
    defer sys.close(fds[0]);

    const need = @as(usize, w) * @as(usize, h) * 4;
    const out = alloc.alloc(u8, need) catch return null;
    var got: usize = 0;
    while (got < need) {
        const n = sys.read(fds[0], out[got..]) catch break;
        if (n == 0) break;
        got += n;
    }
    if (got < need) {
        alloc.free(out);
        return null;
    }
    return .{ .w = w, .h = h, .rgba = out };
}
