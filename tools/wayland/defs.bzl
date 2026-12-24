"""Bazel rules for Wayland protocol C headers and sources, and for C clients built on them."""

load("@guix_tools//:paths.bzl", "GUIX_PATHS")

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

def wayland_client_binary(name, srcs, protocols = [], xkbcommon = False, linkopts = [], **kwargs):
    """A C program on Guix's libwayland-client, linked against the locked glibc and run from the store.

    Args:
      name: The binary.
      srcs: Its C sources.
      protocols: wayland_protocol targets it includes and links.
      xkbcommon: Whether it uses libxkbcommon too.
      linkopts: More linker flags.
      **kwargs: Passed to genrule.
    """
    glibc_lib = GUIX_PATHS["getent"].removesuffix("/bin/getent") + "/lib"
    libs = [(GUIX_PATHS["wayland_prefix"], "wayland-client")]
    if xkbcommon:
        libs.append((GUIX_PATHS["xkbcommon_prefix"], "xkbcommon"))
    flags = ["-Wl,--dynamic-linker=" + glibc_lib + "/ld-linux-aarch64.so.1"]
    for (prefix, lib) in libs:
        flags += ["-I%s/include" % prefix, "-L%s/lib" % prefix, "-Wl,-rpath,%s/lib" % prefix, "-l" + lib]
    native.genrule(
        name = name,
        srcs = srcs + protocols + ["@guix_tools//:wayland_client"] + (["@guix_tools//:xkbcommon"] if xkbcommon else []),
        outs = [name + ".bin/" + name],
        # A protocol target is a header and a source.
        cmd = " ".join(
            ["for f in"] + ["$(locations %s)" % s for s in srcs + protocols] +
            ["; do case $$f in *.c) c=\"$${c:-} $$f\" ;; esac; done;"] +
            ["HOME=$$(mktemp -d)", GUIX_PATHS["zig"], "cc -target aarch64-linux-gnu.2.38 -O2 -I$(RULEDIR) $$c"] +
            flags + linkopts + ["-o $@"],
        ),
        executable = True,
        message = "Building Wayland client",
        **kwargs
    )
