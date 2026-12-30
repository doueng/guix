const std = @import("std");
const core = @import("playback_core_malm");

pub const VideoId = [11]u8;

pub const Target = union(enum) {
    youtube_id: VideoId,
    local_file: []const u8,
    direct_url: []const u8,
};

pub fn isValidIdChar(c: u8) bool {
    return (c >= 'a' and c <= 'z') or
        (c >= 'A' and c <= 'Z') or
        (c >= '0' and c <= '9') or
        c == '-' or c == '_';
}

pub fn isValidVideoId(s: []const u8) bool {
    if (s.len != 11) return false;
    for (s) |c| {
        if (!isValidIdChar(c)) return false;
    }
    return true;
}

fn isYoutubeHost(host_raw: []const u8) bool {
    const host = if (std.mem.indexOfScalar(u8, host_raw, ':')) |colon| host_raw[0..colon] else host_raw;
    return std.ascii.eqlIgnoreCase(host, "youtube.com") or
        std.ascii.eqlIgnoreCase(host, "www.youtube.com") or
        std.ascii.eqlIgnoreCase(host, "m.youtube.com") or
        std.ascii.eqlIgnoreCase(host, "music.youtube.com") or
        std.ascii.eqlIgnoreCase(host, "youtu.be");
}

fn copyId(slice: []const u8) ?VideoId {
    if (!isValidVideoId(slice)) return null;
    var out: VideoId = undefined;
    @memcpy(&out, slice);
    return out;
}

fn stripQueryAndFragment(s: []const u8) []const u8 {
    var end = s.len;
    if (std.mem.indexOfScalar(u8, s, '?')) |q| end = @min(end, q);
    if (std.mem.indexOfScalar(u8, s, '#')) |h| end = @min(end, h);
    if (std.mem.indexOfScalar(u8, s[0..end], '/')) |sl| end = @min(end, sl);
    return s[0..end];
}

pub fn extractVideoId(input_raw: []const u8) ?VideoId {
    const input = std.mem.trim(u8, input_raw, " \t\r\n");
    if (input.len == 0) return null;

    if (copyId(input)) |id| return id;

    const after_scheme = if (std.mem.startsWith(u8, input, "https://"))
        input["https://".len..]
    else if (std.mem.startsWith(u8, input, "http://"))
        input["http://".len..]
    else
        return null;

    const slash = std.mem.indexOfScalar(u8, after_scheme, '/') orelse return null;
    const host = after_scheme[0..slash];
    const rest = after_scheme[slash..];
    if (!isYoutubeHost(host)) return null;

    if (std.ascii.eqlIgnoreCase(host, "youtu.be") or std.ascii.startsWithIgnoreCase(host, "youtu.be:")) {
        if (rest.len < 2) return null;
        return copyId(stripQueryAndFragment(rest[1..]));
    }

    const prefixes = [_][]const u8{ "/shorts/", "/embed/", "/live/", "/v/" };
    for (prefixes) |pref| {
        if (std.mem.startsWith(u8, rest, pref)) {
            return copyId(stripQueryAndFragment(rest[pref.len..]));
        }
    }

    if (std.mem.indexOfScalar(u8, rest, '?')) |q| {
        const query_full = rest[q + 1 ..];
        const query = if (std.mem.indexOfScalar(u8, query_full, '#')) |h| query_full[0..h] else query_full;
        var it = std.mem.splitScalar(u8, query, '&');
        while (it.next()) |param| {
            if (std.mem.startsWith(u8, param, "v=")) {
                return copyId(param[2..]);
            }
        }
    }

    return null;
}

pub fn classifyTarget(input_raw: []const u8) Target {
    const input = std.mem.trim(u8, input_raw, " \t\r\n");
    if (std.mem.startsWith(u8, input, "http://") or std.mem.startsWith(u8, input, "https://")) {
        if (extractVideoId(input)) |id| return .{ .youtube_id = id };
        return .{ .direct_url = input };
    }
    // Only treat bare 11-char strings as YouTube IDs when they contain no path separator or file extension.
    if (std.mem.indexOfScalar(u8, input, '/') == null and std.mem.indexOfScalar(u8, input, '.') == null) {
        if (copyId(input)) |id| return .{ .youtube_id = id };
    }
    return .{ .local_file = input };
}

pub fn parseVideoCodec(mime: []const u8) u8 {
    if (containsAsciiIgnoreCase(mime, "vp09") or containsAsciiIgnoreCase(mime, "vp9")) return core.CODEC_VP9;
    if (containsAsciiIgnoreCase(mime, "avc1") or containsAsciiIgnoreCase(mime, "h264")) return core.CODEC_H264;
    if (containsAsciiIgnoreCase(mime, "hev1") or containsAsciiIgnoreCase(mime, "hvc1") or containsAsciiIgnoreCase(mime, "hevc")) return core.CODEC_HEVC;
    if (containsAsciiIgnoreCase(mime, "av01") or containsAsciiIgnoreCase(mime, "av1")) return core.CODEC_AV1;
    return core.CODEC_UNKNOWN;
}

pub fn parseAudioCodec(mime: []const u8) u8 {
    if (containsAsciiIgnoreCase(mime, "opus")) return core.AUDIO_OPUS;
    if (containsAsciiIgnoreCase(mime, "mp4a") or containsAsciiIgnoreCase(mime, "aac")) return core.AUDIO_AAC;
    return core.AUDIO_UNKNOWN;
}

pub fn videoCodecName(codec: u8) []const u8 {
    return switch (codec) {
        core.CODEC_VP9 => "vp9",
        core.CODEC_H264 => "h264",
        core.CODEC_HEVC => "hevc",
        core.CODEC_AV1 => "av1",
        else => "unknown",
    };
}

pub fn audioCodecName(codec: u8) []const u8 {
    return switch (codec) {
        core.AUDIO_OPUS => "opus",
        core.AUDIO_AAC => "aac",
        else => "unknown",
    };
}

pub fn parseCodecPreference(s: []const u8) ?u8 {
    if (std.ascii.eqlIgnoreCase(s, "vp9")) return core.CODEC_VP9;
    if (std.ascii.eqlIgnoreCase(s, "h264") or std.ascii.eqlIgnoreCase(s, "avc")) return core.CODEC_H264;
    if (std.ascii.eqlIgnoreCase(s, "hevc") or std.ascii.eqlIgnoreCase(s, "h265")) return core.CODEC_HEVC;
    return null;
}

fn containsAsciiIgnoreCase(haystack: []const u8, needle: []const u8) bool {
    if (needle.len == 0) return true;
    if (haystack.len < needle.len) return false;
    var i: usize = 0;
    while (i + needle.len <= haystack.len) : (i += 1) {
        if (std.ascii.eqlIgnoreCase(haystack[i .. i + needle.len], needle)) return true;
    }
    return false;
}
