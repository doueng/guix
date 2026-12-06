// zig build-exe ring.zig && ./ring FILE   (Zig 0.17, Linux)
// The ring by hand with std.os.linux.IoUring, as keyway and fastbb do:
// one SQE in, one io_uring_enter, one CQE out.
const std = @import("std");
const linux = std.os.linux;

pub fn main(init: std.process.Init) !void {
    const args = try init.minimal.args.toSlice(init.arena.allocator());
    const fd = try std.posix.openat(std.posix.AT.FDCWD, args[1], .{}, 0);
    defer _ = linux.close(fd);

    var ring = try linux.IoUring.init(8, 0); // 8 SQ slots, no flags
    defer ring.deinit();

    var buf: [4096]u8 = undefined;
    _ = try ring.read(0x42, fd, .{ .buffer = &buf }, 0); // fill an SQE; user_data = 0x42
    const submitted = try ring.submit_and_wait(1); // one syscall: hand it over and wait
    const cqe = try ring.copy_cqe(); // the answer, with our 0x42 tag

    std.debug.print("submitted {d}\ncqe.user_data=0x{x}\ncqe.res={d} bytes\n", .{ submitted, cqe.user_data, cqe.res });
    std.debug.print("first line: {s}\n", .{std.mem.sliceTo(buf[0..@intCast(@max(cqe.res, 0))], '\n')});
}
