def _guix_tools_repo_impl(rctx):
    lock_path = rctx.path(rctx.attr.lock)
    data = json.decode(rctx.read(lock_path))

    bins = [
        ("snabb", "bin/snabb"),
        ("quint", "bin/quint"),
        ("z3", "bin/z3"),
        ("glslang", "bin/glslangValidator"),
        ("wayland_scanner", "bin/wayland-scanner"),
        ("zig", "bin/zig"),
    ]
    for key, dst in bins:
        path = data.get(key)
        if path:
            rctx.symlink(path, dst)

    dirs = [
        ("wayland_protocols", "wayland-protocols"),
        ("wlr_protocols", "wlr-protocols"),
        ("wayland_prefix", "wayland"),
        ("xkbcommon_prefix", "xkbcommon"),
    ]
    for key, dst in dirs:
        path = data.get(key)
        if path:
            rctx.symlink(path, dst)

    paths_bzl = "GUIX_PATHS = " + json.encode(data) + "\n"
    rctx.file("paths.bzl", paths_bzl)

    rctx.file(
        "BUILD.bazel",
        """load("@rules_shell//shell:sh_binary.bzl", "sh_binary")

package(default_visibility = ["//visibility:public"])

exports_files([
    "bin/snabb",
    "bin/quint",
    "bin/z3",
    "bin/glslangValidator",
    "bin/wayland-scanner",
    "bin/zig",
])

exports_files(glob(["wayland-protocols/**/*.xml", "wlr-protocols/**/*.xml"]))

filegroup(
    name = "wayland_protocols",
    srcs = glob(["wayland-protocols/**/*.xml"]),
)

filegroup(
    name = "wlr_protocols",
    srcs = glob(["wlr-protocols/**/*.xml"]),
)

filegroup(
    name = "wayland_headers",
    srcs = glob(["wayland/include/**/*.h"]),
)

filegroup(
    name = "wayland_client",
    srcs = glob(["wayland/include/**/*.h", "wayland/lib/libwayland-client.so*"]),
)

filegroup(
    name = "xkbcommon",
    srcs = glob(["xkbcommon/include/**/*.h", "xkbcommon/lib/libxkbcommon.so*"]),
)
""",
    )

guix_tools_repo = repository_rule(
    implementation = _guix_tools_repo_impl,
    attrs = {
        "lock": attr.label(mandatory = True, allow_single_file = True),
    },
)
