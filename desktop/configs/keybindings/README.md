# Keybindings

Full generated cheatsheet: `reference.html`. Setup notes: [install.md](install.md).

## Ownership & layers

| Layer | Role | Owner |
| --- | --- | --- |
| Physical keyboard & per-app `Cmd` | Caps=Ctrl/Esc, Shift tap=`()`, `:apps` overrides (`intellij`, `terminal`) | `remap.edn` (`roder`) |
| Synthetic input | `roder key/type/chord/move/click` (`/run/roder.sock`) | `roder` |
| Windows, workspaces, voice, popup | `Ctrl+Alt+hjkl`/`f`/`v`, `Alt+w`, `Alt+1..0`, `Cmd+F` (`winhint`), `Cmd+Shift+M` (`varv say`), `Cmd+I`/`Cmd+Shift+I` (`varv-popup`) | `desktop/configs/segel/init.clj` |
| Leader & command palette | `Alt+Space` (Kaj/Chrome), `Cmd+Space` (desktop), `Leader Space` (palette) | `leader.edn` (`keyleader`), `palette.edn` (`palette`) |
| Guide & discovery | `Cmd+/` searchable menu | `bindings.edn` (`keyguide`) |
| Kaj / hints | `Ctrl+1..9`, `Alt+,`/`.`, `Cmd+Y` (`kaj-hints`), `Ctrl+hjkl` (`keyleader term-nav` respects `:terminal :keeps`; `Alt+Space w hjkl` escapes) | `segel`, `leader.edn`, `mux-terminal` |
| Chrome quirks | `Ctrl+L`→`Ctrl+Shift+H` (Vomnibar; `Alt+D` address bar), `Alt+E`→`Ctrl+Shift+E`, `Cmd/Ctrl+T`→`Ctrl+Shift+Y` | `desktop/configs/segel/init.clj`, `vimium-cljs` |

Plain `Alt` reservations: `Alt+Space` (leader), `Alt+W` (close window; `Cmd+W` closes one Kaj tab), `Alt+1..0`/`Alt+Shift+1..0` (workspaces), and in Kaj `Alt+,`/`.` (prev/next tab). App shortcuts: `Cmd+O` YouTube (ws 5), `Cmd+A` Gemini (ws 6; select-all is `Ctrl+A`).

## Leader families (`leader.edn`)

`,`/`` ` ``/`.`: switch/last/picker · `w`: windows/panes (`hjkl`, `s`/`v`/`d`/`m`, `H/J/K/L` resize, `r` `:pane/redraw`) · `b`: buffers/tabs · `t`: move tab (`H`/`L` repeatable) · `f`/`s`/`c`: file/search/code · `o`/`p`/`TAB`: open/project/workspaces. See `reference.html` for every chord.

## Maintenance & verification

- Reload `roder`: `roder reload` (no root; `LCtrl+Space+Esc` toggles grab).
- Regenerate `reference.html`: `snabb desktop/build/keybindings/generate.bb`.
- Usage log: `keylog [COUNT|top [COUNT]|path|report [--since DATE] [--until DATE] [--top N]]` (`~/.local/state/keybindings/keys.tsv`; records bindings/effects only).
- Verify: `keyleader --check`, `make test ONLY=keybindings`, `(cd desktop/build/roder && snabb check)`.
