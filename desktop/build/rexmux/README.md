# rexmux

In-process command engine for brygga (`src/rexmux/`, `rexmux.engine`): command registry (`rex api list --json`, `leader.edn`, local commands, extensions), `mx` keymap layer, M-x, and OSC 7501 agent state.

## Protocol

Exchanges EDN maps with `:op` and `:seq` as in-process calls (`src/rexmux/proto.clj`). Each request `:id` gets one `:reply`.

## Checks

| Command | Runs |
| --- | --- |
| `make test ONLY=rexmux` | `snabb test` (unit/property) + `snabb verify:quint` (typecheck, `quint test`, seeded `quint run`) |
| `make verify ONLY=rexmux` | `snabb verify:quint-mc` (TLC) + `snabb test:live` (throwaway Rex server) |
