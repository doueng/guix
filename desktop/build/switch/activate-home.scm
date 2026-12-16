(use-modules (gnu home services)
             ((guix build utils) #:select (switch-symlinks))
             (guix profiles)
             (guix scripts system reconfigure)
             (guix ui)
             (ice-9 match))

(define (activate profile home)
  (check-forward-update ensure-forward-reconfigure
                        #:current-channels (home-provenance profile))
  (let ((generation (generation-file-name profile (+ 1 (generation-number profile)))))
    (switch-symlinks generation home)
    (switch-symlinks profile generation)
    (setenv "GUIX_NEW_HOME" home)
    (primitive-load (string-append home "/activate"))
    (setenv "GUIX_NEW_HOME" #f)))

(with-error-handling
  (match (command-line)
    ((_ profile home) (activate profile home))
    (_ (leave (G_ "usage: activate-home.scm PROFILE HOME~%")))))
