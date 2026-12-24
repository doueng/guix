# Keybinding decisions

Active resolved conflicts (log new entries when rejecting alternatives or finding conflicts; full table in `desktop/build/keybindings/decisions.tsv`):

- **Caps / Shift hold-tap (200 ms)**: Caps/Shift become modifiers after 200 ms held alone (500 ms broke Ctrl+click/Shift+click because keyboard remappers don't see mouse clicks); 150 ms tap still emits Escape.
- **Clipboard on Cmd (`Ctrl+Insert` / `Shift+Insert`)**: Cmd owns clipboard everywhere; Ctrl keeps app/terminal meanings (`SIGINT`, etc.). Ghostty unbinds default `Ctrl+Insert` and rebinds it `performable:` so Cmd+C copies selection or passes through.
- **Ghostty unbinds**: `ctrl+enter=unbind` (default toggled fullscreen instead of CSI 27;5;13~); `Ctrl+Left/Right` unbound so remapped `Alt+arrows` reach shells/editors.
- **Terminal layer**: `Cmd+Backspace` sends `Ctrl+U`; `Cmd+Z/Shift+Z` send nothing in terminals so they don't suspend jobs; `Cmd+W/T` send `Ctrl+Shift+W/T` (Kaj/Ghostty close/new tab), never bare `Ctrl+W/T`.
- **IntelliJ layer**: `Cmd+Shift+Z` maps to Redo (`Ctrl+Shift+Z`), not `Ctrl+Y` (Delete Line in default Linux keymap).
- **Workspaces on `Alt+1..0` / `Alt+Shift+1..0`**: requested by user (`Cmd+1..9` switch tabs); `Ctrl+Alt+digits` remain aliases. Shadows app Alt+digit binds.
- **Window close on `Alt+W`, desktop `d`**: `Alt+W` closes the window, in Kaj with all its tabs (T903); single-key leader `d` closes window/pane.
- **Leaders**: `Cmd+Space` opens desktop palette/leader, `Alt+Space` opens local leader (Kaj/Chrome). Single leader keys: `,` switch, `` ` `` last, `.` open/find. `s` is Search group (cannot also be a leaf).
- **`:terminal :keeps`**: regex list in `leader.edn` deciding which foreground TUIs keep `Ctrl+h/j/k/l` (e.g. `fzf` keeps `Ctrl+j/k`).
- **Chrome `Ctrl+L` / `Cmd+T` / `Alt+E` via `vimium-cljs`**: Chrome refuses to auto-assign `Ctrl+L` or `Ctrl+T` to extensions, so compositor routes `Ctrl+L` → `Ctrl+Shift+H` (`vomnibar`), `Ctrl+T` → `Ctrl+Shift+Y` (`vomnibar-new-tab`), and `Alt+E` → `Ctrl+Shift+E` (`tab-panel`) inside Chrome only. Plain Chrome address bar moves to `Alt+D`; plain new tab to Vimium `t`. Manifest pins extension ID `ceeiidnmpnfgpgccdchgcladeoldljem`.
- **Screenshots**: `Cmd+Shift+3` → `Print`, `Cmd+Shift+4` → `Shift+Print`.
- **Kaj window**: launched via `Cmd+B` (not `Cmd+S`, which remaps to `Ctrl+S`).
