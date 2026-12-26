(define-module (engstrand features ane)
  #:use-module (engstrand features packages)
  #:use-module (engstrand features shepherd)
  #:use-module (engstrand packages ane-d)
  #:use-module (engstrand packages eko)
  #:use-module (engstrand packages omarchy-ane)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu services)
  #:use-module (gnu services base)
  #:use-module (guix gexp)
  #:export (feature-familiar-ane))

(define %ane-udev-service
  (udev-rules-service 'ane-accel
                      (udev-rule "70-ane-accel.rules"
                                 "SUBSYSTEM==\"accel\", GROUP=\"video\", MODE=\"0660\"\n")))

(define %ane-d-service
  (simple-service 'familiar-ane-d home-shepherd-service-type
    (list (home-forkexec-service
           'ane-d
           (list (file-append ane-d "/bin/ane-d") "serve")
           "Serve the M1 Neural Engine to eko (ane-d)."
           #:respawn-delay 5))))

(define (feature-familiar-ane)
  (feature-package-set
   'familiar-ane
   #:kernel-modules (list omarchy-ane-module)
   #:kernel-args '("ane.tq_bar_cache=1")
   #:system-services (list %ane-udev-service)
   #:home-packages (list eko ane-d)
   #:home-services (list %ane-d-service)))
