"""C libraries compiled once by the resolved Zig toolchain and linked into Zig targets."""

load("@bazel_skylib//lib:paths.bzl", "paths")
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
