# Scrollback and hints

## Sub-features
- 4096-row scrollback ring (`src/scrollback.zig`) readable via `kaj ctl read PANE_ID LINES`.
- Open scrollback + visible screen in `$VISUAL`/`$EDITOR` in a sibling tab (`pane.edit_scrollback`).
- Visible URL/path/token hint extraction (`kaj ctl hints PANE_ID`) with row/col/pixel coords.
- OSC 52 clipboard write (up to 1 MiB); queries never answered.

## How to get to it (user POV)
- `Alt+Space e` opens scrollback in editor; hint overlay picks visible paths/URLs.

## Driving it with kaj ctl
```bash
KAJ_SOCKET="$RT/kaj/kaj.sock" kaj ctl read "$P" 200
KAJ_SOCKET="$RT/kaj/kaj.sock" kaj ctl hints "$P"
KAJ_SOCKET="$RT/kaj/kaj.sock" kaj ctl pane.edit_scrollback "$P"
```

## Gotchas
- Verify OSC 52 *queries* (`\e]52;c;?\a`) emit no clipboard leak back to the PTY.
- In alt-screen mode, `hints` inspects only the active viewport; scrollback rows are unavailable.
