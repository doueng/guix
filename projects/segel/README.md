# segel

Single-process tiling Wayland compositor in Zig 0.17 with embedded `snabb` Clojure scripting and Z3-verified Malm cores (`specs/malm/`), built for Apple M1 (`aarch64-linux` / Asahi Guix).

![Three terminals tiled by segel](docs/segel.webp)

- **Clojure data layouts & live IPC:** Workspaces are EDN trees; `~/.config/segel/init.clj` reloads on save (`docs/init.example.clj`), and `segel ctl '(mapv :title (segel.main/windows))'` evaluates against the live compositor.
- **Zero-allocation frame loop:** Zig renders frames and handles Wayland/DRM; Clojure runs on events on the same thread (no locks).
- **Live upgrades:** `segel reload [DIR]` swaps Clojure live; `segel restart` execs a new binary in the same session (`docs/upgrade.html`).

## Build & run

```sh
bazel build //projects/segel:segel        # or: guix build -f guix.scm
segel                                     # TTY session
segel --headless [--cmd CMD]              # off-screen for scripts/tests
segel ctl FORM | reload [DIR] | restart | --build-info
```

Standalone Zig builds need `deps/{snabb,virke,malm}`, SQLite, and Mesa (`EGL`, `GLESv2`, `gbm`).

## Test

```sh
bazel test --config=fast //projects/segel/...                          # unit, Malm, Quint, GLSL, Clojure
bazel test --config=verify --test_tag_filters=e2e //projects/segel/... # 23 E2E gates + hw/restart tests
zig build bench                                                        # microbenchmarks (bench/main.zig)
```

Docs: `docs/index.html` (https://doueng.github.io/segel/), `docs/testing.html`. License: MIT ([LICENSE](LICENSE)).
