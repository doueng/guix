(define-module (engstrand features touchid)
  #:use-module (engstrand asahi touchid)
  #:use-module (engstrand features packages)
  #:use-module (gnu services)
  #:export (feature-familiar-touchid))

(define (feature-familiar-touchid)
  (feature-package-set
   'familiar-touchid
   #:kernel-args (if (touchid-kernel?) %touchid-os-uuid-args '())
   #:system-services
   (append (list %ptrace-hardening-sysctl
                 %mesa-calibration-activation)
           (if (biogate?)
               (list (service biogate-service-type)
                     (service cap-execd-service-type)
                     (service bio-ssh-agent-service-type))
               '())
           (if (touchid-kernel?)
               (list (service apple-sep-loader-service-type))
               '()))
   #:home-services
   (if (biogate?)
       (list (service home-bio-ssh-agent-service-type))
       '())))
