//! Pure-Zig Kitty Graphics Protocol (APC `G<k=v,...>;<base64>`) parser,
//! pure-Zig PNG decoder (via `std.compress.flate`), sealed RGBA memfd builder,
//! and per-pane image/placement state for `kaj` -> `segel` SGTG v2 GPU rendering.
const std = @import("std");
const linux = std.os.linux;
const sgtg2 = @import("sgtg2");
const segel_ipc = @import("segel_ipc.zig");

pub const F_SEAL_WRITE: usize = 0x0008;
pub const MAX_IMAGES_STORED: usize = 32;
pub const MAX_PLACEMENTS: usize = sgtg2.MAX_IMAGES;
pub const MAX_PENDING_OPS: usize = 32;
pub const MAX_IMAGE_DIM: u32 = 4096;
pub const MAX_IMAGE_BYTES: usize = 16 * 1024 * 1024;
pub const MAX_APC_BYTES: usize = 24 * 1024 * 1024;

pub const KittyParams = struct {
    action: u8 = 'T', // 't'=transmit, 'T'=transmit+display, 'p'=place, 'd'=delete, 'q'=query
    fmt: u32 = 32, // 32=RGBA, 24=RGB, 100=PNG
    width: u32 = 0, // s=
    height: u32 = 0, // v=
    image_id: u32 = 0, // i=
    placement_id: u32 = 0, // p=
    more: u8 = 0, // m=0|1
    cols: u32 = 0, // c=
    rows: u32 = 0, // r=
    src_x: u32 = 0, // x=
    src_y: u32 = 0, // y=
    src_w: u32 = 0, // w=
    src_h: u32 = 0, // h=
    z_index: i32 = 0, // z=
    cursor_policy: u8 = 0, // C=0|1
    quiet: u8 = 0, // q=0|1|2
    delete_sel: u8 = 'a', // d=
    medium: u8 = 'd', // t=
    has_action: bool = false,
};

pub const KittyImage = struct {
    used: bool = false,
    id: u32 = 0,
    width: u32 = 0,
    height: u32 = 0,
};

pub const KittyPlacement = struct {
    used: bool = false,
    image_id: u32 = 0,
    placement_id: u32 = 0,
    col: u16 = 0,
    row: u16 = 0,
    cols: u16 = 0,
    rows: u16 = 0,
    src_x: u32 = 0,
    src_y: u32 = 0,
    src_w: u32 = 0,
    src_h: u32 = 0,
    z_index: i32 = 0,
};

pub const PendingUpload = struct {
    image_id: u32,
    width: u32,
    height: u32,
    stride: u32,
    fd: i32,
};

pub const ProcessResult = struct {
    dirty: bool = false,
    reply_buf: [96]u8 = @splat(0),
    reply_len: usize = 0,
    advance_rows: u16 = 0,
    advance_cols: u16 = 0,

    pub fn reply(self: *const ProcessResult) []const u8 {
        return self.reply_buf[0..self.reply_len];
    }
};

pub const DecodedImage = struct {
    width: u32,
    height: u32,
    rgba: []u8,
};

pub fn parseParams(ctrl: []const u8) KittyParams {
    var p: KittyParams = .{};
    var it = std.mem.splitScalar(u8, ctrl, ',');
    while (it.next()) |kv| {
        const eq = std.mem.indexOfScalar(u8, kv, '=') orelse continue;
        const k = kv[0..eq];
        const v = kv[eq + 1 ..];
        if (k.len != 1 or v.len == 0) continue;
        switch (k[0]) {
            'a' => {
                p.action = v[0];
                p.has_action = true;
            },
            'f' => p.fmt = std.fmt.parseInt(u32, v, 10) catch p.fmt,
            's' => p.width = std.fmt.parseInt(u32, v, 10) catch 0,
            'v' => p.height = std.fmt.parseInt(u32, v, 10) catch 0,
            'i' => p.image_id = std.fmt.parseInt(u32, v, 10) catch 0,
            'p' => p.placement_id = std.fmt.parseInt(u32, v, 10) catch 0,
            'm' => p.more = std.fmt.parseInt(u8, v, 10) catch 0,
            'c' => p.cols = std.fmt.parseInt(u32, v, 10) catch 0,
            'r' => p.rows = std.fmt.parseInt(u32, v, 10) catch 0,
            'x' => p.src_x = std.fmt.parseInt(u32, v, 10) catch 0,
            'y' => p.src_y = std.fmt.parseInt(u32, v, 10) catch 0,
            'w' => p.src_w = std.fmt.parseInt(u32, v, 10) catch 0,
            'h' => p.src_h = std.fmt.parseInt(u32, v, 10) catch 0,
            'z' => p.z_index = std.fmt.parseInt(i32, v, 10) catch 0,
            'C' => p.cursor_policy = std.fmt.parseInt(u8, v, 10) catch 0,
            'q' => p.quiet = std.fmt.parseInt(u8, v, 10) catch 0,
            'd' => p.delete_sel = v[0],
            't' => p.medium = v[0],
            else => {},
        }
    }
    return p;
}

fn paethPredictor(a: u8, b: u8, c: u8) u8 {
    const ai: i32 = a;
    const bi: i32 = b;
    const ci: i32 = c;
    const p = ai + bi - ci;
    const pa = @abs(p - ai);
    const pb = @abs(p - bi);
    const pc = @abs(p - ci);
    if (pa <= pb and pa <= pc) return a;
    if (pb <= pc) return b;
    return c;
}

/// Pure-Zig PNG decoder supporting 8-bit grayscale (0), RGB (2), indexed PLTE (3),
/// grayscale+alpha (4), and RGBA (6), non-interlaced, using `std.compress.flate`.
pub fn decodePng(gpa: std.mem.Allocator, png: []const u8) !DecodedImage {
    const sig = [_]u8{ 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n' };
    if (png.len < 8 or !std.mem.eql(u8, png[0..8], &sig)) return error.InvalidPng;

    var pos: usize = 8;
    var width: u32 = 0;
    var height: u32 = 0;
    var bit_depth: u8 = 0;
    var color_type: u8 = 0;
    var got_ihdr = false;

    var plte: [256][3]u8 = @splat(.{ 0, 0, 0 });
    var plte_len: usize = 0;
    var trns: [256]u8 = @splat(0xFF);

    var idat: std.ArrayListUnmanaged(u8) = .empty;
    defer idat.deinit(gpa);

    while (pos + 12 <= png.len) {
        const chunk_len = std.mem.readInt(u32, png[pos..][0..4], .big);
        const chunk_type = png[pos + 4 .. pos + 8];
        pos += 8;
        if (@as(u64, pos) + @as(u64, chunk_len) + 4 > png.len) return error.InvalidPng;
        const data = png[pos .. pos + chunk_len];
        pos += chunk_len + 4; // skip CRC32

        if (std.mem.eql(u8, chunk_type, "IHDR")) {
            if (data.len < 13) return error.InvalidPng;
            width = std.mem.readInt(u32, data[0..4], .big);
            height = std.mem.readInt(u32, data[4..8], .big);
            bit_depth = data[8];
            color_type = data[9];
            const comp = data[10];
            const filt = data[11];
            const interlace = data[12];
            if (width == 0 or height == 0 or width > MAX_IMAGE_DIM or height > MAX_IMAGE_DIM) return error.InvalidPng;
            if (bit_depth != 8 or comp != 0 or filt != 0 or interlace != 0) return error.UnsupportedPng;
            if (@as(u64, width) * @as(u64, height) * 4 > MAX_IMAGE_BYTES) return error.ImageTooLarge;
            got_ihdr = true;
        } else if (std.mem.eql(u8, chunk_type, "PLTE")) {
            plte_len = @min(data.len / 3, 256);
            for (0..plte_len) |i| {
                plte[i] = .{ data[i * 3], data[i * 3 + 1], data[i * 3 + 2] };
            }
        } else if (std.mem.eql(u8, chunk_type, "tRNS")) {
            const n = @min(data.len, 256);
            @memcpy(trns[0..n], data[0..n]);
        } else if (std.mem.eql(u8, chunk_type, "IDAT")) {
            if (idat.items.len + data.len > MAX_IMAGE_BYTES) return error.ImageTooLarge;
            try idat.appendSlice(gpa, data);
        } else if (std.mem.eql(u8, chunk_type, "IEND")) {
            break;
        }
    }

    if (!got_ihdr or idat.items.len == 0) return error.InvalidPng;

    const bpp: usize = switch (color_type) {
        0, 3 => 1,
        4 => 2,
        2 => 3,
        6 => 4,
        else => return error.UnsupportedPng,
    };

    const stride: usize = @as(usize, width) * bpp;
    const expected_raw: usize = @as(usize, height) * (1 + stride);
    if (expected_raw > MAX_IMAGE_BYTES + @as(usize, height)) return error.ImageTooLarge;

    const window = try gpa.alloc(u8, std.compress.flate.max_window_len);
    defer gpa.free(window);
    var in_reader: std.Io.Reader = .fixed(idat.items);
    var decomp: std.compress.flate.Decompress = .init(&in_reader, .zlib, window);
    const raw = decomp.reader.allocRemaining(gpa, .limited(expected_raw + 64)) catch return error.InvalidPng;
    defer gpa.free(raw);
    if (raw.len < expected_raw) return error.InvalidPng;

    const prev_row = try gpa.alloc(u8, stride);
    defer gpa.free(prev_row);
    @memset(prev_row, 0);
    const cur_row = try gpa.alloc(u8, stride);
    defer gpa.free(cur_row);

    const rgba = try gpa.alloc(u8, @as(usize, width) * @as(usize, height) * 4);
    errdefer gpa.free(rgba);

    for (0..height) |y| {
        const src_off = y * (1 + stride);
        const filt = raw[src_off];
        const scan = raw[src_off + 1 .. src_off + 1 + stride];
        for (0..stride) |i| {
            const x_val = scan[i];
            const a: u8 = if (i >= bpp) cur_row[i - bpp] else 0;
            const b: u8 = prev_row[i];
            const c: u8 = if (i >= bpp) prev_row[i - bpp] else 0;
            cur_row[i] = switch (filt) {
                0 => x_val,
                1 => x_val +% a,
                2 => x_val +% b,
                3 => x_val +% @as(u8, @intCast((@as(u16, a) + @as(u16, b)) >> 1)),
                4 => x_val +% paethPredictor(a, b, c),
                else => return error.InvalidPng,
            };
        }
        @memcpy(prev_row, cur_row);

        const dst_row = y * @as(usize, width) * 4;
        for (0..width) |x| {
            const d = dst_row + x * 4;
            switch (color_type) {
                0 => { // Grayscale
                    const g = cur_row[x];
                    rgba[d] = g;
                    rgba[d + 1] = g;
                    rgba[d + 2] = g;
                    rgba[d + 3] = 0xFF;
                },
                2 => { // RGB
                    rgba[d] = cur_row[x * 3];
                    rgba[d + 1] = cur_row[x * 3 + 1];
                    rgba[d + 2] = cur_row[x * 3 + 2];
                    rgba[d + 3] = 0xFF;
                },
                3 => { // Indexed PLTE
                    const idx = cur_row[x];
                    const rgb = if (idx < plte_len) plte[idx] else [3]u8{ 0, 0, 0 };
                    rgba[d] = rgb[0];
                    rgba[d + 1] = rgb[1];
                    rgba[d + 2] = rgb[2];
                    rgba[d + 3] = trns[idx];
                },
                4 => { // Grayscale + Alpha
                    const g = cur_row[x * 2];
                    rgba[d] = g;
                    rgba[d + 1] = g;
                    rgba[d + 2] = g;
                    rgba[d + 3] = cur_row[x * 2 + 1];
                },
                6 => { // RGBA
                    @memcpy(rgba[d .. d + 4], cur_row[x * 4 .. x * 4 + 4]);
                },
                else => return error.UnsupportedPng,
            }
        }
    }

    return .{ .width = width, .height = height, .rgba = rgba };
}

pub fn createSealedRgbaMemfd(rgba: []const u8) !i32 {
    const fd_rc = linux.syscall2(.memfd_create, @intFromPtr("kaj-kitty-img"), sgtg2.MFD_CLOEXEC | sgtg2.MFD_ALLOW_SEALING);
    if (@as(isize, @bitCast(fd_rc)) < 0) return error.MemfdFailed;
    const fd: i32 = @intCast(fd_rc);
    errdefer _ = linux.close(fd);

    var off: usize = 0;
    while (off < rgba.len) {
        const wrc = linux.write(fd, rgba[off..].ptr, rgba.len - off);
        const ws: isize = @bitCast(wrc);
        if (ws < 0) {
            if (linux.errno(wrc) == .INTR) continue;
            return error.WriteFailed;
        }
        if (ws == 0) return error.WriteFailed;
        off += @intCast(ws);
    }
    _ = linux.lseek(fd, 0, linux.SEEK.SET);

    const seals = sgtg2.F_SEAL_SHRINK | sgtg2.F_SEAL_GROW | F_SEAL_WRITE | sgtg2.F_SEAL_SEAL;
    const seal_rc = linux.syscall3(.fcntl, @bitCast(@as(isize, fd)), sgtg2.F_ADD_SEALS, seals);
    if (@as(isize, @bitCast(seal_rc)) < 0) return error.SealFailed;
    return fd;
}

pub const KittyGfxState = struct {
    apc_buf: std.ArrayListUnmanaged(u8) = .empty,
    apc_ignore: bool = false,

    chunk_active: bool = false,
    chunk_params: KittyParams = .{},
    chunk_b64: std.ArrayListUnmanaged(u8) = .empty,

    next_auto_id: u32 = 1,
    images: [MAX_IMAGES_STORED]KittyImage = @splat(.{}),
    placements: [MAX_PLACEMENTS]KittyPlacement = @splat(.{}),

    pending_uploads: [MAX_PENDING_OPS]PendingUpload = undefined,
    pending_upload_count: usize = 0,
    pending_drops: [MAX_PENDING_OPS]u32 = @splat(0),
    pending_drop_count: usize = 0,

    pub fn deinit(self: *KittyGfxState, gpa: std.mem.Allocator) void {
        self.apc_buf.deinit(gpa);
        self.chunk_b64.deinit(gpa);
        for (self.pending_uploads[0..self.pending_upload_count]) |u| {
            if (u.fd >= 0) _ = linux.close(u.fd);
        }
        self.pending_upload_count = 0;
        self.pending_drop_count = 0;
    }

    pub fn reset(self: *KittyGfxState) void {
        self.apc_buf.clearRetainingCapacity();
        self.apc_ignore = false;
        self.chunk_active = false;
        self.chunk_b64.clearRetainingCapacity();
        for (self.pending_uploads[0..self.pending_upload_count]) |u| {
            if (u.fd >= 0) _ = linux.close(u.fd);
        }
        self.pending_upload_count = 0;
        for (&self.images) |*im| {
            if (im.used) {
                self.queueDrop(im.id);
                im.* = .{};
            }
        }
        self.placements = @splat(.{});
    }

    pub fn apcStart(self: *KittyGfxState) void {
        self.apc_buf.clearRetainingCapacity();
        self.apc_ignore = false;
    }

    pub fn apcPut(self: *KittyGfxState, gpa: std.mem.Allocator, b: u8) void {
        if (self.apc_ignore) return;
        if (self.apc_buf.items.len == 0 and b != 'G') {
            self.apc_ignore = true;
            return;
        }
        if (self.apc_buf.items.len >= MAX_APC_BYTES) {
            self.apc_ignore = true;
            return;
        }
        self.apc_buf.append(gpa, b) catch {
            self.apc_ignore = true;
        };
    }

    fn findImage(self: *KittyGfxState, id: u32) ?*KittyImage {
        if (id == 0) return null;
        for (&self.images) |*im| if (im.used and im.id == id) return im;
        return null;
    }

    fn findImageConst(self: *const KittyGfxState, id: u32) ?*const KittyImage {
        if (id == 0) return null;
        for (&self.images) |*im| if (im.used and im.id == id) return im;
        return null;
    }

    fn allocImageSlot(self: *KittyGfxState, id: u32) *KittyImage {
        if (self.findImage(id)) |ex| return ex;
        for (&self.images) |*im| {
            if (!im.used) return im;
        }
        // Evict oldest slot 0
        self.queueDrop(self.images[0].id);
        self.removePlacementsForImage(self.images[0].id);
        self.images[0] = .{};
        return &self.images[0];
    }

    fn removePlacementsForImage(self: *KittyGfxState, image_id: u32) void {
        for (&self.placements) |*pl| {
            if (pl.used and pl.image_id == image_id) pl.* = .{};
        }
    }

    fn queueUpload(self: *KittyGfxState, u: PendingUpload) void {
        if (self.pending_upload_count >= MAX_PENDING_OPS) {
            // Close oldest queued fd if full
            if (self.pending_uploads[0].fd >= 0) _ = linux.close(self.pending_uploads[0].fd);
            std.mem.copyForwards(PendingUpload, self.pending_uploads[0 .. MAX_PENDING_OPS - 1], self.pending_uploads[1..MAX_PENDING_OPS]);
            self.pending_upload_count = MAX_PENDING_OPS - 1;
        }
        self.pending_uploads[self.pending_upload_count] = u;
        self.pending_upload_count += 1;
    }

    fn queueDrop(self: *KittyGfxState, image_id: u32) void {
        if (image_id == 0) return;
        if (self.pending_drop_count < MAX_PENDING_OPS) {
            self.pending_drops[self.pending_drop_count] = image_id;
            self.pending_drop_count += 1;
        }
    }

    fn formatReply(res: *ProcessResult, id: u32, pid: u32, ok: bool, err_msg: []const u8, quiet: u8) void {
        if (ok and quiet >= 1) return;
        if (!ok and quiet >= 2) return;
        if (id == 0 and ok) return;
        const msg = if (ok)
            (if (pid > 0)
                std.fmt.bufPrint(&res.reply_buf, "\x1b_Gi={d},p={d};OK\x1b\\", .{ id, pid }) catch ""
            else
                std.fmt.bufPrint(&res.reply_buf, "\x1b_Gi={d};OK\x1b\\", .{id}) catch "")
        else
            (std.fmt.bufPrint(&res.reply_buf, "\x1b_Gi={d};EINVAL:{s}\x1b\\", .{ id, err_msg }) catch "");
        res.reply_len = msg.len;
    }

    fn decodeBase64Clean(gpa: std.mem.Allocator, b64_in: []const u8) ![]u8 {
        var clean: std.ArrayListUnmanaged(u8) = .empty;
        defer clean.deinit(gpa);
        try clean.ensureTotalCapacity(gpa, b64_in.len);
        for (b64_in) |ch| {
            if (ch == ' ' or ch == '\t' or ch == '\r' or ch == '\n') continue;
            try clean.append(gpa, ch);
        }
        if (clean.items.len == 0) return gpa.alloc(u8, 0);
        // Handle both padded and unpadded base64
        const unpadded_len = std.mem.trimEnd(u8, clean.items, "=").len;
        const dec_len = std.base64.standard_no_pad.Decoder.calcSizeForSlice(clean.items[0..unpadded_len]) catch return error.InvalidBase64;
        const out = try gpa.alloc(u8, dec_len);
        errdefer gpa.free(out);
        std.base64.standard_no_pad.Decoder.decode(out, clean.items[0..unpadded_len]) catch return error.InvalidBase64;
        return out;
    }

    fn decodePayloadToRgba(gpa: std.mem.Allocator, params: KittyParams, raw: []const u8) !DecodedImage {
        switch (params.fmt) {
            32 => {
                if (params.width == 0 or params.height == 0 or params.width > MAX_IMAGE_DIM or params.height > MAX_IMAGE_DIM) return error.InvalidDims;
                const need = @as(u64, params.width) * @as(u64, params.height) * 4;
                if (need > MAX_IMAGE_BYTES or raw.len < need) return error.InvalidPayload;
                const rgba = try gpa.alloc(u8, @intCast(need));
                @memcpy(rgba, raw[0..@intCast(need)]);
                return .{ .width = params.width, .height = params.height, .rgba = rgba };
            },
            24 => {
                if (params.width == 0 or params.height == 0 or params.width > MAX_IMAGE_DIM or params.height > MAX_IMAGE_DIM) return error.InvalidDims;
                const px_count = @as(u64, params.width) * @as(u64, params.height);
                if (px_count * 4 > MAX_IMAGE_BYTES or raw.len < px_count * 3) return error.InvalidPayload;
                const rgba = try gpa.alloc(u8, @intCast(px_count * 4));
                for (0..@as(usize, @intCast(px_count))) |i| {
                    rgba[i * 4] = raw[i * 3];
                    rgba[i * 4 + 1] = raw[i * 3 + 1];
                    rgba[i * 4 + 2] = raw[i * 3 + 2];
                    rgba[i * 4 + 3] = 0xFF;
                }
                return .{ .width = params.width, .height = params.height, .rgba = rgba };
            },
            100 => return decodePng(gpa, raw),
            else => return error.UnsupportedFormat,
        }
    }

    fn addPlacement(
        self: *KittyGfxState,
        image_id: u32,
        params: KittyParams,
        cur_col: u16,
        cur_row: u16,
        cell_w: u16,
        cell_h: u16,
        res: *ProcessResult,
    ) void {
        const im = self.findImageConst(image_id) orelse return;
        // Replace existing placement with same (image_id, placement_id) if placement_id > 0
        var target: ?*KittyPlacement = null;
        if (params.placement_id > 0) {
            for (&self.placements) |*pl| {
                if (pl.used and pl.image_id == image_id and pl.placement_id == params.placement_id) {
                    target = pl;
                    break;
                }
            }
        }
        if (target == null) {
            for (&self.placements) |*pl| {
                if (!pl.used) {
                    target = pl;
                    break;
                }
            }
        }
        const pl = target orelse blk: {
            // Overwrite oldest slot 0
            break :blk &self.placements[0];
        };
        pl.* = .{
            .used = true,
            .image_id = image_id,
            .placement_id = params.placement_id,
            .col = cur_col,
            .row = cur_row,
            .cols = @intCast(@min(params.cols, 65535)),
            .rows = @intCast(@min(params.rows, 65535)),
            .src_x = params.src_x,
            .src_y = params.src_y,
            .src_w = params.src_w,
            .src_h = params.src_h,
            .z_index = params.z_index,
        };
        res.dirty = true;
        if (params.cursor_policy == 0) {
            const cw: u32 = @max(cell_w, 1);
            const ch: u32 = @max(cell_h, 1);
            const eff_cols: u32 = if (params.cols > 0) params.cols else (im.width + cw - 1) / cw;
            const eff_rows: u32 = if (params.rows > 0) params.rows else (im.height + ch - 1) / ch;
            res.advance_cols = @intCast(@min(eff_cols, 1024));
            res.advance_rows = @intCast(@min(eff_rows, 512));
        }
    }

    pub fn handleApcEnd(
        self: *KittyGfxState,
        gpa: std.mem.Allocator,
        cur_col: u16,
        cur_row: u16,
        cell_w: u16,
        cell_h: u16,
    ) ProcessResult {
        var res: ProcessResult = .{};
        defer {
            self.apc_buf.clearRetainingCapacity();
            self.apc_ignore = false;
        }
        if (self.apc_ignore or self.apc_buf.items.len < 2 or self.apc_buf.items[0] != 'G') return res;

        const body = self.apc_buf.items[1..];
        const semi = std.mem.indexOfScalar(u8, body, ';');
        const ctrl = if (semi) |s| body[0..s] else body;
        const payload_b64 = if (semi) |s| body[s + 1 ..] else "";
        const params = parseParams(ctrl);

        // Handle chunked transmission (m=1 continues, m=0 finishes)
        if (params.more == 1) {
            if (!self.chunk_active) {
                self.chunk_active = true;
                self.chunk_params = params;
                self.chunk_b64.clearRetainingCapacity();
            }
            if (self.chunk_b64.items.len + payload_b64.len <= MAX_APC_BYTES) {
                self.chunk_b64.appendSlice(gpa, payload_b64) catch {};
            }
            return res;
        }

        var eff_params = params;
        var b64_slice: []const u8 = payload_b64;
        if (self.chunk_active) {
            if (self.chunk_b64.items.len + payload_b64.len <= MAX_APC_BYTES) {
                self.chunk_b64.appendSlice(gpa, payload_b64) catch {};
            }
            eff_params = self.chunk_params;
            eff_params.more = 0;
            b64_slice = self.chunk_b64.items;
            self.chunk_active = false;
        }
        defer self.chunk_b64.clearRetainingCapacity();

        switch (eff_params.action) {
            'q' => {
                // Query support: respond OK
                const id = if (eff_params.image_id != 0) eff_params.image_id else 1;
                formatReply(&res, id, eff_params.placement_id, true, "", eff_params.quiet);
                return res;
            },
            't', 'T' => {
                if (eff_params.medium != 'd') {
                    formatReply(&res, eff_params.image_id, eff_params.placement_id, false, "unsupported-medium", eff_params.quiet);
                    return res;
                }
                const raw = decodeBase64Clean(gpa, b64_slice) catch {
                    formatReply(&res, eff_params.image_id, eff_params.placement_id, false, "bad-base64", eff_params.quiet);
                    return res;
                };
                defer gpa.free(raw);

                const decoded = decodePayloadToRgba(gpa, eff_params, raw) catch {
                    formatReply(&res, eff_params.image_id, eff_params.placement_id, false, "bad-image", eff_params.quiet);
                    return res;
                };
                defer gpa.free(decoded.rgba);

                const memfd = createSealedRgbaMemfd(decoded.rgba) catch {
                    formatReply(&res, eff_params.image_id, eff_params.placement_id, false, "memfd-failed", eff_params.quiet);
                    return res;
                };

                const img_id: u32 = if (eff_params.image_id != 0) eff_params.image_id else blk: {
                    const aid = self.next_auto_id;
                    self.next_auto_id +%= 1;
                    if (self.next_auto_id == 0) self.next_auto_id = 1;
                    break :blk aid;
                };

                const slot = self.allocImageSlot(img_id);
                slot.* = .{
                    .used = true,
                    .id = img_id,
                    .width = decoded.width,
                    .height = decoded.height,
                };
                self.queueUpload(.{
                    .image_id = img_id,
                    .width = decoded.width,
                    .height = decoded.height,
                    .stride = decoded.width * 4,
                    .fd = memfd,
                });

                if (eff_params.action == 'T') {
                    self.addPlacement(img_id, eff_params, cur_col, cur_row, cell_w, cell_h, &res);
                }
                formatReply(&res, img_id, eff_params.placement_id, true, "", eff_params.quiet);
                return res;
            },
            'p' => {
                if (self.findImageConst(eff_params.image_id) == null) {
                    formatReply(&res, eff_params.image_id, eff_params.placement_id, false, "ENOENT", eff_params.quiet);
                    return res;
                }
                self.addPlacement(eff_params.image_id, eff_params, cur_col, cur_row, cell_w, cell_h, &res);
                formatReply(&res, eff_params.image_id, eff_params.placement_id, true, "", eff_params.quiet);
                return res;
            },
            'd' => {
                const free_imgs = (eff_params.delete_sel >= 'A' and eff_params.delete_sel <= 'Z');
                const sel_lo = if (free_imgs) eff_params.delete_sel + 32 else eff_params.delete_sel;
                switch (sel_lo) {
                    'a' => {
                        self.placements = @splat(.{});
                        if (free_imgs) {
                            for (&self.images) |*im| {
                                if (im.used) {
                                    self.queueDrop(im.id);
                                    im.* = .{};
                                }
                            }
                        }
                        res.dirty = true;
                    },
                    'i' => {
                        if (eff_params.image_id != 0) {
                            for (&self.placements) |*pl| {
                                if (pl.used and pl.image_id == eff_params.image_id and (eff_params.placement_id == 0 or pl.placement_id == eff_params.placement_id)) {
                                    pl.* = .{};
                                    res.dirty = true;
                                }
                            }
                            if (free_imgs) {
                                if (self.findImage(eff_params.image_id)) |im| {
                                    self.queueDrop(im.id);
                                    im.* = .{};
                                }
                            }
                        }
                    },
                    'c' => {
                        for (&self.placements) |*pl| {
                            if (pl.used and pl.col == cur_col and pl.row == cur_row) {
                                const iid = pl.image_id;
                                pl.* = .{};
                                res.dirty = true;
                                if (free_imgs) {
                                    if (self.findImage(iid)) |im| {
                                        self.queueDrop(im.id);
                                        im.* = .{};
                                    }
                                }
                            }
                        }
                    },
                    'p' => {
                        if (eff_params.placement_id != 0) {
                            for (&self.placements) |*pl| {
                                if (pl.used and pl.placement_id == eff_params.placement_id) {
                                    pl.* = .{};
                                    res.dirty = true;
                                }
                            }
                        }
                    },
                    else => {},
                }
                return res;
            },
            else => return res,
        }
    }

    /// Flush queued GPU image uploads and drops to `segel` and close transferred memfds.
    pub fn flushToSegel(self: *KittyGfxState, segel: *segel_ipc.SegelIpc, surface_id: u32) void {
        for (self.pending_uploads[0..self.pending_upload_count]) |u| {
            const payload: sgtg2.AttachImagePayload = .{
                .surface_id = surface_id,
                .image_id = u.image_id,
                .width = u.width,
                .height = u.height,
                .stride = u.stride,
                .fmt = @intFromEnum(sgtg2.ImagePixelFmt.rgba8888),
                .kind = @intFromEnum(sgtg2.ImageFdKind.memfd),
            };
            _ = segel.attachImage(payload, u.fd);
            if (u.fd >= 0) _ = linux.close(u.fd);
        }
        self.pending_upload_count = 0;

        for (self.pending_drops[0..self.pending_drop_count]) |img_id| {
            _ = segel.dropImage(.{
                .surface_id = surface_id,
                .image_id = img_id,
            });
        }
        self.pending_drop_count = 0;
    }

    /// Populate SGTG v2 `FrameSlot.images` from active Kitty placements.
    pub fn emitPlacements(
        self: *const KittyGfxState,
        slot: *sgtg2.FrameSlot,
        pad_x: u16,
        pad_y: u16,
        cell_w: u16,
        cell_h: u16,
        scroll_offset: usize,
    ) u32 {
        var count: u32 = 0;
        const cw: f32 = @floatFromInt(@max(cell_w, 1));
        const ch: f32 = @floatFromInt(@max(cell_h, 1));
        for (&self.placements) |*pl| {
            if (!pl.used or count >= sgtg2.MAX_IMAGES) continue;
            const im = self.findImageConst(pl.image_id) orelse continue;
            if (im.width == 0 or im.height == 0) continue;
            const dst_w: f32 = if (pl.cols > 0) @as(f32, @floatFromInt(pl.cols)) * cw else @floatFromInt(im.width);
            const dst_h: f32 = if (pl.rows > 0) @as(f32, @floatFromInt(pl.rows)) * ch else @floatFromInt(im.height);
            const iw_f: f32 = @floatFromInt(im.width);
            const ih_f: f32 = @floatFromInt(im.height);
            const src_u0: f32 = @min(@as(f32, @floatFromInt(pl.src_x)) / iw_f, 1.0);
            const src_v0: f32 = @min(@as(f32, @floatFromInt(pl.src_y)) / ih_f, 1.0);
            const src_u1: f32 = if (pl.src_w > 0) @min(@as(f32, @floatFromInt(pl.src_x + pl.src_w)) / iw_f, 1.0) else 1.0;
            const src_v1: f32 = if (pl.src_h > 0) @min(@as(f32, @floatFromInt(pl.src_y + pl.src_h)) / ih_f, 1.0) else 1.0;

            slot.images[count] = .{
                .image_id = pl.image_id,
                .layer = if (pl.z_index < 0) 1 else 2,
                .flags = sgtg2.IMG_APPLY_SCROLL,
                .z_index = pl.z_index,
                .dst_x = @as(f32, @floatFromInt(pad_x)) + @as(f32, @floatFromInt(pl.col)) * cw,
                .dst_y = @as(f32, @floatFromInt(pad_y)) + @as(f32, @floatFromInt(pl.row + scroll_offset)) * ch,
                .dst_w = dst_w,
                .dst_h = dst_h,
                .src_u0 = src_u0,
                .src_v0 = src_v0,
                .src_u1 = src_u1,
                .src_v1 = src_v1,
                .radius_px = 0,
                .opacity = 1.0,
                .tint_rgba = 0xFFFFFFFF,
            };
            count += 1;
        }
        return count;
    }
};
