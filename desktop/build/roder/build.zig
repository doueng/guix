//! zig build             -> zig-out/bin/roder (ReleaseSafe, static musl, M1)
//! zig build test        -> unit tests
//! The engine's microbenchmarks are their own package, bench/, so this one
//! (and the Guix package) has no dependencies: cd bench && zig build bench.
const std = @import("std");

pub fn build(b: *std.Build) void {
    const target = b.standardTargetOptions(.{ .default_target = .{
        .cpu_arch = .aarch64,
        .os_tag = .linux,
        .abi = .musl,
        .cpu_model = .{ .explicit = &std.Target.aarch64.cpu.apple_m1 },
    } });
    const optimize = b.standardOptimizeOption(.{ .preferred_optimize_mode = .safe });
    const mod = b.createModule(.{
        .root_source_file = b.path("src/main.zig"),
        .target = target,
        .optimize = optimize,
        .strip = optimize != .debug,
    });
    const exe = b.addExecutable(.{ .name = "roder", .root_module = mod });
    b.installArtifact(exe);

    const tests = b.addTest(.{ .root_module = b.createModule(.{
        .root_source_file = b.path("src/main.zig"),
        .target = b.graph.host,
        .optimize = .debug,
    }) });
    const run_tests = b.addRunArtifact(tests);
    b.step("test", "Run the unit tests").dependOn(&run_tests.step);
}
