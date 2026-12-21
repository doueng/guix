# Bombadil on segel

Terminal-mode [Bombadil](https://github.com/antithesishq/bombadil) property harness driving a headless `segel` (`segel-tty.bb` + `segel-tty.ts`), isolated in a scratch dir with stubbed system commands and private D-Bus/Chrome profiles.

## Run

    snabb desktop/build/segel/bombadil/run.bb                    # 120 s, random seed
    snabb desktop/build/segel/bombadil/run.bb --time 900 --seed 7
    snabb desktop/build/segel/bombadil/run.bb --real ghostty,chrome
    snabb desktop/build/segel/bombadil/run.bb --strict
    snabb desktop/build/segel/bombadil/run.bb --reproduce TRACE --seed N
    snabb desktop/build/segel/bombadil/run.bb --shrink TRACE --seed N --time 900
    snabb desktop/build/segel/bombadil/run.bb --suite pointer --time 300   # mouse/touchpad with real Chrome

`SEGEL_BIN` overrides the Guix-built `segel`. Failing runs keep `/tmp/.../{tty.log,segel.err}`.

## Parts

- `segel-tty.bb` — action harness and state-screen renderer
- `segel-tty.ts` — Bombadil temporal properties and action weights
- `probe.c` — Wayland SHM client reporting configures, input, popups
- `vkbd.c` — virtual keyboard sending evdev codes under a US keymap
- key `i` replays a real touchpad log (ChromiumOS touchpad-tests on the M1 pad) through `segel.core/replay-input-trace!`; `run.bb` builds them with segel's `test/touch_corpus.bb` from `SEGEL_SRC` (default `~/projects/segel`), and `buttonsComeUp` checks that no probe is left with a button down
- layer-shell clients: `probe` takes a `layer:<layer>:<zone>:<kbd>:<all|top>` spec (slurp's picker, HUDs); keys `v`/`V` open and close one, `Z` runs slurp back to back in a reused slot, `O` types and clicks under a keyboard-grabbing layer, `I` idles and counts full repaints. Properties: no client dies of a signal nobody sent, pointer enter precedes motion, nothing leaks past the overlay, tiles avoid exclusive zones, idle causes no full-screen repaint; a `REACH` line proves each action was judged. `SEGEL_TTY_MUTANT=segv|noenter|nokbd|idle|zone` plants a fault to show the property fails
- isolation: `assert-isolated!` refuses to start unless runtime, data (varv's controller), SAO (`SEGEL_SAO_SOCKET`) and socket paths sit in the scratch dir; facts are off (`VIRKE_FACTS_DISABLE`). `--real` deliberately hands Flatpak apps the session runtime dir
- `build.bb` — builds `probe` and `vkbd` into `~/.cache/segel-bombadil/<hash>`
- `pointer-tty.bb` + `pointer-tty.ts` (`--suite pointer`, T615) — real Chrome (Flatpak, throwaway profile) under headless segel-native, driven by raw Apple-touchpad evdev frames over `segel ctl` (`segel.core/inject-evdev!`). Properties: a click lands on the target segel drew (windowed and fullscreen, within 1.5 px), natural scroll follows the fingers, two-finger tap and two-finger click are secondary clicks, pinch zooms both ways, a fast glide travels farther than a slow one (acceleration). The page tints its target by generation, so a click is only aimed at a frame Chrome has redrawn and only judged against the target it hit; a `REACH` line counts judged clicks per mode, scrolls per direction, taps, clicks, pinches and glide pairs, and `eventually` claims require each. `PTR_MUTANT=natural|tapmap` plants a touchpad bug (natural scroll off, two-finger tap as middle click) to show its property fails. Needs `SEGEL_BIN` or the Guix `segel` (segel-native).
