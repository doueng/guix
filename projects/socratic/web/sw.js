// Offline shell: the app, its assets and each subject's text come from the
// cache, refreshed in the background. The API is never cached here: the
// app keeps its own data in IndexedDB.
const CACHE = 'socratic-/assets/app.js-/assets/fsrs.js-/assets/app.css'
const SHELL = ['/', '/assets/app.js', '/assets/fsrs.js', '/assets/app.css', '/assets/icon.svg', '/manifest.webmanifest']

self.addEventListener('install', e => {
  e.waitUntil(caches.open(CACHE).then(c => c.addAll(SHELL)).then(() => self.skipWaiting()))
})

self.addEventListener('activate', e => {
  e.waitUntil(caches.keys()
    .then(keys => Promise.all(keys.filter(k => k !== CACHE).map(k => caches.delete(k))))
    .then(() => self.clients.claim()))
})

function cacheFirst(req, key) {
  return caches.open(CACHE).then(c => c.match(key || req).then(hit => {
    const fresh = fetch(req).then(resp => { if (resp.ok) c.put(key || req, resp.clone()); return resp })
    return hit || fresh
  }))
}

self.addEventListener('fetch', e => {
  const url = new URL(e.request.url)
  if (e.request.method !== 'GET' || url.origin !== location.origin) return
  if (e.request.mode === 'navigate') return e.respondWith(cacheFirst(e.request, '/'))
  if (url.pathname.startsWith('/assets/') || url.pathname === '/manifest.webmanifest' ||
      url.pathname === '/api/subjects' || /^\/api\/subjects\/[^/]+\/text$/.test(url.pathname)) {
    return e.respondWith(cacheFirst(e.request))
  }
})
