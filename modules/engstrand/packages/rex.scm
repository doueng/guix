;; Rex, the terminal session server the rexmux client talks to (T194, T207).
;; Upstream publishes preview builds only and no license yet, so this is for
;; private use on this machine. It is a Go binary linked against glibc.
;; preview.25 is the first with program resume (OSC 7577, T234).
(define-module (engstrand packages rex)
  #:use-module (engstrand packages release-binary)
  #:use-module ((guix licenses) #:prefix license:))

(define rex-commit "b070aae645f5cbfac65d65d031a8b712b2ebca36")

(define-public rex
  (release-binary
   #:name "rex"
   #:version "0.1.0-preview.25"
   #:uri (string-append "https://blob.superlogical.com/download/rex/preview/"
                        rex-commit "/rex-linux-arm64.tar.gz")
   #:hash "0c7ncr9cdfd94s0yn5n8dx9k93y2yfyd29ifrmgv11lkwz1qv41p"
   #:install-plan '(("rex" "bin/rex"))
   #:dynamic '("bin/rex")
   #:synopsis "Rex terminal session server and CLI"
   #:home-page "https://rex.superlogical.com"
   #:license (license:non-copyleft "https://rex.superlogical.com"
                                   "No license published; private use only.")))
