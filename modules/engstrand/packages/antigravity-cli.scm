(define-module (engstrand packages antigravity-cli)
  #:use-module (gnu packages base)
  #:use-module (gnu packages elf)
  #:use-module (guix build-system copy)
  #:use-module (guix download)
  #:use-module (guix gexp)
  #:use-module (guix packages)
  #:export (antigravity-cli))

;; desktop/build/antigravity/update.bb bumps these from Google's update manifest.
(define %antigravity-cli-version "1.5.23")
(define %antigravity-cli-build "4790387785728000")

(define antigravity-cli
  (package
    (name "antigravity-cli")
    (version %antigravity-cli-version)
    (source
     (origin
       (method url-fetch)
       (uri (string-append
             "https://storage.googleapis.com/antigravity-public/antigravity-cli/"
             version "-" %antigravity-cli-build "/linux-arm/cli_linux_arm64.tar.gz"))
       (file-name (string-append name "-" version "-linux-arm64.tar.gz"))
       (sha256
        (base32 "1ncv5q89igksh10ykz4x7nm2p728ahf99kk2ggadaw23zz4zmynx"))))
    (build-system copy-build-system)
    (supported-systems '("aarch64-linux"))
    (arguments
     (list
      #:install-plan #~'(("antigravity" "libexec/antigravity-cli/agy"))
      #:validate-runpath? #f
      #:phases
      #~(modify-phases %standard-phases
          (delete 'strip)
          (add-after 'install 'patch-and-wrap
            (lambda _
              (let* ((real (string-append #$output "/libexec/antigravity-cli/agy"))
                     (bin (string-append #$output "/bin"))
                     (wrapper (string-append bin "/agy")))
                ;; Only the interpreter: adding an RPATH makes the binary
                ;; segfault, and glibc's loader finds its own libraries.
                (invoke #$(file-append patchelf "/bin/patchelf")
                        "--set-interpreter"
                        #$(file-append glibc "/lib/ld-linux-aarch64.so.1")
                        real)
                (mkdir-p bin)
                ;; The store is read-only, so updates come from Guix.
                (call-with-output-file wrapper
                  (lambda (port)
                    (format port "#!/bin/sh
export AGY_CLI_DISABLE_AUTO_UPDATE=1
exec ~a \"$@\"
" real)))
                (chmod wrapper #o555)
                (patch-shebang wrapper)
                (invoke wrapper "--version")))))))
    (synopsis "Google Antigravity command-line coding agent")
    (description "The Antigravity CLI, @command{agy}, is Google's terminal
coding agent.  This package installs the upstream ARM64 Linux binary.")
    (home-page "https://antigravity.google/")
    ;; Proprietary, distributed under Google's terms.
    (license #f)))
