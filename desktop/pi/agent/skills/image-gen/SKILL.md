---
name: image-gen
description: "Generate, edit, inpaint and vary images via varv.image (ChatGPT subscription). Use for illustrations, icons, mockups or photo edits; not screenshots (shot) or inline SVGs."
---

# Images with varv.image

Uses Codex Responses API `image_generation` under Pi's `openai-codex` login (ChatGPT quota; 20–40 s/image, batches of 3).

## Usage

Worker REPL:
```clojure
(image! "A watercolor lighthouse at dusk" :thread "T12" :quality "low")
(image! "Add a full moon" :images ["/<dir>/01.png"] :thread "T12")
(image! "Replace the sky only" :images ["/<dir>/01.png"] :mask "/<dir>/mask.png")
((requiring-resolve 'varv.image/variations!) "/<dir>/01.png" :n 3 :prompt "warmer light")
((requiring-resolve 'varv.image/spend))
```
CLI: `varv image --quality low --thread T12 a watercolor lighthouse` (`varv image --help`).

Options: `:n` (1), `:size` (`auto` `1024x1024` `1536x1024` `1024x1536`), `:quality` (`low`/`medium`/`high`/`auto`, default `medium`), `:format` (`png`/`jpeg`/`webp`), `:background` (`auto`/`opaque`/`transparent`), `:images`, `:mask` (PNG matching source dimensions; transparent pixels = edit hint, not strict stencil — state preservation in prompt and verify with `look`), `:thread`, `:confirmed`.

Output: `{:dir :images :gallery :org :estimate-usd}` (+ `:errors`) under `~/Pictures/varv-images/DATE/TIME-slug/` (`VARV_IMAGE_DIR`), with `01.png`, `01.edn` (`:actual-size` is authoritative), `gallery.html`, `index.org`.

## Display & verification
- Pass `:thread` for phone Docs list; `view /<dir>/gallery.html` on desktop; include full PNG paths in replies (Emacs `M-x eng/varv-images` renders Kitty graphics inline; `M-x eng/varv-image-resend` redraws).
- Inspect results with `look` before reporting.

## Cost & guardrails
- API-equivalent estimate: low `$0.011`, medium `$0.042`, high/auto `$0.167` (1.5x wide/tall). Start with 1 image at `low`/`medium`; use `high` only for finals.
- Batches > `$0.50` or > 4 images throw `:needs-confirmation` → `super-ask!` with count/quality/estimate; pass `:confirmed true` only after approval.
- Router delegates image work to a Worker. Tests (`~/guix/projects/varv/test/varv/image_test.clj`) use `:provider` stub — never call live API in tests.
