//! oilfm GUI entry point: native Wayland + SGTG v2 window with Tern Vim editing and Chrome DnD.
const std = @import("std");
const linux = std.os.linux;
const sys = @import("sys");
const tern = @import("tern_vim");
const plan_core = @import("plan_core_malm");
const keymap = @import("keymap.zig");
const uri = @import("uri.zig");
const session_mod = @import("session.zig");
const wayland_mod = @import("wayland.zig");
const render = @import("render.zig");

fn spawnDetached(argv: []const [*:0]const u8) void {
    const pid = sys.fork() catch return;
    if (pid == 0) {
        var full: [8]?[*:0]const u8 = @splat(null);
        for (argv, 0..) |a, i| {
            if (i + 1 < full.len) full[i] = a;
        }
        _ = sys.execveZ(argv[0], @ptrCast(&full), sys.environZ()) catch {};
        sys.exit(127);
    }
}

fn openExternal(path: []const u8) void {
    var z: [sys.max_path_bytes]u8 = undefined;
    if (path.len >= z.len) return;
    @memcpy(z[0..path.len], path);
    z[path.len] = 0;
    const args = [_][*:0]const u8{ "/run/current-system/profile/bin/xdg-open", @ptrCast(&z) };
    spawnDetached(&args);
}

fn copyClipboard(text: []const u8) void {
    const fds = sys.pipe2(.{ .CLOEXEC = true }) catch return;
    const pid = sys.fork() catch {
        sys.close(fds[0]);
        sys.close(fds[1]);
        return;
    };
    if (pid == 0) {
        sys.close(fds[1]);
        sys.dup2(fds[0], 0) catch sys.exit(1);
        sys.close(fds[0]);
        const args = [_]?[*:0]const u8{ "/run/current-system/profile/bin/wl-copy", null };
        _ = sys.execveZ("/run/current-system/profile/bin/wl-copy", @ptrCast(&args), sys.environZ()) catch {};
        sys.exit(127);
    }
    sys.close(fds[0]);
    _ = sys.write(fds[1], text) catch {};
    sys.close(fds[1]);
}

pub fn main(init_: std.process.Init.Minimal) !void {
    sys.setEnviron(init_.environ);
    const alloc = std.heap.page_allocator;

    // Ignore SIGCHLD so detached xdg-open/wl-copy children don't become zombies.
    const sa: linux.Sigaction = .{
        .handler = .{ .handler = linux.SIG.IGN },
        .mask = linux.sigemptyset(),
        .flags = 0,
    };
    _ = linux.sigaction(linux.SIG.CHLD, &sa, null);

    var cwd_buf: [sys.max_path_bytes]u8 = undefined;
    const default_dir = sys.getenv("HOME") orelse (sys.getcwd(&cwd_buf) catch "/");
    var start_dir: []const u8 = default_dir;

    // Parse optional directory argument (supports `file://` URI from `%U` in oilfm.desktop).
    var args_it = init_.args.iterate();
    _ = args_it.next();
    var decoded_arg: ?[]u8 = null;
    defer if (decoded_arg) |d| alloc.free(d);
    if (args_it.next()) |arg| {
        if (std.mem.startsWith(u8, arg, "file://")) {
            if (try uri.decodeFileUri(alloc, arg)) |d| {
                decoded_arg = d;
                start_dir = d;
            }
        } else if (arg.len > 0) {
            start_dir = arg;
        }
    }

    var sess = try session_mod.Session.init(alloc, start_dir);
    defer sess.deinit();

    var wl = try wayland_mod.WaylandClient.init(alloc);
    defer wl.deinit();

    var title_buf: [300]u8 = undefined;
    const init_title = std.fmt.bufPrint(&title_buf, "oilfm — {s}", .{sess.cwd}) catch "oilfm";
    wl.setTitle(init_title);

    var scroll_row: usize = 0;
    var dirty = true;
    var running = true;

    // Pointer press / drag gesture state.
    var ptr_pressed = false;
    var press_x: f32 = 0;
    var press_y: f32 = 0;
    var press_row: ?usize = null;
    var last_click_ms: u32 = 0;
    var last_click_row: ?usize = null;
    var drag_payload: ?[]u8 = null;
    defer if (drag_payload) |p| alloc.free(p);

    while (running) {
        if (dirty and wl.slab != null) {
            render.drawFrame(&wl.writer, &sess, wl.width, wl.height, wl.scale_120, wl.dnd_hovering, scroll_row);
            wl.signalFrame();
            dirty = false;
        }

        try wl.pollAndRead(16);

        for (wl.events.items) |ev| {
            switch (ev) {
                .close => running = false,
                .resize => dirty = true,
                .dnd_hover => dirty = true,
                .key => |ke| {
                    if (keymap.translate(ke.keycode, ke.mods)) |k| {
                        const prev_cwd = sess.cwd.ptr;
                        const act = try sess.handleKey(k);
                        switch (act) {
                            .none => {},
                            .quit => running = false,
                            .open_external => |p| {
                                defer alloc.free(p);
                                openExternal(p);
                            },
                            .copy_clipboard => |p| {
                                defer alloc.free(p);
                                copyClipboard(p);
                            },
                        }
                        if (sess.cwd.ptr != prev_cwd) {
                            scroll_row = 0;
                            const t = std.fmt.bufPrint(&title_buf, "oilfm — {s}", .{sess.cwd}) catch "oilfm";
                            wl.setTitle(t);
                        }
                        dirty = true;
                    }
                },
                .pointer_press => |pe| {
                    if (pe.button == 272) { // BTN_LEFT
                        ptr_pressed = true;
                        press_x = pe.x;
                        press_y = pe.y;
                        const scale: f32 = @as(f32, @floatFromInt(wl.scale_120)) / 120.0;
                        press_row = render.yToRow(pe.y, scale, scroll_row);
                        if (press_row) |r| {
                            const b = sess.ed.curBuf();
                            if (b.len() > 0) {
                                const last: usize = @intCast(tern.text.lastLine(b));
                                const target = @min(r, last);
                                sess.ed.win().cursor = tern.text.start(b, target);
                                sess.clampCursorPastConceal();
                                sess.refreshPreview();
                                if (last_click_row != null and last_click_row.? == target and pe.time_ms -% last_click_ms < 400) {
                                    const act = try sess.handleKey(tern.keys.enter);
                                    if (act == .open_external) {
                                        openExternal(act.open_external);
                                        alloc.free(act.open_external);
                                    }
                                    last_click_row = null;
                                } else {
                                    last_click_row = target;
                                    last_click_ms = pe.time_ms;
                                }
                                dirty = true;
                            }
                        }
                    }
                },
                .pointer_motion => |me| {
                    if (ptr_pressed and press_row != null and wl.drag_source_id == 0) {
                        const adx: u32 = @intFromFloat(@abs(me.x - press_x));
                        const ady: u32 = @intFromFloat(@abs(me.y - press_y));
                        if (plan_core.drag_threshold_met(ptr_pressed, adx, ady, 6)) {
                            var paths = try sess.pathsForDrag(press_row.?);
                            defer {
                                for (paths.items) |p| alloc.free(p);
                                paths.deinit(alloc);
                            }
                            if (paths.items.len > 0) {
                                const slices = try alloc.alloc([]const u8, paths.items.len);
                                defer alloc.free(slices);
                                for (paths.items, 0..) |p, i| slices[i] = p;
                                if (drag_payload) |old| alloc.free(old);
                                drag_payload = try uri.formatUriList(alloc, slices);
                                _ = wl.startFileDrag();
                                sess.setStatus("Dragging file(s)...");
                                ptr_pressed = false;
                                dirty = true;
                            }
                        }
                    }
                },
                .pointer_release => {
                    ptr_pressed = false;
                    press_row = null;
                },
                .pointer_scroll => |se| {
                    if (se.dy > 0) {
                        scroll_row += 3;
                    } else if (se.dy < 0) {
                        scroll_row -|= 3;
                    }
                    dirty = true;
                },
                .dnd_send_request => |sr| {
                    if (drag_payload) |p| {
                        var off: usize = 0;
                        while (off < p.len) {
                            off += sys.write(sr.fd, p[off..]) catch break;
                        }
                    }
                    sys.close(sr.fd);
                },
                .dnd_source_done => {
                    if (drag_payload) |p| {
                        alloc.free(p);
                        drag_payload = null;
                    }
                    sess.setStatus("");
                    dirty = true;
                },
                .dnd_drop => |dp| {
                    switch (dp) {
                        .uri_list => |ul| {
                            defer alloc.free(ul.data);
                            var parsed = try uri.parseUriList(alloc, ul.data);
                            defer {
                                for (parsed.items) |p| alloc.free(p);
                                parsed.deinit(alloc);
                            }
                            if (parsed.items.len > 0) {
                                const slices = try alloc.alloc([]const u8, parsed.items.len);
                                defer alloc.free(slices);
                                for (parsed.items, 0..) |p, i| slices[i] = p;
                                try sess.stageDropUris(slices, ul.is_move);
                            }
                        },
                        .image => |im| {
                            defer alloc.free(im.data);
                            if (im.data.len > 0) {
                                try sess.stageDropImage(im.ext, im.data);
                            }
                        },
                    }
                    dirty = true;
                },
            }
        }
        wl.events.clearRetainingCapacity();
    }
}
