# Keyboard reference

## Ownership

| Context | Family | Owner |
| --- | --- | --- |
| Physical keyboard | Caps held for Ctrl, Caps tapped for Esc, Shift tapped for parentheses, Cmd rewrites | `remap.edn`, run by keyway (`desktop/build/keyway`) |
| Per-application Cmd chords | The app `remap.edn`'s `:apps` names for the focused window class | `remap.edn`, `desktop/bin/hyprkan` |
| Synthetic keys and clicks for tests, Workers and the launcher | `keyway key`, `type`, `chord`, `move`, `click` over `/run/keyway.sock` | keyway |
| Agent voice, no paste | Hold Cmd+Shift+M; release M, Cmd or Shift | `hypr/hyprland.lua`, `bbh say` |
| Write to bbh's Router from anywhere | Cmd+I opens a Tern popup; C-n or Return in Normal sends, Escape keeps the draft | `hypr/hyprland.lua`, `desktop/bin/bbh-popup`, Tern's popup view |
| Desktop discovery | Cmd+/ | `desktop/bin/keyguide` and `bindings.edn` |
| Leader sequences | Space, Cmd+Space or Alt+Space | `leader.edn`, `desktop/bin/keyleader`, the ghostty-rex sidecar, generated files |
| Window focus | Ctrl+Alt+h/j/k/l | Generated `hypr/keybindings.lua` |
| Window hints | Cmd+F | `desktop/bin/winhint`, the Dusk `:window-hints` overlay |
| Move windows | Ctrl+Alt+Shift+h/j/k/l | Generated `hypr/keybindings.lua` |
| Workspaces | Alt+1..0 or Ctrl+Alt+1..0, add Shift to move a window | Generated `hypr/keybindings.lua` |
| Fullscreen, floating, close | Ctrl+Alt+f, Ctrl+Alt+v, Alt+w | Generated `hypr/keybindings.lua` |
| Application launch and focus | Unrewritten Cmd chords | `hypr/hyprland.lua` |
| Terminal multiplexer | Alt+Space prefix, Ctrl+digits | Rex through ghostty-rex: `ghostty-rex/config.edn` and `leader.edn` |
| Copy visible terminal text by hint (tiny-fingers); web URLs also open in Chrome | Cmd+Y from any window | `hypr/keys.lua`, the Rex window's Alt+Space s l; in the windows mode the hub's labels drawn by the Dusk `:window-hints` overlay |
| Rex terminal window | Ghostty class `dev.engstrand.Rex` | `desktop/bin/mux-terminal`, `desktop/bin/ghostty-rex` |
| IntelliJ commands | Its native keymap; the palette lists its actions | IntelliJ, `leader.edn`'s `:idea`, `palette.edn` |
| Web pages | Vimium normal mode and ? help | Vimium extension |
| Line editing | Native Ctrl and Alt keys | The shell (cljsh or bash) and the focused application |

Caps+Alt provides Ctrl+Alt without reaching for the bottom-left Ctrl key.
Plain Alt letters belong to applications, not Hyprland. There are three exceptions. Alt+Space is the local prefix. Alt+W closes a window everywhere. Alt+1..0 focus workspaces 1 to 10 and Alt+Shift+1..0 move the window there, by request, since Cmd+1..9 already switch tabs. Applications lose Alt and Alt+Shift digits: Chrome's Alt+1..9 tab keys, Ghostty's goto_tab, and IntelliJ's Alt+1..9 tool windows (Goto Action remains).
Cmd+hjkl remains the existing arrow layer. Cmd+L is not Chrome's address-bar shortcut. In Chrome, Ctrl+L opens the vimium-cljs Vomnibar, even from the address bar, and Alt+D focuses the address bar. Chrome will not give an extension a key its own shortcut uses, so in Chrome Hyprland turns Ctrl+L into Ctrl+Shift+H, the `vomnibar` command's suggested key; other apps get Ctrl+L unchanged.
Cmd chords can differ per application. See [Application layers](#application-layers).

## Application layers

keyway owns the keyboard (`desktop/build/keyway`, T259). `remap.edn` turns each Cmd chord into the Linux chord for the same command, such as Cmd+C into Ctrl+Insert. Cmd chords it does not list reach Hyprland as Super chords.
An application whose native chord differs gets an `[:app ...]` case on the Cmd keys that differ; the others are shared.
Dusk's bb process follows Hyprland's focus events (`desktop/lib/dusk/session.clj`, with `hyprkan`'s code) and sends keyway the focused window's class (`keyway focus CLASS`), which `:apps` maps to an app, `base` for every other window.

| Window class | Layer | Change |
| --- | --- | --- |
| `jetbrains-idea` | `intellij` | Cmd+Shift+Z sends Ctrl+Shift+Z, IntelliJ's redo. Elsewhere it sends Ctrl+Y, which deletes a line in IntelliJ. |
| `com.mitchellh.ghostty`, `dev.engstrand.Rex` | `terminal` | Cmd+Backspace sends Ctrl+U. Elsewhere it sends Shift+Home then Backspace, which a shell does not read as a selection. Cmd+Z, Cmd+Shift+Z, Cmd+W and Cmd+T send nothing, so they never suspend a job, delete a word or transpose characters. |

Programs inside Ghostty and the Rex window share the terminal's class, so a layer cannot single out one of them.
`mux-terminal` starts the Rex window, a Ghostty with its own class. Cmd+Y, Cmd+Return and Cmd+B find it by that class, so they never type into another Ghostty window.
`hyprkan layer` prints the active app layer. `hyprkan reload` (or `keyway reload`) rereads the remaps without root.
Hold Left Ctrl, Space and Escape together to free the keyboard if a change breaks typing; press them again to give it back to keyway.
`cd desktop/build/keyway && bb check` builds keyway, checks that `remap.edn` compiles, replays the chord cases in `desktop/build/keyway/chords.bb` and runs the property tests.

## One leader grammar

`leader.edn` defines one set of leader sequences. Each context enters the leader differently, then the keys mean the same thing.

| Context | Enter the leader | Space after the leader |
| --- | --- | --- |
| Rex window (ghostty-rex) | Alt+Space | M-x, every command of the Rex window |
| Desktop | Cmd+Space | Dusk palette with the desktop leader actions and the guide entries |
| Chrome | Alt+Space | The palette |

IntelliJ has no leader. The palette lists its `leader.edn` actions under their keys.

The Rex window and the desktop never treat a bare Space as the leader, so typing a space always types a space.
Alt+Space reaches the Rex window, which reads the leader itself and shows which-key.
Alt+E in Chrome shows or hides the tab list in the side panel: Hyprland sends Ctrl+Shift+E, vimium-cljs's tab-panel command (`hypr/keys.lua`), which the extension's manifest suggests, so a fresh load gets it. Every other window receives Alt+E unchanged.
Cmd+T in Chrome opens the vimium-cljs Vomnibar in new-tab mode, so the pick opens in a new tab and Escape opens none: keyway turns Cmd+T into Ctrl+T, and Hyprland sends Ctrl+Shift+Y, the extension's vomnibar-new-tab command, when Chrome is focused (`hypr/keys.lua`). Chrome lets no extension take Ctrl+T, hence the detour. Caps+T in Chrome does the same, and every other window gets Ctrl+T unchanged.
The desktop leader is a Hyprland submap. It captures the following keys before any application sees them. A panel at the bottom of the screen lists the next keys. Escape or any unbound key cancels.
Dusk draws the panel. Its bb process follows Hyprland's submap events and shows `keyleader`'s menu for the active submap.
Release Cmd after Cmd+Space. A key also works with Cmd still held unless keyway rewrites that Cmd chord first, as it does Cmd+W, Cmd+S and Cmd+h/j/k/l.

Single keys after the leader carry the most frequent actions, as in Doom. Groups hold the rest, one object per letter.

| Keys | Meaning | Contexts |
| --- | --- | --- |
| , | Switch IntelliJ file, Rex tab, or desktop window | Desktop, Rex, IntelliJ |
| ` | Last window | Desktop |
| . | Find a file, launch an application on the desktop, or choose a Rex session | Desktop, Rex, IntelliJ |
| d | Close the pane. Alt+w closes a desktop window | Rex |
| e | Edit scrollback in `$EDITOR`. Alt+E, not the leader, toggles Chrome's tab list | Rex |
| w h, w j, w k, w l | Focus left, down, up, or right | Desktop, Rex |
| w s, w v | Split below, split right | Rex |
| w d | Close the pane | Rex |
| w m | Maximize or zoom | Desktop, Rex, IntelliJ |
| b b | Choose an IntelliJ file, Rex tab, or desktop window. In Chrome, search its tabs: keyleader sends Ctrl+Shift+K, vimium-cljs's Search open tabs command (leader.edn `:chrome`) | Desktop, Rex, Chrome, IntelliJ |
| b n, b p | Next or previous IntelliJ tab, Rex tab, or window in the workspace | Desktop, Rex, IntelliJ |
| b d | Close the IntelliJ tab or Rex tab | Rex, IntelliJ |
| f s, f r | Save, recent files | IntelliJ |
| s b | Search the buffer | Rex, IntelliJ |
| c d, c D, c r, c a, c x | Definition, references, rename, code action, diagnostics | IntelliJ |
| s l | Copy visible text by hint (tiny-fingers), like Doom's jump to visible link | Rex |
| o t | Terminal: IntelliJ's terminal or the Rex window | Desktop, IntelliJ |
| o b, o i | Browser and IntelliJ workspaces | Desktop |
| p p | Switch project: IntelliJ recent projects or the Rex project picker | Rex, IntelliJ |
| TAB . | Choose a workspace | Rex |
| TAB ` | Last workspace | Desktop, Rex |

IntelliJ's column lists the `:idea` actions the palette runs. Rows such as w s, whose `:idea` is not an `<Action>(...)`, do not reach it.

`keyleader --check` rejects a single key that is also a group key.
`keyleader --check` also rejects desktop sequences that differ only by case, because Hyprland submaps cannot tell `c r` from `c R`.
`reference.html` compares every sequence with Doom Emacs's conventions; see [Reference](#reference).

Run `keyleader --check` to validate the table. `make test ONLY=keybindings` also fails when a generated file is stale.

### Focus falls through to the next layer

Ctrl+h/j/k/l is the same move everywhere. In a Rex pane, keyleader term-nav forwards the key when the foreground program keeps it under `leader.edn`'s `:terminal :keeps`, and moves between panes otherwise. Vim and Neovim keep all four keys. Pi keeps Ctrl+j/k/l, fzf keeps Ctrl+j/k for its selection, and bash, zsh and cljsh keep Ctrl+l to clear the screen. Use Alt+Space w h/j/k/l to leave such a pane directly.
Ctrl+k is therefore focus, not kill-line, at a shell prompt.
At Rex's edge, or from a zoomed pane, focus continues to the next Hyprland window. Ctrl+h no longer acts as Backspace in shells.
Alt+Space w H/J/K/L resize Rex panes.

The Rex window's Alt+Space w h/j/k/l run `keyleader nav`. It focuses the neighboring Rex pane, or the neighboring Hyprland window when the pane is at Rex's edge.
The desktop leader moves Hyprland windows only, because it cannot see panes inside a terminal.

### Pick a window by hint

Cmd+F labels everything you can focus, tiny-fingers style. Each window on the current screen gets a label over it; a group shows one tab, so its other tabs do not. What lives inside Ghostty and is not on screen gets a label in a list at the bottom, by app and title (T273):

- Rex: every pane of every session without a window on screen, as `session › tab › pane`.
- Tern: each Tern's windows when it has several, the file buffers no window shows, and its views.
- bbh: the Inbox, Router, Docs and Images of the Tern that shows bbh, and a Worker view for each thread whose Worker works or waits.

Type a label to go there: winhint focuses the window, then the Rex pane (`rexctl mx mx.agent.focus block=… session=…`, which switches the ghostty-rex window to that session), then the Tern window, buffer or view over Tern's control port. Escape or a key that matches no label cancels; with more targets than the list shows, a label's first key narrows it.
`winhint` collects the targets from Hyprland (sway on the hidden display), `rexctl ls`, the ghostty-rex hub's block-to-window file (`rexg.windows/windows-file`), each Tern's control port named in `$XDG_RUNTIME_DIR/tern/PID.edn` (`tern.control` in Tern), and bbh's controller. Dusk draws the labels and the list and returns the typed one. `winhint --list` prints the targets without showing anything; `winhint --pick TEXT` goes to the first listed one whose app and title contain TEXT.
`bb desktop/build/keybindings/winhint-e2e.bb`, run in `test-display`, checks that picking a Tern buffer and bbh's Router lands there; `bb verify:windows` in desktop/build/ghostty-rex checks a Rex pane of a hidden session. Plain Ghostty windows get one label each. Only the focused monitor is labelled.

## Command palette

One Dusk palette at the bottom of the screen chooses commands in every application. Each row shows the command, its keys and where it comes from, so a search also teaches the direct binding. Recent choices come first.

| Where | Key | What it lists | How the choice runs |
| --- | --- | --- | --- |
| Any window | Cmd+Space | The focused program's commands, then the Rex window's and the desktop's | Where it came from |
| Rex window | Alt+Space Space | M-x: leader actions and every other command | the ghostty-rex sidecar |

Cmd+Space runs `desktop/bin/palette`, which only asks the running Dusk for `:palette-open`; Dusk's bb has the palette code loaded and opens the list without starting a new bb that loads it. Without a Dusk the script opens it itself. `palette` decides from the focused window. In the Rex window it reads the focused pane's foreground program from Rex. A jjui pane gets jjui's commands from `palette.edn`, inserted with `rex send`. Chrome gets Vimium and Chrome shortcuts and IntelliJ gets `:action` calls, typed once Dusk releases the keyboard. Those two lists live in `palette.edn`; IntelliJ also gets `leader.edn`'s `:idea` actions. Plain Ghostty windows share one process, so they get the desktop palette.
`dusk.palette` in `desktop/lib` is the client. It sends `{:op :request :name :palette :args {:prompt :entries}}` on Dusk's socket, and Dusk replies with the chosen entry's `:value`. Choices are remembered under `~/.local/state/palette/`.
Dusk computes matches only when the query changes. The [palette performance report](../../build/keybindings/palette-performance.md) records the phase timings and benchmark command.

## Discovery

Cmd+/ opens a grouped, searchable Dusk menu in every application.
Type a group name and press Enter. Select an action with Enter.
Escape closes without running an action. `.. Back` returns to the groups.
Entries marked `guide` display advice rather than inject keys into the focused application.
Window and workspace entries execute their displayed action.
Closing never asks. Hyprland, Rex and Ghostty close windows, panes and tabs straight away.
This is an on-demand menu, not an automatic popup after arbitrary application prefixes.

The Rex window lists every command with Alt+Space Space. Vimium has native help at ? on supported web pages.
The global guide remains available on pages where Chrome forbids extensions.

## Your keybinding log

`keylog` shows the bindings you used, what each did, and which program handled it. Run `keylog` for the last 30, `keylog 100` for more, and `keylog top` for the most used. The file is `~/.local/state/keybindings/keys.tsv`, with one tab-separated row per binding.
These write to it: Ctrl+h/j/k/l in Rex, the desktop leader, the Alt+Space local leader, the Ctrl+Alt desktop bindings, Cmd+F, and choices in Cmd+/ or the palette.
It records bindings and their effects only, never typed text or file names. Native application shortcuts that these configs do not wrap, such as Vimium or IntelliJ keys, are not recorded.

Rows are `TIME PROGRAM KEYS EFFECT KIND 2`, where 2 is the schema version and `desktop/lib/keylog.clj` defines the rest. PROGRAM is a stable lower-case id such as `hyprland`, `rex` or `palette`; older rows also have `emacs`, `neovim` and `herdr`. KIND is `action` when a binding ran, `leader` when Cmd+Space or Alt+Space starts waiting for keys, `cancel` when a leader or menu closes without acting, and `forward` when a key is passed on, such as Ctrl+l from Rex to the shell. A palette choice is one action under the keys that opened the palette. Rows from before 2026-10-26 have four fields; readers treat them as schema 1 and normalise them.

`keylog report` weights each binding's cost by how often you used it. Cost is physical key presses, modifiers included, and a Keystroke-Level Model estimate in seconds. It also lists the costliest bindings, longer leader bindings used more than a one-key binding, leader bindings never used, and how often each leader was cancelled. An old Herdr leader row is priced by the chord that opened the leader, so Alt+Space TAB . costs four presses, not Ctrl+b Space's five, and counts for Rex. `--since` and `--until` take dates, so you can compare a period before a redesign with a period after it.

## Coaching

Nothing coaches motions automatically. Chrome, the shell and IntelliJ have guidance in the global menu.
No global keyboard listener or browser content script has been added.

## Changed shortcuts

Each reason describes the setup at the time. Emacs, Neovim, IdeaVim and fish have since been removed (T294), and keyway replaced kanata (T259).

| Before | Now | Reason |
| --- | --- | --- |
| Alt+w closes a window | Ctrl+Alt+w | Preserve Emacs M-w |
| Alt+f toggles fullscreen | Ctrl+Alt+f | Preserve Emacs M-f and Vimium Alt+f |
| Alt+arrows focus windows | Ctrl+Alt+hjkl | Preserve word movement and the Alt+arrow rewrite |
| Alt+digits switch workspaces | Ctrl+Alt+digits | Preserve application tabs |
| Ctrl+Alt+digits switch workspaces | Alt+digits, Ctrl+Alt+digits kept | User request (T159): one hand, Cmd+digits already switch tabs |
| Cmd+s launches Herdr | Cmd+b | Cmd+s becomes Ctrl+s |
| Ctrl+s opens Herdr text hints | Ctrl+b f | Preserve editor save |
| Herdr edit-scrollback default collides with workspace picker | Ctrl+b Shift+E | Keep Ctrl+b e for workspaces |
| Cmd+Space opens the application launcher | Alt+Space a a, or Alt+Space Space | Alt+Space is the desktop leader |
| Cmd+Space opens the desktop leader | Alt+Space | Cmd+Space opens the Herdr leader from any window |
| Alt+Space opens the desktop leader, Cmd+Space the Herdr leader | Cmd+Space opens the desktop leader, Alt+Space the Herdr leader | Requested. The desktop leader holds the launcher, which is Cmd+Space on macOS |
| Alt+Space w d closes a window | Cmd+Space d, Alt+Space d closes a Herdr pane | Most used desktop leader action. w d still works |
| Ctrl+Alt+w, Cmd+Space d and Cmd+Space w d close a window | Alt+w only | Requested. One chord closes an app everywhere. Emacs M-w copy is shadowed again |
| Ctrl+b a opens the agent picker | Also Alt+Space a | Requested |
| Cmd+Space e toggles Chrome's tab list | Alt+E, in Chrome only | Requested (T185). Other windows get Alt+E, keeping Emacs M-e and fish's edit_command_buffer |
| Cmd+T in Chrome opens an empty new tab, whose page is the Vomnibar | The Vomnibar over the current page in new-tab mode | Requested (T197). Escape leaves no empty tab, and an open tab can be switched to. Physical Ctrl+T is the same chord, so it changes too |
| Ctrl+b Space s l copies visible text by hint | Cmd+Y, from any window. s l and Ctrl+b f still work | Yank in two keys. One-key s would clash with the Search group |
| Ctrl+b Space . was unbound | It chooses a Herdr workspace, like TAB . | `.` opens the main picker in every context |
| Herdr Ctrl+b h/j/k/l stop at the last pane | They continue to Hyprland windows | Same behavior as the editors |
| Ctrl+b Space f copies text by hint | Ctrl+b Space s l | Doom's SPC f is the file group and SPC s l jumps to a visible link |
| Alt+Space a a/t/b/i | Alt+Space o a/t/b/i | Doom's SPC o opens terminals and the browser |
| Alt+Space o a launches an application | Alt+Space . | Two keys for the most used desktop action, like Doom's SPC . |
| Herdr's Ctrl+b keys in the Herdr window | The same actions under Alt+Space in the Rex window (ghostty-rex) | Herdr was removed (T236). Ctrl+b reaches the shell again |
| Space c R finds references | Space c D | Doom pairs c d with c D |
| Cmd+Z, Cmd+W and Cmd+T in a terminal send Ctrl+Z, Ctrl+W and Ctrl+T | Nothing | Ctrl+Z suspended Neovim, and fish's vi insert mode has no undo on it |
| Ctrl+Shift+4 copies a region | Cmd+Shift+4 sends Shift+Print, Cmd+Shift+3 sends Print | Ctrl belongs to applications |
| Ghostty Ctrl+Enter toggles fullscreen | Ctrl+Enter reaches the program | Ctrl+Alt+f owns fullscreen |
| Pi receives bare Ctrl+h | Ctrl+h moves focus from Pi | Pi does not use Ctrl+h |
| Caps or Shift become modifiers after 500 ms alone | After 200 ms | Ctrl+click and Shift+click lose the modifier until then |
| Cmd+F sends Ctrl+F, find | Cmd+F picks a window by hint. Ctrl+F (Caps+F) still finds in Chrome, and Vimium has / | One key for window hints in every application |

Rex has no Ctrl+b prefix, so Ctrl+b reaches the shell there. Its prefixed keys are `leader.edn` rows with `:rex` or `:nav`, under Alt+Space.
Cmd+n still sends a bbh composer message. This existing local override is not a new-window command in that buffer.

## Reference

`reference.html` is a single page that lists every binding by layer and keyway's apps from `remap.edn`, compares the shared leader with Doom Emacs's `SPC` conventions, and records the open inconsistencies. The comparison shows each binding's `:doom-match` from `leader.edn`, recorded by hand. `bb desktop/build/keybindings/generate.bb` regenerates it from `leader.edn`, `bindings.edn`, `remap.edn`, `ghostty/config`, `ghostty-rex/ghostty`, `hyprland.lua` and `reference-notes.edn`.

## Maintenance

`leader.edn` owns the leader sequences. `desktop/build/keybindings/generate.bb` writes `hypr/leader.lua` from it.
Hyprland reads `hypr/hyprland.lua`. Dispatchers are data such as `["focus" {:direction "left"}]`, and `desktop/lib/hypr/dispatch.clj` renders them for the Lua config and for `hyprctl dispatch`.
`bindings.edn` owns the direct Ctrl+Alt bindings and the Cmd+/ guide entries. The generator writes `hypr/keybindings.lua` from it.
Application-specific keymaps remain native configuration. Guide entries do not claim to be an exhaustive inventory.
`make test ONLY=keybindings` compares every generated file with its source. Its `test.clj` also fails when `hyprland.lua` binds a Cmd chord that `bindings.edn` does not list.
See [the installation instructions](install.md) to regenerate bindings or install Vimium aliases.
