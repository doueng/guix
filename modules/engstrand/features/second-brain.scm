(define-module (engstrand features second-brain)
  #:use-module (engstrand features packages)
  #:use-module (engstrand features shepherd)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand packages second-brain)
  #:use-module (engstrand packages snabb)
  #:use-module (engstrand packages tailscale)
  #:use-module (engstrand services tailscale)
  #:use-module (engstrand system builder-keys)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu packages base)
  #:use-module (gnu packages bash)
  #:use-module (gnu packages linux)
  #:use-module (gnu packages sqlite)
  #:use-module (gnu services)
  #:use-module (gnu services mcron)
  #:use-module (gnu services shepherd)
  #:use-module (gnu system accounts)
  #:use-module (gnu system shadow)
  #:use-module (guix gexp)
  #:export (feature-familiar-second-brain))

;; --- Laptop (Home Shepherd push & radar timers) ---

(define %second-brain-push-service
  (simple-service 'familiar-second-brain-push home-shepherd-service-type
    (list (home-timer-service
           'second-brain-push
           "41 * * * *"
           '("~/.local/bin/second-brain-push" "chrome")
           "Push Chrome's bookmarks to the builder's second brain when they change."
           #:max-duration 300)
          (home-timer-service
           'second-brain-push-x
           "23 */4 * * *"
           '("~/.local/bin/second-brain-push" "x-api")
           "Push new X bookmarks to the builder's second brain once X is set up."
           #:max-duration 600)
          (home-timer-service
           'second-brain-push-github
           "17 */2 * * *"
           '("~/.local/bin/second-brain-push" "github")
           "Push starred GitHub repos and their READMEs to the builder's second brain when they change."
           #:max-duration 900)
          (home-timer-service
           'second-brain-summarize
           "15 22 * * *"
           '("~/.local/bin/second-brain-push" "summarize" "--limit" "30")
           "Summarize new saves with a model through OpenRouter and push the summaries to the builder."
           #:max-duration 2400)
          (home-timer-service
           'second-brain-radar
           "30 10 * * 0"
           '("~/.local/bin/second-brain-push" "radar")
           "Propose improvements and projects from recent saves and push them to the builder."
           #:max-duration 600)
          (home-timer-service
           'minne-index
           "7 */6 * * *"
           '("~/guix/projects/minne/bin/minne" "index")
           "Refresh the minne docs and second-brain index behind (memory-search); no resident daemon."
           #:max-duration 900))))

;; --- Builder OS (second-brain server, nightly job, SSH receiver, tailscale serve) ---

(define %brain-home "/var/lib/second-brain")
(define %brain-port 8790)

(define (glue subcommand)
  (program-file (string-append "second-brain-" subcommand)
    #~(begin
        (setenv "BRAIN_HOME" #$%brain-home)
        (setenv "HOME" #$%brain-home)
        (setenv "LANG" "C.UTF-8")
        (setenv "PATH" (string-join
                        (list #$(file-append second-brain "/bin")
                              #$(file-append tailscale "/bin")
                              #$(file-append sqlite "/bin")
                              #$(file-append util-linux "/bin")
                              #$(file-append coreutils "/bin"))
                        ":"))
        (execl #$(file-append snabb "/bin/snabb") "snabb"
               #$(package-asset "desktop/build/second-brain/builder.bb")
               #$subcommand))))

(define %brain-authorized-key
  (let ((key (builder-key-string "second-brain.pub")))
    (and key
         (mixed-text-file "second-brain.pub"
                          "command=\"" (glue "receive") "\",restrict " key "\n"))))

(define %brain-accounts
  (list (user-group (name "second-brain") (system? #t))
        (user-account
         (name "second-brain")
         (group "second-brain")
         (system? #t)
         (comment "The second brain")
         (home-directory %brain-home)
         (create-home-directory? #f)
         (shell (file-append bash-minimal "/bin/bash")))))

(define %brain-activation
  #~(begin
      (use-modules (guix build utils))
      (let ((user (getpwnam "second-brain")))
        (for-each (lambda (dir)
                    (mkdir-p dir)
                    (chown dir (passwd:uid user) (passwd:gid user))
                    (chmod dir #o700))
                  (map (lambda (dir) (string-append #$%brain-home dir))
                       '("" "/data" "/inbox" "/backups" "/logs"))))))

(define %brain-jobs
  (list #~(job "30 21 * * *"
               #$(program-file "second-brain-nightly-logged"
                   #~(begin
                       (let ((log (open-file #$(string-append %brain-home "/logs/nightly.log") "a")))
                         (dup2 (fileno log) 1)
                         (dup2 (fileno log) 2))
                       (execl #$(glue "nightly") "second-brain-nightly")))
               #:user "second-brain")))

(define %brain-shepherd-services
  (list
   (shepherd-service
    (provision '(second-brain))
    (requirement '(networking tailscaled))
    (documentation "The second brain's page on loopback.")
    (respawn? #t)
    (respawn-limit #~'(5 . 60))
    (respawn-delay 2)
    (start #~(make-forkexec-constructor
              (list #$(glue "serve"))
              #:user "second-brain"
              #:group "second-brain"
              #:directory #$%brain-home
              #:log-file "/var/log/second-brain.log"))
    (stop #~(make-kill-destructor)))
   (tailscale-one-shot 'second-brain-serve
                       "Publish the second brain on the tailnet over HTTPS (tailscale serve)."
                       "serve" "--bg" "--https=8443"
                       (format #f "http://127.0.0.1:~a" %brain-port))))

(define %brain-services
  (list (simple-service 'second-brain-accounts account-service-type %brain-accounts)
        (simple-service 'second-brain-activation activation-service-type
                        (with-imported-modules '((guix build utils)) %brain-activation))
        (simple-service 'second-brain-shepherd shepherd-root-service-type
                        %brain-shepherd-services)
        (simple-service 'second-brain-jobs mcron-service-type %brain-jobs)))

(define (feature-familiar-second-brain)
  (feature-package-set
   'familiar-second-brain
   #:home-services (list %second-brain-push-service)
   #:builder-services %brain-services
   #:builder-ssh-keys (if %brain-authorized-key
                          `(("second-brain" ,%brain-authorized-key))
                          '())))
