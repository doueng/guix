//! The planes' framebuffers and refusals against a stand-in kernel.
const std = @import("std");
const sys = @import("sys");
const dl = @import("../native/draw_list.zig");
const egl = @import("../native/egl_gles.zig");
const drm = @import("../native/drm_dcp.zig");
const nc = @import("native_compositor.zig");
const wl_server = @import("../native/wl_server.zig");

const W = 64;
const H = 48;
const TILED = 7;
const UNSUPPORTED = 9;
const PRIMARY = 31;
const OVERLAY = 41;
/// The property ids of plane `id` are `id * 100` and up, FB_ID first.
const N_PROPS = 10;

fn planeInfo(id: u32) drm.DrmPlaneInfo {
    const p = id * 100;
    var f = drm.PlaneFormats.linear(&.{ egl.DRM_FORMAT_XRGB8888, egl.DRM_FORMAT_NV12 });
    f.modifiers[1] = TILED;
    f.masks[1] = 0b01;
    f.modifier_len = 2;
    return .{ .plane_id = id, .formats = f, .prop_fb_id = p, .prop_crtc_id = p + 1, .prop_src_x = p + 2, .prop_src_y = p + 3, .prop_src_w = p + 4, .prop_src_h = p + 5, .prop_crtc_x = p + 6, .prop_crtc_y = p + 7, .prop_crtc_w = p + 8, .prop_crtc_h = p + 9 };
}

/// KMS as segel sees it: framebuffers, GEM handles, and what the planes read.
const Kernel = struct {
    const Fb = struct { id: u32 = 0, token: u32 = 0, w: u32 = 0, h: u32 = 0, format: u32 = 0, modifier: u64 = 0 };
    const Planes = struct { primary: u32 = 0, overlay: u32 = 0 };
    const Refusal = struct { key: u64, frame: u64, nth: usize };
    /// How many refusals segel remembers (ClientPlanes.rejects).
    const REMEMBERED = 8;

    rnd: std.Random,
    refuse_test: u8 = 0,
    refuse_real: u8 = 0,
    fbs: [64]Fb = @splat(.{}),
    next_fb: u32 = 10,
    handles: [8]u32 = @splat(0),
    shown: Planes = .{},
    queued: ?Planes = null,
    refusals: [32]Refusal = undefined,
    n_refusals: usize = 0,
    /// The renderer's frame count, by which refusals age.
    frame: u64 = 0,
    wrong: ?[]const u8 = null,
    refused_tests: usize = 0,
    refused_commits: usize = 0,
    retried: usize = 0,

    threadlocal var current: *Kernel = undefined;
    const failed: usize = @bitCast(@as(isize, -22));

    fn blame(k: *Kernel, why: []const u8) usize {
        if (k.wrong == null) k.wrong = why;
        return failed;
    }

    fn fb(k: *Kernel, id: u32) ?*Fb {
        for (&k.fbs) |*f| if (id != 0 and f.id == id) return f;
        return null;
    }

    fn token(k: *Kernel, id: u32) u32 {
        return if (k.fb(id)) |f| f.token else 0;
    }

    fn ioctl(_: i32, request: u32, arg: usize) usize {
        const k = current;
        switch (request) {
            drm.DRM_IOCTL_GET_CAP => @as(*drm.DrmGetCap, @ptrFromInt(arg)).value = 1,
            drm.DRM_IOCTL_PRIME_FD_TO_HANDLE => {
                const r: *drm.DrmPrimeHandle = @ptrFromInt(arg);
                r.handle = @intCast(r.fd);
                if (std.mem.indexOfScalar(u32, &k.handles, r.handle) != null) return 0;
                const i = std.mem.indexOfScalar(u32, &k.handles, 0) orelse return k.blame("GEM handles leak");
                k.handles[i] = r.handle;
            },
            drm.DRM_IOCTL_GEM_CLOSE => {
                const r: *drm.DrmGemClose = @ptrFromInt(arg);
                const i = std.mem.indexOfScalar(u32, &k.handles, r.handle) orelse return k.blame("a GEM handle is closed twice");
                k.handles[i] = 0;
            },
            drm.DRM_IOCTL_MODE_ADDFB2 => {
                const r: *drm.DrmModeFbCmd2 = @ptrFromInt(arg);
                if (std.mem.indexOfScalar(u32, &k.handles, r.handles[0]) == null) return k.blame("a framebuffer over a closed handle");
                if (r.modifier[0] == UNSUPPORTED) return k.blame("a framebuffer in a layout no plane takes");
                for (&k.fbs) |*f| if (f.id == 0) {
                    k.next_fb += 1;
                    f.* = .{ .id = k.next_fb, .token = r.handles[0], .w = r.width, .h = r.height, .format = r.pixel_format, .modifier = r.modifier[0] };
                    r.fb_id = f.id;
                    return 0;
                };
                return k.blame("framebuffers leak");
            },
            drm.DRM_IOCTL_MODE_RMFB => {
                const id = @as(*const u32, @ptrFromInt(arg)).*;
                const f = k.fb(id) orelse return k.blame("a framebuffer is removed twice");
                const q = k.queued orelse Planes{};
                if (id == k.shown.primary or id == k.shown.overlay or id == q.primary or id == q.overlay) return k.blame("a framebuffer on a plane is removed");
                f.* = .{};
            },
            drm.DRM_IOCTL_MODE_ATOMIC => return k.atomic(@ptrFromInt(arg)),
            else => return k.blame("an ioctl this kernel does not know"),
        }
        return 0;
    }

    fn atomic(k: *Kernel, r: *const drm.DrmModeAtomic) usize {
        const objs = @as([*]const u32, @ptrFromInt(r.objs_ptr))[0..r.count_objs];
        const counts: [*]const u32 = @ptrFromInt(r.count_props_ptr);
        const props: [*]const u32 = @ptrFromInt(r.props_ptr);
        const values: [*]const u64 = @ptrFromInt(r.prop_values_ptr);
        const is_test = r.flags & drm.DRM_MODE_ATOMIC_TEST_ONLY != 0;
        if (!is_test and k.queued != null) return k.blame("a commit while a flip is pending");
        var next = k.shown;
        var key = std.hash.Wyhash.init(0);
        var client = false;
        var at: usize = 0;
        for (objs, 0..) |obj, i| {
            defer at += counts[i];
            if (obj != PRIMARY and obj != OVERLAY) continue;
            for (props[at..][0..counts[i]], values[at..][0..counts[i]]) |p, v| {
                const what = p -% obj * 100;
                if (what >= N_PROPS) continue;
                if (what == 0) {
                    const id: u32 = @intCast(v);
                    if (obj == PRIMARY) next.primary = id else next.overlay = id;
                    if (id == 0) continue;
                    const f = k.fb(id) orelse return k.blame("a commit of a removed framebuffer");
                    if (f.token != 0) client = true;
                    key.update(std.mem.asBytes(&[_]u64{ obj, @intFromBool(f.token != 0), f.w, f.h, f.format, f.modifier }));
                } else if (what != 6 and what != 7 and v != 0) key.update(std.mem.asBytes(&[_]u64{ p, v }));
            }
        }
        if (next.primary == 0) return k.blame("nothing on the primary plane");
        const id = key.final();
        if (client) {
            for (k.refusals[0..k.n_refusals]) |*x| if (x.key == id) {
                if (k.frame < x.frame + 600 and k.refused_tests + k.refused_commits < x.nth + REMEMBERED) return k.blame("asked again right after a refusal");
                k.retried += 1;
                x.key = 0;
            };
            if (k.rnd.uintLessThan(u8, 100) < if (is_test) k.refuse_test else k.refuse_real) {
                if (is_test) k.refused_tests += 1 else k.refused_commits += 1;
                const slot = for (k.refusals[0..k.n_refusals], 0..) |x, i| {
                    if (x.key == 0) break i;
                } else blk: {
                    k.n_refusals += 1;
                    break :blk k.n_refusals - 1;
                };
                k.refusals[slot] = .{ .key = id, .frame = k.frame, .nth = k.refused_tests + k.refused_commits };
                return failed;
            }
        }
        if (!is_test) k.queued = next;
        return 0;
    }
};

/// What the client side wants on screen: the window's and the video's buffer.
const Scene = struct {
    win: u32 = 0,
    video: u32 = 0,
    cover: enum { none, between, top } = .none,
    shade: u8 = 0,
    x: u8 = 0,
};

const Rig = struct {
    out: nc.OutputRenderer,
    wl: *wl_server.NativeWaylandServer,
    k: *Kernel,
    cmds: [8]dl.Cmd,
    scene: Scene = .{},
    /// The scene drawn into each of segel's own buffers.
    drawn: [drm.ScanoutState.SLOTS]Scene = @splat(.{}),
    next: u32 = 1000,

    const dev: drm.DrmDevice = .{ .fd = 1, .atomic_enabled = true, .ioctl = Kernel.ioctl };

    fn attach(r: *Rig, si: usize, slot: usize) void {
        const s = &r.wl.surfaces[si];
        s.used = true;
        s.held_buffer = 1;
        s.held_serial = r.wl.buffers[slot].serial;
        s.commit_count += 1;
        const t: u32 = @intCast(r.wl.buffers[slot].dmabuf_planes[0].fd);
        if (si == 0) r.scene.win = t else r.scene.video = t;
    }

    fn create(r: *Rig, si: usize, slot: usize, rnd: std.Random) void {
        r.next += 1;
        const video = si == 1;
        const big = !video and rnd.boolean();
        const b = &r.wl.buffers[slot];
        b.* = .{ .used = true, .kind = .dmabuf, .serial = r.next, .width = if (video) 16 else if (big) W * 2 else W, .height = if (video) 16 else if (big) H * 2 else H, .format = if (video) egl.DRM_FORMAT_NV12 else egl.DRM_FORMAT_XRGB8888, .dmabuf_plane_count = if (video) 2 else 1 };
        const mod: u64 = if (video) 0 else ([_]u64{ 0, TILED, TILED, UNSUPPORTED })[rnd.uintLessThan(usize, 4)];
        for (b.dmabuf_planes[0..b.dmabuf_plane_count]) |*p| {
            p.fd = @intCast(r.next);
            p.modifier = mod;
        }
        r.attach(si, slot);
    }

    fn compose(r: *Rig) void {
        r.out.list = dl.DrawList.init(&r.cmds, W, H, .{ .r = 0, .g = 0, .b = 0, .a = 1 });
        const l = &r.out.list;
        const all: dl.Rect = .{ .x = 0, .y = 0, .w = W, .h = H };
        const add = struct {
            fn f(list: *dl.DrawList, c: dl.Cmd) void {
                list.cmds[list.len] = c;
                list.len += 1;
            }
        }.f;
        const quad: dl.Cmd = .{ .rect = .{ .rect = all, .fill = .{ .r = @as(f32, @floatFromInt(r.scene.shade)) / 255, .g = 0, .b = 0, .a = 0.5 }, .clip = all } };
        if (r.scene.win != 0) add(l, .{ .texture = .{ .src = .{ .surface = 0 }, .rect = all, .has_alpha = false, .clip = all } });
        if (r.scene.cover == .between) add(l, quad);
        if (r.scene.video != 0) add(l, .{ .texture = .{ .src = .{ .surface = 1 }, .rect = .{ .x = @floatFromInt(r.scene.x), .y = 8, .w = 16, .h = 16 }, .has_alpha = false, .clip = all } });
        if (r.scene.cover == .top) add(l, quad);
    }

    fn render(r: *Rig) !nc.FrameReport {
        r.compose();
        r.k.frame = r.out.frames;
        const rep = r.out.render(&dev);
        if (rep.committed) {
            if (!rep.direct) r.drawn[r.out.state.pending.?] = r.scene;
            try r.fresh();
        }
        if (r.k.wrong) |why| {
            std.debug.print("{s}\n", .{why});
            return error.TestUnexpectedResult;
        }
        try std.testing.expectEqualSlices(u32, &@as([8]u32, @splat(0)), &r.k.handles);
        return rep;
    }

    /// The frame just queued shows the scene as it is now.
    fn fresh(r: *Rig) !void {
        const q = r.k.queued.?;
        const s = r.scene;
        const over = r.k.token(q.overlay);
        if (r.k.token(q.primary) != 0) {
            try std.testing.expectEqual(s.win, r.k.token(q.primary));
            try std.testing.expectEqual(s.video, over);
            return std.testing.expectEqual(.none, s.cover);
        }
        var d = r.drawn[q.primary - 1];
        // The plane hides whatever picture was drawn under it.
        if (over != 0) d.video = over;
        try std.testing.expectEqual(s, d);
    }

    fn flip(r: *Rig) void {
        if (r.out.state.pending == null) return;
        r.k.shown = r.k.queued.?;
        r.k.queued = null;
        _ = r.out.state.flipComplete(0);
        r.out.planes.holds.flipped();
        r.out.planes.purge(r.wl);
    }
};

test "pbt: whatever the kernel refuses, the next frame shows the scene and no plane loses its framebuffer" {
    if (egl.enabled) return error.SkipZigTest;
    var seed: u64 = 0x923;
    if (sys.getenv("SEGEL_TEST_SEED")) |v| seed = std.fmt.parseInt(u64, v, 0) catch seed;
    var scale: usize = 1;
    if (sys.getenv("SEGEL_TEST_SCALE")) |v| scale = std.fmt.parseInt(usize, v, 10) catch scale;
    const wl = try std.testing.allocator.create(wl_server.NativeWaylandServer);
    defer std.testing.allocator.destroy(wl);
    const r = try std.testing.allocator.create(Rig);
    defer std.testing.allocator.destroy(r);
    const n_slots = 40;
    var reach = std.EnumArray(enum { direct, direct_overlay, video, plane_only, drawn, refused_test, refused_commit, retried, full_table }, usize).initFill(0);

    for (0..200 * scale) |case| {
        errdefer std.debug.print("PBT FAIL [plane refusals]: SEGEL_TEST_SEED=0x{x} case={d}\n", .{ seed, case });
        var prng = std.Random.DefaultPrng.init(seed +% case *% 0x9e3779b97f4a7c15);
        const rnd = prng.random();
        var k: Kernel = .{ .rnd = rnd };
        Kernel.current = &k;
        const own = drm.ScanoutState.SLOTS - 1;
        for (0..own) |i| k.fbs[i] = .{ .id = @intCast(i + 1), .w = W, .h = H };
        k.shown.primary = 1;
        wl.* = .{};
        r.* = .{ .out = .{}, .wl = wl, .k = &k, .cmds = undefined };
        r.out.mode = .gpu;
        r.out.gpu_ready = true;
        r.out.width = W;
        r.out.height = H;
        r.out.wl = wl;
        r.out.pipe = .{ .connector_id = 1, .crtc = .{ .crtc_id = 2 }, .primary = planeInfo(PRIMARY), .overlay = planeInfo(OVERLAY) };
        r.out.planes.dev = .{ .fd = 2, .ioctl = Kernel.ioctl };
        r.out.fb_ids = .{ 1, 2, 0 };
        r.out.state = .{ .slot_count = own, .needs_modeset = false, .front = 0 };

        var weight: [7]u32 = undefined;
        for (&weight) |*x| x.* = ([_]u32{ 0, 1, 3, 9 })[rnd.uintLessThan(usize, 4)];
        weight[0] += 1;
        const mood = ([_]u8{ 0, 10, 60 })[rnd.uintLessThan(usize, 3)];
        const slots = ([_]usize{ 3, n_slots, n_slots })[rnd.uintLessThan(usize, 3)];
        for (0..([_]usize{ 10, 60, 300, 300 })[rnd.uintLessThan(usize, 4)]) |_| {
            const si = rnd.uintLessThan(usize, 2);
            // The window's buffers are the even slots, the video's the odd ones.
            const slot = rnd.uintLessThan(usize, slots) * 2 + si;
            const b = &wl.buffers[slot];
            switch (rnd.weightedIndex(u32, &weight)) {
                0 => if (b.used) r.attach(si, slot) else r.create(si, slot, rnd),
                1 => if (b.serial != wl.surfaces[si].held_serial) {
                    b.* = .{};
                },
                2 => {
                    r.scene.cover = rnd.enumValue(@TypeOf(r.scene.cover));
                    r.scene.shade = if (r.scene.cover == .none) 0 else rnd.int(u8);
                },
                3 => r.scene.x = rnd.uintLessThan(u8, W - 16),
                4 => { // the video goes
                    wl.surfaces[1] = .{ .commit_count = wl.surfaces[1].commit_count };
                    r.scene.video = 0;
                },
                5 => {
                    k.refuse_test = if (rnd.boolean()) mood else 0;
                    k.refuse_real = if (rnd.boolean()) mood else 0;
                },
                else => r.out.frames += rnd.uintLessThan(u64, 700),
            }
            if (rnd.uintLessThan(u8, 4) == 0) continue;
            if (rnd.uintLessThan(u8, 4) != 0) r.flip();
            const idle = r.out.state.pending == null;
            var rep = try r.render();
            // A refusal may cost one frame, never more.
            if (idle and !rep.committed) rep = try r.render();
            try std.testing.expectEqual(idle, rep.committed);
            if (!rep.committed) continue;
            const q = k.queued.?;
            const over = k.token(q.overlay) != 0;
            reach.getPtr(if (k.token(q.primary) != 0) (if (over) .direct_overlay else .direct) else if (!over) .drawn else if (rep.direct) .plane_only else .video).* += 1;
            var live: usize = 0;
            for (k.fbs) |f| live += @intFromBool(f.token != 0);
            if (live == r.out.planes.fbs.len) reach.getPtr(.full_table).* += 1;
        }

        // Clients gone and segel's own frames on screen: nothing is left behind.
        r.scene = .{};
        for (&wl.buffers) |*b| b.* = .{};
        for (wl.surfaces[0..2]) |*s| s.* = .{};
        for (0..3) |_| {
            r.flip();
            _ = try r.render();
        }
        for (k.fbs) |f| try std.testing.expectEqual(0, f.token);
        reach.getPtr(.refused_test).* += k.refused_tests;
        reach.getPtr(.refused_commit).* += k.refused_commits;
        reach.getPtr(.retried).* += k.retried;
    }
    var it = reach.iterator();
    while (it.next()) |e| if (e.value.* < 10 * scale) {
        std.debug.print("reach {s}: {d}\n", .{ @tagName(e.key), e.value.* });
        return error.NotReached;
    };
}
