# Wayland and segel

## Sub-features
- Wayland/SGTG v2 window attach, relayout/redraw (`kaj ctl redraw`), and `phone.frame PANE_ID` delta export.
- Automatic reconnect and tab reconciliation over `$SEGEL_SOCKET` after `segel` restarts.

## How to get to it (user POV)
- `Alt+Space w r` triggers redraw/relayout; `segel restart` reconnects existing `kaj` windows transparently.

## Driving it with kaj ctl
Run against a nested headless `segel` (`desktop/lib/nested_segel.clj` or `test-display`) — never the live compositor:
```bash
KAJ_SOCKET="$RT/kaj/kaj.sock" kaj ctl wait 5000 wayland 1
KAJ_SOCKET="$RT/kaj/kaj.sock" kaj ctl redraw
KAJ_SOCKET="$RT/kaj/kaj.sock" kaj ctl phone.frame "$P"
```
Automated suite: `bazel test //projects/kaj:segel_e2e_suite_test`.

## Gotchas
- Tab reconciliation over `$SEGEL_SOCKET` only runs when `wayland_state` is live (`wayland 1`).
- Headless `kaj` without Wayland still serves `kaj ctl` and `phone.frame`, but cannot verify Wayland surface damage or pixel output.
