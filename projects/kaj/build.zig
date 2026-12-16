const std = @import("std");

pub fn build(b: *std.Build) void {
    const target = b.standardTargetOptions(.{ .default_target = .{ .abi = .musl, .cpu_model = .native } });
    const optimize = b.standardOptimizeOption(.{ .preferred_optimize_mode = .safe });

    const virke = b.dependency("virke", .{ .target = target, .optimize = optimize });
    const sys = virke.module("sys");
    const sgtg2 = virke.module("sgtg2");

    const ghostty_vt = b.option([]const u8, "ghostty-vt", "Optional libghostty-vt prefix for C VT parser linkage");
    const opts = b.addOptions();
    opts.addOption(bool, "has_ghostty_vt", ghostty_vt != null);

    const mod = b.createModule(.{
        .root_source_file = b.path("src/main.zig"),
        .target = target,
        .optimize = optimize,
        .link_libc = true,
        .imports = &.{
            .{ .name = "sys", .module = sys },
            .{ .name = "sgtg2", .module = sgtg2 },
            .{ .name = "kaj_options", .module = opts.createModule() },
        },
    });
    if (ghostty_vt) |gvt| {
        mod.addIncludePath(.{ .cwd_relative = b.pathJoin(&.{ gvt, "include" }) });
        mod.addObjectFile(.{ .cwd_relative = b.pathJoin(&.{ gvt, "lib/libghostty-vt.a" }) });
    }

    const exe = b.addExecutable(.{
        .name = "kaj",
        .root_module = mod,
        .linkage = .static,
    });
    b.installArtifact(exe);

    const tmod = b.createModule(.{
        .root_source_file = b.path("src/tests.zig"),
        .target = target,
        .optimize = optimize,
        .link_libc = true,
        .imports = &.{
            .{ .name = "sys", .module = sys },
            .{ .name = "sgtg2", .module = sgtg2 },
            .{ .name = "kaj_options", .module = opts.createModule() },
        },
    });
    const tests = b.addTest(.{ .root_module = tmod });
    const run_tests = b.addRunArtifact(tests);
    const test_step = b.step("test", "Unit, Malm differential, OSC 7577, hints, and phone sync tests");
    test_step.dependOn(&run_tests.step);
    test_step.dependOn(@import("virke").guard(b, virke, &.{"deps/virke"}));

    const malm_bin = b.option([]const u8, "malm", "Path to malm binary") orelse "malm";
    const malm_step = b.step("malm", "Regenerate Zig modules from Malm sources");
    for (malm_modules) |m| {
        const gen = b.addSystemCommand(&.{ malm_bin, "emit-module", m[0], "-o", m[1] });
        gen.setCwd(b.path("."));
        gen.has_side_effects = true;
        malm_step.dependOn(&gen.step);
    }
}

pub const malm_modules = [_][2][]const u8{
    .{ "src/limits.malm", "src/limits.zig" },
    .{ "src/tabs.malm", "src/tabs_malm.zig" },
    .{ "src/phone_sync.malm", "src/phone_sync_malm.zig" },
};
