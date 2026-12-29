const std = @import("std");

pub fn build(b: *std.Build) void {
    const target = b.standardTargetOptions(.{ .default_target = .{ .abi = .musl, .cpu_model = .native } });
    const optimize = b.standardOptimizeOption(.{ .preferred_optimize_mode = .safe });

    const virke = b.dependency("virke", .{ .target = target, .optimize = optimize });
    const malm = b.dependency("malm", .{ .target = target, .optimize = optimize });
    const sys = virke.module("sys");
    const malm_rt = virke.module("malm_rt");

    const mod = b.createModule(.{
        .root_source_file = b.path("src/main.zig"),
        .target = target,
        .optimize = optimize,
        .link_libc = false,
        .imports = &.{
            .{ .name = "sys", .module = sys },
            .{ .name = "malm_rt", .module = malm_rt },
        },
    });
    addMalmImports(b, mod, malm_rt, malm);

    const exe = b.addExecutable(.{
        .name = "jjui",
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
            .{ .name = "malm_rt", .module = malm_rt },
        },
    });
    addMalmImports(b, tmod, malm_rt, malm);
    const tests = b.addTest(.{ .root_module = tmod });
    const run_tests = b.addRunArtifact(tests);
    const test_step = b.step("test", "Unit, PBT, OSC 7577, and Malm tests");
    test_step.dependOn(&run_tests.step);
    test_step.dependOn(@import("virke").guard(b, virke, &.{ "deps/virke", "deps/malm" }));

    const malm_bin = b.option([]const u8, "malm", "Path to malm binary") orelse "malm";
    const malm_step = b.step("malm", "Regenerate Zig modules from Malm sources");
    for (standalone_malm_modules) |m| {
        const gen = b.addSystemCommand(&.{ malm_bin, "emit-module", m[0], "-o", m[1], "--rt", "malm_rt" });
        gen.setCwd(b.path("."));
        gen.has_side_effects = true;
        malm_step.dependOn(&gen.step);
    }
    const gen_km = b.addSystemCommand(&.{
        malm_bin,
        "emit-module",
        "src/malm/keymap_core.malm",
        "-o",
        "src/malm/keymap_core_malm.zig",
        "-I",
        "src/malm",
        "--rt",
        "malm_rt",
    });
    gen_km.setCwd(b.path("."));
    gen_km.has_side_effects = true;
    malm_step.dependOn(&gen_km.step);
}

fn addMalmImports(b: *std.Build, mod: *std.Build.Module, malm_rt: *std.Build.Module, malm: *std.Build.Dependency) void {
    mod.addImport("malm_diff_screen", malm.module("malm_diff_screen"));
    mod.addImport("malm_prefix_index", malm.module("malm_prefix_index"));
    mod.addImport("malm_lru", malm.module("malm_lru"));
    var op_core_mod: ?*std.Build.Module = null;
    for (standalone_malm_modules) |m| {
        const name = std.fs.path.stem(m[1]);
        const mmod = b.createModule(.{
            .root_source_file = b.path(m[1]),
            .imports = &.{.{ .name = "malm_rt", .module = malm_rt }},
        });
        mod.addImport(name, mmod);
        if (std.mem.eql(u8, name, "op_core_malm")) op_core_mod = mmod;
    }
    const km_mod = b.createModule(.{
        .root_source_file = b.path("src/malm/keymap_core_malm.zig"),
        .imports = &.{
            .{ .name = "malm_rt", .module = malm_rt },
            .{ .name = "op_core_malm", .module = op_core_mod.? },
        },
    });
    mod.addImport("keymap_core_malm", km_mod);
}

pub const standalone_malm_modules = [_][2][]const u8{
    .{ "src/malm/sched_core.malm", "src/malm/sched_core_malm.zig" },
    .{ "src/malm/nav_core.malm", "src/malm/nav_core_malm.zig" },
    .{ "src/malm/layout_core.malm", "src/malm/layout_core_malm.zig" },
    .{ "src/malm/op_core.malm", "src/malm/op_core_malm.zig" },
    .{ "src/malm/parser_core.malm", "src/malm/parser_core_malm.zig" },
};
