const HUB = 'ws://127.0.0.1:7357/reloader';
let ws = null;

function connect() {
  if (ws && ws.readyState <= WebSocket.OPEN) return;
  const sock = new WebSocket(HUB);
  ws = sock;
  sock.onopen = () => {
    sentIcons.clear();
    sock.send(JSON.stringify({ op: 'hello', version: chrome.runtime.getManifest().version }));
    scheduleTabPush();
  };
  sock.onmessage = async (e) => {
    const msg = JSON.parse(e.data);
    if (msg.op === 'ping') return sock.send(JSON.stringify({ op: 'pong' }));
    if (msg.op === 'self-reload') return chrome.runtime.reload();
    let reply;
    try { reply = await handle(msg); } catch (err) { reply = { ok: false, error: String(err?.message ?? err) }; }
    sock.send(JSON.stringify({ id: msg.id, ...reply }));
  };
  sock.onclose = () => { if (ws === sock) ws = null; setTimeout(connect, 2000); };
  sock.onerror = () => {};
}

function patternRegex(p) {
  if (p === '<all_urls>') return /^(https?|wss?|file|ftp):\/\//;
  const m = /^(\*|[a-z-]+):\/\/([^/]*)(\/.*)$/.exec(p);
  if (!m) return /^$/;
  const esc = (s) => s.replace(/[.+?^${}()|[\]\\]/g, '\\$&');
  const scheme = m[1] === '*' ? 'https?' : esc(m[1]);
  const host = m[2] === '*' ? '[^/]*' : m[2].startsWith('*.') ? `([^/]*\\.)?${esc(m[2].slice(2))}` : esc(m[2]);
  const path = m[3].split('*').map(esc).join('.*');
  return new RegExp(`^${scheme}://${host}(:\\d+)?${path}$`);
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const dev = async () => (await chrome.management.getAll()).filter((x) => x.installType === 'development' && x.id !== chrome.runtime.id);
const brief = (x) => ({ id: x.id, name: x.name, version: x.version, enabled: x.enabled });

const ZOOMS = [0.25, 0.33, 0.5, 0.67, 0.75, 0.8, 0.9, 1, 1.1, 1.25, 1.5, 1.75, 2, 2.5, 3, 4, 5];
const zoomStep = (z, dir) => (dir > 0 ? ZOOMS.find((x) => x > z + 0.001) : [...ZOOMS].reverse().find((x) => x < z - 0.001)) ?? z;

const bookmarksBar = async () => (await chrome.bookmarks.getTree())[0].children[0];
const otherBookmarks = async () => (await chrome.bookmarks.getTree())[0].children[1];
const stamp = () => new Date().toISOString().slice(0, 16).replace('T', ' ');

async function chromeAction(action) {
  if (action === 'new-window') { await chrome.windows.create({ focused: true }); return { ok: true }; }
  if (action === 'new-incognito-window') { await chrome.windows.create({ incognito: true, focused: true }); return { ok: true }; }
  if (action === 'reopen-tab') {
    const s = await chrome.sessions.restore();
    return s ? { ok: true } : { ok: false, error: 'nothing-closed' };
  }
  const [t] = await chrome.tabs.query({ active: true, lastFocusedWindow: true });
  if (!t) return { ok: false, error: 'no-tab' };
  switch (action) {
    case 'new-tab': await chrome.tabs.create({ windowId: t.windowId, active: true }); break;
    case 'pin': await chrome.tabs.update(t.id, { pinned: !t.pinned }); break;
    case 'mute': await chrome.tabs.update(t.id, { muted: !t.mutedInfo?.muted }); break;
    case 'duplicate': await chrome.tabs.duplicate(t.id); break;
    case 'detach': await chrome.windows.create({ tabId: t.id, focused: true }); break;
    case 'reload': await chrome.tabs.reload(t.id); break;
    case 'hard-reload': await chrome.tabs.reload(t.id, { bypassCache: true }); break;
    case 'close-tab': await chrome.tabs.remove(t.id); break;
    case 'close-other-tabs': {
      const others = (await chrome.tabs.query({ windowId: t.windowId })).filter((x) => x.id !== t.id && !x.pinned);
      await chrome.tabs.remove(others.map((x) => x.id));
      return { ok: true, message: `Closed ${others.length} other tab${others.length === 1 ? '' : 's'}` };
    }
    case 'zoom-in': case 'zoom-out': {
      const z = zoomStep(await chrome.tabs.getZoom(t.id), action === 'zoom-in' ? 1 : -1);
      await chrome.tabs.setZoom(t.id, z);
      return { ok: true, message: `Zoom ${Math.round(z * 100)}%` };
    }
    case 'zoom-reset': await chrome.tabs.setZoom(t.id, 0); return { ok: true, message: 'Zoom reset' };
    case 'fullscreen': {
      const w = await chrome.windows.get(t.windowId);
      await chrome.windows.update(w.id, { state: w.state === 'fullscreen' ? 'normal' : 'fullscreen' });
      break;
    }
    case 'bookmark': {
      const [had] = await chrome.bookmarks.search({ url: t.url });
      if (had) return { ok: true, message: `Already bookmarked: ${had.title}` };
      const bar = await bookmarksBar();
      await chrome.bookmarks.create({ parentId: bar.id, title: t.title, url: t.url });
      return { ok: true, message: `Bookmarked in ${bar.title}: ${t.title}` };
    }
    case 'bookmark-all-tabs': {
      const tabs = (await chrome.tabs.query({ windowId: t.windowId })).filter((x) => x.url);
      const other = await otherBookmarks();
      const folder = await chrome.bookmarks.create({ parentId: other.id, title: `Tabs ${stamp()}` });
      for (const x of tabs) await chrome.bookmarks.create({ parentId: folder.id, title: x.title, url: x.url });
      return { ok: true, message: `Bookmarked ${tabs.length} tabs in ${other.title} › ${folder.title}` };
    }
    case 'reading-list': {
      await chrome.readingList.addEntry({ title: t.title, url: t.url, hasBeenRead: false });
      return { ok: true, message: `Added to the reading list: ${t.title}` };
    }
    default: throw new Error(`unknown action ${action}`);
  }
  return { ok: true };
}

const windowBrief = (w) => ({ id: w.id, incognito: w.incognito, focused: w.focused, type: w.type,
  tabs: (w.tabs ?? []).map((t) => ({ id: t.id, url: t.pendingUrl || t.url, title: t.title, active: t.active })) });

async function windowOp({ op, urls, windowId }) {
  if (op === 'windows') return { ok: true, windows: (await chrome.windows.getAll({ populate: true })).map(windowBrief) };
  if (op === 'window-open') {
    const w = await chrome.windows.create({ url: urls?.length ? urls : undefined, focused: true });
    return { ok: true, window: windowBrief(await chrome.windows.get(w.id, { populate: true })) };
  }
  if (op === 'window-focus') {
    await chrome.windows.update(windowId, { focused: true });
    return { ok: true };
  }
  if (op === 'window-close') {
    try { await chrome.windows.remove(windowId); } catch {}
    return { ok: true };
  }
  return null;
}

async function handle({ op, extId, url, urls, hosts, windowId, tabId, name, action, matches = [], tabs = 'all' }) {
  if (op === 'list') return { ok: true, extensions: (await dev()).map(brief) };
  if (op === 'tab-activate') {
    const t = await chrome.tabs.update(tabId, { active: true });
    if (t?.windowId) await chrome.windows.update(t.windowId, { focused: true });
    return { ok: true };
  }
  if (op === 'tab-close') {
    await chrome.tabs.remove(tabId);
    return { ok: true };
  }
  if (op === 'tab-navigate') {
    const hostList = Array.isArray(hosts) ? hosts.map((h) => String(h).toLowerCase()) : [];
    const matchTab = (t) => hostList.includes(hostOf(t.pendingUrl || t.url || '').toLowerCase());
    const appWins = await chrome.windows.getAll({ populate: true, windowTypes: ['app', 'popup'] });
    const appTabs = appWins.flatMap((w) => w.tabs ?? []);
    const pick = appTabs.find(matchTab) || (await chrome.tabs.query({})).find(matchTab);
    if (!pick) return { ok: false, error: 'no-matching-tab' };
    await chrome.tabs.update(pick.id, { url });
    return { ok: true, tabId: pick.id, windowId: pick.windowId };
  }
  const w = await windowOp({ op, urls, windowId });
  if (w) return w;
  if (op === 'open') {
    const t = await chrome.tabs.create({ url, active: true });
    await chrome.windows.update(t.windowId, { focused: true });
    return { ok: true };
  }
  if (op === 'do') return chromeAction(action);
  if (op !== 'reload') throw new Error(`unknown op ${op}`);
  const all = await dev();
  const same = all.filter((x) => (extId ? x.id === extId : x.name === name));
  if (!same.length) return { ok: false, error: 'not-installed', name, stale: all.filter((x) => x.name === name).map(brief) };
  const running = same.filter((x) => x.enabled);
  const targets = running.length ? running : same;
  for (const x of targets) {
    if (x.enabled) await chrome.management.setEnabled(x.id, false);
    await chrome.management.setEnabled(x.id, true);
  }
  const after = await Promise.all(targets.map((x) => chrome.management.get(x.id)));
  const failed = after.filter((x) => !x.enabled);
  let reloaded = 0;
  if (!failed.length && tabs !== 'none') {
    await sleep(300);
    const res = matches.map(patternRegex);
    for (const t of await chrome.tabs.query(tabs === 'active' ? { active: true } : {})) {
      if (!t.discarded && t.url && res.some((r) => r.test(t.url))) { await chrome.tabs.reload(t.id); reloaded++; }
    }
  }
  return { ok: !failed.length, extensions: after.map(brief), activated: running.length === 0, tabs: reloaded,
           ...(failed.length && { error: 'did-not-load' }) };
}

const sentIcons = new Set();
let pushTimer = null;

function bytesToBase64(buf) {
  const bytes = new Uint8Array(buf);
  let bin = '';
  for (let i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
  return btoa(bin);
}

function hostOf(u) {
  if (typeof u === 'string' && u.startsWith('file://')) return 'file';
  try { return new URL(u).hostname || ''; } catch { return ''; }
}

async function fetchFaviconBase64(pageUrl) {
  if (!pageUrl || (!pageUrl.startsWith('http://') && !pageUrl.startsWith('https://') && !pageUrl.startsWith('chrome://'))) return null;
  try {
    const favUrl = chrome.runtime.getURL(`/_favicon/?pageUrl=${encodeURIComponent(pageUrl)}&size=32`);
    const res = await fetch(favUrl);
    if (!res.ok) return null;
    const buf = await res.arrayBuffer();
    if (!buf.byteLength || buf.byteLength > 131072) return null;
    return bytesToBase64(buf);
  } catch {
    return null;
  }
}

async function pushTabsState() {
  if (!ws || ws.readyState !== WebSocket.OPEN) return;
  try {
    const wins = await chrome.windows.getAll({ populate: true, windowTypes: ['normal'] });
    const win = wins.find((w) => w.focused) || wins[0];
    if (!win) {
      ws.send(JSON.stringify({ op: 'tabs-state', windowId: null, tabs: [], icons: {} }));
      return;
    }
    const rawTabs = (win.tabs ?? []).slice().sort((a, b) => a.index - b.index);
    const icons = {};
    const tabs = [];
    for (const t of rawTabs) {
      const pageUrl = t.pendingUrl || t.url || '';
      const host = hostOf(pageUrl);
      const ready = Boolean(t.favIconUrl) || t.status === 'complete';
      const iconKey = t.favIconUrl || (ready && host ? `host:${host}` : '');
      if (iconKey && !sentIcons.has(iconKey)) {
        const b64 = await fetchFaviconBase64(pageUrl);
        if (b64) {
          icons[iconKey] = b64;
          sentIcons.add(iconKey);
        }
      }
      tabs.push({
        id: t.id,
        active: Boolean(t.active),
        pinned: Boolean(t.pinned),
        audible: Boolean(t.audible),
        discarded: Boolean(t.discarded),
        title: t.title || '',
        host,
        iconKey: sentIcons.has(iconKey) ? iconKey : '',
      });
    }
    if (ws && ws.readyState === WebSocket.OPEN) {
      ws.send(JSON.stringify({ op: 'tabs-state', windowId: win.id, tabs, icons }));
    }
  } catch {}
}

function pushFullscreen(tab, fullscreen) {
  if (!ws || ws.readyState !== WebSocket.OPEN) return;
  ws.send(JSON.stringify({ op: 'page-fullscreen', windowId: tab.windowId, title: tab.title || '', fullscreen }));
}

async function isNormalWindow(windowId) {
  try { return (await chrome.windows.get(windowId))?.type === 'normal'; } catch { return false; }
}

// segel keeps Chrome in a fullscreen state to hide its toolbar, so Chrome asks segel for nothing when a
// page goes fullscreen. fullscreen.js in the page says so instead. Ignore app/popup windows (YouTube/Gemini).
chrome.runtime.onMessage.addListener((msg, sender) => {
  if (msg?.op === 'fullscreen' && sender.tab?.active) {
    isNormalWindow(sender.tab.windowId).then((ok) => { if (ok) pushFullscreen(sender.tab, msg.on === true); });
  }
});

// A page that navigates, crashes or closes while fullscreen sends no event; one that cannot answer is not fullscreen.
async function recheckFullscreen() {
  for (const w of await chrome.windows.getAll({ populate: true, windowTypes: ['normal'] })) {
    for (const t of (w.tabs ?? []).filter((x) => x.active)) {
      chrome.tabs.sendMessage(t.id, { op: 'fullscreen?' }, { frameId: 0 })
        .then((on) => on === true, () => false)
        .then((on) => pushFullscreen(t, on));
    }
  }
}

// Chrome runs content scripts only in pages loaded after the extension.
async function injectFullscreenScript() {
  for (const t of await chrome.tabs.query({ discarded: false })) {
    chrome.scripting.executeScript({ target: { tabId: t.id }, files: ['fullscreen.js'], injectImmediately: true }).catch(() => {});
  }
}

function scheduleTabPush() {
  if (pushTimer) clearTimeout(pushTimer);
  pushTimer = setTimeout(() => { pushTimer = null; pushTabsState(); recheckFullscreen(); }, 40);
}

for (const ev of ['onCreated', 'onRemoved', 'onUpdated', 'onActivated', 'onMoved', 'onAttached', 'onDetached']) {
  chrome.tabs[ev].addListener(scheduleTabPush);
}
chrome.windows.onFocusChanged.addListener(scheduleTabPush);

chrome.alarms.create('hub', { periodInMinutes: 0.5 });
chrome.alarms.onAlarm.addListener(connect);
chrome.runtime.onStartup.addListener(connect);
chrome.runtime.onInstalled.addListener(() => { injectFullscreenScript(); connect(); });
connect();
