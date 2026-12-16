# beatdrop

Apple AID4 speaker tuning and thermal/excursion protection for J313 internal speakers ([GravityLinux](https://github.com/GravityLinux)). Toggle via `%speaker-stack` (`'beatdrop` / `'asahi`) in `modules/engstrand/asahi/beatdrop.scm`.

- `beatdropd` (`modules/engstrand/packages/beatdrop.scm`): speaker PCM, Speaker Volume Unlock lease, AID4 DSP; patched with `--max-coil-c` (120 C cap, 105 C onset).
- `gravity-beatdrop-extract`: fetches and SHA-256-verifies `AID4.json` from Apple OTA CDN.
- `pw/` (`beatdropd-pw`, Zig): PipeWire sink forwarding audio, desktop volume (`mvsc`), and mute over `/run/beatdropd/audio.sock`.

Bring-up (`docs/beatdrop.html`):

    snabb preflight.bb
    snabb measure.bb DIR beatdropd.speakers effect_output.j313-mic \
      --short --level-db -30 --volume 0.15 --watch beatdropd --emergency-stop
    snabb measure.bb DIR SINK effect_output.j313-mic --level-db -18 --volume 0.45 --watch beatdropd

Tests (silent):

    cd pw && zig build test
    snabb test.bb --guix
    snabb signals.bb DIR
    snabb config-test.bb
    snabb measure-test.bb
    snabb preflight-test.bb

Offline render: `beatdropd --render IN.f32 OUT.f32 --config AID4.json ...`
