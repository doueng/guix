(define-module (engstrand config)
  #:use-module (engstrand features agent-control)
  #:use-module (engstrand features varv)
  #:use-module (engstrand features builder-alert)
  #:use-module (engstrand features chrome-extensions)
  #:use-module (engstrand features desktop)
  #:use-module (engstrand features development)
  #:use-module (engstrand features disk)
  #:use-module (engstrand features dotfiles)
  #:use-module (engstrand features editor)
  #:use-module (engstrand features input)
  #:use-module (engstrand features jj-tidy)
  #:use-module (engstrand features jobhunt)
  #:use-module (engstrand features obs)
  #:use-module (engstrand features packages)
  #:use-module (engstrand features remote-access)
  #:use-module (engstrand features second-brain)
  #:use-module (engstrand features shepherd)
  #:use-module (engstrand features shell)
  #:use-module (engstrand features socratic)
  #:use-module (engstrand features system-design-prep)
  #:use-module (engstrand features tailscale)
  #:use-module (engstrand features terminal-mux)
  #:use-module (engstrand features video)
  #:use-module (engstrand features view)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand system asahi)
  #:use-module (engstrand system sudoers)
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

(define %features
  (list (feature-familiar-desktop)
        (feature-familiar-video)
        (feature-familiar-shell)
        (feature-familiar-editor)
        (feature-familiar-development)
        (feature-familiar-terminal-mux)
        (feature-familiar-varv)
        (feature-familiar-builder-alert)
        (feature-familiar-second-brain)
        (feature-familiar-jobhunt)
        (feature-familiar-jj-tidy)
        (feature-familiar-system-design-prep)
        (feature-familiar-socratic)
        (feature-familiar-chrome-extensions)
        (feature-familiar-view)
        (feature-familiar-dotfiles)
        (feature-familiar-input)
        (feature-familiar-obs)
        (feature-familiar-disk)
        (feature-familiar-agent-control)
        (feature-familiar-tailscale)
        (feature-familiar-remote-access)))

(define %familiar-home-packages
  (features->home-packages %features))

;; Guix System and Guix Home are decoupled: `make home` activates user packages
;; and services without sudo and survives reboots; `make switch` handles only
;; system-level changes (kernel, bootloader, udev, sudoers, system daemons).
(define %familiar-os
  (let ((base (make-base-os #:root-uuid %root-uuid
                            #:esp-uuid %esp-uuid
                            #:channels (primitive-load
                                        (string-append %repo-dir "/channels.scm")))))
    (operating-system
      (inherit base)
      ;; Managed via sudoers-service-type so features can extend /etc/sudoers.
      (sudoers-file #f)
      (users
       (cons (user-account
              (name "engstrand")
              (group "users")
              (supplementary-groups '("wheel" "netdev" "audio" "video"))
              (comment "Engstrand")
              (home-directory "/home/engstrand"))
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
                            (shepherd shepherd-1.0)
                            ;; TODO(T315): drop once elogind linger is on (Guix bug
                            ;; 76998, PR 12720); see docs/shepherd-multi-login.html.
                            (services (list %retire-stale-shepherds-service)))))
            (features->home-services %features)
            %base-home-services))))
