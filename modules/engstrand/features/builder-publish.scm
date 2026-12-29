(define-module (engstrand features builder-publish)
  #:use-module (engstrand features packages)
  #:use-module (gnu services)
  #:use-module (gnu services base)
  #:use-module (gnu services web)
  #:export (feature-familiar-builder-publish))

(define %publish-cache-ttl (* 2 3600))
(define %publish-backend-port 8081)

;; guix-publish hardcodes SO_SNDBUF=208 KiB (guix/scripts/publish.scm), which
;; locks sk_sndbuf on Linux and disables TCP send-buffer autotuning (~6 MB/s cap
;; over 44 ms Tailscale RTT). Front it with nginx on :8080 so loopback absorbs
;; the fixed send buffer while nginx streams over tailscale0 with full kernel
;; TCP autotuning.
(define %builder-publish-service
  (service guix-publish-service-type
           (guix-publish-configuration
            (host "127.0.0.1")
            (port %publish-backend-port)
            (compression '(("zstd" 3)))
            (cache #f)
            (ttl %publish-cache-ttl)
            (negative-ttl 60))))

(define %builder-publish-nginx-service
  (service nginx-service-type
           (nginx-configuration
            (shepherd-requirement '(guix-publish))
            (global-directives '((worker_processes . auto)
                                 (events . ())))
            (upstream-blocks
             (list (nginx-upstream-configuration
                    (name "guix-publish")
                    (servers (list (string-append "127.0.0.1:"
                                                  (number->string %publish-backend-port))))
                    (extra-content '("keepalive 16;")))))
            (server-blocks
             (list (nginx-server-configuration
                    (listen '("8080" "[::]:8080"))
                    (server-name (list 'default))
                    (root "")
                    (index '())
                    (raw-content '("access_log off;"
                                   "gzip off;"
                                   "sendfile on;"
                                   "tcp_nopush on;"
                                   "tcp_nodelay on;"
                                   "keepalive_timeout 65;"))
                    (locations
                     (list (nginx-location-configuration
                            (uri "/")
                            (body '("proxy_pass http://guix-publish;"
                                    "proxy_http_version 1.1;"
                                    "proxy_set_header Connection \"\";"
                                    "proxy_set_header Host $host;"
                                    "proxy_buffering on;"
                                    "proxy_buffers 16 128k;"
                                    "proxy_buffer_size 64k;"
                                    "proxy_busy_buffers_size 256k;"
                                    "proxy_max_temp_file_size 0;"
                                    "proxy_read_timeout 600s;"
                                    "send_timeout 600s;")))))))))))

(define (feature-familiar-builder-publish)
  (feature-package-set
   'familiar-builder-publish
   #:builder-services (list %builder-publish-service
                            %builder-publish-nginx-service)))
