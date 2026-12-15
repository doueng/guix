# brygga

A [Rex](https://rex.superlogical.com) client with no Rust: Ghostty draws, Rex
holds the sessions, and Babashka does everything else (T207; design in
docs/rex-client-languages.html, option 1). Since T236 it is the only
terminal multiplexer; Herdr and the rexmux window were removed.

One Ghostty window (class `dev.engstrand.Rex`) shows one Rex session: a tab bar, the active tab's panes with title rows and dividers, a
status line and an echo line. Ghostty's own tabs and splits are not used.

- **Client** (bb, `src/brygga/`): the Rex control connection and data streams
  (`rex.clj`, `ws.clj`), keys from Ghostty through the Kitty keyboard
  protocol (`keys.clj`), the model (`model.clj`), the chrome (`screen.clj`), the names it
  shows for tabs, panes and sessions in place of Rex IDs (`names.clj`, from
  Rex's process, title and pwd of each block and their `*_changed` events),
  tiny fingers (`hints.clj`) and the wiring (`main.clj`).
- **Command engine**: `rexmux.engine` in `desktop/build/rexmux/src/rexmux/`, run in-process. It holds the command
  registry, M-x generated from Rex's API, the leader.edn keymap, agent status
  from OSC 7501, notifications, and varv routing (`varv say --from rex`).
- **brygga-render** (C, `csrc/brygga-render.c`): one libghostty-vt terminal per Rex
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
  `brygga-render` builds it on the `libghostty-vt` package, both in
  modules/engstrand/packages/ghostty.scm.
- **Pop out** (docs/brygga-one-parser.html): M-x Pane: pop out
  runs `brygga popout`, a Ghostty window of class `dev.engstrand.RexPane`
  showing one pane with two parsers, Rex's and that Ghostty's. Its relay
  (`pane.clj`) takes and sizes the block, prints the stream's snapshot once
  through `brygga-render --vt` (libghostty's formatter), passes the live bytes on,
  and sends keys back less Ghostty's second answers to the program's queries
  (`replies.clj`). The main window leaves a popped-out block's size alone until
  that window closes.
- **Windows mode** (T225, `src/brygga/windows.clj`): every pane is a Ghostty
  window of class `dev.engstrand.RexPane`, all in one Ghostty process, and
  segel lays them out; the tabs are one segel tab bar. One bb hub holds the Rex
  connections and the command engine; each window runs `brygga-render --relay`, a
  0.7 MB pipe. Alt+Space is segel's Rex leader tree, whose keys run
  `rex -C brygga do`; M-x and prompts open in segel's palette, tiny fingers (Cmd+Y) label the tokens over the
  pane's cells (`snabb verify:hints` checks it on the hidden display),
  echoes are notifications, and a blocked agent's window turns urgent.
  The hub writes which window shows which pane to
  `brygga-windows-DISPLAY.edn` beside its socket, which Cmd+F's
  chooser (desktop/bin/winhint) reads (T273). `brygga mode windows` makes Super+Return start it, `brygga mode
  window` goes back to the one-window client (or `BRYGGA_MODE`, or
  config.edn's `:mode`). `snabb verify:windows` tests it on the hidden display.
  Rex's windows come back where they were (W377): the hub keeps the session's
  workspace in `~/.local/state/brygga/placement.edn` (updated when you
  move a Rex window), and windows it opens after a restart, a reboot or a
  pane made again map there through a segel window rule, silently and without
  focus. The hub moves the focus only while a Rex window has it, so a restart
  never pulls you off Chrome. The hub sends each placement to segel as one
  declarative call (`segel.main/reconcile-rex!`), so the windows never show
  half placed (T277). Super+Return or Super+B starting Rex focuses it
  (`BRYGGA_FOCUS=1`). `make rex` (desktop/bin/brygga) from any terminal
  starts the hub, or attaches to the running one: it focuses Rex's window,
  and reloads a hub left with none (T496). A window the hub asked
  brygga-panes for that never says hello (brygga-panes failed, or died with
  a segel restart) opens again after `BRYGGA_OPEN_WAIT_MS` (5 s);
  `snabb verify:attach` checks both on the hidden display.
  Alt+W in a pane window closes its whole Rex tab (segel's app route runs
  Tabs: close, T438): Rex sends every pane's process group SIGHUP, then
  SIGKILL about a second later, drops the tab from its saved session, and the
  right neighbour takes the focus. A tab running an editor or a working or
  blocked agent asks first, Keep by default. A window closed any other way in
  segel does the same (brygga-panes sends the hub an `x` frame), and a kept
  tab's window opens again; a window lost without one (brygga-panes ending, a
  logout, Ghostty's relays) opens again too (T482): no program runs on
  without a window. Opening and closing a tab is one step in segel (T440):
  a new pane window waits hidden (the `brygga-await` rule's
  `:await-place`) until the reconcile that makes it a tab, a closing tab's
  window stays hidden until it goes, and the reconcile carries the tab
  labels numbered in its order, so the tabs, the active one and the
  numbers change in the same frame (`snabb verify:tabflicker`). `snabb verify:close`
  checks both on the hidden display. A float (Alt+Space e's scrollback, jjui,
  varv) closes with its program and silently: the client asks no stream of a
  pane whose program exited, so Rex's not_found for it never pops up (T490);
  `snabb verify:scrollback` checks it.
- **Other clients** (T248): Rex sizes a pane by the client that owns it, and
  a pane with no owner by the last resize. The window claims (own_block take)
  each pane it shows whenever it is not the owner, after a reconnect too
  (`model/size-claims`), so the phone's Rex app, which only asks in line,
  never resizes the laptop's panes and nothing sticks at its size once it
  leaves. A client that takes a pane outright keeps it until it leaves;
  typing in the pane here, or M-x Client: fit panes to this window
  (`rex -C brygga do mx.client.fit`), takes it back.

Edit any `.clj` or config.edn and run `rex -C brygga do mx.client.reload` (M-x Client:
reload): the client starts anew on the same session in the same window, with
no build step. `make build NAME=brygga` compiles brygga-render into `target/` in under
a second for work on the C half; `BRYGGA_RENDER=target/brygga-render` makes the
client use it. docs/brygga-dev.html covers the whole loop, logs and
troubleshooting.

## Opening and rolling back

Super+B or Super+Return opens it; Super+Return and E pick tabs 1 and 2
(`mux-tab`) once you are in Rex. From another app they go back to the tab you
left, changing no tab (T301). Super+G shows the jj tab (`repos tab`, T365). segel, `mux-terminal`, keyleader and varv's notifications
reach it through desktop/lib/mux.clj.

    guix home roll-back        # the Home generation from before T236, with Herdr
    jj new last-herdr          # the last commit that has Herdr

## Configuration

`desktop/configs/brygga/config.edn`, linked to
`~/.config/brygga/config.edn`, has the keys: servers,
leader file, term-nav, shell, and the `:startup` session (shell, varv and
jjui tabs in ~/guix; the varv tab runs `varv inbox`, the Inbox in Tern). `desktop/configs/brygga/ghostty` is loaded after
your Ghostty config. It clears Ghostty's tab and split keys, so every key
reaches the client, and keeps copy, paste and font size.

## Tests

- `make test ONLY=brygga`: unit tests of keys, model, hints and screen (lint runs them).
- `snabb verify:tabs` (T431): Rex's tabs as `verify/quint/tabs.qnt` specifies them: order and
  numbers, focus after a close (the right neighbour, else the left; brygga focuses it before
  the close, since Rex alone goes back to the tab focused before), Tabs: select N past the
  end, moves, renames and panes. It replays `quint run --mbt` traces through the sidecar's
  commands, brygga's close rule and tab bar and a throwaway Rex server, comparing every
  state (`make test`; `--traces 200` and `snabb verify:tabs-symbolic`, Apalache, in
  `make verify`). TLC checks the spec's invariants and temporal rules in `verify:quint-mc`.
- `make verify ONLY=brygga` (`test/brygga/verify.clj`, about 5 minutes): a real
  Ghostty on the hidden test display against a throwaway Rex server, through
  the parity list in docs/rex-parity.html: startup tabs and their programs,
  `rex -C brygga do mx.tab.select_3` (Super+G), tiny fingers, mouse drag
  and wheel, rename, split cwd, resize, bare Ctrl+h and Ctrl+L (keyleader
  term-nav: focus moves left, a shell's screen clears), copy mode and search, Ctrl+Shift+V,
  project sessions, jjui and varv's inbox layers, varv say --from rex, session
  rename, a desktop notification for a blocked agent, a simulated reboot (Pi in an extra tab resumes), and
  switch timing: in a pty client, a pi tab holding a 24 MB image (as pi's
  inline screenshots make it) must paint within 300 ms of a project switch
  (`snabb switch-timing` runs only this, in about a minute). Then Bombadil types into
  `snabb attach` with rexmux's specs (`../rexmux/test/bombadil/rexmux.ts` and
  `startup.ts`) and its own `test/bombadil/names.ts` (tabs rename on cd, on a
  program and by hand, and no Rex ID shows), 60 s each (`--time N`,
  `--no-bombadil`, `--spec=names` for one, `--keep`), with
  `BRYGGA_SYNC=0` so the renderer drops synchronized output and Bombadil
  judges the screen after a quiet gap, not at a pane-output frame. The
  client runs with the compositor's PATH, which lacks ~/.local/bin, as the real
  window does.
- Images (T235): `snabb gfx-check` (make test) builds brygga-render and feeds it a
  snapshot and Kitty graphics commands: the position-free ones come out with
  `q=2`, the rest do not, and placeholder cells keep their colour and marks.
- Synchronized output (T468): libghostty-vt's render state ignores mode 2026, so
  brygga-panes and brygga-render install its render-hold callback. While a
  program holds the screen, a pane shows the screen as it was when the hold
  began (kept in a second render state, so a hold right after a finished frame
  still shows that frame). It draws again when the hold ends, when the person
  scrolls or selects, or after 1 s for a program that never lets go.
  brygga-panes also reads every buffered `d` frame before it draws.
  `snabb verify:sync` (make test) feeds holds to brygga-render's stdin, then
  runs a fake hub for brygga-panes on the hidden display and samples it with grim.
- Tab titles (T365): the chrome is measured in terminal cells (`brygga.cells`,
  the same table as brygga-render's `cp_width`): a wide character takes two,
  a combining mark none, and a tab's name is cut to `max-tab` cells with an
  ellipsis. Each overlay line tells brygga-render its width in cells, and it
  draws no further. `snabb verify:tabbar` (make test) runs the client in a pane of a
  throwaway Rex server with long CJK and symbol titles, and reads the tab bar
  back with `rex capture`.
- Cursor (T223): `snabb verify:quint` (make test) and `snabb verify:quint-mc` (make verify) check
  `verify/quint/cursor.qnt`, a model of the cursor across programs, panes, tabs, snapshot
  replays and overlays, whose `before` module keeps the traces that broke the old renderer.
  `snabb verify` also runs Bombadil's `test/bombadil/cursor.ts` over modal panes
  (`test/brygga/modal.bb`), judging every synchronized frame;
  `snabb bombadil:cursor` runs only that. `BRYGGA_TRACE=FILE` keeps a copy of brygga-render's output.
- Sizes: `verify/quint/resize.qnt` models a pane's size against its bytes: Rex puts
  a resize in the pane's stream, bb sends it to brygga-render from the stream's thread, and
  brygga-render applies it at its place among the bytes, so every byte lands at the size it
  was written for. Its `before` and `bbOnly` modules keep the traces that broke it.
  `desktop/build/pbt`'s `brygga-stream-order` suite checks the splitter's order across any
  chunks, and `snabb mbt brygga-resize-mbt` replays resize.qnt's traces on it.
- Pop out: `verify/quint/popout.qnt` models who sizes a popped-out pane; the
  `brygga-replies` suite in `desktop/build/pbt` checks the reply filter against a model;
  `snabb verify` pops the shell pane out on the test display, types in it, and checks
  Ghostty's answer to a DA1 query never reaches the pane.
- Other clients: `verify/quint/owner.qnt` models the laptop and the phone on one
  pane, with reconnects, and its `before` module keeps the stuck-at-phone-size trace;
  `snabb verify:owner` runs both clients against a throwaway server on the hidden display.
- Placement: `snabb verify:placement` (make verify, a few minutes): Rex on workspace 2
  and a stand-in for Chrome focused on 1, then a restart (hub and pane windows) and a
  reboot (the Rex server too, restored as Program Resume restores it). Rex must be
  back on 2, the focus on Chrome and workspace 1 shown, on the hidden display's sway.
- Reconnect: `snabb verify:reconnect` (make test) runs the windows hub with no display
  against a throwaway server. It stops the server under the hub, and it simulates a
  logout that leaves the old server holding the saved sessions with no socket. Each
  time the hub must reconnect by itself and say why (`brygga.main/start-local!`).
- Phone: the Rex phone app connects to https://rex.tailbf68ad.ts.net, the local
  server's embedded tailnet node. `rex server tailscale on` lasts only until the
  server restarts, so with `:tailscale true` in config.edn the client runs it at
  each connect to the local server (`brygga.main/tailnet-on!`, T282). `snabb verify:tailnet`
  (make verify) fails when that endpoint does not answer.
- Shell: the client's blocks run config.edn's `:shell`, skal. A tab that names no
  shell, which is every tab the phone app, `rex new` and `rex api` make, runs the
  login shell, bash, since Rex ignores `$SHELL`; Home's
  desktop/build/home/rex-skal.bash_profile starts skal there, and leaves bash with
  a message when skal fails (T328). `snabb verify:shell` checks every way a tab opens
  on the hidden display; `snabb desktop/build/home/rex-skal-test.bb` checks the
  fallbacks.
- `make verify ONLY=rexmux` model-checks the stream, link and agent rules this client
  shares with rexmux. The engine runs in-process here, so the model's sidecar
  Crash and Restart never happen, and an engine exception still answers its request.
