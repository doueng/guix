# beatdrop

Apple's own speaker tuning and a thermal and excursion safety engine for the
J313's internal speakers, from [GravityLinux](https://github.com/GravityLinux)
(T492). On while `%speaker-stack` in `modules/engstrand/asahi/beatdrop.scm`
is `'beatdrop`; `'asahi` brings back asahi-audio and speakersafetyd. That one
line drives both the system and Home: with `'beatdrop`, beatdropd replaces
speakersafetyd, `linux-asahi-macaudio` (Gravity's macaudio with the 50 ms
speaker lease, `modules/engstrand/asahi/kernel.scm`) replaces the kernel's,
the Home service `beatdropd-pw` runs, and a WirePlumber rule hides the raw
speaker and V/I sense PCMs.

- `beatdropd` (Rust, GravityLinux/beatdropd, packaged in
  `modules/engstrand/packages/beatdrop.scm`) owns the speaker PCM and the
  kernel's Speaker Volume Unlock lease, and runs the AID4 DSP and protection.
  Our patch adds `--max-coil-c`: the service caps the coils at
  speakersafetyd's 120 C (limiting from 105 C), stricter than Apple's 135 C.
- `gravity-beatdrop-extract` (GravityLinux/scripts, standard-library Python)
  fetches AID4's tuning from Apple's OTA CDN and compiles the SHA-256-checked
  `AID4.json` beatdropd loads. Apple's files never enter this repo.
- `pw/` is `beatdropd-pw` (Zig): the PipeWire sink "Built-in Speakers" that
  forwards apps' audio, the desktop volume (as mvsc) and mute to beatdropd over
  `/run/beatdropd/audio.sock`. It replaces beatdropd's own `--pipewire-sink`.
  `src/ipc.zig` is the socket protocol, `src/sink.zig` the packetising,
  `src/spa.zig` the few PipeWire types (declared by hand, checked against the C
  builder's bytes), `src/mockd.zig` a stand-in daemon for tests.

Bring-up, after `make switch` and a reboot (`docs/beatdrop.html`):

    snabb preflight.bb                         # every safety layer, silently; exit 0 = safe
    snabb measure.bb DIR beatdropd.speakers effect_output.j313-mic \
      --short --level-db -30 --volume 0.15 --watch beatdropd --emergency-stop
    snabb measure.bb DIR SINK effect_output.j313-mic --level-db -18 --volume 0.45 --watch beatdropd

`measure.bb` plays pink noise and reads the response through the built-in
mic; `--watch` stops at the first warning in beatdropd's log or a coil past
100 C, and `--emergency-stop` then stops beatdropd, which mutes the amps.

Tests, none of which make a sound:

    cd pw && zig build test                    # unit tests
    snabb test.bb --guix                       # private PipeWire, no ALSA, mock daemon
    snabb signals.bb DIR                       # test signals for offline renders
    snabb config-test.bb                       # the tuning fetcher, on a scratch dir (network)
    snabb measure-test.bb                      # measure.bb's analysis, preflight's limit check
    snabb preflight-test.bb                    # preflight's reading of beatdropd's log

`beatdropd --render IN.f32 OUT.f32 --config AID4.json ...` renders offline.
