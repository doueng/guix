const std = @import("std");
const core = @import("playback_core_malm");
const url = @import("url.zig");

pub const OutputFormat = enum {
    human,
    json,
    edn,
};

pub const PlayOpts = struct {
    target: []const u8,
    fixture: ?[]const u8 = null,
    audio_file: ?[]const u8 = null,
    max_height: u32 = 1080,
    prefer_codec: u8 = core.CODEC_VP9,
    no_audio: bool = false,
    muted: bool = false,
    allow_sw: bool = false,
    fullscreen: bool = false,
    dry_run: bool = false,
};

pub const SearchOpts = struct {
    query: []const u8,
    fixture: ?[]const u8 = null,
    limit: u32 = 10,
    format: OutputFormat = .human,
};

pub const ResolveOpts = struct {
    target: []const u8,
    fixture: ?[]const u8 = null,
    max_height: u32 = 1080,
    prefer_codec: u8 = core.CODEC_VP9,
    format: OutputFormat = .human,
};

pub const BenchOpts = struct {
    clip: []const u8,
    audio_file: ?[]const u8 = null,
    fixture: ?[]const u8 = null,
    duration_sec: u32 = 0,
    max_frames: u32 = 0,
    no_audio: bool = false,
    muted: bool = true,
    allow_sw: bool = false,
    json: bool = true,
};

pub const Command = union(enum) {
    play: PlayOpts,
    search: SearchOpts,
    resolve: ResolveOpts,
    bench: BenchOpts,
    help: void,
};

pub const ParseError = error{
    MissingCommand,
    UnknownCommand,
    MissingArgument,
    UnknownFlag,
    InvalidNumber,
    InvalidCodec,
};

pub fn parseArgs(argv: []const []const u8) ParseError!Command {
    if (argv.len == 0) return error.MissingCommand;
    const sub = argv[0];
    if (std.mem.eql(u8, sub, "-h") or std.mem.eql(u8, sub, "--help") or std.mem.eql(u8, sub, "help")) {
        return .help;
    }

    const rest = argv[1..];
    if (std.mem.eql(u8, sub, "play")) return parsePlay(rest);
    if (std.mem.eql(u8, sub, "search")) return parseSearch(rest);
    if (std.mem.eql(u8, sub, "resolve")) return parseResolve(rest);
    if (std.mem.eql(u8, sub, "bench")) return parseBench(rest);
    return error.UnknownCommand;
}

fn parsePlay(args: []const []const u8) ParseError!Command {
    var opts: PlayOpts = .{ .target = "" };
    var have_target = false;
    var i: usize = 0;
    while (i < args.len) : (i += 1) {
        const a = args[i];
        if (std.mem.eql(u8, a, "-h") or std.mem.eql(u8, a, "--help")) {
            return .help;
        } else if (std.mem.eql(u8, a, "--fixture")) {
            i += 1;
            if (i >= args.len) return error.MissingArgument;
            opts.fixture = args[i];
        } else if (std.mem.eql(u8, a, "--audio-file")) {
            i += 1;
            if (i >= args.len) return error.MissingArgument;
            opts.audio_file = args[i];
        } else if (std.mem.eql(u8, a, "--max-height")) {
            i += 1;
            if (i >= args.len) return error.MissingArgument;
            opts.max_height = std.fmt.parseInt(u32, args[i], 10) catch return error.InvalidNumber;
        } else if (std.mem.eql(u8, a, "--prefer-codec")) {
            i += 1;
            if (i >= args.len) return error.MissingArgument;
            opts.prefer_codec = url.parseCodecPreference(args[i]) orelse return error.InvalidCodec;
        } else if (std.mem.eql(u8, a, "--no-audio")) {
            opts.no_audio = true;
        } else if (std.mem.eql(u8, a, "--muted")) {
            opts.muted = true;
        } else if (std.mem.eql(u8, a, "--allow-sw")) {
            opts.allow_sw = true;
        } else if (std.mem.eql(u8, a, "--fullscreen")) {
            opts.fullscreen = true;
        } else if (std.mem.eql(u8, a, "--dry-run")) {
            opts.dry_run = true;
        } else if (std.mem.startsWith(u8, a, "-")) {
            return error.UnknownFlag;
        } else if (!have_target) {
            opts.target = a;
            have_target = true;
        } else {
            return error.UnknownFlag;
        }
    }
    if (!have_target) return error.MissingArgument;
    return .{ .play = opts };
}

fn parseSearch(args: []const []const u8) ParseError!Command {
    var opts: SearchOpts = .{ .query = "" };
    var have_query = false;
    var i: usize = 0;
    while (i < args.len) : (i += 1) {
        const a = args[i];
        if (std.mem.eql(u8, a, "-h") or std.mem.eql(u8, a, "--help")) {
            return .help;
        } else if (std.mem.eql(u8, a, "--fixture")) {
            i += 1;
            if (i >= args.len) return error.MissingArgument;
            opts.fixture = args[i];
        } else if (std.mem.eql(u8, a, "--limit")) {
            i += 1;
            if (i >= args.len) return error.MissingArgument;
            opts.limit = std.fmt.parseInt(u32, args[i], 10) catch return error.InvalidNumber;
        } else if (std.mem.eql(u8, a, "--json")) {
            opts.format = .json;
        } else if (std.mem.eql(u8, a, "--edn")) {
            opts.format = .edn;
        } else if (std.mem.startsWith(u8, a, "-")) {
            return error.UnknownFlag;
        } else if (!have_query) {
            opts.query = a;
            have_query = true;
        } else {
            return error.UnknownFlag;
        }
    }
    if (!have_query) return error.MissingArgument;
    return .{ .search = opts };
}

fn parseResolve(args: []const []const u8) ParseError!Command {
    var opts: ResolveOpts = .{ .target = "" };
    var have_target = false;
    var i: usize = 0;
    while (i < args.len) : (i += 1) {
        const a = args[i];
        if (std.mem.eql(u8, a, "-h") or std.mem.eql(u8, a, "--help")) {
            return .help;
        } else if (std.mem.eql(u8, a, "--fixture")) {
            i += 1;
            if (i >= args.len) return error.MissingArgument;
            opts.fixture = args[i];
        } else if (std.mem.eql(u8, a, "--max-height")) {
            i += 1;
            if (i >= args.len) return error.MissingArgument;
            opts.max_height = std.fmt.parseInt(u32, args[i], 10) catch return error.InvalidNumber;
        } else if (std.mem.eql(u8, a, "--prefer-codec")) {
            i += 1;
            if (i >= args.len) return error.MissingArgument;
            opts.prefer_codec = url.parseCodecPreference(args[i]) orelse return error.InvalidCodec;
        } else if (std.mem.eql(u8, a, "--json")) {
            opts.format = .json;
        } else if (std.mem.eql(u8, a, "--edn")) {
            opts.format = .edn;
        } else if (std.mem.startsWith(u8, a, "-")) {
            return error.UnknownFlag;
        } else if (!have_target) {
            opts.target = a;
            have_target = true;
        } else {
            return error.UnknownFlag;
        }
    }
    if (!have_target) return error.MissingArgument;
    return .{ .resolve = opts };
}

fn parseBench(args: []const []const u8) ParseError!Command {
    var opts: BenchOpts = .{ .clip = "" };
    var have_clip = false;
    var i: usize = 0;
    while (i < args.len) : (i += 1) {
        const a = args[i];
        if (std.mem.eql(u8, a, "-h") or std.mem.eql(u8, a, "--help")) {
            return .help;
        } else if (std.mem.eql(u8, a, "--audio-file")) {
            i += 1;
            if (i >= args.len) return error.MissingArgument;
            opts.audio_file = args[i];
        } else if (std.mem.eql(u8, a, "--fixture")) {
            i += 1;
            if (i >= args.len) return error.MissingArgument;
            opts.fixture = args[i];
        } else if (std.mem.eql(u8, a, "--duration-sec")) {
            i += 1;
            if (i >= args.len) return error.MissingArgument;
            opts.duration_sec = std.fmt.parseInt(u32, args[i], 10) catch return error.InvalidNumber;
        } else if (std.mem.eql(u8, a, "--frames")) {
            i += 1;
            if (i >= args.len) return error.MissingArgument;
            opts.max_frames = std.fmt.parseInt(u32, args[i], 10) catch return error.InvalidNumber;
        } else if (std.mem.eql(u8, a, "--no-audio")) {
            opts.no_audio = true;
        } else if (std.mem.eql(u8, a, "--muted")) {
            opts.muted = true;
        } else if (std.mem.eql(u8, a, "--unmuted")) {
            opts.muted = false;
        } else if (std.mem.eql(u8, a, "--allow-sw")) {
            opts.allow_sw = true;
        } else if (std.mem.eql(u8, a, "--json")) {
            opts.json = true;
        } else if (std.mem.startsWith(u8, a, "-")) {
            return error.UnknownFlag;
        } else if (!have_clip) {
            opts.clip = a;
            have_clip = true;
        } else {
            return error.UnknownFlag;
        }
    }
    if (!have_clip) return error.MissingArgument;
    return .{ .bench = opts };
}
