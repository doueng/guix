(define-module (engstrand packages assets)
  #:use-module (guix base32)
  #:use-module (guix gexp)
  #:use-module (guix packages)
  #:use-module (guix store)
  #:use-module (ice-9 match)
  #:use-module (srfi srfi-1)
  #:export (package-asset %repo-dir checkout-dir checkout-package
            read-checkouts-lock pinned-checkout))

(define %module-file
  (canonicalize-path (search-path %load-path "engstrand/packages/assets.scm")))
(define %repo-dir
  (dirname (dirname (dirname (dirname %module-file)))))

;; The repo owner's home, not HOME: make switch evaluates the system under
;; sudo, where HOME is /root.
(define (owner-home)
  (passwd:dir (getpwuid (stat:uid (stat %repo-dir)))))

;;; Pinned checkouts (T463)

;; checkouts.lock pins each sibling repo the modules build from to a
;; commit and the sha256 of its tree, the nar hash of `git archive COMMIT`,
;; so a commit of this repo names every source it builds.  The tree's store
;; path follows from its name and hash alone, as a fixed-output download's
;; does, so once any evaluation (or a substitute) has put it in the store,
;; evaluating needs no checkout at all.
(define %lock-file (string-append %repo-dir "/checkouts.lock"))

(define %lock-cache (make-hash-table))

(define* (read-checkouts-lock #:optional (file %lock-file))
  "Return ((NAME COMMIT SHA256) ...) of the (checkout ...) forms in FILE."
  (let* ((st (stat file))
         (key (list file (stat:mtime st) (stat:size st))))
    (or (hash-ref %lock-cache key)
        (let ((entries
               (call-with-input-file file
                 (lambda (port)
                   (let loop ((entries '()))
                     (match (read port)
                       ((? eof-object?) (reverse entries))
                       (('checkout ('name name) ('commit commit) ('sha256 hash))
                        (loop (cons (list name commit hash) entries)))
                       (other (error "checkouts.lock: not a (checkout (name) (commit) (sha256)):" other))))))))
          (hash-set! %lock-cache key entries)
          entries))))

(define (checkout-store-name name) (string-append name "-checkout"))

(define (git-dir name)
  "Where the commits of checkout NAME are: CHECKOUTS_GIT, one repository that
holds every pinned commit (guix-builder's prebuild repo), else the owner's
~/projects/NAME."
  (or (getenv "CHECKOUTS_GIT")
      (string-append (owner-home) "/projects/" name)))

(define (program name)
  (or (search-path (parse-path (getenv "PATH")) name)
      (find file-exists?
            (map (lambda (dir) (string-append dir "/" name))
                 (list "/run/current-system/profile/bin"
                       (string-append (owner-home) "/.guix-home/profile/bin"))))
      (error "checkouts: not on PATH:" name)))

(define (git-has-commit? dir commit)
  (and (file-exists? dir)
       (zero? (system* (program "git") "-C" dir "cat-file" "-e"
                       (string-append commit "^{commit}")))))

(define (export-tree name commit)
  "`git archive COMMIT` of checkout NAME, extracted into a new temporary
directory, which is returned. Cleans up temp files on error."
  (let* ((dir (mkdtemp (string-append (or (getenv "TMPDIR") "/tmp") "/checkout-XXXXXX")))
         (tar (string-append dir ".tar"))
         (ok? #f))
    (dynamic-wind
      (const #t)
      (lambda ()
        (unless (zero? (system* (program "git") "-C" (git-dir name) "archive"
                                "--format=tar" "-o" tar commit))
          (error (format #f "checkouts: no commit ~a of ~a in ~a" commit name (git-dir name))))
        (unless (zero? (system* (program "tar") "-xf" tar "-C" dir))
          (error "checkouts: cannot extract" tar))
        (set! ok? #t)
        dir)
      (lambda ()
        (false-if-exception (when (file-exists? tar) (delete-file tar)))
        (unless ok? (false-if-exception (delete-tree dir)))))))

(define (delete-tree dir)
  (system* (program "rm") "-rf" dir))

(define (substitute! store path)
  "Whether PATH could be fetched from a substitute server: guix-builder
publishes every pinned tree its builds evaluated, so a machine with no
checkouts, a fresh install, still evaluates."
  (false-if-exception (begin (ensure-path store path) #t)))

(define (keep! store name path)
  "Keep PATH from the garbage collector while it is NAME's pin, by an indirect
root under ~/.local/state/guix-checkouts; root and HOME=/var/empty skip it."
  (unless (zero? (getuid))
    (let* ((home (getenv "HOME"))
           (state (or (getenv "XDG_STATE_HOME")
                      (and home (not (string=? home "/var/empty"))
                           (string-append home "/.local/state")))))
      (when state
        (let* ((dir (string-append state "/guix-checkouts"))
               (link (string-append dir "/" name)))
          (false-if-exception
           (begin
             (unless (file-exists? dir) (system* (program "mkdir") "-p" dir))
             (unless (equal? path (false-if-exception (readlink link)))
               (false-if-exception (delete-file link))
               (symlink path link))
             (add-indirect-root store link))))))))

(define %pinned-cache (make-hash-table))

(define (pinned-checkout name commit hash)
  "The store path of checkout NAME at COMMIT, whose tree has nar sha256 HASH
(nix-base32): from the store, else from local git if it has COMMIT, else from
a substitute server. Memoized per process to avoid repeated store connections."
  (let ((key (list name commit hash)))
    (or (hash-ref %pinned-cache key)
        (let ((path (fixed-output-path (checkout-store-name name)
                                       (nix-base32-string->bytevector hash)
                                       #:recursive? #t)))
          (with-store store
            (unless (valid-path? store path)
              (cond
                ((git-has-commit? (git-dir name) commit)
                 (let* ((tree (export-tree name commit))
                        (added (dynamic-wind
                                 (const #t)
                                 (lambda ()
                                   (add-to-store store (checkout-store-name name) #t "sha256" tree))
                                 (lambda () (delete-tree tree)))))
                   (unless (string=? added path)
                     (error (format #f "checkouts: ~a at ~a hashes to ~a, not the pinned ~a; \
rerun desktop/bin/checkouts bump ~a" name commit added path name)))))
                ((substitute! store path) #t)
                (else
                 (error (format #f "checkouts: commit ~a of ~a not in ~a and no substitute for ~a"
                                commit name (git-dir name) path)))))
            (keep! store name path))
          (hash-set! %pinned-cache key path)
          path))))

(define (checkout-dir var name)
  "Checkout NAME as checkouts.lock pins it, or the live checkout VAR names
when set: SEGEL_DIR=~/projects/segel make home builds segel's working copy."
  (or (getenv var)
      (match (assoc name (read-checkouts-lock))
        ((_ commit hash) (pinned-checkout name commit hash))
        (#f (error "checkouts.lock pins no checkout" name)))))

(define (checkout-package label dir)
  "Load guix.scm from checkout DIR in a fresh module and return its package.
Its snabb is SNABB_DIR, the pinned snabb unless set."
  (let ((recipe (string-append dir "/guix.scm"))
        (snabb (getenv "SNABB_DIR")))
    (unless (file-exists? recipe)
      (error (string-append label ": no package recipe at") recipe))
    (dynamic-wind
      (lambda () (setenv "SNABB_DIR" (checkout-dir "SNABB_DIR" "snabb")))
      (lambda ()
        (let ((pkg (save-module-excursion
                    (lambda ()
                      (set-current-module (make-fresh-user-module))
                      (primitive-load recipe)))))
          (unless (package? pkg)
            (error (string-append label ": recipe did not end in a package:") recipe pkg))
          pkg))
      (lambda () (if snabb (setenv "SNABB_DIR" snabb) (unsetenv "SNABB_DIR"))))))

(define* (package-asset relative #:optional (name (basename relative))
                        #:key (recursive? #f))
  (local-file (string-append %repo-dir "/" relative) name
              #:recursive? recursive?))
