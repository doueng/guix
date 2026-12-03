(define-module (engstrand features packages)
  #:use-module (engstrand packages latest)
  #:use-module (gnu home services)
  #:use-module (gnu services)
  #:use-module (guix records)
  #:use-module (srfi srfi-1)
  #:export (feature-package-set
            familiar-feature?
            familiar-feature-name
            familiar-feature-home-packages
            familiar-feature-system-packages
            familiar-feature-home-services
            familiar-feature-system-services
            features->home-packages
            features->home-services
            features->system-services))

(define-record-type* <familiar-feature>
  familiar-feature make-familiar-feature familiar-feature?
  (name familiar-feature-name)
  (home-packages familiar-feature-home-packages (default '()))
  (system-packages familiar-feature-system-packages (default '()))
  (home-services familiar-feature-home-services (default '()))
  (system-services familiar-feature-system-services (default '())))

(define* (feature-package-set name
                              #:key
                              (home-packages '())
                              (system-packages '())
                              (home-services '())
                              (system-services '()))
  "Build a named feature from package sets and ordinary Guix services."
  (familiar-feature
   (name name)
   (home-packages (map latest-package home-packages))
   (system-packages (map latest-package system-packages))
   (home-services home-services)
   (system-services system-services)))

(define (features->home-packages features)
  (append-map familiar-feature-home-packages features))

(define (features->home-services features)
  (append-map
   (lambda (f)
     (let ((name (familiar-feature-name f))
           (pkgs (familiar-feature-home-packages f)))
       (append (familiar-feature-home-services f)
               (if (null? pkgs)
                   '()
                   (list (simple-service
                          (string->symbol (string-append (symbol->string name)
                                                         "-home-packages"))
                          home-profile-service-type
                          pkgs))))))
   features))

(define (features->system-services features)
  (append-map
   (lambda (f)
     (let ((name (familiar-feature-name f))
           (pkgs (familiar-feature-system-packages f)))
       (append (familiar-feature-system-services f)
               (if (null? pkgs)
                   '()
                   (list (simple-service
                          (string->symbol (string-append (symbol->string name)
                                                         "-system-packages"))
                          profile-service-type
                          pkgs))))))
   features))
