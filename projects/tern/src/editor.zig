const std = @import("std");
const sys = @import("sys");
const assert = std.debug.assert;
const piece = @import("core/piece.zig");
const Buffer = @import("core/buffer.zig").Buffer;
const text = @import("core/text.zig");
const fold = @import("core/fold.zig");
const org = @import("syntax/org.zig");
const doc = @import("ui/doc.zig");

pub const bufs_max = 256;
pub const wins_max = 64;
pub const gpa = std.heap.page_allocator;

pub const Handle = packed struct(u32) {
    slot: u16,
    gen: u16,
    pub fn int(h: Handle) u32 {
        return @bitCast(h);
    }
    pub fn of(i: u32) Handle {
        return @bitCast(i);
    }
};

pub const Lang = enum { text, clojure, scheme, elisp, zig, python, go, js, sh, markdown, c, nix, json, quint, html, css, toml, yaml, org, rust };

pub fn langOf(path: []const u8) Lang {
    const base = std.fs.path.basename(path);
    const ext = std.fs.path.extension(base);
    const map = .{
        .{ ".clj", Lang.clojure }, .{ ".cljs", Lang.clojure }, .{ ".cljc", Lang.clojure }, .{ ".edn", Lang.clojure }, .{ ".bb", Lang.clojure },
        .{ ".scm", Lang.scheme },  .{ ".ss", Lang.scheme },    .{ ".el", Lang.elisp },     .{ ".zig", Lang.zig },     .{ ".py", Lang.python },
        .{ ".go", Lang.go },       .{ ".js", Lang.js },        .{ ".mjs", Lang.js },       .{ ".ts", Lang.js },       .{ ".tsx", Lang.js },
        .{ ".jsx", Lang.js },      .{ ".sh", Lang.sh },        .{ ".bash", Lang.sh },      .{ ".fish", Lang.sh },     .{ ".md", Lang.markdown },
        .{ ".c", Lang.c },         .{ ".h", Lang.c },          .{ ".nix", Lang.nix },      .{ ".json", Lang.json },   .{ ".qnt", Lang.quint },
        .{ ".html", Lang.html },   .{ ".css", Lang.css },      .{ ".toml", Lang.toml },    .{ ".yml", Lang.yaml },    .{ ".yaml", Lang.yaml },
        .{ ".org", Lang.org },     .{ ".rs", Lang.rust },
    };
    inline for (map) |m| if (std.mem.eql(u8, ext, m[0])) return m[1];
    if (std.mem.eql(u8, base, "bb.edn")) return .clojure;
    return .text;
}

const interpreters = .{
    .{ "snabb", Lang.clojure }, .{ "bb", Lang.clojure },     .{ "skal", Lang.clojure },   .{ "clojure", Lang.clojure }, .{ "clj", Lang.clojure },
    .{ "guile", Lang.scheme },  .{ "scheme", Lang.scheme },  .{ "emacs", Lang.elisp },    .{ "python", Lang.python },   .{ "pypy", Lang.python },
    .{ "sh", Lang.sh },         .{ "bash", Lang.sh },        .{ "zsh", Lang.sh },         .{ "dash", Lang.sh },         .{ "ksh", Lang.sh },
    .{ "fish", Lang.sh },       .{ "node", Lang.js },        .{ "deno", Lang.js },        .{ "bun", Lang.js },
};

pub fn langOfShebang(line: []const u8) ?Lang {
    if (!std.mem.startsWith(u8, line, "#!")) return null;
    const end = std.mem.indexOfScalar(u8, line, '\n') orelse line.len;
    var args = std.mem.tokenizeAny(u8, line[2..end], " \t\r");
    var name = std.fs.path.basename(args.next() orelse return null);
    if (std.mem.eql(u8, name, "env")) {
        name = while (args.next()) |a| {
            if (std.mem.startsWith(u8, a, "-S") and a.len > 2) break std.fs.path.basename(a[2..]);
            if (std.mem.eql(u8, a, "-u") or std.mem.eql(u8, a, "--unset") or std.mem.eql(u8, a, "-C") or std.mem.eql(u8, a, "--chdir")) {
                _ = args.next();
                continue;
            }
            if (a[0] == '-' or std.mem.indexOfScalar(u8, a, '=') != null) continue;
            break std.fs.path.basename(a);
        } else return null;
    }
    const bare = std.mem.trimEnd(u8, name, "0123456789.");
    inline for (interpreters) |m| if (std.mem.eql(u8, bare, m[0])) return m[1];
    return null;
}

pub fn sniffs(path: []const u8) bool {
    return std.fs.path.extension(std.fs.path.basename(path)).len == 0 and langOf(path) == .text;
}

pub fn langOfBuffer(path: []const u8, b: *const Buffer) Lang {
    if (!sniffs(path)) return langOf(path);
    var line: [256]u8 = undefined;
    return langOfShebang(b.read(0, line[0..@min(line.len, b.len())])) orelse .text;
}

test "shebang: env, env -S, a path, versions, arguments; else none" {
    const t = std.testing;
    try t.expectEqual(Lang.clojure, langOfShebang("#!/usr/bin/env snabb\n(ns x)").?);
    try t.expectEqual(Lang.clojure, langOfShebang("#!/usr/bin/env -S snabb --quiet").?);
    try t.expectEqual(Lang.clojure, langOfShebang("#!/usr/bin/env -Sbb").?);
    try t.expectEqual(Lang.python, langOfShebang("#!/usr/bin/env -S PYTHONPATH=. python3 -u").?);
    try t.expectEqual(Lang.python, langOfShebang("#!/usr/bin/python3.12").?);
    try t.expectEqual(Lang.sh, langOfShebang("#!/bin/sh -e").?);
    try t.expectEqual(Lang.sh, langOfShebang("#! /bin/bash\r\n").?);
    try t.expectEqual(Lang.sh, langOfShebang("#!/usr/bin/env zsh").?);
    try t.expectEqual(Lang.clojure, langOfShebang("#!/usr/bin/env skal").?);
    try t.expectEqual(Lang.clojure, langOfShebang("#!/usr/bin/env bb").?);
    try t.expectEqual(Lang.js, langOfShebang("#!/usr/bin/env node").?);
    try t.expectEqual(Lang.scheme, langOfShebang("#!/gnu/store/abc-guile-3.0.9/bin/guile3.0 \\").?);
    try t.expectEqual(Lang.sh, langOfShebang("#!/usr/bin/env -u HOME -C /tmp bash").?);
    try t.expectEqual(@as(?Lang, null), langOfShebang("#!/usr/bin/env"));
    try t.expectEqual(@as(?Lang, null), langOfShebang("#!/usr/bin/env perl"));
    try t.expectEqual(@as(?Lang, null), langOfShebang("#!"));
    try t.expectEqual(@as(?Lang, null), langOfShebang("# !/bin/sh"));
    try t.expectEqual(@as(?Lang, null), langOfShebang("(ns x)\n#!/bin/sh"));
}

test "langOfBuffer: the extension wins; with none, the first line's shebang" {
    const t = std.testing;
    var pool = piece.Pool{};
    const src = "#!/usr/bin/env snabb\n(println 1)\n";
    const b = try Buffer.initBytes(&pool, @constCast(src), false);
    defer b.deinit();
    try t.expectEqual(Lang.clojure, langOfBuffer("desktop/bin/jj-tidy", b));
    try t.expectEqual(Lang.python, langOfBuffer("x.py", b));
    try t.expectEqual(Lang.text, langOfBuffer("notes.txt", b));
    const plain = try Buffer.initBytes(&pool, @constCast("(println 1)\n"), false);
    defer plain.deinit();
    try t.expectEqual(Lang.text, langOfBuffer("README", plain));
}

pub fn isLisp(l: Lang) bool {
    return l == .clojure or l == .scheme or l == .elisp;
}

pub const BufSlot = struct {
    buf: ?*Buffer = null,
    gen: u16 = 0,
    lang: Lang = .text,
    sniff: bool = false,
    sniff_edits: u64 = 0,
    scratch: bool = false,
    name: [128]u8 = undefined,
    name_len: u8 = 0,
    diags: std.ArrayList(Diag) = .empty,
    gutter: std.ArrayList(GutterMark) = .empty,
    paints: Paints = .{},
    lex: std.ArrayList(u8) = .empty,
    lex_valid: u64 = 0,
    lex_edits: u64 = std.math.maxInt(u64),
    lex_dirty_end: u64 = 0,
    lex_can_converge: bool = false,
    last_cursor: u64 = 0,
    last_top: u64 = 0,
    last_skip: u64 = 0,
    last_anchored: bool = false,
    images: std.ArrayList(ImageMark) = .empty,
    number: ?bool = null,
    relativenumber: ?bool = null,
    hidden: std.ArrayList(fold.Range) = .empty,
    hidden_key: [2]u64 = .{ std.math.maxInt(u64), 0 },
    wrap: ?bool = null,
    status: ?bool = null,
    eob: ?bool = null,
    glass: ?bool = null,
    cursor: ?bool = null,
    echo: ?bool = null,
    cursorline: ?bool = null,
    doc: doc.Doc = .{},

    pub fn sniffAgain(s: *BufSlot) void {
        const b = s.buf orelse return;
        if (!s.sniff or s.sniff_edits == b.edits) return;
        s.sniff_edits = b.edits;
        const l = langOfBuffer(s.name[0..s.name_len], b);
        if (l == s.lang) return;
        s.lang = l;
        s.lex_valid = 0;
        s.lex_edits = std.math.maxInt(u64);
    }
};

pub const Numbers = struct { number: bool, relative: bool };

pub const ImageMark = struct { line: u32, id: u32, row: u16 };

pub const Diag = struct { line: u32, col: u32, end_line: u32, end_col: u32, severity: u8, msg: []u8 };
pub const GutterMark = struct { line: u32, kind: u8 };

pub const Paint = struct { col: u32, end: u32, rgb: u24 = 0, face: ?u8 = null, bold: bool = false };

pub const Paints = struct {
    text: std.ArrayList(u8) = .empty,
    map: std.StringHashMapUnmanaged(Paint) = .empty,
    lines: std.AutoHashMapUnmanaged(u64, struct { key: []const u8, paint: Paint }) = .empty,

    pub fn clear(p: *Paints) void {
        p.map.clearRetainingCapacity();
        p.lines.clearRetainingCapacity();
        p.text.clearRetainingCapacity();
    }

    pub fn get(p: *const Paints, l: u64, line: []const u8) ?Paint {
        if (p.lines.get(l)) |lp| if (std.mem.eql(u8, lp.key, line)) return lp.paint;
        if (p.map.count() == 0) return null;
        return p.map.get(line);
    }
};

pub const View = struct {
    lang: Lang = .org,
    wrap: ?bool = null,
    readonly: bool = true,
    glass: bool = false,
    cursor: ?bool = null,
    cursorline: ?bool = null,
    cursor_line: ?u64 = null,
    reset_top: bool = false,
};

pub const Window = struct {
    used: bool = false,
    gen: u16 = 0,
    buf: Handle = .{ .slot = 0, .gen = 0 },
    cursor: u64 = 0,
    curswant: u64 = 0,
    top: u64 = 0,
    left: u64 = 0,
    top_skip: u64 = 0,
    skip_line: u64 = 0,
    vwant: u64 = 0,
    vwant_at: u64 = std.math.maxInt(u64),
    cell_y: u16 = 0,
    cell_x: u16 = 0,
    x: u16 = 0,
    y: u16 = 0,
    w: u16 = 80,
    h: u16 = 24,
    jumps: [100]Jump = undefined,
    jump_n: u8 = 0,
    jump_at: u8 = 0,
    alt_buf: ?Handle = null,
    anchored: bool = false,
    layout_key: u64 = 0,
    text_key: u64 = 0,
};

pub const Jump = struct { buf: Handle, pos: u64 };

pub const Split = enum { leaf, rows, cols };
pub const LayoutNode = struct {
    kind: Split = .leaf,
    win: u16 = 0,
    a: u16 = 0,
    b: u16 = 0,
    parent: u16 = none16,
    used: bool = false,
    fixed: u16 = 0,
    fixed_top: bool = false,
};
pub const none16 = std.math.maxInt(u16);

pub const RegKind = enum { char, line, block };
pub const Reg = struct {
    kind: RegKind = .char,
    text: []u8 = &.{},
    width: u64 = 0,
};

pub const Options = struct {
    number: bool = false,
    relativenumber: bool = false,
    ignorecase: bool = true,
    smartcase: bool = true,
    hlsearch: bool = true,
    incsearch: bool = true,
    expandtab: bool = true,
    shiftwidth: u8 = 2,
    tabstop: u8 = 8,
    autoindent: bool = true,
    scrolloff: u8 = 3,
    cursorline: bool = true,
    list: bool = false,
    parinfer: bool = true,
    clipboard: bool = false,
    wrapscan: bool = true,
    signcolumn: bool = true,
    wrap: bool = false,
    status: bool = true,
    eob: bool = true,
    glass: bool = false,
    cursor: bool = true,
    echo: bool = true,
};

pub const Popup = struct {
    title: []u8 = &.{},
    lines: std.ArrayList([]u8) = .empty,
    paints: std.ArrayList(?Paint) = .empty,
    selected: i32 = -1,
    at_cursor: bool = false,
    visible: bool = false,
    top: u32 = 0,

    pub fn room(p: *const Popup, rows: u16) u16 {
        const r: u16 = @max(1, rows -| 6);
        return if (p.at_cursor) @min(r, 10) else r;
    }
};

pub const Editor = struct {
    pool: piece.Pool = .{},
    bufs: [bufs_max]BufSlot = @splat(.{}),
    wins: [wins_max]Window = @splat(.{}),
    layout: [wins_max * 2]LayoutNode = @splat(.{}),
    layout_root: u16 = 0,
    cur: u16 = 0,
    regs: [64]Reg = @splat(.{}),
    opts: Options = .{},
    msg: [512]u8 = undefined,
    msg_len: usize = 0,
    msg_error: bool = false,
    msg_gen: u64 = 0,
    msg_sticky: bool = false,
    quit: bool = false,
    rows: u16 = 24,
    cols: u16 = 80,
    pair_split: u16 = 0,
    popup: Popup = .{},
    status_extra: [128]u8 = undefined,
    status_extra_len: usize = 0,
    search: [256]u8 = undefined,
    search_len: usize = 0,
    search_back: bool = false,
    hl_off: bool = false,
    queue: std.ArrayList(QKey) = .empty,
    queue_at: usize = 0,
    request: std.ArrayList(u8) = .empty,
    has_request: bool = false,
    cwd: [std.fs.max_path_bytes]u8 = undefined,
    cwd_len: usize = 0,

    pub const QKey = struct { key: u32, dot: bool };

    pub fn init(ed: *Editor) !void {
        ed.layout[0] = .{ .kind = .leaf, .win = 0, .used = true };
        ed.layout_root = 0;
        ed.wins[0] = .{ .used = true };
        ed.cur = 0;
        const sc = try ed.scratch("*scratch*", "");
        ed.wins[0].buf = sc;
        if (sys.getcwd(&ed.cwd)) |c| ed.cwd_len = c.len else |_| {}
    }

    pub fn message(ed: *Editor, comptime fmt: []const u8, args: anytype) void {
        const s = std.fmt.bufPrint(&ed.msg, fmt, args) catch ed.msg[0..];
        ed.msg_len = s.len;
        ed.msg_error = false;
        ed.msg_sticky = false;
        ed.msg_gen +%= 1;
    }

    pub fn prompt(ed: *Editor, comptime fmt: []const u8, args: anytype) void {
        ed.message(fmt, args);
        ed.msg_sticky = true;
    }

    pub fn errorMsg(ed: *Editor, comptime fmt: []const u8, args: anytype) void {
        ed.message(fmt, args);
        ed.msg_error = true;
    }

    fn freeBufSlot(ed: *Editor) !u16 {
        for (ed.bufs[1..], 1..) |*s, i| if (s.buf == null) return @intCast(i);
        return error.TooManyBuffers;
    }

    pub fn addBuffer(ed: *Editor, b: *Buffer, name: []const u8, scratch_: bool) !Handle {
        const i = try ed.freeBufSlot();
        const s = &ed.bufs[i];
        s.buf = b;
        s.gen +%= 1;
        if (s.gen == 0) s.gen = 1;
        s.scratch = scratch_;
        s.lang = langOfBuffer(name, b);
        s.sniff = sniffs(name);
        s.sniff_edits = b.edits;
        const n = @min(name.len, s.name.len);
        @memcpy(s.name[0..n], name[0..n]);
        s.name_len = @intCast(n);
        s.lex.clearRetainingCapacity();
        s.lex_valid = 0;
        s.lex_edits = std.math.maxInt(u64);
        s.diags.clearRetainingCapacity();
        s.gutter.clearRetainingCapacity();
        s.paints.clear();
        s.doc.clear();
        s.last_cursor = 0;
        s.last_top = 0;
        s.last_skip = 0;
        s.number = null;
        s.relativenumber = null;
        s.wrap = null;
        s.status = null;
        s.eob = null;
        s.glass = null;
        s.cursor = null;
        s.echo = null;
        s.cursorline = null;
        return .{ .slot = i, .gen = s.gen };
    }

    pub fn scratch(ed: *Editor, name: []const u8, contents: []const u8) !Handle {
        const bytes = try gpa.dupe(u8, contents);
        const b = try Buffer.initBytes(&ed.pool, bytes, bytes.len > 0);
        return ed.addBuffer(b, name, true);
    }

    /// Creates the scratch view NAME or replaces its text, in place: the
    /// current window and every other view stay as they are.
    pub fn replaceView(ed: *Editor, name: []const u8, contents: []const u8, view: View) !Handle {
        var hs: [bufs_max]Handle = undefined;
        const h = for (ed.bufferList(&hs)) |h| {
            if (std.mem.eql(u8, ed.bufName(h), name)) break h;
        } else try ed.scratch(name, contents);
        const s = ed.slot(h).?;
        const b = s.buf.?;
        if (!b.eql(contents)) {
            b.readonly = false;
            try b.delete(0, b.len());
            try b.insert(0, contents);
            try b.forgetHistory();
        }
        b.readonly = view.readonly;
        if (s.lang != view.lang) {
            s.lang = view.lang;
            s.lex_valid = 0;
            s.lex_edits = std.math.maxInt(u64);
        }
        s.sniff = false;
        s.wrap = view.wrap;
        if (view.glass) {
            s.glass = true;
            s.status = false;
            s.eob = false;
            s.echo = false;
        }
        s.cursor = view.cursor;
        s.cursorline = view.cursorline;
        const at = if (view.cursor_line) |l| text.start(b, @min(l, text.lastLine(b))) else null;
        s.last_cursor = at orelse @min(s.last_cursor, b.len());
        if (view.reset_top) {
            s.last_top = 0;
            s.last_skip = 0;
        }
        for (&ed.wins) |*w| {
            if (!w.used or w.buf.int() != h.int()) continue;
            w.cursor = at orelse @min(w.cursor, b.len());
            if (view.reset_top) {
                w.top = 0;
                w.top_skip = 0;
            }
        }
        return h;
    }

    pub fn slot(ed: *Editor, h: Handle) ?*BufSlot {
        if (h.slot == 0 or h.slot >= bufs_max) return null;
        const s = &ed.bufs[h.slot];
        if (s.buf == null or s.gen != h.gen) return null;
        return s;
    }

    pub fn buffer(ed: *Editor, h: Handle) ?*Buffer {
        return (ed.slot(h) orelse return null).buf;
    }

    pub fn bufName(ed: *Editor, h: Handle) []const u8 {
        const s = ed.slot(h) orelse return "";
        return s.name[0..s.name_len];
    }

    pub fn visit(ed: *Editor, path: []const u8) !Handle {
        var abs_buf: [std.fs.max_path_bytes]u8 = undefined;
        const abs = ed.absolute(&abs_buf, path);
        for (ed.bufs[1..], 1..) |*s, i| {
            if (s.buf) |b| if (b.path) |p| if (std.mem.eql(u8, p, abs)) return .{ .slot = @intCast(i), .gen = s.gen };
        }
        const b = try Buffer.open(&ed.pool, abs);
        return ed.addBuffer(b, ed.relative(abs), false);
    }

    pub fn absolute(ed: *Editor, out: []u8, path: []const u8) []const u8 {
        if (path.len > 0 and path[0] == '/') return path;
        if (path.len > 1 and path[0] == '~' and path[1] == '/') {
            const home = sys.getenv("HOME") orelse "/";
            return std.fmt.bufPrint(out, "{s}{s}", .{ home, path[1..] }) catch path;
        }
        const r = std.fmt.bufPrint(out, "{s}/{s}", .{ ed.cwd[0..ed.cwd_len], path }) catch return path;
        return r;
    }

    pub fn relative(ed: *Editor, abs: []const u8) []const u8 {
        const c = ed.cwd[0..ed.cwd_len];
        if (c.len > 0 and abs.len > c.len + 1 and std.mem.startsWith(u8, abs, c) and abs[c.len] == '/') return abs[c.len + 1 ..];
        return abs;
    }

    pub fn closeBuffer(ed: *Editor, h: Handle) !void {
        const s = ed.slot(h) orelse return error.StaleHandle;
        const b = s.buf.?;
        s.buf = null;
        s.gen +%= 1;
        s.images.clearRetainingCapacity();
        s.paints.clear();
        s.doc.clear();
        s.hidden.clearRetainingCapacity();
        s.hidden_key = .{ std.math.maxInt(u64), 0 };
        b.deinit();
        for (&ed.wins) |*w| {
            if (!w.used or w.buf.int() != h.int()) continue;
            w.buf = ed.anyBuffer() orelse try ed.scratch("*scratch*", "");
            w.cursor = 0;
            w.top = 0;
        }
    }

    pub fn anyBuffer(ed: *Editor) ?Handle {
        for (ed.bufs[1..], 1..) |*s, i| if (s.buf != null) return .{ .slot = @intCast(i), .gen = s.gen };
        return null;
    }

    pub fn bufferList(ed: *Editor, out: []Handle) []Handle {
        var n: usize = 0;
        for (ed.bufs[1..], 1..) |*s, i| {
            if (s.buf == null or n >= out.len) continue;
            out[n] = .{ .slot = @intCast(i), .gen = s.gen };
            n += 1;
        }
        return out[0..n];
    }

    pub fn win(ed: *Editor) *Window {
        return &ed.wins[ed.cur];
    }

    pub fn numbers(ed: *const Editor, s: *const BufSlot) Numbers {
        return .{ .number = s.number orelse ed.opts.number, .relative = s.relativenumber orelse ed.opts.relativenumber };
    }

    pub fn wraps(ed: *const Editor, s: *const BufSlot) bool {
        return s.wrap orelse ed.opts.wrap;
    }

    pub fn local(ed: *const Editor, s: *const BufSlot, comptime name: []const u8) bool {
        return @field(s, name) orelse @field(ed.opts, name);
    }

    pub fn textRows(ed: *Editor, w: *const Window) u16 {
        const s = ed.slot(w.buf) orelse return w.h -| 1;
        return if (ed.local(s, "status")) w.h -| 1 else w.h;
    }

    pub fn numberWidth(ed: *const Editor, s: *const BufSlot) u16 {
        const n = ed.numbers(s);
        if (!n.number and !n.relative) return 0;
        const b = s.buf orelse return 0;
        var d: u16 = 1;
        var x = text.lines(b);
        while (x >= 10) : (x /= 10) d += 1;
        return @max(3, d) + 1;
    }
    pub fn signWidth(ed: *const Editor) u16 {
        return if (ed.opts.signcolumn) 2 else 0;
    }
    pub fn gutter(ed: *const Editor, s: *const BufSlot) u16 {
        return ed.numberWidth(s) + ed.signWidth();
    }

    pub fn curBuf(ed: *Editor) *Buffer {
        const w = ed.win();
        if (ed.buffer(w.buf)) |b| return b;
        w.buf = ed.anyBuffer() orelse (ed.scratch("*scratch*", "") catch unreachable);
        w.cursor = 0;
        return ed.buffer(w.buf).?;
    }

    pub fn hidden(ed: *Editor, h: Handle) []const fold.Range {
        const s = ed.slot(h) orelse return &.{};
        const b = s.buf orelse return &.{};
        if (b.folds.items.len == 0) return &.{};
        if (s.hidden_key[0] == b.edits and s.hidden_key[1] == b.fold_gen) return s.hidden.items;
        s.hidden.clearRetainingCapacity();
        for (b.folds.items) |f| {
            const l = text.lineOf(b, @min(f.pos, b.len()));
            if (org.foldRange(b, l, @fromBackingInt(@intCast(f.kind)))) |r| s.hidden.append(gpa, r) catch break;
        }
        fold.normalize(&s.hidden);
        s.hidden_key = .{ b.edits, b.fold_gen };
        return s.hidden.items;
    }

    pub fn foldClose(ed: *Editor, h: Handle, l: u64, kind: org.FoldKind) !bool {
        const b = ed.buffer(h) orelse return false;
        if (l > text.lastLine(b)) return false;
        _ = ed.foldOpen(h, l);
        if (org.foldRange(b, l, kind) == null) return false;
        try b.folds.append(gpa, .{ .pos = text.start(b, l), .kind = @backingInt(kind) });
        b.fold_gen += 1;
        return true;
    }

    pub fn foldOpen(ed: *Editor, h: Handle, l: u64) bool {
        const b = ed.buffer(h) orelse return false;
        var kept: usize = 0;
        for (b.folds.items) |f| {
            if (text.lineOf(b, @min(f.pos, b.len())) == l) continue;
            b.folds.items[kept] = f;
            kept += 1;
        }
        const any = kept != b.folds.items.len;
        b.folds.shrinkRetainingCapacity(kept);
        if (any) b.fold_gen += 1;
        return any;
    }

    pub fn foldReveal(ed: *Editor, h: Handle, l: u64) void {
        const b = ed.buffer(h) orelse return;
        if (fold.at(ed.hidden(h), l) == null) return;
        var kept: usize = 0;
        for (b.folds.items) |f| {
            const fl = text.lineOf(b, @min(f.pos, b.len()));
            if (org.foldRange(b, fl, @fromBackingInt(@intCast(f.kind)))) |r| if (r.a <= l and l <= r.z) continue;
            b.folds.items[kept] = f;
            kept += 1;
        }
        if (kept != b.folds.items.len) b.fold_gen += 1;
        b.folds.shrinkRetainingCapacity(kept);
    }

    pub fn foldClear(ed: *Editor, h: Handle) void {
        const b = ed.buffer(h) orelse return;
        if (b.folds.items.len > 0) b.fold_gen += 1;
        b.folds.clearRetainingCapacity();
    }

    pub fn curSlot(ed: *Editor) *BufSlot {
        _ = ed.curBuf();
        return ed.slot(ed.win().buf).?;
    }

    pub fn show(ed: *Editor, h: Handle) void {
        const w = ed.win();
        if (w.buf.int() == h.int()) return;
        if (ed.slot(w.buf)) |s| {
            s.last_cursor = w.cursor;
            s.last_top = w.top;
            s.last_skip = if (w.skip_line == w.top) w.top_skip else 0;
            s.last_anchored = w.anchored;
        }
        w.alt_buf = w.buf;
        w.buf = h;
        const s = ed.slot(h).?;
        w.cursor = @min(s.last_cursor, s.buf.?.len());
        w.top = @min(s.last_top, text.lastLine(s.buf.?));
        w.skip_line = w.top;
        w.top_skip = if (w.top == s.last_top and s.last_skip < text.lineLen(s.buf.?, w.top)) s.last_skip else 0;
        w.left = 0;
        w.curswant = 0;
        w.anchored = s.last_anchored;
        w.layout_key = 0;
    }

    fn freeLayout(ed: *Editor) !u16 {
        for (&ed.layout, 0..) |*n, i| if (!n.used) return @intCast(i);
        return error.TooManyWindows;
    }

    fn leafOf(ed: *Editor, wi: u16) u16 {
        for (&ed.layout, 0..) |*n, i| if (n.used and n.kind == .leaf and n.win == wi) return @intCast(i);
        unreachable;
    }

    pub fn split(ed: *Editor, kind: Split) !void {
        var wi: u16 = 0;
        while (wi < wins_max and ed.wins[wi].used) wi += 1;
        if (wi == wins_max) return error.TooManyWindows;
        const leaf = ed.leafOf(ed.cur);
        const a = try ed.freeLayout();
        ed.layout[a].used = true;
        const b = try ed.freeLayout();
        ed.layout[b].used = true;
        var old = ed.wins[ed.cur];
        old.gen +%= 1;
        ed.wins[wi] = ed.wins[ed.cur];
        ed.wins[wi].used = true;
        ed.layout[a] = .{ .kind = .leaf, .win = wi, .parent = leaf, .used = true };
        ed.layout[b] = .{ .kind = .leaf, .win = ed.cur, .parent = leaf, .used = true };
        ed.layout[leaf].kind = kind;
        ed.layout[leaf].a = a;
        ed.layout[leaf].b = b;
        ed.layout[leaf].fixed = 0;
        ed.layout[leaf].fixed_top = false;
        ed.cur = wi;
    }

    pub fn splitBelow(ed: *Editor, rows: u16) !void {
        try ed.split(.rows);
        const leaf = ed.layout[ed.leafOf(ed.cur)].parent;
        const p = &ed.layout[leaf];
        const top = p.a;
        p.a = p.b;
        p.b = top;
        p.fixed = @max(rows, 2);
    }

    pub fn splitAbove(ed: *Editor, rows: u16) !void {
        try ed.split(.rows);
        const p = &ed.layout[ed.layout[ed.leafOf(ed.cur)].parent];
        p.fixed = @max(rows, 2);
        p.fixed_top = true;
    }

    pub fn splitLeftEdge(ed: *Editor, cols: u16) !void {
        var wi: u16 = 0;
        while (wi < wins_max and ed.wins[wi].used) wi += 1;
        if (wi == wins_max) return error.TooManyWindows;
        const a = try ed.freeLayout();
        ed.layout[a].used = true;
        const b = try ed.freeLayout();
        const r = ed.layout_root;
        const root_parent = ed.layout[r].parent;
        ed.layout[b] = ed.layout[r];
        ed.layout[b].parent = r;
        if (ed.layout[b].kind != .leaf) {
            ed.layout[ed.layout[b].a].parent = b;
            ed.layout[ed.layout[b].b].parent = b;
        }
        ed.wins[wi] = ed.wins[ed.cur];
        ed.wins[wi].used = true;
        ed.layout[a] = .{ .kind = .leaf, .win = wi, .parent = r, .used = true };
        ed.layout[r] = .{ .kind = .cols, .a = a, .b = b, .parent = root_parent, .used = true, .fixed = @max(cols, 2), .fixed_top = true };
        ed.cur = wi;
    }

    pub fn windowCount(ed: *Editor) usize {
        var n: usize = 0;
        for (&ed.wins) |*w| n += @intFromBool(w.used);
        return n;
    }

    pub fn closeWindow(ed: *Editor) bool {
        if (ed.windowCount() <= 1) return false;
        const leaf = ed.leafOf(ed.cur);
        const parent = ed.layout[leaf].parent;
        const p = &ed.layout[parent];
        const sib = if (p.a == leaf) p.b else p.a;
        const s = ed.layout[sib];
        ed.layout[leaf].used = false;
        ed.layout[sib].used = false;
        p.kind = s.kind;
        p.win = s.win;
        p.a = s.a;
        p.b = s.b;
        p.fixed = s.fixed;
        p.fixed_top = s.fixed_top;
        if (s.kind != .leaf) {
            ed.layout[s.a].parent = parent;
            ed.layout[s.b].parent = parent;
        }
        ed.wins[ed.cur].used = false;
        var n = parent;
        while (ed.layout[n].kind != .leaf) n = ed.layout[n].a;
        ed.cur = ed.layout[n].win;
        return true;
    }

    pub fn onlyWindow(ed: *Editor) void {
        for (&ed.wins, 0..) |*w, i| {
            if (i != ed.cur) w.used = false;
        }
        for (&ed.layout) |*n| n.used = false;
        ed.layout[0] = .{ .kind = .leaf, .win = ed.cur, .used = true };
        ed.layout_root = 0;
    }

    pub fn arrange(ed: *Editor) void {
        ed.place(ed.layout_root, 0, 0, ed.cols, ed.rows -| 1, 0);
    }

    fn place(ed: *Editor, n: u16, x: u16, y: u16, w: u16, h: u16, depth: usize) void {
        assert(depth < wins_max);
        const node = ed.layout[n];
        switch (node.kind) {
            .leaf => {
                const win_ = &ed.wins[node.win];
                win_.x = x;
                win_.y = y;
                win_.w = @max(w, 1);
                win_.h = @max(h, 2);
            },
            .rows => {
                const top = if (depth == 0 and ed.pair_split > 0)
                    @min(ed.pair_split, h -| 2)
                else if (node.fixed == 0) h / 2 else if (node.fixed_top) @min(node.fixed, h -| 2) else h -| @min(node.fixed, h -| 2);
                ed.place(node.a, x, y, w, top, depth + 1);
                ed.place(node.b, x, y + top, w, h - top, depth + 1);
            },
            .cols => {
                const left = if (node.fixed == 0) w / 2 else if (node.fixed_top) @min(node.fixed + 1, w -| 2) else w -| @min(node.fixed, w -| 2);
                ed.place(node.a, x, y, left -| 1, h, depth + 1);
                ed.place(node.b, x + left, y, w - left, h, depth + 1);
            },
        }
    }

    pub const Dir = enum { left, down, up, right };

    pub fn neighbour(ed: *Editor, dir: Dir) ?u16 {
        ed.arrange();
        const c = ed.wins[ed.cur];
        const cy = c.y + @as(u16, @intCast(@min(c.h -| 2, ed.cursorRow())));
        const cx = c.x + c.w / 2;
        var best: ?u16 = null;
        var best_d: i32 = std.math.maxInt(i32);
        for (&ed.wins, 0..) |*w, i| {
            if (!w.used or i == ed.cur) continue;
            const ok = switch (dir) {
                .left => w.x + w.w + 1 == c.x or w.x + w.w == c.x,
                .right => c.x + c.w + 1 == w.x or c.x + c.w == w.x,
                .up => w.y + w.h == c.y,
                .down => c.y + c.h == w.y,
            };
            if (!ok) continue;
            const d: i32 = switch (dir) {
                .left, .right => if (cy >= w.y and cy < w.y + w.h) 0 else @as(i32, @intCast(@min(@abs(@as(i32, w.y) - @as(i32, cy)), 1000))),
                .up, .down => if (cx >= w.x and cx < w.x + w.w) 0 else @as(i32, @intCast(@min(@abs(@as(i32, w.x) - @as(i32, cx)), 1000))),
            };
            if (d < best_d) {
                best_d = d;
                best = @intCast(i);
            }
        }
        return best;
    }

    pub fn cursorRow(ed: *Editor) u64 {
        const w = ed.win();
        const b = ed.curBuf();
        return text.lineOf(b, w.cursor) -| w.top;
    }

    pub fn regIndex(c: u21) ?usize {
        return switch (c) {
            '"' => 0,
            '0'...'9' => 1 + @as(usize, c - '0'),
            'a'...'z' => 11 + @as(usize, c - 'a'),
            'A'...'Z' => 11 + @as(usize, c - 'A'),
            '-' => 37,
            '_' => 38,
            '+' => 39,
            '*' => 40,
            '/' => 41,
            ':' => 42,
            '.' => 43,
            else => null,
        };
    }

    pub fn setReg(ed: *Editor, i: usize, kind: RegKind, bytes: []const u8, width: u64, append: bool) !void {
        const r = &ed.regs[i];
        if (append and r.text.len > 0) {
            const joined = if (r.kind == .line or kind == .line) blk: {
                const base = if (r.kind == .line) r.text else try std.mem.concat(gpa, u8, &.{ r.text, "\n" });
                defer if (r.kind != .line) gpa.free(base);
                break :blk try std.mem.concat(gpa, u8, &.{ base, bytes });
            } else try std.mem.concat(gpa, u8, &.{ r.text, bytes });
            gpa.free(r.text);
            r.text = joined;
            if (kind == .line) r.kind = .line;
            return;
        }
        const copy = try gpa.dupe(u8, bytes);
        if (r.text.len > 0) gpa.free(r.text);
        r.* = .{ .kind = kind, .text = copy, .width = width };
    }

    pub fn reg(ed: *Editor, i: usize) *Reg {
        return &ed.regs[i];
    }

    pub fn pushKeys(ed: *Editor, keys: []const u32, dot: bool) !void {
        const rest = ed.queue.items[ed.queue_at..];
        var tmp: std.ArrayList(QKey) = .empty;
        defer tmp.deinit(gpa);
        for (keys) |k| try tmp.append(gpa, .{ .key = k, .dot = dot });
        try tmp.appendSlice(gpa, rest);
        ed.queue.clearRetainingCapacity();
        try ed.queue.appendSlice(gpa, tmp.items);
        ed.queue_at = 0;
    }

    pub fn nextQueued(ed: *Editor) ?QKey {
        if (ed.queue_at >= ed.queue.items.len) {
            ed.queue.clearRetainingCapacity();
            ed.queue_at = 0;
            return null;
        }
        const k = ed.queue.items[ed.queue_at];
        ed.queue_at += 1;
        return k;
    }
};
