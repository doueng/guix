# Keybindings

## Layers

| Context | Binding | Owner |
| --- | --- | --- |
| Physical keyboard | Caps=Ctrl/Esc, Shift tap=`()`, Cmd rewrites | `remap.edn` (`roder`) |
| Per-app Cmd chords | `remap.edn` `:apps` by focused class | `remap.edn`, `segel` |
| Synthetic input | `roder key/type/chord/move/click` (`/run/roder.sock`) | `roder` |
| Agent voice | Hold Cmd+Shift+M | `segel/init.clj`, `varv say` |
| Router popup / shot | Cmd+I (C-n/Ret send, Esc keeps draft); Cmd+Shift+I (region/win); Cmd+/ a W/S | `segel/init.clj`, `desktop/bin/varv-popup` |
| Guide / Leader | Cmd+/; Space, Cmd+Space, Alt+Space | `keyguide`/`bindings.edn`, `keyleader`/`leader.edn`, `segel` |
| Windows / Workspaces | Ctrl+Alt+hjkl (+Shift move), Ctrl+Alt+f/v, Alt+w, Cmd+F hints; Alt+1..0 or Ctrl+Alt+1..0 (+Shift move) | `segel`, `desktop/bin/winhint` |
| Kaj / hints | Alt+Space prefix, Ctrl+1..9, Alt+, / Alt+. (previous / next tab); Cmd+Y copies a URL, path, hash or varv thread id (T463) by hint and opens a URL or thread | `segel`, `leader.edn`, `desktop/bin/kaj-hints`, `mux-terminal` (`dev.engstrand.KajPane`) |
| IntelliJ / Web / Shell | Native + palette `:idea`; Vimium (`?`); native Ctrl/Alt (`skal`/bash) | App, `leader.edn`, `palette.edn` |

Exceptions on plain Alt: `Alt+Space` (local prefix), `Alt+W` (close window, Chrome's too; in Kaj the whole window with every tab and shell, while Cmd+W closes one tab), `Alt+1..0`/`Alt+Shift+1..0` (workspaces; shadows app Alt+digits), and in Kaj `Alt+,`/`Alt+.` (previous/next tab; shadows the shell's last argument).
Chrome quirks (Chrome blocks extension overrides of built-in keys): segel remaps `Ctrl+L` -> `Ctrl+Shift+H` (Vomnibar; `Alt+D` focuses address bar), `Alt+E` -> `Ctrl+Shift+E` (vertical tabs), `Cmd+T`/`Ctrl+T` -> `Ctrl+Shift+Y` (Vomnibar new-tab).

## Application layers (`remap.edn`)

| Window class | Layer | Overrides |
| --- | --- | --- |
| `jetbrains-idea` | `intellij` | `Cmd+Shift+Z` -> `Ctrl+Shift+Z` (else `Ctrl+Y`) |
| `dev.engstrand.KajPane`, `foot` | `terminal` | `Cmd+Backspace` -> `Ctrl+U`; `Cmd+W`/`Cmd+T` -> `Ctrl+Shift+W`/`Ctrl+Shift+T` (close/new tab); `Cmd+Z/Shift+Z` -> none |

- `roder reload` reloads without root.
- Escape hatch: hold `LCtrl+Space+Esc` to release/regrab keyboard.
- Verify: `cd desktop/build/roder && snabb check`.

## Leader grammar (`leader.edn`)

Entry: `Alt+Space` (Kaj/Chrome), `Cmd+Space` (Desktop). Space after leader opens the palette (Kaj's M-x in Kaj).

| Keys | Action | Contexts |
| --- | --- | --- |
| `,` / `` ` `` / `.` | Switch tab/win/file / Last win / Picker/launcher/session | Desktop, Kaj, IntelliJ |
| `d` / `e` | Close pane / Edit scrollback | Kaj |
| `w h/j/k/l/s/v/d/m` | Focus / Split / Close / Zoom (`H/J/K/L` resize, `r` redraw via `kaj ctl redraw` in Kaj) | Desktop, Kaj, IntelliJ |
| `b b/n/p/d` | Pick (`Ctrl+Shift+K` Chrome) / Next / Prev / Close | Desktop, Kaj, Chrome, IntelliJ |
| `t H/L` | Move the tab left / right; then `H`/`L` alone move it again (Esc, another key or 1.5 s ends it) | Kaj |
| `f s/r`, `s b/l`, `c d/D/r/a/x` | Save/recent, search/hints, code actions | Kaj, IntelliJ |
| `o t/b/i/y/a` (`a` marks the screen by voice, `spejare`: press, speak, press), `p p`, `TAB .`/`TAB \`` | Open, switch project, workspaces | Desktop, Kaj, IntelliJ |

Validate: `keyleader --check`, `make test ONLY=keybindings`.

## Focus fallthrough & hints

- `Ctrl+h/j/k/l` moves panes/windows; in Kaj, `keyleader term-nav` forwards keys listed in `leader.edn` `:terminal :keeps` (vim/nvim `hjkl`, pi `jkl`, fzf `jk`, bash/zsh/skal `l`). Use `Alt+Space w hjkl` to force escape.
- `Cmd+F` (`winhint`): labels on-screen windows + bottom list for hidden Kaj panes, Tern buffers/views, and active varv threads. CLI: `winhint --list`, `winhint --pick TEXT`.

## Command palette, YouTube & Gemini

| Where | Key | Scope / Runner |
| --- | --- | --- |
| Any | `Cmd+Space` | Windows (excluding Kaj/Chrome), apps, Chrome actions, segel chords (`segel/init.clj`) |
| Chrome | `Alt+Space Space` | Chrome actions (`palette.edn` `:chrome`: `:url`/`:api` via `ext-reload`, `:bin`, `:chord`, `:type`) |
| Kaj | `Alt+Space Space` | Kaj's M-x; palette `Kaj` rows run `kaj ctl` (`leader.edn` `:kaj`) |
| YouTube (ws 5) | `Cmd+O` / `Ctrl+H/R/W` | `yt-play workspace` (Chrome app window), `yt-play goto` |
| Gemini (ws 6) | `Cmd+A` | `gemini-app workspace` (Chrome app window). Select all is `Ctrl+A` (`remap.edn`) |

## Discovery & keylog

- `Cmd+/`: grouped searchable menu (`bindings.edn`); `guide` entries show tips, others execute.
- `keylog [N|top|report [--since D] [--until D]]`: reads `~/.local/state/keybindings/keys.tsv` (`TIME PROGRAM KEYS EFFECT KIND 2`, `desktop/lib/keylog.clj`). Records bindings/effects only, never typed text.

## Reference & maintenance

- Regenerate `reference.html`: `snabb desktop/build/keybindings/generate.bb` (sources: `leader.edn`, `bindings.edn`, `remap.edn`, `reference-notes.edn`).
- Verify: `make test ONLY=keybindings`. Setup: [install.md](install.md).
