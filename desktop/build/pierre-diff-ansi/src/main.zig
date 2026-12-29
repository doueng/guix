//! Native Malm + Zig port of `pierre-diff-ansi`:
//! Unified git diff parser + Catppuccin Mocha sRGB blending + O(L) intraline
//! highlight spans + Z3-verified streaming syntax highlighter (zero Bun/JS/WASM
//! startup overhead: <1 ms vs ~80-150 ms).
const std = @import("std");
const diff_core = @import("malm_diff_core");
const syn = @import("malm_syntax_core");

const Rgb = diff_core.Rgb;

// Catppuccin Mocha palette matching desktop/build/pierre-diff-ansi/main.ts
const c_base = Rgb{ .r = 0x1e, .g = 0x1e, .b = 0x2e };
const c_text = Rgb{ .r = 0xcd, .g = 0xd6, .b = 0xf4 };
const c_dim = Rgb{ .r = 0x6c, .g = 0x70, .b = 0x86 };
const c_green = Rgb{ .r = 0xa6, .g = 0xe3, .b = 0xa1 };
const c_red = Rgb{ .r = 0xf3, .g = 0x8b, .b = 0xa8 };
const c_blue = Rgb{ .r = 0x89, .g = 0xb4, .b = 0xfa };
const c_mauve = Rgb{ .r = 0xcb, .g = 0xa6, .b = 0xf7 }; // keyword
const c_peach = Rgb{ .r = 0xfa, .g = 0xb3, .b = 0x87 }; // number / constant
const c_yellow = Rgb{ .r = 0xf9, .g = 0xe2, .b = 0xaf }; // type
const c_sky = Rgb{ .r = 0x89, .g = 0xdc, .b = 0xeb }; // builtin
const c_overlay = Rgb{ .r = 0x93, .g = 0x99, .b = 0xb2 }; // punct

// StaticStringMap keyword tables (O(1) lookup, inspired by @pierre/highlights)
fn kwMap(comptime words: []const []const u8) std.StaticStringMap(void) {
    comptime var kvs: [words.len]struct { []const u8 } = undefined;
    inline for (words, 0..) |w, i| kvs[i] = .{w};
    return std.StaticStringMap(void).initComptime(kvs);
}

const kw_empty = std.StaticStringMap(void).initComptime(.{});
const kw_consts = kwMap(&.{ "true", "false", "nil", "null", "None", "True", "False", "undefined", "NaN", "self" });
const kw_zig = kwMap(&.{ "const", "var", "fn", "pub", "return", "if", "else", "while", "for", "switch", "break", "continue", "try", "catch", "defer", "errdefer", "struct", "enum", "union", "error", "orelse", "and", "or", "comptime", "inline", "test", "export", "extern", "packed", "anytype", "unreachable", "noreturn" });
const kw_clj = kwMap(&.{ "def", "defn", "defn-", "defmacro", "defmulti", "defmethod", "defonce", "defstruct", "defenum", "defunion", "defarray", "defconst", "defgeneric", "deferror", "fn", "let", "let-mut", "letfn", "loop", "recur", "if", "if-let", "if-not", "if-some", "when", "when-let", "when-not", "when-some", "cond", "case", "match", "do", "doseq", "dotimes", "for", "try", "catch", "finally", "throw", "ns", "require", "import", "and", "or", "not", "->", "->>", "set!", "define", "lambda", "begin" });
const kw_c = kwMap(&.{ "int", "char", "void", "long", "short", "unsigned", "signed", "float", "double", "struct", "union", "enum", "typedef", "static", "const", "extern", "return", "if", "else", "for", "while", "do", "switch", "case", "default", "break", "continue", "goto", "sizeof", "inline" });
const kw_rust = kwMap(&.{ "as", "async", "await", "break", "const", "continue", "crate", "dyn", "else", "enum", "extern", "fn", "for", "if", "impl", "in", "let", "loop", "match", "mod", "move", "mut", "pub", "ref", "return", "static", "struct", "super", "trait", "type", "unsafe", "use", "where", "while", "Self" });
const kw_go = kwMap(&.{ "func", "package", "import", "return", "if", "else", "for", "range", "switch", "case", "default", "break", "continue", "go", "defer", "select", "chan", "map", "struct", "interface", "type", "var", "const" });
const kw_py = kwMap(&.{ "def", "class", "return", "if", "elif", "else", "while", "for", "in", "not", "and", "or", "is", "import", "from", "as", "with", "try", "except", "finally", "raise", "pass", "break", "continue", "lambda", "yield", "async", "await", "match", "case" });
const kw_js = kwMap(&.{ "function", "const", "let", "var", "return", "if", "else", "for", "while", "do", "switch", "case", "default", "break", "continue", "new", "class", "extends", "import", "export", "from", "try", "catch", "finally", "throw", "async", "await", "typeof", "instanceof", "in", "of", "yield", "this", "super", "delete", "void", "interface", "type", "enum" });
const kw_sh = kwMap(&.{ "if", "then", "else", "elif", "fi", "for", "while", "until", "do", "done", "case", "esac", "in", "function", "return", "local", "export", "set", "exit" });
const kw_nix = kwMap(&.{ "let", "in", "with", "rec", "inherit", "if", "then", "else", "assert", "import" });
const kw_quint = kwMap(&.{ "module", "import", "const", "var", "val", "def", "pure", "action", "temporal", "run", "type", "if", "else", "all", "any", "nondet", "export", "from", "as", "and", "or", "not", "iff", "implies", "match" });

fn keywordsFor(lang: syn.Lang) *const std.StaticStringMap(void) {
    return switch (lang) {
        .zig => &kw_zig,
        .clojure => &kw_clj,
        .c => &kw_c,
        .rust => &kw_rust,
        .go => &kw_go,
        .python => &kw_py,
        .js => &kw_js,
        .sh => &kw_sh,
        .nix => &kw_nix,
        .quint => &kw_quint,
        else => &kw_empty,
    };
}

fn langForPath(path: []const u8) syn.Lang {
    const slash = std.mem.lastIndexOfScalar(u8, path, '/');
    const base = if (slash) |i| path[i + 1 ..] else path;
    if (std.ascii.eqlIgnoreCase(base, "makefile") or std.ascii.eqlIgnoreCase(base, "gnumakefile")) return .make;
    const dot = std.mem.lastIndexOfScalar(u8, base, '.') orelse return .plain;
    const ext = base[dot + 1 ..];
    if (std.ascii.eqlIgnoreCase(ext, "zig") or std.ascii.eqlIgnoreCase(ext, "zon")) return .zig;
    if (std.ascii.eqlIgnoreCase(ext, "clj") or std.ascii.eqlIgnoreCase(ext, "cljc") or
        std.ascii.eqlIgnoreCase(ext, "cljs") or std.ascii.eqlIgnoreCase(ext, "bb") or
        std.ascii.eqlIgnoreCase(ext, "edn") or std.ascii.eqlIgnoreCase(ext, "scm") or
        std.ascii.eqlIgnoreCase(ext, "malm") or std.ascii.eqlIgnoreCase(ext, "el") or
        std.ascii.eqlIgnoreCase(ext, "fnl") or std.ascii.eqlIgnoreCase(ext, "kbd")) return .clojure;
    if (std.ascii.eqlIgnoreCase(ext, "c") or std.ascii.eqlIgnoreCase(ext, "h") or
        std.ascii.eqlIgnoreCase(ext, "cpp") or std.ascii.eqlIgnoreCase(ext, "hpp")) return .c;
    if (std.ascii.eqlIgnoreCase(ext, "rs")) return .rust;
    if (std.ascii.eqlIgnoreCase(ext, "go")) return .go;
    if (std.ascii.eqlIgnoreCase(ext, "py") or std.ascii.eqlIgnoreCase(ext, "bzl") or
        std.ascii.eqlIgnoreCase(ext, "bazel")) return .python;
    if (std.ascii.eqlIgnoreCase(ext, "js") or std.ascii.eqlIgnoreCase(ext, "ts") or
        std.ascii.eqlIgnoreCase(ext, "tsx") or std.ascii.eqlIgnoreCase(ext, "jsx")) return .js;
    if (std.ascii.eqlIgnoreCase(ext, "sh") or std.ascii.eqlIgnoreCase(ext, "bash") or
        std.ascii.eqlIgnoreCase(ext, "zsh") or std.ascii.eqlIgnoreCase(ext, "fish")) return .sh;
    if (std.ascii.eqlIgnoreCase(ext, "json") or std.ascii.eqlIgnoreCase(ext, "jsonl")) return .json;
    if (std.ascii.eqlIgnoreCase(ext, "toml") or std.ascii.eqlIgnoreCase(ext, "service")) return .toml;
    if (std.ascii.eqlIgnoreCase(ext, "yaml") or std.ascii.eqlIgnoreCase(ext, "yml")) return .yaml;
    if (std.ascii.eqlIgnoreCase(ext, "nix")) return .nix;
    if (std.ascii.eqlIgnoreCase(ext, "md") or std.ascii.eqlIgnoreCase(ext, "mdx")) return .markdown;
    if (std.ascii.eqlIgnoreCase(ext, "diff") or std.ascii.eqlIgnoreCase(ext, "patch")) return .diff;
    if (std.ascii.eqlIgnoreCase(ext, "qnt")) return .quint;
    return .plain;
}

fn comptimeFg(comptime c: Rgb) []const u8 {
    return std.fmt.comptimePrint("\x1b[38;2;{d};{d};{d}m", .{ c.r, c.g, c.b });
}

fn comptimeBg(comptime c: Rgb) []const u8 {
    return std.fmt.comptimePrint("\x1b[48;2;{d};{d};{d}m", .{ c.r, c.g, c.b });
}

const s_fg_text = comptimeFg(c_text);
const s_fg_dim = comptimeFg(c_dim);
const s_fg_green = comptimeFg(c_green);
const s_fg_red = comptimeFg(c_red);
const s_fg_blue = comptimeFg(c_blue);
const s_fg_mauve = comptimeFg(c_mauve);
const s_fg_peach = comptimeFg(c_peach);
const s_fg_yellow = comptimeFg(c_yellow);
const s_fg_sky = comptimeFg(c_sky);
const s_fg_overlay = comptimeFg(c_overlay);

const s_bg_add = comptimeBg(diff_core.rgb_mix(c_green, c_base, 16));
const s_bg_del = comptimeBg(diff_core.rgb_mix(c_red, c_base, 16));
const s_bg_add_hi = comptimeBg(diff_core.rgb_mix(c_green, c_base, 32));
const s_bg_del_hi = comptimeBg(diff_core.rgb_mix(c_red, c_base, 32));

fn tokenStyle(lang: syn.Lang, kind: syn.TokKind, word: []const u8) struct { fg: []const u8, italic: bool } {
    return switch (kind) {
        .comment => .{ .fg = s_fg_dim, .italic = true },
        .string => .{ .fg = s_fg_green, .italic = false },
        .number, .constant => .{ .fg = s_fg_peach, .italic = false },
        .keyword => .{ .fg = s_fg_mauve, .italic = false },
        .builtin_fn => .{ .fg = s_fg_sky, .italic = false },
        .type_, .heading => .{ .fg = s_fg_blue, .italic = false },
        .punct => .{ .fg = s_fg_overlay, .italic = false },
        .diff_add => .{ .fg = s_fg_green, .italic = false },
        .diff_del => .{ .fg = s_fg_red, .italic = false },
        .text => .{ .fg = s_fg_text, .italic = false },
        .ident => blk: {
            if (keywordsFor(lang).has(word)) break :blk .{ .fg = s_fg_mauve, .italic = false };
            if (kw_consts.has(word)) break :blk .{ .fg = s_fg_peach, .italic = false };
            if (word.len > 0 and word[0] >= 'A' and word[0] <= 'Z') break :blk .{ .fg = s_fg_yellow, .italic = false };
            break :blk .{ .fg = s_fg_text, .italic = false };
        },
    };
}

const Line = struct {
    kind: diff_core.DiffKind,
    text: []const u8,
};

const Hunk = struct {
    header: []const u8,
    lines: std.ArrayList(Line) = .empty,
};

const FilePatch = struct {
    from: []const u8,
    to: []const u8,
    status: []const u8 = "modified",
    notes: std.ArrayList([]const u8) = .empty,
    hunks: std.ArrayList(Hunk) = .empty,
};

const Segment = union(enum) {
    text: []const u8,
    file: FilePatch,
};

fn paintLine(
    out: *std.ArrayList(u8),
    a: std.mem.Allocator,
    lang: syn.Lang,
    kind: diff_core.DiffKind,
    text: []const u8,
    state: *syn.LexState,
    width: usize,
    hi_lo: usize,
    hi_hi: usize,
) !void {
    const sign: u8 = switch (kind) {
        .add => '+',
        .del => '-',
        else => ' ',
    };
    const sign_fg: []const u8 = switch (kind) {
        .add => s_fg_green,
        .del => s_fg_red,
        else => s_fg_dim,
    };
    const base_bg: []const u8 = switch (kind) {
        .add => s_bg_add,
        .del => s_bg_del,
        else => "",
    };
    const hi_bg: []const u8 = switch (kind) {
        .add => s_bg_add_hi,
        .del => s_bg_del_hi,
        else => "",
    };

    if (base_bg.len > 0) try out.appendSlice(a, base_bg);
    try out.appendSlice(a, sign_fg);
    try out.appendSlice(a, &.{ sign, ' ' });

    var used: usize = 2;
    var pos: usize = 0;
    var cur_fg: []const u8 = sign_fg;
    var cur_italic = false;
    var in_hi = false;

    while (pos < text.len) {
        const tok = syn.next_token(lang, text, pos, state.*);
        state.* = tok.next_state;
        const word = text[tok.start..tok.end];
        const tc = tokenStyle(lang, tok.kind, word);

        if (tc.fg.ptr != cur_fg.ptr) {
            try out.appendSlice(a, tc.fg);
            cur_fg = tc.fg;
        }
        if (tc.italic != cur_italic) {
            try out.appendSlice(a, if (tc.italic) "\x1b[3m" else "\x1b[23m");
            cur_italic = tc.italic;
        }

        // Emit bytes, switching background tint on intraline highlight boundaries & expanding tabs.
        var bi: usize = tok.start;
        while (bi < tok.end) : (bi += 1) {
            const want_hi = (hi_lo < hi_hi and bi >= hi_lo and bi < hi_hi);
            if (want_hi != in_hi) {
                const bg = if (want_hi) hi_bg else base_bg;
                if (bg.len > 0) try out.appendSlice(a, bg);
                in_hi = want_hi;
            }
            const ch = text[bi];
            if (ch == '\t') {
                try out.appendSlice(a, "    ");
                used += 4;
            } else {
                try out.append(a, ch);
                if ((ch & 0xc0) != 0x80) used += 1;
            }
        }
        pos = tok.end;
    }

    if (in_hi and base_bg.len > 0) try out.appendSlice(a, base_bg);
    if (used < width) {
        var pad = width - used;
        while (pad > 0) : (pad -= 1) {
            // NBSP U+00A0 (\xc2\xa0) matching Pierre's background padding
            try out.appendSlice(a, "\xc2\xa0");
        }
    }
    try out.appendSlice(a, "\x1b[0m\n");
}

pub fn formatDiff(a: std.mem.Allocator, input: []const u8, width: usize) ![]u8 {
    var segs: std.ArrayList(Segment) = .empty;
    defer {
        for (segs.items) |*s| switch (s.*) {
            .file => |*f| {
                f.notes.deinit(a);
                for (f.hunks.items) |*h| h.lines.deinit(a);
                f.hunks.deinit(a);
            },
            .text => {},
        };
        segs.deinit(a);
    }

    const trimmed = if (input.len > 0 and input[input.len - 1] == '\n') input[0 .. input.len - 1] else input;
    var cur_file_idx: ?usize = null;
    var it = std.mem.splitScalar(u8, trimmed, '\n');
    while (it.next()) |line| {
        const in_file = cur_file_idx != null;
        const in_hunk = if (cur_file_idx) |fi| segs.items[fi].file.hunks.items.len > 0 else false;
        const k = diff_core.classify_line(line, in_file, in_hunk);
        switch (k) {
            .file_hdr => {
                // "diff --git a/<from> b/<to>"
                var from: []const u8 = "";
                var to: []const u8 = "";
                if (std.mem.startsWith(u8, line, "diff --git a/")) {
                    const rest = line["diff --git a/".len..];
                    if (std.mem.indexOf(u8, rest, " b/")) |sep| {
                        from = rest[0..sep];
                        to = rest[sep + 3 ..];
                    }
                }
                try segs.append(a, .{ .file = .{ .from = from, .to = to } });
                cur_file_idx = segs.items.len - 1;
            },
            .text => try segs.append(a, .{ .text = line }),
            .hunk => {
                if (cur_file_idx) |fi| {
                    try segs.items[fi].file.hunks.append(a, .{ .header = line });
                }
            },
            .add, .del, .context => {
                if (cur_file_idx) |fi| {
                    var f = &segs.items[fi].file;
                    if (f.hunks.items.len > 0) {
                        var h = &f.hunks.items[f.hunks.items.len - 1];
                        try h.lines.append(a, .{ .kind = k, .text = if (line.len > 0) line[1..] else "" });
                    }
                }
            },
            .meta => {
                if (cur_file_idx) |fi| {
                    var f = &segs.items[fi].file;
                    if (std.mem.startsWith(u8, line, "new file")) {
                        f.status = "added";
                    } else if (std.mem.startsWith(u8, line, "deleted file")) {
                        f.status = "deleted";
                    } else if (std.mem.startsWith(u8, line, "rename from")) {
                        f.status = "renamed";
                    } else if (std.mem.startsWith(u8, line, "Binary files") or std.mem.startsWith(u8, line, "\\ No newline")) {
                        try f.notes.append(a, line);
                    }
                }
            },
        }
    }

    var out: std.ArrayList(u8) = .empty;
    errdefer out.deinit(a);
    try out.ensureTotalCapacity(a, input.len * 4 + 512);

    // Pre-build rule line once.
    var rule: std.ArrayList(u8) = .empty;
    defer rule.deinit(a);
    try rule.appendSlice(a, s_fg_dim);
    for (0..width) |_| try rule.appendSlice(a, "─");
    try rule.appendSlice(a, "\x1b[0m\n");

    for (segs.items) |*s| {
        switch (s.*) {
            .text => |ln| {
                try out.appendSlice(a, ln);
                try out.append(a, '\n');
            },
            .file => |*f| {
                try out.appendSlice(a, rule.items);
                try out.appendSlice(a, s_fg_blue);
                try out.appendSlice(a, "\x1b[1m");
                try out.appendSlice(a, f.status);
                try out.appendSlice(a, ": ");
                if (std.mem.eql(u8, f.from, f.to)) {
                    try out.appendSlice(a, f.to);
                } else {
                    try out.appendSlice(a, f.from);
                    try out.appendSlice(a, " → ");
                    try out.appendSlice(a, f.to);
                }
                try out.appendSlice(a, "\x1b[0m\n");
                try out.appendSlice(a, rule.items);

                const lang = langForPath(f.to);
                for (f.hunks.items) |*h| {
                    try out.appendSlice(a, s_fg_dim);
                    try out.appendSlice(a, h.header);
                    try out.appendSlice(a, "\x1b[0m\n");

                    var st_before: syn.LexState = .normal;
                    var st_after: syn.LexState = .normal;
                    const ls = h.lines.items;
                    var idx: usize = 0;
                    while (idx < ls.len) : (idx += 1) {
                        const ln = ls[idx];
                        // Pair single adjacent del/add lines for intraline diff bounds!
                        var hi_lo: usize = 0;
                        var hi_hi: usize = 0;
                        if (ln.kind == .del and idx + 1 < ls.len and ls[idx + 1].kind == .add) {
                            const b = diff_core.intraline_bounds(ln.text, ls[idx + 1].text);
                            hi_lo = b.a_lo;
                            hi_hi = b.a_hi;
                        } else if (ln.kind == .add and idx > 0 and ls[idx - 1].kind == .del) {
                            const b = diff_core.intraline_bounds(ls[idx - 1].text, ln.text);
                            hi_lo = b.b_lo;
                            hi_hi = b.b_hi;
                        }
                        switch (ln.kind) {
                            .del => try paintLine(&out, a, lang, .del, ln.text, &st_before, width, hi_lo, hi_hi),
                            .add => try paintLine(&out, a, lang, .add, ln.text, &st_after, width, hi_lo, hi_hi),
                            else => {
                                var dummy = st_before;
                                // Keep both before/after lex states synchronized across context lines.
                                var p: usize = 0;
                                while (p < ln.text.len) {
                                    const t = syn.next_token(lang, ln.text, p, dummy);
                                    dummy = t.next_state;
                                    p = t.end;
                                }
                                st_before = dummy;
                                try paintLine(&out, a, lang, .context, ln.text, &st_after, width, 0, 0);
                            },
                        }
                    }
                }
                for (f.notes.items) |note| {
                    try out.appendSlice(a, s_fg_dim);
                    try out.appendSlice(a, note);
                    try out.appendSlice(a, "\x1b[0m\n");
                }
            },
        }
    }
    return out.toOwnedSlice(a);
}

fn readAllFd(alloc: std.mem.Allocator, fd: i32) ![]u8 {
    var out: std.ArrayList(u8) = .empty;
    var buf: [65536]u8 = undefined;
    while (true) {
        const rc = std.os.linux.read(fd, &buf, buf.len);
        const signed: isize = @bitCast(rc);
        if (signed <= 0) break;
        try out.appendSlice(alloc, buf[0..@intCast(signed)]);
    }
    return out.toOwnedSlice(alloc);
}

fn writeAllFd(fd: i32, data: []const u8) void {
    var off: usize = 0;
    while (off < data.len) {
        const rc = std.os.linux.write(fd, data[off..].ptr, data.len - off);
        const signed: isize = @bitCast(rc);
        if (signed <= 0) break;
        off += @intCast(signed);
    }
}

pub fn main(init_: std.process.Init.Minimal) !void {
    var arena = std.heap.ArenaAllocator.init(std.heap.page_allocator);
    defer arena.deinit();
    const alloc = arena.allocator();

    var width: usize = 120;
    var args = init_.args.iterate();
    _ = args.next();
    while (args.next()) |arg| {
        if (std.mem.eql(u8, arg, "--width")) {
            if (args.next()) |wstr| {
                width = std.fmt.parseInt(usize, wstr, 10) catch 120;
            }
        }
    }

    const input = try readAllFd(alloc, 0);
    const rendered = try formatDiff(alloc, input, width);
    writeAllFd(1, rendered);
}

test "formatDiff highlights Clojure diff with truecolor ANSI and file header" {
    const sample =
        \\diff --git a/x.clj b/x.clj
        \\index 1111111..2222222
        \\--- a/x.clj
        \\+++ b/x.clj
        \\@@ -1,2 +1,2 @@
        \\ (ns x)
        \\-(def a 1)
        \\+(def a 2)
        \\
    ;
    const out = try formatDiff(std.testing.allocator, sample, 60);
    defer std.testing.allocator.free(out);
    try std.testing.expect(std.mem.indexOf(u8, out, "modified: x.clj") != null);
    try std.testing.expect(std.mem.indexOf(u8, out, "\x1b[38;2;") != null);
    try std.testing.expect(std.mem.indexOf(u8, out, "(def a 2)") == null); // tokenized with ANSI color codes between tokens!
    try std.testing.expect(std.mem.indexOf(u8, out, "def") != null);
}
