;; Rex, the terminal session server the brygga client talks to (T194, T207).
;; Upstream publishes no license yet, so this is for private use on this
;; machine. It is a Go binary linked against glibc. The pin follows Rex's
;; stable channel, the one https://www.superlogical.com/rex/docs/linux/installation
;; installs: updates refresh reads its release list (rex-channel below) and
;; updates apply rex bumps rex-version, rex-commit and the hash (T357).
;; Like install.sh, it adds rex-open, a link that runs rex as `rex open`, since
;; Rex sets BROWSER=rex-open in new terminals.
(define-module (engstrand packages rex)
  #:use-module (engstrand packages release-binary)
  #:use-module (guix gexp)
  #:use-module (guix packages)
  #:use-module (guix utils)
  #:use-module ((guix licenses) #:prefix license:))

(define rex-channel "stable")
(define rex-version "1.0.1")
(define rex-commit "fd6318a2a8b1aeb29f554dc25d55aaaa8febbdb0")

(define rex-binary
  (release-binary
   #:name "rex"
   #:version rex-version
   #:uri (string-append "https://blob.superlogical.com/download/rex/" rex-channel "/"
                        rex-commit "/rex-linux-arm64.tar.gz")
   #:hash "1sjws08gq4iy9pmr5g3wmv2j1ffdj3i98c7qdn6f2i64jnlgjs46"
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
              (lambda _
                (symlink "rex" (string-append #$output "/bin/rex-open"))))))))))
