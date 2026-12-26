"""Shared Bazel lint rules for monorepo projects (snabb-only, virke-guard, zig fmt, pattern checks, parinfer)."""

load("@bazel_skylib//rules:write_file.bzl", "write_file")
load("@guix_tools//:paths.bzl", "GUIX_PATHS")
load("@rules_shell//shell:sh_test.bzl", "sh_test")
load("//tools/snabb:defs.bzl", "snabb_test")

def snabb_only_test(name = "snabb_only_test", srcs = None, tags = None, size = "medium"):
    """Verify project files do not shell out to raw `bb` or unallowed Python (replaces check.sh snabb-only)."""
    pkg = native.package_name()
    if srcs == None:
        srcs = native.glob(
            ["**"],
            exclude = [
                "BUILD.bazel",
                "bazel-*/**",
                "build/**",
                "rel/**",
                "zig-out/**",
                ".zig-cache/**",
                "node_modules/**",
                "deps/**",
                "*.png",
                "*.jpg",
                "*.svg",
                "*.woff2",
                "*.ttf",
                "*.otf",
                "*.pdf",
                "*.html",
                "*.wav",
                "*.gguf",
                "*.onnx",
                "*.bin",
                "*.so",
                "*.a",
                "*.o",
            ],
            allow_empty = True,
        )
    snabb_test(
        name = name,
        chdir = pkg,
        deps = ["//desktop/lib:snabb_only"],
        data = srcs,
        expr = """(require '[babashka.fs :as fs] '[clojure.string :as str] '[snabb-only :as so])
(let [files (->> (file-seq (fs/file "."))
                 (filter fs/regular-file?)
                 (map #(str (fs/relativize "." %)))
                 (remove #(or (str/starts-with? % ".") (str/includes? % "/.")))
                 sort vec)
      files (if (fs/regular-file? ".snabb-only") (conj files ".snabb-only") files)
      fs (so/findings-for-files "." files)]
  (when (seq fs)
    (run! println (so/render fs))
    (binding [*out* *err*]
      (println (str "snabb-only: " (count fs) " finding(s); port to snabb or allow in .snabb-only")))
    (System/exit 1)))""",
        size = size,
        tags = tags if tags != None else ["lint"],
    )

def virke_guard_test(name = "virke_guard_test", srcs = None, allow_paths = None, allow_live = None, tags = None, size = "small"):
    """Run virke-guard over a Zig project root (replaces build.zig virke.guard step)."""
    pkg = native.package_name() or "."
    script_name = name + "_sh"
    write_file(
        name = script_name,
        out = name + ".sh",
        content = [
            "#!/bin/sh",
            "set -eu",
            'guard="$1"',
            "shift",
            'exec "$guard" "$@"',
        ],
        is_executable = True,
    )
    args = [
        "$(location //projects/virke:virke_guard)",
        pkg,
        "projects/virke/src",
    ]
    for p in (allow_paths or []):
        args.extend(["--allow-path", p])
    for f in (allow_live or []):
        args.extend(["--allow-live", f])
    sh_test(
        name = name,
        srcs = [":" + script_name],
        args = args,
        data = [
            "//projects/virke:virke_guard",
            "//projects/virke:src_files",
        ] + (srcs if srcs != None else []),
        size = size,
        tags = tags if tags != None else ["lint"],
    )

def zig_fmt_test(name = "zig_fmt_test", srcs = None, paths = None, tags = None, size = "small"):
    """Run `zig fmt --check` over project Zig sources."""
    pkg = native.package_name()
    target_paths = paths if paths != None else ["src", "test"]
    path_args = " ".join(['"{}/{}"'.format(pkg, p) if pkg else '"{}"'.format(p) for p in target_paths])
    script_name = name + "_sh"
    write_file(
        name = script_name,
        out = name + ".sh",
        content = [
            "#!/bin/sh",
            "set -eu",
            'exec "{zig}" fmt --check {paths}'.format(zig = GUIX_PATHS["zig"], paths = path_args),
        ],
        is_executable = True,
    )
    sh_test(
        name = name,
        srcs = [":" + script_name],
        data = srcs if srcs != None else [],
        size = size,
        tags = tags if tags != None else ["lint"],
    )

def zig_build_script_test(name = "zig_build_script_test", srcs = None, tags = None, size = "small"):
    """Type-check build.zig against Zig's own build runner, without running it.

    The Guix packages run `zig build`, but Bazel compiles the sources with rules_zig,
    so nothing else here reads build.zig before it lands.
    """
    pkg = native.package_name()
    script_name = name + "_sh"
    write_file(
        name = script_name,
        out = name + ".sh",
        content = [
            "#!/bin/sh",
            "set -eu",
            'export ZIG_GLOBAL_CACHE_DIR="$TEST_TMPDIR/zig" ZIG_LOCAL_CACHE_DIR="$TEST_TMPDIR/zig-local"',
            'lib=$("{zig}" env | sed -n \'s/^ *\\.lib_dir = "\\(.*\\)",$/\\1/p\')'.format(zig = GUIX_PATHS["zig"]),
            'printf "pub const packages = struct {};\\npub const root_deps: []const struct { []const u8, []const u8 } = &.{};\\n" >"$TEST_TMPDIR/dependencies.zig"',
            'exec "{zig}" build-exe -fno-emit-bin --dep @build --dep @dependencies "-Mroot=$lib/compiler/configurer.zig" --dep virke "-M@build={pkg}/build.zig" -Mvirke=projects/virke/build.zig "-M@dependencies=$TEST_TMPDIR/dependencies.zig"'.format(zig = GUIX_PATHS["zig"], pkg = pkg),
        ],
        is_executable = True,
    )
    sh_test(
        name = name,
        srcs = [":" + script_name],
        data = depset(["//{}:build.zig".format(pkg), "//projects/virke:build.zig"] + (srcs or [])).to_list(),
        size = size,
        tags = tags if tags != None else ["lint"],
    )

def pattern_lint_test(name, srcs, script_lines, tags = None, size = "small"):
    """Run a small hermetic shell invariant check over project sources."""
    pkg = native.package_name()
    script_name = name + "_sh"
    write_file(
        name = script_name,
        out = name + ".sh",
        content = [
            "#!/bin/sh",
            "set -eu",
            'cd "{}"'.format(pkg) if pkg else ":",
        ] + list(script_lines),
        is_executable = True,
    )
    sh_test(
        name = name,
        srcs = [":" + script_name],
        data = srcs,
        size = size,
        tags = tags if tags != None else ["lint"],
    )
