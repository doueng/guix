const std = @import("std");

/// ane-d: a small inference daemon for the Apple M1 Neural Engine.
/// One static aarch64 binary, build/bin/ane-d (zig build install --prefix build).
pub fn build(b: *std.Build) void {
    const target = b.standardTargetOptions(.{ .default_target = .{ .cpu_model = .native } });
    const optimize = b.standardOptimizeOption(.{ .preferred_optimize_mode = .ReleaseSafe });
    const virke = b.dependency("virke", .{ .target = target, .optimize = optimize });

    const mod = b.createModule(.{
        .root_source_file = b.path("src/main.zig"),
        .target = target,
        .optimize = optimize,
        .link_libc = true,
    });
    mod.addImport("governor_core_malm", b.createModule(.{ .root_source_file = b.path("src/governor_core_malm.zig") }));
    const exe = b.addExecutable(.{ .name = "ane-d", .root_module = mod });
    b.installArtifact(exe);

    const tests = b.addTest(.{ .root_module = mod });
    const run_tests = b.addRunArtifact(tests);
    const test_step = b.step("test", "unit tests (no device)");
    test_step.dependOn(&run_tests.step);
    test_step.dependOn(@import("virke").guard(b, virke, &.{}));

    const malm_bin = b.option([]const u8, "malm", "Path to malm binary") orelse "malm";
    const malm_step = b.step("malm", "Regenerate Zig modules from Malm sources");
    for (malm_modules) |m| {
        const gen = b.addSystemCommand(&.{ malm_bin, "emit-module", m[0], "-o", m[1] });
        malm_step.dependOn(&gen.step);
    }
}

/// Checked-in Zig emitted from Malm; check.sh fails when one is stale.
pub const malm_modules = [_][2][]const u8{
    .{ "src/governor_core.malm", "src/governor_core_malm.zig" },
};
