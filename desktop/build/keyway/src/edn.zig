//! A zero-copy reader for the EDN subset remap.edn uses: maps, vectors, lists,
//! keywords, strings, integers, symbols, comments. Nodes point into the source
//! bytes, which stay mapped; nothing is copied or unescaped. The node pool is
//! fixed, so a file too large for it is an error, not an allocation.
const std = @import("std");
const assert = std.debug.assert;

pub const Kind = enum(u8) { map, vector, list, keyword, string, int, symbol };

pub const none: u16 = std.math.maxInt(u16);

pub const Node = struct {
    kind: Kind,
    /// Source slice: the token's text without its sigil or quotes.
    text: []const u8,
    int: i64 = 0,
    first: u16 = none,
    next: u16 = none,
    count: u16 = 0,
    /// Byte offset of the token, for error messages.
    at: u32,
};

pub const max_nodes = 4096;
pub const max_depth = 32;

pub const Error = error{ Unterminated, Unexpected, TooManyNodes, TooDeep, BadInt, OddMap };

pub const Doc = struct {
    src: []const u8,
    nodes: [max_nodes]Node = undefined,
    len: u16 = 0,
    root: u16 = none,
    /// Where parsing failed, for the message.
    err_at: u32 = 0,

    pub fn parse(doc: *Doc, src: []const u8) Error!void {
        doc.src = src;
        doc.len = 0;
        var pos: usize = 0;
        doc.root = try doc.value(&pos, 0);
        skip(src, &pos);
        if (pos != src.len) {
            doc.err_at = @intCast(pos);
            return error.Unexpected;
        }
    }

    pub fn node(doc: *const Doc, i: u16) *const Node {
        assert(i < doc.len);
        return &doc.nodes[i];
    }

    /// The value under keyword KEY in map M, or none.
    pub fn get(doc: *const Doc, m: u16, key: []const u8) u16 {
        assert(doc.node(m).kind == .map);
        var it = doc.node(m).first;
        while (it != none) {
            const k = doc.node(it);
            assert(k.next != none);
            if (k.kind == .keyword and std.mem.eql(u8, k.text, key)) return k.next;
            it = doc.node(k.next).next;
        }
        return none;
    }

    fn push(doc: *Doc, n: Node) Error!u16 {
        if (doc.len == max_nodes) return error.TooManyNodes;
        doc.nodes[doc.len] = n;
        doc.len += 1;
        return doc.len - 1;
    }

    fn value(doc: *Doc, pos: *usize, depth: u8) Error!u16 {
        if (depth == max_depth) return error.TooDeep;
        const src = doc.src;
        skip(src, pos);
        doc.err_at = @intCast(pos.*);
        if (pos.* >= src.len) return error.Unterminated;
        const at: u32 = @intCast(pos.*);
        const c = src[pos.*];
        switch (c) {
            '{', '[', '(' => {
                const close: u8 = switch (c) {
                    '{' => '}',
                    '[' => ']',
                    else => ')',
                };
                const kind: Kind = switch (c) {
                    '{' => .map,
                    '[' => .vector,
                    else => .list,
                };
                pos.* += 1;
                const self = try doc.push(.{ .kind = kind, .text = src[at..at], .at = at });
                var last: u16 = none;
                var count: u16 = 0;
                while (true) {
                    skip(src, pos);
                    if (pos.* >= src.len) {
                        doc.err_at = at;
                        return error.Unterminated;
                    }
                    if (src[pos.*] == close) {
                        pos.* += 1;
                        break;
                    }
                    const child = try doc.value(pos, depth + 1);
                    if (last == none) doc.nodes[self].first = child else doc.nodes[last].next = child;
                    last = child;
                    count += 1;
                }
                if (kind == .map and count % 2 != 0) {
                    doc.err_at = at;
                    return error.OddMap;
                }
                doc.nodes[self].count = count;
                doc.nodes[self].text = src[at..pos.*];
                return self;
            },
            '}', ']', ')' => return error.Unexpected,
            '"' => {
                pos.* += 1;
                const start = pos.*;
                while (pos.* < src.len and src[pos.*] != '"') : (pos.* += 1) {
                    if (src[pos.*] == '\\') pos.* += 1;
                }
                if (pos.* >= src.len) return error.Unterminated;
                const text = src[start..pos.*];
                pos.* += 1;
                return doc.push(.{ .kind = .string, .text = text, .at = at });
            },
            ':' => {
                pos.* += 1;
                const text = token(src, pos);
                if (text.len == 0) return error.Unexpected;
                return doc.push(.{ .kind = .keyword, .text = text, .at = at });
            },
            else => {
                const text = token(src, pos);
                if (text.len == 0) return error.Unexpected;
                if (std.ascii.isDigit(text[0]) or (text[0] == '-' and text.len > 1 and std.ascii.isDigit(text[1]))) {
                    const n = std.fmt.parseInt(i64, text, 10) catch return error.BadInt;
                    return doc.push(.{ .kind = .int, .text = text, .int = n, .at = at });
                }
                return doc.push(.{ .kind = .symbol, .text = text, .at = at });
            },
        }
    }
};

fn skip(src: []const u8, pos: *usize) void {
    while (pos.* < src.len) {
        switch (src[pos.*]) {
            ' ', '\t', '\n', '\r', ',' => pos.* += 1,
            ';' => {
                while (pos.* < src.len and src[pos.*] != '\n') pos.* += 1;
            },
            else => return,
        }
    }
}

fn token(src: []const u8, pos: *usize) []const u8 {
    const start = pos.*;
    while (pos.* < src.len) : (pos.* += 1) {
        switch (src[pos.*]) {
            ' ', '\t', '\n', '\r', ',', ';', '{', '}', '[', ']', '(', ')', '"' => break,
            else => {},
        }
    }
    return src[start..pos.*];
}

test "maps, vectors and keywords point into the source" {
    var doc: Doc = .{ .src = "" };
    const src = "{:a [:b 12 \"x y\"] ; note\n :c sym}";
    try doc.parse(src);
    const root = doc.root;
    try std.testing.expectEqual(Kind.map, doc.node(root).kind);
    const a = doc.get(root, "a");
    try std.testing.expectEqual(@as(u16, 3), doc.node(a).count);
    const b = doc.node(doc.node(a).first);
    try std.testing.expectEqualStrings("b", b.text);
    try std.testing.expect(b.text.ptr == src.ptr + 6);
    try std.testing.expectEqual(@as(i64, 12), doc.node(b.next).int);
    try std.testing.expectEqualStrings("x y", doc.node(doc.node(b.next).next).text);
    try std.testing.expectEqualStrings("sym", doc.node(doc.get(root, "c")).text);
    try std.testing.expectEqual(none, doc.get(root, "missing"));
}

test "errors" {
    var doc: Doc = .{ .src = "" };
    try std.testing.expectError(error.Unterminated, doc.parse("[:a"));
    try std.testing.expectError(error.OddMap, doc.parse("{:a}"));
    try std.testing.expectError(error.Unexpected, doc.parse("]"));
}
