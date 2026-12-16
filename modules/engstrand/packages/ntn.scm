(define-module (engstrand packages ntn)
  #:use-module (engstrand packages pins)
  #:use-module (guix build-system copy)
  #:use-module (guix download)
  #:use-module (guix gexp)
  #:use-module (guix packages)
  #:use-module ((guix licenses) #:prefix license:))

(define-public ntn
  (package
    (name "ntn")
    (version (pin 'ntn 'version))
    (source
     (origin
       (method url-fetch)
       (uri (string-append "https://registry.npmjs.org/ntn/-/ntn-" version ".tgz"))
       (sha256
        (base32 (pin 'ntn 'hash)))))
    (build-system copy-build-system)
    (supported-systems '("aarch64-linux"))
    (arguments
     (list #:install-plan #~'(("dist/ntn-linux-arm64/ntn" "bin/ntn"))
           #:strip-binaries? #f))
    (synopsis "Notion's command-line interface")
    (description "ntn calls Notion's public API, edits pages as Markdown, queries
data sources and manages Notion Workers.")
    (home-page "https://github.com/makenotion/cli")
    (license license:expat)))
