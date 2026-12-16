(define-module (engstrand packages pins)
  #:use-module (engstrand packages assets)
  #:use-module (ice-9 match)
  #:use-module (srfi srfi-1)
  #:export (read-pins-lock
            pin
            pin-overrides))

(define %pins-file (string-append %repo-dir "/pins.lock"))
(define %pins-cache (make-hash-table))

(define (entry-field fields key)
  (match (assq key fields)
    ((_ value) value)
    ((_ . values) values)
    (#f #f)))

(define* (read-pins-lock #:optional (file %pins-file))
  "Return the parsed s-expression entries of pins.lock, cached by mtime+size."
  (let* ((st (stat file))
         (key (list file (stat:mtime st) (stat:size st))))
    (or (hash-ref %pins-cache key)
        (let ((entries
               (call-with-input-file file
                 (lambda (port)
                   (let loop ((acc '()))
                     (match (read port)
                       ((? eof-object?) (reverse acc))
                       ((and form ((or 'package 'override 'vendored) . _))
                        (loop (cons form acc)))
                       (other (error "pins.lock: unexpected form:" other))))))))
          (hash-set! %pins-cache key entries)
          entries))))

(define* (pin name field #:optional (file %pins-file))
  "Return FIELD (a symbol like 'version, 'hash, 'commit, 'build, 'channel)
for package NAME (string or symbol) in pins.lock."
  (let* ((target (if (symbol? name) (symbol->string name) name))
         (entry (find (match-lambda
                        (('package . fields)
                         (equal? target (entry-field fields 'name)))
                        (_ #f))
                      (read-pins-lock file))))
    (unless entry
      (error "pins.lock: no package pin named" target))
    (let ((value (entry-field (cdr entry) field)))
      (unless value
        (error (format #f "pins.lock: package ~a has no field ~a" target field)))
      value)))

(define* (pin-overrides #:optional (file %pins-file))
  "Return ((latest NAME VERSION HASH REPO MODULE VAR) ...) from pins.lock."
  (filter-map
   (match-lambda
     (('override . fields)
      (list 'latest
            (entry-field fields 'name)
            (entry-field fields 'version)
            (entry-field fields 'hash)
            (entry-field fields 'repo)
            (entry-field fields 'module)
            (entry-field fields 'var)))
     (_ #f))
   (read-pins-lock file)))
