(define-module (engstrand config)
  #:use-module (engstrand features packages)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand system asahi)
  #:use-module (engstrand system sudoers)
  #:use-module (engstrand topology)
  #:use-module (gnu)
  #:use-module (gnu home)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu packages admin)
  #:use-module (guix channels)
  #:export (%familiar-os
            %familiar-home
            %familiar-home-packages))

(define %root-uuid "c4f25409-b1a5-4ef0-8ac9-8e75f011668c")
(define %esp-uuid "5CDF-1DF4")

;; Dendritic auto-discovery: every non-helper file under modules/engstrand/features/
;; owns one cross-cutting feature across kernel, laptop OS, laptop Home, and builder OS.
(define %features (discover-features))

(define %familiar-home-packages
  (features->home-packages %features))

(define %familiar-os
  (let ((base (make-base-os #:root-uuid %root-uuid
                            #:esp-uuid %esp-uuid
                            #:features %features
                            #:channels (primitive-load
                                        (string-append %repo-dir "/channels.scm")))))
    (operating-system
      (inherit base)
      (sudoers-file #f)
      (users
       (cons (user-account
              (name %user)
              (group "users")
              (supplementary-groups '("wheel" "netdev" "audio" "video" "kvm"))
              (comment "Engstrand")
              (home-directory %home-dir))
             (operating-system-users base)))
      (services
       (append (list (service sudoers-service-type))
               (features->system-services %features)
               (operating-system-user-services base))))))

(define %familiar-home
  (home-environment
   (services
    (append (list (service home-shepherd-service-type
                           (home-shepherd-configuration
                            (shepherd shepherd-1.0))))
            (features->home-services %features)
            %base-home-services))))
