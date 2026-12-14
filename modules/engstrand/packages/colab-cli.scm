;; Google's Colab CLI: provisions Colab CPU/GPU/TPU runtimes and runs local
;; scripts and notebooks on them from the terminal (T485).
(define-module (engstrand packages colab-cli)
  #:use-module (guix packages)
  #:use-module (guix gexp)
  #:use-module (guix git-download)
  #:use-module (guix download)
  #:use-module (guix build-system pyproject)
  #:use-module ((guix licenses) #:prefix license:)
  #:use-module (gnu packages check)
  #:use-module (gnu packages jupyter)
  #:use-module (gnu packages python-build)
  #:use-module (gnu packages python-crypto)
  #:use-module (gnu packages python-web)
  #:use-module (gnu packages python-xyz)
  #:export (colab-cli))

;; Guix's jupyter-mimetypes and jupyter-kernel-client have no aarch64
;; substitutes, and their test inputs pull in pytorch and pyarrow, so these
;; variants build them without tests.  kernel-client also imports
;; jupyter_mimetypes at runtime, which upstream Guix only lists as a native
;; input, and needs jupyter-client 8 where Guix propagates 7.
(define python-jupyter-mimetypes/lean
  (package
    (inherit python-jupyter-mimetypes)
    (arguments
     (list
      #:tests? #f
      #:phases
      #~(modify-phases %standard-phases
          ;; pyarrow is only imported to move pandas frames, which upstream
          ;; 0.3.0 made an optional extra too.
          (add-after 'unpack 'drop-pyarrow
            (lambda _
              (substitute* "pyproject.toml"
                (("\"pyarrow\",") "")))))))
    (native-inputs (list python-hatchling))))

(define python-jupyter-kernel-client/lean
  (package
    (inherit python-jupyter-kernel-client)
    (propagated-inputs
     (modify-inputs (package-propagated-inputs python-jupyter-kernel-client)
       (delete "python-jupyter-client")
       (append python-jupyter-client-8 python-jupyter-mimetypes/lean)))
    (native-inputs (list python-hatchling))))

;; colab-cli needs google-auth-oauthlib 1.3: from 1.3.0 on,
;; Flow.from_client_config generates a PKCE verifier by default.  1.2.4, which
;; Guix ships, sends no code_challenge, and Google rejects the CLI's sign-in URL
;; with "Error 400: redirect_uri_mismatch" (T485).  Upstream tags stop at
;; 1.2.4, so this uses the PyPI release.
(define python-google-auth-oauthlib-1.3
  (package
    (inherit python-google-auth-oauthlib)
    (version "1.3.1")
    (source
     (origin
       (method url-fetch)
       (uri (pypi-uri "google_auth_oauthlib" version))
       (sha256 (base32 "1yjbrj3f841prvvr9vqyvpzmwiirj1048h968jz6vl6k7mxjrhhl"))))))

(define %colab-cli-version "0.8.1")

(define colab-cli
  (package
    (name "colab-cli")
    (version %colab-cli-version)
    (source
     (origin
       (method git-fetch)
       (uri (git-reference
             (url "https://github.com/googlecolab/google-colab-cli")
             (commit (string-append "v" version))))
       (file-name (git-file-name name version))
       (sha256 (base32 "08zxs7y2lsq8wzplqv03zzi5kw1y4920s98l5w4gyw6rihdril80"))))
    (build-system pyproject-build-system)
    (arguments
     (list
      ;; The notices tool tests drive a maintainer script through git, and the
      ;; timeout test talks to a Secret Service over D-Bus.
      #:test-flags
      #~(list "--ignore=tests/test_notices_tool.py"
              "--deselect=tests/test_auth.py::test_clear_oauth_token_timeout_does_not_delete_after_timeout")
      #:phases
      #~(modify-phases %standard-phases
          (add-after 'unpack 'relax-requirements
            ;; Guix ships slightly older html2text and prompt-toolkit; the CLI
            ;; only uses APIs they already have.
            (lambda _
              (substitute* "pyproject.toml"
                (("html2text>=2024.2.26") "html2text")
                (("prompt-toolkit>=3.0.52") "prompt-toolkit>=3.0.51"))))
          (add-before 'check 'set-home
            (lambda _
              (setenv "HOME" "/tmp")))
          (add-after 'wrap 'wrap-keyring
            ;; No Secret Service runs on this desktop, so keyring would fail and
            ;; the CLI would ask for a fresh sign-in on every command.  Store the
            ;; OAuth token in keyrings.alt's file instead.
            (lambda _
              (wrap-program (string-append #$output "/bin/colab")
                '("PYTHON_KEYRING_BACKEND" =
                  ("keyrings.alt.file.PlaintextKeyring"))))))))
    (native-inputs
     (list python-hatch-vcs python-hatchling python-pytest python-pytest-mock))
    ;; Plain inputs, not propagated: the wrapper puts them on GUIX_PYTHONPATH,
    ;; so they stay out of the Home profile's python.
    (inputs
     (list python-click
           python-filelock
           python-google-auth
           python-google-auth-oauthlib-1.3
           python-html2text
           python-jupyter-kernel-client/lean
           python-keyring
           python-keyrings-alt
           python-nbformat
           python-packaging
           python-prompt-toolkit
           python-pydantic
           python-pygments
           python-requests
           python-rich
           python-typer
           python-typing-extensions
           python-websocket-client))
    (home-page "https://github.com/googlecolab/google-colab-cli")
    (synopsis "Command-line interface for Google Colab runtimes")
    (description
     "The Colab CLI allocates Google Colab CPU, GPU and TPU runtimes, runs
local Python scripts and Jupyter notebooks on them, moves files to and from the
VM, and reports compute-unit usage.")
    (license license:asl2.0)))
