(use-modules (guix packages)
             (guix gexp)
             (guix git-download)
             (guix monads)
             (guix store)
             (guix platform)
             (guix search-paths)
             (guix build-system)
             (guix build-system gnu)
             (guix build-system zig)
             ((guix licenses) #:prefix license:)
             (gnu packages sqlite))

(define %source-dir (dirname (current-filename)))

(define zig-0.17 (primitive-load (string-append %source-dir "/zig.scm")))
(define zig-cache (primitive-load (string-append %source-dir "/zig-cache.scm")))

(define* (local-zig-build name inputs
                          #:key source (tests? #t) (test-target #f)
                          (parallel-build? #t) (parallel-tests? #t)
                          (install-source? #t) (skip-build? #f)
                          (zig-build-target #f) (zig-build-flags ''())
                          (zig-test-flags ''()) (zig-release-type #f)
                          (phases '%standard-phases) (outputs '("out"))
                          (search-paths '()) (system (%current-system))
                          (guile #f)
                          (imported-modules `((guix build zig-build-system)
                                              (guix build zig-utils)
                                              ,@%default-gnu-imported-modules))
                          (modules '((guix build zig-build-system)
                                     (guix build utils))))
  (define builder
    (with-imported-modules imported-modules
      #~(begin
          (use-modules #$@(sexp->gexp modules))
          (zig-build #:name #$name
                     #:source #+source
                     #:system #$system
                     #:test-target #$test-target
                     #:parallel-build? #$parallel-build?
                     #:parallel-tests? #$parallel-tests?
                     #:install-source? #$install-source?
                     #:skip-build? #$skip-build?
                     #:zig-build-flags #$zig-build-flags
                     #:zig-build-target
                     (or #$zig-build-target
                         #$(platform-target (lookup-platform-by-system system)))
                     #:zig-test-flags #$zig-test-flags
                     #:zig-release-type #$zig-release-type
                     #:tests? #$(and tests? (not skip-build?))
                     #:phases #$phases
                     #:outputs #$(outputs->gexp outputs)
                     #:search-paths '#$(sexp->gexp
                                        (map search-path-specification->sexp
                                             search-paths))
                     #:inputs #$(input-tuples->gexp inputs)))))
  (mlet %store-monad ((guile (package->derivation
                              (or guile (@* (gnu packages commencement) guile-final))
                              system #:graft? #f)))
    (gexp->derivation name builder
                      #:system system
                      #:local-build? #t
                      #:guile-for-build guile)))

(define local-zig-build-system
  (build-system
    (inherit zig-build-system)
    (name 'local-zig)
    (lower (lambda args
             (let ((b (apply (build-system-lower zig-build-system) args)))
               (and b (bag (inherit b) (build local-zig-build))))))))

(define %virke-dir
  (canonicalize-path
   (let ((linked (string-append %source-dir "/deps/virke")))
     (cond ((file-exists? linked) linked)
           ((getenv "VIRKE_DIR") => identity)
           (else (string-append (dirname %source-dir) "/virke"))))))

(define (virke-file? file _stat)
  (or (string=? file %virke-dir)
      (let ((rel (string-drop file (+ 1 (string-length %virke-dir)))))
        (not (or (string-prefix? ".git" rel)
                 (string-prefix? ".jj" rel)
                 (string-prefix? ".zig-cache" rel)
                 (string-prefix? "zig-out" rel))))))

(define virke-src
  (local-file %virke-dir "virke-checkout" #:recursive? #t #:select? virke-file?))

(define (source-file? file stat)
  (or (string=? file %source-dir)
      (let ((rel (string-drop file (+ 1 (string-length %source-dir)))))
        (and (member (car (string-split rel #\/))
                     '("build.zig" "build.zig.zon" "runtime" "LICENSE"))
             (not (member (basename file) '(".zig-cache" "zig-out")))))))

(define snabb-cdeps
  ((primitive-load (string-append %source-dir "/cdeps.scm")) virke-src '("-Dcpu=neoverse_n1")))

(define-public snabb
  (package
    (name "snabb")
    (version "0.5.0")
    (source (local-file %source-dir "snabb-checkout"
                        #:recursive? #t
                        #:select? source-file?))
    (build-system local-zig-build-system)
    (arguments
     (list
      #:zig zig-0.17
      #:zig-build-target "aarch64-linux-musl"
      #:zig-release-type "safe"
      #:install-source? #f
      #:zig-build-flags
      #~(list "-Dcpu=neoverse_n1" "-Dstrip=true"
              "-Dsqlite=/tmp/sqlite-src"
              (string-append "-Dcdeps=" #$(file-append snabb-cdeps "/lib/libsnabbc.a")))
      #:tests? #f
      #:phases
      #~(modify-phases %standard-phases
          (add-after 'unpack-dependencies 'add-local-virke
            (lambda _
              (unless (file-exists? "deps/virke")
                (mkdir-p "deps")
                (copy-recursively #$virke-src "deps/virke"
                                  #:log (%make-void-port "w")))))
          (add-after 'unpack 'unpack-sqlite
            (lambda _
              (mkdir-p "/tmp/sqlite-src")
              (invoke "tar" "xf" #$(package-source sqlite-next) "-C" "/tmp/sqlite-src"
                      "--strip-components=1")))
          ;; zig-build-system points Zig at glibc; snabb links Zig's own musl.
          (add-after 'configure 'use-zig-musl
            (lambda _ (unsetenv "ZIG_LIBC")))
          (add-after 'configure 'warm-zig-cache
            (lambda _
              (copy-recursively #$zig-cache "/tmp/zig-cache" #:log (%make-void-port "w"))
              (for-each make-file-writable (find-files "/tmp/zig-cache" #:directories? #t))))
          (delete 'strip)
          (add-before 'patch-shebangs 'move-to-bin
            (lambda _
              (mkdir-p (string-append #$output "/bin"))
              (rename-file (string-append #$output "/snabb")
                           (string-append #$output "/bin/snabb")))))))
    (supported-systems '("aarch64-linux"))
    (home-page "https://github.com/doueng/snabb")
    (synopsis "Babashka-compatible Clojure scripting runtime that starts in a millisecond")
    (description
     "snabb runs Babashka scripts on a Zig interpreter with a mapped core
image: bb's built-ins, babashka.fs, babashka.process, cheshire and
babashka.http-client, held to bb's behaviour by a differential corpus.")
    (license license:expat)))

snabb
