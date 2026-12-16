;; guix repl does not auto-compile, so a .go that guix build left in ~/.cache/guile
;; for a module changed since then only earns a "newer than compiled" note.  Skip
;; that cache and interpret the modules: Guix's own come compiled from the store.
(set! %fresh-auto-compile #t)

(use-modules (engstrand config)
             (gnu services)
             (gnu services base)
             (gnu services shepherd)
             (gnu services sysctl)
             (gnu system)
             (gnu system file-systems)
             (ice-9 match)
             (srfi srfi-1))

(define os %familiar-os)

(define (folded type)
  (service-value (fold-services (operating-system-services os)
                                #:target-type type)))

;; mount(8) converts these words into flags; Guix's initrd does not.
(define %flag-words
  '(("ro" . read-only) ("bind" . bind-mount) ("nosuid" . no-suid)
    ("nodev" . no-dev) ("noexec" . no-exec) ("noatime" . no-atime)
    ("nodiratime" . no-diratime) ("strictatime" . strict-atime)
    ("lazytime" . lazy-time) ("remount" . remount)
    ("rw" . #f) ("relatime" . #f) ("defaults" . #f)))

(define (flag-words fs)
  (filter (lambda (word) (assoc word %flag-words))
          (string-split (or (file-system-options fs) "") #\,)))

(format #t "substitute-urls ~s~%"
        (guix-configuration-substitute-urls (folded guix-service-type)))
(format #t "sysctl ~s~%"
        (sysctl-configuration-settings (folded sysctl-service-type)))
(format #t "shepherd ~s~%"
        (sort (map (compose symbol->string shepherd-service-canonical-name)
                   (shepherd-configuration-services
                    (folded shepherd-root-service-type)))
              string<?))

;; A #f in a profile, such as an (and cond pkg) or a package whose checkout
;; is missing, fails deep in gexp lowering as struct-vtable #f.  Name it here.
;; make runs this with HOME=/var/empty, catching accidental $HOME assumptions.
(define (profile-errors where packages)
  (filter-map
   (lambda (entry index)
     (match entry
       ((? struct?) #f)
       (((? struct?) (? string?)) #f)
       (_ (format #f "~a package ~a of ~a is ~s, not a package or file-like"
                  where index (length packages) entry))))
   packages (iota (length packages))))

(define errors
  (append
   (profile-errors "Home" %familiar-home-packages)
   (profile-errors "system" (operating-system-packages os))
   ;; Features add #:system-packages via profile-service-type, not operating-system-packages.
   (profile-errors "system-profile" (folded profile-service-type))
   (filter-map
    (lambda (fs)
      (match (flag-words fs)
        (() #f)
        (words
         (format #f "~a: options ~s are mount(8) flags; use (flags '~s)"
                 (file-system-mount-point fs) words
                 (filter-map (lambda (word) (assoc-ref %flag-words word)) words)))))
    (operating-system-file-systems os))))

(for-each (lambda (fs)
            (format #t "file-system ~a ~s ~s~%" (file-system-mount-point fs)
                    (file-system-flags fs) (file-system-options fs)))
          (operating-system-file-systems os))
(for-each (lambda (error) (format (current-error-port) "error: ~a~%" error)) errors)
(exit (null? errors))
