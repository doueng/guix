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
            %bazel-cache-dir
            %bazel-cache-services))

;; Shared Bazel REAPI v2 gRPC + HTTP remote cache on guix-builder, admitted
;; only over tailscale0 (modules/engstrand/builder/nftables.conf).  Laptop
;; shells and varv Workers point --remote_cache=grpc://guix-builder.<tailnet>:9092
;; with --remote_local_fallback so every .jj-workspace shares one warm cache.
(define %bazel-cache-http-port 9090)
(define %bazel-cache-grpc-port 9092)
;; The cap stays at 6 GiB because the disk has no room for more.  A prebuild
;; refuses to start under 25 GB free, and guix gc cannot reclaim the cache for it.
;; Measured 2026-12-25, in GB (1e9):
;;
;;   75.7  usable (79.8 less ext4's 4.1 root reserve)
;;  -21.0  /gnu/store: all live, so gc frees nothing (old generations hold 1.4)
;;   -9.5  guix publish nars, kept for as long as their store items live
;;   -8.5  /var/lib/prebuild
;;   -3.0  homes, logs and the rest
;;   -6.4  this cache at its cap
;;  =27.3  free: 2.3 above the floor, which one day's /tmp litter already uses up
;;
;; 10 GiB would leave 23.0 and 12 GiB 20.8, so raise it only after freeing that much
;; elsewhere, and only when `builder-ci cache` says that the LRU is thrashing.
(define %bazel-cache-max-size-gib 6)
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
              (user (getpwnam "bazel-cache")))
          (mkdir-p dir)
          (chown dir (passwd:uid user) (passwd:gid user))
          (chmod dir #o750)))))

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
              (list #$(file-append bazel-remote "/bin/bazel-remote")
                    "--dir" #$%bazel-cache-dir
                    "--max_size" #$(number->string %bazel-cache-max-size-gib)
                    "--max_size_hard_limit" #$(number->string (+ 1 %bazel-cache-max-size-gib))
                    "--storage_mode" "zstd"
                    "--http_address" #$(format #f "0.0.0.0:~a" %bazel-cache-http-port)
                    "--grpc_address" #$(format #f "0.0.0.0:~a" %bazel-cache-grpc-port)
                    ;; Only these counters tell a full LRU from a thrashing one.
                    "--enable_endpoint_metrics"
                    "--access_log_level" "none")
              #:user "bazel-cache"
              #:group "bazel-cache"
              #:directory #$%bazel-cache-dir
              #:environment-variables '("HOME=/var/empty")
              #:log-file "/var/log/bazel-cache.log"))
    (stop #~(make-kill-destructor)))))

(define %bazel-cache-services
  (list (simple-service 'bazel-cache-accounts account-service-type %accounts)
        (simple-service 'bazel-cache-activation activation-service-type %activation)
        (simple-service 'bazel-cache-shepherd shepherd-root-service-type
                        %shepherd-services)))
