const std = @import("std");
const linux = std.os.linux;

pub const FontSlot = enum(u8) {
    serif_regular = 0,
    serif_italic = 1,
    serif_bold = 2,
    display = 3,
    sans_regular = 4,
    sans_bold = 5,
    mono_regular = 6,
    mono_bold = 7,
    mono_italic = 8,
};

pub const FONT_SLOT_COUNT: usize = @typeInfo(FontSlot).@"enum".field_names.len;

pub const TextRendering = enum(u8) {
    stock = 0,
    coretext = 1,
    retina = 2,
    oled = 3,
};

pub const QuadCurve = struct {
    x0: f32,
    y0: f32,
    cx: f32,
    cy: f32,
    x1: f32,
    y1: f32,
};

pub const AlphaGlyph = struct {
    width: u32,
    height: u32,
    bearing_x: i32,
    bearing_y: i32,
    advance_x: f32,
    pixels: []u8,
};

const TableSlice = struct {
    off: usize = 0,
    len: usize = 0,

    fn valid(self: TableSlice) bool {
        return self.len > 0;
    }
};

fn readU16(data: []const u8, off: usize) ?u16 {
    if (off + 2 > data.len) return null;
    return std.mem.readInt(u16, data[off..][0..2], .big);
}

fn readI16(data: []const u8, off: usize) ?i16 {
    if (off + 2 > data.len) return null;
    return std.mem.readInt(i16, data[off..][0..2], .big);
}

fn readU32(data: []const u8, off: usize) ?u32 {
    if (off + 4 > data.len) return null;
    return std.mem.readInt(u32, data[off..][0..4], .big);
}

fn tagU32(s: *const [4]u8) u32 {
    return std.mem.readInt(u32, s, .big);
}

const MAX_FONT_BYTES: usize = 64 * 1024 * 1024;
const MAX_GLYPH_DIM: i32 = 512;

pub const FontFace = struct {
    data: []const u8 = &.{},
    owns_data: bool = false,
    units_per_em: u16 = 1000,
    index_to_loc_format: i16 = 0,
    num_glyphs: u16 = 0,
    num_hmetrics: u16 = 0,
    ascender: i16 = 800,
    descender: i16 = -200,
    line_gap: i16 = 0,
    is_scalable: bool = false,

    t_cmap: TableSlice = .{},
    t_hmtx: TableSlice = .{},
    t_loca: TableSlice = .{},
    t_glyf: TableSlice = .{},
    t_kern: TableSlice = .{},
    t_gpos: TableSlice = .{},
    t_gsub: TableSlice = .{},

    cmap_fmt4_off: usize = 0,
    cmap_fmt12_off: usize = 0,

    // Precomputed ASCII glyph IDs and advances in em units avoid repeated cmap/hmtx lookups during IFC wrapping.
    ascii_gid: [128]u16 = @splat(0),
    ascii_adv_em: [128]f32 = @splat(0.5),

    pub fn initFromBytes(bytes: []const u8, owns: bool) ?FontFace {
        if (bytes.len < 12 or bytes.len > MAX_FONT_BYTES) return null;
        var sfnt_off: usize = 0;
        const magic = readU32(bytes, 0) orelse return null;
        if (magic == tagU32("ttcf")) {
            const num_fonts = readU32(bytes, 8) orelse return null;
            if (num_fonts == 0) return null;
            sfnt_off = readU32(bytes, 12) orelse return null;
        }
        if (sfnt_off + 12 > bytes.len) return null;
        const sfnt_ver = readU32(bytes, sfnt_off) orelse return null;
        if (sfnt_ver != 0x00010000 and sfnt_ver != tagU32("OTTO") and sfnt_ver != tagU32("true")) {
            return null;
        }
        const num_tables = readU16(bytes, sfnt_off + 4) orelse return null;
        var f = FontFace{ .data = bytes, .owns_data = owns };

        var t_head: TableSlice = .{};
        var t_maxp: TableSlice = .{};
        var t_hhea: TableSlice = .{};

        var ti: usize = 0;
        while (ti < num_tables) : (ti += 1) {
            const rec = sfnt_off + 12 + ti * 16;
            if (rec + 16 > bytes.len) break;
            const tag = readU32(bytes, rec) orelse break;
            const off: usize = readU32(bytes, rec + 8) orelse break;
            const len: usize = readU32(bytes, rec + 12) orelse break;
            if (off > bytes.len or len > bytes.len - off) continue;
            const sl = TableSlice{ .off = off, .len = len };
            if (tag == tagU32("head")) t_head = sl else if (tag == tagU32("maxp")) t_maxp = sl else if (tag == tagU32("hhea")) t_hhea = sl else if (tag == tagU32("hmtx")) f.t_hmtx = sl else if (tag == tagU32("cmap")) f.t_cmap = sl else if (tag == tagU32("loca")) f.t_loca = sl else if (tag == tagU32("glyf")) f.t_glyf = sl else if (tag == tagU32("kern")) f.t_kern = sl else if (tag == tagU32("GPOS")) f.t_gpos = sl else if (tag == tagU32("GSUB")) f.t_gsub = sl;
        }

        if (!t_head.valid() or !t_maxp.valid() or !t_hhea.valid() or !f.t_cmap.valid()) return null;
        f.units_per_em = readU16(bytes, t_head.off + 18) orelse return null;
        if (f.units_per_em == 0) return null;
        f.index_to_loc_format = readI16(bytes, t_head.off + 50) orelse return null;
        f.num_glyphs = readU16(bytes, t_maxp.off + 4) orelse return null;
        f.ascender = readI16(bytes, t_hhea.off + 4) orelse 800;
        f.descender = readI16(bytes, t_hhea.off + 6) orelse -200;
        f.line_gap = readI16(bytes, t_hhea.off + 8) orelse 0;
        f.num_hmetrics = readU16(bytes, t_hhea.off + 34) orelse 1;
        f.is_scalable = f.t_glyf.valid() and f.t_loca.valid();

        const num_sub = readU16(bytes, f.t_cmap.off + 2) orelse 0;
        for (0..num_sub) |si| {
            const srec = f.t_cmap.off + 4 + si * 8;
            if (srec + 8 > bytes.len) break;
            const pid = readU16(bytes, srec) orelse break;
            const eid = readU16(bytes, srec + 2) orelse break;
            const sub_off = f.t_cmap.off + (readU32(bytes, srec + 4) orelse break);
            if (sub_off + 2 > bytes.len) continue;
            const fmt = readU16(bytes, sub_off) orelse continue;
            const is_unicode = (pid == 0) or (pid == 3 and (eid == 1 or eid == 10));
            if (!is_unicode) continue;
            if (fmt == 12) f.cmap_fmt12_off = sub_off;
            if (fmt == 4 and f.cmap_fmt4_off == 0) f.cmap_fmt4_off = sub_off;
        }
        if (f.cmap_fmt12_off == 0 and f.cmap_fmt4_off == 0) return null;

        const inv_upem = 1.0 / @as(f32, @floatFromInt(f.units_per_em));
        for (0..128) |c| {
            const gid = f.glyphIndex(@intCast(c));
            f.ascii_gid[c] = gid;
            f.ascii_adv_em[c] = @as(f32, @floatFromInt(f.advanceWidthUnits(gid))) * inv_upem;
        }
        return f;
    }

    pub fn deinit(self: *FontFace, alloc: std.mem.Allocator) void {
        if (self.owns_data and self.data.len > 0) {
            alloc.free(self.data);
        }
        self.* = .{};
    }

    pub fn normalLineHeightPx(self: *const FontFace, font_size_px: f32) f32 {
        const upem: f32 = @floatFromInt(self.units_per_em);
        const asc: f32 = @floatFromInt(@max(@as(i32, 0), @as(i32, self.ascender)));
        const desc: f32 = @floatFromInt(@max(@as(i32, 0), -@as(i32, self.descender)));
        const gap: f32 = @floatFromInt(@max(@as(i32, 0), @as(i32, self.line_gap)));
        // Blink rounds ascent and descent independently before summing for `line-height: normal`.
        const asc_px = @round(asc * font_size_px / upem);
        const desc_px = @round(desc * font_size_px / upem);
        const gap_px = @round(gap * font_size_px / upem);
        return @max(font_size_px, asc_px + desc_px + gap_px);
    }

    pub fn ascenderPx(self: *const FontFace, font_size_px: f32) f32 {
        return @as(f32, @floatFromInt(self.ascender)) * font_size_px / @as(f32, @floatFromInt(self.units_per_em));
    }

    pub fn glyphIndex(self: *const FontFace, cp: u32) u16 {
        if (self.cmap_fmt12_off != 0) {
            if (self.lookupFmt12(cp)) |gid| return gid;
        }
        if (self.cmap_fmt4_off != 0 and cp <= 0xFFFF) {
            if (self.lookupFmt4(@intCast(cp))) |gid| return gid;
        }
        return 0;
    }

    fn lookupFmt12(self: *const FontFace, cp: u32) ?u16 {
        const base = self.cmap_fmt12_off;
        const n_groups = readU32(self.data, base + 12) orelse return null;
        var lo: usize = 0;
        var hi: usize = n_groups;
        while (lo < hi) {
            const mid = lo + (hi - lo) / 2;
            const rec = base + 16 + mid * 12;
            const start = readU32(self.data, rec) orelse return null;
            const end = readU32(self.data, rec + 4) orelse return null;
            if (cp < start) {
                hi = mid;
            } else if (cp > end) {
                lo = mid + 1;
            } else {
                const start_gid = readU32(self.data, rec + 8) orelse return null;
                return @truncate(start_gid + (cp - start));
            }
        }
        return null;
    }

    fn lookupFmt4(self: *const FontFace, cp: u16) ?u16 {
        const base = self.cmap_fmt4_off;
        const seg_x2 = readU16(self.data, base + 6) orelse return null;
        const seg_count: usize = seg_x2 / 2;
        if (seg_count == 0) return null;
        const end_codes = base + 14;
        const start_codes = end_codes + seg_x2 + 2;
        const id_deltas = start_codes + seg_x2;
        const id_ranges = id_deltas + seg_x2;

        var lo: usize = 0;
        var hi: usize = seg_count;
        while (lo < hi) {
            const mid = lo + (hi - lo) / 2;
            const end_c = readU16(self.data, end_codes + mid * 2) orelse return null;
            if (cp > end_c) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        if (lo >= seg_count) return null;
        const start_c = readU16(self.data, start_codes + lo * 2) orelse return null;
        if (cp < start_c) return null;
        const delta = readI16(self.data, id_deltas + lo * 2) orelse return null;
        const range_off_pos = id_ranges + lo * 2;
        const range_off = readU16(self.data, range_off_pos) orelse return null;
        if (range_off == 0) {
            return @bitCast(@as(i16, @bitCast(cp)) +% delta);
        }
        const glyph_off = range_off_pos + range_off + @as(usize, cp - start_c) * 2;
        const raw_gid = readU16(self.data, glyph_off) orelse return null;
        if (raw_gid == 0) return 0;
        return @bitCast(@as(i16, @bitCast(raw_gid)) +% delta);
    }

    pub fn advanceWidthUnits(self: *const FontFace, gid: u16) u16 {
        if (!self.t_hmtx.valid() or self.num_hmetrics == 0) return self.units_per_em / 2;
        if (gid < self.num_hmetrics) {
            return readU16(self.data, self.t_hmtx.off + @as(usize, gid) * 4) orelse (self.units_per_em / 2);
        }
        return readU16(self.data, self.t_hmtx.off + @as(usize, self.num_hmetrics - 1) * 4) orelse (self.units_per_em / 2);
    }

    pub fn codepointAdvanceEm(self: *const FontFace, cp: u32) f32 {
        if (cp < 128) return self.ascii_adv_em[cp];
        const gid = self.glyphIndex(cp);
        if (gid == 0) return 0.55;
        return @as(f32, @floatFromInt(self.advanceWidthUnits(gid))) / @as(f32, @floatFromInt(self.units_per_em));
    }

    fn coverageIndex(self: *const FontFace, cov_off: usize, gid: u16) ?usize {
        const fmt = readU16(self.data, cov_off) orelse return null;
        if (fmt == 1) {
            const cnt = readU16(self.data, cov_off + 2) orelse return null;
            var lo: usize = 0;
            var hi: usize = cnt;
            while (lo < hi) {
                const mid = lo + (hi - lo) / 2;
                const g = readU16(self.data, cov_off + 4 + mid * 2) orelse return null;
                if (gid < g) hi = mid else if (gid > g) lo = mid + 1 else return mid;
            }
            return null;
        } else if (fmt == 2) {
            const cnt = readU16(self.data, cov_off + 2) orelse return null;
            var lo: usize = 0;
            var hi: usize = cnt;
            while (lo < hi) {
                const mid = lo + (hi - lo) / 2;
                const rec = cov_off + 4 + mid * 6;
                const start = readU16(self.data, rec) orelse return null;
                const end = readU16(self.data, rec + 2) orelse return null;
                if (gid < start) hi = mid else if (gid > end) lo = mid + 1 else {
                    const start_cov = readU16(self.data, rec + 4) orelse return null;
                    return start_cov + (gid - start);
                }
            }
            return null;
        }
        return null;
    }

    fn classDefValue(self: *const FontFace, cd_off: usize, gid: u16) u16 {
        const fmt = readU16(self.data, cd_off) orelse return 0;
        if (fmt == 1) {
            const start = readU16(self.data, cd_off + 2) orelse return 0;
            const cnt = readU16(self.data, cd_off + 4) orelse return 0;
            if (gid < start or gid >= start + cnt) return 0;
            return readU16(self.data, cd_off + 6 + @as(usize, gid - start) * 2) orelse 0;
        } else if (fmt == 2) {
            const cnt = readU16(self.data, cd_off + 2) orelse return 0;
            var lo: usize = 0;
            var hi: usize = cnt;
            while (lo < hi) {
                const mid = lo + (hi - lo) / 2;
                const rec = cd_off + 4 + mid * 6;
                const start = readU16(self.data, rec) orelse return 0;
                const end = readU16(self.data, rec + 2) orelse return 0;
                if (gid < start) hi = mid else if (gid > end) lo = mid + 1 else {
                    return readU16(self.data, rec + 4) orelse 0;
                }
            }
            return 0;
        }
        return 0;
    }

    fn valueRecordSize(val_fmt: u16) usize {
        return @as(usize, @popCount(val_fmt)) * 2;
    }

    fn readXAdvanceFromValueRecord(self: *const FontFace, off: usize, val_fmt: u16) i16 {
        if ((val_fmt & 0x0004) == 0) return 0;
        var p = off;
        if ((val_fmt & 0x0001) != 0) p += 2;
        if ((val_fmt & 0x0002) != 0) p += 2;
        return readI16(self.data, p) orelse 0;
    }

    pub fn kernPairUnits(self: *const FontFace, left_gid: u16, right_gid: u16) i16 {
        if (left_gid == 0 or right_gid == 0) return 0;
        if (self.t_gpos.valid()) {
            const gpos_val = self.gposPairKern(left_gid, right_gid);
            if (gpos_val != 0) return gpos_val;
        }
        if (self.t_kern.valid()) {
            return self.legacyKern(left_gid, right_gid);
        }
        return 0;
    }

    fn legacyKern(self: *const FontFace, left_gid: u16, right_gid: u16) i16 {
        const base = self.t_kern.off;
        if (self.t_kern.len < 4) return 0;
        const n_tables = readU16(self.data, base + 2) orelse return 0;
        var off = base + 4;
        const target_key: u32 = (@as(u32, left_gid) << 16) | @as(u32, right_gid);
        for (0..@min(n_tables, 8)) |_| {
            if (off + 6 > self.data.len) break;
            const len = readU16(self.data, off + 2) orelse break;
            const cov = readU16(self.data, off + 4) orelse break;
            const fmt = cov >> 8;
            if (fmt == 0 and (cov & 1) != 0 and off + 14 <= self.data.len) {
                const n_pairs = readU16(self.data, off + 6) orelse 0;
                var lo: usize = 0;
                var hi: usize = n_pairs;
                while (lo < hi) {
                    const mid = lo + (hi - lo) / 2;
                    const rec = off + 14 + mid * 6;
                    const k = readU32(self.data, rec) orelse break;
                    if (target_key < k) hi = mid else if (target_key > k) lo = mid + 1 else {
                        return readI16(self.data, rec + 4) orelse 0;
                    }
                }
            }
            if (len == 0) break;
            off += len;
        }
        return 0;
    }

    fn gposPairKern(self: *const FontFace, left_gid: u16, right_gid: u16) i16 {
        const gpos = self.t_gpos.off;
        const ll_rel = readU16(self.data, gpos + 8) orelse return 0;
        const ll = gpos + ll_rel;
        const lookup_count = readU16(self.data, ll) orelse return 0;

        for (0..@min(lookup_count, 64)) |li| {
            const lrel = readU16(self.data, ll + 2 + li * 2) orelse break;
            const lookup = ll + lrel;
            const ltype = readU16(self.data, lookup) orelse continue;
            const sub_count = readU16(self.data, lookup + 4) orelse continue;
            for (0..@min(sub_count, 32)) |si| {
                const srel = readU16(self.data, lookup + 6 + si * 2) orelse break;
                var sub = lookup + srel;
                var eff_type = ltype;
                if (ltype == 9) {
                    eff_type = readU16(self.data, sub + 2) orelse continue;
                    const ext_off = readU32(self.data, sub + 4) orelse continue;
                    sub = sub + ext_off;
                }
                if (eff_type != 2) continue;
                const fmt = readU16(self.data, sub) orelse continue;
                const cov_rel = readU16(self.data, sub + 2) orelse continue;
                const ci = self.coverageIndex(sub + cov_rel, left_gid) orelse continue;
                const vf1 = readU16(self.data, sub + 4) orelse continue;
                const vf2 = readU16(self.data, sub + 6) orelse continue;
                const sz1 = valueRecordSize(vf1);
                const sz2 = valueRecordSize(vf2);

                if (fmt == 1) {
                    const pset_cnt = readU16(self.data, sub + 8) orelse continue;
                    if (ci >= pset_cnt) continue;
                    const ps_rel = readU16(self.data, sub + 10 + ci * 2) orelse continue;
                    const ps = sub + ps_rel;
                    const pval_cnt = readU16(self.data, ps) orelse continue;
                    const rec_sz = 2 + sz1 + sz2;
                    var lo: usize = 0;
                    var hi: usize = pval_cnt;
                    while (lo < hi) {
                        const mid = lo + (hi - lo) / 2;
                        const rec = ps + 2 + mid * rec_sz;
                        const sg = readU16(self.data, rec) orelse break;
                        if (right_gid < sg) hi = mid else if (right_gid > sg) lo = mid + 1 else {
                            return self.readXAdvanceFromValueRecord(rec + 2, vf1);
                        }
                    }
                } else if (fmt == 2) {
                    const cd1_rel = readU16(self.data, sub + 8) orelse continue;
                    const cd2_rel = readU16(self.data, sub + 10) orelse continue;
                    const c1_cnt = readU16(self.data, sub + 12) orelse continue;
                    const c2_cnt = readU16(self.data, sub + 14) orelse continue;
                    const c1 = self.classDefValue(sub + cd1_rel, left_gid);
                    const c2 = self.classDefValue(sub + cd2_rel, right_gid);
                    if (c1 < c1_cnt and c2 < c2_cnt) {
                        const rec_sz = sz1 + sz2;
                        const off = sub + 16 + (@as(usize, c1) * @as(usize, c2_cnt) + @as(usize, c2)) * rec_sz;
                        return self.readXAdvanceFromValueRecord(off, vf1);
                    }
                }
            }
        }
        return 0;
    }

    pub fn measureWidthPx(self: *const FontFace, text: []const u8, font_size_px: f32, letter_spacing_px: f32) f32 {
        if (text.len == 0) return 0.0;
        const scale = font_size_px / @as(f32, @floatFromInt(self.units_per_em));
        var total_px: f32 = 0.0;
        var prev_gid: u16 = 0;
        var i: usize = 0;
        while (i < text.len) {
            const b = text[i];
            var cp: u32 = 0;
            var gid: u16 = 0;
            if (b < 128) {
                cp = b;
                gid = self.ascii_gid[b];
                total_px += self.ascii_adv_em[b] * font_size_px;
                i += 1;
            } else {
                const n = std.unicode.utf8ByteSequenceLength(b) catch 1;
                if (i + n <= text.len) {
                    cp = std.unicode.utf8Decode(text[i .. i + n]) catch 0xFFFD;
                    i += n;
                } else {
                    cp = 0xFFFD;
                    i = text.len;
                }
                gid = self.glyphIndex(cp);
                total_px += self.codepointAdvanceEm(cp) * font_size_px;
            }
            if (prev_gid != 0 and gid != 0) {
                const k = self.kernPairUnits(prev_gid, gid);
                if (k != 0) total_px += @as(f32, @floatFromInt(k)) * scale;
            }
            if (letter_spacing_px != 0.0 and i < text.len) {
                total_px += letter_spacing_px;
            }
            prev_gid = gid;
        }
        return total_px;
    }

    fn glyfOffset(self: *const FontFace, gid: u16) ?struct { off: usize, len: usize } {
        if (!self.is_scalable or gid >= self.num_glyphs) return null;
        var o0: usize = 0;
        var o1: usize = 0;
        if (self.index_to_loc_format == 0) {
            o0 = @as(usize, readU16(self.data, self.t_loca.off + @as(usize, gid) * 2) orelse return null) * 2;
            o1 = @as(usize, readU16(self.data, self.t_loca.off + @as(usize, gid + 1) * 2) orelse return null) * 2;
        } else {
            o0 = readU32(self.data, self.t_loca.off + @as(usize, gid) * 4) orelse return null;
            o1 = readU32(self.data, self.t_loca.off + @as(usize, gid + 1) * 4) orelse return null;
        }
        if (o1 <= o0 or o1 > self.t_glyf.len) return null;
        return .{ .off = self.t_glyf.off + o0, .len = o1 - o0 };
    }

    pub fn extractCurves(
        self: *const FontFace,
        alloc: std.mem.Allocator,
        gid: u16,
        curves: *std.ArrayListUnmanaged(QuadCurve),
        depth: u8,
        m_a: f32,
        m_b: f32,
        m_c: f32,
        m_d: f32,
        tx: f32,
        ty: f32,
    ) void {
        if (depth > 8) return;
        const loc = self.glyfOffset(gid) orelse return;
        if (loc.len < 10) return;
        const g = self.data[loc.off .. loc.off + loc.len];
        const num_contours = readI16(g, 0) orelse return;

        if (num_contours > 0) {
            const nc: usize = @intCast(num_contours);
            if (10 + nc * 2 + 2 > g.len) return;
            const last_pt = readU16(g, 10 + (nc - 1) * 2) orelse return;
            const npts: usize = @as(usize, last_pt) + 1;
            if (npts > 4096) return;
            const instr_len = readU16(g, 10 + nc * 2) orelse return;
            var pos: usize = 10 + nc * 2 + 2 + instr_len;
            if (pos > g.len) return;

            var flags: [4096]u8 = undefined;
            var fi: usize = 0;
            while (fi < npts and pos < g.len) {
                const fl = g[pos];
                pos += 1;
                flags[fi] = fl;
                fi += 1;
                if ((fl & 0x08) != 0 and pos < g.len) {
                    const rep = g[pos];
                    pos += 1;
                    for (0..rep) |_| {
                        if (fi >= npts) break;
                        flags[fi] = fl;
                        fi += 1;
                    }
                }
            }
            if (fi < npts) return;

            var xs: [4096]f32 = undefined;
            var ys: [4096]f32 = undefined;
            var cx_i: i32 = 0;
            for (0..npts) |i| {
                const fl = flags[i];
                if ((fl & 0x02) != 0) {
                    if (pos >= g.len) return;
                    const dx: i32 = g[pos];
                    pos += 1;
                    cx_i += if ((fl & 0x10) != 0) dx else -dx;
                } else if ((fl & 0x10) == 0) {
                    const dx = readI16(g, pos) orelse return;
                    pos += 2;
                    cx_i += dx;
                }
                xs[i] = @floatFromInt(cx_i);
            }
            var cy_i: i32 = 0;
            for (0..npts) |i| {
                const fl = flags[i];
                if ((fl & 0x04) != 0) {
                    if (pos >= g.len) return;
                    const dy: i32 = g[pos];
                    pos += 1;
                    cy_i += if ((fl & 0x20) != 0) dy else -dy;
                } else if ((fl & 0x20) == 0) {
                    const dy = readI16(g, pos) orelse return;
                    pos += 2;
                    cy_i += dy;
                }
                ys[i] = @floatFromInt(cy_i);
            }

            for (0..npts) |i| {
                const ox = xs[i];
                const oy = ys[i];
                xs[i] = m_a * ox + m_c * oy + tx;
                ys[i] = m_b * ox + m_d * oy + ty;
            }

            var start: usize = 0;
            for (0..nc) |ci| {
                const end_pt: usize = readU16(g, 10 + ci * 2) orelse break;
                if (end_pt < start or end_pt >= npts) break;
                const cnt = end_pt - start + 1;
                if (cnt >= 2) {
                    const first_on = (flags[start] & 1) != 0;
                    const last_on = (flags[end_pt] & 1) != 0;
                    var sx: f32 = undefined;
                    var sy: f32 = undefined;
                    var idx_start: usize = 0;
                    if (first_on) {
                        sx = xs[start];
                        sy = ys[start];
                        idx_start = 1;
                    } else if (last_on) {
                        sx = xs[end_pt];
                        sy = ys[end_pt];
                        idx_start = 0;
                    } else {
                        sx = 0.5 * (xs[start] + xs[end_pt]);
                        sy = 0.5 * (ys[start] + ys[end_pt]);
                        idx_start = 0;
                    }
                    var px = sx;
                    var py = sy;
                    var have_ctrl = false;
                    var ctrl_x: f32 = 0;
                    var ctrl_y: f32 = 0;

                    var k: usize = 0;
                    while (k < cnt) : (k += 1) {
                        const pi = start + ((idx_start + k) % cnt);
                        const on = (flags[pi] & 1) != 0;
                        const nx = xs[pi];
                        const ny = ys[pi];
                        if (on) {
                            if (have_ctrl) {
                                curves.append(alloc, .{ .x0 = px, .y0 = py, .cx = ctrl_x, .cy = ctrl_y, .x1 = nx, .y1 = ny }) catch return;
                                have_ctrl = false;
                            } else {
                                curves.append(alloc, .{ .x0 = px, .y0 = py, .cx = 0.5 * (px + nx), .cy = 0.5 * (py + ny), .x1 = nx, .y1 = ny }) catch return;
                            }
                            px = nx;
                            py = ny;
                        } else {
                            if (have_ctrl) {
                                const mx = 0.5 * (ctrl_x + nx);
                                const my = 0.5 * (ctrl_y + ny);
                                curves.append(alloc, .{ .x0 = px, .y0 = py, .cx = ctrl_x, .cy = ctrl_y, .x1 = mx, .y1 = my }) catch return;
                                px = mx;
                                py = my;
                            }
                            ctrl_x = nx;
                            ctrl_y = ny;
                            have_ctrl = true;
                        }
                    }
                    if (have_ctrl) {
                        curves.append(alloc, .{ .x0 = px, .y0 = py, .cx = ctrl_x, .cy = ctrl_y, .x1 = sx, .y1 = sy }) catch return;
                    } else if (px != sx or py != sy) {
                        curves.append(alloc, .{ .x0 = px, .y0 = py, .cx = 0.5 * (px + sx), .cy = 0.5 * (py + sy), .x1 = sx, .y1 = sy }) catch return;
                    }
                }
                start = end_pt + 1;
            }
        } else if (num_contours < 0) {
            var pos: usize = 10;
            while (pos + 4 <= g.len) {
                const fl = readU16(g, pos) orelse break;
                const sub_gid = readU16(g, pos + 2) orelse break;
                pos += 4;
                var dx: f32 = 0;
                var dy: f32 = 0;
                if ((fl & 0x0001) != 0) {
                    if ((fl & 0x0002) != 0) {
                        dx = @floatFromInt(readI16(g, pos) orelse break);
                        dy = @floatFromInt(readI16(g, pos + 2) orelse break);
                    }
                    pos += 4;
                } else {
                    if ((fl & 0x0002) != 0 and pos + 2 <= g.len) {
                        dx = @floatFromInt(@as(i8, @bitCast(g[pos])));
                        dy = @floatFromInt(@as(i8, @bitCast(g[pos + 1])));
                    }
                    pos += 2;
                }
                var ca: f32 = 1;
                var cb: f32 = 0;
                var cc: f32 = 0;
                var cd: f32 = 1;
                if ((fl & 0x0008) != 0) {
                    const s = @as(f32, @floatFromInt(readI16(g, pos) orelse break)) / 16384.0;
                    ca = s;
                    cd = s;
                    pos += 2;
                } else if ((fl & 0x0040) != 0) {
                    ca = @as(f32, @floatFromInt(readI16(g, pos) orelse break)) / 16384.0;
                    cd = @as(f32, @floatFromInt(readI16(g, pos + 2) orelse break)) / 16384.0;
                    pos += 4;
                } else if ((fl & 0x0080) != 0) {
                    ca = @as(f32, @floatFromInt(readI16(g, pos) orelse break)) / 16384.0;
                    cb = @as(f32, @floatFromInt(readI16(g, pos + 2) orelse break)) / 16384.0;
                    cc = @as(f32, @floatFromInt(readI16(g, pos + 4) orelse break)) / 16384.0;
                    cd = @as(f32, @floatFromInt(readI16(g, pos + 6) orelse break)) / 16384.0;
                    pos += 8;
                }
                const na = m_a * ca + m_c * cb;
                const nb = m_b * ca + m_d * cb;
                const nc = m_a * cc + m_c * cd;
                const nd = m_b * cc + m_d * cd;
                const ntx = m_a * dx + m_c * dy + tx;
                const nty = m_b * dx + m_d * dy + ty;
                self.extractCurves(alloc, sub_gid, curves, depth + 1, na, nb, nc, nd, ntx, nty);
                if ((fl & 0x0020) == 0) break;
            }
        }
    }

    const Edge = struct {
        x0: f32,
        y0: f32,
        x1: f32,
        y1: f32,
        dir: f32,
    };

    fn flattenCurve(alloc: std.mem.Allocator, edges: *std.ArrayListUnmanaged(Edge), x0: f32, y0: f32, cx: f32, cy: f32, x1: f32, y1: f32, depth: u8) void {
        const mx = 0.25 * (x0 + 2.0 * cx + x1);
        const my = 0.25 * (y0 + 2.0 * cy + y1);
        const lx = 0.5 * (x0 + x1);
        const ly = 0.5 * (y0 + y1);
        const dx = mx - lx;
        const dy = my - ly;
        if (depth >= 7 or (dx * dx + dy * dy) <= 0.04) {
            if (@abs(y1 - y0) > 1e-5) {
                if (y0 < y1) {
                    edges.append(alloc, .{ .x0 = x0, .y0 = y0, .x1 = x1, .y1 = y1, .dir = 1.0 }) catch {};
                } else {
                    edges.append(alloc, .{ .x0 = x1, .y0 = y1, .x1 = x0, .y1 = y0, .dir = -1.0 }) catch {};
                }
            }
            return;
        }
        const ax = 0.5 * (x0 + cx);
        const ay = 0.5 * (y0 + cy);
        const bx = 0.5 * (cx + x1);
        const by = 0.5 * (cy + y1);
        flattenCurve(alloc, edges, x0, y0, ax, ay, mx, my, depth + 1);
        flattenCurve(alloc, edges, mx, my, bx, by, x1, y1, depth + 1);
    }

    pub fn rasterizeAlpha(self: *const FontFace, alloc: std.mem.Allocator, gid: u16, px_size: f32) ?AlphaGlyph {
        const scale: f32 = px_size / @as(f32, @floatFromInt(self.units_per_em));
        const advance_x: f32 = @as(f32, @floatFromInt(self.advanceWidthUnits(gid))) * scale;

        var curves: std.ArrayListUnmanaged(QuadCurve) = .empty;
        defer curves.deinit(alloc);
        self.extractCurves(alloc, gid, &curves, 0, 1, 0, 0, 1, 0, 0);

        if (curves.items.len == 0) {
            return .{
                .width = 0,
                .height = 0,
                .bearing_x = 0,
                .bearing_y = 0,
                .advance_x = advance_x,
                .pixels = &.{},
            };
        }

        var min_x: f32 = std.math.inf(f32);
        var max_x: f32 = -std.math.inf(f32);
        var min_y: f32 = std.math.inf(f32);
        var max_y: f32 = -std.math.inf(f32);
        for (curves.items) |cv| {
            const pts_x = [_]f32{ cv.x0 * scale, cv.cx * scale, cv.x1 * scale };
            const pts_y = [_]f32{ -cv.y0 * scale, -cv.cy * scale, -cv.y1 * scale };
            for (pts_x) |px| {
                if (px < min_x) min_x = px;
                if (px > max_x) max_x = px;
            }
            for (pts_y) |py| {
                if (py < min_y) min_y = py;
                if (py > max_y) max_y = py;
            }
        }
        const ix0: i32 = @intFromFloat(@floor(min_x));
        const iy0: i32 = @intFromFloat(@floor(min_y));
        const ix1: i32 = @intFromFloat(@ceil(max_x));
        const iy1: i32 = @intFromFloat(@ceil(max_y));
        if (ix1 <= ix0 or iy1 <= iy0) {
            return .{ .width = 0, .height = 0, .bearing_x = 0, .bearing_y = 0, .advance_x = advance_x, .pixels = &.{} };
        }
        const bw: i32 = @min(MAX_GLYPH_DIM, ix1 - ix0);
        const bh: i32 = @min(MAX_GLYPH_DIM, iy1 - iy0);
        const w: usize = @intCast(bw);
        const h: usize = @intCast(bh);
        const ox: f32 = @floatFromInt(ix0);
        const oy: f32 = @floatFromInt(iy0);

        var edges: std.ArrayListUnmanaged(Edge) = .empty;
        defer edges.deinit(alloc);
        for (curves.items) |cv| {
            flattenCurve(
                alloc,
                &edges,
                cv.x0 * scale - ox,
                -cv.y0 * scale - oy,
                cv.cx * scale - ox,
                -cv.cy * scale - oy,
                cv.x1 * scale - ox,
                -cv.y1 * scale - oy,
                0,
            );
        }

        const pixels = alloc.alloc(u8, w * h) catch return null;
        const cov = alloc.alloc(f32, w + 1) catch {
            alloc.free(pixels);
            return null;
        };
        defer alloc.free(cov);
        const area = alloc.alloc(f32, w + 1) catch {
            alloc.free(pixels);
            return null;
        };
        defer alloc.free(area);

        for (0..h) |row| {
            @memset(cov, 0.0);
            @memset(area, 0.0);
            const y_top: f32 = @floatFromInt(row);
            const y_bot: f32 = y_top + 1.0;

            for (edges.items) |e| {
                if (e.y1 <= y_top or e.y0 >= y_bot) continue;
                const sy0 = @max(e.y0, y_top);
                const sy1 = @min(e.y1, y_bot);
                const dy = sy1 - sy0;
                if (dy <= 1e-6) continue;

                const inv_dy = 1.0 / (e.y1 - e.y0);
                const sx0 = e.x0 + (sy0 - e.y0) * (e.x1 - e.x0) * inv_dy;
                const sx1 = e.x0 + (sy1 - e.y0) * (e.x1 - e.x0) * inv_dy;
                const x_min = @min(sx0, sx1);
                const x_max = @max(sx0, sx1);
                const sdy = dy * e.dir;

                const ix_min: i32 = @intFromFloat(@floor(x_min));
                const ix_max: i32 = @intFromFloat(@floor(x_max));

                if (ix_min == ix_max) {
                    if (ix_min < 0) {
                        cov[0] += sdy;
                    } else if (ix_min < bw) {
                        const xi: usize = @intCast(ix_min);
                        const x_mid = 0.5 * (sx0 + sx1) - @as(f32, @floatFromInt(ix_min));
                        area[xi] += sdy * (1.0 - x_mid);
                        cov[xi + 1] += sdy;
                    }
                } else {
                    const dx = x_max - x_min;
                    const slope = dy / dx;
                    var x_cur = ix_min;
                    while (x_cur <= ix_max) : (x_cur += 1) {
                        const px0 = @max(x_min, @as(f32, @floatFromInt(x_cur)));
                        const px1 = @min(x_max, @as(f32, @floatFromInt(x_cur + 1)));
                        const seg_dx = px1 - px0;
                        if (seg_dx <= 1e-6) continue;
                        const seg_dy = seg_dx * slope * e.dir;
                        if (x_cur < 0) {
                            cov[0] += seg_dy;
                        } else if (x_cur < bw) {
                            const xi: usize = @intCast(x_cur);
                            const mid_local = 0.5 * (px0 + px1) - @as(f32, @floatFromInt(x_cur));
                            area[xi] += seg_dy * (1.0 - mid_local);
                            cov[xi + 1] += seg_dy;
                        }
                    }
                }
            }

            var accum: f32 = 0.0;
            for (0..w) |col| {
                accum += cov[col];
                const a = @min(1.0, @abs(accum + area[col]));
                pixels[row * w + col] = @intFromFloat(@round(a * 255.0));
            }
        }

        return .{
            .width = @intCast(w),
            .height = @intCast(h),
            .bearing_x = ix0,
            .bearing_y = -iy0,
            .advance_x = advance_x,
            .pixels = pixels,
        };
    }
};

fn readFileLinux(alloc: std.mem.Allocator, path: []const u8) ?[]u8 {
    var path_buf: [1024]u8 = undefined;
    if (path.len >= path_buf.len) return null;
    @memcpy(path_buf[0..path.len], path);
    path_buf[path.len] = 0;
    const fd_rc = linux.openat(linux.AT.FDCWD, @ptrCast(&path_buf), .{}, 0);
    if (@as(isize, @bitCast(fd_rc)) < 0) return null;
    const fd: i32 = @intCast(fd_rc);
    defer _ = linux.close(fd);

    var out: std.ArrayListUnmanaged(u8) = .empty;
    var chunk: [32768]u8 = undefined;
    while (true) {
        const n_rc = linux.read(fd, &chunk, chunk.len);
        const n_signed: isize = @bitCast(n_rc);
        if (n_signed < 0) {
            out.deinit(alloc);
            return null;
        }
        if (n_signed == 0) break;
        out.appendSlice(alloc, chunk[0..@intCast(n_signed)]) catch {
            out.deinit(alloc);
            return null;
        };
    }
    return out.toOwnedSlice(alloc) catch {
        out.deinit(alloc);
        return null;
    };
}

pub const FontSet = struct {
    faces: [FONT_SLOT_COUNT]?FontFace = @splat(null),
    loaded_count: usize = 0,

    pub fn load(alloc: std.mem.Allocator, fonts_dir: ?[]const u8) FontSet {
        var fs = FontSet{};
        const search_dirs = [_]?[]const u8{
            fonts_dir,
            "projects/glas/assets/fonts",
            "assets/fonts",
            "/run/current-system/profile/share/fonts/truetype",
        };

        const specs = [_]struct { slot: FontSlot, names: []const []const u8 }{
            .{ .slot = .serif_regular, .names = &.{"SourceSerif4-Regular.ttf"} },
            .{ .slot = .serif_italic, .names = &.{"SourceSerif4-Italic.ttf"} },
            .{ .slot = .serif_bold, .names = &.{"SourceSerif4-SemiBold.ttf"} },
            .{ .slot = .display, .names = &.{"NewsreaderDisplay-Regular.ttf"} },
            .{ .slot = .mono_regular, .names = &.{"JetBrainsMono-Regular.ttf"} },
            .{ .slot = .mono_bold, .names = &.{"JetBrainsMono-Bold.ttf"} },
            .{ .slot = .mono_italic, .names = &.{"JetBrainsMono-Italic.ttf"} },
            // Host fontconfig maps system-ui / sans-serif to JetBrainsMono-Regular.ttf on this Guix host.
            .{ .slot = .sans_regular, .names = &.{ "JetBrainsMono-Regular.ttf", "DejaVuSans.ttf" } },
            .{ .slot = .sans_bold, .names = &.{ "JetBrainsMono-Bold.ttf", "DejaVuSans-Bold.ttf" } },
        };

        var path_buf: [1024]u8 = undefined;
        for (specs) |sp| {
            var loaded = false;
            for (sp.names) |fname| {
                if (loaded) break;
                for (search_dirs) |maybe_dir| {
                    const dir = maybe_dir orelse continue;
                    const full = std.fmt.bufPrint(&path_buf, "{s}/{s}", .{ dir, fname }) catch continue;
                    if (readFileLinux(alloc, full)) |bytes| {
                        if (FontFace.initFromBytes(bytes, true)) |face| {
                            fs.faces[@backingInt(sp.slot)] = face;
                            fs.loaded_count += 1;
                            loaded = true;
                            break;
                        } else {
                            alloc.free(bytes);
                        }
                    }
                }
            }
        }
        return fs;
    }

    pub fn deinit(self: *FontSet, alloc: std.mem.Allocator) void {
        for (&self.faces) |*maybe| {
            if (maybe.*) |*f| f.deinit(alloc);
            maybe.* = null;
        }
        self.loaded_count = 0;
    }

    pub fn get(self: *const FontSet, slot: FontSlot) ?*const FontFace {
        if (self.faces[@backingInt(slot)]) |*f| return f;
        return switch (slot) {
            .serif_italic, .serif_bold, .display => if (self.faces[@backingInt(FontSlot.serif_regular)]) |*f| f else null,
            .mono_bold, .mono_italic => if (self.faces[@backingInt(FontSlot.mono_regular)]) |*f| f else null,
            .sans_bold => if (self.faces[@backingInt(FontSlot.sans_regular)]) |*f| f else if (self.faces[@backingInt(FontSlot.mono_regular)]) |*f| f else null,
            .sans_regular => if (self.faces[@backingInt(FontSlot.mono_regular)]) |*f| f else if (self.faces[@backingInt(FontSlot.serif_regular)]) |*f| f else null,
            .serif_regular => if (self.faces[@backingInt(FontSlot.mono_regular)]) |*f| f else null,
            .mono_regular => if (self.faces[@backingInt(FontSlot.serif_regular)]) |*f| f else null,
        };
    }

    pub fn measureWidthPx(self: *const FontSet, slot: FontSlot, text: []const u8, font_size_px: f32, letter_spacing_px: f32) f32 {
        if (self.get(slot)) |face| {
            return face.measureWidthPx(text, font_size_px, letter_spacing_px);
        }
        const factor: f32 = switch (slot) {
            .mono_regular, .mono_bold, .mono_italic, .sans_regular, .sans_bold => 0.60,
            else => 0.48,
        };
        return @as(f32, @floatFromInt(text.len)) * (font_size_px * factor + letter_spacing_px);
    }

    pub fn normalLineHeightPx(self: *const FontSet, slot: FontSlot, font_size_px: f32) f32 {
        if (self.get(slot)) |face| {
            return face.normalLineHeightPx(font_size_px);
        }
        return @round(font_size_px * 1.35);
    }
};

pub fn gammaToLinear(gamma: f32, c: f32) f32 {
    const x = std.math.clamp(c, 0.0, 1.0);
    if (x <= 0.0) return 0.0;
    if (x >= 1.0) return 1.0;
    if (gamma <= 0.0) {
        return if (x <= 0.04045) x / 12.92 else std.math.pow(f32, (x + 0.055) / 1.055, 2.4);
    }
    return std.math.pow(f32, x, gamma);
}

pub fn gammaFromLinear(gamma: f32, y: f32) f32 {
    const x = std.math.clamp(y, 0.0, 1.0);
    if (x <= 0.0) return 0.0;
    if (x >= 1.0) return 1.0;
    if (gamma <= 0.0) {
        return if (x <= 0.0031308) x * 12.92 else 1.055 * std.math.pow(f32, x, 1.0 / 2.4) - 0.055;
    }
    return std.math.pow(f32, x, 1.0 / gamma);
}

pub fn applyClearstemCoverage(raw_cov: f32, fg_r: f32, fg_g: f32, fg_b: f32, mode: TextRendering) f32 {
    const a = std.math.clamp(raw_cov, 0.0, 1.0);
    if (mode == .stock or a <= 0.0 or a >= 1.0) return a;
    const y_lin = 0.2126 * gammaToLinear(0.0, fg_r) +
        0.7152 * gammaToLinear(0.0, fg_g) +
        0.0722 * gammaToLinear(0.0, fg_b);
    const luma = gammaFromLinear(0.0, y_lin);
    if (mode == .coretext) {
        const src = luma;
        const dst = 1.0 - src;
        const lin_src = gammaToLinear(1.8, src);
        const lin_dst = gammaToLinear(1.8, dst);
        const srca = a + (1.0 - a) * (0.25 * lin_dst) * a;
        const span = src - dst;
        if (@abs(span) >= (1.0 / 256.0)) {
            const lin_out = std.math.clamp(lin_dst + (lin_src - lin_dst) * srca, 0.0, 1.0);
            const srgb_out = gammaFromLinear(1.8, lin_out);
            return std.math.clamp((srgb_out - dst) / span, 0.0, 1.0);
        }
        return std.math.clamp(srca, 0.0, 1.0);
    }
    const p_dark: f32 = if (mode == .retina) 1.35 else 1.45;
    const p_light: f32 = if (mode == .retina) 0.92 else 0.90;
    const g = p_dark + (p_light - p_dark) * luma;
    return std.math.clamp(std.math.pow(f32, a, 1.0 / g), 0.0, 1.0);
}
