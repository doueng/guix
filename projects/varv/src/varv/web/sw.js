const CACHE = 'varv-shell-v4';

self.addEventListener('install', () => self.skipWaiting());
self.addEventListener('activate', (e) => e.waitUntil(caches.keys()
  .then((names) => Promise.all(names.filter((n) => n.startsWith('varv-shell-') && n !== CACHE).map((n) => caches.delete(n))))
  .then(() => self.clients.claim())));

async function warmAndPrune(cache, html) {
  const urls = Array.from(html.matchAll(/(?:src|href)="(\/[^"]+\?v=[^"]+)"/g), (m) => new URL(m[1], self.location).href);
  const keep = new Set(urls);
  await Promise.all(urls.filter((u) => !u.includes('/jj.cljs') && !u.includes('/utkik.cljs') && !u.includes('/term.cljs') && !u.includes('/termgrid.cljc'))
    .map(async (u) => {
      if (!(await cache.match(u))) {
        try {
          const r = await fetch(u);
          if (r.ok) await cache.put(u, r);
        } catch (_) {}
      }
    }));
  for (const req of await cache.keys()) {
    if (new URL(req.url).search.startsWith('?v=') && !keep.has(req.url)) await cache.delete(req);
  }
}

async function page(request) {
  const cache = await caches.open(CACHE);
  const held = await cache.match('/');
  const fresh = fetch(request).then(async (response) => {
    if (response.ok) {
      await cache.put('/', response.clone());
      await warmAndPrune(cache, await response.clone().text());
    }
    return response;
  });
  if (held) {
    fresh.catch(() => {});
    return held;
  }
  return fresh;
}

async function asset(request) {
  const cache = await caches.open(CACHE);
  const held = await cache.match(request);
  if (held) return held;
  const response = await fetch(request);
  if (response.ok) await cache.put(request, response.clone());
  return response;
}

self.addEventListener('fetch', (e) => {
  const url = new URL(e.request.url);
  if (e.request.method !== 'GET' || url.origin !== self.location.origin) return;
  if (e.request.mode === 'navigate' && url.pathname === '/') e.respondWith(page(e.request));
  else if (url.search.startsWith('?v=')) e.respondWith(asset(e.request));
});
