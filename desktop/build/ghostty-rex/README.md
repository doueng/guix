# ghostty-rex

A [Rex](https://rex.superlogical.com) client with no Rust: Ghostty draws, Rex
holds the sessions, and Babashka does everything else (T207; design in
docs/rex-client-languages.html, option 1). Since T236 it is the only
terminal multiplexer; Herdr and the rexmux window were removed.

One Ghostty window (class `dev.engstrand.Rex`) shows one Rex session: a tab bar, the active tab's panes with title rows and dividers, a
status line and an echo line. Ghostty's own tabs and splits are not used.

- **Client** (bb, `src/rexg/`): the Rex control connection and data streams
  (`rex.clj`, `ws.clj`), keys from Ghostty through the Kitty keyboard
  protocol (`keys.clj`), the model (`model.clj`), the chrome (`screen.clj`), the names it
  shows for tabs, panes and sessions in place of Rex IDs (`names.clj`, from
  Rex's process, title and pwd of each block and their `*_changed` events),
  tiny fingers (`hints.clj`) and the wiring (`main.clj`).
- **Sidecar**: `desktop/build/rexmux/sidecar/rexmux/`, run in-process. It holds the command
  registry, M-x generated from Rex's API, the leader.edn keymap, agent status
  from OSC 7501, notifications, and bbh routing (`bbh say --from rex`).
- **rexg-render** (C, `csrc/rexg-render.c`): one libghostty-vt terminal per Rex
  block. It decodes the stream's Ghostty snapshot and composes the visible
  panes and the client's chrome into the terminal it runs in. The snapshot's
  visible screen shows as soon as it is in, before history and images (pi's
  pane can hold tens of MB of them); a pane shown before keeps its last
  screen until then, and a new one says it is loading. Pane bytes never
  reach Ghostty, so terminal queries get one reply, from Rex. The exception
  is Kitty graphics with no screen position (T235): transmits, virtual
  placements (`U=1`) and deletes by id go on to Ghostty with `q=2`, and the
  images with a virtual placement in a pane's snapshot are sent again, so a
  program drawing Unicode placeholder cells shows its
  pictures in any tab. Direct placements and queries stay in the pane. The Guix package
  `rexg-render` builds it on the `libghostty-vt` package, both in
  modules/engstrand/packages/ghostty.scm.
- **Pop out** (docs/ghostty-rex-one-parser.html): M-x Pane: pop out
  runs `ghostty-rex popout`, a Ghostty window of class `dev.engstrand.RexPane`
  showing one pane with two parsers, Rex's and that Ghostty's. Its relay
  (`pane.clj`) takes and sizes the block, prints the stream's snapshot once
  through `rexg-render --vt` (libghostty's formatter), passes the live bytes on,
  and sends keys back less Ghostty's second answers to the program's queries
  (`replies.clj`). The main window leaves a popped-out block's size alone until
  that window closes.
- **Windows mode** (T225, `src/rexg/windows.clj`): every pane is a Ghostty
  window of class `dev.engstrand.RexPane`, all in one Ghostty process, and
  Hyprland lays them out; a tab is a Hyprland group whose bar shows the tabs.
  One bb hub holds the Rex connections and the sidecar; each window runs
  `rexg-render --relay`, a 0.7 MB pipe. Alt+Space is a Hyprland submap whose
  keys run `rex -C ghostty-rex do`, M-x and prompts open in the Dusk launcher,
  tiny fingers (Cmd+Y) label the tokens over the pane's cells through Dusk's
  `:window-hints` overlay (`bb verify:hints` checks it on the hidden display),
  echoes are notifications, and a blocked agent's window turns urgent.
  The hub writes which window shows which pane to
  `ghostty-rex-windows-DISPLAY.edn` beside its socket, which Cmd+F's
  chooser (desktop/bin/winhint) reads (T273). `ghostty-rex mode windows` makes Super+Return start it, `ghostty-rex mode
  window` goes back to the one-window client (or `GHOSTTY_REX_MODE`, or
  config.edn's `:mode`). `bb verify:windows` tests it on the hidden display.
  Rex's windows come back where they were (W377): the hub keeps the session's
  workspace in `~/.local/state/ghostty-rex/placement.edn` (updated when you
  move a Rex window), and windows it opens after a restart, a reboot or a
  pane made again map there through a Hyprland window rule, silently and
  without focus. The hub moves the focus only while a Rex window has it, so a
  restart never pulls you off Chrome. A Hyprland group join takes the focus, so
  a window that should join the tabs' group while you are elsewhere (a tab an
  agent opened, the windows after a restart) waits hidden on special:rexg and
  joins when you go back to Rex. The hub sends each placement to Hyprland as
  one Lua batch (`hyprctl eval`), which it runs between two frames, so the
  windows never show half placed (T277). Super+Return or Super+B starting Rex focuses it
  (`GHOSTTY_REX_FOCUS=1`). The river session keeps it in riverwm
  (`:remember` in desktop/configs/river/wm.edn).
- **Other clients** (T248): Rex sizes a pane by the client that owns it, and
  a pane with no owner by the last resize. The window claims (own_block take)
  each pane it shows whenever it is not the owner, after a reconnect too
  (`model/size-claims`), so the phone's Rex app, which only asks in line,
  never resizes the laptop's panes and nothing sticks at its size once it
  leaves. A client that takes a pane outright keeps it until it leaves;
  typing in the pane here, or M-x Client: fit panes to this window
  (`rex -C ghostty-rex do mx.client.fit`), takes it back.

Edit any `.clj` or config.edn and run `rex -C ghostty-rex do mx.client.reload` (M-x Client:
reload): the client starts anew on the same session in the same window, with
no build step. `make build NAME=ghostty-rex` compiles rexg-render into `target/` in under
a second for work on the C half; `REXG_RENDER=target/rexg-render` makes the
client use it. docs/ghostty-rex-dev.html covers the whole loop, logs and
troubleshooting.

## Opening and rolling back

Super+B or Super+Return opens it; Super+Return, E and G pick tabs 1 to 3
(`mux-tab`) once you are in Rex. From another app they go back to the tab you
left, changing no tab (T301). Hyprland, `mux-terminal`, keyleader and bbh's notifications
reach it through desktop/lib/mux.clj.

    guix home roll-back        # the Home generation from before T236, with Herdr
    jj new last-herdr          # the last commit that has Herdr

## Configuration

`desktop/configs/ghostty-rex/config.edn`, linked to
`~/.config/ghostty-rex/config.edn`, has the keys: servers,
leader file, term-nav, shell, and the `:startup` session (shell, bbh and
jjui tabs in ~/guix; the bbh tab runs `bbh inbox`, the Inbox in Tern). `desktop/configs/ghostty-rex/ghostty` is loaded after
your Ghostty config. It clears Ghostty's tab and split keys, so every key
reaches the client, and keeps copy, paste and font size.

## Tests

- `make test ONLY=ghostty-rex`: unit tests of keys, model, hints and screen (lint runs them).
- `make verify ONLY=ghostty-rex` (`test/rexg/verify.clj`, about 5 minutes): a real
  Ghostty on the hidden test display against a throwaway Rex server, through
  the parity list in docs/rex-parity.html: startup tabs and their programs,
  `rex -C ghostty-rex do mx.tab.select_3` (Super+G), tiny fingers, mouse drag
  and wheel, rename, split cwd, resize, bare Ctrl+h and Ctrl+L (keyleader
  term-nav: focus moves left, a shell's screen clears), copy mode and search, Ctrl+Shift+V,
  project sessions, jjui and bbh's inbox layers, bbh say --from rex, session
  rename, a desktop notification for a blocked agent, a simulated reboot (Pi in an extra tab resumes), and
  switch timing: in a pty client, a pi tab holding a 24 MB image (as pi's
  inline screenshots make it) must paint within 300 ms of a project switch
  (`bb switch-timing` runs only this, in about a minute). Then Bombadil types into
  `bb attach` with rexmux's specs (`../rexmux/test/bombadil/rexmux.ts` and
  `startup.ts`) and its own `test/bombadil/names.ts` (tabs rename on cd, on a
  program and by hand, and no Rex ID shows), 60 s each (`--time N`,
  `--no-bombadil`, `--spec=names` for one, `--keep`), with
  `REXG_SYNC=0` so the renderer drops synchronized output and Bombadil
  judges the screen after a quiet gap, not at a pane-output frame. The
  client runs with Hyprland's PATH, which lacks ~/.local/bin, as the real
  window does.
- Images (T235): `bb gfx-check` (make test) builds rexg-render and feeds it a
  snapshot and Kitty graphics commands: the position-free ones come out with
  `q=2`, the rest do not, and placeholder cells keep their colour and marks.
- Cursor (T223): `bb verify:quint` (make test) and `bb verify:quint-mc` (make verify) check
  `verify/quint/cursor.qnt`, a model of the cursor across programs, panes, tabs, snapshot
  replays and overlays, whose `before` module keeps the traces that broke the old renderer.
  `bb verify` also runs Bombadil's `test/bombadil/cursor.ts` over modal panes
  (`test/rexg/modal.bb`), judging every synchronized frame;
  `bb bombadil:cursor` runs only that. `REXG_TRACE=FILE` keeps a copy of rexg-render's output.
- Sizes: `verify/quint/resize.qnt` models a pane's size against its bytes: Rex puts
  a resize in the pane's stream, bb sends it to rexg-render from the stream's thread, and
  rexg-render applies it at its place among the bytes, so every byte lands at the size it
  was written for. Its `before` and `bbOnly` modules keep the traces that broke it.
  `desktop/build/pbt`'s `rexg-stream-order` suite checks the splitter's order across any
  chunks, and `bb mbt rexg-resize-mbt` replays resize.qnt's traces on it.
- Pop out: `verify/quint/popout.qnt` models who sizes a popped-out pane; the
  `rexg-replies` suite in `desktop/build/pbt` checks the reply filter against a model;
  `bb verify` pops the shell pane out on the test display, types in it, and checks
  Ghostty's answer to a DA1 query never reaches the pane.
- Other clients: `verify/quint/owner.qnt` models the laptop and the phone on one
  pane, with reconnects, and its `before` module keeps the stuck-at-phone-size trace;
  `bb verify:owner` runs both clients against a throwaway server on the hidden display.
- Placement: `bb verify:placement` (make verify, a few minutes): Rex on workspace 2
  and a stand-in for Chrome focused on 1, then a restart (hub and pane windows) and a
  reboot (the Rex server too, restored as Program Resume restores it). Rex must be
  back on 2, the focus on Chrome and workspace 1 shown, on the hidden display's sway
  and in a nested Hyprland hidden on a special workspace of yours (`--only sway|hyprland`);
  there the startup tabs must be one group again once you go to workspace 2.
- Steady windows: `bb verify:steady` (make verify, about a minute), in a nested
  Hyprland: Rex's tabs are a group on workspace 1, a stand-in for Chrome has the
  focus on 2, and the check samples every Rex window's place across each switch back
  to 1 (from before the switch, since Hyprland keeps a hidden workspace's layout):
  with nothing changed, after an agent opened a tab, after M-x Client: reload, and
  across a project switch and back. Any window that moves fails it (T277).
- Reconnect: `bb verify:reconnect` (make test) runs the windows hub with no display
  against a throwaway server. It stops the server under the hub, and it simulates a
  logout that leaves the old server holding the saved sessions with no socket. Each
  time the hub must reconnect by itself and say why (`rexg.main/start-local!`).
  `bb desktop/build/hypr/groupbar-check.bb`, run from the repo root, screenshots the
  group bar, which is the windows mode's tab bar, in a nested Hyprland. It checks
  that the fills are opaque, the text contrast is at least 4.5, and the active tab
  stands out.
- Phone: the Rex phone app connects to https://rex.tailbf68ad.ts.net, the local
  server's embedded tailnet node. `rex server tailscale on` lasts only until the
  server restarts, so with `:tailscale true` in config.edn the client runs it at
  each connect to the local server (`rexg.main/tailnet-on!`, T282). `bb verify:tailnet`
  (make verify) fails when that endpoint does not answer.
- Shell: the client's blocks run config.edn's `:shell`, cljsh. A tab that names no
  shell, which is every tab the phone app, `rex new` and `rex api` make, runs the
  login shell, bash, since Rex ignores `$SHELL`; Home's
  desktop/build/home/rex-cljsh.bash_profile starts cljsh there, and leaves bash with
  a message when cljsh fails (T328). `bb verify:shell` checks every way a tab opens
  on the hidden display; `bb desktop/build/home/rex-cljsh-test.bb` checks the
  fallbacks.
- `make verify ONLY=rexmux` model-checks the stream, link and agent rules this client
  shares with rexmux. The sidecar runs in-process here, so the model's Crash
  and Restart never happen, and a sidecar exception still answers its request.
