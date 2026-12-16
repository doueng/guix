const std = @import("std");

pub fn build(b: *std.Build) void {
    const optimize = b.standardOptimizeOption(.{ .preferred_optimize_mode = .safe });
    // Accepted for Guix zig-build-system -Dtarget; sink target is fixed below for its glibc loader.
    _ = b.standardTargetOptions(.{});
    const pipewire = b.option([]const u8, "pipewire", "PipeWire prefix (has lib/libpipewire-0.3.so)");
    const glibc = b.option([]const u8, "glibc", "glibc prefix (has lib/ld-linux-aarch64.so.1)");

    if (pipewire != null and glibc != null) {
        const target = b.resolveTargetQuery(.{
            .cpu_arch = .aarch64,
            .os_tag = .linux,
            .abi = .gnu,
            .glibc_version = .{ .major = 2, .minor = 39, .patch = 0 },
            .dynamic_linker = .init(b.fmt("{s}/lib/ld-linux-aarch64.so.1", .{glibc.?})),
        });
        const exe = b.addExecutable(.{ .name = "beatdropd-pw", .root_module = b.createModule(.{
            .root_source_file = b.path("src/main.zig"),
            .target = target,
            .optimize = optimize,
            .link_libc = true,
            .strip = optimize != .debug,
        }) });
        const pw_lib = b.fmt("{s}/lib", .{pipewire.?});
        const libc_lib = b.fmt("{s}/lib", .{glibc.?});
        exe.root_module.addLibraryPath(.{ .cwd_relative = pw_lib });
        exe.root_module.addRPath(.{ .cwd_relative = pw_lib });
        exe.root_module.addRPath(.{ .cwd_relative = libc_lib });
        exe.root_module.linkSystemLibrary("pipewire-0.3", .{ .use_pkg_config = .no });
        b.installArtifact(exe);
    }

    const mockd = b.addExecutable(.{ .name = "beatdropd-mockd", .root_module = b.createModule(.{
        .root_source_file = b.path("src/mockd.zig"),
        .target = b.graph.host,
        .optimize = optimize,
    }) });
    b.step("mockd", "Build the stand-in daemon").dependOn(&b.addInstallArtifact(mockd, .{}).step);

    const tests = b.addTest(.{ .root_module = b.createModule(.{
        .root_source_file = b.path("src/main.zig"),
        .target = b.graph.host,
        .optimize = .debug,
    }) });
    const mock_tests = b.addTest(.{ .root_module = mockd.root_module });
    const step = b.step("test", "Run the unit tests");
    step.dependOn(&b.addRunArtifact(tests).step);
    step.dependOn(&b.addRunArtifact(mock_tests).step);
}
