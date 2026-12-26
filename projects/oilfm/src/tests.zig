const std = @import("std");
const linux = std.os.linux;
const sys = @import("sys");
const tern = @import("tern_vim");
const uri = @import("uri.zig");
const listing = @import("listing.zig");
const plan_mod = @import("plan.zig");
const exec_mod = @import("exec.zig");
const session_mod = @import("session.zig");
const plan_core = @import("plan_core_malm");
const session_core = @import("session_core_malm");

fn mkTempDir(alloc: std.mem.Allocator, tag: []const u8) ![]u8 {
    const pid = linux.getpid();
    const ns = sys.monotonicNs();
    const path = try std.fmt.allocPrint(alloc, "/tmp/oilfm-test-{s}-{d}-{d}", .{ tag, pid, ns });
    var z: [sys.max_path_bytes]u8 = undefined;
    @memcpy(z[0..path.len], path);
    z[path.len] = 0;
    try sys.mkdirZ(@ptrCast(&z), 0o700);
    return path;
}

fn writeTestFile(path: []const u8, body: []const u8) !void {
    const fd = try sys.open(path, .{ .ACCMODE = .WRONLY, .CREAT = true, .TRUNC = true, .CLOEXEC = true }, 0o644);
    defer sys.close(fd);
    _ = try sys.write(fd, body);
}

fn fileExists(path: []const u8) bool {
    _ = sys.fstatat(linux.AT.FDCWD, path, linux.AT.SYMLINK_NOFOLLOW) catch return false;
    return true;
}

test "uri: file:// encode/decode and text/uri-list roundtrip" {
    const alloc = std.testing.allocator;
    const paths = [_][]const u8{
        "/home/engstrand/My Notes/hello world.txt",
        "/tmp/100%_ok.png",
    };
    const payload = try uri.formatUriList(alloc, &paths);
    defer alloc.free(payload);

    var parsed = try uri.parseUriList(alloc, payload);
    defer {
        for (parsed.items) |p| alloc.free(p);
        parsed.deinit(alloc);
    }
    try std.testing.expectEqual(@as(usize, 2), parsed.items.len);
    try std.testing.expectEqualStrings(paths[0], parsed.items[0]);
    try std.testing.expectEqualStrings(paths[1], parsed.items[1]);

    // Rejects NUL and non-file URIs.
    try std.testing.expect((try uri.decodeFileUri(alloc, "https://example.com/a.png")) == null);
    try std.testing.expect((try uri.decodeFileUri(alloc, "file:///tmp/bad%00name")) == null);
    const lh = (try uri.decodeFileUri(alloc, "file://localhost/tmp/ok.txt")).?;
    defer alloc.free(lh);
    try std.testing.expectEqualStrings("/tmp/ok.txt", lh);
}

test "plan + exec: rename swap cycle, create nested, copy, and delete to Trash" {
    const alloc = std.testing.allocator;
    const root = try mkTempDir(alloc, "cycle");
    defer alloc.free(root);

    const a_path = try listing.joinPath(alloc, root, "a.txt");
    defer alloc.free(a_path);
    const b_path = try listing.joinPath(alloc, root, "b.txt");
    defer alloc.free(b_path);
    const c_path = try listing.joinPath(alloc, root, "c.txt");
    defer alloc.free(c_path);
    try writeTestFile(a_path, "AAA");
    try writeTestFile(b_path, "BBB");
    try writeTestFile(c_path, "CCC");

    var snap: listing.Snapshot = .{};
    defer snap.deinit(alloc);
    const ds = try snap.readDir(alloc, root, false, .name);
    try std.testing.expectEqual(@as(usize, 3), ds.entries.items.len);

    // Swap a.txt <-> b.txt, delete c.txt, copy a.txt -> a_copy.txt, create nested sub/new.txt.
    const id_a = ds.entries.items[0].id;
    const id_b = ds.entries.items[1].id;
    const edited = try std.fmt.allocPrint(
        alloc,
        "/{d} b.txt\n/{d} a.txt\n/{d} a_copy.txt\nsub/new.txt\nnewdir/\n",
        .{ id_a, id_b, id_a },
    );
    defer alloc.free(edited);

    const bufs = [_]plan_mod.DirBuffer{.{ .dir = root, .text = edited }};
    var res = try plan_mod.computePlan(alloc, &snap, &bufs);
    defer res.deinit(alloc);
    try std.testing.expectEqual(@as(usize, 0), res.errors.items.len);
    try std.testing.expect(res.hasDeletes());

    // Unconfirmed plan must be refused and touch nothing.
    try std.testing.expectError(error.PlanRefused, exec_mod.executePlan(alloc, &snap, &res, false));
    try std.testing.expect(fileExists(c_path));

    // Confirm and apply.
    try exec_mod.executePlan(alloc, &snap, &res, true);
    try std.testing.expect(!fileExists(c_path));

    // Verify swapped contents.
    const fd_b = try sys.open(b_path, .{ .ACCMODE = .RDONLY, .CLOEXEC = true }, 0);
    defer sys.close(fd_b);
    var rb: [8]u8 = undefined;
    const nb = try sys.read(fd_b, &rb);
    try std.testing.expectEqualStrings("AAA", rb[0..nb]);

    const fd_a = try sys.open(a_path, .{ .ACCMODE = .RDONLY, .CLOEXEC = true }, 0);
    defer sys.close(fd_a);
    const na = try sys.read(fd_a, &rb);
    try std.testing.expectEqualStrings("BBB", rb[0..na]);

    const copy_p = try listing.joinPath(alloc, root, "a_copy.txt");
    defer alloc.free(copy_p);
    try std.testing.expect(fileExists(copy_p));

    const nested_p = try listing.joinPath(alloc, root, "sub/new.txt");
    defer alloc.free(nested_p);
    try std.testing.expect(fileExists(nested_p));
}

test "plan: refuses duplicates, dot names, hidden collisions, and type flips" {
    const alloc = std.testing.allocator;
    const root = try mkTempDir(alloc, "refuse");
    defer alloc.free(root);

    const f1 = try listing.joinPath(alloc, root, "one.txt");
    defer alloc.free(f1);
    const hid = try listing.joinPath(alloc, root, ".secret");
    defer alloc.free(hid);
    try writeTestFile(f1, "1");
    try writeTestFile(hid, "s");

    var snap: listing.Snapshot = .{};
    defer snap.deinit(alloc);
    const ds = try snap.readDir(alloc, root, false, .name);
    const id1 = ds.entries.items[0].id;

    // Duplicate + hidden collision + file->dir flip + ..
    const bad = try std.fmt.allocPrint(alloc, "/{d} one.txt/\n.secret\n..\n", .{id1});
    defer alloc.free(bad);
    const bufs = [_]plan_mod.DirBuffer{.{ .dir = root, .text = bad }};
    var res = try plan_mod.computePlan(alloc, &snap, &bufs);
    defer res.deinit(alloc);
    try std.testing.expect(res.errors.items.len >= 3);
    try std.testing.expectEqual(@as(usize, 0), res.ops.items.len);
}

test "session: Tern Vim editing, concealed IDs, :w confirm, and image drop staging" {
    const alloc = std.testing.allocator;
    const root = try mkTempDir(alloc, "sess");
    defer alloc.free(root);

    const f1 = try listing.joinPath(alloc, root, "alpha.txt");
    defer alloc.free(f1);
    try writeTestFile(f1, "hello");

    var sess = try session_mod.Session.init(alloc, root);
    defer sess.deinit();

    // Cursor must be past concealed `/1 ` prefix.
    const w = sess.ed.win();
    try std.testing.expect(w.cursor >= 3);

    // Rename alpha.txt -> beta.txt via Vim `cw` + `beta` + ESC + `:w` + ENTER + `y`.
    for ("cwbeta") |ch| _ = try sess.handleKey(ch);
    _ = try sess.handleKey(tern.keys.esc);
    for (":w") |ch| _ = try sess.handleKey(ch);
    _ = try sess.handleKey(tern.keys.enter);
    try std.testing.expectEqual(session_core.OverlayState.confirm, sess.overlay);
    _ = try sess.handleKey('y');
    try std.testing.expectEqual(session_core.OverlayState.none, sess.overlay);

    const beta = try listing.joinPath(alloc, root, "beta.txt");
    defer alloc.free(beta);
    try std.testing.expect(fileExists(beta));
    try std.testing.expect(!fileExists(f1));

    // Stage a dropped PNG image from Chrome and confirm with Enter (no deletes -> Enter allowed).
    try sess.stageDropImage("png", "\x89PNG\r\n\x1a\nDEMO");
    try std.testing.expectEqual(session_core.OverlayState.confirm, sess.overlay);
    _ = try sess.handleKey(tern.keys.enter);
    try std.testing.expectEqual(session_core.OverlayState.none, sess.overlay);
    try std.testing.expectEqual(@as(usize, 2), sess.snap.dirs.get(root).?.entries.items.len);
}
