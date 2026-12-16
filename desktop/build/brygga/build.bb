#!/usr/bin/env snabb
(require '[babashka.fs :as fs] '[babashka.process :as p])
(let [here (str (fs/parent (fs/absolutize *file*)))
      repo (str (fs/canonicalize (fs/path here ".." ".." "..")))
      target (str here "/target")
      shell ["guix" "shell" "-L" "modules" "gcc-toolchain" "pkg-config" "wayland" "wayland-protocols"
             "libxkbcommon" "freetype" "fontconfig" "libpng" "wlr-protocols"
             "-e" "(@ (engstrand packages ghostty) libghostty-vt)" "--"]
      protocols ["stable/xdg-shell/xdg-shell.xml" "staging/fractional-scale/fractional-scale-v1.xml"
                 "stable/viewporter/viewporter.xml" "staging/xdg-activation/xdg-activation-v1.xml"
                 "staging/xdg-toplevel-tag/xdg-toplevel-tag-v1.xml"
                 "unstable/linux-dmabuf/linux-dmabuf-unstable-v1.xml"]
      script (str "set -e; d=$(pkg-config --variable=pkgdatadir wayland-protocols); cd " target "; "
                  (apply str (for [x protocols :let [n (fs/strip-ext (fs/file-name x))]]
                               (str "wayland-scanner client-header $d/" x " " n "-client-protocol.h; "
                                    "wayland-scanner private-code $d/" x " " n "-protocol.c; ")))
                  "w=$(pkg-config --variable=pkgdatadir wlr-protocols)/unstable/wlr-virtual-pointer-unstable-v1.xml; "
                  "wayland-scanner client-header $w wlr-virtual-pointer-unstable-v1-client-protocol.h; "
                  "wayland-scanner private-code $w wlr-virtual-pointer-unstable-v1-protocol.c; "
                  "gcc -O2 -Wall -I. -o vpointer " here "/test/brygga/vpointer.c wlr-virtual-pointer-unstable-v1-protocol.c -lwayland-client; "
                  "gcc -O2 -Wall -Wextra -Wno-unused-parameter -I. -o brygga-panes " here "/csrc/brygga-panes.c "
                  (apply str (for [x protocols] (str (fs/strip-ext (fs/file-name x)) "-protocol.c ")))
                  "$(pkg-config --cflags --libs wayland-client wayland-cursor xkbcommon freetype2 fontconfig libpng) -lghostty-vt -lpthread -lm")]
  (fs/create-dirs target)
  (apply p/shell {:dir repo} (conj shell "bash" "-c" script))
  (println (str "built " target "/brygga-panes")))
