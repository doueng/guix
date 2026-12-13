# AVD decode bench

Tools for the M1's Apple Video Decoder (AVD) and the patched `apple_avd` module, linux-asahi-avd in
modules/engstrand/asahi/kernel.scm (T478).

- `bench.bb streams` makes reproducible streams in ~/.cache/avd-bench: H.264 1080p and 4K, H.264 with
  9600 slices (past the old 4096-slice cutoff), HEVC, VP9 1080p and 4K, VP9 switching resolution at
  keyframes as adaptive bitrate does, and AV1 for comparison.
- `bench.bb run LABEL` decodes each through VA-API on the AVD and in software. It checks every
  hardware frame bit-exact against software and records CPU cores, system power and new kernel lines.
  `compare A B` prints two runs.
- `bench.bb stress ROUNDS NAME..` decodes several streams at once on the AVD, the case the
  job-state race and allocation failures need.
- `chrome-play.bb [--sw]` plays the streams in a throwaway Flatpak Chrome on a hidden test-display.
  It reports the decoder Chrome picked, dropped frames and Chrome's CPU.

To compare drivers, run the bench on the stock module, swap modules, and run it again:

    sudo rmmod apple_avd && sudo insmod $(guix build -L modules -e '(@ (engstrand asahi kernel) linux-asahi-avd)')/lib/modules/*/updates/apple-avd.ko.zst
    sudo rmmod apple_avd && sudo modprobe apple_avd     # back to the system's module

`LIBVA_DRIVERS_PATH=<build>/lib/dri` points the bench at another VA-API driver build, such as one
without the 2560-pixel H.264 cap.

Power comes from the SMC's Total System Power. Other work on the machine moves it by several watts,
so trust it only on an idle machine. CPU and bit-exactness are reliable.
