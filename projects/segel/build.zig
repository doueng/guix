const std = @import("std");

const Backend = enum {
    native,
    native_full,
};

pub fn build(b: *std.Build) void {
    const target = b.standardTargetOptions(.{
        // Native, so the host's glibc version is detected: Zig 0.17 links
        // with --no-allow-shlib-undefined, and Guix's libraries need its glibc.
        .default_target = .{ .cpu_model = .native },
    });
    const optimize = b.standardOptimizeOption(.{ .preferred_optimize_mode = .safe });
    const backend = b.option(Backend, "backend", "native_full (default: full segel on the native stack) or native (standalone segel-native only, zero C libs)") orelse .native_full;
    const home = b.graph.environ_map.get("HOME") orelse "/";
    const sqlite_dir = b.option([]const u8, "sqlite", "unpacked sqlite-autoconf source directory") orelse
        b.pathJoin(&.{ home, ".cache/snabb/src/sqlite-autoconf-3530400" });
    const strip = b.option(bool, "strip", "strip debug info before appending image (default false)");
    const with_image = b.option(bool, "image", "append pre-booted core image (default true)") orelse true;
    const cdeps = b.option([]const u8, "cdeps", "prebuilt libsnabbc.a (snabb's zig build cdeps)");
    const tracy = b.option(bool, "tracy", "Tracy zones (virke's trace module)") orelse false;
    const sim = b.option(bool, "sim", "Deterministic simulation hooks via virke.sim (default false)") orelse false;
    const native_gpu = b.option(bool, "native_gpu", "link EGL + GLESv2 + GBM for GPU composition (default true for native_full, false for native)") orelse (backend == .native_full);
    const native_opts = b.addOptions();
    native_opts.addOption(bool, "native_gpu", native_gpu);
    const test_native_opts = b.addOptions();
    test_native_opts.addOption(bool, "native_gpu", false);
    const gpu_check_opts = b.addOptions();
    gpu_check_opts.addOption(bool, "native_gpu", true);

    const prof = @import("virke").profileOption(b);
    const virke = b.dependency("virke", .{ .target = target, .optimize = optimize, .tracy = tracy, .sim = sim });
    const virke_sgtg2 = b.dependency("virke_sgtg2", .{ .target = target, .optimize = optimize, .sim = sim });
    const virke_sim = b.dependency("virke", .{ .target = target, .optimize = optimize, .tracy = false, .sim = true });
    const malm = b.dependency("malm", .{ .target = target, .optimize = optimize });
    const sys = virke.module("sys");
    const native_sys = virke_sgtg2.module("sys");
    const trace = virke.module("trace");
    const sgtg2 = virke_sgtg2.module("sgtg2");

    const native_mod = b.createModule(.{
        .root_source_file = b.path("src/native_main.zig"),
        .target = target,
        .optimize = optimize,
        .link_libc = native_gpu,
        .strip = if (prof) |p| p.strip else strip,
        .omit_frame_pointer = if (prof) |p| p.omit_frame_pointer else null,
    });
    native_mod.addImport("sys", native_sys);
    native_mod.addImport("trace", trace);
    native_mod.addImport("sgtg2", sgtg2);
    addVirkeShared(b, native_mod, virke);
    addMalmImports(b, native_mod, malm);
    native_mod.addOptions("native_options", native_opts);
    if (native_gpu) {
        for ([_][]const u8{ "EGL", "GLESv2", "gbm" }) |lib| native_mod.linkSystemLibrary(lib, .{});
    }
    const native_exe = b.addExecutable(.{
        .name = "segel-native",
        .root_module = native_mod,
        .linkage = if (native_gpu) .dynamic else .static,
    });
    const build_native_step = b.step("build-native", "Build standalone segel-native (pure Zig+Malm, zero C libraries)");
    const install_native = b.addInstallArtifact(native_exe, .{ .dest_dir = .{ .override = .prefix } });
    build_native_step.dependOn(&install_native.step);

    if (backend == .native) {
        b.getInstallStep().dependOn(&install_native.step);
    } else {
        const snabb_dep = b.dependency("snabb", .{
            .target = target,
            .release = optimize != .debug,
            .sqlite = sqlite_dir,
            .tracy = tracy,
            .cdeps = cdeps,
        });
        const snabb = snabb_dep.module("snabb");

        const mod = b.createModule(.{
            .root_source_file = b.path("src/main.zig"),
            .target = target,
            .optimize = optimize,
            .link_libc = true,
            .stack_protector = false,
            .strip = if (prof) |p| p.strip else strip,
            .omit_frame_pointer = if (prof) |p| p.omit_frame_pointer else null,
        });
        mod.addImport("trace", snabb.import_table.get("trace").?);
        mod.addImport("snabb", snabb);
        mod.addImport("sys", snabb.import_table.get("sys").?);
        mod.addImport("facts", snabb.import_table.get("facts").?);
        mod.addImport("sgtg2", sgtg2);
        addVirkeShared(b, mod, virke);
        addMalmImports(b, mod, malm);
        mod.addOptions("native_options", native_opts);

        if (native_gpu) {
            for ([_][]const u8{ "EGL", "GLESv2", "gbm" }) |lib| mod.linkSystemLibrary(lib, .{});
        }
        // A non-native target gets no RUNPATH from the library paths (Guix's own
        // Zig is patched to add one; the release Zig 0.17 is not), so a package
        // build names them: -Drpath=dir:dir:...
        const rpath_opt = b.option([]const u8, "rpath", "Colon-separated RUNPATH directories");
        if (rpath_opt) |rpath| {
            var dirs = std.mem.tokenizeScalar(u8, rpath, ':');
            while (dirs.next()) |dir| {
                mod.addRPath(.{ .cwd_relative = dir });
                mod.addLibraryPath(.{ .cwd_relative = dir });
            }
        }

        const core_id = b.addSystemCommand(&.{ "sh", "-c", core_id_sh, "_" });
        core_id.has_side_effects = true;
        const core_id_zig = core_id.addOutputFileArg("build_info.zig");
        core_id.addArgs(&.{
            rpath_opt orelse "",
            treeArg(b, b.root, "src protocols build.zig build.zig.zon"),
            treeArg(b, snabb_dep.builder.root, "runtime build.zig build.zig.zon"),
            treeArg(b, virke.builder.root, "src build.zig build.zig.zon"),
            treeArg(b, malm.builder.root, "lib build.zig build.zig.zon"),
        });
        mod.addAnonymousImport("build_info", .{ .root_source_file = core_id_zig });

        const exe = b.addExecutable(.{
            .name = "segel",
            .root_module = mod,
        });
        exe.pie = false;

        if (with_image) {
            const dump = b.addRunArtifact(exe);
            dump.addArg("--dump-image");
            const img = dump.addOutputFileArg("segel.img");
            const join = b.addSystemCommand(&.{
                "sh",
                "-c",
                "cp \"$1\" \"$3\" && chmod u+w \"$3\" && truncate -s %65536 \"$3\" && cat \"$2\" >> \"$3\"",
                "_",
            });
            join.addArtifactArg(exe);
            join.addFileArg(img);
            const out = join.addOutputFileArg("segel");
            b.getInstallStep().dependOn(&b.addInstallFileWithDir(out, .prefix, "segel").step);
        } else {
            b.getInstallStep().dependOn(&b.addInstallArtifact(exe, .{ .dest_dir = .{ .override = .prefix } }).step);
        }
    }

    const tmod = b.createModule(.{
        .root_source_file = b.path("src/tests.zig"),
        .target = target,
        .optimize = optimize,
        .link_libc = (backend != .native),
    });
    tmod.addImport("sys", if (backend == .native) native_sys else sys);
    tmod.addImport("trace", trace);
    tmod.addImport("sgtg2", sgtg2);
    addVirkeShared(b, tmod, virke);
    addMalmImports(b, tmod, malm);
    tmod.addOptions("native_options", test_native_opts);
    const tests = b.addTest(.{ .root_module = tmod });
    const run_tests = b.addRunArtifact(tests);
    if (b.graph.environ_map.get("SEGEL_TOUCH_CORPUS") != null) run_tests.has_side_effects = true;
    const test_step = b.step("test", "Zig unit and invariant tests, and that segel reaches into no other project");
    test_step.dependOn(&run_tests.step);
    test_step.dependOn(@import("virke").guard(b, virke, &.{ "deps/snabb", "deps/virke", "deps/malm" }));

    const gpu_check_mod = b.createModule(.{
        .root_source_file = b.path("src/gpu_compile_check.zig"),
        .target = target,
        .optimize = optimize,
        .link_libc = true,
    });
    gpu_check_mod.addImport("sys", sys);
    gpu_check_mod.addImport("trace", trace);
    gpu_check_mod.addImport("facts", virke.module("facts"));
    gpu_check_mod.addImport("sgtg2", sgtg2);
    addVirkeShared(b, gpu_check_mod, virke);
    addMalmImports(b, gpu_check_mod, malm);
    gpu_check_mod.addOptions("native_options", gpu_check_opts);
    const gpu_check_lib = b.addLibrary(.{
        .name = "segel-gpu-compile-check",
        .linkage = .static,
        .root_module = gpu_check_mod,
    });
    const gpu_check_step = b.step("gpu-check", "Compile-check all native_gpu=true code paths without linking Mesa");
    gpu_check_step.dependOn(&gpu_check_lib.step);
    test_step.dependOn(&gpu_check_lib.step);

    const native_tmod = b.createModule(.{
        .root_source_file = b.path("src/tests.zig"),
        .target = target,
        .optimize = optimize,
        .link_libc = false,
    });
    native_tmod.addImport("sys", native_sys);
    native_tmod.addImport("trace", trace);
    native_tmod.addImport("sgtg2", sgtg2);
    addVirkeShared(b, native_tmod, virke);
    addMalmImports(b, native_tmod, malm);
    native_tmod.addOptions("native_options", test_native_opts);
    const native_tests = b.addTest(.{ .root_module = native_tmod });
    const run_native_tests = b.addRunArtifact(native_tests);
    const native_test_step = b.step("native-test", "Pure Zig+Malm unit and E2E tests with link_libc = false (zero C libraries)");
    native_test_step.dependOn(&run_native_tests.step);

    const sim_tmod = b.createModule(.{
        .root_source_file = b.path("src/sim_harness.zig"),
        .target = target,
        .optimize = optimize,
        .link_libc = true,
    });
    sim_tmod.addImport("sys", virke_sim.module("sys"));
    sim_tmod.addImport("sim", virke_sim.module("sim"));
    sim_tmod.addImport("alloc", virke_sim.module("alloc"));
    sim_tmod.addImport("trace", virke_sim.module("trace"));
    sim_tmod.addImport("sgtg2", virke_sim.module("sgtg2"));
    sim_tmod.addImport("facts", virke_sim.module("facts"));
    addVirkeShared(b, sim_tmod, virke_sim);
    addMalmImports(b, sim_tmod, malm);
    sim_tmod.addOptions("native_options", test_native_opts);
    const sim_opts = b.addOptions();
    sim_opts.addOption(u64, "seed_base", b.option(u64, "sim-seed-base", "Offset added to the compositor DST's seeds (default 0)") orelse 0);
    sim_opts.addOption(u32, "seeds", b.option(u32, "sim-seeds", "Seeds in the compositor DST (default 16, the gate's; a sweep stops after 3000 s)") orelse 16);
    sim_tmod.addOptions("sim_options", sim_opts);
    const sim_tests = b.addTest(.{ .root_module = sim_tmod });
    const run_sim_tests = b.addRunArtifact(sim_tests);
    const sim_test_step = b.step("sim-test", "Stage 2 deterministic simulation tests (real compositor DST, double-run digest)");
    sim_test_step.dependOn(&run_sim_tests.step);
    test_step.dependOn(&run_sim_tests.step);

    const glsl_step = b.step("glsl-check", "Compile every emitted GLSL ES shader offline with glslangValidator");
    const glsl_bin = b.option([]const u8, "glslang", "the glslangValidator command (default: on PATH)") orelse "glslangValidator";
    const glsl_files = b.addWriteFiles();
    inline for (glsl_modules) |gm| {
        inline for (comptime std.meta.declarations(gm[1])) |name| {
            const v = @field(gm[1], name);
            if (@TypeOf(v) == [:0]const u8) {
                const stage = comptime if (std.mem.endsWith(u8, name, "_vert")) "vert" else if (std.mem.endsWith(u8, name, "_frag")) "frag" else @compileError("GLSL string without a _vert or _frag suffix: " ++ name);
                const file = glsl_files.add(gm[0] ++ "/" ++ name ++ "." ++ stage, v);
                const run = b.addSystemCommand(&.{ glsl_bin, "--quiet" });
                run.addFileArg(file);
                run.setName("glslangValidator " ++ gm[0] ++ "." ++ name);
                run.expectExitCode(0);
                glsl_step.dependOn(&run.step);
            }
        }
    }

    const bench_segel_mod = b.createModule(.{
        .root_source_file = b.path("src/bench_api.zig"),
        .target = target,
        .optimize = .ReleaseSafe,
        .strip = false,
        .omit_frame_pointer = false,
    });
    bench_segel_mod.addImport("sgtg2", virke_sgtg2.module("sgtg2"));
    bench_segel_mod.addImport("malm_rt", b.createModule(.{ .root_source_file = virke.path("src/malm_rt.zig") }));
    addMalmImports(b, bench_segel_mod, malm);
    @import("virke").benchSteps(b, virke, .{
        .project = "segel",
        .root_source_file = b.path("bench/main.zig"),
        .target = target,
        .optimize = .ReleaseSafe,
        .imports = &.{.{ .name = "segel", .module = bench_segel_mod }},
    });

    const malm_bin = b.option([]const u8, "malm", "the malm command (default: malm on PATH)") orelse "malm";
    const proved_elide = b.option(bool, "proved-elide", "elide ReleaseSafe runtime checks inside unconditionally Z3-proved Malm functions") orelse false;
    const malm_step = b.step("malm", "Regenerate the Zig modules of segel's Malm sources");
    for (malm_modules) |m| {
        const gen = if (proved_elide)
            b.addSystemCommand(&.{ malm_bin, "emit-module", m[0], "-o", m[1], "--rt", "malm_rt", "--proved-elide" })
        else
            b.addSystemCommand(&.{ malm_bin, "emit-module", m[0], "-o", m[1], "--rt", "malm_rt" });
        gen.setCwd(b.path("."));
        gen.has_side_effects = true;
        malm_step.dependOn(&gen.step);
    }

    const malm_verify_step = b.step("malm-verify", "Run Z3 formal verification + verdict manifests across segel's verified Malm modules");
    for (verified_malm_modules) |src| {
        const manifest = b.fmt("specs/malm/{s}.edn", .{src["src/".len .. src.len - ".malm".len]});
        const v = b.addSystemCommand(&.{ malm_bin, "verify", src, "-I", "src", "--manifest", "--expect-manifest", manifest });
        v.setCwd(b.path("."));
        v.has_side_effects = true;
        malm_verify_step.dependOn(&v.step);
    }
}

fn addVirkeShared(b: *std.Build, mod: *std.Build.Module, virke: *std.Build.Dependency) void {
    mod.addImport("malm_rt", virke.module("malm_rt"));
    const rctx = b.createModule(.{
        .root_source_file = virke.path("src/runtime_ctx.zig"),
        .imports = &.{.{ .name = "sys", .module = mod.import_table.get("sys").? }},
    });
    mod.addImport("runtime_ctx", rctx);
    mod.addImport("j313_handoff", b.createModule(.{
        .root_source_file = virke.path("src/j313_handoff.zig"),
        .imports = &.{.{ .name = "runtime_ctx", .module = rctx }},
    }));
}

fn addMalmImports(b: *std.Build, mod: *std.Build.Module, malm: *std.Build.Dependency) void {
    const imports = &mod.import_table;
    mod.addImport("malm_static_int_map", malm.module("malm_static_int_map"));
    mod.addImport("malm_dirty_clip", malm.module("malm_dirty_clip"));
    for ([_][]const u8{ "ui_measure", "ui_motion_ease" }) |name| {
        mod.addImport(name, b.createModule(.{ .root_source_file = b.path(b.fmt("src/render/{s}.zig", .{name})) }));
    }
    for (malm_modules) |m| {
        mod.addImport(std.fs.path.stem(m[1]), b.createModule(.{
            .root_source_file = b.path(m[1]),
            .imports = &.{.{ .name = "malm_rt", .module = imports.get("malm_rt").? }},
        }));
    }
    for (malm_uses) |use| {
        for (use[1]) |path| imports.get(use[0]).?.addImport(path, imports.get(std.fs.path.stem(path)).?);
    }
    if (imports.get("sys")) |sys| imports.get("roder_malm").?.addImport("sys", sys);
    if (imports.get("snabb")) |snabb| imports.get("codecs_malm").?.addImport("snabb", snabb);
}

const glsl_modules = .{
    .{ "shaders", @import("src/render/shaders_malm.zig") },
    .{ "glass", @import("src/render/glass_malm.zig") },
};

pub const verified_malm_modules = [_][]const u8{
    "src/input/touchpad.malm",
    "src/input/keymap.malm",
    "src/input/router.malm",
    "src/hal/presence.malm",
    "src/hal/roder.malm",
    "src/render/emoji.malm",
    "src/render/ttf_math.malm",
    "src/render/ui_motion.malm",
    "src/render/plane.malm",
    "src/render/sgtg2_core.malm",
    "src/render/audit_core.malm",
    "src/bridge/dbus_wire.malm",
    "src/bridge/ipc_core.malm",
    "src/native/wl_wire.malm",
    "src/native/dnd_core.malm",
    "src/native/sao_core.malm",
    "src/native/draw_list_math.malm",
    "src/render/clip.malm",
    "src/render/scene.malm",
};

pub const malm_modules = [_][2][]const u8{
    .{ "src/render/clip.malm", "src/render/clip_malm.zig" },
    .{ "src/input/touchpad.malm", "src/input/touchpad_malm.zig" },
    .{ "src/input/gesture.malm", "src/input/gesture_malm.zig" },
    .{ "src/input/keymap.malm", "src/input/keymap_malm.zig" },
    .{ "src/hal/presence.malm", "src/hal/presence_malm.zig" },
    .{ "src/ring.malm", "src/ring_malm.zig" },
    .{ "src/render/ui_motion.malm", "src/render/ui_motion_malm.zig" },
    .{ "src/render/scene.malm", "src/render/scene_malm.zig" },
    .{ "src/limits.malm", "src/limits.zig" },
    .{ "src/input/router.malm", "src/input/router_malm.zig" },
    .{ "src/render/plane.malm", "src/render/plane_malm.zig" },
    .{ "src/render/ui.malm", "src/render/ui_malm.zig" },
    .{ "src/render/scene_state.malm", "src/render/scene_state_malm.zig" },
    .{ "src/render/shaders.malm", "src/render/shaders_malm.zig" },
    .{ "src/render/emoji.malm", "src/render/emoji_malm.zig" },
    .{ "src/render/ttf_math.malm", "src/render/ttf_math_malm.zig" },
    .{ "src/render/glass.malm", "src/render/glass_malm.zig" },
    .{ "src/render/sgtg2_core.malm", "src/render/sgtg2_core_malm.zig" },
    .{ "src/render/audit_core.malm", "src/render/audit_core_malm.zig" },
    .{ "src/bridge/codecs.malm", "src/bridge/codecs_malm.zig" },
    .{ "src/bridge/dbus_wire.malm", "src/bridge/dbus_wire_malm.zig" },
    .{ "src/bridge/ipc_core.malm", "src/bridge/ipc_core_malm.zig" },
    .{ "src/hal/roder.malm", "src/hal/roder_malm.zig" },
    .{ "src/native/wl_wire.malm", "src/native/wl_wire_malm.zig" },
    .{ "src/native/dnd_core.malm", "src/native/dnd_core_malm.zig" },
    .{ "src/native/sao_core.malm", "src/native/sao_core_malm.zig" },
    .{ "src/native/draw_list_math.malm", "src/native/draw_list_math_malm.zig" },
};

const malm_uses = [_]struct { []const u8, []const []const u8 }{
    .{ "codecs_malm", &.{ "../input/router_malm.zig", "../render/scene_malm.zig", "../input/touchpad_malm.zig", "../render/ui_malm.zig" } },
    .{ "draw_list_math_malm", &.{"../limits.zig"} },
    .{ "glass_malm", &.{"shaders_malm.zig"} },
    .{ "ipc_core_malm", &.{"../limits.zig"} },
    .{ "plane_malm", &.{"clip_malm.zig"} },
    .{ "scene_malm", &.{ "clip_malm.zig", "../limits.zig" } },
    .{ "scene_state_malm", &.{ "../limits.zig", "scene_malm.zig", "ui_malm.zig", "ui_motion_malm.zig" } },
    .{ "sgtg2_core_malm", &.{"../limits.zig"} },
    .{ "ui_malm", &.{ "../limits.zig", "scene_malm.zig", "ui_measure.zig" } },
    .{ "ui_motion_malm", &.{ "../limits.zig", "ui_malm.zig", "ui_motion_ease.zig" } },
};

fn treeArg(b: *std.Build, root: std.Build.Cache.Path, paths: []const u8) []const u8 {
    return b.fmt("{s}:{s}", .{ root.toString(b.allocator) catch @panic("OOM"), paths });
}

const core_id_sh =
    \\out=$1; libs=$2; shift 2
    \\id=$({ printf '%s\n' "$libs"; for t in "$@"; do
    \\  d=${t%%:*}; (cd "${d:-.}" && find ${t#*:} -type f ! -path 'src/clj/*' ! -path '*/.zig-cache/*' ! -path '*/zig-out/*' 2>/dev/null |
    \\     LC_ALL=C sort | while IFS= read -r f; do printf '%s ' "$f"; sha256sum < "$f"; done)
    \\done; } | sha256sum | cut -c1-16)
    \\printf 'pub const core_id = "%s";\n' "$id" > "$out"
;
