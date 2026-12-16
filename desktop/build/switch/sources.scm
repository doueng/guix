;; Print "NAME\tURL\tCACHED" for each url-fetch origin the (engstrand ...) modules
;; define, as package sources or as origins of their own (quint's evaluator).
;; CACHED is "cached" when the fixed-output item is already in the local store,
;; "uncached" otherwise, so switch.bb only probes uncached URLs over HTTP.
;; Run as: guix repl -L MODULES -- sources.scm MODULES; switch.bb checks them.
(use-modules (guix discovery) (guix download) (guix packages) (guix store)
             (ice-9 match) (srfi srfi-1))

(define dir (cadr (command-line)))

(define (origin-urls o)
  (if (eq? (origin-method o) url-fetch)
      (filter (lambda (u) (or (string-prefix? "https://" u) (string-prefix? "http://" u)))
              (match (origin-uri o)
                ((? string? u) (list u))
                ((? list? us) (filter string? us))
                (_ '())))
      '()))

(define (origin-cached? store o)
  (false-if-exception
   (let* ((hash (origin-hash o))
          (name (or (origin-file-name o)
                    (match (origin-urls o) ((u . _) (basename u)) (_ #f)))))
     (and hash name
          (let ((path (fixed-output-path name (content-hash-value hash)
                                         #:hash-algo (content-hash-algorithm hash)
                                         #:recursive? #f)))
            (valid-path? store path))))))

(define seen (make-hash-table))

(define (origins label value)
  "(LABEL . ORIGIN) for the origins VALUE carries: itself, a package's source
(labelled by the package), or those of a list or alist of them, as in
(engstrand packages latest)'s %latest-packages."
  (cond ((origin? value) (list (cons label value)))
        ((and (package? value) (origin? (package-source value)))
         (list (cons (package-name value) (package-source value))))
        ((pair? value)
         (append (origins label (car value))
                 (if (list? value) (append-map (lambda (v) (origins label v)) (cdr value)) (origins label (cdr value)))))
        (else '())))

(with-store store
  (for-each
   (lambda (module)
     (module-for-each
      (lambda (sym var)
        (for-each
         (match-lambda
           ((label . o)
            ;; Mirrors are alternatives: the first must answer.
            (match (origin-urls o)
              ((u . _) (unless (hash-ref seen u)
                         (hash-set! seen u #t)
                         (format #t "~a\t~a\t~a~%" label u
                                 (if (origin-cached? store o) "cached" "uncached"))))
              (() #t))))
         (if (variable-bound? var) (origins sym (variable-ref var)) '())))
      ;; all-modules gives interfaces; private origins live in the module itself.
      (resolve-module (module-name module))))
   (all-modules (list (cons dir "engstrand")))))
