const std = @import("std");

pub fn build(b: *std.Build) void {
    const target = b.standardTargetOptions(.{ .default_target = .{ .abi = .musl } });
    const optimize = b.standardOptimizeOption(.{});

    const tracy = b.option(bool, "tracy", "Tracy zones in the trace module (default false)") orelse false;
    const trace_options = b.addOptions();
    trace_options.addOption(bool, "tracy", tracy);

    const sim = b.option(bool, "sim", "Deterministic simulation hooks in sys and sim (default false)") orelse false;
    const sim_options = b.addOptions();
    sim_options.addOption(bool, "sim", sim);
    const fast = b.option(bool, "fast", "Skip multi-minute 5-year Debug DST soak (used by check.sh --fast)") orelse false;

    const modules = [_]struct {
        name: []const u8,
        root: []const u8,
        deps: []const []const u8 = &.{},
        tests: []const []const u8 = &.{},
        test_deps: []const []const u8 = &.{},
    }{
        .{ .name = "sys", .root = "src/sys.zig" },
        .{ .name = "alloc", .root = "src/alloc.zig" },
        .{ .name = "perf", .root = "src/perf.zig" },
        .{ .name = "bench", .root = "src/bench.zig", .deps = &.{ "alloc", "perf" } },
        .{ .name = "trace", .root = "src/trace.zig" },
        .{ .name = "sgtg2", .root = "src/sgtg2.zig" },
        .{ .name = "sim", .root = "src/sim.zig", .deps = &.{ "sys", "alloc" } },
        .{ .name = "facts", .root = "src/facts.zig", .deps = &.{"sys"}, .tests = &.{ "test/facts_dst_test.zig", "test/facts_memfd_test.zig" }, .test_deps = &.{"sim"} },
        .{ .name = "runtime_ctx", .root = "src/runtime_ctx.zig", .deps = &.{"sys"} },
        .{ .name = "j313_handoff", .root = "src/j313_handoff.zig", .deps = &.{"runtime_ctx"} },
        .{ .name = "malm_rt", .root = "src/malm_rt.zig", .test_deps = &.{"sys"} },
    };

    const test_step = b.step("test", "every module's tests and the guard's");
    for (modules) |m| {
        const mod = b.addModule(m.name, .{
            .root_source_file = b.path(m.root),
            .target = target,
            .optimize = optimize,
        });
        for (m.deps) |d| mod.addImport(d, b.modules.get(d).?);
        if (std.mem.eql(u8, m.name, "sys")) {
            mod.addOptions("virke_sim_options", sim_options);
        }
        if (std.mem.eql(u8, m.name, "trace")) {
            mod.addOptions("virke_trace_options", trace_options);
            if (tracy) if (b.lazyDependency("ztracy", .{ .target = target, .optimize = optimize, .enable_ztracy = true })) |zt| {
                mod.addImport("ztracy", zt.module("root"));
                mod.linkLibrary(zt.artifact("tracy"));
            };
        }
        for ([_]bool{ true, false }) |libc| {
            if (tracy and !libc and std.mem.eql(u8, m.name, "trace")) continue;
            const main_test = b.fmt("test/{s}_test.zig", .{m.name});
            for ([_][]const []const u8{ &.{main_test}, m.tests }) |files| for (files) |file| {
                if (fast and std.mem.eql(u8, file, "test/facts_dst_test.zig")) continue;
                const test_mod = b.createModule(.{
                    .root_source_file = b.path(file),
                    .target = target,
                    .optimize = optimize,
                    .link_libc = libc,
                    .imports = &.{.{ .name = m.name, .module = mod }},
                });
                for (m.deps) |d| test_mod.addImport(d, b.modules.get(d).?);
                for (m.test_deps) |d| if (test_mod.import_table.get(d) == null) test_mod.addImport(d, b.modules.get(d).?);
                const t = b.addTest(.{ .root_module = test_mod });
                t.linkage = .static;
                test_step.dependOn(&b.addRunArtifact(t).step);
            };
        }
    }

    const sim_test_mod = b.createModule(.{
        .root_source_file = b.path("test/facts_dst_test.zig"),
        .target = target,
        .optimize = optimize,
        .imports = &.{
            .{ .name = "facts", .module = b.modules.get("facts").? },
            .{ .name = "sim", .module = b.modules.get("sim").? },
            .{ .name = "sys", .module = b.modules.get("sys").? },
        },
    });
    const sim_test = b.addTest(.{ .root_module = sim_test_mod, .filters = &.{"five years"} });
    sim_test.linkage = .static;
    const sim_run = b.addRunArtifact(sim_test);
    sim_run.setEnvironmentVariable("VIRKE_SIM_SEED_BASE", b.fmt("{d}", .{b.option(u64, "sim-seed-base", "sim-test runs the seeds after this one (default 0)") orelse 0}));
    sim_run.setEnvironmentVariable("VIRKE_SIM_SEEDS", b.fmt("{d}", .{b.option(u32, "sim-seeds", "Seeds sim-test sweeps (default 1)") orelse 1}));
    sim_run.setEnvironmentVariable("VIRKE_SIM_BUDGET_SEC", b.fmt("{d}", .{b.option(u32, "sim-budget-sec", "sim-test starts no seed after this many seconds (default 3000)") orelse 3000}));
    b.step("sim-test", "the five-year facts DST over -Dsim-seeds fresh seeds").dependOn(&sim_run.step);

    const bench_sys = b.createModule(.{ .root_source_file = b.path("src/sys.zig"), .target = target, .optimize = .ReleaseFast });
    bench_sys.addOptions("virke_sim_options", sim_options);
    benchStepsWith(b, .{
        .src = b.path("src"),
        .project = "virke",
        .root_source_file = b.path("test/bench_demo.zig"),
        .target = target,
        .imports = &.{.{ .name = "facts", .module = b.createModule(.{
            .root_source_file = b.path("src/facts.zig"),
            .target = target,
            .optimize = .ReleaseFast,
            .imports = &.{.{ .name = "sys", .module = bench_sys }},
        }) }},
    });

    const guard_mod = b.createModule(.{
        .root_source_file = b.path("tools/guard.zig"),
        .target = b.graph.host,
        .optimize = .ReleaseSafe,
    });
    const guard_exe = b.addExecutable(.{ .name = "virke-guard", .root_module = guard_mod });
    b.installArtifact(guard_exe);
    test_step.dependOn(&b.addRunArtifact(b.addTest(.{ .root_module = guard_mod })).step);
    const clean = b.addRunArtifact(guard_exe);
    clean.addDirectoryArg(b.path("test/guard/clean"));
    clean.addDirectoryArg(b.path("src"));
    clean.addArgs(&.{ "--allow-path", "deps/allowed" });
    clean.expectExitCode(0);
    test_step.dependOn(&clean.step);
    const reaching = b.addRunArtifact(guard_exe);
    reaching.addDirectoryArg(b.path("test/guard/reaching"));
    reaching.addDirectoryArg(b.path("src"));
    reaching.expectExitCode(1);
    for ([_][]const u8{
        "zon: build.zig.zon: dependency by path \"../other\"",
        "zon: build.zig.zon: dependency by file:// URL",
        "import: src/main.zig: \"../../other/src/x.zig\" is outside the project",
        "import: src/main.zig: \"../../other/clj/core.clj\" is outside the project",
        "build: build.zig: \"../snabb/runtime/main.zig\" names another checkout",
        "copy: src/sys.zig: repeats virke's sys.zig",
        "live: src/main.zig: \"/run/user/1000/virke-facts/factd.sock\" is a live system path",
    }) |want| reaching.expectStdErrMatch(want);
    test_step.dependOn(&reaching.step);
}

/// The step that runs virke-guard over the calling project: add it to the
/// project's test step. `allow_paths` lists build.zig.zon path dependencies
/// still allowed while a project moves to pinned packages.
pub fn guard(b: *std.Build, virke: *std.Build.Dependency, allow_paths: []const []const u8) *std.Build.Step {
    return guardWith(b, virke, .{ .allow_paths = allow_paths });
}

pub const GuardOptions = struct {
    /// build.zig.zon path dependencies still allowed (see guard).
    allow_paths: []const []const u8 = &.{},
    /// Files, from the project root, that may spell out live system paths
    /// (/run, /sys/fs/bpf) besides runtime_ctx.zig and paths.zig, while a
    /// project moves them onto virke's runtime_ctx.
    allow_live: []const []const u8 = &.{},
};

pub fn guardWith(b: *std.Build, virke: *std.Build.Dependency, o: GuardOptions) *std.Build.Step {
    const run = b.addRunArtifact(virke.artifact("virke-guard"));
    run.setName("virke-guard");
    run.addDirectoryArg(b.path("."));
    run.addDirectoryArg(virke.path("src"));
    for (o.allow_paths) |p| run.addArgs(&.{ "--allow-path", p });
    for (o.allow_live) |p| run.addArgs(&.{ "--allow-live", p });
    run.has_side_effects = true;
    return &run.step;
}

/// What the bench executable and a -Dprofile build add to a release build:
/// symbols and frame pointers, so perf, samply and Tracy unwind whole call
/// stacks. The optimize mode stays the one the project ships.
pub const Profile = struct {
    strip: bool = false,
    omit_frame_pointer: bool = false,
};
pub const profile: Profile = .{};

/// -Dprofile=true: a project builds its binaries as `profile` says, to
/// profile the whole program (zig build -Dprofile --release=safe, then
/// perf record or samply on it). Null without it. Declare it once, in the
/// project's build function.
pub fn profileOption(b: *std.Build) ?Profile {
    const on = b.option(bool, "profile", "keep symbols and frame pointers, for perf, samply and Tracy") orelse false;
    return if (on) profile else null;
}

pub const BenchOptions = struct {
    /// Names the results directory, $XDG_STATE_HOME/virke/bench/<project>.
    project: []const u8,
    /// bench/main.zig: `pub fn main(init: std.process.Init) !u8` that runs
    /// virke's bench.Harness.
    root_source_file: std.Build.LazyPath,
    target: std.Build.ResolvedTarget,
    /// The mode the project ships, which the benchmarks measure.
    optimize: std.builtin.OptimizeMode = .ReleaseFast,
    /// The project modules the benchmarks import, created in `optimize`
    /// with `profile`'s strip and omit_frame_pointer.
    imports: []const std.Build.Module.Import = &.{},
    link_libc: ?bool = null,
    /// The baseline, from the project root.
    baseline: []const u8 = "bench/baseline.json",
    /// Binaries whose size bench records as metric size/<name>, so the
    /// perf gate catches a binary that grew.
    sizes: []const Size = &.{},
    /// malm-facts/1 JSON files whose code_bytes and ir_after bench records.
    facts: []const FactFile = &.{},
    /// The alloc module the harness counts with, when an import already
    /// uses one (sim imports alloc): a file belongs to one module, so the
    /// harness shares it. Null builds one in `optimize`.
    alloc: ?*std.Build.Module = null,

    pub const Size = struct { name: []const u8, artifact: *std.Build.Step.Compile };
    pub const FactFile = struct { name: []const u8, path: std.Build.LazyPath };
};

/// The standard performance steps, around the project's bench/main.zig:
///
///   zig build bench               run every case, compare with the baseline, report
///   zig build perf                the same, exit 1 on a regression (check.sh)
///   zig build check-allocations   exit 1 when a case allocates past its max_allocs
///   zig build profile             perf record the cases; zig-out/profile/report.txt
///                                 and perf.script (Firefox Profiler)
///
/// Arguments after -- go to the harness: --filter S, --long, --save-baseline.
pub fn benchSteps(b: *std.Build, virke: *std.Build.Dependency, o: BenchOptions) void {
    benchStepsWith(b, .{
        .src = virke.path("src"),
        .project = o.project,
        .root_source_file = o.root_source_file,
        .target = o.target,
        .optimize = o.optimize,
        .imports = o.imports,
        .link_libc = o.link_libc,
        .baseline = o.baseline,
        .sizes = o.sizes,
        .facts = o.facts,
        .alloc = o.alloc,
    });
}

const BenchWith = struct {
    src: std.Build.LazyPath,
    project: []const u8,
    root_source_file: std.Build.LazyPath,
    target: std.Build.ResolvedTarget,
    optimize: std.builtin.OptimizeMode = .ReleaseFast,
    imports: []const std.Build.Module.Import = &.{},
    link_libc: ?bool = null,
    baseline: []const u8 = "bench/baseline.json",
    sizes: []const BenchOptions.Size = &.{},
    facts: []const BenchOptions.FactFile = &.{},
    alloc: ?*std.Build.Module = null,
};

fn benchStepsWith(b: *std.Build, o: BenchWith) void {
    const opts: std.Build.Module.CreateOptions = .{
        .target = o.target,
        .optimize = o.optimize,
        .strip = profile.strip,
        .omit_frame_pointer = profile.omit_frame_pointer,
        .link_libc = o.link_libc,
    };
    var mo = opts;
    const alloc_mod = o.alloc orelse blk: {
        mo.root_source_file = o.src.path(b, "alloc.zig");
        break :blk b.createModule(mo);
    };
    mo.root_source_file = o.src.path(b, "perf.zig");
    const perf_mod = b.createModule(mo);
    mo.root_source_file = o.src.path(b, "bench.zig");
    const bench_mod = b.createModule(mo);
    bench_mod.addImport("alloc", alloc_mod);
    bench_mod.addImport("perf", perf_mod);
    mo.root_source_file = o.root_source_file;
    const mod = b.createModule(mo);
    mod.addImport("bench", bench_mod);
    mod.addImport("alloc", alloc_mod);
    mod.addImport("perf", perf_mod);
    for (o.imports) |i| mod.addImport(i.name, i.module);
    const exe = b.addExecutable(.{ .name = b.fmt("{s}-bench", .{o.project}), .root_module = mod });
    const baseline = o.baseline;

    const Step = struct { name: []const u8, desc: []const u8, flags: []const []const u8, sizes: bool, facts: bool };
    for ([_]Step{
        .{ .name = "bench", .desc = "run the benchmarks and compare with bench/baseline.json (-- --filter S --long --save-baseline)", .flags = &.{}, .sizes = true, .facts = true },
        .{ .name = "perf", .desc = "the benchmarks as a gate: exit 1 on a regression against bench/baseline.json (-- --long)", .flags = &.{"--check"}, .sizes = true, .facts = true },
        .{ .name = "check-allocations", .desc = "exit 1 when a benchmark allocates past its max_allocs", .flags = &.{"--allocations"}, .sizes = false, .facts = false },
        .{ .name = "check-budgets", .desc = "exit 1 when a benchmark or compiler fact exceeds its instruction/allocation/code_bytes budget", .flags = &.{"--budgets"}, .sizes = false, .facts = true },
    }) |s| {
        const run = b.addRunArtifact(exe);
        run.setName(b.fmt("{s}-{s}", .{ o.project, s.name }));
        run.addArgs(&.{ "--project", o.project, "--baseline", baseline });
        run.addArgs(s.flags);
        if (s.sizes) for (o.sizes) |sz| {
            run.addArg("--size");
            run.addPrefixedArtifactArg(b.fmt("{s}=", .{sz.name}), sz.artifact);
        };
        if (s.facts) for (o.facts) |ff| {
            run.addArg("--facts");
            run.addPrefixedFileArg(b.fmt("{s}=", .{ff.name}), ff.path);
        };
        run.addPassthruArgs();
        run.setCwd(b.path("."));
        run.has_side_effects = true;
        run.stdio = .inherit;
        b.step(s.name, s.desc).dependOn(&run.step);
    }

    const out = "zig-out/profile";
    const rec = b.addSystemCommand(&.{
        "sh", "-c",
        \\set -e
        \\out=$1; exe=$2; shift 2
        \\mkdir -p "$out"
        \\# A hybrid machine samples only on a named PMU, and paranoid 2 only user callchains.
        \\ev=$("$exe" --pmu-event 2>&1)
        \\perf record -q -e "$ev" -F 4000 --call-graph fp --user-callchains -o "$out/perf.data" -- "$exe" --long --no-record "$@"
        \\perf report -i "$out/perf.data" --stdio --no-children -g none --percent-limit 0.5 --sort dso,symbol 2>/dev/null > "$out/report.txt"
        \\perf script -i "$out/perf.data" 2>/dev/null > "$out/perf.script"
        \\echo "profile: $out/report.txt (hot symbols), $out/perf.script (profiler.firefox.com), $out/perf.data (perf report)"
        \\grep -v '^#' "$out/report.txt" | grep -v '^$' | head -25
        ,
        "_",  out,
    });
    rec.addArtifactArg(exe);
    rec.addArgs(&.{ "--project", o.project });
    rec.addPassthruArgs();
    rec.setCwd(b.path("."));
    rec.has_side_effects = true;
    rec.stdio = .inherit;
    b.step("profile", "perf record the benchmarks: zig-out/profile/report.txt and perf.script (-- --filter S)").dependOn(&rec.step);
}
