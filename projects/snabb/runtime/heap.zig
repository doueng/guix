const std = @import("std");
const sys = @import("sys");
const limits = @import("limits.zig");
const err = @import("err.zig");
const gc = @import("gc.zig");
const memcap = @import("memcap.zig");

pub const heap_base: usize = 0x1000_0000_0000;
pub const code_base: usize = 0x1100_0000_0000;

pub const block_bytes: usize = limits.heap_block_bytes;
pub const line_bytes: usize = 128;
pub const lines_per_block: usize = block_bytes / line_bytes;
const granule_bytes: usize = 8;
pub const large_bytes_min: usize = 8 << 10;

pub const BlockKind = enum(u8) {
    fresh,
    free,
    small,
    large_head,
    large_tail,
};

pub var top: usize = 0;
pub var limit: usize = 0;
pub var frontier: usize = 0;
pub var coll_lo: usize = 0;
pub var image_end: usize = heap_base;
var end: usize = 0;
var heap_len: usize = 0;

const reserve_bytes: usize = 4 << 20;
var reserve_spent = false;

pub var start_bits: [*]u64 = undefined;
pub var end_bits: [*]u64 = undefined;
pub var mark_bits: [*]u64 = undefined;
pub var mark_end_bits: [*]u64 = undefined;
pub var line_marks: [*]u8 = undefined;
pub var young_blocks: [*]u8 = undefined;
pub var block_kinds: [*]BlockKind = undefined;
pub var block_heads: [*]u32 = undefined;
pub var large_sizes: [*]u64 = undefined;
pub var reuse: [*]u32 = undefined;
pub var reuse_len: u32 = 0;
var reuse_next: u32 = 0;
var hole_block: u32 = 0;
var hole_line: u32 = lines_per_block;
var hole_block_stale = false;
pub var hole_start: usize = 0;

pub var allocated_bytes: usize = 0;

pub const count_allocs = @hasDecl(@import("root"), "snabb_count_allocs");
pub var alloc_count: u64 = 0;
pub var alloc_total_bytes: u64 = 0;
pub var budget_bytes: usize = limits.gc_budget_bytes_min;

threadlocal var heap_forbidden: bool = false;

pub fn forbidHeapOnThisThread() void {
    if (std.debug.runtime_safety) heap_forbidden = true;
}

fn reserveAt(addr: usize, len: usize) !void {
    const p = try std.posix.mmap(@ptrFromInt(addr), len, .{ .READ = true, .WRITE = true }, .{ .TYPE = .PRIVATE, .ANONYMOUS = true, .NORESERVE = true, .FIXED_NOREPLACE = true }, -1, 0);
    if (@intFromPtr(p.ptr) != addr) return error.AddressInUse;
    noHugePages(p.ptr, len);
}

pub fn reserveTable(comptime T: type, n: usize) ![*]T {
    const len = std.mem.alignForward(usize, n * @sizeOf(T), std.heap.page_size_min);
    const p = try std.posix.mmap(null, len, .{ .READ = true, .WRITE = true }, .{ .TYPE = .PRIVATE, .ANONYMOUS = true, .NORESERVE = true }, -1, 0);
    noHugePages(p.ptr, len);
    return @ptrCast(@alignCast(p.ptr));
}

/// No transparent huge pages: on a 16K-page kernel (Asahi) one huge page
/// is 32 MB, so the first touch of the heap or the code arena would cost
/// a short script 32 MB of memory each.
pub fn noHugePages(p: [*]align(std.heap.page_size_min) u8, len: usize) void {
    std.posix.madvise(p, len, std.posix.MADV.NOHUGEPAGE) catch {};
}

const huge_from_4k: usize = 32 << 20;
const huge_from_16k: usize = 128 << 20;

pub fn init() !void {
    const len = memcap.sizes.heap;
    std.debug.assert(len % block_bytes == 0 and len > 2 * reserve_bytes);
    std.debug.assert(heap_len == 0);
    try reserveAt(heap_base, len);
    // On 16 KiB page kernels (Asahi), a single THP is 32 MiB; defer MADV_HUGEPAGE
    // to 128 MiB so daemons stay on 16 KiB pages instead of faulting 32 MiB slabs.
    const huge_from: usize = if (std.heap.pageSize() >= 16384) huge_from_16k else huge_from_4k;
    if (len > huge_from) {
        const p: [*]align(std.heap.page_size_min) u8 = @ptrFromInt(heap_base + huge_from);
        std.posix.madvise(p, len - huge_from, std.posix.MADV.HUGEPAGE) catch {};
    }
    heap_len = len;
    const granules = len / granule_bytes;
    start_bits = try reserveTable(u64, granules / 64);
    end_bits = try reserveTable(u64, granules / 64);
    mark_bits = try reserveTable(u64, granules / 64);
    mark_end_bits = try reserveTable(u64, granules / 64);
    line_marks = try reserveTable(u8, len / line_bytes);
    young_blocks = try reserveTable(u8, len / block_bytes);
    block_kinds = try reserveTable(BlockKind, len / block_bytes);
    block_heads = try reserveTable(u32, len / block_bytes);
    large_sizes = try reserveTable(u64, len / block_bytes);
    reuse = try reserveTable(u32, len / block_bytes);
    try gc.init(len);
    end = heap_base + len - reserve_bytes;
    frontier = heap_base;
    coll_lo = heap_base;
    top = heap_base;
    limit = heap_base;
    std.debug.assert(heap_base % block_bytes == 0);
}

pub fn blocksCount() usize {
    return heap_len / block_bytes;
}

pub fn mapImage(fd: std.posix.fd_t, off: u64, heap_used: usize, code_off: u64, code_used: usize) !void {
    std.debug.assert(heap_len > 0 and code_len > 0);
    if (heap_used > end - heap_base or code_used > code_len) return error.ImageTooBig;
    if (heap_used > 0) _ = try std.posix.mmap(@ptrFromInt(heap_base), heap_used, .{ .READ = true, .WRITE = true }, .{ .TYPE = .PRIVATE, .FIXED = true }, fd, off);
    if (code_used > 0) _ = try std.posix.mmap(@ptrFromInt(code_base), code_used, .{ .READ = true, .WRITE = true }, .{ .TYPE = .PRIVATE, .FIXED = true }, fd, code_off);
    if (heap_used > 0) std.posix.madvise(@ptrFromInt(heap_base), heap_used, std.posix.MADV.RANDOM) catch {};
    image_end = heap_base + heap_used;
    frontier = std.mem.alignForward(usize, image_end, block_bytes);
    code_top = code_base + code_used;
    code_image_end = code_top;
    seal();
}

pub fn adoptImage(heap_top: usize, code_hi: usize) void {
    image_end = heap_top;
    frontier = std.mem.alignForward(usize, image_end, block_bytes);
    code_top = code_hi;
    code_image_end = code_top;
    seal();
}

pub fn seal() void {
    frontier = std.mem.alignForward(usize, frontier, block_bytes);
    coll_lo = frontier;
    top = frontier;
    limit = frontier;
    hole_line = lines_per_block;
    hole_start = top;
    allocated_bytes = 0;
    std.debug.assert(coll_lo >= image_end and coll_lo % block_bytes == 0);
}

pub fn used() usize {
    if (arena) return std.mem.alignForward(usize, top, block_bytes) - heap_base;
    return frontier - heap_base;
}

pub fn heapSlice() []const u8 {
    std.debug.assert(coll_lo == heap_base and gc.collections == 0);
    const p: [*]const u8 = @ptrFromInt(heap_base);
    return p[0..used()];
}

pub inline fn granuleOf(a: usize) usize {
    return (a - heap_base) / granule_bytes;
}

pub inline fn setBit(bits: [*]u64, g: usize) void {
    bits[g / 64] |= @as(u64, 1) << @intCast(g % 64);
}

pub inline fn testBit(bits: [*]const u64, g: usize) bool {
    return bits[g / 64] & (@as(u64, 1) << @intCast(g % 64)) != 0;
}

pub fn bytes(n: usize) err.Error![*]u8 {
    if (std.debug.runtime_safety) std.debug.assert(!heap_forbidden);
    const size = @max(std.mem.alignForward(usize, n, granule_bytes), granule_bytes);
    if (size > limit - top) return slowBytes(size);
    if (count_allocs) {
        alloc_count += 1;
        alloc_total_bytes += size;
    }
    const p = top;
    top += size;
    if (!arena) {
        setBit(start_bits, granuleOf(p));
        setBit(end_bits, granuleOf(p + size - granule_bytes));
    }
    return @ptrFromInt(p);
}

pub var arena = false;

pub fn enterArena() void {
    std.debug.assert(!gc.enabled() and top == frontier);
    arena = true;
    limit = end;
    hole_start = top;
}

noinline fn slowBytes(size: usize) err.Error![*]u8 {
    if (arena) return arenaOut();
    if (size >= large_bytes_min) {
        if (count_allocs) {
            alloc_count += 1;
            alloc_total_bytes += size;
        }
        return large(size);
    }
    var attempt: u32 = 0;
    while (attempt < 3) : (attempt += 1) {
        retireHole();
        if (attempt > 0) gc.collectMajor() else if (gc.due() or gc.stress) gc.collect();
        if (nextHole(size)) {
            if (gc.stress) limit = top + size;
            return bytes(size);
        }
        if (!gc.enabled() or attempt > 0) break;
        allocated_bytes = budget_bytes;
    }
    return outOfMemory();
}

pub fn retireHole() void {
    std.debug.assert(top >= hole_start and top <= limit);
    allocated_bytes += top - hole_start;
    hole_start = top;
}

fn nextHole(size: usize) bool {
    std.debug.assert(size < large_bytes_min);
    var blocks_tried: usize = 0;
    while (blocks_tried <= blocksCount()) : (blocks_tried += 1) {
        if (holeInBlock(size)) return true;
        if (!nextBlock()) return false;
    }
    unreachable;
}

fn holeInBlock(size: usize) bool {
    const base = heap_base + @as(usize, hole_block) * block_bytes;
    const marks = line_marks + @as(usize, hole_block) * lines_per_block;
    var l = hole_line;
    while (l < lines_per_block) {
        while (l < lines_per_block and marks[l] != 0) l += 1;
        const first = l;
        while (l < lines_per_block and marks[l] == 0) l += 1;
        if ((l - first) * line_bytes >= size) {
            top = base + first * line_bytes;
            limit = base + l * line_bytes;
            hole_start = top;
            hole_line = @intCast(l);
            if (hole_block_stale) @memset(@as([*]u8, @ptrFromInt(top))[0 .. limit - top], 0);
            std.debug.assert(limit <= end and top >= coll_lo);
            return true;
        }
    }
    hole_line = lines_per_block;
    return false;
}

fn nextBlock() bool {
    while (reuse_next < reuse_len) {
        const b = reuse[reuse_next];
        reuse_next += 1;
        const k = block_kinds[b];
        if (k != .free and k != .small) continue;
        hole_block_stale = true;
        if (k == .free) {
            @memset(line_marks[@as(usize, b) * lines_per_block ..][0..lines_per_block], 0);
            block_kinds[b] = .small;
        }
        hole_block = b;
        hole_line = 0;
        young_blocks[b] = 1;
        return true;
    }
    if (frontier + block_bytes > end) return false;
    const b: u32 = @intCast((frontier - heap_base) / block_bytes);
    std.debug.assert(block_kinds[b] == .fresh);
    block_kinds[b] = .small;
    young_blocks[b] = 1;
    frontier += block_bytes;
    hole_block = b;
    hole_line = 0;
    hole_block_stale = false;
    return true;
}

pub fn resetHoles(reuse_count: u32) void {
    reuse_len = reuse_count;
    reuse_next = 0;
    hole_line = lines_per_block;
    top = frontier;
    limit = frontier;
    hole_start = top;
    allocated_bytes = 0;
}

fn large(size: usize) err.Error![*]u8 {
    const n = std.math.divCeil(usize, size, block_bytes) catch unreachable;
    allocated_bytes += n * block_bytes;
    if (gc.due() or gc.stress) {
        retireHole();
        gc.collect();
    }
    const first = freeRun(n) orelse frontierRun(n) orelse blk: {
        if (!gc.enabled()) return outOfMemory();
        retireHole();
        gc.collectMajor();
        break :blk freeRun(n) orelse frontierRun(n) orelse return outOfMemory();
    };
    const base = heap_base + first * block_bytes;
    for (first..first + n) |b| {
        if (block_kinds[b] == .free) @memset(@as([*]u8, @ptrFromInt(heap_base + b * block_bytes))[0..block_bytes], 0);
        block_kinds[b] = if (b == first) .large_head else .large_tail;
        block_heads[b] = @intCast(first);
    }
    large_sizes[first] = size;
    young_blocks[first] = 1;
    setBit(start_bits, granuleOf(base));
    setBit(end_bits, granuleOf(base + size - granule_bytes));
    return @ptrFromInt(base);
}

fn freeRun(n: usize) ?usize {
    const lo = (coll_lo - heap_base) / block_bytes;
    const hi = (frontier - heap_base) / block_bytes;
    var run: usize = 0;
    var b = lo;
    while (b < hi) : (b += 1) {
        const k = block_kinds[b];
        run = if (k == .fresh or k == .free) run + 1 else 0;
        if (run == n) return b + 1 - n;
    }
    return null;
}

fn frontierRun(n: usize) ?usize {
    if (frontier + n * block_bytes > end) return null;
    const first = (frontier - heap_base) / block_bytes;
    frontier += n * block_bytes;
    return first;
}

fn outOfMemory() err.Error {
    std.debug.assert(heap_len > 0 and end > heap_base);
    if (!reserve_spent) {
        reserve_spent = true;
        end += reserve_bytes;
        return err.outOfMemory();
    }
    std.debug.print("snabb: out of memory: the heap's {d} MB are used (FBB_HEAP_MB sets its size)\n", .{heap_len >> 20});
    sys.exit(1);
}

fn arenaOut() err.Error![*]u8 {
    if (!reserve_spent) {
        reserve_spent = true;
        end += reserve_bytes;
        limit = end;
        return err.outOfMemory();
    }
    return outOfMemory();
}

pub fn alloc(comptime T: type, extra: usize) err.Error!*T {
    const p: *T = @ptrCast(@alignCast(try bytes(@sizeOf(T) + extra)));
    p.h = .{ .tag = T.tag };
    return p;
}

pub fn slice(comptime T: type, n: usize) err.Error![]T {
    comptime std.debug.assert(@alignOf(T) <= 8);
    if (n == 0) return &.{};
    const p: [*]T = @ptrCast(@alignCast(try bytes(n * @sizeOf(T))));
    return p[0..n];
}

pub fn List(comptime T: type) type {
    comptime std.debug.assert(@alignOf(T) <= 8);
    return struct {
        p: [*]T = undefined,
        len: usize = 0,
        cap: usize = 0,

        pub fn ensureCapacity(self: *@This(), want: usize) err.Error!void {
            if (want <= self.cap) return;
            const ncap = @max(want, @max(16, self.cap * 2));
            const np: [*]T = @ptrCast(@alignCast(try bytes(ncap * @sizeOf(T))));
            if (self.len > 0) @memcpy(np[0..self.len], self.p[0..self.len]);
            self.p = np;
            self.cap = ncap;
        }

        pub fn append(self: *@This(), item: T) err.Error!void {
            if (self.len == self.cap) try self.ensureCapacity(self.cap + 1);
            self.p[self.len] = item;
            gc.writeBarrier(@intFromPtr(self.p));
            self.len += 1;
        }

        pub fn set(self: *@This(), idx: usize, item: T) void {
            self.p[idx] = item;
            gc.writeBarrier(@intFromPtr(self.p));
        }

        pub fn items(self: *const @This()) []T {
            return if (self.len == 0) &.{} else self.p[0..self.len];
        }

        pub fn shrinkRetainingCapacity(self: *@This(), new_len: usize) void {
            std.debug.assert(new_len <= self.len);
            self.len = new_len;
        }
    };
}

pub var code_top: usize = 0;
pub var code_image_end: usize = code_base;
pub var code_len: usize = 0;
var code_end: usize = code_base;

pub fn codeUsed() usize {
    return code_top - code_base;
}

pub fn codeSlice() []const u8 {
    const p: [*]const u8 = @ptrFromInt(code_base);
    return p[0..codeUsed()];
}

pub fn initCode() !void {
    const len = memcap.sizes.code;
    std.debug.assert(code_len == 0 and len % std.heap.page_size_max == 0);
    try reserveAt(code_base, len);
    code_len = len;
    code_end = code_base + len;
    code_top = code_base;
}

pub fn code(comptime T: type, n: usize) err.Error![]T {
    if (std.debug.runtime_safety) std.debug.assert(!heap_forbidden);
    const size = std.mem.alignForward(usize, @sizeOf(T) * n, 16);
    // A node that fits in a cache line starts in one it fits: the
    // evaluator's speed then no longer depends on where the script's code
    // happens to begin (loop-sum varied by 30% with the image's size).
    if (size <= 64 and (code_top % 64) + size > 64) code_top = std.mem.alignForward(usize, code_top, 64);
    if (size > code_end - code_top) return err.outOfMemory();
    const p: [*]T = @ptrFromInt(code_top);
    code_top += size;
    return p[0..n];
}

pub fn codeOne(comptime T: type) err.Error!*T {
    return &(try code(T, 1))[0];
}
