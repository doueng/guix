# Bombadil on kaj + segel

Terminal-mode [Bombadil](https://github.com/antithesishq/bombadil) stateful property harness driving a headless `segel` (`SEGEL_FRAME_AUDIT=1`, glass + 200 ms tab spring) with a real `kaj server`, `skal` shells, and two-panel `varv inbox` (`tern`), isolated in a throwaway temp directory (never touches your live `segel` or `kaj` sockets).

## Run

```sh
snabb desktop/build/kaj/bombadil/run.bb              # 180 s, random seed
KAJ_BIN=~/projects/kaj/zig-out/bin/kaj SEGEL_BIN=~/projects/segel/build/segel \
  snabb desktop/build/kaj/bombadil/run.bb --time 300 --seed 7
snabb desktop/build/kaj/bombadil/run.bb --reproduce TRACE --seed N
snabb desktop/build/kaj/bombadil/run.bb --shrink TRACE --seed N
```

Reach properties must fire within 120 s, so a run shorter than that cannot fail them; keep `--time` at 120 or more.

## Properties Checked

- **Safety (`always`):** `kaj`/`segel` stay alive and responsive; `FrameAudit` reports `tab-leak=0` (blue tab indicator never leaks outside Tab 1 or last tab during spring), `reversal=0` (no tab-switch reconcile storm/snap-back), `ui-desync=0`, `mismatch-frames=0`, `blank-pane=0`; `kaj ctl paste` into `skal` uses atomic DEC `?2004` bracketed paste without corruption; 4 tiny `-3 px` touchpad scroll events never jump lines; `varv inbox` renders Tern's two-panel Inbox without stalling; tab count agrees between `kaj` and `segel`.
- **Escaped classes:** `r` reloads kaj onto a copy of its build and `R` restarts segel; no pane, shell or PTY is lost and kaj reconnects on the same display. `f` opens a Tern pair, focuses the list, raises another tab and comes back: the list keeps focus and j/k typed through segel move in it. `m` drags across a row and reads the clipboard back with `wl-paste`. `y` checks `kaj ctl hints` keeps a >128-cell URL and a thread id whole. `KAJ_TTY_MUTANT=pty|focus|noreconnect|select|hints` plants a lost shell, a misplaced focus, a kaj stopped across segel's return, a dropped copy key or a URL broken at cell 128. A pane that keeps its shell but shows no echo within 8 s fails `panesShowOutput`. Runs refuse to start unless every runtime, data and socket path is in the scratch dir.
- **Reach (`eventually`):** reaches `>=3` tabs, Tab-N → Tab-1 spring jump, atomic bracketed paste, fractional touchpad scroll, `varv inbox` launch, kaj reload, segel restart, Tern pair focus and j/k nav, drag-select to clipboard, and long Cmd+Y hints.
