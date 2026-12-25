(define-module (engstrand system bazel-cache)
  #:use-module (engstrand packages bazel)
  #:use-module (gnu packages admin)
  #:use-module (gnu services)
  #:use-module (gnu services shepherd)
  #:use-module (gnu system accounts)
  #:use-module (gnu system shadow)
  #:use-module (guix gexp)
  #:export (%bazel-cache-http-port
            %bazel-cache-grpc-port
            %bazel-cache-max-size-gib
            %bazel-cache-r2-local-gib
            %bazel-cache-r2-config
            %bazel-cache-dir
            %bazel-cache-services))

;; Shared Bazel REAPI v2 gRPC + HTTP remote cache on guix-builder, admitted
;; only over tailscale0 (modules/engstrand/builder/nftables.conf).  Laptop
;; shells and varv Workers point --remote_cache=grpc://guix-builder.<tailnet>:9092
;; with --remote_local_fallback so every .jj-workspace shares one warm cache.
(define %bazel-cache-http-port 9090)
(define %bazel-cache-grpc-port 9092)
;; Local NVMe cap stays at 6 GiB without R2 because the 75.7 GB disk must keep
;; 25 GB free for builder-prebuild.  When /etc/bazel-cache/r2.yaml is present
;; (Cloudflare R2 S3 backend, mode 0600, owned by bazel-cache), the hot local
;; NVMe LRU shrinks to 3 GiB while cold CAS/AC blobs live in R2 at $0 egress.
(define %bazel-cache-max-size-gib 6)
(define %bazel-cache-r2-local-gib 3)
(define %bazel-cache-r2-config "/etc/bazel-cache/r2.yaml")
(define %bazel-cache-dir "/var/cache/bazel-remote")

(define %accounts
  (list (user-group (name "bazel-cache") (system? #t))
        (user-account
         (name "bazel-cache")
         (group "bazel-cache")
         (system? #t)
         (comment "Bazel remote build cache (bazel-remote)")
         (home-directory "/var/empty")
         (create-home-directory? #f)
         (shell (file-append shadow "/sbin/nologin")))))

(define %activation
  (with-imported-modules '((guix build utils))
    #~(begin
        (use-modules (guix build utils))
        (let ((dir #$%bazel-cache-dir)
              (etc-dir (dirname #$%bazel-cache-r2-config))
              (user (getpwnam "bazel-cache")))
          (for-each (lambda (d)
                      (mkdir-p d)
                      (chown d (passwd:uid user) (passwd:gid user))
                      (chmod d #o750))
                    (list dir etc-dir))))))

(define %bazel-cache-launcher
  (program-file "bazel-cache-launch"
    #~(let* ((r2-cfg #$%bazel-cache-r2-config)
             (bin #$(file-append bazel-remote "/bin/bazel-remote"))
             (http #$(format #f "0.0.0.0:~a" %bazel-cache-http-port))
             (grpc #$(format #f "0.0.0.0:~a" %bazel-cache-grpc-port)))
        (use-modules (ice-9 textual-ports))
        (if (file-exists? r2-cfg)
            ;; bazel-remote ignores every CLI flag when --config_file is given,
            ;; so merge the non-secret keys and the R2 secrets into one 0600 file.
            (let ((merged (string-append #$%bazel-cache-dir "/.config.yaml"))
                  (gib #$%bazel-cache-r2-local-gib))
              (umask #o077)
              (call-with-output-file merged
                (lambda (out)
                  (format out "dir: ~a~%max_size: ~a~%max_size_hard_limit: ~a~%storage_mode: zstd~%http_address: \"~a\"~%grpc_address: \"~a\"~%enable_endpoint_metrics: true~%access_log_level: none~%"
                          #$%bazel-cache-dir gib (+ 1 gib) http grpc)
                  (display (call-with-input-file r2-cfg get-string-all) out)))
              (chmod merged #o600)
              (execl bin bin "--config_file" merged))
            (let ((args (list bin
                              "--dir" #$%bazel-cache-dir
                              "--max_size" (number->string #$%bazel-cache-max-size-gib)
                              "--max_size_hard_limit" (number->string (+ 1 #$%bazel-cache-max-size-gib))
                              "--storage_mode" "zstd"
                              "--http_address" http
                              "--grpc_address" grpc
                              ;; Only these counters tell a full LRU from a thrashing one.
                              "--enable_endpoint_metrics"
                              "--access_log_level" "none")))
              (apply execl bin args))))))

(define %shepherd-services
  (list
   (shepherd-service
    (provision '(bazel-cache))
    (requirement '(networking))
    (documentation "Shared Bazel HTTP/gRPC remote build cache (Tailscale only).")
    (respawn? #t)
    (respawn-limit #~'(5 . 60))
    (respawn-delay 2)
    (start #~(make-forkexec-constructor
              (list #$%bazel-cache-launcher)
              #:user "bazel-cache"
              #:group "bazel-cache"
              #:directory #$%bazel-cache-dir
              #:environment-variables '("HOME=/var/empty"
                                        "SSL_CERT_DIR=/etc/ssl/certs"
                                        "SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt")
              #:log-file "/var/log/bazel-cache.log"))
    (stop #~(make-kill-destructor)))))

(define %bazel-cache-services
  (list (simple-service 'bazel-cache-accounts account-service-type %accounts)
        (simple-service 'bazel-cache-activation activation-service-type %activation)
        (simple-service 'bazel-cache-shepherd shepherd-root-service-type
                        %shepherd-services)))
