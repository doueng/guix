//! Phone binary delta-sync encoder and backpressure controller for kaj.
//!
//! Uses Malm-verified `phone_sync_malm.zig` for the <= 2 in-flight frame window
//! and coalescing law, and `virke.sgtg2`'s compact binary cell-grid delta wire
//! format (Section 5.2).
const std = @import("std");
const sgtg2 = @import("sgtg2");
const ps = @import("phone_sync_malm");
const pty = @import("pty.zig");

/// What a pane runs and how its terminal is set: the part of a frame's header that can
/// change while the grid does not.
pub const PaneState = struct {
    app_kind: sgtg2.AppKind = .unknown,
    alt_screen: bool = false,
    predict_echo_ok: bool = false,
    has_structured_val: bool = false,

    fn flags(self: PaneState) u8 {
        return (if (self.alt_screen) sgtg2.PHONE_FLAG_ALT_SCREEN else 0) |
            (if (self.predict_echo_ok) sgtg2.PHONE_FLAG_PREDICT_ECHO_OK else 0) |
            (if (self.has_structured_val) sgtg2.PHONE_FLAG_HAS_STRUCTURED_VAL else 0);
    }
};

const app_names = std.StaticStringMap(sgtg2.AppKind).initComptime(.{
    .{ "skal", .skal },
    .{ "agy", .agy },
    .{ "antigravity", .agy },
    .{ "claude", .claude },
    .{ "claude-code", .claude },
    .{ "pi", .pi },
    .{ "pi-sci", .pi },
    .{ "tern", .tern },
    .{ "jjui", .jjui },
    .{ "varv", .varv },
    .{ "nvim", .nvim },
    .{ "vim", .nvim },
    .{ "vi", .nvim },
    .{ "bash", .shell },
    .{ "zsh", .shell },
    .{ "fish", .shell },
    .{ "sh", .shell },
    .{ "dash", .shell },
    .{ "make", .build },
    .{ "guix", .build },
    .{ "bazel", .build },
    .{ "zig", .build },
    .{ "cargo", .build },
    .{ "ninja", .build },
});

/// The kind of the program called `name`, a bare name or a path.
pub fn appKindOf(name: []const u8) sgtg2.AppKind {
    return app_names.get(std.fs.path.basename(name)) orelse .unknown;
}

/// The kind of a process from its raw `/proc/<pid>/cmdline` and `comm`. argv[0] is the name
/// a program gives itself (skal runs as `exec -a skal bb`), but for a `#!/bin/sh` script it
/// is the shell and only comm names the script.
pub fn appKindOfProcess(cmdline: []const u8, comm: []const u8) sgtg2.AppKind {
    const by_argv = appKindOf(pty.processName(pastLoader(cmdline), comm));
    if (by_argv != .unknown and by_argv != .shell) return by_argv;
    const by_comm = appKindOf(std.mem.trim(u8, comm, " \t\r\n"));
    return if (by_comm != .unknown) by_comm else by_argv;
}

/// claude's foreign binary is started as `ld-linux-*.so.1 --argv0 <name> <file> ...`, which
/// leaves the loader's name in both argv[0] and comm.
fn pastLoader(cmdline: []const u8) []const u8 {
    var it = std.mem.splitScalar(u8, cmdline, 0);
    if (!std.mem.startsWith(u8, std.fs.path.basename(it.first()), "ld-linux")) return cmdline;
    if (!std.mem.eql(u8, it.next() orelse "", "--argv0")) return cmdline;
    return it.rest();
}

pub const PhoneClient = struct {
    pane_id: u16 = 0,
    sync: ps.PhoneSync = .{},
    pending_dirty: [8]u64 = @splat(0),
    need_keyframe: bool = true,
    fit_to_phone: bool = false,
    /// A retransmit came, so its sender missed the confirmation: a frame is owed even when
    /// nothing changed on the pane (a password prompt shows none of what is typed).
    owes_confirm: bool = false,

    pub fn onPaneUpdated(self: *PhoneClient, new_gen: u64, row_dirty: [8]u64, full_damage: bool) void {
        _ = ps.on_server_publish(&self.sync, new_gen);
        if (full_damage) {
            self.need_keyframe = true;
            self.pending_dirty = @splat(std.math.maxInt(u64));
        } else {
            for (0..8) |i| self.pending_dirty[i] |= row_dirty[i];
        }
    }

    /// Type sequenced input into `pane` unless it was typed before; the next frame confirms
    /// it. Input for a pane this client does not show is dropped unconfirmed: no frame it
    /// gets could show the result.
    pub fn applyInput(self: *PhoneClient, pane: anytype, in: sgtg2.PhoneInputSeq) void {
        if (in.pane_id != self.pane_id) return;
        if (!ps.on_input_applied(&self.sync, in.seq)) {
            self.owes_confirm = true;
            return;
        }
        if ((in.flags & sgtg2.PHONE_INPUT_BRACKETED_PASTE) != 0) pane.pasteInput(in.bytes) else pane.writeInput(in.bytes);
    }

    pub fn onAck(self: *PhoneClient, acked_gen: u64) void {
        _ = ps.on_ack(&self.sync, acked_gen);
    }

    pub fn mayResizePty(self: *const PhoneClient, laptop_mapped: bool) bool {
        return ps.phone_may_resize_pty(laptop_mapped, self.fit_to_phone);
    }

    /// Encode the next coalesced binary delta frame from `slab` into `out` if the
    /// 2-frame in-flight window permits it. Returns slice written, or null if held.
    pub fn buildNextFrame(self: *PhoneClient, slab: *const sgtg2.Sgtg2Slab, state: PaneState, out: []u8) ?[]const u8 {
        if (!ps.can_send(&self.sync)) return null;
        const snap = sgtg2.beginRead(slab) orelse return null;
        const meta = snap.meta;
        const slot = snap.slot;
        const cols: usize = meta.cols;
        const rows: usize = @min(meta.rows, sgtg2.MAX_ROWS);
        const cell_limit = @min(@as(usize, meta.cell_count), sgtg2.MAX_CELLS);

        var flags: u8 = state.flags();
        if (self.need_keyframe) flags |= sgtg2.PHONE_FLAG_KEYFRAME;
        if ((meta.flags & sgtg2.FLAG_CURSOR_VIS) != 0) flags |= sgtg2.PHONE_FLAG_CURSOR_VIS;

        // Reserve 22-byte header (u16 changed_rows supports up to MAX_ROWS = 512)
        if (out.len < sgtg2.PHONE_HEADER_LEN) return null;
        var pos: usize = sgtg2.PHONE_HEADER_LEN;
        var changed_rows: u16 = 0;
        for (0..rows) |r| {
            const dirty = self.need_keyframe or ((self.pending_dirty[r >> 6] & (@as(u64, 1) << @intCast(r & 63))) != 0);
            if (!dirty) continue;
            const off = r * cols;
            if (off + cols > cell_limit) break;
            const written = sgtg2.encodePhoneRow(out[pos..], @intCast(r), slot.cells[off .. off + cols]) catch break;
            pos += written;
            changed_rows += 1;
            if (changed_rows == sgtg2.MAX_ROWS) break;
        }
        if (!sgtg2.validateSeq(slab, snap.slot_idx, snap.seq)) return null;

        const sent_gen = ps.mark_sent(&self.sync);
        const metrics = meta.resolveMetrics(&slab.hdr);
        const cw = @max(metrics.cell_w, 1);
        const ch = @max(metrics.cell_h, 1);
        _ = sgtg2.writePhoneHeader(out[0..sgtg2.PHONE_HEADER_LEN], .{
            .pane_id = self.pane_id,
            .gen = sent_gen,
            .cols = meta.cols,
            .rows = meta.rows,
            .cursor_x = @intFromFloat(@floor(meta.cursor_x_px / @as(f32, @floatFromInt(cw)))),
            .cursor_y = @intFromFloat(@floor(meta.cursor_y_px / @as(f32, @floatFromInt(ch)))),
            .flags = flags,
            .app_kind = @intFromEnum(state.app_kind),
            .changed_rows = changed_rows,
        }) catch return null;

        self.need_keyframe = false;
        self.owes_confirm = false;
        self.pending_dirty = @splat(0);
        return out[0..pos];
    }
};
