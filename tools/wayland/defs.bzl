"""Bazel rule for generating Wayland client/server protocol C headers and sources."""

def _wayland_protocol_impl(ctx):
    header = ctx.actions.declare_file(ctx.attr.out_prefix + ".h")
    source = ctx.actions.declare_file(ctx.attr.out_prefix + ".c")

    ctx.actions.run(
        executable = ctx.executable._scanner,
        arguments = [ctx.attr.header_kind, ctx.file.xml.path, header.path],
        inputs = [ctx.file.xml],
        outputs = [header],
        mnemonic = "WaylandScanHeader",
        progress_message = "Generating Wayland header %{output}",
    )

    ctx.actions.run(
        executable = ctx.executable._scanner,
        arguments = ["private-code", ctx.file.xml.path, source.path],
        inputs = [ctx.file.xml],
        outputs = [source],
        mnemonic = "WaylandScanCode",
        progress_message = "Generating Wayland code %{output}",
    )

    return [
        DefaultInfo(files = depset([header, source])),
        OutputGroupInfo(
            hdrs = depset([header]),
            srcs = depset([source]),
        ),
    ]

wayland_protocol = rule(
    implementation = _wayland_protocol_impl,
    attrs = {
        "xml": attr.label(allow_single_file = [".xml"], mandatory = True),
        "out_prefix": attr.string(mandatory = True),
        "header_kind": attr.string(default = "client-header", values = ["client-header", "server-header"]),
        "_scanner": attr.label(
            default = Label("//tools/toolchains:wayland_scanner"),
            executable = True,
            cfg = "exec",
        ),
    },
)
