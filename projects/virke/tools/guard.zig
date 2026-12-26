const std = @import("std");

const skipped_dirs = [_][]const u8{ ".zig-cache", "zig-out", "zig-pkg", "deps", ".jj", ".jj-workspaces", ".git", "build", "rel", "node_modules" };

const min_line = 20;
const copy_share = 0.5;

const Module = struct { name: []const u8, lines: std.StringHashMapUnmanaged(void) };

var failures: usize = 0;

fn fail(comptime rule: []const u8, file: []const u8, comptime fmt: []const u8, args: anytype) void {
    failures += 1;
    std.debug.print("virke-guard: " ++ rule ++ ": {s}: " ++ fmt ++ "\n", .{file} ++ args);
}

fn significant(line: []const u8) ?[]const u8 {
    const t = std.mem.trim(u8, line, " \t\r");
    if (t.len < min_line or std.mem.startsWith(u8, t, "//")) return null;
    return t;
}

fn skippedDir(path: []const u8) bool {
    var it = std.mem.splitScalar(u8, path, '/');
    while (it.next()) |part| for (skipped_dirs) |d| if (std.mem.eql(u8, part, d)) return true;
    return false;
}

/// Whether `target`, relative to the directory of `file` (itself relative
/// to ROOT), leaves ROOT.
pub fn escapes(file: []const u8, target: []const u8) bool {
    if (std.mem.startsWith(u8, target, "/")) return true;
    var depth: isize = @intCast(std.mem.count(u8, file, "/"));
    var it = std.mem.splitScalar(u8, target, '/');
    while (it.next()) |part| {
        if (std.mem.eql(u8, part, "..")) {
            depth -= 1;
            if (depth < 0) return true;
        } else if (!std.mem.eql(u8, part, ".") and part.len > 0) depth += 1;
    }
    return false;
}

/// The path dependencies of a build.zig.zon that are not allowed, and
/// file:// URLs.
pub fn checkZon(file: []const u8, text: []const u8, allowed: []const []const u8) void {
    var lines = std.mem.splitScalar(u8, text, '\n');
    while (lines.next()) |line| {
        if (std.mem.indexOf(u8, line, ".path = \"")) |i| {
            const rest = line[i + 9 ..];
            const p = rest[0 .. std.mem.indexOfScalar(u8, rest, '"') orelse rest.len];
            for (allowed) |a| {
                if (std.mem.eql(u8, a, p)) break;
            } else fail("zon", file, "dependency by path \"{s}\"; pin a .url and .hash", .{p});
        }
        if (std.mem.indexOf(u8, line, "\"file://") != null)
            fail("zon", file, "dependency by file:// URL", .{});
    }
}

pub fn checkImports(file: []const u8, text: []const u8) void {
    for ([_][]const u8{ "@import(\"", "@embedFile(\"" }) |call| {
        var i: usize = 0;
        while (std.mem.indexOfPos(u8, text, i, call)) |at| {
            const start = at + call.len;
            const end = std.mem.indexOfScalarPos(u8, text, start, '"') orelse break;
            const target = text[start..end];
            if (std.mem.indexOfScalar(u8, target, '/') != null and escapes(file, target))
                fail("import", file, "\"{s}\" is outside the project; depend on its package", .{target});
            i = end;
        }
    }
}

pub fn checkBuild(file: []const u8, text: []const u8) void {
    var it = std.mem.splitScalar(u8, text, '"');
    var inside = false;
    while (it.next()) |s| : (inside = !inside) {
        if (!inside) continue;
        if (std.mem.startsWith(u8, s, "../") or std.mem.indexOf(u8, s, "/projects/") != null)
            fail("build", file, "\"{s}\" names another checkout; depend on its package", .{s});
    }
}

const bad_page_aligns = [_][]const u8{
    "[]align(16384)",
    "[*]align(16384)",
    "[]align(16 * 1024)",
    "[*]align(16 * 1024)",
    "[]align(std.heap.page_size_max)",
    "[*]align(std.heap.page_size_max)",
    "[*]align(fmt.PAGE_SIZE)",
    "[*]align(format.PAGE_SIZE)",
};

/// Flags pointer/slice alignments that assume Asahi's 16 KB host pages and panic
/// on 4 KB hosts like guix-builder; mmap pointers must align to `std.heap.page_size_min`.
pub fn scanPageAlign(file: []const u8, text: []const u8, ctx: anytype, comptime found: fn (@TypeOf(ctx), []const u8, []const u8) void) void {
    var lines = std.mem.splitScalar(u8, text, '\n');
    while (lines.next()) |line| {
        const code = if (std.mem.indexOf(u8, line, "//")) |i| line[0..i] else line;
        for (bad_page_aligns) |pat| {
            if (std.mem.indexOf(u8, code, pat) != null) {
                found(ctx, file, pat);
                break;
            }
        }
    }
}

fn reportPageAlign(_: void, file: []const u8, pat: []const u8) void {
    fail("page-align", file, "\"{s}\" assumes 16 KB host pages and panics on 4 KB hosts (guix-builder); use std.heap.page_size_min or --allow-page-align for M1-only hardware maps", .{pat});
}

fn pathAllowed(path: []const u8, allowed: []const []const u8) bool {
    for (allowed) |a| if (std.mem.eql(u8, a, path)) return true;
    return false;
}

const live_path_modules = [_][]const u8{ "runtime_ctx.zig", "paths.zig" };

const immutable_run_prefixes = [_][]const u8{
    "/run/current-system",
};

fn hasPathPrefix(s: []const u8, prefix: []const u8) bool {
    return std.mem.startsWith(u8, s, prefix) and (s.len == prefix.len or s[prefix.len] == '/');
}

/// Whether a string literal's contents name a mutable live system path.
pub fn isLivePath(s: []const u8) bool {
    for (immutable_run_prefixes) |imm| {
        if (hasPathPrefix(s, imm)) return false;
    }
    for ([_][]const u8{ "/run", "/sys/fs/bpf" }) |root| {
        if (hasPathPrefix(s, root)) return true;
    }
    return false;
}

/// Calls `found(file, literal)` for each string literal in `text` that names a
/// live path. Comments and character literals are skipped; a `\\` line is
/// a literal from there to its end.
pub fn scanLive(file: []const u8, text: []const u8, ctx: anytype, comptime found: fn (@TypeOf(ctx), []const u8, []const u8) void) void {
    var lines = std.mem.splitScalar(u8, text, '\n');
    while (lines.next()) |line| {
        var i: usize = 0;
        while (i < line.len) : (i += 1) {
            const c = line[i];
            if (c == '/' and i + 1 < line.len and line[i + 1] == '/') break;
            if (c == '\\' and i + 1 < line.len and line[i + 1] == '\\') {
                const s = line[i + 2 ..];
                if (isLivePath(s)) found(ctx, file, s);
                break;
            }
            if (c == '\'') {
                i += 1;
                while (i < line.len and line[i] != '\'') : (i += 1) {
                    if (line[i] == '\\') i += 1;
                }
                continue;
            }
            if (c != '"') continue;
            const start = i + 1;
            i = start;
            while (i < line.len and line[i] != '"') : (i += 1) {
                if (line[i] == '\\') i += 1;
            }
            const s = line[start..@min(i, line.len)];
            if (isLivePath(s)) found(ctx, file, s);
        }
    }
}

fn liveAllowed(path: []const u8, basename: []const u8, allowed: []const []const u8) bool {
    for (live_path_modules) |m| if (std.mem.eql(u8, basename, m)) return true;
    for (allowed) |a| if (std.mem.eql(u8, path, a)) return true;
    return false;
}

fn reportLive(_: void, file: []const u8, s: []const u8) void {
    fail("live", file, "\"{s}\" is a live system path; resolve it through virke's runtime_ctx (or the project's paths.zig)", .{s});
}

pub fn isCopy(gpa: std.mem.Allocator, module: *const Module, text: []const u8) !bool {
    const total = module.lines.count();
    if (total == 0) return false;
    var seen: std.StringHashMapUnmanaged(void) = .empty;
    defer seen.deinit(gpa);
    var lines = std.mem.splitScalar(u8, text, '\n');
    while (lines.next()) |line| {
        const t = significant(line) orelse continue;
        if (module.lines.contains(t)) try seen.put(gpa, t, {});
    }
    return @as(f64, @floatFromInt(seen.count())) >= copy_share * @as(f64, @floatFromInt(total));
}

pub fn loadModule(gpa: std.mem.Allocator, name: []const u8, text: []const u8) !Module {
    var m: Module = .{ .name = name, .lines = .empty };
    var lines = std.mem.splitScalar(u8, text, '\n');
    while (lines.next()) |line| if (significant(line)) |t| try m.lines.put(gpa, t, {});
    return m;
}

pub fn main(init: std.process.Init) !void {
    const gpa = init.arena.allocator();
    const io = init.io;
    const args = try init.minimal.args.toSlice(gpa);
    if (args.len < 3) {
        std.debug.print("usage: virke-guard ROOT VIRKE_SRC [--allow-path PATH]... [--allow-live FILE]... [--allow-page-align FILE]...\n", .{});
        std.process.exit(2);
    }
    var allowed: std.ArrayList([]const u8) = .empty;
    var allowed_live: std.ArrayList([]const u8) = .empty;
    var allowed_page_align: std.ArrayList([]const u8) = .empty;
    var a: usize = 3;
    while (a + 1 < args.len) : (a += 2) {
        if (std.mem.eql(u8, args[a], "--allow-path")) {
            try allowed.append(gpa, args[a + 1]);
        } else if (std.mem.eql(u8, args[a], "--allow-live")) {
            try allowed_live.append(gpa, args[a + 1]);
        } else if (std.mem.eql(u8, args[a], "--allow-page-align")) {
            try allowed_page_align.append(gpa, args[a + 1]);
        } else break;
    }

    const cwd = std.Io.Dir.cwd();
    var modules: std.ArrayList(Module) = .empty;
    {
        var src = try cwd.openDir(io, args[2], .{ .iterate = true });
        defer src.close(io);
        var it = src.iterate();
        while (try it.next(io)) |e| {
            if ((e.kind != .file and e.kind != .sym_link) or !std.mem.endsWith(u8, e.name, ".zig")) continue;
            if (e.kind == .sym_link) {
                const st = src.statFile(io, e.name, .{}) catch continue;
                if (st.kind != .file) continue;
            }
            const name = try gpa.dupe(u8, e.name);
            const text = try src.readFileAlloc(io, name, gpa, .limited(1 << 24));
            try modules.append(gpa, try loadModule(gpa, name, text));
        }
    }

    var root = try cwd.openDir(io, args[1], .{ .iterate = true });
    defer root.close(io);
    var walker = try root.walk(gpa);
    defer walker.deinit();
    var files: usize = 0;
    while (try walker.next(io)) |e| {
        if ((e.kind != .file and e.kind != .sym_link) or skippedDir(e.path)) continue;
        const is_zig = std.mem.endsWith(u8, e.basename, ".zig");
        const is_zon = std.mem.eql(u8, e.basename, "build.zig.zon");
        if (!is_zig and !is_zon) continue;
        if (e.kind == .sym_link) {
            const st = e.dir.statFile(io, e.basename, .{}) catch continue;
            if (st.kind != .file) continue;
        }
        const path = try gpa.dupe(u8, e.path);
        const text = try e.dir.readFileAlloc(io, e.basename, gpa, .limited(1 << 26));
        files += 1;
        if (is_zon) {
            checkZon(path, text, allowed.items);
            continue;
        }
        checkImports(path, text);
        if (std.mem.eql(u8, e.basename, "build.zig")) checkBuild(path, text);
        if (!liveAllowed(path, e.basename, allowed_live.items)) scanLive(path, text, {}, reportLive);
        if (!pathAllowed(path, allowed_page_align.items)) scanPageAlign(path, text, {}, reportPageAlign);
        for (modules.items) |*m| if (try isCopy(gpa, m, text))
            fail("copy", path, "repeats virke's {s}; import virke's module instead", .{m.name});
    }
    if (failures > 0) {
        std.debug.print("virke-guard: {d} problems in {d} files\n", .{ failures, files });
        std.process.exit(1);
    }
}

test "escapes: a path leaves the root only by more .. than depth" {
    try std.testing.expect(!escapes("src/a.zig", "../b.zig"));
    try std.testing.expect(escapes("src/a.zig", "../../b.zig"));
    try std.testing.expect(escapes("build.zig", "../snabb/runtime/main.zig"));
    try std.testing.expect(!escapes("src/x/a.zig", "./../y/../b.zig"));
    try std.testing.expect(escapes("a.zig", "/etc/x.zig"));
}

test "copy: most of a module's lines is a copy, a few shared lines are not" {
    const gpa = std.testing.allocator;
    var m = try loadModule(gpa, "sys.zig", "pub fn close(fd: fd_t) void {\n    _ = system.close(fd);\n}\npub fn write(fd: fd_t, bytes: []const u8) Error!usize {\n");
    defer m.lines.deinit(gpa);
    try std.testing.expect(try isCopy(gpa, &m, "pub fn close(fd: fd_t) void {\npub fn write(fd: fd_t, bytes: []const u8) Error!usize {\n"));
    try std.testing.expect(!try isCopy(gpa, &m, "pub fn close(fd: fd_t) void {\nconst other_line_here = 1234567;\n"));
    try std.testing.expect(!try isCopy(gpa, &m, "pub fn close(fd: fd_t) void {\npub fn close(fd: fd_t) void {\npub fn close(fd: fd_t) void {\npub fn close(fd: fd_t) void {\n"));
}

const guard_replay_seed: ?u64 = null;

test "PBT: scanLive reports exactly the live-path string literals in code, not in comments or char literals" {
    const seed = guard_replay_seed orelse blk: {
        var seed_bytes: [8]u8 = undefined;
        _ = std.os.linux.getrandom(&seed_bytes, 8, 0);
        break :blk std.mem.readInt(u64, &seed_bytes, .little);
    };
    errdefer std.debug.print("guard PBT seed: {d} (set guard_replay_seed to replay)\n", .{seed});
    var prng = std.Random.DefaultPrng.init(seed);
    const r = prng.random();
    const gpa = std.testing.allocator;
    const live = [_][]const u8{ "/run", "/run/", "/run/user/1000/x.sock", "/run/current-system-evil/sock", "/sys/fs/bpf", "/sys/fs/bpf/virke/map" };
    const not_live = [_][]const u8{ "/runner", "/tmp/run/x", "run/x", "/run/current-system", "/run/current-system/profile/share/fonts", "/run/current-system/profile/bin", "/sys/fs/bpfx", "/sys/fs", "", "a\\\"/run/b", "//run" };
    const Found = struct {
        list: std.ArrayList([]const u8) = .empty,
        fn add(self: *@This(), _: []const u8, s: []const u8) void {
            self.list.append(std.testing.allocator, s) catch @panic("oom");
        }
    };
    var reach_comment_hidden: usize = 0;
    var reach_multiline: usize = 0;
    for (0..400) |_| {
        var text: std.ArrayList(u8) = .empty;
        defer text.deinit(gpa);
        var want: std.ArrayList([]const u8) = .empty;
        defer want.deinit(gpa);
        const lines = r.uintLessThan(usize, 12);
        for (0..lines) |_| {
            const items = r.uintLessThan(usize, 5);
            var commented = false;
            for (0..items) |_| {
                const is_live = r.boolean();
                const s = if (is_live) live[r.uintLessThan(usize, live.len)] else not_live[r.uintLessThan(usize, not_live.len)];
                switch (r.uintLessThan(u8, 6)) {
                    0 => try text.appendSlice(gpa, " x = y / 2; "),
                    1 => try text.appendSlice(gpa, " c = '\"'; "),
                    2 => {
                        try text.appendSlice(gpa, " // ");
                        commented = true;
                    },
                    3 => if (!commented) {
                        try text.appendSlice(gpa, " \\\\");
                        try text.appendSlice(gpa, s);
                        if (is_live) {
                            try want.append(gpa, s);
                            reach_multiline += 1;
                        }
                        break;
                    },
                    else => {
                        try text.append(gpa, '"');
                        try text.appendSlice(gpa, s);
                        try text.append(gpa, '"');
                        if (is_live and !commented) try want.append(gpa, s);
                        if (is_live and commented) reach_comment_hidden += 1;
                    },
                }
            }
            try text.append(gpa, '\n');
        }
        var found: Found = .{};
        defer found.list.deinit(gpa);
        scanLive("f.zig", text.items, &found, Found.add);
        try std.testing.expectEqual(want.items.len, found.list.items.len);
        for (want.items, found.list.items) |w, f| try std.testing.expectEqualStrings(w, f);
    }
    try std.testing.expect(reach_comment_hidden > 0 and reach_multiline > 0);
}

test "scanPageAlign catches 16 KB mmap pointer alignments and allows page_size_min and comments" {
    const Found = struct {
        count: usize = 0,
        fn add(self: *@This(), _: []const u8, _: []const u8) void {
            self.count += 1;
        }
    };
    var bad: Found = .{};
    scanPageAlign("src/facts/ring.zig",
        \\const base: [*]align(fmt.PAGE_SIZE) u8 = @ptrFromInt(rc);
        \\const slice: []align(16384) u8 = mapped;
        \\const maxp: [*]align(std.heap.page_size_max) u8 = @ptrFromInt(rc);
    , &bad, Found.add);
    try std.testing.expectEqual(@as(usize, 3), bad.count);

    var ok: Found = .{};
    scanPageAlign("src/facts/ring.zig",
        \\// const old: [*]align(fmt.PAGE_SIZE) u8 = @ptrFromInt(rc);
        \\const base: [*]align(std.heap.page_size_min) u8 = @ptrFromInt(rc);
        \\var raw: [fmt.PAGE_SIZE]u8 align(fmt.PAGE_SIZE) = undefined;
    , &ok, Found.add);
    try std.testing.expectEqual(@as(usize, 0), ok.count);
}
