# vimium-cljs

Vimium keyboard navigation in ClojureScript (Chrome MV3). Full guide: `docs/guide.html`.

```sh
snabb build           # shadow-cljs release (via guix shell) -> ext/js + load check
snabb test            # unit tests + release build + no-eval + load/guide checks
snabb e2e             # headless flatpak Chrome e2e suites
snabb bombadil        # Bombadil property run over fixtures
snabb backdrop        # headed Chrome backdrop check in test-display
snabb perf            # performance benchmarks
```

`ext/js/` is gitignored; run `snabb build` (or `ext-reload vimium-cljs`) to build and load into Chrome.

Layout: `src/vimium_cljs/{keys,commands,config,hints,exclusions,rank,dispatch,scroller,vomnibar}.cljs` (pure), `bg/` (service worker), `content/` (content scripts), `ui/` (Vomnibar/help/offscreen), `panel/` (tab side panel), `ext/` (unpacked extension).

Config lives in `src/vimium_cljs/config.cljs`. Incognito uses `"incognito": "split"` and requires a one-time Allow in Incognito toggle at `chrome://extensions/?id=ceeiidnmpnfgpgccdchgcladeoldljem`.

Logic ported from [Vimium](https://github.com/philc/vimium) (MIT, `ext/LICENSE.vimium.txt`); Docs/Sheets catcher follows [SheetKeys](https://github.com/philc/sheetkeys) (MIT).
