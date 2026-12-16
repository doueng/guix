(define-module (engstrand packages rex)
  #:use-module (engstrand packages pins)
  #:use-module (engstrand packages release-binary)
  #:use-module (guix gexp)
  #:use-module (guix packages)
  #:use-module (guix utils)
  #:use-module ((guix licenses) #:prefix license:))

(define rex-channel (pin 'rex 'channel))
(define rex-version (pin 'rex 'version))
(define rex-commit (pin 'rex 'commit))

(define rex-binary
  (release-binary
   #:name "rex"
   #:version rex-version
   #:uri (string-append "https://blob.superlogical.com/download/rex/" rex-channel "/"
                        rex-commit "/rex-linux-arm64.tar.gz")
   #:hash (pin 'rex 'hash)
   #:install-plan '(("rex" "bin/rex"))
   #:dynamic '("bin/rex")
   #:synopsis "Rex terminal session server and CLI"
   #:home-page "https://rex.superlogical.com"
   #:license (license:non-copyleft "https://rex.superlogical.com"
                                   "No license published; private use only.")))

(define-public rex
  (package
    (inherit rex-binary)
    (arguments
     (substitute-keyword-arguments (package-arguments rex-binary)
       ((#:phases phases)
        #~(modify-phases #$phases
            (add-after 'patch-interpreter 'link-rex-open
              ;; Rex sets BROWSER=rex-open in new terminals.
              (lambda _
                (symlink "rex" (string-append #$output "/bin/rex-open"))))))))))
