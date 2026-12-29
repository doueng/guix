const std = @import("std");
const sgtg2 = @import("sgtg2");
const vt = @import("vt_malm");
const byte_ring = @import("malm_byte_ring");

const Cell = sgtg2.TermCell;

pub const LINES: usize = 4096;
pub const MAX_COLS: usize = 256;

pub const blank: Cell = .{ .cp = ' ', .fg_rgba = vt.default_fg, .bg_rgba = vt.default_bg, .attrs = 0 };

pub const RowBuf = [MAX_COLS]Cell;
pub const Row = struct { cells: []const Cell, wrapped: bool };

const wrapped_bit: u16 = 1 << 15;
const flag_fg: u32 = 1;
const flag_bg: u32 = 2;
const flag_attrs: u32 = 4;
const flag_fill: u32 = 8;
const fill_min = 4;
const packed_max = 2 + MAX_COLS * (1 + 4 + 4 + 5 + 5);

pub const INITIAL_BYTE_CAP: usize = 16 * 1024;
pub const MAX_BYTE_CAP: usize = 16 * 1024 * 1024;

pub const Scrollback = struct {
    ring: byte_ring.ByteRing(bool),
    count: usize = 0,

    pub fn init(gpa: std.mem.Allocator) !Scrollback {
        return .{ .ring = try byte_ring.ByteRing(bool).initGrowable(gpa, LINES, INITIAL_BYTE_CAP, MAX_BYTE_CAP) };
    }

    pub fn deinit(self: *Scrollback) void {
        self.ring.deinit();
        self.count = 0;
    }

    pub fn clear(self: *Scrollback) void {
        self.ring.clear();
        self.count = 0;
    }

    pub fn push(self: *Scrollback, cells: []const Cell, wrapped: bool) bool {
        var buf: [packed_max]u8 = undefined;
        const packed_row = pack(&buf, cells[0..@min(cells.len, MAX_COLS)], wrapped);
        const ok = self.ring.push(packed_row, wrapped);
        self.count = self.ring.len();
        return ok;
    }

    pub fn pop(self: *Scrollback, buf: *RowBuf) ?Row {
        const item = self.ring.popNewest() orelse return null;
        self.count = self.ring.len();
        return unpack(item.data, buf);
    }

    pub fn read(self: *const Scrollback, i: usize, buf: *RowBuf) Row {
        return unpack(self.ring.get(i).data, buf);
    }

    pub fn isWrapped(self: *const Scrollback, i: usize) bool {
        return self.ring.get(i).meta;
    }
};

fn sameStyle(a: Cell, b: Cell) bool {
    return a.fg_rgba == b.fg_rgba and a.bg_rgba == b.bg_rgba and a.attrs == b.attrs;
}

fn repeats(cells: []const Cell, at: usize, limit: usize) usize {
    var n: usize = 1;
    while (n < limit and at + n < cells.len and cells[at + n].cp == cells[at].cp and sameStyle(cells[at + n], cells[at])) n += 1;
    return n;
}

const Writer = struct {
    buf: *[packed_max]u8,
    len: usize = 0,

    fn int(self: *Writer, comptime T: type, v: T) void {
        std.mem.writeInt(T, self.buf[self.len..][0..@sizeOf(T)], v, .little);
        self.len += @sizeOf(T);
    }

    fn varint(self: *Writer, v_in: u32) void {
        var v = v_in;
        while (v >= 0x80) : (v >>= 7) self.int(u8, @as(u8, @truncate(v)) | 0x80);
        self.int(u8, @intCast(v));
    }
};

fn pack(buf: *[packed_max]u8, cells: []const Cell, wrapped: bool) []const u8 {
    var w: Writer = .{ .buf = buf };
    w.int(u16, @as(u16, @intCast(cells.len)) | (if (wrapped) wrapped_bit else 0));
    var style = blank;
    var at: usize = 0;
    while (at < cells.len) {
        const c = cells[at];
        var n = repeats(cells, at, MAX_COLS);
        const fill = n >= fill_min;
        if (!fill) {
            n = 1;
            while (at + n < cells.len and sameStyle(cells[at + n], c) and repeats(cells, at + n, fill_min) < fill_min) n += 1;
        }
        var header = @as(u32, @intCast(n - 1)) << 4;
        if (fill) header |= flag_fill;
        if (c.fg_rgba != style.fg_rgba) header |= flag_fg;
        if (c.bg_rgba != style.bg_rgba) header |= flag_bg;
        if (c.attrs != style.attrs) header |= flag_attrs;
        w.varint(header);
        if (header & flag_fg != 0) w.int(u32, c.fg_rgba);
        if (header & flag_bg != 0) w.int(u32, c.bg_rgba);
        if (header & flag_attrs != 0) w.varint(c.attrs);
        for (cells[at..][0..if (fill) 1 else n]) |cell| w.varint(cell.cp);
        style = c;
        at += n;
    }
    return buf[0..w.len];
}

const Reader = struct {
    bytes: []const u8,
    at: usize = 0,

    fn int(self: *Reader, comptime T: type) T {
        const v = std.mem.readInt(T, self.bytes[self.at..][0..@sizeOf(T)], .little);
        self.at += @sizeOf(T);
        return v;
    }

    fn varint(self: *Reader) u32 {
        var v: u32 = 0;
        var shift: u5 = 0;
        while (true) : (shift += 7) {
            const b = self.int(u8);
            v |= @as(u32, b & 0x7F) << shift;
            if (b < 0x80) return v;
        }
    }
};

fn unpack(bytes: []const u8, buf: *RowBuf) Row {
    var r: Reader = .{ .bytes = bytes };
    const head = r.int(u16);
    const cols: usize = head & ~wrapped_bit;
    var cell = blank;
    var at: usize = 0;
    while (at < cols) {
        const header = r.varint();
        const n: usize = (header >> 4) + 1;
        if (header & flag_fg != 0) cell.fg_rgba = r.int(u32);
        if (header & flag_bg != 0) cell.bg_rgba = r.int(u32);
        if (header & flag_attrs != 0) cell.attrs = r.varint();
        if (header & flag_fill != 0) cell.cp = r.varint();
        for (buf[at..][0..n]) |*out| {
            if (header & flag_fill == 0) cell.cp = r.varint();
            out.* = cell;
        }
        at += n;
    }
    return .{ .cells = buf[0..cols], .wrapped = head & wrapped_bit != 0 };
}
