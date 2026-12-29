const std = @import("std");
const text = @import("../core/text.zig");
const Buffer = @import("../core/buffer.zig").Buffer;
const engine = @import("regex_engine");
const simd_ascii = @import("malm_simd_ascii");

const gpa = std.heap.page_allocator;
const reg_alloc = std.heap.smp_allocator;

pub fn translate(src: []const u8, out: *std.ArrayList(u8), icase: *?bool) !void {
    var very = false;
    var i: usize = 0;
    while (i < src.len) : (i += 1) {
        const ch = src[i];
        if (ch == '\\' and i + 1 < src.len) {
            i += 1;
            const n = src[i];
            switch (n) {
                'v' => very = true,
                'm', 'M' => very = false,
                'c' => icase.* = true,
                'C' => icase.* = false,
                '<' => try out.appendSlice(gpa, kw_start),
                '>' => try out.appendSlice(gpa, kw_end),
                'w' => try out.appendSlice(gpa, "[0-9A-Za-z_]"),
                'W' => try out.appendSlice(gpa, "[^0-9A-Za-z_]"),
                's' => try out.appendSlice(gpa, "[ \\t]"),
                'S' => try out.appendSlice(gpa, "[^ \\t]"),
                'd' => try out.appendSlice(gpa, "[0-9]"),
                'D' => try out.appendSlice(gpa, "[^0-9]"),
                '(', ')', '|', '+', '?', '{', '}' => if (very) {
                    try out.append(gpa, '\\');
                    try out.append(gpa, n);
                } else try out.append(gpa, n),
                '=' => try out.append(gpa, if (very) '=' else '?'),
                'n' => try out.appendSlice(gpa, "\\n"),
                't' => try out.appendSlice(gpa, "\\t"),
                'e' => try out.appendSlice(gpa, "\\x1b"),
                '_' => {
                    if (i + 1 < src.len and src[i + 1] == 's') {
                        i += 1;
                        try out.appendSlice(gpa, "\\s");
                    }
                },
                'a' => try out.appendSlice(gpa, "[A-Za-z]"),
                'l' => try out.appendSlice(gpa, "[a-z]"),
                'u' => try out.appendSlice(gpa, "[A-Z]"),
                'x' => try out.appendSlice(gpa, "[0-9A-Fa-f]"),
                'o' => try out.appendSlice(gpa, "[0-7]"),
                'h' => try out.appendSlice(gpa, "[A-Za-z_]"),
                'k', 'i', 'f', 'p' => try out.appendSlice(gpa, "\\S"),
                else => {
                    try out.append(gpa, '\\');
                    try out.append(gpa, n);
                },
            }
            continue;
        }
        if (very) {
            switch (ch) {
                '<' => try out.appendSlice(gpa, kw_start),
                '>' => try out.appendSlice(gpa, kw_end),
                '=' => try out.append(gpa, '?'),
                else => try out.append(gpa, ch),
            }
            continue;
        }
        switch (ch) {
            '(', ')', '|', '+', '?', '{', '}' => {
                try out.append(gpa, '\\');
                try out.append(gpa, ch);
            },
            '~' => try out.append(gpa, '~'),
            else => try out.append(gpa, ch),
        }
    }
}

const kw = "[\\p{L}\\p{N}_]";
const kw_start = "(?<!" ++ kw ++ ")(?=" ++ kw ++ ")";
const kw_end = "(?<=" ++ kw ++ ")(?!" ++ kw ++ ")";

pub const Regex = struct {
    prog: engine.Compiled,
    ov: []usize,
    lit_buf: [64]u8 = undefined,
    lit_len: u8 = 0,
    lit_only: bool = false,
    icase: bool = false,

    pub fn deinit(r: *Regex) void {
        reg_alloc.free(r.ov);
        r.prog.deinit(reg_alloc);
    }

    pub fn find(r: *const Regex, s: []const u8, from: usize) ?[2]usize {
        if (from > s.len) return null;
        if (r.lit_only and r.lit_len > 0) {
            const needle = r.lit_buf[0..r.lit_len];
            const rel = simd_ascii.findLiteral(s[from..], needle, r.icase) orelse return null;
            const start = from + rel;
            const end = start + needle.len;
            r.ov[0] = start;
            r.ov[1] = end;
            return .{ start, end };
        }
        var search_from = from;
        if (r.lit_len >= 2) {
            const needle = r.lit_buf[0..r.lit_len];
            const rel = simd_ascii.findLiteral(s[from..], needle, r.icase) orelse return null;
            search_from = from + rel;
        }
        const ok = r.prog.match(s, search_from, .find, r.ov, 2_000_000) catch return null;
        if (!ok) return null;
        return .{ r.ov[0], r.ov[1] };
    }

    pub fn group(r: *const Regex, g: usize) ?[2]usize {
        if (g > r.prog.groupCount()) return null;
        if (r.ov[2 * g] == engine.unset) return null;
        return .{ r.ov[2 * g], r.ov[2 * g + 1] };
    }
};

fn isRegexMeta(c: u8) bool {
    return switch (c) {
        '.', '*', '+', '?', '[', ']', '(', ')', '{', '}', '|', '^', '$', '\\' => true,
        else => false,
    };
}

/// Extract leading ASCII literal prefix from translated regex `re`.
/// Sets `lit_only = true` when the entire regex is a plain literal string
/// (no unescaped metacharacters, no alternations, no quantifiers).
fn extractLiteral(re: []const u8, out_buf: *[64]u8) struct { len: u8, only: bool } {
    // Any top-level `|` disables prefix extraction.
    var depth: usize = 0;
    var in_cls = false;
    var esc = false;
    for (re) |c| {
        if (esc) {
            esc = false;
            continue;
        }
        if (c == '\\') {
            esc = true;
            continue;
        }
        if (in_cls) {
            if (c == ']') in_cls = false;
            continue;
        }
        if (c == '[') in_cls = true else if (c == '(') depth += 1 else if (c == ')' and depth > 0) depth -= 1 else if (c == '|' and depth == 0) return .{ .len = 0, .only = false };
    }

    var len: usize = 0;
    var i: usize = 0;
    var only = true;
    while (i < re.len) {
        const c = re[i];
        var ch: u8 = 0;
        var next_i: usize = i + 1;
        if (c == '\\') {
            if (i + 1 >= re.len) {
                only = false;
                break;
            }
            const n = re[i + 1];
            // Only treat escaped punctuation/metacharacters as literal bytes (not \d, \w, \s, \b, \p, \x, etc.).
            if (!isRegexMeta(n) and n != '/') {
                only = false;
                break;
            }
            ch = n;
            next_i = i + 2;
        } else if (isRegexMeta(c)) {
            only = false;
            break;
        } else {
            ch = c;
        }
        // Only accelerate 7-bit ASCII (UTF-8 case folding for non-ASCII falls back to regex VM).
        if (ch >= 0x80) {
            only = false;
            break;
        }
        // If followed by *, ?, or {0,...}, this character is optional — stop before it!
        if (next_i < re.len and (re[next_i] == '*' or re[next_i] == '?' or re[next_i] == '{')) {
            only = false;
            break;
        }
        if (len < out_buf.len) {
            out_buf[len] = ch;
            len += 1;
        } else {
            only = false;
            break;
        }
        i = next_i;
    }
    return .{ .len = @intCast(len), .only = only and len > 0 };
}

pub fn compile(pattern: []const u8, ignorecase: bool, smartcase: bool) !Regex {
    var out: std.ArrayList(u8) = .empty;
    defer out.deinit(gpa);
    var forced: ?bool = null;
    try translate(pattern, &out, &forced);
    var icase = ignorecase;
    if (icase and smartcase) {
        for (pattern) |ch| if (ch >= 'A' and ch <= 'Z') {
            icase = false;
            break;
        };
    }
    if (forced) |f| icase = f;
    var prog = engine.Compiled.compile(reg_alloc, out.items, .{ .case_insensitive = icase }, 64, null) catch |e| switch (e) {
        error.PatternSyntax => return error.BadPattern,
        error.OutOfMemory => return error.OutOfMemory,
    };
    errdefer prog.deinit(reg_alloc);
    const ov = try reg_alloc.alloc(usize, 2 * (@as(usize, prog.groupCount()) + 1));
    @memset(ov, engine.unset);
    var lit_buf: [64]u8 = undefined;
    const lit = extractLiteral(out.items, &lit_buf);
    return .{
        .prog = prog,
        .ov = ov,
        .lit_buf = lit_buf,
        .lit_len = lit.len,
        .lit_only = lit.only,
        .icase = icase,
    };
}

pub fn lineText(b: *const Buffer, line: u64, buf: *std.ArrayList(u8)) ![]const u8 {
    const s = text.start(b, line);
    const n = text.nul(b, line);
    try buf.resize(gpa, @intCast(n - s));
    return b.read(s, buf.items);
}

pub const Match = struct { from: u64, to: u64 };

pub fn next(b: *const Buffer, r: *const Regex, pos: u64, back: bool, wrap: bool, buf: *std.ArrayList(u8)) !?Match {
    const lines = text.lines(b);
    const l0 = text.lineOf(b, pos);
    var prev: ?struct { line: u64, nul: u64 } = null;
    var k: u64 = 0;
    while (k <= lines) : (k += 1) {
        const line = if (back) (l0 + lines * 2 - k) % lines else (l0 + k) % lines;
        if (!wrap) {
            if (!back and line < l0) return null;
            if (back and line > l0) return null;
        }
        const s = if (prev) |p| (if (p.line + 1 == line) p.nul + 1 else text.start(b, line)) else text.start(b, line);
        const e = text.nul(b, line);
        prev = .{ .line = line, .nul = e };
        try buf.resize(gpa, @intCast(e - s));
        const t = b.read(s, buf.items);
        if (!back) {
            var from: usize = 0;
            if (k == 0) from = @intCast(pos - s + 1);
            if (k == lines) {
                if (r.find(t, 0)) |m| if (s + m[0] <= pos) return .{ .from = s + m[0], .to = s + m[1] };
                return null;
            }
            if (from <= t.len) if (r.find(t, from)) |m| return .{ .from = s + m[0], .to = s + m[1] };
        } else {
            const limit: u64 = if (k == 0) pos - s else if (k == lines) std.math.maxInt(u64) else std.math.maxInt(u64);
            var best: ?[2]usize = null;
            var from: usize = 0;
            while (from <= t.len) {
                const m = r.find(t, from) orelse break;
                if (m[0] >= limit) break;
                if (k == lines and s + m[0] < pos) {
                    from = m[0] + 1;
                    continue;
                }
                best = m;
                from = if (m[1] > m[0]) m[0] + 1 else m[0] + 1;
            }
            if (best) |m| return .{ .from = s + m[0], .to = s + m[1] };
        }
    }
    return null;
}

test "translate vim magic" {
    var out: std.ArrayList(u8) = .empty;
    defer out.deinit(gpa);
    var ic: ?bool = null;
    try translate("\\<foo\\(a\\|b\\)\\+(x)", &out, &ic);
    try std.testing.expectEqualStrings(kw_start ++ "foo(a|b)+\\(x\\)", out.items);
}
