"""Bazel rules to build a stripped libLLVM-free Zig 0.17.1 compiler and minimal SDK."""

def _nollvm_split_build_transition_impl(_settings, _attr):
    # Compile zig_nollvm itself using the bootstrap Zig frontend + our 16-shard
    # bc_split + hermetic-llvm distributed ThinLTO parallel backend (parallel
    # compilation across all cores + full cross-shard inlining at -O3).
    thin_lto_features = [
        "thin_lto",
        "-thin_lto_all_linkstatic_use_shared_nonlto_backends",
    ]
    return {
        "//command_line_option:features": thin_lto_features,
        "//command_line_option:host_features": thin_lto_features,
        "@rules_zig//zig/settings:bootstrapped": False,
        "@rules_zig//zig/settings:mode": "release_fast",
        "@rules_zig//zig/settings:host_mode": "release_fast",
        "@rules_zig//zig/settings:use_cc_toolchain_codegen": True,
        "@rules_zig//zig/settings:host_use_cc_toolchain_codegen": True,
        "@rules_zig//zig/settings:bc_splitter": "//tools/zig/bc_split:bc_split",
        "@rules_zig//zig/settings:split_shards": 16,
        "@rules_zig//zig/settings:shared_compiler_rt": "//tools/zig:shared_compiler_rt",
        "@rules_zig//zig/settings:use_standalone_translate_c": False,
        "@rules_zig//zig/settings:incremental": False,
    }

_nollvm_split_build_transition = transition(
    implementation = _nollvm_split_build_transition_impl,
    inputs = [],
    outputs = [
        "//command_line_option:features",
        "//command_line_option:host_features",
        "@rules_zig//zig/settings:bootstrapped",
        "@rules_zig//zig/settings:mode",
        "@rules_zig//zig/settings:host_mode",
        "@rules_zig//zig/settings:use_cc_toolchain_codegen",
        "@rules_zig//zig/settings:host_use_cc_toolchain_codegen",
        "@rules_zig//zig/settings:bc_splitter",
        "@rules_zig//zig/settings:split_shards",
        "@rules_zig//zig/settings:shared_compiler_rt",
        "@rules_zig//zig/settings:use_standalone_translate_c",
        "@rules_zig//zig/settings:incremental",
    ],
)

def _zig_nollvm_binary_impl(ctx):
    actual = ctx.attr.actual[0]
    exe = actual[DefaultInfo].files_to_run.executable
    out = ctx.actions.declare_file(ctx.label.name)
    ctx.actions.symlink(output = out, target_file = exe, is_executable = True)
    return [
        DefaultInfo(
            executable = out,
            files = depset([out]),
            runfiles = actual[DefaultInfo].default_runfiles,
        ),
    ]

zig_nollvm_binary = rule(
    implementation = _zig_nollvm_binary_impl,
    executable = True,
    attrs = {
        "actual": attr.label(
            mandatory = True,
            cfg = _nollvm_split_build_transition,
        ),
    },
)

def _zig_stripped_lib_impl(ctx):
    srcs = ctx.files.srcs
    zig_h = [f for f in srcs if f.basename == "zig.h"][0]
    lib_root = zig_h.dirname
    out_lib = ctx.actions.declare_directory(ctx.label.name)

    cmd = """set -eu
mkdir -p "{out}"
for d in std compiler compiler_rt c include init; do
  if [ -d "{src}/$d" ]; then
    cp -a "{src}/$d" "{out}/$d"
  fi
done
for f in compiler_rt.zig c.zig fuzzer.zig ubsan_rt.zig zig.h; do
  if [ -f "{src}/$f" ]; then
    cp -a "{src}/$f" "{out}/$f"
  fi
done
""".format(src = lib_root, out = out_lib.path)

    ctx.actions.run_shell(
        command = cmd,
        inputs = srcs,
        outputs = [out_lib],
        mnemonic = "ZigStripLibDir",
        progress_message = "Assembling stripped Zig lib/ directory (without multi-OS libc/libcxx)",
        use_default_shell_env = True,
    )
    return [DefaultInfo(files = depset([out_lib]))]

zig_stripped_lib = rule(
    implementation = _zig_stripped_lib_impl,
    attrs = {
        "srcs": attr.label_list(allow_files = True, mandatory = True),
    },
)

def _bootstrap_only_transition_impl(_settings, _attr):
    return {
        "@rules_zig//zig/settings:bootstrapped": False,
        "@rules_zig//zig/settings:bc_splitter": "@rules_zig//zig/settings:no_bc_splitter",
        "@rules_zig//zig/settings:split_shards": 1,
        "@rules_zig//zig/settings:use_cc_toolchain_codegen": False,
        "@rules_zig//zig/settings:host_use_cc_toolchain_codegen": False,
        "@rules_zig//zig/settings:shared_compiler_rt": "@rules_zig//zig/settings:no_shared_compiler_rt",
        "@rules_zig//zig/settings:use_standalone_translate_c": False,
    }

_bootstrap_only_transition = transition(
    implementation = _bootstrap_only_transition_impl,
    inputs = [],
    outputs = [
        "@rules_zig//zig/settings:bootstrapped",
        "@rules_zig//zig/settings:bc_splitter",
        "@rules_zig//zig/settings:split_shards",
        "@rules_zig//zig/settings:use_cc_toolchain_codegen",
        "@rules_zig//zig/settings:host_use_cc_toolchain_codegen",
        "@rules_zig//zig/settings:shared_compiler_rt",
        "@rules_zig//zig/settings:use_standalone_translate_c",
    ],
)

def _zig_bootstrap_translate_c_impl(ctx):
    zig = ctx.toolchains["@rules_zig//zig:toolchain_type"].zigtoolchaininfo
    zig_exe = zig.zig_exe.file
    zig_lib = zig.zig_lib.file
    shim = ctx.executable.shim

    out = ctx.actions.declare_file(ctx.label.name)
    script = """#!/bin/sh
set -eu
RF="$0.runfiles/_main"
export ZIG_BOOTSTRAP_EXE="$RF/{zig_exe}"
export ZIG_BOOTSTRAP_LIB="$RF/{zig_lib}"
export ZIG_GLOBAL_CACHE_DIR="/tmp/zig-cache"
export ZIG_LOCAL_CACHE_DIR="/tmp/zig-cache"
exec "$RF/{shim}" "$@"
""".format(
        zig_exe = zig_exe.short_path if zig_exe else zig.zig_exe.path,
        zig_lib = zig_lib.short_path if zig_lib else zig.zig_lib.path,
        shim = shim.short_path,
    )
    ctx.actions.write(output = out, content = script, is_executable = True)

    runfiles_files = [shim]
    if zig_exe:
        runfiles_files.append(zig_exe)
    if zig_lib:
        runfiles_files.append(zig_lib)
    if zig.validation:
        runfiles_files.append(zig.validation)

    return [
        DefaultInfo(
            executable = out,
            files = depset([out]),
            runfiles = ctx.runfiles(files = runfiles_files),
        ),
    ]

zig_bootstrap_translate_c = rule(
    implementation = _zig_bootstrap_translate_c_impl,
    executable = True,
    cfg = _bootstrap_only_transition,
    attrs = {
        "shim": attr.label(
            mandatory = True,
            executable = True,
            cfg = "exec",
        ),
    },
    toolchains = ["@rules_zig//zig:toolchain_type"],
)
