const std = @import("std");

pub fn build(b: *std.Build) void {
    const target = b.standardTargetOptions(.{ .default_target = .{
        .cpu_arch = .aarch64,
        .os_tag = .linux,
        .abi = .musl,
    } });
    const optimize = b.standardOptimizeOption(.{ .preferred_optimize_mode = .safe });
    // j313-schedd's map handoff protocol, shared source rather than a copy; Guix passes its store path.
    const handoff_src: std.Build.LazyPath = if (b.option([]const u8, "handoff", "path to j313-sched's src/handoff.zig")) |p|
        .{ .cwd_relative = p }
    else
        b.path("../j313-sched/src/handoff.zig");
    const handoff = b.createModule(.{ .root_source_file = handoff_src });
    const policy_malm = b.createModule(.{ .root_source_file = b.path("src/policy_malm.zig") });

    const mod = b.createModule(.{
        .root_source_file = b.path("src/main.zig"),
        .target = target,
        .optimize = optimize,
        .strip = optimize != .debug,
    });
    mod.addImport("j313_handoff", handoff);
    mod.addImport("policy_malm", policy_malm);
    const exe = b.addExecutable(.{ .name = "root-helper", .root_module = mod });
    b.installArtifact(exe);

    const tmod = b.createModule(.{
        .root_source_file = b.path("src/main.zig"),
        .target = b.graph.host,
        .optimize = .debug,
    });
    tmod.addImport("j313_handoff", handoff);
    tmod.addImport("policy_malm", policy_malm);
    const tests = b.addTest(.{ .root_module = tmod });
    b.step("test", "Run the unit tests").dependOn(&b.addRunArtifact(tests).step);
}
