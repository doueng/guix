const std = @import("std");
const sys = @import("sys");
const limits = @import("limits.zig");

pub const Sizes = struct {
    heap: usize,
    code: usize,
    eval_stack: usize,
    fiber_stack: usize,
    fiber_value_slots: u32,
};

pub const Caps = struct {
    as_bytes: ?usize = null,
    mem_bytes: ?usize = null,
};

pub const unbounded = Sizes{
    .heap = limits.heap_bytes_max,
    .code = limits.code_bytes_max,
    .eval_stack = limits.eval_stack_bytes,
    .fiber_stack = limits.fiber_stack_bytes,
    .fiber_value_slots = limits.value_stack_slots,
};

pub var caps: Caps = .{};
pub var sizes: Sizes = unbounded;

pub const Error = error{ CapTooSmall, Overflow };

const mb: usize = 1 << 20;

fn clampDown(x: usize, lo: usize, hi: usize, unit: usize) usize {
    std.debug.assert(lo <= hi and unit > 0 and lo % unit == 0);
    return std.math.clamp(std.mem.alignBackward(usize, x, unit), lo, hi);
}

fn pages(n: usize) Error!usize {
    const page = std.heap.page_size_max;
    const sum = try std.math.add(usize, n, page - 1);
    return sum / page * page;
}

pub fn heapReservation(len: usize) Error!usize {
    std.debug.assert(len % limits.heap_block_bytes == 0);
    const blocks = len / limits.heap_block_bytes;
    var total = len;
    total = try std.math.add(usize, total, try std.math.mul(usize, 4, try pages(len / 64)));
    total = try std.math.add(usize, total, try pages(len / 128));
    total = try std.math.add(usize, total, try pages(blocks));
    total = try std.math.add(usize, total, try std.math.mul(usize, 2, try pages(try std.math.mul(usize, blocks, 4))));
    total = try std.math.add(usize, total, try pages(try std.math.mul(usize, blocks, 8)));
    total = try std.math.add(usize, total, try pages(try std.math.mul(usize, markSlots(len), 8)));
    std.debug.assert(total > len);
    return total;
}

pub fn markSlots(heap_len: usize) usize {
    return @max(heap_len / limits.mark_stack_bytes_per_slot, 1);
}

fn heapFitting(bytes: usize) Error!usize {
    var len = std.mem.alignBackward(usize, bytes / 6 * 5, mb);
    var steps: u32 = 0;
    while (len > 0) : (steps += 1) {
        std.debug.assert(steps <= 1024);
        if (try heapReservation(len) <= bytes) return len;
        len -= mb;
    }
    return 0;
}

pub fn plan(c: Caps, heap_mb: ?usize) Error!Sizes {
    var s = unbounded;
    if (c.as_bytes) |as| {
        const avail = std.math.sub(usize, as, limits.as_overhead_bytes) catch return error.CapTooSmall;
        s.eval_stack = clampDown(avail / 8, limits.eval_stack_bytes_min, limits.eval_stack_bytes, mb);
        s.code = clampDown(avail / 16, limits.code_bytes_min, limits.code_bytes_max, mb);
        s.fiber_stack = clampDown(avail / limits.as_fiber_stack_part, limits.fiber_stack_bytes_min, limits.fiber_stack_bytes, mb);
        s.fiber_value_slots = @intCast(@min(limits.value_stack_slots, s.fiber_stack / 64));
        const fixed = try std.math.add(usize, try std.math.add(usize, s.eval_stack, s.code), avail / limits.as_fiber_share);
        const rest = std.math.sub(usize, avail, fixed) catch return error.CapTooSmall;
        s.heap = @min(try heapFitting(rest), limits.heap_bytes_max);
    }
    if (c.mem_bytes) |m| {
        const three_quarters = try std.math.mul(usize, m / 4, 3);
        s.heap = @min(s.heap, @max(std.mem.alignBackward(usize, three_quarters, mb), limits.heap_bytes_min));
    }
    if (heap_mb) |h| {
        const asked = try std.math.mul(usize, std.math.clamp(h, limits.heap_bytes_min / mb, 1 << 20), mb);
        s.heap = if (c.as_bytes == null) asked else @min(asked, s.heap);
    }
    if (s.heap < limits.heap_bytes_min) return error.CapTooSmall;
    std.debug.assert(s.heap % mb == 0 and s.code % mb == 0);
    std.debug.assert(s.eval_stack >= limits.eval_stack_bytes_min and s.fiber_stack >= limits.fiber_stack_bytes_min);
    return s;
}

pub fn asBytesNeeded() usize {
    var as: usize = limits.as_overhead_bytes;
    var steps: u32 = 0;
    while (steps < 4096) : (steps += 1) {
        if (plan(.{ .as_bytes = as }, null)) |_| return as else |_| {}
        as += 16 * mb;
    }
    unreachable;
}

fn asCap() ?usize {
    const r = std.posix.getrlimit(.AS) catch return null;
    if (r.cur == std.posix.RLIM.INFINITY) return null;
    return @intCast(r.cur);
}

fn memCap() ?usize {
    const root: []const u8 = sys.getenv("FBB_CGROUP_ROOT") orelse "/sys/fs/cgroup";
    var buf: [1024]u8 = undefined;
    const self = readSmall("/proc/self/cgroup", &buf) orelse return null;
    var lines = std.mem.splitScalar(u8, self, '\n');
    const rel = while (lines.next()) |l| {
        if (std.mem.startsWith(u8, l, "0::")) break l[3..];
    } else return null;
    var low: ?usize = null;
    var dir = std.mem.trimEnd(u8, rel, "/");
    var steps: u32 = 0;
    while (steps < limits.cgroup_depth_max) : (steps += 1) {
        var pbuf: [1024]u8 = undefined;
        const path = std.fmt.bufPrint(&pbuf, "{s}{s}/memory.max", .{ root, dir }) catch return low;
        var vbuf: [64]u8 = undefined;
        if (readSmall(path, &vbuf)) |v| {
            const t = std.mem.trim(u8, v, " \n");
            if (std.fmt.parseInt(usize, t, 10)) |n| {
                low = if (low) |l| @min(l, n) else n;
            } else |_| {}
        }
        if (dir.len == 0) return low;
        dir = dir[0 .. std.mem.lastIndexOfScalar(u8, dir, '/') orelse 0];
    }
    return low;
}

fn readSmall(path: []const u8, buf: []u8) ?[]const u8 {
    const f = std.Io.Dir.openFileAbsolute(sys.io(), path, .{}) catch return null;
    defer f.close(sys.io());
    const n = f.readPositionalAll(sys.io(), buf, 0) catch return null;
    return buf[0..n];
}

fn heapMbEnv() ?usize {
    const cs = sys.getenv("FBB_HEAP_MB") orelse return null;
    return std.fmt.parseInt(usize, cs, 10) catch null;
}

pub fn init() Error!void {
    caps = .{ .as_bytes = asCap() };
    sizes = try plan(caps, heapMbEnv());
}

pub fn initMem() Error!void {
    caps.mem_bytes = memCap();
    if (caps.mem_bytes == null) return;
    const s = try plan(caps, heapMbEnv());
    std.debug.assert(s.eval_stack == sizes.eval_stack and s.code == sizes.code and s.heap <= sizes.heap);
    sizes = s;
}

pub fn reportTooSmall(what: []const u8) void {
    if (caps.as_bytes) |as| {
        std.debug.print("snabb: out of memory: the address-space limit (ulimit -v) is {d} MB and snabb needs at least {d} MB to start ({s})\n", .{ as / mb, asBytesNeeded() / mb, what });
    } else {
        std.debug.print("snabb: out of memory: cannot reserve the {d} MB heap and {d} MB code arena ({s}); FBB_HEAP_MB sets the heap's size\n", .{ sizes.heap / mb, sizes.code / mb, what });
    }
}

test "no cap keeps the unbounded sizes" {
    const s = try plan(.{}, null);
    try std.testing.expectEqual(unbounded, s);
}

test "each address-space cap's reservations fit in it" {
    const caps_mb = [_]usize{ 512, 1024, 2048, 4096, 8192, 65536 };
    for (caps_mb) |c| {
        const as = c * mb;
        const s = try plan(.{ .as_bytes = as }, null);
        const reserved = limits.as_overhead_bytes + s.eval_stack + s.code + try heapReservation(s.heap);
        try std.testing.expect(reserved + (as - limits.as_overhead_bytes) / limits.as_fiber_share <= as);
        try std.testing.expect(s.heap >= limits.heap_bytes_min);
    }
}

test "a cap too small to start in is an error, not an overflow" {
    const small = [_]usize{ 0, 1, 4096, 64 * mb, 128 * mb };
    for (small) |as| try std.testing.expectError(error.CapTooSmall, plan(.{ .as_bytes = as }, null));
    const need = asBytesNeeded();
    try std.testing.expect(need > 128 * mb and need <= 512 * mb);
    _ = try plan(.{ .as_bytes = need }, null);
}

test "memory.max bounds the heap, FBB_HEAP_MB under an address-space cap only lowers it" {
    const s = try plan(.{ .mem_bytes = 1024 * mb }, null);
    try std.testing.expectEqual(@as(usize, 768 * mb), s.heap);
    try std.testing.expectEqual(limits.code_bytes_max, s.code);
    const small = try plan(.{ .mem_bytes = 64 * mb }, null);
    try std.testing.expectEqual(limits.heap_bytes_min, small.heap);
    const capped = try plan(.{ .as_bytes = 2048 * mb }, 8192);
    const plain = try plan(.{ .as_bytes = 2048 * mb }, null);
    try std.testing.expectEqual(plain.heap, capped.heap);
    try std.testing.expectEqual(@as(usize, 8192 * mb), (try plan(.{}, 8192)).heap);
}
