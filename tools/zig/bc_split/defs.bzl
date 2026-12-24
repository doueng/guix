"""Transition wrapper that builds bc_split without depending on bc_splitter (breaks Bazel cycle)."""

def _unsplit_tool_transition_impl(_settings, _attr):
    return {
        "@rules_zig//zig/settings:bootstrapped": False,
        "@rules_zig//zig/settings:bc_splitter": "@rules_zig//zig/settings:no_bc_splitter",
        "@rules_zig//zig/settings:split_shards": 1,
        "@rules_zig//zig/settings:mode": "release_fast",
        "@rules_zig//zig/settings:host_mode": "release_fast",
        "@rules_zig//zig/settings:use_cc_toolchain_codegen": False,
        "@rules_zig//zig/settings:host_use_cc_toolchain_codegen": False,
        "@rules_zig//zig/settings:shared_compiler_rt": "@rules_zig//zig/settings:no_shared_compiler_rt",
        "@rules_zig//zig/settings:use_standalone_translate_c": False,
    }

_unsplit_tool_transition = transition(
    implementation = _unsplit_tool_transition_impl,
    inputs = [],
    outputs = [
        "@rules_zig//zig/settings:bootstrapped",
        "@rules_zig//zig/settings:bc_splitter",
        "@rules_zig//zig/settings:split_shards",
        "@rules_zig//zig/settings:mode",
        "@rules_zig//zig/settings:host_mode",
        "@rules_zig//zig/settings:use_cc_toolchain_codegen",
        "@rules_zig//zig/settings:host_use_cc_toolchain_codegen",
        "@rules_zig//zig/settings:shared_compiler_rt",
        "@rules_zig//zig/settings:use_standalone_translate_c",
    ],
)

def _unsplit_zig_tool_impl(ctx):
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

unsplit_zig_tool = rule(
    implementation = _unsplit_zig_tool_impl,
    executable = True,
    attrs = {
        "actual": attr.label(
            mandatory = True,
            cfg = _unsplit_tool_transition,
        ),
    },
)
