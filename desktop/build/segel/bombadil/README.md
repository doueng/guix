# Bombadil on segel

Terminal-mode [Bombadil](https://github.com/antithesishq/bombadil) property harness driving a headless `segel` (`segel-tty.bb` + `segel-tty.ts`), isolated in a scratch dir with stubbed system commands and private D-Bus/Chrome profiles.

## Run

    snabb desktop/build/segel/bombadil/run.bb                    # 120 s, random seed
    snabb desktop/build/segel/bombadil/run.bb --time 900 --seed 7
    snabb desktop/build/segel/bombadil/run.bb --real ghostty,chrome
    snabb desktop/build/segel/bombadil/run.bb --strict
    snabb desktop/build/segel/bombadil/run.bb --reproduce TRACE --seed N
    snabb desktop/build/segel/bombadil/run.bb --shrink TRACE --seed N --time 900

`SEGEL_BIN` overrides the Guix-built `segel`. Failing runs keep `/tmp/.../{tty.log,segel.err}`.

## Parts

- `segel-tty.bb` — action harness and state-screen renderer
- `segel-tty.ts` — Bombadil temporal properties and action weights
- `probe.c` — Wayland SHM client reporting configures, input, popups
- `vkbd.c` — virtual keyboard sending evdev codes under a US keymap
- `build.bb` — builds `probe` and `vkbd` into `~/.cache/segel-bombadil/<hash>`
