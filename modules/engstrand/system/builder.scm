(define-module (engstrand system builder)
  #:use-module (engstrand services tailscale)
  #:use-module (engstrand system bazel-cache)
  #:use-module (engstrand system bazel-sandbox)
  #:use-module (engstrand system builder-keys)
  #:use-module (engstrand system builder-site)
  #:use-module (engstrand system reader)
  #:use-module (engstrand system second-brain)
  #:use-module (engstrand topology)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand packages bazel)
  #:use-module (engstrand packages fd)
  #:use-module (engstrand packages fonts)
  #:use-module (engstrand packages jujutsu)
  #:use-module (engstrand packages quint)
  #:use-module (engstrand packages snabb)
  #:use-module (engstrand packages tailscale)
  #:use-module (engstrand packages zig)
  #:use-module (gnu)
  #:use-module (gnu machine hetzner)
  #:use-module (gnu packages base)
  #:use-module (gnu packages bash)
  #:use-module (gnu packages curl)
  #:use-module (gnu packages freedesktop)
  #:use-module (gnu packages gl)
  #:use-module ((gnu packages glib) #:select (dbus))
  #:use-module ((gnu packages gnome) #:select (libnotify))
  #:use-module ((gnu packages image) #:select (grim libjpeg-turbo slurp))
  #:use-module (gnu packages linux)
  #:use-module (gnu packages maths)
  #:use-module (gnu packages python)
  #:use-module ((gnu packages rust-apps) #:select (ripgrep))
  #:use-module (gnu packages sqlite)
  #:use-module (gnu packages ssh)
  #:use-module (gnu packages version-control)
  #:use-module (gnu packages vulkan)
  #:use-module ((gnu packages xdisorg) #:select (libxkbcommon))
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
;; Local guix-publish disk cache TTL.  Once /var/lib/prebuild/r2.edn mirrors
;; prebuilt NARs to Cloudflare R2, drop this to (* 2 3600) to reclaim ~8-9 GB.
(define %publish-cache-ttl (* 3 24 3600))

(define (authorized users+files)
  (filter-map (lambda (entry)
                (let ((key (builder-key-file (cadr entry))))
                  (and key (list (car entry) key))))
              users+files))

(define %prebuild-lib
  (file-union "prebuild-lib"
              `(("builder.clj" ,(package-asset "desktop/lib/builder.clj"))
                ("builder_ci.clj" ,(package-asset "desktop/lib/builder_ci.clj"))
                ("checkouts.clj" ,(package-asset "desktop/lib/checkouts.clj"))
                ("control_loops.clj" ,(package-asset "desktop/lib/control_loops.clj"))
                ("r2_s3.clj" ,(package-asset "desktop/lib/r2_s3.clj")))))

(define %prebuild-command
  (program-file "prebuild"
                #~(apply execl #$(file-append snabb "/bin/snabb") "snabb"
                         "-cp" #$%prebuild-lib
                         #$(package-asset "desktop/bin/builder-prebuild")
                         (cdr (command-line)))))

;; CPUs 0 and 1 of the CAX21's four, which builder-run takes too, so CI and sweeps
;; leave two to guix offload.  Bazel sizes its parallelism by the CPUs it may use, so
;; .bazelrc's --jobs=4 runs two actions, but each can have several threads.  Pinning
;; does not cap the load average, so offload ignores that (asahi.scm).
(define %background-prefix
  #~(list #$(file-append util-linux "/bin/taskset") "-c" "0,1"
          #$(file-append util-linux "/bin/ionice") "-c" "3"
          #$(file-append coreutils "/bin/nice") "-n" "15"))

;; Login shell for the account whose ssh jobs Workers start by hand.  Tailscale SSH
;; serves those, not sshd, so a ForceCommand would not see them; every session and
;; command does go through the login shell.
(define %background-shell
  (program-file "background-bash"
                #~(let* ((bash #$(file-append bash "/bin/bash"))
                         (args (cdr (command-line)))
                         (command (append #$%background-prefix
                                          (list bash)
                                          (if (null? args) '("-l") args))))
                    ;; What starts $SHELL again is limited already.
                    (setenv "SHELL" bash)
                    (apply execl (car command) command))))

(define %builder-ci-command
  (program-file "builder-ci"
                #~(begin
                    (setenv "PATH" (string-append #$(file-append bazel "/bin") ":"
                                                  #$(file-append git "/bin") ":"
                                                  #$(file-append jujutsu "/bin") ":"
                                                  #$(file-append tar "/bin") ":"
                                                  #$(file-append coreutils "/bin") ":"
                                                  #$(file-append snabb "/bin") ":"
                                                  #$(file-append quint "/bin") ":"
                                                  #$(file-append z3 "/bin") ":"
                                                  #$(file-append glslang "/bin") ":"
                                                  #$(file-append wayland "/bin") ":"
                                                  #$(file-append zig-0.17 "/bin") ":"
                                                  #$(file-append python "/bin") ":"
                                                  #$(file-append sqlite-next "/bin") ":"
                                                  #$(file-append ripgrep "/bin") ":"
                                                  #$(file-append fd "/bin") ":"
                                                  "/run/current-system/profile/bin:"
                                                  (or (getenv "PATH") "")))
                    (setenv "BUILDER_CI_BAZEL" #$(file-append bazel "/bin/bazel"))
                    (let* ((args (cdr (command-line)))
                           (command (cons* #$(file-append snabb "/bin/snabb")
                                           "-cp" #$%prebuild-lib
                                           #$(package-asset "desktop/bin/builder-ci")
                                           args))
                           ;; Not status and logs: the alert reads those while CI is busy.
                           (command (if (and (pair? args) (string=? (car args) "worker"))
                                        (append #$%background-prefix command)
                                        command)))
                      (apply execl (car command) command)))))

(define %builder-ci-periodic
  (program-file "builder-ci-periodic"
                #~(execl #$%builder-ci-command "builder-ci" "worker"
                         "--only-if-changed" "--config" "verify" "--trigger" "periodic")))

(define %builder-ci-nightly
  (program-file "builder-ci-nightly"
                #~(execl #$%builder-ci-command "builder-ci" "worker"
                         "--config" "verify" "--trigger" "nightly")))

(define %builder-reap-command
  (program-file "builder-reap"
                #~(let ((command (append #$%background-prefix
                                         (list #$(file-append snabb "/bin/snabb")
                                               #$(package-asset "desktop/bin/builder-reap")))))
                    (setenv "PATH" "/run/current-system/profile/bin")
                    (apply execl (car command) command))))

(define %sim-hunter-command
  (program-file "sim-hunter"
                #~(begin
                    ;; The nightly extracts its sources with git archive piped to tar.
                    (setenv "PATH" (string-append #$(file-append git "/bin") ":"
                                                  #$(file-append tar "/bin") ":"
                                                  #$(file-append coreutils "/bin") ":"
                                                  (or (getenv "PATH") "")))
                    (apply execl #$(file-append snabb "/bin/snabb") "snabb"
                           #$(package-asset "desktop/bin/sim-hunter")
                           (cdr (command-line))))))

;; Sweeps the roder and segel zig sim-test and the varv run-tape world over
;; fresh seeds each night; builder-prebuild alert reports a failed or missing night.
(define %sim-hunter-nightly
  (program-file "sim-hunter-nightly"
                #~(execl #$(file-append util-linux "/bin/ionice") "ionice"
                         "-c" "3"
                         #$(file-append coreutils "/bin/nice") "-n" "19"
                         #$%sim-hunter-command "nightly"
                         "--git-dir" #$(string-append %prebuild-home "/guix.git")
                         "--zig" #$(file-append zig-0.17 "/bin/zig")
                         "--snabb" #$(file-append snabb "/bin/snabb")
                         "--seeds=200000" "--budget-sec=3600"
                         "--state" #$(string-append %prebuild-home "/sim-hunter"))))

(define %prebuild-post-receive
  (program-file "prebuild-post-receive"
                #~(begin
                    ;; git-receive-pack sets GIT_DIR=. for hooks; clear GIT_* for child git calls.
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
                                 '("git-shell-commands" "roots" "logs" "sim-hunter" "ci")))
          (unless (file-exists? (string-append home "/guix.git"))
            (invoke #$(file-append git "/bin/git") "init" "--bare" "-q"
                    (string-append home "/guix.git")))
          (let ((link (string-append home "/git-shell-commands/prebuild")))
            (false-if-exception (delete-file link))
            (symlink #$%prebuild-command link))
          (let ((link (string-append home "/git-shell-commands/builder-ci")))
            (false-if-exception (delete-file link))
            (symlink #$%builder-ci-command link))
          (let ((link (string-append home "/git-shell-commands/sim-hunter")))
            (false-if-exception (delete-file link))
            (symlink #$%sim-hunter-command link))
          (let ((hook (string-append home "/guix.git/hooks/post-receive")))
            (false-if-exception (delete-file hook))
            (symlink #$%prebuild-post-receive hook))
          ;; Not the command symlink: chown would follow it into the store.  Nor what
          ;; is right already: a chown renews the ctime, and builder-reap goes by that.
          (for-each (lambda (file)
                      (let ((st (lstat file)))
                        (unless (or (eq? 'symlink (stat:type st))
                                    (and (= (stat:uid st) (passwd:uid user))
                                         (= (stat:gid st) (passwd:gid user))))
                          (chown file (passwd:uid user) (passwd:gid user)))))
                    (find-files home #:directories? #t))))))

(define %prebuild-jobs
  (list #~(job "30 */4 * * *"
               #$%builder-ci-periodic
               #:user "prebuild")
        #~(job "30 1 * * *"
               #$%builder-ci-nightly
               #:user "prebuild")
        #~(job "0 3 * * *"
               #$(file-append %prebuild-command " nightly")
               #:user "prebuild")
        #~(job "0 4 * * *"
               #$(file-append %prebuild-command " green-train")
               #:user "prebuild")
        #~(job "15 4 * * *"
               #$%sim-hunter-nightly
               #:user "prebuild")
        ;; Before the nightly prebuild checks for free space at 3:00.
        #~(job "20 2,8,14,20 * * *" #$%builder-reap-command)
        #~(job "0 * * * *" "guix gc --free-space=40G")))

(define %tailscale-ssh-service
  (simple-service 'tailscale-ssh shepherd-root-service-type
    (list (tailscale-one-shot 'tailscale-ssh
                              "Turn on Tailscale SSH (tailscale set --ssh)."
                              "set" "--ssh"))))

(define* (make-builder-os #:key bootstrap?)
  "Return the builder's operating system.  When BOOTSTRAP? is true, also admit
public SSH on port 22 for initial deploy before Tailscale is up."
  (let ((base (make-hetzner-os %builder-server-type)))
    (operating-system
      (inherit base)
      (host-name "guix-builder")
      (timezone "Europe/London")
      (users (cons* (user-account
                     (name %user)
                     (group "users")
                     (comment "Douglas Engstrand")
                     (shell %background-shell))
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
      (packages (cons* bazel git jujutsu curl snabb quint z3 glslang
                       wayland wayland-protocols wlr-protocols mesa
                       zig-0.17 python sqlite-next ripgrep fd tailscale
                       ;; What segel's end-to-end gates run on (guix-bazel-lock finds them in
                       ;; the store, where the hourly guix gc would take them).
                       dbus grim libjpeg-turbo libnotify libxkbcommon pipewire slurp
                       wireplumber wtype
                       (append %desktop-fonts (operating-system-packages base))))
      (services
       (cons* (tailscale-service #:port %tailscale-port #:firewall-mode #f)
              %tailscale-ssh-service
              %bazel-sandbox-service
              (service openssh-service-type
                       (openssh-configuration
                        (openssh openssh-sans-x)
                        (port-number (if bootstrap? 22 %builder-ssh-port))
                        (permit-root-login 'prohibit-password)
                        (password-authentication? #f)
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
                        (compression '(("zstd" 3)))
                        (cache "/var/cache/guix/publish")
                        (cache-bypass-threshold (* 100 1024 1024))
                        (ttl %publish-cache-ttl)
                        (negative-ttl 60)))
              (service zram-device-service-type
                       (zram-device-configuration
                        (size "8G")
                        (compression-algorithm 'zstd)))
              (simple-service 'tcp-bbr sysctl-service-type
                              '(("net.ipv4.tcp_congestion_control" . "bbr")))
              (simple-service 'prebuild-activation activation-service-type
                              %prebuild-activation)
              (simple-service 'prebuild-jobs mcron-service-type %prebuild-jobs)
              (append
               %reader-services
               %brain-services
               %builder-site-services
               %bazel-cache-services
               (modify-services (operating-system-user-services base)
                (delete openssh-service-type)
                (guix-service-type
                 config => (guix-configuration
                            (inherit config)
                            (substitute-urls %upstream-substitute-urls)
                            (authorized-keys
                             (append (filter-map builder-key-file
                                                 '("laptop-signing.pub"))
                                     (guix-configuration-authorized-keys config)))
                            (extra-options '("--max-jobs=2" "--cores=4"
                                             "--timeout=21600"
                                             "--max-silent-time=3600")))))))))))
