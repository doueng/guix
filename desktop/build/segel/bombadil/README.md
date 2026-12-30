# Bombadil on segel

Terminal-mode [Bombadil](https://github.com/antithesishq/bombadil) property harness driving a headless `segel` in a scratch directory with stubbed system commands and private Chrome/D-Bus state.

## Run

    snabb desktop/build/segel/bombadil/run.bb                       # 120 s, random seed
    snabb desktop/build/segel/bombadil/run.bb --time 900 --seed 7
    snabb desktop/build/segel/bombadil/run.bb --real foot,chrome
    snabb desktop/build/segel/bombadil/run.bb --strict
    snabb desktop/build/segel/bombadil/run.bb --reproduce TRACE --seed N
    snabb desktop/build/segel/bombadil/run.bb --shrink TRACE --seed N --time 900
    snabb desktop/build/segel/bombadil/run.bb --suite pointer --time 300

Env overrides: `SEGEL_BIN` (overrides Guix `segel`), `SEGEL_SRC` (set to `~/guix/projects/segel` if not using `~/projects/segel`), `PTR_MUTANT=natural|tapmap` (fault injection for `--suite pointer`), `--keep`. Failing runs keep `/tmp/.../{tty.log,segel.err}`.

## Parts

- `segel-tty.{bb,ts}` — compositor action harness, state renderer, and temporal properties (window/workspace ops, layer-shell overlays/exclusive zones, touchpad trace replay via `segel.core/replay-input-trace!`, idle repaint checks, `REACH` accounting). Enforces full scratch-dir isolation (`VIRKE_FACTS_DISABLE`).
- `pointer-tty.{bb,ts}` (`--suite pointer`) — Flatpak Chrome (throwaway profile) under headless `segel` driven by raw Apple-touchpad evdev frames (`segel.core/inject-evdev!`), checking click accuracy, natural scroll, two-finger tap/click, pinch zoom, and pointer acceleration. Isolates `SEGEL_SOCKET`, `XDG_CONFIG_HOME`, `XDG_STATE_HOME`, and Chrome profile while keeping session `XDG_RUNTIME_DIR` for Flatpak portals.
- `build.bb` (`probe.c`, `vkbd.c`) — builds the SHM Wayland probe and virtual keyboard helper into `~/.cache/segel-bombadil/<hash>`.
