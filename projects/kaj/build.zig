const std = @import("std");

pub fn build(b: *std.Build) void {
    const target = b.standardTargetOptions(.{ .default_target = .{ .abi = .musl, .cpu_model = .native } });
    const optimize = b.standardOptimizeOption(.{ .preferred_optimize_mode = .safe });

    const virke = b.dependency("virke", .{ .target = target, .optimize = optimize });
    const malm = b.dependency("malm", .{ .target = target, .optimize = optimize });
    const sys = virke.module("sys");
    const sgtg2 = virke.module("sgtg2");
    const malm_rt = virke.module("malm_rt");

    const mod = b.createModule(.{
        .root_source_file = b.path("src/main.zig"),
        .target = target,
        .optimize = optimize,
        .link_libc = false,
        .imports = &.{
            .{ .name = "sys", .module = sys },
            .{ .name = "sgtg2", .module = sgtg2 },
            .{ .name = "malm_rt", .module = malm_rt },
        },
    });
    addMalmImports(b, mod, malm_rt, malm);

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
        .link_libc = false,
        .imports = &.{
            .{ .name = "sys", .module = sys },
            .{ .name = "sgtg2", .module = sgtg2 },
            .{ .name = "malm_rt", .module = malm_rt },
        },
    });
    addMalmImports(b, tmod, malm_rt, malm);
    const tests = b.addTest(.{ .root_module = tmod });
    const run_tests = b.addRunArtifact(tests);
    const test_step = b.step("test", "Unit, Malm differential, OSC 7577, hints, and phone sync tests");
    test_step.dependOn(&run_tests.step);
    test_step.dependOn(@import("virke").guard(b, virke, &.{ "deps/virke", "deps/malm" }));

    const malm_bin = b.option([]const u8, "malm", "Path to malm binary") orelse "malm";
    const malm_step = b.step("malm", "Regenerate Zig modules from Malm sources");
    for (malm_modules) |m| {
        const gen = b.addSystemCommand(&.{ malm_bin, "emit-module", m[0], "-o", m[1], "--rt", "malm_rt" });
        gen.setCwd(b.path("."));
        gen.has_side_effects = true;
        malm_step.dependOn(&gen.step);
    }
}

fn addMalmImports(b: *std.Build, mod: *std.Build.Module, malm_rt: *std.Build.Module, malm: *std.Build.Dependency) void {
    mod.addImport("malm_dirty_clip", malm.module("malm_dirty_clip"));
    mod.addImport("malm_byte_ring", malm.module("malm_byte_ring"));
    mod.addImport("malm_ring_grid", malm.module("malm_ring_grid"));
    mod.addImport("malm_simd_ascii", malm.module("malm_simd_ascii"));
    for (malm_modules) |m| {
        mod.addImport(std.fs.path.stem(m[1]), b.createModule(.{
            .root_source_file = b.path(m[1]),
            .imports = &.{.{ .name = "malm_rt", .module = malm_rt }},
        }));
    }
}

pub const malm_modules = [_][2][]const u8{
    .{ "src/limits.malm", "src/limits.zig" },
    .{ "src/tabs.malm", "src/tabs_malm.zig" },
    .{ "src/phone_sync.malm", "src/phone_sync_malm.zig" },
    .{ "src/vt.malm", "src/vt_malm.zig" },
    .{ "src/kitty_gfx_core.malm", "src/kitty_gfx_core_malm.zig" },
    .{ "src/lifecycle_core.malm", "src/lifecycle_core_malm.zig" },
};
