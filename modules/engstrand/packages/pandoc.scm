(define-module (engstrand packages pandoc)
  #:use-module (engstrand packages pins)
  #:use-module (engstrand packages release-binary)
  #:use-module ((guix licenses) #:prefix license:))

;; Upstream static build: Guix's pandoc retains a 4.7 GB GHC runtime closure.
(define pandoc-version (pin 'pandoc 'version))

(define-public pandoc
  (let ((version pandoc-version))
    (release-binary
     #:name "pandoc"
     #:version version
     #:uri (string-append "https://github.com/jgm/pandoc/releases/download/"
                          version "/pandoc-" version "-linux-arm64.tar.gz")
     #:hash (pin 'pandoc 'hash)
     #:install-plan (list (list (string-append "pandoc-" version "/bin/") "bin/")
                          (list (string-append "pandoc-" version "/share/") "share/"))
     #:synopsis "Universal document converter"
     #:home-page "https://pandoc.org/"
     #:license license:gpl2+)))
