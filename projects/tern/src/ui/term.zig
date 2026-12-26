const std = @import("std");
const test_seed = @import("../core/test_seed.zig");
const sys = @import("sys");
const input_wait = @import("input_wait.zig");
const posix = std.posix;
const keys = @import("../keys.zig");
const Key = keys.Key;

pub const out_max = 1 << 20;
var out_bufs: [2][out_max]u8 = undefined;
var out_lens = [2]usize{ 0, 0 };
const ask_input = "\x1b[>1u\x1b[?2004h";
const setup = "\x1b[?1049h";
var setup_due = [2]bool{ false, false };
pub var written: u64 = 0;
pub var writes = [2]u64{ 0, 0 };

var orig: ?posix.termios = null;
var orig_pair: ?posix.termios = null;
pub var resized = std.atomic.Value(bool).init(false);

pub var fd_in = [2]posix.fd_t{ posix.STDIN_FILENO, -1 };
pub var fd_out = [2]posix.fd_t{ posix.STDOUT_FILENO, -1 };
pub var out_to: u1 = 0;
pub var src: u1 = 0;
pub var focus: ?u1 = null;
var focus_event: ?u1 = null;
var focus_wanted = false;

var in_bufs: [2][64 * 1024]u8 = undefined;
var in_lens = [2]usize{ 0, 0 };
var in_buf: *[64 * 1024]u8 = &in_bufs[0];
var in_len: usize = 0;
pub var paste: std.ArrayList(u8) = .empty;

const gpa = std.heap.page_allocator;

fn onWinch(_: posix.SIG) callconv(.c) void {
    resized.store(true, .release);
    input_wait.global.ringBell();
}

fn rawOf(t: posix.termios) posix.termios {
    var raw = t;
    raw.iflag.BRKINT = false;
    raw.iflag.ICRNL = false;
    raw.iflag.INPCK = false;
    raw.iflag.ISTRIP = false;
    raw.iflag.IXON = false;
    raw.oflag.OPOST = false;
    raw.cflag.CSIZE = .CS8;
    raw.lflag.ECHO = false;
    raw.lflag.ICANON = false;
    raw.lflag.IEXTEN = false;
    raw.lflag.ISIG = false;
    raw.cc[@backingInt(posix.V.MIN)] = 0;
    raw.cc[@backingInt(posix.V.TIME)] = 0;
    return raw;
}

pub fn enter() !void {
    const t = try posix.tcgetattr(posix.STDIN_FILENO);
    orig = t;
    try posix.tcsetattr(posix.STDIN_FILENO, .FLUSH, rawOf(t));
    const act = posix.Sigaction{ .handler = .{ .handler = onWinch }, .mask = posix.sigemptyset(), .flags = 0 };
    posix.sigaction(posix.SIG.WINCH, &act, null);
    to(0);
    write(ask_input);
    flushTo(0);
    setup_due[0] = true;
}

pub fn leave() void {
    detach();
    to(0);
    setup_due[0] = false;
    write("\x1b[<u\x1b[0m\x1b[?2004l\x1b[?25h\x1b[0 q\x1b[?1049l");
    flushTo(0);
    if (orig) |t| posix.tcsetattr(posix.STDIN_FILENO, .FLUSH, t) catch {};
    orig = null;
}

pub fn attach(in: posix.fd_t, out_fd: posix.fd_t) !void {
    detach();
    const t = try posix.tcgetattr(in);
    orig_pair = t;
    try posix.tcsetattr(in, .FLUSH, rawOf(t));
    fd_in[1] = in;
    fd_out[1] = out_fd;
    in_lens[1] = 0;
    out_lens[1] = 0;
    to(1);
    write(ask_input);
    flushTo(1);
    to(0);
    wantFocus();
    setup_due[1] = true;
}

pub fn attached() bool {
    return fd_out[1] >= 0;
}

pub fn detach() void {
    if (fd_out[1] < 0) return;
    if (focus_wanted) reportFocus("\x1b[?1004l");
    focus_wanted = false;
    focus = null;
    focus_event = null;
    to(1);
    setup_due[1] = false;
    write("\x1b[<u\x1b[0m\x1b[?2004l\x1b[?25h\x1b[0 q\x1b[?1049l");
    flushTo(1);
    to(0);
    if (orig_pair) |t| posix.tcsetattr(fd_in[1], .FLUSH, t) catch {};
    orig_pair = null;
    if (fd_in[1] != fd_out[1]) _ = std.os.linux.close(fd_in[1]);
    _ = std.os.linux.close(fd_out[1]);
    fd_in[1] = -1;
    fd_out[1] = -1;
    in_lens[1] = 0;
    if (src == 1) src = 0;
}

pub fn takeFocus() ?u1 {
    defer focus_event = null;
    return focus_event;
}

pub fn wantFocus() void {
    if (focus_wanted) return;
    focus_wanted = true;
    reportFocus("\x1b[?1004h");
}

fn reportFocus(mode: []const u8) void {
    const back = out_to;
    defer to(back);
    for ([_]u1{ 0, 1 }) |t| {
        to(t);
        write(mode);
        flushTo(t);
    }
}

pub const Size = struct { rows: u16, cols: u16 };

pub fn size() Size {
    return sizeOf(0) orelse .{ .rows = 24, .cols = 80 };
}

pub fn sizeOf(t: u1) ?Size {
    if (fd_out[t] < 0) return null;
    var ws: posix.winsize = undefined;
    const rc = posix.system.ioctl(fd_out[t], posix.T.IOCGWINSZ, @intFromPtr(&ws));
    if (rc != 0 or ws.row == 0 or ws.col == 0) return null;
    return .{ .rows = ws.row, .cols = ws.col };
}

pub const CellPx = struct { w: u16, h: u16 };

pub fn cellSizeOf(t: u1) ?CellPx {
    if (fd_out[t] < 0) return null;
    var ws: posix.winsize = undefined;
    const rc = posix.system.ioctl(fd_out[t], posix.T.IOCGWINSZ, @intFromPtr(&ws));
    if (rc != 0 or ws.row == 0 or ws.col == 0 or ws.xpixel == 0 or ws.ypixel == 0) return null;
    const cw = ws.xpixel / ws.col;
    const ch = ws.ypixel / ws.row;
    if (cw < 6 or cw > 48 or ch < 10 or ch > 80) return null;
    return .{ .w = cw, .h = ch };
}

pub fn to(t: u1) void {
    out_to = t;
}

pub fn write(s: []const u8) void {
    const out = &out_bufs[out_to];
    if (out_lens[out_to] + s.len > out.len) flushTo(out_to);
    const n = @min(s.len, out.len);
    @memcpy(out[out_lens[out_to]..][0..n], s[0..n]);
    out_lens[out_to] += n;
}

pub fn writeSetup() void {
    if (!setup_due[out_to]) return;
    setup_due[out_to] = false;
    write(setup);
}

pub fn print(comptime fmt: []const u8, args: anytype) void {
    var b: [256]u8 = undefined;
    write(std.fmt.bufPrint(&b, fmt, args) catch return);
}

pub fn flush() void {
    flushTo(0);
    flushTo(1);
}

pub fn flushTo(t: u1) void {
    const fd = fd_out[t];
    const out = &out_bufs[t];
    var at: usize = 0;
    while (fd >= 0 and at < out_lens[t]) {
        const n = sys.write(fd, out[at..out_lens[t]]) catch break;
        writes[t] += 1;
        at += n;
    }
    written += at;
    out_lens[t] = 0;
}

pub fn fillFrom(t: u1) bool {
    if (fd_in[t] < 0) return false;
    if (in_lens[t] >= in_bufs[t].len) return true;
    const n = posix.read(fd_in[t], in_bufs[t][in_lens[t]..]) catch return false;
    in_lens[t] += n;
    return n > 0;
}

pub fn fill() bool {
    const a = fillFrom(0);
    const b = fillFrom(1);
    return a or b;
}

pub fn pending() bool {
    return in_lens[0] > 0 or in_lens[1] > 0;
}

fn use(t: u1) void {
    src = t;
    in_buf = &in_bufs[t];
    in_len = in_lens[t];
}

fn consume(n: usize) void {
    std.mem.copyForwards(u8, in_buf[0 .. in_len - n], in_buf[n..in_len]);
    in_len -= n;
    in_lens[src] = in_len;
}

fn csiMods(param: u32) u32 {
    // xterm: 1 + (shift 1, alt 2, ctrl 4).
    if (param < 2) return 0;
    const m = param - 1;
    var r: u32 = 0;
    if (m & 1 != 0) r |= keys.shift;
    if (m & 2 != 0) r |= keys.alt;
    if (m & 4 != 0) r |= keys.ctrl;
    return r;
}

fn tildeKey(n: u32) ?Key {
    return switch (n) {
        1, 7 => keys.home,
        2 => keys.insert,
        3 => keys.delete,
        4, 8 => keys.end,
        5 => keys.page_up,
        6 => keys.page_down,
        11...15 => keys.f1 + (n - 11),
        17...21 => keys.f1 + 5 + (n - 17),
        23, 24 => keys.f1 + 10 + (n - 23),
        else => null,
    };
}

pub fn next() Key {
    if (in_lens[0] > 0) use(0) else if (in_lens[1] > 0) use(1) else return keys.none;
    return nextHere();
}

fn nextHere() Key {
    var alt_mod: u32 = 0;
    while (in_len > 0) {
        const b = in_buf[0..in_len];
        if (b[0] != 0x1b) {
            var list: std.ArrayList(Key) = .empty;
            defer list.deinit(gpa);
            const n = if (b[0] < 0x80) 1 else @min(std.unicode.utf8ByteSequenceLength(b[0]) catch 1, b.len);
            keys.decode(b[0..n], &list, gpa) catch {};
            const first = b[0];
            consume(n);
            const k: Key = if (list.items.len == 0)
                keys.none
            else if (first == 0)
                keys.ctrlKey(' ')
            else if (first == '\n')
                keys.ctrlKey('j')
            else if (first == 0x08)
                keys.ctrlKey('h')
            else
                list.items[0];
            if (alt_mod != 0) return if (k == keys.none or k == keys.esc) keys.esc else k | alt_mod;
            return k;
        }
        if (b.len == 1) {
            consume(1);
            return keys.esc;
        }
        if (b[1] == '[') {
            const k = csi(b);
            if (alt_mod != 0) return if (k == keys.none or k == keys.esc) keys.esc else if (k == keys.paste) k else k | alt_mod;
            return k;
        }
        if (b[1] == 'O' and b.len >= 3) {
            const code = b[2];
            consume(3);
            const k: Key = switch (code) {
                'A' => keys.up,
                'B' => keys.down,
                'C' => keys.right,
                'D' => keys.left,
                'H' => keys.home,
                'F' => keys.end,
                'P'...'S' => keys.f1 + (code - 'P'),
                else => keys.none,
            };
            if (alt_mod != 0) return if (k == keys.none or k == keys.esc) keys.esc else k | alt_mod;
            return k;
        }
        consume(1);
        alt_mod = keys.alt;
    }
    return if (alt_mod != 0) keys.esc else keys.none;
}

fn csi(b: []const u8) Key {
    var i: usize = 2;
    var private = false;
    if (i < b.len and (b[i] == '?' or b[i] == '<' or b[i] == '>' or b[i] == '=')) {
        private = true;
        i += 1;
    }
    var params: [4]u32 = .{ 0, 0, 0, 0 };
    var np: usize = 0;
    var bad_params = false;
    while (i < b.len and b[i] >= 0x30 and b[i] <= 0x3F) : (i += 1) {
        if (b[i] >= '0' and b[i] <= '9') {
            params[np] = params[np] *| 10 +| (b[i] - '0');
        } else if (b[i] == ';') {
            np = @min(np + 1, 3);
        } else {
            bad_params = true;
        }
    }
    var has_inter = false;
    while (i < b.len and b[i] >= 0x20 and b[i] <= 0x2F) : (i += 1) {
        has_inter = true;
    }
    if (i >= b.len) {
        consume(b.len);
        return keys.esc;
    }
    const fin = b[i];
    if (fin < 0x40 or fin > 0x7E) {
        consume(if (fin == 0x1b) i else i + 1);
        return keys.none;
    }
    consume(i + 1);
    if (private or bad_params or has_inter) return keys.none;
    const m = csiMods(params[1]);
    const base: ?Key = switch (fin) {
        'A' => keys.up,
        'B' => keys.down,
        'C' => keys.right,
        'D' => keys.left,
        'H' => keys.home,
        'F' => keys.end,
        'Z' => keys.tab | keys.shift,
        'I' => blk: {
            focus = src;
            focus_event = src;
            break :blk null;
        },
        'O' => blk: {
            if (focus == src) focus = null;
            break :blk null;
        },
        '~' => blk: {
            if (params[0] == 200) {
                readPaste();
                break :blk keys.paste;
            }
            break :blk tildeKey(params[0]);
        },
        'u' => blk: {
            // CSI code ; mods u (Kitty keyboard protocol / fixterms).
            const code = params[0];
            if (code == 0 or code > 0x10FFFF or (code >= 0xD800 and code <= 0xDFFF)) break :blk null;
            break :blk switch (code) {
                27 => keys.esc,
                13 => keys.enter,
                9 => keys.tab,
                127 => keys.backspace,
                else => @as(Key, code),
            };
        },
        else => null,
    };
    const k = base orelse return keys.none;
    if (k == keys.paste) return k;
    return k | m;
}

pub fn fromSurfaceOf(which: u1, k: Key) Key {
    src = which;
    return k;
}

pub fn fromSurface(k: Key) Key {
    return fromSurfaceOf(0, k);
}

fn decodeAll(bytes: []const u8, a: std.mem.Allocator) ![]Key {
    use(0);
    @memcpy(in_buf[0..bytes.len], bytes);
    in_len = bytes.len;
    in_lens[0] = in_len;
    var ks: std.ArrayList(Key) = .empty;
    while (in_len > 0) try ks.append(a, next());
    return ks.toOwnedSlice(a);
}

test "a key from Tern's own surface after a key from the pair's terminal comes from terminal 0" {
    use(1);
    @memcpy(in_buf[0..1], "j");
    in_len = 1;
    in_lens[1] = 1;
    try std.testing.expectEqual(@as(Key, 'j'), next());
    try std.testing.expectEqual(@as(u1, 1), src);
    try std.testing.expectEqual(@as(Key, 'k'), fromSurface('k'));
    try std.testing.expectEqual(@as(u1, 0), src);
    use(0);
}

test "Ctrl+j (LF) is C-j and Enter (CR) is RET; Ctrl+k and C-SPC as sent, also with bytes after them" {
    const a = std.testing.allocator;
    const ks = try decodeAll("\n\r\x0b\x00\x00x", a);
    defer a.free(ks);
    try std.testing.expectEqualSlices(Key, &.{ keys.ctrlKey('j'), keys.enter, keys.ctrlKey('k'), keys.ctrlKey(' '), keys.ctrlKey(' '), 'x' }, ks);
}

test "Ctrl+h (BS) is C-h and Backspace (DEL) is DEL; Ctrl+l as sent, also with bytes after them" {
    const a = std.testing.allocator;
    const ks = try decodeAll("\x08\x7f\x0c\x08x", a);
    defer a.free(ks);
    try std.testing.expectEqualSlices(Key, &.{ keys.ctrlKey('h'), keys.backspace, keys.ctrlKey('l'), keys.ctrlKey('h'), 'x' }, ks);
}

test "Kitty CSI u disambiguates ESC from Alt+key even in a single read" {
    const a = std.testing.allocator;
    const ks = try decodeAll("\x1b[27u:\x1b[27uj\x1b[58;3u\x1b[106;3u\x1b[13u\x1b[9u\x1b[9;2u\x1b[127u", a);
    defer a.free(ks);
    try std.testing.expectEqualSlices(Key, &.{
        keys.esc,              ':',
        keys.esc,              'j',
        ':' | keys.alt,        'j' | keys.alt,
        keys.enter,            keys.tab,
        keys.tab | keys.shift, keys.backspace,
    }, ks);
}

test "property: random streams of control, UTF-8, CSI, SS3, Alt and paste sequences decode identically regardless of following bytes" {
    const a = std.testing.allocator;
    const seed = test_seed.get(0x5eed1234);
    errdefer test_seed.report(seed);
    const Token = struct { bytes: []const u8, key: Key };
    const tokens = [_]Token{
        .{ .bytes = "\n", .key = keys.ctrlKey('j') },
        .{ .bytes = "\r", .key = keys.enter },
        .{ .bytes = "\x00", .key = keys.ctrlKey(' ') },
        .{ .bytes = "\x0b", .key = keys.ctrlKey('k') },
        .{ .bytes = "\x08", .key = keys.ctrlKey('h') },
        .{ .bytes = "\x0c", .key = keys.ctrlKey('l') },
        .{ .bytes = "\x7f", .key = keys.backspace },
        .{ .bytes = "\x09", .key = keys.tab },
        .{ .bytes = "a", .key = 'a' },
        .{ .bytes = "Z", .key = 'Z' },
        .{ .bytes = " ", .key = ' ' },
        .{ .bytes = "\xc3\xa9", .key = 0xe9 },
        .{ .bytes = "\xce\xbb", .key = 0x3bb },
        .{ .bytes = "\xe2\x82\xac", .key = 0x20ac },
        .{ .bytes = "\xf0\x9f\x98\x80", .key = 0x1f600 },
        .{ .bytes = "\x1b[A", .key = keys.up },
        .{ .bytes = "\x1b[B", .key = keys.down },
        .{ .bytes = "\x1b[1;2A", .key = keys.up | keys.shift },
        .{ .bytes = "\x1b[1;5C", .key = keys.right | keys.ctrl },
        .{ .bytes = "\x1b[1;3D", .key = keys.left | keys.alt },
        .{ .bytes = "\x1b[1;7H", .key = keys.home | keys.alt | keys.ctrl },
        .{ .bytes = "\x1b[1;8F", .key = keys.end | keys.shift | keys.alt | keys.ctrl },
        .{ .bytes = "\x1b[Z", .key = keys.tab | keys.shift },
        .{ .bytes = "\x1b[1~", .key = keys.home },
        .{ .bytes = "\x1b[2~", .key = keys.insert },
        .{ .bytes = "\x1b[3~", .key = keys.delete },
        .{ .bytes = "\x1b[4~", .key = keys.end },
        .{ .bytes = "\x1b[5~", .key = keys.page_up },
        .{ .bytes = "\x1b[6~", .key = keys.page_down },
        .{ .bytes = "\x1b[7~", .key = keys.home },
        .{ .bytes = "\x1b[8~", .key = keys.end },
        .{ .bytes = "\x1b[11~", .key = keys.f1 },
        .{ .bytes = "\x1b[15~", .key = keys.f1 + 4 },
        .{ .bytes = "\x1b[17~", .key = keys.f1 + 5 },
        .{ .bytes = "\x1b[21~", .key = keys.f1 + 9 },
        .{ .bytes = "\x1b[23~", .key = keys.f1 + 10 },
        .{ .bytes = "\x1b[24~", .key = keys.f1 + 11 },
        .{ .bytes = "\x1b[3;5~", .key = keys.delete | keys.ctrl },
        .{ .bytes = "\x1b[27u", .key = keys.esc },
        .{ .bytes = "\x1b[13u", .key = keys.enter },
        .{ .bytes = "\x1b[9u", .key = keys.tab },
        .{ .bytes = "\x1b[9;2u", .key = keys.tab | keys.shift },
        .{ .bytes = "\x1b[127u", .key = keys.backspace },
        .{ .bytes = "\x1b[58;3u", .key = ':' | keys.alt },
        .{ .bytes = "\x1b[106;3u", .key = 'j' | keys.alt },
        .{ .bytes = "\x1b[106;5u", .key = 'j' | keys.ctrl },
        .{ .bytes = "\x1b[128512;2u", .key = 0x1f600 | keys.shift },
        .{ .bytes = "\x1b[200~hello\x1b[201~", .key = keys.paste },
        .{ .bytes = "\x1bOA", .key = keys.up },
        .{ .bytes = "\x1bOB", .key = keys.down },
        .{ .bytes = "\x1bOC", .key = keys.right },
        .{ .bytes = "\x1bOD", .key = keys.left },
        .{ .bytes = "\x1bOH", .key = keys.home },
        .{ .bytes = "\x1bOF", .key = keys.end },
        .{ .bytes = "\x1bOP", .key = keys.f1 },
        .{ .bytes = "\x1bOS", .key = keys.f1 + 3 },
        .{ .bytes = "\x1bj", .key = 'j' | keys.alt },
        .{ .bytes = "\x1bk", .key = 'k' | keys.alt },
    };
    var prng = std.Random.DefaultPrng.init(seed);
    const rnd = prng.random();
    const trials = test_seed.scale(200);
    for (0..trials) |_| {
        const count = rnd.intRangeAtMost(usize, 1, 35);
        var stream: std.ArrayList(u8) = .empty;
        defer stream.deinit(a);
        var expected: std.ArrayList(Key) = .empty;
        defer expected.deinit(a);
        for (0..count) |_| {
            const tok = tokens[rnd.uintLessThan(usize, tokens.len)];
            try stream.appendSlice(a, tok.bytes);
            try expected.append(a, tok.key);
        }
        const got = try decodeAll(stream.items, a);
        defer a.free(got);
        try std.testing.expectEqual(@as(usize, 0), in_len);
        try std.testing.expectEqualSlices(Key, expected.items, got);
    }
    {
        const got = try decodeAll("\x1b[200~pasted\r\xf0\x9f\x98\x80\r\n\n\r\rtext\r\x1b[201~x", a);
        defer a.free(got);
        try std.testing.expectEqualSlices(Key, &.{ keys.paste, 'x' }, got);
        try std.testing.expectEqualStrings("pasted\n\xf0\x9f\x98\x80\n\n\n\ntext\n", paste.items);
    }
    for (0..trials) |_| {
        const len = rnd.intRangeAtMost(usize, 1, 96);
        var buf: [96]u8 = undefined;
        rnd.bytes(buf[0..len]);
        if (std.mem.indexOf(u8, buf[0..len], "\x1b[200~") != null) continue;
        const got = try decodeAll(buf[0..len], a);
        defer a.free(got);
        try std.testing.expectEqual(@as(usize, 0), in_len);
    }
}

test "property: hostile CSI/SS3/UTF-8 sequences and ESC floods never leak keys or overflow stack" {
    const a = std.testing.allocator;
    const seed = test_seed.get(0xbadc0de);
    errdefer test_seed.report(seed);
    var prng = std.Random.DefaultPrng.init(seed);
    const rnd = prng.random();
    const hostile = [_][]const u8{
        "\x1b[<0;10;5M",
        "\x1b[<64;100;50m",
        "\x1b[?25h",
        "\x1b[>0;10;1c",
        "\x1b[=5;1u",
        "\x1b[0u",
        "\x1b[99999999u",
        "\x1b[55296u",
        "\x1b[1:2;5u",
        "\x1b[1 q",
    };
    const trials = test_seed.scale(200);
    for (0..trials) |_| {
        var stream: std.ArrayList(u8) = .empty;
        defer stream.deinit(a);
        const h = hostile[rnd.uintLessThan(usize, hostile.len)];
        try stream.appendSlice(a, h);
        try stream.append(a, 'z');
        const got = try decodeAll(stream.items, a);
        defer a.free(got);
        try std.testing.expectEqual(@as(usize, 0), in_len);
        try std.testing.expectEqualSlices(Key, &.{ keys.none, 'z' }, got);
    }
    for ([_][]const u8{ "\x1bO", "\x1b[", "\x1b[1;5", "\x1b[<0;10", "\xc3", "\xe2\x82", "\xf0\x9f\x98" }) |trunc| {
        const got = try decodeAll(trunc, a);
        defer a.free(got);
        try std.testing.expectEqual(@as(usize, 0), in_len);
    }
    const flood = try a.alloc(u8, in_bufs[0].len);
    defer a.free(flood);
    @memset(flood, 0x1b);
    const got_flood = try decodeAll(flood, a);
    defer a.free(got_flood);
    try std.testing.expectEqual(@as(usize, 0), in_len);
    try std.testing.expectEqualSlices(Key, &.{keys.esc}, got_flood);
}

/// Terminals send a pasted newline as CR. Returns the length after CRLF and CR become LF in place.
fn crToLf(s: []u8) usize {
    var n: usize = 0;
    var last: u8 = 0;
    for (s) |c| {
        defer last = c;
        if (c == '\n' and last == '\r') continue;
        s[n] = if (c == '\r') '\n' else c;
        n += 1;
    }
    return n;
}

fn readPaste() void {
    paste.clearRetainingCapacity();
    defer paste.shrinkRetainingCapacity(crToLf(paste.items));
    const end_seq = "\x1b[201~";
    var guard: usize = 0;
    while (guard < 1 << 20) : (guard += 1) {
        if (std.mem.indexOf(u8, in_buf[0..in_len], end_seq)) |e| {
            paste.appendSlice(gpa, in_buf[0..e]) catch {};
            consume(e + end_seq.len);
            return;
        }
        const keep = @min(in_len, end_seq.len - 1);
        paste.appendSlice(gpa, in_buf[0 .. in_len - keep]) catch {};
        consume(in_len - keep);
        var fds = [_]posix.pollfd{.{ .fd = fd_in[src], .events = posix.POLL.IN, .revents = 0 }};
        _ = posix.poll(&fds, 100) catch return;
        const t = src;
        in_lens[t] = in_len;
        if (!fillFrom(t)) return;
        in_len = in_lens[t];
    }
}
