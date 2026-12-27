(define-module (engstrand packages fast-relocs)
  #:use-module (gnu packages guile)
  #:use-module (gnu packages python)
  #:use-module (guix gexp)
  #:use-module (guix packages)
  #:use-module (guix utils)
  #:use-module (ice-9 match)
  #:export (with-relr
            with-fast-relocs
            python-fast
            guile-3.0-fast
            guile-3.0-latest-fast
            fast-relocs-package))

(define %relr-ldflags "-Wl,-z,pack-relative-relocs")
(define %fast-relocs-cflags "-fno-semantic-interposition -fno-plt")
(define %fast-relocs-ldflags "-Wl,-Bsymbolic-functions -Wl,-z,pack-relative-relocs")

(define (augment-configure-flag flags prefix extra)
  "Return a gexp over FLAGS that appends EXTRA to any entry starting with
PREFIX (e.g. \"LDFLAGS=\"), preserving existing values and avoiding duplicate
tokens."
  #~(map (lambda (flag)
           (if (and (string? flag)
                    (string-prefix? #$prefix flag)
                    (not (string-contains flag #$extra)))
               (string-append flag " " #$extra)
               flag))
         #$flags))

(define (add-env-flags-phase phase-name env-var prefix extra default-base)
  "Return a phase-modification snippet adding PHASE-NAME before 'configure that
appends EXTRA to ENV-VAR unless #:configure-flags already overrides PREFIX.
Seeds with DEFAULT-BASE when ENV-VAR is unset so autoconf packages do not
silently drop optimization flags."
  #~(add-before 'configure '#$phase-name
      (lambda* (#:key (configure-flags '()) #:allow-other-keys)
        (let ((overridden?
               (let loop ((xs configure-flags))
                 (and (pair? xs)
                      (or (and (string? (car xs))
                               (string-prefix? #$prefix (car xs)))
                          (loop (cdr xs)))))))
          (unless overridden?
            (let ((cur (getenv #$env-var)))
              (cond
               ((and cur (string-contains cur #$extra)) #t)
               ((and cur (not (string-null? cur)))
                (setenv #$env-var (string-append cur " " #$extra)))
               (#$default-base
                (setenv #$env-var (string-append #$default-base " " #$extra)))
               (else
                (setenv #$env-var #$extra)))))))))

(define (with-relr pkg)
  "Tier A transformation: enable DT_RELR packed relative relocations on PKG
without changing ABI, interposition semantics, dlopen, or Guix graft support."
  (package/inherit pkg
    (arguments
     (substitute-keyword-arguments (package-arguments pkg)
       ((#:configure-flags flags #~'())
        (augment-configure-flag flags "LDFLAGS=" %relr-ldflags))
       ((#:phases phases '%standard-phases)
        #~(modify-phases #$phases
            #$(add-env-flags-phase 'enable-dt-relr "LDFLAGS" "LDFLAGS="
                                   %relr-ldflags #f)))))))

(define (with-fast-relocs pkg)
  "Tier B transformation: enable DT_RELR, -Wl,-Bsymbolic-functions, and
-fno-semantic-interposition on verified-safe shared-library packages."
  (package/inherit pkg
    (arguments
     (substitute-keyword-arguments (package-arguments pkg)
       ((#:configure-flags flags #~'())
        (augment-configure-flag
         (augment-configure-flag flags "CFLAGS=" %fast-relocs-cflags)
         "LDFLAGS=" %fast-relocs-ldflags))
       ((#:phases phases '%standard-phases)
        #~(modify-phases #$phases
            #$(add-env-flags-phase 'enable-fast-relocs-cflags "CFLAGS" "CFLAGS="
                                   %fast-relocs-cflags "-g -O2")
            #$(add-env-flags-phase 'enable-fast-relocs-ldflags "LDFLAGS" "LDFLAGS="
                                   %fast-relocs-ldflags #f)))))))

(define python-fast
  (hidden-package (with-fast-relocs python)))

(define guile-3.0-fast
  (hidden-package (with-fast-relocs guile-3.0)))

(define guile-3.0-latest-fast
  (hidden-package (with-fast-relocs guile-3.0-latest)))

(define %fast-relocs-packages
  `((,(cons (package-name python) (package-version python))
     . ,python-fast)
    (,(cons (package-name guile-3.0-latest) (package-version guile-3.0-latest))
     . ,guile-3.0-latest-fast)))

(define (replace-fast-relocs pkg)
  (or (assoc-ref %fast-relocs-packages
                 (cons (package-name pkg) (package-version pkg)))
      pkg))

(define (fast-relocs-package item)
  "Return the fast-relocs build of package ITEM (or (PKG OUTPUT) spec), or ITEM."
  (match item
    ((? package? pkg) (replace-fast-relocs pkg))
    (((? package? pkg) (? string? out)) (list (replace-fast-relocs pkg) out))
    (_ item)))
