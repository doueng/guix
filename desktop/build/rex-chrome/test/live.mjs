// rex-chrome with a real Chrome window, in the hidden test display (test-display, T200), never on your screen:
// a throwaway flatpak Chrome profile with the ext-reload helper, the hub on a test port, and rex-chrome as a pane
// would run it (REX_BLOCK set, its claims and state in a temp dir). Checks, with screenshots in OUT:
// - it opens a window with its URL, finds the window's sway id, claims it, and titles itself with the page;
// - its state file follows a new tab;
// - killed (a power cut) and run again with --resume, it adopts the same window and opens none;
// - a hangup while Rex answers (the pane closed) closes the window;
// - closing the window ends it and forgets its state.
//   test-display -- node desktop/build/rex-chrome/test/live.mjs [OUT]
import { spawn, spawnSync } from 'node:child_process';
import { cpSync, mkdtempSync, mkdirSync, readFileSync, readdirSync, rmSync, writeFileSync, existsSync } from 'node:fs';
import { createServer } from 'node:http';
import { createServer as netServer } from 'node:net';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import assert from 'node:assert/strict';

if (!process.env.TEST_DISPLAY) {
  console.error('live.mjs: run it in the test display: test-display -- node desktop/build/rex-chrome/test/live.mjs');
  process.exit(2);
}
const HERE = import.meta.dirname;
const REPO = resolve(HERE, '../../../..');
const PORT = 27357 + Math.floor(Math.random() * 1000);
const tmp = mkdtempSync(join(tmpdir(), 'rex-chrome-live-'));
const OUT = process.argv[2] || join(tmp, 'shots');
mkdirSync(OUT, { recursive: true });
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const until = async (what, f, ms = 20000) => {
  for (let t = 0; t < ms; t += 250) { const v = await f(); if (v) return v; await sleep(250); }
  throw new Error(`timed out: ${what}`);
};
const shot = (name) => spawnSync('grim', [join(OUT, `${name}.png`)]);

// The helper, pointed at the test hub.
const helperSrc = join(tmp, 'helper-src');
cpSync(join(REPO, 'desktop/build/chrome/ext-reload/reloader'), helperSrc, { recursive: true });
const bg = join(helperSrc, 'bg.js');
writeFileSync(bg, readFileSync(bg, 'utf8').replace('127.0.0.1:7357', `127.0.0.1:${PORT}`));
const helperDir = join(tmp, 'helper');
const env = { ...process.env, EXT_RELOAD_PORT: String(PORT), EXT_RELOAD_HELPER_SRC: helperSrc, EXT_RELOAD_HELPER_DIR: helperDir };
const hub = spawn('bb', [join(REPO, 'desktop/bin/ext-reload'), 'serve'], { env, stdio: 'ignore' });

const web = createServer((req, res) => res.end(`<title>page ${req.url.slice(1)}</title><body style="background:#2f6f8f;color:white;font:40px sans-serif">page ${req.url.slice(1)}`)).listen(0, '127.0.0.1');
await new Promise((r) => web.once('listening', r));
const page = (p) => `http://127.0.0.1:${web.address().port}/${p}`;
// Rex's socket, as far as rex-chrome's hangup check goes: it answers while this listens.
const rexSock = join(tmp, 'rex.sock');
const rex = netServer().listen(rexSock);

let chrome, rc;
const sway = () => JSON.parse(spawnSync('swaymsg', ['-t', 'get_tree'], { encoding: 'utf8' }).stdout);
const leaves = (n) => (n.nodes?.length || n.floating_nodes?.length) ? [...n.nodes, ...n.floating_nodes].flatMap(leaves) : [n];
const chromeWins = () => leaves(sway()).filter((n) => n.pid && /chrome/i.test(n.app_id ?? ''));
const claims = join(tmp, 'claims');
const stateDir = join(tmp, 'state');
const claim = () => { try { return JSON.parse(spawnSync('bb', ['-e', `(println (cheshire.core/generate-string (clojure.edn/read-string (slurp "${claims}/block_1.edn"))))`], { encoding: 'utf8' }).stdout); } catch { return null; } };
const states = () => existsSync(stateDir) ? readdirSync(stateDir).filter((f) => f.endsWith('.edn')) : [];
const helper = async (m) => (await fetch(`http://127.0.0.1:${PORT}/command`, { method: 'POST', headers: { 'x-ext-reload': '1' }, body: JSON.stringify(m) })).json();
const runRc = (args) => spawn(join(REPO, 'desktop/bin/rex-chrome'), args, {
  env: { ...env, REX_BLOCK: 'block/1', REX_CHROME_CLAIMS: claims, REX_CHROME_STATE: stateDir, REX_SERVER: rexSock,
         REX_CHROME_LAUNCHER: 'true', REX_CHROME_LOG: join(tmp, 'rex-chrome.log') },
  stdio: ['pipe', 'ignore', 'inherit'] });

try {
  for (let i = 0; i < 100 && !existsSync(join(helperDir, 'manifest.json')); i++) await sleep(100);
  chrome = spawn('flatpak', ['run', '--no-documents-portal', `--filesystem=${tmp}`, 'com.google.Chrome', '--ozone-platform=wayland',
    `--user-data-dir=${join(tmp, 'profile')}`, '--no-first-run', '--no-default-browser-check', '--disable-gpu',
    '--remote-debugging-pipe', '--enable-unsafe-extension-debugging', 'about:blank'],
    { stdio: ['ignore', 'ignore', 'ignore', 'pipe', 'pipe'] });
  let id = 0, buf = '';
  const waiting = new Map();
  chrome.stdio[4].on('data', (d) => {
    buf += d;
    for (let i; (i = buf.indexOf('\0')) >= 0; buf = buf.slice(i + 1)) {
      const m = JSON.parse(buf.slice(0, i));
      const w = waiting.get(m.id);
      if (w) { waiting.delete(m.id); m.error ? w.rej(new Error(m.error.message)) : w.res(m.result); }
    }
  });
  const cdp = (method, params = {}) => new Promise((res, rej) => {
    waiting.set(++id, { res, rej });
    chrome.stdio[3].write(JSON.stringify({ id, method, params }) + '\0');
  });
  await cdp('Extensions.loadUnpacked', { path: helperDir });
  await until('the helper connects', async () => (await fetch(`http://127.0.0.1:${PORT}/status`, { headers: { 'x-ext-reload': '1' } }).then((r) => r.json())).helpers);
  await until('Chrome shows its first window', () => chromeWins().length === 1);

  rc = runRc([page('a')]);
  const c = await until('rex-chrome claims a window', () => claim()?.address && claim());
  const wins = chromeWins();
  assert.equal(wins.length, 2, 'one new Chrome window');
  assert.equal(c.address, String(wins.find((w) => w.name.startsWith('page a')).id), 'the claim names the new window by its sway id');
  shot('1-opened');
  console.log('PASS opens a window with its URL and claims it by its sway id');

  await helper({ op: 'window-focus', windowId: c.window });
  spawnSync('wtype', ['-s', '150', '-M', 'ctrl', 't', '-m', 'ctrl']);
  await sleep(500);
  spawnSync('wtype', ['-s', '150', page('b') + '\n']);
  const st = await until('the state file has both tabs', () => {
    const f = states()[0];
    const s = f && spawnSync('bb', ['-e', `(println (count (:urls (clojure.edn/read-string (slurp "${join(stateDir, f)}")))))`], { encoding: 'utf8' }).stdout.trim();
    return s === '2' && f;
  });
  await until('the new tab shows page b', async () => (await helper({ op: 'windows' })).windows.some((w) => w.tabs.some((t) => t.title === 'page b')));
  shot('2-new-tab');
  console.log('PASS a new tab reaches the state file', st);

  const pid0 = claim().pid;
  rc.kill('SIGKILL');
  await new Promise((r) => rc.once('exit', r));
  rc = runRc(['--resume', join(stateDir, st)]);
  rc.once('exit', (code, sig) => console.log('resumed rex-chrome exited', code, sig));
  await until('the resumed rex-chrome claims the same window', () => { const n = claim(); return n && n.pid !== pid0 && n.window === c.window && n.address === c.address; });
  assert.equal(chromeWins().length, 2, 'no window opened');
  console.log('PASS after a power cut it adopts the same window and opens none');

  rc.kill('SIGHUP');
  await until('the hangup closes the window', () => chromeWins().length === 1);
  await sleep(700); // the display repaints after the tree changes
  shot('3-pane-closed');
  console.log('PASS a hangup while Rex answers closes the window');

  rc = runRc([page('c')]);
  const c3 = await until('a new pane claims a window', () => { const n = claim(); return n && n.window !== c.window && n.address && n; });
  spawnSync('swaymsg', [`[con_id=${c3.address}] kill`]);
  const code = await new Promise((r) => rc.once('exit', r));
  assert.equal(code, 0);
  assert.equal(states().length, 0, 'no state is left: the closed pane and the closed window forgot theirs');
  console.log('PASS closing the window ends it and forgets its state');
  console.log('rex-chrome live: ok; screenshots in', OUT);
} finally {
  rc?.kill('SIGKILL');
  chrome?.kill('SIGTERM');
  hub.kill('SIGTERM');
  web.close();
  rex.close();
  setTimeout(() => { rmSync(join(tmp, 'profile'), { recursive: true, force: true }); process.exit(); }, 1500);
}
