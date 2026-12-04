(define-module (engstrand packages vela)
  #:use-module (engstrand packages assets)
  #:use-module (gnu packages guile)
  #:use-module (guix build-system trivial)
  #:use-module (guix gexp)
  #:use-module (guix packages))

;; vela, the Zig Wayland compositor with fastbb embedded. Built from its
;; checkout like Tern: its guix.scm defines the package and takes fastbb from
;; the checkout's deps/fastbb link, else FASTBB_DIR, else ../fastbb.
(define vela-build (checkout-package "vela" (checkout-dir "VELA_DIR" "vela")))

;; The installed vela: the build, except that its SDDM session runs through
;; bin/vela-session (desktop/build/vela/vela-session.scm), which records how
;; vela ended, its stderr and any core in ~/.local/state/vela (T311: a login
;; ended when Chrome started and left no trace).
(define-public vela
  (package
    (name "vela")
    (version (package-version vela-build))
    (source #f)
    (build-system trivial-build-system)
    (arguments
     (list
      #:modules '((guix build utils))
      #:builder
      #~(begin
          (use-modules (guix build utils) (ice-9 ftw) (ice-9 textual-ports))
          (let* ((build #$vela-build)
                 (bin (string-append #$output "/bin"))
                 (share (string-append #$output "/share"))
                 (sessions (string-append share "/wayland-sessions"))
                 (wrapper (string-append bin "/vela-session")))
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
                                ,#$(package-asset "desktop/build/vela/vela-session.scm")
                                ,(string-append build "/bin/vela")
                                (cdr (command-line))))))
            (chmod wrapper #o555)
            (call-with-output-file (string-append sessions "/vela.desktop")
              (lambda (port)
                (display (string-join
                          (map (lambda (line)
                                 (if (string-prefix? "Exec=" line)
                                     (string-append "Exec=" wrapper)
                                     line))
                               (string-split
                                (call-with-input-file
                                    (string-append build "/share/wayland-sessions/vela.desktop")
                                  get-string-all)
                                #\newline))
                          "\n")
                         port)))))))
    (home-page (package-home-page vela-build))
    (synopsis (package-synopsis vela-build))
    (description (package-description vela-build))
    (license (package-license vela-build))))
