---
name: rexmux
description: "Drive Rex sessions/panes/brygga via rexctl, or e2e-test TUIs/shells (Tern, skal) in a throwaway Rex server (rex-sandbox) instead of wtype or sleeps."
---

# Rex panes with rexctl

`rexctl` wraps `rex` (sessions → tabs/windows → panes/blocks) and outputs JSON (`--edn` for EDN; `read` prints text; errors exit 1, usage exit 2; `rexctl --help` is authoritative). Never starts/stops Rex.

## Inspect & read
```bash
rexctl whoami                                        # in_rex, pane ($REX_BLOCK), session
rexctl ls [-s SESSION] [--all-servers]               # pane IDs (block:<uuid>), fg, at_prompt, status, focused, viewed
rexctl read block:... [--lines 400|--visible|--format html]
```
Outside Rex, name panes explicitly (`tab` needs `-s SESSION`). Full-screen TUIs only show `--visible`.

## Run & interact
```bash
rexctl exec --dir below --label tests -- make test   # new pane, waits, returns exit+output (use -- sh -c for shell syntax; --anchor outside Rex)
rexctl split block:... --dir right --cwd "$PWD" --label work
rexctl run block:... 'jj log -n 5' --wait            # refuses unless at_prompt; drop --wait for servers
rexctl wait block:... --match 'listening' --new --timeout 60000  # --new skips echoed command; also --prompt, --exit
rexctl send block:... 'literal text'                 # no Enter
rexctl keys block:... enter                          # enter, ctrl+c, escape, up, shift+tab
rexctl status block:...                              # OSC 7501 status (blocked/error/done/working/idle)
rexctl wait block:... --status done,idle,blocked,error --timeout 600000
rexctl snapshot | servers | -S HOST ls | mx [--grep X | CMD]
```
Read pane before typing into an agent (`blocked` needs user input; agents without OSC 7501 still show dialogs).
Raw API when `rexctl` lacks a verb: `rex skill show`, `rex api list`, `rex api describe`, `rex block inspect/call`, `rex events -s SESSION --json`.

## Safety & testing
- Only type into panes you created or the user named. `send`/`keys`/`run`/`close` refuse your own pane and any `focused`+`viewed` pane unless `--force` (user-requested only).
- Never pass `--focus` or run `mx` unless asked. Close only panes you created; never close sessions or kill/stop Rex (`rex server status`/`stop` ignore `REX_SERVER` and hit the real server; only `rex-restart` restarts it).
- Always run experiments/e2e tests in a throwaway server: `rex-sandbox run -- CMD` (sets `REX_SERVER` + `REX_SANDBOX_PANE`), `rex-sandbox start`/`stop`, or `desktop/build/rexmux/test/rexmux/testserver.clj`. Use `rexctl wait --match --new` / `--prompt`, never sleeps.
- If a create times out, check `rexctl ls` before retrying.
