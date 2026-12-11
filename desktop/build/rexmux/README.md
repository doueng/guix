# rexmux

The command engine of the [Rex](https://rex.superlogical.com) client brygga
(desktop/build/brygga/README.md), a library brygga runs in-process (T194
design: docs/rex-client-design.html; T207 build). It began as the bb sidecar
process of the rexmux window, a Rust client removed with Herdr in T236; it has
no process, service or launcher of its own, and brygga is the only terminal
multiplexer.

- **Engine** (Babashka, `src/rexmux/`, `rexmux.engine`): the command registry (generated
  from Rex's `rex api list --json`, leader.edn entries with `:rex`, local
  commands, extensions), the `mx` keymap layer, M-x, agent status from OSC
  7501, and workflows. Nothing per key goes through it.

## Protocol

brygga and the engine pass EDN maps as function calls, each with `:op` and
`:seq`. Each direction numbers its
messages from 1; the receiver drops repeats and reports gaps. A request's
`:id` gets exactly one `:reply`. See `src/rexmux/proto.clj`.

## Checks

| Command | What |
| --- | --- |
| `make test ONLY=rexmux` | engine unit and property tests (in `make lint`) |
| `make test ONLY=rexmux` | `snabb verify:quint`: typecheck, `quint test` and a fixed-seed `quint run` of each model in `verify/quint/rexmux.qnt` (link, streams, agents, connect) |
| `make verify ONLY=rexmux` | `snabb verify:quint-mc`: TLC over every state of each model, safety and liveness, one rule per run (`verify/quint/checks.edn`; desktop/build/quint/README.md) |
| `make verify ONLY=rexmux` | `snabb test:live`: the engine, in-process as brygga runs it, on a throwaway Rex server (private socket) |

Tests never touch your Rex at /run/user/UID/rex: `test/rexmux/testserver.clj`
starts its own server with `--listen` on a temp socket and `--restore=false`.
