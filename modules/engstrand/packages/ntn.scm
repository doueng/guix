;; ntn, Notion's own CLI (makenotion/cli), for the Job Hunt HQ (T313). npm
;; ships every platform's static binary in one tarball; we install the
;; aarch64 one. `ntn update` cannot replace a store file: bump the version
;; and hash here instead (guix hash on the tarball).
(define-module (engstrand packages ntn)
  #:use-module (guix build-system copy)
  #:use-module (guix download)
  #:use-module (guix gexp)
  #:use-module (guix packages)
  #:use-module ((guix licenses) #:prefix license:))

(define-public ntn
  (package
    (name "ntn")
    (version "0.23.35")
    (source
     (origin
       (method url-fetch)
       (uri (string-append "https://registry.npmjs.org/ntn/-/ntn-" version ".tgz"))
       (sha256
        (base32 "162503glzivi9jpjqpzjy7g7nywjfl0xdh9vghsnkh1kc9hi0fh3"))))
    (build-system copy-build-system)
    (supported-systems '("aarch64-linux"))
    (arguments
     (list #:install-plan #~'(("dist/ntn-linux-arm64/ntn" "bin/ntn"))
           ;; The binary is static; leave it as Notion built it.
           #:strip-binaries? #f))
    (synopsis "Notion's command-line interface")
    (description "ntn calls Notion's public API, edits pages as Markdown, queries
data sources and manages Notion Workers.")
    (home-page "https://github.com/makenotion/cli")
    (license license:expat)))
