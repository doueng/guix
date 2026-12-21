const std = @import("std");

pub fn build(b: *std.Build) void {
    const target = b.standardTargetOptions(.{
        .default_target = .{ .cpu_model = .native },
    });
    const optimize = b.standardOptimizeOption(.{ .preferred_optimize_mode = .safe });
    const bpf_obj = b.option([]const u8, "bpf_obj", "Path to compiled j313_sched.bpf.o");
    const rpath_opt = b.option([]const u8, "rpath", "Colon-separated RUNPATH directories");

    // j313-schedctl: pure-Zig CLI with zero libbpf dependency.
    const ctl_mod = b.createModule(.{
        .root_source_file = b.path("src/ctl.zig"),
        .target = target,
        .optimize = optimize,
    });
    const ctl_exe = b.addExecutable(.{
        .name = "j313-schedctl",
        .root_module = ctl_mod,
    });
    b.installArtifact(ctl_exe);

    // j313-schedd: root Shepherd loader embedding j313_sched.bpf.o and linking libbpf.
    if (bpf_obj) |obj_path| {
        const tc_bpf = b.addTranslateC(.{
            .root_source_file = b.path("src/libbpf_c.h"),
            .target = target,
            .optimize = optimize,
        });
        tc_bpf.linkSystemLibrary("libbpf", .{});

        const daemon_mod = b.createModule(.{
            .root_source_file = b.path("src/main.zig"),
            .target = target,
            .optimize = optimize,
            .link_libc = true,
        });
        daemon_mod.addImport("libbpf_c", tc_bpf.createModule());
        daemon_mod.addAnonymousImport("j313_bpf_obj", .{
            .root_source_file = .{ .cwd_relative = obj_path },
        });
        daemon_mod.linkSystemLibrary("libbpf", .{});
        if (rpath_opt) |rpath| {
            var dirs = std.mem.tokenizeScalar(u8, rpath, ':');
            while (dirs.next()) |dir| {
                daemon_mod.addRPath(.{ .cwd_relative = dir });
                daemon_mod.addLibraryPath(.{ .cwd_relative = dir });
            }
        }
        const daemon_exe = b.addExecutable(.{
            .name = "j313-schedd",
            .root_module = daemon_mod,
        });
        b.installArtifact(daemon_exe);
    }

    // Unit + C/Zig ABI layout tests.
    const test_step = b.step("test", "Run j313-sched ABI and CLI unit tests");

    const tc_abi = b.addTranslateC(.{
        .root_source_file = b.path("src/j313_abi.h"),
        .target = b.graph.host,
        .optimize = .debug,
    });
    const abi_test_mod = b.createModule(.{
        .root_source_file = b.path("src/abi_c_test.zig"),
        .target = b.graph.host,
        .optimize = .debug,
        .link_libc = true,
    });
    abi_test_mod.addImport("abi_c", tc_abi.createModule());
    test_step.dependOn(&b.addRunArtifact(b.addTest(.{ .root_module = abi_test_mod })).step);

    // Deterministic simulation of j313_route.h (the BPF enqueue/dispatch policy).
    const sim_test_mod = b.createModule(.{
        .root_source_file = b.path("src/sched_sim_test.zig"),
        .target = b.graph.host,
        .optimize = .ReleaseSafe,
        .link_libc = true,
    });
    sim_test_mod.addIncludePath(b.path("src"));
    sim_test_mod.addCSourceFile(.{ .file = b.path("src/route_export.c"), .flags = &.{ "-std=c11", "-Wall", "-Werror" } });
    test_step.dependOn(&b.addRunArtifact(b.addTest(.{ .root_module = sim_test_mod })).step);

    // Map-fd handoff: real sockets and SCM_RIGHTS between in-process daemon and holders.
    const handoff_test_mod = b.createModule(.{
        .root_source_file = b.path("src/handoff.zig"),
        .target = b.graph.host,
        .optimize = .debug,
    });
    test_step.dependOn(&b.addRunArtifact(b.addTest(.{ .root_module = handoff_test_mod })).step);

    const ctl_test_mod = b.createModule(.{
        .root_source_file = b.path("src/ctl.zig"),
        .target = b.graph.host,
        .optimize = .debug,
    });
    test_step.dependOn(&b.addRunArtifact(b.addTest(.{ .root_module = ctl_test_mod })).step);
}
