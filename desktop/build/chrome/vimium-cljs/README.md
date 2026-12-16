# vimium-cljs

Vimium keyboard navigation in ClojureScript (Chrome MV3). Full guide: `docs/guide.html`.

```sh
snabb build           # npm ci + shadow-cljs release -> ext/js + headless load check
npm run check-load    # manifest + headless Chrome load check
npm test              # cljs.test on node
npm run e2e           # headless flatpak Chrome e2e
npm run bombadil      # property run over fixtures
snabb test            # unit + release build + no-eval + load/guide checks
snabb e2e             # all e2e suites
snabb backdrop        # headed Chrome backdrop check in test-display
```

Layout: `src/vimium_cljs/{keys,commands,config,hints,exclusions,rank,dispatch,vomnibar}.cljs` (pure), `bg/` (service worker), `content/` (content scripts), `ui/` (Vomnibar/help/offscreen), `panel/` (tab side panel), `ext/` (unpacked extension).

Config lives in `src/vimium_cljs/config.cljs`; reload with `ext-reload vimium-cljs`.
Incognito uses `"incognito": "split"` and requires a one-time Allow in Incognito toggle at `chrome://extensions/?id=ceeiidnmpnfgpgccdchgcladeoldljem`.

Logic ported from [Vimium](https://github.com/philc/vimium) (MIT, Copyright (c) 2010 Phil Crosby, Ilya Sukhar; `ext/LICENSE.vimium.txt`). Docs/Sheets catcher mode follows [SheetKeys](https://github.com/philc/sheetkeys) (MIT, Copyright (c) Phil Crosby).
