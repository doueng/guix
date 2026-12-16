# YouTube quiet

Disables and hides YouTube's in-page media playback in the `yt-play` workspace browser (`EXT_RELOAD_PROFILE=youtube`, extension id `ineeampodcgckgipojlepfmnahgkogej`), where `mpv` plays the video.

- `quiet.js`: rejects `HTMLMediaElement.play()` with `NotAllowedError` and pauses on capture `play`/`playing`.
- `quiet.css`: hides watch/mini/Shorts/hover players; keeps comments, search, and feeds.

Tests: `node test.mjs` (unit), `node test.mjs --e2e` (headless Chrome).
