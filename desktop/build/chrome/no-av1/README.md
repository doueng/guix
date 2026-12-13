# No AV1

The M1's video decoder (AVD) plays H.264, HEVC and VP9 but not AV1. Sites serve AV1 whenever Chrome
says it can decode it, and Chrome can, in software (dav1d) on the CPU. This extension runs before any
page's scripts, on every site and in every frame (about:blank and blob frames included), in the page's
own world. It answers "no" for AV1 wherever a player asks:

- `MediaSource.isTypeSupported` (YouTube, Twitch, Vimeo and most streaming players)
- `HTMLMediaElement.canPlayType` (plain `<video>`)
- `navigator.mediaCapabilities.decodingInfo`
- `VideoDecoder.isConfigSupported` (WebCodecs players)
- `navigator.requestMediaKeySystemAccess`, which drops AV1 from DRM configs (Netflix and the like)

The site then serves VP9, HEVC or H.264, which Chrome decodes on the AVD (T460, T478,
docs/avd-chrome-decode.html). A site that offers nothing but AV1 would then refuse to play. If one
turns up, add its pattern to `exclude_matches` in manifest.json (the per-site allowlist, empty
today) and run `ext-reload no-av1`.

Nothing to load by hand. Its line in desktop/build/chrome/extensions.edn has chrome-unified load it into
every Chrome it starts (ext-reload autoload, over Chrome's DevTools pipe; T471), and `ext-reload
no-av1` reloads it after a change. Its manifest key fixes its id, ipmdoffpolhmidhbineklhcpgpoajfmj (the
same id it had as youtube-no-av1). To check it: on a YouTube video, right-click the player, Stats for
nerds, and Codecs reads `vp09`, not `av01`. On any page, `MediaSource.isTypeSupported('video/mp4;
codecs="av01.0.08M.08"')` in DevTools returns false.

Tests: `node test.mjs` (unit, stand-in media APIs) and `node test.mjs --e2e` (a headless flatpak
Chrome, its own profile, loads the extension over the DevTools pipe and asks on pages served from Fetch:
youtube.com, twitch.tv, vimeo.com and netflix.com, plus a Widevine request through the shim, which
still gets MediaKeys and is offered H.264 but not AV1).

Widevine: the flatpak's launcher turns ~/.var/app/com.google.Chrome/config/google-chrome/WidevineCdm
into an empty file on purpose. That stops the component updater from downloading a CDM the Zypak sandbox
cannot load, and Chrome uses the linux_arm64 CDM bundled in /app/extra/WidevineCdm (64K-aligned, so
it loads on the 16K-page Asahi kernel). Shaka's Widevine test stream plays with no dropped frames (T478).
