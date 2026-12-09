(define-module (engstrand packages roder)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand packages zig)
  #:use-module (gnu packages bash)
  #:use-module (guix build-system zig)
  #:use-module (guix gexp)
  #:use-module (guix packages)
  #:use-module ((guix licenses) #:prefix license:))

;; roder (T259), the M1's key remapper and synthetic input, built from
;; desktop/build/roder as a static aarch64 musl binary.
;; What the build reads, so a change to its scripts, tests or README
;; rebuilds nothing.
(define %roder-dir (string-append %repo-dir "/desktop/build/roder"))

(define (source-file? file stat)
  (or (string=? file %roder-dir)
      (let ((rel (string-drop file (+ 1 (string-length %roder-dir)))))
        (and (member (car (string-split rel #\/)) '("build.zig" "build.zig.zon" "src"))
             (not (member (basename file) '(".zig-cache" "zig-out" "zig-pkg")))))))

(define-public roder
  (package
    (name "roder")
    (version "0.1.0")
    (source (local-file %roder-dir "roder-checkout"
                        #:recursive? #t
                        #:select? source-file?))
    (build-system zig-build-system)
    (arguments
     (list
      #:zig zig-0.17
      #:zig-build-target "aarch64-linux-musl"
      #:zig-release-type "safe"
      #:install-source? #f
      #:zig-build-flags #~(list "-Dcpu=apple_m1")
      #:phases
      #~(modify-phases %standard-phases
          ;; zig-build-system points Zig at glibc; roder links Zig's own musl.
          (add-after 'configure 'use-zig-musl
            (lambda _ (unsetenv "ZIG_LIBC")))
          ;; Zig's build runner, compiled once, instead of 150 s per build.
          (add-after 'configure 'warm-zig-cache
            (lambda _
              (copy-recursively #$zig-cache "/tmp/zig-cache" #:log (%make-void-port "w"))
              (for-each make-file-writable (find-files "/tmp/zig-cache" #:directories? #t))))
          ;; keyway, roder's old name, for one cycle: it says so and
          ;; runs roder, so scripts and muscle memory keep working.
          ;; patch-shebangs follows the install in both zig-build-systems:
          ;; 'install until Guix merged it into 'build+install (3 Nov 2026).
          (add-before 'patch-shebangs 'keyway-shim
            (lambda _
              (let ((shim (string-append #$output "/bin/keyway")))
                (call-with-output-file shim
                  (lambda (port)
                    (format port "#!~a/bin/sh~%echo 'keyway is now roder; run roder' >&2~%exec ~a/bin/roder \"$@\"~%"
                            #$(this-package-input "bash-minimal") #$output)))
                (chmod shim #o555)))))))
    (inputs (list bash-minimal))
    (supported-systems '("aarch64-linux"))
    (home-page "https://github.com/doueng/guix")
    (synopsis "Key remapper and synthetic input daemon for the Apple M1 keyboard")
    (description
     "roder grabs the internal keyboard from evdev, applies remap.edn's
layers, tap-holds and per-application chords, writes the result to a uinput
keyboard, and types or clicks on request over a local socket.")
    (license license:gpl3+)))
