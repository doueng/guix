"""Bazel rules for Snabb (Clojure/Babashka libraries, cached tests, and 64K-aligned core-image binaries)."""

SnabbInfo = provider(
    doc = "Transitive Clojure/Snabb source files and classpath directories.",
    fields = {
        "srcs": "depset of source Files",
        "classpaths": "depset of classpath root directories",
    },
)

def _snabb_library_impl(ctx):
    cp_roots = [ctx.label.package + "/" + d if ctx.label.package else d for d in ctx.attr.classpath_roots]
    if not cp_roots:
        cp_roots = [ctx.label.package or "."]
    return [
        DefaultInfo(files = depset(ctx.files.srcs)),
        SnabbInfo(
            srcs = depset(ctx.files.srcs, transitive = [d[SnabbInfo].srcs for d in ctx.attr.deps]),
            classpaths = depset(cp_roots, transitive = [d[SnabbInfo].classpaths for d in ctx.attr.deps]),
        ),
    ]

snabb_library = rule(
    implementation = _snabb_library_impl,
    attrs = {
        "srcs": attr.label_list(allow_files = True, mandatory = True),
        "classpath_roots": attr.string_list(default = []),
        "deps": attr.label_list(providers = [SnabbInfo]),
    },
)

def _snabb_test_impl(ctx):
    runner = ctx.actions.declare_file(ctx.label.name + "_runner.sh")
    namespaces = ctx.attr.test_namespaces
    if namespaces and (ctx.attr.expr or ctx.file.main):
        fail("test_namespaces replaces main and expr; set only one of them")
    deps = ctx.attr.deps + ([ctx.attr._test_runner] if namespaces else [])
    expr = ctx.attr.expr
    if namespaces:
        expr = "(require 'snabb-test.runner) (snabb-test.runner/run-and-exit! '[{}])".format(" ".join(namespaces))
    cps = depset(transitive = [d[SnabbInfo].classpaths for d in deps]).to_list()
    cp_arg = ("-cp " + ":".join(cps)) if cps else ""
    prefix = ("../" * len(ctx.attr.chdir.split("/"))) if ctx.attr.chdir else ""
    env_items = []
    for k, v in ctx.attr.env.items():
        expanded = ctx.expand_location(v, ctx.attr.data)
        env_items.append('export {}="{}"'.format(k, expanded))
    env_lines = "\n".join(env_items)
    cd_line = ('cd "{}"'.format(ctx.attr.chdir)) if ctx.attr.chdir else ""
    snabb = ctx.executable.snabb or ctx.executable._snabb
    if ctx.attr.chdir:
        snabb_path = prefix + snabb.short_path
        main_path = prefix + ctx.file.main.short_path if ctx.file.main else ""
        cp_arg = ("-cp " + ":".join([prefix + c for c in cps])) if cps else ""
    else:
        snabb_path = snabb.short_path
        main_path = ctx.file.main.short_path if ctx.file.main else ""

    if expr:
        exec_line = 'exec "{snabb}" {cp_arg} -e \'{expr}\''.format(
            snabb = snabb_path,
            cp_arg = cp_arg,
            expr = expr.replace("'", "'\"'\"'"),
        )
    else:
        extra = " ".join(['"{}"'.format(ctx.expand_location(a, ctx.attr.data)) for a in ctx.attr.args])
        exec_line = 'exec "{snabb}" {cp_arg} "{main}" {extra}'.format(
            snabb = snabb_path,
            cp_arg = cp_arg,
            main = main_path,
            extra = extra,
        )

    script = """#!/bin/sh
set -eu
export RUNFILES_ROOT="$PWD"
export HOME="${{TEST_TMPDIR:-/tmp}}"
_SNABB_SHIM="${{TEST_TMPDIR:-/tmp}}/.snabb-bin"
mkdir -p "$_SNABB_SHIM"
ln -sf "$RUNFILES_ROOT/{snabb_runfiles}" "$_SNABB_SHIM/snabb"
ln -sf "$RUNFILES_ROOT/{snabb_runfiles}" "$_SNABB_SHIM/bb"
{env_lines}
export PATH="$_SNABB_SHIM:${{PATH:-/run/current-system/profile/bin:/bin:/usr/bin}}"
{cd_line}
{exec_line}
""".format(
        snabb_runfiles = snabb.short_path,
        env_lines = env_lines,
        cd_line = cd_line,
        exec_line = exec_line,
    )
    ctx.actions.write(output = runner, content = script, is_executable = True)

    direct = list(ctx.files.data)
    if ctx.file.main:
        direct.append(ctx.file.main)
    transitive_files = depset(
        direct,
        transitive = [d[SnabbInfo].srcs for d in deps],
    )
    runfiles = ctx.runfiles([snabb], transitive_files = transitive_files).merge(
        (ctx.attr.snabb or ctx.attr._snabb)[DefaultInfo].default_runfiles,
    )
    for d in ctx.attr.data:
        runfiles = runfiles.merge(d[DefaultInfo].default_runfiles)
    return [DefaultInfo(executable = runner, runfiles = runfiles)]

snabb_test = rule(
    implementation = _snabb_test_impl,
    test = True,
    attrs = {
        "main": attr.label(allow_single_file = [".clj", ".bb"]),
        "expr": attr.string(default = ""),
        "test_namespaces": attr.string_list(
            doc = "clojure.test namespaces to run instead of main or expr. Set shard_count to split their tests over that many processes.",
        ),
        "chdir": attr.string(default = ""),
        "deps": attr.label_list(providers = [SnabbInfo]),
        "data": attr.label_list(allow_files = True),
        "env": attr.string_dict(default = {}),
        "snabb": attr.label(
            doc = "The snabb that runs the test, when the test is of the runtime itself; else the pinned one.",
            executable = True,
            cfg = "target",
        ),
        "_snabb": attr.label(
            default = Label("//tools/toolchains:snabb"),
            executable = True,
            cfg = "exec",
        ),
        "_test_runner": attr.label(
            default = Label("//tools/snabb:test_runner"),
            providers = [SnabbInfo],
        ),
    },
)

def _snabb_image_binary_impl(ctx):
    """Appends a 64 KiB-aligned pre-booted snabb core image to a raw executable (snabb, tern, skal, segel)."""
    raw = ctx.executable.raw_binary
    img = ctx.actions.declare_file(ctx.label.name + ".img")
    out = ctx.actions.declare_file(ctx.label.name)

    ctx.actions.run(
        executable = raw,
        arguments = ["--dump-image", img.path],
        outputs = [img],
        mnemonic = "SnabbDumpImage",
        progress_message = "Dumping snabb core image for %{output}",
    )

    ctx.actions.run_shell(
        inputs = [raw, img],
        outputs = [out],
        command = 'cp "$1" "$3" && chmod u+w "$3" && truncate -s %65536 "$3" && cat "$2" >> "$3" && chmod +x "$3"',
        arguments = [raw.path, img.path, out.path],
        use_default_shell_env = True,
        mnemonic = "SnabbAppendImage",
        progress_message = "Appending 64K-aligned core image to %{output}",
    )
    return [DefaultInfo(executable = out, files = depset([out]))]

snabb_image_binary = rule(
    implementation = _snabb_image_binary_impl,
    executable = True,
    attrs = {
        "raw_binary": attr.label(executable = True, cfg = "target", mandatory = True),
    },
)
