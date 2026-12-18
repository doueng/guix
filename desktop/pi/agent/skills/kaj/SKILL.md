---
name: kaj
description: "Drive Kaj terminal multiplexer tabs/panes via `kaj ctl` (status, read, input, paste, hints, tab ops) or e2e-test TUIs/shells (Tern, varv inbox, skal) in an isolated throwaway Kaj daemon instead of wtype or sleeps."
---

# Kaj panes with `kaj ctl`

`kaj` is the pure-Zig/Malm SGTG v2 terminal multiplexer daemon (`$XDG_RUNTIME_DIR/kaj/kaj.sock`; override with `KAJ_SOCKET`). `kaj ctl <cmd>` talks over the Unix socket and prints JSON (except `read`, which prints plain UTF-8 text). Inside a pane, `$KAJ_PANE` holds your pane ID.

## Inspect & read
```bash
kaj ctl status                               # JSON: active tab index, wayland, tabs [{id, tag, title, cwd, cols, rows, mode, guard, status}]
kaj ctl read [PANE_ID] [SCROLLBACK_LINES]    # plain UTF-8 visible screen (+ optional scrollback lines)
kaj ctl hints [PANE_ID]                      # JSON: visible URLs/paths/tokens with row, col, pixel coords
kaj ctl phone.frame PANE_ID                  # binary delta frame (base64) for phone/remote sync
```
Full-screen alt-screen TUIs (`tern`, `varv inbox`, `jjui`) report visible rows only (`SCROLLBACK_LINES` ignored in alt screen).

## Control tabs & send input
```bash
kaj ctl tab.new                              # open new tab inheriting active pane cwd; returns pane_id
kaj ctl tab.rename NEW_TITLE                 # rename active tab
kaj ctl tab.select N                         # 1-based slot (1..8, 9 = last)
kaj ctl tab.next | tab.prev | tab.move_left | tab.move_right
kaj ctl tab.close PANE_ID [--force]          # close specific pane by ID (--force bypasses working/blocked guard)
kaj ctl input PANE_ID "$(printf 'cmd\r' | base64 -w0)"   # raw UTF-8 / VT bytes to pane PTY
kaj ctl paste PANE_ID "$(printf 'text' | base64 -w0)"    # atomic paste (wraps in DEC ?2004 bracketed paste when active)
kaj ctl checkpoint                           # flush ~/.local/state/kaj/checkpoint.edn
kaj ctl pane.edit_scrollback [PANE_ID]       # scrollback + screen in $VISUAL/$EDITOR in a tab beside it (Alt+Space e)
kaj ctl redraw                               # force-redraw and relayout every pane when the screen looks stale (Alt+Space w r)
```
Read the pane (`kaj ctl read PANE_ID`) before typing into an agent (`status: "blocked"` waits for user input).

## Safety & isolated testing
- Never touch the user's live `kaj` socket (`$XDG_RUNTIME_DIR/kaj/kaj.sock`) in tests, never send `input`/`paste` to your own `$KAJ_PANE` or a user pane unless asked, and never run `tab.close` without an explicit `PANE_ID` you created.
- Always run experiments/e2e tests against an isolated throwaway daemon with its own `XDG_RUNTIME_DIR` and `HOME` (plus headless `segel` when testing Wayland/SGTG v2 rendering):
  ```bash
  RT=$(mktemp -d)
  XDG_RUNTIME_DIR="$RT" HOME="$RT/home" WAYLAND_DISPLAY="" SGTG2_SOCKET="" SEGEL_SOCKET="" \
    kaj server &
  KAJ_PID=$!
  # drive via KAJ_SOCKET="$RT/kaj/kaj.sock" kaj ctl ...
  kill "$KAJ_PID" && wait "$KAJ_PID" 2>/dev/null; rm -rf "$RT"
  ```
- Poll `kaj ctl read PANE_ID` for expected output instead of fixed sleeps; kill only the `$KAJ_PID` you started (never `pkill kaj`).
