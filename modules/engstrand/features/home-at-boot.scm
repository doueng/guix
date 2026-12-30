(define-module (engstrand features home-at-boot)
  #:use-module (engstrand features packages)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand topology)
  #:use-module (gnu packages bash)
  #:use-module (gnu packages guile)
  #:use-module (gnu packages linux)
  #:use-module (gnu services)
  #:use-module (gnu services shepherd)
  #:use-module (guix gexp)
  #:export (feature-familiar-home-at-boot))

;; elogind's linger makes /run/user/UID at boot but starts nothing in it.
(define %user-home-shepherd-service
  (simple-service 'user-home-shepherd shepherd-root-service-type
    (list (shepherd-service
           (documentation "Start the user's Home Shepherd at boot, before any login.")
           (provision '(user-home-shepherd))
           (requirement '(elogind user-processes user-homes))
           (one-shot? #t)
           ;; capsh, because spawn-command's #:user drops the supplementary groups
           ;; that PipeWire, camera-denoise and ane-d need, and Guix's util-linux
           ;; has no setpriv.
           (start #~(lambda _
                      (zero? (spawn-command
                              (list #$(file-append libcap "/sbin/capsh")
                                    #$(string-append "--user=" %user)
                                    (string-append "--shell=" #$(file-append guile-3.0 "/bin/guile"))
                                    "--" "--no-auto-compile"
                                    #$(package-asset "desktop/build/greeter/home-at-boot.scm"))
                              #:environment-variables
                              (list #$(string-append "HOME=" %home-dir)
                                    #$(string-append "USER=" %user)
                                    #$(string-append "LOGNAME=" %user)
                                    (string-append "SHELL=" #$(file-append bash "/bin/bash"))
                                    (string-append "PATH=" #$(file-append bash "/bin"))
                                    "TERM=linux")
                              #:directory #$%home-dir
                              ;; pam_limits gives a login the same (perf.scm);
                              ;; PID 1's own hard limit is 4096 open files.
                              #:resource-limits '((nofile 1024 1048576))
                              #:log-file "/var/log/user-home-shepherd.log"))))))))

(define (feature-familiar-home-at-boot)
  (feature-package-set
   'familiar-home-at-boot
   #:system-services (list %user-home-shepherd-service)))
