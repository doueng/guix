import { spawn, spawnSync } from 'node:child_process';
import { mkdirSync, mkdtempSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { launch, available, sleep, ROOT } from '../lib/chrome.mjs';
import { startServer, controller } from '../lib/server.mjs';
import { freePort } from '../../../../../lib/test-env.mjs';

const arg = (name, dflt) => { const i = process.argv.indexOf(name); return i > 0 ? process.argv[i + 1] : dflt; };
const time = arg('--time', '3m');
const page = arg('--page', '');
const out = arg('--output', mkdtempSync(join(tmpdir(), 'vimium-cljs-bombadil-')));
mkdirSync(out, { recursive: true });
const trace = join(out, 'trace.bin');

function bombadilBin() {
  if (process.env.BOMBADIL) return process.env.BOMBADIL;
  if (spawnSync('which', ['bombadil']).status === 0) return 'bombadil';
  const r = spawnSync('guix', ['build', '-L', 'modules', '-e', '(@ (engstrand packages bombadil) bombadil)'],
    { cwd: process.env.GUIX_REPO || join(ROOT, '../../../..'), encoding: 'utf8' });
  if (r.status !== 0) throw new Error('cannot build bombadil: ' + r.stderr);
  return join(r.stdout.trim().split('\n').pop(), 'bin/bombadil');
}

if (!available) { console.error('bombadil: no headless Chrome (install the com.google.Chrome flatpak or set CHROME)'); process.exit(2); }
const bin = bombadilBin();
const devtoolsPort = await freePort();
const b = await launch({ port: devtoolsPort });

let session = null, sessionTarget = null;
async function pageSession() {
  const { targetInfos } = await b.cdp('Target.getTargets');
  const t = targetInfos.find((t) => t.type === 'page' && t.url.startsWith(`http://127.0.0.1:${port}`) && !ours.has(t.targetId));
  if (!t) throw new Error('no fixture page');
  if (t.targetId !== sessionTarget) {
    session = (await b.cdp('Target.attachToTarget', { targetId: t.targetId, flatten: true })).sessionId;
    sessionTarget = t.targetId;
  }
  return session;
}
const { server, port } = await startServer(controller(b.cdp, pageSession, b.extensionId, b.onEvent));
const ours = new Set();
for (const path of ['tube.html', 'notes.html', ...Array.from({ length: 9 }, (_, i) => `frame.html?tab=${i}`)])
  ours.add((await b.cdp('Target.createTarget', { url: `http://127.0.0.1:${port}/${path}`, background: true })).targetId);
for (let i = 0; i < 50; i++) {
  try { await fetch(`http://127.0.0.1:${devtoolsPort}/json/version`); break; } catch { await sleep(200); }
}
const origin = `http://127.0.0.1:${port}/`;
console.log(`bombadil: ${time} on ${origin}${page}, output ${out}`);
const child = spawn(bin, ['browser', 'test-external', '--remote-debugger', `http://127.0.0.1:${devtoolsPort}`, '--create-target',
  '--allow-url', `http://127.0.0.1:${port}/*`, '--allow-url', `http://localhost:${port}/*`,
  '--time-limit', time, '--exit-on-violation', '--output-path', trace, '--output-path-overwrite',
  origin + page, join(ROOT, 'test/bombadil/spec.ts')], { stdio: 'inherit' });
let cleaned = false;
function cleanup() {
  if (cleaned) return;
  cleaned = true;
  try { child.kill('SIGTERM'); } catch {}
  try { b.close(); } catch {}
  try { server.closeAllConnections(); server.close(); } catch {}
}
for (const sig of ['SIGINT', 'SIGTERM']) {
  process.on(sig, () => { cleanup(); process.exit(130); });
}
const code = await new Promise((ok) => child.on('exit', (c) => ok(c ?? 1)));
cleanup();
console.log(code === 0 ? 'bombadil: no property violated' : `bombadil: exit ${code}; trace ${trace}`);
setTimeout(() => process.exit(code), 2000);
