(define-module (engstrand packages segel)
  #:use-module (engstrand packages assets)
  #:use-module (gnu packages bash)
  #:use-module (gnu packages guile)
  #:use-module (guix build-system trivial)
  #:use-module (guix gexp)
  #:use-module (guix packages))

;; segel, the Zig Wayland compositor with snabb embedded. Built from its
;; checkout like Tern: its guix.scm defines the package and takes snabb from
;; the checkout's deps/snabb link, else SNABB_DIR, else ../snabb.
(define segel-build (checkout-package "segel" (checkout-dir "SEGEL_DIR" "segel")))

;; The installed segel: the build, except that its login session runs through
;; bin/segel-session (desktop/build/segel/segel-session.scm), which records how
;; segel ended, its stderr and any core in ~/.local/state/segel (T311: a login
;; ended when Chrome started and left no trace).
(define-public segel
  (package
    (name "segel")
    (version (package-version segel-build))
    (source #f)
    (build-system trivial-build-system)
    (arguments
     (list
      #:modules '((guix build utils))
      #:builder
      #~(begin
          (use-modules (guix build utils) (ice-9 ftw) (ice-9 textual-ports))
          (let* ((build #$segel-build)
                 (bin (string-append #$output "/bin"))
                 (share (string-append #$output "/share"))
                 (sessions (string-append share "/wayland-sessions"))
                 (wrapper (string-append bin "/segel-session")))
            (mkdir-p bin)
            (mkdir-p sessions)
            (for-each (lambda (dir)
                        (symlink (string-append build "/" dir)
                                 (string-append #$output "/" dir)))
                      (filter (lambda (dir) (not (member dir '("." ".." "bin" "share"))))
                              (scandir build)))
            (for-each (lambda (file)
                        (symlink (string-append build "/bin/" file)
                                 (string-append bin "/" file)))
                      (filter (lambda (f) (not (member f '("." ".."))))
                              (scandir (string-append build "/bin"))))
            (for-each (lambda (dir)
                        (symlink (string-append build "/share/" dir)
                                 (string-append share "/" dir)))
                      (filter (lambda (dir) (not (member dir '("." ".." "wayland-sessions"))))
                              (scandir (string-append build "/share"))))
            (call-with-output-file wrapper
              (lambda (port)
                (format port "#!~a --no-auto-compile~%!#~%~s~%"
                        #$(file-append guile-3.0 "/bin/guile")
                        `(apply execl ,#$(file-append guile-3.0 "/bin/guile")
                                "guile" "--no-auto-compile"
                                ,#$(package-asset "desktop/build/segel/segel-session.scm")
                                ,(string-append build "/bin/segel")
                                (cdr (command-line))))))
            (chmod wrapper #o555)
            ;; vela, segel's old name, for one cycle: it says so and
            ;; runs segel, so scripts and muscle memory keep working.
            (call-with-output-file (string-append bin "/vela")
              (lambda (port)
                (format port "#!~a/bin/sh~%echo 'vela is now segel; run segel' >&2~%exec ~a/bin/segel \"$@\"~%"
                        #$bash-minimal build)))
            (chmod (string-append bin "/vela") #o555)
            (call-with-output-file (string-append sessions "/segel.desktop")
              (lambda (port)
                (display (string-join
                          (map (lambda (line)
                                 (if (string-prefix? "Exec=" line)
                                     (string-append "Exec=" wrapper)
                                     line))
                               (string-split
                                (call-with-input-file
                                    (string-append build "/share/wayland-sessions/segel.desktop")
                                  get-string-all)
                                #\newline))
                          "\n")
                         port)))))))
    (home-page (package-home-page segel-build))
    (synopsis (package-synopsis segel-build))
    (description (package-description segel-build))
    (license (package-license segel-build))))
