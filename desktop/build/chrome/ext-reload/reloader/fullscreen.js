// Tells bg.js when the page goes in or out of fullscreen. The top document hears it for its iframes too.
(() => {
  const on = () => Boolean(document.fullscreenElement);
  const report = () => {
    // A script left behind by an extension that was reloaded has no runtime id.
    if (chrome.runtime?.id) chrome.runtime.sendMessage({ op: 'fullscreen', on: on() }).catch(() => {});
  };
  // Chrome fires the prefixed event alone for a page that uses the prefixed API.
  for (const ev of ['fullscreenchange', 'webkitfullscreenchange']) document.addEventListener(ev, report, true);
  chrome.runtime.onMessage.addListener((msg, _sender, reply) => {
    if (msg?.op === 'fullscreen?') reply(on());
  });
})();
