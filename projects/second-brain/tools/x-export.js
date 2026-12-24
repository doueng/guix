// Export your X bookmarks (or likes) as JSON, from your own logged-in browser.
//
// 1. Open https://x.com/i/bookmarks (or https://x.com/YOURNAME/likes).
// 2. Open the developer console (F12, Console), paste this whole file, press Enter.
// 3. Leave the tab in front while it scrolls. It stops when no new posts
//    appear and downloads x-bookmarks.json (or x-likes.json).
// 4. snabb import-x export ~/Downloads/x-bookmarks.json
//
// It only reads what the page shows you and sends nothing anywhere.
(async () => {
  const source = location.pathname.includes('/likes') ? 'x-like' : 'x-bookmark';
  const posts = new Map();
  const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
  const grab = () => {
    for (const article of document.querySelectorAll('article[data-testid="tweet"]')) {
      const stamp = [...article.querySelectorAll('a[href*="/status/"]')].find((a) => a.querySelector('time'));
      const m = stamp && stamp.getAttribute('href').match(/^\/([^/]+)\/status\/(\d+)/);
      if (!m || posts.has(m[2])) continue;
      const text = article.querySelector('[data-testid="tweetText"]');
      const links = [...article.querySelectorAll('[data-testid="tweetText"] a[href^="http"], [data-testid="card.wrapper"] a[href^="http"]')]
        .map((a) => a.href).filter((h) => !/^https:\/\/(x|twitter)\.com\//.test(h));
      posts.set(m[2], {
        id: m[2], handle: m[1], text: text ? text.innerText : '',
        time: stamp.querySelector('time').dateTime, links: [...new Set(links)],
      });
    }
  };
  let idle = 0;
  while (idle < 8) {
    const before = posts.size;
    grab();
    window.scrollBy(0, window.innerHeight * 0.8);
    await sleep(1200 + Math.random() * 800);
    grab();
    idle = posts.size === before ? idle + 1 : 0;
    console.log(`${posts.size} posts`);
  }
  const blob = new Blob([JSON.stringify({ source, exported_at: new Date().toISOString(), posts: [...posts.values()] }, null, 1)],
    { type: 'application/json' });
  const a = Object.assign(document.createElement('a'), {
    href: URL.createObjectURL(blob), download: source === 'x-like' ? 'x-likes.json' : 'x-bookmarks.json',
  });
  document.body.append(a); a.click(); a.remove();
  console.log(`done: ${posts.size} posts`);
})();
