(define-module (engstrand packages fastbb)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand packages babashka)
  #:use-module (gnu packages shells)
  #:use-module (guix build-system trivial)
  #:use-module (guix gexp)
  #:use-module (guix packages)
  #:use-module ((guix licenses) #:prefix license:))

;; fastbb (T249), the Babashka replacement, and bb-switch (T256), the bb that
;; picks Babashka or fastbb per program. fastbb is built from its checkout,
;; like cljsh: its own guix.scm defines the package (a static aarch64 Zig
;; build), so the recipe lives with the code it builds.
(define %checkout (checkout-dir "FASTBB_DIR" "fastbb"))

(define-public fastbb
  (let ((recipe (string-append %checkout "/guix.scm")))
    (unless (file-exists? recipe)
      (error "fastbb: no package recipe; set FASTBB_DIR or check out fastbb at"
             recipe))
    ;; In a module of its own: guix.scm defines fastbb with define-public.
    (let ((pkg (save-module-excursion
                (lambda ()
                  (set-current-module (make-fresh-user-module))
                  (primitive-load recipe)))))
      (unless (package? pkg)
        (error "fastbb: recipe did not end in a package:" recipe pkg))
      pkg)))

;; The profile's bb: desktop/build/fastbb/bb.sh, which reads
;; ~/.config/fastbb/route and execs Babashka or fastbb. Both stay installed
;; (bin/bb-real, bin/fbb), so a route line or FBB_ROUTE=bb falls back at
;; once. fastbb runs through libexec/bb-switch/bb, a link named bb, so its
;; processes are called bb as Babashka's are (earlyoom's prefer-regexp, obs
;; and stale read that name).
(define-public bb-switch
  (package
    (name "bb-switch")
    (version "0.1.0")
    (source (package-asset "desktop/build/fastbb/bb.sh"))
    (build-system trivial-build-system)
    (arguments
     (list
      #:modules '((guix build utils))
      #:builder
      #~(begin
          (use-modules (guix build utils))
          (let* ((bin (string-append #$output "/bin"))
                 (libexec (string-append #$output "/libexec/bb-switch"))
                 (fast (string-append libexec "/bb")))
            (mkdir-p bin)
            (mkdir-p libexec)
            (symlink #$(file-append fastbb "/bin/fbb") fast)
            (symlink #$(file-append fastbb "/bin/fbb") (string-append bin "/fbb"))
            (symlink #$(file-append babashka "/bin/bb") (string-append bin "/bb-real"))
            (copy-file #$source (string-append bin "/bb"))
            (substitute* (string-append bin "/bb")
              (("@DASH@") #$(file-append dash "/bin/dash"))
              (("@BABASHKA@") #$(file-append babashka "/bin/bb"))
              (("@FASTBB@") fast))
            (chmod (string-append bin "/bb") #o555)))))
    (supported-systems '("aarch64-linux"))
    (synopsis "bb that runs Babashka or fastbb per program")
    (description "bb-switch installs bb as a router: each program runs on
Babashka or on fastbb as ~/.config/fastbb/route says, Babashka by default.")
    (home-page "file:///home/engstrand/guix/desktop/build/fastbb")
    (license #f)))

;; bb as fastbb alone, without Babashka (T256, stage 5): bin/bb and bin/fbb
;; are links to fastbb's fbb. The link is named bb, so its processes are
;; called bb as Babashka's were (earlyoom's prefer-regexp, obs and stale read
;; that name).
(define-public fastbb-bb
  (package
    (name "fastbb-bb")
    (version (package-version fastbb))
    (source #f)
    (build-system trivial-build-system)
    (arguments
     (list
      #:modules '((guix build utils))
      #:builder
      #~(begin
          (use-modules (guix build utils))
          (let ((bin (string-append #$output "/bin")))
            (mkdir-p bin)
            (symlink #$(file-append fastbb "/bin/fbb") (string-append bin "/bb"))
            (symlink #$(file-append fastbb "/bin/fbb") (string-append bin "/fbb"))))))
    (supported-systems '("aarch64-linux"))
    (synopsis "bb that is fastbb")
    (description "fastbb-bb installs fastbb as bb, the profile's only Clojure
scripting runtime.")
    (home-page "file:///home/engstrand/guix/desktop/build/fastbb")
    (license #f)))

;; The one switch (T256): the bb that Home's profile and cljsh run. fastbb-bb
;; is fastbb alone, with Babashka off the profiles. To bring Babashka back:
;; bb-switch runs Babashka or fastbb per program as ~/.config/fastbb/route
;; says, and babashka is Babashka alone; set %bb to either and make switch
;; (desktop/build/fastbb/README.md, rollback).
(define-public %bb fastbb-bb)

(define-public (bb-routed?)
  "Whether %bb is the switch, which takes FBB_ROUTE_PRINT."
  (eq? %bb bb-switch))
