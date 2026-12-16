(define-module (engstrand packages zig-helpers)
  ;; Shared source-filtering and warm-cache phases for in-repo Zig packages
  ;; (roder, root-helper, obs-sampler, beatdropd-pw).
  #:use-module (engstrand packages assets)
  #:use-module (engstrand packages zig)
  #:use-module (guix gexp)
  #:export (repo-zig-source
            zig-warm-cache-phases))

(define* (repo-zig-source relative-dir name #:optional (allowed '("build.zig" "src")))
  "Return a local-file for RELATIVE-DIR under %repo-dir keeping only top-level
entries in ALLOWED and dropping Zig build caches."
  (let ((dir (string-append %repo-dir "/" relative-dir)))
    (local-file dir name
                #:recursive? #t
                #:select?
                (lambda (file _stat)
                  (or (string=? file dir)
                      (let ((rel (string-drop file (+ 1 (string-length dir)))))
                        (and (member (car (string-split rel #\/)) allowed)
                             (not (member (basename file) '(".zig-cache" "zig-out" "zig-pkg"))))))))))

(define (zig-warm-cache-phases)
  "Standard zig-build-system phases that unset ZIG_LIBC (so Zig uses its own
libc/musl) and pre-warm /tmp/zig-cache from zig-cache."
  #~(modify-phases %standard-phases
      (add-after 'configure 'use-zig-libc
        (lambda _ (unsetenv "ZIG_LIBC")))
      ;; Zig's build runner, compiled once, instead of 150 s per build.
      (add-after 'configure 'warm-zig-cache
        (lambda _
          (copy-recursively #$zig-cache "/tmp/zig-cache" #:log (%make-void-port "w"))
          (for-each make-file-writable (find-files "/tmp/zig-cache" #:directories? #t))))))
