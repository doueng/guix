// Check on the real site: pressing i on Gemini focuses its prompt box, and typed text lands there.
//   node test/e2e/gemini.mjs [screenshot.png]
// Exits 1 unless it does. Needs network; logged out.
import { writeFileSync } from 'node:fs';
import { launch, sleep, evaluate } from '../lib/chrome.mjs';
import { controller } from '../lib/server.mjs';

const b = await launch({ width: 1400, height: 900, ...(process.env.EXT && { ext: process.env.EXT }) });
let ok = false;
try {
  const { targetId } = await b.cdp('Target.createTarget', { url: process.env.URL || 'https://gemini.google.com/app' });
  const s = (await b.cdp('Target.attachToTarget', { targetId, flatten: true })).sessionId;
  const ctl = controller(b.cdp, async () => s);
  await b.cdp('Page.enable', {}, s);
  await b.cdp('Page.bringToFront', {}, s);
  await sleep(Number(process.env.WAIT || 12000));
  const state = `(() => {
    const show = (e) => e && { tag: e.tagName, cls: String(e.className).slice(0, 60), role: e.getAttribute('role'), ce: e.getAttribute('contenteditable'), label: e.getAttribute('aria-label') };
    const fields = [];
    const walk = (root) => { for (const el of root.querySelectorAll('*')) {
      if (el.matches('input,textarea,[contenteditable],[role=textbox]')) { const r = el.getBoundingClientRect(), c = getComputedStyle(el);
        fields.push({ ...show(el), type: el.type, rect: [r.left, r.top, r.width, r.height].map(Math.round), vis: c.visibility, op: c.opacity, tabindex: el.getAttribute('tabindex'), inert: !!el.closest('[inert]') }); }
      if (el.shadowRoot) walk(el.shadowRoot); } };
    walk(document);
    let a = document.activeElement; while (a && a.shadowRoot && a.shadowRoot.activeElement) a = a.shadowRoot.activeElement;
    return { url: location.href, title: document.title, active: show(a), text: a && a.isContentEditable ? a.textContent : null, fields };
  })()`;
  console.log('before', JSON.stringify(await evaluate(b.cdp, s, state), null, 1));
  await ctl('keys', { seq: 'i', gap: 150 });
  await sleep(500);
  const mid = await evaluate(b.cdp, s, state);
  console.log('after i', JSON.stringify(mid.active));
  await ctl('keys', { seq: 'hej', gap: 100 });
  await sleep(500);
  const after = await evaluate(b.cdp, s, state);
  console.log('after typing', JSON.stringify(after.active), JSON.stringify(after.text));
  if (process.argv[2]) writeFileSync(process.argv[2], Buffer.from((await b.cdp('Page.captureScreenshot', {}, s)).data, 'base64'));
  ok = !!after.text && after.text.trim() === 'hej';
  console.log(ok ? 'PASS: i focuses the prompt box' : 'FAIL: i did not focus the prompt box');
} finally { b.close(); }
setTimeout(() => process.exit(ok ? 0 : 1), 2000);
