const std = @import("std");

pub fn build(b: *std.Build) void {
    const target = b.standardTargetOptions(.{ .default_target = .{
        .cpu_arch = .aarch64,
        .os_tag = .linux,
        .abi = .musl,
    } });
    const optimize = b.standardOptimizeOption(.{ .preferred_optimize_mode = .safe });
    const virke = b.dependency("virke", .{ .target = target, .optimize = optimize });

    const mod = b.createModule(.{
        .root_source_file = b.path("src/main.zig"),
        .target = target,
        .optimize = optimize,
        .strip = optimize != .debug,
        .link_libc = false,
    });
    mod.addImport("sys", virke.module("sys"));
    mod.addImport("facts", virke.module("facts"));

    const exe = b.addExecutable(.{
        .name = "factd",
        .root_module = mod,
        .linkage = .static,
    });
    b.installArtifact(exe);

    const tmod = b.createModule(.{
        .root_source_file = b.path("src/main.zig"),
        .target = b.graph.host,
        .optimize = .debug,
        .link_libc = false,
    });
    tmod.addImport("sys", virke.module("sys"));
    tmod.addImport("facts", virke.module("facts"));
    const tests = b.addTest(.{ .root_module = tmod });
    const test_step = b.step("test", "Run factd unit and crash-consistency tests");
    test_step.dependOn(&b.addRunArtifact(tests).step);
}
