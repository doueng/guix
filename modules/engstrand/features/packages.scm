(define-module (engstrand features packages)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand packages fast-relocs)
  #:use-module (engstrand packages latest)
  #:use-module (gnu home services)
  #:use-module (gnu services)
  #:use-module (guix records)
  #:use-module (ice-9 ftw)
  #:use-module (srfi srfi-1)
  #:export (feature-package-set
            familiar-feature?
            familiar-feature-name
            familiar-feature-home-packages
            familiar-feature-system-packages
            familiar-feature-home-services
            familiar-feature-system-services
            familiar-feature-kernel-modules
            familiar-feature-kernel-args
            familiar-feature-builder-packages
            familiar-feature-builder-services
            familiar-feature-builder-ssh-keys
            familiar-feature-stow-configs
            features->home-packages
            features->home-services
            features->system-services
            features->kernel-modules
            features->kernel-args
            features->builder-packages
            features->builder-services
            features->builder-ssh-keys
            features->stow-configs
            discover-features))

(define-record-type* <familiar-feature>
  familiar-feature make-familiar-feature familiar-feature?
  (name familiar-feature-name)
  (home-packages familiar-feature-home-packages (default '()))
  (system-packages familiar-feature-system-packages (default '()))
  (home-services familiar-feature-home-services (default '()))
  (system-services familiar-feature-system-services (default '()))
  (kernel-modules familiar-feature-kernel-modules (default '()))
  (kernel-args familiar-feature-kernel-args (default '()))
  (builder-packages familiar-feature-builder-packages (default '()))
  (builder-services familiar-feature-builder-services (default '()))
  (builder-ssh-keys familiar-feature-builder-ssh-keys (default '()))
  (stow-configs familiar-feature-stow-configs (default '())))

(define* (feature-package-set name
                              #:key
                              (home-packages '())
                              (system-packages '())
                              (home-services '())
                              (system-services '())
                              (kernel-modules '())
                              (kernel-args '())
                              (builder-packages '())
                              (builder-services '())
                              (builder-ssh-keys '())
                              (stow-configs '()))
  "Build a named dendritic feature spanning laptop OS, laptop Home, kernel,
guix-builder, and stow config ownership."
  (familiar-feature
   (name name)
   (home-packages (map (compose fast-relocs-package latest-package) home-packages))
   (system-packages (map (compose fast-relocs-package latest-package) system-packages))
   (home-services home-services)
   (system-services system-services)
   (kernel-modules kernel-modules)
   (kernel-args kernel-args)
   (builder-packages (map (compose fast-relocs-package latest-package) builder-packages))
   (builder-services builder-services)
   (builder-ssh-keys builder-ssh-keys)
   (stow-configs stow-configs)))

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

(define (features->kernel-modules features kernel)
  "Resolve kernel-loadable modules declared by FEATURES for KERNEL.
Each entry is either a package or a (lambda (kernel) pkg) procedure."
  (append-map
   (lambda (f)
     (map (lambda (m) (if (procedure? m) (m kernel) m))
          (familiar-feature-kernel-modules f)))
   features))

(define (features->kernel-args features)
  (append-map familiar-feature-kernel-args features))

(define (features->builder-packages features)
  (append-map familiar-feature-builder-packages features))

(define (features->builder-services features)
  (append-map familiar-feature-builder-services features))

(define (features->builder-ssh-keys features)
  (append-map familiar-feature-builder-ssh-keys features))

(define (features->stow-configs features)
  (append-map familiar-feature-stow-configs features))

(define %feature-helper-files
  '("packages.scm" "shepherd.scm"))

(define (discover-features)
  "Auto-discover every dendritic feature under modules/engstrand/features/*.scm
in deterministic sorted order (skipping helper modules). Each feature file
<stem>.scm exports (feature-familiar-<stem>)."
  (let* ((dir (string-append %repo-dir "/modules/engstrand/features"))
         (files (sort (scandir dir
                               (lambda (name)
                                 (and (string-suffix? ".scm" name)
                                      (not (string-prefix? "_" name))
                                      (not (member name %feature-helper-files)))))
                      string<?)))
    (map (lambda (file)
           (let* ((stem (string-drop-right file 4))
                  (mod-name `(engstrand features ,(string->symbol stem)))
                  (ctor-sym (string->symbol (string-append "feature-familiar-" stem)))
                  (mod (resolve-interface mod-name)))
             ((module-ref mod ctor-sym))))
         files)))
