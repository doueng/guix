# shellcheck shell=bash
# The headless end-to-end gates, each a function run from projects/segel with segel and
# its test clients in build/. ./check.sh runs them all after building (gate 2); Bazel
# runs one per target (test/gate.sh; list a new gate in SEGEL_E2E_GATES in BUILD.bazel
# too). The caller defines run_in_env and sets OUT and malm_cmd.
gate3_clj_tests() {
  echo "== 3. Clojure unit, layout, FTS5 & compat tests"
  run_in_env ./build/segel --eval '(load-file "test/clj_tests.clj")'
}
gate5_headless() {
  echo "== 5. Headless real-Wayland E2E & performance gates (2560x1600 @ 1.6x)"
  run_in_env env SEGEL_TEST_CLIENT=build/wl_client SEGEL_BIN=build/segel ./build/segel --headless-eval '(load-file "test/headless_e2e.clj")'
}
gate5b_glide() {
  echo "== 5b. Resize glides (test/glide_e2e.clj)"
  run_in_env env SEGEL_TEST_CLIENT=build/wl_client ./build/segel --headless-eval '(load-file "test/glide_e2e.clj")'
}
gate5e_copilot() {
  echo "== 5e. Co-pilot marks, frame state and agent seat over segel ctl (test/copilot_props.clj)"
  run_in_env env SEGEL_BIN=build/segel SEGEL_SCENE_CLIENT=build/scene_client COPILOT_OUT="$OUT/copilot" ./build/segel --headless-eval '(load-file "test/copilot_props.clj")'
}
gate5c_tabmotion() {
  echo "== 5c. Tab pills spring (test/tabmotion_e2e.clj, T440)"
  run_in_env ./build/segel --headless-eval '(load-file "test/tabmotion_e2e.clj")'
}
gate5c_hotswap() {
  echo "== 5c'. Live hot-swap (test/hotswap_e2e.clj, T693)"
  if [ -n "$malm_cmd" ]; then
    local hs
    hs=$(mktemp -d -t segel-hotswap.XXXXXX)
    for kind in jump fault; do mkdir -p "$hs/$kind" && cp -r src "$hs/$kind/src"; done
    sed -i 's/^    :move (spring t)$/    :move 1.0f32/' "$hs/jump/src/render/ui_motion.malm"
    sed -i -e 's/^(defn ^:total ^f32 ease /(defn ^f32 ease /' \
      -e 's/^    :move (spring t)$/    :move (zig-expr f32 "@as(*const volatile f32, @ptrFromInt(0x10)).*")/' "$hs/fault/src/render/ui_motion.malm"
    grep -q ':move 1.0f32' "$hs/jump/src/render/ui_motion.malm" && grep -q 'ptrFromInt(0x10)' "$hs/fault/src/render/ui_motion.malm" ||
      { rm -rf "$hs"; echo 'FAIL: the ease to change is no longer ":move (spring t)" in ui_motion.malm'; exit 1; }
    run_in_env "$malm_cmd" swap "$hs/jump/src/render/ui_motion.malm" -o "$hs/jump.so"
    run_in_env "$malm_cmd" swap "$hs/fault/src/render/ui_motion.malm" -o "$hs/fault.so" --skip-verify
    run_in_env env HOTSWAP_JUMP_SO="$hs/jump.so" HOTSWAP_FAULT_SO="$hs/fault.so" ./build/segel --headless-eval '(load-file "test/hotswap_e2e.clj")'
    rm -rf "$hs"
  else
    echo 'SKIPPED: no malm (set MALM, or put projects/malm beside segel)'
  fi
}
gate5d_dropdown() {
  echo "== 5d. Drop-down terminal (test/dropdown_e2e.clj)"
  run_in_env env SEGEL_TEST_CLIENT=build/wl_client ./build/segel --headless-eval '(load-file "test/dropdown_e2e.clj")'
}
gate6_session_repro() {
  echo "== 6. Session regressions (private D-Bus, headless)"
  run_in_env test/session_repro.sh
}
gate7_smooth() {
  echo "== 7. Day-in-the-life smoothness scenarios"
  local smooth_dir
  smooth_dir=$(mktemp -d /tmp/segel-smooth-XXXXXX)
  set -o pipefail
  run_in_env env XDG_STATE_HOME="$smooth_dir/state" SMOOTH_OUT="$smooth_dir" SMOOTH_GATE=1 SEGEL_SCENE_CLIENT=build/scene_client ./build/segel --headless-eval '(load-file "test/smooth_e2e.clj")' | tail -n 20
}
gate8_aspect() {
  echo "== 8. Proportions at the panel's scale (wallpaper covers, circles stay circles)"
  run_in_env env SEGEL_BIN=build/segel PATTERN_CLIENT=build/pattern_client snabb test/aspect_e2e.bb
}
gate9_gesture() {
  echo "== 9. Touchpad gestures and taps reach the client"
  run_in_env env SEGEL_BIN=build/segel GESTURE_CLIENT=build/gesture_client VPTR_CLIENT=build/vptr_client snabb test/gesture_e2e.bb
}
gate10_layout_props() {
  echo "== 10. Layout properties (generative, in segel's runtime)"
  run_in_env ./build/segel --eval '(load-file "test/layout_props.clj")'
  run_in_env ./build/segel --eval '(load-file "test/dropdown_props.clj")'
}
gate11_tiling() {
  echo "== 11. Tiling latency and screen-vs-model (headless, real clients, IPC)"
  local tiling_dir
  tiling_dir=$(mktemp -d /tmp/segel-tiling-XXXXXX)
  mkdir -p "$tiling_dir/config"
  run_in_env env XDG_CONFIG_HOME="$tiling_dir/config" XDG_STATE_HOME="$tiling_dir/state" TILING_OUT="$tiling_dir" TILING_GATE=1 SEGEL_SCENE_CLIENT=build/scene_client SEGEL_BIN=build/segel ./build/segel --headless-eval '(load-file "test/tiling_e2e.clj")'
}
gate12_osd() {
  echo "== 12. OSD shows the real volume and brightness (private PipeWire, dummy sink)"
  run_in_env env SEGEL_BIN=build/segel snabb test/osd_e2e.bb
}
gate13_emoji() {
  echo "== 13. Colour emoji, ZWJ sequences and keycaps in notifications (headless)"
  run_in_env env SEGEL_BIN=build/segel snabb test/emoji_e2e.bb
}
gate13b_tabbar() {
  echo "== 13b. Tab titles stay inside their pills, ending in an ellipsis (headless)"
  run_in_env env SEGEL_BIN=build/segel snabb test/tabbar_e2e.bb
}
gate13c_hud() {
  echo "== 13c. The HUD: pushes per opening, closes on Esc, its chord or another overlay (headless)"
  run_in_env env SEGEL_BIN=build/segel snabb test/hud_e2e.bb
}
gate15_popup() {
  echo "== 15. Right-click menus from the touchpad (xdg_popup, grabs, press and release)"
  run_in_env env SEGEL_BIN=build/segel POPUP_CLIENT=build/popup_client snabb test/popup_e2e.bb
}
gate16_layer() {
  echo "== 16. Layer-shell surfaces: slurp's region picker (test/layer_e2e.bb)"
  SEGEL_BIN=build/segel snabb test/layer_e2e.bb
}
gate17_unified_mem() {
  echo "== 17. Unified memory: smart-gaps scanout, partial damage, suspend & wallpaper cleanup"
  run_in_env env SEGEL_TEST_CLIENT=build/wl_client SEGEL_BIN=build/segel ./build/segel --headless-eval '(load-file "test/unified_mem_e2e.clj")'
}
gate19_popup_props() {
  echo "== 19. Popup properties (random positioners and parents, headless)"
  run_in_env env POSITIONER_CLIENT=build/positioner_client ./build/segel --headless-eval '(load-file "test/popup_props.clj")'
}
gate21_greeter_props() {
  echo "== 21. Greeter properties (reducer vs a greetd and PAM model)"
  run_in_env ./build/segel --eval '(load-file "test/greeter_props.clj")'
}
gate22_greeter_e2e() {
  echo "== 22. Greeter end to end (headless segel --greeter, fake greetd, wtype, grim)"
  local greeter_rc=0
  SEGEL_BIN=build/segel snabb test/greeter_e2e.bb build/segel || greeter_rc=$?
  if [ "$greeter_rc" -eq 77 ]; then echo "SKIPPED: no wtype or grim"; elif [ "$greeter_rc" -ne 0 ]; then return "$greeter_rc"; fi
}
gate23_reload() {
  echo "== 23. Live reload of segel's namespaces, and restart (headless, real clients)"
  run_in_env env SEGEL_BIN=build/segel SEGEL_TEST_CLIENT=build/wl_client snabb test/reload_e2e.bb
}
gate24_outputs_idle_input() {
  echo "== 24. Outputs, idle and input protocols (T399)"
  run_in_env env PRESENCE_CLIENT=build/presence_client ./build/segel --headless-eval '(load-file "test/presence_props.clj")'
  run_in_env env PRESENCE_CLIENT=build/presence_client VKBD=build/vkbd_hold ./build/segel --headless-eval '(load-file "test/input_props.clj")'
  if command -v quint >/dev/null; then
    rm -rf build/idle-itf && mkdir -p build/idle-itf
    quint run --mbt --seed="${SEGEL_IDLE_SEED:-399}" --n-traces=10 --max-samples=10 --max-steps=30 --invariant=allInvariants \
      --out-itf='build/idle-itf/idle_{seq}.itf.json' specs/quint/idle.qnt > /dev/null
    run_in_env env PRESENCE_CLIENT=build/presence_client IDLE_ITF_DIR=build/idle-itf ./build/segel --headless-eval '(load-file "test/idle_mbt.clj")'
    rm -rf build/activation-itf && mkdir -p build/activation-itf
    quint run --mbt --seed="${SEGEL_ACTIVATION_SEED:-399}" --n-traces=20 --max-samples=20 --max-steps=25 --invariant=allInvariants \
      --out-itf='build/activation-itf/act_{seq}.itf.json' specs/quint/activation.qnt > /dev/null
    run_in_env env PRESENCE_CLIENT=build/presence_client VKBD=build/vkbd_hold ACTIVATION_ITF_DIR=build/activation-itf ./build/segel --headless-eval '(load-file "test/activation_mbt.clj")'
  else
    echo "SKIPPED: idle and activation model-based tests need quint"
  fi
}
gate27_notify_history() {
  echo "== 27. Notification history (private D-Bus, notify-send, restart)"
  run_in_env env SEGEL_BIN=build/segel snabb test/notify_history_e2e.bb
}

SEGEL_GATES=(
  "03-clj-tests::gate3_clj_tests"
  "05-headless::gate5_headless"
  "05b-glide::gate5b_glide"
  "05c-tabmotion::gate5c_tabmotion"
  "05c-hotswap::gate5c_hotswap"
  "05d-dropdown::gate5d_dropdown"
  "05e-copilot::gate5e_copilot"
  "06-session-repro::gate6_session_repro"
  "07-smooth::gate7_smooth"
  "08-aspect::gate8_aspect"
  "09-gesture::gate9_gesture"
  "10-layout-props::gate10_layout_props"
  "11-tiling::gate11_tiling"
  "12-osd::gate12_osd"
  "13-emoji::gate13_emoji"
  "13b-tabbar::gate13b_tabbar"
  "13c-hud::gate13c_hud"
  "15-popup::gate15_popup"
  "16-layer::gate16_layer"
  "17-unified-mem::gate17_unified_mem"
  "19-popup-props::gate19_popup_props"
  "21-greeter-props::gate21_greeter_props"
  "22-greeter-e2e::gate22_greeter_e2e"
  "23-reload::gate23_reload"
  "24-outputs-idle-input::gate24_outputs_idle_input"
  "27-notify-history::gate27_notify_history"
)
