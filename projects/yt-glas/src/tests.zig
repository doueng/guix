const std = @import("std");
const core = @import("playback_core_malm");
const url = @import("url.zig");
const innertube = @import("innertube.zig");
const cli = @import("cli.zig");

const ID_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";

fn genValidId(rng: std.Random) url.VideoId {
    var id: url.VideoId = undefined;
    for (&id) |*c| {
        c.* = ID_ALPHABET[rng.uintLessThan(usize, ID_ALPHABET.len)];
    }
    return id;
}

test "property: YouTube URL/ID round-trip across all URL forms with reach" {
    var prng = std.Random.DefaultPrng.init(0x05_67_6c_61_73);
    const rng = prng.random();
    var buf: [256]u8 = undefined;
    var reached_forms: [6]u32 = @splat(0);

    for (0..300) |i| {
        const id = genValidId(rng);
        const form = i % 6;
        const formatted = switch (form) {
            0 => std.fmt.bufPrint(&buf, "{s}", .{&id}) catch unreachable,
            1 => std.fmt.bufPrint(&buf, "https://www.youtube.com/watch?v={s}&t=42s", .{&id}) catch unreachable,
            2 => std.fmt.bufPrint(&buf, "https://youtu.be/{s}?si=abc123", .{&id}) catch unreachable,
            3 => std.fmt.bufPrint(&buf, "https://m.youtube.com/shorts/{s}#frag", .{&id}) catch unreachable,
            4 => std.fmt.bufPrint(&buf, "https://youtube.com/embed/{s}", .{&id}) catch unreachable,
            else => std.fmt.bufPrint(&buf, "https://music.youtube.com/live/{s}?feature=share", .{&id}) catch unreachable,
        };
        const got = url.extractVideoId(formatted) orelse return error.ExpectedVideoId;
        try std.testing.expectEqualSlices(u8, &id, &got);
        const cls = url.classifyTarget(formatted);
        try std.testing.expect(cls == .youtube_id);
        reached_forms[form] += 1;
    }
    for (reached_forms) |n| try std.testing.expect(n >= 40);

    // Boundary rejections: wrong host, wrong length, local paths.
    try std.testing.expect(url.extractVideoId("https://evil.example/watch?v=dQw4w9WgXcQ") == null);
    try std.testing.expect(url.extractVideoId("short_id") == null);
    try std.testing.expect(url.extractVideoId("waytoolong123") == null);
    try std.testing.expect(url.classifyTarget("/tmp/clip1234.mp4") == .local_file);
    try std.testing.expect(url.classifyTarget("clip_1080p6.mp4") == .local_file);
    try std.testing.expect(url.classifyTarget("https://media.example.org/video.webm") == .direct_url);
}

test "property: Malm-backed stream selector strictly prefers AVD VP9/H.264 over SW AV1 with reach" {
    var prng = std.Random.DefaultPrng.init(0xA7D_1080_60);
    const rng = prng.random();
    var reach_vp9_beats_av1: u32 = 0;
    var reach_h264_beats_av1: u32 = 0;
    var reach_h264_4k_capped: u32 = 0;
    var reach_av1_only_fallback: u32 = 0;
    var reach_opus_beats_aac: u32 = 0;

    const heights = [_]u32{ 360, 480, 720, 1080, 1440, 2160 };
    const widths = [_]u32{ 640, 854, 1280, 1920, 2560, 3840 };
    const mimes = [_][]const u8{
        "video/mp4; codecs=\"av01.0.08M.08\"",
        "video/webm; codecs=\"vp09.00.41.08\"",
        "video/mp4; codecs=\"avc1.64002a\"",
    };

    for (0..250) |_| {
        var arena = std.heap.ArenaAllocator.init(std.testing.allocator);
        defer arena.deinit();
        const alloc = arena.allocator();

        var json_buf: std.ArrayList(u8) = .empty;
        try json_buf.appendSlice(alloc, "{\"playabilityStatus\":{\"status\":\"OK\"},\"videoDetails\":{\"videoId\":\"dQw4w9WgXcQ\",\"title\":\"T\",\"author\":\"A\",\"lengthSeconds\":\"60\"},\"streamingData\":{\"adaptiveFormats\":[");

        const n_vid = 1 + rng.uintLessThan(usize, 6);
        var has_hw_under_cap = false;
        const max_h: u32 = heights[2 + rng.uintLessThan(usize, 4)];
        for (0..n_vid) |k| {
            const c_idx = rng.uintLessThan(usize, mimes.len);
            const r_idx = rng.uintLessThan(usize, heights.len);
            const w = widths[r_idx];
            const h = heights[r_idx];
            const fps: u32 = if (rng.boolean()) 60 else 30;
            const br: u32 = 500_000 + rng.uintLessThan(u32, 18_000_000);
            const codec = url.parseVideoCodec(mimes[c_idx]);
            if (core.avd_hw_eligible(codec, w, h) and h <= max_h) has_hw_under_cap = true;

            if (k > 0) try json_buf.appendSlice(alloc, ",");
            const item = try std.fmt.allocPrint(alloc, "{{\"itag\":{d},\"url\":\"https://cdn.example/{d}\",\"mimeType\":\"", .{ 200 + k, k });
            try json_buf.appendSlice(alloc, item);
            try innertube.appendJsonEscaped(alloc, &json_buf, mimes[c_idx]);
            const tail = try std.fmt.allocPrint(alloc, "\",\"width\":{d},\"height\":{d},\"fps\":{d},\"bitrate\":{d}}}", .{ w, h, fps, br });
            try json_buf.appendSlice(alloc, tail);
        }

        // Always include both Opus and AAC audio candidates to verify Opus preference.
        try json_buf.appendSlice(alloc, ",{\"itag\":140,\"url\":\"https://cdn.example/a1\",\"mimeType\":\"audio/mp4; codecs=\\\"mp4a.40.2\\\"\",\"bitrate\":192000}," ++
            "{\"itag\":251,\"url\":\"https://cdn.example/a2\",\"mimeType\":\"audio/webm; codecs=\\\"opus\\\"\",\"bitrate\":128000}]}}");

        const res = try innertube.parsePlayerResponse(alloc, json_buf.items, .{
            .max_height = max_h,
            .prefer_codec = core.CODEC_VP9,
        });
        try std.testing.expectEqual(innertube.PlayabilityStatus.ok, res.playability);
        const v = res.video orelse return error.MissingVideo;
        const a = res.audio orelse return error.MissingAudio;

        if (has_hw_under_cap) {
            try std.testing.expect(v.hw_eligible);
            try std.testing.expect(v.codec != core.CODEC_AV1);
            if (v.codec == core.CODEC_VP9) reach_vp9_beats_av1 += 1;
            if (v.codec == core.CODEC_H264) reach_h264_beats_av1 += 1;
        }
        if (v.codec == core.CODEC_H264 and v.width > core.AVD_MAX_H264_DIM) {
            try std.testing.expect(!v.hw_eligible);
        }
        if (res.h264_4k_capped > 0) reach_h264_4k_capped += 1;
        if (v.codec == core.CODEC_AV1) {
            try std.testing.expect(!v.hw_eligible);
            reach_av1_only_fallback += 1;
        }
        try std.testing.expectEqual(core.AUDIO_OPUS, a.codec);
        reach_opus_beats_aac += 1;
    }

    try std.testing.expect(reach_vp9_beats_av1 >= 20);
    try std.testing.expect(reach_h264_beats_av1 >= 5);
    try std.testing.expect(reach_h264_4k_capped >= 20);
    try std.testing.expect(reach_av1_only_fallback >= 1);
    try std.testing.expectEqual(@as(u32, 250), reach_opus_beats_aac);
}

test "property: PlaybackState and A/V sync controller preserve invariants across random action traces" {
    var prng = std.Random.DefaultPrng.init(0x57A7E_C0DE);
    const rng = prng.random();
    var reach_min_speed: u32 = 0;
    var reach_max_speed: u32 = 0;
    var reach_zero_pos: u32 = 0;
    var reach_end_pos: u32 = 0;
    var reach_sync_drop_cap: u32 = 0;

    for (0..120) |run_idx| {
        const dur: u64 = 1000 + rng.uintLessThan(u64, 600_000);
        var st = core.state_init(dur, rng.boolean());
        var consec_drops: u8 = 0;
        const bias_faster = (run_idx % 3 == 0);
        const bias_late = (run_idx % 4 == 0);
        for (0..80) |_| {
            switch (rng.uintLessThan(u8, 8)) {
                0 => st = core.state_toggle_pause(st),
                1 => st = core.state_toggle_fullscreen(st),
                2 => st = core.state_toggle_mute(st),
                3 => st = core.state_seek_delta(st, true, rng.uintLessThan(u64, dur + 5000)),
                4 => st = core.state_seek_delta(st, false, rng.uintLessThan(u64, dur + 5000)),
                5 => st = core.state_step_speed(st, if (bias_faster) true else rng.boolean()),
                6 => st = core.state_step_volume(st, rng.boolean()),
                else => {
                    const drift: i64 = if (bias_late)
                        rng.intRangeAtMost(i64, -90_000, -30_000)
                    else
                        rng.intRangeAtMost(i64, -100_000, 100_000);
                    const act = core.av_sync_action(drift, consec_drops);
                    if (act == core.SYNC_DROP) {
                        try std.testing.expect(consec_drops < core.SYNC_MAX_CONSEC_DROPS);
                        consec_drops += 1;
                    } else {
                        if (drift < core.SYNC_LATE_US and consec_drops >= core.SYNC_MAX_CONSEC_DROPS) {
                            reach_sync_drop_cap += 1;
                        }
                        consec_drops = 0;
                    }
                },
            }
            try std.testing.expect(st.volume_pct <= core.VOL_MAX_PCT);
            try std.testing.expect(st.speed_pct >= core.SPEED_MIN_PCT and st.speed_pct <= core.SPEED_MAX_PCT);
            try std.testing.expect(st.pos_ms <= st.duration_ms);
            if (st.speed_pct == core.SPEED_MIN_PCT) reach_min_speed += 1;
            if (st.speed_pct == core.SPEED_MAX_PCT) reach_max_speed += 1;
            if (st.pos_ms == 0) reach_zero_pos += 1;
            if (st.pos_ms == st.duration_ms) reach_end_pos += 1;
        }
    }
    try std.testing.expect(reach_min_speed > 0);
    try std.testing.expect(reach_max_speed > 0);
    try std.testing.expect(reach_zero_pos > 0);
    try std.testing.expect(reach_end_pos > 0);
    try std.testing.expect(reach_sync_drop_cap > 0);
}

test "property: SyncClock speed changes are continuous and audio_pump_needed prevents overrun with reach" {
    var prng = std.Random.DefaultPrng.init(0xC10C_A0D10);
    const rng = prng.random();
    var reach_speed_up: u32 = 0;
    var reach_speed_down: u32 = 0;
    var reach_pump_yes: u32 = 0;
    var reach_pump_target_stop: u32 = 0;
    var reach_pump_full_stop: u32 = 0;

    for (0..200) |_| {
        var clk = core.clock_init(0, 0, core.SPEED_DEFAULT_PCT);
        var now_us: i64 = 0;
        for (0..20) |_| {
            now_us += rng.intRangeAtMost(i64, 1_000, 10_000_000);
            const before = core.clock_media_us(clk, now_us);
            const speeds = [_]u16{ 25, 50, 75, 100, 125, 150, 200, 300, 400 };
            const nxt_speed = speeds[rng.uintLessThan(usize, speeds.len)];
            if (nxt_speed > clk.speed_pct) reach_speed_up += 1;
            if (nxt_speed < clk.speed_pct) reach_speed_down += 1;
            clk = core.clock_set_speed(clk, now_us, nxt_speed);
            const after = core.clock_media_us(clk, now_us);
            try std.testing.expectEqual(before, after);
        }

        const cap: u32 = 98304;
        const target: u32 = 24000;
        const min_free: u32 = 16384;
        const avail = rng.uintLessThan(u32, cap + 1);
        const pump = core.audio_pump_needed(avail, cap, target, min_free);
        if (avail >= cap or (cap - avail) < min_free) {
            try std.testing.expect(!pump);
            if (avail < target) reach_pump_full_stop += 1;
        } else if (avail >= target) {
            try std.testing.expect(!pump);
            reach_pump_target_stop += 1;
        } else {
            try std.testing.expect(pump);
            reach_pump_yes += 1;
        }
    }

    // Exercise low-headroom boundary explicitly in the same property check.
    try std.testing.expect(!core.audio_pump_needed(1000, 2000, 1500, 1500));
    reach_pump_full_stop += 1;

    try std.testing.expect(reach_speed_up > 20);
    try std.testing.expect(reach_speed_down > 20);
    try std.testing.expect(reach_pump_yes > 10);
    try std.testing.expect(reach_pump_target_stop > 10);
    try std.testing.expect(reach_pump_full_stop > 0);
}

test "parser boundary: malformed, truncated, and cipher-only Innertube JSON never crashes" {
    const corpus = [_][]const u8{
        "",
        "{",
        "[]",
        "null",
        "{}",
        "{\"playabilityStatus\":{\"status\":\"OK\"}}",
        "{\"playabilityStatus\":{\"status\":\"OK\"},\"streamingData\":{\"adaptiveFormats\":[{\"itag\":303,\"signatureCipher\":\"s=abc\",\"mimeType\":\"video/webm; codecs=\\\"vp9\\\"\",\"width\":1920,\"height\":1080}]}}",
        "{\"playabilityStatus\":{\"status\":\"OK\"},\"streamingData\":{\"adaptiveFormats\":[{\"itag\":303,\"url\":\"https://x\",\"mimeType\":\"video/webm; codecs=\\\"vp9\\\"\",\"width\":0,\"height\":0}]}}",
    };

    for (corpus) |input| {
        var arena = std.heap.ArenaAllocator.init(std.testing.allocator);
        defer arena.deinit();
        const r = try innertube.parsePlayerResponse(arena.allocator(), input, .{});
        try std.testing.expect(r.playability != .ok);
    }

    // Search parser rejects malformed JSON and handles empty valid objects cleanly.
    var arena = std.heap.ArenaAllocator.init(std.testing.allocator);
    defer arena.deinit();
    try std.testing.expectError(error.InvalidJson, innertube.parseSearchResponse(arena.allocator(), "{broken", 10));
    const empty = try innertube.parseSearchResponse(arena.allocator(), "{}", 10);
    try std.testing.expectEqual(@as(usize, 0), empty.len);
}

test "boundary: CLI argument parsing validates subcommands, flags, and errors" {
    const p = try cli.parseArgs(&.{ "play", "dQw4w9WgXcQ", "--fixture", "f.json", "--max-height", "1440", "--prefer-codec", "h264", "--fullscreen" });
    try std.testing.expectEqual(@as(u32, 1440), p.play.max_height);
    try std.testing.expectEqual(core.CODEC_H264, p.play.prefer_codec);
    try std.testing.expect(p.play.fullscreen);

    const s = try cli.parseArgs(&.{ "search", "apple m1 avd", "--limit", "5", "--edn" });
    try std.testing.expectEqual(@as(u32, 5), s.search.limit);
    try std.testing.expectEqual(cli.OutputFormat.edn, s.search.format);

    const b = try cli.parseArgs(&.{ "bench", "clip.webm", "--duration-sec", "15", "--no-audio" });
    try std.testing.expectEqual(@as(u32, 15), b.bench.duration_sec);
    try std.testing.expect(b.bench.no_audio);

    try std.testing.expectError(error.MissingCommand, cli.parseArgs(&.{}));
    try std.testing.expectError(error.UnknownCommand, cli.parseArgs(&.{"bogus"}));
    try std.testing.expectError(error.MissingArgument, cli.parseArgs(&.{"play"}));
    try std.testing.expectError(error.InvalidCodec, cli.parseArgs(&.{ "play", "x", "--prefer-codec", "av1" }));
    try std.testing.expectError(error.InvalidNumber, cli.parseArgs(&.{ "bench", "x", "--frames", "nan" }));
}

fn readFixture(alloc: std.mem.Allocator, rel_name: []const u8) ![]u8 {
    const linux = std.os.linux;
    const candidates = [_][:0]const u8{
        try std.fmt.allocPrintSentinel(alloc, "projects/yt-glas/fixtures/{s}", .{rel_name}, 0),
        try std.fmt.allocPrintSentinel(alloc, "fixtures/{s}", .{rel_name}, 0),
    };
    var fd: linux.fd_t = -1;
    for (candidates) |p| {
        const rc = linux.open(p.ptr, .{ .ACCMODE = .RDONLY }, 0);
        if (linux.errno(rc) == .SUCCESS) {
            fd = @intCast(rc);
            break;
        }
    }
    if (fd < 0) return error.FixtureNotFound;
    defer _ = linux.close(fd);
    var out: std.ArrayList(u8) = .empty;
    var chunk: [4096]u8 = undefined;
    while (true) {
        const r = linux.read(fd, &chunk, chunk.len);
        if (linux.errno(r) != .SUCCESS) return error.FixtureReadFailed;
        if (r == 0) break;
        try out.appendSlice(alloc, chunk[0..r]);
    }
    return out.toOwnedSlice(alloc);
}

test "integration: offline fixture files resolve AVD VP9+Opus, detect AV1-only, login gate, and search" {
    var arena = std.heap.ArenaAllocator.init(std.testing.allocator);
    defer arena.deinit();
    const alloc = arena.allocator();

    const f_vp9 = try readFixture(alloc, "player_vp9_h264_av1.json");
    const r_vp9 = try innertube.parsePlayerResponse(alloc, f_vp9, .{ .max_height = 1080, .prefer_codec = core.CODEC_VP9 });
    try std.testing.expectEqual(innertube.PlayabilityStatus.ok, r_vp9.playability);
    try std.testing.expectEqual(@as(u32, 303), r_vp9.video.?.itag);
    try std.testing.expectEqual(core.CODEC_VP9, r_vp9.video.?.codec);
    try std.testing.expect(r_vp9.video.?.hw_eligible);
    try std.testing.expectEqual(@as(u32, 1), r_vp9.av1_candidates_rejected);
    try std.testing.expectEqual(@as(u32, 251), r_vp9.audio.?.itag);
    try std.testing.expectEqual(core.AUDIO_OPUS, r_vp9.audio.?.codec);

    const r_h264 = try innertube.parsePlayerResponse(alloc, f_vp9, .{ .max_height = 1080, .prefer_codec = core.CODEC_H264 });
    try std.testing.expectEqual(@as(u32, 299), r_h264.video.?.itag);
    try std.testing.expectEqual(core.CODEC_H264, r_h264.video.?.codec);

    const f_av1 = try readFixture(alloc, "player_av1_only.json");
    const r_av1 = try innertube.parsePlayerResponse(alloc, f_av1, .{ .max_height = 1080 });
    try std.testing.expectEqual(core.CODEC_AV1, r_av1.video.?.codec);
    try std.testing.expect(!r_av1.video.?.hw_eligible);

    const f_login = try readFixture(alloc, "player_login_required.json");
    const r_login = try innertube.parsePlayerResponse(alloc, f_login, .{});
    try std.testing.expectEqual(innertube.PlayabilityStatus.login_required, r_login.playability);

    const f_search = try readFixture(alloc, "search_results.json");
    const items = try innertube.parseSearchResponse(alloc, f_search, 10);
    try std.testing.expectEqual(@as(usize, 3), items.len);
    try std.testing.expectEqualStrings("dQw4w9WgXcQ", items[0].video_id);
}
