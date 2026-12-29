const std = @import("std");
const linux = std.os.linux;
const native_comp = @import("../hal/native_compositor.zig");
const drm_dcp = @import("drm_dcp.zig");
const egl = @import("egl_gles.zig");

pub const Report = struct {
    atomic: bool = false,
    connector_id: u32 = 0,
    crtc_id: u32 = 0,
    primary_plane: u32 = 0,
    overlay_plane: u32 = 0,
    width: u32 = 0,
    height: u32 = 0,
    refresh: u32 = 0,
    frames: u64 = 0,
    modeset_ok: bool = false,
    submitted: u64 = 0,
    completed: u64 = 0,
    failed: u64 = 0,
    in_fences: u64 = 0,
    out_fences: u64 = 0,
    out_fences_signaled: u64 = 0,
    overlay_frames: u64 = 0,
    first_seq: u32 = 0,
    last_seq: u32 = 0,
    elapsed_ms: u64 = 0,

    pub fn ok(self: Report) bool {
        return self.atomic and self.modeset_ok and self.failed == 0 and
            self.completed == self.frames and self.submitted == self.frames;
    }
};

fn nowMs() u64 {
    var ts: linux.timespec = undefined;
    _ = linux.clock_gettime(.MONOTONIC, &ts);
    return @as(u64, @intCast(ts.sec)) * 1000 + @as(u64, @intCast(ts.nsec)) / 1_000_000;
}

fn drainFlips(drm: *const drm_dcp.DrmDevice, out: *native_comp.OutputRenderer, rep: *Report, ms: i32) void {
    var pfd = [1]linux.pollfd{.{ .fd = drm.fd, .events = linux.POLL.IN, .revents = 0 }};
    if (linux.poll(&pfd, 1, ms) == 0) return;
    var evs: [8]drm_dcp.DrmEvent = undefined;
    const n = drm.readEvents(&evs);
    for (evs[0..n]) |ev| switch (ev) {
        .flip_complete => |fc| {
            if (rep.completed == 0) rep.first_seq = fc.sequence;
            rep.last_seq = fc.sequence;
            if (out.state.flipComplete(fc.sequence)) |old| {
                const f = out.out_fences[old];
                var tries: u32 = 0;
                while (f >= 0 and !drm_dcp.fenceSignaled(f) and tries < 50) : (tries += 1) {
                    var p2 = [1]linux.pollfd{.{ .fd = f, .events = linux.POLL.IN, .revents = 0 }};
                    _ = linux.poll(&p2, 1, 1);
                }
                if (f >= 0 and drm_dcp.fenceSignaled(f)) rep.out_fences_signaled += 1;
            }
            rep.completed = out.state.completed;
        },
        else => {},
    };
}

pub fn run(card_path: []const u8, frames: u64) !Report {
    var rep: Report = .{ .frames = frames };
    var z: [256]u8 = @splat(0);
    if (card_path.len >= z.len) return error.NameTooLong;
    @memcpy(z[0..card_path.len], card_path);
    const rc = linux.open(@ptrCast(&z), .{ .ACCMODE = .RDWR, .CLOEXEC = true }, 0);
    if (linux.errno(rc) != .SUCCESS) return error.OpenCardFailed;
    var drm = drm_dcp.DrmDevice.init(@intCast(rc));
    defer drm.close();
    rep.atomic = drm.atomic_enabled;
    if (!drm.atomic_enabled) return rep;

    const topo = drm.discoverTopology();
    const pipe = drm_dcp.selectOutputPipe(&topo) orelse return error.NoOutputPipe;
    rep.connector_id = pipe.connector_id;
    rep.crtc_id = pipe.crtc.crtc_id;
    rep.primary_plane = pipe.primary.plane_id;
    if (pipe.overlay) |ov| rep.overlay_plane = ov.plane_id;
    rep.width = pipe.width();
    rep.height = pipe.height();
    rep.refresh = pipe.mode.vrefresh;

    var out: native_comp.OutputRenderer = .{};
    try out.init(.gpu, rep.width, rep.height, drm.fd);
    defer out.deinit(&drm);
    try out.setupScanout(&drm, pipe, 1.0);

    var ov_plan: drm_dcp.DcpPlanePlan = .{};
    const ov_size: u32 = @max(@min(rep.width, rep.height) / 4, 16);
    if (pipe.overlay != null) {
        const slot = drm_dcp.ScanoutState.SLOTS - 1;
        out.scanout[slot] = try out.gpu.allocScanout(ov_size, ov_size, egl.DRM_FORMAT_XRGB8888);
        const d = &out.scanout[slot].desc;
        out.fb_ids[slot] = drm.addFb2(d.width, d.height, d.format, out.scanout[slot].handle, d.planes[0].pitch, d.planes[0].offset, d.planes[0].modifier) orelse return error.AddFbFailed;
        out.list.reset(ov_size, ov_size, .{ .r = 0.95, .g = 0.75, .b = 0.05, .a = 1 });
        _ = out.gpu.draw(&out.list, &out.scanout[slot].target, null);
        out.gpu.finish();
        ov_plan = .{
            .overlay_active = true,
            .overlay_fb_id = out.fb_ids[slot],
            .overlay_src = .{ .x = 0, .y = 0, .w = @floatFromInt(ov_size), .h = @floatFromInt(ov_size) },
        };
    }

    const t0 = nowMs();
    var i: u64 = 0;
    while (i < frames) : (i += 1) {
        const t: f32 = @as(f32, @floatFromInt(i % 60)) / 60.0;
        out.list.reset(rep.width, rep.height, .{ .r = 0.1 + 0.5 * t, .g = 0.2, .b = 0.6 - 0.5 * t, .a = 1 });
        if (ov_plan.overlay_active) {
            const span = rep.width - ov_size;
            ov_plan.overlay_dst = .{ .x = @intCast((i * 8) % @max(span, 1)), .y = @intCast((rep.height - ov_size) / 2), .w = @intCast(ov_size), .h = @intCast(ov_size) };
        }
        var waits: u32 = 0;
        var slot_opt = out.state.acquire();
        while (slot_opt == null and waits < 20) : (waits += 1) {
            drainFlips(&drm, &out, &rep, 50);
            slot_opt = out.state.acquire();
        }
        const slot = slot_opt orelse break;
        _ = out.gpu.draw(&out.list, &out.scanout[slot].target, null);
        const in_fence = out.gpu.createFenceFd();
        defer if (in_fence >= 0) {
            _ = linux.close(in_fence);
        };
        if (in_fence < 0) out.gpu.finish();
        var out_fence: i32 = -1;
        const frame: drm_dcp.FrameCommit = .{
            .primary_fb_id = out.fb_ids[slot],
            .plan = ov_plan,
            .in_fence_fd = in_fence,
            .out_fence = &out_fence,
        };
        var batch: drm_dcp.AtomicBatch = .{};
        const built = if (out.state.needs_modeset)
            drm_dcp.buildModeset(&batch, &pipe, out.mode_blob, frame)
        else
            drm_dcp.buildPageFlip(&batch, &pipe, frame);
        if (!built or !drm.commitBatchUser(&batch, out.state.commitFlags(), slot)) {
            if (out_fence >= 0) _ = linux.close(out_fence);
            out.state.commitFailed();
            break;
        }
        if (out.out_fences[slot] >= 0) _ = linux.close(out.out_fences[slot]);
        out.out_fences[slot] = out_fence;
        out.state.committed(slot);
        if (i == 0) rep.modeset_ok = true;
        if (in_fence >= 0) rep.in_fences += 1;
        if (out_fence >= 0) rep.out_fences += 1;
        if (ov_plan.overlay_active) rep.overlay_frames += 1;
    }
    var waits: u32 = 0;
    while (out.state.pending != null and waits < 20) : (waits += 1) drainFlips(&drm, &out, &rep, 50);
    rep.elapsed_ms = nowMs() - t0;
    rep.submitted = out.state.submitted;
    rep.failed = out.state.failed;
    rep.completed = out.state.completed;
    return rep;
}
