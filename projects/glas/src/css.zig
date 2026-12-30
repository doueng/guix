const std = @import("std");
const html_mod = @import("html.zig");
const font_mod = @import("font.zig");

const DomTree = html_mod.DomTree;
const DomNode = html_mod.DomNode;
const TagKind = html_mod.TagKind;
const NO_NODE = html_mod.NO_NODE;
const TAG_KIND_COUNT = html_mod.TAG_KIND_COUNT;

pub const Rgba8 = struct {
    r: u8,
    g: u8,
    b: u8,
    a: u8 = 255,

    pub fn pack(self: Rgba8) u32 {
        return @as(u32, self.r) | (@as(u32, self.g) << 8) | (@as(u32, self.b) << 16) | (@as(u32, self.a) << 24);
    }
};

pub const CssDisplay = enum(u8) {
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

pub const FontFamilyKind = enum(u8) {
    serif,
    display,
    sans,
    mono,
};

pub const FloatKind = enum(u8) {
    none,
    left,
    right,
};

pub const WhiteSpaceKind = enum(u8) {
    normal,
    pre,
    nowrap,
};

pub const TextAlignKind = enum(u8) {
    left,
    center,
    right,
};

pub const LengthUnit = enum(u8) {
    px,
    em,
    rem,
    pct,
    auto,
    none,
};

pub const CssLength = struct {
    val: f32 = 0.0,
    unit: LengthUnit = .px,

    pub fn resolve(self: CssLength, font_px: f32, root_px: f32, basis_px: f32) ?f32 {
        return switch (self.unit) {
            .px => self.val,
            .em => self.val * font_px,
            .rem => self.val * root_px,
            .pct => if (basis_px > 0.0) (self.val / 100.0) * basis_px else null,
            .auto, .none => null,
        };
    }
};

pub const LineHeightSpec = union(enum) {
    normal,
    factor: f32,
    length: CssLength,
};

pub const FourSidesSpec = struct {
    top: CssLength = .{},
    right: CssLength = .{},
    bottom: CssLength = .{},
    left: CssLength = .{},
};

pub const FlexShorthand = struct {
    grow: i32 = 0,
    has_basis: bool = false,
    basis: CssLength = .{},
};

pub const FontShorthand = struct {
    italic: bool = false,
    bold: bool = false,
    size: CssLength = .{ .val = 15.0, .unit = .px },
    has_lh: bool = false,
    lh: LineHeightSpec = .normal,
    has_family: bool = false,
    family: FontFamilyKind = .sans,
};

pub const BorderSpec = struct {
    width_px: f32 = 0.0,
    has_color: bool = false,
    color: Rgba8 = .{ .r = 0, .g = 0, .b = 0, .a = 255 },
};

// Declarations are pre-parsed once at stylesheet parse time so cascade application does zero string parsing.
pub const ParsedDecl = union(enum) {
    display: CssDisplay,
    flex_dir_col: bool,
    flex_wrap: bool,
    flex_grow: i32,
    flex_short: FlexShorthand,
    grid_cols: u32,
    gap: CssLength,
    font_size: CssLength,
    font_size_inherit: void,
    font_weight_bold: bool,
    font_italic: bool,
    font_family: FontFamilyKind,
    font_short: FontShorthand,
    line_height: LineHeightSpec,
    letter_spacing: CssLength,
    width: CssLength,
    max_width: CssLength,
    min_width: CssLength,
    height: CssLength,
    min_height: CssLength,
    margin: FourSidesSpec,
    margin_top: CssLength,
    margin_right: CssLength,
    margin_bottom: CssLength,
    margin_left: CssLength,
    padding: FourSidesSpec,
    padding_top: CssLength,
    padding_right: CssLength,
    padding_bottom: CssLength,
    padding_left: CssLength,
    border_all: BorderSpec,
    border_top: BorderSpec,
    border_right: BorderSpec,
    border_bottom: BorderSpec,
    border_left: BorderSpec,
    border_box: bool,
    border_collapse: bool,
    float_kind: FloatKind,
    white_space: WhiteSpaceKind,
    text_align: TextAlignKind,
    color: Rgba8,
    bg_color: Rgba8,
    bg_none: void,
    pos_abs: bool,
};

pub const ComputedStyle = struct {
    display: CssDisplay = .block,
    font_family: FontFamilyKind = .serif,
    font_size_px: f32 = 15.0,
    font_bold: bool = false,
    font_italic: bool = false,
    line_height: LineHeightSpec = .normal,
    letter_spacing_px: f32 = 0.0,
    width_px: f32 = -1.0,
    width_pct: f32 = -1.0,
    max_width_px: f32 = -1.0,
    max_width_pct: f32 = -1.0,
    min_width_px: f32 = 0.0,
    height_px: f32 = -1.0,
    min_height_px: f32 = 0.0,
    margin_top: f32 = 0.0,
    margin_right: f32 = 0.0,
    margin_bottom: f32 = 0.0,
    margin_left: f32 = 0.0,
    margin_left_pct: f32 = 0.0,
    margin_right_pct: f32 = 0.0,
    margin_auto_x: bool = false,
    pad_top: f32 = 0.0,
    pad_right: f32 = 0.0,
    pad_bottom: f32 = 0.0,
    pad_left: f32 = 0.0,
    pad_left_pct: f32 = 0.0,
    pad_right_pct: f32 = 0.0,
    border_top: f32 = 0.0,
    border_right: f32 = 0.0,
    border_bottom: f32 = 0.0,
    border_left: f32 = 0.0,
    border_top_color: Rgba8 = .{ .r = 204, .g = 193, .b = 183, .a = 0 },
    border_right_color: Rgba8 = .{ .r = 204, .g = 193, .b = 183, .a = 0 },
    border_bottom_color: Rgba8 = .{ .r = 204, .g = 193, .b = 183, .a = 0 },
    border_left_color: Rgba8 = .{ .r = 204, .g = 193, .b = 183, .a = 0 },
    border_box: bool = false,
    border_collapse: bool = false,
    gap_px: f32 = 0.0,
    flex_grow: i32 = 0,
    grid_cols: u32 = 1,
    float_kind: FloatKind = .none,
    white_space: WhiteSpaceKind = .normal,
    text_align: TextAlignKind = .left,
    color: Rgba8 = .{ .r = 51, .g = 48, .b = 46, .a = 255 },
    bg_color: Rgba8 = .{ .r = 0, .g = 0, .b = 0, .a = 0 },
    pos_abs: bool = false,

    pub fn fontSlot(self: ComputedStyle) font_mod.FontSlot {
        return switch (self.font_family) {
            .display => .display,
            .mono => if (self.font_bold) .mono_bold else if (self.font_italic) .mono_italic else .mono_regular,
            .sans => if (self.font_bold) .sans_bold else .sans_regular,
            .serif => if (self.font_bold) .serif_bold else if (self.font_italic) .serif_italic else .serif_regular,
        };
    }

    pub fn resolvedLineHeightPx(self: ComputedStyle, fonts: *const font_mod.FontSet, root_px: f32) f32 {
        return switch (self.line_height) {
            .normal => fonts.normalLineHeightPx(self.fontSlot(), self.font_size_px),
            .factor => |f| self.font_size_px * f,
            .length => |len| len.resolve(self.font_size_px, root_px, self.font_size_px) orelse fonts.normalLineHeightPx(self.fontSlot(), self.font_size_px),
        };
    }
};

pub const CssVar = struct {
    name: []const u8,
    val: []const u8,
};

pub const SimpleSelector = struct {
    tag_kind: ?TagKind = null,
    tag: []const u8 = "",
    id: []const u8 = "",
    class1: []const u8 = "",
    class2: []const u8 = "",
    first_child: bool = false,
    last_child: bool = false,
    req_open: bool = false,
    unsupported_pseudo: bool = false,
};

pub const ComplexSelector = struct {
    parts: [3]SimpleSelector = undefined,
    direct_child: [2]bool = .{ false, false },
    part_count: u8 = 0,
    spec_id: u16 = 0,
    spec_cls: u16 = 0,
    spec_tag: u16 = 0,

    pub fn target(self: ComplexSelector) SimpleSelector {
        return if (self.part_count > 0) self.parts[self.part_count - 1] else .{};
    }
};

pub const CssRule = struct {
    sel: ComplexSelector,
    decls_start: u32,
    decls_len: u32,
    order: u32,
};

pub const RuleBucket = std.ArrayListUnmanaged(u32);

pub const Stylesheet = struct {
    vars: std.ArrayListUnmanaged(CssVar) = .empty,
    decls: std.ArrayListUnmanaged(ParsedDecl) = .empty,
    rules: std.ArrayListUnmanaged(CssRule) = .empty,
    root_font_px: f32 = 16.0,

    // Rightmost-selector buckets avoid scanning irrelevant rules against every DOM element.
    by_id: std.StringHashMapUnmanaged(RuleBucket) = .empty,
    by_class: std.StringHashMapUnmanaged(RuleBucket) = .empty,
    by_tag: [TAG_KIND_COUNT]RuleBucket = @splat(.empty),
    universal: RuleBucket = .empty,

    pub fn lookupVar(self: *const Stylesheet, name: []const u8) ?[]const u8 {
        var idx = self.vars.items.len;
        while (idx > 0) {
            idx -= 1;
            if (std.mem.eql(u8, self.vars.items[idx].name, name)) return self.vars.items[idx].val;
        }
        return null;
    }

    fn resolveVar(self: *const Stylesheet, raw: []const u8) []const u8 {
        const t = std.mem.trim(u8, raw, " \t\r\n");
        if (std.mem.startsWith(u8, t, "var(") and std.mem.endsWith(u8, t, ")")) {
            const inner = std.mem.trim(u8, t[4 .. t.len - 1], " \t");
            const comma = std.mem.indexOfScalar(u8, inner, ',');
            const vname = std.mem.trim(u8, if (comma) |c| inner[0..c] else inner, " \t");
            if (self.lookupVar(vname)) |resolved| return resolved;
            if (comma) |c| return std.mem.trim(u8, inner[c + 1 ..], " \t");
        }
        return t;
    }

    fn indexRule(self: *Stylesheet, alloc: std.mem.Allocator, rule_idx: u32, tgt: SimpleSelector) !void {
        if (tgt.id.len > 0) {
            const gop = try self.by_id.getOrPut(alloc, tgt.id);
            if (!gop.found_existing) gop.value_ptr.* = .empty;
            try gop.value_ptr.append(alloc, rule_idx);
        } else if (tgt.class1.len > 0) {
            const gop = try self.by_class.getOrPut(alloc, tgt.class1);
            if (!gop.found_existing) gop.value_ptr.* = .empty;
            try gop.value_ptr.append(alloc, rule_idx);
        } else if (tgt.tag_kind) |tk| {
            try self.by_tag[@backingInt(tk)].append(alloc, rule_idx);
        } else {
            try self.universal.append(alloc, rule_idx);
        }
    }
};

fn parseHexDigit(c: u8) ?u8 {
    if (c >= '0' and c <= '9') return c - '0';
    if (c >= 'a' and c <= 'f') return c - 'a' + 10;
    if (c >= 'A' and c <= 'F') return c - 'A' + 10;
    return null;
}

pub fn parseColor(raw: []const u8) ?Rgba8 {
    const t = std.mem.trim(u8, raw, " \t\r\n");
    if (t.len == 0) return null;
    if (t[0] == '#') {
        if (t.len == 4) {
            const r = parseHexDigit(t[1]) orelse return null;
            const g = parseHexDigit(t[2]) orelse return null;
            const b = parseHexDigit(t[3]) orelse return null;
            return .{ .r = r * 17, .g = g * 17, .b = b * 17, .a = 255 };
        }
        if (t.len == 7 or t.len == 9) {
            const r = ((parseHexDigit(t[1]) orelse return null) << 4) | (parseHexDigit(t[2]) orelse return null);
            const g = ((parseHexDigit(t[3]) orelse return null) << 4) | (parseHexDigit(t[4]) orelse return null);
            const b = ((parseHexDigit(t[5]) orelse return null) << 4) | (parseHexDigit(t[6]) orelse return null);
            const a: u8 = if (t.len == 9)
                (((parseHexDigit(t[7]) orelse return null) << 4) | (parseHexDigit(t[8]) orelse return null))
            else
                255;
            return .{ .r = r, .g = g, .b = b, .a = a };
        }
        return null;
    }
    if (std.mem.startsWith(u8, t, "rgba(") or std.mem.startsWith(u8, t, "rgb(")) {
        const open = std.mem.indexOfScalar(u8, t, '(') orelse return null;
        const close = std.mem.lastIndexOfScalar(u8, t, ')') orelse return null;
        if (close <= open) return null;
        var it = std.mem.tokenizeAny(u8, t[open + 1 .. close], ", /");
        const rs = it.next() orelse return null;
        const gs = it.next() orelse return null;
        const bs = it.next() orelse return null;
        const rf = std.fmt.parseFloat(f32, rs) catch return null;
        const gf = std.fmt.parseFloat(f32, gs) catch return null;
        const bf = std.fmt.parseFloat(f32, bs) catch return null;
        var af: f32 = 1.0;
        if (it.next()) |as| {
            af = std.fmt.parseFloat(f32, as) catch 1.0;
        }
        if (!std.math.isFinite(rf) or !std.math.isFinite(gf) or !std.math.isFinite(bf) or !std.math.isFinite(af)) return null;
        return .{
            .r = @intFromFloat(std.math.clamp(rf, 0.0, 255.0)),
            .g = @intFromFloat(std.math.clamp(gf, 0.0, 255.0)),
            .b = @intFromFloat(std.math.clamp(bf, 0.0, 255.0)),
            .a = @intFromFloat(std.math.clamp(af * 255.0, 0.0, 255.0)),
        };
    }
    if (std.ascii.eqlIgnoreCase(t, "transparent")) return .{ .r = 0, .g = 0, .b = 0, .a = 0 };
    if (std.ascii.eqlIgnoreCase(t, "white")) return .{ .r = 255, .g = 255, .b = 255, .a = 255 };
    if (std.ascii.eqlIgnoreCase(t, "black")) return .{ .r = 0, .g = 0, .b = 0, .a = 255 };
    return null;
}

pub fn parseLengthSpec(raw: []const u8) ?CssLength {
    const t = std.mem.trim(u8, raw, " \t\r\n");
    if (t.len == 0) return null;
    if (std.mem.eql(u8, t, "auto")) return .{ .val = 0.0, .unit = .auto };
    if (std.mem.eql(u8, t, "none")) return .{ .val = 0.0, .unit = .none };
    if (std.mem.eql(u8, t, "0")) return .{ .val = 0.0, .unit = .px };
    if (std.mem.endsWith(u8, t, "rem")) {
        const v = std.fmt.parseFloat(f32, t[0 .. t.len - 3]) catch return null;
        return if (std.math.isFinite(v)) .{ .val = v, .unit = .rem } else null;
    }
    if (std.mem.endsWith(u8, t, "em")) {
        const v = std.fmt.parseFloat(f32, t[0 .. t.len - 2]) catch return null;
        return if (std.math.isFinite(v)) .{ .val = v, .unit = .em } else null;
    }
    if (std.mem.endsWith(u8, t, "px")) {
        const v = std.fmt.parseFloat(f32, t[0 .. t.len - 2]) catch return null;
        return if (std.math.isFinite(v)) .{ .val = v, .unit = .px } else null;
    }
    if (std.mem.endsWith(u8, t, "%")) {
        const v = std.fmt.parseFloat(f32, t[0 .. t.len - 1]) catch return null;
        return if (std.math.isFinite(v)) .{ .val = v, .unit = .pct } else null;
    }
    const v = std.fmt.parseFloat(f32, t) catch return null;
    return if (std.math.isFinite(v)) .{ .val = v, .unit = .px } else null;
}

fn parseFourSidesSpec(val: []const u8) ?FourSidesSpec {
    var toks: [4][]const u8 = undefined;
    var cnt: usize = 0;
    var it = std.mem.tokenizeAny(u8, val, " \t");
    while (it.next()) |tok| {
        if (cnt < 4) {
            toks[cnt] = tok;
            cnt += 1;
        }
    }
    if (cnt == 0) return null;
    var vals: [4]CssLength = @splat(.{});
    for (0..cnt) |idx| {
        vals[idx] = parseLengthSpec(toks[idx]) orelse .{};
    }
    return switch (cnt) {
        1 => .{ .top = vals[0], .right = vals[0], .bottom = vals[0], .left = vals[0] },
        2 => .{ .top = vals[0], .right = vals[1], .bottom = vals[0], .left = vals[1] },
        3 => .{ .top = vals[0], .right = vals[1], .bottom = vals[2], .left = vals[1] },
        else => .{ .top = vals[0], .right = vals[1], .bottom = vals[2], .left = vals[3] },
    };
}

fn classifyFontFamily(val: []const u8) ?FontFamilyKind {
    if (std.mem.indexOf(u8, val, "Newsreader") != null or std.mem.indexOf(u8, val, "display") != null) return .display;
    if (std.mem.indexOf(u8, val, "mono") != null or std.mem.indexOf(u8, val, "Mono") != null or
        std.mem.indexOf(u8, val, "Consolas") != null or std.mem.indexOf(u8, val, "Menlo") != null) return .mono;
    if (std.mem.indexOf(u8, val, "Source Serif") != null or std.mem.indexOf(u8, val, "Georgia") != null or
        std.mem.indexOf(u8, val, "Serif") != null) return .serif;
    if (std.mem.indexOf(u8, val, "sans") != null or std.mem.indexOf(u8, val, "system-ui") != null or
        std.mem.indexOf(u8, val, "Segoe") != null) return .sans;
    if (std.mem.indexOf(u8, val, "serif") != null) return .serif;
    return null;
}

fn parseBorderSpec(ss: *const Stylesheet, raw: []const u8) BorderSpec {
    const t = std.mem.trim(u8, raw, " \t\r\n");
    if (std.mem.eql(u8, t, "none") or std.mem.eql(u8, t, "0")) return .{ .width_px = 0.0 };
    var spec = BorderSpec{ .width_px = 1.0 };
    var it = std.mem.tokenizeAny(u8, t, " \t");
    while (it.next()) |tok_raw| {
        const tok = ss.resolveVar(tok_raw);
        if (std.mem.endsWith(u8, tok, "px")) {
            if (std.fmt.parseFloat(f32, tok[0 .. tok.len - 2])) |w| {
                if (std.math.isFinite(w) and w >= 0.0) spec.width_px = @min(32.0, w);
            } else |_| {}
        } else if (std.mem.eql(u8, tok, "none") or std.mem.eql(u8, tok, "0")) {
            spec.width_px = 0.0;
        } else if (parseColor(tok)) |col| {
            spec.color = col;
            spec.has_color = true;
        }
    }
    return spec;
}

fn parseGridColCount(val: []const u8) u32 {
    if (std.mem.indexOf(u8, val, "repeat(")) |rp| {
        const rest = val[rp + 7 ..];
        const comma = std.mem.indexOfScalar(u8, rest, ',') orelse return 1;
        const cnt_str = std.mem.trim(u8, rest[0..comma], " \t");
        if (std.fmt.parseInt(u32, cnt_str, 10)) |c| {
            return @max(@as(u32, 1), @min(@as(u32, 16), c));
        } else |_| {
            // `repeat(auto-fit, minmax(220px, 1fr))` defaults to 3 columns on desktop docs width.
            return 3;
        }
    }
    var cnt: u32 = 0;
    var depth: u32 = 0;
    var in_tok = false;
    for (val) |c| {
        if (c == '(') {
            depth += 1;
            in_tok = true;
        } else if (c == ')') {
            if (depth > 0) depth -= 1;
        } else if (depth == 0 and std.ascii.isWhitespace(c)) {
            if (in_tok) {
                cnt += 1;
                in_tok = false;
            }
        } else {
            in_tok = true;
        }
    }
    if (in_tok) cnt += 1;
    return @max(@as(u32, 1), cnt);
}

fn parseFontShorthand(val: []const u8) ?FontShorthand {
    var fs = FontShorthand{};
    var found_size = false;
    var it = std.mem.tokenizeAny(u8, val, " \t");
    while (it.next()) |tok| {
        if (!found_size) {
            if (std.mem.eql(u8, tok, "italic") or std.mem.eql(u8, tok, "oblique")) {
                fs.italic = true;
                continue;
            }
            if (std.mem.eql(u8, tok, "bold") or std.mem.eql(u8, tok, "600") or std.mem.eql(u8, tok, "700")) {
                fs.bold = true;
                continue;
            }
            if (std.mem.eql(u8, tok, "normal") or std.mem.eql(u8, tok, "400") or std.mem.eql(u8, tok, "500")) {
                continue;
            }
            if (std.mem.indexOfScalar(u8, tok, '/')) |slash| {
                if (parseLengthSpec(tok[0..slash])) |sz| {
                    fs.size = sz;
                    found_size = true;
                    const lh_s = tok[slash + 1 ..];
                    if (std.mem.eql(u8, lh_s, "normal")) {
                        fs.lh = .normal;
                        fs.has_lh = true;
                    } else if (std.fmt.parseFloat(f32, lh_s)) |f| {
                        if (std.math.isFinite(f)) {
                            fs.lh = .{ .factor = std.math.clamp(f, 0.8, 10.0) };
                            fs.has_lh = true;
                        }
                    } else |_| {
                        if (parseLengthSpec(lh_s)) |l| {
                            fs.lh = .{ .length = l };
                            fs.has_lh = true;
                        }
                    }
                    break;
                }
            } else if (parseLengthSpec(tok)) |sz| {
                fs.size = sz;
                found_size = true;
                break;
            }
        }
    }
    if (!found_size) return null;
    const rest = it.rest();
    if (classifyFontFamily(rest)) |fam| {
        fs.family = fam;
        fs.has_family = true;
    }
    return fs;
}

pub fn parseSingleDecl(ss: *const Stylesheet, prop: []const u8, raw_val: []const u8) ?ParsedDecl {
    const val = ss.resolveVar(raw_val);
    if (val.len == 0) return null;

    if (std.mem.eql(u8, prop, "display")) {
        if (std.mem.eql(u8, val, "none")) return .{ .display = .none };
        if (std.mem.eql(u8, val, "block") or std.mem.eql(u8, val, "list-item")) return .{ .display = .block };
        if (std.mem.eql(u8, val, "inline")) return .{ .display = .inline_el };
        if (std.mem.eql(u8, val, "inline-block")) return .{ .display = .inline_block };
        if (std.mem.eql(u8, val, "flex") or std.mem.eql(u8, val, "inline-flex")) return .{ .display = .flex_row };
        if (std.mem.eql(u8, val, "grid")) return .{ .display = .grid_cols };
        if (std.mem.eql(u8, val, "table")) return .{ .display = .table };
        if (std.mem.eql(u8, val, "table-row")) return .{ .display = .table_row };
        if (std.mem.eql(u8, val, "table-cell")) return .{ .display = .table_cell };
    } else if (std.mem.eql(u8, prop, "flex-direction")) {
        return .{ .flex_dir_col = std.mem.eql(u8, val, "column") };
    } else if (std.mem.eql(u8, prop, "flex-wrap")) {
        return .{ .flex_wrap = std.mem.eql(u8, val, "wrap") };
    } else if (std.mem.eql(u8, prop, "flex-grow")) {
        const g = std.fmt.parseFloat(f32, val) catch return null;
        if (!std.math.isFinite(g)) return null;
        return .{ .flex_grow = @intFromFloat(std.math.clamp(g * 100.0, 0.0, 1000.0)) };
    } else if (std.mem.eql(u8, prop, "flex")) {
        var fs = FlexShorthand{};
        var it = std.mem.tokenizeScalar(u8, val, ' ');
        if (it.next()) |g_tok| {
            const g = std.fmt.parseFloat(f32, g_tok) catch 0.0;
            if (std.math.isFinite(g)) fs.grow = @intFromFloat(std.math.clamp(g * 100.0, 0.0, 1000.0));
        }
        _ = it.next();
        if (it.next()) |b_tok| {
            if (parseLengthSpec(b_tok)) |bl| {
                fs.has_basis = true;
                fs.basis = bl;
            }
        }
        return .{ .flex_short = fs };
    } else if (std.mem.eql(u8, prop, "grid-template-columns")) {
        return .{ .grid_cols = parseGridColCount(val) };
    } else if (std.mem.eql(u8, prop, "gap") or std.mem.eql(u8, prop, "column-gap") or std.mem.eql(u8, prop, "grid-gap")) {
        var it = std.mem.tokenizeAny(u8, val, " \t");
        if (it.next()) |first| {
            if (parseLengthSpec(first)) |l| return .{ .gap = l };
        }
    } else if (std.mem.eql(u8, prop, "font")) {
        if (parseFontShorthand(val)) |fs| return .{ .font_short = fs };
    } else if (std.mem.eql(u8, prop, "font-size")) {
        if (std.mem.eql(u8, val, "inherit")) return .{ .font_size_inherit = {} };
        if (parseLengthSpec(val)) |l| return .{ .font_size = l };
    } else if (std.mem.eql(u8, prop, "font-weight")) {
        if (std.mem.eql(u8, val, "bold") or std.mem.eql(u8, val, "600") or std.mem.eql(u8, val, "700") or std.mem.eql(u8, val, "800")) {
            return .{ .font_weight_bold = true };
        }
        return .{ .font_weight_bold = false };
    } else if (std.mem.eql(u8, prop, "font-style")) {
        return .{ .font_italic = std.mem.eql(u8, val, "italic") or std.mem.eql(u8, val, "oblique") };
    } else if (std.mem.eql(u8, prop, "font-family")) {
        if (classifyFontFamily(val)) |fam| return .{ .font_family = fam };
    } else if (std.mem.eql(u8, prop, "line-height")) {
        if (std.mem.eql(u8, val, "normal")) return .{ .line_height = .normal };
        if (std.fmt.parseFloat(f32, val)) |lh| {
            if (std.math.isFinite(lh)) return .{ .line_height = .{ .factor = std.math.clamp(lh, 0.8, 10.0) } };
        } else |_| {
            if (parseLengthSpec(val)) |l| return .{ .line_height = .{ .length = l } };
        }
    } else if (std.mem.eql(u8, prop, "letter-spacing")) {
        if (parseLengthSpec(val)) |l| return .{ .letter_spacing = l };
    } else if (std.mem.eql(u8, prop, "width")) {
        if (parseLengthSpec(val)) |l| return .{ .width = l };
    } else if (std.mem.eql(u8, prop, "max-width")) {
        if (parseLengthSpec(val)) |l| return .{ .max_width = l };
    } else if (std.mem.eql(u8, prop, "min-width")) {
        if (parseLengthSpec(val)) |l| return .{ .min_width = l };
    } else if (std.mem.eql(u8, prop, "height")) {
        if (parseLengthSpec(val)) |l| return .{ .height = l };
    } else if (std.mem.eql(u8, prop, "min-height")) {
        if (parseLengthSpec(val)) |l| return .{ .min_height = l };
    } else if (std.mem.eql(u8, prop, "margin")) {
        if (parseFourSidesSpec(val)) |fs| return .{ .margin = fs };
    } else if (std.mem.eql(u8, prop, "margin-top")) {
        if (parseLengthSpec(val)) |l| return .{ .margin_top = l };
    } else if (std.mem.eql(u8, prop, "margin-right")) {
        if (parseLengthSpec(val)) |l| return .{ .margin_right = l };
    } else if (std.mem.eql(u8, prop, "margin-bottom")) {
        if (parseLengthSpec(val)) |l| return .{ .margin_bottom = l };
    } else if (std.mem.eql(u8, prop, "margin-left")) {
        if (parseLengthSpec(val)) |l| return .{ .margin_left = l };
    } else if (std.mem.eql(u8, prop, "padding")) {
        if (parseFourSidesSpec(val)) |fs| return .{ .padding = fs };
    } else if (std.mem.eql(u8, prop, "padding-top")) {
        if (parseLengthSpec(val)) |l| return .{ .padding_top = l };
    } else if (std.mem.eql(u8, prop, "padding-right")) {
        if (parseLengthSpec(val)) |l| return .{ .padding_right = l };
    } else if (std.mem.eql(u8, prop, "padding-bottom")) {
        if (parseLengthSpec(val)) |l| return .{ .padding_bottom = l };
    } else if (std.mem.eql(u8, prop, "padding-left")) {
        if (parseLengthSpec(val)) |l| return .{ .padding_left = l };
    } else if (std.mem.eql(u8, prop, "border")) {
        return .{ .border_all = parseBorderSpec(ss, val) };
    } else if (std.mem.eql(u8, prop, "border-top")) {
        return .{ .border_top = parseBorderSpec(ss, val) };
    } else if (std.mem.eql(u8, prop, "border-right")) {
        return .{ .border_right = parseBorderSpec(ss, val) };
    } else if (std.mem.eql(u8, prop, "border-bottom")) {
        return .{ .border_bottom = parseBorderSpec(ss, val) };
    } else if (std.mem.eql(u8, prop, "border-left")) {
        return .{ .border_left = parseBorderSpec(ss, val) };
    } else if (std.mem.eql(u8, prop, "box-sizing")) {
        return .{ .border_box = std.mem.eql(u8, val, "border-box") };
    } else if (std.mem.eql(u8, prop, "border-collapse")) {
        return .{ .border_collapse = std.mem.eql(u8, val, "collapse") };
    } else if (std.mem.eql(u8, prop, "float")) {
        if (std.mem.eql(u8, val, "right")) return .{ .float_kind = .right };
        if (std.mem.eql(u8, val, "left")) return .{ .float_kind = .left };
        return .{ .float_kind = .none };
    } else if (std.mem.eql(u8, prop, "white-space")) {
        if (std.mem.eql(u8, val, "pre") or std.mem.eql(u8, val, "pre-wrap")) return .{ .white_space = .pre };
        if (std.mem.eql(u8, val, "nowrap")) return .{ .white_space = .nowrap };
        return .{ .white_space = .normal };
    } else if (std.mem.eql(u8, prop, "text-align")) {
        if (std.mem.eql(u8, val, "center")) return .{ .text_align = .center };
        if (std.mem.eql(u8, val, "right")) return .{ .text_align = .right };
        return .{ .text_align = .left };
    } else if (std.mem.eql(u8, prop, "color")) {
        if (parseColor(val)) |c| return .{ .color = c };
    } else if (std.mem.eql(u8, prop, "background") or std.mem.eql(u8, prop, "background-color")) {
        if (std.mem.eql(u8, val, "none") or std.mem.eql(u8, val, "transparent")) return .bg_none;
        if (parseColor(val)) |c| return .{ .bg_color = c };
    } else if (std.mem.eql(u8, prop, "position")) {
        return .{ .pos_abs = std.mem.eql(u8, val, "absolute") or std.mem.eql(u8, val, "fixed") };
    }
    return null;
}

fn parseSimpleSelector(raw: []const u8) SimpleSelector {
    var s = SimpleSelector{};
    const t = std.mem.trim(u8, raw, " \t\r\n");
    if (t.len == 0) return s;

    var i: usize = 0;
    while (i < t.len) {
        if (t[i] == '.') {
            i += 1;
            const st = i;
            while (i < t.len and t[i] != '.' and t[i] != '#' and t[i] != ':' and t[i] != '[') : (i += 1) {}
            if (s.class1.len == 0) s.class1 = t[st..i] else s.class2 = t[st..i];
        } else if (t[i] == '#') {
            i += 1;
            const st = i;
            while (i < t.len and t[i] != '.' and t[i] != '#' and t[i] != ':' and t[i] != '[') : (i += 1) {}
            s.id = t[st..i];
        } else if (t[i] == '[') {
            const close = std.mem.indexOfScalarPos(u8, t, i + 1, ']') orelse t.len;
            const attr = t[i + 1 .. close];
            if (std.mem.eql(u8, attr, "open")) s.req_open = true;
            i = if (close < t.len) close + 1 else t.len;
        } else if (t[i] == ':') {
            i += 1;
            if (i < t.len and t[i] == ':') {
                // Pseudo-elements (::before, ::after) do not style the host element's box geometry.
                s.unsupported_pseudo = true;
                break;
            }
            const st = i;
            while (i < t.len and t[i] != '.' and t[i] != '#' and t[i] != ':' and t[i] != '[') : (i += 1) {}
            const pseudo = t[st..i];
            if (std.mem.eql(u8, pseudo, "first-child")) {
                s.first_child = true;
            } else if (std.mem.eql(u8, pseudo, "last-child")) {
                s.last_child = true;
            } else if (!std.mem.eql(u8, pseudo, "root")) {
                s.unsupported_pseudo = true;
            }
        } else {
            const st = i;
            while (i < t.len and t[i] != '.' and t[i] != '#' and t[i] != ':' and t[i] != '[') : (i += 1) {}
            s.tag = t[st..i];
            if (s.tag.len > 0 and !std.mem.eql(u8, s.tag, "*")) {
                s.tag_kind = html_mod.classifyTag(s.tag);
            }
        }
    }
    return s;
}

fn parseComplexSelector(raw: []const u8) ComplexSelector {
    var cs = ComplexSelector{};
    var tokens: [6][]const u8 = undefined;
    var is_child: [6]bool = @splat(false);
    var cnt: usize = 0;

    var i: usize = 0;
    var pending_child = false;
    while (i < raw.len) {
        while (i < raw.len and std.ascii.isWhitespace(raw[i])) : (i += 1) {}
        if (i >= raw.len) break;
        if (raw[i] == '>') {
            pending_child = true;
            i += 1;
            continue;
        }
        if (raw[i] == '+' or raw[i] == '~') {
            cs.parts[0].unsupported_pseudo = true;
            cs.part_count = 1;
            return cs;
        }
        const st = i;
        while (i < raw.len and !std.ascii.isWhitespace(raw[i]) and raw[i] != '>' and raw[i] != '+' and raw[i] != '~') : (i += 1) {}
        if (cnt < tokens.len) {
            tokens[cnt] = raw[st..i];
            is_child[cnt] = pending_child;
            cnt += 1;
        }
        pending_child = false;
    }
    if (cnt == 0) return cs;

    const start_idx = if (cnt > 3) cnt - 3 else 0;
    const take = cnt - start_idx;
    cs.part_count = @intCast(take);
    for (0..take) |k| {
        const ss = parseSimpleSelector(tokens[start_idx + k]);
        cs.parts[k] = ss;
        if (k > 0) cs.direct_child[k - 1] = is_child[start_idx + k];
        if (ss.id.len > 0) cs.spec_id += 1;
        if (ss.class1.len > 0) cs.spec_cls += 1;
        if (ss.class2.len > 0) cs.spec_cls += 1;
        if (ss.first_child or ss.last_child or ss.req_open) cs.spec_cls += 1;
        if (ss.tag.len > 0 and !std.mem.eql(u8, ss.tag, "*")) cs.spec_tag += 1;
    }
    return cs;
}

fn parseDeclsBlock(alloc: std.mem.Allocator, ss: *Stylesheet, block: []const u8, is_root: bool, is_html_tag: bool) !struct { start: u32, len: u32 } {
    const start: u32 = @intCast(ss.decls.items.len);
    var it = std.mem.splitScalar(u8, block, ';');
    while (it.next()) |entry| {
        const trimmed = std.mem.trim(u8, entry, " \t\r\n");
        if (trimmed.len == 0) continue;
        const colon = std.mem.indexOfScalar(u8, trimmed, ':') orelse continue;
        const prop = std.mem.trim(u8, trimmed[0..colon], " \t\r\n");
        var val = std.mem.trim(u8, trimmed[colon + 1 ..], " \t\r\n");
        if (std.mem.endsWith(u8, val, "!important")) {
            val = std.mem.trimEnd(u8, val[0 .. val.len - 10], " \t");
        }
        if (prop.len == 0 or val.len == 0) continue;
        if (is_root and std.mem.startsWith(u8, prop, "--")) {
            try ss.vars.append(alloc, .{ .name = prop, .val = val });
            continue;
        }
        if (parseSingleDecl(ss, prop, val)) |pd| {
            if (is_html_tag) {
                switch (pd) {
                    .font_size => |l| {
                        if (l.unit == .px and l.val >= 8.0 and l.val <= 64.0) ss.root_font_px = l.val;
                    },
                    else => {},
                }
            }
            try ss.decls.append(alloc, pd);
        }
    }
    return .{ .start = start, .len = @as(u32, @intCast(ss.decls.items.len)) - start };
}

pub fn parseCssInto(alloc: std.mem.Allocator, ss: *Stylesheet, css: []const u8, viewport_w: f32) !void {
    var i: usize = 0;
    const n = css.len;
    while (i < n) {
        while (i < n and std.ascii.isWhitespace(css[i])) : (i += 1) {}
        if (i >= n) break;
        if (i + 1 < n and css[i] == '/' and css[i + 1] == '*') {
            if (std.mem.indexOfPos(u8, css, i + 2, "*/")) |end_c| {
                i = end_c + 2;
                continue;
            } else break;
        }
        if (css[i] == '@') {
            const brace = std.mem.indexOfScalarPos(u8, css, i, '{') orelse break;
            const prelude = std.mem.trim(u8, css[i..brace], " \t\r\n");
            var depth: u32 = 1;
            var j = brace + 1;
            while (j < n and depth > 0) : (j += 1) {
                if (css[j] == '{') depth += 1 else if (css[j] == '}') depth -= 1;
            }
            const inner = css[brace + 1 .. if (j > 0) j - 1 else brace + 1];
            i = j;
            if (std.mem.startsWith(u8, prelude, "@media")) {
                var matched = false;
                if (std.mem.indexOf(u8, prelude, "max-width:")) |mw| {
                    const rest = std.mem.trimStart(u8, prelude[mw + 10 ..], " \t");
                    var k: usize = 0;
                    while (k < rest.len and (std.ascii.isDigit(rest[k]) or rest[k] == '.')) : (k += 1) {}
                    const limit = std.fmt.parseFloat(f32, rest[0..k]) catch 0.0;
                    if (viewport_w <= limit) matched = true;
                } else if (std.mem.indexOf(u8, prelude, "min-width:")) |mnw| {
                    const rest = std.mem.trimStart(u8, prelude[mnw + 10 ..], " \t");
                    var k: usize = 0;
                    while (k < rest.len and (std.ascii.isDigit(rest[k]) or rest[k] == '.')) : (k += 1) {}
                    const limit = std.fmt.parseFloat(f32, rest[0..k]) catch 1e9;
                    if (viewport_w >= limit) matched = true;
                }
                if (matched) try parseCssInto(alloc, ss, inner, viewport_w);
            }
            continue;
        }

        const brace = std.mem.indexOfScalarPos(u8, css, i, '{') orelse break;
        const sel_list = std.mem.trim(u8, css[i..brace], " \t\r\n");
        const close = std.mem.indexOfScalarPos(u8, css, brace + 1, '}') orelse n;
        const body = css[brace + 1 .. close];
        i = if (close < n) close + 1 else n;

        const is_root = std.mem.eql(u8, sel_list, ":root");
        const is_html_tag = std.mem.eql(u8, sel_list, "html");
        const dspan = try parseDeclsBlock(alloc, ss, body, is_root, is_html_tag);
        if (is_root or dspan.len == 0) continue;

        var sit = std.mem.splitScalar(u8, sel_list, ',');
        while (sit.next()) |single| {
            const trimmed_sel = std.mem.trim(u8, single, " \t\r\n");
            if (trimmed_sel.len == 0) continue;
            const cs = parseComplexSelector(trimmed_sel);
            var skip = cs.part_count == 0;
            for (0..cs.part_count) |pidx| {
                if (cs.parts[pidx].unsupported_pseudo) skip = true;
            }
            if (skip) continue;
            const ridx: u32 = @intCast(ss.rules.items.len);
            try ss.rules.append(alloc, .{
                .sel = cs,
                .decls_start = dspan.start,
                .decls_len = dspan.len,
                .order = ridx,
            });
            try ss.indexRule(alloc, ridx, cs.target());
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

fn matchSimple(dom: *const DomTree, nid: u32, s: SimpleSelector) bool {
    if (s.unsupported_pseudo) return false;
    const nd = &dom.nodes.items[nid];
    if (s.tag_kind) |tk| {
        if (nd.tag != tk) return false;
    } else if (s.tag.len > 0 and !std.mem.eql(u8, s.tag, "*")) {
        if (!std.ascii.eqlIgnoreCase(nd.tag_name, s.tag)) return false;
    }
    if (s.id.len > 0 and !std.mem.eql(u8, nd.id, s.id)) return false;
    if (s.class1.len > 0 and !hasClass(nd.class_attr, s.class1)) return false;
    if (s.class2.len > 0 and !hasClass(nd.class_attr, s.class2)) return false;
    if (s.first_child and nd.elem_child_index != 0) return false;
    if (s.last_child) {
        var sib = nd.next_sibling;
        while (sib != NO_NODE) : (sib = dom.nodes.items[sib].next_sibling) {
            if (dom.nodes.items[sib].tag != .text) return false;
        }
    }
    if (s.req_open and !nd.is_open) return false;
    return true;
}

fn matchComplex(dom: *const DomTree, nid: u32, cs: ComplexSelector) bool {
    if (cs.part_count == 0) return false;
    if (!matchSimple(dom, nid, cs.parts[cs.part_count - 1])) return false;
    if (cs.part_count == 1) return true;

    var cur_node = nid;
    var pidx: usize = cs.part_count - 1;
    while (pidx > 0) {
        pidx -= 1;
        const need_direct = cs.direct_child[pidx];
        const parent = dom.nodes.items[cur_node].parent;
        if (parent == NO_NODE) return false;
        if (need_direct) {
            if (!matchSimple(dom, parent, cs.parts[pidx])) return false;
            cur_node = parent;
        } else {
            var anc = parent;
            var found = false;
            while (anc != NO_NODE) : (anc = dom.nodes.items[anc].parent) {
                if (matchSimple(dom, anc, cs.parts[pidx])) {
                    cur_node = anc;
                    found = true;
                    break;
                }
            }
            if (!found) return false;
        }
    }
    return true;
}

fn applySideLength(l: CssLength, font_px: f32, root_px: f32, out_px: *f32, out_pct: ?*f32) void {
    switch (l.unit) {
        .pct => {
            if (out_pct) |p| p.* = l.val;
            out_px.* = 0.0;
        },
        .px => {
            out_px.* = l.val;
            if (out_pct) |p| p.* = 0.0;
        },
        .em => {
            out_px.* = l.val * font_px;
            if (out_pct) |p| p.* = 0.0;
        },
        .rem => {
            out_px.* = l.val * root_px;
            if (out_pct) |p| p.* = 0.0;
        },
        .auto, .none => {
            out_px.* = 0.0;
            if (out_pct) |p| p.* = 0.0;
        },
    }
}

pub fn applyParsedDecl(st: *ComputedStyle, pd: ParsedDecl, root_px: f32, parent_font_px: f32) void {
    switch (pd) {
        .display => |d| st.display = d,
        .flex_dir_col => |is_col| if (is_col) {
            st.display = .flex_col;
        },
        .flex_wrap => |w| if (w and st.display == .flex_row) {
            st.display = .flex_row_wrap;
        },
        .flex_grow => |g| st.flex_grow = g,
        .flex_short => |fs| {
            st.flex_grow = fs.grow;
            if (fs.has_basis) {
                if (fs.basis.resolve(st.font_size_px, root_px, 0.0)) |bpx| st.min_width_px = @max(0.0, bpx);
            }
        },
        .grid_cols => |gc| st.grid_cols = gc,
        .gap => |l| if (l.resolve(st.font_size_px, root_px, 0.0)) |px| {
            st.gap_px = @max(0.0, px);
        },
        .font_size => |l| {
            const resolved = switch (l.unit) {
                .pct => parent_font_px * (l.val / 100.0),
                else => l.resolve(parent_font_px, root_px, 0.0) orelse parent_font_px,
            };
            st.font_size_px = std.math.clamp(resolved, 8.0, 256.0);
        },
        .font_size_inherit => st.font_size_px = parent_font_px,
        .font_weight_bold => |b| st.font_bold = b,
        .font_italic => |it| st.font_italic = it,
        .font_family => |fam| st.font_family = fam,
        .font_short => |fs| {
            st.font_italic = fs.italic;
            st.font_bold = fs.bold;
            if (fs.size.resolve(st.font_size_px, root_px, 0.0)) |px| st.font_size_px = std.math.clamp(px, 8.0, 256.0);
            if (fs.has_lh) st.line_height = fs.lh;
            if (fs.has_family) st.font_family = fs.family;
        },
        .line_height => |lh| st.line_height = lh,
        .letter_spacing => |l| if (l.resolve(st.font_size_px, root_px, 0.0)) |px| {
            st.letter_spacing_px = std.math.clamp(px, -4.0, 32.0);
        },
        .width => |l| switch (l.unit) {
            .pct => {
                st.width_pct = std.math.clamp(l.val, 0.0, 100.0);
                st.width_px = -1.0;
            },
            .auto, .none => {
                st.width_px = -1.0;
                st.width_pct = -1.0;
            },
            else => if (l.resolve(st.font_size_px, root_px, 0.0)) |px| {
                st.width_px = @max(0.0, px);
                st.width_pct = -1.0;
            },
        },
        .max_width => |l| switch (l.unit) {
            .pct => {
                st.max_width_pct = std.math.clamp(l.val, 0.0, 100.0);
                st.max_width_px = -1.0;
            },
            .none, .auto => {
                st.max_width_px = -1.0;
                st.max_width_pct = -1.0;
            },
            else => if (l.resolve(st.font_size_px, root_px, 0.0)) |px| {
                st.max_width_px = @max(0.0, px);
                st.max_width_pct = -1.0;
            },
        },
        .min_width => |l| if (l.resolve(st.font_size_px, root_px, 0.0)) |px| {
            st.min_width_px = @max(0.0, px);
        },
        .height => |l| if (l.unit == .auto or l.unit == .none) {
            st.height_px = -1.0;
        } else if (l.resolve(st.font_size_px, root_px, 0.0)) |px| {
            st.height_px = @max(0.0, px);
        },
        .min_height => |l| if (l.resolve(st.font_size_px, root_px, 0.0)) |px| {
            st.min_height_px = @max(0.0, px);
        },
        .margin => |fs| {
            applySideLength(fs.top, st.font_size_px, root_px, &st.margin_top, null);
            applySideLength(fs.right, st.font_size_px, root_px, &st.margin_right, &st.margin_right_pct);
            applySideLength(fs.bottom, st.font_size_px, root_px, &st.margin_bottom, null);
            applySideLength(fs.left, st.font_size_px, root_px, &st.margin_left, &st.margin_left_pct);
            st.margin_auto_x = (fs.left.unit == .auto and fs.right.unit == .auto);
        },
        .margin_top => |l| applySideLength(l, st.font_size_px, root_px, &st.margin_top, null),
        .margin_right => |l| applySideLength(l, st.font_size_px, root_px, &st.margin_right, &st.margin_right_pct),
        .margin_bottom => |l| applySideLength(l, st.font_size_px, root_px, &st.margin_bottom, null),
        .margin_left => |l| applySideLength(l, st.font_size_px, root_px, &st.margin_left, &st.margin_left_pct),
        .padding => |fs| {
            applySideLength(fs.top, st.font_size_px, root_px, &st.pad_top, null);
            applySideLength(fs.right, st.font_size_px, root_px, &st.pad_right, &st.pad_right_pct);
            applySideLength(fs.bottom, st.font_size_px, root_px, &st.pad_bottom, null);
            applySideLength(fs.left, st.font_size_px, root_px, &st.pad_left, &st.pad_left_pct);
        },
        .padding_top => |l| applySideLength(l, st.font_size_px, root_px, &st.pad_top, null),
        .padding_right => |l| applySideLength(l, st.font_size_px, root_px, &st.pad_right, &st.pad_right_pct),
        .padding_bottom => |l| applySideLength(l, st.font_size_px, root_px, &st.pad_bottom, null),
        .padding_left => |l| applySideLength(l, st.font_size_px, root_px, &st.pad_left, &st.pad_left_pct),
        .border_all => |b| {
            st.border_top = b.width_px;
            st.border_right = b.width_px;
            st.border_bottom = b.width_px;
            st.border_left = b.width_px;
            if (b.has_color) {
                st.border_top_color = b.color;
                st.border_right_color = b.color;
                st.border_bottom_color = b.color;
                st.border_left_color = b.color;
            }
        },
        .border_top => |b| {
            st.border_top = b.width_px;
            if (b.has_color) st.border_top_color = b.color;
        },
        .border_right => |b| {
            st.border_right = b.width_px;
            if (b.has_color) st.border_right_color = b.color;
        },
        .border_bottom => |b| {
            st.border_bottom = b.width_px;
            if (b.has_color) st.border_bottom_color = b.color;
        },
        .border_left => |b| {
            st.border_left = b.width_px;
            if (b.has_color) st.border_left_color = b.color;
        },
        .border_box => |bb| st.border_box = bb,
        .border_collapse => |bc| st.border_collapse = bc,
        .float_kind => |fk| st.float_kind = fk,
        .white_space => |ws| st.white_space = ws,
        .text_align => |ta| st.text_align = ta,
        .color => |c| st.color = c,
        .bg_color => |c| st.bg_color = c,
        .bg_none => st.bg_color = .{ .r = 0, .g = 0, .b = 0, .a = 0 },
        .pos_abs => |pa| st.pos_abs = pa,
    }
}

pub fn defaultStyleForTag(tag: TagKind, parent: ComputedStyle) ComputedStyle {
    var st = ComputedStyle{
        .font_family = parent.font_family,
        .font_size_px = parent.font_size_px,
        .font_bold = parent.font_bold,
        .font_italic = parent.font_italic,
        .line_height = parent.line_height,
        .letter_spacing_px = parent.letter_spacing_px,
        .white_space = parent.white_space,
        .text_align = parent.text_align,
        .color = parent.color,
        .border_box = parent.border_box,
        .border_collapse = parent.border_collapse,
    };
    switch (tag) {
        .head, .meta, .link, .style, .script, .title => st.display = .none,
        .body => {
            st.margin_top = 8.0;
            st.margin_right = 8.0;
            st.margin_bottom = 8.0;
            st.margin_left = 8.0;
        },
        .a, .span, .text, .br, .wbr, .small, .sup, .sub, .abbr, .mark, .cite, .time, .del, .ins => st.display = .inline_el,
        .kbd, .samp => {
            st.display = .inline_el;
            st.font_family = .mono;
        },
        .b, .strong => {
            st.display = .inline_el;
            st.font_bold = true;
        },
        .em, .i_el => {
            st.display = .inline_el;
            st.font_italic = true;
        },
        .code => {
            st.display = .inline_el;
            st.font_family = .mono;
        },
        .table => st.display = .table,
        .tr => st.display = .table_row,
        .th => {
            st.display = .table_cell;
            st.font_bold = true;
            st.pad_top = 1.0;
            st.pad_bottom = 1.0;
            st.pad_left = 1.0;
            st.pad_right = 1.0;
        },
        .td => {
            st.display = .table_cell;
            st.pad_top = 1.0;
            st.pad_bottom = 1.0;
            st.pad_left = 1.0;
            st.pad_right = 1.0;
        },
        .h1 => {
            st.font_size_px = parent.font_size_px * 2.0;
            st.font_bold = true;
            st.margin_top = st.font_size_px * 0.67;
            st.margin_bottom = st.font_size_px * 0.67;
        },
        .h2 => {
            st.font_size_px = parent.font_size_px * 1.5;
            st.font_bold = true;
            st.margin_top = st.font_size_px * 0.83;
            st.margin_bottom = st.font_size_px * 0.83;
        },
        .h3 => {
            st.font_size_px = parent.font_size_px * 1.17;
            st.font_bold = true;
            st.margin_top = st.font_size_px;
            st.margin_bottom = st.font_size_px;
        },
        .h4 => {
            st.font_bold = true;
            st.margin_top = st.font_size_px * 1.33;
            st.margin_bottom = st.font_size_px * 1.33;
        },
        .p => {
            st.margin_top = st.font_size_px;
            st.margin_bottom = st.font_size_px;
        },
        .blockquote => {
            st.margin_top = st.font_size_px;
            st.margin_bottom = st.font_size_px;
            st.margin_left = 40.0;
            st.margin_right = 40.0;
        },
        .ul, .ol => {
            st.margin_top = st.font_size_px;
            st.margin_bottom = st.font_size_px;
            st.pad_left = 40.0;
        },
        .dl => {
            st.margin_top = st.font_size_px;
            st.margin_bottom = st.font_size_px;
        },
        .dd => {
            st.margin_left = 40.0;
        },
        .figure => {
            st.margin_top = st.font_size_px;
            st.margin_bottom = st.font_size_px;
            st.margin_left = 40.0;
            st.margin_right = 40.0;
        },
        .hr => {
            st.margin_top = st.font_size_px * 0.5;
            st.margin_bottom = st.font_size_px * 0.5;
            st.border_top = 1.0;
            st.border_bottom = 1.0;
        },
        .pre => {
            st.font_family = .mono;
            st.white_space = .pre;
            st.margin_top = st.font_size_px;
            st.margin_bottom = st.font_size_px;
        },
        .input, .button => st.display = .inline_block,
        else => st.display = .block,
    }
    return st;
}

const MatchedRule = struct {
    rule_idx: u32,
    spec_key: u64,
};

pub const CascadeResult = struct {
    styles: []ComputedStyle,
    match_ns: u64,
    apply_ns: u64,
    selector_checks: u64,
    element_nodes: u64,
};

fn monoNs() u64 {
    var ts: std.os.linux.timespec = undefined;
    _ = std.os.linux.clock_gettime(.MONOTONIC, &ts);
    return @as(u64, @intCast(ts.sec)) * 1_000_000_000 + @as(u64, @intCast(ts.nsec));
}

fn checkBucket(
    alloc: std.mem.Allocator,
    dom: *const DomTree,
    ss: *const Stylesheet,
    nid: u32,
    bucket: []const u32,
    matches: *std.ArrayListUnmanaged(MatchedRule),
    selector_checks: *u64,
) !void {
    for (bucket) |ridx| {
        selector_checks.* += 1;
        const rule = ss.rules.items[ridx];
        if (matchComplex(dom, nid, rule.sel)) {
            const key: u64 = (@as(u64, rule.sel.spec_id) << 40) |
                (@as(u64, rule.sel.spec_cls) << 28) |
                (@as(u64, rule.sel.spec_tag) << 16) |
                @as(u64, rule.order);
            try matches.append(alloc, .{ .rule_idx = ridx, .spec_key = key });
        }
    }
}

pub fn computeStyles(alloc: std.mem.Allocator, dom: *const DomTree, ss: *const Stylesheet, profile_css: bool) !CascadeResult {
    const styles = try alloc.alloc(ComputedStyle, dom.nodes.items.len);
    var matches: std.ArrayListUnmanaged(MatchedRule) = .empty;
    try matches.ensureTotalCapacity(alloc, 32);

    const root_px = ss.root_font_px;
    var match_ns: u64 = 0;
    var apply_ns: u64 = 0;
    var selector_checks: u64 = 0;
    var element_nodes: u64 = 0;

    for (dom.nodes.items, 0..) |*nd, idx| {
        const nid: u32 = @intCast(idx);
        const pstyle = if (nd.parent != NO_NODE) styles[nd.parent] else ComputedStyle{ .font_size_px = root_px };
        var st = defaultStyleForTag(nd.tag, pstyle);

        // Collapsed <details> hides every child except <summary> per HTML Living Standard.
        if (nd.parent != NO_NODE) {
            const pnd = &dom.nodes.items[nd.parent];
            if (pnd.tag == .details and !pnd.is_open and nd.tag != .summary) {
                st.display = .none;
            }
            // HTML UA stylesheet sets vertical margins to 0 on nested lists (`ul ul`, `li > ul`, etc.).
            if ((nd.tag == .ul or nd.tag == .ol) and (pnd.tag == .li or pnd.tag == .ul or pnd.tag == .ol)) {
                st.margin_top = 0.0;
                st.margin_bottom = 0.0;
            }
        }

        if (nd.tag != .text and nd.tag != .document) {
            element_nodes += 1;
            const tm0 = if (profile_css) monoNs() else 0;
            matches.items.len = 0;

            try checkBucket(alloc, dom, ss, nid, ss.universal.items, &matches, &selector_checks);
            try checkBucket(alloc, dom, ss, nid, ss.by_tag[@backingInt(nd.tag)].items, &matches, &selector_checks);
            if (nd.id.len > 0) {
                if (ss.by_id.get(nd.id)) |b| {
                    try checkBucket(alloc, dom, ss, nid, b.items, &matches, &selector_checks);
                }
            }
            if (nd.class_attr.len > 0) {
                var cit = std.mem.tokenizeAny(u8, nd.class_attr, " \t\r\n");
                while (cit.next()) |cls| {
                    if (ss.by_class.get(cls)) |b| {
                        try checkBucket(alloc, dom, ss, nid, b.items, &matches, &selector_checks);
                    }
                }
            }

            const tm1 = if (profile_css) monoNs() else 0;
            if (profile_css) match_ns += tm1 - tm0;

            var a: usize = 1;
            while (a < matches.items.len) : (a += 1) {
                const cur = matches.items[a];
                var b = a;
                while (b > 0 and matches.items[b - 1].spec_key > cur.spec_key) : (b -= 1) {
                    matches.items[b] = matches.items[b - 1];
                }
                matches.items[b] = cur;
            }

            // Deduplicate rules when an element carries two classes listed in one compound selector.
            var last_rule: u32 = NO_NODE;
            for (matches.items) |m| {
                if (m.rule_idx == last_rule) continue;
                last_rule = m.rule_idx;
                const r = ss.rules.items[m.rule_idx];
                const slice = ss.decls.items[r.decls_start .. r.decls_start + r.decls_len];
                for (slice) |pd| applyParsedDecl(&st, pd, root_px, pstyle.font_size_px);
            }

            if (nd.inline_style.len > 0) {
                var it = std.mem.splitScalar(u8, nd.inline_style, ';');
                while (it.next()) |entry| {
                    const tr = std.mem.trim(u8, entry, " \t\r\n");
                    const col = std.mem.indexOfScalar(u8, tr, ':') orelse continue;
                    if (parseSingleDecl(ss, std.mem.trim(u8, tr[0..col], " \t"), std.mem.trim(u8, tr[col + 1 ..], " \t"))) |pd| {
                        applyParsedDecl(&st, pd, root_px, pstyle.font_size_px);
                    }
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
