"""Repository rule binding immutable /gnu/store tools from guix-tools.lock.json."""

def _guix_tools_repo_impl(rctx):
    lock_path = rctx.path(rctx.attr.lock)
    data = json.decode(rctx.read(lock_path))

    # Symlink individual binaries
    bins = [
        ("snabb", "bin/snabb"),
        ("quint", "bin/quint"),
        ("apalache", "bin/apalache"),
        ("z3", "bin/z3"),
        ("babashka", "bin/bb"),
        ("glslang", "bin/glslangValidator"),
        ("wayland_scanner", "bin/wayland-scanner"),
        ("zig", "bin/zig"),
    ]
    for key, dst in bins:
        path = data.get(key)
        if path:
            rctx.symlink(path, dst)

    # Symlink directories (protocol XML trees, native library prefixes, sqlite amalgamation)
    dirs = [
        ("wayland_protocols", "wayland-protocols"),
        ("wlr_protocols", "wlr-protocols"),
        ("wayland_prefix", "wayland"),
        ("mesa_prefix", "mesa"),
        ("sqlite_src", "sqlite_src"),
    ]
    for key, dst in dirs:
        path = data.get(key)
        if path:
            rctx.symlink(path, dst)

    # Provide a clean bin dir containing snabb + bb -> snabb (matching Guix Home where bb is snabb).
    if data.get("snabb"):
        rctx.symlink(data["snabb"], "snabb_bin/snabb")
        rctx.symlink(data["snabb"], "snabb_bin/bb")

    # Export exact store paths as Starlark constants for rules that need -rpath / include paths
    data_with_helpers = dict(data)
    data_with_helpers["snabb_bin_dir"] = str(rctx.path("snabb_bin"))
    paths_bzl = "GUIX_PATHS = " + json.encode(data_with_helpers) + "\n"
    rctx.file("paths.bzl", paths_bzl)

    rctx.file(
        "BUILD.bazel",
        """load("@rules_shell//shell:sh_binary.bzl", "sh_binary")

package(default_visibility = ["//visibility:public"])

exports_files([
    "bin/snabb",
    "bin/quint",
    "bin/apalache",
    "bin/z3",
    "bin/bb",
    "bin/glslangValidator",
    "bin/wayland-scanner",
    "bin/zig",
    "sqlite_src/sqlite3.c",
    "sqlite_src/sqlite3.h",
])

filegroup(
    name = "wayland_protocols",
    srcs = glob(["wayland-protocols/**/*.xml"]),
)

filegroup(
    name = "wlr_protocols",
    srcs = glob(["wlr-protocols/**/*.xml"]),
)

filegroup(
    name = "sqlite_src_files",
    srcs = [
        "sqlite_src/sqlite3.c",
        "sqlite_src/sqlite3.h",
    ],
)

filegroup(
    name = "wayland_headers",
    srcs = glob(["wayland/include/**/*.h"]),
)

filegroup(
    name = "mesa_headers",
    srcs = glob(["mesa/include/**/*.h"]),
)

filegroup(
    name = "mesa_libs",
    srcs = glob(["mesa/lib/libEGL*", "mesa/lib/libGLESv2*", "mesa/lib/libgbm*"]),
)
""",
    )

guix_tools_repo = repository_rule(
    implementation = _guix_tools_repo_impl,
    attrs = {
        "lock": attr.label(mandatory = True, allow_single_file = True),
    },
    local = True,
)
