load("@rules_zig//zig:defs.bzl", "zig_library")

MalmInfo = provider(
    doc = "Transitive .malm sources and include directories.",
    fields = {
        "srcs": "depset of .malm Files",
        "include_dirs": "depset of include directory paths",
    },
)

def _malm_library_impl(ctx):
    direct_srcs = ctx.files.srcs
    if ctx.attr.include_dirs:
        direct_incs = [
            (ctx.label.package + "/" + d if ctx.label.package else d)
            for d in ctx.attr.include_dirs
        ]
    else:
        direct_incs = [ctx.label.package] if ctx.label.package else ["."]
    return [
        DefaultInfo(files = depset(direct_srcs)),
        MalmInfo(
            srcs = depset(direct_srcs, transitive = [d[MalmInfo].srcs for d in ctx.attr.deps]),
            include_dirs = depset(direct_incs, transitive = [d[MalmInfo].include_dirs for d in ctx.attr.deps]),
        ),
    ]

malm_library = rule(
    implementation = _malm_library_impl,
    attrs = {
        "srcs": attr.label_list(allow_files = [".malm"], mandatory = True),
        "include_dirs": attr.string_list(default = []),
        "deps": attr.label_list(providers = [MalmInfo]),
    },
)

def _malm_emit_impl(ctx):
    out_name = ctx.attr.out_name or (ctx.file.src.basename[:-len(".malm")] + "_malm.zig")
    out = ctx.actions.declare_file(out_name)
    outputs = [out]

    args = ctx.actions.args()
    args.add("emit-module")
    args.add(ctx.file.src)
    args.add("-o", out)
    if ctx.attr.rt:
        args.add("--rt", ctx.attr.rt)
    if ctx.attr.proved_elide:
        args.add("--proved-elide")
    if ctx.attr.facts_out:
        facts_file = ctx.actions.declare_file(ctx.attr.facts_out)
        outputs.append(facts_file)
        args.add("--facts", facts_file)
        args.add("--mode", ctx.attr.facts_mode)

    inc_dirs = depset(
        [
            (ctx.label.package + "/" + d if (ctx.label.package and not d.startswith("/")) else d)
            for d in ctx.attr.include_dirs
        ],
        transitive = [d[MalmInfo].include_dirs for d in ctx.attr.deps],
    )
    for d in inc_dirs.to_list():
        args.add("-I", d)

    inputs = depset(
        [ctx.file.src],
        transitive = [d[MalmInfo].srcs for d in ctx.attr.deps],
    )

    ctx.actions.run(
        executable = ctx.executable._malm,
        arguments = [args],
        inputs = inputs,
        outputs = outputs,
        mnemonic = "MalmEmit",
        progress_message = "Emitting Malm module %{input} -> %{output}",
        use_default_shell_env = False,
    )
    return [DefaultInfo(files = depset([out]))]

malm_emit = rule(
    implementation = _malm_emit_impl,
    attrs = {
        "src": attr.label(allow_single_file = [".malm"], mandatory = True),
        "out_name": attr.string(default = ""),
        "deps": attr.label_list(providers = [MalmInfo]),
        "include_dirs": attr.string_list(default = []),
        "rt": attr.string(default = "malm_rt"),
        "proved_elide": attr.bool(default = False),
        "facts_out": attr.string(default = ""),
        "facts_mode": attr.string(default = "fast"),
        "_malm": attr.label(
            default = Label("//tools/toolchains:malm"),
            executable = True,
            cfg = "exec",
        ),
    },
)

def _malm_facts_impl(ctx):
    out_name = ctx.attr.out_name or (ctx.label.name + ".json")
    out = ctx.actions.declare_file(out_name)

    args = ctx.actions.args()
    args.add("map")
    args.add(ctx.file.src)
    args.add("--facts", out)
    args.add("--mode", ctx.attr.mode)
    if ctx.attr.require_codegen:
        args.add("--require-codegen")

    inc_dirs = depset(
        [
            (ctx.label.package + "/" + d if (ctx.label.package and not d.startswith("/")) else d)
            for d in ctx.attr.include_dirs
        ],
        transitive = [d[MalmInfo].include_dirs for d in ctx.attr.deps],
    )
    for d in inc_dirs.to_list():
        args.add("-I", d)

    inputs = depset(
        [ctx.file.src],
        transitive = [d[MalmInfo].srcs for d in ctx.attr.deps],
    )

    ctx.actions.run(
        executable = ctx.executable._malm,
        arguments = [args],
        inputs = inputs,
        outputs = [out],
        mnemonic = "MalmFacts",
        progress_message = "Collecting Malm compiler facts %{input} -> %{output}",
        use_default_shell_env = False,
    )
    return [DefaultInfo(files = depset([out]))]

malm_facts = rule(
    implementation = _malm_facts_impl,
    attrs = {
        "src": attr.label(allow_single_file = [".malm"], mandatory = True),
        "out_name": attr.string(default = ""),
        "deps": attr.label_list(providers = [MalmInfo]),
        "include_dirs": attr.string_list(default = []),
        "mode": attr.string(default = "fast"),
        "require_codegen": attr.bool(default = True),
        "_malm": attr.label(
            default = Label("//tools/toolchains:malm"),
            executable = True,
            cfg = "exec",
        ),
    },
)

def _edn_str(s):
    return '"' + s.replace("\\", "\\\\").replace('"', '\\"') + '"'

def _malm_effect_test_impl(ctx):
    spec_file = ctx.actions.declare_file(ctx.label.name + "_spec.edn")
    forbid_edn = "[" + " ".join([_edn_str(e) for e in ctx.attr.forbid_effects]) + "]"
    allow_pairs = []
    for k, vs in ctx.attr.allow_effects.items():
        allow_pairs.append(_edn_str(k) + " [" + " ".join([_edn_str(v) for v in vs]) + "]")
    allow_edn = "{" + " ".join(allow_pairs) + "}"
    code_pairs = [_edn_str(k) + " " + str(v) for k, v in ctx.attr.max_code_bytes.items()]
    ir_pairs = [_edn_str(k) + " " + str(v) for k, v in ctx.attr.max_ir_after.items()]
    spec_content = (
        "{:require-codegen " + ("true" if ctx.attr.require_codegen else "false") +
        "\n :forbid-effects " + forbid_edn +
        "\n :allow-effects " + allow_edn +
        "\n :max-code-bytes {" + " ".join(code_pairs) + "}" +
        "\n :max-ir-after {" + " ".join(ir_pairs) + "}}\n"
    )
    ctx.actions.write(output = spec_file, content = spec_content)

    runner = ctx.actions.declare_file(ctx.label.name + "_runner.sh")
    script = """#!/bin/sh
set -eu
exec "{snabb}" "{checker}" "{facts}" "{spec}"
""".format(
        snabb = ctx.executable._snabb.short_path,
        checker = ctx.file._checker.short_path,
        facts = ctx.file.facts.short_path,
        spec = spec_file.short_path,
    )
    ctx.actions.write(output = runner, content = script, is_executable = True)

    runfiles = ctx.runfiles(
        files = [ctx.file.facts, spec_file, ctx.file._checker],
    ).merge(ctx.attr._snabb[DefaultInfo].default_runfiles)
    return [DefaultInfo(executable = runner, runfiles = runfiles)]

malm_effect_test = rule(
    implementation = _malm_effect_test_impl,
    test = True,
    attrs = {
        "facts": attr.label(allow_single_file = [".json"], mandatory = True),
        "forbid_effects": attr.string_list(default = []),
        "allow_effects": attr.string_list_dict(default = {}),
        "max_code_bytes": attr.string_dict(default = {}),
        "max_ir_after": attr.string_dict(default = {}),
        "require_codegen": attr.bool(default = True),
        "_checker": attr.label(
            default = Label("//tools/malm:check_facts.clj"),
            allow_single_file = True,
        ),
        "_snabb": attr.label(
            default = Label("//tools/toolchains:snabb"),
            executable = True,
            cfg = "exec",
        ),
    },
)

def _malm_emit_rt_impl(ctx):
    out = ctx.actions.declare_file(ctx.attr.out_name)
    ctx.actions.run(
        executable = ctx.executable._malm,
        arguments = ["emit-rt", "-o", out.path],
        outputs = [out],
        mnemonic = "MalmEmitRt",
        progress_message = "Emitting Malm runtime %{output}",
        use_default_shell_env = False,
    )
    return [DefaultInfo(files = depset([out]))]

malm_emit_rt = rule(
    implementation = _malm_emit_rt_impl,
    attrs = {
        "out_name": attr.string(default = "malm_rt.zig"),
        "_malm": attr.label(
            default = Label("//tools/toolchains:malm"),
            executable = True,
            cfg = "exec",
        ),
    },
)

def _malm_check_test_impl(ctx):
    runner = ctx.actions.declare_file(ctx.label.name + "_runner.sh")
    inc_dirs = depset(
        [
            (ctx.label.package + "/" + d if (ctx.label.package and not d.startswith("/")) else d)
            for d in ctx.attr.include_dirs
        ],
        transitive = [d[MalmInfo].include_dirs for d in ctx.attr.deps],
    )
    inc_flags = " ".join(["-I " + d for d in inc_dirs.to_list()])
    manifest = getattr(ctx.file, "expect_manifest", None)
    extra_args = list(ctx.attr.extra_args)
    if ctx.attr.subcmd == "verify" and not manifest:
        extra_args.append("--fail-on-unknown")
    extra_flags = " ".join(extra_args)
    files = [ctx.file.src]

    script = """#!/bin/sh
set -eu
exec "{malm}" {subcmd} "{src}" {inc_flags} {extra_flags}
"""
    if manifest:
        files.append(manifest)

        script = """#!/bin/sh
set -eu
got="$TEST_TMPDIR/manifest.edn"
if ! "{malm}" {subcmd} "{src}" {inc_flags} {extra_flags} --expect-manifest "{manifest}" --manifest-out "$got"; then
  echo "FAIL: {src}: a counterexample, or a proof weaker than {manifest} records"
  exit 1
fi
if ! diff -u "{manifest}" "$got"; then
  echo "FAIL: {manifest} is stale; if the change above is meant, run malm verify {src} {inc_flags} --manifest-out {manifest}"
  exit 1
fi
"""
    script = script.format(
        malm = ctx.executable._malm.short_path,
        subcmd = ctx.attr.subcmd,
        src = ctx.file.src.short_path,
        inc_flags = inc_flags,
        extra_flags = extra_flags,
        manifest = manifest.short_path if manifest else "",
    )
    ctx.actions.write(output = runner, content = script, is_executable = True)

    runfiles = ctx.runfiles(
        files = files,
        transitive_files = depset(transitive = [d[MalmInfo].srcs for d in ctx.attr.deps]),
    ).merge(ctx.attr._malm[DefaultInfo].default_runfiles)

    return [DefaultInfo(executable = runner, runfiles = runfiles)]

malm_verify_test = rule(
    implementation = _malm_check_test_impl,
    test = True,
    attrs = {
        "src": attr.label(allow_single_file = [".malm"], mandatory = True),
        "deps": attr.label_list(providers = [MalmInfo]),
        "include_dirs": attr.string_list(default = []),
        "subcmd": attr.string(default = "verify"),
        "extra_args": attr.string_list(default = ["--manifest"]),
        "expect_manifest": attr.label(
            doc = "Recorded proofs (malm verify --manifest-out); the test fails when the module's differ. Without them every function must be proved.",
            allow_single_file = [".edn"],
        ),
        "_malm": attr.label(
            default = Label("//tools/toolchains:malm"),
            executable = True,
            cfg = "exec",
        ),
    },
)

malm_quint_test = rule(
    implementation = _malm_check_test_impl,
    test = True,
    attrs = {
        "src": attr.label(allow_single_file = [".malm"], mandatory = True),
        "deps": attr.label_list(providers = [MalmInfo]),
        "include_dirs": attr.string_list(default = []),
        "subcmd": attr.string(default = "quint"),
        "extra_args": attr.string_list(default = []),
        "_malm": attr.label(
            default = Label("//tools/toolchains:malm"),
            executable = True,
            cfg = "exec",
        ),
    },
)

malm_pbt_test = rule(
    implementation = _malm_check_test_impl,
    test = True,
    attrs = {
        "src": attr.label(allow_single_file = [".malm"], mandatory = True),
        "deps": attr.label_list(providers = [MalmInfo]),
        "include_dirs": attr.string_list(default = []),
        "subcmd": attr.string(default = "pbt"),
        "extra_args": attr.string_list(default = []),
        "_malm": attr.label(
            default = Label("//tools/toolchains:malm"),
            executable = True,
            cfg = "exec",
        ),
    },
)

def _malm_run_test_impl(ctx):
    runner = ctx.actions.declare_file(ctx.label.name + "_runner.sh")
    inc_dirs = depset(
        [
            (ctx.label.package + "/" + d if (ctx.label.package and not d.startswith("/")) else d)
            for d in ctx.attr.include_dirs
        ],
        transitive = [d[MalmInfo].include_dirs for d in ctx.attr.deps],
    )
    inc_flags = " ".join(["-I " + d for d in inc_dirs.to_list()])
    script = """#!/bin/sh
set -eu
out=$("{malm}" run "{src}" {inc_flags})
if [ "$out" != "{expected}" ]; then
  echo "FAIL: malm run {src} returned '$out', expected '{expected}'" >&2
  exit 1
fi
""".format(
        malm = ctx.executable._malm.short_path,
        src = ctx.file.src.short_path,
        inc_flags = inc_flags,
        expected = ctx.attr.expected,
    )
    ctx.actions.write(output = runner, content = script, is_executable = True)
    runfiles = ctx.runfiles(
        files = [ctx.file.src],
        transitive_files = depset(transitive = [d[MalmInfo].srcs for d in ctx.attr.deps]),
    ).merge(ctx.attr._malm[DefaultInfo].default_runfiles)
    return [DefaultInfo(executable = runner, runfiles = runfiles)]

malm_run_test = rule(
    implementation = _malm_run_test_impl,
    test = True,
    attrs = {
        "src": attr.label(allow_single_file = [".malm"], mandatory = True),
        "deps": attr.label_list(providers = [MalmInfo]),
        "include_dirs": attr.string_list(default = []),
        "expected": attr.string(default = "0"),
        "_malm": attr.label(
            default = Label("//tools/toolchains:malm"),
            executable = True,
            cfg = "exec",
        ),
    },
)

def malm_zig_module(
        name,
        src,
        import_name = None,
        out_name = "",
        deps = [],
        emit_deps = None,
        verify_deps = None,
        include_dirs = [],
        zig_deps = [],
        zig_import_names = {},
        rt = "malm_rt",
        rt_dep = "//projects/virke:malm_rt",
        proved_elide = False,
        verify = True,
        verify_args = ["--manifest"],
        expect_manifest = None,
        quint = False,
        pbt = False,
        pbt_args = [],
        facts = False,
        facts_mode = "fast",
        forbid_effects = [],
        allow_effects = {},
        max_code_bytes = {},
        max_ir_after = {},
        visibility = None):
    """Macro: emit .malm -> .zig, expose as zig_library, and attach Z3 + Quint tests.

    A module whose ns form requires another imports it by relative path. List the
    required module in zig_deps and map it to that path in zig_import_names, as
    Zig rejects one file in two modules.

    expect_manifest names the module's recorded proofs (malm verify --manifest-out).
    Without it every function must be proved.
    """
    if expect_manifest and not verify:
        fail(expect_manifest + " records proofs of " + name + ", which is not verified")
    e_deps = emit_deps if emit_deps != None else deps
    v_deps = verify_deps if verify_deps != None else deps
    emit_name = name + "_zig"
    malm_emit(
        name = emit_name,
        src = src,
        out_name = out_name,
        deps = e_deps,
        include_dirs = include_dirs,
        rt = rt,
        proved_elide = proved_elide,
        visibility = visibility,
    )
    all_zig_deps = list(zig_deps)
    if rt and rt_dep and rt_dep not in all_zig_deps:
        all_zig_deps.append(rt_dep)
    zig_library(
        name = name,
        import_name = import_name or name,
        main = ":" + emit_name,
        deps = all_zig_deps,
        import_names = zig_import_names,
        visibility = visibility,
    )
    if verify:
        malm_verify_test(
            name = name + "_verify_test",
            src = src,
            deps = v_deps,
            include_dirs = include_dirs,
            expect_manifest = expect_manifest,
            extra_args = verify_args,
            tags = ["malm", "z3"],
        )
    if quint:
        malm_quint_test(
            name = name + "_quint_test",
            src = src,
            deps = v_deps,
            include_dirs = include_dirs,
            tags = ["malm", "quint", "z3"],
        )
    if pbt:
        malm_pbt_test(
            name = name + "_pbt_test",
            src = src,
            deps = v_deps,
            include_dirs = include_dirs,
            extra_args = pbt_args,
            tags = ["malm", "pbt"],
        )
    want_facts = facts or bool(forbid_effects) or bool(max_code_bytes) or bool(max_ir_after)
    if want_facts:
        facts_name = name + "_facts"
        malm_facts(
            name = facts_name,
            src = src,
            deps = e_deps,
            include_dirs = include_dirs,
            mode = facts_mode,
            visibility = visibility,
        )
        if forbid_effects or max_code_bytes or max_ir_after:
            malm_effect_test(
                name = name + "_facts_test",
                facts = ":" + facts_name,
                forbid_effects = forbid_effects,
                allow_effects = allow_effects,
                max_code_bytes = max_code_bytes,
                max_ir_after = max_ir_after,
                tags = ["malm", "facts"],
            )
