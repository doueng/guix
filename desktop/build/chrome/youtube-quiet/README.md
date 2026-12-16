# YouTube quiet

The YouTube workspace (T489, `desktop/bin/yt-play`, Cmd+O) shows YouTube in a minimal Chrome on the left
and plays the video in mpv on the right. This extension keeps that browser's page from playing too: no
second decode, no second sound, no CPU spent on a video nobody sees.

On every youtube.com page, before the page's own scripts and in its own world (`quiet.js`):

- `HTMLMediaElement.play()` is refused with `NotAllowedError`, as a blocked autoplay is, so YouTube's
  player waits for a click.
- a `play` or `playing` event (an `autoplay` attribute, a hover preview) pauses that element at once.

`quiet.css` hides the watch page's player, the miniplayer, hover previews and the Shorts player, and puts
a line where the player was: M sends the video to mpv, gm a hinted link (vimium-cljs). Comments,
descriptions, search and feeds stay as they are.

It goes only to the YouTube browser: its line in `desktop/build/chrome/extensions.edn` has
`:profiles ["youtube"]`, and `ext-reload autoload` loads such a line only into a Chrome started with
`EXT_RELOAD_PROFILE=youtube`, which `yt-play workspace` sets. Your own Chrome never gets it, and
`ext-reload load youtube-quiet` refuses. The browser loads it afresh at each start, so a change takes
effect when the YouTube browser starts again. Its manifest key fixes its id,
ineeampodcgckgipojlepfmnahgkogej.

Tests: `node test.mjs` (unit, stand-in media elements) and `node test.mjs --e2e` (a headless, muted
flatpak Chrome loads it over the DevTools pipe; on a youtube.com page served from Fetch, a video that
autoplays a canvas stream stays paused and hidden while the comments show, and the same page on
another site plays, as the control).
