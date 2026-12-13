// node test.mjs          unit: no-av1.js against stand-in media APIs
// node test.mjs --e2e    also: a headless flatpak Chrome loads the extension
//                        (over the DevTools pipe; branded Chrome ignores
//                        --load-extension) and a youtube.com page, served
//                        from Fetch, sees AV1 refused and VP9 and H.264 kept.
import assert from 'node:assert/strict';
import { spawn, spawnSync } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import vm from 'node:vm';

const DIR = import.meta.dirname;
const SCRIPT = readFileSync(join(DIR, 'no-av1.js'), 'utf8');
const AV1 = 'video/mp4; codecs="av01.0.08M.08"';
const AV1_WEBM = 'video/webm; codecs="av1"';
const VP9 = 'video/webm; codecs="vp09.00.51.08"';
const H264 = 'video/mp4; codecs="avc1.640028"';

async function unit() {
  const asked = [];
  class Media {}
  Media.prototype.canPlayType = (t) => (asked.push(t), 'probably');
  const sandbox = {
    MediaSource: { isTypeSupported: (t) => (asked.push(t), true) },
    HTMLMediaElement: Media,
    navigator: { mediaCapabilities: { decodingInfo: async (c) => ({ supported: true, smooth: true, powerEfficient: true, configuration: c }) } },
  };
  vm.runInNewContext(SCRIPT, sandbox);
  const ms = sandbox.MediaSource;
  assert.equal(ms.isTypeSupported(AV1), false, 'MSE refuses av01');
  assert.equal(ms.isTypeSupported(AV1_WEBM), false, 'MSE refuses av1');
  assert.equal(ms.isTypeSupported(VP9), true, 'MSE keeps VP9');
  assert.equal(ms.isTypeSupported(H264), true, 'MSE keeps H.264 (avc1 is not av1)');
  const el = new Media();
  assert.equal(el.canPlayType(AV1), '');
  assert.equal(el.canPlayType(VP9), 'probably');
  const info = (t) => sandbox.navigator.mediaCapabilities.decodingInfo({ type: 'media-source', video: { contentType: t } });
  assert.equal((await info(AV1)).supported, false);
  assert.equal((await info(VP9)).supported, true);
  assert.equal((await sandbox.navigator.mediaCapabilities.decodingInfo({ type: 'file', audio: { contentType: 'audio/webm; codecs=opus' } })).supported, true);
  assert.ok(!asked.some((t) => /av0?1\b/.test(t)), 'AV1 never reaches the real API');
  console.log('PASS unit: AV1 refused, VP9 and H.264 passed through');
}

function launch(profile) {
  const flags = ['--headless=new', `--user-data-dir=${profile}`, '--no-first-run', '--no-default-browser-check',
    '--disable-sync', '--disable-background-networking', '--remote-debugging-pipe', '--enable-unsafe-extension-debugging', 'about:blank'];
  const browser = spawn('flatpak', ['run', `--filesystem=${DIR}:ro`, `--filesystem=${profile}`, 'com.google.Chrome', ...flags],
    { stdio: ['ignore', 'ignore', 'ignore', 'pipe', 'pipe'] });
  let id = 0, buf = '';
  const waiting = new Map(), listeners = new Set();
  browser.stdio[4].on('data', (d) => {
    buf += d;
    let i;
    while ((i = buf.indexOf('\0')) >= 0) {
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
  const profile = mkdtempSync(join(tmpdir(), 'youtube-no-av1-'));
  const { browser, cdp, listeners } = launch(profile);
  try {
    await cdp('Extensions.loadUnpacked', { path: DIR });
    const { targetId } = await cdp('Target.createTarget', { url: 'about:blank' });
    const { sessionId } = await cdp('Target.attachToTarget', { targetId, flatten: true });
    // Serve every youtube.com request from here: no network, same origin as the real site.
    listeners.add((m) => {
      if (m.method === 'Fetch.requestPaused' && m.sessionId === sessionId)
        cdp('Fetch.fulfillRequest', { requestId: m.params.requestId, responseCode: 200,
          responseHeaders: [{ name: 'content-type', value: 'text/html' }],
          body: Buffer.from('<!doctype html><title>yt</title>').toString('base64') }, sessionId).catch(() => {});
    });
    await cdp('Fetch.enable', { patterns: [{ urlPattern: '*youtube.com*' }] }, sessionId);
    const ask = async (url) => {
      await cdp('Page.navigate', { url }, sessionId);
      for (let i = 0; i < 40; i++) {
        const r = await cdp('Runtime.evaluate', { returnByValue: true, awaitPromise: true, expression: `(async () => location.href === ${JSON.stringify(url)} && document.readyState === 'complete' && ({
            mseAv1: MediaSource.isTypeSupported(${JSON.stringify(AV1)}),
            mseVp9: MediaSource.isTypeSupported(${JSON.stringify(VP9)}),
            mseH264: MediaSource.isTypeSupported(${JSON.stringify(H264)}),
            canPlayAv1: document.createElement('video').canPlayType(${JSON.stringify(AV1)}),
            capsAv1: (await navigator.mediaCapabilities.decodingInfo({ type: 'media-source', video: { contentType: ${JSON.stringify(AV1)}, width: 1920, height: 1080, bitrate: 4e6, framerate: 30 } })).supported,
          }))()` }, sessionId).catch(() => null);
        if (r && r.result.value) return r.result.value;
        await new Promise((ok) => setTimeout(ok, 250));
      }
      throw new Error(`page ${url} never loaded`);
    };
    const yt = await ask('https://www.youtube.com/watch?v=test');
    assert.deepEqual(yt, { mseAv1: false, mseVp9: true, mseH264: true, canPlayAv1: '', capsAv1: false }, JSON.stringify(yt));
    console.log('PASS e2e: on youtube.com Chrome refuses AV1 and keeps VP9 and H.264', JSON.stringify(yt));
    await cdp('Fetch.disable', {}, sessionId);
    const other = await ask('data:text/html,<title>other</title>');
    assert.equal(other.mseAv1, true, 'other sites still see AV1');
    console.log('PASS e2e: other sites still see AV1');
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
