;; make switch's Home activation (T465).
;;
;;   guix repl -- desktop/build/switch/activate-home.scm PROFILE HOME
;;
;; What guix home reconfigure does once it has built HOME, without its second
;; evaluation of the config: refuse a channel downgrade, make HOME a new
;; generation of PROFILE and run its activate script (guix/scripts/home.scm).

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
