;; guix system delete-generations looks up the bootloader only in pulled channels
;; (not -L), which fails for custom bootloaders from modules/.
(use-modules (engstrand system bootloader)
             (gnu bootloader)
             (gnu system)
             (guix config)
             (guix derivations)
             (guix gexp)
             (guix monads)
             (guix profiles)
             (guix store)
             (guix ui)
             (guix scripts package)
             (guix scripts system)
             (guix scripts system reconfigure)
             (ice-9 match)
             (srfi srfi-1))

(define %system-profile
  ;; As guix system defines it, without exporting it.
  (string-append %state-directory "/profiles/system"))

(define %keep 0)

(define (old-generations profile pattern)
  (let* ((numbers (sort (generation-numbers profile) >))
         (spared (cons (generation-number profile)
                       (list-head numbers (min %keep (length numbers))))))
    (remove (lambda (n) (memv n spared))
            (or (matching-generations pattern profile #:duration-relation >) '()))))

(define (report dry? what numbers)
  (format #t "~a~a: ~a~%" (if dry? "would delete " "deleting ") what
          (if (null? numbers) "nothing" numbers)))

(define (local-eval exp)
  (mlet* %store-monad ((lowered (lower-gexp exp))
                       (_ (built-derivations (lowered-gexp-inputs lowered))))
    (let ((path %load-path)
          (compiled %load-compiled-path))
      (dynamic-wind
        (lambda ()
          (set! %load-path (lowered-gexp-load-path lowered))
          (set! %load-compiled-path (lowered-gexp-load-compiled-path lowered)))
        (lambda () (return (primitive-eval (lowered-gexp-sexp lowered))))
        (lambda ()
          (set! %load-path path)
          (set! %load-compiled-path compiled))))))

(define (system-bootloader-configuration)
  (let* ((bootloader-config %familiar-bootloader-config)
         (name (bootloader-name (bootloader-configuration-bootloader bootloader-config)))
         (current (boot-parameters-bootloader-name
                   (read-boot-parameters-file %system-profile))))
    (unless (eq? name current)
      (leave (G_ "%familiar-bootloader-config uses bootloader ~a but the current system uses ~a~%")
             name current))
    bootloader-config))

(define (boot-menu bootloader-config kept)
  (let* ((bootloader (bootloader-configuration-bootloader bootloader-config))
         (params (first (profile-boot-parameters %system-profile
                                                 (list (generation-number %system-profile))))))
    (lower-object
     ((bootloader-configuration-file-generator bootloader)
      bootloader-config
      (cons (boot-parameters->menu-entry params)
            (boot-parameters-bootloader-menu-entries params))
      #:locale (boot-parameters-locale params)
      #:store-crypto-devices (boot-parameters-store-crypto-devices params)
      #:store-directory-prefix (boot-parameters-store-directory-prefix params)
      #:old-entries (map boot-parameters->menu-entry
                         (profile-boot-parameters %system-profile kept))))))

(define (delete-system-generations dry? pattern)
  (let* ((bootloader-config (system-bootloader-configuration))
         (doomed (old-generations %system-profile pattern))
         (current (generation-number %system-profile))
         (kept (remove (lambda (n) (or (= n current) (memv n doomed)))
                       (reverse (generation-numbers %system-profile)))))
    (report dry? "system generations" doomed)
    (with-store store
      (let ((bootcfg (run-with-store store
                       (mlet %store-monad ((bootcfg (boot-menu bootloader-config kept)))
                         (mbegin %store-monad
                           (built-derivations (list bootcfg))
                           (return bootcfg))))))
        (format #t "boot menu: ~a for generation ~a, old entries ~a~%"
                (derivation->output-path bootcfg) current kept)
        (unless dry?
          (delete-generations store %system-profile doomed)
          (run-with-store store
            (install-bootloader local-eval bootloader-config bootcfg
                                #:run-installer? #f)))))))

(define (delete-profile-generations dry? profile pattern)
  (let ((doomed (old-generations profile pattern)))
    (report dry? (string-append profile " generations") doomed)
    (unless dry?
      (with-store store
        (delete-generations store profile doomed)))))

(define (run args)
  (match args
    (("--keep" n . rest)
     (let ((k (string->number n)))
       (unless (and (integer? k) (not (negative? k)))
         (leave (G_ "--keep expects a non-negative integer, got ~s~%") n))
       (set! %keep k)
       (run rest)))
    (("--dry-run" . rest)
     (match rest
       (("system" pattern) (delete-system-generations #t pattern))
       (("profile" profile pattern) (delete-profile-generations #t profile pattern))))
    (("system" pattern) (delete-system-generations #f pattern))
    (("profile" profile pattern) (delete-profile-generations #f profile pattern))))

(with-error-handling
  (run (cdr (command-line))))
