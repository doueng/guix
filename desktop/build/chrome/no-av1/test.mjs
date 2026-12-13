// node test.mjs          unit: no-av1.js against stand-in media APIs
// node test.mjs --e2e    also: a headless flatpak Chrome loads the extension
//                        (over the DevTools pipe; branded Chrome ignores
//                        --load-extension) and a youtube.com page, served
//                        from Fetch, sees AV1 refused and VP9 and H.264 kept,
//                        on youtube.com, twitch.tv, vimeo.com and netflix.com.
import assert from 'node:assert/strict';
import { spawn, spawnSync } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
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
  const drm = [];
  const sandbox = {
    MediaSource: { isTypeSupported: (t) => (asked.push(t), true) },
    HTMLMediaElement: Media,
    VideoDecoder: { isConfigSupported: async (c) => (asked.push(c.codec), { supported: true, config: c }) },
    DOMException: class extends Error { constructor(m, name) { super(m); this.name = name; } },
    navigator: {
      mediaCapabilities: { decodingInfo: async (c) => ({ supported: true, smooth: true, powerEfficient: true, configuration: c }) },
      requestMediaKeySystemAccess: async (k, configs) => (drm.push(configs), { keySystem: k }),
    },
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
  const wc = (codec) => sandbox.VideoDecoder.isConfigSupported({ codec });
  assert.equal((await wc('av01.0.08M.08')).supported, false, 'WebCodecs refuses AV1');
  assert.equal((await wc('vp09.00.51.08')).supported, true, 'WebCodecs keeps VP9');
  const cap = (t) => ({ contentType: t, robustness: 'SW_SECURE_DECODE' });
  const nav = sandbox.navigator;
  const mixed = [{ initDataTypes: ['cenc'], videoCapabilities: [cap(AV1), cap(H264)], audioCapabilities: [{ contentType: 'audio/mp4; codecs="mp4a.40.2"' }] },
                 { initDataTypes: ['cenc'], videoCapabilities: [cap(AV1)] }];
  await nav.requestMediaKeySystemAccess('com.widevine.alpha', mixed);
  assert.deepEqual(drm.at(-1).map((c) => c.videoCapabilities.map((v) => v.contentType)), [[H264]],
    'EME: AV1 dropped from each config, an all-AV1 config dropped whole');
  assert.equal(drm.at(-1)[0].audioCapabilities.length, 1, 'EME keeps audio');
  await assert.rejects(nav.requestMediaKeySystemAccess('com.widevine.alpha', [mixed[1]]), { name: 'NotSupportedError' },
    'EME: a request with nothing but AV1 fails');
  await nav.requestMediaKeySystemAccess('com.widevine.alpha', [{ initDataTypes: ['cenc'] }]);
  assert.deepEqual(drm.at(-1), [{ initDataTypes: ['cenc'] }], 'EME: a config without video passes unchanged');
  assert.ok(!asked.some((t) => /av0?1\b/.test(t)), 'AV1 never reaches the real API');
  assert.ok(!drm.flat().some((c) => (c.videoCapabilities || []).some((v) => /av0?1\b/.test(v.contentType))), 'AV1 never reaches EME');
  console.log('PASS unit: AV1 refused (MSE, canPlayType, decodingInfo, WebCodecs, EME), VP9 and H.264 passed through');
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
  const profile = mkdtempSync(join(tmpdir(), 'no-av1-'));
  // The flatpak's wrapper does this for the real profile: Chrome then uses the bundled Widevine CDM.
  writeFileSync(join(profile, 'WidevineCdm'), '');
  const { browser, cdp, listeners } = launch(profile);
  try {
    await cdp('Extensions.loadUnpacked', { path: DIR });
    const { targetId } = await cdp('Target.createTarget', { url: 'about:blank' });
    const { sessionId } = await cdp('Target.attachToTarget', { targetId, flatten: true });
    // Serve every request from here: no network, same origins as the real sites.
    listeners.add((m) => {
      if (m.method === 'Fetch.requestPaused' && m.sessionId === sessionId)
        cdp('Fetch.fulfillRequest', { requestId: m.params.requestId, responseCode: 200,
          responseHeaders: [{ name: 'content-type', value: 'text/html' }],
          body: Buffer.from('<!doctype html><title>yt</title>').toString('base64') }, sessionId).catch(() => {});
    });
    await cdp('Fetch.enable', { patterns: [{ urlPattern: '*' }] }, sessionId);
    const ask = async (url) => {
      await cdp('Page.navigate', { url }, sessionId);
      for (let i = 0; i < 40; i++) {
        const r = await cdp('Runtime.evaluate', { returnByValue: true, awaitPromise: true, expression: `(async () => location.href === ${JSON.stringify(url)} && document.readyState === 'complete' && ({
            mseAv1: MediaSource.isTypeSupported(${JSON.stringify(AV1)}),
            mseVp9: MediaSource.isTypeSupported(${JSON.stringify(VP9)}),
            mseH264: MediaSource.isTypeSupported(${JSON.stringify(H264)}),
            canPlayAv1: document.createElement('video').canPlayType(${JSON.stringify(AV1)}),
            capsAv1: (await navigator.mediaCapabilities.decodingInfo({ type: 'media-source', video: { contentType: ${JSON.stringify(AV1)}, width: 1920, height: 1080, bitrate: 4e6, framerate: 30 } })).supported,
            webcodecsAv1: (await VideoDecoder.isConfigSupported({ codec: 'av01.0.08M.08' })).supported,
            iframeAv1: await new Promise((ok) => { const f = document.createElement('iframe'); f.onload = () => ok(f.contentWindow.MediaSource.isTypeSupported(${JSON.stringify(AV1)})); document.body.append(f); }),
          }))()` }, sessionId).catch(() => null);
        if (r && r.result.value) return r.result.value;
        await new Promise((ok) => setTimeout(ok, 250));
      }
      throw new Error(`page ${url} never loaded`);
    };
    for (const url of ['https://www.youtube.com/watch?v=test', 'https://www.twitch.tv/test', 'https://vimeo.com/1', 'https://www.netflix.com/watch/1']) {
      const r = await ask(url);
      assert.deepEqual(r, { mseAv1: false, mseVp9: true, mseH264: true, canPlayAv1: '', capsAv1: false, webcodecsAv1: false, iframeAv1: false }, `${url} ${JSON.stringify(r)}`);
      console.log(`PASS e2e: ${new URL(url).host} refuses AV1 (MSE, canPlayType, decodingInfo, WebCodecs, about:blank iframe), keeps VP9 and H.264`);
    }
    // Widevine through the shim: a DRM player's mixed AV1 + H.264 request still gets the CDM, minus AV1.
    const drm = await cdp('Runtime.evaluate', { returnByValue: true, awaitPromise: true, expression: `(async () => {
        const a = await navigator.requestMediaKeySystemAccess('com.widevine.alpha', [{ initDataTypes: ['cenc'],
          videoCapabilities: [${JSON.stringify(AV1)}, ${JSON.stringify(H264)}].map((contentType) => ({ contentType, robustness: 'SW_SECURE_DECODE' })) }]);
        await a.createMediaKeys();
        return a.getConfiguration().videoCapabilities.map((v) => v.contentType);
      })().catch((e) => 'error: ' + e.message)` }, sessionId);
    assert.deepEqual(drm.result.value, [H264], `Widevine ${JSON.stringify(drm.result.value)}`);
    console.log('PASS e2e: Widevine loads through the shim (MediaKeys created), offered H.264 and not AV1');
    // Control: data: URLs are outside <all_urls>, so there Chrome's own answer shows through.
    await cdp('Fetch.disable', {}, sessionId);
    await cdp('Page.navigate', { url: 'data:text/html,<title>control</title>' }, sessionId);
    await new Promise((ok) => setTimeout(ok, 1000));
    const control = await cdp('Runtime.evaluate', { returnByValue: true, expression: `MediaSource.isTypeSupported(${JSON.stringify(AV1)})` }, sessionId);
    assert.equal(control.result.value, true, 'without the shim this Chrome reports AV1');
    console.log('PASS e2e: control (data: URL, no shim) still reports AV1, so the refusals above are the shim');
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
