;; One command from a fresh Guix System on the MacBook to this configuration
;; (T463). Run it from a clone of this repo, as the user, not root:
;;
;;   guix shell git -- git clone https://github.com/doueng/guix ~/guix
;;   guix repl -- ~/guix/desktop/bootstrap.scm          # or --dry-run first
;;
;; Guile rather than babashka: a fresh Guix has guile, and neither bb nor snabb.
;; It authorises guix-builder's signing key, then reconfigures the system and
;; Home at channels.scm's Guix with guix-builder as the first substitute server,
;; so the kernel, segel, snabb, Tern and the rest download instead of
;; building. The sibling repos need no clones: checkouts.lock pins their trees
;; and guix-builder publishes them (modules/engstrand/packages/assets.scm).
;; It needs the tailnet for that; without it, it stops and says how. sudo asks
;; once. docs/reproducible-guix.html has the steps around it (Asahi install,
;; first login).
(use-modules (ice-9 match) (ice-9 popen) (ice-9 rdelim) (ice-9 textual-ports)
             (srfi srfi-1) (web client) (web response))

(define %repo (dirname (dirname (canonicalize-path (car (command-line))))))
(define %dry-run? (member "--dry-run" (command-line)))
(define %publish "http://guix-builder.tailbf68ad.ts.net:8080")
(define %urls (string-append %publish " https://bordeaux.guix.gnu.org https://ci.guix.gnu.org"))
(define %key (string-append %repo "/modules/engstrand/builder/builder-signing.pub"))

(define (say . parts) (display (string-join parts " ")) (newline) (force-output))

(define (run! . argv)
  (say "$" (string-join argv " "))
  (unless (zero? (status:exit-val (apply system* argv)))
    (say "bootstrap: failed:" (string-join argv " "))
    (exit 1)))

(define (as-dry-run argv)
  "ARGV with sudo dropped and reconfigure made build --dry-run: --dry-run evaluates
the system and Home for real, and activates and authorises nothing."
  (append-map (match-lambda ("reconfigure" '("build" "--dry-run")) ("--no-kexec" '()) (a (list a)))
              (if (equal? "sudo" (car argv)) (cdr argv) argv)))

(define (step! . argv)
  (apply run! (if %dry-run? (as-dry-run argv) argv)))

(define (reachable? url)
  (false-if-exception
   (= 200 (response-code (http-get (string-append url "/nix-cache-info") #:streaming? #f)))))

(define (time-machine . args)
  (append (list "guix" "time-machine" "-C" (string-append %repo "/channels.scm")
                (string-append "--substitute-urls=" %urls) "--")
          args))

;; The time-machine Guix would leave .go files built against its own records
;; in ~/.cache/guile, which the pulled Guix then rejects (record ABI mismatch).
(setenv "GUILE_AUTO_COMPILE" "0")
(chdir %repo)
(when (zero? (getuid))
  (say "bootstrap: run it as your user; it asks sudo for the system step")
  (exit 2))
(unless (reachable? %publish)
  (say "bootstrap: guix-builder's substitutes are unreachable at" %publish)
  (say "  Join the tailnet first: guix shell tailscale -- sudo tailscaled &")
  (say "  then: guix shell tailscale -- sudo tailscale up --ssh")
  (say "  (Without it everything builds here, for hours, and the pinned")
  (say "  sibling trees need clones under ~/projects.)")
  (exit 1))
(define (mounted-uuid mount-point)
  (let* ((port (open-pipe* OPEN_READ "findmnt" "-no" "UUID" mount-point))
         (line (read-line port)))
    (close-pipe port)
    (and (string? line) (string-trim-both line))))

;; The partitions are this machine's identity, so modules/engstrand/config.scm
;; names them; a fresh install has new ones, which belong in a commit.
(define (defined-uuid config var)
  (let ((needle (string-append "(define " var " \"")))
    (and=> (string-contains config needle)
           (lambda (i)
             (let* ((start (+ i (string-length needle)))
                    (end (string-index config #\" start)))
               (and end (substring config start end)))))))

(let ((config (call-with-input-file (string-append %repo "/modules/engstrand/config.scm") get-string-all)))
  (for-each
   (match-lambda
     ((var mount-point)
      (let ((actual (mounted-uuid mount-point))
            (configured (defined-uuid config var)))
        (when (and actual (not (equal? actual configured)))
          (say "bootstrap:" mount-point "is UUID" actual "but modules/engstrand/config.scm's" var "is" (or configured "missing") ";")
          (say "  set it there, commit, and run this again")
          (exit 1)))))
   '(("%root-uuid" "/") ("%esp-uuid" "/boot/efi"))))

(define (authorize-key! key-file)
  (say "$" "sudo guix archive --authorize <" key-file)
  (let* ((key (call-with-input-file key-file get-string-all))
         (port (open-pipe* OPEN_WRITE "sudo" "guix" "archive" "--authorize")))
    (display key port)
    (unless (zero? (status:exit-val (close-pipe port)))
      (say "bootstrap: failed to authorize" key-file)
      (exit 1))))

(when (and (file-exists? %key) (not %dry-run?))
  (authorize-key! %key))
(apply step! "sudo"
       (time-machine "system" "reconfigure" "--no-kexec" "-L" "modules" "desktop/system.scm"
                     (string-append "--substitute-urls=" %urls)))
(apply step! (time-machine "home" "reconfigure" "-L" "modules" "desktop/home.scm"
                          (string-append "--substitute-urls=" %urls)))
(unless %dry-run?
  ;; Pull channels.scm so `make switch` does not immediately fail on channel mismatch,
  ;; and link stowed configs (~/.config/segel/init.clj, ~/.local/bin/*) before login.
  (run! "guix" "pull" "-C" (string-append %repo "/channels.scm")
        (string-append "--substitute-urls=" %urls))
  (run! (string-append (getenv "HOME") "/.guix-home/profile/bin/snabb")
        (string-append %repo "/desktop/stow-home")))
(say (if %dry-run? "bootstrap: the system and Home evaluate; run it without --dry-run to install." "bootstrap: done. Log out and in (greetd starts segel), then make switch keeps it current."))
