(define-module (engstrand packages skal)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand packages snabb)
  #:use-module (gnu packages bash)
  #:use-module (guix build-system copy)
  #:use-module (guix gexp)
  #:use-module (guix packages)
  #:use-module ((guix licenses) #:prefix license:))

;; skal, a Clojure shell on bb that passes data like Nushell (T247).
;; Built from the checkout, like second-brain. It is the shell new Rex and
;; Ghostty terminals open (T274), not the login shell: skal -c takes
;; Clojure, and scripts, ssh and services expect POSIX from the login shell.
(define %checkout (checkout-dir "SKAL_DIR" "skal"))

(define (source-file? file stat)
  (let ((rel (if (string-prefix? %checkout file)
                 (string-drop file (string-length %checkout))
                 file)))
    (or (string=? rel "")
        (member rel '("/bb.edn" "/README.md"))
        (string-prefix? "/src" rel)
        (string-prefix? "/test" rel))))

(define-public skal
  (package
    (name "skal")
    (version "0.1.0")
    (source (and (file-exists? (string-append %checkout "/bb.edn"))
                 (local-file %checkout "skal-checkout"
                             #:recursive? #t
                             #:select? source-file?)))
    (build-system copy-build-system)
    (arguments
     (list
      #:install-plan #~'(("bb.edn" "share/skal/")
                         ("README.md" "share/skal/")
                         ("src" "share/skal/src"))
      #:phases
      #~(modify-phases %standard-phases
          (add-before 'install 'run-tests
            (lambda* (#:key tests? #:allow-other-keys)
              ;; The pure tests; the process tests need a terminal and /proc.
              (when tests?
                (setenv "HOME" (getcwd))
                (invoke #$(file-append %bb "/bin/snabb") "-cp" "src:test"
                        "-m" "skal.test-runner" "skal.parse-test" "skal.parse-property-test"
                        "skal.prompt-test" "skal.resume-test" "skal.history-test"
                        "skal.parinfer-test" "skal.stream-test" "skal.std-test"
                        "skal.help-test" "skal.errors-test" "skal.complete-test"
                        "skal.keys-test" "skal.edit-test" "skal.edit-property-test"))))
          (add-after 'install 'wrap
            (lambda _
              (let ((bin (string-append #$output "/bin/skal")))
                (mkdir-p (dirname bin))
                ;; skal runs on %bb, snabb, since it has its own line editor
                ;; (T269); bash's exec -a keeps argv[0] skal.
                (call-with-output-file bin
                  (lambda (port)
                    (format port "#!~a/bin/bash
exec -a skal ~a/bin/bb -cp ~a/share/skal/src -m skal.main \"$@\"~%"
                            #$bash-minimal #$%bb #$output)))
                (chmod bin #o555)
                ;; cljsh, skal's old name, for one cycle: scripts,
                ;; Rex's resume and muscle memory still say cljsh.
                (symlink "skal" (string-append #$output "/bin/cljsh"))))))))
    (inputs (list %bb bash-minimal))
    (supported-systems '("aarch64-linux"))
    (synopsis "Clojure shell that passes data between commands")
    (description "skal is an interactive shell on bb: a line starting with
a paren is Clojure, anything else is a command line, and built-ins such as ls,
ps and df return sequences of maps drawn as tables.")
    (home-page "file:///home/engstrand/projects/skal")
    (license #f)))
