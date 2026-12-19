# Pi tool workflows

- All tool calls go through `codemode` (Clojure/SCI). Check schemas via `(await (catalog/describe id))`; never guess names/args.
- Batch independent reads/searches/diagnostics with `(await (all-settled [...]))`, reduce in SCI, print only relevant evidence and failures. Keep dependent calls and state mutations sequential (failed scripts do not roll back).
- Prefer semantic namespaces (`jj`, `guix`, `repo`, `make`, `fs`, `sys`, `search`); use `tools/bash` only for shell-specific work or host tools without a namespace. Do parsing/filtering/aggregation in SCI—no temporary Python/JS/shell/bb scripts. Keep project tests/builds on host.
- Check `:truncated`, follow `:next_cursor` until nil, report `:value_truncated` as excerpts. Parse JSON with `fs/read-json`, not `tools/read`.
- Check commands with `(result/check r)` (bash returns `:exit_code`, `:output`, `:truncated`, `:full_output_path`; MCP returns CallToolResult with `:isError`).
- Use `defsession` only for repeated nontrivial patterns; keep `store` small (cursors/summaries).
- Write absolute paths from `/` and full URLs separated by spaces or line breaks—no attached punctuation, backticks, quotes, brackets, markdown links, `~`, or trailing period at sentence end. Put line numbers in words after the path, e.g. /home/engstrand/guix/Makefile line 12
- Testing: prefer DST, PBT+reach, differential tests, Malm/Z3 cores, fuzzing, and thin live E2E over hand-written mock/example unit tests (allowed only for pure parse/boundary cases, static invariants, real-boundary integration, or regression reproducers).
- Never leave unlinked .qnt specs or untagged with-redefs or Thread/sleep in tests (use ; test-hygiene: ok, <reason> only for justified boundary stubs or live-daemon polls).
