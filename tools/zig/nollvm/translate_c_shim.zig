//! Standalone translate-c shim for zig_nollvm builds.
//!
//! Translates rules_zig's standalone translate-c CLI:
//!   translate_c -fmodule-libs -o=<out.zig> --zig-lib=<lib> --target=<triple> -- <hdr> <c_flags...>
//! into a prebuilt `zig translate-c` invocation writing to `<out.zig>`, so that all
//! Zig compilation actions can run on our stripped libLLVM-free Zig 0.17.1 binary
//! while C header translation (e.g., sqlite3.h) stays 100% hermetic.
const std = @import("std");
const linux = std.os.linux;

pub fn main(init: std.process.Init) !void {
    const arena = init.arena.allocator();
    const args = try init.minimal.args.toSlice(arena);

    const zig_exe = std.process.Environ.getPosix(init.minimal.environ, "ZIG_BOOTSTRAP_EXE") orelse
        return error.MissingBootstrapZig;
    const zig_lib = std.process.Environ.getPosix(init.minimal.environ, "ZIG_BOOTSTRAP_LIB") orelse
        return error.MissingBootstrapLib;

    var out_path: ?[]const u8 = null;
    var target: ?[]const u8 = null;
    var after_sep: usize = args.len;

    var i: usize = 1;
    while (i < args.len) : (i += 1) {
        const a = args[i];
        if (std.mem.eql(u8, a, "--")) {
            after_sep = i + 1;
            break;
        } else if (std.mem.startsWith(u8, a, "-o=")) {
            out_path = a["-o=".len..];
        } else if (std.mem.eql(u8, a, "-o") and i + 1 < args.len) {
            i += 1;
            out_path = args[i];
        } else if (std.mem.startsWith(u8, a, "--target=")) {
            target = a["--target=".len..];
        }
    }

    const out_file_path = out_path orelse return error.MissingOutputPath;

    var cmd: std.ArrayListUnmanaged([]const u8) = .empty;
    try cmd.appendSlice(arena, &.{
        zig_exe,
        "translate-c",
        "--zig-lib-dir",
        zig_lib,
        "--cache-dir",
        "/tmp/zig-cache",
        "--global-cache-dir",
        "/tmp/zig-cache",
        "-lc",
    });
    if (target) |t| {
        try cmd.appendSlice(arena, &.{ "-target", t });
    }

    // Forward C header and preprocessor/include flags from after `--` via allowlist
    // so Clang driver-only flags (-nostdlibinc, --emulate=clang, etc.) are dropped cleanly.
    var header_file: ?[]const u8 = null;
    var j: usize = after_sep;
    while (j < args.len) : (j += 1) {
        const a = args[j];
        if (header_file == null and !std.mem.startsWith(u8, a, "-")) {
            header_file = a;
            continue;
        }
        if (std.mem.eql(u8, a, "-I") or std.mem.eql(u8, a, "-isystem") or std.mem.eql(u8, a, "-D") or std.mem.eql(u8, a, "-U")) {
            if (j + 1 < args.len) {
                try cmd.append(arena, a);
                j += 1;
                try cmd.append(arena, args[j]);
            }
            continue;
        }
        if ((std.mem.startsWith(u8, a, "-I") and a.len > 2) or
            (std.mem.startsWith(u8, a, "-isystem") and a.len > 8) or
            (std.mem.startsWith(u8, a, "-D") and a.len > 2) or
            (std.mem.startsWith(u8, a, "-U") and a.len > 2))
        {
            try cmd.append(arena, a);
            continue;
        }
        // Skip two-argument flags we don't forward so their value isn't mistaken for the header.
        if (std.mem.eql(u8, a, "-o") or std.mem.eql(u8, a, "-MF") or std.mem.eql(u8, a, "-MT") or
            std.mem.eql(u8, a, "-target") or std.mem.eql(u8, a, "-resource-dir") or
            std.mem.eql(u8, a, "--sysroot") or std.mem.eql(u8, a, "-include") or
            std.mem.eql(u8, a, "-x"))
        {
            j += 1;
            continue;
        }
    }
    if (header_file) |hf| {
        try cmd.append(arena, hf);
    }

    const res = try std.process.run(arena, init.io, .{
        .argv = cmd.items,
        .stdout_limit = .limited(64 * 1024 * 1024),
        .stderr_limit = .limited(4 * 1024 * 1024),
    });
    if (res.stderr.len > 0) {
        _ = linux.write(2, res.stderr.ptr, res.stderr.len);
    }
    switch (res.term) {
        .exited => |code| if (code != 0) std.process.exit(code),
        else => std.process.exit(1),
    }

    try std.Io.Dir.cwd().writeFile(init.io, .{
        .sub_path = out_file_path,
        .data = res.stdout,
    });
}
