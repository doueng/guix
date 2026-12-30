const std = @import("std");
const linux = std.os.linux;
const core = @import("playback_core_malm");
const url = @import("url.zig");
const innertube = @import("innertube.zig");
const cli = @import("cli.zig");

fn writeAll(fd: linux.fd_t, bytes: []const u8) void {
    var off: usize = 0;
    while (off < bytes.len) {
        const rc = linux.write(fd, bytes[off..].ptr, bytes.len - off);
        switch (linux.errno(rc)) {
            .SUCCESS => off += rc,
            .INTR => continue,
            else => return,
        }
    }
}

fn outPrint(alloc: std.mem.Allocator, comptime fmt: []const u8, args: anytype) void {
    const s = std.fmt.allocPrint(alloc, fmt, args) catch return;
    defer alloc.free(s);
    writeAll(1, s);
}

fn errPrint(alloc: std.mem.Allocator, comptime fmt: []const u8, args: anytype) void {
    const s = std.fmt.allocPrint(alloc, fmt, args) catch return;
    defer alloc.free(s);
    writeAll(2, s);
}

fn usage() void {
    writeAll(1,
        \\yt-glas — Native Apple M1 AVD (VA-API DMA-BUF + Wayland + PipeWire) YouTube player
        \\
        \\Usage:
        \\  yt-glas play <URL|LOCAL_FILE> [--fixture JSON] [--audio-file PATH] [--max-height PX]
        \\               [--prefer-codec vp9|h264] [--no-audio] [--muted] [--allow-sw] [--fullscreen] [--dry-run]
        \\  yt-glas search <QUERY> [--fixture JSON] [--limit N] [--json|--edn]
        \\  yt-glas resolve <URL|VIDEO_ID> [--fixture JSON] [--max-height PX]
        \\                  [--prefer-codec vp9|h264] [--json|--edn]
        \\  yt-glas bench <LOCAL_CLIP> [--audio-file PATH] [--fixture JSON] [--duration-sec N] [--frames N]
        \\                [--no-audio] [--muted|--unmuted] [--allow-sw] [--json]
        \\
        \\Keys (during playback):
        \\  Space/k  play/pause    Left/Right  seek -5/+5s    j/l  seek -10/+10s
        \\  [/]      speed -/+0.25 f           fullscreen     m    mute   Up/Down  volume
        \\  i        print stats   o/s         open/search    q/Esc quit
        \\
    );
}

fn readFileAlloc(alloc: std.mem.Allocator, path: []const u8) ![]u8 {
    const path_z = try alloc.dupeSentinel(u8, path, 0);
    defer alloc.free(path_z);
    const rc = linux.open(path_z, .{ .ACCMODE = .RDONLY }, 0);
    if (linux.errno(rc) != .SUCCESS) return error.FileOpenFailed;
    const fd: linux.fd_t = @intCast(rc);
    defer _ = linux.close(fd);

    var buf: std.ArrayList(u8) = .empty;
    errdefer buf.deinit(alloc);
    var chunk: [16384]u8 = undefined;
    while (true) {
        const r = linux.read(fd, &chunk, chunk.len);
        switch (linux.errno(r)) {
            .SUCCESS => {
                if (r == 0) break;
                try buf.appendSlice(alloc, chunk[0..r]);
                if (buf.items.len > 16 * 1024 * 1024) return error.FileTooLarge;
            },
            .INTR => continue,
            else => return error.ReadFailed,
        }
    }
    return buf.toOwnedSlice(alloc);
}

fn getenvSlice(name: [:0]const u8) ?[]const u8 {
    const p = std.c.getenv(name.ptr) orelse return null;
    return std.mem.sliceTo(p, 0);
}

fn whichAlloc(alloc: std.mem.Allocator, name: []const u8) !?[:0]u8 {
    if (std.mem.indexOfScalar(u8, name, '/') != null) {
        const z = try alloc.dupeSentinel(u8, name, 0);
        if (linux.errno(linux.access(z.ptr, linux.X_OK)) == .SUCCESS) return z;
        alloc.free(z);
        return null;
    }
    const path = getenvSlice("PATH") orelse return null;
    var it = std.mem.splitScalar(u8, path, ':');
    while (it.next()) |dir| {
        if (dir.len == 0) continue;
        const cand = try std.fmt.allocPrintSentinel(alloc, "{s}/{s}", .{ dir, name }, 0);
        if (linux.errno(linux.access(cand.ptr, linux.X_OK)) == .SUCCESS) return cand;
        alloc.free(cand);
    }
    return null;
}

fn selfExePath(alloc: std.mem.Allocator) ?[]u8 {
    var exe_buf: [4096]u8 = undefined;
    const rc = linux.readlink("/proc/self/exe", &exe_buf, exe_buf.len);
    if (linux.errno(rc) == .SUCCESS and rc > 0) {
        return alloc.dupe(u8, exe_buf[0..rc]) catch null;
    }
    return null;
}

fn findPlayerBinary(alloc: std.mem.Allocator) ![:0]u8 {
    if (getenvSlice("YT_GLAS_PLAYER")) |p| {
        if (p.len > 0) return try alloc.dupeSentinel(u8, p, 0);
    }
    var exe_buf: [4096]u8 = undefined;
    const rc = linux.readlink("/proc/self/exe", &exe_buf, exe_buf.len);
    if (linux.errno(rc) == .SUCCESS and rc > 0) {
        const exe = exe_buf[0..rc];
        if (std.mem.lastIndexOfScalar(u8, exe, '/')) |slash| {
            const dir = exe[0..slash];
            const sib = try std.fmt.allocPrintSentinel(alloc, "{s}/yt-glas-player", .{dir}, 0);
            if (linux.errno(linux.access(sib.ptr, linux.X_OK)) == .SUCCESS) return sib;
            alloc.free(sib);
            const sub = try std.fmt.allocPrintSentinel(alloc, "{s}/yt-glas-player.bin/yt-glas-player", .{dir}, 0);
            if (linux.errno(linux.access(sub.ptr, linux.X_OK)) == .SUCCESS) return sub;
            alloc.free(sub);
        }
    }
    if (try whichAlloc(alloc, "yt-glas-player")) |found| return found;
    return error.PlayerBinaryNotFound;
}

fn spawnCapturePost(alloc: std.mem.Allocator, endpoint: []const u8, body: []const u8) ![]u8 {
    const curl_env = getenvSlice("YT_GLAS_CURL");
    const curl_bin = if (curl_env) |p|
        try alloc.dupeSentinel(u8, p, 0)
    else
        (try whichAlloc(alloc, "curl")) orelse return error.CurlNotFound;
    defer alloc.free(curl_bin);

    var in_pipe: [2]linux.fd_t = .{ -1, -1 };
    var out_pipe: [2]linux.fd_t = .{ -1, -1 };
    if (linux.errno(linux.pipe2(&in_pipe, .{ .CLOEXEC = true })) != .SUCCESS) return error.PipeFailed;
    if (linux.errno(linux.pipe2(&out_pipe, .{ .CLOEXEC = true })) != .SUCCESS) {
        _ = linux.close(in_pipe[0]);
        _ = linux.close(in_pipe[1]);
        return error.PipeFailed;
    }

    const endpoint_z = try alloc.dupeSentinel(u8, endpoint, 0);
    defer alloc.free(endpoint_z);

    var argv = [_:null]?[*:0]const u8{
        curl_bin.ptr,
        "-sS",
        "--fail-with-body",
        "--max-time",
        "15",
        "-X",
        "POST",
        "-H",
        "Content-Type: application/json",
        "-H",
        "User-Agent: com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12L; Quest 3)",
        "--data-binary",
        "@-",
        endpoint_z.ptr,
    };

    const pid = std.c.fork();
    if (pid < 0) {
        _ = linux.close(in_pipe[0]);
        _ = linux.close(in_pipe[1]);
        _ = linux.close(out_pipe[0]);
        _ = linux.close(out_pipe[1]);
        return error.ForkFailed;
    }
    if (pid == 0) {
        _ = linux.dup2(in_pipe[0], 0);
        _ = linux.dup2(out_pipe[1], 1);
        _ = linux.close(in_pipe[0]);
        _ = linux.close(in_pipe[1]);
        _ = linux.close(out_pipe[0]);
        _ = linux.close(out_pipe[1]);
        _ = linux.execve(curl_bin.ptr, &argv, @ptrCast(std.c.environ));
        std.c._exit(127);
    }

    _ = linux.close(in_pipe[0]);
    _ = linux.close(out_pipe[1]);
    writeAll(in_pipe[1], body);
    _ = linux.close(in_pipe[1]);

    var resp: std.ArrayList(u8) = .empty;
    errdefer resp.deinit(alloc);
    var chunk: [16384]u8 = undefined;
    while (true) {
        const r = linux.read(out_pipe[0], &chunk, chunk.len);
        switch (linux.errno(r)) {
            .SUCCESS => {
                if (r == 0) break;
                try resp.appendSlice(alloc, chunk[0..r]);
                if (resp.items.len > 16 * 1024 * 1024) break;
            },
            .INTR => continue,
            else => break,
        }
    }
    _ = linux.close(out_pipe[0]);

    var status: i32 = 0;
    _ = linux.waitpid(pid, &status, 0);
    const exit_code = (@as(u32, @bitCast(status)) >> 8) & 0xff;
    if (exit_code != 0) return error.HttpRequestFailed;
    return resp.toOwnedSlice(alloc);
}

fn execReplace(alloc: std.mem.Allocator, exe: [:0]const u8, args: []const []const u8) !u8 {
    var argv_z: std.ArrayList(?[*:0]const u8) = .empty;
    defer {
        for (argv_z.items) |item| {
            if (item) |p| alloc.free(std.mem.span(p));
        }
        argv_z.deinit(alloc);
    }
    try argv_z.append(alloc, (try alloc.dupeSentinel(u8, exe, 0)).ptr);
    for (args) |a| {
        try argv_z.append(alloc, (try alloc.dupeSentinel(u8, a, 0)).ptr);
    }
    try argv_z.append(alloc, null);

    // Replace the CLI process directly so playback runs as a single process without wrapper RSS.
    _ = linux.execve(exe.ptr, @ptrCast(argv_z.items.ptr), @ptrCast(std.c.environ));
    return 127;
}

fn resolveYoutube(
    alloc: std.mem.Allocator,
    video_id: []const u8,
    fixture: ?[]const u8,
    opts: innertube.SelectOpts,
) !innertube.ResolvedVideo {
    const raw = if (fixture) |fp|
        try readFileAlloc(alloc, fp)
    else blk: {
        const req = try innertube.buildPlayerRequestBody(alloc, video_id, .android_vr);
        break :blk try spawnCapturePost(alloc, "https://www.youtube.com/youtubei/v1/player?prettyPrint=false", req);
    };
    return try innertube.parsePlayerResponse(alloc, raw, opts);
}

fn runResolve(alloc: std.mem.Allocator, opts: cli.ResolveOpts) !u8 {
    const id_buf = url.extractVideoId(opts.target) orelse {
        errPrint(alloc, "yt-glas resolve: invalid YouTube URL or 11-char video ID: {s}\n", .{opts.target});
        return 2;
    };
    const res = resolveYoutube(alloc, &id_buf, opts.fixture, .{
        .max_height = opts.max_height,
        .prefer_codec = opts.prefer_codec,
    }) catch |e| {
        errPrint(alloc, "yt-glas resolve failed: {s}\n", .{@errorName(e)});
        return 1;
    };

    switch (opts.format) {
        .json => writeAll(1, try innertube.formatResolvedJson(alloc, res)),
        .edn => writeAll(1, try innertube.formatResolvedEdn(alloc, res)),
        .human => {
            outPrint(alloc, "Video:  {s} ({s})\nAuthor: {s}\nStatus: {s}\n", .{
                res.title, res.video_id, res.author, res.playability.name(),
            });
            if (res.error_reason.len > 0) {
                outPrint(alloc, "Reason: {s}\n", .{res.error_reason});
            }
            if (res.video) |v| {
                outPrint(alloc, "Stream: itag={d} {s} {d}x{d}@{d}fps {d}kbps hw_avd={} (av1_rejected={d}, h264_4k_capped={d})\n", .{
                    v.itag,
                    url.videoCodecName(v.codec),
                    v.width,
                    v.height,
                    v.fps,
                    v.bitrate_kbps,
                    v.hw_eligible,
                    res.av1_candidates_rejected,
                    res.h264_4k_capped,
                });
            }
            if (res.audio) |a| {
                outPrint(alloc, "Audio:  itag={d} {s} {d}kbps {d}Hz {d}ch\n", .{
                    a.itag, url.audioCodecName(a.codec), a.bitrate_kbps, a.sample_rate, a.channels,
                });
            }
        },
    }
    return if (res.playability == .ok) 0 else 1;
}

fn runSearch(alloc: std.mem.Allocator, opts: cli.SearchOpts) !u8 {
    const raw = if (opts.fixture) |fp|
        readFileAlloc(alloc, fp) catch |e| {
            errPrint(alloc, "yt-glas search: cannot read fixture {s}: {s}\n", .{ fp, @errorName(e) });
            return 1;
        }
    else blk: {
        const req = try innertube.buildSearchRequestBody(alloc, opts.query);
        break :blk spawnCapturePost(alloc, "https://www.youtube.com/youtubei/v1/search?prettyPrint=false", req) catch |e| {
            errPrint(alloc, "yt-glas search: Innertube request failed: {s}\n", .{@errorName(e)});
            return 1;
        };
    };

    const items = innertube.parseSearchResponse(alloc, raw, opts.limit) catch |e| {
        errPrint(alloc, "yt-glas search: invalid response JSON: {s}\n", .{@errorName(e)});
        return 1;
    };

    switch (opts.format) {
        .json => writeAll(1, try innertube.formatSearchJson(alloc, items)),
        .edn => writeAll(1, try innertube.formatSearchEdn(alloc, items)),
        .human => {
            for (items, 0..) |it, idx| {
                outPrint(alloc, "{d:>2}. [{s}] {s}  ({s}, {s})\n", .{
                    idx + 1, it.video_id, it.title, it.author, it.duration_text,
                });
            }
        },
    }
    return 0;
}

fn runPlay(alloc: std.mem.Allocator, opts: cli.PlayOpts) !u8 {
    var video_input: []const u8 = opts.target;
    var audio_input: ?[]const u8 = opts.audio_file;
    var title: []const u8 = opts.target;

    switch (url.classifyTarget(opts.target)) {
        .youtube_id => |vid| {
            const res = resolveYoutube(alloc, &vid, opts.fixture, .{
                .max_height = opts.max_height,
                .prefer_codec = opts.prefer_codec,
            }) catch |e| {
                errPrint(alloc, "yt-glas play: resolve failed ({s}); use yt-play Chrome fallback if needed\n", .{@errorName(e)});
                return 1;
            };
            if (res.playability != .ok or res.video == null) {
                errPrint(alloc, "yt-glas play: {s}: {s}\n", .{ res.playability.name(), res.error_reason });
                return 1;
            }
            const v = res.video.?;
            if (!v.hw_eligible and !opts.allow_sw) {
                errPrint(alloc, "yt-glas play: only software-only {s} stream available; pass --allow-sw to allow CPU decode\n", .{
                    url.videoCodecName(v.codec),
                });
                return 3;
            }
            video_input = v.url;
            if (audio_input == null and res.audio != null) {
                audio_input = res.audio.?.url;
            }
            if (res.title.len > 0) title = res.title;
            if (opts.dry_run) {
                writeAll(1, try innertube.formatResolvedJson(alloc, res));
                return 0;
            }
        },
        .local_file, .direct_url => {
            if (opts.dry_run) {
                outPrint(alloc, "{{\"mode\":\"direct\",\"video\":\"{s}\",\"require_hw\":{}}}\n", .{
                    video_input, !opts.allow_sw,
                });
                return 0;
            }
        },
    }

    const player = findPlayerBinary(alloc) catch {
        errPrint(alloc, "yt-glas: yt-glas-player binary not found (set YT_GLAS_PLAYER)\n", .{});
        return 1;
    };
    defer alloc.free(player);

    var pargs: std.ArrayList([]const u8) = .empty;
    defer pargs.deinit(alloc);
    if (selfExePath(alloc)) |self_bin| {
        try pargs.append(alloc, "--yt-glas-bin");
        try pargs.append(alloc, self_bin);
    }
    if (opts.fixture) |fp| {
        try pargs.append(alloc, "--fixture");
        try pargs.append(alloc, fp);
    }
    try pargs.append(alloc, "--max-height");
    try pargs.append(alloc, try std.fmt.allocPrint(alloc, "{d}", .{opts.max_height}));
    try pargs.append(alloc, "--prefer-codec");
    try pargs.append(alloc, url.videoCodecName(opts.prefer_codec));
    try pargs.append(alloc, "--title");
    try pargs.append(alloc, title);
    if (audio_input) |a| {
        try pargs.append(alloc, "--audio");
        try pargs.append(alloc, a);
    }
    if (opts.no_audio) try pargs.append(alloc, "--no-audio");
    if (opts.muted) try pargs.append(alloc, "--muted");
    if (opts.allow_sw) try pargs.append(alloc, "--allow-sw");
    if (opts.fullscreen) try pargs.append(alloc, "--fullscreen");
    try pargs.append(alloc, video_input);

    return try execReplace(alloc, player, pargs.items);
}

fn runBench(alloc: std.mem.Allocator, opts: cli.BenchOpts) !u8 {
    const player = findPlayerBinary(alloc) catch {
        errPrint(alloc, "yt-glas bench: yt-glas-player binary not found (set YT_GLAS_PLAYER)\n", .{});
        return 1;
    };
    defer alloc.free(player);

    var pargs: std.ArrayList([]const u8) = .empty;
    defer pargs.deinit(alloc);
    try pargs.append(alloc, "--bench");
    if (selfExePath(alloc)) |self_bin| {
        try pargs.append(alloc, "--yt-glas-bin");
        try pargs.append(alloc, self_bin);
    }
    if (opts.audio_file) |a| {
        try pargs.append(alloc, "--audio");
        try pargs.append(alloc, a);
    }
    if (opts.fixture) |fp| {
        try pargs.append(alloc, "--fixture");
        try pargs.append(alloc, fp);
    }
    if (opts.duration_sec > 0) {
        try pargs.append(alloc, "--duration-sec");
        try pargs.append(alloc, try std.fmt.allocPrint(alloc, "{d}", .{opts.duration_sec}));
    }
    if (opts.max_frames > 0) {
        try pargs.append(alloc, "--frames");
        try pargs.append(alloc, try std.fmt.allocPrint(alloc, "{d}", .{opts.max_frames}));
    }
    if (opts.no_audio) try pargs.append(alloc, "--no-audio");
    if (opts.muted) try pargs.append(alloc, "--muted");
    if (opts.allow_sw) try pargs.append(alloc, "--allow-sw");
    try pargs.append(alloc, opts.clip);

    return try execReplace(alloc, player, pargs.items);
}

pub fn main(init: std.process.Init.Minimal) !void {
    var arena = std.heap.ArenaAllocator.init(std.heap.page_allocator);
    defer arena.deinit();
    const alloc = arena.allocator();

    var arg_list: std.ArrayList([]const u8) = .empty;
    var it = init.args.iterate();
    _ = it.next();
    while (it.next()) |a| {
        try arg_list.append(alloc, a);
    }

    const cmd = cli.parseArgs(arg_list.items) catch |e| {
        errPrint(alloc, "yt-glas: {s}\n", .{@errorName(e)});
        usage();
        std.c._exit(2);
    };

    const code: u8 = switch (cmd) {
        .help => blk: {
            usage();
            break :blk 0;
        },
        .resolve => |o| try runResolve(alloc, o),
        .search => |o| try runSearch(alloc, o),
        .play => |o| try runPlay(alloc, o),
        .bench => |o| try runBench(alloc, o),
    };
    std.c._exit(code);
}
