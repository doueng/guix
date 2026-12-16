(define-module (engstrand packages latest)
  #:use-module (engstrand packages pins)
  #:use-module (guix gexp)
  #:use-module (guix git-download)
  #:use-module (guix packages)
  #:use-module (guix utils)
  #:use-module (ice-9 match)
  #:use-module (srfi srfi-1)
  #:use-module (srfi srfi-26)
  #:export (%latest-packages
            latest-package))

(define %latest (pin-overrides))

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

;; Guard against package-input-rewriting/spec infinite recursion once Guix matches or passes the pin.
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
