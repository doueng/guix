(use-modules (engstrand config)
             (engstrand packages zig)
             (engstrand system bootloader)
             (gnu bootloader)
             (gnu packages)
             (gnu system)
             (guix derivations)
             (guix gexp)
             (guix monads)
             (guix packages)
             (guix profiles)
             (guix store)
             (guix ui)
             (ice-9 ftw)
             (ice-9 match)
             (srfi srfi-1))

(define (parse-args args)
  (let loop ((rest args) (opts '()))
    (match rest
      (() opts)
      (("--dry-run" . more)
       (loop more (acons 'dry-run? #t opts)))
      (("--fast-only" . more)
       (loop more (acons 'fast-only? #t opts)))
      (("--with-builder" . more)
       (loop more (acons 'with-builder? #t opts)))
      (("--roots" dir . more)
       (loop more (acons 'roots dir opts)))
      (("--rev" rev . more)
       (loop more (acons 'rev rev opts)))
      (("--fast" csv . more)
       (loop more (acons 'fast (remove string-null? (string-split csv #\,)) opts)))
      ((flag . _)
       (leave (G_ "prebuild.scm: unknown option: ~a~%") flag)))))

(define (load-manifest-file file)
  (save-module-excursion
   (lambda ()
     (let ((m (make-fresh-user-module)))
       (for-each (lambda (mod) (module-use! m (resolve-interface mod)))
                 '((gnu) (gnu packages) (guix profiles)))
       (set-current-module m)
       (primitive-load file)))))

(define (manifest-files)
  (let* ((top (if (file-exists? "manifests")
                  (map (lambda (f) (string-append "manifests/" f))
                       (filter (lambda (f) (string-suffix? ".scm" f))
                               (or (scandir "manifests") '())))
                  '()))
         (legacy (if (file-exists? "desktop/build")
                     (filter-map (lambda (d)
                                   (let ((p (string-append "desktop/build/" d "/manifest.scm")))
                                     (and (not (member d '("." "..")))
                                          (file-exists? p)
                                          p)))
                                 (or (scandir "desktop/build") '()))
                     '())))
    (sort (append top legacy) string<?)))

(define (manifest-label file)
  (if (string-prefix? "manifests/" file)
      (string-append "manifest-"
                     (basename file ".scm"))
      (string-append "manifest-"
                     (basename (dirname file)))))

(define (checkout-package-obj name)
  (let ((mod (resolve-interface `(engstrand packages ,(string->symbol name)))))
    (module-ref mod (string->symbol name))))

(define (checkout-package? name)
  (search-path %load-path (string-append "engstrand/packages/" name ".scm")))

(define (hot-input-objects)
  (let* ((kernel (operating-system-kernel %familiar-os))
         (dwarves-p (find (lambda (entry)
                            (and (pair? entry)
                                 (pair? (cdr entry))
                                 (package? (cadr entry))
                                 (string=? (package-name (cadr entry)) "dwarves-parallel")))
                          (package-native-inputs kernel))))
    (filter cdr
            `(("hot-linux-source" . ,(package-source kernel))
              ("hot-linux-kernel" . ,kernel)
              ("hot-dwarves-parallel" . ,(and dwarves-p (cadr dwarves-p)))
              ("hot-zig-0.17" . ,zig-0.17)
              ("hot-zig-cache" . ,zig-cache)))))

(define (builder-os-obj)
  (let ((mod (resolve-interface '(engstrand system builder))))
    ((module-ref mod 'make-builder-os) #:bootstrap? #f)))

(define (drv-outputs drv)
  (map cdr (derivation->output-paths drv)))

(define (drv-missing? store drv)
  (any (lambda (out) (not (valid-path? store out)))
       (drv-outputs drv)))

(define (register-root! store dir link-name target)
  (let ((link (string-append dir "/" link-name)))
    (unless (equal? (false-if-exception (readlink link)) target)
      (let ((tmp (string-append link ".tmp." (number->string (getpid)))))
        (false-if-exception (delete-file tmp))
        (symlink target tmp)
        (rename-file tmp link)))
    (add-indirect-root store link)
    link))

(define (register-valid-target-roots! store roots rev pairs)
  (when (and roots rev)
    (for-each
     (lambda (p)
       (false-if-exception
        (let ((out (derivation->output-path (cdr p))))
          (when (valid-path? store out)
            (register-root! store roots (string-append (car p) "-" rev) out)))))
     pairs)))

(define (register-valid-hot-roots! store roots pairs)
  (when roots
    (for-each
     (lambda (p)
       (for-each
        (match-lambda
          ((output . out)
           (false-if-exception
            (when (valid-path? store out)
              (let ((name (if (string=? output "out")
                              (car p)
                              (string-append (car p) "-" output))))
                (register-root! store roots name out))))))
        (derivation->output-paths (cdr p))))
     pairs)))

(define (lower-pairs store pairs)
  (run-with-store store
    (with-monad %store-monad
      (let loop ((rest pairs) (acc '()))
        (match rest
          (() (return (reverse acc)))
          (((label . mval) . more)
           (mlet %store-monad ((drv mval))
             (loop more (cons (cons label drv) acc)))))))))

(define (build-and-report! store roots rev dry-run? fast-names fast-only? with-builder?)
  (set-build-options store
                     #:use-substitutes? #t
                     #:fallback? #t
                     #:keep-going? #t)
  (let* ((fast-drvs (if (pair? fast-names)
                        (lower-pairs store
                                     (map (lambda (n)
                                            (cons (string-append "pkg-" n)
                                                  (lower-object (checkout-package-obj n))))
                                          (filter checkout-package? fast-names)))
                        '()))
         (fast-missing (filter (lambda (p) (drv-missing? store (cdr p))) fast-drvs)))
    (when (pair? fast-missing)
      (if dry-run?
          (for-each (lambda (p)
                      (format #t "PREBUILD_WOULD_BUILD ~a ~a~%" (car p) (derivation-file-name (cdr p))))
                    fast-missing)
          (begin
            (dynamic-wind
              (lambda () #f)
              (lambda ()
                (build-derivations store (map cdr fast-missing)))
              (lambda ()
                (register-valid-target-roots! store roots rev fast-drvs)))
            (for-each (lambda (p)
                        (for-each (lambda (out)
                                    (format #t "PREBUILD_FAST ~a~%" out))
                                  (drv-outputs (cdr p))))
                      fast-missing))))
    (when (and fast-only? (not dry-run?))
      (register-valid-target-roots! store roots rev fast-drvs)
      (for-each (lambda (p)
                  (format #t "PREBUILD_ROOT ~a~%" (derivation->output-path (cdr p))))
                fast-drvs)
      (format #t "PREBUILD_STATUS ~a~%" (if (null? fast-missing) "noop" "built"))
      (exit 0))
    (let* ((core-specs
            `(("system" . ,(operating-system-derivation %familiar-os))
              ("bootloader" . ,(lower-object
                                (bootloader-package
                                 (bootloader-configuration-bootloader %familiar-bootloader-config))))
              ("home" . ,(lower-object %familiar-home))))
           (extra-specs
            (append
             (map (lambda (f)
                    (cons (manifest-label f)
                          (profile-derivation (load-manifest-file f))))
                  (manifest-files))
             (if with-builder?
                 `(("builder" . ,(operating-system-derivation (builder-os-obj))))
                 '())))
           (hot-specs (map (lambda (p) (cons (car p) (lower-object (cdr p))))
                           (hot-input-objects)))
           (core-targets (lower-pairs store core-specs))
           (extra-targets (lower-pairs store extra-specs))
           (targets (append core-targets extra-targets))
           (hots (lower-pairs store hot-specs))
           (core-missing (filter (lambda (p) (drv-missing? store (cdr p)))
                                 (append core-targets hots)))
           (extra-missing (filter (lambda (p) (drv-missing? store (cdr p)))
                                  extra-targets))
           (missing (append core-missing extra-missing)))
      (cond
       (dry-run?
        (for-each (lambda (p)
                    (format #t "PREBUILD_TARGET ~a ~a~%" (car p) (derivation->output-path (cdr p))))
                  targets)
        (for-each (lambda (p)
                    (format #t "PREBUILD_HOT ~a ~a~%" (car p) (derivation->output-path (cdr p))))
                  hots)
        (for-each (lambda (p)
                    (format #t "PREBUILD_WOULD_BUILD ~a ~a~%" (car p) (derivation-file-name (cdr p))))
                  missing)
        (format #t "PREBUILD_STATUS ~a~%" (if (null? missing) "noop" "would-build")))
       ((and (null? missing) (null? fast-missing))
        (register-valid-target-roots! store roots rev targets)
        (register-valid-hot-roots! store roots hots)
        (for-each (lambda (p)
                    (format #t "PREBUILD_ROOT ~a~%" (derivation->output-path (cdr p))))
                  targets)
        (format #t "PREBUILD_STATUS noop~%"))
       (else
        (dynamic-wind
          (lambda ()
            ;; Protect any targets/hots already present in the store before starting.
            (register-valid-target-roots! store roots rev targets)
            (register-valid-hot-roots! store roots hots))
          (lambda ()
            (when (pair? core-missing)
              (build-derivations store (map cdr core-missing)))
            ;; Root core laptop targets and hot inputs before manifests/builder run so
            ;; an hourly GC or a later manifest/builder failure never loses them.
            (register-valid-target-roots! store roots rev core-targets)
            (register-valid-hot-roots! store roots hots)
            (when (pair? extra-missing)
              (build-derivations store (map cdr extra-missing))))
          (lambda ()
            ;; On both success and mid-phase failure, root every target/hot output
            ;; already in /gnu/store so retries never rebuild it.
            (register-valid-target-roots! store roots rev targets)
            (register-valid-hot-roots! store roots hots)))
        (for-each (lambda (p)
                    (format #t "PREBUILD_ROOT ~a~%" (derivation->output-path (cdr p))))
                  targets)
        (format #t "PREBUILD_STATUS built~%"))))))

(with-error-handling
  (let* ((opts (parse-args (cdr (command-line))))
         (dry-run? (assoc-ref opts 'dry-run?))
         (fast-only? (assoc-ref opts 'fast-only?))
         (with-builder? (assoc-ref opts 'with-builder?))
         (roots (assoc-ref opts 'roots))
         (rev (assoc-ref opts 'rev))
         (fast (or (assoc-ref opts 'fast) '())))
    (with-store store
      (build-and-report! store roots rev dry-run? fast fast-only? with-builder?))))
