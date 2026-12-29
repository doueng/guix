//! High-speed ASCII-LUT fuzzy matcher + O(N*L + M log K) bounded min-heap top-K
//! selector matching skal/fuzzy.clj scoring and query syntax semantics.

const std = @import("std");

const SCORE_MATCH: i32 = 16;
const GAP_START: i32 = -3;
const GAP_EXT: i32 = -1;
const BONUS_BOUNDARY: i32 = 8;
const BONUS_NON_WORD: i32 = 8;
const BONUS_CAMEL: i32 = BONUS_BOUNDARY + GAP_EXT; // 7
const BONUS_CONSECUTIVE: i32 = -(GAP_START + GAP_EXT); // 4
const BONUS_BOUNDARY_WHITE: i32 = BONUS_BOUNDARY;
const BONUS_BOUNDARY_DELIM: i32 = BONUS_BOUNDARY;

const CLS_WHITE: u8 = 0;
const CLS_LOWER: u8 = 1;
const CLS_UPPER: u8 = 2;
const CLS_NUMBER: u8 = 3;
const CLS_LETTER: u8 = 4;
const CLS_DELIM: u8 = 5;
const CLS_NON_WORD: u8 = 6;

const ASCII_CLASS_LUT: [128]u8 = blk: {
    var t: [128]u8 = undefined;
    for (0..128) |i| {
        t[i] = if (i == ' ' or i == '\t' or i == '\n' or i == '\r' or i == 0x0b or i == 0x0c)
            CLS_WHITE
        else if (i >= 'a' and i <= 'z')
            CLS_LOWER
        else if (i >= 'A' and i <= 'Z')
            CLS_UPPER
        else if (i >= '0' and i <= '9')
            CLS_NUMBER
        else if (i == '/' or i == ',' or i == ':' or i == ';' or i == '|')
            CLS_DELIM
        else
            CLS_NON_WORD;
    }
    break :blk t;
};

const BONUS_LUT: [49]i32 = blk: {
    var t: [49]i32 = undefined;
    for (0..7) |prev| {
        for (0..7) |cls| {
            t[prev * 7 + cls] = if (cls != CLS_WHITE and prev == CLS_WHITE)
                BONUS_BOUNDARY_WHITE
            else if (cls != CLS_WHITE and prev == CLS_DELIM)
                BONUS_BOUNDARY_DELIM
            else if (cls != CLS_WHITE and prev == CLS_NON_WORD)
                BONUS_BOUNDARY
            else if ((prev == CLS_LOWER and cls == CLS_UPPER) or (prev != CLS_NUMBER and cls == CLS_NUMBER))
                BONUS_CAMEL
            else if (cls == CLS_NON_WORD or cls == CLS_DELIM)
                BONUS_NON_WORD
            else if (cls == CLS_WHITE)
                BONUS_BOUNDARY_WHITE
            else
                0;
        }
    }
    break :blk t;
};

inline fn charClass(c: u8) u8 {
    return if (c < 128) ASCII_CLASS_LUT[c] else CLS_LETTER;
}

inline fn asciiLower(c: u8) u8 {
    return if (c >= 'A' and c <= 'Z') c + 32 else c;
}

pub const TermKind = enum(u8) { fuzzy, exact, prefix, suffix, equal };

pub const Term = struct {
    kind: TermKind,
    negated: bool,
    fold: bool,
    pat: []const u8,
};

pub const TermSet = struct {
    start: usize,
    len: usize,
};

pub const ParsedQuery = struct {
    terms: std.ArrayList(Term) = .empty,
    sets: std.ArrayList(TermSet) = .empty,
    buf: std.ArrayList(u8) = .empty,

    pub fn deinit(self: *ParsedQuery, gpa: std.mem.Allocator) void {
        self.terms.deinit(gpa);
        self.sets.deinit(gpa);
        self.buf.deinit(gpa);
    }
};

/// Parse a skal.fuzzy query into sets of OR-terms (AND across sets).
pub fn parseQuery(gpa: std.mem.Allocator, q: []const u8) !ParsedQuery {
    var out: ParsedQuery = .{};
    errdefer out.deinit(gpa);

    const trimmed = std.mem.trim(u8, q, " \t\r\n");
    if (trimmed.len == 0) return out;

    // First copy into out.buf replacing `\ ` with `\t` so we can split on spaces,
    // then restore `\t` -> ` ` in-place.
    try out.buf.ensureTotalCapacity(gpa, trimmed.len);
    var idx: usize = 0;
    while (idx < trimmed.len) {
        if (idx + 1 < trimmed.len and trimmed[idx] == '\\' and trimmed[idx + 1] == ' ') {
            out.buf.appendAssumeCapacity(0); // sentinel for escaped space
            idx += 2;
        } else {
            out.buf.appendAssumeCapacity(trimmed[idx]);
            idx += 1;
        }
    }

    var words: std.ArrayList([]const u8) = .empty;
    defer words.deinit(gpa);

    var p: usize = 0;
    const raw = out.buf.items;
    while (p < raw.len) {
        while (p < raw.len and raw[p] == ' ') : (p += 1) {}
        if (p >= raw.len) break;
        const s = p;
        while (p < raw.len and raw[p] != ' ') : (p += 1) {}
        for (raw[s..p]) |*ch| {
            if (ch.* == 0) ch.* = ' ';
        }
        try words.append(gpa, raw[s..p]);
    }

    var cur_start: usize = 0;
    var cur_len: usize = 0;
    var new_set = false;
    var bar = false;

    for (words.items) |w| {
        if (std.mem.eql(u8, w, "|") and cur_len > 0 and !bar) {
            new_set = false;
            bar = true;
            continue;
        }
        var fold_flag = true;
        for (w) |c| {
            if (c >= 'A' and c <= 'Z') {
                fold_flag = false;
                break;
            }
        }
        var slice = w;
        var negated = false;
        var kind: TermKind = .fuzzy;
        if (slice.len > 0 and slice[0] == '!') {
            negated = true;
            kind = .exact;
            slice = slice[1..];
        }
        if (slice.len > 1 and slice[slice.len - 1] == '$') {
            kind = .suffix;
            slice = slice[0 .. slice.len - 1];
        }
        if (slice.len > 0 and slice[0] == '\'') {
            kind = if (negated) .fuzzy else .exact;
            slice = slice[1..];
        } else if (slice.len > 0 and slice[0] == '^') {
            kind = if (kind == .suffix) .equal else .prefix;
            slice = slice[1..];
        }
        if (slice.len == 0) {
            bar = false;
            continue;
        }
        if (new_set and cur_len > 0) {
            try out.sets.append(gpa, .{ .start = cur_start, .len = cur_len });
            cur_start = out.terms.items.len;
            cur_len = 0;
        }
        try out.terms.append(gpa, .{ .kind = kind, .negated = negated, .fold = fold_flag, .pat = slice });
        cur_len += 1;
        new_set = true;
        bar = false;
    }
    if (cur_len > 0) {
        try out.sets.append(gpa, .{ .start = cur_start, .len = cur_len });
    }
    return out;
}

fn scoreSpan(
    text: []const u8,
    hay: []const u8,
    pat: []const u8,
    from: usize,
    to: usize,
    pos_out: ?*std.ArrayList(u32),
    gpa: ?std.mem.Allocator,
) !i32 {
    const m = pat.len;
    var i = from;
    var pi: usize = 0;
    var score: i32 = 0;
    var gap = false;
    var run: u32 = 0;
    var first_bonus: i32 = 0;
    var prev: u8 = if (from > 0) charClass(text[from - 1]) else CLS_WHITE;

    while (i < to and pi < m) : (i += 1) {
        const cls = charClass(text[i]);
        if (hay[i] == pat[pi]) {
            var b = BONUS_LUT[@as(usize, prev) * 7 + cls];
            const fb = if (run == 0)
                b
            else if (b >= BONUS_BOUNDARY and b > first_bonus)
                b
            else
                first_bonus;
            if (run > 0) {
                b = @max(b, @max(fb, BONUS_CONSECUTIVE));
            }
            score += SCORE_MATCH + (if (pi == 0) 2 * b else b);
            gap = false;
            run += 1;
            first_bonus = fb;
            if (pos_out) |po| {
                try po.append(gpa.?, @intCast(i));
            }
            pi += 1;
        } else {
            score += if (gap) GAP_EXT else GAP_START;
            gap = true;
            run = 0;
            first_bonus = 0;
        }
        prev = cls;
    }
    return score;
}

fn exactAt(text: []const u8, hay: []const u8, pat: []const u8) ?usize {
    var pos: usize = 0;
    var best: ?usize = null;
    var best_bonus: i32 = -1;
    while (pos <= hay.len) {
        const rel = std.mem.indexOf(u8, hay[pos..], pat) orelse break;
        const i = pos + rel;
        const b = if (i == 0)
            BONUS_BOUNDARY_WHITE
        else
            BONUS_LUT[@as(usize, charClass(text[i - 1])) * 7 + charClass(text[i])];
        if (b > best_bonus) {
            best = i;
            best_bonus = b;
        }
        if (b >= BONUS_BOUNDARY) return best;
        pos = i + 1;
    }
    return best;
}

fn matchTerm(
    term: Term,
    text: []const u8,
    lower: []const u8,
    pos_out: ?*std.ArrayList(u32),
    gpa: ?std.mem.Allocator,
) !?i32 {
    const hay = if (term.fold) lower else text;
    const pat = term.pat;
    const m = pat.len;
    if (m == 0) return 0;
    if (m > hay.len) return null;

    switch (term.kind) {
        .fuzzy => {
            var at: usize = 0;
            for (pat) |pc| {
                const rel = std.mem.indexOfScalar(u8, hay[at..], pc) orelse return null;
                at += rel + 1;
            }
            const end = at;
            var start = end - 1;
            var pi: usize = m;
            while (pi > 0) {
                pi -= 1;
                const pc = pat[pi];
                var j = start;
                while (hay[j] != pc) : (j -= 1) {}
                if (pi == 0) {
                    start = j;
                } else {
                    start = j - 1;
                }
            }
            return try scoreSpan(text, hay, pat, start, end, pos_out, gpa);
        },
        .exact => {
            const i = exactAt(text, hay, pat) orelse return null;
            return try scoreSpan(text, hay, pat, i, i + m, pos_out, gpa);
        },
        .prefix => {
            if (!std.mem.startsWith(u8, hay, pat)) return null;
            return try scoreSpan(text, hay, pat, 0, m, pos_out, gpa);
        },
        .suffix => {
            if (!std.mem.endsWith(u8, hay, pat)) return null;
            const i = hay.len - m;
            return try scoreSpan(text, hay, pat, i, hay.len, pos_out, gpa);
        },
        .equal => {
            if (!std.mem.eql(u8, hay, pat)) return null;
            return try scoreSpan(text, hay, pat, 0, m, pos_out, gpa);
        },
    }
}

/// Score a candidate line (returns null if it fails any term set).
/// When `pos_out` is non-null, appends matched character indices (deduplicated & sorted).
pub fn matchParsed(
    parsed: *const ParsedQuery,
    text: []const u8,
    lower: []const u8,
    pos_out: ?*std.ArrayList(u32),
    gpa: ?std.mem.Allocator,
) !?i32 {
    var total_score: i32 = 0;
    for (parsed.sets.items) |set| {
        var set_score: ?i32 = null;
        const base_pos_len = if (pos_out) |po| po.items.len else 0;
        for (parsed.terms.items[set.start .. set.start + set.len]) |t| {
            if (pos_out) |po| po.shrinkRetainingCapacity(base_pos_len);
            const m = try matchTerm(t, text, lower, if (t.negated) null else pos_out, gpa);
            if (t.negated) {
                if (m == null) {
                    set_score = 0;
                }
            } else {
                if (m) |sc| {
                    set_score = sc;
                    break;
                }
            }
        }
        if (set_score) |sc| {
            total_score += sc;
        } else {
            if (pos_out) |po| po.shrinkRetainingCapacity(base_pos_len);
            return null;
        }
    }
    if (pos_out) |po| {
        if (parsed.sets.items.len > 1 and po.items.len > 1) {
            std.mem.sort(u32, po.items, {}, std.sort.asc(u32));
            var w: usize = 1;
            for (po.items[1..]) |v| {
                if (v != po.items[w - 1]) {
                    po.items[w] = v;
                    w += 1;
                }
            }
            po.shrinkRetainingCapacity(w);
        }
    }
    return total_score;
}

pub const TopKHit = struct {
    score: i32,
    idx: u32,
};

inline fn isWorse(a: TopKHit, b: TopKHit) bool {
    if (a.score != b.score) return a.score < b.score;
    return a.idx > b.idx;
}

/// Bounded O(N*L + M log K) top-K fuzzy search.
/// If `limit == 0`, returns all matching indices sorted best-first (score desc, idx asc).
/// Positions are only materialized for the winning top-K hits, avoiding wasted
/// work on non-top-K matches!
pub fn searchTopK(
    gpa: std.mem.Allocator,
    lines: []const []const u8,
    lowers: []const []const u8,
    query: []const u8,
    limit: usize,
) !std.ArrayList(TopKHit) {
    var out: std.ArrayList(TopKHit) = .empty;
    errdefer out.deinit(gpa);

    var parsed = try parseQuery(gpa, query);
    defer parsed.deinit(gpa);

    if (parsed.sets.items.len == 0) {
        const cap = if (limit > 0) @min(limit, lines.len) else lines.len;
        try out.ensureTotalCapacity(gpa, cap);
        for (0..cap) |i| {
            out.appendAssumeCapacity(.{ .score = 0, .idx = @intCast(i) });
        }
        return out;
    }

    if (limit == 0) {
        for (lines, 0..) |line, i| {
            const low = if (i < lowers.len) lowers[i] else line;
            if (try matchParsed(&parsed, line, low, null, null)) |sc| {
                try out.append(gpa, .{ .score = sc, .idx = @intCast(i) });
            }
        }
        std.mem.sort(TopKHit, out.items, {}, struct {
            fn better(_: void, a: TopKHit, b: TopKHit) bool {
                return isWorse(b, a);
            }
        }.better);
        return out;
    }

    // Bounded min-heap of size <= limit with the WORST hit at index 0.
    try out.ensureTotalCapacity(gpa, limit);
    for (lines, 0..) |line, i| {
        const low = if (i < lowers.len) lowers[i] else line;
        const sc = (try matchParsed(&parsed, line, low, null, null)) orelse continue;
        const cand: TopKHit = .{ .score = sc, .idx = @intCast(i) };
        if (out.items.len < limit) {
            out.appendAssumeCapacity(cand);
            // Sift up
            var cur = out.items.len - 1;
            while (cur > 0) {
                const par = (cur - 1) / 2;
                if (isWorse(out.items[cur], out.items[par])) {
                    std.mem.swap(TopKHit, &out.items[cur], &out.items[par]);
                    cur = par;
                } else break;
            }
        } else if (isWorse(out.items[0], cand)) {
            out.items[0] = cand;
            // Sift down
            var cur: usize = 0;
            const n = out.items.len;
            while (true) {
                const l = 2 * cur + 1;
                if (l >= n) break;
                const r = l + 1;
                var worst = cur;
                if (isWorse(out.items[l], out.items[worst])) worst = l;
                if (r < n and isWorse(out.items[r], out.items[worst])) worst = r;
                if (worst == cur) break;
                std.mem.swap(TopKHit, &out.items[cur], &out.items[worst]);
                cur = worst;
            }
        }
    }

    // Final sort of the <= K winners best-first.
    std.mem.sort(TopKHit, out.items, {}, struct {
        fn better(_: void, a: TopKHit, b: TopKHit) bool {
            return isWorse(b, a);
        }
    }.better);
    return out;
}

/// ASCII lowercase into caller buffer (returns slice of dst).
pub fn foldAscii(dst: []u8, src: []const u8) []u8 {
    for (src, 0..) |c, i| dst[i] = asciiLower(c);
    return dst[0..src.len];
}

test "fuzzy top-k matches full sort and query operators" {
    const gpa = std.testing.allocator;
    const lines = [_][]const u8{
        "projects/skal/src/skal/fuzzy.clj",
        "projects/snabb/runtime/lib_facts.zig",
        "projects/malm/lib/ds/fuzzy.zig",
        "projects/skal/src/skal/parinfer.clj",
        "README.md",
        "projects/skal/test/fuzzy_test.clj",
    };
    var low_bufs: [lines.len][64]u8 = undefined;
    var lowers: [lines.len][]const u8 = undefined;
    for (lines, 0..) |l, i| {
        lowers[i] = foldAscii(&low_bufs[i], l);
    }

    // Differential check: top-2 vs full sort prefix
    var full = try searchTopK(gpa, &lines, &lowers, "fuz", 0);
    defer full.deinit(gpa);
    var top2 = try searchTopK(gpa, &lines, &lowers, "fuz", 2);
    defer top2.deinit(gpa);
    try std.testing.expectEqual(@as(usize, 2), top2.items.len);
    try std.testing.expectEqualSlices(TopKHit, full.items[0..2], top2.items);

    // Negation and suffix operators
    var neg = try searchTopK(gpa, &lines, &lowers, "fuzzy !test .clj$", 10);
    defer neg.deinit(gpa);
    try std.testing.expectEqual(@as(usize, 1), neg.items.len);
    try std.testing.expectEqual(@as(u32, 0), neg.items[0].idx);
}
