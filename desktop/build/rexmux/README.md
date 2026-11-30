# rexmux

The sidecar of the [Rex](https://rex.superlogical.com) client ghostty-rex
(desktop/build/ghostty-rex/README.md), which runs it in-process (T194 design:
docs/rex-client-design.html; T207 build). The rexmux window, a Rust client,
was removed with Herdr in T236; ghostty-rex is the only terminal multiplexer.

- **Sidecar** (Babashka, `sidecar/rexmux/`): the command registry (generated
  from Rex's `rex api list --json`, leader.edn entries with `:rex`, local
  commands, extensions), the `mx` keymap layer, M-x, agent status from OSC
  7501, and workflows. Nothing per key goes through it.

## Protocol (sidecar)

One EDN map per line, each with `:op` and `:seq`. Each direction numbers its
messages from 1; the receiver drops repeats and reports gaps. A request's
`:id` gets exactly one `:reply`. See `sidecar/rexmux/proto.clj`.

## Checks

| Command | What |
| --- | --- |
| `make test ONLY=rexmux` | sidecar unit and property tests (in `make lint`) |
| `make test ONLY=rexmux` | `bb verify:quint`: typecheck, `quint test` and a fixed-seed `quint run` of each model in `verify/quint/rexmux.qnt` (link, streams, agents, connect) |
| `make verify ONLY=rexmux` | `bb verify:quint-mc`: TLC over every state of each model, safety and liveness, one rule per run (`verify/quint/checks.edn`; desktop/build/quint/README.md) |
| `make verify ONLY=rexmux` | live tests on a throwaway Rex server (private socket) |

Tests never touch your Rex at /run/user/UID/rex: `test/rexmux/testserver.clj`
starts its own server with `--listen` on a temp socket and `--restore=false`.
