# quint

Babashka wrapper for the `quint` CLI and TLC (`quint.core`, `quint.checks`).

## quint.core

| Call | Returns |
| --- | --- |
| `(quint/typecheck file)` | `{:ok? :errors [{:message :file :line :col}]}` |
| `(quint/test file {:main "m" :match "re"})` | `{:ok? :passed :failed :errors :traces {test trace}}` |
| `(quint/run file {:main :invariant :invariants :seed :max-samples :max-steps})` | `{:ok? :status :seed :trace}` |
| `(quint/verify file {:main :invariant :max-steps})` | `{:ok? :trace :out}` |
| `(quint/model-check file main {:invariants [..] :properties [..]})` | `[{:rule :kind :ok? :states :trace :out}]` |
| `(quint/repl file main)`, `(quint/repl-eval r "inc")`, `(quint/repl-stop r)` | `{:ok? :out}` per input |

Liveness counterexamples return `{:states [...] :loop i}`. `model-check` compiles to TLA+ on a private Apalache port and runs TLC directly per rule (rewriting `[]([P]_vars)` to `[][P]_vars`, which TLC requires).

## Commands

- `(quint.checks/-main dir & args)` — runs `dir/checks.edn` (`--quick` skips TLC, `--mc` runs only TLC)
- `snabb lsp/update.bb` — regenerate `modules/engstrand/packages/quint-language-server.scm` from `lsp/package-lock.json`
- `snabb lsp/test.bb` — test `quint-language-server` over stdio
- `snabb test` — run `test/quint/core_test.clj`

## Quint gotchas

- Write `next(s.field)`, not `next(s).field` (effect checker rejects it).
- No `ENABLED` in invariants, no `CHOOSE` (use `fold`).
