---
name: keybindings
description: Choose, place, verify, and discover keybindings across roder, segel, Ghostty, Kaj, IntelliJ, Chrome, and Vimium. Use when adding a shortcut, checking conflicts, or changing the leader or palette.
---

# Keybindings

Read `desktop/configs/keybindings/README.md` (ownership/families) and `references/decisions.md` before reusing disputed chords.

## Workflow
1. Inventory: `snabb <skill-dir>/scripts/inventory.bb <repo-root>` (partial — also check owning files, `keyguide --list`, and upstream defaults like `ghostty +list-keybinds`).
2. Cross-app actions belong in `desktop/configs/keybindings/leader.edn` with shared keys (1 key for frequent actions; record `:doom-match` when matching Doom). Desktop window/workspace binds live in `desktop/configs/segel/init.clj` + `bindings.edn`; regenerate reference with `snabb desktop/build/keybindings/generate.bb` (never hand-edit `reference.html`). Keep native browser/shell/mux actions in their native configs.
3. Trace ≥3 candidates through `desktop/configs/keybindings/remap.edn` (`echo 'd:lmet t:10 d:c t:10 u:c t:10 u:lmet' | roder sim -c desktop/configs/keybindings/remap.edn`), then check segel (`segel ctl '(mapv (juxt :chord :label) (:bindings @segel.main/keyreg))'`) and verify with `roder key`. Every changed roder chord needs a case in `desktop/build/roder/chords.bb`.
4. Run `make test ONLY=keybindings` + affected app checks, then reload (`roder reload`) and verify live (record blocked checks).

Weights: Consistency 35, Ergonomics 25, Conflict avoidance 20, Memorability 15, Portability 5. Hard constraints override score.

## Hard constraints
- **Ctrl+Alt**: desktop control (+Shift = move).
- **Plain Alt**: apps, EXCEPT `Alt+Space` (local leader), `Alt+W` (close window/Kaj tab), `Alt+E` (Chrome tab list; passthrough elsewhere), `Alt+,` / `Alt+>` (Kaj previous/next tab; `Alt+.` stays the shell's), `Alt` / `Alt+Shift` + digits (workspaces).
- **Cmd**: partially remapped by `remap.edn` (`Cmd+S` → `Ctrl+S`, `Cmd+L` → `Right`; `terminal` layer suppresses `Cmd+Z/Shift+Z`, sends `Cmd+W/T` as `Ctrl+Shift+W/T` for tab close/new). App layers alter Cmd chords only, by window class. Target Kaj by `dev.engstrand.KajPane`, never `com.mitchellh.ghostty`.
- **Caps**: hold = Ctrl, tap = Escape. Never break this.
- **Leaders**: never bare Space where typing occurs. Kaj/Chrome = `Alt+Space`, desktop = `Cmd+Space`. Space after leader = palette (reserved). Kaj has no `Ctrl+b`; put Kaj actions in `leader.edn` (`:kaj`).
- **Ctrl+h/j/k/l**: universal window focus (`keyleader term-nav` checks `:terminal :keeps` in `leader.edn` for TUIs/shells that keep them); `Alt+Space w h/j/k/l` calls `segel.main/focus-dir!` directly in `desktop/configs/segel/init.clj`.
- Desktop window actions live in `desktop/configs/segel/init.clj` (`segel.main/focus-dir!`, `switch-workspace!`, etc.); external scripts talk to segel via `desktop/lib/segel_ipc.clj` (`segel ctl` forms, or legacy data tuples in `leader.edn`/`bindings.edn`).
- Chrome native shortcuts ≠ Vimium page-mode (`desktop/configs/vimium/keybindings.txt`). Never edit live Chrome LevelDB or commit private exports/blob URLs.
- Add IntelliJ actions as `:idea` in `leader.edn` or `palette.edn`, Chrome commands in `palette.edn`. Test Cmd+Space palette in a nested segel (`desktop/lib/nested_segel.clj`), not live `roder key`.
- Cmd+/ opens `keyguide` (`guide` entries document without injecting input). No global keystroke logger; do not claim automatic prefix detection.
