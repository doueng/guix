(define-module (engstrand system bazel-sandbox)
  #:use-module (gnu packages base)
  #:use-module (gnu services)
  #:use-module (gnu services base)
  #:use-module (guix gexp)
  #:export (%bazel-sandbox-service))

;; Bazel decides whether linux-sandbox works by running /bin/true in it.  Guix has
;; only /bin/sh, so without this link Bazel falls back to processwrapper-sandbox, which
;; isolates neither mounts, processes nor the network, and says so only in java.log.
(define %bazel-sandbox-service
  (simple-service 'bazel-sandbox-probe special-files-service-type
                  `(("/bin/true" ,(file-append coreutils "/bin/true")))))
