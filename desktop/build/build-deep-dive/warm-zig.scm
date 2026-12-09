;; T388 prototype: a warm Zig cache as a Guix package, so a Zig package's
;; build stops compiling Zig 0.17's build tool ("maker") from source.
;;
;; Every zig-build-system build starts with an empty /tmp/zig-cache, and on
;; guix-builder Zig 0.17.1 spends 134-149 s and 1.5 GB compiling maker before
;; it touches the package: in unpack-dependencies (zig fetch) when the
;; package has Zig dependencies, else at the start of the build phase.  The
;; maker is the same for every project, and its cache entry still hits when
;; copied to another path (149 s -> 7.9 s, docs/build-deep-dive.html), so it
;; can be built once per Zig version as its own derivation, as Bazel would
;; cache a tool, and copied into each build.  The derivation's output is a
;; pure function of Zig, so the packages that use it stay reproducible.
;;
;;   guix build -L <dir of this file> -f warm-zig.scm      the cache
;;   (with-warm-zig-cache PACKAGE)                         PACKAGE using it
;;
;; SNABB_DIR names the snabb checkout whose zig.scm defines Zig 0.17.1.
(define-module (warm-zig)
  #:use-module (guix gexp)
  #:use-module (guix packages)
  #:use-module (guix utils)
  #:export (zig-0.17 zig-maker-cache with-warm-zig-cache))

(define %snabb-dir
  (or (getenv "SNABB_DIR")
      (string-append (passwd:dir (getpwuid (getuid))) "/projects/snabb")))

(define zig-0.17 (primitive-load (string-append %snabb-dir "/zig.scm")))

;; zig build --help in an empty project compiles maker and the configurer of
;; that project; only maker carries over to other projects.  The cache key
;; includes Zig's store path, so each Zig package gets its own cache.
(define* (zig-maker-cache #:optional (zig zig-0.17))
  (computed-file
   (string-append "zig-" (package-version zig) "-maker-cache")
   (with-imported-modules '((guix build utils))
     #~(begin
         (use-modules (guix build utils))
         (setenv "ZIG_GLOBAL_CACHE_DIR" "/tmp/zig-cache")
         (setenv "ZIG_LOCAL_CACHE_DIR" "/tmp/zig-cache")
         (setenv "HOME" "/tmp")
         (mkdir-p "/tmp/empty")
         (chdir "/tmp/empty")
         (call-with-output-file "build.zig"
           (lambda (port)
             (display "const std = @import(\"std\");
pub fn build(b: *std.Build) void {
    _ = b;
}
" port)))
         (invoke #$(file-append zig "/bin/zig") "build" "--help")
         ;; Only the shared tool: drop the empty project's own outputs.
         (copy-recursively "/tmp/zig-cache" #$output)))
   #:local-build? #f))

(define (package-zig pkg)
  "The Zig that PKG's zig-build-system arguments name, else snabb's."
  (let ((rest (memq #:zig (package-arguments pkg))))
    (if rest (cadr rest) zig-0.17)))

(define (with-warm-zig-cache pkg)
  "PKG, a zig-build-system package, with the maker cache copied into its
/tmp/zig-cache before anything runs Zig."
  (package
    (inherit pkg)
    (arguments
     (substitute-keyword-arguments (package-arguments pkg)
       ((#:phases phases '%standard-phases)
        #~(modify-phases #$phases
            (add-after 'configure 'warm-zig-cache
              (lambda _
                (copy-recursively #$(zig-maker-cache (package-zig pkg)) "/tmp/zig-cache" #:log (%make-void-port "w"))
                (for-each make-file-writable
                          (find-files "/tmp/zig-cache" #:directories? #t))))))))))

(zig-maker-cache)
