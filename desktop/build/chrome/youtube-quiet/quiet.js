// YouTube quiet (T489): in the YouTube workspace's browser mpv plays the video,
// so the page must not: no second decode, no second sound. Before any of the
// page's scripts, in its own world, every <video> and <audio> on YouTube is
// refused playback: play() rejects as a blocked autoplay does (YouTube's player
// then waits for a click it never gets), and anything that starts anyway (an
// autoplay attribute, a hover preview) is paused at once. quiet.css hides the
// player and the previews.
(() => {
  document.documentElement.dataset.ytQuiet = 'on';
  const media = globalThis.HTMLMediaElement && globalThis.HTMLMediaElement.prototype;
  if (!media) return;
  const pause = media.pause;
  media.play = function () {
    pause.call(this);
    return Promise.reject(new DOMException('YouTube plays in mpv here (youtube-quiet)', 'NotAllowedError'));
  };
  // Media events do not bubble, but a capture listener on the document sees each.
  const stop = (e) => { if (e.target instanceof HTMLMediaElement) pause.call(e.target); };
  document.addEventListener('play', stop, true);
  document.addEventListener('playing', stop, true);
})();
