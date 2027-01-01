(define-module (engstrand packages agy-view)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand packages snabb)
  #:use-module (gnu packages bash)
  #:use-module (gnu packages curl)
  #:use-module (guix build-system copy)
  #:use-module (guix gexp)
  #:use-module (guix packages)
  #:use-module ((guix licenses) #:prefix license:))

(define %checkout (project-dir "agy-view"))

(define (source-file? file stat)
  (let ((rel (if (string-prefix? %checkout file)
                 (string-drop file (string-length %checkout))
                 file)))
    (or (string=? rel "")
        (member rel '("/bb.edn" "/README.md"))
        (string-prefix? "/src" rel)
        (string-prefix? "/resources" rel)
        (string-prefix? "/test" rel))))

(define-public agy-view
  (package
    (name "agy-view")
    (version "0.1.0")
    (source (local-file %checkout "agy-view-checkout"
                        #:recursive? #t
                        #:select? source-file?))
    (build-system copy-build-system)
    (arguments
     (list
      #:install-plan #~'(("bb.edn" "share/agy-view/")
                         ("README.md" "share/agy-view/")
                         ("src" "share/agy-view/src")
                         ("resources" "share/agy-view/resources"))
      #:phases
      #~(modify-phases %standard-phases
          (add-before 'install 'run-tests
            (lambda* (#:key tests? #:allow-other-keys)
              (when tests?
                (setenv "HOME" (getcwd))
                (invoke #$(file-append %bb "/bin/snabb")
                        "-cp" "src:resources:test"
                        "-m" "agy-view.test-runner"))))
          (add-after 'install 'wrap
            (lambda _
              (let ((bin (string-append #$output "/bin/agy-view"))
                    (share (string-append #$output "/share/agy-view")))
                (mkdir-p (dirname bin))
                (call-with-output-file bin
                  (lambda (port)
                    (format port "#!~a/bin/bash
export AGY_VIEW_STATIC=${AGY_VIEW_STATIC:-~a/resources/public}
exec ~a/bin/snabb -cp ~a/src:~a/resources -m agy-view.server \"$@\"~%"
                            #$bash-minimal share #$%bb share share)))
                (chmod bin #o555)))))))
    (native-inputs (list curl))
    (inputs (list %bb bash-minimal))
    (supported-systems '("aarch64-linux"))
    (home-page "https://asahi-guix.tailbf68ad.ts.net:8447/")
    (synopsis "ACP-based mobile web view for the Antigravity (agy) harness")
    (description
     "Standalone phone-first web UI and SSE bridge speaking the Agent Client
Protocol (ACP) directly to `agy acp --process-per-session`, with live streaming
and interactive permission approval.")
    (license license:expat)))
