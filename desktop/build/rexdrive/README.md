# rexdrive

EDN-driven terminal test runner using `rex do rexdrive.lua` on a throwaway Rex server.

```clojure
(require '[rexdrive :as rd])
(def srv (rd/server!))
(rd/report (rd/run! srv {:name "jobs" :cmd ["bash" "--norc"] :size [80 24]
                         :steps [[:raw] [:type "sleep 30"] [:key "enter"] [:fg "sleep"]
                                 [:key "ctrl+c"] [:fg "bash"]]}))
(rd/stop! srv)
```

## Scenario keys

- `:name` — session and golden file prefix
- `:cmd` — argv run directly (omit for login shell)
- `:shell :default` — run `:cmd` via login shell
- `:env`, `:clear-env` — env via `env(1)` / `env -i`
- `:cwd`, `:size [cols rows]` (default `[100 30]`), `:timeout` (default `10`s)
- `:golden` — dir of `<name>.<snap>.txt` for `:expect` (`REXDRIVE_UPDATE=1` rewrites)
- `:close-on-exit` — close block on process exit

## Steps

- `[:type text]`, `[:key spec]`, `[:keys [...]]`
- `[:screen s]`, `[:screen-re pat]`, `[:visible s]`, `[:no-screen s]`
- `[:fg name]`, `[:raw]`, `[:exit code]`, `[:closed]`
- `[:file path text]`, `[:settle ms]`, `[:snap name]`, `[:expect name]`, `[:resize cols rows]`

## API & test

- `rd/run-all!`, `rd/events!`, `rd/active-windows`, `rd/golden!`
- Self-test: `snabb test.bb`
