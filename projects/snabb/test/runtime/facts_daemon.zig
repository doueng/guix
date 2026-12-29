const std = @import("std");
const posix = std.posix;
const sys = @import("sys");
const facts = @import("facts");
const wire = facts.wire;

const Writer = facts.store.StoreWriter;

fn append(w: *Writer, items: []const facts.store.InputDatom) !u64 {
    return w.appendBatch(items, false) catch |e| switch (e) {
        error.SegmentFull, error.DictFull => {
            try w.sealCurrentHot();
            return w.appendBatch(items, false);
        },
        else => return e,
    };
}

fn answer(arena: std.mem.Allocator, w: *Writer, conn: sys.socket_t) !void {
    const frame = try wire.recvFrame(conn, arena);
    var rep = wire.WireReply{ .magic = wire.WIRE_MAGIC, .status = 0, .val0 = 0, .val1 = 0 };
    switch (frame.hdr.op) {
        .commit_batch => {
            const items = try wire.decodeBatch(arena, frame.body);
            rep.val0 = try append(w, items);
            rep.val1 = items.len;
        },
        .seal => {
            try w.sealCurrentHot();
            _ = try w.compactFinishedDays(@intCast(sys.nanoTimestamp()));
            rep.val0 = w.manifest.seg_count;
        },
        .forget_entity => {
            if (frame.body.len != 8) return error.BadForget;
            rep.val0 = try w.forgetEntity(std.mem.readInt(u64, frame.body[0..8], .little));
        },
        else => return error.NotServedHere,
    }
    try wire.writeAllSock(conn, std.mem.asBytes(&rep));
}

fn writeLegacyV1Checkpoint(gpa: std.mem.Allocator, out_path: []const u8, active_ws: i64) !void {
    // Emits a pre-orlsrunpopny FBBFLAT1 checkpoint blob:
    //   {:active-ws <active_ws>, :windows [{:class "legacy-app", :ws 4, :floating false}]}
    // Exact legacy V1 layout: HeaderV1 (40 bytes zero-padded to 64, magic "FBBFLAT1"),
    // ShapeMap tag=47, Shape tag=46, 40-byte Vector tag=13 (no start/_pad_sv/base), VNode tag=14, Str tag=5.
    var data: std.ArrayList(u8) = .empty;
    defer data.deinit(gpa);
    var relocs: std.ArrayList(u64) = .empty;
    defer relocs.deinit(gpa);
    var syms: std.ArrayList(u8) = .empty;
    defer syms.deinit(gpa);

    const addSym = struct {
        fn f(buf: *std.ArrayList(u8), a: std.mem.Allocator, name: []const u8) !void {
            var lens: [8]u8 = undefined;
            std.mem.writeInt(u32, lens[0..4], std.math.maxInt(u32), .little);
            std.mem.writeInt(u32, lens[4..8], @intCast(name.len), .little);
            try buf.appendSlice(a, &lens);
            try buf.appendSlice(a, name);
        }
    }.f;
    for ([_][]const u8{ "active-ws", "windows", "class", "ws", "floating" }) |nm| {
        try addSym(&syms, gpa, nm);
    }

    const addWord = struct {
        fn f(buf: *std.ArrayList(u8), a: std.mem.Allocator, w: u64) !usize {
            const off = buf.items.len;
            var b: [8]u8 = undefined;
            std.mem.writeInt(u64, &b, w, .little);
            try buf.appendSlice(a, &b);
            return off;
        }
    }.f;
    const addReloc = struct {
        fn f(rs: *std.ArrayList(u64), a: std.mem.Allocator, byte_off: usize, kind: u64) !void {
            try rs.append(a, (@as(u64, byte_off / 8) << 2) | kind);
        }
    }.f;
    const addObjHdr = struct {
        fn f(buf: *std.ArrayList(u8), a: std.mem.Allocator, tag_b: u8) !void {
            var hdr: [8]u8 = @splat(0);
            hdr[0] = tag_b;
            try buf.appendSlice(a, &hdr);
        }
    }.f;
    const makeFix = struct {
        fn f(v: i64) u64 {
            return (@as(u64, @bitCast(v)) << 3) | 1;
        }
    }.f;

    const kind_obj: u64 = 0;
    const kind_kw: u64 = 1;
    const val_nil: u64 = 0b00011;
    const val_false: u64 = 0b01011;

    const root_slot = try addWord(&data, gpa, 0);

    // Str "legacy-app" (V1 tag 5)
    const cls_bytes = "legacy-app";
    const cls_str_off = data.items.len;
    try addObjHdr(&data, gpa, 5);
    var slens: [8]u8 = undefined;
    std.mem.writeInt(u32, slens[0..4], cls_bytes.len, .little);
    std.mem.writeInt(u32, slens[4..8], cls_bytes.len, .little);
    try data.appendSlice(gpa, &slens);
    try data.appendSlice(gpa, cls_bytes);
    while ((data.items.len & 7) != 0) try data.append(gpa, 0);

    // Inner Shape [:class :ws :floating] (V1 tag 46)
    const inner_shape_off = data.items.len;
    try addObjHdr(&data, gpa, 46);
    var sh3: [8]u8 = undefined;
    std.mem.writeInt(u32, sh3[0..4], 3, .little);
    std.mem.writeInt(u32, sh3[4..8], 1, .little);
    try data.appendSlice(gpa, &sh3);
    try addReloc(&relocs, gpa, try addWord(&data, gpa, 2), kind_kw);
    try addReloc(&relocs, gpa, try addWord(&data, gpa, 3), kind_kw);
    try addReloc(&relocs, gpa, try addWord(&data, gpa, 4), kind_kw);

    // Inner ShapeMap {:class "legacy-app" :ws 4 :floating false} (V1 tag 47)
    const inner_map_off = data.items.len;
    try addObjHdr(&data, gpa, 47);
    try addReloc(&relocs, gpa, try addWord(&data, gpa, inner_shape_off), kind_obj);
    _ = try addWord(&data, gpa, val_nil);
    try addReloc(&relocs, gpa, try addWord(&data, gpa, cls_str_off), kind_obj);
    _ = try addWord(&data, gpa, makeFix(4));
    _ = try addWord(&data, gpa, val_false);

    // VNodes (V1 tag 14)
    const empty_vn_off = data.items.len;
    try addObjHdr(&data, gpa, 14);
    _ = try addWord(&data, gpa, 0);

    const tail_vn_off = data.items.len;
    try addObjHdr(&data, gpa, 14);
    var vn1: [8]u8 = @splat(0);
    std.mem.writeInt(u32, vn1[0..4], 1, .little);
    try data.appendSlice(gpa, &vn1);
    try addReloc(&relocs, gpa, try addWord(&data, gpa, inner_map_off), kind_obj);

    // 40-byte LegacyV1Vector (V1 tag 13)
    const vec_off = data.items.len;
    try addObjHdr(&data, gpa, 13);
    var cs: [8]u8 = undefined;
    std.mem.writeInt(u32, cs[0..4], 1, .little);
    std.mem.writeInt(u32, cs[4..8], 5, .little);
    try data.appendSlice(gpa, &cs);
    try addReloc(&relocs, gpa, try addWord(&data, gpa, empty_vn_off), kind_obj);
    try addReloc(&relocs, gpa, try addWord(&data, gpa, tail_vn_off), kind_obj);
    _ = try addWord(&data, gpa, val_nil);

    // Outer Shape [:active-ws :windows] (V1 tag 46)
    const outer_shape_off = data.items.len;
    try addObjHdr(&data, gpa, 46);
    var sh2: [8]u8 = undefined;
    std.mem.writeInt(u32, sh2[0..4], 2, .little);
    std.mem.writeInt(u32, sh2[4..8], 1, .little);
    try data.appendSlice(gpa, &sh2);
    try addReloc(&relocs, gpa, try addWord(&data, gpa, 0), kind_kw);
    try addReloc(&relocs, gpa, try addWord(&data, gpa, 1), kind_kw);

    // Outer ShapeMap {:active-ws <active_ws> :windows [inner]} (V1 tag 47)
    const outer_map_off = data.items.len;
    try addObjHdr(&data, gpa, 47);
    try addReloc(&relocs, gpa, try addWord(&data, gpa, outer_shape_off), kind_obj);
    _ = try addWord(&data, gpa, val_nil);
    _ = try addWord(&data, gpa, makeFix(active_ws));
    try addReloc(&relocs, gpa, try addWord(&data, gpa, vec_off), kind_obj);

    std.mem.writeInt(u64, data.items[root_slot..][0..8], outer_map_off, .little);
    try addReloc(&relocs, gpa, root_slot, kind_obj);

    const HeaderV1 = extern struct {
        magic: [8]u8,
        data_len: u64,
        relocs_n: u64,
        syms_len: u64,
        syms_n: u64,
    };
    const h1 = HeaderV1{
        .magic = "FBBFLAT1".*,
        .data_len = data.items.len,
        .relocs_n = relocs.items.len,
        .syms_len = syms.items.len,
        .syms_n = 5,
    };
    var head: [64]u8 = @splat(0);
    @memcpy(head[0..@sizeOf(HeaderV1)], std.mem.asBytes(&h1));

    var pbuf: [sys.max_path_bytes + 1]u8 = undefined;
    const pz = try std.fmt.bufPrintSentinel(&pbuf, "{s}", .{out_path}, 0);
    const fd = try sys.openZ(pz, .{ .ACCMODE = .WRONLY, .CREAT = true, .TRUNC = true, .CLOEXEC = true }, 0o644);
    defer sys.close(fd);
    for ([_][]const u8{ &head, data.items, std.mem.sliceAsBytes(relocs.items), syms.items }) |part| {
        var off: usize = 0;
        while (off < part.len) off += try sys.write(fd, part[off..]);
    }
}

fn injectFlatBlob(gpa: std.mem.Allocator, state: []const u8, ent_ns: []const u8, ent_key: []const u8, attr_ns: []const u8, attr_name: []const u8, blob_path: []const u8) !void {
    var pbuf: [sys.max_path_bytes + 1]u8 = undefined;
    const pz = try std.fmt.bufPrintSentinel(&pbuf, "{s}", .{blob_path}, 0);
    const fd = try sys.openZ(pz, .{ .ACCMODE = .RDONLY, .CLOEXEC = true }, 0);
    defer sys.close(fd);
    const st = try sys.fstat(fd);
    const blob = try gpa.alloc(u8, @intCast(st.size));
    defer gpa.free(blob);
    var got: usize = 0;
    while (got < blob.len) {
        const n = try sys.read(fd, blob[got..]);
        if (n == 0) break;
        got += n;
    }

    var writer = try Writer.open(gpa, state, .{ .fsync_enabled = false, .tx_clock = .server });
    defer writer.close();
    const eid = facts.format.entityId(ent_ns, ent_key);
    const batch = [_]facts.store.InputDatom{.{
        .tx_ns = @intCast(sys.nanoTimestamp()),
        .entity = eid,
        .attr_ns = attr_ns,
        .attr_name = attr_name,
        .val_kind = .flat_blob,
        .val_raw = 0,
        .op = .keyframe,
        .producer = 2,
        .payload = blob[0..got],
    }};
    _ = try append(&writer, &batch);
}

pub fn main(init: std.process.Init.Minimal) !void {
    sys.setEnviron(init.environ);
    const gpa = std.heap.page_allocator;
    var args_buf: [16][]const u8 = undefined;
    var argc: usize = 0;
    var it = init.args.iterate();
    while (it.next()) |a| {
        if (argc < args_buf.len) {
            args_buf[argc] = a;
            argc += 1;
        }
    }
    if (argc >= 2 and std.mem.eql(u8, args_buf[1], "write-legacy-v1-checkpoint")) {
        if (argc < 4) return error.BadArgs;
        const ws = try std.fmt.parseInt(i64, args_buf[3], 10);
        try writeLegacyV1Checkpoint(gpa, args_buf[2], ws);
        return;
    }
    if (argc >= 2 and std.mem.eql(u8, args_buf[1], "inject-flat")) {
        if (argc < 7) return error.BadArgs;
        const state = sys.getenv("VIRKE_FACTS_DIR") orelse return error.NoStateDir;
        try injectFlatBlob(gpa, state, args_buf[2], args_buf[3], args_buf[4], args_buf[5], args_buf[6]);
        return;
    }

    const state = sys.getenv("VIRKE_FACTS_DIR") orelse return error.NoStateDir;
    const run = sys.getenv("VIRKE_FACTS_RUNTIME_DIR") orelse return error.NoRuntimeDir;
    var path_buf: [sys.max_path_bytes]u8 = undefined;
    const sock_path = try std.fmt.bufPrint(&path_buf, "{s}/factd.sock", .{run});

    var writer = try Writer.open(gpa, state, .{
        .fsync_enabled = false,
        .tx_clock = if (sys.getenv("TEST_PRODUCER_CLOCK") != null) .producer else .server,
    });
    defer writer.close();

    sys.unlink(sock_path) catch |e| switch (e) {
        error.FileNotFound => {},
        else => return e,
    };
    const addr = try wire.makeUnixAddr(sock_path);
    const listener = try sys.socket(posix.AF.UNIX, posix.SOCK.STREAM | posix.SOCK.CLOEXEC, 0);
    defer sys.close(listener);
    try sys.bind(listener, @ptrCast(&addr), @sizeOf(posix.sockaddr.un));
    defer sys.unlink(sock_path) catch {};
    try sys.listen(listener, 32);
    _ = try sys.write(1, "factd: ready\n");

    var req_arena = std.heap.ArenaAllocator.init(gpa);
    defer req_arena.deinit();

    while (true) {
        const conn = try sys.accept(listener, null, null, posix.SOCK.CLOEXEC);
        defer sys.close(conn);
        defer _ = req_arena.reset(.{ .retain_with_limit = 256 * 1024 });
        answer(req_arena.allocator(), &writer, conn) catch |e| std.debug.print("facts-daemon: {s}\n", .{@errorName(e)});
    }
}
