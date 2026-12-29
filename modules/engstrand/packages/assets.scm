(define-module (engstrand packages assets)
  #:use-module (guix base32)
  #:use-module (guix gexp)
  #:use-module (guix packages)
  #:use-module (guix store)
  #:use-module (guix utils)
  #:use-module (ice-9 match)
  #:use-module (srfi srfi-1)
  #:export (package-asset %repo-dir project-dir checkout-dir checkout-package
            read-checkouts-lock pinned-checkout))

(define %module-file
  (canonicalize-path (search-path %load-path "engstrand/packages/assets.scm")))
(define %repo-dir
  (dirname (dirname (dirname (dirname %module-file)))))

;; The repo owner's home, not HOME: make switch evaluates the system under
;; sudo, where HOME is /root.
(define (owner-home)
  (passwd:dir (getpwuid (stat:uid (stat %repo-dir)))))

(define %lock-file (string-append %repo-dir "/checkouts.lock"))

(define (active-lock-file)
  (let ((override (getenv "CHECKOUTS_LOCK")))
    (if (and override (not (string-null? override)))
        override
        %lock-file)))

(define %lock-cache (make-hash-table))

(define* (read-checkouts-lock #:optional (file (active-lock-file)))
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
  (false-if-exception (begin (ensure-path store path) #t)))

(define (keep! store name path)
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
  "Return the store path of checkout NAME at COMMIT with nar sha256 HASH
(nix-base32), importing from local git or a substitute if absent."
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

(define (project-dir name)
  "Return the in-repo path %repo-dir/projects/NAME if it exists, else #f."
  (let ((dir (string-append %repo-dir "/projects/" name)))
    (and (file-exists? dir) dir)))

(define (checkout-dir var name)
  "Return env VAR if set, else checkout NAME from CHECKOUTS_LOCK if explicitly
overridden, else in-repo projects/NAME if present, else checkout NAME pinned
in checkouts.lock."
  (or (getenv var)
      (let ((override (getenv "CHECKOUTS_LOCK")))
        (and override (not (string-null? override))
             (match (assoc name (read-checkouts-lock override))
               ((_ commit hash) (pinned-checkout name commit hash))
               (#f #f))))
      (project-dir name)
      (match (assoc name (read-checkouts-lock))
        ((_ commit hash) (pinned-checkout name commit hash))
        (#f (error "checkouts.lock pins no checkout" name)))))

(define (virke-path-dep? dir)
  (let ((zon (string-append dir "/build.zig.zon")))
    (and (file-exists? zon)
         (string-contains (call-with-input-file zon (@ (ice-9 textual-ports) get-string-all))
                          "\"deps/virke\""))))

(define (with-virke pkg)
  (let ((vdir (checkout-dir "VIRKE_DIR" "virke")))
    (package
      (inherit pkg)
      (arguments
       (substitute-keyword-arguments (package-arguments pkg)
         ((#:phases phases)
          #~(modify-phases #$phases
              (add-after 'unpack-dependencies 'add-virke
                (lambda _
                  (unless (file-exists? "deps/virke")
                    (mkdir-p "deps")
                    (copy-recursively #$(local-file vdir "virke-checkout"
                                                    #:recursive? #t
                                                    #:select? (lambda (file _)
                                                                (or (string=? file vdir)
                                                                    (let ((rel (string-drop file (+ 1 (string-length vdir)))))
                                                                      (not (or (string-prefix? ".git" rel)
                                                                               (string-prefix? ".jj" rel)
                                                                               (string-prefix? ".zig-cache" rel)
                                                                               (string-prefix? "zig-out" rel)))))))
                                      "deps/virke"
                                      #:log (%make-void-port "w")))
                  (when (and (file-exists? "deps/snabb")
                             (not (file-exists? "deps/snabb/deps/virke")))
                    (mkdir-p "deps/snabb/deps")
                    (symlink "../../virke" "deps/snabb/deps/virke")))))))))))

(define (malm-path-dep? dir)
  (let ((zon (string-append dir "/build.zig.zon")))
    (and (file-exists? zon)
         (string-contains (call-with-input-file zon (@ (ice-9 textual-ports) get-string-all))
                          "\"deps/malm\""))))

(define (with-malm pkg)
  (let ((mdir (checkout-dir "MALM_DIR" "malm")))
    (package
      (inherit pkg)
      (arguments
       (substitute-keyword-arguments (package-arguments pkg)
         ((#:phases phases)
          #~(modify-phases #$phases
              (add-after 'unpack-dependencies 'add-malm
                (lambda _
                  (unless (file-exists? "deps/malm")
                    (mkdir-p "deps")
                    (copy-recursively
                     #$(local-file mdir "malm-lib-checkout"
                                   #:recursive? #t
                                   #:select? (lambda (file _)
                                               (or (string=? file mdir)
                                                   (let ((rel (string-drop file (+ 1 (string-length mdir)))))
                                                     (and (member (car (string-split rel #\/))
                                                                  '("build.zig" "build.zig.zon" "lib"))
                                                          (not (member (basename file) '(".zig-cache" "zig-out"))))))))
                     "deps/malm"
                     #:log (%make-void-port "w"))))))))))))

(define* (checkout-package label dir #:key (symbol #f))
  "Load guix.scm from checkout DIR in a fresh module and return its package
(or the variable bound to SYMBOL in that module when SYMBOL is given).
Its snabb is SNABB_DIR, the pinned snabb unless set; its deps/virke and
deps/malm, when build.zig.zon names them, come from VIRKE_DIR and MALM_DIR."
  (let ((recipe (string-append dir "/guix.scm"))
        (snabb (getenv "SNABB_DIR"))
        (virke (getenv "VIRKE_DIR"))
        (malm (getenv "MALM_DIR")))
    (unless (file-exists? recipe)
      (error (string-append label ": no package recipe at") recipe))
    (dynamic-wind
      (lambda ()
        (setenv "SNABB_DIR" (checkout-dir "SNABB_DIR" "snabb"))
        (setenv "VIRKE_DIR" (checkout-dir "VIRKE_DIR" "virke"))
        (setenv "MALM_DIR" (checkout-dir "MALM_DIR" "malm")))
      (lambda ()
        (let ((pkg (save-module-excursion
                    (lambda ()
                      (let ((mod (make-fresh-user-module)))
                        (set-current-module mod)
                        (let ((val (primitive-load recipe)))
                          (if symbol
                              (module-ref mod symbol)
                              val)))))))
          (unless (package? pkg)
            (error (string-append label ": recipe did not end in a package:") recipe pkg))
          (let* ((pkg (if (virke-path-dep? dir) (with-virke pkg) pkg))
                 (pkg (if (malm-path-dep? dir) (with-malm pkg) pkg)))
            pkg)))
      (lambda ()
        (if snabb (setenv "SNABB_DIR" snabb) (unsetenv "SNABB_DIR"))
        (if virke (setenv "VIRKE_DIR" virke) (unsetenv "VIRKE_DIR"))
        (if malm (setenv "MALM_DIR" malm) (unsetenv "MALM_DIR"))))))

(define* (package-asset relative #:optional (name (basename relative))
                        #:key (recursive? #f))
  (local-file (string-append %repo-dir "/" relative) name
              #:recursive? recursive?))
