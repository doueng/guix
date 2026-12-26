(define-module (engstrand features development)
  #:use-module (engstrand features packages)
  #:use-module (engstrand packages antigravity-cli)
  #:use-module (engstrand packages bombadil)
  #:use-module (engstrand packages bun)
  #:use-module (engstrand packages cloudflare-cf)
  #:use-module (engstrand packages colab-cli)
  #:use-module (engstrand packages snabb)
  #:use-module (engstrand packages github-cli)
  #:use-module (engstrand packages pandoc)
  #:use-module (engstrand packages pi-coding-agent)
  #:use-module (engstrand packages quint)
  #:use-module (engstrand packages hyperfine)
  #:use-module (engstrand packages shellcheck)
  #:use-module (engstrand packages shfmt)
  #:use-module (engstrand packages tree-sitter)
  #:use-module (engstrand packages ty)
  #:use-module (engstrand packages typst)
  #:use-module (engstrand packages uv)
  #:use-module (gnu home services)
  #:use-module (gnu packages)
  #:use-module (gnu services)
  #:export (feature-familiar-development))

(define %development-home-packages
  (cons* %bb antigravity-cli bombadil bun cloudflare-cf colab-cli github-cli pi-coding-agent quint quint-language-server
         hyperfine pandoc shellcheck shfmt tree-sitter ty typst uv
         (map specification->package
              '("clojure-tools"
                "curl"
                "drm-info"
                "file"
                "python"
                "python-black"
                "node"
                "make"
                "gcc-toolchain"
                "pkg-config"
                "hetznercloud-cli"
                "perf"
                "sqlite"
                "xxd"
                "unzip"
                "zip"
                "tree"))))

(define %development-env-service
  (simple-service 'familiar-dev-env home-environment-variables-service-type
    '(("NODE_OPTIONS" . "--use-openssl-ca")
      ("UV_SYSTEM_CERTS" . "1"))))

(define (feature-familiar-development)
  (feature-package-set
   'familiar-development
   #:home-packages %development-home-packages
   #:home-services (list %development-env-service)))
