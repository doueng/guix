(define-module (engstrand system builder)
  #:use-module (engstrand features tailscale)
  #:use-module (engstrand system builder-keys)
  #:use-module (engstrand system reader)
  #:use-module (engstrand system second-brain)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand packages snabb)
  #:use-module (engstrand packages tailscale)
  #:use-module (gnu)
  #:use-module (gnu machine hetzner)
  #:use-module (gnu packages bash)
  #:use-module (gnu packages curl)
  #:use-module (gnu packages linux)
  #:use-module (gnu packages sqlite)
  #:use-module (gnu packages ssh)
  #:use-module (gnu packages version-control)
  #:use-module (gnu services)
  #:use-module (gnu services base)
  #:use-module (gnu services linux)
  #:use-module (gnu services mcron)
  #:use-module (gnu services networking)
  #:use-module (gnu services shepherd)
  #:use-module (gnu services ssh)
  #:use-module (gnu services sysctl)
  #:use-module (guix gexp)
  #:use-module ((guix utils) #:select (string-replace-substring))
  #:use-module (ice-9 textual-ports)
  #:use-module (srfi srfi-1)
  #:re-export (%builder-host %builder-ssh-port builder-key-string)
  #:export (%builder-server-type
            make-builder-os))

(define %builder-server-type "cax21")
(define %prebuild-home "/var/lib/prebuild")

(define (authorized users+files)
  (filter-map (lambda (entry)
                (let ((key (builder-key-file (cadr entry))))
                  (and key (list (car entry) key))))
              users+files))

(define %prebuild-lib
  (file-union "prebuild-lib"
              `(("builder.clj" ,(package-asset "desktop/lib/builder.clj")))))

(define %prebuild-command
  (program-file "prebuild"
                #~(apply execl #$(file-append snabb "/bin/snabb") "snabb"
                         "-cp" #$%prebuild-lib
                         #$(package-asset "desktop/bin/builder-prebuild")
                         (cdr (command-line)))))

;; Build every push (T463): guix.git's post-receive hook starts prebuild ci
;; detached, so the laptop's push returns at once; ci coalesces pushes that
;; land during a build.
(define %prebuild-post-receive
  (program-file "prebuild-post-receive"
                #~(begin
                    ;; receive-pack sets GIT_DIR=. and friends for hooks;
                    ;; the build's own git commands must not see them.
                    (for-each (lambda (var)
                                (let ((name (car (string-split var #\=))))
                                  (when (string-prefix? "GIT_" name) (unsetenv name))))
                              (environ))
                    (execl #$(file-append bash-minimal "/bin/bash") "bash" "-c"
                         (string-append #$(file-append util-linux "/bin/setsid") " -f "
                                        #$%prebuild-command " ci >> " #$%prebuild-home
                                        "/logs/ci.log 2>&1 < /dev/null")))))

(define %prebuild-activation
  (with-imported-modules '((guix build utils))
    #~(begin
        (use-modules (guix build utils))
        (let ((home #$%prebuild-home)
              (user (getpwnam "prebuild")))
          (for-each mkdir-p (map (lambda (dir) (string-append home "/" dir))
                                 '("git-shell-commands" "roots" "logs")))
          (unless (file-exists? (string-append home "/guix.git"))
            (invoke #$(file-append git "/bin/git") "init" "--bare" "-q"
                    (string-append home "/guix.git")))
          (let ((link (string-append home "/git-shell-commands/prebuild")))
            (false-if-exception (delete-file link))
            (symlink #$%prebuild-command link))
          (let ((hook (string-append home "/guix.git/hooks/post-receive")))
            (false-if-exception (delete-file hook))
            (symlink #$%prebuild-post-receive hook))
          ;; Not the command symlink: chown would follow it into the store.
          (for-each (lambda (file)
                      (unless (eq? 'symlink (stat:type (lstat file)))
                        (chown file (passwd:uid user) (passwd:gid user))))
                    (find-files home #:directories? #t))))))

(define %prebuild-jobs
  (list #~(job "0 3 * * *"
               #$(file-append %prebuild-command " nightly")
               #:user "prebuild")
        ;; 40G: a linux-asahi build with full debug info and BTF needs about
        ;; 20G of build tree, and 15G free ran out mid-build (T332).  Hourly:
        ;; a kernel round leaves ~9G of garbage, so a pull day outran a daily
        ;; gc (T450); with 40G free it only scans the roots.
        #~(job "0 * * * *" "guix gc --free-space=40G")))

(define %tailscale-ssh-service
  (simple-service 'tailscale-ssh shepherd-root-service-type
    (list (tailscale-one-shot 'tailscale-ssh
                              "Turn on Tailscale SSH (tailscale set --ssh)."
                              "set" "--ssh"))))

(define* (make-builder-os #:key bootstrap?)
  "Return the builder's operating system.  BOOTSTRAP? also admits public ssh,
for the first deploy before Tailscale is up; the Cloud Firewall then limits it
to your address."
  (let ((base (make-hetzner-os %builder-server-type)))
    (operating-system
      (inherit base)
      (host-name "guix-builder")
      (timezone "Europe/London")
      (users (cons* (user-account
                     (name "engstrand")
                     (group "users")
                     (comment "Douglas Engstrand"))
                    (user-account
                     (name "offload")
                     (group "users")
                     (comment "guix offload from the laptop")
                     (home-directory "/home/offload"))
                    (user-account
                     (name "prebuild")
                     (group "users")
                     (comment "Prebuilds pushed from the laptop")
                     (home-directory %prebuild-home)
                     (shell (file-append git "/bin/git-shell")))
                    %base-user-accounts))
      (packages (cons* git curl snabb sqlite tailscale (operating-system-packages base)))
      (services
       ;; The Cloud Firewall and nftables admit only 41641/udp, so pin it: a random
       ;; port leaves both closed and a peer behind hard NAT falls back to DERP (T384).
       (cons* (tailscale-service #:port %tailscale-port #:firewall-mode #f)
              %tailscale-ssh-service
              (service openssh-service-type
                       (openssh-configuration
                        (openssh openssh-sans-x)
                        (port-number (if bootstrap? 22 %builder-ssh-port))
                        (permit-root-login 'prohibit-password)
                        (password-authentication? #f)
                        ;; Also offer the hybrid ML-DSA-44+Ed25519 host key (T296).
                        (extra-content "ClientAliveInterval 30\nClientAliveCountMax 4\nHostKeyAlgorithms +ssh-mldsa44-ed25519@openssh.com\n")
                        (authorized-keys
                         (append (authorized '(("root" "deploy.pub")
                                               ("prebuild" "deploy.pub")
                                               ("offload" "offload.pub")))
                                 (if %brain-authorized-key
                                     `(("second-brain" ,%brain-authorized-key))
                                     '())))))
              (service nftables-service-type
                       (nftables-configuration
                        (ruleset
                         (if bootstrap?
                             ;; In the filter chain itself: an accept in another base chain
                             ;; does not stop this chain's drop policy.
                             (plain-file "nftables-bootstrap.conf"
                                         (string-replace-substring
                                          (call-with-input-file
                                              (string-append %repo-dir "/modules/engstrand/builder/nftables.conf")
                                            (lambda (port) (get-string-all port)))
                                          "    udp dport 41641 accept\n"
                                          "    udp dport 41641 accept\n    tcp dport 22 accept\n"))
                             (package-asset "modules/engstrand/builder/nftables.conf")))))
              (service guix-publish-service-type
                       (guix-publish-configuration
                        (host "0.0.0.0")
                        (port 8080)
                        (compression '(("zstd" 9)))
                        (cache "/var/cache/guix/publish")
                        (cache-bypass-threshold (* 100 1024 1024))
                        ;; 7 days, not 30: the cache held 11G and crowded out the build tree (T491).
                        (ttl (* 7 24 3600))
                        (negative-ttl 60)))
              (service zram-device-service-type
                       (zram-device-configuration
                        (size "8G")
                        (compression-algorithm 'zstd)))
              ;; The builder is the sender for substitutes and offload results, 41 ms
              ;; from the laptop: BBR took ssh downloads from 83-89 to 116-121 Mbit/s and
              ;; four parallel nars from 69-91 to 138-142 (T384, docs/tailscale-speed.html).
              ;; Setting it autoloads tcp_bbr.
              (simple-service 'tcp-bbr sysctl-service-type
                              '(("net.ipv4.tcp_congestion_control" . "bbr")))
              (simple-service 'prebuild-activation activation-service-type
                              %prebuild-activation)
              (simple-service 'prebuild-jobs mcron-service-type %prebuild-jobs)
              (append
               %reader-services
               %brain-services
               (modify-services (operating-system-user-services base)
                (delete openssh-service-type)
                (guix-service-type
                 config => (guix-configuration
                            (inherit config)
                            (substitute-urls '("https://bordeaux.guix.gnu.org"
                                               "https://ci.guix.gnu.org"))
                            (authorized-keys
                             (append (filter-map builder-key-file
                                                 '("laptop-signing.pub"))
                                     (guix-configuration-authorized-keys config)))
                            ;; Two builds at once (T388): a Zig compile is one LLVM
                            ;; thread, and three ReleaseSafe ones ran 2.5x faster side
                            ;; by side, peaking at 5.9 of 7.7 GB. Two leave room for
                            ;; a kernel beside a Zig build; the laptop's offload
                            ;; sends two (parallel-builds in system/asahi.scm).
                            ;; No --gc-keep-outputs (T491): it kept every CI build's
                            ;; inputs live, 43G of a 75G disk, so gc --free-space=40G
                            ;; freed nothing and m1n1's rust sysroot ran out of /tmp.
                            (extra-options '("--max-jobs=2" "--cores=4"
                                             "--timeout=21600"
                                             "--max-silent-time=3600")))))))))))
