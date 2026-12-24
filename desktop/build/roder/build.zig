const std = @import("std");

pub fn build(b: *std.Build) void {
    const target = b.standardTargetOptions(.{ .default_target = .{
        .cpu_arch = .aarch64,
        .os_tag = .linux,
        .abi = .musl,
        .cpu_model = .{ .explicit = &std.Target.aarch64.cpu.apple_m1 },
    } });
    const optimize = b.standardOptimizeOption(.{ .preferred_optimize_mode = .safe });
    const virke = b.dependency("virke", .{ .target = target, .optimize = optimize });
    const limits_malm = b.createModule(.{ .root_source_file = b.path("src/limits/limits_malm.zig") });
    const roder_engine_malm = b.createModule(.{ .root_source_file = b.path("src/roder_engine_malm.zig") });
    // Malm emits a relative import; unmapped, limits_malm.zig would be in two modules, which Zig rejects.
    roder_engine_malm.addImport("limits/limits_malm.zig", limits_malm);
    const malm_imports: []const std.Build.Module.Import = &.{
        .{ .name = "limits_malm", .module = limits_malm },
        .{ .name = "roder_engine_malm", .module = roder_engine_malm },
    };
    const mod = b.createModule(.{
        .root_source_file = b.path("src/main.zig"),
        .target = target,
        .optimize = optimize,
        .strip = optimize != .debug,
        .imports = malm_imports,
    });
    if (virke.builder.modules.get("facts")) |fm| mod.addImport("facts", fm);
    const exe = b.addExecutable(.{ .name = "roder", .root_module = mod });
    b.installArtifact(exe);

    const virke_host = b.dependency("virke", .{ .target = b.graph.host, .optimize = .debug });
    const tmod = b.createModule(.{
        .root_source_file = b.path("src/main.zig"),
        .target = b.graph.host,
        .optimize = .debug,
        .imports = malm_imports,
    });
    if (virke_host.builder.modules.get("facts")) |fm| tmod.addImport("facts", fm);
    const tests = b.addTest(.{ .root_module = tmod });
    const run_tests = b.addRunArtifact(tests);
    b.step("test", "Run the unit tests").dependOn(&run_tests.step);

    // Stage 2 DST harness for roder/src/engine.zig over virke.sim (10k seeds).
    const virke_sim = b.dependency("virke", .{ .target = b.graph.host, .optimize = optimize, .sim = true });
    const sim_tmod = b.createModule(.{
        .root_source_file = b.path("src/sim_dst_test.zig"),
        .target = b.graph.host,
        .optimize = optimize,
        .imports = malm_imports,
    });
    sim_tmod.addImport("sim", virke_sim.module("sim"));
    sim_tmod.addImport("sys", virke_sim.module("sys"));
    // -Dsim-perf also runs the timing budget tests, left out by default.
    const sim_opts = b.addOptions();
    sim_opts.addOption(bool, "perf", b.option(bool, "sim-perf", "Also run the sim-test timing budgets") orelse false);
    // guix's sim-hunter nightly sweeps fresh seeds: -Dsim-seed-base=<dated offset> -Dsim-seeds=N.
    sim_opts.addOption(u64, "seed_base", b.option(u64, "sim-seed-base", "Offset added to the 10k-seed sweep's seeds (default 0)") orelse 0);
    sim_opts.addOption(u32, "seeds", b.option(u32, "sim-seeds", "Seeds in the sweep (default 10000)") orelse 10_000);
    sim_tmod.addOptions("sim_options", sim_opts);
    const sim_tests = b.addTest(.{ .root_module = sim_tmod });
    const run_sim_tests = b.addRunArtifact(sim_tests);
    b.step("sim-test", "Stage 2 deterministic simulation tests for roder engine (10k seeds)").dependOn(&run_sim_tests.step);
}
