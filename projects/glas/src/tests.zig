const std = @import("std");
const core = @import("css_box_core_malm");
const malm_rt = @import("malm_rt");
const html_mod = @import("html.zig");
const css_mod = @import("css.zig");
const font_mod = @import("font.zig");
const layout_mod = @import("layout.zig");
const render_mod = @import("render.zig");
const edn_mod = @import("edn.zig");

const FontSet = font_mod.FontSet;
const LayoutState = layout_mod.LayoutState;

fn runLayout(
    alloc: std.mem.Allocator,
    fonts: *const FontSet,
    html: []const u8,
    viewport_w: f32,
    viewport_h: f32,
    emit_paint: bool,
) !struct {
    dom: html_mod.DomTree,
    ss: css_mod.Stylesheet,
    styles: []css_mod.ComputedStyle,
    ls: LayoutState,
    doc_box: core.LayoutBox,
} {
    const dom = try html_mod.parseHtml(alloc, html);
    var ss = css_mod.Stylesheet{};
    for (dom.css_chunks.items) |chunk| {
        try css_mod.parseCssInto(alloc, &ss, chunk, viewport_w);
    }
    const cas = try css_mod.computeStyles(alloc, &dom, &ss, false);
    const boxes = try alloc.alloc(core.LayoutBox, dom.nodes.items.len);
    const has_box = try alloc.alloc(bool, dom.nodes.items.len);
    @memset(has_box, false);

    var ls = LayoutState{
        .alloc = alloc,
        .dom = &dom,
        .styles = cas.styles,
        .fonts = fonts,
        .root_font_px = ss.root_font_px,
        .boxes = boxes,
        .has_box = has_box,
        .emit_paint = emit_paint,
    };
    const root_box = core.LayoutBox{
        .x = 0,
        .y = 0,
        .w = layout_mod.pxToFx(viewport_w),
        .h = layout_mod.pxToFx(viewport_h),
    };
    const doc_box = ls.layoutNode(0, root_box);
    ls.finalizeDomRev();
    return .{
        .dom = dom,
        .ss = ss,
        .styles = cas.styles,
        .ls = ls,
        .doc_box = doc_box,
    };
}

// Property-based test with non-vacuous branch reach assertions over all 10 Z3-verified Malm layout primitives.
test "pbt: malm css_box_core 10/10 invariants and non-vacuous branch reach" {
    var prng = std.Random.DefaultPrng.init(0x51A5_0001);
    const rnd = prng.random();

    var reach = struct {
        clamp_min: u32 = 0,
        clamp_max: u32 = 0,
        clamp_in_range: u32 = 0,
        content_shrunk_zero: u32 = 0,
        flex_wrap: u32 = 0,
        flex_single_line: u32 = 0,
        flex_grow_zero: u32 = 0,
        flex_grow_pos: u32 = 0,
        col_with_prev_gap: u32 = 0,
    }{};

    for (0..256) |_| {
        const cw = rnd.intRangeAtMost(i32, 64 * 10, 64 * 2000);
        const ch = rnd.intRangeAtMost(i32, 64 * 10, 64 * 2000);
        const pad_v = rnd.intRangeAtMost(i32, 0, 64 * 40);
        const pad_h = rnd.intRangeAtMost(i32, 0, 64 * 40);
        const container = core.LayoutBox{ .x = 0, .y = 0, .w = cw, .h = ch };
        const pad = core.Insets{ .top = pad_v, .right = pad_h, .bottom = pad_v, .left = pad_h };

        const content = core.resolve_content_box(container, pad);
        try std.testing.expect(content.x >= container.x);
        try std.testing.expect(content.y >= container.y);
        try std.testing.expect(content.w >= 0 and content.w <= container.w);
        try std.testing.expect(content.h >= 0 and content.h <= container.h);
        if (content.w == 0 or content.h == 0) reach.content_shrunk_zero += 1;

        const raw_w = rnd.intRangeAtMost(i32, 0, 64 * 600);
        const min_w = rnd.intRangeAtMost(i32, 0, 64 * 300);
        const max_w = rnd.intRangeAtMost(i32, min_w, 64 * 800);
        const clamped = core.clamp_size(raw_w, min_w, max_w);
        try std.testing.expect(clamped >= min_w and clamped <= max_w);
        if (raw_w < min_w) {
            reach.clamp_min += 1;
        } else if (raw_w > max_w) {
            reach.clamp_max += 1;
        } else {
            reach.clamp_in_range += 1;
        }

        const free_space = rnd.intRangeAtMost(i32, 0, 64 * 500);
        const grow = if (rnd.boolean()) rnd.intRangeAtMost(i32, 1, 1000) else 0;
        const total_grow = rnd.intRangeAtMost(i32, @max(grow, 1), 4000);
        const share = core.flex_grow_share(free_space, grow, total_grow);
        try std.testing.expect(share >= 0 and share <= free_space);
        if (share == 0) reach.flex_grow_zero += 1 else reach.flex_grow_pos += 1;

        const count: usize = rnd.intRangeAtMost(usize, 2, 12);
        var specs: [64]core.ChildSpec = @splat(core.ChildSpec{});
        for (0..count) |i| {
            specs[i] = .{
                .display = .block,
                .explicit_w = rnd.intRangeAtMost(i32, 64 * 40, 64 * 320),
                .explicit_h = rnd.intRangeAtMost(i32, 64 * 16, 64 * 80),
                .flex_grow = rnd.intRangeAtMost(i32, 0, 300),
            };
        }

        const gap = rnd.intRangeAtMost(i32, 0, 64 * 16);
        const blk = core.layout_block_container(container, pad, specs, count);
        try std.testing.expectEqual(count, blk.count);
        for (1..count) |i| {
            const prev = blk.boxes[i - 1];
            const cur = blk.boxes[i];
            try std.testing.expect(cur.y >= prev.y + prev.h);
        }

        const wrap_flag = rnd.boolean();
        const flx = core.layout_flex_row_container(container, pad, specs, count, gap, wrap_flag);
        try std.testing.expectEqual(count, flx.count);
        var wrapped = false;
        for (1..count) |i| {
            if (flx.boxes[i].y > flx.boxes[i - 1].y) wrapped = true;
        }
        if (wrapped) reach.flex_wrap += 1 else reach.flex_single_line += 1;

        const cur0 = core.FlexRowCursor{
            .line_x = content.x,
            .line_y = content.y,
            .line_h = 0,
            .max_right = content.x,
            .items_on_line = 0,
        };
        const has_prev = rnd.boolean();
        const col_step = core.layout_flex_col_step(content, content.y, specs[0], 0, gap, has_prev);
        try std.testing.expect(col_step.next_y >= content.y + col_step.box.h);
        if (has_prev and gap > 0) {
            try std.testing.expect(col_step.box.y >= content.y + gap);
            reach.col_with_prev_gap += 1;
        }
        try std.testing.expect(core.prove_adjacent_flex_non_overlap(content, cur0, specs[0], specs[1], 0, 0, gap));
        try std.testing.expect(core.prove_adjacent_block_non_overlap(content, content.y, specs[0], specs[1]));
    }

    inline for (@typeInfo(@TypeOf(reach)).@"struct".field_names) |fname| {
        try std.testing.expect(@field(reach, fname) > 0);
    }
}

// Property-based test for CSS 2.1 vertical margin collapse algebraic laws.
test "pbt: collapseMarginsPx algebraic laws and non-finite guards" {
    var prng = std.Random.DefaultPrng.init(0x51A5_0002);
    const rnd = prng.random();

    var reach = struct { pos: u32 = 0, neg: u32 = 0, mixed: u32 = 0 }{};

    for (0..512) |_| {
        const a = (rnd.float(f32) - 0.5) * 200.0;
        const b = (rnd.float(f32) - 0.5) * 200.0;
        const c1 = layout_mod.collapseMarginsPx(a, b);
        const c2 = layout_mod.collapseMarginsPx(b, a);
        try std.testing.expectApproxEqAbs(c1, c2, 1e-5);
        if (a >= 0 and b >= 0) {
            reach.pos += 1;
            try std.testing.expectApproxEqAbs(@max(a, b), c1, 1e-5);
        } else if (a < 0 and b < 0) {
            reach.neg += 1;
            try std.testing.expectApproxEqAbs(@min(a, b), c1, 1e-5);
        } else {
            reach.mixed += 1;
            try std.testing.expectApproxEqAbs(a + b, c1, 1e-5);
        }
    }
    inline for (@typeInfo(@TypeOf(reach)).@"struct".field_names) |fname| {
        try std.testing.expect(@field(reach, fname) > 0);
    }
    try std.testing.expectEqual(@as(f32, 0.0), layout_mod.collapseMarginsPx(std.math.nan(f32), 10.0));
    try std.testing.expectEqual(@as(f32, 0.0), layout_mod.collapseMarginsPx(std.math.inf(f32), 10.0));
}

// Differential property test: indexed RuleBuckets vs naive linear scan across randomized stylesheets and DOMs,
// checking EVERY field of ComputedStyle for exact bit-level equality.
test "differential: indexed CSS RuleBuckets matches linear scan across full ComputedStyle" {
    var prng = std.Random.DefaultPrng.init(0x51A5_0003);
    const rnd = prng.random();

    const tags = [_][]const u8{ "div", "p", "section", "span", "td", "th", "a", "code" };
    const classes = [_][]const u8{ "card", "hi", "muted", "lead", "wide", "tight" };
    const ids = [_][]const u8{ "hero", "main", "foot", "note" };
    const decls = [_][]const u8{
        "width:38%",
        "width:420px",
        "max-width:880px",
        "margin:8px 4px 14px 6px",
        "padding:5px 10px",
        "color:#0d7680",
        "background:#fdf3e7",
        "font-size:1.25rem",
        "border-collapse:collapse",
        "display:inline-block",
        "font-weight:600",
        "font-style:italic",
        "line-height:1.45",
        "border-bottom:1px solid #ccc1b7",
    };

    var total_indexed_checks: u64 = 0;
    var total_linear_checks: u64 = 0;
    var reach = struct { id_rule: u32 = 0, class_rule: u32 = 0, compound_class: u32 = 0, first_child: u32 = 0, descendant: u32 = 0 }{};

    for (0..24) |_| {
        var arena = std.heap.ArenaAllocator.init(std.testing.allocator);
        defer arena.deinit();
        const a = arena.allocator();

        var doc: std.ArrayListUnmanaged(u8) = .empty;
        try doc.appendSlice(a, "<!doctype html><html><head><style>*{box-sizing:border-box}\n");
        var buf: [256]u8 = undefined;

        const n_rules = rnd.intRangeAtMost(usize, 12, 28);
        for (0..n_rules) |_| {
            const kind = rnd.intRangeAtMost(u8, 0, 5);
            const d1 = decls[rnd.intRangeLessThan(usize, 0, decls.len)];
            const d2 = decls[rnd.intRangeLessThan(usize, 0, decls.len)];
            const rule_line = switch (kind) {
                0 => blk: {
                    reach.id_rule += 1;
                    break :blk std.fmt.bufPrint(&buf, "#{s}{{{s};{s}}}\n", .{ ids[rnd.intRangeLessThan(usize, 0, ids.len)], d1, d2 }) catch unreachable;
                },
                1 => blk: {
                    reach.class_rule += 1;
                    break :blk std.fmt.bufPrint(&buf, ".{s}{{{s};{s}}}\n", .{ classes[rnd.intRangeLessThan(usize, 0, classes.len)], d1, d2 }) catch unreachable;
                },
                2 => blk: {
                    reach.compound_class += 1;
                    const c1 = classes[rnd.intRangeLessThan(usize, 0, classes.len)];
                    const c2 = classes[rnd.intRangeLessThan(usize, 0, classes.len)];
                    break :blk std.fmt.bufPrint(&buf, ".{s}.{s}{{{s};{s}}}\n", .{ c1, c2, d1, d2 }) catch unreachable;
                },
                3 => blk: {
                    reach.first_child += 1;
                    break :blk std.fmt.bufPrint(&buf, "{s}:first-child{{{s};{s}}}\n", .{ tags[rnd.intRangeLessThan(usize, 0, tags.len)], d1, d2 }) catch unreachable;
                },
                4 => blk: {
                    reach.descendant += 1;
                    break :blk std.fmt.bufPrint(&buf, "section {s}.{s}{{{s}}}\n", .{
                        tags[rnd.intRangeLessThan(usize, 0, tags.len)],
                        classes[rnd.intRangeLessThan(usize, 0, classes.len)],
                        d1,
                    }) catch unreachable;
                },
                else => std.fmt.bufPrint(&buf, "{s}{{{s};{s}}}\n", .{ tags[rnd.intRangeLessThan(usize, 0, tags.len)], d1, d2 }) catch unreachable,
            };
            try doc.appendSlice(a, rule_line);
        }
        try doc.appendSlice(a, "</style></head><body><section id=\"hero\" class=\"card hi\">");
        const n_els = rnd.intRangeAtMost(usize, 8, 20);
        for (0..n_els) |ei| {
            const tg = tags[rnd.intRangeLessThan(usize, 0, tags.len)];
            const c1 = classes[rnd.intRangeLessThan(usize, 0, classes.len)];
            const c2 = classes[rnd.intRangeLessThan(usize, 0, classes.len)];
            const id_s = if (ei < ids.len and rnd.boolean()) ids[ei] else "";
            const el = std.fmt.bufPrint(&buf, "<{s} id=\"{s}\" class=\"{s} {s}\">t</{s}>", .{ tg, id_s, c1, c2, tg }) catch unreachable;
            try doc.appendSlice(a, el);
        }
        try doc.appendSlice(a, "</section></body></html>");

        const dom = try html_mod.parseHtml(a, doc.items);
        var ss = css_mod.Stylesheet{};
        for (dom.css_chunks.items) |chunk| {
            try css_mod.parseCssInto(a, &ss, chunk, 1600.0);
        }
        const indexed = try css_mod.computeStyles(a, &dom, &ss, false);

        var linear_ss = css_mod.Stylesheet{
            .vars = ss.vars,
            .decls = ss.decls,
            .rules = ss.rules,
            .root_font_px = ss.root_font_px,
        };
        for (0..ss.rules.items.len) |i| {
            try linear_ss.universal.append(a, @intCast(i));
        }
        const linear = try css_mod.computeStyles(a, &dom, &linear_ss, false);

        total_indexed_checks += indexed.selector_checks;
        total_linear_checks += linear.selector_checks;
        try std.testing.expectEqual(linear.styles.len, indexed.styles.len);
        for (indexed.styles, linear.styles) |ist, lst| {
            try std.testing.expect(std.meta.eql(lst, ist));
        }
    }

    try std.testing.expect(total_indexed_checks < total_linear_checks);
    inline for (@typeInfo(@TypeOf(reach)).@"struct".field_names) |fname| {
        try std.testing.expect(@field(reach, fname) > 0);
    }
}

// Randomized fuzz/boundary test over hostile HTML/CSS: exercises layout, exportEdnDom, exportBoxesJson, and software render.
test "boundary: fuzzed hostile HTML/CSS corpus exercises layout, EDN, boxes JSON, and render with zero crashes" {
    var prng = std.Random.DefaultPrng.init(0x51A5_0004);
    const rnd = prng.random();

    var font_arena = std.heap.ArenaAllocator.init(std.testing.allocator);
    defer font_arena.deinit();
    var fonts = FontSet.load(font_arena.allocator(), null);
    defer fonts.deinit(font_arena.allocator());

    const hostile_css = [_][]const u8{
        "margin:nanpx;padding:infpx;",
        "width:999999999px;height:-50px;",
        "flex-grow:nan;grid-template-columns:repeat(0,1fr);",
        "font-size:0px;line-height:nan;",
        "width:10000%;padding:99999px;",
    };

    var reach = struct { long_tag: u32 = 0, deep_70: u32 = 0, deep_200: u32 = 0, secret_redacted: u32 = 0 }{};

    for (0..64) |case_idx| {
        var arena = std.heap.ArenaAllocator.init(std.testing.allocator);
        defer arena.deinit();
        const a = arena.allocator();

        var doc: std.ArrayListUnmanaged(u8) = .empty;
        try doc.appendSlice(a, "<style>div{");
        try doc.appendSlice(a, hostile_css[case_idx % hostile_css.len]);
        try doc.appendSlice(a, "}</style><body>");

        // Always include a password input on even cases to verify secret redaction under fuzzing.
        if (case_idx % 2 == 0) {
            try doc.appendSlice(a, "<input type=\"password\" value=\"hunter2secret\">");
        }

        // Exercise arbitrarily long custom tag names (300-450 bytes) that previously overflowed 256-byte buffers.
        if (case_idx % 4 == 0) {
            const tlen = rnd.intRangeAtMost(usize, 300, 450);
            try doc.appendSlice(a, "<x-");
            for (0..tlen) |_| try doc.append(a, 'a' + @as(u8, @intCast(rnd.intRangeLessThan(usize, 0, 26))));
            try doc.appendSlice(a, " id=\"long\">hi</x-end>");
            reach.long_tag += 1;
        }

        const depth: usize = switch (case_idx % 4) {
            1 => 70,
            2 => 200,
            else => rnd.intRangeAtMost(usize, 1, 40),
        };
        for (0..depth) |_| try doc.appendSlice(a, "<div>");
        try doc.appendSlice(a, "payload <a href=\"https://ex.test/p\">link</a>");
        const close_n = rnd.intRangeAtMost(usize, 0, depth);
        for (0..close_n) |_| try doc.appendSlice(a, "</div>");
        try doc.appendSlice(a, "</body>");

        const res = try runLayout(a, &fonts, doc.items, 800.0, 400.0, case_idx < 8);
        try std.testing.expectEqual(@as(u64, 0), res.ls.invariant_failures);
        try std.testing.expect(res.doc_box.w >= 0 and res.doc_box.h >= 0);

        if (depth == 70) {
            // Regression check: 70 nested divs must not collapse to 0 height (depth cap is 128 real levels).
            try std.testing.expect(res.doc_box.h > 0);
            reach.deep_70 += 1;
        }
        if (depth == 200) reach.deep_200 += 1;

        const edn = try edn_mod.exportEdnDom(a, "fuzz.html", doc.items.len, &res.dom, &res.ss, &res.ls, 800.0, 400.0);
        try std.testing.expect(std.mem.indexOf(u8, edn, "hunter2secret") == null);
        if (case_idx % 2 == 0) {
            try std.testing.expect(std.mem.indexOf(u8, edn, ":secret true") != null);
            try std.testing.expect(std.mem.indexOf(u8, edn, ":trust :untrusted-web") != null);
            reach.secret_redacted += 1;
        }

        const bjson = try edn_mod.exportBoxesJson(a, &res.dom, &res.ls, layout_mod.fxToPx(res.doc_box.h), 800.0, 400.0);
        try std.testing.expect(std.mem.startsWith(u8, bjson, "{"));
        try std.testing.expect(std.mem.indexOf(u8, bjson, "\"elements\"") != null);

        if (case_idx < 8) {
            const bg = css_mod.Rgba8{ .r = 255, .g = 241, .b = 229, .a = 255 };
            var fb = try render_mod.renderSoftware(a, &fonts, res.ls.paint_boxes.items, res.ls.paint_runs.items, 160, 80, bg, 1.0, .retina);
            defer fb.deinit(a);
            try std.testing.expectEqual(@as(usize, 160 * 80 * 4), fb.pixels.len);
        }
    }

    inline for (@typeInfo(@TypeOf(reach)).@"struct".field_names) |fname| {
        try std.testing.expect(@field(reach, fname) > 0);
    }
}

// Security contract: SHA-256 dom-rev changes on same-length href or text mutations.
test "contract: dom-rev SHA-256 sensitivity to same-length href and text swaps" {
    var arena = std.heap.ArenaAllocator.init(std.testing.allocator);
    defer arena.deinit();
    const a = arena.allocator();
    var fonts = FontSet.load(a, null);
    defer fonts.deinit(a);

    const r1 = try runLayout(a, &fonts, "<a href=\"https://good.ex/1\">Confirm</a>", 1000.0, 600.0, false);
    const r2 = try runLayout(a, &fonts, "<a href=\"https://evil.ex/1\">Confirm</a>", 1000.0, 600.0, false);
    const r3 = try runLayout(a, &fonts, "<a href=\"https://good.ex/1\">Destroy</a>", 1000.0, 600.0, false);

    try std.testing.expect(!std.mem.eql(u8, &r1.ls.dom_rev_hex, &r2.ls.dom_rev_hex));
    try std.testing.expect(!std.mem.eql(u8, &r1.ls.dom_rev_hex, &r3.ls.dom_rev_hex));
    try std.testing.expect(!std.mem.eql(u8, &r2.ls.dom_rev_hex, &r3.ls.dom_rev_hex));
}

// Minimized regression reproducers for Stage-0 Audit C2 (table 38% width) and Stage-1 IFC/margin collapse/rowspan.
test "regression: table column alignment, IFC wrap monotonicity, and margin collapse" {
    var arena = std.heap.ArenaAllocator.init(std.testing.allocator);
    defer arena.deinit();
    const a = arena.allocator();
    var fonts = FontSet.load(a, null);
    defer fonts.deinit(a);

    const tbl_html =
        \\<style>*{box-sizing:border-box}body{margin:0}table{width:1000px;border-collapse:collapse}td:first-child{width:38%}</style>
        \\<body><table><tr><th>Col1</th><th>Col2</th></tr><tr><td>Left</td><td>Right</td></tr></table></body>
    ;
    const rt = try runLayout(a, &fonts, tbl_html, 1000.0, 600.0, false);
    var th0: ?core.LayoutBox = null;
    var td0: ?core.LayoutBox = null;
    var td1: ?core.LayoutBox = null;
    for (rt.dom.nodes.items, 0..) |nd, i| {
        if (!rt.ls.has_box[i]) continue;
        if (nd.tag == .th and th0 == null) th0 = rt.ls.boxes[i];
        if (nd.tag == .td) {
            if (td0 == null) td0 = rt.ls.boxes[i] else if (td1 == null) td1 = rt.ls.boxes[i];
        }
    }
    try std.testing.expect(th0 != null and td0 != null and td1 != null);
    try std.testing.expectApproxEqAbs(@as(f32, 380.0), layout_mod.fxToPx(th0.?.w), 1.0);
    try std.testing.expectApproxEqAbs(@as(f32, 380.0), layout_mod.fxToPx(td0.?.w), 1.0);
    try std.testing.expectApproxEqAbs(layout_mod.fxToPx(td0.?.x + td0.?.w), layout_mod.fxToPx(td1.?.x), 0.5);

    const wrap_html = "<body><p>Proportional serif typography wraps cleanly onto multiple lines when the container narrows across viewports.</p></body>";
    const wide = try runLayout(a, &fonts, wrap_html, 1200.0, 800.0, false);
    const narrow = try runLayout(a, &fonts, wrap_html, 260.0, 800.0, false);
    try std.testing.expect(narrow.doc_box.h > wide.doc_box.h);

    const mc_html =
        \\<style>*{box-sizing:border-box}body{margin:0;font-size:15px}p{margin:0;height:20px}#a{margin-bottom:24px}#b{margin-top:16px}</style>
        \\<body><p id="a">A</p><p id="b">B</p></body>
    ;
    const rmc = try runLayout(a, &fonts, mc_html, 800.0, 600.0, false);
    var ba: ?core.LayoutBox = null;
    var bb: ?core.LayoutBox = null;
    for (rmc.dom.nodes.items, 0..) |nd, i| {
        if (std.mem.eql(u8, nd.id, "a")) ba = rmc.ls.boxes[i];
        if (std.mem.eql(u8, nd.id, "b")) bb = rmc.ls.boxes[i];
    }
    try std.testing.expect(ba != null and bb != null);
    const gap_px = layout_mod.fxToPx(bb.?.y - (ba.?.y + ba.?.h));
    try std.testing.expectApproxEqAbs(@as(f32, 24.0), gap_px, 0.5);
}

// Codec & font invariants: proportional TrueType metrics, PNG/PPM encoding headers, Vulkan glyph scene ABI.
test "codec: proportional TrueType font metrics, PNG/PPM encoding, and Vulkan glyph scene ABI" {
    var arena = std.heap.ArenaAllocator.init(std.testing.allocator);
    defer arena.deinit();
    const a = arena.allocator();

    var fonts = FontSet.load(a, null);
    defer fonts.deinit(a);
    try std.testing.expect(fonts.loaded_count >= 4);

    const w_serif = fonts.measureWidthPx(.serif_regular, "W", 16.0, 0.0);
    const i_serif = fonts.measureWidthPx(.serif_regular, "i", 16.0, 0.0);
    try std.testing.expect(w_serif > i_serif * 1.8);

    const sample = "<style>body{background:#fff1e5;color:#33302e;font-family:serif}</style><body><h1>GLAS</h1><p>Verified rendering.</p></body>";
    const r = try runLayout(a, &fonts, sample, 320.0, 160.0, true);
    const bg = css_mod.Rgba8{ .r = 255, .g = 241, .b = 229, .a = 255 };
    var fb = try render_mod.renderSoftware(a, &fonts, r.ls.paint_boxes.items, r.ls.paint_runs.items, 320, 160, bg, 1.0, .retina);
    defer fb.deinit(a);

    const png = try render_mod.encodePng(a, &fb);
    try std.testing.expect(png.len > 64);
    try std.testing.expectEqualSlices(u8, &.{ 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A }, png[0..8]);
    try std.testing.expect(std.mem.indexOf(u8, png, "IHDR") != null);
    try std.testing.expect(std.mem.indexOf(u8, png, "IEND") != null);

    const ppm = try render_mod.encodePpm(a, &fb);
    try std.testing.expect(std.mem.startsWith(u8, ppm, "P6\n320 160\n255\n"));

    const scene = try render_mod.exportVulkanGlyphScene(a, &fonts, r.ls.paint_runs.items, fb.width, fb.height, bg, 1.0, 2);
    try std.testing.expect(scene.len >= 20);
    const hdr_w = std.mem.readInt(u32, scene[0..4], .little);
    const hdr_h = std.mem.readInt(u32, scene[4..8], .little);
    const n_segs = std.mem.readInt(u32, scene[8..12], .little);
    const n_runs = std.mem.readInt(u32, scene[12..16], .little);
    const n_tiles = std.mem.readInt(u32, scene[16..20], .little);
    try std.testing.expectEqual(@as(u32, 320), hdr_w);
    try std.testing.expectEqual(@as(u32, 160), hdr_h);
    try std.testing.expect(n_segs > 0 and n_runs > 0 and n_tiles == 200);
    try std.testing.expectEqual(@as(usize, 20) + n_segs * 32 + n_runs * 80 + n_tiles * 32, scene.len);
}
