const std = @import("std");

pub fn build(b: *std.Build) void {
    const target = b.standardTargetOptions(.{ .default_target = .{ .abi = .musl, .cpu_model = .native } });
    const optimize = b.standardOptimizeOption(.{ .preferred_optimize_mode = .safe });
    const home = b.graph.environ_map.get("HOME") orelse "/";
    const enable_sqlite = b.option(bool, "sqlite_enabled", "compile SQLite into embedded snabb (default false)") orelse false;
    const sqlite_dir = b.option([]const u8, "sqlite", "unpacked sqlite-autoconf source directory") orelse
        b.pathJoin(&.{ home, ".cache/snabb/src/sqlite-autoconf-3530400" });
    const strip = b.option(bool, "strip", "strip debug info (default false)");
    const prof = @import("virke").profileOption(b);
    const tracy = b.option(bool, "tracy", "Tracy zones (virke's trace module)") orelse false;
    const link_libc = enable_sqlite;

    const snabb = b.dependency("snabb", .{
        .target = target,
        .release = optimize != .debug,
        .sqlite_enabled = enable_sqlite,
        .sqlite = sqlite_dir,
        .tracy = tracy,
    }).module("snabb");
    const virke = b.dependency("virke", .{ .target = target, .optimize = optimize, .tracy = tracy });
    const virke_sgtg2 = b.dependency("virke_sgtg2", .{ .target = target, .optimize = optimize });
    const malm = b.dependency("malm", .{ .target = target, .optimize = optimize });
    const sys = snabb.import_table.get("sys").?;
    const sgtg2 = virke_sgtg2.module("sgtg2");

    const skal_src_mod = b.createModule(.{
        .root_source_file = b.path("src/embedded.zig"),
        .target = target,
        .optimize = optimize,
    });

    const width_core_malm = b.createModule(.{
        .root_source_file = b.path("native/width_core_malm.zig"),
        .target = target,
        .optimize = optimize,
        .imports = &.{.{ .name = "malm_rt", .module = virke.module("malm_rt") }},
    });

    const frecency_core_malm = b.createModule(.{
        .root_source_file = b.path("native/frecency_core_malm.zig"),
        .target = target,
        .optimize = optimize,
        .imports = &.{.{ .name = "malm_rt", .module = virke.module("malm_rt") }},
    });

    const root_mod = b.createModule(.{
        .root_source_file = b.path("native/main.zig"),
        .target = target,
        .optimize = optimize,
        .link_libc = link_libc,
        .stack_protector = false,
        .strip = if (prof) |p| p.strip else strip,
        .omit_frame_pointer = if (prof) |p| p.omit_frame_pointer else null,
        .imports = &.{
            .{ .name = "snabb", .module = snabb },
            .{ .name = "sys", .module = sys },
            .{ .name = "sgtg2", .module = sgtg2 },
            .{ .name = "malm_rt", .module = virke.module("malm_rt") },
            .{ .name = "malm_fuzzy", .module = malm.module("malm_fuzzy") },
            .{ .name = "width_core_malm", .module = width_core_malm },
            .{ .name = "frecency_core_malm", .module = frecency_core_malm },
            .{ .name = "embedded", .module = skal_src_mod },
        },
    });

    const exe = b.addExecutable(.{
        .name = "skal",
        .root_module = root_mod,
        .linkage = .static,
    });

    const snabb_rel = b.dependency("snabb", .{
        .target = target,
        .release = true,
        .sqlite_enabled = enable_sqlite,
        .sqlite = sqlite_dir,
        .tracy = tracy,
    }).module("snabb");
    const bench_skal_src = b.createModule(.{ .root_source_file = b.path("src/embedded.zig"), .target = target, .optimize = .ReleaseSafe });
    const natives = b.createModule(.{
        .root_source_file = b.path("native/natives.zig"),
        .target = target,
        .optimize = .ReleaseSafe,
        .link_libc = link_libc,
        .strip = false,
        .omit_frame_pointer = false,
        .imports = &.{
            .{ .name = "snabb", .module = snabb_rel },
            .{ .name = "sys", .module = snabb_rel.import_table.get("sys").? },
            .{ .name = "sgtg2", .module = virke_sgtg2.module("sgtg2") },
            .{ .name = "malm_rt", .module = virke.module("malm_rt") },
            .{ .name = "malm_fuzzy", .module = malm.module("malm_fuzzy") },
            .{ .name = "width_core_malm", .module = width_core_malm },
            .{ .name = "frecency_core_malm", .module = frecency_core_malm },
            .{ .name = "embedded", .module = bench_skal_src },
        },
    });
    @import("virke").benchSteps(b, virke, .{
        .project = "skal",
        .root_source_file = b.path("bench/main.zig"),
        .target = target,
        .optimize = .ReleaseSafe,
        .link_libc = link_libc,
        .imports = &.{ .{ .name = "snabb", .module = snabb_rel }, .{ .name = "natives", .module = natives } },
    });

    const test_step = b.step("test", "that skal reaches into no other project, and native/width.zig + native/sgtg2.zig tests");
    test_step.dependOn(@import("virke").guard(b, virke, &.{ "deps/snabb", "deps/virke", "deps/malm" }));

    const sgtg2_tests = b.addTest(.{ .root_module = b.createModule(.{
        .root_source_file = b.path("native/sgtg2.zig"),
        .target = target,
        .optimize = optimize,
        .link_libc = false,
        .imports = &.{
            .{ .name = "sys", .module = sys },
            .{ .name = "sgtg2", .module = sgtg2 },
        },
    }) });
    test_step.dependOn(&b.addRunArtifact(sgtg2_tests).step);

    const width_tests = b.addTest(.{ .root_module = b.createModule(.{
        .root_source_file = b.path("native/width.zig"),
        .target = target,
        .optimize = optimize,
        .imports = &.{
            .{ .name = "embedded", .module = skal_src_mod },
            .{ .name = "malm_rt", .module = virke.module("malm_rt") },
            .{ .name = "width_core_malm", .module = width_core_malm },
        },
    }) });
    test_step.dependOn(&b.addRunArtifact(width_tests).step);

    const malm_bin = b.option([]const u8, "malm", "Path to malm binary") orelse "malm";
    const malm_step = b.step("malm", "Regenerate Zig modules from Malm sources");
    const malm_verify_step = b.step("malm-verify", "Verify Malm sources with Z3");
    for (malm_modules) |m| {
        const gen = b.addSystemCommand(&.{ malm_bin, "emit-module", m[0], "-o", m[1], "--rt", "malm_rt" });
        gen.setCwd(b.path("."));
        gen.has_side_effects = true;
        malm_step.dependOn(&gen.step);

        const ver = b.addSystemCommand(&.{ malm_bin, "verify", m[0], "--manifest" });
        ver.setCwd(b.path("."));
        ver.has_side_effects = true;
        malm_verify_step.dependOn(&ver.step);
    }

    if (b.option(bool, "image", "append pre-booted skal core image (default true)") orelse true) {
        const dump = b.addRunArtifact(exe);
        // Never capture build-sandbox PATH/LIBRARY_PATH (which leaks zig/gcc into Guix closure).
        dump.clearEnvironment();
        dump.addArg("--dump-image");
        const img = dump.addOutputFileArg("skal.img");
        const join = b.addSystemCommand(&.{ "sh", "-c", "cp \"$1\" \"$3\" && chmod u+w \"$3\" && truncate -s %65536 \"$3\" && cat \"$2\" >> \"$3\"", "_" });
        join.addArtifactArg(exe);
        join.addFileArg(img);
        const out = join.addOutputFileArg("skal");
        const install = b.addInstallFileWithDir(out, .prefix, "skal");
        b.getInstallStep().dependOn(&install.step);
    } else {
        const install = b.addInstallArtifact(exe, .{ .dest_dir = .{ .override = .prefix } });
        b.getInstallStep().dependOn(&install.step);
    }
}

pub const malm_modules = [_][2][]const u8{
    .{ "native/width_core.malm", "native/width_core_malm.zig" },
    .{ "native/frecency_core.malm", "native/frecency_core_malm.zig" },
};
