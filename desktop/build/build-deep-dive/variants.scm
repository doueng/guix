;; T388 prototype: a checkout's own package next to the same package with
;; the warm Zig cache (warm-zig.scm), so both build from the same source.
;;
;;   PROJECT=tern VARIANT=base|warm|warm-notest NONCE=1 \
;;     guix build -L desktop/build/build-deep-dive -f desktop/build/build-deep-dive/variants.scm
;;
;; PROJECT names a checkout under ~/projects (tern, segel, virke) or roder
;; (this repo's desktop/build/roder, through the channel's module); NONCE
;; goes into a no-op phase, so a fresh run builds again instead of hitting
;; the store.  warm-notest also turns off the check phase, whose test build
;; repeats what check.sh already ran.
(eval-when (expand load eval)
  (let ((file (current-filename)))
    (when file (add-to-load-path (dirname file)))))
(use-modules (guix gexp)
             (guix packages)
             (guix utils)
             (warm-zig))

(define project (or (getenv "PROJECT") "tern"))
(define variant (or (getenv "VARIANT") "base"))
(define nonce (or (getenv "NONCE") "0"))

(define base
  (if (string=? project "roder")
      (@ (engstrand packages roder) roder)
      (primitive-load (string-append (passwd:dir (getpwuid (getuid)))
                                     "/projects/" project "/guix.scm"))))

(define (with-nonce pkg)
  (package
    (inherit pkg)
    (arguments
     (substitute-keyword-arguments (package-arguments pkg)
       ((#:phases phases '%standard-phases)
        #~(modify-phases #$phases
            (add-before 'unpack 'nonce
              (lambda _ (format #t "nonce ~a ~a~%" #$nonce #$variant)))))))))

(define (without-tests pkg)
  (package
    (inherit pkg)
    (arguments
     (append (list #:tests? #f)
             (strip-keyword-arguments '(#:tests?) (package-arguments pkg))))))

(with-nonce
 (cond ((string=? variant "warm") (with-warm-zig-cache base))
       ((string=? variant "warm-notest") (without-tests (with-warm-zig-cache base)))
       (else base)))