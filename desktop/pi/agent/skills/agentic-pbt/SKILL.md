---
name: agentic-pbt
description: Optimize test.check generators in rounds with desktop/build/pbt (coverage, bug hunting, adding suites, replaying Quint traces). Not for writing or changing properties.
---

# Agentic generator optimisation

Run from `desktop/build/pbt` (background: `/home/engstrand/guix/docs/agentic-pbt.html`):

```bash
cd desktop/build/pbt
snabb list                                          # suites in suites.edn
snabb measure SUITE                                 # coverage, behaviour, failures, never-reached arms
snabb try SUITE --note "why" --tokens N --minutes M # judge change, record in ledger (needs jj)
snabb ledger SUITE                                  # round history
snabb mbt SUITE                                     # replay quint run --mbt traces
```

## Hard rule

Edit ONLY the suite's `:generators` file (`suites.edn`). Never edit `:properties`, `suites.edn`, the harness, or the code under test. `snabb try` rejects changes outside `:generators` since `--base` (default `@-`) or property drift; `make lint` (`snabb guard`) enforces generator/property separation.

## Loop

1. Read the suite in `suites.edn`, its property file (`check`, `observe`), and any Quint spec (`-mbt`).
2. Run `snabb measure SUITE`. If it fails, jump to step 6.
3. Inspect never-reached arms, rare/zero labels, and missing transitions. Prefer transition/label gaps over raw branch coverage on concurrent code.
4. Edit the generator for one gap (valid by construction, not filtered).
5. Judge: `snabb try SUITE --note "<gap>" --tokens N --minutes M`. Accepts (exit 0) iff coverage or transitions rise (or a new failure appears), none of coverage/transitions/3-grams fall, no label is lost, and best-of-2 time ≤ 1.25x + 20 ms. On reject (exit 3), `jj restore <file>` and try another gap.
6. Failures shrink into `regressions/SUITE.edn` (replayed first by `snabb replay SUITE`). Triage as real bug (quote broken rule), test bug, intended, or environment. Do not fix SUT or properties; report it.
7. Stop at round budget or after 2 consecutive rejects. Commit (`jj commit -m '[T..] pbt: SUITE round N: ...'`) and report ledger, failures, verdicts. Call out reward hacking if a rising metric tests nothing new.

## Adding a suite (human-owned / reviewed)

Put generators in `<component>/test/<ns>/gens/<name>.clj`; keep `deftest`, `check` (`input -> problems`), and `observe` (`input -> {:steps [{:state :action}] :labels #{}}`) in the test file. Register in `suites.edn` (with `:mbt {:file :main :replay}` for Quint MBT) and run `snabb baseline SUITE`.
