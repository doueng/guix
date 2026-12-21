#!/usr/bin/env snabb

(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.string :as str])

(def here (str (fs/parent (fs/absolutize *file*))))
(def sources ["probe.c" "vkbd.c" "build.bb"])

(defn sha1 [s]
  (let [d (.digest (java.security.MessageDigest/getInstance "SHA-1") (.getBytes s))]
    (apply str (map #(format "%02x" (bit-and % 0xff)) d))))

(def out (str (fs/expand-home "~/.cache/segel-bombadil") "/"
              (subs (sha1 (apply str (map #(slurp (str here "/" %)) sources))) 0 12)))

(when-not (and (fs/exists? (str out "/probe")) (fs/exists? (str out "/vkbd")))
  (fs/create-dirs out)
  (let [wtype-src (str/trim (:out (p/sh "guix" "build" "--source" "wtype")))
        ;; slurp ships the wlr-layer-shell XML it speaks, so the probe's layer mode binds what slurp binds.
        slurp-src (str/trim (:out (p/sh "guix" "build" "--source" "slurp")))
        script (str "set -e; cd " out "; WP=$(pkg-config --variable=pkgdatadir wayland-protocols); "
                    "VK=" wtype-src "/protocol/virtual-keyboard-unstable-v1.xml; "
                    "LS=" slurp-src "/protocol/wlr-layer-shell-unstable-v1.xml; "
                    "wayland-scanner client-header $LS wlr-layer-shell-unstable-v1-client-protocol.h; "
                    "wayland-scanner private-code $LS wlr-layer-shell-protocol.c; "
                    "wayland-scanner client-header $WP/stable/xdg-shell/xdg-shell.xml xdg-shell-client-protocol.h; "
                    "wayland-scanner private-code $WP/stable/xdg-shell/xdg-shell.xml xdg-shell-protocol.c; "
                    "wayland-scanner client-header $VK virtual-keyboard-unstable-v1-client-protocol.h; "
                    "wayland-scanner private-code $VK virtual-keyboard-protocol.c; "
                    "gcc -O1 -Wall -Wextra -I. " here "/probe.c xdg-shell-protocol.c wlr-layer-shell-protocol.c $(pkg-config --cflags --libs wayland-client) -o probe.tmp; "
                    "gcc -O1 -Wall -Wextra -I. " here "/vkbd.c virtual-keyboard-protocol.c $(pkg-config --cflags --libs wayland-client xkbcommon) -o vkbd.tmp; "
                    "mv probe.tmp probe; mv vkbd.tmp vkbd")
        r (p/sh "guix" "shell" "gcc-toolchain" "wayland" "wayland-protocols" "libxkbcommon" "pkg-config" "--" "sh" "-c" script)]
    (when-not (zero? (:exit r))
      (binding [*out* *err*] (println (:out r) (:err r)))
      (System/exit 1))))

(println out)
