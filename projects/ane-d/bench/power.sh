#!/usr/bin/env bash
# Power, CPU time and temperature of eko's transcription on the CPU and on
# the Neural Engine (ane-d), against idle.
#   bench/power.sh EKO WAV [CYCLES] [BLOCK_S]
# Starts its own ane-d (build/bin/ane-d, or $ANE_D) on a private socket.
# Each cycle runs three blocks of BLOCK_S seconds (default 20) in rotating
# order: idle, eko transcribing WAV back to back on the CPU (EKO_ANE=0), and
# the same through ane-d. The SMC is sampled every 100 ms; each block's first
# 3 s are dropped (the SMC lags). Background load drifts, so many short
# interleaved blocks and medians over the cycles, not one long run.
# Reported per clip: wall time, CPU time (eko + ane-d), and energy above the
# cycle's idle block from Total System Power and from Heatpipe Power (the
# heat the SoC puts into the heatpipe; the SMC has no SoC or ANE rail); and
# per block the mean of each temperature sensor above idle.
# First, one cold load: ane-d packing the model from the GGUF.
set -euo pipefail
eko=${1:?usage: bench/power.sh EKO WAV [CYCLES] [BLOCK_S]}
wav=${2:?usage: bench/power.sh EKO WAV [CYCLES] [BLOCK_S]}
cycles=${3:-10}
block_s=${4:-20}
here=$(cd "$(dirname "$0")/.." && pwd)
ane_d=${ANE_D:-$here/build/bin/ane-d}
smc=$(grep -l macsmc_hwmon /sys/class/hwmon/hwmon*/name | head -1 | xargs dirname)
tmp=$(mktemp -d)
export ANE_D_SOCKET=$tmp/ane-d.sock
# eko runs on the CPU when ane-d refuses its model file, so allow a model anywhere.
ANE_ALLOW_DIR=${EKO_MODEL:+$(dirname "$(realpath "$EKO_MODEL")")} \
  "$ane_d" serve --socket "$ANE_D_SOCKET" --idle-s 3600 2>"$tmp/ane-d.log" &
ane_pid=$!
trap 'kill $ane_pid 2>/dev/null; rm -rf "$tmp"' EXIT
for _ in $(seq 50); do [ -S "$ANE_D_SOCKET" ] && break; sleep 0.1; done

hz=$(getconf CLK_TCK)
# CPU seconds (user+sys) of process PID and its reaped children.
cpu_s() { awk -v hz="$hz" '{printf "%.3f", ($14+$15+$16+$17)/hz}' "/proc/$1/stat"; }
now_s() { date +%s.%N; }
# One line per 100 ms: time, power and heatpipe (uW), temperatures (m°C).
sample() {
  while :; do
    printf '%s %s %s' "$(now_s)" "$(cat "$smc/power1_input")" "$(cat "$smc/power3_input")"
    for t in "$smc"/temp*_input; do printf ' %s' "$(cat "$t")"; done
    echo
    sleep 0.1
  done
}
# Means of a block's samples after its first 3 s: power W, heatpipe W, temps °C.
means() {
  awk 'NR == 1 {t0 = $1} $1 - t0 >= 3 {n++; for (i = 2; i <= NF; i++) s[i] += $i; nf = NF}
       END {printf "%.3f %.3f", s[2]/n/1e6, s[3]/n/1e6; for (i = 4; i <= nf; i++) printf " %.2f", s[i]/n/1e3; print ""}' "$1"
}
block() { # ARM (idle, cpu, ane) -> "arm clips cpu_s means..." in $tmp/rec
  sample >"$tmp/s" & local s=$!
  local end; end=$(awk -v t="$(now_s)" -v b="$block_s" 'BEGIN{printf "%.3f", t + b}')
  local clips=0 c0; c0=$(awk -v a="$(cpu_s $$)" -v b="$(cpu_s $ane_pid)" 'BEGIN{print a + b}')
  if [ "$1" = idle ]; then sleep "$block_s"
  else
    local mode; mode=$([ "$1" = ane ] && echo 1 || echo 0)
    while awk -v t="$(now_s)" -v e="$end" 'BEGIN{exit !(t < e)}'; do
      EKO_ANE=$mode "$eko" transcribe "$wav" >/dev/null 2>>"$tmp/eko.log"
      clips=$((clips + 1))
    done
  fi
  local c1; c1=$(awk -v a="$(cpu_s $$)" -v b="$(cpu_s $ane_pid)" 'BEGIN{print a + b}')
  kill $s; wait $s 2>/dev/null || true
  echo "$cycle $1 $clips $(awk -v a="$c0" -v b="$c1" 'BEGIN{printf "%.2f", b - a}') $(means "$tmp/s")" | tee -a "$tmp/rec"
}

echo "== $(basename "$wav"), $cycles cycles of idle/cpu/ane blocks of $block_s s; load average $(cut -d' ' -f1-3 /proc/loadavg)"
echo "temperatures: $(for t in "$smc"/temp*_label; do printf '%s; ' "$(cat "$t")"; done)"
a0=$(cpu_s $ane_pid); t0=$(date +%s%N)
EKO_ANE=1 "$eko" transcribe "$wav" >/dev/null 2>"$tmp/cold"
t1=$(date +%s%N); a1=$(cpu_s $ane_pid)
echo "cold load: $(sed -n 's/.* load \([0-9]*ms\),.*/\1/p' "$tmp/cold" | head -1) waiting for ane-d, transcribe $(( (t1 - t0) / 1000000 )) ms, ane-d cpu $(awk -v a="$a0" -v b="$a1" 'BEGIN{printf "%.2f", b-a}') s"
echo "cycle arm clips cpu_s power_W heatpipe_W temps_C..."
orders=("idle cpu ane" "cpu ane idle" "ane idle cpu")
for cycle in $(seq "$cycles"); do
  for arm in ${orders[$(( cycle % 3 ))]}; do block "$arm"; done
done
echo "== per clip (median over cycles; energy above the cycle's idle block)"
awk -v b="$block_s" '
  {k = $1; c[k, $2] = $3; cpu[k, $2] = $4; p[k, $2] = $5; h[k, $2] = $6
   for (i = 7; i <= NF; i++) t[k, $2, i] = $i; nf = NF; if (k > nk) nk = k}
  END {
    split("cpu ane", arms, " ")
    for (a = 1; a <= 2; a++) { m = arms[a]; n = 0
      for (k = 1; k <= nk; k++) if (c[k, m] > 0 && (k, "idle") in p) { n++
        w[n] = b * 1000 / c[k, m]; u[n] = cpu[k, m] / c[k, m]
        e[n] = (p[k, m] - p[k, "idle"]) * b / c[k, m]; f[n] = (h[k, m] - h[k, "idle"]) * b / c[k, m]
        dp[n] = p[k, m] - p[k, "idle"]; dt[n] = t[k, m, 7] - t[k, "idle", 7] }
      printf "%s  %d cycles  wall %.0f ms  cpu %.2f s  energy %.1f J (%.1f W above idle)  heatpipe %.1f J  NAND %+.1f C\n",
        m, n, med(w, n), med(u, n), med(e, n), med(dp, n), med(f, n), med(dt, n) } }
  function med(v, n,   i, j, x, s) {
    for (i = 1; i <= n; i++) s[i] = v[i]
    for (i = 2; i <= n; i++) for (j = i; j > 1 && s[j-1] > s[j]; j--) { x = s[j]; s[j] = s[j-1]; s[j-1] = x }
    return n % 2 ? s[(n+1)/2] : (s[n/2] + s[n/2+1]) / 2 }' "$tmp/rec"
