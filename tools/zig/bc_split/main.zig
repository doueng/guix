const std = @import("std");
const Allocator = std.mem.Allocator;
const Blake3 = std.crypto.hash.Blake3;

const MAGIC: u32 = 0xdec04342;

const BlockId = struct {
    const BLOCKINFO: u32 = 0;
    const MODULE: u32 = 8;
    const CONSTANTS: u32 = 11;
    const FUNCTION: u32 = 12;
    const IDENTIFICATION: u32 = 13;
    const METADATA: u32 = 15;
    const STRTAB: u32 = 23;
};

const ConstantsCode = struct {
    const SETTYPE: u32 = 1;
    const NULL: u32 = 2;
    const AGGREGATE: u32 = 7;
    const CE_BINOP: u32 = 10;
    const CE_CAST: u32 = 11;
    const CE_GEP_OLD: u32 = 12;
    const CE_INBOUNDS_GEP: u32 = 20;
    const BLOCKADDRESS: u32 = 21;
    const CE_GEP_WITH_INRANGE_OLD: u32 = 24;
    const CE_GEP_WITH_INRANGE: u32 = 31;
};

const BuiltinAbbrev = struct {
    const END_BLOCK: u32 = 0;
    const ENTER_SUBBLOCK: u32 = 1;
    const DEFINE_ABBREV: u32 = 2;
    const UNABBREV_RECORD: u32 = 3;
    const FIRST_APPLICATION: u32 = 4;
};

const AbbrevEncoding = struct {
    const FIXED: u64 = 1;
    const VBR: u64 = 2;
    const ARRAY: u64 = 3;
    const CHAR6: u64 = 4;
    const BLOB: u64 = 5;
};

const ModuleCode = struct {
    const ASM: u32 = 4;
    const GLOBALVAR: u32 = 7;
    const FUNCTION: u32 = 8;
    const ALIAS: u32 = 14;
};

const GlobalVarOp = struct {
    const STRTAB_OFFSET: usize = 0;
    const STRTAB_SIZE: usize = 1;
    const TYPE: usize = 2;
    const ISCONST_FLAGS: usize = 3;
    const INIT_ID: usize = 4;
    const LINKAGE: usize = 5;
    const VISIBILITY: usize = 8;
    const COMDAT: usize = 13;
    const PREEMPTION: usize = 15;
};

const FunctionOp = struct {
    const STRTAB_OFFSET: usize = 0;
    const STRTAB_SIZE: usize = 1;
    const TYPE: usize = 2;
    const IS_PROTO: usize = 4;
    const LINKAGE: usize = 5;
    const VISIBILITY: usize = 9;
    const COMDAT: usize = 14;
    const PREEMPTION: usize = 17;
};

const AliasOp = struct {
    const STRTAB_OFFSET: usize = 0;
    const STRTAB_SIZE: usize = 1;
    const TYPE: usize = 2;
    const ADDR_SPACE: usize = 3;
    const ALIASEE: usize = 4;
    const LINKAGE: usize = 5;
    const VISIBILITY: usize = 6;
    const DLL_STORAGE: usize = 7;
    const THREAD_LOCAL: usize = 8;
    const UNNAMED_ADDR: usize = 9;
    const PREEMPTION: usize = 10;
};

const MetadataCode = struct {
    const STRINGS: u32 = 35;
    const GLOBAL_DECL_ATTACHMENT: u32 = 36;
};

const Linkage = struct {
    const EXTERNAL: u64 = 0;
    const APPEND: u64 = 2;
    const INTERNAL: u64 = 3;
    const PRIVATE: u64 = 9;
};

const Visibility = struct {
    const HIDDEN: u64 = 1;
};

const Preemption = struct {
    const DSO_LOCAL: u64 = 1;
};

const AbbrevOp = union(enum) {
    literal: u64,
    fixed: u6,
    vbr: u6,
    array_fixed: u6,
    array_vbr: u6,
    array_char6: void,
    char6: void,
    blob: void,
};

const Abbrev = struct {
    ops: []const AbbrevOp,
};

const BitReader = struct {
    data: []const u8,
    bit_pos: usize = 0,

    fn totalBits(self: BitReader) usize {
        return self.data.len * 8;
    }

    fn atEnd(self: BitReader) bool {
        return self.bit_pos >= self.totalBits();
    }

    fn readBits(self: *BitReader, width: u6) !u64 {
        if (width == 0) return 0;
        if (self.bit_pos + width > self.totalBits()) return error.UnexpectedEof;
        var result: u64 = 0;
        var shift: u6 = 0;
        var rem: u6 = width;
        while (rem > 0) {
            const byte_idx = self.bit_pos >> 3;
            const bit_off: u3 = @intCast(self.bit_pos & 7);
            const avail: u6 = @intCast(@as(u4, 8) - @as(u4, bit_off));
            const take: u6 = @min(rem, avail);
            const mask: u8 = if (take == 8) 0xff else (@as(u8, 1) << @intCast(take)) - 1;
            const chunk: u64 = (self.data[byte_idx] >> bit_off) & mask;
            result |= chunk << shift;
            self.bit_pos += take;
            shift += take;
            rem -= take;
        }
        return result;
    }

    fn readVbr(self: *BitReader, width: u6) !u64 {
        if (width < 2 or width > 32) return error.InvalidVbrWidth;
        const val_bits: u6 = width - 1;
        const val_mask: u64 = (@as(u64, 1) << val_bits) - 1;
        const cont_mask: u64 = @as(u64, 1) << val_bits;
        var result: u64 = 0;
        var shift: u7 = 0;
        while (true) {
            const piece = try self.readBits(width);
            if (shift < 64) {
                result |= (piece & val_mask) << @intCast(shift);
            }
            if ((piece & cont_mask) == 0) return result;
            shift += val_bits;
        }
    }

    fn alignTo32(self: *BitReader) void {
        const rem = self.bit_pos & 31;
        if (rem != 0) self.bit_pos += 32 - rem;
    }

    fn decodeChar6(v: u64) u8 {
        const c: u6 = @intCast(v & 63);
        return switch (c) {
            0...25 => 'a' + @as(u8, c),
            26...51 => 'A' + @as(u8, c - 26),
            52...61 => '0' + @as(u8, c - 52),
            62 => '.',
            63 => '_',
        };
    }

    fn readDefineAbbrev(self: *BitReader, allocator: Allocator) !Abbrev {
        const num_ops: usize = @intCast(try self.readVbr(5));
        var ops: std.ArrayListUnmanaged(AbbrevOp) = .empty;
        errdefer ops.deinit(allocator);
        var i: usize = 0;
        while (i < num_ops) : (i += 1) {
            const is_lit = try self.readBits(1);
            if (is_lit != 0) {
                const val = try self.readVbr(8);
                try ops.append(allocator, .{ .literal = val });
            } else {
                const enc = try self.readBits(3);
                switch (enc) {
                    AbbrevEncoding.FIXED => try ops.append(allocator, .{ .fixed = @intCast(try self.readVbr(5)) }),
                    AbbrevEncoding.VBR => try ops.append(allocator, .{ .vbr = @intCast(try self.readVbr(5)) }),
                    AbbrevEncoding.ARRAY => {
                        // Array consumes the next operand as its element encoding.
                        i += 1;
                        if (i >= num_ops) return error.InvalidAbbrev;
                        const elem_lit = try self.readBits(1);
                        if (elem_lit != 0) return error.InvalidAbbrev;
                        const elem_enc = try self.readBits(3);
                        switch (elem_enc) {
                            AbbrevEncoding.FIXED => try ops.append(allocator, .{ .array_fixed = @intCast(try self.readVbr(5)) }),
                            AbbrevEncoding.VBR => try ops.append(allocator, .{ .array_vbr = @intCast(try self.readVbr(5)) }),
                            AbbrevEncoding.CHAR6 => try ops.append(allocator, .array_char6),
                            else => return error.InvalidAbbrev,
                        }
                    },
                    AbbrevEncoding.CHAR6 => try ops.append(allocator, .char6),
                    AbbrevEncoding.BLOB => try ops.append(allocator, .blob),
                    else => return error.InvalidAbbrev,
                }
            }
        }
        return .{ .ops = try ops.toOwnedSlice(allocator) };
    }

    const DecodedRecord = struct {
        code: u32,
        ops: []u64,
        blob: ?[]const u8 = null,
    };

    fn readUnabbrevRecord(self: *BitReader, allocator: Allocator) !DecodedRecord {
        const code: u32 = @intCast(try self.readVbr(6));
        const num_ops: usize = @intCast(try self.readVbr(6));
        const ops = try allocator.alloc(u64, num_ops);
        for (ops) |*op| {
            op.* = try self.readVbr(6);
        }
        return .{ .code = code, .ops = ops, .blob = null };
    }

    fn readAbbrevRecord(self: *BitReader, allocator: Allocator, abbrev: Abbrev) !DecodedRecord {
        var vals: std.ArrayListUnmanaged(u64) = .empty;
        errdefer vals.deinit(allocator);
        var blob_slice: ?[]const u8 = null;

        for (abbrev.ops) |op| {
            switch (op) {
                .literal => |v| try vals.append(allocator, v),
                .fixed => |w| try vals.append(allocator, try self.readBits(w)),
                .vbr => |w| try vals.append(allocator, try self.readVbr(w)),
                .char6 => try vals.append(allocator, decodeChar6(try self.readBits(6))),
                .array_fixed => |w| {
                    const count: usize = @intCast(try self.readVbr(6));
                    try vals.ensureUnusedCapacity(allocator, count);
                    for (0..count) |_| vals.appendAssumeCapacity(try self.readBits(w));
                },
                .array_vbr => |w| {
                    const count: usize = @intCast(try self.readVbr(6));
                    try vals.ensureUnusedCapacity(allocator, count);
                    for (0..count) |_| vals.appendAssumeCapacity(try self.readVbr(w));
                },
                .array_char6 => {
                    const count: usize = @intCast(try self.readVbr(6));
                    try vals.ensureUnusedCapacity(allocator, count);
                    for (0..count) |_| vals.appendAssumeCapacity(decodeChar6(try self.readBits(6)));
                },
                .blob => {
                    const byte_len: usize = @intCast(try self.readVbr(6));
                    self.alignTo32();
                    const byte_pos = self.bit_pos >> 3;
                    if (byte_pos + byte_len > self.data.len) return error.UnexpectedEof;
                    blob_slice = self.data[byte_pos .. byte_pos + byte_len];
                    self.bit_pos += byte_len * 8;
                    self.alignTo32();
                },
            }
        }

        if (vals.items.len == 0) return error.EmptyRecord;
        const code: u32 = @intCast(vals.items[0]);
        const ops = try allocator.dupe(u64, vals.items[1..]);
        vals.deinit(allocator);
        return .{ .code = code, .ops = ops, .blob = blob_slice };
    }
};

const BitWriter = struct {
    allocator: Allocator,
    words: std.ArrayListUnmanaged(u32) = .empty,
    cur_word: u32 = 0,
    bit_offset: u5 = 0,

    fn deinit(self: *BitWriter) void {
        self.words.deinit(self.allocator);
    }

    fn writeBits(self: *BitWriter, value: u64, width: u6) !void {
        if (width == 0) return;
        var val = value;
        var rem: u6 = width;
        while (rem > 0) {
            const avail: u6 = @intCast(@as(u6, 32) - @as(u6, self.bit_offset));
            const take: u6 = @min(rem, avail);
            const mask: u64 = if (take == 32) 0xffffffff else (@as(u64, 1) << @intCast(take)) - 1;
            const chunk: u32 = @intCast(val & mask);
            self.cur_word |= chunk << self.bit_offset;
            val >>= @intCast(take);
            rem -= take;
            if (take == avail) {
                try self.words.append(self.allocator, self.cur_word);
                self.cur_word = 0;
                self.bit_offset = 0;
            } else {
                self.bit_offset += @intCast(take);
            }
        }
    }

    fn writeVbr(self: *BitWriter, value: u64, width: u6) !void {
        const val_bits: u6 = width - 1;
        const val_mask: u64 = (@as(u64, 1) << val_bits) - 1;
        const cont_bit: u64 = @as(u64, 1) << val_bits;
        var v = value;
        while (true) {
            const chunk = v & val_mask;
            v >>= val_bits;
            if (v != 0) {
                try self.writeBits(chunk | cont_bit, width);
            } else {
                try self.writeBits(chunk, width);
                return;
            }
        }
    }

    fn alignTo32(self: *BitWriter) !void {
        if (self.bit_offset != 0) {
            try self.words.append(self.allocator, self.cur_word);
            self.cur_word = 0;
            self.bit_offset = 0;
        }
    }

    fn writeRawSubblock(self: *BitWriter, parent_abbrev_len: u6, subblock_id: u32, new_abbrev_len: u6, payload: []const u8) !void {
        std.debug.assert((payload.len & 3) == 0);
        try self.writeBits(BuiltinAbbrev.ENTER_SUBBLOCK, parent_abbrev_len);
        try self.writeVbr(subblock_id, 8);
        try self.writeVbr(new_abbrev_len, 4);
        try self.alignTo32();
        const word_len: u32 = @intCast(payload.len >> 2);
        try self.words.append(self.allocator, word_len);
        const old_len = self.words.items.len;
        try self.words.resize(self.allocator, old_len + word_len);
        const dst_bytes = std.mem.sliceAsBytes(self.words.items[old_len..]);
        @memcpy(dst_bytes, payload);
    }

    fn enterSubblock(self: *BitWriter, parent_abbrev_len: u6, subblock_id: u32, new_abbrev_len: u6) !usize {
        try self.writeBits(BuiltinAbbrev.ENTER_SUBBLOCK, parent_abbrev_len);
        try self.writeVbr(subblock_id, 8);
        try self.writeVbr(new_abbrev_len, 4);
        try self.alignTo32();
        const len_word_idx = self.words.items.len;
        try self.words.append(self.allocator, 0);
        return len_word_idx;
    }

    fn endSubblock(self: *BitWriter, abbrev_len: u6, len_word_idx: usize) !void {
        try self.writeBits(BuiltinAbbrev.END_BLOCK, abbrev_len);
        try self.alignTo32();
        const word_len: u32 = @intCast(self.words.items.len - (len_word_idx + 1));
        self.words.items[len_word_idx] = word_len;
    }

    fn writeUnabbrevRecord(self: *BitWriter, abbrev_len: u6, code: u32, ops: []const u64) !void {
        try self.writeBits(BuiltinAbbrev.UNABBREV_RECORD, abbrev_len);
        try self.writeVbr(code, 6);
        try self.writeVbr(ops.len, 6);
        for (ops) |op| {
            try self.writeVbr(op, 6);
        }
    }

    fn writeBlob(self: *BitWriter, blob: []const u8) !void {
        try self.writeVbr(blob.len, 6);
        try self.alignTo32();
        const full_words = blob.len >> 2;
        if (full_words > 0) {
            const old_len = self.words.items.len;
            try self.words.resize(self.allocator, old_len + full_words);
            @memcpy(std.mem.sliceAsBytes(self.words.items[old_len..]), blob[0 .. full_words * 4]);
        }
        const rem = blob.len & 3;
        if (rem != 0) {
            var tail: [4]u8 = .{ 0, 0, 0, 0 };
            @memcpy(tail[0..rem], blob[full_words * 4 ..]);
            try self.words.append(self.allocator, std.mem.readInt(u32, &tail, .little));
        }
    }

    fn defineBlobAbbrev(self: *BitWriter, abbrev_len: u6, code: u32, num_vbr_ops: usize) !void {
        try self.writeBits(BuiltinAbbrev.DEFINE_ABBREV, abbrev_len);
        try self.writeVbr(2 + num_vbr_ops, 5);
        try self.writeBits(1, 1);
        try self.writeVbr(code, 8);
        for (0..num_vbr_ops) |_| {
            try self.writeBits(0, 1);
            try self.writeBits(AbbrevEncoding.VBR, 3);
            try self.writeVbr(6, 5);
        }
        try self.writeBits(0, 1);
        try self.writeBits(AbbrevEncoding.BLOB, 3);
    }

    fn asBytes(self: *const BitWriter) []const u8 {
        return std.mem.sliceAsBytes(self.words.items);
    }
};

const RawSubblock = struct {
    id: u32,
    abbrev_len: u6,
    payload: []const u8,
};

const MetadataItem = union(enum) {
    record: BitReader.DecodedRecord,
    subblock: RawSubblock,
};

const GlobalKind = enum { variable, function, alias };

const GlobalEntry = struct {
    value_id: u32,
    kind: GlobalKind,
    ops: []u64,
    is_defined: bool,
    func_block_idx: ?usize = null,
    owner: usize = 0,
    promoted: bool = false,
    is_appending: bool = false,
    renamed_off: ?u64 = null,
    renamed_len: ?u64 = null,
    alias_is_func: bool = false,
    alias_addr_space: u64 = 0,
};

const ModuleItem = union(enum) {
    other_record: BitReader.DecodedRecord,
    global_entry: usize,
    raw_subblock: RawSubblock,
    constants_block: RawSubblock,
    metadata_block: void,
    func_blocks_anchor: void,
};

const ParsedModule = struct {
    allocator: Allocator,
    top_before_module: std.ArrayListUnmanaged(RawSubblock) = .empty,
    top_after_module: std.ArrayListUnmanaged(RawSubblock) = .empty,
    module_items: std.ArrayListUnmanaged(ModuleItem) = .empty,
    globals: std.ArrayListUnmanaged(GlobalEntry) = .empty,
    func_blocks: std.ArrayListUnmanaged(RawSubblock) = .empty,
    constants_records: std.ArrayListUnmanaged(BitReader.DecodedRecord) = .empty,
    has_blockaddress: bool = false,
    const_blockaddr_fn: std.AutoHashMapUnmanaged(u32, u32) = .empty,
    metadata_items: std.ArrayListUnmanaged(MetadataItem) = .empty,
    has_metadata_block: bool = false,
    strtab: []const u8 = &.{},
    extra_strtab: std.ArrayListUnmanaged(u8) = .empty,
    appending_dummy_names: std.AutoHashMapUnmanaged(u32, struct { off: u64, len: u64 }) = .empty,

    fn getName(self: *const ParsedModule, entry: *const GlobalEntry) []const u8 {
        const off: usize = @intCast(entry.ops[0]);
        const sz: usize = @intCast(entry.ops[1]);
        if (off + sz <= self.strtab.len) return self.strtab[off .. off + sz];
        return "";
    }

    fn appendExtraName(self: *ParsedModule, name: []const u8) !struct { off: u64, len: u64 } {
        const off: u64 = @intCast(self.strtab.len + self.extra_strtab.items.len);
        try self.extra_strtab.appendSlice(self.allocator, name);
        return .{ .off = off, .len = @intCast(name.len) };
    }
};

fn parseBlockInfo(r: *BitReader, payload: []const u8, abbrev_len: u6, allocator: Allocator, block_abbrevs: *std.AutoHashMapUnmanaged(u32, std.ArrayListUnmanaged(Abbrev))) !void {
    _ = r;
    var sub = BitReader{ .data = payload, .bit_pos = 0 };
    var current_bid: u32 = 0;
    while (!sub.atEnd()) {
        const id: u32 = @intCast(try sub.readBits(abbrev_len));
        switch (id) {
            BuiltinAbbrev.END_BLOCK => break,
            BuiltinAbbrev.DEFINE_ABBREV => {
                const ab = try sub.readDefineAbbrev(allocator);
                const gop = try block_abbrevs.getOrPut(allocator, current_bid);
                if (!gop.found_existing) gop.value_ptr.* = .empty;
                try gop.value_ptr.append(allocator, ab);
            },
            BuiltinAbbrev.UNABBREV_RECORD => {
                const rec = try sub.readUnabbrevRecord(allocator);
                if (rec.code == 1 and rec.ops.len >= 1) {
                    current_bid = @intCast(rec.ops[0]);
                }
            },
            else => return error.UnexpectedBlockInfoAbbrev,
        }
    }
}

fn parseConstantsBlock(
    payload: []const u8,
    abbrev_len: u6,
    allocator: Allocator,
    preset_abbrevs: ?[]const Abbrev,
    num_globals: u32,
    parsed: *ParsedModule,
) !void {
    var sub = BitReader{ .data = payload, .bit_pos = 0 };
    var abbrevs: std.ArrayListUnmanaged(Abbrev) = .empty;
    if (preset_abbrevs) |pre| try abbrevs.appendSlice(allocator, pre);

    var next_const_vid: u32 = num_globals;

    while (!sub.atEnd()) {
        const id: u32 = @intCast(try sub.readBits(abbrev_len));
        const rec: BitReader.DecodedRecord = switch (id) {
            BuiltinAbbrev.END_BLOCK => break,
            BuiltinAbbrev.DEFINE_ABBREV => {
                try abbrevs.append(allocator, try sub.readDefineAbbrev(allocator));
                continue;
            },
            BuiltinAbbrev.UNABBREV_RECORD => try sub.readUnabbrevRecord(allocator),
            else => blk: {
                const idx = id - BuiltinAbbrev.FIRST_APPLICATION;
                if (idx >= abbrevs.items.len) return error.InvalidAbbrevId;
                break :blk try sub.readAbbrevRecord(allocator, abbrevs.items[idx]);
            },
        };
        try parsed.constants_records.append(allocator, rec);
        if (rec.code == ConstantsCode.SETTYPE) continue;

        const vid = next_const_vid;
        next_const_vid += 1;

        if (rec.code == ConstantsCode.BLOCKADDRESS and rec.ops.len >= 2) {
            parsed.has_blockaddress = true;
            try parsed.const_blockaddr_fn.put(allocator, vid, @intCast(rec.ops[1]));
        } else if (parsed.has_blockaddress) {
            var found_fn: ?u32 = null;
            switch (rec.code) {
                ConstantsCode.AGGREGATE => {
                    for (rec.ops) |op| {
                        if (parsed.const_blockaddr_fn.get(@intCast(op))) |fn_vid| {
                            found_fn = fn_vid;
                            break;
                        }
                    }
                },
                ConstantsCode.CE_CAST => if (rec.ops.len >= 3) {
                    found_fn = parsed.const_blockaddr_fn.get(@intCast(rec.ops[2]));
                },
                ConstantsCode.CE_BINOP => if (rec.ops.len >= 3) {
                    found_fn = parsed.const_blockaddr_fn.get(@intCast(rec.ops[1])) orelse
                        parsed.const_blockaddr_fn.get(@intCast(rec.ops[2]));
                },
                ConstantsCode.CE_GEP_OLD, ConstantsCode.CE_INBOUNDS_GEP, ConstantsCode.CE_GEP_WITH_INRANGE_OLD, ConstantsCode.CE_GEP_WITH_INRANGE => {
                    for (rec.ops) |op| {
                        if (parsed.const_blockaddr_fn.get(@intCast(op))) |fn_vid| {
                            found_fn = fn_vid;
                            break;
                        }
                    }
                },
                else => {},
            }
            if (found_fn) |fn_vid| {
                try parsed.const_blockaddr_fn.put(allocator, vid, fn_vid);
            }
        }
    }
}

fn parseMetadataBlock(payload: []const u8, abbrev_len: u6, allocator: Allocator, preset_abbrevs: ?[]const Abbrev, out: *std.ArrayListUnmanaged(MetadataItem)) !void {
    var sub = BitReader{ .data = payload, .bit_pos = 0 };
    var abbrevs: std.ArrayListUnmanaged(Abbrev) = .empty;
    if (preset_abbrevs) |pre| try abbrevs.appendSlice(allocator, pre);

    while (!sub.atEnd()) {
        const id: u32 = @intCast(try sub.readBits(abbrev_len));
        switch (id) {
            BuiltinAbbrev.END_BLOCK => break,
            BuiltinAbbrev.ENTER_SUBBLOCK => {
                const sub_id: u32 = @intCast(try sub.readVbr(8));
                const new_al: u6 = @intCast(try sub.readVbr(4));
                sub.alignTo32();
                const word_len: usize = @intCast(try sub.readBits(32));
                const byte_start = sub.bit_pos >> 3;
                const byte_end = byte_start + word_len * 4;
                if (byte_end > sub.data.len) return error.UnexpectedEof;
                try out.append(allocator, .{ .subblock = .{
                    .id = sub_id,
                    .abbrev_len = new_al,
                    .payload = sub.data[byte_start..byte_end],
                } });
                sub.bit_pos = byte_end * 8;
            },
            BuiltinAbbrev.DEFINE_ABBREV => {
                try abbrevs.append(allocator, try sub.readDefineAbbrev(allocator));
            },
            BuiltinAbbrev.UNABBREV_RECORD => {
                try out.append(allocator, .{ .record = try sub.readUnabbrevRecord(allocator) });
            },
            else => {
                const idx = id - BuiltinAbbrev.FIRST_APPLICATION;
                if (idx >= abbrevs.items.len) return error.InvalidAbbrevId;
                try out.append(allocator, .{ .record = try sub.readAbbrevRecord(allocator, abbrevs.items[idx]) });
            },
        }
    }
}

fn parseStrtabBlock(payload: []const u8, abbrev_len: u6, allocator: Allocator) ![]const u8 {
    var sub = BitReader{ .data = payload, .bit_pos = 0 };
    var abbrevs: std.ArrayListUnmanaged(Abbrev) = .empty;
    while (!sub.atEnd()) {
        const id: u32 = @intCast(try sub.readBits(abbrev_len));
        switch (id) {
            BuiltinAbbrev.END_BLOCK => break,
            BuiltinAbbrev.DEFINE_ABBREV => try abbrevs.append(allocator, try sub.readDefineAbbrev(allocator)),
            BuiltinAbbrev.UNABBREV_RECORD => {
                const rec = try sub.readUnabbrevRecord(allocator);
                if (rec.code == 1) {
                    const buf = try allocator.alloc(u8, rec.ops.len);
                    for (rec.ops, 0..) |v, i| buf[i] = @intCast(v & 0xff);
                    return buf;
                }
            },
            else => {
                const idx = id - BuiltinAbbrev.FIRST_APPLICATION;
                if (idx >= abbrevs.items.len) return error.InvalidAbbrevId;
                const rec = try sub.readAbbrevRecord(allocator, abbrevs.items[idx]);
                if (rec.code == 1) {
                    if (rec.blob) |b| return b;
                    const buf = try allocator.alloc(u8, rec.ops.len);
                    for (rec.ops, 0..) |v, i| buf[i] = @intCast(v & 0xff);
                    return buf;
                }
            },
        }
    }
    return &.{};
}

fn parseModule(data: []const u8, allocator: Allocator) !ParsedModule {
    if (data.len < 4) return error.InvalidBitcode;
    const magic = std.mem.readInt(u32, data[0..4], .little);
    if (magic != MAGIC) return error.InvalidMagic;

    var parsed = ParsedModule{ .allocator = allocator };
    var block_abbrevs: std.AutoHashMapUnmanaged(u32, std.ArrayListUnmanaged(Abbrev)) = .empty;

    var r = BitReader{ .data = data, .bit_pos = 32 };
    const top_al: u6 = 2;
    var seen_module = false;

    while (!r.atEnd()) {
        const id: u32 = @intCast(try r.readBits(top_al));
        switch (id) {
            BuiltinAbbrev.END_BLOCK => break,
            BuiltinAbbrev.ENTER_SUBBLOCK => {
                const sub_id: u32 = @intCast(try r.readVbr(8));
                const new_al: u6 = @intCast(try r.readVbr(4));
                r.alignTo32();
                const word_len: usize = @intCast(try r.readBits(32));
                const byte_start = r.bit_pos >> 3;
                const byte_end = byte_start + word_len * 4;
                if (byte_end > data.len) return error.UnexpectedEof;
                const payload = data[byte_start..byte_end];
                r.bit_pos = byte_end * 8;

                if (sub_id == BlockId.MODULE) {
                    seen_module = true;
                    try parseModuleBlock(payload, new_al, allocator, &block_abbrevs, &parsed);
                } else if (sub_id == BlockId.STRTAB) {
                    parsed.strtab = try parseStrtabBlock(payload, new_al, allocator);
                } else {
                    const sb = RawSubblock{ .id = sub_id, .abbrev_len = new_al, .payload = payload };
                    if (!seen_module) {
                        try parsed.top_before_module.append(allocator, sb);
                    } else {
                        try parsed.top_after_module.append(allocator, sb);
                    }
                }
            },
            else => return error.UnexpectedTopLevelRecord,
        }
    }

    if (!seen_module) return error.MissingModuleBlock;
    return parsed;
}

fn parseModuleBlock(
    payload: []const u8,
    abbrev_len: u6,
    allocator: Allocator,
    block_abbrevs: *std.AutoHashMapUnmanaged(u32, std.ArrayListUnmanaged(Abbrev)),
    parsed: *ParsedModule,
) !void {
    var r = BitReader{ .data = payload, .bit_pos = 0 };
    var abbrevs: std.ArrayListUnmanaged(Abbrev) = .empty;
    if (block_abbrevs.get(BlockId.MODULE)) |pre| try abbrevs.appendSlice(allocator, pre.items);

    var next_value_id: u32 = 0;
    var next_func_def_idx: usize = 0;
    var placed_func_anchor = false;

    while (!r.atEnd()) {
        const id: u32 = @intCast(try r.readBits(abbrev_len));
        switch (id) {
            BuiltinAbbrev.END_BLOCK => break,
            BuiltinAbbrev.ENTER_SUBBLOCK => {
                const sub_id: u32 = @intCast(try r.readVbr(8));
                const new_al: u6 = @intCast(try r.readVbr(4));
                r.alignTo32();
                const word_len: usize = @intCast(try r.readBits(32));
                const byte_start = r.bit_pos >> 3;
                const byte_end = byte_start + word_len * 4;
                if (byte_end > payload.len) return error.UnexpectedEof;
                const sub_payload = payload[byte_start..byte_end];
                r.bit_pos = byte_end * 8;

                if (sub_id == BlockId.FUNCTION) {
                    if (!placed_func_anchor) {
                        placed_func_anchor = true;
                        try parsed.module_items.append(allocator, .func_blocks_anchor);
                    }
                    try parsed.func_blocks.append(allocator, .{
                        .id = sub_id,
                        .abbrev_len = new_al,
                        .payload = sub_payload,
                    });
                } else if (sub_id == BlockId.CONSTANTS) {
                    const pre = if (block_abbrevs.get(BlockId.CONSTANTS)) |l| l.items else null;
                    try parseConstantsBlock(sub_payload, new_al, allocator, pre, next_value_id, parsed);
                    try parsed.module_items.append(allocator, .{ .constants_block = .{
                        .id = sub_id,
                        .abbrev_len = new_al,
                        .payload = sub_payload,
                    } });
                } else if (sub_id == BlockId.METADATA) {
                    parsed.has_metadata_block = true;
                    const pre = if (block_abbrevs.get(BlockId.METADATA)) |l| l.items else null;
                    try parseMetadataBlock(sub_payload, new_al, allocator, pre, &parsed.metadata_items);
                    try parsed.module_items.append(allocator, .metadata_block);
                } else {
                    if (sub_id == BlockId.BLOCKINFO) {
                        try parseBlockInfo(&r, sub_payload, new_al, allocator, block_abbrevs);
                    }
                    try parsed.module_items.append(allocator, .{ .raw_subblock = .{
                        .id = sub_id,
                        .abbrev_len = new_al,
                        .payload = sub_payload,
                    } });
                }
            },
            BuiltinAbbrev.DEFINE_ABBREV => {
                try abbrevs.append(allocator, try r.readDefineAbbrev(allocator));
            },
            BuiltinAbbrev.UNABBREV_RECORD => {
                const rec = try r.readUnabbrevRecord(allocator);
                try handleModuleRecord(allocator, parsed, rec, &next_value_id, &next_func_def_idx);
            },
            else => {
                const idx = id - BuiltinAbbrev.FIRST_APPLICATION;
                if (idx >= abbrevs.items.len) return error.InvalidAbbrevId;
                const rec = try r.readAbbrevRecord(allocator, abbrevs.items[idx]);
                try handleModuleRecord(allocator, parsed, rec, &next_value_id, &next_func_def_idx);
            },
        }
    }

    if (next_func_def_idx != parsed.func_blocks.items.len) {
        return error.FunctionBlockCountMismatch;
    }
}

fn handleModuleRecord(
    allocator: Allocator,
    parsed: *ParsedModule,
    rec: BitReader.DecodedRecord,
    next_value_id: *u32,
    next_func_def_idx: *usize,
) !void {
    switch (rec.code) {
        ModuleCode.GLOBALVAR => {
            if (rec.ops.len < 6) return error.InvalidGlobalVarRecord;
            const is_def = rec.ops[GlobalVarOp.INIT_ID] != 0;
            const is_appending = rec.ops[GlobalVarOp.LINKAGE] == Linkage.APPEND;
            const entry_idx = parsed.globals.items.len;
            try parsed.globals.append(allocator, .{
                .value_id = next_value_id.*,
                .kind = .variable,
                .ops = rec.ops,
                .is_defined = is_def,
                .is_appending = is_appending,
            });
            next_value_id.* += 1;
            try parsed.module_items.append(allocator, .{ .global_entry = entry_idx });
        },
        ModuleCode.FUNCTION => {
            if (rec.ops.len < 6) return error.InvalidFunctionRecord;
            const is_def = rec.ops[FunctionOp.IS_PROTO] == 0;
            const fb_idx: ?usize = if (is_def) blk: {
                const i = next_func_def_idx.*;
                next_func_def_idx.* += 1;
                break :blk i;
            } else null;
            const entry_idx = parsed.globals.items.len;
            try parsed.globals.append(allocator, .{
                .value_id = next_value_id.*,
                .kind = .function,
                .ops = rec.ops,
                .is_defined = is_def,
                .func_block_idx = fb_idx,
            });
            next_value_id.* += 1;
            try parsed.module_items.append(allocator, .{ .global_entry = entry_idx });
        },
        ModuleCode.ALIAS => {
            if (rec.ops.len < 6) return error.InvalidAliasRecord;
            const entry_idx = parsed.globals.items.len;
            try parsed.globals.append(allocator, .{
                .value_id = next_value_id.*,
                .kind = .alias,
                .ops = rec.ops,
                .is_defined = true,
                .alias_addr_space = rec.ops[AliasOp.ADDR_SPACE],
            });
            next_value_id.* += 1;
            try parsed.module_items.append(allocator, .{ .global_entry = entry_idx });
        },
        else => {
            try parsed.module_items.append(allocator, .{ .other_record = rec });
        },
    }
}

fn hashName(name: []const u8) u64 {
    var digest: [32]u8 = undefined;
    Blake3.hash(name, &digest, .{});
    return std.mem.readInt(u64, digest[0..8], .little);
}

fn assignShards(parsed: *ParsedModule, num_shards: usize) ![]usize {
    const allocator = parsed.allocator;
    const shard_weights = try allocator.alloc(usize, num_shards);
    @memset(shard_weights, 0);

    var name_counts: std.StringHashMapUnmanaged(u32) = .empty;
    for (parsed.globals.items) |*g| {
        const name = parsed.getName(g);
        if (name.len > 0) {
            const gop = try name_counts.getOrPut(allocator, name);
            if (!gop.found_existing) gop.value_ptr.* = 0;
            gop.value_ptr.* += 1;
        }
    }

    const HeavyFn = struct {
        entry_idx: usize,
        size: usize,
        name: []const u8,
    };
    var defs: std.ArrayListUnmanaged(HeavyFn) = .empty;
    for (parsed.globals.items, 0..) |*g, idx| {
        if (g.kind == .function and g.is_defined) {
            const sz = parsed.func_blocks.items[g.func_block_idx.?].payload.len;
            try defs.append(allocator, .{ .entry_idx = idx, .size = sz, .name = parsed.getName(g) });
        }
    }

    std.mem.sort(HeavyFn, defs.items, {}, struct {
        fn lessThan(_: void, a: HeavyFn, b: HeavyFn) bool {
            if (a.size != b.size) return a.size > b.size;
            return std.mem.lessThan(u8, a.name, b.name);
        }
    }.lessThan);

    const heavy_limit = @min(defs.items.len, num_shards * 4);
    for (defs.items[0..heavy_limit]) |hf| {
        var best_shard: usize = 0;
        var best_weight: usize = shard_weights[0];
        for (1..num_shards) |s| {
            if (shard_weights[s] < best_weight) {
                best_weight = shard_weights[s];
                best_shard = s;
            }
        }
        parsed.globals.items[hf.entry_idx].owner = best_shard;
        shard_weights[best_shard] += hf.size;
    }
    for (defs.items[heavy_limit..]) |hf| {
        const s: usize = @intCast(hashName(hf.name) % num_shards);
        parsed.globals.items[hf.entry_idx].owner = s;
        shard_weights[s] += hf.size;
    }

    for (parsed.globals.items) |*g| {
        const linkage = g.ops[GlobalVarOp.LINKAGE];
        if (g.kind == .variable) {
            if (g.is_appending) {
                g.owner = 0;
                const dummy = try std.fmt.allocPrint(allocator, "__zig_split_appending_{d}", .{g.value_id});
                const loc = try parsed.appendExtraName(dummy);
                try parsed.appending_dummy_names.put(allocator, g.value_id, .{ .off = loc.off, .len = loc.len });
            } else if (g.is_defined) {
                const name = parsed.getName(g);
                g.owner = @intCast(hashName(name) % num_shards);
            }
        }

        if (g.kind == .variable and g.ops.len > GlobalVarOp.COMDAT and g.ops[GlobalVarOp.COMDAT] != 0) {
            g.owner = @intCast(g.ops[GlobalVarOp.COMDAT] % num_shards);
        } else if (g.kind == .function and g.ops.len > FunctionOp.COMDAT and g.ops[FunctionOp.COMDAT] != 0) {
            g.owner = @intCast(g.ops[FunctionOp.COMDAT] % num_shards);
        }

        if (g.is_defined and !g.is_appending and (linkage == Linkage.INTERNAL or linkage == Linkage.PRIVATE)) {
            g.promoted = true;
            const name = parsed.getName(g);
            const dup = if (name.len > 0) (name_counts.get(name) orelse 0) > 1 else true;
            if (dup) {
                const unique = try std.fmt.allocPrint(allocator, "__zig_split_u{d}_{s}", .{ g.value_id, name });
                const loc = try parsed.appendExtraName(unique);
                g.renamed_off = loc.off;
                g.renamed_len = loc.len;
            }
        }
    }

    if (parsed.has_blockaddress) {
        for (parsed.globals.items) |*g| {
            if (g.kind == .variable and g.is_defined and !g.is_appending) {
                const init_vid: u32 = @intCast(g.ops[GlobalVarOp.INIT_ID] - 1);
                if (parsed.const_blockaddr_fn.get(init_vid)) |fn_vid| {
                    if (fn_vid < parsed.globals.items.len) {
                        g.owner = parsed.globals.items[fn_vid].owner;
                    }
                }
            }
        }
    }
    for (parsed.globals.items) |*g| {
        if (g.kind == .alias) {
            const aliasee_id: usize = @intCast(g.ops[AliasOp.ALIASEE]);
            if (aliasee_id < parsed.globals.items.len) {
                const target = &parsed.globals.items[aliasee_id];
                g.owner = target.owner;
                g.alias_is_func = (target.kind == .function);
            } else {
                g.owner = 0;
            }
        }
    }

    return shard_weights;
}

fn emitShard(parsed: *const ParsedModule, shard_idx: usize, allocator: Allocator) ![]u8 {
    var w = BitWriter{ .allocator = allocator };
    errdefer w.deinit();

    try w.words.append(allocator, MAGIC);
    const top_al: u6 = 2;

    for (parsed.top_before_module.items) |sb| {
        try w.writeRawSubblock(top_al, sb.id, sb.abbrev_len, sb.payload);
    }

    const mod_al: u6 = 4;
    const mod_len_idx = try w.enterSubblock(top_al, BlockId.MODULE, mod_al);

    var scratch_ops: [24]u64 = undefined;

    for (parsed.module_items.items) |item| {
        switch (item) {
            .other_record => |rec| {
                if (rec.code == ModuleCode.ASM and shard_idx != 0) continue;
                try w.writeUnabbrevRecord(mod_al, rec.code, rec.ops);
            },
            .raw_subblock => |sb| {
                try w.writeRawSubblock(mod_al, sb.id, sb.abbrev_len, sb.payload);
            },
            .constants_block => |sb| {
                if (!parsed.has_blockaddress) {
                    try w.writeRawSubblock(mod_al, sb.id, sb.abbrev_len, sb.payload);
                } else {
                    const cb_al: u6 = 4;
                    const cb_len_idx = try w.enterSubblock(mod_al, BlockId.CONSTANTS, cb_al);
                    for (parsed.constants_records.items) |rec| {
                        if (rec.code == ConstantsCode.BLOCKADDRESS and rec.ops.len >= 2) {
                            const fn_vid: usize = @intCast(rec.ops[1]);
                            if (fn_vid < parsed.globals.items.len and parsed.globals.items[fn_vid].owner != shard_idx) {
                                try w.writeUnabbrevRecord(cb_al, ConstantsCode.NULL, &.{});
                                continue;
                            }
                        }
                        try w.writeUnabbrevRecord(cb_al, rec.code, rec.ops);
                    }
                    try w.endSubblock(cb_al, cb_len_idx);
                }
            },
            .global_entry => |g_idx| {
                const g = &parsed.globals.items[g_idx];
                const is_owner = (g.owner == shard_idx);
                switch (g.kind) {
                    .variable => {
                        const n = g.ops.len;
                        @memcpy(scratch_ops[0..n], g.ops);
                        if (g.is_appending and !is_owner) {
                            const dummy = parsed.appending_dummy_names.get(g.value_id).?;
                            scratch_ops[GlobalVarOp.STRTAB_OFFSET] = dummy.off;
                            scratch_ops[GlobalVarOp.STRTAB_SIZE] = dummy.len;
                            scratch_ops[GlobalVarOp.INIT_ID] = 0;
                            scratch_ops[GlobalVarOp.LINKAGE] = Linkage.EXTERNAL;
                            if (n > GlobalVarOp.VISIBILITY) scratch_ops[GlobalVarOp.VISIBILITY] = Visibility.HIDDEN;
                            if (n > GlobalVarOp.PREEMPTION) scratch_ops[GlobalVarOp.PREEMPTION] = Preemption.DSO_LOCAL;
                        } else {
                            if (g.renamed_off) |ro| {
                                scratch_ops[GlobalVarOp.STRTAB_OFFSET] = ro;
                                scratch_ops[GlobalVarOp.STRTAB_SIZE] = g.renamed_len.?;
                            }
                            if (g.promoted) {
                                scratch_ops[GlobalVarOp.LINKAGE] = Linkage.EXTERNAL;
                                if (n > GlobalVarOp.VISIBILITY) scratch_ops[GlobalVarOp.VISIBILITY] = Visibility.HIDDEN;
                                if (n > GlobalVarOp.PREEMPTION) scratch_ops[GlobalVarOp.PREEMPTION] = Preemption.DSO_LOCAL;
                            }
                            if (g.is_defined and !is_owner) {
                                scratch_ops[GlobalVarOp.INIT_ID] = 0;
                                if (scratch_ops[GlobalVarOp.LINKAGE] != Linkage.EXTERNAL) {
                                    scratch_ops[GlobalVarOp.LINKAGE] = Linkage.EXTERNAL;
                                }
                            }
                        }
                        try w.writeUnabbrevRecord(mod_al, ModuleCode.GLOBALVAR, scratch_ops[0..n]);
                    },
                    .function => {
                        const n = g.ops.len;
                        @memcpy(scratch_ops[0..n], g.ops);
                        if (g.renamed_off) |ro| {
                            scratch_ops[FunctionOp.STRTAB_OFFSET] = ro;
                            scratch_ops[FunctionOp.STRTAB_SIZE] = g.renamed_len.?;
                        }
                        if (g.promoted) {
                            scratch_ops[FunctionOp.LINKAGE] = Linkage.EXTERNAL;
                            if (n > FunctionOp.VISIBILITY) scratch_ops[FunctionOp.VISIBILITY] = Visibility.HIDDEN;
                            if (n > FunctionOp.PREEMPTION) scratch_ops[FunctionOp.PREEMPTION] = Preemption.DSO_LOCAL;
                        }
                        if (g.is_defined and !is_owner) {
                            scratch_ops[FunctionOp.IS_PROTO] = 1;
                            scratch_ops[FunctionOp.LINKAGE] = Linkage.EXTERNAL;
                        }
                        try w.writeUnabbrevRecord(mod_al, ModuleCode.FUNCTION, scratch_ops[0..n]);
                    },
                    .alias => {
                        if (is_owner) {
                            const n = g.ops.len;
                            @memcpy(scratch_ops[0..n], g.ops);
                            if (g.renamed_off) |ro| {
                                scratch_ops[AliasOp.STRTAB_OFFSET] = ro;
                                scratch_ops[AliasOp.STRTAB_SIZE] = g.renamed_len.?;
                            }
                            if (g.promoted) {
                                scratch_ops[AliasOp.LINKAGE] = Linkage.EXTERNAL;
                                if (n > AliasOp.VISIBILITY) scratch_ops[AliasOp.VISIBILITY] = Visibility.HIDDEN;
                                if (n > AliasOp.PREEMPTION) scratch_ops[AliasOp.PREEMPTION] = Preemption.DSO_LOCAL;
                            }
                            try w.writeUnabbrevRecord(mod_al, ModuleCode.ALIAS, scratch_ops[0..n]);
                        } else if (g.alias_is_func) {
                            const name_off = g.renamed_off orelse g.ops[AliasOp.STRTAB_OFFSET];
                            const name_len = g.renamed_len orelse g.ops[AliasOp.STRTAB_SIZE];
                            const vis: u64 = if (g.promoted) Visibility.HIDDEN else g.ops[AliasOp.VISIBILITY];
                            const fn_ops = [_]u64{
                                name_off, name_len, g.ops[AliasOp.TYPE], 0, 1, Linkage.EXTERNAL,
                                0, 0, 0, vis, 0, g.ops[AliasOp.UNNAMED_ADDR], 0, g.ops[AliasOp.DLL_STORAGE], 0, 0, 0, Preemption.DSO_LOCAL, g.alias_addr_space,
                            };
                            try w.writeUnabbrevRecord(mod_al, ModuleCode.FUNCTION, &fn_ops);
                        } else {
                            const name_off = g.renamed_off orelse g.ops[AliasOp.STRTAB_OFFSET];
                            const name_len = g.renamed_len orelse g.ops[AliasOp.STRTAB_SIZE];
                            const vis: u64 = if (g.promoted) Visibility.HIDDEN else g.ops[AliasOp.VISIBILITY];
                            const isconst_flags: u64 = 0b10 | (g.alias_addr_space << 2);
                            const var_ops = [_]u64{
                                name_off, name_len, g.ops[AliasOp.TYPE], isconst_flags, 0, Linkage.EXTERNAL,
                                0, 0, vis, g.ops[AliasOp.THREAD_LOCAL], g.ops[AliasOp.UNNAMED_ADDR], 0, g.ops[AliasOp.DLL_STORAGE], 0, 0, Preemption.DSO_LOCAL,
                            };
                            try w.writeUnabbrevRecord(mod_al, ModuleCode.GLOBALVAR, &var_ops);
                        }
                    },
                }
            },
            .metadata_block => {
                const md_al: u6 = 4;
                const md_len_idx = try w.enterSubblock(mod_al, BlockId.METADATA, md_al);
                try w.defineBlobAbbrev(md_al, MetadataCode.STRINGS, 2);

                for (parsed.metadata_items.items) |md_item| {
                    switch (md_item) {
                        .subblock => |sb| try w.writeRawSubblock(md_al, sb.id, sb.abbrev_len, sb.payload),
                        .record => |rec| {
                            if (rec.code == MetadataCode.GLOBAL_DECL_ATTACHMENT and rec.ops.len >= 1) {
                                const vid: usize = @intCast(rec.ops[0]);
                                if (vid < parsed.globals.items.len) {
                                    const g = &parsed.globals.items[vid];
                                    if (g.kind == .variable and g.is_defined and g.owner != shard_idx) {
                                        // Externalized GlobalVariable declarations cannot carry !dbg attachments.
                                        continue;
                                    }
                                }
                            }
                            if (rec.code == MetadataCode.STRINGS and rec.blob != null and rec.ops.len == 2) {
                                try w.writeBits(BuiltinAbbrev.FIRST_APPLICATION, md_al);
                                try w.writeVbr(rec.ops[0], 6);
                                try w.writeVbr(rec.ops[1], 6);
                                try w.writeBlob(rec.blob.?);
                            } else {
                                try w.writeUnabbrevRecord(md_al, rec.code, rec.ops);
                            }
                        },
                    }
                }
                try w.endSubblock(md_al, md_len_idx);
            },
            .func_blocks_anchor => {
                for (parsed.globals.items) |*g| {
                    if (g.kind == .function and g.is_defined and g.owner == shard_idx) {
                        const fb = parsed.func_blocks.items[g.func_block_idx.?];
                        try w.writeRawSubblock(mod_al, BlockId.FUNCTION, fb.abbrev_len, fb.payload);
                    }
                }
            },
        }
    }

    try w.endSubblock(mod_al, mod_len_idx);

    for (parsed.top_after_module.items) |sb| {
        try w.writeRawSubblock(top_al, sb.id, sb.abbrev_len, sb.payload);
    }

    {
        const st_al: u6 = 4;
        const st_len_idx = try w.enterSubblock(top_al, BlockId.STRTAB, st_al);
        try w.defineBlobAbbrev(st_al, 1, 0);
        try w.writeBits(BuiltinAbbrev.FIRST_APPLICATION, st_al);
        if (parsed.extra_strtab.items.len == 0) {
            try w.writeBlob(parsed.strtab);
        } else {
            const combined = try allocator.alloc(u8, parsed.strtab.len + parsed.extra_strtab.items.len);
            defer allocator.free(combined);
            @memcpy(combined[0..parsed.strtab.len], parsed.strtab);
            @memcpy(combined[parsed.strtab.len..], parsed.extra_strtab.items);
            try w.writeBlob(combined);
        }
        try w.endSubblock(st_al, st_len_idx);
    }

    const out_bytes = try allocator.dupe(u8, w.asBytes());
    w.deinit();
    return out_bytes;
}

const WorkerCtx = struct {
    io: std.Io,
    parsed: *const ParsedModule,
    out_paths: []const []const u8,
    next_shard: std.atomic.Value(usize),
    err_flag: std.atomic.Value(bool),

    fn run(ctx: *WorkerCtx) void {
        while (true) {
            const s = ctx.next_shard.fetchAdd(1, .monotonic);
            if (s >= ctx.out_paths.len) return;
            var arena = std.heap.ArenaAllocator.init(std.heap.smp_allocator);
            defer arena.deinit();
            const bytes = emitShard(ctx.parsed, s, arena.allocator()) catch {
                ctx.err_flag.store(true, .release);
                return;
            };
            std.Io.Dir.cwd().writeFile(ctx.io, .{
                .sub_path = ctx.out_paths[s],
                .data = bytes,
            }) catch {
                ctx.err_flag.store(true, .release);
                return;
            };
        }
    }
};

pub fn main(init: std.process.Init) !void {
    const arena = init.arena.allocator();
    const args = try init.minimal.args.toSlice(arena);

    var show_stats = false;
    var pos: std.ArrayListUnmanaged([]const u8) = .empty;
    for (args[1..]) |a| {
        if (std.mem.eql(u8, a, "--stats")) {
            show_stats = true;
        } else {
            try pos.append(arena, a);
        }
    }

    if (pos.items.len < 2) {
        std.debug.print("Usage: bc_split [--stats] <input.bc> <out_0.bc> [out_1.bc ...]\n", .{});
        std.process.exit(2);
    }

    const in_path = pos.items[0];
    const out_paths = pos.items[1..];
    const num_shards = out_paths.len;

    const input_bytes = try std.Io.Dir.cwd().readFileAlloc(init.io, in_path, arena, .unlimited);

    if (num_shards == 1) {
        try std.Io.Dir.cwd().writeFile(init.io, .{ .sub_path = out_paths[0], .data = input_bytes });
        return;
    }

    var parsed = try parseModule(input_bytes, arena);
    const weights = try assignShards(&parsed, num_shards);

    var ctx = WorkerCtx{
        .io = init.io,
        .parsed = &parsed,
        .out_paths = out_paths,
        .next_shard = std.atomic.Value(usize).init(0),
        .err_flag = std.atomic.Value(bool).init(false),
    };

    const max_threads = @min(num_shards, 8);
    var threads: [8]?std.Thread = @splat(null);
    for (1..max_threads) |t| {
        threads[t] = try std.Thread.spawn(.{}, WorkerCtx.run, .{&ctx});
    }
    WorkerCtx.run(&ctx);
    for (1..max_threads) |t| {
        if (threads[t]) |th| th.join();
    }

    if (ctx.err_flag.load(.acquire)) return error.ShardEmitFailed;

    if (show_stats) {
        var min_w: usize = std.math.maxInt(usize);
        var max_w: usize = 0;
        var sum_w: usize = 0;
        for (weights) |w| {
            min_w = @min(min_w, w);
            max_w = @max(max_w, w);
            sum_w += w;
        }
        std.debug.print(
            "bc_split: {d} globals, {d} defined fns -> {d} shards (fn bytes min={d} max={d} sum={d})\n",
            .{ parsed.globals.items.len, parsed.func_blocks.items.len, num_shards, min_w, max_w, sum_w },
        );
    }
}

test "BitWriter/BitReader VBR and word-aligned raw subblock roundtrip" {
    const gpa = std.testing.allocator;
    var w = BitWriter{ .allocator = gpa };
    defer w.deinit();

    try w.words.append(gpa, MAGIC);
    const sub_payload = [_]u8{ 0x11, 0x22, 0x33, 0x44, 0xaa, 0xbb, 0xcc, 0xdd };
    try w.writeRawSubblock(2, BlockId.IDENTIFICATION, 4, &sub_payload);
    try w.writeBits(BuiltinAbbrev.END_BLOCK, 2);
    try w.alignTo32();

    var r = BitReader{ .data = w.asBytes(), .bit_pos = 32 };
    try std.testing.expectEqual(@as(u64, BuiltinAbbrev.ENTER_SUBBLOCK), try r.readBits(2));
    try std.testing.expectEqual(@as(u64, BlockId.IDENTIFICATION), try r.readVbr(8));
    try std.testing.expectEqual(@as(u64, 4), try r.readVbr(4));
    r.alignTo32();
    try std.testing.expectEqual(@as(u64, 2), try r.readBits(32));
    const start = r.bit_pos >> 3;
    try std.testing.expectEqualSlices(u8, &sub_payload, r.data[start .. start + 8]);
}

test "hashName is deterministic across calls" {
    const a = hashName("snabb.vm.eval");
    const b = hashName("snabb.vm.eval");
    const c = hashName("snabb.vm.apply");
    try std.testing.expectEqual(a, b);
    try std.testing.expect(a != c);
}
