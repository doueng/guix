# Control and reload

## Sub-features
- Per-instance TCP control port registered in `$XDG_RUNTIME_DIR/tern/<PID>.edn` (`src/clj/tern/control.clj`).
- Live config reload (`SPC h r r` reloads `~/.config/tern/init.clj` across instances; broken config keeps the previous one).
- In-place restart (`SPC q r`, reopening files at cursors; refuses while an unnamed buffer has unsaved text).
- Signed OSC 7577 resume records (`tern --resume FILE`; `:q` clears).

## How to get to it (user POV)
- Save `~/.config/tern/init.clj` or press `SPC h r r`; press `SPC q r` after rebuilding `tern`.

## Driving it with kaj / control
Set a temp `XDG_RUNTIME_DIR`, read `<PID>.edn` for `:control`, and send EDN requests over `127.0.0.1:<port>` (see `projects/tern/test/control.clj`, `projects/tern/test/config_reload.clj`, `projects/tern/test/resume_test.clj`).

## Gotchas
- Always set a temporary `XDG_RUNTIME_DIR` and `HOME` so control registration never collides with the user's running Tern.
- Verify failed config reload leaves the prior keybindings intact and logs an `E` entry in `:messages`.
