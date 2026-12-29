const std = @import("std");

pub fn build(b: *std.Build) void {
    const target = b.standardTargetOptions(.{ .default_target = .{ .cpu_model = .native } });
    const optimize = b.standardOptimizeOption(.{ .preferred_optimize_mode = .ReleaseFast });
    const virke = b.dependency("virke", .{ .target = target, .optimize = optimize });
    const malm = b.dependency("malm", .{ .target = target, .optimize = optimize });
    const options = b.addOptions();
    options.addOption([]const u8, "pw_record", b.option([]const u8, "pw-record", "pw-record to capture with") orelse "pw-record");
    options.addOption([]const u8, "wtype", b.option([]const u8, "wtype", "wtype to type with") orelse "wtype");
    options.addOption([]const u8, "wl_copy", b.option([]const u8, "wl-copy", "wl-copy to write clipboard with") orelse "wl-copy");
    options.addOption([]const u8, "wl_paste", b.option([]const u8, "wl-paste", "wl-paste to read clipboard with") orelse "wl-paste");

    const mod = b.createModule(.{
        .root_source_file = b.path("src/main.zig"),
        .target = target,
        .optimize = optimize,
        .link_libc = true,
        .imports = &.{
            .{ .name = "sys", .module = virke.module("sys") },
            .{ .name = "facts", .module = virke.module("facts") },
            .{ .name = "options", .module = options.createModule() },
            .{ .name = "malm_neon_q8", .module = malm.module("malm_neon_q8") },
        },
    });
    const exe = b.addExecutable(.{ .name = "eko", .root_module = mod });
    b.installArtifact(exe);

    const tests = b.addTest(.{ .root_module = mod });
    const run_tests = b.addRunArtifact(tests);
    const test_step = b.step("test", "unit tests");
    test_step.dependOn(&run_tests.step);
    test_step.dependOn(@import("virke").guard(b, virke, &.{ "deps/virke", "deps/malm" }));
}
