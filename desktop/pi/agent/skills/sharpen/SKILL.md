---
name: sharpen
description: "Make a task or Worker brief deeper rather than bigger, then rewrite the prompt. Use when asked to sharpen a prompt before dispatching non-trivial work."
disable-model-invocation: true
---

# Sharpen

Make this task deeper, not bigger. Before rewriting the prompt or `varv` Worker brief, answer four questions concisely:

1. **Top-pro move:** What would a top specialist in this field do here that the current prompt does not ask for?
2. **Rawest source:** What is the rawest primary material to start from (live traces, specs, protocol dumps, source files, measurements) instead of digested summaries?
3. **Methods and tools:** Which concrete verification methods and tools belong here (Quint/TLC, Malm/Z3, DST, PBT+reach, `obs`, `kaj ctl`, `nested_segel`, `eval:replay`)?
4. **External oracle:** What, other than the agent or the user's gut feel, proves the result is right?

Then rewrite the prompt to ask for exactly that.

Have the rewritten prompt instruct the agent to prototype any design choice an experiment can settle and recommend an option from what it observed. Leave product or preference choices that no experiment can settle for the user to decide.
