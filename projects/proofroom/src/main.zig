//! Proofroom native entry point:
//! - Default: 3-column Proofroom Studio on segel sgtg2 (`app_id = "proofroom"`)
//! - `--lens`: Floating single-line `Cmd+I` quick-capture bar (`app_id = "proofroom-lens"`)
//! - `--demo`: Offline demo deck for headless/UI inspection
const std = @import("std");
const linux = std.os.linux;
const sys = @import("sys");
const keymap = @import("keymap.zig");
const wayland_mod = @import("wayland.zig");
const app_mod = @import("app.zig");
const render = @import("render.zig");

fn spawnStudio() void {
    const pid = sys.fork() catch return;
    if (pid == 0) {
        var pbuf: [512]u8 = undefined;
        const home = sys.getenv("HOME") orelse "/home/engstrand";
        const bin = std.fmt.bufPrint(pbuf[0 .. pbuf.len - 1], "{s}/.local/bin/proofroom", .{home}) catch sys.exit(1);
        pbuf[bin.len] = 0;
        const bin_z: [*:0]const u8 = @ptrCast(&pbuf);
        const argv = [_]?[*:0]const u8{ bin_z, null };
        _ = sys.execveZ(bin_z, @ptrCast(&argv), sys.environZ()) catch {};
        sys.exit(127);
    }
}

pub fn main(init_: std.process.Init.Minimal) !void {
    sys.setEnviron(init_.environ);
    const alloc = std.heap.page_allocator;

    // Prevent zombie children when spawning Studio or ffmpeg thumbnails.
    const sa: linux.Sigaction = .{
        .handler = .{ .handler = linux.SIG.IGN },
        .mask = linux.sigemptyset(),
        .flags = 0,
    };
    _ = linux.sigaction(linux.SIG.CHLD, &sa, null);

    var lens_mode = false;
    var demo_mode = false;
    var args_it = init_.args.iterate();
    _ = args_it.next();
    while (args_it.next()) |arg| {
        if (std.mem.eql(u8, arg, "--lens")) {
            lens_mode = true;
        } else if (std.mem.eql(u8, arg, "--demo")) {
            demo_mode = true;
        }
    }

    var app = try app_mod.App.init(alloc, lens_mode, demo_mode);
    defer app.deinit();

    const cfg: wayland_mod.Config = if (lens_mode) .{
        .app_id = "proofroom-lens",
        .title = "Proofroom Lens",
        .width = 760,
        .height = 136,
    } else .{
        .app_id = "proofroom",
        .title = "Proofroom Studio",
        .width = 1600,
        .height = 1000,
    };

    var wl = try wayland_mod.WaylandClient.init(alloc, cfg);
    defer wl.deinit();

    if (!lens_mode) app.syncVisualTextures(&wl);

    var dirty = true;
    var running = true;
    var last_poll_ns = sys.monotonicNs();
    const refresh_interval_ns: u64 = 5 * std.time.ns_per_s;

    while (running) {
        if (dirty and wl.slab != null) {
            render.drawFrame(&wl.writer, &app, wl.width, wl.height, wl.scale_120);
            wl.signalFrame();
            dirty = false;
        }

        try wl.pollAndRead(16);

        for (wl.events.items) |ev| {
            switch (ev) {
                .close => running = false,
                .resize => dirty = true,
                .key => |ke| {
                    if (keymap.translate(ke.keycode, ke.mods)) |k| {
                        const act = try app.handleKey(k);
                        switch (act) {
                            .none => {},
                            .quit => running = false,
                            .open_studio_and_quit => {
                                spawnStudio();
                                running = false;
                            },
                            .upload_visuals => app.syncVisualTextures(&wl),
                        }
                        dirty = true;
                    }
                },
                .pointer_press => |pe| {
                    if (!lens_mode and pe.button == 272) {
                        const scale: f32 = @max(0.5, @as(f32, @floatFromInt(wl.scale_120)) / 120.0);
                        const px = pe.x * scale;
                        const fw: f32 = @as(f32, @floatFromInt(wl.width)) * scale;
                        const left_w = render.leftColWidth(fw, scale);
                        const center_w = @max(@round(320.0 * scale), (fw - left_w) * 0.56);
                        if (px < left_w) {
                            app.col = .deck;
                        } else if (px < left_w + center_w) {
                            app.col = .evidence;
                        } else {
                            app.col = .chat;
                        }
                        dirty = true;
                    }
                },
                .pointer_scroll => |se| {
                    if (!lens_mode) {
                        const k: keymap.Key = if (se.dy > 0) .down else .up;
                        _ = try app.handleKey(k);
                        dirty = true;
                    }
                },
            }
        }
        wl.events.clearRetainingCapacity();

        // Calm periodic background pull in Studio Normal mode (never interrupts Insert typing).
        if (!lens_mode and !demo_mode and app.mode == .normal and !app.show_seal_modal) {
            const now = sys.monotonicNs();
            if (now -| last_poll_ns >= refresh_interval_ns) {
                last_poll_ns = now;
                app.refreshState();
                app.syncVisualTextures(&wl);
                dirty = true;
            }
        }
    }
}
