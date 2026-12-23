//! Opt-in training data: with EKO_CAPTURE_DIR (or --capture-dir DIR) each
//! dictation that heard words leaves
//!
//!   DIR/wav/<UTC time>-<pid>.wav   what the recorder gave, 16 kHz mono s16
//!   DIR/manifest.jsonl             a line {audio_filepath, duration, text,
//!                                  timestamp, model}, paths relative to DIR
//!
//! the layout tools/voice/voice.bb imports. Unset, nothing is ever written.
//! Files are private to the user (0600, directories 0700): this is speech.
const std = @import("std");
const linux = std.os.linux;
const sys = @import("sys");
const limits = @import("limits.zig");
const wav = @import("wav.zig");

pub const max_dir_bytes = 3072;

/// An absolute directory path; empty is off.
pub const Dir = struct {
    buf: [max_dir_bytes]u8 = undefined,
    len: usize = 0,

    pub fn slice(d: *const Dir) []const u8 {
        return d.buf[0..d.len];
    }

    /// From a flag or environment value. A relative path is resolved here,
    /// in the client, because the session that writes was started elsewhere.
    pub fn from(path: []const u8) error{ CaptureDirTooLong, NoCwd }!Dir {
        var d: Dir = .{};
        if (path.len == 0) return d;
        if (path[0] != '/') {
            const cwd = sys.getcwd(&d.buf) catch return error.NoCwd;
            if (cwd.len == d.buf.len) return error.CaptureDirTooLong;
            d.buf[cwd.len] = '/';
            d.len = cwd.len + 1;
        }
        if (d.len + path.len > d.buf.len) return error.CaptureDirTooLong;
        @memcpy(d.buf[d.len..][0..path.len], path);
        d.len += path.len;
        return d;
    }
};

const name_bytes = 64;
/// A transcript byte takes at most six in JSON (a \u00xx escape).
var line_buf: [limits.max_text_bytes * 6 + 8192]u8 = undefined;

pub const Entry = struct {
    samples: []const i16,
    text: []const u8,
    /// Which model heard it, so clips a weak model labelled can be told apart.
    model: []const u8,
    /// When, in nanoseconds since the epoch.
    unix_ns: i128,
};

/// The clip is complete on disk before the manifest names it.
pub fn save(dir: []const u8, e: Entry) !void {
    var path: [max_dir_bytes + name_bytes + 16]u8 = undefined;
    _ = try std.fmt.bufPrint(&path, "{s}/wav\x00", .{dir});
    try makePath(path[0 .. dir.len + 4 :0]);

    var stamp_buf: [32]u8 = undefined;
    var name_buf: [name_bytes]u8 = undefined;
    const name = try std.fmt.bufPrint(&name_buf, "wav/{s}-{d}.wav", .{ timestamp(&stamp_buf, e.unix_ns, .file), linux.getpid() });
    const wav_z = try std.fmt.bufPrint(&path, "{s}/{s}\x00", .{ dir, name });
    try writeWav(wav_z[0 .. wav_z.len - 1 :0], e.samples);
    errdefer sys.unlinkZ(@ptrCast(&path)) catch {};

    const line = try manifestLine(&line_buf, name, timestamp(&stamp_buf, e.unix_ns, .json), e);
    var mpath: [max_dir_bytes + 32]u8 = undefined;
    const m = try std.fmt.bufPrint(&mpath, "{s}/manifest.jsonl\x00", .{dir});
    try appendLine(m[0 .. m.len - 1 :0], line);
}

fn makePath(path: [:0]u8) !void {
    for (1..path.len + 1) |i| {
        if (i < path.len and path[i] != '/') continue;
        const c = path.ptr[i];
        path.ptr[i] = 0;
        defer path.ptr[i] = c;
        const rc = linux.mkdir(path.ptr, 0o700);
        switch (linux.errno(rc)) {
            // Only the last mkdir has to hold: an ancestor on a read-only
            // mount may answer ROFS or ACCES rather than EXIST.
            .SUCCESS, .EXIST => {},
            else => |err| if (i == path.len) return sys.fail(err),
        }
    }
}

fn writeAll(fd: sys.fd_t, bytes: []const u8) !void {
    var n: usize = 0;
    while (n < bytes.len) n += try sys.write(fd, bytes[n..]);
}

fn writeWav(path: [:0]const u8, samples: []const i16) !void {
    const fd = try sys.openZ(path, .{ .ACCMODE = .WRONLY, .CREAT = true, .EXCL = true, .CLOEXEC = true }, 0o600);
    defer sys.close(fd);
    errdefer sys.unlinkZ(path) catch {};
    try writeAll(fd, &wav.header(samples.len));
    try writeAll(fd, std.mem.sliceAsBytes(samples));
}

/// Two dictations can end at once (a new start is allowed while the last one
/// transcribes), so the append is under a lock, and a full disk takes the
/// half-written line back.
fn appendLine(path: [:0]const u8, line: []const u8) !void {
    const fd = try sys.openZ(path, .{ .ACCMODE = .WRONLY, .CREAT = true, .APPEND = true, .CLOEXEC = true }, 0o600);
    defer sys.close(fd);
    try sys.flock(fd, 2); // LOCK_EX
    const before: u64 = @intCast((try sys.fstat(fd)).size);
    errdefer sys.ftruncate(fd, before) catch {};
    try writeAll(fd, line);
}

fn manifestLine(buf: []u8, name: []const u8, stamp: []const u8, e: Entry) ![]const u8 {
    var w: std.Io.Writer = .fixed(buf);
    try w.writeAll("{\"audio_filepath\":");
    try jsonString(&w, name);
    try w.print(",\"duration\":{d:.4},\"text\":", .{@as(f64, @floatFromInt(e.samples.len)) / limits.sample_rate});
    try jsonString(&w, e.text);
    try w.writeAll(",\"timestamp\":");
    try jsonString(&w, stamp);
    try w.writeAll(",\"model\":");
    try jsonString(&w, e.model);
    try w.writeAll("}\n");
    return w.buffered();
}

/// A JSON string of any bytes: file names and a transcript cut at
/// max_text_bytes need not be UTF-8, and one bad byte would make the whole
/// line unreadable, so each becomes U+FFFD.
fn jsonString(w: *std.Io.Writer, s: []const u8) !void {
    try w.writeByte('"');
    var i: usize = 0;
    while (i < s.len) {
        const n = std.unicode.utf8ByteSequenceLength(s[i]) catch 0;
        if (n == 0 or i + n > s.len or !std.unicode.utf8ValidateSlice(s[i..][0..n])) {
            try w.writeAll("\u{FFFD}");
            i += 1;
            continue;
        }
        switch (s[i]) {
            '"', '\\' => try w.writeAll(&.{ '\\', s[i] }),
            0...0x1f => try w.print("\\u{x:0>4}", .{s[i]}),
            else => try w.writeAll(s[i..][0..n]),
        }
        i += n;
    }
    try w.writeByte('"');
}

/// UTC: 2026-12-23T23:01:12.345Z, or without the colons in a file name.
fn timestamp(buf: *[32]u8, unix_ns: i128, style: enum { json, file }) []const u8 {
    const ms: u64 = @intCast(@divFloor(unix_ns, std.time.ns_per_ms));
    const secs: std.time.epoch.EpochSeconds = .{ .secs = ms / 1000 };
    const yd = secs.getEpochDay().calculateYearDay();
    const md = yd.calculateMonthDay();
    const ds = secs.getDaySeconds();
    const args = .{ yd.year, md.month.numeric(), md.day_index + 1, ds.getHoursIntoDay(), ds.getMinutesIntoHour(), ds.getSecondsIntoMinute(), ms % 1000 };
    return switch (style) {
        .json => std.fmt.bufPrint(buf, "{d:0>4}-{d:0>2}-{d:0>2}T{d:0>2}:{d:0>2}:{d:0>2}.{d:0>3}Z", args),
        .file => std.fmt.bufPrint(buf, "{d:0>4}{d:0>2}{d:0>2}T{d:0>2}{d:0>2}{d:0>2}.{d:0>3}Z", args),
    } catch unreachable;
}

test "a manifest line is one line of JSON that reads back as what was said" {
    const prop = @import("prop.zig");
    const Reach = enum { quote_or_backslash, control_byte, multibyte, invalid_utf8, empty, beyond_a_page };
    // One menu per kind of byte jsonString treats differently, and the
    // UTF-8 lengths with their cut-off, overlong and surrogate forms.
    const pieces = [_][]const u8{
        "word",         " ",            "\"",           "\\",       "\\u0041",
        "\n",           "\r",           "\x00",         "\x1f",     "\x7f",
        "\u{e9}",       "\u{2028}",     "\u{1f3a4}",    "\u{ffff}", "\xc3",
        "\xe2\x80",     "\xf0\x9f\x8e", "\xed\xa0\x80", "\xc0\xaf", "\xff",
    };
    const S = struct {
        var text: [32 * 1024]u8 = undefined;
        var line: [32 * 1024 * 6 + 8192]u8 = undefined;
        var arena_buf: [1 << 20]u8 = undefined;
    };
    const Line = struct { audio_filepath: []const u8, duration: f64, text: []const u8, timestamp: []const u8, model: []const u8 };

    const seed = prop.seed();
    var prng: std.Random.DefaultPrng = .init(seed);
    const r = prng.random();
    var reached: std.enums.EnumArray(Reach, usize) = .initFill(0);
    for (0..1000) |case| {
        errdefer prop.report("manifestLine", seed, case);
        // A few pieces per case, so some cases are all valid and some all bad.
        var active: [4][]const u8 = undefined;
        for (&active) |*a| a.* = pieces[r.uintLessThan(usize, pieces.len)];
        const count = switch (r.uintLessThan(u8, 10)) {
            0 => 0,
            1...6 => r.uintAtMost(usize, 12),
            7, 8 => r.uintAtMost(usize, 200),
            else => r.intRangeAtMost(usize, 4096, 5000),
        };
        var n: usize = 0;
        for (0..count) |_| {
            const p = active[r.uintLessThan(usize, active.len)];
            @memcpy(S.text[n..][0..p.len], p);
            n += p.len;
        }
        const text = S.text[0..n];
        const valid = std.unicode.utf8ValidateSlice(text);
        if (std.mem.indexOfAny(u8, text, "\"\\") != null) reached.getPtr(.quote_or_backslash).* += 1;
        if (std.mem.indexOfAny(u8, text, "\n\r\x00\x1f") != null) reached.getPtr(.control_byte).* += 1;
        if (valid and std.mem.indexOfScalar(u8, text, 0xe2) != null) reached.getPtr(.multibyte).* += 1;
        if (!valid) reached.getPtr(.invalid_utf8).* += 1;
        if (n == 0) reached.getPtr(.empty).* += 1;
        if (n > 4096) reached.getPtr(.beyond_a_page).* += 1;

        const samples = r.uintAtMost(usize, limits.max_samples);
        const line = try manifestLine(&S.line, "wav/a.wav", "t", .{ .samples = @as([*]const i16, @ptrFromInt(2))[0..samples], .text = text, .model = text, .unix_ns = 0 });
        try std.testing.expectEqual(line.len - 1, std.mem.indexOfScalar(u8, line, '\n'));
        try std.testing.expect(std.unicode.utf8ValidateSlice(line));
        var fba: std.heap.FixedBufferAllocator = .init(&S.arena_buf);
        const got = try std.json.parseFromSliceLeaky(Line, fba.allocator(), line, .{});
        try std.testing.expectApproxEqAbs(@as(f64, @floatFromInt(samples)) / 16000.0, got.duration, 0.0001);
        try std.testing.expectEqualStrings(got.text, got.model);
        if (valid) try std.testing.expectEqualStrings(text, got.text);
    }
    try prop.expectReached(Reach, reached);
}

test "a timestamp is the instant it was made from, in both styles" {
    const prop = @import("prop.zig");
    const Reach = enum { leap_day, month_end, new_year, last_ms_of_day };
    const day_ms = std.time.ms_per_day;
    const seed = prop.seed();
    var prng: std.Random.DefaultPrng = .init(seed);
    const r = prng.random();
    var reached: std.enums.EnumArray(Reach, usize) = .initFill(0);
    for (0..20_000) |case| {
        errdefer prop.report("timestamp", seed, case);
        // Any day from 1970 to 2106, half the time at one of its two ends.
        const in_day = switch (r.uintLessThan(u8, 4)) {
            0 => 0,
            1 => day_ms - 1,
            else => r.uintLessThan(u64, day_ms),
        };
        const ms = r.uintLessThan(u64, 50_000) * day_ms + in_day;
        const ns = @as(i128, ms) * std.time.ns_per_ms + r.uintLessThan(u32, std.time.ns_per_ms);

        var json_buf: [32]u8 = undefined;
        var file_buf: [32]u8 = undefined;
        const json = timestamp(&json_buf, ns, .json);
        try std.testing.expectEqual("2026-12-23T23:01:12.345Z".len, json.len);
        const field = struct {
            fn at(s: []const u8, from: usize, len: usize) !u64 {
                return std.fmt.parseInt(u64, s[from..][0..len], 10);
            }
        }.at;
        const y = try field(json, 0, 4);
        const m = try field(json, 5, 2);
        const d = try field(json, 8, 2);
        // The days since 1970 by the March-based count, which shares nothing
        // with std's walk through the years and months.
        const years = if (m <= 2) y - 1 else y;
        const month = if (m <= 2) m + 9 else m - 3;
        const days = years * 365 + years / 4 - years / 100 + years / 400 + (153 * month + 2) / 5 + d - 1 - 719_468;
        const back = ((days * 24 + try field(json, 11, 2)) * 60 + try field(json, 14, 2)) * 60_000 +
            try field(json, 17, 2) * 1000 + try field(json, 20, 3);
        try std.testing.expectEqual(ms, back);

        var plain: [32]u8 = undefined;
        var n: usize = 0;
        for (json) |c| if (c != '-' and c != ':') {
            plain[n] = c;
            n += 1;
        };
        try std.testing.expectEqualStrings(plain[0..n], timestamp(&file_buf, ns, .file));

        if (m == 2 and d == 29) reached.getPtr(.leap_day).* += 1;
        if (d == 31) reached.getPtr(.month_end).* += 1;
        if (m == 1 and d == 1) reached.getPtr(.new_year).* += 1;
        if (in_day == day_ms - 1) reached.getPtr(.last_ms_of_day).* += 1;
    }
    try prop.expectReached(Reach, reached);
}
