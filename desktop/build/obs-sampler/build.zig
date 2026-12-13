//! zig build -Dsqlite=DIR   -> zig-out/bin/obs-sampler (ReleaseSafe, static musl)
//! zig build test -Dsqlite=DIR
//! DIR holds SQLite's amalgamation, sqlite3.c and sqlite3.h (Guix's sqlite
//! source; the package unpacks it, a test does too).
const std = @import("std");

pub fn build(b: *std.Build) void {
    const target = b.standardTargetOptions(.{ .default_target = .{
        .cpu_arch = .aarch64,
        .os_tag = .linux,
        .abi = .musl,
    } });
    const optimize = b.standardOptimizeOption(.{ .preferred_optimize_mode = .safe });
    const sqlite = b.option([]const u8, "sqlite", "directory of sqlite3.c") orelse "sqlite";
    const flags = &.{ "-DSQLITE_THREADSAFE=0", "-DSQLITE_OMIT_LOAD_EXTENSION", "-DSQLITE_DQS=0", "-DSQLITE_DEFAULT_MEMSTATUS=0" };

    const mod = b.createModule(.{
        .root_source_file = b.path("src/main.zig"),
        .target = target,
        .optimize = optimize,
        .strip = optimize != .debug,
        .link_libc = true,
    });
    mod.addCSourceFile(.{ .file = .{ .cwd_relative = b.fmt("{s}/sqlite3.c", .{sqlite}) }, .flags = flags });
    const exe = b.addExecutable(.{ .name = "obs-sampler", .root_module = mod });
    b.installArtifact(exe);

    const tmod = b.createModule(.{
        .root_source_file = b.path("src/main.zig"),
        .target = target,
        .optimize = .debug,
        .link_libc = true,
    });
    tmod.addCSourceFile(.{ .file = .{ .cwd_relative = b.fmt("{s}/sqlite3.c", .{sqlite}) }, .flags = flags });
    const tests = b.addTest(.{ .root_module = tmod });
    b.step("test", "Run the unit tests").dependOn(&b.addRunArtifact(tests).step);
}
