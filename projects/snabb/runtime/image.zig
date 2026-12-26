const std = @import("std");
const sys = @import("sys");
const heap = @import("heap.zig");
const gc = @import("gc.zig");
const eval = @import("eval.zig");
const regex = @import("regex.zig");

const magic = "FBBIMG02".*;
const trailer_magic = "FBBTRLR2".*;
const alignment: u64 = 64 << 10;

/// Mutable state a runtime module exports. A process that loads an image gets
/// `saved` back; `fresh` keeps its initial value because it describes the
/// process (fds, counters, reservations, stacks) and not the heap.
const State = struct {
    module: type,
    saved: []const []const u8 = &.{},
    fresh: []const []const u8 = &.{},
};

const registry = [_]State{
    .{ .module = @import("analyze.zig"), .saved = &.{"syms"}, .fresh = &.{ "bind_stack", "expanding" } },
    .{ .module = @import("builtins.zig"), .saved = &.{"impl_ns"} },
    .{ .module = @import("classes.zig"), .saved = &.{ "table", "hosts", "host_count", "host_full_hash", "host_short_hash" } },
    .{ .module = @import("coll.zig"), .saved = &.{ "empty_list", "empty_vector", "empty_map", "empty_set", "empty_hash_map", "empty_vnode", "next_edit" } },
    .{ .module = @import("deflate.zig") },
    .{ .module = @import("eq.zig") },
    .{ .module = @import("err.zig"), .saved = &.{"oom_exception"}, .fresh = &.{"thrown"} },
    .{ .module = @import("eval.zig"), .saved = &.{"prims_intact"}, .fresh = &.{ "host_ic_gen", "stack", "stack_slots", "stack_top", "depth", "call_frames", "native_floor", "bindings", "bindings_len" } },
    .{ .module = @import("ffi_spawn.zig") },
    .{ .module = @import("gc.zig"), .fresh = &.{ "collections", "minor_collections", "major_collections", "collect_ns", "pause_log", "pause_max_ns", "pause_cpu_log", "pause_cpu_max_ns", "pause_count", "released_bytes", "stack_hi", "mark_rescans", "stress" } },
    .{ .module = @import("hash.zig") },
    .{ .module = @import("heap.zig"), .fresh = &.{ "top", "limit", "frontier", "coll_lo", "image_end", "start_bits", "end_bits", "mark_bits", "mark_end_bits", "line_marks", "young_blocks", "block_kinds", "block_heads", "large_sizes", "reuse", "reuse_len", "hole_start", "allocated_bytes", "alloc_count", "alloc_total_bytes", "budget_bytes", "arena", "code_top", "code_image_end", "code_len" } },
    .{ .module = @import("interop.zig"), .saved = &.{"builtin_methods"} },
    .{ .module = @import("jit.zig"), .fresh = &.{"process_gen"} },
    .{ .module = @import("lib_arr.zig") },
    .{ .module = @import("lib_crypto.zig") },
    .{ .module = @import("lib_facts.zig") },
    .{ .module = @import("lib_ffi.zig") },
    .{ .module = @import("lib_fiber.zig"), .fresh = &.{ "live", "deadline_ms", "loading" } },
    .{ .module = @import("lib_flat.zig") },
    .{ .module = @import("lib_fs.zig") },
    .{ .module = @import("lib_host.zig"), .saved = &.{ "payload_fields", "tagged_fields", "conditional_fields" } },
    .{ .module = @import("lib_io.zig"), .saved = &.{"in_var"} },
    .{ .module = @import("lib_json.zig") },
    .{ .module = @import("lib_net.zig") },
    .{ .module = @import("lib_proc.zig"), .saved = &.{"watch_hook"} },
    .{ .module = @import("lib_ref.zig"), .fresh = &.{ "script_file", "config_file" } },
    .{ .module = @import("lib_seq.zig") },
    .{ .module = @import("lib_sim.zig") },
    .{ .module = @import("lib_str.zig") },
    .{ .module = @import("lib_time.zig") },
    .{ .module = @import("lib_zip.zig") },
    .{ .module = @import("main.zig"), .fresh = &.{"embed"} },
    .{ .module = @import("memcap.zig"), .fresh = &.{ "caps", "sizes" } },
    .{ .module = @import("ns.zig"), .saved = &.{ "syms", "syms_count", "kws", "kws_count", "nss", "ns_count", "core", "user", "var_serial" } },
    .{ .module = @import("ns_image.zig"), .fresh = &.{ "building", "tracking" } },
    .{ .module = @import("num.zig"), .saved = &.{ "byte_boxes", "short_boxes" } },
    .{ .module = @import("pool.zig") },
    .{ .module = @import("printer.zig"), .saved = &.{ "print_hook", "print_hook_classes" } },
    .{ .module = @import("raw.zig") },
    .{ .module = @import("reader.zig"), .saved = &.{"gensym_counter"} },
    .{ .module = @import("regex.zig"), .fresh = &.{ "compiled_count", "tracked", "tracking" } },
    .{ .module = @import("regex_engine") },
    .{ .module = @import("rt.zig"), .saved = &.{ "ns_var", "print_length_var", "print_level_var", "out_var", "file_var", "print_ns_maps_var", "print_meta_var", "print_readably_var", "flush_on_newline_var", "data_readers_var", "default_reader_var", "builtin_meta", "record_classes", "record_count", "unbound_cls", "loaded" }, .fresh = &.{ "booting", "classpath", "classpath_len" } },
    .{ .module = @import("seq.zig") },
    .{ .module = @import("simd.zig") },
    .{ .module = @import("str.zig") },
    .{ .module = @import("uring.zig"), .fresh = &.{ "ready", "ring" } },
    .{ .module = @import("value.zig") },
    .{ .module = @import("vm.zig") },
};

fn isVar(comptime module: type, comptime name: []const u8) bool {
    return !@typeInfo(@TypeOf(&@field(module, name))).pointer.attrs.@"const";
}

fn listed(comptime names: []const []const u8, comptime name: []const u8) usize {
    var n: usize = 0;
    for (names) |x| n += @intFromBool(std.mem.eql(u8, x, name));
    return n;
}

/// The first name whose listing and declaration disagree: a `pub var` that is
/// not listed exactly once, or a listed name that is not a `pub var`.
fn misregistered(comptime s: State) ?[]const u8 {
    @setEvalBranchQuota(1_000_000);
    for (@typeInfo(s.module).@"struct".decl_names) |name| {
        if (isVar(s.module, name) and listed(s.saved, name) + listed(s.fresh, name) != 1) return name;
    }
    for (s.saved ++ s.fresh) |name| {
        if (!@hasDecl(s.module, name) or !isVar(s.module, name)) return name;
    }
    return null;
}

const roots = pointers("saved");
const fresh = pointers("fresh");

fn pointers(comptime kind: []const u8) Pointers(kind) {
    var out: Pointers(kind) = undefined;
    var i: usize = 0;
    for (registry) |s| for (@field(s, kind)) |name| {
        out[i] = &@field(s.module, name);
        i += 1;
    };
    return out;
}

fn Pointers(comptime kind: []const u8) type {
    var types: []const type = &.{};
    for (registry) |s| {
        if (misregistered(s)) |name| @compileError("image.zig registry: " ++ @typeName(s.module) ++ "." ++ name ++
            " must be a pub var listed once, in .saved (the image restores it) or .fresh (each process starts it over)");
        for (@field(s, kind)) |name| types = types ++ .{@TypeOf(&@field(s.module, name))};
    }
    return @Tuple(types);
}

fn registered(addr: usize) bool {
    inline for (.{ roots, fresh }) |ps| inline for (ps) |p| {
        if (addr -% @intFromPtr(p) < @sizeOf(@TypeOf(p.*))) return true;
    };
    return false;
}

/// Reflection cannot see a private `var` or a module missing from the registry.
/// One that points into the heap being saved would come back empty, so the dump
/// looks for such words in the program's writable data. That covers binaries
/// that embed snabb too: their natives must fill such caches after the load.
/// Shared libraries are left out: no image restores them, and their constants
/// can equal a heap address (Mesa's libgallium holds 0x100000004010).
fn unregisteredRoots(found: []usize) []usize {
    const heap_bytes = heap.heapSlice();
    const code_bytes = heap.codeSlice();
    var n: usize = 0;
    for (gc.programSegments()) |s| {
        var at = std.mem.alignForward(usize, s.lo, @sizeOf(usize));
        while (at + @sizeOf(usize) <= s.hi) : (at += @sizeOf(usize)) {
            const w = @as(*const usize, @ptrFromInt(at)).*;
            const inside = w -% @intFromPtr(heap_bytes.ptr) < heap_bytes.len or w -% @intFromPtr(code_bytes.ptr) < code_bytes.len;
            if (!inside or registered(at)) continue;
            if (n == found.len) return found;
            found[n] = at;
            n += 1;
        }
    }
    return found[0..n];
}

pub fn globalsLen() usize {
    var n: usize = 0;
    inline for (roots) |r| n += @sizeOf(@TypeOf(r.*));
    return n;
}

const Header = extern struct {
    magic: [8]u8,
    check: u64,
    globals_len: u64,
    heap_off: u64,
    heap_len: u64,
    code_off: u64,
    code_len: u64,
};

const Trailer = extern struct { image_len: u64, magic: [8]u8 };

pub fn checkValue() u64 {
    return @intFromPtr(&save) ^ (@as(u64, globalsLen()) << 32);
}

fn alignUp(x: u64) u64 {
    return std.mem.alignForward(u64, x, alignment);
}

pub fn save(path: []const u8) !void {
    regex.releaseForImage();
    std.debug.assert(regex.compiled_count == 0);
    std.debug.assert(eval.bindings_len == 0 and eval.stack_top == 0);
    var found: [16]usize = undefined;
    const strays = unregisteredRoots(&found);
    for (strays) |at| std.debug.print("image.zig registry: the word at 0x{x} (see nm -n) points into the heap, but no registered pub var holds it\n", .{at});
    if (strays.len > 0) return error.UnregisteredRoot;
    const g = globalsLen();
    const heap_bytes = heap.heapSlice();
    const code_bytes = heap.codeSlice();
    if (heap_bytes.len + (32 << 20) > @import("limits.zig").heap_bytes_min) return error.ImageTooBig;
    if (code_bytes.len + (8 << 20) > @import("limits.zig").code_bytes_min) return error.ImageTooBig;
    const heap_off = alignUp(@sizeOf(Header) + g);
    const code_off = alignUp(heap_off + heap_bytes.len);
    const end = alignUp(code_off + code_bytes.len);
    const h = Header{ .magic = magic, .check = checkValue(), .globals_len = g, .heap_off = heap_off, .heap_len = heap_bytes.len, .code_off = code_off, .code_len = code_bytes.len };
    const f = try std.Io.Dir.cwd().createFile(sys.io(), path, .{});
    defer f.close(sys.io());
    try f.writeStreamingAll(sys.io(), std.mem.asBytes(&h));
    inline for (roots) |r| try f.writeStreamingAll(sys.io(), std.mem.asBytes(r));
    try f.writePositionalAll(sys.io(), heap_bytes, heap_off);
    try f.writePositionalAll(sys.io(), code_bytes, code_off);
    const t = Trailer{ .image_len = end + @sizeOf(Trailer), .magic = trailer_magic };
    try f.writePositionalAll(sys.io(), std.mem.asBytes(&t), end);
}

pub fn load() bool {
    std.debug.assert(heap.used() == 0 and heap.codeUsed() == 0);
    if (sys.getenv("FBB_NO_IMAGE") != null) return false;
    const path: []const u8 = sys.getenv("FBB_IMAGE") orelse "/proc/self/exe";
    const f = std.Io.Dir.openFileAbsolute(sys.io(), path, .{}) catch return false;
    defer f.close(sys.io());
    const size = f.length(sys.io()) catch return false;
    if (size < @sizeOf(Trailer)) return false;
    var t: Trailer = undefined;
    if ((f.readPositionalAll(sys.io(), std.mem.asBytes(&t), size - @sizeOf(Trailer)) catch return false) != @sizeOf(Trailer)) return false;
    if (!std.mem.eql(u8, &t.magic, &trailer_magic) or t.image_len > size) return false;
    const base = size - t.image_len;
    if (base % alignment != 0) return false;
    var h: Header = undefined;
    if ((f.readPositionalAll(sys.io(), std.mem.asBytes(&h), base) catch return false) != @sizeOf(Header)) return false;
    if (!std.mem.eql(u8, &h.magic, &magic) or h.check != checkValue() or h.globals_len != globalsLen()) return false;
    var g: [globalsLen()]u8 = undefined;
    if ((f.readPositionalAll(sys.io(), &g, base + @sizeOf(Header)) catch return false) != g.len) return false;
    heap.mapImage(f.handle, base + h.heap_off, h.heap_len, base + h.code_off, h.code_len) catch return false;
    restoreGlobals(&g);
    return true;
}

pub fn restoreGlobals(g: *const [globalsLen()]u8) void {
    var off: usize = 0;
    inline for (roots) |r| {
        const n = @sizeOf(@TypeOf(r.*));
        @memcpy(std.mem.asBytes(r), g[off .. off + n]);
        off += n;
    }
}

pub fn writeGlobals(f: std.Io.File, off: *u64) !void {
    inline for (roots) |r| {
        try f.writePositionalAll(sys.io(), std.mem.asBytes(r), off.*);
        off.* += @sizeOf(@TypeOf(r.*));
    }
}
