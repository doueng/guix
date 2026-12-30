# Bombadil on kaj + segel

Terminal-mode [Bombadil](https://github.com/antithesishq/bombadil) stateful property harness (`kaj-tty.bb` + `kaj-tty.ts`) driving an isolated headless `segel` (`SEGEL_FRAME_AUDIT=1`), `kaj server`, `skal`, and `varv inbox` (`tern`). Refuses to start unless all runtime/data/socket paths live in its scratch directory.

## Run

```sh
snabb desktop/build/kaj/bombadil/run.bb                       # 180 s, random seed
KAJ_BIN=bazel-bin/projects/kaj/kaj SEGEL_BIN=bazel-bin/projects/segel/segel_soft \
  snabb desktop/build/kaj/bombadil/run.bb --time 300 --seed 7
snabb desktop/build/kaj/bombadil/run.bb --reproduce TRACE --seed N
snabb desktop/build/kaj/bombadil/run.bb --shrink TRACE --seed N
```

Env overrides: `KAJ_BIN`, `SEGEL_BIN`, `TERN_BIN` (`--keep` preserves the scratch dir). Reach properties have a 120 s window, so keep `--time >= 120`.

## Properties (`kaj-tty.ts`)

- **Safety:** `kaj`/`segel` stay alive and tab counts agree; `FrameAudit` reports zero `tab-leak`, `reversal`, `ui-desync`, `mismatch-frames`, and `blank-pane`; bracketed paste (`?2004`) is atomic; tiny touchpad scroll increments do not jump lines; `kaj` reload and `segel` restart preserve panes/shells/PTYs; panes keep echoing within 8 s (`panesShowOutput`); Tern pair focus, drag-select clipboard, and long `kaj ctl hints` URLs/thread IDs stay intact.
- **Reach:** exercises `>=3` tabs, Tab-N→Tab-1 spring jump, bracketed paste, fractional scroll, `varv inbox`, `kaj` reload, `segel` restart, Tern pair focus/nav, drag-select, and hints.
