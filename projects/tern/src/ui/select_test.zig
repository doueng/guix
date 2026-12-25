//! Pointer selection in a native surface, through the InputRing Kaj writes
//! and the frames Tern publishes (select.zig, sgtg2.zig).
const std = @import("std");
const linux = std.os.linux;
const test_seed = @import("../core/test_seed.zig");
const proto = @import("sgtg2");
const draw = @import("draw.zig");
const doc = @import("doc.zig");
const doc_sgtg2 = @import("doc_sgtg2.zig");
const select = @import("select.zig");
const Backend = @import("sgtg2.zig").Backend;
const t = std.testing;

const rows = 30;
const cols = 90;
const cw = 11;
const ch = 23;

/// Kaj's word on where the grid goes, in b's cells, on a surface of SIZE pixels.
fn place(b: *Backend, pad: [2]u16, size: [2]u32) !void {
    try t.expect(b.input_ring.?.push(.{ .kind = @backingInt(proto.InputKind.resize), .x_px = @floatFromInt(pad[0]), .y_px = @floatFromInt(pad[1]), .dx_px = cw, .dy_px = ch, .width = size[0], .height = size[1] }));
    try t.expect(b.nextKey() == null);
}

/// What the frame was made from: each character once, where it starts.
const Char = struct { col: u16, w: u16, bytes: []const u8, word: u32 };
const Row = struct {
    chars: [cols]Char = undefined,
    n: usize = 0,

    /// S from COL: a code point of no width joins the character before it.
    fn add(r: *Row, col: u16, s: []const u8, word: u32) u16 {
        var c = col;
        var it = (std.unicode.Utf8View.init(s) catch unreachable).iterator();
        while (it.nextCodepointSlice()) |b| {
            const w = doc.cols(b);
            if (w == 0) {
                const last = &r.chars[r.n - 1];
                last.bytes = last.bytes.ptr[0 .. last.bytes.len + b.len];
                continue;
            }
            r.chars[r.n] = .{ .col = c, .w = w, .bytes = b, .word = word };
            r.n += 1;
            c += w;
        }
        return c;
    }

    fn at(r: *const Row, col: u16) ?Char {
        for (r.chars[0..r.n]) |c| if (col >= c.col and col < c.col + c.w) return c;
        return null;
    }
};

/// The text of the characters that touch columns [from, to] of R, blanks
/// between them, none at the end.
fn rowText(r: *const Row, from: u16, to: u16, w: *std.Io.Writer) !void {
    var col = from;
    for (r.chars[0..r.n]) |c| {
        if (c.col + c.w <= from or c.col > to) continue;
        while (col < c.col) : (col += 1) try w.writeByte(' ');
        try w.writeAll(c.bytes);
        col = c.col + c.w;
    }
}

const words = [_][]const u8{ "thread", "T763", "e\u{301}tude", "漢字", "🎉🚀", "~/a-b/c.zig:12", "x", "naïve" };
const marks = [_][]const u8{ "(", "*", "|", "," };

fn send(b: *Backend, pad: [2]u16, kind: proto.InputKind, down: bool, clicks: u32, col: u16, row: u16, r: std.Random) !void {
    try t.expect(b.input_ring.?.push(.{
        .kind = @backingInt(kind),
        .state = @intFromBool(down),
        .button = 0x110,
        .keycode = clicks,
        .x_px = @as(f32, @floatFromInt(pad[0])) + (@as(f32, @floatFromInt(col)) + r.float(f32) * 0.98) * cw,
        .y_px = @as(f32, @floatFromInt(pad[1])) + (@as(f32, @floatFromInt(row)) + r.float(f32) * 0.98) * ch,
    }));
}

test "property: what the pointer is dragged over is highlighted and copied, in cells and in docs (T763)" {
    // Oracle (model): the characters each row was built from, by column. A
    // drag between two cells, whichever way and through whatever cells, copies
    // the characters from one to the other; a double-click its word; a triple
    // its row; a click alone, or a key typed after, nothing. The highlighted
    // cells of the published frame are the ones the copied text stands on.
    const seed = test_seed.get(763);
    errdefer test_seed.report(seed);
    var prng = std.Random.DefaultPrng.init(seed);
    const r = prng.random();
    var sv: [2]i32 = undefined;
    try t.expectEqual(@as(usize, 0), linux.socketpair(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.CLOEXEC, 0, &sv));
    defer _ = linux.close(sv[1]);
    var b: Backend = .{ .cell_w = cw, .cell_h = ch };
    try t.expect(b.attachSocket(sv[0], true));
    defer b.deinit();
    const grid = try t.allocator.create([draw.rows_max][draw.cols_max]draw.Cell);
    defer t.allocator.destroy(grid);
    const prev = try t.allocator.create([draw.rows_max][draw.cols_max]draw.Cell);
    defer t.allocator.destroy(prev);
    const out = try t.allocator.create(doc.Out);
    defer t.allocator.destroy(out);
    out.* = .{};
    var d: doc.Doc = .{};
    defer d.deinit(t.allocator);
    const model = try t.allocator.create([rows]Row);
    defer t.allocator.destroy(model);
    var pad: [2]u16 = .{ 0, 0 };
    var reach: struct { padded: usize = 0, doc: usize = 0, wide_edge: usize = 0, back: usize = 0, many_rows: usize = 0, word: usize = 0, unlit: usize = 0 } = .{};
    for (0..test_seed.scale(1500)) |_| {
        for (grid[0..rows]) |*row| row.* = @splat(.{});
        model.* = @splat(.{});
        // Half a cell and more, so a pointer read from the wrong corner lands a cell off.
        if (r.uintLessThan(u8, 4) == 0) {
            pad = .{ r.uintLessThan(u16, 3 * cw), r.uintLessThan(u16, 3 * ch) };
            try place(&b, pad, .{ 0, 0 });
            _ = b.takePointer();
        }
        reach.padded += @intFromBool(pad[0] > cw and pad[1] > ch);
        const as_doc = r.boolean();
        if (as_doc) {
            const lines = try doc.genDoc(r, &d, t.allocator);
            const top = r.uintLessThan(u64, lines);
            doc.layout(&d, .{ .w = cols, .h = rows, .top = top }, out);
            // In column order, as the row's text reads.
            std.mem.sort(doc.Text, out.texts[0..out.n_text], {}, struct {
                fn lt(_: void, x: doc.Text, y: doc.Text) bool {
                    return x.col < y.col;
                }
            }.lt);
            for (out.textsSlice()) |x| _ = model[x.row].add(x.col, x.bytes, 0);
            var pv = false;
            b.publishGridSlice(grid, prev, &pv, 0, rows, cols, 0, 0, 2, false, &.{.{ .d = &d, .x = 0, .y = 0, .w = cols, .h = rows, .top = top }});
            reach.doc += 1;
        } else {
            var id: u32 = 1;
            // Swarm: how full the rows are, and whether words touch marks.
            const gap = r.uintLessThan(u16, 12);
            const mark = r.boolean();
            for (model) |*row| {
                var c: u16 = r.uintAtMost(u16, gap);
                while (c + 20 < cols and r.uintLessThan(u8, 12) != 0) {
                    c = row.add(c, words[r.uintLessThan(usize, words.len)], id);
                    if (mark and r.boolean()) c = row.add(c, marks[r.uintLessThan(usize, marks.len)], 0) else c += 1 + r.uintAtMost(u16, gap);
                    id += 1;
                }
            }
            // The grid keeps one code point a cell, so a combining mark is not in it.
            for (model, grid[0..rows]) |*row, *cells| for (row.chars[0..row.n]) |*x| {
                x.bytes = x.bytes[0..try std.unicode.utf8ByteSequenceLength(x.bytes[0])];
                cells[x.col].cp = try std.unicode.utf8Decode(x.bytes);
                for (1..x.w) |k| cells[x.col + k] = .{ .cp = ' ', .cont = true };
            };
            var pv = false;
            b.publishGridSlice(grid, prev, &pv, 0, rows, cols, 0, 0, 2, false, &.{});
        }
        const a = select.Pos{ .row = r.uintLessThan(u16, rows), .col = r.uintLessThan(u16, cols) };
        var z = select.Pos{ .row = r.uintLessThan(u16, rows), .col = r.uintLessThan(u16, cols) };
        if (r.boolean()) z.row = a.row;
        const clicks = r.intRangeAtMost(u32, 1, 3);
        const drags = clicks == 1 and r.uintLessThan(u8, 8) != 0;
        try send(&b, pad, .pointer_button, true, clicks, a.col, a.row, r);
        if (drags) {
            for (0..r.uintAtMost(usize, 4)) |_| try send(&b, pad, .pointer_motion, true, 1, r.uintLessThan(u16, cols), r.uintLessThan(u16, rows), r);
            // Off the first character, so there is a drag to speak of.
            try send(&b, pad, .pointer_motion, true, 1, if (a.col < cols / 2) cols - 1 else 0, a.row, r);
            try send(&b, pad, .pointer_motion, true, 1, z.col, z.row, r);
        }
        try send(&b, pad, .pointer_button, false, clicks, z.col, z.row, r);
        // The button is up: motion is nothing to it.
        try send(&b, pad, .pointer_motion, true, 1, r.uintLessThan(u16, cols), r.uintLessThan(u16, rows), r);
        try t.expect(b.nextKey() == null);
        try t.expectEqual(@as(?Backend.Pointer, .selected), b.takePointer());

        // The model's selection: whole characters, first to last.
        const backwards = drags and (z.row < a.row or (z.row == a.row and z.col < a.col));
        var lo = if (backwards) z else a;
        var hi = if (!drags) a else if (backwards) a else z;
        if (clicks == 3) {
            lo.col = 0;
            hi.col = cols - 1;
        }
        const first = model[lo.row].at(lo.col);
        const last = model[hi.row].at(hi.col);
        // A word in a doc is not the generator's to know: skip that check.
        const known = clicks != 2 or (!as_doc and first != null and first.?.word != 0);
        if (clicks == 2 and known) {
            const row = &model[lo.row];
            // Words that touch have a mark between them, so the id is the word.
            for (row.chars[0..row.n]) |x| if (x.word == first.?.word) {
                lo.col = @min(lo.col, x.col);
                hi.col = @max(hi.col, x.col + x.w - 1);
            };
            reach.word += 1;
        } else {
            if (first) |x| lo.col = x.col;
            if (last) |x| hi.col = x.col + x.w - 1;
        }
        var want_buf: [32768]u8 = undefined;
        var w: std.Io.Writer = .fixed(&want_buf);
        const nothing = clicks == 1 and !drags;
        if (!nothing) for (lo.row..hi.row + 1) |y| {
            if (y > lo.row) try w.writeByte('\n');
            const from = w.end;
            try rowText(&model[y], if (y == lo.row) lo.col else 0, if (y == hi.row) hi.col else cols - 1, &w);
            while (w.end > from and want_buf[w.end - 1] == ' ') w.end -= 1;
        };
        var got_buf: [32768]u8 = undefined;
        const got = b.selectedText(&got_buf);
        if (known) try t.expectEqualStrings(w.buffered(), got orelse "");
        if (nothing) {
            try t.expect(got == null);
            reach.unlit += 1;
        }

        // Drawn again, the frame shows it.
        var pv = true;
        const view = [_]doc_sgtg2.View{.{ .d = &d, .x = 0, .y = 0, .w = cols, .h = rows }};
        const gen = b.slab.?.hdr.pub_gen;
        b.publishGridSlice(grid, prev, &pv, 0, rows, cols, 0, 0, 2, false, if (as_doc) &view else &.{});
        if (!nothing) try t.expect(b.slab.?.hdr.pub_gen > gen);
        if (known) {
            const slot = &b.slab.?.slots[b.slab.?.hdr.published_slot];
            for (0..rows) |y| for (0..cols) |x| {
                const i = y * cols + x;
                const in = !nothing and i >= @as(usize, lo.row) * cols + lo.col and i <= @as(usize, hi.row) * cols + hi.col;
                try t.expectEqual(in, slot.cells[i].bg_rgba == select.bg_rgba);
            };
        }
        if (first) |x| reach.wide_edge += @intFromBool(x.w == 2);
        reach.back += @intFromBool(backwards);
        reach.many_rows += @intFromBool(drags and hi.row > lo.row);

        // Kaj's copy key asks for the copy, once, and a scroll lets go.
        try t.expect(b.input_ring.?.push(.{ .kind = @backingInt(proto.InputKind.key), .state = 1, .keysym = 0x1008FF57 }));
        try t.expect(b.nextKey() == null);
        try t.expectEqual(@as(?Backend.Pointer, .copy), b.takePointer());
        try t.expectEqual(@as(?Backend.Pointer, null), b.takePointer());
        try t.expect(b.input_ring.?.push(.{ .kind = @backingInt(proto.InputKind.pointer_scroll), .dy_px = ch }));
        while (b.nextKey()) |_| {}
        try t.expect(b.selectedText(&got_buf) == null);
        b.scroll_y_px = 0;
    }
    inline for (@typeInfo(@TypeOf(reach)).@"struct".field_names) |f| try t.expect(@field(reach, f) > 20);
}

test "property: a placed frame is the unplaced one moved in by the padding, and all of it stays on the surface (T889)" {
    // Oracle (metamorphic): the same grid, doc and cursor published to a
    // surface Kaj has not placed. The line round the focused window is the one
    // thing that also grows: to the surface's edge, on the sides where it ends with the
    // grid. A Kaj that does not say the size leaves as much after the grid as before.
    const seed = test_seed.get(889);
    errdefer test_seed.report(seed);
    var prng = std.Random.DefaultPrng.init(seed);
    const r = prng.random();
    var peers: [2]i32 = undefined;
    var bs: [2]Backend = @splat(.{ .cell_w = cw, .cell_h = ch });
    for (&bs, &peers) |*b, *peer| {
        var sv: [2]i32 = undefined;
        try t.expectEqual(@as(usize, 0), linux.socketpair(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.CLOEXEC, 0, &sv));
        peer.* = sv[1];
        try t.expect(b.attachSocket(sv[0], true));
    }
    defer for (&bs, peers) |*b, peer| {
        b.deinit();
        _ = linux.close(peer);
    };
    const grid = try t.allocator.create([draw.rows_max][draw.cols_max]draw.Cell);
    defer t.allocator.destroy(grid);
    const prev = try t.allocator.create([2][draw.rows_max][draw.cols_max]draw.Cell);
    defer t.allocator.destroy(prev);
    var d: doc.Doc = .{};
    defer d.deinit(t.allocator);
    var pv: [2]bool = .{ false, false };
    var pad: [2]u16 = .{ 0, 0 };
    var size: [2]u32 = .{ 0, 0 };
    var reach: struct { all_edges: usize = 0, foot: usize = 0, unsized: usize = 0, resized_only: usize = 0, moved: usize = 0, spans: usize = 0, image: usize = 0, edge_frame: usize = 0, inner_frame: usize = 0, box: usize = 0, garbage: usize = 0 } = .{};
    for (0..test_seed.scale(400)) |_| {
        for (grid[0..rows]) |*row| {
            row.* = @splat(.{});
            for (row[0..cols]) |*c| if (r.uintLessThan(u8, 4) == 0) {
                c.cp = r.intRangeAtMost(u21, 'a', 'z');
            };
        }
        if (r.boolean()) @memcpy(grid[r.uintLessThan(usize, rows)][0..2], &[_]draw.Cell{ .{ .cp = '*' }, .{ .cp = ' ' } });
        if (r.boolean()) grid[r.uintLessThan(usize, rows)][r.uintLessThan(usize, cols)] = .{ .cp = draw.img_placeholder, .fg = 7, .img_row = 1 };
        const lines = try doc.genDoc(r, &d, t.allocator);
        // Half are the Inbox's shape, one window over the whole surface.
        const whole = r.boolean();
        // Most of the rest sit clear of the surface's top and left edges.
        const inner = !whole and r.uintLessThan(u8, 4) != 0;
        const x = if (whole or (!inner and r.boolean())) 0 else if (inner) r.intRangeAtMost(u16, 1, cols - doc.min_cols - 1) else r.uintLessThan(u16, cols - doc.min_cols);
        const y = if (whole or (!inner and r.boolean())) 0 else if (inner) r.intRangeAtMost(u16, 1, rows - 3) else r.uintLessThan(u16, rows - 2);
        // A row under the window that its line takes in.
        const foot = if (whole) r.uintLessThan(u8, 3) != 0 else r.boolean();
        const view = [_]doc_sgtg2.View{.{
            .d = &d,
            .x = x,
            .y = y,
            .w = if (whole or r.boolean()) cols - x else r.intRangeAtMost(u16, 1, cols - x),
            .h = if (whole) rows - @as(u16, @intFromBool(foot)) else if (r.boolean()) rows - y else r.intRangeAtMost(u16, 1, rows - y),
            .top = r.uintLessThan(u64, lines),
            .focus = r.enumValue(doc_sgtg2.Focus),
            .foot = @intFromBool(foot),
        }};
        const views: []const doc_sgtg2.View = if (r.uintLessThan(u8, 3) == 0) &.{} else &view;
        const cy = r.uintLessThan(u16, rows);
        const cx = r.uintLessThan(u16, cols);
        const prose = r.boolean();
        const move = r.boolean();
        const was = pad;
        const was_size = size;
        if (move) {
            if (r.boolean()) pad = .{ r.uintAtMost(u16, 40), r.uintAtMost(u16, 40) };
            // Kaj fits as many cells as it can, so less than one is left over each way.
            size = if (r.uintLessThan(u8, 3) == 0) .{ 0, 0 } else .{ 2 * @as(u32, pad[0]) + cols * cw + r.uintLessThan(u32, cw), 2 * @as(u32, pad[1]) + rows * ch + r.uintLessThan(u32, ch) };
            try place(&bs[1], pad, size);
        }
        // Not a placement: the frame stays where it is.
        if (r.boolean()) {
            const wild = [_]f32{ std.math.nan(f32), std.math.inf(f32), -1, 1e30 };
            var at: [4]f32 = .{ 3, 3, cw, ch };
            at[r.uintLessThan(usize, 4)] = wild[r.uintLessThan(usize, 4)];
            try t.expect(bs[1].input_ring.?.push(.{ .kind = @backingInt(proto.InputKind.resize), .x_px = at[0], .y_px = at[1], .dx_px = at[2], .dy_px = at[3] }));
            try t.expect(bs[1].nextKey() == null);
            reach.garbage += 1;
        }
        // The winsize guess counts the padding as cells: Kaj's word stands over it.
        if (bs[1].pad != null) bs[1].syncMetrics(cw + 3, ch + 2);
        for (&bs, 0..) |*b, i| {
            b.prose_mode = prose;
            b.publishGridSlice(grid, &prev[i], &pv[i], 0, rows, cols, cy, cx, 2, true, views);
        }
        const base = &bs[0].slab.?.slots[bs[0].slab.?.hdr.published_slot];
        const got = &bs[1].slab.?.slots[bs[1].slab.?.hdr.published_slot];
        const dx: f32 = @floatFromInt(pad[0]);
        const dy: f32 = @floatFromInt(pad[1]);
        const wide: f32 = if (size[0] == 0) 2 * dx + cols * cw else @floatFromInt(size[0]);
        const high: f32 = if (size[1] == 0) 2 * dy + rows * ch else @floatFromInt(size[1]);
        const m = &got.meta;
        try t.expectEqual(pad, [2]u16{ m.pad_x, m.pad_y });
        try t.expectEqual([2]u16{ cw, ch }, [2]u16{ m.cell_w, m.cell_h });
        try t.expectEqual(base.meta.cursor_x_px + dx, m.cursor_x_px);
        try t.expectEqual(base.meta.cursor_y_px + dy, m.cursor_y_px);
        if (!std.meta.eql(was, pad) or !std.meta.eql(was_size, size)) {
            reach.resized_only += @intFromBool(std.meta.eql(was, pad));
            // Rows the grid did not change move too.
            try t.expect(m.flags & proto.FLAG_FULL_DAMAGE != 0);
            reach.moved += 1;
        }
        try t.expectEqualSlices(u8, std.mem.sliceAsBytes(base.cells[0..rows * cols]), std.mem.sliceAsBytes(got.cells[0..rows * cols]));
        try t.expectEqual(base.meta.span_count, m.span_count);
        for (base.spans[0..m.span_count], got.spans[0..m.span_count]) |a, b| {
            var want = a;
            want.x_px += dx;
            want.y_px += dy;
            want.clip_x += @intCast(pad[0]);
            want.clip_y += @intCast(pad[1]);
            try t.expectEqual(want, b);
            reach.spans += 1;
        }
        try t.expectEqual(base.meta.image_count, m.image_count);
        for (base.images[0..m.image_count], got.images[0..m.image_count]) |a, b| {
            var want = a;
            want.dst_x += dx;
            want.dst_y += dy;
            try t.expectEqual(want, b);
            reach.image += 1;
        }
        try t.expectEqual(base.meta.rect_count, m.rect_count);
        for (base.rects[0..m.rect_count], got.rects[0..m.rect_count]) |a, b| {
            try t.expect(b.x_px >= 0 and b.y_px >= 0 and b.x_px + b.w_px <= wide and b.y_px + b.h_px <= high);
            var want = a;
            want.x_px += dx;
            want.y_px += dy;
            if (a.border_rgba == doc_sgtg2.frame_rgba) {
                const v = view[0];
                const x1: f32 = if (v.x + v.w == cols) wide else dx + @as(f32, @floatFromInt(v.x + v.w)) * cw;
                const end = @min(v.y + v.h + v.foot, rows);
                const y1: f32 = if (end == rows) high else dy + @as(f32, @floatFromInt(end)) * ch;
                if (v.x == 0) want.x_px = 0;
                if (v.y == 0) want.y_px = 0;
                want.w_px = x1 - want.x_px;
                want.h_px = y1 - want.y_px;
                if (v.x == 0 and v.y == 0 and v.x + v.w == cols and end == rows) {
                    // As the Inbox's two panes are: one window, the whole surface.
                    try t.expectEqual([4]f32{ 0, 0, wide, high }, [4]f32{ b.x_px, b.y_px, b.x_px + b.w_px, b.y_px + b.h_px });
                    if (v.h < rows) reach.foot += 1;
                    if (size[0] != 0) reach.all_edges += 1;
                }
                if (size[0] == 0 and (v.x + v.w == cols or end == rows)) reach.unsized += 1;
                if (v.x == 0 or v.y == 0) reach.edge_frame += 1 else reach.inner_frame += 1;
            } else reach.box += 1;
            try t.expectEqual(want, b);
        }
    }
    inline for (@typeInfo(@TypeOf(reach)).@"struct".field_names) |f| try t.expect(@field(reach, f) > 10);
}

test "select.Screen caches per pub_gen, clamps out-of-range span coords, and clears peer selection in a pair" {
    const sgtg2 = @import("sgtg2.zig");
    var sv0: [2]i32 = undefined;
    var sv1: [2]i32 = undefined;
    try t.expectEqual(@as(usize, 0), linux.socketpair(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.CLOEXEC, 0, &sv0));
    defer _ = linux.close(sv0[1]);
    try t.expectEqual(@as(usize, 0), linux.socketpair(linux.AF.UNIX, linux.SOCK.STREAM | linux.SOCK.CLOEXEC, 0, &sv1));
    defer _ = linux.close(sv1[1]);

    var b0: Backend = .{ .cell_w = cw, .cell_h = ch };
    var b1: Backend = .{ .cell_w = cw, .cell_h = ch, .sid_hi = 0x54455250_00000000 };
    b0.peer = &b1;
    b1.peer = &b0;
    try t.expect(b0.attachSocket(sv0[0], true));
    defer b0.deinit();
    try t.expect(b1.attachSocket(sv1[0], true));
    defer b1.deinit();

    const grid = try t.allocator.create([draw.rows_max][draw.cols_max]draw.Cell);
    defer t.allocator.destroy(grid);
    const prev = try t.allocator.create([draw.rows_max][draw.cols_max]draw.Cell);
    defer t.allocator.destroy(prev);
    for (grid[0..rows]) |*row| row.* = @splat(.{});
    for ("hello world", 0..) |c, i| grid[0][i].cp = c;

    var pv0 = false;
    var pv1 = false;
    b0.publishGridSlice(grid, prev, &pv0, 0, rows, cols, 0, 0, 2, false, &.{});
    b1.publishGridSlice(grid, prev, &pv1, 0, rows, cols, 0, 0, 2, false, &.{});

    // 1. Out-of-range / NaN / Inf span coordinates never panic.
    const slot = &b0.slab.?.slots[b0.slab.?.hdr.published_slot];
    const orig_spans = slot.meta.span_count;
    const orig_utf8 = slot.meta.utf8_len;
    @memcpy(slot.utf8_arena[0..2], "ok");
    slot.meta.utf8_len = 2;
    const bad_coords = [_][2]f32{
        .{ std.math.nan(f32), 0 },
        .{ 0, std.math.nan(f32) },
        .{ std.math.inf(f32), 0 },
        .{ 0, std.math.inf(f32) },
        .{ -std.math.inf(f32), -std.math.inf(f32) },
        .{ 1e12, 1e12 },
        .{ -100, 0 },
        .{ 0, -100 },
    };
    for (bad_coords, 0..) |xy, idx| {
        slot.spans[idx] = .{ .x_px = xy[0], .y_px = xy[1], .utf8_off = 0, .utf8_len = 2 };
    }
    slot.meta.span_count = bad_coords.len;
    const scr = try t.allocator.create(select.Screen);
    defer t.allocator.destroy(scr);
    scr.read(slot);
    _ = scr.at(std.math.nan(f32), std.math.inf(f32));
    slot.meta.span_count = orig_spans;
    slot.meta.utf8_len = orig_utf8;

    // 2. Repeated pointer_motion events on the same pub_gen rebuild Screen only once.
    var prng = std.Random.DefaultPrng.init(42);
    const rnd = prng.random();
    const reads0 = sgtg2.screen_reads;
    try send(&b0, .{ 0, 0 }, .pointer_button, true, 1, 0, 0, rnd);
    for (1..50) |col| try send(&b0, .{ 0, 0 }, .pointer_motion, true, 1, @intCast(col % 11), 0, rnd);
    try send(&b0, .{ 0, 0 }, .pointer_button, false, 1, 4, 0, rnd);
    try t.expect(b0.nextKey() == null);
    try t.expectEqual(reads0 + 1, sgtg2.screen_reads);

    var buf: [64]u8 = undefined;
    try t.expectEqualStrings("hello", b0.selectedText(&buf).?);
    try t.expectEqual(reads0 + 1, sgtg2.screen_reads);

    // 3. Starting a selection in peer b1 clears b0's selection immediately.
    try send(&b1, .{ 0, 0 }, .pointer_button, true, 2, 6, 0, rnd);
    try send(&b1, .{ 0, 0 }, .pointer_button, false, 2, 6, 0, rnd);
    try t.expect(b1.nextKey() == null);
    try t.expect(b0.sel.range() == null);
    try t.expectEqualStrings("world", b1.selectedText(&buf).?);
}
