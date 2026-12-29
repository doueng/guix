(define-module (engstrand packages spejare)
  #:use-module (engstrand packages zig)
  #:use-module (engstrand packages zig-helpers)
  #:use-module (guix build-system gnu)
  #:use-module (guix gexp)
  #:use-module ((guix licenses) #:prefix license:)
  #:use-module (guix packages)
  #:export (spejare-gate))

(define-public spejare-gate
  (package
    (name "spejare-gate")
    (version "0.1.0")
    (source (repo-zig-source "projects/spejare" "spejare-gate-checkout"
                             '("build.zig" "zig")))
    (build-system gnu-build-system)
    (supported-systems '("aarch64-linux"))
    (native-inputs (list zig-0.17))
    (arguments
     (list
      #:tests? #f
      #:phases
      #~(modify-phases %standard-phases
          (delete 'configure)
          (replace 'build
            (lambda _
              (setenv "ZIG_GLOBAL_CACHE_DIR" "/tmp/spejare-zig-cache")
              (setenv "ZIG_LOCAL_CACHE_DIR" "/tmp/spejare-zig-local")
              (invoke "zig" "build" "--release=safe"
                      "--prefix" (string-append (getcwd) "/out"))))
          (replace 'install
            (lambda _
              (install-file "build/spejare-gate"
                            (string-append #$output "/bin")))))))
    (home-page "https://github.com/doueng/guix")
    (synopsis "Z3-verified Malm policy gate for spejare")
    (description
     "spejare-gate is the line-protocol policy engine generated from
spejare_gate.malm and proved with Z3.  It gates every annotation and input
action for spejare.")
    (license license:gpl3+)))
