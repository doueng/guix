# beatdrop

Apple's own speaker tuning and a thermal and excursion safety engine for the
J313's internal speakers, from [GravityLinux](https://github.com/GravityLinux)
(T492). Off unless `%speaker-stack` in `modules/engstrand/asahi/beatdrop.scm`
is `'beatdrop`; asahi-audio and speakersafetyd stay the default. That one
line drives both the system and Home: with `'beatdrop`, beatdropd replaces
speakersafetyd, `linux-asahi-macaudio` (Gravity's macaudio with the 50 ms
speaker lease, `modules/engstrand/asahi/kernel.scm`) replaces the kernel's,
the Home service `beatdropd-pw` runs, and a WirePlumber rule hides the raw
speaker and V/I sense PCMs.

- `beatdropd` (Rust, GravityLinux/beatdropd, packaged in
  `modules/engstrand/packages/beatdrop.scm`) owns the speaker PCM and the
  kernel's Speaker Volume Unlock lease, and runs the AID4 DSP and protection.
- `gravity-beatdrop-extract` (GravityLinux/scripts, standard-library Python)
  fetches AID4's tuning from Apple's OTA CDN and compiles the SHA-256-checked
  `AID4.json` beatdropd loads. Apple's files never enter this repo.
- `pw/` is `beatdropd-pw` (Zig): the PipeWire sink "Built-in Speakers" that
  forwards apps' audio, the desktop volume (as mvsc) and mute to beatdropd over
  `/run/beatdropd/audio.sock`. It replaces beatdropd's own `--pipewire-sink`.
  `src/ipc.zig` is the socket protocol, `src/sink.zig` the packetising,
  `src/spa.zig` the few PipeWire types (declared by hand, checked against the C
  builder's bytes), `src/mockd.zig` a stand-in daemon for tests.

Tests, none of which make a sound:

    cd pw && zig build test                    # unit tests
    snabb test.bb --guix                       # private PipeWire, no ALSA, mock daemon
    snabb signals.bb DIR                       # test signals for offline renders
    snabb config-test.bb                       # the tuning fetcher, on a scratch dir (network)

`beatdropd --render IN.f32 OUT.f32 --config AID4.json ...` renders offline.
