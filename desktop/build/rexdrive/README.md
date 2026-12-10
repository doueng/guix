# rexdrive

Terminal tests as data, run inside Rex (T346). A scenario is an EDN map; one
`rex do rexdrive.lua` on a throwaway Rex server (rexmux's testserver, never
your own) makes a session, runs every step in Rex's Lua engine and returns
each step's result. Keys are Rex key events, turned into bytes by Rex's own
encoder as for the app; screens come from Rex's own terminal emulator; every
wait is a Rex event or a 10 ms in-process poll, never a fixed sleep.

```clojure
(require '[rexdrive :as rd])
(def srv (rd/server!))
(rd/report (rd/run! srv {:name "jobs" :cmd ["bash" "--norc"] :size [80 24]
                         :steps [[:raw] [:type "sleep 30"] [:key "enter"] [:fg "sleep"]
                                 [:key "ctrl+c"] [:fg "bash"]]}))
(rd/stop! srv)
```

## Scenario

| Key | Meaning |
| --- | --- |
| `:name` | names the session and the golden files |
| `:cmd` | argv, run directly; none starts the login shell, as a tab that names none |
| `:shell :default` | run `:cmd` through the login shell, as `rex new -- cmd` does |
| `:env`, `:clear-env` | environment through env(1) (`env -i` with `:clear-env`) |
| `:cwd`, `:size [cols rows]` | default 100 x 30 |
| `:golden` | directory of `<name>.<snap>.txt` files for `:expect` |
| `:close-on-exit` | the block closes when its program ends (default: stays) |
| `:timeout` | seconds per wait (default 10) |

## Steps

| Step | Does |
| --- | --- |
| `[:type "text"]` | writes text as typed |
| `[:key "ctrl+c"]`, `[:keys [...]]` | key events: `enter`, `escape`, `up`, `alt+space`, `shift+tab`, `f5` ... |
| `[:screen "s"]`, `[:screen-re "lua pattern"]` | until screen and scrollback have it |
| `[:visible "s"]` | until the visible screen has it |
| `[:no-screen "s"]` | fails if present now |
| `[:fg "name"]` | until the foreground program is name (argv0, no login dash): Rex's process_changed event |
| `[:raw]` | until the program reads keys raw (input_mode canonical off): a line editor is ready |
| `[:exit n]` | until the program exits, with code n |
| `[:closed]` | until the block is gone |
| `[:file path "text"]` | until the file holds exactly text, as after `:w` |
| `[:settle ms]` | until screen and cursor stay the same ms |
| `[:snap name]` | records the visible screen and cursor |
| `[:expect name]` | a golden as a wait: until screen and cursor equal `<golden>/<scenario>.<name>.txt`, still 30 ms later; records it when missing |
| `[:resize cols rows]` | resizes the terminal |

`REXDRIVE_UPDATE=1` rewrites goldens. Review a golden's diff as you would code.

## Beyond scenarios

- `rd/run-all!` runs scenarios N at a time, each in its own session.
- `rd/events!` records a session's events from the moment Rex reports the
  listener connected; `rd/active-windows` lists the tabs made active. It sees
  a tab active for no time at all, where sampling `session.view` every 10 ms
  missed most (tabkeys_e2e's T301 trace).
- `rd/golden!` compares snapshots with files.

## Users

- `snabb test.bb` here: each step passes and fails when it should.
- desktop/build/home/rex-skal-test.bb, desktop/build/varv/test/varv/tern_rex_e2e.clj,
  desktop/build/brygga/test/brygga/tabkeys_e2e.clj (events!), and in other
  repos skal's test/rex_session.clj, Tern's test/rex_screen.clj, snabb's
  test/rex_cli.clj (REXDRIVE names this src directory).

docs/rex-deeper.html explains the design and the numbers.
