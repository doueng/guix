//! Parsers for jj log (_PREFIX:), oplog (12-char hex op ID), file summary, and bookmarks.
//! Delegates ANSI state transitions, hex ID validation, and gutter classification to Malm `parser_core_malm`.
const std = @import("std");
const parser_core = @import("parser_core_malm");
const jj = @import("jj.zig");

pub const Commit = struct {
    change_id: []u8,
    commit_id: []u8,
    is_working_copy: bool = false,
    is_root: bool = false,
    is_empty: bool = false,
    has_bookmarks: bool = false,
    has_local_bookmarks: bool = false,
    has_workspace: bool = false,
    hidden: bool = false,

    pub fn effectiveId(self: Commit) []const u8 {
        return if (self.hidden) self.commit_id else self.change_id;
    }

    pub fn deinit(self: Commit, alloc: std.mem.Allocator) void {
        alloc.free(self.change_id);
        alloc.free(self.commit_id);
    }
};

pub const RowLine = struct {
    /// Raw ANSI-colored line with `_PREFIX:...` stripped.
    raw: []u8,
    /// Plain text (ANSI stripped) for fast search & gutter analysis.
    plain: []u8,
    /// Gutter prefix (raw ANSI up to indent visible codepoints).
    gutter_raw: []u8,
    /// Content after gutter (raw ANSI).
    body_raw: []u8,
    is_revision: bool = false,
    is_elided: bool = false,
    is_highlightable: bool = false,

    pub fn deinit(self: RowLine, alloc: std.mem.Allocator) void {
        alloc.free(self.raw);
        alloc.free(self.plain);
        alloc.free(self.gutter_raw);
        alloc.free(self.body_raw);
    }
};

pub const RevisionRow = struct {
    commit: Commit,
    indent: usize = 0,
    lines: std.ArrayList(RowLine) = .empty,
    /// Extended gutter connector string (plain) for inline details / describe blocks.
    extended_gutter: []u8 = &.{},

    pub fn deinit(self: *RevisionRow, alloc: std.mem.Allocator) void {
        self.commit.deinit(alloc);
        for (self.lines.items) |l| l.deinit(alloc);
        self.lines.deinit(alloc);
        if (self.extended_gutter.len > 0) alloc.free(self.extended_gutter);
    }

    /// Number of highlightable (non-elided) lines before any trailing elided marker.
    pub fn insertBeforeElidedIdx(self: *const RevisionRow) usize {
        for (self.lines.items, 0..) |l, i| {
            if (l.is_elided) return i;
        }
        return self.lines.items.len;
    }
};

/// Strip ANSI escape sequences using Z3-verified Malm `ansi_step`.
pub fn stripAnsi(alloc: std.mem.Allocator, raw: []const u8) ![]u8 {
    var out: std.ArrayList(u8) = .empty;
    errdefer out.deinit(alloc);
    var st: parser_core.AnsiState = .normal;
    for (raw) |b| {
        const step = parser_core.ansi_step(st, b);
        st = step.next;
        if (step.visible) try out.append(alloc, b);
    }
    return out.toOwnedSlice(alloc);
}

/// Count visible Unicode codepoints in an ANSI-colored string.
pub fn visibleRuneCount(raw: []const u8) usize {
    var st: parser_core.AnsiState = .normal;
    var count: usize = 0;
    for (raw) |b| {
        const step = parser_core.ansi_step(st, b);
        st = step.next;
        if (step.visible) {
            // Count UTF-8 leading bytes (not 10xxxxxx continuation bytes).
            if ((b & 0xC0) != 0x80) count += 1;
        }
    }
    return count;
}

/// Split an ANSI string into (prefix containing `indent` visible runes, remainder) preserving SGR escapes.
pub fn splitAtVisibleRunes(alloc: std.mem.Allocator, raw: []const u8, indent: usize) !struct { head: []u8, tail: []u8 } {
    var st: parser_core.AnsiState = .normal;
    var count: usize = 0;
    var split_byte: usize = raw.len;
    var i: usize = 0;
    while (i < raw.len) : (i += 1) {
        const b = raw[i];
        const step = parser_core.ansi_step(st, b);
        st = step.next;
        if (step.visible and (b & 0xC0) != 0x80) {
            if (count == indent) {
                split_byte = i;
                break;
            }
            count += 1;
        }
    }
    const head = try alloc.dupe(u8, raw[0..split_byte]);
    errdefer alloc.free(head);
    const tail = try alloc.dupe(u8, raw[split_byte..]);
    return .{ .head = head, .tail = tail };
}

fn parsePrefixHeader(alloc: std.mem.Allocator, raw_line: []const u8) !?struct {
    commit: Commit,
    cleaned: []u8,
    indent: usize,
} {
    const p_idx = std.mem.indexOf(u8, raw_line, jj.JJUIPrefix) orelse return null;
    // Find end of prefix token (space after the metadata fields, or end of ANSI segment).
    const after_first = raw_line[p_idx + jj.JJUIPrefix.len ..];
    // Prefix ends at the first space `' '` or ESC `'\x1b'` after the final field.
    var end_rel: usize = after_first.len;
    for (after_first, 0..) |c, idx| {
        if (c == ' ' or c == '\x1b' or c == '\r') {
            end_rel = idx;
            break;
        }
    }
    const meta_slice = after_first[0..end_rel];
    // Split on "_PREFIX:" (parts[0] is change_id, parts[1] is commit_id, ...)
    var parts: [8][]const u8 = undefined;
    var nparts: usize = 0;
    var it = std.mem.splitSequence(u8, meta_slice, jj.JJUIPrefix);
    while (it.next()) |p| {
        if (nparts < parts.len) {
            parts[nparts] = std.mem.trim(u8, p, " \t");
            nparts += 1;
        }
    }
    // Upstream accepts 2..7 metadata fields (total 3..8 with beforePrefix).
    if (nparts < 2 or nparts > 7) return null;

    var commit: Commit = .{
        .change_id = try alloc.dupe(u8, parts[0]),
        .commit_id = try alloc.dupe(u8, parts[1]),
    };
    errdefer commit.deinit(alloc);

    if (nparts == 3) {
        commit.is_root = std.mem.eql(u8, parts[2], "true");
    } else if (nparts == 4) {
        commit.is_root = std.mem.eql(u8, parts[2], "true");
        commit.is_empty = std.mem.eql(u8, parts[3], "true");
    } else if (nparts >= 5) {
        commit.has_bookmarks = std.mem.eql(u8, parts[2], "true");
        commit.has_local_bookmarks = std.mem.eql(u8, parts[3], "true");
        commit.has_workspace = std.mem.eql(u8, parts[4], "true");
        if (nparts >= 6) commit.is_root = std.mem.eql(u8, parts[5], "true");
        if (nparts >= 7) commit.is_empty = std.mem.eql(u8, parts[6], "true");
    }

    // Consume the single separating space emitted by `++ ' ' ++` after the prefix.
    var rest_start = p_idx + jj.JJUIPrefix.len + end_rel;
    if (rest_start < raw_line.len and raw_line[rest_start] == ' ') {
        rest_start += 1;
    }

    const before = raw_line[0..p_idx];
    const after = raw_line[rest_start..];
    const indent = visibleRuneCount(before);

    var cleaned = try alloc.alloc(u8, before.len + after.len);
    @memcpy(cleaned[0..before.len], before);
    @memcpy(cleaned[before.len..], after);

    return .{
        .commit = commit,
        .cleaned = cleaned,
        .indent = indent,
    };
}

/// Compute extended vertical connector gutter from a row's first/highlightable lines.
fn buildExtendedGutter(alloc: std.mem.Allocator, plain_gutter: []const u8) ![]u8 {
    var out: std.ArrayList(u8) = .empty;
    errdefer out.deinit(alloc);
    var view = std.unicode.Utf8View.initUnchecked(plain_gutter);
    var it = view.iterator();
    while (it.nextCodepoint()) |cp| {
        const k = parser_core.classify_gutter_cp(cp);
        switch (k) {
            .node, .extend => try out.appendSlice(alloc, "│"),
            else => try out.append(alloc, ' '),
        }
    }
    return out.toOwnedSlice(alloc);
}

/// Parse complete `jj log --color always` stdout (with `_PREFIX:`) into structured RevisionRows.
pub fn parseLogOutput(alloc: std.mem.Allocator, stdout: []const u8) !std.ArrayList(RevisionRow) {
    var rows: std.ArrayList(RevisionRow) = .empty;
    errdefer {
        for (rows.items) |*r| r.deinit(alloc);
        rows.deinit(alloc);
    }

    var current: ?RevisionRow = null;
    errdefer if (current) |*c| c.deinit(alloc);

    var line_it = std.mem.splitScalar(u8, stdout, '\n');
    while (line_it.next()) |raw_in| {
        const raw = std.mem.trimEnd(u8, raw_in, "\r");
        if (raw.len == 0 and current == null) continue;

        if (try parsePrefixHeader(alloc, raw)) |hdr| {
            if (current) |prev| {
                try rows.append(alloc, prev);
            }
            var row: RevisionRow = .{
                .commit = hdr.commit,
                .indent = hdr.indent,
            };
            const plain = try stripAnsi(alloc, hdr.cleaned);
            const parts = try splitAtVisibleRunes(alloc, hdr.cleaned, hdr.indent);
            const gutter_plain = try stripAnsi(alloc, parts.head);
            defer alloc.free(gutter_plain);
            if (std.mem.indexOfScalar(u8, gutter_plain, '@') != null) {
                row.commit.is_working_copy = true;
            }
            if (std.mem.indexOf(u8, plain, "(hidden)") != null) {
                row.commit.hidden = true;
            }
            row.extended_gutter = try buildExtendedGutter(alloc, gutter_plain);
            try row.lines.append(alloc, .{
                .raw = hdr.cleaned,
                .plain = plain,
                .gutter_raw = parts.head,
                .body_raw = parts.tail,
                .is_revision = true,
                .is_elided = false,
                .is_highlightable = true,
            });
            current = row;
        } else if (current) |*row| {
            if (raw.len == 0) continue;
            const dup = try alloc.dupe(u8, raw);
            const plain = try stripAnsi(alloc, dup);
            const parts = try splitAtVisibleRunes(alloc, dup, row.indent);
            const gutter_plain = try stripAnsi(alloc, parts.head);
            defer alloc.free(gutter_plain);

            const is_elided = std.mem.indexOfScalar(u8, gutter_plain, '~') != null or
                std.mem.indexOf(u8, plain, "(elided revisions)") != null;
            const prev_hl = if (row.lines.items.len > 0) row.lines.items[row.lines.items.len - 1].is_highlightable else false;
            try row.lines.append(alloc, .{
                .raw = dup,
                .plain = plain,
                .gutter_raw = parts.head,
                .body_raw = parts.tail,
                .is_revision = false,
                .is_elided = is_elided,
                .is_highlightable = if (is_elided) false else prev_hl,
            });
        }
    }
    if (current) |last| {
        try rows.append(alloc, last);
        current = null;
    }
    return rows;
}

pub const OpLogRow = struct {
    op_id: []u8,
    lines: std.ArrayList([]u8) = .empty,
    plain_lines: std.ArrayList([]u8) = .empty,

    pub fn deinit(self: *OpLogRow, alloc: std.mem.Allocator) void {
        alloc.free(self.op_id);
        for (self.lines.items) |l| alloc.free(l);
        self.lines.deinit(alloc);
        for (self.plain_lines.items) |l| alloc.free(l);
        self.plain_lines.deinit(alloc);
    }
};

/// Scan an ANSI-colored oplog line for a 12-char lowercase hex operation ID via Malm `is_op_id_valid`.
pub fn findOpIdInLine(plain: []const u8) ?[]const u8 {
    var it = std.mem.tokenizeAny(u8, plain, " \t│╭╰├○@◆×─");
    while (it.next()) |tok| {
        if (parser_core.is_op_id_valid(tok)) return tok;
    }
    return null;
}

pub fn parseOpLogOutput(alloc: std.mem.Allocator, stdout: []const u8) !std.ArrayList(OpLogRow) {
    var rows: std.ArrayList(OpLogRow) = .empty;
    errdefer {
        for (rows.items) |*r| r.deinit(alloc);
        rows.deinit(alloc);
    }
    var cur: ?OpLogRow = null;
    errdefer if (cur) |*c| c.deinit(alloc);

    var it = std.mem.splitScalar(u8, stdout, '\n');
    while (it.next()) |raw_in| {
        const raw = std.mem.trimEnd(u8, raw_in, "\r");
        if (raw.len == 0) continue;
        const plain = try stripAnsi(alloc, raw);
        if (findOpIdInLine(plain)) |op_id| {
            if (cur) |prev| try rows.append(alloc, prev);
            var r: OpLogRow = .{ .op_id = try alloc.dupe(u8, op_id) };
            try r.lines.append(alloc, try alloc.dupe(u8, raw));
            try r.plain_lines.append(alloc, plain);
            cur = r;
        } else if (cur) |*r| {
            try r.lines.append(alloc, try alloc.dupe(u8, raw));
            try r.plain_lines.append(alloc, plain);
        } else {
            alloc.free(plain);
        }
    }
    if (cur) |last| {
        try rows.append(alloc, last);
        cur = null;
    }
    return rows;
}

pub const FileStatus = struct {
    status: u8, // 'A', 'M', 'D', 'R', 'C'
    path: []u8,
    conflict: bool = false,
    selected: bool = false,

    pub fn deinit(self: FileStatus, alloc: std.mem.Allocator) void {
        alloc.free(self.path);
    }
};

/// Parse `jj log --summary --no-graph --color never -T 'separate(";", diff.files().map(|x| x.target().conflict())) ++ " $\n"'`
pub fn parseSummaryOutput(alloc: std.mem.Allocator, stdout: []const u8) !std.ArrayList(FileStatus) {
    var files: std.ArrayList(FileStatus) = .empty;
    errdefer {
        for (files.items) |f| f.deinit(alloc);
        files.deinit(alloc);
    }
    var conflicts: std.ArrayList(bool) = .empty;
    defer conflicts.deinit(alloc);

    var it = std.mem.splitScalar(u8, stdout, '\n');
    var first = true;
    while (it.next()) |raw_in| {
        const line = std.mem.trimEnd(u8, raw_in, "\r");
        if (first) {
            first = false;
            if (std.mem.endsWith(u8, line, "$")) {
                const body = std.mem.trim(u8, line[0 .. line.len - 1], " \t");
                if (body.len > 0) {
                    var cit = std.mem.splitScalar(u8, body, ';');
                    while (cit.next()) |tok| {
                        try conflicts.append(alloc, std.mem.eql(u8, tok, "true"));
                    }
                }
                continue;
            }
        }
        if (line.len < 3 or line[1] != ' ') continue;
        const st = line[0];
        if (st != 'A' and st != 'M' and st != 'D' and st != 'R' and st != 'C') continue;
        const idx = files.items.len;
        const is_conf = if (idx < conflicts.items.len) conflicts.items[idx] else false;
        try files.append(alloc, .{
            .status = st,
            .path = try alloc.dupe(u8, std.mem.trim(u8, line[2..], " \t")),
            .conflict = is_conf,
        });
    }
    return files;
}

pub const BookmarkItem = struct {
    name: []u8,
    remote: []u8, // "" for local
    present: bool = true,
    tracked: bool = false,
    conflict: bool = false,
    commit_id: []u8,

    pub fn deinit(self: BookmarkItem, alloc: std.mem.Allocator) void {
        alloc.free(self.name);
        alloc.free(self.remote);
        alloc.free(self.commit_id);
    }
};

pub fn parseBookmarksOutput(alloc: std.mem.Allocator, stdout: []const u8) !std.ArrayList(BookmarkItem) {
    var items: std.ArrayList(BookmarkItem) = .empty;
    errdefer {
        for (items.items) |b| b.deinit(alloc);
        items.deinit(alloc);
    }
    var it = std.mem.splitScalar(u8, stdout, '\n');
    while (it.next()) |raw_in| {
        const line = std.mem.trim(u8, raw_in, " \t\r");
        if (line.len == 0) continue;
        var fields: [7][]const u8 = @splat("");
        var nf: usize = 0;
        var fit = std.mem.splitScalar(u8, line, ';');
        while (fit.next()) |f| {
            if (nf < fields.len) {
                fields[nf] = f;
                nf += 1;
            }
        }
        if (nf < 2) continue;
        const rem = if (std.mem.eql(u8, fields[1], ".")) "" else fields[1];
        try items.append(alloc, .{
            .name = try unquoteRefSymbol(alloc, fields[0]),
            .remote = try unquoteRefSymbol(alloc, rem),
            .present = nf < 3 or std.mem.eql(u8, fields[2], "true"),
            .tracked = nf >= 4 and std.mem.eql(u8, fields[3], "true"),
            .conflict = nf >= 5 and std.mem.eql(u8, fields[4], "true"),
            .commit_id = try alloc.dupe(u8, if (nf >= 7) fields[6] else ""),
        });
    }
    return items;
}

pub const GitPushRemoteState = struct {
    remote: []u8,
    tracked: bool = false,
    synced: bool = false,

    pub fn deinit(self: GitPushRemoteState, alloc: std.mem.Allocator) void {
        alloc.free(self.remote);
    }
};

pub const GitPushBookmark = struct {
    name: []u8,
    present: bool = true,
    conflict: bool = false,
    commit_id: []u8,
    description: []u8,
    selected: bool = false,
    remotes: std.ArrayList(GitPushRemoteState) = .empty,

    pub fn deinit(self: *GitPushBookmark, alloc: std.mem.Allocator) void {
        alloc.free(self.name);
        alloc.free(self.commit_id);
        alloc.free(self.description);
        for (self.remotes.items) |r| r.deinit(alloc);
        self.remotes.deinit(alloc);
    }

    pub fn statusForRemote(self: *const GitPushBookmark, remote_name: []const u8) []const u8 {
        if (!self.present) return "deleted";
        if (self.conflict) return "conflict";
        for (self.remotes.items) |r| {
            if (std.mem.eql(u8, r.remote, remote_name)) {
                return if (r.synced) "synced" else "ahead";
            }
        }
        return "new";
    }
};

/// Parse `jj bookmark list -a --color never --ignore-working-copy -T ...` tab-separated output
/// into pushable local bookmarks (including locally-deleted tracked bookmarks) with per-remote state.
pub fn parseGitPushBookmarksOutput(alloc: std.mem.Allocator, stdout: []const u8) !std.ArrayList(GitPushBookmark) {
    var items: std.ArrayList(GitPushBookmark) = .empty;
    errdefer {
        for (items.items) |*b| b.deinit(alloc);
        items.deinit(alloc);
    }

    var line_it = std.mem.splitScalar(u8, stdout, '\n');
    while (line_it.next()) |raw_in| {
        const line = std.mem.trimEnd(u8, raw_in, "\r");
        if (line.len == 0) continue;

        // First 7 tab-separated fields: name, remote, present, tracked, conflict, synced, commit_id
        // Remainder (after 7th tab) is description first line (may contain arbitrary characters).
        var fields: [7][]const u8 = @splat("");
        var pos: usize = 0;
        var nf: usize = 0;
        while (nf < 7) : (nf += 1) {
            if (std.mem.indexOfScalarPos(u8, line, pos, '\t')) |tab| {
                fields[nf] = line[pos..tab];
                pos = tab + 1;
            } else {
                fields[nf] = line[pos..];
                pos = line.len;
                nf += 1;
                break;
            }
        }
        if (nf < 2) continue;
        const desc = if (pos < line.len) line[pos..] else "";

        const name = try unquoteRefSymbol(alloc, fields[0]);
        errdefer alloc.free(name);
        const raw_rem = if (std.mem.eql(u8, fields[1], ".")) "" else fields[1];

        if (raw_rem.len == 0) {
            const commit_id = try alloc.dupe(u8, if (nf >= 7) fields[6] else "");
            errdefer alloc.free(commit_id);
            const description = try alloc.dupe(u8, desc);
            errdefer alloc.free(description);
            try items.append(alloc, .{
                .name = name,
                .present = nf < 3 or std.mem.eql(u8, fields[2], "true"),
                .conflict = nf >= 5 and std.mem.eql(u8, fields[4], "true"),
                .commit_id = commit_id,
                .description = description,
            });
        } else {
            defer alloc.free(name);
            const rem = try unquoteRefSymbol(alloc, raw_rem);
            errdefer alloc.free(rem);
            if (std.mem.eql(u8, rem, "git")) {
                alloc.free(rem);
                continue;
            }
            var target: ?*GitPushBookmark = null;
            var i: usize = items.items.len;
            while (i > 0) {
                i -= 1;
                if (std.mem.eql(u8, items.items[i].name, name)) {
                    target = &items.items[i];
                    break;
                }
            }
            if (target) |bm| {
                try bm.remotes.append(alloc, .{
                    .remote = rem,
                    .tracked = nf >= 4 and std.mem.eql(u8, fields[3], "true"),
                    .synced = nf >= 6 and std.mem.eql(u8, fields[5], "true"),
                });
            } else {
                alloc.free(rem);
            }
        }
    }
    return items;
}

fn unquoteRefSymbol(alloc: std.mem.Allocator, raw: []const u8) ![]u8 {
    if (raw.len >= 2 and raw[0] == '"' and raw[raw.len - 1] == '"') {
        var out: std.ArrayList(u8) = .empty;
        errdefer out.deinit(alloc);
        var i: usize = 1;
        while (i + 1 < raw.len) : (i += 1) {
            if (raw[i] == '\\' and i + 2 < raw.len) {
                i += 1;
            }
            try out.append(alloc, raw[i]);
        }
        return out.toOwnedSlice(alloc);
    }
    return alloc.dupe(u8, raw);
}
