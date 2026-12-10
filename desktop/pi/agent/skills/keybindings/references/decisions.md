# Keybinding decisions

Each entry gives the date, the chord, the decision, the reason, and the status. Add an entry when a choice rejects an alternative for a stated reason, or when verification finds a conflict.

Herdr was removed in T236. Entries that name it are history; its bindings now live under Alt+Space in the Rex window (brygga).

roder replaced kanata in T259. Emacs, Doom, Neovim, IdeaVim and fish were removed in T294, and kanata's fallback with them. Entries that name them are history.

## Kanata migration

These entries supersede the keyd and keymapper items below.

- 2026-10-21. Kanata replaces keyd and the staged keymapper config. `desktop/kanata.kbd` reproduces every keyd binding. `snabb desktop/build/keybindings/kanata-check.bb` replays 21 chords through kanata 1.11's simulator. Status: simulated, and `make build` passed. Live checks wait for `make switch`.
- 2026-10-21. IntelliJ gets the first application layer. Its default keymap binds Ctrl+Y to Delete Line and Ctrl+Shift+Z to Redo, so the shared Cmd+Shift+Z deleted a line. Status: inferred from IntelliJ's default Linux keymap, since no custom `keymap.xml` exists. The layer itself is simulated.
- 2026-10-21. Caps and Shift become their modifier when another key is pressed, or after 500 ms held alone. keyd sent Escape or a parenthesis for a lone press of any length. Caps then a mouse click within 500 ms now clicks without Ctrl. Status: simulated.

## Review fixes

These entries supersede the hold time above and the Cmd+Space and leader entries below.

- 2026-10-21. Caps and Shift become modifiers after 200 ms held alone, not 500 ms. Kanata reads only keyboards, so a click does not count as another key. Caps held under the hold time for a Ctrl+click sent Escape and clicked without Ctrl, and Shift+click typed a parenthesis. A 150 ms tap still gives Escape. Status: simulated, live after `make switch`.
- 2026-10-21. Ghostty's default Ctrl+Enter toggled fullscreen and the program never saw the key. `ctrl+enter=unbind` lets it through as CSI 27;5;13~. Alt+digits already reached programs, because Ghostty skips `goto_tab` with one tab. Ctrl+minus and Ctrl+equal still change the font size. Status: observed with ydotool in a probe window.
- 2026-10-21. Herdr runs in a Ghostty window of class `com.mitchellh.ghostty.herdr`, started by `herdr-terminal`. Every Ghostty window shared one class, so Cmd+Space typed Ctrl+b Space into a Ghostty window without Herdr. Cmd+B ran `herdr` with no terminal. Startup now opens the Herdr terminal instead of a plain Ghostty. Status: observed before and after with ydotool, and `snabb desktop/build/keybindings/hypr-nested.bb` covers it.
- 2026-10-21. The `terminal` kanata layer sends Ctrl+U for Cmd+Backspace in both Ghostty classes. fish ignores Shift+Home, so the shared macro turned `echo abc` into `echo ab`. Status: the fish failure observed, the layer simulated, live after `make switch`.
- 2026-10-21. Cmd+Shift+3 sends Print and Cmd+Shift+4 sends Shift+Print. Hyprland binds PRINT to a full screenshot and SHIFT + PRINT to a region copy, replacing CTRL + SHIFT + 4. Status: the Print bind observed, the kanata chords simulated.
- 2026-10-21. `leader.edn`'s `:terminal :keeps` pairs each program regex with the keys it keeps. Pi had received Ctrl+h, which it does not use, and fzf had lost Ctrl+j/k. Status: tests, and the rules checked against this Pi pane's live process list.
- 2026-10-21. Tiny-fingers moved from Ctrl+b Space f to Ctrl+b Space s l, and the desktop application group from Alt+Space a to Alt+Space o. Doom binds SPC f to files, SPC s l to jump to a visible link, and SPC o to open terminals and the browser. Ctrl+b f still opens tiny-fingers. Status: tests and `keyleader --verify-hypr`.

## Command palette

- 2026-10-23. Alt+Space Space opens one Dusk palette for the focused window, replacing the desktop-only palette. Emacs and Neovim open their own, so the buffer, mode, prefix argument and history stay theirs. Status: router, Emacs, Neovim, Chrome and Herdr paths observed live with ydotool; IntelliJ and a Herdr fish pane tested only in unit tests.
- 2026-10-23. Dusk got a :palette request in its runtime config instead of a Rust change. Its socket already took one EDN line, and config.clj reloads live. Status: tested, and measured 135 ms to show 6638 Emacs entries.
- 2026-10-23. Keys for Chrome and IntelliJ wait until Hyprland no longer lists the dusk-launcher layer. Sending them 80 ms after Dusk replied lost Ctrl+T in Chrome. Status: observed before and after.
- 2026-10-23. No Chrome extension or IntelliJ plugin yet. Vimium's commands are not reachable from outside, and the typed fallback covers the commands in palette.edn.

## Leader regrouping

These entries supersede the o a launcher, c R, IdeaVim b b and terminal Cmd chord entries above.

- 2026-10-21. Single leader keys work in every context. `,` switches buffer, Herdr tab or window, `` ` `` returns to the last buffer or window, and `.` finds a file or, on the desktop, launches an application. Doom uses the same three keys. Alt+Space o a is gone, since launching was the most used desktop leader action and took three keys. Status: Alt+Space ., Alt+Space ` and Alt+Space TAB ` observed with ydotool; Doom and Neovim keys checked in a headless daemon and the Neovim test.
- 2026-10-21. p p switches project and TAB . and TAB ` choose and return to a workspace, following Doom. Herdr runs sesh and `herdr-workspace-pick` for them, and Hyprland focuses the previous workspace. Herdr's Ctrl+b Shift+O, Ctrl+b w and Ctrl+b Shift+B still work. Status: the Herdr popup observed for TAB ., TAB ` and `,` through the keybinding log.
- 2026-10-21. References moved from c R to c D. Doom's duplicate SPC e Treemacs binds and SPC t T are gone, so Treemacs is on upstream SPC o p and o t toggles the terminal. Status: checked in a headless Doom daemon.
- 2026-10-21. The terminal kanata layer sends nothing for Cmd+Z, Cmd+Shift+Z, Cmd+W and Cmd+T. Ctrl+Z suspended Neovim and foreground jobs, and fish's vi insert mode binds no undo to it. Status: fish bindings read with `bind -M insert`, the layer simulated, live after `make switch`.
- 2026-10-21. Cmd+T for a new Herdr tab was dropped for now. It needs a Herdr-only kanata layer, and `hyprkan` reads `apps.edn` live while kanata learns new layers only at `make switch`. Measured: kanata ignores an unknown layer and stays on base, which would break Cmd+Backspace in Herdr until the switch. Ctrl+b c still opens a tab.
- 2026-10-21. The reference shows `:doom-match` from `leader.edn` instead of matching label words. Word matching reported s l, o b and c R as Doom's meaning and c x as different. Status: `review-test.clj` fails on a sequence Doom binds without a recorded match.

## Leaders swapped and keylog-driven changes

These entries supersede the Alt+Space and Cmd+Space entries above.

- 2026-10-28. Cmd+Space enters the desktop leader and Alt+Space opens the Herdr leader from any window, at the user's request. Kanata maps no Cmd+Space, so it reaches Hyprland as Super+Space. Holding Cmd inside the leader works only for keys kanata does not rewrite, so the README says to release Cmd. wtype cannot press Super, so `snabb desktop/build/keybindings/hypr-nested.bb` enters the desktop leader through its handler and types Alt+Space for Herdr. Status: unit tests; live after Hyprland reloads.
- 2026-10-28. One-key `d` closes the window on the desktop and the pane in Herdr. The log showed Alt+Space w d 29 times at four presses. Editors keep w d, because upstream Doom's SPC d is the debugger group and `:tools debugger` is enabled. Status: tests.
- 2026-10-28. Herdr's `.` chooses a workspace. The log showed Ctrl+b Space `.` cancelled as unbound while TAB . was used 13 times. Status: tests.
- 2026-10-28. One-key `s` for copy-by-hint was not adopted. `s` is the Search group (s b, s l) and the shared grammar forbids a key that is both. Cmd+Y opens tiny-fingers instead, from any window. Kanata maps no Cmd+Y, so Hyprland gets Super+Y, focuses the Herdr terminal and sends Herdr's Ctrl+b f. Status: Super+Y observed free in `hyprctl -j binds`; the bytes checked by `snabb desktop/build/keybindings/hypr-nested.bb`; Cmd+Y from Chrome focused Herdr and logged live.
- 2026-11-12. Alt+1..0 focus workspaces and Alt+Shift+1..0 move the window there, at the user's request (T159), since Cmd+1..9 switch tabs. Ctrl+Alt digits stay as aliases. Chrome Alt+digit tabs, Ghostty goto_tab, Doom M-digit workspaces, Emacs digit-argument and M-! M-% and IntelliJ Alt+digit tool windows are lost. Kanata passes Alt and Alt+Shift digits unchanged. Status: transient binds observed with ydotool on the live desktop; `make test ONLY=keybindings`.
- 2026-10-28. `keylog report` prices a Herdr leader binding by the Hyprland chord that forwarded it. Every logged Herdr leader opening came through Cmd+Space, so Ctrl+b Space overstated each binding by one press. Status: tests and the live report.

## Update from this implementation

The entries below retain the earlier investigation record. These decisions supersede the corresponding open items.

- Hyprland window and workspace bindings now use Ctrl+Alt. Plain Alt+f and Alt+digits reach applications. Alt+w came back later, by request, as the one chord that closes a window (README decisions table). Generated bindings live in `desktop/configs/hypr/keybindings.lua`.
- Herdr launch moved from unreachable Super+S to Super+B. Cmd+S becomes Ctrl+S in kanata, and Cmd+B runs `herdr-terminal`.
- Herdr tiny-fingers moved from Ctrl+S to prefix+f. Editor save no longer competes with the plugin. Native help stays prefix+?. Scrollback editing now explicitly uses prefix+Shift+E, leaving prefix+e for the workspace picker.
- Ghostty no longer binds Ctrl+Left and Ctrl+Right. kanata sends them for Alt+arrows, and fish moves by word itself.
- Keymapper was removed in the kanata migration. The old statement that Alt+W kills a window described keymapper; Alt+W closes a window again through Hyprland's generated bindings.
- Cmd+/ opens a Dusk discovery menu. It is on-demand discovery, not application prefix interception. The canonical desktop command registry is `desktop/configs/keybindings/bindings.edn`.
- Vimium aliases in `desktop/configs/vimium/keybindings.txt` preserve defaults. They require merging into the extension's existing custom mappings. The supplied blob URL was not treated as a portable export.

- One leader grammar (`leader.edn`) drives Neovim, Doom, IdeaVim, Herdr, and the desktop. A global bare-Space interceptor was rejected because it would capture typed spaces and the editors' own leader. Each context enters the leader with its safe key and then shares the sequences.
- Herdr supports only a prefix plus one key, so its leader is a popup (`keyleader herdr`) on Ctrl+b Space. Its builtin `focus_pane_*` keys are unset so Ctrl+b h/j/k/l can fall through to Hyprland.
- Alt+Space is the desktop leader and Cmd+Space opens Herdr's leader. The launcher is Alt+Space o a and is also listed in the Alt+Space Space palette.

Verification and remaining gaps are in `desktop/build/keybindings/decisions.tsv`.

## Earlier open items

- 2026-10-20. Herdr's prefix `ctrl+b` captures readline Ctrl-B in a varv terminal pane, so back-char is unreachable there. varv binds no Ctrl-B, and other shells in Herdr share the same loss. Status: from config. Options are to change the prefix or accept the loss. The user decides.
- 2026-10-20. The varv terminal front end submits on Enter and has no multi-line key, while the Emacs composer uses RET for a newline. Status: from main.clj. Decide whether the terminal needs one.

- 2026-10-20. SUPER+S opens Herdr (`hyprland.conf` line 82). keyd maps `s` in `cmd:M` to Ctrl+S (`keyd.conf` line 18), so a physical Cmd+S likely never reaches Hyprland. Status: inferred from config, not tested on hardware. Confirm with `keyd monitor` before moving the binding.
- 2026-10-20. ALT+W (kill window) and ALT+F (fullscreen) in Hyprland consume Alt+w and Alt+f before any app sees them. Emacs M-w and M-f are shadowed everywhere. Status: from config. Options are to move these binds off Alt letters or to pick another family. The user decides.
- 2026-10-20. `prefix+e` in Herdr is both `workspace_picker` (`herdr/config.toml` line 28) and, per a comment at line 74, edit-scrollback. No edit-scrollback key line exists in the config, so the comment is probably stale. Status: unverified. Check in Herdr before reusing `prefix+e`.
- 2026-10-20. ALT+left and ALT+right (focus) in Hyprland consume Alt+arrows before Ghostty sees them. Ghostty's `alt+left=esc:b` and `alt+right=esc:f` never fire. Status: from config.

- 2026-10-20. keymapperd and keyd both need an exclusive grab on the keyboard. keyd.conf `[ids] *` already grabs it. Options are to make keymapper the only remapper, which moves the Cmd layer and the capslock and shift overloads into it, or to chain keyd's virtual device into keymapper. The user decides. Status: from upstream README and keyd.conf, not run on hardware.
- 2026-10-20. keymapperd fails to link in an unprivileged build (`/tmp/keymapper-src`, `collect2: ld returned 1`). The keymapper client and keymapperctl build. Status: observed. The config parses with the client. Status: observed.

## Recorded

- Herdr prefix stays `ctrl+b`. Its config comment keeps the tmux shape familiar, and it stays out of the Cmd family.
- Cmd+digit maps to Ctrl+digit in kanata so Herdr's `ctrl+1..9` tab switch works from Cmd. Source: `herdr/config.toml` comment and `kanata.kbd`.
- `prefix+p` is annotate capture because `prefix+a` (agent picker) and `prefix+e` are taken. Source: `herdr/config.toml` comments.
- varv terminal uses C-c to interrupt a running turn, C-c at the prompt to clear the line, and C-d to quit. Nothing else binds these chords, since Ghostty copy goes through Cmd. Source: `main.clj` lines 11, 55, 61-63.
- 2026-11-14: in Chrome, Ctrl+L opens the vimium-cljs Vomnibar through its `vomnibar` chrome.commands command (T179, T183), replacing Chrome's focus-the-address-bar, which moves to Alt+D. The command fires from the address bar and chrome:// pages too. Kanata and Hyprland leave Ctrl+L alone in Chrome, and Chrome never assigns an extension a key its own shortcut uses, so the user sets it once at chrome://extensions/shortcuts. Losing that setting (a reinstall under a new extension id) brings back the address bar. From the address bar the Vomnibar is a popup window, which `hypr/hyprland.lua`'s chrome-extension-popup rule floats centred at 900x520. Source: vimium-cljs `ext/manifest.json` and `bg/main.cljs`. Status: live with ydotool in Chrome, from a page (in-page Vomnibar) and from the address bar (floating popup).
- 2026-11-15: vimium-cljs moved into the guix repo (desktop/build/chrome/vimium-cljs, T189) and its manifest gained a key, so its id (ceeiidnmpnfgpgccdchgcladeoldljem) no longer depends on the folder Chrome loads it from, and suggested_key Ctrl+Shift+E on `tab-panel`, so a fresh load gets the key Hyprland's Alt+E sends. Ctrl+L still needs setting once at chrome://extensions/shortcuts after that one-time reload under the new id. A copy loaded from the old folder keeps its shortcuts and blocks the suggestions, so `ext-reload load` has it removed first. Source: vimium-cljs `ext/manifest.json`, `desktop/bin/ext-reload`. Status: unit and load checks; live after the one-time load.
- 2026-11-16: Ctrl+L needs no manual step (T183). In a `google-chrome` window Hyprland's CTRL+L bind (`keys.chrome_vomnibar`) taps Ctrl+Shift+H, the `vomnibar` command's suggested key, so a load or ext-reload assigns it; other windows get Ctrl+L back. This supersedes the set-it-by-hand parts of the two entries above. Source: `hypr/keys.lua`, vimium-cljs `ext/manifest.json`. Status: keybindings test.clj runs keys.lua for Chrome and Ghostty; e2e checks the assigned key; live in test-display from the chord on, on a page, chrome://version and the new tab page.
- 2026-11-22 (T217): Cmd is the clipboard key everywhere and Ctrl keeps each app's own meaning (SIGINT, Vim's Ctrl+V). Ghostty unbinds its default Ctrl+Insert and rebinds it `performable:`, so Cmd+C copies Ghostty's selection or, with none, reaches the program. Status: `make verify ONLY=clipboard-e2e`.
- 2026-11-16: in Chrome, Cmd+T opens the vimium-cljs Vomnibar in new-tab mode (T197): a pick opens in a new tab, as Shift+Enter does, and Escape leaves no empty tab. Kanata turns Cmd+T into Ctrl+T; Hyprland binds Ctrl+T and, in Chrome only, sends Ctrl+Shift+Y, the `vomnibar-new-tab` command whose suggested key a fresh load assigns. Chrome assigns no extension Ctrl+T (nor Ctrl+Shift+L, which Chrome uses). Physical Ctrl+T is the same chord, so Chrome's plain new tab moves to vimium-cljs `t` on web pages; every other window gets Ctrl+T unchanged. On the new tab page the Vomnibar is already there, so Cmd+T focuses it and the pick replaces that empty tab. Source: `hypr/keys.lua`, vimium-cljs `ext/manifest.json` and `bg/main.cljs`. Status: e2e tests, and live with ydotool through kanata and a temporary Hyprland bind.
