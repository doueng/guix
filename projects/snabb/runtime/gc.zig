const std = @import("std");
const sys = @import("sys");
const builtin = @import("builtin");
const heap = @import("heap.zig");
const limits = @import("limits.zig");
const eval = @import("eval.zig");
const memcap = @import("memcap.zig");
const trace = @import("trace");
const build_options = @import("build_options");

pub var collections: u32 = 0;
pub var minor_collections: u32 = 0;
pub var major_collections: u32 = 0;
pub var collect_ns: u64 = 0;
pub var pause_log: [1024]u32 = @splat(0);
pub var pause_max_ns: u64 = 0;
pub var pause_cpu_log: [1024]u32 = @splat(0);
pub var pause_cpu_max_ns: u64 = 0;
pub var pause_count: u32 = 0;
pub var released_bytes: usize = 0;
var on = false;
var budget_min: usize = limits.gc_budget_bytes_min;
var budget_env_set = false;
var xmx_bytes: usize = 0;
var minor_budget_bytes: usize = 8 << 20;
const remset_cap: usize = 16384;
const remset_tab_cap: usize = 32768;
var remset: [*]usize = undefined;
var remset_tab_addr: [*]usize = undefined;
var remset_tab_epoch: [*]u32 = undefined;
var remset_len: usize = 0;
var remset_last: usize = 0;
var remset_epoch: u32 = 1;
var gen_minor_ok: bool = false;
var old_live_after_major: usize = 0;
var minor_live_added: usize = 0;
var block_lines: [*]u16 = undefined;
pub var stack_hi: usize = 0;

const Retired = struct { mem: []align(std.heap.page_size_min) const u8, live: bool = false };
var retired: std.ArrayListUnmanaged(Retired) = .empty;
var mark_retired = false;

var mark_stack: [*]usize = undefined;
var mark_cap: usize = 0;
var mark_len: usize = 0;
var mark_overflowed = false;
var verify_on = false;
var verify_bits: [*]u64 = undefined;
var verify_stack: [*]usize = undefined;
var verify_len: usize = 0;
var verify_overflowed = false;
var verify_parent: usize = 0;
pub var mark_rescans: u64 = 0;

const Range = struct { lo: usize, hi: usize };
var segments: [limits.gc_segments_max]Range = undefined;
var segments_len: u32 = 0;
var program_segments_len: u32 = 0;
var pagemap_fd: ?std.posix.fd_t = null;

pub fn init(heap_len: usize) !void {
    mark_cap = memcap.markSlots(heap_len);
    if (sys.getenv("FBB_GC_MARK_SLOTS")) |s| {
        const n = std.fmt.parseInt(usize, s, 10) catch mark_cap;
        mark_cap = std.math.clamp(n, 1, mark_cap);
    }
    mark_stack = try heap.reserveTable(usize, mark_cap);
    block_lines = try heap.reserveTable(u16, heap_len / heap.block_bytes);
    remset = try heap.reserveTable(usize, remset_cap);
    remset_tab_addr = try heap.reserveTable(usize, remset_tab_cap);
    remset_tab_epoch = try heap.reserveTable(u32, remset_tab_cap);
    if (sys.getenv("FBB_GC_VERIFY") != null) {
        verify_on = true;
        verify_bits = try heap.reserveTable(u64, heap_len / 8 / 64);
        verify_stack = try heap.reserveTable(usize, mark_cap);
    }
    std.debug.assert(mark_cap > 0 and mark_len == 0);
}

pub inline fn writeBarrier(obj_addr: usize) void {
    if (!gen_minor_ok) return;
    if (obj_addr < heap.coll_lo or obj_addr >= heap.frontier) return;
    if (obj_addr == remset_last) return;
    if (heap.testBit(heap.mark_bits, heap.granuleOf(obj_addr))) {
        addRemset(obj_addr);
    }
}

noinline fn addRemset(obj_addr: usize) void {
    const mask = remset_tab_cap - 1;
    var slot: usize = @truncate(((obj_addr >> 3) *% 0x9E37_79B9_7F4A_7C15) >> 49);
    while (remset_tab_epoch[slot] == remset_epoch) {
        if (remset_tab_addr[slot] == obj_addr) {
            remset_last = obj_addr;
            return;
        }
        slot = (slot + 1) & mask;
    }
    if (remset_len >= remset_cap) {
        gen_minor_ok = false;
        return;
    }
    remset_tab_epoch[slot] = remset_epoch;
    remset_tab_addr[slot] = obj_addr;
    remset[remset_len] = obj_addr;
    remset_len += 1;
    remset_last = obj_addr;
}

fn clearRemset() void {
    remset_len = 0;
    remset_last = 0;
    remset_epoch +%= 1;
    if (remset_epoch == 0) {
        @memset(remset_tab_epoch[0..remset_tab_cap], 0);
        remset_epoch = 1;
    }
}

pub fn enable() void {
    std.debug.assert(stack_hi != 0 and !on);
    findSegments();
    if (build_options.gc_stress) budget_min = 64 << 10;
    if (sys.getenv("FBB_GC_BUDGET_KB")) |s| {
        const kb = std.fmt.parseInt(usize, s, 10) catch limits.gc_budget_bytes_min >> 10;
        budget_min = @max(kb, 1) << 10;
        budget_env_set = true;
    }
    minor_budget_bytes = @min(budget_min, 8 << 20);
    stress = build_options.gc_stress or sys.getenv("FBB_GC_STRESS") != null;
    trace_on = sys.getenv("FBB_GC_TRACE") != null;
    heap.budget_bytes = budget_min;
    pagemap_fd = sys.open("/proc/self/pagemap", .{ .ACCMODE = .RDONLY, .CLOEXEC = true }, 0) catch null;
    on = true;
}

/// Honor JVM-style -Xmx soft heap cap (e.g. -Xmx64m passed by varv wrappers).
/// Tightens the GC budget and caps post-major growth unless FBB_GC_BUDGET_KB was explicitly set.
pub fn setXmx(bytes: usize) void {
    if (bytes == 0) return;
    xmx_bytes = bytes;
    if (budget_env_set or build_options.gc_stress) return;
    const target = @max(bytes / 2, @as(usize, 4 << 20));
    if (target < budget_min) {
        budget_min = target;
        minor_budget_bytes = @min(budget_min, 8 << 20);
        if (heap.budget_bytes > budget_min) heap.budget_bytes = budget_min;
    }
}

pub fn parseXmxArg(arg: []const u8) ?usize {
    const s = if (std.mem.startsWith(u8, arg, "-Xmx"))
        arg[4..]
    else if (std.mem.startsWith(u8, arg, "-J-Xmx"))
        arg[6..]
    else
        return null;
    if (s.len == 0) return null;
    const last = s[s.len - 1];
    const mul: usize, const digits = switch (last) {
        'k', 'K' => .{ @as(usize, 1) << 10, s[0 .. s.len - 1] },
        'm', 'M' => .{ @as(usize, 1) << 20, s[0 .. s.len - 1] },
        'g', 'G' => .{ @as(usize, 1) << 30, s[0 .. s.len - 1] },
        else => .{ @as(usize, 1), s },
    };
    if (digits.len == 0) return null;
    const n = std.fmt.parseInt(usize, digits, 10) catch return null;
    return std.math.mul(usize, n, mul) catch null;
}

pub const Pauses = struct { n: u32, p50_ns: u64, p90_ns: u64, p99_ns: u64, max_ns: u64 };

pub fn pauses() Pauses {
    return ranked(&pause_log, pause_max_ns);
}

pub fn cpuPauses() Pauses {
    return ranked(&pause_cpu_log, pause_cpu_max_ns);
}

fn ranked(log: *const [1024]u32, max_ns: u64) Pauses {
    const n: u32 = @min(pause_count, log.len);
    var sorted = log.*;
    std.sort.pdq(u32, sorted[0..n], {}, std.sort.asc(u32));
    const at = struct {
        fn f(s: []const u32, pct: usize) u64 {
            if (s.len == 0) return 0;
            return s[@min(s.len - 1, (s.len * pct + 99) / 100 -| 1)];
        }
    }.f;
    return .{ .n = n, .p50_ns = at(sorted[0..n], 50), .p90_ns = at(sorted[0..n], 90), .p99_ns = at(sorted[0..n], 99), .max_ns = max_ns };
}

fn threadCpuNs() u64 {
    var ts: std.os.linux.timespec = undefined;
    if (std.os.linux.clock_gettime(.THREAD_CPUTIME_ID, &ts) != 0) return 0;
    return @as(u64, @intCast(ts.sec)) * std.time.ns_per_s + @as(u64, @intCast(ts.nsec));
}

pub fn resetPauses() void {
    pause_count = 0;
    pause_max_ns = 0;
    pause_cpu_max_ns = 0;
}

pub fn retireMapping(mem: []align(std.heap.page_size_min) const u8) void {
    const lo = @intFromPtr(mem.ptr);
    const at = retiredIndex(lo);
    std.debug.assert(at == retired.items.len or lo + mem.len <= @intFromPtr(retired.items[at].mem.ptr));
    retired.insert(std.heap.page_allocator, at, .{ .mem = mem }) catch return;
    gen_minor_ok = false;
    // munmap frees whole pages, and the kernel limits how many mappings a process
    // has: small regions must bring on a collection by their number, not their size.
    const pages = std.mem.alignForward(usize, mem.len, std.heap.pageSize());
    heap.allocated_bytes += @max(pages, heap.budget_bytes / limits.retired_mappings_max);
}

fn retiredIndex(w: usize) usize {
    var lo: usize = 0;
    var hi: usize = retired.items.len;
    while (lo < hi) {
        const mid = lo + (hi - lo) / 2;
        if (@intFromPtr(retired.items[mid].mem.ptr) <= w) lo = mid + 1 else hi = mid;
    }
    return lo;
}

noinline fn markRetired(words: []const usize) void {
    const items = retired.items;
    const lo = @intFromPtr(items[0].mem.ptr);
    const last = items[items.len - 1].mem;
    const span = @intFromPtr(last.ptr) + last.len - lo;
    for (words) |w| {
        if (w -% lo >= span) continue;
        const r = &items[retiredIndex(w) - 1];
        const off = w - @intFromPtr(r.mem.ptr);
        if (off != 0 and off < r.mem.len) r.live = true;
    }
}

fn sweepRetired() void {
    var kept: usize = 0;
    for (retired.items) |r| {
        if (r.live) {
            retired.items[kept] = .{ .mem = r.mem };
            kept += 1;
        } else std.posix.munmap(r.mem);
    }
    retired.shrinkRetainingCapacity(kept);
}

pub fn enabled() bool {
    return on;
}

pub fn due() bool {
    return on and heap.allocated_bytes >= heap.budget_bytes;
}

/// The writable segments of the main program, without its shared libraries.
/// dl_iterate_phdr visits the main program first.
pub fn programSegments() []const Range {
    if (segments_len == 0) findSegments();
    return segments[0..program_segments_len];
}

fn findSegments() void {
    segments_len = 0;
    program_segments_len = 0;
    std.posix.dl_iterate_phdr({}, error{SegmentsFull}, segmentFound) catch {};
    std.debug.assert(segments_len > 0);
}

fn segmentFound(info: *std.posix.dl_phdr_info, size: usize, _: void) error{SegmentsFull}!void {
    _ = size;
    const phdrs = info.phdr[0..info.phnum];
    for (phdrs) |ph| {
        if (ph.type != .LOAD or !ph.flags.W) continue;
        if (segments_len == segments.len) return error.SegmentsFull;
        const lo = info.addr + ph.vaddr;
        segments[segments_len] = .{ .lo = lo, .hi = lo + ph.memsz };
        segments_len += 1;
    }
    if (program_segments_len == 0) program_segments_len = segments_len;
}

pub noinline fn collect() void {
    collectKind(!gen_minor_ok or minor_live_added >= majorAfter());
}

fn majorAfter() usize {
    const nursery: usize = @min(budget_min, @as(usize, 8 << 20));
    return @max(2 * nursery, old_live_after_major / 2);
}

pub noinline fn collectMajor() void {
    collectKind(true);
}

noinline fn collectKind(major: bool) void {
    std.debug.assert(on);
    const z = trace.zone(@src(), "gc");
    defer z.end();
    z.value(@intFromBool(major));
    const t0 = sys.monotonicNs();
    const c0 = threadCpuNs();
    var regs: [16]usize = @splat(0);
    spillRegisters(&regs);
    if (major) clearMarks();
    mark_retired = major and retired.items.len > 0;
    const sp = @intFromPtr(&regs);
    std.debug.assert(sp < stack_hi);
    scanRange(sp, stack_hi);
    const t_stack = sys.monotonicNs();
    scanRoots();
    const t_roots = sys.monotonicNs();
    if (!major) {
        for (remset[0..remset_len]) |addr| {
            if (find(addr)) |f| scanRange(f.start, f.last + 8);
        }
        clearRemset();
    }
    const t_remset = sys.monotonicNs();
    drain();
    const t_drain = sys.monotonicNs();
    if (!major and verify_on) verifyMinor(&regs, @frameAddress());
    if (major) {
        const live = sweepMajor();
        if (mark_retired) sweepRetired();
        mark_retired = false;
        trace.plot("gc live bytes", live);
        old_live_after_major = live;
        minor_live_added = 0;
        gen_minor_ok = true;
        major_collections += 1;
        const base_minor = @min(budget_min, @as(usize, 8 << 20));
        var next_budget = @min(@max(budget_min, live), @max(base_minor, live / 2));
        if (xmx_bytes > 0) {
            const xmx_cap = @max(base_minor, xmx_bytes / 4);
            next_budget = @min(next_budget, xmx_cap);
        }
        heap.budget_bytes = next_budget;
        // Return freed blocks and empty 16 KiB pages to the OS after major GC
        // so blocking-socket daemons do not retain dead pages until gc.idle().
        releaseFree();
        released_after = collections + 1;
    } else {
        const alloc_before = heap.allocated_bytes;
        const added = sweepMinor();
        minor_live_added += added;
        minor_collections += 1;
        const base_minor = @min(budget_min, @as(usize, 8 << 20));
        if (added * 2 > alloc_before) {
            heap.budget_bytes = @min(@max(budget_min, old_live_after_major), @max(base_minor, heap.budget_bytes * 2));
        } else {
            heap.budget_bytes = base_minor;
        }
    }
    const ns = sys.monotonicNs() -| t0;
    if (trace_on) std.debug.print("gc {s} {d} us: clear+stack {d}, roots {d}, remset {d}, mark {d}, sweep {d}; promoted {d} KB of {d} KB, budget {d} KB\n", .{ if (major) "major" else "minor", ns / 1000, (t_stack - t0) / 1000, (t_roots - t_stack) / 1000, (t_remset - t_roots) / 1000, (t_drain - t_remset) / 1000, (t0 + ns - t_drain) / 1000, minor_live_added >> 10, majorAfter() >> 10, heap.budget_bytes >> 10 });
    const cpu = threadCpuNs() -| c0;
    pause_log[pause_count % pause_log.len] = @intCast(@min(ns, std.math.maxInt(u32)));
    pause_cpu_log[pause_count % pause_log.len] = @intCast(@min(cpu, std.math.maxInt(u32)));
    pause_count +%= 1;
    pause_max_ns = @max(pause_max_ns, ns);
    pause_cpu_max_ns = @max(pause_cpu_max_ns, cpu);
    collections += 1;
    collect_ns += ns;
    std.mem.doNotOptimizeAway(&regs);
}

pub fn idle() void {
    @import("ns_image.zig").request();
    if (!on) return;
    if (heap.allocated_bytes < limits.idle_gc_bytes_min and released_after == collections) return;
    heap.retireHole();
    collectMajor();
    released_after = collections;
    releaseFree();
}

var released_after: u32 = 0;

pub fn betweenFrames() bool {
    if (!on) return false;
    heap.retireHole();
    if (gen_minor_ok and minor_live_added * 4 >= majorAfter() * 3) {
        collectKind(true);
        return true;
    }
    if (heap.allocated_bytes * 4 >= heap.budget_bytes * 3) {
        collect();
        return true;
    }
    return false;
}

pub var stress = false;
var trace_on = false;

fn releaseFree() void {
    const page = std.heap.pageSize();
    const hi = (heap.frontier - heap.heap_base) / heap.block_bytes;
    var b = (heap.coll_lo - heap.heap_base) / heap.block_bytes;
    while (b < hi) {
        switch (heap.block_kinds[b]) {
            .free => {
                const first = b;
                while (b < hi and heap.block_kinds[b] == .free) b += 1;
                release(heap.heap_base + first * heap.block_bytes, heap.heap_base + b * heap.block_bytes, page);
            },
            .small => {
                if (page <= heap.block_bytes) {
                    const lines = page / heap.line_bytes;
                    const marks = heap.line_marks[b * heap.lines_per_block ..][0..heap.lines_per_block];
                    var l: usize = 0;
                    while (l < heap.lines_per_block) : (l += lines) {
                        if (std.mem.allEqual(u8, marks[l .. l + lines], 0)) {
                            const lo = heap.heap_base + b * heap.block_bytes + l * heap.line_bytes;
                            release(lo, lo + page, page);
                        }
                    }
                }
                b += 1;
            },
            else => b += 1,
        }
    }
    // A transparent huge page the frontier falls in (heap.zig asks for them)
    // is split by the releases above, and its part past the frontier, never
    // used and zero, would stay resident: up to 32 MB with 16 KB pages.
    release(heap.frontier, @min(std.mem.alignForward(usize, heap.frontier, huge_page_max), heap.heap_base + heap.blocksCount() * heap.block_bytes), page);
}

const huge_page_max: usize = 32 << 20;

fn release(lo: usize, hi: usize, page: usize) void {
    const a = std.mem.alignForward(usize, lo, page);
    const z = std.mem.alignBackward(usize, hi, page);
    if (a >= z) return;
    const p: [*]align(std.heap.page_size_min) u8 = @ptrFromInt(a);
    std.posix.madvise(p, z - a, std.posix.MADV.DONTNEED) catch return;
    released_bytes += z - a;
}

fn spillRegisters(r: *[16]usize) void {
    switch (builtin.cpu.arch) {
        .aarch64 => asm volatile (
            \\stp x19, x20, [%[r], #0]
            \\stp x21, x22, [%[r], #16]
            \\stp x23, x24, [%[r], #32]
            \\stp x25, x26, [%[r], #48]
            \\stp x27, x28, [%[r], #64]
            \\stp x29, x30, [%[r], #80]
            :
            : [r] "r" (r),
            : .{ .memory = true }),
        .x86_64 => asm volatile (
            \\movq %%rbx, 0(%[r])
            \\movq %%rbp, 8(%[r])
            \\movq %%r12, 16(%[r])
            \\movq %%r13, 24(%[r])
            \\movq %%r14, 32(%[r])
            \\movq %%r15, 40(%[r])
            :
            : [r] "r" (r),
            : .{ .memory = true }),
        else => @compileError("the collector spills callee-saved registers on aarch64 and x86_64"),
    }
}

fn clearMarks() void {
    const lo = (heap.coll_lo - heap.heap_base) / heap.line_bytes;
    const hi = (heap.frontier - heap.heap_base) / heap.line_bytes;
    @memset(heap.line_marks[lo..hi], 0);
    const wlo = heap.granuleOf(heap.coll_lo) / 64;
    const whi = heap.granuleOf(heap.frontier) / 64;
    @memset(heap.mark_bits[wlo..whi], 0);
    @memset(heap.mark_end_bits[wlo..whi], 0);
    clearRemset();
    std.debug.assert(mark_len == 0);
}

fn scanRoots() void {
    for (segments[0..segments_len]) |s| scanWritten(s.lo, s.hi);
    const slots = eval.liveSlots();
    scanRange(@intFromPtr(slots.ptr), @intFromPtr(slots.ptr + slots.len));
    @import("lib_fiber.zig").scanParked(&scanRange);
    scanWritten(heap.code_base, heap.code_image_end);
    scanRange(heap.code_image_end, heap.code_top);
    scanWritten(heap.heap_base, heap.image_end);
    scanRange(heap.image_end, heap.coll_lo);
}

fn scanWritten(lo: usize, hi: usize) void {
    if (hi <= lo) return;
    const fd = pagemap_fd orelse return scanRange(lo, hi);
    const page = std.heap.pageSize();
    var entries: [512]u64 = undefined;
    var p = std.mem.alignBackward(usize, lo, page);
    while (p < hi) {
        const n: usize = @min(entries.len, (hi - p + page - 1) / page);
        const got = sys.pread(fd, std.mem.sliceAsBytes(entries[0..n]), (p / page) * 8) catch return scanRange(p, hi);
        if (got != n * 8) return scanRange(p, hi);
        for (entries[0..n], 0..) |e, i| {
            const present = e >> 63 & 1 == 1;
            const swapped = e >> 62 & 1 == 1;
            const file = e >> 61 & 1 == 1;
            if (swapped or (present and !file)) {
                const a = p + i * page;
                scanRange(@max(a, lo), @min(a + page, hi));
            }
        }
        p += n * page;
    }
}

fn scanRange(lo: usize, hi: usize) void {
    if (hi <= lo) return;
    const a = std.mem.alignForward(usize, lo, 8);
    const words: [*]const usize = @ptrFromInt(a);
    const n = (hi - a) / 8;
    if (mark_retired) markRetired(words[0..n]);
    const clo = heap.coll_lo;
    const span = heap.frontier - clo;
    const V = @Vector(4, usize);
    const vclo: V = @splat(clo);
    const vspan: V = @splat(span);
    var i: usize = 0;
    while (i + 4 <= n) : (i += 4) {
        const v: V = words[i..][0..4].*;
        const hit = (v -% vclo) < vspan;
        if (@reduce(.Or, hit)) {
            inline for (0..4) |k| if (hit[k]) markWord(v[k]);
        }
    }
    for (words[i..n]) |w| {
        if (w -% clo < span) markWord(w);
    }
}

const Found = struct { start: usize, last: usize };

fn find(w: usize) ?Found {
    const b = (w - heap.heap_base) / heap.block_bytes;
    switch (heap.block_kinds[b]) {
        .fresh, .free => return null,
        .large_head, .large_tail => {
            const head = heap.block_heads[b];
            const s = heap.heap_base + @as(usize, head) * heap.block_bytes;
            const size = heap.large_sizes[head];
            std.debug.assert(size >= heap.large_bytes_min);
            if (w >= s + size) return null;
            return .{ .start = s, .last = s + std.mem.alignForward(usize, size, 8) - 8 };
        },
        .small => {
            const g = heap.granuleOf(w);
            const block_g = b * (heap.block_bytes / 8);
            const sg = prevSet(heap.start_bits, g, block_g) orelse return null;
            const eg = nextSet(heap.end_bits, sg, block_g + heap.block_bytes / 8) orelse unreachable;
            if (g > eg) return null;
            return .{ .start = heap.heap_base + sg * 8, .last = heap.heap_base + eg * 8 };
        },
    }
}

fn prevSet(bits: [*]const u64, g: usize, lo: usize) ?usize {
    std.debug.assert(lo % 64 == 0 and g >= lo);
    var wi = g / 64;
    const sh: u6 = @intCast(63 - g % 64);
    var m = (bits[wi] << sh) >> sh;
    var steps: usize = 0;
    while (steps <= heap.block_bytes / 8 / 64) : (steps += 1) {
        if (m != 0) return wi * 64 + 63 - @clz(m);
        if (wi == lo / 64) return null;
        wi -= 1;
        m = bits[wi];
    }
    unreachable;
}

fn nextSet(bits: [*]const u64, g: usize, hi: usize) ?usize {
    std.debug.assert(hi % 64 == 0 and g < hi);
    var wi = g / 64;
    const sh: u6 = @intCast(g % 64);
    var m = (bits[wi] >> sh) << sh;
    var steps: usize = 0;
    while (steps <= heap.block_bytes / 8 / 64) : (steps += 1) {
        if (m != 0) return wi * 64 + @ctz(m);
        wi += 1;
        if (wi == hi / 64) return null;
        m = bits[wi];
    }
    unreachable;
}

fn markWord(w: usize) void {
    const b0 = (w - heap.heap_base) / heap.block_bytes;
    var f: Found = undefined;
    if (heap.block_kinds[b0] == .small) {
        const block_g = b0 * (heap.block_bytes / 8);
        const wg = heap.granuleOf(w);
        const sg = prevSet(heap.start_bits, wg, block_g) orelse return;
        if (heap.testBit(heap.mark_bits, sg)) return;
        const eg = nextSet(heap.end_bits, sg, block_g + heap.block_bytes / 8) orelse unreachable;
        if (wg > eg) return;
        f = .{ .start = heap.heap_base + sg * 8, .last = heap.heap_base + eg * 8 };
    } else {
        f = find(w) orelse return;
        if (heap.testBit(heap.mark_bits, heap.granuleOf(f.start))) return;
    }
    const g = heap.granuleOf(f.start);
    heap.setBit(heap.mark_bits, g);
    heap.setBit(heap.mark_end_bits, heap.granuleOf(f.last));
    const b = (f.start - heap.heap_base) / heap.block_bytes;
    if (heap.block_kinds[b] == .small) {
        const l0 = (f.start - heap.heap_base) / heap.line_bytes;
        const l1 = (f.last - heap.heap_base) / heap.line_bytes;
        std.debug.assert(l1 - l0 < heap.lines_per_block);
        @memset(heap.line_marks[l0 .. l1 + 1], 1);
    }
    if (mark_len == mark_cap) {
        mark_overflowed = true;
        return;
    }
    std.debug.assert(mark_len < mark_cap);
    mark_stack[mark_len] = packMark(f);
    mark_len += 1;
}

fn packMark(f: Found) usize {
    comptime std.debug.assert(heap.heap_base < 1 << 47);
    const n = (f.last - f.start) / 8;
    return f.start | (if (n < 0xffff) (n + 1) << 48 else 0);
}

fn unpackMark(e: usize) Found {
    const s = e & ((1 << 48) - 1);
    const n = e >> 48;
    if (n == 0) {
        const f = find(s) orelse unreachable;
        std.debug.assert(f.start == s);
        return f;
    }
    return .{ .start = s, .last = s + (n - 1) * 8 };
}

fn scanObject(lo: usize, hi: usize) void {
    const words: [*]const usize = @ptrFromInt(lo);
    if (mark_retired) markRetired(words[0 .. (hi - lo) / 8]);
    const clo = heap.coll_lo;
    const span = heap.frontier - clo;
    for (words[0 .. (hi - lo) / 8]) |w| {
        if (w -% clo < span) markWord(w);
    }
}

fn drain() void {
    drainStack();
    var rescans: usize = 0;
    while (mark_overflowed) : (rescans += 1) {
        std.debug.assert(rescans <= heap.granuleOf(heap.frontier));
        mark_overflowed = false;
        mark_rescans += 1;
        rescanMarked();
    }
    std.debug.assert(mark_len == 0);
}

fn drainStack() void {
    var scanned: usize = 0;
    while (mark_len > 0) : (scanned += 1) {
        std.debug.assert(scanned <= heap.granuleOf(heap.frontier));
        mark_len -= 1;
        const f = unpackMark(mark_stack[mark_len]);
        scanObject(f.start, f.last + 8);
    }
}

fn rescanMarked() void {
    const lo = heap.granuleOf(heap.coll_lo);
    const hi = heap.granuleOf(heap.frontier);
    std.debug.assert(lo % 64 == 0 and hi % 64 == 0);
    var wi = lo / 64;
    while (wi < hi / 64) : (wi += 1) {
        var m = heap.mark_bits[wi];
        while (m != 0) {
            const g = wi * 64 + @ctz(m);
            m &= m - 1;
            const s = heap.heap_base + g * 8;
            const f = find(s) orelse unreachable;
            std.debug.assert(f.start == s);
            scanRange(s, f.last + 8);
            drainStack();
        }
    }
}

fn sweepMajor() usize {
    @import("builtins.zig").clearProtoIc();
    const wlo = heap.granuleOf(heap.coll_lo) / 64;
    const whi = heap.granuleOf(heap.frontier) / 64;
    for (wlo..whi) |i| {
        heap.start_bits[i] = heap.mark_bits[i];
        heap.end_bits[i] = heap.mark_end_bits[i];
    }
    var live: usize = 0;
    var queued: u32 = 0;
    var b = (heap.coll_lo - heap.heap_base) / heap.block_bytes;
    const hi = (heap.frontier - heap.heap_base) / heap.block_bytes;
    while (b < hi) {
        heap.young_blocks[b] = 0;
        switch (heap.block_kinds[b]) {
            .fresh, .free => {
                heap.reuse[queued] = @intCast(b);
                queued += 1;
                b += 1;
            },
            .small => {
                const lines = countLines(b);
                block_lines[b] = lines;
                if (lines == 0) heap.block_kinds[b] = .free;
                if (lines < heap.lines_per_block) {
                    heap.reuse[queued] = @intCast(b);
                    queued += 1;
                }
                live += @as(usize, lines) * heap.line_bytes;
                b += 1;
            },
            .large_head => {
                const size = heap.large_sizes[b];
                const n = std.math.divCeil(usize, size, heap.block_bytes) catch unreachable;
                const base = heap.heap_base + b * heap.block_bytes;
                if (heap.testBit(heap.start_bits, heap.granuleOf(base))) {
                    live += size;
                } else {
                    const p: [*]align(std.heap.page_size_min) u8 = @ptrFromInt(base);
                    std.posix.madvise(p, n * heap.block_bytes, std.posix.MADV.DONTNEED) catch @memset(p[0 .. n * heap.block_bytes], 0);
                    for (b..b + n) |x| {
                        heap.young_blocks[x] = 0;
                        heap.block_kinds[x] = .fresh;
                        heap.reuse[queued] = @intCast(x);
                        queued += 1;
                    }
                }
                b += n;
            },
            .large_tail => unreachable,
        }
    }
    std.debug.assert(queued <= hi);
    heap.resetHoles(queued);
    return live;
}

fn countLines(b: usize) u16 {
    const V = @Vector(32, u8);
    const marks = heap.line_marks[b * heap.lines_per_block ..][0..heap.lines_per_block];
    comptime std.debug.assert(heap.lines_per_block % 32 == 0 and heap.lines_per_block / 32 < 256);
    var acc: V = @splat(0);
    var i: usize = 0;
    // Wrapping: a lane sums lines_per_block / 32 marks, so it cannot wrap,
    // and ReleaseSafe's overflow check on a 32 x u8 add fires falsely (Zig 0.17.1, aarch64).
    while (i < heap.lines_per_block) : (i += 32) acc +%= @as(V, marks[i..][0..32].*);
    return @reduce(.Add, @as(@Vector(32, u16), acc));
}

fn sweepMinor() usize {
    @import("builtins.zig").clearProtoIc();
    const words_per_block = heap.block_bytes / 8 / 64;
    var added_live: usize = 0;
    var queued: u32 = 0;
    var b = (heap.coll_lo - heap.heap_base) / heap.block_bytes;
    const hi = (heap.frontier - heap.heap_base) / heap.block_bytes;
    while (b < hi) {
        const is_young = heap.young_blocks[b] != 0;
        heap.young_blocks[b] = 0;
        switch (heap.block_kinds[b]) {
            .fresh, .free => {
                heap.reuse[queued] = @intCast(b);
                queued += 1;
                b += 1;
            },
            .small => {
                if (is_young) {
                    const w0 = b * words_per_block;
                    for (w0..w0 + words_per_block) |i| {
                        const survived = heap.mark_bits[i] & ~heap.start_bits[i];
                        _ = survived;
                        heap.start_bits[i] = heap.mark_bits[i];
                        heap.end_bits[i] = heap.mark_end_bits[i];
                    }
                }
                const lines = if (is_young) countLines(b) else block_lines[b];
                if (is_young) {
                    added_live += @as(usize, lines -| block_lines[b]) * heap.line_bytes;
                    block_lines[b] = lines;
                }
                if (lines == 0) heap.block_kinds[b] = .free;
                if (lines < heap.lines_per_block) {
                    heap.reuse[queued] = @intCast(b);
                    queued += 1;
                }
                b += 1;
            },
            .large_head => {
                const size = heap.large_sizes[b];
                const n = std.math.divCeil(usize, size, heap.block_bytes) catch unreachable;
                const base = heap.heap_base + b * heap.block_bytes;
                if (is_young) {
                    const sg = heap.granuleOf(base);
                    if (heap.testBit(heap.mark_bits, sg)) {
                        added_live += size;
                    } else {
                        const eg = heap.granuleOf(base + std.mem.alignForward(usize, size, 8) - 8);
                        heap.start_bits[sg / 64] &= ~(@as(u64, 1) << @intCast(sg % 64));
                        heap.end_bits[eg / 64] &= ~(@as(u64, 1) << @intCast(eg % 64));
                        const p: [*]align(std.heap.page_size_min) u8 = @ptrFromInt(base);
                        std.posix.madvise(p, n * heap.block_bytes, std.posix.MADV.DONTNEED) catch @memset(p[0 .. n * heap.block_bytes], 0);
                        for (b..b + n) |x| {
                            heap.young_blocks[x] = 0;
                            heap.block_kinds[x] = .fresh;
                            heap.reuse[queued] = @intCast(x);
                            queued += 1;
                        }
                    }
                }
                b += n;
            },
            .large_tail => unreachable,
        }
    }
    std.debug.assert(queued <= hi);
    heap.resetHoles(queued);
    return added_live;
}

noinline fn verifyMinor(regs: *const [16]usize, fp: usize) void {
    const wlo = heap.granuleOf(heap.coll_lo) / 64;
    const whi = heap.granuleOf(heap.frontier) / 64;
    @memset(verify_bits[wlo..whi], 0);
    verify_len = 0;
    verify_overflowed = false;
    verify_parent = 0;

    verifyScanRange(@intFromPtr(regs), @intFromPtr(regs) + @sizeOf([16]usize));
    verifyScanRange(fp, stack_hi);
    for (segments[0..segments_len]) |s| verifyScanRange(s.lo, s.hi);
    const slots = eval.liveSlots();
    verifyScanRange(@intFromPtr(slots.ptr), @intFromPtr(slots.ptr + slots.len));
    @import("lib_fiber.zig").scanParked(&verifyScanRange);
    verifyScanWritten(heap.code_base, heap.code_image_end);
    verifyScanRange(heap.code_image_end, heap.code_top);
    verifyScanWritten(heap.heap_base, heap.image_end);
    verifyScanRange(heap.image_end, heap.coll_lo);
    verifyDrain();
}

fn verifyScanWritten(lo: usize, hi: usize) void {
    if (hi <= lo) return;
    const fd = pagemap_fd orelse return verifyScanRange(lo, hi);
    const page = std.heap.pageSize();
    var entries: [512]u64 = undefined;
    var p = std.mem.alignBackward(usize, lo, page);
    while (p < hi) {
        const n: usize = @min(entries.len, (hi - p + page - 1) / page);
        const got = sys.pread(fd, std.mem.sliceAsBytes(entries[0..n]), (p / page) * 8) catch return verifyScanRange(p, hi);
        if (got != n * 8) return verifyScanRange(p, hi);
        for (entries[0..n], 0..) |e, i| {
            const present = e >> 63 & 1 == 1;
            const swapped = e >> 62 & 1 == 1;
            const file = e >> 61 & 1 == 1;
            if (swapped or (present and !file)) {
                const a = p + i * page;
                verifyScanRange(@max(a, lo), @min(a + page, hi));
            }
        }
        p += n * page;
    }
}

fn verifyScanRange(lo: usize, hi: usize) void {
    if (hi <= lo) return;
    const a = std.mem.alignForward(usize, lo, 8);
    const words: [*]const usize = @ptrFromInt(a);
    const n = (hi - a) / 8;
    const clo = heap.coll_lo;
    const span = heap.frontier - clo;
    for (words[0..n], 0..) |w, idx| {
        if (w -% clo < span) verifyMarkWord(w, a + idx * 8, lo);
    }
}

fn verifyMarkWord(w: usize, slot_addr: usize, range_lo: usize) void {
    const f = find(w) orelse return;
    const g = heap.granuleOf(f.start);
    if (heap.testBit(verify_bits, g)) return;
    heap.setBit(verify_bits, g);
    if (!heap.testBit(heap.mark_bits, g)) {
        const child_hdr: *const u64 = @ptrFromInt(f.start);
        const child_tag: u8 = @truncate(child_hdr.*);
        const child_size = f.last + 8 - f.start;
        const b = (f.start - heap.heap_base) / heap.block_bytes;
        const sb = heap.testBit(heap.start_bits, g);
        const yb = heap.young_blocks[b];
        if (verify_parent == 0) {
            std.debug.panic("FBB_GC_VERIFY: minor GC missed ROOT (slot=0x{x} off={d} w=0x{x}) -> child 0x{x} (size={d} tag={d} hdr=0x{x} sb={} yb={d})", .{ slot_addr, slot_addr - range_lo, w, f.start, child_size, child_tag, child_hdr.*, sb, yb });
        } else {
            const pf = find(verify_parent);
            const psize: usize = if (pf) |x| x.last + 8 - x.start else 0;
            const phdr: *const u64 = @ptrFromInt(verify_parent);
            const ptag: u8 = @truncate(phdr.*);
            const pmarked = heap.testBit(heap.mark_bits, heap.granuleOf(verify_parent));
            std.debug.panic("FBB_GC_VERIFY: minor GC missed parent 0x{x} (size={d} tag={d} hdr=0x{x} marked={}) -> child 0x{x} (size={d} tag={d} hdr=0x{x})", .{
                verify_parent, psize, ptag, phdr.*, pmarked, f.start, child_size, child_tag, child_hdr.*,
            });
        }
    }
    if (verify_len == mark_cap) {
        verify_overflowed = true;
        return;
    }
    verify_stack[verify_len] = f.start;
    verify_len += 1;
}

fn verifyDrain() void {
    verifyDrainStack();
    while (verify_overflowed) {
        verify_overflowed = false;
        const lo = heap.granuleOf(heap.coll_lo);
        const hi = heap.granuleOf(heap.frontier);
        var wi = lo / 64;
        while (wi < hi / 64) : (wi += 1) {
            var m = verify_bits[wi];
            while (m != 0) {
                const g = wi * 64 + @ctz(m);
                m &= m - 1;
                const s = heap.heap_base + g * 8;
                const f = find(s) orelse unreachable;
                verify_parent = s;
                verifyScanRange(s, f.last + 8);
                verifyDrainStack();
            }
        }
    }
}

fn verifyDrainStack() void {
    while (verify_len > 0) {
        verify_len -= 1;
        const s = verify_stack[verify_len];
        const f = find(s) orelse unreachable;
        verify_parent = s;
        verifyScanRange(s, f.last + 8);
    }
}
