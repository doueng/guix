(define-module (engstrand features development)
  #:use-module (engstrand features packages)
  #:use-module (engstrand packages antigravity-cli)
  #:use-module (engstrand packages bombadil)
  #:use-module (engstrand packages bun)
  #:use-module (engstrand packages snabb)
  #:use-module (engstrand packages github-cli)
  #:use-module (engstrand packages pi-coding-agent)
  #:use-module (engstrand packages quint)
  #:use-module (engstrand packages hyperfine)
  #:use-module (engstrand packages shellcheck)
  #:use-module (engstrand packages shfmt)
  #:use-module (engstrand packages tree-sitter)
  #:use-module (engstrand packages ty)
  #:use-module (engstrand packages typst)
  #:use-module (engstrand packages uv)
  #:use-module (gnu packages)
  #:export (feature-familiar-development))

(define %development-home-packages
  (cons* %bb antigravity-cli bombadil bun github-cli pi-coding-agent quint quint-language-server
         hyperfine shellcheck shfmt tree-sitter ty typst uv
         (map specification->package
              '("clojure-tools"
                "curl"
                ;; drm-info and perf inspect and profile segel's DRM planes (T361).
                "drm-info"
                "file"
                "fnlfmt"
                "gopls"
                "python"
                "python-lsp-server"
                "python-black"
                "node"
                "make"
                "gcc-toolchain"
                "pkg-config"
                "cmake"
                "fennel"
                "go"
                "hetznercloud-cli"
                "lua"
                "pandoc"
                "perf"
                "sqlite"
                "xxd"
                "unzip"
                "zip"
                "tree"))))

(define (feature-familiar-development)
  (feature-package-set
   'familiar-development
   #:home-packages %development-home-packages))
