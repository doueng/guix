(ns riverwm.input
  "Keyboard repeat and touchpad settings, which river leaves to the window
  manager. :input in wm.edn holds the same values as Hyprland's input block."
  (:require [riverwm.wire :as wire])
  (:import (java.nio ByteBuffer ByteOrder)))

(def devices (atom {}))

(defn- double-bytes [x]
  (.array (doto (ByteBuffer/allocate 8) (.order ByteOrder/LITTLE_ENDIAN) (.putDouble (double x)))))

(def ^:private flag {true 1 false 0})

(defn- configure-device! [conn config id {:keys [type name]}]
  (let [{:keys [repeat touchpad]} config]
    (case (int (or type -1))
      0 (when repeat (wire/request! conn id "set_repeat_info" (:rate repeat) (:delay repeat)))
      1 (when (and (:scroll-factor touchpad) (re-find #"(?i)trackpad|touchpad" (str name)))
          (wire/request! conn id "set_scroll_factor" (:scroll-factor touchpad)))
      nil)))

(defn- configure-touchpad! [conn {:keys [touchpad]} id]
  (when touchpad
    (let [{:keys [natural-scroll tap dwt middle-emulation clickfinger accel-speed]} touchpad
          cfg! (fn [req & args] (apply wire/request! conn id req args))]
      (when (some? natural-scroll) (cfg! "set_natural_scroll" (flag natural-scroll)))
      (when (some? tap) (cfg! "set_tap" (flag tap)))
      (when (some? dwt) (cfg! "set_dwt" (flag dwt)))
      (when (some? middle-emulation) (cfg! "set_middle_emulation" (flag middle-emulation)))
      (when clickfinger (cfg! "set_click_method" 2))
      (cfg! "set_scroll_method" 1)
      (cfg! "set_accel_profile" 2)
      (when accel-speed (cfg! "set_accel_speed" (double-bytes accel-speed))))))

(defn event!
  "Handle an input-management or libinput event; CONFIG is wm.edn's :input."
  [conn config [id iface ev vals]]
  (case [iface ev]
    ["river_input_device_v1" "type"] (swap! devices assoc-in [id :type] (first vals))
    ["river_input_device_v1" "name"] (swap! devices assoc-in [id :name] (first vals))
    ["river_input_device_v1" "done"] (configure-device! conn config id (@devices id))
    ["river_input_device_v1" "removed"] (do (swap! devices dissoc id) (wire/request! conn id "destroy") (wire/forget! conn id))
    ["river_libinput_device_v1" "tap_support"] (swap! devices assoc-in [id :fingers] (first vals))
    ;; A touchpad is the libinput device that can tap.
    ["river_libinput_device_v1" "done"] (when (and (pos? (or (get-in @devices [id :fingers]) 0))
                                                   (not (get-in @devices [id :configured?])))
                                           (swap! devices assoc-in [id :configured?] true)
                                           (configure-touchpad! conn config id))
    ["river_libinput_device_v1" "removed"] (do (swap! devices dissoc id) (wire/request! conn id "destroy") (wire/forget! conn id))
    ["river_libinput_result_v1" "success"] (wire/forget! conn id)
    ["river_libinput_result_v1" "unsupported"] (wire/forget! conn id)
    ["river_libinput_result_v1" "invalid"] (wire/forget! conn id)
    nil))
