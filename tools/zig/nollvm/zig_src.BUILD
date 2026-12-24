load("@bazel_skylib//rules:write_file.bzl", "write_file")
load("@rules_zig//zig:defs.bzl", "zig_binary", "zig_library")

package(default_visibility = ["//visibility:public"])

write_file(
    name = "build_options_zig",
    out = "build_options.zig",
    content = [
        'const std = @import("std");',
        "pub const mem_leak_frames: u32 = 0;",
        "pub const have_llvm: bool = false;",
        "pub const llvm_has_m68k: bool = false;",
        "pub const llvm_has_csky: bool = false;",
        "pub const llvm_has_arc: bool = false;",
        "pub const llvm_has_xtensa: bool = false;",
        "pub const debug_gpa: bool = false;",
        "pub const dev = enum { full, bootstrap }.full;",
        "pub const io_mode = enum { threaded, evented }.threaded;",
        "pub const value_interpret_mode = enum { direct, by_name }.direct;",
        'pub const version: [:0]const u8 = "0.17.1";',
        "pub const semver: std.SemanticVersion = .{ .major = 0, .minor = 17, .patch = 1 };",
        "pub const enable_debug_extensions: bool = false;",
        "pub const enable_logging: bool = false;",
        "pub const enable_tracy: bool = false;",
        "pub const enable_tracy_callstack: bool = false;",
        "pub const enable_tracy_allocation: bool = false;",
        "pub const tracy_callstack_depth: u32 = 6;",
        "pub const value_tracing: bool = false;",
    ],
)

zig_library(
    name = "build_options",
    main = ":build_options_zig",
)

# Pure-Zig 0.17.1 compiler with have_llvm = false (zero libLLVM, zero libclang, zero lld).
# Built via our own bc_split + hermetic-llvm 16-shard parallel pipeline!
zig_binary(
    name = "zig_nollvm_raw",
    main = "src/main.zig",
    srcs = glob(
        ["src/**/*.zig"],
        exclude = ["src/main.zig"],
    ),
    extra_srcs = glob(
        ["src/**"],
        exclude = ["src/**/*.zig"],
        allow_empty = True,
    ),
    linkopts = ["-Wl,-z,stack-size=48234496"],
    strip_debug_symbols = True,
    deps = [":build_options"],
)

# Stripped lib/ tree: keeps std, compiler_rt, compiler, c, zig.h, and include (drops 171 MB multi-OS lib/libc and 13 MB libcxx
# since hermetic-llvm supplies musl/glibc/libc++).
filegroup(
    name = "stripped_lib_srcs",
    srcs = glob(
        [
            "lib/std/**",
            "lib/compiler/**",
            "lib/compiler_rt/**",
            "lib/c/**",
            "lib/compiler_rt.zig",
            "lib/c.zig",
            "lib/fuzzer.zig",
            "lib/ubsan_rt.zig",
            "lib/zig.h",
            "lib/include/**",
            "lib/init/**",
        ],
        allow_empty = True,
    ),
)

exports_files(["lib/zig.h"])
