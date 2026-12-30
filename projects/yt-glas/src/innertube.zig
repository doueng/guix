const std = @import("std");
const core = @import("playback_core_malm");
const url = @import("url.zig");

pub const SelectOpts = struct {
    max_height: u32 = 1080,
    prefer_codec: u8 = core.CODEC_VP9,
};

pub const VideoStream = struct {
    itag: u32,
    codec: u8,
    width: u32,
    height: u32,
    fps: u32,
    bitrate_kbps: u32,
    hw_eligible: bool,
    score: u32,
    url: []const u8,
    mime_type: []const u8,
};

pub const AudioStream = struct {
    itag: u32,
    codec: u8,
    bitrate_kbps: u32,
    sample_rate: u32,
    channels: u32,
    score: u32,
    url: []const u8,
    mime_type: []const u8,
};

pub const PlayabilityStatus = enum {
    ok,
    login_required,
    unplayable,
    age_restricted,
    live_offline,
    sabr_or_cipher,
    invalid_json,
    no_playable_streams,

    pub fn name(self: PlayabilityStatus) []const u8 {
        return switch (self) {
            .ok => "ok",
            .login_required => "login-required",
            .unplayable => "unplayable",
            .age_restricted => "age-restricted",
            .live_offline => "live-offline",
            .sabr_or_cipher => "sabr-or-cipher",
            .invalid_json => "invalid-json",
            .no_playable_streams => "no-playable-streams",
        };
    }
};

pub const ResolvedVideo = struct {
    video_id: []const u8 = "",
    title: []const u8 = "",
    author: []const u8 = "",
    length_seconds: u64 = 0,
    is_live: bool = false,
    playability: PlayabilityStatus = .invalid_json,
    error_reason: []const u8 = "",
    video: ?VideoStream = null,
    audio: ?AudioStream = null,
    total_video_candidates: u32 = 0,
    av1_candidates_rejected: u32 = 0,
    h264_4k_capped: u32 = 0,
    ciphered_without_url: u32 = 0,
};

pub const SearchItem = struct {
    video_id: []const u8,
    title: []const u8,
    author: []const u8,
    duration_text: []const u8,
    view_count_text: []const u8,
};

pub const PlayerClient = enum {
    android_vr,
    web,
};

pub fn buildPlayerRequestBody(alloc: std.mem.Allocator, video_id: []const u8, client: PlayerClient) ![]u8 {
    var out: std.ArrayList(u8) = .empty;
    errdefer out.deinit(alloc);
    try out.appendSlice(alloc, "{\"videoId\":\"");
    try appendJsonEscaped(alloc, &out, video_id);
    switch (client) {
        .android_vr => try out.appendSlice(alloc, "\",\"context\":{\"client\":{\"clientName\":\"ANDROID_VR\",\"clientVersion\":\"1.60.19\",\"deviceMake\":\"Oculus\",\"deviceModel\":\"Quest 3\",\"osName\":\"Android\",\"osVersion\":\"12L\",\"hl\":\"en\",\"gl\":\"US\"}},\"contentCheckOk\":true,\"racyCheckOk\":true}"),
        .web => try out.appendSlice(alloc, "\",\"context\":{\"client\":{\"clientName\":\"WEB\",\"clientVersion\":\"2.20260101.00.00\",\"hl\":\"en\",\"gl\":\"US\"}},\"contentCheckOk\":true,\"racyCheckOk\":true}"),
    }
    return out.toOwnedSlice(alloc);
}

pub fn buildSearchRequestBody(alloc: std.mem.Allocator, query: []const u8) ![]u8 {
    var out: std.ArrayList(u8) = .empty;
    errdefer out.deinit(alloc);
    try out.appendSlice(alloc, "{\"query\":\"");
    try appendJsonEscaped(alloc, &out, query);
    try out.appendSlice(alloc, "\",\"context\":{\"client\":{\"clientName\":\"WEB\",\"clientVersion\":\"2.20260101.00.00\",\"hl\":\"en\",\"gl\":\"US\"}}}");
    return out.toOwnedSlice(alloc);
}

fn jsonObj(v: std.json.Value) ?std.json.ObjectMap {
    return switch (v) {
        .object => |o| o,
        else => null,
    };
}

fn jsonArr(v: std.json.Value) ?[]const std.json.Value {
    return switch (v) {
        .array => |a| a.items,
        else => null,
    };
}

fn jsonStr(v: std.json.Value) ?[]const u8 {
    return switch (v) {
        .string => |s| s,
        else => null,
    };
}

fn jsonBool(v: std.json.Value) ?bool {
    return switch (v) {
        .bool => |b| b,
        else => null,
    };
}

fn jsonU64(v: std.json.Value) ?u64 {
    return switch (v) {
        .integer => |i| if (i >= 0) @intCast(i) else null,
        .float => |f| if (std.math.isFinite(f) and f >= 0.0 and f <= @as(f64, @floatFromInt(std.math.maxInt(u64)))) @intFromFloat(f) else null,
        .string => |s| std.fmt.parseInt(u64, s, 10) catch null,
        else => null,
    };
}

fn jsonU32(v: std.json.Value) ?u32 {
    const n = jsonU64(v) orelse return null;
    return if (n > std.math.maxInt(u32)) std.math.maxInt(u32) else @intCast(n);
}

fn field(obj: std.json.ObjectMap, key: []const u8) ?std.json.Value {
    return obj.get(key);
}

fn fieldStr(obj: std.json.ObjectMap, key: []const u8) ?[]const u8 {
    const v = obj.get(key) orelse return null;
    return jsonStr(v);
}

fn extractRunsOrSimpleText(alloc: std.mem.Allocator, v: std.json.Value) ![]const u8 {
    const obj = jsonObj(v) orelse return "";
    if (fieldStr(obj, "simpleText")) |s| return try alloc.dupe(u8, s);
    if (field(obj, "runs")) |rv| {
        if (jsonArr(rv)) |runs| {
            var buf: std.ArrayList(u8) = .empty;
            errdefer buf.deinit(alloc);
            for (runs) |item| {
                const ro = jsonObj(item) orelse continue;
                if (fieldStr(ro, "text")) |t| try buf.appendSlice(alloc, t);
            }
            return try buf.toOwnedSlice(alloc);
        }
    }
    return "";
}

fn classifyPlayability(status: []const u8, reason: []const u8) PlayabilityStatus {
    if (std.ascii.eqlIgnoreCase(status, "OK")) return .ok;
    if (std.ascii.eqlIgnoreCase(status, "LOGIN_REQUIRED")) {
        if (containsFold(reason, "age")) return .age_restricted;
        return .login_required;
    }
    if (std.ascii.eqlIgnoreCase(status, "LIVE_STREAM_OFFLINE")) return .live_offline;
    if (std.ascii.eqlIgnoreCase(status, "CONTENT_CHECK_REQUIRED")) return .age_restricted;
    return .unplayable;
}

fn containsFold(haystack: []const u8, needle: []const u8) bool {
    if (needle.len == 0) return true;
    if (haystack.len < needle.len) return false;
    var i: usize = 0;
    while (i + needle.len <= haystack.len) : (i += 1) {
        if (std.ascii.eqlIgnoreCase(haystack[i .. i + needle.len], needle)) return true;
    }
    return false;
}

fn considerFormatList(
    alloc: std.mem.Allocator,
    items: []const std.json.Value,
    opts: SelectOpts,
    res: *ResolvedVideo,
) !void {
    for (items) |entry| {
        const obj = jsonObj(entry) orelse continue;
        const mime = fieldStr(obj, "mimeType") orelse continue;
        const stream_url = fieldStr(obj, "url") orelse {
            if (field(obj, "signatureCipher") != null or field(obj, "cipher") != null) {
                res.ciphered_without_url += 1;
            }
            continue;
        };
        if (stream_url.len == 0) continue;

        const itag = if (field(obj, "itag")) |iv| (jsonU32(iv) orelse 0) else 0;
        const bitrate_bps = if (field(obj, "bitrate")) |bv| (jsonU64(bv) orelse 0) else 0;
        const bitrate_kbps: u32 = @intCast(@min(bitrate_bps / 1000, std.math.maxInt(u32)));

        if (std.mem.startsWith(u8, mime, "video/")) {
            const width = if (field(obj, "width")) |wv| (jsonU32(wv) orelse 0) else 0;
            const height = if (field(obj, "height")) |hv| (jsonU32(hv) orelse 0) else 0;
            const fps = if (field(obj, "fps")) |fv| (jsonU32(fv) orelse 30) else 30;
            const codec = url.parseVideoCodec(mime);
            const hw = core.avd_hw_eligible(codec, width, height);
            const score = core.video_stream_score(codec, width, height, fps, bitrate_kbps, opts.max_height, opts.prefer_codec);

            res.total_video_candidates += 1;
            if (codec == core.CODEC_AV1) res.av1_candidates_rejected += 1;
            if (codec == core.CODEC_H264 and !hw and width > 0 and height > 0) res.h264_4k_capped += 1;

            if (score == 0) continue;
            const better = if (res.video) |cur| score > cur.score else true;
            if (better) {
                res.video = .{
                    .itag = itag,
                    .codec = codec,
                    .width = width,
                    .height = height,
                    .fps = fps,
                    .bitrate_kbps = bitrate_kbps,
                    .hw_eligible = hw,
                    .score = score,
                    .url = try alloc.dupe(u8, stream_url),
                    .mime_type = try alloc.dupe(u8, mime),
                };
            }
        } else if (std.mem.startsWith(u8, mime, "audio/")) {
            const codec = url.parseAudioCodec(mime);
            const score = core.audio_stream_score(codec, bitrate_kbps);
            if (score == 0) continue;
            const sr = if (field(obj, "audioSampleRate")) |sv| (jsonU32(sv) orelse 48000) else 48000;
            const ch = if (field(obj, "audioChannels")) |cv| (jsonU32(cv) orelse 2) else 2;
            const better = if (res.audio) |cur| score > cur.score else true;
            if (better) {
                res.audio = .{
                    .itag = itag,
                    .codec = codec,
                    .bitrate_kbps = bitrate_kbps,
                    .sample_rate = sr,
                    .channels = ch,
                    .score = score,
                    .url = try alloc.dupe(u8, stream_url),
                    .mime_type = try alloc.dupe(u8, mime),
                };
            }
        }
    }
}

/// Parses an Innertube `/youtubei/v1/player` JSON payload into a `ResolvedVideo`.
/// All string slices in the returned struct are allocated from `alloc` (caller should use an arena).
pub fn parsePlayerResponse(alloc: std.mem.Allocator, json_bytes: []const u8, opts: SelectOpts) !ResolvedVideo {
    var res: ResolvedVideo = .{};
    const parsed = std.json.parseFromSlice(std.json.Value, alloc, json_bytes, .{
        .ignore_unknown_fields = true,
    }) catch {
        res.playability = .invalid_json;
        res.error_reason = "Malformed Innertube player JSON response";
        return res;
    };
    defer parsed.deinit();

    const root = jsonObj(parsed.value) orelse {
        res.playability = .invalid_json;
        res.error_reason = "Innertube player JSON root is not an object";
        return res;
    };

    if (field(root, "videoDetails")) |vdv| {
        if (jsonObj(vdv)) |vd| {
            if (fieldStr(vd, "videoId")) |s| res.video_id = try alloc.dupe(u8, s);
            if (fieldStr(vd, "title")) |s| res.title = try alloc.dupe(u8, s);
            if (fieldStr(vd, "author")) |s| res.author = try alloc.dupe(u8, s);
            if (field(vd, "lengthSeconds")) |lv| res.length_seconds = jsonU64(lv) orelse 0;
            if (field(vd, "isLiveContent")) |liv| res.is_live = jsonBool(liv) orelse false;
        }
    }

    if (field(root, "playabilityStatus")) |psv| {
        if (jsonObj(psv)) |ps| {
            const st = fieldStr(ps, "status") orelse "ERROR";
            const reason = fieldStr(ps, "reason") orelse "";
            res.playability = classifyPlayability(st, reason);
            if (reason.len > 0) res.error_reason = try alloc.dupe(u8, reason);
        }
    } else {
        res.playability = .invalid_json;
        res.error_reason = "Missing playabilityStatus in Innertube response";
        return res;
    }

    if (res.playability != .ok) return res;

    if (field(root, "streamingData")) |sdv| {
        if (jsonObj(sdv)) |sd| {
            if (field(sd, "adaptiveFormats")) |afv| {
                if (jsonArr(afv)) |af| try considerFormatList(alloc, af, opts, &res);
            }
            if (res.video == null) {
                if (field(sd, "formats")) |fv| {
                    if (jsonArr(fv)) |fs| try considerFormatList(alloc, fs, opts, &res);
                }
            }
        }
    }

    if (res.video == null) {
        if (res.ciphered_without_url > 0) {
            res.playability = .sabr_or_cipher;
            res.error_reason = "YouTube returned ciphered/SABR formats without direct URL; retry or use yt-play Chrome fallback";
        } else {
            res.playability = .no_playable_streams;
            res.error_reason = "No playable video streams found in streamingData";
        }
    } else if (res.video.?.codec == core.CODEC_AV1 and res.av1_candidates_rejected > 0) {
        // AV1 was actually selected because no HW-eligible stream existed; keep counter accurate.
        res.av1_candidates_rejected -= 1;
    }

    return res;
}

/// Parses an Innertube `/youtubei/v1/search` JSON payload into a slice of `SearchItem`.
pub fn parseSearchResponse(alloc: std.mem.Allocator, json_bytes: []const u8, limit: u32) ![]SearchItem {
    const parsed = std.json.parseFromSlice(std.json.Value, alloc, json_bytes, .{
        .ignore_unknown_fields = true,
    }) catch return error.InvalidJson;
    defer parsed.deinit();

    var results: std.ArrayList(SearchItem) = .empty;
    errdefer results.deinit(alloc);

    const cap = if (limit == 0) 20 else limit;
    try collectVideoRenderers(alloc, parsed.value, cap, &results, 0);
    return results.toOwnedSlice(alloc);
}

fn collectVideoRenderers(
    alloc: std.mem.Allocator,
    val: std.json.Value,
    cap: u32,
    out: *std.ArrayList(SearchItem),
    depth: u32,
) !void {
    if (out.items.len >= cap or depth > 24) return;
    switch (val) {
        .object => |obj| {
            if (obj.get("videoRenderer")) |vrv| {
                if (jsonObj(vrv)) |vr| {
                    if (fieldStr(vr, "videoId")) |vid| {
                        if (url.isValidVideoId(vid)) {
                            const title = if (field(vr, "title")) |tv| try extractRunsOrSimpleText(alloc, tv) else "";
                            const author = if (field(vr, "ownerText")) |ov|
                                try extractRunsOrSimpleText(alloc, ov)
                            else if (field(vr, "longBylineText")) |lv|
                                try extractRunsOrSimpleText(alloc, lv)
                            else
                                "";
                            const dur = if (field(vr, "lengthText")) |dv| try extractRunsOrSimpleText(alloc, dv) else "";
                            const views = if (field(vr, "viewCountText")) |vv| try extractRunsOrSimpleText(alloc, vv) else "";
                            try out.append(alloc, .{
                                .video_id = try alloc.dupe(u8, vid),
                                .title = title,
                                .author = author,
                                .duration_text = dur,
                                .view_count_text = views,
                            });
                            return;
                        }
                    }
                }
            }
            var it = obj.iterator();
            while (it.next()) |kv| {
                if (out.items.len >= cap) return;
                try collectVideoRenderers(alloc, kv.value_ptr.*, cap, out, depth + 1);
            }
        },
        .array => |arr| {
            for (arr.items) |item| {
                if (out.items.len >= cap) return;
                try collectVideoRenderers(alloc, item, cap, out, depth + 1);
            }
        },
        else => {},
    }
}

pub fn appendJsonEscaped(alloc: std.mem.Allocator, out: *std.ArrayList(u8), s: []const u8) !void {
    for (s) |c| {
        switch (c) {
            '"' => try out.appendSlice(alloc, "\\\""),
            '\\' => try out.appendSlice(alloc, "\\\\"),
            '\n' => try out.appendSlice(alloc, "\\n"),
            '\r' => try out.appendSlice(alloc, "\\r"),
            '\t' => try out.appendSlice(alloc, "\\t"),
            else => {
                if (c < 0x20) {
                    var tmp: [6]u8 = undefined;
                    const esc = std.fmt.bufPrint(&tmp, "\\u{x:0>4}", .{c}) catch unreachable;
                    try out.appendSlice(alloc, esc);
                } else {
                    try out.append(alloc, c);
                }
            },
        }
    }
}

pub fn formatResolvedJson(alloc: std.mem.Allocator, r: ResolvedVideo) ![]u8 {
    var out: std.ArrayList(u8) = .empty;
    errdefer out.deinit(alloc);

    try out.appendSlice(alloc, "{\"playability\":\"");
    try out.appendSlice(alloc, r.playability.name());
    try out.appendSlice(alloc, "\",\"video_id\":\"");
    try appendJsonEscaped(alloc, &out, r.video_id);
    try out.appendSlice(alloc, "\",\"title\":\"");
    try appendJsonEscaped(alloc, &out, r.title);
    try out.appendSlice(alloc, "\",\"author\":\"");
    try appendJsonEscaped(alloc, &out, r.author);
    try appendFmt(alloc, &out, "\",\"length_seconds\":{d},\"is_live\":{},\"error_reason\":\"", .{
        r.length_seconds, r.is_live,
    });
    try appendJsonEscaped(alloc, &out, r.error_reason);
    try appendFmt(alloc, &out, "\",\"total_video_candidates\":{d},\"av1_candidates_rejected\":{d},\"h264_4k_capped\":{d}", .{
        r.total_video_candidates, r.av1_candidates_rejected, r.h264_4k_capped,
    });
    if (r.video) |v| {
        try appendFmt(
            alloc,
            &out,
            ",\"video\":{{\"itag\":{d},\"codec\":\"{s}\",\"width\":{d},\"height\":{d},\"fps\":{d},\"bitrate_kbps\":{d},\"hw_eligible\":{},\"score\":{d},\"url\":\"",
            .{ v.itag, url.videoCodecName(v.codec), v.width, v.height, v.fps, v.bitrate_kbps, v.hw_eligible, v.score },
        );
        try appendJsonEscaped(alloc, &out, v.url);
        try out.appendSlice(alloc, "\"}");
    } else {
        try out.appendSlice(alloc, ",\"video\":null");
    }
    if (r.audio) |a| {
        try appendFmt(
            alloc,
            &out,
            ",\"audio\":{{\"itag\":{d},\"codec\":\"{s}\",\"bitrate_kbps\":{d},\"sample_rate\":{d},\"channels\":{d},\"score\":{d},\"url\":\"",
            .{ a.itag, url.audioCodecName(a.codec), a.bitrate_kbps, a.sample_rate, a.channels, a.score },
        );
        try appendJsonEscaped(alloc, &out, a.url);
        try out.appendSlice(alloc, "\"}");
    } else {
        try out.appendSlice(alloc, ",\"audio\":null");
    }
    try out.appendSlice(alloc, "}\n");
    return out.toOwnedSlice(alloc);
}

pub fn formatResolvedEdn(alloc: std.mem.Allocator, r: ResolvedVideo) ![]u8 {
    var out: std.ArrayList(u8) = .empty;
    errdefer out.deinit(alloc);

    try out.appendSlice(alloc, "{:playability :");
    try out.appendSlice(alloc, r.playability.name());
    try out.appendSlice(alloc, " :video-id \"");
    try appendJsonEscaped(alloc, &out, r.video_id);
    try out.appendSlice(alloc, "\" :title \"");
    try appendJsonEscaped(alloc, &out, r.title);
    try out.appendSlice(alloc, "\" :author \"");
    try appendJsonEscaped(alloc, &out, r.author);
    try appendFmt(alloc, &out, "\" :length-seconds {d} :av1-rejected {d} :h264-4k-capped {d}", .{
        r.length_seconds, r.av1_candidates_rejected, r.h264_4k_capped,
    });
    if (r.video) |v| {
        try appendFmt(
            alloc,
            &out,
            " :video {{:itag {d} :codec :{s} :width {d} :height {d} :fps {d} :bitrate-kbps {d} :hw-eligible {} :score {d}}}",
            .{ v.itag, url.videoCodecName(v.codec), v.width, v.height, v.fps, v.bitrate_kbps, v.hw_eligible, v.score },
        );
    }
    if (r.audio) |a| {
        try appendFmt(
            alloc,
            &out,
            " :audio {{:itag {d} :codec :{s} :bitrate-kbps {d} :sample-rate {d} :channels {d}}}",
            .{ a.itag, url.audioCodecName(a.codec), a.bitrate_kbps, a.sample_rate, a.channels },
        );
    }
    try out.appendSlice(alloc, "}\n");
    return out.toOwnedSlice(alloc);
}

pub fn formatSearchJson(alloc: std.mem.Allocator, items: []const SearchItem) ![]u8 {
    var out: std.ArrayList(u8) = .empty;
    errdefer out.deinit(alloc);
    try out.appendSlice(alloc, "[");
    for (items, 0..) |it, idx| {
        if (idx > 0) try out.appendSlice(alloc, ",");
        try out.appendSlice(alloc, "{\"video_id\":\"");
        try appendJsonEscaped(alloc, &out, it.video_id);
        try out.appendSlice(alloc, "\",\"title\":\"");
        try appendJsonEscaped(alloc, &out, it.title);
        try out.appendSlice(alloc, "\",\"author\":\"");
        try appendJsonEscaped(alloc, &out, it.author);
        try out.appendSlice(alloc, "\",\"duration\":\"");
        try appendJsonEscaped(alloc, &out, it.duration_text);
        try out.appendSlice(alloc, "\",\"views\":\"");
        try appendJsonEscaped(alloc, &out, it.view_count_text);
        try out.appendSlice(alloc, "\"}");
    }
    try out.appendSlice(alloc, "]\n");
    return out.toOwnedSlice(alloc);
}

pub fn formatSearchEdn(alloc: std.mem.Allocator, items: []const SearchItem) ![]u8 {
    var out: std.ArrayList(u8) = .empty;
    errdefer out.deinit(alloc);
    try out.appendSlice(alloc, "[");
    for (items, 0..) |it, idx| {
        if (idx > 0) try out.appendSlice(alloc, " ");
        try out.appendSlice(alloc, "{:video-id \"");
        try appendJsonEscaped(alloc, &out, it.video_id);
        try out.appendSlice(alloc, "\" :title \"");
        try appendJsonEscaped(alloc, &out, it.title);
        try out.appendSlice(alloc, "\" :author \"");
        try appendJsonEscaped(alloc, &out, it.author);
        try out.appendSlice(alloc, "\" :duration \"");
        try appendJsonEscaped(alloc, &out, it.duration_text);
        try out.appendSlice(alloc, "\"}");
    }
    try out.appendSlice(alloc, "]\n");
    return out.toOwnedSlice(alloc);
}

fn appendFmt(alloc: std.mem.Allocator, out: *std.ArrayList(u8), comptime fmt: []const u8, args: anytype) !void {
    const s = try std.fmt.allocPrint(alloc, fmt, args);
    defer alloc.free(s);
    try out.appendSlice(alloc, s);
}
