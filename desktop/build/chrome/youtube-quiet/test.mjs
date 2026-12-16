// node test.mjs          unit: quiet.js against stand-in media elements
// node test.mjs --e2e    also: a headless flatpak Chrome (its own profile, muted) loads the
//                        extension over the DevTools pipe and opens youtube.com pages served
//                        from Fetch, with a <video> that autoplays a canvas stream: there it
//                        stays paused and play() is refused, the player takes no room, and
//                        the same page elsewhere plays (control).
import assert from 'node:assert/strict';
import { spawn, spawnSync } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import vm from 'node:vm';

const DIR = import.meta.dirname;
const SCRIPT = readFileSync(join(DIR, 'quiet.js'), 'utf8');

function sandbox() {
  const listeners = [];
  class Media { constructor() { this.paused = true; this.pauses = 0; }
    play() { this.paused = false; return Promise.resolve(); }
    pause() { this.paused = true; this.pauses++; } }
  class DOMException extends Error { constructor(m, name) { super(m); this.name = name; } }
  const s = { HTMLMediaElement: Media, DOMException, Promise,
              document: { documentElement: { dataset: {} },
                          addEventListener: (type, f, capture) => listeners.push({ type, f, capture }) } };
  vm.runInNewContext(SCRIPT, s);
  return { s, Media, listeners };
}

async function unit() {
  const { s, Media, listeners } = sandbox();
  assert.equal(s.document.documentElement.dataset.ytQuiet, 'on');
  const v = new Media();
  await assert.rejects(v.play(), { name: 'NotAllowedError' }, 'play() is refused, as a blocked autoplay');
  assert.equal(v.paused, true, 'and the element stays paused');
  assert.deepEqual(listeners.map((l) => [l.type, l.capture]), [['play', true], ['playing', true]],
    'play and playing are caught on the way down (media events do not bubble)');
  const started = new Media();
  started.paused = false;
  for (const l of listeners) l.f({ target: started });
  assert.equal(started.paused, true, 'something that started anyway (autoplay, a preview) is paused');
  listeners[0].f({ target: {} });
  console.log('PASS unit: play() refused, a started element paused, other targets ignored');
}

const PAGE = `<!doctype html><title>Clip - YouTube</title>
<ytd-watch-flexy><div id=primary-inner><div id=player><video id=v autoplay muted width=320 height=180></video></div>
<div id=below><h1>Title</h1><p id=comments>comments</p></div></div></ytd-watch-flexy>
<ytd-video-preview><video id=preview autoplay muted></video></ytd-video-preview>
<script>
const c = document.createElement('canvas'); c.width = 64; c.height = 36;
const g = c.getContext('2d'); let n = 0;
setInterval(() => { g.fillStyle = n++ % 2 ? '#f00' : '#00f'; g.fillRect(0, 0, 64, 36); }, 40);
const stream = c.captureStream(25);
for (const v of document.querySelectorAll('video')) v.srcObject = stream;
window.tried = document.getElementById('v').play().then(() => 'played', (e) => e.name);
</script>`;

function launch(profile) {
  const flags = ['--headless=new', `--user-data-dir=${profile}`, '--no-first-run', '--no-default-browser-check', '--mute-audio',
    '--disable-sync', '--disable-background-networking', '--autoplay-policy=no-user-gesture-required',
    '--remote-debugging-pipe', '--enable-unsafe-extension-debugging', 'about:blank'];
  const browser = spawn('flatpak', ['run', `--filesystem=${DIR}:ro`, `--filesystem=${profile}`, 'com.google.Chrome', ...flags],
    { stdio: ['ignore', 'ignore', 'ignore', 'pipe', 'pipe'] });
  let id = 0, buf = '';
  const waiting = new Map(), listeners = new Set();
  browser.stdio[4].on('data', (d) => {
    buf += d;
    for (let i; (i = buf.indexOf('\0')) >= 0;) {
      const msg = JSON.parse(buf.slice(0, i));
      buf = buf.slice(i + 1);
      if (msg.method) for (const l of listeners) l(msg);
      const w = waiting.get(msg.id);
      if (w) { waiting.delete(msg.id); msg.error ? w.reject(new Error(`${w.method}: ${msg.error.message}`)) : w.resolve(msg.result); }
    }
  });
  const cdp = (method, params = {}, sessionId) => new Promise((resolve, reject) => {
    const n = ++id;
    waiting.set(n, { resolve, reject, method });
    browser.stdio[3].write(JSON.stringify({ id: n, method, params, ...(sessionId && { sessionId }) }) + '\0');
  });
  return { browser, cdp, listeners };
}

async function e2e() {
  if (spawnSync('flatpak', ['info', 'com.google.Chrome'], { stdio: 'ignore' }).status !== 0)
    throw new Error('the com.google.Chrome flatpak is not installed');
  const profile = mkdtempSync(join(tmpdir(), 'youtube-quiet-'));
  const { browser, cdp, listeners } = launch(profile);
  try {
    const { id } = await cdp('Extensions.loadUnpacked', { path: DIR });
    assert.equal(id, 'ineeampodcgckgipojlepfmnahgkogej', 'the manifest key fixes the id');
    const { targetId } = await cdp('Target.createTarget', { url: 'about:blank' });
    const { sessionId } = await cdp('Target.attachToTarget', { targetId, flatten: true });
    listeners.add((m) => {
      if (m.method === 'Fetch.requestPaused' && m.sessionId === sessionId)
        cdp('Fetch.fulfillRequest', { requestId: m.params.requestId, responseCode: 200,
          responseHeaders: [{ name: 'content-type', value: 'text/html' }],
          body: Buffer.from(PAGE).toString('base64') }, sessionId).catch(() => {});
    });
    await cdp('Fetch.enable', { patterns: [{ urlPattern: '*' }] }, sessionId);
    const visit = async (url) => {
      await cdp('Page.navigate', { url }, sessionId);
      for (let i = 0; i < 40; i++) {
        await new Promise((ok) => setTimeout(ok, 250));
        const r = await cdp('Runtime.evaluate', { returnByValue: true, awaitPromise: true, expression: `(async () => {
            if (location.href !== ${JSON.stringify(url)} || document.readyState !== 'complete') return null;
            const tried = await window.tried, v = document.getElementById('v'), t0 = v.currentTime;
            await new Promise((ok) => setTimeout(ok, 1500));
            const shown = (s) => getComputedStyle(document.querySelector(s)).display !== 'none';
            return { quiet: document.documentElement.dataset.ytQuiet || null, tried, paused: v.paused,
                     moved: v.currentTime > t0, preview: document.getElementById('preview').paused,
                     player: shown('#player'), previewShown: shown('ytd-video-preview'), comments: shown('#comments') };
          })()` }, sessionId).catch(() => null);
        if (r && r.result.value) return r.result.value;
      }
      throw new Error(`page ${url} never loaded`);
    };
    let r = await visit('https://www.youtube.com/watch?v=aqz-KE-bpKQ');
    assert.deepEqual(r, { quiet: 'on', tried: 'NotAllowedError', paused: true, moved: false, preview: true,
                          player: false, previewShown: false, comments: true }, JSON.stringify(r));
    console.log('PASS e2e: on youtube.com play() is refused, the video and the preview stay paused and hidden, comments show');
    r = await visit('https://example.com/watch?v=aqz-KE-bpKQ');
    assert.ok(r.quiet === null && r.tried === 'played' && !r.paused && r.moved && r.player, `control: ${JSON.stringify(r)}`);
    console.log('PASS e2e: control: the same page on another site plays and shows, so the pauses above are the extension');
  } finally {
    await Promise.race([cdp('Browser.close').catch(() => {}), new Promise((ok) => setTimeout(ok, 3000))]);
    browser.kill('SIGTERM');
    await new Promise((ok) => setTimeout(ok, 500));
    rmSync(profile, { recursive: true, force: true });
  }
}

await unit();
if (process.argv.includes('--e2e')) await e2e();
process.exit(0);
