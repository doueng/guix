(define-module (engstrand packages zig)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand packages pins)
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

;; Static zig inspects /usr/bin/env's ELF header to detect glibc (absent in Guix's sandbox);
;; patch in same-length /tmp/zig-env.
(define zig-0.17-env
  (package
    (name "zig")
    (version (pin 'zig 'version))
    (source (origin
              (method url-fetch)
              (uri (string-append "https://ziglang.org/download/" version
                                  "/zig-aarch64-linux-" version ".tar.xz"))
              (sha256 (base32 (pin 'zig 'hash)))))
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
