---
name: explain
description: Explain a tool, system or idea from the ground up in plain English as a Tufte-style HTML page. Use when asked how X works, what X really is, or for a bottom-up guide.
---

# Explain from the ground up

Model: `/home/engstrand/guix/docs/guix-explained.html`.

## Plan
1. **Bottom**: start Step 1 from one fact the reader already knows.
2. **Order**: 8–16 steps, each using only concepts from earlier steps (no subheadings inside a step).
3. **Running example**: use the user's actual machine/repo/bug. Run read-only commands now and quote real output; date volatile numbers; verify unrunnable facts in source and cite it.

## Style
- Short sentences, plain words ("folder", not "directory hierarchy").
- **Define on first use**: bold each new term at definition, after showing the problem it solves; never use it earlier, including headings.
- Close every step with a single `So:` takeaway sentence; the `So:` lines alone must tell the story.
- Cut history, option lists, edge cases, hedges. Put useful asides in numbered sidenotes; glosses/captions in unnumbered margin notes.
- End with one summary picture/paragraph mapping back to the user's setup.

## Tufte HTML (`assets/tufte.html`)
Copy `assets/tufte.html` and keep its `<style>` unchanged (self-contained, no network/JS; embedded Newsreader + Source Serif 4 WOFF2).
- Palette (for SVG attributes, where CSS vars don't work): paper `#fff1e5`, text `#33302e`, muted `#66605c`, teal `#0d7680`, claret accent `#990f3d`, hairline `#ccc1b7`.
- Data-ink only: no shadows, gradients, icons, legends, or decorative borders. Use small multiples for change; light tables (header rule, right-aligned numbers).
- SVGs: `viewBox` ~360 wide, text ≥ 12, direct labels on marks, quote all attribute values (`stroke-width="2"`). For flows with three or more moving parts, use a short build-up series (small multiples where each diagram redraws the previous one and adds a single piece) instead of one dense all-at-once diagram.
- Output path: `/home/engstrand/guix/docs/NAME-explained.html` for permanent evergreen explainers (keep under 200 KB, use `<link rel="stylesheet" href="assets/tufte-fonts.css">` instead of embedding fonts, and run `snabb desktop/build/docs/index.bb`); use `/tmp/varv-<thread>-NAME.html` or workflow `evidence/` for one-off answers, audits, or scratch explorations (both appear in phone/Tern Docs).
- Required `<meta>` tags on every committed doc: `description`, `varv-doc` (thread id or `"guix"`), `doc-kind` (`explainer` | `guide` | `design` | `widget`), and `doc-status` (`evergreen` | `living` | `draft` | `shipped`). Report the full path.
- Interactive dual-way docs (`doc-kind="widget"` or interactive explainers) served by `varv.web` receive an injected `window.varv` bridge inside their opaque-origin sandboxed iframe: `varv.ready`, `varv.state.get/set/subscribe` (1 MiB persisted JSON shared with the agent's `(doc-state path)` / `(doc-set-state! path v)`), `varv.send(...)` (owner-gated action push back into the agent transcript), and `varv.download(filename, content, mime)` (owner-gated export).

## Optional Critique mode

When the user asks to critique the architecture as well as explain it, write the explanation first, then audit the real code (using the explanation only as a map; spawn an independent cross-model critic when warranted) across whichever lenses apply: **Abstraction Fit**, **Data Model**, **Boundary Discipline**, **Evolution Readiness**, and **Complexity vs. Value**. Report only architectural findings graded `structural` | `concern` | `observation` with concrete code evidence and impact — skip line-level style nits, and treat an empty critique as a valid outcome when the design is sound.

## Self-review
Verify before finishing: (1) Step 1 starts from known ground; (2) no bold term appears before definition (check headings); (3) `So:` lines alone tell the story; (4) commands were run here with real output; (5) every sentence reads in one pass; (6) no filler/chartjunk, asides only in sidenotes; (7) screenshot at 390px and 1280px — notes inline on phone, margin on laptop, no overflow, intact SVGs.
