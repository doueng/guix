const std = @import("std");
const html_mod = @import("html.zig");
const css_mod = @import("css.zig");
const layout_mod = @import("layout.zig");

const DomTree = html_mod.DomTree;
const NO_NODE = html_mod.NO_NODE;
const Stylesheet = css_mod.Stylesheet;
const LayoutState = layout_mod.LayoutState;

fn writeEscaped(buf: *std.ArrayListUnmanaged(u8), alloc: std.mem.Allocator, s: []const u8) !void {
    try buf.append(alloc, '"');
    for (s) |c| {
        switch (c) {
            '"' => try buf.appendSlice(alloc, "\\\""),
            '\\' => try buf.appendSlice(alloc, "\\\\"),
            '\n' => try buf.appendSlice(alloc, "\\n"),
            '\r' => {},
            '\t' => try buf.append(alloc, ' '),
            else => if (c >= 0x20) try buf.append(alloc, c),
        }
    }
    try buf.append(alloc, '"');
}

fn collectSubtreeText(dom: *const DomTree, nid: u32, out: *std.ArrayListUnmanaged(u8), alloc: std.mem.Allocator, limit: usize, depth: u32) !void {
    if (out.items.len >= limit or depth >= layout_mod.MAX_LAYOUT_DEPTH) return;
    const nd = &dom.nodes.items[nid];
    if (layout_mod.isSecretInput(nd)) return;
    if (nd.tag == .text) {
        const trimmed = std.mem.trim(u8, nd.text, " \t\r\n");
        if (trimmed.len == 0) return;
        if (out.items.len > 0 and out.items[out.items.len - 1] != ' ') try out.append(alloc, ' ');
        const take = @min(trimmed.len, limit - out.items.len);
        try out.appendSlice(alloc, trimmed[0..take]);
        return;
    }
    var c = nd.first_child;
    while (c != NO_NODE and out.items.len < limit) : (c = dom.nodes.items[c].next_sibling) {
        try collectSubtreeText(dom, c, out, alloc, limit, depth + 1);
    }
}

pub fn exportEdnDom(
    alloc: std.mem.Allocator,
    source_path: []const u8,
    html_bytes: usize,
    dom: *const DomTree,
    ss: *const Stylesheet,
    ls: *const LayoutState,
    viewport_w: f32,
    viewport_h: f32,
) ![]const u8 {
    var out: std.ArrayListUnmanaged(u8) = .empty;
    try out.ensureTotalCapacity(alloc, @max(@as(usize, 512), html_bytes * 2));
    var scratch: std.ArrayListUnmanaged(u8) = .empty;

    try out.appendSlice(alloc, "{:schema :glas.dom/v1\n :source ");
    try writeEscaped(&out, alloc, source_path);
    try out.appendSlice(alloc, "\n :title ");
    try writeEscaped(&out, alloc, dom.title_text);

    var tmp: [360]u8 = undefined;
    const hdr = std.fmt.bufPrint(
        &tmp,
        "\n :dom-rev \"{s}\"\n :dom-rev-alg :sha256-128\n :viewport {{:logical-w {d:.0} :logical-h {d:.0} :scale 1.6 :phys-w {d:.0} :phys-h {d:.0}}}\n :stats {{:html-bytes {d} :dom-nodes {d} :css-rules {d} :layout-boxes {d} :malm-calls {d} :box-sign-failures {d}}}\n :nodes [\n",
        .{
            ls.dom_rev_hex[0..32],
            viewport_w,
            viewport_h,
            viewport_w * 1.6,
            viewport_h * 1.6,
            html_bytes,
            dom.nodes.items.len,
            ss.rules.items.len,
            ls.boxes_laid_out,
            ls.malm_calls,
            ls.invariant_failures,
        },
    ) catch unreachable;
    try out.appendSlice(alloc, hdr);

    for (dom.nodes.items, 0..) |*nd, idx| {
        const nid: u32 = @intCast(idx);
        if (!ls.has_box[nid] or nd.tag == .text or nd.tag == .document) continue;
        const b = ls.boxes[nid];
        const is_interesting = switch (nd.tag) {
            .h1, .h2, .h3, .h4, .a, .table, .tr, .th, .td, .section, .nav, .article, .main_el, .p, .li, .figure, .form, .input, .button => true,
            else => nd.id.len > 0,
        };
        if (!is_interesting) continue;

        const secret = layout_mod.isSecretInput(nd);
        scratch.items.len = 0;
        if (!secret and (nd.tag == .h1 or nd.tag == .h2 or nd.tag == .h3 or nd.tag == .h4 or
            nd.tag == .a or nd.tag == .th or nd.tag == .td or nd.tag == .button))
        {
            try collectSubtreeText(dom, nid, &scratch, alloc, 240, 0);
        }

        const line = std.fmt.bufPrint(
            &tmp,
            "  {{:id {d} :parent {d} :tag :",
            .{
                nid,
                if (nd.parent == NO_NODE) @as(i64, -1) else @as(i64, nd.parent),
            },
        ) catch unreachable;
        try out.appendSlice(alloc, line);
        // Sanitize arbitrary untrusted tag names into a valid EDN keyword without fixed-buffer limits.
        for (nd.tag_name) |ch| {
            if (std.ascii.isAlphanumeric(ch) or ch == '-' or ch == '_') {
                try out.append(alloc, std.ascii.toLower(ch));
            }
        }
        const box_part = std.fmt.bufPrint(
            &tmp,
            " :trust :untrusted-web :box {{:x {d:.1} :y {d:.1} :w {d:.1} :h {d:.1}}}",
            .{
                layout_mod.fxToPx(b.x),
                layout_mod.fxToPx(b.y),
                layout_mod.fxToPx(b.w),
                layout_mod.fxToPx(b.h),
            },
        ) catch unreachable;
        try out.appendSlice(alloc, box_part);

        if (secret) try out.appendSlice(alloc, " :secret true");
        if (nd.id.len > 0) {
            try out.appendSlice(alloc, " :dom-id ");
            try writeEscaped(&out, alloc, nd.id);
        }
        if (nd.href.len > 0) {
            try out.appendSlice(alloc, " :href ");
            try writeEscaped(&out, alloc, nd.href);
        }
        if (nd.form_action.len > 0) {
            try out.appendSlice(alloc, " :action ");
            try writeEscaped(&out, alloc, nd.form_action);
        }
        if (nd.input_type.len > 0) {
            try out.appendSlice(alloc, " :input-type ");
            try writeEscaped(&out, alloc, nd.input_type);
        }
        if (nd.input_name.len > 0) {
            try out.appendSlice(alloc, " :name ");
            try writeEscaped(&out, alloc, nd.input_name);
        }
        if (!secret and scratch.items.len > 0) {
            try out.appendSlice(alloc, " :text ");
            try writeEscaped(&out, alloc, scratch.items);
        }
        try out.appendSlice(alloc, "}\n");
    }

    try out.appendSlice(alloc, " ]}\n");
    return out.items;
}

fn emitBoxJsonSubtree(
    alloc: std.mem.Allocator,
    dom: *const DomTree,
    ls: *const LayoutState,
    nid: u32,
    path_buf: *std.ArrayListUnmanaged(u8),
    out: *std.ArrayListUnmanaged(u8),
    first: *bool,
    depth: u32,
) !void {
    if (depth >= layout_mod.MAX_LAYOUT_DEPTH) return;
    const nd = &dom.nodes.items[nid];
    if (nd.tag == .text or nd.tag == .document) return;
    if (ls.styles[nid].display == .none) return;

    if (ls.has_box[nid]) {
        const b = ls.boxes[nid];
        if (!first.*) try out.appendSlice(alloc, ",\n");
        first.* = false;
        try out.appendSlice(alloc, "    {\"path\":");
        try writeEscaped(out, alloc, path_buf.items);
        try out.appendSlice(alloc, ",\"tag\":");
        try writeEscaped(out, alloc, nd.tag_name);
        var tmp: [128]u8 = undefined;
        const coords = std.fmt.bufPrint(
            &tmp,
            ",\"x\":{d:.2},\"y\":{d:.2},\"w\":{d:.2},\"h\":{d:.2}}}",
            .{
                layout_mod.fxToPx(b.x),
                layout_mod.fxToPx(b.y),
                layout_mod.fxToPx(b.w),
                layout_mod.fxToPx(b.h),
            },
        ) catch unreachable;
        try out.appendSlice(alloc, coords);
    }

    var eidx: u32 = 0;
    var c = nd.first_child;
    const saved_len = path_buf.items.len;
    var idx_buf: [16]u8 = undefined;
    while (c != NO_NODE) : (c = dom.nodes.items[c].next_sibling) {
        const cnd = &dom.nodes.items[c];
        if (cnd.tag == .text or cnd.tag == .style or cnd.tag == .script) continue;
        path_buf.items.len = saved_len;
        if (saved_len > 0) try path_buf.append(alloc, '/');
        const idx_s = std.fmt.bufPrint(&idx_buf, "{d}", .{eidx}) catch unreachable;
        try path_buf.appendSlice(alloc, idx_s);
        eidx += 1;
        try emitBoxJsonSubtree(alloc, dom, ls, c, path_buf, out, first, depth + 1);
    }
    path_buf.items.len = saved_len;
}

pub fn exportBoxesJson(
    alloc: std.mem.Allocator,
    dom: *const DomTree,
    ls: *const LayoutState,
    doc_height_px: f32,
    viewport_w: f32,
    viewport_h: f32,
) ![]const u8 {
    var out: std.ArrayListUnmanaged(u8) = .empty;
    try out.ensureTotalCapacity(alloc, dom.nodes.items.len * 64);

    var tmp: [256]u8 = undefined;
    const hdr = std.fmt.bufPrint(
        &tmp,
        "{{\n  \"doc_height\": {d:.2},\n  \"viewport_w\": {d:.1},\n  \"viewport_h\": {d:.1},\n  \"dom_rev\": \"{s}\",\n  \"elements\": [\n",
        .{ doc_height_px, viewport_w, viewport_h, ls.dom_rev_hex[0..32] },
    ) catch unreachable;
    try out.appendSlice(alloc, hdr);

    var first = true;
    const root_el = if (dom.body_id != NO_NODE) dom.body_id else 0;
    var path_buf: std.ArrayListUnmanaged(u8) = .empty;
    try path_buf.appendSlice(alloc, "body");
    try emitBoxJsonSubtree(alloc, dom, ls, root_el, &path_buf, &out, &first, 0);

    try out.appendSlice(alloc, "\n  ]\n}\n");
    return out.items;
}
