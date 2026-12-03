(define-module (engstrand system sudoers)
  #:use-module (gnu packages admin)
  #:use-module (gnu services)
  #:use-module (guix gexp)
  #:use-module (srfi srfi-1)
  #:export (sudoers-service-type))

(define %default-sudoers
  '("root ALL=(ALL) ALL"
    "%wheel ALL=(ALL) ALL"))

(define (validated-sudoers entries)
  (let ((raw (plain-file "sudoers-raw"
                         (string-append (string-join entries "\n") "\n"))))
    (computed-file "sudoers"
      (with-imported-modules '((guix build utils))
        #~(begin
            (use-modules (guix build utils))
            (invoke #$(file-append sudo "/sbin/visudo") "--check" "--file" #$raw)
            (copy-file #$raw #$output))))))

(define sudoers-service-type
  (service-type
   (name 'sudoers)
   (extensions
    (list (service-extension etc-service-type
                             (lambda (entries)
                               `(("sudoers" ,(validated-sudoers entries)))))))
   (default-value %default-sudoers)
   (compose concatenate)
   (extend append)
   (description "Manage /etc/sudoers and validate it with visudo at build time.")))
