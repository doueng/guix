# AVD decode bench

- `snabb desktop/build/avd/bench.bb streams` — generate test streams in `~/.cache/avd-bench`
- `snabb desktop/build/avd/bench.bb run LABEL [NAME..]` — VA-API vs software decode (bit-exact, CPU, power, dmesg)
- `snabb desktop/build/avd/bench.bb compare A B` — side-by-side results
- `snabb desktop/build/avd/bench.bb stress ROUNDS NAME..` — concurrent VA-API decode
- `snabb desktop/build/avd/bench.bb --unit` — unit tests
- `snabb desktop/build/avd/chrome-play.bb [--sw] [--seconds N] [NAME..]` — Flatpak Chrome playback in `test-display`

Swap `apple_avd` modules:

    sudo rmmod apple_avd && sudo insmod $(guix build -L modules -e '(@ (engstrand asahi kernel) linux-asahi-avd)')/lib/modules/*/updates/apple-avd.ko.zst
    sudo rmmod apple_avd && sudo modprobe apple_avd

Override VA-API driver:

    LIBVA_DRIVERS_PATH=$(guix build -L modules -e '(@ (engstrand asahi video) libva-v4l2-request-avd)')/lib/dri

Power readings come from SMC Total System Power (idle machine only).
