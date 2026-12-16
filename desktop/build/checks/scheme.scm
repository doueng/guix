;; Loading alone misses unbound variables inside procedure bodies; compiling catches them.
(use-modules (system base compile) (ice-9 ftw) (srfi srfi-1) (guix build utils))

;; (gnu) rebinds core `delete' for the modify-services clause; that is intended.
;; Auto-compile notes, such as a source newer than its cached .go, are not about
;; the code, so keep only warnings among Guile's ;;; lines.
(define (benign? line)
  (or (string-null? line)
      (string-contains line "overrides core binding `delete'")
      (and (string-prefix? ";;;" line) (not (string-contains line ": warning: ")))))

(define (scheme-files path)
  (if (eq? 'directory (stat:type (stat path)))
      (append-map (lambda (name) (scheme-files (string-append path "/" name)))
                  (scandir path (lambda (n) (not (member n '("." ".."))))))
      (if (string-suffix? ".scm" path) (list path) '())))

(define out-dir
  (string-append (or (getenv "TMPDIR") "/tmp") "/guix-lint-" (number->string (getpid))))

(define (script-env)
  (let ((m (make-fresh-user-module)))
    (for-each (lambda (name) (module-use! m (resolve-interface name)))
              '((guix channels) (guix profiles) (gnu)))
    m))

(define (module-name-of file)
  (let ((form (call-with-input-file file read)))
    (and (pair? form) (eq? (car form) 'define-module) (pair? (cdr form)) (cadr form))))

(define (module-file? file)
  (let ((form (call-with-input-file file read)))
    (and (pair? form) (memq (car form) '(define-module use-modules)))))

(define (check-exports file mod-name out port)
  (let* ((iface (resolve-interface mod-name))
         (exports (module-map (lambda (sym var) (cons sym var)) iface)))
    (when (any (lambda (p) (not (variable-bound? (cdr p)))) exports)
      (save-module-excursion (lambda () (load-compiled out))))
    (for-each
     (lambda (p)
       (unless (variable-bound? (cdr p))
         (format port "~a: exported symbol `~a' is unbound in ~a~%" file (car p) mod-name)))
     exports)))

;; Every file compiles in this one process, and a module whose load throws
;; stays registered half-built, so a later file that imports it fails too, as
;; an unbound variable it does define.  The first throw is named in the summary.
(define first-throw #f)

(define (check file)
  (let* ((port (open-output-string))
         (ok? (catch #t
                (lambda ()
                  (parameterize ((current-warning-port port))
                    (let ((out (string-append out-dir "/" file ".go")))
                      (mkdir-p (dirname out))
                      (compile-file file
                                    #:output-file out
                                    #:env (if (module-file? file) (make-fresh-user-module) (script-env))
                                    #:opts '(#:warnings (unbound-variable arity-mismatch format)))
                      (let ((mod (module-name-of file)))
                        (when mod (check-exports file mod out port)))))
                  #t)
                (lambda (key . args)
                  (unless first-throw (set! first-throw file))
                  (format port "~a: ~a: ~s~%" file key args)
                  #f)))
         (lines (remove benign? (string-split (get-output-string port) #\newline))))
    (for-each (lambda (l) (display l (current-error-port)) (newline (current-error-port))) lines)
    (and ok? (null? lines))))

(define files (sort (append-map scheme-files (cdr (command-line))) string<?))
(define failed (remove check files))
(when (file-exists? out-dir) (delete-file-recursively out-dir))
(format #t "scheme: compiled ~a file(s), ~a with problems~%" (length files) (length failed))
(when (and first-throw (pair? (cdr failed)))
  (format #t "scheme: fix ~a first; later errors may only follow from it~%" first-throw))
(exit (if (null? failed) 0 1))
