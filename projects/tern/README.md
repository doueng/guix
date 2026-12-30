# Tern

Modal terminal text editor in Zig 0.17 (`aarch64-linux`) with embedded `snabb` Clojure scripting, Malm/Z3-verified `fold_core`/`motion_kernel`, and Doom-style leader keys.

- **Keys:** `SPC SPC` find file · `SPC /` project search · `SPC ,` switch buffer · `SPC g g` `jj` status · `SPC e` editable file tree · `s` jump · `SPC h k` describe key.
- **Config:** `~/.config/tern/init.clj` reloads on save (`docs/init.example.clj`).
- **Session resume:** Emits signed OSC 7577 records (`tern --resume FILE`) for `kaj`; `:q` clears (`src/clj/tern/resume.clj`).

## Build & test

```sh
bazel build //projects/tern:tern                 # or: guix build -f guix.scm
bazel test --config=fast //projects/tern/...     # unit, Malm, Clojure tests
bazel test //projects/tern:tern_e2e_suite_test   # E2E suite
bazel test //projects/tern:tern_perf_test        # timing/memory budgets (quiet machine)
```

Standalone Zig builds need `deps/{snabb,virke,malm}` and Zig 0.17 (`projects/snabb/zig.scm`), then `zig build -p build --release`.

Docs: `docs/index.html` (https://doueng.github.io/tern/). License: MIT ([LICENSE](LICENSE)).
