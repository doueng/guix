const std = @import("std");
const bench = @import("bench");
const piece = @import("piece");

var pool: piece.Pool = .{};

fn poolProbe() bench.Probe {
    const chunks = pool.reserved / 64;
    return .{ .allocs = chunks, .bytes = pool.reserved * @sizeOf(piece.Node) };
}

fn makeText(gpa: std.mem.Allocator, len: usize) ![]u8 {
    const out = try gpa.alloc(u8, len);
    var prng = std.Random.DefaultPrng.init(42);
    const r = prng.random();
    var i: usize = 0;
    while (i < len) {
        const line = r.intRangeAtMost(usize, 20, 100);
        var j: usize = 0;
        while (j < line and i < len) : ({
            j += 1;
            i += 1;
        }) out[i] = if (j + 1 == line) '\n' else "abcdefghijklmnopqrstuvwxyz (){}[]; "[r.uintLessThan(usize, 36)];
    }
    return out;
}

const Count = struct {
    bytes: []const u8,
    fn op(c: *Count) void {
        bench.keep(piece.count(c.bytes));
    }
};

const Doc = struct {
    t: piece.Tree,
    root: *piece.Node,
    lines: u64,
    k: u64 = 0,
    typed: u64 = 0,
    buf: []u8,
    fn lineStart(d: *Doc) void {
        d.k = (d.k + 7919) % d.lines;
        bench.keep(d.t.lineStart(d.root, d.k));
    }
    fn lineOf(d: *Doc) void {
        d.k = (d.k + 104729) % d.t.length(d.root);
        bench.keep(d.t.lineOf(d.root, d.k));
    }
    fn read(d: *Doc) void {
        bench.keep(d.t.read(d.root, 0, d.buf));
    }
    fn typeChar(d: *Doc) !void {
        const pos = d.t.length(d.root) / 2 + d.typed;
        d.typed += 1;
        const next = try d.t.insert(d.root, pos, "x");
        d.t.pool.release(d.root);
        d.root = next;
    }
};

const Build = struct {
    t: piece.Tree,
    fn op(b: *Build) !void {
        const root = try b.t.fromOriginal();
        b.t.pool.release(root);
    }
};

pub fn main(init: std.process.Init) !u8 {
    var h = try bench.Harness.init(init);
    defer h.deinit();
    h.probe = poolProbe;
    const gpa = init.gpa;
    const mb = 1 << 20;
    const text = try makeText(gpa, mb);
    defer gpa.free(text);

    var count: Count = .{ .bytes = text };
    try h.run("piece/count-1mb", .{ .max_allocs = 0, .max_instructions = 2_400_000, .bytes = mb }, &count, Count.op);

    var store = try piece.Store.init(text, false);
    const t: piece.Tree = .{ .pool = &pool, .store = &store };
    var build: Build = .{ .t = t };
    try h.run("tree/from-original-1mb", .{ .bytes = mb }, &build, Build.op);

    const root = try t.fromOriginal();
    const buf = try gpa.alloc(u8, mb);
    defer gpa.free(buf);
    var doc: Doc = .{ .t = t, .root = root, .lines = t.lineCount(root), .buf = buf };
    try h.run("tree/line-start", .{ .max_allocs = 0, .max_instructions = 3_000 }, &doc, Doc.lineStart);
    try h.run("tree/line-of", .{ .max_allocs = 0, .max_instructions = 5_500 }, &doc, Doc.lineOf);
    try h.run("tree/read-1mb", .{ .max_allocs = 0, .max_instructions = 460_000, .bytes = mb }, &doc, Doc.read);
    try h.run("tree/insert-char", .{}, &doc, Doc.typeChar);
    return h.finish();
}
