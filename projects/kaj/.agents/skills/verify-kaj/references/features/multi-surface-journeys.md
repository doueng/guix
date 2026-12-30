# Multi-surface journeys

Journeys spanning multiple `kaj` features. Read the linked feature files first for driver setup.

## Live reload across active tabs with scrollback and OSC 7577
1. Open 2 tabs in an isolated `kaj` daemon (`tabs-and-panes.md`), emit >50 lines of scrollback in tab 1 and a marker in tab 2.
2. Run `kaj ctl checkpoint` and `kaj reload` (`reload-and-checkpoint.md`), wait for `reloads 1`.
3. Confirm both pane IDs survive, active tab index is preserved, scrollback in tab 1 is intact via `kaj ctl read`, and `checkpoint.edn` exists under `$RT/state/kaj/`.

## Segel restart + TUI redraw + phone frame
1. Start nested headless `segel` + isolated `kaj` (`wayland-and-segel.md`), launch an alt-screen TUI (`tern` or `varv inbox`).
2. Restart the nested `segel`, wait for `wayland 1`, run `kaj ctl redraw`, and fetch `kaj ctl phone.frame "$P"`.
3. Confirm the TUI remains responsive to `kaj ctl input` and `phone.frame` returns a non-empty base64 frame.
