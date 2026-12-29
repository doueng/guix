const std = @import("std");

pub fn build(b: *std.Build) void {
    const target = b.standardTargetOptions(.{ .default_target = .{ .abi = .musl, .cpu_model = .native } });
    const optimize = b.standardOptimizeOption(.{ .preferred_optimize_mode = .safe });
    const tracy = b.option(bool, "tracy", "Tracy zones (virke's trace module)") orelse false;
    const snabb_dep = b.dependency("snabb", .{ .target = target, .release = optimize != .debug, .sqlite_enabled = false, .tracy = tracy });
    const snabb = snabb_dep.module("snabb");

    const regex_engine = snabb_dep.module("regex_engine");

    const prof = @import("virke").profileOption(b);
    const virke = b.dependency("virke", .{ .target = target, .optimize = optimize, .tracy = tracy });
    const virke_sgtg2 = b.dependency("virke_sgtg2", .{ .target = target, .optimize = optimize });
    const malm = b.dependency("malm", .{ .target = target, .optimize = optimize });
    const sys = snabb.import_table.get("sys").?;
    const trace = snabb.import_table.get("trace").?;
    const sgtg2 = virke_sgtg2.module("sgtg2");

    const fold_core_malm = b.createModule(.{
        .root_source_file = b.path("src/core/fold_core_malm.zig"),
        .target = target,
        .optimize = optimize,
        .imports = &.{.{ .name = "malm_rt", .module = virke.module("malm_rt") }},
    });
    const motion_kernel_malm = b.createModule(.{
        .root_source_file = b.path("src/vim/motion_kernel_malm.zig"),
        .target = target,
        .optimize = optimize,
        .imports = &.{.{ .name = "malm_rt", .module = virke.module("malm_rt") }},
    });

    const mod = b.createModule(.{
        .root_source_file = b.path("src/main.zig"),
        .target = target,
        .optimize = optimize,
        .link_libc = false,
        .stack_protector = false,
        .strip = if (prof) |p| p.strip else b.option(bool, "strip", "strip debug info (default false)"),
        .omit_frame_pointer = if (prof) |p| p.omit_frame_pointer else null,
    });
    mod.addImport("trace", trace);
    mod.addImport("snabb", snabb);
    mod.addImport("regex_engine", regex_engine);
    mod.addImport("sys", sys);
    mod.addImport("sgtg2", sgtg2);
    mod.addImport("malm_rt", virke.module("malm_rt"));
    mod.addImport("malm_simd_ascii", malm.module("malm_simd_ascii"));
    mod.addImport("fold_core_malm", fold_core_malm);
    mod.addImport("motion_kernel_malm", motion_kernel_malm);
    const exe = b.addExecutable(.{ .name = "tern", .root_module = mod, .linkage = .static });

    const dump = b.addRunArtifact(exe);
    dump.addArg("--dump-image");
    const img = dump.addOutputFileArg("tern.img");
    const join = b.addSystemCommand(&.{ "sh", "-c", "cp \"$1\" \"$3\" && chmod u+w \"$3\" && truncate -s %65536 \"$3\" && cat \"$2\" >> \"$3\"", "_" });
    join.addArtifactArg(exe);
    join.addFileArg(img);
    const out = join.addOutputFileArg("tern");
    b.getInstallStep().dependOn(&b.addInstallFileWithDir(out, .prefix, "tern").step);

    const tmod = b.createModule(.{
        .root_source_file = b.path("src/tests.zig"),
        .target = target,
        .optimize = optimize,
        .link_libc = false,
    });
    tmod.addImport("snabb", snabb);
    tmod.addImport("regex_engine", regex_engine);
    tmod.addImport("sys", sys);
    tmod.addImport("trace", trace);
    tmod.addImport("sgtg2", sgtg2);
    tmod.addImport("malm_rt", virke.module("malm_rt"));
    tmod.addImport("malm_simd_ascii", malm.module("malm_simd_ascii"));
    tmod.addImport("fold_core_malm", fold_core_malm);
    tmod.addImport("motion_kernel_malm", motion_kernel_malm);
    const tests = b.addTest(.{ .root_module = tmod });
    const run_tests = b.addRunArtifact(tests);
    if (b.graph.environ_map.get("ZIG_SEED") != null or
        b.graph.environ_map.get("TERN_TEST_SEED") != null or
        b.graph.environ_map.get("TERN_PBT_SCALE") != null)
    {
        run_tests.has_side_effects = true;
    }
    const test_step = b.step("test", "unit, model and property tests, and that Tern reaches into no other project");
    test_step.dependOn(&run_tests.step);
    test_step.dependOn(@import("virke").guard(b, virke, &.{ "deps/snabb", "deps/virke", "deps/malm" }));

    @import("virke").benchSteps(b, virke, .{
        .project = "tern",
        .root_source_file = b.path("bench/main.zig"),
        .target = target,
        .optimize = .ReleaseSafe,
        .imports = &.{.{ .name = "piece", .module = b.createModule(.{
            .root_source_file = b.path("src/core/piece.zig"),
            .target = target,
            .optimize = .ReleaseSafe,
            .strip = false,
            .omit_frame_pointer = false,
        }) }},
        .sizes = &.{.{ .name = "tern", .artifact = exe }},
    });

    const malm_bin = b.option([]const u8, "malm", "the malm command (default: malm on PATH)") orelse "malm";
    const proved_elide = b.option(bool, "proved-elide", "elide ReleaseSafe runtime checks inside unconditionally Z3-proved Malm functions") orelse false;
    const malm_step = b.step("malm", "Regenerate the Zig modules of tern's Malm sources");
    for (malm_modules) |m| {
        const gen = if (proved_elide)
            b.addSystemCommand(&.{ malm_bin, "emit-module", m[0], "-o", m[1], "--rt", "malm_rt", "--proved-elide" })
        else
            b.addSystemCommand(&.{ malm_bin, "emit-module", m[0], "-o", m[1], "--rt", "malm_rt" });
        gen.setCwd(b.path("."));
        gen.has_side_effects = true;
        malm_step.dependOn(&gen.step);
    }

    const malm_verify_step = b.step("malm-verify", "Run Z3 formal verification + verdict manifests across tern's verified Malm modules");
    for (verified_malm_modules) |src| {
        const v = b.addSystemCommand(&.{ malm_bin, "verify", src, "-I", "src", "--manifest" });
        v.setCwd(b.path("."));
        v.has_side_effects = true;
        malm_verify_step.dependOn(&v.step);
    }
}

pub const verified_malm_modules = [_][]const u8{
    "src/core/fold_core.malm",
    "src/vim/motion_kernel.malm",
};

pub const malm_modules = [_][2][]const u8{
    .{ "src/core/fold_core.malm", "src/core/fold_core_malm.zig" },
    .{ "src/vim/motion_kernel.malm", "src/vim/motion_kernel_malm.zig" },
};
