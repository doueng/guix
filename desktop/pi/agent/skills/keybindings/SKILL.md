---
name: keybindings
description: Choose, place, verify, and discover keybindings across kanata, Hyprland, Ghostty, Rex (ghostty-rex), Neovim, Doom Emacs, IdeaVim, fish, Chrome, and Vimium. Use when adding a shortcut, checking conflicts, or changing keyboard coaching.
---

# Keybindings

Read `desktop/configs/keybindings/README.md` for ownership and the current families.
Read `references/decisions.md` before reusing a disputed shortcut.

## Inventory first

Run `bb <skill-dir>/scripts/inventory.bb <repo-root>`. Rows whose layer starts with `leader` come from `leader.edn`, one per context, with the leader entry key and the file that applies the binding.
The parser is a partial inventory, not proof that a chord is free. It omits multi-line Doom forms.
Inspect the owning file and upstream defaults as well.
Use `keyguide --list` for the curated discovery menu.

## Choose the owner

1. Name the action's scope and frequency. If the action exists in more than one of Neovim, Doom, IntelliJ, Rex, and the desktop, it belongs in `desktop/configs/keybindings/leader.edn`. Give it the same leader keys in every context that has it. The most frequent actions take one key after the leader, as Doom's `,` `` ` `` and `.` do. Rarer ones go under the group for their object. Record `:doom-match` for any sequence that upstream Doom also binds.
2. Check at least three candidate chords in the relevant family.
3. Trace candidates through `desktop/configs/keybindings/remap.edn` (keyway), including the app its `:apps` picks for the focused window, before checking Hyprland and the application. `keyway sim` replays a chord: `echo 'd:lmet t:10 d:c t:10 u:c t:10 u:lmet' | keyway sim -c desktop/configs/keybindings/remap.edn`.
4. Inspect `hyprctl -j binds` and exercise the chord through `keyway key` (codes as ydotool's) before declaring it reachable. After a leader change, `keyleader --verify-hypr` confirms that Hyprland loaded the generated submaps in order.
5. Put desktop window and workspace actions in `desktop/configs/keybindings/bindings.edn`.
6. Regenerate `desktop/configs/hypr/keybindings.lua` with `bb desktop/build/keybindings/generate.bb`.
7. Keep editor, browser, shell, and multiplexer actions in their native configuration.
8. Run `make test ONLY=keybindings` and the affected application's checks. Doom changes also require `make test ONLY=doom`.
9. Reload and verify the real application. Record blocked checks rather than calling them passes.

Consistency 35. Ergonomics 25, weighted toward frequent actions. Conflict avoidance 20. Memorability 15. Portability 5.
Hard constraints override the score.

## Hard constraints

- Ctrl+Alt is desktop control. Add Shift for the corresponding move action.
- Plain Alt belongs to applications. Do not globally consume Emacs M-f. The exceptions are Alt+Space, the local prefix, Alt+W, which closes a window (so M-w is shadowed), Alt+E, which toggles Chrome's tab list and reaches every other window unchanged (`hypr/keys.lua`), and Alt and Alt+Shift digits, which focus and move to workspaces by request.
- Cmd is partly rewritten by keyway's remap.edn. Cmd+S becomes Ctrl+S and Cmd+L becomes Right. Do not assume physical Cmd means Super. In Ghostty and the Rex window the `terminal` layer sends nothing for Cmd+Z, Cmd+Shift+Z, Cmd+W and Cmd+T, because their Ctrl chords suspend or edit there. keyway reads `remap.edn` in place on `keyway reload`. While kanata is the fallback, mirror a change in `kanata.kbd`; `cd desktop/build/keyway && bb check` compares the two.
- The Rex window runs in the Ghostty class `dev.engstrand.Rex`, started by `desktop/bin/mux-terminal`. Target it by that class, never by `com.mitchellh.ghostty`, which every other Ghostty window shares.
- Check upstream defaults on the real surface. `ghostty +list-keybinds` lists what Ghostty consumes before a program sees it.
- Caps held is Ctrl. Caps tapped is Escape. Keep that escape path available.
- Never make a bare Space the leader where Space can type text. The editors use Space in normal mode, the Rex window uses Alt+Space, and the desktop uses Cmd+Space. Space after any leader opens that context's command palette, so no leader group may use Space.
- Bare Ctrl+h/j/k/l is window focus in every layer. Rex forwards a key to the foreground program when `leader.edn`'s `:terminal :keeps` gives that program the key, and moves focus otherwise. Do not give Ctrl+h/j/k/l another meaning in a shell, editor or TUI without adding a `:keeps` rule for it.
- Window focus falls through from the editor to Rex to Hyprland through `keyleader nav`. Keep editor Ctrl+h/j/k/l and Alt+Space w h/j/k/l on that path.
- Hyprland reads `hypr/hyprland.lua`. In a Lua session `hyprctl dispatch` takes Lua such as `hl.dsp.focus({ direction = "left" })`, not the old dispatcher names. Write dispatchers as data and run them with `desktop/lib/hypr/dispatch.clj`.
- Generated submap actions use `keys.leave`, which runs the action and then leaves the submap. The catch-all uses `keys.cancel`, because Hyprland also runs the catch-all after a bound key. `bb desktop/build/keybindings/hypr-nested.bb` exercises both.
- Do not hand-edit generated files: `shared-keys.fnl`, `shared-keys.el`, `shared-keys.vim`, `hypr/leader.lua`, and `hypr/keybindings.lua`. Edit `leader.edn` and run the generator.
- Application layers change Cmd chords only, and only by Hyprland window class. Emacs and other terminal programs share Ghostty's class, so no layer can target them. Every changed chord needs a case in `desktop/build/keybindings/kanata-test.bb`.
- Ctrl belongs to applications. Rex has no Ctrl+b prefix: put a Rex action in `leader.edn` with `:rex`, and it runs under Alt+Space.
- One chord has one action in each context. Name any replaced binding and its reason.
- Keep paired operations consistent. Rare commands use mnemonic prefix sequences rather than another global modifier chord.
- Chrome native shortcuts and Vimium page-mode mappings are separate contexts. Use the installed extension's command names when editing `desktop/configs/vimium/keybindings.txt`.
- Never edit live Chrome LevelDB or commit a private settings export. A blob URL is not a portable backup.

## Discovery and coaching

Cmd+Space Space, SPC SPC in the editors and Ctrl+Space in fish open the Dusk command palette. The README's Command palette section explains it. Add an application's commands to its own adapter, or to `keybindings/palette.edn` for Chrome and IntelliJ. When testing it with ydotool, type only after `hyprctl layers` lists `dusk-launcher`, or the keys reach the focused window.

Cmd+/ opens `desktop/bin/keyguide`. Entries marked `guide` explain native shortcuts without injecting input.
Doom and Neovim use which-key. The Rex window shows which-key after Alt+Space. Vimium uses ? on supported pages.
Do not describe the global picker as automatic prefix detection.

Neovim has no motion coaching. Doom's `key-coach.el` observes eligible commands, not text.
Keep counts, macros, insert mode, minibuffers, and sensitive application input out of new coaching logic.
Do not add a global keystroke logger. Keep a visible off switch and test that movement still works when a hint fires.

The bbh composer overrides some global Doom keys. Cmd+N sends a message there, C-v pages the transcript, and Cmd+V pastes.
Treat those bindings as mode-local before changing global editor behavior.
