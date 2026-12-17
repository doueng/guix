(define-module (engstrand system builder-site)
  #:use-module (engstrand services tailscale)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand packages snabb)
  #:use-module (gnu packages admin)
  #:use-module (gnu services)
  #:use-module (gnu services shepherd)
  #:use-module (gnu system accounts)
  #:use-module (gnu system shadow)
  #:use-module (guix gexp)
  #:export (%builder-site-port
            %builder-site-services))

;; The builder's live status page: desktop/build/builder-site/status.bb serves
;; the page (index.html, built by malm's site/build.clj) and /status.json on
;; loopback, read-only and unprivileged; tailscale serve publishes it at
;; https://guix-builder.<tailnet>:10000.
(define %builder-site-port 8791)

(define %site
  (file-union "builder-site"
              `(("status.bb" ,(package-asset "desktop/build/builder-site/status.bb"))
                ("index.html" ,(package-asset "desktop/build/builder-site/index.html")))))

(define %accounts
  (list (user-group (name "builder-site") (system? #t))
        (user-account
         (name "builder-site")
         (group "builder-site")
         (system? #t)
         (comment "The builder's status page")
         (home-directory "/var/empty")
         (create-home-directory? #f)
         (shell (file-append shadow "/sbin/nologin")))))

(define %shepherd-services
  (list
   (shepherd-service
    (provision '(builder-site))
    (requirement '(networking))
    (documentation "The builder's live status page on loopback.")
    (respawn? #t)
    (respawn-limit #~'(5 . 60))
    (respawn-delay 2)
    (start #~(make-forkexec-constructor
              (list #$(file-append snabb "/bin/snabb")
                    #$(file-append %site "/status.bb") "serve"
                    "--port" #$(number->string %builder-site-port)
                    "--page" #$(file-append %site "/index.html"))
              #:user "builder-site"
              #:group "builder-site"
              #:directory "/"
              #:environment-variables '("HOME=/var/empty" "LANG=C.UTF-8")
              #:log-file "/var/log/builder-site.log"))
    (stop #~(make-kill-destructor)))
   (tailscale-one-shot 'builder-site-serve
                       "Publish the builder's status page on the tailnet over HTTPS (tailscale serve)."
                       "serve" "--bg" "--https=10000"
                       (format #f "http://127.0.0.1:~a" %builder-site-port))))

(define %builder-site-services
  (list (simple-service 'builder-site-accounts account-service-type %accounts)
        (simple-service 'builder-site-shepherd shepherd-root-service-type
                        %shepherd-services)))
