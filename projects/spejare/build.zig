//! zig build puts build/spejare-gate next to the sources. The default mode is
//! safe, so Malm's runtime checks stay on.
const std = @import("std");

pub fn build(b: *std.Build) void {
    const main_mod = b.createModule(.{
        .root_source_file = b.path("zig/main.zig"),
        .target = b.standardTargetOptions(.{}),
        .optimize = b.option(std.builtin.OptimizeMode, "optimize", "build mode (default safe)") orelse .safe,
    });
    main_mod.addImport("spejare_gate_malm", b.createModule(.{ .root_source_file = b.path("zig/spejare_gate_malm.zig") }));
    const exe = b.addExecutable(.{ .name = "spejare-gate", .root_module = main_mod });
    b.getInstallStep().dependOn(&b.addInstallArtifact(exe, .{
        .dest_dir = .{ .override = .{ .custom = "../build" } },
    }).step);
}
