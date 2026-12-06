// zig build-exe sizes.zig && ./sizes FILE...   (Zig 0.17)
// Reads every file at once through std.Io. The code only sees an `io`;
// which engine runs it (threads or io_uring) is chosen in main.
// init.io is std.Io.Threaded. The io_uring engine would be
//   var ev: std.Io.Evented = undefined; try ev.init(gpa, .{}); const io = ev.io();
// but in Zig 0.17.0 and 0.17.1 std/Io/Uring.zig does not compile yet.
const std = @import("std");
const Allocator = std.mem.Allocator;

fn size(io: std.Io, gpa: Allocator,
        path: []const u8) anyerror!usize {
    const dir = std.Io.Dir.cwd();
    const data = try dir.readFileAlloc(
        io, path, gpa, .limited(1 << 30));
    defer gpa.free(data);
    return data.len;
}

pub fn main(init: std.process.Init) !void {
    // later: an Evented engine's ev.io()
    const io = init.io;
    const gpa = init.gpa;
    const arena = init.arena.allocator();
    const args = init.minimal.args;
    const paths =
        (try args.toSlice(arena))[1..];
    const Fut = std.Io.Future(anyerror!usize);
    const futures =
        try gpa.alloc(Fut, paths.len);
    defer gpa.free(futures);
    // start every read, then collect them
    for (paths, futures) |p, *f|
        f.* = io.async(size, .{ io, gpa, p });
    for (paths, futures) |p, *f| {
        const n = f.await(io) catch |e| {
            std.debug.print("{s}: {t}\n",
                .{ p, e });
            continue;
        };
        std.debug.print("{s}: {d} bytes\n",
            .{ p, n });
    }
}
