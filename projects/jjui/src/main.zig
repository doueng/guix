//! jjui (Malm + Zig) entry point — zero-idle-wakeup epoll TUI for Jujutsu.
const std = @import("std");
const sys = @import("sys");
const config = @import("config.zig");
const term_mod = @import("term.zig");
const screen_mod = @import("screen.zig");
const app_mod = @import("app.zig");
const render = @import("render.zig");

pub fn main(init_: std.process.Init.Minimal) !void {
    sys.setEnviron(init_.environ);
    const alloc = std.heap.page_allocator;

    var args_it = init_.args.iterate();
    const cli = config.parseCliArgs(&args_it);

    if (cli.show_version) {
        _ = sys.write(1, config.version ++ "\n") catch {};
        return;
    }
    if (cli.show_help) {
        const help_txt =
            \\jjui (Malm + Zig) — zero-idle-wakeup TUI for Jujutsu
            \\Usage: jjui [options] [repo-path]
            \\  -r, --revset <expr>   Set initial revset
            \\  -n, --limit <N>       Maximum revisions to load
            \\  -p, --period <sec>    Auto-refresh interval (0 disables; paused in background tabs)
            \\  --version             Print version
            \\  -h, --help            Show help
            \\
        ;
        _ = sys.write(1, help_txt) catch {};
        return;
    }

    var cfg = try config.Config.initDefault(alloc);
    cfg.loadFromDisk();

    var cwd_buf: [sys.max_path_bytes]u8 = undefined;
    const base_cwd = sys.getcwd(&cwd_buf) catch "/";
    var abs_buf: [sys.max_path_bytes]u8 = undefined;
    const cwd: []const u8 = blk: {
        if (cli.repo_path) |p| {
            if (p.len > 0 and p[0] == '/') break :blk p;
            if (p.len > 0) {
                break :blk std.fmt.bufPrint(&abs_buf, "{s}/{s}", .{ base_cwd, p }) catch base_cwd;
            }
        }
        break :blk base_cwd;
    };

    var term: term_mod.Term = .{};
    try term.enter();
    defer term.leave();

    const sz0 = term.size();
    var scr = try screen_mod.Screen.init(alloc, sz0.cols, sz0.rows);
    defer scr.deinit();

    var app = try app_mod.App.init(alloc, cfg, cwd, &term, cli);
    defer app.deinit();
    defer app.clearResume();

    while (app.running) {
        if (app.dirty) {
            const sz = term.size();
            try scr.resize(sz.cols, sz.rows);
            render.drawFrame(&scr, &app);
            const frame = try scr.renderToAnsi();
            term.writeAll(frame);
            app.dirty = false;
        }

        // Z3-proved wait policy: when idle (no flash, no focused auto-refresh),
        // timeout_ms == -1 => kernel epoll_wait sleeps indefinitely at 0.0 Hz!
        const plan = app.planWait();
        switch (term.wait(plan.timeout_ms)) {
            .winch => {
                const sz = term.size();
                app.handleEvent(.{ .resize = sz });
            },
            .timeout => {
                app.onTick();
            },
            .ready => {
                if (!term.readMore()) {
                    app.handleEvent(.eof);
                    break;
                }
                while (term.nextEvent()) |ev| {
                    app.handleEvent(ev);
                    if (!app.running) break;
                }
            },
        }
    }
}
