(() => {
  document.documentElement.dataset.ytQuiet = 'on';
  const media = globalThis.HTMLMediaElement && globalThis.HTMLMediaElement.prototype;
  if (!media) return;
  const pause = media.pause;
  media.play = function () {
    pause.call(this);
    return Promise.reject(new DOMException('YouTube plays in mpv here (youtube-quiet)', 'NotAllowedError'));
  };
  // Media events don't bubble; capture on document.
  const stop = (e) => { if (e.target instanceof HTMLMediaElement) pause.call(e.target); };
  document.addEventListener('play', stop, true);
  document.addEventListener('playing', stop, true);
})();
