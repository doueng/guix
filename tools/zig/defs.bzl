load("@bazel_skylib//lib:paths.bzl", "paths")
load("@rules_cc//cc:action_names.bzl", "C_COMPILE_ACTION_NAME")
load("@rules_cc//cc:find_cc_toolchain.bzl", "find_cc_toolchain", "use_cc_toolchain")
load("@rules_cc//cc/common:cc_common.bzl", "cc_common")
load("@rules_cc//cc/common:cc_info.bzl", "CcInfo")

def _zig_cc_library_impl(ctx):
    zig = ctx.toolchains["@rules_zig//zig:toolchain_type"].zigtoolchaininfo
    target = ctx.toolchains["@rules_zig//zig/target:toolchain_type"].zigtargetinfo
    zig_exe = zig.zig_exe.file or zig.zig_exe.path
    zig_lib = zig.zig_lib.file.path if zig.zig_lib.file else zig.zig_lib.path
    tools = depset([f for f in [zig.zig_exe.file, zig.zig_lib.file, zig.validation] if f])
    env = {
        "ZIG_GLOBAL_CACHE_DIR": zig.zig_cache,
        "ZIG_LIB_DIR": zig_lib,
        "ZIG_LOCAL_CACHE_DIR": zig.zig_cache,
    }
    includes = depset([paths.dirname(h.path) for h in ctx.files.hdrs])

    objects = []
    for src in ctx.files.srcs:
        obj = ctx.actions.declare_file("{}_objs/{}.o".format(ctx.label.name, src.basename))
        args = ctx.actions.args()
        args.add_all(["cc", "-target", target.target, "-c"])

        # Debug info records the sandbox directory otherwise, so each machine that compiles
        # gets a different archive and misses the other's cache for whatever links it.
        args.add("-ffile-compilation-dir=.")
        args.add_all(ctx.attr.copts)
        args.add_all(includes, before_each = "-I")
        args.add("-o", obj)
        args.add(src)
        ctx.actions.run(
            executable = zig_exe,
            arguments = [args],
            env = env,
            inputs = depset([src] + ctx.files.hdrs, transitive = [tools]),
            outputs = [obj],
            mnemonic = "ZigCcCompile",
            progress_message = "zig cc %{input}",
            toolchain = "@rules_zig//zig:toolchain_type",
        )
        objects.append(obj)

    archive = ctx.actions.declare_file("lib{}.a".format(ctx.label.name))
    args = ctx.actions.args()
    args.add_all(["ar", "rcsD", archive])
    args.add_all(objects)
    ctx.actions.run(
        executable = zig_exe,
        arguments = [args],
        env = env,
        inputs = depset(objects, transitive = [tools]),
        outputs = [archive],
        mnemonic = "ZigAr",
        progress_message = "zig ar %{output}",
        toolchain = "@rules_zig//zig:toolchain_type",
    )

    linker_input = cc_common.create_linker_input(
        owner = ctx.label,
        libraries = depset([cc_common.create_library_to_link(
            actions = ctx.actions,
            static_library = archive,
        )]),
    )
    return [
        DefaultInfo(files = depset([archive])),
        CcInfo(
            compilation_context = cc_common.create_compilation_context(
                headers = depset(ctx.files.hdrs),
                includes = includes,
            ),
            linking_context = cc_common.create_linking_context(
                linker_inputs = depset([linker_input]),
            ),
        ),
    ]

zig_cc_library = rule(
    implementation = _zig_cc_library_impl,
    doc = "A static C library for the target platform, compiled by `zig cc`, for the `deps` of rules_zig targets.",
    attrs = {
        "srcs": attr.label_list(allow_files = [".c"], mandatory = True),
        "hdrs": attr.label_list(allow_files = [".h"], doc = "Headers; each one's directory is an include path here and in dependents."),
        "copts": attr.string_list(),
    },
    toolchains = [
        "@rules_zig//zig:toolchain_type",
        "@rules_zig//zig/target:toolchain_type",
    ],
    provides = [CcInfo],
)

def _zig_shared_compiler_rt_impl(ctx):
    zig = ctx.toolchains["@rules_zig//zig:toolchain_type"].zigtoolchaininfo
    target = ctx.toolchains["@rules_zig//zig/target:toolchain_type"].zigtargetinfo
    cc_toolchain = find_cc_toolchain(ctx)
    feature_configuration = cc_common.configure_features(
        ctx = ctx,
        cc_toolchain = cc_toolchain,
        requested_features = ctx.features,
        unsupported_features = ctx.disabled_features + ["thin_lto", "fdo_instrument", "fdo_optimize", "cs_fdo_instrument", "cs_fdo_optimize"],
    )

    zig_exe = zig.zig_exe.file or zig.zig_exe.path
    zig_lib = zig.zig_lib.file.path if zig.zig_lib.file else zig.zig_lib.path
    tools = depset([f for f in [zig.zig_exe.file, zig.zig_lib.file, zig.validation] if f])
    env = {
        "ZIG_GLOBAL_CACHE_DIR": zig.zig_cache,
        "ZIG_LOCAL_CACHE_DIR": zig.zig_cache,
    }

    empty_zig = ctx.actions.declare_file(ctx.label.name + "_root.zig")
    ctx.actions.write(empty_zig, "")

    raw_bc = ctx.actions.declare_file(ctx.label.name + ".raw.bc")
    args = ctx.actions.args()
    args.add_all([
        "build-obj",
        "--zig-lib-dir", zig_lib,
        "--cache-dir", zig.zig_cache,
        "--global-cache-dir", zig.zig_cache,
        "-target", target.target,
        "-lc",
        "-fPIC",
        "-fno-lto",
        "-fcompiler-rt",
        "-OReleaseFast",
        # Strip DWARF !DIFile metadata so the sandbox's absolute --cache-dir
        # path is not embedded in shared_compiler_rt.raw.bc (which otherwise
        # changes shared_compiler_rt.o and invalidates every Zig link across
        # machines and sandboxes).
        "-fstrip",
        "-fno-stack-protector",
        "-fllvm",
        "-fno-libllvm",
        "-fno-lld",
        "-fno-emit-bin",
    ])
    args.add(raw_bc, format = "--verbose-llvm-bc=%s")
    args.add(empty_zig)
    ctx.actions.run(
        executable = zig_exe,
        arguments = [args],
        env = env,
        inputs = depset([empty_zig], transitive = [tools]),
        outputs = [raw_bc],
        mnemonic = "ZigSharedCompilerRtEmit",
        progress_message = "zig build-obj shared compiler-rt",
        toolchain = "@rules_zig//zig:toolchain_type",
    )

    obj = ctx.actions.declare_file(ctx.label.name + ".o")
    cc_exe = cc_common.get_tool_for_action(
        feature_configuration = feature_configuration,
        action_name = C_COMPILE_ACTION_NAME,
    )
    cc_env = cc_common.get_environment_variables(
        feature_configuration = feature_configuration,
        action_name = C_COMPILE_ACTION_NAME,
        variables = cc_common.create_compile_variables(
            feature_configuration = feature_configuration,
            cc_toolchain = cc_toolchain,
            source_file = raw_bc.path,
            output_file = obj.path,
            use_pic = True,
        ),
    )
    cc_vars = cc_common.create_compile_variables(
        feature_configuration = feature_configuration,
        cc_toolchain = cc_toolchain,
        source_file = raw_bc.path,
        output_file = obj.path,
        use_pic = True,
        user_compile_flags = [
            "-O3",
            "-fPIC",
            "-fno-lto",
            "-ffunction-sections",
            "-fdata-sections",
            "-Xclang",
            "-fmerge-functions",
        ],
    )
    cc_cmd = cc_common.get_memory_inefficient_command_line(
        feature_configuration = feature_configuration,
        action_name = C_COMPILE_ACTION_NAME,
        variables = cc_vars,
    )
    cc_args = ctx.actions.args()
    cc_args.add_all(cc_cmd)
    ctx.actions.run(
        executable = cc_exe,
        arguments = [cc_args],
        env = cc_env,
        inputs = depset([raw_bc], transitive = [cc_toolchain.all_files]),
        outputs = [obj],
        mnemonic = "ZigSharedCompilerRtCompile",
        progress_message = "Compiling shared Zig compiler-rt %{output}",
    )

    return [DefaultInfo(files = depset([obj]))]

zig_shared_compiler_rt = rule(
    implementation = _zig_shared_compiler_rt_impl,
    doc = "Compiles Zig's compiler_rt once per target platform so all Zig targets share one cached object.",
    fragments = ["cpp"],
    toolchains = [
        "@rules_zig//zig:toolchain_type",
        "@rules_zig//zig/target:toolchain_type",
    ] + use_cc_toolchain(),
)
