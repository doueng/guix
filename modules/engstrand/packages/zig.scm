;; Zig 0.17.1, upstream's static aarch64 release: Guix packages Zig only up
;; to 0.16. zig-0.17 is snabb's zig.scm, the one Zig that snabb, Tern, segel
;; and roder build with (T388): two copies made two store items, so two
;; build-runner caches and two of everything Zig-built. zig-cache is that
;; Zig's build runner, compiled once (snabb's zig-cache.scm). Ghostty builds
;; with zig-0.17-env, the same release patched to find glibc.
(define-module (engstrand packages zig)
  #:use-module (engstrand packages assets)
  #:use-module (guix build-system copy)
  #:use-module (guix search-paths)
  #:use-module (guix download)
  #:use-module (guix gexp)
  #:use-module (guix packages)
  #:use-module ((guix licenses) #:prefix license:)
  #:export (zig-0.17 zig-cache zig-0.17-env))

(define %snabb-dir (checkout-dir "SNABB_DIR" "snabb"))

(define zig-0.17 (primitive-load (string-append %snabb-dir "/zig.scm")))
(define zig-cache (primitive-load (string-append %snabb-dir "/zig-cache.scm")))

;; Static zig finds glibc via /usr/bin/env's ELF header, absent in the build
;; container, else targets musl; /tmp/zig-env (same length) is patched in.
;; Ghostty's builds link /tmp/zig-env to the store's env.
(define zig-0.17-env
  (package
    (name "zig")
    (version "0.17.1")
    (source (origin
              (method url-fetch)
              (uri (string-append "https://ziglang.org/download/" version
                                  "/zig-aarch64-linux-" version ".tar.xz"))
              ;; sha256 a1546d5646eb184437918d6635ca6b762a0e889eac09cef720ee7a1ed3fe7795
              ;; in https://ziglang.org/download/index.json
              (sha256 (base32 "15bpzv9iwypf43vww2dcks40wakndg53arldj4vl867b8rb6sm51"))))
    (build-system copy-build-system)
    (supported-systems '("aarch64-linux"))
    (arguments
     (list
      #:install-plan #~'(("." "lib/zig/"))
      #:phases
      #~(modify-phases %standard-phases
          (delete 'strip)
          (add-before 'install 'use-tmp-env
            (lambda _
              (setenv "LC_ALL" "C")
              (invoke "sed" "-i" "s|/usr/bin/env|/tmp/zig-env|g"
                      "zig" "lib/std/zig/system.zig")))
          (add-after 'install 'link-bin
            (lambda _
              (mkdir-p (string-append #$output "/bin"))
              (symlink "../lib/zig/zig" (string-append #$output "/bin/zig")))))))
    ;; As Guix's zig: C headers and libraries of the profile, and Zig
    ;; packages for zig-build-system.
    (native-search-paths
     (list $C_INCLUDE_PATH
           $CPLUS_INCLUDE_PATH
           $LIBRARY_PATH
           (search-path-specification
            (variable "GUIX_ZIG_PACKAGE_PATH")
            (files '("src/zig")))))
    (synopsis "Zig compiler, upstream's static release")
    (description "Upstream's prebuilt Zig, patched to detect the native libc
through /tmp/zig-env instead of /usr/bin/env.")
    (home-page "https://ziglang.org")
    (license license:expat)))
