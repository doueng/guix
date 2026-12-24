//! zig build: build/libutkik_core.so (the C ABI, zig/ffi.zig) and
//! build/utkik-core (the same ABI as a line protocol, zig/main.zig, for snabb,
//! which is static and cannot load the library). zig build test runs both
//! files' tests. Zig 0.17.1; the default mode is safe (ReleaseSafe), so the
//! Malm runtime checks stay on.
const std = @import("std");

pub fn build(b: *std.Build) void {
    const target = b.standardTargetOptions(.{});
    const optimize = b.option(std.builtin.OptimizeMode, "optimize", "build mode (default safe)") orelse .safe;
    const out_dir: std.Build.InstallDir = .{ .custom = "../build" };

    const malm_rt = b.createModule(.{ .root_source_file = b.path("zig/malm_rt.zig") });
    const core_malm = b.createModule(.{
        .root_source_file = b.path("zig/utkik_core_malm.zig"),
        .imports = &.{.{ .name = "malm_rt", .module = malm_rt }},
    });
    const imports: []const std.Build.Module.Import = &.{.{ .name = "utkik_core_malm", .module = core_malm }};

    const lib = b.addLibrary(.{
        .linkage = .dynamic,
        .name = "utkik_core",
        .root_module = b.createModule(.{
            .root_source_file = b.path("zig/ffi.zig"),
            .target = target,
            .optimize = optimize,
            .imports = imports,
        }),
    });
    b.getInstallStep().dependOn(&b.addInstallArtifact(lib, .{
        .dest_dir = .{ .override = out_dir },
        .dest_sub_path = "libutkik_core.so",
    }).step);

    const main_mod = b.createModule(.{
        .root_source_file = b.path("zig/main.zig"),
        .target = target,
        .optimize = optimize,
        .imports = imports,
    });
    const exe = b.addExecutable(.{ .name = "utkik-core", .root_module = main_mod });
    b.getInstallStep().dependOn(&b.addInstallArtifact(exe, .{
        .dest_dir = .{ .override = out_dir },
    }).step);

    const test_step = b.step("test", "the C ABI and protocol tests");
    test_step.dependOn(&b.addRunArtifact(b.addTest(.{ .root_module = main_mod })).step);
}
