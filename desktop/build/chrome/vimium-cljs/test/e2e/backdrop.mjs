// The Vomnibar draws no white outside its box, from the first frame on (T179).
// Headed Chrome in a test display (desktop/bin/test-display): for each color scheme (light, dark, forced dark) and
// page (light, dark, dark with color-scheme: dark, light dark, one that styles every iframe white), it opens the
// Vomnibar by every route (o O T b keys, the vomnibar, vomnibar-new-tab and vomnibar-tabs commands; the popup on a
// chrome:// page; the new tab page) and grabs the screen with grim as fast as it can for the first ~800 ms.
// A pixel fails when it is white, was clearly darker before the Vomnibar opened, and lies in the frame but outside
// the box and its shadow (anywhere, for the popup and the new tab page).
// node test/e2e/backdrop.mjs [OUT-DIR]   (OUT-DIR keeps the failing shots as PPM)
import { execFileSync, spawn, spawnSync } from 'node:child_process';
import { mkdirSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { deflateSync } from 'node:zlib';
import { launch, sleep, evaluate, workerSession } from '../lib/chrome.mjs';
import { startServer } from '../lib/server.mjs';

const [W, H] = [1280, 800];
if (!process.env.TEST_DISPLAY) {
  const r = spawnSync('test-display', ['--size', `${W}x${H}`, '--', process.execPath, import.meta.filename, ...process.argv.slice(2)], { stdio: 'inherit' });
  process.exit(r.status ?? 1);
}
const out = process.argv[2] || null;
if (out) mkdirSync(out, { recursive: true });
const run = (cmd, ...a) => execFileSync(cmd, a, { maxBuffer: 64 << 20 });
// Each wtype adds a virtual keyboard and removes it on exit; with none left Chrome loses focus, so one wtype that
// sleeps keeps the seat's keyboard for the run (as in scripts/gdocs-live.mjs).
const keeper = spawn('wtype', ['-s', '3600000', '-k', 'Shift_L'], { stdio: 'ignore' });

function grab() {
  const buf = run('grim', '-t', 'ppm', '-');
  let i = 0;
  const tok = () => { while (/\s/.test(String.fromCharCode(buf[i]))) i++; const s = i; while (!/\s/.test(String.fromCharCode(buf[i]))) i++; return buf.toString('latin1', s, i); };
  if (tok() !== 'P6') throw new Error('grim: not a P6 ppm');
  const w = +tok(), h = +tok(); tok(); i++;
  return { w, h, px: buf.subarray(i), raw: buf };
}
// A PPM grab as PNG, so the failing shots open anywhere.
function png(img) {
  const crcT = Array.from({ length: 256 }, (_, n) => { let c = n; for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1; return c >>> 0; });
  const crc = (b) => { let c = ~0; for (const x of b) c = crcT[(c ^ x) & 255] ^ (c >>> 8); return (~c) >>> 0; };
  const chunk = (type, data) => { const l = Buffer.alloc(4); l.writeUInt32BE(data.length); const td = Buffer.concat([Buffer.from(type), data]); const c = Buffer.alloc(4); c.writeUInt32BE(crc(td)); return Buffer.concat([l, td, c]); };
  const rows = Buffer.alloc((img.w * 3 + 1) * img.h);
  for (let y = 0; y < img.h; y++) img.px.copy(rows, y * (img.w * 3 + 1) + 1, y * img.w * 3, (y + 1) * img.w * 3);
  const ihdr = Buffer.alloc(13); ihdr.writeUInt32BE(img.w, 0); ihdr.writeUInt32BE(img.h, 4); ihdr[8] = 8; ihdr[9] = 2;
  return Buffer.concat([Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]), chunk('IHDR', ihdr), chunk('IDAT', deflateSync(rows)), chunk('IEND', Buffer.alloc(0))]);
}
const WHITE = 247;
// Was the pixel clearly darker before? Near-white that turns white (a page's hover highlight leaving) is no backdrop.
const darker = (img, x, y) => { const o = (y * img.w + x) * 3, p = img.px; return Math.min(p[o], p[o + 1], p[o + 2]) < 230; };
const white = (img, x, y) => { const o = (y * img.w + x) * 3, p = img.px; return p[o] >= WHITE && p[o + 1] >= WHITE && p[o + 2] >= WHITE; };
// White pixels in IMG that were clearly darker in BASE, inside rectangle AREA (else the whole grab) and outside
// rectangle SKIP; returns the count and a bounding box.
function newWhite(img, base, { area, skip } = {}) {
  let n = 0, box = null;
  const a = area || { x0: 0, y0: 0, x1: img.w, y1: img.h };
  for (let y = Math.max(0, a.y0); y < Math.min(img.h, a.y1); y++) for (let x = Math.max(0, a.x0); x < Math.min(img.w, a.x1); x++) {
    if (skip && x >= skip.x0 && x < skip.x1 && y >= skip.y0 && y < skip.y1) continue;
    if (white(img, x, y) && darker(base, x, y)) {
      n++;
      box = box ? { x0: Math.min(box.x0, x), y0: Math.min(box.y0, y), x1: Math.max(box.x1, x), y1: Math.max(box.y1, y) } : { x0: x, y0: y, x1: x, y1: y };
    }
  }
  return { n, box };
}
// Up to MS of screen grabs, as fast as grim goes.
async function burst(ms = 800) {
  const shots = [], t0 = Date.now();
  while (Date.now() - t0 < ms) shots.push({ t: Date.now() - t0, img: grab() });
  return shots;
}

const schemes = {
  light: ['--blink-settings=preferredColorScheme=1'],
  dark: ['--blink-settings=preferredColorScheme=0'],
  forced: ['--blink-settings=preferredColorScheme=0', '--enable-features=WebContentsForceDark'],
  // Dark, in an incognito window (split mode: its own worker, so keys only), and its new tab page by Ctrl+T.
  incognito: ['--blink-settings=preferredColorScheme=0'],
};
let pageRe = null;
// PAGES=name=url,... checks those pages instead: real sites, or /fixture.html from test/fixtures.
const pages = process.env.PAGES ? Object.fromEntries(process.env.PAGES.split(',').map((p) => p.split(/=(.*)/s).slice(0, 2))) : {
  light: 'bg=%23dcdcdc',
  dark: 'bg=%23111',
  'scheme-dark': 'bg=%23111&scheme=dark',
  'scheme-light-dark': 'bg=Canvas&scheme=light%20dark',
  iframes: 'bg=%23111&iframes=1',
  // As GitHub does: a color-scheme meta, which also sets what color-scheme: normal means in this page.
  'meta-light-dark': 'bg=Canvas&meta=light%20dark',
  'meta-dark': 'bg=%23111&meta=dark',
};
const routes = ['o', 'O', 'T', 'b', 'cmd:omni', 'cmd:new-tab', 'cmd:tabs'];
const only = process.env.ONLY ? new RegExp(process.env.ONLY) : null;
const MAX = 150;
const failures = [], results = [];

const { server, port } = await startServer(async () => null);
try {
  for (const [scheme, flags] of Object.entries(schemes)) {
    if (process.env.SCHEMES && !process.env.SCHEMES.split(',').includes(scheme)) continue;
    const b = await launch({ headed: true, gpu: !process.env.NO_GPU, width: W, height: H, flags });
    try {
      let w = await workerSession(b.cdp, b.extensionId);
      if (scheme === 'incognito') {
        if (process.env.PAGES) continue;
        if (process.env.DEBUG) console.log('enabling incognito');
        await Promise.race([b.cdp('Extensions.loadUnpacked', { path: join(import.meta.dirname, '../../ext'), enableInIncognito: true }), sleep(10000).then(() => { throw new Error('loadUnpacked enableInIncognito hung'); })]);
        // The worker from before the reload may still be listed, without chrome.
        for (let i = 0; i < 50; i++) {
          w = await workerSession(b.cdp, b.extensionId);
          const live = evaluate(b.cdp, w, 'typeof chrome?.windows === "object"').catch(() => false);
          if (await Promise.race([live, sleep(1000).then(() => false)])) break;
          await sleep(200);
        }
        if (process.env.DEBUG) console.log('incognito worker ready');
        // One full-screen incognito window: open it, then close the normal one.
        await evaluate(b.cdp, w, `chrome.windows.getAll().then(async (ws) => { await chrome.windows.create({ incognito: true, url: 'about:blank' }); for (const x of ws) await chrome.windows.remove(x.id); return true; })`);
        await sleep(1500);
        if (process.env.DEBUG) console.log('incognito window', (await b.cdp('Target.getTargets')).targetInfos.filter((t) => t.type === 'page').map((t) => t.url));
      }
      const active = `chrome.tabs.query({ active: true, lastFocusedWindow: true }).then(([t]) => t)`;
      // In incognito the normal worker can't see the tab, so navigate the page target itself.
      const go = scheme === 'incognito'
        ? async (url) => { const { targetInfos } = await b.cdp('Target.getTargets'); const t = targetInfos.filter((t) => t.type === 'page' && !/^chrome-extension:/.test(t.url)).pop();
            await b.cdp('Page.navigate', { url }, (await b.cdp('Target.attachToTarget', { targetId: t.targetId, flatten: true })).sessionId); }
        : (url) => evaluate(b.cdp, w, `${active}.then((t) => chrome.tabs.update(t.id, { url: ${JSON.stringify(url)} })).then(() => true)`);
      const target = async (re) => {
        const { targetInfos } = await b.cdp('Target.getTargets');
        const t = targetInfos.filter((t) => (t.type === 'page' || t.type === 'iframe') && re.test(t.url)).pop();
        if (!t) throw new Error(`no target ${re}`);
        return (await b.cdp('Target.attachToTarget', { targetId: t.targetId, flatten: true })).sessionId;
      };
      const check = async (name, open, region, close, opened = async () => region().then(() => true)) => {
        if (only && !only.test(name)) return;
        const base = grab();
        await open();
        const shots = await burst();
        const skip = await region().catch((e) => { if (process.env.DEBUG) console.log(name, e); return null; }) || undefined;
        const shown = await opened().catch(() => false);
        if (out && process.env.SHOTS) writeFileSync(join(out, name.replace(/[^\w.-]+/g, '_') + '-last.png'), png(shots.at(-1).img));
        let worst = { n: 0 };
        for (const s of shots) {
          const r = newWhite(s.img, base, skip);
          if (r.n > worst.n) worst = { ...r, t: s.t, img: s.img };
        }
        const ok = shown && worst.n <= MAX;
        results.push({ name, ok, white: worst.n, at: worst.t, box: worst.box, shots: shots.length });
        console.log(`${ok ? 'ok  ' : 'FAIL'} ${name}: ${shown ? '' : 'NOT OPENED, '}${worst.n} new white px${worst.n ? ` at ${worst.t} ms in ${JSON.stringify(worst.box)}` : ''} (${shots.length} shots)`);
        if (!ok) {
          failures.push(name);
          if (out) { const f = join(out, name.replace(/[^\w.-]+/g, '_')); writeFileSync(f + '.png', png(worst.img || shots.at(-1).img)); writeFileSync(f + '-before.png', png(base)); }
        }
        await close();
        await sleep(400);
      };
      // The frame and the box in screen pixels, the box grown by its shadow; the page's viewport sits at the bottom of the full-screen window.
      const frameBox = async () => {
        const ps = await target(pageRe);
        const vh = await evaluate(b.cdp, ps, 'innerHeight');
        const fs = await target(/ui\.html#vomnibar/);
        const r = await evaluate(b.cdp, fs, `(() => { const r = document.getElementById('vomnibar').getBoundingClientRect(); return [r.left, r.top, r.right, r.bottom, innerWidth]; })()`);
        const vw = await evaluate(b.cdp, ps, 'innerWidth');
        const fx = (vw - r[4]) / 2, fy = 54, oy = H - vh, g = 40;
        // AREA is the frame (600 px tall, as content/ui.cljs sizes it); SKIP the box and its shadow.
        return { area: { x0: Math.floor(fx), y0: oy + fy, x1: Math.ceil(fx + r[4]), y1: oy + fy + 600 },
          skip: { x0: Math.floor(fx + r[0] - g), y0: Math.floor(oy + fy + r[1] - g), x1: Math.ceil(fx + r[2] + g), y1: Math.ceil(oy + fy + r[3] + g) } };
      };
      const escape = async () => { run('wtype', '-k', 'Escape'); await sleep(300); };

      for (const [page, query] of Object.entries(pages)) {
        const url = /^https?:/.test(query) ? query : query.startsWith('/') ? `http://127.0.0.1:${port}${query}` : `http://127.0.0.1:${port}/backdrop.html?${query}`;
        pageRe = new RegExp('^' + url.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'));
        await go(url);
        await sleep(/^https?:/.test(query) ? 4000 : 900);
        if (scheme === 'incognito' && !/^(dark|meta-light-dark|scheme-dark)$/.test(page)) continue;
        for (const route of routes) {
          if (scheme === 'incognito' && route.startsWith('cmd:')) continue;
          // Headless sway has no pointer device: a trusted click through CDP gives the page focus.
          const ps = await target(pageRe);
          await b.cdp('Page.bringToFront', {}, ps);
          for (const type of ['mousePressed', 'mouseReleased']) await b.cdp('Input.dispatchMouseEvent', { type, x: W / 2, y: 400, button: 'left', clickCount: 1 }, ps);
          await sleep(250);
          const open = route.startsWith('cmd:')
            ? () => { const m = route.slice(4); return evaluate(b.cdp, w, `${active}.then((t) => vimiumCljsVomnibarCommand(t, ${JSON.stringify(m === 'new-tab' ? 'omni' : m)}, ${m === 'new-tab'}))`); }
            : async () => run('wtype', route);
          await check(`${scheme}/${page}/${route}`, open, frameBox, escape);
        }
      }
      // Pages the content script can't reach: the popup window (light schemes draw it white on purpose) and the new tab page.
      if (scheme === 'incognito') {
        const tabs = async () => (await b.cdp('Target.getTargets')).targetInfos.filter((t) => t.type === 'page');
        await check(`${scheme}/newtab`, async () => run('wtype', '-M', 'ctrl', 't', '-m', 'ctrl'), async () => null,
          async () => { run('wtype', '-M', 'ctrl', 'w', '-m', 'ctrl'); await sleep(300); },
          async () => (await tabs()).some((t) => /ui\.html\?newtab/.test(t.url)));
      } else if (scheme !== 'light') {
        await go('chrome://version'); await sleep(900);
        for (const m of ['omni', 'tabs', 'new-tab'])
          await check(`${scheme}/chrome-version/popup-${m}`,
            () => evaluate(b.cdp, w, `${active}.then((t) => vimiumCljsVomnibarCommand(t, ${JSON.stringify(m === 'new-tab' ? 'omni' : m)}, ${m === 'new-tab'}))`),
            async () => null, escape,
            () => evaluate(b.cdp, w, `chrome.windows.getAll().then((ws) => ws.some((x) => x.type === 'popup'))`));
        await check(`${scheme}/newtab`, () => evaluate(b.cdp, w, `chrome.tabs.create({}).then(() => true)`), async () => null,
          () => evaluate(b.cdp, w, `${active}.then((t) => chrome.tabs.remove(t.id)).then(() => true)`),
          () => evaluate(b.cdp, w, `${active}.then((t) => /ui\\.html\\?newtab/.test(t.url))`));
      }
    } finally { b.close(); await sleep(1600); }
  }
} finally {
  server.close(); keeper.kill();
  if (out) writeFileSync(join(out, 'results.json'), JSON.stringify(results, null, 1));
  console.log(failures.length ? `${failures.length} of ${results.length} failed: ${failures.join(' ')}` : `all ${results.length} clean`);
  setTimeout(() => process.exit(failures.length ? 1 : 0), 100);
}
