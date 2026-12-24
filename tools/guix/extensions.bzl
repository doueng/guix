"""Bzlmod module extension for @guix_tools."""

load("//tools/guix:repo.bzl", "guix_tools_repo")

_from_lock = tag_class(
    attrs = {
        "lock": attr.label(mandatory = True, allow_single_file = True),
    },
)

def _guix_tools_ext_impl(mctx):
    lock = None
    for mod in mctx.modules:
        for tag in mod.tags.from_lock:
            lock = tag.lock
    guix_tools_repo(
        name = "guix_tools",
        lock = lock,
    )

guix_tools = module_extension(
    implementation = _guix_tools_ext_impl,
    tag_classes = {"from_lock": _from_lock},
)
