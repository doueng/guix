const std = @import("std");

pub const NO_NODE: u32 = std.math.maxInt(u32);

pub const TagKind = enum(u8) {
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
    blockquote,
    h1,
    h2,
    h3,
    h4,
    h5,
    h6,
    ul,
    ol,
    li,
    dl,
    dt,
    dd,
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
    small,
    sup,
    sub,
    br,
    wbr,
    kbd,
    abbr,
    mark,
    cite,
    samp,
    time,
    del,
    ins,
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

pub const TAG_KIND_COUNT: usize = @typeInfo(TagKind).@"enum".field_names.len;

pub fn classifyTag(raw: []const u8) TagKind {
    var buf: [16]u8 = undefined;
    if (raw.len == 0 or raw.len > buf.len) return .other;
    for (raw, 0..) |c, idx| buf[idx] = std.ascii.toLower(c);
    const s = buf[0..raw.len];
    const map = std.StaticStringMap(TagKind).initComptime(.{
        .{ "html", .html },             .{ "head", .head },       .{ "body", .body },
        .{ "title", .title },           .{ "meta", .meta },       .{ "link", .link },
        .{ "style", .style },           .{ "script", .script },   .{ "main", .main_el },
        .{ "article", .article },       .{ "section", .section }, .{ "nav", .nav },
        .{ "footer", .footer },         .{ "header", .header },   .{ "aside", .aside },
        .{ "div", .div },               .{ "p", .p },             .{ "blockquote", .blockquote },
        .{ "h1", .h1 },                 .{ "h2", .h2 },           .{ "h3", .h3 },
        .{ "h4", .h4 },                 .{ "h5", .h5 },           .{ "h6", .h6 },
        .{ "ul", .ul },                 .{ "ol", .ol },           .{ "li", .li },
        .{ "dl", .dl },                 .{ "dt", .dt },           .{ "dd", .dd },
        .{ "table", .table },           .{ "thead", .thead },     .{ "tbody", .tbody },
        .{ "tfoot", .tfoot },           .{ "tr", .tr },           .{ "th", .th },
        .{ "td", .td },                 .{ "a", .a },             .{ "span", .span },
        .{ "code", .code },             .{ "pre", .pre },         .{ "b", .b },
        .{ "strong", .strong },         .{ "em", .em },           .{ "i", .i_el },
        .{ "small", .small },           .{ "sup", .sup },         .{ "sub", .sub },
        .{ "br", .br },                 .{ "wbr", .wbr },         .{ "kbd", .kbd },
        .{ "abbr", .abbr },             .{ "mark", .mark },       .{ "cite", .cite },
        .{ "samp", .samp },             .{ "time", .time },       .{ "del", .del },
        .{ "ins", .ins },               .{ "hr", .hr },           .{ "figure", .figure },
        .{ "figcaption", .figcaption }, .{ "details", .details }, .{ "summary", .summary },
        .{ "svg", .svg },               .{ "img", .img },         .{ "form", .form },
        .{ "input", .input },           .{ "button", .button },   .{ "label", .label },
    });
    return map.get(s) orelse .other;
}

fn isVoidTag(name: []const u8) bool {
    var buf: [16]u8 = undefined;
    if (name.len == 0 or name.len > buf.len) return false;
    for (name, 0..) |c, idx| buf[idx] = std.ascii.toLower(c);
    const s = buf[0..name.len];
    const voids = [_][]const u8{
        "area", "base", "br",    "col",    "embed", "hr",  "img", "input",
        "link", "meta", "param", "source", "track", "wbr",
    };
    for (voids) |v| {
        if (std.mem.eql(u8, s, v)) return true;
    }
    return false;
}

pub const DomNode = struct {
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
    attr_w: f32 = 0.0,
    attr_h: f32 = 0.0,
    colspan: u16 = 1,
    rowspan: u16 = 1,
    is_open: bool = false,
    text: []const u8 = "",
    parent: u32 = NO_NODE,
    first_child: u32 = NO_NODE,
    last_child: u32 = NO_NODE,
    next_sibling: u32 = NO_NODE,
    child_index: u32 = 0,
    elem_child_index: u32 = 0,
    attr_count: u16 = 0,
};

pub const DomTree = struct {
    nodes: std.ArrayListUnmanaged(DomNode) = .empty,
    css_chunks: std.ArrayListUnmanaged([]const u8) = .empty,
    title_text: []const u8 = "",
    body_id: u32 = NO_NODE,

    pub fn addNode(self: *DomTree, alloc: std.mem.Allocator, parent: u32, node: DomNode) !u32 {
        const idx: u32 = @intCast(self.nodes.items.len);
        var n = node;
        n.parent = parent;
        if (parent != NO_NODE) {
            const p = &self.nodes.items[parent];
            if (p.first_child == NO_NODE) {
                p.first_child = idx;
                p.last_child = idx;
                n.child_index = 0;
                n.elem_child_index = 0;
            } else {
                const prev = &self.nodes.items[p.last_child];
                prev.next_sibling = idx;
                n.child_index = prev.child_index + 1;
                if (n.tag != .text) {
                    var eidx: u32 = 0;
                    var scan = p.first_child;
                    while (scan != NO_NODE and scan != idx) : (scan = self.nodes.items[scan].next_sibling) {
                        if (self.nodes.items[scan].tag != .text) eidx += 1;
                    }
                    n.elem_child_index = eidx;
                }
                p.last_child = idx;
            }
        }
        try self.nodes.append(alloc, n);
        if (n.tag == .body and self.body_id == NO_NODE) self.body_id = idx;
        return idx;
    }
};

fn appendUtf8(out: *std.ArrayListUnmanaged(u8), alloc: std.mem.Allocator, cp: u21) !void {
    var buf: [4]u8 = undefined;
    const len = std.unicode.utf8Encode(cp, &buf) catch return;
    try out.appendSlice(alloc, buf[0..len]);
}

fn namedEntityCodepoint(ent: []const u8) ?u21 {
    const map = std.StaticStringMap(u21).initComptime(.{
        .{ "Auml", 0x00C4 },   .{ "auml", 0x00E4 },   .{ "Ouml", 0x00D6 },   .{ "ouml", 0x00F6 },
        .{ "Aring", 0x00C5 },  .{ "aring", 0x00E5 },  .{ "Uuml", 0x00DC },   .{ "uuml", 0x00FC },
        .{ "Eacute", 0x00C9 }, .{ "eacute", 0x00E9 }, .{ "Oslash", 0x00D8 }, .{ "oslash", 0x00F8 },
        .{ "AElig", 0x00C6 },  .{ "aelig", 0x00E6 },  .{ "szlig", 0x00DF },  .{ "deg", 0x00B0 },
        .{ "sect", 0x00A7 },   .{ "copy", 0x00A9 },   .{ "reg", 0x00AE },    .{ "trade", 0x2122 },
        .{ "laquo", 0x00AB },  .{ "raquo", 0x00BB },  .{ "para", 0x00B6 },   .{ "sup2", 0x00B2 },
        .{ "sup3", 0x00B3 },   .{ "frac12", 0x00BD }, .{ "frac14", 0x00BC }, .{ "frac34", 0x00BE },
        .{ "ensp", 0x2002 },   .{ "emsp", 0x2003 },   .{ "thinsp", 0x2009 }, .{ "dagger", 0x2020 },
        .{ "Dagger", 0x2021 }, .{ "prime", 0x2032 },  .{ "Prime", 0x2033 },  .{ "uarr", 0x2191 },
        .{ "darr", 0x2193 },   .{ "lArr", 0x21D0 },   .{ "rArr", 0x21D2 },   .{ "hArr", 0x21D4 },
        .{ "forall", 0x2200 }, .{ "exist", 0x2203 },  .{ "empty", 0x2205 },  .{ "isin", 0x2208 },
        .{ "notin", 0x2209 },  .{ "sum", 0x2211 },    .{ "infin", 0x221E },  .{ "and", 0x2227 },
        .{ "or", 0x2228 },     .{ "cap", 0x2229 },    .{ "cup", 0x222A },    .{ "sim", 0x223C },
        .{ "approx", 0x2248 }, .{ "ne", 0x2260 },     .{ "equiv", 0x2261 },  .{ "not", 0x00AC },
        .{ "check", 0x2713 },  .{ "cross", 0x2717 },  .{ "sigma", 0x03C3 },  .{ "Sigma", 0x03A3 },
        .{ "Delta", 0x0394 },  .{ "delta", 0x03B4 },  .{ "lambda", 0x03BB }, .{ "mu", 0x03BC },
        .{ "pi", 0x03C0 },     .{ "alpha", 0x03B1 },  .{ "beta", 0x03B2 },   .{ "gamma", 0x03B3 },
    });
    return map.get(ent);
}

pub fn decodeEntitiesIfNeeded(alloc: std.mem.Allocator, raw: []const u8) ![]const u8 {
    if (std.mem.indexOfScalar(u8, raw, '&') == null) return raw;
    var out: std.ArrayListUnmanaged(u8) = .empty;
    try out.ensureTotalCapacity(alloc, raw.len);
    var i: usize = 0;
    while (i < raw.len) {
        if (raw[i] == '&') {
            if (std.mem.indexOfScalarPos(u8, raw, i + 1, ';')) |semi| {
                if (semi - i <= 12) {
                    const ent = raw[i + 1 .. semi];
                    if (ent.len >= 2 and ent[0] == '#') {
                        const cp_opt: ?u32 = if (ent[1] == 'x' or ent[1] == 'X')
                            std.fmt.parseInt(u32, ent[2..], 16) catch null
                        else
                            std.fmt.parseInt(u32, ent[1..], 10) catch null;
                        if (cp_opt) |cp| {
                            if (cp > 0 and cp <= 0x10FFFF) {
                                try appendUtf8(&out, alloc, @intCast(cp));
                                i = semi + 1;
                                continue;
                            }
                        }
                    } else if (std.mem.eql(u8, ent, "amp")) {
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
                    } else if (std.mem.eql(u8, ent, "apos")) {
                        try out.append(alloc, '\'');
                        i = semi + 1;
                        continue;
                    } else if (std.mem.eql(u8, ent, "nbsp")) {
                        try out.append(alloc, ' ');
                        i = semi + 1;
                        continue;
                    } else if (std.mem.eql(u8, ent, "mdash")) {
                        try appendUtf8(&out, alloc, 0x2014);
                        i = semi + 1;
                        continue;
                    } else if (std.mem.eql(u8, ent, "ndash")) {
                        try appendUtf8(&out, alloc, 0x2013);
                        i = semi + 1;
                        continue;
                    } else if (std.mem.eql(u8, ent, "ldquo")) {
                        try appendUtf8(&out, alloc, 0x201C);
                        i = semi + 1;
                        continue;
                    } else if (std.mem.eql(u8, ent, "rdquo")) {
                        try appendUtf8(&out, alloc, 0x201D);
                        i = semi + 1;
                        continue;
                    } else if (std.mem.eql(u8, ent, "lsquo")) {
                        try appendUtf8(&out, alloc, 0x2018);
                        i = semi + 1;
                        continue;
                    } else if (std.mem.eql(u8, ent, "rsquo")) {
                        try appendUtf8(&out, alloc, 0x2019);
                        i = semi + 1;
                        continue;
                    } else if (std.mem.eql(u8, ent, "larr")) {
                        try appendUtf8(&out, alloc, 0x2190);
                        i = semi + 1;
                        continue;
                    } else if (std.mem.eql(u8, ent, "rarr")) {
                        try appendUtf8(&out, alloc, 0x2192);
                        i = semi + 1;
                        continue;
                    } else if (std.mem.eql(u8, ent, "harr")) {
                        try appendUtf8(&out, alloc, 0x2194);
                        i = semi + 1;
                        continue;
                    } else if (std.mem.eql(u8, ent, "le")) {
                        try appendUtf8(&out, alloc, 0x2264);
                        i = semi + 1;
                        continue;
                    } else if (std.mem.eql(u8, ent, "ge")) {
                        try appendUtf8(&out, alloc, 0x2265);
                        i = semi + 1;
                        continue;
                    } else if (std.mem.eql(u8, ent, "times")) {
                        try appendUtf8(&out, alloc, 0x00D7);
                        i = semi + 1;
                        continue;
                    } else if (std.mem.eql(u8, ent, "middot")) {
                        try appendUtf8(&out, alloc, 0x00B7);
                        i = semi + 1;
                        continue;
                    } else if (std.mem.eql(u8, ent, "hellip")) {
                        try appendUtf8(&out, alloc, 0x2026);
                        i = semi + 1;
                        continue;
                    } else if (std.mem.eql(u8, ent, "micro")) {
                        try appendUtf8(&out, alloc, 0x00B5);
                        i = semi + 1;
                        continue;
                    } else if (std.mem.eql(u8, ent, "minus")) {
                        try appendUtf8(&out, alloc, 0x2212);
                        i = semi + 1;
                        continue;
                    } else if (std.mem.eql(u8, ent, "plusmn")) {
                        try appendUtf8(&out, alloc, 0x00B1);
                        i = semi + 1;
                        continue;
                    } else if (std.mem.eql(u8, ent, "bull")) {
                        try appendUtf8(&out, alloc, 0x2022);
                        i = semi + 1;
                        continue;
                    } else if (namedEntityCodepoint(ent)) |cp| {
                        try appendUtf8(&out, alloc, cp);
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

fn isWhitespaceOnly(s: []const u8) bool {
    for (s) |c| {
        if (!std.ascii.isWhitespace(c)) return false;
    }
    return true;
}

pub fn parseHtml(alloc: std.mem.Allocator, html: []const u8) !DomTree {
    var dom = DomTree{};
    try dom.nodes.ensureTotalCapacity(alloc, @max(@as(usize, 256), html.len / 28));
    const root_id = try dom.addNode(alloc, NO_NODE, .{ .tag = .document, .tag_name = "#document" });

    var stack: std.ArrayListUnmanaged(u32) = .empty;
    try stack.ensureTotalCapacity(alloc, 64);
    try stack.append(alloc, root_id);

    var i: usize = 0;
    const n = html.len;
    var svg_depth: u32 = 0;
    var pre_depth: u32 = 0;

    while (i < n) {
        if (html[i] == '<') {
            if (i + 4 <= n and std.mem.eql(u8, html[i .. i + 4], "<!--")) {
                if (std.mem.indexOfPos(u8, html, i + 4, "-->")) |end_c| {
                    i = end_c + 3;
                } else break;
                continue;
            }
            if (i + 1 < n and (html[i + 1] == '!' or html[i + 1] == '?')) {
                if (std.mem.indexOfScalarPos(u8, html, i + 2, '>')) |gt| {
                    i = gt + 1;
                } else break;
                continue;
            }
            if (i + 1 < n and html[i + 1] == '/') {
                var j = i + 2;
                while (j < n and html[j] != '>' and !std.ascii.isWhitespace(html[j])) : (j += 1) {}
                const close_name = html[i + 2 .. j];
                const close_kind = classifyTag(close_name);
                if (std.mem.indexOfScalarPos(u8, html, j, '>')) |gt| {
                    i = gt + 1;
                } else i = n;

                var k: usize = stack.items.len;
                while (k > 1) {
                    k -= 1;
                    const nid = stack.items[k];
                    const nd = dom.nodes.items[nid];
                    if ((close_kind != .other and nd.tag == close_kind) or
                        std.ascii.eqlIgnoreCase(nd.tag_name, close_name))
                    {
                        var m = k;
                        while (m < stack.items.len) : (m += 1) {
                            const popped_tag = dom.nodes.items[stack.items[m]].tag;
                            if (popped_tag == .svg and svg_depth > 0) svg_depth -= 1;
                            if (popped_tag == .pre and pre_depth > 0) pre_depth -= 1;
                        }
                        stack.items.len = k;
                        break;
                    }
                }
                continue;
            }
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
                var attr_w: f32 = 0.0;
                var attr_h: f32 = 0.0;
                var colspan: u16 = 1;
                var rowspan: u16 = 1;
                var is_open = false;
                var attr_count: u16 = 0;
                var self_closing = false;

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
                        } else if (std.ascii.eqlIgnoreCase(a_name, "open")) {
                            is_open = true;
                        } else if (std.ascii.eqlIgnoreCase(a_name, "colspan")) {
                            const cs = std.fmt.parseInt(u16, a_val, 10) catch 1;
                            colspan = @max(@as(u16, 1), @min(@as(u16, 32), cs));
                        } else if (std.ascii.eqlIgnoreCase(a_name, "rowspan")) {
                            const rs = std.fmt.parseInt(u16, a_val, 10) catch 1;
                            rowspan = @max(@as(u16, 1), @min(@as(u16, 64), rs));
                        } else if (std.ascii.eqlIgnoreCase(a_name, "width")) {
                            const wv = std.fmt.parseFloat(f32, std.mem.trimEnd(u8, a_val, "px")) catch 0.0;
                            if (std.math.isFinite(wv) and wv > 0.0) attr_w = wv;
                        } else if (std.ascii.eqlIgnoreCase(a_name, "height")) {
                            const hv = std.fmt.parseFloat(f32, std.mem.trimEnd(u8, a_val, "px")) catch 0.0;
                            if (std.math.isFinite(hv) and hv > 0.0) attr_h = hv;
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

                // HTML5 implicit end-tag rules keep DOM structure aligned with Chromium on omitted closing tags.
                if (stack.items.len > 1 and svg_depth == 0) {
                    const top_tag = dom.nodes.items[stack.items[stack.items.len - 1]].tag;
                    if (tag_kind == .body and top_tag == .head) {
                        stack.items.len -= 1;
                    } else if (tag_kind == .li and top_tag == .li) {
                        stack.items.len -= 1;
                    } else if ((tag_kind == .dt or tag_kind == .dd) and (top_tag == .dt or top_tag == .dd)) {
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
                        // HTML5 tree builder wraps direct <tr> children of <table> in an implicit <tbody>.
                        if (dom.nodes.items[stack.items[stack.items.len - 1]].tag == .table) {
                            const tbody_id = try dom.addNode(alloc, stack.items[stack.items.len - 1], .{
                                .tag = .tbody,
                                .tag_name = "tbody",
                            });
                            try stack.append(alloc, tbody_id);
                        }
                    } else if ((tag_kind == .tbody or tag_kind == .tfoot) and (top_tag == .thead or top_tag == .tbody)) {
                        stack.items.len -= 1;
                    } else if (top_tag == .p and (tag_kind == .p or tag_kind == .div or tag_kind == .h1 or
                        tag_kind == .h2 or tag_kind == .h3 or tag_kind == .h4 or tag_kind == .ul or tag_kind == .ol or
                        tag_kind == .table or tag_kind == .section or tag_kind == .pre or tag_kind == .figure or
                        tag_kind == .blockquote or tag_kind == .hr or tag_kind == .dl or tag_kind == .details))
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
                    .attr_w = attr_w,
                    .attr_h = attr_h,
                    .colspan = colspan,
                    .rowspan = rowspan,
                    .is_open = is_open,
                    .attr_count = attr_count,
                });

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
                    if (tag_kind == .pre) pre_depth += 1;
                }
                continue;
            }
        }

        const t_start = i;
        if (html[i] == '<') i += 1;
        while (i < n and html[i] != '<') : (i += 1) {}
        const raw_text = html[t_start..i];
        const parent_id = stack.items[stack.items.len - 1];

        if (pre_depth > 0) {
            if (raw_text.len > 0 and svg_depth == 0) {
                const decoded = try decodeEntitiesIfNeeded(alloc, raw_text);
                _ = try dom.addNode(alloc, parent_id, .{
                    .tag = .text,
                    .tag_name = "#text",
                    .text = decoded,
                });
            }
        } else {
            // Preserve inter-element whitespace inside inline containers so adjacent spans keep word spaces.
            const ws_only = isWhitespaceOnly(raw_text);
            const parent_tag = dom.nodes.items[parent_id].tag;
            const keep_space = ws_only and (parent_tag == .p or parent_tag == .li or parent_tag == .td or
                parent_tag == .th or parent_tag == .a or parent_tag == .span or parent_tag == .h1 or
                parent_tag == .h2 or parent_tag == .h3 or parent_tag == .h4 or parent_tag == .blockquote or
                parent_tag == .dd or parent_tag == .dt or parent_tag == .figcaption or parent_tag == .summary);
            if (!ws_only or keep_space) {
                const text_val = if (ws_only) " " else try decodeEntitiesIfNeeded(alloc, raw_text);
                if (parent_tag == .title and dom.title_text.len == 0) {
                    dom.title_text = std.mem.trim(u8, text_val, " \t\r\n");
                }
                if (svg_depth == 0) {
                    _ = try dom.addNode(alloc, parent_id, .{
                        .tag = .text,
                        .tag_name = "#text",
                        .text = text_val,
                    });
                }
            }
        }
    }

    return dom;
}
