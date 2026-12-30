# Interactive Live-Session Power Measurement Checklist (`yt-glas` vs Workspace 5 Chrome)

Headless synthetic benchmarks cannot reliably resolve SoC wattage while background builds or agents swing total laptop draw by 3-10 W. Run this A/B protocol in a quiet live session on battery to compare `macsmc-hwmon` system power between Workspace 5 Chrome (`yt-play`) and `yt-glas` on a real YouTube 1080p60 stream.

## Preconditions

1. Unplug AC power (`cat /sys/class/power_supply/macsmc-battery/status` reads `Discharging`).
2. Quiesce background builds, agent workers, and sync jobs (`varv super list` shows no active builds; `uptime` 1-min load average < 0.5).
3. Fix display brightness (e.g., 50%), speaker volume (e.g., 30% or muted consistently across both runs), and keep Wi-Fi/Bluetooth state identical.
4. Pick a single deterministic public 1080p60 YouTube video (>= 10 min long) with both VP9 (`itag=303`) and H.264 (`itag=299`) adaptive streams available. Verify stream selection first:
   ```sh
   yt-glas resolve <VIDEO_URL> --max-height 1080 --prefer-codec vp9
   ```

## Measurement Protocol (A-B-B-A)

Run four 3-minute windows in `A -> B -> B -> A` order (to cancel battery-voltage / thermal drift) with a 30-second settle before sampling each window:

- **Condition A (Workspace 5 Chrome `yt-play`):**
  1. Launch or switch to Workspace 5 (`yt-play workspace`), navigate to `<VIDEO_URL>`, select **1080p60**, fullscreen, and confirm in *Stats for nerds* that codec is `vp09` (not `av01`).
  2. Sample for 180 s at 1 Hz:
     ```sh
     obs host --since 4m --bucket 1m
     ```
     Or log raw `macsmc-hwmon` total system power (`power1_input` / µW -> W) and battery discharge directly:
     ```sh
     snabb -e '
     (let [hw (first (babashka.fs/glob "/sys/class/hwmon" "hwmon*"))
           ;; Find macsmc_hwmon directory
           dir (first (filter #(= "macsmc_hwmon" (clojure.string/trim (slurp (str % "/name"))))
                              (babashka.fs/glob "/sys/class/hwmon" "hwmon*")))]
       (dotimes [i 180]
         (let [p-uw (parse-long (clojure.string/trim (slurp (str dir "/power1_input"))))]
           (println (format "%3d %.3f W" i (/ p-uw 1e6))))
         (Thread/sleep 1000)))'
     ```
  3. Record Chrome process-tree RSS/PSS and CPU cores (`ps -eo pid,pcpu,rss,comm | grep chrome`) plus whether `chrome://media-internals` shows `VaapiVideoDecoder`.
  4. Close Workspace 5 Chrome completely before Condition B.

- **Condition B (`yt-glas` native AVD + PipeWire):**
  1. Launch `yt-glas play <VIDEO_URL> --max-height 1080 --prefer-codec vp9 --fullscreen`.
  2. Press `i` once to verify stderr logs `hw=vaapi dmabuf=nv12` and `dropped=0`.
  3. Sample the exact same 180 s `macsmc_hwmon` power series and `obs host --since 4m --bucket 1m`.
  4. Record `yt-glas-player` RSS/PSS from `/proc/$(pidof yt-glas-player)/smaps_rollup` and CPU cores.

## Recording & Decision Criteria

Compare the median of the two A windows vs the median of the two B windows:

| Metric | Workspace 5 Chrome (`yt-play`) | `yt-glas` (AVD DMA-BUF) | Target Delta |
| --- | ---: | ---: | --- |
| Total system power (`macsmc_hwmon`, W) | _measure_ | _measure_ | `yt-glas` lower by >= 0.5-1.5 W |
| Battery discharge rate (W) | _measure_ | _measure_ | Consistent with `macsmc_hwmon` |
| Process-tree RSS / PSS (MiB) | _measure_ | _measure_ | `yt-glas` < 150 MiB |
| CPU utilization (cores) | _measure_ | _measure_ | `yt-glas` <= 0.15 cores |
| Dropped frames / 3 min (10,800 frames) | _measure_ | _measure_ | 0 dropped frames |
| Hardware decode verified | `VaapiVideoDecoder` (`vp09`) | `vaapi-apple-avd` (`nv12`) | Zero CPU fallback |
