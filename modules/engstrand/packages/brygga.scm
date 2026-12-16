(define-module (engstrand packages brygga)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand packages ghostty)
  #:use-module (gnu packages fontutils)
  #:use-module (gnu packages freedesktop)
  #:use-module (gnu packages image)
  #:use-module (gnu packages xdisorg)
  #:use-module (guix build-system gnu)
  #:use-module (guix gexp)
  #:use-module ((guix licenses) #:prefix license:)
  #:use-module (guix packages)
  #:export (brygga-panes))

;; The windows hub's pane windows (T232 step 4): one Wayland client
;; draws every Rex pane as a window of its own from libghostty-vt.
(define brygga-panes
  (package
    (name "brygga-panes")
    (version "0.1.0")
    (source (package-asset "desktop/build/brygga/csrc/brygga-panes.c"))
    (build-system gnu-build-system)
    (supported-systems '("aarch64-linux"))
    (arguments
     (list
      #:tests? #f
      #:phases
      #~(modify-phases %standard-phases
          (replace 'unpack
            (lambda* (#:key source #:allow-other-keys)
              (copy-file source "brygga-panes.c")
              (copy-file #$(package-asset "desktop/build/brygga/csrc/obs-latency.h")
                         "obs-latency.h")))
          (delete 'configure)
          (replace 'build
            (lambda* (#:key inputs #:allow-other-keys)
              (let ((xml (lambda (x)
                           (search-input-file inputs
                                              (string-append "share/wayland-protocols/" x))))
                    (protocols '("stable/xdg-shell/xdg-shell.xml"
                                 "staging/fractional-scale/fractional-scale-v1.xml"
                                 "stable/viewporter/viewporter.xml"
                                 "staging/xdg-activation/xdg-activation-v1.xml"
                                 "staging/xdg-toplevel-tag/xdg-toplevel-tag-v1.xml"
                                 "unstable/linux-dmabuf/linux-dmabuf-unstable-v1.xml")))
                (for-each
                 (lambda (x)
                   (let ((n (basename x ".xml")))
                     (invoke "wayland-scanner" "client-header" (xml x)
                             (string-append n "-client-protocol.h"))
                     (invoke "wayland-scanner" "private-code" (xml x)
                             (string-append n "-protocol.c"))))
                 protocols)
                (apply invoke "gcc" "-O2" "-Wall" "-I." "-o" "brygga-panes" "brygga-panes.c"
                       (append
                        (map (lambda (x) (string-append (basename x ".xml") "-protocol.c"))
                             protocols)
                        (list (string-append "-I" (search-input-directory inputs "include/freetype2"))
                              "-lwayland-client" "-lwayland-cursor" "-lxkbcommon" "-lfreetype"
                              "-lfontconfig" "-lpng" "-lghostty-vt" "-lpthread" "-lm"))))))
          (replace 'install
            (lambda _
              (install-file "brygga-panes" (string-append #$output "/bin")))))))
    (native-inputs (list wayland wayland-protocols))
    (inputs (list libghostty-vt wayland libxkbcommon freetype fontconfig libpng))
    (synopsis "Pane windows of the brygga windows mode")
    (description "brygga-panes draws every Rex pane of the brygga windows
mode as a Wayland window of its own, from one libghostty-vt terminal per
pane.")
    (home-page "https://ghostty.org")
    (license license:expat)))
