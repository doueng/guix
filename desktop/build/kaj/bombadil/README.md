# Bombadil on kaj + segel

Terminal-mode [Bombadil](https://github.com/antithesishq/bombadil) stateful property harness driving a headless `segel` (`SEGEL_FRAME_AUDIT=1`, glass + 200 ms tab spring) with a real `kaj server`, `skal` shells, and two-panel `varv inbox` (`tern`), isolated in a throwaway temp directory (never touches your live `segel` or `kaj` sockets).

## Run

```sh
snabb desktop/build/kaj/bombadil/run.bb --time 90
KAJ_BIN=~/projects/kaj/zig-out/bin/kaj SEGEL_BIN=~/projects/segel/build/segel \
  snabb desktop/build/kaj/bombadil/run.bb --time 60 --seed 7
snabb desktop/build/kaj/bombadil/run.bb --reproduce TRACE --seed N
snabb desktop/build/kaj/bombadil/run.bb --shrink TRACE --seed N
```

## Properties Checked

- **Safety (`always`):** `kaj`/`segel` stay alive and responsive; `FrameAudit` reports `tab-leak=0` (blue tab indicator never leaks outside Tab 1 or last tab during spring), `reversal=0` (no tab-switch reconcile storm/snap-back), `ui-desync=0`, `mismatch-frames=0`, `blank-pane=0`; `kaj ctl paste` into `skal` uses atomic DEC `?2004` bracketed paste without corruption; 4 tiny `-3 px` touchpad scroll events never jump lines; `varv inbox` renders Tern's two-panel Inbox without stalling; tab count agrees between `kaj` and `segel`.
- **Reach (`eventually`):** reaches `>=3` tabs, Tab-N → Tab-1 spring jump, atomic bracketed paste, fractional touchpad scroll, and `varv inbox` launch.
