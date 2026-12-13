# YouTube without AV1

The M1's video decoder (AVD) plays H.264, HEVC and VP9 but not AV1. YouTube serves AV1 whenever Chrome
says it can decode it, and Chrome can, in software (dav1d) on the CPU. This extension runs before
YouTube's player on youtube.com and youtube-nocookie.com, in the page's own world, and answers "no"
for AV1 in `MediaSource.isTypeSupported`, `canPlayType` and `navigator.mediaCapabilities.decodingInfo`.
YouTube then serves VP9, which Chrome decodes on the AVD (T460, docs/avd-chrome-decode.html). Other
sites still see AV1.

Nothing to load by hand. Its line in desktop/build/chrome/extensions.edn has chrome-unified load it into
every Chrome it starts (ext-reload autoload, over Chrome's DevTools pipe; T471), and `ext-reload
youtube-no-av1` reloads it after a change. A Chrome started before this needs one quit and a start
from the launcher. Its manifest key fixes its id, ipmdoffpolhmidhbineklhcpgpoajfmj. To check it: on a YouTube video, right-click the player, Stats for nerds, and
Codecs reads `vp09`, not `av01`.

Tests: `node test.mjs` (unit, stand-in media APIs) and `node test.mjs --e2e` (a headless flatpak
Chrome, its own profile, loads the extension over the DevTools pipe and asks on a youtube.com page
served from Fetch).
