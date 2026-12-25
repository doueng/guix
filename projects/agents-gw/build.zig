//! For work without Bazel: `zig build test`. BUILD.bazel is what the checks run.
const std = @import("std");

pub fn build(b: *std.Build) void {
    const target = b.standardTargetOptions(.{ .default_target = .{ .abi = .musl } });
    const optimize = b.standardOptimizeOption(.{ .preferred_optimize_mode = .safe });
    const virke = b.dependency("virke", .{ .target = target, .optimize = optimize });

    const malm = b.option([]const u8, "malm", "Path to the malm binary") orelse "malm";
    const emit = b.addSystemCommand(&.{ malm, "emit-module" });
    emit.addFileArg(b.path("malm/amp_session.malm"));
    emit.addArg("-o");
    const core = b.createModule(.{
        .root_source_file = emit.addOutputFileArg("amp_session_malm.zig"),
        .imports = &.{.{ .name = "malm_rt", .module = virke.module("malm_rt") }},
    });
    emit.addArgs(&.{ "--rt", "malm_rt" });

    const imports: []const std.Build.Module.Import = &.{
        .{ .name = "sys", .module = virke.module("sys") },
        .{ .name = "amp_session_malm", .module = core },
    };
    const exe = b.addExecutable(.{ .name = "agents-gw", .linkage = .static, .root_module = b.createModule(.{
        .root_source_file = b.path("src/main.zig"),
        .target = target,
        .optimize = optimize,
        .imports = imports,
    }) });
    b.installArtifact(exe);

    const tests = b.addTest(.{ .root_module = b.createModule(.{
        .root_source_file = b.path("src/tests.zig"),
        .target = target,
        .optimize = optimize,
        .imports = imports,
    }) });
    tests.root_module.addAnonymousImport("amp1_golden", .{
        .root_source_file = .{ .cwd_relative = b.pathFromRoot("../agents-ios/Tests/amp1_golden.zig") },
    });
    b.step("test", "Wire vectors, loopback and simulation").dependOn(&b.addRunArtifact(tests).step);
}
