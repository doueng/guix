(define-module (engstrand packages assets)
  #:use-module (guix gexp)
  #:export (package-asset %repo-dir checkout-dir))

(define %module-file
  (canonicalize-path (search-path %load-path "engstrand/packages/assets.scm")))
(define %repo-dir
  (dirname (dirname (dirname (dirname %module-file)))))

;; A sibling checkout under ~/projects, or VAR when set.  The home is the
;; repo owner's, not HOME: make switch evaluates Home's packages under sudo,
;; where HOME is /root.
(define (checkout-dir var name)
  (or (getenv var)
      (string-append (passwd:dir (getpwuid (stat:uid (stat %repo-dir))))
                     "/projects/" name)))

(define* (package-asset relative #:optional (name (basename relative))
                        #:key (recursive? #f))
  (local-file (string-append %repo-dir "/" relative) name
              #:recursive? recursive?))
