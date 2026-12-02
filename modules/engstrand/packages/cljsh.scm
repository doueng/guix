(define-module (engstrand packages cljsh)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand packages babashka)
  #:use-module (engstrand packages fastbb)
  #:use-module (gnu packages bash)
  #:use-module (guix build-system copy)
  #:use-module (guix gexp)
  #:use-module (guix packages)
  #:use-module ((guix licenses) #:prefix license:))

;; cljsh, a Clojure shell on bb that passes data like Nushell (T247).
;; Built from the checkout, like second-brain; not the login shell.
(define %checkout (checkout-dir "CLJSH_DIR" "cljsh"))

;; The runtime the cljsh command runs on. Interactive cljsh needs JLine's line
;; editor (raw mode, vi keys, widgets, Parser$ParseContext), and fastbb's JLine
;; is a dumb line reader, so cljsh died at start once bb became fastbb (T256
;; stage 5; T252 o4845). Its tests, which read no terminal, stay on %bb. Set
;; this to %bb once fastbb edits lines.
(define %cljsh-bb babashka)

(define (source-file? file stat)
  (let ((rel (if (string-prefix? %checkout file)
                 (string-drop file (string-length %checkout))
                 file)))
    (or (string=? rel "")
        (member rel '("/bb.edn" "/README.md"))
        (string-prefix? "/src" rel)
        (string-prefix? "/test" rel))))

(define-public cljsh
  (package
    (name "cljsh")
    (version "0.1.0")
    (source (and (file-exists? (string-append %checkout "/bb.edn"))
                 (local-file %checkout "cljsh-checkout"
                             #:recursive? #t
                             #:select? source-file?)))
    (build-system copy-build-system)
    (arguments
     (list
      #:install-plan #~'(("bb.edn" "share/cljsh/")
                         ("README.md" "share/cljsh/")
                         ("src" "share/cljsh/src"))
      #:phases
      #~(modify-phases %standard-phases
          (add-before 'install 'run-tests
            (lambda* (#:key tests? #:allow-other-keys)
              ;; The pure tests; the process tests need a terminal and /proc.
                ;; argv[0] cljsh below: Rex resumes a program only by its name (T234).
              (when tests?
                (setenv "HOME" (getcwd))
                (invoke #$(file-append %bb "/bin/bb") "-cp" "src:test"
                        "-m" "cljsh.test-runner" "cljsh.parse-test" "cljsh.parse-property-test"
                        "cljsh.prompt-test" "cljsh.resume-test" "cljsh.history-test"
                        "cljsh.parinfer-test" "cljsh.stream-test" "cljsh.std-test"
                        "cljsh.help-test" "cljsh.errors-test" "cljsh.complete-test"
                        "cljsh.keys-test" "cljsh.edit-test" "cljsh.edit-property-test"))))
          (add-after 'install 'wrap
            (lambda _
              (let ((bin (string-append #$output "/bin/cljsh")))
                (mkdir-p (dirname bin))
                ;; Through the switch (T256) the route picks the runtime,
                ;; and bash's exec -a keeps argv[0] cljsh either way.
                (call-with-output-file bin
                  (lambda (port)
                    (if #$(bb-routed?)
                        (format port "#!~a/bin/bash
args=(-cp ~a/share/cljsh/src -m cljsh.main)
bb=$(FBB_ROUTE_PRINT=1 ~a/bin/bb \"${args[@]}\")
exec -a cljsh \"$bb\" \"${args[@]}\" \"$@\"~%"
                                #$bash-minimal #$output #$%bb)
                        (format port "#!~a/bin/bash
exec -a cljsh ~a/bin/bb -cp ~a/share/cljsh/src -m cljsh.main \"$@\"~%"
                                #$bash-minimal #$%cljsh-bb #$output))))
                (chmod bin #o555)))))))
    (inputs (list %bb %cljsh-bb bash-minimal))
    (supported-systems '("aarch64-linux"))
    (synopsis "Clojure shell that passes data between commands")
    (description "cljsh is an interactive shell on bb: a line starting with
a paren is Clojure, anything else is a command line, and built-ins such as ls,
ps and df return sequences of maps drawn as tables.")
    (home-page "file:///home/engstrand/projects/cljsh")
    (license #f)))
