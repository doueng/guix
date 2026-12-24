"""Bazel rules for Quint formal specs (typecheck, quint test, quint run, ITF trace generation)."""

QuintInfo = provider(
    doc = "Transitive .qnt spec files.",
    fields = {
        "srcs": "depset of .qnt Files",
    },
)

def _quint_library_impl(ctx):
    return [
        DefaultInfo(files = depset(ctx.files.srcs)),
        QuintInfo(
            srcs = depset(ctx.files.srcs, transitive = [d[QuintInfo].srcs for d in ctx.attr.deps]),
        ),
    ]

quint_library = rule(
    implementation = _quint_library_impl,
    attrs = {
        "srcs": attr.label_list(allow_files = [".qnt"], mandatory = True),
        "deps": attr.label_list(providers = [QuintInfo]),
    },
)

def _quint_test_impl(ctx):
    runner = ctx.actions.declare_file(ctx.label.name + "_runner.sh")
    cmd = [ctx.executable._quint.short_path, ctx.attr.mode]
    if ctx.attr.main:
        cmd.append("--main=" + ctx.attr.main)
    if ctx.attr.mode == "run":
        cmd.append("--max-samples=" + str(ctx.attr.max_samples))
        cmd.append("--max-steps=" + str(ctx.attr.max_steps))
        if ctx.attr.invariant:
            cmd.append("--invariant=" + ctx.attr.invariant)
        if ctx.attr.seed:
            cmd.append("--seed=" + str(ctx.attr.seed))
    elif ctx.attr.mode == "test" and ctx.attr.max_samples:
        cmd.append("--max-samples=" + str(ctx.attr.max_samples))
    cmd.append(ctx.file.src.short_path)

    script = "#!/bin/sh\nset -eu\nexec " + " ".join(cmd) + "\n"
    ctx.actions.write(output = runner, content = script, is_executable = True)

    runfiles = ctx.runfiles(
        files = [ctx.file.src],
        transitive_files = depset(transitive = [d[QuintInfo].srcs for d in ctx.attr.deps]),
    ).merge(ctx.attr._quint[DefaultInfo].default_runfiles)
    return [DefaultInfo(executable = runner, runfiles = runfiles)]

quint_test = rule(
    implementation = _quint_test_impl,
    test = True,
    attrs = {
        "src": attr.label(allow_single_file = [".qnt"], mandatory = True),
        "deps": attr.label_list(providers = [QuintInfo]),
        "mode": attr.string(default = "test", values = ["typecheck", "test", "run"]),
        "main": attr.string(default = ""),
        "max_samples": attr.int(default = 500),
        "max_steps": attr.int(default = 40),
        "invariant": attr.string(default = ""),
        "seed": attr.string(default = ""),
        "_quint": attr.label(
            default = Label("//tools/toolchains:quint"),
            executable = True,
            cfg = "exec",
        ),
    },
)

def _quint_itf_traces_impl(ctx):
    out_dir = ctx.actions.declare_directory(ctx.label.name)
    args = ctx.actions.args()
    args.add("run")
    args.add("--mbt")
    if ctx.attr.main:
        args.add("--main=" + ctx.attr.main)
    args.add("--seed=" + str(ctx.attr.seed))
    args.add("--n-traces=" + str(ctx.attr.n_traces))
    args.add("--max-samples=" + str(ctx.attr.n_traces))
    args.add("--max-steps=" + str(ctx.attr.max_steps))
    if ctx.attr.invariant:
        args.add("--invariant=" + ctx.attr.invariant)
    args.add("--out-itf=" + out_dir.path + "/" + ctx.attr.prefix + "_{seq}.itf.json")
    args.add(ctx.file.src)

    inputs = depset([ctx.file.src], transitive = [d[QuintInfo].srcs for d in ctx.attr.deps])
    ctx.actions.run(
        executable = ctx.executable._quint,
        arguments = [args],
        inputs = inputs,
        outputs = [out_dir],
        mnemonic = "QuintITF",
        progress_message = "Generating Quint MBT traces for %{input}",
    )
    return [DefaultInfo(files = depset([out_dir]))]

quint_itf_traces = rule(
    implementation = _quint_itf_traces_impl,
    attrs = {
        "src": attr.label(allow_single_file = [".qnt"], mandatory = True),
        "deps": attr.label_list(providers = [QuintInfo]),
        "main": attr.string(default = ""),
        "seed": attr.int(default = 399),
        "n_traces": attr.int(default = 5),
        "max_steps": attr.int(default = 25),
        "invariant": attr.string(default = "allInvariants"),
        "prefix": attr.string(default = "trace"),
        "_quint": attr.label(
            default = Label("//tools/toolchains:quint"),
            executable = True,
            cfg = "exec",
        ),
    },
)
