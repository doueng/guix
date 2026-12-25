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

pub fn main() !void {
    const gpa = std.heap.page_allocator;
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
