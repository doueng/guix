(define-module (engstrand packages latest)
  #:use-module (guix gexp)
  #:use-module (guix git-download)
  #:use-module (guix packages)
  #:use-module (guix utils)
  #:use-module (ice-9 match)
  #:use-module (srfi srfi-1)
  #:use-module (srfi srfi-26)
  #:export (%latest-packages
            latest-package))

(define %latest
  '(;; updates apply release/NAME adds lines here.
    (latest "hetznercloud-cli" "1.70.2" "01nwzb25w48jqlzvwihavqppg7x4vklcabzl5a101qzyp3irsdch" "hetznercloud/cli" (gnu packages admin) hetznercloud-cli)
    (latest "direnv" "2.38.2" "1l0nb0pv2700g8xx1g3b4ljqb7vxbg8svcvylc14kan48i1nwdfi" "direnv/direnv" (gnu packages shellutils) direnv)
    (latest "go-github-com-hetznercloud-hcloud-go-v2" "2.53.0" "05ah1hislqxpv2www5llwxjnd2qc5p34gqsmqmlz5x28jlgrrcn0" "hetznercloud/hcloud-go" (gnu packages golang-web) go-github-com-hetznercloud-hcloud-go-v2)
    (latest "xxd" "9.2.1316" "0fw922j34wsc0yd7lb85xiqnkdzr62mbdq2nbys3jahrhvrc4b3d" "vim/vim" (gnu packages vim) xxd)
    (latest "wtype" "0.5" "1klib837nkl9l10ndzc6cq5agydx4v62v7jm7yncns6z2gjzf1ym" "atx/wtype" (gnu packages freedesktop) wtype)
    (latest "btop" "1.4.8" "1jsdy4k915hzyfqyks516wcb8w7mcj175pq3jw8yfavwlx1z3s1n" "aristocratos/btop" (gnu packages admin) btop)))

(define (replace-version text old new)
  (match (string-contains text old)
    (#f text)
    (i (string-append (substring text 0 i) new
                      (replace-version (substring text (+ i (string-length old))) old new)))))

(define (bump-uri uri old new)
  (match uri
    ((? string?) (replace-version uri old new))
    ((? list?) (map (cut bump-uri <> old new) uri))
    ((? git-reference?)
     (let ((commit (git-reference-commit uri)))
       (unless (string-contains commit old)
         (error "pins a commit, not a release tag; write a variant by hand:" commit))
       (git-reference (inherit uri) (commit (replace-version commit old new)))))))

(define (bump base version hash)
  (let* ((old (package-version base))
         (source (package-source base))
         (file-name (origin-file-name source)))
    (package
      (inherit base)
      (version version)
      (source (origin
                (inherit source)
                (uri (bump-uri (origin-uri source) old version))
                (file-name (and file-name (replace-version file-name old version)))
                (sha256 (base32 hash)))))))

(define (skip-go-test file test)
  "A phase that skips TEST in FILE, a Go test the build sandbox can't run."
  #~(lambda _
      (substitute* #$file
        (((string-append "func " #$test "\\(t \\*testing\\.T\\) \\{") all)
         (string-append all "\n\tt.Skip(\"not in the build sandbox\")")))))

(define %tweaks
  `(("direnv"
     . ,(lambda (p)
          (package
            (inherit p)
            (arguments
             (substitute-keyword-arguments (package-arguments p)
               ((#:phases phases)
                ;; 2.38 runs the hook through a shebang the sandbox lacks.
                #~(modify-phases #$phases
                    (add-before 'check 'skip-self-path-test
                      #$(skip-go-test
                         "src/github.com/direnv/direnv/internal/cmd/self_path_test.go"
                         "TestBashHookEscapesSelfPath")))))))))))

;; A pin applies only while it is newer than Guix's own package: once a pull
;; catches up, NAME@VERSION would rewrite to itself and recurse until memory
;; runs out (T448), and once Guix is ahead the pin would downgrade.
(define %bumped
  (filter-map (match-lambda
                (('latest name version hash _ module variable)
                 (let ((base (module-ref (resolve-interface module) variable)))
                   (and (version>? version (package-version base))
                        (cons* name (package-version base)
                               ((or (assoc-ref %tweaks name) identity)
                                (bump base version hash)))))))
              %latest))

(define with-latest-inputs
  (package-input-rewriting/spec
   (map (match-lambda
          ((name old . new)
           (cons (string-append name "@" old)
                 (lambda (_) (with-latest-inputs new)))))
        %bumped)
   #:deep? #f))

(define %latest-packages
  (map (match-lambda
         ((name _ . new) (cons name (with-latest-inputs new))))
       %bumped))

(define (latest-package item)
  "Return the opted-in newer release of package ITEM (or (PKG OUTPUT) spec), or ITEM."
  (match item
    ((? package? pkg)
     (or (assoc-ref %latest-packages (package-name pkg)) pkg))
    (((? package? pkg) (? string? out))
     (list (or (assoc-ref %latest-packages (package-name pkg)) pkg) out))
    (_ item)))
