(define-module (engstrand packages pandoc)
  #:use-module (engstrand packages release-binary)
  #:use-module ((guix licenses) #:prefix license:))

;; Upstream's static build (T379): Guix's pandoc keeps GHC, 4.7 GB, at run
;; time; this is 174 MB and needs nothing else.
(define pandoc-version "3.14")

(define-public pandoc
  (let ((version pandoc-version))
    (release-binary
     #:name "pandoc"
     #:version version
     #:uri (string-append "https://github.com/jgm/pandoc/releases/download/"
                          version "/pandoc-" version "-linux-arm64.tar.gz")
     #:hash "0zygr2f01x7vhawh28rxyjhxqzps4szbpkf4paxl2ms1ibbz74n6"
     #:install-plan (list (list (string-append "pandoc-" version "/bin/") "bin/")
                          (list (string-append "pandoc-" version "/share/") "share/"))
     #:synopsis "Universal document converter"
     #:home-page "https://pandoc.org/"
     #:license license:gpl2+)))
