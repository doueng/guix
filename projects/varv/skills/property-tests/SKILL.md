---
name: property-tests
description: "Testing policy and property/DST/MBT/fuzz guide for all test and .qnt changes. Bans hand-written example or mocked unit tests outside 4 narrow categories, bans new with-redefs/Thread/sleep/source greps/unlinked .qnt specs, and defines the review checklist (promise, oracle, swarm generators, reach claims, replayable seeds, mutation proof)."
created-because: "T487: green property suites in varv let bugs through (unaimed generators, no reach claims); adapted from Antithesis's agent skills. Miss rates: v65, v86 (W952, W954), claims that missed at random. Gate inputs: v68, v71, v84, v85 (W948, W951, W974), checks that failed on outside state."
retire-when: "varv's property suites check reach claims and mutation results mechanically (a lint or wf gate), so a Worker no longer needs the checklist."
---

# Property tests that find bugs

Adapted from Antithesis's agent skills (https://github.com/antithesishq/antithesis-skills: research, feature-workload, review-inputs, mutation-testing) for this stack: test.check under snabb or bb, Zig, Quint with trace replay, and Bombadil. Use agentic-pbt to tune a generator in measured rounds; this skill decides what to test and how to judge it.

## 0. Policy: no hand-written example or mocked unit tests

**Do not write hand-written example unit tests or mocked orchestration tests.** Small in-process tests are allowed **only** for these 4 kinds:

1. **Machine-shrunk regression corpses** discovered by PBT, DST, Bombadil, or netem (kept beside the property/sim so they run first and forever).
2. **Physical / ABI / hardware / memory / safety contracts** that E2E cannot isolate (e.g., POSIX permissions, `/proc` PID-start identity, SQLite WAL rollback, process-group reaping, native VFS faults).
3. **Pure data tables** for diagnostics or messy external-world parsers/wire formats.
4. **In-process PBTs, DSTs, and differential oracles** (VOPR simulations, Quint MBT replay, test.check stateful models).

**Banned in all test diffs:**
- New `with-redefs` or mocks of internal code (except explicitly justified external-transport seams annotated `; test-hygiene: ok, <reason>`).
- `Thread/sleep` in tests (use deterministic virtual clocks, `step-pass!`, or event-driven waits).
- Source-file string/regex greps (e.g. grepping `.cljs`/`.clj` source text for identifiers or markup).
- Standalone unlinked `.qnt` specs: every `.qnt` under `verify/quint/` must be Malm-generated or mechanically linked to code via MBT trace replay / differential export and listed in `verify/quint/checks.edn`.

A green property shows only that nothing bad was observed. It does not show that the property would have noticed. Every rule below closes one way a property passes while the code is broken.

## 1. Start from a promise, not from the code

Write the promise in one sentence a user of the code would recognise ('each mailbox message is read once across resends and crashes'). Find promises in the docs and docstrings, the Quint spec, the bug history (`varv super` notes, `jj log` fix commits: each fixed bug is a promise that was broken once), and the boundaries where the code takes outside input.

Name the kind, because it decides the assertion:

- **Safety (always):** holds after every step. Check it after every step, not only at the end.
- **Liveness or reach (sometimes):** becomes true at least once: the queue drains, a retry succeeds. Section 4.
- **Never:** a path that must not run, such as a panic, a second request in flight, or a lost commit.

A property that recomputes the expected value with the code under test, or restates its branches, only restates the implementation. It passes on every bug that both copies share.

## 2. Pick an oracle that is not the code

In order of strength:

1. **Model (twin):** a small pure version that keeps only the state the promise is about. Apply each generated command to both and compare after every step. Prefer the Quint spec's transitions as the model when one exists, and replay its traces (brygga tabs_mbt.clj is the pattern).
2. **Differential:** another implementation (bb vs snabb, Neovim vs Tern, fzf, the reference vectors).
3. **Round trip:** parse then print, encode then decode, edit then undo.
4. **Metamorphic:** a related input gives a related output, such as a reordering that gives the same set or a superset that never gives fewer results.
5. **Invariant:** a property of the output alone. This is the weakest oracle, so pair it with one above when you can.

Under nondeterminism (timing, faults, retries), assert bounds, not exact values, and put each side of a bound in its own assertion so a failure says which side broke: observed >= acknowledged, observed <= attempted.

## 3. Generators that explore

Most weak suites fail here. The core rule is to randomise the policy per test case, not only the choices under one fixed policy. This is swarm testing (Groce et al., 2012).

- **Per-case action subset and weights.** Draw which commands are active and their weights for each case. With a fixed `gen/frequency` table, every case has the same macro shape, and paired actions (put/delete, open/close, press/release) keep the state near empty. A case with only puts lets the state grow; a case with only deletes exercises missing keys.

  ```clojure
  (def gen-commands
    (gen/let [active (gen/not-empty (gen/set (gen/elements (keys cmd-gens))))
              weights (gen/vector (gen/choose 1 10) (count active))
              n (gen/frequency [[3 (gen/choose 0 8)] [2 (gen/choose 9 60)] [1 (gen/choose 61 400)]])]
      (gen/vector (gen/frequency (mapv (fn [w a] [w (cmd-gens a)]) weights (vec active))) n)))
  ```
- **Run length spans orders of magnitude.** Short cases find shallow bugs and long ones reach accumulated state. `gen/vector` on the default size stays short, so draw the length.
- **Boundary menus, not ranges.** `(gen/choose 0 1000)` rarely lands on a boundary. Build a menu from the constants in the code: for a limit N, use {0, 1, N-1, N, N+1, the type max}, plus values from past fixes (roder's 199, 200 and 201 ms around its 200 ms tap line). Mix it with the wide range: `(gen/frequency [[3 menu] [1 wide]])`.
- **Inputs that are not all valid.** Vary per case how many are malformed, missing, duplicated or refer to something absent. Filter only on what the harness physically cannot do (no socket to send on). Do not filter on what you assume the code handles: deleting a missing key, closing twice, an empty commit.
- **Shape and content.** Cover empty collections, absent optional keys, nil, deep nesting, multi-byte, combining and invalid UTF-8, and sizes from 0 bytes to past a buffer or page size.
- **Start state.** Do not always start empty. Seed some cases with prior state, such as an existing journal, a half-written file or a populated repo.
- **Concurrency.** When the code has threads, processes or clients, draw how many (1, 2 or many) and how their steps interleave.
- **Keep generation inside the generator.** Never call `rand`, `rand-int`, `shuffle`, `random-uuid` or wall-clock time inside a property. Those values do not shrink and are not replayed by the seed. Draw them from a generator, or derive them from one (`gen/let [seed gen/large-integer*]`).
- **Avoid heavy `gen/such-that`.** When most draws are discarded, the generator is aiming at the wrong distribution. Construct valid values directly, or repair them as roder's gens/sequences.clj does.

When the input has no menu (a fixed vocabulary like {create, drop}), say so in a comment rather than inventing values.

## 4. Reach claims: show the interesting states happened

A passing safety property is only as good as the states it visited. For each risky state the property must reach (the precondition of the bug, not the bug itself), keep a sometimes-claim and fail the run when it never fired.

- In varv, `varv.props/check` takes `:reach #{:label ...}`. Mark a label from inside the property with `(props/reached! :label)` when the precondition holds; the run fails if a label never fired. Other repos can copy the 20 lines.
- Assert the precondition, never the violation: `sometimes(stale-read)` and `sometimes(served)` separately, never `sometimes(stale-read and served)` next to `always(not (stale-read and served))`, since that claim only fires when the system is broken.
- Prefer outcome markers ('retry succeeded after a failure') over path-entry markers ('entered retry').
- Quint: write each reach claim as an invariant that should fail. `quint run --invariant=not_reached` must find a trace; if it does not, the spec never gets there. Bombadil: use `eventually` and an explicit coverage counter for the same purpose.
- A claim that misses at random turns every Worker's check red, so measure it: run the generator and model alone (no system under test) for 1000 seeds at the gate's trial count, and count the runs that miss each label. Aim for at most 1 in 1000 and write the counts in verify.md. A label that fires in a share p of cases is missed by (1-p)^n of runs of n trials, so 12 trials need p of about 0.44 and 100 trials about 0.07. When it misses more, aim the generator (section 3), for example by building a fixed share of cases to reach that label, rather than adding trials or dropping the claim.

agentic-pbt measures branch coverage of a generator. A reach claim states the coverage you depend on, inside the test.

## 5. Seeds, shrinking and regressions

- Every failure prints the seed and the shrunk input, and a single variable replays it (`VARV_PROP_SEED`, `PROP_SEED`, `ZIG_SEED`). A failure that cannot be replayed is a flaky test.
- Shrinking works only through generator combinators. Model commands as data that a shrinker can delete from, such as `[:put k v]` vectors, not closures.
- When a shrunk case finds a bug, keep it as an example test beside the property (landing_property_test.clj keeps three), so it runs first and forever.
- Zig has no shrinker. Seed `std.Random.DefaultPrng` from an environment variable, print the seed on failure, and keep inputs as a data list so that a failing case can be cut down. For byte-level parsers, use `std.testing.fuzz` when the Zig toolchain supports it on aarch64; otherwise drive a small Zig entry point from test.check, which shrinks.

## 6. Prove the property can fail

Before trusting a new or changed property, plant one realistic bug that it targets: an off-by-one at a limit you named, a dropped event, a missed reset, a swapped branch. Run the property, check that it fails for the predicted reason with a small shrunk case, then revert. Record the planted bug, the seed and the shrunk case in verify.md.

When it survives, decide which is weak:

- **Generator:** it never reaches the precondition. Add a reach claim and aim the generator.
- **Oracle:** it reaches the precondition but asserts too little. Strengthen the comparison.
- **Property:** it cannot be falsified, so it is vacuous. Rewrite or drop it.

This is Antithesis's mutation testing on a laptop budget: one mutant per property, by hand, with its result written down.

## 7. Where it runs

- **Gate (the repo's check):** functional properties at trial counts that finish in seconds and still fire their reach claims.
- **What a gate may depend on:** this repo's tree and inputs pinned in it. A gate that reads another repo's live checkout, calls a public host, or asserts wall-clock latency goes red with no fault in the diff, because other Workers edit those checkouts and run builds beside yours. Pin a copy of the input, serve the host locally, and assert on a virtual clock or a count of steps. When only real time on real hardware shows the promise, make it a manual soak with its command named.
- **Manual or scheduled soaks:** 20 times the trials (`snabb test:props`, `PROPS_SCALE`), long Quint simulations, netem and live soaks. T436 keeps long soaks out of the gate. Name the soak command in the test's docstring so it is found.

## 8. Stack notes

- **test.check on snabb:** snabb's port has `gen/let`, `bind`, `frequency`, `sized`, `scale`, `resize`, `such-that`, `set`, `vector-distinct`, `large-integer*` and `double*`. It has no `recursive-gen` or `shuffle`: use `gen/let` over indices. `quick-check` returns `:seed`, `:fail` and `:shrunk`.
- **Model-based in Clojure:** generate a command vector (section 3). Run it on the model with `reductions` and on the system step by step, and compare after each step. Keep the model free of the system's code.
- **Quint:** invariants are always-claims and negated witnesses are reach claims. Replay `quint run --mbt` traces on the real program and compare state after each step. A spec that is never replayed against the code checks the design, not the code.
- **Bombadil:** LTL over screens. Pair each `always` with a reach property and keep the action weights varied.
- **Runtime asserts (Zig ReleaseSafe):** an assert is an always-claim that every test and day of use checks. Put asserts on internal invariants the tests cannot observe.

## Review checklist

Apply this to any diff that adds or changes **any test file or `.qnt` spec**. A finding fails review only when it is concrete (a file and line, and the rule violated or bug that the gap lets through) and when it applies to the code the diff touched.

0. **No low-ROI unit tests / mocks / unlinked specs:** every new or edited in-process test fits one of the 4 allowed kinds (Section 0); no hand-written example tests, no new `with-redefs`/internal mocks (unless an external-transport seam annotated `; test-hygiene: ok, <reason>`), no `Thread/sleep`, no source-file string greps, and no standalone unlinked `.qnt` specs.
1. **Promise:** the test states a promise users rely on, and it does not recompute the result with the code under test.
2. **Oracle:** the oracle is independent (model, differential, round trip, metamorphic) or a stated invariant, and it checks after every step where state evolves.
3. **Exploration:** the generators vary policy per case (action subset and weights, length across magnitudes), use boundary menus tied to the code's constants, and include invalid, empty and absent inputs. Any filter matches a physical constraint, not an assumption.
4. **Reach:** the states the promise is about are shown to occur (reach claims, or a coverage measure in verify.md), and verify.md gives each label's misses in 1000 seeds at the gate's trial count (at most 1).
5. **Replay:** randomness comes only from generators, a failure prints the seed and the shrunk input, and one variable replays it.
6. **Can fail:** verify.md shows a planted realistic bug caught with a small shrunk case, or the reason no plant is possible.
7. **Placement:** functional properties run in the gate within seconds, and long soaks stay manual with their command named. No gate reads another repo's live checkout, calls a public host or asserts wall-clock latency.
