const std = @import("std");
const sys = @import("sys");
const scene_mod = @import("scene.zig");
const core = @import("audit_core_malm");

pub const MAX_TRACKED_WINS = core.MAX_TRACKED_WINS;

pub const FrameAudit = struct {
    enabled: bool = false,
    frames_audited: u64 = 0,
    ui_desync_frames: u64 = 0,
    tab_leak_frames: u64 = 0,
    blank_pane_frames: u64 = 0,
    hole_frames: u64 = 0,
    reversal_frames: u64 = 0,
    grid_frames: u64 = 0,
    sgtg2_frames: u64 = 0,
    sgtg_invalid_frames: u64 = 0,
    base_mismatch_frames: u64 = 0,
    base_gap_frames: u64 = 0,

    tracked: core.TrackedWins = .{},
    prev_tiled_area: i64 = 0,
    prev_tiled_count: usize = 0,

    sig_history: core.SigHistory = .{},

    pub fn init(self: *FrameAudit) void {
        self.* = .{};
        if (sys.getenv("SEGEL_FRAME_AUDIT")) |v| {
            self.enabled = std.mem.eql(u8, v, "1");
        }
    }

    pub fn reset(self: *FrameAudit, cur_mismatch: u64, cur_gap: u64) void {
        const en = self.enabled;
        self.* = .{
            .enabled = en,
            .base_mismatch_frames = cur_mismatch,
            .base_gap_frames = cur_gap,
        };
    }

    pub fn recordSceneFrame(
        self: *FrameAudit,
        scene: *const scene_mod.Scene,
        ghost_area: i64,
        logical_w: i32,
        logical_h: i32,
        now_ms: i64,
    ) void {
        if (!self.enabled) return;
        self.frames_audited += 1;

        if (!scene.has_pending and !scene.ui_motion.active() and scene.active_len > 0) {
            for (scene.ui_tree.quads[0..scene.ui_tree.quads_len]) |ind| {
                if (ind.anim_id == 0 or ind.anim_id >= 100 or ind.opacity < 0.95) continue;
                const ind_cx = ind.x + ind.w * 0.5;
                var best_win: u64 = 0;
                var best_dist: f32 = 4.0;
                for (scene.ui_tree.quads[0..scene.ui_tree.quads_len]) |pill| {
                    if (pill.anim_id < 100 or pill.opacity < 0.95) continue;
                    const pill_cx = pill.x + pill.w * 0.5;
                    const d = @abs(pill_cx - ind_cx);
                    if (d < best_dist) {
                        best_dist = d;
                        best_win = pill.anim_id - 100;
                    }
                }
                if (best_win != 0 and !containsId(scene.active_wins[0..scene.active_len], best_win)) {
                    self.ui_desync_frames += 1;
                    break;
                }
            }
        }

        for (scene.ui_tree.quads[0..scene.ui_tree.quads_len]) |ind| {
            if (ind.anim_id == 0 or ind.anim_id >= 100 or ind.opacity <= 0.05) continue;
            var min_x: f32 = 1e9;
            var max_x: f32 = -1e9;
            var found_pill = false;
            for (scene.ui_tree.groups[0..scene.ui_tree.groups_len]) |g| {
                if (g.id < 100) continue;
                if (@abs(g.y - ind.y) >= 2.0) continue;
                min_x = @min(min_x, g.x);
                max_x = @max(max_x, g.x + g.w);
                found_pill = true;
            }
            if (found_pill and (ind.x < min_x - 0.5 or ind.x + ind.w > max_x + 0.5)) {
                self.tab_leak_frames += 1;
                break;
            }
        }

        var cur_tiled_count: usize = 0;
        var cur_tiled_area: i64 = 0;
        for (scene.active_wins[0..scene.active_len]) |pw| {
            if (pw.floating) continue;
            cur_tiled_count += 1;
            const r = if (pw.draw.w > 0 and pw.draw.h > 0) pw.draw else pw.slot();
            cur_tiled_area += @as(i64, @intFromFloat(@max(r.w, 0.0))) * @as(i64, @intFromFloat(@max(r.h, 0.0)));
        }
        if (core.is_wallpaper_hole(
            self.prev_tiled_count,
            self.prev_tiled_area,
            cur_tiled_count,
            cur_tiled_area,
            ghost_area,
            logical_w,
            logical_h,
        )) {
            self.hole_frames += 1;
        }
        self.prev_tiled_count = cur_tiled_count;
        self.prev_tiled_area = cur_tiled_area;

        const sig = layoutSignature(scene.active_wins[0..scene.active_len]);
        if (self.sig_history.record(sig, now_ms)) {
            self.reversal_frames += 1;
        }
    }

    pub fn isNewlyVisible(self: *const FrameAudit, win_id: u64) bool {
        return self.tracked.isNewlyVisible(win_id);
    }

    pub fn commitVisibleIds(self: *FrameAudit, wins: []const scene_mod.PlacedWindow) void {
        if (!self.enabled) return;
        self.tracked.clear();
        const n = core.tracked_clamp_len(wins.len);
        for (wins[0..n]) |pw| _ = self.tracked.push(pw.win_id);
    }

    pub fn recordBlankPane(self: *FrameAudit) void {
        if (!self.enabled) return;
        self.blank_pane_frames += 1;
    }
};

fn containsId(wins: []const scene_mod.PlacedWindow, id: u64) bool {
    for (wins) |pw| {
        if (pw.win_id == id) return true;
    }
    return false;
}

fn layoutSignature(wins: []const scene_mod.PlacedWindow) u64 {
    var ids: [MAX_TRACKED_WINS]u64 = undefined;
    const n = @min(wins.len, MAX_TRACKED_WINS);
    for (0..n) |i| ids[i] = wins[i].win_id;
    var i: usize = 1;
    while (i < n) : (i += 1) {
        const key = ids[i];
        var j = i;
        while (j > 0 and ids[j - 1] > key) : (j -= 1) ids[j] = ids[j - 1];
        ids[j] = key;
    }
    var h = std.hash.Wyhash.init(0x5E6E1);
    h.update(std.mem.asBytes(&n));
    for (ids[0..n]) |id| h.update(std.mem.asBytes(&id));
    return h.final();
}
