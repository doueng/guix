# Keyboard reference

## Ownership

| Context | Family | Owner |
| --- | --- | --- |
| Physical keyboard | Caps held for Ctrl, Caps tapped for Esc, Shift tapped for parentheses, Cmd rewrites | `remap.edn`, run by keyway (`desktop/build/keyway`); `desktop/kanata.kbd` is the fallback |
| Per-application Cmd chords | The app `remap.edn`'s `:apps` names for the focused window class | `remap.edn`, `desktop/bin/hyprkan` |
| Synthetic keys and clicks for tests, Workers and the launcher | `keyway key`, `type`, `chord`, `move`, `click` over `/run/keyway.sock` | keyway; ydotool under the fallback |
| Agent voice, no paste | Hold Cmd+Shift+M; release M, Cmd or Shift | `hypr/hyprland.lua`, `bbh say` |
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
| Editor commands | Space leader from `leader.edn`, then native leader keys | Doom, Neovim, IdeaVim |
| Web pages | Vimium normal mode and ? help | Vimium extension |
| Line editing | Native Ctrl and Alt keys | fish and the focused application |

Caps+Alt provides Ctrl+Alt without reaching for the bottom-left Ctrl key.
Plain Alt letters belong to applications, not Hyprland. There are three exceptions. Alt+Space is the local prefix, so Emacs M-SPC is not available. Alt+W closes a window everywhere, so Emacs M-w is shadowed. Alt+1..0 focus workspaces 1 to 10 and Alt+Shift+1..0 move the window there, by request, since Cmd+1..9 already switch tabs. Applications lose Alt and Alt+Shift digits: Chrome's Alt+1..9 tab keys, Ghostty's goto_tab, Doom's M-1..M-0 workspace keys (SPC TAB 1..9 remain), Emacs digit-argument (C-u N remains), Emacs M-! M-$ M-% M-& M-( M-) (Doom's :%s and SPC : remain), and IntelliJ's Alt+1..9 tool windows (Goto Action remains).
Cmd+hjkl remains the existing arrow layer. Cmd+L is not Chrome's address-bar shortcut. In Chrome, Ctrl+L opens the vimium-cljs Vomnibar, even from the address bar, and Alt+D focuses the address bar. Chrome will not give an extension a key its own shortcut uses, so in Chrome Hyprland turns Ctrl+L into Ctrl+Shift+H, the `vomnibar` command's suggested key; other apps get Ctrl+L unchanged.
Cmd chords can differ per application. See [Application layers](#application-layers).

## Application layers

keyway owns the keyboard (`desktop/build/keyway`, T259). `remap.edn` turns each Cmd chord into the Linux chord for the same command, such as Cmd+C into Ctrl+Insert. Cmd chords it does not list reach Hyprland as Super chords. kanata, with `desktop/kanata.kbd`, is the fallback; `desktop/build/keyway/README.md` says how to switch.
An application whose native chord differs gets an `[:app ...]` case on the Cmd keys that differ; the others are shared.
Dusk's bb process follows Hyprland's focus events (`desktop/lib/dusk/session.clj`, with `hyprkan`'s code) and sends keyway the focused window's class (`keyway focus CLASS`), which `:apps` maps to an app, `base` for every other window. Under kanata it sends the layer of the same name. In the river session, riverwm does the same.

| Window class | Layer | Change |
| --- | --- | --- |
| `jetbrains-idea` | `intellij` | Cmd+Shift+Z sends Ctrl+Shift+Z, IntelliJ's redo. Elsewhere it sends Ctrl+Y, which deletes a line in IntelliJ. |
| `com.mitchellh.ghostty`, `dev.engstrand.Rex` | `terminal` | Cmd+Backspace sends Ctrl+U. Elsewhere it sends Shift+Home then Backspace, and fish ignores Shift+Home. Cmd+Z, Cmd+Shift+Z, Cmd+W and Cmd+T send nothing, so they never suspend Neovim or a job, delete a path component or transpose characters. |

Emacs runs inside Ghostty and the Rex window, so Hyprland sees only the terminal's class. A layer cannot single out Emacs or any other terminal program.
`mux-terminal` starts the Rex window, a Ghostty with its own class. Cmd+Y, Cmd+Return and Cmd+B find it by that class, so they never type into another Ghostty window.
`hyprkan layer` prints the active app layer. `hyprkan reload` (or `keyway reload`) rereads the remaps without root.
Hold Left Ctrl, Space and Escape together to free the keyboard if a change breaks typing; press them again to give it back to keyway.
`bb desktop/build/keybindings/kanata-check.bb` replays chords through kanata's simulator and checks that every app in `remap.edn` is a kanata layer; `cd desktop/build/keyway && bb check` replays the same chords and 1000 random sequences through both and compares them.

## One leader grammar

`leader.edn` defines one set of leader sequences. Each context enters the leader differently, then the keys mean the same thing.

| Context | Enter the leader | Space after the leader |
| --- | --- | --- |
| Neovim, Doom, IntelliJ | Space in normal mode | Command palette or Goto Action |
| Rex window (ghostty-rex) | Alt+Space | M-x, every command of the Rex window |
| Desktop | Cmd+Space | Dusk palette with the desktop leader actions and the guide entries |

The Rex window and the desktop never treat a bare Space as the leader, so typing a space always types a space.
Alt+Space reaches the Rex window, which reads the leader itself and shows which-key.
Alt+E in Chrome shows or hides the tab list in the side panel: Hyprland sends Ctrl+Shift+E, vimium-cljs's tab-panel command (`hypr/keys.lua`), which the extension's manifest suggests, so a fresh load gets it. Every other window receives Alt+E unchanged, so Emacs M-e and fish's Alt+E still work.
Cmd+T in Chrome opens the vimium-cljs Vomnibar in new-tab mode, so the pick opens in a new tab and Escape opens none: kanata turns Cmd+T into Ctrl+T, and Hyprland sends Ctrl+Shift+Y, the extension's vomnibar-new-tab command, when Chrome is focused (`hypr/keys.lua`). Chrome lets no extension take Ctrl+T, hence the detour. Caps+T in Chrome does the same, and every other window gets Ctrl+T unchanged.
The desktop leader is a Hyprland submap. It captures the following keys before any application sees them. A panel at the bottom of the screen lists the next keys. Escape or any unbound key cancels.
Dusk draws the panel. Its bb process follows Hyprland's submap events and shows `keyleader`'s menu for the active submap.
Release Cmd after Cmd+Space. A key also works with Cmd still held unless kanata rewrites that Cmd chord first, as it does Cmd+W, Cmd+S and Cmd+h/j/k/l.

Single keys after the leader carry the most frequent actions, as in Doom. Groups hold the rest, one object per letter.

| Keys | Meaning | Contexts |
| --- | --- | --- |
| , | Switch buffer, Rex tab, or desktop window | All |
| ` | Last buffer or window | Neovim, Doom, desktop |
| . | Find a file, launch an application on the desktop, or choose a Rex session | Doom, IntelliJ, desktop, Rex. Neovim's own Space . finds a file |
| d | Close the pane | Rex. Doom's SPC d is its debugger group, so editors use w d; Alt+w closes a desktop window |
| e | Edit scrollback in `$EDITOR`. Alt+E, not the leader, toggles Chrome's tab list | Rex |
| w h, w j, w k, w l | Focus left, down, up, or right | All |
| w s, w v | Split below, split right | Editors, Rex |
| w d | Close the window or pane | Editors, Rex |
| w m | Maximize or zoom | All |
| w = | Balance windows | Neovim, Doom |
| b b | Choose a buffer, Rex tab, or desktop window. In Chrome, search its tabs: keyleader sends Ctrl+Shift+K, vimium-cljs's Search open tabs command (leader.edn `:chrome`) | All |
| b n, b p | Next or previous buffer, Rex tab, or window in the workspace | All |
| b d | Close the buffer or Rex tab | Editors, Rex |
| f s, f r | Save, recent files | Editors |
| s b | Search the buffer | Editors |
| c d, c D, c r, c a, c x | Definition, references, rename, code action, diagnostics | Editors |
| s l | Copy visible text by hint (tiny-fingers), like Doom's jump to visible link | Rex |
| o t | Terminal: ghostel, a Snacks terminal, IntelliJ's terminal, or the Rex window | Editors, desktop |
| o b, o i | Browser and IntelliJ workspaces | Desktop |
| p p | Switch project: projectile, IntelliJ recent projects, or the Rex project picker | Doom, IntelliJ, Rex |
| TAB . | Choose a workspace | Doom, Rex |
| TAB ` | Last workspace | Doom, Rex, desktop |

`keyleader --check` rejects a single key that is also a group key. Doom's Treemacs toggle is on its upstream SPC o p and, by request, on SPC e. Ctrl+b f and Ctrl+b Shift+E still work.
`keyleader --check` also rejects desktop sequences that differ only by case, because Hyprland submaps cannot tell `c r` from `c R`.
`reference.html` maps every binding against Doom Emacs; see [Reference](#reference).

Run `keyleader --check` to validate the table. `make test ONLY=keybindings` also fails when a generated file is stale.

### Focus falls through to the next layer

Ctrl+h/j/k/l is the same move everywhere. In Neovim, smart-splits moves between windows. In Doom it moves between windows. Both then run keyleader nav at their edge. In a Rex pane, keyleader term-nav forwards the key when the foreground program keeps it under `leader.edn`'s `:terminal :keeps`, and moves between panes otherwise. Vim, Neovim and Emacs keep all four keys, so they can move within their own splits first. Pi keeps Ctrl+j/k/l, fzf keeps Ctrl+j/k for its selection, and shells keep Ctrl+l to clear the screen. Use Alt+Space w h/j/k/l to leave such a pane directly.
Ctrl+k is therefore focus, not kill-line, at a shell prompt.
At Rex's edge, or from a zoomed pane, focus continues to the next Hyprland window. Ctrl+h no longer acts as Backspace in shells.
Ctrl+arrows resize the Neovim window. Alt+Space w H/J/K/L resize Rex panes.

Space w h/j/k/l and Ctrl+h/j/k/l move between Neovim or Doom windows first.
At the editor's edge they run `keyleader nav`. That command focuses the neighboring Rex pane, or the neighboring Hyprland window when the pane is at Rex's edge.
The Rex window's Alt+Space w h/j/k/l use the same command, so they also continue to Hyprland.
The desktop leader moves Hyprland windows only, because it cannot see editor windows inside a terminal.
IntelliJ stops at its own splits. IdeaVim cannot run an external command.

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
| Any window | Cmd+Space Space | The focused program's commands, then the Rex window's and the desktop's | Where it came from |
| Doom | M-x, SPC SPC | M-x's commands for the buffer | `execute-extended-command`, so prefix arguments and prompts work |
| Neovim | SPC SPC | Described mappings and every Ex command | A mapping runs as if typed. An Ex command opens the command line with its name filled in |
| fish | Ctrl+Space | History, functions and abbreviations | Inserted at the cursor, never run |
| Rex window | Alt+Space Space | M-x: leader actions and every other command | the ghostty-rex sidecar |

Cmd+Space runs `desktop/bin/palette`, which only asks the running Dusk for `:palette-open`; Dusk's bb has the palette code loaded and opens the list without starting a new bb that loads it. Without a Dusk the script opens it itself. `palette` decides from the focused window. In the Rex window it reads the focused pane's foreground program from Rex. Emacs and Neovim are asked to open their own palette, Emacs over the server `eng-PID` that `palette.el` starts and Neovim over a socket owned by its PID, including a custom `--listen` path. A fish pane gets its history and functions, inserted with `rex send`. Chrome gets Vimium and Chrome shortcuts and IntelliJ gets IdeaVim `:action` calls, typed once Dusk releases the keyboard. Those two lists live in `palette.edn`. Plain Ghostty windows share one process, so they get the desktop palette.
Emacs caches command entries and escaped text per buffer, rebuilding after files load or the active keymaps change. Applicability and history are still checked on every opening. A new buffer's first opening can still pay the catalogue-building cost.
`dusk.palette` in `desktop/lib` is the client. It sends `{:op :request :name :palette :args {:prompt :entries}}` on Dusk's socket, and Dusk replies with the chosen entry's `:value`. Choices are remembered under `~/.local/state/palette/`.
Emacs sends compact `[command keys?]` rows with one source label per request. Dusk computes matches only when the query changes. The [palette performance report](../../build/keybindings/palette-performance.md) records the phase timings and benchmark command.

## Discovery

Cmd+/ opens a grouped, searchable Dusk menu in every application.
Type a group name and press Enter. Select an action with Enter.
Escape closes without running an action. `.. Back` returns to the groups.
Entries marked `guide` display advice rather than inject keys into the focused application.
Window and workspace entries execute their displayed action.
Closing never asks. Hyprland, Rex, Ghostty and Emacs close windows, panes, tabs and frames straight away. Neovim and Emacs still ask to save unsaved files.
This is an on-demand menu, not an automatic popup after arbitrary application prefixes.

Doom and Neovim show which-key after a 350 ms pause on a prefix.
The Rex window lists every command with Alt+Space Space. Vimium has native help at ? on supported web pages.
The global guide remains available on pages where Chrome forbids extensions.

## Your keybinding log

`keylog` shows the bindings you used, what each did, and which program handled it. Run `keylog` for the last 30, `keylog 100` for more, and `keylog top` for the most used. The file is `~/.local/state/keybindings/keys.tsv`, with one tab-separated row per binding.
These write to it: every leader sequence in Neovim and Doom, Ctrl+h/j/k/l in Neovim, Doom and Rex, the desktop leader, the Ctrl+Alt desktop bindings, Cmd+F, and choices in Cmd+/ or the palette.
It records bindings and their effects only, never typed text or file names. Native application shortcuts that these configs do not wrap, such as Vimium or IntelliJ keys, are not recorded.

Rows are `TIME PROGRAM KEYS EFFECT KIND 2`, where 2 is the schema version and `desktop/lib/keylog.clj` defines the rest. PROGRAM is a stable lower-case id such as `hyprland`, `rex`, `emacs` or `neovim`; older rows also have `herdr`. KIND is `action` when a binding ran, `leader` when Cmd+Space or Alt+Space starts waiting for keys, `cancel` when a leader or menu closes without acting, and `forward` when a key is passed on, such as Ctrl+l from Rex to fish. A palette choice is one action under the keys that opened the palette. Rows from before 2026-10-26 have four fields; readers treat them as schema 1 and normalise them. Editors log completed bindings only, not Space opening their leader or their palettes.

`keylog report` weights each binding's cost by how often you used it. Cost is physical key presses, modifiers included, and a Keystroke-Level Model estimate in seconds. It also lists the costliest bindings, longer leader bindings used more than a one-key binding, leader bindings never used, and how often each leader was cancelled. An old Herdr leader row is priced by the chord that opened the leader, so Alt+Space TAB . costs four presses, not Ctrl+b Space's five, and counts for Rex. `--since` and `--until` take dates, so you can compare a period before a redesign with a period after it.

## Coaching

Doom uses `key-coach.el`. Five repeated eligible Evil motions trigger advice, with a ten-second notification cooldown.
The coach ignores insert mode, minibuffers, read-only buffers, buffers without files, explicit counts, and macros.
Space t h toggles it. Space t H shows per-command hint counts for the current session.
It stores no typed text, file names, or persistent history.

Chrome, fish, and IntelliJ have guidance in the global menu, not automatic habit detection.
No global keyboard listener or browser content script has been added.

## Changed shortcuts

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
| Ctrl+j/k in the bbh transcript move by org heading, Ctrl+k in insert state types a digraph | They move focus | Ctrl+h/j/k/l is focus everywhere. gj, gk, ]h and [h move by heading, as in Doom's evil-org |
| Herdr Ctrl+b h/j/k/l stop at the last pane | They continue to Hyprland windows | Same behavior as the editors |
| Neovim and Doom Ctrl+h/j/k/l stop at the last window | They continue to Herdr panes and Hyprland | Same behavior as Space w h/j/k/l |
| Neovim Space c d shows line diagnostics | Space c d finds the definition, Space c x lists diagnostics | Match Doom and IntelliJ |
| IntelliJ Space w, b, c follow idea-doom-emacs | They follow `leader.edn` where the table defines them | Same meanings as the editors |
| Ctrl+b Space f copies text by hint | Ctrl+b Space s l | Doom's SPC f is the file group and SPC s l jumps to a visible link |
| Alt+Space a a/t/b/i | Alt+Space o a/t/b/i | Doom's SPC o opens terminals and the browser |
| Alt+Space o a launches an application | Alt+Space . | Two keys for the most used desktop action, like Doom's SPC . |
| Herdr's Ctrl+b keys in the Herdr window | The same actions under Alt+Space in the Rex window (ghostty-rex) | Herdr was removed (T236). Ctrl+b reaches the shell again |
| Space c R finds references | Space c D | Doom pairs c d with c D |
| Doom Space t T toggles vterm | Space o t | Upstream Doom's key. Space e still toggles Treemacs beside Space o p, by request (T153) |
| IdeaVim Space b b opens recent files | The Switcher | f r already opens recent files |
| Cmd+Z, Cmd+W and Cmd+T in a terminal send Ctrl+Z, Ctrl+W and Ctrl+T | Nothing | Ctrl+Z suspended Neovim, and fish's vi insert mode has no undo on it |
| Ctrl+Shift+4 copies a region | Cmd+Shift+4 sends Shift+Print, Cmd+Shift+3 sends Print | Ctrl belongs to applications |
| Ghostty Ctrl+Enter toggles fullscreen | Ctrl+Enter reaches the program | Ctrl+Alt+f owns fullscreen |
| Pi receives bare Ctrl+h | Ctrl+h moves focus from Pi | Pi does not use Ctrl+h |
| Caps or Shift become modifiers after 500 ms alone | After 200 ms | Ctrl+click and Shift+click lose the modifier until then |
| Cmd+F sends Ctrl+F, find | Cmd+F picks a window by hint. Ctrl+F (Caps+F) still finds in Chrome, and Vimium has / | One key for window hints in every application |

Rex has no Ctrl+b prefix, so Ctrl+b reaches the shell or Emacs there. Its prefixed keys are `leader.edn` rows with `:rex` or `:nav`, under Alt+Space.
Cmd+n still sends a bbh composer message. This existing local override is not a new-window command in that buffer.

## Reference

`reference.html` is a single page that lists every binding by layer, compares the shared leader with Doom Emacs's `SPC` tree, and records the open inconsistencies. The comparison shows each binding's `:doom-match` from `leader.edn`, and `review-test.clj` fails when a sequence Doom binds has none. `bb desktop/build/keybindings/generate.bb` regenerates it from `leader.edn`, `bindings.edn`, `kanata.kbd`, `ghostty-rex/ghostty`, `hyprland.lua` and the installed Doom's `+evil-bindings.el`.

## Maintenance

`leader.edn` owns the leader sequences. `desktop/build/keybindings/generate.bb` writes the Neovim, Doom, IdeaVim, and Hyprland leader files from it.
Hyprland reads `hypr/hyprland.lua`. Dispatchers are data such as `["focus" {:direction "left"}]`, and `desktop/lib/hypr/dispatch.clj` renders them for the Lua config and for `hyprctl dispatch`.
`bindings.edn` owns the direct Ctrl+Alt bindings and the Cmd+/ guide entries.
Application-specific keymaps remain native configuration. Guide entries do not claim to be an exhaustive inventory.
`make test ONLY=keybindings` compares every generated file with its source. Its `test.clj` also fails when `hyprland.lua` binds a Cmd chord that `bindings.edn` does not list.
See [the installation instructions](install.md) to regenerate bindings or install Vimium aliases.
