//! GLAS Prototype B — Clean-Room Zig 0.17.1 HTML5 + CSS + Malm-Verified Layout + EDN-DOM Engine
//! Directly imports and invokes the Z3-verified `css_box_core_malm.zig` layout solver
//! on real ~/guix/docs/ HTML pages, measuring exact parse/cascade/layout/EDN timings,
//! arena footprint (KB), kernel VmRSS/VmHWM (KB), and emitting zero-copy EDN for `snabb`.

const std = @import("std");
const linux = std.os.linux;
const core = @import("css_box_core_malm.zig");

const FX: f32 = @floatFromInt(core.FX_SCALE);

fn monoNs() u64 {
    var ts: linux.timespec = undefined;
    _ = linux.clock_gettime(.MONOTONIC, &ts);
    return @as(u64, @intCast(ts.sec)) * 1_000_000_000 + @as(u64, @intCast(ts.nsec));
}

fn pxToFx(px: f32) i32 {
    if (!std.math.isFinite(px) or px <= 0.0) return 0;
    const scaled = px * FX;
    if (!std.math.isFinite(scaled) or scaled >= @as(f32, @floatFromInt(core.MAX_DIM))) return core.MAX_DIM;
    return @intFromFloat(@round(scaled));
}

fn insetToFx(px: f32) i32 {
    if (!std.math.isFinite(px) or px <= 0.0) return 0;
    const scaled = px * FX;
    if (!std.math.isFinite(scaled) or scaled >= @as(f32, @floatFromInt(core.MAX_INSET))) return core.MAX_INSET;
    return @intFromFloat(@round(scaled));
}

fn fxToPx(fx: i32) f32 {
    return @as(f32, @floatFromInt(fx)) / FX;
}

/// Counting allocator wrapper over page_allocator to measure exact arena bytes allocated.
const CountingAllocator = struct {
    child: std.mem.Allocator,
    bytes_live: usize = 0,
    bytes_peak: usize = 0,
    alloc_count: usize = 0,

    fn allocator(self: *CountingAllocator) std.mem.Allocator {
        return .{
            .ptr = self,
            .vtable = &.{
                .alloc = allocFn,
                .resize = resizeFn,
                .remap = remapFn,
                .free = freeFn,
            },
        };
    }

    fn allocFn(ctx: *anyopaque, len: usize, alignment: std.mem.Alignment, ret_addr: usize) ?[*]u8 {
        const self: *CountingAllocator = @ptrCast(@alignCast(ctx));
        const res = self.child.rawAlloc(len, alignment, ret_addr) orelse return null;
        self.bytes_live += len;
        if (self.bytes_live > self.bytes_peak) self.bytes_peak = self.bytes_live;
        self.alloc_count += 1;
        return res;
    }

    fn resizeFn(ctx: *anyopaque, memory: []u8, alignment: std.mem.Alignment, new_len: usize, ret_addr: usize) bool {
        const self: *CountingAllocator = @ptrCast(@alignCast(ctx));
        if (!self.child.rawResize(memory, alignment, new_len, ret_addr)) return false;
        if (new_len >= memory.len) {
            self.bytes_live += (new_len - memory.len);
            if (self.bytes_live > self.bytes_peak) self.bytes_peak = self.bytes_live;
        } else {
            self.bytes_live -= (memory.len - new_len);
        }
        return true;
    }

    fn remapFn(ctx: *anyopaque, memory: []u8, alignment: std.mem.Alignment, new_len: usize, ret_addr: usize) ?[*]u8 {
        const self: *CountingAllocator = @ptrCast(@alignCast(ctx));
        const res = self.child.rawRemap(memory, alignment, new_len, ret_addr) orelse return null;
        if (new_len >= memory.len) {
            self.bytes_live += (new_len - memory.len);
            if (self.bytes_live > self.bytes_peak) self.bytes_peak = self.bytes_live;
        } else {
            self.bytes_live -= (memory.len - new_len);
        }
        return res;
    }

    fn freeFn(ctx: *anyopaque, memory: []u8, alignment: std.mem.Alignment, ret_addr: usize) void {
        const self: *CountingAllocator = @ptrCast(@alignCast(ctx));
        self.bytes_live -|= memory.len;
        self.child.rawFree(memory, alignment, ret_addr);
    }
};

// ============================================================================
// 1. HTML5 DOM Representation (Flat Indexed Arena, Zero Per-Node Malloc)
// ============================================================================

const NO_NODE: u32 = std.math.maxInt(u32);

const TagKind = enum(u8) {
    document,
    text,
    html,
    head,
    body,
    title,
    meta,
    link,
    style,
    script,
    main_el,
    article,
    section,
    nav,
    footer,
    header,
    aside,
    div,
    p,
    h1,
    h2,
    h3,
    h4,
    h5,
    h6,
    ul,
    ol,
    li,
    table,
    thead,
    tbody,
    tfoot,
    tr,
    th,
    td,
    a,
    span,
    code,
    pre,
    b,
    strong,
    em,
    i_el,
    br,
    hr,
    figure,
    figcaption,
    details,
    summary,
    svg,
    img,
    form,
    input,
    button,
    label,
    other,
};

fn classifyTag(raw: []const u8) TagKind {
    var buf: [16]u8 = undefined;
    if (raw.len == 0 or raw.len > buf.len) return .other;
    for (raw, 0..) |c, idx| buf[idx] = std.ascii.toLower(c);
    const s = buf[0..raw.len];
    const map = std.StaticStringMap(TagKind).initComptime(.{
        .{ "html", .html },       .{ "head", .head },         .{ "body", .body },
        .{ "title", .title },     .{ "meta", .meta },         .{ "link", .link },
        .{ "style", .style },     .{ "script", .script },     .{ "main", .main_el },
        .{ "article", .article }, .{ "section", .section },   .{ "nav", .nav },
        .{ "footer", .footer },   .{ "header", .header },     .{ "aside", .aside },
        .{ "div", .div },         .{ "p", .p },               .{ "h1", .h1 },
        .{ "h2", .h2 },           .{ "h3", .h3 },             .{ "h4", .h4 },
        .{ "h5", .h5 },           .{ "h6", .h6 },             .{ "ul", .ul },
        .{ "ol", .ol },           .{ "li", .li },             .{ "table", .table },
        .{ "thead", .thead },     .{ "tbody", .tbody },       .{ "tfoot", .tfoot },
        .{ "tr", .tr },           .{ "th", .th },             .{ "td", .td },
        .{ "a", .a },             .{ "span", .span },         .{ "code", .code },
        .{ "pre", .pre },         .{ "b", .b },               .{ "strong", .strong },
        .{ "em", .em },           .{ "i", .i_el },            .{ "br", .br },
        .{ "hr", .hr },           .{ "figure", .figure },     .{ "figcaption", .figcaption },
        .{ "details", .details }, .{ "summary", .summary },   .{ "svg", .svg },
        .{ "img", .img },         .{ "form", .form },         .{ "input", .input },
        .{ "button", .button },   .{ "label", .label },
    });
    return map.get(s) orelse .other;
}

fn isVoidTag(name: []const u8) bool {
    var buf: [16]u8 = undefined;
    if (name.len == 0 or name.len > buf.len) return false;
    for (name, 0..) |c, idx| buf[idx] = std.ascii.toLower(c);
    const s = buf[0..name.len];
    const voids = [_][]const u8{
        "area", "base", "br", "col", "embed", "hr", "img", "input",
        "link", "meta", "param", "source", "track", "wbr",
    };
    for (voids) |v| {
        if (std.mem.eql(u8, s, v)) return true;
    }
    return false;
}

const DomNode = struct {
    tag: TagKind,
    tag_name: []const u8,
    id: []const u8 = "",
    class_attr: []const u8 = "",
    href: []const u8 = "",
    inline_style: []const u8 = "",
    aria_label: []const u8 = "",
    input_type: []const u8 = "",
    input_name: []const u8 = "",
    input_value: []const u8 = "",
    form_action: []const u8 = "",
    viewbox_h: f32 = 0.0,
    viewbox_w: f32 = 0.0,
    text: []const u8 = "",
    parent: u32 = NO_NODE,
    first_child: u32 = NO_NODE,
    last_child: u32 = NO_NODE,
    next_sibling: u32 = NO_NODE,
    child_index: u32 = 0,
    attr_count: u16 = 0,
};

const DomTree = struct {
    nodes: std.ArrayListUnmanaged(DomNode) = .empty,
    css_chunks: std.ArrayListUnmanaged([]const u8) = .empty,
    title_text: []const u8 = "",

    fn addNode(self: *DomTree, alloc: std.mem.Allocator, parent: u32, node: DomNode) !u32 {
        const idx: u32 = @intCast(self.nodes.items.len);
        var n = node;
        n.parent = parent;
        if (parent != NO_NODE) {
            var p = &self.nodes.items[parent];
            if (p.first_child == NO_NODE) {
                p.first_child = idx;
                p.last_child = idx;
                n.child_index = 0;
            } else {
                const prev = &self.nodes.items[p.last_child];
                prev.next_sibling = idx;
                n.child_index = prev.child_index + 1;
                p.last_child = idx;
            }
        }
        try self.nodes.append(alloc, n);
        return idx;
    }
};

fn decodeEntitiesIfNeeded(alloc: std.mem.Allocator, raw: []const u8) ![]const u8 {
    if (std.mem.indexOfScalar(u8, raw, '&') == null) return raw;
    var out: std.ArrayListUnmanaged(u8) = .empty;
    try out.ensureTotalCapacity(alloc, raw.len);
    var i: usize = 0;
    while (i < raw.len) {
        if (raw[i] == '&') {
            if (std.mem.indexOfScalarPos(u8, raw, i + 1, ';')) |semi| {
                if (semi - i <= 10) {
                    const ent = raw[i + 1 .. semi];
                    if (std.mem.eql(u8, ent, "amp")) {
                        try out.append(alloc, '&');
                        i = semi + 1;
                        continue;
                    } else if (std.mem.eql(u8, ent, "lt")) {
                        try out.append(alloc, '<');
                        i = semi + 1;
                        continue;
                    } else if (std.mem.eql(u8, ent, "gt")) {
                        try out.append(alloc, '>');
                        i = semi + 1;
                        continue;
                    } else if (std.mem.eql(u8, ent, "quot")) {
                        try out.append(alloc, '"');
                        i = semi + 1;
                        continue;
                    } else if (std.mem.eql(u8, ent, "nbsp")) {
                        try out.append(alloc, ' ');
                        i = semi + 1;
                        continue;
                    } else if (std.mem.eql(u8, ent, "mdash")) {
                        try out.appendSlice(alloc, "\xe2\x80\x94");
                        i = semi + 1;
                        continue;
                    } else if (std.mem.eql(u8, ent, "ndash")) {
                        try out.appendSlice(alloc, "\xe2\x80\x93");
                        i = semi + 1;
                        continue;
                    } else if (std.mem.eql(u8, ent, "ldquo") or std.mem.eql(u8, ent, "rdquo")) {
                        try out.append(alloc, '"');
                        i = semi + 1;
                        continue;
                    } else if (std.mem.eql(u8, ent, "rsquo") or std.mem.eql(u8, ent, "#39")) {
                        try out.append(alloc, '\'');
                        i = semi + 1;
                        continue;
                    }
                }
            }
        }
        try out.append(alloc, raw[i]);
        i += 1;
    }
    return out.items;
}

fn parseHtml(alloc: std.mem.Allocator, html: []const u8) !DomTree {
    var dom = DomTree{};
    try dom.nodes.ensureTotalCapacity(alloc, @max(@as(usize, 256), html.len / 28));
    const root_id = try dom.addNode(alloc, NO_NODE, .{ .tag = .document, .tag_name = "#document" });

    var stack: std.ArrayListUnmanaged(u32) = .empty;
    try stack.ensureTotalCapacity(alloc, 64);
    try stack.append(alloc, root_id);

    var i: usize = 0;
    const n = html.len;
    var svg_depth: u32 = 0;

    while (i < n) {
        if (html[i] == '<') {
            // Comment <!-- ... -->
            if (i + 4 <= n and std.mem.eql(u8, html[i .. i + 4], "<!--")) {
                if (std.mem.indexOfPos(u8, html, i + 4, "-->")) |end_c| {
                    i = end_c + 3;
                } else break;
                continue;
            }
            // DOCTYPE or processing instruction
            if (i + 1 < n and (html[i + 1] == '!' or html[i + 1] == '?')) {
                if (std.mem.indexOfScalarPos(u8, html, i + 2, '>')) |gt| {
                    i = gt + 1;
                } else break;
                continue;
            }
            // End tag </...>
            if (i + 1 < n and html[i + 1] == '/') {
                var j = i + 2;
                while (j < n and html[j] != '>' and !std.ascii.isWhitespace(html[j])) : (j += 1) {}
                const close_name = html[i + 2 .. j];
                const close_kind = classifyTag(close_name);
                if (std.mem.indexOfScalarPos(u8, html, j, '>')) |gt| {
                    i = gt + 1;
                } else i = n;

                if (close_kind == .svg and svg_depth > 0) svg_depth -= 1;

                // Pop back to matching open element (bounded search to keep O(N))
                var k: usize = stack.items.len;
                while (k > 1) {
                    k -= 1;
                    const nid = stack.items[k];
                    const nd = dom.nodes.items[nid];
                    if ((close_kind != .other and nd.tag == close_kind) or
                        std.ascii.eqlIgnoreCase(nd.tag_name, close_name))
                    {
                        stack.items.len = k;
                        break;
                    }
                }
                continue;
            }
            // Start tag <tag ...>
            if (i + 1 < n and std.ascii.isAlphabetic(html[i + 1])) {
                var j = i + 1;
                while (j < n and html[j] != '>' and html[j] != '/' and !std.ascii.isWhitespace(html[j])) : (j += 1) {}
                const tag_name = html[i + 1 .. j];
                const tag_kind = classifyTag(tag_name);

                var id_val: []const u8 = "";
                var cls_val: []const u8 = "";
                var href_val: []const u8 = "";
                var sty_val: []const u8 = "";
                var aria_val: []const u8 = "";
                var type_val: []const u8 = "";
                var name_val: []const u8 = "";
                var val_attr: []const u8 = "";
                var action_val: []const u8 = "";
                var vb_w: f32 = 0.0;
                var vb_h: f32 = 0.0;
                var attr_count: u16 = 0;
                var self_closing = false;

                // Parse attributes
                while (j < n) {
                    while (j < n and std.ascii.isWhitespace(html[j])) : (j += 1) {}
                    if (j >= n) break;
                    if (html[j] == '>') {
                        j += 1;
                        break;
                    }
                    if (html[j] == '/' and j + 1 < n and html[j + 1] == '>') {
                        self_closing = true;
                        j += 2;
                        break;
                    }
                    const a_start = j;
                    while (j < n and html[j] != '=' and html[j] != '>' and html[j] != '/' and !std.ascii.isWhitespace(html[j])) : (j += 1) {}
                    const a_name = html[a_start..j];
                    while (j < n and std.ascii.isWhitespace(html[j])) : (j += 1) {}
                    var a_val: []const u8 = "";
                    if (j < n and html[j] == '=') {
                        j += 1;
                        while (j < n and std.ascii.isWhitespace(html[j])) : (j += 1) {}
                        if (j < n and (html[j] == '"' or html[j] == '\'')) {
                            const q = html[j];
                            j += 1;
                            const v_start = j;
                            while (j < n and html[j] != q) : (j += 1) {}
                            a_val = html[v_start..j];
                            if (j < n) j += 1;
                        } else {
                            const v_start = j;
                            while (j < n and !std.ascii.isWhitespace(html[j]) and html[j] != '>') : (j += 1) {}
                            a_val = html[v_start..j];
                        }
                    }
                    if (a_name.len > 0) {
                        attr_count +|= 1;
                        if (std.ascii.eqlIgnoreCase(a_name, "id")) {
                            id_val = a_val;
                        } else if (std.ascii.eqlIgnoreCase(a_name, "class")) {
                            cls_val = a_val;
                        } else if (std.ascii.eqlIgnoreCase(a_name, "href")) {
                            href_val = a_val;
                        } else if (std.ascii.eqlIgnoreCase(a_name, "style")) {
                            sty_val = a_val;
                        } else if (std.ascii.eqlIgnoreCase(a_name, "aria-label")) {
                            aria_val = a_val;
                        } else if (std.ascii.eqlIgnoreCase(a_name, "type")) {
                            type_val = a_val;
                        } else if (std.ascii.eqlIgnoreCase(a_name, "name")) {
                            name_val = a_val;
                        } else if (std.ascii.eqlIgnoreCase(a_name, "value")) {
                            val_attr = a_val;
                        } else if (std.ascii.eqlIgnoreCase(a_name, "action")) {
                            action_val = a_val;
                        } else if (std.ascii.eqlIgnoreCase(a_name, "viewBox")) {
                            var it = std.mem.tokenizeAny(u8, a_val, " ,");
                            _ = it.next();
                            _ = it.next();
                            if (it.next()) |ws| {
                                const wv = std.fmt.parseFloat(f32, ws) catch 0.0;
                                if (std.math.isFinite(wv) and wv > 0.0) vb_w = wv;
                            }
                            if (it.next()) |hs| {
                                const hv = std.fmt.parseFloat(f32, hs) catch 0.0;
                                if (std.math.isFinite(hv) and hv > 0.0) vb_h = hv;
                            }
                        }
                    }
                }
                i = j;

                // HTML5 implicit closing rules (keeps tree clean on omitted </p>, </li>, </td>, </tr>, </head>)
                if (stack.items.len > 1 and svg_depth == 0) {
                    const top_tag = dom.nodes.items[stack.items[stack.items.len - 1]].tag;
                    if (tag_kind == .body and top_tag == .head) {
                        stack.items.len -= 1;
                    } else if (tag_kind == .li and top_tag == .li) {
                        stack.items.len -= 1;
                    } else if ((tag_kind == .td or tag_kind == .th) and (top_tag == .td or top_tag == .th)) {
                        stack.items.len -= 1;
                    } else if (tag_kind == .tr) {
                        while (stack.items.len > 1) {
                            const t = dom.nodes.items[stack.items[stack.items.len - 1]].tag;
                            if (t == .td or t == .th or t == .tr) {
                                stack.items.len -= 1;
                                if (t == .tr) break;
                            } else break;
                        }
                    } else if (top_tag == .p and (tag_kind == .p or tag_kind == .div or tag_kind == .h1 or
                        tag_kind == .h2 or tag_kind == .h3 or tag_kind == .ul or tag_kind == .ol or
                        tag_kind == .table or tag_kind == .section or tag_kind == .pre or tag_kind == .figure))
                    {
                        stack.items.len -= 1;
                    }
                }

                const parent_id = stack.items[stack.items.len - 1];
                const nid = try dom.addNode(alloc, parent_id, .{
                    .tag = tag_kind,
                    .tag_name = tag_name,
                    .id = id_val,
                    .class_attr = cls_val,
                    .href = href_val,
                    .inline_style = sty_val,
                    .aria_label = aria_val,
                    .input_type = type_val,
                    .input_name = name_val,
                    .input_value = val_attr,
                    .form_action = action_val,
                    .viewbox_w = vb_w,
                    .viewbox_h = vb_h,
                    .attr_count = attr_count,
                });

                // Rawtext elements (<style>, <script>) consume verbatim until matching close tag
                if (tag_kind == .style or tag_kind == .script) {
                    const end_needle = if (tag_kind == .style) "</style>" else "</script>";
                    const raw_start = i;
                    var raw_end = n;
                    var scan = i;
                    while (scan + end_needle.len <= n) : (scan += 1) {
                        if (html[scan] == '<' and html[scan + 1] == '/' and
                            std.ascii.eqlIgnoreCase(html[scan .. scan + end_needle.len], end_needle))
                        {
                            raw_end = scan;
                            i = scan + end_needle.len;
                            break;
                        }
                    } else {
                        i = n;
                    }
                    const raw_body = html[raw_start..raw_end];
                    if (tag_kind == .style and raw_body.len > 0) {
                        try dom.css_chunks.append(alloc, raw_body);
                    }
                    dom.nodes.items[nid].text = raw_body;
                    continue;
                }

                if (!self_closing and !isVoidTag(tag_name)) {
                    try stack.append(alloc, nid);
                    if (tag_kind == .svg) svg_depth += 1;
                }
                continue;
            }
        }

        // Text run
        const t_start = i;
        if (html[i] == '<') i += 1;
        while (i < n and html[i] != '<') : (i += 1) {}
        const raw_text = html[t_start..i];
        const trimmed = std.mem.trim(u8, raw_text, " \t\r\n");
        if (trimmed.len > 0) {
            const parent_id = stack.items[stack.items.len - 1];
            const decoded = try decodeEntitiesIfNeeded(alloc, trimmed);
            if (dom.nodes.items[parent_id].tag == .title and dom.title_text.len == 0) {
                dom.title_text = decoded;
            }
            // Skip internal SVG text clutter from dominating document flow unless needed
            if (svg_depth == 0) {
                _ = try dom.addNode(alloc, parent_id, .{
                    .tag = .text,
                    .tag_name = "#text",
                    .text = decoded,
                });
            }
        }
    }

    return dom;
}

// ============================================================================
// 2. CSS Parser, Custom Properties (--var), @media Evaluator & Cascade Matcher
// ============================================================================

const CssVar = struct {
    name: []const u8,
    val: []const u8,
};

const CssDecl = struct {
    prop: []const u8,
    val: []const u8,
};

const SimpleSelector = struct {
    tag: []const u8 = "", // "" or "*" means wildcard
    id: []const u8 = "",
    class1: []const u8 = "",
    class2: []const u8 = "",
    first_child: bool = false,
    unsupported_pseudo: bool = false, // e.g. :hover
};

const ComplexSelector = struct {
    target: SimpleSelector,
    ancestor: ?SimpleSelector = null,
    spec_id: u16 = 0,
    spec_cls: u16 = 0,
    spec_tag: u16 = 0,
};

const CssRule = struct {
    sel: ComplexSelector,
    decls_start: u32,
    decls_len: u32,
    order: u32,
};

const Stylesheet = struct {
    vars: std.ArrayListUnmanaged(CssVar) = .empty,
    decls: std.ArrayListUnmanaged(CssDecl) = .empty,
    rules: std.ArrayListUnmanaged(CssRule) = .empty,

    fn lookupVar(self: *const Stylesheet, name: []const u8) ?[]const u8 {
        var idx = self.vars.items.len;
        while (idx > 0) {
            idx -= 1;
            if (std.mem.eql(u8, self.vars.items[idx].name, name)) return self.vars.items[idx].val;
        }
        return null;
    }
};

fn parseSimpleSelector(raw: []const u8) SimpleSelector {
    var s = SimpleSelector{};
    const t = std.mem.trim(u8, raw, " \t\r\n");
    if (t.len == 0) return s;

    var i: usize = 0;
    while (i < t.len) {
        if (t[i] == '.') {
            i += 1;
            const st = i;
            while (i < t.len and t[i] != '.' and t[i] != '#' and t[i] != ':') : (i += 1) {}
            if (s.class1.len == 0) s.class1 = t[st..i] else s.class2 = t[st..i];
        } else if (t[i] == '#') {
            i += 1;
            const st = i;
            while (i < t.len and t[i] != '.' and t[i] != '#' and t[i] != ':') : (i += 1) {}
            s.id = t[st..i];
        } else if (t[i] == ':') {
            i += 1;
            const st = i;
            while (i < t.len and t[i] != '.' and t[i] != '#' and t[i] != ':') : (i += 1) {}
            const pseudo = t[st..i];
            if (std.mem.eql(u8, pseudo, "first-child")) {
                s.first_child = true;
            } else if (!std.mem.eql(u8, pseudo, "root")) {
                s.unsupported_pseudo = true;
            }
        } else {
            const st = i;
            while (i < t.len and t[i] != '.' and t[i] != '#' and t[i] != ':') : (i += 1) {}
            s.tag = t[st..i];
        }
    }
    return s;
}

fn parseComplexSelector(raw: []const u8) ComplexSelector {
    var parts_buf: [4][]const u8 = undefined;
    var pcount: usize = 0;
    var it = std.mem.tokenizeAny(u8, raw, " \t\r\n>");
    while (it.next()) |tok| {
        if (pcount < parts_buf.len) {
            parts_buf[pcount] = tok;
            pcount += 1;
        }
    }
    if (pcount == 0) return .{ .target = .{} };
    const tgt = parseSimpleSelector(parts_buf[pcount - 1]);
    var anc: ?SimpleSelector = null;
    if (pcount >= 2) {
        anc = parseSimpleSelector(parts_buf[pcount - 2]);
    }
    var cs = ComplexSelector{ .target = tgt, .ancestor = anc };
    inline for (.{ tgt, anc orelse SimpleSelector{} }) |ss| {
        if (ss.id.len > 0) cs.spec_id += 1;
        if (ss.class1.len > 0) cs.spec_cls += 1;
        if (ss.class2.len > 0) cs.spec_cls += 1;
        if (ss.first_child) cs.spec_cls += 1;
        if (ss.tag.len > 0 and !std.mem.eql(u8, ss.tag, "*")) cs.spec_tag += 1;
    }
    return cs;
}

fn parseDeclsBlock(alloc: std.mem.Allocator, ss: *Stylesheet, block: []const u8, is_root: bool) !struct { start: u32, len: u32 } {
    const start: u32 = @intCast(ss.decls.items.len);
    var it = std.mem.splitScalar(u8, block, ';');
    while (it.next()) |entry| {
        const trimmed = std.mem.trim(u8, entry, " \t\r\n");
        if (trimmed.len == 0) continue;
        const colon = std.mem.indexOfScalar(u8, trimmed, ':') orelse continue;
        const prop = std.mem.trim(u8, trimmed[0..colon], " \t\r\n");
        const val = std.mem.trim(u8, trimmed[colon + 1 ..], " \t\r\n");
        if (prop.len == 0 or val.len == 0) continue;
        if (is_root and std.mem.startsWith(u8, prop, "--")) {
            try ss.vars.append(alloc, .{ .name = prop, .val = val });
        } else {
            try ss.decls.append(alloc, .{ .prop = prop, .val = val });
        }
    }
    return .{ .start = start, .len = @as(u32, @intCast(ss.decls.items.len)) - start };
}

fn parseCssInto(alloc: std.mem.Allocator, ss: *Stylesheet, css: []const u8, viewport_w: f32) !void {
    var i: usize = 0;
    const n = css.len;
    while (i < n) {
        while (i < n and std.ascii.isWhitespace(css[i])) : (i += 1) {}
        if (i >= n) break;
        // Skip /* comments */
        if (i + 1 < n and css[i] == '/' and css[i + 1] == '*') {
            if (std.mem.indexOfPos(u8, css, i + 2, "*/")) |end_c| {
                i = end_c + 2;
                continue;
            } else break;
        }
        // Handle @media (...) { ... }
        if (css[i] == '@') {
            const brace = std.mem.indexOfScalarPos(u8, css, i, '{') orelse break;
            const prelude = std.mem.trim(u8, css[i..brace], " \t\r\n");
            // Find matching closing brace
            var depth: u32 = 1;
            var j = brace + 1;
            while (j < n and depth > 0) : (j += 1) {
                if (css[j] == '{') depth += 1 else if (css[j] == '}') depth -= 1;
            }
            const inner = css[brace + 1 .. if (j > 0) j - 1 else brace + 1];
            i = j;
            // Check @media(max-width:NNNpx)
            if (std.mem.indexOf(u8, prelude, "max-width:")) |mw| {
                const rest = std.mem.trimStart(u8, prelude[mw + 10 ..], " \t");
                var k: usize = 0;
                while (k < rest.len and (std.ascii.isDigit(rest[k]) or rest[k] == '.')) : (k += 1) {}
                const limit = std.fmt.parseFloat(f32, rest[0..k]) catch 0.0;
                if (viewport_w <= limit) {
                    try parseCssInto(alloc, ss, inner, viewport_w);
                }
            }
            continue;
        }

        const brace = std.mem.indexOfScalarPos(u8, css, i, '{') orelse break;
        const sel_list = std.mem.trim(u8, css[i..brace], " \t\r\n");
        const close = std.mem.indexOfScalarPos(u8, css, brace + 1, '}') orelse n;
        const body = css[brace + 1 .. close];
        i = if (close < n) close + 1 else n;

        const is_root = std.mem.eql(u8, sel_list, ":root");
        const dspan = try parseDeclsBlock(alloc, ss, body, is_root);
        if (is_root or dspan.len == 0) continue;

        var sit = std.mem.splitScalar(u8, sel_list, ',');
        while (sit.next()) |single| {
            const trimmed_sel = std.mem.trim(u8, single, " \t\r\n");
            if (trimmed_sel.len == 0) continue;
            const cs = parseComplexSelector(trimmed_sel);
            if (cs.target.unsupported_pseudo) continue;
            try ss.rules.append(alloc, .{
                .sel = cs,
                .decls_start = dspan.start,
                .decls_len = dspan.len,
                .order = @intCast(ss.rules.items.len),
            });
        }
    }
}

fn hasClass(class_attr: []const u8, needle: []const u8) bool {
    if (class_attr.len == 0) return false;
    var it = std.mem.tokenizeAny(u8, class_attr, " \t\r\n");
    while (it.next()) |tok| {
        if (std.mem.eql(u8, tok, needle)) return true;
    }
    return false;
}

fn matchSimple(nd: *const DomNode, s: SimpleSelector) bool {
    if (s.unsupported_pseudo) return false;
    if (s.tag.len > 0 and !std.mem.eql(u8, s.tag, "*")) {
        if (!std.ascii.eqlIgnoreCase(nd.tag_name, s.tag)) return false;
    }
    if (s.id.len > 0 and !std.mem.eql(u8, nd.id, s.id)) return false;
    if (s.class1.len > 0 and !hasClass(nd.class_attr, s.class1)) return false;
    if (s.class2.len > 0 and !hasClass(nd.class_attr, s.class2)) return false;
    if (s.first_child and nd.child_index != 0) return false;
    return true;
}

fn matchComplex(dom: *const DomTree, nid: u32, cs: ComplexSelector) bool {
    const nd = &dom.nodes.items[nid];
    if (!matchSimple(nd, cs.target)) return false;
    if (cs.ancestor) |anc| {
        var cur = nd.parent;
        while (cur != NO_NODE) {
            if (matchSimple(&dom.nodes.items[cur], anc)) return true;
            cur = dom.nodes.items[cur].parent;
        }
        return false;
    }
    return true;
}

// ============================================================================
// 3. Computed Styles & Length Resolution
// ============================================================================

const CssDisplay = enum(u8) {
    none,
    block,
    inline_el,
    inline_block,
    flex_row,
    flex_col,
    flex_row_wrap,
    grid_cols,
    table,
    table_row,
    table_cell,
};

const ComputedStyle = struct {
    display: CssDisplay = .block,
    font_size_px: f32 = 15.0,
    line_height: f32 = 1.45,
    width_px: f32 = -1.0, // -1 = auto
    width_pct: f32 = -1.0,
    max_width_px: f32 = -1.0,
    min_width_px: f32 = 0.0,
    height_px: f32 = -1.0,
    margin_top: f32 = 0.0,
    margin_right: f32 = 0.0,
    margin_bottom: f32 = 0.0,
    margin_left: f32 = 0.0,
    margin_auto_x: bool = false,
    pad_top: f32 = 0.0,
    pad_right: f32 = 0.0,
    pad_bottom: f32 = 0.0,
    pad_left: f32 = 0.0,
    gap_px: f32 = 0.0,
    flex_grow: i32 = 0,
    grid_cols: u32 = 1,
    is_mono: bool = false,
};

fn parseLengthPx(raw: []const u8, font_px: f32, root_font_px: f32) ?f32 {
    const t = std.mem.trim(u8, raw, " \t\r\n");
    if (t.len == 0 or std.mem.eql(u8, t, "auto") or std.mem.eql(u8, t, "none")) return null;
    if (std.mem.eql(u8, t, "0")) return 0.0;
    if (std.mem.endsWith(u8, t, "rem")) {
        const v = std.fmt.parseFloat(f32, t[0 .. t.len - 3]) catch return null;
        if (!std.math.isFinite(v)) return null;
        const out = v * root_font_px;
        return if (std.math.isFinite(out)) out else null;
    }
    if (std.mem.endsWith(u8, t, "em")) {
        const v = std.fmt.parseFloat(f32, t[0 .. t.len - 2]) catch return null;
        if (!std.math.isFinite(v)) return null;
        const out = v * font_px;
        return if (std.math.isFinite(out)) out else null;
    }
    if (std.mem.endsWith(u8, t, "px")) {
        const v = std.fmt.parseFloat(f32, t[0 .. t.len - 2]) catch return null;
        return if (std.math.isFinite(v)) v else null;
    }
    const v = std.fmt.parseFloat(f32, t) catch return null;
    return if (std.math.isFinite(v)) v else null;
}

fn applyFourSides(val: []const u8, font_px: f32, root_px: f32, top: *f32, right: *f32, bottom: *f32, left: *f32, auto_x: ?*bool) void {
    var toks: [4][]const u8 = undefined;
    var cnt: usize = 0;
    var it = std.mem.tokenizeAny(u8, val, " \t");
    while (it.next()) |tok| {
        if (cnt < 4) {
            toks[cnt] = tok;
            cnt += 1;
        }
    }
    if (cnt == 0) return;
    var vals: [4]f32 = .{ 0, 0, 0, 0 };
    var is_auto: [4]bool = .{ false, false, false, false };
    for (0..cnt) |idx| {
        if (std.mem.eql(u8, toks[idx], "auto")) {
            is_auto[idx] = true;
            vals[idx] = 0.0;
        } else {
            vals[idx] = parseLengthPx(toks[idx], font_px, root_px) orelse 0.0;
        }
    }
    switch (cnt) {
        1 => {
            top.* = vals[0];
            right.* = vals[0];
            bottom.* = vals[0];
            left.* = vals[0];
            if (auto_x) |ax| ax.* = is_auto[0];
        },
        2 => {
            top.* = vals[0];
            bottom.* = vals[0];
            right.* = vals[1];
            left.* = vals[1];
            if (auto_x) |ax| ax.* = is_auto[1];
        },
        3 => {
            top.* = vals[0];
            right.* = vals[1];
            left.* = vals[1];
            bottom.* = vals[2];
            if (auto_x) |ax| ax.* = is_auto[1];
        },
        else => {
            top.* = vals[0];
            right.* = vals[1];
            bottom.* = vals[2];
            left.* = vals[3];
            if (auto_x) |ax| ax.* = (is_auto[1] and is_auto[3]);
        },
    }
}

fn applyDecl(st: *ComputedStyle, ss: *const Stylesheet, prop: []const u8, raw_val: []const u8, root_font_px: f32) void {
    var val = raw_val;
    if (std.mem.startsWith(u8, val, "var(") and std.mem.endsWith(u8, val, ")")) {
        const inner = std.mem.trim(u8, val[4 .. val.len - 1], " \t");
        if (ss.lookupVar(inner)) |resolved| val = resolved;
    }

    if (std.mem.eql(u8, prop, "display")) {
        if (std.mem.eql(u8, val, "none")) {
            st.display = .none;
        } else if (std.mem.eql(u8, val, "block")) {
            st.display = .block;
        } else if (std.mem.eql(u8, val, "inline")) {
            st.display = .inline_el;
        } else if (std.mem.eql(u8, val, "inline-block")) {
            st.display = .inline_block;
        } else if (std.mem.eql(u8, val, "flex")) {
            st.display = .flex_row;
        } else if (std.mem.eql(u8, val, "grid")) {
            st.display = .grid_cols;
        }
    } else if (std.mem.eql(u8, prop, "flex-direction")) {
        if (std.mem.eql(u8, val, "column")) st.display = .flex_col;
    } else if (std.mem.eql(u8, prop, "flex-wrap")) {
        if (std.mem.eql(u8, val, "wrap") and st.display == .flex_row) st.display = .flex_row_wrap;
    } else if (std.mem.eql(u8, prop, "flex-grow")) {
        const g = std.fmt.parseFloat(f32, val) catch 0.0;
        if (std.math.isFinite(g)) {
            st.flex_grow = @intFromFloat(@min(1000.0, @max(0.0, g * 100.0)));
        }
    } else if (std.mem.eql(u8, prop, "flex")) {
        var it = std.mem.tokenizeScalar(u8, val, ' ');
        if (it.next()) |g_tok| {
            const g = std.fmt.parseFloat(f32, g_tok) catch 0.0;
            if (std.math.isFinite(g)) {
                st.flex_grow = @intFromFloat(@min(1000.0, @max(0.0, g * 100.0)));
            }
        }
        _ = it.next(); // shrink
        if (it.next()) |basis_tok| {
            if (parseLengthPx(basis_tok, st.font_size_px, root_font_px)) |bpx| st.min_width_px = bpx;
        }
    } else if (std.mem.eql(u8, prop, "grid-template-columns")) {
        var cnt: u32 = 0;
        var it = std.mem.tokenizeScalar(u8, val, ' ');
        while (it.next()) |_| cnt += 1;
        if (cnt > 0) st.grid_cols = cnt;
    } else if (std.mem.eql(u8, prop, "gap")) {
        if (parseLengthPx(val, st.font_size_px, root_font_px)) |px| st.gap_px = px;
    } else if (std.mem.eql(u8, prop, "font-size")) {
        if (parseLengthPx(val, st.font_size_px, root_font_px)) |px| st.font_size_px = @min(256.0, @max(8.0, px));
    } else if (std.mem.eql(u8, prop, "line-height")) {
        if (std.fmt.parseFloat(f32, val)) |lh| {
            if (std.math.isFinite(lh)) st.line_height = @min(10.0, @max(1.0, lh));
        } else |_| {}
    } else if (std.mem.eql(u8, prop, "width")) {
        if (std.mem.endsWith(u8, val, "%")) {
            if (std.fmt.parseFloat(f32, val[0 .. val.len - 1])) |pct| {
                if (std.math.isFinite(pct) and pct >= 0.0) st.width_pct = @min(100.0, pct);
            } else |_| {}
        } else if (parseLengthPx(val, st.font_size_px, root_font_px)) |px| {
            st.width_px = px;
        }
    } else if (std.mem.eql(u8, prop, "max-width")) {
        if (parseLengthPx(val, st.font_size_px, root_font_px)) |px| st.max_width_px = px;
    } else if (std.mem.eql(u8, prop, "min-width")) {
        if (parseLengthPx(val, st.font_size_px, root_font_px)) |px| st.min_width_px = px;
    } else if (std.mem.eql(u8, prop, "height")) {
        if (parseLengthPx(val, st.font_size_px, root_font_px)) |px| st.height_px = px;
    } else if (std.mem.eql(u8, prop, "margin")) {
        applyFourSides(val, st.font_size_px, root_font_px, &st.margin_top, &st.margin_right, &st.margin_bottom, &st.margin_left, &st.margin_auto_x);
    } else if (std.mem.eql(u8, prop, "margin-top")) {
        if (parseLengthPx(val, st.font_size_px, root_font_px)) |px| st.margin_top = px;
    } else if (std.mem.eql(u8, prop, "margin-bottom")) {
        if (parseLengthPx(val, st.font_size_px, root_font_px)) |px| st.margin_bottom = px;
    } else if (std.mem.eql(u8, prop, "margin-left")) {
        if (parseLengthPx(val, st.font_size_px, root_font_px)) |px| st.margin_left = px;
    } else if (std.mem.eql(u8, prop, "margin-right")) {
        if (parseLengthPx(val, st.font_size_px, root_font_px)) |px| st.margin_right = px;
    } else if (std.mem.eql(u8, prop, "padding")) {
        applyFourSides(val, st.font_size_px, root_font_px, &st.pad_top, &st.pad_right, &st.pad_bottom, &st.pad_left, null);
    } else if (std.mem.eql(u8, prop, "padding-top")) {
        if (parseLengthPx(val, st.font_size_px, root_font_px)) |px| st.pad_top = px;
    } else if (std.mem.eql(u8, prop, "padding-bottom")) {
        if (parseLengthPx(val, st.font_size_px, root_font_px)) |px| st.pad_bottom = px;
    } else if (std.mem.eql(u8, prop, "padding-left")) {
        if (parseLengthPx(val, st.font_size_px, root_font_px)) |px| st.pad_left = px;
    } else if (std.mem.eql(u8, prop, "padding-right")) {
        if (parseLengthPx(val, st.font_size_px, root_font_px)) |px| st.pad_right = px;
    } else if (std.mem.eql(u8, prop, "font-family")) {
        if (std.mem.indexOf(u8, val, "mono") != null or std.mem.indexOf(u8, val, "Mono") != null) st.is_mono = true;
    }
}

fn defaultStyleForTag(tag: TagKind, parent_style: ComputedStyle) ComputedStyle {
    var st = ComputedStyle{
        .font_size_px = parent_style.font_size_px,
        .line_height = parent_style.line_height,
        .is_mono = parent_style.is_mono,
    };
    switch (tag) {
        .head, .meta, .link, .style, .script, .title => st.display = .none,
        .a, .span, .b, .strong, .em, .i_el, .code, .text, .br => st.display = .inline_el,
        .table => {
            st.display = .table;
            st.margin_top = 8;
            st.margin_bottom = 12;
        },
        .tr => st.display = .table_row,
        .th, .td => {
            st.display = .table_cell;
            st.pad_top = 6;
            st.pad_bottom = 6;
            st.pad_left = 8;
            st.pad_right = 8;
        },
        .h1 => {
            st.font_size_px = 30.0;
            st.line_height = 1.2;
            st.margin_top = 18;
            st.margin_bottom = 8;
        },
        .h2 => {
            st.font_size_px = 22.0;
            st.line_height = 1.25;
            st.margin_top = 24;
            st.margin_bottom = 8;
        },
        .h3 => {
            st.font_size_px = 17.0;
            st.line_height = 1.3;
            st.margin_top = 16;
            st.margin_bottom = 6;
        },
        .p => {
            st.margin_top = 8;
            st.margin_bottom = 10;
        },
        .ul, .ol => {
            st.pad_left = 22;
            st.margin_top = 6;
            st.margin_bottom = 10;
        },
        .li => {
            st.margin_top = 3;
            st.margin_bottom = 3;
        },
        .pre => {
            st.pad_top = 10;
            st.pad_bottom = 10;
            st.pad_left = 12;
            st.pad_right = 12;
            st.margin_top = 8;
            st.margin_bottom = 8;
            st.is_mono = true;
        },
        else => st.display = .block,
    }
    return st;
}

const MatchedRule = struct {
    rule_idx: u32,
    spec_key: u64,
};

const CascadeResult = struct {
    styles: []ComputedStyle,
    match_ns: u64,
    apply_ns: u64,
    selector_checks: u64,
    element_nodes: u64,
};

fn computeStyles(alloc: std.mem.Allocator, dom: *const DomTree, ss: *const Stylesheet, profile_css: bool) !CascadeResult {
    const styles = try alloc.alloc(ComputedStyle, dom.nodes.items.len);
    var matches: std.ArrayListUnmanaged(MatchedRule) = .empty;
    try matches.ensureTotalCapacity(alloc, 32);

    const root_font_px: f32 = 15.0;
    var match_ns: u64 = 0;
    var apply_ns: u64 = 0;
    var selector_checks: u64 = 0;
    var element_nodes: u64 = 0;

    for (dom.nodes.items, 0..) |*nd, idx| {
        const nid: u32 = @intCast(idx);
        const pstyle = if (nd.parent != NO_NODE) styles[nd.parent] else ComputedStyle{};
        var st = defaultStyleForTag(nd.tag, pstyle);

        if (nd.tag != .text and nd.tag != .document) {
            element_nodes += 1;
            const tm0 = if (profile_css) monoNs() else 0;
            matches.items.len = 0;
            for (ss.rules.items, 0..) |rule, ridx| {
                selector_checks += 1;
                if (matchComplex(dom, nid, rule.sel)) {
                    const key: u64 = (@as(u64, rule.sel.spec_id) << 40) |
                        (@as(u64, rule.sel.spec_cls) << 28) |
                        (@as(u64, rule.sel.spec_tag) << 16) |
                        @as(u64, rule.order);
                    try matches.append(alloc, .{ .rule_idx = @intCast(ridx), .spec_key = key });
                }
            }
            const tm1 = if (profile_css) monoNs() else 0;
            if (profile_css) match_ns += tm1 - tm0;

            // Insertion sort matched rules by CSS specificity + source order
            var a: usize = 1;
            while (a < matches.items.len) : (a += 1) {
                const cur = matches.items[a];
                var b = a;
                while (b > 0 and matches.items[b - 1].spec_key > cur.spec_key) : (b -= 1) {
                    matches.items[b] = matches.items[b - 1];
                }
                matches.items[b] = cur;
            }
            for (matches.items) |m| {
                const r = ss.rules.items[m.rule_idx];
                const slice = ss.decls.items[r.decls_start .. r.decls_start + r.decls_len];
                for (slice) |d| applyDecl(&st, ss, d.prop, d.val, root_font_px);
            }
            // Inline style="" has highest cascade priority
            if (nd.inline_style.len > 0) {
                var it = std.mem.splitScalar(u8, nd.inline_style, ';');
                while (it.next()) |entry| {
                    const tr = std.mem.trim(u8, entry, " \t\r\n");
                    const col = std.mem.indexOfScalar(u8, tr, ':') orelse continue;
                    applyDecl(
                        &st,
                        ss,
                        std.mem.trim(u8, tr[0..col], " \t"),
                        std.mem.trim(u8, tr[col + 1 ..], " \t"),
                        root_font_px,
                    );
                }
            }
            if (profile_css) apply_ns += monoNs() - tm1;
        }
        styles[nid] = st;
    }
    return .{
        .styles = styles,
        .match_ns = match_ns,
        .apply_ns = apply_ns,
        .selector_checks = selector_checks,
        .element_nodes = element_nodes,
    };
}

// ============================================================================
// 4. Layout Engine Calling Z3-Verified `css_box_core_malm.zig`
// ============================================================================

const MAX_LAYOUT_DEPTH: u32 = 128;
const MAX_TABLE_COLS: usize = 16;

const TableColSpec = struct {
    pct: [MAX_TABLE_COLS]f32 = @splat(0.0),
    px: [MAX_TABLE_COLS]f32 = @splat(-1.0),
    active: bool = false,
};

fn isSecretInput(nd: *const DomNode) bool {
    return nd.tag == .input and std.ascii.eqlIgnoreCase(nd.input_type, "password");
}

const LayoutState = struct {
    dom: *const DomTree,
    styles: []const ComputedStyle,
    boxes: []core.LayoutBox,
    has_box: []bool,
    malm_calls: u64 = 0,
    boxes_laid_out: u64 = 0,
    invariant_failures: u64 = 0,
    sha256: std.crypto.hash.sha2.Sha256 = std.crypto.hash.sha2.Sha256.init(.{}),
    dom_rev_hex: [32]u8 = @splat('0'),
    active_table_cols: TableColSpec = .{},

    fn hashU32(self: *LayoutState, v: u32) void {
        var b: [4]u8 = undefined;
        std.mem.writeInt(u32, &b, v, .little);
        self.sha256.update(&b);
    }

    fn hashI32(self: *LayoutState, v: i32) void {
        var b: [4]u8 = undefined;
        std.mem.writeInt(i32, &b, v, .little);
        self.sha256.update(&b);
    }

    fn hashSlice(self: *LayoutState, s: []const u8) void {
        self.hashU32(@intCast(s.len));
        self.sha256.update(s);
    }

    fn finalizeDomRev(self: *LayoutState) void {
        var digest: [32]u8 = undefined;
        self.sha256.final(&digest);
        const hex = "0123456789abcdef";
        for (0..16) |i| {
            self.dom_rev_hex[i * 2] = hex[(digest[i] >> 4) & 0xF];
            self.dom_rev_hex[i * 2 + 1] = hex[digest[i] & 0xF];
        }
    }

    fn recordBox(self: *LayoutState, nid: u32, b: core.LayoutBox) void {
        if (b.w < 0 or b.h < 0 or b.x < 0 or b.y < 0) self.invariant_failures += 1;
        self.boxes[nid] = b;
        self.has_box[nid] = true;
        self.boxes_laid_out += 1;

        // Cryptographic SHA-256 dom-rev over DOM structure, attributes, text, AND geometry.
        // Password inputs hash a fixed sentinel rather than raw secret value.
        const nd = &self.dom.nodes.items[nid];
        self.hashU32(nid);
        self.hashU32(nd.parent);
        self.hashSlice(nd.tag_name);
        self.hashSlice(nd.id);
        self.hashSlice(nd.class_attr);
        self.hashSlice(nd.href);
        self.hashSlice(nd.aria_label);
        self.hashSlice(nd.form_action);
        self.hashSlice(nd.input_type);
        self.hashSlice(nd.input_name);
        if (isSecretInput(nd)) {
            self.hashSlice("<SECRET>");
        } else {
            self.hashSlice(nd.input_value);
            self.hashSlice(nd.text);
        }
        self.hashI32(b.x);
        self.hashI32(b.y);
        self.hashI32(b.w);
        self.hashI32(b.h);
    }

    fn measureInlineTextChars(self: *const LayoutState, nid: u32, depth: u32) usize {
        if (depth >= MAX_LAYOUT_DEPTH) return 0;
        const nd = &self.dom.nodes.items[nid];
        if (nd.tag == .text) return nd.text.len;
        if (self.styles[nid].display == .none) return 0;
        var total: usize = 0;
        var c = nd.first_child;
        while (c != NO_NODE) : (c = self.dom.nodes.items[c].next_sibling) {
            total += self.measureInlineTextChars(c, depth + 1);
            if (total > 0) total += 1;
        }
        return total;
    }

    fn estimateInlineHeightFx(self: *const LayoutState, nid: u32, avail_w_fx: i32, depth: u32) i32 {
        const st = self.styles[nid];
        const nd = &self.dom.nodes.items[nid];
        if (nd.tag == .svg) {
            if (nd.viewbox_w > 0.0 and nd.viewbox_h > 0.0) {
                const avail_px = @max(64.0, fxToPx(avail_w_fx));
                return pxToFx(avail_px * (nd.viewbox_h / nd.viewbox_w));
            }
            return pxToFx(180.0);
        }
        const chars = self.measureInlineTextChars(nid, depth);
        if (chars == 0) return pxToFx(st.font_size_px * st.line_height);
        const avg_char_px: f32 = st.font_size_px * (if (st.is_mono) @as(f32, 0.60) else @as(f32, 0.52));
        const avail_px = @max(st.font_size_px * 2.0, fxToPx(avail_w_fx));
        const chars_per_line = @max(1.0, @floor(avail_px / avg_char_px));
        const lines = @ceil(@as(f32, @floatFromInt(chars)) / chars_per_line);
        return pxToFx(lines * st.font_size_px * st.line_height);
    }

    fn hasBlockChildren(self: *const LayoutState, nid: u32) bool {
        var c = self.dom.nodes.items[nid].first_child;
        while (c != NO_NODE) : (c = self.dom.nodes.items[c].next_sibling) {
            const d = self.styles[c].display;
            if (d != .inline_el and d != .none) return true;
        }
        return false;
    }

    fn scanTableColumns(self: *const LayoutState, nid: u32, cols: *TableColSpec, depth: u32) void {
        if (depth >= 8) return;
        const nd = &self.dom.nodes.items[nid];
        if (self.styles[nid].display == .table_row) {
            var col_idx: usize = 0;
            var c = nd.first_child;
            while (c != NO_NODE and col_idx < MAX_TABLE_COLS) : (c = self.dom.nodes.items[c].next_sibling) {
                const cst = self.styles[c];
                if (cst.display == .none or self.dom.nodes.items[c].tag == .text) continue;
                if (cst.width_pct > 0.0 and cols.pct[col_idx] <= 0.0) {
                    cols.pct[col_idx] = cst.width_pct;
                    cols.active = true;
                } else if (cst.width_px >= 0.0 and cols.px[col_idx] < 0.0) {
                    cols.px[col_idx] = cst.width_px;
                    cols.active = true;
                }
                col_idx += 1;
            }
            return;
        }
        var c = nd.first_child;
        while (c != NO_NODE) : (c = self.dom.nodes.items[c].next_sibling) {
            if (self.styles[c].display != .table) {
                self.scanTableColumns(c, cols, depth + 1);
            }
        }
    }

    fn layoutNode(self: *LayoutState, nid: u32, container: core.LayoutBox) core.LayoutBox {
        return self.layoutNodeInner(nid, container, false, 0);
    }

    fn layoutNodeInner(self: *LayoutState, nid: u32, container: core.LayoutBox, width_pre_resolved: bool, depth: u32) core.LayoutBox {
        if (depth >= MAX_LAYOUT_DEPTH) {
            const zero = core.LayoutBox{ .x = container.x, .y = container.y, .w = 0, .h = 0 };
            self.recordBox(nid, zero);
            return zero;
        }
        const st = self.styles[nid];
        if (st.display == .none) {
            const zero = core.LayoutBox{ .x = container.x, .y = container.y, .w = 0, .h = 0 };
            self.recordBox(nid, zero);
            return zero;
        }

        // Resolve node outer width via Z3-verified clamp_size.
        // FIX (C2): If parent flex/table row already resolved our width (including %),
        // do NOT re-apply width_pct a second time!
        var target_w_fx = container.w;
        if (!width_pre_resolved) {
            if (st.width_px >= 0.0) {
                target_w_fx = pxToFx(st.width_px);
            } else if (st.width_pct > 0.0) {
                target_w_fx = pxToFx(fxToPx(container.w) * (st.width_pct / 100.0));
            }
        }
        const min_w_fx = pxToFx(st.min_width_px);
        const max_w_fx = if (st.max_width_px >= 0.0) pxToFx(st.max_width_px) else core.MAX_DIM;
        self.malm_calls += 1;
        const resolved_w = core.clamp_size(target_w_fx, min_w_fx, max_w_fx);

        // Horizontal centering for `margin: 0 auto` (e.g. body 1080px / main 920px)
        var box_x = container.x;
        if (!width_pre_resolved and st.margin_auto_x and container.w > resolved_w) {
            box_x = @min(core.MAX_COORD, container.x + @divTrunc(container.w - resolved_w, 2));
        }

        const pad = core.Insets{
            .top = insetToFx(st.pad_top),
            .right = insetToFx(st.pad_right),
            .bottom = insetToFx(st.pad_bottom),
            .left = insetToFx(st.pad_left),
        };
        const outer_probe = core.LayoutBox{ .x = box_x, .y = container.y, .w = resolved_w, .h = core.MAX_DIM };
        self.malm_calls += 1;
        const content = core.resolve_content_box(outer_probe, pad);

        var used_h_fx: i32 = 0;

        // Dispatch by CSS container formatting context
        if (st.display == .table) {
            const prev_cols = self.active_table_cols;
            var new_cols = TableColSpec{};
            self.scanTableColumns(nid, &new_cols, 0);
            self.active_table_cols = new_cols;
            used_h_fx = self.layoutBlockChildren(nid, content, depth + 1);
            self.active_table_cols = prev_cols;
        } else if (st.display == .table_row) {
            used_h_fx = self.layoutRowAsFlex(nid, content, 0, false, true, depth + 1);
        } else if (st.display == .flex_row or st.display == .flex_row_wrap) {
            used_h_fx = self.layoutRowAsFlex(nid, content, insetToFx(st.gap_px), st.display == .flex_row_wrap, false, depth + 1);
        } else if (st.display == .flex_col) {
            used_h_fx = self.layoutFlexColChildren(nid, content, insetToFx(st.gap_px), depth + 1);
        } else if (st.display == .grid_cols and st.grid_cols > 1) {
            used_h_fx = self.layoutGridChildren(nid, content, st.grid_cols, insetToFx(st.gap_px), depth + 1);
        } else if (self.hasBlockChildren(nid)) {
            used_h_fx = self.layoutBlockChildren(nid, content, depth + 1);
        } else {
            // Leaf / inline-formatting container (heading, paragraph, table cell, link bar)
            used_h_fx = self.estimateInlineHeightFx(nid, content.w, depth + 1);
            // Still lay out inline interactive children (links `<a>`, badges, text) via Z3-verified flex-row-wrap!
            self.layoutInlineChildren(nid, content, depth + 1);
        }

        const total_h_raw: i32 = @min(536870912, used_h_fx +| pad.top +| pad.bottom);
        const final_h = if (st.height_px >= 0.0) pxToFx(st.height_px) else blk: {
            self.malm_calls += 1;
            break :blk core.clamp_size(total_h_raw, 0, core.MAX_DIM);
        };

        const final_box = core.LayoutBox{
            .x = box_x,
            .y = container.y,
            .w = resolved_w,
            .h = final_h,
        };
        self.recordBox(nid, final_box);
        return final_box;
    }

    fn layoutInlineChildren(self: *LayoutState, nid: u32, content: core.LayoutBox, depth: u32) void {
        if (depth >= MAX_LAYOUT_DEPTH) return;
        var cur = core.FlexRowCursor{
            .line_x = content.x,
            .line_y = content.y,
            .line_h = 0,
            .max_right = content.x,
            .items_on_line = 0,
        };
        var c = self.dom.nodes.items[nid].first_child;
        while (c != NO_NODE) : (c = self.dom.nodes.items[c].next_sibling) {
            const cnd = &self.dom.nodes.items[c];
            const cst = self.styles[c];
            if (cst.display == .none) continue;
            if (cnd.tag == .br) {
                cur.line_x = content.x;
                cur.line_y = @min(core.MAX_COORD, cur.line_y + @max(cur.line_h, pxToFx(cst.font_size_px * cst.line_height)));
                cur.line_h = 0;
                cur.items_on_line = 0;
                continue;
            }
            const chars = self.measureInlineTextChars(c, depth + 1);
            const char_w = cst.font_size_px * (if (cst.is_mono) @as(f32, 0.60) else @as(f32, 0.52));
            const est_w = pxToFx(@as(f32, @floatFromInt(@max(@as(usize, 1), chars))) * char_w + cst.pad_left + cst.pad_right);
            const est_h = pxToFx(cst.font_size_px * cst.line_height + cst.pad_top + cst.pad_bottom);
            const spec = core.ChildSpec{
                .display = .inline_block,
                .explicit_w = @min(est_w, content.w),
                .explicit_h = est_h,
                .min_w = 0,
                .max_w = core.MAX_DIM,
                .min_h = 0,
                .max_h = core.MAX_DIM,
                .flex_grow = 0,
                .intrinsic_w = @min(est_w, content.w),
                .intrinsic_h = est_h,
                .margin = .{
                    .top = insetToFx(cst.margin_top),
                    .right = insetToFx(cst.margin_right),
                    .bottom = insetToFx(cst.margin_bottom),
                    .left = insetToFx(cst.margin_left),
                },
            };
            self.malm_calls += 1;
            const step = core.layout_flex_row_step(content, cur, spec, 0, pxToFx(4.0), true);
            cur = step.cursor;
            self.recordBox(c, step.box);
            // Hash any nested text nodes inside inline elements (e.g. <a><span>text</span></a>)
            if (cnd.tag != .text and cnd.first_child != NO_NODE) {
                self.layoutInlineChildren(c, step.box, depth + 1);
            }
        }
    }

    fn layoutGridChildren(self: *LayoutState, nid: u32, content: core.LayoutBox, cols: u32, gap_fx: i32, depth: u32) i32 {
        const safe_cols: i32 = @intCast(@max(@as(u32, 1), @min(@as(u32, 64), cols)));
        const total_gaps: i32 = @min(core.MAX_DIM, gap_fx * (safe_cols - 1));
        const track_w: i32 = if (content.w > total_gaps) @divTrunc(content.w - total_gaps, safe_cols) else 0;

        var cur = core.FlexRowCursor{
            .line_x = content.x,
            .line_y = content.y,
            .line_h = 0,
            .max_right = content.x,
            .items_on_line = 0,
        };

        var col_idx: i32 = 0;
        var c = self.dom.nodes.items[nid].first_child;
        while (c != NO_NODE) : (c = self.dom.nodes.items[c].next_sibling) {
            const cst = self.styles[c];
            if (cst.display == .none or self.dom.nodes.items[c].tag == .text) continue;

            if (col_idx >= safe_cols) {
                cur.line_x = content.x;
                cur.line_y = @min(core.MAX_COORD, cur.line_y +| cur.line_h +| gap_fx);
                cur.line_h = 0;
                cur.items_on_line = 0;
                col_idx = 0;
            }

            const probe_spec = core.ChildSpec{
                .display = .flex_row,
                .explicit_w = track_w,
                .explicit_h = -1,
                .min_w = 0,
                .max_w = core.MAX_DIM,
                .min_h = 0,
                .max_h = core.MAX_DIM,
                .flex_grow = 0,
                .intrinsic_w = track_w,
                .intrinsic_h = pxToFx(cst.font_size_px * cst.line_height),
                .margin = .{
                    .top = insetToFx(cst.margin_top),
                    .right = insetToFx(cst.margin_right),
                    .bottom = insetToFx(cst.margin_bottom),
                    .left = insetToFx(cst.margin_left),
                },
            };
            self.malm_calls += 1;
            const probe = core.layout_flex_row_step(content, cur, probe_spec, 0, gap_fx, false);
            const child_box = self.layoutNodeInner(c, probe.box, true, depth + 1);

            var final_spec = probe_spec;
            final_spec.explicit_h = child_box.h;
            self.malm_calls += 1;
            const committed = core.layout_flex_row_step(content, cur, final_spec, 0, gap_fx, false);
            cur = committed.cursor;
            col_idx += 1;
        }
        return @min(core.MAX_COORD, (cur.line_y - content.y) +| cur.line_h);
    }

    fn layoutFlexColChildren(self: *LayoutState, nid: u32, content: core.LayoutBox, gap_fx: i32, depth: u32) i32 {
        var cursor_y = content.y;
        var has_prev = false;
        var c = self.dom.nodes.items[nid].first_child;
        while (c != NO_NODE) : (c = self.dom.nodes.items[c].next_sibling) {
            const cnd = &self.dom.nodes.items[c];
            const cst = self.styles[c];
            if (cst.display == .none) continue;

            if (cnd.tag == .text) {
                const th = self.estimateInlineHeightFx(c, content.w, depth + 1);
                const spec = core.ChildSpec{
                    .display = .flex_col,
                    .explicit_w = content.w,
                    .explicit_h = th,
                    .intrinsic_w = content.w,
                    .intrinsic_h = th,
                };
                self.malm_calls += 1;
                const step = core.layout_flex_col_step(content, cursor_y, spec, 0, gap_fx, has_prev);
                self.recordBox(c, step.box);
                cursor_y = step.next_y;
                has_prev = true;
                continue;
            }

            const probe_spec = core.ChildSpec{
                .display = .flex_col,
                .explicit_w = if (cst.width_px >= 0.0) pxToFx(cst.width_px) else -1,
                .explicit_h = -1,
                .min_w = pxToFx(cst.min_width_px),
                .max_w = if (cst.max_width_px >= 0.0) pxToFx(cst.max_width_px) else core.MAX_DIM,
                .min_h = 0,
                .max_h = core.MAX_DIM,
                .flex_grow = @min(core.MAX_GROW, cst.flex_grow),
                .intrinsic_w = content.w,
                .intrinsic_h = 0,
                .margin = .{
                    .top = insetToFx(cst.margin_top),
                    .right = insetToFx(cst.margin_right),
                    .bottom = insetToFx(cst.margin_bottom),
                    .left = insetToFx(cst.margin_left),
                },
            };
            self.malm_calls += 1;
            const probe = core.layout_flex_col_step(content, cursor_y, probe_spec, 0, gap_fx, has_prev);
            const laid = self.layoutNodeInner(c, probe.box, false, depth + 1);

            var final_spec = probe_spec;
            final_spec.explicit_h = laid.h;
            self.malm_calls += 1;
            const committed = core.layout_flex_col_step(content, cursor_y, final_spec, 0, gap_fx, has_prev);
            cursor_y = committed.next_y;
            has_prev = true;
        }
        return @min(core.MAX_COORD, cursor_y - content.y);
    }

    fn effectiveCellWidth(self: *const LayoutState, cst: ComputedStyle, col_idx: usize, is_table_row: bool) struct { pct: f32, px: f32 } {
        var pct = cst.width_pct;
        var px = cst.width_px;
        if (is_table_row and self.active_table_cols.active and col_idx < MAX_TABLE_COLS) {
            if (pct <= 0.0 and px < 0.0) {
                if (self.active_table_cols.pct[col_idx] > 0.0) {
                    pct = self.active_table_cols.pct[col_idx];
                } else if (self.active_table_cols.px[col_idx] >= 0.0) {
                    px = self.active_table_cols.px[col_idx];
                }
            }
        }
        return .{ .pct = pct, .px = px };
    }

    fn layoutRowAsFlex(self: *LayoutState, nid: u32, content: core.LayoutBox, gap_fx: i32, allow_wrap: bool, is_table_row: bool, depth: u32) i32 {
        // Count visible row children & compute total flex-grow / explicit width shares
        var vis_count: u32 = 0;
        var total_grow: i32 = 0;
        var total_fixed: i32 = 0;
        var col_idx: usize = 0;
        var c = self.dom.nodes.items[nid].first_child;
        while (c != NO_NODE) : (c = self.dom.nodes.items[c].next_sibling) {
            const cst = self.styles[c];
            if (cst.display == .none or self.dom.nodes.items[c].tag == .text) continue;
            vis_count += 1;
            const cw = self.effectiveCellWidth(cst, col_idx, is_table_row);
            if (cw.pct > 0.0) {
                total_fixed = @min(core.MAX_DIM, total_fixed +| pxToFx(fxToPx(content.w) * (cw.pct / 100.0)));
            } else if (cw.px >= 0.0) {
                total_fixed = @min(core.MAX_DIM, total_fixed +| pxToFx(cw.px));
            } else {
                const g: i32 = if (cst.flex_grow > 0) @min(core.MAX_GROW, cst.flex_grow) else 100;
                total_grow = @min(core.MAX_TOTAL_GROW, total_grow + g);
            }
            col_idx += 1;
        }
        if (vis_count == 0) return 0;

        const total_gaps: i32 = if (vis_count > 1) @min(core.MAX_DIM, gap_fx * @as(i32, @intCast(vis_count - 1))) else 0;
        const raw_free: i32 = if (content.w > total_fixed +| total_gaps) content.w - (total_fixed +| total_gaps) else 0;
        const free_space: i32 = @min(core.MAX_FLEX_FREE, raw_free);

        var cur = core.FlexRowCursor{
            .line_x = content.x,
            .line_y = content.y,
            .line_h = 0,
            .max_right = content.x,
            .items_on_line = 0,
        };

        col_idx = 0;
        c = self.dom.nodes.items[nid].first_child;
        while (c != NO_NODE) : (c = self.dom.nodes.items[c].next_sibling) {
            const cst = self.styles[c];
            if (cst.display == .none or self.dom.nodes.items[c].tag == .text) continue;

            var item_w: i32 = 0;
            var extra_w: i32 = 0;
            const cw = self.effectiveCellWidth(cst, col_idx, is_table_row);
            if (cw.pct > 0.0) {
                item_w = pxToFx(fxToPx(content.w) * (cw.pct / 100.0));
            } else if (cw.px >= 0.0) {
                item_w = pxToFx(cw.px);
            } else {
                const g: i32 = if (cst.flex_grow > 0) @min(core.MAX_GROW, cst.flex_grow) else 100;
                self.malm_calls += 1;
                extra_w = core.flex_grow_share(free_space, g, @max(1, total_grow));
            }
            col_idx += 1;

            // First place child with verified layout_flex_row_step to get exact verified X, Y, W
            const probe_spec = core.ChildSpec{
                .display = .flex_row,
                .explicit_w = item_w,
                .explicit_h = -1,
                .min_w = pxToFx(cst.min_width_px),
                .max_w = if (cst.max_width_px >= 0.0) pxToFx(cst.max_width_px) else core.MAX_DIM,
                .min_h = 0,
                .max_h = core.MAX_DIM,
                .flex_grow = @min(core.MAX_GROW, cst.flex_grow),
                .intrinsic_w = item_w,
                .intrinsic_h = pxToFx(cst.font_size_px * cst.line_height),
                .margin = .{
                    .top = insetToFx(cst.margin_top),
                    .right = insetToFx(cst.margin_right),
                    .bottom = insetToFx(cst.margin_bottom),
                    .left = insetToFx(cst.margin_left),
                },
            };
            self.malm_calls += 1;
            const probe = core.layout_flex_row_step(content, cur, probe_spec, extra_w, gap_fx, allow_wrap);

            // Recursively lay out subtree inside the verified cell rectangle with width_pre_resolved=true!
            const child_box = self.layoutNodeInner(c, probe.box, true, depth + 1);

            // Commit final verified cursor advance using actual measured child height
            var final_spec = probe_spec;
            final_spec.explicit_h = child_box.h;
            self.malm_calls += 1;
            const committed = core.layout_flex_row_step(content, cur, final_spec, extra_w, gap_fx, allow_wrap);
            cur = committed.cursor;
        }
        return @min(core.MAX_COORD, (cur.line_y - content.y) +| cur.line_h);
    }

    fn layoutBlockChildren(self: *LayoutState, nid: u32, content: core.LayoutBox, depth: u32) i32 {
        var cursor_y = content.y;
        var c = self.dom.nodes.items[nid].first_child;
        while (c != NO_NODE) : (c = self.dom.nodes.items[c].next_sibling) {
            const cnd = &self.dom.nodes.items[c];
            const cst = self.styles[c];
            if (cst.display == .none) continue;

            if (cnd.tag == .text) {
                const th = self.estimateInlineHeightFx(c, content.w, depth + 1);
                const spec = core.ChildSpec{
                    .display = .block,
                    .explicit_w = content.w,
                    .explicit_h = th,
                    .intrinsic_w = content.w,
                    .intrinsic_h = th,
                };
                self.malm_calls += 1;
                const step = core.layout_block_child(content, cursor_y, spec);
                self.recordBox(c, step.box);
                cursor_y = step.next_y;
                continue;
            }

            const margin = core.Insets{
                .top = insetToFx(cst.margin_top),
                .right = insetToFx(cst.margin_right),
                .bottom = insetToFx(cst.margin_bottom),
                .left = insetToFx(cst.margin_left),
            };
            const probe_spec = core.ChildSpec{
                .display = .block,
                .explicit_w = if (cst.width_px >= 0.0) pxToFx(cst.width_px) else -1,
                .explicit_h = -1,
                .min_w = pxToFx(cst.min_width_px),
                .max_w = if (cst.max_width_px >= 0.0) pxToFx(cst.max_width_px) else core.MAX_DIM,
                .min_h = 0,
                .max_h = core.MAX_DIM,
                .intrinsic_w = content.w,
                .intrinsic_h = 0,
                .margin = margin,
            };
            self.malm_calls += 1;
            var probe = core.layout_block_child(content, cursor_y, probe_spec);
            if (cst.margin_auto_x and content.w > probe.box.w) {
                probe.box.x = @min(core.MAX_COORD, content.x + @divTrunc(content.w - probe.box.w, 2));
            }
            const laid = self.layoutNodeInner(c, probe.box, false, depth + 1);

            var final_spec = probe_spec;
            final_spec.explicit_h = laid.h;
            self.malm_calls += 1;
            const committed = core.layout_block_child(content, cursor_y, final_spec);
            cursor_y = committed.next_y;
        }
        return @min(core.MAX_COORD, cursor_y - content.y);
    }
};

// ============================================================================
// 5. Zero-Copy EDN DOM Export (Direct Read View for `snabb` / `skal` / `spejare`)
// ============================================================================

fn writeEdnEscaped(buf: *std.ArrayListUnmanaged(u8), alloc: std.mem.Allocator, s: []const u8) !void {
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
    if (out.items.len >= limit or depth >= MAX_LAYOUT_DEPTH) return;
    const nd = &dom.nodes.items[nid];
    if (isSecretInput(nd)) return;
    if (nd.tag == .text) {
        if (out.items.len > 0 and out.items[out.items.len - 1] != ' ') try out.append(alloc, ' ');
        const take = @min(nd.text.len, limit - out.items.len);
        try out.appendSlice(alloc, nd.text[0..take]);
        return;
    }
    var c = nd.first_child;
    while (c != NO_NODE and out.items.len < limit) : (c = dom.nodes.items[c].next_sibling) {
        try collectSubtreeText(dom, c, out, alloc, limit, depth + 1);
    }
}

fn exportEdnDom(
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
    try out.ensureTotalCapacity(alloc, html_bytes * 2);
    var scratch: std.ArrayListUnmanaged(u8) = .empty;

    try out.appendSlice(alloc, "{:schema :glas.dom/v1\n :source ");
    try writeEdnEscaped(&out, alloc, source_path);
    try out.appendSlice(alloc, "\n :title ");
    try writeEdnEscaped(&out, alloc, dom.title_text);

    var tmp: [320]u8 = undefined;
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

        const secret = isSecretInput(nd);
        scratch.items.len = 0;
        if (!secret and (nd.tag == .h1 or nd.tag == .h2 or nd.tag == .h3 or nd.tag == .h4 or
            nd.tag == .a or nd.tag == .th or nd.tag == .td or nd.tag == .button))
        {
            try collectSubtreeText(dom, nid, &scratch, alloc, 240, 0);
        }

        const line = std.fmt.bufPrint(
            &tmp,
            "  {{:id {d} :parent {d} :tag :{s} :trust :untrusted-web :box {{:x {d:.1} :y {d:.1} :w {d:.1} :h {d:.1}}}",
            .{
                nid,
                if (nd.parent == NO_NODE) @as(i64, -1) else @as(i64, nd.parent),
                nd.tag_name,
                fxToPx(b.x),
                fxToPx(b.y),
                fxToPx(b.w),
                fxToPx(b.h),
            },
        ) catch unreachable;
        try out.appendSlice(alloc, line);

        if (secret) {
            try out.appendSlice(alloc, " :secret true");
        }
        if (nd.id.len > 0) {
            try out.appendSlice(alloc, " :dom-id ");
            try writeEdnEscaped(&out, alloc, nd.id);
        }
        if (nd.href.len > 0) {
            try out.appendSlice(alloc, " :href ");
            try writeEdnEscaped(&out, alloc, nd.href);
        }
        if (nd.form_action.len > 0) {
            try out.appendSlice(alloc, " :action ");
            try writeEdnEscaped(&out, alloc, nd.form_action);
        }
        if (nd.input_type.len > 0) {
            try out.appendSlice(alloc, " :input-type ");
            try writeEdnEscaped(&out, alloc, nd.input_type);
        }
        if (nd.input_name.len > 0) {
            try out.appendSlice(alloc, " :name ");
            try writeEdnEscaped(&out, alloc, nd.input_name);
        }
        if (!secret and scratch.items.len > 0) {
            try out.appendSlice(alloc, " :text ");
            try writeEdnEscaped(&out, alloc, scratch.items);
        }
        try out.appendSlice(alloc, "}\n");
    }

    try out.appendSlice(alloc, " ]}\n");
    return out.items;
}

// ============================================================================
// 6. Linux Syscall Helpers & /proc/self/status RSS Reader
// ============================================================================

fn readEntireFile(alloc: std.mem.Allocator, path_z: [*:0]const u8) ![]u8 {
    const fd_rc = linux.openat(linux.AT.FDCWD, path_z, .{}, 0);
    if (@as(isize, @bitCast(fd_rc)) < 0) return error.OpenFailed;
    const fd: i32 = @intCast(fd_rc);
    defer _ = linux.close(fd);

    var buf: std.ArrayListUnmanaged(u8) = .empty;
    var chunk: [16384]u8 = undefined;
    while (true) {
        const n_rc = linux.read(fd, &chunk, chunk.len);
        const n_signed: isize = @bitCast(n_rc);
        if (n_signed < 0) return error.ReadFailed;
        if (n_signed == 0) break;
        try buf.appendSlice(alloc, chunk[0..@intCast(n_signed)]);
    }
    return buf.items;
}

fn writeEntireFile(path_z: [*:0]const u8, data: []const u8) !void {
    const flags: linux.O = .{ .ACCMODE = .WRONLY, .CREAT = true, .TRUNC = true };
    const fd_rc = linux.openat(linux.AT.FDCWD, path_z, flags, 0o644);
    if (@as(isize, @bitCast(fd_rc)) < 0) return error.OpenFailed;
    const fd: i32 = @intCast(fd_rc);
    defer _ = linux.close(fd);

    var off: usize = 0;
    while (off < data.len) {
        const rc = linux.write(fd, data.ptr + off, data.len - off);
        const n_signed: isize = @bitCast(rc);
        if (n_signed <= 0) return error.WriteFailed;
        off += @intCast(n_signed);
    }
}

fn writeStdout(msg: []const u8) void {
    var off: usize = 0;
    while (off < msg.len) {
        const rc = linux.write(1, msg.ptr + off, msg.len - off);
        const n_signed: isize = @bitCast(rc);
        if (n_signed <= 0) return;
        off += @intCast(n_signed);
    }
}

const ProcMem = struct {
    vm_rss_kb: u64 = 0,
    vm_hwm_kb: u64 = 0,
    smaps_rss_kb: u64 = 0,
    smaps_pss_kb: u64 = 0,
    smaps_anon_kb: u64 = 0,
};

fn parseKbField(line: []const u8, prefix: []const u8) ?u64 {
    if (!std.mem.startsWith(u8, line, prefix)) return null;
    var tok = std.mem.tokenizeAny(u8, line[prefix.len..], " \t");
    if (tok.next()) |num| return std.fmt.parseInt(u64, num, 10) catch null;
    return null;
}

fn readProcSelfMem(alloc: std.mem.Allocator) ProcMem {
    var pm = ProcMem{};
    if (readEntireFile(alloc, "/proc/self/status")) |raw| {
        var it = std.mem.splitScalar(u8, raw, '\n');
        while (it.next()) |line| {
            if (parseKbField(line, "VmRSS:")) |v| pm.vm_rss_kb = v;
            if (parseKbField(line, "VmHWM:")) |v| pm.vm_hwm_kb = v;
        }
    } else |_| {}
    if (readEntireFile(alloc, "/proc/self/smaps_rollup")) |raw| {
        var it = std.mem.splitScalar(u8, raw, '\n');
        while (it.next()) |line| {
            if (parseKbField(line, "Rss:")) |v| pm.smaps_rss_kb = v;
            if (parseKbField(line, "Pss:")) |v| pm.smaps_pss_kb = v;
            if (parseKbField(line, "Anonymous:")) |v| pm.smaps_anon_kb = v;
        }
    } else |_| {}
    return pm;
}

const RunMetrics = struct {
    parse_ns: u64,
    css_parse_ns: u64,
    css_match_ns: u64,
    css_apply_ns: u64,
    css_ns: u64,
    layout_ns: u64,
    edn_ns: u64,
    arena_bytes: usize,
    struct_bytes: usize,
    dom_nodes: usize,
    element_nodes: u64,
    css_rules: usize,
    selector_checks: u64,
    layout_boxes: u64,
    malm_calls: u64,
    invariant_failures: u64,
    doc_height_px: f32,
    edn_bytes: usize,
    dom_rev_hex: [32]u8,
};

fn runPipelineOnce(
    html: []const u8,
    source_path: []const u8,
    viewport_w: f32,
    viewport_h: f32,
    edn_out_path: ?[*:0]const u8,
    profile_css: bool,
) !RunMetrics {
    var counter = CountingAllocator{ .child = std.heap.page_allocator };
    var arena = std.heap.ArenaAllocator.init(counter.allocator());
    defer arena.deinit();
    const a = arena.allocator();

    const t0 = monoNs();
    const dom = try parseHtml(a, html);
    const t1 = monoNs();

    var ss = Stylesheet{};
    for (dom.css_chunks.items) |chunk| {
        try parseCssInto(a, &ss, chunk, viewport_w);
    }
    const t_css_p = monoNs();
    const cas = try computeStyles(a, &dom, &ss, profile_css);
    const t2 = monoNs();

    const boxes = try a.alloc(core.LayoutBox, dom.nodes.items.len);
    const has_box = try a.alloc(bool, dom.nodes.items.len);
    @memset(has_box, false);

    var ls = LayoutState{
        .dom = &dom,
        .styles = cas.styles,
        .boxes = boxes,
        .has_box = has_box,
    };
    const root_box = core.LayoutBox{
        .x = 0,
        .y = 0,
        .w = pxToFx(viewport_w),
        .h = pxToFx(viewport_h),
    };
    const doc_box = ls.layoutNode(0, root_box);
    ls.finalizeDomRev();
    const t3 = monoNs();

    const edn = try exportEdnDom(a, source_path, html.len, &dom, &ss, &ls, viewport_w, viewport_h);
    const t4 = monoNs();

    if (edn_out_path) |p| {
        try writeEntireFile(p, edn);
    }

    const struct_bytes = dom.nodes.items.len * (@sizeOf(DomNode) + @sizeOf(ComputedStyle) + @sizeOf(core.LayoutBox) + @sizeOf(bool)) +
        ss.rules.items.len * @sizeOf(CssRule) +
        ss.decls.items.len * @sizeOf(CssDecl) +
        ss.vars.items.len * @sizeOf(CssVar) +
        edn.len;

    return .{
        .parse_ns = t1 - t0,
        .css_parse_ns = t_css_p - t1,
        .css_match_ns = cas.match_ns,
        .css_apply_ns = cas.apply_ns,
        .css_ns = t2 - t1,
        .layout_ns = t3 - t2,
        .edn_ns = t4 - t3,
        .arena_bytes = counter.bytes_peak,
        .struct_bytes = struct_bytes,
        .dom_nodes = dom.nodes.items.len,
        .element_nodes = cas.element_nodes,
        .css_rules = ss.rules.items.len,
        .selector_checks = cas.selector_checks,
        .layout_boxes = ls.boxes_laid_out,
        .malm_calls = ls.malm_calls,
        .invariant_failures = ls.invariant_failures,
        .doc_height_px = fxToPx(doc_box.h),
        .edn_bytes = edn.len,
        .dom_rev_hex = ls.dom_rev_hex,
    };
}

fn runSelfTests() !void {
    const builtin = @import("builtin");
    const malm_rt = @import("malm_rt.zig");
    var buf: [512]u8 = undefined;

    const hdr = std.fmt.bufPrint(&buf, "=== GLAS Self-Test Suite (Zig mode={s}, malm_rt.safe_mode={}) ===\n", .{
        @tagName(builtin.mode),
        malm_rt.safe_mode,
    }) catch unreachable;
    writeStdout(hdr);

    // 1. Regression (C2): Table td:first-child { width: 38% } must NOT double-apply percentage!
    {
        var arena = std.heap.ArenaAllocator.init(std.heap.page_allocator);
        defer arena.deinit();
        const a = arena.allocator();
        const html =
            \\<style>table{width:100%} td:first-child{width:38%}</style>
            \\<table><tr><th>Doc</th><th>Summary</th></tr>
            \\<tr><td>Col1</td><td>Col2</td></tr></table>
        ;
        const dom = try parseHtml(a, html);
        var ss = Stylesheet{};
        for (dom.css_chunks.items) |chunk| try parseCssInto(a, &ss, chunk, 1000.0);
        const cas = try computeStyles(a, &dom, &ss, false);
        const boxes = try a.alloc(core.LayoutBox, dom.nodes.items.len);
        const has_box = try a.alloc(bool, dom.nodes.items.len);
        @memset(has_box, false);
        var ls = LayoutState{ .dom = &dom, .styles = cas.styles, .boxes = boxes, .has_box = has_box };
        _ = ls.layoutNode(0, .{ .x = 0, .y = 0, .w = pxToFx(1000.0), .h = pxToFx(600.0) });

        var th0_w: f32 = -1;
        var td0_w: f32 = -1;
        var td1_x: f32 = -1;
        var td1_w: f32 = -1;
        for (dom.nodes.items, 0..) |nd, i| {
            if (!ls.has_box[i]) continue;
            if (nd.tag == .th and th0_w < 0) th0_w = fxToPx(ls.boxes[i].w);
            if (nd.tag == .td) {
                if (td0_w < 0) {
                    td0_w = fxToPx(ls.boxes[i].w);
                } else if (td1_w < 0) {
                    td1_x = fxToPx(ls.boxes[i].x);
                    td1_w = fxToPx(ls.boxes[i].w);
                }
            }
        }
        if (@abs(td0_w - 380.0) > 0.1 or @abs(td1_x - 380.0) > 0.1 or @abs(td1_w - 620.0) > 0.1 or @abs(th0_w - 380.0) > 0.1) {
            writeStdout("FAIL: table double-% regression failed!\n");
            std.process.exit(1);
        }
        const msg = std.fmt.bufPrint(&buf, "  [PASS] table 38%% width (no double-%%): th0={d:.1}px td0={d:.1}px td1=({d:.1}, {d:.1})px gap=0.0px\n", .{
            th0_w, td0_w, td1_x, td1_w,
        }) catch unreachable;
        writeStdout(msg);
    }

    // 2. Regression (M3): dom-rev MUST change on same-length href swap AND same-length text swap!
    {
        const m_good = try runPipelineOnce("<a href=\"https://good.ex/a\">Open</a>", "mem", 1000, 600, null, false);
        const m_evil = try runPipelineOnce("<a href=\"https://evil.ex/a\">Open</a>", "mem", 1000, 600, null, false);
        if (std.mem.eql(u8, &m_good.dom_rev_hex, &m_evil.dom_rev_hex)) {
            writeStdout("FAIL: dom-rev unchanged after same-length href swap!\n");
            std.process.exit(1);
        }
        const m_sub = try runPipelineOnce("<button>Submit</button>", "mem", 1000, 600, null, false);
        const m_can = try runPipelineOnce("<button>Cancel</button>", "mem", 1000, 600, null, false);
        if (std.mem.eql(u8, &m_sub.dom_rev_hex, &m_can.dom_rev_hex)) {
            writeStdout("FAIL: dom-rev unchanged after same-length button text swap!\n");
            std.process.exit(1);
        }
        const msg = std.fmt.bufPrint(&buf, "  [PASS] dom-rev SHA-256 sensitivity: href ({s} != {s}), btn ({s} != {s})\n", .{
            m_good.dom_rev_hex[0..12], m_evil.dom_rev_hex[0..12],
            m_sub.dom_rev_hex[0..12],  m_can.dom_rev_hex[0..12],
        }) catch unreachable;
        writeStdout(msg);
    }

    // 3. Regression (M3): :trust :untrusted-web + :secret true redaction on password inputs!
    {
        var arena = std.heap.ArenaAllocator.init(std.heap.page_allocator);
        defer arena.deinit();
        const a = arena.allocator();
        const html = "<form action=\"/login\"><input type=\"password\" name=\"pw\" value=\"hunter2\"></form>";
        const dom = try parseHtml(a, html);
        var ss = Stylesheet{};
        const cas = try computeStyles(a, &dom, &ss, false);
        const boxes = try a.alloc(core.LayoutBox, dom.nodes.items.len);
        const has_box = try a.alloc(bool, dom.nodes.items.len);
        @memset(has_box, false);
        var ls = LayoutState{ .dom = &dom, .styles = cas.styles, .boxes = boxes, .has_box = has_box };
        _ = ls.layoutNode(0, .{ .x = 0, .y = 0, .w = pxToFx(1000.0), .h = pxToFx(600.0) });
        ls.finalizeDomRev();
        const edn = try exportEdnDom(a, "mem", html.len, &dom, &ss, &ls, 1000, 600);
        if (std.mem.indexOf(u8, edn, ":trust :untrusted-web") == null or
            std.mem.indexOf(u8, edn, ":secret true") == null or
            std.mem.indexOf(u8, edn, "hunter2") != null)
        {
            writeStdout("FAIL: password secret redaction or trust tagging failed!\n");
            std.process.exit(1);
        }
        writeStdout("  [PASS] EDN taint & secret redaction (:trust :untrusted-web, :secret true, 0 plaintext leak)\n");
    }

    // 4. Regression (C1 + m2): Malformed HTML/CSS (NaN, Inf, huge dims, 300-deep nesting) under ReleaseSafe!
    {
        var arena = std.heap.ArenaAllocator.init(std.heap.page_allocator);
        defer arena.deinit();
        const a = arena.allocator();
        const bad_cases = [_][]const u8{
            "<div style=\"margin:nanpx;padding:infpx;width:-nanpx;height:-infpx;flex-grow:nan;font-size:nanpx;line-height:inf;gap:nanpx\">nan</div>",
            "<div style=\"width:999999999px;height:999999999px;margin:999999999px;padding:999999999px\">huge</div>",
            "<div style=\"display:flex;flex-direction:column;gap:12px\"><p>A</p><p>B</p></div>",
            "<table <tr <td unclosed <!-- broken comment",
            "",
        };
        for (bad_cases) |tc| {
            const m = try runPipelineOnce(tc, "fuzz", 1600, 1000, null, false);
            if (m.invariant_failures != 0) {
                writeStdout("FAIL: invariant failure on malformed case!\n");
                std.process.exit(1);
            }
        }
        // Deep nesting (300 nested <div>s)
        var deep: std.ArrayListUnmanaged(u8) = .empty;
        for (0..300) |_| try deep.appendSlice(a, "<div>");
        try deep.appendSlice(a, "deep-leaf");
        for (0..300) |_| try deep.appendSlice(a, "</div>");
        const m_deep = try runPipelineOnce(deep.items, "deep", 1600, 1000, null, false);
        if (m_deep.invariant_failures != 0) {
            writeStdout("FAIL: invariant failure on 300-deep nesting!\n");
            std.process.exit(1);
        }
        writeStdout("  [PASS] malformed HTML/CSS corpus (NaN/Inf/huge/broken/300-deep) with 0 panics & 0 Malm contract traps\n");
    }

    // 5. Regression (C2): CSS Grid respects grid-template-columns count (2 columns -> 2 rows for 4 items)!
    {
        var arena = std.heap.ArenaAllocator.init(std.heap.page_allocator);
        defer arena.deinit();
        const a = arena.allocator();
        const html = "<div style=\"display:grid;grid-template-columns:1fr 1fr;gap:20px\"><p>1</p><p>2</p><p>3</p><p>4</p></div>";
        const dom = try parseHtml(a, html);
        var ss = Stylesheet{};
        const cas = try computeStyles(a, &dom, &ss, false);
        const boxes = try a.alloc(core.LayoutBox, dom.nodes.items.len);
        const has_box = try a.alloc(bool, dom.nodes.items.len);
        @memset(has_box, false);
        var ls = LayoutState{ .dom = &dom, .styles = cas.styles, .boxes = boxes, .has_box = has_box };
        _ = ls.layoutNode(0, .{ .x = 0, .y = 0, .w = pxToFx(1000.0), .h = pxToFx(600.0) });

        var p_boxes: [4]core.LayoutBox = undefined;
        var pi: usize = 0;
        for (dom.nodes.items, 0..) |nd, i| {
            if (nd.tag == .p and ls.has_box[i] and pi < 4) {
                p_boxes[pi] = ls.boxes[i];
                pi += 1;
            }
        }
        if (pi != 4 or @abs(fxToPx(p_boxes[0].w) - 490.0) > 0.2 or @abs(fxToPx(p_boxes[1].x) - 510.0) > 0.2 or
            p_boxes[2].x != p_boxes[0].x or p_boxes[2].y <= p_boxes[0].y)
        {
            writeStdout("FAIL: CSS grid-template-columns wrapping failed!\n");
            std.process.exit(1);
        }
        writeStdout("  [PASS] CSS grid 2-column track sizing & row wrap (490px + 20px gap + 490px, row 2 wrapped)\n");
    }

    // 6. Exercise ALL remaining Malm-verified container & relational functions under ReleaseSafe!
    {
        const container = core.LayoutBox{ .x = 0, .y = 0, .w = pxToFx(1000.0), .h = pxToFx(800.0) };
        const pad = core.Insets{ .top = pxToFx(10.0), .right = pxToFx(10.0), .bottom = pxToFx(10.0), .left = pxToFx(10.0) };
        var specs: [64]core.ChildSpec = @splat(core.ChildSpec{});
        specs[0] = .{ .display = .block, .explicit_w = pxToFx(200.0), .explicit_h = pxToFx(40.0), .flex_grow = 100 };
        specs[1] = .{ .display = .block, .explicit_w = pxToFx(200.0), .explicit_h = pxToFx(40.0), .flex_grow = 100 };
        const blk_res = core.layout_block_container(container, pad, specs, 2);
        const flx_res = core.layout_flex_row_container(container, pad, specs, 2, pxToFx(10.0), false);
        const content = core.resolve_content_box(container, pad);
        const cur0 = core.FlexRowCursor{ .line_x = content.x, .line_y = content.y, .line_h = 0, .max_right = content.x, .items_on_line = 0 };
        const ok_flx = core.prove_adjacent_flex_non_overlap(content, cur0, specs[0], specs[1], 0, 0, pxToFx(10.0));
        const ok_blk = core.prove_adjacent_block_non_overlap(content, content.y, specs[0], specs[1]);
        if (blk_res.count != 2 or flx_res.count != 2 or !ok_flx or !ok_blk) {
            writeStdout("FAIL: Malm container/relational lemma check failed!\n");
            std.process.exit(1);
        }
        writeStdout("  [PASS] All 10 Malm-verified functions exercised under active runtime contracts\n");
    }
}

fn medianU64(arr: []u64) u64 {
    std.mem.sort(u64, arr, {}, std.sort.asc(u64));
    return arr[arr.len / 2];
}

pub fn main(init: std.process.Init.Minimal) !void {
    var arg_it = init.args.iterate();
    _ = arg_it.next(); // argv[0]

    var html_path_z: ?[:0]const u8 = null;
    var edn_out_z: ?[:0]const u8 = null;
    var bench_iters: usize = 30;
    var viewport_w: f32 = 1600.0;
    var viewport_h: f32 = 1000.0;
    var self_test = false;

    while (arg_it.next()) |arg| {
        if (std.mem.eql(u8, arg, "--self-test")) {
            self_test = true;
        } else if (std.mem.eql(u8, arg, "--edn-out")) {
            edn_out_z = arg_it.next();
        } else if (std.mem.eql(u8, arg, "--bench")) {
            if (arg_it.next()) |s| bench_iters = std.fmt.parseInt(usize, s, 10) catch 30;
        } else if (std.mem.eql(u8, arg, "--viewport-w")) {
            if (arg_it.next()) |s| viewport_w = std.fmt.parseFloat(f32, s) catch 1600.0;
        } else if (std.mem.eql(u8, arg, "--viewport-h")) {
            if (arg_it.next()) |s| viewport_h = std.fmt.parseFloat(f32, s) catch 1000.0;
        } else if (html_path_z == null) {
            html_path_z = arg;
        }
    }

    if (self_test) {
        try runSelfTests();
        if (html_path_z == null) return;
    }

    const path_z = html_path_z orelse {
        writeStdout("usage: glas_engine <html_path> [--edn-out path.edn] [--bench N] [--viewport-w 1600] [--self-test]\n");
        return;
    };

    var file_arena = std.heap.ArenaAllocator.init(std.heap.page_allocator);
    defer file_arena.deinit();
    const html = try readEntireFile(file_arena.allocator(), path_z.ptr);

    // Warmup + first run writes EDN output; separate 5-run CSS breakdown profile
    const first = try runPipelineOnce(html, path_z, viewport_w, viewport_h, if (edn_out_z) |e| e.ptr else null, false);
    var prof_p: [5]u64 = undefined;
    var prof_m: [5]u64 = undefined;
    var prof_a: [5]u64 = undefined;
    for (0..5) |k| {
        const pm_run = try runPipelineOnce(html, path_z, viewport_w, viewport_h, null, true);
        prof_p[k] = pm_run.css_parse_ns;
        prof_m[k] = pm_run.css_match_ns;
        prof_a[k] = pm_run.css_apply_ns;
    }

    // Timed iterations (zero per-node syscalls!) — pick the exact median-total run so stages sum cleanly!
    const IterTiming = struct {
        parse_ns: u64,
        css_ns: u64,
        layout_ns: u64,
        edn_ns: u64,
        tot_ns: u64,
        fn lessThan(_: void, a: @This(), b: @This()) bool {
            return a.tot_ns < b.tot_ns;
        }
    };
    const iters = @max(@as(usize, 1), bench_iters);
    const runs = try file_arena.allocator().alloc(IterTiming, iters);

    for (0..iters) |k| {
        const m = try runPipelineOnce(html, path_z, viewport_w, viewport_h, null, false);
        runs[k] = .{
            .parse_ns = m.parse_ns,
            .css_ns = m.css_ns,
            .layout_ns = m.layout_ns,
            .edn_ns = m.edn_ns,
            .tot_ns = m.parse_ns + m.css_ns + m.layout_ns + m.edn_ns,
        };
    }

    const pm = readProcSelfMem(file_arena.allocator());
    std.mem.sort(IterTiming, runs, {}, IterTiming.lessThan);
    const med = runs[iters / 2];
    const p_med = @as(f64, @floatFromInt(med.parse_ns)) / 1000.0;
    const c_med = @as(f64, @floatFromInt(med.css_ns)) / 1000.0;
    const l_med = @as(f64, @floatFromInt(med.layout_ns)) / 1000.0;
    const e_med = @as(f64, @floatFromInt(med.edn_ns)) / 1000.0;
    const t_med = @as(f64, @floatFromInt(med.tot_ns)) / 1000.0;
    const t_p95 = @as(f64, @floatFromInt(runs[(iters * 95) / 100].tot_ns)) / 1000.0;
    const cp_med = @as(f64, @floatFromInt(medianU64(&prof_p))) / 1000.0;
    const cm_med = @as(f64, @floatFromInt(medianU64(&prof_m))) / 1000.0;
    const ca_med = @as(f64, @floatFromInt(medianU64(&prof_a))) / 1000.0;

    const malm_rt = @import("malm_rt.zig");
    var out_buf: [2048]u8 = undefined;
    const part1 = std.fmt.bufPrint(&out_buf,
        \\Page: {s} ({d} bytes, {d:.1} KB)
        \\  DOM nodes           : {d} (elements: {d})
        \\  CSS rules parsed    : {d} (actual selector checks: {d})
        \\  Layout boxes emitted: {d} (document height: {d:.1} px @ {d:.0}x{d:.0} logical; MAX_DIM={d:.0} px)
        \\  Malm kernel calls   : {d} (contracts_checked={}, box_sign_failures={d})
        \\  DOM rev (SHA256-128): {s}
        \\  Timings (median of {d} runs):
        \\    HTML5 parse       : {d:.1} us
        \\    CSS total         : {d:.1} us (parse={d:.1} us, match={d:.1} us, decl_apply={d:.1} us)
        \\    Layout (Malm+Zig) : {d:.1} us
        \\    EDN DOM export    : {d:.1} us
        \\    Total end-to-end  : {d:.1} us (p95: {d:.1} us)
        \\
    , .{
        path_z,
        html.len,
        @as(f64, @floatFromInt(html.len)) / 1024.0,
        first.dom_nodes,
        first.element_nodes,
        first.css_rules,
        first.selector_checks,
        first.layout_boxes,
        first.doc_height_px,
        viewport_w,
        viewport_h,
        fxToPx(core.MAX_DIM),
        first.malm_calls,
        malm_rt.safe_mode,
        first.invariant_failures,
        first.dom_rev_hex[0..32],
        iters,
        p_med,
        c_med,
        cp_med,
        cm_med,
        ca_med,
        l_med,
        e_med,
        t_med,
        t_p95,
    }) catch unreachable;
    writeStdout(part1);

    const part2 = std.fmt.bufPrint(&out_buf,
        \\  Memory footprint:
        \\    Dense struct+EDN    : {d:.1} KB ({d} bytes)
        \\    Arena reserved peak : {d:.1} KB ({d} bytes)
        \\    EDN DOM view size   : {d:.1} KB ({d} bytes)
        \\    Process VmRSS/HWM   : {d} KB / {d} KB ({d:.2} MB)
        \\    smaps_rollup        : Rss={d} KB, Pss={d} KB, Anon={d} KB
        \\
    , .{
        @as(f64, @floatFromInt(first.struct_bytes)) / 1024.0,
        first.struct_bytes,
        @as(f64, @floatFromInt(first.arena_bytes)) / 1024.0,
        first.arena_bytes,
        @as(f64, @floatFromInt(first.edn_bytes)) / 1024.0,
        first.edn_bytes,
        pm.vm_rss_kb,
        pm.vm_hwm_kb,
        @as(f64, @floatFromInt(pm.vm_hwm_kb)) / 1024.0,
        pm.smaps_rss_kb,
        pm.smaps_pss_kb,
        pm.smaps_anon_kb,
    }) catch unreachable;
    writeStdout(part2);
    if (first.invariant_failures != 0) {
        std.process.exit(2);
    }
}
