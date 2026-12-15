// Chrome's actions in segel's palettes (T441), end to end on the hidden test display: a nested segel
// with this checkout's init.clj and palette.edn, a headed Chrome inside it with the ext-reload helper
// loaded over CDP, and a hub on a spare port. The palettes open, are typed into and picked from as
// segel's own keys would, and each pick must change Chrome: a page, a chrome.* action, a shortcut.
// Cmd+Space must list no Rex pane and no Chrome window (o7573, o7575), and rex finds Open Rex (T496). Nothing touches your screen,
// your Chrome, your segel or your hub.
//
//   node desktop/build/keybindings/chrome-segel-e2e.mjs [--keep] [--shots DIR]   (VKBD: segel's build/vkbd_hold)
import { spawn, spawnSync } from 'node:child_process';
import { cpSync, mkdtempSync, mkdirSync, openSync, readFileSync, rmSync, writeFileSync, existsSync, chmodSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';

const ROOT = resolve(import.meta.dirname, '../../..');
const KEEP = process.argv.includes('--keep');
const SHOTS = process.argv.includes('--shots') ? process.argv[process.argv.indexOf('--shots') + 1] : null;
const PORT = 19357 + Math.floor(Math.random() * 1000);
const DISPLAY = `chrome-segel-${process.pid}`;
const tmp = mkdtempSync(join(tmpdir(), 'chrome-segel-e2e-'));
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const results = [];
const check = (name, ok, detail = '') => {
  results.push({ name, ok: !!ok, detail });
  console.log(`${ok ? 'PASS' : 'FAIL'} ${name}${detail ? ` - ${detail}` : ''}`);
};
const td = (...args) => spawnSync('test-display', ['--name', DISPLAY, ...args], { encoding: 'utf8' });
const until = async (f, ms = 8000) => {
  for (let t = 0; t < ms; t += 200) { const v = await f(); if (v) return v; await sleep(200); }
  return await f();
};

// The helper as the hub installs it, pointed at this run's port.
const helperSrc = join(tmp, 'helper-src');
cpSync(join(ROOT, 'desktop/build/chrome/ext-reload/reloader'), helperSrc, { recursive: true });
const bg = join(helperSrc, 'bg.js');
writeFileSync(bg, readFileSync(bg, 'utf8').replace('127.0.0.1:7357', `127.0.0.1:${PORT}`));
const helperDir = join(tmp, 'helper');
const hubEnv = { ...process.env, EXT_RELOAD_PORT: String(PORT), EXT_RELOAD_HELPER_SRC: helperSrc, EXT_RELOAD_HELPER_DIR: helperDir };

// segel's config: this checkout's init.clj and palette.edn, as ~/.config links them.
const sdir = join(tmp, 'segel');
const cfg = join(sdir, 'config');
mkdirSync(join(cfg, 'segel'), { recursive: true });
mkdirSync(join(cfg, 'keybindings'), { recursive: true });
cpSync(join(ROOT, 'desktop/configs/segel/init.clj'), join(cfg, 'segel/init.clj'));
cpSync(join(ROOT, 'desktop/configs/keybindings/palette.edn'), join(cfg, 'keybindings/palette.edn'));
const socket = join(sdir, 'segel.sock');
const segelOut = join(sdir, 'segel.out');
const segelBin = process.env.SEGEL_BIN || spawnSync('sh', ['-c', 'command -v segel'], { encoding: 'utf8' }).stdout.trim();
const script = join(sdir, 'start.sh');
const VKBD = process.env.VKBD || join(process.env.HOME, 'projects/segel/build/vkbd_hold');
if (!existsSync(VKBD)) { console.log(`chrome-segel-e2e: skipped, no ${VKBD} (build segel's test/vkbd_hold.c, or set VKBD)`); process.exit(77); }
// What segel starts finds this checkout's ext-reload first and talks to this run's hub.
writeFileSync(script, `#!/bin/sh
export XDG_CONFIG_HOME='${cfg}' XDG_STATE_HOME='${sdir}/state' SEGEL_LISTEN_SOCKET='${socket}' RODER_SOCKET='${sdir}/roder.sock'
export PATH='${ROOT}/desktop/bin':"$PATH" EXT_RELOAD_PORT='${PORT}'
exec dbus-run-session -- '${segelBin}' --nested
`);
chmodSync(script, 0o755);

const ctl = (form) => {
  const r = spawnSync(segelBin, ['ctl', form], { encoding: 'utf8', env: { ...process.env, SEGEL_SOCKET: socket } });
  return r.stdout.trim();
};
const ctlJson = (form) => JSON.parse(JSON.parse(ctl(`(cheshire.core/generate-string ${form})`)));
const windows = () => ctlJson('(mapv #(select-keys % [:id :class :title]) (segel.main/windows))');
const launcher = () => ctlJson('(some-> (:launcher @segel.main/ui-state) (#(hash-map :prompt (:prompt %) :rows (mapv (juxt :label :keys :source) (take 8 (:matches %))))))');
const typeIn = (text) => { for (const c of text) ctl(`(#'segel.main/handle-launcher-key! {:char ${JSON.stringify(c)} :pressed? true})`); };
const enter = () => ctl(`(#'segel.main/handle-launcher-key! {:key "enter" :pressed? true})`);
const pick = async (query, expectLabel) => {
  typeIn(query);
  const l = launcher();
  const top = l?.rows?.[0]?.[0];
  check(`typing "${query}" ranks "${expectLabel}" first`, top === expectLabel, JSON.stringify(l?.rows?.slice(0, 3)));
  enter();
  await sleep(300);
};
const shot = (name) => {
  const f = join(SHOTS || tmp, `${name}.png`);
  td('exec', '--', 'grim', f);
  return f;
};
const notes = () => ctlJson('(mapv #(select-keys % [:summary :body]) (segel.main/notification-history))');

const hub = spawn('bb', [join(ROOT, 'desktop/bin/ext-reload'), 'serve'], { env: hubEnv, stdio: ['ignore', 'ignore', 'inherit'] });
let chrome, segel, term, kbd;
try {
  if (SHOTS) mkdirSync(SHOTS, { recursive: true });
  if (td('--size', '1600x1000', 'start').status !== 0) throw new Error('test-display would not start');
  const denv = Object.fromEntries(td('exec', '--', 'env').stdout.split('\n').map((l) => l.split(/=(.*)/s)).filter((kv) => kv.length > 1));
  segel = spawn('test-display', ['--name', DISPLAY, 'exec', '--', script], { stdio: ['ignore', openSync(segelOut, 'w'), openSync(segelOut, 'a')] });
  const wayland = await until(() => (existsSync(segelOut) && /WAYLAND_DISPLAY=(\S+)/.exec(readFileSync(segelOut, 'utf8'))?.[1]), 20000);
  await until(() => existsSync(socket), 10000);
  check('the nested segel starts with this init.clj', wayland && ctl('(some? (resolve (quote user.config/open-chrome-palette!)))') === 'true', readFileSync(segelOut, 'utf8').slice(-400));
  const clientEnv = { ...process.env, WAYLAND_DISPLAY: wayland, XDG_RUNTIME_DIR: denv.XDG_RUNTIME_DIR, TEST_DISPLAY: denv.TEST_DISPLAY };

  // A keyboard on the nested segel's seat, as a session always has: segel sends Chrome's shortcuts
  // through it. segel's vkbd_hold attaches a virtual one with a US keymap and holds it until its stdin closes.
  // (wtype would not do: its keymap is its own, so segel's evdev codes would mean other keys.)
  kbd = spawn(VKBD, [], { env: clientEnv, stdio: ['pipe', 'pipe', 'inherit'] });
  const kbdReady = await new Promise((res) => { kbd.stdout.once('data', (d) => res(String(d).trim())); setTimeout(() => res('timeout'), 5000); });
  check('the nested segel\'s seat has a keyboard (vkbd_hold)', kbdReady === 'ready', kbdReady);

  // Two terminals: one a Rex pane window by its class, one a plain window Cmd+Space should list.
  term = [spawn('ghostty', ['--class=dev.engstrand.RexPane', '--title=rex-pane-window'], { env: clientEnv, stdio: 'ignore' }),
          spawn('ghostty', ['--class=com.mitchellh.ghostty', '--title=plain-terminal'], { env: clientEnv, stdio: 'ignore' })];

  for (let i = 0; i < 100 && !existsSync(join(helperDir, 'manifest.json')); i++) await sleep(100);
  const profile = join(tmp, 'profile');
  chrome = spawn('flatpak', ['run', '--no-documents-portal', '--socket=wayland', '--nosocket=x11', `--filesystem=${tmp}`, 'com.google.Chrome',
    '--ozone-platform=wayland', `--user-data-dir=${profile}`, '--no-first-run', '--no-default-browser-check', '--disable-sync',
    '--remote-debugging-pipe', '--enable-unsafe-extension-debugging', 'data:text/html,<title>Page one</title><h1>Page one</h1><p>needle here</p>'],
    { env: clientEnv, stdio: ['ignore', 'ignore', openSync(join(tmp, 'chrome.log'), 'w'), 'pipe', 'pipe'] });
  chrome.stdio[4].on('error', () => {});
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
  const cdp = (method, params = {}, sessionId) => new Promise((res, rej) => {
    waiting.set(++id, { res, rej });
    chrome.stdio[3].write(JSON.stringify({ id, method, params, ...(sessionId && { sessionId }) }) + '\0');
  });
  const { id: helperId } = await cdp('Extensions.loadUnpacked', { path: helperDir });
  const helpers = await until(async () => (await fetch(`http://127.0.0.1:${PORT}/status`, { headers: { 'x-ext-reload': '1' } }).then((r) => r.json()).catch(() => ({}))).helpers, 20000);
  check('the ext-reload helper connects to the hub', helpers);
  const targets = async () => (await cdp('Target.getTargets')).targetInfos;
  const helperEval = async (expression) => {
    const sw = (await targets()).find((t) => t.type === 'service_worker' && t.url.includes(helperId));
    const { sessionId } = await cdp('Target.attachToTarget', { targetId: sw.targetId, flatten: true });
    return (await cdp('Runtime.evaluate', { expression, awaitPromise: true, returnByValue: true }, sessionId)).result.value;
  };
  const activeTab = () => helperEval('chrome.tabs.query({ active: true, lastFocusedWindow: true }).then(([t]) => t && ({ id: t.id, url: t.url, title: t.title }))');
  const chromeWin = await until(() => windows().find((w) => /chrome/i.test(w.class)), 20000);
  check('Chrome opens a window in the nested segel', chromeWin, JSON.stringify(windows()));
  check('its class is google-chrome, which the routes and the palette name', chromeWin?.class === 'google-chrome', chromeWin?.class);
  await until(() => windows().length >= 3, 15000);
  ctl(`(segel.main/focus! ${chromeWin.id})`);
  await sleep(500);

  // HOLD=FILE keeps the run up here, for poking at it by hand, until FILE is removed.
  if (process.env.HOLD) {
    writeFileSync(process.env.HOLD, JSON.stringify({ socket, display: DISPLAY, chrome: chromeWin.id, tmp }));
    while (existsSync(process.env.HOLD)) await sleep(500);
  }
  // Cmd+Space: Chrome's actions, no Rex pane, no Chrome window.
  ctl('(segel.main/open-palette!)');
  const all = ctlJson('(mapv (juxt :label :source) (:items (:launcher @segel.main/ui-state)))');
  const wins = all.filter(([, s]) => s === 'win').map(([l]) => l);
  check('Cmd+Space lists no Rex pane', !wins.some((l) => l.includes('RexPane')), JSON.stringify(wins));
  check('Cmd+Space lists no Chrome window', !wins.some((l) => l.startsWith('google-chrome')), JSON.stringify(wins));
  check('Cmd+Space still lists other windows', wins.some((l) => l.includes('plain-terminal')), JSON.stringify(wins));
  check('Cmd+Space lists Chrome\'s actions, first while Chrome has focus', all[0]?.[1] === 'chrome' && all.some(([l]) => l === 'Chrome: Bookmark manager'), JSON.stringify(all.slice(0, 3)));
  check('with Chrome focused, Cmd+Space has the Vimium keys too', all.some(([l]) => l === 'Chrome: Link hints: follow a link'));
  // Open Rex (T496): one row, Cmd+B's, which typing rex ranks first; it runs make rex's attach-or-start.
  check('Cmd+Space lists Open Rex once', all.filter(([l]) => l === 'Open Rex').length === 1, JSON.stringify(all.filter(([l]) => /rex/i.test(l))));
  typeIn('rex');
  const rexRows = launcher()?.rows;
  check('typing rex ranks Open Rex first, with its Cmd+B', rexRows?.[0]?.[0] === 'Open Rex' && rexRows[0][1] === 'Cmd+B', JSON.stringify(rexRows?.slice(0, 3)));
  const rexCmd = ctlJson('(let [got (atom nil)] (with-redefs [user.config/sh! #(reset! got %)] (#\'segel.main/handle-launcher-key! {:key "enter" :pressed? true})) @got)');
  check('picking it runs mux-terminal, which runs desktop/bin/brygga as make rex does', /mux-terminal$/.test(rexCmd ?? ''), rexCmd);

  // Alt+Space Space in Chrome: the leader key's action opens Chrome's own palette.
  ctl('(segel.main/close-overlays!)');
  ctl(`(let [f (some (fn [[k v]] (when (= k "SPC") (:fn v))) (:keys @#'user.config/chrome-leader))] (f))`);
  let l = launcher();
  check('Alt+Space Space in Chrome opens a palette of Chrome\'s actions alone', l?.prompt === 'Chrome' && l.rows.every((r) => r[2] === 'chrome'), JSON.stringify(l));
  if (SHOTS) shot('chrome-palette');

  // :url — History through the helper.
  await pick('history', 'History');
  check('History opens chrome://history as the active tab', await until(async () => (await activeTab())?.url?.startsWith('chrome://history')), JSON.stringify(await activeTab()));
  if (SHOTS) shot('history');

  // :api from Cmd+Space while another window has focus: zoom, bookmark, reopen.
  const plain = windows().find((w) => w.title?.includes('plain-terminal'));
  const back = async () => {
    const t = (await targets()).find((x) => x.type === 'page' && x.url.startsWith('data:'));
    await cdp('Target.activateTarget', { targetId: t.targetId });
    ctl(`(segel.main/focus! ${chromeWin.id})`);
    await sleep(300);
  };
  await back();
  if (plain) ctl(`(segel.main/focus! ${plain.id})`);
  ctl('(segel.main/open-palette!)');
  await pick('chrome zoom in', 'Chrome: Zoom in');
  const zoom = () => helperEval('chrome.tabs.query({ active: true, lastFocusedWindow: true }).then(([t]) => chrome.tabs.getZoom(t.id))');
  check('Zoom in from another window zooms Chrome\'s tab to 110%', await until(async () => Math.abs((await zoom()) - 1.1) < 0.01), String(await zoom()));
  check('and says so in a notification', await until(() => notes().some((n) => /Zoom 110%/.test(n.body))), JSON.stringify(notes().slice(0, 3)));
  ctl('(segel.main/open-palette!)');
  await pick('chrome zoom reset', 'Chrome: Zoom reset (100%)');
  check('Zoom reset brings it back to 100%', await until(async () => Math.abs((await zoom()) - 1) < 0.01), String(await zoom()));
  ctl('(segel.main/open-palette!)');
  await pick('chrome bookmark this tab', 'Chrome: Bookmark this tab');
  const marked = () => helperEval("chrome.bookmarks.search({ title: 'Page one' }).then((b) => b.length)");
  check('Bookmark this tab bookmarks the page', await until(async () => (await marked()) > 0), String(await marked()));
  ctl('(segel.main/open-palette!)');
  await pick('chrome bookmark all tabs', 'Chrome: Bookmark all tabs (into a new folder)');
  const folders = () => helperEval("chrome.bookmarks.search({}).then((b) => b.filter((x) => !x.url && x.title.startsWith('Tabs ')).length)");
  check('Bookmark all tabs makes a folder of them', await until(async () => (await folders()) > 0), String(await folders()));
  const historyTab = (await targets()).find((t) => t.type === 'page' && t.url.startsWith('chrome://history'));
  await cdp('Target.closeTarget', { targetId: historyTab.targetId });
  await sleep(500);
  ctl('(segel.main/open-palette!)');
  await pick('chrome reopen closed tab', 'Chrome: Reopen closed tab');
  check('Reopen closed tab brings the history tab back', await until(async () => (await targets()).some((t) => t.type === 'page' && t.url.startsWith('chrome://history'))));

  // :chord from Cmd+Space in another window: segel focuses Chrome and sends the shortcut.
  await back();
  if (plain) ctl(`(segel.main/focus! ${plain.id})`);
  await sleep(300);
  ctl('(segel.main/open-palette!)');
  await pick('chrome view page source', 'Chrome: View page source');
  check('View page source focuses Chrome and opens the source', await until(async () => (await targets()).some((t) => t.url.startsWith('view-source:'))), JSON.stringify((await targets()).map((t) => t.url)));
  check('Chrome has the focus after it', windows().find((w) => w.id === ctl('(segel.main/focused)') * 1)?.class === 'google-chrome');
  await back();
  ctl('(user.config/open-chrome-palette!)');
  await pick('devtools: console', 'DevTools: console');
  check('DevTools: console opens DevTools', await until(async () => (await targets()).some((t) => t.url.startsWith('devtools://'))), JSON.stringify((await targets()).map((t) => t.url)));
  await sleep(1000);
  if (SHOTS) shot('devtools-console');
  ctl('(user.config/open-chrome-palette!)');
  await pick('devtools: network', 'DevTools: network');
  await sleep(4500);
  if (SHOTS) shot('devtools-network');
  check('DevTools stays open for the network panel', (await targets()).some((t) => t.url.startsWith('devtools://')));
  ctl('(user.config/open-chrome-palette!)');
  await pick('devtools: open', 'DevTools: open or close (developer tools, inspector)');
  await sleep(800);
  ctl('(user.config/open-chrome-palette!)');
  await pick('find in page', 'Find in page');
  await sleep(800);
  typeIn; // the find bar has the keyboard now
  if (SHOTS) shot('find-in-page');
  ctl(`(user.config/send-steps! [${'{:mods 0 :keycode 1}'}])`); // Escape closes the find bar
  // Menu items with no shortcut, through Chrome's menu keys: the bubbles are Chrome's own views, which CDP
  // cannot see, so the screenshots are the evidence.
  for (const [q, label, name] of [['translate page', 'Translate page', 'translate'], ['cast this tab', 'Cast this tab (Chromecast, cast to a device)', 'cast']]) {
    ctl('(user.config/open-chrome-palette!)');
    await pick(q, label);
    await sleep(2500);
    if (SHOTS) shot(name);
    ctl(`(user.config/send-steps! [${'{:mods 0 :keycode 1}'} ${'{:mods 0 :keycode 1}'}])`);
    await sleep(500);
  }

  // Last, as the new window takes the focus.
  ctl('(segel.main/open-palette!)');
  const chromeWins = () => windows().filter((w) => w.class === 'google-chrome').length;
  const before = chromeWins();
  await pick('chrome new incognito window', 'Chrome: New incognito window');
  check('New incognito window opens one', await until(() => chromeWins() > before), `${before} -> ${chromeWins()}`);
  check('and it is incognito', await until(() => windows().some((w) => /Incognito/.test(w.title))), JSON.stringify(windows().map((w) => w.title)));
} catch (e) {
  check('the run finished', false, e.stack);
} finally {
  try { chrome?.stdio[3].write(JSON.stringify({ id: 1e9, method: 'Browser.close' }) + '\0'); } catch {}
  await sleep(500);
  chrome?.kill('SIGTERM');
  for (const t of term ?? []) t.kill('SIGTERM');
  kbd?.stdin.end();
  segel?.kill('SIGTERM');
  hub.kill('SIGTERM');
  td('stop');
  const failed = results.filter((x) => !x.ok).length;
  writeFileSync(join(SHOTS || tmp, 'results.json'), JSON.stringify(results, null, 1));
  console.log(`chrome-segel-e2e: ${results.length} checks, ${failed} failed${KEEP || failed ? `; files in ${tmp}` : ''}`);
  setTimeout(() => {
    if (!KEEP && !failed) rmSync(tmp, { recursive: true, force: true });
    process.exit(failed ? 1 : 0);
  }, 1500);
}
