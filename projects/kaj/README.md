# kaj

Zig + Malm SGTG v2 session multiplexer daemon retiring closed-source `rex`, `brygga` hub, and `brygga-panes`.

## Commands
- `kaj server` — runs the single-threaded multiplexer daemon (`$XDG_RUNTIME_DIR/kaj/kaj.sock`, `$XDG_RUNTIME_DIR/kaj/kaj.pid`)
- `kaj status` — prints JSON status of active tab strip and panes
- `kaj ctl <cmd>` — executes multiplexer commands (`tab.new`, `tab.close`, `tab.next`, `tab.prev`, `tab.select N`, `checkpoint`, `phone.frame <id>`, `pane.edit_scrollback [id]`, `redraw`)
- Alt+Space e (`mx.leader.e`, or `kaj ctl pane.edit_scrollback [id]`) opens the pane's scrollback and screen as plain text in `$VISUAL`/`$EDITOR` (nvim/vim read-only at the last line) in a tab beside it. The tab closes with the editor, the 0600 temp file under `$XDG_RUNTIME_DIR/kaj` is deleted, and focus returns to the pane
- `kaj ctl redraw` (aliases `pane.redraw`, `relayout`) forces a full redraw: every pane republishes its SGTG v2 slab with full damage, re-attaches it to segel and reasserts its window tag, then kaj reconciles its tab group. Replies `{"ok":true,"panes":N,"published":N,"reconciled":bool}`
- Restart restore: a program reports how to resume it with a signed OSC 7577 record (trusted: skal, tern, pi, jjui, varv, agy). kaj writes `~/.local/state/kaj/checkpoint.edn` as soon as a record changes (and on exit), so a crash or power loss still restores the tabs, and a restored pane keeps its record until its program reports a new one. Closing a tab does not checkpoint, so children dying at shutdown cannot drop tabs. jjui reports through the guix `jjui` launcher; agy through its PreInvocation hook (`agy --conversation <id>`)
- `kaj ctl pane.resize <id> <cols> <rows>` sets a pane's grid and PTY size, and `kaj ctl cursor [id]` answers the cursor's 0-based `row` and `col`, whether it is `visible`, `alt` screen, and the pane's `cols` and `rows`; `status` gives each tab's `pair_focus`, the pair pane's id when it had the keyboard last (`pair.focus`), else 0. Headless tests use them through `drive/kajdrive.clj`
- `drive/kajdrive.clj` runs a program in a pane of its own throwaway headless Kaj and drives it with steps that are data (keys, waits on the screen, the foreground process, a file, and goldens of the screen and cursor). skal's `test/kaj_session.clj` and Tern's `test/kaj_screen.clj` and `test/pair_e2e.clj` use it in place of Rex's rexdrive
- Tab reconciliation over `$SEGEL_SOCKET` only runs while kaj holds a live Wayland connection, and names only panes whose windows this daemon created, so a headless or test daemon (`WAYLAND_DISPLAY=`) cannot rearrange the live segel tabs

## Verification
- `./check.sh` — runs `zig build test` (Zig unit, Malm invariant, OSC 7577 MAC/allowlist, tiny-finger hints (URLs, paths, hashes, varv thread ids), phone delta-sync tests + `virke-guard`), Malm freshness (`malm emit-module`) and verification (`malm verify`), and the isolated throwaway-daemon E2E suite (`test/e2e.bb`)
