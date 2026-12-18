const std = @import("std");

pub fn build(b: *std.Build) void {
    const target = b.standardTargetOptions(.{ .default_target = .{
        .cpu_arch = .aarch64,
        .os_tag = .linux,
        .abi = .musl,
        .cpu_model = .{ .explicit = &std.Target.aarch64.cpu.apple_m1 },
    } });
    const optimize = b.standardOptimizeOption(.{ .preferred_optimize_mode = .safe });
    const virke = b.dependency("virke", .{ .target = target, .optimize = optimize });
    const mod = b.createModule(.{
        .root_source_file = b.path("src/main.zig"),
        .target = target,
        .optimize = optimize,
        .strip = optimize != .debug,
    });
    mod.addImport("facts", virke.module("facts"));
    const exe = b.addExecutable(.{ .name = "roder", .root_module = mod });
    b.installArtifact(exe);

    const virke_host = b.dependency("virke", .{ .target = b.graph.host, .optimize = .debug });
    const tmod = b.createModule(.{
        .root_source_file = b.path("src/main.zig"),
        .target = b.graph.host,
        .optimize = .debug,
    });
    tmod.addImport("facts", virke_host.module("facts"));
    const tests = b.addTest(.{ .root_module = tmod });
    const run_tests = b.addRunArtifact(tests);
    b.step("test", "Run the unit tests").dependOn(&run_tests.step);
}
