(define-module (engstrand packages zig-helpers)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand packages zig)
  #:use-module (guix gexp)
  #:export (repo-zig-source
            virke-source
            add-virke-phase
            malm-source
            add-malm-phase
            j313-handoff-flags
            zig-warm-cache-phases))

(define (path-has-dir? file dir)
  (or (string-contains file (string-append "/" dir "/"))
      (string-suffix? (string-append "/" dir) file)))

(define (keep-virke-file? file _stat)
  (not (or (path-has-dir? file ".jj")
           (path-has-dir? file ".git")
           (path-has-dir? file ".zig-cache")
           (path-has-dir? file "zig-out"))))

(define (virke-source)
  "Return a local-file for the in-repo (or VIRKE_DIR) virke checkout without caches."
  (local-file (checkout-dir "VIRKE_DIR" "virke") "virke-src"
              #:recursive? #t
              #:select? keep-virke-file?))

(define (add-virke-phase)
  "Phase body that installs virke-source under deps/virke."
  #~(lambda _
      (mkdir-p "deps")
      (copy-recursively #$(virke-source) "deps/virke"
                        #:log (%make-void-port "w"))))

(define (malm-source)
  "Return a local-file for the in-repo (or MALM_DIR) malm Zig library package."
  (let ((dir (checkout-dir "MALM_DIR" "malm")))
    (local-file dir "malm-lib-src"
                #:recursive? #t
                #:select?
                (lambda (file _stat)
                  (or (string=? file dir)
                      (let ((rel (string-drop file (+ 1 (string-length dir)))))
                        (and (member (car (string-split rel #\/))
                                     '("build.zig" "build.zig.zon" "lib"))
                             (not (member (basename file) '(".zig-cache" "zig-out"))))))))))

(define (add-malm-phase)
  "Phase body that installs malm-source under deps/malm."
  #~(lambda _
      (mkdir-p "deps")
      (copy-recursively #$(malm-source) "deps/malm"
                        #:log (%make-void-port "w"))))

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

(define (j313-handoff-flags)
  "Zig flags naming j313-sched's handoff.zig, the map-fd socket protocol that
obs-sampler and root-helper import from j313-sched's tree."
  #~(list (string-append "-Dhandoff="
                         #$(local-file (string-append %repo-dir "/desktop/build/j313-sched/src/handoff.zig")
                                       "handoff.zig"))))

(define (zig-warm-cache-phases)
  "Standard zig-build-system phases that unset ZIG_LIBC (so Zig uses its own
libc/musl) and pre-warm /tmp/zig-cache from zig-cache."
  #~(modify-phases %standard-phases
      (add-after 'configure 'use-zig-libc
        (lambda _ (unsetenv "ZIG_LIBC")))
      (add-after 'configure 'warm-zig-cache
        (lambda _
          (copy-recursively #$zig-cache "/tmp/zig-cache" #:log (%make-void-port "w"))
          (for-each make-file-writable (find-files "/tmp/zig-cache" #:directories? #t))))))
