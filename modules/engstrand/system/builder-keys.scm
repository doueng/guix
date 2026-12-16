(define-module (engstrand system builder-keys)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand topology)
  #:use-module (guix gexp)
  #:use-module (ice-9 textual-ports)
  #:re-export (%builder-host
               %builder-publish-url
               %builder-ssh-port)
  #:export (builder-key-file
            builder-key-string))

(define (builder-key-path name)
  (string-append %repo-dir "/modules/engstrand/builder/" name))

(define (builder-key-file name)
  "Return modules/engstrand/builder/NAME as a file-like object, or #f."
  (let ((file (builder-key-path name)))
    (and (file-exists? file) (local-file file name))))

(define (builder-key-string name)
  "Return the trimmed contents of modules/engstrand/builder/NAME, or #f."
  (let ((file (builder-key-path name)))
    (and (file-exists? file)
         (string-trim-both (call-with-input-file file get-string-all)))))
