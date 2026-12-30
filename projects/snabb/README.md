# snabb

Fast Babashka-compatible Clojure scripting runtime in Zig 0.17 (`aarch64-linux` only) with a mapped core image and embedded SQLite.

```sh
snabb -e '(+ 1 2)'
snabb -cp src -m my.ns      # flags: -e, -cp/--classpath, -m/--main, --config, --init, -f/--file, -D, -X
snabb tasks                 # bb.edn tasks (snabb run TASK)
```

## Build

```sh
bazel build //projects/snabb:snabb     # or: guix build -f guix.scm
```

Standalone Zig builds need Zig 0.17 (`zig.scm`), `deps/virke`, and SQLite (`./deps.sh`), then `zig build -p build --release`.

## Test & develop

```sh
bazel test --config=fast //projects/snabb/...      # unit, differential, Quint, memory caps
bazel test //projects/snabb:runtimes_e2e_test      # hermetic runtime tests (test/hermetic/run.sh)
bazel test //projects/snabb:snabb_perf_test        # bench/budgets.edn + zig build perf (quiet machine)
snabb pbt | verify | soak [N] | diff               # bb.edn dev tasks
```

Machine-local corpus additions live outside the repo; see `src/snabb/local.clj`. Docs: `docs/index.html` (https://doueng.github.io/snabb/), `docs/style.md`. License: MIT ([LICENSE](LICENSE)).
