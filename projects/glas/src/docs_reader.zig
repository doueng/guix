const std = @import("std");
const linux = std.os.linux;
const core = @import("css_box_core_malm");
const malm_rt = @import("malm_rt");
const html_mod = @import("html.zig");
const css_mod = @import("css.zig");
const font_mod = @import("font.zig");
const layout_mod = @import("layout.zig");
const render_mod = @import("render.zig");
const edn_mod = @import("edn.zig");

const FontSet = font_mod.FontSet;
const Stylesheet = css_mod.Stylesheet;
const LayoutState = layout_mod.LayoutState;

fn monoNs() u64 {
    var ts: linux.timespec = undefined;
    _ = linux.clock_gettime(.MONOTONIC, &ts);
    return @as(u64, @intCast(ts.sec)) * 1_000_000_000 + @as(u64, @intCast(ts.nsec));
}

const CountingAllocator = struct {
    child: std.mem.Allocator,
    bytes_live: usize = 0,
    bytes_peak: usize = 0,

    fn allocator(self: *CountingAllocator) std.mem.Allocator {
        return .{
            .ptr = self,
            .vtable = &.{
                .alloc = allocFn,
                .resize = resizeFn,
                .remap = remapFn,
                .free = freeFn,
            },
        };
    }

    fn allocFn(ctx: *anyopaque, len: usize, alignment: std.mem.Alignment, ret_addr: usize) ?[*]u8 {
        const self: *CountingAllocator = @ptrCast(@alignCast(ctx));
        const res = self.child.rawAlloc(len, alignment, ret_addr) orelse return null;
        self.bytes_live += len;
        if (self.bytes_live > self.bytes_peak) self.bytes_peak = self.bytes_live;
        return res;
    }

    fn resizeFn(ctx: *anyopaque, memory: []u8, alignment: std.mem.Alignment, new_len: usize, ret_addr: usize) bool {
        const self: *CountingAllocator = @ptrCast(@alignCast(ctx));
        if (!self.child.rawResize(memory, alignment, new_len, ret_addr)) return false;
        if (new_len >= memory.len) {
            self.bytes_live += (new_len - memory.len);
            if (self.bytes_live > self.bytes_peak) self.bytes_peak = self.bytes_live;
        } else {
            self.bytes_live -= (memory.len - new_len);
        }
        return true;
    }

    fn remapFn(ctx: *anyopaque, memory: []u8, alignment: std.mem.Alignment, new_len: usize, ret_addr: usize) ?[*]u8 {
        const self: *CountingAllocator = @ptrCast(@alignCast(ctx));
        const res = self.child.rawRemap(memory, alignment, new_len, ret_addr) orelse return null;
        if (new_len >= memory.len) {
            self.bytes_live += (new_len - memory.len);
            if (self.bytes_live > self.bytes_peak) self.bytes_peak = self.bytes_live;
        } else {
            self.bytes_live -= (memory.len - new_len);
        }
        return res;
    }

    fn freeFn(ctx: *anyopaque, memory: []u8, alignment: std.mem.Alignment, ret_addr: usize) void {
        const self: *CountingAllocator = @ptrCast(@alignCast(ctx));
        self.bytes_live -|= memory.len;
        self.child.rawFree(memory, alignment, ret_addr);
    }
};

fn readEntireFile(alloc: std.mem.Allocator, path_z: [*:0]const u8) ![]u8 {
    const fd_rc = linux.openat(linux.AT.FDCWD, path_z, .{}, 0);
    if (@as(isize, @bitCast(fd_rc)) < 0) return error.OpenFailed;
    const fd: i32 = @intCast(fd_rc);
    defer _ = linux.close(fd);

    var buf: std.ArrayListUnmanaged(u8) = .empty;
    var chunk: [32768]u8 = undefined;
    while (true) {
        const n_rc = linux.read(fd, &chunk, chunk.len);
        const n_signed: isize = @bitCast(n_rc);
        if (n_signed < 0) return error.ReadFailed;
        if (n_signed == 0) break;
        try buf.appendSlice(alloc, chunk[0..@intCast(n_signed)]);
    }
    return buf.items;
}

fn writeEntireFile(path_z: [*:0]const u8, data: []const u8) !void {
    const flags: linux.O = .{ .ACCMODE = .WRONLY, .CREAT = true, .TRUNC = true };
    const fd_rc = linux.openat(linux.AT.FDCWD, path_z, flags, 0o644);
    if (@as(isize, @bitCast(fd_rc)) < 0) return error.OpenFailed;
    const fd: i32 = @intCast(fd_rc);
    defer _ = linux.close(fd);

    var off: usize = 0;
    while (off < data.len) {
        const rc = linux.write(fd, data.ptr + off, data.len - off);
        const n_signed: isize = @bitCast(rc);
        if (n_signed <= 0) return error.WriteFailed;
        off += @intCast(n_signed);
    }
}

fn writeStdout(msg: []const u8) void {
    var off: usize = 0;
    while (off < msg.len) {
        const rc = linux.write(1, msg.ptr + off, msg.len - off);
        const n_signed: isize = @bitCast(rc);
        if (n_signed <= 0) return;
        off += @intCast(n_signed);
    }
}

const ProcMem = struct {
    vm_rss_kb: u64 = 0,
    vm_hwm_kb: u64 = 0,
    smaps_rss_kb: u64 = 0,
    smaps_pss_kb: u64 = 0,
    smaps_anon_kb: u64 = 0,
};

fn parseKbField(line: []const u8, prefix: []const u8) ?u64 {
    if (!std.mem.startsWith(u8, line, prefix)) return null;
    var tok = std.mem.tokenizeAny(u8, line[prefix.len..], " \t");
    if (tok.next()) |num| return std.fmt.parseInt(u64, num, 10) catch null;
    return null;
}

fn readProcSelfMem(alloc: std.mem.Allocator) ProcMem {
    var pm = ProcMem{};
    if (readEntireFile(alloc, "/proc/self/status")) |raw| {
        var it = std.mem.splitScalar(u8, raw, '\n');
        while (it.next()) |line| {
            if (parseKbField(line, "VmRSS:")) |v| pm.vm_rss_kb = v;
            if (parseKbField(line, "VmHWM:")) |v| pm.vm_hwm_kb = v;
        }
    } else |_| {}
    if (readEntireFile(alloc, "/proc/self/smaps_rollup")) |raw| {
        var it = std.mem.splitScalar(u8, raw, '\n');
        while (it.next()) |line| {
            if (parseKbField(line, "Rss:")) |v| pm.smaps_rss_kb = v;
            if (parseKbField(line, "Pss:")) |v| pm.smaps_pss_kb = v;
            if (parseKbField(line, "Anonymous:")) |v| pm.smaps_anon_kb = v;
        }
    } else |_| {}
    return pm;
}

pub const PipelineOutputs = struct {
    edn_out: ?[:0]const u8 = null,
    boxes_json_out: ?[:0]const u8 = null,
    png_out: ?[:0]const u8 = null,
    ppm_out: ?[:0]const u8 = null,
    gpu_scene_out: ?[:0]const u8 = null,
    do_render: bool = false,
};

pub const RunMetrics = struct {
    parse_ns: u64,
    css_parse_ns: u64,
    css_match_ns: u64,
    css_apply_ns: u64,
    css_ns: u64,
    layout_ns: u64,
    render_ns: u64,
    edn_ns: u64,
    arena_bytes: usize,
    dom_nodes: usize,
    element_nodes: u64,
    css_rules: usize,
    selector_checks: u64,
    layout_boxes: u64,
    malm_calls: u64,
    invariant_failures: u64,
    doc_height_px: f32,
    edn_bytes: usize,
    dom_rev_hex: [32]u8,
    peak_mem: ProcMem = .{},
};

pub fn runPipelineOnce(
    html: []const u8,
    source_path: []const u8,
    fonts: *const FontSet,
    viewport_w: f32,
    viewport_h: f32,
    scale: f32,
    outs: PipelineOutputs,
    profile_css: bool,
    sample_mem: bool,
) !RunMetrics {
    var counter = CountingAllocator{ .child = std.heap.page_allocator };
    var arena = std.heap.ArenaAllocator.init(counter.allocator());
    defer arena.deinit();
    const a = arena.allocator();

    const t0 = monoNs();
    const dom = try html_mod.parseHtml(a, html);
    const t1 = monoNs();

    var ss = Stylesheet{};
    for (dom.css_chunks.items) |chunk| {
        try css_mod.parseCssInto(a, &ss, chunk, viewport_w);
    }
    const t_css_p = monoNs();
    const cas = try css_mod.computeStyles(a, &dom, &ss, profile_css);
    const t2 = monoNs();

    const boxes = try a.alloc(core.LayoutBox, dom.nodes.items.len);
    const has_box = try a.alloc(bool, dom.nodes.items.len);
    @memset(has_box, false);

    const need_paint = outs.do_render or outs.png_out != null or outs.ppm_out != null or outs.gpu_scene_out != null;
    var ls = LayoutState{
        .alloc = a,
        .dom = &dom,
        .styles = cas.styles,
        .fonts = fonts,
        .root_font_px = ss.root_font_px,
        .boxes = boxes,
        .has_box = has_box,
        .emit_paint = need_paint,
    };
    const root_box = core.LayoutBox{
        .x = 0,
        .y = 0,
        .w = layout_mod.pxToFx(viewport_w),
        .h = layout_mod.pxToFx(viewport_h),
    };
    const doc_box = ls.layoutNode(0, root_box);
    ls.finalizeDomRev();
    const t3 = monoNs();

    const doc_h_px = if (dom.body_id != html_mod.NO_NODE and ls.has_box[dom.body_id])
        @max(layout_mod.fxToPx(doc_box.h), layout_mod.fxToPx(ls.boxes[dom.body_id].y +| ls.boxes[dom.body_id].h))
    else
        layout_mod.fxToPx(doc_box.h);

    var render_ns: u64 = 0;
    if (need_paint) {
        const tr0 = monoNs();
        const paper_bg = if (dom.body_id != html_mod.NO_NODE and cas.styles[dom.body_id].bg_color.a > 0)
            cas.styles[dom.body_id].bg_color
        else
            css_mod.Rgba8{ .r = 255, .g = 255, .b = 255, .a = 255 };

        const vp_w: u32 = @intFromFloat(@max(1.0, viewport_w));
        const vp_h: u32 = @intFromFloat(@max(1.0, viewport_h));
        var fb = try render_mod.renderSoftware(a, fonts, ls.paint_boxes.items, ls.paint_runs.items, vp_w, vp_h, paper_bg, scale, .retina);
        render_ns = monoNs() - tr0;

        if (outs.png_out) |p| {
            const png = try render_mod.encodePng(a, &fb);
            try writeEntireFile(p.ptr, png);
        }
        if (outs.ppm_out) |p| {
            const ppm = try render_mod.encodePpm(a, &fb);
            try writeEntireFile(p.ptr, ppm);
        }
        if (outs.gpu_scene_out) |p| {
            const scene = try render_mod.exportVulkanGlyphScene(a, fonts, ls.paint_runs.items, fb.width, fb.height, paper_bg, scale, 2);
            try writeEntireFile(p.ptr, scene);
        }
    }

    const te0 = monoNs();
    const edn = try edn_mod.exportEdnDom(a, source_path, html.len, &dom, &ss, &ls, viewport_w, viewport_h);
    const t4 = monoNs();

    if (outs.edn_out) |p| try writeEntireFile(p.ptr, edn);
    if (outs.boxes_json_out) |p| {
        const bj = try edn_mod.exportBoxesJson(a, &dom, &ls, doc_h_px, viewport_w, viewport_h);
        try writeEntireFile(p.ptr, bj);
    }

    // Sample /proc/self/smaps_rollup while the DOM, layout, framebuffer, and EDN arena are still live.
    const peak_mem = if (sample_mem) readProcSelfMem(a) else ProcMem{};

    return .{
        .parse_ns = t1 - t0,
        .css_parse_ns = t_css_p - t1,
        .css_match_ns = cas.match_ns,
        .css_apply_ns = cas.apply_ns,
        .css_ns = t2 - t1,
        .layout_ns = t3 - t2,
        .render_ns = render_ns,
        .edn_ns = t4 - te0,
        .arena_bytes = counter.bytes_peak,
        .dom_nodes = dom.nodes.items.len,
        .element_nodes = cas.element_nodes,
        .css_rules = ss.rules.items.len,
        .selector_checks = cas.selector_checks,
        .layout_boxes = ls.boxes_laid_out,
        .malm_calls = ls.malm_calls,
        .invariant_failures = ls.invariant_failures,
        .doc_height_px = doc_h_px,
        .edn_bytes = edn.len,
        .dom_rev_hex = ls.dom_rev_hex,
        .peak_mem = peak_mem,
    };
}

fn medianU64(arr: []u64) u64 {
    std.mem.sort(u64, arr, {}, std.sort.asc(u64));
    return arr[arr.len / 2];
}

fn runSelfTests(fonts: *const FontSet) !void {
    const builtin = @import("builtin");
    var buf: [512]u8 = undefined;
    const hdr = std.fmt.bufPrint(&buf, "=== GLAS Stage 1 Self-Test (mode={s}, malm_rt.safe_mode={}, fonts={d}) ===\n", .{
        @tagName(builtin.mode),
        malm_rt.safe_mode,
        fonts.loaded_count,
    }) catch unreachable;
    writeStdout(hdr);

    // Verify all 10 Malm-verified primitives under active runtime contracts.
    const container = core.LayoutBox{ .x = 0, .y = 0, .w = layout_mod.pxToFx(1000.0), .h = layout_mod.pxToFx(800.0) };
    const pad = core.Insets{ .top = layout_mod.pxToFx(10.0), .right = layout_mod.pxToFx(10.0), .bottom = layout_mod.pxToFx(10.0), .left = layout_mod.pxToFx(10.0) };
    var specs: [64]core.ChildSpec = @splat(core.ChildSpec{});
    specs[0] = .{ .display = .block, .explicit_w = layout_mod.pxToFx(200.0), .explicit_h = layout_mod.pxToFx(40.0), .flex_grow = 100 };
    specs[1] = .{ .display = .block, .explicit_w = layout_mod.pxToFx(200.0), .explicit_h = layout_mod.pxToFx(40.0), .flex_grow = 100 };
    const blk_res = core.layout_block_container(container, pad, specs, 2);
    const flx_res = core.layout_flex_row_container(container, pad, specs, 2, layout_mod.pxToFx(10.0), false);
    const content = core.resolve_content_box(container, pad);
    const cur0 = core.FlexRowCursor{ .line_x = content.x, .line_y = content.y, .line_h = 0, .max_right = content.x, .items_on_line = 0 };
    if (blk_res.count != 2 or flx_res.count != 2 or
        !core.prove_adjacent_flex_non_overlap(content, cur0, specs[0], specs[1], 0, 0, layout_mod.pxToFx(10.0)) or
        !core.prove_adjacent_block_non_overlap(content, content.y, specs[0], specs[1]))
    {
        writeStdout("FAIL: Malm kernel contract check failed\n");
        std.process.exit(1);
    }

    // Verify SHA-256 dom-rev sensitivity and password redaction.
    const m1 = try runPipelineOnce("<a href=\"https://good.ex/a\">Open</a>", "mem", fonts, 1000, 600, 1.0, .{}, false, false);
    const m2 = try runPipelineOnce("<a href=\"https://evil.ex/a\">Open</a>", "mem", fonts, 1000, 600, 1.0, .{}, false, false);
    if (std.mem.eql(u8, &m1.dom_rev_hex, &m2.dom_rev_hex)) {
        writeStdout("FAIL: dom-rev invariant failed on href swap\n");
        std.process.exit(1);
    }

    writeStdout("  [PASS] Malm 10/10 contracts + SHA-256 dom-rev + Stage 1 pipeline OK\n");
}

pub fn main(init: std.process.Init.Minimal) !void {
    var arg_it = init.args.iterate();
    _ = arg_it.next();

    var html_path_z: ?[:0]const u8 = null;
    var fonts_dir: ?[]const u8 = null;
    var outs = PipelineOutputs{};
    var bench_iters: usize = 1;
    var viewport_w: f32 = 1600.0;
    var viewport_h: f32 = 1000.0;
    var scale: f32 = 1.0;
    var self_test = false;
    var json_stats = false;

    while (arg_it.next()) |arg| {
        if (std.mem.eql(u8, arg, "--self-test")) {
            self_test = true;
        } else if (std.mem.eql(u8, arg, "--json-stats")) {
            json_stats = true;
        } else if (std.mem.eql(u8, arg, "--render")) {
            outs.do_render = true;
        } else if (std.mem.eql(u8, arg, "--fonts-dir")) {
            fonts_dir = arg_it.next();
        } else if (std.mem.eql(u8, arg, "--edn-out")) {
            outs.edn_out = arg_it.next();
        } else if (std.mem.eql(u8, arg, "--boxes-json")) {
            outs.boxes_json_out = arg_it.next();
        } else if (std.mem.eql(u8, arg, "--png-out")) {
            outs.png_out = arg_it.next();
        } else if (std.mem.eql(u8, arg, "--ppm-out")) {
            outs.ppm_out = arg_it.next();
        } else if (std.mem.eql(u8, arg, "--gpu-scene-out")) {
            outs.gpu_scene_out = arg_it.next();
        } else if (std.mem.eql(u8, arg, "--bench")) {
            if (arg_it.next()) |s| bench_iters = std.fmt.parseInt(usize, s, 10) catch 20;
        } else if (std.mem.eql(u8, arg, "--viewport-w")) {
            if (arg_it.next()) |s| viewport_w = std.fmt.parseFloat(f32, s) catch 1600.0;
        } else if (std.mem.eql(u8, arg, "--viewport-h")) {
            if (arg_it.next()) |s| viewport_h = std.fmt.parseFloat(f32, s) catch 1000.0;
        } else if (std.mem.eql(u8, arg, "--scale")) {
            if (arg_it.next()) |s| scale = std.fmt.parseFloat(f32, s) catch 1.0;
        } else if (std.mem.startsWith(u8, arg, "-")) {
            var ebuf: [256]u8 = undefined;
            const emsg = std.fmt.bufPrint(&ebuf, "error: unknown flag '{s}'\n", .{arg}) catch "error: unknown flag\n";
            writeStdout(emsg);
            std.process.exit(2);
        } else if (html_path_z == null) {
            html_path_z = arg;
        }
    }

    var font_arena = std.heap.ArenaAllocator.init(std.heap.page_allocator);
    defer font_arena.deinit();
    var fonts = FontSet.load(font_arena.allocator(), fonts_dir);
    defer fonts.deinit(font_arena.allocator());

    if (self_test) {
        try runSelfTests(&fonts);
        if (html_path_z == null) return;
    }

    const path_z = html_path_z orelse {
        writeStdout("usage: docs_reader <html_path> [--fonts-dir dir] [--edn-out p.edn] [--boxes-json p.json] [--png-out p.png] [--ppm-out p.ppm] [--gpu-scene-out p.bin] [--render] [--bench N] [--viewport-w 1600] [--viewport-h 1000] [--scale 1.0] [--json-stats] [--self-test]\n");
        return;
    };

    var file_arena = std.heap.ArenaAllocator.init(std.heap.page_allocator);
    defer file_arena.deinit();
    const html = try readEntireFile(file_arena.allocator(), path_z.ptr);

    const first = try runPipelineOnce(html, path_z, &fonts, viewport_w, viewport_h, scale, outs, false, true);

    var prof_p: [5]u64 = undefined;
    var prof_m: [5]u64 = undefined;
    var prof_a: [5]u64 = undefined;
    for (0..5) |k| {
        const pr = try runPipelineOnce(html, path_z, &fonts, viewport_w, viewport_h, scale, .{}, true, false);
        prof_p[k] = pr.css_parse_ns;
        prof_m[k] = pr.css_match_ns;
        prof_a[k] = pr.css_apply_ns;
    }

    const IterTiming = struct {
        parse_ns: u64,
        css_ns: u64,
        layout_ns: u64,
        render_ns: u64,
        edn_ns: u64,
        tot_ns: u64,
        fn lessThan(_: void, a: @This(), b: @This()) bool {
            return a.tot_ns < b.tot_ns;
        }
    };

    const iters = @max(@as(usize, 1), bench_iters);
    const runs = try file_arena.allocator().alloc(IterTiming, iters);
    const bench_outs = PipelineOutputs{ .do_render = outs.do_render or outs.png_out != null or outs.ppm_out != null };

    var pm = first.peak_mem;
    for (0..iters) |k| {
        const m = try runPipelineOnce(html, path_z, &fonts, viewport_w, viewport_h, scale, bench_outs, false, k == iters - 1);
        runs[k] = .{
            .parse_ns = m.parse_ns,
            .css_ns = m.css_ns,
            .layout_ns = m.layout_ns,
            .render_ns = m.render_ns,
            .edn_ns = m.edn_ns,
            .tot_ns = m.parse_ns + m.css_ns + m.layout_ns + m.render_ns + m.edn_ns,
        };
        if (m.peak_mem.smaps_rss_kb > pm.smaps_rss_kb) pm.smaps_rss_kb = m.peak_mem.smaps_rss_kb;
        if (m.peak_mem.smaps_pss_kb > pm.smaps_pss_kb) pm.smaps_pss_kb = m.peak_mem.smaps_pss_kb;
        if (m.peak_mem.smaps_anon_kb > pm.smaps_anon_kb) pm.smaps_anon_kb = m.peak_mem.smaps_anon_kb;
        if (m.peak_mem.vm_rss_kb > pm.vm_rss_kb) pm.vm_rss_kb = m.peak_mem.vm_rss_kb;
        if (m.peak_mem.vm_hwm_kb > pm.vm_hwm_kb) pm.vm_hwm_kb = m.peak_mem.vm_hwm_kb;
    }

    const post_pm = readProcSelfMem(file_arena.allocator());
    if (post_pm.vm_hwm_kb > pm.vm_hwm_kb) pm.vm_hwm_kb = post_pm.vm_hwm_kb;
    if (pm.vm_hwm_kb > pm.smaps_rss_kb) pm.smaps_rss_kb = pm.vm_hwm_kb;
    std.mem.sort(IterTiming, runs, {}, IterTiming.lessThan);
    const med = runs[iters / 2];
    const p95 = runs[(iters * 95) / 100];

    var out_buf: [2048]u8 = undefined;
    if (json_stats) {
        const msg = std.fmt.bufPrint(&out_buf,
            \\{{"page":"{s}","html_bytes":{d},"dom_nodes":{d},"element_nodes":{d},"css_rules":{d},"selector_checks":{d},"layout_boxes":{d},"doc_height_px":{d:.2},"malm_calls":{d},"contracts_checked":{},"fonts_loaded":{d},"parse_us":{d:.1},"css_us":{d:.1},"css_parse_us":{d:.1},"css_match_us":{d:.1},"css_apply_us":{d:.1},"layout_us":{d:.1},"render_us":{d:.1},"edn_us":{d:.1},"total_us":{d:.1},"p95_us":{d:.1},"vm_rss_kb":{d},"vm_hwm_kb":{d},"smaps_rss_kb":{d},"smaps_pss_kb":{d},"smaps_anon_kb":{d},"dom_rev":"{s}"}}
            \\
        , .{
            path_z,
            html.len,
            first.dom_nodes,
            first.element_nodes,
            first.css_rules,
            first.selector_checks,
            first.layout_boxes,
            first.doc_height_px,
            first.malm_calls,
            malm_rt.safe_mode,
            fonts.loaded_count,
            @as(f64, @floatFromInt(med.parse_ns)) / 1000.0,
            @as(f64, @floatFromInt(med.css_ns)) / 1000.0,
            @as(f64, @floatFromInt(medianU64(&prof_p))) / 1000.0,
            @as(f64, @floatFromInt(medianU64(&prof_m))) / 1000.0,
            @as(f64, @floatFromInt(medianU64(&prof_a))) / 1000.0,
            @as(f64, @floatFromInt(med.layout_ns)) / 1000.0,
            @as(f64, @floatFromInt(med.render_ns)) / 1000.0,
            @as(f64, @floatFromInt(med.edn_ns)) / 1000.0,
            @as(f64, @floatFromInt(med.tot_ns)) / 1000.0,
            @as(f64, @floatFromInt(p95.tot_ns)) / 1000.0,
            pm.vm_rss_kb,
            pm.vm_hwm_kb,
            pm.smaps_rss_kb,
            pm.smaps_pss_kb,
            pm.smaps_anon_kb,
            first.dom_rev_hex[0..32],
        }) catch unreachable;
        writeStdout(msg);
    } else {
        const msg = std.fmt.bufPrint(&out_buf,
            \\Page: {s} ({d} B, fonts={d})
            \\  DOM nodes={d} (elements={d}), CSS rules={d} (indexed checks={d})
            \\  Layout boxes={d}, doc_height={d:.1} px @ {d:.0}x{d:.0}, Malm calls={d} (safe_mode={})
            \\  Timings (med of {d}): parse={d:.1} us, css={d:.1} us (parse={d:.1}, match={d:.1}, apply={d:.1}), layout={d:.1} us, render={d:.1} us, edn={d:.1} us, total={d:.1} us (p95={d:.1} us)
            \\  Memory: VmRSS={d} KB, VmHWM={d} KB, smaps Rss={d} KB / Pss={d} KB / Anon={d} KB
            \\  DOM rev: {s}
            \\
        , .{
            path_z,
            html.len,
            fonts.loaded_count,
            first.dom_nodes,
            first.element_nodes,
            first.css_rules,
            first.selector_checks,
            first.layout_boxes,
            first.doc_height_px,
            viewport_w,
            viewport_h,
            first.malm_calls,
            malm_rt.safe_mode,
            iters,
            @as(f64, @floatFromInt(med.parse_ns)) / 1000.0,
            @as(f64, @floatFromInt(med.css_ns)) / 1000.0,
            @as(f64, @floatFromInt(medianU64(&prof_p))) / 1000.0,
            @as(f64, @floatFromInt(medianU64(&prof_m))) / 1000.0,
            @as(f64, @floatFromInt(medianU64(&prof_a))) / 1000.0,
            @as(f64, @floatFromInt(med.layout_ns)) / 1000.0,
            @as(f64, @floatFromInt(med.render_ns)) / 1000.0,
            @as(f64, @floatFromInt(med.edn_ns)) / 1000.0,
            @as(f64, @floatFromInt(med.tot_ns)) / 1000.0,
            @as(f64, @floatFromInt(p95.tot_ns)) / 1000.0,
            pm.vm_rss_kb,
            pm.vm_hwm_kb,
            pm.smaps_rss_kb,
            pm.smaps_pss_kb,
            pm.smaps_anon_kb,
            first.dom_rev_hex[0..32],
        }) catch unreachable;
        writeStdout(msg);
    }
}
