# Workspaces and tiling

## Sub-features
- EDN layout trees, `switch-workspace!`, `move-window-to-workspace!`, `focus-dir!`, `move-dir!`, `toggle-float!`.
- Window rules (`set-rule!`), stash/unstash (`stashed`, `unstash!`), and dropdown overlays (`set-dropdown!`, `toggle-dropdown!`, `release-dropdown!`).

## How to get to it (user POV)
- `Super+<N>` switches workspaces, directional chords move focus/windows, dropdown hotkey toggles scratchpad/popup windows.

## Driving it with nested_segel
Start a nested headless `segel` via `desktop/lib/nested_segel.clj` and query `(segel.main/windows)`, `(segel.main/active-workspace)`, `(segel.main/focused)`, and `(segel.main/dropdown)` via `nested-segel/ctl`. Automated tests: `projects/segel/test/headless_e2e.clj`, `projects/segel/test/dropdown_e2e.clj`, `projects/segel/test/dropdown_props.clj`.

## Gotchas
- Always check both logical WM state (`(segel.main/windows)`) and rendered `frame-state` — a stale `sync-scene!` leaves geometry out of date while WM state looks right.
- Pass `SEGEL_SOCKET` explicitly; never let `segel ctl` fall back to the host session socket.
