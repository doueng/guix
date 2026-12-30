# skal

Interactive Clojure-data shell compiled as a static Zig 0.17 binary with embedded `snabb` and Malm/Z3-verified `width_core` and `frecency_core` (`specs/malm/`).

```sh
ls | where :size gt 10kb | sort-desc :size | select :name :size
ps | top 5 :mem
(->> (ps) (map :name) frequencies (sort-by val >) (take 3))
ls | :name :size
```

Lines starting with `(` evaluate as Clojure; `(form)` stages receive pipeline data as their last argument; bare keywords select columns. Config lives in `~/.config/skal/init.clj` (template: `config/init.clj`; `set-prompt-symbol!`, `set-prompt!`). Type `help` at the prompt.

## Build & test

```sh
bazel build //projects/skal:skal                 # or: guix build -f guix.scm
bin/skal                                         # runs build/skal if present, else snabb
bazel test --config=fast //projects/skal/...     # or: snabb test
bazel test //projects/skal:skal_pty_e2e_test     # PTY E2E suite
bazel test //projects/skal:skal_perf_test        # timing/budget gates (or: snabb bench)
snabb test:mbt                                   # model-based tests
```

Docs: `docs/index.html` (https://doueng.github.io/skal/). License: MIT ([LICENSE](LICENSE)).
