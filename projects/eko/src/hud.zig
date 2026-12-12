//! The recording indicator: a pill at the bottom centre of the screen
//! with live microphone bars while eko listens, and three dots while it
//! transcribes. It is a layer-shell surface on an shm buffer the CPU
//! draws (a few hundred pixels across): no GPU device, no swapchain, and
//! it exists only during a session, so an idle eko draws and holds
//! nothing. Without a Wayland display (tests, a TTY) there is no HUD.
const std = @import("std");
const linux = std.os.linux;
const assert = std.debug.assert;
const wl = @import("wayland.zig");
const proc = @import("proc.zig");
const tokens = @import("tokens.zig");

/// Logical size and place: the pill sits :overlay (12 px) above the
/// bottom edge, where segel's OSD also sits (T447).
pub const width = 76;
pub const height = 26;
pub const margin = 12;
pub const n_bars = 9;
/// The largest scale buffers are laid out for.
const max_scale = 3;
const max_pixels = width * max_scale * height * max_scale;
const pool_bytes = 2 * max_pixels * 4;
/// Redraws while listening, at most.
const frame_ns = 33 * std.time.ns_per_ms;

pub const State = enum { listening, transcribing };

const Buffer = struct {
    id: u32 = 0,
    busy: bool = false,
    w: u32 = 0,
    h: u32 = 0,
};

conn: wl.Conn = .{},
globals: wl.Globals = .{},
/// Object ids, 0 until created.
ids: struct {
    registry: u32 = 0,
    sync: u32 = 0,
    compositor: u32 = 0,
    shm: u32 = 0,
    layer_shell: u32 = 0,
    viewporter: u32 = 0,
    fractional_manager: u32 = 0,
    surface: u32 = 0,
    layer_surface: u32 = 0,
    viewport: u32 = 0,
    fractional: u32 = 0,
    pool: u32 = 0,
} = .{},
colors: tokens.Colors = .{},
pixels: []align(4) u8 = &.{},
pool_fd: proc.fd_t = -1,
buffers: [2]Buffer = .{ .{}, .{} },
/// Preferred scale ×120 (wp_fractional_scale_v1); 240 until told.
scale120: u32 = 240,
fractional: bool = false,
configured: bool = false,
frame_pending: bool = false,
/// The pending frame callback's id.
frame: u32 = 0,
shown: bool = false,
last_draw: u64 = 0,
levels: [n_bars]f32 = @splat(0),
/// The bar being filled: sum of squares and samples so far.
acc_sq: f32 = 0,
acc_n: usize = 0,

const Hud = @This();

/// Connects and maps the surface. Any failure leaves no HUD (a log line,
/// the dictation goes on).
pub fn show(h: *Hud) !void {
    h.colors = tokens.load();
    try h.conn.connect();
    errdefer h.conn.close();
    const c = &h.conn;
    const ids = &h.ids;
    ids.registry = c.newId();
    c.req(wl.display, 1, .{ids.registry}); // get_registry
    try h.roundtrip();
    if (h.globals.compositor == 0 or h.globals.shm == 0 or h.globals.layer_shell == 0) return error.MissingGlobal;
    ids.compositor = c.bind(ids.registry, h.globals.compositor, "wl_compositor", 4);
    ids.shm = c.bind(ids.registry, h.globals.shm, "wl_shm", 1);
    ids.layer_shell = c.bind(ids.registry, h.globals.layer_shell, "zwlr_layer_shell_v1", 1);
    h.fractional = h.globals.viewporter != 0 and h.globals.fractional_manager != 0;
    if (h.fractional) {
        ids.viewporter = c.bind(ids.registry, h.globals.viewporter, "wp_viewporter", 1);
        ids.fractional_manager = c.bind(ids.registry, h.globals.fractional_manager, "wp_fractional_scale_manager_v1", 1);
    }
    ids.surface = c.newId();
    c.req(ids.compositor, 0, .{ids.surface}); // create_surface
    const region = c.newId();
    c.req(ids.compositor, 1, .{region}); // create_region: empty, so clicks pass through
    c.req(ids.surface, 5, .{region}); // set_input_region
    c.req(region, 0, .{}); // destroy
    if (h.fractional) {
        ids.viewport = c.newId();
        c.req(ids.viewporter, 1, .{ ids.viewport, ids.surface }); // get_viewport
        ids.fractional = c.newId();
        c.req(ids.fractional_manager, 1, .{ ids.fractional, ids.surface }); // get_fractional_scale
        c.req(ids.viewport, 2, .{ @as(i32, width), @as(i32, height) }); // set_destination
    }
    ids.layer_surface = c.getLayerSurface(ids.layer_shell, ids.surface, 3, "eko"); // overlay
    c.req(ids.layer_surface, 0, .{ @as(u32, width), @as(u32, height) }); // set_size
    c.req(ids.layer_surface, 1, .{@as(u32, 2)}); // set_anchor: bottom
    c.req(ids.layer_surface, 3, .{ @as(i32, 0), @as(i32, 0), @as(i32, margin), @as(i32, 0) }); // set_margin
    c.req(ids.layer_surface, 4, .{@as(u32, 0)}); // keyboard: none
    c.req(ids.surface, 6, .{}); // commit, no buffer: asks for a configure
    try h.roundtrip();
    if (!h.configured) return error.Protocol;

    const memfd: proc.fd_t = @intCast(try proc.ok(linux.memfd_create("eko-hud", linux.MFD.CLOEXEC)));
    h.pool_fd = memfd;
    _ = try proc.ok(linux.ftruncate(memfd, pool_bytes));
    const addr = try proc.ok(linux.mmap(null, pool_bytes, .{ .READ = true, .WRITE = true }, .{ .TYPE = .SHARED }, memfd, 0));
    h.pixels = @as([*]align(4) u8, @ptrFromInt(addr))[0..pool_bytes];
    ids.pool = try c.createPool(ids.shm, memfd, pool_bytes);
    h.shown = true;
    h.draw(.listening);
}

pub fn fd(h: *const Hud) proc.fd_t {
    return if (h.shown) h.conn.fd else -1;
}

/// wl_display.sync, then handles events until its callback is done.
fn roundtrip(h: *Hud) !void {
    const c = &h.conn;
    h.ids.sync = c.newId();
    c.req(wl.display, 0, .{h.ids.sync});
    try c.flush();
    while (true) {
        const e = (try c.next(true)).?;
        if (e.object == h.ids.sync and e.opcode == 0) return;
        try h.handle(e);
    }
}

/// Handles what the compositor sent, without blocking.
pub fn dispatch(h: *Hud) void {
    if (!h.shown) return;
    while (true) {
        const e = (h.conn.next(false) catch return h.lost()) orelse return;
        h.handle(e) catch return h.lost();
    }
}

fn lost(h: *Hud) void {
    h.shown = false;
    h.conn.close();
}

fn handle(h: *Hud, e: wl.Event) !void {
    const c = &h.conn;
    const ids = &h.ids;
    if (e.object == wl.display) {
        if (e.opcode == 0) {
            std.log.err("wayland error on object {d}: code {d}: {s}", .{ e.uint(0), e.uint(1), e.string(2) });
            return error.Protocol;
        }
    } else if (e.object == ids.registry) {
        if (e.opcode != 0) return;
        const name = e.uint(0);
        const iface = e.string(1);
        inline for (.{ "wl_compositor", "wl_shm", "zwlr_layer_shell_v1", "wp_viewporter", "wp_fractional_scale_manager_v1" }, .{ "compositor", "shm", "layer_shell", "viewporter", "fractional_manager" }) |want, field| {
            if (std.mem.eql(u8, iface, want)) @field(h.globals, field) = name;
        }
    } else if (e.object == ids.layer_surface and ids.layer_surface != 0) {
        switch (e.opcode) {
            0 => {
                c.req(ids.layer_surface, 6, .{e.uint(0)}); // ack_configure
                h.configured = true;
            },
            1 => h.lost(), // closed
            else => {},
        }
    } else if (e.object == ids.fractional and ids.fractional != 0) {
        if (e.opcode != 0) return;
        const s = std.math.clamp(e.uint(0), 120, max_scale * 120);
        if (s != h.scale120) {
            h.scale120 = s;
            h.last_draw = 0;
        }
    } else if (e.object == h.frame) {
        h.frame_pending = false; // done: the compositor showed the last draw
    } else {
        for (&h.buffers) |*b| if (e.object == b.id and b.id != 0 and e.opcode == 0) {
            b.busy = false; // release
        };
    }
}

/// Samples per bar: 60 ms, so the nine bars show the last half second.
const bar_samples = 960;

/// Adds the latest audio; each 60 ms becomes a bar (its RMS level), and
/// the bars scroll left.
pub fn level(h: *Hud, samples: []const i16) void {
    for (samples) |s| {
        const x: f32 = @floatFromInt(s);
        h.acc_sq += x * x;
    }
    h.acc_n += samples.len;
    if (h.acc_n < bar_samples) return;
    const rms = @sqrt(h.acc_sq / @as(f32, @floatFromInt(h.acc_n))) / 32768.0;
    h.acc_sq = 0;
    h.acc_n = 0;
    const db = 20.0 * std.math.log10(@max(rms, 1e-6));
    // -60 dBFS (a quiet room) to 0: the M1's mic puts speech near -30.
    const v = std.math.clamp((db + 60.0) / 60.0, 0, 1);
    std.mem.copyForwards(f32, h.levels[0 .. n_bars - 1], h.levels[1..]);
    h.levels[n_bars - 1] = v;
}

/// Redraws while listening, at most every frame_ns and once the last
/// frame was shown.
pub fn tick(h: *Hud) void {
    if (!h.shown or h.frame_pending) return;
    if (proc.now() -% h.last_draw < frame_ns) return;
    h.draw(.listening);
}

pub fn draw(h: *Hud, state: State) void {
    if (!h.shown) return;
    const c = &h.conn;
    const scale: f32 = if (h.fractional) @as(f32, @floatFromInt(h.scale120)) / 120.0 else 2.0;
    const w: u32 = @intFromFloat(@round(width * scale));
    const ht: u32 = @intFromFloat(@round(height * scale));
    const slot: usize = if (!h.buffers[0].busy) 0 else if (!h.buffers[1].busy) 1 else return;
    const b = &h.buffers[slot];
    if (b.w != w or b.h != ht) {
        if (b.id != 0) c.req(b.id, 0, .{}); // wl_buffer.destroy
        b.* = .{ .id = c.newId(), .w = w, .h = ht };
        // wl_shm_pool.create_buffer(id, offset, w, h, stride, argb8888)
        c.req(h.ids.pool, 0, .{ b.id, @as(i32, @intCast(slot * max_pixels * 4)), @as(i32, @intCast(w)), @as(i32, @intCast(ht)), @as(i32, @intCast(w * 4)), @as(u32, 0) });
    }
    const px: []u32 = @as([*]u32, @ptrCast(h.pixels.ptr))[slot * max_pixels ..][0 .. w * ht];
    render(px, w, ht, scale, h.colors, state, &h.levels);
    const s = h.ids.surface;
    c.req(s, 1, .{ b.id, @as(i32, 0), @as(i32, 0) }); // attach
    if (!h.fractional) c.req(s, 8, .{@as(i32, 2)}); // set_buffer_scale
    c.req(s, 9, .{ @as(i32, 0), @as(i32, 0), @as(i32, @intCast(w)), @as(i32, @intCast(ht)) }); // damage_buffer
    h.frame = c.newId();
    c.req(s, 3, .{h.frame}); // frame
    c.req(s, 6, .{}); // commit
    b.busy = true;
    h.frame_pending = true;
    h.last_draw = proc.now();
    c.flush() catch h.lost();
}

pub fn hide(h: *Hud) void {
    if (!h.shown) return;
    h.lost();
}

// ---------------------------------------------------------------- drawing

fn premul(rgb: u32, a: f32) u32 {
    const A: u32 = @intFromFloat(@round(std.math.clamp(a, 0, 1) * 255));
    const r = ((rgb >> 16) & 0xff) * A / 255;
    const g = ((rgb >> 8) & 0xff) * A / 255;
    const bl = (rgb & 0xff) * A / 255;
    return (A << 24) | (r << 16) | (g << 8) | bl;
}

/// src over dst, both premultiplied ARGB.
fn over(dst: u32, src: u32) u32 {
    const sa = src >> 24;
    var out: u32 = 0;
    inline for (.{ 0, 8, 16, 24 }) |shift| {
        const sh: u5 = shift;
        const s = (src >> sh) & 0xff;
        const d = (dst >> sh) & 0xff;
        const v: u32 = @min(255, s + d * (255 - sa) / 255);
        out |= v << sh;
    }
    return out;
}

/// Signed distance from p to a rounded box centred at (cx, cy) with half
/// extents (hx, hy) and corner radius r. Negative inside.
fn sdRoundBox(px: f32, py: f32, cx: f32, cy: f32, hx: f32, hy: f32, r: f32) f32 {
    const qx = @abs(px - cx) - (hx - r);
    const qy = @abs(py - cy) - (hy - r);
    const ox = @max(qx, 0);
    const oy = @max(qy, 0);
    return @sqrt(ox * ox + oy * oy) + @min(@max(qx, qy), 0) - r;
}

fn coverage(d: f32) f32 {
    return std.math.clamp(0.5 - d, 0, 1);
}

/// Draws the HUD into px (w × h pixels at `scale` pixels per logical px).
pub fn render(px: []u32, w: u32, h: u32, scale: f32, colors: tokens.Colors, state: State, levels: *const [n_bars]f32) void {
    assert(px.len == w * h);
    const fw: f32 = @floatFromInt(w);
    const fh: f32 = @floatFromInt(h);
    const cx = fw / 2;
    const cy = fh / 2;
    const r = fh / 2; // a pill: fully round ends
    const line = @max(1.0, scale); // the 1 px card border
    const bar_w = 3.0 * scale;
    const gap = 3.0 * scale;
    const span = @as(f32, n_bars) * bar_w + @as(f32, n_bars - 1) * gap;
    const x0 = cx - span / 2;
    for (0..h) |y| {
        const py = @as(f32, @floatFromInt(y)) + 0.5;
        for (0..w) |x| {
            const pxf = @as(f32, @floatFromInt(x)) + 0.5;
            const d = sdRoundBox(pxf, py, cx, cy, cx, cy, r);
            const inside = coverage(d);
            var c: u32 = 0;
            if (inside > 0) {
                c = premul(colors.bg, colors.card_alpha * inside);
                const ring = coverage(@abs(d + line / 2) - line / 2) * inside;
                if (ring > 0) c = over(c, premul(colors.outline, ring));
                switch (state) {
                    .listening => {
                        const i_f = (pxf - x0) / (bar_w + gap);
                        if (i_f >= 0 and i_f < n_bars) {
                            const i: usize = @intFromFloat(i_f);
                            const bx = x0 + @as(f32, @floatFromInt(i)) * (bar_w + gap) + bar_w / 2;
                            const bh = (4.0 + levels[i] * 12.0) * scale / 2;
                            const bd = sdRoundBox(pxf, py, bx, cy, bar_w / 2, bh, bar_w / 2);
                            const a = coverage(bd);
                            if (a > 0) c = over(c, premul(colors.accent, a));
                        }
                    },
                    .transcribing => {
                        inline for (.{ -1.0, 0.0, 1.0 }) |k| {
                            const dd = sdRoundBox(pxf, py, cx + k * 9.0 * scale, cy, 2.5 * scale, 2.5 * scale, 2.5 * scale);
                            const a = coverage(dd);
                            if (a > 0) c = over(c, premul(colors.current, a));
                        }
                    },
                }
            }
            px[y * w + x] = c;
        }
    }
}

test "the pill: clear corners, card glass inside, accent bars, dots when transcribing" {
    const s = 2.0;
    const w = width * 2;
    const h = height * 2;
    var px: [w * h]u32 = undefined;
    var levels: [n_bars]f32 = @splat(1);
    const colors: tokens.Colors = .{};
    render(&px, w, h, s, colors, .listening, &levels);
    try std.testing.expectEqual(@as(u32, 0), px[0]); // corner: outside the pill
    try std.testing.expectEqual(premul(colors.accent, 1), px[(h / 2) * w + w / 2 - 1]); // the middle bar
    const glass = px[(h / 2) * w + 6 * 2 + 1]; // left end, inside the border
    try std.testing.expectEqual(@as(u32, @intFromFloat(@round(0.85 * 255))), glass >> 24);
    render(&px, w, h, s, colors, .transcribing, &levels);
    try std.testing.expectEqual(premul(colors.current, 1), px[(h / 2) * w + w / 2]); // the middle dot
}
