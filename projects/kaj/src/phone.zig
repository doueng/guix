//! Phone binary delta-sync encoder and backpressure controller for kaj.
//!
//! Uses Malm-verified `phone_sync_malm.zig` for the <= 2 in-flight frame window
//! and coalescing law, and `virke.sgtg2`'s compact binary cell-grid delta wire
//! format (Section 5.2).
const std = @import("std");
const sgtg2 = @import("sgtg2");
const ps = @import("phone_sync_malm.zig");

pub const PhoneClient = struct {
    pane_id: u16 = 0,
    sync: ps.PhoneSync = .{},
    pending_dirty: [8]u64 = @splat(0),
    need_keyframe: bool = true,
    fit_to_phone: bool = false,

    pub fn onPaneUpdated(self: *PhoneClient, new_gen: u64, row_dirty: [8]u64, full_damage: bool) void {
        _ = ps.on_server_publish(&self.sync, new_gen);
        if (full_damage) {
            self.need_keyframe = true;
            self.pending_dirty = @splat(std.math.maxInt(u64));
        } else {
            for (0..8) |i| self.pending_dirty[i] |= row_dirty[i];
        }
    }

    pub fn onAck(self: *PhoneClient, acked_gen: u64) void {
        _ = ps.on_ack(&self.sync, acked_gen);
    }

    pub fn mayResizePty(self: *const PhoneClient, laptop_mapped: bool) bool {
        return ps.phone_may_resize_pty(laptop_mapped, self.fit_to_phone);
    }

    /// Encode the next coalesced binary delta frame from `slab` into `out` if the
    /// 2-frame in-flight window permits it. Returns slice written, or null if held.
    pub fn buildNextFrame(self: *PhoneClient, slab: *const sgtg2.Sgtg2Slab, has_structured_val: bool, out: []u8) ?[]const u8 {
        if (!ps.can_send(&self.sync)) return null;
        const snap = sgtg2.beginRead(slab) orelse return null;
        const meta = snap.meta;
        const slot = snap.slot;
        const cols: usize = meta.cols;
        const rows: usize = @min(meta.rows, sgtg2.MAX_ROWS);
        const cell_limit = @min(@as(usize, meta.cell_count), sgtg2.MAX_CELLS);

        var flags: u8 = 0;
        if (self.need_keyframe) flags |= sgtg2.PHONE_FLAG_KEYFRAME;
        if ((meta.flags & sgtg2.FLAG_CURSOR_VIS) != 0) flags |= sgtg2.PHONE_FLAG_CURSOR_VIS;
        if (has_structured_val) flags |= sgtg2.PHONE_FLAG_HAS_STRUCTURED_VAL;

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
            .changed_rows = changed_rows,
        }) catch return null;

        self.need_keyframe = false;
        self.pending_dirty = @splat(0);
        return out[0..pos];
    }
};
