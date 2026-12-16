(define-module (engstrand packages colab-cli)
  #:use-module (engstrand packages pins)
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

;; Guix's jupyter-mimetypes/kernel-client lack aarch64 substitutes (test inputs
;; pull pytorch/pyarrow); kernel-client also needs jupyter-client 8 and runtime jupyter_mimetypes.
(define python-jupyter-mimetypes/lean
  (package
    (inherit python-jupyter-mimetypes)
    (arguments
     (list
      #:tests? #f
      #:phases
      #~(modify-phases %standard-phases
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

;; colab-cli requires PKCE from google-auth-oauthlib >= 1.3 (Guix ships 1.2.4; upstream git tags stop at 1.2.4).
(define python-google-auth-oauthlib-1.3
  (package
    (inherit python-google-auth-oauthlib)
    (version "1.3.1")
    (source
     (origin
       (method url-fetch)
       (uri (pypi-uri "google_auth_oauthlib" version))
       (sha256 (base32 "1yjbrj3f841prvvr9vqyvpzmwiirj1048h968jz6vl6k7mxjrhhl"))))))

(define %colab-cli-version (pin 'colab-cli 'version))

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
       (sha256 (base32 (pin 'colab-cli 'hash)))))
    (build-system pyproject-build-system)
    (arguments
     (list
      ;; test_notices_tool requires git; timeout test requires a D-Bus Secret Service.
      #:test-flags
      #~(list "--ignore=tests/test_notices_tool.py"
              "--deselect=tests/test_auth.py::test_clear_oauth_token_timeout_does_not_delete_after_timeout")
      #:phases
      #~(modify-phases %standard-phases
          (add-after 'unpack 'relax-requirements
            ;; Guix ships older html2text and prompt-toolkit.
            (lambda _
              (substitute* "pyproject.toml"
                (("html2text>=2024.2.26") "html2text")
                (("prompt-toolkit>=3.0.52") "prompt-toolkit>=3.0.51"))))
          (add-before 'check 'set-home
            (lambda _
              (setenv "HOME" "/tmp")))
          (add-after 'wrap 'wrap-keyring
            ;; No D-Bus Secret Service runs; store OAuth tokens via PlaintextKeyring.
            (lambda _
              (wrap-program (string-append #$output "/bin/colab")
                '("PYTHON_KEYRING_BACKEND" =
                  ("keyrings.alt.file.PlaintextKeyring"))))))))
    (native-inputs
     (list python-hatch-vcs python-hatchling python-pytest python-pytest-mock))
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
