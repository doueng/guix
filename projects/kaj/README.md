# kaj

Zig + Malm SGTG v2 session multiplexer daemon retiring closed-source `rex`, `brygga` hub, and `brygga-panes`.

## Commands
- `kaj server` — runs the single-threaded multiplexer daemon (`$XDG_RUNTIME_DIR/kaj/kaj.sock`, `$XDG_RUNTIME_DIR/kaj/kaj.pid`)
- `kaj status` — prints JSON status of active tab strip and panes
- `kaj ctl <cmd>` — executes multiplexer commands (`tab.new`, `tab.close`, `tab.next`, `tab.prev`, `tab.select N`, `checkpoint`, `phone.frame <id>`, `pane.edit_scrollback [id]`)
- Alt+Space e (`mx.leader.e`, or `kaj ctl pane.edit_scrollback [id]`) opens the pane's scrollback and screen as plain text in `$VISUAL`/`$EDITOR` (nvim/vim read-only at the last line) in a tab beside it. The tab closes with the editor, the 0600 temp file under `$XDG_RUNTIME_DIR/kaj` is deleted, and focus returns to the pane

## Verification
- `zig build test` — Zig unit, Malm invariant, OSC 7577 MAC/allowlist, tiny-finger hints, and phone delta-sync tests + `virke-guard`
- `quint run --invariant=allInvariants verify/quint/kaj_{tabs,resume,phone_sync}.qnt`
