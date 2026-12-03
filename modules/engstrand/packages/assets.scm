(define-module (engstrand packages assets)
  #:use-module (guix gexp)
  #:use-module (guix packages)
  #:export (package-asset %repo-dir checkout-dir checkout-package))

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

(define (checkout-package label dir)
  "Load guix.scm from checkout DIR in a fresh module and return its package."
  (let ((recipe (string-append dir "/guix.scm")))
    (unless (file-exists? recipe)
      (error (string-append label ": no package recipe at") recipe))
    (let ((pkg (save-module-excursion
                (lambda ()
                  (set-current-module (make-fresh-user-module))
                  (primitive-load recipe)))))
      (unless (package? pkg)
        (error (string-append label ": recipe did not end in a package:") recipe pkg))
      pkg)))

(define* (package-asset relative #:optional (name (basename relative))
                        #:key (recursive? #f))
  (local-file (string-append %repo-dir "/" relative) name
              #:recursive? recursive?))
