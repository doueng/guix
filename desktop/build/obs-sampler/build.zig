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
    const virke = b.dependency("virke", .{ .target = target, .optimize = optimize });
    // j313-schedd's map handoff protocol, shared source rather than a copy; Guix passes its store path.
    const handoff_src: std.Build.LazyPath = if (b.option([]const u8, "handoff", "path to j313-sched's src/handoff.zig")) |p|
        .{ .cwd_relative = p }
    else
        b.path("../j313-sched/src/handoff.zig");
    const sched_policy_core_malm = b.createModule(.{ .root_source_file = b.path("src/sched_policy_core_malm.zig") });

    const mod = b.createModule(.{
        .root_source_file = b.path("src/main.zig"),
        .target = target,
        .optimize = optimize,
        .strip = optimize != .debug,
        .link_libc = true,
    });
    mod.addImport("facts", virke.module("facts"));
    mod.addImport("sched_policy_core_malm", sched_policy_core_malm);
    mod.addImport("j313_handoff", b.createModule(.{ .root_source_file = handoff_src }));
    mod.addCSourceFile(.{ .file = .{ .cwd_relative = b.fmt("{s}/sqlite3.c", .{sqlite}) }, .flags = flags });
    const exe = b.addExecutable(.{ .name = "obs-sampler", .root_module = mod });
    b.installArtifact(exe);

    const tmod = b.createModule(.{
        .root_source_file = b.path("src/main.zig"),
        .target = target,
        .optimize = .debug,
        .link_libc = true,
    });
    tmod.addImport("facts", virke.module("facts"));
    tmod.addImport("sched_policy_core_malm", sched_policy_core_malm);
    tmod.addImport("j313_handoff", b.createModule(.{ .root_source_file = handoff_src }));
    tmod.addCSourceFile(.{ .file = .{ .cwd_relative = b.fmt("{s}/sqlite3.c", .{sqlite}) }, .flags = flags });
    const tests = b.addTest(.{ .root_module = tmod });
    b.step("test", "Run the unit tests").dependOn(&b.addRunArtifact(tests).step);
}
