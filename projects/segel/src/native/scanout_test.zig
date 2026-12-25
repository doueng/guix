//! A frame shown by the display's planes looks like the same frame drawn.
const std = @import("std");
const sys = @import("sys");
const dl = @import("draw_list.zig");
const egl = @import("egl_gles.zig");
const drm = @import("drm_dcp.zig");
const plane = @import("../render/plane.zig");
const sp = @import("scanout_plan.zig");

const W = 48;
const H = 40;
const BUF = 64;
const N = 5;
/// The surface whose picture is the one the drawn frame was left with.
const OLD: u16 = N;

const Surf = struct {
    buf: ?sp.ClientBuffer = null,
    solid: ?u32 = null,
    px: [BUF * BUF]u32 = undefined,
};

const World = struct {
    surfs: [N]Surf = @splat(.{}),
    /// Stands in for the video in the drawn frame, whose picture is stale.
    old_of: u16 = 0,
    old: [BUF * BUF]u32 = undefined,

    fn lookup(ctx: *const anyopaque, i: u16) ?sp.ClientBuffer {
        const w: *const World = @ptrCast(@alignCast(ctx));
        return w.surfs[i].buf;
    }

    fn hasAlpha(w: *const World, i: u16) bool {
        const b = w.surfs[i].buf orelse return true;
        return b.format == egl.DRM_FORMAT_ARGB8888;
    }

    fn image(ctx: ?*anyopaque, src: dl.TexSource) ?dl.SoftImage {
        const w: *const World = @ptrCast(@alignCast(ctx.?));
        const i = switch (src) {
            .surface => |i| i,
            else => return null,
        };
        const from = if (i == OLD) w.old_of else i;
        const b = w.surfs[from].buf;
        return .{
            .pixels = if (i == OLD) &w.old else &w.surfs[i].px,
            .width = if (b) |x| x.width else BUF,
            .height = if (b) |x| x.height else BUF,
            .stride_px = BUF,
            .has_alpha = w.hasAlpha(from),
        };
    }
};

fn premultiplied(rnd: std.Random) u32 {
    const a = switch (rnd.uintLessThan(u8, 4)) {
        0 => 0,
        1 => 255,
        else => rnd.int(u8),
    };
    var p: u32 = @as(u32, a) << 24;
    for ([_]u5{ 0, 8, 16 }) |s| p |= @as(u32, rnd.uintAtMost(u8, a)) << s;
    return p;
}

fn over(dst: *u32, s: u32, alpha: bool) void {
    const a: u32 = if (alpha) s >> 24 else 255;
    var p: u32 = 0xff << 24;
    for ([_]u5{ 0, 8, 16 }) |sh| {
        const v = ((s >> sh) & 0xff) + (((dst.* >> sh) & 0xff) * (255 - a) + 127) / 255;
        p |= @as(u32, @min(v, 255)) << sh;
    }
    dst.* = p;
}

/// What the display's scaler makes of one plane, nearest sampled.
fn showPlane(w: *const World, list: *const dl.DrawList, u: sp.Use, fb: *[W * H]u32) !void {
    const i = list.cmds[u.cmd].texture.src.surface;
    const bw: f64 = @floatFromInt(u.buf.width);
    const bh: f64 = @floatFromInt(u.buf.height);
    // The kernel refuses a source outside the buffer or a place off the output.
    try std.testing.expect(u.src.x >= 0 and u.src.y >= 0 and u.src.w > 0 and u.src.h > 0);
    try std.testing.expect(u.src.x + u.src.w <= bw + 1e-6 and u.src.y + u.src.h <= bh + 1e-6);
    try std.testing.expect(u.dst.x >= 0 and u.dst.y >= 0 and u.dst.w > 0 and u.dst.h > 0);
    try std.testing.expect(u.dst.x + u.dst.w <= W and u.dst.y + u.dst.h <= H);
    const alpha = w.hasAlpha(i);
    for (0..@intCast(u.dst.h)) |dy| for (0..@intCast(u.dst.w)) |dx| {
        const sx = u.src.x + (@as(f64, @floatFromInt(dx)) + 0.5) * u.src.w / @as(f64, @floatFromInt(u.dst.w));
        const sy = u.src.y + (@as(f64, @floatFromInt(dy)) + 0.5) * u.src.h / @as(f64, @floatFromInt(u.dst.h));
        const tx: usize = @min(@as(usize, @intFromFloat(sx)), u.buf.width - 1);
        const ty: usize = @min(@as(usize, @intFromFloat(sy)), u.buf.height - 1);
        const x = @as(usize, @intCast(u.dst.x)) + dx;
        const y = @as(usize, @intCast(u.dst.y)) + dy;
        over(&fb[y * W + x], w.surfs[i].px[ty * BUF + tx], alpha);
    };
}

fn draw(w: *World, list: *const dl.DrawList, fb: *[W * H]u32) void {
    _ = dl.rasterize(list, &.{ .pixels = fb, .width = W, .height = H, .stride_px = W }, .{ .ctx = w, .lookup = World.image }, null);
}

fn near(a: u32, b: u32) bool {
    for ([_]u5{ 0, 8, 16 }) |s| {
        const x: i32 = @intCast((a >> s) & 0xff);
        const y: i32 = @intCast((b >> s) & 0xff);
        if (@abs(x - y) > 2) return false;
    }
    return true;
}

/// Pixel (x, y) is on an edge of `r` that falls inside a pixel, which a
/// video's plane takes whole.
fn onSplitEdge(r: dl.Rect, x: usize, y: usize) bool {
    const px: dl.Rect = .{ .x = @floatFromInt(x), .y = @floatFromInt(y), .w = 1, .h = 1 };
    return !px.intersect(r).isEmpty() and !whole(r, x, y);
}

fn whole(r: dl.Rect, x: usize, y: usize) bool {
    const fx: f32 = @floatFromInt(x);
    const fy: f32 = @floatFromInt(y);
    return fx >= r.x and fy >= r.y and fx + 1 <= r.x + r.w and fy + 1 <= r.y + r.h;
}

const Gen = struct {
    rnd: std.Random,
    /// This case's odds of each trait, so some cases are plain and some mixed.
    alpha: u8,
    video: u8,
    odd: u8,
    drawn: u8,
    frac: u8,

    fn odds(g: Gen, pct: u8) bool {
        return g.rnd.uintLessThan(u8, 100) < pct;
    }

    fn surf(g: Gen, s: *Surf) void {
        const rnd = g.rnd;
        s.* = .{};
        const format = if (g.odds(g.video)) (if (rnd.boolean()) egl.DRM_FORMAT_NV12 else egl.DRM_FORMAT_P010) else if (g.odds(g.alpha)) egl.DRM_FORMAT_ARGB8888 else egl.DRM_FORMAT_XRGB8888;
        if (!g.odds(g.odd)) s.buf = .{
            .serial = rnd.intRangeAtMost(u64, 1, 9),
            .slot = 0,
            .width = if (rnd.boolean()) W else rnd.intRangeAtMost(u32, 1, BUF),
            .height = if (rnd.boolean()) H else rnd.intRangeAtMost(u32, 1, BUF),
            .format = format,
            .modifier = if (g.odds(g.odd)) (if (rnd.boolean()) 7 else egl.DRM_FORMAT_MOD_INVALID) else 0,
        };
        if (rnd.boolean()) s.solid = premultiplied(rnd);
        for (&s.px) |*p| p.* = s.solid orelse premultiplied(rnd);
    }

    fn rect(g: Gen) dl.Rect {
        const rnd = g.rnd;
        const f: f32 = if (g.odds(g.frac)) @as(f32, @floatFromInt(rnd.uintLessThan(u8, 16))) / 16 else 0;
        return .{
            .x = @as(f32, @floatFromInt(rnd.intRangeAtMost(i32, -12, W - 1))) + f,
            .y = @as(f32, @floatFromInt(rnd.intRangeAtMost(i32, -12, H - 1))) + f,
            .w = @as(f32, @floatFromInt(rnd.intRangeAtMost(i32, 1, W))) + f,
            .h = @as(f32, @floatFromInt(rnd.intRangeAtMost(i32, 1, H))),
        };
    }

    fn cmd(g: Gen, w: *const World, first: bool) dl.Cmd {
        const rnd = g.rnd;
        const out: dl.Rect = .{ .x = 0, .y = 0, .w = W, .h = H };
        const cut = if (g.odds(g.odd)) g.rect() else out;
        if (g.odds(g.drawn)) {
            if (rnd.boolean()) return .{ .glass = .{ .rect = g.rect(), .clip = out, .prm = .{} } };
            const a: f32 = if (rnd.uintLessThan(u8, 3) == 0) 0 else 1;
            return .{ .rect = .{ .rect = g.rect(), .fill = .{ .r = a, .g = 0, .b = a, .a = a }, .clip = cut } };
        }
        const i = rnd.uintLessThan(u16, N);
        const s = &w.surfs[i];
        const bw: f32 = @floatFromInt(if (s.buf) |b| b.width else BUF);
        const bh: f32 = @floatFromInt(if (s.buf) |b| b.height else BUF);
        var c: dl.TexCmd = .{ .src = .{ .surface = i }, .rect = undefined, .clip = cut, .has_alpha = w.hasAlpha(i) };
        // Noise is only told apart texel by texel, so it is shown 1:1.
        if (s.solid == null) {
            c.rect = .{ .x = 0, .y = 0, .w = bw, .h = bh };
            if (!first) {
                c.rect.x = @floatFromInt(rnd.intRangeAtMost(i32, -8, W - 1));
                c.rect.y = @floatFromInt(rnd.intRangeAtMost(i32, -8, H - 1));
            }
        } else {
            c.rect = if (first or g.odds(20)) out else g.rect();
            if (g.odds(g.odd)) c.uv = .{ 0.25, 0.125, 0.75, 1 };
        }
        if (g.odds(g.odd / 2)) c.opacity = if (rnd.boolean()) 0 else 0.5;
        if (g.odds(g.odd / 2)) c.radius = 6;
        if (g.odds(g.odd / 2)) c.has_alpha = false;
        return .{ .texture = c };
    }
};

test "pbt: planes show what drawing the frame would have shown" {
    // Promise: whatever the planner puts on planes, the screen looks as if
    // segel had drawn every command, and a video on the overlay hides every
    // trace of the older picture in the drawn frame. The rasterizer, which
    // knows nothing of planes, is the oracle.
    var seed: u64 = 0x923;
    if (sys.getenv("SEGEL_TEST_SEED")) |v| seed = std.fmt.parseInt(u64, v, 0) catch seed;
    var scale: usize = 1;
    if (sys.getenv("SEGEL_TEST_SCALE")) |v| scale = std.fmt.parseInt(usize, v, 10) catch scale;

    const w = try std.testing.allocator.create(World);
    defer std.testing.allocator.destroy(w);
    const formats = drm.PlaneFormats.linear(&.{ egl.DRM_FORMAT_XRGB8888, egl.DRM_FORMAT_ARGB8888, egl.DRM_FORMAT_NV12 });
    var reach = std.EnumArray(enum { composed, direct, direct_overlay, direct_alpha, direct_scaled, video, video_frac, video_covered, video_beside }, usize).initFill(0);

    for (0..3000 * scale) |case| {
        errdefer std.debug.print("PBT FAIL [scanout planes]: SEGEL_TEST_SEED=0x{x} case={d}\n", .{ seed, case });
        var prng = std.Random.DefaultPrng.init(seed +% case *% 0x9e3779b97f4a7c15);
        const rnd = prng.random();
        const pick = struct {
            fn of(r: std.Random, opts: []const u8) u8 {
                return opts[r.uintLessThan(usize, opts.len)];
            }
        }.of;
        const g: Gen = .{ .rnd = rnd, .alpha = pick(rnd, &.{ 0, 50 }), .video = pick(rnd, &.{ 0, 30, 70 }), .odd = pick(rnd, &.{ 0, 0, 20 }), .drawn = pick(rnd, &.{ 0, 0, 40 }), .frac = pick(rnd, &.{ 0, 60 }) };
        w.* = .{};
        for (&w.surfs) |*s| g.surf(s);

        var cmds: [6]dl.Cmd = undefined;
        var list = dl.DrawList.init(&cmds, W, H, .{ .r = 0.2, .g = 0.4, .b = 0.6, .a = 1 });
        for (0..rnd.intRangeAtMost(usize, 1, 5)) |i| {
            list.cmds[list.len] = g.cmd(w, i == 0);
            list.len += 1;
        }

        errdefer for (list.cmds[0..list.len]) |*c| switch (c.*) {
            .texture => |t| std.debug.print("  surface {d} {any} {any} uv={any} clip={any} opacity={d} radius={d}\n", .{ t.src.surface, w.surfs[t.src.surface].buf, t.rect, t.uv, t.clip, t.opacity, t.radius }),
            inline else => |d| std.debug.print("  {any}\n", .{d}),
        };
        const p = sp.planFrame(&list, .{ .ctx = w, .func = World.lookup }, &formats, if (rnd.uintLessThan(u8, 8) == 0) null else &formats);
        var want: [W * H]u32 = undefined;
        draw(w, &list, &want);

        if (p.primary) |u| {
            // Magenta where no plane shows anything.
            var got: [W * H]u32 = @splat(0xffff00ff);
            try showPlane(w, &list, u, &got);
            if (p.overlay) |o| try showPlane(w, &list, o, &got);
            for (0..H) |y| for (0..W) |x| {
                try std.testing.expect(near(want[y * W + x], got[y * W + x]));
            };
            reach.getPtr(if (p.overlay == null) .direct else .direct_overlay).* += 1;
            if (p.overlay) |o| if (o.buf.format == egl.DRM_FORMAT_ARGB8888) {
                reach.getPtr(.direct_alpha).* += 1;
            };
            if (u.buf.width != W) reach.getPtr(.direct_scaled).* += 1;
        } else if (p.overlay) |u| {
            const c = &list.cmds[u.cmd].texture;
            const i = c.src.surface;
            w.old_of = i;
            c.src = .{ .surface = OLD };
            var got: [2][W * H]u32 = undefined;
            for (&got, [_]u32{ 0xff00ff00, 0xffff0000 }) |*fb, old| {
                @memset(&w.old, old);
                draw(w, &list, fb);
            }
            c.src = .{ .surface = i };
            for (&got) |*fb| try showPlane(w, &list, u, fb);
            try std.testing.expectEqualSlices(u32, &got[0], &got[1]);
            const shown = c.rect.intersect(c.clip);
            for (0..H) |y| for (0..W) |x| {
                try std.testing.expect(onSplitEdge(shown, x, y) or near(want[y * W + x], got[0][y * W + x]));
            };
            reach.getPtr(.video).* += 1;
            if (@floor(c.rect.x) != c.rect.x) reach.getPtr(.video_frac).* += 1;
            if (list.len > u.cmd + 1) reach.getPtr(.video_beside).* += 1;
        } else {
            reach.getPtr(.composed).* += 1;
            for (list.cmds[0..list.len]) |*c| if (c.* == .texture) if (w.surfs[c.texture.src.surface].buf) |b| if (plane.isVideoFormat(b.format)) {
                reach.getPtr(.video_covered).* += 1;
                break;
            };
        }
    }
    var it = reach.iterator();
    while (it.next()) |e| if (e.value.* < 10 * scale) {
        std.debug.print("reach {s}: {d}\n", .{ @tagName(e.key), e.value.* });
        return error.NotReached;
    };
}

test "pbt: a plane takes exactly the format and modifier pairs its IN_FORMATS blob lists" {
    var seed: u64 = 0x923;
    if (sys.getenv("SEGEL_TEST_SEED")) |v| seed = std.fmt.parseInt(u64, v, 0) catch seed;
    const Mod = extern struct { formats: u64 align(4), offset: u32, pad: u32 = 0, modifier: u64 align(4) };
    var reach_split: usize = 0;
    var reach_refused: usize = 0;
    var reach_taken: usize = 0;
    for (0..500) |case| {
        errdefer std.debug.print("PBT FAIL [plane formats]: SEGEL_TEST_SEED=0x{x} case={d}\n", .{ seed, case });
        var prng = std.Random.DefaultPrng.init(seed +% case *% 0x9e3779b97f4a7c15);
        const rnd = prng.random();
        const nf = ([_]usize{ 1, 3, 33, 64, 100 })[rnd.uintLessThan(usize, 5)];
        const nm = rnd.intRangeAtMost(usize, 1, 16);
        var formats: [100]u32 = undefined;
        for (formats[0..nf], 0..) |*f, i| f.* = (rnd.int(u32) & 0xffffff00) | @as(u32, @intCast(i));
        var taken: [16]u128 = undefined;
        var mods: [32]Mod = undefined;
        var modifier: [16]u64 = undefined;
        var n: usize = 0;
        for (0..nm) |i| {
            modifier[i] = if (i == 0) 0 else (rnd.int(u64) << 8) | i;
            taken[i] = rnd.int(u128) & rnd.int(u128) & ((@as(u128, 1) << @intCast(nf)) - 1);
            var at: u32 = 0;
            while (at < nf) : (at += 64) {
                mods[n] = .{ .formats = @truncate(taken[i] >> @intCast(at)), .offset = at, .modifier = modifier[i] };
                n += 1;
            }
        }
        rnd.shuffle(Mod, mods[0..n]);

        var blob: [24 + 400 + 64 + 32 * @sizeOf(Mod)]u8 = undefined;
        rnd.bytes(&blob);
        const f_at = 24 + 4 * rnd.uintLessThan(usize, 8);
        const m_at = f_at + nf * 4 + 4 * rnd.uintLessThan(usize, 8);
        const end = m_at + n * @sizeOf(Mod);
        const hdr = [_]u32{ 1, 0, @intCast(nf), @intCast(f_at), @intCast(n), @intCast(m_at) };
        @memcpy(blob[0..24], std.mem.asBytes(&hdr));
        @memcpy(blob[f_at..][0 .. nf * 4], std.mem.sliceAsBytes(formats[0..nf]));
        @memcpy(blob[m_at..end], std.mem.sliceAsBytes(mods[0..n]));

        const p = drm.PlaneFormats.parse(blob[0..end]) orelse return error.TestUnexpectedResult;
        try std.testing.expectEqual(null, drm.PlaneFormats.parse(blob[0..rnd.uintLessThan(usize, end)]));
        for (formats[0..nf], 0..) |f, fi| {
            var pairs: [16]drm.PlaneFormats.Entry = undefined;
            const got = pairs[0..p.append(f, &pairs, 0)];
            for (modifier[0..nm], taken[0..nm]) |m, t| {
                // Past the 64th, a format is left out: drawing it is always right.
                const want = fi < 64 and t >> @intCast(fi) & 1 != 0;
                try std.testing.expectEqual(want, p.supports(f, m));
                const listed = for (got) |e| {
                    if (e.format == f and e.modifier == m) break true;
                } else false;
                try std.testing.expectEqual(want, listed);
                if (want) reach_taken += 1 else reach_refused += 1;
            }
            try std.testing.expect(!p.supports(f, 0xff));
        }
        if (nf > 64) reach_split += 1;
    }
    try std.testing.expect(reach_split > 10 and reach_taken > 1000 and reach_refused > 1000);
}
